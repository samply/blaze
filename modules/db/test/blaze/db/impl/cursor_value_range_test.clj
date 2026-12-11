(ns blaze.db.impl.cursor-value-range-test
  "Tests of the value range leaf of `blaze.db.impl.cursor`."
  (:require
   [blaze.byte-string :as bs]
   [blaze.byte-string-builder :as bsb]
   [blaze.db.impl.codec :as codec]
   [blaze.db.impl.cursor :as cursor]
   [blaze.db.impl.cursor-spec]
   [blaze.db.impl.cursor-test-util :as ctu]
   [blaze.db.impl.db :as db]
   [blaze.db.impl.index.index-handle :as ih]
   [blaze.db.impl.index.index-handle-spec]
   [blaze.db.impl.index.rts-as-of :as rts]
   [blaze.db.impl.index.search-param-value-resource :as sp-vr]
   [blaze.db.impl.search-param.util :as u]
   [blaze.db.kv :as kv]
   [blaze.db.kv-test-util :as kv-tu]
   [blaze.db.kv.mem]
   [blaze.db.kv.mem-spec]
   [blaze.db.test-util :as dtu]
   [blaze.module.test-util :refer [with-system]]
   [blaze.test-util :as tu :refer [given-thrown satisfies-prop]]
   [clojure.spec.test.alpha :as st]
   [clojure.string :as str]
   [clojure.test :as test :refer [deftest is testing]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]
   [cognitect.anomalies :as anom]))

(set! *warn-on-reflection* true)
(st/instrument)

(test/use-fixtures :each tu/fixture)

(def ^:private config
  {::kv/mem
   {:column-families
    {:search-param-value-index nil
     :resource-as-of-index nil
     :type-as-of-index nil
     :system-as-of-index nil}}})

(def ^:private c-hash (codec/c-hash "code"))
(def ^:private tid (codec/tid "Observation"))
(def ^:private value (codec/v-hash "value-171819"))
(def ^:private other-value (codec/v-hash "other"))

(defn- prefix
  "Returns the prefix of the keys of the range of `value`."
  ^bytes [value]
  (-> (bsb/allocate (+ 9 (bs/size value)))
      (bsb/put-int! c-hash)
      (bsb/put-int! tid)
      (bsb/put-null-terminated-byte-string! value)
      bsb/to-bytes))

(defn- db [kv-store snapshot]
  (db/->Db {:kv-store kv-store} kv-store nil snapshot 1 0))

(defn- leaf
  ([db max-skips]
   (cursor/value-range-coll-with-skips max-skips db tid :search-param-value-index
                                       (prefix value)))
  ([db max-skips start-id]
   (cursor/value-range-coll-with-skips max-skips db tid :search-param-value-index
                                       (prefix value) start-id)))

(defn- ids [index-handles]
  (mapv ih/id index-handles))

(defn- strictly-increasing? [ids]
  (every? neg? (map compare ids (rest ids))))

(defn- result-ids
  "Returns the ids of the resources whose current version `coll` holds, like
  the resource handle mapper of a query."
  [db coll]
  (into [] (comp (u/resource-handle-xf db tid) (map :id)) coll))

(def ^:private max-skips-gen
  (gen/elements [0 1 8]))

;; ---- Ids without candidates ----

