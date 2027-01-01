(ns blaze.jepsen.on-call
  "Takes doctors on and off call, checking that at least one of them is on call at
  any time.

  It uses the two ways described in `docs/consistency.md`, each with resources of
  its own:

   * role  - a doctor is on call if their PractitionerRole is active
   * group - a doctor is on call if they are a member of a single Group

  Each operation looks up who is on call and writes only if that is allowed,
  with the versions it found as precondition. So the operations have the format
  `blaze.jepsen.checker/preconditions` expects. The resources are the number of
  the doctor for the PractitionerRole and :group for the Group."
  (:require
   [blaze.async.comp :as ac :refer [do-sync]]
   [blaze.fhir-client :as fhir-client]
   [blaze.fhir.spec.type :as type]
   [blaze.jepsen.checker :as checker]
   [blaze.jepsen.util :as u]
   [clojure.tools.logging :refer [info]]
   [cognitect.anomalies :as anom]
   [jepsen.cli :as cli]
   [jepsen.client :as client]
   [jepsen.generator :as gen]
   [jepsen.random :as rand]
   [jepsen.tests :as tests]))

(def ^:private doctors
  "The numbers of the doctors.

  Few doctors make it likely that only one of them is on call."
  (range 3))

(defn- doctor-id [id-prefix doctor]
  (str id-prefix "-" doctor))

(defn- doctor-ref [id-prefix doctor]
  (str "Practitioner/" (doctor-id id-prefix doctor)))

;; ---- Resources --------------------------------------------------------------

(defn- practitioner [id-prefix doctor]
  {:fhir/type :fhir/Practitioner :id (doctor-id id-prefix doctor)})

(defn- role [id-prefix doctor active]
  {:fhir/type :fhir/PractitionerRole
   :id (doctor-id id-prefix doctor)
   :identifier [(type/identifier {:value (type/string id-prefix)})]
   :active (type/boolean active)})

(defn- member [id-prefix doctor]
  {:fhir/type :fhir.Group/member
   :entity (type/reference {:reference (type/string (doctor-ref id-prefix doctor))})})

