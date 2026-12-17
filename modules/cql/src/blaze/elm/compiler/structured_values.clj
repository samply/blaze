(ns blaze.elm.compiler.structured-values
  "2. Structured Values

  Section numbers are according to
  https://cql.hl7.org/04-logicalspecification.html."
  (:require
   [blaze.anomaly :as ba :refer [throw-anom]]
   [blaze.coll.core :as coll]
   [blaze.elm.code :as code]
   [blaze.elm.compiler.core :as core]
   [blaze.elm.compiler.macros :refer [reify-expr]]
   [blaze.elm.decimal :as decimal]
   [blaze.elm.protocols :as p]
   [blaze.elm.util :as elm-util]
   [clojure.string :as str])
  (:import
   [clojure.lang ILookup IReduceInit]))

(set! *warn-on-reflection* true)

;; 2.1. Tuple
(defn- invalid-structured-type-access-msg [key]
  (format "Invalid structured type access with key `%s` on a collection." key))

(defn- invalid-structured-type-access-anom [coll key]
  (ba/fault
   (invalid-structured-type-access-msg key)
   :key key
   :first-elem (coll/first coll)))

(extend-protocol p/StructuredType
  IReduceInit
  (get [coll key]
    (throw-anom (invalid-structured-type-access-anom coll key)))
  ILookup
  (get [m key]
    (decimal/constrain-magnitude (.valAt m key)))
  Object
  (get [_ _]))

(defn- parse-elements [context elements]
  (reduce
   (fn [r {:keys [name value]}]
     (assoc r (keyword name) (core/parse* context value)))
   {}
   elements))

(defn- compile-elements [context elements]
  (update-vals elements (partial core/compile* context)))

(defn- static-elements?
  "Returns true if all compiled `elements` are static."
  [elements]
  (every? core/static? (vals elements)))

(defn tuple [elements]
  (reify-expr core/Expression
    (-resolve-refs [_ expression-defs]
      (tuple
       (reduce-kv
        (fn [r key value]
          (assoc r key (core/-resolve-refs value expression-defs)))
        {}
        elements)))
    (-eval [_ context resource scope]
      (reduce-kv
       (fn [r key value]
         (assoc r key (core/-eval value context resource scope)))
       {}
       elements))
    (-form [_]
      (reduce-kv
       (fn [r key value]
         (assoc r key (core/-form value)))
       {}
       elements))))

(defmethod core/parse* :elm.compiler.type/tuple
  [context {elements :element}]
  (parse-elements context elements))

(defmethod core/compile* ::core/tuple
  [context elements]
  (let [elements (compile-elements context elements)]
    (cond-> elements (not (static-elements? elements)) tuple)))

;; 2.2. Instance
(defn instance [type constructor elements]
  (reify-expr core/Expression
    (-resolve-refs [_ expression-defs]
      (instance
       type
       constructor
       (reduce-kv
        (fn [r key value]
          (assoc r key (core/-resolve-refs value expression-defs)))
        {}
        elements)))
    (-eval [_ context resource scope]
      (constructor
       (reduce-kv
        (fn [r key value]
          (assoc r key (core/-eval value context resource scope)))
        {}
        elements)))
    (-form [_]
      (list
       'instance
       type
       (reduce-kv
        (fn [r key value]
          (assoc r key (core/-form value)))
        {}
        elements)))))

(defn- unsupported-instance-type-ns-anom [type-ns]
  (ba/unsupported (format "Unsupported type namespace `%s` in instance expression." type-ns)))

(defn- resolve-constructor [type-name]
  (resolve (symbol "blaze.fhir.spec.type" (elm-util/pascal->kebab type-name))))

(defn- unsupported-instance-type-anom [type]
  (ba/unsupported (format "Unsupported type `%s` in instance expression." type)))

