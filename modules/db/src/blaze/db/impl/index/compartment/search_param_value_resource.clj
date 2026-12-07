(ns blaze.db.impl.index.compartment.search-param-value-resource
  "Functions for accessing the CompartmentSearchParamValueResource index."
  (:require
   [blaze.byte-string :as bs]
   [blaze.byte-string-builder :as bsb]
   [blaze.coll.core :as coll]
   [blaze.db.impl.bytes :as bytes]
   [blaze.db.impl.codec :as codec]
   [blaze.db.impl.index.prescan :as prescan]
   [blaze.db.impl.index.search-param-value-resource :as sp-vr]
   [blaze.db.impl.iterators :as i]
   [blaze.fhir.hash :as hash]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(defn- key-size
  ^long [co-res-id value]
  (+ codec/c-hash-size (codec/id-size co-res-id) 1
     codec/c-hash-size codec/tid-size (bs/size value)))

(defn- encode-seek-key
  ([co-c-hash co-res-id sp-c-hash tid value]
   (-> (bsb/allocate (key-size co-res-id value))
       (bsb/put-int! co-c-hash)
       (bsb/put-null-terminated-iso-8859-1-string! co-res-id)
       (bsb/put-int! sp-c-hash)
       (bsb/put-int! tid)
       (bsb/put-byte-string! value)
       bsb/build))
  ([co-c-hash co-res-id sp-c-hash tid value prefix-length id hash]
   (-> (bsb/allocate (+ (long prefix-length) 2 (codec/id-size id)
                        hash/prefix-size))
       (bsb/put-int! co-c-hash)
       (bsb/put-null-terminated-iso-8859-1-string! co-res-id)
       (bsb/put-int! sp-c-hash)
       (bsb/put-int! tid)
       (bsb/put-null-terminated-byte-string! value)
       (bsb/put-iso-8859-1-string! id)
       (bsb/put-byte! (codec/id-size id))
       (hash/prefix-into-byte-string-builder! hash)
       bsb/build)))

(defn- index-handles*
  ([snapshot prefix-length start-key]
   (i/prefix-keys-xf
    snapshot
    :compartment-search-param-value-index
    sp-vr/by-id-grouper
    prefix-length
    start-key))
  ([snapshot prefix-length start-key other-start-key]
   (i/prefix-keys-xf
    snapshot
    :compartment-search-param-value-index
    sp-vr/by-id-grouper
    prefix-length
    start-key
    other-start-key)))

(defn- encode-prefix [co-c-hash co-res-id sp-c-hash tid]
  (encode-seek-key co-c-hash co-res-id sp-c-hash tid bs/empty))

(defn present-values
  "Returns the sorted, distinct values of `values` having keys in `compartment`
  of `c-hash` and `tid`, at or after the keys of the resource with `start-id`
  (optional).

  These are the values whose scans with `index-handles` return index handles.
  Uses a single iterator."
  {:arglists
   '([snapshot compartment c-hash tid values]
     [snapshot compartment c-hash tid values start-id])}
  ([snapshot [co-c-hash co-res-id] c-hash tid values]
   (prescan/present-values snapshot :compartment-search-param-value-index
                           (encode-prefix co-c-hash co-res-id c-hash tid)
                           values))
  ([snapshot [co-c-hash co-res-id] c-hash tid values start-id]
   (prescan/present-values snapshot :compartment-search-param-value-index
                           (encode-prefix co-c-hash co-res-id c-hash tid)
                           values start-id)))

(defn index-handles
  "Returns a reducible collection of index handles from keys of `value`,
  starting at the version with `start-id` and `start-hash` (optional).

  Starts at the key of the version if it exists and at the first key of
  `start-id` otherwise. The keys of an id that continues `start-id` with the
  character of its size byte can sort between that size byte and the hash
  prefix. Without the key of the version, they come after it in id order."
  {:arglists
   '([snapshot compartment c-hash tid value]
     [snapshot compartment c-hash tid value start-id start-hash])}
  ([snapshot [co-c-hash co-res-id] c-hash tid value]
   (let [seek-key (encode-seek-key co-c-hash co-res-id c-hash tid value)]
     (index-handles* snapshot (bs/size seek-key) seek-key)))
  ([snapshot [co-c-hash co-res-id] c-hash tid value start-id start-hash]
   (let [prefix-length (key-size co-res-id value)
         seek-key (encode-seek-key co-c-hash co-res-id c-hash tid value
                                   prefix-length start-id start-hash)]
     (index-handles* snapshot prefix-length seek-key
                     (sp-vr/without-hash-prefix seek-key)))))

(defn- encode-key
  [compartment sp-c-hash tid value id hash]
  (let [co-c-hash (coll/nth compartment 0)
        co-res-id (coll/nth compartment 1)]
    (-> (bsb/allocate (+ (key-size co-res-id value)
                         (codec/id-size id) 2 hash/prefix-size))
        (bsb/put-int! co-c-hash)
        (bsb/put-null-terminated-iso-8859-1-string! co-res-id)
        (bsb/put-int! sp-c-hash)
        (bsb/put-int! tid)
        (bsb/put-null-terminated-byte-string! value)
        (bsb/put-iso-8859-1-string! id)
        (bsb/put-byte! (codec/id-size id))
        (hash/prefix-into-byte-string-builder! hash)
        bsb/to-bytes)))

(defn index-entry
  "Returns an entry of the CompartmentSearchParamValueResource index build from
  `compartment`, `c-hash`, `tid`, `value`, `id` and `hash`."
  [compartment c-hash tid value id hash]
  [:compartment-search-param-value-index
   (encode-key compartment c-hash tid value id hash)
   bytes/empty])
