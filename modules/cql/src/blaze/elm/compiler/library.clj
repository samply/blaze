(ns blaze.elm.compiler.library
  "ELM Library Compiler.

  The provided function should be called in the following order:

  * parse-library: parses the ELM library into forms, independent of
      parameters
  * compile-library: resolves the parameters in the forms and compiles them
      into expressions
  * evaluate the expressions in the Unfiltered context
  * optimize-patient-criteria: adds type queries for the parts of the criteria
      on Patients that the database can search for
  * resolve-all-refs: resolve all the expression references so that expressions
      are self contained and all expressions from Unfiltered context are already
      evaluated"
  (:require
   [blaze.anomaly :as ba :refer [if-ok throw-anom when-ok]]
   [blaze.db.api :as d]
   [blaze.elm.compiler :as c]
   [blaze.elm.compiler.core :as core]
   [blaze.elm.compiler.function :as function]
   [blaze.elm.compiler.library.patient-criteria :as patient-criteria]
   [blaze.elm.compiler.library.resolve-refs :refer [resolve-refs]]
   [blaze.elm.expression :as expr]
   [blaze.elm.normalizer :as normalizer])
  (:import
   [clojure.lang IReduceInit]))

(set! *warn-on-reflection* true)

;; ---- Parse -----------------------------------------------------------------