(defmulti ^:private instance-type-form
  "Returns the type symbol of the type with `type-name` in the namespace
  `type-ns` of an instance expression."
  {:arglists '([type-ns type-name])}
  (fn [type-ns _] type-ns))

(defmethod instance-type-form "urn:hl7-org:elm-types:r1"
  [_ type-name]
  (if (= "Code" type-name)
    'elm/code
    (throw-anom (unsupported-instance-type-anom type-name))))

(defmethod instance-type-form "http://hl7.org/fhir"
  [_ type-name]
  (if (resolve-constructor type-name)
    (symbol "fhir" type-name)
    (throw-anom (unsupported-instance-type-anom type-name))))

(defmethod instance-type-form :default
  [type-ns _]
  (throw-anom (unsupported-instance-type-ns-anom type-ns)))

(defmethod core/parse* :elm.compiler.type/instance
  [context {type :classType elements :element}]
  (let [[type-ns type-name] (elm-util/parse-qualified-name type)]
    (list 'instance (instance-type-form type-ns type-name)
          (parse-elements context elements))))

(defn- unknown-instance-type-anom [type]
  (ba/incorrect (format "Unknown type `%s` in instance form." type) :type type))

(defn- code-instance [{:keys [system version code] :as elements}]
  (if (static-elements? elements)
    (code/code system version code)
    (instance 'elm/code code/map->Code elements)))

(defn- fhir-instance [type elements]
  (if-some [constructor (resolve-constructor (name type))]
    (if (static-elements? elements)
      (constructor elements)
      (instance type constructor elements))
    (throw-anom (unknown-instance-type-anom type))))

(defn- fhir-type? [type]
  (and (symbol? type) (= "fhir" (namespace type))))

(defmethod core/compile-op 'instance
  [context form]
  (let [[type elements] (core/operands form 2)
        elements (compile-elements context elements)]
    (cond
      (= 'elm/code type) (code-instance elements)
      (fhir-type? type) (fhir-instance type elements)
      :else (throw-anom (unknown-instance-type-anom type)))))

;; 2.3. Property
(defn- source-property-expr [source key]
  (reify-expr core/Expression
    (-resolve-refs [_ expression-defs]
      (source-property-expr (core/-resolve-refs source expression-defs) key))
    (-eval [_ context resource scope]
      (p/get (core/-eval source context resource scope) key))
    (-form [_]
      `(~key ~(core/-form source)))))

(defn- property-value
  "Returns the value of the property `key` of `x`.

  Both are accessed by `p/get`, because the property can be a CQL value like a
  quantity, which isn't a map, and `x` can be a scalar, whose properties are
  null, or a list, on which accessing a property fails."
  [x key]
  (p/get (p/get x key) :value))

(defn- source-property-value-expr [source key]
  (reify-expr core/Expression
    (-resolve-refs [_ expression-defs]
      (source-property-value-expr (core/-resolve-refs source expression-defs) key))
    (-eval [_ context resource scope]
      (property-value (core/-eval source context resource scope) key))
    (-form [_]
      `(:value (~key ~(core/-form source))))))

(defn- scope-property-expr [scope-name key]
  (reify-expr core/Expression
    (-eval [_ _ _ scope]
      (p/get (get scope scope-name) key))
    (-form [_]
      `(~key ~(core/identifier-ref-form scope-name)))))

(defn- scope-property-value-expr [scope-name key]
  (reify-expr core/Expression
    (-eval [_ _ _ scope]
      (property-value (get scope scope-name) key))
    (-form [_]
      `(:value (~key ~(core/identifier-ref-form scope-name))))))

(defn- path->key [path]
  (let [[first-part more] (str/split path #"\." 2)]
    (if more
      (if (= "value" more)
        [(keyword first-part) true]
        (throw-anom (ba/unsupported (format "Unsupported path `%s`with more than one part." path))))
      [(keyword first-part)])))

(defn- boolean-literal [value]
  {:type "Literal"
   :valueType "{urn:hl7-org:elm-types:r1}Boolean"
   :value (str value)})

(defn- interval-selector-property
  "Resolves access of `key` on an interval selector to the corresponding bound
  expression, so that e.g. `Interval[a, b].low` resolves to `a` instead of
  materializing the interval."
  [{:keys [low high lowClosed highClosed]
    low-closed-expr :lowClosedExpression
    high-closed-expr :highClosedExpression
    :or {lowClosed true highClosed true}}
   key]
  (case key
    :low (or low {:type "Null"})
    :high (or high {:type "Null"})
    :lowClosed (or low-closed-expr (boolean-literal lowClosed))
    :highClosed (or high-closed-expr (boolean-literal highClosed))
    {:type "Null"}))

(defn- property-form
  "Returns the form of the property `key` of `source`, accessing the primitive
  value of the property if `value?` is true."
  [key value? source]
  (cond->> (list key source) value? (list :value)))

(defmethod core/parse* :elm.compiler.type/property
  [context {:keys [source scope path]}]
  (let [[key value?] (path->key path)]
    (cond
      source
      (if (= "Interval" (:type source))
        (core/parse* context (interval-selector-property source key))
        (property-form key value? (core/parse* context source)))

      scope
      (property-form key value? (core/identifier-ref-form scope)))))

(defn- primitive-value-property
  "Returns the property form of `source`, if the property `key` accesses the
  primitive value of the property `source`, like in `(:value (:gender P))`."
  [key source]
  (when (and (= :value key) (seq? source) (keyword? (first source))
             (= 2 (count source)))
    source))

(defn- compile-property [context key source]
  (if-let [scope-name (core/identifier-ref-name source)]
    (scope-property-expr scope-name key)
    (let [source (core/compile* context source)]
      (if (core/static? source)
        (p/get source key)
        (source-property-expr source key)))))

(defn- compile-primitive-value-property [context key source]
  (if-let [scope-name (core/identifier-ref-name source)]
    (scope-property-value-expr scope-name key)
    (let [source (core/compile* context source)]
      (if (core/static? source)
        (property-value source key)
        (source-property-value-expr source key)))))

(defmethod core/compile* ::core/property
  [context [key :as form]]
  (let [[source] (core/operands form 1)]
    (if-let [[key source] (primitive-value-property key source)]
      (compile-primitive-value-property context key source)
      (compile-property context key source))))
