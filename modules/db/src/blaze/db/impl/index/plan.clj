(ns blaze.db.impl.index.plan
  "Query plan helper functions."
  (:require
   [blaze.anomaly :as ba]
   [blaze.db.impl.search-param :as search-param]))

(defn- estimated-scan-size
  "Returns a estimated scan size of `clause` under `tid`.

  Returns an anomaly on errors."
  {:arglists '([db tid clause])}
  [db tid [search-param modifier _ compiled-values]]
  (search-param/estimated-scan-size search-param db tid modifier compiled-values))

(defn- total-estimated-scan-size
  "Returns the sum of estimated scan sizes of all `clauses`.

  Returns an anomaly on errors."
  [db tid clauses]
  (transduce
   (comp (map (partial estimated-scan-size db tid))
         (halt-when ba/anomaly?))
   + clauses))

(defn- estimated-scan-size-key
  "Returns the key ordering `disjunction` by its total estimated scan size,
  ordering a disjunction without one after all disjunctions with one."
  [db tid disjunction]
  (let [estimated-scan-size (total-estimated-scan-size db tid disjunction)]
    (if (ba/anomaly? estimated-scan-size)
      [1 0]
      [0 estimated-scan-size])))

(defn sort-by-estimated-scan-size
  "Returns `search-clauses` sorted by ascending total estimated scan size of
  their disjunctions, so that the intersection of their index handles leads
  with the smallest one and advances every other one only to the ids all
  smaller ones share.

  Disjunctions without an estimated scan size come last. Disjunctions with the
  same estimated scan size, or without one, keep their order."
  [db tid search-clauses]
  (->> (mapv (juxt (partial estimated-scan-size-key db tid) identity)
             search-clauses)
       (sort-by first)
       (mapv second)))
