(ns blaze.interaction.history.instance-test
  "Specifications relevant for the FHIR history interaction:

  https://www.hl7.org/fhir/http.html#history
  https://www.hl7.org/fhir/operationoutcome.html
  https://www.hl7.org/fhir/http.html#ops"
  (:require
   [blaze.anomaly-spec]
   [blaze.async.comp :as ac]
   [blaze.db.api :as d]
   [blaze.db.api-stub :as api-stub :refer [with-system-data]]
   [blaze.db.resource-cache :as rc]
   [blaze.db.tx-log :as-alias tx-log]
   [blaze.fhir.test-util :refer [link-url]]
   [blaze.interaction.history.instance]
   [blaze.interaction.history.util-spec]
   [blaze.interaction.search.util :as search-util]
   [blaze.interaction.search.util-spec]
   [blaze.interaction.test-util :refer [coding v3-ObservationValue wrap-error]]
   [blaze.middleware.fhir.db :as db]
   [blaze.middleware.fhir.db-spec]
   [blaze.middleware.fhir.page-id :as page-id]
   [blaze.middleware.fhir.page-id-spec]
   [blaze.module.test-util :refer [given-failed-system]]
   [blaze.page-id-cipher.spec]
   [blaze.page-id-cipher.test-util]
   [blaze.test-util :as tu]
   [clojure.spec.alpha :as s]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [deftest is testing]]
   [integrant.core :as ig]
   [juxt.iota :refer [given]]
   [reitit.core :as reitit]
   [taoensso.timbre :as log])
  (:import
   [java.time Instant]))

(set! *warn-on-reflection* true)
(st/instrument)
(log/set-min-level! :trace)

(test/use-fixtures :each tu/fixture)

(def base-url "base-url-135814")
(def context-path "/context-path-181842")

(def router
  (reitit/router
   [["/Patient"
     {:fhir.resource/type "Patient"
      :name :Patient/type}]
    ["/Patient/{id}/_history"
     {:fhir.resource/type "Patient"
      :name :Patient/history-instance}]
    ["/Patient/{id}/__history-page/{page-id}"
     {:fhir.resource/type "Patient"
      :name :Patient/history-instance-page}]
    ["/CodeSystem"
     {:fhir.resource/type "CodeSystem"
      :name :CodeSystem/type}]
    ["/CodeSystem/{id}/_history"
     {:fhir.resource/type "CodeSystem"
      :name :CodeSystem/history-instance}]]
   {:syntax :bracket
    :path context-path}))

(def default-match
  (reitit/map->Match
   {:data
    {:blaze/base-url ""
     :name :Patient/history-instance
     :fhir.resource/type "Patient"}
    :path (str context-path "/Patient/0/_history")}))

(def page-match
  (reitit/map->Match
   {:data
    {:blaze/base-url ""
     :name :Patient/history-instance-page
     :fhir.resource/type "Patient"}
    :path (str context-path "/Patient/0/_history/__page")}))

(def code-system-match
  (reitit/map->Match
   {:data
    {:blaze/base-url ""
     :name :CodeSystem/history-instance
     :fhir.resource/type "CodeSystem"}
    :path (str context-path "/CodeSystem/0/_history")}))

(def config
  (assoc
   api-stub/mem-node-config
   :blaze.interaction.history/instance
   {::search-util/link (ig/ref ::search-util/link)
    :node (ig/ref :blaze.db/node)
    :clock (ig/ref :blaze.test/fixed-clock)
    :rng-fn (ig/ref :blaze.test/fixed-rng-fn)
    :page-id-cipher (ig/ref :blaze.test/page-id-cipher)}
   ::search-util/link {:fhir/version "4.0.1"}
   :blaze.test/page-id-cipher {}))

