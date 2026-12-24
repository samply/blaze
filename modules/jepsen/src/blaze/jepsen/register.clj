(ns blaze.jepsen.register
  (:refer-clojure :exclude [read])
  (:require
   [blaze.anomaly :as ba]
   [blaze.async.comp :refer [do-sync]]
   [blaze.fhir-client :as fhir-client]
   [blaze.fhir.spec.type :as type]
   [blaze.fhir.structure-definition-repo]
   [blaze.jepsen.checker :as checker]
   [blaze.jepsen.util :as u]
   [clojure.tools.logging :refer [info]]
   [cognitect.anomalies :as anom]
   [jepsen.checker :refer [compose]]
   [jepsen.cli :as cli]
   [jepsen.client :as client]
   [jepsen.generator :as gen]
   [jepsen.nemesis :as nemesis]
   [jepsen.tests :as tests]))

(defn- r [_ _]
  {:type :invoke :f :read :value nil})

(defn reads-and-writes
  "Returns a generator that mixes reads and writes with ascending values from
  `start`."
  [start]
  (gen/mix [r (u/writes start)]))

(defn read
  "Reads the patient with `id`.

  Returns the completion of the operation with the :version of the patient, which
  is 0 if there is none, and its :value."
  [{:keys [base-uri] :as context} id]
  (u/await-completion
   context
   (do-sync [patient (fhir-client/read base-uri "Patient" id context)]
     {:type :ok :version (u/version patient)
      :value (-> patient :multipleBirth :value)})
   (fn [e]
     (if (ba/not-found? e)
       {:type :ok :version 0 :value nil}
       ((u/error :fail) e)))))

(defn- build-patient [id value]
  {:fhir/type :fhir/Patient :id id :multipleBirth (type/integer value)})

(defn- update-patient [{:keys [base-uri] :as context} id value]
  (do-sync [patient (fhir-client/update base-uri (build-patient id value) context)]
    {:type :ok :version (u/version patient)}))

(defn- transact-patient [{:keys [base-uri] :as context} id value]
  (do-sync [bundle (fhir-client/transact
                    base-uri
                    {:fhir/type :fhir/Bundle
                     :type #fhir/code "transaction"
                     :entry
                     [{:fhir/type :fhir.Bundle/entry
                       :resource (build-patient id value)
                       :request
                       {:fhir/type :fhir.Bundle.entry/request
                        :method #fhir/code "PUT"
                        :url (type/uri (str "Patient/" id))}}]}
                    context)]
    {:type :ok
     :version (-> bundle :entry first :response :etag :value u/etag-version)}))

(defn write!
  "Writes `value` to the patient with `id`, even values by an update and odd ones
  by a transaction.

  Returns the completion of the operation with the :version written."
  [context id value]
  (u/await-completion
   context
   (if (even? value)
     (update-patient context id value)
     (transact-patient context id value))
   (u/error :info)))

(defn failing-write!
  "Tries to write an observation of a patient that doesn't exist.

  Returns `{:value :rejected}` if Blaze rejected it, as it has to, or the :error
  otherwise."
  [{:keys [base-uri] :as context}]
  (u/await-completion
   context
   (do-sync [_ (fhir-client/update
                base-uri
                {:fhir/type :fhir/Observation :id "0"
                 :subject (type/reference {:reference (type/string (str "Patient/" (random-uuid)))})}
                context)]
     {:error "The write wasn't rejected."})
   (fn [{::anom/keys [message] :as e}]
     (if (ba/conflict? e)
       {:value :rejected}
       {:error message}))))

(defrecord Client [context]
  client/Client
  (open! [this _test node]
    (info "Open client on node" node)
    (update this :context merge (u/client-context node)))

  (setup! [this _test]
    this)

  (invoke! [_ test op]
    (case (:f op)
      :read (merge op (read context (:id test)))
      :write (merge op (write! context (:id test) (:value op)))))

  (teardown! [this _test]
    this)

  (close! [_ _test]))

(defn trash-sender
  "Returns a nemesis that sends failing writes to the Blaze running on `node`."
  [node]
  (let [context (u/client-context node)]
    (reify nemesis/Nemesis
      (setup! [this _] this)

      (invoke! [_ _ op]
        (case (:f op)
          :failing-write (merge op (failing-write! context))))

      (teardown! [_ _]))))

(defn blaze-test
  "Given an options map from the command line runner (e.g. :nodes, :ssh,
  :concurrency, ...), constructs a test map."
  [opts]
  (merge
   tests/noop-test
   {:pure-generators true
    :name "register"
    :remote (u/->Remote)
    :client (->Client {})
    :nemesis (trash-sender (first (:nodes opts)))
    :logging u/logging
    :checker (compose
              {:version-order (checker/version-order)
               :operations (checker/operations #{:read :write})
               :failing-writes (checker/failing-writes)})
    :generator (->> (reads-and-writes 0)
                    (gen/stagger (:delta-time opts))
                    (gen/nemesis
                     (cycle
                      [{:type :info, :f :failing-write}
                       (gen/sleep 1)]))
                    (gen/time-limit (:time-limit opts)))}
   opts))

(def cli-opts
  "Additional command line options."
  [[nil "--id ID" "The ID of the patient to use." :default (str (random-uuid))]
   [nil "--delta-time s" "The duration between requests."
    :default 0.1
    :parse-fn parse-double]])

(defn -main
  "Handles command line arguments. Can either run a test, or a web server for
  browsing results."
  [& args]
  (cli/run! (cli/single-test-cmd {:test-fn blaze-test :opt-spec cli-opts})
            args))
