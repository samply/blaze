(ns blaze.util-test
  (:refer-clojure :exclude [str])
  (:require
   [blaze.test-util :as tu :refer [given-thrown satisfies-prop]]
   [blaze.util :as u :refer [cond-else condp-identical str]]
   [blaze.util-spec]
   [clojure.spec.test.alpha :as st]
   [clojure.string :as str]
   [clojure.test :as test :refer [deftest is testing]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]
   [clojure.walk :as walk]))

(set! *warn-on-reflection* true)
(st/instrument)

(test/use-fixtures :each tu/fixture)

(deftest duration-s-test
  (testing "is a decimal with nanosecond precision"
    (let [duration (u/duration-s (System/nanoTime))]
      (is (decimal? duration))
      (is (= 9 (.scale ^BigDecimal duration)))))

  (testing "is in seconds"
    (is (<= 1.5M (u/duration-s (- (System/nanoTime) 1500000000)) 60M))))

(deftest to-seq-test
  (testing "nil"
    (is (nil? (u/to-seq nil))))

  (testing "non-sequential value"
    (is (= [1] (u/to-seq 1))))

  (testing "sequential value"
    (is (= [1] (u/to-seq [1])))))

(deftest strip-leading-slash-test
  (satisfies-prop 10000
    (prop/for-all [s gen/string]
      (not (str/starts-with? (u/strip-leading-slashes s) "/")))))

(deftest available-processors-test
  (is (pos-int? (u/available-processors))))

(deftest str-test
  (is (= "" (str) (str nil) (apply str [nil])))
  (is (= "a" (str "a") (apply str ["a"])))
  (is (= "1" (str 1) (apply str [1])))
  (is (= "ab" (str "a" "b") (apply str "a" ["b"])))
  (is (= "12" (str 1 2) (apply str 1 [2])))
  (is (= "abc" (str "a" "b" "c") (apply str "a" "b" ["c"])))
  (is (= "123" (str 1 2 3) (apply str 1 2 [3])))
  (is (= "abcd" (str "a" "b" "c" "d") (apply str "a" "b" "c" ["d"])))
  (is (= "1234" (str 1 2 3 4) (apply str 1 2 3 [4])))
  (is (= "abcde" (str "a" "b" "c" "d" "e") (apply str "a" "b" "c" "d" ["e"])))
  (is (= "12345" (str 1 2 3 4 5) (apply str 1 2 3 4 [5])))
  (is (= "abcdef" (str "a" "b" "c" "d" "e" "f") (apply str "a" "b" "c" "d" "e" ["f"])))
  (is (= "123456" (str 1 2 3 4 5 6) (apply str 1 2 3 4 5 [6])))
  (is (= "abcdefg" (str "a" "b" "c" "d" "e" "f" "g") (apply str "a" "b" "c" "d" "e" "f" ["g"])))
  (is (= "1234567" (str 1 2 3 4 5 6 7) (apply str 1 2 3 4 5 6 [7])))

  (testing "str vs. clojure.core/str"
    (satisfies-prop 1000
      (prop/for-all [x1 gen/any]
        (= (str x1) (clojure.core/str x1))))

    (satisfies-prop 1000
      (prop/for-all [x1 gen/any x2 gen/any]
        (= (str x1 x2) (clojure.core/str x1 x2))))

    (satisfies-prop 1000
      (prop/for-all [x1 gen/any x2 gen/any x3 gen/any]
        (= (str x1 x2 x3) (clojure.core/str x1 x2 x3))))

    (satisfies-prop 1000
      (prop/for-all [x1 gen/any x2 gen/any x3 gen/any x4 gen/any]
        (= (str x1 x2 x3 x4) (clojure.core/str x1 x2 x3 x4))))

    (satisfies-prop 1000
      (prop/for-all [x1 gen/any x2 gen/any x3 gen/any x4 gen/any x5 gen/any]
        (= (str x1 x2 x3 x4 x5) (clojure.core/str x1 x2 x3 x4 x5))))

    (satisfies-prop 1000
      (prop/for-all [x1 gen/any x2 gen/any x3 gen/any x4 gen/any x5 gen/any
                     x6 gen/any]
        (= (str x1 x2 x3 x4 x5 x6) (clojure.core/str x1 x2 x3 x4 x5 x6))))

    (satisfies-prop 1000
      (prop/for-all [x1 gen/any x2 gen/any x3 gen/any x4 gen/any x5 gen/any
                     x6 gen/any x7 gen/any]
        (= (str x1 x2 x3 x4 x5 x6 x7) (clojure.core/str x1 x2 x3 x4 x5 x6 x7))))

    (satisfies-prop 100
      (prop/for-all [xs (gen/vector gen/any)]
        (= (apply str xs) (apply clojure.core/str xs))))))

