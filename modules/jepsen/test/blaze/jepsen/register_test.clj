(ns blaze.jepsen.register-test
  (:require
   [blaze.anomaly :as ba]
   [blaze.anomaly-spec]
   [blaze.async.comp :as ac]
   [blaze.fhir-client :as fhir-client]
   [blaze.fhir.spec.type :as type]
   [blaze.jepsen.register :as register]
   [blaze.jepsen.register-spec]
   [blaze.test-util :as tu]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [deftest is testing]]
   [jepsen.checker :as checker]
   [jepsen.client :as client]
   [jepsen.generator :as gen]
   [jepsen.generator.test :as gen-test]
   [jepsen.history :as h]
   [jepsen.nemesis :as nemesis]
   [juxt.iota :refer [given]]))

(st/instrument)

(test/use-fixtures :each tu/fixture)

(def base-uri "base-uri-143457")
(def context {:base-uri base-uri :timeout 10000})
(def short-timeout-context (assoc context :timeout 10))
(def id "id-144012")

(defn- patient [value]
  {:fhir/type :fhir/Patient :id id
   :meta #fhir/Meta{:versionId #fhir/id "144017"}
   :multipleBirth (type/integer value)})

(defn- fhir-client-read [result]
  (fn [base-uri type id _]
    (assert (= blaze.jepsen.register-test/base-uri base-uri))
    (assert (= "Patient" type))
    (assert (= blaze.jepsen.register-test/id id))
    (ac/completed-future result)))

(deftest read-test
  (testing "existing patient"
    (with-redefs [fhir-client/read (fhir-client-read (patient 144614))]
      (is (= {:type :ok :version 144017 :value 144614}
             (register/read context id)))))

  (testing "no patient"
    (with-redefs [fhir-client/read (fhir-client-read (ba/not-found "msg-144125"))]
      (is (= {:type :ok :version 0 :value nil}
             (register/read context id)))))

  (testing "failure"
    (with-redefs [fhir-client/read (fhir-client-read (ba/fault "msg-144236"))]
      (is (= {:type :fail :error "msg-144236"}
             (register/read context id)))))

  (testing "a response that never ends"
    (with-redefs [fhir-client/read (fn [_ _ _ _] (ac/future))]
      (is (= {:type :fail :error "timeout"}
             (register/read short-timeout-context id))))))

