(ns blaze.admin-api-test
  (:require
   [blaze.admin-api :as admin-api]
   [blaze.anomaly :as ba]
   [blaze.async.comp :as ac :refer [do-sync]]
   [blaze.auth.protocols :as ap]
   [blaze.db.api :as d]
   [blaze.db.api-stub]
   [blaze.db.impl.index.patient-last-change :as plc]
   [blaze.db.kv :as kv]
   [blaze.db.kv-spec]
   [blaze.db.kv.rocksdb :as rocksdb]
   [blaze.db.node :as node]
   [blaze.db.resource-cache]
   [blaze.db.resource-store :as rs]
   [blaze.db.resource-store.kv :as rs-kv]
   [blaze.db.tx-log :as tx-log]
   [blaze.elm.compiler :as c]
   [blaze.elm.expression :as-alias expr]
   [blaze.elm.expression.cache :as ec]
   [blaze.fhir.canonical :as canonical]
   [blaze.fhir.parsing-context]
   [blaze.fhir.spec.type :as type]
   [blaze.fhir.test-util :refer [run-all! structure-definition-repo]]
   [blaze.fhir.writing-context]
   [blaze.interaction.history.instance]
   [blaze.interaction.read]
   [blaze.interaction.search-type]
   [blaze.interaction.search.util :as search-util]
   [blaze.job-scheduler :as js]
   [blaze.job-scheduler.protocols :as jsp]
   [blaze.middleware.fhir.db-spec]
   [blaze.middleware.fhir.output-spec]
   [blaze.middleware.fhir.resource-spec]
   [blaze.module.test-util :refer [given-failed-system with-system]]
   [blaze.page-id-cipher.test-util]
   [blaze.page-store-spec]
   [blaze.page-store.local]
   [blaze.terminology-service :as-alias ts]
   [blaze.terminology-service-spec]
   [blaze.terminology-service.not-available]
   [blaze.test-util :as tu]
   [blaze.util-spec]
   [blaze.value-set-expander]
   [clojure.spec.alpha :as s]
   [clojure.spec.test.alpha :as st]
   [clojure.string :as str]
   [clojure.test :as test :refer [deftest is testing]]
   [integrant.core :as ig]
   [java-time.api :as time]
   [jsonista.core :as j]
   [juxt.iota :refer [given]]
   [reitit.core :as reitit]
   [reitit.ring :as reitit-ring]
   [ring.core.protocols :as rp]
   [taoensso.timbre :as log])
  (:import
   [java.io ByteArrayInputStream ByteArrayOutputStream]
   [java.nio.charset StandardCharsets]
   [java.nio.file Files]
   [java.nio.file.attribute FileAttribute]
   [java.time Instant]))

(set! *warn-on-reflection* true)
(st/instrument)
(log/set-min-level! :trace)

(test/use-fixtures :each tu/fixture)

(defn- new-temp-dir! []
  (str (Files/createTempDirectory "blaze" (make-array FileAttribute 0))))

(defmethod ig/init-key ::idle-job-handler
  [_ _]
  ;; leaves jobs ready, so that the tests don't race with their execution
  (reify jsp/JobHandler
    (-on-start [_ job]
      (ac/completed-future job))
    (-on-resume [_ job]
      (ac/completed-future job))
    (-on-cancel [_ job]
      (ac/completed-future job))
    (-on-pause [_ _])
    (-on-shutdown [_ _])))

