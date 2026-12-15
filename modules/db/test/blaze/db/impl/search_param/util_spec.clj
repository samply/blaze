(ns blaze.db.impl.search-param.util-spec
  (:require
   [blaze.byte-string :refer [byte-string?]]
   [blaze.byte-string-spec]
   [blaze.coll.spec :as cs]
   [blaze.db.impl.codec.spec]
   [blaze.db.impl.cursor :as-alias cursor]
   [blaze.db.impl.cursor-spec]
   [blaze.db.impl.db.spec]
   [blaze.db.impl.index :as-alias index]
   [blaze.db.impl.index.index-handle.spec]
   [blaze.db.impl.index.resource-search-param-value-spec]
   [blaze.db.impl.index.spec]
   [blaze.db.impl.iterators-spec]
   [blaze.db.impl.search-param.util :as u]
   [blaze.db.kv.spec]
   [blaze.db.search-param-registry.spec]
   [blaze.db.spec]
   [blaze.fhir-path :as-alias fhir-path]
   [blaze.fhir-path-spec]
   [clojure.spec.alpha :as s]
   [cognitect.anomalies :as anom]))

(s/fdef u/compile-expression
  :args (s/cat :expression string?)
  :ret (s/or :expression ::fhir-path/expression :anomaly ::anom/anomaly))

(s/fdef u/compile-id
  :args (s/cat :id string?)
  :ret (s/or :value :blaze.resource/id :anomaly ::anom/anomaly))

(s/fdef u/sort-values
  :args (s/cat :values (s/coll-of byte-string? :distinct true))
  :ret :blaze.db.impl.index/sorted-values)

(s/fdef u/separate-op
  :args (s/cat :value string?)
  :ret (s/tuple keyword? string?))

(s/fdef u/by-id-grouper
  :args (s/cat :rf ifn?)
  :ret ifn?)

(s/fdef u/distinct-by-id
  :args (s/cat :rf ifn?)
  :ret ifn?)

(s/fdef u/distinct
  :args (s/cat :expected-size (s/? nat-int?))
  :ret ifn?)

(s/fdef u/compile-sorted-distinct-values
  :args (s/cat :search-param :blaze.db/search-param
               :modifier (s/nilable string?)
               :values (s/coll-of some?))
  :ret (s/or :compiled-values :blaze.db.impl.index/sorted-values
             :anomaly ::anom/anomaly))

(s/fdef u/compile-distinct-values
  :args (s/cat :search-param :blaze.db/search-param
               :modifier (s/nilable string?)
               :values (s/coll-of some?))
  :ret (s/or :compiled-values vector? :anomaly ::anom/anomaly))

(s/fdef u/per-value-index-handles
  :args (s/alt :without-start-id (s/cat :index-handles ifn?
                                        :compiled-values (s/coll-of some? :min-count 1))
               :with-start-id (s/cat :db :blaze.db.impl/db
                                     :tid :blaze.db/tid
                                     :index-handles ifn?
                                     :compiled-values (s/coll-of some? :min-count 1)
                                     :start-id :blaze.resource/id))
  :ret (cs/coll-of ::index/handle))

(s/fdef u/present-values-union-index-handles
  :args (s/cat :present-values ifn? :index-handles ifn?)
  :ret ::cursor/coll)

(s/fdef u/union-index-handles
  :args (s/cat :index-handles (s/coll-of ::cursor/coll))
  :ret ::cursor/coll)

(s/fdef u/intersection-index-handles
  :args (s/cat :index-handles (s/coll-of ::cursor/coll))
  :ret ::cursor/coll)

(s/fdef u/reference-resource-handle-mapper
  :args (s/cat :db :blaze.db.impl/db))

(s/fdef u/eq-value
  :args (s/cat :f ifn? :decimal-value decimal?)
  :ret map?)

(s/fdef u/soundex
  :args (s/cat :s string?)
  :ret (s/nilable string?))

(s/fdef u/canonical-parts
  :args (s/cat :canonical string?)
  :ret (s/tuple string? (s/coll-of string?)))

(s/fdef u/unsupported-modifier-anom
  :args (s/cat :code string? :modifier string?)
  :ret ::anom/anomaly)

(s/fdef u/unknown-modifier-anom
  :args (s/cat :code string? :modifier string?)
  :ret ::anom/anomaly)

(s/fdef u/modifier-anom
  :args (s/cat :known? ifn? :code string? :modifier string?)
  :ret ::anom/anomaly)
