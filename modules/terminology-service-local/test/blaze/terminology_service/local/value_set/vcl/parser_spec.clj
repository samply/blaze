(ns blaze.terminology-service.local.value-set.vcl.parser-spec
  (:require
   [blaze.fhir.spec.spec]
   [blaze.terminology-service.local.value-set.vcl.parser :as parser]
   [clojure.spec.alpha :as s]
   [cognitect.anomalies :as anom]))

(s/fdef parser/parse
  :args (s/cat :expr (s/nilable string?))
  :ret (s/or :value-set :fhir/ValueSet :anomaly ::anom/anomaly))
