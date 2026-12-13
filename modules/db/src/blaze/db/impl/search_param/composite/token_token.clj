(ns blaze.db.impl.search-param.composite.token-token
  (:require
   [blaze.anomaly :as ba :refer [when-ok]]
   [blaze.byte-string :as bs]
   [blaze.coll.core :as coll]
   [blaze.db.impl.index.resource-search-param-value :as r-sp-v]
   [blaze.db.impl.index.search-param-value-resource :as sp-vr]
   [blaze.db.impl.protocols :as p]
   [blaze.db.impl.search-param.composite.common :as cc]
   [blaze.db.impl.search-param.token :as spt]
   [blaze.db.impl.search-param.util :as u]
   [blaze.fhir-path :as fhir-path]))

(defrecord SearchParamCompositeTokenToken [name url type base code c-hash
                                           main-expression c1 c2]
  p/SearchParam
  (-validate-modifier [_ modifier]
    (some->> modifier (u/unknown-modifier-anom code)))

  (-compile-value [_ _ value]
    (when-ok [[v1 v2] (cc/split-value value)
              cv1 (cc/compile-component-value c1 v1)
              cv2 (cc/compile-component-value c2 v2)]
      (bs/concat cv1 cv2)))

  (-compile-values [search-param modifier values]
    (u/compile-sorted-distinct-values search-param modifier values))

  (-estimated-scan-size [_ db tid _ compiled-value]
    (sp-vr/estimated-scan-size (:kv-store db) c-hash tid compiled-value))

  (-supports-ordered-index-handles [_ _ _ _ _]
    true)

  (-ordered-index-handles [_ db tid _ compiled-values]
    (spt/ordered-index-handles
     (partial sp-vr/present-values (:snapshot db) c-hash tid)
     (partial spt/index-handles db c-hash tid)
     compiled-values))

  (-ordered-index-handles [_ db tid _ compiled-values start-id]
    (spt/ordered-index-handles
     db tid
     (partial sp-vr/present-values (:snapshot db) c-hash tid)
     (partial spt/index-handles db c-hash tid)
     compiled-values start-id))

  (-index-handles [search-param db tid modifier compiled-values]
    (p/-ordered-index-handles search-param db tid modifier compiled-values))

  (-index-handles [search-param db tid modifier compiled-values start-id]
    (p/-ordered-index-handles search-param db tid modifier compiled-values
                              start-id))

  (-supports-ordered-compartment-index-handles [_ _ _]
    false)

  (-ordered-compartment-index-handles [_ _ _ _ _ _]
    (ba/unsupported))

  (-ordered-compartment-index-handles [_ _ _ _ _ _ _]
    (ba/unsupported))

  (-matcher [_ db _ compiled-values]
    (r-sp-v/value-equals-filter (:snapshot db) c-hash compiled-values))

  (-single-version-id-matcher [_ db tid _ compiled-values]
    (r-sp-v/single-version-id-value-equals-filter
     (:snapshot db) tid c-hash compiled-values))

  (-postprocess-matches [_ _ _ _ _])

  (-index-values [_ resolver resource]
    (when-ok [values (fhir-path/eval resolver main-expression resource)]
      (coll/eduction (cc/index-values resolver c1 c2) values))))
