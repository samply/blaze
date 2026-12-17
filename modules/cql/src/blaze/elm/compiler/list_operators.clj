(ns blaze.elm.compiler.list-operators
  "20. List Operators

  Section numbers are according to
  https://cql.hl7.org/04-logicalspecification.html."
  (:require
   [blaze.anomaly :as ba :refer [throw-anom]]
   [blaze.coll.core :as coll]
   [blaze.elm.compiler.core :as core]
   [blaze.elm.compiler.macros :refer [defbinop defunop reify-expr]]
   [blaze.elm.compiler.queries :as queries]
   [blaze.elm.protocols :as p]
   [blaze.util :refer [conj-vec]]
   [cognitect.anomalies :as anom])
  (:import
   [clojure.lang ExceptionInfo]))

(set! *warn-on-reflection* true)

;; 20.1. List
(defn list-op [elements]
  (reify-expr core/Expression
    (-attach-cache [_ cache]
      (core/attach-cache-helper-list list-op cache elements))
    (-resolve-refs [_ expression-defs]
      (list-op (mapv #(core/-resolve-refs % expression-defs) elements)))
    (-optimize [_ db]
      (list-op (mapv #(core/-optimize % db) elements)))
    (-eval [_ context resource scope]
      (mapv #(core/-eval % context resource scope) elements))
    (-form [_]
      (mapv core/-form elements))))

(defmethod core/parse* :elm.compiler.type/list
  [context {elements :element}]
  (mapv (partial core/parse* context) elements))

(defmethod core/compile* ::core/list
  [context form]
  (let [elements (mapv (partial core/compile* context) form)]
    (cond-> elements (some (comp not core/static?) elements) list-op)))

;; 20.3. Current
(def ^:private current-expr
  (reify-expr core/Expression
    (-eval [_ _ _ scope]
      scope)
    (-form [_]
      (list 'current))))

(defmethod core/parse* :elm.compiler.type/current
  [_ {:keys [scope]}]
  (if scope
    (core/identifier-ref-form scope)
    (list 'current)))

(defmethod core/compile-op 'current
  [_ form]
  (core/operands form 0)
  current-expr)

;; 20.4. Distinct
;;
;; TODO: implementation is O(n^2)
(defunop distinct [list]
  (when list
    (reduce
     (fn [result x]
       (if (p/contains result x nil)
         result
         (conj result x)))
     []
     list)))

;; 20.8. Exists
(defunop exists
  {:optimizations #{:first :non-distinct}
   :cache true}
  [list]
  (some? (coll/first (coll/eduction (remove nil?) list))))

;; 20.9. Filter
(defn- scoped-filter-op [source condition scope]
  (reify-expr core/Expression
    (-resolve-refs [_ expression-defs]
      (core/resolve-refs-helper-1 scoped-filter-op expression-defs source
                                  condition scope))
    (-optimize [_ db]
      (core/optimize-helper-1 scoped-filter-op db source condition scope))
    (-eval [_ context resource scopes]
      (when-let [source (core/-eval source context resource scopes)]
        (filterv
         (fn [x]
           (core/-eval condition context resource (assoc scopes scope x)))
         source)))
    (-form [_]
      (list 'filter (core/-form source) (core/-form condition)
            (core/identifier-form scope)))))

(defn- filter-op [source condition]
  (reify-expr core/Expression
    (-resolve-refs [_ expression-defs]
      (core/resolve-refs-helper filter-op expression-defs source condition))
    (-optimize [_ db]
      (core/optimize-helper filter-op db source condition))
    (-eval [_ context resource scopes]
      (when-let [source (core/-eval source context resource scopes)]
        (filterv (partial core/-eval condition context resource) source)))
    (-form [_]
      (list 'filter (core/-form source) (core/-form condition)))))

(defn- scoped-form
  "Returns the form of the operator `head` with `source` and `operand` forms and
  the binding form of the optional identifier `scope`."
  [head source operand scope]
  (apply list head source operand (when scope [(core/identifier-form scope)])))

(defmethod core/parse* :elm.compiler.type/filter
  [context {:keys [source condition scope]}]
  (scoped-form 'filter (core/parse* context source) (core/parse* context condition)
               scope))

(defmethod core/compile-op 'filter
  [context form]
  (let [[source condition scope] (core/operands form 2 3)
        source (core/compile* context source)
        condition (core/compile* context condition)]
    (if scope
      (scoped-filter-op source condition (core/identifier-name scope))
      (filter-op source condition))))

;; 20.10. First
;;
;; TODO: orderBy
(defunop first
  {:optimizations #{:first :non-distinct}
   :operand-key :source}
  [source]
  (coll/first source))

;; 20.11. Flatten
(defunop flatten [list]
  (when list
    (letfn [(flatten [to from]
              (reduce
               (fn [result x]
                 (if (sequential? x)
                   (flatten result x)
                   (conj result x)))
               to
               from))]
      (flatten [] list))))

;; 20.12. ForEach
(defn- scoped-for-each [source element scope]
  (reify-expr core/Expression
    (-resolve-refs [_ expression-defs]
      (core/resolve-refs-helper-1 scoped-for-each expression-defs source element
                                  scope))
    (-optimize [_ db]
      (core/optimize-helper-1 scoped-for-each db source element scope))
    (-eval [_ context resource scopes]
      (when-let [source (core/-eval source context resource scopes)]
        (mapv
         (fn [x]
           (core/-eval element context resource (assoc scopes scope x)))
         source)))
    (-form [_]
      (list 'for-each (core/-form source) (core/-form element)
            (core/identifier-form scope)))))

(defn- for-each [source element]
  (reify-expr core/Expression
    (-resolve-refs [_ expression-defs]
      (core/resolve-refs-helper for-each expression-defs source element))
    (-optimize [_ db]
      (core/optimize-helper for-each db source element))
    (-eval [_ context resource scopes]
      (when-let [source (core/-eval source context resource scopes)]
        (mapv (partial core/-eval element context resource) source)))
    (-form [_]
      (list 'for-each (core/-form source) (core/-form element)))))

(defmethod core/parse* :elm.compiler.type/for-each
  [context {:keys [source element scope]}]
  (scoped-form 'for-each (core/parse* context source) (core/parse* context element)
               scope))

(defmethod core/compile-op 'for-each
  [context form]
  (let [[source element scope] (core/operands form 2 3)
        source (core/compile* context source)
        element (core/compile* context element)]
    (if scope
      (scoped-for-each source element (core/identifier-name scope))
      (for-each source element))))

;; 20.16. IndexOf
(defn- index-of-op [source element]
  (reify-expr core/Expression
    (-attach-cache [_ cache]
      (core/attach-cache-helper index-of-op cache source element))
    (-resolve-refs [_ expression-defs]
      (core/resolve-refs-helper index-of-op expression-defs source element))
    (-optimize [_ db]
      (core/optimize-helper index-of-op db source element))
    (-eval [_ context resource scopes]
      (when-let [source (core/-eval source context resource scopes)]
        (when-let [element (core/-eval element context resource scopes)]
          (or
           (first
            (keep-indexed
             (fn [idx x]
               (when
                (p/equal element x)
                 idx))
             source))
           -1))))
    (-form [_]
      (list 'index-of (core/-form source) (core/-form element)))))

(defmethod core/parse* :elm.compiler.type/index-of
  [context {:keys [source element]}]
  (list 'index-of (core/parse* context source) (core/parse* context element)))

(defmethod core/compile-op 'index-of
  [context form]
  (let [[source element] (core/operands form 2)]
    (index-of-op (core/compile* context source) (core/compile* context element))))

;; 20.18. Last
;;
;; TODO: orderBy
(defunop last
  {:operand-key :source}
  [source]
  (peek (vec source)))

;; 20.24. Repeat
;;
;; TODO: not implemented

;; 20.25. SingletonFrom
(defunop singleton-from [list expression]
  (try
    (p/singleton-from list)
    (catch ExceptionInfo e
      (if (::anom/category (ex-data e))
        (throw (ba/ex-anom (assoc (ex-data e) :expression expression)))
        (throw e)))))

;; 20.26. Slice
(defn- slice-op [source start-index end-index]
  (reify-expr core/Expression
    (-attach-cache [_ cache]
      (core/attach-cache-helper slice-op cache source start-index end-index))
    (-resolve-refs [_ expression-defs]
      (slice-op (core/-resolve-refs source expression-defs)
                (core/-resolve-refs start-index expression-defs)
                (core/-resolve-refs end-index expression-defs)))
    (-optimize [_ db]
      (core/optimize-helper slice-op db source start-index end-index))
    (-eval [_ context resource scopes]
      (when-let [source (core/-eval source context resource scopes)]
        (let [source (vec source)
              start-index (or (core/-eval start-index context resource scopes) 0)
              end-index (or (core/-eval end-index context resource scopes) (count source))]
          (if (or (neg? start-index) (< end-index start-index))
            []
            (subvec source start-index end-index)))))
    (-form [_]
      (list 'slice (core/-form source) (core/-form start-index) (core/-form end-index)))))

(defmethod core/parse* :elm.compiler.type/slice
  [context {:keys [source] start-index :startIndex end-index :endIndex}]
  (list 'slice (core/parse* context source) (some->> start-index (core/parse* context))
        (some->> end-index (core/parse* context))))

(defmethod core/compile-op 'slice
  [context form]
  (let [[source start-index end-index] (core/operands form 3)]
    (slice-op (core/compile* context source) (core/compile* context start-index)
              (core/compile* context end-index))))

;; 20.27. Sort
(defn- sort-expr
  "Returns an expression sorting the result of the `source` expression in
  `direction`."
  [source direction]
  (let [comp (queries/comparator (name direction))]
    (reify-expr core/Expression
      ;; TODO: other methods
      (-eval [_ context resource scopes]
        (when-let [source (core/-eval source context resource scopes)]
          (sort-by identity comp source)))
      (-form [_]
        (list 'sort (core/-form source) direction)))))

(defn- unsupported-sort-by-item-anom [type]
  (ba/unsupported
   (format "Unsupported sort by item type `%s` in Sort expression." type)
   :sort-by-item-type type))

(defn- sort-form
  "Returns the form sorting the `source` form by `sort-by-item`."
  {:arglists '([source sort-by-item])}
  [source {:keys [type direction]}]
  (if (= "ByDirection" type)
    (list 'sort source (keyword direction))
    (throw-anom (unsupported-sort-by-item-anom type))))

(defmethod core/parse* :elm.compiler.type/sort
  [context {:keys [source] sort-by-items :by}]
  (reduce sort-form (core/parse* context source) sort-by-items))

(defmethod core/compile-op 'sort
  [context form]
  (let [[source direction] (core/operands form 2)]
    (sort-expr (core/compile* context source) direction)))

;; 20.28. Times
(defbinop times [list1 list2]
  (transduce
   (mapcat #(eduction (map (partial merge %)) list1))
   (completing conj-vec)
   nil
   list2))
