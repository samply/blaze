(ns blaze.db.impl.index.resource-search-param-value-spec
  (:require
   [blaze.byte-buffer-spec]
   [blaze.byte-string :as bs :refer [byte-string?]]
   [blaze.byte-string-spec]
   [blaze.db.impl.index.resource-search-param-value :as r-sp-v]
   [blaze.db.impl.index.spec]
   [blaze.db.impl.search-param.value-scan :as-alias vs]
   [blaze.db.impl.search-param.value-scan.spec]
   [blaze.db.kv.spec]
   [blaze.fhir.hash-spec]
   [clojure.spec.alpha :as s]))

(s/fdef r-sp-v/first-value-filter
  :args (s/and (s/cat :snapshot :blaze.db.kv/snapshot
                      :tid :blaze.db/tid
                      :c-hash :blaze.db/c-hash
                      :prefix-length (s/? nat-int?)
                      :start-value byte-string?
                      :matches? ifn?)
               (fn [{:keys [prefix-length start-value]}]
                 (<= (or prefix-length 0) (bs/size start-value))))
  :ret fn?)

(s/fdef r-sp-v/range-filter
  :args (s/cat :snapshot :blaze.db.kv/snapshot
               :encode fn?
               :prefix-length fn?
               :ranges (s/coll-of ::vs/range :min-count 1))
  :ret fn?)

(s/fdef r-sp-v/value-prefix-filter
  :args (s/cat :snapshot :blaze.db.kv/snapshot
               :c-hash :blaze.db/c-hash
               :value-prefixes (s/coll-of byte-string? :min-count 1))
  :ret fn?)

(s/fdef r-sp-v/single-version-id-value-prefix-filter
  :args (s/cat :snapshot :blaze.db.kv/snapshot
               :tid :blaze.db/tid
               :c-hash :blaze.db/c-hash
               :value-prefixes (s/coll-of byte-string? :min-count 1))
  :ret fn?)

(s/fdef r-sp-v/value-equals-filter
  :args (s/cat :snapshot :blaze.db.kv/snapshot
               :c-hash :blaze.db/c-hash
               :values :blaze.db.impl.index/non-empty-sorted-values)
  :ret fn?)

(s/fdef r-sp-v/single-version-id-value-equals-filter
  :args (s/cat :snapshot :blaze.db.kv/snapshot
               :tid :blaze.db/tid
               :c-hash :blaze.db/c-hash
               :values :blaze.db.impl.index/non-empty-sorted-values)
  :ret fn?)

(s/fdef r-sp-v/index-entry
  :args (s/cat :tid :blaze.db/tid
               :id :blaze.resource/id
               :hash :blaze.resource/hash
               :c-hash :blaze.db/c-hash
               :value byte-string?)
  :ret :blaze.db.kv/put-entry)

(s/fdef r-sp-v/prefix-keys
  :args (s/and (s/cat :snapshot :blaze.db.kv/snapshot
                      :tid :blaze.db/tid
                      :id :blaze.resource/id
                      :hash-prefix int?
                      :c-hash :blaze.db/c-hash
                      :start-value (s/? (s/cat :prefix-length nat-int?
                                               :value byte-string?)))
               (fn [{{:keys [prefix-length value] :as start-value} :start-value}]
                 (or (nil? start-value) (<= prefix-length (bs/size value))))))

(s/fdef r-sp-v/key-prefix
  :args (s/cat :tid :blaze.db/tid
               :id :blaze.resource/id
               :hash-prefix int?
               :c-hash :blaze.db/c-hash
               :value byte-string?)
  :ret bytes?)
