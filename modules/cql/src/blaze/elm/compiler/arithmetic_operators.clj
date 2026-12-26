(ns blaze.elm.compiler.arithmetic-operators
  "16. Arithmetic Operators

  Section numbers are according to
  https://cql.hl7.org/04-logicalspecification.html."
  (:require
   [blaze.anomaly :as ba :refer [throw-anom]]
   [blaze.elm.compiler.core :as core]
   [blaze.elm.compiler.macros :refer [defbinop defunop fold reify-expr]]
   [blaze.elm.date-time :as date-time]
   [blaze.elm.decimal :as decimal]
   [blaze.elm.protocols :as p]
   [blaze.elm.util :as elm-util]))

;; 16.1. Abs
(defunop abs [x]
  (p/abs x))

;; 16.2. Add
(defbinop add [x y]
  (p/add x y))

;; 16.3. Ceiling
(defunop ceiling [x]
  (p/ceiling x))

;; 16.4. Divide
(defbinop divide [x y]
  (p/divide x y))

;; 16.5. Exp
(defunop exp [x]
  (p/exp x))

;; 16.6. Floor
(defunop floor [x]
  (p/floor x))

;; TODO: 16.7. HighBoundary

;; 16.8. Log
(defbinop log [x base]
  (p/log x base))

;; TODO: 16.9. LowBoundary

;; 16.10. Ln
(defunop ln [x]
  (p/ln x))

;; 16.11. MaxValue
(defn- incorrect-type-anom [type]
  (ba/incorrect (format "Incorrect type `%s`." type) :type type))

(defn- incorrect-type-ns-anom [ns type]
  (ba/incorrect (format "Incorrect type namespace `%s`." ns) :type type))

(defn- parse-value-type
  "Returns the type symbol of the ELM `value-type` of MaxValue and MinValue."
  [value-type]
  (let [[ns name] (elm-util/parse-qualified-name value-type)]
    (if (= "urn:hl7-org:elm-types:r1" ns)
      (symbol "elm" (elm-util/pascal->kebab name))
      (throw-anom (incorrect-type-ns-anom ns value-type)))))

(defn max-value
  "Returns the maximum value of the point `type`, a type symbol like
  `elm/integer`."
  [type]
  (condp = type
    'elm/integer (long Integer/MAX_VALUE)
    'elm/long Long/MAX_VALUE
    'elm/decimal decimal/max
    'elm/date date-time/max-date
    'elm/date-time date-time/max-date-time
    'elm/time date-time/max-time
    (throw-anom (incorrect-type-anom type))))

(defmethod core/parse* :elm.compiler.type/max-value
  [_ {type :valueType}]
  (list 'max-value (parse-value-type type)))

(defmethod core/compile-op 'max-value
  [_ form]
  (let [[type] (core/operands form 1)]
    (max-value type)))

;; 16.12. MinValue
(defn min-value
  "Returns the minimum value of the point `type`, a type symbol like
  `elm/integer`."
  [type]
  (condp = type
    'elm/integer (long Integer/MIN_VALUE)
    'elm/long Long/MIN_VALUE
    'elm/decimal decimal/min
    'elm/date date-time/min-date
    'elm/date-time date-time/min-date-time
    'elm/time date-time/min-time
    (throw-anom (incorrect-type-anom type))))

(defmethod core/parse* :elm.compiler.type/min-value
  [_ {type :valueType}]
  (list 'min-value (parse-value-type type)))

(defmethod core/compile-op 'min-value
  [_ form]
  (let [[type] (core/operands form 1)]
    (min-value type)))

;; 16.13. Modulo
(defbinop modulo [num div]
  (p/modulo num div))

;; 16.14. Multiply
(defbinop multiply [x y]
  (p/multiply x y))

;; 16.15. Negate
(defunop negate [x]
  (p/negate x))

;; 16.16. Power
(defbinop power [x exp]
  (p/power x exp))

;; TODO: 16.17. Precision

;; 16.18. Predecessor
(defunop predecessor [x]
  (p/predecessor x))

;; 16.19. Round
(defn- round-op [operand precision]
  (reify-expr core/Expression
    (-attach-cache [_ cache]
      (core/attach-cache-helper round-op cache operand precision))
    (-resolve-refs [_ expression-defs]
      (core/resolve-refs-helper round-op expression-defs operand precision))
    (-optimize [_ db]
      (core/optimize-helper round-op db operand precision))
    (-eval [_ context resource scope]
      (p/round (core/-eval operand context resource scope)
               (core/-eval precision context resource scope)))
    (-form [_]
      (->> (some-> (core/-form precision) list)
           (cons (core/-form operand))
           (cons 'round)))))

(defmethod core/parse* :elm.compiler.type/round
  [context {:keys [operand precision]}]
  (apply list 'round (core/parse* context operand)
         (when precision [(core/parse* context precision)])))

(defmethod core/compile-op 'round
  [context form]
  (let [[operand precision] (core/operands form 1 2)
        operand (core/compile* context operand)
        precision (some->> precision (core/compile* context))]
    (if (and (core/static? operand) (core/static? precision))
      (fold (p/round operand precision) (round-op operand precision))
      (round-op operand precision))))

;; 16.20. Subtract
(defbinop subtract [x y]
  (p/subtract x y))

;; 16.21. Successor
(defunop successor [x]
  (p/successor x))

;; 16.22. Truncate
(defunop truncate [x]
  (p/truncate x))

;; 16.23. TruncatedDivide
(defbinop truncated-divide [num div]
  (p/truncated-divide num div))