(defn- config! []
  (let [dir (new-temp-dir!)]
    {[:blaze.db/node :blaze.db.main/node]
     {:tx-log (ig/ref :blaze.db.main/tx-log)
      :tx-cache (ig/ref :blaze.db.main/tx-cache)
      :resource-cache (ig/ref :blaze.db/resource-cache)
      :resource-store (ig/ref :blaze.db/resource-store)
      :kv-store (ig/ref :blaze.db.main/index-kv-store)
      :resource-indexer (ig/ref :blaze.db.node.main/resource-indexer)
      :search-param-registry (ig/ref :blaze.db/search-param-registry)
      :scheduler (ig/ref :blaze/scheduler)
      :poll-timeout (time/millis 10)}

     [:blaze.db/node :blaze.db.admin/node]
     {:tx-log (ig/ref :blaze.db.admin/tx-log)
      :tx-cache (ig/ref :blaze.db.admin/tx-cache)
      :resource-cache (ig/ref :blaze.db/resource-cache)
      :resource-store (ig/ref :blaze.db/resource-store)
      :kv-store (ig/ref :blaze.db.admin/index-kv-store)
      :resource-indexer (ig/ref :blaze.db.node.admin/resource-indexer)
      :search-param-registry (ig/ref :blaze.db/search-param-registry)
      :scheduler (ig/ref :blaze/scheduler)
      :poll-timeout (time/millis 10)}

     :blaze.db/resource-cache
     {:resource-store (ig/ref :blaze.db/resource-store)}

     [::tx-log/local :blaze.db.main/tx-log]
     {:kv-store (ig/ref :blaze.db.main/transaction-kv-store)
      :clock (ig/ref :blaze.test/fixed-clock)}

     [::tx-log/local :blaze.db.admin/tx-log]
     {:kv-store (ig/ref :blaze.db.admin/transaction-kv-store)
      :clock (ig/ref :blaze.test/fixed-clock)}

     [::kv/mem :blaze.db.main/transaction-kv-store]
     {:column-families {}}

     [::kv/mem :blaze.db.admin/transaction-kv-store]
     {:column-families {}}

     :blaze.test/fixed-clock {}

     [:blaze.db/tx-cache :blaze.db.main/tx-cache]
     {:kv-store (ig/ref :blaze.db.main/index-kv-store)}

     [:blaze.db/tx-cache :blaze.db.admin/tx-cache]
     {:kv-store (ig/ref :blaze.db.admin/index-kv-store)}

     [::kv/rocksdb :blaze.db.main/index-kv-store]
     {:dir (str dir "/index")
      :block-cache (ig/ref ::rocksdb/block-cache)
      :column-families
      {:search-param-value-index
       {:write-buffer-size-in-mb 1
        :max-write-buffer-number 1
        :max-bytes-for-level-base-in-mb 1
        :target-file-size-base-in-mb 1}
       :resource-value-index nil
       :compartment-search-param-value-index
       {:write-buffer-size-in-mb 1
        :max-write-buffer-number 1
        :max-bytes-for-level-base-in-mb 1
        :target-file-size-base-in-mb 1}
       :compartment-resource-type-index nil
       :active-search-params nil
       :tx-success-index {:reverse-comparator? true}
       :tx-error-index nil
       :t-by-instant-index {:reverse-comparator? true}
       :resource-as-of-index nil
       :type-as-of-index nil
       :system-as-of-index nil
       :patient-last-change-index
       {:write-buffer-size-in-mb 1
        :max-write-buffer-number 1
        :max-bytes-for-level-base-in-mb 1
        :target-file-size-base-in-mb 1}
       :type-stats-index nil
       :system-stats-index nil
       :cql-bloom-filter nil
       :cql-bloom-filter-by-t nil}}

     [::kv/mem :blaze.db.admin/index-kv-store]
     {:column-families
      {:search-param-value-index nil
       :resource-value-index nil
       :compartment-search-param-value-index nil
       :compartment-resource-type-index nil
       :active-search-params nil
       :tx-success-index {:reverse-comparator? true}
       :tx-error-index nil
       :t-by-instant-index {:reverse-comparator? true}
       :resource-as-of-index nil
       :type-as-of-index nil
       :system-as-of-index nil
       :type-stats-index nil
       :system-stats-index nil}}

     ::rs/kv
     {:kv-store (ig/ref :blaze.db/resource-kv-store)
      :parsing-context (ig/ref :blaze.fhir.parsing-context/resource-store)
      :writing-context (ig/ref :blaze.fhir/writing-context)
      :executor (ig/ref ::rs-kv/executor)}

     [::kv/rocksdb :blaze.db/resource-kv-store]
     {:dir (str dir "/resource")
      :column-families {}}

     ::rs-kv/executor {}

     [::node/resource-indexer :blaze.db.node.main/resource-indexer]
     {:kv-store (ig/ref :blaze.db.main/index-kv-store)
      :resource-store (ig/ref :blaze.db/resource-store)
      :search-param-registry (ig/ref :blaze.db/search-param-registry)
      :executor (ig/ref :blaze.db.node.resource-indexer.main/executor)}

     [:blaze.db.node.resource-indexer/executor :blaze.db.node.resource-indexer.main/executor] {}

     [::node/resource-indexer :blaze.db.node.admin/resource-indexer]
     {:kv-store (ig/ref :blaze.db.admin/index-kv-store)
      :resource-store (ig/ref :blaze.db/resource-store)
      :search-param-registry (ig/ref :blaze.db/search-param-registry)
      :executor (ig/ref :blaze.db.node.resource-indexer.admin/executor)}

     [:blaze.db.node.resource-indexer/executor :blaze.db.node.resource-indexer.admin/executor] {}

     :blaze.db/search-param-registry
     {:structure-definition-repo structure-definition-repo}

     :blaze/value-set-expander
     {:search-param-registry (ig/ref :blaze.db/search-param-registry)
      :terminology-service (ig/ref ::ts/not-available)}

     ::ts/not-available {}

     [:blaze.fhir/parsing-context :blaze.fhir.parsing-context/default]
     {:structure-definition-repo structure-definition-repo}

     [:blaze.fhir/parsing-context :blaze.fhir.parsing-context/resource-store]
     {:structure-definition-repo structure-definition-repo
      :fail-on-unknown-property false
      :include-summary-only true
      :mode :internal}

     :blaze.fhir/writing-context
     {:structure-definition-repo structure-definition-repo}

     ::rocksdb/block-cache {:size-in-mb 1}

     :blaze/admin-api
     {:context-path "/fhir"
      :admin-node (ig/ref :blaze.db.admin/node)
      :parsing-context (ig/ref :blaze.fhir.parsing-context/default)
      :writing-context (ig/ref :blaze.fhir/writing-context)
      :job-scheduler (ig/ref :blaze/job-scheduler)
      :read-job-handler (ig/ref :blaze.interaction/read)
      :history-job-handler (ig/ref :blaze.interaction.history/instance)
      :search-type-job-handler (ig/ref :blaze.interaction/search-type)
      :dbs {"index" (ig/ref :blaze.db.main/index-kv-store)
            "resource" (ig/ref :blaze.db/resource-kv-store)}
      :settings []
      :features []
      :clock (ig/ref :blaze.test/fixed-clock)
      :rng-fn (ig/ref :blaze.test/fixed-rng-fn)}

     :blaze/job-scheduler
     {:node (ig/ref :blaze.db.admin/node)
      :handlers {:blaze.job/compact (ig/ref ::idle-job-handler)
                 :blaze.job/disk-perf (ig/ref ::idle-job-handler)
                 :blaze.job/re-index (ig/ref ::idle-job-handler)}
      :clock (ig/ref :blaze.test/fixed-clock)
      :rng-fn (ig/ref :blaze.test/fixed-rng-fn)}

     ::idle-job-handler {}

     :blaze.interaction/read {}

     :blaze.interaction.history/instance
     {::search-util/link (ig/ref ::search-util/link)
      :clock (ig/ref :blaze.test/fixed-clock)
      :rng-fn (ig/ref :blaze.test/fixed-rng-fn)
      :page-id-cipher (ig/ref :blaze.test/page-id-cipher)}

     :blaze.interaction/search-type
     {::search-util/link (ig/ref ::search-util/link)
      :clock (ig/ref :blaze.test/fixed-clock)
      :rng-fn (ig/ref :blaze.test/fixed-rng-fn)
      :page-store (ig/ref :blaze.page-store/local)
      :page-id-cipher (ig/ref :blaze.test/page-id-cipher)
      :value-set-expander (ig/ref :blaze/value-set-expander)
      :context-path "/fhir"}

     ::search-util/link {:fhir/version "4.0.1"}

     :blaze.page-store/local {}

     :blaze/scheduler {}

     :blaze.test/fixed-rng {}
     :blaze.test/fixed-rng-fn {}
     :blaze.test/page-id-cipher {}

     :blaze.test/json-writer
     {:writing-context (ig/ref :blaze.fhir/writing-context)}}))

(deftest init-test
  (testing "nil config"
    (given-failed-system {:blaze/admin-api nil}
      :key := :blaze/admin-api
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `map?))

  (testing "missing config"
    (given-failed-system {:blaze/admin-api {}}
      :key := :blaze/admin-api
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `(fn ~'[%] (contains? ~'% :context-path))
      [:cause-data ::s/problems 1 :pred] := `(fn ~'[%] (contains? ~'% :admin-node))
      [:cause-data ::s/problems 2 :pred] := `(fn ~'[%] (contains? ~'% :parsing-context))
      [:cause-data ::s/problems 3 :pred] := `(fn ~'[%] (contains? ~'% :writing-context))
      [:cause-data ::s/problems 4 :pred] := `(fn ~'[%] (contains? ~'% :job-scheduler))
      [:cause-data ::s/problems 5 :pred] := `(fn ~'[%] (contains? ~'% :read-job-handler))
      [:cause-data ::s/problems 6 :pred] := `(fn ~'[%] (contains? ~'% :history-job-handler))
      [:cause-data ::s/problems 7 :pred] := `(fn ~'[%] (contains? ~'% :search-type-job-handler))
      [:cause-data ::s/problems 8 :pred] := `(fn ~'[%] (contains? ~'% :settings))
      [:cause-data ::s/problems 9 :pred] := `(fn ~'[%] (contains? ~'% :features))))

  (testing "missing admin-node"
    (given-failed-system (update (config!) :blaze/admin-api dissoc :admin-node)
      :key := :blaze/admin-api
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `(fn ~'[%] (contains? ~'% :admin-node))))

  (testing "missing parsing-context"
    (given-failed-system (update (config!) :blaze/admin-api dissoc :parsing-context)
      :key := :blaze/admin-api
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `(fn ~'[%] (contains? ~'% :parsing-context))))

  (testing "missing writing-context"
    (given-failed-system (update (config!) :blaze/admin-api dissoc :writing-context)
      :key := :blaze/admin-api
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `(fn ~'[%] (contains? ~'% :writing-context))))

  (testing "missing job-scheduler"
    (given-failed-system (update (config!) :blaze/admin-api dissoc :job-scheduler)
      :key := :blaze/admin-api
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `(fn ~'[%] (contains? ~'% :job-scheduler))))

  (testing "missing read-job-handler"
    (given-failed-system (update (config!) :blaze/admin-api dissoc :read-job-handler)
      :key := :blaze/admin-api
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `(fn ~'[%] (contains? ~'% :read-job-handler))))

  (testing "missing history-job-handler"
    (given-failed-system (update (config!) :blaze/admin-api dissoc :history-job-handler)
      :key := :blaze/admin-api
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `(fn ~'[%] (contains? ~'% :history-job-handler))))

  (testing "missing search-type-job-handler"
    (given-failed-system (update (config!) :blaze/admin-api dissoc :search-type-job-handler)
      :key := :blaze/admin-api
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `(fn ~'[%] (contains? ~'% :search-type-job-handler))))

  (testing "missing settings"
    (given-failed-system (update (config!) :blaze/admin-api dissoc :settings)
      :key := :blaze/admin-api
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `(fn ~'[%] (contains? ~'% :settings))))

  (testing "missing features"
    (given-failed-system (update (config!) :blaze/admin-api dissoc :features)
      :key := :blaze/admin-api
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `(fn ~'[%] (contains? ~'% :features))))

  (testing "invalid context path"
    (given-failed-system (assoc-in (config!) [:blaze/admin-api :context-path] ::invalid)
      :key := :blaze/admin-api
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :via] := [:blaze/context-path]
      [:cause-data ::s/problems 0 :val] := ::invalid))

  (testing "invalid admin node"
    (given-failed-system (assoc-in (config!) [:blaze/admin-api :admin-node] ::invalid)
      :key := :blaze/admin-api
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :via] := [:blaze.db/node]
      [:cause-data ::s/problems 0 :val] := ::invalid))

  (testing "invalid parsing context"
    (given-failed-system (assoc-in (config!) [:blaze/admin-api :parsing-context] ::invalid)
      :key := :blaze/admin-api
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :via] := [:blaze.fhir/parsing-context]
      [:cause-data ::s/problems 0 :val] := ::invalid))

  (testing "invalid writing context"
    (given-failed-system (assoc-in (config!) [:blaze/admin-api :writing-context] ::invalid)
      :key := :blaze/admin-api
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :via] := [:blaze.fhir/writing-context]
      [:cause-data ::s/problems 0 :val] := ::invalid))

  (testing "invalid settings"
    (given-failed-system (assoc-in (config!) [:blaze/admin-api :settings] ::invalid)
      :key := :blaze/admin-api
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :via] := [::admin-api/settings]
      [:cause-data ::s/problems 0 :val] := ::invalid))

  (testing "invalid features"
    (given-failed-system (assoc-in (config!) [:blaze/admin-api :features] ::invalid)
      :key := :blaze/admin-api
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :via] := [::admin-api/features]
      [:cause-data ::s/problems 0 :val] := ::invalid))

  (testing "invalid auth backend"
    (given-failed-system (assoc-in (config!) [:blaze/admin-api :auth-backend] ::invalid)
      :key := :blaze/admin-api
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :val] := ::invalid))

  (testing "with minimal config"
    (with-system [{handler :blaze/admin-api} (config!)]
      (is (fn? handler)))))