(deftest init-test
  (testing "nil config"
    (given-failed-system {:blaze.interaction.history/instance nil}
      :key := :blaze.interaction.history/instance
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `map?))

  (testing "missing config"
    (given-failed-system {:blaze.interaction.history/instance {}}
      :key := :blaze.interaction.history/instance
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `(fn ~'[%] (contains? ~'% ::search-util/link))
      [:cause-data ::s/problems 1 :pred] := `(fn ~'[%] (contains? ~'% :clock))
      [:cause-data ::s/problems 2 :pred] := `(fn ~'[%] (contains? ~'% :rng-fn))
      [:cause-data ::s/problems 3 :pred] := `(fn ~'[%] (contains? ~'% :page-id-cipher))))

  (testing "missing clock"
    (given-failed-system (update config :blaze.interaction.history/instance dissoc :clock)
      :key := :blaze.interaction.history/instance
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `(fn ~'[%] (contains? ~'% :clock))))

  (testing "missing rng-fn"
    (given-failed-system (update config :blaze.interaction.history/instance dissoc :rng-fn)
      :key := :blaze.interaction.history/instance
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `(fn ~'[%] (contains? ~'% :rng-fn))))

  (testing "missing page-id-cipher"
    (given-failed-system (update config :blaze.interaction.history/instance dissoc :page-id-cipher)
      :key := :blaze.interaction.history/instance
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `(fn ~'[%] (contains? ~'% :page-id-cipher))))

  (testing "invalid link function"
    (given-failed-system (assoc-in config [:blaze.interaction.history/instance ::search-util/link] ::invalid)
      :key := :blaze.interaction.history/instance
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :via] := [::search-util/link]
      [:cause-data ::s/problems 0 :val] := ::invalid))

  (testing "invalid clock"
    (given-failed-system (assoc-in config [:blaze.interaction.history/instance :clock] ::invalid)
      :key := :blaze.interaction.history/instance
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :via] := [:blaze/clock]
      [:cause-data ::s/problems 0 :val] := ::invalid))

  (testing "invalid rng-fn"
    (given-failed-system (assoc-in config [:blaze.interaction.history/instance :rng-fn] ::invalid)
      :key := :blaze.interaction.history/instance
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :via] := [:blaze/rng-fn]
      [:cause-data ::s/problems 0 :val] := ::invalid))

  (testing "invalid page-id-cipher"
    (given-failed-system (assoc-in config [:blaze.interaction.history/instance :page-id-cipher] ::invalid)
      :key := :blaze.interaction.history/instance
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :via] := [:blaze/page-id-cipher]
      [:cause-data ::s/problems 0 :val] := ::invalid)))

(def ^:private step-clock-config
  "Like `config` but with a step clock, so that the transaction with t = n
  happens at epoch + n seconds."
  (-> (assoc config :blaze.test/step-clock {:start (Instant/ofEpochSecond 1)})
      (assoc-in [::tx-log/local :clock] (ig/ref :blaze.test/step-clock))))

(defn- wrap-defaults [handler]
  (fn [{::reitit/keys [match] :as request}]
    (handler
     (cond-> (assoc request
                    :blaze/base-url base-url
                    ::reitit/router router)
       (nil? match)
       (assoc ::reitit/match default-match)))))

(defn- wrap-db [handler node page-id-cipher]
  (fn [{::reitit/keys [match] :as request}]
    (if (= page-match match)
      ((page-id/wrap-decrypt-page-id
        (db/wrap-snapshot-db handler node)
        page-id-cipher)
       request)
      ((db/wrap-db handler node) request))))

(defn- wrap-middleware [handler node page-id-cipher]
  (-> handler
      wrap-defaults
      (wrap-db node page-id-cipher)
      wrap-error))

