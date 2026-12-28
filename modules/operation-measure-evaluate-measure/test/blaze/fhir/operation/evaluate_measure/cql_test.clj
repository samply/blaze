(ns blaze.fhir.operation.evaluate-measure.cql-test
  (:require
   [blaze.anomaly :as ba :refer [when-ok]]
   [blaze.anomaly-spec]
   [blaze.cql.translator :as cql-translator]
   [blaze.db.api :as d]
   [blaze.db.api-stub :as api-stub :refer [with-db with-system-data]]
   [blaze.elm.compiler.library :as library]
   [blaze.elm.compiler.library-spec]
   [blaze.elm.expression :as expr]
   [blaze.fhir.operation.evaluate-measure.cql :as cql]
   [blaze.fhir.operation.evaluate-measure.cql-spec]
   [blaze.fhir.operation.evaluate-measure.test-util :as em-tu]
   [blaze.module.test-util :refer [with-system]]
   [blaze.terminology-service :as-alias ts]
   [blaze.terminology-service-spec]
   [blaze.test-util :as tu :refer [given-failed-future]]
   [blaze.time :as bt]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [deftest is testing]]
   [cognitect.anomalies :as anom]
   [integrant.core :as ig]
   [juxt.iota :refer [given]]
   [taoensso.timbre :as log]))

(set! *warn-on-reflection* true)
(st/instrument)
(log/set-min-level! :trace)

(test/use-fixtures :each tu/fixture)

