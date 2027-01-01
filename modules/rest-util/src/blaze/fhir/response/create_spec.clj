(ns blaze.fhir.response.create-spec
  (:require
   [blaze.db.api-spec]
   [blaze.db.spec]
   [blaze.fhir.response.create :as create]
   [blaze.handler.fhir.util-spec]
   [blaze.http.spec]
   [blaze.spec]
   [clojure.spec.alpha :as s]
   [reitit.core :as reitit]))

(s/fdef create/created?
  :args (s/cat :db :blaze.db/db
               :old-handle (s/nilable :blaze.db/resource-handle)
               :new-handle :blaze.db/resource-handle)
  :ret boolean?)

(s/fdef create/build-response
  :args (s/cat :context (s/keys :req [:blaze/base-url :blaze/db ::reitit/router]
                                :opt [:blaze.preference/return])
               :old-handle (s/nilable :blaze.db/resource-handle)
               :new-handle :blaze.db/resource-handle))
