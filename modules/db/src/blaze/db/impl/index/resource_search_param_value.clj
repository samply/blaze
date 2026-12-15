(ns blaze.db.impl.index.resource-search-param-value
  "Functions for accessing the ResourceSearchParamValue index."
  (:require
   [blaze.byte-buffer :as bb]
   [blaze.byte-string :as bs]
   [blaze.byte-string-builder :as bsb]
   [blaze.db.impl.bytes :as bytes]
   [blaze.db.impl.codec :as codec]
   [blaze.db.impl.index.resource-handle :as rh]
   [blaze.db.impl.index.single-version-id :as svi]
   [blaze.db.impl.iterators :as i]
   [blaze.db.kv :as kv]
   [blaze.fhir.hash :as hash]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(defn- skip-to-value!
  "Sets the position of the key `buf` to the start of its value."
  [buf]
  (bb/set-position! buf (unchecked-add-int (bb/position buf) codec/tid-size))
  (let [id-size (long (bb/size-up-to-null buf))]
    (bb/set-position! buf (+ (bb/position buf) id-size 1 hash/prefix-size
                             codec/c-hash-size))))

(defn- decode-value
  "Decodes the value from the key."
  [buf]
  (skip-to-value! buf)
  (bs/from-byte-buffer! buf))

(defn- value-at-most?
  "Returns true if `value` is at most the value of the key `buf` from its
  position on. Compares unsigned bytes, like the keys are ordered, without
  copying the value of the key or changing the position of `buf`."
  [value buf]
  (let [start (long (bb/position buf))
        size (long (bs/size value))
        other-size (long (bb/remaining buf))]
    (loop [i 0]
      (if (< i size)
        (if (< i other-size)
          (let [a (Byte/toUnsignedInt (bs/nth value i))
                b (Byte/toUnsignedInt (bb/get-byte! buf (+ start i)))]
            (if (= a b)
              (recur (inc i))
              (< a b)))
          false)
        true))))

(defn- key-size* ^long [^long id-size]
  (+ codec/tid-size 1 id-size hash/prefix-size codec/c-hash-size))

(defn key-size ^long [id]
  (key-size* (codec/id-size id)))

(defn- encode-key-buf-1! [buf tid id hash-prefix c-hash]
  (-> buf
      (bb/put-int! tid)
      (bb/put-null-terminated-iso-8859-1-string! id)
      (bb/put-int! hash-prefix)
      (bb/put-int! c-hash)))

(defn- encode-resource-handle-key-buf-1!
  "Like `encode-key-buf-1!` but copies tid, id and hash prefix directly from
  `resource-handle` without allocating."
  [buf resource-handle c-hash]
  (-> buf
      (rh/tid-into-byte-buffer! resource-handle)
      (rh/id-into-byte-buffer! resource-handle)
      (bb/put-byte! 0)
      (rh/hash-prefix-into-byte-buffer! resource-handle)
      (bb/put-int! c-hash)))

(defn- encode-key-builder-1! [builder tid id hash-prefix c-hash]
  (-> builder
      (bsb/put-int! tid)
      (bsb/put-null-terminated-iso-8859-1-string! id)
      (bsb/put-int! hash-prefix)
      (bsb/put-int! c-hash)))

(defn- encode-key
  ([tid id hash-prefix c-hash]
   (-> (bsb/allocate (key-size id))
       (encode-key-builder-1! tid id hash-prefix c-hash)
       bsb/build))
  ([tid id hash-prefix c-hash value]
   (-> (bsb/allocate (+ (key-size id) (bs/size value)))
       (encode-key-builder-1! tid id hash-prefix c-hash)
       (bsb/put-byte-string! value)
       bsb/build)))

(defn- seek-filter
  "Returns a stateful transducer that filters inputs by seeking forward to the
  key `encode` returns for the input and each of the `values`. Inputs pass if
  `matches?` returns true for one of them.

  See `i/seek-key-filter` for the arguments of `encode` and `matches?`."
  [snapshot matches? encode values]
  (i/seek-key-filter
   snapshot
   :resource-value-index
   (fn [_] kv/seek-buffer!)
   matches?
   encode
   values))

(defn- range-decision
  "Returns true if the value of the key `buf` lies in `range` and satisfies its
  filter, false if it lies at or past the end of `range` and nil otherwise."
  {:arglists '([buf range])}
  [buf {:keys [end] matches? :filter}]
  (skip-to-value! buf)
  (cond
    (and end (value-at-most? end buf)) false
    (nil? matches?) true
    (matches? (bs/from-byte-buffer! buf)) true))

(defn range-filter
  "Returns a stateful transducer that filters inputs having a value in one of
  `ranges` on a search param.

  A range is a map of `:start`, the inclusive lower bound of its values, `:end`,
  the exclusive upper bound of its values or nil if they are unbounded, and
  `:filter`, an optional predicate on values. An input has a value in a range if
  one of its values lies between the bounds and satisfies the filter.

  The `encode` function gets the target byte buffer, the input and the start of
  a range and encodes the key of the input with that value. The `prefix-length`
  function gets the input and returns the length of the prefix that the keys of
  all values in the range share with that key. Inputs can be resource handles or
  single-version-ids."
  [snapshot encode prefix-length ranges]
  (i/value-walk-filter
   snapshot
   :resource-value-index
   (fn [target-buf input {:keys [start]}]
     (encode target-buf input start))
   prefix-length
   (fn [key-buf _ range]
     (range-decision key-buf range))
   ranges))

(defn- ensure-size [target-buf size]
  (if (< (bb/capacity target-buf) (long size))
    (bb/allocate (max (long size) (bit-shift-left (bb/capacity target-buf) 1)))
    target-buf))

(defn resource-handle-search-param-value-encoder
  "Returns an encoder that can be used with `range-filter` that will encode the
  resource handle, search param with `c-hash` and value it gets."
  [c-hash]
  (fn [target-buf resource-handle value]
    (-> (ensure-size target-buf (+ (key-size* (codec/id-size (:id resource-handle)))
                                   (bs/size value)))
        (encode-resource-handle-key-buf-1! resource-handle c-hash)
        (bb/put-byte-string! value))))

(defn single-version-id-search-param-value-encoder
  "Returns an encoder that can be used with `range-filter` that will encode the
  single-version-id, search param with `c-hash` and value it gets."
  [tid c-hash]
  (fn [target-buf single-version-id value]
    (let [id (svi/id single-version-id)
          hash-prefix (svi/hash-prefix single-version-id)
          target-buf (ensure-size target-buf (+ (key-size id) (bs/size value)))]
      (encode-key-buf-1! target-buf tid id hash-prefix c-hash)
      (bb/put-byte-string! target-buf value))))

(defn first-value-filter
  "Returns a stateful transducer that receives `[value single-version-id]`
  entries of resources with `tid` and keeps the entries whose value is the
  first value of their version on the search param with `c-hash`.

  The first value of a version is its smallest value at or past `start-value`
  that satisfies `matches?`, among the values starting with the first
  `prefix-length` bytes of `start-value` (optional). All entries of one
  reduction share one iterator."
  ([snapshot tid c-hash start-value matches?]
   (first-value-filter snapshot tid c-hash 0 start-value matches?))
  ([snapshot tid c-hash prefix-length start-value matches?]
   (let [encode (single-version-id-search-param-value-encoder tid c-hash)
         prefix-length (long prefix-length)]
     (i/walk-filter
      snapshot
      :resource-value-index
      (fn [target-buf [_ single-version-id]]
        (encode target-buf single-version-id start-value))
      (fn [[_ single-version-id]]
        (+ (key-size (svi/id single-version-id)) prefix-length))
      (fn [key-buf [value]]
        (skip-to-value! key-buf)
        (cond
          (value-at-most? value key-buf) true
          (matches? (bs/from-byte-buffer! key-buf)) false))))))

(def ^:private key-starts-with-target?
  "Returns true if the key byte buffer starts with the target byte buffer."
  (i/target-length-matcher (fn [_ _ _] true)))

(defn value-prefix-filter
  "Returns a stateful transducer that filters resource handles depending on
  having one of the `value-prefixes` on search param with `c-hash`."
  [snapshot c-hash value-prefixes]
  (seek-filter
   snapshot
   key-starts-with-target?
   (resource-handle-search-param-value-encoder c-hash)
   value-prefixes))

(defn single-version-id-value-prefix-filter
  "Returns a stateful transducer that filters single-version-ids depending on
  having one of the `value-prefixes` on search param with `c-hash`."
  [snapshot tid c-hash value-prefixes]
  (seek-filter
   snapshot
   key-starts-with-target?
   (single-version-id-search-param-value-encoder tid c-hash)
   value-prefixes))

(defn- key-equals-target?
  "Returns true if the key byte buffer equals the target byte buffer.

  Values are the last part of the key and aren't terminated. So the key has to
  end with the target value. Otherwise a value, like a reference to an id, would
  match all values it's a prefix of, like references to longer ids."
  [target-buf key-buf _ _]
  (neg? (bb/mismatch target-buf key-buf)))

(defn- value-equals-filter*
  "Returns a stateful transducer that filters inputs having one of the `values`
  on a search param.

  The `encode` function gets the target byte buffer, the input and a value and
  encodes the key of the input with that value.

  With a single value, seeks to the key of each input with that value, because
  that's cheaper than a walk. With several values, walks the keys of each input
  on the search param and looks their values up in `values`, so that an input
  costs one seek, whatever the number of values."
  [snapshot encode values]
  (if (= 1 (count values))
    (seek-filter snapshot key-equals-target? encode values)
    (i/lookup-walk-filter
     snapshot
     :resource-value-index
     (fn [target-buf input]
       (encode target-buf input bs/empty))
     values)))

(defn value-equals-filter
  "Returns a stateful transducer that filters resource handles depending on
  having one of the `values` on search param with `c-hash`.

  The `values` have to be a vector, sorted by unsigned byte order and distinct."
  [snapshot c-hash values]
  (value-equals-filter*
   snapshot
   (resource-handle-search-param-value-encoder c-hash)
   values))

(defn single-version-id-value-equals-filter
  "Returns a stateful transducer that filters single-version-ids depending on
  having one of the `values` on search param with `c-hash`.

  The `values` have to be a vector, sorted by unsigned byte order and distinct."
  [snapshot tid c-hash values]
  (value-equals-filter*
   snapshot
   (single-version-id-search-param-value-encoder tid c-hash)
   values))

(defn- prefix-keys* [snapshot prefix-length start-key]
  (i/prefix-keys snapshot :resource-value-index decode-value prefix-length
                 start-key))

(defn prefix-keys
  "Returns a reducible collection of decoded values from keys starting at
  `tid`, `id`, `hash-prefix`, `c-hash` and `start-value` (optional) and ending
  when the prefix of `tid`, `id`, `hash-prefix`, `c-hash` and `prefix-length`
  bytes of `start-value` (optional) is no longer a prefix of the keys
  processed."
  ([snapshot tid id hash-prefix c-hash]
   (let [key (encode-key tid id hash-prefix c-hash)]
     (prefix-keys* snapshot (bs/size key) key)))
  ([snapshot tid id hash-prefix c-hash prefix-length start-value]
   (prefix-keys* snapshot (+ (key-size id) (long prefix-length))
                 (encode-key tid id hash-prefix c-hash start-value))))

(defn key-prefix
  "Returns the bytes of the keys of the resource version with `tid`, `id` and
  `hash-prefix` with `c-hash` and `value`, which the keys of all values
  starting with `value` start with."
  ^bytes [tid id hash-prefix c-hash value]
  (bs/to-byte-array (encode-key tid id hash-prefix c-hash value)))

(defn index-entry [tid id hash c-hash value]
  [:resource-value-index
   (-> (bsb/allocate (+ (key-size id) (bs/size value)))
       (encode-key-builder-1! tid id (hash/prefix hash) c-hash)
       (bsb/put-byte-string! value)
       bsb/to-bytes)
   bytes/empty])
