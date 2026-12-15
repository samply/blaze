(ns blaze.admin-api
  (:refer-clojure :exclude [str])
  (:require
   [blaze.admin-api.spec]
   [blaze.admin-api.validator :as validator]
   [blaze.admin-api.validator.spec]
   [blaze.anomaly :as ba :refer [if-ok]]
   [blaze.async.comp :as ac :refer [do-sync]]
   [blaze.db.impl.index.patient-last-change :as plc]
   [blaze.db.kv :as kv]
   [blaze.db.kv.rocksdb :as rocksdb]
   [blaze.elm.expression :as-alias expr]
   [blaze.elm.expression.cache :as ec]
   [blaze.elm.expression.cache.bloom-filter :as-alias bloom-filter]
   [blaze.elm.expression.spec]
   [blaze.fhir.canonical :as canonical]
   [blaze.fhir.parsing-context.spec]
   [blaze.fhir.response.create :as create-response]
   [blaze.fhir.spec :as fhir-spec]
   [blaze.fhir.writing-context.spec]
   [blaze.handler.fhir.util :as fhir-util]
   [blaze.handler.util :as handler-util]
   [blaze.interaction.util :as iu]
   [blaze.job-scheduler :as js]
   [blaze.job-scheduler.spec]
   [blaze.job.canonical :as jc]
   [blaze.job.re-index]
   [blaze.middleware.auth-guard :as auth-guard]
   [blaze.middleware.fhir.auth-guard :as fhir-auth-guard]
   [blaze.middleware.fhir.db :as db]
   [blaze.middleware.fhir.id :as id]
   [blaze.middleware.fhir.output :as fhir-output]
   [blaze.middleware.fhir.resource :as resource]
   [blaze.middleware.link-headers :as link-headers]
   [blaze.middleware.output :as output]
   [blaze.module :as m]
   [blaze.spec]
   [blaze.util :refer [str]]
   [clojure.spec.alpha :as s]
   [integrant.core :as ig]
   [jsonista.core :as j]
   [reitit.ring]
   [reitit.ring.spec]
   [ring.util.response :as ring]
   [taoensso.timbre :as log])
  (:import
   [com.google.common.base CaseFormat]
   [java.io File]
   [java.nio.file Files]))

(set! *warn-on-reflection* true)

(defn- root-handler [{:keys [settings features]}]
  (fn [_]
    (-> (ring/response {:settings settings :features features})
        (ac/completed-future))))

(defn- block-cache [long-property]
  (if-ok [capacity (long-property "rocksdb.block-cache-capacity")
          usage (long-property "rocksdb.block-cache-usage")]
    {:capacity capacity
     :usage usage}
    (constantly nil)))

(defn- database-stats [[db-name db]]
  (let [long-property (partial rocksdb/long-property db)
        agg-long-property (partial rocksdb/agg-long-property db)]
    {:name db-name
     :estimate-live-data-size (agg-long-property "rocksdb.estimate-live-data-size")
     :usable-space (.getUsableSpace (Files/getFileStore (.toPath (File. ^String (rocksdb/path db)))))
     :block-cache (block-cache long-property)
     :compactions
     {:pending (long-property "rocksdb.compaction-pending")
      :running (long-property "rocksdb.num-running-compactions")}}))

(defn- databases-handler [dbs]
  (fn [_]
    (-> (ring/response (mapv database-stats dbs))
        (ac/completed-future))))

(def ^:private db-stats-handler
  (fn [{:keys [db] {db-name :db} :path-params}]
    (-> (ring/response (database-stats [db-name db]))
        (ac/completed-future))))

(defn- column-family-data [db column-family]
  (let [long-property (partial rocksdb/long-property db column-family)]
    {:name (name column-family)
     :estimate-num-keys (kv/estimate-num-keys db column-family)
     :estimate-live-data-size (long-property "rocksdb.estimate-live-data-size")
     :live-sst-files-size (long-property "rocksdb.live-sst-files-size")
     :size-all-mem-tables (long-property "rocksdb.size-all-mem-tables")}))

