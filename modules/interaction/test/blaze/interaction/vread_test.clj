(ns blaze.interaction.vread-test
  "Specifications relevant for the FHIR read interaction:

  https://www.hl7.org/fhir/http.html#read
  https://www.hl7.org/fhir/operationoutcome.html
  https://www.hl7.org/fhir/http.html#ops"
  (:require
   [blaze.anomaly-spec]
   [blaze.db.api-stub :as api-stub :refer [with-system-data]]
   [blaze.db.spec]
   [blaze.fhir.spec.type :as type]
   [blaze.interaction.test-util
    :refer [patient-with-non-summary-element subsetted? wrap-error]]
   [blaze.interaction.vread]
   [blaze.middleware.fhir.db :refer [wrap-db]]
   [blaze.middleware.fhir.db-spec]
   [blaze.test-util :as tu]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [deftest is testing]]
   [juxt.iota :refer [given]]
   [reitit.core :as reitit]
   [taoensso.timbre :as log]))

(st/instrument)
(log/set-min-level! :trace)

(test/use-fixtures :each tu/fixture)

(def ^:private config
  (assoc api-stub/mem-node-config :blaze.interaction/vread {}))

(def ^:private match
  (reitit/map->Match {:data {:fhir.resource/type "Patient"}}))

(def operation-outcome
  #fhir/uri "http://terminology.hl7.org/CodeSystem/operation-outcome")

(defn wrap-defaults [handler]
  (fn [request]
    (handler (assoc request ::reitit/match match))))

(defmacro with-handler [[handler-binding] & more]
  (let [[txs body] (api-stub/extract-txs-body more)]
    `(with-system-data [{node# :blaze.db/node
                         handler# :blaze.interaction/vread} config]
       ~txs
       (let [~handler-binding (-> handler# wrap-defaults (wrap-db node#)
                                  wrap-error)]
         ~@body))))

(deftest handler-test
  (with-handler [handler]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]]
     [[:delete "Patient" "0"]]]

    (testing "initial version"
      (let [{:keys [status headers body]}
            @(handler {:path-params {:id "0" :vid "1"}})]

        (is (= 200 status))

        (testing "lists no applied preference"
          (is (nil? (get headers "Preference-Applied"))))

        (testing "Transaction time in Last-Modified header"
          (is (= "Thu, 01 Jan 1970 00:00:00 GMT" (get headers "Last-Modified"))))

        (testing "Version in ETag header"
          ;; 1 is the T of the transaction of the resource update
          (is (= "W/\"1\"" (get headers "ETag"))))

        (given body
          :fhir/type := :fhir/Patient
          :id := "0"
          [:meta :versionId] := #fhir/id "1"
          [:meta :lastUpdated] := #fhir/instant #system/date-time "1970-01-01T00:00:00Z")))

    (testing "deleted version"
      (let [{:keys [status headers body]}
            @(handler {:path-params {:id "0" :vid "2"}})]

        (is (= 410 status))

        (testing "Transaction time in Last-Modified header"
          (is (= "Thu, 01 Jan 1970 00:00:00 GMT" (get headers "Last-Modified"))))

        (testing "Version in ETag header"
          ;; 2 is the T of the transaction of the resource deletion
          (is (= "W/\"2\"" (get headers "ETag"))))

        (given body
          :fhir/type := :fhir/OperationOutcome
          [:issue 0 :severity] := #fhir/code "error"
          [:issue 0 :code] := #fhir/code "deleted"
          [:issue 0 :diagnostics] := #fhir/string "Resource `Patient/0` was deleted in version `2`.")))

    (testing "non existing version"
      (let [{:keys [status headers body]}
            @(handler {:path-params {:id "0" :vid "3"}})]

        (is (= 404 status))

        (testing "has no Last-Modified header"
          (is (nil? (get headers "Last-Modified"))))

        (testing "has no ETag header"
          (is (nil? (get headers "ETag"))))

        (testing "disallows caching"
          (is (= "no-cache" (get headers "Cache-Control"))))

        (given body
          :fhir/type := :fhir/OperationOutcome
          [:issue 0 :severity] := #fhir/code "error"
          [:issue 0 :code] := #fhir/code "not-found"
          [:issue 0 :diagnostics] := #fhir/string "Resource `Patient/0` with version `3` was not found.")))

    (testing "invalid version"
      (let [{:keys [status headers body]}
            @(handler {:path-params {:id "0" :vid "a"}})]

        (is (= 404 status))

        (testing "has no Last-Modified header"
          (is (nil? (get headers "Last-Modified"))))

        (testing "has no ETag header"
          (is (nil? (get headers "ETag"))))

        (testing "disallows caching"
          (is (= "no-cache" (get headers "Cache-Control"))))

        (given body
          :fhir/type := :fhir/OperationOutcome
          [:issue 0 :severity] := #fhir/code "error"
          [:issue 0 :code] := #fhir/code "not-found"
          [:issue 0 :diagnostics] := #fhir/string "Resource `Patient/0` with the given version was not found."))))

  (testing "with deleted history version"
    (with-handler [handler]
      [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean false}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean false}]]
       [[:delete-history-version "Patient" "0" 2]]]

      (testing "the deleted version doesn't exist anymore"
        (let [{:keys [status headers body]}
              @(handler {:path-params {:id "0" :vid "2"}})]

          (is (= 404 status))

          (testing "has no ETag header"
            (is (nil? (get headers "ETag"))))

          (given body
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :code] := #fhir/code "not-found"
            [:issue 0 :diagnostics] := #fhir/string "Resource `Patient/0` with version `2` was not found.")))

      (testing "the other versions still exist"
        (doseq [[vid active] [["1" #fhir/boolean false] ["3" #fhir/boolean false]]]
          (given @(handler {:path-params {:id "0" :vid vid}})
            :status := 200
            [:body :active] := active)))))

  (testing "with deleted history"
    (with-handler [handler]
      [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean false}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]
       [[:delete-history "Patient" "0"]]]

      (testing "initial version doesn't exist anymore"
        (let [{:keys [status headers body]}
              @(handler {:path-params {:id "0" :vid "1"}})]

          (is (= 404 status))

          (testing "has no Last-Modified header"
            (is (nil? (get headers "Last-Modified"))))

          (testing "has no ETag header"
            (is (nil? (get headers "ETag"))))

          (given body
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :code] := #fhir/code "not-found"
            [:issue 0 :diagnostics] := #fhir/string "Resource `Patient/0` with version `1` was not found.")))

      (testing "current version still exists"
        (let [{:keys [status headers body]}
              @(handler {:path-params {:id "0" :vid "2"}})]

          (is (= 200 status))

          (testing "Transaction time in Last-Modified header"
            (is (= "Thu, 01 Jan 1970 00:00:00 GMT" (get headers "Last-Modified"))))

          (testing "Version in ETag header"
            ;; 2 is the T of the transaction of the resource deletion
            (is (= "W/\"2\"" (get headers "ETag"))))

          (given body
            :fhir/type := :fhir/Patient
            :id := "0"
            :active := #fhir/boolean true)))

      (testing "version 3 doesn't exist"
        (let [{:keys [status headers body]}
              @(handler {:path-params {:id "0" :vid "3"}})]

          (is (= 404 status))

          (testing "has no Last-Modified header"
            (is (nil? (get headers "Last-Modified"))))

          (testing "has no ETag header"
            (is (nil? (get headers "ETag"))))

          (given body
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :code] := #fhir/code "not-found"
            [:issue 0 :diagnostics] := #fhir/string "Resource `Patient/0` with version `3` was not found."))))))

(deftest handler-summary-test
  (with-handler [handler]
    [[[:put patient-with-non-summary-element]]
     [[:put (assoc patient-with-non-summary-element :gender #fhir/code "male")]]
     [[:delete "Patient" "0"]]]

    (testing "with _summary=true"
      (doseq [[prefer preference-applied]
              [[nil nil]
               ["handling=strict" "handling=strict"]
               ["handling=lenient" "handling=lenient"]
               ;; an invalid handling preference counts as absent
               ["handling=invalid" nil]
               ;; the vread interaction doesn't apply the return preference
               ["return=minimal" nil]]]
        (let [{:keys [status headers body]}
              @(handler (cond-> {:path-params {:id "0" :vid "1"}
                                 :query-params {"_summary" "true"}}
                          prefer (assoc :headers {"prefer" prefer})))]

          (is (= 200 status))

          (testing "lists the applied preference"
            (is (= preference-applied (get headers "Preference-Applied"))))

          (testing "Version in ETag header"
            (is (= "W/\"1\"" (get headers "ETag"))))

          (testing "the resource is subsetted"
            (is (subsetted? body)))

          (given body
            :fhir/type := :fhir/Patient
            :id := "0"
            [:meta :versionId] := #fhir/id "1"
            :gender := #fhir/code "female"
            :multipleBirth := nil))))

    (testing "with _summary=false"
      (let [{:keys [status body]}
            @(handler {:path-params {:id "0" :vid "1"}
                       :query-params {"_summary" "false"}})]

        (is (= 200 status))

        (testing "the resource isn't subsetted"
          (is (not (subsetted? body))))

        (given body
          :multipleBirth := #fhir/boolean true)))

    (testing "with _summary=true on deleted version"
      (let [{:keys [status body]}
            @(handler {:path-params {:id "0" :vid "3"}
                       :query-params {"_summary" "true"}})]

        (is (= 410 status))

        (given body
          :fhir/type := :fhir/OperationOutcome
          [:issue 0 :code] := #fhir/code "deleted")))

    (testing "with unsupported _summary value"
      (doseq [summary ["text" "data" "count"]]
        (testing "and lenient handling"
          (let [{:keys [status body]}
                @(handler {:path-params {:id "0" :vid "1"}
                           :query-params {"_summary" summary}})]

            (is (= 200 status))

            (testing "the complete resource is returned"
              (is (not (subsetted? body)))
              (given body
                :multipleBirth := #fhir/boolean true))))

        (testing "and strict handling"
          (let [{:keys [status headers body]}
                @(handler {:path-params {:id "0" :vid "1"}
                           :headers {"prefer" "handling=strict"}
                           :query-params {"_summary" summary}})]

            (is (= 422 status))

            (testing "lists no applied preference"
              (is (nil? (get headers "Preference-Applied"))))

            (given body
              :fhir/type := :fhir/OperationOutcome
              [:issue 0 :code] := #fhir/code "not-supported"
              [:issue 0 :diagnostics] := (type/string (str "Unsupported _summary search param with value(s): " summary)))))))))
