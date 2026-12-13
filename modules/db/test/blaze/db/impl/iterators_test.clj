(ns blaze.db.impl.iterators-test
  (:require
   [blaze.byte-buffer :as bb]
   [blaze.byte-string :as bs]
   [blaze.db.impl.bytes :as bytes]
   [blaze.db.impl.iterators :as i]
   [blaze.db.kv :as kv]
   [blaze.db.kv-test-util :as kv-tu]
   [blaze.db.kv.mem]
   [blaze.db.kv.mem-spec]
   [blaze.module.test-util :refer [with-system]]
   [blaze.test-util :as tu :refer [ba given-thrown]]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [are deftest is testing]]))

(set! *warn-on-reflection* true)
(st/instrument)

(test/use-fixtures :each tu/fixture)

(def config
  {::kv/mem {:column-families {}}})

(defn- bytes-of
  "Returns a byte array of `n` bytes all having the value `b`."
  [n b]
  (byte-array (repeat n (unchecked-byte b))))

(def ^:private large-size
  "A size which doesn't fit into the initial byte buffers."
  (inc i/buffer-size))

(def ^:private larger-size
  "A size which doesn't even fit into the first enlarged byte buffers."
  (* 3 i/buffer-size))

(def ^:private mixed-size-keys
  "Keys in index order where small keys follow keys which need enlarged byte
  buffers."
  [(bytes-of 1 0x00)
   (bytes-of large-size 0x01)
   (bytes-of 1 0x02)
   (bytes-of larger-size 0x03)
   (bytes-of 1 0x04)])

