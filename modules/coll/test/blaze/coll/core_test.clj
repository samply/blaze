(ns blaze.coll.core-test
  (:require
   [blaze.coll.core :as coll :refer [with-open-coll]]
   [blaze.coll.core-spec]
   [blaze.test-util :as tu :refer [satisfies-prop]]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [are deftest is testing]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop])
  (:import
   [java.lang AutoCloseable]
   [java.util Collection]))

(set! *warn-on-reflection* true)
(st/instrument)

(test/use-fixtures :each tu/fixture)

(deftest first-test
  (testing "nil"
    (is (nil? (coll/first nil))))

  (testing "empty vector"
    (is (nil? (coll/first []))))

  (testing "vector with one element"
    (is (= 1 (coll/first [1]))))

  (testing "vector with two elements"
    (is (= 1 (coll/first [1 2])))))

(deftest some-test
  (testing "nil"
    (is (nil? (coll/some any? nil))))

  (testing "empty vector"
    (is (nil? (coll/some any? []))))

  (testing "vector with one element"
    (testing "matching pred"
      (is (true? (coll/some int? [1]))))

    (testing "none matching pred"
      (is (nil? (coll/some string? [1])))))

  (testing "vector with two elements"
    (testing "matching pred on first"
      (is (true? (coll/some int? [1 "1"]))))

    (testing "matching pred on second"
      (is (true? (coll/some string? [1 "1"]))))

    (testing "none matching pred"
      (is (nil? (coll/some string? [1 2]))))))

(deftest empty-test
  (testing "nil"
    (is (true? (coll/empty? nil))))

  (testing "empty vector"
    (is (true? (coll/empty? []))))

  (testing "vector with one element"
    (is (false? (coll/empty? [1])))
    (is (false? (coll/empty? [nil])))))

(defn- counting-completions
  "Returns a transducer that counts its completions in the volatile
  `completions`."
  [completions]
  (fn [rf]
    (fn
      ([result]
       (vswap! completions inc)
       (rf result))
      ([result input]
       (rf result input)))))

(deftest eduction-test
  (testing "eductions are sequential"
    (is (sequential? (coll/eduction identity [1]))))

  (testing "eductions can be reduced"
    (is (= [2 3] (reduce conj [] (coll/eduction (map inc) [1 2])))))

  (testing "eductions aren't counted, because counting them isn't constant-time"
    (is (not (counted? (coll/eduction identity [1 2])))))

  (testing "eductions can be counted by reducing them"
    (is (= 2 (coll/count-reducible (coll/eduction identity [1 2])))))

  (testing "eductions with transducers can be reduced"
    (is (= [1 3] (into [] (coll/eduction (filter odd?) [1 2 3 4]))))
    (is (= [0 0 1] (into [] (coll/eduction (mapcat range) [1 2]))))
    (is (= [1] (into [] (coll/eduction (take-while odd?) [1 2])))))

  (testing "reducing an eduction completes the transducer once"
    (let [completions (volatile! 0)]
      (is (= [1] (into [] (coll/eduction (comp (counting-completions completions)
                                               (take 1))
                                         [1 2]))))
      (is (= 1 @completions))))

  (testing "eductions aren't iterable"
    (is (not (instance? Iterable (coll/eduction identity [1]))))))

(defn- chunks
  "Returns the chunks of `xs` with size `n` converted into vectors."
  [n xs]
  (into [] (comp (coll/partition-all n) (map vec)) xs))

(defn- chunk-of [xs]
  (first (into [] (coll/partition-all (count xs)) xs)))

(deftest partition-all-test
  (testing "init delegates to the reducing function"
    (is (= [] (((coll/partition-all 2) conj)))))

  (testing "empty input emits no chunk"
    (is (= [] (chunks 2 []))))

  (testing "full chunks"
    (is (= [[1 2] [3 4]] (chunks 2 [1 2 3 4]))))

  (testing "the last partial chunk is emitted on completion"
    (is (= [[1 2] [3]] (chunks 2 [1 2 3]))))

  (testing "emitted chunks are not changed by further input"
    (let [chunks (into [] (coll/partition-all 2) [1 2 3 4 5])]
      (is (= [[1 2] [3 4] [5]] (mapv vec chunks)))))

  (testing "reduced in the downstream reducing function stops the input"
    (is (= [[0 1]] (into [] (comp (coll/partition-all 2) (take 1) (map vec)) (range)))))

  (testing "reduced on the last partial chunk"
    (is (= [[1 2] [3]] (into [] (comp (coll/partition-all 2) (take 2) (map vec)) [1 2 3]))))

  (testing "property: like clojure.core/partition-all"
    (satisfies-prop 100
      (prop/for-all [n gen/s-pos-int
                     xs (gen/vector gen/small-integer)]
        (= (into [] (partition-all n) xs) (chunks n xs))))))

