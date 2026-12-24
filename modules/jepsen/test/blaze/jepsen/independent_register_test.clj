(ns blaze.jepsen.independent-register-test
  (:require
   [blaze.anomaly-spec]
   [blaze.async.comp :as ac]
   [blaze.fhir-client :as fhir-client]
   [blaze.fhir.spec.type :as type]
   [blaze.jepsen.independent-register :as independent-register]
   [blaze.jepsen.register-spec]
   [blaze.test-util :as tu]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [deftest is testing]]
   [jepsen.checker :as checker]
   [jepsen.client :as client]
   [jepsen.generator :as gen]
   [jepsen.generator.test :as gen-test]
   [jepsen.history :as h]
   [jepsen.independent :as independent]
   [jepsen.store :as store]
   [juxt.iota :refer [given]])
  (:import
   [java.io File]))

(set! *warn-on-reflection* true)
(st/instrument)

(test/use-fixtures :each tu/fixture)

(def base-uri "base-uri-101836")
(def id "id-101845")
(def patient-key 7)
(def patient-id "id-101845-7")
(def multiple-birth 102014)

(def client
  (independent-register/->Client {:base-uri base-uri :timeout 10000}))

(defn- fhir-client-read [base-uri type id _]
  (assert (= blaze.jepsen.independent-register-test/base-uri base-uri))
  (assert (= "Patient" type))
  (assert (= patient-id id))
  (ac/completed-future
   {:fhir/type :fhir/Patient
    :meta #fhir/Meta{:versionId #fhir/id "101903"}
    :multipleBirth (type/integer multiple-birth)}))

(deftest read-test
  (with-redefs [fhir-client/read fhir-client-read]
    (given (client/invoke! client {:id id}
                           {:type :invoke :f :read
                            :value (independent/tuple patient-key nil)})
      :type := :ok
      :f := :read
      :version := 101903
      :value := (independent/tuple patient-key multiple-birth))))

(defn- fhir-client-update [base-uri resource _]
  (assert (= blaze.jepsen.independent-register-test/base-uri base-uri))
  (assert (= patient-id (:id resource)))
  (assert (= (type/integer multiple-birth) (:multipleBirth resource)))
  (ac/completed-future
   (assoc resource :meta #fhir/Meta{:versionId #fhir/id "101903"})))

(deftest write-test
  (with-redefs [fhir-client/update fhir-client-update]
    (given (client/invoke! client {:id id}
                           {:type :invoke :f :write
                            :value (independent/tuple patient-key multiple-birth)})
      :type := :ok
      :f := :write
      :version := 101903
      :value := (independent/tuple patient-key multiple-birth))))

(def ^:private opts
  {:nodes ["localhost:8080"] :id id :delta-time 0.001 :time-limit 60
   :threads-per-key 2 :ops-per-key 20 :concurrency 2})

(deftest generator-test
  (let [ops (gen-test/perfect
             (gen/limit 100 (:generator (independent-register/blaze-test opts))))
        writes (filter (comp #{:write} :f) ops)]
    (is (= #{:read :write} (into #{} (map :f) ops)))
    (is (= #{0 1 2 3 4} (into #{} (map (comp key :value)) ops)))
    (is (apply distinct? (map :value writes)))))

(defn- check [& ops]
  (with-redefs [store/path! (fn [& _] (File/createTempFile "jepsen" nil))]
    (checker/check (:checker (independent-register/blaze-test opts)) {}
                   (h/history ops) {})))

(deftest checker-test
  (testing "each patient has its own order"
    (given (check {:process 0 :type :invoke :f :write :value (independent/tuple 0 0)}
                  {:process 0 :type :ok :f :write :value (independent/tuple 0 0) :version 2}
                  {:process 0 :type :invoke :f :read :value (independent/tuple 1 nil)}
                  {:process 0 :type :ok :f :read :value (independent/tuple 1 nil) :version 0})
      :valid? := true))

  (testing "an outdated read is invalid"
    (given (check {:process 0 :type :invoke :f :write :value (independent/tuple 0 0)}
                  {:process 0 :type :ok :f :write :value (independent/tuple 0 0) :version 2}
                  {:process 0 :type :invoke :f :read :value (independent/tuple 0 nil)}
                  {:process 0 :type :ok :f :read :value (independent/tuple 0 nil) :version 0})
      :valid? := false
      [:version-order :failures] := [0]))

  (testing "a kind of operation is missing"
    (given (check {:process 0 :type :invoke :f :write :value (independent/tuple 0 0)}
                  {:process 0 :type :ok :f :write :value (independent/tuple 0 0) :version 2})
      :valid? := :unknown
      [:operations :missing] := #{:read})))
