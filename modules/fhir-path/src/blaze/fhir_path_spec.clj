(ns blaze.fhir-path-spec
  (:require
   [blaze.anomaly-spec]
   [blaze.fhir-path :as fhir-path]
   [blaze.fhir-path.spec]
   [blaze.fhir.spec-spec]
   [blaze.fhir.spec.type.system-spec]
   [blaze.util-spec]
   [clojure.spec.alpha :as s]
   [cognitect.anomalies :as anom]))

(s/fdef fhir-path/eval
  :args (s/cat :resolver ::fhir-path/resolver
               :expr ::fhir-path/expression
               :value #(keyword? (:fhir/type %)))
  :ret (s/or :coll (s/coll-of some?) :anomaly ::anom/anomaly))

(s/fdef fhir-path/parse
  :args (s/cat :expr string?)
  :ret (s/or :form ::fhir-path/form :anomaly ::anom/anomaly))

(s/fdef fhir-path/compile
  :args (s/cat :form ::fhir-path/form)
  :ret (s/or :expr ::fhir-path/expression :anomaly ::anom/anomaly))

(s/fdef fhir-path/form
  :args (s/cat :expression ::fhir-path/expression)
  :ret ::fhir-path/form)

(s/fdef fhir-path/unparse
  :args (s/cat :form ::fhir-path/form)
  :ret (s/or :expr string? :anomaly ::anom/anomaly))

(s/fdef fhir-path/union-branches
  :args (s/cat :form ::fhir-path/form)
  :ret (s/coll-of ::fhir-path/form :kind vector?))

(s/fdef fhir-path/element-path
  :args (s/cat :form ::fhir-path/form)
  :ret (s/nilable ::fhir-path/form))