(deftest chunk-test
  (testing "chunks are sequential"
    (is (sequential? (chunk-of [1]))))

  (testing "chunks can be reduced"
    (is (= [1 2] (reduce conj [] (chunk-of [1 2])))))

  (testing "reducing chunks stops on reduced"
    (is (= 1 (reduce #(reduced %2) nil (chunk-of [1 2])))))

  (testing "chunks are counted"
    (is (= 2 (count (chunk-of [1 2]))))
    (is (= 2 (coll/count (chunk-of [1 2])))))

  (testing "chunks can't be mutated"
    (is (not (instance? Collection (chunk-of [1])))))

  (testing "chunks aren't iterable"
    (is (not (instance? Iterable (chunk-of [1]))))))

(defn- counting-filter
  "Returns a filter transducer that counts its instantiations and completions."
  [pred instantiations completions]
  (fn [rf]
    (swap! instantiations inc)
    (fn
      ([result]
       (swap! completions inc)
       (rf result))
      ([result input]
       (if (pred input) (rf result input) result)))))

(deftest disjunction-filter-test
  (testing "one filter"
    (is (= [0 2] (into [] (coll/disjunction-filter [(filter even?)]) (range 4)))))

  (testing "two filters"
    (is (= [0 1 4] (into [] (coll/disjunction-filter [(filter #(< % 2))
                                                      (filter #(< 3 %))])
                         (range 5)))))

  (testing "passes the input and not the output of the filters"
    (is (= [0 2] (into [] (coll/disjunction-filter [(comp (filter even?) (map str))])
                       (range 4)))))

  (testing "a filter returning a reduced value doesn't pass the input"
    (is (= [0 2] (into [] (coll/disjunction-filter [(halt-when odd?)]) (range 4)))))

  (testing "later filters don't see inputs passed by earlier filters"
    (let [seen (atom [])]
      (is (= [0 1 2 3] (into [] (coll/disjunction-filter
                                 [(filter even?)
                                  (filter #(do (swap! seen conj %) true))])
                             (range 4))))
      (is (= [1 3] @seen))))

  (testing "instantiates and completes the filters per reduction"
    (let [instantiations (atom 0)
          completions (atom 0)
          xform (coll/disjunction-filter
                 [(counting-filter even? instantiations completions)
                  (counting-filter odd? instantiations completions)])]
      (is (zero? @instantiations))

      (is (= [0 1] (into [] xform (range 2))))
      (is (= 2 @instantiations))
      (is (= 2 @completions))

      (is (= [0 1 2] (into [] xform (range 3))))
      (is (= 4 @instantiations))
      (is (= 4 @completions)))))

(deftest count-test
  (are [coll n] (and (= n (coll/count coll))
                     (= n (apply coll/count [coll])))
    [] 0
    [::x] 1
    [::x ::y] 2))

(deftest count-reducible-test
  (are [coll n] (= n (coll/count-reducible coll))
    [] 0
    [::x] 1
    [::x ::y] 2
    (coll/eduction (filter odd?) (range 10)) 5))

(deftest nth-test
  (are [coll n x] (and (= x (coll/nth coll n))
                       (= x (apply coll/nth coll [n])))
    [::x] 0 ::x
    [::x ::y] 0 ::x
    [::x ::y] 1 ::y)

  (testing "throws IndexOutOfBoundsException"
    (is (thrown? IndexOutOfBoundsException (coll/nth [] 0))))

  (testing "not-found"
    (are [coll n x] (and (= x (coll/nth coll n ::not-found))
                         (= x (apply coll/nth coll n [::not-found])))
      [] 0 ::not-found
      [::x] 0 ::x
      [::x] 1 ::not-found
      [::x ::y] 0 ::x
      [::x ::y] 1 ::y
      [::x ::y] 2 ::not-found)))

(deftest with-open-coll-test
  (let [state (volatile! false)
        coll (with-open-coll [_ (reify AutoCloseable (close [_] (vreset! state true)))]
               (coll/eduction (map inc) (range 10)))]
    (is (not (counted? coll)))
    (is (= 10 (coll/count-reducible coll)))
    (is (= (range 1 11) (vec coll)))
    (is (true? @state))))
