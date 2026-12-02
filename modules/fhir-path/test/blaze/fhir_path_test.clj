(ns blaze.fhir-path-test
  "See: http://hl7.org/fhirpath/index.html"
  (:refer-clojure :exclude [eval])
  (:require
   [blaze.anomaly :as ba :refer [when-ok]]
   [blaze.fhir-path :as fhir-path]
   [blaze.fhir-path-spec]
   [blaze.fhir.test-util]
   [blaze.test-util :as tu :refer [satisfies-prop]]
   [clojure.spec.alpha :as s]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [are deftest is testing]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]
   [cognitect.anomalies :as anom]
   [juxt.iota :refer [given]]
   [taoensso.timbre :as log]))

(st/instrument)
(log/set-min-level! :trace)

(test/use-fixtures :each tu/fixture)

(defn- compile-expr [expr]
  (when-ok [form (fhir-path/parse expr)]
    (fhir-path/compile form)))

(deftest parse-test
  (testing "random input"
    (satisfies-prop 1000
      (prop/for-all [s gen/string]
        (let [x (fhir-path/parse s)]
          (or (ba/anomaly? x) (s/valid? ::fhir-path/form x))))))

  (testing "path"
    (is (= '(-> Patient :gender) (fhir-path/parse "Patient.gender"))))

  (testing "parse error"
    (given (fhir-path/parse "")
      ::anom/category := ::anom/fault
      ::anom/message := "Error while parsing token `<EOF>` in expression ``"
      :expression := "")))

(deftest compile-test
  (testing "random input"
    (satisfies-prop 1000
      (prop/for-all [s gen/string]
        (let [x (compile-expr s)]
          (or (ba/anomaly? x) (satisfies? fhir-path/Expression x))))))

  (testing "errors of parsed forms name the expression"
    (given (compile-expr "Patient.gender.ofType(Foo)")
      ::anom/category := ::anom/incorrect
      ::anom/message := "unknown FHIR type `Foo` in expression `Patient.gender.ofType(Foo)`"
      :expression := "Patient.gender.ofType(Foo)"))

  (testing "type specifier functions"
    (are [expr message] (given (compile-expr expr)
                          ::anom/category := ::anom/incorrect
                          ::anom/message := message)
      "Observation.value.ofType(Quantity, Patient.name)"
      "invalid form `(fn/ofType fhir/Quantity (-> Patient :name))` in expression `Observation.value.ofType(Quantity, Patient.name)`"
      "Observation.value.as(Quantity, 1)"
      "invalid form `(fn/as fhir/Quantity [1])` in expression `Observation.value.as(Quantity, 1)`"
      "Observation.value.ofType(Patient.name)"
      "invalid type specifier `(-> Patient :name)` in expression `Observation.value.ofType(Patient.name)`"))

  (testing "functions named like operators are unknown"
    (are [expr message] (given (compile-expr expr)
                          ::anom/category := ::anom/incorrect
                          ::anom/message := message)
      "union(a, b)" "unknown function `union` in expression `union(a, b)`"
      "union(a) | b" "unknown function `union` in expression `union(a) | b`"
      "Patient.union(id)" "unknown function `union` in expression `Patient.union(id)`"
      "nth(a, b)" "unknown function `nth` in expression `nth(a, b)`"
      "index(a, b)" "unknown function `index` in expression `index(a, b)`"
      "is(Patient)" "unknown function `is` in expression `is(Patient)`"))

  (testing "errors of built forms name the unparsed expression"
    (given (fhir-path/compile '(-> Patient :gender (fn/ofType fhir/Foo)))
      ::anom/category := ::anom/incorrect
      ::anom/message := "unknown FHIR type `Foo` in expression `Patient.gender.ofType(Foo)`"
      :expression := "Patient.gender.ofType(Foo)")))

(def ^:private resolver
  (reify
    fhir-path/Resolver
    (-resolve [_ _])))

(defn- eval
  ([expr resource]
   (eval expr resolver resource))
  ([expr resolver resource]
   (fhir-path/eval resolver (compile-expr expr) resource)))

;; 3. Path selection
(deftest path-selection-test
  (testing "Resource.id"
    (are [x] (= x (first (eval "Resource.id"
                               {:fhir/type :fhir/Patient
                                :id x})))
      "id-161533"
      "id-161537"))

  (testing "Patient.id"
    (are [x] (= x (first (eval "Patient.id"
                               {:fhir/type :fhir/Patient
                                :id x})))
      "id-161533"
      "id-161537"))

  (testing "Patient.active"
    (are [x] (= x (first (eval "Patient.active"
                               {:fhir/type :fhir/Patient
                                :id "foo"
                                :active x})))
      #fhir/boolean true
      #fhir/boolean false))

  (testing "(Observation.value as boolean)"
    (are [x] (= x (first (eval "(Observation.value as boolean)"
                               {:fhir/type :fhir/Observation
                                :id "foo"
                                :value x})))
      #fhir/boolean true
      #fhir/boolean false)))

;; 4. Expressions

;; 4.1 Literals
(deftest boolean-test
  (is (true? (first (eval "true" #fhir/string "foo"))))
  (is (false? (first (eval "false" #fhir/string "foo")))))

(deftest string-test
  (is (= "bar" (first (eval "'bar'" #fhir/string "foo"))))

  (testing "escapes"
    (are [expr s] (= s (first (eval expr #fhir/string "foo")))
      "'it\\'s'" "it's"
      "'\\''" "'"
      "'a\\\\b'" "a\\b"
      "'\\\"'" "\""
      "'\\`'" "`"
      "'\\/'" "/"
      "'\\n\\r\\t\\f'" "\n\r\t\f"
      "'\\u0041'" "A"))

  (testing "invalid unicode escapes are kept"
    (are [expr s] (= s (first (eval expr #fhir/string "foo")))
      "'\\u12'" "\\u12"
      "'C:\\users'" "C:\\users")))

(deftest integer-test
  (is (zero? (first (eval "0" #fhir/string "foo")))))

(deftest decimal-test
  (is (= 0.1M (first (eval "0.1" #fhir/string "foo")))))

(deftest date-test
  (are [expr date] (= date (first (eval expr #fhir/string "foo")))
    "@2020" #system/date"2020"
    "@2020-01" #system/date"2020-01"
    "@2020-01-02" #system/date"2020-01-02"))

(deftest date-time-test
  (are [expr date-time] (= date-time (first (eval expr #fhir/string "foo")))
    "@2020T" #system/date-time"2020"
    "@2020-01T" #system/date-time"2020-01"
    "@2020-01-02T" #system/date-time"2020-01-02"
    "@2020-01-02T03" #system/date-time"2020-01-02T03"
    "@2020-01-02T03Z" #system/date-time"2020-01-02T03:00:00Z"
    "@2020-01-02T03+01:00" #system/date-time"2020-01-02T03:00:00+01:00"))

;; 4.5. Singleton Evaluation of Collections
(deftest singleton-test
  (testing "string concatenation"
    (testing "with no given name"
      (is (empty? (eval "Patient.name.family + ', ' + Patient.name.given"
                        {:fhir/type :fhir/Patient
                         :id "foo"
                         :name [#fhir/HumanName{:family #fhir/string "Doe"}]}))))

    (testing "with one given name"
      (is (= (eval "Patient.name.family + ', ' + Patient.name.given"
                   {:fhir/type :fhir/Patient
                    :id "foo"
                    :name [#fhir/HumanName{:family #fhir/string "Doe" :given [#fhir/string "John"]}]})
             ["Doe, John"])))

    (testing "with two given names"
      (given (eval "Patient.name.family + ', ' + Patient.name.given"
                   {:fhir/type :fhir/Patient
                    :id "foo"
                    :name [#fhir/HumanName{:family #fhir/string "Doe" :given [#fhir/string "John" #fhir/string "Foo"]}]})
        ::anom/category := ::anom/incorrect
        ::anom/message := "unable to evaluate `[#fhir/string-interned \"John\" #fhir/string-interned \"Foo\"]` as singleton"))

    (testing "with non-convertible type"
      (given (eval "Patient.name.family + ', ' + Patient.name"
                   {:fhir/type :fhir/Patient
                    :id "foo"
                    :name [#fhir/HumanName{:family #fhir/string "Doe"}]})
        ::anom/category := ::anom/incorrect
        ::anom/message := "unable to evaluate `[#fhir/HumanName{:family #fhir/string-interned \"Doe\"}]` as singleton")))

  (testing "and expression"
    (testing "with one telecom"
      (given (eval "Patient.active and Patient.gender and Patient.telecom"
                   {:fhir/type :fhir/Patient
                    :id "foo"
                    :active #fhir/boolean true
                    :gender #fhir/code "female"
                    :telecom
                    [#fhir/ContactPoint
                      {:value #fhir/string "foo"
                       :use #fhir/code "home"}]})
        identity := [true]))

    (testing "with two telecoms"
      (given (eval "Patient.active and Patient.gender and Patient.telecom"
                   {:fhir/type :fhir/Patient
                    :id "foo"
                    :active #fhir/boolean true
                    :gender #fhir/code "female"
                    :telecom
                    [#fhir/ContactPoint
                      {:value #fhir/string "foo"
                       :use #fhir/code "home"}
                     #fhir/ContactPoint
                      {:value #fhir/string "bar"
                       :use #fhir/code "work"}]})
        ::anom/category := ::anom/incorrect
        ::anom/message := "unable to evaluate `[#fhir/ContactPoint{:value #fhir/string-interned \"foo\" :use #fhir/code \"home\"} #fhir/ContactPoint{:value #fhir/string-interned \"bar\" :use #fhir/code \"work\"}]` as singleton"))))

;; 5. Functions

(deftest resolve-function-test
  (testing "Specimen with reference to Patient"
    (let [resolver
          (reify
            fhir-path/Resolver
            (-resolve [_ uri]
              (when (= "reference-180039" uri)
                {:fhir/type :fhir/Patient
                 :id "id-164737"})))]
      (given (eval
              "Specimen.subject.where(resolve() is Patient)"
              resolver
              {:fhir/type :fhir/Specimen :id "foo"
               :subject #fhir/Reference{:reference #fhir/string "reference-180039"}})
        [0 :reference] := #fhir/string "reference-180039")))

  (testing "Specimen with display only reference"
    (given (eval
            "Specimen.subject.where(resolve() is Patient)"
            resolver
            {:fhir/type :fhir/Specimen :id "foo"
             :subject #fhir/Reference{:display #fhir/string "foo"}})
      count := 0))

  (testing "Resolving on unsupported data type is skipped"
    (given (eval
            "Patient.gender.where(resolve())"
            resolver
            {:fhir/type :fhir/Patient :id "foo"
             :gender #fhir/code "unknown"})
      count := 0))

  (testing "Resolving string"
    (given (eval
            "Patient.id.where(resolve())"
            resolver
            {:fhir/type :fhir/Patient :id "foo"})
      count := 0)))

;; 5.1. Existence

;; 5.1.2. exists([criteria : expression]) : Boolean
(deftest exists-function-test
  (are [patient res] (= [res] (eval "Patient.deceased.exists()" patient))
    {:fhir/type :fhir/Patient} false
    {:fhir/type :fhir/Patient :deceased #fhir/boolean true} true
    {:fhir/type :fhir/Patient :deceased #fhir/boolean false} true)

  (given (eval "Patient.identifier.exists(use = 'official')" {:fhir/type :fhir/Patient})
    ::anom/category := ::anom/unsupported
    ::anom/message := "unsupported `exists` function with criteria"))

;; 5.2. Filtering and projection

;; 5.2.1. where(criteria : expression) : collection
(deftest where-function-test
  (testing "missing criteria"
    (given (compile-expr "Patient.telecom.where()")
      ::anom/category := ::anom/incorrect
      ::anom/message := "missing criteria in `where` function in expression `Patient.telecom.where()`"))

  (testing "returns one matching item"
    (given (eval
            "Patient.telecom.where(use = 'home')"
            {:fhir/type :fhir/Patient
             :id "id-162953"
             :telecom
             [#fhir/ContactPoint{:value #fhir/string "value-170758"
                                 :use #fhir/code "home"}]})
      [0 :use] := #fhir/code "home"
      [0 :value] := #fhir/string "value-170758"))

  (testing "returns two matching items"
    (given (eval
            "Patient.telecom.where(use = 'home')"
            {:fhir/type :fhir/Patient
             :id "id-162953"
             :telecom
             [#fhir/ContactPoint{:value #fhir/string "value-170758"
                                 :use #fhir/code "home"}
              #fhir/ContactPoint{:value #fhir/string "value-145928"
                                 :use #fhir/code "home"}]})
      [0 :use] := #fhir/code "home"
      [0 :value] := #fhir/string "value-170758"
      [1 :use] := #fhir/code "home"
      [1 :value] := #fhir/string "value-145928"))

  (testing "returns empty collection on non-matching item"
    (given (eval
            "Patient.telecom.where(use = 'work')"
            {:fhir/type :fhir/Patient
             :id "id-162953"
             :telecom
             [#fhir/ContactPoint{:value #fhir/string "value-170758"
                                 :use #fhir/code "home"}]})
      count := 0))

  (testing "returns empty collection on empty criteria result"
    (given (eval
            "Patient.telecom.where({})"
            {:fhir/type :fhir/Patient
             :id "id-162953"
             :telecom
             [#fhir/ContactPoint{:value #fhir/string "value-170758"
                                 :use #fhir/code "home"}]})
      count := 0))

  (testing "returns empty collection on empty input"
    (given (eval
            "Patient.telecom.where(use = 'home')"
            {:fhir/type :fhir/Patient
             :id "id-162953"})
      count := 0))

  (testing "return error on multiple criteria result"
    (given (eval
            "Patient.address.where(line)"
            {:fhir/type :fhir/Patient
             :id "id-162953"
             :address [#fhir/Address{:line [#fhir/string "a" #fhir/string "b"]}]})
      ::anom/category := ::anom/incorrect
      ::anom/message := "multiple result items `[#fhir/string-interned \"a\" #fhir/string-interned \"b\"]` while evaluating where function criteria"))

  (testing "return error on non-boolean criteria result"
    (given (eval
            "Patient.telecom.where(use)"
            {:fhir/type :fhir/Patient
             :id "id-162953"
             :telecom
             [#fhir/ContactPoint{:value #fhir/string "value-170758"
                                 :use #fhir/code "home"}]})
      ::anom/category := ::anom/incorrect
      ::anom/message := "non-boolean result `#fhir/code \"home\"` of type `:fhir/code` while evaluating where function criteria")))

;; 5.2.4. ofType(type : type specifier) : collection
(deftest of-type-function-test
  (testing "returns two matching items"
    (given (eval
            "Observation.component.value.ofType(Quantity)"
            {:fhir/type :fhir/Observation
             :component
             [{:fhir/type :fhir.Observation/component
               :value #fhir/Quantity{:value #fhir/decimal 150M}}
              {:fhir/type :fhir.Observation/component
               :value #fhir/Quantity{:value #fhir/decimal 100M}}]})
      [0 :value] := #fhir/decimal 150M
      [1 :value] := #fhir/decimal 100M))

  (testing "missing type specifier"
    (given (compile-expr "Observation.value.ofType()")
      ::anom/category := ::anom/incorrect
      ::anom/message := "missing type specifier in `ofType` function in expression `Observation.value.ofType()`"))

  (testing "unknown FHIR type"
    (given (compile-expr "Observation.value.ofType(Foo)")
      ::anom/category := ::anom/incorrect
      ::anom/message := "unknown FHIR type `Foo` in expression `Observation.value.ofType(Foo)`")))

;; 5.3. Subsetting

;; 5.3.1. [ index : Integer ] : collection
(deftest indexer-test
  (are [resource expr result] (= result (eval expr resource))
    {:fhir/type :fhir/Patient
     :name
     [#fhir/HumanName{:family #fhir/string "Doe"}
      #fhir/HumanName{:family #fhir/string "Bolton"}]}
    "Patient.name[0]"
    [#fhir/HumanName{:family #fhir/string "Doe"}]

    {:fhir/type :fhir/Patient
     :name
     [#fhir/HumanName{:family #fhir/string "Doe"}
      #fhir/HumanName{:family #fhir/string "Bolton"}]}
    "Patient.name[1]"
    [#fhir/HumanName{:family #fhir/string "Bolton"}]

    {:fhir/type :fhir/Patient
     :name
     [#fhir/HumanName{:family #fhir/string "Doe"}
      #fhir/HumanName{:family #fhir/string "Bolton"}]}
    "Patient.name[2]"
    []

    {:fhir/type :fhir/Patient}
    "Patient.name[0]"
    []))

;; 5.3.3. first() : collection
(deftest first-test
  (are [resource expr result] (= result (eval expr resource))
    {:fhir/type :fhir/Patient
     :name
     [#fhir/HumanName{:family #fhir/string "Doe"}
      #fhir/HumanName{:family #fhir/string "Bolton"}]}
    "Patient.name.first()"
    [#fhir/HumanName{:family #fhir/string "Doe"}]

    {:fhir/type :fhir/Patient}
    "Patient.name.first()"
    []))

;; 5.4. Combining

;; 5.4.1. union(other : collection)
(deftest union-test
  (let [patient
        {:fhir/type :fhir/Patient :id "foo"
         :name
         [#fhir/HumanName{:family #fhir/string "Doe"}
          #fhir/HumanName{:family #fhir/string "Bolton"}]}]
    (are [expr res] (= (set res) (set (eval expr patient)))
      "{} | {}" []
      "1 | {}" [1]
      "{} | 1" [1]
      "1 | 1" [1]
      "Patient.name.family | {}" [#fhir/string "Doe" #fhir/string "Bolton"]
      "Patient.name.family | 'Wade'" ["Wade" #fhir/string "Doe" #fhir/string "Bolton"]
      "{} | Patient.name.family" [#fhir/string "Doe" #fhir/string "Bolton"]
      "'Wade' | Patient.name.family" ["Wade" #fhir/string "Doe" #fhir/string "Bolton"]
      "Patient.name.family | Patient.name.family" [#fhir/string "Doe" #fhir/string "Bolton"]))

  (given (eval
          "Patient.gender | Patient.birthDate"
          {:fhir/type :fhir/Patient
           :id "id-162953"
           :gender #fhir/code "female"
           :birthDate #fhir/date #system/date "2020"})
    identity := [#fhir/code "female" #fhir/date #system/date "2020"]))

;; 6. Operations

;; 6.1. Equality

;; 6.1.1. = (Equals)
(deftest equals-test
  (testing "propagates empty collections"
    (testing "both empty"
      (given (eval
              "{} = {}"
              {:fhir/type :fhir/Patient
               :id "foo"})
        count := 0))

    (testing "left empty"
      (given (eval
              "{} = Patient.id"
              {:fhir/type :fhir/Patient
               :id "foo"})
        count := 0))

    (testing "right empty"
      (given (eval
              "Patient.id = {}"
              {:fhir/type :fhir/Patient
               :id "foo"})
        count := 0)))

  (testing "string comparison"
    (given (eval "Patient.id = 'foo'"
                 {:fhir/type :fhir/Patient
                  :id "foo"})
      identity := [true])

    (given (eval "Patient.id = 'bar'"
                 {:fhir/type :fhir/Patient
                  :id "foo"})
      identity := [false]))

  (testing "collections of different sizes are not equal"
    (given (eval "Patient.name.given = Patient.name.family"
                 {:fhir/type :fhir/Patient :id "foo"
                  :name
                  [#fhir/HumanName{:given [#fhir/string "John" #fhir/string "Jim"]
                                   :family #fhir/string "Doe"}]})
      identity := [false]))

  (testing "collections with multiple matching items are equal"
    (given (eval "Patient.name.given = Patient.name.given"
                 {:fhir/type :fhir/Patient :id "foo"
                  :name
                  [#fhir/HumanName{:given [#fhir/string "John" #fhir/string "Jim"]}]})
      identity := [true])))

;; 6.1.3. != (Not Equals)
(deftest not-equals-test
  (testing "propagates empty collections"
    (testing "both empty"
      (given (eval
              "{} != {}"
              {:fhir/type :fhir/Patient
               :id "foo"})
        count := 0))

    (testing "left empty"
      (given (eval
              "{} != Patient.id"
              {:fhir/type :fhir/Patient
               :id "foo"})
        count := 0))

    (testing "right empty"
      (given (eval
              "Patient.id != {}"
              {:fhir/type :fhir/Patient
               :id "foo"})
        count := 0))

    (testing "string comparison"
      (given (eval "Patient.id != 'bar'"
                   {:fhir/type :fhir/Patient
                    :id "foo"})
        identity := [true])

      (given (eval "Patient.id != 'foo'"
                   {:fhir/type :fhir/Patient
                    :id "foo"})
        identity := [false])))

  (testing "collections of different sizes return false"
    (given (eval "Patient.name.given != Patient.name.family"
                 {:fhir/type :fhir/Patient :id "foo"
                  :name
                  [#fhir/HumanName{:given [#fhir/string "John" #fhir/string "Jim"]
                                   :family #fhir/string "Doe"}]})
      identity := [false]))

  (testing "collections with multiple matching items are equal"
    (given (eval "Patient.name.given != Patient.name.given"
                 {:fhir/type :fhir/Patient :id "foo"
                  :name
                  [#fhir/HumanName{:given [#fhir/string "John" #fhir/string "Jim"]}]})
      identity := [false])))

;; 6.3. Types

;; 6.3.1. is type specifier
(deftest is-type-specifier-test
  (testing "single item with matching type returns true"
    (given (eval
            "Patient.birthDate is date"
            {:fhir/type :fhir/Patient :id "foo"
             :birthDate #fhir/date #system/date "2020"})
      identity := [true]))

  (testing "single item with non-matching type returns false"
    (given (eval
            "Patient.birthDate is string"
            {:fhir/type :fhir/Patient :id "foo"
             :birthDate #fhir/date #system/date "2020"})
      identity := [false]))

  (testing "empty collection returns empty collection"
    (given (eval
            "Patient.birthDate is string"
            {:fhir/type :fhir/Patient :id "foo"})
      count := 0))

  (testing "multiple item returns an error"
    (given (eval
            "Patient.identifier is string"
            {:fhir/type :fhir/Patient :id "id-162953"
             :identifier
             [#fhir/Identifier{:value #fhir/string "value-163922"}
              #fhir/Identifier{:value #fhir/string "value-163928"}]})
      ::anom/category := ::anom/incorrect
      ::anom/message := "is type specifier with more than one item at the left side `[#fhir/Identifier{:value #fhir/string \"value-163922\"} #fhir/Identifier{:value #fhir/string \"value-163928\"}]`"))

  (testing "unknown FHIR type returns an error"
    (given (compile-expr "Patient.birthDate is Foo")
      ::anom/category := ::anom/incorrect
      ::anom/message := "unknown FHIR type `Foo` in expression `Patient.birthDate is Foo`")))

;; 6.3.3 as type specifier
(deftest as-type-specifier-test
  (testing "single item with matching type returns the item"
    (given (eval
            "Patient.birthDate as date"
            {:fhir/type :fhir/Patient :id "foo"
             :birthDate #fhir/date #system/date "2020"})
      identity := [#fhir/date #system/date "2020"]))

  (testing "single item with non-matching type returns an empty collection"
    (given (eval
            "Patient.birthDate as string"
            {:fhir/type :fhir/Patient :id "foo"
             :birthDate #fhir/date #system/date "2020"})
      count := 0))

  (testing "empty collection returns empty collection"
    (given (eval
            "Patient.birthDate as string"
            {:fhir/type :fhir/Patient :id "foo"})
      count := 0))

  ;; HACK: normally multiple items should throw an error. However, in R4 many
  ;; FHIRPath expressions of search parameters use the as type specifier wrongly.
  ;; Please remove that hack for R5.
  (testing "multiple items are filtered"
    (given (eval
            "Patient.identifier as Identifier"
            {:fhir/type :fhir/Patient :id "id-162953"
             :identifier
             [#fhir/Identifier{:value #fhir/string "value-163922"}
              #fhir/Identifier{:value #fhir/string "value-163928"}]})
      count := 2
      [0] := #fhir/Identifier{:value #fhir/string "value-163922"}
      [1] := #fhir/Identifier{:value #fhir/string "value-163928"})))

;; 6.3.4 as(type : type specifier)
(deftest as-function-test
  (testing "single item with matching type returns the item"
    (given (eval
            "Patient.birthDate.as(date)"
            {:fhir/type :fhir/Patient :id "foo"
             :birthDate #fhir/date #system/date "2020"})
      identity := [#fhir/date #system/date "2020"]))

  (testing "single item with non-matching type returns an empty collection"
    (given (eval
            "Patient.birthDate.as(string)"
            {:fhir/type :fhir/Patient :id "foo"
             :birthDate #fhir/date #system/date "2020"})
      count := 0))

  (testing "empty collection returns empty collection"
    (given (eval
            "Patient.birthDate.as(string)"
            {:fhir/type :fhir/Patient :id "foo"})
      count := 0))

  ;; HACK: normally multiple items should throw an error. However, in R4 many
  ;; FHIRPath expressions of search parameters use the as type specifier wrongly.
  ;; Please remove that hack for R5.
  (testing "multiple items are filtered"
    (given (eval
            "Patient.identifier.as(Identifier)"
            {:fhir/type :fhir/Patient :id "id-162953"
             :identifier
             [#fhir/Identifier{:value #fhir/string "value-163922"}
              #fhir/Identifier{:value #fhir/string "value-163928"}]})
      count := 2
      [0] := #fhir/Identifier{:value #fhir/string "value-163922"}
      [1] := #fhir/Identifier{:value #fhir/string "value-163928"}))

  (testing "missing type specifier"
    (given (compile-expr "Patient.birthDate.as()")
      ::anom/category := ::anom/incorrect
      ::anom/message := "missing type specifier in `as` function in expression `Patient.birthDate.as()`"))

  (testing "unknown FHIR type"
    (given (compile-expr "Patient.birthDate.as(Foo)")
      ::anom/category := ::anom/incorrect
      ::anom/message := "unknown FHIR type `Foo` in expression `Patient.birthDate.as(Foo)`")))

;; 6.5. Boolean logic

;; 6.5.1. and
(deftest and-test
  (let [patient {:fhir/type :fhir/Patient
                 :gender #fhir/code "male"
                 :birthDate #fhir/date #system/date "2020"}]
    (are [expr pred] (pred (first (eval expr patient)))
      "Patient.gender = 'male' and Patient.birthDate = @2020" true?
      "Patient.gender = 'male' and Patient.birthDate = @2021" false?
      "Patient.gender = 'female' and Patient.birthDate = @2020" false?
      "Patient.gender = 'female' and Patient.birthDate = @2021" false?))

  (testing "true and empty is empty"
    (is (empty? (eval "Patient.active and Patient.name.given"
                      {:fhir/type :fhir/Patient :id "foo"
                       :active #fhir/boolean true}))))

  (testing "empty and true is empty"
    (is (empty? (eval "Patient.name.given and Patient.active"
                      {:fhir/type :fhir/Patient :id "foo"
                       :active #fhir/boolean true})))))

;; Additional functions (https://www.hl7.org/fhir/fhirpath.html#functions)

(deftest extension-test
  (testing "missing url returns empty collection"
    (given (eval
            "Patient.extension().value"
            {:fhir/type :fhir/Patient :id "foo"
             :extension [#fhir/Extension{:url "url-145553" :value #fhir/string "value-145600"}]})
      count := 0))

  (given (eval
          "Patient.extension('url-145553').value"
          {:fhir/type :fhir/Patient :id "foo"
           :extension [#fhir/Extension{:url "url-145553" :value #fhir/string "value-145600"}]})
    identity := [#fhir/string "value-145600"]))

;; 6.6. Math

;; 6.6.3. + (addition)

(deftest plus-test
  (testing "string"
    (are [expr result] (= result (eval expr {:fhir/type :fhir/Patient :id "0"}))
      "Patient.id + '1'" ["01"]
      "'1' + Patient.id" ["10"]
      "Patient.id + {}" []
      "{} + Patient.id" [])))

;; forms

(defn- compiled-form [expr]
  (fhir-path/form (compile-expr expr)))

(defn- round-trip [form]
  (fhir-path/form (fhir-path/compile form)))

(defn- reparse [form]
  (fhir-path/parse (fhir-path/unparse form)))

(deftest form-test
  (testing "literals"
    (are [expr form] (= form (compiled-form expr) (round-trip form) (reparse form))
      "{}" []
      "true" [true]
      "'foo'" ["foo"]
      "1" [1]
      "0.1" [0.1M]
      "'it\\'s'" ["it's"]
      "'a\\\\b\\n'" ["a\\b\n"]
      "@2020-01-02" [#system/date"2020-01-02"]
      "@2020" [#system/date"2020"]
      "@2020T" [#system/date-time"2020"]
      "@2020-01-02T03" [#system/date-time"2020-01-02T03"]))

  (testing "start"
    (are [expr form] (= form (compiled-form expr) (round-trip form) (reparse form))
      "Resource" 'Resource
      "Patient" 'Patient))

  (testing "member invocation"
    (are [expr form] (= form (compiled-form expr) (round-trip form) (reparse form))
      "gender" :gender
      "Patient.gender" '(-> Patient :gender)
      "Resource.meta.profile" '(-> Resource :meta :profile)
      "Patient.name.given" '(-> Patient :name :given)
      "Bundle.entry.resource.Patient" '(-> Bundle :entry :resource Patient)
      "(Patient.name | Patient.address).use"
      '(-> (union (-> Patient :name) (-> Patient :address)) :use)))

  (testing "operators"
    (are [expr form] (= form (compiled-form expr) (round-trip form) (reparse form))
      "Patient.id + '1'" '(+ (-> Patient :id) ["1"])
      "Observation.value is Quantity" '(is (-> Observation :value) fhir/Quantity)
      "Observation.value as Quantity" '(as (-> Observation :value) fhir/Quantity)
      "(Observation.value as Quantity)" '(as (-> Observation :value) fhir/Quantity)
      "Patient.gender = 'male'" '(= (-> Patient :gender) ["male"])
      "Patient.gender != 'male'" '(!= (-> Patient :gender) ["male"])
      "true and false" '(and [true] [false])
      "Patient.name[0]" '(index (-> Patient :name) [0])))

  (testing "union"
    (are [expr form] (= form (compiled-form expr) (round-trip form) (reparse form))
      "A.url | B.url" '(union (-> A :url) (-> B :url))
      "A.url | B.url | C.url" '(union (-> A :url) (-> B :url) (-> C :url))
      "A.url | (B.url | C.url)" '(union (-> A :url) (-> B :url) (-> C :url))
      "(A.url | B.url) | (C.url | D.url)"
      '(union (-> A :url) (-> B :url) (-> C :url) (-> D :url))))

  (testing "functions"
    (are [expr form] (= form (compiled-form expr) (round-trip form) (reparse form))
      "Observation.value.as(Quantity)" '(-> Observation :value (fn/as fhir/Quantity))
      "Observation.value.ofType(Quantity)" '(-> Observation :value (fn/ofType fhir/Quantity))
      "Observation.value.ofType(code)" '(-> Observation :value (fn/ofType fhir/code))
      "Patient.name.exists()" '(-> Patient :name (fn/exists))
      "Patient.name.exists(given)" '(-> Patient :name (fn/exists :given))
      "Observation.subject.where(resolve() is Patient)"
      '(-> Observation :subject (fn/where (is (fn/resolve) fhir/Patient)))
      "Patient.name.first()" '(-> Patient :name (fn/first))
      "Patient.extension('url-1')" '(-> Patient (fn/extension ["url-1"]))
      "Patient.extension()" '(-> Patient (fn/extension))
      "Patient.managingOrganization.resolve()"
      '(-> Patient :managingOrganization (fn/resolve)))))

(deftest compile-built-forms-test
  (testing "the compiled form evaluates like the compiled expression"
    (are [form result] (= result (fhir-path/eval resolver (fhir-path/compile form)
                                                 {:fhir/type :fhir/Patient :id "0"}))
      '(-> Patient :id) ["0"]
      '(-> Observation :id) []
      '(union (-> Patient :id) (-> Resource :id)) ["0"]
      '(+ (-> Patient :id) ["1"]) ["01"]
      '(index (-> Patient :id) [0]) ["0"]
      '(-> Resource (fn/ofType fhir/Patient) :id) ["0"]))

  (testing "invalid forms"
    (are [form message] (given (fhir-path/compile form)
                          ::anom/category := ::anom/incorrect
                          ::anom/message := message)
      '(fn/foo) "unknown function `foo` in expression `foo()`"
      '(fn/as) "missing type specifier in `as` function in expression `as()`"
      '(fn/as :a fhir/Patient :b) "invalid form `(fn/as :a fhir/Patient :b)` in expression `as(a, Patient, b)`"
      '(fn/ofType fhir/Patient :a) "invalid form `(fn/ofType fhir/Patient :a)` in expression `ofType(Patient, a)`"
      '(fn/where) "missing criteria in `where` function in expression `where()`"
      '(fn/where :a :b) "invalid form `(fn/where :a :b)` in expression `where(a, b)`"
      '(fn/exists :a :b) "invalid form `(fn/exists :a :b)` in expression `exists(a, b)`"
      '(fn/extension :a :b) "invalid form `(fn/extension :a :b)` in expression `extension(a, b)`"
      '(fn/first :a) "invalid form `(fn/first :a)` in expression `first(a)`"
      '(fn/ofType Patient) "invalid type specifier `Patient` in expression `ofType(Patient)`"
      '(fn/ofType fhir/Foo) "unknown FHIR type `Foo` in expression `ofType(Foo)`"
      [2147483648] "integer literal `2147483648` out of range in expression `2147483648`"))

  (testing "invalid forms that can't be unparsed"
    (are [form message] (given (fhir-path/compile form)
                          ::anom/category := ::anom/incorrect
                          ::anom/message := message)
      '([1]) "invalid form `([1])`"
      'fhir/Patient "invalid form `fhir/Patient`"
      '(->) "invalid form `(->)`"
      '(-> Patient) "invalid form `(-> Patient)`"
      '(+ [1]) "invalid form `(+ [1])`"
      '(is :a) "invalid form `(is :a)`"
      '(union (-> Patient :id)) "invalid form `(union (-> Patient :id))`"
      '(where :a) "invalid form `(where :a)`"
      :fhir/type "invalid form `:fhir/type`"
      '(-> Patient "id") "invalid form `\"id\"`")))

(deftest unparse-test
  (testing "normalizes the expression"
    (are [expr unparsed] (= unparsed (fhir-path/unparse (fhir-path/parse expr)))
      "  ValueSet . url  " "ValueSet.url"
      "(ValueSet.url)" "ValueSet.url"
      "(Observation.value as Quantity)" "Observation.value as Quantity"
      "A.url | (B.url | C.url)" "A.url | B.url | C.url"
      "Patient.gender != 'male' and Patient.active = true"
      "(Patient.gender != 'male') and (Patient.active = true)"))

  (testing "keeps parentheses and syntax needed to parse back"
    (are [expr] (= expr (fhir-path/unparse (fhir-path/parse expr)))
      "{}"
      "true"
      "'foo'"
      "0.1"
      "1.0"
      "@2020"
      "@2020T"
      "@2020-01-02T"
      "@2020-01-02T03:04:05.123Z"
      "gender"
      "Patient.name[0].given"
      "(Patient.name | Patient.address).use"
      "(Observation.value as Quantity) | Observation.component.value.ofType(Quantity)"
      "(Patient.id + '1') is string"
      "Observation.subject.where(resolve() is Patient)"
      "Patient.name.exists(given)"
      "Patient.extension('url-1').value"
      "'foo'.length()"
      "'it\\'s'"
      "'a\\\\b\\n'"
      "x.union(y)"
      "union(x)"
      "union(x) | y"
      "nth(a, b)"))

  (testing "decimals keep a fraction"
    (are [form unparsed] (= unparsed (fhir-path/unparse form))
      [1M] "1.0"
      [10M] "10.0"
      [1E+1M] "10.0"
      [1.50M] "1.50"))

  (testing "invalid forms"
    (are [form message] (given (fhir-path/unparse form)
                          ::anom/category := ::anom/incorrect
                          ::anom/message := message)
      [1 2] "invalid form `[1 2]`"
      [:a] "invalid form `[:a]`"
      'fhir/Patient "invalid form `fhir/Patient`"
      '(->) "invalid form `(->)`"
      '(-> Patient) "invalid form `(-> Patient)`"
      '(-> Patient [1]) "invalid form `[1]`"
      '(+ [1]) "invalid form `(+ [1])`"
      '(is :a) "invalid form `(is :a)`"
      '(index :a) "invalid form `(index :a)`"
      '(where :a) "invalid form `(where :a)`"
      :fhir/type "invalid form `:fhir/type`"
      '([1]) "invalid form `([1])`")))

;; union-branches

(defn- union-branches [expr]
  (fhir-path/union-branches (fhir-path/parse expr)))

(deftest union-branches-test
  (testing "single path is returned as a one-element vector"
    (is (= '[(-> Patient :gender)] (union-branches "Patient.gender"))))

  (testing "two-way union is split"
    (is (= '[(-> CapabilityStatement :url) (-> ValueSet :url)]
           (union-branches "CapabilityStatement.url | ValueSet.url"))))

  (testing "three-way union is split"
    (is (= '[(-> CapabilityStatement :url) (-> ValueSet :url)
             (-> StructureDefinition :url)]
           (union-branches
            "CapabilityStatement.url | ValueSet.url | StructureDefinition.url"))))

  (testing "parenthesized union on the right side is split"
    (is (= '[(-> A :url) (-> B :url) (-> C :url)]
           (union-branches "A.url | (B.url | C.url)"))))

  (testing "branches keep their filters"
    (is (= '[(as (-> Observation :value) fhir/CodeableConcept)
             (-> Observation :component :value (fn/ofType fhir/CodeableConcept))]
           (union-branches "(Observation.value as CodeableConcept) | Observation.component.value.ofType(CodeableConcept)"))))

  (testing "union inside a path is not split"
    (is (= '[(-> (union (-> A :name) (-> A :address)) :use)]
           (union-branches "(A.name | A.address).use"))))

  (testing "non-union expression is not split on inner dots"
    (is (= '[(-> Patient :name :given)] (union-branches "Patient.name.given")))))

;; element-path

(deftest element-path-test
  (testing "a path of elements"
    (is (= '(-> Patient :birthDate)
           (fhir-path/element-path '(-> Patient :birthDate)))))

  (testing "type filters keep the path"
    (are [form] (= '(-> Observation :value) (fhir-path/element-path form))
      '(as (-> Observation :value) fhir/Quantity)
      '(-> Observation :value (fn/as fhir/Quantity))
      '(-> Observation :value (fn/ofType fhir/Quantity))))

  (testing "where keeps the path"
    (is (= '(-> Observation :subject)
           (fhir-path/element-path
            '(-> Observation :subject (fn/where (is (fn/resolve) fhir/Patient))))))
    (is (= '(-> Patient :name :given)
           (fhir-path/element-path '(-> Patient :name (fn/where [true]) :given)))))

  (testing "navigating from a filtered path"
    (is (= '(-> Observation :value :code)
           (fhir-path/element-path
            '(-> (as (-> Observation :value) fhir/Quantity) :code)))))

  (testing "other forms have no path"
    (are [form] (nil? (fhir-path/element-path form))
      'Patient
      :birthDate
      '(-> Patient :name (fn/first))
      '(-> Patient (fn/extension ["url-164231"]))
      '(index (-> Patient :name) [0])
      '(-> (union (-> Patient :name) (-> Patient :address)) :use)
      ["foo"])))
