(ns blaze.db.search-param-registry-spec
  (:require
   [blaze.db.search-param :as-alias search-param]
   [blaze.db.search-param-registry :as sr]
   [blaze.db.search-param-registry.spec]
   [blaze.fhir-path :as-alias fhir-path]
   [blaze.fhir-path-spec]
   [blaze.fhir.spec]
   [clojure.spec.alpha :as s]
   [cognitect.anomalies :as anom]))

(s/fdef sr/parse
  :args (s/cat :search-param-registry :blaze.db/search-param-registry
               :type :fhir.resource/type
               :param string?)
  :ret (s/or :result (s/tuple :blaze.db/search-param (s/nilable ::search-param/modifier))
             :anomaly ::anom/anomaly))

(s/fdef sr/value-set-param-code
  :args (s/cat :search-param-registry :blaze.db/search-param-registry
               :type :fhir.resource/type
               :param string?)
  :ret (s/nilable string?))

(s/fdef sr/get
  :args (s/cat :search-param-registry :blaze.db/search-param-registry
               :code string? :type :fhir.resource/type)
  :ret (s/nilable :blaze.db/search-param))

(s/fdef sr/get-by-url
  :args (s/cat :search-param-registry :blaze.db/search-param-registry
               :url string?)
  :ret (s/nilable :blaze.db/search-param))

(s/fdef sr/all-types
  :args (s/cat :search-param-registry :blaze.db/search-param-registry)
  :ret (s/coll-of :fhir.resource/type :kind set?))

(s/fdef sr/list-by-type
  :args (s/cat :search-param-registry :blaze.db/search-param-registry
               :type :fhir.resource/type)
  :ret (s/coll-of :blaze.db/search-param :kind vector?))

(s/fdef sr/list-by-target-type
  :args (s/cat :search-param-registry :blaze.db/search-param-registry
               :target-type :fhir.resource/type)
  :ret (s/coll-of :blaze.db/search-param :kind vector?))

(s/fdef sr/linked-compartments
  :args (s/cat :search-param-registry :blaze.db/search-param-registry
               :resource :fhir/Resource)
  :ret (s/or :compartments (s/coll-of (s/tuple string? :blaze.resource/id))
             :anomaly ::anom/anomaly))

(s/fdef sr/expression-type
  :args (s/cat :expression-types (s/map-of string? keyword?)
               :form ::fhir-path/form)
  :ret (s/nilable keyword?))

(s/fdef sr/single-value-types
  :args (s/cat :single-value-paths (s/map-of ::fhir-path/form (s/coll-of string? :kind set?))
               :form ::fhir-path/form
               :multi-entry-types (s/? (s/coll-of string? :kind set?)))
  :ret (s/coll-of :fhir.resource/type :kind set?))

(s/fdef sr/compartment-resources
  :args (s/cat :search-param-registry :blaze.db/search-param-registry
               :compartment-type :fhir.resource/type
               :type (s/? :fhir.resource/type))
  :ret (s/or :all (s/coll-of (s/tuple :fhir.resource/type (s/coll-of string?)))
             :by-type (s/coll-of string?)))
