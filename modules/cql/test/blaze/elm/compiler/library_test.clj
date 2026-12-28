(ns blaze.elm.compiler.library-test
  (:require
   [blaze.anomaly :as ba :refer [when-ok]]
   [blaze.async.comp :as ac]
   [blaze.cql.translator :as t]
   [blaze.db.api :as d]
   [blaze.db.api-stub :as api-stub :refer [with-db with-system-data]]
   [blaze.elm.compiler :as c]
   [blaze.elm.compiler-spec]
   [blaze.elm.compiler.core :as core]
   [blaze.elm.compiler.function-spec]
   [blaze.elm.compiler.library :as library]
   [blaze.elm.compiler.library-spec]
   [blaze.elm.compiler.parsed-library :as-alias parsed-library]
   [blaze.elm.date-time :as date-time]
   [blaze.elm.expression :as expr]
   [blaze.elm.expression-spec]
   [blaze.elm.expression.cache :as ec]
   [blaze.elm.expression.cache-spec]
   [blaze.elm.interval :as interval]
   [blaze.elm.literal]
   [blaze.elm.literal-spec]
   [blaze.elm.resource :as cr]
   [blaze.fhir.spec.type :as type]
   [blaze.fhir.spec.type.system]
   [blaze.fhir.test-util :refer [run-all!]]
   [blaze.module.test-util :refer [with-system]]
   [blaze.terminology-service :as-alias ts]
   [blaze.terminology-service-spec]
   [blaze.test-util :as tu :refer [given-thrown]]
   [blaze.time :as bt]
   [clojure.spec.alpha :as s]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [deftest is testing]]
   [clojure.walk :as walk]
   [cognitect.anomalies :as anom]
   [integrant.core :as ig]
   [juxt.iota :refer [given]]
   [taoensso.timbre :as log]))

(st/instrument)
(log/set-min-level! :trace)

(test/use-fixtures :each tu/fixture)

(defn- compile-context
  [{:blaze.db/keys [node] ::ts/keys [local] :blaze/keys [value-set-expander]}]
  {:node node :terminology-service local :value-set-expander value-set-expander})

(defn- compile-library
  "Parses `library` and compiles it with `parameters` in the context of
  `system`. Returns an anomaly on errors."
  ([system library]
   (compile-library system library {}))
  ([system library parameters]
   (when-ok [parsed-library (library/parse-library library)]
     (library/compile-library (compile-context system) parsed-library parameters))))

(def ^:private expr-form (comp c/form :expression))

(defn- codeable-concept [system code]
  (type/codeable-concept
   {:coding
    [(type/coding
      {:system (type/uri system)
       :code (type/code code)})]}))