(deftest write-test
  (testing "even values are written by an update"
    (with-redefs [fhir-client/update
                  (fn [_ resource _]
                    (assert (= (dissoc (patient 2) :meta) resource))
                    (ac/completed-future (patient 2)))]
      (is (= {:type :ok :version 144017}
             (register/write! context id 2)))))

  (testing "odd values are written by a transaction"
    (with-redefs [fhir-client/transact
                  (fn [_ {[{:keys [resource]}] :entry} _]
                    (assert (= (dissoc (patient 3) :meta) resource))
                    (ac/completed-future
                     {:fhir/type :fhir/Bundle
                      :entry
                      [{:fhir/type :fhir.Bundle/entry
                        :response
                        {:fhir/type :fhir.Bundle.entry/response
                         :etag #fhir/string "W/\"144017\""}}]}))]
      (is (= {:type :ok :version 144017}
             (register/write! context id 3)))))

  (testing "the outcome of a failed write is unknown"
    (with-redefs [fhir-client/update (fn [_ _ _] (ac/completed-future (ba/fault "msg-144508")))
                  fhir-client/transact (fn [_ _ _] (ac/completed-future (ba/fault "msg-144508")))]
      (doseq [value [2 3]]
        (is (= {:type :info :error "msg-144508"}
               (register/write! context id value))))))

  (testing "a response that never ends"
    (with-redefs [fhir-client/update (fn [_ _ _] (ac/future))
                  fhir-client/transact (fn [_ _ _] (ac/future))]
      (doseq [value [2 3]]
        (is (= {:type :info :error "timeout"}
               (register/write! short-timeout-context id value)))))))

(deftest failing-write-test
  (testing "rejected"
    (with-redefs [fhir-client/update
                  (fn [_ {:fhir/keys [type]} _]
                    (assert (= :fhir/Observation type))
                    (ac/completed-future (ba/conflict "msg-185544")))]
      (is (= {:value :rejected} (register/failing-write! context)))))

  (testing "successful"
    (with-redefs [fhir-client/update (fn [_ resource _] (ac/completed-future resource))]
      (is (= {:error "The write wasn't rejected."}
             (register/failing-write! context)))))

  (testing "failed for another reason"
    (with-redefs [fhir-client/update (fn [_ _ _] (ac/completed-future (ba/fault "msg-185701")))]
      (is (= {:error "msg-185701"} (register/failing-write! context)))))

  (testing "a response that never ends"
    (with-redefs [fhir-client/update (fn [_ _ _] (ac/future))]
      (is (= {:error "timeout"} (register/failing-write! short-timeout-context))))))

(deftest trash-sender-test
  (testing "the outcome of the failing write is part of the operation"
    (with-redefs [fhir-client/update (fn [_ _ _] (ac/completed-future (ba/conflict "msg-185544")))]
      (let [op {:type :info :process :nemesis :f :failing-write}]
        (is (= (assoc op :value :rejected)
               (nemesis/invoke! (register/trash-sender "localhost:8080") {} op)))))))

(deftest client-test
  (let [client (register/->Client context)]
    (with-redefs [fhir-client/read (fhir-client-read (patient 144614))
                  fhir-client/update (fn [_ _ _] (ac/completed-future (patient 2)))]
      (given (client/invoke! client {:id id} {:type :invoke :f :read :value nil})
        :type := :ok
        :f := :read
        :version := 144017
        :value := 144614)

      (given (client/invoke! client {:id id} {:type :invoke :f :write :value 2})
        :type := :ok
        :f := :write
        :version := 144017
        :value := 2))))

(def ^:private opts
  {:nodes ["localhost:8080"] :id id :delta-time 0.001 :time-limit 60})

(deftest reads-and-writes-test
  (let [ops (gen-test/perfect (gen/limit 1000 (register/reads-and-writes 5)))
        values (map :value (filter (comp #{:write} :f) ops))]
    (is (= #{:read :write} (into #{} (map :f) ops)))
    (is (= values (range 5 (+ 5 (count values)))))))

(defn- check [& ops]
  (checker/check (:checker (register/blaze-test opts)) {} (h/history ops) {}))

(def ^:private rejected-write
  [{:process :nemesis :type :info :f :failing-write :value nil}
   {:process :nemesis :type :info :f :failing-write :value :rejected}])

(def ^:private successful-write
  [{:process 0 :type :invoke :f :write :value 0}
   {:process 0 :type :ok :f :write :value 0 :version 1}])

(deftest checker-test
  (testing "valid"
    (given (apply check
                  (concat rejected-write successful-write
                          [{:process 0 :type :invoke :f :read :value nil}
                           {:process 0 :type :ok :f :read :value 0 :version 1}]))
      :valid? := true))

  (testing "an outdated read is invalid"
    (given (apply check
                  (concat rejected-write successful-write
                          [{:process 0 :type :invoke :f :read :value nil}
                           {:process 0 :type :ok :f :read :value nil :version 0}]))
      :valid? := false))

  (testing "a missing kind of operation"
    (given (apply check (concat rejected-write successful-write))
      :valid? := :unknown
      [:operations :missing] := #{:read}))

  (testing "a failing write that wasn't rejected"
    (given (apply check
                  (concat successful-write
                          [{:process 0 :type :invoke :f :read :value nil}
                           {:process 0 :type :ok :f :read :value 0 :version 1}
                           {:process :nemesis :type :info :f :failing-write :value nil}
                           {:process :nemesis :type :info :f :failing-write
                            :error "The write wasn't rejected."}]))
      :valid? := :unknown
      [:version-order :valid?] := true
      [:failing-writes :failed-count] := 1)))
