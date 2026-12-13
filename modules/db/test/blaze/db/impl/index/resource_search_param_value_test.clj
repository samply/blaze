(ns blaze.db.impl.index.resource-search-param-value-test
  (:refer-clojure :exclude [hash])
  (:require
   [blaze.db.impl.codec :as codec]
   [blaze.db.impl.index.resource-handle-test-util :refer [resource-handle]]
   [blaze.db.impl.index.resource-search-param-value :as r-sp-v]
   [blaze.db.impl.index.resource-search-param-value-spec]
   [blaze.db.impl.index.single-version-id :as svi]
   [blaze.db.impl.index.single-version-id-spec]
   [blaze.db.kv :as kv]
   [blaze.db.kv-test-util :as kv-tu]
   [blaze.db.kv.mem]
   [blaze.db.kv.mem-spec]
   [blaze.module.test-util :refer [with-system]]
   [blaze.test-util :as tu :refer [given-thrown satisfies-prop]]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [deftest is testing]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]
   [juxt.iota :refer [given]]))

(st/instrument)

(test/use-fixtures :each tu/fixture)

(def ^:private config
  {::kv/mem {:column-families {:resource-value-index nil}}})

(def ^:private hash
  #blaze/hash"C9ADE22457D5AD750735B6B166E3CE8D6878D09B64C2C2868DCB6DE4C9EFBD4F")

(def ^:private c-hash
  (codec/c-hash "subject"))

(def ^:private tid
  (codec/tid "Observation"))

(defn- patient-ref [id]
  (codec/tid-id (codec/tid "Patient") id))

(defn- with-snapshot
  "Calls `f` with a snapshot of a store containing the reference of
  Observation/0 to Patient/xa."
  [f]
  (with-system [{kv-store ::kv/mem} config]
    (kv/put! kv-store [(r-sp-v/index-entry tid "0" hash c-hash (patient-ref "xa"))])
    (with-open [snapshot (kv/new-snapshot kv-store)]
      (f snapshot))))

(def ^:private observation
  (resource-handle "Observation" "0" 1 hash))

(def ^:private observation-svi
  (svi/single-version-id "0" hash))

(deftest value-prefix-filter-test
  (with-snapshot
    (fn [snapshot]
      (testing "matches a prefix of the value"
        (given (into [] (r-sp-v/value-prefix-filter snapshot c-hash [(patient-ref "x")])
                     [observation])
          count := 1))

      (testing "matches the value"
        (given (into [] (r-sp-v/value-prefix-filter snapshot c-hash [(patient-ref "xa")])
                     [observation])
          count := 1))

      (testing "doesn't match a longer value"
        (given (into [] (r-sp-v/value-prefix-filter snapshot c-hash [(patient-ref "xab")])
                     [observation])
          count := 0)))))

(deftest single-version-id-value-prefix-filter-test
  (with-snapshot
    (fn [snapshot]
      (testing "matches a prefix of the value"
        (given (into [] (r-sp-v/single-version-id-value-prefix-filter
                         snapshot tid c-hash [(patient-ref "x")])
                     [observation-svi])
          count := 1))

      (testing "matches the value"
        (given (into [] (r-sp-v/single-version-id-value-prefix-filter
                         snapshot tid c-hash [(patient-ref "xa")])
                     [observation-svi])
          count := 1))

      (testing "doesn't match a longer value"
        (given (into [] (r-sp-v/single-version-id-value-prefix-filter
                         snapshot tid c-hash [(patient-ref "xab")])
                     [observation-svi])
          count := 0)))))

(deftest value-equals-filter-test
  (with-snapshot
    (fn [snapshot]
      (testing "doesn't match a prefix of the value"
        (given (into [] (r-sp-v/value-equals-filter snapshot c-hash [(patient-ref "x")])
                     [observation])
          count := 0))

      (testing "matches the value"
        (given (into [] (r-sp-v/value-equals-filter snapshot c-hash [(patient-ref "xa")])
                     [observation])
          count := 1))

      (testing "matches if one of the values matches"
        (given (into [] (r-sp-v/value-equals-filter
                         snapshot c-hash [(patient-ref "x") (patient-ref "xa")])
                     [observation])
          count := 1))

      (testing "doesn't match a longer value"
        (given (into [] (r-sp-v/value-equals-filter snapshot c-hash [(patient-ref "xab")])
                     [observation])
          count := 0))

      (testing "rejects unsorted values"
        (given-thrown (r-sp-v/value-equals-filter
                       snapshot c-hash [(patient-ref "xa") (patient-ref "x")])
          :clojure.spec.alpha/failure := :instrument))

      (testing "rejects duplicate values"
        (given-thrown (r-sp-v/value-equals-filter
                       snapshot c-hash [(patient-ref "xa") (patient-ref "xa")])
          :clojure.spec.alpha/failure := :instrument))

      (testing "rejects values that aren't a vector"
        (given-thrown (r-sp-v/value-equals-filter
                       snapshot c-hash (list (patient-ref "x") (patient-ref "xa")))
          :clojure.spec.alpha/failure := :instrument)))))

(deftest single-version-id-value-equals-filter-test
  (with-snapshot
    (fn [snapshot]
      (testing "doesn't match a prefix of the value"
        (given (into [] (r-sp-v/single-version-id-value-equals-filter
                         snapshot tid c-hash [(patient-ref "x")])
                     [observation-svi])
          count := 0))

      (testing "matches the value"
        (given (into [] (r-sp-v/single-version-id-value-equals-filter
                         snapshot tid c-hash [(patient-ref "xa")])
                     [observation-svi])
          count := 1))

      (testing "matches if one of the values matches"
        (given (into [] (r-sp-v/single-version-id-value-equals-filter
                         snapshot tid c-hash [(patient-ref "x") (patient-ref "xa")])
                     [observation-svi])
          count := 1))

      (testing "doesn't match a longer value"
        (given (into [] (r-sp-v/single-version-id-value-equals-filter
                         snapshot tid c-hash [(patient-ref "xab")])
                     [observation-svi])
          count := 0))

      (testing "rejects unsorted values"
        (given-thrown (r-sp-v/single-version-id-value-equals-filter
                       snapshot tid c-hash [(patient-ref "xa") (patient-ref "x")])
          :clojure.spec.alpha/failure := :instrument))

      (testing "rejects duplicate values"
        (given-thrown (r-sp-v/single-version-id-value-equals-filter
                       snapshot tid c-hash [(patient-ref "xa") (patient-ref "xa")])
          :clojure.spec.alpha/failure := :instrument))

      (testing "rejects values that aren't a vector"
        (given-thrown (r-sp-v/single-version-id-value-equals-filter
                       snapshot tid c-hash (list (patient-ref "x") (patient-ref "xa")))
          :clojure.spec.alpha/failure := :instrument)))))

(def ^:private hash-1
  #blaze/hash"5D6A9A5C9DDE01A1B3A8E5A9F3B1D0E6C2C0E4B7A1E2F3D4C5B6A7980A1B2C3D")

(def ^:private hashes
  [hash hash-1])

(def ^:private other-c-hash
  (codec/c-hash "performer"))

(def ^:private ids
  "Ids continuing each other, so that their keys share bytes."
  ["0" "00" "1" "a" "ab"])

(def ^:private values
  "Values of different lengths, references to ids continuing each other and
  hashes."
  (into (mapv patient-ref ["x" "xa" "xab" "y"])
        (map #(codec/v-hash (str "code-" %)))
        (range 6)))

(def ^:private entry-gen
  (gen/tuple (gen/elements [(dec tid) tid (inc tid)]) (gen/elements ids)
             (gen/elements hashes) (gen/elements [c-hash other-c-hash])
             (gen/elements values)))

(def ^:private requested-values-gen
  (gen/fmap (comp vec sort) (gen/vector-distinct (gen/elements values)
                                                 {:min-elements 1
                                                  :max-elements 8})))

(def ^:private candidates
  (for [id ids hash hashes] [id hash]))

(defn- put-entries! [kv-store entries]
  (when (seq entries)
    (kv/put! kv-store (mapv (fn [[tid id hash c-hash value]]
                              (r-sp-v/index-entry tid id hash c-hash value))
                            entries))))

(defn- candidate-resource-handle [[id hash]]
  (resource-handle "Observation" id 1 hash))

(defn- candidate-svi [[id hash]]
  (svi/single-version-id id hash))

(defn- matching-candidates
  "Returns the `candidates` the filter `filter` keeps."
  [filter candidates]
  (into [] filter candidates))

(defn- seeking-candidates
  "Returns the `candidates` that one of the filters for each single of
  `values`, which `filter` returns, keeps."
  [filter values candidates]
  (filterv
   (fn [candidate]
     (some #(seq (into [] (filter [%]) [candidate])) values))
   candidates))

(deftest value-equals-filter-equivalence-test
  (testing "keeps the same candidates as seeking for each value"
    (satisfies-prop 200
      (prop/for-all [entries (gen/vector entry-gen 0 60)
                     requested-values requested-values-gen]
        (with-system [{kv-store ::kv/mem} config]
          (put-entries! kv-store entries)
          (with-open [snapshot (kv/new-snapshot kv-store)]
            (let [rh-candidates (mapv candidate-resource-handle candidates)
                  svi-candidates (mapv candidate-svi candidates)
                  rh-filter (partial r-sp-v/value-equals-filter snapshot c-hash)
                  svi-filter (partial r-sp-v/single-version-id-value-equals-filter
                                      snapshot tid c-hash)]
              (and (= (seeking-candidates rh-filter requested-values rh-candidates)
                      (matching-candidates (rh-filter requested-values) rh-candidates))
                   (= (seeking-candidates svi-filter requested-values svi-candidates)
                      (matching-candidates (svi-filter requested-values) svi-candidates))))))))))

(defn- seeks [counts]
  (get-in counts [:resource-value-index :seeks] 0))

(defn- num-matches
  "Returns the number of the versions of the cost test that have one of the
  `requested-values`."
  [requested-values]
  (if (some (set (subvec values 4 7)) requested-values) 3 0))

(deftest value-equals-filter-cost-test
  (with-system [{kv-store ::kv/mem} config]
    ;; three versions with three values each
    (put-entries! kv-store (for [id ["0" "1" "2"]
                                 value (subvec values 4 7)]
                             [tid id hash c-hash value]))
    (with-open [snapshot (kv/new-snapshot kv-store)]
      (let [rh-candidates (mapv #(resource-handle "Observation" % 1 hash) ["0" "1" "2" "3"])
            svi-candidates (mapv #(svi/single-version-id % hash) ["0" "1" "2" "3"])]
        (doseq [requested-values [[(values 4)]
                                  [(values 6)]
                                  [(values 9)]
                                  (vec (sort (subvec values 4 6)))
                                  (vec (sort (subvec values 6 10)))
                                  (vec (sort (subvec values 7 10)))
                                  (vec (sort values))]]
          (testing (str (count requested-values) " values")
            (testing "on resource handles, seeks once per candidate"
              (let [counts (atom {})]
                (is (= (num-matches requested-values)
                       (count (into [] (r-sp-v/value-equals-filter
                                        (kv-tu/counting-snapshot snapshot counts)
                                        c-hash requested-values)
                                    rh-candidates))))
                (is (= 4 (seeks @counts)))
                (is (= 1 (get-in @counts [:resource-value-index :iterators])))))

            (testing "on single version ids, seeks once per candidate"
              (let [counts (atom {})]
                (is (= (num-matches requested-values)
                       (count (into [] (r-sp-v/single-version-id-value-equals-filter
                                        (kv-tu/counting-snapshot snapshot counts)
                                        tid c-hash requested-values)
                                    svi-candidates))))
                (is (= 4 (seeks @counts)))
                (is (= 1 (get-in @counts [:resource-value-index :iterators])))))))))))
