(ns blaze.db.impl.index.compartment.search-param-value-resource-test
  (:require
   [blaze.coll.core :as coll]
   [blaze.db.impl.codec :as codec]
   [blaze.db.impl.cursor :as cursor]
   [blaze.db.impl.db :as db]
   [blaze.db.impl.index.compartment.search-param-value-resource :as c-sp-vr]
   [blaze.db.impl.index.compartment.search-param-value-resource-spec]
   [blaze.db.impl.index.index-handle :as ih]
   [blaze.db.kv :as kv]
   [blaze.db.kv-test-util :as kv-tu]
   [blaze.db.kv.mem]
   [blaze.db.kv.mem-spec]
   [blaze.module.test-util :refer [with-system]]
   [blaze.test-util :as tu :refer [satisfies-prop]]
   [clojure.set :as set]
   [clojure.spec.alpha :as s]
   [clojure.spec.test.alpha :as st]
   [clojure.string :as str]
   [clojure.test :as test :refer [deftest is testing]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]))

(st/instrument)

(test/use-fixtures :each tu/fixture)

(def ^:private config
  {::kv/mem {:column-families {:compartment-search-param-value-index nil
                               :resource-as-of-index nil}}})

(defn- db [kv-store snapshot]
  (db/->Db {:kv-store kv-store} kv-store nil snapshot 1 0))

(defn- critical-prefix-of?
  "Returns true if `id` is a critical id and a proper prefix of `start-id`."
  [start-id id]
  (and (<= 45 (count id) 63) (< (count id) (count start-id))
       (str/starts-with? start-id id)))

(def ^:private long-id
  "An id of 50 characters. Its size byte is the character 2."
  (str (apply str (repeat 49 \b)) "1"))

(def ^:private id-gen
  "Generates ids from a small set, including ids continuing `long-id` with the
  character of its size byte, and random ids."
  (gen/one-of [(gen/elements ["0" "1" "a" long-id (str long-id "2")
                              (str long-id "2a")])
               (s/gen :blaze.resource/id)]))

(def ^:private value-gen
  "Generates values from a small set of hashes."
  (gen/fmap #(codec/v-hash (str %)) (gen/choose 0 15)))

(def ^:private entries-gen
  (gen/vector (gen/tuple value-gen id-gen (s/gen :blaze.resource/hash))))

(defn- put-entries! [kv-store compartment c-hash tid entries]
  (when (seq entries)
    (kv/put! kv-store (mapv (fn [[value id hash]]
                              (c-sp-vr/index-entry compartment c-hash tid value
                                                   id hash))
                            entries))))

(defn- sorted-distinct [values]
  (vec (sort (distinct values))))

(defn- scanned-values
  "Returns the sorted distinct `values` whose scans with `scan` return index
  handles."
  [scan values]
  (filterv (comp not coll/empty? scan) (sorted-distinct values)))

(deftest present-values-test
  (let [compartment [(codec/c-hash "Patient") "0"]
        c-hash (codec/c-hash "code")
        tid (codec/tid "Observation")]
    (testing "returns the sorted distinct values whose scans return index handles"
      (satisfies-prop 100
        (prop/for-all [entries entries-gen
                       other-entries entries-gen
                       values (gen/fmap sorted-distinct (gen/vector-distinct value-gen {:min-elements 1 :max-elements 20}))
                       start-id id-gen]
          (with-system [{kv-store ::kv/mem} config]
            (put-entries! kv-store compartment c-hash tid entries)
            ;; entries of compartments whose ids sort around the scanned one
            (put-entries! kv-store [(codec/c-hash "Patient") "00"] c-hash tid
                          other-entries)
            (put-entries! kv-store [(codec/c-hash "Patient") "1"] c-hash tid
                          other-entries)
            (with-open [snapshot (kv/new-snapshot kv-store)]
              (let [db (db kv-store snapshot)
                    scanned (scanned-values
                             #(c-sp-vr/index-handles db compartment c-hash tid %
                                                     start-id)
                             values)
                    present (c-sp-vr/present-values snapshot compartment c-hash
                                                    tid values start-id)]
                (and (= (scanned-values
                         #(c-sp-vr/index-handles db compartment c-hash tid %)
                         values)
                        (c-sp-vr/present-values snapshot compartment c-hash tid
                                                values))
                     ;; the leaves skip the keys of critical ids that are
                     ;; proper prefixes of the start id
                     (set/subset? (set scanned) (set present))
                     (or (some (partial critical-prefix-of? start-id)
                               (map second entries))
                         (= scanned present)))))))))

    (testing "uses one iterator"
      (with-system [{kv-store ::kv/mem} config]
        (let [hash #blaze/hash"C9ADE22457D5AD750735B6B166E3CE8D6878D09B64C2C2868DCB6DE4C9EFBD4F"
              values (sorted-distinct (map #(codec/v-hash (str "code-" %)) (range 10000)))]
          (put-entries! kv-store compartment c-hash tid [[(values 4711) "0" hash]
                                                         [(values 815) "1" hash]])
          (with-open [snapshot (kv/new-snapshot kv-store)]
            (let [counts (atom {})]
              (is (= (sort [(values 4711) (values 815)])
                     (c-sp-vr/present-values
                      (kv-tu/counting-snapshot snapshot counts) compartment
                      c-hash tid values)))
              (is (= 1 (get-in @counts [:compartment-search-param-value-index
                                        :iterators])))
              (is (<= (get-in @counts [:compartment-search-param-value-index
                                       :seeks])
                      5)))))))))

(deftest index-handles-test
  (with-system [{kv-store ::kv/mem} config]
    (let [compartment [(codec/c-hash "Patient") "0"]
          c-hash (codec/c-hash "code")
          tid (codec/tid "Observation")
          value (codec/v-hash "a")
          hash #blaze/hash"C9ADE22457D5AD750735B6B166E3CE8D6878D09B64C2C2868DCB6DE4C9EFBD4F"]
      (put-entries! kv-store compartment c-hash tid [[value "0" hash] [value "1" hash]])
      (put-entries! kv-store [(codec/c-hash "Patient") "1"] c-hash tid [[value "2" hash]])
      (with-open [snapshot (kv/new-snapshot kv-store)]
        (let [db (db kv-store snapshot)]
          (testing "returns a cursor collection of the index handles of the value"
            (let [coll (c-sp-vr/index-handles db compartment c-hash tid value)]
              (is (cursor/cursor-coll? coll))
              (is (= ["0" "1"] (mapv ih/id (into [] coll))))))

          (testing "starts at the start id"
            (is (= ["1"] (mapv ih/id (into [] (c-sp-vr/index-handles
                                               db compartment c-hash tid value
                                               "1")))))))))))
