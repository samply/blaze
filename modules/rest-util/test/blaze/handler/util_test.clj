(ns blaze.handler.util-test
  (:require
   [blaze.async.comp-spec]
   [blaze.handler.util :as handler-util]
   [blaze.http.util-spec]
   [blaze.luid.spec]
   [blaze.test-util :as tu :refer [given-failed-future]]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [are deftest is testing]]
   [cognitect.anomalies :as anom]
   [juxt.iota :refer [given]]))

(set! *warn-on-reflection* true)
(st/instrument)

(test/use-fixtures :each tu/fixture)

(deftest async-status-location-test
  (testing "the Content-Location header contains the async status endpoint URL"
    (is (= "http://localhost:8080/fhir/__async-status/AAAAAAAAAAAAAAAA"
           (get-in
            (handler-util/async-status-location
             {:status 202}
             {:context-path "/fhir"}
             {:blaze/base-url "http://localhost:8080"}
             {:fhir/type :fhir/Task :id "AAAAAAAAAAAAAAAA"})
            [:headers "Content-Location"])))))

(deftest format-request-test
  (testing "without query string"
    (is (= "GET [base]/foo"
           (handler-util/format-request {:request-method :get :uri "/foo"}))))

  (testing "with query string"
    (is (= "POST [base]/foo?bar=baz"
           (handler-util/format-request
            {:request-method :post :uri "/foo" :query-string "bar=baz"})))))

(deftest preference-test
  (testing "return"
    (are [headers res] (= res (handler-util/preference headers "return"))
      {"prefer" "return=representation"} :blaze.preference.return/representation
      {"prefer" "respond-async,return=representation"} :blaze.preference.return/representation
      {"prefer" "return=minimal"} :blaze.preference.return/minimal
      {"prefer" "return=OperationOutcome"} :blaze.preference.return/OperationOutcome
      {"prefer" "return=invalid"} nil
      {"prefer" "return=invalid, return=minimal"} nil
      {"prefer" "return=minimal, return=invalid"} :blaze.preference.return/minimal
      {"prefer" "return=minimal, return=representation"} :blaze.preference.return/minimal
      {"prefer" "handling=strict"} nil
      {"prefer" ""} nil))

  (testing "handling"
    (are [headers res] (= res (handler-util/preference headers "handling"))
      {"prefer" "handling=strict"} :blaze.preference.handling/strict
      {"prefer" "handling=lenient"} :blaze.preference.handling/lenient
      {"prefer" "handling=invalid"} nil
      {"prefer" "handling"} nil
      {"prefer" "handling=invalid, handling=strict"} nil
      {"prefer" "handling=strict, handling=invalid"} :blaze.preference.handling/strict
      {"prefer" "handling=lenient, handling=strict"} :blaze.preference.handling/lenient
      {"prefer" ""} nil
      {} nil
      nil nil))

  (testing "respond-async"
    (are [headers res] (= res (handler-util/preference headers "respond-async"))
      {"prefer" "respond-async"} :blaze.preference/respond-async
      {"prefer" "handling=strict,respond-async"} :blaze.preference/respond-async
      {"prefer" "respond-async,handling=strict"} :blaze.preference/respond-async
      {"prefer" "handling=strict"} nil
      {"prefer" ""} nil
      {} nil
      nil nil))

  (testing "other preferences are found next to unknown preferences"
    (are [headers name res] (= res (handler-util/preference headers name))
      {"prefer" "return=representation, foo=bar"} "return" :blaze.preference.return/representation
      {"prefer" "foo=bar,handling=strict"} "handling" :blaze.preference.handling/strict
      {"prefer" "respond-async, foo=bar"} "respond-async" :blaze.preference/respond-async))

  (testing "values of preferences without a fixed set of values aren't checked"
    (are [headers name res] (= res (handler-util/preference headers name))
      {"prefer" "foo=bar"} "foo" :blaze.preference.foo/bar
      {"prefer" "respond-async=foo"} "respond-async" :blaze.preference.respond-async/foo)))

