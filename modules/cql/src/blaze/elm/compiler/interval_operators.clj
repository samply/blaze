(ns blaze.elm.compiler.interval-operators
  "19. Interval Operators

  Section numbers are according to
  https://cql.hl7.org/04-logicalspecification.html."
  (:require
   [blaze.anomaly :as ba :refer [throw-anom]]
   [blaze.elm.compiler.arithmetic-operators :as ao]
   [blaze.elm.compiler.core :as core]
   [blaze.elm.compiler.macros :refer [defbinop defbinopp defunop fold reify-expr]]
   [blaze.elm.interval :refer [interval]]
   [blaze.elm.protocols :as p]))

(set! *warn-on-reflection* true)

;; 19.1. Interval
(def ^:private function-ref-point-types
  "Point types of FHIRHelpers conversion functions that can appear as interval
  bounds when an interval is constructed directly from FHIR values."
  {"ToDate" "{urn:hl7-org:elm-types:r1}Date"
   "ToDateTime" "{urn:hl7-org:elm-types:r1}DateTime"})

(defn- determine-bound-type [{:keys [resultTypeName asType type] fn-name :name}]
  (or resultTypeName
      asType
      (when (= "ToDateTime" type) "{urn:hl7-org:elm-types:r1}DateTime")
      (when (= "FunctionRef" type) (function-ref-point-types fn-name))))

(defn- determine-type
  "Prefers the point type of the interval itself, because the translator doesn't
  emit result type names on all bounds, e.g. not on the date arithmetic of
  timing phrases like `within 1 year of`."
  [{{{point-type :name} :pointType} :resultTypeSpecifier :keys [low]}]
  (or point-type (determine-bound-type low)))

(defn- closed? [closed]
  (not (false? closed)))

(defn- bound
  "Returns the bound `value` of an interval with point `type`, taking its
  closedness into account.

  A closed bound of null is the `boundary-value` of `type` and an open bound
  is the `neighbour` of `value`."
  [type closed value boundary-value neighbour]
  (if (closed? closed)
    (if (nil? value) (boundary-value type) value)
    (neighbour value)))

(defn- interval-value [type low-closed low high high-closed]
  (interval
   (bound type low-closed low ao/min-value p/successor)
   (bound type high-closed high ao/max-value p/predecessor)))

(defn- interval-expr [type low-closed low high high-closed]
  (reify-expr core/Expression
    (-resolve-refs [_ expression-defs]
      (interval-expr
       type
       (core/-resolve-refs low-closed expression-defs)
       (core/-resolve-refs low expression-defs)
       (core/-resolve-refs high expression-defs)
       (core/-resolve-refs high-closed expression-defs)))
    (-eval [_ context resource scope]
      (interval-value
       type
       (core/-eval low-closed context resource scope)
       (core/-eval low context resource scope)
       (core/-eval high context resource scope)
       (core/-eval high-closed context resource scope)))
    (-form [_]
      (list 'interval type (core/-form low-closed) (core/-form low)
            (core/-form high) (core/-form high-closed)))))

(defmethod core/parse* :elm.compiler.type/interval
  [context {:keys [low high]
            low-closed-expression :lowClosedExpression
            high-closed-expression :highClosedExpression
            low-closed :lowClosed
            high-closed :highClosed
            :or {low-closed true high-closed true}
            :as expression}]
  (list 'interval
        (core/type-symbol (determine-type expression))
        (if low-closed-expression (core/parse* context low-closed-expression) low-closed)
        (some->> low (core/parse* context))
        (some->> high (core/parse* context))
        (if high-closed-expression (core/parse* context high-closed-expression) high-closed)))

(defn- compile-interval
  [context type low-closed low high high-closed]
  (let [low-closed (core/compile* context low-closed)
        low (core/compile* context low)
        high (core/compile* context high)
        high-closed (core/compile* context high-closed)]
    (if (every? core/static? [low-closed low high high-closed])
      (fold (interval-value type low-closed low high high-closed)
            (interval-expr type low-closed low high high-closed))
      (interval-expr type low-closed low high high-closed))))

(defmethod core/compile-op 'interval
  [context form]
  (if (= 3 (count form))
    (let [[low high] (core/operands form 2)]
      (compile-interval context nil true low high true))
    (let [[type low-closed low high high-closed] (core/operands form 5)]
      (compile-interval context type low-closed low high high-closed))))

