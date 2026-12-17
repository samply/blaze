(ns blaze.elm.compiler.reusing-logic-test
  "9. Reusing Logic

  Section numbers are according to
  https://cql.hl7.org/04-logicalspecification.html."
  (:require
   [blaze.anomaly :as ba]
   [blaze.db.api-stub :as api-stub :refer [with-db with-system-data]]
   [blaze.elm.code :as code]
   [blaze.elm.compiler :as c]
   [blaze.elm.compiler.core :as core]
   [blaze.elm.compiler.core-spec]
   [blaze.elm.compiler.function :as function]
   [blaze.elm.compiler.function-spec]
   [blaze.elm.compiler.test-util :as ctu :refer [has-form]]
   [blaze.elm.concept :refer [concept]]
   [blaze.elm.date-time :as date-time]
   [blaze.elm.expression.cache :as ec]
   [blaze.elm.interval :as interval]
   [blaze.elm.literal :as elm]
   [blaze.elm.literal-spec]
   [blaze.elm.protocols :as p]
   [blaze.elm.quantity :refer [quantity]]
   [blaze.fhir.spec.type :as type]
   [blaze.fhir.spec.type.system :as system]
   [blaze.module.test-util :refer [with-system]]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [are deftest is testing]]
   [cognitect.anomalies :as anom]
   [juxt.iota :refer [given]]))

(set! *warn-on-reflection* true)
(st/instrument)
(ctu/instrument-compile)

(defn- fixture [f]
  (st/instrument)
  (ctu/instrument-compile)
  (f)
  (st/unstrument))

(test/use-fixtures :each fixture)

