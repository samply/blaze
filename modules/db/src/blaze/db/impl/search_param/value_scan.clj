(ns blaze.db.impl.search-param.value-scan
  "A scan of the SearchParamValueResource index over the union of value ranges
  of a search param, holding each version once, at its first value.

  A range is a map of `:start`, the inclusive lower bound of its values, `:end`,
  the exclusive upper bound of its values or nil if they are unbounded, and
  `:filter`, an optional predicate on values. A value matches a range if it lies
  between the bounds and satisfies the filter. The first value of a version is
  its smallest value matching one of the ranges.

  The keys of the index end values with a null byte, so a start must not be a
  smaller value followed by a null byte. Otherwise the keys of that smaller
  value would sort after the seek key of the start."
  (:require
   [blaze.byte-string :as bs]
   [blaze.coll.core :as coll]
   [blaze.db.impl.index.resource-search-param-value :as r-sp-v]
   [blaze.db.impl.index.search-param-value-resource :as sp-vr]
   [blaze.db.impl.search-param.util :as u]))

(set! *warn-on-reflection* true)

(defn successor
  "Returns the smallest byte string greater than `value`.

  Use it as the end of a range, not as its start (see namespace doc)."
  [value]
  (bs/concat value #blaze/byte-string"00"))

(defn after
  "Returns the start of a range of the values greater than `value`.

  Works only for value encodings in which no value is a prefix of another, like
  the encoding of numbers. Then all greater values are at least as great as the
  returned start, and its seek key sorts after the keys of `value` itself."
  [value]
  (bs/concat value #blaze/byte-string"FF"))

(defn- byte-string-of-byte [b]
  (bs/from-byte-array (byte-array [(unchecked-byte b)])))

(defn prefix-end
  "Returns the smallest byte string greater than all byte strings starting with
  `prefix` or nil if there is none."
  [prefix]
  (loop [size (bs/size prefix)]
    (when (pos? size)
      (let [last-byte (bit-and (long (bs/nth prefix (dec size))) 0xFF)]
        (if (= 0xFF last-byte)
          (recur (dec size))
          (bs/concat (bs/subs prefix 0 (dec size))
                     (byte-string-of-byte (inc last-byte))))))))

(defn- below-end? [end value]
  (or (nil? end) (bs/< value end)))

(defn- matches-range?
  {:arglists '([range value])}
  [{:keys [start end] filter-fn :filter} value]
  (and (bs/<= start value)
       (below-end? end value)
       (or (nil? filter-fn) (filter-fn value))))

(defn- matches-any? [ranges value]
  (some #(matches-range? % value) ranges))

(defn- max-end [end-1 end-2]
  (when (and end-1 end-2)
    (if (bs/< end-1 end-2) end-2 end-1)))

(defn- add-range
  "Adds `range` to the `intervals` sorted by start, merging it into the last
  interval if both overlap or touch."
  {:arglists '([intervals range])}
  [intervals {:keys [start end] :as range}]
  (let [[last-start last-end last-ranges :as last-interval] (peek intervals)]
    (if (and last-interval (or (nil? last-end) (bs/<= start last-end)))
      (conj (pop intervals)
            [last-start (max-end last-end end) (conj last-ranges range)])
      (conj intervals [start end [range]]))))

(defn- intervals
  "Returns the disjoint `[start end ranges]` intervals of the union of
  `ranges`, sorted by start. Each interval holds the ranges merged into it.

  Each index entry falls into one interval at most. But a version can have
  several index entries, one for each of its values or, like a quantity, several
  for one value. They can fall into different intervals."
  [ranges]
  (reduce add-range [] (sort-by :start ranges)))

(defn- take-while-below [end]
  (take-while (fn [[value]] (bs/< value end))))

(defn- interval-matches
  "Returns the `entries` up to the end of `interval` with values matching one
  of its ranges.

  The interval is the union of its ranges, so without filters, all entries up
  to its end match."
  {:arglists '([interval entries])}
  [[_ end ranges] entries]
  (cond->> entries
    end (coll/eduction (take-while-below end))
    (some :filter ranges)
    (coll/eduction (filter (fn [[value]] (matches-any? ranges value))))))

(defn- interval-entries
  "Returns a reducible collection of `[value single-version-id]` entries with
  values matching one of the ranges of `interval`, starting at the entry with
  `value` of the version of `resource-handle` (optional)."
  {:arglists
   '([snapshot c-hash tid interval]
     [snapshot c-hash tid interval value resource-handle])}
  ([snapshot c-hash tid [start :as interval]]
   (interval-matches interval (sp-vr/prefix-keys-value snapshot c-hash tid
                                                       start)))
  ([snapshot c-hash tid interval value {:keys [id hash]}]
   (interval-matches interval (sp-vr/all-keys snapshot c-hash tid value id
                                              hash))))

(defn- union-entries
  "Returns a reducible collection of `[value single-version-id]` entries with
  values matching one of the ranges of `intervals`, starting at the entry with
  `value` of the version of `resource-handle` (optional)."
  ([snapshot c-hash tid intervals]
   (coll/eduction
    (mapcat (partial interval-entries snapshot c-hash tid))
    intervals))
  ([snapshot c-hash tid intervals value resource-handle]
   (let [[interval & intervals]
         (drop-while (fn [[_ end]] (not (below-end? end value))) intervals)]
     (coll/eduction
      cat
      [(interval-entries snapshot c-hash tid interval value resource-handle)
       (union-entries snapshot c-hash tid intervals)]))))

(defn- first-value
  "Returns the first value of the version of `resource-handle`, starting the
  search at `start-value`, or nil if it has none."
  {:arglists '([snapshot c-hash ranges start-value resource-handle])}
  [snapshot c-hash ranges start-value {:keys [tid id hash-prefix]}]
  (coll/first
   (coll/eduction
    (filter (partial matches-any? ranges))
    (r-sp-v/prefix-keys snapshot tid id hash-prefix c-hash 0 start-value))))

(def ^:private entry-index-handles
  (comp (map #(nth % 1)) u/by-id-grouper))

(defn- first-value-index-handles
  "Returns a reducible collection of index handles of the `entries` holding the
  first values of their versions, scanned from `intervals` of `ranges`."
  [snapshot c-hash tid ranges intervals entries]
  (coll/eduction
   (comp (r-sp-v/first-value-filter snapshot tid c-hash (ffirst intervals)
                                    (partial matches-any? ranges))
         entry-index-handles)
   entries))

(defn- start-entries
  "Returns a reducible collection of `[value single-version-id]` entries with
  values matching one of the ranges of `intervals`, starting at the entry with
  the first value of the current version of the resource with `start-id`, or
  nil if that resource or its first value doesn't exist."
  [{:keys [snapshot] :as db} c-hash tid ranges intervals start-id]
  (when-let [start-handle (u/existing-resource-handle db tid start-id)]
    (when-let [value (first-value snapshot c-hash ranges (ffirst intervals)
                                  start-handle)]
      (union-entries snapshot c-hash tid intervals value start-handle))))

(defn index-handles
  "Returns a reducible collection of index handles of resources of type `tid`
  having a value on the search param with `c-hash` that matches one of
  `ranges`, starting at the resource with `start-id` (optional).

  Each version is held by one index handle at most, which comes at the first
  value of the version. So the index handles are ordered by the first values of
  their versions and by id for equal values. For every entry, a walk over the
  values of its version in the ResourceSearchParamValue index decides whether
  the entry holds the first value. That costs one seek per entry.

  With a start id, the scan starts at the entry with the first value of the
  current version of the start resource. It seeks to that entry including the
  hash prefix of the version, because the entries of an id that continues the
  start id with the character of its size byte can sort between that size byte
  and the hash prefix. They come before the start resource without a start id
  as well."
  ([{:keys [snapshot]} c-hash tid ranges]
   (let [intervals (intervals ranges)]
     (first-value-index-handles snapshot c-hash tid ranges intervals
                                (union-entries snapshot c-hash tid intervals))))
  ([{:keys [snapshot] :as db} c-hash tid ranges start-id]
   (let [intervals (intervals ranges)]
     (if-let [entries (start-entries db c-hash tid ranges intervals start-id)]
       (first-value-index-handles snapshot c-hash tid ranges intervals entries)
       []))))

(defn single-value-index-handles
  "Returns the same index handles as `index-handles` for a search param with
  at most one index entry within `ranges` per version of resources of type
  `tid`.

  Without a second entry, each entry holds the first value of its version. So
  the scan needs no walk over the values of versions."
  ([{:keys [snapshot]} c-hash tid ranges]
   (coll/eduction
    entry-index-handles
    (union-entries snapshot c-hash tid (intervals ranges))))
  ([db c-hash tid ranges start-id]
   (if-let [entries (start-entries db c-hash tid ranges (intervals ranges)
                                   start-id)]
     (coll/eduction entry-index-handles entries)
     [])))

(defn value-scan
  "Returns the index handles of `single-value-index-handles` if versions of
  resources of type `tid` have at most one index entry of the search param
  within `ranges`, because `tid` is in `single-value-tids`, and of
  `index-handles` otherwise."
  ([single-value-tids db c-hash tid ranges]
   (if (contains? single-value-tids tid)
     (single-value-index-handles db c-hash tid ranges)
     (index-handles db c-hash tid ranges)))
  ([single-value-tids db c-hash tid ranges start-id]
   (if (contains? single-value-tids tid)
     (single-value-index-handles db c-hash tid ranges start-id)
     (index-handles db c-hash tid ranges start-id))))
