(ns blaze.fhir-path.spec
  (:require
   [blaze.fhir-path :as fhir-path]
   [clojure.spec.alpha :as s]))

(s/def ::fhir-path/expression
  #(satisfies? fhir-path/Expression %))

(s/def ::fhir-path/resolver
  #(satisfies? fhir-path/Resolver %))

(s/def ::fhir-path/form
  (s/or :name symbol? :member keyword? :list seq? :literal vector?))
