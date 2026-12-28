(ns blaze.elm.compiler.core-test
  (:require
   [blaze.anomaly :as ba]
   [blaze.coll.core :as coll]
   [blaze.elm.compiler-spec]
   [blaze.elm.compiler.core :as core]
   [blaze.elm.compiler.core-spec]
   [blaze.elm.compiler.macros :refer [reify-expr]]
   [blaze.test-util :as tu]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [are deftest is testing]]
   [cognitect.anomalies :as anom]
   [juxt.iota :refer [given]])
  (:import
   [java.time.temporal ChronoUnit]))

(set! *warn-on-reflection* true)
(st/instrument)

(test/use-fixtures :each tu/fixture)

(deftest attach-cache-test
  (testing "nil expressions will be returned unchanged"
    (is (nil? (first ((first (core/-attach-cache nil nil)))))))

  (testing "expressions of type Object will be returned unchanged"
    (let [expression (Object.)]
      (is (identical? expression (first ((first (core/-attach-cache expression nil))))))))

  (testing "expressions of type IReduceInit will be returned unchanged"
    (let [expression (coll/eduction identity [])]
      (is (identical? expression (first ((first (core/-attach-cache expression nil))))))))

  (testing "seqs will be returned unchanged"
    (let [expression (seq [1 2])]
      (is (identical? expression (first ((first (core/-attach-cache expression nil))))))))

  (testing "maps will be returned unchanged"
    (let [expression {:a 1}]
      (is (identical? expression (first ((first (core/-attach-cache expression nil)))))))))

(deftest resolve-refs-test
  (testing "nil expressions will be returned unchanged"
    (is (nil? (core/-resolve-refs nil {}))))

  (testing "expressions of type Object will be returned unchanged"
    (let [expression (Object.)]
      (is (identical? expression (core/-resolve-refs expression {})))))

  (testing "expressions of type IReduceInit will be returned unchanged"
    (let [expression (coll/eduction identity [])]
      (is (identical? expression (core/-resolve-refs expression {})))))

  (testing "maps will be returned unchanged"
    (let [expression {:a 1}]
      (is (identical? expression (core/-resolve-refs expression {}))))))

(deftest optimize-test
  (testing "nil expressions will be returned unchanged"
    (is (nil? (core/-optimize nil nil))))

  (testing "expressions of type Object will be returned unchanged"
    (let [expression (Object.)]
      (is (identical? expression (core/-optimize expression nil)))))

  (testing "expressions of type IReduceInit will be returned unchanged"
    (let [expression (coll/eduction identity [])]
      (is (identical? expression (core/-optimize expression nil)))))

  (testing "maps will be returned unchanged"
    (let [expression {:a 1}]
      (is (identical? expression (core/-optimize expression nil))))))

