(ns blaze.jepsen.resource-history
  "The resource history test over independent patients, checking the
  linearizability of the history of each patient on its own.

  Groups of threads work on one patient each. Splitting the threads keeps the
  number of operations that are concurrently pending on one history small. The
  cost of the linearizability check grows with the factorial of that number. So
  with all threads on one patient, the check sometimes runs out of memory."
  (:require
   [blaze.anomaly :as ba]
   [blaze.async.comp :as ac]
   [blaze.fhir-client :as fhir-client]
   [blaze.fhir.spec.type :as type]
   [blaze.fhir.structure-definition-repo]
   [blaze.jepsen.util :as u]
   [clojure.tools.logging :refer [info]]
   [integrant.core :as ig]
   [jepsen.checker :as checker]
   [jepsen.cli :as cli]
   [jepsen.client :as client]
   [jepsen.generator :as gen]
   [jepsen.independent :as independent]
   [jepsen.tests :as tests]
   [knossos.model :as model])
  (:import
   [knossos.model Model]))

(set! *warn-on-reflection* true)

(ig/init-key :blaze.fhir/structure-definition-repo {})

(defn read-history "Reads all history values." [_ _]
  {:type :invoke :f :read :value nil})

(defn add-history "Adds a random value to the history." [_ _]
  {:type :invoke :f :add :value (str (random-uuid))})

(defn reset-history "Resets the history to only its first value." [_ _]
  {:type :invoke :f :reset :value nil})

(defrecord History [values]
  Model
  (step [r op]
    (condp identical? (:f op)
      :add (History. (cons (:value op) values))
      :reset (History. (some-> (first values) list))
      :read (if (or (nil? (:value op))                      ; We don't know what the read was
                    (= values (:value op)))                 ; Read was a specific value
              r
              (model/inconsistent
               (str (pr-str values) "≠" (pr-str (:value op)))))))

  Object
  (toString [_] (pr-str values)))

(defn client-read-history [{:keys [base-uri] :as context} id]
  @(-> (fhir-client/history-instance base-uri "Patient" id context)
       (ac/then-apply
        (fn [versions]
          {:type :ok :value (map (comp :value :value first :identifier) versions)}))
       (ac/exceptionally
        (fn [e]
          {:type (if (ba/not-found? e) :ok :fail) :value nil}))))

(defn client-add-history [{:keys [base-uri] :as context} id value]
  @(-> (fhir-client/update
        base-uri
        {:fhir/type :fhir/Patient :id id
         :identifier [(type/identifier {:value (type/string value)})]}
        context)
       (ac/then-apply (constantly {:type :ok}))
       (ac/exceptionally (constantly {:type :fail}))))

(defn client-reset-history [{:keys [base-uri] :as context} id]
  @(-> (fhir-client/delete-history base-uri "Patient" id context)
       (ac/then-apply (constantly {:type :ok}))
       (ac/exceptionally (fn [e] (prn e) {:type :fail}))))

(def warm-up-num-ops
  "Number of add and read operations used to warm up the server and the client."
  1000)

(def warm-up-reset-interval
  "Number of add and read operations after which the history of the warm-up
  patient is reset.

  Bounds the cost of the reads which fetch the whole history and mirrors the
  workload which resets the history after every cycle of 120 operations."
  50)

(defn warm-up!
  "Warms up the server's history code paths and the client JVM by running add,
  read and reset operations against a throwaway patient."
  [context]
  (let [id (str (random-uuid))]
    (dotimes [i warm-up-num-ops]
      (client-add-history context id (str (random-uuid)))
      (client-read-history context id)
      (when (zero? (mod (inc i) warm-up-reset-interval))
        (client-reset-history context id)))))

(defn- patient-id
  "Returns the id of the patient of `key` in the test with `id`."
  [id key]
  (str id "-" key))

(defrecord Client [context]
  client/Client
  (open! [this _test node]
    (info "Open client on node" node)
    (update this :context merge (u/client-context node)))

  (setup! [this _test]
    (warm-up! context)
    this)

  (invoke! [_ test op]
    (let [[key value] (:value op)
          id (patient-id (:id test) key)]
      (case (:f op)
        :read (let [{:keys [type value]} (client-read-history context id)]
                (assoc op :type type :value (independent/tuple key value)))
        :add (merge op (client-add-history context id value))
        :reset (merge op (client-reset-history context id)))))

  (teardown! [this _test]
    this)

  (close! [_ _test]))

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
    :checker (independent/checker
              (checker/linearizable
               {:model (->History nil)
                :algorithm :linear}))
    :generator (->> (independent/concurrent-generator
                     (:threads-per-key opts)
                     (range)
                     (fn [_]
                       (->> (gen/mix [read-history add-history])
                            (gen/limit 120)
                            (gen/then (gen/once reset-history))
                            (gen/cycle))))
                    (gen/stagger (:delta-time opts))
                    (gen/nemesis [])
                    (gen/time-limit (:time-limit opts)))}
   opts))

(def cli-opts
  "Additional command line options."
  [[nil "--id ID" "The ID prefix of the patients to use." :default (str (random-uuid))]
   [nil "--delta-time s" "The duration between requests."
    :default 0.1
    :parse-fn parse-double]
   [nil "--threads-per-key n" "The number of threads working on one patient."
    :default 4
    :parse-fn parse-long]])

(defn -main
  "Handles command line arguments. Can either run a test, or a web server for
  browsing results."
  [& args]
  (cli/run! (cli/single-test-cmd {:test-fn blaze-test :opt-spec cli-opts})
            args))
