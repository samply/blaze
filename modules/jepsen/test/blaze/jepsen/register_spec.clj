(ns blaze.jepsen.register-spec
  (:require
   [blaze.jepsen.register :as register]
   [blaze.jepsen.util-spec]
   [clojure.spec.alpha :as s]
   [jepsen.generator :as gen]
   [jepsen.nemesis :as nemesis]))

(s/fdef register/reads-and-writes
  :args (s/cat :start nat-int?)
  :ret #(satisfies? gen/Generator %))

(s/fdef register/read
  :args (s/cat :context map? :id :blaze.resource/id)
  :ret map?)

(s/fdef register/write!
  :args (s/cat :context map? :id :blaze.resource/id :value nat-int?)
  :ret map?)

(s/fdef register/failing-write!
  :args (s/cat :context map?)
  :ret map?)

(s/fdef register/trash-sender
  :args (s/cat :node string?)
  :ret #(satisfies? nemesis/Nemesis %))
