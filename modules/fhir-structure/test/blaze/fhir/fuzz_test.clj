(ns blaze.fhir.fuzz-test
  (:require
   [blaze.fhir.fuzz :as fuzz]
   [blaze.fhir.fuzz-spec]
   [blaze.test-util :as tu]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [deftest is testing]]))

(set! *warn-on-reflection* true)
(st/instrument)

(test/use-fixtures :each tu/fixture)

(def ^:private target
  (fuzz/json-target))

(defn- check [^String source]
  (target (.getBytes source "UTF-8")))

(deftest json-target-test
  (testing "a valid resource passes all checks"
    (is (nil? (check "{\"resourceType\":\"Patient\",\"id\":\"0\",\"gender\":\"female\"}"))))

  (testing "a resource containing a resource passes all checks"
    (is (nil? (check "{\"resourceType\":\"Bundle\",\"type\":\"collection\",\"entry\":[{\"resource\":{\"resourceType\":\"Patient\",\"id\":\"0\"}}]}"))))

  (testing "an invalid resource isn't a finding"
    (is (nil? (check "{\"resourceType\":\"Patient\",\"gender\":1}"))))

  (testing "invalid JSON isn't a finding"
    (is (nil? (check "{\"resourceType\":")))))
