(ns blaze.fhir.operation.evaluate-measure.measure
  (:refer-clojure :exclude [str])
  (:require
   [blaze.anomaly :as ba :refer [if-ok when-ok]]
   [blaze.async.comp :as ac :refer [do-sync]]
   [blaze.coll.core :as coll]
   [blaze.cql.translator :as cql-translator]
   [blaze.db.api :as d]
   [blaze.elm.compiler :as c]
   [blaze.elm.compiler.library :as library]
   [blaze.elm.expression :as-alias expr]
   [blaze.elm.expression.cache :as ec]
   [blaze.elm.resource :as cr]
   [blaze.fhir.canonical :as canonical]
   [blaze.fhir.operation.evaluate-measure.measure.group :as group]
   [blaze.fhir.operation.evaluate-measure.measure.parameters :as cql-params]
   [blaze.fhir.operation.evaluate-measure.measure.population :as pop]
   [blaze.fhir.operation.evaluate-measure.measure.stratifier :as strat]
   [blaze.fhir.operation.evaluate-measure.measure.util :as measure-util]
   [blaze.fhir.spec.type :as type]
   [blaze.fhir.spec.type.system :as system]
   [blaze.fhir.util :as fu]
   [blaze.handler.fhir.util :as fhir-util]
   [blaze.luid :as luid]
   [blaze.module :as m]
   [blaze.time :as bt]
   [blaze.util :as u :refer [str]]
   [clojure.spec.alpha :as s]
   [clojure.string :as str]
   [java-time.api :as time]
   [prometheus.alpha :as prom]
   [taoensso.timbre :as log])
  (:import
   [java.nio.charset StandardCharsets]
   [java.time Clock]
   [java.util Base64]))

(set! *warn-on-reflection* true)

