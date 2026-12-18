(ns blaze.build.version-spec
  (:require
   [blaze.build.version :as version]
   [clojure.spec.alpha :as s]))

(s/fdef version/from-describe
  :args (s/cat :describe string?)
  :ret (s/nilable string?))