(deftest max-binary-size-test
  (testing "valid values"
    (are [headers res] (= res (handler-util/max-binary-size headers))
      {"prefer" "blaze.max-binary-size=1024"} 1024
      {"prefer" "blaze.max-binary-size=0"} 0
      {"prefer" "blaze.max-binary-size=0010"} 10
      {"prefer" "blaze.max-binary-size=9223372036854775807"} Long/MAX_VALUE
      {"prefer" "blaze.max-binary-size=\"1024\""} 1024
      {"prefer" "BLAZE.MAX-BINARY-SIZE=1024"} 1024
      {"prefer" "return=representation, blaze.max-binary-size=1024"} 1024
      {"prefer" "blaze.max-binary-size=1024,handling=strict"} 1024
      {"prefer" "blaze.max-binary-size=1024, blaze.max-binary-size=2048"} 1024))

  (testing "invalid values"
    (are [headers] (nil? (handler-util/max-binary-size headers))
      {"prefer" "blaze.max-binary-size=large"}
      {"prefer" "blaze.max-binary-size=-1"}
      {"prefer" "blaze.max-binary-size=+1"}
      {"prefer" "blaze.max-binary-size=1.5"}
      {"prefer" "blaze.max-binary-size=1e3"}
      {"prefer" "blaze.max-binary-size= "}
      {"prefer" "blaze.max-binary-size="}
      {"prefer" "blaze.max-binary-size"}
      {"prefer" "blaze.max-binary-size=9223372036854775808"}
      {"prefer" "blaze.max-binary-size=99999999999999999999"}
      {"prefer" "handling=strict, blaze.max-binary-size=large"}
      {"prefer" "blaze.max-binary-size=large, blaze.max-binary-size=1024"}))

  (testing "absent"
    (are [headers] (nil? (handler-util/max-binary-size headers))
      {"prefer" "return=representation"}
      {"prefer" ""}
      {}
      nil)))

(deftest append-applied-preference-test
  (testing "preferences with value"
    (are [preference value] (= value (-> (handler-util/append-applied-preference {:status 200} preference)
                                         (get-in [:headers "Preference-Applied"])))
      :blaze.preference.return/minimal "return=minimal"
      :blaze.preference.return/representation "return=representation"
      :blaze.preference.return/OperationOutcome "return=OperationOutcome"
      :blaze.preference.handling/strict "handling=strict"
      :blaze.preference.handling/lenient "handling=lenient"
      (keyword "blaze.preference.blaze.max-binary-size" "1024") "blaze.max-binary-size=1024"))

  (testing "preferences without value"
    (given (handler-util/append-applied-preference {:status 202} :blaze.preference/respond-async)
      :status := 202
      [:headers "Preference-Applied"] := "respond-async"))

  (testing "appends to already applied preferences"
    (given (-> {:status 200}
               (handler-util/append-applied-preference :blaze.preference/respond-async)
               (handler-util/append-applied-preference :blaze.preference.handling/strict))
      [:headers "Preference-Applied"] := "respond-async, handling=strict"))

  (testing "appends to an existing header"
    (given (handler-util/append-applied-preference
            {:status 200 :headers {"Preference-Applied" "return=minimal"}}
            :blaze.preference.handling/strict)
      [:headers "Preference-Applied"] := "return=minimal, handling=strict")))

(deftest append-vary-test
  (testing "without existing header"
    (given (handler-util/append-vary {:status 200} "Prefer")
      :status := 200
      [:headers "Vary"] := "Prefer"))

  (testing "with existing header"
    (given (-> {:status 200 :headers {"Vary" "Origin"}}
               (handler-util/append-vary "Prefer"))
      [:headers "Vary"] := "Origin, Prefer")))

