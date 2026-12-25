(ns blaze.middleware.fhir.output
  "FHIR Resource serialization middleware.

  Currently supported formats:
  * standard: JSON, XML;
  * special: binary."
  (:require
   [blaze.anomaly :as ba]
   [blaze.fhir.binary-omission :as bo]
   [blaze.fhir.spec :as fhir-spec]
   [blaze.handler.util :as handler-util]
   [blaze.http.util :as hu]
   [clojure.data.xml :as xml]
   [clojure.java.io :as io]
   [prometheus.alpha :as prom]
   [ring.core.protocols :as rp]
   [ring.util.response :as ring]
   [taoensso.timbre :as log])
  (:import
   [com.github.benmanes.caffeine.cache Caffeine LoadingCache]
   [java.util Base64]))

(set! *warn-on-reflection* true)

(prom/defhistogram generate-duration-seconds
  "FHIR generating latencies in seconds."
  {:namespace "fhir"}
  (take 17 (iterate #(* 2 %) 0.00001))
  "format")

(def ^:private ^LoadingCache accept-cache
  (-> (Caffeine/newBuilder)
      (.maximumSize 1000)
      (.build hu/parse-accept)))

(defn- generate-error-payload [generation-fn e]
  (-> e
      ba/anomaly
      handler-util/operation-outcome
      generation-fn))

(defn- generate-json [writing-context body]
  (reify rp/StreamableResponseBody
    (write-body-to-stream [_body _response output-stream]
      (log/trace "generate JSON")
      (with-open [_ (prom/timer generate-duration-seconds "json")]
        (try
          (fhir-spec/write-json writing-context output-stream body)
          (catch Throwable e
            (log/error "Error while outputting JSON:" e)))))))

(defn- generate-xml [body]
  (reify rp/StreamableResponseBody
    (write-body-to-stream [_body _response output-stream]
      (log/trace "generate XML")
      (with-open [_ (prom/timer generate-duration-seconds "xml")]
        (with-open [writer (io/writer output-stream)]
          (try
            (xml/emit (fhir-spec/unform-xml body) writer)
            (catch Throwable e
              (log/error "Error while outputting XML:" e))))))))

(defn- generate-binary** [{{data :value} :data}]
  (when data
    (.decode (Base64/getDecoder) ^String data)))

(defn- binary-content-type [body]
  (or (-> body :contentType :value)
      "application/octet-stream"))

(defn- generate-binary* [writing-context {:keys [body] :as response}]
  (try
    (-> (update response :body generate-binary**)
        (ring/content-type (binary-content-type body)))
    (catch Throwable e
      (-> (ring/response (generate-error-payload (partial generate-json writing-context) e))
          (ring/status 500)
          (ring/content-type "application/fhir+json")))))

(defn- generate-binary [writing-context response]
  (log/trace "generate binary")
  (with-open [_ (prom/timer generate-duration-seconds "binary")]
    (generate-binary* writing-context response)))

(defn- vary-by-prefer
  "Adds `Prefer` to the Vary header of `response`, because responses depend on
  preferences like `return`, `handling` or `respond-async`, also if they have
  no body or return the raw content of a Binary resource."
  [response]
  (handler-util/append-vary response "Prefer"))

(defn- error-response? [{:keys [status]}]
  (<= 400 (or status 200)))

(defn- omit-large-binary-content?
  "Returns true if binary content larger than `max-size` has to be omitted
  from `response`, because the preference `blaze.max-binary-size` is given and
  `response` is a successful response with a body."
  [max-size {:keys [body] :as response}]
  (and max-size body (not (error-response? response))))

(defn- omit-large-binary-content
  "Omits binary content larger than `max-size` from the body of `response` and
  lists the preference `blaze.max-binary-size` in its Preference-Applied
  header."
  [response max-size]
  (-> (update response :body #(bo/omit-large-content max-size %))
      (handler-util/append-applied-preference
       (keyword "blaze.preference.blaze.max-binary-size" (str max-size)))))

(defn- encode-response-json
  [writing-context max-size {:keys [body] :as response} content-type]
  (cond-> (vary-by-prefer response)
    (omit-large-binary-content? max-size response) (omit-large-binary-content max-size)
    body (-> (update :body (partial generate-json writing-context))
             (ring/content-type content-type))))

(defn- encode-response-xml [max-size {:keys [body] :as response} content-type]
  (cond-> (vary-by-prefer response)
    (omit-large-binary-content? max-size response) (omit-large-binary-content max-size)
    body (-> (update :body generate-xml)
             (ring/content-type content-type))))

(defn- encode-response-binary [writing-context {:keys [body] :as response}]
  (cond->> response body (generate-binary writing-context)))

(defn- format-key [format]
  (condp = format
    "application/fhir+json" :fhir+json
    "application/fhir+xml" :fhir+xml
    "application/json" :json
    "application/xml" :xml
    "text/json" :text-json
    "text/xml" :text-xml
    "*/*" :fhir+json
    "application/*" :fhir+json
    "text/*" :text-json
    "json" :fhir+json
    "xml" :fhir+xml
    nil))

(defn- accept-format [accept]
  (if accept
    (some format-key (.get accept-cache accept))
    :fhir+json))

(defn- request-format
  "Returns a map with the `:format` of the response to `request` and its
  `:source`, which is `:format-param` if a valid `_format` query param selects
  the format and `:accept` otherwise. The format is nil if the Accept header
  contains no supported media type."
  [{{:strs [accept]} :headers {format "_format"} :query-params}]
  (if-let [format (some-> format format-key)]
    {:format format :source :format-param}
    {:format (accept-format accept) :source :accept}))

(defn- vary-by-accept
  "Adds `Accept` to the Vary header of `response`, if the format of `response`
  was chosen by the Accept header, as stated by `source`."
  [response source]
  (cond-> response
    (= :accept source)
    (handler-util/append-vary "Accept")))

(defn handle-response [writing-context opts {:keys [headers] :as request} response]
  (let [{:keys [format source]} (request-format request)
        max-size (handler-util/max-binary-size headers)]
    (some->
     (case format
       :fhir+json (encode-response-json writing-context max-size response "application/fhir+json;charset=utf-8")
       :fhir+xml (encode-response-xml max-size response "application/fhir+xml;charset=utf-8")
       :json (encode-response-json writing-context max-size response "application/json;charset=utf-8")
       :xml (encode-response-xml max-size response "application/xml;charset=utf-8")
       :text-json (encode-response-json writing-context max-size response "text/json;charset=utf-8")
       :text-xml (encode-response-xml max-size response "text/xml;charset=utf-8")
       (when (:accept-all? opts) (dissoc response :body)))
     (vary-by-accept source))))

(defn wrap-output
  "Middleware to output resources in JSON or XML."
  ([handler writing-context]
   (wrap-output handler writing-context {}))
  ([handler writing-context opts]
   (fn [request respond raise]
     (handler request #(respond (handle-response writing-context opts request %)) raise))))

(defn- handle-binary-response
  [writing-context max-size {:keys [format source]} response]
  (-> (case format
        :fhir+json (encode-response-json writing-context max-size response "application/fhir+json;charset=utf-8")
        :fhir+xml (encode-response-xml max-size response "application/fhir+xml;charset=utf-8")
        (encode-response-binary writing-context (vary-by-prefer response)))
      (vary-by-accept source)))

(defn- binary-request-format
  "Returns a map like `request-format`, but every non-empty `_format` query
  param of `request` selects the format. Besides the short forms `json` and
  `xml`, the `_format` query param is parsed like the Accept header. Without
  a supported media type or if the `_format` query param is repeated, the
  format is nil. Then the middleware returns the raw content of the binary
  resource."
  [{{format "_format"} :query-params :as request}]
  (cond
    (empty? format) (request-format request)
    (string? format) {:format (or (format-key format) (accept-format format))
                      :source :format-param}
    :else {:format nil :source :format-param}))

(defn- fhir-format? [{:keys [format]}]
  (#{:fhir+json :fhir+xml} format))

(defn- remove-summary
  "Removes the `_summary` query param from `request`, because it doesn't apply
  if the raw content of a binary resource is returned.

  See: https://hl7.org/fhir/R4/binary.html#rest"
  [request]
  (update request :query-params dissoc "_summary"))

(defn wrap-binary-output
  "Middleware to output binary resources.

  Removes the `_summary` query param if the raw content is requested, so that
  the handler returns the complete resource."
  [handler writing-context]
  (fn [request respond raise]
    (let [request-format (binary-request-format request)
          max-size (handler-util/max-binary-size (:headers request))]
      (handler (cond-> request (not (fhir-format? request-format)) remove-summary)
               #(respond (handle-binary-response writing-context max-size request-format %))
               raise))))
