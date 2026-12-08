(ns blaze.middleware.fhir.output-test
  (:require
   [blaze.byte-string :as bs]
   [blaze.fhir.parsing-context]
   [blaze.fhir.spec :as fhir-spec]
   [blaze.fhir.spec-spec]
   [blaze.fhir.spec.type :as type]
   [blaze.fhir.test-util :refer [structure-definition-repo]]
   [blaze.fhir.writing-context]
   [blaze.handler.util-spec]
   [blaze.http.util-spec]
   [blaze.middleware.fhir.output :refer [wrap-binary-output wrap-output]]
   [blaze.middleware.fhir.output-spec]
   [blaze.module.test-util.ring :refer [call]]
   [blaze.test-util :as tu]
   [clojure.data.xml :as xml]
   [clojure.java.io :as io]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [deftest is testing]]
   [integrant.core :as ig]
   [juxt.iota :refer [given]]
   [ring.core.protocols :as rp]
   [ring.util.response :as ring]
   [taoensso.timbre :as log])
  (:import
   [java.io ByteArrayOutputStream]))

(set! *warn-on-reflection* true)
(st/instrument)
(log/set-min-level! :trace)

(test/use-fixtures :each tu/fixture)

(def ^:private parsing-context
  (ig/init-key
   :blaze.fhir/parsing-context
   {:structure-definition-repo structure-definition-repo}))

(def ^:private writing-context
  (ig/init-key
   :blaze.fhir/writing-context
   {:structure-definition-repo structure-definition-repo}))

(defn- resource-handler-200 [resource]
  (wrap-output
   (fn [_ respond _]
     (respond (ring/response resource)))
   writing-context))

(def ^:private resource-handler-200-with-patient
  "A handler which just returns a patient."
  (wrap-output
   (fn [_ respond _]
     (respond (ring/response {:fhir/type :fhir/Patient :id "0"})))
   writing-context))

(def ^:private resource-handler-200-with-headers
  "A handler which returns a patient with a Vary and a Preference-Applied
  header."
  (wrap-output
   (fn [_ respond _]
     (respond (-> (ring/response {:fhir/type :fhir/Patient :id "0"})
                  (ring/header "Vary" "Origin")
                  (ring/header "Preference-Applied" "handling=strict"))))
   writing-context))

(def ^:private resource-handler-404
  "A handler which returns a 404 Not Found response with an OperationOutcome."
  (wrap-output
   (fn [_ respond _]
     (respond (ring/not-found {:fhir/type :fhir/OperationOutcome})))
   writing-context))

(defn- resource-handler-without-body
  "A handler which returns a response with `status` and no body."
  [status]
  (wrap-output
   (fn [_ respond _]
     (respond (ring/status status)))
   writing-context))

(defn- binary-resource-handler-200
  "A handler which uses the binary middleware and
  returns a binary resource."
  [{:keys [content-type data]}]
  (wrap-binary-output
   (fn [_ respond _]
     (respond
      (ring/response
       (cond-> {:fhir/type :fhir/Binary}
         data (assoc :data (type/base64Binary data))
         content-type (assoc :contentType (type/code content-type))))))
   writing-context))

