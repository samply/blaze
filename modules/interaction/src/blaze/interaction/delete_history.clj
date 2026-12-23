(ns blaze.interaction.delete-history
  "FHIR delete-history interaction.

  https://build.fhir.org/http.html#delete-history"
  (:require
   [blaze.async.comp :as ac]
   [blaze.db.api :as d]
   [blaze.db.spec]
   [blaze.interaction.history.util :as history-util]
   [blaze.module :as m]
   [blaze.page-id-cipher.spec]
   [clojure.spec.alpha :as s]
   [integrant.core :as ig]
   [reitit.core :as reitit]
   [ring.util.response :as ring]
   [taoensso.timbre :as log]))

(defn- build-response
  "Adds the last change of the history of the resource with `type` and `id` in
  `db` to the response, unless there is no such history."
  [db page-id-cipher type id]
  (let [{:keys [num-changes last-change-t]} (d/instance-history-stats db type id)]
    (cond-> (ring/status 204)
      (pos? num-changes)
      (history-util/add-validators
       (history-util/last-change db page-id-cipher last-change-t)))))

(defmethod m/pre-init-spec :blaze.interaction/delete-history [_]
  (s/keys :req-un [:blaze.db/node :blaze/page-id-cipher]))

(defmethod ig/init-key :blaze.interaction/delete-history [_ {:keys [node page-id-cipher]}]
  (log/info "Init FHIR delete-history interaction handler")
  (fn [{{{:fhir.resource/keys [type]} :data} ::reitit/match
        {:keys [id]} :path-params}]
    (d/transact-then
     node [[:delete-history type id]]
     #(ac/completed-future (build-response % page-id-cipher type id)))))