(defn- parse-expression
  "Parses `expression` of a definition in `context`, throwing anomalies
  enriched with the ELM `expression`."
  [context expression]
  (-> (c/parse context expression)
      (ba/exceptionally #(assoc % :context context :elm/expression expression))
      (ba/throw-when)))

(defn- parse-def
  "Parses the expression of the expression or function `def` of `library` in
  the context of `def`."
  {:arglists '([library def])}
  [library {:keys [context] :as def}]
  (update def :expression (partial parse-expression {:library library :eval-context context})))

(defn- defs-of-type [library type]
  (filter (comp #{type} :type) (-> library :statements :def)))

(defn- parse-parameter-def
  "Parses the default of `parameter-def` of `library` in the Unfiltered
  context."
  {:arglists '([library parameter-def])}
  [library {:keys [default] :as parameter-def}]
  (cond-> parameter-def
    (some? default)
    (assoc :default (parse-expression {:library library :eval-context "Unfiltered"}
                                      default))))

(defn- by-name [defs]
  (into {} (map (juxt :name identity)) defs))

(defn parse-library
  "Parses the ELM `library` into a parsed library.

  The parsed library holds the expression definitions by name under
  :expression-defs, the function definitions under :function-defs and the
  parameter definitions by name under :parameter-defs. Each definition holds
  the attributes of its ELM definition with the form of its expression under
  :expression, or of its default under :default.

  Parsing is pure, so the parsed library depends only on `library`.

  Returns an anomaly on errors."
  [library]
  (ba/try-anomaly
   (let [library (normalizer/normalize-library library)]
     {:expression-defs
      (by-name (map (partial parse-def library) (defs-of-type library "ExpressionDef")))
      :function-defs
      (mapv (partial parse-def library) (defs-of-type library "FunctionDef"))
      :parameter-defs
      (by-name (map (partial parse-parameter-def library) (-> library :parameters :def)))})))

;; ---- Parameters ------------------------------------------------------------

(defn- param-ref-name
  "Returns the name of the parameter `form` references, if `form` is a
  `param-ref` form, or nil otherwise."
  [form]
  (when (and (seq? form) (= 'param-ref (first form)))
    (second form)))

(defn- replace-param-refs
  "Replaces every `param-ref` form in `form` by the form of the parameter
  `param-form` returns for its name."
  [param-form form]
  (core/postwalk
   #(if-let [name (param-ref-name %)] (param-form name) %)
   form))

(defn- cyclic-default-anom [name]
  (ba/incorrect (format "Cyclic reference in the default of parameter `%s`." name)
                :name name))

(defn- param-form
  "Returns the form of the parameter with `name`, which is the form of its
  value in `parameters`, the form of its default in `parameter-defs` with
  parameters resolved, or nil if it has neither.

  The `names` are the parameters whose defaults are currently resolved, used
  to detect cycles between defaults."
  [parameter-defs parameters names name]
  (cond
    (contains? parameters name)
    (core/-form (get parameters name))

    (contains? names name)
    (throw-anom (cyclic-default-anom name))

    :else
    (some->> (get-in parameter-defs [name :default])
             (replace-param-refs
              (partial param-form parameter-defs parameters (conj names name))))))

(defn- param-forms
  "Returns a map of the names of all parameters of `parameter-defs` to their
  forms."
  [parameter-defs parameters]
  (into {} (map (fn [name] [name (param-form parameter-defs parameters #{} name)]))
        (keys parameter-defs)))

;; ---- Compile ---------------------------------------------------------------

(defn- compile-expression
  "Compiles `form` of a definition in `context`, throwing anomalies enriched
  with `form`."
  [context form]
  (-> (c/compile context form)
      (ba/exceptionally #(assoc % :context context :form form))
      (ba/throw-when)))

(defn- compile-def
  "Compiles the expression of the expression or function `def` in `context`
  after replacing its parameter references by `param-forms`."
  {:arglists '([context param-forms def])}
  [context param-forms {def-context :context :as def}]
  (update def :expression
          #(compile-expression (assoc context :eval-context def-context)
                               (replace-param-refs param-forms %))))

(defn- create-partial-function
  "Creates a function that if called with the operands from a function-ref will
  return a compiled function expression."
  ([name expression]
   (partial function/arity-0 name expression))
  ([name expression op-name]
   (partial function/arity-1 name expression op-name))
  ([name expression op-name-1 op-name-2]
   (partial function/arity-2 name expression op-name-1 op-name-2))
  ([name expression op-name-1 op-name-2 & more]
   (partial function/arity-n name expression (into [op-name-1 op-name-2] more))))

(defn- compile-function-def
  "Compiles the function of `def` in `context`.

  Returns `def` with :expression removed and :function added."
  [context param-forms {:keys [name operand] :as def}]
  (let [{:keys [expression]} (compile-def context param-forms def)]
    (-> (dissoc def :expression)
        (assoc :function (apply create-partial-function name expression (mapv :name operand))))))

(defn- unfiltered-expr-names [expression-defs]
  (into
   #{}
   (keep (fn [[name {:keys [context]}]] (when (= "Unfiltered" context) name)))
   expression-defs))

(defn compile-library
  "Compiles `parsed-library` using `context` into a map of :expression-defs and
  :function-defs.

  Resolves the parameters in the forms of `parsed-library` before compiling
  them. `parameters` maps the names of parameters to the values supplied for
  them. Parameters without supplied value get their default, or null if they
  have no default.

  Returns an anomaly in case of errors."
  [context {:keys [expression-defs function-defs parameter-defs]} parameters]
  (when-ok [{:keys [expression-defs function-defs]}
            (ba/try-anomaly
             (let [param-forms (param-forms parameter-defs parameters)]
               {:expression-defs
                (update-vals expression-defs (partial compile-def context param-forms))
                :function-defs
                (mapv (partial compile-function-def context param-forms) function-defs)}))
            expression-defs (resolve-refs (unfiltered-expr-names expression-defs) expression-defs)]
    {:expression-defs expression-defs
     :function-defs function-defs}))

(defn resolve-all-refs
  "Resolves all expression references in `expression-defs`."
  [expression-defs]
  (resolve-refs #{} expression-defs))

(defn- realize
  "Realizes all reducible collections in `x` into vectors."
  [x]
  (if (instance? IReduceInit x)
    (into [] (map realize) x)
    x))

(defn- eval-unfiltered-xf [context]
  (comp (filter (comp #{"Unfiltered"} :context val))
        (map
         (fn [[name {expr :expression :as expression-def}]]
           (when-ok [expr (ba/try-anomaly (realize (expr/eval context expr nil)))]
             [name (assoc expression-def :expression expr)])))
        (halt-when ba/anomaly?)))

(defn eval-unfiltered
  "Evaluates the expressions of `expression-defs` in the Unfiltered context
  using `context` and replaces them with their results.

  The results are realized, because they end up in other expressions after
  resolving references, and those expressions can outlive the scope of the
  database value of `context`. For example, the expression cache holds
  expressions as keys and evaluates them asynchronously to create Bloom
  filters.

  Returns the updated `expression-defs` or an anomaly in case of errors."
  [context expression-defs]
  (transduce (eval-unfiltered-xf context)
             (completing (fn [r [k v]] (assoc r k v)))
             expression-defs expression-defs))

(defn- optimize-patient-criterion
  "Splits the expression of `expression-def` into a type query and the leftover.

  Returns `expression-def` with the compiled query under :type-query and the
  compiled leftover under :leftover, `expression-def` itself if there is nothing
  to query or an anomaly in case of errors."
  {:arglists '([context expression-def])}
  [{:keys [node] :as context} {:keys [expression] :as expression-def}]
  (let [{:keys [clauses leftover]} (patient-criteria/split (c/form expression))]
    (if (seq clauses)
      (when-ok [type-query (d/compile-type-query node "Patient" clauses)
                leftover (c/compile (assoc context :eval-context "Patient") leftover)]
        (assoc expression-def :type-query type-query :leftover leftover))
      expression-def)))

(defn optimize-patient-criteria
  "Adds type queries to those of the `expression-defs` in the Patient context
  with a name in `names` whose expression tests the gender of the Patient, so
  that the Patients don't have to be loaded if only those for which the
  expression is true are needed.

  Such a definition gets the type query under :type-query and the rest of its
  expression, which is `true` if nothing is left, under :leftover. The
  expression is true for exactly the Patients found by the query for which the
  leftover is true. For all other Patients, it's false or null. The :expression
  itself doesn't change, because its value on every Patient can be needed too.

  Has to be called before `resolve-all-refs`, because the values of the
  expressions in the Unfiltered context can't be compiled.

  Returns the updated `expression-defs` or an anomaly in case of errors."
  [context expression-defs names]
  (transduce
   (comp (keep expression-defs)
         (filter (comp #{"Patient"} :context)))
   (completing
    (fn [expression-defs {:keys [name] :as expression-def}]
      (if-ok [expression-def (optimize-patient-criterion context expression-def)]
        (assoc expression-defs name expression-def)
        reduced)))
   expression-defs
   names))

(defn- optimize-expression-def
  "Optimizes the :expression of `expression-def` and its :leftover, if it has
  one."
  [db expression-def]
  (cond-> (update expression-def :expression c/optimize db)
    (contains? expression-def :leftover)
    (update :leftover c/optimize db)))

(defn optimize
  "Runs optimizations on expressions from `expression-defs` returning new
  expression definitions. Uses `db` so the optimizations are database state
  dependent and can't be reused between database states.

  The expressions should be already self contained. So all refs and params
  should be resolved."
  [db expression-defs]
  (update-vals expression-defs (partial optimize-expression-def db)))
