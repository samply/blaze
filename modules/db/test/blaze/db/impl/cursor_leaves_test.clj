(ns blaze.db.impl.cursor-leaves-test
  "Tests of the list item and type list leaves of `blaze.db.impl.cursor`."
  (:require
   [blaze.db.impl.codec :as codec]
   [blaze.db.impl.cursor :as cursor]
   [blaze.db.impl.cursor-spec]
   [blaze.db.impl.cursor-test-util :as ctu]
   [blaze.db.impl.db :as db]
   [blaze.db.impl.index.index-handle :as ih]
   [blaze.db.impl.index.resource-handle-test-util :as rh-tu]
   [blaze.db.impl.index.resource-search-param-value :as r-sp-v]
   [blaze.db.impl.index.resource-search-param-value-spec]
   [blaze.db.impl.index.rts-as-of :as rts]
   [blaze.db.kv :as kv]
   [blaze.db.kv-test-util :as kv-tu]
   [blaze.db.kv.mem]
   [blaze.db.kv.mem-spec]
   [blaze.db.test-util :as dtu]
   [blaze.module.test-util :refer [with-system]]
   [blaze.test-util :as tu]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [deftest is testing]]))

(set! *warn-on-reflection* true)
(st/instrument)

(test/use-fixtures :each tu/fixture)

(def ^:private config
  {::kv/mem
   {:column-families
    {:resource-value-index nil
     :resource-as-of-index nil
     :type-as-of-index nil
     :system-as-of-index nil}}})

(def ^:private list-tid (codec/tid "List"))
(def ^:private patient-tid (codec/tid "Patient"))
(def ^:private item-c-hash (codec/c-hash "item"))

