(ns blaze.db.impl.index.prescan-test
  (:require
   [blaze.db.impl.index.prescan :as prescan]
   [blaze.db.impl.index.prescan-spec]
   [blaze.db.kv :as kv]
   [blaze.db.kv.mem]
   [blaze.db.kv.mem-spec]
   [blaze.module.test-util :refer [with-system]]
   [blaze.test-util :as tu]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [deftest is testing]]))

(st/instrument)

(test/use-fixtures :each tu/fixture)

(def ^:private config
  {::kv/mem {:column-families {:default nil}}})

(defn- put-keys! [kv-store keys]
  (kv/put! kv-store (mapv #(vector :default (byte-array %) (byte-array 0)) keys)))

(deftest present-values-test
  (testing "a key shorter than the prefix lies after all ranges"
    (with-system [{kv-store ::kv/mem} config]
      (put-keys! kv-store [[2]])
      (with-open [snapshot (kv/new-snapshot kv-store)]
        (is (empty? (prescan/present-values snapshot :default #blaze/byte-string"0101"
                                            [#blaze/byte-string"0505"]))))))

  (testing "a key ending within the bytes of a value lies before its range"
    (with-system [{kv-store ::kv/mem} config]
      (put-keys! kv-store [[1 1 6]])
      (with-open [snapshot (kv/new-snapshot kv-store)]
        (is (empty? (prescan/present-values snapshot :default #blaze/byte-string"0101"
                                            [#blaze/byte-string"0606"
                                             #blaze/byte-string"0505"]))))))

  (testing "a value with keys after a key ending within its bytes is present"
    (with-system [{kv-store ::kv/mem} config]
      (put-keys! kv-store [[1 1 6] [1 1 6 6 0 0x30 1]])
      (with-open [snapshot (kv/new-snapshot kv-store)]
        (is (= [#blaze/byte-string"0606"]
               (prescan/present-values snapshot :default #blaze/byte-string"0101"
                                       [#blaze/byte-string"0606"
                                        #blaze/byte-string"0505"])))))))
