(ns blaze.terminology-service.local.value-set.vcl-spec
  (:require
   [blaze.fhir.spec.spec]
   [blaze.terminology-service.local.value-set.vcl :as vcl]
   [blaze.terminology-service.local.value-set.vcl.parser-spec]
   [clojure.spec.alpha :as s]
   [cognitect.anomalies :as anom]))

(s/fdef vcl/parse-expr
  :args (s/cat :expr (s/nilable string?))
  :ret (s/or :value-set :fhir/ValueSet :anomaly ::anom/anomaly))
