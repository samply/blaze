(ns blaze.interaction.transaction-test
  "Specifications relevant for the FHIR batch/transaction interaction:

  https://www.hl7.org/fhir/http.html#transaction
  https://www.hl7.org/fhir/operationoutcome.html
  https://www.hl7.org/fhir/http.html#ops"
  (:require
   [blaze.anomaly :as ba]
   [blaze.async.comp :as ac]
   [blaze.db.api :as d]
   [blaze.db.api-stub :as api-stub :refer [with-db with-system-data]]
   [blaze.db.resource-store :as rs]
   [blaze.db.spec]
   [blaze.fhir.search-clauses-spec]
   [blaze.fhir.spec.type :as type]
   [blaze.fhir.spec.type-spec]
   [blaze.fhir.util :as fu]
   [blaze.handler.util :as handler-util]
   [blaze.interaction.conditional-delete-type]
   [blaze.interaction.create]
   [blaze.interaction.delete]
   [blaze.interaction.delete-history]
   [blaze.interaction.delete-history-version]
   [blaze.interaction.history.instance]
   [blaze.interaction.read]
   [blaze.interaction.search-type]
   [blaze.interaction.search.util :as search-util]
   [blaze.interaction.test-util :refer [icd-10-gm-c69-c72-vcl icd-10-gm-code-system icd-10-gm-concept icd-10-gm-empty-vcl icd-10-gm-empty-vcl-msg type-query-failing-at with-tx-in-between wrap-error]]
   [blaze.interaction.transaction]
   [blaze.interaction.update]
   [blaze.interaction.util-spec]
   [blaze.interaction.vread]
   [blaze.middleware.fhir.db :as db]
   [blaze.middleware.fhir.db-spec]
   [blaze.module-spec]
   [blaze.module.test-util :refer [given-failed-system]]
   [blaze.page-id-cipher.test-util]
   [blaze.page-store-spec]
   [blaze.page-store.local]
   [blaze.test-util :as tu]
   [blaze.util-spec]
   [blaze.validator.protocols :as p]
   [clojure.spec.alpha :as s]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [deftest is testing]]
   [integrant.core :as ig]
   [juxt.iota :refer [given]]
   [reitit.core :as reitit]
   [reitit.ring]
   [ring.middleware.params :refer [wrap-params]]
   [ring.util.codec :as codec]
   [ring.util.response :as ring]
   [taoensso.timbre :as log]))

(st/instrument)
(log/set-min-level! :trace)

(test/use-fixtures :each tu/fixture)

(def operation-outcome
  #fhir/uri "http://terminology.hl7.org/CodeSystem/operation-outcome")

(def base-url "base-url-115515")

(def ^:private wrap-db
  {:name :db
   :wrap db/wrap-db})

(defn- type-route
  [type {:keys [node create-handler search-type-handler
                conditional-delete-type-handler]}]
  [(str "/" type)
   {:name (keyword type "type")
    :fhir.resource/type type
    :get {:interaction "search-type"
          :middleware [[wrap-db node]]
          :handler (wrap-params search-type-handler)}
    :post {:interaction "create" :handler create-handler}
    :delete {:interaction "conditional-delete-type"
             :handler conditional-delete-type-handler}}])

(defn- page-route [type {:keys [node search-type-handler]}]
  [(str "/" type "/__page")
   {:name (keyword type "page")
    :conflicting true
    :fhir.resource/type type
    :get {:interaction "search-type"
          :middleware [[wrap-db node]]
          :handler (wrap-params search-type-handler)}}])

(defn- instance-route
  [type {:keys [node read-handler delete-handler update-handler]}]
  [(str "/" type "/{id}")
   {:name (keyword type "instance")
    :conflicting true
    :fhir.resource/type type
    :get {:interaction "read"
          :middleware [[wrap-db node]]
          :handler read-handler}
    :delete {:interaction "delete" :handler delete-handler}
    :put {:interaction "update" :handler update-handler}}])

(defmethod ig/init-key ::router
  [_ {:keys [node vread-handler history-instance-handler delete-history-handler
             delete-history-version-handler batch?]
      :as config}]
  (reitit.ring/router
   [["/metadata"
     {:interaction "capabilities"
      :get
      (fn [_]
        (ac/completed-future
         (ring/response {:fhir/type :fhir/CapabilityStatement})))}]
    (type-route "Binary" config)
    (instance-route "Binary" config)
    (type-route "DocumentReference" config)
    (instance-route "DocumentReference" config)
    (type-route "Observation" config)
    (page-route "Observation" config)
    (instance-route "Observation" config)
    (type-route "Patient" config)
    (page-route "Patient" config)
    (instance-route "Patient" config)
    ["/Patient/{id}/_history"
     {:name :Patient/history-instance
      :fhir.resource/type "Patient"
      :get {:interaction "history-instance"
            :middleware [[wrap-db node]]
            :handler (wrap-params history-instance-handler)}
      :delete {:interaction "delete-history" :handler delete-history-handler}}]
    ["/Patient/{id}/__history-page/{page-id}"
     {:name :Patient/history-instance-page
      :fhir.resource/type "Patient"}]
    ["/Patient/{id}/_history/{vid}"
     {:name :Patient/versioned-instance
      :fhir.resource/type "Patient"
      :get {:interaction "vread"
            :middleware [[wrap-db node]]
            :handler vread-handler}
      :delete {:interaction "delete-history-version"
               :handler delete-history-version-handler}}]]
   (cond-> {:syntax :bracket}
     batch?
     (assoc :reitit.middleware/transform
            (fn [middleware]
              (into [] (remove (comp #{:db} :name)) middleware))))))

(defmethod ig/init-key ::batch-handler [_ {:keys [router]}]
  (reitit.ring/ring-handler router handler-util/default-batch-handler))

(derive ::batch-router ::router)

(def ^:private config
  (assoc
   api-stub/mem-node-config
   :blaze.interaction/transaction
   {:value-set-expander (ig/ref :blaze/value-set-expander)
    :node (ig/ref :blaze.db/node)
    :batch-handler (ig/ref ::batch-handler)
    :clock (ig/ref :blaze.test/fixed-clock)
    :rng-fn (ig/ref :blaze.test/fixed-rng-fn)}

   :blaze.interaction/create
   {:value-set-expander (ig/ref :blaze/value-set-expander)
    :node (ig/ref :blaze.db/node)
    :clock (ig/ref :blaze.test/fixed-clock)
    :rng-fn (ig/ref :blaze.test/fixed-rng-fn)}

   :blaze.interaction/search-type
   {:value-set-expander (ig/ref :blaze/value-set-expander)
    ::search-util/link (ig/ref ::search-util/link)
    :clock (ig/ref :blaze.test/fixed-clock)
    :rng-fn (ig/ref :blaze.test/fixed-rng-fn)
    :page-store (ig/ref :blaze.page-store/local)
    :page-id-cipher (ig/ref :blaze.test/page-id-cipher)}

   :blaze.interaction/read
   {:node (ig/ref :blaze.db/node)}

   :blaze.interaction/vread {}

   :blaze.interaction/delete
   {:node (ig/ref :blaze.db/node)}

   :blaze.interaction/update
   {:node (ig/ref :blaze.db/node)}

   :blaze.interaction/conditional-delete-type
   {:value-set-expander (ig/ref :blaze/value-set-expander)
    :node (ig/ref :blaze.db/node)}

   :blaze.interaction/delete-history
   {:node (ig/ref :blaze.db/node)
    :page-id-cipher (ig/ref :blaze.test/page-id-cipher)}

   :blaze.interaction/delete-history-version
   {:node (ig/ref :blaze.db/node)}

   :blaze.interaction.history/instance
   {::search-util/link (ig/ref ::search-util/link)
    :clock (ig/ref :blaze.test/fixed-clock)
    :rng-fn (ig/ref :blaze.test/fixed-rng-fn)
    :page-id-cipher (ig/ref :blaze.test/page-id-cipher)}

   ::batch-handler
   {:router (ig/ref ::batch-router)}

   ::router
   {:node (ig/ref :blaze.db/node)
    :create-handler (ig/ref :blaze.interaction/create)
    :search-type-handler (ig/ref :blaze.interaction/search-type)
    :read-handler (ig/ref :blaze.interaction/read)
    :vread-handler (ig/ref :blaze.interaction/vread)
    :delete-handler (ig/ref :blaze.interaction/delete)
    :update-handler (ig/ref :blaze.interaction/update)
    :conditional-delete-type-handler (ig/ref :blaze.interaction/conditional-delete-type)
    :history-instance-handler (ig/ref :blaze.interaction.history/instance)
    :delete-history-handler (ig/ref :blaze.interaction/delete-history)
    :delete-history-version-handler (ig/ref :blaze.interaction/delete-history-version)}

   ::batch-router
   {:batch? true
    :node (ig/ref :blaze.db/node)
    :create-handler (ig/ref :blaze.interaction/create)
    :search-type-handler (ig/ref :blaze.interaction/search-type)
    :read-handler (ig/ref :blaze.interaction/read)
    :vread-handler (ig/ref :blaze.interaction/vread)
    :delete-handler (ig/ref :blaze.interaction/delete)
    :update-handler (ig/ref :blaze.interaction/update)
    :conditional-delete-type-handler (ig/ref :blaze.interaction/conditional-delete-type)
    :history-instance-handler (ig/ref :blaze.interaction.history/instance)
    :delete-history-handler (ig/ref :blaze.interaction/delete-history)
    :delete-history-version-handler (ig/ref :blaze.interaction/delete-history-version)}

   :blaze/job-scheduler
   {:node (ig/ref :blaze.db/node)
    :clock (ig/ref :blaze.test/fixed-clock)
    :rng-fn (ig/ref :blaze.test/fixed-rng-fn)}

   ::search-util/link {:fhir/version "4.0.1"}
   :blaze.page-store/local {}
   :blaze.test/fixed-rng {}
   :blaze.test/page-id-cipher {}))

(deftest init-handler-test
  (testing "nil config"
    (given-failed-system {:blaze.interaction/transaction nil}
      :key := :blaze.interaction/transaction
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `map?))

  (testing "missing config"
    (given-failed-system {:blaze.interaction/transaction {}}
      :key := :blaze.interaction/transaction
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `(fn ~'[%] (contains? ~'% :node))
      [:cause-data ::s/problems 1 :pred] := `(fn ~'[%] (contains? ~'% :batch-handler))
      [:cause-data ::s/problems 2 :pred] := `(fn ~'[%] (contains? ~'% :clock))
      [:cause-data ::s/problems 3 :pred] := `(fn ~'[%] (contains? ~'% :rng-fn))
      [:cause-data ::s/problems 4 :pred] := `(fn ~'[%] (contains? ~'% :value-set-expander))))

  (testing "missing batch-handler"
    (given-failed-system (update config :blaze.interaction/transaction dissoc :batch-handler)
      :key := :blaze.interaction/transaction
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `(fn ~'[%] (contains? ~'% :batch-handler))))

  (testing "missing clock"
    (given-failed-system (update config :blaze.interaction/transaction dissoc :clock)
      :key := :blaze.interaction/transaction
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `(fn ~'[%] (contains? ~'% :clock))))

  (testing "missing rng-fn"
    (given-failed-system (update config :blaze.interaction/transaction dissoc :rng-fn)
      :key := :blaze.interaction/transaction
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `(fn ~'[%] (contains? ~'% :rng-fn))))

  (testing "missing value-set-expander"
    (given-failed-system (update config :blaze.interaction/transaction dissoc :value-set-expander)
      :key := :blaze.interaction/transaction
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `(fn ~'[%] (contains? ~'% :value-set-expander))))

  (testing "invalid node"
    (given-failed-system (assoc-in config [:blaze.interaction/transaction :node] ::invalid)
      :key := :blaze.interaction/transaction
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :via] := [:blaze.db/node]
      [:cause-data ::s/problems 0 :val] := ::invalid))

  (testing "invalid batch-handler"
    (given-failed-system (assoc-in config [:blaze.interaction/transaction :batch-handler] ::invalid)
      :key := :blaze.interaction/transaction
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :via] := [:blaze.rest-api/batch-handler]
      [:cause-data ::s/problems 0 :val] := ::invalid))

  (testing "invalid clock"
    (given-failed-system (assoc-in config [:blaze.interaction/transaction :clock] ::invalid)
      :key := :blaze.interaction/transaction
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :via] := [:blaze/clock]
      [:cause-data ::s/problems 0 :val] := ::invalid))

  (testing "invalid rng-fn"
    (given-failed-system (assoc-in config [:blaze.interaction/transaction :rng-fn] ::invalid)
      :key := :blaze.interaction/transaction
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :via] := [:blaze/rng-fn]
      [:cause-data ::s/problems 0 :val] := ::invalid))

  (testing "invalid value-set-expander"
    (given-failed-system (assoc-in config [:blaze.interaction/transaction :value-set-expander] ::invalid)
      :key := :blaze.interaction/transaction
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :via] := [:blaze/value-set-expander]
      [:cause-data ::s/problems 0 :val] := ::invalid))

  (testing "invalid validator"
    (given-failed-system (assoc-in config [:blaze.interaction/transaction :validator] ::invalid)
      :key := :blaze.interaction/transaction
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :via] := [:blaze/validator]
      [:cause-data ::s/problems 0 :val] := ::invalid)))

(defn wrap-defaults [handler router]
  (fn [request]
    (handler
     (assoc request
            :blaze/base-url base-url
            ::reitit/router router))))

