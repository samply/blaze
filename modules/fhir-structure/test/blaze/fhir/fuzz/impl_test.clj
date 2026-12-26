(ns blaze.fhir.fuzz.impl-test
  (:require
   [blaze.anomaly :as ba]
   [blaze.fhir.fuzz.impl :as impl]
   [blaze.test-util :as tu]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [deftest is testing]]))

(st/instrument)

(test/use-fixtures :each tu/fixture)

(def ^:private bytes-of-value
  (byte-array [1 2 3]))

(defn- write-value [_]
  bytes-of-value)

(deftest check-round-trip-test
  (testing "returns the written bytes if the value comes back unchanged"
    (is (identical? bytes-of-value
                    (impl/check-round-trip "CBOR" (constantly :value) write-value :value))))

  (testing "a changed value is a finding"
    (is (thrown-with-msg?
         AssertionError #"^The CBOR round trip changed the value\. \{:value :value, :reparsed :other\}$"
         (impl/check-round-trip "CBOR" (constantly :other) write-value :value))))

  (testing "an anomaly while writing is a finding"
    (is (thrown-with-msg?
         AssertionError #"^Can't write a parsed value\. \{:value :value, :anomaly .*msg-102512.*\}$"
         (impl/check-round-trip "JSON" (constantly :value) (constantly (ba/fault "msg-102512")) :value)))))

(deftest check-summary-test
  (testing "returns nil if the summary parses"
    (is (nil? (impl/check-summary (constantly :summary) "Patient" bytes-of-value))))

  (testing "parses the summary variant of the type"
    (let [args (volatile! nil)]
      (impl/check-summary (fn [& more] (vreset! args more) :summary) "Patient" bytes-of-value)
      (is (= ["Patient" :summary bytes-of-value] @args))))

  (testing "an anomaly while parsing the summary is a finding"
    (is (thrown-with-msg?
         AssertionError #"^Can't parse the summary of a written value\. \{:type \"Patient\", :anomaly .*msg-102639.*\}$"
         (impl/check-summary (constantly (ba/unsupported "msg-102639")) "Patient" bytes-of-value)))))
