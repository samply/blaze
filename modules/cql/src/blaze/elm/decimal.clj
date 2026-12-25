(ns blaze.elm.decimal
  "Implementation of the decimal type.

  Operations not implemented here are often implemented in the integer namespace
  because it uses Clojure functions also implementing the functionality for
  decimal.

  Section numbers are according to
  https://cql.hl7.org/04-logicalspecification.html."
  (:refer-clojure :exclude [max min])
  (:require
   [blaze.anomaly :as ba :refer [throw-anom]]
   [blaze.elm.protocols :as p]
   [clojure.math :as math])
  (:import
   [java.math RoundingMode]
   [tech.units.indriya.function RationalNumber]))

(set! *warn-on-reflection* true)

(def ^:const ^long max-precision
  "The maximum allowed precision of a decimal."
  28)

(def ^:const ^long max-scale
  "The maximum allowed scale of a decimal."
  8)

(def ^:const ^long max-integral-digits
  "Maximum number of integral digits of a decimal."
  (- max-precision max-scale))

(def ^:const ^BigDecimal min-step-size
  "The minimum difference between one decimal and it's successor."
  (.scaleByPowerOfTen 1M (- max-scale)))

(def ^:const ^BigDecimal min
  "Minimum decimal (-10^28 + 1) / 10^8"
  (* (inc (- (.scaleByPowerOfTen 1M max-precision))) min-step-size))

(def ^:const ^BigDecimal max
  "Maximum decimal (10^28 - 1) / 10^8"
  (* (dec (.scaleByPowerOfTen 1M max-precision)) min-step-size))

(def ^:private ^:const ^long max-magnitude
  "The maximum allowed absolute magnitude of a decimal coming from FHIR data.

  Well beyond the bounds of a CQL decimal, so that comparisons and unit
  conversions still see the exact values. Not larger than the magnitude of the
  largest double, so that conversions to double are always finite."
  308)

(defn- magnitude
  "Returns the number of integral digits of `x`.

  Is negative if there are zeros directly after the decimal point."
  ^long [^BigDecimal x]
  (- (.precision x) (.scale x)))

(defn within-bounds?
  "Returns true if `x` is withing the bounds of `min` and `max`."
  [x]
  (<= (magnitude x) max-integral-digits))

(defn- check-overflow
  "Checks that `x` is withing the bounds of `min` and `max`. Returns nil if not."
  [x]
  (when (within-bounds? x)
    x))

(defn- constrain-scale
  "Rounds `x` if it's scale exceeds 8.

  Values that round to zero because of their magnitude are replaced instead of
  rounded, because rounding expands the exponent into digits, which takes
  seconds or fails for extreme exponents."
  [^BigDecimal x]
  (cond
    (<= (.scale x) max-scale) x
    (< (magnitude x) (- max-scale)) 0E-8M
    :else (.setScale x max-scale RoundingMode/HALF_UP)))

(defn- extreme-decimal
  "Returns zero if `x` is zero or close to zero and nil if `x` is large."
  [^BigDecimal x]
  (when (or (zero? (.signum x)) (neg? (magnitude x)))
    0M))

(defn constrain-magnitude
  "Returns `x` unchanged unless it is a decimal with an extreme exponent.

  Returns zero for decimals extremely close to zero and nil for extremely large
  decimals.

  Has to be applied to all values coming from FHIR data, because the exponents
  of FHIR decimals are only limited by the range of an integer. Calculating with
  such decimals expands the exponent into up to billions of digits."
  [x]
  (if (and (decimal? x) (< max-magnitude (abs (magnitude x))))
    (extreme-decimal x)
    x))

;; 12.1. Equal
;;
;; For decimal values, trailing zeroes are ignored.
(extend-protocol p/Equal
  BigDecimal
  (equal [x y]
    (some->> y (p/equivalent x))))

;; 12.2. Equivalent
(extend-protocol p/Equivalent
  BigDecimal
  (equivalent [x y]
    (if (number? y)
      (== x y)
      false)))

;; 16.1. Abs
(extend-protocol p/Abs
  BigDecimal
  (abs [x]
    (.abs x)))

;; 16.2. Add
(extend-protocol p/Add
  BigDecimal
  (add [x y]
    (when-let [y (p/to-decimal y)]
      ;; the scale isn't increased here, so it's sufficient to check for
      ;; overflow. using a MathContext doesn't help here, because we need to
      ;; implement fixed-point arithmetic.
      (check-overflow (.add x y)))))

;; 16.3. Ceiling
(extend-protocol p/Ceiling
  BigDecimal
  (ceiling [x]
    (.longValueExact (.setScale x 0 RoundingMode/CEILING))))

