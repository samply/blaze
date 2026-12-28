(ns blaze.elm.compiler.reusing-logic
  "9. Reusing Logic

  Section numbers are according to
  https://cql.hl7.org/04-logicalspecification.html."
  (:require
   [blaze.anomaly :as ba :refer [throw-anom]]
   [blaze.db.api :as d]
   [blaze.elm.code :as code]
   [blaze.elm.compiler.core :as core]
   [blaze.elm.compiler.macros :refer [reify-expr]]
   [blaze.elm.concept :refer [concept]]
   [blaze.elm.date-time :as date-time]
   [blaze.elm.decimal :as decimal]
   [blaze.elm.interval :as interval]
   [blaze.elm.protocols :as p]
   [blaze.elm.quantity :as quantity]
   [blaze.elm.resource :as cr]
   [blaze.fhir.spec :as fhir-spec])
  (:import
   [blaze.fhir.spec.type Period Quantity]))

(set! *warn-on-reflection* true)

;; 9.2. ExpressionRef
;;
;; The ExpressionRef type defines an expression that references a previously
;; defined NamedExpression. The result of evaluating an ExpressionReference is
;; the result of evaluating the referenced NamedExpression.
(defn- expression-not-found-anom [context name]
  (ba/incorrect (format "Expression `%s` not found." name) :context context))

