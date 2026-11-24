(ns blaze.db.impl.search-param.value-scan-test
  (:require
   [blaze.db.impl.search-param.value-scan :as vs]
   [blaze.db.impl.search-param.value-scan-spec]
   [blaze.test-util :as tu]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [are deftest]]))

(st/instrument)

(test/use-fixtures :each tu/fixture)

(deftest successor-test
  (are [value successor] (= successor (vs/successor value))
    #blaze/byte-string"" #blaze/byte-string"00"
    #blaze/byte-string"01FF" #blaze/byte-string"01FF00"))

(deftest after-test
  (are [value after] (= after (vs/after value))
    #blaze/byte-string"" #blaze/byte-string"FF"
    #blaze/byte-string"0100" #blaze/byte-string"0100FF"))

(deftest prefix-end-test
  (are [prefix end] (= end (vs/prefix-end prefix))
    #blaze/byte-string"" nil
    #blaze/byte-string"FF" nil
    #blaze/byte-string"FFFF" nil
    #blaze/byte-string"00" #blaze/byte-string"01"
    #blaze/byte-string"01FE" #blaze/byte-string"01FF"
    #blaze/byte-string"01FF" #blaze/byte-string"02"
    #blaze/byte-string"01FFFF" #blaze/byte-string"02"))
