(ns blaze.coll.core
  (:refer-clojure :exclude [count eduction empty? first nth partition-all some])
  (:import
   [blaze.coll Counter PartitionAll]
   [clojure.lang Counted IReduceInit Indexed Sequential]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(defn first
  "Like `clojure.core/first` but for reducible collections."
  [coll]
  (reduce #(reduced %2) nil coll))

(defn some
  "Like `clojure.core/some` but for reducible collections."
  [pred coll]
  (reduce #(when (pred %2) (reduced true)) nil coll))

(defn empty?
  "Like `clojure.core/empty?` but for reducible collections."
  [coll]
  (identical? ::empty (reduce #(reduced %2) ::empty coll)))

(defn count-reducible
  "Returns the number of items of the reducible `coll`.

  Counts in a primitive long, so it doesn't allocate per item."
  [^IReduceInit coll]
  (Counter/count coll))

(defn eduction
  "Like `clojure.core/eduction` but only reducible and not iterable, so that
  no iterator holding resources of `coll` can escape.

  Isn't counted, because counting it isn't constant-time. Use
  `count-reducible` instead."
  [xform coll]
  (reify
    Sequential
    IReduceInit
    (reduce [_ f init]
      (transduce xform (completing f) init coll))))

(defn partition-all
  "Like the transducer of `clojure.core/partition-all` but emits each chunk as
  an immutable `blaze.coll.Chunk` without copying it.

  Chunks are reducible, counted and sequential but neither iterable nor `=` to
  vectors."
  [n]
  (fn [rf] (PartitionAll. rf n)))

(defn- matches-rf
  ([result] result)
  ([_ _] true))

(defn- some-matches? [filters input]
  (reduce #(if (true? (%2 nil input)) (reduced true) %1) false filters))

(defn disjunction-filter
  "Returns a stateful transducer that passes an input if at least one of the
  transducers in `xforms` passes it.

  The `xforms` have to be filter-like: they emit an output if they pass an
  input. Their outputs are discarded. A transducer returning a reduced value
  doesn't pass the input. The `xforms` are tried in order, so later ones don't
  see inputs passed by earlier ones.

  The `xforms` are instantiated per reduction and completed with it."
  [xforms]
  (fn [rf]
    (let [filters (mapv #(% matches-rf) xforms)]
      (fn
        ([result]
         (run! #(% nil) filters)
         (rf result))
        ([result input]
         (if (some-matches? filters input)
           (rf result input)
           result))))))

(defn count
  "Like `clojure.core/count` but works only for non-nil collections
  implementing `clojure.lang.Counted` like vectors."
  {:inline
   (fn [coll]
     `(.count ~(with-meta coll {:tag `Counted})))}
  [coll]
  (.count ^Counted coll))

(defn nth
  "Like `clojure.core/nth` but works only for non-nil collections implementing
  `clojure.lang.Indexed` like vectors."
  {:inline
   (fn
     ([coll i]
      `(.nth ~(with-meta coll {:tag `Indexed}) (int ~i)))
     ([coll i not-found]
      `(.nth ~(with-meta coll {:tag `Indexed}) (int ~i) ~not-found)))}
  ([coll i]
   (.nth ^Indexed coll i))
  ([coll i not-found]
   (.nth ^Indexed coll i not-found)))

(defmacro with-open-coll
  "Like `clojure.core/with-open` but opens and closes the resources on every
  reduce call to `coll`."
  [bindings coll]
  `(reify
     Sequential
     IReduceInit
     (reduce [_ rf# init#]
       (with-open ~bindings
         (reduce rf# init# ~coll)))))