(def ^:private column-families-handler
  (fn [{:keys [db]}]
    (-> (mapv (partial column-family-data db) (rocksdb/column-families db))
        (ring/response)
        (ac/completed-future))))

(defn- column-family-state-not-found-msg [db-name column-family]
  (format "The state of the column family `%s` in database `%s` was not found." column-family db-name))

(defn- column-family-state-not-found [db-name column-family]
  (ring/not-found {:msg (column-family-state-not-found-msg db-name column-family)}))

(def ^:private cf-state-handler
  (fn [{:keys [db] {db-name :db :keys [column-family]} :path-params}]
    (-> (if (and (= "index" db-name) (= "patient-last-change-index" column-family))
          (ring/response (plc/state db))
          (column-family-state-not-found db-name column-family))
        (ac/completed-future))))

(defn- column-family-not-found-msg [db-name column-family]
  (format "The column family `%s` in database `%s` was not found." column-family db-name))

(defn- column-family-not-found [db-name column-family]
  (ring/not-found {:msg (column-family-not-found-msg db-name column-family)}))

(def ^:private cf-metadata-handler
  (fn [{:keys [db] {db-name :db :keys [column-family]} :path-params}]
    (-> (if-ok [metadata (rocksdb/column-family-meta-data db (keyword column-family))]
          (ring/response metadata)
          (fn [_] (column-family-not-found db-name column-family)))
        (ac/completed-future))))

(def ^:private cf-tables-handler
  (fn [{:keys [db] {db-name :db :keys [column-family]} :path-params}]
    (-> (if-ok [tables (rocksdb/tables db (keyword column-family))]
          (ring/response tables)
          (fn [_] (column-family-not-found db-name column-family)))
        (ac/completed-future))))

(defn- db-not-found [db-name]
  (ring/not-found {:msg (format "The database `%s` was not found." db-name)}))

(def ^:private wrap-dbs-db
  {:name :wrap-dbs-db
   :wrap (fn [handler dbs]
           (fn [{{db-name :db} :path-params :as request}]
             (if-let [db (dbs db-name)]
               (handler (assoc request :db db))
               (-> (db-not-found db-name)
                   (ac/completed-future)))))})

(defn- wrap-json-output
  "Middleware to output data (not resources) in JSON."
  [opts]
  (let [object-mapper (j/object-mapper opts)]
    (fn [handler]
      (fn [request]
        (do-sync [response (handler request)]
          (output/handle-response object-mapper response))))))

(defn- wrap-fhir-output
  "Middleware to output FHIR resources in JSON or XML."
  [handler writing-context]
  (fn [request]
    (do-sync [response (handler request)]
      (fhir-output/handle-response writing-context {} request response))))

