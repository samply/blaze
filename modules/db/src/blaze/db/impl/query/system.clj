(ns blaze.db.impl.query.system
  (:require
   [blaze.anomaly :as ba :refer [when-ok]]
   [blaze.async.comp :as ac :refer [do-sync]]
   [blaze.coll.core :as coll]
   [blaze.db.impl.codec :as codec]
   [blaze.db.impl.index :as index]
   [blaze.db.impl.index.resource-as-of :as rao]
   [blaze.db.impl.protocols :as p]
   [blaze.db.impl.query.util :as qu]))

(set! *warn-on-reflection* true)

(defn- type-query-total [db clauses tid]
  (index/type-query-total db tid (:search-clauses clauses)))

(defn- type-queries
  "Returns a vector of the results of the type queries with `clauses` for each
  of `tids` or the first anomaly of one of them.

  A type query returns an anomaly if no plan can be made for it."
  [db clauses tids]
  (transduce
   (comp (map #(index/type-query db % clauses))
         (halt-when ba/anomaly?))
   conj
   tids))

(defn- tid-lt
  "Returns true if `tid` comes before `start-tid` in the order of the
  ResourceAsOf index, where tids are compared as unsigned integers."
  [start-tid tid]
  (neg? (Integer/compareUnsigned (int tid) (int start-tid))))

;; A query over resources of all types with `tids`, ordered by the type hashes
;; in `tids` and resource id, matching the ResourceAsOf index order.
(defrecord SystemQuery [tids clauses]
  p/Query
  (-count [_ db]
    (let [futures (mapv (partial type-query-total db clauses) tids)]
      (do-sync [_ (ac/all-of futures)]
        (transduce (map ac/join) + futures))))
  (-execute [_ db]
    (when-ok [results (type-queries db clauses tids)]
      (coll/eduction cat results)))
  (-execute [_ db start-type start-id]
    (let [start-tid (codec/tid start-type)
          [tid & tids] (drop-while (partial tid-lt start-tid) tids)]
      (cond
        (nil? tid) []

        (= start-tid tid)
        (when-ok [start-result (index/type-query db tid clauses start-id)
                  results (type-queries db clauses tids)]
          (coll/eduction cat (cons start-result results)))

        :else
        (when-ok [results (type-queries db clauses (cons tid tids))]
          (coll/eduction cat results)))))
  (-query-clauses [_]
    (qu/decode-clauses clauses))
  (-query-plan [_ _]
    {:query-type :system})
  (-query-match-extension-fn [_]
    (qu/match-extension-fn (:search-clauses clauses))))

(defrecord EmptySystemQuery []
  p/Query
  (-count [_ db]
    (ac/completed-future (p/-system-total db)))
  (-execute [_ db]
    (rao/system-list db))
  (-execute [_ db start-type start-id]
    (rao/system-list db (codec/tid start-type)
                     start-id))
  (-query-clauses [_])
  (-query-plan [_ _]
    {:query-type :system})
  (-query-match-extension-fn [_]))

(defn- unsigned-tid-comparator [tid-1 tid-2]
  (Integer/compareUnsigned (int tid-1) (int tid-2)))

(def ^:private all-tids
  "The type identifiers of all FHIR resource types in the order of the
  ResourceAsOf index."
  (vec (sort unsigned-tid-comparator (map codec/tid codec/all-types))))

(defn system-query
  "Creates a system query over resources of all types matching `clauses`."
  [clauses]
  (->SystemQuery all-tids clauses))
