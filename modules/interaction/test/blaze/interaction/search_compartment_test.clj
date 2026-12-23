(ns blaze.interaction.search-compartment-test
  "Specifications relevant for the FHIR search interaction:

  https://www.hl7.org/fhir/http.html#vsearch"
  (:require
   [blaze.anomaly :as ba]
   [blaze.async.comp :as ac]
   [blaze.db.api :as d]
   [blaze.db.api-stub :as api-stub :refer [with-system-data]]
   [blaze.db.resource-cache :as rc]
   [blaze.fhir.test-util :refer [link-url]]
   [blaze.interaction.search-compartment]
   [blaze.interaction.search.nav-spec]
   [blaze.interaction.search.params-spec]
   [blaze.interaction.search.util :as search-util]
   [blaze.interaction.search.util-spec]
   [blaze.interaction.test-util :refer [icd-10-gm-c69-c72-vcl icd-10-gm-code-system icd-10-gm-concept icd-10-gm-empty-vcl wrap-error]]
   [blaze.middleware.fhir.db :as db]
   [blaze.middleware.fhir.db-spec]
   [blaze.middleware.fhir.page-id :as page-id]
   [blaze.middleware.fhir.page-id-spec]
   [blaze.module-spec]
   [blaze.module.test-util :refer [given-failed-system]]
   [blaze.page-id-cipher.spec]
   [blaze.page-id-cipher.test-util]
   [blaze.page-store-spec]
   [blaze.page-store.local]
   [blaze.page-store.spec]
   [blaze.test-util :as tu]
   [blaze.util-spec]
   [clojure.spec.alpha :as s]
   [clojure.spec.test.alpha :as st]
   [clojure.string :as str]
   [clojure.test :as test :refer [deftest is testing]]
   [integrant.core :as ig]
   [juxt.iota :refer [given]]
   [reitit.core :as reitit]
   [ring.util.codec :as codec]
   [taoensso.timbre :as log]))

(st/instrument)
(log/set-min-level! :trace)

(test/use-fixtures :each tu/fixture)

(def base-url "base-url-114238")
(def context-path "/context-path-173854")

(def router
  (reitit/router
   [["/Patient/{id}/{type}" {:name :Patient/compartment}]
    ["/Patient/{id}/{type}/__page/{page-id}" {:name :Patient/compartment-page}]
    ["/Observation" {:name :Observation/type}]]
   {:syntax :bracket
    :path context-path}))

(defn- match-of [code id]
  (reitit/map->Match
   {:data
    {:fhir.compartment/code code
     :name (keyword code "compartment")}
    :path (str context-path (format "/%s/%s/Observation" code id))}))

(defn- page-match-of [code id]
  (reitit/map->Match
   {:data
    {:fhir.compartment/code code
     :name (keyword code "compartment-page")}
    :path (str context-path (format "/%s/%s/Observation/__page/page-id-100342" code id))}))

(def ^:private config
  (assoc
   api-stub/mem-node-config
   :blaze.interaction/search-compartment
   {:value-set-expander (ig/ref :blaze/value-set-expander)
    ::search-util/link (ig/ref ::search-util/link)
    :clock (ig/ref :blaze.test/fixed-clock)
    :rng-fn (ig/ref :blaze.test/fixed-rng-fn)
    :page-store (ig/ref :blaze.page-store/local)
    :page-id-cipher (ig/ref :blaze.test/page-id-cipher)}
   ::search-util/link {:fhir/version "4.0.1"}
   :blaze.page-store/local {}
   :blaze.test/fixed-rng {}
   :blaze.test/page-id-cipher {}))

