(ns blaze.jepsen.resource-history-spec
  (:require
   [blaze.jepsen.register-spec]
   [blaze.jepsen.resource-history :as resource-history]
   [clojure.spec.alpha :as s]))

(s/fdef resource-history/read
  :args (s/cat :context map? :id :blaze.resource/id)
  :ret map?)

(s/fdef resource-history/reset!
  :args (s/cat :context map? :id :blaze.resource/id)
  :ret map?)
