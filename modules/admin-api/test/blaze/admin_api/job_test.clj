(ns blaze.admin-api.job-test
  (:require
   [blaze.admin-api.job :as job]
   [blaze.admin-api.job-spec]
   [blaze.fhir.canonical :as canonical]
   [blaze.fhir.spec.type :as type]
   [blaze.job.compact :as job-compact]
   [blaze.job.compact-spec]
   [blaze.job.disk-perf :as job-disk-perf]
   [blaze.job.disk-perf-spec]
   [blaze.test-util :as tu]
   [blaze.time :as bt]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [are deftest is testing]]
   [cognitect.anomalies :as anom]
   [juxt.iota :refer [given]]))

(st/instrument)

(test/use-fixtures :each tu/fixture)

(defn- profiles [& urls]
  (type/meta {:profile (mapv type/canonical urls)}))

(defn- re-index-job [base]
  {:fhir/type :fhir/Task
   :meta (profiles (str base "/StructureDefinition/ReIndexJob"))
   :status #fhir/code "ready"
   :intent #fhir/code "order"
   :code (type/codeable-concept
          {:coding
           [(type/coding
             {:system (type/uri (str base "/CodeSystem/JobType"))
              :code #fhir/code "re-index"})]})
   :authoredOn #fhir/dateTime #system/date-time "2024-04-13T10:05:20.927Z"
   :input
   [{:fhir/type :fhir.Task/input
     :type (type/codeable-concept
            {:coding
             [(type/coding
               {:system (type/uri (str base "/CodeSystem/ReIndexJobParameter"))
                :code #fhir/code "search-param-url"})]})
     :value #fhir/canonical "http://hl7.org/fhir/SearchParameter/Resource-profile"}]})

(def ^:private job (re-index-job canonical/base))

(defn- identifier [system]
  (type/identifier {:system (type/uri system) :value #fhir/string "1"}))

(deftest check-test
  (testing "accepted jobs"
    (are [form] (let [job form] (= job (job/check job)))
      (re-index-job canonical/base)
      (re-index-job canonical/old-base)
      (job-compact/job (bt/offset-date-time) {:database "index" :column-family "default"})
      (job-disk-perf/job (bt/offset-date-time) {})
      (job-disk-perf/job (bt/offset-date-time) {:database "index" :file-size 4M
                                                :phase-duration 30M :max-concurrency 32})

      ;; additional unknown profiles are ignored
      (assoc job :meta (profiles "http://example.com/foo"
                                 (canonical/url "StructureDefinition/ReIndexJob")))

      ;; other identifiers are kept
      (assoc job :identifier [(identifier "http://example.com/foo")])

      ;; elements without influence on the execution aren't checked
      (assoc job :priority #fhir/code "foo")))

  (testing "missing body"
    (given (job/check nil)
      ::anom/category := ::anom/incorrect
      ::anom/message := "Missing HTTP body."
      :fhir/issue := "invalid"))

  (testing "wrong resource type"
    (given (job/check {:fhir/type :fhir/Patient})
      ::anom/category := ::anom/incorrect
      ::anom/message := "Incorrect resource type `Patient`. Expected type is `Task`."
      :fhir/issue := "value"))

  (testing "without allowed profile"
    (are [meta]
         (given (job/check (assoc job :meta meta))
           ::anom/category := ::anom/incorrect
           ::anom/message := "No allowed profile found."
           [:fhir/issues 0 :fhir.issues/code] := "value"
           [:fhir/issues 0 :fhir.issues/details :text] := #fhir/string "No allowed profile found."
           [:fhir/issues 0 :fhir.issues/expression] := "Task.meta.profile")
      #fhir/Meta{}
      (profiles "http://example.com/foo")
      (profiles (canonical/url "StructureDefinition/AsyncInteractionJob"))))

  (testing "rejected jobs"
    (are [job issue expression message]
         (given (job/check job)
           ::anom/category := ::anom/incorrect
           ::anom/message := message
           :fhir/issue := issue
           :fhir.issue/expression := expression)

      (assoc job :meta (profiles (canonical/url "StructureDefinition/ReIndexJob")
                                 (canonical/url "StructureDefinition/CompactJob")))
      "value" "Task.meta.profile"
      "The profiles of more than one job type are given."

      (dissoc job :code)
      "required" "Task.code"
      "Missing required element `Task.code`."

      (assoc job :code #fhir/CodeableConcept{:text #fhir/string "re-index"})
      "value" "Task.code"
      "The code doesn't fit to the profile. Should contain the code `re-index` of the system `https://blaze-server.org/fhir/CodeSystem/JobType`."

      (assoc-in job [:code :coding 0 :code] #fhir/code "compact")
      "value" "Task.code"
      "The code doesn't fit to the profile. Should contain the code `re-index` of the system `https://blaze-server.org/fhir/CodeSystem/JobType`."

      (dissoc job :status)
      "required" "Task.status"
      "Missing required element `Task.status`."

      (assoc job :status #fhir/code "draft")
      "value" "Task.status"
      "Invalid value for `Task.status`. Should be `ready` but was `draft`."

      (assoc job :statusReason #fhir/CodeableConcept{:text #fhir/string "foo"})
      "value" "Task.statusReason"
      "The element `Task.statusReason` isn't allowed in a new job."

      (assoc job :businessStatus
             (type/codeable-concept
              {:coding
               [(type/coding
                 {:system (type/uri (canonical/url "CodeSystem/JobCancelledSubStatus"))
                  :code #fhir/code "requested"})]}))
      "value" "Task.businessStatus"
      "The element `Task.businessStatus` isn't allowed in a new job."

      (dissoc job :intent)
      "required" "Task.intent"
      "Missing required element `Task.intent`."

      (assoc job :intent #fhir/code "plan")
      "value" "Task.intent"
      "Invalid value for `Task.intent`. Should be `order` but was `plan`."

      (dissoc job :authoredOn)
      "required" "Task.authoredOn"
      "Missing required element `Task.authoredOn`."

      (assoc job :output [{:fhir/type :fhir.Task/output
                           :type #fhir/CodeableConcept{:text #fhir/string "foo"}
                           :value #fhir/string "bar"}])
      "value" "Task.output"
      "The element `Task.output` isn't allowed in a new job."

      (assoc job :identifier [(identifier (canonical/url "sid/JobNumber"))])
      "value" "Task.identifier"
      "A job number isn't allowed in a new job, because Blaze assigns it."

      (assoc job :identifier [(identifier "http://example.com/foo")
                              (identifier (canonical/old-url "sid/JobNumber"))])
      "value" "Task.identifier"
      "A job number isn't allowed in a new job, because Blaze assigns it."

      (dissoc job :input)
      "required" "Task.input"
      "Missing required parameter `search-param-url`."))

  (testing "a job number without value is rejected"
    (is (= "Task.identifier"
           (:fhir.issue/expression
            (job/check
             (assoc job :identifier
                    [(type/identifier {:system (type/uri (canonical/url "sid/JobNumber"))})])))))))
