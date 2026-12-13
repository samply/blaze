(ns blaze.fhir.binary-omission-spec
  (:require
   [blaze.fhir.binary-omission :as bo]
   [blaze.fhir.spec]
   [clojure.spec.alpha :as s]))

(s/fdef bo/omit-large-content
  :args (s/cat :max-size nat-int? :resource :fhir/Resource)
  :ret :fhir/Resource)
