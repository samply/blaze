(ns blaze.elm.compiler.queries
  "10. Queries

  Section numbers are according to
  https://cql.hl7.org/04-logicalspecification.html."
  (:refer-clojure :exclude [comparator sort-by str])
  (:require
   [blaze.anomaly :as ba :refer [if-ok throw-anom]]
   [blaze.coll.core :as coll]
   [blaze.db.api :as d]
   [blaze.elm.compiler.core :as core]
   [blaze.elm.compiler.macros :refer [reify-expr]]
   [blaze.elm.protocols :as p]
   [blaze.elm.resource :as cr]
   [blaze.fhir.spec]
   [blaze.util :refer [cond-else str]]
   [cognitect.anomalies :as anom]
   [taoensso.timbre :as log])
  (:import
   [java.util Comparator]))

(set! *warn-on-reflection* true)

(defprotocol XformFactory
  (-create [_ context resource scope]
    "Creates a xform which filters and/or shapes query sources.")
  (-resolve-refs [_ expression-defs])
  (-form [_]))

(defn- where-xform-factory [alias expr]
  (reify XformFactory
    (-create [_ context resource scope]
      (filter #(core/-eval expr context resource (assoc scope alias %))))
    (-resolve-refs [_ expression-defs]
      (where-xform-factory alias (core/-resolve-refs expr expression-defs)))
    (-form [_]
      `(~'filter (~'fn [~(core/identifier-form alias)] ~(core/-form expr))))))

(defn- where-search-param-xform-factory [matcher]
  (reify XformFactory
    (-create [_ {:keys [db]} _ _]
     ;; TODO: give the matcher the cr/handle function
      (comp (map cr/handle)
            (d/matcher-transducer db matcher)
            (cr/resource-mapper db)))
    (-resolve-refs [this _]
      this)
    (-form [_]
      `(~'matcher ~(d/matcher-clauses matcher)))))

(defn- return-xform-factory [alias expr]
  (reify XformFactory
    (-create [_ context resource scope]
      (map #(core/-eval expr context resource (assoc scope alias %))))
    (-resolve-refs [_ expression-defs]
      (return-xform-factory alias (core/-resolve-refs expr expression-defs)))
    (-form [_]
      `(~'map (~'fn [~(core/identifier-form alias)] ~(core/-form expr))))))

(defn- distinct-xform-factory []
  (reify XformFactory
    (-create [_ _ _ _]
      (distinct))
    (-resolve-refs [this _]
      this)
    (-form [_]
      'distinct)))

(defn- composed-xform-factory [factories]
  (reify XformFactory
    (-create [_ context resource scope]
      (transduce (map #(-create % context resource scope)) comp factories))
    (-resolve-refs [_ expression-defs]
      (composed-xform-factory (mapv #(-resolve-refs % expression-defs) factories)))
    (-form [_]
      `(~'comp ~@(map -form factories)))))

(defn- retrieve-data-type
  "Returns the data type of the `source` form, if it is a retrieve without
  clauses of the Unfiltered or Patient context, or nil otherwise."
  [source]
  (when (seq? source)
    (let [[name & args] source]
      (condp = name
        'retrieve
        (when (= 1 (count args))
          (first args))
        'retrieve-related
        (when (and (= ["Patient" '(context-resource)] (take 2 args))
                   (= 3 (count args)))
          (nth args 2))
        nil))))

(defn- medication-source-type [source]
  (#{"MedicationAdministration" "MedicationStatement"}
   (retrieve-data-type source)))

(defn- contains-medication-refs [scope lhs rhs]
  (when (and (every? string? lhs)
             (= (list 'call "ToString" (list :reference (list :medication scope))) rhs))
    lhs))

(defn- filter-medication-refs [[_ [scope] [name & args]]]
  (when (= 'contains name)
    (apply contains-medication-refs scope args)))

(defn- where-medication-refs [[name arg]]
  (when (= 'filter name)
    (filter-medication-refs arg)))

(defn- compile-medication-matcher [node-or-db source-type medication-refs]
  (d/compile-type-matcher node-or-db source-type [(into ["medication"] medication-refs)]))

(defn- eduction-expr [xform-factory source]
  (reify-expr core/Expression
    (-resolve-refs [_ expression-defs]
      (eduction-expr (-resolve-refs xform-factory expression-defs)
                     (core/-resolve-refs source expression-defs)))
    (-optimize [expr db]
      (let [source (core/-optimize source db)]
        (if (= [] source)
          []
          (if-let [source-type (medication-source-type (core/-form source))]
            (if-let [medication-refs (where-medication-refs (-form xform-factory))]
              (if (empty? medication-refs)
                []
                (if-ok [matcher (compile-medication-matcher db source-type medication-refs)]
                  (eduction-expr (where-search-param-xform-factory matcher) source)
                  (fn [{::anom/keys [message]}]
                    (log/warn "Error while trying to optimize a query expression:" message)
                    expr)))
              expr)
            expr))))
    (-eval [_ context resource scope]
      (coll/eduction
       (-create xform-factory context resource scope)
       (core/-eval source context resource scope)))
    (-form [_]
      `(~'eduction-query ~(-form xform-factory) ~(core/-form source)))))

(defn- into-vector-expr [xform-factory source]
  (reify-expr core/Expression
    (-resolve-refs [_ expression-defs]
      (into-vector-expr (-resolve-refs xform-factory expression-defs)
                        (core/-resolve-refs source expression-defs)))
    (-eval [_ context resource scope]
      (into
       []
       (-create xform-factory context resource scope)
       (core/-eval source context resource scope)))
    (-form [_]
      `(~'vector-query ~(-form xform-factory) ~(core/-form source)))))

(deftype AscComparator []
  Comparator
  (compare [_ x y]
    (cond-else
      (p/less x y) -1
      (p/greater x y) 1
      (and (nil? x) (some? y)) -1
      (and (nil? y) (some? x)) 1
      0)))

(def asc-comparator (->AscComparator))

(deftype DescComparator []
  Comparator
  (compare [_ x y]
    (cond-else
      (p/less x y) 1
      (p/greater x y) -1
      (and (nil? x) (some? y)) 1
      (and (nil? y) (some? x)) -1
      0)))

(def ^:private desc-comparator (->DescComparator))

(defn comparator [direction]
  (if (#{"desc" "descending"} direction) desc-comparator asc-comparator))

(defn sort-by [f direction coll]
  (clojure.core/sort-by f (comparator direction) coll))

(defn- sort-by-item-form [{:keys [direction expression]}]
  (if expression
    [(symbol direction) (core/-form expression)]
    (symbol direction)))

(defn- xform-sort-expr [xform-factory source sort-by-item]
  (reify-expr core/Expression
    (-resolve-refs [_ expression-defs]
      (xform-sort-expr (-resolve-refs xform-factory expression-defs)
                       (core/-resolve-refs source expression-defs)
                       (cond-> sort-by-item
                         (:expression sort-by-item)
                         (update :expression core/-resolve-refs expression-defs))))
    (-eval [_ context resource scope]
     ;; TODO: build a comparator of all sort by items
      (->> (into
            []
            (-create xform-factory context resource scope)
            (core/-eval source context resource scope))
           (sort-by
            (if-let [expr (:expression sort-by-item)]
              (partial core/-eval expr context resource)
              identity)
            (:direction sort-by-item))
           (vec)))
    (-form [_]
      `(~'sorted-vector-query ~(-form xform-factory) ~(core/-form source)
                              ~(sort-by-item-form sort-by-item)))))

;; 10.1. Query
(defn- fn-form
  "Returns the form of an anonymous function of the identifier with `name`
  returning `body`."
  [name body]
  (list 'fn [(core/identifier-form name)] body))

(defn- parse-relationship-clause
  "We use the terms `lhs` and `rhs` for left-hand-side and right-hand-side of
  the semi-join here."
  {:arglists '([context lhs-alias clause])}
  [context lhs-alias {:keys [type] rhs-alias :alias rhs :expression such-that :suchThat}]
  (list 'filter
        (fn-form lhs-alias
                 (list (if (= "With" type) 'exists 'not-exists)
                       (fn-form rhs-alias (core/parse* context such-that))
                       (core/parse* context rhs)))))

(defn- parse-sort-by-item [context {:keys [direction expression]}]
  (if expression
    [(symbol direction) (core/parse* context expression)]
    (symbol direction)))

(defn- xform-form
  "Returns the transducer form of the `factory-forms` of the where clause, the
  relationships and the return clause, or nil if there is none."
  [factory-forms]
  (case (count factory-forms)
    0 nil
    1 (first factory-forms)
    (apply list 'comp factory-forms)))

(defn- unsupported-sources-anom [sources]
  (ba/unsupported (str "Unsupported number of " (count sources) " sources in query.")))

(defmethod core/parse* :elm.compiler.type/query
  [{:keys [optimizations] :as context}
   {sources :source
    relationships :relationship
    :keys [where]
    {return :expression :keys [distinct] :or {distinct true}} :return
    {sort-by-items :by} :sort}]
  (if (= 1 (count sources))
    (let [{:keys [expression alias]} (first sources)
          context (dissoc context :optimizations)
          source (core/parse* context expression)
          relationships (mapv (partial parse-relationship-clause context alias) relationships)
          where (some->> where (core/parse* context) (fn-form alias) (list 'filter))
          distinct (if (contains? optimizations :non-distinct) false distinct)
          return (some->> return (core/parse* context) (fn-form alias) (list 'map))
          return (cond
                   (and return distinct) (list 'comp return 'distinct)
                   return return
                   distinct 'distinct)
          xform (xform-form (cond-> (cond-> [] where (conj where))
                              true (into relationships)
                              return (conj return)))]
      (if (empty? sort-by-items)
        (if xform
          (list (if (contains? optimizations :first) 'eduction-query 'vector-query)
                xform source)
          source)
        (list 'sorted-vector-query (or xform 'distinct) source
              (parse-sort-by-item context (first sort-by-items)))))
    (throw-anom (unsupported-sources-anom sources))))

(defn- invalid-xform-anom [form]
  (ba/incorrect (format "Invalid transducer form `%s` in query." (pr-str form))
                :form form))

(defn- fn-form-parts
  "Returns the name of the identifier and the body of the anonymous function
  `form` of one identifier."
  [form]
  (if (and (seq? form) (= 'fn (first form)) (vector? (second form))
           (= 1 (count (second form))) (= 3 (count form)))
    (let [[_ [binding-form] body] form]
      [(core/identifier-name binding-form) body])
    (throw-anom (invalid-xform-anom form))))

(defn- relationship-clause-xform-factory [lhs-alias rhs-alias rhs such-that exists-fn form-sym]
  (reify XformFactory
    (-create [_ context resource scope]
      (filter
       (fn [lhs-item]
         (let [scope (assoc scope lhs-alias lhs-item)]
           (exists-fn
            #(core/-eval such-that context resource (assoc scope rhs-alias %))
            (core/-eval rhs context resource scope))))))
    (-resolve-refs [_ expression-defs]
      (relationship-clause-xform-factory
       lhs-alias rhs-alias (core/-resolve-refs rhs expression-defs)
       (core/-resolve-refs such-that expression-defs) exists-fn form-sym))
    (-form [_]
      `(~'filter
        (~'fn [~(core/identifier-form lhs-alias)]
              (~form-sym
               (~'fn [~(core/identifier-form rhs-alias)]
                     ~(core/-form such-that))
               ~(core/-form rhs)))))))

(defn- relationship-clause
  "Returns the head, the function and the right-hand-side of `body` of a filter
  transducer, if `body` is the semi-join of a relationship clause, like
  `(exists (fn [R] such-that) rhs)`."
  [body]
  (when (and (seq? body) (#{'exists 'not-exists} (first body)) (= 3 (count body))
             (seq? (second body)) (= 'fn (first (second body))))
    body))

(defn- compile-filter-xform [context function]
  (let [[lhs-alias body] (fn-form-parts function)]
    (if-let [[form-sym rhs-fn rhs] (relationship-clause body)]
      (let [[rhs-alias such-that] (fn-form-parts rhs-fn)]
        (relationship-clause-xform-factory
         lhs-alias rhs-alias (core/compile* context rhs)
         (core/compile* context such-that)
         (if (= 'exists form-sym) coll/some (comp not coll/some))
         form-sym))
      (where-xform-factory lhs-alias (core/compile* context body)))))

(defn- compile-map-xform [context function]
  (let [[alias body] (fn-form-parts function)]
    (return-xform-factory alias (core/compile* context body))))

(defn- source-data-type
  "Returns the data type of the retrieve `source` form of a query with a
  matcher."
  [source]
  (or (retrieve-data-type source)
      (throw-anom (ba/incorrect (format "Invalid source `%s` of a query with a matcher." (pr-str source))
                                :form source))))

(defn- compile-matcher-xform [{:keys [node]} source clauses]
  (where-search-param-xform-factory
   (ba/throw-when (d/compile-type-matcher node (source-data-type source) clauses))))

(defn- compile-xform-factory
  "Compiles the transducer `form` of a query with the `source` form."
  [context source form]
  (if (= 'distinct form)
    (distinct-xform-factory)
    (if (seq? form)
      (let [[head & args] form]
        (condp = head
          'comp (composed-xform-factory (mapv (partial compile-xform-factory context source) args))
          'filter (compile-filter-xform context (first args))
          'map (compile-map-xform context (first args))
          'matcher (compile-matcher-xform context source (first args))
          (throw-anom (invalid-xform-anom form))))
      (throw-anom (invalid-xform-anom form)))))

(defmethod core/compile-op 'eduction-query
  [context form]
  (let [[xform source] (core/operands form 2)]
    (eduction-expr (compile-xform-factory context source xform)
                   (core/compile* context source))))

(defmethod core/compile-op 'vector-query
  [context form]
  (let [[xform source] (core/operands form 2)]
    (into-vector-expr (compile-xform-factory context source xform)
                      (core/compile* context source))))

(defn- compile-sort-by-item [context form]
  (if (vector? form)
    (let [[direction expression] form]
      {:direction (name direction) :expression (core/compile* context expression)})
    {:direction (name form)}))

(defmethod core/compile-op 'sorted-vector-query
  [context form]
  (let [[xform source sort-by-item] (core/operands form 3)]
    (xform-sort-expr (compile-xform-factory context source xform)
                     (core/compile* context source)
                     (compile-sort-by-item context sort-by-item))))

;; 10.3. AliasRef
(defn- identifier-ref-expr [name]
  (reify-expr core/Expression
    (-eval [_ _ _ scope]
      (get scope name))
    (-form [_]
      (core/identifier-ref-form name))))

(defmethod core/parse* :elm.compiler.type/alias-ref
  [_ {:keys [name]}]
  (core/identifier-ref-form name))

(defmethod core/compile* ::core/identifier
  [_ form]
  (identifier-ref-expr (name form)))

(defmethod core/compile-op 'ref
  [_ form]
  (let [[name] (core/operands form 1)]
    (identifier-ref-expr name)))

;; 10.7 IdentifierRef
(defmethod core/parse* :elm.compiler.type/identifier-ref
  [_ {:keys [name]}]
  (list (keyword name) (list 'current)))
