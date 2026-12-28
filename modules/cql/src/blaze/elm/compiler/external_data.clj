(ns blaze.elm.compiler.external-data
  "11. External Data

  Section numbers are according to
  https://cql.hl7.org/04-logicalspecification.html."
  (:refer-clojure :exclude [str])
  (:require
   [blaze.anomaly :as ba]
   [blaze.async.comp :as ac]
   [blaze.coll.core :as coll]
   [blaze.db.api :as d]
   [blaze.elm.code :refer [code?]]
   [blaze.elm.compiler.core :as core]
   [blaze.elm.compiler.macros :refer [reify-expr]]
   [blaze.elm.compiler.reusing-logic :as reusing-logic]
   [blaze.elm.compiler.structured-values]
   [blaze.elm.resource :as cr]
   [blaze.elm.spec]
   [blaze.elm.util :as elm-util]
   [blaze.fhir.spec.references :as fsr]
   [blaze.util :refer [str]]
   [blaze.value-set-expander :as vse]
   [clojure.string :as str]
   [prometheus.alpha :as prom :refer [defcounter]]))

(set! *warn-on-reflection* true)

(defcounter retrieve-total
  "Number of times a retrieve expression was evaluated."
  {:namespace "blaze"
   :subsystem "cql"})

;; ---- Parser ----------------------------------------------------------------

(defn- code->clause-value [{:keys [system code]}]
  (str system "|" code))

