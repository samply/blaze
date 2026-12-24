(ns blaze.util-spec
  (:require
   [blaze.util :as u]
   [clojure.spec.alpha :as s]))

(s/fdef u/duration-s
  :args (s/cat :start int?)
  :ret decimal?)

(s/fdef u/to-seq
  :args (s/cat :x any?)
  :ret (s/nilable sequential?))

(s/fdef u/condp-identical
  :args (s/cat :expr any? :clauses (s/* any?)))

(s/fdef u/cond-else
  :args (s/cat :clauses (s/* any?))
  :ret any?)

(s/fdef u/str
  :args (s/cat :args (s/* any?))
  :ret string?)
