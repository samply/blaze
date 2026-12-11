(ns blaze.db.impl.index.plan-test
  (:require
   [blaze.anomaly :as ba]
   [blaze.db.impl.index.plan :as plan]
   [blaze.db.impl.search-param :as search-param]
   [blaze.test-util :as tu]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [deftest is testing]]))

(st/instrument)

(test/use-fixtures :each tu/fixture)

(defn- sizes
  "Returns a function returning the estimated scan size of the search params
  in `sizes`, a map of search param to size."
  [sizes]
  (fn [search-param _ _ _ _]
    (sizes search-param)))

(defn- clause [search-param]
  [[search-param nil [] []]])

(deftest sort-by-estimated-scan-size-test
  (testing "the estimated scan size is computed from all arguments"
    (st/with-instrument-disabled
      (with-redefs [search-param/estimated-scan-size
                    (fn [search-param db tid modifier compiled-values]
                      (assert (= ::search-param search-param))
                      (assert (= ::db db))
                      (assert (= ::tid tid))
                      (assert (= ::modifier modifier))
                      (assert (= ::compiled-values compiled-values))
                      1)]
        (is (= [[[::search-param ::modifier [] ::compiled-values]]]
               (plan/sort-by-estimated-scan-size
                ::db ::tid [[[::search-param ::modifier [] ::compiled-values]]]))))))

  (testing "clauses are sorted by ascending estimated scan size"
    (st/with-instrument-disabled
      (with-redefs [search-param/estimated-scan-size
                    (sizes {::sp-a 100 ::sp-b 1 ::sp-c 1000})]
        (is (= (mapv clause [::sp-b ::sp-a ::sp-c])
               (plan/sort-by-estimated-scan-size
                ::db ::tid (mapv clause [::sp-a ::sp-b ::sp-c])))))))

  (testing "a clause 10x larger than the smallest is kept"
    (st/with-instrument-disabled
      (with-redefs [search-param/estimated-scan-size
                    (sizes {::sp-small 1 ::sp-large 1000000})]
        (is (= (mapv clause [::sp-small ::sp-large])
               (plan/sort-by-estimated-scan-size
                ::db ::tid (mapv clause [::sp-large ::sp-small])))))))

  (testing "the estimated scan size of a disjunction is the sum of its clauses"
    (st/with-instrument-disabled
      (with-redefs [search-param/estimated-scan-size
                    (sizes {::sp-a 6 ::sp-b 6 ::sp-c 10})]
        (is (= [[[::sp-c nil [] []]]
                [[::sp-a nil [] []] [::sp-b nil [] []]]]
               (plan/sort-by-estimated-scan-size
                ::db ::tid [[[::sp-a nil [] []] [::sp-b nil [] []]]
                            [[::sp-c nil [] []]]]))))))

  (testing "a clause with zero estimated scan size comes first"
    (st/with-instrument-disabled
      (with-redefs [search-param/estimated-scan-size
                    (sizes {::sp-a 1 ::sp-b 0})]
        (is (= (mapv clause [::sp-b ::sp-a])
               (plan/sort-by-estimated-scan-size
                ::db ::tid (mapv clause [::sp-a ::sp-b])))))))

  (testing "clauses with the same estimated scan size keep their order"
    (st/with-instrument-disabled
      (with-redefs [search-param/estimated-scan-size
                    (sizes {::sp-a 1 ::sp-b 1 ::sp-c 1})]
        (doseq [order [[::sp-a ::sp-b ::sp-c] [::sp-c ::sp-b ::sp-a]]]
          (is (= (mapv clause order)
                 (plan/sort-by-estimated-scan-size
                  ::db ::tid (mapv clause order))))))))

  (testing "clauses without estimated scan size come last and keep their order"
    (st/with-instrument-disabled
      (with-redefs [search-param/estimated-scan-size
                    (sizes {::sp-a 100 ::sp-b (ba/unsupported) ::sp-c 1
                            ::sp-d (ba/unsupported)})]
        (is (= (mapv clause [::sp-c ::sp-a ::sp-b ::sp-d])
               (plan/sort-by-estimated-scan-size
                ::db ::tid (mapv clause [::sp-b ::sp-a ::sp-d ::sp-c])))))))

  (testing "a disjunction with a clause without estimated scan size has none"
    (st/with-instrument-disabled
      (with-redefs [search-param/estimated-scan-size
                    (sizes {::sp-a 1 ::sp-b (ba/unsupported) ::sp-c 100})]
        (is (= [[[::sp-c nil [] []]]
                [[::sp-a nil [] []] [::sp-b nil [] []]]]
               (plan/sort-by-estimated-scan-size
                ::db ::tid [[[::sp-a nil [] []] [::sp-b nil [] []]]
                            [[::sp-c nil [] []]]])))))))
