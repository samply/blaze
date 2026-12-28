(ns blaze.elm.compiler.core
  (:refer-clojure :exclude [str])
  (:require
   [blaze.anomaly :as ba :refer [throw-anom]]
   [blaze.elm.protocols :as p]
   [blaze.elm.util :as elm-util]
   [blaze.fhir.spec.type.system :as system]
   [blaze.util :refer [str]]
   [clojure.string :as str])
  (:import
   [clojure.lang APersistentMap IReduceInit ISeq]
   [java.time.temporal ChronoUnit]))

(set! *warn-on-reflection* true)

(defprotocol Expression
  (-static [expression])
  (-attach-cache [expression cache]
    "Attaches `cache` to `expression` so the expression can obtain a Bloom filter.

    Returns a vector with a function as first element that will return tuple of
    expression and possible list of attached Bloom filters if called with no
    argument.

    If the Bloom filter is available, returns a new expression holding the Bloom
    filter, so it can be used to increase evaluation performance.

    Expressions that don't like to obtain a Bloom filter should call
    `-attach-cache` on it's operands in order to allow them to possible obtain a
    Bloom filter.")
  (-patient-count [expression]
    "Returns the number of patients from an attached Bloom filter. That patient
    count can be used by other expressions (most likely and/or/case) to
    reorder their operands so that expressions with less patients get evaluated
    first. Returns nil if unknown.")
  (-resolve-refs [expression expression-defs]
    "Resolves expressions defined in `expression-defs` in `expression`.")
  (-optimize [expression db])
  (-eval [expression context resource scope]
    "Evaluates `expression` on `resource` using `context` and optional `scope`
    for scoped expressions inside queries.")
  (-form [expression]))

(defn expr? [x]
  (satisfies? Expression x))

(def ^:private identifier-symbol-pattern
  #"[A-Za-z_][A-Za-z0-9_]*")

(defn- symbol-identifier?
  "Returns true if the CQL identifier `name` can be written as symbol.

  That is the case if it has the syntax of an unquoted CQL identifier and
  doesn't read as one of the literals `nil`, `true` or `false`."
  [name]
  (and (some? (re-matches identifier-symbol-pattern name))
       (not (#{"nil" "true" "false"} name))))

(defn identifier-form
  "Returns the form binding the CQL identifier with `name`, which is the symbol
  of `name`, or `name` itself if it can't be written as symbol."
  [name]
  (if (symbol-identifier? name) (symbol name) name))

(defn identifier-ref-form
  "Returns the form referencing the CQL identifier with `name`, which is the
  symbol of `name`, or `(ref name)` if it can't be written as symbol."
  [name]
  (if (symbol-identifier? name) (symbol name) (list 'ref name)))

(defn identifier-ref-name
  "Returns the name of the CQL identifier `form` references, if `form` is a
  symbol or `(ref name)`, or nil otherwise."
  [form]
  (cond
    (symbol? form) (name form)
    (and (seq? form) (= 'ref (first form))) (second form)))

(defn identifier-name
  "Returns the name of the CQL identifier bound by `binding-form`, which is
  either a symbol or a string."
  [binding-form]
  (if (symbol? binding-form) (name binding-form) binding-form))

(defn type-symbol
  "Returns the symbol of the ELM type with the qualified `name`, like
  `elm/date-time` for `{urn:hl7-org:elm-types:r1}DateTime` or `fhir/Coding` for
  `{http://hl7.org/fhir}Coding`, or nil if `name` is nil or of another
  namespace."
  [name]
  (when-let [[ns type-name] (elm-util/parse-qualified-name name)]
    (case ns
      "urn:hl7-org:elm-types:r1" (symbol "elm" (elm-util/pascal->kebab type-name))
      "http://hl7.org/fhir" (symbol "fhir" type-name)
      nil)))

(defn postwalk
  "Like `clojure.walk/postwalk` but only descends into the lists, vectors and
  maps of `form`, keeping their metadata, so that values in forms, like codes
  or FHIR values, stay as they are."
  [f form]
  (f (cond
       (seq? form) (with-meta (apply list (map #(postwalk f %) form)) (meta form))
       (vector? form) (with-meta (mapv #(postwalk f %) form) (meta form))
       (instance? APersistentMap form) (with-meta (update-vals form #(postwalk f %)) (meta form))
       :else form)))

(defn sub-forms
  "Returns a seq of `form` and all forms in it, only descending into lists,
  vectors and maps, like `postwalk` does."
  [form]
  (tree-seq #(or (seq? %) (vector? %) (instance? APersistentMap %))
            #(if (map? %) (vals %) (seq %))
            form))

(defn operator-form?
  "Returns true if `form` is a call of one of `operators`, a set of symbols."
  [operators form]
  (and (seq? form) (contains? operators (first form))))

(defn function-call-form
  "Returns the form of a call of the function named `name` with `op-names` and
  `body-form` applied to `op-forms`.

  The form is the anonymous function applied to the operands, so that it only
  depends on what the function computes and not on its name. That's important,
  because the form is used for equality and as Bloom filter key. The name is
  attached as metadata, so that `display-form` can show it."
  [name op-names body-form op-forms]
  (with-meta (apply list (list 'fn (mapv identifier-form op-names) body-form) op-forms)
    {::function-name name}))

(defn with-display-form
  "Returns `form` with `display-form` attached as metadata, so that
  `display-form` shows `display-form` instead of `form`.

  Used if the form holds details that are important for equality and as Bloom
  filter key, but would be too verbose for display."
  [form display-form]
  (vary-meta form assoc ::display-form display-form))

(defn attached-display-form
  "Returns the display form `with-display-form` attached to `form` or nil if
  there is none."
  [form]
  (::display-form (meta form)))

(defn- display-form* [form]
  (cond
    (contains? (meta form) ::display-form)
    (::display-form (meta form))

    (seq? form)
    (if-let [name (::function-name (meta form))]
      (apply list 'call name (map display-form* (rest form)))
      (apply list (map display-form* form)))

    (vector? form)
    (mapv display-form* form)

    (instance? APersistentMap form)
    (update-vals form display-form*)

    :else
    form))

(defn display-form
  "Returns the form of `expression` for display in logs.

  In contrast to `-form`, function calls are shown as `(call name operands...)`
  instead of the applied anonymous function."
  [expression]
  (display-form* (-form expression)))

(defn static? [x]
  (-static x))

(defn not-normalized-anom
  "Returns an unsupported anomaly for an ELM expression of `type`, which the
  normalizer replaces by other expressions before parsing."
  [type]
  (ba/unsupported
   (format "Unsupported %s expression. Please normalize the ELM tree before parsing." type)))

(defn attach-cache-expressions [cache expressions]
  (reduce
   (fn [[expressions bfs] expression]
     (let [[expression expression-bfs] ((first (-attach-cache expression cache)))]
       [(conj expressions expression) (into bfs expression-bfs)]))
   [[] []]
   expressions))

(defn attach-cache-helper-list [constructor cache ops]
  (let [[ops bfs] (attach-cache-expressions cache ops)]
    [(fn [] [(constructor ops) bfs])]))

(defn attach-cache-helper
  ([constructor cache op]
   (let [[op op-bfs] ((first (-attach-cache op cache)))]
     [(fn [] [(constructor op) op-bfs])]))
  ([constructor cache op-1 op-2]
   (let [[op-1 op-1-bfs] ((first (-attach-cache op-1 cache)))
         [op-2 op-2-bfs] ((first (-attach-cache op-2 cache)))]
     [(fn [] [(constructor op-1 op-2) (into op-1-bfs op-2-bfs)])]))
  ([constructor cache op-1 op-2 op-3]
   (let [[op-1 op-1-bfs] ((first (-attach-cache op-1 cache)))
         [op-2 op-2-bfs] ((first (-attach-cache op-2 cache)))
         [op-3 op-3-bfs] ((first (-attach-cache op-3 cache)))]
     [(fn []
        [(constructor op-1 op-2 op-3)
         (into [] cat [op-1-bfs op-2-bfs op-3-bfs])])]))
  ([constructor cache op-1 op-2 op-3 & more]
   (let [[op-1 op-1-bfs] ((first (-attach-cache op-1 cache)))
         [op-2 op-2-bfs] ((first (-attach-cache op-2 cache)))
         [op-3 op-3-bfs] ((first (-attach-cache op-3 cache)))
         [ops bfs] (attach-cache-expressions cache more)]
     [(fn []
        [(apply constructor op-1 op-2 op-3 ops)
         (into [] cat [op-1-bfs op-2-bfs op-3-bfs bfs])])])))

(defn attach-cache-helper-1
  [constructor cache op arg]
  (let [[op op-bfs] ((first (-attach-cache op cache)))]
    [(fn [] [(constructor op arg) op-bfs])]))

(defn attach-cache-helper-2
  ([constructor cache op arg-1 arg-2]
   (let [[op op-bfs] ((first (-attach-cache op cache)))]
     [(fn [] [(constructor op arg-1 arg-2) op-bfs])]))
  ([constructor cache op-1 op-2 arg-1 arg-2]
   (let [[op-1 op-1-bfs] ((first (-attach-cache op-1 cache)))
         [op-2 op-2-bfs] ((first (-attach-cache op-2 cache)))]
     [(fn [] [(constructor op-1 op-2 arg-1 arg-2) (into op-1-bfs op-2-bfs)])])))

(defn resolve-refs-helper
  ([constructor expression-defs op]
   (constructor (-resolve-refs op expression-defs)))
  ([constructor expression-defs op-1 op-2]
   (constructor (-resolve-refs op-1 expression-defs)
                (-resolve-refs op-2 expression-defs)))
  ([constructor expression-defs op-1 op-2 op-3]
   (constructor (-resolve-refs op-1 expression-defs)
                (-resolve-refs op-2 expression-defs)
                (-resolve-refs op-3 expression-defs))))

(defn resolve-refs-helper-1
  [constructor expression-defs op-1 op-2 arg]
  (constructor (-resolve-refs op-1 expression-defs)
               (-resolve-refs op-2 expression-defs)
               arg))

(defn resolve-refs-helper-2
  [constructor expression-defs op-1 op-2 arg-1 arg-2]
  (constructor (-resolve-refs op-1 expression-defs)
               (-resolve-refs op-2 expression-defs)
               arg-1 arg-2))

(defn optimize-helper
  ([constructor db op]
   (constructor (-optimize op db)))
  ([constructor db op-1 op-2]
   (constructor (-optimize op-1 db) (-optimize op-2 db)))
  ([constructor db op-1 op-2 op-3]
   (constructor (-optimize op-1 db) (-optimize op-2 db) (-optimize op-3 db))))

(defn optimize-helper-1
  [constructor db op-1 op-2 arg]
  (constructor (-optimize op-1 db) (-optimize op-2 db) arg))

(defn optimize-helper-2
  [constructor db op-1 op-2 arg-1 arg-2]
  (constructor (-optimize op-1 db) (-optimize op-2 db) arg-1 arg-2))

(defn- function-def-not-found-anom [context name arity]
  (ba/incorrect
   (format "Function definition with name `%s` and arity %d not found." name arity)
   :context context))

(defn- function-def-pred [name arity]
  #(when (and (= name (:name %)) (= arity (count (:operand %)))) %))

(defn resolve-function-def
  "Resolves function definition with `name` and `arity` from `context`."
  {:arglists '([context name arity])}
  [{:keys [function-defs] :as context} name arity]
  (or (some (function-def-pred name arity) function-defs)
      (function-def-not-found-anom context name arity)))

(extend-protocol Expression
  nil
  (-static [_]
    true)
  (-attach-cache [expr _]
    [(fn [] [expr])])
  (-patient-count [_]
    nil)
  (-resolve-refs [expr _]
    expr)
  (-optimize [expr _]
    expr)
  (-eval [expr _ _ _]
    expr)
  (-form [_]
    'nil)

  Object
  (-static [_]
    true)
  (-attach-cache [expr _]
    [(fn [] [expr])])
  (-patient-count [_]
    nil)
  (-resolve-refs [expr _]
    expr)
  (-optimize [expr _]
    expr)
  (-eval [expr _ _ _]
    expr)
  (-form [expr]
    expr)

  IReduceInit
  (-static [_]
    true)
  (-attach-cache [expr _]
    [(fn [] [expr])])
  (-patient-count [_]
    nil)
  (-resolve-refs [expr _]
    expr)
  (-optimize [expr _]
    expr)
  (-eval [expr _ _ _]
    expr)
  (-form [expr]
    (mapv -form expr))

  ISeq
  (-static [_]
    true)
  (-attach-cache [expr _]
    [(fn [] [expr])])
  (-patient-count [_]
    nil)
  (-resolve-refs [expr _]
    expr)
  (-optimize [expr _]
    expr)
  (-eval [expr _ _ _]
    expr)
  (-form [expr]
    (mapv -form expr))

  APersistentMap
  (-static [_]
    true)
  (-attach-cache [expr _]
    [(fn [] [expr])])
  (-patient-count [_]
    nil)
  (-resolve-refs [expr _]
    expr)
  (-optimize [expr _]
    expr)
  (-eval [expr _ _ _]
    expr)
  (-form [expr]
    (update-vals expr -form)))

;; ---- Parser ----------------------------------------------------------------

(defn- missing-type-msg [expression]
  (format "Missing :type in expression `%s`." (pr-str expression)))

(defmulti parse*
  "Parses the ELM `expression` in `context` into a form.

  Context consists of:
  * :library - the library in its ELM form
  * :eval-context - the context of the expression definition the expression
                    belongs to

  Throws anomalies on errors."
  {:arglists '([context expression])}
  (fn [_ {:keys [type] :as expression}]
    (assert (string? type) (missing-type-msg expression))
    (keyword "elm.compiler.type" (elm-util/pascal->kebab type))))

(defn- unsupported-type-anom [type]
  (ba/unsupported (str "Unsupported ELM expression type: " (or type "<missing>"))
                  :type type))

(defmethod parse* :default
  [_ {:keys [type]}]
  (throw-anom (unsupported-type-anom type)))

(defn parse-operand
  "Parses `operand` in `context`, applying `optimizations` if `operand` is a
  query.

  Optimizations are only applied to queries that are the direct operand of an
  operator, like `Exists`, that only needs the first element of the query and
  doesn't care about duplicates."
  [context optimizations operand]
  (parse* (cond-> context (= "Query" (:type operand)) (assoc :optimizations optimizations))
          operand))

;; ---- Form Compiler ---------------------------------------------------------

(defn- form-kind
  "Returns the kind of `form`, which decides how `form` is compiled."
  [form]
  (cond
    (seq? form)
    (let [head (first form)]
      (cond
        (symbol? head) ::operator
        (keyword? head) ::property
        (seq? head) ::function-call
        :else ::invalid))

    (vector? form) ::list
    (instance? APersistentMap form) ::tuple
    (symbol? form) ::identifier
    :else ::value))

(defmulti compile*
  "Compiles `form` in `context` into an expression.

  Context consists of:
  * :node - the database node
  * :eval-context - the context in which the expression will be evaluated
  * :terminology-service - the terminology service for value sets and code
                           systems
  * :value-set-expander - the value set expander for retrieves of value sets
  * ::operand-names - the names of the operands of the surrounding function
                      calls, set by `with-operand-names`

  Throws anomalies on errors."
  {:arglists '([context form])}
  (fn [_ form] (form-kind form)))

(defn with-operand-names
  "Returns `context` for compiling the body of a function with the operand
  `names`, which is inlined into the expression calling the function."
  [context names]
  (update context ::operand-names (fnil into #{}) names))

(def ^:private cross-patient-operators
  "The operators whose results can depend on resources that aren't related to
  the patient an expression is evaluated for."
  '#{retrieve expr-ref-each})

(defn bloom-filter-allowed?
  "Returns true if the operator `form`, compiled in `context`, can obtain a
  Bloom filter.

  The Bloom filter of an expression is calculated outside of the function call
  holding it and is only used for patients without changes since then. So the
  result of `form` has to depend on nothing else than the patient and the
  resources related to it. Neither the operands of the surrounding function
  calls nor other resources are allowed. References to expression definitions
  are not followed, because they are resolved after compiling."
  {:arglists '([context form])}
  [{:keys [eval-context] ::keys [operand-names]} form]
  (and (= "Patient" eval-context)
       (not-any? #(or (operator-form? cross-patient-operators %)
                      (contains? operand-names (identifier-ref-name %)))
                 (sub-forms form))))

(defmulti compile-op
  "Compiles the operator `form`, which is a list headed by the symbol naming the
  operator, in `context` into an expression."
  {:arglists '([context form])}
  (fn [_ [head]] head))

(defn- invalid-form-anom [form]
  (ba/incorrect (format "Invalid form `%s`." (pr-str form)) :form form))

(defn- unknown-operator-anom [form]
  (ba/incorrect (format "Unknown operator `%s` in form `%s`." (first form) (pr-str form))
                :form form))

(defmethod compile-op :default
  [_ form]
  (throw-anom (unknown-operator-anom form)))

(defmethod compile* ::operator
  [context form]
  (compile-op context form))

(defmethod compile* ::value
  [_ form]
  form)

(defmethod compile* :default
  [_ form]
  (throw-anom (invalid-form-anom form)))

(defn- wrong-arity-anom [form]
  (ba/incorrect (format "Wrong number of operands in form `%s`." (pr-str form))
                :form form))

(defn operands
  "Returns the operands of the operator or property `form` as vector, checking
  that there are `n` operands or between `min` and `max` operands.

  Throws an incorrect anomaly naming `form` otherwise."
  ([form n]
   (operands form n n))
  ([form min max]
   (let [operands (vec (rest form))]
     (if (<= min (count operands) max)
       operands
       (throw-anom (wrong-arity-anom form))))))

(def ^:private chrono-units
  {"year" ChronoUnit/YEARS
   "month" ChronoUnit/MONTHS
   "week" ChronoUnit/WEEKS
   "day" ChronoUnit/DAYS
   "hour" ChronoUnit/HOURS
   "minute" ChronoUnit/MINUTES
   "second" ChronoUnit/SECONDS
   "millisecond" ChronoUnit/MILLIS})

(defn to-chrono-unit
  "Returns the ChronoUnit of the ELM date time `precision`, which may be
  capitalized."
  [precision]
  (chrono-units (str/lower-case precision)))

(extend-protocol p/Equal
  Object
  (equal [x y]
    (system/equals x y)))

(extend-protocol p/Equivalent
  Object
  (equivalent [x y]
    (= x y)))

(extend-protocol p/Greater
  Comparable
  (greater [x y]
    (some->> y (.compareTo x) (< 0))))

(extend-protocol p/GreaterOrEqual
  Comparable
  (greater-or-equal [x y]
    (some->> y (.compareTo x) (<= 0))))

(extend-protocol p/Less
  Comparable
  (less [x y]
    (some->> y (.compareTo x) (> 0))))

(extend-protocol p/LessOrEqual
  Comparable
  (less-or-equal [x y]
    (some->> y (.compareTo x) (>= 0))))

(extend-protocol p/ToString
  Object
  (to-string [_]))
