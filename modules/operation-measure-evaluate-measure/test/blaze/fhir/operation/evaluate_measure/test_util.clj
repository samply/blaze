(ns blaze.fhir.operation.evaluate-measure.test-util
  (:require
   [blaze.async.comp :as ac]
   [blaze.db.api :as d]
   [blaze.elm.resource :as cr]
   [blaze.elm.resource-spec]
   [blaze.fhir.operation.evaluate-measure.measure :as measure]
   [blaze.handler.util :as handler-util]
   [prometheus.alpha :as prom]))

(set! *warn-on-reflection* true)

(defn wrap-error [handler]
  (fn [request]
    (-> (handler request)
        (ac/exceptionally handler-util/error-response))))

(defn- handle [subject-handle]
  {:population-handle subject-handle :subject-handle subject-handle})

(defn handle-mapper [db]
  (comp (cr/patient-mapper db) (map handle)))

(defn resource [db type id]
  (cr/mk-resource db (d/resource-handle db type id)))

(defn duration-count
  "Returns the number of observed durations of the phase `op` of
  $evaluate-measure."
  [op]
  (long (peek (:histogram/buckets (prom/get measure/duration-seconds op)))))

(defn unexpected-call
  "Returns a function that throws an exception on every call, stating that the
  function with `name` was called."
  [name]
  (fn [& _] (throw (Exception. (str "unexpected call of " name)))))
