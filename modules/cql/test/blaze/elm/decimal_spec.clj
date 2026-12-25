(ns blaze.elm.decimal-spec
  (:require
   [blaze.elm.decimal :as decimal]
   [clojure.spec.alpha :as s]))

(s/fdef decimal/constrain-magnitude
  :args (s/cat :x any?)
  :ret any?)
