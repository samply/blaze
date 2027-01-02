(ns blaze.admin-api.job
  "Checks of jobs submitted by clients.

  This namespace checks what all types of jobs have in common. The parameters
  are checked by the module of the job."
  (:require
   [blaze.anomaly :as ba :refer [when-ok]]
   [blaze.fhir.canonical :as canonical]
   [blaze.fhir.spec.type :as type]
   [blaze.job.compact]
   [blaze.job.disk-perf]
   [blaze.job.re-index]
   [blaze.job.util :as job-util]))

(def ^:private job-types
  "The types of jobs clients can create by the name of their profile."
  {"CompactJob" :compact
   "DiskPerfJob" :disk-perf
   "ReIndexJob" :re-index})

(def ^:private job-type-by-profile
  (into
   {}
   (mapcat
    (fn [[name type]]
      (map #(vector % type) (canonical/urls (str "StructureDefinition/" name)))))
   job-types))

(def ^:private no-allowed-profile-anom
  (ba/incorrect
   "No allowed profile found."
   :fhir/issues
   [{:fhir.issues/code "value"
     :fhir.issues/details
     (type/codeable-concept {:text #fhir/string "No allowed profile found."})
     :fhir.issues/expression "Task.meta.profile"}]))

(defn- required-anom [expression]
  (ba/incorrect
   (format "Missing required element `%s`." expression)
   :fhir/issue "required"
   :fhir.issue/expression expression))

(defn- value-anom [expression msg]
  (ba/incorrect msg :fhir/issue "value" :fhir.issue/expression expression))

(defn- check-resource-type [{:fhir/keys [type] :as resource}]
  (cond
    (nil? resource)
    (ba/incorrect "Missing HTTP body." :fhir/issue "invalid")

    (not= :fhir/Task type)
    (ba/incorrect
     (format "Incorrect resource type `%s`. Expected type is `Task`." (name type))
     :fhir/issue "value")))

(defn- profile-type
  "Returns the job type the profiles of the job name or an anomaly if they don't
  name exactly one."
  {:arglists '([job])}
  [{:keys [meta]}]
  (let [types (into #{} (keep (comp job-type-by-profile :value)) (:profile meta))]
    (case (count types)
      0 no-allowed-profile-anom
      1 (first types)
      (value-anom "Task.meta.profile" "The profiles of more than one job type are given."))))

(defn- check-code [type {:keys [code] :as job}]
  (cond
    (nil? code)
    (required-anom "Task.code")

    (not= type (job-util/job-type job))
    (value-anom
     "Task.code"
     (format "The code doesn't fit to the profile. Should contain the code `%s` of the system `%s`."
             (name type) job-util/type-url))))

(defn- check-fixed-code [expression expected code]
  (cond
    (nil? (:value code))
    (required-anom expression)

    (not= expected (:value code))
    (value-anom
     expression
     (format "Invalid value for `%s`. Should be `%s` but was `%s`." expression
             expected (:value code)))))

(defn- check-present [expression value]
  (when (nil? value)
    (required-anom expression)))

(defn- check-absent [expression value]
  (when (some? value)
    (value-anom
     expression
     (format "The element `%s` isn't allowed in a new job." expression))))

(defn- job-number-identifier? [{:keys [system]}]
  (canonical/matches? job-util/job-number-url (:value system)))

(defn- check-no-job-number [{:keys [identifier]}]
  (when (some job-number-identifier? identifier)
    (value-anom
     "Task.identifier"
     "A job number isn't allowed in a new job, because Blaze assigns it.")))

(defn check
  "Returns `job` if it can be created or an anomaly otherwise.

  Also checks that `job` is a Task, because the type of a resource in XML isn't
  checked while parsing it."
  {:arglists '([job])}
  [{:keys [status statusReason businessStatus intent authoredOn output] :as job}]
  (when-ok [_ (check-resource-type job)
            type (profile-type job)
            _ (check-code type job)
            _ (check-fixed-code "Task.status" "ready" status)
            _ (check-absent "Task.statusReason" statusReason)
            _ (check-absent "Task.businessStatus" businessStatus)
            _ (check-fixed-code "Task.intent" "order" intent)
            _ (check-present "Task.authoredOn" (:value authoredOn))
            _ (check-absent "Task.output" (seq output))
            _ (check-no-job-number job)
            _ (job-util/params job)]
    job))
