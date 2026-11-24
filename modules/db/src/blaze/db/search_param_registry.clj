(ns blaze.db.search-param-registry
  (:refer-clojure :exclude [get str])
  (:require
   [blaze.anomaly :as ba :refer [if-ok when-ok]]
   [blaze.coll.core :as coll]
   [blaze.db.impl.codec :as codec]
   [blaze.db.impl.protocols :as p]
   [blaze.db.impl.search-param :as search-param]
   [blaze.db.impl.search-param.chained :as spc]
   [blaze.db.impl.search-param.core :as sc]
   [blaze.db.search-param-registry.spec]
   [blaze.fhir-path :as fhir-path]
   [blaze.fhir.structure-definition-repo :as sdr]
   [blaze.module :as m]
   [blaze.util :refer [conj-vec str]]
   [clojure.java.io :as io]
   [clojure.spec.alpha :as s]
   [clojure.string :as str]
   [cognitect.anomalies :as anom]
   [integrant.core :as ig]
   [jsonista.core :as j]
   [taoensso.timbre :as log])
  (:import
   [com.github.benmanes.caffeine.cache Caffeine LoadingCache]))

(set! *warn-on-reflection* true)

(defn parse
  "Parses the search parameter `param` relative to `type` and returns either a
  tuple of search parameter and modifier or an anomaly in case of errors."
  [search-param-registry type param]
  (p/-parse search-param-registry type param))

(defn value-set-param-code
  "Returns the code of the search parameter `param`, relative to `type`,
  without its modifier if `param` is a token search parameter with the `in`
  modifier, so that its values are URLs of value sets. Returns nil otherwise.
  Chained search parameters are resolved.

  The database doesn't expand value sets. So clauses with such a search
  parameter have to be expanded into plain token clauses, which use the
  returned code, before they are given to the database."
  [search-param-registry type param]
  (if-ok [[{:keys [code] :as search-param} modifier] (parse search-param-registry type param)]
    (when (and (= "in" modifier)
               (nil? (search-param/validate-modifier search-param modifier)))
      code)
    (constantly nil)))

(defn get
  "Returns the search parameter with `code` and `type` or nil if not found."
  [search-param-registry code type]
  (p/-get search-param-registry code type))

(defn get-by-url
  "Returns the search parameter with `url` or nil if not found."
  [search-param-registry url]
  (p/-get-by-url search-param-registry url))

(defn all-types
  "Returns a set of all types with search parameters."
  [search-param-registry]
  (p/-all-types search-param-registry))

(defn list-by-type
  "Returns a seq of search params of `type` in no particular order."
  [search-param-registry type]
  (p/-list-by-type search-param-registry type))

(defn list-by-target-type
  "Returns a seq of search params of type reference which point to
  `target-type`."
  [search-param-registry target-type]
  (p/-list-by-target search-param-registry target-type))

(defn linked-compartments
  "Returns a list of compartments linked to `resource`.

  For example an Observation may be linked to the compartment `[\"Patient\" \"0\"]`
  because its subject points to this patient. Compartments are represented
  through a tuple of `code` and `id`."
  [search-param-registry resource]
  (p/-linked-compartments search-param-registry resource))

(defn compartment-resources
  "Returns a seq of `[type codes]` tuples of resources in compartment of
  `compartment-type` or a list of codes if the optional `type` is given.

  Example:
  * `[\"Observation\" [\"subject\" \"performer\"]]` and others for \"Patient\"
  * `[\"subject\"]` and others for \"Patient\" and \"Observation\""
  ([search-param-registry compartment-type]
   (p/-compartment-resources search-param-registry compartment-type))
  ([search-param-registry compartment-type type]
   (p/-compartment-resources search-param-registry compartment-type type)))

(defn patient-compartment-search-param-codes
  "Returns the search parameter codes for `type` in the patient compartment.

  Will be either `#{\"subject\"}`, `#{\"patient\"}` or
  `#{\"subject\" \"patient\"}`."
  [search-param-registry type]
  (p/-patient-compartment-search-param-codes search-param-registry type))