(def ^:private dynamic-operators
  "The operators whose results depend on resources, parameters or the
  terminology service, which aren't available while parsing."
  '#{retrieve retrieve-related param-ref value-set code-system})

(defn- eval-static
  "Returns the value of `form` or nil if `form` isn't static."
  [form]
  (when-not (some (partial core/operator-form? dynamic-operators) (core/sub-forms form))
    (let [expr (core/compile* {} form)]
      (when (core/static? expr)
        expr))))

(defn- flatten-code-lists
  "Returns the elements of `codes` with the lists among them replaced by their
  elements.

  The CQL-to-ELM translator wraps a list of codes, used as terminology of a
  retrieve, into a `ToList`, which evaluates to a list holding the list of
  codes."
  [codes]
  (into [] (mapcat #(if (sequential? %) % [%])) codes))

(defn- static-codes
  "Returns the list of codes `value` holds or nil if `value` isn't a list of
  codes."
  [value]
  (when (sequential? value)
    (let [codes (flatten-code-lists value)]
      (when (every? code? codes)
        codes))))

(defn- value-set-url
  "Returns the URL of the value set `form`, if it is a `value-set` form, or nil
  otherwise."
  [form]
  (when (and (core/operator-form? '#{value-set} form) (= 2 (count form)))
    (second form)))

(defn- unsupported-dynamic-codes-expr-anom [codes-form]
  (ba/unsupported
   (format "Unsupported dynamic codes expression `%s` in Retrieve expression."
           (pr-str codes-form))))

(defn- parse-clauses
  "Returns the clauses of the ELM `codes` expression of a retrieve, matching
  `code-property`.

  The codes have to be static. They are either a value set or a list of codes.
  An empty list of codes doesn't restrict the retrieve."
  [context code-property codes]
  (when codes
    (let [form (core/parse* context codes)]
      (if-let [url (value-set-url form)]
        [[(str code-property ":in") url]]
        (if-let [codes (static-codes (eval-static form))]
          (when (seq codes)
            [(into [code-property] (map code->clause-value) codes)])
          (ba/throw-anom (unsupported-dynamic-codes-expr-anom form)))))))

(defn- unsupported-type-namespace-anom [type-ns]
  (ba/unsupported
   (format "Unsupported type namespace `%s` in Retrieve expression." type-ns)
   :type-ns type-ns))

(defn- unsupported-type-ns-anom [value-type-ns]
  (ba/unsupported (format "Unsupported related context retrieve expression with result type namespace of `%s`." value-type-ns)))

(def ^:private unsupported-related-context-expr-without-type-anom
  (ba/unsupported "Unsupported related context retrieve expression without result type."))

(defn- context-result-type-name
  "Returns the result type name of the ELM `context-expr` of a related context
  retrieve or of the expression definition it references."
  {:arglists '([library context-expr])}
  [library {:keys [type name resultTypeName]}]
  (or resultTypeName
      (when (= "ExpressionRef" type)
        (:resultTypeName (reusing-logic/find-def library name)))))

(defn- context-type
  "Returns the type of the resource the ELM `context-expr` of a related context
  retrieve evaluates to.

  The type is only required if the retrieve has `clauses`."
  [library context-expr clauses]
  (if-let [result-type-name (context-result-type-name library context-expr)]
    (let [[value-type-ns context-type] (elm-util/parse-qualified-name result-type-name)]
      (cond
        (= "http://hl7.org/fhir" value-type-ns) context-type
        clauses (ba/throw-anom (unsupported-type-ns-anom value-type-ns))))
    (when clauses
      (ba/throw-anom unsupported-related-context-expr-without-type-anom))))

(defn- retrieve-form
  "Returns the form of the operator `head` with `args` and the optional
  `clauses`."
  [head args clauses]
  (apply list head (cond-> (vec args) clauses (conj clauses))))

;; 11.1. Retrieve
(defmethod core/parse* :elm.compiler.type/retrieve
  [{:keys [library eval-context] :as context}
   {context-expr :context
    data-type :dataType
    code-property :codeProperty
    codes :codes
    :or {code-property "code"}}]
  (let [[type-ns data-type] (elm-util/parse-qualified-name data-type)]
    (if (= "http://hl7.org/fhir" type-ns)
      (let [clauses (parse-clauses context code-property codes)]
        (cond
          context-expr
          (retrieve-form 'retrieve-related
                         [(context-type library context-expr clauses)
                          (core/parse* context context-expr) data-type]
                         clauses)

          (= "Unfiltered" eval-context)
          (retrieve-form 'retrieve [data-type] clauses)

          (and (nil? clauses) (= data-type eval-context))
          (list 'retrieve-resource)

          :else
          (retrieve-form 'retrieve-related
                         [eval-context (list 'context-resource) data-type]
                         clauses)))
      (ba/throw-anom (unsupported-type-namespace-anom type-ns)))))

;; ---- Form Compiler ---------------------------------------------------------

(defn- display-clauses
  "Returns the clauses shown in the display form instead of `query-clauses`, the
  clauses of a query compiled from `clauses`, or nil if they don't differ.

  They differ if `clauses` hold the codes of expanded value sets, either because
  they were just expanded or because they come from the form of an already
  compiled retrieve, which has its display form attached."
  [clauses query-clauses]
  (if (vse/expanded? clauses)
    (vse/original-clauses clauses query-clauses)
    (core/attached-display-form clauses)))

(defn- form-clauses
  "Returns the clauses of `query`, compiled from `clauses`, as they appear in
  forms.

  The clauses hold the codes of expanded value sets, so that forms, which are
  used as keys of the expression cache, change if the expansion of a value set
  changes. Otherwise Bloom filters created with an outdated expansion would be
  used. For display, the value sets are shown unexpanded."
  [clauses query]
  (let [query-clauses (d/query-clauses query)
        display-clauses (display-clauses clauses query-clauses)]
    (cond-> query-clauses
      display-clauses
      (core/with-display-form display-clauses))))

(defn- value-set-clause? [[param]]
  (str/ends-with? param ":in"))

(defn- expand-clauses
  "Returns `clauses` of resources of `data-type` with their value sets
  expanded, because the database doesn't do that.

  Returns nil if a value set is empty, so that no resource can match. Throws an
  anomaly if a value set can't be expanded."
  [{:keys [value-set-expander]} data-type clauses]
  (if (some value-set-clause? clauses)
    (ac/join (vse/expand-clauses value-set-expander data-type clauses))
    clauses))

(defn- if-clauses
  "Returns the result of calling `f` with `clauses` or an empty list if
  `clauses` is nil, because no resource can match."
  [clauses f]
  (if clauses (f clauses) []))

(defn- type-list-expr [data-type]
  (reify-expr core/Expression
    (-eval [_ {:keys [db]} _ _]
      (prom/inc! retrieve-total)
      (coll/eduction (cr/resource-mapper db) (d/type-list db data-type)))
    (-form [_]
      (list 'retrieve data-type))))

(defn- type-query-expr [node data-type clauses]
  (let [query (ba/throw-when (d/compile-type-query node data-type clauses))]
    (reify-expr core/Expression
      (-eval [_ {:keys [db]} _ _]
        (prom/inc! retrieve-total)
        (coll/eduction (cr/resource-mapper db) (ba/throw-when (d/execute-query db query))))
      (-form [_]
        (list 'retrieve data-type (form-clauses clauses query))))))

(defn- invalid-clauses-anom [form]
  (ba/incorrect (format "Invalid clauses in form `%s`." (pr-str form)) :form form))

(defn- check-clauses
  "Returns `clauses` of the retrieve `form` if they are a non-empty vector of
  clauses."
  [form clauses]
  (if (and (vector? clauses) (seq clauses) (every? vector? clauses))
    clauses
    (ba/throw-anom (invalid-clauses-anom form))))

(defmethod core/compile-op 'retrieve
  [{:keys [node] :as context} form]
  (let [[data-type clauses] (core/operands form 1 2)]
    (if (nil? clauses)
      (type-list-expr data-type)
      (if-clauses
       (expand-clauses context data-type (check-clauses form clauses))
       (partial type-query-expr node data-type)))))

(defn- compartment-query-expr
  [node context-type data-type clauses]
  (let [type-query (ba/throw-when (d/compile-type-query node data-type clauses))
        compartment-query (ba/throw-when (d/compile-compartment-query node context-type
                                                                      data-type clauses))]
    (reify-expr core/Expression
      (-optimize [expr db]
       ;; if there is no resource, regardless of the individual patient,
       ;; available, just return an empty list for further optimizations
        (if (coll/empty? (ba/throw-when (d/execute-query db type-query)))
          []
          expr))
      (-eval [_ {:keys [db]} {:keys [id]} _]
        (prom/inc! retrieve-total)
        (coll/eduction (cr/resource-mapper db) (ba/throw-when (d/execute-compartment-query db compartment-query id))))
      (-form [_]
        (list 'retrieve-related context-type (list 'context-resource) data-type
              (form-clauses clauses compartment-query))))))

;; TODO: find a better solution than hard coding this case
(def ^:private specimen-patient-expr
  (reify-expr core/Expression
    (-eval [_ {:keys [db]} resource _]
      (prom/inc! retrieve-total)
      (when-let [reference (-> resource :subject :reference :value)]
        (when-let [[type id] (fsr/split-literal-ref reference)]
          (when (and (= "Patient" type) (string? id))
            (when-let [handle (d/resource-handle db "Patient" id)]
              (when-not (d/deleted? handle)
                [(cr/mk-resource db handle)]))))))
    (-form [_]
      '(retrieve-related "Specimen" (context-resource) "Patient"))))

(defmulti ^:private specimen-context-expr
  "Returns an expression which, when evaluated, returns all resources of type
  `data-type` related to the Specimen in execution context."
  {:arglists '([data-type])}
  identity)

(defmethod specimen-context-expr "Patient" [_]
  specimen-patient-expr)

(defmethod specimen-context-expr :default
  [data-type]
  (ba/throw-anom
   (ba/unsupported
    (format "Unsupported retrieve of type `%s` in `Specimen` context." data-type))))

(defn- context-expr
  "Returns an expression which, when evaluated, returns all resources of type
  `data-type` related to the resource of `context-type` in execution context."
  [node context-type data-type]
  (case context-type
    "Specimen"
    (specimen-context-expr data-type)
    (let [compartment-query (ba/throw-when (d/compile-compartment-query node context-type data-type))]
      (reify-expr core/Expression
        (-eval [_ {:keys [db]} {:keys [id]} _]
          (prom/inc! retrieve-total)
          (coll/eduction (cr/resource-mapper db) (ba/throw-when (d/execute-compartment-query db compartment-query id))))
        (-form [_]
          (list 'retrieve-related context-type (list 'context-resource) data-type))))))

(defn- related-context-expr-without-codes [node context-type related-context-expr data-type]
  (reify-expr core/Expression
    (-resolve-refs [_ expression-defs]
      (related-context-expr-without-codes
       node context-type (core/-resolve-refs related-context-expr expression-defs)
       data-type))
    (-eval [_ context resource scope]
      (prom/inc! retrieve-total)
      (when-let [context-resource (core/-eval related-context-expr context resource scope)]
        (core/-eval
         (context-expr node (-> context-resource :fhir/type name) data-type)
         context
         context-resource
         scope)))
    (-form [_]
      (list 'retrieve-related context-type (core/-form related-context-expr)
            data-type))))

(defn- related-context-expr-with-codes
  [context-type related-context-expr data-type clauses query]
  (reify-expr core/Expression
    (-resolve-refs [_ expression-defs]
      (related-context-expr-with-codes
       context-type (core/-resolve-refs related-context-expr expression-defs)
       data-type clauses query))
    (-eval [_ {:keys [db] :as context} resource scope]
      (prom/inc! retrieve-total)
      (when-let [{:keys [id]} (core/-eval related-context-expr context resource scope)]
        (when (string? id)
          (coll/eduction
           (cr/resource-mapper db)
           (ba/throw-when (d/execute-compartment-query db query id))))))
    (-form [_]
      (list 'retrieve-related context-type (core/-form related-context-expr)
            data-type (form-clauses clauses query)))))

(defn- context-resource-form? [form]
  (= '(context-resource) form))

(defn- missing-context-type-anom [form]
  (ba/incorrect (format "Missing context type in form `%s`." (pr-str form))
                :form form))

(defn- compile-related-with-clauses
  [{:keys [node] :as context} form context-type context-form data-type clauses]
  (when-not (string? context-type)
    (ba/throw-anom (missing-context-type-anom form)))
  (if (context-resource-form? context-form)
    (compartment-query-expr node context-type data-type clauses)
    (let [query (ba/throw-when (d/compile-compartment-query node context-type data-type clauses))]
      (related-context-expr-with-codes context-type (core/compile* context context-form)
                                       data-type clauses query))))

(defmethod core/compile-op 'retrieve-related
  [{:keys [node] :as context} form]
  (let [[context-type context-form data-type clauses] (core/operands form 3 4)]
    (cond
      clauses
      (if-clauses
       (expand-clauses context data-type (check-clauses form clauses))
       #(compile-related-with-clauses context form context-type context-form data-type %))

      (context-resource-form? context-form)
      (if (string? context-type)
        (context-expr node context-type data-type)
        (ba/throw-anom (missing-context-type-anom form)))

      :else
      (related-context-expr-without-codes node context-type
                                          (core/compile* context context-form)
                                          data-type))))

(def ^:private resource-expr
  (reify-expr core/Expression
    (-eval [_ _ resource _]
      [resource])
    (-form [_]
      (list 'retrieve-resource))))

(defmethod core/compile-op 'retrieve-resource
  [_ form]
  (core/operands form 0)
  resource-expr)

(def ^:private context-resource-expr
  (reify-expr core/Expression
    (-eval [_ _ resource _]
      resource)
    (-form [_]
      (list 'context-resource))))

(defmethod core/compile-op 'context-resource
  [_ form]
  (core/operands form 0)
  context-resource-expr)
