(ns blaze.db.impl.search-param.quantity-spec
  (:require
   [blaze.coll.spec :as cs]
   [blaze.db.impl.db.spec]
   [blaze.db.impl.index :as-alias index]
   [blaze.db.impl.index.compartment.search-param-value-resource-spec]
   [blaze.db.impl.index.index-handle.spec]
   [blaze.db.impl.index.resource-search-param-value-spec]
   [blaze.db.impl.index.search-param-value-resource-spec]
   [blaze.db.impl.search-param.quantity :as spq]
   [blaze.db.impl.search-param.quantity.spec]
   [blaze.db.impl.search-param.util-spec]
   [blaze.db.impl.search-param.value-scan :as-alias vs]
   [blaze.db.impl.search-param.value-scan-spec]
   [blaze.db.kv.spec]
   [blaze.db.spec]
   [blaze.fhir.spec.type.system-spec]
   [clojure.spec.alpha :as s]))

(s/fdef spq/value-ranges
  :args (s/cat :prefix-length nat-int?
               :compiled-values (s/coll-of ::spq/value :min-count 1))
  :ret (s/coll-of ::vs/range :kind vector?))

(s/fdef spq/index-handles
  :args (s/cat :db :blaze.db.impl/db
               :c-hash :blaze.db/c-hash
               :tid :blaze.db/tid
               :prefix-length nat-int?
               :compiled-values (s/coll-of ::spq/value :min-count 1)
               :start-id (s/? :blaze.resource/id))
  :ret (cs/coll-of ::index/handle))

(s/fdef spq/matcher
  :args (s/cat :db :blaze.db.impl/db
               :c-hash :blaze.db/c-hash
               :prefix-length nat-int?
               :compiled-values (s/coll-of ::spq/value :min-count 1))
  :ret fn?)

(s/fdef spq/single-version-id-matcher
  :args (s/cat :db :blaze.db.impl/db
               :tid :blaze.db/tid
               :c-hash :blaze.db/c-hash
               :prefix-length nat-int?
               :compiled-values (s/coll-of ::spq/value :min-count 1))
  :ret fn?)
