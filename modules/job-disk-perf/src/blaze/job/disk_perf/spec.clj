(ns blaze.job.disk-perf.spec
  (:require
   [blaze.db.spec]
   [blaze.executors :as ex]
   [blaze.job.disk-perf :as-alias job-disk-perf]
   [blaze.job.disk-perf.parameter :as disk-perf-parameter]
   [blaze.job.parameter :as parameter]
   [blaze.spec]
   [clojure.spec.alpha :as s]))

(s/def ::job-disk-perf/dirs
  (s/map-of string? string?))

(s/def ::job-disk-perf/admin-node
  :blaze.db/node)

(s/def ::job-disk-perf/executor
  ex/executor?)

(s/def ::job-disk-perf/block-size
  pos-int?)

(s/def ::job-disk-perf/database
  (parameter/value-spec disk-perf-parameter/description "database"))

(s/def ::job-disk-perf/file-size
  (parameter/value-spec disk-perf-parameter/description "file-size"))

(s/def ::job-disk-perf/phase-duration
  (parameter/value-spec disk-perf-parameter/description "phase-duration"))

(s/def ::job-disk-perf/max-concurrency
  (parameter/value-spec disk-perf-parameter/description "max-concurrency"))

(s/def ::job-disk-perf/params
  (s/keys :opt-un [::job-disk-perf/database ::job-disk-perf/file-size
                   ::job-disk-perf/phase-duration ::job-disk-perf/max-concurrency]))