(deftest operation-outcome-test
  (testing "fault anomaly"
    (given (handler-util/operation-outcome {::anom/category ::anom/fault})
      :fhir/type := :fhir/OperationOutcome
      [:issue 0 :fhir/type] := :fhir.OperationOutcome/issue
      [:issue 0 :severity] := #fhir/code "error"
      [:issue 0 :code] := #fhir/code "exception"))

  (testing "unavailable anomaly"
    (given (handler-util/operation-outcome {::anom/category ::anom/unavailable})
      :fhir/type := :fhir/OperationOutcome
      [:issue 0 :fhir/type] := :fhir.OperationOutcome/issue
      [:issue 0 :severity] := #fhir/code "error"
      [:issue 0 :code] := #fhir/code "transient")

    (testing "with multiple issues"
      (given (handler-util/operation-outcome
              {::anom/category ::anom/unavailable
               :fhir/issues [{:fhir.issues/diagnostics "diagnostics-133454"}]})
        :fhir/type := :fhir/OperationOutcome
        [:issue 0 :fhir/type] := :fhir.OperationOutcome/issue
        [:issue 0 :severity] := #fhir/code "error"
        [:issue 0 :code] := #fhir/code "transient"
        [:issue 0 :diagnostics] := #fhir/string "diagnostics-133454")))

  (testing "single issue"
    (given (handler-util/operation-outcome
            {::anom/category ::anom/fault
             :fhir/issue "too-costly"})
      :fhir/type := :fhir/OperationOutcome
      [:issue 0 :fhir/type] := :fhir.OperationOutcome/issue
      [:issue 0 :severity] := #fhir/code "error"
      [:issue 0 :code] := #fhir/code "too-costly")

    (testing "with detail code"
      (given (handler-util/operation-outcome
              {::anom/category ::anom/fault
               :fhir/issue "structure"
               :fhir/operation-outcome "MSG_JSON_OBJECT"})
        :fhir/type := :fhir/OperationOutcome
        [:issue 0 :fhir/type] := :fhir.OperationOutcome/issue
        [:issue 0 :severity] := #fhir/code "error"
        [:issue 0 :code] := #fhir/code "structure"
        [:issue 0 :details :fhir/type] := :fhir/CodeableConcept
        [:issue 0 :details :coding count] := 1
        [:issue 0 :details :coding 0 :fhir/type] := :fhir/Coding
        [:issue 0 :details :coding 0 :system] := #fhir/uri "http://terminology.hl7.org/CodeSystem/operation-outcome"
        [:issue 0 :details :coding 0 :code] := #fhir/code "MSG_JSON_OBJECT"))

    (testing "with single expression"
      (given (handler-util/operation-outcome
              {::anom/category ::anom/fault
               :fhir/issue "invalid"
               :fhir.issue/expression "expr-082940"})
        :fhir/type := :fhir/OperationOutcome
        [:issue 0 :fhir/type] := :fhir.OperationOutcome/issue
        [:issue 0 :severity] := #fhir/code "error"
        [:issue 0 :code] := #fhir/code "invalid"
        [:issue 0 :expression] := [#fhir/string "expr-082940"]))

    (testing "with multiple expressions"
      (given (handler-util/operation-outcome
              {::anom/category ::anom/fault
               :fhir/issue "invalid"
               :fhir.issue/expression ["expr-082940" "expr-083056"]})
        :fhir/type := :fhir/OperationOutcome
        [:issue 0 :fhir/type] := :fhir.OperationOutcome/issue
        [:issue 0 :severity] := #fhir/code "error"
        [:issue 0 :code] := #fhir/code "invalid"
        [:issue 0 :expression] := [#fhir/string "expr-082940" #fhir/string "expr-083056"])))

  (testing "multiple issues"
    (given (handler-util/operation-outcome
            {::anom/category ::anom/fault
             :fhir/issues
             [{:fhir.issues/code "invariant"
               :fhir.issues/details #fhir/CodeableConcept{:text #fhir/string "text-190546"}
               :fhir.issues/diagnostics "diagnostics-083243"
               :fhir.issues/expression "expr-082940"}
              {:fhir.issues/expression ["expr-082940" "expr-083056"]}]})
      :fhir/type := :fhir/OperationOutcome
      [:issue 0 :fhir/type] := :fhir.OperationOutcome/issue
      [:issue 0 :severity] := #fhir/code "error"
      [:issue 0 :code] := #fhir/code "invariant"
      [:issue 0 :details] := #fhir/CodeableConcept{:text #fhir/string "text-190546"}
      [:issue 0 :expression] := [#fhir/string "expr-082940"]
      [:issue 1 :fhir/type] := :fhir.OperationOutcome/issue
      [:issue 1 :severity] := #fhir/code "error"
      [:issue 1 :code] := #fhir/code "exception"
      [:issue 1 :expression] := [#fhir/string "expr-082940" #fhir/string "expr-083056"])))

(deftest error-response-test
  (testing "fault anomaly"
    (given (handler-util/error-response {::anom/category ::anom/fault})
      :status := 500
      [:body :fhir/type] := :fhir/OperationOutcome
      [:body :issue 0 :fhir/type] := :fhir.OperationOutcome/issue
      [:body :issue 0 :severity] := #fhir/code "error"
      [:body :issue 0 :code] := #fhir/code "exception"))

  (testing "unavailable anomaly"
    (given (handler-util/error-response {::anom/category ::anom/unavailable})
      :status := 503
      [:body :fhir/type] := :fhir/OperationOutcome
      [:body :issue 0 :fhir/type] := :fhir.OperationOutcome/issue
      [:body :issue 0 :severity] := #fhir/code "error"
      [:body :issue 0 :code] := #fhir/code "transient"))

  (testing "exception"
    (given (handler-util/error-response (Exception.))
      :status := 500
      [:body :fhir/type] := :fhir/OperationOutcome
      [:body :issue 0 :fhir/type] := :fhir.OperationOutcome/issue
      [:body :issue 0 :severity] := #fhir/code "error"
      [:body :issue 0 :code] := #fhir/code "exception")

    (testing "with not-found anomaly"
      (given (handler-util/error-response {::anom/category ::anom/not-found})
        :status := 404
        [:body :fhir/type] := :fhir/OperationOutcome
        [:body :issue 0 :fhir/type] := :fhir.OperationOutcome/issue
        [:body :issue 0 :severity] := #fhir/code "error"
        [:body :issue 0 :code] := #fhir/code "not-found"))))

(deftest bundle-error-response-test
  (testing "fault anomaly"
    (given (handler-util/bundle-error-response {::anom/category ::anom/fault})
      :fhir/type := :fhir.Bundle.entry/response
      :status := #fhir/string "500"
      [:outcome :fhir/type] := :fhir/OperationOutcome
      [:outcome :issue 0 :fhir/type] := :fhir.OperationOutcome/issue
      [:outcome :issue 0 :severity] := #fhir/code "error"
      [:outcome :issue 0 :code] := #fhir/code "exception")))

(deftest method-not-found-handler-test
  (given (handler-util/not-found-handler {})
    :status := 404
    [:body :fhir/type] := :fhir/OperationOutcome
    [:body :issue 0 :severity] := #fhir/code "error"
    [:body :issue 0 :code] := #fhir/code "not-found"))

(deftest method-not-allowed-handler-test
  (given (handler-util/method-not-allowed-handler
          {:uri "/Patient" :request-method :put})
    :status := 405
    [:body :fhir/type] := :fhir/OperationOutcome
    [:body :issue 0 :severity] := #fhir/code "error"
    [:body :issue 0 :code] := #fhir/code "processing"
    [:body :issue 0 :diagnostics] := #fhir/string "Method PUT not allowed on `/Patient` endpoint."))

(deftest method-not-allowed-anom-test
  (given (handler-util/method-not-allowed-anom "PUT" "Patient/0/_history")
    ::anom/category := ::anom/forbidden
    ::anom/message := "Method PUT not allowed on `Patient/0/_history` endpoint."
    :http/status := 405
    :fhir/issue := "processing"))

(deftest method-not-allowed-batch-handler-test
  (given-failed-future (handler-util/method-not-allowed-batch-handler
                        {:uri "/Patient/0" :request-method :post})
    ::anom/category := ::anom/forbidden
    ::anom/message := "Method POST not allowed on `/Patient/0` endpoint."
    :http/status := 405
    :fhir/issue := "processing"))
