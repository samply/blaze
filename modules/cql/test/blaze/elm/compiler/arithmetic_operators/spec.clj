(ns blaze.elm.compiler.arithmetic-operators.spec
  (:require
   [blaze.elm.compiler.arithmetic-operators :as-alias ao]
   [blaze.elm.date-time :as date-time]
   [blaze.fhir.spec.type.system :as system]
   [clojure.spec.alpha :as s]))

(s/def ::ao/point-value
  (s/or :integer int? :decimal decimal? :date system/date?
        :date-time system/date-time? :time date-time/local-time?))
