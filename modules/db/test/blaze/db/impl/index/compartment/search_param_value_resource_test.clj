(ns blaze.db.impl.index.compartment.search-param-value-resource-test
  (:require
   [blaze.coll.core :as coll]
   [blaze.db.impl.codec :as codec]
   [blaze.db.impl.index.compartment.search-param-value-resource :as c-sp-vr]
   [blaze.db.impl.index.compartment.search-param-value-resource-spec]
   [blaze.db.kv :as kv]
   [blaze.db.kv-test-util :as kv-tu]
   [blaze.db.kv.mem]
   [blaze.db.kv.mem-spec]
   [blaze.module.test-util :refer [with-system]]
   [blaze.test-util :as tu :refer [satisfies-prop]]
   [clojure.spec.alpha :as s]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [deftest is testing]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]))

(st/instrument)

(test/use-fixtures :each tu/fixture)

(def ^:private config
  {::kv/mem {:column-families {:compartment-search-param-value-index nil}}})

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

(defn- scanned-values
  "Returns the sorted distinct `values` whose scans with `scan` return index
  handles."
  [scan values]
  (filterv (comp not coll/empty? scan) (sort (distinct values))))

(deftest present-values-test
  (let [compartment [(codec/c-hash "Patient") "0"]
        c-hash (codec/c-hash "code")
        tid (codec/tid "Observation")]
    (testing "returns the sorted distinct values whose scans return index handles"
      (satisfies-prop 100
        (prop/for-all [entries entries-gen
                       other-entries entries-gen
                       values (gen/vector-distinct value-gen {:min-elements 1 :max-elements 20})
                       start-id id-gen
                       start-hash (s/gen :blaze.resource/hash)]
          (with-system [{kv-store ::kv/mem} config]
            (put-entries! kv-store compartment c-hash tid entries)
            ;; entries of compartments whose ids sort around the scanned one
            (put-entries! kv-store [(codec/c-hash "Patient") "00"] c-hash tid
                          other-entries)
            (put-entries! kv-store [(codec/c-hash "Patient") "1"] c-hash tid
                          other-entries)
            (with-open [snapshot (kv/new-snapshot kv-store)]
              (and (= (scanned-values
                       #(c-sp-vr/index-handles snapshot compartment c-hash tid %)
                       values)
                      (c-sp-vr/present-values snapshot compartment c-hash tid
                                              values))
                   (= (scanned-values
                       #(c-sp-vr/index-handles snapshot compartment c-hash tid %
                                               start-id start-hash)
                       values)
                      (c-sp-vr/present-values snapshot compartment c-hash tid
                                              values start-id))))))))

    (testing "uses one iterator"
      (with-system [{kv-store ::kv/mem} config]
        (let [hash #blaze/hash"C9ADE22457D5AD750735B6B166E3CE8D6878D09B64C2C2868DCB6DE4C9EFBD4F"
              values (mapv #(codec/v-hash (str "code-" %)) (range 10000))]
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
