(ns blaze.db.impl.search-param
  (:refer-clojure :exclude [str])
  (:require
   [blaze.anomaly :as ba :refer [when-ok]]
   [blaze.coll.core :as coll]
   [blaze.db.impl.codec :as codec]
   [blaze.db.impl.index.compartment.search-param-value-resource :as c-sp-vr]
   [blaze.db.impl.index.resource-search-param-value :as r-sp-v]
   [blaze.db.impl.index.search-param-value-resource :as sp-vr]
   [blaze.db.impl.protocols :as p]
   [blaze.db.impl.search-param.composite]
   [blaze.db.impl.search-param.date]
   [blaze.db.impl.search-param.has]
   [blaze.db.impl.search-param.list]
   [blaze.db.impl.search-param.near]
   [blaze.db.impl.search-param.number]
   [blaze.db.impl.search-param.quantity]
   [blaze.db.impl.search-param.string]
   [blaze.db.impl.search-param.token]
   [blaze.db.impl.search-param.util :as u]
   [blaze.fhir-path :as fhir-path]
   [blaze.fhir.spec.references :as fsr]
   [blaze.util :refer [str]]
   [cognitect.anomalies :as anom]))

(defn validate-modifier
  "Validate that `modifier` is known and implemented for `search-param`.

  Returns an anomaly on errors."
  [search-param modifier]
  (p/-validate-modifier search-param modifier))

(defn- compile-error-msg [msg {:keys [code]} modifier]
  (format "Error in search parameter `%s`: %s" (cond-> code modifier (str ":" modifier)) msg))

(defn compile-values
  "Compiles `values` according to `search-param`.

  Returns a vector of compiled values without duplicates, in the order of
  their first occurrence, or an anomaly. Different values can compile to the
  same value. The message of the anomaly names the search param as sent by the
  client, including its modifier."
  [search-param modifier values]
  (let [compiled-values (transduce
                         (comp (map #(p/-compile-value search-param modifier %))
                               (halt-when ba/anomaly?)
                               (u/distinct (count values)))
                         conj values)]
    (cond-> compiled-values
      (::anom/message compiled-values)
      (update ::anom/message compile-error-msg search-param modifier))))

(defn estimated-scan-size
  "Returns a relative estimation of the amount of work to do while scanning the
  index of `search-param` with `compiled-values` under `tid`.

  The metric is relative and unitless. It can be only used to compare the amount
  of scan work between different search params.

  Returns an anomaly on errors."
  [search-param db tid modifier compiled-values]
  (transduce
   (comp (map #(p/-estimated-scan-size search-param db tid modifier %))
         (halt-when ba/anomaly?))
   + compiled-values))

(defn index-handles
  "Returns a reducible collection of index handles from `db` of type
  with `tid` that satisfy at least one of the `compiled-values` at
  `search-param` with `modifier`, starting with `start-id` (optional).

  Each version is held by at most one index handle. The index handles are not
  ordered by id.

  Search params that postprocess their matches can also return index handles
  that don't satisfy the `compiled-values`, which their postprocessing
  removes."
  ([search-param db tid modifier compiled-values]
   (p/-index-handles search-param db tid modifier compiled-values))
  ([search-param db tid modifier compiled-values start-id]
   (p/-index-handles search-param db tid modifier compiled-values start-id)))

(defn sorted-index-handles
  "Returns a reducible collection of index handles sorted by `search-param` in
  `direction`, starting with `start-id` (optional).

  The `start-id` is only a performance hint. Search params are allowed to return
  all index handles, even if a `start-id` is supplied.

  The index handles are not distinct and not ordered by id."
  ([search-param db tid direction]
   (p/-sorted-index-handles search-param db tid direction))
  ([search-param db tid direction start-id]
   (p/-sorted-index-handles search-param db tid direction start-id)))

(defn ordered-index-handles
  "Returns a cursor collection of index handles from `db` of type with `tid` that
  satisfy at least one of the `compiled-values` at `search-param` with
  `modifier`, starting with `start-id` (optional).

  The index handles are distinct and ordered by id."
  ([search-param db tid modifier compiled-values]
   (p/-ordered-index-handles search-param db tid modifier compiled-values))
  ([search-param db tid modifier compiled-values start-id]
   (p/-ordered-index-handles search-param db tid modifier compiled-values start-id)))

(defn ordered-compartment-index-handles
  "Returns a cursor collection of index handles from `db` in `compartment` of type
  with `tid` that satisfy at least one of the `compiled-values` at
  `search-param`.

  The index handles are distinct and ordered by id."
  ([search-param db compartment tid modifier compiled-values]
   (p/-ordered-compartment-index-handles
    search-param db compartment tid modifier compiled-values))
  ([search-param db compartment tid modifier compiled-values start-id]
   (p/-ordered-compartment-index-handles
    search-param db compartment tid modifier compiled-values start-id)))

(defn matcher
  "Returns a stateful transducer that filters resource handles depending on
  having one of `compiled-values` for `search-param` with `modifier`."
  [search-param db modifier compiled-values]
  (p/-matcher search-param db modifier compiled-values))

(defn single-version-id-matcher
  "Returns a stateful transducer that filters single-version-ids depending on
  having one of `compiled-values` for `search-param` with `modifier`."
  [search-param db tid modifier compiled-values]
  (p/-single-version-id-matcher search-param db tid modifier compiled-values))

(def ^:private stub-resolver
  "A resolver which only returns a resource stub with type and id from the local
  reference itself."
  (reify
    fhir-path/Resolver
    (-resolve [_ uri]
      (when-let [[type id] (some-> uri fsr/split-literal-ref)]
        {:fhir/type (keyword "fhir" type)
         :id id}))))

(defn compartment-ids
  "Returns reducible collection of all ids of compartments `resource` is part-of
  according to `search-param`."
  [search-param resource]
  (p/-compartment-ids search-param stub-resolver resource))

(defn c-hash-w-modifier [c-hash code modifier]
  (if modifier
    (codec/c-hash (str code ":" modifier))
    c-hash))

(defn index-entries
  "Returns reducible collection of index entries of `resource` with `hash` for
  `search-param` or an anomaly in case of errors."
  {:arglists '([search-param linked-compartments hash resource])}
  [{:keys [code c-hash] :as search-param} linked-compartments hash resource]
  (when-ok [triples (p/-index-values search-param stub-resolver resource)]
    (let [{:fhir/keys [type] :keys [id]} resource
          tid (codec/tid (name type))
          linked-compartments
          (mapv
           (fn [[code comp-id]]
             [(codec/c-hash code) comp-id])
           linked-compartments)]
      (coll/eduction
       (mapcat
        (fn index-entry [[modifier value include-in-compartments?]]
          (let [c-hash (c-hash-w-modifier c-hash code modifier)]
            (transduce
             (keep
              (fn index-compartment-entry [compartment]
                (when include-in-compartments?
                  (c-sp-vr/index-entry
                   compartment
                   c-hash
                   tid
                   value
                   id
                   hash))))
             conj
             [(sp-vr/index-entry c-hash tid value id hash)
              (r-sp-v/index-entry tid id hash c-hash value)]
             linked-compartments))))
       triples))))