(defn- expr-ref [name]
  (reify-expr core/Expression
    (-resolve-refs [expr expression-defs]
      (if-let [{:keys [expression]} (get expression-defs name)]
        expression
        expr))
    (-eval [_ {:keys [expression-defs] :as context} resource _]
      (if-let [{:keys [expression]} (get expression-defs name)]
        (core/-eval expression context resource nil)
        (throw-anom (expression-not-found-anom context name))))
    (-form [_]
      (list 'expr-ref name))))

(defn- expression-def-not-found-anom [name]
  (ba/incorrect
   (format "Expression definition `%s` not found." name)
   :name name))

(defn- expr-ref-each
  "Returns an expression that maps the expression with `name`, defined in the
  eval context `def-eval-context`, over all resources of that type."
  [def-eval-context name]
  (reify-expr core/Expression
    (-eval [_ {:keys [db expression-defs] :as context} _ _]
      (if-some [{:keys [expression]} (get expression-defs name)]
        (into
         []
         (comp (cr/resource-mapper db)
               (map #(core/-eval expression context % nil)))
         (d/type-list db def-eval-context))
        (throw-anom (expression-def-not-found-anom name))))
    (-form [_]
      (list 'expr-ref-each def-eval-context name))))

(defn find-def
  "Returns the def with `name` from `library` or nil if not found."
  {:arglists '([library name])}
  [{{defs :def} :statements} name]
  (some #(when (= name (:name %)) %) defs))

(defn- find-expression-def [library name]
  (when-let [def (find-def library name)]
    (when (= "ExpressionDef" (:type def))
      def)))

(defmethod core/parse* :elm.compiler.type/expression-ref
  [{:keys [library eval-context]} {:keys [name]}]
  ;; TODO: look into other libraries (:libraryName)
  (when name
    (if-let [{def-eval-context :context} (find-expression-def library name)]
      (if (and (= "Unfiltered" eval-context) (not= "Unfiltered" def-eval-context))
        (list 'expr-ref-each def-eval-context name)
        (list 'expr-ref name))
      (throw-anom (expression-def-not-found-anom name)))))

(defmethod core/compile-op 'expr-ref
  [_ form]
  (let [[name] (core/operands form 1)]
    (expr-ref name)))

(defmethod core/compile-op 'expr-ref-each
  [_ form]
  (let [[def-eval-context name] (core/operands form 2)]
    (expr-ref-each def-eval-context name)))

(defprotocol ToQuantity
  (-to-quantity [x]))

(extend-protocol ToQuantity
  Quantity
  (-to-quantity [fhir-quantity]
    (when-let [decimal (decimal/constrain-magnitude
                        (-> fhir-quantity :value :value))]
      (quantity/quantity decimal (or (-> fhir-quantity :code :value) "1"))))

  Object
  (-to-quantity [x]
    (throw-anom (ba/fault (format "Can't convert `%s` to quantity." x))))

  nil
  (-to-quantity [_]))

(defn- to-quantity-function-expr [operand]
  (reify-expr core/Expression
    (-attach-cache [_ cache]
      (core/attach-cache-helper to-quantity-function-expr cache operand))
    (-resolve-refs [_ expression-defs]
      (to-quantity-function-expr (core/-resolve-refs operand expression-defs)))
    (-optimize [_ db]
      (core/optimize-helper to-quantity-function-expr db operand))
    (-eval [_ context resource scope]
      (-to-quantity (core/-eval operand context resource scope)))
    (-form [_]
      `(~'call "ToQuantity" ~(core/-form operand)))))

(defn- to-code [{:keys [system version code]}]
  (code/code (:value system) (:value version) (:value code)))

(defn- to-code-function-expr [operand]
  (reify-expr core/Expression
    (-attach-cache [_ cache]
      (core/attach-cache-helper to-code-function-expr cache operand))
    (-resolve-refs [_ expression-defs]
      (to-code-function-expr (core/-resolve-refs operand expression-defs)))
    (-optimize [_ db]
      (core/optimize-helper to-code-function-expr db operand))
    (-eval [_ context resource scope]
      (some-> (core/-eval operand context resource scope) to-code))
    (-form [_]
      `(~'call "ToCode" ~(core/-form operand)))))

(defn- to-decimal-function-expr [operand]
  (reify-expr core/Expression
    (-attach-cache [_ cache]
      (core/attach-cache-helper to-decimal-function-expr cache operand))
    (-resolve-refs [_ expression-defs]
      (to-decimal-function-expr (core/-resolve-refs operand expression-defs)))
    (-optimize [_ db]
      (core/optimize-helper to-decimal-function-expr db operand))
    (-eval [_ context resource scope]
      (decimal/constrain-magnitude
       (:value (core/-eval operand context resource scope))))
    (-form [_]
      `(~'call "ToDecimal" ~(core/-form operand)))))

(defn- to-date-function-expr [operand]
  (reify-expr core/Expression
    (-attach-cache [_ cache]
      (core/attach-cache-helper to-date-function-expr cache operand))
    (-resolve-refs [_ expression-defs]
      (to-date-function-expr (core/-resolve-refs operand expression-defs)))
    (-optimize [_ db]
      (core/optimize-helper to-date-function-expr db operand))
    (-eval [_ context resource scope]
      (:value (core/-eval operand context resource scope)))
    (-form [_]
      `(~'call "ToDate" ~(core/-form operand)))))

(defn- to-date-time-function-expr [operand]
  (reify-expr core/Expression
    (-attach-cache [_ cache]
      (core/attach-cache-helper to-date-time-function-expr cache operand))
    (-resolve-refs [_ expression-defs]
      (to-date-time-function-expr (core/-resolve-refs operand expression-defs)))
    (-optimize [_ parameters]
      (to-date-time-function-expr (core/-optimize operand parameters)))
    (-eval [_ {:keys [now] :as context} resource scope]
      (p/to-date-time (:value (core/-eval operand context resource scope)) now))
    (-form [_]
      `(~'call "ToDateTime" ~(core/-form operand)))))

(defn- to-string-function-expr [operand]
  (reify-expr core/Expression
    (-attach-cache [_ cache]
      (core/attach-cache-helper to-string-function-expr cache operand))
    (-resolve-refs [_ expression-defs]
      (to-string-function-expr (core/-resolve-refs operand expression-defs)))
    (-optimize [_ db]
      (core/optimize-helper to-string-function-expr db operand))
    (-eval [_ context resource scope]
      (let [value (core/-eval operand context resource scope)]
        (some-> (cond-> value (fhir-spec/primitive-val? value) :value) str)))
    (-form [_]
      `(~'call "ToString" ~(core/-form operand)))))

(defprotocol ToInterval
  (-to-interval [x context]))

(extend-protocol ToInterval
  Period
  (-to-interval [{:keys [start end]} {:keys [now]}]
    (interval/interval
     (p/to-date-time (:value start) now)
     (or (p/to-date-time (:value end) now) date-time/max-date-time)))

  nil
  (-to-interval [_ _]))

(defn- to-interval-function-expr [operand]
  (reify-expr core/Expression
    (-attach-cache [_ cache]
      (core/attach-cache-helper to-interval-function-expr cache operand))
    (-resolve-refs [_ expression-defs]
      (to-interval-function-expr (core/-resolve-refs operand expression-defs)))
    (-optimize [_ parameters]
      (to-interval-function-expr (core/-optimize operand parameters)))
    (-eval [_ context resource scope]
      (-to-interval (core/-eval operand context resource scope) context))
    (-form [_]
      `(~'call "ToInterval" ~(core/-form operand)))))

(defn- to-concept-function-expr [operand]
  (reify-expr core/Expression
    (-attach-cache [_ cache]
      (core/attach-cache-helper to-concept-function-expr cache operand))
    (-resolve-refs [_ expression-defs]
      (to-concept-function-expr (core/-resolve-refs operand expression-defs)))
    (-optimize [_ parameters]
      (to-concept-function-expr (core/-optimize operand parameters)))
    (-eval [_ context resource scope]
      (when-let [{:keys [coding]} (core/-eval operand context resource scope)]
        (concept (mapv to-code coding))))
    (-form [_]
      `(~'call "ToConcept" ~(core/-form operand)))))

;; 9.4. FunctionRef
(def ^:private native-functions
  "Constructors of the expressions of the FHIRHelpers functions that are
  implemented natively."
  {"ToQuantity" to-quantity-function-expr
   "ToDate" to-date-function-expr
   "ToDateTime" to-date-time-function-expr
   "ToString" to-string-function-expr
   "ToCode" to-code-function-expr
   "ToDecimal" to-decimal-function-expr
   "ToInterval" to-interval-function-expr
   "ToConcept" to-concept-function-expr})

(defn- function-def-pred [name arity]
  #(when (and (= "FunctionDef" (:type %)) (= name (:name %))
              (= arity (count (:operand %))))
     %))

(defn- function-def-not-found-anom [name arity]
  (ba/incorrect
   (format "Function definition with name `%s` and arity %d not found." name arity)
   :name name
   :arity arity))

(defn- find-function-def
  "Returns the function def with `name` and `arity` from `library` or throws an
  incorrect anomaly if not found."
  {:arglists '([library name arity])}
  [{{defs :def} :statements} name arity]
  (or (some (function-def-pred name arity) defs)
      (throw-anom (function-def-not-found-anom name arity))))

(defn- recursive-function-anom [name]
  (ba/unsupported
   (format "Unsupported recursive call of the function `%s`." name)
   :name name))

(defn- parse-function-body
  "Parses the body of the function definition with `name` and the arity of
  `operands` in `context`, using the eval context of the function definition.

  The names and arities of the functions that are parsed are kept in the
  context, so that calls of a function inside its own body throw an anomaly
  instead of recursing endlessly. Functions with the same name but different
  arities are different functions, so that they can call each other."
  {:arglists '([context name operands])}
  [{:keys [library] ::keys [functions] :or {functions #{}} :as context}
   name operands]
  (let [arity (count operands)]
    (if (contains? functions [name arity])
      (throw-anom (recursive-function-anom name))
      (let [{def-context :context :keys [expression] :as def}
            (find-function-def library name arity)]
        [(mapv :name (:operand def))
         (core/parse* (assoc context
                             :eval-context def-context
                             ::functions (conj functions [name arity]))
                      expression)]))))

(defmethod core/parse* :elm.compiler.type/function-ref
  [context {:keys [name] operands :operand}]
  ;; TODO: look into other libraries (:libraryName)
  (let [operands (mapv (partial core/parse* context) operands)]
    (if (contains? native-functions name)
      (apply list 'call name operands)
      (let [[op-names body] (parse-function-body context name operands)]
        (core/function-call-form name op-names body operands)))))

(defn- unknown-native-function-anom [name]
  (ba/incorrect
   (format "Unknown native function `%s`." name)
   :name name))

(defmethod core/compile-op 'call
  [context form]
  (let [[name operand] (core/operands form 2)]
    (if-let [constructor (native-functions name)]
      (constructor (core/compile* context operand))
      (throw-anom (unknown-native-function-anom name)))))

;; 9.5 OperandRef
(defmethod core/parse* :elm.compiler.type/operand-ref
  [_ {:keys [name]}]
  (core/identifier-ref-form name))
