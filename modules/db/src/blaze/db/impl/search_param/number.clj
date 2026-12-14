(ns blaze.db.impl.search-param.number
  (:require
   [blaze.anomaly :as ba :refer [if-ok when-ok]]
   [blaze.coll.core :as coll]
   [blaze.db.impl.codec :as codec]
   [blaze.db.impl.protocols :as p]
   [blaze.db.impl.search-param.core :as sc]
   [blaze.db.impl.search-param.quantity :as spq]
   [blaze.db.impl.search-param.util :as u]
   [blaze.db.impl.search-param.value-scan :as vs]
   [blaze.fhir-path :as fhir-path]
   [blaze.fhir.spec.type.system :as system]
   [cognitect.anomalies :as anom]
   [taoensso.timbre :as log]))

(set! *warn-on-reflection* true)

(defmulti index-entries
  "Returns index entries for `value` from a resource."
  {:arglists '([url value])}
  (fn [_ value] (:fhir/type value)))

(defmethod index-entries :fhir/decimal
  [_ decimal]
  [[nil (codec/number (:value decimal))]])

(defn- encode-int [value]
  ;; TODO: we should not store the decimal form
  (codec/number (BigDecimal/valueOf ^long (:value value))))

(defmethod index-entries :fhir/integer
  [_ value]
  [[nil (encode-int value)]])

(defmethod index-entries :fhir/unsignedInt
  [_ value]
  [[nil (encode-int value)]])

(defmethod index-entries :fhir/positiveInt
  [_ value]
  [[nil (encode-int value)]])

(defmethod index-entries :default
  [url value]
  (log/warn (u/format-skip-indexing-msg value url "number")))

(defrecord SearchParamNumber [name url type base code c-hash expression
                              single-value-tids]
  p/SearchParam
  (-validate-modifier [_ modifier]
    (some->> modifier (u/modifier-anom #{"missing"} code)))

  (-compile-value [_ _ value]
    (let [[op value] (u/separate-op value)]
      (if-ok [decimal-value (system/parse-decimal value)]
        (case op
          :eq
          (u/eq-value codec/number decimal-value)
          (:gt :lt :ge :le)
          {:op op :exact-value (codec/number decimal-value)}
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
    (vs/value-scan single-value-tids db c-hash tid
                   (spq/value-ranges 0 compiled-values)))

  (-index-handles [_ db tid _ compiled-values start-id]
    (vs/value-scan single-value-tids db c-hash tid
                   (spq/value-ranges 0 compiled-values) start-id))

  (-supports-ordered-compartment-index-handles [_ _ _]
    false)

  (-ordered-compartment-index-handles [_ _ _ _ _ _]
    (ba/unsupported))

  (-ordered-compartment-index-handles [_ _ _ _ _ _ _]
    (ba/unsupported))

  (-matcher [_ db _ compiled-values]
    (spq/matcher db c-hash 0 compiled-values))

  (-single-version-id-matcher [_ db tid _ compiled-values]
    (spq/single-version-id-matcher db tid c-hash 0 compiled-values))

  (-postprocess-matches [_ _ _ _ _])

  (-index-values [search-param resolver resource]
    (when-ok [values (fhir-path/eval resolver expression resource)]
      (coll/eduction (p/-index-value-compiler search-param) values)))

  (-index-value-compiler [_]
    (mapcat (partial index-entries url))))

(defmethod sc/search-param "number"
  [{:keys [single-value-tids]} {:keys [name url type base code expression]}]
  (if expression
    (when-ok [form (fhir-path/parse expression)
              expression (fhir-path/compile form)]
      (->SearchParamNumber name url type base code (codec/c-hash code)
                           expression
                           (single-value-tids form)))
    (ba/unsupported (u/missing-expression-msg url))))
