(ns blaze.elm.compiler.macros-test
  (:require
   [blaze.elm.compiler.core :as core]
   [blaze.elm.compiler.macros :refer [fold reify-expr]]
   [blaze.elm.compiler.test-util :as ctu]
   [blaze.test-util :refer [given-thrown]]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [are deftest is testing]]))

(set! *warn-on-reflection* true)
(st/instrument)
(ctu/instrument-compile)

(defn- fixture [f]
  (st/instrument)
  (ctu/instrument-compile)
  (f)
  (st/unstrument))

(test/use-fixtures :each fixture)

(deftest reify-expr-test
  (testing "the -form method is mandatory"
    (given-thrown (macroexpand-1 `(reify-expr core/Expression))
      [:cause-data :message] := "The `-form` method is missing in `reify-expr`.")))

(deftest fold-test
  (testing "returns the value of the evaluation"
    (is (= 1 (fold 1 ::expr))))

  (testing "returns the expression if the evaluation throws"
    (is (= ::expr (fold (throw (Exception. "msg-191216")) ::expr))))

  (testing "evaluates the expression only if the evaluation throws"
    (let [evaluated (volatile! false)]
      (fold 1 (vreset! evaluated true))
      (is (false? @evaluated)))))

(defn- eval-throws? [expr]
  (try
    (core/-eval expr {} nil nil)
    false
    (catch Exception _
      true)))

(deftest failing-fold-test
  (testing "operators with static operands whose evaluation fails stay expressions"
    (are [form]
         (let [expr (ctu/compile-form {:eval-context "Patient"} form)]
           (is (false? (core/-static expr)))
           (is (= form (core/-form expr)))
           (is (= expr (core/-optimize expr nil)))
           (is (eval-throws? expr)))
      '(singleton-from [1 1])
      '(add "a" 1)
      '(replace-matches "a" "(" "b")
      '(same-or-before "a" "b")
      '(same-or-before "a" "b" "Year")
      '(difference-between "a" "b" "Year")
      '(round "a")
      '(interval elm/integer true 2 1 true))))
