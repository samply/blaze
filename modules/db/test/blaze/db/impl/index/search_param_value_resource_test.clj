(ns blaze.db.impl.index.search-param-value-resource-test
  (:require
   [blaze.byte-buffer :as bb]
   [blaze.byte-string :as bs]
   [blaze.coll.core :as coll]
   [blaze.db.impl.codec :as codec]
   [blaze.db.impl.cursor :as cursor]
   [blaze.db.impl.db :as db]
   [blaze.db.impl.index.index-handle :as ih]
   [blaze.db.impl.index.index-handle-spec]
   [blaze.db.impl.index.search-param-value-resource :as sp-vr]
   [blaze.db.impl.index.search-param-value-resource-spec]
   [blaze.db.impl.index.single-version-id :as svi]
   [blaze.db.impl.index.single-version-id-spec]
   [blaze.db.impl.search-param.util :as u]
   [blaze.db.impl.search-param.util-spec]
   [blaze.db.kv :as kv]
   [blaze.db.kv-test-util :as kv-tu]
   [blaze.db.kv.mem]
   [blaze.db.kv.mem-spec]
   [blaze.fhir.hash :as hash]
   [blaze.module.test-util :refer [with-system]]
   [blaze.test-util :as tu :refer [satisfies-prop]]
   [clojure.set :as set]
   [clojure.spec.alpha :as s]
   [clojure.spec.test.alpha :as st]
   [clojure.string :as str]
   [clojure.test :as test :refer [deftest is testing]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop])
  (:import
   [blaze.db.impl.index SearchParamValueResource]))

(set! *warn-on-reflection* true)
(st/instrument)

(test/use-fixtures :each tu/fixture)

(defn- create-prefix [c-hash tid value]
  (-> (bb/allocate (+ codec/c-hash-size codec/tid-size (bs/size value)))
      (bb/put-int! c-hash)
      (bb/put-int! tid)
      (bb/put-byte-string! value)
      bb/flip!
      bs/from-byte-buffer!))

(deftest decode-key-test
  (satisfies-prop 100
    (prop/for-all [c-hash (s/gen :blaze.db/c-hash)
                   tid (s/gen :blaze.db/tid)
                   value (s/gen :blaze.db/byte-string)
                   id (s/gen :blaze.resource/id)
                   hash (s/gen :blaze.resource/hash)]
      (let [buf (bb/wrap (sp-vr/encode-key c-hash tid value id hash))
            [prefix single-version-id] (sp-vr/decode-key buf)]
        (and (= (create-prefix c-hash tid value) prefix)
             (= id (svi/id single-version-id))
             (= (hash/prefix hash) (svi/hash-prefix single-version-id)))))))

(deftest decode-value-single-version-id-test
  (satisfies-prop 100
    (prop/for-all [c-hash (s/gen :blaze.db/c-hash)
                   tid (s/gen :blaze.db/tid)
                   value (s/gen :blaze.db/byte-string)
                   id (s/gen :blaze.resource/id)
                   hash (s/gen :blaze.resource/hash)]
      (let [buf (bb/wrap (sp-vr/encode-key c-hash tid value id hash))
            [act-value single-version-id] (sp-vr/decode-value-single-version-id buf)]
        (and (= value act-value)
             (= id (svi/id single-version-id))
             (= (hash/prefix hash) (svi/hash-prefix single-version-id)))))))

(deftest decode-single-version-id-test
  (satisfies-prop 100
    (prop/for-all [c-hash (s/gen :blaze.db/c-hash)
                   tid (s/gen :blaze.db/tid)
                   value (s/gen :blaze.db/byte-string)
                   id (s/gen :blaze.resource/id)
                   hash (s/gen :blaze.resource/hash)]
      (let [buf (bb/wrap (sp-vr/encode-key c-hash tid value id hash))
            single-version-id (sp-vr/decode-single-version-id buf)]
        (and (= id (svi/id single-version-id))
             (= (hash/prefix hash) (svi/hash-prefix single-version-id)))))))

