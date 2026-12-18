(ns blaze.fhir.operation.evaluate-measure.middleware.params-test
  (:require
   [blaze.async.comp :as ac]
   [blaze.fhir.operation.evaluate-measure :as-alias evaluate-measure]
   [blaze.fhir.operation.evaluate-measure.middleware.params :as params]
   [blaze.fhir.operation.evaluate-measure.test-util :refer [wrap-error]]
   [blaze.fhir.util :as fu]
   [blaze.test-util :as tu]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [deftest is testing]]
   [juxt.iota :refer [given]]
   [taoensso.timbre :as log]))

(st/instrument)
(log/set-min-level! :trace)

(test/use-fixtures :each tu/fixture)

(def operation-outcome-uri
  #fhir/uri "http://terminology.hl7.org/CodeSystem/operation-outcome")

(def handler
  "This testing handler wraps the request into a future.

   If an error arises, it returns a normal ring response map.
   If no error arises, it returns the original request."
  (-> (params/wrap-coerce-params ac/completed-future)
      wrap-error))

(deftest wrap-coerce-params-test
  (testing "period start"
    (testing "missing"
      (let [{:keys [status body]}
            @(handler {:params {}})]

        (is (= 400 status))

        (is (= :fhir/OperationOutcome (:fhir/type body)))

        (given (-> body :issue first)
          :severity := #fhir/code "error"
          :code := #fhir/code "value"
          [:details :coding 0 :system] := operation-outcome-uri
          [:details :coding 0 :code] := #fhir/code "MSG_PARAM_INVALID"
          :diagnostics := #fhir/string "Missing required parameter `periodStart`."
          [:expression first] := #fhir/string "periodStart")))

    (testing "invalid"
      (let [{:keys [status body]}
            @(handler {:params {"periodStart" "a"}})]

        (is (= 400 status))

        (is (= :fhir/OperationOutcome (:fhir/type body)))

        (given (-> body :issue first)
          :severity := #fhir/code "error"
          :code := #fhir/code "value"
          [:details :coding 0 :system] := operation-outcome-uri
          [:details :coding 0 :code] := #fhir/code "MSG_PARAM_INVALID"
          :diagnostics := #fhir/string "Invalid parameter `periodStart` with value `a`. Should be a date in format YYYY, YYYY-MM or YYYY-MM-DD."
          [:expression first] := #fhir/string "periodStart"))))

  (testing "period end"
    (testing "missing"
      (let [{:keys [status body]}
            @(handler {:params {"periodStart" "2015"}})]

        (is (= 400 status))

        (is (= :fhir/OperationOutcome (:fhir/type body)))

        (given (-> body :issue first)
          :severity := #fhir/code "error"
          :code := #fhir/code "value"
          [:details :coding 0 :system] := operation-outcome-uri
          [:details :coding 0 :code] := #fhir/code "MSG_PARAM_INVALID"
          :diagnostics := #fhir/string "Missing required parameter `periodEnd`."
          [:expression first] := #fhir/string "periodEnd")))

    (testing "invalid"
      (let [{:keys [status body]}
            @(handler {:params {"periodStart" "2015" "periodEnd" "a"}})]

        (is (= 400 status))

        (is (= :fhir/OperationOutcome (:fhir/type body)))

        (given (-> body :issue first)
          :severity := #fhir/code "error"
          :code := #fhir/code "value"
          [:details :coding 0 :system] := operation-outcome-uri
          [:details :coding 0 :code] := #fhir/code "MSG_PARAM_INVALID"
          :diagnostics := #fhir/string "Invalid parameter `periodEnd` with value `a`. Should be a date in format YYYY, YYYY-MM or YYYY-MM-DD."
          [:expression first] := #fhir/string "periodEnd"))))

  (testing "valid period"
    (testing "with params"
      (let [{::evaluate-measure/keys [params]}
            @(handler {:params {"periodStart" "2020"
                                "periodEnd" "2021"}})]

        (given params
          [:period 0] := #system/date"2020"
          [:period 1] := #system/date"2021")))

    (testing "with resource"
      (let [{::evaluate-measure/keys [params]}
            @(handler
              {:body
               (fu/parameters
                "periodStart" #fhir/date #system/date "2020"
                "periodEnd" #fhir/date #system/date "2021")})]

        (given params
          [:period 0] := #system/date"2020"
          [:period 1] := #system/date"2021"))))

  (testing "measure"
    (testing "invalid (only POST)"
      (let [request {:request-method :post
                     :body
                     (fu/parameters
                      "periodStart" #fhir/date #system/date "2014"
                      "periodEnd" #fhir/date #system/date "2015"
                      "measure" #fhir/date #system/date "2015")}
            {:keys [status body]} @(handler request)]

        (is (= 400 status))

        (is (= :fhir/OperationOutcome (:fhir/type body)))

        (given (-> body :issue first)
          :severity := #fhir/code "error"
          :code := #fhir/code "value"
          :diagnostics := #fhir/string "Invalid parameter `measure` with value `2015`. Should be a string.")))

    (testing "valid (both GET and POST)"
      (doseq [request
              [{:params
                {"periodStart" "2015"
                 "periodEnd" "2016"
                 "measure" "measure-202606"}}
               {:body
                (fu/parameters
                 "periodStart" #fhir/date #system/date "2014"
                 "periodEnd" #fhir/date #system/date "2015"
                 "measure" #fhir/string "measure-202606")}]]
        (let [{::evaluate-measure/keys [params]}
              @(handler request)]

          (given params
            :measure := "measure-202606")))))

  (testing "report type"
    (testing "invalid"
      (let [{:keys [status body]}
            @(handler
              {:request-method :get
               :params
               {"periodStart" "2014"
                "periodEnd" "2015"
                "reportType" "<invalid>"}})]

        (is (= 400 status))

        (is (= :fhir/OperationOutcome (:fhir/type body)))

        (given (-> body :issue first)
          :severity := #fhir/code "error"
          :code := #fhir/code "value"
          :diagnostics := #fhir/string "Invalid parameter `reportType` with value `<invalid>`. Should be one of `subject`, `subject-list` or `population`.")))

    (testing "subject-list is not possible with a GET request"
      (let [{:keys [status body]}
            @(handler
              {:request-method :get
               :params
               {"reportType" "subject-list"
                "periodStart" "2014"
                "periodEnd" "2015"}})]

        (is (= 422 status))

        (is (= :fhir/OperationOutcome (:fhir/type body)))

        (given (-> body :issue first)
          :severity := #fhir/code "error"
          :code := #fhir/code "not-supported"
          :diagnostics := #fhir/string "The parameter `reportType` with value `subject-list` is not supported for GET requests. Please use POST or one of `subject` or `population`.")))

    (testing "subject-list on POST request"
      (let [{::evaluate-measure/keys [params]}
            @(handler
              {:request-method :post
               :body
               (fu/parameters
                "periodStart" #fhir/date #system/date "2014"
                "periodEnd" #fhir/date #system/date "2015"
                "reportType" #fhir/code "subject-list")})]

        (given params
          :report-type := "subject-list")))

    (testing "default"
      (testing "is population for normal requests"
        (let [{::evaluate-measure/keys [params]}
              @(handler
                {:request-method :get
                 :params
                 {"periodStart" "2014"
                  "periodEnd" "2015"}})]

          (given params
            :report-type := "population")))

      (testing "is subject for subject requests"
        (let [{::evaluate-measure/keys [params]}
              @(handler
                {:request-method :get
                 :params
                 {"periodStart" "2014"
                  "periodEnd" "2015"
                  "subject" "foo"}})]

          (given params
            :report-type := "subject")))))

  (testing "parameters"
    (testing "are read from the nested Parameters resource (only POST)"
      (let [{::evaluate-measure/keys [params]}
            @(handler
              {:request-method :post
               :body
               (fu/parameters
                "periodStart" #fhir/date #system/date "2014"
                "periodEnd" #fhir/date #system/date "2015"
                "parameters" (fu/parameters "Gender" #fhir/string "female"))})]

        (given params
          [:parameters :fhir/type] := :fhir/Parameters
          [:parameters :parameter 0 :name :value] := "Gender"
          [:parameters :parameter 0 :value :value] := "female")))

    (testing "are absent for GET requests"
      (let [{::evaluate-measure/keys [params]}
            @(handler
              {:request-method :get
               :params
               {"periodStart" "2014"
                "periodEnd" "2015"}})]

        (is (not (contains? params :parameters))))))

  (testing "measure as Measure resource"
    (testing "is read from the Parameters resource"
      (let [{::evaluate-measure/keys [params]}
            @(handler
              {:request-method :post
               :body
               (fu/parameters
                "periodStart" #fhir/date #system/date "2014"
                "periodEnd" #fhir/date #system/date "2015"
                "measure" {:fhir/type :fhir/Measure
                           :url #fhir/uri "url-110328"})})]

        (given params
          [:measure-resource :fhir/type] := :fhir/Measure
          [:measure-resource :url] := #fhir/uri "url-110328")

        (testing "there is no measure reference"
          (is (not (contains? params :measure))))))

    (testing "is absent on a measure reference"
      (let [{::evaluate-measure/keys [params]}
            @(handler
              {:request-method :post
               :body
               (fu/parameters
                "periodStart" #fhir/date #system/date "2014"
                "periodEnd" #fhir/date #system/date "2015"
                "measure" #fhir/string "url-111038")})]

        (given params
          :measure := "url-111038")

        (testing "there is no measure resource"
          (is (not (contains? params :measure-resource))))))

    (testing "invalid"
      (testing "no Measure resource"
        (let [{:keys [status body]}
              @(handler
                {:request-method :post
                 :body
                 (fu/parameters
                  "periodStart" #fhir/date #system/date "2014"
                  "periodEnd" #fhir/date #system/date "2015"
                  "measure" {:fhir/type :fhir/Library})})]

          (is (= 400 status))

          (given (-> body :issue first)
            :severity := #fhir/code "error"
            :code := #fhir/code "value"
            [:details :coding 0 :code] := #fhir/code "MSG_PARAM_INVALID"
            :diagnostics := #fhir/string "Invalid parameter `measure`. Should be a string or a Measure resource."
            [:expression first] := #fhir/string "measure")))

      (testing "Measure without url"
        (let [{:keys [status body]}
              @(handler
                {:request-method :post
                 :body
                 (fu/parameters
                  "periodStart" #fhir/date #system/date "2014"
                  "periodEnd" #fhir/date #system/date "2015"
                  "measure" {:fhir/type :fhir/Measure})})]

          (is (= 400 status))

          (given (-> body :issue first)
            :severity := #fhir/code "error"
            :code := #fhir/code "value"
            [:details :coding 0 :code] := #fhir/code "MSG_PARAM_INVALID"
            :diagnostics := #fhir/string "Invalid parameter `measure`. The Measure resource has to have a url."
            [:expression first] := #fhir/string "measure")))

      (testing "on a Measure instance"
        (let [{:keys [status body]}
              @(handler
                {:request-method :post
                 :path-params {:id "0"}
                 :body
                 (fu/parameters
                  "periodStart" #fhir/date #system/date "2014"
                  "periodEnd" #fhir/date #system/date "2015"
                  "measure" {:fhir/type :fhir/Measure
                             :url #fhir/uri "url-110328"})})]

          (is (= 400 status))

          (given (-> body :issue first)
            :severity := #fhir/code "error"
            :code := #fhir/code "value"
            [:details :coding 0 :code] := #fhir/code "MSG_PARAM_INVALID"
            :diagnostics := #fhir/string "The parameter `measure` can't be a Measure resource on a Measure instance."
            [:expression first] := #fhir/string "measure")))))

  (testing "subject"
    (testing "local ref"
      (let [{::evaluate-measure/keys [params]}
            @(handler
              {:request-method :get
               :params
               {"periodStart" "2014"
                "periodEnd" "2015"
                "subject" "Foo/173216"}})]

        (given params
          :subject-ref := ["Foo" "173216"])))

    (testing "id only"
      (let [{::evaluate-measure/keys [params]}
            @(handler
              {:request-method :get
               :params
               {"periodStart" "2014"
                "periodEnd" "2015"
                "subject" "173216"}})]

        (given params
          :subject-ref := "173216")))

    (testing "invalid"
      (let [{:keys [status body]}
            @(handler
              {:params
               {"periodStart" "2014"
                "periodEnd" "2015"
                "subject" "a/1"}})]

        (is (= 400 status))

        (is (= :fhir/OperationOutcome (:fhir/type body)))

        (given (-> body :issue first)
          :severity := #fhir/code "error"
          :code := #fhir/code "value"
          [:details :coding 0 :system] := operation-outcome-uri
          [:details :coding 0 :code] := #fhir/code "MSG_PARAM_INVALID"
          :diagnostics := #fhir/string "Invalid parameter `subject` with value `a/1`. Should be a reference."
          [:expression first] := #fhir/string "subject")))))