(def library-empty
  "library Retrieve
  using FHIR version '4.0.0'
  include FHIRHelpers version '4.0.0'")

(def library-gender
  "library Retrieve
  using FHIR version '4.0.0'
  include FHIRHelpers version '4.0.0'

  context Patient

  define InInitialPopulation:
    Patient.gender = 'male'

  define Gender:
    Patient.gender")

(def library-error
  "library Retrieve
  using FHIR version '4.0.0'
  include FHIRHelpers version '4.0.0'

  parameter Numbers List<Integer>

  context Patient

  define InInitialPopulation:
    singleton from Numbers")

(def library-encounter
  "library Retrieve
  using FHIR version '4.0.0'
  include FHIRHelpers version '4.0.0'

  context Patient

  define InInitialPopulation:
    [Encounter]")

(def library-specimen
  "library Retrieve
  using FHIR version '4.0.0'
  include FHIRHelpers version '4.0.0'

  context Specimen

  define InInitialPopulation:
    true")

(defn- compile-library
  [{:blaze.db/keys [node] ::ts/keys [local] :blaze/keys [value-set-expander]}
   cql parameters]
  (when-ok [library (cql-translator/translate cql)
            parsed-library (library/parse-library library)]
    (library/compile-library {:node node :terminology-service local
                              :value-set-expander value-set-expander}
                             parsed-library parameters)))

(defn- failing-eval [msg]
  (fn [_ _ _] (throw (Exception. ^String msg))))

(defn- context
  ([system db library]
   (context system db library {}))
  ([{::expr/keys [cache]
     :blaze.test/keys [fixed-clock executor]
     :as system}
    db library parameters]
   (let [{:keys [expression-defs function-defs]}
         (compile-library system library parameters)]
     {:db db
      :now (bt/offset-date-time fixed-clock)
      ::expr/cache cache
      :interrupted? (constantly nil)
      :expression-defs expression-defs
      :function-defs function-defs
      :executor executor})))

(def ^:private config
  (assoc
   api-stub/mem-node-config
   ::expr/cache
   {:node (ig/ref :blaze.db/node)
    :executor (ig/ref :blaze.test/executor)}
   :blaze.test/executor {}))

(def ^:private conj-reduce-op
  (fn [_db] conj))

(def ^:private count-reduce-op
  (fn [_db] ((map (constantly 1)) +)))

(defn with-ops [context reduce-op combine-op]
  (assoc context :reduce-op reduce-op :combine-op combine-op))

(deftest evaluate-expression-test
  (testing "finds the male patient"
    (with-system-data [system config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Patient :id "1" :gender #fhir/code "male"}]
        [:put {:fhir/type :fhir/Patient :id "2" :gender #fhir/code "female"}]]]

      (with-db [db (:blaze.db/node system)]
        (let [context (context system db library-gender)]
          (testing "returning handles"
            (let [context (with-ops context conj-reduce-op into)]
              (given @(cql/evaluate-expression context "InInitialPopulation" "Patient")
                count := 1
                [0 :population-handle :fhir/type] := :fhir/Patient
                [0 :population-handle :id] := "1"
                [0 :subject-handle :fhir/type] := :fhir/Patient
                [0 :subject-handle :id] := "1")))

          (testing "not returning handles"
            (let [context (with-ops context count-reduce-op +)]
              (is (= 1 @(cql/evaluate-expression context "InInitialPopulation" "Patient")))))))))

  (testing "returns all encounters"
    (with-system-data [system config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Encounter :id "0-0" :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:put {:fhir/type :fhir/Patient :id "1"}]
        [:put {:fhir/type :fhir/Encounter :id "1-0" :subject #fhir/Reference{:reference #fhir/string "Patient/1"}}]
        [:put {:fhir/type :fhir/Encounter :id "1-1" :subject #fhir/Reference{:reference #fhir/string "Patient/1"}}]
        [:put {:fhir/type :fhir/Patient :id "2"}]]]

      (with-db [db (:blaze.db/node system)]
        (let [context (context system db library-encounter)]
          (testing "returning handles"
            (let [context (-> (with-ops context conj-reduce-op into)
                              (assoc :population-basis "Encounter"))]
              (given @(cql/evaluate-expression context "InInitialPopulation" "Patient")
                count := 3
                [0 :population-handle :fhir/type] := :fhir/Encounter
                [0 :population-handle :id] := "0-0"
                [0 :subject-handle :fhir/type] := :fhir/Patient
                [0 :subject-handle :id] := "0"
                [1 :population-handle :fhir/type] := :fhir/Encounter
                [1 :population-handle :id] := "1-0"
                [1 :subject-handle :fhir/type] := :fhir/Patient
                [1 :subject-handle :id] := "1"
                [2 :population-handle :fhir/type] := :fhir/Encounter
                [2 :population-handle :id] := "1-1"
                [2 :subject-handle :fhir/type] := :fhir/Patient
                [2 :subject-handle :id] := "1")))

          (testing "not returning handles"
            (let [context (-> (with-ops context count-reduce-op +)
                              (assoc :population-basis "Encounter"))]
              (is (= 3 @(cql/evaluate-expression context "InInitialPopulation" "Patient")))))))))

  (testing "missing expression"
    (with-system [system config]
      (with-db [db (:blaze.db/node system)]
        (let [context (with-ops (context system db library-empty) conj-reduce-op into)]
          (given-failed-future (cql/evaluate-expression context "InInitialPopulation" "Patient")
            ::anom/category := ::anom/incorrect
            ::anom/message := "Missing expression with name `InInitialPopulation`."
            :expression-name := "InInitialPopulation")))))

  (testing "expression context doesn't match the subject type"
    (with-system [system config]
      (with-db [db (:blaze.db/node system)]
        (let [context (with-ops (context system db library-gender) conj-reduce-op into)]
          (given-failed-future (cql/evaluate-expression context "InInitialPopulation" "Encounter")
            ::anom/category := ::anom/incorrect
            ::anom/message := "The context `Patient` of the expression `InInitialPopulation` differs from the subject type `Encounter`."
            :expression-name := "InInitialPopulation"
            :subject-type := "Encounter"
            :expression-context := "Patient")))))

  (testing "population basis doesn't match the expression return type"
    (testing "Boolean"
      (with-system [system config]
        (with-db [db (:blaze.db/node system)]
          (let [context (with-ops (context system db library-encounter) conj-reduce-op into)]
            (given-failed-future (cql/evaluate-expression context "InInitialPopulation" "Patient")
              ::anom/category := ::anom/incorrect
              ::anom/message := "The result type `List<Encounter>` of the expression `InInitialPopulation` differs from the population basis :boolean."
              :expression-name := "InInitialPopulation"
              :population-basis := :boolean
              :expression-result-type := ["Encounter"])))))

    (testing "Encounter"
      (with-system [system config]
        (with-db [db (:blaze.db/node system)]
          (let [context (-> (context system db library-gender)
                            (with-ops conj-reduce-op into)
                            (assoc :population-basis "Encounter"))]
            (given-failed-future (cql/evaluate-expression context "InInitialPopulation" "Patient")
              ::anom/category := ::anom/incorrect
              ::anom/message := "The result type `Boolean` of the expression `InInitialPopulation` differs from the population basis `Encounter`."
              :expression-name := "InInitialPopulation"
              :population-basis := "Encounter"
              :expression-result-type := "Boolean"))))))

  (testing "finds the specimen"
    (with-system-data [system config]
      [[[:put {:fhir/type :fhir/Specimen :id "0"}]]]

      (with-db [db (:blaze.db/node system)]
        (let [context (context system db library-specimen)]
          (testing "returning handles"
            (let [context (with-ops context conj-reduce-op into)]
              (given @(cql/evaluate-expression context "InInitialPopulation" "Specimen")
                count := 1
                [0 :population-handle :fhir/type] := :fhir/Specimen
                [0 :population-handle :id] := "0")))

          (testing "not returning handles"
            (let [context (with-ops context count-reduce-op +)]
              (is (= 1 @(cql/evaluate-expression context "InInitialPopulation" "Specimen")))))))))

  (testing "failing eval"
    (with-system-data [system config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (testing "subject-based"
        (with-db [db (:blaze.db/node system)]
          (let [context (with-ops (context system db library-gender) conj-reduce-op into)]
            (with-redefs [expr/eval (failing-eval "msg-222453")]
              (given-failed-future (cql/evaluate-expression context "InInitialPopulation" "Patient")
                ::anom/category := ::anom/fault
                ::anom/message := "Error while evaluating the expression `InInitialPopulation`: msg-222453")))))

      (testing "population-based"
        (with-db [db (:blaze.db/node system)]
          (let [context (-> (context system db library-encounter)
                            (with-ops conj-reduce-op into)
                            (assoc :population-basis "Encounter"))]
            (with-redefs [expr/eval (failing-eval "msg-222453")]
              (given-failed-future (cql/evaluate-expression context "InInitialPopulation" "Patient")
                ::anom/category := ::anom/fault
                ::anom/message := "Error while evaluating the expression `InInitialPopulation`: msg-222453")))))))

  (testing "interrupted"
    (with-system-data [system config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (with-db [db (:blaze.db/node system)]
        (let [context (-> (context system db library-gender)
                          (with-ops conj-reduce-op into)
                          (assoc :interrupted? (constantly (ba/interrupted "msg-083943"))))]

          (given-failed-future (cql/evaluate-expression context "InInitialPopulation" "Patient")
            ::anom/category := ::anom/interrupted
            ::anom/message := "msg-083943"))))))

(def library-gender-condition
  "library Retrieve
  using FHIR version '4.0.0'
  include FHIRHelpers version '4.0.0'

  context Patient

  define InInitialPopulation:
    (Patient.gender = 'female' or Patient.gender = 'male') and
    exists [Condition]")

(defn- optimize-patient-criteria
  [context {:blaze.db/keys [node] ::ts/keys [local] :blaze/keys [value-set-expander]}]
  (update context :expression-defs
          #(library/optimize-patient-criteria
            {:node node :terminology-service local
             :value-set-expander value-set-expander}
            % #{"InInitialPopulation"})))

(deftest evaluate-expression-type-query-test
  (with-system-data [{:blaze.db/keys [node] :as system} config]
    [[[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "female"}]
      [:put {:fhir/type :fhir/Patient :id "1" :gender #fhir/code "male"}]
      [:put {:fhir/type :fhir/Patient :id "2" :gender #fhir/code "male"}]
      [:put {:fhir/type :fhir/Patient :id "3"}]
      [:put {:fhir/type :fhir/Patient :id "4" :gender #fhir/code "female"}]
      [:put {:fhir/type :fhir/Condition :id "0" :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
      [:put {:fhir/type :fhir/Condition :id "2" :subject #fhir/Reference{:reference #fhir/string "Patient/2"}}]
      [:put {:fhir/type :fhir/Condition :id "3" :subject #fhir/Reference{:reference #fhir/string "Patient/3"}}]]]

    (with-db [db node]
      (testing "without leftover"
        (let [context (-> (context system db library-gender)
                          (optimize-patient-criteria system))]

          (testing "only the Patients found by the type query are visited"
            (with-redefs [d/type-list (em-tu/unexpected-call "type-list")]
              (given @(cql/evaluate-expression (with-ops context conj-reduce-op into) "InInitialPopulation" "Patient")
                count := 2
                [0 :population-handle :id] := "1"
                [0 :subject-handle :id] := "1"
                [1 :population-handle :id] := "2"
                [1 :subject-handle :id] := "2")

              (is (= 2 @(cql/evaluate-expression (with-ops context count-reduce-op +) "InInitialPopulation" "Patient")))))

          (testing "the Patients are not visited if only the count is needed"
            (let [context (-> (with-ops context count-reduce-op +)
                              (assoc :count-only? true))]
              (with-redefs [d/type-list (em-tu/unexpected-call "type-list")
                            d/execute-query (em-tu/unexpected-call "execute-query")]
                (is (= 2 @(cql/evaluate-expression context "InInitialPopulation" "Patient"))))

              (testing "interrupted"
                (given-failed-future
                 (cql/evaluate-expression
                  (assoc context :interrupted? (constantly (ba/interrupted "msg-105312")))
                  "InInitialPopulation" "Patient")
                  ::anom/category := ::anom/interrupted
                  ::anom/message := "msg-105312"))))))

      (testing "with leftover"
        (let [context (-> (context system db library-gender-condition)
                          (optimize-patient-criteria system))]

          (testing "the leftover is evaluated on the Patients found by the type query"
            (with-redefs [d/type-list (em-tu/unexpected-call "type-list")]
              (given @(cql/evaluate-expression (with-ops context conj-reduce-op into) "InInitialPopulation" "Patient")
                count := 2
                [0 :population-handle :id] := "0"
                [1 :population-handle :id] := "2")

              (testing "also if only the count is needed"
                (is (= 2 @(cql/evaluate-expression
                           (-> (with-ops context count-reduce-op +)
                               (assoc :count-only? true))
                           "InInitialPopulation" "Patient"))))))

          (testing "a stratum uses the whole expression"
            (let [evaluator (cql/stratum-expression-evaluator context "InInitialPopulation")
                  evaluate #(evaluator context {:subject-handle (em-tu/resource db "Patient" %)})]
              (is (= [true false true nil] (mapv evaluate ["0" "1" "2" "3"]))))))))))

(deftest evaluate-individual-expression-test
  (testing "counting"
    (testing "match"
      (with-system-data [system config]
        [[[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "male"}]]]
        (with-db [db (:blaze.db/node system)]
          (let [context (-> (context system db library-gender)
                            (with-ops count-reduce-op +))
                patient (em-tu/resource db "Patient" "0")]
            (is (= 1 @(cql/evaluate-individual-expression context patient "InInitialPopulation")))))))

    (testing "no match"
      (with-system-data [system config]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]]]
        (with-db [db (:blaze.db/node system)]
          (let [context (-> (context system db library-gender)
                            (with-ops count-reduce-op +))
                patient (em-tu/resource db "Patient" "0")]
            (is (zero? @(cql/evaluate-individual-expression context patient "InInitialPopulation"))))))))

  (testing "returning handles"
    (testing "match"
      (with-system-data [system config]
        [[[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "male"}]]]
        (with-db [db (:blaze.db/node system)]
          (let [context (-> (context system db library-gender)
                            (with-ops conj-reduce-op into))
                patient (em-tu/resource db "Patient" "0")]

            (given @(cql/evaluate-individual-expression context patient "InInitialPopulation")
              count := 1
              [0 :population-handle :fhir/type] := :fhir/Patient
              [0 :population-handle :id] := "0"
              [0 :subject-handle :fhir/type] := :fhir/Patient
              [0 :subject-handle :id] := "0")))))

    (testing "no match"
      (with-system-data [system config]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]]]
        (with-db [db (:blaze.db/node system)]
          (let [context (-> (context system db library-gender)
                            (with-ops conj-reduce-op into))
                patient (em-tu/resource db "Patient" "0")]
            (is (empty? @(cql/evaluate-individual-expression context patient "InInitialPopulation"))))))))

  (testing "missing expression"
    (with-system-data [system config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]
      (with-db [db (:blaze.db/node system)]
        (let [context (-> (context system db library-empty)
                          (with-ops conj-reduce-op into))
              patient (em-tu/resource db "Patient" "0")]

          (given-failed-future (cql/evaluate-individual-expression context patient "InInitialPopulation")
            ::anom/category := ::anom/incorrect
            ::anom/message := "Missing expression with name `InInitialPopulation`."
            :expression-name := "InInitialPopulation")))))

  (testing "error"
    (with-system-data [system config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]
      (with-db [db (:blaze.db/node system)]
        (let [context (-> (context system db library-error {"Numbers" [1 2]})
                          (with-ops conj-reduce-op into))
              patient (em-tu/resource db "Patient" "0")]

          (given-failed-future (cql/evaluate-individual-expression context patient "InInitialPopulation")
            ::anom/category := ::anom/conflict
            ::anom/message := "More than one element in `SingletonFrom` expression."
            :fhir/issue := "exception"
            :expression-name := "InInitialPopulation"
            :list := [1 2]))))))

(deftest stratum-evaluator-test
  (testing "missing expression"
    (given (cql/stratum-expression-evaluator {} "foo")
      ::anom/category := ::anom/incorrect
      ::anom/message := "Missing expression with name `foo`."
      :expression-name := "foo"))

  (testing "missing function"
    (given (cql/stratum-expression-evaluator {:population-basis "Encounter"} "foo")
      ::anom/category := ::anom/incorrect
      ::anom/message := "Function definition with name `foo` and arity 1 not found.")))

(deftest stratum-evaluators-test
  (testing "missing expression"
    (given (cql/stratum-expression-evaluators {} ["foo"])
      ::anom/category := ::anom/incorrect
      ::anom/message := "Missing expression with name `foo`."
      :expression-name := "foo"))

  (testing "missing function"
    (given (cql/stratum-expression-evaluators {:population-basis "Encounter"} ["foo"])
      ::anom/category := ::anom/incorrect
      ::anom/message := "Function definition with name `foo` and arity 1 not found.")))
