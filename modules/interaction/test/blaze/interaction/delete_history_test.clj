(ns blaze.interaction.delete-history-test
  "Specifications relevant for the FHIR delete-history interaction:

  https://build.fhir.org/http.html#delete-history"
  (:require
   [blaze.db.api-stub :as api-stub :refer [with-system-data]]
   [blaze.db.spec]
   [blaze.db.tx-log :as-alias tx-log]
   [blaze.fhir.test-util]
   [blaze.interaction.delete-history]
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

(def ^:private config
  (assoc api-stub/mem-node-config
         :blaze.interaction/delete-history
         {:node (ig/ref :blaze.db/node)
          :page-id-cipher (ig/ref :blaze.test/page-id-cipher)}
         :blaze.test/page-id-cipher {}))

(deftest init-test
  (testing "nil config"
    (given-failed-system {:blaze.interaction/delete-history nil}
      :key := :blaze.interaction/delete-history
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `map?))

  (testing "missing config"
    (given-failed-system {:blaze.interaction/delete-history {}}
      :key := :blaze.interaction/delete-history
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `(fn ~'[%] (contains? ~'% :node))
      [:cause-data ::s/problems 1 :pred] := `(fn ~'[%] (contains? ~'% :page-id-cipher))))

  (testing "invalid node"
    (given-failed-system (assoc-in config [:blaze.interaction/delete-history :node] ::invalid)
      :key := :blaze.interaction/delete-history
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :via] := [:blaze.db/node]
      [:cause-data ::s/problems 0 :val] := ::invalid))

  (testing "invalid page-id-cipher"
    (given-failed-system (assoc-in config [:blaze.interaction/delete-history :page-id-cipher] ::invalid)
      :key := :blaze.interaction/delete-history
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :via] := [:blaze/page-id-cipher]
      [:cause-data ::s/problems 0 :val] := ::invalid)))

(defmacro with-handler [[handler-binding] & more]
  (let [[txs body] (api-stub/extract-txs-body more)]
    `(with-system-data [{handler# :blaze.interaction/delete-history} config]
       ~txs
       (let [~handler-binding handler#]
         ~@body))))

(def ^:private step-clock-config
  "Like `config` but with a step clock, so that the transaction with t = n
  happens at epoch + n seconds."
  (-> (assoc config :blaze.test/step-clock {:start (Instant/ofEpochSecond 1)})
      (assoc-in [::tx-log/local :clock] (ig/ref :blaze.test/step-clock))))

(def ^:private request
  {:path-params {:id "0"}
   ::reitit/match {:data {:fhir.resource/type "Patient"}}})

(deftest last-change-test
  (testing "a resource that doesn't exist has no last change"
    (with-handler [handler]
      (given @(handler request)
        :status := 204
        :headers :? empty?)))

  (testing "a purged patient has no last change"
    (with-handler [handler]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]
       [[:patient-purge "0"]]]

      (given @(handler request)
        :status := 204
        :headers :? empty?)))

  (testing "with two versions"
    (with-system-data [{handler :blaze.interaction/delete-history} step-clock-config]
      [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean false}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

      (testing "the deletion is the last change"
        (given @(handler request)
          :status := 204
          [:headers "ETag"] := "W/\"3-0\""
          [:headers "Last-Modified"] := "Thu, 01 Jan 1970 00:00:03 GMT"))

      (testing "a second deletion returns the earlier last change"
        (given @(handler request)
          :status := 204
          [:headers "ETag"] := "W/\"3-0\""
          [:headers "Last-Modified"] := "Thu, 01 Jan 1970 00:00:03 GMT"))))

  (testing "with one version, the creation is the last change"
    (with-system-data [{handler :blaze.interaction/delete-history} step-clock-config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (given @(handler request)
        :status := 204
        [:headers "ETag"] := "W/\"1-0\""
        [:headers "Last-Modified"] := "Thu, 01 Jan 1970 00:00:01 GMT"))))

(deftest handler-test
  (testing "Returns No Content on non-existing resource"
    (with-handler [handler]
      (let [{:keys [status body]}
            @(handler
              {:path-params {:id "0"}
               ::reitit/match {:data {:fhir.resource/type "Patient"}}})]

        (is (= 204 status))

        (is (nil? body)))))

  (testing "Returns No Content on successful history deletion"
    (with-handler [handler]
      [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean false}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

      (let [{:keys [status body]}
            @(handler
              {:path-params {:id "0"}
               ::reitit/match {:data {:fhir.resource/type "Patient"}}})]

        (is (= 204 status))

        (is (nil? body))))))