(deftest init-test
  (testing "nil config"
    (given-failed-system {:blaze.interaction/search-compartment nil}
      :key := :blaze.interaction/search-compartment
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `map?))

  (testing "missing config"
    (given-failed-system {:blaze.interaction/search-compartment {}}
      :key := :blaze.interaction/search-compartment
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `(fn ~'[%] (contains? ~'% ::search-util/link))
      [:cause-data ::s/problems 1 :pred] := `(fn ~'[%] (contains? ~'% :clock))
      [:cause-data ::s/problems 2 :pred] := `(fn ~'[%] (contains? ~'% :rng-fn))
      [:cause-data ::s/problems 3 :pred] := `(fn ~'[%] (contains? ~'% :page-store))
      [:cause-data ::s/problems 4 :pred] := `(fn ~'[%] (contains? ~'% :page-id-cipher))
      [:cause-data ::s/problems 5 :pred] := `(fn ~'[%] (contains? ~'% :value-set-expander))))

  (testing "missing clock"
    (given-failed-system (update config :blaze.interaction/search-compartment dissoc :clock)
      :key := :blaze.interaction/search-compartment
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `(fn ~'[%] (contains? ~'% :clock))))

  (testing "missing rng-fn"
    (given-failed-system (update config :blaze.interaction/search-compartment dissoc :rng-fn)
      :key := :blaze.interaction/search-compartment
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `(fn ~'[%] (contains? ~'% :rng-fn))))

  (testing "missing page-store"
    (given-failed-system (update config :blaze.interaction/search-compartment dissoc :page-store)
      :key := :blaze.interaction/search-compartment
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `(fn ~'[%] (contains? ~'% :page-store))))

  (testing "missing page-id-cipher"
    (given-failed-system (update config :blaze.interaction/search-compartment dissoc :page-id-cipher)
      :key := :blaze.interaction/search-compartment
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `(fn ~'[%] (contains? ~'% :page-id-cipher))))

  (testing "missing value-set-expander"
    (given-failed-system (update config :blaze.interaction/search-compartment dissoc :value-set-expander)
      :key := :blaze.interaction/search-compartment
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `(fn ~'[%] (contains? ~'% :value-set-expander))))

  (testing "invalid link function"
    (given-failed-system (assoc-in config [:blaze.interaction/search-compartment ::search-util/link] ::invalid)
      :key := :blaze.interaction/search-compartment
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :via] := [::search-util/link]
      [:cause-data ::s/problems 0 :val] := ::invalid))

  (testing "invalid clock"
    (given-failed-system (assoc-in config [:blaze.interaction/search-compartment :clock] ::invalid)
      :key := :blaze.interaction/search-compartment
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :via] := [:blaze/clock]
      [:cause-data ::s/problems 0 :val] := ::invalid))

  (testing "invalid rng-fn"
    (given-failed-system (assoc-in config [:blaze.interaction/search-compartment :rng-fn] ::invalid)
      :key := :blaze.interaction/search-compartment
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :via] := [:blaze/rng-fn]
      [:cause-data ::s/problems 0 :val] := ::invalid))

  (testing "invalid page-store"
    (given-failed-system (assoc-in config [:blaze.interaction/search-compartment :page-store] ::invalid)
      :key := :blaze.interaction/search-compartment
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :via] := [:blaze/page-store]
      [:cause-data ::s/problems 0 :val] := ::invalid))

  (testing "invalid page-id-cipher"
    (given-failed-system (assoc-in config [:blaze.interaction/search-compartment :page-id-cipher] ::invalid)
      :key := :blaze.interaction/search-compartment
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :via] := [:blaze/page-id-cipher]
      [:cause-data ::s/problems 0 :val] := ::invalid))

  (testing "invalid value-set-expander"
    (given-failed-system (assoc-in config [:blaze.interaction/search-compartment :value-set-expander] ::invalid)
      :key := :blaze.interaction/search-compartment
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :via] := [:blaze/value-set-expander]
      [:cause-data ::s/problems 0 :val] := ::invalid)))

(defn- wrap-defaults [handler]
  (fn [{::reitit/keys [match] :as request}]
    (handler
     (cond-> (assoc request
                    :blaze/base-url base-url
                    ::reitit/router router)
       (nil? match)
       (assoc ::reitit/match (match-of "Patient" "0"))))))

(defn- wrap-db [handler node page-id-cipher]
  (fn [{::reitit/keys [match] :as request}]
    (if (= "compartment-page" (some-> match :data :name name))
      ((page-id/wrap-decrypt-page-id
        (db/wrap-snapshot-db handler node)
        page-id-cipher)
       request)
      ((db/wrap-db handler node) request))))

