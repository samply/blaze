(ns blaze.db.impl.search-param.value-scan-spec
  (:require
   [blaze.byte-string :refer [byte-string?]]
   [blaze.byte-string-spec]
   [blaze.coll.spec :as cs]
   [blaze.db.impl.db.spec]
   [blaze.db.impl.index :as-alias index]
   [blaze.db.impl.index.index-handle.spec]
   [blaze.db.impl.index.resource-search-param-value-spec]
   [blaze.db.impl.index.search-param-value-resource-spec]
   [blaze.db.impl.search-param.util-spec]
   [blaze.db.impl.search-param.value-scan :as vs]
   [blaze.db.impl.search-param.value-scan.spec]
   [blaze.db.spec]
   [clojure.spec.alpha :as s]))

(s/fdef vs/successor
  :args (s/cat :value byte-string?)
  :ret byte-string?)

(s/fdef vs/after
  :args (s/cat :value byte-string?)
  :ret byte-string?)

(s/fdef vs/prefix-end
  :args (s/cat :prefix byte-string?)
  :ret (s/nilable byte-string?))

(s/fdef vs/index-handles
  :args (s/cat :db :blaze.db.impl/db
               :c-hash :blaze.db/c-hash
               :tid :blaze.db/tid
               :ranges (s/coll-of ::vs/range :min-count 1)
               :start-id (s/? :blaze.resource/id))
  :ret (cs/coll-of ::index/handle))

(s/fdef vs/value-scan
  :args (s/cat :single-value-tids (s/coll-of :blaze.db/tid :kind set?)
               :db :blaze.db.impl/db
               :c-hash :blaze.db/c-hash
               :tid :blaze.db/tid
               :ranges (s/coll-of ::vs/range :min-count 1)
               :start-id (s/? :blaze.resource/id))
  :ret (cs/coll-of ::index/handle))

(s/fdef vs/single-value-index-handles
  :args (s/cat :db :blaze.db.impl/db
               :c-hash :blaze.db/c-hash
               :tid :blaze.db/tid
               :ranges (s/coll-of ::vs/range :min-count 1)
               :start-id (s/? :blaze.resource/id))
  :ret (cs/coll-of ::index/handle))
