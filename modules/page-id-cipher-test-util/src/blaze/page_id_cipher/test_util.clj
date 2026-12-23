(ns blaze.page-id-cipher.test-util
  (:require
   [blaze.page-id-cipher.protocols :as p]
   [integrant.core :as ig])
  (:import
   [com.google.crypto.tink Aead DeterministicAead KeysetHandle RegistryConfiguration]
   [com.google.crypto.tink.daead DeterministicAeadConfig PredefinedDeterministicAeadParameters]))

(set! *warn-on-reflection* true)
(DeterministicAeadConfig/register)

;; the optional function `primary-key-id` returns the ID of the primary key, so
;; that tests can simulate a key rotation
(defmethod ig/init-key :blaze.test/page-id-cipher
  [_ {:keys [primary-key-id] :or {primary-key-id (constantly 0)}}]
  (let [^DeterministicAead aead
        (-> (KeysetHandle/generateNew PredefinedDeterministicAeadParameters/AES256_SIV (RegistryConfiguration/get))
            (.getPrimitive (RegistryConfiguration/get) DeterministicAead))]
    ;; this wraps a DeterministicAead into a normal Aead
    ;; should be only done in tests
    (reify
      p/PageIdCipher
      (-primary-key-id [_]
        (primary-key-id))
      Aead
      (encrypt [_ plaintext associatedData]
        (.encryptDeterministically aead plaintext associatedData))
      (decrypt [_ ciphertext associatedData]
        (.decryptDeterministically aead ciphertext associatedData)))))
