(ns blaze.job.parameter-spec
  (:require
   [blaze.fhir.spec]
   [blaze.job.parameter :as parameter]
   [blaze.job.parameter.spec]
   [blaze.job.util-spec]
   [clojure.spec.alpha :as s]
   [cognitect.anomalies :as anom]))

(s/fdef parameter/read-description
  :args (s/cat :name string?)
  :ret ::parameter/description)

(s/fdef parameter/value-spec
  :args (s/cat :description ::parameter/description :code ::parameter/code)
  :ret ifn?)

(s/fdef parameter/param-specs
  :args (s/cat :description ::parameter/description)
  :ret (s/map-of ::parameter/code map?))

(s/fdef parameter/job-params
  :args (s/cat :description ::parameter/description :job :fhir/Task)
  :ret (s/or :params ::parameter/params :anomaly ::anom/anomaly))

(s/fdef parameter/with-defaults
  :args (s/cat :description ::parameter/description :params ::parameter/params)
  :ret ::parameter/params)
