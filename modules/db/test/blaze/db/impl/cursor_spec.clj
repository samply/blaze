(ns blaze.db.impl.cursor-spec
  (:require
   [blaze.db.impl.cursor :as cursor]
   [blaze.db.impl.cursor.spec]
   [blaze.db.impl.db.spec]
   [blaze.db.spec]
   [clojure.spec.alpha :as s]))

(s/fdef cursor/coll
  :args (s/cat :factory ifn?)
  :ret ::cursor/coll)

(s/fdef cursor/cursor-coll?
  :args (s/cat :x any?)
  :ret boolean?)

(s/fdef cursor/empty-coll
  :args (s/cat)
  :ret ::cursor/coll)

(s/fdef cursor/union
  :args (s/cat :colls (s/coll-of ::cursor/coll))
  :ret ::cursor/coll)

(s/fdef cursor/intersection
  :args (s/cat :colls (s/coll-of ::cursor/coll))
  :ret ::cursor/coll)

(s/fdef cursor/value-range-coll-with-skips
  :args (s/cat :max-skips nat-int?
               :db :blaze.db.impl/db
               :tid :blaze.db/tid
               :column-family keyword?
               :prefix bytes?
               :start-id (s/? :blaze.resource/id))
  :ret ::cursor/coll)

(s/fdef cursor/value-range-coll
  :args (s/cat :db :blaze.db.impl/db
               :tid :blaze.db/tid
               :column-family keyword?
               :prefix bytes?
               :start-id (s/? :blaze.resource/id))
  :ret ::cursor/coll)

(s/fdef cursor/ids-coll
  :args (s/cat :resource-handle ifn?
               :ids (s/coll-of :blaze.resource/id)
               :start-id (s/? :blaze.resource/id))
  :ret ::cursor/coll)

(s/fdef cursor/list-item-coll
  :args (s/cat :db :blaze.db.impl/db
               :tid :blaze.db/tid
               :prefix bytes?
               :start-id (s/? :blaze.resource/id))
  :ret ::cursor/coll)

(s/fdef cursor/type-list-coll
  :args (s/cat :db :blaze.db.impl/db
               :tid :blaze.db/tid
               :xform ifn?
               :start-id (s/? :blaze.resource/id))
  :ret ::cursor/coll)
