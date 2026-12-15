(ns blaze.db.impl.search-param.composite
  (:require
   [blaze.anomaly :as ba :refer [if-ok when-ok]]
   [blaze.db.impl.codec :as codec]
   [blaze.db.impl.search-param.composite.token-quantity :as tq]
   [blaze.db.impl.search-param.composite.token-token :as tt]
   [blaze.db.impl.search-param.core :as sc]
   [blaze.db.impl.search-param.util :as u]
   [cognitect.anomalies :as anom]
   [taoensso.timbre :as log]))

(set! *warn-on-reflection* true)

(defn- resolve-search-param [index {url :definition :as component}]
  (if-let [search-param (get index url)]
    (assoc component :search-param search-param)
    {::anom/category ::anom/not-found
     :url url}))

(defn- resolve-search-params [index components]
  (transduce
   (comp (map (partial resolve-search-param index))
         (halt-when ba/anomaly?))
   conj
   components))

(defn- compile-expression [{:keys [expression] :as component}]
  (if-ok [expr (u/compile-expression expression)]
    (assoc component :expression expr)
    #(assoc % :expression expression)))

(defn- compile-expressions [components]
  (transduce
   (comp (map compile-expression)
         (halt-when ba/anomaly?))
   conj
   components))

(defn- supported? [[c1 c2 & more]]
  (when-not (seq more)
    (and (= "token" (:type (:search-param c1)))
         (#{"token" "quantity"} (:type (:search-param c2))))))

(defn- prepare-components [index components]
  (when-ok [components (resolve-search-params index components)]
    (if (supported? components)
      (compile-expressions components)
      {::anom/category ::anom/unsupported})))

(defmulti ^:private composite-search-param
  "Creates the composite search param of `search-param` with the compiled
  `main-expression` and the components `c1` and `c2`.

  Dispatches on the type of the search param of the second component `c2`,
  because the first component is always of type token."
  {:arglists '([search-param main-expression c1 c2])}
  (fn [_ _ _ c2] (:type (:search-param c2))))

(defmethod composite-search-param "token"
  [{:keys [name url type base code]} main-expression c1 c2]
  (tt/->SearchParamCompositeTokenToken name url type base code
                                       (codec/c-hash code)
                                       main-expression c1 c2))

(defmethod composite-search-param "quantity"
  [{:keys [name url type base code]} main-expression c1 c2]
  (tq/->SearchParamCompositeTokenQuantity name url type base code
                                          (codec/c-hash code)
                                          main-expression c1 c2))

(defn- create-search-param
  [index {main-expression :expression components :component :as search-param}]
  (when-ok [components (prepare-components index components)]
    (when-ok [main-expression (u/compile-expression main-expression)]
      (let [[c1 c2] components]
        (composite-search-param search-param main-expression c1 c2)))))

(defn- handle-anomaly [{:keys [url type]} anomaly]
  (log/warn (format "Skip creating search parameter `%s` of type `%s` because it is not implemented." url type))
  (assoc anomaly ::anom/category ::anom/unsupported))

(defmethod sc/search-param "composite"
  [{:keys [index]} search-param]
  (-> (create-search-param index search-param)
      (ba/exceptionally #(handle-anomaly search-param %))))
