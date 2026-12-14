(ns blaze.db.impl.search-param.has
  "https://www.hl7.org/fhir/search.html#has"
  (:require
   [blaze.anomaly :as ba :refer [when-ok]]
   [blaze.byte-string :as bs]
   [blaze.coll.core :as coll]
   [blaze.db.impl.codec :as codec]
   [blaze.db.impl.index.index-handle :as ih]
   [blaze.db.impl.index.resource-search-param-value :as r-sp-v]
   [blaze.db.impl.protocols :as p]
   [blaze.db.impl.search-param.special :as special]
   [blaze.db.impl.search-param.util :as u]
   [blaze.fhir.spec]
   [clojure.string :as str])
  (:import
   [blaze.db.impl.index ResourceHandle]
   [com.github.benmanes.caffeine.cache Cache Caffeine]
   [java.util.concurrent TimeUnit]))

(set! *warn-on-reflection* true)

(defn- split-modifier [modifier]
  (if modifier
    (let [[type chain-code code] (str/split modifier #":")]
      (cond
        (str/blank? type)
        (ba/incorrect "Missing type.")

        (str/blank? chain-code)
        (ba/incorrect "Missing chaining search param.")

        (str/blank? code)
        (ba/incorrect "Missing search param.")

        :else
        [type chain-code code]))
    (ba/incorrect "Missing modifier.")))

(defn- search-param-not-found-msg [code type]
  (format "The search-param with code `%s` and type `%s` was not found."
          code type))

(defn- resolve-search-param [index type code]
  (if-let [search-param (get-in index [type code])]
    search-param
    (ba/not-found (search-param-not-found-msg code type))))

(defn- resolve-resource-handles
  "Resolves a coll of resource handles of resources of type `tid`, referenced in
  the resource with `resource-handle` by `search-param`.

  Example:
   * `search-param`    - Encounter.subject
   * `tid`             - Patient
   * `resource-handle` - an Encounter
   * result            - a coll with one Patient"
  {:arglists '([db search-param tid resource-handle])}
  [{:keys [snapshot] :as db} {:keys [c-hash]} tid resource-handle]
  (coll/eduction
   (u/reference-resource-handle-mapper db)
   (let [tid-byte-string (codec/tid-byte-string tid)
         {:keys [tid id hash-prefix]} resource-handle]
     (r-sp-v/prefix-keys snapshot tid id hash-prefix
                         c-hash (bs/size tid-byte-string) tid-byte-string))))

(defn- drop-lesser-ids [start-id]
  (drop-while #(neg? (let [^String id (:id %)] (.compareTo id start-id)))))

(defn- resource-handles*
  [db tid [search-param chain-search-param join-tid value]]
  (into
   (sorted-set-by ResourceHandle/ID_CMP)
   (comp (u/resource-handle-xf db join-tid)
         (mapcat (partial resolve-resource-handles db chain-search-param tid)))
   (p/-index-handles search-param db join-tid nil [value])))

;; TODO: make this cache public and configurable?
(def ^:private ^Cache resource-handles-cache
  (-> (Caffeine/newBuilder)
      (.maximumSize 100)
      (.expireAfterAccess 1 TimeUnit/MINUTES)
      (.build)))

(defn- resource-handles
  "Returns a sorted set of resource handles of resources of type `tid`,
  referenced from resources of the type `join-tid` by `chain-search-param` that
  have `value` according to `search-param`."
  {:arglists '([db tid [search-param chain-search-param join-tid value]])}
  [{:keys [t] :as db} tid
   [{:keys [c-hash]} {chain-c-hash :c-hash} join-tid value :as data]]
  (let [key [t tid join-tid chain-c-hash c-hash value]]
    (.get resource-handles-cache key (fn [_] (resource-handles* db tid data)))))

(defn- matches?
  [db {:keys [tid] :as resource-handle} values]
  (some #(contains? (resource-handles db tid %) resource-handle) values))

(defn- index-handles
  "Returns a reducible collection of index handles of resources of type `tid`
  referenced by resources matching `compiled-value`, ordered by id, starting
  with `start-id` (optional)."
  ([db tid compiled-value]
   (coll/eduction
    (map ih/from-resource-handle)
    (resource-handles db tid compiled-value)))
  ([db tid compiled-value start-id]
   (coll/eduction
    (comp (drop-lesser-ids start-id)
          (map ih/from-resource-handle))
    (resource-handles db tid compiled-value))))

(defrecord SearchParamHas [index name type code]
  p/SearchParam
  (-validate-modifier [_ _])

  (-compile-value [_ modifier value]
    (when-ok [[type chain-code code] (split-modifier modifier)
              search-param (resolve-search-param index type code)
              chain-search-param (resolve-search-param index type chain-code)
              cv (p/-compile-value search-param nil value)]
      [search-param chain-search-param (codec/tid type) cv]))

  (-compile-values [search-param modifier values]
    (u/compile-distinct-values search-param modifier values))

  (-estimated-scan-size [_ _ _ _ _]
    (ba/unsupported))

  (-supports-ordered-index-handles [_ _ _ _ _]
    false)

  (-ordered-index-handles [_ _ _ _ _]
    (ba/unsupported))

  (-ordered-index-handles [_ _ _ _ _ _]
    (ba/unsupported))

  (-index-handles [_ db tid _ compiled-values]
    (u/per-value-index-handles (partial index-handles db tid) compiled-values))

  (-index-handles [_ db tid _ compiled-values start-id]
    (u/per-value-index-handles db tid (partial index-handles db tid)
                               compiled-values start-id))

  (-supports-ordered-compartment-index-handles [_ _ _]
    false)

  (-ordered-compartment-index-handles [_ _ _ _ _ _]
    (ba/unsupported))

  (-ordered-compartment-index-handles [_ _ _ _ _ _ _]
    (ba/unsupported))

  (-matcher [_ db _ compiled-values]
    (filter #(matches? db % compiled-values)))

  (-single-version-id-matcher [search-param db tid modifier compiled-values]
    (u/single-version-id-matcher search-param db tid modifier compiled-values))

  (-postprocess-matches [_ _ _ _ _])

  (-index-values [_ _ _]
    []))

(defmethod special/special-search-param "_has"
  [{:keys [index]} _]
  (->SearchParamHas index "_has" "special" "_has"))
