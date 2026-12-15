(ns blaze.db.impl.query.compartment-spec
  (:require
   [blaze.db.impl.codec.spec]
   [blaze.db.impl.index-spec]
   [blaze.db.impl.query.compartment :as qc]
   [blaze.db.index.query :as-alias query]
   [blaze.db.search-param-registry.spec]
   [clojure.spec.alpha :as s])
  (:import
   [blaze.db.impl.query.compartment
    CompartmentListQuery CompartmentQuery CompartmentSeekQuery]))

(s/fdef qc/->CompartmentListQuery
  :args (s/cat :code string? :c-tid :blaze.db/tid :search-params (s/coll-of :blaze.db/search-param :kind vector? :min-count 1)
               :tid :blaze.db/tid)
  :ret #(instance? CompartmentListQuery %))

(s/fdef qc/->CompartmentSeekQuery
  :args (s/cat :code string? :c-tid :blaze.db/tid :search-params (s/coll-of :blaze.db/search-param :kind vector? :min-count 1)
               :tid :blaze.db/tid :other-clauses ::query/search-clauses)
  :ret #(instance? CompartmentSeekQuery %))

(s/fdef qc/->CompartmentQuery
  :args (s/cat :c-hash :blaze.db/c-hash :tid :blaze.db/tid
               :scan-clauses ::query/search-clauses
               :other-clauses (s/nilable (s/coll-of ::query/disjunction :kind vector?)))
  :ret #(instance? CompartmentQuery %))
