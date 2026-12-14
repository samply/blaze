(ns blaze.db.impl.search-param.quantity
  (:refer-clojure :exclude [str])
  (:require
   [blaze.anomaly :as ba :refer [if-ok when-ok]]
   [blaze.byte-string :as bs]
   [blaze.coll.core :as coll]
   [blaze.db.impl.codec :as codec]
   [blaze.db.impl.index.resource-search-param-value :as r-sp-v]
   [blaze.db.impl.index.single-version-id :as svi]
   [blaze.db.impl.protocols :as p]
   [blaze.db.impl.search-param.core :as sc]
   [blaze.db.impl.search-param.util :as u]
   [blaze.db.impl.search-param.value-scan :as vs]
   [blaze.fhir-path :as fhir-path]
   [blaze.fhir.spec.type.system :as system]
   [blaze.util :refer [str]]
   [clojure.string :as str]
   [cognitect.anomalies :as anom]
   [taoensso.timbre :as log]))

(set! *warn-on-reflection* true)

(defmulti index-entries
  "Returns index entries for `value` from a resource."
  {:arglists '([url value])}
  (fn [_ value] (:fhir/type value)))

(defn- index-quantity-entries
  [{:keys [value] {system :value} :system {code :value} :code {unit :value} :unit}]
  (when-let [value (:value value)]
    (cond-> [[nil (codec/quantity nil value)]]
      code
      (conj [nil (codec/quantity code value)])
      (and unit (not= unit code))
      (conj [nil (codec/quantity unit value)])
      (and system code)
      (conj [nil (codec/quantity (str system "|" code) value)]))))

(defmethod index-entries :fhir/Age
  [_ quantity]
  (index-quantity-entries quantity))

(defmethod index-entries :fhir/Count
  [_ quantity]
  (index-quantity-entries quantity))

(defmethod index-entries :fhir/Distance
  [_ quantity]
  (index-quantity-entries quantity))

(defmethod index-entries :fhir/Duration
  [_ quantity]
  (index-quantity-entries quantity))

(defmethod index-entries :fhir/Quantity
  [_ quantity]
  (index-quantity-entries quantity))

(defmethod index-entries :default
  [url value]
  (log/warn (u/format-skip-indexing-msg value url "quantity")))

(defn- value-range
  "Returns the range of the values matching `compiled-value`.

  The `prefix-length` is the length of the prefix of the value of
  `compiled-value` that all matching values have to have."
  {:arglists '([prefix-length compiled-value])}
  [prefix-length {:keys [op lower-bound exact-value upper-bound]}]
  (case op
    :eq {:start lower-bound :end (vs/successor upper-bound)}
    :gt {:start (vs/after exact-value)
         :end (vs/prefix-end (bs/subs exact-value 0 prefix-length))}
    :ge {:start exact-value
         :end (vs/prefix-end (bs/subs exact-value 0 prefix-length))}
    :lt {:start (bs/subs exact-value 0 prefix-length) :end exact-value}
    :le {:start (bs/subs exact-value 0 prefix-length)
         :end (vs/successor exact-value)}))

(defn value-ranges
  "Returns the ranges of the values matching one of `compiled-values`.

  The `prefix-length` is the length of the prefix of the value of each compiled
  value that all values matching it have to have."
  [prefix-length compiled-values]
  (mapv (partial value-range prefix-length) compiled-values))

(defn index-handles
  "Returns a reducible collection of index handles of values matching one of
  `compiled-values` starting at `start-id` (optional).

  The `prefix-length` is the length of the prefix of the value of each compiled
  value that all values matching it have to have."
  ([db c-hash tid prefix-length compiled-values]
   (vs/index-handles db c-hash tid (value-ranges prefix-length compiled-values)))
  ([db c-hash tid prefix-length compiled-values start-id]
   (vs/index-handles db c-hash tid (value-ranges prefix-length compiled-values)
                     start-id)))

(defn- encoded-value
  "Returns the encoded value of `compiled-value`, its lower bound for `:eq`."
  [{:keys [op] :as compiled-value}]
  (compiled-value (if (identical? :eq op) :lower-bound :exact-value)))

(defn matcher
  "Returns a transducer filtering resource handles having a value matching one
  of `compiled-values`."
  [{:keys [snapshot]} c-hash prefix-length compiled-values]
  (r-sp-v/range-filter
   snapshot
   (r-sp-v/resource-handle-search-param-value-encoder c-hash)
   (fn [resource-handle]
     (+ (r-sp-v/key-size (:id resource-handle)) (long prefix-length)))
   (value-ranges prefix-length compiled-values)))

(defn single-version-id-matcher
  "Returns a transducer filtering single-version-ids having a value matching
  one of `compiled-values`."
  [{:keys [snapshot]} tid c-hash prefix-length compiled-values]
  (r-sp-v/range-filter
   snapshot
   (r-sp-v/single-version-id-search-param-value-encoder tid c-hash)
   (fn [single-version-id]
     (+ (r-sp-v/key-size (svi/id single-version-id)) (long prefix-length)))
   (value-ranges prefix-length compiled-values)))

(defn- unit-prefix
  "Returns the prefix of the encoded value of `compiled-value` that encodes its
  unit."
  [compiled-value]
  (bs/subs (encoded-value compiled-value) 0 codec/v-hash-size))

(defn- same-unit?
  "Returns true if all `compiled-values` have the same unit."
  [compiled-values]
  (apply = (map unit-prefix compiled-values)))

(defn- scan-single-value-tids
  "Returns the `single-value-tids` for a scan of `compiled-values`, which are
  none if the compiled values have different units.

  A value has an index entry with its unit prefix for each of no unit, its
  code, its unit and its system with code. So it can match compiled values with
  different units, one with each of its entries."
  [single-value-tids compiled-values]
  (if (same-unit? compiled-values) single-value-tids #{}))

(defrecord SearchParamQuantity [name url type base code c-hash expression
                                single-value-tids]
  p/SearchParam
  (-validate-modifier [_ modifier]
    (some->> modifier (u/modifier-anom #{"missing"} code)))

  (-compile-value [_ _ value]
    (let [[op value-and-unit] (u/separate-op value)
          [value unit] (str/split value-and-unit #"\s*\|\s*" 2)]
      (if-ok [decimal-value (system/parse-decimal value)]
        (case op
          :eq
          (u/eq-value (partial codec/quantity unit) decimal-value)
          (:gt :lt :ge :le)
          {:op op :exact-value (codec/quantity unit decimal-value)}
          (ba/unsupported (u/unsupported-prefix-msg op)))
        #(assoc % ::anom/message (u/invalid-decimal-value-msg value)))))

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
    (vs/value-scan (scan-single-value-tids single-value-tids compiled-values)
                   db c-hash tid (value-ranges codec/v-hash-size compiled-values)))

  (-index-handles [_ db tid _ compiled-values start-id]
    (vs/value-scan (scan-single-value-tids single-value-tids compiled-values)
                   db c-hash tid (value-ranges codec/v-hash-size compiled-values)
                   start-id))

  (-supports-ordered-compartment-index-handles [_ _ _]
    false)

  (-ordered-compartment-index-handles [_ _ _ _ _ _]
    (ba/unsupported))

  (-ordered-compartment-index-handles [_ _ _ _ _ _ _]
    (ba/unsupported))

  (-matcher [_ db _ values]
    (matcher db c-hash codec/v-hash-size values))

  (-single-version-id-matcher [_ db tid _ compiled-values]
    (single-version-id-matcher db tid c-hash codec/v-hash-size
                               compiled-values))

  (-postprocess-matches [_ _ _ _ _])

  (-index-values [search-param resolver resource]
    (when-ok [values (fhir-path/eval resolver expression resource)]
      (coll/eduction (p/-index-value-compiler search-param) values)))

  (-index-value-compiler [_]
    (mapcat (partial index-entries url))))

(defn- fix-expr
  "https://github.com/samply/blaze/issues/366"
  [url expression]
  (case url
    "http://hl7.org/fhir/SearchParameter/Observation-component-value-quantity"
    "Observation.component.value.ofType(Quantity)"
    "http://hl7.org/fhir/SearchParameter/Observation-combo-value-quantity"
    "(Observation.value as Quantity) | (Observation.value as SampledData) | Observation.component.value.ofType(Quantity) | Observation.component.value.ofType(SampledData)"
    expression))

(defmethod sc/search-param "quantity"
  [{:keys [single-value-tids]} {:keys [name url type base code expression]}]
  (if expression
    (when-ok [form (fhir-path/parse (fix-expr url expression))
              expression (fhir-path/compile form)]
      (->SearchParamQuantity name url type base code (codec/c-hash code)
                             expression
                             (single-value-tids form)))
    (ba/unsupported (u/missing-expression-msg url))))
