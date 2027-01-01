(ns blaze.jepsen.checker-test
  (:require
   [blaze.jepsen.checker :as checker]
   [blaze.jepsen.checker-spec]
   [blaze.jepsen.simulation :as sim]
   [blaze.jepsen.transaction-simulation :as txn-sim]
   [blaze.test-util :as tu]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [are deftest is testing]]
   [jepsen.checker :as jc]
   [jepsen.history :as h]
   [jepsen.store :as store]
   [juxt.iota :refer [given]]
   [knossos.history :as kh]
   [knossos.linear :as linear])
  (:import
   [java.nio.file Files]
   [java.nio.file.attribute FileAttribute]))

(set! *warn-on-reflection* true)
(st/instrument)

(test/use-fixtures :each tu/fixture)

(defn- history
  "Creates a history from `ops` of the form `[process type f & [result]]`, each
  one second after the previous one."
  [& ops]
  (h/history
   (map-indexed
    (fn [index [process type f result]]
      (merge {:index index :time (* index 1000000000)
              :process process :type type :f f :value nil}
             result))
    ops)))

(defn- check [checker history]
  (jc/check checker {} history {}))

(defn- check-order [& ops]
  (check (checker/version-order) (apply history ops)))

(defn- write [process version value]
  [[process :invoke :write {:value value}]
   [process :ok :write {:version version :value value}]])

(defn- reset [process version]
  [[process :invoke :reset]
   [process :ok :reset {:version version}]])

(defn- read-register [process version value]
  [[process :invoke :read]
   [process :ok :read {:version version :value value}]])

(defn- read-history [process & entries]
  [[process :invoke :read]
   [process :ok :read {:versions (mapv first entries)
                       :value (mapv second entries)}]])

(defn- check-sequence
  "Checks the history of `ops` running one after the other."
  [& ops]
  (apply check-order (apply concat ops)))

(defn- overlap
  "Interleaves operations so that all of them run at the same time."
  [& ops]
  (concat (map first ops) (map second ops)))

(defn- error-types [{:keys [errors]}]
  (mapv :type errors))

(deftest version-order-write-test
  (testing "ascending versions"
    (given (check-sequence (write 0 1 :a) (write 1 2 :b))
      :valid? := true))

  (testing "an overlapping write can get a lower version than one completed before"
    (given (check-order [0 :invoke :write {:value :a}]
                        [1 :invoke :write {:value :b}]
                        [1 :ok :write {:version 2 :value :b}]
                        [0 :ok :write {:version 1 :value :a}])
      :valid? := true))

  (testing "a write can't get a lower version than a preceding one"
    (given (check-sequence (write 0 2 :a) (write 1 1 :b))
      :valid? := false
      :error-count := 1
      [:errors 0 :type] := :outdated-version
      [:errors 0 :op :process] := 1
      [:errors 0 :min-position] := 2))

  (testing "a write can't get the version a read returned before it was invoked"
    (given (check-sequence (read-register 1 1 :a) (write 0 1 :a))
      :valid? := false
      error-types := [:outdated-version]
      [:errors 0 :op :f] := :write
      [:errors 0 :min-position] := 1))

  (testing "two overlapping writes can't get the same version"
    (given (check-order [0 :invoke :write {:value :a}]
                        [1 :invoke :write {:value :b}]
                        [0 :ok :write {:version 1 :value :a}]
                        [1 :ok :write {:version 1 :value :b}])
      :valid? := false
      error-types := [:duplicate-version]
      [:errors 0 :version] := 1
      [:errors 0 :ops count] := 2)))

