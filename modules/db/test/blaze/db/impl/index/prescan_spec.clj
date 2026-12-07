(ns blaze.db.impl.index.prescan-spec
  (:require
   [blaze.byte-string :refer [byte-string?]]
   [blaze.byte-string-spec]
   [blaze.db.impl.codec-spec]
   [blaze.db.impl.index.prescan :as prescan]
   [blaze.db.kv.spec]
   [blaze.fhir.hash.spec]
   [clojure.spec.alpha :as s]))

(s/fdef prescan/present-values
  :args (s/cat :snapshot :blaze.db.kv/snapshot
               :column-family simple-keyword?
               :prefix byte-string?
               :values (s/coll-of byte-string? :distinct true)
               :start-id (s/? :blaze.resource/id))
  :ret (s/coll-of byte-string? :kind vector?))