(prom/defhistogram duration-seconds
  "Latencies in seconds of the individual phases of $evaluate-measure.

  The `op` label distinguishes the phases:

   * `resolve-library` - finds the primary Library resource
   * `translate` - translates its CQL code into ELM
   * `parse` - parses the ELM into forms
   * `compile` - resolves the parameters in the forms and compiles them
   * `eval-unfiltered` - evaluates the expressions in the Unfiltered context
   * `optimize-patient-criteria` - adds type queries for the parts of the
     population criteria that the database can search for, unless a single
     subject is evaluated
   * `resolve-refs` - resolves expression references and removes unused
     expressions
   * `optimize` - optimizes the expressions against the database
   * `attach-cache` - attaches the CQL expression cache, if enabled
   * `evaluate` - evaluates all groups over all subjects
   * `persist` - persists the MeasureReport and the List resources it
     references

  Every phase is observed when it ends, also if it fails."
  {:namespace "fhir"
   :subsystem "evaluate_measure"}
  (take 23 (iterate #(* 2 %) 0.001))
  "op")

(defn- observe
  "Calls `f` with `args`, observing the duration of the phase `op`."
  [op f & args]
  (with-open [_ (prom/timer duration-seconds op)]
    (apply f args)))

(defn observe-future
  "Calls `f` with `args`, observing the duration of the phase `op` until the
  future `f` returns completes.

  Returns a CompletableFuture with the same result as the future `f` returns."
  [op f & args]
  (let [timer (prom/timer duration-seconds op)]
    (-> (apply f args)
        (ac/when-complete (fn [_ _] (prom/observe-duration! timer))))))

;; ---- Compilation -----------------------------------------------------------

(def ^:private text-cql-content
  #(when (-> % :contentType :value #{"text/cql"}) %))

(defn- b64-decode [s]
  (String. ^bytes (.decode (Base64/getDecoder) ^String s)
           StandardCharsets/UTF_8))

(defn- extract-cql-code
  "Extracts the CQL code from the first attachment of `library`.

  Returns an anomaly on errors."
  {:arglists '([library])}
  [{:keys [id content]}]
  (if-let [{{data :value} :data} (some text-cql-content content)]
    (if data
      (b64-decode data)
      (ba/incorrect
       (format "Missing embedded data of first attachment in library with id `%s`." id)
       :fhir/issue "value"
       :fhir.issue/expression "Library.content[0].data"))
    (ba/incorrect
     (format "No attachment with `text/cql` content type found in library with id `%s`." id)
     :fhir/issue "value"
     :fhir.issue/expression "Library.content")))

(defn- translate
  "Translates the CQL code from the first attachment in the `library` resource
  into ELM.

  Returns an anomaly on errors."
  [library]
  (when-ok [cql-code (extract-cql-code library)]
    (-> (cql-translator/translate cql-code)
        (ba/exceptionally
         #(assoc %
                 :fhir/issue "value"
                 :fhir.issue/expression "Measure.library")))))

(defn- compile-library*
  "Compiles `parsed-library` using `context` with the `parameters` of the
  request.

  Returns an anomaly on errors."
  {:arglists '([context parsed-library parameters])}
  [context {:keys [parameter-defs] :as parsed-library} parameters]
  (when-ok [parameters (cql-params/effective-parameters parameter-defs parameters)]
    (library/compile-library context parsed-library parameters)))

(defn- compile-library
  "Translates the CQL code from the first attachment in the `library` resource,
  parses it and compiles it using `context` with the `parameters` of the
  request.

  Returns an anomaly on errors."
  [context library parameters]
  (when-ok [library (observe "translate" translate library)
            parsed-library (observe "parse" library/parse-library library)]
    (observe "compile" compile-library* context parsed-library parameters)))

(defn- canonical-clauses
  "Splits `library-ref` into a `url` search clause and, when present, a
  `version` search clause, following the `url|version` canonical reference
  syntax (FHIR R4 §2.3.0.5)."
  [library-ref]
  (let [[url version] (fu/split-canonical library-ref)]
    (cond-> [["url" url]] version (conj ["version" version]))))

(defn- find-library-by-canonical
  "Searches for Library resources whose `.url` (and, if `library-ref`
  contains a `|version` suffix, `.version`) matches `library-ref`.

  Returns a CompletableFuture that will complete with the highest-priority
  match (by status, version, then recency, per `fu/sort-by-priority`) or nil
  if none was found."
  [db library-ref]
  (if-ok [handles (d/type-query db "Library" (canonical-clauses library-ref))]
    (do-sync [libraries (d/pull-many db (vec handles))]
      (first (fu/sort-by-priority libraries)))
    ac/completed-future))

(defn- existing-library-handle [db id]
  (when-let [handle (d/resource-handle db "Library" id)]
    (when-not (d/deleted? handle)
      handle)))

(defn- find-library-by-literal-ref
  "Returns the Library resource `library-ref` points to when it is a literal
  reference (e.g. `Library/123`), or nil otherwise."
  [db library-ref]
  (let [literal-ref (s/conform :blaze.fhir/literal-ref library-ref)]
    (when-not (s/invalid? literal-ref)
      (let [[type id] literal-ref]
        (when (= "Library" type)
          (some->> (existing-library-handle db id) (d/pull db)))))))

(defn- library-not-found-msg [library-ref]
  (format "The Library resource with canonical URI `%s` was not found." library-ref))

(defn- library-not-found-anom [library-ref]
  (ba/incorrect
   (library-not-found-msg library-ref)
   :fhir/issue "value"
   :fhir.issue/expression "Measure.library"))

(defn- find-library
  "Resolves `library-ref`, which is either a canonical reference (optionally
  with a `|version`) or a literal reference, to a Library resource.

  Canonical references are tried first, falling back to a literal reference
  resolution, per FHIR R4 §2.3.0.5."
  [db library-ref]
  (-> (find-library-by-canonical db library-ref)
      (ac/then-compose
       (fn [library]
         (or (some-> library ac/completed-future)
             (find-library-by-literal-ref db library-ref)
             (ac/completed-future (library-not-found-anom library-ref)))))))

(defn- contained-library-not-found-anom [id]
  (ba/incorrect
   (format "The contained Library resource with id `%s` was not found." id)
   :fhir/issue "value"
   :fhir.issue/expression "Measure.library"))

(defn- find-contained-library
  "Returns the Library resource with `id` contained in `measure` or an anomaly
  if there is none."
  [{:keys [contained]} id]
  (or (some #(when (and (identical? :fhir/Library (:fhir/type %)) (= id (:id %))) %)
            contained)
      (contained-library-not-found-anom id)))

(defn- local-library-ref
  "Returns the id of the contained resource `library-ref` points to if it is a
  local reference of the form `#<id>`, or nil otherwise."
  [library-ref]
  (when (str/starts-with? library-ref "#")
    (subs library-ref 1)))

(defn- resolve-library*
  "Resolves `library-ref` of `measure` either to a Library contained in
  `measure` (local reference `#<id>`) or to a Library stored in `db`."
  [db measure library-ref]
  (if-let [id (local-library-ref library-ref)]
    (ac/completed-future (find-contained-library measure id))
    (find-library db library-ref)))

(defn- resolve-library [db measure library-ref]
  (observe-future "resolve-library" resolve-library* db measure library-ref))

(defn- remove-unused-defs
  "Removes all expression definitions from `expression-defs` that are not
  referenced by `measure`.

  This function should be only called after `library/resolve-all-refs` was
  called in order to ensure that no open references exist."
  [expression-defs measure]
  (into {} (filter (comp (measure-util/expression-names measure) key)) expression-defs))

(defn- compile-context
  "Returns the context for compiling expressions using the node of `db`, the
  `value-set-expander` and the optional `terminology-service`."
  [db terminology-service value-set-expander]
  (cond-> {:node (d/node db)
           :value-set-expander value-set-expander}
    terminology-service
    (assoc :terminology-service terminology-service)))

(defn- compile-primary-library
  "Compiles the CQL code from the first library resource which is referenced
  from `measure` with the `parameters` of the request.

  The `db` is used to load the library resource and its node is used for
  compilation, together with the `terminology-service` and the
  `value-set-expander` of `context`.

  Returns an anomaly on errors."
  {:arglists '([db context measure parameters])}
  [db {:keys [terminology-service value-set-expander]} measure parameters]
  (if-let [library-ref (-> measure :library first :value)]
    (do-sync [library (resolve-library db measure library-ref)]
      (compile-library
       (compile-context db terminology-service value-set-expander)
       library parameters))
    (ac/completed-future
     (ba/unsupported
      "Missing primary library. Currently only CQL expressions together with one primary library are supported."
      :fhir/issue "not-supported"
      :fhir.issue/expression "Measure.library"
      :measure measure))))

;; ---- Evaluation ------------------------------------------------------------

(defn- evaluate-population-futures [context populations]
  (into [] (map-indexed (partial pop/evaluate context)) populations))

(defn- evaluate-group*
  [{:group/keys [combine-op] :as context} {:keys [population]}]
  (let [futures (evaluate-population-futures context population)]
    (do-sync [_ (ac/all-of futures)]
      (transduce (map ac/join) combine-op futures))))

(defn- stratifiers-reduce-op [context stratifiers]
  (when-ok [reduce-ops
            (into
             []
             (comp (map-indexed
                    (fn [idx stratifier]
                      (strat/reduce-op
                       (assoc context :stratifier-idx idx)
                       stratifier)))
                   (halt-when ba/anomaly?))
             stratifiers)]
    (fn [db]
      (let [reduce-ops (mapv #(% db) reduce-ops)]
        (fn
          ([] (mapv #(%) reduce-ops))
          ([rets x]
           (loop [[reduce-op & reduce-ops] reduce-ops
                  [ret & rets] rets
                  result []]
             (if reduce-op
               (let [ret (reduce-op ret x)]
                 (if (reduced? ret)
                   ret
                   (recur reduce-ops rets (conj result ret))))
               result))))))))

(defn- population-basis [{:keys [extension]}]
  (some
   (fn [{:keys [url value]}]
     (when (= "http://hl7.org/fhir/us/cqfmeasures/StructureDefinition/cqfm-populationBasis" url)
       (let [basis (:value value)]
         (when-not (= "boolean" basis)
           basis))))
   extension))

(defn- assoc-ops
  [{:keys [report-type] luid-generator ::luid/generator :as context}
   {:keys [code stratifier]}]
  (if (= "subject-list" report-type)
    (if (seq stratifier)
      (when-ok [reduce-op (stratifiers-reduce-op context stratifier)]
        (assoc
         context
         :reduce-op
         (fn [db]
           (let [reduce-op (reduce-op db)]
             (fn
               ([] {:handles [] :strata (reduce-op)})
               ([ret] ret)
               ([{:keys [handles strata]} handle]
                (let [strata (reduce-op strata handle)]
                  (if (reduced? strata)
                    strata
                    {:handles (conj handles handle)
                     :strata strata}))))))
         :combine-op
         (fn
           ([]
            {:handles []
             :strata (mapv (constantly {}) stratifier)})
           ([{handles-a :handles strata-a :strata}
             {handles-b :handles strata-b :strata}]
            {:handles (into handles-a handles-b)
             :strata (mapv (partial merge-with into) strata-a strata-b)}))
         :group/combine-op
         (group/combine-op-subject-list-stratifier luid-generator code stratifier)))
      (assoc
       context
       :reduce-op (fn [_db] conj)
       :combine-op into
       :group/combine-op (group/combine-op-subject-list luid-generator code)))
    (if (seq stratifier)
      (when-ok [reduce-op (stratifiers-reduce-op context stratifier)]
        (assoc
         context
         :reduce-op
         (fn [db]
           (let [reduce-op (reduce-op db)]
             (fn
               ([] {:count 0 :strata (reduce-op)})
               ([ret] ret)
               ([{:keys [count strata]} handles]
                (let [strata (reduce-op strata handles)]
                  (if (reduced? strata)
                    strata
                    {:count (inc count)
                     :strata strata}))))))
         :combine-op
         (fn
           ([]
            {:count 0
             :strata (mapv (constantly {}) stratifier)})
           ([{count-a :count strata-a :strata} {count-b :count strata-b :strata}]
            {:count (+ count-a count-b)
             :strata (mapv (partial merge-with +) strata-a strata-b)}))
         :group/combine-op
         (group/combine-op-count-stratifier luid-generator code stratifier)))
      (assoc
       context
       :reduce-op (fn [_db] ((map (constantly 1)) +))
       :combine-op +
       :count-only? true
       :group/combine-op (group/combine-op-count luid-generator code)))))

(defn- evaluate-group [context group]
  (if-ok [context (-> (assoc context :population-basis (population-basis group))
                      (assoc-ops group))]
    (evaluate-group* context group)
    ac/completed-future))

(defn- evaluate-groups* [{::luid/keys [generator] :as context} groups]
  (transduce
   (map-indexed vector)
   (completing
    (fn [ret [idx group]]
      (ac/then-compose
       ret
       (fn [{::luid/keys [generator] :as ret}]
         (-> (evaluate-group (assoc context ::luid/generator generator :group-idx idx) group)
             (ac/then-apply (partial measure-util/merge-result ret)))))))
   (ac/completed-future {:result [] ::luid/generator generator :tx-ops []})
   groups))

(defn- cancelled-groups-msg [id subject-type duration]
  (format "Evaluation of Measure with ID `%s` and subject type `%s` was cancelled after %.0f ms."
          id subject-type (* duration 1e3)))

(defn- evaluate-groups-msg [id subject-type duration]
  (format "Evaluated Measure with ID `%s` and subject type `%s` in %.0f ms."
          id subject-type (* duration 1e3)))

(defn- evaluate-groups
  "Evaluates the groups of `measure`.

  Returns a CompletableFuture that will complete with the result together with
  the duration in seconds of the whole evaluation, which began at `start`, a
  value of `System/nanoTime`."
  {:arglists '([start context measure])}
  [start {:keys [subject-type] :as context} {:keys [id] groups :group}]
  (-> (observe-future "evaluate" evaluate-groups* context groups)
      (ac/handle
       (fn [groups anom]
         (let [duration (u/duration-s start)]
           (if anom
             (do (when (ba/interrupted? anom)
                   (log/debug (cancelled-groups-msg id subject-type duration)))
                 anom)
             (do (log/debug (evaluate-groups-msg id subject-type duration))
                 [groups duration])))))))

(defn- canonical [context {:keys [id] {url :value} :url {version :value} :version}]
  (if url
    (cond-> url version (str "|" version))
    (fhir-util/instance-url context "Measure" id)))

(defn- get-first-code [codings system]
  (some #(when (= system (-> % :system :value)) (-> % :code :value)) codings))

(defn- subject-type [{{codings :coding} :subject}]
  (or (get-first-code codings "http://hl7.org/fhir/resource-types") "Patient"))

(defn- eval-duration
  "Returns both the current and legacy eval-duration extensions."
  [duration]
  (canonical/extensions
   "StructureDefinition/eval-duration"
   (type/quantity
    {:code #fhir/code "s"
     :system #fhir/uri-interned "http://unitsofmeasure.org"
     :unit #fhir/string "s"
     :value (type/decimal duration)})))

(defn- count-quantity-value
  "Converts the integer `n` into a FHIR decimal without decimal places.

  Doesn't use `bigdec`, because it converts integers through a double since
  Clojure 1.13.0-alpha7, resulting in `1.0M` instead of `1M`."
  [n]
  (type/decimal (BigDecimal/valueOf (long n))))

(defn- bloom-filter-ratio
  "Returns both the current and legacy extensions with a number of available
  Bloom filters over the total number of requested Bloom filters."
  [bloom-filters]
  (canonical/extensions
   "StructureDefinition/bloom-filter-ratio"
   (type/ratio
    {:numerator
     (type/quantity {:value (count-quantity-value (coll/count-reducible (coll/eduction (remove ba/anomaly?) bloom-filters)))})
     :denominator
     (type/quantity {:value (count-quantity-value (count bloom-filters))})})))

(defn- local-ref [handle]
  (str (name (:fhir/type handle)) "/" (:id handle)))

(def ^:private measure-report-types
  "Maps the `reportType` parameter of $evaluate-measure to the type of the
  MeasureReport."
  {"population" #fhir/code "summary"
   "subject-list" #fhir/code "subject-list"
   "subject" #fhir/code "individual"})

(defn- measure-report
  [{:keys [now report-type subject-handle bloom-filters] :as context} measure
   {[start end] :period} [{:keys [result]} duration]]
  (cond->
   {:fhir/type :fhir/MeasureReport
    :extension
    (into (eval-duration duration) (bloom-filter-ratio bloom-filters))
    :status #fhir/code "complete"
    :type (measure-report-types report-type)
    :measure (type/canonical (canonical context measure))
    :date (type/dateTime now)
    :period
    (type/period
     {:start (type/dateTime (system/parse-date-time (str start)))
      :end (type/dateTime (system/parse-date-time (str end)))})}

    subject-handle
    (assoc :subject (type/reference {:reference (type/string (local-ref subject-handle))}))

    (seq result)
    (assoc :group result)))

(defn- missing-subject-msg [type id]
  (format "Subject with type `%s` and id `%s` was not found." type id))

(defn- subject-handle* [db type id]
  (if-let [handle (d/resource-handle db type id)]
    (if (d/deleted? handle)
      (ba/incorrect (missing-subject-msg type id))
      handle)
    (ba/incorrect (missing-subject-msg type id))))

(defn- type-mismatch-msg [measure-subject-type eval-subject-type]
  (format "Type mismatch between evaluation subject `%s` and Measure subject `%s`."
          eval-subject-type measure-subject-type))

(defn- subject-handle [db subject-type subject-ref]
  (if (vector? subject-ref)
    (if (= subject-type (first subject-ref))
      (subject-handle* db subject-type (second subject-ref))
      (ba/incorrect (type-mismatch-msg subject-type (first subject-ref))))
    (subject-handle* db subject-type subject-ref)))

(defn- timeout-eclipsed-msg [timeout]
  (format "Timeout of %d millis eclipsed while evaluating."
          (bt/as-millis timeout)))

(defn- eval-unfiltered [context expression-defs]
  (observe "eval-unfiltered" library/eval-unfiltered context expression-defs))

(defn- optimize-patient-criteria*
  [{:keys [db terminology-service value-set-expander]} expression-defs measure]
  (library/optimize-patient-criteria
   (compile-context db terminology-service value-set-expander)
   expression-defs
   (measure-util/population-expression-names measure)))

(defn- optimize-patient-criteria
  "Adds type queries for the parts of the population criteria of `measure` that
  the database can search for.

  Returns an anomaly on errors."
  [context expression-defs measure]
  (observe "optimize-patient-criteria" optimize-patient-criteria*
           context expression-defs measure))

(defn- attach-cache-leftover
  "Attaches `cache` to the :leftover of `expression-def`.

  Its Bloom filters aren't returned, because they are among those of the
  :expression, which the :leftover is a part of."
  [cache expression-def]
  (update expression-def :leftover (comp first #(c/attach-cache % cache))))

(defn- attach-cache-expr
  [cache context [name {:keys [expression] :as expression-def}]]
  (let [[expression bloom-filters] (c/attach-cache expression cache)
        expression-def (cond->> (assoc expression-def :expression expression)
                         (contains? expression-def :leftover)
                         (attach-cache-leftover cache))]
    (-> (assoc-in context [:expression-defs name] expression-def)
        (update :bloom-filters into bloom-filters))))

(defn- attach-cache* [{:keys [expression-defs] :as context} cache]
  (reduce
   (partial attach-cache-expr cache)
   (assoc context :bloom-filters [])
   expression-defs))

(defn- attach-cache [context cache]
  (observe "attach-cache" attach-cache* context cache))

(defn- resolve-refs*
  "Resolves all references in `expression-defs` and removes the expression
  definitions not referenced by `measure`.

  Returns an anomaly on errors."
  [expression-defs measure]
  (when-ok [expression-defs (library/resolve-all-refs expression-defs)]
    (remove-unused-defs expression-defs measure)))

(defn- resolve-refs [expression-defs measure]
  (observe "resolve-refs" resolve-refs* expression-defs measure))

(defn timeout-eclipsed-fn [clock now timeout]
  (let [timeout-instant (bt/to-instant (bt/plus now timeout))]
    #(when-not (.isBefore (.instant ^Clock clock) timeout-instant)
       (ba/interrupted
        (timeout-eclipsed-msg timeout)
        :timeout timeout))))

(defn- enhance-context
  [{:keys [clock db timeout]
    :blaze/keys [cancelled?]
    ::expr/keys [cache]
    :or {timeout (time/hours 1)}
    :as context} measure
   {:keys [report-type subject-ref] in-parameters :parameters}]
  (let [subject-type (subject-type measure)
        now (bt/offset-date-time clock)
        timeout-eclipsed? (timeout-eclipsed-fn clock now timeout)]
    (do-sync [{:keys [expression-defs function-defs]}
              (compile-primary-library db context measure in-parameters)]
      (when-ok [subject-handle (some->> subject-ref (subject-handle db subject-type))]
        (let [context
              (cond->
               (assoc
                context
                :db db
                :now now
                ;; if a cancelled? function is available we don't use timeout
                :interrupted? (if cancelled? cancelled? timeout-eclipsed?)
                :expression-defs expression-defs
                :subject-type subject-type
                :report-type report-type
                ::luid/generator (m/luid-generator context))
                function-defs
                (assoc :function-defs function-defs))]
          (when-ok [expression-defs (eval-unfiltered context expression-defs)
                    expression-defs (if subject-handle
                                      expression-defs
                                      (optimize-patient-criteria context expression-defs measure))
                    expression-defs (resolve-refs expression-defs measure)]
            (cond-> (assoc
                     context
                     :expression-defs
                     (observe "optimize" library/optimize db expression-defs))
              cache (attach-cache (ec/with-max-t cache (d/t db)))
              subject-handle
              (assoc :subject-handle (cr/mk-resource db subject-handle)))))))))

(defn evaluate-measure
  "Evaluates `measure` inside `context` with `params`.

  Returns a CompletableFuture that will complete with an already completed
  MeasureReport under :resource which isn't persisted and optional :tx-ops or
  will complete exceptionally with an anomaly in case of errors."
  {:arglists '([context measure params])}
  [context {:keys [id] :as measure} params]
  (log/debug (format "Start evaluating Measure with ID `%s`..." id))
  (let [start (System/nanoTime)]
    (-> (enhance-context context measure params)
        (ac/then-compose
         (fn [context]
           (do-sync [[{:keys [tx-ops]} :as result] (evaluate-groups start context measure)]
             (cond->
              {:resource (measure-report context measure params result)}
               (seq tx-ops)
               (assoc :tx-ops tx-ops)))))
        (ac/exceptionally #(assoc % :measure-id id)))))