(deftest version-order-read-register-test
  (testing "no patient before the first write"
    (given (check-sequence (read-register 0 0 nil) (write 0 1 :a))
      :valid? := true))

  (testing "no patient after the first write"
    (given (check-sequence (write 0 1 :a) (read-register 0 0 nil))
      :valid? := false
      error-types := [:no-matching-state]
      [:errors 0 :op :f] := :read
      [:errors 0 :min-position] := 1))

  (testing "newest version"
    (given (check-sequence (write 0 1 :a) (write 0 2 :b) (read-register 1 2 :b))
      :valid? := true))

  (testing "outdated version after the write completed"
    (given (check-sequence (write 0 1 :a) (write 0 2 :b) (read-register 1 1 :a))
      :valid? := false
      error-types := [:no-matching-state]))

  (testing "either version while the write is running"
    (doseq [[version value] [[1 :a] [2 :b]]]
      (given (check-order [0 :invoke :write {:value :a}]
                          [0 :ok :write {:version 1 :value :a}]
                          [0 :invoke :write {:value :b}]
                          [1 :invoke :read]
                          [1 :ok :read {:version version :value value}]
                          [0 :ok :write {:version 2 :value :b}])
        :valid? := true)))

  (testing "outdated version after another read returned the newest one"
    (given (check-order [0 :invoke :write {:value :a}]
                        [0 :ok :write {:version 1 :value :a}]
                        [0 :invoke :write {:value :b}]
                        [1 :invoke :read]
                        [1 :ok :read {:version 2 :value :b}]
                        [1 :invoke :read]
                        [1 :ok :read {:version 1 :value :a}]
                        [0 :ok :write {:version 2 :value :b}])
      :valid? := false
      error-types := [:no-matching-state]
      [:errors 0 :min-position] := 2))

  (testing "outdated version after an overlapping read returned it as well"
    (given (check-order [0 :invoke :write {:value :a}]
                        [0 :ok :write {:version 1 :value :a}]
                        [1 :invoke :read]
                        [0 :invoke :write {:value :b}]
                        [0 :ok :write {:version 2 :value :b}]
                        [1 :ok :read {:version 1 :value :a}]
                        [1 :invoke :read]
                        [1 :ok :read {:version 1 :value :a}])
      :valid? := false
      :error-count := 1
      [:errors 0 :op :index] := 7
      [:errors 0 :min-position] := 2))

  (testing "wrong value"
    (given (check-sequence (write 0 1 :a) (read-register 1 1 :b))
      :valid? := false))

  (testing "unknown version"
    (are [version value] (= [:no-matching-state]
                            (error-types
                             (check-sequence (write 0 1 :a) (write 0 3 :b)
                                             (read-register 1 version value))))
      2 :a
      2 :b
      4 :a
      4 :b)))

(deftest version-order-read-history-test
  (testing "no patient before the first write"
    (given (check-sequence (read-history 0) (write 0 1 :a))
      :valid? := true))

  (testing "all versions"
    (given (check-sequence (write 0 1 :a) (write 0 2 :b)
                           (read-history 1 [2 :b] [1 :a]))
      :valid? := true))

  (testing "incomplete history"
    (are [entries] (false? (:valid? (check-sequence (write 0 1 :a)
                                                    (write 0 2 :b)
                                                    (write 0 3 :c)
                                                    (apply read-history 1 entries))))
      []
      [[3 :c]]
      [[3 :c] [1 :a]]
      [[3 :c] [2 :b]]
      [[2 :b] [1 :a]]))

  (testing "wrong order"
    (given (check-sequence (write 0 1 :a) (write 0 2 :b)
                           (read-history 1 [1 :a] [2 :b]))
      :valid? := false))

  (testing "wrong value of one version"
    (are [entries] (= [:no-matching-state]
                      (error-types
                       (check-sequence (write 0 1 :a) (write 0 2 :b)
                                       (apply read-history 1 entries))))
      [[2 :c] [1 :a]]
      [[2 :b] [1 :c]]
      [[2 :a] [1 :b]])))

