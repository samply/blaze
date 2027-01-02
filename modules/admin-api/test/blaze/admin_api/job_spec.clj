(ns blaze.admin-api.job-spec
  (:require
   [blaze.admin-api.job :as job]
   [blaze.fhir.spec]
   [blaze.job.parameter-spec]
   [blaze.job.util-spec]
   [clojure.spec.alpha :as s]
   [cognitect.anomalies :as anom]))

(s/fdef job/check
  :args (s/cat :resource (s/nilable :fhir/Resource))
  :ret (s/or :job :fhir/Task :anomaly ::anom/anomaly))
