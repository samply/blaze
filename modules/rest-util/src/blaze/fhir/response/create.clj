(ns blaze.fhir.response.create
  (:refer-clojure :exclude [str])
  (:require
   [blaze.async.comp :as ac :refer [do-sync]]
   [blaze.db.api :as d]
   [blaze.handler.fhir.util :as fhir-util]
   [blaze.handler.util :as handler-util]
   [blaze.util :refer [str]]
   [ring.util.response :as ring]
   [taoensso.timbre :as log]))

(defn location-header [response context type id vid]
  (->> (fhir-util/versioned-instance-url context type id vid)
       (ring/header response "Location")))

(defn- body
  [{:blaze/keys [db] return-preference :blaze.preference/return} new-handle]
  (cond
    (identical? :blaze.preference.return/minimal return-preference)
    (ac/completed-future nil)
    (identical? :blaze.preference.return/OperationOutcome return-preference)
    (ac/completed-future {:fhir/type :fhir/OperationOutcome})
    :else
    (d/pull db new-handle)))

(defn created?
  "Returns true if the transaction that created `db` also created the resource of
  `new-handle`, its current version, with `old-handle` being the version before,
  if any.

  A put with the content of the current version creates no new version. So the
  current version can be the first one, but created by another transaction."
  [db old-handle new-handle]
  (and (= (d/t db) (:t new-handle))
       (or (nil? old-handle) (identical? :delete (:op old-handle)))))

(defn build-response
  "Builds the response of a create or update of the resource of `new-handle`
  according to the return preference in `context`, which is listed as applied
  preference if present."
  [{:blaze/keys [db] return-preference :blaze.preference/return :as context}
   old-handle
   {:fhir/keys [type] :keys [id] :as new-handle}]
  (let [tx (d/tx db (:t new-handle))
        vid (str (:blaze.db/t tx))
        created (created? db old-handle new-handle)]
    (log/trace (format "build-response of %s/%s with vid = %s" (name type) id vid))
    (do-sync [body (body context new-handle)]
      (cond->
       (-> (ring/response body)
           (ring/status (if created 201 200))
           (ring/header "Last-Modified" (fhir-util/last-modified tx))
           (ring/header "ETag" (str "W/\"" vid "\"")))
        created
        (location-header context (name type) id vid)
        return-preference
        (handler-util/append-applied-preference return-preference)))))
