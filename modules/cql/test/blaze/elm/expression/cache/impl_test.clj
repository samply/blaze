(ns blaze.elm.expression.cache.impl-test
  (:require
   [blaze.elm.expression.cache.impl :as impl]
   [blaze.test-util :as tu]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [deftest is testing]])
  (:import
   [clojure.lang ExceptionInfo]))

(set! *warn-on-reflection* true)
(st/instrument)

(test/use-fixtures :each tu/fixture)

(defn- limit-exceeded? [f]
  (try
    (f)
    false
    (catch ExceptionInfo e
      (identical? impl/limit-exceeded e))))

(deftest limited-writer-test
  (testing "counts single chars"
    (let [writer (impl/limited-writer 1)]
      (.write writer (int \a))
      (is (limit-exceeded? #(.write writer (int \b))))))

  (testing "counts strings"
    (let [writer (impl/limited-writer 3)]
      (.write writer "abc")
      (is (limit-exceeded? #(.write writer "d")))))

  (testing "counts char arrays"
    (let [writer (impl/limited-writer 3)]
      (.write writer (char-array "abc"))
      (is (limit-exceeded? #(.write writer (char-array "d"))))))

  (testing "counts parts of strings"
    (let [writer (impl/limited-writer 3)]
      (.write writer "abcd" 1 3)
      (is (limit-exceeded? #(.write writer "abcd" 0 1)))))

  (testing "counts parts of char arrays"
    (let [writer (impl/limited-writer 3)]
      (.write writer (char-array "abcd") 1 3)
      (is (limit-exceeded? #(.write writer (char-array "abcd") 0 1)))))

  (testing "flush and close do nothing"
    (let [writer (impl/limited-writer 0)]
      (.flush writer)
      (.close writer)
      (is (limit-exceeded? #(.write writer "a"))))))

(deftest printed-longer-than?-test
  (testing "the printed form of \"ab\" has 4 chars"
    (is (false? (impl/printed-longer-than? 5 "ab")))
    (is (false? (impl/printed-longer-than? 4 "ab")))
    (is (true? (impl/printed-longer-than? 3 "ab"))))

  (testing "the printed form of (exists (retrieve \"Observation\")) has 33 chars"
    (let [form '(exists (retrieve "Observation"))]
      (is (false? (impl/printed-longer-than? 33 form)))
      (is (true? (impl/printed-longer-than? 32 form)))))

  (testing "escaped chars count with their escape sequence"
    (is (false? (impl/printed-longer-than? 4 "\n")))
    (is (true? (impl/printed-longer-than? 3 "\n"))))

  (testing "printing stops as soon as the limit is exceeded"
    (is (true? (impl/printed-longer-than? 1000 (range)))))

  (testing "other exceptions are rethrown"
    (let [x (reify Object (toString [_] (throw (ex-info "msg-183012" {}))))]
      (is (thrown-with-msg? ExceptionInfo #"msg-183012"
                            (impl/printed-longer-than? 1000 x))))))