(defmacro with-handler [[handler-binding & [node-binding page-id-cipher-binding]] & more]
  (let [[txs body] (api-stub/extract-txs-body more)]
    `(with-system-data [{node# :blaze.db/node
                         page-id-cipher# :blaze.test/page-id-cipher
                         handler# :blaze.interaction/search-compartment} config]
       ~txs
       (let [~handler-binding (-> handler# wrap-defaults (wrap-db node# page-id-cipher#)
                                  wrap-error)
             ~(or node-binding '_) node#
             ~(or page-id-cipher-binding '_) page-id-cipher#]
         ~@body))))

(defn- page-url [page-id-cipher type query-params]
  (str base-url context-path "/Patient/0/" type "/__page/" (page-id/encrypt page-id-cipher query-params)))

(defn- page-path-params [page-id-cipher params]
  {:id "0" :type "Observation" :page-id (page-id/encrypt page-id-cipher params)})

(deftest handler-test
  (testing "Returns an Error on Invalid Type"
    (with-handler [handler]
      (let [{:keys [status body]}
            @(handler
              {:path-params {:id "0" :type "<invalid>"}})]

        (is (= 400 status))

        (given body
          :fhir/type := :fhir/OperationOutcome
          [:issue 0 :severity] := #fhir/code "error"
          [:issue 0 :code] := #fhir/code "value"
          [:issue 0 :diagnostics] := #fhir/string "The type `<invalid>` is invalid."))))

  (testing "on unknown search parameter"
    (testing "with strict handling"
      (testing "returns error"
        (testing "normal result"
          (with-handler [handler]
            (let [{:keys [status headers body]}
                  @(handler
                    {:path-params {:id "0" :type "Observation"}
                     :headers {"prefer" "handling=strict"}
                     :params {"foo" "bar"}})]

              (is (= 400 status))

              (testing "lists no applied preference"
                (is (nil? (get headers "Preference-Applied"))))

              (given body
                :fhir/type := :fhir/OperationOutcome
                [:issue 0 :severity] := #fhir/code "error"
                [:issue 0 :code] := #fhir/code "not-found"
                [:issue 0 :diagnostics] := #fhir/string "The search-param with code `foo` and type `Observation` was not found."))))

        (testing "summary result"
          (with-handler [handler]
            (let [{:keys [status headers body]}
                  @(handler
                    {:path-params {:id "0" :type "Observation"}
                     :headers {"prefer" "handling=strict"}
                     :params {"foo" "bar" "_summary" "count"}})]

              (is (= 400 status))

              (testing "lists no applied preference"
                (is (nil? (get headers "Preference-Applied"))))

              (given body
                :fhir/type := :fhir/OperationOutcome
                [:issue 0 :severity] := #fhir/code "error"
                [:issue 0 :code] := #fhir/code "not-found"
                [:issue 0 :diagnostics] := #fhir/string "The search-param with code `foo` and type `Observation` was not found."))))))

    (testing "with lenient handling"
      (testing "returns results with a self link lacking the unknown search parameter"
        (testing "where the unknown search parameter is the only one"
          (testing "normal result"
            (with-handler [handler]
              [[[:put {:fhir/type :fhir/Patient :id "0"}]
                [:put {:fhir/type :fhir/Observation :id "0"
                       :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

              (let [{:keys [status headers body]}
                    @(handler
                      {:path-params {:id "0" :type "Observation"}
                       :headers {"prefer" "handling=lenient"}
                       :params {"foo" "bar"}})]

                (is (= 200 status))

                (testing "lists the handling preference as applied"
                  (is (= "handling=lenient" (get headers "Preference-Applied"))))

                (testing "the body contains a bundle"
                  (is (= :fhir/Bundle (:fhir/type body))))

                (testing "the bundle contains an id"
                  (is (string? (:id body))))

                (testing "the bundle type is searchset"
                  (is (= #fhir/code "searchset" (:type body))))

                (testing "the total count is 1"
                  (is (= #fhir/unsignedInt 1 (:total body))))

                (testing "the bundle contains one entry"
                  (is (= 1 (count (:entry body)))))

                (testing "has a self link"
                  (is (= (str base-url context-path "/Patient/0/Observation?_count=50")
                         (link-url body "self")))))))

          (testing "summary result"
            (with-handler [handler]
              [[[:put {:fhir/type :fhir/Patient :id "0"}]
                [:put {:fhir/type :fhir/Observation :id "0"
                       :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

              (let [{:keys [status headers body]}
                    @(handler
                      {:path-params {:id "0" :type "Observation"}
                       :headers {"prefer" "handling=lenient"}
                       :params {"foo" "bar" "_summary" "count"}})]

                (is (= 200 status))

                (testing "lists the handling preference as applied"
                  (is (= "handling=lenient" (get headers "Preference-Applied"))))

                (testing "the body contains a bundle"
                  (is (= :fhir/Bundle (:fhir/type body))))

                (testing "the bundle contains an id"
                  (is (string? (:id body))))

                (testing "the bundle type is searchset"
                  (is (= #fhir/code "searchset" (:type body))))

                (testing "the total count is 1"
                  (is (= #fhir/unsignedInt 1 (:total body))))

                (testing "the bundle contains no entry"
                  (is (empty? (:entry body))))

                (testing "has a self link"
                  (is (= (str base-url context-path "/Patient/0/Observation?_summary=count&_count=50")
                         (link-url body "self"))))))))

        (testing "with another search parameter"
          (testing "normal result"
            (with-handler [handler]
              [[[:put {:fhir/type :fhir/Patient :id "0"}]
                [:put {:fhir/type :fhir/Observation :id "0"
                       :status #fhir/code "final"
                       :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
                [:put {:fhir/type :fhir/Observation :id "1"
                       :status #fhir/code "preliminary"
                       :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

              (let [{:keys [status headers body]}
                    @(handler
                      {:path-params {:id "0" :type "Observation"}
                       :headers {"prefer" "handling=lenient"}
                       :params {"foo" "bar" "status" "preliminary"}})]

                (is (= 200 status))

                (testing "lists the handling preference as applied"
                  (is (= "handling=lenient" (get headers "Preference-Applied"))))

                (testing "the body contains a bundle"
                  (is (= :fhir/Bundle (:fhir/type body))))

                (testing "the bundle type is searchset"
                  (is (= #fhir/code "searchset" (:type body))))

                (testing "the total count is 1"
                  (is (= #fhir/unsignedInt 1 (:total body))))

                (testing "the bundle contains one entry"
                  (is (= 1 (count (:entry body)))))

                (testing "has a self link"
                  (is (= (str base-url context-path "/Patient/0/Observation?status=preliminary&_count=50")
                         (link-url body "self")))))))

          (testing "summary result"
            (with-handler [handler]
              [[[:put {:fhir/type :fhir/Patient :id "0"}]
                [:put {:fhir/type :fhir/Observation :id "0"
                       :status #fhir/code "final"
                       :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
                [:put {:fhir/type :fhir/Observation :id "1"
                       :status #fhir/code "preliminary"
                       :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

              (let [{:keys [status headers body]}
                    @(handler
                      {:path-params {:id "0" :type "Observation"}
                       :headers {"prefer" "handling=lenient"}
                       :params {"foo" "bar" "status" "preliminary" "_summary" "count"}})]

                (is (= 200 status))

                (testing "lists the handling preference as applied"
                  (is (= "handling=lenient" (get headers "Preference-Applied"))))

                (testing "the body contains a bundle"
                  (is (= :fhir/Bundle (:fhir/type body))))

                (testing "the bundle type is searchset"
                  (is (= #fhir/code "searchset" (:type body))))

                (testing "the total count is 1"
                  (is (= #fhir/unsignedInt 1 (:total body))))

                (testing "the bundle contains no entry"
                  (is (empty? (:entry body))))

                (testing "has a self link"
                  (is (= (str base-url context-path "/Patient/0/Observation?status=preliminary&_summary=count&_count=50")
                         (link-url body "self"))))))))))

    (testing "with default handling"
      (testing "returns results with a self link lacking the unknown search parameter"
        (testing "where the unknown search parameter is the only one"
          (testing "normal result"
            (with-handler [handler]
              [[[:put {:fhir/type :fhir/Patient :id "0"}]
                [:put {:fhir/type :fhir/Observation :id "0"
                       :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

              (doseq [headers [{} {"prefer" "handling=invalid"} {"prefer" "return=minimal"}]]
                (let [{:keys [status body] response-headers :headers}
                      @(handler
                        {:path-params {:id "0" :type "Observation"}
                         :headers headers
                         :params {"foo" "bar"}})]

                  (is (= 200 status))

                  (testing "lists no applied preference, because an invalid
                            handling preference counts as absent and searches
                            don't apply the return preference"
                    (is (nil? (get response-headers "Preference-Applied"))))

                  (testing "the body contains a bundle"
                    (is (= :fhir/Bundle (:fhir/type body))))

                  (testing "the bundle contains an id"
                    (is (string? (:id body))))

                  (testing "the bundle type is searchset"
                    (is (= #fhir/code "searchset" (:type body))))

                  (testing "the total count is 1"
                    (is (= #fhir/unsignedInt 1 (:total body))))

                  (testing "the bundle contains one entry"
                    (is (= 1 (count (:entry body)))))

                  (testing "has a self link"
                    (is (= (str base-url context-path "/Patient/0/Observation?_count=50")
                           (link-url body "self"))))))))

          (testing "summary result"
            (with-handler [handler]
              [[[:put {:fhir/type :fhir/Patient :id "0"}]
                [:put {:fhir/type :fhir/Observation :id "0"
                       :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

              (let [{:keys [status body]}
                    @(handler
                      {:path-params {:id "0" :type "Observation"}
                       :params {"foo" "bar" "_summary" "count"}})]

                (is (= 200 status))

                (testing "the body contains a bundle"
                  (is (= :fhir/Bundle (:fhir/type body))))

                (testing "the bundle contains an id"
                  (is (string? (:id body))))

                (testing "the bundle type is searchset"
                  (is (= #fhir/code "searchset" (:type body))))

                (testing "the total count is 1"
                  (is (= #fhir/unsignedInt 1 (:total body))))

                (testing "the bundle contains no entry"
                  (is (empty? (:entry body))))

                (testing "has a self link"
                  (is (= (str base-url context-path "/Patient/0/Observation?_summary=count&_count=50")
                         (link-url body "self"))))))))

        (testing "with another search parameter"
          (testing "normal result"
            (with-handler [handler]
              [[[:put {:fhir/type :fhir/Patient :id "0"}]
                [:put {:fhir/type :fhir/Observation :id "0"
                       :status #fhir/code "final"
                       :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
                [:put {:fhir/type :fhir/Observation :id "1"
                       :status #fhir/code "preliminary"
                       :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

              (let [{:keys [status body]}
                    @(handler
                      {:path-params {:id "0" :type "Observation"}
                       :params {"foo" "bar" "status" "preliminary"}})]

                (is (= 200 status))

                (testing "the body contains a bundle"
                  (is (= :fhir/Bundle (:fhir/type body))))

                (testing "the bundle type is searchset"
                  (is (= #fhir/code "searchset" (:type body))))

                (testing "the total count is 1"
                  (is (= #fhir/unsignedInt 1 (:total body))))

                (testing "the bundle contains one entry"
                  (is (= 1 (count (:entry body)))))

                (testing "has a self link"
                  (is (= (str base-url context-path "/Patient/0/Observation?status=preliminary&_count=50")
                         (link-url body "self")))))))

          (testing "summary result"
            (with-handler [handler]
              [[[:put {:fhir/type :fhir/Patient :id "0"}]
                [:put {:fhir/type :fhir/Observation :id "0"
                       :status #fhir/code "final"
                       :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
                [:put {:fhir/type :fhir/Observation :id "1"
                       :status #fhir/code "preliminary"
                       :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

              (let [{:keys [status body]}
                    @(handler
                      {:path-params {:id "0" :type "Observation"}
                       :params {"foo" "bar" "status" "preliminary" "_summary" "count"}})]

                (is (= 200 status))

                (testing "the body contains a bundle"
                  (is (= :fhir/Bundle (:fhir/type body))))

                (testing "the bundle type is searchset"
                  (is (= #fhir/code "searchset" (:type body))))

                (testing "the total count is 1"
                  (is (= #fhir/unsignedInt 1 (:total body))))

                (testing "the bundle contains no entry"
                  (is (empty? (:entry body))))

                (testing "has a self link"
                  (is (= (str base-url context-path "/Patient/0/Observation?status=preliminary&_summary=count&_count=50")
                         (link-url body "self")))))))))))

  (testing "Returns an empty Bundle on Non-Existing Compartment"
    (with-handler [handler]
      (let [{:keys [status body]}
            @(handler
              {:path-params {:id "0" :type "Observation"}})]

        (is (= 200 status))

        (given body
          :fhir/type := :fhir/Bundle
          :type := #fhir/code "searchset"
          :total := #fhir/unsignedInt 0))))

  (testing "Returns an error on Invalid Compartment"
    (with-handler [handler]
      (let [{:keys [status body]}
            @(handler
              {::reitit/match (match-of "Foo" "0")
               :path-params {:id "0" :type "Observation"}})]

        (is (= 422 status))

        (given body
          :fhir/type := :fhir/OperationOutcome
          [:issue 0 :severity] := #fhir/code "error"
          [:issue 0 :code] := #fhir/code "not-supported"
          [:issue 0 :diagnostics] := #fhir/string "Unsupported `Foo` compartment query of type `Observation`."))))

  (testing "Returns an error on Unsupported _sort search param"
    (with-handler [handler]
      (let [{:keys [status body]}
            @(handler
              {:path-params {:id "0" :type "Observation"}
               :params {"_sort" "_id"}})]

        (is (= 422 status))

        (given body
          :fhir/type := :fhir/OperationOutcome
          [:issue 0 :severity] := #fhir/code "error"
          [:issue 0 :code] := #fhir/code "not-supported"
          [:issue 0 :diagnostics] := #fhir/string "Sorting is unsupported in compartment queries."))))

  (testing "with two Observations"
    (with-handler [handler _ page-id-cipher]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :status #fhir/code "final"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:put {:fhir/type :fhir/Observation :id "1"
               :status #fhir/code "preliminary"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

      (let [request {:path-params {:id "0" :type "Observation"}}]

        (testing "with _summary=count"
          (let [{:keys [status body]}
                @(handler (assoc-in request [:params "_summary"] "count"))]

            (is (= 200 status))

            (testing "the body contains a bundle"
              (is (= :fhir/Bundle (:fhir/type body))))

            (testing "the bundle type is searchset"
              (is (= #fhir/code "searchset" (:type body))))

            (testing "the total count is 2"
              (is (= #fhir/unsignedInt 2 (:total body))))

            (testing "the bundle contains no entry"
              (is (empty? (:entry body))))))

        (testing "with _summary=count and status=final"
          (let [{:keys [status body]}
                @(handler (-> (assoc-in request [:params "_summary"] "count")
                              (assoc-in [:params "status"] "final")))]

            (is (= 200 status))

            (testing "the body contains a bundle"
              (is (= :fhir/Bundle (:fhir/type body))))

            (testing "the bundle type is searchset"
              (is (= #fhir/code "searchset" (:type body))))

            (testing "the total count is 1"
              (is (= #fhir/unsignedInt 1 (:total body))))

            (testing "the bundle contains no entry"
              (is (empty? (:entry body))))))

        (testing "with _summary=false"
          (doseq [handling ["strict" "lenient"]]
            (let [{:keys [status headers body]}
                  @(handler (-> (assoc-in request [:params "_summary"] "false")
                                (assoc-in [:headers "prefer"] (str "handling=" handling))))]

              (is (= 200 status))

              (testing "lists the handling preference as applied"
                (is (= (str "handling=" handling) (get headers "Preference-Applied"))))

              (testing "the body contains a bundle"
                (is (= :fhir/Bundle (:fhir/type body))))

              (testing "the bundle type is searchset"
                (is (= #fhir/code "searchset" (:type body))))

              (testing "the total count is 2"
                (is (= #fhir/unsignedInt 2 (:total body))))

              (testing "has a self link lacking _summary"
                (is (= (str base-url context-path "/Patient/0/Observation?_count=50")
                       (link-url body "self"))))

              (testing "the bundle contains two entries"
                (is (= 2 (count (:entry body))))))))

        (testing "with status=final"
          (doseq [handling ["strict" "lenient"]]
            (let [{:keys [status headers body]}
                  @(handler (-> (assoc-in request [:params "status"] "final")
                                (assoc-in [:headers "prefer"] (str "handling=" handling))))]

              (is (= 200 status))

              (testing "lists the handling preference as applied"
                (is (= (str "handling=" handling) (get headers "Preference-Applied"))))

              (testing "the body contains a bundle"
                (is (= :fhir/Bundle (:fhir/type body))))

              (testing "the bundle type is searchset"
                (is (= #fhir/code "searchset" (:type body))))

              (testing "the total count is 1"
                (is (= #fhir/unsignedInt 1 (:total body))))

              (testing "has a self link"
                (is (= (str base-url context-path "/Patient/0/Observation?status=final&_count=50")
                       (link-url body "self"))))

              (testing "the bundle contains two entries"
                (is (= 1 (count (:entry body)))))

              (testing "the first entry"
                (given (-> body :entry first)
                  [:fullUrl :value] := (str base-url context-path "/Observation/0")
                  [:resource :fhir/type] := :fhir/Observation
                  [:resource :id] := "0")))))

        (testing "with no query param"
          (let [{:keys [status body]} @(handler request)]

            (is (= 200 status))

            (testing "the body contains a bundle"
              (is (= :fhir/Bundle (:fhir/type body))))

            (testing "the bundle type is searchset"
              (is (= #fhir/code "searchset" (:type body))))

            (testing "the total count is 2"
              (is (= #fhir/unsignedInt 2 (:total body))))

            (testing "has a self link"
              (is (= (str base-url context-path "/Patient/0/Observation?_count=50")
                     (link-url body "self"))))

            (testing "the bundle contains two entries"
              (is (= 2 (count (:entry body)))))

            (testing "the first entry"
              (given (-> body :entry first)
                [:fullUrl :value] := (str base-url context-path "/Observation/0")
                [:resource :fhir/type] := :fhir/Observation
                [:resource :id] := "0"))

            (testing "the second entry"
              (given (-> body :entry second)
                [:fullUrl :value] := (str base-url context-path "/Observation/1")
                [:resource :fhir/type] := :fhir/Observation
                [:resource :id] := "1"))))

        (testing "with _count=1"
          (let [{:keys [status body]}
                @(handler (assoc-in request [:params "_count"] "1"))]

            (is (= 200 status))

            (testing "the body contains a bundle"
              (is (= :fhir/Bundle (:fhir/type body))))

            (testing "the bundle type is searchset"
              (is (= #fhir/code "searchset" (:type body))))

            (testing "the total count is 2"
              (is (= #fhir/unsignedInt 2 (:total body))))

            (testing "has a self link"
              (is (= (str base-url context-path "/Patient/0/Observation?_count=1")
                     (link-url body "self"))))

            (testing "has a next link"
              (is (= (page-url page-id-cipher "Observation" {"_count" "1" "__t" "1" "__page-offset" "1"})
                     (link-url body "next"))))

            (testing "the bundle contains one entry"
              (is (= 1 (count (:entry body)))))

            (testing "the entry"
              (given (-> body :entry first)
                [:fullUrl :value] := (str base-url context-path "/Observation/0")
                [:resource :fhir/type] := :fhir/Observation
                [:resource :id] := "0")))

          (testing "following the next link"
            (let [{:keys [status body]}
                  @(handler
                    {::reitit/match (page-match-of "Patient" "0")
                     :path-params (page-path-params page-id-cipher {"_count" "1" "__t" "1" "__page-offset" "1"})})]

              (is (= 200 status))

              (testing "the total count is 2"
                (is (= #fhir/unsignedInt 2 (:total body))))

              (testing "has a self link"
                (is (= (str base-url context-path "/Patient/0/Observation?_count=1")
                       (link-url body "self"))))

              (testing "has no next link"
                (is (nil? (link-url body "next"))))

              (testing "the bundle contains one entry"
                (is (= 1 (count (:entry body)))))

              (testing "the entry"
                (given (-> body :entry first)
                  [:fullUrl :value] := (str base-url context-path "/Observation/1")
                  [:resource :fhir/type] := :fhir/Observation
                  [:resource :id] := "1")))))

        (testing "missing resource contents"
          (with-redefs [rc/multi-get (fn [_ _] (ac/completed-future {}))]
            (let [{:keys [status body]} @(handler request)]

              (is (= 500 status))

              (given body
                :fhir/type := :fhir/OperationOutcome
                [:issue 0 :severity] := #fhir/code "error"
                [:issue 0 :code] := #fhir/code "incomplete"
                [:issue 0 :diagnostics] := #fhir/string "The resource content of `Observation/0` with hash `07F3F62AAE35B3BEF8F1AAA7B4BA3DE6055541BF073A65DFF32B512A460D6D1E` was not found."))))))))

(deftest handler-execute-query-anomaly-test
  (testing "an anomaly returned by d/execute-compartment-query is propagated as an error response"
    (testing "without clauses"
      (testing "normal result"
        (with-redefs [d/execute-compartment-query (fn [& _] (ba/fault "msg-141655"))]
          (with-handler [handler]
            [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

            (let [{:keys [status body]}
                  @(handler {:path-params {:id "0" :type "Observation"}})]

              (is (= 500 status))

              (given body
                :fhir/type := :fhir/OperationOutcome
                [:issue 0 :severity] := #fhir/code "error"
                [:issue 0 :diagnostics] := #fhir/string "msg-141655")))))

      (testing "summary result"
        (with-redefs [d/execute-compartment-query (fn [& _] (ba/fault "msg-141802"))]
          (with-handler [handler]
            [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

            (let [{:keys [status body]}
                  @(handler {:path-params {:id "0" :type "Observation"}
                             :params {"_summary" "count"}})]

              (is (= 500 status))

              (given body
                :fhir/type := :fhir/OperationOutcome
                [:issue 0 :severity] := #fhir/code "error"
                [:issue 0 :diagnostics] := #fhir/string "msg-141802"))))))

    (testing "with clauses and strict handling"
      (testing "normal result"
        (with-redefs [d/execute-compartment-query (fn [& _] (ba/fault "msg-095512"))]
          (with-handler [handler]
            [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

            (let [{:keys [status body]}
                  @(handler {:path-params {:id "0" :type "Observation"}
                             :headers {"prefer" "handling=strict"}
                             :params {"status" "final"}})]

              (is (= 500 status))

              (given body
                :fhir/type := :fhir/OperationOutcome
                [:issue 0 :severity] := #fhir/code "error"
                [:issue 0 :diagnostics] := #fhir/string "msg-095512")))))

      (testing "summary result"
        (with-redefs [d/execute-compartment-query (fn [& _] (ba/fault "msg-095548"))]
          (with-handler [handler]
            [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

            (let [{:keys [status body]}
                  @(handler {:path-params {:id "0" :type "Observation"}
                             :headers {"prefer" "handling=strict"}
                             :params {"status" "final" "_summary" "count"}})]

              (is (= 500 status))

              (given body
                :fhir/type := :fhir/OperationOutcome
                [:issue 0 :severity] := #fhir/code "error"
                [:issue 0 :diagnostics] := #fhir/string "msg-095548"))))))

    (testing "with clauses and lenient handling"
      (testing "normal result"
        (with-redefs [d/execute-compartment-query (fn [& _] (ba/fault "msg-100015"))]
          (with-handler [handler]
            [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

            (let [{:keys [status body]}
                  @(handler {:path-params {:id "0" :type "Observation"}
                             :headers {"prefer" "handling=lenient"}
                             :params {"status" "final"}})]

              (is (= 500 status))

              (given body
                :fhir/type := :fhir/OperationOutcome
                [:issue 0 :severity] := #fhir/code "error"
                [:issue 0 :diagnostics] := #fhir/string "msg-100015")))))

      (testing "summary result"
        (with-redefs [d/execute-compartment-query (fn [& _] (ba/fault "msg-100043"))]
          (with-handler [handler]
            [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

            (let [{:keys [status body]}
                  @(handler {:path-params {:id "0" :type "Observation"}
                             :headers {"prefer" "handling=lenient"}
                             :params {"status" "final" "_summary" "count"}})]

              (is (= 500 status))

              (given body
                :fhir/type := :fhir/OperationOutcome
                [:issue 0 :severity] := #fhir/code "error"
                [:issue 0 :diagnostics] := #fhir/string "msg-100043"))))))))

(deftest handler-value-set-test
  (testing "all pages keep the value set in their self link"
    (with-handler [handler]
      [[[:put icd-10-gm-code-system]
        [:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
               :code (icd-10-gm-concept "C71")}]
        [:put {:fhir/type :fhir/Observation :id "1"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
               :code (icd-10-gm-concept "C69-C72")}]
        [:put {:fhir/type :fhir/Observation :id "2"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
               :code (icd-10-gm-concept "C73")}]]]

      (let [self-link (str base-url context-path "/Patient/0/Observation?code%3Ain="
                           (codec/url-encode icd-10-gm-c69-c72-vcl) "&_count=1")
            {:keys [status body]}
            @(handler
              {:path-params {:id "0" :type "Observation"}
               :params {"code:in" icd-10-gm-c69-c72-vcl "_count" "1"}})]

        (is (= 200 status))

        (testing "the first page"
          (given body
            :total := #fhir/unsignedInt 2
            [:entry count] := 1
            [:entry 0 :resource :id] := "0")

          (is (= self-link (link-url body "self"))))

        (testing "the second page"
          (let [{:keys [status body]}
                @(handler
                  {::reitit/match (page-match-of "Patient" "0")
                   :path-params {:id "0" :type "Observation"
                                 :page-id (last (str/split (link-url body "next") #"/"))}})]

            (is (= 200 status))

            (given body
              [:entry count] := 1
              [:entry 0 :resource :id] := "1")

            (is (= self-link (link-url body "self"))))))))

  (testing "empty value set"
    (doseq [params [{"code:in" icd-10-gm-empty-vcl}
                    {"code:in" icd-10-gm-empty-vcl "_summary" "count"}]]
      (with-handler [handler]
        [[[:put icd-10-gm-code-system]
          [:put {:fhir/type :fhir/Patient :id "0"}]
          [:put {:fhir/type :fhir/Observation :id "0"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
                 :code (icd-10-gm-concept "C73")}]]]

        (let [{:keys [status body]}
              @(handler
                {:path-params {:id "0" :type "Observation"}
                 :params params})]

          (is (= 200 status))

          (given body
            :fhir/type := :fhir/Bundle
            :total := #fhir/unsignedInt 0
            :entry := nil))))))
