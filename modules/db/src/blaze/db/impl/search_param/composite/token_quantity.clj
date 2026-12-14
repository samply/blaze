(ns blaze.db.impl.search-param.composite.token-quantity
  (:require
   [blaze.anomaly :as ba :refer [when-ok]]
   [blaze.byte-string :as bs]
   [blaze.coll.core :as coll]
   [blaze.db.impl.codec :as codec]
   [blaze.db.impl.protocols :as p]
   [blaze.db.impl.search-param.composite.common :as cc]
   [blaze.db.impl.search-param.quantity :as spq]
   [blaze.db.impl.search-param.util :as u]
   [blaze.fhir-path :as fhir-path]))

(set! *warn-on-reflection* true)

(defn- prefix-with* [quantity-value token-value]
  (bs/concat token-value quantity-value))

(defn- prefix-with [{:keys [op] :as quantity-value} token-value]
  (if (identical? :eq op)
    (-> (update quantity-value :lower-bound prefix-with* token-value)
        (update :upper-bound prefix-with* token-value))
    (update quantity-value :exact-value prefix-with* token-value)))

(def ^:private ^:const ^long prefix-length
  "Length of the prefix while scanning over indices consists of the token and
  the unit of the quantity."
  (* 2 codec/v-hash-size))

(defrecord SearchParamCompositeTokenQuantity [name url type base code c-hash main-expression c1 c2]
  p/SearchParam
  (-validate-modifier [_ modifier]
    (some->> modifier (u/unknown-modifier-anom code)))

  (-compile-value [_ _ value]
    (when-ok [[v1 v2] (cc/split-value value)
              cv1 (cc/compile-component-value c1 v1)
              cv2 (cc/compile-component-value c2 v2)]
      (prefix-with cv2 cv1)))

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
    (spq/index-handles db c-hash tid prefix-length compiled-values))

  (-index-handles [_ db tid _ compiled-values start-id]
    (spq/index-handles db c-hash tid prefix-length compiled-values start-id))

  (-supports-ordered-compartment-index-handles [_ _ _]
    false)

  (-ordered-compartment-index-handles [_ _ _ _ _ _]
    (ba/unsupported))

  (-ordered-compartment-index-handles [_ _ _ _ _ _ _]
    (ba/unsupported))

  (-matcher [_ db _ compiled-values]
    (spq/matcher db c-hash prefix-length compiled-values))

  (-single-version-id-matcher [_ db tid _ compiled-values]
    (spq/single-version-id-matcher db tid c-hash prefix-length
                                   compiled-values))

  (-postprocess-matches [_ _ _ _ _])

  (-index-values [_ resolver resource]
    (when-ok [values (fhir-path/eval resolver main-expression resource)]
      (coll/eduction (cc/index-values resolver c1 c2) values))))
