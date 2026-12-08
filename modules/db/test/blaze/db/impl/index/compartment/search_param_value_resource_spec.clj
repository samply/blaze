(ns blaze.db.impl.index.compartment.search-param-value-resource-spec
  (:require
   [blaze.byte-buffer-spec]
   [blaze.byte-string :refer [byte-string?]]
   [blaze.byte-string-spec]
   [blaze.coll.core-spec]
   [blaze.coll.spec :as cs]
   [blaze.db.impl.codec-spec]
   [blaze.db.impl.index :as-alias index]
   [blaze.db.impl.index.compartment.search-param-value-resource :as c-sp-vr]
   [blaze.db.impl.index.index-handle.spec]
   [blaze.db.impl.index.prescan-spec]
   [blaze.db.impl.iterators-spec]
   [blaze.db.impl.search-param.spec]
   [blaze.db.kv.spec]
   [blaze.fhir.hash.spec]
   [clojure.spec.alpha :as s]))

(s/fdef c-sp-vr/index-handles
  :args (s/cat :snapshot :blaze.db.kv/snapshot
               :compartment :blaze.db/compartment
               :c-hash :blaze.db/c-hash
               :tid :blaze.db/tid
               :value byte-string?
               :start (s/? (s/cat :start-id :blaze.resource/id
                                  :start-hash :blaze.resource/hash)))
  :ret (cs/coll-of ::index/handle))

(s/fdef c-sp-vr/present-values
  :args (s/cat :snapshot :blaze.db.kv/snapshot
               :compartment :blaze.db/compartment
               :c-hash :blaze.db/c-hash
               :tid :blaze.db/tid
               :values (s/coll-of byte-string? :distinct true)
               :start-id (s/? :blaze.resource/id))
  :ret (s/coll-of byte-string? :kind vector?))

(s/fdef c-sp-vr/index-entry
  :args (s/cat :compartment :blaze.db/compartment
               :c-hash :blaze.db/c-hash
               :tid :blaze.db/tid
               :value byte-string?
               :id :blaze.resource/id
               :hash :blaze.resource/hash)
  :ret :blaze.db.kv/put-entry)
