(ns blaze.job.re-index.parameter
  (:require
   [blaze.job.parameter :as parameter]))

(def description
  "The description of the parameters of the re-index job."
  (parameter/read-description "blaze/job/re_index/parameters.edn"))
