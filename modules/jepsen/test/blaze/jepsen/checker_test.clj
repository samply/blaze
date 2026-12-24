(ns blaze.jepsen.checker-test
  (:require
   [blaze.jepsen.checker :as checker]
   [blaze.jepsen.checker-spec]
   [blaze.jepsen.simulation :as sim]
   [blaze.test-util :as tu]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [are deftest is testing]]
   [jepsen.checker :as jc]
   [jepsen.history :as h]
   [juxt.iota :refer [given]]
   [knossos.history :as kh]
   [knossos.linear :as linear]))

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