(def ^:private binary-resource-handler-200-honoring-summary
  "A handler which uses the binary middleware and returns a binary resource
  without data if the `_summary` query param is given, like the read
  interaction does."
  (wrap-binary-output
   (fn [{:keys [query-params]} respond _]
     (respond
      (ring/response
       (cond-> {:fhir/type :fhir/Binary :contentType #fhir/code "text/plain"}
         (nil? (get query-params "_summary"))
         (assoc :data #fhir/base64Binary "MTA1NjE0Cg==")))))
   writing-context))

(defn- binary-resource-handler-without-body
  "A handler which uses the binary middleware and
  returns a response with `status` and no body."
  [status]
  (wrap-binary-output
   (fn [_ respond _]
     (respond (ring/status status)))
   writing-context))

(defn- parse-json [body]
  (let [out (ByteArrayOutputStream.)]
    (rp/write-body-to-stream body nil out)
    (fhir-spec/parse-json parsing-context (.toByteArray out))))

(deftest json-test
  (testing "JSON is the default"
    (testing "without accept header"
      (given (call resource-handler-200-with-patient {})
        :status := 200
        [:headers "Content-Type"] := "application/fhir+json;charset=utf-8"
        [:headers "Vary"] := "Prefer, Accept"
        [:headers "Preference-Applied"] := nil
        [:body parse-json] := {:fhir/type :fhir/Patient :id "0"})

      (testing "not modified"
        (given (call (resource-handler-without-body 304) {})
          :status := 304
          [:headers "Content-Type"] := nil
          [:headers "Vary"] := "Prefer, Accept"
          :body := nil)))

    (testing "with accept header"
      (doseq [[accept content-type] [["*/*" "application/fhir+json;charset=utf-8"]
                                     ["application/*" "application/fhir+json;charset=utf-8"]
                                     ["text/*" "text/json;charset=utf-8"]]]
        (given (call resource-handler-200-with-patient {:headers {"accept" accept}})
          :status := 200
          [:headers "Content-Type"] := content-type
          [:headers "Vary"] := "Prefer, Accept"
          [:body parse-json] := {:fhir/type :fhir/Patient :id "0"}))))

  (testing "possible accept headers"
    (doseq [[accept content-type] [["application/fhir+json" "application/fhir+json;charset=utf-8"]
                                   ["application/json" "application/json;charset=utf-8"]
                                   ["text/json" "text/json;charset=utf-8"]
                                   ["application/fhir+xml;q=0.9, application/fhir+json;q=1.0" "application/fhir+json;charset=utf-8"]
                                   ["Application/FHIR+JSON" "application/fhir+json;charset=utf-8"]
                                   ["application/fhir+xml;Q=0.9, application/fhir+json" "application/fhir+json;charset=utf-8"]
                                   ["application/fhir+xml;q=0, application/fhir+json;q=0.1" "application/fhir+json;charset=utf-8"]]]
      (given (call resource-handler-200-with-patient {:headers {"accept" accept}})
        :status := 200
        [:headers "Content-Type"] := content-type
        [:headers "Vary"] := "Prefer, Accept"
        [:headers "Preference-Applied"] := nil
        [:body parse-json] := {:fhir/type :fhir/Patient :id "0"})))

  (testing "not acceptable accept headers"
    (doseq [accept ["text/plain" "json" ";" "application/fhir+json;q=0"]]
      (is (nil? (call resource-handler-200-with-patient {:headers {"accept" accept}})))))

  (testing "_format overrides"
    (doseq [[accept format content-type] [["application/fhir+xml" "application/fhir+json" "application/fhir+json;charset=utf-8"]
                                          ["application/fhir+xml" "application/json" "application/json;charset=utf-8"]
                                          ["application/fhir+xml" "text/json" "text/json;charset=utf-8"]
                                          ["application/fhir+xml" "json" "application/fhir+json;charset=utf-8"]
                                          ["*/*" "application/fhir+json" "application/fhir+json;charset=utf-8"]
                                          ["*/*" "application/json" "application/json;charset=utf-8"]
                                          ["*/*" "text/json" "text/json;charset=utf-8"]
                                          ["*/*" "json" "application/fhir+json;charset=utf-8"]]]
      (given (call resource-handler-200-with-patient
                   {:headers {"accept" accept}
                    :query-params {"_format" format}})
        :status := 200
        [:headers "Content-Type"] := content-type
        [:headers "Vary"] := "Prefer"
        [:body parse-json] := {:fhir/type :fhir/Patient :id "0"})))

  (testing "invalid _format falls back to the accept header"
    (given (call resource-handler-200-with-patient
                 {:headers {"accept" "application/fhir+json"}
                  :query-params {"_format" "foo"}})
      :status := 200
      [:headers "Content-Type"] := "application/fhir+json;charset=utf-8"
      [:headers "Vary"] := "Prefer, Accept"
      [:body parse-json] := {:fhir/type :fhir/Patient :id "0"}))

  (testing "keeps the Vary and Preference-Applied headers of the handler"
    (given (call resource-handler-200-with-headers {})
      :status := 200
      [:headers "Vary"] := "Origin, Prefer, Accept"
      [:headers "Preference-Applied"] := "handling=strict"))

  (testing "error response"
    (given (call resource-handler-404 {})
      :status := 404
      [:headers "Content-Type"] := "application/fhir+json;charset=utf-8"
      [:headers "Vary"] := "Prefer, Accept"
      [:body parse-json :fhir/type] := :fhir/OperationOutcome))

  (testing "responses without body vary by Prefer, because preferences like
            return=minimal or respond-async lead to them"
    (doseq [status [201 202 204]]
      (given (call (resource-handler-without-body status) {})
        :status := status
        [:headers "Content-Type"] := nil
        [:headers "Vary"] := "Prefer, Accept"
        :body := nil))))

(defn- parse-xml [body]
  (let [out (ByteArrayOutputStream.)]
    (rp/write-body-to-stream body nil out)
    (with-open [reader (io/reader (.toByteArray out))]
      (fhir-spec/conform-xml (xml/parse reader)))))

(deftest xml-test
  (testing "possible accept headers"
    (doseq [[accept content-type]
            [["application/fhir+xml" "application/fhir+xml;charset=utf-8"]
             ["application/xml" "application/xml;charset=utf-8"]
             ["text/xml" "text/xml;charset=utf-8"]
             ["application/fhir+json;q=0.9, application/fhir+xml;q=1.0" "application/fhir+xml;charset=utf-8"]
             ["application/fhir+json;x=\"a, b\";q=0.9, application/fhir+xml" "application/fhir+xml;charset=utf-8"]
             ;; Safari
             ["text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8" "application/xml;charset=utf-8"]
             ;; Chrome
             ["text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8,application/signed-exchange;v=b3;q=0.9" "application/xml;charset=utf-8"]
             ;; Edge
             ["text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,image/apng,*/*;q=0.8,application/signed-exchange;v=b3;q=0.9" "application/xml;charset=utf-8"]
             ;; Firefox
             ["text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8" "application/xml;charset=utf-8"]]]
      (given (call resource-handler-200-with-patient {:headers {"accept" accept}})
        :status := 200
        [:headers "Content-Type"] := content-type
        [:headers "Vary"] := "Prefer, Accept"
        [:headers "Preference-Applied"] := nil
        [:body parse-xml] := {:fhir/type :fhir/Patient :id "0"})))

  (testing "_format overrides"
    (doseq [[accept format content-type] [["application/fhir+json" "application/fhir+xml" "application/fhir+xml;charset=utf-8"]
                                          ["application/fhir+json" "application/xml" "application/xml;charset=utf-8"]
                                          ["application/fhir+json" "text/xml" "text/xml;charset=utf-8"]
                                          ["application/fhir+json" "xml" "application/fhir+xml;charset=utf-8"]
                                          ["*/*" "application/fhir+xml" "application/fhir+xml;charset=utf-8"]
                                          ["*/*" "application/xml" "application/xml;charset=utf-8"]
                                          ["*/*" "text/xml" "text/xml;charset=utf-8"]
                                          ["*/*" "xml" "application/fhir+xml;charset=utf-8"]]]
      (given (call resource-handler-200-with-patient
                   {:headers {"accept" accept}
                    :query-params {"_format" format}})
        :status := 200
        [:headers "Content-Type"] := content-type
        [:headers "Vary"] := "Prefer"
        [:body parse-xml] := {:fhir/type :fhir/Patient :id "0"})))

  (testing "not modified"
    (given (call (resource-handler-without-body 304) {:headers {"accept" "application/fhir+xml"}})
      :status := 304
      [:headers "Content-Type"] := nil
      [:headers "Vary"] := "Prefer, Accept"
      :body := nil))

  (testing "responses without body vary by Prefer, because preferences like
            return=minimal or respond-async lead to them"
    (doseq [status [201 202 204]]
      (given (call (resource-handler-without-body status) {:headers {"accept" "application/fhir+xml"}})
        :status := status
        [:headers "Content-Type"] := nil
        [:headers "Vary"] := "Prefer, Accept"
        :body := nil)))

  (testing "failing XML emit"
    (given (call (resource-handler-200 {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "foo\u001Ebar"}) {:headers {"accept" "application/fhir+xml"}})
      :status := 200
      [:headers "Content-Type"] := "application/fhir+xml;charset=utf-8"
      [:headers "Vary"] := "Prefer, Accept"
      [:body parse-xml :fhir/type] := :fhir/Patient
      [:body parse-xml :gender] := #fhir/code "foo?bar")))

(deftest binary-resource-test
  (testing "by default, the binary data gets wrapped inside a JSON FHIR-resource"
    (given (call (binary-resource-handler-200 {:content-type nil :data "MTA1NjE0Cg=="}) {:headers {}})
      :status := 200
      [:headers "Content-Type"] := "application/fhir+json;charset=utf-8"
      [:headers "Vary"] := "Prefer, Accept"
      [:headers "Preference-Applied"] := nil
      [:body parse-json] := {:fhir/type :fhir/Binary
                             :data #fhir/base64Binary "MTA1NjE0Cg=="}))

  (testing "explicitly requesting the binary data to be wrapped inside a FHIR-resource (both as JSON and as XML)"
    (doseq [[accept-header content-type body-parser]
            [["application/fhir+json" "application/fhir+json;charset=utf-8" parse-json]
             ["application/fhir+xml" "application/fhir+xml;charset=utf-8" parse-xml]]]
      (given (call (binary-resource-handler-200 {:content-type "text/plain" :data "MTA1NjE0Cg=="}) {:headers {"accept" accept-header}})
        :status := 200
        [:headers "Content-Type"] := content-type
        [:headers "Vary"] := "Prefer, Accept"
        [:body body-parser] := {:fhir/type :fhir/Binary
                                :contentType #fhir/code "text/plain"
                                :data #fhir/base64Binary "MTA1NjE0Cg=="})))

  (testing "_format overrides the accept header"
    (given (call (binary-resource-handler-200 {:content-type "text/plain" :data "MTA1NjE0Cg=="})
                 {:headers {"accept" "text/plain"}
                  :query-params {"_format" "application/fhir+json"}})
      :status := 200
      [:headers "Content-Type"] := "application/fhir+json;charset=utf-8"
      [:headers "Vary"] := "Prefer"
      [:body parse-json] := {:fhir/type :fhir/Binary
                             :contentType #fhir/code "text/plain"
                             :data #fhir/base64Binary "MTA1NjE0Cg=="}))

  (testing "explicitly requesting raw binary data"
    (testing "with valid data"
      (testing "requesting the same non-FHIR content-type as the one provided by the binary-resource"
        (given (call (binary-resource-handler-200 {:content-type "text/binary-resource-content-type" :data "MTA1NjE0Cg=="}) {:headers {"accept" "text/binary-resource-content-type"}})
          :status := 200
          [:headers "Content-Type"] := "text/binary-resource-content-type"
          [:headers "Vary"] := "Prefer, Accept"
          [:headers "Preference-Applied"] := nil
          [:body bs/from-byte-array] := #blaze/byte-string"3130353631340A"))

      (testing "requesting a different non-FHIR content-type from the one provided by the binary-resource"
        (testing "when the binary-resource explicitly states its content-type"
          (given (call (binary-resource-handler-200 {:content-type "text/actual-binary-resource-content-type" :data "MTA1NjE0Cg=="}) {:headers {"accept" "text/requested-non-fhir-content-type"}})
            :status := 200
            [:headers "Content-Type"] := "text/actual-binary-resource-content-type"
            [:headers "Vary"] := "Prefer, Accept"
            [:body bs/from-byte-array] := #blaze/byte-string"3130353631340A"))

        (testing "when the binary-resource does not explicitly states its content-type"
          (given (call (binary-resource-handler-200 {:content-type nil :data "MTA1NjE0Cg=="}) {:headers {"accept" "text/requested-non-fhir-content-type"}})
            :status := 200
            [:headers "Content-Type"] := "application/octet-stream"
            [:headers "Vary"] := "Prefer, Accept"
            [:body bs/from-byte-array] := #blaze/byte-string"3130353631340A"))))

    (testing "without data"
      (testing "requesting the same non-FHIR content-type as the one provided by the binary-resource"
        (given (call (binary-resource-handler-200 {:content-type "text/binary-resource-content-type"}) {:headers {"accept" "text/binary-resource-content-type"}})
          :status := 200
          [:headers "Content-Type"] := "text/binary-resource-content-type"
          [:headers "Vary"] := "Prefer, Accept"
          :body := nil))

      (testing "requesting a different non-FHIR content-type from the one provided by the binary resource"
        (testing "when the binary-resource explicitly states its content-type"
          (given (call (binary-resource-handler-200 {:content-type "text/actual-binary-resource-content-type"}) {:headers {"accept" "text/any-requested-non-fhir-content-type"}})
            :status := 200
            [:headers "Content-Type"] := "text/actual-binary-resource-content-type"
            [:headers "Vary"] := "Prefer, Accept"
            :body := nil))

        (testing "when the binary-resource does not explicitly states its content-type"
          (given (call (binary-resource-handler-200 {:content-type nil}) {:headers {"accept" "text/requested-non-fhir-content-type"}})
            :status := 200
            [:headers "Content-Type"] := "application/octet-stream"
            [:headers "Vary"] := "Prefer, Accept"
            :body := nil)))

      (testing "without body at all"
        (doseq [status [200 201 204]]
          (given (call (binary-resource-handler-without-body status) {:headers {"accept" "text/any-requested-non-fhir-content-type"}})
            :status := status
            [:headers "Content-Type"] := nil
            [:headers "Vary"] := "Prefer, Accept"
            :body := nil))))

    (testing "failing binary emit / with invalid data"
      (given (call (binary-resource-handler-200 {:content-type "text/actual-binary-resource-content-type" :data "MTANjECg=="}) {:headers {"accept" "text/any-requested-non-fhir-content-type"}})
        :status := 500
        [:headers "Content-Type"] := "application/fhir+json"
        [:headers "Vary"] := "Accept"
        [:body parse-json :fhir/type] := :fhir/OperationOutcome
        [:body parse-json :issue 0 :diagnostics] := #fhir/string "Input byte array has wrong 4-byte ending unit"))))

(deftest binary-resource-summary-test
  (testing "the summary applies to the binary resource as FHIR resource"
    (given (call binary-resource-handler-200-honoring-summary
                 {:headers {"accept" "application/fhir+json"}
                  :query-params {"_summary" "true"}})
      :status := 200
      [:headers "Content-Type"] := "application/fhir+json;charset=utf-8"
      [:headers "Vary"] := "Prefer, Accept"
      [:body parse-json] := {:fhir/type :fhir/Binary
                             :contentType #fhir/code "text/plain"}))

  (testing "the summary doesn't apply to the raw binary data"
    (given (call binary-resource-handler-200-honoring-summary
                 {:headers {"accept" "text/plain"}
                  :query-params {"_summary" "true" "foo" "bar"}})
      :status := 200
      [:headers "Content-Type"] := "text/plain"
      [:headers "Vary"] := "Prefer, Accept"
      [:body bs/from-byte-array] := #blaze/byte-string"3130353631340A")))

(deftest not-acceptable-test
  (is (nil? (call resource-handler-200-with-patient {:headers {"accept" "text/plain"}})))

  (testing "with accept all, the response has no body and varies by accept"
    (given (call (wrap-output
                  (fn [_ respond _] (respond (ring/response {:fhir/type :fhir/Patient})))
                  writing-context {:accept-all? true})
                 {:headers {"accept" "text/plain"}})
      :status := 200
      [:headers "Vary"] := "Accept"
      :body := nil)))
