(ns blaze.page-id-cipher.spec-test
  (:require
   [blaze.page-id-cipher.impl :as impl]
   [blaze.page-id-cipher.impl-spec]
   [blaze.page-id-cipher.protocols :as p]
   [blaze.page-id-cipher.spec]
   [blaze.test-util :as tu]
   [clojure.spec.alpha :as s]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [are deftest]])
  (:import
   [com.google.crypto.tink Aead]))

(set! *warn-on-reflection* true)
(st/instrument)

(test/use-fixtures :each tu/fixture)

(def ^:private aead
  (impl/get-aead (impl/gen-new-key-set-handle)))

(deftest page-id-cipher-test
  (are [x] (not (s/valid? :blaze/page-id-cipher x))
    nil
    ::invalid
    ;; can encrypt page IDs, but doesn't know the ID of its primary key
    aead
    ;; knows the ID of its primary key, but can't encrypt page IDs
    (reify p/PageIdCipher
      (-primary-key-id [_] 0)))

  (are [x] (s/valid? :blaze/page-id-cipher x)
    (reify
      p/PageIdCipher
      (-primary-key-id [_] 0)
      Aead
      (encrypt [_ plaintext _] plaintext)
      (decrypt [_ ciphertext _] ciphertext))))