(deftest id-size-test
  (satisfies-prop 1000
    (prop/for-all [c-hash (s/gen :blaze.db/c-hash)
                   tid (s/gen :blaze.db/tid)
                   value (s/gen :blaze.db/byte-string)
                   id (s/gen :blaze.resource/id)
                   hash (s/gen :blaze.resource/hash)]
      (let [buf (bb/wrap (sp-vr/encode-key c-hash tid value id hash))]
        (= (codec/id-size id) (SearchParamValueResource/idSize buf))))))

(defn- reusing-buffer
  "Returns a transducer which puts each key into the same byte buffer, like the
  key reader of an iterator does."
  [keys]
  (let [buf (bb/allocate (transduce (map alength) max 0 keys))]
    (map
     (fn [key]
       (bb/clear! buf)
       (bb/put-byte-array! buf key)
       (bb/flip! buf)))))

(def ^:private id-gen
  "Generates ids from a small set in order to produce consecutive equal ids
  and ids with common prefixes and suffixes."
  (gen/one-of [(gen/elements ["0" "1" "00" "10" "01" "a"])
               (s/gen :blaze.resource/id)]))

(deftest by-id-grouper-test
  (testing "emits the same index handles as decoding and grouping single version ids"
    (satisfies-prop 1000
      (prop/for-all [c-hash (s/gen :blaze.db/c-hash)
                     tid (s/gen :blaze.db/tid)
                     entries (gen/vector (gen/tuple (s/gen :blaze.db/byte-string)
                                                    id-gen
                                                    (s/gen :blaze.resource/hash)))]
        (let [keys (mapv (fn [[value id hash]]
                           (sp-vr/encode-key c-hash tid value id hash))
                         entries)]
          (= (into [] (comp (map bb/wrap)
                            (map sp-vr/decode-single-version-id)
                            u/by-id-grouper)
                   keys)
             (into [] (comp (reusing-buffer keys) sp-vr/by-id-grouper)
                   keys))))))

  (testing "works with reduced values"
    (let [hash #blaze/hash"C9ADE22457D5AD750735B6B166E3CE8D6878D09B64C2C2868DCB6DE4C9EFBD4F"
          key (fn [id] (bb/wrap (sp-vr/encode-key 0 0 bs/empty id hash)))]
      (testing "on single id"
        (is (= "0" (transduce
                    sp-vr/by-id-grouper
                    (completing (fn [_ x] (reduced (ih/id x))))
                    nil
                    [(key "0")]))))

      (testing "on subsequent different id"
        (is (= "0" (transduce
                    sp-vr/by-id-grouper
                    (completing (fn [_ x] (reduced (ih/id x))))
                    nil
                    [(key "0") (key "1")])))))))

(def ^:private config
  {::kv/mem {:column-families {:search-param-value-index nil
                               :resource-as-of-index nil}}})

(defn- db [kv-store snapshot]
  (db/->Db {:kv-store kv-store} kv-store nil snapshot 1 0))

(defn- critical-prefix-of?
  "Returns true if `id` is a critical id and a proper prefix of `start-id`."
  [start-id id]
  (and (<= 45 (count id) 63) (< (count id) (count start-id))
       (str/starts-with? start-id id)))

(defn- patient-ref [id]
  (codec/tid-id (codec/tid "Patient") id))

