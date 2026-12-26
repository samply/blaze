(ns blaze.elm.compiler.string-operators
  "17. String Operators

  Section numbers are according to
  https://cql.hl7.org/04-logicalspecification.html."
  (:require
   [blaze.elm.compiler.core :as core]
   [blaze.elm.compiler.macros :refer [defbinop defnaryop defternop defunop reify-expr]]
   [blaze.elm.protocols :as p]
   [blaze.elm.string :as string]
   [blaze.elm.util :as elm-util]
   [clojure.string :as str]))

(set! *warn-on-reflection* true)

;; 17.1. Combine
(defn combine-op
  ([source]
   (reify-expr core/Expression
     (-attach-cache [_ cache]
       (core/attach-cache-helper combine-op cache source))
     (-resolve-refs [_ expression-defs]
       (combine-op (core/-resolve-refs source expression-defs)))
     (-optimize [_ db]
       (core/optimize-helper combine-op db source))
     (-eval [_ context resource scope]
       (when-let [source (core/-eval source context resource scope)]
         (string/combine source)))
     (-form [_]
       (list 'combine (core/-form source)))))
  ([source separator]
   (reify-expr core/Expression
     (-attach-cache [_ cache]
       (core/attach-cache-helper combine-op cache source separator))
     (-resolve-refs [_ expression-defs]
       (combine-op (core/-resolve-refs source expression-defs)
                   (core/-resolve-refs separator expression-defs)))
     (-optimize [_ db]
       (core/optimize-helper combine-op db source separator))
     (-eval [_ context resource scope]
       (when-let [source (core/-eval source context resource scope)]
         (when-let [separator (core/-eval separator context resource scope)]
           (string/combine separator source))))
     (-form [_]
       (list 'combine (core/-form source) (core/-form separator))))))

(defn- optional-operand-form
  "Returns the form of the operator `head` with `operand-forms` and the form of
  the `optional` ELM operand, if present."
  [context head operand-forms optional]
  (apply list head (concat operand-forms (when optional [(core/parse* context optional)]))))

(defmethod core/parse* :elm.compiler.type/combine
  [context {:keys [source separator]}]
  (optional-operand-form context 'combine [(core/parse* context source)] separator))

(defmethod core/compile-op 'combine
  [context form]
  (let [[source & separator] (core/operands form 1 2)
        source (core/compile* context source)]
    (if separator
      (combine-op source (core/compile* context (first separator)))
      (combine-op source))))

;; 17.2. Concatenate
(defnaryop concatenate [strings]
  (string/combine strings))

;; 17.3. EndsWith
(defbinop ends-with [s suffix]
  (when (and s suffix)
    (str/ends-with? s suffix)))

;; 17.6. Indexer
(defbinop indexer [x index]
  (p/indexer x index))

;; 17.7. LastPositionOf
(defn last-position-of-op [pattern string]
  (reify-expr core/Expression
    (-attach-cache [_ cache]
      (core/attach-cache-helper last-position-of-op cache pattern string))
    (-resolve-refs [_ expression-defs]
      (last-position-of-op (core/-resolve-refs pattern expression-defs)
                           (core/-resolve-refs string expression-defs)))
    (-optimize [_ db]
      (core/optimize-helper last-position-of-op db pattern string))
    (-eval [_ context resource scope]
      (when-let [^String pattern (core/-eval pattern context resource scope)]
        (when-let [^String string (core/-eval string context resource scope)]
          (.lastIndexOf string pattern))))
    (-form [_]
      (list 'last-position-of (core/-form pattern) (core/-form string)))))

(defmethod core/parse* :elm.compiler.type/last-position-of
  [context {:keys [pattern string]}]
  (list 'last-position-of (core/parse* context pattern) (core/parse* context string)))

(defmethod core/compile-op 'last-position-of
  [context form]
  (let [[pattern string] (core/operands form 2)]
    (last-position-of-op (core/compile* context pattern)
                         (core/compile* context string))))

;; 17.8. Length
(defunop length [x]
  (long (elm-util/count x)))

;; 17.9. Lower
(defunop lower [s]
  (some-> s str/lower-case))

;; 17.10. Matches
(defbinop matches [s pattern]
  (when (and s pattern)
    (some? (re-matches (re-pattern pattern) s))))

;; 17.12. PositionOf
(defn position-of-op [pattern string]
  (reify-expr core/Expression
    (-attach-cache [_ cache]
      (core/attach-cache-helper position-of-op cache pattern string))
    (-resolve-refs [_ expression-defs]
      (position-of-op (core/-resolve-refs pattern expression-defs)
                      (core/-resolve-refs string expression-defs)))
    (-optimize [_ db]
      (core/optimize-helper position-of-op db pattern string))
    (-eval [_ context resource scope]
      (when-let [^String pattern (core/-eval pattern context resource scope)]
        (when-let [^String string (core/-eval string context resource scope)]
          (.indexOf string pattern))))
    (-form [_]
      (list 'position-of (core/-form pattern) (core/-form string)))))

(defmethod core/parse* :elm.compiler.type/position-of
  [context {:keys [pattern string]}]
  (list 'position-of (core/parse* context pattern) (core/parse* context string)))

(defmethod core/compile-op 'position-of
  [context form]
  (let [[pattern string] (core/operands form 2)]
    (position-of-op (core/compile* context pattern)
                    (core/compile* context string))))

;; 17.13. ReplaceMatches
(defternop replace-matches [s pattern substitution]
  (when (and s pattern substitution)
    (str/replace s (re-pattern pattern) substitution)))

;; 17.14. Split
(defn- split-op [string separator]
  (reify-expr core/Expression
    (-attach-cache [_ cache]
      (core/attach-cache-helper split-op cache string separator))
    (-resolve-refs [_ expression-defs]
      (core/resolve-refs-helper split-op expression-defs string separator))
    (-optimize [_ db]
      (core/optimize-helper split-op db string separator))
    (-eval [_ context resource scope]
      (when-let [string (core/-eval string context resource scope)]
        (if (= "" string)
          [string]
          (if-let [separator (core/-eval separator context resource scope)]
            (case (count separator)
              0
              [string]
              1
              (loop [[char & more] string
                     result []
                     acc (StringBuilder.)]
                (if (= (str char) separator)
                  (if more
                    (recur more (conj result (str acc)) (StringBuilder.))
                    (conj result (str acc)))
                  (if more
                    (recur more result (.append acc char))
                    (conj result (str (.append acc char))))))
              ;; TODO: implement split with more than one char.
              (throw (Exception. "TODO: implement split with separators longer than one char.")))
            [string]))))
    (-form [_]
      (list 'split (core/-form string) (core/-form separator)))))

(defmethod core/parse* :elm.compiler.type/split
  [context {string :stringToSplit :keys [separator]}]
  (list 'split (core/parse* context string) (some->> separator (core/parse* context))))

(defmethod core/compile-op 'split
  [context form]
  (let [[string separator] (core/operands form 2)]
    (split-op (core/compile* context string) (core/compile* context separator))))

;; 17.16. StartsWith
(defbinop starts-with [s prefix]
  (when (and s prefix)
    (str/starts-with? s prefix)))

;; 17.17. Substring
(defn substring-op
  ([string start-index]
   (reify-expr core/Expression
     (-attach-cache [_ cache]
       (core/attach-cache-helper substring-op cache string start-index))
     (-resolve-refs [_ expression-defs]
       (core/resolve-refs-helper substring-op expression-defs string start-index))
     (-optimize [_ db]
       (core/optimize-helper substring-op db string start-index))
     (-eval [_ context resource scope]
       (when-let [^String string (core/-eval string context resource scope)]
         (when-let [start-index (core/-eval start-index context resource scope)]
           (when (and (<= 0 start-index) (< start-index (count string)))
             (subs string start-index)))))
     (-form [_]
       (list 'substring (core/-form string) (core/-form start-index)))))
  ([string start-index length]
   (reify-expr core/Expression
     (-attach-cache [_ cache]
       (core/attach-cache-helper substring-op cache string start-index length))
     (-resolve-refs [_ expression-defs]
       (core/resolve-refs-helper substring-op expression-defs string start-index length))
     (-optimize [_ db]
       (core/optimize-helper substring-op db string start-index length))
     (-eval [_ context resource scope]
       (when-let [^String string (core/-eval string context resource scope)]
         (when-let [start-index (core/-eval start-index context resource scope)]
           (when (and (<= 0 start-index) (< start-index (count string)))
             (subs string start-index (min (+ start-index length)
                                           (count string)))))))
     (-form [_]
       (list 'substring (core/-form string) (core/-form start-index)
             (core/-form length))))))

(defmethod core/parse* :elm.compiler.type/substring
  [context {string :stringToSub start-index :startIndex :keys [length]}]
  (optional-operand-form context 'substring
                         [(core/parse* context string) (core/parse* context start-index)]
                         length))

(defmethod core/compile-op 'substring
  [context form]
  (let [[string start-index length] (core/operands form 2 3)
        string (core/compile* context string)
        start-index (core/compile* context start-index)
        length (some->> length (core/compile* context))]
    (if length
      (substring-op string start-index length)
      (substring-op string start-index))))

;; 17.18. Upper
(defunop upper [s]
  (some-> s str/upper-case))
