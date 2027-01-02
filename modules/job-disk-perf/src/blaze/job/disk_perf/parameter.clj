(ns blaze.job.disk-perf.parameter
  (:require
   [blaze.job.parameter :as parameter]))

(def description
  "The description of the parameters of the disk performance job."
  (parameter/read-description "blaze/job/disk_perf/parameters.edn"))
