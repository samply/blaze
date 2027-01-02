(ns blaze.job.util
  (:refer-clojure :exclude [str])
  (:require
   [blaze.anomaly :as ba :refer [if-ok]]
   [blaze.async.comp :as ac]
   [blaze.db.api :as d]
   [blaze.fhir.canonical :as canonical]
   [blaze.fhir.spec.type :as type]
   [blaze.job-scheduler :as-alias js]
   [blaze.job.util.impl :as impl]
   [blaze.util :refer [str]]
   [cognitect.anomalies :as anom]
   [taoensso.timbre :as log])
  (:import
   [java.util.concurrent TimeUnit]))

(set! *warn-on-reflection* true)

(def job-number-url (canonical/url "sid/JobNumber"))

(def type-url (canonical/url "CodeSystem/JobType"))

(def status-reason-url (canonical/url "CodeSystem/JobStatusReason"))

(def cancelled-sub-status-url (canonical/url "CodeSystem/JobCancelledSubStatus"))

(def ^:private output-system (canonical/url "CodeSystem/JobOutput"))

(defn type-codeable-concept
  "Returns the `Task.code` CodeableConcept for the job `code` with `display`,
  carrying both the current and legacy JobType system (current first)."
  [code display]
  (type/codeable-concept
   {:coding
    (mapv
     #(type/coding {:system (type/uri-interned %)
                    :code (type/code code)
                    :display (type/string-interned display)})
     (canonical/urls "CodeSystem/JobType"))}))

(defn- mk-status-reason [reason]
  (type/codeable-concept
   {:coding (canonical/codings "CodeSystem/JobStatusReason" reason)}))

(defn- mk-sub-status [path code]
  (type/codeable-concept
   {:coding (canonical/codings path code)}))

(def orderly-shut-down-status-reason (mk-status-reason "orderly-shutdown"))
(def paused-status-reason (mk-status-reason "paused"))
(def resumed-status-reason (mk-status-reason "resumed"))
(def incremented-status-reason (mk-status-reason "incremented"))
(def started-status-reason (mk-status-reason "started"))
(def cancellation-requested-sub-status (mk-sub-status "CodeSystem/JobCancelledSubStatus" "requested"))
(def cancellation-finished-sub-status (mk-sub-status "CodeSystem/JobCancelledSubStatus" "finished"))

