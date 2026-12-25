(ns blaze.elm.decimal-test
  (:require
   [blaze.elm.decimal :as decimal]
   [blaze.elm.decimal-spec]
   [blaze.elm.protocols :as p]
   [blaze.test-util :as tu]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [are deftest is testing]]))

(st/instrument)

(test/use-fixtures :each tu/fixture)

(deftest constrain-magnitude-test
  (testing "other values than decimals are returned unchanged"
    (are [x] (= x (decimal/constrain-magnitude x))
      nil
      1
      "1"))

  (testing "ordinary values are returned unchanged"
    (doseq [value ["0" "0.00" "1" "-1.10" "5E-11" "1E+21" "9.9E+307" "1E-309"]]
      (testing value
        (is (= (bigdec value) (decimal/constrain-magnitude (bigdec value)))))))

  (testing "values extremely close to zero become zero"
    (doseq [value ["1E-310" "-1E-30000000" "1E-2147483647" "-1E-2147483647"
                   "0E-2147483647" "0E+2147483648"]]
      (testing value
        (is (= 0M (decimal/constrain-magnitude (bigdec value)))))))

  (testing "extremely large values become nil"
    (doseq [value ["1E+308" "-1E+30000000" "1E+2147483647" "-1E+2147483648"]]
      (testing value
        (is (nil? (decimal/constrain-magnitude (bigdec value))))))))

;; 16.2. Add, 16.14. Multiply, 16.20. Subtract
(deftest out-of-bounds-operand-test
  (are [op] (nil? (op 1M 1E+21M))
    p/add
    p/multiply
    p/subtract))

;; 22.24. ToDecimal
(deftest to-decimal-test
  (testing "rounds to 8 decimal places"
    (are [x res] (= res (p/to-decimal x))
      1.123456785M 1.12345679M
      5E-9M 1E-8M
      -5E-9M -1E-8M
      4E-9M 0E-8M
      9.9E-10M 0E-8M
      0E-9M 0E-8M))

  (testing "returns quickly for extreme exponents"
    (doseq [[value res] [["1E-30000000" 0E-8M]
                         ["-1E-2147483647" 0E-8M]
                         ["0E-2147483647" 0E-8M]
                         ["1E+30000000" nil]
                         ["-1E+2147483648" nil]]
            x [value (bigdec value)]]
      (testing (pr-str x)
        (is (= res (deref (future (p/to-decimal x)) 1000 ::timeout)))))))
