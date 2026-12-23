(ns blaze.system-test
  (:require
   [blaze.async.comp :as ac]
   [blaze.auth.protocols :as ap]
   [blaze.coerce-env :as ce]
   [blaze.db.api-stub :as api-stub :refer [with-system-data]]
   [blaze.fhir.parsing-context]
   [blaze.fhir.spec.type.system :refer [parse-date-time]]
   [blaze.fhir.test-util :refer [link-url structure-definition-repo]]
   [blaze.fhir.writing-context]
   [blaze.interaction.conditional-delete-type]
   [blaze.interaction.delete]
   [blaze.interaction.delete-history]
   [blaze.interaction.delete-history-version]
   [blaze.interaction.history.instance]
   [blaze.interaction.history.system]
   [blaze.interaction.history.type]
   [blaze.interaction.read]
   [blaze.interaction.search-compartment]
   [blaze.interaction.search-system]
   [blaze.interaction.search-type]
   [blaze.interaction.search.util :as search-util]
   [blaze.interaction.transaction]
   [blaze.interaction.vread]
   [blaze.middleware.fhir.page-id :as page-id]
   [blaze.middleware.fhir.page-id-spec]
   [blaze.module.test-util :refer [with-system]]
   [blaze.module.test-util.ring :as tu-r]
   [blaze.operation.patient.everything]
   [blaze.page-id-cipher.test-util]
   [blaze.page-store.protocols :as pp]
   [blaze.rest-api :as rest-api]
   [blaze.rest-api.async-status-cancel-handler]
   [blaze.rest-api.async-status-handler]
   [blaze.rest-api.batch-handler]
   [blaze.rest-api.capabilities-handler]
   [blaze.system :as system]
   [blaze.system-spec]
   [blaze.terminology-service :as-alias ts]
   [blaze.terminology-service-spec]
   [blaze.terminology-service.not-available]
   [blaze.test-util :as tu :refer [given-thrown]]
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.spec.alpha :as s]
   [clojure.spec.test.alpha :as st]
   [clojure.string :as str]
   [clojure.test :as test :refer [are deftest is testing]]
   [integrant.core :as ig]
   [juxt.iota :refer [given]]
   [ring.core.protocols :as rp]
   [taoensso.timbre :as log])
  (:import
   [java.io ByteArrayInputStream ByteArrayOutputStream PushbackReader]))

(st/instrument)
(log/set-min-level! :trace)

(test/use-fixtures :each tu/fixture)

(deftest resolve-config-test
  (are [config env res] (= res (system/resolve-config config env {}))
    {:a (system/->Cfg "SERVER_PORT" (s/spec nat-int?) 8080)}
    {"SERVER_PORT" "80"}
    {:a 80
     :blaze/admin-api
     {:settings
      [{:name "SERVER_PORT"
        :value 80
        :default-value 8080}]}}

    {:a (system/->Cfg "SERVER_PORT" (s/spec nat-int?) 8080)}
    nil
    {:a 8080
     :blaze/admin-api
     {:settings
      [{:name "SERVER_PORT"
        :value 8080
        :default-value 8080}]}}

    {:a (system/->Cfg "SERVER_PORT" (s/spec nat-int?) 8080)}
    {"SERVER_PORT" "a"}
    {:a ::s/invalid
     :blaze/admin-api
     {:settings
      [{:name "SERVER_PORT"
        :value ::s/invalid
        :default-value 8080}]}})

  (testing "Blank env vars are handled same as missing ones"
    (are [config env res] (= res (system/resolve-config config env {}))
      {:a (system/->Cfg "PROXY_HOST" (s/spec string?) nil)}
      {"PROXY_HOST" ""}
      {:a nil :blaze/admin-api {:settings []}}

      {:a (system/->Cfg "PROXY_HOST" (s/spec string?) nil)}
      {}
      {:a nil :blaze/admin-api {:settings []}}

      {:a (system/->Cfg "PROXY_HOST" (s/spec string?) "default")}
      {"PROXY_HOST" ""}
      {:a "default"
       :blaze/admin-api
       {:settings
        [{:name "PROXY_HOST"
          :value "default"
          :default-value "default"}]}}

      {:a (system/->Cfg "PROXY_HOST" (s/spec string?) "default")}
      {}
      {:a "default"
       :blaze/admin-api
       {:settings
        [{:name "PROXY_HOST"
          :value "default"
          :default-value "default"}]}}))

  (testing "Passwords are masked"
    (are [name]
         (let [config {:a (system/->Cfg name (s/spec string?) nil)}]
           (= {:a "secret" :blaze/admin-api {:settings [{:name name :masked true}]}}
              (system/resolve-config config {name "secret"} {})))
      "PASSWORD"
      "FOO_PASSWORD"
      "PASSWORD_FOO"
      "FOO_PASSWORD_BAR"
      "PASS"
      "FOO_PASS"
      "PASS_FOO"
      "FOO_PASS_BAR")))

