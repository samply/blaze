(ns blaze.elm.compiler.arithmetic-operators-spec
  (:require
   [blaze.elm.compiler.arithmetic-operators :as ao]
   [blaze.elm.compiler.arithmetic-operators.spec]
   [clojure.spec.alpha :as s]))

(s/fdef ao/max-value
  :args (s/cat :type (s/nilable symbol?))
  :ret ::ao/point-value)

(s/fdef ao/min-value
  :args (s/cat :type (s/nilable symbol?))
  :ret ::ao/point-value)
