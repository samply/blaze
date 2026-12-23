(ns blaze.page-id-cipher.spec
  (:require
   [blaze.page-id-cipher.protocols :as p]
   [clojure.spec.alpha :as s]
   [java-time.api :as time])
  (:import
   [com.google.crypto.tink Aead]))

(s/def :blaze/page-id-cipher
  (s/and #(satisfies? p/PageIdCipher %) #(instance? Aead %)))

(s/def :blaze.page-id-cipher/key-rotation-period
  time/duration?)
