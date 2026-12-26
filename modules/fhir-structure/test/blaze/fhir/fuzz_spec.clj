(ns blaze.fhir.fuzz-spec
  (:require
   [blaze.fhir.fuzz :as fuzz]
   [clojure.spec.alpha :as s]))

(s/fdef fuzz/json-target
  :args (s/cat)
  :ret fn?)
