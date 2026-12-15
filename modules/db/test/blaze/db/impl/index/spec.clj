(ns blaze.db.impl.index.spec
  (:require
   [blaze.byte-string :refer [byte-string?]]
   [blaze.byte-string-spec]
   [clojure.spec.alpha :as s]))

(s/def :blaze.db.index.stats/total
  nat-int?)

(s/def :blaze.db.index.stats/num-changes
  nat-int?)

(s/def :blaze.db.index/stats
  (s/keys :req-un [:blaze.db.index.stats/total :blaze.db.index.stats/num-changes]))

(defn- strictly-ascending?
  "Returns true if each of `values` is less than the next one."
  [values]
  (every? neg? (map compare values (rest values))))

(s/def :blaze.db.impl.index/sorted-values
  (s/and (s/coll-of byte-string? :kind vector?) strictly-ascending?))

(s/def :blaze.db.impl.index/non-empty-sorted-values
  (s/and :blaze.db.impl.index/sorted-values seq))
