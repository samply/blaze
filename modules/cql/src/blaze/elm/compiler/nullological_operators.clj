(ns blaze.elm.compiler.nullological-operators
  "14. Nullological Operators

  Section numbers are according to
  https://cql.hl7.org/04-logicalspecification.html."
  (:require
   [blaze.elm.compiler.core :as core]
   [blaze.elm.compiler.macros :refer [defunop reify-expr]]))

;; 14.1. Null
(defmethod core/parse* :elm.compiler.type/null
  [_ _])

;; 14.2. Coalesce
;;
;; The Coalesce operator returns the first non-null result in a list of
;; arguments. If all arguments evaluate to null, the result is null. The static
;; type of the first argument determines the type of the result, and all
;; subsequent arguments must be of that same type.
;;
;; TODO: The list type argument is missing in the doc.
(defn- coalesce-op [operands]
  (reify-expr core/Expression
    (-attach-cache [_ cache]
      (core/attach-cache-helper-list coalesce-op cache operands))
    (-resolve-refs [_ expression-defs]
      (coalesce-op (mapv #(core/-resolve-refs % expression-defs) operands)))
    (-optimize [_ db]
      (coalesce-op (mapv #(core/-optimize % db) operands)))
    (-eval [_ context resource scope]
      (reduce
       (fn [_ operand]
         (let [operand (core/-eval operand context resource scope)]
           (when (some? operand)
             (reduced operand))))
       nil
       operands))
    (-form [_]
      `(~'coalesce ~@(map core/-form operands)))))

(defn- coalesce-list-op [list]
  (reify-expr core/Expression
    (-attach-cache [_ cache]
      (core/attach-cache-helper coalesce-list-op cache list))
    (-resolve-refs [_ expression-defs]
      (core/resolve-refs-helper coalesce-list-op expression-defs list))
    (-optimize [_ db]
      (core/optimize-helper coalesce-list-op db list))
    (-eval [_ context resource scope]
      (reduce
       (fn [_ elem]
         (let [elem (core/-eval elem context resource scope)]
           (when (some? elem)
             (reduced elem))))
       nil
       (core/-eval list context resource scope)))
    (-form [_]
      `(~'coalesce ~(core/-form list)))))

(defn- list-operand? [{:keys [type]}]
  (= "List" type))

(defmethod core/parse* :elm.compiler.type/coalesce
  [context {operands :operand}]
  (if (and (= 1 (count operands)) (not (list-operand? (first operands))))
    (core/parse* context (first operands))
    (apply list 'coalesce (map (partial core/parse* context) operands))))

(defmethod core/compile-op 'coalesce
  [context [_ & operands]]
  (if (= 1 (count operands))
    (coalesce-list-op (core/compile* context (first operands)))
    (coalesce-op (mapv (partial core/compile* context) operands))))

;; 14.3. IsFalse
(defunop is-false [operand]
  (false? operand))

;; 14.4. IsNull
(defunop is-null [operand]
  (nil? operand))

;; 14.5. IsTrue
(defunop is-true [operand]
  (true? operand))
