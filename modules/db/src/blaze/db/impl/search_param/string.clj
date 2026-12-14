(ns blaze.db.impl.search-param.string
  (:require
   [blaze.anomaly :as ba :refer [when-ok]]
   [blaze.coll.core :as coll]
   [blaze.db.impl.codec :as codec]
   [blaze.db.impl.index.resource-search-param-value :as r-sp-v]
   [blaze.db.impl.protocols :as p]
   [blaze.db.impl.search-param.core :as sc]
   [blaze.db.impl.search-param.util :as u]
   [blaze.db.impl.search-param.value-scan :as vs]
   [blaze.fhir-path :as fhir-path]
   [clojure.string :as str]
   [taoensso.timbre :as log]))

(set! *warn-on-reflection* true)

(defmulti index-entries
  "Returns index entries for `value` from a resource."
  {:arglists '([normalize value])}
  (fn [_ value] (:fhir/type value)))

(defn- normalize-string [s]
  (-> (str/trim s)
      (str/replace #"[\p{Punct}]" " ")
      (str/replace #"\s+" " ")
      str/lower-case))

(defn- index-entry [normalize value]
  (when-let [s (some-> value :value normalize)]
    [nil (codec/string s)]))

(defmethod index-entries :fhir/string
  [normalize s]
  (some-> (index-entry normalize s) vector))

(defmethod index-entries :fhir/markdown
  [normalize s]
  (some-> (index-entry normalize s) vector))

(defmethod index-entries :fhir/Address
  [normalize {:keys [line city district state postalCode country]}]
  (coll/eduction
   (keep (partial index-entry normalize))
   (reduce conj line [city district state postalCode country])))

(defmethod index-entries :fhir/HumanName
  [normalize {:keys [family given]}]
  (coll/eduction
   (keep (partial index-entry normalize))
   (conj given family)))

(defmethod index-entries :default
  [url value]
  (log/warn (u/format-skip-indexing-msg value url "string")))

(def ^:private multi-entry-types
  "The types of elements whose values have several index entries."
  #{"Address" "HumanName"})

(defn- value-range
  "Returns the range of all values starting with `value`."
  [value]
  {:start value :end (vs/prefix-end value)})

(defrecord SearchParamString [name type base code c-hash expression normalize
                              single-value-tids]
  p/SearchParam
  (-validate-modifier [_ modifier]
    (some->> modifier (u/modifier-anom #{"contains" "exact" "missing" "text"} code)))

  (-compile-value [_ _ value]
    (codec/string (normalize value)))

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

  (-supports-ordered-compartment-index-handles [_ _ _]
    false)

  (-ordered-compartment-index-handles [_ _ _ _ _ _]
    (ba/unsupported))

  (-ordered-compartment-index-handles [_ _ _ _ _ _ _]
    (ba/unsupported))

  (-matcher [_ db _ compled-values]
    (r-sp-v/value-prefix-filter (:snapshot db) c-hash compled-values))

  (-single-version-id-matcher [_ db tid _ compiled-values]
    (r-sp-v/single-version-id-value-prefix-filter
     (:snapshot db) tid c-hash compiled-values))

  (-postprocess-matches [_ _ _ _ _])

  (-index-values [search-param resolver resource]
    (when-ok [values (fhir-path/eval resolver expression resource)]
      (coll/eduction (p/-index-value-compiler search-param) values)))

  (-index-value-compiler [_]
    (mapcat (partial index-entries normalize))))

(defmethod sc/search-param "string"
  [{:keys [single-value-tids]} {:keys [name url type base code expression]}]
  (if expression
    (when-ok [form (fhir-path/parse expression)
              expression (fhir-path/compile form)]
      (->SearchParamString name type base code (codec/c-hash code) expression
                           (if (str/ends-with? url "phonetic")
                             u/soundex
                             normalize-string)
                           (single-value-tids form multi-entry-types)))
    (ba/unsupported (u/missing-expression-msg url))))
