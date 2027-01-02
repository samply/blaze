(ns blaze.fhir.operation.disk-perf-test
  (:require
   [blaze.async.comp :as ac]
   [blaze.db.api :as d]
   [blaze.db.api-stub :as api-stub :refer [with-db with-system-data]]
   [blaze.fhir.operation.disk-perf]
   [blaze.fhir.spec.type :as type]
   [blaze.fhir.util :as fu]
   [blaze.handler.util :as handler-util]
   [blaze.module.test-util :refer [given-failed-system]]
   [blaze.test-util :as tu]
   [clojure.spec.alpha :as s]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [deftest is testing]]
   [integrant.core :as ig]
   [juxt.iota :refer [given]]
   [taoensso.timbre :as log]))

(st/instrument)
(log/set-min-level! :trace)

(test/use-fixtures :each tu/fixture)

(def ^:private base-url "base-url-113220")

(deftest init-test
  (testing "nil config"
    (given-failed-system {:blaze.fhir.operation/disk-perf nil}
      :key := :blaze.fhir.operation/disk-perf
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `map?))

  (testing "missing config"
    (given-failed-system {:blaze.fhir.operation/disk-perf {}}
      :key := :blaze.fhir.operation/disk-perf
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `(fn ~'[%] (contains? ~'% :clock))))

  (testing "invalid clock"
    (given-failed-system {:blaze.fhir.operation/disk-perf {:clock ::invalid}}
      :key := :blaze.fhir.operation/disk-perf
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :via] := [:blaze/clock]
      [:cause-data ::s/problems 0 :val] := ::invalid)))

(def ^:private config
  (assoc
   api-stub/mem-node-config
   :blaze.fhir.operation/disk-perf
   {:clock (ig/ref :blaze.test/fixed-clock)
    :context-path "/fhir"}
   :blaze/job-scheduler
   {:node (ig/ref :blaze.db/node)
    :clock (ig/ref :blaze.test/fixed-clock)
    :rng-fn (ig/ref :blaze.test/fixed-rng-fn)}))

(defn- wrap-defaults [handler]
  (fn [request]
    (handler
     (assoc request
            :blaze/base-url base-url))))

(defn- wrap-job-scheduler [handler job-scheduler]
  (fn [request]
    (handler (assoc request :blaze/job-scheduler job-scheduler))))

(defn- wrap-error [handler]
  (fn [request]
    (-> (handler request)
        (ac/exceptionally handler-util/error-response))))