(deftest merge-features-test
  (testing "the args spec rejects a bind-map that isn't a map"
    (given-thrown (system/merge-features {:base-config {} :features []} {} nil)
      :clojure.spec.alpha/failure := :instrument))

  (testing "vector"
    (given (system/merge-features
            {:base-config {:foo [:a]}
             :features [{:key :bar :name "bar" :toggle "T" :config {:foo [:b]}}]}
            {"T" "true"} {})
      :foo := [:a :b]))

  (testing "nested map"
    (given (system/merge-features
            {:base-config {:foo {:default {:read {}}}}
             :features [{:key :bar :name "bar" :toggle "T" :config {:foo {:default {:delete-history {}}}}}]}
            {"T" "true"} {})
      :foo := {:default {:read {}
                         :delete-history {}}}))

  (testing "feature enabled by a positive bind var"
    (let [blaze-edn {:base-config {}
                     :features [{:key :bar :name "bar" :toggle "T"
                                 :enabled-if-pos 'ratio :config {:foo [:a]}}]}]
      (testing "is enabled with a positive value"
        (given (system/merge-features blaze-edn {} {'ratio 0.1})
          :foo := [:a]
          [:blaze/admin-api :features 0 :enabled] := true))

      (testing "is disabled with zero"
        (given (system/merge-features blaze-edn {} {'ratio 0.0})
          :foo := nil
          [:blaze/admin-api :features 0 :enabled] := false))

      (testing "ignores the env var"
        (doseq [value ["true" "false" "0" "0.1"]]
          (given (system/merge-features blaze-edn {"T" value} {'ratio 0.0})
            :foo := nil))))

    (testing "the env var false disables the feature"
      (let [blaze-edn {:base-config {}
                       :features [{:key :bar :name "bar" :toggle "T"
                                   :enabled-if-pos 'ratio :config {:foo [:a]}}]}
            env {"T" "false"}
            {:keys [bind-map]} (ce/bindings-and-settings
                                env 'ratio ["T" ce/coerce-cache-size-ratio "0.1"])]
        (given (system/merge-features blaze-edn env bind-map)
          :foo := nil
          [:blaze/admin-api :features 0 :enabled] := false)))))

(defn- read-blaze-edn
  "Reads blaze.edn keeping tagged literals like `#blaze/ref` as tuples."
  []
  (with-open [rdr (PushbackReader. (io/reader (io/resource "blaze.edn")))]
    (edn/read {:default vector} rdr)))

(defn- feature [blaze-edn key]
  (some #(when (= key (:key %)) %) (:features blaze-edn)))

(deftest open-id-authentication-feature-test
  (let [blaze-edn {:base-config {}
                   :features [(feature (read-blaze-edn) :open-id-authentication)]}]

    (testing "without OPENID_PROVIDER_URL there is no backend"
      (given (system/merge-features blaze-edn {} {})
        :blaze.openid-auth/backend := nil
        [:blaze/rest-api :auth-backend] := nil
        [:blaze/admin-api :auth-backend] := nil))

    (testing "with OPENID_PROVIDER_URL the backend is used by both APIs"
      (given (system/merge-features blaze-edn {"OPENID_PROVIDER_URL" "http://localhost:8080"} {})
        [:blaze.openid-auth/backend :clock] := ['blaze/ref :blaze/clock]
        [:blaze/rest-api :auth-backend] := ['blaze/ref :blaze.openid-auth/backend]
        [:blaze/admin-api :auth-backend] := ['blaze/ref :blaze.openid-auth/backend]))))

(def ^:private config
  (assoc
   api-stub/mem-node-config
   :blaze/rest-api
   {:base-url "http://localhost:8080"
    :parsing-context (ig/ref :blaze.fhir.parsing-context/default)
    :writing-context (ig/ref :blaze.fhir/writing-context)
    :structure-definition-repo structure-definition-repo
    :node (ig/ref :blaze.db/node)
    :admin-node (ig/ref :blaze.db/node)
    :page-id-cipher (ig/ref :blaze.test/page-id-cipher)
    :auth-backend (ig/ref ::auth-backend)
    :search-system-handler (ig/ref :blaze.interaction/search-system)
    :transaction-handler (ig/ref :blaze.interaction/transaction)
    :history-system-handler (ig/ref :blaze.interaction.history/system)
    :async-status-handler (ig/ref ::rest-api/async-status-handler)
    :async-status-cancel-handler (ig/ref ::rest-api/async-status-cancel-handler)
    :capabilities-handler (ig/ref ::rest-api/capabilities-handler)
    :resource-patterns (ig/ref ::rest-api/resource-patterns)
    :compartments
    [#:blaze.rest-api.compartment
      {:code "Patient"
       :search-handler (ig/ref :blaze.interaction/search-compartment)}]
    :operations
    [#:blaze.rest-api.operation
      {:code "everything"
       :def-uri "http://hl7.org/fhir/OperationDefinition/Patient-everything"
       :affects-state false
       :resource-types ["Patient"]
       :instance-handler (ig/ref :blaze.operation.patient/everything)
       :instance-page-handler (ig/ref :blaze.operation.patient/everything)}]
    :job-scheduler (ig/ref :blaze/job-scheduler)
    :clock (ig/ref :blaze.test/fixed-clock)
    :rng-fn (ig/ref :blaze.test/fixed-rng-fn)}
   :blaze.db/search-param-registry
   {:structure-definition-repo structure-definition-repo}
   ::ts/not-available {}
   ::auth-backend {}
   :blaze.interaction/transaction
   {:value-set-expander (ig/ref :blaze/value-set-expander)
    :node (ig/ref :blaze.db/node)
    :batch-handler (ig/ref ::rest-api/batch-handler)
    :clock (ig/ref :blaze.test/fixed-clock)
    :rng-fn (ig/ref :blaze.test/fixed-rng-fn)}
   :blaze.interaction/read {}
   :blaze.interaction/vread {}
   :blaze.interaction/delete
   {:node (ig/ref :blaze.db/node)}
   :blaze.interaction/delete-history
   {:node (ig/ref :blaze.db/node)
    :page-id-cipher (ig/ref :blaze.test/page-id-cipher)}
   :blaze.interaction/delete-history-version
   {:node (ig/ref :blaze.db/node)}
   :blaze.interaction/conditional-delete-type
   {:value-set-expander (ig/ref :blaze/value-set-expander)
    :node (ig/ref :blaze.db/node)}
   :blaze.interaction/search-system
   {:value-set-expander (ig/ref :blaze/value-set-expander)
    ::search-util/link (ig/ref ::search-util/link)
    :clock (ig/ref :blaze.test/fixed-clock)
    :rng-fn (ig/ref :blaze.test/fixed-rng-fn)
    :page-store (ig/ref ::page-store)
    :page-id-cipher (ig/ref :blaze.test/page-id-cipher)}
   :blaze.interaction/search-type
   {:value-set-expander (ig/ref :blaze/value-set-expander)
    ::search-util/link (ig/ref ::search-util/link)
    :clock (ig/ref :blaze.test/fixed-clock)
    :rng-fn (ig/ref :blaze.test/fixed-rng-fn)
    :page-store (ig/ref ::page-store)
    :page-id-cipher (ig/ref :blaze.test/page-id-cipher)}
   :blaze.interaction/search-compartment
   {:value-set-expander (ig/ref :blaze/value-set-expander)
    ::search-util/link (ig/ref ::search-util/link)
    :clock (ig/ref :blaze.test/fixed-clock)
    :rng-fn (ig/ref :blaze.test/fixed-rng-fn)
    :page-store (ig/ref ::page-store)
    :page-id-cipher (ig/ref :blaze.test/page-id-cipher)}
   :blaze.interaction.history/system
   {::search-util/link (ig/ref ::search-util/link)
    :clock (ig/ref :blaze.test/fixed-clock)
    :rng-fn (ig/ref :blaze.test/fixed-rng-fn)
    :page-id-cipher (ig/ref :blaze.test/page-id-cipher)}
   :blaze.interaction.history/type
   {::search-util/link (ig/ref ::search-util/link)
    :clock (ig/ref :blaze.test/fixed-clock)
    :rng-fn (ig/ref :blaze.test/fixed-rng-fn)
    :page-id-cipher (ig/ref :blaze.test/page-id-cipher)}
   :blaze.interaction.history/instance
   {::search-util/link (ig/ref ::search-util/link)
    :clock (ig/ref :blaze.test/fixed-clock)
    :rng-fn (ig/ref :blaze.test/fixed-rng-fn)
    :page-id-cipher (ig/ref :blaze.test/page-id-cipher)}
   :blaze.operation.patient/everything
   {::search-util/link (ig/ref ::search-util/link)
    :clock (ig/ref :blaze.test/fixed-clock)
    :rng-fn (ig/ref :blaze.test/fixed-rng-fn)
    :page-id-cipher (ig/ref :blaze.test/page-id-cipher)}
   ::rest-api/async-status-handler
   {}
   ::rest-api/async-status-cancel-handler
   {:job-scheduler (ig/ref :blaze/job-scheduler)}
   ::rest-api/capabilities-handler
   {:version "0.1.0"
    :release-date (parse-date-time "2024-01-07")
    :structure-definition-repo structure-definition-repo
    :search-param-registry (ig/ref :blaze.db/search-param-registry)
    :terminology-service (ig/ref ::ts/local)
    :search-system-handler (ig/ref :blaze.interaction/search-system)
    :transaction-handler-active? true
    :resource-patterns (ig/ref ::rest-api/resource-patterns)}
   ::rest-api/batch-handler
   {:structure-definition-repo structure-definition-repo
    :capabilities-handler (ig/ref ::rest-api/capabilities-handler)
    :resource-patterns (ig/ref ::rest-api/resource-patterns)}
   :blaze/job-scheduler
   {:node (ig/ref :blaze.db/node)
    :clock (ig/ref :blaze.test/fixed-clock)
    :rng-fn (ig/ref :blaze.test/fixed-rng-fn)}
   ::rest-api/resource-patterns
   {:default
    {:read
     #:blaze.rest-api.interaction
      {:handler (ig/ref :blaze.interaction/read)}
     :vread
     #:blaze.rest-api.interaction
      {:handler (ig/ref :blaze.interaction/vread)}
     :delete
     #:blaze.rest-api.interaction
      {:handler (ig/ref :blaze.interaction/delete)}
     :delete-history
     #:blaze.rest-api.interaction
      {:handler (ig/ref :blaze.interaction/delete-history)}
     :delete-history-version
     #:blaze.rest-api.interaction
      {:handler (ig/ref :blaze.interaction/delete-history-version)}
     :conditional-delete-type
     #:blaze.rest-api.interaction
      {:handler (ig/ref :blaze.interaction/conditional-delete-type)}
     :search-type
     #:blaze.rest-api.interaction
      {:handler (ig/ref :blaze.interaction/search-type)}
     :history-type
     #:blaze.rest-api.interaction
      {:handler (ig/ref :blaze.interaction.history/type)}
     :history-instance
     #:blaze.rest-api.interaction
      {:handler (ig/ref :blaze.interaction.history/instance)}}}
   ::search-util/link {:fhir/version "4.0.1"}
   :blaze.test/executor {}
   :blaze.test/fixed-clock {}
   ::page-store {}
   :blaze.test/page-id-cipher {}
   :blaze.test/json-parser
   {:parsing-context (ig/ref :blaze.fhir.parsing-context/default)}
   :blaze.test/json-writer
   {:writing-context (ig/ref :blaze.fhir/writing-context)}
   [:blaze.fhir/parsing-context :blaze.fhir.parsing-context/default]
   {:structure-definition-repo structure-definition-repo}
   :blaze.fhir/writing-context
   {:structure-definition-repo structure-definition-repo}))

(defmethod ig/init-key ::auth-backend
  [_ _]
  (reify ap/AuthenticationBackend
    (-authenticate [_ _] ::identity)))

(defmethod ig/init-key ::page-store
  [_ _]
  (reify pp/PageStore
    (-get [_ _])
    (-put [_ _] (ac/completed-future "token"))))

(defn- read-value [body]
  (when body
    (let [out (ByteArrayOutputStream.)]
      (rp/write-body-to-stream body nil out)
      (.toByteArray out))))

(defn- wrap-read-value [handler]
  (fn [request respond raise]
    (handler request #(respond (update % :body read-value)) raise)))

(defn- call [handler request]
  (tu-r/call (wrap-read-value handler) request))

(defn input-stream [bs]
  (ByteArrayInputStream. bs))

(def search-bundle
  {:fhir/type :fhir/Bundle
   :type #fhir/code "batch"
   :entry
   [{:fhir/type :fhir.Bundle/entry
     :request
     {:fhir/type :fhir.Bundle.entry/request
      :method #fhir/code "GET"
      :url #fhir/uri "/Patient"}}]})

(deftest auth-test
  (with-system [{:blaze/keys [rest-api] :blaze.test/keys [json-parser json-writer]} config]
    (testing "Patient search"
      (given (call rest-api {:request-method :get :uri "/Patient"})
        :status := 200))

    (testing "Patient search as batch request"
      (given (call rest-api {:request-method :post :uri ""
                             :headers {"content-type" "application/fhir+json"}
                             :body (input-stream (json-writer search-bundle))})
        :status := 200
        [:body json-parser :entry 0 :response :status] := #fhir/string "200"))))

(deftest not-found-test
  (with-system [{:blaze/keys [rest-api] :blaze.test/keys [json-parser]} config]
    (given (call rest-api {:request-method :get :uri "/"})
      :status := 404
      [:body json-parser :fhir/type] := :fhir/OperationOutcome)))

(deftest not-acceptable-test
  (with-system [{:blaze/keys [rest-api]} config]
    (given (call rest-api {:request-method :get :uri "/Patient"
                           :headers {"accept" "text/plain"}})
      :status := 406
      :body := nil)))

(deftest read-test
  (with-system-data [{:blaze/keys [rest-api] :blaze.test/keys [json-parser]} config]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

    (testing "success"
      (given (call rest-api {:request-method :get :uri "/Patient/0"})
        :status := 200
        [:body json-parser :fhir/type] := :fhir/Patient))

    (testing "not found"
      (given (call rest-api {:request-method :get :uri "/Patient/1"})
        :status := 404
        [:body json-parser :fhir/type] := :fhir/OperationOutcome))))

(deftest vread-test
  (with-system-data [{:blaze/keys [rest-api] :blaze.test/keys [json-parser]} config]
    [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean false}]]
     [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

    (testing "current version"
      (given (call rest-api {:request-method :get :uri "/Patient/0/_history/3"})
        :status := 200
        [:body json-parser :active] := #fhir/boolean true))

    (testing "older version"
      (given (call rest-api {:request-method :get :uri "/Patient/0/_history/2"})
        :status := 200
        [:body json-parser :active] := #fhir/boolean false))

    (doseq [t [0 4]]
      (testing (format "version %d doesn't exist" t)
        (given (call rest-api {:request-method :get :uri (format "/Patient/0/_history/%d" t)})
          :status := 404
          [:body json-parser :fhir/type] := :fhir/OperationOutcome)))

    (testing "a valid version id that isn't a version number doesn't exist"
      (given (call rest-api {:request-method :get :uri "/Patient/0/_history/a"})
        :status := 404
        [:body json-parser :fhir/type] := :fhir/OperationOutcome))

    (testing "an invalid version id is rejected"
      (given (call rest-api {:request-method :get :uri "/Patient/0/_history/1_2"})
        :status := 400
        [:body json-parser :fhir/type] := :fhir/OperationOutcome
        [:body json-parser :issue 0 :code] := #fhir/code "value"
        [:body json-parser :issue 0 :diagnostics] := #fhir/string "Version id `1_2` is invalid.")))

  (testing "with deleted history"
    (with-system-data [{:blaze/keys [rest-api] :blaze.test/keys [json-parser]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean false}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]
       [[:delete-history "Patient" "0"]]]

      (testing "current version"
        (given (call rest-api {:request-method :get :uri "/Patient/0/_history/3"})
          :status := 200
          [:body json-parser :active] := #fhir/boolean true))

      (doseq [t [0 2 4]]
        (testing (format "version %d doesn't exist" t)
          (given (call rest-api {:request-method :get :uri (format "/Patient/0/_history/%d" t)})
            :status := 404
            [:body json-parser :fhir/type] := :fhir/OperationOutcome))))))

(def read-bundle
  {:fhir/type :fhir/Bundle
   :type #fhir/code "batch"
   :entry
   [{:fhir/type :fhir.Bundle/entry
     :request
     {:fhir/type :fhir.Bundle.entry/request
      :method #fhir/code "GET"
      :url #fhir/uri "/Patient/0"}}]})

(deftest batch-read-test
  (with-system [{:blaze/keys [rest-api] :blaze.test/keys [json-parser json-writer]} config]
    (given (call rest-api {:request-method :post :uri ""
                           :headers {"content-type" "application/fhir+json"}
                           :body (input-stream (json-writer read-bundle))})
      :status := 200
      [:body json-parser :entry 0 :response :status] := #fhir/string "404"
      [:body json-parser :entry 0 :response :outcome :fhir/type] := :fhir/OperationOutcome)))

(deftest batch-unsupported-media-type-test
  (with-system [{:blaze/keys [rest-api] :blaze.test/keys [json-parser]} config]
    (given (call rest-api {:request-method :post :uri ""
                           :headers {"content-type" "text/plain"}})
      :status := 415
      [:body json-parser :fhir/type] := :fhir/OperationOutcome)))

(def metadata-bundle
  {:fhir/type :fhir/Bundle
   :type #fhir/code "batch"
   :entry
   [{:fhir/type :fhir.Bundle/entry
     :request
     {:fhir/type :fhir.Bundle.entry/request
      :method #fhir/code "GET"
      :url #fhir/uri "metadata"}}]})

(deftest batch-metadata-test
  (with-system [{:blaze/keys [rest-api] :blaze.test/keys [json-parser json-writer]} config]
    (given (call rest-api {:request-method :post :uri ""
                           :headers {"content-type" "application/fhir+json"}
                           :body (input-stream (json-writer metadata-bundle))})
      :status := 200
      [:body json-parser :entry 0 :resource :fhir/type] := :fhir/CapabilityStatement
      [:body json-parser :entry 0 :response :status] := #fhir/string "200")))

(deftest delete-test
  (with-system [{:blaze/keys [rest-api] :blaze.test/keys [json-parser]} config]
    (given (call rest-api {:request-method :delete :uri "/Patient/0"})
      :status := 204
      :body := nil)

    (given (call rest-api {:request-method :get :uri "/Patient/0"})
      :status := 410
      [:body json-parser :fhir/type] := :fhir/OperationOutcome)))

(deftest delete-history-test
  (with-system-data [{:blaze/keys [rest-api] :blaze.test/keys [json-parser]} config]
    [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean false}]]
     [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

    (given (call rest-api {:request-method :delete :uri "/Patient/0/_history"})
      :status := 204
      :body := nil)

    (given (call rest-api {:request-method :get :uri "/Patient/0/_history/1"})
      :status := 404
      [:body json-parser :fhir/type] := :fhir/OperationOutcome)))

(deftest delete-history-version-test
  (with-system-data [{:blaze/keys [rest-api] :blaze.test/keys [json-parser]} config]
    ;; the first transaction (t = 1) loads the StructureDefinitions
    [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean false}]]
     [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

    (testing "the current version can't be deleted"
      (given (call rest-api {:request-method :delete :uri "/Patient/0/_history/3"})
        :status := 409
        [:body json-parser :fhir/type] := :fhir/OperationOutcome
        [:body json-parser :issue 0 :code] := #fhir/code "conflict"
        [:body json-parser :issue 0 :diagnostics] := #fhir/string "Can't delete the current version `3` of the resource `Patient/0`."))

    (testing "the historic version can be deleted"
      (given (call rest-api {:request-method :delete :uri "/Patient/0/_history/2"})
        :status := 204
        :body := nil)

      (given (call rest-api {:request-method :get :uri "/Patient/0/_history/2"})
        :status := 404
        [:body json-parser :fhir/type] := :fhir/OperationOutcome))

    (testing "deleting the version again has no effect"
      (given (call rest-api {:request-method :delete :uri "/Patient/0/_history/2"})
        :status := 204
        :body := nil))

    (testing "a valid version id that isn't a version number has no effect"
      (given (call rest-api {:request-method :delete :uri "/Patient/0/_history/a"})
        :status := 204
        :body := nil))

    (testing "an invalid version id is rejected"
      (given (call rest-api {:request-method :delete :uri "/Patient/0/_history/1_2"})
        :status := 400
        [:body json-parser :fhir/type] := :fhir/OperationOutcome
        [:body json-parser :issue 0 :code] := #fhir/code "value"
        [:body json-parser :issue 0 :diagnostics] := #fhir/string "Version id `1_2` is invalid."))

    (testing "the current version still exists"
      (given (call rest-api {:request-method :get :uri "/Patient/0/_history/3"})
        :status := 200
        [:body json-parser :active] := #fhir/boolean true))))

(deftest conditional-delete-type-test
  (with-system [{:blaze/keys [rest-api]} config]
    (given (call rest-api {:request-method :delete :uri "/Patient"})
      :status := 204)))

(defn- self-link-url
  "Returns the URL of the self link of `bundle`."
  [bundle]
  (some #(when (= "self" (-> % :relation :value)) (-> % :url :value))
        (:link bundle)))

(defn- without-self-link?
  "Returns true if the Link header value `link` carries no self link."
  [link]
  (not (str/includes? link "rel=\"self\"")))

(deftest search-system-test
  (with-system [{:blaze/keys [rest-api] :blaze.test/keys [json-parser]} config]
    (given (call rest-api {:request-method :get :uri ""})
      :status := 200
      [:headers "Link" #(str/split % #",") count] := 1
      [:headers "Link"] :? #(str/ends-with? % "rel=\"next\"")
      [:body json-parser self-link-url] := "http://localhost:8080?_count=50"
      [:body json-parser :fhir/type] := :fhir/Bundle))

  (testing "unencrypted paging params are ignored"
    (with-system-data [{:blaze/keys [rest-api] :blaze.test/keys [page-id-cipher json-parser]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Patient :id "1"}]]]

      (testing "the page id starts at the second patient"
        (given (call rest-api {:request-method :get :uri (str "/__page/" (page-id/encrypt page-id-cipher {"_count" "1" "__t" "2" "__page-type" "Patient" "__page-id" "1"}))})
          :status := 200
          [:body json-parser :entry count] := 1
          [:body json-parser :entry 0 :resource :fhir/type] := :fhir/Patient
          [:body json-parser :entry 0 :resource :id] := "1"
          [:body json-parser self-link-url] := "http://localhost:8080?_count=1"))

      (testing "the same paging params as query params don't"
        (given (call rest-api {:request-method :get :uri ""
                               :query-string "_count=1&__page-type=Patient&__page-id=1"})
          :status := 200
          [:body json-parser :entry count] := 1
          [:body json-parser :entry 0 :resource :fhir/type] :? (complement #{:fhir/Patient}))))))

(deftest search-type-test
  (testing "using GET"
    (with-system [{:blaze/keys [rest-api] :blaze.test/keys [json-parser]} config]
      (given (call rest-api {:request-method :get :uri "/Patient"})
        :status := 200
        [:headers "Link"] := nil
        [:body json-parser self-link-url] := "http://localhost:8080/Patient?_count=50"
        [:body json-parser :fhir/type] := :fhir/Bundle))

    (testing "with two patients"
      (with-system-data [{:blaze/keys [rest-api] :blaze.test/keys [page-id-cipher json-parser]} config]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]
          [:put {:fhir/type :fhir/Patient :id "1"}]]]

        (given (call rest-api {:request-method :get :uri "/Patient" :query-string "_count=1"})
          :status := 200
          [:headers "Link" #(str/split % #",") 0] := (format "<http://localhost:8080/Patient/__page/%s>;rel=\"next\"" (page-id/encrypt page-id-cipher {"_count" "1" "__t" "2" "__page-id" "1" "__page-id-stack" [""]}))
          [:body json-parser self-link-url] := "http://localhost:8080/Patient?_count=1"
          [:body json-parser :fhir/type] := :fhir/Bundle)

        (testing "fetch the second page"
          (given (call rest-api {:request-method :get :uri (str "/Patient/__page/" (page-id/encrypt page-id-cipher {"__page-id" "1" "__t" "2" "_count" "1" "__page-id-stack" [""]}))})
            :status := 200

            [:headers "Link" #(str/split % #",") 0] := (format "<http://localhost:8080/Patient/__page/%s>;rel=\"first\"" (page-id/encrypt page-id-cipher {"_count" "1" "__t" "2"}))
            [:headers "Link" #(str/split % #",") 1] := (format "<http://localhost:8080/Patient/__page/%s>;rel=\"previous\"" (page-id/encrypt page-id-cipher {"_count" "1" "__t" "2"}))
            [:body json-parser self-link-url] := "http://localhost:8080/Patient?_count=1"
            [:body json-parser :fhir/type] := :fhir/Bundle))

        (testing "fetch an unknown page"
          (given (call rest-api {:request-method :get :uri "/Patient/__page/unknown"})
            :status := 404

            [:body json-parser :fhir/type] := :fhir/OperationOutcome))

        (testing "unencrypted paging params are ignored"
          (given (call rest-api {:request-method :get :uri "/Patient" :query-string "_count=1&__page-id=1"})
            :status := 200
            [:body json-parser :entry count] := 1
            [:body json-parser :entry 0 :resource :id] := "0")

          (given (call rest-api {:request-method :get :uri "/Patient" :query-string "_count=1&__token=invalid"})
            :status := 200
            [:body json-parser :entry count] := 1
            [:body json-parser :entry 0 :resource :id] := "0")))))

  (testing "using POST"
    (testing "with unsupported media-type"
      (with-system [{:blaze/keys [rest-api] :blaze.test/keys [json-parser]} config]
        (given (call rest-api {:request-method :post :uri "/Patient/_search"
                               :headers {"content-type" "application/fhir+json"}
                               :body (input-stream (byte-array 0))})
          :status := 415
          [:body json-parser :fhir/type] := :fhir/OperationOutcome)))

    (with-system [{:blaze/keys [rest-api] :blaze.test/keys [json-parser]} config]
      (given (call rest-api {:request-method :post :uri "/Patient/_search"
                             :headers {"content-type" "application/x-www-form-urlencoded"}
                             :body (input-stream (byte-array 0))})
        :status := 200
        [:headers "Link"] := nil
        [:body json-parser self-link-url] := "http://localhost:8080/Patient?_count=50"
        [:body json-parser :fhir/type] := :fhir/Bundle))

    (testing "with two patients"
      (with-system-data [{:blaze/keys [rest-api] :blaze.test/keys [page-id-cipher json-parser]} config]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]
          [:put {:fhir/type :fhir/Patient :id "1"}]]]

        (given (call rest-api {:request-method :post :uri "/Patient/_search"
                               :query-string "_count=1"
                               :headers {"content-type" "application/x-www-form-urlencoded"}
                               :body (input-stream (byte-array 0))})
          :status := 200
          [:headers "Link" #(str/split % #",") 0] := (format "<http://localhost:8080/Patient/__page/%s>;rel=\"next\"" (page-id/encrypt page-id-cipher {"_count" "1" "__t" "2" "__page-id" "1" "__page-id-stack" [""]}))
          [:body json-parser self-link-url] := "http://localhost:8080/Patient?_count=1"
          [:body json-parser :fhir/type] := :fhir/Bundle)

        (testing "fetch the second page"
          (given (call rest-api {:request-method :post :uri (str "/Patient/__page/" (page-id/encrypt page-id-cipher {"__page-id" "1" "__t" "2" "_count" "1" "__page-id-stack" [""]}))})
            :status := 200

            [:headers "Link" #(str/split % #",") 0] := (format "<http://localhost:8080/Patient/__page/%s>;rel=\"first\"" (page-id/encrypt page-id-cipher {"_count" "1" "__t" "2"}))
            [:headers "Link" #(str/split % #",") 1] := (format "<http://localhost:8080/Patient/__page/%s>;rel=\"previous\"" (page-id/encrypt page-id-cipher {"_count" "1" "__t" "2"}))
            [:body json-parser self-link-url] := "http://localhost:8080/Patient?_count=1"
            [:body json-parser :fhir/type] := :fhir/Bundle))

        (testing "fetch an unknown page"
          (given (call rest-api {:request-method :post :uri "/Patient/__page/unknown"})
            :status := 404

            [:body json-parser :fhir/type] := :fhir/OperationOutcome))

        (testing "unencrypted paging params are ignored"
          (given (call rest-api {:request-method :post :uri "/Patient/_search"
                                 :headers {"content-type" "application/x-www-form-urlencoded"}
                                 :body (input-stream (.getBytes "_count=1&__page-id=1" "UTF-8"))})
            :status := 200
            [:body json-parser :entry count] := 1
            [:body json-parser :entry 0 :resource :id] := "0"))))))

(deftest search-compartment-test
  (with-system-data [{:blaze/keys [rest-api] :blaze.test/keys [json-parser]} config]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

    (given (call rest-api {:request-method :get :uri "/Patient/0/Observation"})
      :status := 200
      [:headers "Link"] := nil
      [:body json-parser self-link-url] := "http://localhost:8080/Patient/0/Observation?_count=50"
      [:body json-parser :fhir/type] := :fhir/Bundle))

  (testing "unencrypted paging params are ignored"
    (with-system-data [{:blaze/keys [rest-api] :blaze.test/keys [json-parser]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:put {:fhir/type :fhir/Observation :id "1"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

      (given (call rest-api {:request-method :get :uri "/Patient/0/Observation"
                             :query-string "_count=1&__page-offset=1"})
        :status := 200
        [:headers "Link"] :? without-self-link?
        [:body json-parser self-link-url] := "http://localhost:8080/Patient/0/Observation?_count=1"
        [:body json-parser :entry count] := 1
        [:body json-parser :entry 0 :resource :id] := "0"))))

(def ^:private client-paging-params
  "Paging params a client could try to supply directly."
  (str "__token=" (str/join (repeat 64 "A")) "&__t=1&__page-t=1&__page-id=1"
       "&__page-offset=1&__page-type=Observation&__page-id-stack=1"))

(defn- next-link [response]
  (some #(when (str/ends-with? % ";rel=\"next\"") %)
        (str/split (get-in response [:headers "Link"]) #",")))

(deftest history-system-test
  (with-system-data [{:blaze/keys [rest-api] :blaze.test/keys [json-parser]} config]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

    (given (call rest-api {:request-method :get :uri "/_history"})
      :status := 200
      [:headers "Link"] :? without-self-link?
      [:body json-parser self-link-url] := "http://localhost:8080/_history?_count=50"
      [:body json-parser :fhir/type] := :fhir/Bundle
      [:body json-parser :entry 0 :resource :id] := "0"))

  (with-system-data [{:blaze/keys [rest-api] :blaze.test/keys [page-id-cipher json-parser]} config]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]]
     [[:put {:fhir/type :fhir/Patient :id "1"}]]]

    (testing "unencrypted paging params are ignored"
      (given (call rest-api {:request-method :get :uri "/_history"
                             :query-string "__page-t=2&__page-type=Patient&__page-id=0"})
        :status := 200
        [:body json-parser :entry 0 :resource :id] := "1"))

    (testing "the next link doesn't carry client paging params"
      (let [page-id (page-id/encrypt page-id-cipher {"_count" "1" "__t" "3" "__page-t" "2" "__page-type" "Patient" "__page-id" "0"})]
        (given (call rest-api {:request-method :get :uri "/_history"
                               :query-string (str "_count=1&" client-paging-params)})
          :status := 200
          next-link := (format "<http://localhost:8080/__history-page/%s>;rel=\"next\"" page-id)
          [:headers "Link"] :? without-self-link?
          [:body json-parser :entry count] := 1
          [:body json-parser :entry 0 :resource :id] := "1")

        (testing "fetch the second page"
          (given (call rest-api {:request-method :get :uri (str "/__history-page/" page-id)})
            :status := 200
            [:body json-parser :entry count] := 1
            [:body json-parser :entry 0 :resource :id] := "0"))))))

(deftest history-type-test
  (with-system-data [{:blaze/keys [rest-api] :blaze.test/keys [json-parser]} config]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

    (given (call rest-api {:request-method :get :uri "/Patient/_history"})
      :status := 200
      [:headers "Link"] := nil
      [:body json-parser self-link-url] := "http://localhost:8080/Patient/_history?_count=50"
      [:body json-parser :fhir/type] := :fhir/Bundle))

  (with-system-data [{:blaze/keys [rest-api] :blaze.test/keys [page-id-cipher json-parser]} config]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]]
     [[:put {:fhir/type :fhir/Patient :id "1"}]]]

    (testing "unencrypted paging params are ignored"
      (given (call rest-api {:request-method :get :uri "/Patient/_history"
                             :query-string "__page-t=1"})
        :status := 200
        [:body json-parser :entry count] := 2))

    (testing "the next link doesn't carry client paging params"
      (let [page-id (page-id/encrypt page-id-cipher {"_count" "1" "__t" "3" "__page-t" "2" "__page-id" "0"})]
        (given (call rest-api {:request-method :get :uri "/Patient/_history"
                               :query-string (str "_count=1&" client-paging-params)})
          :status := 200
          next-link := (format "<http://localhost:8080/Patient/__history-page/%s>;rel=\"next\"" page-id)
          [:body json-parser :entry count] := 1
          [:body json-parser :entry 0 :resource :id] := "1")

        (testing "fetch the second page"
          (given (call rest-api {:request-method :get :uri (str "/Patient/__history-page/" page-id)})
            :status := 200
            [:body json-parser :entry count] := 1
            [:body json-parser :entry 0 :resource :id] := "0"))))))

(deftest history-instance-test
  (with-system-data [{:blaze/keys [rest-api] :blaze.test/keys [page-id-cipher json-parser]} config]
    [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean false}]]
     [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

    (given (call rest-api {:request-method :get :uri "/Patient/0/_history"})
      :status := 200
      [:headers "Link"] := nil
      [:body json-parser self-link-url] := "http://localhost:8080/Patient/0/_history?_count=50"
      [:body json-parser :fhir/type] := :fhir/Bundle)

    (testing "unencrypted paging params are ignored"
      (given (call rest-api {:request-method :get :uri "/Patient/0/_history"
                             :query-string "__page-t=1"})
        :status := 200
        [:body json-parser :entry count] := 2))

    (testing "the next link doesn't carry client paging params"
      (let [page-id (page-id/encrypt page-id-cipher {"_count" "1" "__t" "3" "__page-t" "2"})]
        (given (call rest-api {:request-method :get :uri "/Patient/0/_history"
                               :query-string (str "_count=1&" client-paging-params)})
          :status := 200
          next-link := (format "<http://localhost:8080/Patient/0/__history-page/%s>;rel=\"next\"" page-id)
          [:body json-parser :entry count] := 1
          [:body json-parser :entry 0 :resource :active] := #fhir/boolean true)

        (testing "fetch the second page"
          (given (call rest-api {:request-method :get :uri (str "/Patient/0/__history-page/" page-id)})
            :status := 200
            [:body json-parser :entry count] := 1
            [:body json-parser :entry 0 :resource :active] := #fhir/boolean false))))))

(deftest patient-everything-test
  (with-system-data [{:blaze/keys [rest-api] :blaze.test/keys [page-id-cipher json-parser]} config]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]
      [:put {:fhir/type :fhir/Observation :id "0"
             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

    (given (call rest-api {:request-method :get :uri "/Patient/0/$everything"})
      :status := 200
      [:body json-parser :entry count] := 2)

    (testing "unencrypted paging params are ignored"
      (let [page-id (page-id/encrypt page-id-cipher {"_count" "1" "__t" "2" "__page-offset" "1"})
            {:keys [body] :as response}
            (call rest-api {:request-method :get :uri "/Patient/0/$everything"
                            :query-string (str "_count=1&" client-paging-params)})]

        (given response
          :status := 200
          [:body json-parser :entry count] := 1
          [:body json-parser :entry 0 :resource :fhir/type] := :fhir/Patient)

        (testing "the next link doesn't carry client paging params"
          (is (= (str "http://localhost:8080/Patient/0/__everything-page/" page-id)
                 (link-url (json-parser body) "next"))))

        (testing "fetch the second page"
          (given (call rest-api {:request-method :get :uri (str "/Patient/0/__everything-page/" page-id)})
            :status := 200
            [:body json-parser :entry count] := 1
            [:body json-parser :entry 0 :resource :fhir/type] := :fhir/Observation))))))

(deftest redirect-slash-test
  (with-system [{:blaze/keys [rest-api]} config]
    (given (call rest-api {:request-method :get :uri "/Patient/"})
      :status := 301
      [:headers "Location"] := "/Patient")))
