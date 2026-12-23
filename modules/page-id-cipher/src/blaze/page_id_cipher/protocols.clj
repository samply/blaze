(ns blaze.page-id-cipher.protocols)

(defprotocol PageIdCipher
  (-primary-key-id [cipher]))
