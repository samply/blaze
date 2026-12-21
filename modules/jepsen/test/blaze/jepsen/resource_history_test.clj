(ns blaze.jepsen.resource-history-test
  (:require
   [blaze.async.comp :as ac]
   [blaze.fhir-client :as fhir-client]
   [blaze.fhir.spec.type :as type]
   [blaze.jepsen.resource-history :as resource-history]
   [blaze.test-util :as tu]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [deftest is testing]]
   [jepsen.checker :as checker]
   [jepsen.client :as client]
   [jepsen.history :as h]
   [jepsen.independent :as independent]
   [jepsen.store :as store]
   [juxt.iota :refer [given]])
  (:import
   [java.nio.file Files]
   [java.nio.file.attribute FileAttribute]))

(set! *warn-on-reflection* true)

(st/instrument)

(test/use-fixtures :each tu/fixture)

(def base-uri "base-uri-100000")
(def id "id-100024")
(def patient-key 3)
(def patient-id "id-100024-3")
(def value "value-100049")

(deftest warm-up-test
  (let [add-ids (atom #{})
        read-ids (atom #{})
        reset-ids (atom #{})
        add-calls (atom 0)
        read-calls (atom 0)
        reset-calls (atom 0)]
    (with-redefs
     [fhir-client/update
      (fn [_ {:keys [id]} _]
        (swap! add-ids conj id)
        (swap! add-calls inc)
        (ac/completed-future nil))
      fhir-client/history-instance
      (fn [_ _ id _]
        (swap! read-ids conj id)
        (swap! read-calls inc)
        (ac/completed-future []))
      fhir-client/delete-history
      (fn [_ _ id _]
        (swap! reset-ids conj id)
        (swap! reset-calls inc)
        (ac/completed-future nil))]
      (resource-history/warm-up! {:base-uri base-uri})
      (is (= resource-history/warm-up-num-ops @add-calls))
      (is (= resource-history/warm-up-num-ops @read-calls))
      (is (= (quot resource-history/warm-up-num-ops
                   resource-history/warm-up-reset-interval)
             @reset-calls))
      (is (= @add-ids @read-ids @reset-ids))
      (is (= 1 (count @add-ids))))))

(def client
  (resource-history/->Client {:base-uri base-uri}))

(defn- version [value]
  {:fhir/type :fhir/Patient
   :identifier [(type/identifier {:value (type/string value)})]})

(defn- fhir-client-history-instance [base-uri type id _]
  (assert (= blaze.jepsen.resource-history-test/base-uri base-uri))
  (assert (= "Patient" type))
  (assert (= patient-id id))
  (ac/completed-future [(version "value-2") (version "value-1")]))

(deftest read-test
  (with-redefs [fhir-client/history-instance fhir-client-history-instance]
    (given (client/invoke! client {:id id}
                           {:type :invoke :f :read
                            :value (independent/tuple patient-key nil)})
      :type := :ok
      :f := :read
      :value := (independent/tuple patient-key ["value-2" "value-1"]))))

(defn- fhir-client-update [base-uri resource _]
  (assert (= blaze.jepsen.resource-history-test/base-uri base-uri))
  (assert (= patient-id (:id resource)))
  (assert (= [(type/identifier {:value (type/string value)})]
             (:identifier resource)))
  (ac/completed-future resource))

(deftest add-test
  (with-redefs [fhir-client/update fhir-client-update]
    (given (client/invoke! client {:id id}
                           {:type :invoke :f :add
                            :value (independent/tuple patient-key value)})
      :type := :ok
      :f := :add
      :value := (independent/tuple patient-key value))))

(defn- fhir-client-delete-history [base-uri type id _]
  (assert (= blaze.jepsen.resource-history-test/base-uri base-uri))
  (assert (= "Patient" type))
  (assert (= patient-id id))
  (ac/completed-future nil))

(deftest reset-test
  (with-redefs [fhir-client/delete-history fhir-client-delete-history]
    (given (client/invoke! client {:id id}
                           {:type :invoke :f :reset
                            :value (independent/tuple patient-key nil)})
      :type := :ok
      :f := :reset
      :value := (independent/tuple patient-key nil))))

(defn- concurrent-adds-history
  "Returns a history in which the processes of each key add one value
  concurrently, after which one of them reads the history of its key."
  [num-keys threads-per-key]
  (let [processes (for [key (range num-keys) i (range threads-per-key)]
                    [(+ (* key threads-per-key) i) key (str "value-" key "-" i)])
        op (fn [type process f key value]
             {:type type :process process :f f
              :value (independent/tuple key value)})]
    (h/history
     (concat
      (for [[process key value] processes]
        (op :invoke process :add key value))
      (for [[process key value] processes]
        (op :ok process :add key value))
      (for [key (range num-keys)
            :let [process (* key threads-per-key)
                  values (for [[_ k value] processes :when (= key k)] value)]
            type [:invoke :ok]]
        (op type process :read key (when (= :ok type) (reverse values)))))
     {:dense-indices? true})))

(defn- check
  "Checks `history` with the checker of `test`, writing the results of the
  independent checker into a temporary store."
  [test history]
  (with-redefs [store/base-dir (str (Files/createTempDirectory "jepsen" (make-array FileAttribute 0)))]
    (checker/check (:checker test) test history {})))

(deftest checker-test
  (let [test (resource-history/blaze-test
              {:id id :delta-time 0.04 :threads-per-key 4 :time-limit 60
               :start-time "start-time-0"})]

    (testing "concurrent adds of 16 processes over 4 keys are linearizable"
      (given (check test (concurrent-adds-history 4 4))
        :valid? := true))

    (testing "a read missing an added value isn't linearizable"
      (given (check test (h/history
                          [{:type :invoke :process 0 :f :add
                            :value (independent/tuple 0 "value-1")}
                           {:type :ok :process 0 :f :add
                            :value (independent/tuple 0 "value-1")}
                           {:type :invoke :process 0 :f :read
                            :value (independent/tuple 0 nil)}
                           {:type :ok :process 0 :f :read
                            :value (independent/tuple 0 [])}]
                          {:dense-indices? true}))
        :valid? := false
        [:failures] := [0]))))
