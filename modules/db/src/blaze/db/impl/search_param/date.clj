(ns blaze.db.impl.search-param.date
  (:require
   [blaze.anomaly :as ba :refer [if-ok when-ok]]
   [blaze.byte-string :as bs]
   [blaze.coll.core :as coll]
   [blaze.db.impl.codec :as codec]
   [blaze.db.impl.codec.date :as codec-date]
   [blaze.db.impl.index.index-handle :as ih]
   [blaze.db.impl.index.resource-search-param-value :as r-sp-v]
   [blaze.db.impl.index.search-param-value-resource :as sp-vr]
   [blaze.db.impl.index.single-version-id :as svi]
   [blaze.db.impl.index.t-by-instant :as t-by-instant]
   [blaze.db.impl.index.type-as-of :as tao]
   [blaze.db.impl.protocols :as p]
   [blaze.db.impl.search-param.core :as sc]
   [blaze.db.impl.search-param.util :as u]
   [blaze.db.impl.search-param.value-scan :as vs]
   [blaze.fhir-path :as fhir-path]
   [blaze.fhir.spec.type.system :as system]
   [cognitect.anomalies :as anom]
   [taoensso.timbre :as log])
  (:import
   [java.time Instant ZoneOffset]))

(set! *warn-on-reflection* true)

