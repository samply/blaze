(ns blaze.fhir-path
  (:refer-clojure :exclude [compile eval resolve str])
  (:require
   [blaze.anomaly :as ba :refer [throw-anom]]
   [blaze.coll.core :as coll]
   [blaze.fhir.spec :as fhir-spec]
   [blaze.fhir.spec.type.system :as system]
   [blaze.util :refer [str]]
   [clojure.string :as str]
   [cognitect.anomalies :as anom]
   [taoensso.timbre :as log])
  (:import
   [clojure.lang IReduceInit PersistentVector]
   [java.io StringReader]
   [org.antlr.v4.runtime CharStreams CommonTokenStream]
   [org.antlr.v4.runtime.tree TerminalNode]
   [org.cqframework.cql.gen
    fhirpathLexer fhirpathParser
    fhirpathParser$AdditiveExpressionContext
    fhirpathParser$AndExpressionContext
    fhirpathParser$BooleanLiteralContext
    fhirpathParser$DateLiteralContext
    fhirpathParser$DateTimeLiteralContext
    fhirpathParser$EqualityExpressionContext
    fhirpathParser$ExpressionContext
    fhirpathParser$FunctionContext
    fhirpathParser$FunctionInvocationContext
    fhirpathParser$IdentifierContext
    fhirpathParser$IndexerExpressionContext
    fhirpathParser$InvocationExpressionContext
    fhirpathParser$InvocationTermContext
    fhirpathParser$LiteralTermContext
    fhirpathParser$MemberInvocationContext
    fhirpathParser$NullLiteralContext
    fhirpathParser$NumberLiteralContext
    fhirpathParser$ParamListContext
    fhirpathParser$ParenthesizedTermContext
    fhirpathParser$QualifiedIdentifierContext
    fhirpathParser$StringLiteralContext
    fhirpathParser$TermExpressionContext
    fhirpathParser$TypeExpressionContext
    fhirpathParser$TypeSpecifierContext
    fhirpathParser$UnionExpressionContext]))

(set! *warn-on-reflection* true)

(defprotocol Expression
  (-eval [_ context coll])
  (-form [_]))

;; The compiler can generate static collections that will evaluate to itself
(extend-protocol Expression
  PersistentVector
  (-eval [expr _ _]
    expr)
  (-form [expr]
    expr))

(defn- operator-form?
  "Returns true if `form` is a list applying the operator `op`."
  [op form]
  (and (seq? form) (= op (first form))))

