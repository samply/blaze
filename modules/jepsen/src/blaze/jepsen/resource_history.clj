(ns blaze.jepsen.resource-history
  "Writes one patient, reads its history and resets it by deleting the old
  versions."
  (:refer-clojure :exclude [read reset!])
  (:require
   [blaze.anomaly :as ba]
   [blaze.async.comp :refer [do-sync]]
   [blaze.fhir-client :as fhir-client]
   [blaze.jepsen.checker :as checker]
   [blaze.jepsen.register :as register]
   [blaze.jepsen.util :as u]
   [clojure.tools.logging :refer [info]]
   [jepsen.cli :as cli]
   [jepsen.client :as client]
   [jepsen.generator :as gen]
   [jepsen.random :as rand]
   [jepsen.tests :as tests]))

(defn read
  "Reads the history of the patient with `id`.

  Returns the completion of the operation with all :versions, newest first, and
  their values as :value. Both are empty if there is no patient."
  [{:keys [base-uri] :as context} id]
  (u/await-completion
   context
   (do-sync [patients (fhir-client/history-instance base-uri "Patient" id context)]
     {:type :ok :versions (mapv u/version patients)
      :value (mapv (comp :value :multipleBirth) patients)})
   (fn [e]
     (if (ba/not-found? e)
       {:type :ok :versions [] :value []}
       ((u/error :fail) e)))))

(defn reset!
  "Deletes the old versions of the patient with `id`.

  Returns the completion of the operation with the `t` of the last change of the
  history as :version, which is 0 if there is no patient."
  [{:keys [base-uri] :as context} id]
  (u/await-completion
   context
   (do-sync [etag (fhir-client/delete-history base-uri "Patient" id context)]
     {:type :ok :version (if etag (u/etag-version etag) 0)})
   (u/error :info)))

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
      :write (merge op (register/write! context (:id test) (:value op)))
      :reset (merge op (reset! context (:id test)))))

  (teardown! [this _test]
    this)

  (close! [_ _test]))

(def ^:private reset-probability
  "The probability that an operation is a reset.

  High enough for resets to overlap with each other, but low enough for reads to
  see many versions."
  (/ 1.0 60))

(def ^:private max-reset-interval
  "The maximum number of reads and writes before the next reset.

  Keeps the history small, because each read fetches all of it, but lets it
  exceed one page of 50 versions."
  240)

(defn- reset-interval
  "Returns a random number of reads and writes before the next reset."
  []
  (min max-reset-interval (rand/geometric reset-probability)))

(defn- operations
  "Returns a generator of reads and writes with resets at random in between,
  without waiting for operations still running."
  []
  (mapcat
   (fn [n]
     [(gen/limit (reset-interval)
                 (register/reads-and-writes (* n max-reset-interval)))
      (gen/once {:type :invoke :f :reset :value nil})])
   (range)))

(defn blaze-test
  "Given an options map from the command line runner (e.g. :nodes, :ssh,
  :concurrency, ...), constructs a test map."
  [opts]
  (merge
   tests/noop-test
   {:pure-generators true
    :name "resource-history"
    :remote (u/->Remote)
    :client (->Client {})
    :logging u/logging
    :checker (checker/checker #{:read :write :reset})
    :generator (->> (operations)
                    (gen/stagger (:delta-time opts))
                    (gen/nemesis [])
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
