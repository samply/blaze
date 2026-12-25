(ns blaze.db.impl.search-param.util
  (:refer-clojure :exclude [distinct str])
  (:require
   [blaze.anomaly :as ba :refer [when-ok]]
   [blaze.byte-string :as bs]
   [blaze.coll.core :as coll]
   [blaze.db.impl.codec :as codec]
   [blaze.db.impl.cursor :as cursor]
   [blaze.db.impl.index.index-handle :as ih]
   [blaze.db.impl.index.resource-as-of :as rao]
   [blaze.db.impl.index.resource-handle :as rh]
   [blaze.db.impl.index.single-version-id :as svi]
   [blaze.db.impl.protocols :as p]
   [blaze.fhir-path :as fhir-path]
   [blaze.fhir.util :as fu]
   [blaze.util :refer [str]]
   [clojure.string :as str])
  (:import
   [blaze.db.impl.index ByIdGrouper]
   [java.util Arrays HashSet]
   [org.apache.commons.codec.language Soundex]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* true)

(defn compile-expression
  "Parses and compiles the FHIRPath `expression`.

  Returns either a compiled FHIRPath expression or an anomaly in case of
  errors."
  [expression]
  (when-ok [form (fhir-path/parse expression)]
    (fhir-path/compile form)))

(defn sort-values
  "Returns a vector of the byte strings `values`, sorted by unsigned byte order,
  their natural order.

  Sorts with `Arrays/sort`, which calls `compareTo` of the values directly. The
  function `sort` would call `compare` for each comparison instead, whose call
  site is shared by all sorts in the process, so that it can't be inlined."
  [values]
  (vec (doto (to-array values) (Arrays/sort))))

(defn separate-op
  "Ordered search parameters of type number, date and quantity allow prefixes in
  search values. This function separates the possible prefix (operator) and
  returns a tuple of operator and value. The default operator :eq is returned if
  no prefix was given."
  [value]
  (let [value (str/trim value)]
    (if (re-find #"^(eq|ne|gt|lt|ge|le|sa|eb|ap)" value)
      [(keyword (subs value 0 2)) (str/trim (subs value 2))]
      [:eq value])))

(defn format-skip-indexing-msg [value url type]
  (format "Skip indexing value `%s` of type `%s` for search parameter `%s` with type `%s` because the rule is missing."
          (str value) (:fhir/type value) url type))

(def by-id-grouper
  "Returns a stateful transducer which partitions multiple consecutive
  single-version-ids by id, emitting one index handle instance per partition."
  (fn [rf] (ByIdGrouper/ofSingleVersionIds rf)))

(defn compile-id
  "Returns `id` if it's a valid resource id or an anomaly otherwise."
  [id]
  (if (codec/valid-id? id)
    id
    (ba/incorrect (format "Invalid resource id `%s`." id))))

(defn existing-resource-handle [db tid id]
  (when-let [handle (p/-resource-handle db tid id)]
    (when-not (rh/deleted? handle)
      handle)))

(defn resource-handle-xf
  "Returns a stateful transducer that receives index handles and emits resource
  handles when found."
  [db tid]
  (rao/resource-handle-type-xf
   db tid ih/id
   ih/matches-hash?))

(defn- svi-resource-handle-xf
  "Returns a stateful transducer that receives single version ids and emits
  resource handles when found."
  [db tid]
  (rao/resource-handle-type-xf
   db tid svi/id
   svi/matches-hash?))

(defn single-version-id-matcher
  [search-param db tid modifier compiled-values]
  (comp (svi-resource-handle-xf db tid)
        (p/-matcher search-param db modifier compiled-values)
        (map svi/from-resource-handle)))

(defn missing-expression-msg [url]
  (format "Unsupported search parameter with URL `%s`. Required expression is missing."
          url))

(def ^:private tid-id-filter
  ;; there has to be at least some bytes for the id
  (filter #(< codec/tid-size (bs/size %))))

(defn- tid-id->id [tid-id]
  (bs/to-string-iso-8859-1 tid-id codec/tid-size))

(defn reference-resource-handle-mapper
  "Returns a transducer that filters all upstream byte-string values for
  reference tid-id values, returning the resource handles of the existing
  referenced resources."
  [db]
  (comp
   tid-id-filter
   (map (fn [tid-id] [(bs/get-int tid-id 0) (tid-id->id tid-id)]))
   (rao/resource-handle-xf db)
   (remove rh/deleted?)))

(def reference-id-mapper
  "Returns a transducer that filters all upstream byte-string values for
  reference tid-id values, returning the ids of the referenced resources."
  (comp
   tid-id-filter
   (map tid-id->id)))

(defn invalid-decimal-value-msg [value]
  (format "Invalid decimal value `%s`." value))

(defn unsupported-prefix-msg [op]
  (format "Unsupported prefix `%s`." (name op)))

(defn- half-unit-in-last-place
  "Returns half of the unit in the last place of `decimal-value`.

  Never expands the exponent into digits, because that would take minutes or
  fail for large exponents. Uses the next larger unit for values with the
  maximum scale, because half of their unit isn't representable."
  [^BigDecimal decimal-value]
  (let [scale (min (.scale decimal-value) (dec Integer/MAX_VALUE))]
    (BigDecimal/valueOf 5 (int (inc scale)))))

(defn eq-value [f ^BigDecimal decimal-value]
  (let [^BigDecimal delta (half-unit-in-last-place decimal-value)]
    {:op :eq
     :lower-bound (f (.subtract decimal-value delta))
     :exact-value (f decimal-value)
     :upper-bound (f (.add decimal-value delta))}))

(let [soundex (Soundex.)]
  (defn soundex [s]
    (try
      (.soundex soundex s)
      (catch IllegalArgumentException _))))

(defn- version-parts [version]
  (when-let [parts (seq (str/split version #"\."))]
    (into [] (take 2) (reductions #(str %1 "." %2) parts))))

(defn canonical-parts
  "Takes a canonical URl with possible version after a `|` char and returns a
  tuple of the URL part and a collection of at most two version parts.

  That version parts are first the major version and second the major and minor
  version separated by a period.

  Example: \"url|1.2.3\" -> [\"url\" [\"1\" \"1.2\"]]"
  [canonical]
  (let [[url version] (fu/split-canonical canonical)]
    [url (some-> version version-parts)]))

(defn intersection-index-handles
  "Returns a cursor collection of the intersection of the cursor collections
  `index-handles`.

  The first of `index-handles` leads, so it should be the smallest one."
  [index-handles]
  (cursor/intersection index-handles))

(defn union-index-handles
  "Returns a cursor collection of the union of the cursor collections
  `index-handles`."
  [index-handles]
  (cursor/union index-handles))

(defn present-values-union-index-handles
  "Returns a cursor collection of the union of the cursor collections
  `index-handles` returns for each of the values the function `present-values`
  returns.

  Calls `present-values` only once, when the cursor of the collection is
  opened first, so that it runs only if the collection is used, and before any
  leaf of `index-handles` is opened."
  [present-values index-handles]
  (let [present-values (delay (present-values))]
    (cursor/coll
     #((cursor/-cursor-factory
        (union-index-handles (mapv index-handles @present-values)))))))

(defn unsupported-modifier-anom [code modifier]
  (ba/unsupported
   (format "Unsupported modifier `%s` on search parameter `%s`." modifier code)))

(defn unknown-modifier-anom [code modifier]
  (ba/incorrect
   (format "Unknown modifier `%s` on search parameter `%s`." modifier code)))

(defn modifier-anom [known? code modifier]
  (if (known? modifier)
    (unsupported-modifier-anom code modifier)
    (unknown-modifier-anom code modifier)))

(defn drop-while-not-start-id [start-id]
  (drop-while #(not= start-id (:id %))))

(def ^:private ^:const ^long default-expected-size
  "The number of distinct inputs a transducer of `distinct-by` holds without
  growing its set, unless told otherwise."
  16)

(defn- distinct-by
  "Returns a stateful transducer which removes inputs for which `f` returns a
  value it has already seen.

  Records the values in a mutable set, which holds `expected-size` values
  without growing, so that each reduction has to stay on one thread."
  [f expected-size]
  (fn [rf]
    (let [seen (HashSet/newHashSet (int expected-size))]
      (fn
        ([] (rf))
        ([result] (rf result))
        ([result input]
         (if (.add seen (f input))
           (rf result input)
           result))))))

(def distinct-by-id
  "A stateful transducer which removes resource handles with an id it has
  already seen.

  Removes the same resource handles as `distinct` for resource handles of a
  single type, because each id has only one current version. Uses a mutable
  set, so that each reduction has to stay on one thread."
  (distinct-by :id default-expected-size))

(defn distinct
  "Returns a stateful transducer which removes inputs it has already seen, like
  `clojure.core/distinct`, but faster.

  The transducer holds `expected-size` (default 16) distinct inputs without
  growing its set. Compares the inputs by `equals` and `hashCode`, not by
  Clojure's `=`. Uses a mutable set, so that each reduction has to stay on one
  thread."
  ([]
   (distinct default-expected-size))
  ([expected-size]
   (distinct-by identity expected-size)))

(defn compile-distinct-values
  "Compiles each of `values` with `p/-compile-value` of `search-param`.

  Returns a vector of compiled values without duplicates, in the order of their
  first occurrence, or the first anomaly."
  [search-param modifier values]
  (transduce
   (comp (map #(p/-compile-value search-param modifier %))
         (halt-when ba/anomaly?)
         (distinct (count values)))
   conj values))

(defn compile-sorted-distinct-values
  "Compiles each of `values` with `p/-compile-value` of `search-param`.

  Returns a vector of compiled values without duplicates, sorted by unsigned
  byte order, or the first anomaly. The compiled values have to be byte
  strings.

  A single compiled value isn't sorted, because it's sorted already. That's the
  common case of a clause with a single value."
  [search-param modifier values]
  (when-ok [compiled-values (compile-distinct-values search-param modifier values)]
    (cond-> compiled-values
      (< 1 (count compiled-values))
      (sort-values))))

(defn- distinct-version-index-handles
  "Returns a reducible collection of index handles holding the versions of
  `index-handles`, each version only once, starting at the current version of
  the resource of type `tid` with `start-id` (optional).

  Each version is kept where it appears first in `index-handles`. With a start
  id, the index handles before the current version of the start resource are
  dropped, so `index-handles` have to come in the same order on every page."
  ([index-handles]
   (coll/eduction
    (comp (mapcat ih/to-single-version-ids)
          (distinct)
          by-id-grouper)
    index-handles))
  ([db tid index-handles start-id]
   (if-let [start-handle (existing-resource-handle db tid start-id)]
     (coll/eduction
      (comp (mapcat ih/to-single-version-ids)
            (distinct)
            (drop-while (partial not= (svi/from-resource-handle start-handle)))
            by-id-grouper)
      index-handles)
     [])))

(defn per-value-index-handles
  "Returns a reducible collection of index handles of the versions satisfying
  at least one of `compiled-values`, each version only once, starting at the
  resource of type `tid` with `start-id` (optional).

  The function `index-handles` gets one compiled value and optionally the start
  id and returns the index handles of that compiled value, each version only
  once, starting at the start resource. It's called once for each of
  `compiled-values`. With several compiled values, the index handles of all of
  them are concatenated, so paging through them is quadratic."
  ([index-handles compiled-values]
   (if (= 1 (count compiled-values))
     (index-handles (first compiled-values))
     (distinct-version-index-handles
      (coll/eduction (mapcat index-handles) compiled-values))))
  ([db tid index-handles compiled-values start-id]
   (if (= 1 (count compiled-values))
     (index-handles (first compiled-values) start-id)
     (distinct-version-index-handles
      db tid (coll/eduction (mapcat index-handles) compiled-values)
      start-id))))
