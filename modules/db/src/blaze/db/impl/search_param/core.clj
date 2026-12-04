(ns blaze.db.impl.search-param.core
  (:require
   [blaze.anomaly :as ba]
   [taoensso.timbre :as log]))

(defmulti search-param
  "Converts a FHIR search parameter definition into a search-param.

  This multi-method is used to convert search parameters before storing them
  in the registry. Other namespaces can provide their own implementations here.

  The `context` contains an :expression-type function, taking a FHIRPath form,
  a :single-value-tids function, taking a FHIRPath form and optionally the
  types of elements whose values have several index entries, and an :index.

  The conversion can return an anomaly."
  {:arglists '([context definition])}
  (fn [_ {:keys [type]}] type))

(defmethod search-param :default
  [_ {:keys [url type]}]
  (log/warn (format "Skip creating search parameter `%s` of type `%s` because it is not implemented." url type))
  (ba/unsupported))
