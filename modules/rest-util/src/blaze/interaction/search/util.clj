(ns blaze.interaction.search.util
  (:require
   [blaze.fhir.spec.type :as type]
   [blaze.handler.fhir.util :as fhir-util]
   [blaze.handler.util :as handler-util]
   [blaze.module :as m]
   [blaze.spec]
   [clojure.spec.alpha :as s]
   [integrant.core :as ig]))

(def ^:const match
  #fhir.Bundle.entry/search{:mode #fhir/code "match"})

(def ^:const include
  #fhir.Bundle.entry/search{:mode #fhir/code "include"})

(def ^:const outcome
  #fhir.Bundle.entry/search{:mode #fhir/code "outcome"})

(defn append-applied-preferences
  "Lists the preferences in the search `context`, which a search applies, in
  the Preference-Applied header of `response`.

  Searches evaluate the handling preference."
  {:arglists '([context response])}
  [{:blaze.preference/keys [handling]} response]
  (cond-> response
    handling (handler-util/append-applied-preference handling)))

(defn- full-url [context {:fhir/keys [type] :keys [id]}]
  (type/uri (fhir-util/instance-url context (name type) id)))

(defn match-entry
  "Returns a bundle entry of the matching `resource` with search mode `match`.

  The optional `match-extension` will be added to the search element of the
  entry."
  ([context resource]
   {:fhir/type :fhir.Bundle/entry
    :fullUrl (full-url context resource)
    :resource resource
    :search match})
  ([context resource match-extension]
   (cond-> (match-entry context resource)
     match-extension
     (assoc-in [:search :extension] match-extension))))

(defn include-entry [context resource]
  {:fhir/type :fhir.Bundle/entry
   :fullUrl (full-url context resource)
   :resource resource
   :search include})

(defn outcome-entry [_ resource]
  {:fhir/type :fhir.Bundle/entry
   :resource resource
   :search outcome})

(defmethod m/pre-init-spec ::link [_]
  (s/keys :req [:fhir/version]))

;; A component that depends on the FHIR version and once initialized, is a
;; function that creates bundle links.
;;
;; The function takes a `relation` and a `url` as strings.
(defmethod ig/init-key ::link
  [_ {:fhir/keys [version]}]
  (condp = version
    "4.0.1"
    (fn link [relation url]
      {:fhir/type :fhir.Bundle/link
       :relation (type/string-interned relation)
       :url (type/uri url)})
    (fn link [relation url]
      {:fhir/type :fhir.Bundle/link
       :relation (type/code relation)
       :url (type/uri url)})))