(defn- spliced-form
  "Returns the form applying `op` to `forms`, splicing in the operands of
  forms applying `op` themselves, so that `(op (op a b) c)` becomes
  `(op a b c)`."
  [op forms]
  (apply list op (mapcat #(if (operator-form? op %) (rest %) [%]) forms)))

(defn- type-specifier-form [type-specifier]
  (symbol type-specifier))

(defprotocol Resolver
  (-resolve [_ uri]
    "Resolves `uri` into a resource."))

(defn eval
  "Evaluates the FHIRPath expression on `value` with help of `resolver`.

  Returns either a collection of FHIR data or an anomaly in case of errors. The
  type of the FHIR data can be determined by calling `blaze.fhir.spec/fhir-type`
  on it."
  {:arglists '([resolver expr value])}
  [resolver expr value]
  (-> (ba/try-anomaly (-eval expr {:resolver resolver} [value]))
      (ba/exceptionally #(assoc % :expression expr :value value))))

(defn- convertible?
  "See: http://hl7.org/fhirpath/index.html#conversion"
  [type item]
  (if (identical? type (system/type item))
    true
    (case [(system/type item) type]
      ([:system/integer :system/decimal]
       [:system/date :system/date-time])
      true
      false)))

(defn- convert
  "See: http://hl7.org/fhirpath/index.html#conversion"
  [type item]
  (if (identical? type (system/type item))
    item
    (case [(system/type item) type]
      [:system/integer :system/decimal]
      (BigDecimal/valueOf (long item)))))

(defn- convert-fhir-primitive
  "Converts `x` to a system type if it is a primitive FHIR type.

  See: https://build.fhir.org/fhirpath.html#types"
  [x]
  (cond-> x (fhir-spec/primitive-val? x) :value))

;; See: http://hl7.org/fhirpath/index.html#singleton-evaluation-of-collections
(defn- singleton-evaluation-msg [coll]
  (format "unable to evaluate `%s` as singleton" (pr-str coll)))

(defn- singleton [type coll]
  (case (coll/count coll)
    1 (let [value (convert-fhir-primitive (coll/nth coll 0))]
        (cond
          (convertible? type value) (convert type value)
          (identical? :system/boolean type) true
          :else (throw-anom (ba/incorrect (singleton-evaluation-msg coll)))))

    0 coll

    (throw-anom (ba/incorrect (singleton-evaluation-msg coll)))))

(deftype StartExpression []
  Expression
  (-eval [_ _ coll]
    coll)
  (-form [_]
    'Resource))

(deftype TypedStartExpression [type-name rf]
  Expression
  (-eval [_ _ coll]
    (.reduce ^IReduceInit coll rf []))
  (-form [_]
    (symbol type-name)))

(defn- typed-start-expression [type-name]
  (let [fhir-type (keyword "fhir" type-name)
        pred #(identical? fhir-type (:fhir/type %))]
    (->TypedStartExpression type-name ((filter pred) conj))))

(deftype GetChildrenExpression [key f]
  Expression
  (-eval [_ _ coll]
    (.reduce ^IReduceInit coll f []))
  (-form [_]
    key))

(defn- get-children-expression [key]
  (->GetChildrenExpression
   key
   (fn [res item]
     (let [val (get item key)]
       (cond
         (instance? IReduceInit val) (.reduce ^IReduceInit val conj res)
         (some? val) (conj res val)
         :else res)))))

(deftype InvocationExpression [expression invocation]
  Expression
  (-eval [_ context coll]
    (-eval invocation context (-eval expression context coll)))
  (-form [_]
    (spliced-form '-> [(-form expression) (-form invocation)])))

;; 6.6.3. + (addition)

(deftype PlusExpression [left-expr right-expr]
  Expression
  (-eval [_ context coll]
    (let [left (singleton :system/string (-eval left-expr context coll))
          right (singleton :system/string (-eval right-expr context coll))]
      (cond
        (empty? left) []
        (empty? right) []
        :else [(str left right)])))
  (-form [_]
    (list '+ (-form left-expr) (-form right-expr))))

(defn- is-type-specifier-msg [coll]
  (format "is type specifier with more than one item at the left side `%s`"
          (pr-str coll)))

(deftype IsTypeExpression [expression type-specifier]
  Expression
  (-eval [_ context coll]
    (let [coll (-eval expression context coll)]
      (case (coll/count coll)
        0 coll

        1 [(identical? type-specifier (:fhir/type (coll/nth coll 0)))]

        (throw-anom (ba/incorrect (is-type-specifier-msg coll))))))
  (-form [_]
    (list 'is (-form expression) (type-specifier-form type-specifier))))

(deftype AsTypeExpression [expression type-specifier]
  Expression
  (-eval [_ context coll]
    (let [coll (-eval expression context coll)]
      (case (coll/count coll)
        0 []

        1 (if (identical? type-specifier (:fhir/type (coll/nth coll 0)))
            coll
            [])

        ;; HACK: normally multiple items should throw an error. However, in R4 many
        ;; FHIRPath expressions of search parameters use the as type specifier wrongly.
        ;; Please remove that hack for R5.
        (filterv #(identical? type-specifier (:fhir/type %)) coll))))
  (-form [_]
    (list 'as (-form expression) (type-specifier-form type-specifier))))

(deftype UnionExpression [e1 e2]
  Expression
  (-eval [_ context coll]
    (let [c1 (-eval e1 context coll)
          c2 (-eval e2 context coll)]
      (case (coll/count c1)
        0 (case (coll/count c2)
            (0 1) c2
            (vec (set c2)))
        1 (case (coll/count c2)
            0 c1
            1 (if (= c1 c2) c1 (conj c1 (coll/nth c2 0)))
            (vec (conj (set c2) (coll/nth c1 0))))
        (vec (.reduce ^IReduceInit c2 conj (set c1))))))
  (-form [_]
    (spliced-form 'union [(-form e1) (-form e2)])))

(deftype EqualExpression [left-expr right-expr]
  Expression
  (-eval [_ context coll]
    (let [left (-eval left-expr context coll)
          right (-eval right-expr context coll)]
      (cond
        (or (empty? left) (empty? right)) []
        (not= (count left) (count right)) [false]
        :else
        (loop [[l & ls] left [r & rs] right]
          (if (system/equals (convert-fhir-primitive l) (convert-fhir-primitive r))
            (if (empty? ls)
              [true]
              (recur ls rs))
            [false])))))
  (-form [_]
    (list '= (-form left-expr) (-form right-expr))))

(deftype NotEqualExpression [left-expr right-expr]
  Expression
  (-eval [_ context coll]
    (let [left (-eval left-expr context coll)
          right (-eval right-expr context coll)]
      (cond
        (or (empty? left) (empty? right)) []
        (not= (count left) (count right)) [false]
        :else
        (loop [[l & ls] left [r & rs] right]
          (if (system/equals (convert-fhir-primitive l) (convert-fhir-primitive r))
            (if (empty? ls)
              [false]
              (recur ls rs))
            [true])))))
  (-form [_]
    (list '!= (-form left-expr) (-form right-expr))))

;; See: http://hl7.org/fhirpath/index.html#and
(deftype AndExpression [expr-a expr-b]
  Expression
  (-eval [_ context coll]
    (let [a (singleton :system/boolean (-eval expr-a context coll))]
      (if (false? a)
        [false]

        (let [b (singleton :system/boolean (-eval expr-b context coll))]
          (cond
            (false? b) [false]
            (and (true? a) (true? b)) [true]
            :else [])))))
  (-form [_]
    (list 'and (-form expr-a) (-form expr-b))))

(deftype AsFunctionExpression [type-specifier]
  Expression
  (-eval [_ _ coll]
    (case (coll/count coll)
      0 coll

      1 (if (identical? type-specifier (:fhir/type (coll/nth coll 0)))
          coll
          [])

      ;; HACK: normally multiple items should throw an error. However, in R4 many
      ;; FHIRPath expressions of search parameters use the as type specifier wrongly.
      ;; Please remove that hack for R5.
      (filterv #(identical? type-specifier (:fhir/type %)) coll)))
  (-form [_]
    (list 'fn/as (type-specifier-form type-specifier))))

(deftype OfTypeFunctionExpression [type-specifier]
  Expression
  (-eval [_ _ coll]
    (filterv #(identical? type-specifier (:fhir/type %)) coll))
  (-form [_]
    (list 'fn/ofType (type-specifier-form type-specifier))))

(deftype ExistsFunctionExpression []
  Expression
  (-eval [_ _ coll]
    [(if (empty? coll) false true)])
  (-form [_]
    '(fn/exists)))

(deftype ExistsWithCriteriaFunctionExpression [criteria]
  Expression
  (-eval [_ _ _]
    (throw-anom (ba/unsupported "unsupported `exists` function with criteria")))
  (-form [_]
    (list 'fn/exists (-form criteria))))

(defmulti ^IReduceInit resolve (fn [_ item] (or (:fhir/type item) (system/type item))))

(defn- resolve* [resolver uri]
  (if-let [resource (-resolve resolver uri)]
    [resource]
    []))

(defmethod resolve :system/string [{:keys [resolver]} uri]
  (resolve* resolver uri))

(defmethod resolve :fhir/Reference [{:keys [resolver]} reference]
  (resolve* resolver (-> reference :reference :value)))

(defmethod resolve :default [_ {:fhir/keys [type] :as item}]
  (log/warn (format "Skip resolving %s `%s`." (name type) (pr-str item)))
  [])

(deftype ResolveFunctionExpression []
  Expression
  (-eval [_ context coll]
    (.reduce ^IReduceInit coll #(.reduce (resolve context %2) conj %1) []))
  (-form [_]
    '(fn/resolve)))

;; 5.2. Filtering and projection

;; 5.2.1. where(criteria : expression) : collection

;; See: http://hl7.org/fhirpath/#wherecriteria-expression-collection
(defn- non-boolean-result-msg [{:fhir/keys [type] :as x}]
  (format "non-boolean result `%s` of type `%s` while evaluating where function criteria"
          (pr-str x) type))

(defn- multiple-result-msg [x]
  (format "multiple result items `%s` while evaluating where function criteria"
          (pr-str x)))

(deftype WhereFunctionExpression [criteria where-rf]
  Expression
  (-eval [_ context coll]
    (.reduce ^IReduceInit coll (where-rf context) []))
  (-form [_]
    (list 'fn/where (-form criteria))))

(defn- where-function-expr [criteria]
  (->WhereFunctionExpression
   criteria
   (fn [context]
     ((filter
       (fn [item]
         (let [coll (-eval criteria context [item])]
           (case (coll/count coll)
             0 false

             1 (let [first (coll/nth coll 0)]
                 (if (identical? :system/boolean (system/type first))
                   first
                   (throw-anom (ba/incorrect (non-boolean-result-msg first)))))

             (throw-anom (ba/incorrect (multiple-result-msg coll)))))))
      conj))))

;; 5.3. Subsetting

;; 5.3.1. [ index : Integer ] : collection

(deftype IndexerExpression [expression index]
  Expression
  (-eval [_ context coll]
    (let [coll (-eval expression context coll)
          idx (singleton :system/integer (-eval index context coll))
          res (coll/nth coll idx nil)]
      (if (nil? res) [] [res])))
  (-form [_]
    (list 'index (-form expression) (-form index))))

;; 5.3.3. first() : collection

(deftype FirstFunctionExpression []
  Expression
  (-eval [_ _ coll]
    (if (empty? coll) [] [(first coll)]))
  (-form [_]
    '(fn/first)))

;; Additional functions (https://www.hl7.org/fhir/fhirpath.html#functions)

(deftype ExtensionFunctionExpression [url-expr rf]
  Expression
  (-eval [_ _ coll]
    (.reduce ^IReduceInit coll rf []))
  (-form [_]
    (if url-expr
      (list 'fn/extension (-form url-expr))
      '(fn/extension))))

(defn- extension-function-expr [url-expr]
  (let [url-pred (set url-expr)
        xf (comp (mapcat :extension) (filter (comp url-pred :url)))]
    (->ExtensionFunctionExpression url-expr (xf conj))))

;; Parser
;;
;; The parser turns the ANTLR parse tree of a FHIRPath expression into a form.

(def ^:private type-specifier-functions
  "Functions taking a type specifier as first parameter."
  #{"as" "ofType"})

(def ^:private escapes
  "The characters of FHIRPath string escapes, except unicode escapes, by the
  character following the backslash."
  {\' \' \" \" \` \` \\ \\ \/ \/ \f \formfeed \n \newline \r \return
   \t \tab})

(defn- unescape-match [[match escape]]
  (if (= 5 (count escape))
    (str (char (Integer/parseInt (subs escape 1) 16)))
    (str (escapes (first escape) match))))

(defn- unescape
  "Replaces the escapes in the string literal content `s` by the characters
  they stand for. Leaves unknown escapes, like `\\u` without four hex digits,
  as they are."
  [s]
  (str/replace s #"\\(u[0-9a-fA-F]{4}|.)" unescape-match))

(defprotocol FPParser
  (-parse [ctx]))

(defn- type-specifier-param
  "Returns the type specifier form of the parameter `form`, if it's a type
  name like `Quantity` or `code`."
  [form]
  (if (or (simple-symbol? form) (simple-keyword? form))
    (symbol "fhir" (name form))
    form))

(defn- parse-params [function-name ^fhirpathParser$ParamListContext params-ctx]
  (cond-> (mapv -parse (some-> params-ctx .expression))
    (and (type-specifier-functions function-name) (some? params-ctx))
    (update 0 type-specifier-param)))

(extend-protocol FPParser
  fhirpathParser$ExpressionContext
  (-parse [ctx]
    (let [token (.getText (.getOffendingToken (.-exception ctx)))]
      (throw-anom (ba/fault (format "Error while parsing token `%s`" token)))))

  fhirpathParser$TermExpressionContext
  (-parse [ctx]
    (-parse (.term ctx)))

  fhirpathParser$InvocationExpressionContext
  (-parse [ctx]
    (spliced-form '-> [(-parse (.expression ctx)) (-parse (.invocation ctx))]))

  fhirpathParser$IndexerExpressionContext
  (-parse [ctx]
    (list 'index (-parse (.expression ctx 0)) (-parse (.expression ctx 1))))

  fhirpathParser$AdditiveExpressionContext
  (-parse [ctx]
    (case (.getText (.getSymbol ^TerminalNode (.getChild ctx 1)))
      "+"
      (list '+ (-parse (.expression ctx 0)) (-parse (.expression ctx 1)))))

  fhirpathParser$TypeExpressionContext
  (-parse [ctx]
    (list (if (= "is" (.getText (.getSymbol ^TerminalNode (.getChild ctx 1)))) 'is 'as)
          (-parse (.expression ctx))
          (-parse (.typeSpecifier ctx))))

  fhirpathParser$UnionExpressionContext
  (-parse [ctx]
    (let [[e1 e2 :as exprs] (.expression ctx)]
      (when-not (= 2 (count exprs))
        (throw-anom
         (ba/fault
          (format "UnionExpressionContext with %d expressions" (count exprs)))))
      (spliced-form 'union [(-parse e1) (-parse e2)])))

  fhirpathParser$EqualityExpressionContext
  (-parse [ctx]
    (case (.getText (.getSymbol ^TerminalNode (.getChild ctx 1)))
      "="
      (list '= (-parse (.expression ctx 0)) (-parse (.expression ctx 1)))
      "!="
      (list '!= (-parse (.expression ctx 0)) (-parse (.expression ctx 1)))))

  fhirpathParser$AndExpressionContext
  (-parse [ctx]
    (list 'and (-parse (.expression ctx 0)) (-parse (.expression ctx 1))))

  fhirpathParser$InvocationTermContext
  (-parse [ctx]
    (-parse (.invocation ctx)))

  fhirpathParser$LiteralTermContext
  (-parse [ctx]
    (-parse (.literal ctx)))

  fhirpathParser$ParenthesizedTermContext
  (-parse [ctx]
    (-parse (.expression ctx)))

  fhirpathParser$NullLiteralContext
  (-parse [_]
    [])

  fhirpathParser$BooleanLiteralContext
  (-parse [ctx]
    [(Boolean/valueOf (.getText (.getSymbol ^TerminalNode (.getChild ctx 0))))])

  fhirpathParser$StringLiteralContext
  (-parse [ctx]
    (let [text (.getText (.getSymbol (.STRING ctx)))]
      [(unescape (subs text 1 (dec (count text))))]))

  fhirpathParser$NumberLiteralContext
  (-parse [ctx]
    (let [text (.getText (.getSymbol (.NUMBER ctx)))]
      [(try
         (Integer/parseInt text)
         (catch NumberFormatException _
           (BigDecimal. text)))]))

  fhirpathParser$DateLiteralContext
  (-parse [ctx]
    (let [text (subs (.getText (.getSymbol (.DATE ctx))) 1)]
      [(system/parse-date text)]))

  fhirpathParser$DateTimeLiteralContext
  (-parse [ctx]
    (let [text (subs (.getText (.getSymbol (.DATETIME ctx))) 1)
          text (if (str/ends-with? text "T") (subs text 0 (dec (count text))) text)]
      [(system/parse-date-time text)]))

  fhirpathParser$MemberInvocationContext
  (-parse [ctx]
    (let [[first-char :as identifier] (-parse (.identifier ctx))]
      (if (Character/isUpperCase ^char first-char)
        (symbol identifier)
        (keyword identifier))))

  fhirpathParser$FunctionInvocationContext
  (-parse [ctx]
    (-parse (.function ctx)))

  fhirpathParser$FunctionContext
  (-parse [ctx]
    (let [name (-parse (.identifier ctx))]
      (apply list (symbol "fn" name) (parse-params name (.paramList ctx)))))

  fhirpathParser$TypeSpecifierContext
  (-parse [ctx]
    (symbol "fhir" (first (-parse (.qualifiedIdentifier ctx)))))

  fhirpathParser$QualifiedIdentifierContext
  (-parse [ctx]
    (mapv -parse (.identifier ctx)))

  fhirpathParser$IdentifierContext
  (-parse [ctx]
    (when-let [^TerminalNode node (.getChild ctx 0)]
      (.getText (.getSymbol node)))))

(defn- parser
  "Creates an ANTLR FHIRPath parser for `expr` with error listeners removed."
  ^fhirpathParser [^String expr]
  (let [r (StringReader. expr)
        s (CharStreams/fromReader r)
        l (fhirpathLexer. s)
        t (CommonTokenStream. l)
        p (fhirpathParser. t)]
    (.removeErrorListeners l)
    (.removeErrorListeners p)
    p))

(defn- in-expression [anomaly expr]
  (-> (update anomaly ::anom/message str (format " in expression `%s`" expr))
      (assoc :expression expr)))

(defn parse
  "Parses the FHIRPath `expr` into a form as described in `form`.

  Returns either a form or an anomaly in case of errors."
  [expr]
  (-> (ba/try-anomaly (-parse (.expression (parser expr))))
      (ba/exceptionally #(in-expression % expr))))

;; Unparser
;;
;; The unparser turns a form back into a FHIRPath expression.

(defn- invalid-form-anom [form]
  (ba/incorrect (format "invalid form `%s`" (pr-str form))))

(defn- type-specifier-form? [form]
  (and (symbol? form) (= "fhir" (namespace form))))

(defn- function-symbol? [op]
  (and (symbol? op) (= "fn" (namespace op))))

(def ^:private binary-operators
  {'+ " + " '= " = " '!= " != " 'and " and "})

(def ^:private type-operators
  {'is " is " 'as " as "})

(defn- infix-operator
  "Returns the FHIRPath infix operator of `form` with surrounding spaces or nil
  if `form` isn't an infix operator form."
  [form]
  (when (seq? form)
    (let [[op & operands] form
          n (count operands)]
      (cond
        (= 'union op)
        (when (< 1 n) " | ")

        (binary-operators op)
        (when (= 2 n) (binary-operators op))

        (type-operators op)
        (when (and (= 2 n) (type-specifier-form? (second operands)))
          (type-operators op))))))

(def ^:private string-escapes
  {\' "\\'" \\ "\\\\" \formfeed "\\f" \newline "\\n" \return "\\r"
   \tab "\\t"})

(defn- unparse-decimal
  "Returns the FHIRPath literal of the decimal `value`. Values without fraction
  get one, so that they don't parse as integers."
  [^BigDecimal value]
  (.toPlainString (cond-> value (<= (.scale value) 0) (.setScale 1))))

(defn- unparse-value [value]
  (if (integer? value)
    (str value)
    (case (system/type value)
      :system/boolean (str value)
      :system/string (str "'" (str/escape value string-escapes) "'")
      :system/decimal (unparse-decimal value)
      :system/date (str "@" value)
      :system/date-time (let [s (str value)]
                          (str "@" s (when-not (str/includes? s "T") "T")))
      (throw-anom (invalid-form-anom [value])))))

(defn- unparse-literal [[value :as literal]]
  (case (count literal)
    0 "{}"
    1 (unparse-value value)
    (throw-anom (invalid-form-anom literal))))

(declare unparse*)

(defn- unparse-operand
  "Unparses `form` as operand of an infix operator or as the start of an
  invocation chain. Infix operator forms are always parenthesized, so that no
  operator precedence has to be considered."
  [form]
  (cond->> (unparse* form) (infix-operator form) (format "(%s)")))

(defn- unparse-param [form]
  (if (type-specifier-form? form)
    (name form)
    (unparse* form)))

(defn- unparse-function [[op & params :as form]]
  (if (function-symbol? op)
    (str (name op) "(" (str/join ", " (map unparse-param params)) ")")
    (throw-anom (invalid-form-anom form))))

(defn- unparse-invocation
  "Unparses `form` as invocation following a dot in an invocation chain."
  [form]
  (cond
    (or (simple-keyword? form) (simple-symbol? form)) (name form)
    (seq? form) (unparse-function form)
    :else (throw-anom (invalid-form-anom form))))

(defn- unparse-list [[op & operands :as form]]
  (if-let [infix (infix-operator form)]
    (if (type-operators op)
      (str (unparse-operand (first operands)) infix (name (second operands)))
      (str/join infix (map unparse-operand operands)))
    (condp = op
      '-> (if (next operands)
            (str/join "." (cons (unparse-operand (first operands))
                                (map unparse-invocation (rest operands))))
            (throw-anom (invalid-form-anom form)))
      'index (if (= 2 (count operands))
               (str (unparse-operand (first operands)) "["
                    (unparse* (second operands)) "]")
               (throw-anom (invalid-form-anom form)))
      (unparse-function form))))

(defn- unparse* [form]
  (cond
    (vector? form) (unparse-literal form)
    (or (simple-keyword? form) (simple-symbol? form)) (name form)
    (seq? form) (unparse-list form)
    :else (throw-anom (invalid-form-anom form))))

(defn unparse
  "Returns the FHIRPath expression of `form`, so that `parse` returns `form`
  again.

  Returns an anomaly if `form` has no FHIRPath expression."
  [form]
  (ba/try-anomaly (unparse* form)))

;; Compiler
;;
;; The compiler turns a form into an expression.

(defn- type-specifier
  "Returns the type specifier of the FHIR type with `type-name` or throws an
  anomaly if the type doesn't exist."
  [type-name]
  (if (fhir-spec/type-exists? type-name)
    (keyword "fhir" type-name)
    (throw-anom (ba/incorrect (format "unknown FHIR type `%s`" type-name)))))

(defn- compile-type-specifier-form [form]
  (if (type-specifier-form? form)
    (type-specifier (name form))
    (throw-anom (ba/incorrect (format "invalid type specifier `%s`" (pr-str form))))))

(defmulti ^:private compile-op
  "Compiles the list `form` into an expression, dispatching on its operator."
  {:arglists '([form])}
  first)

(defn- compile-literal-value
  "Returns the integer `value` as `Integer`, the type the parser uses for
  integer literals. Returns other values unchanged."
  [value]
  (if (and (integer? value) (not (instance? Integer value)))
    (if (<= Integer/MIN_VALUE value Integer/MAX_VALUE)
      (Integer/valueOf (int value))
      (throw-anom (ba/incorrect (format "integer literal `%s` out of range" value))))
    value))

(defn- compile* [form]
  (cond
    (vector? form) (mapv compile-literal-value form)
    (simple-keyword? form) (get-children-expression form)
    (= 'Resource form) (->StartExpression)
    (simple-symbol? form) (typed-start-expression (name form))
    (seq? form) (compile-op form)
    :else (throw-anom (invalid-form-anom form))))

(defn- compile-variadic-form
  "Compiles the operator `form` with at least two operands by left-folding
  them with `f`."
  [f [_ & operands :as form]]
  (if (next operands)
    (reduce #(f %1 (compile* %2)) (compile* (first operands))
            (rest operands))
    (throw-anom (invalid-form-anom form))))

(defn- compile-binary-form
  "Compiles the operator `form` with two operands by calling `f` with them."
  [f [_ & operands :as form]]
  (if (= 2 (count operands))
    (f (compile* (first operands)) (compile* (second operands)))
    (throw-anom (invalid-form-anom form))))

(defn- compile-type-form
  "Compiles the operator `form` with an operand and a type specifier by
  calling `f` with them."
  [f [_ & operands :as form]]
  (if (= 2 (count operands))
    (f (compile* (first operands))
       (compile-type-specifier-form (second operands)))
    (throw-anom (invalid-form-anom form))))

(defn- compile-nullary-form
  "Compiles the function `form` without parameters by calling `f`."
  [f [_ & params :as form]]
  (if (empty? params)
    (f)
    (throw-anom (invalid-form-anom form))))

(defmethod compile-op '-> [form]
  (compile-variadic-form ->InvocationExpression form))

(defmethod compile-op 'union [form]
  (compile-variadic-form ->UnionExpression form))

(defmethod compile-op '+ [form]
  (compile-binary-form ->PlusExpression form))

(defmethod compile-op '= [form]
  (compile-binary-form ->EqualExpression form))

(defmethod compile-op '!= [form]
  (compile-binary-form ->NotEqualExpression form))

(defmethod compile-op 'and [form]
  (compile-binary-form ->AndExpression form))

(defmethod compile-op 'index [form]
  (compile-binary-form ->IndexerExpression form))

(defmethod compile-op 'is [form]
  (compile-type-form ->IsTypeExpression form))

(defmethod compile-op 'as [form]
  (compile-type-form ->AsTypeExpression form))

(defmethod compile-op 'fn/as [[_ & params :as form]]
  (case (count params)
    0 (throw-anom (ba/incorrect "missing type specifier in `as` function"))
    1 (->AsFunctionExpression (compile-type-specifier-form (first params)))
    (throw-anom (invalid-form-anom form))))

(defmethod compile-op 'fn/ofType [[_ & params :as form]]
  (case (count params)
    0 (throw-anom (ba/incorrect "missing type specifier in `ofType` function"))
    1 (->OfTypeFunctionExpression (compile-type-specifier-form (first params)))
    (throw-anom (invalid-form-anom form))))

(defmethod compile-op 'fn/where [[_ & params :as form]]
  (case (count params)
    0 (throw-anom (ba/incorrect "missing criteria in `where` function"))
    1 (where-function-expr (compile* (first params)))
    (throw-anom (invalid-form-anom form))))

(defmethod compile-op 'fn/exists [[_ & params :as form]]
  (case (count params)
    0 (->ExistsFunctionExpression)
    1 (->ExistsWithCriteriaFunctionExpression (compile* (first params)))
    (throw-anom (invalid-form-anom form))))

(defmethod compile-op 'fn/extension [[_ & params :as form]]
  (case (count params)
    0 (extension-function-expr nil)
    1 (extension-function-expr (compile* (first params)))
    (throw-anom (invalid-form-anom form))))

(defmethod compile-op 'fn/first [form]
  (compile-nullary-form ->FirstFunctionExpression form))

(defmethod compile-op 'fn/resolve [form]
  (compile-nullary-form ->ResolveFunctionExpression form))

(defmethod compile-op :default [[op :as form]]
  (throw-anom
   (if (function-symbol? op)
     (ba/incorrect (format "unknown function `%s`" (name op)) :form form)
     (invalid-form-anom form))))

(defn- in-unparsed-expression
  "Names the expression of `form` in `anomaly` if `form` can be unparsed."
  [anomaly form]
  (let [expr (unparse form)]
    (cond-> anomaly (string? expr) (in-expression expr))))

(defn compile
  "Compiles `form`, as returned by `parse` or `form`, into a FHIRPath
  expression.

  Returns either a compiled FHIRPath expression or an anomaly in case of
  errors."
  [form]
  (-> (ba/try-anomaly (compile* form))
      (ba/exceptionally #(in-unparsed-expression % form))))

(defn form
  "Returns the form of the compiled FHIRPath `expression`.

  A form is Clojure data mirroring the FHIRPath source:
   * a type name like `Observation` or `Resource` is a symbol,
   * a member name like `subject` is a keyword,
   * an invocation chain is a threading form like `(-> Observation :subject)`,
   * a function invocation is a list headed by the function name in the `fn`
     namespace, like `(fn/where (is (fn/resolve) fhir/Patient))` or
     `(fn/ofType fhir/Quantity)`,
   * a type specifier is a symbol in the `fhir` namespace like `fhir/Patient`,
   * an operator is a list headed by an unqualified symbol, like
     `(union a b)`, `(= a b)`, `(!= a b)`, `(+ a b)`, `(and a b)`,
     `(is a fhir/Patient)`, `(as a fhir/Quantity)` or `(index a [0])` and
   * a literal is a vector of its values like `[\"foo\"]` or `[]`.

  Unions of more than two branches are flattened into a single `union` form."
  [expression]
  (-form expression))

(defn union-branches
  "Returns the branches of the top-level union of `form`.

  A non-union form is returned as a single-element vector."
  [form]
  (if (operator-form? 'union form)
    (vec (rest form))
    [form]))

(def ^:private filter-functions
  '#{fn/as fn/ofType fn/where})

(defn- filter-function-form? [form]
  (and (seq? form) (contains? filter-functions (first form))))

(defn- navigation
  "Returns the vector of the type symbol and the member keywords `form`
  navigates along or nil if `form` does more than navigating to elements and
  filtering them."
  [form]
  (cond
    (simple-symbol? form) [form]
    (operator-form? 'as form) (navigation (second form))
    (operator-form? '-> form)
    (let [[_ start & invocations] form]
      (when-let [navigation (navigation start)]
        (reduce
         (fn [navigation invocation]
           (cond
             (simple-keyword? invocation) (conj navigation invocation)
             (filter-function-form? invocation) navigation
             :else (reduced nil)))
         navigation
         invocations)))))

(defn element-path
  "Returns the form of the path to the elements the FHIRPath `form` selects,
  like `(-> Observation :subject)` for
  `(-> Observation :subject (fn/where (is (fn/resolve) fhir/Patient)))`.

  A form selects the elements of its path if it starts at a type, navigates to
  elements and only filters them with `as`, `ofType` or `where`. Returns nil
  for other forms."
  [form]
  (let [navigation (navigation form)]
    (when (next navigation)
      (apply list '-> navigation))))
