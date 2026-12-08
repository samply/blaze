(ns blaze.db.kv-test-util
  "Functions for testing how code uses the snapshots of key-value stores."
  (:require
   [blaze.db.kv.protocols :as p])
  (:import
   [blaze.db.kv KvCloseable]))

(set! *warn-on-reflection* true)

(defn- inc-count [counts column-family key]
  (update-in counts [column-family key] (fnil inc 0)))

(defn- counting-iterator [iter column-family counts]
  (reify
    p/KvIterator
    (-valid [_]
      (p/-valid iter))
    (-seek-to-first [_]
      (swap! counts inc-count column-family :seeks)
      (p/-seek-to-first iter))
    (-seek-to-last [_]
      (swap! counts inc-count column-family :seeks)
      (p/-seek-to-last iter))
    (-seek [_ target]
      (swap! counts inc-count column-family :seeks)
      (p/-seek iter target))
    (-seek-buffer [_ target]
      (swap! counts inc-count column-family :seeks)
      (p/-seek-buffer iter target))
    (-seek-for-prev [_ target]
      (swap! counts inc-count column-family :seeks)
      (p/-seek-for-prev iter target))
    (-seek-for-prev-buffer [_ target]
      (swap! counts inc-count column-family :seeks)
      (p/-seek-for-prev-buffer iter target))
    (-next [_]
      (p/-next iter))
    (-prev [_]
      (p/-prev iter))
    (-key [_]
      (p/-key iter))
    (-key [_ buf]
      (p/-key iter buf))
    (-value [_]
      (p/-value iter))
    (-value [_ buf]
      (p/-value iter buf))

    KvCloseable
    (close [_]
      (.close ^KvCloseable iter))))

(defn counting-snapshot
  "Returns a snapshot delegating to `snapshot` that counts the iterators it
  creates and the seeks done with them in the atom `counts`.

  The counts are kept as map of column family to a map of `:iterators` and
  `:seeks` to their number. Closing the returned snapshot closes `snapshot`."
  [snapshot counts]
  (reify
    p/KvSnapshot
    (-new-iterator [_ column-family]
      (swap! counts inc-count column-family :iterators)
      (counting-iterator (p/-new-iterator snapshot column-family) column-family
                         counts))

    KvCloseable
    (close [_]
      (.close ^KvCloseable snapshot))))
