(ns blaze.elm.compiler.parameters-test
  "7. Parameters

  Section numbers are according to
  https://cql.hl7.org/04-logicalspecification.html."
  (:require
   [blaze.elm.code-spec]
   [blaze.elm.compiler :as c]
   [blaze.elm.compiler.parameters]
   [blaze.elm.compiler.test-util :as ctu]
   [blaze.elm.literal]
   [blaze.elm.literal-spec]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [deftest is testing]]
   [cognitect.anomalies :as anom]
   [juxt.iota :refer [given]]))

(st/instrument)
(ctu/instrument-compile)

(defn- fixture [f]
  (st/instrument)
  (ctu/instrument-compile)
  (f)
  (st/unstrument))

(test/use-fixtures :each fixture)

;; 7.2. ParameterRef
;;
;; The ParameterRef expression allows the value of a parameter to be referenced
;; as part of an expression.
(deftest compile-parameter-ref-test
  (testing "found"
    (let [context
          {:library
           {:parameters
            {:def
             [{:name "parameter-def-101820"}]}}
           :eval-context "Patient"}]
      (is (= '(param-ref "parameter-def-101820")
             (c/parse context #elm/parameter-ref "parameter-def-101820")))))

  (testing "definition not found"
    (let [context {:library {} :eval-context "Patient"}]
      (given (c/parse context #elm/parameter-ref "parameter-def-103701")
        ::anom/category := ::anom/incorrect
        ::anom/message := "Parameter definition `parameter-def-103701` not found.")))

  (testing "unresolved parameter references don't compile"
    (given (c/compile {} '(param-ref "parameter-def-111045"))
      ::anom/category := ::anom/incorrect
      ::anom/message := "Unknown operator `param-ref` in form `(param-ref \"parameter-def-111045\")`.")))
