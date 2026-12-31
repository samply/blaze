(ns blaze.jepsen.multi-patient
  "Writes several patients in one transaction and reads several of them on a
  single database state, checking that the transactions are strictly
  serializable.

  The values of the operations have the format of `elle.rw-register`, vectors of
  `[:w key value]` or `[:r key value]` tuples, where the key is the number of the
  patient."
  (:require
   [blaze.anomaly :as ba]
   [blaze.async.comp :refer [do-sync]]
   [blaze.fhir-client :as fhir-client]
   [blaze.fhir.spec.type :as type]
   [blaze.jepsen.checker :as checker]
   [blaze.jepsen.util :as u]
   [clojure.string :as str]
   [clojure.tools.logging :refer [info]]
   [jepsen.cli :as cli]
   [jepsen.client :as client]
   [jepsen.generator :as gen]
   [jepsen.random :as rand]
   [jepsen.tests :as tests]))

(def ^:private num-patients
  "Few patients make it likely that transactions overlap."
  5)

(defn- patient-id [id-prefix key]
  (str id-prefix "-" key))

(defn- request [method id]
  {:fhir/type :fhir.Bundle.entry/request
   :method (type/code method)
   :url (type/uri (str "Patient/" id))})

(defn- write-entry [id-prefix [_ key value]]
  (let [id (patient-id id-prefix key)]
    {:fhir/type :fhir.Bundle/entry
     :resource {:fhir/type :fhir/Patient :id id :multipleBirth (type/integer value)}
     :request (request "PUT" id)}))

(defn- read-entry [id-prefix [_ key]]
  {:fhir/type :fhir.Bundle/entry
   :request (request "GET" (patient-id id-prefix key))})

(defn- bundle [type entries]
  {:fhir/type :fhir/Bundle :type (type/code type) :entry entries})

(defn write!
  "Writes the patients of `mops` in one transaction.

  Returns the completion of the operation with the :versions written."
  [{:keys [base-uri] :as context} id-prefix mops]
  (u/await-completion
   context
   (do-sync [{entries :entry} (fhir-client/transact
                               base-uri
                               (bundle "transaction" (mapv #(write-entry id-prefix %) mops))
                               context)]
     {:type :ok
      :versions (mapv (comp u/etag-version :value :etag :response) entries)})
   (u/error :info)))

(defn- read-completion
  "Returns the completion of a read of `mops` with `patients` as result.

  A missing patient has no value and version 0."
  [id-prefix mops patients]
  (let [patients (into {} (map (juxt :id identity)) patients)
        results (mapv (fn [[_ key]] (patients (patient-id id-prefix key))) mops)]
    {:type :ok
     :value (mapv (fn [[f key] patient] [f key (-> patient :multipleBirth :value)])
                  mops results)
     :versions (mapv #(if % (u/version %) 0) results)}))

(defn- check-status
  "Throws an anomaly if `entry` has a status other than 200 or 404."
  [{{{status :value} :status} :response}]
  (when-not (#{"200" "404"} status)
    (ba/throw-anom (ba/fault (format "Unexpected response status %s." status)))))

(defn read-bundle
  "Reads the patients of `mops` with a bundle of `bundle-type` containing only
  reads.

  Returns the completion of the operation with the :versions and values of the
  patients."
  [{:keys [base-uri] :as context} bundle-type id-prefix mops]
  (u/await-completion
   context
   (do-sync [{entries :entry} (fhir-client/transact
                               base-uri
                               (bundle bundle-type (mapv #(read-entry id-prefix %) mops))
                               context)]
     (run! check-status entries)
     (read-completion id-prefix mops (keep :resource entries)))
   (u/error :fail)))

(defn read-search
  "Reads the patients of `mops` with a search for their ids and additional
  `query-params`, following the links to further pages.

  Returns the completion of the operation with the :versions and values of the
  patients."
  [{:keys [base-uri] :as context} query-params id-prefix mops]
  (let [ids (str/join "," (map (fn [[_ key]] (patient-id id-prefix key)) mops))]
    (u/await-completion
     context
     (do-sync [patients (fhir-client/search-type
                         base-uri "Patient"
                         (assoc context :query-params (assoc query-params "_id" ids)))]
       (read-completion id-prefix mops patients))
     (u/error :fail))))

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
       :write (write! context id value)
       :read-transaction (read-bundle context "transaction" id value)
       :read-batch (read-bundle context "batch" id value)
       :read-search (read-search context {} id value)
       :read-pages (read-search context {"_count" 1} id value))))

  (teardown! [this _test]
    this)

  (close! [_ _test]))

(def ^:private read-kinds
  [:read-transaction :read-batch :read-search :read-pages])

(defn- random-keys
  "Returns the keys of 2 to `num-patients` patients in random order."
  []
  (take (rand/long 2 (inc num-patients)) (rand/shuffle (vec (range num-patients)))))

(defn- write-op [keys value]
  {:type :invoke :f :write :value (mapv (fn [key] [:w key value]) keys)})

(defn- read-op
  "Returns a read of random patients of a random kind.

  It's a generator function, which is called for each operation."
  [_ _]
  {:type :invoke :f (rand/nth read-kinds)
   :value (mapv (fn [key] [:r key nil]) (random-keys))})

(defn- writes
  "Returns a generator of writes to random patients with ascending values from
  `start`.

  A write needs a value of its own, because the checker identifies writes by
  value and Blaze doesn't create a new version if the value doesn't change."
  [start]
  (map #(write-op (random-keys) %) (iterate inc start)))

(defn- operations
  "Returns a generator that first writes all patients, so that every read finds
  its patients, and mixes writes and reads after that write completed."
  []
  (gen/phases
   (gen/once (write-op (range num-patients) 0))
   (gen/mix [read-op (writes 1)])))

(defn blaze-test
  "Given an options map from the command line runner (e.g. :nodes, :ssh,
  :concurrency, ...), constructs a test map."
  [opts]
  (merge
   tests/noop-test
   {:pure-generators true
    :name "multi-patient"
    :remote (u/->Remote)
    :client (->Client {})
    :logging u/logging
    :checker (checker/transactions-checker (into #{:write} read-kinds))
    :generator (->> (operations)
                    (gen/stagger (:delta-time opts))
                    (gen/nemesis [])
                    (gen/time-limit (:time-limit opts)))}
   opts))

(def cli-opts
  "Additional command line options."
  [[nil "--id ID" "The ID prefix of the patients to use." :default (str (random-uuid))]
   [nil "--delta-time s" "The duration between requests."
    :default 0.1
    :parse-fn parse-double]])

(defn -main
  "Handles command line arguments. Can either run a test, or a web server for
  browsing results."
  [& args]
  (cli/run! (cli/single-test-cmd {:test-fn blaze-test :opt-spec cli-opts})
            args))
