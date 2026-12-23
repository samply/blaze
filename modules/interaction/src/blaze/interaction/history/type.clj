(ns blaze.interaction.history.type
  "FHIR history interaction on the whole system.

  https://www.hl7.org/fhir/http.html#history"
  (:require
   [blaze.db.api :as d]
   [blaze.db.spec]
   [blaze.interaction.history.util :as history-util]
   [blaze.interaction.search.util :as search-util]
   [blaze.interaction.search.util.spec]
   [blaze.module :as m]
   [blaze.page-id-cipher.spec]
   [blaze.spec]
   [clojure.spec.alpha :as s]
   [integrant.core :as ig]
   [reitit.core :as reitit]
   [taoensso.timbre :as log]))

(defn- next-link
  [{::search-util/keys [link] :as context} params resource-handle]
  (->> (history-util/page-nav-url context params
                                  (:t resource-handle)
                                  (:id resource-handle))
       (link "next")))

(defmethod m/pre-init-spec :blaze.interaction.history/type [_]
  (s/keys :req [::search-util/link]
          :req-un [:blaze/clock :blaze/rng-fn :blaze/page-id-cipher]))

(defmethod ig/init-key :blaze.interaction.history/type [_ context]
  (log/info "Init FHIR history type interaction handler")
  (fn [{:blaze/keys [base-url db paging-params]
        ::reitit/keys [router]
        :keys [headers params]
        {{:fhir.resource/keys [type]} :data} ::reitit/match}]
    (let [{:keys [page-t page-id since] :as params}
          (history-util/decode-params params paging-params)
          page-id (when page-t page-id)
          db (cond-> db since (d/since since))
          stats (d/type-history-stats db type)
          version-handles (d/type-history db type page-t page-id)
          context (assoc context
                         :headers headers
                         :blaze/base-url base-url
                         :blaze/db db
                         ::reitit/router router
                         ::reitit/match (reitit/match-by-name router (keyword type "history"))
                         :page-match #(reitit/match-by-name router (keyword type "history-page") {:page-id %}))]
      (history-util/build-response context params stats version-handles
                                   (partial next-link context params)))))
