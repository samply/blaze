(ns blaze.jepsen.checker.spec
  (:require
   [blaze.jepsen.checker :as-alias checker]
   [clojure.spec.alpha :as s]
   [jepsen.checker :as jc]))

(s/def ::checker/checker
  #(satisfies? jc/Checker %))

(s/def ::checker/kinds
  (s/coll-of keyword? :kind set?))
