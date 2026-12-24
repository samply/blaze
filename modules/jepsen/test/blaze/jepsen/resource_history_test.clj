(ns blaze.jepsen.resource-history-test
  (:require
   [blaze.anomaly :as ba]
   [blaze.anomaly-spec]
   [blaze.async.comp :as ac]
   [blaze.fhir-client :as fhir-client]
   [blaze.jepsen.resource-history :as resource-history]
   [blaze.jepsen.resource-history-spec]
   [blaze.test-util :as tu]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [deftest is testing]]
   [jepsen.checker :as checker]
   [jepsen.client :as client]
   [jepsen.generator :as gen]
   [jepsen.generator.test :as gen-test]
   [jepsen.history :as h]
   [jepsen.random :as rand]
   [juxt.iota :refer [given]]))

(st/instrument)

(test/use-fixtures :each tu/fixture)

(def context {:base-uri "base-uri-100000" :timeout 10000})
(def short-timeout-context (assoc context :timeout 10))
(def id "id-173218")

(def ^:private versions
  [{:fhir/type :fhir/Patient :id id
    :meta #fhir/Meta{:versionId #fhir/id "7"}
    :multipleBirth #fhir/integer 2}
   {:fhir/type :fhir/Patient :id id
    :meta #fhir/Meta{:versionId #fhir/id "5"}
    :multipleBirth #fhir/integer 1}])

(defn- history-instance [result]
  (fn [_ type id _]
    (assert (= "Patient" type))
    (assert (= blaze.jepsen.resource-history-test/id id))
    (ac/completed-future result)))

(defn- delete-history [result]
  (fn [_ type id _]
    (assert (= "Patient" type))
    (assert (= blaze.jepsen.resource-history-test/id id))
    (ac/completed-future result)))

(deftest read-test
  (testing "all versions"
    (with-redefs [fhir-client/history-instance (history-instance versions)]
      (is (= {:type :ok :versions [7 5] :value [2 1]}
             (resource-history/read context id)))))

  (testing "no patient"
    (with-redefs [fhir-client/history-instance
                  (history-instance (ba/not-found "msg-173501"))]
      (is (= {:type :ok :versions [] :value []}
             (resource-history/read context id)))))

  (testing "failure"
    (with-redefs [fhir-client/history-instance
                  (history-instance (ba/fault "msg-173526"))]
      (is (= {:type :fail :error "msg-173526"}
             (resource-history/read context id)))))

  (testing "a response that never ends"
    (with-redefs [fhir-client/history-instance (fn [_ _ _ _] (ac/future))]
      (is (= {:type :fail :error "timeout"}
             (resource-history/read short-timeout-context id))))))

(deftest reset-test
  (testing "success"
    (with-redefs [fhir-client/delete-history (delete-history "W/\"8-23\"")]
      (is (= {:type :ok :version 8}
             (resource-history/reset! context id)))))

  (testing "no patient"
    (with-redefs [fhir-client/delete-history (delete-history nil)]
      (is (= {:type :ok :version 0}
             (resource-history/reset! context id)))))

  (testing "the outcome of a failed reset is unknown"
    (with-redefs [fhir-client/delete-history
                  (delete-history (ba/fault "msg-173702"))]
      (is (= {:type :info :error "msg-173702"}
             (resource-history/reset! context id)))))

  (testing "a response that never ends"
    (with-redefs [fhir-client/delete-history (fn [_ _ _ _] (ac/future))]
      (is (= {:type :info :error "timeout"}
             (resource-history/reset! short-timeout-context id))))))

(deftest client-test
  (let [client (resource-history/->Client context)]
    (with-redefs [fhir-client/history-instance (history-instance versions)
                  fhir-client/update (fn [_ _ _] (ac/completed-future (first versions)))
                  fhir-client/delete-history (delete-history "W/\"8-23\"")]
      (given (client/invoke! client {:id id} {:type :invoke :f :read :value nil})
        :type := :ok
        :f := :read
        :versions := [7 5]
        :value := [2 1])

      (given (client/invoke! client {:id id} {:type :invoke :f :write :value 2})
        :type := :ok
        :f := :write
        :version := 7
        :value := 2)

      (given (client/invoke! client {:id id} {:type :invoke :f :reset :value nil})
        :type := :ok
        :f := :reset
        :version := 8))))

(def ^:private opts
  {:nodes ["localhost:8080"] :id id :delta-time 0.001 :time-limit 60})

(defn- ops
  "Returns the first `n` operations of a run with random numbers from `seed`."
  [seed n]
  (rand/with-seed seed
    (gen-test/perfect (gen/limit n (:generator (resource-history/blaze-test opts))))))

(defn- reset-intervals
  "Returns the numbers of reads and writes before each reset in `ops`."
  [ops]
  (->> (reductions
        (fn [[n] {:keys [f]}] (if (= :reset f) [0 n] [(inc n)])) [0] ops)
       (keep second)))

(deftest generator-test
  (let [ops (ops 0 10000)
        intervals (reset-intervals ops)]
    (testing "about one of 60 operations is a reset"
      (is (< 130 (count intervals) 210)))

    (testing "resets come at random"
      (is (< 50 (count (set intervals)))))

    (testing "resets can follow each other"
      (is (some zero? intervals)))

    (testing "there are at most 240 reads and writes before a reset"
      (is (= 240 (apply max intervals)))
      (is (< 1 (count (filter #{240} intervals)))))

    (testing "all other operations are reads and writes"
      (is (= #{:read :write :reset} (into #{} (map :f) ops))))

    (testing "all values are different"
      (is (apply distinct? (map :value (filter (comp #{:write} :f) ops))))))

  (testing "a run can start with a reset"
    (is (some #(= :reset (:f (first (ops % 1)))) (range 300)))))

(defn- in-flight
  "Returns the maximum number of operations in flight, including the reset, by the
  number of resets in flight."
  [ops]
  (->> (reductions
        (fn [in-flight {:keys [type f]}]
          (update in-flight f (fnil (if (= :invoke type) inc dec) 0)))
        {} ops)
       (map (fn [{:keys [reset] :or {reset 0} :as in-flight}]
              {reset (reduce + (vals in-flight))}))
       (apply merge-with max)))

(deftest generator-reset-test
  (let [in-flight (rand/with-seed 0
                    (->> (:generator (resource-history/blaze-test (assoc opts :delta-time 0)))
                         (gen/limit 10000)
                         (gen-test/perfect* (gen-test/n+nemesis-context 32))
                         (in-flight)))]
    (testing "a reset doesn't wait for running operations"
      (is (< 1 (in-flight 1))))

    (testing "resets overlap with each other and with running operations"
      (is (< 2 (in-flight 2 0))))))

(deftest checker-test
  (let [checker (:checker (resource-history/blaze-test opts))
        ops [{:process 0 :type :invoke :f :write :value 0}
             {:process 0 :type :ok :f :write :value 0 :version 1}
             {:process 0 :type :invoke :f :read :value nil}
             {:process 0 :type :ok :f :read :value [0] :versions [1]}]]
    (testing "a history without resets is unknown"
      (given (checker/check checker {} (h/history ops) {})
        :valid? := :unknown
        [:version-order :valid?] := true
        [:operations :missing] := #{:reset}))

    (testing "with a reset"
      (given (checker/check
              checker {}
              (h/history
               (into ops [{:process 0 :type :invoke :f :reset :value nil}
                          {:process 0 :type :ok :f :reset :value nil :version 1}]))
              {})
        :valid? := true))))