(defn- read-body [body]
  (let [out (ByteArrayOutputStream.)]
    (rp/write-body-to-stream body nil out)
    (j/read-value (.toByteArray out))))

(defn- wrap-read-json [handler]
  (fn [request]
    (do-sync [response (handler request)]
      (update response :body read-body))))

(defmacro with-system-data
  [[binding-form config] txs & body]
  `(with-system [system# ~config]
     (run! #(deref (d/transact (system# [:blaze.db/node :blaze.db.main/node]) %)) ~txs)
     (let [~binding-form system#] ~@body)))

(defmacro with-handler [[handler-binding & [system-binding]] config txs & body]
  `(with-system-data [{handler# :blaze/admin-api :as system#} ~config]
     ~txs
     (let [~handler-binding (wrap-read-json handler#)
           ~(or system-binding '_) system#]
       ~@body)))

(deftest handler-not-found-test
  (with-handler [handler] (config!) []
    (given @(handler
             {:request-method :get
              :uri "/fhir/__admin/foo"})
      :status := 404)))

(defmethod ig/init-key ::auth-backend
  [_ _]
  (reify ap/AuthenticationBackend
    (-authenticate [_ _]
      (ba/incorrect "No token." :blaze.auth/realm "realm-161530"))))

(defn- auth-config! []
  (-> (assoc-in (config!) [:blaze/admin-api :auth-backend] (ig/ref ::auth-backend))
      (assoc ::auth-backend {})))

(def ^:private path-param-values
  {"db" "index" "column-family" "default" "id" "AAAAAAAAAAAAAAAA"})

(defn- fill-path-params
  "Replaces all path params like `{db}` in `path` by example values. Fails on
  unknown path params, so that new routes can't be skipped silently."
  [path]
  (str/replace path #"\{([^}]+)\}"
               (fn [[_ param]]
                 (or (path-param-values param)
                     (throw (ex-info (str "Unknown path param: " param) {}))))))

(def ^:private request-methods
  [:get :head :post :put :patch :delete])

(defn- route-requests
  "Returns a tuple of an unauthenticated request and the response type for
  every route and request method of the admin API `handler`."
  [handler]
  (for [[path data] (reitit/routes (reitit-ring/get-router handler))
        method request-methods
        :when (method data)]
    [{:request-method method :uri (fill-path-params path)}
     (:response-type data)]))

(def ^:private no-credentials
  (ba/incorrect "No token." :blaze.auth/realm "realm-161530"))

(def ^:private rejected-credentials
  (ba/forbidden "Invalid token."
                :blaze.auth/realm "realm-161530"
                :blaze.auth/error "invalid_token"))

(deftest unauthenticated-test
  (testing "every route rejects unauthenticated requests"
    (with-system [{handler :blaze/admin-api} (auth-config!)]
      (let [requests (route-requests handler)
            handler (wrap-read-json handler)]
        (testing "all routes are found"
          (is (< 15 (count requests))))

        (doseq [[{:keys [request-method uri] :as request} response-type] requests]
          (testing (str (name request-method) " " uri)
            (case response-type
              :json
              (given @(handler (assoc request :blaze.auth/failure no-credentials))
                :status := 401
                [:headers "Content-Type"] := "application/json;charset=utf-8"
                [:headers "WWW-Authenticate"] := "Bearer realm=\"realm-161530\""
                :body := {"msg" "Authentication required."})

              :fhir
              (given @(handler (assoc request :blaze.auth/failure no-credentials))
                :status := 401
                [:headers "Content-Type"] := "application/fhir+json;charset=utf-8"
                [:headers "WWW-Authenticate"] := "Bearer realm=\"realm-161530\""
                [:body "resourceType"] := "OperationOutcome"
                [:body "issue" 0 "code"] := "login"
                [:body "issue" 0 "details" "coding" 0 "code"] := "MSG_AUTH_REQUIRED"))

            (testing "with rejected credentials"
              (given @(handler (assoc request :blaze.auth/failure rejected-credentials))
                :status := 401
                [:headers "WWW-Authenticate"] := "Bearer realm=\"realm-161530\", error=\"invalid_token\"")))))))

  (testing "unknown paths return a small JSON body"
    (with-handler [handler] (auth-config!) []
      (given @(handler {:request-method :get :uri "/fhir/__admin/foo"
                        :blaze.auth/failure rejected-credentials})
        :status := 401
        [:headers "Content-Type"] := "application/json;charset=utf-8"
        [:headers "WWW-Authenticate"] := "Bearer realm=\"realm-161530\", error=\"invalid_token\""
        :body := {"msg" "Authentication required."})))

  (testing "authenticated requests are passed through"
    (with-handler [handler] (auth-config!) []
      (given @(handler {:request-method :get :uri "/fhir/__admin/dbs"
                        :identity ::identity})
        :status := 200
        [:body 0 "name"] := "index")

      (given @(handler {:request-method :get :uri "/fhir/__admin/Task"
                        :identity ::identity})
        :status := 200
        [:body "resourceType"] := "Bundle"))))

(deftest handler-openapi-test
  (testing "there is no OpenAPI spec"
    (with-handler [handler] (config!) []
      (given @(handler
               {:request-method :get
                :uri "/fhir/__admin/openapi.json"})
        :status := 404))))

(deftest root-test
  (testing "without settings and features"
    (with-handler [handler] (config!) []
      (testing "success"
        (given @(handler
                 {:request-method :get
                  :uri "/fhir/__admin"})
          :status := 200
          [:body "settings" count] := 0
          [:body "features" count] := 0))))

  (testing "with one setting"
    (with-handler [handler]
      (assoc-in (config!)
                [:blaze/admin-api :settings]
                [{:name "SERVER_PORT"
                  :value 8081
                  :default-value 8080}])
      []
      (testing "success"
        (given @(handler
                 {:request-method :get
                  :uri "/fhir/__admin"})
          :status := 200
          [:body "settings" count] := 1
          [:body "settings" 0 "name"] := "SERVER_PORT"
          [:body "settings" 0 "value"] := 8081
          [:body "settings" 0 "defaultValue"] := 8080
          [:body "features" count] := 0)))

    (testing "without default value"
      (with-handler [handler]
        (assoc-in (config!)
                  [:blaze/admin-api :settings]
                  [{:name "SERVER_PORT"
                    :value 8081}])
        []
        (testing "success"
          (given @(handler
                   {:request-method :get
                    :uri "/fhir/__admin"})
            :status := 200
            [:body "settings" count] := 1
            [:body "settings" 0 "name"] := "SERVER_PORT"
            [:body "settings" 0 "value"] := 8081
            [:body "features" count] := 0))))

    (testing "with masked value"
      (with-handler [handler]
        (assoc-in (config!)
                  [:blaze/admin-api :settings]
                  [{:name "SERVER_PORT"
                    :masked true}])
        []
        (testing "success"
          (given @(handler
                   {:request-method :get
                    :uri "/fhir/__admin"})
            :status := 200
            [:body "settings" count] := 1
            [:body "settings" 0 "name"] := "SERVER_PORT"
            [:body "settings" 0 "masked"] := true
            [:body "features" count] := 0)))))

  (testing "with one feature"
    (with-handler [handler]
      (assoc-in (config!)
                [:blaze/admin-api :features]
                [{:key "open-id-authentication"
                  :name "OpenID Authentication"
                  :toggle "OPENID_PROVIDER_URL"
                  :enabled true}])
      []
      (testing "success"
        (given @(handler
                 {:request-method :get
                  :uri "/fhir/__admin"})
          :status := 200
          [:body "settings" count] := 0
          [:body "features" count] := 1
          [:body "features" 0 count] := 4
          [:body "features" 0 "key"] := "open-id-authentication"
          [:body "features" 0 "name"] := "OpenID Authentication"
          [:body "features" 0 "toggle"] := "OPENID_PROVIDER_URL"
          [:body "features" 0 "enabled"] := true)))))

(deftest databases-test
  (testing "with normal config"
    (with-handler [handler] (config!) []
      (testing "success"
        (given @(handler
                 {:request-method :get
                  :uri "/fhir/__admin/dbs"})
          :status := 200
          [:body count] := 2
          [:body 0 "name"] := "index"
          [:body 1 "name"] := "resource")))))

(deftest db-stats-test
  (with-handler [handler] (config!) []
    (testing "with unknown database"
      (testing "success"
        (given @(handler
                 {:request-method :get
                  :uri "/fhir/__admin/dbs/unknown/stats"})
          :status := 404
          [:body "msg"] := "The database `unknown` was not found.")))

    (testing "without block cache"
      (testing "success"
        (given @(handler
                 {:request-method :get
                  :uri "/fhir/__admin/dbs/resource/stats"})
          :status := 200
          [:body "estimateLiveDataSize"] := 0
          [:body "usableSpace"] :? pos-int?
          [:body "blockCache"] := nil
          [:body "compactions" "pending"] := 0
          [:body "compactions" "running"] := 0)))

    (testing "with block cache"
      (testing "success"
        (given @(handler
                 {:request-method :get
                  :uri "/fhir/__admin/dbs/index/stats"})
          :status := 200
          [:body "estimateLiveDataSize"] := 0
          [:body "usableSpace"] :? pos-int?
          [:body "blockCache" "capacity"] :? pos-int?
          [:body "blockCache" "usage"] :? pos-int?
          [:body "compactions" "pending"] := 0
          [:body "compactions" "running"] := 0)))))

(deftest column-families-test
  (testing "index database"
    (with-handler [handler] (config!) []
      (testing "success"
        (given @(handler
                 {:request-method :get
                  :uri "/fhir/__admin/dbs/index/column-families"})
          :status := 200
          [:body 0 "name"] := "active-search-params"
          [:body 0 "estimateNumKeys"] := 0
          [:body 0 "estimateLiveDataSize"] := 0
          [:body 0 "liveSstFilesSize"] := 0
          [:body 0 "sizeAllMemTables"] := 2048
          [:body 1 "name"] := "compartment-resource-type-index"))))

  (testing "resource database"
    (with-handler [handler] (config!) []
      (testing "success"
        (given @(handler
                 {:request-method :get
                  :uri "/fhir/__admin/dbs/resource/column-families"})
          :status := 200
          [:body count] := 1
          [:body 0 "name"] := "default"
          [:body 0 "estimateNumKeys"] := 0
          [:body 0 "estimateLiveDataSize"] := 0
          [:body 0 "liveSstFilesSize"] := 0
          [:body 0 "sizeAllMemTables"] := 2048)))))

(deftest column-family-state-test
  (with-handler [handler] (config!) []
    (testing "patient-last-change-index"
      (with-redefs [plc/state (fn [_] {:type :current})]
        (given @(handler
                 {:request-method :get
                  :uri "/fhir/__admin/dbs/index/column-families/patient-last-change-index/state"})
          :status := 200
          :body := {"type" "current"})))

    (testing "other column-family"
      (given @(handler
               {:request-method :get
                :uri "/fhir/__admin/dbs/index/column-families/default/state"})
        :status := 404
        [:body "msg"] := "The state of the column family `default` in database `index` was not found."))))

(deftest column-family-metadata-test
  (with-handler [handler] (config!) []
    (testing "search-param-value-index in index database"
      (given @(handler
               {:request-method :get
                :uri "/fhir/__admin/dbs/index/column-families/search-param-value-index/metadata"})
        :status := 200
        [:body "name"] := "search-param-value-index"
        [:body "numFiles"] := 0
        [:body "fileSize"] := 0
        [:body "levels" count] := 7
        [:body "levels" 0 "level"] := 0
        [:body "levels" 0 "numFiles"] := 0
        [:body "levels" 0 "fileSize"] := 0
        [:body "levels" 1 "level"] := 1))

    (testing "unknown column-family in index database"
      (given @(handler
               {:request-method :get
                :uri "/fhir/__admin/dbs/index/column-families/foo/metadata"})
        :status := 404
        [:body "msg"] := "The column family `foo` in database `index` was not found."))))

(deftest rocksdb-tables-test
  (with-handler [handler system] (config!)
    (-> (fn [pat-id]
          (into
           [[:put {:fhir/type :fhir/Patient :id (str pat-id)}]]
           (map (fn [obs-id]
                  [:put {:fhir/type :fhir/Observation :id (str obs-id)
                         :code
                         #fhir/CodeableConcept
                          {:coding
                           [#fhir/Coding
                             {:system #fhir/uri "system-192253"
                              :code #fhir/code "code-192300"}]}
                         :subject (type/reference {:reference (type/string (str "Patient/" pat-id))})}]))
           (range 120)))
        (mapv (range 100)))

    ;; compact the column family so that all data ends up in one SST file in
    ;; the last level which uses ZSTD compression
    @(kv/compact! (system [::kv/rocksdb :blaze.db.main/index-kv-store])
                  :compartment-search-param-value-index)

    (testing "success"
      (given @(handler
               {:request-method :get
                :uri "/fhir/__admin/dbs/index/column-families/compartment-search-param-value-index/tables"})
        :status := 200
        [:body count] := 1
        [:body 0 "name"] :? string?
        [:body 0 "compressionName"] := "ZSTD"
        [:body 0 "dataSize"] :? pos-int?
        [:body 0 "numEntries"] :? pos-int?
        [:body 0 "numDataBlocks"] :? pos-int?
        [:body 0 "totalRawKeySize"] :? pos-int?
        [:body 0 "totalRawValueSize"] := 0))

    (testing "not-found"
      (given @(handler
               {:request-method :get
                :uri "/fhir/__admin/dbs/index/column-families/foo/tables"})
        :status := 404
        [:body "msg"] := "The column family `foo` in database `index` was not found."))))

(defn- re-index-job [base]
  {:fhir/type :fhir/Task
   :meta (type/meta {:profile [(type/canonical (str base "/StructureDefinition/ReIndexJob"))]})
   :status #fhir/code "ready"
   :intent #fhir/code "order"
   :code (type/codeable-concept
          {:coding
           [(type/coding
             {:system (type/uri (str base "/CodeSystem/JobType"))
              :code #fhir/code "re-index"
              :display #fhir/string "(Re)Index a Search Parameter"})]})
   :authoredOn #fhir/dateTime #system/date-time "2024-04-13T10:05:20.927Z"
   :input
   [{:fhir/type :fhir.Task/input
     :type (type/codeable-concept
            {:coding
             [(type/coding
               {:system (type/uri (str base "/CodeSystem/ReIndexJobParameter"))
                :code #fhir/code "search-param-url"})]})
     :value #fhir/canonical "http://hl7.org/fhir/SearchParameter/Resource-profile"}]})

(defn- compact-job [base]
  {:fhir/type :fhir/Task
   :meta (type/meta {:profile [(type/canonical (str base "/StructureDefinition/CompactJob"))]})
   :status #fhir/code "ready"
   :intent #fhir/code "order"
   :code (type/codeable-concept
          {:coding
           [(type/coding
             {:system (type/uri (str base "/CodeSystem/JobType"))
              :code #fhir/code "compact"
              :display #fhir/string "Compact a Database Column Family"})]})
   :authoredOn #fhir/dateTime #system/date-time "2024-04-13T10:05:20.927Z"
   :input
   [{:fhir/type :fhir.Task/input
     :type (type/codeable-concept
            {:coding
             [(type/coding
               {:system (type/uri (str base "/CodeSystem/CompactJobParameter"))
                :code #fhir/code "database"})]})
     :value #fhir/code "index"}
    {:fhir/type :fhir.Task/input
     :type (type/codeable-concept
            {:coding
             [(type/coding
               {:system (type/uri (str base "/CodeSystem/CompactJobParameter"))
                :code #fhir/code "column-family"})]})
     :value #fhir/code "search-param-value-index"}]})

(defn- disk-perf-input [code value]
  {:fhir/type :fhir.Task/input
   :type (type/codeable-concept
          {:coding
           [(type/coding
             {:system (type/uri (str canonical/base "/CodeSystem/DiskPerfJobParameter"))
              :code (type/code code)})]})
   :value value})

;; the disk-perf job type never existed in IG version 0.1.0, so it carries only
;; the current canonical
(def ^:private disk-perf-job
  {:fhir/type :fhir/Task
   :meta (type/meta {:profile [(type/canonical (str canonical/base "/StructureDefinition/DiskPerfJob"))]})
   :status #fhir/code "ready"
   :intent #fhir/code "order"
   :code (type/codeable-concept
          {:coding
           [(type/coding
             {:system (type/uri (str canonical/base "/CodeSystem/JobType"))
              :code #fhir/code "disk-perf"
              :display #fhir/string "Measure Disk Performance"})]})
   :authoredOn #fhir/dateTime #system/date-time "2024-04-13T10:05:20.927Z"
   :input
   [(disk-perf-input "database" #fhir/code "index")
    (disk-perf-input "file-size" #fhir/Quantity{:value #fhir/decimal 4M
                                                :unit #fhir/string "GiBy"
                                                :system #fhir/uri "http://unitsofmeasure.org"
                                                :code #fhir/code "GiBy"})
    (disk-perf-input "phase-duration" #fhir/Quantity{:value #fhir/decimal 30M
                                                     :unit #fhir/string "s"
                                                     :system #fhir/uri "http://unitsofmeasure.org"
                                                     :code #fhir/code "s"})
    (disk-perf-input "max-concurrency" #fhir/positiveInt 32)]})

(defn- async-interaction-job [base]
  (letfn [(input [code value]
            {:fhir/type :fhir.Task/input
             :type (type/codeable-concept
                    {:coding
                     [(type/coding
                       {:system (type/uri (str base "/CodeSystem/AsyncInteractionJobParameter"))
                        :code (type/code code)})]})
             :value value})]
    {:fhir/type :fhir/Task
     :meta (type/meta {:profile [(type/canonical (str base "/StructureDefinition/AsyncInteractionJob"))]})
     :status #fhir/code "ready"
     :intent #fhir/code "order"
     :code (type/codeable-concept
            {:coding
             [(type/coding
               {:system (type/uri (str base "/CodeSystem/JobType"))
                :code #fhir/code "async-interaction"})]})
     :authoredOn #fhir/dateTime #system/date-time "2024-04-13T10:05:20.927Z"
     :input
     [(input "bundle" #fhir/Reference{:reference #fhir/string "Bundle/0"})
      (input "t" #fhir/unsignedInt 0)]}))

;; a re-index job carrying both canonicals in every sliced element, as a fully
;; migrated client (or Blaze's own normalization) produces it
(def re-index-job-both
  (-> (re-index-job canonical/base)
      (assoc-in [:meta :profile]
                (mapv #(type/canonical (str % "/StructureDefinition/ReIndexJob"))
                      [canonical/base canonical/old-base]))
      (assoc-in [:code :coding]
                (mapv #(type/coding {:system (type/uri (str % "/CodeSystem/JobType"))
                                     :code #fhir/code "re-index"
                                     :display #fhir/string "(Re)Index a Search Parameter"})
                      [canonical/base canonical/old-base]))
      (assoc-in [:input 0 :type :coding]
                (mapv #(type/coding {:system (type/uri (str % "/CodeSystem/ReIndexJobParameter"))
                                     :code #fhir/code "search-param-url"})
                      [canonical/base canonical/old-base]))))

(def ^:private service-request-xml
  "A resource of another type that looks like a disk-perf job."
  (str "<ServiceRequest xmlns=\"http://hl7.org/fhir\">"
       "<meta><profile value=\"https://blaze-server.org/fhir/StructureDefinition/DiskPerfJob\"/></meta>"
       "<status value=\"ready\"/><intent value=\"order\"/>"
       "<code><coding><system value=\"https://blaze-server.org/fhir/CodeSystem/JobType\"/><code value=\"disk-perf\"/></coding></code>"
       "<authoredOn value=\"2024-04-13T10:05:20.927Z\"/>"
       "</ServiceRequest>"))

(deftest create-job-test
  (testing "wrong resource type in XML"
    (with-handler [handler] (config!) []
      (let [{:keys [status body]}
            @(handler
              {:request-method :post
               :uri "/fhir/__admin/Task"
               :headers {"content-type" "application/fhir+xml"}
               :body (ByteArrayInputStream. (.getBytes ^String service-request-xml StandardCharsets/UTF_8))})]

        (is (= 400 status))

        (given body
          "resourceType" := "OperationOutcome"
          ["issue" 0 "severity"] := "error"
          ["issue" 0 "code"] := "value"
          ["issue" 0 "diagnostics"] := "Incorrect resource type `ServiceRequest`. Expected type is `Task`."))))

  (testing "no profile"
    (with-handler [handler {:blaze.test/keys [json-writer]}] (config!) []
      (let [{:keys [status body]}
            @(handler
              {:request-method :post
               :uri "/fhir/__admin/Task"
               :headers {"content-type" "application/fhir+json"}
               :body (json-writer
                      {:fhir/type :fhir/Task
                       :status #fhir/code "ready"
                       :intent #fhir/code "order"})})]

        (is (= 400 status))

        (given body
          "resourceType" := "OperationOutcome"
          ["issue" 0 "severity"] := "error"
          ["issue" 0 "code"] := "value"
          ["issue" 0 "details" "text"] := "No allowed profile found."))))

  (testing "wrong profile"
    (with-handler [handler {:blaze.test/keys [json-writer]}] (config!) []
      (let [{:keys [status body]}
            @(handler
              {:request-method :post
               :uri "/fhir/__admin/Task"
               :headers {"content-type" "application/fhir+json"}
               :body (json-writer
                      {:fhir/type :fhir/Task
                       :meta #fhir/Meta{:profile [#fhir/canonical "https://samply.github.io/blaze/fhir/StructureDefinition/Foo"]}
                       :status #fhir/code "ready"
                       :intent #fhir/code "order"})})]

        (is (= 400 status))

        (given body
          "resourceType" := "OperationOutcome"
          ["issue" 0 "severity"] := "error"
          ["issue" 0 "code"] := "value"
          ["issue" 0 "details" "text"] := "No allowed profile found."))))

  (testing "async interaction job"
    (with-handler [handler {:blaze.test/keys [json-writer]}] (config!) []
      (let [{:keys [status body]}
            @(handler
              {:request-method :post
               :uri "/fhir/__admin/Task"
               :headers {"content-type" "application/fhir+json"}
               :body (json-writer (async-interaction-job canonical/base))})]

        (is (= 400 status))

        (given body
          "resourceType" := "OperationOutcome"
          ["issue" 0 "details" "text"] := "No allowed profile found."))))

  (testing "a job with status other than ready"
    (with-handler [handler {:blaze.test/keys [json-writer]}] (config!) []
      (let [{:keys [status body]}
            @(handler
              {:request-method :post
               :uri "/fhir/__admin/Task"
               :headers {"content-type" "application/fhir+json"}
               :body (json-writer (assoc (re-index-job canonical/base) :status #fhir/code "draft"))})]

        (is (= 400 status))

        (given body
          "resourceType" := "OperationOutcome"
          ["issue" 0 "severity"] := "error"
          ["issue" 0 "code"] := "value"
          ["issue" 0 "diagnostics"] := "Invalid value for `Task.status`. Should be `ready` but was `draft`."
          ["issue" 0 "expression"] := ["Task.status"]))))

  (testing "a job carrying both canonicals is accepted"
    (with-handler [handler {:blaze.test/keys [json-writer]}] (config!) []
      (let [{:keys [status]}
            @(handler
              {:request-method :post
               :uri "/fhir/__admin/Task"
               :headers {"content-type" "application/fhir+json"}
               :body (json-writer re-index-job-both)})]

        (is (= 201 status)))))

  (testing "disk-perf job"
    (testing "unknown database code"
      (with-handler [handler {:blaze.test/keys [json-writer]}] (config!) []
        (let [{:keys [status body]}
              @(handler
                {:request-method :post
                 :uri "/fhir/__admin/Task"
                 :headers {"content-type" "application/fhir+json"}
                 :body (json-writer (assoc-in disk-perf-job [:input 0 :value] #fhir/code "foo"))})]

          (is (= 400 status))

          (given body
            "resourceType" := "OperationOutcome"
            ["issue" 0 "severity"] := "error"
            ["issue" 0 "code"] := "value"
            ["issue" 0 "diagnostics"] := "Invalid value for parameter `database`. Should be one of `index`, `transaction` or `resource` but was `foo`."))))

    (testing "out-of-range parameter values are rejected"
      (with-handler [handler {:blaze.test/keys [json-writer]}] (config!) []
        (doseq [[input-idx value]
                [[1 #fhir/Quantity{:value #fhir/decimal 100M
                                   :unit #fhir/string "GiBy"
                                   :system #fhir/uri "http://unitsofmeasure.org"
                                   :code #fhir/code "GiBy"}]
                 [2 #fhir/Quantity{:value #fhir/decimal 0M
                                   :unit #fhir/string "s"
                                   :system #fhir/uri "http://unitsofmeasure.org"
                                   :code #fhir/code "s"}]
                 [2 #fhir/Quantity{:value #fhir/decimal 400M
                                   :unit #fhir/string "s"
                                   :system #fhir/uri "http://unitsofmeasure.org"
                                   :code #fhir/code "s"}]
                 [3 #fhir/positiveInt 1025]]]
          (let [{:keys [status body]}
                @(handler
                  {:request-method :post
                   :uri "/fhir/__admin/Task"
                   :headers {"content-type" "application/fhir+json"}
                   :body (json-writer (assoc-in disk-perf-job [:input input-idx :value] value))})]

            (is (= 400 status))

            (given body
              "resourceType" := "OperationOutcome"
              ["issue" 0 "severity"] := "error")))))

    (testing "is stored carrying only the current canonical"
      (with-handler [handler {:blaze.test/keys [json-writer]}] (config!) []
        (let [{:keys [status body]}
              @(handler
                {:request-method :post
                 :uri "/fhir/__admin/Task"
                 :headers {"content-type" "application/fhir+json"}
                 :body (json-writer disk-perf-job)})]

          (is (= 201 status))

          (given body
            "resourceType" := "Task"
            "id" := "AAAAAAAAAAAAAAAA"
            ["meta" "profile" count] := 1
            ["meta" "profile" 0] := "https://blaze-server.org/fhir/StructureDefinition/DiskPerfJob"
            ["code" "coding" count] := 1
            ["code" "coding" 0 "system"] := "https://blaze-server.org/fhir/CodeSystem/JobType"
            ["code" "coding" 0 "code"] := "disk-perf"
            "status" := "ready")))))

  (doseq [base [canonical/base canonical/old-base]]
    (testing base
      (testing "missing code"
        (with-handler [handler {:blaze.test/keys [json-writer]}] (config!) []
          (let [{:keys [status body]}
                @(handler
                  {:request-method :post
                   :uri "/fhir/__admin/Task"
                   :headers {"content-type" "application/fhir+json"}
                   :body (json-writer (dissoc (re-index-job base) :code))})]

            (is (= 400 status))

            (given body
              "resourceType" := "OperationOutcome"
              ["issue" 0 "severity"] := "error"
              ["issue" 0 "code"] := "required"
              ["issue" 0 "diagnostics"] := "Missing required element `Task.code`."
              ["issue" 0 "expression"] := ["Task.code"]))))

      (testing "missing authoredOn"
        (with-handler [handler {:blaze.test/keys [json-writer]}] (config!) []
          (let [{:keys [status body]}
                @(handler
                  {:request-method :post
                   :uri "/fhir/__admin/Task"
                   :headers {"content-type" "application/fhir+json"}
                   :body (json-writer (dissoc (re-index-job base) :authoredOn))})]

            (is (= 400 status))

            (given body
              "resourceType" := "OperationOutcome"
              ["issue" 0 "severity"] := "error"
              ["issue" 0 "code"] := "required"
              ["issue" 0 "diagnostics"] := "Missing required element `Task.authoredOn`."
              ["issue" 0 "expression"] := ["Task.authoredOn"]))))

      (testing "wrong code"
        (with-handler [handler {:blaze.test/keys [json-writer]}] (config!) []
          (let [{:keys [status body]}
                @(handler
                  {:request-method :post
                   :uri "/fhir/__admin/Task"
                   :headers {"content-type" "application/fhir+json"}
                   :body (json-writer (update-in (re-index-job base) [:code :coding 0] merge {:code #fhir/code "compact" :display #fhir/string "Compact a Database Column Family"}))})]

            (is (= 400 status))

            (given body
              "resourceType" := "OperationOutcome"
              ["issue" 0 "severity"] := "error"
              ["issue" 0 "code"] := "value"
              ["issue" 0 "diagnostics"] := "The code doesn't fit to the profile. Should contain the code `re-index` of the system `https://blaze-server.org/fhir/CodeSystem/JobType`."
              ["issue" 0 "expression"] := ["Task.code"]))))

      (testing "re-index job"
        (testing "non-absolute search-param-url"
          (with-handler [handler {:blaze.test/keys [json-writer]}] (config!) []
            (let [{:keys [status body]}
                  @(handler
                    {:request-method :post
                     :uri "/fhir/__admin/Task"
                     :headers {"content-type" "application/fhir+json"}
                     :body (json-writer (assoc-in (re-index-job base) [:input 0 :value] #fhir/canonical "foo"))})]

              (is (= 400 status))

              (given body
                "resourceType" := "OperationOutcome"
                ["issue" 0 "severity"] := "error"
                ["issue" 0 "code"] := "value"
                ["issue" 0 "diagnostics"] := "Invalid value for parameter `search-param-url`. Should be an absolute URL but was `foo`."
                ["issue" 0 "expression"] := ["Task.input"]))))

        (with-handler [handler {:blaze.test/keys [json-writer]}] (config!) []
          (let [{:keys [status headers body]}
                @(handler
                  {:request-method :post
                   :uri "/fhir/__admin/Task"
                   :headers {"content-type" "application/fhir+json"}
                   :body (json-writer (re-index-job base))})]

            (is (= 201 status))

            (testing "Location header"
              (is (= "/fhir/__admin/Task/AAAAAAAAAAAAAAAA/_history/2"
                     (get headers "Location"))))

            (given body
              "resourceType" := "Task"
              "id" := "AAAAAAAAAAAAAAAA"
              ["meta" "versionId"] := "2"
              ["meta" "lastUpdated"] := (str Instant/EPOCH)
              ["meta" "profile" 0] := "https://blaze-server.org/fhir/StructureDefinition/ReIndexJob"
              ["meta" "profile" 1] := "https://samply.github.io/blaze/fhir/StructureDefinition/ReIndexJob"
              ["identifier" 0 "system"] := "https://blaze-server.org/fhir/sid/JobNumber"
              ["identifier" 0 "value"] := "1"
              ["identifier" 1 "system"] := "https://samply.github.io/blaze/fhir/sid/JobNumber"
              ["identifier" 1 "value"] := "1"
              "status" := "ready"))))

      (testing "compact job"
        (testing "unknown database code"
          (with-handler [handler {:blaze.test/keys [json-writer]}] (config!) []
            (let [{:keys [status body]}
                  @(handler
                    {:request-method :post
                     :uri "/fhir/__admin/Task"
                     :headers {"content-type" "application/fhir+json"}
                     :body (json-writer (assoc-in (compact-job base) [:input 0 :value] #fhir/code "foo"))})]

              (is (= 400 status))

              (given body
                "resourceType" := "OperationOutcome"
                ["issue" 0 "severity"] := "error"
                ["issue" count] := 1
                ["issue" 0 "code"] := "value"
                ["issue" 0 "diagnostics"] := "Invalid value for parameter `database`. Should be one of `index`, `transaction` or `resource` but was `foo`."
                ["issue" 0 "expression"] := ["Task.input"]))))

        (with-handler [handler {:blaze.test/keys [json-writer]}] (config!) []
          (let [{:keys [status headers body]}
                @(handler
                  {:request-method :post
                   :uri "/fhir/__admin/Task"
                   :headers {"content-type" "application/fhir+json"}
                   :body (json-writer (compact-job base))})]

            (is (= 201 status))

            (testing "Location header"
              (is (= "/fhir/__admin/Task/AAAAAAAAAAAAAAAA/_history/2"
                     (get headers "Location"))))

            (given body
              "resourceType" := "Task"
              "id" := "AAAAAAAAAAAAAAAA"
              ["meta" "versionId"] := "2"
              ["meta" "lastUpdated"] := (str Instant/EPOCH)
              ["meta" "profile" 0] := "https://blaze-server.org/fhir/StructureDefinition/CompactJob"
              ["meta" "profile" 1] := "https://samply.github.io/blaze/fhir/StructureDefinition/CompactJob"
              ["identifier" 0 "system"] := "https://blaze-server.org/fhir/sid/JobNumber"
              ["identifier" 0 "value"] := "1"
              ["identifier" 1 "system"] := "https://samply.github.io/blaze/fhir/sid/JobNumber"
              ["identifier" 1 "value"] := "1"
              "status" := "ready")))))))

(deftest read-job-test
  (testing "existing job"
    (with-handler [handler {:blaze.test/keys [json-writer]}] (config!) []
      @(handler
        {:request-method :post
         :uri "/fhir/__admin/Task"
         :headers {"content-type" "application/fhir+json"}
         :body (json-writer (re-index-job canonical/base))})

      (let [{:keys [status body]}
            @(handler
              {:request-method :get
               :uri "/fhir/__admin/Task/AAAAAAAAAAAAAAAA"})]

        (is (= 200 status))

        ;; the submitted single-canonical job is stored carrying both canonicals
        ;; everywhere the profiles slice on, so it conforms to both profiles
        (given body
          "resourceType" := "Task"
          "id" := "AAAAAAAAAAAAAAAA"
          ["meta" "versionId"] := "2"
          ["meta" "lastUpdated"] := (str Instant/EPOCH)
          ["meta" "profile" 0] := "https://blaze-server.org/fhir/StructureDefinition/ReIndexJob"
          ["meta" "profile" 1] := "https://samply.github.io/blaze/fhir/StructureDefinition/ReIndexJob"
          ["code" "coding" 0 "system"] := "https://blaze-server.org/fhir/CodeSystem/JobType"
          ["code" "coding" 1 "system"] := "https://samply.github.io/blaze/fhir/CodeSystem/JobType"
          ["input" 0 "type" "coding" 0 "system"] := "https://blaze-server.org/fhir/CodeSystem/ReIndexJobParameter"
          ["input" 0 "type" "coding" 1 "system"] := "https://samply.github.io/blaze/fhir/CodeSystem/ReIndexJobParameter"
          "status" := "ready"))))

  (testing "non-existing job"
    (with-handler [handler] (config!) []
      (let [{:keys [status body]}
            @(handler
              {:request-method :get
               :uri "/fhir/__admin/Task/AAAAAAAAAAAAAAAA"})]

        (is (= 404 status))

        (given body
          "resourceType" := "OperationOutcome"
          ["issue" 0 "severity"] := "error"
          ["issue" 0 "code"] := "not-found"
          ["issue" 0 "diagnostics"] := "Resource `Task/AAAAAAAAAAAAAAAA` was not found.")))))

(deftest history-job-test
  (testing "existing job"
    (with-handler [handler {:blaze.test/keys [json-writer]}] (config!) []
      @(handler
        {:request-method :post
         :uri "/fhir/__admin/Task"
         :headers {"content-type" "application/fhir+json"}
         :body (json-writer (re-index-job canonical/base))})

      (let [{:keys [status headers body]}
            @(handler
              {:request-method :get
               :uri "/fhir/__admin/Task/AAAAAAAAAAAAAAAA/_history"})]

        (is (= 200 status))

        (testing "the self link isn't included in the Link header"
          (is (nil? (get headers "Link"))))

        (given body
          "resourceType" := "Bundle"
          ["link" 0 "relation"] := "self"
          "type" := "history"
          ["entry" 0 "request" "method"] := "POST"
          ["entry" 0 "request" "url"] := "Task"
          ["entry" 0 "resource" "id"] := "AAAAAAAAAAAAAAAA"))))

  (testing "non-existing job"
    (with-handler [handler] (config!) []
      (let [{:keys [status body]}
            @(handler
              {:request-method :get
               :uri "/fhir/__admin/Task/AAAAAAAAAAAAAAAA/_history"})]

        (is (= 404 status))

        (given body
          "resourceType" := "OperationOutcome"
          ["issue" 0 "severity"] := "error"
          ["issue" 0 "code"] := "not-found"
          ["issue" 0 "diagnostics"] := "Resource `Task/AAAAAAAAAAAAAAAA` was not found.")))))

(def ^:private too-long-id
  (str/join (repeat 65 "a")))

(deftest invalid-job-id-test
  (with-handler [handler] (config!) []
    (doseq [[request-method uri id]
            [[:get (str "/fhir/__admin/Task/" too-long-id) too-long-id]
             [:get (str "/fhir/__admin/Task/" too-long-id "/_history") too-long-id]
             [:get "/fhir/__admin/Task/A_B/_history" "A_B"]
             [:post (str "/fhir/__admin/Task/" too-long-id "/$pause") too-long-id]
             [:post "/fhir/__admin/Task/A_B/$resume" "A_B"]
             [:post "/fhir/__admin/Task/A_B/$cancel" "A_B"]]]
      (testing (format "%s %s" (name request-method) uri)
        (let [{:keys [status body]}
              @(handler {:request-method request-method :uri uri})]

          (is (= 400 status))

          (given body
            "resourceType" := "OperationOutcome"
            ["issue" 0 "severity"] := "error"
            ["issue" 0 "code"] := "value"
            ["issue" 0 "details" "coding" 0 "code"] := "MSG_ID_INVALID"
            ["issue" 0 "diagnostics"] := (format "Resource id `%s` is invalid." id)))))))

(deftest search-jobs-test
  (with-handler [handler {:blaze.test/keys [json-writer]}] (config!) []
    @(handler
      {:request-method :post
       :uri "/fhir/__admin/Task"
       :headers {"content-type" "application/fhir+json"}
       :body (json-writer (re-index-job canonical/base))})

    (let [{:keys [status] {[first-entry] "entry" :as body} :body}
          @(handler
            {:request-method :get
             :uri "/fhir/__admin/Task"
             :params {"status" "ready"}})]

      (is (= 200 status))

      (testing "the body contains a bundle"
        (is (= "Bundle" (body "resourceType"))))

      (testing "the bundle id is an LUID"
        (is (= "AAAAAAAAAAAAAAAA" (body "id"))))

      (testing "the bundle type is searchset"
        (is (= "searchset" (body "type"))))

      (testing "the total count is 1"
        (is (= 1 (body "total"))))

      (testing "the bundle contains one entry"
        (is (= 1 (count (body "entry")))))

      (testing "the entry has the right resource"
        (given (first-entry "resource")
          "resourceType" := "Task"
          "id" := "AAAAAAAAAAAAAAAA"
          ["meta" "versionId"] := "2"
          ["meta" "lastUpdated"] := (str Instant/EPOCH)
          "status" := "ready")))))

(deftest pause-job-test
  (with-redefs
   [js/pause-job
    (fn [_job-scheduler _id]
      (ac/completed-future
       (with-meta (assoc (re-index-job canonical/base) :status #fhir/code "on-hold")
         {:blaze.db/tx
          {:blaze.db.tx/instant Instant/EPOCH
           :blaze.db/t 1}})))]
    (with-handler [handler] (config!) []
      (let [{:keys [status headers body]}
            @(handler
              {:request-method :post
               :uri "/fhir/__admin/Task/AAAAAAAAAAAAAAAA/$pause"
               :headers {"content-type" "application/fhir+json"}})]

        (is (= 200 status))

        (given headers
          "Last-Modified" := "Thu, 01 Jan 1970 00:00:00 GMT"
          "ETag" := "W/\"1\"")

        (given body
          "resourceType" := "Task"
          "status" := "on-hold")))))

(deftest resume-job-test
  (with-redefs
   [js/resume-job
    (fn [_job-scheduler _id]
      (ac/completed-future
       (with-meta (assoc (re-index-job canonical/base) :status #fhir/code "in-progress")
         {:blaze.db/tx
          {:blaze.db.tx/instant Instant/EPOCH
           :blaze.db/t 1}})))]
    (with-handler [handler] (config!) []
      (let [{:keys [status headers body]}
            @(handler
              {:request-method :post
               :uri "/fhir/__admin/Task/AAAAAAAAAAAAAAAA/$resume"
               :headers {"content-type" "application/fhir+json"}})]

        (is (= 200 status))

        (given headers
          "Last-Modified" := "Thu, 01 Jan 1970 00:00:00 GMT"
          "ETag" := "W/\"1\"")

        (given body
          "resourceType" := "Task"
          "status" := "in-progress")))))

(deftest cancel-job-test
  (with-redefs
   [js/cancel-job
    (fn [_job-scheduler _id]
      (ac/completed-future
       (with-meta (assoc (re-index-job canonical/base) :status #fhir/code "cancelled")
         {:blaze.db/tx
          {:blaze.db.tx/instant Instant/EPOCH
           :blaze.db/t 1}})))]
    (with-handler [handler] (config!) []
      (let [{:keys [status headers body]}
            @(handler
              {:request-method :post
               :uri "/fhir/__admin/Task/AAAAAAAAAAAAAAAA/$cancel"
               :headers {"content-type" "application/fhir+json"}})]

        (is (= 200 status))

        (given headers
          "Last-Modified" := "Thu, 01 Jan 1970 00:00:00 GMT"
          "ETag" := "W/\"1\"")

        (given body
          "resourceType" := "Task"
          "status" := "cancelled")))))

(defn- with-cql-expr-cache [config]
  (-> (assoc config
             ::expr/cache
             {:node (ig/ref :blaze.db.main/node)
              :executor (ig/ref :blaze.test/manual-executor)}
             :blaze.test/manual-executor {})
      (assoc-in [:blaze/admin-api ::expr/cache] (ig/ref ::expr/cache))))

(deftest cql-bloom-filters-test
  (testing "without expression cache"
    (with-handler [handler] (config!) []
      (testing "not-found"
        (given @(handler
                 {:request-method :get
                  :uri "/fhir/__admin/cql/bloom-filters"})
          :status := 404
          [:body "msg"] := "The feature \"CQL Expression Cache\" is disabled."))))

  (with-handler [handler {node [:blaze.db/node :blaze.db.main/node] ::expr/keys [cache]
                          executor :blaze.test/manual-executor}] (with-cql-expr-cache (config!)) []
    (let [form '(exists (retrieve-related "Patient" (context-resource) "Observation"))
          expr (c/compile {:node node :eval-context "Patient"} form)]
      (ec/get cache expr))

    (run-all! executor)

    (testing "success"
      (given @(handler
               {:request-method :get
                :uri "/fhir/__admin/cql/bloom-filters"})
        :status := 200
        [:body count] := 1
        [:body 0 "hash"] := "1c09e3b4276df550aa7de0b81d07e19eadb3d0a5c585be4befa8f4c544f175ac"
        [:body 0 "t"] := 0
        [:body 0 "exprForm"] := "(exists (retrieve-related \"Patient\" (context-resource) \"Observation\"))"
        [:body 0 "patientCount"] := 0
        [:body 0 "memSize"] := 11981))))
