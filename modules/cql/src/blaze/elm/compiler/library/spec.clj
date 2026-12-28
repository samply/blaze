(ns blaze.elm.compiler.library.spec
  (:require
   [blaze.db.spec]
   [blaze.elm.compiler :as-alias c]
   [blaze.elm.compiler.expression-def :as-alias expression-def]
   [blaze.elm.compiler.function-def :as-alias function-def]
   [blaze.elm.compiler.parameter-def :as-alias parameter-def]
   [blaze.elm.compiler.parsed-library :as-alias parsed-library]
   [blaze.elm.compiler.parsed-library.operand-def :as-alias operand-def]
   [blaze.elm.compiler.spec]
   [blaze.elm.spec]
   [blaze.terminology-service.spec]
   [blaze.value-set-expander.spec]
   [clojure.spec.alpha :as s]))

(s/def ::expression-def/name
  :elm/name)

(s/def ::expression-def/context
  ::c/eval-context)

(s/def ::expression-def/type-query
  :blaze.db/query)

(s/def ::expression-def/leftover
  ::c/expression)

(s/def ::c/expression-def
  (s/keys :req-un [::expression-def/name ::expression-def/context ::c/expression]
          :opt-un [::expression-def/type-query ::expression-def/leftover]))

(s/def ::c/expression-defs
  (s/map-of :elm/name ::c/expression-def))

(s/def ::function-def/name
  :elm/name)

(s/def ::function-def/context
  ::c/eval-context)

(s/def ::c/function-def
  (s/keys :req-un [::function-def/name ::function-def/context ::c/function]))

(s/def ::c/function-defs
  (s/coll-of ::c/function-def))

(s/def ::c/parameters
  (s/map-of :elm/name ::c/expression))

(s/def ::c/library
  (s/keys :req-un [::c/expression-defs ::c/function-defs]))

(s/def ::parsed-library/expression
  ::c/form)

(s/def ::parsed-library/expression-defs
  (s/map-of :elm/name (s/keys :req-un [::expression-def/name ::expression-def/context
                                       ::parsed-library/expression])))

(s/def ::operand-def/name
  :elm/name)

(s/def ::operand-def/operandTypeSpecifier
  :elm/type-specifier)

(s/def ::parsed-library/operand
  (s/coll-of (s/keys :req-un [::operand-def/name
                              ::operand-def/operandTypeSpecifier])))

(s/def ::parsed-library/function-defs
  (s/coll-of (s/keys :req-un [::function-def/name ::function-def/context
                              ::parsed-library/expression
                              ::parsed-library/operand])))

(s/def ::parameter-def/name
  :elm/name)

(s/def ::parameter-def/default
  ::c/form)

(s/def ::parsed-library/parameter-def
  (s/keys :req-un [::parameter-def/name]
          :opt-un [::parameter-def/default]))

(s/def ::parsed-library/parameter-defs
  (s/map-of :elm/name ::parsed-library/parameter-def))

(s/def ::c/parsed-library
  (s/keys :req-un [::parsed-library/expression-defs
                   ::parsed-library/function-defs
                   ::parsed-library/parameter-defs]))

(s/def ::c/context
  (s/keys :req-un [:blaze.db/node :blaze/terminology-service
                   :blaze/value-set-expander]))