;; 9.2. ExpressionRef
;;
;; The ExpressionRef type defines an expression that references a previously
;; defined NamedExpression. The result of evaluating an ExpressionReference is
;; the result of evaluating the referenced NamedExpression.
(deftest compile-expression-ref-test
  (testing "Throws error on missing expression"
    (given (ba/try-anomaly (ctu/compile {} #elm/expression-ref "name-170312"))
      ::anom/category := ::anom/incorrect
      ::anom/message := "Expression definition `name-170312` not found."
      :name := "name-170312"))

  (testing "Eval"
    (let [library {:statements {:def [{:type "ExpressionDef"
                                       :name "name-170312"}]}}
          expr (ctu/compile {:library library} #elm/expression-ref "name-170312")]
      (is (= ::result (core/-eval expr {:expression-defs {"name-170312" {:expression ::result}}} nil nil)))))

  (testing "form and static"
    (let [library {:statements {:def [{:type "ExpressionDef"
                                       :name "name-170312"}]}}
          expr (ctu/compile {:library library} #elm/expression-ref "name-170312")]

      (has-form expr '(expr-ref "name-170312"))

      (is (false? (core/-static expr)))))

  (testing "in Unfiltered context"
    (testing "referencing an Unfiltered expression"
      (let [library {:statements {:def [{:type "ExpressionDef"
                                         :name "name-170312"
                                         :context "Unfiltered"}]}}
            expr (ctu/compile {:library library :eval-context "Unfiltered"}
                              #elm/expression-ref "name-170312")]

        (testing "eval"
          (is (= ::result (core/-eval expr {:expression-defs {"name-170312" {:expression ::result}}} nil nil))))

        (testing "form"
          (has-form expr '(expr-ref "name-170312")))))

    (testing "referencing a Patient expression"
      (let [library {:statements {:def [{:type "ExpressionDef"
                                         :name "name-170312"
                                         :context "Patient"}]}}
            ctx {:library library :eval-context "Unfiltered"}
            elm #elm/expression-ref "name-170312"]

        (testing "eval"
          (with-system-data [{:blaze.db/keys [node]} api-stub/mem-node-config]
            [[[:put {:fhir/type :fhir/Patient :id "0"}]
              [:put {:fhir/type :fhir/Patient :id "1"}]]]

            (with-db [db node]
              (let [expr (ctu/compile ctx elm)
                    patient-expr (ctu/compile {:node node :eval-context "Patient" :library {}}
                                              ctu/patient-retrieve-elm)
                    eval-ctx {:db db
                              :expression-defs {"name-170312" {:expression patient-expr}}}]
                (given (core/-eval expr eval-ctx nil nil)
                  count := 2
                  [0 0 :id] := "0"
                  [1 0 :id] := "1"))))

          (testing "with missing expression definition"
            (given (ba/try-anomaly (core/-eval (ctu/compile ctx elm) {:expression-defs {}} nil nil))
              ::anom/category := ::anom/incorrect
              ::anom/message := "Expression definition `name-170312` not found.")))

        (testing "equals/hashCode"
          (let [expr-1 (ctu/compile ctx elm)
                expr-2 (ctu/compile ctx elm)]
            (is (.equals ^Object expr-1 expr-2))
            (is (= (.hashCode ^Object expr-1) (.hashCode ^Object expr-2)))))

        (testing "form"
          (has-form (ctu/compile ctx elm) '(expr-ref-each "Patient" "name-170312")))))))

;; 9.4. FunctionRef
;;
;; The FunctionRef type defines an expression that invokes a previously defined
;; function. The result of evaluating each operand is passed to the function.
(defn- retrieve-form [type]
  (list 'exists (list 'retrieve-related "Patient" '(context-resource) type)))

(defmacro testing-function-ref-attach-cache [name]
  `(testing "attach cache"
     (with-redefs [ec/get #(do (assert (= ::cache %1)) (c/form %2))]
       (with-system [{node# :blaze.db/node} api-stub/mem-node-config]
         (let [elm# #elm/function-ref [~name #elm/exists #elm/retrieve{:type "Observation"}]
               ctx# {:node node# :eval-context "Patient"}
               expr# (ctu/compile ctx# elm#)]
           (given (st/with-instrument-disabled (c/attach-cache expr# ::cache))
             count := 2
             [0] := expr#
             [1 count] := 1
             [1 0] := (retrieve-form "Observation")))))))

(defmacro testing-function-ref-resolve-refs [name]
  `(testing "resolve expression references"
     (let [elm# #elm/function-ref [~name #elm/expression-ref "x"]
           expr-def# {:type "ExpressionDef" :name "x" :expression "y"
                      :context "Unfiltered"}
           ctx# {:library {:statements {:def [expr-def#]}}}
           expr# (c/resolve-refs (ctu/compile ctx# elm#) {"x" expr-def#})]
       (has-form expr# '(~'call ~name "y")))))

(defmacro testing-function-ref-optimize [name]
  `(testing "optimize"
     (let [elm# #elm/function-ref [~name #ctu/optimizeable "x"]
           expr# (st/with-instrument-disabled (c/optimize (ctu/compile {} elm#) nil))]
       (has-form expr# (list '~'call ~name '~'(optimized "x"))))))

(defn- function-def
  "Returns a Patient FunctionDef with `name`, `operand-names` and the ELM
  `expression` as body."
  [name operand-names expression]
  {:type "FunctionDef"
   :name name
   :context "Patient"
   :operand (mapv (partial hash-map :name) operand-names)
   :expression expression})

(defn- function-compile-ctx
  "Returns a compile context with a library holding the `defs` and the
  parameters `a`, `b` and `c`."
  [node & defs]
  {:library {:parameters {:def [{:name "a"} {:name "b"} {:name "c"}]}
             :statements {:def (vec defs)}}
   :node node
   :eval-context "Patient"})

(deftest compile-function-ref-test
  (testing "Throws error on missing function"
    (given (ba/try-anomaly (ctu/compile {} #elm/function-ref ["name-175844"]))
      ::anom/category := ::anom/incorrect
      ::anom/message := "Function definition with name `name-175844` and arity 0 not found."
      :name := "name-175844"
      :arity := 0))

  (testing "Throws error on recursive function"
    (let [def (function-def "name-180000" ["x"] (elm/function-ref ["name-180000" #elm/operand-ref "x"]))]
      (given (ba/try-anomaly (ctu/compile {:library {:statements {:def [def]}}}
                                          (elm/function-ref ["name-180000" #elm/integer "1"])))
        ::anom/category := ::anom/unsupported
        ::anom/message := "Unsupported recursive call of the function `name-180000`."
        :name := "name-180000")))

  (testing "Throws error on functions of different arities calling each other"
    (let [def-1 (function-def "name-184000" ["x"] (elm/function-ref ["name-184000" #elm/operand-ref "x" #elm/integer "1"]))
          def-2 (function-def "name-184000" ["x" "y"] (elm/function-ref ["name-184000" #elm/operand-ref "x"]))]
      (given (ba/try-anomaly (ctu/compile {:library {:statements {:def [def-1 def-2]}}}
                                          (elm/function-ref ["name-184000" #elm/integer "1"])))
        ::anom/category := ::anom/unsupported
        ::anom/message := "Unsupported recursive call of the function `name-184000`."
        :name := "name-184000")))

  (testing "Function body is parsed in the context of the function definition"
    (with-system [{:blaze.db/keys [node]} api-stub/mem-node-config]
      (let [def (assoc (function-def "name-183000" [] #elm/retrieve{:type "Observation"})
                       :context "Unfiltered")
            expr (ctu/compile (function-compile-ctx node def)
                              (elm/function-ref ["name-183000"]))]
        (has-form expr '((fn [] (retrieve "Observation")))))))

  (testing "Function calling another function"
    (let [def-1 (function-def "name-181000" ["x"] #elm/negate #elm/operand-ref "x")
          def-2 (function-def "name-182000" ["y"] (elm/function-ref ["name-181000" #elm/operand-ref "y"]))
          expr (ctu/compile {:library {:statements {:def [def-1 def-2]}}}
                            (elm/function-ref ["name-182000" #elm/integer "1"]))]

      (testing "eval"
        (is (= -1 (core/-eval expr {} nil nil))))

      (testing "form"
        (has-form expr '((fn [y] ((fn [x] (negate x)) y)) 1)))

      (testing "display form"
        (is (= '(call "name-182000" 1) (c/display-form expr))))))

  (testing "Function calling a function with the same name but a different arity"
    (let [def-1 (function-def "name-185000" ["x" "y"] #elm/add [#elm/operand-ref "x" #elm/operand-ref "y"])
          def-2 (function-def "name-185000" ["x"] (elm/function-ref ["name-185000" #elm/operand-ref "x" #elm/integer "1"]))
          expr (ctu/compile {:library {:statements {:def [def-1 def-2]}}}
                            (elm/function-ref ["name-185000" #elm/integer "41"]))]

      (testing "eval"
        (is (= 42 (core/-eval expr {} nil nil))))

      (testing "form"
        (has-form expr '((fn [x] ((fn [x y] (add x y)) x 1)) 41)))))

  (testing "Custom function with arity 0"
    (with-system [{:blaze.db/keys [node]} api-stub/mem-node-config]
      (let [function-name "name-210650"
            fn-expr (ctu/compile {} #elm/integer "1")
            compile-ctx (function-compile-ctx node (function-def function-name [] #elm/integer "1"))
            elm (elm/function-ref [function-name])
            expr (ctu/compile compile-ctx elm)]

        (testing "eval"
          (is (= 1 (core/-eval expr {} nil nil))))

        (testing "expression is dynamic"
          (is (false? (core/-static expr))))

        (testing "attach cache"
          (is (= [expr nil] (st/with-instrument-disabled (c/attach-cache expr ::cache)))))

        (ctu/testing-constant-patient-count expr)

        (testing "resolve expression references"
          (has-form (c/resolve-refs expr {}) '((fn [] 1))))

        (testing "optimize"
          (has-form (core/-optimize expr nil) '((fn [] 1))))

        (testing "form"
          (has-form expr '((fn [] 1))))

        (testing "display form"
          (is (= (list 'call function-name) (c/display-form expr))))

        (testing "equals"
          (is (= expr (function/arity-0 function-name fn-expr)))

          (testing "a function with a different name but the same body is equal"
            (is (= expr (function/arity-0 "other-name" fn-expr))))

          (testing "a function with the same name but a different body is different"
            (is (not= expr (function/arity-0 function-name (ctu/compile {} #elm/integer "2")))))))))

  (testing "Custom function with arity 1"
    (with-system [{:blaze.db/keys [node]} api-stub/mem-node-config]
      (let [function-name "name-180815"
            fn-def (function-def function-name ["x"] #elm/negate #elm/operand-ref "x")
            fn-expr (ctu/compile {} #elm/negate #elm/operand-ref "x")
            fn-form '(fn [x] (negate x))
            compile-ctx (function-compile-ctx node fn-def)
            elm (elm/function-ref [function-name #elm/parameter-ref "a"])
            expr (ctu/compile compile-ctx elm)]

        (testing "eval"
          (are [a res] (= res (core/-eval expr {} nil {"a" a}))
            1 -1
            -1 1
            0 0))

        (testing "expression is dynamic"
          (is (false? (core/-static expr))))

        (testing "attach cache"
          (with-redefs [ec/get #(do (assert (= ::cache %1)) (c/form %2))]
            (let [elm (elm/function-ref [function-name #elm/exists #elm/retrieve{:type "Observation"}])
                  expr (ctu/compile compile-ctx elm)]
              (given (st/with-instrument-disabled (c/attach-cache expr ::cache))
                count := 2
                [0] := expr
                [1 count] := 1
                [1 0] := (retrieve-form "Observation")))))

        (ctu/testing-constant-patient-count expr)

        (testing "resolve expression references"
          (let [elm (elm/function-ref [function-name #elm/expression-ref "x"])
                expr-def {:type "ExpressionDef" :name "x" :expression "a"
                          :context "Unfiltered"}
                ctx (function-compile-ctx node fn-def expr-def)
                expr (c/resolve-refs (ctu/compile ctx elm) {"x" expr-def})]
            (has-form expr (list fn-form "a"))))

        (testing "optimize"
          (let [elm (elm/function-ref [function-name #ctu/optimizeable "x"])
                expr (st/with-instrument-disabled (c/optimize (ctu/compile compile-ctx elm) nil))]
            (has-form expr (list fn-form '(optimized "x")))))

        (testing "form"
          (has-form expr (list fn-form 'a)))

        (testing "display form"
          (is (= (list 'call function-name 'a) (c/display-form expr))))

        (testing "equals"
          (let [op (ctu/compile compile-ctx #elm/parameter-ref "a")]
            (is (= expr (function/arity-1 function-name fn-expr "x" op)))

            (testing "a function with a different name but the same body is equal"
              (is (= expr (function/arity-1 "other-name" fn-expr "x" op))))

            (testing "a function with the same name but a different body is different"
              (let [fn-expr (ctu/compile {} #elm/operand-ref "x")]
                (is (not= expr (function/arity-1 function-name fn-expr "x" op)))))

            (testing "a function with the same name and body but a different operand name is different"
              (is (not= expr (function/arity-1 function-name fn-expr "y" op)))))))))

  (testing "Custom function with arity 2"
    (with-system [{:blaze.db/keys [node]} api-stub/mem-node-config]
      (let [function-name "name-184652"
            fn-def (function-def function-name ["x" "y"] #elm/add [#elm/operand-ref "x" #elm/operand-ref "y"])
            fn-expr (ctu/compile {} #elm/add [#elm/operand-ref "x" #elm/operand-ref "y"])
            fn-form '(fn [x y] (add x y))
            compile-ctx (function-compile-ctx node fn-def)
            elm (elm/function-ref [function-name #elm/parameter-ref "a" #elm/parameter-ref "b"])
            expr (ctu/compile compile-ctx elm)]

        (testing "eval"
          (are [a b res] (= res (core/-eval expr {} nil {"a" a "b" b}))
            1 1 2
            1 0 1
            0 1 1))

        (testing "expression is dynamic"
          (is (false? (core/-static expr))))

        (testing "attach cache"
          (with-redefs [ec/get #(do (assert (= ::cache %1)) (c/form %2))]
            (let [elm (elm/function-ref [function-name
                                         #elm/exists #elm/retrieve{:type "Observation"}
                                         #elm/exists #elm/retrieve{:type "Condition"}])
                  expr (ctu/compile compile-ctx elm)]
              (given (st/with-instrument-disabled (c/attach-cache expr ::cache))
                count := 2
                [0] := expr
                [1 count] := 2
                [1 0] := (retrieve-form "Observation")
                [1 1] := (retrieve-form "Condition")))))

        (ctu/testing-constant-patient-count expr)

        (testing "resolve expression references"
          (let [elm (elm/function-ref [function-name
                                       #elm/expression-ref "x"
                                       #elm/expression-ref "y"])
                expr-defs [{:type "ExpressionDef" :name "x" :expression "a"
                            :context "Unfiltered"}
                           {:type "ExpressionDef" :name "y" :expression "b"
                            :context "Unfiltered"}]
                ctx (apply function-compile-ctx node fn-def expr-defs)
                expr (c/resolve-refs (ctu/compile ctx elm) (zipmap ["x" "y"] expr-defs))]
            (has-form expr (list fn-form "a" "b"))))

        (testing "optimize"
          (let [elm (elm/function-ref [function-name #ctu/optimizeable "x"
                                       #ctu/optimizeable "y"])
                expr (st/with-instrument-disabled (c/optimize (ctu/compile compile-ctx elm) nil))]
            (has-form expr (list fn-form '(optimized "x") '(optimized "y")))))

        (testing "form"
          (has-form expr (list fn-form 'a 'b)))

        (testing "display form"
          (is (= (list 'call function-name 'a 'b)
                 (c/display-form expr))))

        (testing "equals"
          (let [op-1 (ctu/compile compile-ctx #elm/parameter-ref "a")
                op-2 (ctu/compile compile-ctx #elm/parameter-ref "b")]
            (is (= expr (function/arity-2 function-name fn-expr "x" "y" op-1 op-2)))

            (testing "a function with a different name but the same body is equal"
              (is (= expr (function/arity-2 "other-name" fn-expr "x" "y" op-1 op-2))))

            (testing "a function with the same name but a different body is different"
              (let [fn-expr (ctu/compile {} #elm/subtract [#elm/operand-ref "x" #elm/operand-ref "y"])]
                (is (not= expr (function/arity-2 function-name fn-expr "x" "y" op-1 op-2)))))

            (testing "a function with the same name and body but swapped operand names is different"
              (is (not= expr (function/arity-2 function-name fn-expr "y" "x" op-1 op-2)))))))))

  (testing "Custom function with arity 3"
    (with-system [{:blaze.db/keys [node]} api-stub/mem-node-config]
      (let [function-name "name-184652"
            body #elm/add [#elm/operand-ref "x" #elm/add [#elm/operand-ref "y" #elm/operand-ref "z"]]
            fn-def (function-def function-name ["x" "y" "z"] body)
            fn-expr (ctu/compile {} body)
            fn-form '(fn [x y z] (add x (add y z)))
            compile-ctx (function-compile-ctx node fn-def)
            elm (elm/function-ref [function-name #elm/parameter-ref "a" #elm/parameter-ref "b" #elm/parameter-ref "c"])
            expr (ctu/compile compile-ctx elm)]

        (testing "eval"
          (are [a b c res] (= res (core/-eval expr {} nil {"a" a "b" b "c" c}))
            1 1 1 3
            1 1 0 2
            1 0 0 1
            0 0 0 0))

        (testing "expression is dynamic"
          (is (false? (core/-static expr))))

        (testing "attach cache"
          (with-redefs [ec/get #(do (assert (= ::cache %1)) (c/form %2))]
            (let [elm (elm/function-ref [function-name
                                         #elm/exists #elm/retrieve{:type "Observation"}
                                         #elm/exists #elm/retrieve{:type "Condition"}
                                         #elm/exists #elm/retrieve{:type "Encounter"}])
                  expr (ctu/compile compile-ctx elm)]
              (given (st/with-instrument-disabled (c/attach-cache expr ::cache))
                count := 2
                [0] := expr
                [1 count] := 3
                [1 0] := (retrieve-form "Observation")
                [1 1] := (retrieve-form "Condition")
                [1 2] := (retrieve-form "Encounter")))))

        (ctu/testing-constant-patient-count expr)

        (testing "resolve expression references"
          (let [elm (elm/function-ref [function-name
                                       #elm/expression-ref "x"
                                       #elm/expression-ref "y"
                                       #elm/expression-ref "z"])
                expr-defs [{:type "ExpressionDef" :name "x" :expression "a"
                            :context "Unfiltered"}
                           {:type "ExpressionDef" :name "y" :expression "b"
                            :context "Unfiltered"}
                           {:type "ExpressionDef" :name "z" :expression "c"
                            :context "Unfiltered"}]
                ctx (apply function-compile-ctx node fn-def expr-defs)
                expr (c/resolve-refs (ctu/compile ctx elm) (zipmap ["x" "y" "z"] expr-defs))]
            (has-form expr (list fn-form "a" "b" "c"))))

        (testing "optimize"
          (let [elm (elm/function-ref [function-name #ctu/optimizeable "x"
                                       #ctu/optimizeable "y" #ctu/optimizeable "z"])
                expr (st/with-instrument-disabled (c/optimize (ctu/compile compile-ctx elm) nil))]
            (has-form expr (list fn-form '(optimized "x") '(optimized "y") '(optimized "z")))))

        (testing "form"
          (has-form expr (list fn-form 'a 'b 'c)))

        (testing "display form"
          (is (= (list 'call function-name 'a 'b 'c)
                 (c/display-form expr))))

        (testing "equals"
          (let [ops (map #(ctu/compile compile-ctx (elm/parameter-ref %)) ["a" "b" "c"])]
            (is (= expr (apply function/arity-n function-name fn-expr ["x" "y" "z"] ops)))

            (testing "a function with a different name but the same body is equal"
              (is (= expr (apply function/arity-n "other-name" fn-expr ["x" "y" "z"] ops))))

            (testing "a function with the same name but a different body is different"
              (let [fn-expr (ctu/compile {} #elm/list [#elm/operand-ref "x" #elm/operand-ref "y" #elm/operand-ref "z"])]
                (is (not= expr (apply function/arity-n function-name fn-expr ["x" "y" "z"] ops)))))

            (testing "a function with the same name and body but swapped operand names is different"
              (is (not= expr (apply function/arity-n function-name fn-expr ["z" "y" "x"] ops)))))))))

  (testing "ToQuantity"
    (let [compile-ctx {:library {:parameters {:def [{:name "x"}]}}}
          elm #elm/function-ref ["ToQuantity" #elm/parameter-ref "x"]
          expr (ctu/compile compile-ctx elm)]

      (testing "eval"
        (are [x res] (= res (core/-eval expr {} nil {"x" x}))
          #fhir/Quantity{:value #fhir/decimal 23M :code #fhir/code "kg"} (quantity 23M "kg")
          #fhir/Quantity{:value #fhir/decimal 42M} (quantity 42M "1")
          #fhir/Quantity{} nil))

      (testing "eval keeps more than 8 decimal places"
        (is (p/greater (core/-eval expr {} nil {"x" #fhir/Quantity{:value #fhir/decimal 5E-11M :code #fhir/code "mol/L"}})
                       (quantity 1M "pmol/L"))))

      (testing "expression is dynamic"
        (is (false? (core/-static expr))))

      (testing-function-ref-attach-cache "ToQuantity")

      (testing-function-ref-resolve-refs "ToQuantity")

      (testing-function-ref-optimize "ToQuantity")

      (testing "form"
        (has-form expr '(call "ToQuantity" x)))))

  (testing "ToDate"
    (let [compile-ctx {:library {:parameters {:def [{:name "x"}]}}}
          elm #elm/function-ref ["ToDate" #elm/parameter-ref "x"]
          expr (ctu/compile compile-ctx elm)
          eval-ctx {:now ctu/now}]

      (testing "eval"
        (are [x res] (= res (core/-eval expr eval-ctx nil {"x" x}))
          #fhir/date{:id "foo"} nil
          #fhir/date{:extension [#fhir/Extension{:url "foo"}]} nil
          #fhir/date #system/date "2023" #system/date"2023"
          #fhir/date #system/date "2023-05" #system/date"2023-05"
          #fhir/date #system/date "2023-05-07" #system/date"2023-05-07"))

      (testing "expression is dynamic"
        (is (false? (core/-static expr))))

      (testing-function-ref-attach-cache "ToDate")

      (testing-function-ref-resolve-refs "ToDate")

      (testing-function-ref-optimize "ToDate")

      (testing "form"
        (has-form expr '(call "ToDate" x)))))

  (testing "ToDateTime"
    (let [compile-ctx {:library {:parameters {:def [{:name "x"}]}}}
          elm #elm/function-ref ["ToDateTime" #elm/parameter-ref "x"]
          expr (ctu/compile compile-ctx elm)
          eval-ctx {:now ctu/now}]

      (testing "eval"
        (are [x res] (= res (core/-eval expr eval-ctx nil {"x" x}))
          #fhir/dateTime{:id "foo"} nil
          #fhir/dateTime{:extension [#fhir/Extension{:url "foo"}]} nil
          #fhir/dateTime #system/date-time "2022" #system/date-time"2022"
          #fhir/dateTime #system/date-time "2022-02" #system/date-time"2022-02"
          #fhir/dateTime #system/date-time "2022-02-22" #system/date-time"2022-02-22"
          #fhir/dateTime #system/date-time "2023-05-07T17:39" #system/date-time"2023-05-07T17:39"

          #fhir/instant{:id "foo"} nil
          #fhir/instant{:extension [#fhir/Extension{:url "foo"}]} nil
          #fhir/instant #system/date-time "2021-02-23T15:12:45Z" #system/date-time"2021-02-23T15:12:45"
          #fhir/instant #system/date-time "2021-02-23T15:12:45+01:00" #system/date-time"2021-02-23T14:12:45"))

      (testing "expression is dynamic"
        (is (false? (core/-static expr))))

      (testing-function-ref-attach-cache "ToDateTime")

      (testing-function-ref-resolve-refs "ToDateTime")

      (testing-function-ref-optimize "ToDateTime")

      (testing "form"
        (has-form expr '(call "ToDateTime" x)))))

  (testing "ToString"
    (let [compile-ctx {:library {:parameters {:def [{:name "x"}]}}}
          elm #elm/function-ref ["ToString" #elm/parameter-ref "x"]
          expr (ctu/compile compile-ctx elm)]

      (testing "eval"
        (are [x res] (= res (core/-eval expr {} nil {"x" x}))
          #fhir/string "string-195733" "string-195733"
          #fhir/uri "uri-195924" "uri-195924"
          #fhir/code{:id "foo" :value "code-211914"} "code-211914"
          #fhir/code{:id "foo"} nil))

      (testing "expression is dynamic"
        (is (false? (core/-static expr))))

      (testing-function-ref-attach-cache "ToString")

      (testing-function-ref-resolve-refs "ToString")

      (testing-function-ref-optimize "ToString")

      (testing "form"
        (has-form expr '(call "ToString" x)))))

  (testing "ToCode"
    (let [compile-ctx {:library {:parameters {:def [{:name "x"}]}}}
          elm #elm/function-ref ["ToCode" #elm/parameter-ref "x"]
          expr (ctu/compile compile-ctx elm)]

      (testing "eval"
        (are [x res] (= res (core/-eval expr {} nil {"x" x}))
          nil
          nil
          #fhir/Coding{:system #fhir/uri "system-140820"
                       :version #fhir/string "version-140924"
                       :code #fhir/code "code-140828"}
          (code/code "system-140820" "version-140924" "code-140828")))

      (testing "expression is dynamic"
        (is (false? (core/-static expr))))

      (testing-function-ref-attach-cache "ToCode")

      (testing-function-ref-resolve-refs "ToCode")

      (testing-function-ref-optimize "ToCode")

      (testing "form"
        (has-form expr '(call "ToCode" x)))))

  (testing "ToDecimal"
    (let [compile-ctx {:library {:parameters {:def [{:name "x"}]}}}
          elm #elm/function-ref ["ToDecimal" #elm/parameter-ref "x"]
          expr (ctu/compile compile-ctx elm)]

      (testing "eval"
        (are [x res] (= res (core/-eval expr {} nil {"x" x}))
          nil nil
          #fhir/decimal{:id "foo"} nil
          #fhir/decimal 123M 123M
          #fhir/decimal 5E-11M 5E-11M))

      (testing "eval of a user-defined function with the same name"
        (is (= 5 (core/-eval expr {} nil {"x" #fhir/integer 5}))))

      (testing "expression is dynamic"
        (is (false? (core/-static expr))))

      (testing-function-ref-attach-cache "ToDecimal")

      (testing-function-ref-resolve-refs "ToDecimal")

      (testing-function-ref-optimize "ToDecimal")

      (testing "form"
        (has-form expr '(call "ToDecimal" x)))))

  (testing "ToInterval"
    (let [compile-ctx {:library {:parameters {:def [{:name "x"}]}}}
          elm #elm/function-ref ["ToInterval" #elm/parameter-ref "x"]
          expr (ctu/compile compile-ctx elm)
          eval-ctx {:now ctu/now}]

      (testing "eval"
        (are [x res] (= res (core/-eval expr eval-ctx nil {"x" x}))
          #fhir/Period
           {:start #fhir/dateTime #system/date-time "2021-02-23T15:12:45+01:00"
            :end #fhir/dateTime #system/date-time "2021-02-23T16:00:00+01:00"}
          (interval/interval
           (system/date-time 2021 2 23 14 12 45)
           (system/date-time 2021 2 23 15 0 0))
          #fhir/Period
           {:start nil
            :end #fhir/dateTime #system/date-time "2021-02-23T16:00:00+01:00"}
          (interval/interval
           nil
           (system/date-time 2021 2 23 15 0 0))
          #fhir/Period
           {:start #fhir/dateTime #system/date-time "2021-02-23T15:12:45+01:00"
            :end nil}
          (interval/interval
           (system/date-time 2021 2 23 14 12 45)
           date-time/max-date-time)
          #fhir/Period
           {:start nil
            :end nil}
          (interval/interval
           nil
           date-time/max-date-time)
          nil
          nil))

      (testing "expression is dynamic"
        (is (false? (core/-static expr))))

      (testing-function-ref-attach-cache "ToInterval")

      (testing-function-ref-resolve-refs "ToInterval")

      (testing "form"
        (has-form expr '(call "ToInterval" x)))))

  (testing "ToConcept"
    (let [compile-ctx {:library {:parameters {:def [{:name "x"}]}}}
          elm #elm/function-ref ["ToConcept" #elm/parameter-ref "x"]
          expr (ctu/compile compile-ctx elm)
          eval-ctx {:now ctu/now}]

      (testing "eval"
        (are [x res] (= res (core/-eval expr eval-ctx nil {"x" x}))
          nil
          nil
          #fhir/CodeableConcept
           {:coding
            [#fhir/Coding{:system #fhir/uri "system-172740"
                          :version #fhir/string "version-172819"
                          :code #fhir/code "code-172745"}]}
          (concept
           [(code/code "system-172740" "version-172819" "code-172745")])))

      (testing "expression is dynamic"
        (is (false? (core/-static expr))))

      (testing-function-ref-attach-cache "ToConcept")

      (testing-function-ref-resolve-refs "ToConcept")

      (testing "form"
        (has-form expr '(call "ToConcept" x))))))

;; The value of a FHIR decimal can have an exponent of up to +/-2147483647.
;; Calculating with such values would expand the exponent into digits.
(def ^:private extreme-decimals
  (mapv bigdec ["1E+30000000" "-1E+30000000" "1E-30000000" "-1E-30000000"
                "1E+2147483648" "1E-2147483647"
                "0E+2147483648" "0E-2147483647"]))

(defn- eval-param
  "Evaluates `elm` with the parameter `x` set to `value`.

  Returns ::timeout if that takes more than a second."
  [elm value]
  (let [context {:library {:parameters {:def [{:name "x"}]}}}
        expr (ctu/compile context elm)]
    (deref (future (core/-eval expr {} nil {"x" value}))
           1000 ::timeout)))

(deftest extreme-decimal-test
  (let [x #elm/function-ref ["ToDecimal" #elm/parameter-ref "x"]
        eval #(eval-param %1 (type/decimal %2))]

    (testing "extremely large decimals are null"
      (are [elm] (nil? (eval elm (bigdec "1E+30000000")))
        x
        (elm/add [x #elm/decimal "1"])
        (elm/add [#elm/decimal "1" x])
        (elm/ceiling x)
        (elm/round [x])
        (elm/to-string x)))

    (testing "decimals extremely close to zero are zero"
      (are [elm res] (= res (eval elm (bigdec "1E-30000000")))
        x 0M
        (elm/add [x #elm/decimal "1"]) 1M
        (elm/add [#elm/decimal "1" x]) 1M
        (elm/ceiling x) 0
        (elm/round [x]) 0M
        (elm/to-string x) "0"))

    (testing "all operations return quickly"
      (doseq [value extreme-decimals
              [name elm] {"abs" (elm/abs x)
                          "add" (elm/add [x #elm/decimal "1"])
                          "add to" (elm/add [#elm/decimal "1" x])
                          "ceiling" (elm/ceiling x)
                          "divide" (elm/divide [x #elm/decimal "3"])
                          "divide by" (elm/divide [#elm/decimal "3" x])
                          "exp" (elm/exp x)
                          "floor" (elm/floor x)
                          "ln" (elm/ln x)
                          "log" (elm/log [x #elm/decimal "10"])
                          "modulo" (elm/modulo [x #elm/decimal "3"])
                          "multiply" (elm/multiply [x #elm/decimal "3"])
                          "negate" (elm/negate x)
                          "power" (elm/power [x #elm/decimal "2"])
                          "predecessor" (elm/predecessor x)
                          "round" (elm/round [x])
                          "subtract" (elm/subtract [x #elm/decimal "1"])
                          "subtract from" (elm/subtract [#elm/decimal "1" x])
                          "successor" (elm/successor x)
                          "truncate" (elm/truncate x)
                          "truncated-divide" (elm/truncated-divide
                                              [x #elm/decimal "3"])
                          "to-string" (elm/to-string x)}]
        (testing (str name " " value)
          (is (not= ::timeout (eval elm value))))))))

(deftest extreme-quantity-test
  (let [x #elm/function-ref ["ToQuantity" #elm/parameter-ref "x"]
        eval #(eval-param %1 (type/quantity {:value (type/decimal %2)
                                             :code #fhir/code "g"}))]

    (testing "quantities with extremely large values are null"
      (are [elm] (nil? (eval elm (bigdec "1E+30000000")))
        x
        (elm/add [x #elm/quantity [1 "mg"]])
        (elm/to-string x)))

    (testing "quantities with values extremely close to zero are zero"
      (are [elm res] (p/equal res (eval elm (bigdec "1E-2147483647")))
        x (quantity 0M "g")
        (elm/add [x #elm/quantity [1 "g"]]) (quantity 1M "g"))

      (is (= "0 'g'" (eval (elm/to-string x) (bigdec "1E-2147483647")))))

    (testing "all operations return quickly"
      (doseq [value extreme-decimals
              [name elm] {"abs" (elm/abs x)
                          "add" (elm/add [x #elm/quantity [1 "mg"]])
                          "add to" (elm/add [#elm/quantity [1 "mg"] x])
                          "divide" (elm/divide [x #elm/quantity [3 "mg"]])
                          "greater" (elm/greater [x #elm/quantity [1 "mg"]])
                          "multiply" (elm/multiply [x #elm/decimal "3"])
                          "negate" (elm/negate x)
                          "predecessor" (elm/predecessor x)
                          "subtract" (elm/subtract [x #elm/quantity [1 "mg"]])
                          "successor" (elm/successor x)
                          "sum" (elm/sum (elm/list [x #elm/quantity [1 "mg"]]))
                          "to-string" (elm/to-string x)}]
        (testing (str name " " value)
          (is (not= ::timeout (eval elm value))))))))

;; 9.5 OperandRef
;;
;; The OperandRef expression allows the value of an operand to be referenced as
;; part of an expression within the body of a function definition.
(deftest compile-operand-ref-test
  (testing "form and static"
    (let [expr (ctu/compile {} #elm/operand-ref"x")]
      (has-form expr 'x)
      (is (false? (core/-static expr))))))

(deftest compile-call-form-test
  (testing "unknown native function"
    (given (ba/try-anomaly (ctu/compile-form {} '(call "Foo" 1)))
      ::anom/category := ::anom/incorrect
      ::anom/message := "Unknown native function `Foo`."
      :name := "Foo")))

(deftest compile-function-call-form-test
  (testing "invalid function"
    (given (ba/try-anomaly (ctu/compile-form {} '((foo [x] x) 1)))
      ::anom/category := ::anom/incorrect
      ::anom/message := "Invalid function in form `((foo [x] x) 1)`.")))
