(ns blaze.interaction.util-spec
  (:require
   [blaze.db.spec]
   [blaze.db.tx-log.spec]
   [blaze.fhir.spec.spec]
   [blaze.http.spec]
   [blaze.interaction.util :as iu]
   [blaze.spec]
   [blaze.util-spec]
   [clojure.spec.alpha :as s]
   [cognitect.anomalies :as anom]))

(s/fdef iu/etag->t
  :args (s/cat :etag string?)
  :ret (s/nilable :blaze.db/t))

(s/fdef iu/conditional-clauses
  :args (s/cat :query-string (s/nilable string?))
  :ret (s/nilable :blaze.db.query/search-clauses))

(s/fdef iu/vid->t
  :args (s/cat :vid string?)
  :ret (s/nilable :blaze.db/t))

(s/fdef iu/update-tx-op
  :args (s/cat :db :blaze.db/db :resource :fhir/Resource
               :if-match (s/nilable string?)
               :if-none-match (s/nilable string?))
  :ret (s/or :tx-op :blaze.db/tx-op :anomaly ::anom/anomaly))

(s/fdef iu/strip-meta
  :args (s/cat :resource :fhir/Resource)
  :ret :fhir/Resource)

(s/fdef iu/keep?
  :args (s/cat :tx-op (s/nilable :blaze.db/tx-op))
  :ret boolean?)

(s/fdef iu/summary-mode
  :args (s/cat :modes (s/coll-of string? :kind set?)
               :handling (s/nilable :blaze.preference/handling)
               :query-params (s/nilable map?))
  :ret (s/or :mode (s/nilable string?) :anomaly ::anom/anomaly))

(s/fdef iu/read-response
  :args (s/cat :handling (s/nilable :blaze.preference/handling) :resource map?)
  :ret map?)

(s/fdef iu/read-variant
  :args (s/cat :handling (s/nilable :blaze.preference/handling) :query-params (s/nilable map?))
  :ret (s/or :variant :blaze.resource/variant :anomaly ::anom/anomaly))
