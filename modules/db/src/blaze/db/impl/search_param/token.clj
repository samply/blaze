(ns blaze.db.impl.search-param.token
  (:refer-clojure :exclude [str])
  (:require
   [blaze.anomaly :as ba :refer [when-ok]]
   [blaze.coll.core :as coll]
   [blaze.db.api :as d]
   [blaze.db.impl.codec :as codec]
   [blaze.db.impl.index.compartment.search-param-value-resource :as c-sp-vr]
   [blaze.db.impl.index.index-handle :as ih]
   [blaze.db.impl.index.resource-as-of :as rao]
   [blaze.db.impl.index.resource-search-param-value :as r-sp-v]
   [blaze.db.impl.index.search-param-value-resource :as sp-vr]
   [blaze.db.impl.protocols :as p]
   [blaze.db.impl.search-param.core :as sc]
   [blaze.db.impl.search-param.util :as u]
   [blaze.fhir-path :as fhir-path]
   [blaze.fhir.spec.references :as fsr]
   [blaze.fhir.spec.type.system :as system]
   [blaze.util :refer [str]]
   [clojure.string :as str]
   [clojure.walk :as walk]
   [taoensso.timbre :as log]))

(set! *warn-on-reflection* true)

(defmulti index-entries
  "Returns index entries for `value` from a resource.

  Index entries are `[modifier value include-in-compartments?]` triples."
  {:arglists '([url value])}
  (fn [_ value] (or (:fhir/type value) (system/type value))))

(defmethod index-entries :fhir/id
  [_ id]
  (when-let [value (:value id)]
    [[nil (codec/v-hash value)]]))

(defmethod index-entries :fhir/string
  [_ s]
  (when-let [value (:value s)]
    [[nil (codec/v-hash value)]]))

(defmethod index-entries :fhir/uri
  [_ uri]
  (when-let [value (:value uri)]
    [[nil (codec/v-hash value)]]))

(defmethod index-entries :fhir/url
  [_ url]
  (when-let [value (:value url)]
    [[nil (codec/v-hash value)]]))

(defmethod index-entries :fhir/boolean
  [_ boolean]
  (when-some [value (:value boolean)]
    [[nil (codec/v-hash (str value))]]))

(defmethod index-entries :system/boolean
  [_ value]
  [[nil (codec/v-hash (str value))]])

(defmethod index-entries :fhir/canonical
  [_ canonical]
  (when-let [value (:value canonical)]
    (let [[url version-parts] (u/canonical-parts value)]
      (into
       [[nil (codec/v-hash value)]
        ["below" (codec/v-hash url)]]
       (map
        (fn [version-part]
          ["below" (codec/v-hash (str url "|" version-part))]))
       version-parts))))

(defmethod index-entries :fhir/code
  [_ code]
  ;; TODO: system
  (when-let [value (:value code)]
    [[nil (codec/v-hash value) true]]))

(defn token-coding-entries [{{code :value} :code {system :value} :system}]
  (cond-> []
    code
    (conj [nil (codec/v-hash code)])
    system
    (conj [nil (codec/v-hash (str system "|"))])
    (and code system)
    (conj [nil (codec/v-hash (str system "|" code)) true])
    (and code (nil? system))
    (conj [nil (codec/v-hash (str "|" code))])))

(defmethod index-entries :fhir/Coding
  [_ coding]
  (token-coding-entries coding))

(defmethod index-entries :fhir/CodeableConcept
  [_ {:keys [coding]}]
  (coll/eduction (mapcat token-coding-entries) coding))

(defn- identifier-entries
  [modifier {{:keys [value]} :value {system :value} :system}]
  (cond-> []
    value
    (conj [modifier (codec/v-hash value)])
    system
    (conj [modifier (codec/v-hash (str system "|"))])
    (and value system)
    (conj [modifier (codec/v-hash (str system "|" value))])
    (and value (nil? system))
    (conj [modifier (codec/v-hash (str "|" value))])))

(defmethod index-entries :fhir/Identifier
  [_ identifier]
  (identifier-entries nil identifier))

(defn- literal-reference-entries [reference]
  (when-let [value (:value reference)]
    (if-let [[type id] (fsr/split-literal-ref value)]
      [[nil (codec/v-hash id)]
       [nil (codec/v-hash (str type "/" id))]
       [nil (codec/tid-id (codec/tid type) id)]]
      [[nil (codec/v-hash value)]])))

(defmethod index-entries :fhir/Reference
  [_ {:keys [reference identifier]}]
  (coll/eduction
   cat
   (cond-> []
     reference
     (conj (literal-reference-entries reference))
     identifier
     (conj (identifier-entries "identifier" identifier)))))

(defmethod index-entries :fhir/ContactPoint
  [_ {:keys [value]}]
  (when-let [value (:value value)]
    [[nil (codec/v-hash value)]]))

(defmethod index-entries :default
  [url value]
  (log/warn (u/format-skip-indexing-msg value url "token")))

(defn- type-modifier?
  "Returns true if `modifier` is a type modifier, which is one of the `target`
  types of a reference search param."
  [target modifier]
  (boolean (some #{modifier} target)))

(defn- index-modifier
  "Returns the modifier of the index entries that a clause with `modifier`
  looks up on a search param with `expression-type` and `target` types, or nil
  if it looks up the index entries without modifier.

  Type modifiers have no index entries of their own, because their type is part
  of the compiled value. The `below` modifier of `:canonical-url` search params (e.g.
  `ValueSet.url`) probes the plain unversioned index entries. Other modifiers,
  like `identifier` or the `below` modifier of `:canonical` search params
  (combined `url|version` string params like `depends-on`), have index entries
  of their own."
  [expression-type target modifier]
  (when-not (or (type-modifier? target modifier)
                (and (= :canonical-url expression-type) (= "below" modifier)))
    modifier))

(defn- modifier-c-hash-fn
  "Returns a function of a modifier returning the c-hash of the index entries
  that a clause with that modifier looks up on the search param with `code`,
  `c-hash`, `expression-type` and `target` types."
  [code c-hash expression-type target]
  (fn [modifier]
    (if-let [modifier (index-modifier expression-type target modifier)]
      (codec/c-hash (str code ":" modifier))
      c-hash)))

(defn index-handles
  "Returns a reducible collection of index handles that have `compiled-value`,
  ordered by id, starting at the version of the resource of type `tid` with
  `start-id` and `start-hash` (optional)."
  ([{:keys [snapshot]} c-hash tid compiled-value]
   (sp-vr/index-handles-full-value snapshot c-hash tid compiled-value))
  ([{:keys [snapshot]} c-hash tid compiled-value start-id start-hash]
   (sp-vr/index-handles-full-value snapshot c-hash tid compiled-value start-id
                                   start-hash)))

(defn ordered-index-handles
  "Returns a reducible collection of the union of the index handles
  `index-handles` returns for each of `compiled-values`, ordered by id, starting
  at the current version of the resource of type `tid` with `start-id`
  (optional).

  With several `compiled-values`, scans only the ones the function
  `present-values` returns, because a RocksDB iterator is opened for each scan
  and large value sets have mostly values without index entries. The function
  `present-values` gets the compiled values and, with a start id, the start id.

  The function `index-handles` gets a compiled value and, with a start id, the
  start id and the hash of the current version of the start resource. The start
  resource is looked up once for all `compiled-values`. Returns nothing if it
  doesn't exist."
  ([present-values index-handles compiled-values]
   (if (= 1 (count compiled-values))
     (index-handles (first compiled-values))
     (u/present-values-union-index-handles #(present-values compiled-values)
                                           index-handles)))
  ([db tid present-values index-handles compiled-values start-id]
   (if-let [{:keys [hash]} (u/existing-resource-handle db tid start-id)]
     (ordered-index-handles #(present-values % start-id)
                            #(index-handles % start-id hash) compiled-values)
     [])))

(defn- has-system? [value]
  (let [idx (str/index-of value "|")]
    (and idx (< 0 idx (count value)))))

(def ^:private fhir-uri-modifier
  #{"above" "below" "missing"})

(def ^:private fhir-token-modifier
  #{"above" "below" "code-text" "in" "missing" "not" "not-in" "text" "text-advanced"})

(def ^:private fhir-reference-modifier
  #{"above" "below" "code-text" "contains" "identifier" "missing" "not-in" "text" "text-advanced"})

(defn- in-modifier-anom
  "Returns the anomaly of the unsupported `in` modifier on the search param
  with `code`.

  The database doesn't expand value sets, because the outcome of an expansion
  can change over time. So the caller has to expand them into plain token
  clauses before. The modifier passes `-validate-modifier` and is rejected when
  its values are compiled instead, so that lenient query compilation, which
  drops clauses with invalid modifiers, doesn't drop clauses with value sets
  that weren't expanded."
  [code]
  (u/unsupported-modifier-anom code "in"))

(defn- version-prefix-match?
  "Returns true if the `wanted` version matches the `stored` version either
  exactly or as a dotted version prefix.

  Implements the FHIR R4 `:below` version-prefix rule (§3.1.1.4.13): a search
  version like `1` or `1.2` matches stored versions `1.0.0`, `1.2.3` etc., while
  `1.2.3` matches only `1.2.3`. The trailing `.` guard prevents `1` from
  matching `10.0`."
  [wanted stored]
  (or (= wanted stored) (str/starts-with? stored (str wanted "."))))

(def ^:private noop-resolver
  (reify fhir-path/Resolver (-resolve [_ _])))

(defn- parse-canonical-value
  "Splits a raw canonical search `value` into an `[url version]` pair, with
  `version` nil when `value` carries no `|version` suffix."
  [value]
  (if-let [idx (str/index-of value "|")]
    [(subs value 0 idx) (subs value (inc idx))]
    [value nil]))

(defn- version-matches?
  "Tests a `stored` version against a `wanted` version, using exact equality
  for the `nil` (default) modifier and dotted version-prefix matching (FHIR
  R4 §3.1.1.4.13) for the `below` modifier."
  [modifier wanted stored]
  (if (= "below" modifier)
    (version-prefix-match? wanted stored)
    (= wanted stored)))

(defn- matches-canonical-value?
  "Returns true if the resource behind `resource-handle` has a stored
  `.url`/`.version` pair (per `expression`/`version-expression`) matching one
  of the `wanted` `[url version]` pairs, honoring `modifier`.

  A `nil` version in a wanted pair matches any stored version. A non-nil
  wanted version only matches if the resource has a stored version, tested
  via `version-matches?`.

  Pulls the resource via `db`. Used to post-filter the candidates of a
  versioned canonical url search, since versions are not held in the index."
  [db expression version-expression modifier wanted resource-handle]
  (let [resource @(d/pull db resource-handle)
        urls (keep :value (fhir-path/eval noop-resolver expression resource))
        stored-versions (delay (keep :value (fhir-path/eval noop-resolver version-expression resource)))]
    (some
     (fn [[wanted-url wanted-version]]
       (and (some #(= wanted-url %) urls)
            (or (nil? wanted-version)
                (some #(version-matches? modifier wanted-version %) @stored-versions))))
     wanted)))

(defn- type-modifier-value-anom [value type]
  (ba/incorrect
   (format "The value `%s` is neither an id nor a reference of the type `%s` of the modifier."
           value type)))

(defn- type-modifier-id
  "Returns the id of the reference `value` of a clause with the type modifier
  `type`, or nil if `value` is neither a bare id nor a literal reference of
  `type`."
  [type value]
  (if-let [[ref-type id] (fsr/split-literal-ref value)]
    (when (= type ref-type)
      id)
    (when (codec/valid-id? value)
      value)))

(defn- compile-type-modifier-value
  "Compiles the reference `value` of a clause with the type modifier `type` to
  `type` and its id.

  Returns an anomaly if `value` is neither a bare id nor a literal reference of
  `type`. In particular, absolute and versioned references aren't supported."
  [type value]
  (if-let [id (type-modifier-id type value)]
    (codec/tid-id (codec/tid type) id)
    (type-modifier-value-anom value type)))

(defn- compile-reference-value
  "Compiles the reference `value` of a clause with `modifier` on a reference
  search param with `target` types.

  With a type modifier, see `compile-type-modifier-value`. Otherwise, a literal
  reference compiles to its type and id, and a bare id on a search param with a
  single target type compiles to that type and the id. Any other value, like a
  bare id on a search param with several target types or an absolute
  reference, compiles to the value alone, which for a bare id matches
  references to resources of any type."
  [target modifier value]
  (if (type-modifier? target modifier)
    (compile-type-modifier-value modifier value)
    (if-let [[type id] (fsr/split-literal-ref value)]
      (codec/tid-id (codec/tid type) id)
      (if (and (= 1 (count target)) (codec/valid-id? value))
        (codec/tid-id (codec/tid (first target)) value)
        (codec/v-hash value)))))

(defrecord SearchParamToken [name url type base code target c-hash expression
                             expression-type version-expression
                             single-value-tids modifier-c-hash]
  p/SearchParam
  (-validate-modifier [_ modifier]
    (condp = type
      "uri"
      (when-not (and (#{:canonical :canonical-url} expression-type) (#{"below"} modifier))
        (some->> modifier (u/modifier-anom fhir-uri-modifier code)))
      "token"
      (when-not (#{"in"} modifier)
        (some->> modifier (u/modifier-anom fhir-token-modifier code)))
      ; else / "reference"
      (when-not (or (= "identifier" modifier) (type-modifier? target modifier))
        (some->> modifier (u/modifier-anom fhir-reference-modifier code)))))

  (-compile-value [_ modifier value]
    (cond
      (= "reference" type)
      (compile-reference-value target modifier value)
      (= "in" modifier)
      (in-modifier-anom code)
      (= :canonical-url expression-type)
      (codec/v-hash (if-let [idx (str/index-of value "|")] (subs value 0 idx) value))
      :else
      (codec/v-hash value)))

  (-estimated-scan-size [_ db tid modifier compiled-value]
    (sp-vr/estimated-scan-size (:kv-store db) (modifier-c-hash modifier)
                               tid compiled-value))

  (-supports-ordered-index-handles [_ _ _ _ _]
    true)

  (-ordered-index-handles [_ db tid modifier compiled-values]
    (ordered-index-handles
     (partial sp-vr/present-values (:snapshot db) (modifier-c-hash modifier) tid)
     (partial index-handles db (modifier-c-hash modifier) tid)
     compiled-values))

  (-ordered-index-handles [_ db tid modifier compiled-values start-id]
    (ordered-index-handles
     db tid
     (partial sp-vr/present-values (:snapshot db) (modifier-c-hash modifier) tid)
     (partial index-handles db (modifier-c-hash modifier) tid)
     compiled-values start-id))

  (-index-handles [search-param db tid modifier compiled-values]
    (p/-ordered-index-handles search-param db tid modifier compiled-values))

  (-index-handles [search-param db tid modifier compiled-values start-id]
    (p/-ordered-index-handles search-param db tid modifier compiled-values
                              start-id))

  (-supports-ordered-compartment-index-handles [_ _ values]
   ;; the CompartmentSearchParamValueResource index only contains values with
   ;; or values of type :fhir/code
    (or (= :code expression-type) (every? has-system? values)))

  (-ordered-compartment-index-handles [_ db compartment tid _ compiled-values]
    (ordered-index-handles
     (partial c-sp-vr/present-values (:snapshot db) compartment c-hash tid)
     (partial c-sp-vr/index-handles (:snapshot db) compartment c-hash tid)
     compiled-values))

  (-ordered-compartment-index-handles [_ db compartment tid _ compiled-values start-id]
    (ordered-index-handles
     db tid
     (partial c-sp-vr/present-values (:snapshot db) compartment c-hash tid)
     (partial c-sp-vr/index-handles (:snapshot db) compartment c-hash tid)
     compiled-values start-id))

  (-matcher [_ db modifier compiled-values]
    (r-sp-v/value-equals-filter
     (:snapshot db) (modifier-c-hash modifier)
     compiled-values))

  (-single-version-id-matcher [_ db tid modifier compiled-values]
    (r-sp-v/single-version-id-value-equals-filter
     (:snapshot db) tid (modifier-c-hash modifier)
     compiled-values))

  (-postprocess-matches [_ db modifier values _]
    (when (and (= :canonical-url expression-type) (some #(str/includes? % "|") values))
      (let [wanted (into #{} (map parse-canonical-value) values)]
        (filter (partial matches-canonical-value? db expression
                         version-expression modifier wanted)))))

  (-compartment-ids [_ resolver resource]
    (when-ok [values (fhir-path/eval resolver expression resource)]
      (coll/eduction
       (keep
        (fn [value]
          (when (identical? :fhir/Reference (:fhir/type value))
            (when-let [reference (:value (:reference value))]
              (when-let [[type id] (fsr/split-literal-ref reference)]
                (when (= "Patient" type)
                  id))))))
       values)))

  (-index-values [search-param resolver resource]
    (when-ok [url-values (fhir-path/eval resolver expression resource)]
      (coll/eduction (p/-index-value-compiler search-param) url-values)))

  (-index-value-compiler [_]
    (mapcat (partial index-entries url))))

(defn- identifier-values [{{:keys [value]} :value {system :value} :system}]
  (cond-> []
    value
    (conj value)
    system
    (conj (str system "|"))
    (and value system)
    (conj (str system "|" value))
    (and value (nil? system))
    (conj (str "|" value))))

(defn- matches-identifier-values? [db expression value-set resource-handle]
  (let [resource @(d/pull db resource-handle)
        values (fhir-path/eval noop-resolver expression resource)]
    (assert (not (ba/anomaly? values)))
    (some value-set (mapcat identifier-values values))))

(defrecord SearchParamTokenIdentifier [name url type base code target c-hash expression
                                       modifier-c-hash]
  p/SearchParam
  (-validate-modifier [_ modifier]
    (some->> modifier (u/modifier-anom #{"of-type"} code)))

  (-compile-value [_ _ value]
    (codec/v-hash value))

  (-estimated-scan-size [_ _ _ _ _]
    1)

  (-supports-ordered-index-handles [_ _ _ _ _]
    true)

  (-ordered-index-handles [_ db tid modifier compiled-values]
    (ordered-index-handles
     (partial sp-vr/present-values (:snapshot db) (modifier-c-hash modifier) tid)
     (partial index-handles db (modifier-c-hash modifier) tid)
     compiled-values))

  (-ordered-index-handles [_ db tid modifier compiled-values start-id]
    (ordered-index-handles
     db tid
     (partial sp-vr/present-values (:snapshot db) (modifier-c-hash modifier) tid)
     (partial index-handles db (modifier-c-hash modifier) tid)
     compiled-values start-id))

  (-index-handles [search-param db tid modifier compiled-values]
    (p/-ordered-index-handles search-param db tid modifier compiled-values))

  (-index-handles [search-param db tid modifier compiled-values start-id]
    (p/-ordered-index-handles search-param db tid modifier compiled-values
                              start-id))

  (-supports-ordered-compartment-index-handles [_ _ _]
    false)

  (-ordered-compartment-index-handles [_ _ _ _ _ _]
    (ba/unsupported))

  (-ordered-compartment-index-handles [_ _ _ _ _ _ _]
    (ba/unsupported))

  (-matcher [_ db modifier compiled-values]
    (r-sp-v/value-equals-filter
     (:snapshot db) (modifier-c-hash modifier)
     compiled-values))

  (-single-version-id-matcher [_ db tid modifier compiled-values]
    (r-sp-v/single-version-id-value-equals-filter
     (:snapshot db) tid (modifier-c-hash modifier)
     compiled-values))

  (-postprocess-matches [_ db _ values _]
    (filter (partial matches-identifier-values? db expression (set values))))

  (-compartment-ids [_ _ _])

  (-index-values [search-param resolver resource]
    (when-ok [values (fhir-path/eval resolver expression resource)]
      (coll/eduction (p/-index-value-compiler search-param) values)))

  (-index-value-compiler [_]
    (mapcat (partial index-entries url))))

(defn- id-index-handles
  "Returns a reducible collection of the index handle of the resource with `id`
  if it exists and its id isn't less than `start-id` (optional)."
  ([db tid id]
   (or (some-> (u/existing-resource-handle db tid id)
               (ih/from-resource-handle)
               (vector))
       []))
  ([db tid id start-id]
   (if (<= (compare start-id id) 0)
     (id-index-handles db tid id)
     [])))

(defrecord SearchParamId [name type code]
  p/SearchParam
  (-validate-modifier [_ modifier]
    (some->> modifier (u/unknown-modifier-anom code)))

  (-compile-value [_ _ value]
    (u/compile-id value))

  (-estimated-scan-size [_ _ _ _ _]
    1)

  (-supports-ordered-index-handles [_ _ _ _ _]
    true)

  (-ordered-index-handles
    [search-param db tid modifier compiled-values]
    (if (= 1 (count compiled-values))
      (p/-index-handles search-param db tid modifier compiled-values)
      (let [index-handles #(p/-index-handles search-param db tid modifier [%])]
        (coll/eduction (mapcat index-handles) (sort compiled-values)))))

  (-ordered-index-handles
    [search-param db tid modifier compiled-values start-id]
    (let [compiled-values (drop-while #(not= start-id %) (sort compiled-values))
          index-handles #(p/-index-handles search-param db tid modifier [%])]
      (condp = (count compiled-values)
        0 []
        1 (index-handles (first compiled-values))
        (coll/eduction (mapcat index-handles) compiled-values))))

  (-index-handles [_ db tid _ compiled-values]
    (u/per-value-index-handles (partial id-index-handles db tid) compiled-values))

  (-index-handles [_ db tid _ compiled-values start-id]
    (u/per-value-index-handles db tid (partial id-index-handles db tid)
                               compiled-values start-id))

  (-sorted-index-handles [_ db tid _]
    (coll/eduction
     (map ih/from-resource-handle)
     (rao/type-list db tid)))

  (-sorted-index-handles [_ db tid _ start-id]
    (coll/eduction
     (map ih/from-resource-handle)
     (rao/type-list db tid start-id)))

  (-supports-ordered-compartment-index-handles [_ _ _]
    false)

  (-ordered-compartment-index-handles [_ _ _ _ _ _]
    (ba/unsupported))

  (-ordered-compartment-index-handles [_ _ _ _ _ _ _]
    (ba/unsupported))

  (-matcher [_ _ _ compiled-values]
    (let [ids (set compiled-values)
          pred (comp ids :id)]
      (filter pred)))

  (-postprocess-matches [_ _ _ _ _])

  (-index-values [_ _ _]))

(defn- fix-expr
  "https://github.com/samply/blaze/issues/366"
  [url expression]
  (case url
    "http://hl7.org/fhir/SearchParameter/Observation-component-value-concept"
    "Observation.component.value.ofType(CodeableConcept)"
    "http://hl7.org/fhir/SearchParameter/Observation-combo-value-concept"
    "(Observation.value as CodeableConcept) | Observation.component.value.ofType(CodeableConcept)"
    expression))

(defmethod sc/search-param "token"
  [{:keys [expression-type]}
   {:keys [name url type base code target expression]}]
  (if (= "_id" code)
    (->SearchParamId "_id" "id" "_id")
    (if expression
      (when-ok [form (fhir-path/parse (fix-expr url expression))
                expression (fhir-path/compile form)]
        (let [c-hash (codec/c-hash code)]
          (if (= "identifier" code)
            (->SearchParamTokenIdentifier name url type base code target c-hash
                                          expression
                                          (modifier-c-hash-fn code c-hash nil
                                                              target))
            (let [expression-type (expression-type form)]
              (->SearchParamToken name url type base code target c-hash
                                  expression expression-type nil #{}
                                  (modifier-c-hash-fn code c-hash
                                                      expression-type
                                                      target))))))
      (ba/unsupported (u/missing-expression-msg url)))))

(defmethod sc/search-param "reference"
  [{:keys [single-value-tids]} {:keys [name url type base code target expression]}]
  (if expression
    (when-ok [form (fhir-path/parse expression)
              expression (fhir-path/compile form)]
      (let [c-hash (codec/c-hash code)]
        (->SearchParamToken name url type base code target c-hash expression
                            nil nil (single-value-tids form)
                            (modifier-c-hash-fn code c-hash nil target))))
    (ba/unsupported (u/missing-expression-msg url))))

(defn- url->version-expression
  "Derives a compiled FHIRPath version expression from the canonical-URL
  `form` by replacing its `url` members with `version`.

  Example: CapabilityStatement.url | ValueSet.url
        -> CapabilityStatement.version | ValueSet.version"
  [form]
  (fhir-path/compile (walk/postwalk-replace {:url :version} form)))

(defmethod sc/search-param "uri"
  [{:keys [expression-type]}
   {:keys [name url type base code target expression]}]
  (if expression
    (when-ok [form (fhir-path/parse expression)
              compiled-expression (fhir-path/compile form)]
      (let [expr-type (expression-type form)
            c-hash (codec/c-hash code)]
        (when-ok [version-expression (when (= :canonical-url expr-type)
                                       (url->version-expression form))]
          (->SearchParamToken name url type base code target c-hash
                              compiled-expression expr-type version-expression
                              #{} (modifier-c-hash-fn code c-hash expr-type
                                                      target)))))
    (ba/unsupported (u/missing-expression-msg url))))
