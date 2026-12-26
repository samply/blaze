(ns blaze.elm.compiler.reusing-logic-spec
  (:require
   [blaze.elm.compiler.reusing-logic :as reusing-logic]
   [blaze.elm.spec]
   [clojure.spec.alpha :as s]))

(s/fdef reusing-logic/find-def
  :args (s/cat :library map? :name string?)
  :ret (s/nilable map?))
