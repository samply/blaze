(ns blaze.db.impl.search-param.token-spec
  (:require
   [blaze.byte-string :refer [byte-string?]]
   [blaze.byte-string-spec]
   [blaze.db.impl.codec.spec]
   [blaze.db.impl.cursor :as-alias cursor]
   [blaze.db.impl.cursor-spec]
   [blaze.db.impl.db.spec]
   [blaze.db.impl.index.compartment.search-param-value-resource-spec]
   [blaze.db.impl.index.search-param-value-resource-spec]
   [blaze.db.impl.index.spec]
   [blaze.db.impl.search-param.token :as spt]
   [blaze.db.kv.spec]
   [blaze.db.spec]
   [clojure.spec.alpha :as s]))

(s/fdef spt/index-handles
  :args (s/cat :db :blaze.db.impl/db
               :c-hash :blaze.db/c-hash
               :tid :blaze.db/tid
               :compiled-value byte-string?
               :start-id (s/? :blaze.resource/id))
  :ret ::cursor/coll)

(s/fdef spt/ordered-index-handles
  :args (s/alt :without-start-id (s/cat :present-values ifn?
                                        :index-handles ifn?
                                        :compiled-values :blaze.db.impl.index/non-empty-sorted-values)
               :with-start-id (s/cat :db :blaze.db.impl/db
                                     :tid :blaze.db/tid
                                     :present-values ifn?
                                     :index-handles ifn?
                                     :compiled-values :blaze.db.impl.index/non-empty-sorted-values
                                     :start-id :blaze.resource/id))
  :ret ::cursor/coll)