(deftype MemSearchParamRegistry [url-index index target-index compartment-index
                                 compartment-resource-index
                                 compartment-resource-index-by-type
                                 parse-cache
                                 patient-compartment-search-param-codes-cache]
  p/SearchParamRegistry
  (-parse [_ type s]
    (.get ^LoadingCache parse-cache [type s]))

  (-get [_ code type]
    (or (get-in index [type code])
        (get-in index ["Resource" code])))

  (-get-by-url [_ url]
    (url-index url))

  (-all-types [_]
    (disj (set (keys index)) "Resource"))

  (-list-by-type [_ type]
    (-> (into [] (map val) (index "Resource"))
        (into (map val) (index type))))

  (-list-by-target [_ target]
    (target-index target))

  (-linked-compartments [_ resource]
    (transduce
     (comp
      (map
       (fn [{:keys [def-code search-param]}]
         (when-ok [compartment-ids (search-param/compartment-ids search-param resource)]
           (coll/eduction
            (map (fn [id] [def-code id]))
            compartment-ids))))
      (halt-when ba/anomaly?)
      cat)
     conj
     #{}
     (compartment-index (name (:fhir/type resource)))))

  (-compartment-resources [_ compartment-type]
    (compartment-resource-index compartment-type []))

  (-compartment-resources [_ compartment-type type]
    (get-in compartment-resource-index-by-type [compartment-type type] []))

  (-patient-compartment-search-param-codes [_ type]
    (.get ^LoadingCache patient-compartment-search-param-codes-cache type)))

(defn- read-json-resource [x]
  (with-open [rdr (io/reader x)]
    (j/read-value rdr j/keyword-keys-object-mapper)))

(defn- read-classpath-json-resource
  "Reads the JSON encoded resource with `name` from classpath."
  [name]
  (log/trace (format "Read resource `%s` from class path." name))
  (read-json-resource (io/resource name)))

(defn- read-file-json-resource
  "Reads the JSON encoded resource with `name` from filesystem."
  [name]
  (log/trace (format "Read resource `%s` from filesystem." name))
  (read-json-resource name))

(defn read-standard-entries []
  (into
   []
   (remove
    (comp
     #{"http://hl7.org/fhir/SearchParameter/Bundle-message"
       "http://hl7.org/fhir/SearchParameter/Bundle-composition"}
     :fullUrl))
   (:entry (read-classpath-json-resource "blaze/db/search-parameters.json"))))

(defn- read-built-in-entries []
  (into (read-standard-entries)
        (:entry (read-classpath-json-resource "blaze/db/Bundle-JobSearchParameterBundle.json"))))

(defn- search-param-entry?
  {:arglists '([entry])}
  [{:keys [resource]}]
  (= "SearchParameter" (:resourceType resource)))

(defn- skip-entry-msg [index]
  (format "Skip entry %d of the custom search param bundle, because it isn't a SearchParameter."
          index))

(defn- missing-url-msg [index]
  (format "Entry %d of the custom search param bundle has no URL." index))

(defn- missing-code-msg [index]
  (format "Entry %d of the custom search param bundle has no code." index))

(defn- missing-expression-msg [index]
  (format "Entry %d of the custom search param bundle has no expression." index))

(defn- no-string?
  "Returns true if `x` isn't a string or is blank, so that it counts as no URL,
  code or expression of a SearchParameter."
  [x]
  (or (not (string? x)) (str/blank? x)))

(defn- search-param-entry
  "Returns `entry` of the custom search param bundle at `index` if it has a
  SearchParameter with URL, code and expression and an anomaly if its
  SearchParameter has no URL, code or expression. A URL, code or expression
  that is blank or isn't a string counts as none. Logs a warning and returns
  nil otherwise."
  [index entry]
  (cond
    (not (search-param-entry? entry))
    (do (log/warn (skip-entry-msg index))
        nil)

    (no-string? (-> entry :resource :url))
    (ba/incorrect (missing-url-msg index))

    (no-string? (-> entry :resource :code))
    (ba/incorrect (missing-code-msg index))

    (no-string? (-> entry :resource :expression))
    (ba/incorrect (missing-expression-msg index))

    :else
    entry))

(defn- search-param-entries
  "Returns the `entries` of the custom search param bundle with a
  SearchParameter or an anomaly if one of their SearchParameters has no URL,
  code or expression. Logs a warning for each other entry."
  [entries]
  (into [] (comp (keep-indexed search-param-entry) (halt-when ba/anomaly?))
        entries))

(defn- reserved-code? [code]
  (and code (str/starts-with? code "_")))

(defn- reserved-code-msg [url code]
  (format "The custom search param `%s` has the code `%s` starting with an underscore, which is reserved for built-in search params."
          url code))

(defn- check-custom-codes
  "Returns an anomaly if the code of one of the custom search params of
  `entries` starts with an underscore, nil otherwise."
  [entries]
  (when-let [{:keys [url code]}
             (coll/first (coll/eduction (comp (map :resource)
                                              (filter (comp reserved-code? :code)))
                                        entries))]
    (ba/incorrect (reserved-code-msg url code))))

(defn- search-param-error-msg [url msg]
  (format "The search param `%s` can't be created: %s" url msg))

(defn- index-search-param [context {:keys [url] :as sp}]
  (if-ok [search-param (sc/search-param context sp)]
    (assoc-in context [:index url] search-param)
    #(if (ba/unsupported? %)
       context
       (reduced (update % ::anom/message (partial search-param-error-msg url))))))

