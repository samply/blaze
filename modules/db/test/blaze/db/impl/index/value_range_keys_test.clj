(ns blaze.db.impl.index.value-range-keys-test
  (:require
   [blaze.test-util :as tu]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [deftest is testing]])
  (:import
   [blaze.db.impl.index ValueRangeKeys]
   [java.nio ByteBuffer]))

(set! *warn-on-reflection* true)
(st/instrument)

(test/use-fixtures :each tu/fixture)

(defn- key-bytes
  "Returns the bytes of a value range key with `prefix`, `id` and the hash
  prefix 0x01020304."
  ^bytes [^String prefix ^String id]
  (let [buf (ByteBuffer/allocate (+ (.length prefix) (.length id) 5))]
    (.put buf (.getBytes prefix "ISO-8859-1"))
    (.put buf (.getBytes id "ISO-8859-1"))
    (.put buf (unchecked-byte (.length id)))
    (.putInt buf 0x01020304)
    (.array buf)))

(defn- sliced-key
  "Returns a byte buffer of the key `bytes` with position zero, whose backing
  array starts with two other bytes."
  ^ByteBuffer [^bytes bytes]
  (let [array (byte-array (+ 2 (alength bytes)))]
    (System/arraycopy bytes 0 array 2 (alength bytes))
    (-> (ByteBuffer/wrap array) (.position 2) (.slice))))

(deftest id-test
  (testing "a key with array offset zero"
    (is (= "id-1" (ValueRangeKeys/id (ByteBuffer/wrap (key-bytes "pre" "id-1"))))))

  (testing "a key with an array offset"
    (is (= "id-1" (ValueRangeKeys/id (sliced-key (key-bytes "pre" "id-1")))))))

(deftest id-equals-test
  (testing "a key with array offset zero"
    (let [key (ByteBuffer/wrap (key-bytes "pre" "id-1"))]
      (is (true? (ValueRangeKeys/idEquals key "id-1")))
      (is (false? (ValueRangeKeys/idEquals key "id-2")))
      (is (false? (ValueRangeKeys/idEquals key "id-10")))))

  (testing "a key with an array offset"
    (let [key (sliced-key (key-bytes "pre" "id-1"))]
      (is (true? (ValueRangeKeys/idEquals key "id-1")))
      (is (false? (ValueRangeKeys/idEquals key "id-2")))
      (is (false? (ValueRangeKeys/idEquals key "e-id-1"))))))
