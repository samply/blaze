(ns blaze.db.impl.index.index-handle-test-util
  (:require
   [blaze.db.impl.index.index-handle :as ih]
   [blaze.db.impl.index.single-version-id :as svi]))

(defn version-ids
  "Returns a vector of the ids of all versions of `index-handles`, so that an id
  appears once for each of its versions."
  [index-handles]
  (into [] (comp (mapcat ih/to-single-version-ids) (map svi/id)) index-handles))
