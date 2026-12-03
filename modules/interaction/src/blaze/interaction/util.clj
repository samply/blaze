(ns blaze.interaction.util
  (:refer-clojure :exclude [str])
  (:require
   [blaze.anomaly :as ba :refer [when-ok]]
   [blaze.db.api :as d]
   [blaze.db.spec]
   [blaze.fhir.hash :as hash]
   [blaze.fhir.search-clauses :as fsc]
   [blaze.fhir.spec.type :as type]
   [blaze.handler.fhir.util :as fhir-util]
   [blaze.handler.util :as handler-util]
   [blaze.util :as u :refer [str]]
   [clojure.spec.alpha :as s]
   [clojure.string :as str]
   [ring.util.codec :as ring-codec]
   [ring.util.response :as ring]))

(defn etag->t [etag]
  (let [[_ t] (re-find #"W/\"(\d+)\"" etag)]
    (some-> t parse-long)))

(defn conditional-clauses
  "Returns the search clauses of `query-string` as used in conditional
  interactions or nil if `query-string` is blank."
  [query-string]
  (when-not (str/blank? query-string)
    (-> query-string ring-codec/form-decode-map fsc/search-clauses)))

(defn vid->t
  "Returns the t of the version id `vid` or nil if `vid` can't denote a
  version."
  [vid]
  (when-let [t (fhir-util/parse-nat-long vid)]
    (when (s/valid? :blaze.db/t t)
      t)))

(defn- prep-if-none-match [if-none-match]
  (if (= "*" if-none-match)
    :any
    (etag->t if-none-match)))

(defn- parse-if-match [if-match]
  (keep etag->t (str/split if-match #",")))

(defn- precondition-failed-msg [{:fhir/keys [type] :keys [id]} if-match]
  (if (str/blank? if-match)
    (format "Empty precondition failed on `%s/%s`." (name type) id)
    (format "Precondition `%s` failed on `%s/%s`." if-match (name type) id)))

(defn- update-tx-op-no-preconditions
  [db {:fhir/keys [type] :keys [id] :as resource}]
  (if-let [resource-handle (d/resource-handle db (name type) id)]
    (let [new-hash (hash/generate resource)]
      (if (= (:hash resource-handle) new-hash)
        [:keep (name type) id new-hash]
        [:put resource]))
    [:put resource]))

(defn- update-tx-op-if-match
  [db {:fhir/keys [type] :keys [id] :as resource} if-match ts]
  (if-let [resource-handle (d/resource-handle db (name type) id)]
    (let [new-hash (hash/generate resource)]
      (if (= (:hash resource-handle) new-hash)
        (let [t (:t resource-handle)]
          (cond
            (some #{t} ts)
            [:keep (name type) id new-hash (filterv (partial <= t) ts)]
            (every? (partial > t) ts)
            (ba/conflict (precondition-failed-msg resource if-match)
                         :http/status 412)
            :else
            [:put resource (into [:if-match] (filter (partial < t) ts))]))
        [:put resource (into [:if-match] ts)]))
    [:put resource (into [:if-match] ts)]))

(defn update-tx-op
  "Returns either a put or a keep tx-op with `resource` and possible
  preconditions from `if-match` and `if-none-match` or an anomaly."
  [db resource if-match if-none-match]
  (let [parsed-if-match (some-> if-match parse-if-match)
        if-none-match (some-> if-none-match prep-if-none-match)]
    (cond
      (and (some? parsed-if-match) (empty? parsed-if-match))
      (ba/conflict (precondition-failed-msg resource if-match)
                   :http/status 412)
      parsed-if-match (update-tx-op-if-match db resource if-match parsed-if-match)
      if-none-match [:put resource [:if-none-match if-none-match]]
      :else (update-tx-op-no-preconditions db resource))))

(defn strip-meta
  "Strips :versionId :lastUpdated from :meta of `resource`."
  {:arglists '([resource])}
  [{:keys [meta] :as resource}]
  (let [meta (into {} (keep (fn [[k v]] (when (and v (not (#{:versionId :lastUpdated} k))) [k v]))) meta)]
    (if (empty? meta)
      (dissoc resource :meta)
      (assoc resource :meta (type/meta meta)))))

(defn keep?
  "Determines whether `tx-op` is a keep operator."
  {:arglists '([tx-op])}
  [[op]]
  (identical? :keep op))

(defn summary-mode
  "Returns the summary mode out of `modes` requested by the `_summary` query
  param or nil if none is requested.

  Returns nil for `false` as well, because it asks for the complete resource,
  which is what a missing summary mode already means.

  Returns an unsupported anomaly if `handling` is strict and none of the given
  values is one of `modes` or `false`."
  {:arglists '([modes handling query-params])}
  [modes handling {summary "_summary"}]
  (let [values (u/to-seq summary)]
    (if (and (identical? :blaze.preference.handling/strict handling)
             (seq values)
             (not-any? (conj modes "false") values))
      (ba/unsupported (str "Unsupported _summary search param with value(s): " (str/join ", " values)))
      (some modes values))))

(def ^:private read-summary-modes
  "The `_summary` values that select a summary mode in the read and vread
  interactions. The value `count` is reserved for search."
  #{"true"})

(defn read-variant
  "Returns the content variant requested by the `_summary` query param in
  `query-params` in the read and vread interactions or an unsupported anomaly
  in case of an unsupported value with strict `handling`."
  [handling query-params]
  (when-ok [mode (summary-mode read-summary-modes handling query-params)]
    (if mode :summary :complete)))

(defn response [resource]
  (let [{:blaze.db/keys [tx]} (meta resource)]
    (-> (ring/response resource)
        (ring/header "Last-Modified" (fhir-util/last-modified tx))
        (ring/header "ETag" (fhir-util/etag tx)))))

(defn read-response
  "Returns the response of the read or vread of `resource`, listing the
  `handling` preference, which the check of the `_summary` query param
  evaluates, as applied."
  [handling resource]
  (cond-> (response resource)
    handling (handler-util/append-applied-preference handling)))

(defn- resource-type-mismatch-msg [type body]
  (format "Resource type `%s` doesn't match the endpoint type `%s`."
          (-> body :fhir/type name) type))

(defn resource-type-mismatch-anom [type body]
  (ba/incorrect
   (resource-type-mismatch-msg type body)
   :fhir/issue "invariant"
   :fhir/operation-outcome "MSG_RESOURCE_TYPE_MISMATCH"))