(deftest estimated-scan-size-test
  (with-system [{kv-store ::kv/mem} config]
    (let [c-hash (codec/c-hash "subject")
          tid (codec/tid "Observation")
          hash #blaze/hash"C9ADE22457D5AD750735B6B166E3CE8D6878D09B64C2C2868DCB6DE4C9EFBD4F"]
      (kv/put! kv-store [(sp-vr/index-entry c-hash tid (patient-ref "x") "0" hash)
                         (sp-vr/index-entry c-hash tid (patient-ref "xa") "1" hash)
                         (sp-vr/index-entry c-hash tid (patient-ref "xa") "2" hash)])

      (testing "doesn't count values the given value is a prefix of"
        (is (= 1 (sp-vr/estimated-scan-size kv-store c-hash tid (patient-ref "x")))))

      (testing "counts all resources with the given value"
        (is (= 2 (sp-vr/estimated-scan-size kv-store c-hash tid (patient-ref "xa"))))))))

(def ^:private long-id
  "An id of 50 characters. Its size byte is the character 2."
  (str (apply str (repeat 49 \b)) "1"))

(def ^:private prescan-id-gen
  "Generates ids from a small set, including ids continuing `long-id` with the
  character of its size byte, and random ids."
  (gen/one-of [(gen/elements ["0" "1" "a" long-id (str long-id "2")
                              (str long-id "2a")])
               (s/gen :blaze.resource/id)]))

(def ^:private prescan-value-gen
  "Generates values from a small set of hashes and literal references."
  (gen/one-of [(gen/fmap #(codec/v-hash (str %)) (gen/choose 0 15))
               (gen/fmap patient-ref (gen/elements ["0" "1" "a" "00"]))]))

(def ^:private prescan-entries-gen
  (gen/vector (gen/tuple prescan-value-gen prescan-id-gen
                         (s/gen :blaze.resource/hash))))

(defn- put-entries! [kv-store c-hash tid entries]
  (when (seq entries)
    (kv/put! kv-store (mapv (fn [[value id hash]]
                              (sp-vr/index-entry c-hash tid value id hash))
                            entries))))

(defn- sorted-distinct [values]
  (vec (sort (distinct values))))

(defn- scanned-values
  "Returns the sorted distinct `values` whose scans with `scan` return index
  handles."
  [scan values]
  (filterv (comp not coll/empty? scan) (sorted-distinct values)))

(defn- seek-bound
  "Returns the maximum number of seeks of a prescan of `values` over the
  `entries`: two per requested value with entries, one per other value with
  entries and one more."
  [entries values]
  (let [entry-values (set (map first entries))
        requested (set values)]
    (+ (* 2 (count (filter entry-values requested)))
       (count (remove requested entry-values))
       1)))

(deftest present-values-test
  (let [c-hash (codec/c-hash "code")
        tid (codec/tid "Observation")]
    (testing "returns the sorted distinct values whose scans return index handles"
      (satisfies-prop 100
        (prop/for-all [entries prescan-entries-gen
                       other-entries prescan-entries-gen
                       values (gen/fmap sorted-distinct (gen/vector-distinct prescan-value-gen {:min-elements 1 :max-elements 20}))
                       start-id prescan-id-gen]
          (with-system [{kv-store ::kv/mem} config]
            (put-entries! kv-store c-hash tid entries)
            ;; entries of the types before and after the scanned one
            (put-entries! kv-store c-hash (dec tid) other-entries)
            (put-entries! kv-store c-hash (inc tid) other-entries)
            (with-open [snapshot (kv/new-snapshot kv-store)]
              (let [db (db kv-store snapshot)
                    scanned (scanned-values
                             #(sp-vr/index-handles-full-value db c-hash tid %
                                                              start-id)
                             values)
                    present (sp-vr/present-values snapshot c-hash tid values
                                                  start-id)]
                (and (= (scanned-values
                         #(sp-vr/index-handles-full-value db c-hash tid %)
                         values)
                        (sp-vr/present-values snapshot c-hash tid values))
                     ;; the leaves skip the keys of critical ids that are
                     ;; proper prefixes of the start id
                     (set/subset? (set scanned) (set present))
                     (or (some (partial critical-prefix-of? start-id)
                               (map second entries))
                         (= scanned present)))))))))

    (testing "uses one iterator and a number of seeks bounded by the values with entries"
      (satisfies-prop 100
        (prop/for-all [entries prescan-entries-gen
                       values (gen/fmap sorted-distinct (gen/vector-distinct prescan-value-gen {:min-elements 1 :max-elements 20}))
                       start-id prescan-id-gen]
          (with-system [{kv-store ::kv/mem} config]
            (put-entries! kv-store c-hash tid entries)
            (with-open [snapshot (kv/new-snapshot kv-store)]
              (let [counts-1 (atom {})
                    counts-2 (atom {})
                    bound (seek-bound entries values)]
                (sp-vr/present-values (kv-tu/counting-snapshot snapshot counts-1)
                                      c-hash tid values)
                (sp-vr/present-values (kv-tu/counting-snapshot snapshot counts-2)
                                      c-hash tid values start-id)
                (and (= 1 (get-in @counts-1 [:search-param-value-index :iterators]))
                     (<= (get-in @counts-1 [:search-param-value-index :seeks]) bound)
                     (= 1 (get-in @counts-2 [:search-param-value-index :iterators]))
                     (<= (get-in @counts-2 [:search-param-value-index :seeks]) bound))))))))

    (testing "skips many values without entries"
      (with-system [{kv-store ::kv/mem} config]
        (let [hash #blaze/hash"C9ADE22457D5AD750735B6B166E3CE8D6878D09B64C2C2868DCB6DE4C9EFBD4F"
              values (sorted-distinct (map #(codec/v-hash (str "code-" %)) (range 10000)))]
          (put-entries! kv-store c-hash tid [[(values 4711) "0" hash]
                                             [(values 815) "1" hash]])
          (with-open [snapshot (kv/new-snapshot kv-store)]
            (let [counts (atom {})]
              (is (= (sorted-distinct [(values 4711) (values 815)])
                     (sp-vr/present-values
                      (kv-tu/counting-snapshot snapshot counts) c-hash tid
                      values)))
              (is (= 1 (get-in @counts [:search-param-value-index :iterators])))
              (is (<= (get-in @counts [:search-param-value-index :seeks]) 5)))

            (testing "with start id"
              (is (= [(values 815)]
                     (sp-vr/present-values snapshot c-hash tid values "1"))))))))))

(deftest index-handles-full-value-test
  (with-system [{kv-store ::kv/mem} config]
    (let [c-hash (codec/c-hash "subject")
          tid (codec/tid "Observation")
          hash-1 #blaze/hash"C9ADE22457D5AD750735B6B166E3CE8D6878D09B64C2C2868DCB6DE4C9EFBD4F"
          hash-2 #blaze/hash"0E5D8A9BE21D9B6CDB2B9E5D4C6C5A0BE2B4CB5F0B0B0C0D0E0F101112131415"]
      (kv/put! kv-store [(sp-vr/index-entry c-hash tid (patient-ref "x") "0" hash-1)
                         (sp-vr/index-entry c-hash tid (patient-ref "x") "0" hash-2)
                         (sp-vr/index-entry c-hash tid (patient-ref "x") "1" hash-1)
                         (sp-vr/index-entry c-hash tid (patient-ref "xa") "2" hash-1)])
      (with-open [snapshot (kv/new-snapshot kv-store)]
        (let [db (db kv-store snapshot)]
          (testing "returns a cursor collection of the index handles of the value"
            (let [coll (sp-vr/index-handles-full-value db c-hash tid (patient-ref "x"))]
              (is (cursor/cursor-coll? coll))
              (is (= [["0" 2] ["1" 1]]
                     (mapv (juxt ih/id (comp count ih/hash-prefixes)) (into [] coll))))))

          (testing "starts at the start id"
            (is (= ["1"]
                   (mapv ih/id (into [] (sp-vr/index-handles-full-value
                                         db c-hash tid (patient-ref "x") "1")))))
            (is (= ["1"]
                   (mapv ih/id (into [] (sp-vr/index-handles-full-value
                                         db c-hash tid (patient-ref "x") "00")))))))))))
