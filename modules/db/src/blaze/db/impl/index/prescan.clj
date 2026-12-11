(ns blaze.db.impl.index.prescan
  "Prescan of the values of the SearchParamValueResource and the
  CompartmentSearchParamValueResource index.

  The keys of both indices consist of a prefix, the value, a null byte, the id,
  the size of the id and the hash prefix. The range of a value holds the keys
  starting with the prefix, the value and the null byte. The ranges of different
  values are disjoint and ordered like the values, as long as no value followed
  by a null byte is a prefix of another value. That holds for the values of
  token search params, which are hashes of a fixed size or literal references
  whose ids contain no null byte."
  (:require
   [blaze.byte-string :as bs]
   [blaze.byte-string-builder :as bsb]
   [blaze.db.impl.codec :as codec]
   [blaze.db.kv :as kv])
  (:import
   [java.util Arrays]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(defn- range-start
  "Returns the first key of the range of `value`."
  ^bytes [prefix value]
  (-> (bsb/allocate (+ (bs/size prefix) (bs/size value) 1))
      (bsb/put-byte-string! prefix)
      (bsb/put-null-terminated-byte-string! value)
      bsb/to-bytes))

(defn- start-id-key
  "Returns the key of `prefix` and `value` followed by `start-id`, the key the
  value range leaves seek to.

  Every key of an id at or after the start id lies at or after it, because
  such an id either continues the start id or differs from it at a character
  before its end."
  ^bytes [prefix value start-id]
  (-> (bsb/allocate (+ (bs/size prefix) (bs/size value) 1
                       (codec/id-size start-id)))
      (bsb/put-byte-string! prefix)
      (bsb/put-null-terminated-byte-string! value)
      (bsb/put-iso-8859-1-string! start-id)
      bsb/to-bytes))

(defn- key< [a b]
  (neg? (Arrays/compareUnsigned ^bytes a ^bytes b)))

(defn- has-prefix?
  "Returns true if `key` starts with the bytes of `prefix`."
  [^bytes key ^bytes prefix]
  (let [size (alength prefix)]
    (and (<= size (alength key))
         (Arrays/equals key 0 size prefix 0 size))))

(defn- before-range-end?
  "Returns true if `key` lies before the end of the range of `value`, which is
  the key of the prefix, `value` and the byte 1.

  Compares only the bytes of `key` after the prefix of `prefix-size`, so that
  the end of the range isn't built."
  [^bytes key ^long prefix-size value]
  (let [key-size (alength key)
        value-size (bs/size value)]
    (loop [i 0]
      (let [k (+ prefix-size i)]
        (cond
          (<= key-size k) true
          (< i value-size)
          (let [d (- (bit-and (aget key k) 0xff)
                     (bit-and (bs/nth value i) 0xff))]
            (if (zero? d) (recur (inc i)) (neg? d)))
          :else (zero? (aget key k)))))))

(defn- first-range-ending-after
  "Returns the index of the first of the sorted array of `values`, starting at
  index `i`, whose range ends after `key`, or the count of `values` if there's
  none.

  The `key` lies at or after the start of the range of the value at index `i`.
  So if it doesn't start with `prefix`, it lies after all ranges."
  [^bytes prefix ^objects values ^long i ^bytes key]
  (let [n (alength values)]
    (if (has-prefix? key prefix)
      (let [prefix-size (alength prefix)]
        (loop [i i]
          (if (and (< i n) (not (before-range-end? key prefix-size (aget values i))))
            (recur (inc i))
            i)))
      n)))

(defn- present-values*
  "Walks the sorted array of `values` against the keys with `prefix` of
  `column-family`.

  Seeks to the target key of a value. If the key found lies in the range of a
  value at or after its target key, that value is present. If it lies in the
  range of a value before its target key, seeks to that target key. Otherwise,
  seeks to the target key of the next value whose range ends after the key
  found."
  {:arglists '([snapshot column-family prefix target-key values])}
  [snapshot column-family prefix target-key ^objects values]
  (let [n (alength values)
        prefix (bs/to-byte-array prefix)]
    (with-open [iter (kv/new-iterator snapshot column-family)]
      (loop [i 0
             present (transient [])]
        (if (< i n)
          (do (kv/seek! iter (target-key (aget values i)))
              (if (kv/valid? iter)
                (let [key (kv/key iter)
                      i (long (first-range-ending-after prefix values i key))]
                  (cond
                    (= i n) (persistent! present)
                    (key< key (target-key (aget values i))) (recur i present)
                    :else (recur (inc i) (conj! present (aget values i)))))
                (persistent! present)))
          (persistent! present))))))

(defn- sorted-array
  "Returns an array of `values`, sorted by their natural order.

  Sorts with `Arrays/sort`, which calls `compareTo` of the values directly. The
  function `sort` would call `compare` for each comparison instead, whose call
  site is shared by all sorts in the process, so that it can't be inlined."
  ^objects [values]
  (doto (to-array values) (Arrays/sort)))

(defn present-values
  "Returns the sorted values of `values` having keys with `prefix` in
  `column-family`, at or after the keys of the resource with `start-id`
  (optional). The `values` have to be distinct.

  A value has keys at or after the start id if its range holds a key at or
  after the key of the value followed by the start id, which is the key its
  value range leaf seeks to. So every value whose leaf returns an index handle
  is present. A value whose only keys at or after that key belong to critical
  ids that are proper prefixes of the start id is present as well, although
  its leaf skips them.

  Uses a single iterator and skips values without keys with only a comparison,
  so that its seeks are bounded by the values with keys, not by `values`."
  ([snapshot column-family prefix values]
   (present-values* snapshot column-family prefix
                    (partial range-start prefix) (sorted-array values)))
  ([snapshot column-family prefix values start-id]
   (present-values* snapshot column-family prefix
                    #(start-id-key prefix % start-id)
                    (sorted-array values))))
