(ns blaze.elm.compiler.type-operators
  "22. Type Operators

  Section numbers are according to
  https://cql.hl7.org/04-logicalspecification.html."
  (:require
   [blaze.anomaly :as ba :refer [throw-anom]]
   [blaze.elm.compiler.core :as core]
   [blaze.elm.compiler.macros :refer [defbinop defunop reify-expr]]
   [blaze.elm.date-time :as date-time]
   [blaze.elm.protocols :as p]
   [blaze.elm.quantity :as quantity]
   [blaze.elm.util :as elm-util]
   [blaze.fhir.spec.type.system :as system]))

(set! *warn-on-reflection* true)

;; 22.1. As
(def ^:private elm-type-preds
  {'elm/boolean boolean?
   'elm/integer int?
   'elm/long system/long?
   'elm/decimal decimal?
   'elm/date system/date?
   'elm/date-time date-time/temporal?
   'elm/quantity quantity/quantity?
   'elm/string string?})

(defn- unknown-type-anom [type]
  (ba/incorrect (format "Unknown type `%s`." (pr-str type)) :type type))

(defn- list-type? [type]
  (and (seq? type) (= 'list (first type)) (= 2 (count type))))

(defn- type-pred
  "Returns the predicate of the `type` form, a type symbol like `elm/integer`
  or `fhir/Patient` or a list type like `(list elm/integer)`."
  [type]
  (cond
    (list-type? type)
    (let [pred (type-pred (second type))]
      (fn matches-type? [x]
        (every? pred x)))

    (and (symbol? type) (= "fhir" (namespace type)))
    (let [fhir-type (keyword "fhir" (name type))]
      #(identical? fhir-type (:fhir/type %)))

    :else
    (or (elm-type-preds type) (throw-anom (unknown-type-anom type)))))

(defn- as-elm-named-type-form [type-name]
  (case type-name
    "Boolean" 'elm/boolean
    "Integer" 'elm/integer
    "DateTime" 'elm/date-time
    "Quantity" 'elm/quantity
    (throw-anom
     (ba/unsupported
      (format "Unsupported ELM type `%s` in As expression." type-name)
      :type-name type-name))))

(defn- as-named-type-form [type-name]
  (let [[type-ns type-name] (elm-util/parse-qualified-name type-name)]
    (case type-ns
      "http://hl7.org/fhir"
      (symbol "fhir" type-name)
      "urn:hl7-org:elm-types:r1"
      (as-elm-named-type-form type-name)
      (throw-anom
       (ba/unsupported
        (format "Unsupported type namespace `%s` in As expression." type-ns)
        :type-ns type-ns)))))

(defn- as-type-specifier-form [as-type-specifier]
  (case (:type as-type-specifier)
    "NamedTypeSpecifier"
    (as-named-type-form (:name as-type-specifier))

    "ListTypeSpecifier"
    (list 'list (as-type-specifier-form (:elementType as-type-specifier)))

    (throw-anom
     (ba/unsupported
      (format "Unsupported type specifier type `%s` in As expression."
              (:type as-type-specifier))
      :type-specifier-type (:type as-type-specifier)))))

(defn- as-type-form
  [{as-type :asType as-type-specifier :asTypeSpecifier :as expression}]
  (cond
    as-type
    (as-named-type-form as-type)

    as-type-specifier
    (as-type-specifier-form as-type-specifier)

    :else
    (throw-anom
     (ba/fault
      "Invalid As expression without `as-type` and `as-type-specifier`."
      :expression expression))))

(defn as-op [type pred operand]
  (reify-expr core/Expression
    (-resolve-refs [_ expression-defs]
      (as-op type pred (core/-resolve-refs operand expression-defs)))
    (-eval [_ context resource scope]
      (let [value (core/-eval operand context resource scope)]
        (when (pred value)
          value)))
    (-form [_]
      `(~'as ~type ~(core/-form operand)))))

(defmethod core/parse* :elm.compiler.type/as
  [context {:keys [operand] :as expression}]
  (when-some [operand (core/parse* context operand)]
    (list 'as (as-type-form expression) operand)))

(defmethod core/compile-op 'as
  [context form]
  (let [[type operand] (core/operands form 2)]
    (when-some [operand (core/compile* context operand)]
      (as-op type (type-pred type) operand))))

;; TODO 22.2. CanConvert

;; 22.3. CanConvertQuantity
(defbinop can-convert-quantity [x unit]
  (p/can-convert-quantity x unit))

;; 22.4. Children
(defunop children
  {:operand-key :source}
  [source]
  (p/children source))

;; TODO 22.5. Convert

;; 22.6. ConvertQuantity
(defbinop convert-quantity [x unit]
  (p/convert-quantity x unit))

;; 22.7. ConvertsToBoolean
(defunop converts-to-boolean [operand]
  (when (some? operand)
    (some? (p/to-boolean operand))))

;; 22.8. ConvertsToDate
(defn- converts-to-date-op [operand]
  (reify-expr core/Expression
    (-attach-cache [_ cache]
      (core/attach-cache-helper converts-to-date-op cache operand))
    (-resolve-refs [_ expression-defs]
      (core/resolve-refs-helper converts-to-date-op expression-defs operand))
    (-optimize [_ db]
      (core/optimize-helper converts-to-date-op db operand))
    (-eval [_ {:keys [now] :as context} resource scope]
      (when-let [operand (core/-eval operand context resource scope)]
        (when (some? operand)
          (some? (p/to-date operand now)))))
    (-form [_]
      (list 'converts-to-date (core/-form operand)))))

(defmethod core/parse* :elm.compiler.type/converts-to-date
  [context {:keys [operand]}]
  (list 'converts-to-date (core/parse* context operand)))

(defmethod core/compile-op 'converts-to-date
  [context form]
  (let [[operand] (core/operands form 1)]
    (some-> (core/compile* context operand) converts-to-date-op)))

;; 22.9. ConvertsToDateTime
(defn converts-to-date-time-op [operand]
  (reify-expr core/Expression
    (-attach-cache [_ cache]
      (core/attach-cache-helper converts-to-date-time-op cache operand))
    (-resolve-refs [_ expression-defs]
      (core/resolve-refs-helper converts-to-date-time-op expression-defs operand))
    (-optimize [_ db]
      (core/optimize-helper converts-to-date-time-op db operand))
    (-eval [_ {:keys [now] :as context} resource scope]
      (when-let [operand (core/-eval operand context resource scope)]
        (when (some? operand)
          (some? (p/to-date-time operand now)))))
    (-form [_]
      (list 'converts-to-date-time (core/-form operand)))))

(defmethod core/parse* :elm.compiler.type/converts-to-date-time
  [context {:keys [operand]}]
  (list 'converts-to-date-time (core/parse* context operand)))

(defmethod core/compile-op 'converts-to-date-time
  [context form]
  (when-let [operand (core/compile* context (first (core/operands form 1)))]
    (if (system/date? operand)
      (some? (p/to-date-time operand nil))
      (converts-to-date-time-op operand))))

;; 22.10. ConvertsToDecimal
(defunop converts-to-decimal [operand]
  (when (some? operand)
    (some? (p/to-decimal operand))))

;; 22.11. ConvertsToLong
(defunop converts-to-long [operand]
  (when (some? operand)
    (some? (p/to-long operand))))

;; 22.12. ConvertsToInteger
(defunop converts-to-integer [operand]
  (when (some? operand)
    (some? (p/to-integer operand))))

;; 22.13. ConvertsToQuantity
(defunop converts-to-quantity [operand]
  (when (some? operand)
    (some? (p/to-quantity operand))))

;; 22.14. ConvertsToRatio
(defunop converts-to-ratio [operand]
  (when (some? operand)
    (some? (p/to-ratio operand))))

;; 22.15. ConvertsToString
(defunop converts-to-string [operand]
  (when (some? operand)
    (some? (p/to-string operand))))

;; 22.16. ConvertsToTime
(defn- converts-to-time-op [operand]
  (reify-expr core/Expression
    (-attach-cache [_ cache]
      (core/attach-cache-helper converts-to-time-op cache operand))
    (-resolve-refs [_ expression-defs]
      (core/resolve-refs-helper converts-to-time-op expression-defs operand))
    (-optimize [_ db]
      (core/optimize-helper converts-to-time-op db operand))
    (-eval [_ {:keys [now] :as context} resource scope]
      (when-some [operand (core/-eval operand context resource scope)]
        (some? (p/to-time operand now))))
    (-form [_]
      (list 'converts-to-time (core/-form operand)))))

(defmethod core/parse* :elm.compiler.type/converts-to-time
  [context {:keys [operand]}]
  (list 'converts-to-time (core/parse* context operand)))

(defmethod core/compile-op 'converts-to-time
  [context form]
  (let [[operand] (core/operands form 1)]
    (some-> (core/compile* context operand) converts-to-time-op)))

;; 22.17. Descendents
(defunop descendents
  {:operand-key :source}
  [source]
  (p/descendents source))

;; 22.18. Is
(defmulti ^:private is-elm-named-type-form
  "Returns the type symbol of the ELM type with `type-name`."
  {:arglists '([type-name])}
  identity)

(defmethod is-elm-named-type-form "Boolean" [_] 'elm/boolean)
(defmethod is-elm-named-type-form "Integer" [_] 'elm/integer)
(defmethod is-elm-named-type-form "Long" [_] 'elm/long)
(defmethod is-elm-named-type-form "Decimal" [_] 'elm/decimal)
(defmethod is-elm-named-type-form "Date" [_] 'elm/date)
(defmethod is-elm-named-type-form "DateTime" [_] 'elm/date-time)
(defmethod is-elm-named-type-form "Quantity" [_] 'elm/quantity)
(defmethod is-elm-named-type-form "String" [_] 'elm/string)

(defmethod is-elm-named-type-form :default
  [type-name]
  (throw-anom
   (ba/unsupported
    (format "Unsupported ELM type `%s` in Is expression." type-name)
    :type-name type-name)))

(defmulti ^:private is-qualified-type-form
  "Returns the type symbol of the type with `type-name` in the namespace
  `type-ns`."
  {:arglists '([type-ns type-name])}
  (fn [type-ns _] type-ns))

(defmethod is-qualified-type-form "http://hl7.org/fhir"
  [_ type-name]
  (symbol "fhir" type-name))

(defmethod is-qualified-type-form "urn:hl7-org:elm-types:r1"
  [_ type-name]
  (is-elm-named-type-form type-name))

(defmethod is-qualified-type-form :default
  [type-ns _]
  (throw-anom
   (ba/unsupported
    (format "Unsupported type namespace `%s` in Is expression." type-ns)
    :type-ns type-ns)))

(defn- is-named-type-form [type-name]
  (let [[type-ns type-name] (elm-util/parse-qualified-name type-name)]
    (is-qualified-type-form type-ns type-name)))

(defmulti ^:private is-type-specifier-form
  "Returns the type form of `is-type-specifier`."
  {:arglists '([is-type-specifier])}
  :type)

(defmethod is-type-specifier-form "NamedTypeSpecifier"
  [{:keys [name]}]
  (is-named-type-form name))

(defmethod is-type-specifier-form "ListTypeSpecifier"
  [{element-type :elementType}]
  (list 'list (is-type-specifier-form element-type)))

(defmethod is-type-specifier-form :default
  [{:keys [type]}]
  (throw-anom
   (ba/unsupported
    (format "Unsupported type specifier type `%s` in Is expression." type)
    :type-specifier-type type)))

(defn- is-type-form
  [{is-type :isType is-type-specifier :isTypeSpecifier}]
  (cond
    is-type
    (is-named-type-form is-type)

    is-type-specifier
    (is-type-specifier-form is-type-specifier)))

(defn is-op [type pred operand]
  (reify-expr core/Expression
    (-resolve-refs [_ expression-defs]
      (is-op type pred (core/-resolve-refs operand expression-defs)))
    (-eval [_ context resource scope]
      (pred (core/-eval operand context resource scope)))
    (-form [_]
      `(~'is ~type ~(core/-form operand)))))

(defmethod core/parse* :elm.compiler.type/is
  [context {:keys [operand] :as expression}]
  (list 'is (is-type-form expression) (core/parse* context operand)))

(defmethod core/compile-op 'is
  [context form]
  (let [[type operand] (core/operands form 2)]
    (is-op type (type-pred type) (core/compile* context operand))))

;; 22.19. ToBoolean
(defunop to-boolean [x]
  (p/to-boolean x))

;; 22.20. ToChars
(defunop to-chars [operand]
  (when (string? operand)
    (map str operand)))

;; 22.21. ToConcept
(defunop to-concept [x]
  (p/to-concept x))

;; 22.22. ToDate
(defn to-date-op [operand]
  (reify-expr core/Expression
    (-attach-cache [_ cache]
      (core/attach-cache-helper to-date-op cache operand))
    (-resolve-refs [_ expression-defs]
      (core/resolve-refs-helper to-date-op expression-defs operand))
    (-optimize [_ db]
      (core/optimize-helper to-date-op db operand))
    (-eval [_ {:keys [now] :as context} resource scope]
      (p/to-date (core/-eval operand context resource scope) now))
    (-form [_]
      (list 'to-date (core/-form operand)))))

(defmethod core/parse* :elm.compiler.type/to-date
  [context {:keys [operand]}]
  (list 'to-date (core/parse* context operand)))

(defmethod core/compile-op 'to-date
  [context form]
  (when-let [operand (core/compile* context (first (core/operands form 1)))]
    (if (system/date? operand)
      (p/to-date operand nil)
      (to-date-op operand))))

;; 22.23. ToDateTime
(defn to-date-time-op [operand]
  (reify-expr core/Expression
    (-attach-cache [_ cache]
      (core/attach-cache-helper to-date-time-op cache operand))
    (-resolve-refs [_ expression-defs]
      (core/resolve-refs-helper to-date-time-op expression-defs operand))
    (-optimize [_ db]
      (core/optimize-helper to-date-time-op db operand))
    (-eval [_ {:keys [now] :as context} resource scope]
      (p/to-date-time (core/-eval operand context resource scope) now))
    (-form [_]
      (list 'to-date-time (core/-form operand)))))

(defmethod core/parse* :elm.compiler.type/to-date-time
  [context {:keys [operand]}]
  (list 'to-date-time (core/parse* context operand)))

(defmethod core/compile-op 'to-date-time
  [context form]
  (when-let [operand (core/compile* context (first (core/operands form 1)))]
    (if (system/date? operand)
      (p/to-date-time operand nil)
      (to-date-time-op operand))))

;; 22.24. ToDecimal
(defunop to-decimal [x]
  (p/to-decimal x))

;; 22.25. ToInteger
(defunop to-integer [x]
  (p/to-integer x))

;; 22.26. ToList
(defunop to-list [x]
  (if (nil? x) [] [x]))

;; 22.27. ToLong
(defunop to-long [x]
  (p/to-long x))

;; 22.28. ToQuantity
(defunop to-quantity [x]
  (p/to-quantity x))

;; 22.29. ToRatio
(defunop to-ratio [x]
  (p/to-ratio x))

;; 22.30. ToString
(defunop to-string [x]
  (p/to-string x))

;; 22.31. ToTime
(defn- to-time-op [operand]
  (reify-expr core/Expression
    (-attach-cache [_ cache]
      (core/attach-cache-helper to-time-op cache operand))
    (-resolve-refs [_ expression-defs]
      (core/resolve-refs-helper to-time-op expression-defs operand))
    (-optimize [_ db]
      (core/optimize-helper to-time-op db operand))
    (-eval [_ {:keys [now] :as context} resource scope]
      (p/to-time (core/-eval operand context resource scope) now))
    (-form [_]
      (list 'to-time (core/-form operand)))))

(defmethod core/parse* :elm.compiler.type/to-time
  [context {:keys [operand]}]
  (list 'to-time (core/parse* context operand)))

(defmethod core/compile-op 'to-time
  [context form]
  (let [[operand] (core/operands form 1)]
    (some-> (core/compile* context operand) to-time-op)))
