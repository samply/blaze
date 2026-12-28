(ns blaze.elm.compiler.library.patient-criteria.spec
  (:require
   [blaze.db.query.spec]
   [blaze.elm.compiler :as-alias c]
   [blaze.elm.compiler.library.patient-criteria :as-alias patient-criteria]
   [blaze.elm.compiler.spec]
   [clojure.spec.alpha :as s]))

(s/def ::patient-criteria/clauses
  (s/coll-of :blaze.db.query/search-clause :kind vector?))

(s/def ::patient-criteria/leftover
  ::c/form)
