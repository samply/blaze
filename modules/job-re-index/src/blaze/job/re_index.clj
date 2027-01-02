(ns blaze.job.re-index
  (:require
   [blaze.anomaly :refer [if-ok]]
   [blaze.async.comp :as ac]
   [blaze.db.api :as d]
   [blaze.fhir.canonical :as canonical]
   [blaze.fhir.spec.type :as type]
   [blaze.job-scheduler.protocols :as p]
   [blaze.job.parameter :as parameter]
   [blaze.job.re-index.parameter :as re-index-parameter]
   [blaze.job.re-index.spec]
   [blaze.job.util :as job-util]
   [blaze.module :as m]
   [blaze.time :as bt]
   [blaze.util :as u]
   [clojure.spec.alpha :as s]
   [clojure.string :as str]
   [integrant.core :as ig]
   [taoensso.timbre :as log])
  (:import
   [java.time ZoneOffset]))

(set! *warn-on-reflection* true)

(def ^:private output-system (canonical/url "CodeSystem/ReIndexJobOutput"))

(def ^:private task-output
  (partial job-util/task-output output-system))

(def ^:private initial-duration
  #fhir/Quantity
   {:value #fhir/decimal 0M
    :unit #fhir/string "s"
    :system #fhir/uri-interned "http://unitsofmeasure.org"
    :code #fhir/code "s"})

(defn- start-job [job total-resources]
  (assoc
   job
   :status #fhir/code "in-progress"
   :statusReason job-util/started-status-reason
   :output
   [(task-output "total-resources" (type/unsignedInt total-resources))
    (task-output "resources-processed" #fhir/unsignedInt 0)
    (task-output "processing-duration" initial-duration)]))

(defn- add-output [job code value]
  (job-util/add-output job output-system code value))

(defn- increment-unsigned-int [value x]
  (type/unsignedInt (+ (:value value) x)))

(defn- increment-resources-processed [job num-resources]
  (job-util/update-output-value job output-system "resources-processed"
                                increment-unsigned-int num-resources))

(defn- increment-quantity-value [quantity x]
  (update quantity :value #(type/decimal (+ (:value %) x))))

(defn- increment-duration [job duration]
  (job-util/update-output-value job output-system "processing-duration"
                                increment-quantity-value duration))

(defn- set-next [job {:fhir/keys [type] :keys [id]}]
  (if type
    (add-output job "next-resource" (type/string (str (name type) "/" id)))
    (job-util/remove-output job output-system "next-resource")))

(defn- increment-job [job {:keys [num-resources duration next]}]
  (-> (assoc job :statusReason job-util/incremented-status-reason)
      (increment-resources-processed num-resources)
      (increment-duration duration)
      (set-next next)))

(defn- complete-job [job result]
  (-> (increment-job job result)
      (assoc :status #fhir/code "completed")
      (dissoc :statusReason)))

(defmethod job-util/params :re-index [job]
  (parameter/job-params re-index-parameter/description job))

(defn- next-resource [job]
  (-> (job-util/output-value job output-system "next-resource") :value))

(defn- instant [clock]
  (.atOffset (bt/instant clock) ZoneOffset/UTC))

(defn- elapsed [clock job]
  (-> (bt/duration (-> job :meta :lastUpdated :value) (instant clock))
      (bt/as-seconds)))

(defn- update-job [{:keys [admin-node clock]} job {:keys [next] :as result}]
  (if next
    (if (< 10 (elapsed clock job))
      (job-util/update-job admin-node job increment-job result)
      (ac/completed-future (increment-job job result)))
    (job-util/update-job admin-node job complete-job result)))

(defn- assoc-duration [start result]
  (assoc result :duration (u/duration-s start)))

(defn- time-future [future]
  (ac/then-apply future (partial assoc-duration (System/nanoTime))))

(defn- re-index-fn
  "Returns a function that re-indexes the next chunk of resources, each chunk
  in its own database value of `main-node`, so that the job doesn't hold a
  database value for its whole runtime."
  [main-node search-param-url]
  (fn
    ([]
     (-> (d/with-db main-node #(d/re-index % search-param-url))
         (time-future)))
    ([start-type start-id]
     (-> (d/with-db main-node
           #(d/re-index % search-param-url start-type start-id))
         (time-future)))))

(defn- continuation
  "Returns a function that takes a re-index result (or nil) and an anomaly
  (or nil), updates the job and continues processing if there is more work to
  do."
  [{:keys [admin-node] :as context} re-index job]
  (fn [{:keys [next] :as result} anomaly]
    (if anomaly
      (job-util/update-job admin-node job job-util/fail-job anomaly)
      (cond-> (update-job context job result)
        next
        (ac/then-compose
         (fn [job]
           (-> (re-index (name (:fhir/type next)) (:id next))
               (ac/handle (continuation context re-index job))
               (ac/then-compose identity))))))))

(defn- re-index-total [main-node search-param-url]
  (d/with-db main-node
    #(ac/completed-future (d/re-index-total % search-param-url))))

(defn- start
  [{:keys [main-node admin-node] :as context} job search-param-url total]
  (let [re-index (re-index-fn main-node search-param-url)]
    (-> (job-util/update-job admin-node job start-job total)
        (ac/then-compose
         (fn [job]
           (-> (re-index)
               (ac/handle (continuation context re-index job))
               (ac/then-compose identity)))))))

(defn- on-start
  [{:keys [main-node admin-node] :as context} job]
  (if-ok [{:keys [search-param-url]} (job-util/params job)]
    (-> (re-index-total main-node search-param-url)
        (ac/handle
         (fn [total anomaly]
           (if anomaly
             (job-util/update-job admin-node job job-util/fail-job anomaly)
             (start context job search-param-url total))))
        (ac/then-compose identity))
    (partial job-util/update-job admin-node job job-util/fail-job)))

(defn- on-resume
  [{:keys [main-node admin-node] :as context} job]
  (if-ok [{:keys [search-param-url]} (job-util/params job)]
    (let [re-index (re-index-fn main-node search-param-url)
          [type id] (some-> (next-resource job) (str/split #"/" 2))]
      (-> (if type (re-index type id) (re-index))
          (ac/handle (continuation context re-index job))
          (ac/then-compose identity)))
    (partial job-util/update-job admin-node job job-util/fail-job)))

(defmethod m/pre-init-spec :blaze.job/re-index [_]
  (s/keys :req-un [::main-node ::admin-node :blaze/clock]))

(defmethod ig/init-key :blaze.job/re-index
  [_ config]
  (log/info "Init re-index job handler")
  (reify p/JobHandler
    (-on-start [_ job]
      (on-start config job))
    (-on-resume [_ job]
      (on-resume config job))
    (-on-pause [_ _])
    (-on-shutdown [_ _])))

(derive :blaze.job/re-index :blaze.job/handler)
