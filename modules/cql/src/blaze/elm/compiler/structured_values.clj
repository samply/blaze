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
    (decimal/constrain-magnitude (.valAt m key))))

(defn- compile-elements [context elements]
  (reduce
   (fn [r {:keys [name value]}]
     (assoc r (keyword name) (core/compile* context value)))
   {}
   elements))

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
    (-resolve-params [_ parameters]
      (tuple
       (reduce-kv
        (fn [r key value]
          (assoc r key (core/-resolve-params value parameters)))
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

(defmethod core/compile* :elm.compiler.type/tuple
  [context {elements :element}]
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
    (-resolve-params [_ parameters]
      (instance
       type
       constructor
       (reduce-kv
        (fn [r key value]
          (assoc r key (core/-resolve-params value parameters)))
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
       type
       (reduce-kv
        (fn [r key value]
          (assoc r key (core/-form value)))
        {}
        elements)))))

(defn- unsupported-instance-type-ns-anom [type-ns]
  (ba/unsupported (format "Unsupported type namespace `%s` in instance expression." type-ns)))

(defn- resolve-constructor [type]
  (resolve (symbol "blaze.fhir.spec.type" (elm-util/pascal->kebab type))))

(defn- unsupported-instance-type-anom [type]
  (ba/unsupported (format "Unsupported type `%s` in instance expression." type)))

(defmulti ^:private elm-instance
  "Compiles an instance of the ELM type with `type-name` from the compiled
  `elements`."
  {:arglists '([type-name elements])}
  (fn [type-name _] type-name))

(defmethod elm-instance "Code"
  [type-name {:keys [system version code] :as elements}]
  (if (static-elements? elements)
    (code/code system version code)
    (instance type-name code/map->Code elements)))

(defmethod elm-instance :default
  [type-name _]
  (throw-anom (unsupported-instance-type-anom type-name)))

(defmulti ^:private qualified-instance
  "Compiles an instance of the type with `type-name` in the namespace `type-ns`
  from the compiled `elements`."
  {:arglists '([type-ns type-name elements])}
  (fn [type-ns _ _] type-ns))

(defmethod qualified-instance "urn:hl7-org:elm-types:r1"
  [_ type-name elements]
  (elm-instance type-name elements))

(defmethod qualified-instance "http://hl7.org/fhir"
  [_ type-name elements]
  (if-some [constructor (resolve-constructor type-name)]
    (if (static-elements? elements)
      (constructor elements)
      (instance type-name constructor elements))
    (throw-anom (unsupported-instance-type-anom type-name))))

(defmethod qualified-instance :default
  [type-ns _ _]
  (throw-anom (unsupported-instance-type-ns-anom type-ns)))

(defmethod core/compile* :elm.compiler.type/instance
  [context {type :classType elements :element}]
  (let [[type-ns type-name] (elm-util/parse-qualified-name type)]
    (qualified-instance type-ns type-name (compile-elements context elements))))

;; 2.3. Property
(defn- source-property-expr [source key]
  (reify-expr core/Expression
    (-resolve-refs [_ expression-defs]
      (source-property-expr (core/-resolve-refs source expression-defs) key))
    (-resolve-params [_ parameters]
      (source-property-expr (core/-resolve-params source parameters) key))
    (-eval [_ context resource scope]
      (p/get (core/-eval source context resource scope) key))
    (-form [_]
      `(~key ~(core/-form source)))))

(defn- source-property-value-expr [source key]
  (reify-expr core/Expression
    (-resolve-refs [_ expression-defs]
      (source-property-value-expr (core/-resolve-refs source expression-defs) key))
    (-resolve-params [_ parameters]
      (source-property-value-expr (core/-resolve-params source parameters) key))
    (-eval [_ context resource scope]
      (decimal/constrain-magnitude
       (:value (key (core/-eval source context resource scope)))))
    (-form [_]
      `(:value (~key ~(core/-form source))))))

(defn- scope-property-expr [scope-key key]
  (reify-expr core/Expression
    (-eval [_ _ _ scope]
      (p/get (get scope scope-key) key))
    (-form [_]
      `(~key ~(symbol (name scope-key))))))

(defn- scope-property-value-expr [scope-key key]
  (reify-expr core/Expression
    (-eval [_ _ _ scope]
      (decimal/constrain-magnitude (:value (key (get scope scope-key)))))
    (-form [_]
      `(:value (~key ~(symbol (name scope-key)))))))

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

(defmethod core/compile* :elm.compiler.type/property
  [context {:keys [source scope path]}]
  (let [[key value?] (path->key path)]
    (cond
      source
      (condp = (:type source)
        "Interval"
        (core/compile* context (interval-selector-property source key))
        (if value?
          (source-property-value-expr (core/compile* context source) key)
          (let [source (core/compile* context source)]
            (if (core/static? source)
              (p/get source key)
              (source-property-expr source key)))))

      scope
      (if value?
        (scope-property-value-expr scope key)
        (scope-property-expr scope key)))))
