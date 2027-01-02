(ns blaze.job-fsh-spec
  (:require
   [blaze.job-fsh :as job-fsh]
   [clojure.spec.alpha :as s]))

(s/fdef job-fsh/fsh
  :args (s/cat :description map?)
  :ret string?)

(s/fdef job-fsh/generate
  :args (s/cat :dir string? :files (s/coll-of string?))
  :ret nil?)
