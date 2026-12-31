(ns blaze.jepsen.multi-patient-spec
  (:require
   [blaze.jepsen.multi-patient :as multi-patient]
   [blaze.jepsen.util-spec]
   [clojure.spec.alpha :as s]))

(s/def ::mop
  (s/tuple #{:r :w} nat-int? (s/nilable nat-int?)))

(s/def ::mops
  (s/coll-of ::mop :kind vector? :min-count 1))

(s/fdef multi-patient/write!
  :args (s/cat :context map? :id-prefix string? :mops ::mops)
  :ret map?)

(s/fdef multi-patient/read-bundle
  :args (s/cat :context map? :bundle-type #{"transaction" "batch"}
               :id-prefix string? :mops ::mops)
  :ret map?)

(s/fdef multi-patient/read-search
  :args (s/cat :context map? :query-params map? :id-prefix string? :mops ::mops)
  :ret map?)
