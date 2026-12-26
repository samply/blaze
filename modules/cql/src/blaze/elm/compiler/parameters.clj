(ns blaze.elm.compiler.parameters
  "7. Parameters

  Section numbers are according to
  https://cql.hl7.org/04-logicalspecification.html."
  (:require
   [blaze.anomaly :as ba :refer [throw-anom]]
   [blaze.elm.compiler.core :as core]))

;; 7.1. ParameterDef
;;
;; Not needed because it's not an expression.

;; 7.2. ParameterRef
;;
;; Parameter references are resolved on forms before compiling, so that
;; `param-ref` has no compiler.
(defn- find-parameter-def
  "Returns the parameter-def with `name` from `library` or nil if not found."
  {:arglists '([library name])}
  [{{parameter-defs :def} :parameters} name]
  (some #(when (= name (:name %)) %) parameter-defs))

(defn- parameter-def-not-found-anom [name]
  (ba/incorrect
   (format "Parameter definition `%s` not found." name)
   :name name))

(defmethod core/parse* :elm.compiler.type/parameter-ref
  [{:keys [library]} {:keys [name]}]
  ;; TODO: look into other libraries (:libraryName)
  (if (find-parameter-def library name)
    (list 'param-ref name)
    (throw-anom (parameter-def-not-found-anom name))))
