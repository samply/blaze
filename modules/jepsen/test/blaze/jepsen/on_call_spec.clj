(ns blaze.jepsen.on-call-spec
  (:require
   [blaze.jepsen.on-call :as on-call]
   [blaze.jepsen.util-spec]
   [clojure.spec.alpha :as s]))

(s/fdef on-call/init!
  :args (s/cat :context map? :id-prefix string?)
  :ret map?)

(s/fdef on-call/leave-role!
  :args (s/cat :context map? :id-prefix string? :doctor nat-int?)
  :ret map?)

(s/fdef on-call/join-role!
  :args (s/cat :context map? :id-prefix string? :doctor nat-int?)
  :ret map?)

(s/fdef on-call/leave-group!
  :args (s/cat :context map? :id-prefix string? :doctor nat-int?)
  :ret map?)

(s/fdef on-call/join-group!
  :args (s/cat :context map? :id-prefix string? :doctor nat-int?)
  :ret map?)
