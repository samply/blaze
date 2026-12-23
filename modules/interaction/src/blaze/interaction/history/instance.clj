(ns blaze.interaction.history.instance
  "FHIR history interaction on a single resource.

  https://www.hl7.org/fhir/http.html#history"
  (:require
   [blaze.anomaly :as ba]
   [blaze.async.comp :as ac]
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
  (->> (history-util/page-nav-url context params (:t resource-handle))
       (link "next")))

(defmethod m/pre-init-spec :blaze.interaction.history/instance [_]
  (s/keys :req [::search-util/link]
          :req-un [:blaze/clock :blaze/rng-fn :blaze/page-id-cipher]))

(defmethod ig/init-key :blaze.interaction.history/instance [_ context]
  (log/info "Init FHIR history instance interaction handler")
  (fn [{:blaze/keys [base-url db paging-params]
        ::reitit/keys [router] :keys [headers params]
        {{:fhir.resource/keys [type]} :data} ::reitit/match
        {:keys [id]} :path-params}]
    (if (d/resource-handle db type id)
      (let [{:keys [page-t since] :as params}
            (history-util/decode-params params paging-params)
            db (cond-> db since (d/since since))
            stats (d/instance-history-stats db type id)
            handles (d/instance-history db type id page-t)
            context (assoc context
                           :headers headers
                           :blaze/base-url base-url
                           :blaze/db db
                           ::reitit/router router
                           ::reitit/match (reitit/match-by-name router (keyword type "history-instance") {:id id})
                           :page-match #(reitit/match-by-name router (keyword type "history-instance-page") {:id id :page-id %}))]
        (history-util/build-response context params stats handles
                                     (partial next-link context params)))
      (ac/completed-future
       (ba/not-found
        (format "Resource `%s/%s` was not found." type id)
        :fhir/issue "not-found")))))
