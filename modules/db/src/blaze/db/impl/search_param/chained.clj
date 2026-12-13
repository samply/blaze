(ns blaze.db.impl.search-param.chained
  (:require
   [blaze.anomaly :as ba]
   [blaze.byte-string :as bs]
   [blaze.coll.core :as coll]
   [blaze.db.impl.codec :as codec]
   [blaze.db.impl.cursor :as cursor]
   [blaze.db.impl.index.index-handle :as ih]
   [blaze.db.impl.index.resource-search-param-value :as r-sp-v]
   [blaze.db.impl.index.single-version-id :as svi]
   [blaze.db.impl.protocols :as p]
   [blaze.db.impl.search-param.util :as u]
   [blaze.db.node.resource-indexer.spec]
   [blaze.db.node.spec]
   [blaze.db.search-param-registry.spec]))

(set! *warn-on-reflection* true)

(defn targets
  "Returns a reducible collection of the resource handles of existing resources
  that are referenced by `resource-handle` via a search-param with `c-hash` having a type
  with `target-tid` (optional).

  Example: a patient that is referenced by an observation via the subject search
  param."
  {:arglists
   '([db resource-handle c-hash]
     [db resource-handle c-hash target-tid])}
  ([{:keys [snapshot] :as db} {:keys [tid id hash-prefix]} c-hash]
   (coll/eduction
    (u/reference-resource-handle-mapper db)
    (r-sp-v/prefix-keys snapshot tid id hash-prefix c-hash)))
  ([{:keys [snapshot] :as db} {:keys [tid id hash-prefix]} c-hash
    target-tid]
   (coll/eduction
    (u/reference-resource-handle-mapper db)
    (let [start-value (codec/tid-byte-string target-tid)]
      (r-sp-v/prefix-keys snapshot tid id hash-prefix c-hash
                          (bs/size start-value) start-value)))))

