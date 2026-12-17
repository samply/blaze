(ns blaze.elm.compiler.spec
  (:require
   [blaze.db.spec]
   [blaze.elm.compiler :as-alias c]
   [blaze.elm.compiler.core :as core]
   [blaze.elm.spec]
   [blaze.fhir.spec.spec]
   [blaze.value-set-expander.spec]
   [clojure.spec.alpha :as s]))

(s/def ::c/form
  any?)

(s/def ::c/expression
  core/expr?)

(s/def ::c/function
  fn?)

(s/def ::c/eval-context
  (s/or :unfiltered #{"Unfiltered"} :resource-type :fhir.resource/type))

(s/def :elm/parse-context
  (s/keys :req-un [:elm/library ::c/eval-context]))

(s/def :elm/compile-context
  (s/keys :req-un [:blaze.db/node ::c/eval-context]
          :opt-un [:blaze/terminology-service :blaze/value-set-expander]))