(defmacro with-handler [[handler-binding & [node-binding]] & more]
  (let [[txs body] (api-stub/extract-txs-body more)]
    `(with-system-data [{handler# :blaze.interaction/transaction
                         router# ::router
                         node# :blaze.db/node} config]
       ~txs
       (let [~handler-binding (-> handler# (wrap-defaults router#)
                                  wrap-error)
             ~(or node-binding '_) node#]
         ~@body))))

(deftest handler-missing-body-test
  (with-handler [handler]
    (let [{:keys [status body]}
          @(handler {})]

      (testing "returns error"
        (is (= 400 status))

        (given body
          :fhir/type := :fhir/OperationOutcome
          [:issue 0 :severity] := #fhir/code "error"
          [:issue 0 :code] := #fhir/code "invalid"
          [:issue 0 :diagnostics] := #fhir/string "Missing Bundle.")))))

(deftest handler-wrong-resource-type-test
  (with-handler [handler]
    (let [{:keys [status body]}
          @(handler {:body {:fhir/type :fhir/Patient}})]

      (testing "returns error"
        (is (= 400 status))

        (given body
          :fhir/type := :fhir/OperationOutcome
          [:issue 0 :severity] := #fhir/code "error"
          [:issue 0 :code] := #fhir/code "value"
          [:issue 0 :diagnostics] := #fhir/string "Expected a Bundle resource but got a Patient resource.")))))

(deftest handler-wrong-bundle-type-test
  (with-handler [handler]
    (let [{:keys [status body]}
          @(handler
            {:body
             {:fhir/type :fhir/Bundle
              :type #fhir/code "foo"}})]

      (testing "returns error"
        (is (= 400 status))

        (given body
          :fhir/type := :fhir/OperationOutcome
          [:issue 0 :severity] := #fhir/code "error"
          [:issue 0 :code] := #fhir/code "value"
          [:issue 0 :diagnostics] := #fhir/string "Expected a Bundle type of batch or transaction but was `foo`.")))))

(deftest handler-empty-bundle-test
  (doseq [type ["transaction" "batch"]]
    (testing (format "On %s bundle" type)
      (with-handler [handler]
        (let [{:keys [status headers body]}
              @(handler
                {:body
                 {:fhir/type :fhir/Bundle
                  :type (type/code type)}})]

          (testing "response status"
            (is (= 200 status)))

          (testing "lists no applied preference"
            (is (nil? (get headers "Preference-Applied"))))

          (testing "bundle"
            (given body
              :fhir/type := :fhir/Bundle
              :id := "AAAAAAAAAAAAAAAA"
              :type := (type/code (str type "-response"))
              :entry :? empty?))))

      (testing "with preferences"
        (doseq [[prefer preference-applied]
                [["return=minimal" "return=minimal"]
                 ["return=representation" "return=representation"]
                 ["return=invalid" nil]
                 ["handling=strict" nil]]]
          (with-handler [handler]
            (given @(handler
                     {:headers {"prefer" prefer}
                      :body
                      {:fhir/type :fhir/Bundle
                       :type (type/code type)}})
              :status := 200
              [:headers "Preference-Applied"] := preference-applied))))))

  (testing "the return preference OperationOutcome"
    (testing "is listed on batches, whose entries honor it"
      (with-handler [handler]
        (given @(handler
                 {:headers {"prefer" "return=OperationOutcome"}
                  :body
                  {:fhir/type :fhir/Bundle
                   :type #fhir/code "batch"}})
          :status := 200
          [:headers "Preference-Applied"] := "return=OperationOutcome")))

    (testing "isn't listed on transactions, whose entries don't honor it"
      (with-handler [handler]
        (given @(handler
                 {:headers {"prefer" "return=OperationOutcome"}
                  :body
                  {:fhir/type :fhir/Bundle
                   :type #fhir/code "transaction"}})
          :status := 200
          [:headers "Preference-Applied"] := nil)))))

(deftest handler-update-interaction-test
  (doseq [type ["transaction" "batch"]]
    (testing (format "On %s bundle" type)
      (testing "and newly created resource"
        (let [entries
              [{:fhir/type :fhir.Bundle/entry
                :resource
                {:fhir/type :fhir/Patient :id "0"}
                :request
                {:fhir/type :fhir.Bundle.entry/request
                 :method #fhir/code "PUT"
                 :url #fhir/uri "Patient/0"}}]]

          (testing "without return preference"
            (with-handler [handler]
              (let [{:keys [status headers body]
                     {[{:keys [resource response]}] :entry} :body}
                    @(handler
                      {:body
                       {:fhir/type :fhir/Bundle
                        :type (type/code type)
                        :entry entries}})]

                (testing "response status"
                  (is (= 200 status)))

                (testing "lists no applied preference"
                  (is (nil? (get headers "Preference-Applied"))))

                (testing "bundle"
                  (given body
                    :fhir/type := :fhir/Bundle
                    :id := "AAAAAAAAAAAAAAAA"
                    :type := (type/code (str type "-response"))))

                (testing "entry resource"
                  (is (nil? resource)))

                (testing "entry response"
                  (given response
                    :status := #fhir/string "201"
                    :location := (type/uri (str base-url "/Patient/0/_history/1"))
                    :etag := #fhir/string "W/\"1\""
                    :lastModified := #fhir/instant #system/date-time "1970-01-01T00:00:00Z")))))

          (testing "with representation return preference"
            (with-handler [handler]
              (let [{:keys [status headers body]
                     {[{:keys [resource response]}] :entry} :body}
                    @(handler
                      {:headers {"prefer" "return=representation"}
                       :body
                       {:fhir/type :fhir/Bundle
                        :type (type/code type)
                        :entry entries}})]

                (testing "response status"
                  (is (= 200 status)))

                (testing "lists the return preference as applied"
                  (is (= "return=representation" (get headers "Preference-Applied"))))

                (testing "bundle"
                  (given body
                    :fhir/type := :fhir/Bundle
                    :id := "AAAAAAAAAAAAAAAA"
                    :type := (type/code (str type "-response"))))

                (testing "entry resource"
                  (given resource
                    :fhir/type := :fhir/Patient
                    :id := "0"
                    [:meta :versionId] := #fhir/id "1"
                    [:meta :lastUpdated] := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"))

                (testing "entry response"
                  (given response
                    :status := #fhir/string "201"
                    :location := (type/uri (str base-url "/Patient/0/_history/1"))
                    :etag := #fhir/string "W/\"1\""
                    :lastModified := #fhir/instant #system/date-time "1970-01-01T00:00:00Z")))))))

      (testing "and updated resource"
        (let [entries
              [{:fhir/type :fhir.Bundle/entry
                :resource
                {:fhir/type :fhir/Patient :id "0"
                 :gender #fhir/code "male"}
                :request
                {:fhir/type :fhir.Bundle.entry/request
                 :method #fhir/code "PUT"
                 :url #fhir/uri "Patient/0"}}]]

          (testing "without return preference"
            (with-handler [handler]
              [[[:put {:fhir/type :fhir/Patient :id "0"
                       :gender #fhir/code "female"}]]]

              (let [{:keys [status body]
                     {[{:keys [resource response]}] :entry} :body}
                    @(handler
                      {:body
                       {:fhir/type :fhir/Bundle
                        :type (type/code type)
                        :entry entries}})]

                (testing "response status"
                  (is (= 200 status)))

                (testing "bundle"
                  (given body
                    :fhir/type := :fhir/Bundle
                    :id := "AAAAAAAAAAAAAAAA"
                    :type := (type/code (str type "-response"))))

                (testing "entry resource"
                  (is (nil? resource)))

                (testing "entry response"
                  (given response
                    :status := #fhir/string "200"
                    :etag := #fhir/string "W/\"2\""
                    :lastModified := #fhir/instant #system/date-time "1970-01-01T00:00:00Z")))))

          (testing "with representation return preference"
            (with-handler [handler]
              [[[:put {:fhir/type :fhir/Patient :id "0"
                       :gender #fhir/code "female"}]]]

              (let [{:keys [status body]
                     {[{:keys [resource response]}] :entry} :body}
                    @(handler
                      {:headers {"prefer" "return=representation"}
                       :body
                       {:fhir/type :fhir/Bundle
                        :type (type/code type)
                        :entry entries}})]

                (testing "response status"
                  (is (= 200 status)))

                (testing "bundle"
                  (given body
                    :fhir/type := :fhir/Bundle
                    :id := "AAAAAAAAAAAAAAAA"
                    :type := (type/code (str type "-response"))))

                (testing "entry resource"
                  (given resource
                    :fhir/type := :fhir/Patient
                    :id := "0"
                    :gender := #fhir/code "male"
                    [:meta :versionId] := #fhir/id "2"
                    [:meta :lastUpdated] := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"))

                (testing "entry response"
                  (given response
                    :status := #fhir/string "200"
                    :etag := #fhir/string "W/\"2\""
                    :lastModified := #fhir/instant #system/date-time "1970-01-01T00:00:00Z")))))))

      (testing "with identical content"
        (let [entries
              [{:fhir/type :fhir.Bundle/entry
                :resource
                {:fhir/type :fhir/Patient :id "0"
                 :meta (type/meta {:versionId #fhir/id "1"
                                   :lastUpdated #fhir/instant #system/date-time "1970-01-01T00:00:00Z"})
                 :gender #fhir/code "female"}
                :request
                {:fhir/type :fhir.Bundle.entry/request
                 :method #fhir/code "PUT"
                 :url #fhir/uri "Patient/0"}}]]

          (testing "without return preference"
            (with-handler [handler]
              [[[:put {:fhir/type :fhir/Patient :id "0"
                       :gender #fhir/code "female"}]]]

              (let [{:keys [status body]
                     {[{:keys [resource response]}] :entry} :body}
                    @(handler
                      {:body
                       {:fhir/type :fhir/Bundle
                        :type (type/code type)
                        :entry entries}})]

                (testing "response status"
                  (is (= 200 status)))

                (testing "bundle"
                  (given body
                    :fhir/type := :fhir/Bundle
                    :id := "AAAAAAAAAAAAAAAA"
                    :type := (type/code (str type "-response"))))

                (testing "entry resource"
                  (is (nil? resource)))

                (testing "entry response"
                  (given response
                    :status := #fhir/string "200"
                    :etag := #fhir/string "W/\"1\""
                    :lastModified := #fhir/instant #system/date-time "1970-01-01T00:00:00Z")))))

          (testing "with representation return preference"
            (with-handler [handler]
              [[[:put {:fhir/type :fhir/Patient :id "0"
                       :gender #fhir/code "female"}]]]

              (let [{:keys [status body]
                     {[{:keys [resource response]}] :entry} :body}
                    @(handler
                      {:headers {"prefer" "return=representation"}
                       :body
                       {:fhir/type :fhir/Bundle
                        :type (type/code type)
                        :entry entries}})]

                (testing "response status"
                  (is (= 200 status)))

                (testing "bundle"
                  (given body
                    :fhir/type := :fhir/Bundle
                    :id := "AAAAAAAAAAAAAAAA"
                    :type := (type/code (str type "-response"))))

                (testing "entry resource"
                  (given resource
                    :fhir/type := :fhir/Patient
                    :id := "0"
                    :gender := #fhir/code "female"
                    [:meta :versionId] := #fhir/id "1"
                    [:meta :lastUpdated] := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"))

                (testing "entry response"
                  (given response
                    :status := #fhir/string "200"
                    :etag := #fhir/string "W/\"1\""
                    :lastModified := #fhir/instant #system/date-time "1970-01-01T00:00:00Z")))))

          (testing "and content changing transaction in between"
            (with-handler [handler node]
              [[[:put {:fhir/type :fhir/Patient :id "0"
                       :gender #fhir/code "female"}]]]

              ;; the transaction isn't indexed before the handler call, so that
              ;; the handler sees the first version of the patient
              (with-tx-in-between [node [[:put {:fhir/type :fhir/Patient :id "0"
                                                :gender #fhir/code "male"}]]]
                (let [{:keys [status body]
                       {[{:keys [resource response]}] :entry} :body}
                      @(handler
                        {:body
                         {:fhir/type :fhir/Bundle
                          :type (type/code type)
                          :entry entries}})]

                  (testing "response status"
                    (is (= 200 status)))

                  (testing "bundle"
                    (given body
                      :fhir/type := :fhir/Bundle
                      :id := "AAAAAAAAAAAAAAAA"
                      :type := (type/code (str type "-response"))))

                  (testing "entry resource"
                    (is (nil? resource)))

                  (testing "entry response"
                    (given response
                      :status := #fhir/string "200"
                      :etag := #fhir/string "W/\"4\""
                      :lastModified := #fhir/instant #system/date-time "1970-01-01T00:00:00Z")))))))))))

(deftest handler-update-identical-content-of-other-transaction-test
  (doseq [type ["transaction" "batch"]]
    (testing (format "On %s bundle" type)
      (with-handler [handler node]
        []

        ;; the transaction isn't indexed before the handler call, so that the
        ;; handler doesn't see the patient
        (with-tx-in-between [node [[:put {:fhir/type :fhir/Patient :id "0"}]]]
          (let [{:keys [status] {[{:keys [response]}] :entry} :body}
                @(handler
                  {:body
                   {:fhir/type :fhir/Bundle
                    :type (type/code type)
                    :entry
                    [{:fhir/type :fhir.Bundle/entry
                      :resource {:fhir/type :fhir/Patient :id "0"}
                      :request
                      {:fhir/type :fhir.Bundle.entry/request
                       :method #fhir/code "PUT"
                       :url #fhir/uri "Patient/0"}}]}})]

            (testing "response status"
              (is (= 200 status)))

            (testing "entry response"
              (given response
                :status := #fhir/string "200"
                :location := nil
                :etag := #fhir/string "W/\"1\""
                :lastModified := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"))))))))

(deftest handler-create-interaction-test
  (doseq [type ["transaction" "batch"]]
    (testing (format "On %s bundle" type)
      (let [entries
            [{:fhir/type :fhir.Bundle/entry
              :resource
              {:fhir/type :fhir/Patient}
              :request
              {:fhir/type :fhir.Bundle.entry/request
               :method #fhir/code "POST"
               :url #fhir/uri "Patient"}}]]

        (testing "without return preference"
          (with-handler [handler]
            (let [{:keys [status body]
                   {[{:keys [resource response]}] :entry} :body}
                  @(handler
                    {:body
                     {:fhir/type :fhir/Bundle
                      :type (type/code type)
                      :entry entries}})]

              (testing "response status"
                (is (= 200 status)))

              (testing "bundle"
                (given body
                  :fhir/type := :fhir/Bundle
                  :id := "AAAAAAAAAAAAAAAA"
                  :type := (type/code (str type "-response"))))

              (testing "entry resource"
                (is (nil? resource)))

              (testing "entry response"
                (given response
                  :status := #fhir/string "201"
                  :location := (type/uri (str base-url "/Patient/AAAAAAAAAAAAAAAA/_history/1"))
                  :etag := #fhir/string "W/\"1\""
                  :lastModified := #fhir/instant #system/date-time "1970-01-01T00:00:00Z")))))

        (testing "with representation return preference"
          (with-handler [handler]
            (let [{:keys [status body]
                   {[{:keys [resource response]}] :entry} :body}
                  @(handler
                    {:headers {"prefer" "return=representation"}
                     :body
                     {:fhir/type :fhir/Bundle
                      :type (type/code type)
                      :entry entries}})]

              (testing "response status"
                (is (= 200 status)))

              (testing "bundle"
                (given body
                  :fhir/type := :fhir/Bundle
                  :id := "AAAAAAAAAAAAAAAA"
                  :type := (type/code (str type "-response"))))

              (testing "entry resource"
                (given resource
                  :fhir/type := :fhir/Patient
                  :id := "AAAAAAAAAAAAAAAA"
                  [:meta :versionId] := #fhir/id "1"
                  [:meta :lastUpdated] := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"))

              (testing "entry response"
                (given response
                  :status := #fhir/string "201"
                  :location := (type/uri (str base-url "/Patient/AAAAAAAAAAAAAAAA/_history/1"))
                  :etag := #fhir/string "W/\"1\""
                  :lastModified := #fhir/instant #system/date-time "1970-01-01T00:00:00Z")))))))))

(deftest handler-conditional-create-interaction-test
  (doseq [type ["transaction" "batch"]]
    (testing (format "On %s bundle" type)
      (testing "with empty property"
        (with-handler [handler]
          (let [{:keys [status]}
                @(handler
                  {:body
                   {:fhir/type :fhir/Bundle
                    :type (type/code type)
                    :entry
                    [{:fhir/type :fhir.Bundle/entry
                      :resource
                      {:fhir/type :fhir/Patient}
                      :request
                      {:fhir/type :fhir.Bundle.entry/request
                       :method #fhir/code "POST"
                       :url #fhir/uri "Patient"
                       :ifNoneExist #fhir/string ""}}]}})]

            (testing "a unconditional create is executed"
              (is (= 200 status))))))

      (testing "with ignorable _sort search parameter"
        (with-handler [handler]
          (let [{:keys [status]}
                @(handler
                  {:body
                   {:fhir/type :fhir/Bundle
                    :type (type/code type)
                    :entry
                    [{:fhir/type :fhir.Bundle/entry
                      :resource
                      {:fhir/type :fhir/Patient}
                      :request
                      {:fhir/type :fhir.Bundle.entry/request
                       :method #fhir/code "POST"
                       :url #fhir/uri "Patient"
                       :ifNoneExist #fhir/string "_sort=a"}}]}})]

            (testing "a unconditional create is executed"
              (is (= 200 status))))))

      (testing "with search parameter without value"
        (with-handler [handler]
          (let [{:keys [status]}
                @(handler
                  {:body
                   {:fhir/type :fhir/Bundle
                    :type (type/code type)
                    :entry
                    [{:fhir/type :fhir.Bundle/entry
                      :resource
                      {:fhir/type :fhir/Patient}
                      :request
                      {:fhir/type :fhir.Bundle.entry/request
                       :method #fhir/code "POST"
                       :url #fhir/uri "Patient"
                       :ifNoneExist #fhir/string "identifier"}}]}})]

            (testing "a unconditional create is executed"
              (is (= 200 status))))))

      (testing "with non-matching patient"
        (testing "without return preference"
          (with-handler [handler]
            [[[:put {:fhir/type :fhir/Patient :id "0"
                     :identifier
                     [#fhir/Identifier{:value #fhir/string "095156"}]}]]]

            (let [{:keys [status body]
                   {[{:keys [resource response]}] :entry} :body}
                  @(handler
                    {:body
                     {:fhir/type :fhir/Bundle
                      :type (type/code type)
                      :entry
                      [{:fhir/type :fhir.Bundle/entry
                        :resource
                        {:fhir/type :fhir/Patient}
                        :request
                        {:fhir/type :fhir.Bundle.entry/request
                         :method #fhir/code "POST"
                         :url #fhir/uri "Patient"
                         :ifNoneExist #fhir/string "identifier=150015"}}]}})]

              (testing "the new patient is returned"
                (testing "response status"
                  (is (= 200 status)))

                (testing "bundle"
                  (given body
                    :fhir/type := :fhir/Bundle
                    :id := "AAAAAAAAAAAAAAAA"
                    :type := (type/code (str type "-response"))))

                (testing "entry resource"
                  (is (nil? resource)))

                (testing "entry response"
                  (given response
                    :status := #fhir/string "201"
                    :location := (type/uri (str base-url "/Patient/AAAAAAAAAAAAAAAA/_history/2"))
                    :etag := #fhir/string "W/\"2\""
                    :lastModified := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"))))))

        (testing "with representation return preference"
          (with-handler [handler]
            [[[:put {:fhir/type :fhir/Patient :id "0"
                     :identifier
                     [#fhir/Identifier{:value #fhir/string "095156"}]}]]]

            (let [{:keys [status body]
                   {[{:keys [resource response]}] :entry} :body}
                  @(handler
                    {:headers {"prefer" "return=representation"}
                     :body
                     {:fhir/type :fhir/Bundle
                      :type (type/code type)
                      :entry
                      [{:fhir/type :fhir.Bundle/entry
                        :resource
                        {:fhir/type :fhir/Patient}
                        :request
                        {:fhir/type :fhir.Bundle.entry/request
                         :method #fhir/code "POST"
                         :url #fhir/uri "Patient"
                         :ifNoneExist #fhir/string "identifier=150015"}}]}})]

              (testing "the new patient is returned"
                (testing "response status"
                  (is (= 200 status)))

                (testing "bundle"
                  (given body
                    :fhir/type := :fhir/Bundle
                    :id := "AAAAAAAAAAAAAAAA"
                    :type := (type/code (str type "-response"))))

                (testing "entry resource"
                  (given resource
                    :fhir/type := :fhir/Patient
                    :id := "AAAAAAAAAAAAAAAA"
                    [:meta :versionId] := #fhir/id "2"
                    [:meta :lastUpdated] := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"))

                (testing "entry response"
                  (given response
                    :status := #fhir/string "201"
                    :location := (type/uri (str base-url "/Patient/AAAAAAAAAAAAAAAA/_history/2"))
                    :etag := #fhir/string "W/\"2\""
                    :lastModified := #fhir/instant #system/date-time "1970-01-01T00:00:00Z")))))))

      (testing "with matching patient"
        (testing "without return preference"
          (with-handler [handler]
            [[[:put {:fhir/type :fhir/Patient :id "0"
                     :identifier
                     [#fhir/Identifier{:value #fhir/string "095156"}]}]]]

            (let [{:keys [status body]
                   {[{:keys [resource response]}] :entry} :body}
                  @(handler
                    {:body
                     {:fhir/type :fhir/Bundle
                      :type (type/code type)
                      :entry
                      [{:fhir/type :fhir.Bundle/entry
                        :resource
                        {:fhir/type :fhir/Patient}
                        :request
                        {:fhir/type :fhir.Bundle.entry/request
                         :method #fhir/code "POST"
                         :url #fhir/uri "Patient"
                         :ifNoneExist #fhir/string "identifier=095156"}}]}})]

              (testing "the existing patient is returned"
                (testing "response status"
                  (is (= 200 status)))

                (testing "bundle"
                  (given body
                    :fhir/type := :fhir/Bundle
                    :id := "AAAAAAAAAAAAAAAA"
                    :type := (type/code (str type "-response"))))

                (testing "entry resource"
                  (is (nil? resource)))

                (testing "entry response"
                  (given response
                    :status := #fhir/string "200"
                    :location := nil
                    :etag := #fhir/string "W/\"1\""
                    :lastModified := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"))))))

        (testing "with representation return preference"
          (with-handler [handler]
            [[[:put {:fhir/type :fhir/Patient :id "0"
                     :identifier
                     [#fhir/Identifier{:value #fhir/string "095156"}]}]]]

            (let [{:keys [status body]
                   {[{:keys [resource response]}] :entry} :body}
                  @(handler
                    {:headers {"prefer" "return=representation"}
                     :body
                     {:fhir/type :fhir/Bundle
                      :type (type/code type)
                      :entry
                      [{:fhir/type :fhir.Bundle/entry
                        :resource
                        {:fhir/type :fhir/Patient}
                        :request
                        {:fhir/type :fhir.Bundle.entry/request
                         :method #fhir/code "POST"
                         :url #fhir/uri "Patient"
                         :ifNoneExist #fhir/string "identifier=095156"}}]}})]

              (testing "the existing patient is returned"
                (testing "response status"
                  (is (= 200 status)))

                (testing "bundle"
                  (given body
                    :fhir/type := :fhir/Bundle
                    :id := "AAAAAAAAAAAAAAAA"
                    :type := (type/code (str type "-response"))))

                (testing "entry resource"
                  (given resource
                    :fhir/type := :fhir/Patient
                    :id := "0"
                    [:meta :versionId] := #fhir/id "1"
                    [:meta :lastUpdated] := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"))

                (testing "entry response"
                  (given response
                    :status := #fhir/string "200"
                    :etag := #fhir/string "W/\"1\""
                    :lastModified := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"))))))))))

(deftest handler-failing-type-query-test
  (testing "conditional create with matching patient and failing query after the transaction"
    (let [type-query d/type-query]
      (with-handler [handler]
        [[[:put {:fhir/type :fhir/Patient :id "0"
                 :identifier
                 [#fhir/Identifier{:value #fhir/string "095156"}]}]]]

        (with-redefs [d/type-query (type-query-failing-at type-query 2 "msg-150415")]
          (let [{:keys [status body]}
                @(handler
                  {:body
                   {:fhir/type :fhir/Bundle
                    :type #fhir/code "transaction"
                    :entry
                    [{:fhir/type :fhir.Bundle/entry
                      :resource
                      {:fhir/type :fhir/Patient}
                      :request
                      {:fhir/type :fhir.Bundle.entry/request
                       :method #fhir/code "POST"
                       :url #fhir/uri "Patient"
                       :ifNoneExist #fhir/string "identifier=095156"}}]}})]

            (is (= 500 status))

            (given body
              :fhir/type := :fhir/OperationOutcome
              [:issue 0 :severity] := #fhir/code "error"
              [:issue 0 :code] := #fhir/code "exception"
              [:issue 0 :diagnostics] := #fhir/string "msg-150415")))))))

(deftest handler-value-set-test
  (doseq [type ["batch" "transaction"]]
    (testing (str "in " type)
      (testing "conditional create of an existing observation"
        (with-handler [handler]
          [[[:put icd-10-gm-code-system]
            [:put {:fhir/type :fhir/Observation :id "0" :code (icd-10-gm-concept "C71")}]]]

          (let [{:keys [status] {[{:keys [response]}] :entry} :body}
                @(handler
                  {:body
                   {:fhir/type :fhir/Bundle
                    :type (type/code type)
                    :entry
                    [{:fhir/type :fhir.Bundle/entry
                      :resource {:fhir/type :fhir/Observation}
                      :request
                      {:fhir/type :fhir.Bundle.entry/request
                       :method #fhir/code "POST"
                       :url #fhir/uri "Observation"
                       :ifNoneExist (type/string (str "code:in=" icd-10-gm-c69-c72-vcl))}}]}})]

            (is (= 200 status))

            (testing "the existing observation is kept"
              (given response
                :status := #fhir/string "200"
                :etag := #fhir/string "W/\"1\"")))))

      (testing "conditional create with an empty value set"
        (with-handler [handler node]
          [[[:put icd-10-gm-code-system]
            [:put {:fhir/type :fhir/Observation :id "0" :code (icd-10-gm-concept "C73")}]]]

          (let [{:keys [status body]}
                @(handler
                  {:body
                   {:fhir/type :fhir/Bundle
                    :type (type/code type)
                    :entry
                    [{:fhir/type :fhir.Bundle/entry
                      :resource {:fhir/type :fhir/Observation}
                      :request
                      {:fhir/type :fhir.Bundle.entry/request
                       :method #fhir/code "POST"
                       :url #fhir/uri "Observation"
                       :ifNoneExist (type/string (str "code:in=" icd-10-gm-empty-vcl))}}]}})]

            (if (= "transaction" type)
              (testing "the transaction fails"
                (is (= 422 status))

                (given body
                  :fhir/type := :fhir/OperationOutcome
                  [:issue 0 :severity] := #fhir/code "error"
                  [:issue 0 :code] := #fhir/code "invalid"
                  [:issue 0 :diagnostics] := (type/string icd-10-gm-empty-vcl-msg)))
              (testing "the entry fails"
                (is (= 200 status))

                (given body
                  [:entry 0 :response :status] := #fhir/string "422"
                  [:entry 0 :response :outcome :issue 0 :diagnostics] := (type/string icd-10-gm-empty-vcl-msg))))

            (testing "no observation is created"
              (with-db [db node]
                (is (= ["0"] (mapv :id (d/type-list db "Observation")))))))))

      ;; the batch handler of this test doesn't parse query strings
      (when (= "transaction" type)
        (testing "conditional delete with an empty value set"
          (with-handler [handler node]
            [[[:put icd-10-gm-code-system]
              [:put {:fhir/type :fhir/Observation :id "0" :code (icd-10-gm-concept "C73")}]]]

            (let [{:keys [status body]}
                  @(handler
                    {:body
                     {:fhir/type :fhir/Bundle
                      :type (type/code type)
                      :entry
                      [{:fhir/type :fhir.Bundle/entry
                        :request
                        {:fhir/type :fhir.Bundle.entry/request
                         :method #fhir/code "DELETE"
                         :url (type/uri (str "Observation?code:in=" (codec/url-encode icd-10-gm-empty-vcl)))}}]}})]

              (testing "the transaction fails"
                (is (= 422 status))

                (given body
                  :fhir/type := :fhir/OperationOutcome
                  [:issue 0 :severity] := #fhir/code "error"
                  [:issue 0 :code] := #fhir/code "invalid"
                  [:issue 0 :diagnostics] := (type/string icd-10-gm-empty-vcl-msg)))

              (testing "the observation still exists"
                (with-db [db node]
                  (is (= ["0"] (mapv :id (d/type-list db "Observation")))))))))))))

(deftest handler-delete-interaction-test
  (doseq [type ["transaction" "batch"]]
    (testing (format "On %s bundle" type)
      (let [entries
            [{:fhir/type :fhir.Bundle/entry
              :request
              {:fhir/type :fhir.Bundle.entry/request
               :method #fhir/code "DELETE"
               :url #fhir/uri "Patient/0"}}]]

        (testing "without return preference"
          (with-handler [handler]
            [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

            (let [{:keys [status body]
                   {[{:keys [resource response]}] :entry} :body}
                  @(handler
                    {:body
                     {:fhir/type :fhir/Bundle
                      :type (type/code type)
                      :entry entries}})]

              (testing "response status"
                (is (= 200 status)))

              (testing "bundle"
                (given body
                  :fhir/type := :fhir/Bundle
                  :id := "AAAAAAAAAAAAAAAA"
                  :type := (type/code (str type "-response"))))

              (testing "entry resource"
                (is (nil? resource)))

              (testing "entry response"
                (given response
                  :status := #fhir/string "204"
                  :etag := #fhir/string "W/\"2\""
                  :lastModified := #fhir/instant #system/date-time "1970-01-01T00:00:00Z")))))))))

(deftest handler-read-interaction-test
  (doseq [type ["transaction" "batch"]]
    (testing (format "On %s bundle" type)
      (testing "returns Not-Found on non-existing resource"
        (with-handler [handler]
          (let [{:keys [status]
                 {[{:keys [response]}] :entry :as body} :body}
                @(handler
                  {:body
                   {:fhir/type :fhir/Bundle
                    :type (type/code type)
                    :entry
                    [{:fhir/type :fhir.Bundle/entry
                      :request
                      {:fhir/type :fhir.Bundle.entry/request
                       :method #fhir/code "GET"
                       :url #fhir/uri "Patient/0"}}]}})]

            (testing "response status"
              (is (= 200 status)))

            (testing "bundle"
              (given body
                :fhir/type := :fhir/Bundle
                :id := "AAAAAAAAAAAAAAAA"
                :type := (type/code (str type "-response"))))

            (testing "returns error"
              (testing "with status"
                (is (= #fhir/string "404" (:status response))))

              (testing "with outcome"
                (given (:outcome response)
                  :fhir/type := :fhir/OperationOutcome
                  [:issue 0 :severity] := #fhir/code "error"
                  [:issue 0 :code] := #fhir/code "not-found"
                  [:issue 0 :diagnostics] := #fhir/string "Resource `Patient/0` was not found."
                  [:issue 0 :expression 0] := #fhir/string "Bundle.entry[0]"))))))

      (testing "returns existing resource"
        (with-handler [handler]
          [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

          (let [{:keys [status]
                 {[{:keys [resource response]}] :entry :as body} :body}
                @(handler
                  {:body
                   {:fhir/type :fhir/Bundle
                    :type (type/code type)
                    :entry
                    [{:fhir/type :fhir.Bundle/entry
                      :request
                      {:fhir/type :fhir.Bundle.entry/request
                       :method #fhir/code "GET"
                       :url #fhir/uri "Patient/0"}}]}})]

            (testing "response status"
              (is (= 200 status)))

            (testing "bundle"
              (given body
                :fhir/type := :fhir/Bundle
                :id := "AAAAAAAAAAAAAAAA"
                :type := (type/code (str type "-response"))))

            (testing "entry resource"
              (given resource
                :fhir/type := :fhir/Patient
                :id := "0"
                [:meta :versionId] := #fhir/id "1"
                [:meta :lastUpdated] := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"))

            (testing "entry response"
              (given response
                :status := #fhir/string "200"
                :etag := #fhir/string "W/\"1\""
                :lastModified := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"))))))))

(deftest handler-vread-interaction-test
  (doseq [type ["transaction" "batch"]]
    (testing (format "On %s bundle" type)
      (testing "returns the requested version of the resource"
        (with-handler [handler]
          [[[:put {:fhir/type :fhir/Patient :id "0"}]]
           [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

          (let [{:keys [status]
                 {[{:keys [resource response]}] :entry :as body} :body}
                @(handler
                  {:body
                   {:fhir/type :fhir/Bundle
                    :type (type/code type)
                    :entry
                    [{:fhir/type :fhir.Bundle/entry
                      :request
                      {:fhir/type :fhir.Bundle.entry/request
                       :method #fhir/code "GET"
                       :url #fhir/uri "Patient/0/_history/1"}}]}})]

            (testing "response status"
              (is (= 200 status)))

            (testing "bundle"
              (given body
                :fhir/type := :fhir/Bundle
                :type := (type/code (str type "-response"))))

            (testing "entry resource"
              (given resource
                :fhir/type := :fhir/Patient
                :id := "0"
                :active := nil
                [:meta :versionId] := #fhir/id "1"))

            (testing "entry response"
              (given response
                :status := #fhir/string "200"
                :etag := #fhir/string "W/\"1\""))))))))

(deftest handler-create-on-instance-url-test
  (testing "On transaction bundle"
    (testing "returns error"
      (with-handler [handler]
        (let [{:keys [status body]}
              @(handler
                {:body
                 {:fhir/type :fhir/Bundle
                  :type #fhir/code "transaction"
                  :entry
                  [{:fhir/type :fhir.Bundle/entry
                    :resource {:fhir/type :fhir/Patient}
                    :request
                    {:fhir/type :fhir.Bundle.entry/request
                     :method #fhir/code "POST"
                     :url #fhir/uri "Patient/0"}}]}})]

          (is (= 405 status))

          (given body
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :code] := #fhir/code "processing"
            [:issue 0 :diagnostics] := #fhir/string "Method POST not allowed on `Patient/0` endpoint."
            [:issue 0 :expression first] := #fhir/string "Bundle.entry[0].request.method"))))))

(deftest handler-update-on-non-instance-url-test
  (testing "On transaction bundle"
    (doseq [url ["Patient/0/_history/1" "Patient/0/_history"]]
      (testing (format "with URL `%s`" url)
        (testing "returns error"
          (with-handler [handler]
            [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

            (let [{:keys [status body]}
                  @(handler
                    {:body
                     {:fhir/type :fhir/Bundle
                      :type #fhir/code "transaction"
                      :entry
                      [{:fhir/type :fhir.Bundle/entry
                        :resource {:fhir/type :fhir/Patient :id "0"
                                   :active #fhir/boolean true}
                        :request
                        {:fhir/type :fhir.Bundle.entry/request
                         :method #fhir/code "PUT"
                         :url (type/uri url)}}]}})]

              (is (= 405 status))

              (given body
                :fhir/type := :fhir/OperationOutcome
                [:issue 0 :severity] := #fhir/code "error"
                [:issue 0 :code] := #fhir/code "processing"
                [:issue 0 :diagnostics] := (type/string (format "Method PUT not allowed on `%s` endpoint." url))
                [:issue 0 :expression first] := #fhir/string "Bundle.entry[0].request.method"))))))))

(deftest handler-delete-with-leading-slash-test
  (testing "On transaction bundle"
    (testing "deletes the resource"
      (with-handler [handler node]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

        (let [{:keys [status]
               {[{:keys [response]}] :entry} :body}
              @(handler
                {:body
                 {:fhir/type :fhir/Bundle
                  :type #fhir/code "transaction"
                  :entry
                  [{:fhir/type :fhir.Bundle/entry
                    :request
                    {:fhir/type :fhir.Bundle.entry/request
                     :method #fhir/code "DELETE"
                     :url #fhir/uri "/Patient/0"}}]}})]

          (testing "response status"
            (is (= 200 status)))

          (testing "entry response"
            (given response
              :status := #fhir/string "204"))

          (testing "the resource is deleted"
            (is (= :delete @(d/with-sync-db node #(ac/completed-future (:op (d/resource-handle % "Patient" "0"))))))))))))

(deftest handler-delete-with-query-test
  (testing "On transaction bundle"
    (testing "deletes the resource"
      (with-handler [handler node]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

        (let [{:keys [status]
               {[{:keys [response]}] :entry} :body}
              @(handler
                {:body
                 {:fhir/type :fhir/Bundle
                  :type #fhir/code "transaction"
                  :entry
                  [{:fhir/type :fhir.Bundle/entry
                    :request
                    {:fhir/type :fhir.Bundle.entry/request
                     :method #fhir/code "DELETE"
                     :url #fhir/uri "Patient/0?foo=bar"}}]}})]

          (testing "response status"
            (is (= 200 status)))

          (testing "entry response"
            (given response
              :status := #fhir/string "204"))

          (testing "the resource is deleted"
            (is (= :delete @(d/with-sync-db node #(ac/completed-future (:op (d/resource-handle % "Patient" "0"))))))))))))

(defn- delete-bundle [type url]
  {:fhir/type :fhir/Bundle
   :type (type/code type)
   :entry
   [{:fhir/type :fhir.Bundle/entry
     :request
     {:fhir/type :fhir.Bundle.entry/request
      :method #fhir/code "DELETE"
      :url (type/uri url)}}]})

(deftest handler-unknown-url-test
  (testing "On transaction bundle"
    (testing "returns error"
      (with-handler [handler]
        (let [{:keys [status body]}
              @(handler {:body (delete-bundle "transaction" "Patient/0/foo/bar")})]

          (is (= 404 status))

          (given body
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :code] := #fhir/code "not-found"
            [:issue 0 :diagnostics] := #fhir/string "Unknown request URL `Patient/0/foo/bar`."
            [:issue 0 :expression first] := #fhir/string "Bundle.entry[0].request.url"))))))

(deftest handler-delete-on-url-without-delete-test
  (testing "On transaction bundle"
    (testing "returns error"
      (with-handler [handler]
        (let [{:keys [status body]}
              @(handler {:body (delete-bundle "transaction" "Patient/__page")})]

          (is (= 405 status))

          (given body
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :code] := #fhir/code "processing"
            [:issue 0 :diagnostics] := #fhir/string "Method DELETE not allowed on `Patient/__page` endpoint."
            [:issue 0 :expression first] := #fhir/string "Bundle.entry[0].request.method"))))))

(deftest handler-delete-history-test
  (testing "On transaction bundle"
    (testing "returns error"
      (with-handler [handler]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]]
         [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

        (let [{:keys [status body]}
              @(handler {:body (delete-bundle "transaction" "Patient/0/_history")})]

          (is (= 422 status))

          (given body
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :code] := #fhir/code "not-supported"
            [:issue 0 :diagnostics] := #fhir/string "Unsupported DELETE request URL `Patient/0/_history` in transactions."
            [:issue 0 :expression first] := #fhir/string "Bundle.entry[0].request.url")))))

  (testing "On batch bundle"
    (testing "deletes the history"
      (with-handler [handler node]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]]
         [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

        (let [{:keys [status] {[{:keys [response]}] :entry} :body}
              @(handler {:body (delete-bundle "batch" "Patient/0/_history")})]

          (testing "response status"
            (is (= 200 status)))

          (testing "entry response"
            (given response
              :status := #fhir/string "204"))

          (testing "only the current version remains"
            (is (= 1 @(d/with-sync-db node #(ac/completed-future (:num-changes (d/instance-history-stats % "Patient" "0"))))))))))))

(defn- instance-versions
  "Returns the version ids of the resource with `type` and `id` in the current
  database of `node`, newest first."
  [node type id]
  @(d/with-sync-db node #(ac/completed-future (mapv :t (d/instance-history % type id)))))

(deftest handler-delete-history-version-test
  (testing "On transaction bundle"
    (testing "deletes the version"
      (with-handler [handler node]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]]
         [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

        (let [{:keys [status] {[{:keys [response] :as entry}] :entry} :body}
              @(handler {:body (delete-bundle "transaction" "Patient/0/_history/1")})]

          (testing "response status"
            (is (= 200 status)))

          (testing "entry response"
            (given response
              :status := #fhir/string "204"
              :etag := nil))

          (testing "entry has no resource"
            (is (nil? (:resource entry))))

          (testing "only the current version remains"
            (is (= [2] (instance-versions node "Patient" "0")))))))

    (testing "deletes the version together with other writes"
      (with-handler [handler node]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]]
         [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

        (let [{:keys [status] {[{response-0 :response} {response-1 :response}] :entry} :body}
              @(handler
                {:body
                 {:fhir/type :fhir/Bundle
                  :type #fhir/code "transaction"
                  :entry
                  [{:fhir/type :fhir.Bundle/entry
                    :request
                    {:fhir/type :fhir.Bundle.entry/request
                     :method #fhir/code "DELETE"
                     :url #fhir/uri "Patient/0/_history/1"}}
                   {:fhir/type :fhir.Bundle/entry
                    :resource {:fhir/type :fhir/Patient :id "1"}
                    :request
                    {:fhir/type :fhir.Bundle.entry/request
                     :method #fhir/code "PUT"
                     :url #fhir/uri "Patient/1"}}]}})]

          (testing "response status"
            (is (= 200 status)))

          (testing "entry responses"
            (given response-0
              :status := #fhir/string "204")
            (given response-1
              :status := #fhir/string "201"))

          (testing "the version is deleted and the other patient created"
            (is (= [2] (instance-versions node "Patient" "0")))
            (is (= [3] (instance-versions node "Patient" "1")))))))

    (testing "deletes several versions of the same resource"
      (with-handler [handler node]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]]
         [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]
         [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean false}]]]

        (let [{:keys [status] {[{response-0 :response} {response-1 :response}] :entry} :body}
              @(handler
                {:body
                 {:fhir/type :fhir/Bundle
                  :type #fhir/code "transaction"
                  :entry
                  [{:fhir/type :fhir.Bundle/entry
                    :request
                    {:fhir/type :fhir.Bundle.entry/request
                     :method #fhir/code "DELETE"
                     :url #fhir/uri "Patient/0/_history/1"}}
                   {:fhir/type :fhir.Bundle/entry
                    :request
                    {:fhir/type :fhir.Bundle.entry/request
                     :method #fhir/code "DELETE"
                     :url #fhir/uri "Patient/0/_history/2"}}]}})]

          (testing "response status"
            (is (= 200 status)))

          (testing "entry responses"
            (given response-0
              :status := #fhir/string "204")
            (given response-1
              :status := #fhir/string "204"))

          (testing "only the current version remains"
            (is (= [3] (instance-versions node "Patient" "0")))))))

    (testing "fails on deleting the same version twice"
      (with-handler [handler node]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]]
         [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

        (let [{:keys [status body]}
              @(handler
                {:body
                 {:fhir/type :fhir/Bundle
                  :type #fhir/code "transaction"
                  :entry
                  (vec
                   (repeat 2 {:fhir/type :fhir.Bundle/entry
                              :request
                              {:fhir/type :fhir.Bundle.entry/request
                               :method #fhir/code "DELETE"
                               :url #fhir/uri "Patient/0/_history/1"}}))}})]

          (is (= 400 status))

          (given body
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :code] := #fhir/code "invariant"
            [:issue 0 :diagnostics] := #fhir/string "Duplicate transaction commands `delete-history-version Patient/0/_history/1` and `delete-history-version Patient/0/_history/1`."
            [:issue 0 :expression] := [#fhir/string "Bundle.entry[0]" #fhir/string "Bundle.entry[1]"])

          (testing "both versions remain"
            (is (= [2 1] (instance-versions node "Patient" "0")))))))

    (testing "has no effect on a version that doesn't exist"
      (doseq [vid ["3" "a"]]
        (with-handler [handler node]
          [[[:put {:fhir/type :fhir/Patient :id "0"}]]
           [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

          (let [{:keys [status] {[{:keys [response]}] :entry} :body}
                @(handler {:body (delete-bundle "transaction" (str "Patient/0/_history/" vid))})]

            (testing "response status"
              (is (= 200 status)))

            (testing "entry response"
              (given response
                :status := #fhir/string "204"))

            (testing "both versions remain"
              (is (= [2 1] (instance-versions node "Patient" "0"))))))))

    (testing "fails on deleting the current version"
      (with-handler [handler node]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]]
         [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

        (let [{:keys [status body]}
              @(handler {:body (delete-bundle "transaction" "Patient/0/_history/2")})]

          (is (= 409 status))

          (given body
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :code] := #fhir/code "conflict"
            [:issue 0 :diagnostics] := #fhir/string "Can't delete the current version `2` of the resource `Patient/0`.")

          (testing "both versions remain"
            (is (= [2 1] (instance-versions node "Patient" "0")))))))

    (testing "fails together with an update of the same resource"
      (with-handler [handler node]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]]
         [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

        (let [{:keys [status body]}
              @(handler
                {:body
                 {:fhir/type :fhir/Bundle
                  :type #fhir/code "transaction"
                  :entry
                  [{:fhir/type :fhir.Bundle/entry
                    :request
                    {:fhir/type :fhir.Bundle.entry/request
                     :method #fhir/code "DELETE"
                     :url #fhir/uri "Patient/0/_history/1"}}
                   {:fhir/type :fhir.Bundle/entry
                    :resource {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean false}
                    :request
                    {:fhir/type :fhir.Bundle.entry/request
                     :method #fhir/code "PUT"
                     :url #fhir/uri "Patient/0"}}]}})]

          (is (= 400 status))

          (given body
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :code] := #fhir/code "invariant"
            [:issue 0 :diagnostics] := #fhir/string "Duplicate transaction commands `delete-history-version Patient/0/_history/1` and `put Patient/0`."
            [:issue 0 :expression] := [#fhir/string "Bundle.entry[0]" #fhir/string "Bundle.entry[1]"])

          (testing "both versions remain"
            (is (= [2 1] (instance-versions node "Patient" "0"))))))))

  (testing "On batch bundle"
    (testing "deletes the version"
      (with-handler [handler node]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]]
         [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

        (let [{:keys [status] {[{:keys [response]}] :entry} :body}
              @(handler {:body (delete-bundle "batch" "Patient/0/_history/1")})]

          (testing "response status"
            (is (= 200 status)))

          (testing "entry response"
            (given response
              :status := #fhir/string "204"))

          (testing "only the current version remains"
            (is (= 1 @(d/with-sync-db node #(ac/completed-future (:num-changes (d/instance-history-stats % "Patient" "0"))))))))))

    (testing "returns an error entry on deleting the current version"
      (with-handler [handler]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]]
         [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

        (let [{:keys [status] {[{:keys [response]}] :entry} :body}
              @(handler {:body (delete-bundle "batch" "Patient/0/_history/2")})]

          (testing "response status"
            (is (= 200 status)))

          (testing "entry response"
            (given response
              :status := #fhir/string "409"
              [:outcome :fhir/type] := :fhir/OperationOutcome
              [:outcome :issue 0 :code] := #fhir/code "conflict"
              [:outcome :issue 0 :diagnostics] := #fhir/string "Can't delete the current version `2` of the resource `Patient/0`.")))))))

(deftest handler-history-since-test
  (doseq [type ["transaction" "batch"]]
    (testing (format "On %s bundle" type)
      ;; GET entries of transactions used to be processed on a batch
      ;; database that didn't support since
      (testing "returns the history of a resource since an instant"
        (with-handler [handler]
          [[[:put {:fhir/type :fhir/Patient :id "0"}]]
           [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

          (let [{:keys [status]
                 {[{:keys [resource response]}] :entry} :body}
                @(handler
                  {:body
                   {:fhir/type :fhir/Bundle
                    :type (type/code type)
                    :entry
                    [{:fhir/type :fhir.Bundle/entry
                      :request
                      {:fhir/type :fhir.Bundle.entry/request
                       :method #fhir/code "GET"
                       :url #fhir/uri "Patient/0/_history?_since=1970-01-01T00:00:00Z"}}]}})]

            (testing "response status"
              (is (= 200 status)))

            (testing "entry response"
              (given response
                :status := #fhir/string "200"))

            ;; both transactions happened at the instant of the fixed clock,
            ;; so there are no changes after it
            (testing "entry resource"
              (given resource
                :fhir/type := :fhir/Bundle
                :type := #fhir/code "history"
                :total := #fhir/unsignedInt 0
                :entry :? empty?))))))))

(deftest handler-conditional-history-test
  (doseq [type ["transaction" "batch"]]
    (testing (format "On %s bundle" type)
      (testing "returns not modified on a matching ETag"
        (with-handler [handler]
          [[[:put {:fhir/type :fhir/Patient :id "0"}]]
           [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

          (let [{:keys [status]
                 {[{:keys [resource response]}] :entry} :body}
                @(handler
                  {:body
                   {:fhir/type :fhir/Bundle
                    :type (type/code type)
                    :entry
                    [{:fhir/type :fhir.Bundle/entry
                      :request
                      {:fhir/type :fhir.Bundle.entry/request
                       :method #fhir/code "GET"
                       :url #fhir/uri "Patient/0/_history"
                       :ifNoneMatch #fhir/string "W/\"2-0\""}}]}})]

            (testing "response status"
              (is (= 200 status)))

            (testing "entry response"
              (given response
                :status := #fhir/string "304"
                :etag := #fhir/string "W/\"2-0\""
                :lastModified := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"))

            (testing "there is no entry resource"
              (is (nil? resource)))))))))

(deftest handler-transaction-missing-request-test
  (with-handler [handler]
    (let [{:keys [status body]}
          @(handler
            {:body
             {:fhir/type :fhir/Bundle
              :type #fhir/code "transaction"
              :entry
              [{:fhir/type :fhir.Bundle/entry}]}})]

      (testing "returns error"
        (is (= 400 status))

        (given body
          :fhir/type := :fhir/OperationOutcome
          [:issue 0 :severity] := #fhir/code "error"
          [:issue 0 :code] := #fhir/code "value"
          [:issue 0 :diagnostics] := #fhir/string "Missing request."
          [:issue 0 :expression 0] := #fhir/string "Bundle.entry[0]")))))

(deftest handler-transaction-missing-request-url-test
  (with-handler [handler]
    (let [{:keys [status body]}
          @(handler
            {:body
             {:fhir/type :fhir/Bundle
              :type #fhir/code "transaction"
              :entry
              [{:fhir/type :fhir.Bundle/entry
                :request
                {:fhir/type :fhir.Bundle.entry/request}}]}})]

      (testing "returns error"
        (is (= 400 status))

        (given body
          :fhir/type := :fhir/OperationOutcome
          [:issue 0 :severity] := #fhir/code "error"
          [:issue 0 :code] := #fhir/code "value"
          [:issue 0 :diagnostics] := #fhir/string "Missing request URL."
          [:issue 0 :expression 0] := #fhir/string "Bundle.entry[0].request")))))

(deftest handler-transaction-missing-request-method-test
  (with-handler [handler]
    (let [{:keys [status body]}
          @(handler
            {:body
             {:fhir/type :fhir/Bundle
              :type #fhir/code "transaction"
              :entry
              [{:fhir/type :fhir.Bundle/entry
                :request
                {:fhir/type :fhir.Bundle.entry/request
                 :url #fhir/uri "Patient/0"}}]}})]

      (testing "returns error"
        (is (= 400 status))

        (given body
          :fhir/type := :fhir/OperationOutcome
          [:issue 0 :severity] := #fhir/code "error"
          [:issue 0 :code] := #fhir/code "value"
          [:issue 0 :diagnostics] := #fhir/string "Missing request method."
          [:issue 0 :expression 0] := #fhir/string "Bundle.entry[0].request")))))

(deftest handler-transaction-unknown-method-test
  (with-handler [handler]
    (let [{:keys [status body]}
          @(handler
            {:body
             {:fhir/type :fhir/Bundle
              :type #fhir/code "transaction"
              :entry
              [{:fhir/type :fhir.Bundle/entry
                :request
                {:fhir/type :fhir.Bundle.entry/request
                 :method #fhir/code "FOO"
                 :url #fhir/uri "Patient/0"}}]}})]

      (testing "returns error"
        (is (= 400 status))

        (given body
          :fhir/type := :fhir/OperationOutcome
          [:issue 0 :severity] := #fhir/code "error"
          [:issue 0 :code] := #fhir/code "value"
          [:issue 0 :diagnostics] := #fhir/string "Unknown request method `FOO`."
          [:issue 0 :expression 0] := #fhir/string "Bundle.entry[0].request.method")))))

(deftest handler-transaction-unsupported-method-test
  (with-handler [handler]
    (let [{:keys [status body]}
          @(handler
            {:body
             {:fhir/type :fhir/Bundle
              :type #fhir/code "transaction"
              :entry
              [{:fhir/type :fhir.Bundle/entry
                :request
                {:fhir/type :fhir.Bundle.entry/request
                 :method #fhir/code "PATCH"
                 :url #fhir/uri "Patient/0"}}]}})]

      (testing "returns error"
        (is (= 422 status))

        (given body
          :fhir/type := :fhir/OperationOutcome
          [:issue 0 :severity] := #fhir/code "error"
          [:issue 0 :code] := #fhir/code "not-supported"
          [:issue 0 :diagnostics] := #fhir/string "Unsupported request method `PATCH`."
          [:issue 0 :expression 0] := #fhir/string "Bundle.entry[0].request.method")))))

(deftest handler-transaction-update-interaction-test
  (testing "on missing type in URL"
    (with-handler [handler]
      (let [{:keys [status body]}
            @(handler
              {:body
               {:fhir/type :fhir/Bundle
                :type #fhir/code "transaction"
                :entry
                [{:fhir/type :fhir.Bundle/entry
                  :request
                  {:fhir/type :fhir.Bundle.entry/request
                   :method #fhir/code "PUT"
                   :url #fhir/uri ""}}]}})]

        (testing "returns error"
          (is (= 400 status))

          (given body
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :code] := #fhir/code "value"
            [:issue 0 :diagnostics] := #fhir/string "Can't parse type from request URL ``."
            [:issue 0 :expression 0] := #fhir/string "Bundle.entry[0].request.url")))))

  (testing "on unknown type"
    (with-handler [handler]
      (let [{:keys [status body]}
            @(handler
              {:body
               {:fhir/type :fhir/Bundle
                :type #fhir/code "transaction"
                :entry
                [{:fhir/type :fhir.Bundle/entry
                  :request
                  {:fhir/type :fhir.Bundle.entry/request
                   :method #fhir/code "PUT"
                   :url #fhir/uri "Foo/0"}}]}})]

        (testing "returns error"
          (is (= 400 status))

          (given body
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :code] := #fhir/code "value"
            [:issue 0 :diagnostics] := #fhir/string "Unknown type `Foo` in bundle entry request URL `Foo/0`."
            [:issue 0 :expression 0] := #fhir/string "Bundle.entry[0].request.url")))))

  (testing "on missing resource type"
    (with-handler [handler]
      (let [{:keys [status body]}
            @(handler
              {:body
               {:fhir/type :fhir/Bundle
                :type #fhir/code "transaction"
                :entry
                [{:fhir/type :fhir.Bundle/entry
                  :request
                  {:fhir/type :fhir.Bundle.entry/request
                   :method #fhir/code "PUT"
                   :url #fhir/uri "Patient/0"}}]}})]

        (testing "returns error "
          (is (= 400 status))

          (given body
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :code] := #fhir/code "required"
            [:issue 0 :diagnostics] := #fhir/string "Missing resource type."
            [:issue 0 :expression 0] := #fhir/string "Bundle.entry[0].resource")))))

  (testing "on type mismatch"
    (with-handler [handler]
      (let [{:keys [status body]}
            @(handler
              {:body
               {:fhir/type :fhir/Bundle
                :type #fhir/code "transaction"
                :entry
                [{:fhir/type :fhir.Bundle/entry
                  :resource
                  {:fhir/type :fhir/Observation}
                  :request
                  {:fhir/type :fhir.Bundle.entry/request
                   :method #fhir/code "PUT"
                   :url #fhir/uri "Patient/0"}}]}})]

        (testing "returns error "
          (is (= 400 status))

          (given body
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :code] := #fhir/code "invariant"
            [:issue 0 :details :coding 0 :system] := operation-outcome
            [:issue 0 :details :coding 0 :code] := #fhir/code "MSG_RESOURCE_TYPE_MISMATCH"
            [:issue 0 :diagnostics] := #fhir/string "Type mismatch between resource type `Observation` and URL `Patient/0`."
            [:issue 0 :expression 0] := #fhir/string "Bundle.entry[0].request.url"
            [:issue 0 :expression 1] := #fhir/string "Bundle.entry[0].resource.resourceType")))))

  (testing "on missing ID"
    (with-handler [handler]
      (let [{:keys [status body]}
            @(handler
              {:body
               {:fhir/type :fhir/Bundle
                :type #fhir/code "transaction"
                :entry
                [{:fhir/type :fhir.Bundle/entry
                  :resource
                  {:fhir/type :fhir/Patient}
                  :request
                  {:fhir/type :fhir.Bundle.entry/request
                   :method #fhir/code "PUT"
                   :url #fhir/uri "Patient/0"}}]}})]

        (testing "returns error "
          (is (= 400 status))

          (given body
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :code] := #fhir/code "required"
            [:issue 0 :details :coding 0 :system] := operation-outcome
            [:issue 0 :details :coding 0 :code] := #fhir/code "MSG_RESOURCE_ID_MISSING"
            [:issue 0 :diagnostics] := #fhir/string "Resource id is missing."
            [:issue 0 :expression 0] := #fhir/string "Bundle.entry[0].resource.id")))))

  (testing "on subsetted"
    (with-handler [handler]
      (let [{:keys [status body]}
            @(handler
              {:body
               {:fhir/type :fhir/Bundle
                :type #fhir/code "transaction"
                :entry
                [{:fhir/type :fhir.Bundle/entry
                  :resource
                  {:fhir/type :fhir/Patient :id "0"
                   :meta (type/meta {:tag [fu/subsetted]})}
                  :request
                  {:fhir/type :fhir.Bundle.entry/request
                   :method #fhir/code "PUT"
                   :url #fhir/uri "Patient/0"}}]}})]

        (testing "returns error "
          (is (= 400 status))

          (given body
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :code] := #fhir/code "processing"
            [:issue 0 :diagnostics] := #fhir/string "Resources with tag SUBSETTED may be incomplete and so can't be used in updates."
            [:issue 0 :expression 0] := #fhir/string "Bundle.entry[0].resource")))))

  (testing "on missing ID in URL"
    (with-handler [handler]
      (let [{:keys [status body]}
            @(handler
              {:body
               {:fhir/type :fhir/Bundle
                :type #fhir/code "transaction"
                :entry
                [{:fhir/type :fhir.Bundle/entry
                  :resource
                  {:fhir/type :fhir/Patient :id "0"}
                  :request
                  {:fhir/type :fhir.Bundle.entry/request
                   :method #fhir/code "PUT"
                   :url #fhir/uri "Patient"}}]}})]

        (testing "returns error"
          (is (= 405 status))

          (given body
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :code] := #fhir/code "processing"
            [:issue 0 :diagnostics] := #fhir/string "Method PUT not allowed on `Patient` endpoint."
            [:issue 0 :expression 0] := #fhir/string "Bundle.entry[0].request.method")))))

  (testing "on ID mismatch"
    (with-handler [handler]
      (let [{:keys [status body]}
            @(handler
              {:body
               {:fhir/type :fhir/Bundle
                :type #fhir/code "transaction"
                :entry
                [{:fhir/type :fhir.Bundle/entry
                  :resource
                  {:fhir/type :fhir/Patient :id "1"}
                  :request
                  {:fhir/type :fhir.Bundle.entry/request
                   :method #fhir/code "PUT"
                   :url #fhir/uri "Patient/0"}}]}})]

        (testing "returns error"
          (is (= 400 status))

          (given body
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :code] := #fhir/code "invariant"
            [:issue 0 :details :coding 0 :system] := operation-outcome
            [:issue 0 :details :coding 0 :code] := #fhir/code "MSG_RESOURCE_ID_MISMATCH"
            [:issue 0 :diagnostics] := #fhir/string "Id mismatch between resource id `1` and URL `Patient/0`."
            [:issue 0 :expression 0] := #fhir/string "Bundle.entry[0].request.url"
            [:issue 0 :expression 1] := #fhir/string "Bundle.entry[0].resource.id")))))

  (testing "on optimistic locking failure"
    (testing "with different content"
      (with-handler [handler]
        [[[:create {:fhir/type :fhir/Patient :id "0"
                    :gender #fhir/code "female"}]]
         [[:put {:fhir/type :fhir/Patient :id "0"
                 :gender #fhir/code "male"}]]]

        (let [{:keys [status body]}
              @(handler
                {:body
                 {:fhir/type :fhir/Bundle
                  :type #fhir/code "transaction"
                  :entry
                  [{:fhir/type :fhir.Bundle/entry
                    :resource
                    {:fhir/type :fhir/Patient :id "0"
                     :gender #fhir/code "female"}
                    :request
                    {:fhir/type :fhir.Bundle.entry/request
                     :method #fhir/code "PUT"
                     :url #fhir/uri "Patient/0"
                     :ifMatch #fhir/string "W/\"1\""}}]}})]

          (testing "returns error"
            (is (= 412 status))

            (given body
              :fhir/type := :fhir/OperationOutcome
              [:issue 0 :severity] := #fhir/code "error"
              [:issue 0 :code] := #fhir/code "conflict"
              [:issue 0 :diagnostics] := #fhir/string "Precondition `W/\"1\"` failed on `Patient/0`.")))))

    (testing "with identical content"
      (with-handler [handler]
        [[[:create {:fhir/type :fhir/Patient :id "0"
                    :gender #fhir/code "male"}]]
         [[:put {:fhir/type :fhir/Patient :id "0"
                 :gender #fhir/code "female"}]]]

        (let [{:keys [status body]}
              @(handler
                {:body
                 {:fhir/type :fhir/Bundle
                  :type #fhir/code "transaction"
                  :entry
                  [{:fhir/type :fhir.Bundle/entry
                    :resource
                    {:fhir/type :fhir/Patient :id "0"
                     :gender #fhir/code "female"}
                    :request
                    {:fhir/type :fhir.Bundle.entry/request
                     :method #fhir/code "PUT"
                     :url #fhir/uri "Patient/0"
                     :ifMatch #fhir/string "W/\"1\""}}]}})]

          (testing "returns error"
            (is (= 412 status))

            (given body
              :fhir/type := :fhir/OperationOutcome
              [:issue 0 :severity] := #fhir/code "error"
              [:issue 0 :code] := #fhir/code "conflict"
              [:issue 0 :diagnostics] := #fhir/string "Precondition `W/\"1\"` failed on `Patient/0`."))))

      (testing "and content changing transaction in between"
        (with-handler [handler node]
          [[[:create {:fhir/type :fhir/Patient :id "0"
                      :gender #fhir/code "female"}]]]

          ;; the transaction isn't indexed before the handler call, so that the
          ;; handler sees the first version of the patient
          (with-tx-in-between [node [[:put {:fhir/type :fhir/Patient :id "0"
                                            :gender #fhir/code "male"}]]]
            (let [{:keys [status body]}
                  @(handler
                    {:body
                     {:fhir/type :fhir/Bundle
                      :type #fhir/code "transaction"
                      :entry
                      [{:fhir/type :fhir.Bundle/entry
                        :resource
                        {:fhir/type :fhir/Patient :id "0"
                         :gender #fhir/code "female"}
                        :request
                        {:fhir/type :fhir.Bundle.entry/request
                         :method #fhir/code "PUT"
                         :url #fhir/uri "Patient/0"
                         :ifMatch #fhir/string "W/\"1\""}}]}})]

              (testing "returns error"
                (is (= 412 status))

                (given body
                  :fhir/type := :fhir/OperationOutcome
                  [:issue 0 :severity] := #fhir/code "error"
                  [:issue 0 :code] := #fhir/code "conflict"
                  [:issue 0 :diagnostics] := #fhir/string "Precondition `W/\"1\"` failed on `Patient/0`."))))

          (testing "we did not retry to the error transaction is 3"
            (is (= 3 (:error-t @(:state node)))))))))

  (testing "on duplicate resources"
    (with-handler [handler]
      (let [{:keys [status body]}
            @(handler
              {:body
               {:fhir/type :fhir/Bundle
                :type #fhir/code "transaction"
                :entry
                [{:fhir/type :fhir.Bundle/entry
                  :resource
                  {:fhir/type :fhir/Patient :id "0"}
                  :request
                  {:fhir/type :fhir.Bundle.entry/request
                   :method #fhir/code "PUT"
                   :url #fhir/uri "Patient/0"}}
                 {:fhir/type :fhir.Bundle/entry
                  :resource
                  {:fhir/type :fhir/Patient :id "0"}
                  :request
                  {:fhir/type :fhir.Bundle.entry/request
                   :method #fhir/code "PUT"
                   :url #fhir/uri "Patient/0"}}]}})]

        (testing "returns error"
          (is (= 400 status))

          (given body
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :code] := #fhir/code "invariant"
            [:issue 0 :diagnostics] := #fhir/string "Duplicate transaction commands `put Patient/0` and `put Patient/0`."
            [:issue 0 :expression] := [#fhir/string "Bundle.entry[0]" #fhir/string "Bundle.entry[1]"]))))

    (testing "with a read entry before them"
      (with-handler [handler]
        (let [{:keys [status body]}
              @(handler
                {:body
                 {:fhir/type :fhir/Bundle
                  :type #fhir/code "transaction"
                  :entry
                  [{:fhir/type :fhir.Bundle/entry
                    :request
                    {:fhir/type :fhir.Bundle.entry/request
                     :method #fhir/code "GET"
                     :url #fhir/uri "Patient/0"}}
                   {:fhir/type :fhir.Bundle/entry
                    :resource
                    {:fhir/type :fhir/Patient :id "0"}
                    :request
                    {:fhir/type :fhir.Bundle.entry/request
                     :method #fhir/code "PUT"
                     :url #fhir/uri "Patient/0"}}
                   {:fhir/type :fhir.Bundle/entry
                    :request
                    {:fhir/type :fhir.Bundle.entry/request
                     :method #fhir/code "DELETE"
                     :url #fhir/uri "Patient/0"}}]}})]

          (testing "returns error"
            (is (= 400 status))

            (given body
              :fhir/type := :fhir/OperationOutcome
              [:issue 0 :code] := #fhir/code "invariant"
              [:issue 0 :diagnostics] := #fhir/string "Duplicate transaction commands `put Patient/0` and `delete Patient/0`."
              [:issue 0 :expression] := [#fhir/string "Bundle.entry[1]" #fhir/string "Bundle.entry[2]"]))))))

  (testing "on violated referential integrity"
    (with-handler [handler]
      (let [{:keys [status body]}
            @(handler
              {:body
               {:fhir/type :fhir/Bundle
                :type #fhir/code "transaction"
                :entry
                [{:fhir/type :fhir.Bundle/entry
                  :resource
                  {:fhir/type :fhir/Observation :id "0"
                   :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}
                  :request
                  {:fhir/type :fhir.Bundle.entry/request
                   :method #fhir/code "PUT"
                   :url #fhir/uri "Observation/0"}}]}})]

        (testing "returns error"
          (is (= 409 status))

          (given body
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :code] := #fhir/code "conflict"
            [:issue 0 :diagnostics] := #fhir/string "Referential integrity violated. Resource `Patient/0` doesn't exist.")))))

  (testing "on missing resource content"
    (with-redefs [rs/get (fn [_ _] (ac/completed-future nil))]
      (with-handler [handler]
        (let [{:keys [status body]}
              @(handler
                {:headers {"prefer" "return=representation"}
                 :body
                 {:fhir/type :fhir/Bundle
                  :type #fhir/code "transaction"
                  :entry
                  [{:fhir/type :fhir.Bundle/entry
                    :resource
                    {:fhir/type :fhir/Patient :id "0"}
                    :request
                    {:fhir/type :fhir.Bundle.entry/request
                     :method #fhir/code "PUT"
                     :url #fhir/uri "Patient/0"}}]}})]

          (testing "returns error"
            (is (= 500 status))

            (given body
              :fhir/type := :fhir/OperationOutcome
              [:issue 0 :severity] := #fhir/code "error"
              [:issue 0 :code] := #fhir/code "incomplete"
              [:issue 0 :diagnostics] := #fhir/string "The transaction was successful but the resource content of `Patient/0` with hash `C9ADE22457D5AD750735B6B166E3CE8D6878D09B64C2C2868DCB6DE4C9EFBD4F` was not found during response creation.")))))))

(deftest handler-transaction-create-interaction-test
  (testing "on missing resource content"
    (with-redefs [rs/get (fn [_ _] (ac/completed-future nil))]
      (with-handler [handler]
        (let [{:keys [status body]}
              @(handler
                {:headers {"prefer" "return=representation"}
                 :body
                 {:fhir/type :fhir/Bundle
                  :type #fhir/code "transaction"
                  :entry
                  [{:fhir/type :fhir.Bundle/entry
                    :resource
                    {:fhir/type :fhir/Patient}
                    :request
                    {:fhir/type :fhir.Bundle.entry/request
                     :method #fhir/code "POST"
                     :url #fhir/uri "Patient"}}]}})]

          (testing "returns error"
            (is (= 500 status))

            (given body
              :fhir/type := :fhir/OperationOutcome
              [:issue 0 :severity] := #fhir/code "error"
              [:issue 0 :code] := #fhir/code "incomplete"
              [:issue 0 :diagnostics] := #fhir/string "The transaction was successful but the resource content of `Patient/AAAAAAAAAAAAAAAA` with hash `C854DBB25D7D32AE87A7D1CD633145A775E139904408FF821FA7ABB77D311DFF` was not found during response creation."))))))

  (testing "creates sequential identifiers"
    (with-handler [handler]
      (let [{:keys [body]}
            @(handler
              {:headers {"prefer" "return=representation"}
               :body
               {:fhir/type :fhir/Bundle
                :type #fhir/code "transaction"
                :entry
                [{:fhir/type :fhir.Bundle/entry
                  :resource
                  {:fhir/type :fhir/Patient}
                  :request
                  {:fhir/type :fhir.Bundle.entry/request
                   :method #fhir/code "POST"
                   :url #fhir/uri "Patient"}}
                 {:fhir/type :fhir.Bundle/entry
                  :resource
                  {:fhir/type :fhir/Patient}
                  :request
                  {:fhir/type :fhir.Bundle.entry/request
                   :method #fhir/code "POST"
                   :url #fhir/uri "Patient"}}]}})]
        (given body
          [:entry 0 :resource :id] := "AAAAAAAAAAAAAAAA"
          [:entry 1 :resource :id] := "AAAAAAAAAAAAAAAB"))))

  (testing "resolves links"
    (with-handler [handler]
      (let [{:keys [body]}
            @(handler
              {:headers {"prefer" "return=representation"}
               :body
               {:fhir/type :fhir/Bundle
                :type #fhir/code "transaction"
                :entry
                [{:fhir/type :fhir.Bundle/entry
                  :fullUrl #fhir/uri "urn:uuid:44cf9905-f381-4849-8a35-79a6b29ae1b5"
                  :resource
                  {:fhir/type :fhir/DocumentReference
                   :content
                   [{:fhir/type :fhir.DocumentReference/content
                     :attachment
                     #fhir/Attachment{:url #fhir/url "urn:uuid:5b016a4d-d393-48df-8d92-7ac4d1b8e56d"}}]}
                  :request
                  {:fhir/type :fhir.Bundle.entry/request
                   :method #fhir/code "POST"
                   :url #fhir/uri "DocumentReference"}}
                 {:fhir/type :fhir.Bundle/entry
                  :fullUrl #fhir/uri "urn:uuid:5b016a4d-d393-48df-8d92-7ac4d1b8e56d"
                  :resource
                  {:fhir/type :fhir/Binary}
                  :request
                  {:fhir/type :fhir.Bundle.entry/request
                   :method #fhir/code "POST"
                   :url #fhir/uri "Binary"}}]}})]
        (given body
          [:entry 0 :resource :content 0 :attachment :url] := #fhir/url "Binary/AAAAAAAAAAAAAAAB"
          [:entry 1 :resource :id] := "AAAAAAAAAAAAAAAB")))))

(deftest handler-transaction-conditional-create-interaction-test
  (testing "on multiple matching patients"
    (with-handler [handler]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :birthDate #fhir/date #system/date "2020"}]
        [:put {:fhir/type :fhir/Patient :id "1"
               :birthDate #fhir/date #system/date "2020"}]]]

      (let [{:keys [status body]}
            @(handler
              {:body
               {:fhir/type :fhir/Bundle
                :type #fhir/code "transaction"
                :entry
                [{:fhir/type :fhir.Bundle/entry
                  :resource
                  {:fhir/type :fhir/Patient}
                  :request
                  {:fhir/type :fhir.Bundle.entry/request
                   :method #fhir/code "POST"
                   :url #fhir/uri "Patient"
                   :ifNoneExist #fhir/string "birthdate=2020"}}]}})]

        (testing "returns error"
          (is (= 412 status))

          (given body
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :code] := #fhir/code "conflict"
            [:issue 0 :diagnostics] := #fhir/string "Conditional create of a Patient with query `birthdate=2020` failed because at least the two matches `Patient/0/_history/1` and `Patient/1/_history/1` were found."))))))

(deftest handler-transaction-conditional-update-interaction-test
  (testing "with if-none-match *"
    (testing "on non-existing resource"
      (with-handler [handler]
        (let [{:keys [status]
               {[{:keys [resource response]}] :entry :as body} :body}
              @(handler
                {:body
                 {:fhir/type :fhir/Bundle
                  :type #fhir/code "transaction"
                  :entry
                  [{:fhir/type :fhir.Bundle/entry
                    :resource
                    {:fhir/type :fhir/Patient :id "0"}
                    :request
                    {:fhir/type :fhir.Bundle.entry/request
                     :method #fhir/code "PUT"
                     :url #fhir/uri "Patient/0"
                     :ifNoneMatch #fhir/string "*"}}]}})]

          (testing "response status"
            (is (= 200 status)))

          (testing "bundle"
            (given body
              :fhir/type := :fhir/Bundle
              :id := "AAAAAAAAAAAAAAAA"
              :type := #fhir/code "transaction-response"))

          (testing "entry resource"
            (is (nil? resource)))

          (testing "entry response"
            (given response
              :status := #fhir/string "201"
              :etag := #fhir/string "W/\"1\""
              :lastModified := #fhir/instant #system/date-time "1970-01-01T00:00:00Z")))))

    (testing "on existing resource"
      (with-handler [handler]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

        (let [{:keys [status body]}
              @(handler
                {:body
                 {:fhir/type :fhir/Bundle
                  :type #fhir/code "transaction"
                  :entry
                  [{:fhir/type :fhir.Bundle/entry
                    :resource
                    {:fhir/type :fhir/Patient :id "0"}
                    :request
                    {:fhir/type :fhir.Bundle.entry/request
                     :method #fhir/code "PUT"
                     :url #fhir/uri "Patient/0"
                     :ifNoneMatch #fhir/string "*"}}]}})]

          (testing "returns error"
            (is (= 412 status))

            (given body
              :fhir/type := :fhir/OperationOutcome
              [:issue 0 :severity] := #fhir/code "error"
              [:issue 0 :code] := #fhir/code "conflict"
              [:issue 0 :diagnostics] := #fhir/string "Resource `Patient/0` already exists.")))))))

(deftest handler-transaction-conditional-delete-interaction-test
  (let [entries
        [{:fhir/type :fhir.Bundle/entry
          :request
          {:fhir/type :fhir.Bundle.entry/request
           :method #fhir/code "DELETE"
           :url #fhir/uri "Patient"}}
         {:fhir/type :fhir.Bundle/entry
          :request
          {:fhir/type :fhir.Bundle.entry/request
           :method #fhir/code "DELETE"
           :url #fhir/uri "Observation"}}]]

    (testing "without return preference"
      (with-handler [handler]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]
          [:put {:fhir/type :fhir/Observation :id "0"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

        (let [{:keys [status body]
               {[{:keys [resource response]}] :entry} :body}
              @(handler
                {:body
                 {:fhir/type :fhir/Bundle
                  :type #fhir/code "transaction"
                  :entry entries}})]

          (testing "response status"
            (is (= 200 status)))

          (testing "bundle"
            (given body
              :fhir/type := :fhir/Bundle
              :id := "AAAAAAAAAAAAAAAA"
              :type := #fhir/code "transaction-response"))

          (testing "entry resource"
            (is (nil? resource)))

          (testing "entry response"
            (given response
              :status := #fhir/string "204"
              :etag := #fhir/string "W/\"2\""
              :lastModified := #fhir/instant #system/date-time "1970-01-01T00:00:00Z")))))))

(deftest handler-transaction-read-after-update-interaction-test
  (let [entries
        [{:fhir/type :fhir.Bundle/entry
          :request
          {:fhir/type :fhir.Bundle.entry/request
           :method #fhir/code "GET"
           :url #fhir/uri "Patient/111718"}}
         {:fhir/type :fhir.Bundle/entry
          :resource
          {:fhir/type :fhir/Patient :id "111718"}
          :request
          {:fhir/type :fhir.Bundle.entry/request
           :method #fhir/code "PUT"
           :url #fhir/uri "Patient/111718"}}]]

    (testing "without return preference"
      (with-handler [handler]
        (let [{:keys [status body]
               {[first-entry second-entry] :entry} :body}
              @(handler
                {:body
                 {:fhir/type :fhir/Bundle
                  :type #fhir/code "transaction"
                  :entry entries}})]

          (testing "response status"
            (is (= 200 status)))

          (testing "bundle"
            (given body
              :fhir/type := :fhir/Bundle
              :id := "AAAAAAAAAAAAAAAA"
              :type := #fhir/code "transaction-response"))

          (testing "the first entry has the right resource"
            (given (:resource first-entry)
              :fhir/type := :fhir/Patient
              :id := "111718"
              [:meta :versionId] := #fhir/id "1"
              [:meta :lastUpdated] := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"))

          (testing "the first entry has the right response"
            (given (:response first-entry)
              :status := #fhir/string "200"
              :etag := #fhir/string "W/\"1\""
              :lastModified := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"))

          (testing "the second entry resource is nil"
            (is (nil? (:resource second-entry))))

          (testing "the second entry has the right response"
            (given (:response second-entry)
              :status := #fhir/string "201"
              :etag := #fhir/string "W/\"1\""
              :lastModified := #fhir/instant #system/date-time "1970-01-01T00:00:00Z")))))))

(deftest handler-transaction-search-type-interaction-test
  (with-handler [handler]
    [[[:create {:fhir/type :fhir/Patient :id "0"}]
      [:create {:fhir/type :fhir/Patient :id "1"}]]]

    (let [{:keys [status] {[{:keys [resource response]}] :entry} :body}
          @(handler
            {:body
             {:fhir/type :fhir/Bundle
              :type #fhir/code "transaction"
              :entry
              [{:fhir/type :fhir.Bundle/entry
                :request
                {:fhir/type :fhir.Bundle.entry/request
                 :method #fhir/code "GET"
                 :url #fhir/uri "Patient?_id=0"}}]}})]

      (testing "response status"
        (is (= 200 status)))

      (testing "entry resource"
        (given resource
          :fhir/type := :fhir/Bundle
          :type := #fhir/code "searchset"
          [:entry count] := 1
          [:entry 0 :resource :fhir/type] := :fhir/Patient
          [:entry 0 :resource :id] := "0"
          [:entry 0 :resource :meta :versionId] := #fhir/id "1"
          [:entry 0 :resource :meta :lastUpdated] := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"))

      (testing "entry response"
        (given response
          :status := #fhir/string "200")))))

(deftest handler-batch-missing-request-test
  (with-handler [handler]
    (let [{:keys [status] {[{:keys [response]}] :entry} :body}
          @(handler
            {:body
             {:fhir/type :fhir/Bundle
              :type #fhir/code "batch"
              :entry
              [{:fhir/type :fhir.Bundle/entry}]}})]

      (testing "response status"
        (is (= 200 status)))

      (testing "returns error"
        (testing "with status"
          (is (= #fhir/string "400" (:status response))))

        (testing "with outcome"
          (given (:outcome response)
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :code] := #fhir/code "value"
            [:issue 0 :diagnostics] := #fhir/string "Missing request."
            [:issue 0 :expression 0] := #fhir/string "Bundle.entry[0]"))))))

(deftest handler-batch-missing-request-url-test
  (with-handler [handler]
    (let [{:keys [status] {[{:keys [response]}] :entry} :body}
          @(handler
            {:body
             {:fhir/type :fhir/Bundle
              :type #fhir/code "batch"
              :entry
              [{:fhir/type :fhir.Bundle/entry
                :request {:fhir/type :fhir.Bundle.entry/request}}]}})]

      (testing "response status"
        (is (= 200 status)))

      (testing "returns error"
        (testing "with status"
          (is (= #fhir/string "400" (:status response))))

        (testing "with outcome"
          (given (:outcome response)
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :code] := #fhir/code "value"
            [:issue 0 :diagnostics] := #fhir/string "Missing request URL."
            [:issue 0 :expression 0] := #fhir/string "Bundle.entry[0].request"))))))

(deftest handler-batch-missing-request-method-test
  (with-handler [handler]
    (let [{:keys [status] {[{:keys [response]}] :entry} :body}
          @(handler
            {:body
             {:fhir/type :fhir/Bundle
              :type #fhir/code "batch"
              :entry
              [{:fhir/type :fhir.Bundle/entry
                :request
                {:fhir/type :fhir.Bundle.entry/request
                 :url #fhir/uri "Patient/0"}}]}})]

      (testing "response status"
        (is (= 200 status)))

      (testing "returns error"
        (testing "with status"
          (is (= #fhir/string "400" (:status response))))

        (testing "with outcome"
          (given (:outcome response)
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :code] := #fhir/code "value"
            [:issue 0 :diagnostics] := #fhir/string "Missing request method."
            [:issue 0 :expression 0] := #fhir/string "Bundle.entry[0].request"))))))

(deftest handler-batch-unknown-method-test
  (with-handler [handler]
    (let [{:keys [status] {[{:keys [response]}] :entry} :body}
          @(handler
            {:body
             {:fhir/type :fhir/Bundle
              :type #fhir/code "batch"
              :entry
              [{:fhir/type :fhir.Bundle/entry
                :request
                {:fhir/type :fhir.Bundle.entry/request
                 :method #fhir/code "FOO"
                 :url #fhir/uri "Patient/0"}}]}})]

      (testing "response status"
        (is (= 200 status)))

      (testing "returns error"
        (testing "with status"
          (is (= #fhir/string "400" (:status response))))

        (testing "with outcome"
          (given (:outcome response)
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :code] := #fhir/code "value"
            [:issue 0 :diagnostics] := #fhir/string "Unknown request method `FOO`."
            [:issue 0 :expression 0] := #fhir/string "Bundle.entry[0].request.method"))))))

(deftest handler-batch-unsupported-method-test
  (with-handler [handler]
    (let [{:keys [status] {[{:keys [response]}] :entry} :body}
          @(handler
            {:body
             {:fhir/type :fhir/Bundle
              :type #fhir/code "batch"
              :entry
              [{:fhir/type :fhir.Bundle/entry
                :request
                {:fhir/type :fhir.Bundle.entry/request
                 :method #fhir/code "PATCH"
                 :url #fhir/uri "Patient/0"}}]}})]

      (testing "response status"
        (is (= 200 status)))

      (testing "returns error"
        (testing "with status"
          (is (= #fhir/string "422" (:status response))))

        (testing "with outcome"
          (given (:outcome response)
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :code] := #fhir/code "not-supported"
            [:issue 0 :diagnostics] := #fhir/string "Unsupported request method `PATCH`."
            [:issue 0 :expression 0] := #fhir/string "Bundle.entry[0].request.method"))))))

(deftest handler-batch-subsetted-test
  (with-handler [handler]
    (let [{:keys [status] {[{:keys [response]}] :entry} :body}
          @(handler
            {:body
             {:fhir/type :fhir/Bundle
              :type #fhir/code "batch"
              :entry
              [{:fhir/type :fhir.Bundle/entry
                :resource
                {:fhir/type :fhir/Patient :id "0"
                 :meta (type/meta {:tag [fu/subsetted]})}
                :request
                {:fhir/type :fhir.Bundle.entry/request
                 :method #fhir/code "PUT"
                 :url #fhir/uri "Patient/0"}}]}})]

      (testing "response status"
        (is (= 200 status)))

      (testing "returns error"
        (testing "with status"
          (is (= #fhir/string "400" (:status response))))

        (testing "with outcome"
          (given (:outcome response)
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :code] := #fhir/code "processing"
            [:issue 0 :diagnostics] := #fhir/string "Resources with tag SUBSETTED may be incomplete and so can't be used in updates."
            [:issue 0 :expression 0] := #fhir/string "Bundle.entry[0].resource"))))))

(deftest handler-batch-metadata-test
  (with-handler [handler]
    (let [{:keys [status] {[{:keys [resource response]}] :entry} :body}
          @(handler
            {:body
             {:fhir/type :fhir/Bundle
              :type #fhir/code "batch"
              :entry
              [{:fhir/type :fhir.Bundle/entry
                :request
                {:fhir/type :fhir.Bundle.entry/request
                 :method #fhir/code "GET"
                 :url #fhir/uri "metadata"}}]}})]

      (testing "response status"
        (is (= 200 status)))

      (testing "entry resource"
        (given resource
          :fhir/type := :fhir/CapabilityStatement))

      (testing "entry response"
        (given response
          :status := #fhir/string "200")))))

(deftest handler-batch-update-interaction-test
  (testing "on invalid type-level URL"
    (with-handler [handler]
      (let [{:keys [status] {[{:keys [response]}] :entry} :body}
            @(handler
              {:body
               {:fhir/type :fhir/Bundle
                :type #fhir/code "batch"
                :entry
                [{:fhir/type :fhir.Bundle/entry
                  :resource
                  {:fhir/type :fhir/Patient}
                  :request
                  {:fhir/type :fhir.Bundle.entry/request
                   :method #fhir/code "PUT"
                   :url #fhir/uri "Patient"}}]}})]

        (testing "response status"
          (is (= 200 status)))

        (testing "returns error"
          (testing "with status"
            (is (= #fhir/string "405" (:status response))))

          (testing "with outcome"
            (given (:outcome response)
              :fhir/type := :fhir/OperationOutcome
              [:issue 0 :severity] := #fhir/code "error"
              [:issue 0 :code] := #fhir/code "processing"
              [:issue 0 :diagnostics] := #fhir/string "Method PUT not allowed on `Patient` endpoint."
              [:issue 0 :expression 0] := #fhir/string "Bundle.entry[0].request.method"))))))

  (testing "on optimistic locking failure"
    (testing "with different content"
      (with-handler [handler]
        [[[:create {:fhir/type :fhir/Patient :id "0"
                    :gender #fhir/code "female"}]]
         [[:put {:fhir/type :fhir/Patient :id "0"
                 :gender #fhir/code "male"}]]]

        (let [{:keys [status] {[{:keys [response]}] :entry} :body}
              @(handler
                {:body
                 {:fhir/type :fhir/Bundle
                  :type #fhir/code "batch"
                  :entry
                  [{:fhir/type :fhir.Bundle/entry
                    :resource
                    {:fhir/type :fhir/Patient :id "0"
                     :gender #fhir/code "female"}
                    :request
                    {:fhir/type :fhir.Bundle.entry/request
                     :method #fhir/code "PUT"
                     :url #fhir/uri "Patient/0"
                     :ifMatch #fhir/string "W/\"1\""}}]}})]

          (testing "response status"
            (is (= 200 status)))

          (testing "returns error"
            (testing "with status"
              (is (= #fhir/string "412" (:status response))))

            (testing "with outcome"
              (given (:outcome response)
                :fhir/type := :fhir/OperationOutcome
                [:issue 0 :severity] := #fhir/code "error"
                [:issue 0 :code] := #fhir/code "conflict"
                [:issue 0 :diagnostics] := #fhir/string "Precondition `W/\"1\"` failed on `Patient/0`."
                [:issue 0 :expression 0] := #fhir/string "Bundle.entry[0]"))))))

    (testing "with identical content"
      (with-handler [handler]
        [[[:create {:fhir/type :fhir/Patient :id "0"
                    :gender #fhir/code "male"}]]
         [[:put {:fhir/type :fhir/Patient :id "0"
                 :gender #fhir/code "female"}]]]

        (let [{:keys [status] {[{:keys [response]}] :entry} :body}
              @(handler
                {:body
                 {:fhir/type :fhir/Bundle
                  :type #fhir/code "batch"
                  :entry
                  [{:fhir/type :fhir.Bundle/entry
                    :resource
                    {:fhir/type :fhir/Patient :id "0"
                     :gender #fhir/code "female"}
                    :request
                    {:fhir/type :fhir.Bundle.entry/request
                     :method #fhir/code "PUT"
                     :url #fhir/uri "Patient/0"
                     :ifMatch #fhir/string "W/\"1\""}}]}})]

          (testing "response status"
            (is (= 200 status)))

          (testing "returns error"
            (testing "with status"
              (is (= #fhir/string "412" (:status response))))

            (testing "with outcome"
              (given (:outcome response)
                :fhir/type := :fhir/OperationOutcome
                [:issue 0 :severity] := #fhir/code "error"
                [:issue 0 :code] := #fhir/code "conflict"
                [:issue 0 :diagnostics] := #fhir/string "Precondition `W/\"1\"` failed on `Patient/0`."
                [:issue 0 :expression 0] := #fhir/string "Bundle.entry[0]")))))

      (testing "and content changing transaction in between"
        (with-handler [handler node]
          [[[:create {:fhir/type :fhir/Patient :id "0"
                      :gender #fhir/code "female"}]]]

          ;; the transaction isn't indexed before the handler call, so that the
          ;; handler sees the first version of the patient
          (with-tx-in-between [node [[:put {:fhir/type :fhir/Patient :id "0"
                                            :gender #fhir/code "male"}]]]
            (let [{:keys [status] {[{:keys [response]}] :entry} :body}
                  @(handler
                    {:body
                     {:fhir/type :fhir/Bundle
                      :type #fhir/code "batch"
                      :entry
                      [{:fhir/type :fhir.Bundle/entry
                        :resource
                        {:fhir/type :fhir/Patient :id "0"
                         :gender #fhir/code "female"}
                        :request
                        {:fhir/type :fhir.Bundle.entry/request
                         :method #fhir/code "PUT"
                         :url #fhir/uri "Patient/0"
                         :ifMatch #fhir/string "W/\"1\""}}]}})]

              (testing "response status"
                (is (= 200 status)))

              (testing "returns error"
                (testing "with status"
                  (is (= #fhir/string "412" (:status response))))

                (testing "with outcome"
                  (given (:outcome response)
                    :fhir/type := :fhir/OperationOutcome
                    [:issue 0 :severity] := #fhir/code "error"
                    [:issue 0 :code] := #fhir/code "conflict"
                    [:issue 0 :diagnostics] := #fhir/string "Precondition `W/\"1\"` failed on `Patient/0`."
                    [:issue 0 :expression 0] := #fhir/string "Bundle.entry[0]")))))

          (testing "we did not retry to the error transaction is 3"
            (is (= 3 (:error-t @(:state node)))))))))

  (testing "without return preference"
    (with-handler [handler]
      (let [{:keys [status] {[{:keys [resource response]}] :entry} :body}
            @(handler
              {:body
               {:fhir/type :fhir/Bundle
                :type #fhir/code "batch"
                :entry
                [{:fhir/type :fhir.Bundle/entry
                  :resource
                  {:fhir/type :fhir/Patient :id "0"}
                  :request
                  {:fhir/type :fhir.Bundle.entry/request
                   :method #fhir/code "PUT"
                   :url #fhir/uri "Patient/0"}}]}})]

        (testing "response status"
          (is (= 200 status)))

        (testing "entry resource"
          (is (nil? resource)))

        (testing "entry response"
          (given response
            :status := #fhir/string "201"
            :location := (type/uri (str base-url "/Patient/0/_history/1"))
            :etag := #fhir/string "W/\"1\""
            :lastModified := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"))))

    (testing "with identical content"
      (with-handler [handler]
        [[[:create {:fhir/type :fhir/Patient :id "0"
                    :birthDate #fhir/date #system/date "2020"}]]]

        (let [{:keys [status] {[{:keys [resource response]}] :entry} :body}
              @(handler
                {:body
                 {:fhir/type :fhir/Bundle
                  :type #fhir/code "batch"
                  :entry
                  [{:fhir/type :fhir.Bundle/entry
                    :resource
                    {:fhir/type :fhir/Patient :id "0"
                     :birthDate #fhir/date #system/date "2020"}
                    :request
                    {:fhir/type :fhir.Bundle.entry/request
                     :method #fhir/code "PUT"
                     :url #fhir/uri "Patient/0"}}]}})]

          (testing "response status"
            (is (= 200 status)))

          (testing "entry resource"
            (is (nil? resource)))

          (testing "entry response"
            (given response
              :status := #fhir/string "200"
              :etag := #fhir/string "W/\"1\""
              :lastModified := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"))))

      (testing "and content changing transaction in between"
        (with-handler [handler node]
          [[[:create {:fhir/type :fhir/Patient :id "0"
                      :birthDate #fhir/date #system/date "2020"}]]]

          ;; the transaction isn't indexed before the handler call, so that the
          ;; handler sees the first version of the patient
          (with-tx-in-between [node [[:put {:fhir/type :fhir/Patient :id "0"
                                            :birthDate #fhir/date #system/date "2021"}]]]
            (let [{:keys [status] {[{:keys [resource response]}] :entry} :body}
                  @(handler
                    {:body
                     {:fhir/type :fhir/Bundle
                      :type #fhir/code "batch"
                      :entry
                      [{:fhir/type :fhir.Bundle/entry
                        :resource
                        {:fhir/type :fhir/Patient :id "0"
                         :birthDate #fhir/date #system/date "2020"}
                        :request
                        {:fhir/type :fhir.Bundle.entry/request
                         :method #fhir/code "PUT"
                         :url #fhir/uri "Patient/0"}}]}})]

              (testing "response status"
                (is (= 200 status)))

              (testing "entry resource"
                (is (nil? resource)))

              (testing "entry response"
                (given response
                  :status := #fhir/string "200"
                  :etag := #fhir/string "W/\"4\""
                  :lastModified := #fhir/instant #system/date-time "1970-01-01T00:00:00Z")))))))

    (testing "leading slash in URL is removed"
      (with-handler [handler]
        (let [{:keys [status] {[{:keys [resource response]}] :entry} :body}
              @(handler
                {:body
                 {:fhir/type :fhir/Bundle
                  :type #fhir/code "batch"
                  :entry
                  [{:fhir/type :fhir.Bundle/entry
                    :resource
                    {:fhir/type :fhir/Patient :id "0"}
                    :request
                    {:fhir/type :fhir.Bundle.entry/request
                     :method #fhir/code "PUT"
                     :url #fhir/uri "/Patient/0"}}]}})]

          (testing "response status"
            (is (= 200 status)))

          (testing "entry resource"
            (is (nil? resource)))

          (testing "entry response"
            (given response
              :status := #fhir/string "201"
              :location := (type/uri (str base-url "/Patient/0/_history/1"))
              :etag := #fhir/string "W/\"1\""
              :lastModified := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"))))))

  (testing "with representation return preference"
    (with-handler [handler]
      (let [{:keys [status] {[{:keys [resource response]}] :entry} :body}
            @(handler
              {:headers {"prefer" "return=representation"}
               :body
               {:fhir/type :fhir/Bundle
                :type #fhir/code "batch"
                :entry
                [{:fhir/type :fhir.Bundle/entry
                  :resource
                  {:fhir/type :fhir/Patient :id "0"}
                  :request
                  {:fhir/type :fhir.Bundle.entry/request
                   :method #fhir/code "PUT"
                   :url #fhir/uri "Patient/0"}}]}})]

        (testing "response status"
          (is (= 200 status)))

        (testing "entry resource"
          (given resource
            :fhir/type := :fhir/Patient
            :id := "0"
            [:meta :versionId] := #fhir/id "1"
            [:meta :lastUpdated] := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"))

        (testing "entry response"
          (given response
            :status := #fhir/string "201"
            :location := (type/uri (str base-url "/Patient/0/_history/1"))
            :etag := #fhir/string "W/\"1\""
            :lastModified := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"))))))

(deftest handler-batch-create-interaction-test
  (testing "on not-found type-level URL"
    (with-handler [handler]
      (let [{:keys [status] {[{:keys [response]}] :entry} :body}
            @(handler
              {:body
               {:fhir/type :fhir/Bundle
                :type #fhir/code "batch"
                :entry
                [{:fhir/type :fhir.Bundle/entry
                  :resource
                  {:fhir/type :fhir/Patient}
                  :request
                  {:fhir/type :fhir.Bundle.entry/request
                   :method #fhir/code "POST"
                   :url #fhir/uri "Foo"}}]}})]

        (testing "response status"
          (is (= 200 status)))

        (testing "returns error"
          (testing "with status"
            (is (= #fhir/string "400" (:status response))))

          (testing "with outcome"
            (given (:outcome response)
              :fhir/type := :fhir/OperationOutcome
              [:issue 0 :severity] := #fhir/code "error"
              [:issue 0 :code] := #fhir/code "value"
              [:issue 0 :diagnostics] := #fhir/string "Unknown type `Foo` in bundle entry request URL `Foo`."
              [:issue 0 :expression 0] := #fhir/string "Bundle.entry[0].request.url"))))))

  (testing "on invalid instance-level URL"
    (with-handler [handler]
      (let [{:keys [status] {[{:keys [response]}] :entry} :body}
            @(handler
              {:body
               {:fhir/type :fhir/Bundle
                :type #fhir/code "batch"
                :entry
                [{:fhir/type :fhir.Bundle/entry
                  :resource
                  {:fhir/type :fhir/Patient}
                  :request
                  {:fhir/type :fhir.Bundle.entry/request
                   :method #fhir/code "POST"
                   :url #fhir/uri "Patient/0"}}]}})]

        (testing "response status"
          (is (= 200 status)))

        (testing "returns error"
          (testing "with status"
            (is (= #fhir/string "405" (:status response))))

          (testing "with outcome"
            (given (:outcome response)
              :fhir/type := :fhir/OperationOutcome
              [:issue 0 :severity] := #fhir/code "error"
              [:issue 0 :code] := #fhir/code "processing"
              [:issue 0 :diagnostics] := #fhir/string "Method POST not allowed on `Patient/0` endpoint."
              [:issue 0 :expression 0] := #fhir/string "Bundle.entry[0].request.method"))))))

  (testing "on violated referential integrity"
    (with-handler [handler]
      (let [{:keys [status] {[{:keys [response]}] :entry} :body}
            @(handler
              {:body
               {:fhir/type :fhir/Bundle
                :type #fhir/code "batch"
                :entry
                [{:fhir/type :fhir.Bundle/entry
                  :resource
                  {:fhir/type :fhir/Observation
                   :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}
                  :request
                  {:fhir/type :fhir.Bundle.entry/request
                   :method #fhir/code "POST"
                   :url #fhir/uri "Observation"}}]}})]

        (testing "response status"
          (is (= 200 status)))

        (testing "returns error"
          (testing "with status"
            (is (= #fhir/string "409" (:status response))))

          (testing "with outcome"
            (given (:outcome response)
              :fhir/type := :fhir/OperationOutcome
              [:issue 0 :severity] := #fhir/code "error"
              [:issue 0 :code] := #fhir/code "conflict"
              [:issue 0 :diagnostics] := #fhir/string "Referential integrity violated. Resource `Patient/0` doesn't exist."
              [:issue 0 :expression 0] := #fhir/string "Bundle.entry[0]")))))))

(deftest handler-batch-conditional-create-interaction-test
  (testing "on multiple matching patients"
    (with-handler [handler]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :birthDate #fhir/date #system/date "2020"}]
        [:put {:fhir/type :fhir/Patient :id "1"
               :birthDate #fhir/date #system/date "2020"}]]]

      (let [{:keys [status] {[{:keys [response]}] :entry} :body}
            @(handler
              {:body
               {:fhir/type :fhir/Bundle
                :type #fhir/code "batch"
                :entry
                [{:fhir/type :fhir.Bundle/entry
                  :resource
                  {:fhir/type :fhir/Patient}
                  :request
                  {:fhir/type :fhir.Bundle.entry/request
                   :method #fhir/code "POST"
                   :url #fhir/uri "Patient"
                   :ifNoneExist #fhir/string "birthdate=2020"}}]}})]

        (testing "response status"
          (is (= 200 status)))

        (testing "returns error"
          (testing "with status"
            (is (= #fhir/string "412" (:status response))))

          (testing "with outcome"
            (given (:outcome response)
              :fhir/type := :fhir/OperationOutcome
              [:issue 0 :severity] := #fhir/code "error"
              [:issue 0 :code] := #fhir/code "conflict"
              [:issue 0 :diagnostics] := #fhir/string "Conditional create of a Patient with query `birthdate=2020` failed because at least the two matches `Patient/0/_history/1` and `Patient/1/_history/1` were found."
              [:issue 0 :expression 0] := #fhir/string "Bundle.entry[0]")))))))

(deftest handler-batch-conditional-update-interaction-test
  (testing "with if-none-match *"
    (testing "on non-existing resource"
      (with-handler [handler]
        (let [{:keys [status]
               {[{:keys [resource response]}] :entry :as body} :body}
              @(handler
                {:body
                 {:fhir/type :fhir/Bundle
                  :type #fhir/code "batch"
                  :entry
                  [{:fhir/type :fhir.Bundle/entry
                    :resource
                    {:fhir/type :fhir/Patient :id "0"}
                    :request
                    {:fhir/type :fhir.Bundle.entry/request
                     :method #fhir/code "PUT"
                     :url #fhir/uri "Patient/0"
                     :ifNoneMatch #fhir/string "*"}}]}})]

          (testing "response status"
            (is (= 200 status)))

          (testing "bundle"
            (given body
              :fhir/type := :fhir/Bundle
              :id := "AAAAAAAAAAAAAAAA"
              :type := #fhir/code "batch-response"))

          (testing "entry resource"
            (is (nil? resource)))

          (testing "entry response"
            (given response
              :status := #fhir/string "201"
              :etag := #fhir/string "W/\"1\""
              :lastModified := #fhir/instant #system/date-time "1970-01-01T00:00:00Z")))))

    (testing "on existing resource"
      (with-handler [handler]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

        (let [{:keys [status] {[{:keys [response]}] :entry} :body}
              @(handler
                {:body
                 {:fhir/type :fhir/Bundle
                  :type #fhir/code "batch"
                  :entry
                  [{:fhir/type :fhir.Bundle/entry
                    :resource
                    {:fhir/type :fhir/Patient :id "0"}
                    :request
                    {:fhir/type :fhir.Bundle.entry/request
                     :method #fhir/code "PUT"
                     :url #fhir/uri "Patient/0"
                     :ifNoneMatch #fhir/string "*"}}]}})]

          (testing "response status"
            (is (= 200 status)))

          (testing "returns error"
            (testing "with status"
              (is (= #fhir/string "412" (:status response))))

            (testing "with outcome"
              (given (:outcome response)
                :fhir/type := :fhir/OperationOutcome
                [:issue 0 :severity] := #fhir/code "error"
                [:issue 0 :code] := #fhir/code "conflict"
                [:issue 0 :diagnostics] := #fhir/string "Resource `Patient/0` already exists."
                [:issue 0 :expression 0] := #fhir/string "Bundle.entry[0]"))))))))

(deftest handler-batch-conditional-delete-interaction-test
  (let [entries
        [{:fhir/type :fhir.Bundle/entry
          :request
          {:fhir/type :fhir.Bundle.entry/request
           :method #fhir/code "DELETE"
           :url #fhir/uri "Patient"}}]]

    (testing "without return preference"
      (with-handler [handler]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

        (let [{:keys [status body]
               {[{:keys [resource response]}] :entry} :body}
              @(handler
                {:body
                 {:fhir/type :fhir/Bundle
                  :type #fhir/code "batch"
                  :entry entries}})]

          (testing "response status"
            (is (= 200 status)))

          (testing "bundle"
            (given body
              :fhir/type := :fhir/Bundle
              :id := "AAAAAAAAAAAAAAAA"
              :type := #fhir/code "batch-response"))

          (testing "entry resource"
            (is (nil? resource)))

          (testing "entry response"
            (given response
              :status := #fhir/string "204")))))))

(deftest handler-batch-search-type-interaction-test
  (with-handler [handler]
    [[[:create {:fhir/type :fhir/Patient :id "0"}]
      [:create {:fhir/type :fhir/Patient :id "1"}]]]

    (let [{:keys [status] {[{:keys [resource response]}] :entry} :body}
          @(handler
            {:body
             {:fhir/type :fhir/Bundle
              :type #fhir/code "batch"
              :entry
              [{:fhir/type :fhir.Bundle/entry
                :request
                {:fhir/type :fhir.Bundle.entry/request
                 :method #fhir/code "GET"
                 :url #fhir/uri "Patient?_id=0"}}]}})]

      (testing "response status"
        (is (= 200 status)))

      (testing "entry resource"
        (given resource
          :fhir/type := :fhir/Bundle
          :type := #fhir/code "searchset"
          [:entry count] := 1
          [:entry 0 :resource :fhir/type] := :fhir/Patient
          [:entry 0 :resource :id] := "0"
          [:entry 0 :resource :meta :versionId] := #fhir/id "1"
          [:entry 0 :resource :meta :lastUpdated] := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"))

      (testing "entry response"
        (given response
          :status := #fhir/string "200"))))

  (testing "with _summary=count"
    (with-handler [handler]
      [[[:create {:fhir/type :fhir/Patient :id "0"}]
        [:create {:fhir/type :fhir/Patient :id "1"}]]]

      (let [{:keys [status] {[{:keys [resource response]}] :entry} :body}
            @(handler
              {:body
               {:fhir/type :fhir/Bundle
                :type #fhir/code "batch"
                :entry
                [{:fhir/type :fhir.Bundle/entry
                  :request
                  {:fhir/type :fhir.Bundle.entry/request
                   :method #fhir/code "GET"
                   :url #fhir/uri "Patient?_summary=count"}}]}})]

        (testing "response status"
          (is (= 200 status)))

        (testing "entry resource"
          (given resource
            :fhir/type := :fhir/Bundle
            :type := #fhir/code "searchset"
            :total := #fhir/unsignedInt 2
            :entry :? empty?))

        (testing "entry response"
          (given response
            :status := #fhir/string "200")))))

  (testing "with date-time search param value"
    (with-handler [handler]
      [[[:create
         {:fhir/type :fhir/Observation :id "0"
          :effective #fhir/dateTime #system/date-time "2021-12-08T00:00:00+01:00"}]
        [:create
         {:fhir/type :fhir/Observation :id "1"
          :effective #fhir/dateTime #system/date-time "2021-12-09T00:00:00+01:00"}]]]

      (let [{:keys [status] {[{:keys [resource response]}] :entry} :body}
            @(handler
              {:body
               {:fhir/type :fhir/Bundle
                :type #fhir/code "batch"
                :entry
                [{:fhir/type :fhir.Bundle/entry
                  :request
                  {:fhir/type :fhir.Bundle.entry/request
                   :method #fhir/code "GET"
                   :url #fhir/uri "Observation?date=lt2021-12-08T10:00:00%2B01:00"}}]}})]

        (testing "response status"
          (is (= 200 status)))

        (testing "entry resource"
          (given resource
            :fhir/type := :fhir/Bundle
            :type := #fhir/code "searchset"
            :total := #fhir/unsignedInt 1
            [:entry count] := 1))

        (testing "entry response"
          (given response
            :status := #fhir/string "200")))

      (testing "without encoding of the plus in the timezone"
        (let [{:keys [status] {[{:keys [response]}] :entry} :body}
              @(handler
                {:body
                 {:fhir/type :fhir/Bundle
                  :type #fhir/code "batch"
                  :entry
                  [{:fhir/type :fhir.Bundle/entry
                    :request
                    {:fhir/type :fhir.Bundle.entry/request
                     :method #fhir/code "GET"
                     :url #fhir/uri "Observation?date=lt2021-12-09T00:00:00+01:00"}}]}})]

          (testing "response status"
            (is (= 200 status)))

          (testing "returns error"
            (testing "with status"
              (is (= #fhir/string "400" (:status response))))

            (testing "with outcome"
              (given (:outcome response)
                :fhir/type := :fhir/OperationOutcome
                [:issue 0 :severity] := #fhir/code "error"
                [:issue 0 :code] := #fhir/code "invalid"
                [:issue 0 :diagnostics] := #fhir/string "Error in search parameter `date`: Invalid date-time value `2021-12-09T00:00:00 01:00`."
                [:issue 0 :expression 0] := #fhir/string "Bundle.entry[0]"))))))))

(defmethod ig/init-key ::tag-validator [_ _]
  (reify p/Validator
    (-validate [_ resource]
      (ac/completed-future
       (assoc resource :meta #fhir/Meta{:tag [#fhir/Coding{:code #fhir/code "invalid"}]})))))

(defmethod ig/init-key ::reject-validator [_ _]
  (reify p/Validator
    (-validate [_ _]
      (ac/completed-future
       (ba/incorrect "External validation of the resource failed." :fhir/issue "invalid")))))

(defmacro with-validator-handler [[handler-binding] validator-key & more]
  (let [[txs body] (api-stub/extract-txs-body more)]
    `(with-system-data [{handler# :blaze.interaction/transaction
                         router# ::router}
                        (-> config
                            (assoc-in [:blaze.interaction/transaction :validator]
                                      (ig/ref ~validator-key))
                            (assoc ~validator-key {}))]
       ~txs
       (let [~handler-binding (-> handler# (wrap-defaults router#) wrap-error)]
         ~@body))))

(def ^:private transaction-create-bundle
  {:fhir/type :fhir/Bundle
   :type #fhir/code "transaction"
   :entry
   [{:fhir/type :fhir.Bundle/entry
     :resource {:fhir/type :fhir/Patient}
     :request
     {:fhir/type :fhir.Bundle.entry/request
      :method #fhir/code "POST"
      :url #fhir/uri "Patient"}}]})

(deftest validator-test
  (testing "an invalid resource in a transaction is tagged and persisted"
    (with-validator-handler [handler] ::tag-validator
      (let [{:keys [status body]}
            @(handler
              {:headers {"prefer" "return=representation"}
               :body transaction-create-bundle})]

        (is (= 200 status))

        (given body
          :fhir/type := :fhir/Bundle
          [:entry 0 :resource :fhir/type] := :fhir/Patient
          [:entry 0 :resource :meta :tag 0 :code] := #fhir/code "invalid"))))

  (testing "an invalid resource rejects the whole transaction"
    (with-validator-handler [handler] ::reject-validator
      (let [{:keys [status body]}
            @(handler {:body transaction-create-bundle})]

        (is (= 400 status))

        (given body
          :fhir/type := :fhir/OperationOutcome
          [:issue 0 :severity] := #fhir/code "error"
          [:issue 0 :code] := #fhir/code "invalid"
          [:issue 0 :diagnostics] := #fhir/string "External validation of the resource failed."))))

  (testing "entries without resource are not validated"
    (with-validator-handler [handler] ::reject-validator
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (let [{:keys [status body]}
            @(handler
              {:body
               {:fhir/type :fhir/Bundle
                :type #fhir/code "transaction"
                :entry
                [{:fhir/type :fhir.Bundle/entry
                  :request
                  {:fhir/type :fhir.Bundle.entry/request
                   :method #fhir/code "DELETE"
                   :url #fhir/uri "Patient/0"}}]}})]

        (is (= 200 status))

        (given body
          :fhir/type := :fhir/Bundle
          [:entry 0 :response :status] := #fhir/string "204")))))