(defmacro with-handler [[handler-binding & [node-binding page-id-cipher-binding]] & more]
  (let [[txs body] (api-stub/extract-txs-body more)]
    `(with-system-data [{node# :blaze.db/node
                         page-id-cipher# :blaze.test/page-id-cipher
                         handler# :blaze.interaction.history/instance} config]
       ~txs
       (let [~handler-binding (wrap-middleware handler# node# page-id-cipher#)
             ~(or node-binding '_) node#
             ~(or page-id-cipher-binding '_) page-id-cipher#]
         ~@body))))

(defn- page-url [page-id-cipher query-params]
  (str base-url context-path "/Patient/0/__history-page/" (page-id/encrypt page-id-cipher query-params)))

(defn- page-path-params [page-id-cipher params]
  {:id "0" :page-id (page-id/encrypt page-id-cipher params)})

(def ^:private client-paging-params
  "Paging params a client could try to supply directly."
  {"__token" (apply str (repeat 64 "A")) "__t" "1" "__page-t" "1"
   "__page-id" "1" "__page-offset" "1" "__page-type" "Observation"
   "__page-id-stack" "1"})

(deftest handler-test
  (testing "returns not found on empty node"
    (with-handler [handler]
      (let [{:keys [status body]}
            @(handler {:path-params {:id "0"}})]

        (is (= 404 status))

        (given body
          :fhir/type := :fhir/OperationOutcome
          [:issue 0 :severity] := #fhir/code "error"
          [:issue 0 :code] := #fhir/code "not-found"))))

  (testing "returns history with one patient"
    (with-handler [handler]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (let [{:keys [status] {[first-entry] :entry :as body} :body}
            @(handler {:path-params {:id "0"}})]

        (is (= 200 status))

        (testing "the body contains a bundle"
          (is (= :fhir/Bundle (:fhir/type body))))

        (testing "the bundle id is an LUID"
          (is (= "AAAAAAAAAAAAAAAA" (:id body))))

        (testing "the bundle type is history"
          (is (= #fhir/code "history" (:type body))))

        (testing "the total count is 1"
          (is (= #fhir/unsignedInt 1 (:total body))))

        (testing "has a self link"
          (is (= (str base-url context-path "/Patient/0/_history?_count=50")
                 (link-url body "self"))))

        (testing "has no next link"
          (is (nil? (link-url body "next"))))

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
            [:meta :lastUpdated] := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"))

        (testing "the second entry has the right request"
          (given (:request first-entry)
            :method := #fhir/code "PUT"
            :url := #fhir/uri "Patient/0"))

        (testing "the entry has the right response"
          (given (:response first-entry)
            :status := #fhir/string "201"
            :etag := #fhir/string "W/\"1\""
            :lastModified := #fhir/instant #system/date-time "1970-01-01T00:00:00Z")))))

  (testing "returns history with one code system"
    (with-handler [handler]
      [[[:put {:fhir/type :fhir/CodeSystem :id "0"
               :url #fhir/uri "system-115910"
               :version #fhir/string "version-170327"
               :content #fhir/code "complete"
               :concept
               [{:fhir/type :fhir.CodeSystem/concept
                 :code #fhir/code "code-115927"}]}]]]

      (let [{:keys [status] {[first-entry] :entry :as body} :body}
            @(handler {::reitit/match code-system-match
                       :path-params {:id "0"}})]

        (is (= 200 status))

        (testing "the body contains a bundle"
          (is (= :fhir/Bundle (:fhir/type body))))

        (testing "the bundle id is an LUID"
          (is (= "AAAAAAAAAAAAAAAA" (:id body))))

        (testing "the bundle type is history"
          (is (= #fhir/code "history" (:type body))))

        (testing "the total count is 1"
          (is (= #fhir/unsignedInt 1 (:total body))))

        (testing "has a self link"
          (is (= (str base-url context-path "/CodeSystem/0/_history?_count=50")
                 (link-url body "self"))))

        (testing "has no next link"
          (is (nil? (link-url body "next"))))

        (testing "the bundle contains one entry"
          (is (= 1 (count (:entry body)))))

        (testing "the entry has the right fullUrl"
          (is (= (str base-url context-path "/CodeSystem/0")
                 (-> first-entry :fullUrl :value))))

        (testing "the entry has the right resource"
          (given (:resource first-entry)
            :fhir/type := :fhir/CodeSystem
            :id := "0"
            [:meta :versionId] := #fhir/id "1"
            [:meta :lastUpdated] := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"
            [:concept 0 :code] := #fhir/code "code-115927"))

        (testing "the second entry has the right request"
          (given (:request first-entry)
            :method := #fhir/code "PUT"
            :url := #fhir/uri "CodeSystem/0"))

        (testing "the entry has the right response"
          (given (:response first-entry)
            :status := #fhir/string "201"
            :etag := #fhir/string "W/\"1\""
            :lastModified := #fhir/instant #system/date-time "1970-01-01T00:00:00Z")))

      (testing "in summary mode"
        (let [{:keys [status] {[first-entry] :entry :as body} :body}
              @(handler {::reitit/match code-system-match
                         :path-params {:id "0"}
                         :params {"_summary" "true"}})]

          (is (= 200 status))

          (testing "the body contains a bundle"
            (is (= :fhir/Bundle (:fhir/type body))))

          (testing "the bundle id is an LUID"
            (is (= "AAAAAAAAAAAAAAAA" (:id body))))

          (testing "the bundle type is history"
            (is (= #fhir/code "history" (:type body))))

          (testing "the total count is 1"
            (is (= #fhir/unsignedInt 1 (:total body))))

          (testing "has a self link"
            (is (= (str base-url context-path "/CodeSystem/0/_history?_count=50&_summary=true")
                   (link-url body "self"))))

          (testing "has no next link"
            (is (nil? (link-url body "next"))))

          (testing "the bundle contains one entry"
            (is (= 1 (count (:entry body)))))

          (testing "the entry has the right fullUrl"
            (is (= (str base-url context-path "/CodeSystem/0")
                   (-> first-entry :fullUrl :value))))

          (testing "the entry has the right resource"
            (given (:resource first-entry)
              :fhir/type := :fhir/CodeSystem
              :id := "0"
              [:meta :versionId] := #fhir/id "1"
              [:meta :lastUpdated] := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"
              [:meta :tag (coding v3-ObservationValue) 0 :code] := #fhir/code "SUBSETTED"
              :concept := nil))

          (testing "the second entry has the right request"
            (given (:request first-entry)
              :method := #fhir/code "PUT"
              :url := #fhir/uri "CodeSystem/0"))

          (testing "the entry has the right response"
            (given (:response first-entry)
              :status := #fhir/string "201"
              :etag := #fhir/string "W/\"1\""
              :lastModified := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"))))))

  (testing "returns history with one currently deleted patient"
    (with-handler [handler]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]
       [[:delete "Patient" "0"]]]

      (let [{:keys [status] {[first-entry second-entry] :entry :as body} :body}
            @(handler
              {:path-params {:id "0"}})]

        (is (= 200 status))

        (testing "the body contains a bundle"
          (is (= :fhir/Bundle (:fhir/type body))))

        (testing "the bundle id is an LUID"
          (is (= "AAAAAAAAAAAAAAAA" (:id body))))

        (testing "the bundle type is history"
          (is (= #fhir/code "history" (:type body))))

        (testing "the total count is 2"
          (is (= #fhir/unsignedInt 2 (:total body))))

        (testing "has a self link"
          (is (= (str base-url context-path "/Patient/0/_history?_count=50")
                 (link-url body "self"))))

        (testing "has no next link"
          (is (nil? (link-url body "next"))))

        (testing "the bundle contains two entries"
          (is (= 2 (count (:entry body)))))

        (testing "the first entry has the right fullUrl"
          (is (= (str base-url context-path "/Patient/0")
                 (-> first-entry :fullUrl :value))))

        (testing "the first entry has no resource"
          (is (nil? (:resource first-entry))))

        (testing "the first entry has the right request"
          (given (:request first-entry)
            :method := #fhir/code "DELETE"
            :url := #fhir/uri "Patient/0"))

        (testing "the first entry has the right response"
          (given (:response first-entry)
            :status := #fhir/string "204"
            :etag := #fhir/string "W/\"2\""
            :lastModified := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"))

        (testing "the first entry has the right fullUrl"
          (is (= (str base-url context-path "/Patient/0")
                 (-> second-entry :fullUrl :value))))

        (testing "the second entry has the right resource"
          (given (:resource second-entry)
            :fhir/type := :fhir/Patient
            :id := "0"
            [:meta :versionId] := #fhir/id "1"
            [:meta :lastUpdated] := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"))

        (testing "the second entry has the right request"
          (given (:request second-entry)
            :method := #fhir/code "PUT"
            :url := #fhir/uri "Patient/0"))

        (testing "the second entry has the right response"
          (given (:response second-entry)
            :status := #fhir/string "201"
            :etag := #fhir/string "W/\"1\""
            :lastModified := #fhir/instant #system/date-time "1970-01-01T00:00:00Z")))))

  (testing "with two versions of one patient"
    (with-handler [handler node page-id-cipher]
      [[[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "male"}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "female"}]]]

      ;; additional params are ignored
      (doseq [additional-params [{} {"foo" "bar"} client-paging-params]]
        (let [{:keys [body]}
              @(handler
                {:path-params {:id "0"}
                 :params (merge {"_count" "1"} additional-params)})]

          (testing "the total count is 2"
            (is (= #fhir/unsignedInt 2 (:total body))))

          (testing "has a self link"
            (is (= (str base-url context-path "/Patient/0/_history?_count=1")
                   (link-url body "self"))))

          (testing "has a next link"
            (is (= (page-url page-id-cipher {"_count" "1" "__t" "2" "__page-t" "1"})
                   (link-url body "next"))))))

      (testing "calling the second page"
        (testing "updating the patient will not affect the second page"
          @(d/transact node [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]))

        (let [{{[first-entry] :entry :as body} :body}
              @(handler
                {::reitit/match page-match
                 :path-params
                 (page-path-params
                  page-id-cipher
                  {"_count" "1" "__t" "2" "__page-t" "1"})})]

          (testing "the total count is 2"
            (is (= #fhir/unsignedInt 2 (:total body))))

          (testing "has a self link"
            (is (= (str base-url context-path "/Patient/0/_history?_count=1")
                   (link-url body "self"))))

          (testing "has no next link"
            (is (nil? (link-url body "next"))))

          (testing "the bundle contains one entry"
            (is (= 1 (count (:entry body)))))

          (testing "the entry has the right resource"
            (given (:resource first-entry)
              :gender := #fhir/code "male"))))

      (testing "unencrypted paging params are ignored"
        (let [{{[first-entry] :entry} :body}
              @(handler
                {:path-params {:id "0"}
                 :params {"_count" "1" "__t" "2" "__page-t" "1"}})]

          (testing "the newest version is returned"
            (given (:resource first-entry)
              :active := #fhir/boolean true))))))

  (testing "with two versions, using since"
    (with-system-data [{:blaze.db/keys [node]
                        :blaze.test/keys [page-id-cipher]
                        handler :blaze.interaction.history/instance}
                       step-clock-config]
      [[[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "male"}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "female"}]]]

      (let [handler (wrap-middleware handler node page-id-cipher)]
        (testing "since the first transaction"
          (let [{:keys [status] {[first-entry] :entry :as body} :body}
                @(handler
                  {:path-params {:id "0"}
                   :params {"_since" "1970-01-01T00:00:01Z"}})]

            (is (= 200 status))

            (testing "the total count is 1"
              (is (= #fhir/unsignedInt 1 (:total body))))

            (testing "it shows the second version"
              (given (:resource first-entry)
                :gender := #fhir/code "female")))))))

  (testing "missing resource contents"
    (with-redefs [rc/multi-get (fn [_ _] (ac/completed-future {}))]
      (with-handler [handler]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

        (let [{:keys [status body]}
              @(handler {:path-params {:id "0"}})]

          (is (= 500 status))

          (given body
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :code] := #fhir/code "incomplete"
            [:issue 0 :diagnostics] := #fhir/string "The resource content of `Patient/0` with hash `C9ADE22457D5AD750735B6B166E3CE8D6878D09B64C2C2868DCB6DE4C9EFBD4F` was not found."))))))

(deftest conditional-read-test
  (with-system-data [{:blaze.db/keys [node]
                      :blaze.test/keys [page-id-cipher]
                      handler :blaze.interaction.history/instance}
                     step-clock-config]
    [[[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "male"}]]
     [[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "female"}]]]

    (let [handler (wrap-middleware handler node page-id-cipher)
          request {:path-params {:id "0"}}
          page-2-request {::reitit/match page-match
                          :path-params
                          (page-path-params
                           page-id-cipher
                           {"_count" "1" "__t" "2" "__page-t" "1"})}
          if-none-match #(assoc %1 :headers {"if-none-match" %2})
          headers-2 {"ETag" "W/\"2-0\""
                     "Last-Modified" "Thu, 01 Jan 1970 00:00:02 GMT"
                     "Cache-Control" "no-cache"}
          headers-3 {"ETag" "W/\"3-0\""
                     "Last-Modified" "Thu, 01 Jan 1970 00:00:03 GMT"
                     "Cache-Control" "no-cache"}]

      (testing "returns the last change of the history"
        (given @(handler request)
          :status := 200
          :headers := headers-2))

      (testing "returns not modified on a matching ETag"
        (doseq [etag ["W/\"2-0\"" "\"2-0\"" "W/\"1-0\", W/\"2-0\""]]
          (given @(handler (if-none-match request etag))
            :status := 304
            :headers := headers-2
            :body := nil)))

      (testing "returns the history on a different ETag"
        (given @(handler (if-none-match request "W/\"1-0\""))
          :status := 200
          :headers := headers-2
          [:body :entry count] := 2))

      (testing "returns not modified for a page with a next link"
        (given @(handler (assoc request :params {"_count" "1"}))
          :status := 200
          :headers := headers-2
          [:body #(link-url % "next")] :? some?)

        (given @(handler (-> (assoc request :params {"_count" "1"})
                             (if-none-match "W/\"2-0\"")))
          :status := 304
          :headers := headers-2
          :body := nil))

      (testing "deleting versions before since doesn't change the ETag"
        (with-system-data [{:blaze.db/keys [node]
                            :blaze.test/keys [page-id-cipher]
                            handler :blaze.interaction.history/instance}
                           step-clock-config]
          [[[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "male"}]]
           [[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "female"}]]
           [[:delete-history "Patient" "0"]]]

          (let [handler (wrap-middleware handler node page-id-cipher)]
            (given @(handler (assoc request :params {"_since" "1970-01-01T00:00:01Z"}))
              :status := 200
              :headers := headers-2))))

      (testing "after deleting the history"
        @(d/transact node [[:delete-history "Patient" "0"]])

        (testing "the ETag changes"
          (given @(handler (if-none-match request "W/\"2-0\""))
            :status := 200
            :headers := headers-3
            [:body :entry count] := 1))

        (testing "the ETag of the second page stays the same"
          (given @(handler page-2-request)
            :status := 200
            :headers := headers-2)

          (given @(handler (if-none-match page-2-request "W/\"2-0\""))
            :status := 304
            :headers := headers-2
            :body := nil))

        (testing "deleting the history again doesn't change the ETag"
          @(d/transact node [[:delete-history "Patient" "0"]])

          (given @(handler (if-none-match request "W/\"3-0\""))
            :status := 304
            :headers := headers-3))))))

(deftest etag-test
  (with-handler [handler node]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]]
     [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

    (let [request {:path-params {:id "0"}}]
      (given @(handler request)
        [:headers "ETag"] := "W/\"2-0\"")

      (testing "another resource doesn't change the ETag"
        @(d/transact node [[:put {:fhir/type :fhir/Patient :id "1"}]])
        (given @(handler request)
          [:headers "ETag"] := "W/\"2-0\""))

      (testing "another version changes the ETag"
        @(d/transact node [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean false}]])
        (given @(handler request)
          [:headers "ETag"] := "W/\"4-0\""))

      (testing "deleting a single version changes the ETag"
        @(d/transact node [[:delete-history-version "Patient" "0" 1]])
        (given @(handler request)
          [:headers "ETag"] := "W/\"5-0\""))))

  (testing "a history without versions since an instant has no ETag"
    (with-system-data [{:blaze.db/keys [node]
                        :blaze.test/keys [page-id-cipher]
                        handler :blaze.interaction.history/instance}
                       step-clock-config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (let [handler (wrap-middleware handler node page-id-cipher)]
        (given @(handler {:path-params {:id "0"}
                          :params {"_since" "1970-01-01T00:00:01Z"}})
          :status := 200
          :headers := {"Cache-Control" "no-cache"}
          [:body :entry count] := 0)))))

(deftest key-rotation-test
  (let [primary-key-id (atom 0)]
    (with-system-data [{:blaze.db/keys [node]
                        :blaze.test/keys [page-id-cipher]
                        handler :blaze.interaction.history/instance}
                       (assoc-in config [:blaze.test/page-id-cipher :primary-key-id]
                                 #(deref primary-key-id))]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

      (let [handler (wrap-middleware handler node page-id-cipher)
            request {:path-params {:id "0"}
                     :params {"_count" "1"}
                     :headers {"if-none-match" "W/\"2-0\""}}]
        (given @(handler request)
          :status := 304
          [:headers "ETag"] := "W/\"2-0\"")

        (reset! primary-key-id 1)

        (testing "a new key leads to a complete page with a new ETag"
          (let [{:keys [body] :as response} @(handler request)]
            (given response
              :status := 200
              [:headers "ETag"] := "W/\"2-1\"")

            (is (some? (link-url body "next")))))))))
