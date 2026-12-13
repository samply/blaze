(ns blaze.db.impl.index.prescan-test
  (:require
   [blaze.db.impl.index.prescan :as prescan]
   [blaze.db.impl.index.prescan-spec]
   [blaze.db.kv :as kv]
   [blaze.db.kv.mem]
   [blaze.db.kv.mem-spec]
   [blaze.module.test-util :refer [with-system]]
   [blaze.test-util :as tu :refer [given-thrown]]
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
                                            [#blaze/byte-string"0505"
                                             #blaze/byte-string"0606"]))))))

  (testing "a value with keys after a key ending within its bytes is present"
    (with-system [{kv-store ::kv/mem} config]
      (put-keys! kv-store [[1 1 6] [1 1 6 6 0 0x30 1]])
      (with-open [snapshot (kv/new-snapshot kv-store)]
        (is (= [#blaze/byte-string"0606"]
               (prescan/present-values snapshot :default #blaze/byte-string"0101"
                                       [#blaze/byte-string"0505"
                                        #blaze/byte-string"0606"]))))))

  (testing "unsorted values are rejected"
    (with-system [{kv-store ::kv/mem} config]
      (with-open [snapshot (kv/new-snapshot kv-store)]
        (given-thrown (prescan/present-values snapshot :default #blaze/byte-string"0101"
                                              [#blaze/byte-string"0606"
                                               #blaze/byte-string"0505"])
          :clojure.spec.alpha/failure := :instrument))))

  (testing "values that aren't a vector are rejected"
    (with-system [{kv-store ::kv/mem} config]
      (with-open [snapshot (kv/new-snapshot kv-store)]
        (given-thrown (prescan/present-values snapshot :default #blaze/byte-string"0101"
                                              (list #blaze/byte-string"0505"
                                                    #blaze/byte-string"0606"))
          :clojure.spec.alpha/failure := :instrument))))

  (testing "duplicate values are rejected"
    (with-system [{kv-store ::kv/mem} config]
      (with-open [snapshot (kv/new-snapshot kv-store)]
        (given-thrown (prescan/present-values snapshot :default #blaze/byte-string"0101"
                                              [#blaze/byte-string"0505"
                                               #blaze/byte-string"0505"])
          :clojure.spec.alpha/failure := :instrument)))))

(deftest present-values-start-id-test
  (testing "a value whose only key at or after the start id belongs to an id continuing the start id with a character below its size byte is present"
    (with-system [{kv-store ::kv/mem} config]
      ;; prefix 0x01, value 0x06, start id of 50 characters (size byte 0x32)
      ;; continued by the character 0x30
      (let [start-id (apply str (repeat 50 "S"))
            key (byte-array (concat [1 6 0] (map int start-id) [0x30 51 0 0 0 1]))]
        (kv/put! kv-store [[:default key (byte-array 0)]])
        (with-open [snapshot (kv/new-snapshot kv-store)]
          (is (= [#blaze/byte-string"06"]
                 (prescan/present-values snapshot :default #blaze/byte-string"01"
                                         [#blaze/byte-string"06"] start-id))))))))
