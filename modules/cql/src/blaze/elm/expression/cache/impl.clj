(ns blaze.elm.expression.cache.impl
  (:require
   [blaze.util :refer [cond-else]])
  (:import
   [clojure.lang ExceptionInfo]
   [java.io Writer]))

(set! *warn-on-reflection* true)

(def limit-exceeded
  "The exception thrown by a `limited-writer` once its limit is exceeded."
  (ex-info "Limit exceeded." {}))

(defn limited-writer
  "Returns a writer that discards everything written to it and throws
  `limit-exceeded` as soon as more than `limit` chars were written in total."
  ^Writer [limit]
  (let [num-chars (long-array 1)
        add! (fn [^long n]
               (let [total (+ (aget num-chars 0) n)]
                 (aset num-chars 0 total)
                 (when (< limit total)
                   (throw limit-exceeded))))]
    (proxy [Writer] []
      (write
        ([x]
         (add! (cond-else
                 (instance? String x) (.length ^String x)
                 (instance? Integer x) 1
                 (alength ^chars x))))
        ([_ _ len]
         (add! len)))
      (flush [])
      (close []))))

(defn printed-longer-than?
  "Returns true if the printed form of `x` has more than `limit` chars.

  Stops printing as soon as the limit is exceeded, so that the costs are
  bounded by `limit` and not by the size of `x`."
  [limit x]
  (try
    (binding [*out* (limited-writer limit)]
      (pr x))
    false
    (catch ExceptionInfo e
      (if (identical? limit-exceeded e)
        true
        (throw e)))))