(deftest version-order-reset-test
  (testing "a reset before the first write returns version 0"
    (given (check-sequence (reset 0 0) (read-history 1) (write 0 1 :a))
      :valid? := true)

    (testing "also while the first write is running"
      (given (apply check-order
                    (concat [[0 :invoke :reset]]
                            (write 1 1 :a)
                            [[0 :ok :reset {:version 0}]]))
        :valid? := true))

    (testing "but not after the first write completed"
      (given (check-sequence (write 0 1 :a) (reset 0 0))
        :valid? := false
        error-types := [:no-matching-state]
        [:errors 0 :op :f] := :reset
        [:errors 0 :min-position] := 1)))

  (testing "only the newest version remains"
    (given (check-sequence (write 0 5 :a) (write 0 7 :b) (reset 0 8)
                           (read-history 1 [7 :b]))
      :valid? := true))

  (testing "old versions after the reset completed"
    (given (check-sequence (write 0 5 :a) (write 0 7 :b) (reset 0 8)
                           (read-history 1 [7 :b] [5 :a]))
      :valid? := false
      error-types := [:no-matching-state]
      [:errors 0 :min-position] := 8))

  (testing "either history while the reset is running"
    (doseq [entries [[[7 :b]] [[7 :b] [5 :a]]]]
      (given (apply check-order
                    (concat (write 0 5 :a) (write 0 7 :b)
                            [[0 :invoke :reset]]
                            (apply read-history 1 entries)
                            [[0 :ok :reset {:version 8}]]))
        :valid? := true)))

  (testing "missing versions before the reset"
    (given (check-sequence (write 0 5 :a) (write 0 7 :b)
                           (read-history 1 [7 :b]) (reset 0 8))
      :valid? := false))

  (testing "versions written after the reset"
    (given (check-sequence (write 0 5 :a) (write 0 7 :b) (reset 0 8)
                           (write 0 9 :c) (read-history 1 [9 :c] [7 :b]))
      :valid? := true))

  (testing "a reset without old versions returns the last change"
    (testing "the only write"
      (given (check-sequence (write 0 5 :a) (reset 0 5))
        :valid? := true))

    (testing "an earlier reset"
      (given (check-sequence (write 0 5 :a) (write 0 7 :b) (reset 0 8) (reset 1 8))
        :valid? := true)))

  (testing "a reset can't return a write if there are old versions"
    (given (check-sequence (write 0 5 :a) (write 0 7 :b) (reset 0 7))
      :valid? := false
      error-types := [:no-matching-state]))

  (testing "a reset can't return an outdated last change"
    (given (check-sequence (write 0 5 :a) (write 0 7 :b) (reset 0 8)
                           (write 0 9 :c) (reset 0 8))
      :valid? := false
      error-types := [:no-matching-state]
      [:errors 0 :op :index] := 9))

  (testing "a reset can't return a last change without any version"
    (given (check-sequence (reset 0 1))
      :valid? := false
      error-types := [:no-matching-state :nothing-deleted]))

  (testing "a reset can't have deleted versions if there are no old ones"
    (testing "after the only write"
      (given (check-sequence (write 0 5 :a) (reset 0 8))
        :valid? := false
        error-types := [:nothing-deleted]
        [:errors 0 :version] := 8
        [:errors 0 :ops count] := 1
        [:errors 0 :ops 0 :f] := :reset))

    (testing "after an earlier reset"
      (given (check-sequence (write 0 5 :a) (write 0 7 :b) (reset 0 8) (reset 0 9))
        :valid? := false
        error-types := [:nothing-deleted]
        [:errors 0 :version] := 9)))

  (testing "one of the resets returning the same t has to have deleted the versions"
    (testing "the read shows the result of the reset before any reset started"
      (given (check-order [0 :invoke :write {:value :a}]
                          [0 :ok :write {:version 5 :value :a}]
                          [0 :invoke :write {:value :b}]
                          [0 :ok :write {:version 7 :value :b}]
                          [1 :invoke :read]
                          [1 :ok :read {:versions [7] :value [:b]}]
                          [0 :invoke :reset]
                          [2 :invoke :reset]
                          [0 :ok :reset {:version 8}]
                          [2 :ok :reset {:version 8}])
        :valid? := false
        error-types := [:missing-reset]
        [:errors 0 :version] := 8))

    (testing "the first reset is still running when the second one starts"
      (given (apply check-order
                    (concat (write 0 5 :a) (write 0 7 :b)
                            [[0 :invoke :reset]]
                            (read-history 1 [7 :b])
                            (reset 1 8)
                            [[0 :ok :reset {:version 8}]]))
        :valid? := true))))

(deftest version-order-failed-request-test
  (testing "a failed request makes the result unknown"
    (are [type] (= :unknown (:valid? (check-order [0 :invoke :write {:value :a}]
                                                  [0 type :write {:value :a}]
                                                  [1 :invoke :read]
                                                  [1 :ok :read {:version 1 :value :a}])))
      :info :fail))

  (testing "a request without an answer makes the result unknown"
    (given (check-order [0 :invoke :write {:value :a}]
                        [1 :invoke :read]
                        [1 :ok :read {:version 1 :value :a}])
      :valid? := :unknown)))

(deftest version-order-nemesis-test
  (testing "operations of the nemesis are ignored"
    (given (check-order [:nemesis :info :failing-write]
                        [0 :invoke :write {:value :a}]
                        [:nemesis :info :failing-write]
                        [0 :ok :write {:version 1 :value :a}])
      :valid? := true)))

(deftest version-order-many-errors-test
  (testing "only the first errors are part of the result"
    (given (apply check-sequence (write 0 1 :a)
                  (repeat 11 (read-register 0 0 nil)))
      :valid? := false
      :error-count := 11
      [:errors count] := 10)))

