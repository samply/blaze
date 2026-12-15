(ns blaze.db.impl.query.compartment
  (:refer-clojure :exclude [str])
  (:require
   [blaze.db.impl.codec :as codec]
   [blaze.db.impl.index :as index]
   [blaze.db.impl.protocols :as p]
   [blaze.db.impl.query.util :as qu]
   [blaze.util :refer [str]]))

(defn- build-compartment-clauses
  "Returns the search clauses restricting resources to the compartment of
  `code` and `comp-id`, a disjunction of the reference `search-params`.

  The compiled value of the literal reference `<code>/<comp-id>` is built
  from `c-tid`, the tid of `code`, and `comp-id` directly. It's the same for
  all `search-params`."
  [code c-tid search-params comp-id]
  (let [values [(str code "/" comp-id)]
        compiled-values [(codec/tid-id c-tid comp-id)]]
    [(mapv #(vector % nil values compiled-values) search-params)]))

(defn- plan-clauses
  "Returns the compartment clauses of query plans, which are made without a
  compartment id, using `0` as placeholder."
  [code c-tid search-params]
  (build-compartment-clauses code c-tid search-params "0"))

(defrecord CompartmentListQuery [code c-tid search-params tid]
  p/CompartmentQuery
  (-execute-compartment [_ db comp-id]
    (index/ordered-resource-handles
     db tid (build-compartment-clauses code c-tid search-params comp-id) nil))
  (-execute-compartment [_ db comp-id start-id]
    (index/ordered-resource-handles
     db tid (build-compartment-clauses code c-tid search-params comp-id) nil
     start-id))

  p/Query
  (-query-clauses [_])
  (-query-plan [_ db]
    (index/type-query-plan
     db tid {:search-clauses (plan-clauses code c-tid search-params)}))
  (-query-match-extension-fn [_]))

(defn- seek-clauses [code c-tid search-params comp-id other-clauses]
  {:search-clauses
   (into (build-compartment-clauses code c-tid search-params comp-id)
         other-clauses)})

(defrecord CompartmentSeekQuery [code c-tid search-params tid other-clauses]
  p/CompartmentQuery
  (-execute-compartment [_ db comp-id]
    (index/type-query
     db tid (seek-clauses code c-tid search-params comp-id other-clauses)))
  (-execute-compartment [_ db comp-id start-id]
    (index/type-query
     db tid (seek-clauses code c-tid search-params comp-id other-clauses)
     start-id))

  p/Query
  (-query-clauses [_]
    (qu/decode-clauses {:search-clauses other-clauses}))
  (-query-plan [_ db]
    (index/type-query-plan
     db tid {:search-clauses (into (plan-clauses code c-tid search-params)
                                   other-clauses)}))
  (-query-match-extension-fn [_]
    (qu/match-extension-fn other-clauses)))

(defrecord CompartmentQuery [c-hash tid scan-clauses other-clauses]
  p/CompartmentQuery
  (-execute-compartment [_ db comp-id]
    (index/compartment-query db [c-hash comp-id] tid scan-clauses other-clauses))
  (-execute-compartment [_ db comp-id start-id]
    (index/compartment-query db [c-hash comp-id] tid scan-clauses other-clauses
                             start-id))

  p/Query
  (-query-clauses [_]
    (qu/decode-clauses {:search-clauses (into scan-clauses other-clauses)}))
  (-query-plan [_ _]
    (index/compartment-query-plan scan-clauses other-clauses))
  (-query-match-extension-fn [_]
    (qu/match-extension-fn (into scan-clauses other-clauses))))