(defn- group [id-prefix members]
  {:fhir/type :fhir/Group
   :id id-prefix
   :type #fhir/code "practitioner"
   :actual #fhir/boolean true
   :member (mapv #(member id-prefix %) (sort members))})

(defn- with-version
  "Lets the update of `resource` expect `version`."
  [resource version]
  (assoc resource :meta (type/meta {:versionId (type/id (str version))})))

(defn- put-entry
  "Returns an entry that updates `resource`, if given only if its current version
  is `expected-version`."
  ([{:fhir/keys [type] :keys [id] :as resource}]
   {:fhir/type :fhir.Bundle/entry
    :resource resource
    :request
    {:fhir/type :fhir.Bundle.entry/request
     :method #fhir/code "PUT"
     :url (type/uri (str (name type) "/" id))}})
  ([resource expected-version]
   (assoc-in (put-entry resource) [:request :ifMatch]
             (type/string (format "W/\"%d\"" expected-version)))))

;; ---- Writes -----------------------------------------------------------------

(defn- transact
  "Returns a CompletableFuture that completes with the version of the resource of
  the first of `entries` after executing them in one transaction."
  [{:keys [base-uri] :as context} entries]
  (do-sync [{[entry] :entry} (fhir-client/transact
                              base-uri
                              {:fhir/type :fhir/Bundle
                               :type #fhir/code "transaction"
                               :entry entries}
                              context)]
    (-> entry :response :etag :value u/etag-version)))

(defn- update-resource
  "Returns a CompletableFuture that completes with the new version of `resource`
  after updating it, if its current version is `expected-version`."
  [{:keys [base-uri] :as context} resource expected-version]
  (do-sync [resource (fhir-client/update
                      base-uri (with-version resource expected-version) context)]
    (u/version resource)))

(def ^:private refused
  "The completion of an operation whose lookup showed that it isn't allowed."
  (ac/completed-future {:type :ok :outcome :refused}))

(defn- precondition-failed?
  "Other conflicts have the same category, so only the message contains the
  status."
  [{::anom/keys [message]}]
  (= "Unexpected response status 412." message))

(defn- write-completion
  "Returns a CompletableFuture that completes with the completion of the write
  `future`, which completes with the version written."
  [future expected changes]
  (-> (do-sync [version future]
        {:type :ok :outcome :applied :expected expected :version version
         :changes changes})
      (ac/exceptionally
       (fn [e]
         (if (precondition-failed? e)
           {:type :ok :outcome :conflict :expected expected}
           ((u/error :info) e))))))

;; ---- Init -------------------------------------------------------------------

(defn init!
  "Creates all resources in one transaction, with all doctors on call.

  Returns the completion of the operation."
  [context id-prefix]
  (let [entries (-> [(put-entry (group id-prefix doctors))]
                    (into (map #(put-entry (role id-prefix % true))) doctors)
                    (into (map #(put-entry (practitioner id-prefix %))) doctors))]
    (u/await-completion
     context
     (write-completion (transact context entries) {}
                       (into {:group (set doctors)} (map (fn [doctor] [doctor true]))
                             doctors))
     (u/error :info))))

;; ---- PractitionerRoles ------------------------------------------------------

(defn- on-call-versions
  "Returns a CompletableFuture that completes with a map of each doctor on call to
  the version of their role."
  [{:keys [base-uri] :as context} id-prefix]
  (do-sync [roles (fhir-client/search-type
                   base-uri "PractitionerRole"
                   (assoc context :query-params {"identifier" id-prefix "active" "true"}))]
    (let [versions (into {} (map (juxt :id u/version)) roles)]
      (into {}
            (keep #(when-let [version (versions (doctor-id id-prefix %))] [% version]))
            doctors))))

(defn leave-role!
  "Takes `doctor` off call if another doctor is on call, in one transaction with
  the unchanged role of that doctor.

  Returns the completion of the operation."
  [context id-prefix doctor]
  (u/await-completion
   context
   (-> (on-call-versions context id-prefix)
       (ac/then-compose
        (fn [versions]
          (let [others (vec (keys (dissoc versions doctor)))]
            (if (and (versions doctor) (seq others))
              (let [other (rand/nth others)]
                (write-completion
                 (transact context
                           [(put-entry (role id-prefix doctor false) (versions doctor))
                            (put-entry (role id-prefix other true) (versions other))])
                 (select-keys versions [doctor other])
                 {doctor false}))
              refused)))))
   (u/error :info)))

(defn join-role!
  "Puts `doctor` on call.

  Returns the completion of the operation."
  [{:keys [base-uri] :as context} id-prefix doctor]
  (u/await-completion
   context
   (-> (fhir-client/read base-uri "PractitionerRole" (doctor-id id-prefix doctor) context)
       (ac/then-compose
        (fn [{:keys [active] :as current}]
          (if (:value active)
            refused
            (let [version (u/version current)]
              (write-completion
               (update-resource context (role id-prefix doctor true) version)
               {doctor version}
               {doctor true}))))))
   (u/error :info)))

;; ---- Group ------------------------------------------------------------------

(defn- members
  "Returns the set of doctors that are members of `group`."
  {:arglists '([id-prefix group])}
  [id-prefix {:keys [member]}]
  (let [refs (into #{} (map (comp :value :reference :entity)) member)]
    (into #{} (filter (comp refs #(doctor-ref id-prefix %))) doctors)))

(defn- change-group!
  "Updates the Group with the result of calling `change` with its members, if
  `allowed?` returns true for them.

  Returns the completion of the operation."
  [{:keys [base-uri] :as context} id-prefix allowed? change]
  (u/await-completion
   context
   (-> (fhir-client/read base-uri "Group" id-prefix context)
       (ac/then-compose
        (fn [current]
          (let [members (members id-prefix current)]
            (if (allowed? members)
              (let [version (u/version current)
                    new-members (change members)]
                (write-completion
                 (update-resource context (group id-prefix new-members) version)
                 {:group version}
                 {:group new-members}))
              refused)))))
   (u/error :info)))

(defn leave-group!
  "Takes `doctor` off call if another doctor is on call.

  Returns the completion of the operation."
  [context id-prefix doctor]
  (change-group! context id-prefix #(and (% doctor) (next %)) #(disj % doctor)))

(defn join-group!
  "Puts `doctor` on call.

  Returns the completion of the operation."
  [context id-prefix doctor]
  (change-group! context id-prefix #(not (% doctor)) #(conj % doctor)))

;; ---- Test -------------------------------------------------------------------

(defrecord Client [context]
  client/Client
  (open! [this _test node]
    (info "Open client on node" node)
    (update this :context merge (u/client-context node)))

  (setup! [this _test]
    this)

  (invoke! [_ {:keys [id]} {:keys [f value] :as op}]
    (merge
     op
     (case f
       :init (init! context id)
       :leave-role (leave-role! context id value)
       :join-role (join-role! context id value)
       :leave-group (leave-group! context id value)
       :join-group (join-group! context id value))))

  (teardown! [this _test]
    this)

  (close! [_ _test]))

(def ^:private kinds
  [:leave-role :join-role :leave-group :join-group])

(defn- change-op
  "Returns a change of a random doctor of a random kind.

  It's a generator function, which is called for each operation."
  [_ _]
  {:type :invoke :f (rand/nth kinds) :value (rand/nth (vec doctors))})

(defn- operations
  "Returns a generator that first creates all resources and changes who is on call
  after that completed."
  []
  (gen/phases
   (gen/once {:type :invoke :f :init})
   change-op))

(defn- somebody-on-call?
  "Returns true if at least one doctor is on call in each of the two ways, given
  the `contents` of all resources."
  [contents]
  (and (some contents doctors) (seq (:group contents))))

(defn blaze-test
  "Given an options map from the command line runner (e.g. :nodes, :ssh,
  :concurrency, ...), constructs a test map."
  [opts]
  (merge
   tests/noop-test
   {:pure-generators true
    :name "on-call"
    :remote (u/->Remote)
    :client (->Client {})
    :logging u/logging
    :checker (checker/preconditions-checker (set kinds) :init somebody-on-call?)
    :generator (->> (operations)
                    (gen/stagger (:delta-time opts))
                    (gen/nemesis [])
                    (gen/time-limit (:time-limit opts)))}
   opts))

(def cli-opts
  "Additional command line options."
  [[nil "--id ID" "The ID prefix of the resources to use." :default (str (random-uuid))]
   [nil "--delta-time s" "The duration between requests."
    :default 0.1
    :parse-fn parse-double]])

(defn -main
  "Handles command line arguments. Can either run a test, or a web server for
  browsing results."
  [& args]
  (cli/run! (cli/single-test-cmd {:test-fn blaze-test :opt-spec cli-opts})
            args))