(defn- symbol-uses
  "Returns all occurrences of `sym` in `form` as either `:call` or `:value`."
  [sym form]
  (let [value-uses (fn value-uses [x]
                     (cond
                       (= sym x) [:value]
                       (and (seq? x) (= sym (first x))) (into [:call] (mapcat value-uses) (rest x))
                       (coll? x) (into [] (mapcat value-uses) x)
                       :else []))]
    (value-uses form)))

(deftest condp-identical-test
  (testing "first clause matches"
    (is (= 1 (condp-identical :a :a 1 :b 2 3))))

  (testing "second clause matches"
    (is (= 2 (condp-identical :b :a 1 :b 2 3))))

  (testing "default"
    (is (= 3 (condp-identical :c :a 1 :b 2 3))))

  (testing "no match without default"
    (is (thrown-with-msg? IllegalArgumentException #"No matching clause: :c"
                          (condp-identical :c :a 1 :b 2))))

  (testing "tests identity not equality"
    (is (= 2 (condp-identical (String. "a") "a" 1 2))))

  (testing "evaluates the expression only once"
    (let [count (volatile! 0)]
      (is (= 3 (condp-identical (do (vswap! count inc) :c) :a 1 :b 2 3)))
      (is (= 1 @count))))

  (testing "results are in tail position"
    (is (= 3 (loop [i 0] (condp-identical (< i 3) true (recur (inc i)) i)))))

  (testing "rejects the :>> clause form of condp"
    (testing "in the first clause"
      (given-thrown (macroexpand-1 `(condp-identical ~'x :a :>> ~'f 2))
        [:cause-data :message] := "condp-identical doesn't support the :>> clause form of condp."))

    (testing "in the second clause"
      (given-thrown (macroexpand-1 `(condp-identical ~'x :a 1 :b :>> ~'f 2))
        [:cause-data :message] := "condp-identical doesn't support the :>> clause form of condp.")))

  (testing "calls identical? directly so that it can be inlined"
    (is (= [:call :call]
           (symbol-uses `identical? (macroexpand-1 `(condp-identical ~'x :a 1 :b 2 3)))))))

(deftest cond-else-test
  (testing "first test matches"
    (is (= 1 (cond-else true 1 true 2 3))))

  (testing "second test matches"
    (is (= 2 (cond-else false 1 true 2 3))))

  (testing "default"
    (is (= 3 (cond-else false 1 nil 2 3))))

  (testing "default only"
    (is (= 1 (cond-else 1))))

  (testing "results are in tail position"
    (is (= 3 (loop [i 0] (cond-else (< i 3) (recur (inc i)) i)))))

  (testing "expands into nested ifs without nil branch"
    (is (= `(if ~'a ~'x (if ~'b ~'y ~'z))
           (walk/macroexpand-all `(cond-else ~'a ~'x ~'b ~'y ~'z))))

    (testing "default only"
      (is (= 'z (macroexpand-1 `(cond-else ~'z))))))

  (testing "requires a default"
    (testing "without forms"
      (given-thrown (macroexpand-1 `(cond-else))
        [:cause-data :message] := "cond-else requires an odd number of forms: test/result pairs followed by a default."))

    (testing "with a test/result pair"
      (given-thrown (macroexpand-1 `(cond-else ~'a ~'x))
        [:cause-data :message] := "cond-else requires an odd number of forms: test/result pairs followed by a default."))))
