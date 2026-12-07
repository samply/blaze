(ns blaze.db.impl.index.search-param-value-resource
  "Functions for accessing the SearchParamValueResource index."
  (:require
   [blaze.byte-string :as bs]
   [blaze.byte-string-builder :as bsb]
   [blaze.db.impl.bytes :as bytes]
   [blaze.db.impl.codec :as codec]
   [blaze.db.impl.index.prescan :as prescan]
   [blaze.db.impl.iterators :as i]
   [blaze.db.kv :as kv]
   [blaze.fhir.hash :as hash])
  (:import
   [blaze.db.impl.index ByIdGrouper SearchParamValueResource]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(defn decode-key
  "Returns a tuple of `[prefix single-version-id]`.

  The prefix contains the c-hash, tid and value parts as encoded byte string."
  [buf]
  (SearchParamValueResource/decodeKey buf))

(def ^:const ^long base-key-size
  (+ codec/c-hash-size codec/tid-size))

(defn- key-size
  (^long [value]
   (+ base-key-size (bs/size value)))
  (^long [value id]
   (+ (key-size value) (codec/id-size id) 2)))

(defn- key-builder [c-hash tid value id hash]
  (-> (bsb/allocate (unchecked-add-int (key-size value id) hash/prefix-size))
      (bsb/put-int! c-hash)
      (bsb/put-int! tid)
      (bsb/put-null-terminated-byte-string! value)
      (bsb/put-iso-8859-1-string! id)
      (bsb/put-byte! (codec/id-size id))
      (hash/prefix-into-byte-string-builder! hash)))

(defn- encode-seek-key
  ([c-hash tid]
   (-> (bsb/allocate base-key-size)
       (bsb/put-int! c-hash)
       (bsb/put-int! tid)
       bsb/build))
  ([c-hash tid value]
   (-> (bsb/allocate (key-size value))
       (bsb/put-int! c-hash)
       (bsb/put-int! tid)
       (bsb/put-byte-string! value)
       bsb/build))
  ([c-hash tid value id hash]
   (bsb/build (key-builder c-hash tid value id hash))))

(defn- encode-seek-key-full-value [c-hash tid value]
  (-> (bsb/allocate (inc (key-size value)))
      (bsb/put-int! c-hash)
      (bsb/put-int! tid)
      (bsb/put-null-terminated-byte-string! value)
      bsb/build))

(def ^:private max-hash-prefix
  #blaze/byte-string"FFFFFFFF")

(defn- encode-seek-key-for-prev
  "It is important to cover at least the hash prefix because it could be all
  binary ones. Other parts like the id will be never all binary ones."
  [c-hash tid]
  (bs/concat (encode-seek-key c-hash tid) max-hash-prefix))

(defn decode-value-single-version-id
  "Decodes a tuple of `[value single-version-id]` from `buf`."
  [buf]
  (SearchParamValueResource/decodeValueSingleVersionId buf))

(defn all-keys
  "Returns a reducible collection of `[value single-version-id]` tuples of the
  whole range prefixed with `c-hash` and `tid` starting at the key with
  `start-value` of the version with `start-id` and `start-hash` (optional)."
  ([snapshot c-hash tid]
   (let [prefix (encode-seek-key c-hash tid)]
     (i/prefix-keys
      snapshot
      :search-param-value-index
      decode-value-single-version-id
      (bs/size prefix)
      prefix)))
  ([snapshot c-hash tid start-value start-id start-hash]
   (i/prefix-keys
    snapshot
    :search-param-value-index
    decode-value-single-version-id
    base-key-size
    (encode-seek-key c-hash tid start-value start-id start-hash))))

(defn all-keys-prev
  "Returns a reducible collection of decoded `[value single-version-id]` tuples
  of the whole range prefixed with `c-hash` and `tid`, iterating in reverse."
  [snapshot c-hash tid]
  (i/prefix-keys-prev
   snapshot
   :search-param-value-index
   decode-value-single-version-id
   base-key-size
   (encode-seek-key-for-prev c-hash tid)))

(defn prefix-keys-value
  "Returns a reducible collection of decoded `[value single-version-id]` tuples
  from keys starting at a key with `value-prefix` and ending when `c-hash` and
  `tid` no longer match."
  [snapshot c-hash tid value-prefix]
  (let [start-key (encode-seek-key c-hash tid value-prefix)]
    (i/prefix-keys
     snapshot
     :search-param-value-index
     decode-value-single-version-id
     base-key-size
     start-key)))

(defn decode-single-version-id
  "Decodes a single-version-id from `buf`."
  [buf]
  (SearchParamValueResource/decodeSingleVersionId buf))

(def by-id-grouper
  "Returns a stateful transducer which receives key byte buffers, partitions
  multiple consecutive single-version-ids by id, emitting one index handle
  instance per partition.

  Works for all keys ending in id, id size and hash prefix like the keys of
  the SearchParamValueResource index."
  (fn [rf] (ByIdGrouper/ofSearchParamValueResourceKeys rf)))

(defn- index-handles*
  ([snapshot prefix-length seek-key]
   (i/prefix-keys-xf
    snapshot
    :search-param-value-index
    by-id-grouper
    (+ base-key-size (long prefix-length))
    seek-key))
  ([snapshot prefix-length seek-key other-seek-key]
   (i/prefix-keys-xf
    snapshot
    :search-param-value-index
    by-id-grouper
    (+ base-key-size (long prefix-length))
    seek-key
    other-seek-key)))

(defn without-hash-prefix
  "Returns `key` without the hash prefix it ends with."
  [key]
  (bs/subs key 0 (- (bs/size key) hash/prefix-size)))

(defn index-handles
  "Returns a reducible collection of index handles from keys starting at
  `start-value` and ending when `prefix-length` bytes of `start-value` is no
  longer a prefix of the values processed."
  [snapshot c-hash tid prefix-length start-value]
  (let [seek-key (encode-seek-key c-hash tid start-value)]
    (index-handles* snapshot prefix-length seek-key)))

(defn index-handles-full-value
  "Returns a reducible collection of index handles from keys with `value`,
  starting at the version with `start-id` and `start-hash` (optional), and
  ending when `value` is no longer present.

  Starts at the key of the version if it exists and at the first key of
  `start-id` otherwise. The keys of an id that continues `start-id` with the
  character of its size byte can sort between that size byte and the hash
  prefix. Without the key of the version, they come after it in id order."
  ([snapshot c-hash tid value]
   (let [seek-key (encode-seek-key-full-value c-hash tid value)]
     (index-handles* snapshot (inc (bs/size value)) seek-key)))
  ([snapshot c-hash tid value start-id start-hash]
   (let [seek-key (encode-seek-key c-hash tid value start-id start-hash)]
     (index-handles* snapshot (inc (bs/size value)) seek-key
                     (without-hash-prefix seek-key)))))

(defn present-values
  "Returns the sorted, distinct values of `values` having keys of `c-hash` and
  `tid`, at or after the keys of the resource with `start-id` (optional).

  These are the values whose scans with `index-handles-full-value` return index
  handles. Uses a single iterator."
  ([snapshot c-hash tid values]
   (prescan/present-values snapshot :search-param-value-index
                           (encode-seek-key c-hash tid) values))
  ([snapshot c-hash tid values start-id]
   (prescan/present-values snapshot :search-param-value-index
                           (encode-seek-key c-hash tid) values start-id)))

(defn encode-key [c-hash tid value id hash]
  (bsb/to-bytes (key-builder c-hash tid value id hash)))

(defn index-entry
  "Returns an entry of the SearchParamValueResource index build from `c-hash`,
  `tid`, `value`, `id` and `hash`."
  [c-hash tid value id hash]
  [:search-param-value-index (encode-key c-hash tid value id hash) bytes/empty])

(defn estimated-scan-size
  "Returns a relative estimation for the amount of work to do while scanning the
  SearchParamValueResource index with the keys of `c-hash`, `tid` and `value`.

  Like `index-handles-full-value`, it covers only keys with the whole `value`,
  not keys with values `value` is a prefix of, like references to longer ids.

  The metric is relative and unitless. It can be only used to compare the amount
  of scan work between different values.

  Returns an anomaly if estimating the scan size isn't supported by `kv-store`."
  [kv-store c-hash tid value]
  (let [seek-key (encode-seek-key-full-value c-hash tid value)
        key-range [seek-key (bs/concat seek-key #blaze/byte-string"FF")]]
    (kv/estimate-scan-size kv-store :search-param-value-index key-range)))
