(ns blaze.db.impl.index.compartment.search-param-value-resource
  "Functions for accessing the CompartmentSearchParamValueResource index."
  (:require
   [blaze.byte-string :as bs]
   [blaze.byte-string-builder :as bsb]
   [blaze.coll.core :as coll]
   [blaze.db.impl.bytes :as bytes]
   [blaze.db.impl.codec :as codec]
   [blaze.db.impl.cursor :as cursor]
   [blaze.db.impl.index.prescan :as prescan]
   [blaze.fhir.hash :as hash]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(defn- key-size
  ^long [co-res-id value]
  (+ codec/c-hash-size (codec/id-size co-res-id) 1
     codec/c-hash-size codec/tid-size (bs/size value)))

(defn- encode-prefix [co-c-hash co-res-id sp-c-hash tid]
  (-> (bsb/allocate (key-size co-res-id bs/empty))
      (bsb/put-int! co-c-hash)
      (bsb/put-null-terminated-iso-8859-1-string! co-res-id)
      (bsb/put-int! sp-c-hash)
      (bsb/put-int! tid)
      bsb/build))

(defn- encode-value-prefix
  "Returns the prefix of the keys of the range of `value`."
  [co-c-hash co-res-id sp-c-hash tid value]
  (-> (bsb/allocate (inc (key-size co-res-id value)))
      (bsb/put-int! co-c-hash)
      (bsb/put-null-terminated-iso-8859-1-string! co-res-id)
      (bsb/put-int! sp-c-hash)
      (bsb/put-int! tid)
      (bsb/put-null-terminated-byte-string! value)
      bsb/to-bytes))

(defn present-values
  "Returns the values of `values` having keys in `compartment` of `c-hash` and
  `tid`, at or after the keys of the resource with `start-id` (optional). The
  `values` have to be sorted by unsigned byte order and distinct.

  These are the values whose leaves of `index-handles` can return index
  handles. Uses a single iterator."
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
  "Returns a cursor collection of the index handles of the resources of type
  `tid` in `compartment` with `value`, ordered by id, starting at `start-id`
  (optional).

  Returns the ids in id order also where their keys aren't (#4791). Looks up
  resource handles in `db` for that (see `blaze.db.impl.cursor/value-range-coll`)."
  {:arglists
   '([db compartment c-hash tid value]
     [db compartment c-hash tid value start-id])}
  ([db [co-c-hash co-res-id] c-hash tid value]
   (cursor/value-range-coll
    db tid :compartment-search-param-value-index
    (encode-value-prefix co-c-hash co-res-id c-hash tid value)))
  ([db [co-c-hash co-res-id] c-hash tid value start-id]
   (cursor/value-range-coll
    db tid :compartment-search-param-value-index
    (encode-value-prefix co-c-hash co-res-id c-hash tid value)
    start-id)))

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
