(ns blaze.elm.compiler.core.spec
  (:require
   [blaze.elm.compiler :as-alias c]
   [blaze.elm.compiler.core :as core]
   [blaze.elm.compiler.spec]
   [clojure.spec.alpha :as s])
  (:import
   [clojure.lang IObj]))

(s/def ::core/resolve-function-def-context
  (s/keys :opt-un [::c/function-defs]))

(s/def ::core/form
  (s/and ::c/form #(instance? IObj %)))