(defmulti ^:private output-middleware
  "Returns the output middleware of the route with `route-data`, which takes a
  handler and a writing context.

  Dispatches on the :response-type of `route-data`."
  {:arglists '([route-data])}
  :response-type)

(defmethod output-middleware :json
  [{:response-type.json/keys [opts]}]
  (fn [handler _writing-context]
    ((wrap-json-output opts) handler)))

(defmethod output-middleware :fhir [_]
  wrap-fhir-output)

(def ^:private wrap-output
  {:name :output
   :compile (fn [route-data _] (output-middleware route-data))})

(defmulti ^:private auth-guard-middleware
  "Returns the auth guard middleware of the route with `route-data`.

  Dispatches on the :response-type of `route-data`."
  {:arglists '([route-data])}
  :response-type)

(defmethod auth-guard-middleware :json [_]
  auth-guard/wrap-auth-guard)

(defmethod auth-guard-middleware :fhir [_]
  fhir-auth-guard/wrap-auth-guard)

(def ^:private wrap-auth-guard
  {:name :auth-guard
   :compile (fn [route-data _] (auth-guard-middleware route-data))})

(def ^:private wrap-db
  {:name :db
   :wrap db/wrap-db})

(def ^:private wrap-invalid-id
  {:name :invalid-id
   :wrap id/wrap-invalid-id})

(def ^:private wrap-resource
  {:name :resource
   :wrap resource/wrap-resource})

(def ^:private wrap-link-headers
  {:name :link-headers
   :wrap link-headers/wrap-link-headers})

(def ^:private allowed-profiles
  (into #{}
        (mapcat #(canonical/urls (str "StructureDefinition/" %)))
        ["AsyncInteractionJob" "CompactJob" "DiskPerfJob" "ReIndexJob"]))

(defn- check-profile [resource]
  (if (some allowed-profiles (map :value (-> resource :meta :profile)))
    resource
    (ba/incorrect
     "No allowed profile found."
     :outcome
     {:fhir/type :fhir/OperationOutcome
      :issue
      [{:fhir/type :fhir.OperationOutcome/issue
        :severity #fhir/code "error"
        :code #fhir/code "value"
        :details #fhir/CodeableConcept
                  {:text #fhir/string "No allowed profile found."}}]})))

(defn- validate [validator writing-context resource]
  (->> (fhir-spec/write-json-as-string writing-context resource)
       (validator/validate validator)))

(defn- error-issues [outcome]
  (update outcome :issue (partial filterv (comp #{"error"} :value :severity))))

(def ^:private wrap-validate-job
  {:name :wrap-validate-job
   :wrap (fn [handler validator writing-context]
           (fn [{:keys [body] :as request}]
             (if-ok [body (check-profile body)]
               (let [outcome (error-issues (validate validator writing-context body))]
                 (if (seq (:issue outcome))
                   (ac/completed-future (ring/bad-request outcome))
                   (handler request)))
               #(ac/completed-future (ring/bad-request (:outcome %))))))})

(defn wrap-error* [handler]
  (fn [request]
    (-> (handler request)
        (ac/exceptionally handler-util/error-response))))

(def ^:private wrap-error
  {:name :wrap-error
   :wrap wrap-error*})

(defn- camel [s]
  (.to CaseFormat/LOWER_HYPHEN CaseFormat/LOWER_CAMEL s))

(defn- router
  [{:keys [context-path admin-node validator parsing-context writing-context
           auth-backends dbs create-job-handler read-job-handler
           history-job-handler search-type-job-handler pause-job-handler
           resume-job-handler cancel-job-handler cql-cache-stats-handler
           cql-bloom-filters-handler]
    :or {context-path ""}
    :as context}]
  (reitit.ring/router
   [""
    {:middleware
     (cond-> [[wrap-output writing-context]]
       (seq auth-backends)
       (conj wrap-auth-guard))
     :response-type :json
     :response-type.json/opts {:encode-key-fn (comp camel name)}}
    [""
     {:get
      {:handler (root-handler context)}}]
    ["/dbs"
     {}
     [""
      {:get
       {:handler (databases-handler dbs)
        :summary "Fetch the list of all database names."}}]
     ["/{db}"
      {:middleware [[wrap-dbs-db dbs]]}
      ["/stats"
       {:get
        {:handler db-stats-handler
         :summary "Fetch stats of a database."}}]
      ["/column-families"
       {}
       [""
        {:get
         {:handler column-families-handler
          :summary "Fetch the list of all column families of a database."}}]
       ["/{column-family}"
        {}
        ["/state"
         {:get
          {:handler cf-state-handler
           :summary "Fetch the state of a column family of a database."}}]
        ["/metadata"
         {:get
          {:handler cf-metadata-handler
           :summary "Fetch the metadata of a column family of a database."}}]
        ["/tables"
         {:get
          {:handler cf-tables-handler
           :summary "Fetch the list of all tables of a column family of a database."}}]]]]]
    ["/Task"
     {:fhir.resource/type "Task"
      :response-type :fhir
      :middleware [wrap-error]}
     [""
      {:name :Task/type
       :get
       {:middleware [[wrap-db admin-node]]
        :handler search-type-job-handler}
       :post
       {:middleware [[wrap-resource parsing-context "Task"]
                     [wrap-validate-job validator writing-context]]
        :handler create-job-handler}}]
     ["/{id}"
      {:middleware [wrap-invalid-id]}
      [""
       {:get
        {:middleware [[wrap-db admin-node]]
         :handler read-job-handler}}]
      ["/_history"
       {:get
        {:middleware [[wrap-db admin-node]
                      wrap-link-headers]
         :handler history-job-handler}}]
      ["/$pause"
       {:post
        {:handler pause-job-handler}}]
      ["/$resume"
       {:post
        {:handler resume-job-handler}}]
      ["/$cancel"
       {:post
        {:handler cancel-job-handler}}]]]
    ["/cql"
     {}
     ["/cache-stats"
      {:get
       {:handler cql-cache-stats-handler
        :summary "Fetch CQL cache stats."}}]
     ["/bloom-filters"
      {:get
       {:handler cql-bloom-filters-handler
        :summary "Fetch the list of all CQL Bloom filters."}}]]]
   {:path (str context-path "/__admin")
    :syntax :bracket}))

(defn- create-job-handler [job-scheduler]
  (fn [{:keys [body] :as request}]
    (do-sync [job (js/create-job job-scheduler (jc/canonicalize (iu/strip-meta body)))]
      (let [{:blaze.db/keys [tx]} (meta job)]
        (-> (ring/response job)
            (ring/status 201)
            (ring/header "Last-Modified" (fhir-util/last-modified tx))
            (ring/header "ETag" (fhir-util/etag tx))
            (create-response/location-header request "Task" (:id job)
                                             (str (:blaze.db/t tx))))))))

(defn- job-action-handler [job-scheduler f]
  (fn [{{:keys [id]} :path-params}]
    (do-sync [job (f job-scheduler id)]
      (let [{:blaze.db/keys [tx]} (meta job)]
        (-> (ring/response job)
            (ring/header "Last-Modified" (fhir-util/last-modified tx))
            (ring/header "ETag" (fhir-util/etag tx)))))))

(def ^:private bloom-filter-xf
  (comp
   (take 100)
   (map
    #(select-keys % [::bloom-filter/hash ::bloom-filter/t ::bloom-filter/expr-form
                     ::bloom-filter/patient-count ::bloom-filter/mem-size]))
   (map #(update % ::bloom-filter/hash str))))

(defn- cql-cache-stats-handler [{::expr/keys [cache]}]
  (if cache
    (fn [_]
      (-> (ring/response {:total (ec/total cache)})
          (ac/completed-future)))
    (fn [_]
      (-> (ring/not-found {:msg "The feature \"CQL Expression Cache\" is disabled."})
          (ac/completed-future)))))

(defn- cql-bloom-filters-handler [{::expr/keys [cache]}]
  (if cache
    (fn [_]
      (-> (ring/response (into [] bloom-filter-xf (ec/list-by-t cache)))
          (ac/completed-future)))
    (fn [_]
      (-> (ring/not-found {:msg "The feature \"CQL Expression Cache\" is disabled."})
          (ac/completed-future)))))

(defmethod m/pre-init-spec :blaze/admin-api [_]
  (s/keys :req-un [:blaze/context-path ::admin-node :blaze.admin-api/validator
                   :blaze.fhir/parsing-context :blaze.fhir/writing-context
                   :blaze/job-scheduler ::read-job-handler
                   ::history-job-handler ::search-type-job-handler ::settings
                   ::features]
          :opt [::dbs ::expr/cache]
          :opt-un [::auth-backends]))

(defn- not-found-handler [{:keys [uri]}]
  (-> (ring/not-found {"uri" uri})
      (ac/completed-future)))

(defmethod ig/init-key :blaze/admin-api
  [_ {:keys [job-scheduler auth-backends] :as config}]
  (log/info "Init Admin endpoint")
  (reitit.ring/ring-handler
   (router (assoc config
                  :create-job-handler (create-job-handler job-scheduler)
                  :pause-job-handler (job-action-handler job-scheduler js/pause-job)
                  :resume-job-handler (job-action-handler job-scheduler js/resume-job)
                  :cancel-job-handler (job-action-handler job-scheduler js/cancel-job)
                  :cql-cache-stats-handler (cql-cache-stats-handler config)
                  :cql-bloom-filters-handler (cql-bloom-filters-handler config)))
   ((wrap-json-output {})
    (cond-> not-found-handler
      (seq auth-backends)
      auth-guard/wrap-auth-guard))))