(def ^:private short-id-gen
  (gen/fmap #(apply str %) (gen/vector (gen/elements "ab01-.") 1 3)))

(def ^:private entries-gen
  "Generates `[value id hash-prefix]` entries."
  (gen/vector (gen/tuple (gen/elements [value other-value]) short-id-gen
                         (gen/choose 1 4))
              0 20))

(defn- put-entries! [kv-store entries]
  (when (seq entries)
    (kv/put! kv-store (mapv (fn [[value id hp]]
                              (sp-vr/index-entry c-hash tid value id
                                                 (ctu/hash-of hp)))
                            entries))))

(defn- model
  "Returns the index handles of the keys of `value` in `entries` grouped by id."
  [entries]
  (->> (filter (comp #{value} first) entries)
       (reduce (fn [m [_ id hp]] (update m id (fnil conj (sorted-set)) hp))
               (sorted-map))
       (mapv (fn [[id hps]] (apply ctu/index-handle id hps)))))

(deftest value-range-test
  (testing "returns the index handles of the keys of the range grouped by id"
    (satisfies-prop 100
      (prop/for-all [entries entries-gen
                     max-skips max-skips-gen
                     start-id short-id-gen]
        (with-system [{kv-store ::kv/mem} config]
          (put-entries! kv-store entries)
          (with-open [snapshot (kv/new-snapshot kv-store)]
            (let [db (db kv-store snapshot)
                  expected (model entries)]
              (and (= expected (into [] (leaf db max-skips)))
                   (= (filterv #(<= 0 (compare (ih/id %) start-id)) expected)
                      (into [] (leaf db max-skips start-id)))
                   (zero? (dtu/num-borrowed-iterators db)))))))))

  (testing "random advances reach the positions stepping reaches"
    (satisfies-prop 100
      (prop/for-all [entries entries-gen
                     max-skips max-skips-gen
                     ops (ctu/ops-gen short-id-gen)]
        (with-system [{kv-store ::kv/mem} config]
          (put-entries! kv-store entries)
          (with-open [snapshot (kv/new-snapshot kv-store)]
            (let [db (db kv-store snapshot)]
              (= (ctu/expected-positions (ids (model entries)) ops)
                 (ctu/actual-positions (leaf db max-skips) ops))))))))

  (testing "is sequential"
    (with-system [{kv-store ::kv/mem} config]
      (with-open [snapshot (kv/new-snapshot kv-store)]
        (is (sequential? (leaf (db kv-store snapshot) 8)))))))

;; ---- Critical ids ----

(def ^:private base
  "The first 44 characters of the generated long ids."
  (str/join (repeat 44 "A")))

(def ^:private suffix-char-gen
  "Characters below, equal to and above the size bytes of critical ids."
  (gen/elements "-.0123456789Az"))

(def ^:private long-ids-gen
  "Generates sets of ids of 44 to 64 characters continuing each other."
  (gen/let [stem (gen/fmap str/join (gen/vector suffix-char-gen 20))
            chains (gen/vector
                    (gen/let [shared (gen/choose 0 20)
                              rest (gen/fmap str/join (gen/vector suffix-char-gen 20))
                              lengths (gen/vector (gen/choose 0 20) 1 4)]
                      (let [chain (subs (str (subs stem 0 shared) rest) 0 20)]
                        (mapv #(str base (subs chain 0 %)) lengths)))
                    1 3)]
    (vec (distinct (apply concat chains)))))

(def ^:private hash-prefix-gen
  "Generates hash prefixes whose first byte lies below, around and above the
  size bytes of critical ids."
  (gen/let [b (gen/elements [0x00 0x2D 0x2E 0x30 0x32 0x35 0x39 0x3F 0x40 0x7F 0xFF])
            r (gen/choose 0 0xFFFFFF)]
    (bit-or (bit-shift-left (long b) 24) (long r))))

(defn- resource-gen [id]
  (gen/let [hash-prefixes (gen/vector-distinct hash-prefix-gen {:min-elements 1 :max-elements 3})
            matches (gen/vector gen/boolean (count hash-prefixes))
            state (gen/elements [:exists :exists :exists :missing :later])]
    {:id id
     :versions (mapv vector hash-prefixes matches)
     :state state}))

(def ^:private resources-gen
  (gen/bind long-ids-gen #(apply gen/tuple (map resource-gen %))))

(defn- resource-entries [{:keys [id versions state]}]
  (let [[current-hp] (peek versions)]
    (cond->
     (mapv (fn [[hp matches]]
             (sp-vr/index-entry c-hash tid (if matches value other-value) id
                                (ctu/hash-of hp)))
           versions)
      (not= :missing state)
      (into (rts/index-entries tid id (if (= :exists state) 1 2)
                               (ctu/hash-of current-hp) 1 :create)))))

(defn- critical-model
  "Returns the sorted ids of the resources whose current version matches."
  [resources]
  (->> resources
       (filter (fn [{:keys [versions state]}]
                 (and (= :exists state) (second (peek versions)))))
       (map :id)
       (sort)
       (vec)))

(defn- put-resources! [kv-store resources]
  (kv/put! kv-store (into [] (mapcat resource-entries) resources)))

(deftest critical-ids-test
  (testing "returns the resources whose current version matches in id order"
    (satisfies-prop 200
      (prop/for-all [resources resources-gen
                     max-skips max-skips-gen]
        (with-system [{kv-store ::kv/mem} config]
          (put-resources! kv-store resources)
          (with-open [snapshot (kv/new-snapshot kv-store)]
            (let [db (db kv-store snapshot)
                  expected (critical-model resources)
                  coll (leaf db max-skips)]
              (and (= expected (result-ids db coll))
                   (strictly-increasing? (ids (into [] coll)))
                   (every?
                    (fn [start-id]
                      (= (filterv #(<= 0 (compare % start-id)) expected)
                         (result-ids db (leaf db max-skips start-id))))
                    expected)
                   (zero? (dtu/num-borrowed-iterators db)))))))))

  (testing "with start ids that aren't results"
    (satisfies-prop 100
      (prop/for-all [resources resources-gen
                     start-id (gen/fmap #(str base %)
                                        (gen/fmap str/join (gen/vector suffix-char-gen 0 20)))
                     max-skips max-skips-gen]
        (with-system [{kv-store ::kv/mem} config]
          (put-resources! kv-store resources)
          (with-open [snapshot (kv/new-snapshot kv-store)]
            (let [db (db kv-store snapshot)
                  coll (leaf db max-skips start-id)]
              (and (= (filterv #(<= 0 (compare % start-id)) (critical-model resources))
                      (result-ids db coll))
                   (strictly-increasing? (ids (into [] coll))))))))))

  (testing "random advances reach the positions stepping reaches"
    (satisfies-prop 100
      (prop/for-all [resources resources-gen
                     max-skips max-skips-gen
                     ops (ctu/ops-gen (gen/fmap #(str base %)
                                                (gen/fmap str/join (gen/vector suffix-char-gen 0 20))))]
        (with-system [{kv-store ::kv/mem} config]
          (put-resources! kv-store resources)
          (with-open [snapshot (kv/new-snapshot kv-store)]
            (let [db (db kv-store snapshot)
                  coll (leaf db max-skips)]
              (= (ctu/expected-positions (ids (into [] coll)) ops)
                 (ctu/actual-positions coll ops))))))))

  (testing "a displaced id in an intersection"
    (let [s (str/join (repeat 50 "S"))]
      (with-system [{kv-store ::kv/mem} config]
        (kv/put! kv-store
                 (into
                  [(sp-vr/index-entry c-hash tid value s (ctu/hash-of 0xF0000000))
                   (sp-vr/index-entry c-hash tid other-value s (ctu/hash-of 0xF0000000))
                   (sp-vr/index-entry c-hash tid other-value (str s "-") (ctu/hash-of 1))
                   (sp-vr/index-entry c-hash tid other-value (str s ".") (ctu/hash-of 1))]
                  (mapcat #(rts/index-entries tid % 1 (ctu/hash-of (if (= s %) 0xF0000000 1)) 1 :create))
                  [s (str s "-") (str s ".")]))
        (with-open [snapshot (kv/new-snapshot kv-store)]
          (let [db (db kv-store snapshot)
                coll-1 (cursor/value-range-coll db tid :search-param-value-index (prefix value))
                coll-2 (cursor/value-range-coll db tid :search-param-value-index (prefix other-value))]
            (is (= [s (str s "-") (str s ".")] (ids (into [] coll-2))))
            (is (= [s] (ids (into [] (cursor/intersection [coll-1 coll-2])))))
            (is (= [s] (ids (into [] (cursor/intersection [coll-2 coll-1]))))))))))

  (testing "a page starting at a critical id"
    (let [s (str/join (repeat 50 "S"))]
      (with-system [{kv-store ::kv/mem} config]
        (kv/put! kv-store
                 (into
                  [(sp-vr/index-entry c-hash tid value s (ctu/hash-of 1))
                   (sp-vr/index-entry c-hash tid value (str s "0") (ctu/hash-of 1))]
                  (mapcat #(rts/index-entries tid % 1 (ctu/hash-of 1) 1 :create))
                  [s (str s "0")]))
        (with-open [snapshot (kv/new-snapshot kv-store)]
          (let [db (db kv-store snapshot)]
            (is (= [s (str s "0")] (ids (into [] (leaf db 8 s)))))))))))

(deftest safeguard-test
  (testing "a key with a wrong size byte fails the reduce with a fault"
    (with-system [{kv-store ::kv/mem} config]
      (kv/put! kv-store
               [(sp-vr/index-entry c-hash tid value "c" (ctu/hash-of 1))
                ;; reads as the id a, which the leaf passed
                [:search-param-value-index
                 (-> (bs/from-byte-array (prefix value))
                     (bs/concat (bs/from-hex "6461"))
                     (bs/concat (bs/from-hex "0100000001"))
                     bs/to-byte-array)
                 (byte-array 0)]])
      (with-open [snapshot (kv/new-snapshot kv-store)]
        (let [db (db kv-store snapshot)]
          (given-thrown (into [] (leaf db 8))
            ::anom/category := ::anom/fault
            ::anom/message := "The index entries of the resource ids `c` and `a` are in an order this search can't read (#4791).")
          (is (zero? (dtu/num-borrowed-iterators db))))))))

(defn- ids-of-coll [coll]
  (ids (into [] coll)))

(defn- counted-db [db counts]
  (assoc db :snapshot (kv-tu/counting-snapshot (:snapshot db) counts)))

(def ^:private hex-id-gen
  (gen/fmap str/join (gen/vector (gen/elements "0123456789abcdef") 64)))

(def ^:private medium-id-gen
  (gen/fmap str/join (gen/vector (gen/elements "ABab01-.") 1 44)))

(deftest cost-test
  (testing "ids of up to 44 characters and random ids of 64 characters cost no lookup"
    (satisfies-prop 50
      (prop/for-all [ids (gen/one-of [(gen/vector-distinct medium-id-gen {:max-elements 20})
                                      (gen/vector-distinct hex-id-gen {:max-elements 20})])
                     start-id (gen/one-of [medium-id-gen hex-id-gen])]
        (with-system [{kv-store ::kv/mem} config]
          (when (seq ids)
            (kv/put! kv-store
                     (into []
                           (mapcat
                            (fn [id]
                              (into [(sp-vr/index-entry c-hash tid value id (ctu/hash-of 1))
                                     (sp-vr/index-entry c-hash tid value id (ctu/hash-of 0x32000000))]
                                    (rts/index-entries tid id 1 (ctu/hash-of 1) 1 :create))))
                           ids)))
          (with-open [snapshot (kv/new-snapshot kv-store)]
            (let [counts-1 (atom {})
                  counts-2 (atom {})
                  _ (into [] (leaf (counted-db (db kv-store snapshot) counts-1) 8))
                  _ (into [] (leaf (counted-db (db kv-store snapshot) counts-2) 8 start-id))]
              (and (nil? (:resource-as-of-index @counts-1))
                   (nil? (:resource-as-of-index @counts-2))
                   (= 1 (get-in @counts-1 [:search-param-value-index :seeks]))
                   (= 1 (get-in @counts-2 [:search-param-value-index :seeks]))))))))))

(deftest long-shared-prefix-cost-test
  (testing "long ids sharing their first 45 characters seek only for candidates that exist"
    (doseq [length [50 64]]
      (with-system [{kv-store ::kv/mem} config]
        (let [ids (mapv #(format (str "%0" length "d") %) (range 100))]
          (kv/put! kv-store
                   (into []
                         (mapcat
                          (fn [id]
                            (into [(sp-vr/index-entry c-hash tid value id (ctu/hash-of 1))]
                                  (rts/index-entries tid id 1 (ctu/hash-of 1) 1 :create))))
                         ids))
          (with-open [snapshot (kv/new-snapshot kv-store)]
            (let [counts (atom {})
                  db (counted-db (db kv-store snapshot) counts)]
              (is (= ids (ids-of-coll (leaf db 8))))
              (testing "the only seek is the one at the start"
                (is (= 1 (get-in @counts [:search-param-value-index :seeks])))))))))))

(deftest advance-cost-test
  (testing "an intersection with a large leaf reads few keys of it"
    (with-system [{kv-store ::kv/mem} config]
      (let [large-ids (mapv #(format "%06d" %) (range 100000))
            small-ids (mapv #(format "%06d" (* 9973 %)) (range 10))]
        (kv/put! kv-store
                 (into (mapv #(sp-vr/index-entry c-hash tid other-value % (ctu/hash-of 1)) large-ids)
                       (map #(sp-vr/index-entry c-hash tid value % (ctu/hash-of 1)))
                       small-ids))
        (with-open [snapshot (kv/new-snapshot kv-store)]
          (let [counts (atom {})
                db (counted-db (db kv-store snapshot) counts)
                small (cursor/value-range-coll db tid :search-param-value-index (prefix value))
                large (cursor/value-range-coll db tid :search-param-value-index (prefix other-value))]
            (is (= small-ids (ids (into [] (cursor/intersection [small large])))))
            (is (<= (get-in @counts [:search-param-value-index :nexts]) (* 2 10 (inc 8))))
            (is (<= (get-in @counts [:search-param-value-index :seeks]) (+ 2 10)))))))))

(deftest open-failure-test
  (testing "a leaf whose seek fails closes its iterator"
    (with-system [{kv-store ::kv/mem} config]
      (with-open [snapshot (kv/new-snapshot kv-store)]
        (let [db (db kv-store snapshot)
              failing-db (assoc db :snapshot (kv-tu/failing-seek-snapshot
                                              snapshot :search-param-value-index))]
          (is (thrown-with-msg? Exception #"seek failed" (into [] (leaf failing-db 8))))
          (is (thrown-with-msg? Exception #"seek failed" (into [] (leaf failing-db 8 "a"))))
          (is (zero? (dtu/num-borrowed-iterators db))))))))

(deftest critical-ids-corner-cases-test
  (let [s (str/join (repeat 50 "S"))]
    (testing "advancing to a candidate returned after a displaced id"
      (with-system [{kv-store ::kv/mem} config]
        (kv/put! kv-store
                 (into
                  [(sp-vr/index-entry c-hash tid value s (ctu/hash-of 0xF0000000))
                   (sp-vr/index-entry c-hash tid value (str s "-") (ctu/hash-of 1))
                   (sp-vr/index-entry c-hash tid value (str s ".") (ctu/hash-of 1))]
                  (mapcat #(rts/index-entries tid % 1 (ctu/hash-of (if (= s %) 0xF0000000 1)) 1 :create))
                  [s (str s "-") (str s ".")]))
        (with-open [snapshot (kv/new-snapshot kv-store)]
          (is (= [s (str s "-") (str s ".")]
                 (ctu/actual-positions (leaf (db kv-store snapshot) 8)
                                       [[:advance (str s "-")] [:next]]))))))

    (testing "a candidate whose current version has no key at the end of the index"
      (with-system [{kv-store ::kv/mem} config]
        (kv/put! kv-store
                 (into
                  [(sp-vr/index-entry c-hash tid value s (ctu/hash-of 0x10000000))
                   (sp-vr/index-entry c-hash tid value (str s "0") (ctu/hash-of 1))]
                  (concat (rts/index-entries tid s 1 (ctu/hash-of 0x20000000) 1 :create)
                          (rts/index-entries tid (str s "0") 1 (ctu/hash-of 1) 1 :create))))
        (with-open [snapshot (kv/new-snapshot kv-store)]
          (is (= [(str s "0")] (ids (into [] (leaf (db kv-store snapshot) 8))))))))

    (testing "a key that reads as a critical id of another length than the one the leaf returned fails the reduce"
      (with-system [{kv-store ::kv/mem} config]
        (kv/put! kv-store
                 [(sp-vr/index-entry c-hash tid value s (ctu/hash-of 1))
                  [:search-param-value-index
                   (-> (bsb/allocate (+ (alength (prefix value)) 51))
                       (bsb/put-byte-string! (bs/from-byte-array (prefix value)))
                       (bsb/put-iso-8859-1-string! (str "T" (str/join (repeat 45 "A"))))
                       (bsb/put-byte! 45)
                       (bsb/put-int! 1)
                       bsb/to-bytes)
                   (byte-array 0)]])
        (with-open [snapshot (kv/new-snapshot kv-store)]
          (given-thrown (into [] (leaf (db kv-store snapshot) 8))
            ::anom/category := ::anom/fault
            ::anom/message := (format "The index entries of the resource ids `%s` and `%s` are in an order this search can't read (#4791)."
                                      s (str/join (repeat 45 "A")))))))

    (testing "a key that reads as a critical id the leaf passed fails the reduce"
      (with-system [{kv-store ::kv/mem} config]
        (kv/put! kv-store
                 [(sp-vr/index-entry c-hash tid value "c" (ctu/hash-of 1))
                  [:search-param-value-index
                   (-> (bsb/allocate (+ (alength (prefix value)) 51))
                       (bsb/put-byte-string! (bs/from-byte-array (prefix value)))
                       (bsb/put-iso-8859-1-string! (str "d" (str/join (repeat 45 "a"))))
                       (bsb/put-byte! 45)
                       (bsb/put-int! 1)
                       bsb/to-bytes)
                   (byte-array 0)]])
        (with-open [snapshot (kv/new-snapshot kv-store)]
          (given-thrown (into [] (leaf (db kv-store snapshot) 8))
            ::anom/category := ::anom/fault
            ::anom/message := (format "The index entries of the resource ids `c` and `%s` are in an order this search can't read (#4791)."
                                      (str/join (repeat 45 "a")))))))))

(deftest position-failure-test
  (testing "a leaf whose first lookup fails closes its iterator"
    (let [s (str/join (repeat 50 "S"))]
      (with-system [{kv-store ::kv/mem} config]
        (kv/put! kv-store
                 (into
                  [(sp-vr/index-entry c-hash tid value s (ctu/hash-of 0x10000000))
                   (sp-vr/index-entry c-hash tid value (str s "0") (ctu/hash-of 1))]
                  (rts/index-entries tid s 1 (ctu/hash-of 0x10000000) 1 :create)))
        (with-open [snapshot (kv/new-snapshot kv-store)]
          (let [db (db kv-store snapshot)
                failing-db (assoc db :snapshot (kv-tu/failing-seek-snapshot
                                                snapshot :resource-as-of-index))]
            (is (thrown-with-msg? Exception #"seek failed" (into [] (leaf failing-db 8))))
            (is (zero? (dtu/num-borrowed-iterators db)))))))))
