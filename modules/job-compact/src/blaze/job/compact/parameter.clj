(ns blaze.job.compact.parameter
  (:require
   [blaze.job.parameter :as parameter]))

(def description
  "The description of the parameters of the compact job."
  (parameter/read-description "blaze/job/compact/parameters.edn"))
