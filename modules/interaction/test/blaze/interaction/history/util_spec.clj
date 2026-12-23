(ns blaze.interaction.history.util-spec
  (:require
   [blaze.async.comp :as ac]
   [blaze.coll.spec :as cs]
   [blaze.db.api-spec]
   [blaze.handler.fhir.util-spec]
   [blaze.http.spec]
   [blaze.interaction.history.util :as util]
   [blaze.interaction.history.util.spec]
   [blaze.interaction.search.util :as-alias search-util]
   [blaze.module-spec]
   [blaze.page-id-cipher-spec]
   [blaze.spec]
   [blaze.util-spec]
   [clojure.spec.alpha :as s]
   [reitit.core :as reitit]))

(s/fdef util/page-t
  :args (s/cat :paging-params (s/nilable :ring.request/query-params))
  :ret (s/nilable :blaze.db/t))

(s/fdef util/decode-params
  :args (s/cat :query-params (s/nilable :ring.request/query-params)
               :paging-params (s/nilable :ring.request/query-params))
  :ret ::util/params)

(s/fdef util/page-nav-url
  :args
  (s/cat
   :context (s/keys :req [:blaze/base-url :blaze/db ::reitit/match])
   :params ::util/params
   :page-t :blaze.db/t
   :type (s/? :fhir.resource/type)
   :id (s/? :blaze.resource/id))
  :ret string?)

(s/fdef util/build-entry
  :args (s/cat :context (s/keys :req [:blaze/base-url ::reitit/router])
               :resource :fhir/Resource))

(s/fdef util/build-bundle
  :args (s/cat
         :context (s/keys :req [::search-util/link :blaze/base-url ::reitit/match])
         :total (s/nilable nat-int?)
         :params ::util/params)
  :ret :fhir/Bundle)

(s/fdef util/last-change
  :args (s/cat :db :blaze.db/db :page-id-cipher :blaze/page-id-cipher
               :t :blaze.db/t)
  :ret ::util/last-change)

(s/fdef util/add-validators
  :args (s/cat :response map? :last-change ::util/last-change)
  :ret map?)

(s/fdef util/build-response
  :args (s/cat
         :context (s/keys :req [::search-util/link :blaze/base-url :blaze/db
                                ::reitit/match ::reitit/router]
                          :req-un [:blaze/page-id-cipher])
         :params ::util/params
         :stats :blaze.db/history-stats
         :handles (cs/coll-of :blaze.db/resource-handle)
         :next-link fn?)
  :ret ac/completable-future?)
