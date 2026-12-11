(ns blaze.db.impl.search-param.list-test
  (:require
   [blaze.anomaly :as ba]
   [blaze.byte-string-spec]
   [blaze.db.impl.codec :as codec]
   [blaze.db.impl.cursor :as cursor]
   [blaze.db.impl.cursor-test-util :as ctu]
   [blaze.db.impl.index.index-handle :as ih]
   [blaze.db.impl.protocols :as p]
   [blaze.db.impl.search-param :as search-param]
   [blaze.db.impl.search-param-spec]
   [blaze.db.kv-test-util :as kv-tu]
   [blaze.db.search-param-registry :as sr]
   [blaze.db.search-param-registry-spec]
   [blaze.db.test-util :as dtu :refer [with-db with-system-data]]
   [blaze.fhir.spec.type :as type]
   [blaze.module.test-util :refer [with-system]]
   [blaze.test-util :as tu :refer [satisfies-prop]]
   [clojure.set :as set]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [deftest is testing]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]
   [cognitect.anomalies :as anom]
   [juxt.iota :refer [given]]
   [taoensso.timbre :as log]))

(st/instrument)
(log/set-min-level! :trace)

(test/use-fixtures :each tu/fixture)

(defn list-param [search-param-registry]
  (sr/get search-param-registry "_list" "Patient"))

(deftest list-param-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (given (list-param search-param-registry)
      :name := "_list"
      :code := "_list")))

(deftest estimated-scan-size-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (let [search-param (list-param search-param-registry)]
      (is (ba/unsupported? (p/-estimated-scan-size search-param nil nil nil nil))))))

(deftest ordered-compartment-index-handles-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (let [search-param (list-param search-param-registry)]
      (is (false? (p/-supports-ordered-compartment-index-handles search-param nil nil)))
      (is (ba/unsupported? (p/-ordered-compartment-index-handles search-param nil nil nil nil nil)))
      (is (ba/unsupported? (p/-ordered-compartment-index-handles search-param nil nil nil nil nil nil))))))

(deftest validate-modifier-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (testing "unknown modifier"
      (given (search-param/validate-modifier
              (list-param search-param-registry) "unknown")
        ::anom/category := ::anom/incorrect
        ::anom/message := "Unknown modifier `unknown` on search parameter `_list`."))))

(def ^:private small-id-gen
  (gen/elements ["0" "1" "2" "3" "a" "b" "ab"]))

(defn- list-resource [id items]
  {:fhir/type :fhir/List :id id
   :entry
   (into [{:fhir/type :fhir.List/entry
           :item #fhir/Reference{:reference #fhir/string "Observation/0"}}]
         (map (fn [item]
                {:fhir/type :fhir.List/entry
                 :item (type/reference {:reference (type/string (str "Patient/" item))})}))
         items)})

(deftest ordered-index-handles-test
  (testing "returns the existing resources of the items in id order"
    (satisfies-prop 20
      (prop/for-all [existing (gen/set small-id-gen)
                     deleted (gen/set small-id-gen)
                     items-1 (gen/set small-id-gen)
                     items-2 (gen/set small-id-gen)
                     list-ids (gen/vector-distinct (gen/elements ["l1" "l2" "l3"]) {:min-elements 1 :max-elements 3})
                     start-id small-id-gen
                     ops (ctu/ops-gen small-id-gen)]
        (with-system-data [{:blaze.db/keys [node] search-param-registry ::dtu/search-param-registry} dtu/non-referential-integrity-config]
          (cond-> [(into [[:put (list-resource "l1" items-1)]
                          [:put (list-resource "l2" items-2)]]
                         (map #(vector :put {:fhir/type :fhir/Patient :id %}))
                         (into existing deleted))]
            (seq deleted)
            (conj (mapv #(vector :delete "Patient" %) deleted)))

          (let [search-param (list-param search-param-registry)
                tid (codec/tid "Patient")
                items (set/union (when (some #{"l1"} list-ids) items-1)
                                 (when (some #{"l2"} list-ids) items-2))
                expected (sort (filter (set/difference existing deleted) items))
                result (volatile! false)]
            (with-db [db node]
              (let [coll (p/-ordered-index-handles search-param db tid nil list-ids)]
                (vreset! result
                         (and (cursor/cursor-coll? coll)
                              (= expected (mapv ih/id (into [] coll)))
                              (= (filter #(<= 0 (compare % start-id)) expected)
                                 (mapv ih/id (into [] (p/-ordered-index-handles search-param db tid nil list-ids start-id))))
                              (= (ctu/expected-positions expected ops)
                                 (ctu/actual-positions coll ops))
                              (zero? (dtu/num-borrowed-iterators db))))))
            @result))))))

(deftest ordered-index-handles-open-failure-test
  (testing "a leaf whose seek fails closes its iterators"
    (with-system-data [{:blaze.db/keys [node] search-param-registry ::dtu/search-param-registry} dtu/non-referential-integrity-config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put (list-resource "l1" ["0"])]]]

      (let [search-param (list-param search-param-registry)
            tid (codec/tid "Patient")]
        (with-db [db node]
          (let [failing-db (assoc db :snapshot (kv-tu/failing-seek-snapshot (:snapshot db) :resource-value-index))]
            (is (thrown-with-msg? Exception #"seek failed"
                                  (into [] (p/-ordered-index-handles search-param failing-db tid nil ["l1"]))))
            (is (thrown-with-msg? Exception #"seek failed"
                                  (into [] (p/-ordered-index-handles search-param failing-db tid nil ["l1"] "0"))))
            (is (zero? (dtu/num-borrowed-iterators db)))))))))
