(ns blaze.fhir.binary-omission-spec
  (:require
   [blaze.fhir.binary-omission :as bo]
   [clojure.spec.alpha :as s]))

(s/fdef bo/omit-large-content
  :args (s/cat :max-size nat-int? :body map? :opts (s/? map?))
  :ret map?)