(defn- with-parameter-default
  "Sets the default of the parameter with `name` in the ELM `library` to the
  ELM `expression`, which the CQL translator might not accept, like references
  to other parameters."
  [library name expression]
  (update-in library [:parameters :def]
             (partial mapv #(cond-> % (= name (:name %)) (assoc :default expression)))))

(defn- function-def [name arity]
  (fn [context]
    (core/resolve-function-def context name arity)))

;; 5.1. Library
;;
;; 1. The identifier element defines a unique identifier for this library, and
;;    optionally, a system (or namespace) and version.
;;
;; 2. This is the identifier of the XML schema (and its version) which governs
;;    the structure of this Library.
;;
;; 3. Set of data models referenced in the Expression objects in this knowledge
;;    artifact.
;;
;; 4. A reference to a data model that is used in the artifact, e.g., the Virtual
;;    Medical Record.
;;
;; 5. Set of libraries referenced by this artifact. Components of referenced
;;    libraries may be used within this artifact.
;;
;; 6. A reference to a library whose components can be used within the
;;    artifact.
;;
;; 7. The parameters defined within this library.
;;
;; 8. The code systems defined within this library.
;;
;; 9. The value sets defined within this library.
;;
;; 10. The codes defined within this library.
;;
;; 11. The concepts defined within this library.
;;
;; 12. The contexts used within this library.
;;
;; 13. The statements section contains the expression and function definitions
;;     for the library.
;;
;; A Library is an instance of a CQL-ELM library.
(deftest parse-library-test
  (testing "empty library"
    (given (library/parse-library (t/translate "library Test"))
      :expression-defs := {}
      :function-defs := []
      :parameter-defs := {}))

  (testing "definitions"
    (given (library/parse-library (t/translate "library Test
             using FHIR version '4.0.0'
             parameter Threshold Integer default 1 + 1
             parameter Gender String
             define function Inc(i Integer): i + 1
             context Patient
             define Result: Inc(Threshold)"))
      [:expression-defs "Result" :context] := "Patient"
      [:expression-defs "Result" :expression] := '((fn [i] (add i 1)) (param-ref "Threshold"))
      [:function-defs count] := 1
      [:function-defs 0 :name] := "Inc"
      [:function-defs 0 :expression] := '(add i 1)
      [:parameter-defs "Threshold" :default] := '(add 1 1)
      [:parameter-defs "Gender" :default] := nil))

  (testing "with parse error"
    (given (library/parse-library
            (assoc-in (t/translate "library Test
                        define Result: 1")
                      [:statements :def 0 :expression] #elm/expression-ref "Missing"))
      ::anom/category := ::anom/incorrect
      ::anom/message := "Expression definition `Missing` not found."
      :elm/expression := #elm/expression-ref "Missing"))

  (testing "parameter definitions have a name"
    (is (s/valid? ::parsed-library/parameter-defs
                  {"A" {:name "A" :default '(add 1 1)}}))
    (is (not (s/valid? ::parsed-library/parameter-defs
                       {"A" {}}))))

  (testing "expression definitions have an expression"
    (is (s/valid? ::parsed-library/expression-defs
                  {"A" {:name "A" :context "Patient" :expression '(add 1 1)}}))
    (is (not (s/valid? ::parsed-library/expression-defs
                       {"A" {:name "A" :context "Patient"}}))))

  (testing "function definitions have an expression"
    (is (s/valid? ::parsed-library/function-defs
                  [{:name "A" :context "Patient" :expression '(add 1 1) :operand []}]))
    (is (not (s/valid? ::parsed-library/function-defs
                       [{:name "A" :context "Patient" :operand []}]))))

  (testing "operands of function definitions have a name and a type specifier"
    (let [type-specifier {:type "NamedTypeSpecifier"
                          :name "{urn:hl7-org:elm-types:r1}Integer"}
          function-def {:name "Inc" :context "Patient" :expression '(add i 1)}]
      (is (s/valid? ::parsed-library/function-defs
                    [(assoc function-def :operand [{:name "i" :operandTypeSpecifier type-specifier}])]))
      (is (not (s/valid? ::parsed-library/function-defs
                         [(assoc function-def :operand [{:operandTypeSpecifier type-specifier}])])))
      (is (not (s/valid? ::parsed-library/function-defs
                         [(assoc function-def :operand [{:name "i"}])])))
      (is (not (s/valid? ::parsed-library/function-defs
                         [(assoc function-def :operand [{:name "i" :operandTypeSpecifier {:type "Foo"}}])])))))

  (testing "parsed libraries conform to the spec"
    (is (s/valid? ::c/parsed-library
                  (library/parse-library (t/translate "library Test
                    using FHIR version '4.0.0'
                    parameter Threshold Integer default 1
                    define function Const(): 1
                    define function Inc(i Integer): i + 1
                    context Patient
                    define Result: Inc(Const())"))))))

(deftest compile-library-test
  (testing "empty library"
    (let [library (t/translate "library Test")]
      (with-system [system api-stub/mem-node-config]
        (given (compile-library system library)
          :expression-defs := {}))))

  (testing "one static expression"
    (let [library (t/translate "library Test define Foo: true")]
      (with-system [{:blaze.db/keys [node] :as system} api-stub/mem-node-config]
        (let [{:keys [expression-defs]} (compile-library system library)]
          (given expression-defs
            ["Foo" :context] := "Patient"
            ["Foo" :expression] := true)

          (testing "there are no optimizations available"
            (with-db [db node]
              (is (= expression-defs (library/optimize db expression-defs)))))))))

  (testing "one dynamic expression"
    (let [library (t/translate "library Test
        using FHIR version '4.0.0'
        context Patient
        define Gender: Patient.gender")]
      (with-system [{:blaze.db/keys [node] :as system} api-stub/mem-node-config]
        (let [{:keys [expression-defs]} (compile-library system library)]
          (given expression-defs
            ["Gender" :context] := "Patient"
            ["Gender" expr-form] := '(:gender (singleton-from (retrieve-resource))))

          (testing "there are no references to resolve"
            (is (= expression-defs (library/resolve-all-refs expression-defs))))

          (testing "there are no optimizations available"
            (with-db [db node]
              (is (= expression-defs (library/optimize db expression-defs)))))))))

  (testing "one function"
    (let [library (t/translate "library Test
        using FHIR version '4.0.0'
        context Patient
        define function Gender(P Patient): P.gender
        define InInitialPopulation: Gender(Patient)")]
      (with-system [{:blaze.db/keys [node] :as system} api-stub/mem-node-config]
        (let [{:keys [expression-defs] :as context}
              (compile-library system library)]

          (given expression-defs
            ["InInitialPopulation" :context] := "Patient"
            ["InInitialPopulation" :resultTypeName] := "{http://hl7.org/fhir}AdministrativeGender"
            ["InInitialPopulation" expr-form] := '((fn [P] (:gender P)) (singleton-from (retrieve-resource)))
            ["InInitialPopulation" :expression c/display-form] := '(call "Gender" (singleton-from (retrieve-resource))))

          (given context
            [(function-def "Gender" 1) :context] := "Patient"
            [(function-def "Gender" 1) :resultTypeName] := "{http://hl7.org/fhir}AdministrativeGender"
            [(function-def "Gender" 1) :function #(% "x") c/form] := '((fn [P] (:gender P)) "x")
            [(function-def "Gender" 1) :operand count] := 1
            [(function-def "Gender" 1) :operand 0 :name] := "P"
            [(function-def "Gender" 1) :operand 0 :operandTypeSpecifier :resultTypeName] := "{http://hl7.org/fhir}Patient")

          (testing "there are no references to resolve"
            (is (= expression-defs (library/resolve-all-refs expression-defs))))

          (testing "there are no optimizations available"
            (with-db [db node]
              (is (= expression-defs (library/optimize db expression-defs)))))))))

  (testing "two functions, one calling the other"
    (let [library (t/translate "library Test
        using FHIR version '4.0.0'
        context Patient
        define function Inc(i System.Integer): i + 1
        define function Inc2(i System.Integer): Inc(i) + 1
        define InInitialPopulation: Inc2(1)")]
      (with-system [{:blaze.db/keys [node] :as system} api-stub/mem-node-config]
        (let [{:keys [expression-defs] :as context}
              (compile-library system library)]
          (given expression-defs
            ["InInitialPopulation" :context] := "Patient"
            ["InInitialPopulation" expr-form] := '((fn [i] (add ((fn [i] (add i 1)) i) 1)) 1)
            ["InInitialPopulation" :expression c/display-form] := '(call "Inc2" 1))

          (given context
            [(function-def "Inc" 1) :context] := "Patient"
            [(function-def "Inc" 1) :resultTypeName] := "{urn:hl7-org:elm-types:r1}Integer"
            [(function-def "Inc" 1) :function #(% 1) c/form] := '((fn [i] (add i 1)) 1)
            [(function-def "Inc" 1) :operand count] := 1
            [(function-def "Inc" 1) :operand 0 :name] := "i"
            [(function-def "Inc" 1) :operand 0 :operandTypeSpecifier :resultTypeName] := "{urn:hl7-org:elm-types:r1}Integer"
            [(function-def "Inc2" 1) :context] := "Patient"
            [(function-def "Inc2" 1) :resultTypeName] := "{urn:hl7-org:elm-types:r1}Integer"
            [(function-def "Inc2" 1) :function #(% 1) c/form] := '((fn [i] (add ((fn [i] (add i 1)) i) 1)) 1)
            [(function-def "Inc2" 1) :operand count] := 1
            [(function-def "Inc2" 1) :operand 0 :name] := "i"
            [(function-def "Inc2" 1) :operand 0 :operandTypeSpecifier :resultTypeName] := "{urn:hl7-org:elm-types:r1}Integer")

          (testing "there are no references to resolve"
            (is (= expression-defs (library/resolve-all-refs expression-defs))))

          (testing "there are no optimizations available"
            (with-db [db node]
              (is (= expression-defs (library/optimize db expression-defs)))))))))

  (testing "functions of different arities"
    (let [library (t/translate "library Test
        using FHIR version '4.0.0'
        context Patient
        define function Const(): 1
        define function Inc(i System.Integer): i + 1
        define function Add(i System.Integer, j System.Integer): i + j
        define function Add(i System.Integer, j System.Integer, k System.Integer): { i, j, k }")]
      (with-system [system api-stub/mem-node-config]
        (let [context (compile-library system library)]
          (given context
            [(function-def "Const" 0) :context] := "Patient"
            [(function-def "Const" 0) :resultTypeName] := "{urn:hl7-org:elm-types:r1}Integer"
            [(function-def "Const" 0) :function #(%) c/form] := '((fn [] 1))
            [(function-def "Const" 0) :function #(%) #(core/-eval % {} nil {})] := 1
            [(function-def "Const" 0) :operand count] := 0
            [(function-def "Inc" 1) :context] := "Patient"
            [(function-def "Inc" 1) :resultTypeName] := "{urn:hl7-org:elm-types:r1}Integer"
            [(function-def "Inc" 1) :function #(% 1) c/form] := '((fn [i] (add i 1)) 1)
            [(function-def "Inc" 1) :function #(% 1) #(core/-eval % {} nil {})] := 2
            [(function-def "Inc" 1) :operand count] := 1
            [(function-def "Inc" 1) :operand 0 :name] := "i"
            [(function-def "Inc" 1) :operand 0 :operandTypeSpecifier :resultTypeName] := "{urn:hl7-org:elm-types:r1}Integer"
            [(function-def "Add" 2) :context] := "Patient"
            [(function-def "Add" 2) :resultTypeName] := "{urn:hl7-org:elm-types:r1}Integer"
            [(function-def "Add" 2) :function #(% 1 2) c/form] := '((fn [i j] (add i j)) 1 2)
            [(function-def "Add" 2) :function #(% 1 2) #(core/-eval % {} nil {})] := 3
            [(function-def "Add" 2) :operand count] := 2
            [(function-def "Add" 2) :operand 0 :name] := "i"
            [(function-def "Add" 2) :operand 0 :operandTypeSpecifier :resultTypeName] := "{urn:hl7-org:elm-types:r1}Integer"
            [(function-def "Add" 2) :operand 1 :name] := "j"
            [(function-def "Add" 2) :operand 1 :operandTypeSpecifier :resultTypeName] := "{urn:hl7-org:elm-types:r1}Integer"
            [(function-def "Add" 3) :context] := "Patient"
            [(function-def "Add" 3) :resultTypeSpecifier :type] := "ListTypeSpecifier"
            [(function-def "Add" 3) :resultTypeSpecifier :elementType :name] := "{urn:hl7-org:elm-types:r1}Integer"
            [(function-def "Add" 3) :function #(% 1 2 3) c/form] := '((fn [i j k] [i j k]) 1 2 3)
            [(function-def "Add" 3) :function #(% 1 2 3) #(core/-eval % {} nil {})] := [1 2 3]
            [(function-def "Add" 3) :function #(% 3 1 2) #(core/-eval % {} nil {})] := [3 1 2]
            [(function-def "Add" 3) :operand count] := 3
            [(function-def "Add" 3) :operand 0 :name] := "i"
            [(function-def "Add" 3) :operand 0 :operandTypeSpecifier :resultTypeName] := "{urn:hl7-org:elm-types:r1}Integer"
            [(function-def "Add" 3) :operand 1 :name] := "j"
            [(function-def "Add" 3) :operand 1 :operandTypeSpecifier :resultTypeName] := "{urn:hl7-org:elm-types:r1}Integer"
            [(function-def "Add" 3) :operand 2 :name] := "k"
            [(function-def "Add" 3) :operand 2 :operandTypeSpecifier :resultTypeName] := "{urn:hl7-org:elm-types:r1}Integer")))))

  (testing "calls of functions with the same name but different bodies are different"
    (let [library (fn [type]
                    (t/translate (format "library Test
                      using FHIR version '4.0.0'
                      include FHIRHelpers version '4.0.0'
                      context Patient
                      define function Res(c String): [%s] R where R.id = c
                      define InInitialPopulation: exists Res('a')" type)))]
      (with-system [system api-stub/mem-node-config]
        (let [compile (fn [type]
                        (-> (compile-library system (library type))
                            :expression-defs
                            (get "InInitialPopulation")
                            :expression))
              observation-expr (compile "Observation")
              condition-expr (compile "Condition")]

          (is (not= observation-expr condition-expr))
          (is (not= (c/form observation-expr) (c/form condition-expr)))

          (testing "both have the same display form"
            (is (= '(exists (call "Res" "a"))
                   (c/display-form observation-expr)
                   (c/display-form condition-expr))))))))

  (testing "expressions from Patient context are resolved"
    (let [library (t/translate "library Test
        using FHIR version '4.0.0'
        include FHIRHelpers version '4.0.0'

        context Patient

        define Female:
          Patient.gender = 'female'

        define HasObservation:
          exists [Observation]

        define HasCondition:
          exists [Condition]

        define Inclusion:
          Female and
          HasObservation

        define Exclusion:
          HasCondition

        define InInitialPopulation:
          Inclusion and
          not Exclusion")]
      (with-system [{:blaze.db/keys [node] :as system} api-stub/mem-node-config]
        (let [{:keys [expression-defs]} (compile-library system library)]
          (given expression-defs
            ["InInitialPopulation" :context] := "Patient"
            ["InInitialPopulation" expr-form] :=
            '(and
              (and
               (equal
                (call
                 "ToString"
                 (:gender
                  (singleton-from (retrieve-resource))))
                "female")
               (exists (retrieve-related "Patient" (context-resource) "Observation")))
              (not
               (exists (retrieve-related "Patient" (context-resource) "Condition")))))

          (testing "there are no references to resolve"
            (is (= expression-defs (library/resolve-all-refs expression-defs))))

          (testing "there are no optimizations available"
            (with-db [db node]
              (is (= expression-defs (library/optimize db expression-defs)))))))))

  (testing "Unfiltered expression referencing another Unfiltered expression"
    (let [library (t/translate "library Test
        using FHIR version '4.0.0'

        context Unfiltered

        define A: 1

        define B: A")]
      (with-system [system api-stub/mem-node-config]
        (let [{:keys [expression-defs]} (compile-library system library)]
          (given expression-defs
            ["B" :context] := "Unfiltered"
            ["B" expr-form] := '(expr-ref "A"))

          (testing "the reference is resolved"
            (given (library/resolve-all-refs expression-defs)
              ["B" :expression] := 1))))))

  (testing "references to expressions that are false or null"
    (doseq [[cql form] [["false" false] ["null as Boolean" nil]]]
      (let [library (t/translate (format "library Test
          using FHIR version '4.0.0'

          context Patient

          define A: %s

          define B: A" cql))]
        (with-system [system api-stub/mem-node-config]
          (given (:expression-defs (compile-library system library))
            ["B" expr-form] := form)))))

  (testing "Unfiltered expression referencing a Patient expression"
    (let [library (t/translate "library Test
        using FHIR version '4.0.0'

        context Patient

        define A: Patient.id

        context Unfiltered

        define B: A")]
      (with-system-data [{:blaze.db/keys [node] :as system} api-stub/mem-node-config]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]
          [:put {:fhir/type :fhir/Patient :id "1"}]]]

        (let [{:keys [expression-defs]} (compile-library system library)]
          (given expression-defs
            ["B" :context] := "Unfiltered"
            ["B" expr-form] := '(expr-ref-each "Patient" "A"))

          (testing "the expression is evaluated over all patients"
            (with-db [db node]
              (given (library/eval-unfiltered {:db db
                                               :now (bt/offset-date-time)
                                               :expression-defs expression-defs}
                                              expression-defs)
                ["B" :expression] := ["0" "1"])))))))

  (testing "Unfiltered expression referencing a Patient expression that needs the content of the Patients"
    (let [library (t/translate "library Test
        using FHIR version '4.0.0'
        include FHIRHelpers version '4.0.0'

        context Patient

        define A: Patient.gender = 'female'

        context Unfiltered

        define B: A")]
      (with-system-data [{:blaze.db/keys [node] :as system} api-stub/mem-node-config]
        [[[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "female"}]
          [:put {:fhir/type :fhir/Patient :id "1" :gender #fhir/code "male"}]
          [:put {:fhir/type :fhir/Patient :id "2"}]]]

        (let [{:keys [expression-defs]} (compile-library system library)]
          (with-db [db node]
            (given (library/eval-unfiltered {:db db
                                             :now (bt/offset-date-time)
                                             :expression-defs expression-defs}
                                            expression-defs)
              ["B" :expression] := [true false nil]))))))

  (testing "expressions from Unfiltered context are not resolved"
    (let [library (t/translate "library Test
        using FHIR version '4.0.0'
        include FHIRHelpers version '4.0.0'

        codesystem atc: 'http://fhir.de/CodeSystem/dimdi/atc'

        context Unfiltered

        define TemozolomidRefs:
          [Medication: Code 'L01AX03' from atc] M return 'Medication/' + M.id

        context Patient

        define InInitialPopulation:
          Patient.gender = 'female' and
          exists from [MedicationStatement] M
            where M.medication.reference in TemozolomidRefs")]
      (with-system [{:blaze.db/keys [node] :as system} api-stub/mem-node-config]
        (let [{:keys [expression-defs]} (compile-library system library)]
          (given expression-defs
            ["TemozolomidRefs" :context] := "Unfiltered"
            ["TemozolomidRefs" expr-form] :=
            '(vector-query
              (comp
               (map
                (fn [M]
                  (concatenate "Medication/" (call "ToString" (:id M)))))
               distinct)
              (retrieve
               "Medication"
               [["code" "http://fhir.de/CodeSystem/dimdi/atc|L01AX03"]]))

            ["InInitialPopulation" :context] := "Patient"
            ["InInitialPopulation" expr-form] :=
            '(and
              (equal
               (call
                "ToString"
                (:gender
                 (singleton-from
                  (retrieve-resource))))
               "female")
              (exists
               (eduction-query
                (filter
                 (fn [M]
                   (contains
                    (expr-ref
                     "TemozolomidRefs")
                    (call
                     "ToString"
                     (:reference
                      (:medication
                       M))))))
                (retrieve-related "Patient" (context-resource) "MedicationStatement")))))

          (testing "TemozolomidRefs expression will be resolved"
            (given (library/resolve-all-refs expression-defs)
              ["InInitialPopulation" :context] := "Patient"
              ["InInitialPopulation" expr-form] :=
              '(and
                (equal
                 (call
                  "ToString"
                  (:gender
                   (singleton-from
                    (retrieve-resource))))
                 "female")
                (exists
                 (eduction-query
                  (filter
                   (fn [M]
                     (contains
                      (vector-query
                       (comp
                        (map
                         (fn
                           [M]
                           (concatenate
                            "Medication/"
                            (call
                             "ToString"
                             (:id
                              M)))))
                        distinct)
                       (retrieve
                        "Medication"
                        [["code"
                          "http://fhir.de/CodeSystem/dimdi/atc|L01AX03"]]))
                      (call
                       "ToString"
                       (:reference
                        (:medication
                         M))))))
                  (retrieve-related "Patient" (context-resource) "MedicationStatement"))))))

          (testing "there are no optimizations available"
            (with-db [db node]
              (is (= expression-defs (library/optimize db expression-defs)))))))))

  (testing "expressions without refs are preserved"
    (let [library (t/translate "library Retrieve
        using FHIR version '4.0.0'
        include FHIRHelpers version '4.0.0'

        context Patient

        define InInitialPopulation:
          true

        define AllEncounters:
          [Encounter]

        define Gender:
          Patient.gender")]
      (with-system [{:blaze.db/keys [node] :as system} api-stub/mem-node-config]
        (let [{:keys [expression-defs]} (compile-library system library)]
          (given expression-defs
            ["Patient" :context] := "Patient"
            ["Patient" expr-form] := '(singleton-from (retrieve-resource))
            ["InInitialPopulation" :context] := "Patient"
            ["InInitialPopulation" expr-form] := true
            ["AllEncounters" :context] := "Patient"
            ["AllEncounters" expr-form] := '(retrieve-related "Patient" (context-resource) "Encounter")
            ["Gender" :context] := "Patient"
            ["Gender" expr-form] := '(:gender (singleton-from (retrieve-resource))))

          (testing "there are no references to resolve"
            (is (= expression-defs (library/resolve-all-refs expression-defs))))

          (testing "there are no optimizations available"
            (with-db [db node]
              (is (= expression-defs (library/optimize db expression-defs)))))))))

  (testing "medication reference optimization"
    (testing "with two references"
      (let [library (t/translate "library Retrieve
        using FHIR version '4.0.0'
        include FHIRHelpers version '4.0.0'

        context Patient

        define InInitialPopulation:
          exists from [MedicationAdministration] M
            where M.medication.reference in {'Medication/0', 'Medication/1'}")]
        (with-system [{:blaze.db/keys [node] :as system} api-stub/mem-node-config]
          (let [{:keys [expression-defs]} (compile-library system library)]
            (given expression-defs
              ["InInitialPopulation" :context] := "Patient"
              ["InInitialPopulation" expr-form] :=
              '(exists
                (eduction-query
                 (filter
                  (fn [M]
                    (contains
                     ["Medication/0" "Medication/1"]
                     (call "ToString" (:reference (:medication M))))))
                 (retrieve-related "Patient" (context-resource) "MedicationAdministration"))))

            (testing "there are no references to resolve"
              (is (= expression-defs (library/resolve-all-refs expression-defs))))

            (testing "there are no optimizations available"
              (with-db [db node]
                (given (library/optimize db expression-defs)
                  ["InInitialPopulation" :context] := "Patient"
                  ["InInitialPopulation" expr-form] :=
                  '(exists
                    (eduction-query
                     (matcher [["medication" "Medication/0" "Medication/1"]])
                     (retrieve-related "Patient" (context-resource) "MedicationAdministration"))))))))))

    (testing "with no reference because there are no Medications"
      (let [library (t/translate "library Retrieve
        using FHIR version '4.0.0'
        include FHIRHelpers version '4.0.0'

        codesystem atc: 'http://fhir.de/CodeSystem/bfarm/atc'

        context Unfiltered

        define MedicationRefs:
          from [Medication: Code 'A10BF01' from atc] M
            return 'Medication/' + M.id

        context Patient

        define InInitialPopulation:
          exists from [MedicationAdministration] M
            where M.medication.reference in MedicationRefs")]
        (with-system [{:blaze.db/keys [node] :as system} api-stub/mem-node-config]
          (let [{:keys [expression-defs]} (compile-library system library)]
            (given expression-defs
              ["InInitialPopulation" :context] := "Patient"
              ["InInitialPopulation" expr-form] :=
              '(exists
                (eduction-query
                 (filter
                  (fn [M]
                    (contains
                     (expr-ref "MedicationRefs")
                     (call "ToString" (:reference (:medication M))))))
                 (retrieve-related "Patient" (context-resource) "MedicationAdministration"))))

            (testing "the whole exists expression optimizes to false"
              (with-db [db node]
                (given (->> (library/eval-unfiltered {:db db
                                                      :now (bt/offset-date-time)}
                                                     expression-defs)
                            (library/resolve-all-refs)
                            (library/optimize db))
                  ["InInitialPopulation" :context] := "Patient"
                  ["InInitialPopulation" expr-form] := false))))))

      (testing "with a disjunction of two such queries"
        (let [library (t/translate "library Retrieve
        using FHIR version '4.0.0'
        include FHIRHelpers version '4.0.0'

        codesystem atc: 'http://fhir.de/CodeSystem/bfarm/atc'

        context Unfiltered

        define MedicationRefsA:
          from [Medication: Code 'A10BF01' from atc] M
            return 'Medication/' + M.id

        define MedicationRefsB:
          from [Medication: Code 'A10BB31' from atc] M
            return 'Medication/' + M.id

        context Patient

        define InInitialPopulation:
          exists (from [MedicationAdministration] M
            where M.medication.reference in MedicationRefsA) or
          exists (from [MedicationAdministration] M
            where M.medication.reference in MedicationRefsB)")]
          (with-system [{:blaze.db/keys [node] :as system} api-stub/mem-node-config]
            (let [{:keys [expression-defs]} (compile-library system library)]
              (given expression-defs
                ["InInitialPopulation" :context] := "Patient"
                ["InInitialPopulation" expr-form] :=
                '(or
                  (exists
                   (eduction-query
                    (filter
                     (fn [M]
                       (contains
                        (expr-ref "MedicationRefsA")
                        (call "ToString" (:reference (:medication M))))))
                    (retrieve-related "Patient" (context-resource) "MedicationAdministration")))
                  (exists
                   (eduction-query
                    (filter
                     (fn [M]
                       (contains
                        (expr-ref "MedicationRefsB")
                        (call "ToString" (:reference (:medication M))))))
                    (retrieve-related "Patient" (context-resource) "MedicationAdministration")))))

              (testing "the whole exists expression optimizes to false"
                (with-db [db node]
                  (given (->> (library/eval-unfiltered {:db db
                                                        :now (bt/offset-date-time)}
                                                       expression-defs)
                              (library/resolve-all-refs)
                              (library/optimize db))
                    ["InInitialPopulation" :context] := "Patient"
                    ["InInitialPopulation" expr-form] := false)))))))

      (testing "with the second query having Medication refs"
        (let [library (t/translate "library Retrieve
        using FHIR version '4.0.0'
        include FHIRHelpers version '4.0.0'

        codesystem atc: 'http://fhir.de/CodeSystem/bfarm/atc'

        context Unfiltered

        define MedicationRefsA:
          from [Medication: Code 'A10BF01' from atc] M
            return 'Medication/' + M.id

        context Patient

        define InInitialPopulation:
          exists (from [MedicationAdministration] M
            where M.medication.reference in MedicationRefsA) or
          exists (from [MedicationAdministration] M
            where M.medication.reference in {'Medication/0'})")]
          (with-system [{:blaze.db/keys [node] :as system} api-stub/mem-node-config]
            (let [{:keys [expression-defs]} (compile-library system library)]
              (given expression-defs
                ["InInitialPopulation" :context] := "Patient"
                ["InInitialPopulation" expr-form] :=
                '(or
                  (exists
                   (eduction-query
                    (filter
                     (fn [M]
                       (contains
                        (expr-ref "MedicationRefsA")
                        (call "ToString" (:reference (:medication M))))))
                    (retrieve-related "Patient" (context-resource) "MedicationAdministration")))
                  (exists
                   (eduction-query
                    (filter
                     (fn [M]
                       (contains
                        ["Medication/0"]
                        (call "ToString" (:reference (:medication M))))))
                    (retrieve-related "Patient" (context-resource) "MedicationAdministration")))))

              (testing "the first query optimizes away"
                (with-db [db node]
                  (given (->> (library/eval-unfiltered {:db db
                                                        :now (bt/offset-date-time)}
                                                       expression-defs)
                              (library/resolve-all-refs)
                              (library/optimize db))
                    ["InInitialPopulation" :context] := "Patient"
                    ["InInitialPopulation" expr-form] :=
                    '(exists
                      (eduction-query
                       (matcher [["medication" "Medication/0"]])
                       (retrieve-related "Patient" (context-resource) "MedicationAdministration"))))))))))))

  (testing "with an operator failing on static operands"
    (testing "function"
      (let [library (t/translate "library Test
          define function Error(): singleton from {1, 2}")]
        (with-system [system api-stub/mem-node-config]
          (let [library (compile-library system library)]
            (given-thrown (core/-eval ((:function ((function-def "Error" 0) library))) {} nil nil)
              :message := "More than one element in `SingletonFrom` expression.")))))

    (testing "expression"
      (let [library (t/translate "library Test
          define Error: singleton from {1, 2}")]
        (with-system [system api-stub/mem-node-config]
          (let [{:keys [expression-defs]} (compile-library system library)]
            (given-thrown (core/-eval (get-in expression-defs ["Error" :expression]) {} nil nil)
              :message := "More than one element in `SingletonFrom` expression."))))))

  (testing "with a parameter value an operator fails on"
    (let [library (t/translate "library Test
        parameter Numbers List<Integer>
        define Unused: singleton from Numbers")]
      (with-system [system api-stub/mem-node-config]
        (let [{:keys [expression-defs]} (compile-library system library {"Numbers" [1 2]})]
          (given-thrown (core/-eval (get-in expression-defs ["Unused" :expression]) {} nil nil)
            :message := "More than one element in `SingletonFrom` expression.")))))

  (testing "one parameter"
    (let [library (t/translate "library Test
        using FHIR version '4.0.0'
        include FHIRHelpers version '4.0.0'

        parameter Gender String

        context Patient

        define InInitialPopulation:
          Patient.gender = Gender")]
      (with-system [{:blaze.db/keys [node] :as system} api-stub/mem-node-config]
        (testing "without value"
          (let [{:keys [expression-defs]} (compile-library system library)]
            (given expression-defs
              ["InInitialPopulation" :context] := "Patient"
              ["InInitialPopulation" expr-form] :=
              '(equal
                (call "ToString" (:gender (singleton-from (retrieve-resource))))
                nil))))

        (testing "with supplied value"
          (let [{:keys [expression-defs]} (compile-library system library {"Gender" "female"})]
            (given expression-defs
              ["InInitialPopulation" :context] := "Patient"
              ["InInitialPopulation" expr-form] :=
              '(equal
                (call "ToString" (:gender (singleton-from (retrieve-resource))))
                "female"))

            (testing "there are no references to resolve"
              (is (= expression-defs (library/resolve-all-refs expression-defs))))

            (testing "there are no optimizations available"
              (with-db [db node]
                (is (= expression-defs (library/optimize db expression-defs))))))))))

  (testing "with parameter default"
    (let [library (t/translate "library Test
        parameter \"Measurement Period\" Interval<Date> default Interval[@2020-01-01, @2020-12-31]
        define Period: \"Measurement Period\"
        define PeriodStart: start of \"Measurement Period\"")]
      (with-system [system api-stub/mem-node-config]
        (testing "without value the default is used and folded"
          (given (:expression-defs (compile-library system library))
            ["Period" expr-form] := '(interval #system/date"2020-01-01" #system/date"2020-12-31")
            ["PeriodStart" expr-form] := #system/date"2020-01-01"))

        (testing "a supplied value overrides the default"
          (given (:expression-defs
                  (compile-library system library {"Measurement Period" (interval/interval #system/date"2021-01-01" #system/date"2021-12-31")}))
            ["Period" expr-form] := '(interval #system/date"2021-01-01" #system/date"2021-12-31")
            ["PeriodStart" expr-form] := #system/date"2021-01-01")))))

  (testing "with parameter default referencing another parameter"
    (let [library (-> (t/translate "library Test
                        parameter Start Integer default 1
                        parameter End Integer default 0
                        define Result: End")
                      (with-parameter-default "End" #elm/add [#elm/parameter-ref "Start" #elm/integer "1"]))]
      (with-system [system api-stub/mem-node-config]
        (testing "without values"
          (given (:expression-defs (compile-library system library))
            ["Result" expr-form] := 2))

        (testing "with supplied value of the referenced parameter"
          (given (:expression-defs (compile-library system library {"Start" (int 4)}))
            ["Result" expr-form] := 5)))))

  (testing "with cyclic parameter defaults"
    (let [library (-> (t/translate "library Test
                        parameter A Integer default 0
                        parameter B Integer default 0
                        define Result: A")
                      (with-parameter-default "A" #elm/parameter-ref "B")
                      (with-parameter-default "B" #elm/parameter-ref "A"))]
      (with-system [system api-stub/mem-node-config]
        (given (compile-library system library)
          ::anom/category := ::anom/incorrect
          ::anom/message := "Cyclic reference in the default of parameter `A`."))))

  (testing "with invalid parameter default"
    (let [library (t/translate "library Test
        parameter \"Measurement Start\" Integer default singleton from {1, 2}
        define Start: \"Measurement Start\"")]
      (with-system [system api-stub/mem-node-config]
        (let [{:keys [expression-defs]} (compile-library system library)]
          (given-thrown (core/-eval (get-in expression-defs ["Start" :expression]) {} nil nil)
            :message := "More than one element in `SingletonFrom` expression.")))))

  (testing "query with semi-join"
    (let [library (t/translate "library \"q50-specimen-condition-reference\"
        using FHIR version '4.0.0'
        include FHIRHelpers version '4.0.0'

        context Patient

        define InInitialPopulation:
            exists [Observation] O
              with [Encounter] E
              such that O.encounter.reference = 'Encounter/' + E.id")]
      (with-system [{:blaze.db/keys [node] :as system} api-stub/mem-node-config]
        (let [{:keys [expression-defs] :as context}
              (compile-library system library)]
          (given expression-defs
            ["InInitialPopulation" :context] := "Patient"
            ["InInitialPopulation" expr-form] :=
            '(exists
              (eduction-query
               (filter
                (fn [O]
                  (exists
                   (fn [E]
                     (equal
                      (call
                       "ToString"
                       (:reference
                        (:encounter
                         O)))
                      (concatenate
                       "Encounter/"
                       (call "ToString" (:id E)))))
                   (retrieve-related "Patient" (context-resource) "Encounter"))))
               (retrieve-related "Patient" (context-resource) "Observation"))))

          (given context
            [(function-def "hasDiagnosis" 1) :function] := nil)

          (testing "there are no references to resolve"
            (is (= expression-defs (library/resolve-all-refs expression-defs))))

          (testing "there are no optimizations available"
            (with-db [db node]
              (is (= expression-defs (library/optimize db expression-defs)))))))))

  (testing "query with semi-join using an expression that has to be normalized"
    (let [library (t/translate "library Test
        using FHIR version '4.0.0'
        include FHIRHelpers version '4.0.0'

        context Patient

        define InInitialPopulation:
            exists [Observation] O
              with [Encounter] E
              such that (O.effective as dateTime) during E.period")]
      (with-system [system api-stub/mem-node-config]
        (given (:expression-defs (compile-library system library))
          ["InInitialPopulation" :context] := "Patient"
          ["InInitialPopulation" expr-form first] := 'exists))))

  (testing "timing phrase with quantity offset"
    (let [library (t/translate "library test
        using FHIR version '4.0.0'
        include FHIRHelpers version '4.0.0'

        context Patient

        define InInitialPopulation:
          exists [Observation] O
            where (O.effective as dateTime) within 1 year of (Patient.deceased as dateTime)")]
      (with-system [system api-stub/mem-node-config]
        (let [{:keys [expression-defs]} (compile-library system library)]
          (given expression-defs
            ["InInitialPopulation" :context] := "Patient"
            ["InInitialPopulation" expr-form] :=
            (walk/postwalk-replace
             {'one-year (date-time/period 1 0 0)}
             '(exists
               (eduction-query
                (filter
                 (fn [O]
                   (and
                    (contains
                     (interval
                      elm/date-time
                      true
                      (subtract
                       (call "ToDateTime" (as fhir/dateTime (:deceased (singleton-from (retrieve-resource)))))
                       one-year)
                      (add
                       (call "ToDateTime" (as fhir/dateTime (:deceased (singleton-from (retrieve-resource)))))
                       one-year)
                      true)
                     (call "ToDateTime" (as fhir/dateTime (:effective O))))
                    (not (is-null (as fhir/dateTime (:deceased (singleton-from (retrieve-resource)))))))))
                (retrieve-related "Patient" (context-resource) "Observation")))))))))

  (testing "with related context"
    (let [library (t/translate "library test
        using FHIR version '4.0.0'
        include FHIRHelpers version '4.0.0'

        context Patient

        define \"name-133756\":
          singleton from ([Patient])

        define InInitialPopulation:
          [\"name-133756\" -> Observation]")]
      (with-system [{:blaze.db/keys [node] :as system} api-stub/mem-node-config]
        (let [{:keys [expression-defs]} (compile-library system library)]
          (given expression-defs
            ["InInitialPopulation" :context] := "Patient"
            ["InInitialPopulation" expr-form] :=
            '(retrieve-related
              "Patient"
              (singleton-from
               (retrieve-resource))
              "Observation"))

          (testing "there are no references to resolve"
            (is (= expression-defs (library/resolve-all-refs expression-defs))))

          (testing "there are no optimizations available"
            (with-db [db node]
              (is (= expression-defs (library/optimize db expression-defs)))))))))

  (testing "retrieve with static concept"
    (let [library (t/translate "library test
        using FHIR version '4.0.0'
        include FHIRHelpers version '4.0.0'

        codesystem icd10: 'http://hl7.org/fhir/sid/icd-10'
        codesystem sct: 'http://snomed.info/sct'

        code \"ICD-10: C61\": 'C61' from icd10
        code \"SNOMED: 254900004\": '254900004' from sct

        concept prostata: {\"ICD-10: C61\", \"SNOMED: 254900004\"}

        define InInitialPopulation:
          exists [Condition: prostata]")]
      (with-system [system api-stub/mem-node-config]
        (let [{:keys [expression-defs]} (compile-library system library)]
          (given expression-defs
            ["InInitialPopulation" :context] := "Patient"
            ["InInitialPopulation" expr-form] :=
            '(exists
              (retrieve-related "Patient" (context-resource)
                                "Condition"
                                [["code"
                                  "http://hl7.org/fhir/sid/icd-10|C61"
                                  "http://snomed.info/sct|254900004"]])))

          (testing "there are no references to resolve"
            (is (= expression-defs (library/resolve-all-refs expression-defs))))))))

  (testing "and expression"
    (let [library (t/translate "library test
        using FHIR version '4.0.0'
        include FHIRHelpers version '4.0.0'

        context Patient

        define InInitialPopulation:
          exists [Observation] and
          exists [Condition] and
          exists [Encounter] and
          exists [Specimen]")]
      (with-system [{:blaze.db/keys [node] :as system} api-stub/mem-node-config]
        (let [{:keys [expression-defs]} (compile-library system library)]
          (given expression-defs
            ["InInitialPopulation" :context] := "Patient"
            ["InInitialPopulation" expr-form] :=
            '(and
              (and
               (and
                (exists (retrieve-related "Patient" (context-resource) "Observation"))
                (exists (retrieve-related "Patient" (context-resource) "Condition")))
               (exists (retrieve-related "Patient" (context-resource) "Encounter")))
              (exists (retrieve-related "Patient" (context-resource) "Specimen"))))

          (testing "there are no references to resolve"
            (is (= expression-defs (library/resolve-all-refs expression-defs))))

          (testing "there are no optimizations available"
            (with-db [db node]
              (is (= expression-defs (library/optimize db expression-defs)))))))))

  (testing "and expression with named expressions"
    (let [library (t/translate "library test
        using FHIR version '4.0.0'
        include FHIRHelpers version '4.0.0'

        context Patient

        define Criterion_1:
          exists [Observation] and
          exists [Condition]

        define Criterion_2:
          exists [Encounter] and
          exists [Specimen]

        define InInitialPopulation:
          Criterion_1 and
          Criterion_2")]
      (with-system [{:blaze.db/keys [node] :as system} api-stub/mem-node-config]
        (let [{:keys [expression-defs]} (compile-library system library)
              in-initial-population (get expression-defs "InInitialPopulation")]

          (testing "after compilation the named expressions are resolved
                    the structure however is retained
                    so the and-expressions are still binary"
            (given in-initial-population
              :context := "Patient"
              expr-form :=
              '(and
                (and
                 (exists (retrieve-related "Patient" (context-resource) "Observation"))
                 (exists (retrieve-related "Patient" (context-resource) "Condition")))
                (and
                 (exists (retrieve-related "Patient" (context-resource) "Encounter"))
                 (exists (retrieve-related "Patient" (context-resource) "Specimen"))))))

          (testing "after attaching the cache we get one single, flat and-expression"
            (with-redefs [ec/get (fn [_ _])]
              (let [{:keys [expression]} in-initial-population]
                (given (st/with-instrument-disabled (c/attach-cache expression ::cache))
                  [0 c/form] :=
                  '(and
                    (exists (retrieve-related "Patient" (context-resource) "Observation"))
                    (exists (retrieve-related "Patient" (context-resource) "Condition"))
                    (exists (retrieve-related "Patient" (context-resource) "Encounter"))
                    (exists (retrieve-related "Patient" (context-resource) "Specimen")))))))

          (testing "there are no references to resolve"
            (is (= expression-defs (library/resolve-all-refs expression-defs))))

          (testing "there are no optimizations available"
            (with-db [db node]
              (is (= expression-defs (library/optimize db expression-defs)))))))))

  (testing "or expression"
    (let [library (t/translate "library test
        using FHIR version '4.0.0'
        include FHIRHelpers version '4.0.0'

        context Patient

        define InInitialPopulation:
          exists [Observation] or
          exists [Condition] or
          exists [Encounter] or
          exists [Specimen]")]
      (with-system [{:blaze.db/keys [node] :as system} api-stub/mem-node-config]
        (let [{:keys [expression-defs]} (compile-library system library)]
          (given expression-defs
            ["InInitialPopulation" :context] := "Patient"
            ["InInitialPopulation" expr-form] :=
            '(or
              (or
               (or
                (exists (retrieve-related "Patient" (context-resource) "Observation"))
                (exists (retrieve-related "Patient" (context-resource) "Condition")))
               (exists (retrieve-related "Patient" (context-resource) "Encounter")))
              (exists (retrieve-related "Patient" (context-resource) "Specimen"))))

          (testing "there are no references to resolve"
            (is (= expression-defs (library/resolve-all-refs expression-defs))))

          (testing "there are no optimizations available"
            (with-db [db node]
              (is (= expression-defs (library/optimize db expression-defs)))))))))

  (testing "or expression with named expressions"
    (let [library (t/translate "library test
        using FHIR version '4.0.0'
        include FHIRHelpers version '4.0.0'

        context Patient

        define Criterion_1:
          exists [Observation] or
          exists [Condition]

        define Criterion_2:
          exists [Encounter] or
          exists [Specimen]

        define InInitialPopulation:
          Criterion_1 or
          Criterion_2")]
      (with-system [{:blaze.db/keys [node] :as system} api-stub/mem-node-config]
        (let [{:keys [expression-defs]} (compile-library system library)
              in-initial-population (get expression-defs "InInitialPopulation")]

          (testing "after compilation the named expressions are resolved
                    the structure however is retained
                    so the or-expressions are still binary"
            (given in-initial-population
              :context := "Patient"
              expr-form :=
              '(or
                (or
                 (exists (retrieve-related "Patient" (context-resource) "Observation"))
                 (exists (retrieve-related "Patient" (context-resource) "Condition")))
                (or
                 (exists (retrieve-related "Patient" (context-resource) "Encounter"))
                 (exists (retrieve-related "Patient" (context-resource) "Specimen"))))))

          (testing "after attaching the cache we get one single, flat or-expression"
            (with-redefs [ec/get (fn [_ _])]
              (let [{:keys [expression]} in-initial-population]
                (given (st/with-instrument-disabled (c/attach-cache expression ::cache))
                  [0 c/form] :=
                  '(or
                    (exists (retrieve-related "Patient" (context-resource) "Observation"))
                    (exists (retrieve-related "Patient" (context-resource) "Condition"))
                    (exists (retrieve-related "Patient" (context-resource) "Encounter"))
                    (exists (retrieve-related "Patient" (context-resource) "Specimen")))))))

          (testing "there are no references to resolve"
            (is (= expression-defs (library/resolve-all-refs expression-defs))))

          (testing "there are no optimizations available"
            (with-db [db node]
              (is (= expression-defs (library/optimize db expression-defs)))))))))

  (testing "mixed and and or expressions"
    (let [library (t/translate "library test
        using FHIR version '4.0.0'
        include FHIRHelpers version '4.0.0'

        context Patient

        define Criterion_1:
          exists [Observation] or
          exists [Condition]

        define Criterion_2:
          exists [Encounter] or
          exists [Specimen]

        define InInitialPopulation:
          Criterion_1 and
          Criterion_2")]
      (with-system [{:blaze.db/keys [node] :as system} api-stub/mem-node-config]
        (let [{:keys [expression-defs]} (compile-library system library)
              in-initial-population (get expression-defs "InInitialPopulation")]

          (testing "after compilation the named expressions are resolved
                    the structure however is retained
                    so the or-expressions are still binary"
            (given in-initial-population
              :context := "Patient"
              expr-form :=
              '(and
                (or
                 (exists (retrieve-related "Patient" (context-resource) "Observation"))
                 (exists (retrieve-related "Patient" (context-resource) "Condition")))
                (or
                 (exists (retrieve-related "Patient" (context-resource) "Encounter"))
                 (exists (retrieve-related "Patient" (context-resource) "Specimen"))))))

          (testing "after attaching the cache the expressions don't change"
            (with-redefs [ec/get (fn [_ _])]
              (let [{:keys [expression]} in-initial-population]
                (given (st/with-instrument-disabled (c/attach-cache expression ::cache))
                  [0 c/form] :=
                  '(and
                    (or
                     (exists (retrieve-related "Patient" (context-resource) "Observation"))
                     (exists (retrieve-related "Patient" (context-resource) "Condition")))
                    (or
                     (exists (retrieve-related "Patient" (context-resource) "Encounter"))
                     (exists (retrieve-related "Patient" (context-resource) "Specimen"))))))))

          (testing "there are no references to resolve"
            (is (= expression-defs (library/resolve-all-refs expression-defs))))

          (testing "there are no optimizations available"
            (with-db [db node]
              (is (= expression-defs (library/optimize db expression-defs)))))))))

  (testing "Equivalent on Concept"
    (let [library (t/translate "library test
        using FHIR version '4.0.0'
        include FHIRHelpers version '4.0.0'

        codesystem IdentifierType: 'http://fhir.de/CodeSystem/identifier-type-de-basis'

        context Patient

        define InInitialPopulation:
          Patient.identifier.where(type ~ Code 'GKV' from IdentifierType).exists()")]
      (with-system [{:blaze.db/keys [node] :as system} api-stub/mem-node-config]
        (let [{:keys [expression-defs]} (compile-library system library)]
          (given expression-defs
            ["InInitialPopulation" :context] := "Patient"
            ["InInitialPopulation" expr-form] :=
            '(exists
              (eduction-query
               (filter
                (fn ["$this"]
                  (equivalent
                   (call
                    "ToConcept"
                    (:type
                     (ref "$this")))
                   (concept
                    (code
                     "http://fhir.de/CodeSystem/identifier-type-de-basis"
                     nil
                     "GKV")))))
               (:identifier
                (singleton-from
                 (retrieve-resource))))))

          (testing "there are no references to resolve"
            (is (= expression-defs (library/resolve-all-refs expression-defs))))

          (testing "there are no optimizations available"
            (with-db [db node]
              (is (= expression-defs (library/optimize db expression-defs)))))))))

  (testing "Retrieve on primary code"
    (let [library (t/translate "library test
        using FHIR version '4.0.0'
        include FHIRHelpers version '4.0.0'

        codesystem loinc: 'http://loinc.org'

        context Patient

        define InInitialPopulation:
          exists [Observation: Code '788-0' from loinc]")]
      (with-system-data [{:blaze.db/keys [node] :as system} api-stub/mem-node-config]
        [[[:put {:fhir/type :fhir/Observation :id "0"
                 :code (codeable-concept "http://loinc.org" "788-0")}]]]

        (let [{:keys [expression-defs]} (compile-library system library)]
          (given expression-defs
            ["InInitialPopulation" :context] := "Patient"
            ["InInitialPopulation" expr-form] :=
            '(exists
              (retrieve-related "Patient" (context-resource) "Observation" [["code" "http://loinc.org|788-0"]])))

          (testing "there are no references to resolve"
            (is (= expression-defs (library/resolve-all-refs expression-defs))))

          (testing "there are no optimizations available"
            (with-db [db node]
              (is (= expression-defs (library/optimize db expression-defs))))))))

    (testing "and no available Observations"
      (let [library (t/translate "library test
        using FHIR version '4.0.0'
        include FHIRHelpers version '4.0.0'

        codesystem loinc: 'http://loinc.org'

        context Patient

        define InInitialPopulation:
          exists [Observation: Code '788-0' from loinc]")]
        (with-system [{:blaze.db/keys [node] :as system} api-stub/mem-node-config]
          (let [{:keys [expression-defs]} (compile-library system library)]
            (given expression-defs
              ["InInitialPopulation" :context] := "Patient"
              ["InInitialPopulation" expr-form] :=
              '(exists
                (retrieve-related "Patient" (context-resource) "Observation" [["code" "http://loinc.org|788-0"]])))

            (testing "there are no references to resolve"
              (is (= expression-defs (library/resolve-all-refs expression-defs))))

            (testing "the whole expression will be optimized to false"
              (with-db [db node]
                (given (library/optimize db expression-defs)
                  ["InInitialPopulation" :context] := "Patient"
                  ["InInitialPopulation" expr-form] := false)))))))

    (testing "with value set"
      (let [library (t/translate "library test
        using FHIR version '4.0.0'
        include FHIRHelpers version '4.0.0'

        valueset vs: 'http://fhir.org/VCL?v1=(http://system-115910)*'

        context Patient

        define InInitialPopulation:
          exists [Condition: vs]")]
        (with-system-data [{:blaze.db/keys [node] :as system} api-stub/mem-node-config]
          [[[:put {:fhir/type :fhir/CodeSystem :id "0"
                   :url #fhir/uri "http://system-115910"
                   :content #fhir/code "complete"
                   :concept
                   [{:fhir/type :fhir.CodeSystem/concept
                     :code #fhir/code "code-115927"}
                    {:fhir/type :fhir.CodeSystem/concept
                     :code #fhir/code "code-140541"}]}]]
           [[:put {:fhir/type :fhir/Condition :id "0"
                   :code (codeable-concept "http://system-115910" "code-115927")}]]]

          (let [{:keys [expression-defs]} (compile-library system library)]
            (given expression-defs
              ["InInitialPopulation" :context] := "Patient"
              ["InInitialPopulation" expr-form] :=
              '(exists
                (retrieve-related "Patient" (context-resource) "Condition" [["code" "http://system-115910|code-115927"
                                                                             "http://system-115910|code-140541"]])))

            (testing "there are no references to resolve"
              (is (= expression-defs (library/resolve-all-refs expression-defs))))

            (testing "there are no optimizations available"
              (with-db [db node]
                (is (= expression-defs (library/optimize db expression-defs))))))))))

  (testing "query with where clause"
    (let [library (t/translate "library test
        using FHIR version '4.0.0'
        include FHIRHelpers version '4.0.0'

        codesystem loinc: 'http://loinc.org'
        code body_weight: '29463-7' from loinc

        context Patient

        define InInitialPopulation:
          exists [Observation: body_weight] O where O.value < 3.3 'kg'")]
      (with-system-data [{:blaze.db/keys [node] :as system} api-stub/mem-node-config]
        [[[:put {:fhir/type :fhir/Observation :id "0"
                 :code (codeable-concept "http://loinc.org" "29463-7")}]]]

        (let [{:keys [expression-defs]} (compile-library system library)]
          (given expression-defs
            ["InInitialPopulation" :context] := "Patient"
            ["InInitialPopulation" expr-form] :=
            '(exists
              (eduction-query
               (filter
                (fn [O]
                  (less (call "ToQuantity" (as fhir/Quantity (:value O)))
                        (quantity 3.3M "kg"))))
               (retrieve-related "Patient" (context-resource) "Observation" [["code" "http://loinc.org|29463-7"]]))))

          (testing "there are no references to resolve"
            (is (= expression-defs (library/resolve-all-refs expression-defs))))

          (testing "there are no optimizations available"
            (with-db [db node]
              (is (= expression-defs (library/optimize db expression-defs))))))))

    (testing "and no available Observations"
      (let [library (t/translate "library test
        using FHIR version '4.0.0'
        include FHIRHelpers version '4.0.0'

        codesystem loinc: 'http://loinc.org'
        code body_weight: '29463-7' from loinc

        context Patient

        define InInitialPopulation:
          exists [Observation: body_weight] O where O.value < 3.3 'kg'")]
        (with-system [{:blaze.db/keys [node] :as system} api-stub/mem-node-config]
          (let [{:keys [expression-defs]} (compile-library system library)]
            (given expression-defs
              ["InInitialPopulation" :context] := "Patient"
              ["InInitialPopulation" expr-form] :=
              '(exists
                (eduction-query
                 (filter
                  (fn [O]
                    (less (call "ToQuantity" (as fhir/Quantity (:value O)))
                          (quantity 3.3M "kg"))))
                 (retrieve-related "Patient" (context-resource) "Observation" [["code" "http://loinc.org|29463-7"]]))))

            (testing "there are no references to resolve"
              (is (= expression-defs (library/resolve-all-refs expression-defs))))

            (testing "the whole expression will be optimized to false"
              (with-db [db node]
                (given (library/optimize db expression-defs)
                  ["InInitialPopulation" :context] := "Patient"
                  ["InInitialPopulation" expr-form] := false))))))))

  (testing "FHIR Period and overlaps"
    (let [library (t/translate "library test
        using FHIR version '4.0.0'
        include FHIRHelpers version '4.0.0'

        codesystem snomed: 'http://snomed.info/sct'

        context Patient

        define InInitialPopulation:
          exists
            from [Procedure: Code '431182000' from snomed] P
            where P.performed overlaps Interval[@2020-02-01, @2020-06-01]")]
      (with-system [system api-stub/mem-node-config]
        (let [{:keys [expression-defs]} (compile-library system library)]
          (given expression-defs
            ["InInitialPopulation" :context] := "Patient"
            ["InInitialPopulation" expr-form] :=
            '(exists
              (eduction-query
               (filter
                (fn
                  [P]
                  (overlaps
                   (call
                    "ToInterval"
                    (as
                     fhir/Period
                     (:performed
                      P)))
                   (interval
                    #system/date-time"2020-02-01"
                    #system/date-time"2020-06-01"))))
               (retrieve-related "Patient" (context-resource)
                                 "Procedure"
                                 [["code"
                                   "http://snomed.info/sct|431182000"]]))))))))

  (testing "valueset"
    (let [library (t/translate "library test
        using FHIR version '4.0.0'
        include FHIRHelpers version '4.0.0'

        valueset FemaleAdministrativeSex:
          'urn:oid:2.16.840.1.113883.3.560.100.2'

        context Patient

        define InInitialPopulation:
          Patient.gender in FemaleAdministrativeSex")]
      (with-system-data [system api-stub/mem-node-config]
        [[[:put {:fhir/type :fhir/ValueSet :id "0"
                 :url #fhir/uri "urn:oid:2.16.840.1.113883.3.560.100.2"
                 :compose
                 {:fhir/type :fhir.ValueSet/compose
                  :include
                  [{:fhir/type :fhir.ValueSet.compose/include
                    :system #fhir/uri "http://hl7.org/fhir/administrative-gender"
                    :concept
                    [{:fhir/type :fhir.ValueSet.compose.include/concept
                      :code #fhir/code "female"}]}]}
                 :expansion
                 {:fhir/type :fhir.ValueSet/expansion
                  :identifier #fhir/uri "urn:uuid:b01db38a-3ec8-4167-a279-0bb1200624a8"
                  :timestamp #fhir/dateTime #system/date-time "1970-01-01T00:00:00Z"
                  :contains
                  [{:fhir/type :fhir.ValueSet.expansion/contains
                    :system #fhir/uri "http://hl7.org/fhir/administrative-gender"
                    :code #fhir/code "female"}]}}]]]

        (let [{:keys [expression-defs]} (compile-library system library)]
          (given expression-defs
            ["InInitialPopulation" :context] := "Patient"
            ["InInitialPopulation" expr-form] :=
            '(in-value-set
              (call "ToString" (:gender (singleton-from (retrieve-resource))))
              (value-set "urn:oid:2.16.840.1.113883.3.560.100.2"))))))))

(deftest eval-unfiltered-test
  (testing "results can be used after the scope of the database value has ended"
    (let [library (t/translate "library Test
        using FHIR version '4.0.0'

        context Unfiltered

        define Observations: [Observation]

        define ObservationLists: { [Observation] }")]
      (with-system-data [{:blaze.db/keys [node] :as system} api-stub/mem-node-config]
        [[[:put {:fhir/type :fhir/Observation :id "0"}]]]

        (let [{:keys [expression-defs]} (compile-library system library)
              expression-defs @(d/with-db node
                                 #(ac/completed-future
                                   (library/eval-unfiltered
                                    {:db % :now (bt/offset-date-time)}
                                    expression-defs)))]

          (testing "a retrieve"
            (is (= ["0"] (into [] (map :id) (get-in expression-defs ["Observations" :expression])))))

          (testing "a list of retrieves"
            (is (= [["0"]] (mapv #(into [] (map :id) %) (get-in expression-defs ["ObservationLists" :expression]))))))))))

(defn- compile-retrieve
  "Compiles a library with the expression definition `X`, a retrieve of
  Observations with `codes` in the context with `context-name`."
  [system context-name codes]
  (compile-library
   system
   (t/translate
    (format "library Test
             using FHIR version '4.0.0'

             codesystem sys: 'sys'
             code A: 'a' from sys
             code B: 'b' from sys

             parameter P List<Code>

             context %s

             define Codes: {A}

             define X: [Observation: %s]" context-name codes))))

(deftest compile-retrieve-codes-test
  (with-system [system api-stub/mem-node-config]
    (testing "codes can be static expressions"
      (doseq [[codes clause]
              {"{A, B}" ["code" "sys|a" "sys|b"]
               "{A} union {B}" ["code" "sys|a" "sys|b"]
               "{A, B} except {B}" ["code" "sys|a"]
               "{A, B} intersect {B}" ["code" "sys|b"]
               "distinct {A, A}" ["code" "sys|a"]
               "flatten {{A}, {B}}" ["code" "sys|a" "sys|b"]
               "if true then {A} else {B}" ["code" "sys|a"]
               "First({A, B})" ["code" "sys|a"]
               "Last({A, B})" ["code" "sys|b"]
               "{A, B}[1]" ["code" "sys|b"]
               "ToConcept(A).codes" ["code" "sys|a"]}]
        (testing codes
          (given (:expression-defs (compile-retrieve system "Patient" codes))
            ["X" expr-form] :=
            (list 'retrieve-related "Patient" '(context-resource) "Observation" [clause])))))

    (testing "codes without a system match codes without a system"
      (doseq [codes ["{Code{code: 'A'}}" "Code{code: 'A'}" "{Code{system: null, code: 'A'}}"]]
        (testing codes
          (given (:expression-defs (compile-retrieve system "Patient" codes))
            ["X" expr-form] :=
            '(retrieve-related "Patient" (context-resource) "Observation" [["code" "|A"]]))

          (given (:expression-defs (compile-retrieve system "Unfiltered" codes))
            ["X" expr-form] := '(retrieve "Observation" [["code" "|A"]])))))

    (testing "codes depending on parameters, expression definitions or resources aren't static"
      (doseq [codes ["P"
                     "Codes"
                     "if exists [Condition] then {A} else {B}"
                     "if exists [Condition: A] then {A} else {B}"]]
        (testing codes
          (given (compile-retrieve system "Patient" codes)
            ::anom/category := ::anom/unsupported
            ::anom/message :# "Unsupported dynamic codes expression .* in Retrieve expression."))))))

(def ^:private cache-config
  (assoc
   api-stub/mem-node-config
   ::expr/cache
   {:node (ig/ref :blaze.db/node)
    :executor (ig/ref :blaze.test/manual-executor)}
   :blaze.test/manual-executor {}))

(def ^:private exists-function-libraries
  "Definitions with an exists in a function called by `X`, which is true for
  Patient 0, mapped to the number of Bloom filters `X` can use."
  {"context Patient
    define function F(): exists [Observation]
    define X: F()"
   1

   "context Patient
    define function F(x Integer): x = 1 and exists [Observation]
    define X: F(1)"
   1

   "context Patient
    define function F(l List<Observation>): exists l
    define X: F([Observation])"
   0

   "context Patient
    define function F(\"my list\" List<Observation>): exists \"my list\"
    define X: F([Observation])"
   0

   "context Patient
    define function F(s String): exists ([Observation] O where O.status.value = s)
    define X: F('final')"
   0

   "context Patient
    define function G(): exists [Observation]
    define function F(l List<Observation>): G() and exists l
    define X: F([Observation])"
   1

   "context Unfiltered
    define function F(): exists [Organization]
    context Patient
    define X: F()"
   0

   "context Patient
    define Conditions: [Condition]
    context Unfiltered
    define function F(): exists flatten Conditions
    context Patient
    define X: F()"
   0})

(deftest attach-cache-exists-function-test
  (doseq [[definitions num-filters] exists-function-libraries]
    (testing definitions
      (with-system-data [{:blaze.db/keys [node] ::expr/keys [cache]
                          executor :blaze.test/manual-executor :as system} cache-config]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]
          [:put {:fhir/type :fhir/Observation :id "0" :status #fhir/code "final"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

        (let [library (t/translate (str "library Test using FHIR version '4.0.0' " definitions))
              expression-defs (library/resolve-all-refs (:expression-defs (compile-library system library)))
              expr (get-in expression-defs ["X" :expression])]

          ;; ensure Bloom filters are available
          (c/attach-cache expr cache)
          (run-all! executor)

          ;; none of the resources belong to Patient 0
          @(d/transact node [[:put {:fhir/type :fhir/Organization :id "0"}]
                             [:put {:fhir/type :fhir/Patient :id "1"}]
                             [:put {:fhir/type :fhir/Condition :id "0"
                                    :subject #fhir/Reference{:reference #fhir/string "Patient/1"}}]])

          (with-db [db node]
            (let [[cached-expr bloom-filters] (c/attach-cache expr cache)
                  context {:db db :now (bt/offset-date-time) :expression-defs expression-defs}
                  patient (cr/mk-resource db (d/resource-handle db "Patient" "0"))]
              (is (= num-filters (count bloom-filters)))
              (is (true? (expr/eval context expr patient)))
              (is (true? (expr/eval context cached-expr patient))))))))))

(def ^:private library-patient-criteria
  "library Retrieve
  using FHIR version '4.0.0'
  include FHIRHelpers version '4.0.0'

  valueset vs: 'http://fhir.org/VCL?v1=(http://system-115910)*'

  parameter Gender String default 'other'

  context Unfiltered

  define HasOrganization:
    exists [Organization]

  context Patient

  define Criterion:
    Patient.gender = 'female' or
    Patient.gender = 'male'

  define Reference:
    Criterion

  define Parameter:
    Patient.gender = Gender

  define Leftover:
    Criterion and
    HasOrganization and
    exists [Observation: vs]

  define NoGender:
    exists [Observation]")

(def ^:private type-query-clauses
  (comp d/query-clauses :type-query))

(def ^:private leftover-form
  (comp c/form :leftover))

(deftest optimize-patient-criteria-test
  (with-system-data [{:blaze.db/keys [node] :as system} api-stub/mem-node-config]
    [[[:put {:fhir/type :fhir/CodeSystem :id "0"
             :url #fhir/uri "http://system-115910"
             :content #fhir/code "complete"
             :concept
             [{:fhir/type :fhir.CodeSystem/concept
               :code #fhir/code "code-115927"}]}]]
     [[:put {:fhir/type :fhir/Observation :id "0"
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:system #fhir/uri "http://system-115910"
                  :code #fhir/code "code-115927"}]}}]]]

    (let [context (compile-context system)
          optimize (partial library/optimize-patient-criteria context)
          {:keys [expression-defs]} (compile-library system (t/translate library-patient-criteria))]

      (testing "a criterion consisting of gender comparisons is covered by a type query"
        (given (optimize expression-defs #{"Criterion"})
          ["Criterion" :name] := "Criterion"
          ["Criterion" :context] := "Patient"
          ["Criterion" type-query-clauses] := [["gender" "female" "male"]]
          ["Criterion" leftover-form] := true))

      (testing "references to other definitions are already resolved"
        (given (optimize expression-defs #{"Reference"})
          ["Reference" type-query-clauses] := [["gender" "female" "male"]]
          ["Reference" leftover-form] := true))

      (testing "the value of a parameter is used"
        (testing "the default"
          (given (optimize expression-defs #{"Parameter"})
            ["Parameter" type-query-clauses] := [["gender" "other"]]
            ["Parameter" leftover-form] := true))

        (testing "the supplied value"
          (given (optimize (:expression-defs (compile-library system (t/translate library-patient-criteria)
                                                              {"Gender" "unknown"}))
                           #{"Parameter"})
            ["Parameter" type-query-clauses] := [["gender" "unknown"]]
            ["Parameter" leftover-form] := true)))

      (testing "with other conditions"
        (let [optimized-defs (optimize expression-defs #{"Leftover"})]
          (given optimized-defs
            ["Leftover" type-query-clauses] := [["gender" "female" "male"]]
            ["Leftover" leftover-form] :=
            '(and
              (expr-ref "HasOrganization")
              (exists
               (retrieve-related "Patient" (context-resource) "Observation"
                                 [["code" "http://system-115910|code-115927"]]))))

          (testing "the leftover shows the value set"
            (given optimized-defs
              ["Leftover" :leftover c/display-form] :=
              '(and
                (expr-ref "HasOrganization")
                (exists
                 (retrieve-related "Patient" (context-resource) "Observation"
                                   [["code:in" "http://fhir.org/VCL?v1=(http://system-115910)*"]])))))

          (testing "the references of both the expression and the leftover can be resolved"
            (with-db [db node]
              (let [resolved-defs (-> (library/eval-unfiltered {:db db
                                                                :now (bt/offset-date-time)
                                                                :expression-defs expression-defs}
                                                               expression-defs)
                                      (optimize #{"Leftover"})
                                      (library/resolve-all-refs))]
                (given resolved-defs
                  ["Leftover" type-query-clauses] := [["gender" "female" "male"]]
                  ["Leftover" expr-form] :=
                  '(and
                    (and
                     (or
                      (equal (call "ToString" (:gender (singleton-from (retrieve-resource)))) "female")
                      (equal (call "ToString" (:gender (singleton-from (retrieve-resource)))) "male"))
                     false)
                    (exists
                     (retrieve-related "Patient" (context-resource) "Observation"
                                       [["code" "http://system-115910|code-115927"]])))
                  ["Leftover" leftover-form] :=
                  '(and
                    false
                    (exists
                     (retrieve-related "Patient" (context-resource) "Observation"
                                       [["code" "http://system-115910|code-115927"]]))))

                (testing "and both can be optimized"
                  (given (library/optimize db resolved-defs)
                    ["Leftover" type-query-clauses] := [["gender" "female" "male"]]
                    ["Leftover" expr-form] := false
                    ["Leftover" leftover-form] := false)))))))

      (testing "the expression stays as it is"
        (is (= (get-in expression-defs ["Criterion" :expression])
               (get-in (optimize expression-defs #{"Criterion"}) ["Criterion" :expression]))))

      (testing "a definition without gender comparison stays as it is"
        (is (= expression-defs (optimize expression-defs #{"NoGender"}))))

      (testing "a definition in the Unfiltered context stays as it is"
        (is (= expression-defs (optimize expression-defs #{"HasOrganization"}))))

      (testing "only definitions with the given names are changed"
        (is (= (dissoc expression-defs "Reference")
               (dissoc (optimize expression-defs #{"Reference"}) "Reference")))
        (is (= expression-defs (optimize expression-defs #{}))))

      (testing "names without definition are ignored"
        (is (= expression-defs (optimize expression-defs #{"Unknown"}))))

      (testing "an anomaly of the query compilation is returned"
        (with-redefs [d/compile-type-query (fn [_ _ _] (ba/fault "msg-101652"))]
          (given (optimize expression-defs #{"Criterion"})
            ::anom/category := ::anom/fault
            ::anom/message := "msg-101652")))))

  (testing "definitions in other contexts stay as they are"
    (with-system [system api-stub/mem-node-config]
      (let [{:keys [expression-defs]}
            (compile-library system (t/translate "library Retrieve
              using FHIR version '4.0.0'
              include FHIRHelpers version '4.0.0'

              context Practitioner

              define InInitialPopulation:
                Practitioner.gender = 'female'"))]
        (is (= expression-defs
               (library/optimize-patient-criteria
                (compile-context system) expression-defs #{"InInitialPopulation"})))))))
