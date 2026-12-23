(ns blaze.handler.fhir.util
  "Utilities for FHIR interactions."
  (:refer-clojure :exclude [str])
  (:require
   [blaze.anomaly :as ba :refer [if-ok when-ok]]
   [blaze.async.comp :as ac]
   [blaze.db.api :as d]
   [blaze.fhir.canonical :as canonical]
   [blaze.fhir.spec :as fhir-spec]
   [blaze.fhir.spec.references :as fsr]
   [blaze.fhir.spec.type :as type]
   [blaze.fhir.spec.type.system :as system]
   [blaze.fhir.util :as fu]
   [blaze.handler.util :as handler-util]
   [blaze.util :as u :refer [str]]
   [clojure.spec.alpha :as s]
   [clojure.string :as str]
   [cognitect.anomalies :as anom]
   [reitit.core :as reitit]
   [reitit.ring])
  (:import
   [java.time Instant OffsetDateTime ZoneId]
   [java.time.format DateTimeFormatter DateTimeParseException]
   [java.util Locale]))

(set! *warn-on-reflection* true)

(defn parse-nat-long [s]
  (when-let [n (parse-long s)]
    (when-not (neg? n)
      n)))

(defn t
  "Returns the t (optional) of the database which should be stay stable.

  Tries to read the t from the paging param `__t` and returns the first valid
  one if there is any."
  {:arglists '([paging-params])}
  [{v "__t"}]
  (some parse-nat-long (u/to-seq v)))

(def ^:private ^:const default-page-size 50)
(def ^:private ^:const max-page-size 10000)

(defn page-size
  "Returns the page size taken from a possible `_count` query param.

  Returns the value from the first valid `_count` query param or `default`
  (defaults to 50). Limits value at `max` (defaults to 10000)."
  {:arglists
   '([query-params]
     [query-params max default])}
  ([query-params]
   (page-size query-params max-page-size default-page-size))
  ([{v "_count"} max default]
   (or (some #(some-> (parse-nat-long %) (min max)) (u/to-seq v)) default)))

(defn page-offset
  "Returns the page offset taken from a possible `__page-offset` paging param.

  Returns the value from the first valid `__page-offset` paging param or the
  default value of 0."
  {:arglists '([paging-params])}
  [{v "__page-offset"}]
  (or (some parse-nat-long (u/to-seq v)) 0))

(defn page-type
  "Returns the value of the first valid `__page-type` paging param or nil
  otherwise.

  Values have to be valid FHIR resource type names."
  {:arglists '([paging-params])}
  [{v "__page-type"}]
  (some #(when (s/valid? :fhir.resource/type %) %) (u/to-seq v)))

(defn page-id
  "Returns the value of the first valid `__page-id` paging param or nil
  otherwise.

  Values have to be valid FHIR ids."
  {:arglists '([paging-params])}
  [{v "__page-id"}]
  (some #(when (s/valid? :blaze.resource/id %) %) (u/to-seq v)))

(defn- page-id-stack-entry?
  "An entry is either an empty string (representing the first page which has no
  start-id), a FHIR id (type-level search) or a type qualified FHIR id in the
  form `Type/id` (system-level search)."
  [entry]
  (or (= "" entry)
      (s/valid? :blaze.resource/id entry)
      (fsr/split-literal-ref entry)))

(defn page-id-stack
  "Returns the value of the `__page-id-stack` paging param as a vector of the
  start-ids of the ancestor pages, oldest first.

  An empty string represents the first page (which has no start-id). In the
  system-level search, the start-ids are qualified with the resource type in
  the form `Type/id`. The param is only set internally inside encrypted page
  ids. Returns an empty vector if absent or if any entry is invalid."
  {:arglists '([paging-params])}
  [{v "__page-id-stack"}]
  (let [stack (vec (u/to-seq v))]
    (if (every? page-id-stack-entry? stack)
      stack
      [])))

(defn summary
  "Returns either :complete or :summary based on the `_summary` query param."
  {:arglists '([query-params])}
  [{summary "_summary"}]
  (or (first (keep {"true" :summary} (u/to-seq summary))) :complete))

(defn elements
  "Returns a vector of keywords created from the comma separated values of 
   all `_elements` query params."
  {:arglists '([query-params])}
  [{v "_elements"}]
  (into [] (comp (mapcat #(str/split % #"\s*,\s*")) (remove str/blank?) (map keyword)) (u/to-seq v)))

(defn since
  "Tries to parse a valid instant out of the `_since` query param.

  Returns nil on absent or invalid instant."
  {:arglists '([query-params])}
  [{v "_since"}]
  (some
   #(try
      (Instant/from (OffsetDateTime/parse %))
      (catch DateTimeParseException _))
   (u/to-seq v)))

(defn- incorrect-date-msg [name value]
  (format "The value `%s` of the query param `%s` is no valid date." value name))

(defn date
  "Returns the value of the query param with `name` parsed as FHIR date or nil
  if not found.

  Returns an anomaly if the query param is available but can't be converted to a
  FHIR date."
  {:arglists '([query-params name])}
  [query-params name]
  (when-let [value (get query-params name)]
    (let [date (system/parse-date value)]
      (if (ba/anomaly? date)
        (ba/incorrect (incorrect-date-msg name value))
        date))))

(defn type-url
  "Returns the URL of a resource type like `[base]/[type]`."
  [{:blaze/keys [base-url] ::reitit/keys [router]} type]
  (let [{:keys [path]} (reitit/match-by-name router (keyword type "type"))]
    (str base-url path)))

(defn instance-url
  "Returns the URL of an instance (resource) like `[base]/[type]/[id]`."
  [context type id]
  ;; URLs are built by hand here, because ids do not need to be URL encoded
  ;; and the URL encoding in reitit is slow: https://github.com/metosin/reitit/issues/477
  (str (type-url context type) "/" id))

(defn versioned-instance-url
  "Returns the URL of a versioned instance (resource) like
  `[base]/[type]/[id]/_history/[vid]`."
  [context type id vid]
  ;; URLs are built by hand here, because ids do not need to be URL encoded
  ;; and the URL encoding in reitit is slow: https://github.com/metosin/reitit/issues/477
  (str (instance-url context type id) "/_history/" vid))

(def ^:private ^DateTimeFormatter http-date-formatter
  "Formatter for HTTP dates like `Thu, 01 Jan 1970 00:00:00 GMT`.

  In contrast to DateTimeFormatter/RFC_1123_DATE_TIME, the day always has two
  digits, as HTTP requires."
  (-> (DateTimeFormatter/ofPattern "EEE, dd MMM yyyy HH:mm:ss 'GMT'" Locale/ENGLISH)
      (.withZone (ZoneId/of "GMT"))))

(defn last-modified
  "Returns the instant of `tx` formatted suitable for the Last-Modified HTTP
  header."
  {:arglists '([tx])}
  [{:blaze.db.tx/keys [instant]}]
  (.format http-date-formatter instant))

(defn etag
  "Returns the t of `tx` formatted as ETag."
  {:arglists '([tx])}
  [{:blaze.db/keys [t]}]
  (str "W/\"" t "\""))

(defn- etag->tag [etag]
  (let [start (min (if (str/starts-with? etag "W/") 3 1) (count etag))]
    (subs etag start (max start (dec (count etag))))))

(defn if-none-match->tags
  "Converts an If-None-Match header `value` into a set of tags.

  Example: \"W/\\\"foo\\\", \\\"bar\\\"\" -> #{\"foo\" \"bar\"}"
  [value]
  (into #{} (map etag->tag) (some-> value (str/split #"\s*,\s*"))))

(defn- deleted-anom [db {:fhir/keys [type] :keys [id t]}]
  (let [tx (d/tx db t)]
    (ba/not-found
     (format "Resource `%s/%s` was deleted." (name type) id)
     :http/status 410
     :http/headers
     [["Last-Modified" (last-modified tx)]
      ["ETag" (etag tx)]]
     :fhir/issue "deleted")))

(defn resource-handle [db type id]
  (if-let [handle (d/resource-handle db type id)]
    (if (d/deleted? handle)
      (deleted-anom db handle)
      handle)
    (ba/not-found (format "Resource `%s/%s` was not found." type id))))

(defn- pull* [db resource-handle variant]
  (-> (d/pull db resource-handle variant)
      (ac/exceptionally
       #(assoc % ::anom/category ::anom/fault :fhir/issue "incomplete"))))

(defn pull
  "Returns a CompletableFuture that will complete with the resource with `type`
  and `id` if not deleted in `db` or complete exceptionally.

  Returns a not-found anomaly if the resource was not found or is deleted. In
  case it is deleted, sets :http/status to 410 and :http/headers Last-Modified
  and ETag to appropriate values."
  ([db type id]
   (pull db type id :complete))
  ([db type id variant]
   (if-ok [resource-handle (resource-handle db type id)]
     (pull* db resource-handle variant)
     ac/completed-future)))

(defn- historic-resource-handle-not-found-anom [type id t]
  (ba/not-found
   (format "Resource `%s/%s` with version `%d` was not found." type id t)))

(defn- deleted-version-msg [{:fhir/keys [type] :keys [id t]}]
  (format "Resource `%s/%s` was deleted in version `%d`." (name type) id t))

(defn- deleted-version-anom [db handle]
  (assoc (deleted-anom db handle) ::anom/message (deleted-version-msg handle)))

(defn- existing-historic-resource-handle
  "Returns the resource handle of the version with `t` of the resource with
  `type` and `id` in `db`, or a not-found anomaly if that version doesn't exist
  or is a deletion."
  [db type id t]
  (if-let [handle (d/historic-resource-handle db type id t)]
    (if (identical? :delete (:op handle))
      (deleted-version-anom db handle)
      handle)
    (historic-resource-handle-not-found-anom type id t)))

(defn pull-historic
  "Returns a CompletableFuture that will complete with the resource with `type`,
  `id` and `t` (version) if not deleted in `db` or complete exceptionally.

  Returns a not-found anomaly if the resource was not found or is deleted. In
  case it is deleted, sets :http/status to 410 and :http/headers Last-Modified
  and ETag to appropriate values."
  ([db type id t]
   (pull-historic db type id t :complete))
  ([db type id t variant]
   (if-ok [resource-handle (existing-historic-resource-handle db type id t)]
     (pull* db resource-handle variant)
     ac/completed-future)))

(def ^:private return-preference-url
  (canonical/url "StructureDefinition/return-preference"))

(def ^:private return-preference-pred
  #(when (canonical/matches? return-preference-url (:url %))
     (keyword "blaze.preference" (-> % :value :value))))

(defn- find-return-preference [{extensions :extension}]
  (some return-preference-pred extensions))

(defn- request-method
  "Returns the Ring request method of the FHIR request `method`."
  [method]
  (keyword (str/lower-case method)))

(defn- base-path
  "Returns the path all routes of `router` are prefixed with."
  [router]
  (:path (reitit/options router)))

(defn- batch-request
  {:arglists '([context router bundle-entry])}
  [{:blaze/keys [base-url db cancelled?]
    return-preference :blaze.preference/return}
   router
   {{:keys [method url]
     {if-none-match :value} :ifNoneMatch
     {if-match :value} :ifMatch
     {if-none-exist :value} :ifNoneExist
     :as request}
    :request :keys [resource]}]
  (let [[url query-string] (str/split (:value url) #"\?")
        method (request-method (:value method))
        return-preference (or (find-return-preference request)
                              return-preference
                              (when (#{:post :put} method)
                                :blaze.preference.return/minimal))]
    (cond->
     {:uri (str (base-path router) "/" url)
      :request-method method
      :blaze/base-url base-url}

      query-string
      (assoc :query-string query-string)

      return-preference
      (assoc-in [:headers "prefer"] (str "return=" (name return-preference)))

      if-none-match
      (assoc-in [:headers "if-none-match"] if-none-match)

      if-match
      (assoc-in [:headers "if-match"] if-match)

      if-none-exist
      (assoc-in [:headers "if-none-exist"] if-none-exist)

      resource
      (assoc :body resource)

      db
      (assoc :blaze/db db)

      cancelled?
      (assoc :blaze/cancelled? cancelled?))))

(defn- convert-http-date
  "Converts string `s` representing an HTTP date into a FHIR instant."
  [s]
  (type/instant (OffsetDateTime/from (.parse DateTimeFormatter/RFC_1123_DATE_TIME s))))

(defn- bundle-response
  {:arglists '([ring-response])}
  [{:keys [status body]
    {etag "ETag"
     last-modified "Last-Modified"
     location "Location"}
    :headers}]
  (cond->
   {:fhir/type :fhir.Bundle/entry
    :response
    (cond->
     {:fhir/type :fhir.Bundle.entry/response
      :status (type/string (str status))}

      location
      (assoc :location (type/uri location))

      etag
      (assoc :etag (type/string etag))

      last-modified
      (assoc :lastModified (convert-http-date last-modified)))}

    body
    (assoc :resource body)))

(defn- response-entry [response]
  {:fhir/type :fhir.Bundle/entry :response response})

(defn- with-entry-location* [issues idx]
  (mapv #(assoc % :expression [(type/string (format "Bundle.entry[%d]" idx))]) issues))

(defn- with-entry-location [outcome idx]
  (update outcome :issue with-entry-location* idx))

(defn- bundle-error-response [idx]
  (comp
   response-entry
   (fn [error]
     (-> (handler-util/bundle-error-response error)
         (update :outcome with-entry-location idx)))))

(def ^:private type-part "[A-Z](?:[A-Za-z0-9_]){0,254}")
(def ^:private id-chars "A-Za-z0-9-.")
(def ^:private id-max-length 64)
(def ^:private id-part (format "[%s]{1,%d}" id-chars id-max-length))

(def ^:private type-pattern
  (re-pattern type-part))

(def ^:private type-query-params-pattern
  (re-pattern (format "(%s)(?:\\?(.*))?" type-part)))

(def ^:private id-chars-pattern
  (re-pattern (format "[%s]+" id-chars)))

(def ^:private id-pattern
  (re-pattern id-part))

(defn match-type-query-params
  "Tries to parse a `type` and `query-params` from `url`. Returns a tuple with
  `type` and `query-params` (optional nil) if successful. Otherwise nil."
  [url]
  (next (re-matches type-query-params-pattern url)))

(defn- too-long-id-anom [label id url]
  (ba/incorrect
   (format "The %s `%s` in URL `%s` is too long. A FHIR id has to be %d characters at most but is %d characters long."
           label id url id-max-length (count id))
   :fhir/issue "value"
   :fhir/operation-outcome "MSG_ID_TOO_LONG"))

(defn- invalid-id-anom [label id url]
  (ba/incorrect
   (format "The %s `%s` in URL `%s` is invalid. A FHIR id has to match the regular expression `%s`."
           label id url id-part)
   :fhir/issue "value"
   :fhir/operation-outcome "MSG_ID_INVALID"))

(defn- id-anom
  "Returns an anomaly naming `id` with `label` if it isn't a valid FHIR id.

  Distinguishes between an id that is too long and an id containing invalid
  characters."
  [label id url]
  (cond
    (re-matches id-pattern id) nil
    (re-matches id-chars-pattern id) (too-long-id-anom label id url)
    :else (invalid-id-anom label id url)))

(defn- path-params-anom
  "Returns an anomaly if the id or the version id of the matched route
  `path-params` isn't a valid FHIR id."
  [{:keys [id vid]} url]
  (or (when id (id-anom "id" id url))
      (when vid (id-anom "version id" vid url))))

(defn- match-route
  "Matches the bundle entry request `url` against the routes of `router`, which
  are prefixed by the router's base path."
  [router url]
  (reitit/match-by-path router (str (base-path router) "/" url)))

(defn- missing-request-anom [idx]
  (ba/incorrect
   "Missing request."
   :fhir/issue "value"
   :fhir.issue/expression (format "Bundle.entry[%d]" idx)))

(defn- missing-request-url-anom [idx]
  (ba/incorrect
   "Missing request URL."
   :fhir/issue "value"
   :fhir.issue/expression (format "Bundle.entry[%d].request" idx)))

(defn- missing-request-method-anom [idx]
  (ba/incorrect
   "Missing request method."
   :fhir/issue "value"
   :fhir.issue/expression (format "Bundle.entry[%d].request" idx)))

(defn- unknown-request-method-anom [method idx]
  (ba/incorrect
   (format "Unknown request method `%s`." method)
   :fhir/issue "value"
   :fhir.issue/expression (format "Bundle.entry[%d].request.method" idx)))

(defn- unsupported-request-method-anom [method idx]
  (ba/unsupported
   (format "Unsupported request method `%s`." method)
   :fhir/issue "not-supported"
   :fhir.issue/expression (format "Bundle.entry[%d].request.method" idx)))

(defn- missing-request-url-type-anom [url idx]
  (ba/incorrect
   (format "Can't parse type from request URL `%s`." url)
   :fhir/issue "value"
   :fhir.issue/expression (format "Bundle.entry[%d].request.url" idx)))

(defn- unknown-request-url-type-anom [type url idx]
  (ba/incorrect
   (format "Unknown type `%s` in bundle entry request URL `%s`." type url)
   :fhir/issue "value"
   :fhir.issue/expression (format "Bundle.entry[%d].request.url" idx)))

(defn- method-not-allowed-anom [method url idx]
  (assoc (handler-util/method-not-allowed-anom method url)
         :fhir.issue/expression (format "Bundle.entry[%d].request.method" idx)))

(defn- unknown-request-url-anom [url idx]
  (ba/not-found
   (format "Unknown request URL `%s`." url)
   :fhir/issue "not-found"
   :fhir.issue/expression (format "Bundle.entry[%d].request.url" idx)))

(defn- missing-resource-type-anom [idx]
  (ba/incorrect
   "Missing resource type."
   :fhir/issue "required"
   :fhir.issue/expression (format "Bundle.entry[%d].resource" idx)))

(defn- type-mismatch-anom [resource url idx]
  (ba/incorrect
   (format "Type mismatch between resource type `%s` and URL `%s`."
           (-> resource :fhir/type name) url)
   :fhir/issue "invariant"
   :fhir.issue/expression
   [(format "Bundle.entry[%d].request.url" idx)
    (format "Bundle.entry[%d].resource.resourceType" idx)]
   :fhir/operation-outcome "MSG_RESOURCE_TYPE_MISMATCH"))

(defn- url-anom [anom idx]
  (assoc anom :fhir.issue/expression (format "Bundle.entry[%d].request.url" idx)))

(defn- missing-resource-id-anom [idx]
  (ba/incorrect
   "Resource id is missing."
   :fhir/issue "required"
   :fhir.issue/expression (format "Bundle.entry[%d].resource.id" idx)
   :fhir/operation-outcome "MSG_RESOURCE_ID_MISSING"))

(defn- subsetted-anom [idx]
  (ba/incorrect
   "Resources with tag SUBSETTED may be incomplete and so can't be used in updates."
   :fhir/issue "processing"
   :fhir.issue/expression (format "Bundle.entry[%d].resource" idx)))

(defn- id-mismatch-anom [resource url idx]
  (ba/incorrect
   (format "Id mismatch between resource id `%s` and URL `%s`."
           (:id resource) url)
   :fhir/issue "invariant"
   :fhir.issue/expression
   [(format "Bundle.entry[%d].request.url" idx)
    (format "Bundle.entry[%d].resource.id" idx)]
   :fhir/operation-outcome "MSG_RESOURCE_ID_MISMATCH"))

(defn- with-request-url
  "Returns `entry` with its request URL set to `url`. Returns `entry` itself if
  its request URL is already `url`, so that unchanged entries aren't copied."
  [entry url]
  (cond-> entry
    (not= url (-> entry :request :url :value))
    (assoc-in [:request :url :value] url)))

(defn- expected-resource-type
  "Returns the name of the resource type a POST or PUT request with
  `interaction` on a URL of `type` has to carry.

  Creates and updates carry a resource of the URL's type, all other requests,
  like operations, carry Parameters."
  [interaction type]
  (if (#{"create" "update"} interaction) type "Parameters"))

(defn- validate-routed-entry
  "Validates `entry` against the route `match` of its request URL."
  [idx method type url full-url {:keys [resource] :as entry}
   {{:keys [id vid] :as path-params} :path-params :keys [result]}]
  (let [{{:keys [interaction]} :data :keys [handler]} (get result (request-method method))
        params-anom (path-params-anom path-params url)
        write? (#{"POST" "PUT"} method)]
    (cond
      (nil? handler)
      (method-not-allowed-anom method url idx)

      params-anom
      (url-anom params-anom idx)

      (and write? (nil? (:fhir/type resource)))
      (missing-resource-type-anom idx)

      (and write? (not= (expected-resource-type interaction type) (-> resource :fhir/type name)))
      (type-mismatch-anom resource url idx)

      (and write? (->> resource :meta :tag (some fu/subsetted?)))
      (subsetted-anom idx)

      (and (= "PUT" method) (not (contains? resource :id)))
      (missing-resource-id-anom idx)

      (and (= "PUT" method) (not= id (:id resource)))
      (id-mismatch-anom resource url idx)

      :else
      (cond-> (-> (with-request-url entry full-url)
                  (assoc ::interaction interaction ::type type))
        id (assoc ::id id)
        vid (assoc ::vid vid)))))

(defn validate-entry
  "Validates that bundle `entry` can be used in a transaction or batch.

  Matches the request URL of `entry` against the routes of `router`, which
  has to be the router of the batch handler. Returns an anomaly if no route
  matches or the route doesn't allow the request method.

  Returns `entry` with leading slashes stripped from its request URL, the
  interaction of the matched route under ::interaction, the resource type of
  the request URL under ::type, its id, if any, under ::id and its version id,
  if any, under ::vid or an anomaly in case it isn't valid. Uses `idx` in
  anomalies to indicate the position of the entry in the bundle."
  {:arglists '([router idx entry])}
  [router idx {:keys [request] :as entry}]
  (let [method (some-> request :method :value)
        full-url (some-> request :url :value u/strip-leading-slashes)
        [url] (some-> full-url (str/split #"\?"))
        type (some-> url (str/split #"/" 2) first)]
    (cond
      (nil? request)
      (missing-request-anom idx)

      (nil? url)
      (missing-request-url-anom idx)

      (nil? method)
      (missing-request-method-anom idx)

      (not (#{"GET" "HEAD" "POST" "PUT" "DELETE" "PATCH"} method))
      (unknown-request-method-anom method idx)

      (not (#{"GET" "POST" "PUT" "DELETE"} method))
      (unsupported-request-method-anom method idx)

      (and (= "GET" method) (= "metadata" url))
      (with-request-url entry full-url)

      (not (re-matches type-pattern type))
      (missing-request-url-type-anom url idx)

      (not (fhir-spec/type-exists? type))
      (unknown-request-url-type-anom type url idx)

      :else
      (if-let [match (match-route router url)]
        (validate-routed-entry idx method type url full-url entry match)
        (unknown-request-url-anom url idx)))))

(defn execute-batch-entry
  "Executes `entry` from `idx` of a batch bundle using :batch-handler from
  `context`.

  The `entry` has to be already validated by `validate-entry`."
  {:arglists '([context idx entry])}
  [{:keys [batch-handler] :as context} idx entry]
  (-> (batch-handler
       (batch-request context (reitit.ring/get-router batch-handler) entry))
      (ac/then-apply bundle-response)
      (ac/exceptionally
       (fn [anom]
         (if (ba/interrupted? anom)
           anom
           ((bundle-error-response idx) anom))))))

(defn process-batch-entry
  "Validates and executes `entry` from `idx` of a batch bundle using
  :batch-handler from `context`."
  {:arglists '([context idx entry])}
  [{:keys [batch-handler] :as context} idx entry]
  (if-ok [entry (validate-entry (reitit.ring/get-router batch-handler) idx entry)]
    (execute-batch-entry context idx entry)
    (comp ac/completed-future response-entry
          handler-util/bundle-error-response)))

(defn- process-batch-entries* [context [entry & more] idx results]
  (if entry
    (-> (process-batch-entry context idx entry)
        (ac/then-compose-async
         (fn [result]
           (process-batch-entries* context more (inc idx) (conj results result)))))
    (ac/completed-future results)))

(defn process-batch-entries
  "Processes `entries` of a batch bundle using :batch-handler from `context`."
  [context entries]
  (process-batch-entries* context entries 0 []))

(defn coerce-query-boolean
  "Coerces the query param `value` with `name` into a FHIR boolean."
  [name value]
  (if-some [value (parse-boolean value)]
    (type/boolean value)
    (ba/incorrect (format "Invalid value for parameter `%s`. Has to be a boolean." name))))

(defn coerce-query-integer
  "Coerces the query param `value` with `name` into a FHIR integer."
  [name value]
  (let [value (parse-long value)]
    (if (and value (<= Integer/MIN_VALUE value Integer/MAX_VALUE))
      (type/integer value)
      (ba/incorrect (format "Invalid value for parameter `%s`. Has to be an integer." name)))))

(defn- coerce-query-param-values [name coerce values]
  (transduce
   (comp (map (partial coerce name))
         (halt-when ba/anomaly?)
         (map (partial fu/parameter name)))
   conj
   []
   values))

(defn- validate-query-params* [specs params]
  (reduce-kv
   (fn [new-params name value]
     (if-let [{:keys [action coerce]} (specs name)]
       (case action
         :copy
         (if-ok [params (coerce-query-param-values name coerce (u/to-seq value))]
           (into new-params params)
           reduced)

         :complex
         (reduced (ba/unsupported (format "Unsupported parameter `%s` in GET request. Please use POST." name)
                                  :http/status 400))

         (reduced (ba/unsupported (format "Unsupported parameter `%s`." name)
                                  :http/status 400)))
       new-params))
   []
   params))

(defn validate-query-params
  "Converts `query-params` into a Parameters resource according to `specs`.

  The `specs` argument is a map from parameter name to a specification map with
  the following keys:
   * :action - :copy for a parameter that can be given in the query string,
               :complex for a parameter that can only be given via POST
   * :coerce - a function taking the parameter name and the string value of the
               query param, returning the FHIR value or an anomaly (only for
               :action :copy)

  Parameters with :action :copy are coerced with :coerce and put into the
  resulting Parameters resource. A query param value is either a string, or,
  in case the same parameter is given multiple times in the query string, a
  collection of strings. In the latter case, :coerce is called once for each
  string in the collection, producing one Parameters.parameter entry per
  string. The :coerce function itself only ever sees a single string value and
  has to convert it into the FHIR type of the parameter.

  Query params that are not in `specs` are ignored. Parameters that are known
  but not supported can be declared with a specification without :action, so
  that they result in an anomaly instead of being ignored silently. Parameters
  with :action :complex result in an anomaly telling the client to use POST.

  Returns the Parameters resource or an anomaly in case of coercion errors or
  unsupported parameters."
  [specs query-params]
  (when-ok [params (validate-query-params* specs query-params)]
    {:fhir/type :fhir/Parameters :parameter params}))