(defn- index-compartment-def
  {:arglists '([search-param-index compartment-def])}
  [search-param-index {def-code :code resource-defs :resource}]
  (into
   {}
   (map
    (fn [{res-type :code param-codes :param}]
      [res-type
       (into
        []
        (comp
         (keep #(get-in search-param-index [res-type %]))
         (map
          (fn [search-param]
            {:search-param search-param
             :def-code def-code})))
        param-codes)]))
   resource-defs))

(defn- index-compartment-resources [{def-code :code resource-defs :resource}]
  {def-code
   (into
    []
    (keep
     (fn [{res-type :code param-codes :param}]
       (when param-codes
         [res-type param-codes])))
    resource-defs)})

(defn- index-compartment-resources-by-type [{def-code :code resource-defs :resource}]
  {def-code
   (reduce
    (fn [res {res-type :code param-codes :param}]
      (cond-> res param-codes (assoc res-type param-codes)))
    {}
    resource-defs)})

(def ^:private list-search-param
  {:type "special"
   :name "_list"})

(def ^:private has-search-param
  {:type "special"
   :name "_has"})

(def ^:private near-search-param
  {:type "special"
   :name "near"})

(defn- add-special
  "Add special search params to :index in `context`.

  See: https://www.hl7.org/fhir/search.html#special"
  [context]
  (-> (assoc-in context [:index "Resource" "_list"] (sc/search-param context list-search-param))
      (assoc-in [:index "Resource" "_has"] (sc/search-param context has-search-param))
      (assoc-in [:index "Location" "near"] (sc/search-param context near-search-param))))

(defn- same-url-msg [url]
  (format "The search param `%s` is defined twice." url))

(defn- add-url
  {:arglists '([urls search-param])}
  [urls {:keys [url]}]
  (if (contains? urls url)
    (reduced (ba/conflict (same-url-msg url)))
    (conj urls url)))

(defn- check-urls
  "Returns `entries` or an anomaly if two of their search params have the same
  URL."
  [entries]
  (when-ok [_ (transduce (map :resource) (completing add-url) #{} entries)]
    entries))

(defn- build-url-index* [context filter entries]
  (transduce
   (comp (map :resource)
         filter)
   (completing index-search-param)
   context
   entries))

(def ^:private remove-composite
  (remove (comp #{"composite"} :type)))

(def ^:private filter-composite
  (filter (comp #{"composite"} :type)))

(defn- build-url-index
  "Builds an index from url to search-param.

  Ensures that non-composite search params are built first so that composite
  search params will find their components in the already partially built
  index."
  [context entries]
  (when-ok [non-composite (build-url-index* (assoc context :index {})
                                            remove-composite entries)]
    (build-url-index* non-composite filter-composite entries)))

(defn- base-code-urls
  "Returns a `[base code url]` tuple for each distinct base of `search-param`."
  {:arglists '([search-param])}
  [{:keys [url base code]}]
  (map #(vector % code url) (distinct base)))

(defn- code-conflict
  "Returns the tuple of type and URL of a search param in `urls-by-code` with
  `code` on `base` or, through the base `Resource`, on the same type, or nil if
  there is none.

  For the base `Resource`, a search param with `code` on any type conflicts.
  The one with the smallest type is returned."
  [urls-by-code base code]
  (let [urls (urls-by-code code {})]
    (if (= "Resource" base)
      (first (sort-by key urls))
      (when-let [url (or (urls base) (urls "Resource"))]
        [base url]))))

(defn- same-code-msg [url-1 url-2 code type]
  (format "The search params `%s` and `%s` have the same code `%s` on the type `%s`."
          url-1 url-2 code type))

(defn- add-search-param
  {:arglists '([url-index index-and-urls-by-code base-code-url])}
  [url-index {:keys [index urls-by-code]} [base code url]]
  (if-let [[type other-url] (code-conflict urls-by-code base code)]
    (reduced (ba/conflict (same-code-msg other-url url code type)))
    {:index (assoc-in index [base code] (url-index url))
     :urls-by-code (assoc-in urls-by-code [code base] url)}))

(defn- build-index
  "Builds an index from [type code] to search param.

  Returns an anomaly if two search params have the same code on a type, also
  if one of them has the base `Resource`."
  [url-index entries]
  (when-ok [{:keys [index]}
            (transduce
             (comp (map :resource)
                   (filter (comp url-index :url))
                   (mapcat base-code-urls))
             (completing (partial add-search-param url-index))
             {:index {} :urls-by-code {}}
             entries)]
    index))

(defn- build-target-index [url-index entries]
  (transduce
   (comp
    (map :resource)
    (filter (comp #{"reference"} :type)))
   (completing
    (fn [index {:keys [url target]}]
      (if-let [search-param (clojure.core/get url-index url)]
        (reduce
         (fn [index target]
           (update index target conj-vec search-param))
         index
         target)
        index)))
   {}
   entries))

(defn- search-param-not-found-msg [code type]
  (format "The search-param with code `%s` and type `%s` was not found."
          code type))

(defn- resolve-search-param [index type code]
  (if-let [search-param (or (get-in index [type code])
                            (get-in index ["Resource" code]))]
    search-param
    (ba/not-found (search-param-not-found-msg code type) :http/status 400)))

(defn- reference-type-msg [ref-code s type]
  (format "The search parameter with code `%s` in the chain `%s` must be of type reference but has type `%s`."
          ref-code s type))

(defn- ambiguous-target-type-msg [types s]
  (format "Ambiguous target types `%s` in the chain `%s`. Please use a modifier to constrain the type."
          types s))

(defn- chain-code
  "Returns the code of the chained search param of `ref-segment`, like
  `subject:Patient`, followed by `search-param`, which the remaining segments of
  the chain resolve to. The code leaves out the modifier of the last segment,
  like the code of any other search param."
  [ref-segment search-param]
  (str ref-segment "." (:code search-param)))

(defn- parse-chain
  "Recursively parses a chained search parameter `segments` (already split by
  `.`) starting at `type`. Returns a tuple `[search-param modifier]` or an
  anomaly. `s` is the original chain string used for error messages."
  [index type segments s]
  (let [[code modifier] (str/split (first segments) #":" 2)]
    (if (= 1 (count segments))
      (when-ok [search-param (resolve-search-param index type code)]
        [search-param modifier])
      (when-ok [{:keys [type target] :as ref-search-param} (resolve-search-param index type code)]
        (cond
          (not= "reference" type)
          (ba/incorrect (reference-type-msg code s type))

          (= 1 (count target))
          (when-ok [[search-param modifier] (parse-chain index (first target) (rest segments) s)]
            (spc/chained-search-param search-param ref-search-param (first target)
                                      (chain-code (first segments) search-param)
                                      modifier))

          modifier
          (when-ok [[search-param modifier-2] (parse-chain index modifier (rest segments) s)]
            (spc/chained-search-param search-param ref-search-param modifier
                                      (chain-code (first segments) search-param)
                                      modifier-2))

          :else
          (ba/incorrect (ambiguous-target-type-msg (str/join ", " target) s)))))))

(defn- parse-search-param* [index [type s]]
  (parse-chain index type (str/split s #"\.") s))

(defn- patient-compartment-search-param-codes*
  [index compartment-resource-index-by-type type]
  (when (get-in compartment-resource-index-by-type ["Patient" type])
    (cond
      (nil? (get-in index [type "subject"])) #{"patient"}
      (nil? (get-in index [type "patient"])) #{"subject"}
      :else #{"subject" "patient"})))

(defn expression-type
  "Categorizes the FHIRPath `form` by looking up the unparsed expression of
  each union branch in `expression-types` (the result of
  `sdr/expression-types`). Returns nil when the branches categorize
  differently.

  An expression may be a `|`-separated union of paths (e.g. the `depends-on`
  or `conformance-url` search parameters). All branches must categorize the
  same way for the union to inherit the category."
  [expression-types form]
  (let [kinds (into #{} (map (comp expression-types fhir-path/unparse))
                    (fhir-path/union-branches form))]
    (when (= 1 (count kinds))
      (first kinds))))

(defn- path-type
  "Returns the type symbol the FHIRPath form of a path starts at."
  [[_ type]]
  type)

(def ^:private abstract-type?
  '#{Resource DomainResource})

(defn- single-value-path?
  "Returns true if the elements of `path` have at most one value, looked up in
  `single-value-paths`, and none of their types is in `multi-entry-types`."
  [single-value-paths multi-entry-types path]
  (when-let [types (single-value-paths path)]
    (not-any? multi-entry-types types)))

(defn- single-value-type?
  "Returns true if resources of the type of `paths` have at most one value of
  the elements of `paths`."
  [single-value-path? [_ paths]]
  (and (= 1 (count (distinct paths)))
       (single-value-path? (first paths))))

(defn single-value-types
  "Returns the set of resource types whose resources have at most one value of
  the FHIRPath `form`, looking up the paths of its union branches in
  `single-value-paths` (the result of `sdr/single-value-paths`).

  The values of elements of a type in `multi-entry-types` (optional) count as
  several values, because the search param indexes several entries for each of
  them.

  Returns an empty set if a branch doesn't select the elements of a path or if
  a branch starts at an abstract type."
  ([single-value-paths form]
   (single-value-types single-value-paths form #{}))
  ([single-value-paths form multi-entry-types]
   (let [paths (mapv fhir-path/element-path (fhir-path/union-branches form))]
     (if (or (some nil? paths)
             (some (comp abstract-type? path-type) paths))
       #{}
       (into #{}
             (comp (filter (partial single-value-type?
                                    (partial single-value-path? single-value-paths
                                             multi-entry-types)))
                   (map (comp name key)))
             (group-by path-type paths))))))

(defn- single-value-tids
  "Returns the set of the tids of the resource types `single-value-types`
  returns."
  ([single-value-paths form]
   (into #{} (map codec/tid) (single-value-types single-value-paths form)))
  ([single-value-paths form multi-entry-types]
   (into #{} (map codec/tid)
         (single-value-types single-value-paths form multi-entry-types))))

(defmethod m/pre-init-spec :blaze.db/search-param-registry [_]
  (s/keys :req-un [:blaze.fhir/structure-definition-repo]
          :opt-un [::extra-bundle-file]))

(defmethod ig/init-key :blaze.db/search-param-registry
  [_ {:keys [structure-definition-repo extra-bundle-file]}]
  (log/info
   (cond-> "Init in-memory fixed R4 search parameter registry"
     extra-bundle-file
     (str " including extra search parameters from file: " extra-bundle-file)))
  (let [patient-compartment (read-classpath-json-resource "blaze/db/compartment/patient.json")
        expression-types (sdr/expression-types structure-definition-repo)
        single-value-paths (sdr/single-value-paths structure-definition-repo)
        context {:expression-type (partial expression-type expression-types)
                 :single-value-tids (partial single-value-tids single-value-paths)}]
    (if-ok [custom-entries (some-> extra-bundle-file read-file-json-resource
                                   :entry search-param-entries)
            entries (check-urls (into (read-built-in-entries) custom-entries))
            _ (check-custom-codes custom-entries)
            {url-index :index} (build-url-index context entries)
            index (build-index url-index entries)]
      (let [{:keys [index]} (add-special (assoc context :index index))
            index-compartment-resources-by-type (index-compartment-resources-by-type patient-compartment)]
        (->MemSearchParamRegistry
         url-index
         index
         (build-target-index url-index entries)
         (index-compartment-def index patient-compartment)
         (index-compartment-resources patient-compartment)
         index-compartment-resources-by-type
         (-> (Caffeine/newBuilder)
             (.maximumSize 1000)
             (.build (partial parse-search-param* index)))
         (-> (Caffeine/newBuilder)
             (.maximumSize 1000)
             (.build (partial patient-compartment-search-param-codes*
                              index index-compartment-resources-by-type)))))
      ba/throw-anom)))
