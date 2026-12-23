(ns blaze.interaction.search-type-test
  "Specifications relevant for the FHIR search interaction:

  https://www.hl7.org/fhir/http.html#search"
  (:require
   [blaze.anomaly :as ba]
   [blaze.async.comp :as ac]
   [blaze.db.api :as d]
   [blaze.db.api-stub :as api-stub :refer [with-system-data]]
   [blaze.db.query.plan.spec]
   [blaze.db.resource-cache :as rc]
   [blaze.fhir.spec.type :as type]
   [blaze.fhir.test-util :refer [link-url]]
   [blaze.interaction.search-type]
   [blaze.interaction.search.include :as search-include]
   [blaze.interaction.search.nav-spec]
   [blaze.interaction.search.page-spec]
   [blaze.interaction.search.params-spec]
   [blaze.interaction.search.util :as search-util]
   [blaze.interaction.search.util-spec]
   [blaze.interaction.test-util :refer [coding v3-ObservationValue wrap-error]]
   [blaze.job-scheduler-spec]
   [blaze.metrics.spec]
   [blaze.middleware.fhir.db :as db]
   [blaze.middleware.fhir.db-spec]
   [blaze.middleware.fhir.page-id :as page-id]
   [blaze.middleware.fhir.page-id-spec]
   [blaze.module-spec]
   [blaze.module.test-util :refer [given-failed-system with-system]]
   [blaze.page-id-cipher.spec]
   [blaze.page-id-cipher.test-util]
   [blaze.page-store-spec]
   [blaze.page-store.hash :as page-store-hash]
   [blaze.page-store.local]
   [blaze.page-store.spec]
   [blaze.spec]
   [blaze.test-util :as tu]
   [clojure.spec.alpha :as s]
   [clojure.spec.test.alpha :as st]
   [clojure.string :as str]
   [clojure.test :as test :refer [deftest is testing]]
   [integrant.core :as ig]
   [juxt.iota :refer [given]]
   [reitit.core :as reitit]
   [ring.util.codec :as codec]
   [taoensso.timbre :as log]))

(set! *warn-on-reflection* true)
(st/instrument)
(log/set-min-level! :trace)
(tu/set-default-locale-english!)                            ; important for the thousands separator in 10,000

(test/use-fixtures :each tu/fixture)

(def base-url "base-url-113047")
(def context-path "/context-path-173858")

(def router
  (reitit/router
   [["/Patient" {:name :Patient/type}]
    ["/Patient/__page/{page-id}" {:name :Patient/page}]
    ["/MeasureReport" {:name :MeasureReport/type}]
    ["/MeasureReport/__page/{page-id}" {:name :MeasureReport/page}]
    ["/Library" {:name :Library/type}]
    ["/Library/__page/{page-id}" {:name :Library/page}]
    ["/List" {:name :List/type}]
    ["/List/__page/{page-id}" {:name :List/page}]
    ["/Location" {:name :Location/type}]
    ["/Condition" {:name :Condition/type}]
    ["/Condition/__page/{page-id}" {:name :Condition/page}]
    ["/Observation" {:name :Observation/type}]
    ["/Observation/__page/{page-id}" {:name :Observation/page}]
    ["/MedicationStatement" {:name :MedicationStatement/type}]
    ["/MedicationStatement/__page/{page-id}" {:name :MedicationStatement/page}]
    ["/Medication" {:name :Medication/type}]
    ["/Organization" {:name :Organization/type}]
    ["/Encounter" {:name :Encounter/type}]
    ["/Encounter/__page/{page-id}" {:name :Encounter/page}]
    ["/Practitioner" {:name :Practitioner/type}]
    ["/PractitionerRole" {:name :PractitionerRole/type}]
    ["/Procedure" {:name :Procedure/type}]
    ["/Procedure/__page/{page-id}" {:name :Procedure/page}]]
   {:syntax :bracket
    :path context-path}))

(defn match-of [type]
  (reitit/map->Match
   {:data
    {:name (keyword type "type")
     :fhir.resource/type type}
    :path (str context-path "/" type)}))

(defn page-match-of [type]
  (reitit/map->Match
   {:data
    {:name (keyword type "page")
     :fhir.resource/type type}
    :path (str context-path "/" type)}))

(def patient-search-match
  (reitit/map->Match
   {:data
    {:name :Patient/search
     :fhir.resource/type "Patient"}
    :path (str context-path "/Patient")}))

(def patient-page-match
  (page-match-of "Patient"))

(def ^:private config
  (assoc
   api-stub/mem-node-config
   :blaze.interaction/search-type
   {:value-set-expander (ig/ref :blaze/value-set-expander)
    ::search-util/link (ig/ref ::search-util/link)
    :clock (ig/ref :blaze.test/fixed-clock)
    :rng-fn (ig/ref :blaze.test/fixed-rng-fn)
    :page-store (ig/ref :blaze.page-store/local)
    :page-id-cipher (ig/ref :blaze.test/page-id-cipher)
    :context-path context-path}

   :blaze/job-scheduler
   {:node (ig/ref :blaze.db/node)
    :clock (ig/ref :blaze.test/fixed-clock)
    :rng-fn (ig/ref :blaze.test/fixed-rng-fn)}

   ::search-util/link {:fhir/version "4.0.1"}
   :blaze.page-store/local {}
   :blaze.test/fixed-rng {}
   :blaze.test/page-id-cipher {}))

(def ^:private non-referential-integrity-config
  (assoc-in config [:blaze.db/node :enforce-referential-integrity] false))

(deftest init-test
  (testing "nil config"
    (given-failed-system {:blaze.interaction/search-type nil}
      :key := :blaze.interaction/search-type
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `map?))

  (testing "missing config"
    (given-failed-system {:blaze.interaction/search-type {}}
      :key := :blaze.interaction/search-type
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `(fn ~'[%] (contains? ~'% ::search-util/link))
      [:cause-data ::s/problems 1 :pred] := `(fn ~'[%] (contains? ~'% :clock))
      [:cause-data ::s/problems 2 :pred] := `(fn ~'[%] (contains? ~'% :rng-fn))
      [:cause-data ::s/problems 3 :pred] := `(fn ~'[%] (contains? ~'% :page-store))
      [:cause-data ::s/problems 4 :pred] := `(fn ~'[%] (contains? ~'% :page-id-cipher))
      [:cause-data ::s/problems 5 :pred] := `(fn ~'[%] (contains? ~'% :value-set-expander))))

  (testing "missing clock"
    (given-failed-system (update config :blaze.interaction/search-type dissoc :clock)
      :key := :blaze.interaction/search-type
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `(fn ~'[%] (contains? ~'% :clock))))

  (testing "missing rng-fn"
    (given-failed-system (update config :blaze.interaction/search-type dissoc :rng-fn)
      :key := :blaze.interaction/search-type
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `(fn ~'[%] (contains? ~'% :rng-fn))))

  (testing "missing page-store"
    (given-failed-system (update config :blaze.interaction/search-type dissoc :page-store)
      :key := :blaze.interaction/search-type
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `(fn ~'[%] (contains? ~'% :page-store))))

  (testing "missing page-id-cipher"
    (given-failed-system (update config :blaze.interaction/search-type dissoc :page-id-cipher)
      :key := :blaze.interaction/search-type
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `(fn ~'[%] (contains? ~'% :page-id-cipher))))

  (testing "missing value-set-expander"
    (given-failed-system (update config :blaze.interaction/search-type dissoc :value-set-expander)
      :key := :blaze.interaction/search-type
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `(fn ~'[%] (contains? ~'% :value-set-expander))))

  (testing "invalid link function"
    (given-failed-system (assoc-in config [:blaze.interaction/search-type ::search-util/link] ::invalid)
      :key := :blaze.interaction/search-type
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :via] := [::search-util/link]
      [:cause-data ::s/problems 0 :val] := ::invalid))

  (testing "invalid clock"
    (given-failed-system (assoc-in config [:blaze.interaction/search-type :clock] ::invalid)
      :key := :blaze.interaction/search-type
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :via] := [:blaze/clock]
      [:cause-data ::s/problems 0 :val] := ::invalid))

  (testing "invalid rng-fn"
    (given-failed-system (assoc-in config [:blaze.interaction/search-type :rng-fn] ::invalid)
      :key := :blaze.interaction/search-type
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :via] := [:blaze/rng-fn]
      [:cause-data ::s/problems 0 :val] := ::invalid))

  (testing "invalid page-store"
    (given-failed-system (assoc-in config [:blaze.interaction/search-type :page-store] ::invalid)
      :key := :blaze.interaction/search-type
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :via] := [:blaze/page-store]
      [:cause-data ::s/problems 0 :val] := ::invalid))

  (testing "invalid page-id-cipher"
    (given-failed-system (assoc-in config [:blaze.interaction/search-type :page-id-cipher] ::invalid)
      :key := :blaze.interaction/search-type
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :via] := [:blaze/page-id-cipher]
      [:cause-data ::s/problems 0 :val] := ::invalid))

  (testing "invalid value-set-expander"
    (given-failed-system (assoc-in config [:blaze.interaction/search-type :value-set-expander] ::invalid)
      :key := :blaze.interaction/search-type
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :via] := [:blaze/value-set-expander]
      [:cause-data ::s/problems 0 :val] := ::invalid))

  (testing "invalid context-path"
    (given-failed-system (assoc-in config [:blaze.interaction/search-type :context-path] ::invalid)
      :key := :blaze.interaction/search-type
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :via] := [:blaze/context-path]
      [:cause-data ::s/problems 0 :val] := ::invalid)))

(deftest search-duration-seconds-collector-init-test
  (with-system [{collector :blaze.interaction.search-type/search-duration-seconds}
                {:blaze.interaction.search-type/search-duration-seconds nil}]
    (is (s/valid? :blaze.metrics/collector collector))))

(defn- wrap-defaults [handler]
  (fn [{::reitit/keys [match] :as request}]
    (handler
     (cond-> (assoc request
                    :blaze/base-url base-url
                    ::reitit/router router)
       (nil? match)
       (assoc ::reitit/match (match-of "Patient"))))))

(defn- wrap-db [handler node page-id-cipher]
  (fn [{::reitit/keys [match] :as request}]
    (if (= "page" (some-> match :data :name name))
      ((page-id/wrap-decrypt-page-id
        (db/wrap-snapshot-db handler node)
        page-id-cipher)
       request)
      ((db/wrap-db handler node) request))))

(defn- wrap-job-scheduler [handler job-scheduler]
  (fn [request]
    (handler (assoc request :blaze/job-scheduler job-scheduler))))

