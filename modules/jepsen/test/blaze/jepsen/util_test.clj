(ns blaze.jepsen.util-test
  (:require
   [blaze.anomaly :as ba]
   [blaze.anomaly-spec]
   [blaze.async.comp :as ac]
   [blaze.jepsen.util :as u]
   [blaze.jepsen.util-spec]
   [blaze.test-util :as tu]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [are deftest is testing]]
   [cognitect.anomalies :as anom]
   [juxt.iota :refer [given]]))

(st/instrument)

(test/use-fixtures :each tu/fixture)

(deftest client-context-test
  (given (u/client-context "node-170412")
    :base-uri := "http://node-170412/fhir"
    :timeout := 10000))

(deftest version-test
  (is (= 23 (u/version {:fhir/type :fhir/Patient
                        :meta #fhir/Meta{:versionId #fhir/id "23"}}))))

(deftest etag-version-test
  (testing "ETag of a resource"
    (is (= 23 (u/etag-version "W/\"23\""))))

  (testing "ETag of a history"
    (is (= 23 (u/etag-version "W/\"23-7\"")))))

(deftest error-test
  (are [type] (= {:type type :error "msg-170759"}
                 ((u/error type) {::anom/category ::anom/fault
                                  ::anom/message "msg-170759"}))
    :info :fail))

(deftest await-completion-test
  (let [await-completion #(u/await-completion {:timeout 10} % (u/error :fail))]
    (testing "success"
      (is (= {:type :ok} (await-completion (ac/completed-future {:type :ok})))))

    (testing "failure"
      (is (= {:type :fail :error "msg-191544"}
             (await-completion (ac/completed-future (ba/fault "msg-191544"))))))

    (testing "timeout"
      (is (= {:type :fail :error "timeout"} (await-completion (ac/future)))))))

(deftest writes-test
  (is (= [{:type :invoke :f :write :value 5}
          {:type :invoke :f :write :value 6}]
         (take 2 (u/writes 5)))))
