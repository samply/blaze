(ns blaze.db.impl.search-param.list
  "https://www.hl7.org/fhir/search.html#list"
  (:require
   [blaze.anomaly :as ba]
   [blaze.coll.core :as coll]
   [blaze.db.impl.codec :as codec]
   [blaze.db.impl.cursor :as cursor]
   [blaze.db.impl.index.index-handle :as ih]
   [blaze.db.impl.index.resource-search-param-value :as r-sp-v]
   [blaze.db.impl.protocols :as p]
   [blaze.db.impl.search-param.special :as special]
   [blaze.db.impl.search-param.util :as u]
   [blaze.fhir.spec]))

(set! *warn-on-reflection* true)

(def ^:private list-tid (codec/tid "List"))
(def ^:private item-c-hash (codec/c-hash "item"))

(defn- list-handle [db list-id]
  (u/existing-resource-handle db list-tid list-id))

(defn- list-hash-prefix [db list-id]
  (:hash-prefix (list-handle db list-id)))

(defn- referenced-index-handles
  "Returns a reducible collection of index handles of type `tid` that are
  referenced by the list with `list-id` and `list-hash-prefix`, starting with
  `start-id` (optional)."
  {:arglists
   '([db list-id list-hash-prefix tid]
     [db list-id list-hash-prefix tid start-id])}
  ([{:keys [snapshot] :as db} list-id list-hash-prefix tid]
   (coll/eduction
    (comp (u/reference-resource-handle-mapper db)
          (map ih/from-resource-handle))
    (r-sp-v/prefix-keys snapshot list-tid list-id list-hash-prefix item-c-hash
                        codec/tid-size (codec/tid-byte-string tid))))
  ([{:keys [snapshot] :as db} list-id list-hash-prefix tid start-id]
   (coll/eduction
    (comp (u/reference-resource-handle-mapper db)
          (map ih/from-resource-handle))
    (r-sp-v/prefix-keys snapshot list-tid list-id list-hash-prefix item-c-hash
                        codec/tid-size (codec/tid-id tid start-id)))))

(defn- index-handles
  "Returns a reducible collection of index handles of type `tid` that are
  referenced by the list with `list-id`, starting with `start-id` (optional)."
  ([db tid list-id]
   (if-let [hash-prefix (list-hash-prefix db list-id)]
     (referenced-index-handles db list-id hash-prefix tid)
     []))
  ([db tid list-id start-id]
   (if-let [hash-prefix (list-hash-prefix db list-id)]
     (referenced-index-handles db list-id hash-prefix tid start-id)
     [])))

(defn- item-prefix
  "Returns the prefix of the keys of the items of type `tid` of the list with
  `list-id` and `list-hash-prefix`."
  [list-id list-hash-prefix tid]
  (r-sp-v/key-prefix list-tid list-id list-hash-prefix item-c-hash
                     (codec/tid-byte-string tid)))

(defn- ordered-index-handles
  "Returns a cursor collection of the index handles of type `tid` that are
  referenced by the list with `list-id`, ordered by id, starting with
  `start-id` (optional)."
  ([db tid list-id]
   (if-let [hash-prefix (list-hash-prefix db list-id)]
     (cursor/list-item-coll db tid (item-prefix list-id hash-prefix tid))
     (cursor/empty-coll)))
  ([db tid list-id start-id]
   (if-let [hash-prefix (list-hash-prefix db list-id)]
     (cursor/list-item-coll db tid (item-prefix list-id hash-prefix tid)
                            start-id)
     (cursor/empty-coll))))

(defrecord SearchParamList [name type code]
  p/SearchParam
  (-validate-modifier [_ modifier]
    (some->> modifier (u/unknown-modifier-anom code)))

  (-compile-value [_ _ value]
    (u/compile-id value))

  (-compile-values [search-param modifier values]
    (u/compile-distinct-values search-param modifier values))

  (-estimated-scan-size [_ _ _ _ _]
    (ba/unsupported))

  (-supports-ordered-index-handles [_ _ _ _ _]
    true)

  (-ordered-index-handles [_ db tid _ list-ids]
    (u/union-index-handles (mapv (partial ordered-index-handles db tid) list-ids)))

  (-ordered-index-handles [_ db tid _ list-ids start-id]
    (u/union-index-handles
     (mapv #(ordered-index-handles db tid % start-id) list-ids)))

  (-index-handles [_ db tid _ list-ids]
    (u/per-value-index-handles (partial index-handles db tid) list-ids))

  (-index-handles [_ db tid _ list-ids start-id]
    (u/per-value-index-handles db tid (partial index-handles db tid) list-ids
                               start-id))

  (-supports-ordered-compartment-index-handles [_ _ _]
    false)

  (-ordered-compartment-index-handles [_ _ _ _ _ _]
    (ba/unsupported))

  (-ordered-compartment-index-handles [_ _ _ _ _ _ _]
    (ba/unsupported))

  (-postprocess-matches [_ _ _ _ _])

  (-index-values [_ _ _]
    []))

(defmethod special/special-search-param "_list"
  [_ _]
  (->SearchParamList "_list" "special" "_list"))