(defn target-ids
  "Returns a reducible collection of resource ids that are referenced by
  `resource-handle` via a search-param with `c-hash` having a type with
  `target-tid`.

  Example: a patient that is referenced by an observation via the subject search
  param."
  {:arglists
   '([db resource-handle c-hash target-tid])}
  [{:keys [snapshot]} {:keys [tid id hash-prefix]} c-hash target-tid]
  (coll/eduction
   u/reference-id-mapper
   (let [start-value (codec/tid-byte-string target-tid)]
     (r-sp-v/prefix-keys snapshot tid id hash-prefix
                         c-hash (bs/size start-value) start-value))))

(defn single-version-id-targets
  "Returns a reducible collection of single-version-ids that are referenced by
  `single-version-id` via a search-param with `c-hash` having a type with
  `target-tid`."
  {:arglists '([db tid single-version-id c-hash target-tid])}
  [{:keys [snapshot] :as db} tid single-version-id c-hash target-tid]
  (coll/eduction
   (comp (u/reference-resource-handle-mapper db)
         (map svi/from-resource-handle))
   (let [start-value (codec/tid-byte-string target-tid)]
     (r-sp-v/prefix-keys snapshot tid (svi/id single-version-id)
                         (svi/hash-prefix single-version-id) c-hash
                         (bs/size start-value) start-value))))

(defn- reference [rh]
  (str (name (:fhir/type rh)) "/" (:id rh)))

(def ^:private max-number-of-refs
  "Maximum number of References that can be handled in ordered index handle mode."
  10000)

(defn- matching-resource-handle-xf
  "Returns a transducer mapping index handles of resources of type `ref-tid` to
  the resource handles of their current versions satisfying at least one of
  `compiled-values` on `search-param`.

  Keeps only the targets the matcher matches, because the first-target rule
  decides with the matcher. A target the scan finds but the matcher rejects
  would output the versions referencing it more than once."
  [search-param db ref-tid modifier compiled-values]
  (comp (u/resource-handle-xf db ref-tid)
        (p/-matcher search-param db modifier compiled-values)))

(defn- ref-resource-handles
  "Returns an unordered reducible collection of the resource handles of type
  `ref-tid` satisfying at least one of `compiled-values` on `search-param`,
  starting at the resource with `start-id` (optional)."
  ([search-param db ref-tid modifier compiled-values]
   (coll/eduction
    (matching-resource-handle-xf search-param db ref-tid modifier
                                 compiled-values)
    (p/-index-handles search-param db ref-tid modifier compiled-values)))
  ([search-param db ref-tid modifier compiled-values start-id]
   (coll/eduction
    (matching-resource-handle-xf search-param db ref-tid modifier
                                 compiled-values)
    (p/-index-handles search-param db ref-tid modifier compiled-values
                      start-id))))

(defn- compiled-ref-values
  "Returns a non-empty vector of compiled ref values, sorted by unsigned byte
  order, or nil.

  The ref values come in the order of the scan of `search-param`, which isn't
  the order of the ids for all search params. They are sorted, because the
  ordered index handles of the reference search param require it.

  Only used in ordered index handle mode, so the number of ref values is
  limited to `max-number-of-refs`."
  [search-param db ref-tid compile-ref-value modifier compiled-values]
  (-> (into
       []
       (map compile-ref-value)
       (ref-resource-handles search-param db ref-tid modifier
                             compiled-values))
      (u/sort-values)
      (not-empty)))

(defn- num-ref-resource-handles-small? [ref-resource-handles]
  (<= (coll/count-reducible (coll/eduction (take (inc max-number-of-refs)) ref-resource-handles))
      max-number-of-refs))

(defn- value-entries
  "Returns a reducible collection of `[value single-version-id]` entries of the
  versions of `index-handles`."
  [value index-handles]
  (coll/eduction
   (comp (mapcat ih/to-single-version-ids)
         (map (fn [single-version-id] [value single-version-id])))
   index-handles))

(defn- referencing-entries
  "Returns a reducible collection of `[value single-version-id]` entries of the
  versions of resources of type `tid` having the reference `value` on
  `ref-search-param`, starting at the resource with `start-id` (optional).

  The reference search param is scanned without modifier, because the modifier
  of the chain belongs to the search param at its end."
  ([ref-search-param db tid value]
   (value-entries
    value (p/-index-handles ref-search-param db tid nil [value])))
  ([ref-search-param db tid value start-id]
   (value-entries
    value (p/-index-handles ref-search-param db tid nil [value] start-id))))

(defn- inner-entries
  "Returns a transducer mapping target resource handles to the entries of the
  versions of resources of type `tid` referencing them via `ref-search-param`,
  with the reference values `compile-ref-value` returns."
  [ref-search-param compile-ref-value db tid]
  (comp (map compile-ref-value)
        (mapcat (partial referencing-entries ref-search-param db tid))))

(defn- matching-target-value?
  "Returns true if the reference `value` refers to an existing resource
  satisfying at least one of `compiled-values` on `search-param`."
  [search-param db modifier compiled-values value]
  (some?
   (coll/first
    (coll/eduction
     (comp (u/reference-resource-handle-mapper db)
           (p/-matcher search-param db modifier compiled-values))
     [value]))))

(defn- first-target
  "Returns the resource handle of the first target of the version of
  `resource-handle` or nil if it has none.

  The first target is the target with the smallest id satisfying at least one
  of `compiled-values`."
  {:arglists
   '([chained-search-param db modifier compiled-values resource-handle])}
  [{:keys [search-param ref-c-hash ref-tid]} db modifier compiled-values
   resource-handle]
  (coll/first
   (coll/eduction
    (p/-matcher search-param db modifier compiled-values)
    (targets db resource-handle ref-c-hash ref-tid))))

(defn- first-target-index-handle-xf
  "Returns a transducer mapping `[value single-version-id]` entries of
  resources of type `tid` to index handles, keeping the entries whose value
  references the first target of their version. So each version is held by one
  index handle at most.

  The values are references to resources of type `ref-tid` via the search param
  with `ref-c-hash`. The first target of a version is the target with the
  smallest id that satisfies at least one of `compiled-values` on
  `search-param`.

  If `tid` is in `single-value-tids`, the versions have at most one reference,
  so the value of every entry references the first target. Otherwise, for every
  entry, a walk over the references of its version to resources of type
  `ref-tid` in the ResourceSearchParamValue index decides whether the value of
  the entry references the first target. That costs one seek per entry.
  References before the one of the entry are resolved and matched."
  [search-param ref-c-hash ref-tid single-value-tids {:keys [snapshot] :as db}
   tid modifier compiled-values]
  (if (contains? single-value-tids tid)
    (comp (map #(nth % 1))
          u/by-id-grouper)
    (let [start-value (codec/tid-byte-string ref-tid)]
      (comp (r-sp-v/first-value-filter
             snapshot tid ref-c-hash (bs/size start-value) start-value
             (partial matching-target-value? search-param db modifier
                      compiled-values))
            (map #(nth % 1))
            u/by-id-grouper))))

(def ^:private drop-start-target
  "A transducer dropping the first target of the start resource, at which the
  outer scan starts, because its inner scan starts at the start resource."
  (drop 1))

(defn- postprocessed-target-filter
  "Returns a transducer keeping the resource handles of resources referencing
  a target of type `ref-tid` via the search param with `ref-c-hash` that
  satisfies at least one of `compiled-values` on `search-param` and passes
  `postprocess`, the postprocessing of `search-param`.

  The scan and matcher of some search params find more resources than match.
  Their postprocessing removes the targets that don't match."
  [search-param ref-c-hash ref-tid db modifier compiled-values postprocess]
  (filter
   (fn [resource-handle]
     (some?
      (coll/first
       (coll/eduction
        (comp (p/-matcher search-param db modifier compiled-values)
              postprocess)
        (targets db resource-handle ref-c-hash ref-tid)))))))

(defrecord ChainedSearchParam [search-param ref-search-param ref-c-hash ref-tid
                               single-value-tids code compile-ref-value]
  p/SearchParam
  (-validate-modifier [_ modifier]
    (p/-validate-modifier search-param modifier))

  (-compile-value [_ modifier value]
    (p/-compile-value search-param modifier value))

  (-compile-values [_ modifier values]
    (p/-compile-values search-param modifier values))

  (-estimated-scan-size [_ db tid modifier compiled-value]
    (transduce
     (comp (map compile-ref-value)
           (map #(p/-estimated-scan-size ref-search-param db tid nil %))
           (halt-when ba/anomaly?))
     +
     (ref-resource-handles search-param db ref-tid modifier
                           [compiled-value])))

  (-supports-ordered-index-handles
    [_ db _ modifier compiled-values]
    (-> (ref-resource-handles search-param db ref-tid modifier
                              compiled-values)
        (num-ref-resource-handles-small?)))

  (-ordered-index-handles
    [_ db tid modifier compiled-values]
    (if-some [values (compiled-ref-values search-param db ref-tid
                                          compile-ref-value modifier
                                          compiled-values)]
      (p/-ordered-index-handles ref-search-param db tid nil values)
      (cursor/empty-coll)))

  (-ordered-index-handles
    [_ db tid modifier compiled-values start-id]
    (if-some [values (compiled-ref-values search-param db ref-tid
                                          compile-ref-value modifier
                                          compiled-values)]
      (p/-ordered-index-handles ref-search-param db tid nil values start-id)
      (cursor/empty-coll)))

  (-index-handles [_ db tid modifier compiled-values]
    (coll/eduction
     (comp (inner-entries ref-search-param compile-ref-value db tid)
           (first-target-index-handle-xf search-param ref-c-hash ref-tid
                                         single-value-tids db tid
                                         modifier compiled-values))
     (ref-resource-handles search-param db ref-tid modifier compiled-values)))

  (-index-handles [this db tid modifier compiled-values start-id]
    (if-let [target (some->> (u/existing-resource-handle db tid start-id)
                             (first-target this db modifier compiled-values))]
      (coll/eduction
       (comp cat
             (first-target-index-handle-xf search-param ref-c-hash ref-tid
                                           single-value-tids db tid modifier
                                           compiled-values))
       [(referencing-entries ref-search-param db tid
                             (compile-ref-value target) start-id)
        (coll/eduction
         (comp drop-start-target
               (inner-entries ref-search-param compile-ref-value db tid))
         (ref-resource-handles search-param db ref-tid modifier
                               compiled-values (:id target)))])
      []))

  (-supports-ordered-compartment-index-handles [_ _ _]
    false)

  (-ordered-compartment-index-handles [_ _ _ _ _ _]
    (ba/unsupported))

  (-ordered-compartment-index-handles [_ _ _ _ _ _ _]
    (ba/unsupported))

  (-matcher [_ db modifier values]
    (filter
     (fn [resource-handle]
       (transduce
        (p/-matcher search-param db modifier values)
        (fn ([r] r) ([_ _] (reduced true)))
        nil
        (targets db resource-handle ref-c-hash ref-tid)))))

  (-single-version-id-matcher [_ db tid modifier values]
    (filter
     (fn [single-version-id]
       (transduce
        (p/-single-version-id-matcher search-param db ref-tid modifier values)
        (fn ([r] r) ([_ _] (reduced true)))
        nil
        (single-version-id-targets db tid single-version-id ref-c-hash ref-tid)))))

  (-postprocess-matches [_ db modifier values compiled-values]
    (when-some [postprocess (p/-postprocess-matches search-param db modifier
                                                    values compiled-values)]
      (postprocessed-target-filter search-param ref-c-hash ref-tid db modifier
                                   compiled-values postprocess))))

(defn- compile-ref-search-param-value
  "Compiles the value of the reference of `resource-handle` via
  `ref-search-param`."
  [ref-search-param resource-handle]
  (p/-compile-value ref-search-param nil (reference resource-handle)))

(defn chained-search-param
  "Creates a new chaining search param from the following arguments:

  * search-param     - the second search param in the chain which can be any
                       search param like Condition.code or Patient.gender
  * ref-search-param - the first search param in the chain which has to be a
                       reference search param like Encounter.diagnosis or
                       Observation.subject
  * ref-type         - the type of the resources referenced by the first search
                       param
  * code             - the code like diagnosis:Condition.code or
                       subject:Patient.gender without the modifier of
                       `search-param`
  * modifier         - modifier of `search-param`

  Returns a tuple of the chaining search param and `modifier`."
  [search-param ref-search-param ref-type code modifier]
  [(->ChainedSearchParam search-param ref-search-param
                         (codec/c-hash (:code ref-search-param))
                         (codec/tid ref-type)
                         (:single-value-tids ref-search-param) code
                         #(compile-ref-search-param-value ref-search-param %))
   modifier])
