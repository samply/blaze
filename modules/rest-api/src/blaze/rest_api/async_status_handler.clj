(ns blaze.rest-api.async-status-handler
  (:require
   [blaze.anomaly :as ba]
   [blaze.async.comp :as ac :refer [do-sync]]
   [blaze.fhir.spec.references :as fsr]
   [blaze.handler.fhir.util :as fhir-util]
   [blaze.handler.util :as handler-util]
   [blaze.job.async-interaction :as job-async]
   [blaze.job.util :as job-util]
   [blaze.rest-api :as-alias rest-api]
   [blaze.rest-api.spec]
   [integrant.core :as ig]
   [ring.util.response :as ring]
   [taoensso.timbre :as log]))

(defn- batch-response [entries]
  {:fhir/type :fhir/Bundle
   :type #fhir/code "batch-response"
   :entry entries})

(defmulti ^:private job-response
  "Returns a CompletableFuture that completes with the response of the
  asynchronous request with `id` according to the status of its `job`."
  {:arglists '([db id job])}
  (fn [_ _ {:keys [status]}] (:value status)))

(defn- in-progress-response [{:keys [status]}]
  (-> (ring/status 202)
      (ring/header "X-Progress" (:value status))
      (ac/completed-future)))

(defmethod job-response "ready" [_ _ job]
  (in-progress-response job))

(defmethod job-response "in-progress" [_ _ job]
  (in-progress-response job))

(defmethod job-response "on-hold" [_ _ job]
  (in-progress-response job))

(defmethod job-response "cancelled" [_ id _]
  (ac/completed-future
   (ba/not-found
    (format "The asynchronous request with id `%s` is cancelled." id))))

(defmethod job-response "completed" [db _ job]
  (if-let [[type id] (some-> job job-async/response-bundle-ref fsr/split-literal-ref)]
    (do-sync [{entries :entry} (fhir-util/pull db type id)]
      (ring/response (batch-response entries)))
    (let [resource (job-util/response-resource job)]
      (ac/completed-future
       (ring/response
        (batch-response
         [(cond-> {:fhir/type :fhir.Bundle/entry
                   :response {:fhir/type :fhir.Bundle.entry/response
                              :status #fhir/string "200"}}
            resource
            (assoc :resource resource))]))))))

(defmethod job-response "failed" [_ _ job]
  (ac/completed-future
   (ring/response
    (batch-response
     [{:fhir/type :fhir.Bundle/entry
       :response (handler-util/bundle-error-response
                  (job-util/error job))}]))))

(defn- handler []
  (fn [{{:keys [id]} :path-params :blaze/keys [db]}]
    (-> (fhir-util/pull db "Task" id)
        (ac/then-compose (partial job-response db id)))))

(defmethod ig/init-key ::rest-api/async-status-handler
  [_ _]
  (log/info "Init async status handler")
  (handler))
