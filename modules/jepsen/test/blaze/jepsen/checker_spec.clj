(ns blaze.jepsen.checker-spec
  (:require
   [blaze.jepsen.checker :as checker]
   [blaze.jepsen.checker.spec]
   [clojure.spec.alpha :as s]))

(s/fdef checker/version-order
  :args (s/cat)
  :ret ::checker/checker)

(s/fdef checker/operations
  :args (s/cat :kinds ::checker/kinds)
  :ret ::checker/checker)

(s/fdef checker/failing-writes
  :args (s/cat)
  :ret ::checker/checker)

(s/fdef checker/checker
  :args (s/cat :kinds ::checker/kinds)
  :ret ::checker/checker)

(s/fdef checker/versions
  :args (s/cat)
  :ret ::checker/checker)

(s/fdef checker/strict-serializability
  :args (s/cat)
  :ret ::checker/checker)

(s/fdef checker/transactions-checker
  :args (s/cat :kinds ::checker/kinds)
  :ret ::checker/checker)

(s/fdef checker/preconditions
  :args (s/cat :invariant ifn?)
  :ret ::checker/checker)

(s/fdef checker/outcomes
  :args (s/cat :kinds ::checker/kinds)
  :ret ::checker/checker)

(s/fdef checker/preconditions-checker
  :args (s/cat :kinds ::checker/kinds :init-kind keyword? :invariant ifn?)
  :ret ::checker/checker)