(deftest operations-test
  (testing "all kinds"
    (given (check (checker/operations #{:read :write})
                  (history [0 :invoke :write {:value :a}]
                           [1 :invoke :read]
                           [:nemesis :info :failing-write]
                           [0 :ok :write {:version 1 :value :a}]
                           [1 :ok :read {:version 1 :value :a}]))
      :valid? := true
      :count := {:read 1 :write 1}
      :missing := #{}
      :failed-count := 0
      :failed := []
      ;; 3 seconds each within 4 seconds
      :avg-in-flight := 1.5))

  (testing "one kind is missing"
    (given (check (checker/operations #{:read :write})
                  (history [1 :invoke :read]
                           [1 :ok :read {:version 0 :value nil}]))
      :valid? := :unknown
      :missing := #{:write}))

  (testing "a kind with failed requests only is missing"
    (given (check (checker/operations #{:reset})
                  (history [1 :invoke :reset]
                           [1 :info :reset {:error "msg-172501"}]))
      :valid? := :unknown
      :count := {}
      :missing := #{:reset}))

  (testing "a failed request"
    (given (check (checker/operations #{:read})
                  (history [0 :invoke :read]
                           [0 :ok :read {:version 0 :value nil}]
                           [0 :invoke :read]
                           [0 :fail :read {:error "msg-172402"}]))
      :valid? := :unknown
      :count := {:read 1}
      :missing := #{}
      :failed-count := 1
      [:failed 0 :error] := "msg-172402"))

  (testing "only the first failed requests are part of the result"
    (given (check (checker/operations #{:read})
                  (apply history
                         (mapcat (fn [_] [[0 :invoke :read] [0 :fail :read]])
                                 (range 11))))
      :failed-count := 11
      [:failed count] := 10))

  (testing "a request without an answer"
    (given (check (checker/operations #{:read})
                  (history [0 :invoke :read]
                           [0 :ok :read {:version 0 :value nil}]
                           [0 :invoke :read]))
      :valid? := :unknown
      :failed-count := 1))

  (testing "empty history"
    (given (check (checker/operations #{:read}) (history))
      :valid? := :unknown
      :missing := #{:read}
      :avg-in-flight := 0.0)))

(deftest failing-writes-test
  (let [check (fn [& ops] (check (checker/failing-writes) (apply history ops)))]
    (testing "all writes were rejected"
      (given (check [:nemesis :info :failing-write]
                    [0 :invoke :read]
                    [:nemesis :info :failing-write {:value :rejected}]
                    [0 :ok :read {:version 0 :value nil}]
                    [:nemesis :info :failing-write]
                    [:nemesis :info :failing-write {:value :rejected}])
        :valid? := true
        :rejected-count := 2
        :failed-count := 0
        :failed := []))

    (testing "one write wasn't rejected"
      (given (check [:nemesis :info :failing-write]
                    [:nemesis :info :failing-write {:value :rejected}]
                    [:nemesis :info :failing-write]
                    [:nemesis :info :failing-write {:error "msg-190412"}])
        :valid? := :unknown
        :rejected-count := 1
        :failed-count := 1
        [:failed 0 :error] := "msg-190412"))

    (testing "one write failed without a message"
      (given (check [:nemesis :info :failing-write {:value :rejected}]
                    [:nemesis :info :failing-write {:error nil}])
        :valid? := :unknown
        :failed-count := 1))

    (testing "only the first failed writes are part of the result"
      (given (apply check (repeat 11 [:nemesis :info :failing-write {:error "msg-190530"}]))
        :failed-count := 11
        [:failed count] := 10))

    (testing "failed requests of clients are ignored"
      (given (check [:nemesis :info :failing-write {:value :rejected}]
                    [0 :invoke :read]
                    [0 :fail :read {:error "msg-190618"}])
        :valid? := true))

    (testing "no writes"
      (given (check)
        :valid? := :unknown
        :rejected-count := 0))))

(deftest checker-test
  (testing "valid"
    (given (check (checker/checker #{:read :write})
                  (apply history (concat (write 0 1 :a) (read-register 0 1 :a))))
      :valid? := true
      [:version-order :valid?] := true
      [:operations :valid?] := true))

  (testing "a violation wins over a missing kind"
    (given (check (checker/checker #{:read :write :reset})
                  (apply history (concat (write 0 1 :a) (read-register 0 0 nil))))
      :valid? := false
      [:operations :valid?] := :unknown)))

(defn- knossos-valid? [model history]
  (:valid? (linear/analysis model (kh/index (sim/knossos-history history)))))

(defn- valid? [history]
  (:valid? (check (checker/version-order) (h/history history))))

(defn- compare-with-knossos
  "Returns the frequencies of the results `[knossos-valid? valid?]` of
  simulated histories with the seeds from 0 to `n`."
  [n model opts]
  (->> (range n)
       (pmap #(let [history (sim/history (assoc opts :seed % :threads 5 :num-ops 40))]
                [(knossos-valid? model history) (valid? history)]))
       (frequencies)))

(deftest knossos-comparison-test
  (testing "every history of a correct server is valid"
    (are [model kinds] (= {[true true] 400}
                          (compare-with-knossos 400 model {:kinds kinds}))
      (sim/history-model) :history
      (sim/register-model) :register))

  (testing "every history rejected by Knossos is invalid"
    (doseq [[model kinds bug]
            [[(sim/history-model) :history :stale-read]
             [(sim/history-model) :history :lost-version]
             [(sim/history-model) :history :ignored-reset]
             [(sim/history-model) :history :undone-reset]
             [(sim/history-model) :history :early-reset]
             [(sim/register-model) :register :stale-read]]]
      (testing (str (name kinds) " " (name bug))
        (let [result (compare-with-knossos 400 model {:kinds kinds :bug bug})]
          (is (nil? (result [false true])))
          (is (< 50 (result [false false]))))))))

(deftest large-history-test
  (testing "60,000 operations of 32 threads are checked in a few seconds"
    (doseq [kinds [:register :history]]
      (let [history (h/history (sim/history {:kinds kinds :seed 0 :threads 32
                                             :num-ops 60000 :reset-rate 0.008}))
            start (System/nanoTime)]
        (is (true? (:valid? (check (checker/version-order) history))))
        (is (< (/ (- (System/nanoTime) start) 1e9) 10))))))

;; ---- Preconditions -----------------------------------------------------------

(def ^:private init-op
  {:version 1 :outcome :applied :expected {} :changes {:a true :b true}})

(defn- applied [version expected changes]
  {:outcome :applied :version version :expected expected :changes changes})

(defn- conflict [expected]
  {:outcome :conflict :expected expected})

(defn- execute [process result]
  [[process :invoke :change]
   [process :ok :change result]])

(defn- check-preconditions
  "Checks the history of `ops` after a write of :a and :b with version 1. One of
  them always has to be true."
  [& ops]
  (check (checker/preconditions #(some true? (vals %)))
         (apply history (apply concat (execute 0 init-op) ops))))

(deftest preconditions-test
  (testing "valid"
    (given (check-preconditions
            (execute 0 (applied 2 {:a 1 :b 1} {:a false}))
            (execute 1 (conflict {:a 1 :b 1}))
            (execute 1 {:outcome :refused})
            (execute 1 (applied 3 {:a 2} {:a true}))
            (execute 0 (applied 4 {:a 3 :b 1} {:b false})))
      :valid? := true))

  (testing "two writes can't have the same version"
    (given (check-preconditions
            (overlap (execute 0 (applied 2 {:a 1} {:a true}))
                     (execute 1 (applied 2 {:b 1} {:b true}))))
      :valid? := false
      error-types := [:duplicate-version]
      [:errors 0 :version] := 2))

  (testing "a write expecting an outdated version has to be rejected"
    (testing "also if the invariant still holds"
      (given (check-preconditions
              (execute 0 (applied 2 {:a 1} {:a true}))
              (execute 1 (applied 3 {:a 1 :b 1} {:a false})))
        :valid? := false
        error-types := [:unmet-precondition]
        [:errors 0 :op :version] := 3
        [:errors 0 :current] := {:a 2 :b 1}))

    (testing "the order of the versions counts, not the one of the responses"
      (given (check-preconditions
              (overlap (execute 0 (applied 3 {:b 2} {:b true}))
                       (execute 1 (applied 2 {:b 1} {:b true}))))
        :valid? := true)))

  (testing "a write expecting an unknown version has to be rejected"
    (given (check-preconditions (execute 0 (applied 2 {:c 1} {:c true})))
      :valid? := false
      error-types := [:unmet-precondition]
      [:errors 0 :current] := {}))

  (testing "the invariant has to hold in the state after each write"
    (given (check-preconditions
            (overlap (execute 0 (applied 2 {:a 1} {:a false}))
                     (execute 1 (applied 3 {:b 1} {:b false})))
            (execute 0 (applied 4 {:a 2} {:a true})))
      :valid? := false
      error-types := [:broken-invariant]
      [:errors 0 :op :version] := 3
      [:errors 0 :contents] := {:a false :b false}))

  (testing "a write can't get a lower version than one completed before it was invoked"
    (given (check-preconditions
            (execute 0 (applied 3 {:a 1} {:a true}))
            (execute 1 (applied 2 {:b 1} {:b true})))
      :valid? := false
      error-types := [:outdated-version]
      [:errors 0 :op :version] := 2
      [:errors 0 :min-version] := 3))

  (testing "a write can't get a lower version than one a lookup returned before"
    (given (check-preconditions
            [[0 :invoke :change]]
            (execute 1 (conflict {:a 3}))
            (execute 1 (applied 2 {:b 1} {:b true}))
            [[0 :ok :change (applied 3 {:a 1} {:a true})]]
            (execute 0 (applied 4 {:a 3} {:a true})))
      :valid? := false
      error-types := [:outdated-version :needless-conflict]
      [:errors 0 :op :version] := 2))

  (testing "a conflict"
    (testing "needs a newer version of one of the resources expected"
      (given (check-preconditions (execute 0 (conflict {:a 1 :b 1})))
        :valid? := false
        error-types := [:needless-conflict]
        [:errors 0 :op :outcome] := :conflict))

    (testing "can't be caused by a write of another resource"
      (given (check-preconditions
              (execute 0 (applied 2 {:a 1} {:a true}))
              (execute 1 (conflict {:b 1})))
        :valid? := false
        error-types := [:needless-conflict]))

    (testing "can be caused by a write that is still running"
      (given (check-preconditions
              [[0 :invoke :change]]
              (execute 1 (conflict {:a 1 :b 1}))
              [[0 :ok :change (applied 2 {:b 1} {:b true})]])
        :valid? := true))

    (testing "can't be caused by a write invoked after it was returned"
      (given (check-preconditions
              (execute 1 (conflict {:a 1 :b 1}))
              (execute 0 (applied 2 {:b 1} {:b true})))
        :valid? := false
        error-types := [:needless-conflict]))

    (testing "any newer version counts, not only the next one"
      (given (check-preconditions
              [[0 :invoke :change]]
              (execute 1 (conflict {:a 1}))
              (execute 2 (applied 2 {:a 1} {:a true}))
              [[0 :ok :change (applied 3 {:a 2} {:a true})]])
        :valid? := true)))

  (testing "a failed request makes the result unknown"
    (given (check-preconditions [[0 :invoke :change] [0 :info :change]])
      :valid? := :unknown))

  (testing "only the first errors are part of the result"
    (given (apply check-preconditions (repeat 11 (execute 0 (conflict {:a 1}))))
      :error-count := 11
      [:errors count] := 10)))

(deftest outcomes-test
  (let [check #(check (checker/outcomes #{:join :leave}) (apply history %&))]
    (testing "applied and conflicting operations of all kinds"
      (given (check [0 :ok :join {:outcome :applied}]
                    [0 :ok :join {:outcome :conflict}]
                    [0 :ok :join {:outcome :conflict}]
                    [0 :ok :leave {:outcome :applied}]
                    [0 :ok :leave {:outcome :conflict}]
                    [0 :ok :leave {:outcome :refused}])
        :valid? := true
        :count := {:join {:applied 1 :conflict 2}
                   :leave {:applied 1 :conflict 1 :refused 1}}
        :missing := #{}))

    (testing "without conflicts, the test proves nothing"
      (given (check [0 :ok :join {:outcome :applied}]
                    [0 :ok :join {:outcome :conflict}]
                    [0 :ok :leave {:outcome :applied}])
        :valid? := :unknown
        :missing := #{[:leave :conflict]}))

    (testing "no operations"
      (given (check)
        :valid? := :unknown
        [:missing count] := 4))))

(deftest large-preconditions-test
  (testing "60,000 operations are checked in a few seconds"
    (let [ops (mapcat (fn [n]
                        (concat (execute 0 (applied (+ 2 n) {:a (inc n)} {:a true}))
                                (execute 1 (conflict {:a (inc n) :b 1}))))
                      (range 30000))
          start (System/nanoTime)]
      (is (true? (:valid? (check-preconditions ops))))
      (is (< (/ (- (System/nanoTime) start) 1e9) 10)))))

;; ---- Transactions over Several Patients -------------------------------------

(defn- temp-dir [& _]
  (.toFile (Files/createTempDirectory "jepsen" (make-array FileAttribute 0))))

(defn- write-patients
  "Creates a write of `value` to patients, given `versions`, a map of patient to
  the version returned."
  [process value versions]
  (let [mops (mapv (fn [patient] [:w patient value]) (keys versions))]
    [[process :invoke :write {:value mops}]
     [process :ok :write {:value mops :versions (vec (vals versions))}]]))

(defn- read-patients
  "Creates a read of patients, given `results`, a map of patient to a tuple of
  the version and value returned."
  [process results]
  [[process :invoke :read {:value (mapv (fn [patient] [:r patient nil]) (keys results))}]
   [process :ok :read {:value (mapv (fn [[patient [_ value]]] [:r patient value]) results)
                       :versions (mapv first (vals results))}]])

(defn- check-versions [& ops]
  (check (checker/versions) (apply history (apply concat ops))))

(defn- check-strict-serializability [& ops]
  (with-redefs [store/path! temp-dir]
    (check (checker/strict-serializability) (apply history (apply concat ops)))))

(deftest versions-test
  (testing "valid"
    (given (check-versions (write-patients 0 1 {:a 1 :b 1})
                           (write-patients 0 2 {:a 2})
                           (read-patients 1 {:a [2 2] :b [1 1]}))
      :valid? := true))

  (testing "a missing patient has version 0"
    (given (check-versions (read-patients 0 {:a [0 nil]}))
      :valid? := true))

  (testing "a missing patient can't have a version"
    (given (check-versions (read-patients 0 {:a [1 nil]}))
      :valid? := false
      error-types := [:no-matching-write]))

  (testing "all patients of a write have the same version"
    (given (check-versions (write-patients 0 1 {:a 1 :b 2}))
      :valid? := false
      :error-count := 1
      error-types := [:different-versions]
      [:errors 0 :op :index] := 1))

  (testing "two writes can't have the same version"
    (given (check-versions (overlap (write-patients 0 1 {:a 1 :b 1})
                                    (write-patients 1 2 {:c 1 :d 1})))
      :valid? := false
      error-types := [:duplicate-version]
      [:errors 0 :version] := 1
      [:errors 0 :ops count] := 2))

  (testing "a read"
    (testing "can return a write that is still running"
      (given (check-versions (overlap (write-patients 0 1 {:a 1 :b 1})
                                      (read-patients 1 {:a [1 1]})))
        :valid? := true))

    (testing "can't return a value nobody wrote"
      (given (check-versions (write-patients 0 1 {:a 1 :b 1})
                             (read-patients 1 {:a [1 2]}))
        :valid? := false
        error-types := [:no-matching-write]
        [:errors 0 :op :index] := 3
        [:errors 0 :patient] := :a
        [:errors 0 :version] := 1
        [:errors 0 :value] := 2))

    (testing "can't return a value written to another patient only"
      (given (check-versions (write-patients 0 1 {:a 1 :b 1})
                             (read-patients 1 {:c [1 1]}))
        :valid? := false
        error-types := [:no-matching-write]))

    (testing "can't return the version of another write"
      (given (check-versions (write-patients 0 1 {:a 1 :b 1})
                             (write-patients 0 2 {:a 2 :b 2})
                             (read-patients 1 {:a [2 2] :b [1 2]}))
        :valid? := false
        :error-count := 1
        error-types := [:no-matching-write]
        [:errors 0 :patient] := :b)))

  (testing "a write"
    (testing "can get a lower version than an overlapping one completed before"
      (given (check-versions [[0 :invoke :write {:value [[:w :a 1]]}]]
                             (write-patients 1 2 {:b 2})
                             [[0 :ok :write {:value [[:w :a 1]] :versions [1]}]])
        :valid? := true))

    (testing "can't get a lower version than one completed before it was invoked"
      (given (check-versions (write-patients 0 1 {:a 2})
                             (write-patients 1 2 {:b 1}))
        :valid? := false
        error-types := [:outdated-version]
        [:errors 0 :op :index] := 3
        [:errors 0 :min-version] := 2))

    (testing "can't get the version a read returned before it was invoked"
      (given (check-versions (read-patients 0 {:a [1 1] :b [0 nil]})
                             (write-patients 1 1 {:a 1}))
        :valid? := false
        error-types := [:outdated-version])))

  (testing "a failed request makes the result unknown"
    (given (check-versions (write-patients 0 1 {:a 1 :b 1})
                           [[0 :invoke :write {:value [[:w :a 2]]}]
                            [0 :info :write {:value [[:w :a 2]]}]])
      :valid? := :unknown))

  (testing "only the first errors are part of the result"
    (given (apply check-versions (repeat 11 (read-patients 0 {:a [1 nil]})))
      :error-count := 11
      [:errors count] := 10)))

(deftest strict-serializability-test
  (testing "valid"
    (given (check-strict-serializability
            (write-patients 0 1 {0 1 1 1 2 1})
            (write-patients 0 2 {0 2 1 2})
            (read-patients 1 {0 [2 2] 1 [2 2] 2 [1 1]}))
      :valid? := true))

  (testing "torn read"
    (doseq [results [{0 [2 2] 1 [1 1]} {0 [1 1] 1 [2 2]}]]
      (given (check-strict-serializability
              (write-patients 0 1 {0 1 1 1})
              (overlap (write-patients 0 2 {0 2 1 2})
                       (read-patients 1 results)))
        :valid? := false
        :anomaly-types := [:G-single-item])))

  (testing "stale read"
    (given (check-strict-serializability
            (write-patients 0 1 {0 1 1 1})
            (write-patients 0 2 {0 2 1 2})
            (read-patients 1 {0 [1 1] 1 [1 1]}))
      :valid? := false
      :anomaly-types := [:G-single-item-realtime]))

  (testing "partly visible write"
    (given (check-strict-serializability
            (write-patients 0 1 {0 1 1 1 2 1})
            (overlap (write-patients 0 2 {0 2 1 2})
                     (write-patients 1 3 {1 3 2 3})
                     (read-patients 2 {0 [1 1] 1 [3 3] 2 [3 3]})))
      :valid? := false))

  (testing "reads seeing two independent writes in different orders"
    (given (check-strict-serializability
            (write-patients 0 1 {0 1 1 1})
            (overlap (write-patients 0 2 {0 2})
                     (write-patients 1 3 {1 3})
                     (read-patients 2 {0 [2 2] 1 [1 1]})
                     (read-patients 3 {0 [1 1] 1 [3 3]})))
      :valid? := false))

  (testing "missing patient after the first write"
    (given (check-strict-serializability
            (write-patients 0 1 {0 1 1 1})
            (read-patients 1 {0 [1 1] 1 [0 nil]}))
      :valid? := false))

  (testing "a failed request makes the result unknown"
    (given (check-strict-serializability
            (write-patients 0 1 {0 1 1 1})
            [[0 :invoke :read {:value [[:r 0 nil]]}]
             [0 :fail :read {:value [[:r 0 nil]]}]])
      :valid? := :unknown)))

(defn- check-transactions [history]
  (check (checker/transactions-checker #{:write :read}) history))

(deftest transactions-checker-test
  (with-redefs [store/path! temp-dir]
    (testing "valid"
      (given (check-transactions
              (apply history (concat (write-patients 0 1 {0 1 1 1})
                                     (read-patients 0 {0 [1 1] 1 [1 1]}))))
        :valid? := true
        [:operations :valid?] := true
        [:versions :valid?] := true
        [:strict-serializability :valid?] := true))

    (testing "a missing kind of operation"
      (given (check-transactions
              (apply history (write-patients 0 1 {0 1 1 1})))
        :valid? := :unknown
        [:operations :missing] := #{:read}))))

(defn- compare-with-replay
  "Returns the frequencies of the results `[replay-valid? valid?]` of 100
  simulated histories."
  [bug]
  (->> (range 100)
       (pmap #(let [history (txn-sim/history {:bug bug :seed % :threads 8
                                              :num-ops 60 :num-patients 4})]
                [(txn-sim/replay-valid? history)
                 (:valid? (check-transactions (h/history history)))]))
       (frequencies)))

(deftest replay-comparison-test
  (with-redefs [store/path! temp-dir]
    (testing "every history of a correct server is valid"
      (is (= {[true true] 100} (compare-with-replay nil))))

    (testing "every history rejected by the replay is invalid"
      (doseq [bug [:stale-read :torn-read :partly-visible-write :lost-change
                   :wrong-version :unknown-value]]
        (testing (name bug)
          (let [result (compare-with-replay bug)]
            (is (nil? (result [false true])))
            (is (nil? (result [true false])))
            (is (< 50 (result [false false])))))))))

(deftest large-transactions-test
  (testing "60,000 operations of 32 threads are checked in a few seconds"
    (with-redefs [store/path! temp-dir]
      (let [history (h/history (txn-sim/history {:seed 0 :threads 32 :num-ops 60000
                                                 :num-patients 5}))
            start (System/nanoTime)]
        (is (true? (:valid? (check-transactions history))))
        (is (< (/ (- (System/nanoTime) start) 1e9) 30))))))