(defmacro with-handler [[handler-binding & [node-binding page-id-cipher-binding]] & more]
  (let [[txs body] (api-stub/extract-txs-body more)]
    `(with-system-data [{node# :blaze.db/node
                         page-id-cipher# :blaze.test/page-id-cipher
                         job-scheduler# :blaze/job-scheduler
                         handler# :blaze.interaction/search-type} config]
       ~txs
       (let [~handler-binding (-> handler# wrap-defaults (wrap-db node# page-id-cipher#)
                                  (wrap-job-scheduler job-scheduler#)
                                  wrap-error)
             ~(or node-binding '_) node#
             ~(or page-id-cipher-binding '_) page-id-cipher#]
         ~@body))))

(defmacro with-handler-non-ref [[handler-binding & [page-id-cipher-binding]] & more]
  (let [[txs body] (api-stub/extract-txs-body more)]
    `(with-system-data [{node# :blaze.db/node
                         page-id-cipher# :blaze.test/page-id-cipher
                         job-scheduler# :blaze/job-scheduler
                         handler# :blaze.interaction/search-type} non-referential-integrity-config]
       ~txs
       (let [~handler-binding (-> handler# wrap-defaults (wrap-db node# page-id-cipher#)
                                  (wrap-job-scheduler job-scheduler#)
                                  wrap-error)
             ~(or page-id-cipher-binding '_) page-id-cipher#]
         ~@body))))

(defn- page-url [page-id-cipher type query-params]
  (str base-url context-path "/" type "/__page/" (page-id/encrypt page-id-cipher query-params)))

(defn- page-path-params [page-id-cipher params]
  {:page-id (page-id/encrypt page-id-cipher params)})

(defn- sorted-includes
  "Extracts and sorts included resource from the entries."
  {:arglists '([body])}
  [{:keys [entry]}]
  (->> (filter (comp #{#fhir/code "include"} :mode :search) entry)
       (sort-by (comp :fhir/type :resource))))

(def ^:private ^:const location-distance-url
  "http://hl7.org/fhir/StructureDefinition/location-distance")

(defn- location-distance [extensions]
  (some #(when (= location-distance-url (:url %)) %) extensions))

(deftest handler-unknown-search-parameter-test
  (testing "with strict handling"
    (testing "returns error"
      (with-handler [handler]
        (testing "normal result"
          (let [{:keys [status headers body]}
                @(handler
                  {:headers {"prefer" "handling=strict"}
                   :params {"foo" "bar"}})]

            (is (= 400 status))

            (testing "lists no applied preference"
              (is (nil? (get headers "Preference-Applied"))))

            (given body
              :fhir/type := :fhir/OperationOutcome
              [:issue 0 :severity] := #fhir/code "error"
              [:issue 0 :code] := #fhir/code "not-found"
              [:issue 0 :diagnostics] := #fhir/string "The search-param with code `foo` and type `Patient` was not found.")))

        (testing "summary result"
          (let [{:keys [status headers body]}
                @(handler
                  {:headers {"prefer" "handling=strict"}
                   :params {"foo" "bar" "_summary" "count"}})]

            (is (= 400 status))

            (testing "lists no applied preference"
              (is (nil? (get headers "Preference-Applied"))))

            (given body
              :fhir/type := :fhir/OperationOutcome
              [:issue 0 :severity] := #fhir/code "error"
              [:issue 0 :code] := #fhir/code "not-found"
              [:issue 0 :diagnostics] := #fhir/string "The search-param with code `foo` and type `Patient` was not found."))))))

  (testing "with lenient handling"
    (testing "returns results with a self link lacking the unknown search parameter"
      (testing "where the unknown search parameter is the only one"
        (with-handler [handler]
          [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

          (testing "normal result"
            (let [{:keys [status headers body]}
                  @(handler
                    {:headers {"prefer" "handling=lenient"}
                     :params {"foo" "bar"}})]

              (is (= 200 status))

              (testing "lists the handling preference as applied"
                (is (= "handling=lenient" (get headers "Preference-Applied"))))

              (testing "the body contains a bundle"
                (is (= :fhir/Bundle (:fhir/type body))))

              (testing "the bundle id is an LUID"
                (is (= "AAAAAAAAAAAAAAAA" (:id body))))

              (testing "the bundle type is searchset"
                (is (= #fhir/code "searchset" (:type body))))

              (testing "the total count is 1"
                (is (= #fhir/unsignedInt 1 (:total body))))

              (testing "the bundle contains one entry"
                (is (= 1 (count (:entry body)))))

              (testing "has a self link"
                (is (= (str base-url context-path "/Patient?_count=50")
                       (link-url body "self"))))))

          (testing "summary result"
            (doseq [prefer ["handling=lenient" "handling=lenient,respond-async"]]
              (let [{:keys [status headers body]}
                    @(handler
                      {:headers {"prefer" prefer}
                       :params {"foo" "bar" "_summary" "count"}})]

                (is (= 200 status))

                (testing "lists only the handling preference as applied,
                          because the response is synchronous"
                  (is (= "handling=lenient" (get headers "Preference-Applied"))))

                (testing "the body contains a bundle"
                  (is (= :fhir/Bundle (:fhir/type body))))

                (testing "the bundle id is an LUID"
                  (is (= "AAAAAAAAAAAAAAAA" (:id body))))

                (testing "the bundle type is searchset"
                  (is (= #fhir/code "searchset" (:type body))))

                (testing "the total count is 1"
                  (is (= #fhir/unsignedInt 1 (:total body))))

                (testing "the bundle contains no entry"
                  (is (empty? (:entry body))))

                (testing "has a self link"
                  (is (= (str base-url context-path "/Patient?_summary=count&_count=50")
                         (link-url body "self")))))))))

      (testing "with another search parameter"
        (with-handler [handler]
          [[[:put {:fhir/type :fhir/Patient :id "0"}]
            [:put {:fhir/type :fhir/Patient :id "1"
                   :active #fhir/boolean true}]]]

          (testing "normal result"
            (let [{:keys [status headers body]}
                  @(handler
                    {:headers {"prefer" "handling=lenient"}
                     :params {"foo" "bar" "active" "true"}})]

              (is (= 200 status))

              (testing "lists the handling preference as applied"
                (is (= "handling=lenient" (get headers "Preference-Applied"))))

              (testing "the body contains a bundle"
                (is (= :fhir/Bundle (:fhir/type body))))

              (testing "the bundle id is an LUID"
                (is (= "AAAAAAAAAAAAAAAA" (:id body))))

              (testing "the bundle type is searchset"
                (is (= #fhir/code "searchset" (:type body))))

              (testing "the total count is 1"
                (is (= #fhir/unsignedInt 1 (:total body))))

              (testing "the bundle contains one entry"
                (is (= 1 (count (:entry body)))))

              (testing "has a self link"
                (is (= (str base-url context-path "/Patient?active=true&_count=50")
                       (link-url body "self"))))))

          (testing "summary result"
            (let [{:keys [status headers body]}
                  @(handler
                    {:headers {"prefer" "handling=lenient"}
                     :params {"foo" "bar" "active" "true" "_summary" "count"}})]

              (is (= 200 status))

              (testing "lists the handling preference as applied"
                (is (= "handling=lenient" (get headers "Preference-Applied"))))

              (testing "the body contains a bundle"
                (is (= :fhir/Bundle (:fhir/type body))))

              (testing "the bundle id is an LUID"
                (is (= "AAAAAAAAAAAAAAAA" (:id body))))

              (testing "the bundle type is searchset"
                (is (= #fhir/code "searchset" (:type body))))

              (testing "the total count is 1"
                (is (= #fhir/unsignedInt 1 (:total body))))

              (testing "the bundle contains no entry"
                (is (empty? (:entry body))))

              (testing "has a self link"
                (is (= (str base-url context-path "/Patient?active=true&_summary=count&_count=50")
                       (link-url body "self")))))

            (testing "with async response"
              (let [{:keys [status headers]}
                    @(handler
                      {:request-method :get
                       :headers {"prefer" "handling=lenient,respond-async"}
                       :uri (str context-path "/Patient")
                       :query-string "foo=bar&active=true&_summary=count"
                       :params {"foo" "bar" "active" "true" "_summary" "count"}})]

                (is (= 202 status))

                (testing "lists the respond-async and handling preferences as applied"
                  (is (= "respond-async, handling=lenient" (get headers "Preference-Applied"))))

                (testing "the Content-Location header contains the status endpoint URL"
                  (is (= (get headers "Content-Location")
                         (str base-url context-path "/__async-status/AAAAAAAAAAAAAAAA")))))))))))
  (testing "with default handling"
    (testing "returns results with a self link lacking the unknown search parameter"
      (testing "where the unknown search parameter is the only one"
        (with-handler [handler]
          [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

          (testing "normal result"
            (doseq [headers [{} {"prefer" "handling=invalid"} {"prefer" "return=minimal"}]]
              (let [{:keys [status body] response-headers :headers}
                    @(handler
                      {:headers headers
                       :params {"foo" "bar"}})]

                (is (= 200 status))

                (testing "lists no applied preference, because an invalid
                          handling preference counts as absent and searches
                          don't apply the return preference"
                  (is (nil? (get response-headers "Preference-Applied"))))

                (testing "the body contains a bundle"
                  (is (= :fhir/Bundle (:fhir/type body))))

                (testing "the bundle id is an LUID"
                  (is (= "AAAAAAAAAAAAAAAA" (:id body))))

                (testing "the bundle type is searchset"
                  (is (= #fhir/code "searchset" (:type body))))

                (testing "the total count is 1"
                  (is (= #fhir/unsignedInt 1 (:total body))))

                (testing "the bundle contains one entry"
                  (is (= 1 (count (:entry body)))))

                (testing "has a self link"
                  (is (= (str base-url context-path "/Patient?_count=50")
                         (link-url body "self")))))))

          (testing "summary result"
            (doseq [prefer ["" "respond-async"]]
              (let [{:keys [status headers body]}
                    @(handler
                      {:headers {"prefer" prefer}
                       :params {"foo" "bar" "_summary" "count"}})]

                (is (= 200 status))

                (testing "lists no applied preference, because the response
                          is synchronous"
                  (is (nil? (get headers "Preference-Applied"))))

                (testing "the body contains a bundle"
                  (is (= :fhir/Bundle (:fhir/type body))))

                (testing "the bundle id is an LUID"
                  (is (= "AAAAAAAAAAAAAAAA" (:id body))))

                (testing "the bundle type is searchset"
                  (is (= #fhir/code "searchset" (:type body))))

                (testing "the total count is 1"
                  (is (= #fhir/unsignedInt 1 (:total body))))

                (testing "the bundle contains no entry"
                  (is (empty? (:entry body))))

                (testing "has a self link"
                  (is (= (str base-url context-path "/Patient?_summary=count&_count=50")
                         (link-url body "self")))))))))

      (testing "with another search parameter"
        (with-handler [handler]
          [[[:put {:fhir/type :fhir/Patient :id "0"}]
            [:put {:fhir/type :fhir/Patient :id "1"
                   :active #fhir/boolean true}]]]

          (testing "normal result"
            (let [{:keys [status body]}
                  @(handler
                    {:params {"foo" "bar" "active" "true"}})]

              (is (= 200 status))

              (testing "the body contains a bundle"
                (is (= :fhir/Bundle (:fhir/type body))))

              (testing "the bundle id is an LUID"
                (is (= "AAAAAAAAAAAAAAAA" (:id body))))

              (testing "the bundle type is searchset"
                (is (= #fhir/code "searchset" (:type body))))

              (testing "the total count is 1"
                (is (= #fhir/unsignedInt 1 (:total body))))

              (testing "the bundle contains one entry"
                (is (= 1 (count (:entry body)))))

              (testing "has a self link"
                (is (= (str base-url context-path "/Patient?active=true&_count=50")
                       (link-url body "self"))))))

          (testing "summary result"
            (let [{:keys [status body]}
                  @(handler
                    {:params {"foo" "bar" "active" "true" "_summary" "count"}})]

              (is (= 200 status))

              (testing "the body contains a bundle"
                (is (= :fhir/Bundle (:fhir/type body))))

              (testing "the bundle id is an LUID"
                (is (= "AAAAAAAAAAAAAAAA" (:id body))))

              (testing "the bundle type is searchset"
                (is (= #fhir/code "searchset" (:type body))))

              (testing "the total count is 1"
                (is (= #fhir/unsignedInt 1 (:total body))))

              (testing "the bundle contains no entry"
                (is (empty? (:entry body))))

              (testing "has a self link"
                (is (= (str base-url context-path "/Patient?active=true&_summary=count&_count=50")
                       (link-url body "self")))))

            (testing "with async response"
              (let [{:keys [status headers]}
                    @(handler
                      {:request-method :get
                       :headers {"prefer" "respond-async"}
                       :uri (str context-path "/Patient")
                       :query-string "foo=bar&active=true&_summary=count"
                       :params {"foo" "bar" "active" "true" "_summary" "count"}})]

                (is (= 202 status))

                (testing "lists the respond-async preference as applied"
                  (is (= "respond-async" (get headers "Preference-Applied"))))

                (testing "the Content-Location header contains the status endpoint URL"
                  (is (= (get headers "Content-Location")
                         (str base-url context-path "/__async-status/AAAAAAAAAAAAAAAA"))))))))))))

(deftest handler-unsupported-second-sort-parameter-test
  (testing "returns error"
    (with-handler [handler]
      (testing "normal result"
        (let [{:keys [status body]}
              @(handler
                {:params {"_sort" "a,b"}})]

          (is (= 422 status))

          (given body
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :code] := #fhir/code "not-supported"
            [:issue 0 :diagnostics] := #fhir/string "More than one sort parameter is unsupported.")))

      (testing "summary result"
        (let [{:keys [status body]}
              @(handler
                {:params {"_sort" "a,b" "_summary" "count"}})]

          (is (= 422 status))

          (given body
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :code] := #fhir/code "not-supported"
            [:issue 0 :diagnostics] := #fhir/string "More than one sort parameter is unsupported."))))))

(deftest handler-unsupported-summary-parameter-test
  (testing "with strict handling"
    (testing "returns error"
      (with-handler [handler]
        (doseq [summary ["text" "data" "counts"]]
          (let [{:keys [status body]}
                @(handler
                  {:headers {"prefer" "handling=strict"}
                   :params {"_summary" summary}})]

            (is (= 422 status))

            (given body
              :fhir/type := :fhir/OperationOutcome
              [:issue 0 :severity] := #fhir/code "error"
              [:issue 0 :code] := #fhir/code "not-supported"
              [:issue 0 :diagnostics] := (type/string (str "Unsupported _summary search param with value(s): " summary)))))))))

(deftest handler-invalid-date-time-test
  (testing "returns error"
    (with-handler [handler]
      (testing "normal result"
        (let [{:keys [status body]}
              @(handler
                {::reitit/match (match-of "Observation")
                 ;; the date is already URl decoded and so contains a space instead of a plus
                 :params {"date" "2021-12-09T00:00:00 01:00"}})]

          (is (= 400 status))

          (given body
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :code] := #fhir/code "invalid"
            [:issue 0 :diagnostics] := #fhir/string "Error in search parameter `date`: Invalid date-time value `2021-12-09T00:00:00 01:00`.")))

      (testing "summary result"
        (let [{:keys [status body]}
              @(handler
                {::reitit/match (match-of "Observation")
                 ;; the date is already URl decoded and so contains a space instead of a plus
                 :params {"date" "2021-12-09T00:00:00 01:00" "_summary" "count"}})]

          (is (= 400 status))

          (given body
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :code] := #fhir/code "invalid"
            [:issue 0 :diagnostics] := #fhir/string "Error in search parameter `date`: Invalid date-time value `2021-12-09T00:00:00 01:00`."))))))

(deftest handler-invalid-token-test
  (testing "returns error"
    (with-handler [handler _ page-id-cipher]
      (let [{:keys [status body]}
            @(handler
              {::reitit/match patient-page-match
               :path-params (page-path-params page-id-cipher {"__t" "0" "__token" "invalid-token-175424"})})]

        (is (= 422 status))

        (given body
          :fhir/type := :fhir/OperationOutcome
          [:issue 0 :severity] := #fhir/code "error"
          [:issue 0 :code] := #fhir/code "invalid"
          [:issue 0 :diagnostics] := #fhir/string "Invalid token `invalid-token-175424`.")))))

(deftest handler-missing-token-test
  (testing "returns error"
    (with-handler [handler _ page-id-cipher]
      (let [{:keys [status body]}
            @(handler
              {::reitit/match patient-page-match
               :path-params (page-path-params page-id-cipher {"__t" "0" "__token" (str/join (repeat 64 "A"))})})]

        (is (= 404 status))

        (given body
          :fhir/type := :fhir/OperationOutcome
          [:issue 0 :severity] := #fhir/code "error"
          [:issue 0 :code] := #fhir/code "not-found"
          [:issue 0 :diagnostics] := (type/string (format "Clauses of token `%s` not found." (str/join (repeat 64 "A")))))))))

(deftest handler-two-locations-test
  (with-handler [handler]
    [[[:put {:fhir/type :fhir/Location :id "0"
             :name #fhir/string "London"
             :position
             {:fhir/type :fhir.Location/position
              :latitude #fhir/decimal 51.50722M
              :longitude #fhir/decimal -0.12750M}}]
      [:put {:fhir/type :fhir/Location :id "1"
             :name #fhir/string "Leipzig"
             :position
             {:fhir/type :fhir.Location/position
              :latitude #fhir/decimal 51.3397M
              :longitude #fhir/decimal 12.3731M}}]]]

    (testing "Returns all existing resources of type"
      (doseq [[params headers] [[{} {}]
                                [{"_summary" "false"} {}]
                                [{"_summary" "false"} {"prefer" "handling=strict"}]]]
        (let [{:keys [status] {[first-entry second-entry] :entry :as body} :body}
              @(handler {::reitit/match (match-of "Location")
                         :headers headers
                         :params params})]

          (is (= 200 status))

          (testing "the body contains a bundle"
            (is (= :fhir/Bundle (:fhir/type body))))

          (testing "the bundle type is searchset"
            (is (= #fhir/code "searchset" (:type body))))

          (testing "the total count is 2"
            (is (= #fhir/unsignedInt 2 (:total body))))

          (testing "has a self link"
            (is (= (str base-url context-path "/Location?_count=50")
                   (link-url body "self"))))

          (testing "the bundle contains two entries"
            (is (= 2 (count (:entry body)))))

          (doseq [[id entry] [["0" first-entry] ["1" second-entry]]]
            (testing "the entry has the right fullUrl"
              (is (= (str base-url context-path "/Location/" id)
                     (-> entry :fullUrl :value))))

            (testing "the entry has the right resource"
              (given (:resource entry)
                :fhir/type := :fhir/Location
                :id := id
                [:meta :versionId] := #fhir/id "1"
                [:meta :lastUpdated] := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"))

            (testing "the entry has the right search mode"
              (given (:search entry)
                :fhir/type := :fhir.Bundle.entry/search
                :mode := #fhir/code "match"))))))

    (testing "near search"
      (let [{:keys [status] {[first-entry] :entry :as body} :body}
            @(handler {::reitit/match (match-of "Location")
                       :params {"near" "51.4746|0.2666|50"}})]

        (is (= 200 status))

        (testing "the body contains a bundle"
          (is (= :fhir/Bundle (:fhir/type body))))

        (testing "the bundle type is searchset"
          (is (= #fhir/code "searchset" (:type body))))

        (testing "the total count is 1"
          (is (= #fhir/unsignedInt 1 (:total body))))

        (testing "has a self link"
          (is (= (str base-url context-path "/Location?near=51.4746%7C0.2666%7C50&_count=50")
                 (link-url body "self"))))

        (testing "the bundle contains one entry"
          (is (= 1 (count (:entry body)))))

        (testing "the entry has the right fullUrl"
          (is (= (str base-url context-path "/Location/" "0")
                 (-> first-entry :fullUrl :value))))

        (testing "the entry has the right resource"
          (given (:resource first-entry)
            :fhir/type := :fhir/Location
            :id := "0"
            [:meta :versionId] := #fhir/id "1"
            [:meta :lastUpdated] := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"))

        (testing "the entry has the right search mode"
          (given (:search first-entry)
            :fhir/type := :fhir.Bundle.entry/search
            :mode := #fhir/code "match"))

        (testing "the entry has distance search extension"
          (given (-> first-entry :search :extension location-distance)
            :fhir/type := :fhir/Extension
            [:value :fhir/type] := :fhir/Distance
            [:value :unit] := #fhir/string "m"
            [:value :code] := #fhir/code "m"
            [:value :system] := #fhir/uri "http://unitsofmeasure.org"
            [:value :value :value] :? #(< 27520M % 27530M)))))

    (testing "near search with subsetted resources"
      (doseq [params [{"_elements" "name"} {"_summary" "true"}]]
        (let [{:keys [status] {[first-entry] :entry :as body} :body}
              @(handler {::reitit/match (match-of "Location")
                         :params (assoc params "near" "51.4746|0.2666|50")})]

          (is (= 200 status))

          (testing "the bundle contains one entry"
            (is (= 1 (count (:entry body)))))

          (testing "the resource is subsetted"
            (given (-> first-entry :resource :meta :tag (coding v3-ObservationValue) first)
              :code := #fhir/code "SUBSETTED"))

          (testing "the resource has no position"
            (is (nil? (-> first-entry :resource :position))))

          (testing "the entry has distance search extension"
            (given (-> first-entry :search :extension location-distance)
              :fhir/type := :fhir/Extension
              [:value :fhir/type] := :fhir/Distance
              [:value :value :value] :? #(< 27520M % 27530M))))))))

(deftest handler-one-patient-test
  (with-handler [handler]
    [[[:put {:fhir/type :fhir/Patient :id "0"
             :multipleBirth #fhir/boolean true}]]]

    (testing "Returns all existing resources of type"
      (doseq [[params headers] [[{} {}]
                                [{"_summary" "false"} {}]
                                [{"_summary" "false"} {"prefer" "handling=strict"}]]]
        (let [{:keys [status] {[first-entry] :entry :as body} :body}
              @(handler {:headers headers :params params})]

          (is (= 200 status))

          (testing "the body contains a bundle"
            (is (= :fhir/Bundle (:fhir/type body))))

          (testing "the bundle type is searchset"
            (is (= #fhir/code "searchset" (:type body))))

          (testing "the total count is 1"
            (is (= #fhir/unsignedInt 1 (:total body))))

          (testing "has a self link"
            (is (= (str base-url context-path "/Patient?_count=50")
                   (link-url body "self"))))

          (testing "the bundle contains one entry"
            (is (= 1 (count (:entry body)))))

          (testing "the entry has the right fullUrl"
            (is (= (str base-url context-path "/Patient/0")
                   (-> first-entry :fullUrl :value))))

          (testing "the entry has the right resource"
            (given (:resource first-entry)
              :fhir/type := :fhir/Patient
              :id := "0"
              [:meta :versionId] := #fhir/id "1"
              [:meta :lastUpdated] := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"
              [:meta :tag (coding v3-ObservationValue) count] := 0
              :multipleBirth := #fhir/boolean true))

          (testing "the entry has the right search mode"
            (given (:search first-entry)
              :fhir/type := :fhir.Bundle.entry/search
              :mode := #fhir/code "match")))))

    (testing "with param _summary equal to true"
      (let [{:keys [status] {[first-entry] :entry :as body} :body}
            @(handler {:params {"_summary" "true"}})]

        (is (= 200 status))

        (testing "the body contains a bundle"
          (is (= :fhir/Bundle (:fhir/type body))))

        (testing "the bundle type is searchset"
          (is (= #fhir/code "searchset" (:type body))))

        (testing "the total count is 1"
          (is (= #fhir/unsignedInt 1 (:total body))))

        (testing "has a self link"
          (is (= (str base-url context-path "/Patient?_summary=true&_count=50")
                 (link-url body "self"))))

        (testing "the bundle contains one entry"
          (is (= 1 (count (:entry body)))))

        (testing "the entry has the right fullUrl"
          (is (= (str base-url context-path "/Patient/0")
                 (-> first-entry :fullUrl :value))))

        (testing "the entry has the right resource"
          (given (:resource first-entry)
            :fhir/type := :fhir/Patient
            :id := "0"
            [:meta :versionId] := #fhir/id "1"
            [:meta :lastUpdated] := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"
            [:meta :tag (coding v3-ObservationValue) 0 :code] := #fhir/code "SUBSETTED"
            :multipleBirth := nil))

        (testing "the entry has the right search mode"
          (given (:search first-entry)
            :fhir/type := :fhir.Bundle.entry/search
            :mode := #fhir/code "match"))))

    (testing "with param _summary equal to count"
      (let [{:keys [status body]}
            @(handler {:params {"_summary" "count"}})]

        (is (= 200 status))

        (testing "the body contains a bundle"
          (is (= :fhir/Bundle (:fhir/type body))))

        (testing "the bundle type is searchset"
          (is (= #fhir/code "searchset" (:type body))))

        (testing "the total count is 1"
          (is (= #fhir/unsignedInt 1 (:total body))))

        (testing "has a self link"
          (is (= (str base-url context-path "/Patient?_summary=count&_count=50")
                 (link-url body "self"))))

        (testing "the bundle contains no entry"
          (is (empty? (:entry body))))))

    (testing "with param _count equal to zero"
      (let [{:keys [status body]}
            @(handler {:params {"_count" "0"}})]

        (is (= 200 status))

        (testing "the body contains a bundle"
          (is (= :fhir/Bundle (:fhir/type body))))

        (testing "the bundle type is searchset"
          (is (= #fhir/code "searchset" (:type body))))

        (testing "the total count is 1"
          (is (= #fhir/unsignedInt 1 (:total body))))

        (testing "has a self link"
          (is (= (str base-url context-path "/Patient?_count=0")
                 (link-url body "self"))))

        (testing "the bundle contains no entry"
          (is (empty? (:entry body))))))))

(deftest handler-two-patients-test
  (with-handler [handler node page-id-cipher]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]
      [:put {:fhir/type :fhir/Patient :id "1"}]]]

    (testing "search for all patients with _count=1"
      (let [{:keys [body]}
            @(handler {:params {"_count" "1"}})]

        (testing "the total count is 2"
          (is (= #fhir/unsignedInt 2 (:total body))))

        (testing "has a self link"
          (is (= (str base-url context-path "/Patient?_count=1")
                 (link-url body "self"))))

        (testing "has no first link"
          (is (nil? (link-url body "first"))))

        (testing "has no previous link"
          (is (nil? (link-url body "previous"))))

        (testing "has a next link"
          (is (= (page-url page-id-cipher "Patient" {"_count" "1" "__t" "1" "__page-id" "1" "__page-id-stack" [""]})
                 (link-url body "next"))))

        (testing "the bundle contains one entry"
          (is (= 1 (count (:entry body)))))))

    (testing "following the next link"
      (let [{:keys [body]}
            @(handler
              {::reitit/match patient-page-match
               :path-params (page-path-params page-id-cipher {"_count" "1" "__t" "1" "__page-id" "1" "__page-id-stack" [""]})})]

        (testing "the total count is 2"
          (is (= #fhir/unsignedInt 2 (:total body))))

        (testing "has a self link"
          (is (= (str base-url context-path "/Patient?_count=1")
                 (link-url body "self"))))

        (testing "has a first link"
          (is (= (page-url page-id-cipher "Patient" {"_count" "1" "__t" "1"})
                 (link-url body "first"))))

        (testing "has a previous link"
          (is (= (page-url page-id-cipher "Patient" {"_count" "1" "__t" "1"})
                 (link-url body "previous"))))

        (testing "has no next link"
          (is (nil? (link-url body "next"))))

        (testing "the bundle contains one entry"
          (is (= 1 (count (:entry body)))))))

    (testing "following the first link"
      (let [{:keys [body]}
            @(handler
              {::reitit/match patient-page-match
               :path-params (page-path-params page-id-cipher {"_count" "1" "__t" "1"})})]

        (testing "has a self link"
          (is (= (str base-url context-path "/Patient?_count=1")
                 (link-url body "self"))))

        (testing "has no first link, because it is the first page"
          (is (nil? (link-url body "first"))))

        (testing "has no previous link"
          (is (nil? (link-url body "previous"))))

        (testing "has a next link"
          (is (= (page-url page-id-cipher "Patient" {"_count" "1" "__t" "1" "__page-id" "1" "__page-id-stack" [""]})
                 (link-url body "next"))))))

    (testing "a subsequent page with an empty page-id stack"
      (let [{:keys [body]}
            @(handler
              {::reitit/match patient-page-match
               :path-params (page-path-params page-id-cipher {"_count" "1" "__t" "1" "__page-id" "1"})})]

        (testing "has a first link, because it isn't the first page"
          (is (= (page-url page-id-cipher "Patient" {"_count" "1" "__t" "1"})
                 (link-url body "first"))))

        (testing "has no previous link"
          (is (nil? (link-url body "previous"))))))

    (testing "on /_search request"
      (testing "search for all patients with _count=1"
        (let [{:keys [body]}
              @(handler
                {::reitit/match patient-search-match
                 :params {"_count" "1"}})]

          (testing "the total count is 2"
            (is (= #fhir/unsignedInt 2 (:total body))))

          (testing "has a self link"
            (is (= (str base-url context-path "/Patient?_count=1")
                   (link-url body "self"))))

          (testing "has no first link"
            (is (nil? (link-url body "first"))))

          (testing "has no previous link"
            (is (nil? (link-url body "previous"))))

          (testing "has a next link"
            (is (= (page-url page-id-cipher "Patient" {"_count" "1" "__t" "1" "__page-id" "1" "__page-id-stack" [""]})
                   (link-url body "next"))))

          (testing "the bundle contains one entry"
            (is (= 1 (count (:entry body))))))))

    (testing "adding a third patient doesn't influence the paging"
      @(d/transact node [[:put {:fhir/type :fhir/Patient :id "2"}]])

      (testing "following the next link"
        (let [{:keys [body]}
              @(handler
                {::reitit/match patient-page-match
                 :path-params (page-path-params page-id-cipher {"_count" "1" "__t" "1" "__page-id" "1" "__page-id-stack" [""]})})]

          (testing "the total count is 2"
            (is (= #fhir/unsignedInt 2 (:total body))))

          (testing "has a self link"
            (is (= (str base-url context-path "/Patient?_count=1")
                   (link-url body "self"))))

          (testing "has a first link"
            (is (= (page-url page-id-cipher "Patient" {"_count" "1" "__t" "1"})
                   (link-url body "first"))))

          (testing "has a previous link"
            (is (= (page-url page-id-cipher "Patient" {"_count" "1" "__t" "1"})
                   (link-url body "previous"))))

          (testing "has no next link"
            (is (nil? (link-url body "next"))))

          (testing "the bundle contains one entry"
            (is (= 1 (count (:entry body))))))))))

(deftest handler-three-patients-test
  (with-handler [handler _ page-id-cipher]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]
      [:put {:fhir/type :fhir/Patient :id "1" :active #fhir/boolean true}]
      [:put {:fhir/type :fhir/Patient :id "2" :active #fhir/boolean true}]]]

    (testing "search for active patients with _summary=count"
      (testing "with strict handling"
        (let [{:keys [body]}
              @(handler
                {:headers {"prefer" "handling=strict"}
                 :params {"active" "true" "_summary" "count"}})]

          (testing "their is a total count because we used _summary=count"
            (is (= #fhir/unsignedInt 2 (:total body))))))

      (testing "with default handling"
        (let [{:keys [body]}
              @(handler
                {:params {"active" "true" "_summary" "count"}})]

          (testing "their is a total count because we used _summary=count"
            (is (= #fhir/unsignedInt 2 (:total body)))))))

    (testing "on normal request"
      (testing "search for active patients with _count=1"
        (let [{:keys [body]}
              @(handler
                {:params {"active" "true" "_count" "1"}})]

          (testing "there is no total count because we have clauses and we have
                    more hits than page-size"
            (is (nil? (:total body))))

          (testing "has a self link"
            (is (= (str base-url context-path "/Patient?active=true&_count=1")
                   (link-url body "self"))))

          (testing "has no first link"
            (is (nil? (link-url body "first"))))

          (testing "has no previous link"
            (is (nil? (link-url body "previous"))))

          (testing "has a next link with search params"
            (is (= (page-url page-id-cipher "Patient" {"active" ["true"] "_count" "1" "__t" "1" "__page-id" "2" "__page-id-stack" [""]})
                   (link-url body "next"))))

          (testing "the bundle contains one entry"
            (is (= 1 (count (:entry body))))))

        (testing "with _total=accurate"
          (let [{:keys [body]}
                @(handler
                  {:params {"active" "true" "_total" "accurate" "_count" "1"}})]

            (testing "the total count is 2"
              (is (= #fhir/unsignedInt 2 (:total body))))

            (testing "has a self link"
              (is (= (str base-url context-path "/Patient?active=true&_total=accurate&_count=1")
                     (link-url body "self"))))

            (testing "has no first link"
              (is (nil? (link-url body "first"))))

            (testing "has no previous link"
              (is (nil? (link-url body "previous"))))

            (testing "has a next link with search params"
              (is (= (page-url page-id-cipher "Patient" {"active" ["true"] "_total" "accurate" "_count" "1" "__t" "1" "__page-id" "2" "__page-id-stack" [""]})
                     (link-url body "next"))))

            (testing "the bundle contains one entry"
              (is (= 1 (count (:entry body))))))))

      (testing "search for inactive patients"
        (let [{:keys [body]}
              @(handler
                {:params {"active" "false"}})]

          (testing "the total is zero"
            (is (zero? (:value (:total body)))))

          (testing "has a self link"
            (is (= (str base-url context-path "/Patient?active=false&_count=50")
                   (link-url body "self"))))

          (testing "has no first link"
            (is (nil? (link-url body "first"))))

          (testing "has no previous link"
            (is (nil? (link-url body "previous"))))

          (testing "has no next link"
            (is (nil? (link-url body "next"))))

          (testing "the bundle contains no entry"
            (is (zero? (count (:entry body))))))))

    (testing "on /_search request"
      (testing "search for active patients with _count=1"
        (let [{:keys [body]}
              @(handler
                {::reitit/match patient-search-match
                 :params {"active" "true" "_count" "1"}})]

          (testing "there is no total count because we have clauses and we have
                    more hits than page-size"
            (is (nil? (:total body))))

          (testing "has a self link"
            (is (= (str base-url context-path "/Patient?active=true&_count=1")
                   (link-url body "self"))))

          (testing "has no first link"
            (is (nil? (link-url body "first"))))

          (testing "has no previous link"
            (is (nil? (link-url body "previous"))))

          (testing "has a next link with token"
            (is (= (page-url page-id-cipher "Patient" {"__token" "4A70EBA4262BCE71A9FEEBDB06B7444999B65A8897C1E46017618C8CBA035710" "_count" "1" "__t" "1" "__page-id" "2" "__page-id-stack" [""]})
                   (link-url body "next"))))

          (testing "the bundle contains one entry"
            (is (= 1 (count (:entry body))))))

        (testing "with _total=accurate"
          (let [{:keys [body]}
                @(handler
                  {::reitit/match patient-search-match
                   :params {"active" "true" "_total" "accurate" "_count" "1"}})]

            (testing "the total count is 2"
              (is (= #fhir/unsignedInt 2 (:total body))))

            (testing "has a self link"
              (is (= (str base-url context-path "/Patient?active=true&_total=accurate&_count=1")
                     (link-url body "self"))))

            (testing "has no first link"
              (is (nil? (link-url body "first"))))

            (testing "has no previous link"
              (is (nil? (link-url body "previous"))))

            (testing "has a next link with token"
              (is (= (page-url page-id-cipher "Patient" {"__token" "4A70EBA4262BCE71A9FEEBDB06B7444999B65A8897C1E46017618C8CBA035710" "_total" "accurate" "_count" "1" "__t" "1" "__page-id" "2" "__page-id-stack" [""]})
                     (link-url body "next"))))

            (testing "the bundle contains one entry"
              (is (= 1 (count (:entry body))))))))

      (testing "search for inactive patients"
        (let [{:keys [body]}
              @(handler
                {::reitit/match patient-search-match
                 :params {"active" "false"}})]

          (testing "the total is zero"
            (is (zero? (:value (:total body)))))

          (testing "has a self link"
            (is (= (str base-url context-path "/Patient?active=false&_count=50")
                   (link-url body "self"))))

          (testing "has no first link"
            (is (nil? (link-url body "first"))))

          (testing "has no previous link"
            (is (nil? (link-url body "previous"))))

          (testing "has no next link"
            (is (nil? (link-url body "next"))))

          (testing "the bundle contains no entry"
            (is (zero? (count (:entry body))))))))

    (testing "following the next link"
      (let [{:keys [body]}
            @(handler
              {::reitit/match patient-page-match
               :path-params (page-path-params page-id-cipher {"__token" "4A70EBA4262BCE71A9FEEBDB06B7444999B65A8897C1E46017618C8CBA035710" "_count" "1" "__t" "1" "__page-id" "2" "__page-id-stack" [""]})})]

        (testing "there is no total count because we have clauses and we have
                    more hits than page-size"
          (is (nil? (:total body))))

        (testing "has a self link"
          (is (= (str base-url context-path "/Patient?active=true&_count=1")
                 (link-url body "self"))))

        (testing "has a first link with token"
          (is (= (page-url page-id-cipher "Patient" {"__token" "4A70EBA4262BCE71A9FEEBDB06B7444999B65A8897C1E46017618C8CBA035710" "_count" "1" "__t" "1"})
                 (link-url body "first"))))

        (testing "has a previous link with token"
          (is (= (page-url page-id-cipher "Patient" {"__token" "4A70EBA4262BCE71A9FEEBDB06B7444999B65A8897C1E46017618C8CBA035710" "_count" "1" "__t" "1"})
                 (link-url body "previous"))))

        (testing "has no next link"
          (is (nil? (link-url body "next"))))

        (testing "the bundle contains one entry"
          (is (= 1 (count (:entry body)))))))))

(deftest handler-four-patients-test
  (with-handler [handler _ page-id-cipher]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]
      [:put {:fhir/type :fhir/Patient :id "1" :active #fhir/boolean true}]
      [:put {:fhir/type :fhir/Patient :id "2" :active #fhir/boolean true}]
      [:put {:fhir/type :fhir/Patient :id "3" :active #fhir/boolean true}]]]

    (testing "on normal request"
      (testing "search for active patients with _count=1"
        (let [{:keys [body]}
              @(handler
                {:params {"active" "true" "_count" "1"}})]

          (testing "has no previous link"
            (is (nil? (link-url body "previous"))))

          (testing "has a next link with search params"
            (is (= (page-url page-id-cipher "Patient" {"active" ["true"] "_count" "1" "__t" "1" "__page-id" "2" "__page-id-stack" [""]})
                   (link-url body "next"))))

          (testing "the bundle contains one entry"
            (is (= 1 (count (:entry body)))))))

      (testing "following the next link"
        (let [{:keys [body]}
              @(handler
                {::reitit/match patient-page-match
                 :path-params (page-path-params page-id-cipher {"active" "true" "_count" "1" "__t" "1" "__page-id" "2" "__page-id-stack" [""]})})]

          (testing "has a self link"
            (is (= (str base-url context-path "/Patient?active=true&_count=1")
                   (link-url body "self"))))

          (testing "has a previous link with search params"
            (is (= (page-url page-id-cipher "Patient" {"active" ["true"] "_count" "1" "__t" "1"})
                   (link-url body "previous"))))

          (testing "has a next link with search params"
            (is (= (page-url page-id-cipher "Patient" {"active" ["true"] "_count" "1" "__t" "1" "__page-id" "3" "__page-id-stack" ["" "2"]})
                   (link-url body "next"))))

          (testing "the bundle contains one entry"
            (is (= 1 (count (:entry body))))))

        (testing "following the next link"
          (let [{:keys [body]}
                @(handler
                  {::reitit/match patient-page-match
                   :path-params (page-path-params page-id-cipher {"active" ["true"] "_count" "1" "__t" "1" "__page-id" "3" "__page-id-stack" ["" "2"]})})]

            (testing "has a self link"
              (is (= (str base-url context-path "/Patient?active=true&_count=1")
                     (link-url body "self"))))

            (testing "has a previous link with search params"
              (is (= (page-url page-id-cipher "Patient" {"active" ["true"] "_count" "1" "__t" "1" "__page-id" "2" "__page-id-stack" [""]})
                     (link-url body "previous"))))

            (testing "has no next link"
              (is (nil? (link-url body "next"))))

            (testing "the bundle contains one entry"
              (is (= 1 (count (:entry body)))))))))

    (testing "on /_search request"
      (testing "search for active patients with _count=1"
        (let [{:keys [body]}
              @(handler
                {::reitit/match patient-search-match
                 :params {"active" "true" "_count" "1"}})]

          (testing "has no first link"
            (is (nil? (link-url body "first"))))

          (testing "has no previous link"
            (is (nil? (link-url body "previous"))))

          (testing "has a next link with token"
            (is (= (page-url page-id-cipher "Patient" {"__token" "4A70EBA4262BCE71A9FEEBDB06B7444999B65A8897C1E46017618C8CBA035710" "_count" "1" "__t" "1" "__page-id" "2" "__page-id-stack" [""]})
                   (link-url body "next"))))))

      (testing "following the next link"
        (let [{:keys [body]}
              @(handler
                {::reitit/match patient-page-match
                 :path-params (page-path-params page-id-cipher {"__token" "4A70EBA4262BCE71A9FEEBDB06B7444999B65A8897C1E46017618C8CBA035710" "_count" "1" "__t" "1" "__page-id" "2" "__page-id-stack" [""]})})]

          (testing "has a self link"
            (is (= (str base-url context-path "/Patient?active=true&_count=1")
                   (link-url body "self"))))

          (testing "has a previous link with token"
            (is (= (page-url page-id-cipher "Patient" {"__token" "4A70EBA4262BCE71A9FEEBDB06B7444999B65A8897C1E46017618C8CBA035710" "_count" "1" "__t" "1"})
                   (link-url body "previous"))))

          (testing "has a next link with token"
            (is (= (page-url page-id-cipher "Patient" {"__token" "4A70EBA4262BCE71A9FEEBDB06B7444999B65A8897C1E46017618C8CBA035710" "_count" "1" "__t" "1" "__page-id" "3" "__page-id-stack" ["" "2"]})
                   (link-url body "next")))))

        (testing "following the next link"
          (let [{:keys [body]}
                @(handler
                  {::reitit/match patient-page-match
                   :path-params (page-path-params page-id-cipher {"__token" "4A70EBA4262BCE71A9FEEBDB06B7444999B65A8897C1E46017618C8CBA035710" "_count" "1" "__t" "1" "__page-id" "3" "__page-id-stack" ["" "2"]})})]

            (testing "has a self link"
              (is (= (str base-url context-path "/Patient?active=true&_count=1")
                     (link-url body "self"))))

            (testing "has a previous link with token"
              (is (= (page-url page-id-cipher "Patient" {"__token" "4A70EBA4262BCE71A9FEEBDB06B7444999B65A8897C1E46017618C8CBA035710" "_count" "1" "__t" "1" "__page-id" "2" "__page-id-stack" [""]})
                     (link-url body "previous"))))

            (testing "has no next link"
              (is (nil? (link-url body "next"))))))))))

(deftest handler-id-search-test
  (with-handler [handler]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]
      [:put {:fhir/type :fhir/Patient :id "1"}]]]

    (doseq [handling ["strict" "lenient"]]
      (let [{:keys [status] {[first-entry] :entry :as body} :body}
            @(handler
              {:headers {"prefer" (str "handling=" handling)}
               :params {"_id" "0"}})]

        (is (= 200 status))

        (testing "the body contains a bundle"
          (is (= :fhir/Bundle (:fhir/type body))))

        (testing "the bundle type is searchset"
          (is (= #fhir/code "searchset" (:type body))))

        (testing "the total count is 1"
          (is (= #fhir/unsignedInt 1 (:total body))))

        (testing "has a self link"
          (is (= (str base-url context-path "/Patient?_id=0&_count=50")
                 (link-url body "self"))))

        (testing "the bundle contains one entry"
          (is (= 1 (count (:entry body)))))

        (testing "the entry has the right fullUrl"
          (is (= (str base-url context-path "/Patient/0")
                 (-> first-entry :fullUrl :value))))

        (testing "the entry has the right resource"
          (given (:resource first-entry)
            :fhir/type := :fhir/Patient
            :id := "0")))))

  (testing "multiple ids"
    (with-handler [handler _ page-id-cipher]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Patient :id "1"}]
        [:put {:fhir/type :fhir/Patient :id "2"}]
        [:put {:fhir/type :fhir/Patient :id "3"}]
        [:put {:fhir/type :fhir/Patient :id "4"}]]]

      (doseq [handling ["strict" "lenient"]]
        (let [{:keys [status headers] {[first-entry second-entry] :entry :as body} :body}
              @(handler
                {:headers {"prefer" (str "handling=" handling)}
                 :params {"_id" "0,2,3,4" "_count" "2"}})]

          (is (= 200 status))

          (testing "lists the handling preference as applied"
            (is (= (str "handling=" handling) (get headers "Preference-Applied"))))

          (testing "the body contains a bundle"
            (is (= :fhir/Bundle (:fhir/type body))))

          (testing "the bundle type is searchset"
            (is (= #fhir/code "searchset" (:type body))))

          (testing "there is no total count because we have clauses and we
                        have more hits than page-size"
            (is (nil? (:total body))))

          (testing "has a self link"
            (is (= (str base-url context-path "/Patient?_id=0%2C2%2C3%2C4&_count=2")
                   (link-url body "self"))))

          (testing "has no first link"
            (is (nil? (link-url body "first"))))

          (testing "has no previous link"
            (is (nil? (link-url body "previous"))))

          (testing "has a next link"
            (is (= (page-url page-id-cipher "Patient" {"_id" ["0,2,3,4"] "_count" "2" "__t" "1" "__page-id" "3" "__page-id-stack" [""]})
                   (link-url body "next"))))

          (testing "the bundle contains two entries"
            (is (= 2 (count (:entry body)))))

          (testing "the first entry has the right fullUrl"
            (is (= (str base-url context-path "/Patient/0")
                   (-> first-entry :fullUrl :value))))

          (testing "the second entry has the right fullUrl"
            (is (= (str base-url context-path "/Patient/2")
                   (-> second-entry :fullUrl :value))))

          (testing "the first entry has the right resource"
            (given (:resource first-entry)
              :fhir/type := :fhir/Patient
              :id := "0"))

          (testing "the second entry has the right resource"
            (given (:resource second-entry)
              :fhir/type := :fhir/Patient
              :id := "2")))

        (testing "following the next link"
          (let [{:keys [headers] {[first-entry second-entry] :entry :as body} :body}
                @(handler
                  {::reitit/match patient-page-match
                   :headers {"prefer" (str "handling=" handling)}
                   :path-params (page-path-params page-id-cipher {"_id" ["0,2,3,4"] "_count" "2" "__t" "1" "__page-id" "3" "__page-id-stack" [""]})})]

            (testing "lists the handling preference as applied"
              (is (= (str "handling=" handling) (get headers "Preference-Applied"))))

            (testing "there is no total count because we have clauses and we
                        have more hits than page-size"
              (is (nil? (:total body))))

            (testing "has a self link"
              (is (= (str base-url context-path "/Patient?_id=0%2C2%2C3%2C4&_count=2")
                     (link-url body "self"))))

            (testing "has a first link"
              (is (= (page-url page-id-cipher "Patient" {"_id" ["0,2,3,4"] "_count" "2" "__t" "1"})
                     (link-url body "first"))))

            (testing "has a previous link"
              (is (= (page-url page-id-cipher "Patient" {"_id" ["0,2,3,4"] "_count" "2" "__t" "1"})
                     (link-url body "previous"))))

            (testing "has no next link"
              (is (nil? (link-url body "next"))))

            (testing "the bundle contains two entries"
              (is (= 2 (count (:entry body)))))

            (testing "the first entry has the right fullUrl"
              (is (= (str base-url context-path "/Patient/3")
                     (-> first-entry :fullUrl :value))))

            (testing "the second entry has the right fullUrl"
              (is (= (str base-url context-path "/Patient/4")
                     (-> second-entry :fullUrl :value))))

            (testing "the first entry has the right resource"
              (given (:resource first-entry)
                :fhir/type := :fhir/Patient
                :id := "3"))

            (testing "the second entry has the right resource"
              (given (:resource second-entry)
                :fhir/type := :fhir/Patient
                :id := "4")))))))

  (testing "with additional _profile search param"
    (with-handler [handler]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :meta #fhir/Meta{:profile [#fhir/canonical "profile-uri-095443"]}}]]]

      (doseq [handling ["strict" "lenient"]]
        (let [{:keys [status] {[first-entry] :entry :as body} :body}
              @(handler
                {:headers {"prefer" (str "handling=" handling)}
                 :params {"_id" "0" "_profile" "profile-uri-095443"}})]

          (is (= 200 status))

          (testing "the body contains a bundle"
            (is (= :fhir/Bundle (:fhir/type body))))

          (testing "the bundle type is searchset"
            (is (= #fhir/code "searchset" (:type body))))

          (testing "the total count is 1"
            (is (= #fhir/unsignedInt 1 (:total body))))

          (testing "has a self link"
            (is (= (str base-url context-path "/Patient?_id=0&_profile=profile-uri-095443&_count=50")
                   (link-url body "self"))))

          (testing "the bundle contains one entry"
            (is (= 1 (count (:entry body)))))

          (testing "the entry has the right fullUrl"
            (is (= (str base-url context-path "/Patient/0")
                   (-> first-entry :fullUrl :value))))

          (testing "the first entry has the right resource"
            (given (:resource first-entry)
              :fhir/type := :fhir/Patient
              :id := "0"))))))

  (testing "with additional _sort search param"
    (with-handler [handler]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (doseq [handling ["strict" "lenient"]]
        (let [{:keys [status] {[first-entry] :entry :as body} :body}
              @(handler
                {:headers {"prefer" (str "handling=" handling)}
                 :params {"_id" "0" "_sort" "_id"}})]

          (is (= 200 status))

          (testing "the body contains a bundle"
            (is (= :fhir/Bundle (:fhir/type body))))

          (testing "the bundle type is searchset"
            (is (= #fhir/code "searchset" (:type body))))

          (testing "the total count is 1"
            (is (= #fhir/unsignedInt 1 (:total body))))

          (testing "has a self link"
            (is (= (str base-url context-path "/Patient?_id=0&_count=50")
                   (link-url body "self"))))

          (testing "the bundle contains one entry"
            (is (= 1 (count (:entry body)))))

          (testing "the entry has the right fullUrl"
            (is (= (str base-url context-path "/Patient/0")
                   (-> first-entry :fullUrl :value))))

          (testing "the first entry has the right resource"
            (given (:resource first-entry)
              :fhir/type := :fhir/Patient
              :id := "0"))))))

  (testing "with additional _profile and _sort search param matching no patient"
    (with-handler [handler]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (doseq [handling ["strict" "lenient"]]
        (let [{:keys [status body]}
              @(handler
                {:headers {"prefer" (str "handling=" handling)}
                 :params {"_id" "0" "_profile" "profile-uri-095443" "_sort" "_id"}})]

          (is (= 200 status))

          (testing "the body contains a bundle"
            (is (= :fhir/Bundle (:fhir/type body))))

          (testing "the bundle type is searchset"
            (is (= #fhir/code "searchset" (:type body))))

          (testing "the total count is zero"
            (is (= #fhir/unsignedInt 0 (:total body))))

          (testing "has a self link"
            (is (= (str base-url context-path "/Patient?_id=0&_profile=profile-uri-095443&_count=50")
                   (link-url body "self"))))

          (testing "the bundle contains no entry"
            (is (zero? (count (:entry body))))))))))

(deftest handler-lastUpdated-search-test
  (with-handler [handler]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

    (testing "the resource is created at EPOCH"
      (doseq [handling ["strict" "lenient"]]
        (let [{:keys [status body]}
              @(handler
                {:headers {"prefer" (str "handling=" handling)}
                 :params {"_lastUpdated" "1970-01-01"}})]

          (is (= 200 status))

          (testing "the body contains a bundle"
            (is (= :fhir/Bundle (:fhir/type body))))

          (testing "the bundle type is searchset"
            (is (= #fhir/code "searchset" (:type body))))

          (testing "the total count is 1"
            (is (= #fhir/unsignedInt 1 (:total body))))

          (testing "the bundle contains one entry"
            (is (= 1 (count (:entry body))))))))

    (testing "no resource is created after EPOCH"
      (doseq [handling ["strict" "lenient"]]
        (let [{:keys [status body]}
              @(handler
                {:headers {"prefer" (str "handling=" handling)}
                 :params {"_lastUpdated" "gt1970-01-02"}})]

          (is (= 200 status))

          (testing "the body contains a bundle"
            (is (= :fhir/Bundle (:fhir/type body))))

          (testing "the bundle type is searchset"
            (is (= #fhir/code "searchset" (:type body))))

          (testing "the total count is zero"
            (is (= #fhir/unsignedInt 0 (:total body))))

          (testing "the bundle contains no entry"
            (is (zero? (count (:entry body)))))))))

  (testing "deleted resources are not found"
    (with-handler [handler]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]
       [[:delete "Patient" "0"]]]

      (doseq [handling ["strict" "lenient"]]
        (let [{:keys [status body]}
              @(handler
                {:headers {"prefer" (str "handling=" handling)}
                 :params {"_lastUpdated" "1970-01-01"}})]

          (is (= 200 status))

          (testing "the total count is zero"
            (is (= #fhir/unsignedInt 0 (:total body))))

          (testing "the bundle contains one entry"
            (is (zero? (count (:entry body))))))))))

(deftest handler-id-sort-test
  (with-handler [handler]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]]
     [[:put {:fhir/type :fhir/Patient :id "2"}]]
     [[:put {:fhir/type :fhir/Patient :id "1"}]]]

    (testing "ascending"
      (doseq [handling ["strict" "lenient"]]
        (let [{:keys [status body]}
              @(handler
                {:headers {"prefer" (str "handling=" handling)}
                 :params {"_sort" "_id"}})]

          (is (= 200 status))

          (testing "the body contains a bundle"
            (is (= :fhir/Bundle (:fhir/type body))))

          (testing "the bundle type is searchset"
            (is (= #fhir/code "searchset" (:type body))))

          (testing "the total count is 3"
            (is (= #fhir/unsignedInt 3 (:total body))))

          (testing "the bundle contains three entries"
            (is (= 3 (count (:entry body)))))

          (testing "the resources are sorted ascending"
            (given (:entry body)
              [0 :resource :id] := "0"
              [1 :resource :id] := "1"
              [2 :resource :id] := "2"))

          (testing "has a self link"
            (is (= (str base-url context-path "/Patient?_sort=_id&_count=50")
                   (link-url body "self"))))

          (testing "has no first link"
            (is (nil? (link-url body "first"))))

          (testing "has no previous link"
            (is (nil? (link-url body "previous")))))))

    (testing "descending"
      (doseq [handling ["strict" "lenient"]]
        (let [{:keys [status body]}
              @(handler
                {:headers {"prefer" (str "handling=" handling)}
                 :params {"_sort" "-_id"}})]

          (is (= 422 status))

          (given body
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :code] := #fhir/code "not-supported"
            [:issue 0 :diagnostics] := #fhir/string "Unsupported sort direction `desc` for search param `_id`."))))))

(deftest handler-lastUpdated-sort-test
  (with-handler [handler]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]]
     [[:put {:fhir/type :fhir/Patient :id "1"}]]
     [[:put {:fhir/type :fhir/Patient :id "2"}]]]

    (testing "ascending"
      (doseq [handling ["strict" "lenient"]]
        (let [{:keys [status body]}
              @(handler
                {:headers {"prefer" (str "handling=" handling)}
                 :params {"_sort" "_lastUpdated"}})]

          (is (= 200 status))

          (testing "the body contains a bundle"
            (is (= :fhir/Bundle (:fhir/type body))))

          (testing "the bundle type is searchset"
            (is (= #fhir/code "searchset" (:type body))))

          (testing "the total count is 3"
            (is (= #fhir/unsignedInt 3 (:total body))))

          (testing "the bundle contains three entries"
            (is (= 3 (count (:entry body)))))

          (testing "the resources are sorted ascending"
            (given (:entry body)
              [0 :resource :id] := "0"
              [1 :resource :id] := "1"
              [2 :resource :id] := "2"))

          (testing "has a self link"
            (is (= (str base-url context-path "/Patient?_sort=_lastUpdated&_count=50")
                   (link-url body "self"))))

          (testing "has no first link"
            (is (nil? (link-url body "first"))))

          (testing "has no previous link"
            (is (nil? (link-url body "previous")))))))

    (testing "descending"
      (doseq [handling ["strict" "lenient"]]
        (let [{:keys [status body]}
              @(handler
                {:headers {"prefer" (str "handling=" handling)}
                 :params {"_sort" "-_lastUpdated"}})]

          (is (= 200 status))

          (testing "the body contains a bundle"
            (is (= :fhir/Bundle (:fhir/type body))))

          (testing "the bundle type is searchset"
            (is (= #fhir/code "searchset" (:type body))))

          (testing "the total count is 3"
            (is (= #fhir/unsignedInt 3 (:total body))))

          (testing "the bundle contains three entries"
            (is (= 3 (count (:entry body)))))

          (testing "the resources are sorted ascending"
            (given (:entry body)
              [0 :resource :id] := "2"
              [1 :resource :id] := "1"
              [2 :resource :id] := "0"))

          (testing "has a self link"
            (is (= (str base-url context-path "/Patient?_sort=-_lastUpdated&_count=50")
                   (link-url body "self"))))

          (testing "has no first link"
            (is (nil? (link-url body "first"))))

          (testing "has no previous link"
            (is (nil? (link-url body "previous")))))))))

(deftest handler-profile-search-test
  (with-handler [handler]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]
      [:put
       {:fhir/type :fhir/Patient :id "1"
        :meta #fhir/Meta{:profile [#fhir/canonical "profile-uri-151511"]}}]]]

    (doseq [handling ["strict" "lenient"]]
      (let [{:keys [status] {[first-entry] :entry :as body} :body}
            @(handler
              {:headers {"prefer" (str "handling=" handling)}
               :params {"_profile" "profile-uri-151511"}})]

        (is (= 200 status))

        (testing "the body contains a bundle"
          (is (= :fhir/Bundle (:fhir/type body))))

        (testing "the bundle type is searchset"
          (is (= #fhir/code "searchset" (:type body))))

        (testing "the total count is 1"
          (is (= #fhir/unsignedInt 1 (:total body))))

        (testing "the bundle contains one entry"
          (is (= 1 (count (:entry body)))))

        (testing "the entry has the right fullUrl"
          (is (= (str base-url context-path "/Patient/1")
                 (-> first-entry :fullUrl :value))))

        (testing "the entry has the right resource"
          (given (:resource first-entry)
            :fhir/type := :fhir/Patient
            [:meta :profile 0] := #fhir/canonical "profile-uri-151511"
            :id := "1"))))))

(deftest handler-tag-search-test
  (with-handler [handler]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]
      [:put
       {:fhir/type :fhir/Patient :id "1"
        :meta #fhir/Meta{:tag [#fhir/Coding{:code #fhir/code "code-085510"}]}}]]]

    (doseq [handling ["strict" "lenient"]]
      (let [{:keys [status] {[first-entry] :entry :as body} :body}
            @(handler
              {:headers {"prefer" (str "handling=" handling)}
               :params {"_tag" "code-085510"}})]

        (is (= 200 status))

        (testing "the body contains a bundle"
          (is (= :fhir/Bundle (:fhir/type body))))

        (testing "the bundle type is searchset"
          (is (= #fhir/code "searchset" (:type body))))

        (testing "the total count is 1"
          (is (= #fhir/unsignedInt 1 (:total body))))

        (testing "the bundle contains one entry"
          (is (= 1 (count (:entry body)))))

        (testing "the entry has the right fullUrl"
          (is (= (str base-url context-path "/Patient/1")
                 (-> first-entry :fullUrl :value))))

        (testing "the entry has the right resource"
          (given (:resource first-entry)
            :fhir/type := :fhir/Patient
            [:meta :tag 0] := #fhir/Coding{:code #fhir/code "code-085510"}
            :id := "1"))))))

(deftest handler-profile-below-search-test
  (with-handler [handler]
    [[[:put
       {:fhir/type :fhir/Patient :id "0"
        :meta #fhir/Meta{:profile [#fhir/canonical "profile-uri-151511|1.1"]}}]
      [:put
       {:fhir/type :fhir/Patient :id "1"
        :meta #fhir/Meta{:profile [#fhir/canonical "profile-uri-151511|1.2"]}}]
      [:put
       {:fhir/type :fhir/Patient :id "2"
        :meta #fhir/Meta{:profile [#fhir/canonical "profile-uri-151511|2.1"]}}]]]

    (doseq [handling ["strict" "lenient"]]
      (let [{:keys [status] {[first-entry second-entry] :entry :as body} :body}
            @(handler
              {:headers {"prefer" (str "handling=" handling)}
               :params {"_profile:below" "profile-uri-151511|1"}})]

        (is (= 200 status))

        (testing "the body contains a bundle"
          (is (= :fhir/Bundle (:fhir/type body))))

        (testing "the bundle type is searchset"
          (is (= #fhir/code "searchset" (:type body))))

        (testing "the total count is 2"
          (is (= #fhir/unsignedInt 2 (:total body))))

        (testing "the bundle contains one entry"
          (is (= 2 (count (:entry body)))))

        (testing "the first entry has the right fullUrl"
          (is (= (str base-url context-path "/Patient/0")
                 (-> first-entry :fullUrl :value))))

        (testing "the second entry has the right fullUrl"
          (is (= (str base-url context-path "/Patient/1")
                 (-> second-entry :fullUrl :value))))

        (testing "the first entry has the right resource"
          (given (:resource first-entry)
            :fhir/type := :fhir/Patient
            [:meta :profile 0] := #fhir/canonical "profile-uri-151511|1.1"
            :id := "0"))

        (testing "the second entry has the right resource"
          (given (:resource second-entry)
            :fhir/type := :fhir/Patient
            [:meta :profile 0] := #fhir/canonical "profile-uri-151511|1.2"
            :id := "1")))

      (let [{:keys [status body]}
            @(handler
              {:headers {"prefer" (str "handling=" handling)}
               :params {"_profile:below" "profile-uri-151511|1"
                        "_summary" "count"}})]

        (is (= 200 status))

        (testing "the body contains a bundle"
          (is (= :fhir/Bundle (:fhir/type body))))

        (testing "the bundle type is searchset"
          (is (= #fhir/code "searchset" (:type body))))

        (testing "the total count is 2"
          (is (= #fhir/unsignedInt 2 (:total body))))

        (testing "the bundle contains no entries"
          (is (zero? (count (:entry body)))))))))

(deftest handler-list-search-test
  (with-handler [handler]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]
      [:put {:fhir/type :fhir/Patient :id "1"}]
      [:put {:fhir/type :fhir/List :id "0"
             :entry
             [{:fhir/type :fhir.List/entry
               :item
               #fhir/Reference
                {:reference #fhir/string "Patient/0"}}]}]]]

    (doseq [handling ["strict" "lenient"]]
      (let [{:keys [status] {[first-entry] :entry :as body} :body}
            @(handler
              {:headers {"prefer" (str "handling=" handling)}
               :params {"_list" "0"}})]

        (is (= 200 status))

        (testing "the body contains a bundle"
          (is (= :fhir/Bundle (:fhir/type body))))

        (testing "the bundle type is searchset"
          (is (= #fhir/code "searchset" (:type body))))

        (testing "the total count is 1"
          (is (= #fhir/unsignedInt 1 (:total body))))

        (testing "the bundle contains one entry"
          (is (= 1 (count (:entry body)))))

        (testing "the entry has the right fullUrl"
          (is (= (str base-url context-path "/Patient/0")
                 (-> first-entry :fullUrl :value))))

        (testing "the entry has the right resource"
          (given (:resource first-entry)
            :fhir/type := :fhir/Patient
            :id := "0"))))))

(deftest handler-value-quantity-search-test
  (with-handler [handler]
    [[[:put {:fhir/type :fhir/Observation :id "0"
             :value
             #fhir/Quantity
              {:value #fhir/decimal 65M
               :code #fhir/code "kg"
               :system #fhir/uri "http://unitsofmeasure.org"}}]
      [:put {:fhir/type :fhir/Observation :id "1"
             :value
             #fhir/Quantity
              {:value #fhir/decimal 75M
               :code #fhir/code "kg"
               :system #fhir/uri "http://unitsofmeasure.org"}}]
      [:put {:fhir/type :fhir/Observation :id "2"
             :value
             #fhir/Quantity
              {:value #fhir/decimal 100M
               :code #fhir/code "kg"
               :system #fhir/uri "http://unitsofmeasure.org"}}]]]

    (doseq [handling ["strict" "lenient"]
            value ["ge70" " ge70" "ge70 " "ge 70" " ge 70 "]]
      (let [{:keys [status] {[first-entry] :entry :as body} :body}
            @(handler
              {::reitit/match (match-of "Observation")
               :headers {"prefer" (str "handling=" handling)}
               :params {"value-quantity" value}})]

        (is (= 200 status))

        (testing "the body contains a bundle"
          (is (= :fhir/Bundle (:fhir/type body))))

        (testing "the bundle type is searchset"
          (is (= #fhir/code "searchset" (:type body))))

        (testing "the total count is 2"
          (is (= #fhir/unsignedInt 2 (:total body))))

        (testing "the bundle contains two entries"
          (is (= 2 (count (:entry body)))))

        (testing "the entry has the right fullUrl"
          (is (= (str base-url context-path "/Observation/1")
                 (-> first-entry :fullUrl :value))))

        (testing "the entry has the right resources"
          (given (:resource first-entry)
            :fhir/type := :fhir/Observation
            :id := "1")
          (given (-> body :entry second :resource)
            :fhir/type := :fhir/Observation
            :id := "2"))))))

(deftest handler-has-search-test
  (with-handler [handler]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]
      [:put {:fhir/type :fhir/Patient :id "1"}]
      [:put {:fhir/type :fhir/Observation :id "0"
             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:system #fhir/uri "http://loinc.org"
                  :code #fhir/code "8480-6"}]}
             :value
             #fhir/Quantity
              {:value #fhir/decimal 130M
               :code #fhir/code "mm[Hg]"
               :system #fhir/uri "http://unitsofmeasure.org"}}]
      [:put {:fhir/type :fhir/Observation :id "1"
             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:system #fhir/uri "http://loinc.org"
                  :code #fhir/code "8480-6"}]}
             :value
             #fhir/Quantity
              {:value #fhir/decimal 150M
               :code #fhir/code "mm[Hg]"
               :system #fhir/uri "http://unitsofmeasure.org"}}]
      [:put {:fhir/type :fhir/Observation :id "2"
             :subject #fhir/Reference{:reference #fhir/string "Patient/1"}
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:system #fhir/uri "http://loinc.org"
                  :code #fhir/code "8480-6"}]}
             :value
             #fhir/Quantity
              {:value #fhir/decimal 100M
               :code #fhir/code "mm[Hg]"
               :system #fhir/uri "http://unitsofmeasure.org"}}]]]

    (doseq [handling ["strict" "lenient"]]
      (let [{:keys [status] {[first-entry] :entry :as body} :body}
            @(handler
              {:headers {"prefer" (str "handling=" handling)}
               :params {"_has:Observation:patient:code-value-quantity" "8480-6$ge130"}})]

        (is (= 200 status))

        (testing "the body contains a bundle"
          (is (= :fhir/Bundle (:fhir/type body))))

        (testing "the bundle type is searchset"
          (is (= #fhir/code "searchset" (:type body))))

        (testing "the total count is 1"
          (is (= #fhir/unsignedInt 1 (:total body))))

        (testing "the bundle contains one entry"
          (is (= 1 (count (:entry body)))))

        (testing "the entry has the right fullUrl"
          (is (= (str base-url context-path "/Patient/0")
                 (-> first-entry :fullUrl :value))))

        (testing "the entry has the right resource"
          (given (:resource first-entry)
            :fhir/type := :fhir/Patient
            :id := "0"))))))

(deftest handler-patient-identifier-search-test
  (with-handler [handler]
    [[[:put {:fhir/type :fhir/Patient :id "0"
             :identifier [#fhir/Identifier{:value #fhir/string "0"}]}]
      [:put {:fhir/type :fhir/Patient :id "1"
             :identifier [#fhir/Identifier{:value #fhir/string "1"}]}]]]

    (doseq [handling ["strict" "lenient"]]
      (let [{:keys [status] {[first-entry] :entry :as body} :body}
            @(handler
              {:headers {"prefer" (str "handling=" handling)}
               :params {"identifier" "0"}})]

        (is (= 200 status))

        (testing "the body contains a bundle"
          (is (= :fhir/Bundle (:fhir/type body))))

        (testing "the bundle type is searchset"
          (is (= #fhir/code "searchset" (:type body))))

        (testing "the total count is 1"
          (is (= #fhir/unsignedInt 1 (:total body))))

        (testing "the bundle contains one entry"
          (is (= 1 (count (:entry body)))))

        (testing "the entry has the right fullUrl"
          (is (= (str base-url context-path "/Patient/0")
                 (-> first-entry :fullUrl :value))))

        (testing "the entry has the right resource"
          (given (:resource first-entry)
            [:identifier 0 :value] := #fhir/string "0"))))))

(deftest handler-patient-language-search-test
  (with-handler [handler]
    [[[:put {:fhir/type :fhir/Patient :id "0"
             :communication
             [{:fhir/type :fhir.Patient/communication
               :language
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "urn:ietf:bcp:47"
                    :code #fhir/code "de"}]}}
              {:fhir/type :fhir.Patient/communication
               :language
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "urn:ietf:bcp:47"
                    :code #fhir/code "en"}]}}]}]
      [:put {:fhir/type :fhir/Patient :id "1"
             :communication
             [{:fhir/type :fhir.Patient/communication
               :language
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "urn:ietf:bcp:47"
                    :code #fhir/code "de"}]}}]}]]]

    (doseq [handling ["strict" "lenient"]]
      (let [{:keys [status] {[first-entry] :entry :as body} :body}
            @(handler
              {:headers {"prefer" (str "handling=" handling)}
               :params {"language" ["de" "en"]}})]

        (is (= 200 status))

        (testing "the body contains a bundle"
          (is (= :fhir/Bundle (:fhir/type body))))

        (testing "the bundle type is searchset"
          (is (= #fhir/code "searchset" (:type body))))

        (testing "the total count is 1"
          (is (= #fhir/unsignedInt 1 (:total body))))

        (testing "the bundle contains one entry"
          (is (= 1 (count (:entry body)))))

        (testing "the entry has the right fullUrl"
          (is (= (str base-url context-path "/Patient/0")
                 (-> first-entry :fullUrl :value))))

        (testing "the entry has the right resource"
          (is (= "0" (-> body :entry first :resource :id))))))))

(deftest handler-library-title-search-test
  (with-handler [handler]
    [[[:put {:fhir/type :fhir/Library :id "0" :title #fhir/string "ab"}]
      [:put {:fhir/type :fhir/Library :id "1" :title #fhir/string "b"}]]]

    (doseq [handling ["strict" "lenient"]]
      (let [{:keys [status] {[first-entry] :entry :as body} :body}
            @(handler
              {::reitit/match (match-of "Library")
               :headers {"prefer" (str "handling=" handling)}
               :params {"title" "A"}})]

        (is (= 200 status))

        (testing "the body contains a bundle"
          (is (= :fhir/Bundle (:fhir/type body))))

        (testing "the bundle type is searchset"
          (is (= #fhir/code "searchset" (:type body))))

        (testing "the bundle contains one entry"
          (is (= 1 (count (:entry body)))))

        (testing "the entry has the right fullUrl"
          (is (= (str base-url context-path "/Library/0")
                 (-> first-entry :fullUrl :value))))

        (testing "the entry has the right resource"
          (given (:resource first-entry)
            :fhir/type := :fhir/Library
            :id := "0"))))))

(deftest handler-measure-report-measure-search-test
  (with-handler [handler]
    [[[:put {:fhir/type :fhir/MeasureReport :id "0"
             :measure #fhir/canonical "http://server.com/Measure/0"}]]
     [[:put {:fhir/type :fhir/MeasureReport :id "1"
             :measure #fhir/canonical "http://server.com/Measure/1"}]]]

    (doseq [handling ["strict" "lenient"]]
      (let [{:keys [status] {[first-entry] :entry :as body} :body}
            @(handler
              {::reitit/match (match-of "MeasureReport")
               :headers {"prefer" (str "handling=" handling)}
               :params {"measure" "http://server.com/Measure/0"}})]

        (is (= 200 status))

        (testing "the body contains a bundle"
          (is (= :fhir/Bundle (:fhir/type body))))

        (testing "the bundle type is searchset"
          (is (= #fhir/code "searchset" (:type body))))

        (testing "the total count is 1"
          (is (= #fhir/unsignedInt 1 (:total body))))

        (testing "the bundle contains one entry"
          (is (= 1 (count (:entry body)))))

        (testing "the entry has the right fullUrl"
          (is (= (str base-url context-path "/MeasureReport/0")
                 (-> first-entry :fullUrl :value))))

        (testing "the entry has the right resource"
          (given (:resource first-entry)
            :measure := #fhir/canonical "http://server.com/Measure/0"))))))

(deftest handler-list-item-search-test
  (with-handler [handler]
    [[[:put {:fhir/type :fhir/List :id "id-123058"
             :entry
             [{:fhir/type :fhir.List/entry
               :item
               #fhir/Reference
                {:identifier
                 #fhir/Identifier
                  {:system #fhir/uri "system-122917"
                   :value #fhir/string "value-122931"}}}]}]
      [:put {:fhir/type :fhir/List :id "id-143814"
             :entry
             [{:fhir/type :fhir.List/entry
               :item
               #fhir/Reference
                {:identifier
                 #fhir/Identifier
                  {:system #fhir/uri "system-122917"
                   :value #fhir/string "value-143818"}}}]}]]]

    (doseq [handling ["strict" "lenient"]]
      (let [{:keys [status] {[first-entry] :entry :as body} :body}
            @(handler
              {::reitit/match (match-of "List")
               :headers {"prefer" (str "handling=" handling)}
               :params {"item:identifier" "system-122917|value-143818"}})]

        (is (= 200 status))

        (testing "the body contains a bundle"
          (is (= :fhir/Bundle (:fhir/type body))))

        (testing "the bundle type is searchset"
          (is (= #fhir/code "searchset" (:type body))))

        (testing "the total count is 1"
          (is (= #fhir/unsignedInt 1 (:total body))))

        (testing "the bundle contains one entry"
          (is (= 1 (count (:entry body)))))

        (testing "the entry has the right fullUrl"
          (is (= (str base-url context-path "/List/id-143814")
                 (-> first-entry :fullUrl :value))))

        (testing "the entry has the right resource"
          (given (:resource first-entry)
            :id := "id-143814"))))))

(deftest handler-observation-combo-code-value-quantity-search-test
  (with-handler [handler _ page-id-cipher]
    [[[:put {:fhir/type :fhir/Observation :id "id-121049"
             :component
             [{:fhir/type :fhir.Observation/component
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "http://loinc.org"
                    :code #fhir/code "8480-6"}]}
               :value
               #fhir/Quantity
                {:value #fhir/decimal 140M
                 :system #fhir/uri "http://unitsofmeasure.org"
                 :code #fhir/code "mm[Hg]"}}
              {:fhir/type :fhir.Observation/component
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "http://loinc.org"
                    :code #fhir/code "8462-4"}]}
               :value
               #fhir/Quantity
                {:value #fhir/decimal 90M
                 :system #fhir/uri "http://unitsofmeasure.org"
                 :code #fhir/code "mm[Hg]"}}]}]]
     [[:put {:fhir/type :fhir/Observation :id "id-123130"
             :component
             [{:fhir/type :fhir.Observation/component
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "http://loinc.org"
                    :code #fhir/code "8480-6"}]}
               :value
               #fhir/Quantity
                {:value #fhir/decimal 150M
                 :system #fhir/uri "http://unitsofmeasure.org"
                 :code #fhir/code "mm[Hg]"}}
              {:fhir/type :fhir.Observation/component
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "http://loinc.org"
                    :code #fhir/code "8462-4"}]}
               :value
               #fhir/Quantity
                {:value #fhir/decimal 100M
                 :system #fhir/uri "http://unitsofmeasure.org"
                 :code #fhir/code "mm[Hg]"}}]}]]]

    (doseq [handling ["strict" "lenient"]]
      (let [{:keys [status body]}
            @(handler
              {::reitit/match (match-of "Observation")
               :headers {"prefer" (str "handling=" handling)}
               :params
               {"combo-code-value-quantity"
                ["http://loinc.org|8480-6$ge140|mm[Hg]"
                 "http://loinc.org|8462-4$ge90|mm[Hg]"]
                "_count" "1"}})]

        (is (= 200 status))

        (testing "the body contains a bundle"
          (is (= :fhir/Bundle (:fhir/type body))))

        (testing "the bundle type is searchset"
          (is (= #fhir/code "searchset" (:type body))))

        (testing "the bundle contains one entry"
          (is (= 1 (count (:entry body)))))

        (testing "has no previous link"
          (is (nil? (link-url body "previous"))))

        (testing "has a next link with search params"
          (is (= (page-url page-id-cipher "Observation"
                           {"combo-code-value-quantity"
                            ["http://loinc.org|8480-6$ge140|mm[Hg]"
                             "http://loinc.org|8462-4$ge90|mm[Hg]"]
                            "_count" "1" "__t" "2"
                            "__page-id" "id-123130" "__page-id-stack" [""]})
                 (link-url body "next"))))))))

(deftest handler-duplicate-or-search-parameters-have-no-effect-#293-test
  (with-handler [handler]
    [[[:put {:fhir/type :fhir/Condition :id "0"
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:system #fhir/uri "http://fhir.de/CodeSystem/dimdi/icd-10-gm"
                  :code #fhir/code "C71.4"}]}}]]]

    (doseq [handling ["strict" "lenient"]]
      (let [{:keys [status] {[first-entry] :entry :as body} :body}
            @(handler
              {::reitit/match (match-of "Condition")
               :headers {"prefer" (str "handling=" handling)}
               :params {"code" "C71.4,C71.4"}})]

        (is (= 200 status))

        (testing "the body contains a bundle"
          (is (= :fhir/Bundle (:fhir/type body))))

        (testing "the bundle type is searchset"
          (is (= #fhir/code "searchset" (:type body))))

        (testing "the total count is 1"
          (is (= #fhir/unsignedInt 1 (:total body))))

        (testing "the bundle contains one entry"
          (is (= 1 (count (:entry body)))))

        (testing "the entry has the right fullUrl"
          (is (= (str base-url context-path "/Condition/0")
                 (-> first-entry :fullUrl :value))))

        (testing "the entry has the right resource"
          (given (:resource first-entry)
            [:code :coding 0 :code] := #fhir/code "C71.4"))

        (testing "the self link holds the value once"
          (is (= (str base-url context-path "/Condition?code=C71.4&_count=50")
                 (link-url body "self"))))))))

(deftest handler-paging-works-with-or-search-parameters-test
  (with-handler [handler _ page-id-cipher]
    [[[:put {:fhir/type :fhir/Condition :id "0"
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:code #fhir/code "0"}]}}]
      [:put {:fhir/type :fhir/Condition :id "2"
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:code #fhir/code "0"}]}}]
      [:put {:fhir/type :fhir/Condition :id "1"
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:code #fhir/code "1"}]}}]]]

    (doseq [handling ["strict" "lenient"]]
      (let [{:keys [status] {[first-entry] :entry :as body} :body}
            @(handler
              {::reitit/match (page-match-of "Condition")
               :headers {"prefer" (str "handling=" handling)}
               :path-params (page-path-params page-id-cipher {"code" "0,1" "_count" "2"
                                                              "__t" "1" "__page-id" "2"})})]

        (is (= 200 status))

        (testing "the body contains a bundle"
          (is (= :fhir/Bundle (:fhir/type body))))

        (testing "the bundle type is searchset"
          (is (= #fhir/code "searchset" (:type body))))

        (testing "the bundle contains one entry"
          (is (= 1 (count (:entry body)))))

        (testing "the entry has the right fullUrl"
          (is (= (str base-url context-path "/Condition/2")
                 (-> first-entry :fullUrl :value))))))))

(deftest handler-forward-chaining-test
  (with-handler [handler]
    [[[:put {:fhir/type :fhir/Encounter
             :id "0"
             :diagnosis
             [{:fhir/type :fhir.Encounter/diagnosis
               :condition
               #fhir/Reference{:reference #fhir/string "Condition/0"}}
              {:fhir/type :fhir.Encounter/diagnosis
               :condition
               #fhir/Reference{:reference #fhir/string "Condition/2"}}]}]
      [:put {:fhir/type :fhir/Encounter
             :id "1"
             :diagnosis
             [{:fhir/type :fhir.Encounter/diagnosis
               :condition
               #fhir/Reference{:reference #fhir/string "Condition/1"}}]}]
      [:put {:fhir/type :fhir/Condition
             :id "0"
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding{:code #fhir/code "foo"}]}}]
      [:put {:fhir/type :fhir/Condition
             :id "1"
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding{:code #fhir/code "bar"}]}}]
      [:put {:fhir/type :fhir/Condition
             :id "2"
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding{:code #fhir/code "foo"}]}}]]]

    (testing "success"
      (let [{:keys [status] {[first-entry] :entry :as body} :body}
            @(handler
              {::reitit/match (match-of "Encounter")
               :params {"diagnosis:Condition.code" "foo"}})]

        (is (= 200 status))

        (testing "the body contains a bundle"
          (is (= :fhir/Bundle (:fhir/type body))))

        (testing "the bundle type is searchset"
          (is (= #fhir/code "searchset" (:type body))))

        (testing "the bundle contains one entry"
          (is (= 1 (count (:entry body)))))

        (testing "the entry has the right fullUrl"
          (is (= (str base-url context-path "/Encounter/0")
                 (-> first-entry :fullUrl :value))))))

    (testing "ambiguous type"
      (let [{:keys [status body]}
            @(handler
              {::reitit/match (match-of "Encounter")
               :headers {"prefer" "handling=strict"}
               :params {"diagnosis.code" "foo"}})]

        (is (= 400 status))

        (given body
          :fhir/type := :fhir/OperationOutcome
          [:issue 0 :severity] := #fhir/code "error"
          [:issue 0 :code] := #fhir/code "invalid"
          [:issue 0 :diagnostics] := #fhir/string "Ambiguous target types `Condition, Procedure` in the chain `diagnosis.code`. Please use a modifier to constrain the type.")))))

(def ^:private icd-10-gm-vcl
  "http://fhir.org/VCL?v1=(http://fhir.de/CodeSystem/bfarm/icd-10-gm)concept<<C69-C72")

(def ^:private empty-vcl
  "http://fhir.org/VCL?v1=(http://fhir.de/CodeSystem/bfarm/icd-10-gm)concept<C73")

(def ^:private icd-10-gm-expanded-clauses
  [["code"
    "http://fhir.de/CodeSystem/bfarm/icd-10-gm|C69"
    "http://fhir.de/CodeSystem/bfarm/icd-10-gm|C69-C72"
    "http://fhir.de/CodeSystem/bfarm/icd-10-gm|C69.4"
    "http://fhir.de/CodeSystem/bfarm/icd-10-gm|C71"
    "http://fhir.de/CodeSystem/bfarm/icd-10-gm|C71.4"]])

(deftest handler-token-in-test
  (with-handler [handler _ page-id-cipher]
    [[[:put {:fhir/type :fhir/CodeSystem :id "0"
             :url #fhir/uri "http://fhir.de/CodeSystem/bfarm/icd-10-gm"
             :content #fhir/code "fragment"
             :concept
             [{:fhir/type :fhir.CodeSystem/concept
               :code #fhir/code "C69-C72"}
              {:fhir/type :fhir.CodeSystem/concept
               :code #fhir/code "C69"
               :property
               [{:fhir/type :fhir.CodeSystem.concept/property
                 :code #fhir/code "parent"
                 :value #fhir/code "C69-C72"}]}
              {:fhir/type :fhir.CodeSystem/concept
               :code #fhir/code "C71"
               :property
               [{:fhir/type :fhir.CodeSystem.concept/property
                 :code #fhir/code "parent"
                 :value #fhir/code "C69-C72"}]}
              {:fhir/type :fhir.CodeSystem/concept
               :code #fhir/code "C69.4"
               :property
               [{:fhir/type :fhir.CodeSystem.concept/property
                 :code #fhir/code "parent"
                 :value #fhir/code "C69"}]}
              {:fhir/type :fhir.CodeSystem/concept
               :code #fhir/code "C71.4"
               :property
               [{:fhir/type :fhir.CodeSystem.concept/property
                 :code #fhir/code "parent"
                 :value #fhir/code "C71"}]}
              {:fhir/type :fhir.CodeSystem/concept
               :code #fhir/code "C73-C75"}
              {:fhir/type :fhir.CodeSystem/concept
               :code #fhir/code "C73"
               :property
               [{:fhir/type :fhir.CodeSystem.concept/property
                 :code #fhir/code "parent"
                 :value #fhir/code "C73-C75"}]}]}]]
     [[:put {:fhir/type :fhir/Patient :id "0"}]
      [:put {:fhir/type :fhir/Condition :id "0"
             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:system #fhir/uri "http://fhir.de/CodeSystem/bfarm/icd-10-gm"
                  :code #fhir/code "C71.4"}]}}]
      [:put {:fhir/type :fhir/Condition :id "1"
             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
      [:put {:fhir/type :fhir/Condition :id "2"
             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:system #fhir/uri "http://fhir.de/CodeSystem/bfarm/icd-10-gm"
                  :code #fhir/code "C69.4"}]}}]
      [:put {:fhir/type :fhir/Condition :id "3"
             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:system #fhir/uri "http://fhir.de/CodeSystem/bfarm/icd-10-gm"
                  :code #fhir/code "C73"}]}}]]]

    (testing "success"
      (let [{:keys [status] {[first-entry second-entry] :entry :as body} :body}
            @(handler
              {::reitit/match (match-of "Condition")
               :params {"code:in" "http://fhir.org/VCL?v1=(http://fhir.de/CodeSystem/bfarm/icd-10-gm)concept<<C69-C72"}})]

        (is (= 200 status))

        (testing "the body contains a bundle"
          (is (= :fhir/Bundle (:fhir/type body))))

        (testing "the bundle type is searchset"
          (is (= #fhir/code "searchset" (:type body))))

        (testing "the bundle contains one entry"
          (is (= 2 (count (:entry body)))))

        (testing "the first entry has the right fullUrl"
          (is (= (str base-url context-path "/Condition/0")
                 (-> first-entry :fullUrl :value))))

        (testing "the second entry has the right fullUrl"
          (is (= (str base-url context-path "/Condition/2")
                 (-> second-entry :fullUrl :value))))

        (testing "the self link keeps the value set"
          (is (= (str base-url context-path "/Condition?code%3Ain=" (codec/url-encode icd-10-gm-vcl) "&_count=50")
                 (link-url body "self"))))))

    (testing "paging"
      (let [{:keys [status] :as response}
            @(handler
              {::reitit/match (match-of "Condition")
               :params {"code:in" icd-10-gm-vcl "_count" "1"}})
            next-link (link-url (:body response) "next")]

        (is (= 200 status))

        (testing "the first page contains the first condition"
          (given (:body response)
            [:entry count] := 1
            [:entry 0 :resource :id] := "0"))

        (testing "the next link carries a token of the expanded clauses and the value set"
          (is (= (page-url page-id-cipher "Condition"
                           {"__token" (page-store-hash/encode (:hash (page-store-hash/hash-clauses icd-10-gm-expanded-clauses)))
                            "code:in" [icd-10-gm-vcl]
                            "_count" "1" "__t" "2" "__page-id" "2" "__page-id-stack" [""]})
                 next-link)))

        (testing "the next page contains the second condition"
          (let [{:keys [status body]}
                @(handler
                  {::reitit/match (page-match-of "Condition")
                   :path-params {:page-id (last (str/split next-link #"/"))}})]

            (is (= 200 status))

            (given body
              [:entry count] := 1
              [:entry 0 :resource :id] := "2")

            (testing "the previous link keeps the token and the value set"
              (is (= (page-url page-id-cipher "Condition"
                               {"__token" (page-store-hash/encode (:hash (page-store-hash/hash-clauses icd-10-gm-expanded-clauses)))
                                "code:in" [icd-10-gm-vcl]
                                "_count" "1" "__t" "2"})
                     (link-url body "previous"))))))))

    (testing "summary count"
      (let [{:keys [status body]}
            @(handler
              {::reitit/match (match-of "Condition")
               :params {"code:in" icd-10-gm-vcl "_summary" "count"}})]

        (is (= 200 status))

        (given body
          :total := #fhir/unsignedInt 2
          [:link 0 :url] := (type/uri (str base-url context-path "/Condition?code%3Ain=" (codec/url-encode icd-10-gm-vcl) "&_summary=count&_count=50")))))

    (testing "empty value set"
      (doseq [params [{"code:in" empty-vcl}
                      {"code:in" empty-vcl "_summary" "count"}]]
        (let [{:keys [status body]}
              @(handler
                {::reitit/match (match-of "Condition")
                 :params params})]

          (is (= 200 status))

          (given body
            :total := #fhir/unsignedInt 0
            :entry := nil
            [:link 0 :relation] := #fhir/string "self"))))))

(deftest handler-include-resources-test
  (testing "direct include"
    (with-handler [handler]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

      (let [{:keys [status body]}
            @(handler
              {::reitit/match (match-of "Observation")
               :params {"_include" "Observation:subject"}})]

        (is (= 200 status))

        (testing "the body contains a bundle"
          (is (= :fhir/Bundle (:fhir/type body))))

        (testing "the bundle type is searchset"
          (is (= #fhir/code "searchset" (:type body))))

        (testing "the total count is 1"
          (is (= #fhir/unsignedInt 1 (:total body))))

        (testing "has a self link"
          (is (= (str base-url context-path "/Observation?_include=Observation%3Asubject&_count=50")
                 (link-url body "self"))))

        (testing "has no first link"
          (is (nil? (link-url body "first"))))

        (testing "has no previous link"
          (is (nil? (link-url body "previous"))))

        (testing "the bundle contains two entries"
          (is (= 2 (count (:entry body)))))

        (testing "the first entry is the matched Observation"
          (given (-> body :entry first)
            [:fullUrl :value] := (str base-url context-path "/Observation/0")
            [:resource :fhir/type] := :fhir/Observation
            [:search :mode] := #fhir/code "match"))

        (testing "the second entry is the included Patient"
          (given (-> body :entry second)
            [:fullUrl :value] := (str base-url context-path "/Patient/0")
            [:resource :fhir/type] := :fhir/Patient
            [:search :mode] := #fhir/code "include"))))

    (testing "with non-matching target type"
      (with-handler [handler]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]
          [:put {:fhir/type :fhir/Observation :id "0"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

        (let [{:keys [status body]}
              @(handler
                {::reitit/match (match-of "Observation")
                 :params {"_include" "Observation:subject:Group"}})]

          (is (= 200 status))

          (testing "the body contains a bundle"
            (is (= :fhir/Bundle (:fhir/type body))))

          (testing "the bundle type is searchset"
            (is (= #fhir/code "searchset" (:type body))))

          (testing "the total count is 1"
            (is (= #fhir/unsignedInt 1 (:total body))))

          (testing "the bundle contains one entry"
            (is (= 1 (count (:entry body)))))

          (testing "the first entry is the matched Observation"
            (given (-> body :entry first)
              [:fullUrl :value] := (str base-url context-path "/Observation/0")
              [:resource :fhir/type] := :fhir/Observation
              [:search :mode] := #fhir/code "match")))))

    (testing "includes don't appear twice"
      (with-handler [handler]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]
          [:put {:fhir/type :fhir/Observation :id "1"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
          [:put {:fhir/type :fhir/Observation :id "2"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

        (let [{:keys [status body]}
              @(handler
                {::reitit/match (match-of "Observation")
                 :params {"_include" "Observation:subject"}})]

          (is (= 200 status))

          (testing "the body contains a bundle"
            (is (= :fhir/Bundle (:fhir/type body))))

          (testing "the bundle type is searchset"
            (is (= #fhir/code "searchset" (:type body))))

          (testing "the total count is 2"
            (is (= #fhir/unsignedInt 2 (:total body))))

          (testing "the bundle contains three entries"
            (is (= 3 (count (:entry body)))))

          (testing "the first entry is the first matched Observation"
            (given (-> body :entry first)
              [:fullUrl :value] := (str base-url context-path "/Observation/1")
              [:resource :fhir/type] := :fhir/Observation
              [:search :mode] := #fhir/code "match"))

          (testing "the second entry is the second matched Observation"
            (given (-> body :entry second)
              [:fullUrl :value] := (str base-url context-path "/Observation/2")
              [:resource :fhir/type] := :fhir/Observation
              [:search :mode] := #fhir/code "match"))

          (testing "the third entry is the included Patient"
            (given (-> body :entry (nth 2))
              [:fullUrl :value] := (str base-url context-path "/Patient/0")
              [:resource :fhir/type] := :fhir/Patient
              [:search :mode] := #fhir/code "include")))))

    (testing "a match that is also an include is removed from the includes"
      (with-handler [handler]
        [[[:put {:fhir/type :fhir/Observation :id "0"
                 :hasMember [#fhir/Reference{:reference #fhir/string "Observation/1"}]}]
          [:put {:fhir/type :fhir/Observation :id "1"}]]]

        (let [{:keys [status body]}
              @(handler
                {::reitit/match (match-of "Observation")
                 :params {"_include" "Observation:has-member"}})]

          (is (= 200 status))

          (testing "the total count is 2"
            (is (= #fhir/unsignedInt 2 (:total body))))

          (testing "the bundle contains only two entries because Observation/1
                    is already a match and is therefore removed from the
                    includes"
            (is (= 2 (count (:entry body)))))

          (testing "the first entry is the first matched Observation"
            (given (-> body :entry first)
              [:fullUrl :value] := (str base-url context-path "/Observation/0")
              [:resource :fhir/type] := :fhir/Observation
              [:search :mode] := #fhir/code "match"))

          (testing "the second entry is the second matched Observation"
            (given (-> body :entry second)
              [:fullUrl :value] := (str base-url context-path "/Observation/1")
              [:resource :fhir/type] := :fhir/Observation
              [:search :mode] := #fhir/code "match")))))

    (testing "two includes"
      (with-handler [handler]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]
          [:put {:fhir/type :fhir/Encounter :id "1"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
          [:put {:fhir/type :fhir/Observation :id "2"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
                 :encounter #fhir/Reference{:reference #fhir/string "Encounter/1"}}]]]

        (let [{:keys [status body]}
              @(handler
                {::reitit/match (match-of "Observation")
                 :params
                 {"_include" ["Observation:subject" "Observation:encounter"]}})
              includes (sorted-includes body)]

          (is (= 200 status))

          (testing "the body contains a bundle"
            (is (= :fhir/Bundle (:fhir/type body))))

          (testing "the bundle type is searchset"
            (is (= #fhir/code "searchset" (:type body))))

          (testing "the total count is 1"
            (is (= #fhir/unsignedInt 1 (:total body))))

          (testing "the bundle contains three entries"
            (is (= 3 (count (:entry body)))))

          (testing "the first entry is the matched Observation"
            (given (-> body :entry first)
              [:fullUrl :value] := (str base-url context-path "/Observation/2")
              [:resource :fhir/type] := :fhir/Observation
              [:search :mode] := #fhir/code "match"))

          (testing "the first include is the included Encounter"
            (given (first includes)
              [:fullUrl :value] := (str base-url context-path "/Encounter/1")
              [:resource :fhir/type] := :fhir/Encounter
              [:search :mode] := #fhir/code "include"))

          (testing "the second include is the included Patient"
            (given (second includes)
              [:fullUrl :value] := (str base-url context-path "/Patient/0")
              [:resource :fhir/type] := :fhir/Patient
              [:search :mode] := #fhir/code "include")))))

    (testing "with paging"
      (with-handler [handler _ page-id-cipher]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]
          [:put {:fhir/type :fhir/Observation :id "1"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
          [:put {:fhir/type :fhir/Patient :id "2"}]
          [:put {:fhir/type :fhir/Observation :id "3"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/2"}}]]]

        (let [{:keys [status body]}
              @(handler
                {::reitit/match (match-of "Observation")
                 :params {"_include" "Observation:subject" "_count" "1"}})]

          (is (= 200 status))

          (testing "the body contains a bundle"
            (is (= :fhir/Bundle (:fhir/type body))))

          (testing "the bundle type is searchset"
            (is (= #fhir/code "searchset" (:type body))))

          (testing "the total count is 2"
            (is (= #fhir/unsignedInt 2 (:total body))))

          (testing "has no previous link"
            (is (nil? (link-url body "previous"))))

          (testing "has a next link"
            (is (= (page-url page-id-cipher "Observation"
                             {"_include" ["Observation:subject"]
                              "_count" "1" "__t" "1"
                              "__page-id" "3" "__page-id-stack" [""]})
                   (link-url body "next"))))

          (testing "the bundle contains two entries"
            (is (= 2 (count (:entry body)))))

          (testing "the first entry is the matched Observation"
            (given (-> body :entry first)
              [:fullUrl :value] := (str base-url context-path "/Observation/1")
              [:resource :fhir/type] := :fhir/Observation
              [:search :mode] := #fhir/code "match"))

          (testing "the second entry is the included Patient"
            (given (-> body :entry second)
              [:fullUrl :value] := (str base-url context-path "/Patient/0")
              [:resource :fhir/type] := :fhir/Patient
              [:search :mode] := #fhir/code "include"))

          (testing "second page"
            (let [{:keys [status body]}
                  @(handler
                    {::reitit/match (match-of "Observation")
                     :params {"_include" "Observation:subject" "_count" "2"}
                     :blaze/paging-params {"__t" "1" "__page-id" "3"}})]

              (is (= 200 status))

              (testing "the body contains a bundle"
                (is (= :fhir/Bundle (:fhir/type body))))

              (testing "the bundle type is searchset"
                (is (= #fhir/code "searchset" (:type body))))

              (testing "the total count is 2"
                (is (= #fhir/unsignedInt 2 (:total body))))

              (testing "has a self link"
                (is (= (str base-url context-path "/Observation?_include=Observation%3Asubject&_count=2")
                       (link-url body "self"))))

              (testing "has a first link"
                (is (= (page-url page-id-cipher "Observation"
                                 {"_include" ["Observation:subject"]
                                  "_count" "2" "__t" "1"})
                       (link-url body "first"))))

              (testing "has no previous link"
                (is (nil? (link-url body "previous"))))

              (testing "the bundle contains two entries"
                (is (= 2 (count (:entry body)))))

              (testing "the first entry is the matched Observation"
                (given (-> body :entry first)
                  [:fullUrl :value] := (str base-url context-path "/Observation/3")
                  [:resource :fhir/type] := :fhir/Observation
                  [:search :mode] := #fhir/code "match"))

              (testing "the second entry is the included Patient"
                (given (-> body :entry second)
                  [:fullUrl :value] := (str base-url context-path "/Patient/2")
                  [:resource :fhir/type] := :fhir/Patient
                  [:search :mode] := #fhir/code "include"))))))))

  (testing "iterative include"
    (with-handler [handler]
      [[[:put {:fhir/type :fhir/MedicationStatement :id "0"
               :medication
               #fhir/Reference
                {:reference #fhir/string "Medication/0"}}]
        [:put {:fhir/type :fhir/Medication :id "0"
               :manufacturer
               #fhir/Reference
                {:reference #fhir/string "Organization/0"}}]
        [:put {:fhir/type :fhir/Organization :id "0"}]]]

      (let [{:keys [status body]}
            @(handler
              {::reitit/match (match-of "MedicationStatement")
               :params
               {"_include" "MedicationStatement:medication"
                "_include:iterate" "Medication:manufacturer"}})
            includes (sorted-includes body)]

        (is (= 200 status))

        (testing "the body contains a bundle"
          (is (= :fhir/Bundle (:fhir/type body))))

        (testing "the bundle type is searchset"
          (is (= #fhir/code "searchset" (:type body))))

        (testing "the total count is 1"
          (is (= #fhir/unsignedInt 1 (:total body))))

        (testing "the bundle contains three entries"
          (is (= 3 (count (:entry body)))))

        (testing "the first entry is the matched MedicationStatement"
          (given (-> body :entry first)
            [:fullUrl :value] := (str base-url context-path "/MedicationStatement/0")
            [:resource :fhir/type] := :fhir/MedicationStatement
            [:search :mode] := #fhir/code "match"))

        (testing "the first include is the included Medication"
          (given (first includes)
            [:fullUrl :value] := (str base-url context-path "/Medication/0")
            [:resource :fhir/type] := :fhir/Medication
            [:search :mode] := #fhir/code "include"))

        (testing "the second include is the included Organization"
          (given (second includes)
            [:fullUrl :value] := (str base-url context-path "/Organization/0")
            [:resource :fhir/type] := :fhir/Organization
            [:search :mode] := #fhir/code "include")))))

  (testing "revinclude and iterative include"
    (with-handler [handler]
      [[[:put {:fhir/type :fhir/Practitioner :id "0"}]
        [:put {:fhir/type :fhir/PractitionerRole :id "0"
               :organization
               #fhir/Reference
                {:reference #fhir/string "Organization/0"}
               :practitioner
               #fhir/Reference
                {:reference #fhir/string "Practitioner/0"}}]
        [:put {:fhir/type :fhir/Organization :id "0"}]]]

      (let [{:keys [status body]}
            @(handler
              {::reitit/match (match-of "Practitioner")
               :params
               {"_revinclude" "PractitionerRole:practitioner"
                "_include:iterate" "PractitionerRole:organization"}})
            includes (sorted-includes body)]

        (is (= 200 status))

        (testing "the body contains a bundle"
          (is (= :fhir/Bundle (:fhir/type body))))

        (testing "the bundle type is searchset"
          (is (= #fhir/code "searchset" (:type body))))

        (testing "the total count is 1"
          (is (= #fhir/unsignedInt 1 (:total body))))

        (testing "the bundle contains three entries"
          (is (= 3 (count (:entry body)))))

        (testing "the first entry is the matched Practitioner"
          (given (-> body :entry first)
            [:fullUrl :value] := (str base-url context-path "/Practitioner/0")
            [:resource :fhir/type] := :fhir/Practitioner
            [:search :mode] := #fhir/code "match"))

        (testing "the first include is the included Organization"
          (given (first includes)
            [:fullUrl :value] := (str base-url context-path "/Organization/0")
            [:resource :fhir/type] := :fhir/Organization
            [:search :mode] := #fhir/code "include"))

        (testing "the second include is the included PractitionerRole"
          (given (second includes)
            [:fullUrl :value] := (str base-url context-path "/PractitionerRole/0")
            [:resource :fhir/type] := :fhir/PractitionerRole
            [:search :mode] := #fhir/code "include")))))

  (testing "too many resources"
    (with-handler [handler]
      [(into
        [[:put {:fhir/type :fhir/Patient :id "0"}]]
        (map (fn [i]
               [:put {:fhir/type :fhir/Observation :id (str i)
                      :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]))
        (range 10001))]

      (let [{:keys [status body]}
            @(handler
              {::reitit/match (match-of "Patient")
               :params
               {"_revinclude" "Observation:subject"}})]

        (is (= 409 status))

        (given body
          :fhir/type := :fhir/OperationOutcome
          [:issue 0 :severity] := #fhir/code "error"
          [:issue 0 :code] := #fhir/code "too-costly"
          [:issue 0 :diagnostics] := #fhir/string "Inclusion(s) would return more than 10,000 resources which is too costly to output. Please either lower the page size or use $graphql or $graph operations."))))

  (testing "other include error"
    (with-redefs [search-include/add-includes
                  (constantly (ba/conflict "msg-133007"))]
      (with-handler [handler]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

        (let [{:keys [status body]}
              @(handler
                {::reitit/match (match-of "Patient")
                 :params
                 {"_revinclude" "Observation:subject"}})]

          (is (= 409 status))

          (given body
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :diagnostics] := #fhir/string "msg-133007")))))

  (testing "too many resources with page size lowering"
    (with-handler [handler _ page-id-cipher]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Patient :id "1"}]]
       (mapv (fn [i]
               [:put {:fhir/type :fhir/Observation :id (str i)
                      :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}])
             (range 5000))
       (mapv (fn [i]
               [:put {:fhir/type :fhir/Observation :id (str i)
                      :subject #fhir/Reference{:reference #fhir/string "Patient/1"}}])
             (range 5000 10001))]

      (let [{:keys [status body]}
            @(handler
              {::reitit/match (match-of "Patient")
               :params
               {"_revinclude" "Observation:subject"}})]

        (is (= 200 status))

        (testing "the body contains a bundle"
          (is (= :fhir/Bundle (:fhir/type body))))

        (testing "the bundle type is searchset"
          (is (= #fhir/code "searchset" (:type body))))

        (testing "the total count is 2"
          (is (= #fhir/unsignedInt 2 (:total body))))

        (testing "the bundle contains 5001 entries"
          (is (= 5001 (count (:entry body)))))

        (testing "the first entry is the first matched Patient"
          (given (-> body :entry first)
            [:fullUrl :value] := (str base-url context-path "/Patient/0")
            [:resource :fhir/type] := :fhir/Patient
            [:search :mode] := #fhir/code "match"))

        (testing "has a self link with original page-size"
          (is (= (str base-url context-path "/Patient?_revinclude=Observation%3Asubject&_count=50")
                 (link-url body "self"))))

        (testing "has no previous link"
          (is (nil? (link-url body "previous"))))

        (testing "has a next link"
          (is (= (page-url page-id-cipher "Patient"
                           {"_revinclude" ["Observation:subject"]
                            "_count" "50" "__t" "3"
                            "__page-id" "1" "__page-id-stack" [""]})
                 (link-url body "next"))))

        (testing "second page"
          (let [{:keys [status body]}
                @(handler
                  {::reitit/match patient-page-match
                   :path-params
                   (page-path-params
                    page-id-cipher
                    {"_revinclude" "Observation:subject" "_count" "50" "__t" "3" "__page-id" "1" "__page-id-stack" [""]})})]

            (is (= 200 status))

            (testing "the body contains a bundle"
              (is (= :fhir/Bundle (:fhir/type body))))

            (testing "the bundle type is searchset"
              (is (= #fhir/code "searchset" (:type body))))

            (testing "the total count is 2"
              (is (= #fhir/unsignedInt 2 (:total body))))

            (testing "the bundle contains 5002 entries"
              (is (= 5002 (count (:entry body)))))

            (testing "the first entry is the second matched Patient"
              (given (-> body :entry first)
                [:fullUrl :value] := (str base-url context-path "/Patient/1")
                [:resource :fhir/type] := :fhir/Patient
                [:search :mode] := #fhir/code "match"))

            (testing "has a first link"
              (is (= (page-url page-id-cipher "Patient"
                               {"_revinclude" ["Observation:subject"]
                                "_count" "50" "__t" "3"})
                     (link-url body "first"))))

            (testing "has a previous link"
              (is (= (page-url page-id-cipher "Patient"
                               {"_revinclude" ["Observation:subject"]
                                "_count" "50" "__t" "3"})
                     (link-url body "previous")))))))))

  (testing "non-iterative include doesn't work iterative"
    (with-handler [handler]
      [[[:put {:fhir/type :fhir/MedicationStatement :id "0"
               :medication
               #fhir/Reference
                {:reference #fhir/string "Medication/0"}}]
        [:put {:fhir/type :fhir/Medication :id "0"
               :manufacturer
               #fhir/Reference
                {:reference #fhir/string "Organization/0"}}]
        [:put {:fhir/type :fhir/Organization :id "0"}]]]

      (let [{:keys [status body]}
            @(handler
              {::reitit/match (match-of "MedicationStatement")
               :params
               {"_include"
                ["MedicationStatement:medication" "Medication:manufacturer"]}})]

        (is (= 200 status))

        (testing "the body contains a bundle"
          (is (= :fhir/Bundle (:fhir/type body))))

        (testing "the bundle type is searchset"
          (is (= #fhir/code "searchset" (:type body))))

        (testing "the total count is 1"
          (is (= #fhir/unsignedInt 1 (:total body))))

        (testing "the bundle contains two entries"
          (is (= 2 (count (:entry body)))))

        (testing "the first entry is the matched MedicationStatement"
          (given (-> body :entry first)
            [:fullUrl :value] := (str base-url context-path "/MedicationStatement/0")
            [:resource :fhir/type] := :fhir/MedicationStatement
            [:search :mode] := #fhir/code "match"))

        (testing "the second entry is the included Medication"
          (given (-> body :entry second)
            [:fullUrl :value] := (str base-url context-path "/Medication/0")
            [:resource :fhir/type] := :fhir/Medication
            [:search :mode] := #fhir/code "include")))))

  (testing "revinclude"
    (with-handler [handler]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Observation :id "1"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

      (let [{:keys [status body]}
            @(handler
              {:params {"_revinclude" "Observation:subject"}})]

        (is (= 200 status))

        (testing "the body contains a bundle"
          (is (= :fhir/Bundle (:fhir/type body))))

        (testing "the bundle type is searchset"
          (is (= #fhir/code "searchset" (:type body))))

        (testing "the total count is 1"
          (is (= #fhir/unsignedInt 1 (:total body))))

        (testing "has a self link"
          (is (= (str base-url context-path "/Patient?_revinclude=Observation%3Asubject&_count=50")
                 (link-url body "self"))))

        (testing "has no first link"
          (is (nil? (link-url body "first"))))

        (testing "has no previous link"
          (is (nil? (link-url body "previous"))))

        (testing "the bundle contains two entries"
          (is (= 2 (count (:entry body)))))

        (testing "the first entry is the matched Patient"
          (given (-> body :entry first)
            [:fullUrl :value] := (str base-url context-path "/Patient/0")
            [:resource :fhir/type] := :fhir/Patient
            [:search :mode] := #fhir/code "match"))

        (testing "the second entry is the included Observation"
          (given (-> body :entry second)
            [:fullUrl :value] := (str base-url context-path "/Observation/1")
            [:resource :fhir/type] := :fhir/Observation
            [:search :mode] := #fhir/code "include"))))

    (testing "two revincludes"
      (with-handler [handler]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]
          [:put {:fhir/type :fhir/Observation :id "1"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
          [:put {:fhir/type :fhir/Condition :id "2"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

        (let [{:keys [status body]}
              @(handler
                {:params
                 {"_revinclude" ["Observation:subject" "Condition:subject"]}})
              includes (sorted-includes body)]

          (is (= 200 status))

          (testing "the body contains a bundle"
            (is (= :fhir/Bundle (:fhir/type body))))

          (testing "the bundle type is searchset"
            (is (= #fhir/code "searchset" (:type body))))

          (testing "the total count is 1"
            (is (= #fhir/unsignedInt 1 (:total body))))

          (testing "has a self link"
            (is (= (str base-url context-path "/Patient?_revinclude=Observation%3Asubject&_revinclude=Condition%3Asubject&_count=50")
                   (link-url body "self"))))

          (testing "has no first link"
            (is (nil? (link-url body "first"))))

          (testing "has no previous link"
            (is (nil? (link-url body "previous"))))

          (testing "the bundle contains two entries"
            (is (= 3 (count (:entry body)))))

          (testing "the first entry is the matched Patient"
            (given (-> body :entry first)
              [:fullUrl :value] := (str base-url context-path "/Patient/0")
              [:resource :fhir/type] := :fhir/Patient
              [:search :mode] := #fhir/code "match"))

          (testing "the first include is the included Condition"
            (given (first includes)
              [:fullUrl :value] := (str base-url context-path "/Condition/2")
              [:resource :fhir/type] := :fhir/Condition
              [:search :mode] := #fhir/code "include"))

          (testing "the second include is the included Observation"
            (given (second includes)
              [:fullUrl :value] := (str base-url context-path "/Observation/1")
              [:resource :fhir/type] := :fhir/Observation
              [:search :mode] := #fhir/code "include"))))))

  (testing "invalid include parameter"
    (with-handler [handler]
      (let [{:keys [status body]}
            @(handler
              {:headers {"prefer" "handling=strict"}
               :params {"_include" "Observation"}})]

        (is (= 400 status))

        (given body
          :fhir/type := :fhir/OperationOutcome
          [:issue 0 :severity] := #fhir/code "error"
          [:issue 0 :code] := #fhir/code "invalid"
          [:issue 0 :diagnostics] := #fhir/string "Missing search parameter code in _include search parameter with source type `Observation`.")))))

(deftest handler-elements-test
  (with-handler [handler _ page-id-cipher]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]
      [:put {:fhir/type :fhir/Observation :id "0"
             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
             :value #fhir/string "foo"}]
      [:put {:fhir/type :fhir/Observation :id "1"
             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
             :value #fhir/string "foo"}]]]

    (let [{:keys [status body] {[{:keys [resource] :as entry}] :entry} :body}
          @(handler
            {::reitit/match (match-of "Observation")
             :params {"_elements" "subject"
                      "_count" "1"}})]

      (is (= 200 status))

      (testing "the body contains a bundle"
        (is (= :fhir/Bundle (:fhir/type body))))

      (testing "the bundle type is searchset"
        (is (= #fhir/code "searchset" (:type body))))

      (testing "the total count is 2"
        (is (= #fhir/unsignedInt 2 (:total body))))

      (testing "has no previous link"
        (is (nil? (link-url body "previous"))))

      (testing "has a next link"
        (is (= (page-url page-id-cipher "Observation"
                         {"_elements" "subject"
                          "_count" "1" "__t" "1"
                          "__page-id" "1" "__page-id-stack" [""]})
               (link-url body "next"))))

      (testing "the bundle contains one entry"
        (is (= 1 (count (:entry body)))))

      (testing "the entry has the right fullUrl"
        (is (= (str base-url context-path "/Observation/0")
               (-> entry :fullUrl :value))))

      (testing "the resource is subsetted"
        (given (-> resource :meta :tag (coding v3-ObservationValue) first)
          :code := #fhir/code "SUBSETTED"))

      (testing "the resource has still an id"
        (is (= "0" (:id resource))))

      (testing "the resource has a subject"
        (is (= #fhir/string "Patient/0" (-> resource :subject :reference))))

      (testing "the resource has no value"
        (is (nil? (:value resource)))))))

(deftest handler-missing-resource-contents-test
  (with-redefs [rc/get (fn [_ _] (ac/completed-future nil))]
    (with-handler [handler]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (let [{:keys [status body]}
            @(handler {})]

        (is (= 500 status))

        (given body
          :fhir/type := :fhir/OperationOutcome
          [:issue 0 :severity] := #fhir/code "error"
          [:issue 0 :code] := #fhir/code "incomplete"
          [:issue 0 :diagnostics] := #fhir/string "The resource content of `Patient/0` with hash `C9ADE22457D5AD750735B6B166E3CE8D6878D09B64C2C2868DCB6DE4C9EFBD4F` was not found.")))))

(deftest handler-resource-content-load-failure-test
  (with-redefs
   [rc/get
    (fn [_ key]
      (ac/completed-future
       (when (= :fhir/Patient (first key)) (ba/busy "msg-181758"))))]
    (with-handler [handler]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (let [{:keys [status body]}
            @(handler {})]

        (is (= 500 status))

        (given body
          :fhir/type := :fhir/OperationOutcome
          [:issue 0 :severity] := #fhir/code "error"
          [:issue 0 :code] := #fhir/code "incomplete"
          [:issue 0 :diagnostics] := #fhir/string "msg-181758")))))

(deftest handler-execute-query-anomaly-test
  (testing "an anomaly returned by d/execute-query is propagated as an error response"
    (with-redefs [d/execute-query (fn [& _] (ba/fault "msg-141022"))]
      (with-handler [handler]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

        (let [{:keys [status body]}
              @(handler {:params {"_id" "0"}})]

          (is (= 500 status))

          (given body
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :diagnostics] := #fhir/string "msg-141022"))))))

(deftest handler-procedure-non-resolving-patient-reference-test
  (testing "procedure with non-resolving patient reference"
    (with-handler-non-ref [handler page-id-cipher]
      [[[:put {:fhir/type :fhir/Procedure :id "0"
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "http://snomed.info/sct"
                    :code #fhir/code "243141005"}]}
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:put {:fhir/type :fhir/Procedure :id "1"
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "http://snomed.info/sct"
                    :code #fhir/code "243141005"}]}
               :subject #fhir/Reference{:reference #fhir/string "Patient/1"}}]]]

      (testing "all procedures are found"
        (let [{:keys [status] {[first-entry second-entry] :entry :as body} :body}
              @(handler
                {::reitit/match (match-of "Procedure")
                 :params {"code" "http://snomed.info/sct|243141005"
                          "patient" "Patient/0,Patient/1"}})]

          (is (= 200 status))

          (testing "the body contains a bundle"
            (is (= :fhir/Bundle (:fhir/type body))))

          (testing "the bundle type is searchset"
            (is (= #fhir/code "searchset" (:type body))))

          (testing "the total count is 2"
            (is (= #fhir/unsignedInt 2 (:total body))))

          (testing "the bundle contains two entries"
            (is (= 2 (count (:entry body)))))

          (testing "the first entry has the right resource"
            (given (:resource first-entry)
              :fhir/type := :fhir/Procedure
              :id := "0"))

          (testing "the second entry has the right resource"
            (given (:resource second-entry)
              :fhir/type := :fhir/Procedure
              :id := "1"))))

      (testing "second page"
        (let [{:keys [status] {[first-entry] :entry :as body} :body}
              @(handler
                {::reitit/match (page-match-of "Procedure")
                 :path-params (page-path-params page-id-cipher
                                                {"code" "http://snomed.info/sct|243141005"
                                                 "patient" "Patient/0,Patient/1"
                                                 "__t" "1" "__page-id" "1"})})]

          (is (= 200 status))

          (testing "the bundle contains one entry"
            (is (= 1 (count (:entry body)))))

          (testing "the first entry has the right resource"
            (given (:resource first-entry)
              :fhir/type := :fhir/Procedure
              :id := "1"))))

      (testing "_include of the non-existing patient yields no included entries"
        (let [{:keys [status body]}
              @(handler
                {::reitit/match (match-of "Procedure")
                 :params {"code" "http://snomed.info/sct|243141005"
                          "patient" "Patient/0,Patient/1"
                          "_include" "Procedure:patient"}})]

          (is (= 200 status))

          (testing "the total count is 2"
            (is (= #fhir/unsignedInt 2 (:total body))))

          (testing "the bundle contains only the two matched procedures"
            (is (= 2 (count (:entry body)))))

          (testing "no entry has search mode include"
            (is (every? #(= #fhir/code "match" (-> % :search :mode))
                        (:entry body)))))))))

(deftest handler-query-stats-test
  (with-handler [handler]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]
      [:put {:fhir/type :fhir/Observation :id "0"
             :status #fhir/code "final"
             :code #fhir/CodeableConcept
                    {:coding
                     [#fhir/Coding
                       {:system #fhir/uri "http://loinc.org"
                        :code #fhir/code "94564-2"}]}
             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
             :effective #fhir/dateTime #system/date-time "2025"}]]]

    (testing "no search param"
      (let [{:keys [status] {[first-entry] :entry :as body} :body}
            @(handler
              {::reitit/match (match-of "Observation")
               :params {"__explain" "true"}})]

        (is (= 200 status))

        (testing "the body contains a bundle"
          (is (= :fhir/Bundle (:fhir/type body))))

        (testing "the bundle type is searchset"
          (is (= #fhir/code "searchset" (:type body))))

        (testing "the bundle contains two entries"
          (is (= 1 (count (:entry body)))))

        (testing "the first entry has the right resource"
          (given (:resource first-entry)
            :fhir/type := :fhir/Observation
            :id := "0"))))

    (testing "one unknown search param"
      (let [{:keys [status] {[first-entry second-entry] :entry :as body} :body}
            @(handler
              {::reitit/match (match-of "Observation")
               :params {"foo" "bar" "__explain" "true"}})]

        (is (= 200 status))

        (testing "the body contains a bundle"
          (is (= :fhir/Bundle (:fhir/type body))))

        (testing "the bundle type is searchset"
          (is (= #fhir/code "searchset" (:type body))))

        (testing "the bundle contains two entries"
          (is (= 2 (count (:entry body)))))

        (testing "the first entry has the right resource"
          (given (:resource first-entry)
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "information"
            [:issue 0 :code] := #fhir/code "informational"
            [:issue 0 :diagnostics] := #fhir/string "SCANS: NONE; SEEKS: NONE"))

        (testing "the second entry has the right resource"
          (given (:resource second-entry)
            :fhir/type := :fhir/Observation
            :id := "0")))

      (testing "with strict handling"
        (let [{:keys [status] body :body}
              @(handler
                {::reitit/match (match-of "Observation")
                 :headers {"prefer" "handling=strict"}
                 :params {"foo" "bar" "__explain" "true"}})]

          (is (= 400 status))

          (given body
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :code] := #fhir/code "not-found"
            [:issue 0 :diagnostics] := #fhir/string "The search-param with code `foo` and type `Observation` was not found."))))

    (testing "one token search param"
      (testing "with match"
        (let [{:keys [status] {[first-entry second-entry] :entry :as body} :body}
              @(handler
                {::reitit/match (match-of "Observation")
                 :params {"status" "final" "__explain" "true"}})]

          (is (= 200 status))

          (testing "the body contains a bundle"
            (is (= :fhir/Bundle (:fhir/type body))))

          (testing "the bundle type is searchset"
            (is (= #fhir/code "searchset" (:type body))))

          (testing "the bundle contains two entries"
            (is (= 2 (count (:entry body)))))

          (testing "the first entry has the right resource"
            (given (:resource first-entry)
              :fhir/type := :fhir/OperationOutcome
              [:issue 0 :severity] := #fhir/code "information"
              [:issue 0 :code] := #fhir/code "informational"
              [:issue 0 :diagnostics] := #fhir/string "SCANS(ordered): status; SEEKS: NONE"))

          (testing "the second entry has the right resource"
            (given (:resource second-entry)
              :fhir/type := :fhir/Observation
              :id := "0"))))

      (testing "without match"
        (let [{:keys [status] {[first-entry] :entry :as body} :body}
              @(handler
                {::reitit/match (match-of "Observation")
                 :params {"status" "preliminary" "__explain" "true"}})]

          (is (= 200 status))

          (testing "the body contains a bundle"
            (is (= :fhir/Bundle (:fhir/type body))))

          (testing "the bundle type is searchset"
            (is (= #fhir/code "searchset" (:type body))))

          (testing "the bundle contains two entries"
            (is (= 1 (count (:entry body)))))

          (testing "the first entry has the right resource"
            (given (:resource first-entry)
              :fhir/type := :fhir/OperationOutcome
              [:issue 0 :severity] := #fhir/code "information"
              [:issue 0 :code] := #fhir/code "informational"
              [:issue 0 :diagnostics] := #fhir/string "SCANS(ordered): status; SEEKS: NONE"))))

      (testing "with modifier"
        (let [{:keys [status] {[first-entry] :entry :as body} :body}
              @(handler
                {::reitit/match (match-of "Observation")
                 :params {"_profile:below" "foo" "__explain" "true"}})]

          (is (= 200 status))

          (testing "the body contains a bundle"
            (is (= :fhir/Bundle (:fhir/type body))))

          (testing "the bundle type is searchset"
            (is (= #fhir/code "searchset" (:type body))))

          (testing "the bundle contains two entries"
            (is (= 1 (count (:entry body)))))

          (testing "the first entry has the right resource"
            (given (:resource first-entry)
              :fhir/type := :fhir/OperationOutcome
              [:issue 0 :severity] := #fhir/code "information"
              [:issue 0 :code] := #fhir/code "informational"
              [:issue 0 :diagnostics] := #fhir/string "SCANS(ordered): _profile:below; SEEKS: NONE")))))

    (testing "two token search params"
      (testing "with match"
        (let [{:keys [status] {[first-entry second-entry] :entry :as body} :body}
              @(handler
                {::reitit/match (match-of "Observation")
                 :params {"status" "final" "code" "94564-2" "__explain" "true"}})]

          (is (= 200 status))

          (testing "the body contains a bundle"
            (is (= :fhir/Bundle (:fhir/type body))))

          (testing "the bundle type is searchset"
            (is (= #fhir/code "searchset" (:type body))))

          (testing "the bundle contains two entries"
            (is (= 2 (count (:entry body)))))

          (testing "the entry has the right resource"
            (given (:resource first-entry)
              :fhir/type := :fhir/OperationOutcome
              [:issue 0 :severity] := #fhir/code "information"
              [:issue 0 :code] := #fhir/code "informational"
              [:issue 0 :diagnostics] := #fhir/string "SCANS(ordered): status, code; SEEKS: NONE"))

          (testing "the second entry has the right resource"
            (given (:resource second-entry)
              :fhir/type := :fhir/Observation
              :id := "0")))))

    (testing "one token and one date search param"
      (let [{:keys [status] {[first-entry second-entry] :entry :as body} :body}
            @(handler
              {::reitit/match (match-of "Observation")
               :params {"status" "final" "date" "2025" "__explain" "true"}})]

        (is (= 200 status))

        (testing "the body contains a bundle"
          (is (= :fhir/Bundle (:fhir/type body))))

        (testing "the bundle type is searchset"
          (is (= #fhir/code "searchset" (:type body))))

        (testing "the bundle contains two entries"
          (is (= 2 (count (:entry body)))))

        (testing "the entry has the right resource"
          (given (:resource first-entry)
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "information"
            [:issue 0 :code] := #fhir/code "informational"
            [:issue 0 :diagnostics] := #fhir/string "SCANS(ordered): status; SEEKS: date"))

        (testing "the second entry has the right resource"
          (given (:resource second-entry)
            :fhir/type := :fhir/Observation
            :id := "0"))))

    (testing "patient compartment search"
      (testing "one token search param"
        (let [{:keys [status] {[first-entry second-entry] :entry :as body} :body}
              @(handler
                {::reitit/match (match-of "Observation")
                 :params {"patient" "0" "code" "http://loinc.org|94564-2" "__explain" "true"}})]

          (is (= 200 status))

          (testing "the body contains a bundle"
            (is (= :fhir/Bundle (:fhir/type body))))

          (testing "the bundle type is searchset"
            (is (= #fhir/code "searchset" (:type body))))

          (testing "the bundle contains two entries"
            (is (= 2 (count (:entry body)))))

          (testing "the entry has the right resource"
            (given (:resource first-entry)
              :fhir/type := :fhir/OperationOutcome
              [:issue 0 :severity] := #fhir/code "information"
              [:issue 0 :code] := #fhir/code "informational"
              [:issue 0 :diagnostics] := #fhir/string "TYPE: compartment; SCANS(ordered): code; SEEKS: NONE"))

          (testing "the second entry has the right resource"
            (given (:resource second-entry)
              :fhir/type := :fhir/Observation
              :id := "0"))))

      (testing "one unindexed token search param"
        (let [{:keys [status] {[first-entry second-entry] :entry :as body} :body}
              @(handler
                {::reitit/match (match-of "Observation")
                 :params {"patient" "0" "code" "94564-2" "__explain" "true"}})]

          (is (= 200 status))

          (testing "the body contains a bundle"
            (is (= :fhir/Bundle (:fhir/type body))))

          (testing "the bundle type is searchset"
            (is (= #fhir/code "searchset" (:type body))))

          (testing "the bundle contains two entries"
            (is (= 2 (count (:entry body)))))

          (testing "the entry has the right resource"
            (given (:resource first-entry)
              :fhir/type := :fhir/OperationOutcome
              [:issue 0 :severity] := #fhir/code "information"
              [:issue 0 :code] := #fhir/code "informational"
              [:issue 0 :diagnostics] := #fhir/string "SCANS(ordered): patient, code; SEEKS: NONE"))

          (testing "the second entry has the right resource"
            (given (:resource second-entry)
              :fhir/type := :fhir/Observation
              :id := "0"))))

      (testing "one token and one date search param"
        (let [{:keys [status] {[first-entry second-entry] :entry :as body} :body}
              @(handler
                {::reitit/match (match-of "Observation")
                 :params {"patient" "0" "code" "http://loinc.org|94564-2" "date" "2025" "__explain" "true"}})]

          (is (= 200 status))

          (testing "the body contains a bundle"
            (is (= :fhir/Bundle (:fhir/type body))))

          (testing "the bundle type is searchset"
            (is (= #fhir/code "searchset" (:type body))))

          (testing "the bundle contains two entries"
            (is (= 2 (count (:entry body)))))

          (testing "the entry has the right resource"
            (given (:resource first-entry)
              :fhir/type := :fhir/OperationOutcome
              [:issue 0 :severity] := #fhir/code "information"
              [:issue 0 :code] := #fhir/code "informational"
              [:issue 0 :diagnostics] := #fhir/string "TYPE: compartment; SCANS(ordered): code; SEEKS: date"))

          (testing "the second entry has the right resource"
            (given (:resource second-entry)
              :fhir/type := :fhir/Observation
              :id := "0")))))))

(defn- condition [id code clinical-status]
  [:put {:fhir/type :fhir/Condition :id id
         :clinicalStatus
         (type/codeable-concept
          {:coding
           [(type/coding
             {:system #fhir/uri "http://terminology.hl7.org/CodeSystem/condition-clinical"
              :code (type/code clinical-status)})]})
         :code
         (type/codeable-concept
          {:coding
           [(type/coding
             {:system #fhir/uri "http://snomed.info/sct"
              :code (type/code code)})]})}])

(deftest handler-query-stats-scan-order-test
  (with-handler [handler]
    [[(condition "0" "38341003" "active")
      (condition "1" "38341003" "active")
      (condition "2" "38341003" "active")
      (condition "3" "38341003" "resolved")
      (condition "4" "44054006" "active")
      (condition "5" "44054006" "active")
      (condition "6" "44054006" "active")]]

    (testing "the smaller code scan is listed first, although it comes second in the query"
      (let [{:keys [status] {[first-entry & other-entries] :entry :as body} :body}
            @(handler
              {::reitit/match (match-of "Condition")
               :params {"clinical-status" "active"
                        "code" "http://snomed.info/sct|38341003"
                        "__explain" "true"}})]

        (is (= 200 status))

        (testing "the bundle contains the query plan and three Conditions"
          (is (= 4 (count (:entry body)))))

        (testing "the first entry is the query plan"
          (given (:resource first-entry)
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :diagnostics] := #fhir/string "SCANS(ordered): code, clinical-status; SEEKS: NONE"))

        (testing "the other entries are the active Conditions with the code"
          (is (= ["0" "1" "2"] (mapv (comp :id :resource) other-entries))))))))

(deftest handler-previous-paging-test
  (with-handler [handler _ page-id-cipher]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]
      [:put {:fhir/type :fhir/Patient :id "1"}]
      [:put {:fhir/type :fhir/Patient :id "2"}]]]

    (testing "the first page has no previous link"
      (let [{:keys [body]} @(handler {:params {"_count" "1"}})]
        (is (= (str base-url context-path "/Patient/0")
               (-> body :entry first :fullUrl :value)))
        (is (nil? (link-url body "previous")))))

    (testing "the second page (following the next link)"
      (let [{:keys [body]}
            @(handler
              {::reitit/match patient-page-match
               :path-params (page-path-params
                             page-id-cipher
                             {"_count" "1" "__t" "1" "__page-id" "1"
                              "__page-id-stack" [""]})})]

        (testing "contains the second patient"
          (is (= (str base-url context-path "/Patient/1")
                 (-> body :entry first :fullUrl :value))))

        (testing "has a previous link pointing to the first page"
          (is (= (page-url page-id-cipher "Patient" {"_count" "1" "__t" "1"})
                 (link-url body "previous"))))

        (testing "has a next link carrying the page id stack"
          (is (= (page-url page-id-cipher "Patient"
                           {"_count" "1" "__t" "1" "__page-id" "2"
                            "__page-id-stack" ["" "1"]})
                 (link-url body "next"))))))

    (testing "the third (last) page"
      (let [{:keys [body]}
            @(handler
              {::reitit/match patient-page-match
               :path-params (page-path-params
                             page-id-cipher
                             {"_count" "1" "__t" "1" "__page-id" "2"
                              "__page-id-stack" ["" "1"]})})]

        (testing "contains the third patient"
          (is (= (str base-url context-path "/Patient/2")
                 (-> body :entry first :fullUrl :value))))

        (testing "has no next link"
          (is (nil? (link-url body "next"))))

        (testing "has a previous link pointing to the second page"
          (is (= (page-url page-id-cipher "Patient"
                           {"_count" "1" "__t" "1" "__page-id" "1"
                            "__page-id-stack" [""]})
                 (link-url body "previous"))))))

    (testing "following the previous link returns to the page before"
      (let [{:keys [body]}
            @(handler
              {::reitit/match patient-page-match
               :path-params (page-path-params
                             page-id-cipher
                             {"_count" "1" "__t" "1" "__page-id" "1"
                              "__page-id-stack" [""]})})]

        (testing "contains the second patient again"
          (is (= (str base-url context-path "/Patient/1")
                 (-> body :entry first :fullUrl :value))))

        (testing "has a previous link to the first page"
          (is (= (page-url page-id-cipher "Patient" {"_count" "1" "__t" "1"})
                 (link-url body "previous"))))))

    (testing "the first page reached via a previous link has no previous link"
      (let [{:keys [body]}
            @(handler
              {::reitit/match patient-page-match
               :path-params (page-path-params
                             page-id-cipher
                             {"_count" "1" "__t" "1"})})]

        (testing "contains the first patient"
          (is (= (str base-url context-path "/Patient/0")
                 (-> body :entry first :fullUrl :value))))

        (testing "has no previous link"
          (is (nil? (link-url body "previous"))))

        (testing "has a next link"
          (is (= (page-url page-id-cipher "Patient"
                           {"_count" "1" "__t" "1" "__page-id" "1"
                            "__page-id-stack" [""]})
                 (link-url body "next"))))))))

(deftest handler-previous-paging-cap-test
  (testing "the page id stack is capped to the newest 10 entries"
    (with-handler [handler _ page-id-cipher]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Patient :id "1"}]
        [:put {:fhir/type :fhir/Patient :id "2"}]]]

      (let [stack (mapv #(str "p" %) (range 10))
            {:keys [body]}
            @(handler
              {::reitit/match patient-page-match
               :path-params (page-path-params
                             page-id-cipher
                             (assoc {"_count" "1" "__t" "1" "__page-id" "1"}
                                    "__page-id-stack" stack))})]

        (testing "the next link drops the oldest entry and appends the current one"
          (is (= (page-url page-id-cipher "Patient"
                           {"_count" "1" "__t" "1" "__page-id" "2"
                            "__page-id-stack" (conj (vec (rest stack)) "1")})
                 (link-url body "next"))))))))
