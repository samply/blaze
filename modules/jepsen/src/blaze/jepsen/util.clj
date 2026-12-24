(ns blaze.jepsen.util
  (:require
   [blaze.anomaly :as ba]
   [blaze.async.comp :as ac]
   [blaze.fhir.parsing-context]
   [blaze.fhir.writing-context]
   [cognitect.anomalies :as anom]
   [hato.client :as hc]
   [integrant.core :as ig]
   [jepsen.control.core :as control])
  (:import
   [java.util.concurrent TimeUnit]))

(set! *warn-on-reflection* true)

(def system
  (ig/init
   {:blaze.fhir/parsing-context
    {:structure-definition-repo (ig/ref :blaze.fhir/structure-definition-repo)}
    :blaze.fhir/writing-context
    {:structure-definition-repo (ig/ref :blaze.fhir/structure-definition-repo)}
    :blaze.fhir/structure-definition-repo {}}))

(def ^:private timeout
  "The timeout of connecting and of each request in milliseconds.

  Without it, a single lost response would block a thread and with it the whole
  test."
  10000)

(defn client-context
  "Returns the context of a client of the Blaze running on `node`."
  [node]
  {:base-uri (str "http://" node "/fhir")
   :http-client (hc/build-http-client {:connect-timeout timeout})
   :timeout timeout
   :parsing-context (:blaze.fhir/parsing-context system)
   :writing-context (:blaze.fhir/writing-context system)})

(defn version
  "Returns the version of `resource`."
  [resource]
  (-> resource :meta :versionId :value parse-long))

(defn etag-version
  "Returns the version in `etag`, which is either the one of a resource or of a
  history.

  The ETag of a history starts with the logical time of its last change. It's
  opaque for all clients other than our tests."
  [etag]
  (parse-long (second (re-find #"^W/\"(\d+)" etag))))

(defn error
  "Returns a function that converts an anomaly into the completion of a failed
  operation of `type`.

  Use :info for operations which may have been applied and :fail for reads."
  [type]
  (fn [{::anom/keys [message]}]
    {:type type :error message}))

(defn await-completion
  "Waits for `future`, which completes with the completion of an operation, and
  returns that completion.

  Returns the result of calling `on-error` with an anomaly if `future` completes
  exceptionally or not within the :timeout of `context`. The timeout of the
  request itself isn't enough, because before Java 26 it ends as soon as the
  headers of the response arrive."
  {:arglists '([context future on-error])}
  [{:keys [timeout]} future on-error]
  @(-> (ac/exceptionally future on-error)
       (ac/complete-on-timeout! (on-error (ba/busy "timeout")) timeout
                                TimeUnit/MILLISECONDS)))

(defn writes
  "Returns a generator of writes with ascending values from `start`.

  A write needs a value of its own, because the checker identifies writes by
  value and Blaze doesn't create a new version if the value doesn't change."
  [start]
  (map (fn [value] {:type :invoke :f :write :value value}) (iterate inc start)))

(defrecord Remote []
  control/Remote
  (connect [this _]
    this)
  (disconnect! [this]
    this)
  (execute! [_ _ _]
    {})
  (upload! [_ _ _ _ _])
  (download! [_ _ _ _ _]))

(def logging
  "Disables logging of each operation, because of the high request rate.

  The operations are also part of the history in the store directory."
  {:overrides {"jepsen.print" :warn}})