(deftest seek-key-filter-test
  (testing "keys and targets which need enlarged byte buffers"
    (with-system [{kv-store ::kv/mem} config]
      (kv/put! kv-store (mapv #(vector :default % bytes/empty) mixed-size-keys))

      (with-open [snapshot (kv/new-snapshot kv-store)]
        (let [encode (fn [target-buf input _]
                       (let [bytes (bs/to-byte-array input)
                             buf (if (< (bb/capacity target-buf) (alength bytes))
                                   (bb/allocate (alength bytes))
                                   target-buf)]
                         (bb/put-byte-array! buf bytes)))
              matches? (i/target-length-matcher (fn [_ _ _] true))
              inputs (mapv bs/from-byte-array
                           (conj mixed-size-keys (bytes-of larger-size 0x05)))]
          (is (= (mapv bs/from-byte-array mixed-size-keys)
                 (into [] (i/seek-key-filter snapshot :default
                                             (fn [_] kv/seek-buffer!)
                                             matches? encode [:value])
                       inputs)))))))

  (testing "minimal filter matching every input"
    (with-system [{kv-store ::kv/mem} config]
      (kv/put!
       kv-store
       [[:default (ba 0x00) bytes/empty]])

      (with-open [snapshot (kv/new-snapshot kv-store)]
        (is (= 3 (transduce
                  (i/seek-key-filter snapshot :default (fn [_] kv/seek-buffer!)
                                     (fn [_ _ _ _] true) (fn [tb _ _] tb)
                                     [#blaze/byte-string"00"])
                  +
                  [1 2])))))))

(defn- walk-decision
  "Keeps the input at a key with the second byte 0x03, drops it at a key with
  the second byte 0x02 and walks on otherwise."
  [key-buf _]
  (case (long (bb/get-byte! key-buf 1))
    3 true
    2 false
    nil))

(defn- byte-string-encoder [target-buf input]
  (let [bytes (bs/to-byte-array input)
        buf (if (< (bb/capacity target-buf) (alength bytes))
              (bb/allocate (alength bytes))
              target-buf)]
    (bb/put-byte-array! buf bytes)))

(deftest walk-filter-test
  (with-system [{kv-store ::kv/mem} config]
    (kv/put! kv-store (mapv #(vector :default % bytes/empty)
                            [(ba 0x00 0x01)
                             (ba 0x00 0x02)
                             (ba 0x00 0x03)
                             (ba 0x01 0x01)
                             (bytes-of large-size 0x04)]))

    (with-open [snapshot (kv/new-snapshot kv-store)]
      (let [walk-filter (i/walk-filter snapshot :default byte-string-encoder
                                       (constantly 1) walk-decision)]
        (testing "the first decision counts"
          (is (= [#blaze/byte-string"0003"]
                 (into [] walk-filter [#blaze/byte-string"00"
                                       #blaze/byte-string"0003"]))))

        (testing "inputs whose walk ends undecided are kept"
          (is (= [#blaze/byte-string"01" #blaze/byte-string"02"]
                 (into [] walk-filter [#blaze/byte-string"01"
                                       #blaze/byte-string"02"]))))

        (testing "keys and targets which need enlarged byte buffers"
          (is (= [#blaze/byte-string"04"]
                 (into [] walk-filter [(bs/from-byte-array (bytes-of larger-size 0x00))
                                       #blaze/byte-string"04"]))))))))

(defn- value-walk-decision
  "Keeps the input at a key with the second byte `value`, ends the walk at a key
  with a larger second byte and walks on otherwise."
  [key-buf _ value]
  (let [b (long (bb/get-byte! key-buf 1))]
    (cond
      (= (long value) b) true
      (< (long value) b) false)))

(defn- value-walk-filter [snapshot values]
  (i/value-walk-filter snapshot :default
                       (fn [target-buf input _]
                         (byte-string-encoder target-buf input))
                       (constantly 1) value-walk-decision values))

(deftest value-walk-filter-test
  (with-system [{kv-store ::kv/mem} config]
    (kv/put! kv-store (mapv #(vector :default % bytes/empty)
                            [(ba 0x00 0x01)
                             (ba 0x00 0x02)
                             (ba 0x00 0x03)
                             (ba 0x01 0x01)
                             (bytes-of large-size 0x04)]))

    (with-open [snapshot (kv/new-snapshot kv-store)]
      (testing "walks on until a decision"
        (is (= [#blaze/byte-string"00"]
               (into [] (value-walk-filter snapshot [3])
                     [#blaze/byte-string"00" #blaze/byte-string"01"]))))

      (testing "inputs whose walks end undecided are dropped"
        (is (empty? (into [] (value-walk-filter snapshot [5])
                          [#blaze/byte-string"00"]))))

      (testing "a walk of one of the values keeping the input is enough"
        (is (= [#blaze/byte-string"00"]
               (into [] (value-walk-filter snapshot [0 3])
                     [#blaze/byte-string"00"]))))

      (testing "keys and targets which need enlarged byte buffers"
        (is (= [(bs/from-byte-array (bytes-of larger-size 0x00))]
               (into [] (value-walk-filter snapshot [3])
                     [(bs/from-byte-array (bytes-of larger-size 0x00))
                      #blaze/byte-string"04"])))))))

(defn- lookup-walk-filter [snapshot values]
  (i/lookup-walk-filter snapshot :default byte-string-encoder values))

(deftest lookup-walk-filter-test
  (with-system [{kv-store ::kv/mem} config]
    (kv/put! kv-store (mapv #(vector :default % bytes/empty)
                            [(ba 0x00 0x01)
                             (ba 0x00 0x02 0x01)
                             (ba 0x00 0x03)
                             (ba 0x00 0x80)
                             (ba 0x01 0x01)
                             (ba 0x02)
                             (bytes-of large-size 0x04)]))

    (with-open [snapshot (kv/new-snapshot kv-store)]
      (testing "keeps inputs having a key whose bytes after the prefix are one of the values"
        (are [values inputs] (= inputs (into [] (lookup-walk-filter snapshot values)
                                             [#blaze/byte-string"00"
                                              #blaze/byte-string"01"]))
          [#blaze/byte-string"01"] [#blaze/byte-string"00" #blaze/byte-string"01"]
          [#blaze/byte-string"03"] [#blaze/byte-string"00"]
          [#blaze/byte-string"0201"] [#blaze/byte-string"00"]
          [#blaze/byte-string"80"] [#blaze/byte-string"00"]
          [#blaze/byte-string"00" #blaze/byte-string"03"] [#blaze/byte-string"00"]
          [#blaze/byte-string"0201" #blaze/byte-string"7F"] [#blaze/byte-string"00"]))

      (testing "drops inputs having only keys whose bytes after the prefix are none of the values"
        (are [values] (empty? (into [] (lookup-walk-filter snapshot values)
                                    [#blaze/byte-string"00"]))
          ;; a prefix of a value isn't the value
          [#blaze/byte-string"02"]
          ;; a value continuing the value of a key isn't the value
          [#blaze/byte-string"0301"]
          [#blaze/byte-string"00" #blaze/byte-string"04"]
          [#blaze/byte-string"81" #blaze/byte-string"FF"]))

      (testing "requires a vector of values, so that it can look them up without copying them"
        (given-thrown (lookup-walk-filter snapshot (list #blaze/byte-string"01"
                                                         #blaze/byte-string"03"))
          :clojure.spec.alpha/failure := :instrument))

      (testing "drops inputs without keys"
        (is (empty? (into [] (lookup-walk-filter snapshot [#blaze/byte-string"01"])
                          [#blaze/byte-string"03"
                           #blaze/byte-string"05"]))))

      (testing "drops inputs whose prefix only continues a key"
        (is (empty? (into [] (lookup-walk-filter snapshot [#blaze/byte-string"01"])
                          [#blaze/byte-string"0201"]))))

      (testing "keys and targets which need enlarged byte buffers"
        (is (= [(bs/from-byte-array (bytes-of (dec large-size) 0x04))]
               (into [] (lookup-walk-filter snapshot [#blaze/byte-string"04"])
                     [(bs/from-byte-array (bytes-of larger-size 0x00))
                      (bs/from-byte-array (bytes-of (dec large-size) 0x04))]))))

      (testing "walks the keys of the prefix only up to the greatest value"
        (let [counts (atom {})]
          (is (empty? (into [] (lookup-walk-filter
                                (kv-tu/counting-snapshot snapshot counts)
                                [#blaze/byte-string"00" #blaze/byte-string"02FF"])
                            [#blaze/byte-string"00"])))
          (is (= {:iterators 1 :seeks 1 :nexts 2} (:default @counts))))))))

(deftest keys-test
  (testing "normal read"
    (with-system [{kv-store ::kv/mem} config]
      (kv/put!
       kv-store
       [[:default (ba 0x00) bytes/empty]
        [:default (ba 0x01) bytes/empty]])

      (with-open [snapshot (kv/new-snapshot kv-store)]
        (let [keys (i/keys snapshot :default bs/from-byte-buffer! #blaze/byte-string"00")]

          (is (= [#blaze/byte-string"00" #blaze/byte-string"01"]
                 (vec keys)))))))

  (testing "isn't counted, because counting isn't constant-time"
    (with-system [{kv-store ::kv/mem} config]
      (with-open [snapshot (kv/new-snapshot kv-store)]
        (is (not (counted? (i/keys snapshot :default bs/from-byte-buffer! #blaze/byte-string"00")))))))

  (testing "too small ByteBuffer will be replaced with a larger one"
    (with-system [{kv-store ::kv/mem} config]
      (kv/put!
       kv-store
       [[:default (byte-array (repeat (inc i/buffer-size) 0x00)) bytes/empty]])

      (with-open [snapshot (kv/new-snapshot kv-store)]
        (is (= [(bs/from-hex (apply str (repeat (inc i/buffer-size) "00")))]
               (vec (i/keys snapshot :default bs/from-byte-buffer! #blaze/byte-string"00")))))))

  (testing "small keys following keys which need enlarged byte buffers"
    (with-system [{kv-store ::kv/mem} config]
      (kv/put! kv-store (mapv #(vector :default % bytes/empty) mixed-size-keys))

      (with-open [snapshot (kv/new-snapshot kv-store)]
        (let [keys (i/keys snapshot :default bs/from-byte-buffer! #blaze/byte-string"00")]
          (is (= (mapv bs/from-byte-array mixed-size-keys)
                 (vec keys))))))))

(deftest entries-test
  (testing "isn't counted, because counting isn't constant-time"
    (with-system [{kv-store ::kv/mem} config]
      (with-open [snapshot (kv/new-snapshot kv-store)]
        (is (not (counted? (i/entries snapshot :default identity))))
        (is (not (counted? (i/entries snapshot :default identity #blaze/byte-string"00")))))))

  (testing "small keys and values following ones which need enlarged byte buffers"
    (with-system [{kv-store ::kv/mem} config]
      (let [entries (mapv vector mixed-size-keys (reverse mixed-size-keys))]
        (kv/put! kv-store (mapv #(into [:default] %) entries))

        (with-open [snapshot (kv/new-snapshot kv-store)]
          (is (= (mapv #(mapv bs/from-byte-array %) entries)
                 (vec (i/entries snapshot :default
                                 (map #(mapv bs/from-byte-buffer! %))
                                 #blaze/byte-string"00")))))))))

(deftest prefix-keys-xf-test
  (with-system [{kv-store ::kv/mem} config]
    (kv/put!
     kv-store
     [[:default (ba 0x00 0x00) bytes/empty]
      [:default (ba 0x01 0x00) bytes/empty]
      [:default (ba 0x01 0x01) bytes/empty]
      [:default (ba 0x02 0x00) bytes/empty]])

    (with-open [snapshot (kv/new-snapshot kv-store)]
      (testing "the transducer receives the keys with matching prefix"
        (let [keys (i/prefix-keys-xf snapshot :default (map bs/from-byte-buffer!)
                                     1 #blaze/byte-string"01")]
          (is (= [#blaze/byte-string"0100" #blaze/byte-string"0101"]
                 (vec keys)))))

      (testing "the transducer is completed"
        (is (= [[#blaze/byte-string"0100" #blaze/byte-string"0101"]]
               (vec (i/prefix-keys-xf snapshot :default
                                      (comp (map bs/from-byte-buffer!)
                                            (partition-all 3))
                                      1 #blaze/byte-string"01"))))))))

(deftest prefix-keys-prev-xf-test
  (with-system [{kv-store ::kv/mem} config]
    (kv/put!
     kv-store
     [[:default (ba 0x00 0x00) bytes/empty]
      [:default (ba 0x01 0x00) bytes/empty]
      [:default (ba 0x01 0x01) bytes/empty]
      [:default (ba 0x02 0x00) bytes/empty]])

    (with-open [snapshot (kv/new-snapshot kv-store)]
      (testing "the transducer receives the keys with matching prefix"
        (is (= [#blaze/byte-string"0101" #blaze/byte-string"0100"]
               (into [] (i/prefix-keys-prev-xf
                         snapshot :default (map bs/from-byte-buffer!)
                         1 #blaze/byte-string"01FF")))))

      (testing "the transducer is completed"
        (is (= [[#blaze/byte-string"0101" #blaze/byte-string"0100"]]
               (into [] (i/prefix-keys-prev-xf
                         snapshot :default
                         (comp (map bs/from-byte-buffer!) (partition-all 3))
                         1 #blaze/byte-string"01FF"))))))))

(deftest sequential-test
  (testing "the kv collections are sequential and not iterable"
    (with-system [{kv-store ::kv/mem} config]
      (with-open [snapshot (kv/new-snapshot kv-store)]
        (doseq [coll [(i/keys snapshot :default bs/from-byte-buffer! #blaze/byte-string"00")
                      (i/prefix-keys snapshot :default bs/from-byte-buffer! 1 #blaze/byte-string"00")
                      (i/prefix-keys-prev snapshot :default bs/from-byte-buffer! 1 #blaze/byte-string"00")
                      (i/entries snapshot :default identity)
                      (i/prefix-entries snapshot :default identity 1 #blaze/byte-string"00")
                      (i/prefix-entries-prev snapshot :default identity 1 #blaze/byte-string"00")]]
          (is (sequential? coll))
          (is (not (instance? Iterable coll))))))))
