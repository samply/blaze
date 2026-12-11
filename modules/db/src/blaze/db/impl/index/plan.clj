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

(defn- attach-total-estimated-scan-size [db tid disjunction]
  (let [estimated-scan-size (total-estimated-scan-size db tid disjunction)]
    (cond-> disjunction
      (not (ba/anomaly? estimated-scan-size))
      (with-meta {:estimated-scan-size estimated-scan-size}))))

(def ^:private ^:const ^long scan-factor
  "The factor to calculate the maximum difference between the search-param/values
  combination with the smallest scan size and the largest scan size to allow.

  Clauses with scan sizes larger than the calculated threshold will be excluded
  from scanning."
  10)

(defn- scan-order-key
  "Returns the key ordering `clause` by its estimated scan size, ordering a
  clause without one after all clauses with one."
  [clause]
  (if-let [estimated-scan-size (:estimated-scan-size (meta clause))]
    [0 estimated-scan-size]
    [1 0]))

(defn- sort-by-estimated-scan-size
  "Sorts the clauses of the :small group by ascending estimated scan size, so
  that the intersection of their index handles leads with the smallest one.
  Clauses with the same estimated scan size, or without one, keep their order."
  [groups]
  (update groups :small #(vec (sort-by scan-order-key %))))

(defn group-by-estimated-scan-size
  "Returns two groups, :small and :large.

  The clauses of the :small group are sorted by ascending estimated scan size."
  [db tid search-clauses]
  (let [sized-clauses (mapv (partial attach-total-estimated-scan-size db tid)
                            search-clauses)
        estimated-sizes (->> (keep (comp :estimated-scan-size meta) sized-clauses)
                             (remove zero?)
                             (sort))]
    (sort-by-estimated-scan-size
     (if (seq estimated-sizes)
       (let [threshold (* scan-factor (first estimated-sizes))]
         (group-by
          (fn [clause]
            (let [{:keys [estimated-scan-size]} (meta clause)]
              (if (and estimated-scan-size (< estimated-scan-size threshold))
                :small
                :large)))
          sized-clauses))
       {:small sized-clauses}))))
