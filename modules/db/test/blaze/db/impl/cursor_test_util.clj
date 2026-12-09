(ns blaze.db.impl.cursor-test-util
  (:require
   [blaze.db.impl.cursor :as cursor]
   [blaze.db.impl.index.index-handle :as ih]
   [blaze.db.impl.index.single-version-id :as svi]
   [blaze.fhir.hash :as hash]
   [clojure.string :as str]
   [clojure.test.check.generators :as gen])
  (:import
   [blaze.db.impl.index.cursor IndexHandleCursor]))

(set! *warn-on-reflection* true)

(defn hash-of
  "Returns a hash whose hash prefix is `hash-prefix`."
  [hash-prefix]
  (hash/from-hex (str (format "%08X" hash-prefix) (str/join (repeat 56 "0")))))

(defn index-handle
  "Returns an index handle of `id` with `hash-prefixes`."
  [id & hash-prefixes]
  (reduce
   #(ih/conj %1 (svi/single-version-id id (hash-of %2)))
   (ih/from-single-version-id
    (svi/single-version-id id (hash-of (first hash-prefixes))))
   (rest hash-prefixes)))

(defn vector-cursor
  "Returns a cursor over `index-handles`, a vector ordered by id, that counts
  its closes in the atom `closes`."
  [index-handles closes]
  (let [i (volatile! 0)
        n (count index-handles)
        current #(when (< (long @i) n) (nth index-handles @i))]
    (reify IndexHandleCursor
      (current [_]
        (current))
      (next [_]
        (when (current) (vswap! i inc)))
      (advance [_ id]
        (while (some-> (current) ih/id (compare id) neg?)
          (vswap! i inc)))
      (close [_]
        (swap! closes inc)))))

(defn vector-coll
  "Returns a cursor collection over `index-handles`, a vector ordered by id,
  that counts the opens and closes of its cursors in the atoms `opens` and
  `closes`."
  ([index-handles]
   (vector-coll index-handles (atom 0) (atom 0)))
  ([index-handles opens closes]
   (cursor/coll
    (fn []
      (swap! opens inc)
      (vector-cursor index-handles closes)))))

(defn failing-coll
  "Returns a cursor collection whose cursor fails to open."
  []
  (cursor/coll #(throw (Exception. "open failed"))))

(defn expected-positions
  "Returns the ids a cursor over `ids` is positioned at after each of `ops`,
  starting with the first id."
  [ids ops]
  (reductions
   (fn [pos [op target]]
     (when pos
       (case op
         :next (first (filter #(pos? (compare % pos)) ids))
         :advance (if (neg? (compare pos target))
                    (first (filter #(<= 0 (compare % target)) ids))
                    pos))))
   (first ids)
   ops))

(defn actual-positions
  "Returns the ids the cursor of `coll` is positioned at after each of `ops`,
  starting with its first id."
  [coll ops]
  (with-open [cursor ^IndexHandleCursor ((cursor/-cursor-factory coll))]
    (into [(some-> (.current cursor) ih/id)]
          (map (fn [[op target]]
                 (case op
                   :next (.next cursor)
                   :advance (.advance cursor target))
                 (some-> (.current cursor) ih/id)))
          ops)))

(defn ops-gen
  "Returns a generator of `[:next]` and `[:advance id]` operations with ids of
  `id-gen`."
  [id-gen]
  (gen/vector (gen/one-of [(gen/return [:next])
                           (gen/tuple (gen/return :advance) id-gen)])
              0 20))
