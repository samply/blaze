(ns blaze.jepsen.util-spec
  (:require
   [blaze.async.comp :as ac]
   [blaze.jepsen.util :as u]
   [clojure.spec.alpha :as s]
   [cognitect.anomalies :as anom]))

(s/fdef u/client-context
  :args (s/cat :node string?)
  :ret map?)

(s/fdef u/version
  :args (s/cat :resource :fhir/Resource)
  :ret nat-int?)

(s/fdef u/etag-version
  :args (s/cat :etag string?)
  :ret nat-int?)

(s/fdef u/error
  :args (s/cat :type #{:info :fail})
  :ret (s/fspec :args (s/cat :anomaly ::anom/anomaly) :ret map?))

(s/fdef u/await-completion
  :args (s/cat :context map? :future ac/completable-future? :on-error ifn?)
  :ret map?)

(s/fdef u/writes
  :args (s/cat :start nat-int?)
  :ret seqable?)
