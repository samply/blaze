(ns blaze.db.impl.cursor-test
  (:require
   [blaze.coll.core :as coll]
   [blaze.db.impl.cursor :as cursor]
   [blaze.db.impl.cursor-spec]
   [blaze.db.impl.cursor-test-util :as ctu :refer [index-handle vector-coll]]
   [blaze.db.impl.index.index-handle :as ih]
   [blaze.db.impl.index.index-handle-spec]
   [blaze.test-util :as tu :refer [satisfies-prop]]
   [clojure.set :as set]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [are deftest is testing]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop])
  (:import
   [blaze.db.impl.index.cursor IndexHandleCursor]))

(set! *warn-on-reflection* true)
(st/instrument)

(test/use-fixtures :each tu/fixture)

;; ---- Model ----

(def ^:private id-gen
  (gen/fmap #(apply str %) (gen/vector (gen/elements "abcd") 1 3)))

(def ^:private model-gen
  "Generates a model of an ordered collection: a sorted map of id to a set of
  hash prefixes."
  (gen/fmap
   #(into (sorted-map) %)
   (gen/map id-gen (gen/set (gen/choose 1 4) {:min-elements 1 :max-elements 3})
            {:max-elements 8})))

(defn- model->index-handles [model]
  (mapv (fn [[id hps]] (apply index-handle id (sort hps))) model))

(defn- index-handles->model [index-handles]
  (into (sorted-map) (map (fn [ih] [(ih/id ih) (set (ih/hash-prefixes ih))]))
        index-handles))

(defn- model-union [models]
  (apply merge-with set/union (sorted-map) models))

(defn- model-intersection [models]
  (if (seq models)
    (into
     (sorted-map)
     (keep
      (fn [[id hps]]
        (when (every? #(contains? % id) models)
          (let [hps (apply set/intersection hps (map #(get % id) (rest models)))]
            (when (seq hps) [id hps])))))
     (first models))
    (sorted-map)))

(def ^:private tree-gen
  "Generates trees of [:leaf model], [:union children] and
  [:intersection children]."
  (gen/recursive-gen
   (fn [inner]
     (gen/tuple (gen/elements [:union :intersection])
                (gen/vector inner 0 5)))
   (gen/fmap #(vector :leaf %) model-gen)))

(defn- tree-model [[type x]]
  (case type
    :leaf x
    :union (model-union (map tree-model x))
    :intersection (model-intersection (map tree-model x))))

(defn- tree-coll [[type x]]
  (case type
    :leaf (vector-coll (model->index-handles x))
    :union (cursor/union (mapv tree-coll x))
    :intersection (cursor/intersection (mapv tree-coll x))))

(defn- open ^IndexHandleCursor [coll]
  ((cursor/-cursor-factory coll)))

;; ---- Tests ----

(deftest coll-test
  (testing "reduces all index handles"
    (let [ihs [(index-handle "a" 1) (index-handle "b" 2)]]
      (is (= ihs (into [] (vector-coll ihs))))))

  (testing "is sequential and not iterable"
    (let [coll (vector-coll [])]
      (is (sequential? coll))
      (is (not (instance? Iterable coll)))))

  (testing "each reduce opens and closes its cursor"
    (let [opens (atom 0)
          closes (atom 0)
          coll (vector-coll [(index-handle "a" 1)] opens closes)]
      (is (= 1 (count (into [] coll))))
      (is (= 1 (count (into [] coll))))
      (is (= 2 @opens @closes))))

  (testing "a reduced result closes the cursor"
    (let [closes (atom 0)
          coll (vector-coll [(index-handle "a" 1) (index-handle "b" 1)]
                            (atom 0) closes)]
      (is (= (index-handle "a" 1) (coll/first coll)))
      (is (= 1 @closes))))

  (testing "a throwing reducing function closes the cursor"
    (let [closes (atom 0)
          coll (vector-coll [(index-handle "a" 1)] (atom 0) closes)]
      (is (thrown? Exception (reduce (fn [_ _] (throw (Exception.))) nil coll)))
      (is (= 1 @closes)))))

(deftest empty-coll-test
  (is (coll/empty? (cursor/empty-coll)))
  (is (sequential? (cursor/empty-coll)))

  (testing "the empty cursor ignores next and advance"
    (with-open [cursor (open (cursor/empty-coll))]
      (.next cursor)
      (.advance cursor "a")
      (is (nil? (.current cursor))))))

(deftest union-test
  (testing "of no collections is empty"
    (is (coll/empty? (cursor/union []))))

  (testing "of one collection is that collection"
    (let [coll (vector-coll [])]
      (is (identical? coll (cursor/union [coll])))))

  (testing "merges index handles of the same id"
    (is (= [(index-handle "a" 1 2) (index-handle "b" 1) (index-handle "c" 3)]
           (into [] (cursor/union
                     [(vector-coll [(index-handle "a" 1) (index-handle "c" 3)])
                      (vector-coll [(index-handle "a" 2) (index-handle "b" 1)])
                      (vector-coll [(index-handle "a" 1)])])))))

  (testing "creating it opens nothing"
    (let [opens (atom 0)]
      (cursor/union [(vector-coll [] opens (atom 0))
                     (vector-coll [] opens (atom 0))])
      (is (zero? @opens))))

  (testing "a reduced result closes all children, also exhausted ones"
    (let [closes (atom 0)
          coll (cursor/union
                [(vector-coll [] (atom 0) closes)
                 (vector-coll [(index-handle "a" 1) (index-handle "b" 1)]
                              (atom 0) closes)
                 (vector-coll [(index-handle "c" 1)] (atom 0) closes)])]
      (is (= (index-handle "a" 1) (coll/first coll)))
      (is (= 3 @closes))))

  (testing "a child failing to open closes the children opened before"
    (let [closes (atom 0)
          coll (cursor/union
                [(vector-coll [(index-handle "a" 1)] (atom 0) closes)
                 (ctu/failing-coll)
                 (vector-coll [(index-handle "c" 1)] (atom 0) closes)])]
      (is (thrown-with-msg? Exception #"open failed" (into [] coll)))
      (is (= 1 @closes))))

  (testing "a child failing to close closes all other children"
    (let [closes (atom 0)
          failing (cursor/coll
                   #(reify IndexHandleCursor
                      (current [_])
                      (next [_])
                      (advance [_ _])
                      (close [_] (throw (Exception. "close failed")))))
          coll (cursor/union
                [(vector-coll [(index-handle "a" 1)] (atom 0) closes)
                 failing
                 failing
                 (vector-coll [(index-handle "c" 1)] (atom 0) closes)])]
      (is (thrown-with-msg? Exception #"close failed" (into [] coll)))
      (is (= 2 @closes))))

  (testing "advance moves only the children before the target"
    (with-open [cursor (open (cursor/union
                              [(vector-coll [(index-handle "a" 1) (index-handle "d" 1)])
                               (vector-coll [(index-handle "b" 2) (index-handle "c" 2)])]))]
      (.advance cursor "c")
      (is (= (index-handle "c" 2) (.current cursor)))
      (.advance cursor "a")
      (is (= (index-handle "c" 2) (.current cursor)))
      (.next cursor)
      (is (= (index-handle "d" 1) (.current cursor)))
      (.next cursor)
      (is (nil? (.current cursor)))
      (.next cursor)
      (.advance cursor "z")
      (is (nil? (.current cursor)))))

  (testing "equals the model"
    (satisfies-prop 200
      (prop/for-all [models (gen/vector model-gen 0 20)]
        (= (model-union models)
           (index-handles->model
            (into [] (cursor/union (mapv (comp vector-coll model->index-handles)
                                         models))))))))

  (testing "returns ids strictly increasing"
    (satisfies-prop 100
      (prop/for-all [models (gen/vector model-gen 0 20)]
        (let [ids (mapv ih/id (into [] (cursor/union (mapv (comp vector-coll model->index-handles)
                                                           models))))]
          (= ids (vec (distinct (sort ids)))))))))

(deftest intersection-test
  (testing "of no collections is empty"
    (is (coll/empty? (cursor/intersection []))))

  (testing "of one collection is that collection"
    (let [coll (vector-coll [])]
      (is (identical? coll (cursor/intersection [coll])))))

  (are [colls res] (= res (into [] (cursor/intersection colls)))
    [(vector-coll [(index-handle "a" 1 2) (index-handle "b" 1)])
     (vector-coll [(index-handle "a" 2 3) (index-handle "c" 1)])]
    [(index-handle "a" 2)]

    [(vector-coll [(index-handle "a" 1) (index-handle "b" 1)])
     (vector-coll [(index-handle "a" 2) (index-handle "b" 1)])]
    [(index-handle "b" 1)]

    [(vector-coll [(index-handle "a" 1) (index-handle "b" 1)])
     (vector-coll [])]
    [])

  (testing "a reduced result closes all children"
    (let [closes (atom 0)
          coll (cursor/intersection
                [(vector-coll [(index-handle "a" 1) (index-handle "b" 1)]
                              (atom 0) closes)
                 (vector-coll [(index-handle "a" 1)] (atom 0) closes)])]
      (is (= (index-handle "a" 1) (coll/first coll)))
      (is (= 2 @closes))))

  (testing "a child failing to open closes the children opened before"
    (let [closes (atom 0)
          coll (cursor/intersection
                [(vector-coll [(index-handle "a" 1)] (atom 0) closes)
                 (ctu/failing-coll)])]
      (is (thrown-with-msg? Exception #"open failed" (into [] coll)))
      (is (= 1 @closes))))

  (testing "advance"
    (with-open [cursor (open (cursor/intersection
                              [(vector-coll [(index-handle "a" 1) (index-handle "c" 1)
                                             (index-handle "d" 1)])
                               (vector-coll [(index-handle "a" 1) (index-handle "b" 1)
                                             (index-handle "c" 1) (index-handle "d" 1)])]))]
      (is (= (index-handle "a" 1) (.current cursor)))
      (.advance cursor "b")
      (is (= (index-handle "c" 1) (.current cursor)))
      (.advance cursor "c")
      (is (= (index-handle "c" 1) (.current cursor)))
      (.next cursor)
      (is (= (index-handle "d" 1) (.current cursor)))
      (.next cursor)
      (is (nil? (.current cursor)))
      (.next cursor)
      (.advance cursor "z")
      (is (nil? (.current cursor)))))

  (testing "equals the model"
    (satisfies-prop 200
      (prop/for-all [models (gen/vector model-gen 0 20)]
        (= (model-intersection models)
           (index-handles->model
            (into [] (cursor/intersection
                      (mapv (comp vector-coll model->index-handles) models)))))))))

(deftest tree-test
  (testing "nested unions and intersections equal the model"
    (satisfies-prop 200
      (prop/for-all [tree tree-gen]
        (= (tree-model tree) (index-handles->model (into [] (tree-coll tree)))))))

  (testing "random advances reach the positions stepping reaches"
    (satisfies-prop 200
      (prop/for-all [tree tree-gen
                     ops (gen/vector (gen/one-of [(gen/return [:next])
                                                  (gen/tuple (gen/return :advance) id-gen)])
                                     0 20)]
        (let [expected (vec (keys (tree-model tree)))]
          (with-open [cursor (open (tree-coll tree))]
            (loop [[[op id] & ops] ops
                   pos (first expected)]
              (if (= pos (some-> (.current cursor) ih/id))
                (if op
                  (let [pos (case op
                              :next (when pos (first (filter #(pos? (compare % pos)) expected)))
                              :advance (when pos
                                         (if (neg? (compare pos id))
                                           (first (filter #(<= 0 (compare % id)) expected))
                                           pos)))]
                    (case op
                      :next (.next cursor)
                      :advance (.advance cursor id))
                    (recur ops pos))
                  true)
                false))))))))

(deftest open-failure-suppressed-test
  (testing "an exception of closing a child after another failed to open is suppressed"
    (let [failing-close (cursor/coll
                         #(reify IndexHandleCursor
                            (current [_])
                            (next [_])
                            (advance [_ _])
                            (close [_] (throw (Exception. "close failed")))))
          e (try
              (into [] (cursor/union [failing-close (ctu/failing-coll)]))
              (catch Exception e e))]
      (is (= "open failed" (ex-message e)))
      (is (= ["close failed"] (mapv ex-message (.getSuppressed ^Exception e)))))))

(defn- throwing-cursor-coll
  "Returns a cursor collection at an index handle of `id` whose `advance`
  throws and that counts its closes in the atom `closes`."
  [id closes]
  (cursor/coll
   #(reify IndexHandleCursor
      (current [_] (index-handle id 1))
      (next [_])
      (advance [_ _] (throw (Exception. "advance failed")))
      (close [_] (swap! closes inc)))))

(deftest composite-open-failure-test
  (testing "an intersection failing in its first leapfrog closes its children"
    (let [closes (atom 0)
          coll (cursor/intersection
                [(vector-coll [(index-handle "a" 1)] (atom 0) closes)
                 (throwing-cursor-coll "b" closes)])]
      (is (thrown-with-msg? Exception #"advance failed" (into [] coll)))
      (is (= 2 @closes))))

  (testing "a nested intersection failing in its first leapfrog closes all cursors"
    (let [closes (atom 0)
          coll (cursor/union
                [(vector-coll [(index-handle "a" 1)] (atom 0) closes)
                 (cursor/intersection
                  [(vector-coll [(index-handle "a" 1)] (atom 0) closes)
                   (throwing-cursor-coll "b" closes)])])]
      (is (thrown-with-msg? Exception #"advance failed" (into [] coll)))
      (is (= 3 @closes)))))

(deftest close-checked-exception-test
  (testing "a child throwing a checked exception on close doesn't keep the others from being closed"
    (let [closes (atom 0)
          failing (cursor/coll
                   #(reify IndexHandleCursor
                      (current [_])
                      (next [_])
                      (advance [_ _])
                      (close [_] (throw (Exception. "close failed")))))]
      (is (thrown-with-msg? Exception #"close failed"
                            (into [] (cursor/intersection
                                      [failing (vector-coll [] (atom 0) closes)]))))
      (is (= 1 @closes)))))

(deftest advance-null-test
  (testing "union and intersection cursors reject a nil id"
    (doseq [ctor [cursor/union cursor/intersection]]
      (with-open [cursor (open (ctor [(vector-coll []) (vector-coll [])]))]
        (is (thrown? NullPointerException (.advance cursor nil)))))))