(defmacro with-handler [[handler-binding & [node-binding]] & more]
  (let [[txs body] (api-stub/extract-txs-body more)]
    `(with-system-data [{node# :blaze.db/node
                         job-scheduler# :blaze/job-scheduler
                         handler# :blaze.fhir.operation/disk-perf} config]
       ~txs
       (let [~handler-binding (-> handler#
                                  wrap-defaults
                                  (wrap-job-scheduler job-scheduler#)
                                  wrap-error)
             ~(or node-binding '_) node#]
         ~@body))))

(deftest handler-test
  (testing "wrong resource type"
    (with-handler [handler]
      (let [{:keys [status body]} @(handler {:body {:fhir/type :fhir/Patient}})]

        (is (= 400 status))

        (given body
          :fhir/type := :fhir/OperationOutcome
          [:issue 0 :severity] := #fhir/code "error"
          [:issue 0 :code] := #fhir/code "invalid"
          [:issue 0 :diagnostics] := #fhir/string "Expected Parameters resource but was `Patient` resource."))))

  (testing "invalid database parameter"
    (with-handler [handler]
      (doseq [[value msg]
              [[#fhir/integer 1 "Should be of type `code` but was of type `integer`."]
               [#fhir/code "foo" "Should be one of `index`, `transaction` or `resource` but was `foo`."]]]
        (let [{:keys [status body]}
              @(handler {:body (fu/parameters "database" value)})]

          (is (= 400 status))

          (given body
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :code] := #fhir/code "invalid"
            [:issue 0 :diagnostics] := (type/string (str "Invalid value for parameter `database`. " msg)))))))

  (testing "invalid file-size parameter"
    (with-handler [handler]
      (doseq [[value msg]
              [[#fhir/decimal 0.0001M "Should be a decimal between 0.0009765625 and 64 GiBy but was `0.0001`."]
               [#fhir/decimal 100M "Should be a decimal between 0.0009765625 and 64 GiBy but was `100`."]
               [#fhir/integer 1 "Should be of type `decimal` but was of type `integer`."]]]
        (let [{:keys [status body]}
              @(handler {:body (fu/parameters "file-size" value)})]

          (is (= 400 status))

          (given body
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :code] := #fhir/code "invalid"
            [:issue 0 :diagnostics] := (type/string (str "Invalid value for parameter `file-size`. " msg)))))))

  (testing "invalid phase-duration parameter"
    (with-handler [handler]
      (doseq [[value msg]
              [[#fhir/decimal 0M "Should be a decimal between 0.001 and 300 s but was `0`."]
               [#fhir/decimal 301M "Should be a decimal between 0.001 and 300 s but was `301`."]
               [#fhir/integer 10 "Should be of type `decimal` but was of type `integer`."]]]
        (let [{:keys [status body]}
              @(handler {:body (fu/parameters "phase-duration" value)})]

          (is (= 400 status))

          (given body
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :code] := #fhir/code "invalid"
            [:issue 0 :diagnostics] := (type/string (str "Invalid value for parameter `phase-duration`. " msg)))))))

  (testing "invalid max-concurrency parameter"
    (with-handler [handler]
      (doseq [[value msg]
              [[#fhir/integer 0 "Should be of type `positiveInt` but was of type `integer`."]
               [#fhir/positiveInt 1025 "Should be an integer between 1 and 1024 but was `1025`."]
               [#fhir/decimal 4M "Should be of type `positiveInt` but was of type `decimal`."]]]
        (let [{:keys [status body]}
              @(handler {:body (fu/parameters "max-concurrency" value)})]

          (is (= 400 status))

          (given body
            :fhir/type := :fhir/OperationOutcome
            [:issue 0 :severity] := #fhir/code "error"
            [:issue 0 :code] := #fhir/code "invalid"
            [:issue 0 :diagnostics] := (type/string (str "Invalid value for parameter `max-concurrency`. " msg)))))))

  (testing "success"
    (testing "without parameters"
      (doseq [body [nil {:fhir/type :fhir/Parameters}]]
        (with-handler [handler]
          (let [{:keys [status headers]}
                @(handler {:body body})]

            (is (= 202 status))

            (testing "the Content-Location header contains the status endpoint URL"
              (is (= (get headers "Content-Location")
                     (str base-url "/fhir/__async-status/AAAAAAAAAAAAAAAA"))))))))

    (testing "with boundary parameters"
      (doseq [[name value] [["file-size" #fhir/decimal 0.0009765625M]
                            ["file-size" #fhir/decimal 64M]
                            ["phase-duration" #fhir/decimal 0.001M]
                            ["phase-duration" #fhir/decimal 300M]
                            ["max-concurrency" #fhir/positiveInt 1]
                            ["max-concurrency" #fhir/positiveInt 1024]]]
        (with-handler [handler]
          (let [{:keys [status]}
                @(handler {:body (fu/parameters name value)})]

            (is (= 202 status))))))

    (testing "with all parameters"
      (with-handler [handler node]
        (let [{:keys [status headers]}
              @(handler {:body (fu/parameters
                                "database" #fhir/code "index"
                                "file-size" #fhir/decimal 1M
                                "phase-duration" #fhir/decimal 10M
                                "max-concurrency" #fhir/positiveInt 4)})]

          (is (= 202 status))

          (testing "the Content-Location header contains the status endpoint URL"
            (is (= (get headers "Content-Location")
                   (str base-url "/fhir/__async-status/AAAAAAAAAAAAAAAA"))))

          (testing "the job contains all parameters"
            (with-db [db node]
              (given @(d/pull node (d/resource-handle db "Task" "AAAAAAAAAAAAAAAA"))
                [:input count] := 4
                [:input 0 :value] := #fhir/code "index"
                [:input 1 :value :value :value] := 1M
                [:input 1 :value :code] := #fhir/code "GiBy"
                [:input 2 :value :value :value] := 10M
                [:input 2 :value :code] := #fhir/code "s"
                [:input 3 :value] := #fhir/positiveInt 4))))))))