;; 19.2. After
(defbinopp after [operand-1 operand-2 precision]
  (p/after operand-1 operand-2 precision))

;; 19.3. Before
(defbinopp before [operand-1 operand-2 precision]
  (p/before operand-1 operand-2 precision))

;; 19.4. Collapse
(defbinop collapse [source _]
  (when source
    (let [source (sort-by :low (remove nil? source))]
      (reverse
       (reduce
        (fn [r right]
          (let [[left & others] r]
            (if (p/greater-or-equal (:high left) (p/predecessor (:low right)))
              (cons (interval (:low left) (:high right)) others)
              (cons right r))))
        (cond-> (list) (first source) (conj (first source)))
        (rest source))))))

;; 19.5. Contains
(defbinopp contains
  {:optimizations #{:first :non-distinct}}
  [list-or-interval x precision]
  (p/contains list-or-interval x precision))

;; 19.6. End
(defunop end [{:keys [high]}]
  high)

;; 19.7. Ends
(defbinopp ends [x y _]
  (and (p/greater-or-equal (:low x) (:low y))
       (p/equal (:high x) (:high y))))

;; 19.10. Except
(defbinop except [x y]
  (p/except x y))

;; TODO 19.11. Expand

;; 19.12. In
(defmethod core/parse* :elm.compiler.type/in
  [_ _]
  (throw-anom (core/not-normalized-anom "In")))

;; 19.13. Includes
(defbinopp includes [x y precision]
  (p/includes x y precision))

;; 19.14. IncludedIn
(defmethod core/parse* :elm.compiler.type/included-in
  [_ _]
  (throw-anom (core/not-normalized-anom "IncludedIn")))

;; 19.15. Intersect
(defbinop intersect [a b]
  (p/intersect a b))

;; 19.16. Meets
(defmethod core/parse* :elm.compiler.type/meets
  [_ _]
  (throw-anom (core/not-normalized-anom "Meets")))

;; 19.17. MeetsBefore
(defbinopp meets-before [x y _]
  (p/equal (:high x) (p/predecessor (:low y))))

;; 19.18. MeetsAfter
(defbinopp meets-after [x y _]
  (p/equal (:low x) (p/successor (:high y))))

;; 19.20. Overlaps
(defbinopp overlaps [x y _]
  (and (p/greater-or-equal (:high x) (:low y))
       (p/less-or-equal (:low x) (:high y))))

;; 19.21. OverlapsBefore
(defmethod core/parse* :elm.compiler.type/overlaps-before
  [_ _]
  (throw-anom (core/not-normalized-anom "OverlapsBefore")))

;; 19.22. OverlapsAfter
(defmethod core/parse* :elm.compiler.type/overlaps-after
  [_ _]
  (throw-anom (core/not-normalized-anom "OverlapsAfter")))

;; 19.23. PointFrom
(defunop point-from [interval form]
  (when interval
    (if (p/equal (:low interval) (:high interval))
      (:low interval)
      (throw-anom
       (ba/conflict (format "Invalid non-unit interval in `PointFrom` expression `%s`."
                            (pr-str form))
                    :expression form)))))

;; 19.24. ProperContains
(defbinopp proper-contains [list-or-interval x precision]
  (p/proper-contains list-or-interval x precision))

;; 19.25. ProperIn
(defmethod core/parse* :elm.compiler.type/proper-in
  [_ _]
  (throw-anom (core/not-normalized-anom "ProperIn")))

;; 19.26. ProperIncludes
(defbinopp proper-includes [x y precision]
  (p/proper-includes x y precision))

;; 19.27. ProperIncludedIn
(defmethod core/parse* :elm.compiler.type/proper-included-in
  [_ _]
  (throw-anom (core/not-normalized-anom "ProperIncludedIn")))

;; 19.29. Start
(defunop start [{:keys [low]}]
  low)

;; 19.30. Starts
(defbinopp starts [x y _]
  (and (p/equal (:low x) (:low y))
       (p/less-or-equal (:high x) (:high y))))

;; 19.31. Union
(defbinop union [a b]
  (p/union a b))

;; 19.32. Width
(defunop width [{:keys [low high]}]
  (p/subtract high low))