;; 16.4. Divide
(extend-protocol p/Divide
  BigDecimal
  (divide [x y]
    (when-let [y (p/to-decimal y)]
      (when-not (zero? y)
        (-> (try
              ;; First try to perform an exact division because if we specify a
              ;; scale it's taken literally and not as maximum.
              (.divide x y)
              (catch ArithmeticException _
                (.divide x y max-scale RoundingMode/HALF_UP)))
            constrain-scale
            check-overflow)))))

;; 16.5. Exp
;;
;; When invoked with an Integer argument, the argument will be implicitly
;; converted to Decimal.
(extend-protocol p/Exp
  Number
  (exp [x]
    (-> (BigDecimal/valueOf (math/exp x)) constrain-scale check-overflow)))

;; 16.6. Floor
;;
;; The Floor operator returns the first integer less than or equal to the
;; argument.
;;
;; If the argument is null, the result is null.
(extend-protocol p/Floor
  BigDecimal
  (floor [x]
    (.longValueExact (.setScale x 0 RoundingMode/FLOOR))))

;; 16.8. Log
;;
;; When invoked with Integer arguments, the arguments will be implicitly
;; converted to Decimal.
;;
;; TODO: can we compute log of certain bases exactly?
(extend-protocol p/Log
  Number
  (log [x base]
    (when (and (pos? x) (some? base) (pos? base) (not (== 1 base)))
      (-> (BigDecimal/valueOf (/ (math/log x) (math/log base)))
          constrain-scale
          check-overflow))))

;; 16.10. Ln
;;
;; When invoked with Integer arguments, the arguments will be implicitly
;; converted to Decimal.
;;
;; It's not possible to implement ln on a decimal. Instead the decimal is
;; converted to double and back again.
(extend-protocol p/Ln
  Number
  (ln [x]
    (when (pos? x)
      (-> (BigDecimal/valueOf (math/log x)) constrain-scale check-overflow))))

;; 16.13. Modulo
;;
;; See integer implementation

;; 16.14. Multiply
(extend-protocol p/Multiply
  BigDecimal
  (multiply [x y]
    (when-let [y (p/to-decimal y)]
      (-> (.multiply x y) constrain-scale check-overflow))))

;; 16.15. Negate
(extend-protocol p/Negate
  BigDecimal
  (negate [x]
   ;; no overflow checking necessary
    (.negate x)))

;; 16.16. Power
(extend-protocol p/Power
  BigDecimal
  (power [x exp]
    (when exp
      (-> (BigDecimal/valueOf (math/pow x exp))
          constrain-scale
          check-overflow))))

;; 16.18. Predecessor
(extend-protocol p/Predecessor
  BigDecimal
  (predecessor [x]
    (let [x (.subtract x min-step-size)]
      (when (within-bounds? x)
        x))))

;; 16.19. Round
(extend-protocol p/Round
  BigDecimal
  (round [x precision]
    (let [new-scale (or precision 0)]
      (.setScale x (int new-scale) RoundingMode/HALF_UP))))

;; 16.20. Subtract
(extend-protocol p/Subtract
  BigDecimal
  (subtract [x y]
    (when-let [y (p/to-decimal y)]
      ;; the scale isn't increased here, so it's sufficient to check for
      ;; overflow. using a MathContext doesn't help here, because we need to
      ;; implement fixed-point arithmetic.
      (check-overflow (.subtract x y)))))

;; 16.21. Successor
(extend-protocol p/Successor
  BigDecimal
  (successor [x]
    (let [x (.add x min-step-size)]
      (when (within-bounds? x)
        x))))

;; 16.22. Truncate
(extend-protocol p/Truncate
  BigDecimal
  (truncate [x]
    (.intValueExact (.toBigInteger x))))

;; 16.23. TruncatedDivide
;;
;; See integer implementation

;; 22.19. ToBoolean
(extend-protocol p/ToBoolean
  BigDecimal
  (to-boolean [x]
    (condp = (.stripTrailingZeros x)
      1M true
      0M false
      nil)))

;; 22.24. ToDecimal
(extend-protocol p/ToDecimal
  BigDecimal
  (to-decimal [x]
    (-> x constrain-scale check-overflow))
  RationalNumber
  (to-decimal [x]
    (.bigDecimalValue x)))

(defn from-literal [s]
  (if-let [d (p/to-decimal s)]
    d
    (throw-anom (ba/incorrect (format "Incorrect decimal literal `%s`." s)))))

;; 22.30. ToString
(extend-protocol p/ToString
  BigDecimal
  (to-string [x]
    (.toPlainString x)))