(defmulti index-entries
  "Returns index entries for `value` from a resource."
  {:arglists '([url value])}
  (fn [_ value] (:fhir/type value)))

(defmethod index-entries :fhir/date
  [_ date]
  (when-let [value (:value date)]
    [[nil (codec-date/encode-range value)]]))

(defmethod index-entries :fhir/dateTime
  [_ date-time]
  (when-let [value (:value date-time)]
    [[nil (codec-date/encode-range value)]]))

(defmethod index-entries :fhir/instant
  [_ date-time]
  (when-let [value (:value date-time)]
    [[nil (codec-date/encode-range value)]]))

(defmethod index-entries :fhir/Period
  [_ {:keys [start end]}]
  [[nil (codec-date/encode-range (:value start) (:value end))]])

(defmethod index-entries :default
  [url value]
  (log/warn (u/format-skip-indexing-msg value url "date")))

(defn- all-keys
  "Returns a reducible collection of `[value single-version-id]` tuples of the
  whole range prefixed with `c-hash` and `tid`."
  [{:keys [snapshot]} c-hash tid]
  (sp-vr/all-keys snapshot c-hash tid))

(defn- all-keys-prev
  [{:keys [snapshot]} c-hash tid]
  (sp-vr/all-keys-prev snapshot c-hash tid))

(def ^:private drop-value
  (map #(nth % 1)))

(defn- equal?
  "Returns true if the parameter value interval `[param-lb param-ub]` fully
  contains the resource value interval `value`."
  [value param-lb param-ub]
  (and (bs/<= param-lb (codec-date/lower-bound-bytes value))
       (bs/<= (codec-date/upper-bound-bytes value) param-ub)))

(defn- not-equal? [value param-lb param-ub]
  (not (equal? value param-lb param-ub)))

(defn- greater-than? [param-ub value]
  (bs/< param-ub (codec-date/upper-bound-bytes value)))

(defn- less-than? [value param-lb]
  (bs/< (codec-date/lower-bound-bytes value) param-lb))

(defn- greater-equal?
  "The range above the parameter value intersects (i.e. overlaps) with the range
  of the resource value, or the range of the parameter value fully contains the
  range of the resource value."
  [param-lb param-ub value]
  (or (bs/<= param-ub (codec-date/upper-bound-bytes value))
      (bs/<= param-lb (codec-date/lower-bound-bytes value))))

(defn- less-equal? [value param-lb param-ub]
  (or (bs/<= (codec-date/lower-bound-bytes value) param-lb)
      (bs/<= (codec-date/upper-bound-bytes value) param-ub)))

(defn- starts-after? [param-ub value]
  (bs/<= param-ub (codec-date/lower-bound-bytes value)))

(defn- ends-before? [value param-lb]
  (bs/<= (codec-date/upper-bound-bytes value) param-lb))

(defn- approximately?
  "Returns true if the interval `v` overlaps with the interval `q`."
  [value param-lb param-ub]
  (let [v-lb (codec-date/lower-bound-bytes value)
        v-ub (codec-date/upper-bound-bytes value)]
    (or (bs/<= param-lb v-lb param-ub)
        (bs/<= param-lb v-ub param-ub)
        (and (bs/< v-lb param-lb) (bs/< param-ub v-ub)))))

(defn- matches?
  "Returns true if the resource value `value` matches `compiled-value`."
  {:arglists '([value compiled-value])}
  [value {:keys [op] param-lb :lower-bound param-ub :upper-bound}]
  (case op
    :eq (equal? value param-lb param-ub)
    :ne (not-equal? value param-lb param-ub)
    :gt (greater-than? param-ub value)
    :lt (less-than? value param-lb)
    :ge (greater-equal? param-lb param-ub value)
    :le (less-equal? value param-lb param-ub)
    :sa (starts-after? param-ub value)
    :eb (ends-before? value param-lb)
    :ap (approximately? value param-lb param-ub)))

(def ^:private no-value
  #blaze/byte-string"")

(defmulti ^:private value-range
  "Returns the range of the values matching `compiled-value`.

  The index orders values by their lower bound. So the ranges of operators
  depending on the upper bound of values hold all values and filter them. The
  :default method covers those operators: :ne, :gt, :ge, :le, :eb and :ap."
  {:arglists '([compiled-value])}
  :op)

(defmethod value-range :eq
  [{param-lb :lower-bound param-ub :upper-bound :as compiled-value}]
  {:start param-lb :end (vs/prefix-end param-ub)
   :filter #(matches? % compiled-value)})

(defmethod value-range :lt
  [{param-lb :lower-bound}]
  {:start no-value :end param-lb})

(defmethod value-range :sa
  [{param-ub :upper-bound}]
  {:start param-ub})

(defmethod value-range :default
  [compiled-value]
  {:start no-value :filter #(matches? % compiled-value)})

(defn- matcher [{:keys [snapshot]} c-hash compiled-values]
  (r-sp-v/range-filter
   snapshot
   (r-sp-v/resource-handle-search-param-value-encoder c-hash)
   (fn [resource-handle] (r-sp-v/key-size (:id resource-handle)))
   (mapv value-range compiled-values)))

(defn- single-version-id-matcher [{:keys [snapshot]} tid c-hash compiled-values]
  (r-sp-v/range-filter
   snapshot
   (r-sp-v/single-version-id-search-param-value-encoder tid c-hash)
   (fn [single-version-id] (r-sp-v/key-size (svi/id single-version-id)))
   (mapv value-range compiled-values)))

(defn- invalid-date-time-value-msg [value]
  (format "Invalid date-time value `%s`." value))

(defn- dual-bound-value [op date-time]
  {:op op
   :lower-bound (codec-date/encode-lower-bound date-time)
   :upper-bound (codec-date/encode-upper-bound date-time)})

(defn ge-value [date-time]
  (dual-bound-value :ge date-time))

(defn le-value [date-time]
  (dual-bound-value :le date-time))

(defrecord SearchParamDate [name url type base code c-hash expression
                            single-value-tids]
  p/SearchParam
  (-validate-modifier [_ modifier]
    (some->> modifier (u/modifier-anom #{"missing"} code)))

  (-compile-value [_ _ value]
    (let [[op value] (u/separate-op value)]
      (if-ok [date-time (system/parse-date-time value)]
        (case op
          (:eq :ne :ge :le :ap)
          (dual-bound-value op date-time)
          (:gt :sa)
          {:op op
           :upper-bound (codec-date/encode-upper-bound date-time)}
          (:lt :eb)
          {:op op
           :lower-bound (codec-date/encode-lower-bound date-time)})
        #(assoc % ::anom/message (invalid-date-time-value-msg value)))))

  (-compile-values [search-param modifier values]
    (u/compile-distinct-values search-param modifier values))

  (-estimated-scan-size [_ _ _ _ _]
    (ba/unsupported))

  (-supports-ordered-index-handles [_ _ _ _ _]
    false)

  (-ordered-index-handles [_ _ _ _ _]
    (ba/unsupported))

  (-ordered-index-handles [_ _ _ _ _ _]
    (ba/unsupported))

  (-index-handles [_ db tid _ compiled-values]
    (vs/value-scan single-value-tids db c-hash tid
                   (mapv value-range compiled-values)))

  (-index-handles [_ db tid _ compiled-values start-id]
    (vs/value-scan single-value-tids db c-hash tid
                   (mapv value-range compiled-values) start-id))

  (-sorted-index-handles [_ db tid direction]
    (coll/eduction
     (comp drop-value
           u/by-id-grouper)
     (if (= :asc direction)
       (all-keys db c-hash tid)
       (all-keys-prev db c-hash tid))))

  (-sorted-index-handles [search-param db tid direction _start-id]
   ;; starting with a particilar id isn't possible
    (p/-sorted-index-handles search-param db tid direction))

  (-supports-ordered-compartment-index-handles [_ _ _]
    false)

  (-ordered-compartment-index-handles [_ _ _ _ _ _]
    (ba/unsupported))

  (-ordered-compartment-index-handles [_ _ _ _ _ _ _]
    (ba/unsupported))

  (-matcher [_ db _ compiled-values]
    (matcher db c-hash compiled-values))

  (-single-version-id-matcher [_ db tid _ compiled-values]
    (single-version-id-matcher db tid c-hash compiled-values))

  (-postprocess-matches [_ _ _ _ _])

  (-index-values [search-param resolver resource]
    (when-ok [values (fhir-path/eval resolver expression resource)]
      (coll/eduction (p/-index-value-compiler search-param) values)))

  (-index-value-compiler [_]
    (mapcat (partial index-entries url))))

(defn- last-updated-dual-bound-value [op date-time]
  {:op op
   :lower-bound (codec-date/encode-lower-bound date-time)
   :upper-bound (codec-date/encode-upper-bound date-time)
   :lower-bound-dt (system/date-time-lower-bound date-time)
   :upper-bound-dt (system/date-time-upper-bound date-time)})

(defn- last-updated [db resource-handle]
  (let [t (:t resource-handle)
        tx (p/-tx db t)
        instant (:blaze.db.tx/instant tx)]
    (.atOffset ^Instant instant ZoneOffset/UTC)))

(defn- last-updated-equal?
  "Returns true if the parameter value interval `[param-lb param-ub]` fully
  contains the resource value interval `value`."
  [value param-lb param-ub]
  (and (<= param-lb (system/date-time-lower-bound value))
       (<= (system/date-time-upper-bound value) param-ub)))

(defn- last-updated-not-equal? [value param-lb param-ub]
  (not (last-updated-equal? value param-lb param-ub)))

(defn- last-updated-greater-than? [param-ub value]
  (< param-ub (system/date-time-upper-bound value)))

(defn- last-updated-less-than? [value param-lb]
  (< (system/date-time-lower-bound value) param-lb))

(defn- last-updated-greater-equal?
  "The range above the parameter value intersects (i.e. overlaps) with the range
  of the resource value, or the range of the parameter value fully contains the
  range of the resource value."
  [param-lb param-ub value]
  (or (<= param-ub (system/date-time-upper-bound value))
      (<= param-lb (system/date-time-lower-bound value))))

(defn- last-updated-less-equal? [date-time param-lb param-ub]
  (or (<= (system/date-time-lower-bound date-time) param-lb)
      (<= (system/date-time-upper-bound date-time) param-ub)))

(defn- last-updated-starts-after? [param-ub value]
  (<= param-ub (system/date-time-lower-bound value)))

(defn- last-updated-ends-before? [value param-lb]
  (<= (system/date-time-upper-bound value) param-lb))

(defn- last-updated-approximately?
  "Returns true if the interval `v` overlaps with the interval `q`."
  [value param-lb param-ub]
  (let [v-lb (system/date-time-lower-bound value)
        v-ub (system/date-time-upper-bound value)]
    (or (<= param-lb v-lb param-ub)
        (<= param-lb v-ub param-ub)
        (and (< v-lb param-lb) (< param-ub v-ub)))))

(defn- last-updated-window-lower-seconds
  "Returns the lower bound in seconds since epoch of the window of possible
  `_lastUpdated` values matching `compiled-value` or nil if the window has no
  lower bound."
  [{:keys [op] lb :lower-bound-dt ub :upper-bound-dt}]
  (case op
    (:eq :ge :ap) lb
    (:gt :sa) ub
    nil))

(defn- last-updated-window-upper-seconds
  "Returns the upper bound in seconds since epoch of the window of possible
  `_lastUpdated` values matching `compiled-value` or nil if the window has no
  upper bound."
  [{:keys [op] lb :lower-bound-dt ub :upper-bound-dt}]
  (case op
    (:eq :le :ap) ub
    (:lt :eb) lb
    nil))

(defn- last-updated-since-t
  "Returns the exclusive lower `t` bound of all transactions with an instant
  possibly matching `compiled-value`, never smaller than the `since-t` of
  `db`."
  {:arglists '([db compiled-value])}
  [{:keys [snapshot since-t]} compiled-value]
  (if-let [dt (last-updated-window-lower-seconds compiled-value)]
    (let [instant (.minusMillis (Instant/ofEpochSecond dt) 1)]
      (if (neg? (inst-ms instant))
        since-t
        (max (long since-t)
             (long (or (t-by-instant/t-by-instant snapshot instant) 0)))))
    since-t))

(defn- last-updated-start-t
  "Returns the inclusive upper `t` bound of all transactions with an instant
  possibly matching `compiled-value` or nil if there is none."
  {:arglists '([db compiled-value])}
  [{:keys [snapshot t]} compiled-value]
  (if-let [dt (last-updated-window-upper-seconds compiled-value)]
    (let [instant (.plusMillis (Instant/ofEpochSecond dt) 999)]
      (when-not (neg? (inst-ms instant))
        (when-let [start-t (t-by-instant/t-by-instant snapshot instant)]
          (min (long t) (long start-t)))))
    t))

(defn- last-updated-index-handles
  "Returns a reducible collection of index handles of all current resource
  versions created within the window of transactions possibly matching
  `compiled-value`, in order of descending `t`, optionally starting at
  `start-id`."
  ([db tid compiled-value]
   (if-let [start-t (last-updated-start-t db compiled-value)]
     (coll/eduction
      (map ih/from-resource-handle)
      (tao/type-list-desc db tid
                          (last-updated-since-t db compiled-value)
                          start-t nil))
     []))
  ([db tid compiled-value start-id]
   (if-let [start-t (:t (p/-resource-handle db tid start-id))]
     (coll/eduction
      (map ih/from-resource-handle)
      (tao/type-list-desc db tid
                          (last-updated-since-t db compiled-value)
                          start-t start-id))
     [])))

(defn- last-updated-sorted-index-handles
  "Returns a reducible collection of index handles of all current resource
  versions of type `tid`, ordered by `_lastUpdated` according to `direction`,
  optionally starting at `start-id`."
  ([{:keys [t since-t] :as db} tid direction]
   (coll/eduction
    (map ih/from-resource-handle)
    (if (= :asc direction)
      (tao/type-list-asc db tid)
      (tao/type-list-desc db tid since-t t nil))))
  ([{:keys [since-t] :as db} tid direction start-id]
   (if-let [start-t (:t (p/-resource-handle db tid start-id))]
     (coll/eduction
      (map ih/from-resource-handle)
      (if (= :asc direction)
        (tao/type-list-asc db tid start-t start-id)
        (tao/type-list-desc db tid since-t start-t start-id)))
     [])))

(defn- last-updated-matcher [db compiled-values]
  (filter
   (fn [resource-handle]
     (let [value (last-updated db resource-handle)]
       (some
        (fn [{:keys [op] param-lb :lower-bound-dt param-ub :upper-bound-dt}]
          (case op
            :eq (last-updated-equal? value param-lb param-ub)
            :ne (last-updated-not-equal? value param-lb param-ub)
            :gt (last-updated-greater-than? param-ub value)
            :lt (last-updated-less-than? value param-lb)
            :ge (last-updated-greater-equal? param-lb param-ub value)
            :le (last-updated-less-equal? value param-lb param-ub)
            :sa (last-updated-starts-after? param-ub value)
            :eb (last-updated-ends-before? value param-lb)
            :ap (last-updated-approximately? value param-lb param-ub)))
        compiled-values)))))

(defrecord SearchParamDateLastUpdated [name url type base code c-hash expression]
  p/SearchParam
  (-validate-modifier [_ modifier]
    (some->> modifier (u/modifier-anom #{"missing"} code)))

  (-compile-value [_ _ value]
    (let [[op value] (u/separate-op value)]
      (if-ok [date-time (system/parse-date-time value)]
        (case op
          (:eq :ne :ge :le :ap)
          (last-updated-dual-bound-value op date-time)
          (:gt :sa)
          {:op op
           :upper-bound (codec-date/encode-upper-bound date-time)
           :upper-bound-dt (system/date-time-upper-bound date-time)}
          (:lt :eb)
          {:op op
           :lower-bound (codec-date/encode-lower-bound date-time)
           :lower-bound-dt (system/date-time-lower-bound date-time)})
        #(assoc % ::anom/message (invalid-date-time-value-msg value)))))

  (-compile-values [search-param modifier values]
    (u/compile-distinct-values search-param modifier values))

  (-estimated-scan-size [_ _ _ _ _]
    (ba/unsupported))

  (-supports-ordered-index-handles [_ _ _ _ _]
    false)

  (-ordered-index-handles [_ _ _ _ _]
    (ba/unsupported))

  (-ordered-index-handles [_ _ _ _ _ _]
    (ba/unsupported))

  (-index-handles [_ db tid _ compiled-values]
    (u/per-value-index-handles (partial last-updated-index-handles db tid)
                               compiled-values))

  (-index-handles [_ db tid _ compiled-values start-id]
    (u/per-value-index-handles db tid (partial last-updated-index-handles db tid)
                               compiled-values start-id))

  (-sorted-index-handles [_ db tid direction]
    (last-updated-sorted-index-handles db tid direction))

  (-sorted-index-handles [_ db tid direction start-id]
    (last-updated-sorted-index-handles db tid direction start-id))

  (-supports-ordered-compartment-index-handles [_ _ _]
    false)

  (-ordered-compartment-index-handles [_ _ _ _ _ _]
    (ba/unsupported))

  (-ordered-compartment-index-handles [_ _ _ _ _ _ _]
    (ba/unsupported))

  (-matcher [_ db _ compiled-values]
    (last-updated-matcher db compiled-values))

  (-single-version-id-matcher [search-param db tid modifier compiled-values]
    (u/single-version-id-matcher search-param db tid modifier compiled-values))

  (-postprocess-matches [_ db _ _ compiled-values]
    (last-updated-matcher db compiled-values))

  ;; The _lastUpdated search parameter is queried over the TypeAsOf index, so
  ;; these date index entries are no longer read. They are still written so a
  ;; downgrade to an older Blaze version – which queries _lastUpdated over the
  ;; date indexes – keeps working.
  (-index-values [search-param resolver resource]
    (when-ok [values (fhir-path/eval resolver expression resource)]
      (coll/eduction (p/-index-value-compiler search-param) values)))

  (-index-value-compiler [_]
    (mapcat (partial index-entries url))))

(defmethod sc/search-param "date"
  [{:keys [single-value-tids]} {:keys [name url type base code expression]}]
  (if expression
    (when-ok [form (fhir-path/parse expression)
              compiled-expression (fhir-path/compile form)]
      (if (= "_lastUpdated" code)
        (->SearchParamDateLastUpdated name url type base code (codec/c-hash code)
                                      compiled-expression)
        (->SearchParamDate name url type base code (codec/c-hash code)
                           compiled-expression
                           (single-value-tids form))))
    (ba/unsupported (u/missing-expression-msg url))))