(deftest type-symbol-test
  (testing "ELM types"
    (is (= 'elm/date-time (core/type-symbol "{urn:hl7-org:elm-types:r1}DateTime"))))

  (testing "FHIR types"
    (is (= 'fhir/Coding (core/type-symbol "{http://hl7.org/fhir}Coding"))))

  (testing "types of other namespaces"
    (is (nil? (core/type-symbol "{urn:foo}Bar"))))

  (testing "nil"
    (is (nil? (core/type-symbol nil)))))

(deftest function-call-form-test
  (testing "arity 0"
    (is (= '((fn [] 1)) (core/function-call-form "f" [] 1 []))))

  (testing "arity 2"
    (is (= '((fn [x y] (add x y)) 1 2)
           (core/function-call-form "f" ["x" "y"] '(add x y) [1 2]))))

  (testing "operand names that aren't valid symbols are strings"
    (is (= '((fn ["x y"] (ref "x y")) 1)
           (core/function-call-form "f" ["x y"] '(ref "x y") [1]))))

  (testing "the form doesn't depend on the function name"
    (is (= (core/function-call-form "f" ["x"] 'x [1])
           (core/function-call-form "g" ["x"] 'x [1]))))

  (testing "the name is attached as metadata"
    (is (= "f" (::core/function-name (meta (core/function-call-form "f" [] 1 []))))))

  (testing "the form is a list"
    (is (list? (core/function-call-form "f" [] 1 [])))))

(defn- form-expr [form]
  (reify-expr core/Expression
    (-form [_]
      form)))

(deftest display-form-test
  (testing "function calls are displayed with their name"
    (is (= '(call "f" 1)
           (core/display-form (form-expr (core/function-call-form "f" ["x"] 'x [1]))))))

  (testing "function calls in operands are displayed with their name"
    (let [g (core/function-call-form "g" [] 1 [])]
      (is (= '(call "f" (call "g"))
             (core/display-form (form-expr (core/function-call-form "f" ["x"] 'x [g])))))))

  (testing "function calls inside lists, vectors and maps are displayed with their name"
    (let [f (core/function-call-form "f" [] 1 [])]
      (is (= '(exists (call "f"))
             (core/display-form (form-expr (list 'exists f)))))
      (is (= '[(call "f")]
             (core/display-form (form-expr [f]))))
      (is (= '{"a" (call "f")}
             (core/display-form (form-expr {"a" f}))))))

  (testing "forms with a display form are displayed as that"
    (is (= '(retrieve "Observation" [["code:in" "url-1"]])
           (core/display-form
            (form-expr
             (list 'retrieve "Observation"
                   (core/with-display-form [["code" "system|code"]]
                     [["code:in" "url-1"]])))))))

  (testing "the display form doesn't change the form"
    (is (= [["code" "system|code"]]
           (core/with-display-form [["code" "system|code"]] [["code:in" "url-1"]]))))

  (testing "anonymous function applications without name stay unchanged"
    (is (= '((fn [] 1)) (core/display-form (form-expr '((fn [] 1)))))))

  (testing "other forms stay unchanged"
    (is (= '(add 1 2) (core/display-form (form-expr '(add 1 2)))))
    (is (= 1 (core/display-form 1)))
    (is (= 'nil (core/display-form nil)))))

(deftest attached-display-form-test
  (testing "returns the attached display form"
    (is (= [["code:in" "url-1"]]
           (core/attached-display-form
            (core/with-display-form [["code" "system|code"]] [["code:in" "url-1"]])))))

  (testing "returns nil without an attached display form"
    (is (nil? (core/attached-display-form [["code" "system|code"]])))))

(deftest to-chrono-unit-test
  (are [precision chrono-unit] (= chrono-unit (core/to-chrono-unit precision))
    "year" ChronoUnit/YEARS
    "Year" ChronoUnit/YEARS
    "month" ChronoUnit/MONTHS
    "Month" ChronoUnit/MONTHS
    "week" ChronoUnit/WEEKS
    "Week" ChronoUnit/WEEKS
    "day" ChronoUnit/DAYS
    "Day" ChronoUnit/DAYS
    "hour" ChronoUnit/HOURS
    "Hour" ChronoUnit/HOURS
    "minute" ChronoUnit/MINUTES
    "Minute" ChronoUnit/MINUTES
    "second" ChronoUnit/SECONDS
    "Second" ChronoUnit/SECONDS
    "millisecond" ChronoUnit/MILLIS
    "Millisecond" ChronoUnit/MILLIS))

(deftest identifier-form-test
  (testing "identifiers with the syntax of unquoted CQL identifiers are symbols"
    (are [name] (= (symbol name) (core/identifier-form name) (core/identifier-ref-form name))
      "P"
      "Foo"
      "_x1"
      "distinct"))

  (testing "other identifiers are strings and referenced by `ref`"
    (are [name] (and (= name (core/identifier-form name))
                     (= (list 'ref name) (core/identifier-ref-form name)))
      "my alias"
      "a/b"
      "1x"
      "a-b"
      "nil"
      "true"
      "false"))

  (testing "the name of a binding form"
    (is (= "P" (core/identifier-name 'P)))
    (is (= "my alias" (core/identifier-name "my alias")))))

(defrecord TestRecord [a])

(deftest postwalk-test
  (testing "descends into lists, vectors and maps"
    (is (= '(f [2 {:a 2}]) (core/postwalk #(if (= 1 %) 2 %) '(f [1 {:a 1}])))))

  (testing "keeps metadata"
    (is (= {:a 1} (meta (core/postwalk identity (with-meta '(f 1) {:a 1})))))
    (is (= {:a 1} (meta (core/postwalk identity (with-meta [1] {:a 1}))))))

  (testing "doesn't descend into records"
    (let [r (->TestRecord 1)]
      (is (identical? r (core/postwalk #(if (= 1 %) 2 %) r))))))

(deftest parse-test
  (testing "missing type"
    (is (thrown-with-msg? AssertionError #"Missing :type in expression `\{\}`."
                          (core/parse* {} {}))))

  (testing "unsupported ELM expression type"
    (given (ba/try-anomaly (core/parse* {} {:type "Foo"}))
      ::anom/category := ::anom/unsupported
      ::anom/message := "Unsupported ELM expression type: Foo")))

(deftest compile-test
  (testing "values compile into themselves"
    (are [x] (= x (core/compile* {} x))
      nil
      1
      "a"
      :a))

  (testing "unknown operator"
    (given (ba/try-anomaly (core/compile* {} '(foo 1)))
      ::anom/category := ::anom/incorrect
      ::anom/message := "Unknown operator `foo` in form `(foo 1)`."))

  (testing "invalid form"
    (given (ba/try-anomaly (core/compile* {} '(1 2)))
      ::anom/category := ::anom/incorrect
      ::anom/message := "Invalid form `(1 2)`.")))

(deftest sub-forms-test
  (testing "descends into lists, vectors and maps"
    (is (= '[(f [1 {:a 2}]) f [1 {:a 2}] 1 {:a 2} 2] (core/sub-forms '(f [1 {:a 2}])))))

  (testing "doesn't descend into records"
    (let [r (->TestRecord 1)]
      (is (= [r] (core/sub-forms r))))))

(deftest operator-form-test
  (are [form] (true? (core/operator-form? '#{f g} form))
    '(f 1)
    '(g))

  (are [form] (false? (core/operator-form? '#{f g} form))
    '(h 1)
    'f
    '[f]
    nil))

(deftest bloom-filter-allowed-test
  (testing "in the Patient context"
    (are [form] (true? (core/bloom-filter-allowed? {:eval-context "Patient"} form))
      '(exists (retrieve-related "Patient" (context-resource) "Observation"))
      '(exists (eduction-query (filter (fn [O] (:status O))) (expr-ref "Observations")))))

  (testing "not in other contexts"
    (are [context] (false? (core/bloom-filter-allowed? context '(exists (expr-ref "Observations"))))
      {}
      {:eval-context "Unfiltered"}
      {:eval-context "Specimen"}))

  (testing "not if the result depends on resources not related to the patient"
    (are [form] (false? (core/bloom-filter-allowed? {:eval-context "Patient"} form))
      '(exists (retrieve "Organization"))
      '(exists (expr-ref-each "Patient" "Observations"))
      '(exists (vector-query distinct (retrieve "Organization")))))

  (testing "not if the result depends on operands of surrounding function calls"
    (let [context (-> {:eval-context "Patient"}
                      (core/with-operand-names ["x"])
                      (core/with-operand-names ["my operand"]))]
      (are [form] (false? (core/bloom-filter-allowed? context form))
        '(exists x)
        '(exists (ref "my operand"))
        '(exists (eduction-query (filter (fn [O] (equal (:status O) x))) (expr-ref "Observations"))))

      (is (true? (core/bloom-filter-allowed? context '(exists (expr-ref "Observations"))))))))

(deftest operands-test
  (testing "exact number of operands"
    (is (= [1 2] (core/operands '(f 1 2) 2))))

  (testing "range of numbers of operands"
    (is (= [1] (core/operands '(f 1) 1 2)))
    (is (= [1 2] (core/operands '(f 1 2) 1 2))))

  (testing "wrong number of operands"
    (given (ba/try-anomaly (core/operands '(f 1) 2))
      ::anom/category := ::anom/incorrect
      ::anom/message := "Wrong number of operands in form `(f 1)`.")))
