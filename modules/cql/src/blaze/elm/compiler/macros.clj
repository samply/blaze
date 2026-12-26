(ns blaze.elm.compiler.macros
  (:refer-clojure :exclude [str])
  (:require
   [blaze.anomaly :as ba]
   [blaze.elm.compiler.core :as core]
   [blaze.elm.expression.cache :as ec]
   [blaze.elm.expression.cache.bloom-filter :as bloom-filter]
   [blaze.elm.expression.cache.spec]
   [blaze.util :refer [str]]
   [clojure.spec.alpha :as s]
   [prometheus.alpha :as prom]
   [taoensso.timbre :as log]))

(set! *warn-on-reflection* true)

(defn- find-form [form body]
  (some #(when (= form (first %)) %) body))

(def ^:private ^:const unknown nil)

(defmacro fold
  "Evaluates `value`, the evaluation of an operator with static operands at
  compile time, or `expr`, the expression of the operator, if evaluating
  `value` throws.

  So an operator whose evaluation fails stays an expression, and the error comes
  up when the expression is evaluated, like errors of operators with dynamic
  operands. A library with such an operator compiles, and only the expression
  definitions using the operator fail."
  [value expr]
  `(try
     ~value
     (catch Exception _#
       ~expr)))

(defmacro reify-expr [_ & body]
  (when-not (find-form '-form body)
    (throw (ex-info "The `-form` method is missing in `reify-expr`." {:form &form})))
  `(reify
     core/Expression
     (~'-static [~'_]
       false)
     ~(if-let [form (find-form '-attach-cache body)]
        form
        (list '-attach-cache ['expr '_] `[(fn [] [~'expr])]))
     ~(if-let [form (find-form '-patient-count body)]
        form
        (list '-patient-count ['_] unknown))
     ~(if-let [form (find-form '-resolve-refs body)]
        form
        (list '-resolve-refs ['expr '_] 'expr))
     ~(if-let [form (find-form '-optimize body)]
        form
        (list '-optimize ['expr '_] 'expr))
     ~(if-let [form (find-form '-eval body)]
        form
        (list '-eval ['expr '_ '_ '_] 'expr))
     ~(find-form '-form body)

     Object
     (~'equals [~'this ~'other]
       (.equals ^Object (core/-form ~'this) (core/-form ~'other)))
     (~'hashCode [~'this]
       (.hashCode ^Object (core/-form ~'this)))))

(defn- generate-binding-vector
  "Creates a binding vector of at least `[operand-binding operand]` and
  optionally `[operand-binding operand form-binding form]` if `form-binding`
  is given."
  [operand-binding operand form-binding form]
  (cond-> [operand-binding operand] form-binding (conj form-binding form)))

(defn- elm-type-kw
  "Returns the dispatch value of `core/parse*` for the ELM type of the operator
  with `name`."
  [name]
  (keyword "elm.compiler.type" (clojure.core/name name)))

(defn- parse-operand-form
  "Returns the form parsing `operand` in `context`, applying the optimizations
  of `attr-map`, if any."
  [attr-map context operand]
  (if-let [optimizations (:optimizations attr-map)]
    `(core/parse-operand ~context ~optimizations ~operand)
    `(core/parse* ~context ~operand)))

(defmacro defunop
  {:arglists '([name attr-map? bindings & body])}
  [name & more]
  (let [attr-map (when (map? (first more)) (first more))
        more (if (map? (first more)) (next more) more)
        [[operand-binding form-binding] & body] more
        operand-key (or (:operand-key attr-map) :operand)
        op (symbol (str name "-op"))
        cache-op (symbol (str name "-cache-op"))
        caching-op (symbol (str name "-caching-op"))
        form (gensym "form")
        operand (gensym "operand")
        context (gensym "context")
        resource (gensym "resource")
        scope (gensym "scope")
        bloom-filter (gensym "bloom-filter")
        expr (gensym "expr")
        db (gensym "db")]
    `(do
       ~(when (:cache attr-map)
          `(do
             (declare ~caching-op)

             (s/fdef ~cache-op
               :args ~(if form-binding
                        `(s/cat :operand core/expr?
                                :bloom-filter ::ec/bloom-filter
                                :form :blaze.elm.compiler/form)
                        `(s/cat :operand core/expr?
                                :bloom-filter ::ec/bloom-filter))
               :ret core/expr?)

             (defn ~cache-op
               ~(str "Creates a " name " operator with attached Bloom filter that will be used to increase performance of evaluation.")
               ~(cond-> [operand bloom-filter] form-binding (conj form))
               (log/trace (format "Create expression `%s` with attached Bloom filter." (list (quote ~name) (core/display-form ~operand))))
               (reify-expr core/Expression
                 (~'-attach-cache [~expr ~'cache]
                   (if-let [~bloom-filter (ec/get ~'cache ~expr)]
                     ~(if form-binding
                        `[(fn []
                            [(~cache-op ~operand ~bloom-filter ~form)
                             [~bloom-filter]
                             ~bloom-filter])]
                        `[(fn []
                            [(~cache-op ~operand ~bloom-filter)
                             [~bloom-filter]
                             ~bloom-filter])])
                     ~(if form-binding
                        `[(fn []
                            [(~caching-op ~operand ~form)
                             [(ba/unavailable "No Bloom filter available.")]])]
                        `[(fn []
                            [(~caching-op ~operand)
                             [(ba/unavailable "No Bloom filter available.")]])])))
                 (~'-patient-count [~'_]
                   (::bloom-filter/patient-count ~bloom-filter))
                 (~'-resolve-refs [~'_ ~'expression-defs]
                   ~(if form-binding
                      `(~caching-op
                        (core/-resolve-refs ~operand ~'expression-defs)
                        ~form)
                      `(~caching-op
                        (core/-resolve-refs ~operand ~'expression-defs))))
                 (~'-optimize [~'_ ~'db]
                   ~(if form-binding
                      `(~caching-op
                        (core/-optimize ~operand ~'db)
                        ~form)
                      `(~caching-op
                        (core/-optimize ~operand ~'db))))
                 (~'-eval [~'_ ~context ~resource ~scope]
                   (if (bloom-filter/might-contain? ~bloom-filter ~resource)
                     (let [res# (let ~(generate-binding-vector
                                       operand-binding `(core/-eval ~operand
                                                                    ~context
                                                                    ~resource
                                                                    ~scope)
                                       form-binding form)
                                  ~@body)]
                       (prom/inc! ec/bloom-filter-not-useful-total ~(clojure.core/name name))
                       (when-not res#
                         (prom/inc! ec/bloom-filter-false-positive-total ~(clojure.core/name name)))
                       res#)
                     (do (prom/inc! ec/bloom-filter-useful-total ~(clojure.core/name name))
                         false)))
                 (~'-form [~'_]
                   (list (quote ~name) (core/-form ~operand)))))

             (s/fdef ~caching-op
               :args ~(if form-binding
                        `(s/cat :operand core/expr? :form :blaze.elm.compiler/form)
                        `(s/cat :operand core/expr?))
               :ret core/expr?)

             (defn ~caching-op
               ~(str "Creates a " name " operator that will handle cache attachment.")
               ~(cond-> [operand] form-binding (conj form))
               (reify-expr core/Expression
                 (~'-attach-cache [~expr ~'cache]
                   (if-let [~bloom-filter (ec/get ~'cache ~expr)]
                     ;;TODO: add metric of how many times a bloom filter was available
                     ~(if form-binding
                        `[(fn []
                            [(~cache-op ~operand ~bloom-filter ~form)
                             [~bloom-filter]
                             ~bloom-filter])]
                        `[(fn []
                            [(~cache-op ~operand ~bloom-filter)
                             [~bloom-filter]
                             ~bloom-filter])])
                     ~(if form-binding
                        `[(fn []
                            [(~caching-op ~operand ~form)
                             [(ba/unavailable "No Bloom filter available.")]])]
                        `[(fn []
                            [(~caching-op ~operand)
                             [(ba/unavailable "No Bloom filter available.")]])])))
                 (~'-resolve-refs [~'_ ~'expression-defs]
                   ~(if form-binding
                      `(~caching-op
                        (core/-resolve-refs ~operand ~'expression-defs)
                        ~form)
                      `(~caching-op
                        (core/-resolve-refs ~operand ~'expression-defs))))
                 (~'-optimize [~'_ ~db]
                   ~(if form-binding
                      `(~caching-op
                        (core/-optimize ~operand ~db)
                        ~form)
                      `(let [~operand (core/-optimize ~operand ~db)]
                         (if (core/static? ~operand)
                           (let [~operand-binding ~operand] ~@body)
                           (~caching-op ~operand)))))
                 (~'-eval [~'_ ~context ~resource ~scope]
                   (let ~(generate-binding-vector
                          operand-binding `(core/-eval ~operand ~context ~resource ~scope)
                          form-binding form)
                     ~@body))
                 (~'-form [~'_]
                   (list (quote ~name) (core/-form ~operand)))))))

       (defn ~op
         ~(str "Creates a " name " operator that will only delegate cache attachment.")
         ~(cond-> [operand] form-binding (conj form))
         (reify-expr core/Expression
           (~'-attach-cache [~'_ ~'cache]
             ~(if form-binding
                `(core/attach-cache-helper-1 ~op ~'cache ~operand ~form)
                `(core/attach-cache-helper ~op ~'cache ~operand)))
           (~'-resolve-refs [~'_ ~'expression-defs]
             ~(if form-binding
                `(~op
                  (core/-resolve-refs ~operand ~'expression-defs)
                  ~form)
                `(~op
                  (core/-resolve-refs ~operand ~'expression-defs))))
           (~'-optimize [~'_ ~db]
             ~(if form-binding
                `(~op
                  (core/-optimize ~operand ~db)
                  ~form)
                `(let [~operand (core/-optimize ~operand ~db)]
                   (if (core/static? ~operand)
                     (fold
                      (let [~operand-binding ~operand] ~@body)
                      (~op ~operand))
                     (~op ~operand)))))
           (~'-eval [~'_ ~context ~resource ~scope]
             (let ~(generate-binding-vector
                    operand-binding `(core/-eval ~operand ~context ~resource ~scope)
                    form-binding form)
               ~@body))
           (~'-form [~'_]
             (list (quote ~name) (core/-form ~operand)))))

       (defmethod core/parse* ~(elm-type-kw name)
         [~context {~operand ~operand-key}]
         (list (quote ~name) ~(parse-operand-form attr-map context operand)))

       (defmethod core/compile-op (quote ~name)
         [~context ~form]
         (let [[~operand] (core/operands ~form 1)
               ~operand (core/compile* ~context ~operand)]
           (if (core/static? ~operand)
             (fold
              (let ~(generate-binding-vector
                     operand-binding operand
                     form-binding form)
                ~@body)
              ~(if form-binding
                 `(~op ~operand ~form)
                 `(~op ~operand)))
             ~(if (:cache attr-map)
                `(if (core/bloom-filter-allowed? ~context ~form)
                   ~(if form-binding
                      `(~caching-op ~operand ~form)
                      `(~caching-op ~operand))
                   ~(if form-binding
                      `(~op ~operand ~form)
                      `(~op ~operand)))
                (if form-binding
                  `(~op ~operand ~form)
                  `(~op ~operand)))))))))

(defmacro defbinop
  {:arglists '([name attr-map? bindings & body])}
  [name & more]
  (let [attr-map (when (map? (first more)) (first more))
        more (if (map? (first more)) (next more) more)
        [[op-1-binding op-2-binding] & body] more
        context (gensym "context")
        op (symbol (str name "-op"))
        op-1 (gensym "op-1")
        op-2 (gensym "op-2")]
    `(do
       (defn ~op [~op-1 ~op-2]
         (reify-expr core/Expression
           (~'-attach-cache [~'_ ~'cache]
             (core/attach-cache-helper ~op ~'cache ~op-1 ~op-2))
           (~'-resolve-refs [~'_ ~'expression-defs]
             (~op
              (core/-resolve-refs ~op-1 ~'expression-defs)
              (core/-resolve-refs ~op-2 ~'expression-defs)))
           (~'-optimize [~'_ ~'node]
             (core/optimize-helper ~op ~'node ~op-1 ~op-2))
           (~'-eval [~'_ context# resource# scope#]
             (let [~op-1-binding (core/-eval ~op-1 context# resource# scope#)
                   ~op-2-binding (core/-eval ~op-2 context# resource# scope#)]
               ~@body))
           (~'-form [~'_]
             (list (quote ~name) (core/-form ~op-1) (core/-form ~op-2)))))

       (defmethod core/parse* ~(elm-type-kw name)
         [~context {[~op-1 ~op-2] :operand}]
         (list (quote ~name)
               ~(parse-operand-form attr-map context op-1)
               ~(parse-operand-form attr-map context op-2)))

       (defmethod core/compile-op (quote ~name)
         [context# form#]
         (let [[~op-1 ~op-2] (core/operands form# 2)
               ~op-1 (core/compile* context# ~op-1)
               ~op-2 (core/compile* context# ~op-2)]
           (if (and (core/static? ~op-1) (core/static? ~op-2))
             (fold
              (let [~op-1-binding ~op-1
                    ~op-2-binding ~op-2]
                ~@body)
              (~op ~op-1 ~op-2))
             (~op ~op-1 ~op-2)))))))

(defmacro defternop
  {:arglists '([name bindings & body])}
  [name [op-1-binding op-2-binding op-3-binding] & body]
  (let [op (symbol (str name "-op"))
        op-1 (gensym "op-1")
        op-2 (gensym "op-2")
        op-3 (gensym "op-3")]
    `(do
       (defn ~op [~op-1 ~op-2 ~op-3]
         (reify-expr core/Expression
           (~'-attach-cache [~'_ ~'cache]
             (core/attach-cache-helper ~op ~'cache ~op-1 ~op-2 ~op-3))
           (~'-resolve-refs [~'_ ~'expression-defs]
             (~op
              (core/-resolve-refs ~op-1 ~'expression-defs)
              (core/-resolve-refs ~op-2 ~'expression-defs)
              (core/-resolve-refs ~op-3 ~'expression-defs)))
           (~'-optimize [~'_ ~'node]
             (core/optimize-helper ~op ~'node ~op-1 ~op-2 ~op-3))
           (~'-eval [~'_ context# resource# scope#]
             (let [~op-1-binding (core/-eval ~op-1 context# resource# scope#)
                   ~op-2-binding (core/-eval ~op-2 context# resource# scope#)
                   ~op-3-binding (core/-eval ~op-3 context# resource# scope#)]
               ~@body))
           (~'-form [~'_]
             (list (quote ~name) (core/-form ~op-1) (core/-form ~op-2)
                   (core/-form ~op-3)))))

       (defmethod core/parse* ~(elm-type-kw name)
         [context# {[~op-1 ~op-2 ~op-3] :operand}]
         (list (quote ~name)
               (core/parse* context# ~op-1)
               (core/parse* context# ~op-2)
               (core/parse* context# ~op-3)))

       (defmethod core/compile-op (quote ~name)
         [context# form#]
         (let [[~op-1 ~op-2 ~op-3] (core/operands form# 3)
               ~op-1 (core/compile* context# ~op-1)
               ~op-2 (core/compile* context# ~op-2)
               ~op-3 (core/compile* context# ~op-3)]
           (if (and (core/static? ~op-1) (core/static? ~op-2) (core/static? ~op-3))
             (fold
              (let [~op-1-binding ~op-1
                    ~op-2-binding ~op-2
                    ~op-3-binding ~op-3]
                ~@body)
              (~op ~op-1 ~op-2 ~op-3))
             (~op ~op-1 ~op-2 ~op-3)))))))

(defmacro defnaryop
  {:arglists '([name bindings & body])}
  [name [operands-binding] & body]
  (let [op (symbol (str name "-op"))]
    `(do
       (defn ~op [~operands-binding]
         (reify-expr core/Expression
           (~'-attach-cache [~'_ ~'cache]
             (core/attach-cache-helper-list ~op ~'cache ~operands-binding))
           (~'-resolve-refs [~'_ ~'expression-defs]
             (~op
              (mapv #(core/-resolve-refs % ~'expression-defs) ~operands-binding)))
           (~'-optimize [~'_ ~'node]
             (~op
              (mapv #(core/-optimize % ~'node) ~operands-binding)))
           (~'-eval [~'_ context# resource# scope#]
             (let [~operands-binding (mapv #(core/-eval % context# resource# scope#) ~operands-binding)]
               ~@body))
           (~'-form [~'_]
             (cons (quote ~name) (map core/-form ~operands-binding)))))

       (defmethod core/parse* ~(elm-type-kw name)
         [context# {operands# :operand}]
         (apply list (quote ~name) (map #(core/parse* context# %) operands#)))

       (defmethod core/compile-op (quote ~name)
         [context# [_# & operands#]]
         (~op (mapv #(core/compile* context# %) operands#))))))

(defmacro defaggop
  {:arglists '([name bindings & body])}
  [name [source-binding] & body]
  (let [op (symbol (str name "-op"))]
    `(do
       (defn ~op [~source-binding]
         (reify-expr core/Expression
           (~'-attach-cache [~'_ ~'cache]
             (core/attach-cache-helper ~op ~'cache ~source-binding))
           (~'-resolve-refs [~'_ ~'expression-defs]
             (~op (core/-resolve-refs ~source-binding ~'expression-defs)))
           (~'-optimize [~'_ ~'db]
             (~op (core/-optimize ~source-binding ~'db)))
           (~'-eval [~'_ context# resource# scope#]
             (let [~source-binding (core/-eval ~source-binding context# resource# scope#)]
               ~@body))
           (~'-form [~'_]
             (list (quote ~name) (core/-form ~source-binding)))))

       (defmethod core/parse* ~(elm-type-kw name)
         [context# {source# :source}]
         (list (quote ~name) (core/parse* context# source#)))

       (defmethod core/compile-op (quote ~name)
         [context# form#]
         (let [[source#] (core/operands form# 1)]
           (~op (core/compile* context# source#)))))))

(defmacro defunopp
  {:arglists '([name bindings & body])}
  [name [operand-binding precision-binding] & body]
  (let [op (symbol (str name "-op"))
        operand (gensym "operand")
        precision (gensym "precision")]
    `(do
       (defn ~op [~operand ~precision-binding ~precision]
         (reify-expr core/Expression
           (~'-attach-cache [~'_ ~'cache]
             (core/attach-cache-helper-2 ~op ~'cache ~operand ~precision-binding
                                         ~precision))
           (~'-resolve-refs [~'_ ~'expression-defs]
             (~op
              (core/-resolve-refs ~operand ~'expression-defs)
              ~precision-binding ~precision))
           (~'-optimize [~'_ ~'db]
             (~op
              (core/-optimize ~operand ~'db)
              ~precision-binding ~precision))
           (~'-eval [~'_ context# resource# scope#]
             (let [~operand-binding (core/-eval ~operand context# resource# scope#)]
               ~@body))
           (~'-form [~'_]
             (list (quote ~name) (core/-form ~operand) ~precision))))

       (defmethod core/parse* ~(elm-type-kw name)
         [context# {operand# :operand precision# :precision}]
         (list (quote ~name) (core/parse* context# operand#) precision#))

       (defmethod core/compile-op (quote ~name)
         [context# form#]
         (let [[operand# precision#] (core/operands form# 2)]
           (~op
            (core/compile* context# operand#)
            (some-> precision# core/to-chrono-unit)
            precision#))))))

(defmacro defbinopp
  {:arglists '([name attr-map? bindings & body])}
  [name & more]
  (let [attr-map (when (map? (first more)) (first more))
        more (if (map? (first more)) (next more) more)
        [[op-1-binding op-2-binding precision-binding] & body] more
        precision-required (:required (meta precision-binding))
        context (gensym "context")
        op (symbol (str name "-op"))
        precision-op (symbol (str name "-precision-op"))
        op-1 (gensym "op-1")
        op-2 (gensym "op-2")
        precision (gensym "precision")
        unfolded `(if ~precision
                    (~precision-op ~op-1 ~op-2 ~precision-binding ~precision)
                    (~op ~op-1 ~op-2))]
    `(do
       ~(when-not precision-required
          `(defn ~op [~op-1 ~op-2]
             (reify-expr core/Expression
               (~'-attach-cache [~'_ ~'cache]
                 (core/attach-cache-helper ~op ~'cache ~op-1 ~op-2))
               (~'-resolve-refs [~'_ ~'expression-defs]
                 (~op
                  (core/-resolve-refs ~op-1 ~'expression-defs)
                  (core/-resolve-refs ~op-2 ~'expression-defs)))
               (~'-optimize [~'_ ~'node]
                 (core/optimize-helper ~op ~'node ~op-1 ~op-2))
               (~'-eval [~'_ context# resource# scope#]
                 (let [~op-1-binding (core/-eval ~op-1 context# resource# scope#)
                       ~op-2-binding (core/-eval ~op-2 context# resource# scope#)
                       ~precision-binding nil]
                   ~@body))
               (~'-form [~'_]
                 (list (quote ~name) (core/-form ~op-1) (core/-form ~op-2))))))

       (defn ~precision-op
         [~op-1 ~op-2 ~precision-binding ~precision]
         (reify-expr core/Expression
           (~'-attach-cache [~'_ ~'cache]
             (core/attach-cache-helper-2 ~precision-op ~'cache ~op-1 ~op-2
                                         ~precision-binding ~precision))
           (~'-resolve-refs [~'_ ~'expression-defs]
             (~precision-op
              (core/-resolve-refs ~op-1 ~'expression-defs)
              (core/-resolve-refs ~op-2 ~'expression-defs)
              ~precision-binding ~precision))
           (~'-optimize [~'_ ~'db]
             (~precision-op
              (core/-optimize ~op-1 ~'db)
              (core/-optimize ~op-2 ~'db)
              ~precision-binding ~precision))
           (~'-eval [~'_ context# resource# scope#]
             (let [~op-1-binding (core/-eval ~op-1 context# resource# scope#)
                   ~op-2-binding (core/-eval ~op-2 context# resource# scope#)]
               ~@body))
           (~'-form [~'_]
             (list (quote ~name) (core/-form ~op-1) (core/-form ~op-2)
                   ~precision))))

       (defmethod core/parse* ~(elm-type-kw name)
         [~context {[~op-1 ~op-2] :operand ~precision :precision}]
         (let [~op-1 ~(parse-operand-form attr-map context op-1)
               ~op-2 ~(parse-operand-form attr-map context op-2)]
           (if ~precision
             (list (quote ~name) ~op-1 ~op-2 ~precision)
             (list (quote ~name) ~op-1 ~op-2))))

       ~(if precision-required
          `(defmethod core/compile-op (quote ~name)
             [~context form#]
             (let [[~op-1 ~op-2 ~precision] (core/operands form# 3)
                   ~op-1 (core/compile* ~context ~op-1)
                   ~op-2 (core/compile* ~context ~op-2)
                   ~precision-binding (core/to-chrono-unit ~precision)]
               (if (and (core/static? ~op-1) (core/static? ~op-2))
                 (fold
                  (let [~op-1-binding ~op-1
                        ~op-2-binding ~op-2]
                    ~@body)
                  (~precision-op ~op-1 ~op-2 ~precision-binding ~precision))
                 (~precision-op ~op-1 ~op-2 ~precision-binding ~precision))))

          `(defmethod core/compile-op (quote ~name)
             [~context form#]
             (let [[~op-1 ~op-2 ~precision] (core/operands form# 2 3)
                   ~op-1 (core/compile* ~context ~op-1)
                   ~op-2 (core/compile* ~context ~op-2)
                   ~precision-binding (some-> ~precision core/to-chrono-unit)]
               (if (and (core/static? ~op-1) (core/static? ~op-2))
                 (fold
                  (let [~op-1-binding ~op-1
                        ~op-2-binding ~op-2]
                    ~@body)
                  ~unfolded)
                 ~unfolded)))))))