(def ^:private ids
  "More ids than a leaf steps over before it seeks."
  (mapv #(format "%02d" %) (range 20)))

(defn- db [kv-store snapshot]
  (db/->Db {:kv-store kv-store} kv-store nil snapshot 1 0))

(defn- ids-of [coll]
  (mapv ih/id (into [] coll)))

(deftest list-item-coll-test
  (with-system [{kv-store ::kv/mem} config]
    (kv/put! kv-store
             (into
              (mapv #(r-sp-v/index-entry list-tid "l" (ctu/hash-of 1) item-c-hash
                                         (codec/tid-id patient-tid %))
                    ids)
              (mapcat #(rts/index-entries patient-tid % 1 (ctu/hash-of 1) 1 :create))
              ids))
    (with-open [snapshot (kv/new-snapshot kv-store)]
      (let [db (db kv-store snapshot)
            prefix (r-sp-v/key-prefix list-tid "l" 1 item-c-hash
                                      (codec/tid-byte-string patient-tid))
            coll (cursor/list-item-coll db patient-tid prefix)]
        (testing "returns the items up to the end of the index"
          (is (= ids (ids-of coll)))
          (is (= (subvec ids 10) (ids-of (cursor/list-item-coll db patient-tid prefix "10")))))

        (testing "advancing far seeks"
          (is (= ["00" "19" nil] (ctu/actual-positions coll [[:advance "19"] [:next]]))))

        (testing "advancing past the end steps to the end"
          (is (= ["00" "15" nil] (ctu/actual-positions coll [[:advance "15"] [:advance "zz"]]))))

        (is (zero? (dtu/num-borrowed-iterators db)))))))

(deftest type-list-coll-test
  (with-system [{kv-store ::kv/mem} config]
    (kv/put! kv-store
             (into [] (mapcat #(rts/index-entries patient-tid % 1 (ctu/hash-of 1) 1 :create))
                   ids))
    (with-open [snapshot (kv/new-snapshot kv-store)]
      (let [db (db kv-store snapshot)
            coll (cursor/type-list-coll db patient-tid identity)]
        (testing "returns the resources up to the end of the index"
          (is (= ids (ids-of coll)))
          (is (= (subvec ids 10) (ids-of (cursor/type-list-coll db patient-tid identity "10")))))

        (testing "advancing far seeks"
          (is (= ["00" "19" nil] (ctu/actual-positions coll [[:advance "19"] [:next]]))))

        (testing "advancing past the end steps to the end"
          (is (= ["00" "15" nil] (ctu/actual-positions coll [[:advance "15"] [:advance "zz"]]))))

        (is (zero? (dtu/num-borrowed-iterators db)))))))

(deftest type-list-coll-failing-xform-test
  (testing "a transducer failing to instantiate borrows no iterator"
    (with-system [{kv-store ::kv/mem} config]
      (with-open [snapshot (kv/new-snapshot kv-store)]
        (let [db (db kv-store snapshot)
              xform (fn [_] (throw (Exception. "xform failed")))]
          (is (thrown-with-msg? Exception #"xform failed"
                                (into [] (cursor/type-list-coll db patient-tid xform))))
          (is (zero? (dtu/num-borrowed-iterators db))))))))

(deftest list-item-coll-failing-iterator-test
  (testing "failing to borrow the iterator of the ResourceAsOf index closes the other one"
    (with-system [{kv-store ::kv/mem} config]
      (with-open [snapshot (kv/new-snapshot kv-store)]
        (let [db (db kv-store snapshot)
              failing-db (assoc db :snapshot (kv-tu/failing-iterator-snapshot
                                              snapshot :resource-as-of-index))
              prefix (r-sp-v/key-prefix list-tid "l" 1 item-c-hash
                                        (codec/tid-byte-string patient-tid))]
          (is (thrown-with-msg? Exception #"new iterator failed"
                                (into [] (cursor/list-item-coll failing-db patient-tid prefix))))
          (is (zero? (dtu/num-borrowed-iterators db))))))))

(defn- counting-completions
  "Returns a transducer that passes all inputs and counts its completions in
  the atom `completions`."
  [completions]
  (fn [rf]
    (fn
      ([result]
       (swap! completions inc)
       (rf result))
      ([result input]
       (rf result input)))))

(deftest type-list-coll-failing-seek-test
  (testing "a failing seek completes the transducer and borrows no iterator"
    (with-system [{kv-store ::kv/mem} config]
      (with-open [snapshot (kv/new-snapshot kv-store)]
        (let [db (db kv-store snapshot)
              failing-db (assoc db :snapshot (kv-tu/failing-seek-snapshot
                                              snapshot :resource-as-of-index))
              completions (atom 0)]
          (is (thrown-with-msg? Exception #"seek failed"
                                (into [] (cursor/type-list-coll
                                          failing-db patient-tid
                                          (counting-completions completions)))))
          (is (= 1 @completions))
          (is (zero? (dtu/num-borrowed-iterators db))))))))

(deftest ids-coll-test
  (let [resource-handles (into {} (map (fn [id] [id (rh-tu/resource-handle "Patient" id 1 (ctu/hash-of 1))]))
                               ["a" "c" "d"])
        coll (cursor/ids-coll resource-handles ["d" "b" "a" "c"])]
    (testing "returns the ids with resource handles in id order"
      (is (= ["a" "c" "d"] (ids-of coll)))
      (is (= ["c" "d"] (ids-of (cursor/ids-coll resource-handles ["d" "b" "a" "c"] "b")))))

    (testing "advancing skips the ids before the target"
      (is (= ["a" "c" "c" "d" nil]
             (ctu/actual-positions coll [[:advance "b"] [:advance "a"] [:advance "d"] [:next]]))))))

(deftest type-list-coll-failing-seek-and-completion-test
  (testing "a failing completion of the transducer after a failing seek is suppressed"
    (with-system [{kv-store ::kv/mem} config]
      (with-open [snapshot (kv/new-snapshot kv-store)]
        (let [db (db kv-store snapshot)
              failing-db (assoc db :snapshot (kv-tu/failing-seek-snapshot
                                              snapshot :resource-as-of-index))
              xform (fn [rf]
                      (fn
                        ([_] (throw (Exception. "completion failed")))
                        ([result input] (rf result input))))
              e (try
                  (into [] (cursor/type-list-coll failing-db patient-tid xform))
                  (catch Exception e e))]
          (is (= "seek failed" (ex-message e)))
          (is (= ["completion failed"] (mapv ex-message (.getSuppressed ^Exception e))))
          (is (zero? (dtu/num-borrowed-iterators db))))))))
