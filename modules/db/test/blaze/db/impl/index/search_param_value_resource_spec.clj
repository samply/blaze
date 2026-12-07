(ns blaze.db.impl.index.search-param-value-resource-spec
  (:require
   [blaze.byte-buffer-spec]
   [blaze.byte-string :as bs :refer [byte-string?]]
   [blaze.byte-string-spec]
   [blaze.coll.core-spec]
   [blaze.coll.spec :as cs]
   [blaze.db.impl.codec-spec]
   [blaze.db.impl.index :as-alias index]
   [blaze.db.impl.index.index-handle.spec]
   [blaze.db.impl.index.prescan-spec]
   [blaze.db.impl.index.search-param-value-resource :as sp-vr]
   [blaze.db.impl.iterators-spec]
   [blaze.db.kv.spec]
   [blaze.fhir.hash.spec]
   [clojure.spec.alpha :as s]
   [cognitect.anomalies :as anom])
  (:import
   [blaze.db.impl.index SingleVersionId]))

(defn- single-version-id? [x]
  (instance? SingleVersionId x))

(s/fdef sp-vr/by-id-grouper
  :args (s/cat :rf ifn?)
  :ret ifn?)

(s/fdef sp-vr/index-handles
  :args (s/and (s/cat :snapshot :blaze.db.kv/snapshot
                      :c-hash :blaze.db/c-hash
                      :tid :blaze.db/tid
                      :prefix-length nat-int?
                      :start-value byte-string?)
               (fn [{:keys [prefix-length start-value]}]
                 (<= prefix-length (bs/size start-value))))
  :ret (cs/coll-of ::index/handle))

(s/fdef sp-vr/index-handles-full-value
  :args (s/cat :snapshot :blaze.db.kv/snapshot
               :c-hash :blaze.db/c-hash
               :tid :blaze.db/tid
               :value byte-string?
               :start (s/? (s/cat :start-id :blaze.resource/id
                                  :start-hash :blaze.resource/hash)))
  :ret (cs/coll-of ::index/handle))

(s/fdef sp-vr/present-values
  :args (s/cat :snapshot :blaze.db.kv/snapshot
               :c-hash :blaze.db/c-hash
               :tid :blaze.db/tid
               :values (s/coll-of byte-string? :distinct true)
               :start-id (s/? :blaze.resource/id))
  :ret (s/coll-of byte-string? :kind vector?))

(s/fdef sp-vr/without-hash-prefix
  :args (s/cat :key byte-string?)
  :ret byte-string?)

(s/fdef sp-vr/all-keys
  :args (s/cat :snapshot :blaze.db.kv/snapshot
               :c-hash :blaze.db/c-hash
               :tid :blaze.db/tid
               :start (s/? (s/cat :start-value byte-string?
                                  :start-id :blaze.resource/id
                                  :start-hash :blaze.resource/hash)))
  :ret (cs/coll-of (s/tuple byte-string? single-version-id?)))

(s/fdef sp-vr/all-keys-prev
  :args (s/cat :snapshot :blaze.db.kv/snapshot
               :c-hash :blaze.db/c-hash
               :tid :blaze.db/tid)
  :ret (cs/coll-of (s/tuple byte-string? single-version-id?)))

(s/fdef sp-vr/index-entry
  :args (s/cat :c-hash :blaze.db/c-hash
               :tid :blaze.db/tid
               :value byte-string?
               :id :blaze.resource/id
               :hash :blaze.resource/hash)
  :ret :blaze.db.kv/put-entry)

(s/fdef sp-vr/estimated-scan-size
  :args (s/cat :kv-store :blaze.db/kv-store
               :c-hash :blaze.db/c-hash
               :tid :blaze.db/tid
               :value byte-string?)
  :ret (s/or :estimate-storage-size nat-int? :anomaly ::anom/anomaly))
