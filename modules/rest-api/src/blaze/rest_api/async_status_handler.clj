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

(defn- envelope-response
  "Returns a response with the stored `bundle` as body, marked as envelope, so
  that the encoding doesn't tag it SUBSETTED if content is omitted from the
  resources it contains. The bundle is a stored resource, but an envelope Blaze
  generated around the response of the asynchronous request."
  [bundle]
  (assoc (ring/response bundle) :blaze/envelope? true))

(defn- handler []
  (fn [{{:keys [id]} :path-params :blaze/keys [db]}]
    (-> (fhir-util/pull db "Task" id)
        (ac/then-compose
         (fn [{:keys [status] :as job}]
           (case (:value status)
             ("ready" "in-progress" "on-hold")
             (-> (ring/status 202)
                 (ring/header "X-Progress" (:value status))
                 (ac/completed-future))
             "cancelled"
             (ac/completed-future
              (ba/not-found
               (format "The asynchronous request with id `%s` is cancelled." id)))
             "completed"
             (if-let [[type id] (some-> job job-async/response-bundle-ref fsr/split-literal-ref)]
               (do-sync [response-bundle (fhir-util/pull db type id)]
                 (envelope-response response-bundle))
               (let [resource (job-util/response-resource job)]
                 (ac/completed-future
                  (ring/response
                   {:fhir/type :fhir/Bundle
                    :type #fhir/code "batch-response"
                    :entry
                    [(cond-> {:fhir/type :fhir.Bundle/entry
                              :response {:fhir/type :fhir.Bundle.entry/response
                                         :status #fhir/string "200"}}
                       resource
                       (assoc :resource resource))]}))))
             "failed"
             (ac/completed-future
              (ring/response
               {:fhir/type :fhir/Bundle
                :type #fhir/code "batch-response"
                :entry
                [{:fhir/type :fhir.Bundle/entry
                  :response (handler-util/bundle-error-response
                             (job-util/error job))}]}))))))))

(defmethod ig/init-key ::rest-api/async-status-handler
  [_ _]
  (log/info "Init async status handler")
  (handler))