(defn job-number
  {:arglists '([job])}
  [{:keys [identifier]}]
  (some #(when (canonical/matches? job-number-url (-> % :system :value)) (-> % :value :value)) identifier))

(defn code-value
  "Returns the value of the code of the coding with `system` (or its legacy
  canonical) or nil if not found."
  {:arglists '([system codeable-concept])}
  [system {:keys [coding]}]
  (some #(when (canonical/matches? system (-> % :system :value)) (-> % :code :value)) coding))

(defn job-type
  "Returns the type of `job` as keyword."
  {:arglists '([job])}
  [{:keys [code]}]
  (keyword (code-value type-url code)))

(defn status-reason
  "Returns the status reason of `job`."
  {:arglists '([job])}
  [{:keys [statusReason]}]
  (code-value status-reason-url statusReason))

(defn cancelled-sub-status
  "Returns the business/sub status with system `.../JobCancelledSubStatus` of
  `job`."
  {:arglists '([job])}
  [{:keys [businessStatus]}]
  (code-value cancelled-sub-status-url businessStatus))

(defn- io-pred [system code]
  #(when (= code (code-value system (:type %))) (:value %)))

(defn input-value
  "Returns the value of the input of `job` with a type containing a coding with
  `system` and `code` or nil if not found."
  {:arglists '([job system code])}
  [{:keys [input]} system code]
  (some (io-pred system code) input))

(defn output-value
  "Returns the value of the output of `job` with a type containing a coding
  with `system` (optional) and `code` or nil if not found."
  {:arglists '([job code] [job system code])}
  ([job code]
   (output-value job output-system code))
  ([{:keys [output]} system code]
   (some (io-pred system code) output)))

(defn outputs
  "Returns all outputs of `job` with a type containing a coding with `system`
  and `code`."
  {:arglists '([job system code])}
  [{:keys [output]} system code]
  (filterv #(= code (code-value system (:type %))) output))

(defn error-category
  "Returns the error category of `job` in case it failed and an error category
  is available."
  [job]
  (some->> (:value (output-value job "error-category"))
           (keyword "cognitect.anomalies")))

(defn error-msg
  "Returns the error message of `job` in case it failed."
  [job]
  (:value (output-value job "error")))

(defn error
  "Returns the error as anomaly of `job` in case it failed."
  [job]
  (when-let [msg (error-msg job)]
    #::anom{:category (or (error-category job) ::anom/fault) :message msg}))

(defn- update-output-value* [system code f x output]
  (cond-> output
    (= code (code-value system (:type output)))
    (update :value f x)))

(defn update-output-value
  [job system code f x]
  (update job :output #(mapv (partial update-output-value* system code f x) %)))

(defn task-output [system code value]
  {:fhir/type :fhir.Task/output
   :type (type/codeable-concept
          {:coding (canonical/system-codings system code)})
   :value value})

(defn- remove-output* [system code]
  (remove #(= code (code-value system (:type %)))))

(defn remove-output [job system code]
  (update job :output (partial into [] (remove-output* system code))))

(defn- conj-output-value* [outputs system code value]
  (conj (into [] (remove-output* system code) outputs)
        (task-output system code value)))

(defn add-output
  ([job code value]
   (add-output job output-system code value))
  ([job system code value]
   (update job :output conj-output-value* system code value)))

(defn- update-tx-op [{{version-id :versionId} :meta :as job}]
  [:put job [:if-match (parse-long (:value version-id))]])

(defn- tx-ops [job other-resources]
  (into [(update-tx-op job)] (map (partial vector :create)) other-resources))

(def ^:private running-transitions
  #{["in-progress" "incremented"]
    ["on-hold" "paused"]
    ["on-hold" "orderly-shutdown"]
    ["cancelled" "requested"]
    ["completed" nil]
    ["failed" nil]})

(def ^:private on-hold-transitions
  #{["in-progress" "resumed"]
    ["cancelled" "finished"]
    ["failed" nil]})

(def ^:private transitions
  "The allowed status transitions of jobs.

  Maps the state of a job before an update to the set of states the job can
  have after the update. A state is a pair of the status of the job and its
  status reason, or its sub status if the job is cancelled.

  A job that isn't running, because it's ready or on-hold, is cancelled
  directly, so its cancellation is finished. The cancellation of a running job
  is only requested, so that its execution can finish it. A cancelled job can't
  fail anymore, because the status `cancelled` is a terminal state of a FHIR
  Task. A resumed job stays resumed until its next increment."
  {["ready" nil]
   #{["in-progress" "started"]
     ["cancelled" "finished"]
     ["failed" nil]}
   ["in-progress" "started"] running-transitions
   ["in-progress" "incremented"] running-transitions
   ["in-progress" "resumed"] running-transitions
   ["on-hold" "paused"] on-hold-transitions
   ["on-hold" "orderly-shutdown"] on-hold-transitions
   ["cancelled" "requested"] #{["cancelled" "finished"]}})

(defn- job-state
  "Returns the state of `job`, the pair of its status and its status reason,
  or its sub status if the job is cancelled."
  [{{status :value} :status :as job}]
  [status (if (= "cancelled" status) (cancelled-sub-status job) (status-reason job))])

(defn- state-str [[status reason]]
  (cond-> (str status) reason (str "/" reason)))

(defn- transition-conflict [{:keys [id]} from to]
  (let [from (state-str from)
        to (state-str to)]
    (ba/conflict
     (format "Job `%s` can't transition from `%s` to `%s`." id from to)
     ::js/action :transition-job
     :job/from from
     :job/to to)))

(defn- transition-conflict? [{::js/keys [action]}]
  (= :transition-job action))

(def ^:private bug-report-hint
  "This is a bug in Blaze. Please report it at https://github.com/samply/blaze/issues.")

(defn- handle-update-error
  "Returns the anomaly `e` of a failed update of a job tagged with the action
  `:update-job`, so that the job scheduler treats it as a job unable to update
  itself, because it was updated concurrently.

  A transition conflict keeps its own tag and is logged as error instead,
  because the transitions of a job are coded, so that a transition that isn't
  allowed is a bug. The job scheduler treats it like any other error of a job."
  [e]
  (if (transition-conflict? e)
    (do (log/error (str (::anom/message e) " " bug-report-hint))
        e)
    (assoc e ::js/action :update-job)))

(defn- check-transition
  "Returns `new-job` if `job` is allowed to transition into it or a conflict
  anomaly otherwise."
  [job new-job]
  (let [from (job-state job)
        to (job-state new-job)]
    (if (contains? (transitions from) to)
      new-job
      (transition-conflict job from to))))

(defn- pull-job* [db id]
  (d/pull db (d/resource-handle db "Task" id)))

(defn pull-job
  "Returns a CompletableFuture that will complete with the job with `id` in
  the database of `node` at `t`, or in the current database of `node` if not
  given, or will complete exceptionally with an anomaly in case of errors."
  ([node id]
   (d/with-db node #(pull-job* % id)))
  ([node t id]
   (d/with-sync-db node t #(pull-job* % id))))

(defn- transact-then-pull-job [node tx-ops id]
  (d/transact-then node tx-ops #(pull-job* % id)))

(defn- transact-update [node {:keys [id] :as job} new-job other-resources]
  (-> (if-ok [new-job (check-transition job new-job)]
        (transact-then-pull-job node (tx-ops new-job other-resources) id)
        ac/completed-future)
      (ac/exceptionally handle-update-error)))

(defn update-job+
  "Submits a transaction that updates `job` to a state as result of applying
  `f` to `job` and any supplied args. In addition to `job`, `other-resources`
  are also stored.

  Returns a CompletableFuture that will complete with the job after the
  transaction in case of success or will complete exceptionally with an anomaly
  in case of a transaction error or other errors.

  Fails with a conflict if the status transition of the job isn't allowed."
  {:arglists
   '([node job other-resources f]
     [node job other-resources f x]
     [node job other-resources f x y])}
  ([node job other-resources f]
   (transact-update node job (f job) other-resources))
  ([node job other-resources f x]
   (transact-update node job (f job x) other-resources))
  ([node job other-resources f x y]
   (transact-update node job (f job x y) other-resources)))

(defn update-job
  "Submits a transaction that updates `job` to a state as result of applying
  `f` to `job` and any supplied args.

  Returns a CompletableFuture that will complete with the job after the
  transaction in case of success or will complete exceptionally with an anomaly
  in case of a transaction error or other errors.

  Fails with a conflict if the status transition of the job isn't allowed."
  ([node job f]
   (update-job+ node job nil f))
  ([node job f x]
   (update-job+ node job nil f x)))

(declare update-job-with-retry*)

(defn- should-retry? [anomaly n i]
  (and (ba/conflict? anomaly) (= 412 (:http/status anomaly)) (< i n)))

(defn- delayed-executor [i]
  (ac/delayed-executor (impl/retry-delay-micros i (rand)) TimeUnit/MICROSECONDS))

(defn- maybe-retry [node n i id f]
  (fn [anomaly]
    (if (should-retry? anomaly n i)
      (-> (ac/supply-async #() (delayed-executor i))
          (ac/then-compose
           (fn [_] (update-job-with-retry* node n (inc i) id f))))
      (ac/completed-future anomaly))))

(defn- update-job-with-retry* [node n i id f]
  (-> (pull-job node id)
      (ac/then-compose
       #(if-ok [new-job (f %)
                new-job (check-transition % new-job)]
          (transact-then-pull-job node [(update-tx-op new-job)] id)
          ac/completed-future))
      (ac/exceptionally-compose (maybe-retry node n i id f))))

(defn update-job-with-retry
  "Submits a transaction that updates `job` to a state as result of applying
  `f` to `job` and any supplied args.

  Returns a CompletableFuture that will complete with the job after the
  transaction in case of success or will complete exceptionally with an anomaly
  in case of a transaction error or other errors.

  Fails with a conflict if the status transition of the job isn't allowed.
  Retries the update up to `n` times on concurrent update problems.

  Handles the error only once after all retries, so that a transition conflict
  is logged only once."
  [node n id f]
  (-> (update-job-with-retry* node n 0 id f)
      (ac/exceptionally handle-update-error)))

(defn ended?
  "Returns true if `job` has ended, because it's completed, failed or its
  cancellation is finished."
  [{:keys [status] :as job}]
  (case (:value status)
    ("completed" "failed") true
    "cancelled" (not= "requested" (cancelled-sub-status job))
    false))

(defn job-update-failed?
  "Returns true if `anomaly` is the result of an update of a job that failed,
  because the job was updated concurrently, or because the function updating
  the job returned a conflict.

  A transition conflict isn't a failed update in that sense, because it's a
  bug."
  {:arglists '([anomaly])}
  [{::js/keys [action] :as anomaly}]
  (and (ba/conflict? anomaly) (= :update-job action)))

(defn mark-running
  "Returns `running-jobs` with the job with `id` marked as running, unless it
  was already requested to stop.

  `running-jobs` is the map a job handler keeps of its running jobs. It maps
  the id of each job to false while it is running or to the reason the job was
  requested to stop, which is either :cancelled, :paused or :shutdown.

  The job can be cancelled or paused or the job scheduler can shut down while
  the job is started, so a stop request may arrive before the job is marked as
  running. Such a request must not be lost."
  [running-jobs id]
  (update running-jobs id #(or % false)))

(defn stopped-on-hold?
  "Returns true if the job with `id` in `running-jobs` was requested to stop
  because it was put on-hold, because it was paused or the job scheduler shuts
  down.

  The job scheduler has put such a job on-hold already, so it must not be
  updated."
  [running-jobs id]
  (contains? #{:paused :shutdown} (get running-jobs id)))

(defn finish-cancellation
  "Returns `job`, whose cancellation was requested, with its cancellation
  finished."
  [job]
  (assoc job :businessStatus cancellation-finished-sub-status))

(defn- add-error [job {::anom/keys [category message]}]
  (-> (add-output job "error-category" (type/string (name category)))
      (add-output "error" (type/string (or message "empty error message")))))

(defn fail-job
  "Returns `job` failed with the error `anomaly`.

  Finishes the cancellation of `job` instead, keeping the error, if its
  cancellation was requested, because a cancelled job can't fail anymore. The
  status `cancelled` is a terminal state of a FHIR Task."
  [job anomaly]
  (if (= "requested" (cancelled-sub-status job))
    (add-error (finish-cancellation job) anomaly)
    (-> (assoc job :status #fhir/code "failed")
        (dissoc :statusReason :businessStatus)
        (add-error anomaly))))

(defn async-status-url
  "Returns the URL of the async status endpoint of `job`.

  Takes the base URL from `request` and the optional context path from
  `context`."
  {:arglists '([context request job])}
  [{:keys [context-path]} {:blaze/keys [base-url]} {:keys [id]}]
  (str base-url context-path "/__async-status/" id))

(defmulti params
  "Returns the parameters of `job` as map or an anomaly if they are invalid.

  Job types that can be created by clients implement this. The map is the one
  the function creating jobs of that type takes, so default values aren't
  included."
  {:arglists '([job])}
  job-type)

(defmulti response-resource
  "Returns the resource the async status endpoint embeds in the response
  bundle entry of the completed `job` or nil if the job type doesn't provide
  one.

  Job types backing a FHIR operation implement this to return the operation
  response, usually a Parameters resource built from the job outputs."
  {:arglists '([job])}
  job-type)

(defmethod response-resource :default
  [_])
