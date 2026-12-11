(ns blaze.db.impl.cursor
  "Cursor collections: ordered collections of index handles whose `reduce`
  opens a tree of cursors, steps through it and closes it.

  A cursor collection holds only a cursor factory, a function of no arguments
  opening a cursor. Unions and intersections of cursor collections nest without
  opening anything: the tree of cursors is built only by the outermost
  `reduce`. So no cursor escapes the `reduce` that opened it."
  (:require
   [blaze.anomaly :as ba]
   [blaze.byte-buffer :as bb]
   [blaze.db.impl.codec :as codec]
   [blaze.db.impl.index.index-handle :as ih]
   [blaze.db.impl.index.resource-as-of :as rao]
   [blaze.db.impl.index.resource-handle :as rh]
   [blaze.db.impl.index.util :refer [read-t!]]
   [blaze.db.impl.iterators :as i]
   [blaze.db.kv :as kv])
  (:import
   [blaze.db.impl.index SearchParamValueResource ValueRangeKeys]
   [blaze.db.impl.index.cursor EmptyCursor IndexHandleCursor IntersectionCursor
    UnionCursor]
   [clojure.lang IReduceInit Sequential]
   [java.lang AutoCloseable]
   [java.nio ByteBuffer]
   [java.util ArrayDeque Arrays]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(defprotocol CursorSource
  (-cursor-factory [coll]
    "Returns the function of no arguments opening the cursor of `coll`."))

(defn- reduce-cursor [^IndexHandleCursor cursor rf init]
  (loop [ret init]
    (if-let [handle (.current cursor)]
      (let [ret (rf ret handle)]
        (if (reduced? ret)
          @ret
          (do (.next cursor) (recur ret))))
      ret)))

(deftype CursorCollection [factory]
  CursorSource
  (-cursor-factory [_]
    factory)

  Sequential

  IReduceInit
  (reduce [_ rf init]
    (with-open [cursor ^IndexHandleCursor (factory)]
      (reduce-cursor cursor rf init))))

(defn coll
  "Returns a cursor collection whose `reduce` opens a cursor with `factory`, a
  function of no arguments, and closes it before it returns."
  [factory]
  (->CursorCollection factory))

(defn cursor-coll?
  "Returns true if `x` is a cursor collection."
  [x]
  (satisfies? CursorSource x))

(def ^:private empty-cursor-coll
  (coll (constantly EmptyCursor/INSTANCE)))

(defn empty-coll
  "Returns an empty cursor collection."
  []
  empty-cursor-coll)

(defn- close-all
  "Closes all `cursors`, adding the exceptions of their closes as suppressed to
  `e`."
  [cursors ^Throwable e]
  (run!
   (fn [^IndexHandleCursor cursor]
     (try
       (.close cursor)
       (catch Throwable t
         (.addSuppressed e t))))
   cursors))

(defn- open-all
  "Opens the cursors of all `factories` in order and returns them in an array.

  If opening one of them throws, closes the ones already opened before it
  rethrows."
  [factories]
  (let [n (count factories)
        cursors (make-array IndexHandleCursor n)]
    (loop [i 0 [factory & more] factories]
      (when (< i n)
        (try
          (aset ^"[Lblaze.db.impl.index.cursor.IndexHandleCursor;" cursors i
                (factory))
          (catch Throwable e
            (close-all (take i cursors) e)
            (throw e)))
        (recur (inc i) more)))
    cursors))

(defn- open-composite
  "Opens the cursors of all `factories` and calls `ctor` with them. Closes them
  if `ctor` throws, which positions the composite cursor."
  [ctor factories]
  (let [cursors (open-all factories)]
    (try
      (ctor cursors)
      (catch Throwable e
        (close-all cursors e)
        (throw e)))))

(defn- composite [ctor colls]
  (condp = (count colls)
    0 (empty-coll)
    1 (first colls)
    (let [factories (mapv -cursor-factory colls)]
      (coll #(open-composite ctor factories)))))

(defn union
  "Returns a cursor collection of the union of the cursor collections `colls`.

  Index handles of the same id are merged with their union."
  [colls]
  (composite #(UnionCursor. %) colls))

(defn intersection
  "Returns a cursor collection of the intersection of the cursor collections
  `colls`.

  The first of `colls` leads: its index handles are walked, while the cursors
  of the others advance to their ids. So it should be the smallest one. Index
  handles of the same id are merged with their intersection, and ids whose
  index handles share no version are dropped."
  [colls]
  (composite #(IntersectionCursor. %) colls))

;; ---- Leaves ----

(def ^:const ^long max-sequential-skips
  "The number of keys a leaf steps over with `next` before it seeks, when it
  advances."
  8)

(defn- critical? [^String id]
  (ValueRangeKeys/isCritical (.length id)))

(defn- order-fault-msg [lower-bound id]
  (format "The index entries of the resource ids `%s` and `%s` are in an order this search can't read (#4791)."
          lower-bound id))

(defn- concat-bytes
  "Returns a byte array of `prefix`, the ISO-8859-1 bytes of `id` and
  optionally the size byte of `id` and the hash prefix of `resource-handle`."
  (^bytes [^bytes prefix ^String id]
   (-> (bb/allocate (+ (alength prefix) (.length id)))
       (bb/put-byte-array! prefix)
       (bb/put-iso-8859-1-string! id)
       (bb/array)))
  (^bytes [^bytes prefix ^String id resource-handle]
   (-> (bb/allocate (+ (alength prefix) (.length id) 5))
       (bb/put-byte-array! prefix)
       (bb/put-iso-8859-1-string! id)
       (bb/put-byte! (.length id))
       (rh/hash-prefix-into-byte-buffer! resource-handle)
       (bb/array))))

(definterface KeyRangeImpl
  (^boolean inRange [])
  (^java.nio.ByteBuffer key [])
  (^void readKey [])
  (^void nextKey [])
  (^void seek [^bytes target])
  (^boolean hasKey [^bytes key])
  (^void readValue [^java.nio.ByteBuffer vb])
  (^void advanceTo [^String id compare-id ^long max-skips]))

;; The values assigned to the primitive field `in-range` are wrapped in
;; `boolean`, so that they stay primitive if cloverage drops type hints.
(deftype KeyRange [iter ^bytes prefix
                   ^:unsynchronized-mutable ^ByteBuffer kb
                   ^:unsynchronized-mutable ^boolean in-range]
  KeyRangeImpl
  (inRange [_]
    in-range)

  (key [_]
    kb)

  (readKey [_]
    (if (kv/valid? iter)
      (do (set! kb (i/read-key! kb iter))
          (set! in-range (boolean (ValueRangeKeys/startsWith kb prefix))))
      (set! in-range (boolean false))))

  (nextKey [this]
    (kv/next! iter)
    (.readKey this))

  (seek [this target]
    (kv/seek! iter target)
    (.readKey this))

  (hasKey [_ key]
    (kv/seek! iter key)
    (and (kv/valid? iter) (Arrays/equals ^bytes (kv/key iter) key)))

  (readValue [_ vb]
    (bb/clear! vb)
    (kv/value! iter vb))

  (advanceTo [this id compare-id max-skips]
    (loop [i 0]
      (when (and in-range (neg? (long (compare-id kb id))))
        (if (< i max-skips)
          (do (.nextKey this) (recur (inc i)))
          (.seek this (concat-bytes prefix id))))))

  AutoCloseable
  (close [_]
    (.close ^AutoCloseable iter)))

(defn- open-range
  "Returns a key range of the keys of `column-family` in `db` starting with
  `prefix`, positioned at the first key at or after `seek-key`.

  Borrows an iterator, which the key range closes. Closes it if the seek or
  the read throws.

  The method `hasKey` of the key range moves the iterator without reading the
  key, so that the caller has to seek back afterwards."
  ^KeyRange [db column-family ^bytes prefix ^bytes seek-key]
  (let [iter (kv/new-iterator (:snapshot db) column-family)]
    (try
      (doto (KeyRange. iter prefix (bb/allocate 128) false) (.seek seek-key))
      (catch Throwable e
        (.close ^AutoCloseable iter)
        (throw e)))))

(defn- positioned
  "Calls `position`, which positions `leaf` at its first index handle, and
  returns `leaf`. Closes `leaf` if `position` throws."
  [^IndexHandleCursor leaf position]
  (try
    (position)
    leaf
    (catch Throwable e
      (close-all [leaf] e)
      (throw e))))

(defn- value-range-compare-id
  "Compares the id of the value range key `kb` with `id`."
  [kb id]
  (ValueRangeKeys/compareId kb id))

(defn- before-lower-bound?
  "Returns true if `key-id`, the id of the current key, comes before
  `lower-bound` (optional), or equals it if `inclusive?` is false.

  Compares the decoded id instead of the key with the lower bound, because
  comparing two Latin-1 strings is vectorized and the id is decoded anyway."
  [^String key-id lower-bound inclusive?]
  (if (nil? lower-bound)
    false
    (let [c (.compareTo key-id ^String lower-bound)]
      (or (neg? c) (and (zero? c) (not inclusive?))))))

(definterface ValueRangeLeafImpl
  (^void checkSkipped [^String lowerBound])
  (^void remember [^String id])
  (^boolean hasKey [^bytes key])
  (lookup [^String id])
  (groupKeys [handle])
  (^void examineCandidates [^String id ^long shared ^String lowerBound
                            ^boolean inclusive])
  (keysApart [handle ^long shared])
  (^void position [^String lowerBound ^boolean inclusive]))

(deftype ValueRangeLeaf
         [^KeyRange range db tid ^bytes prefix ^long max-skips
          ^:unsynchronized-mutable current
          ^:unsynchronized-mutable ^ArrayDeque pending
          ^:unsynchronized-mutable target
          ^:unsynchronized-mutable ^objects remembered
          ^:unsynchronized-mutable ^bytes saved-key]
  ValueRangeLeafImpl
  (checkSkipped [_ lower-bound]
    (let [kb (.key range)]
      (when-not (or (and target (neg? (ValueRangeKeys/compareId kb target)))
                    (let [size (SearchParamValueResource/idSize kb)]
                      (and (ValueRangeKeys/isCritical size)
                           remembered
                           (some->> (aget remembered (- size ValueRangeKeys/MIN_CRITICAL_LENGTH))
                                    (ValueRangeKeys/idEquals kb)))))
        (ba/throw-anom
         (ba/fault (order-fault-msg lower-bound (ValueRangeKeys/id kb)))))))

  (remember [_ id]
    (when-not remembered
      (set! remembered (object-array (inc (- ValueRangeKeys/MAX_CRITICAL_LENGTH
                                             ValueRangeKeys/MIN_CRITICAL_LENGTH)))))
    (aset remembered (- (.length ^String id) ValueRangeKeys/MIN_CRITICAL_LENGTH) id))

  (hasKey [_ key]
    (when-not saved-key
      (let [kb (.key range)]
        (set! saved-key (Arrays/copyOf (.array kb) (.limit kb)))))
    (.hasKey range key))

  (lookup [_ id]
    (rao/resource-handle db tid id))

  (groupKeys [_ handle]
    (let [id (ih/id handle)]
      (loop [handle handle]
        (.nextKey range)
        (if (and (.inRange range) (ValueRangeKeys/idEquals (.key range) id))
          (recur (ValueRangeKeys/conjHashPrefix handle (.key range)))
          handle))))

  (examineCandidates [this id shared lower-bound inclusive]
    (let [max-length (min (dec (.length id)) ValueRangeKeys/MAX_CRITICAL_LENGTH
                          shared)]
      (loop [l ValueRangeKeys/MIN_CRITICAL_LENGTH]
        (when (<= l max-length)
          (when (and (<= (int (.charAt id l)) l)
                     (or (nil? lower-bound)
                         (let [c (ValueRangeKeys/comparePrefix id l lower-bound)]
                           (or (pos? c) (and (zero? c) inclusive)))))
            (let [d (subs id 0 l)]
              (.remember this d)
              (when-let [rh (.lookup this d)]
                (when (.hasKey this (concat-bytes prefix d rh))
                  (when-not pending
                    (set! pending (ArrayDeque.)))
                  (.add pending (ih/from-resource-handle rh))))))
          (recur (inc l))))))

  (keysApart [this handle shared]
    (let [id (ih/id handle)
          length (.length ^String id)]
      (if (and (critical? id) (<= length shared)
               (= length (ValueRangeKeys/byteAt (.key range) (+ (alength prefix) length))))
        (if-let [rh (.lookup this id)]
          (if (.hasKey this (concat-bytes prefix id rh))
            (ih/union handle (ih/from-resource-handle rh))
            handle)
          handle)
        handle)))

  (position [this lower-bound inclusive]
    (loop []
      (if-not (.inRange range)
        (set! current nil)
        (let [key-id (ValueRangeKeys/id (.key range))]
          (if (before-lower-bound? key-id lower-bound inclusive)
            (do (.checkSkipped this lower-bound)
                (.nextKey range)
                (recur))
            (let [handle (.groupKeys this (ValueRangeKeys/indexHandle key-id (.key range)))
                  id key-id
                  shared (long (if (and (.inRange range)
                                        (<= ValueRangeKeys/MIN_CRITICAL_LENGTH
                                            (.length ^String id)))
                                 (ValueRangeKeys/commonPrefixLength
                                  (.key range) (alength prefix) id)
                                 0))]
              (when (critical? id) (.remember this id))
              (if (< shared ValueRangeKeys/MIN_CRITICAL_LENGTH)
                (set! current handle)
                (do (.examineCandidates this id shared lower-bound inclusive)
                    (let [handle (.keysApart this handle shared)]
                      (when saved-key
                        (.seek range saved-key)
                        (set! saved-key nil))
                      (if (and pending (not (.isEmpty pending)))
                        (do (.add pending handle)
                            (set! current (.poll pending)))
                        (set! current handle)))))))))))

  IndexHandleCursor
  (current [_]
    current)

  (next [this]
    (when current
      (if (and pending (not (.isEmpty pending)))
        (set! current (.poll pending))
        (.position this (ih/id current) false))))

  (advance [this id]
    (when (and current (neg? (compare (ih/id current) id)))
      (set! target id)
      (when pending
        (while (and (not (.isEmpty pending))
                    (neg? (compare (ih/id (.peek pending)) id)))
          (.poll pending)))
      (if (and pending (not (.isEmpty pending)))
        (set! current (.poll pending))
        (do (.advanceTo range id value-range-compare-id max-skips)
            (.position this id true)))))

  (close [_]
    (.close range)))

(defn- open-value-range
  ([max-skips db tid column-family ^bytes prefix]
   (let [leaf (ValueRangeLeaf. (open-range db column-family prefix prefix) db tid
                               prefix max-skips nil nil nil nil nil)]
     (positioned leaf #(.position leaf nil false))))
  ([max-skips db tid column-family ^bytes prefix start-id]
   (let [leaf (ValueRangeLeaf. (open-range db column-family prefix
                                           (concat-bytes prefix start-id))
                               db tid prefix max-skips nil nil start-id nil nil)]
     (positioned leaf #(.position leaf start-id true)))))

(defn value-range-coll-with-skips
  "Like `value-range-coll` but steps over at most `max-skips` keys before it
  seeks when it advances."
  ([max-skips db tid column-family prefix]
   (coll #(open-value-range max-skips db tid column-family prefix)))
  ([max-skips db tid column-family prefix start-id]
   (coll #(open-value-range max-skips db tid column-family prefix start-id))))

(defn value-range-coll
  "Returns a cursor collection of the index handles of the keys of
  `column-family` starting with `prefix`, grouped by id and ordered by id,
  starting at `start-id` (optional).

  The keys have to end with `id | size(id) | hash-prefix`, like the keys of the
  SearchParamValueResource and the CompartmentSearchParamValueResource index,
  and `prefix` has to end with the value and a null byte.

  Returns critical ids, of 45 to 63 characters, in id order as well, also where
  their keys come after keys of ids continuing them (#4791). Looks up the
  resource handles of such ids, which are of type `tid`, in `db`. The index
  handle of such an id holds only the hash prefix of its current version.

  Throws a fault if the keys are in an order these rules don't account for."
  ([db tid column-family prefix]
   (value-range-coll-with-skips max-sequential-skips db tid column-family
                                prefix))
  ([db tid column-family prefix start-id]
   (value-range-coll-with-skips max-sequential-skips db tid column-family
                                prefix start-id)))

(defn- start-index
  "Returns the index of the first of the sorted `ids` at or after `start-id`."
  ^long [^objects ids start-id]
  (let [j (Arrays/binarySearch ids start-id)]
    (if (neg? j) (- (inc j)) j)))

(definterface IdsLeafImpl
  (^void position []))

(deftype IdsLeaf [resource-handle ^objects ids
                  ^:unsynchronized-mutable i
                  ^:unsynchronized-mutable current]
  IdsLeafImpl
  (position [_]
    (loop []
      (let [index (long i)]
        (if (< index (alength ids))
          (if-let [handle (resource-handle (aget ids index))]
            (set! current (ih/from-resource-handle handle))
            (do (set! i (inc index))
                (recur)))
          (set! current nil)))))

  IndexHandleCursor
  (current [_]
    current)

  (next [this]
    (when current
      (set! i (inc (long i)))
      (.position this)))

  (advance [this id]
    (when (and current (neg? (compare (ih/id current) id)))
      (set! i (start-index ids id))
      (.position this)))

  (close [_]))

(defn- sorted-ids ^objects [ids]
  (doto (to-array (distinct ids)) (Arrays/sort)))

(defn ids-coll
  "Returns a cursor collection of the index handles of the resource handles
  the function `resource-handle` returns for `ids`, ordered by id, starting at
  `start-id` (optional).

  The function `resource-handle` gets an id and returns the resource handle of
  the existing resource with that id or nil. It's called for each id the
  cursor stops at. Advancing skips ids without calling it."
  ([resource-handle ids]
   (let [ids (sorted-ids ids)]
     (coll #(doto (IdsLeaf. resource-handle ids 0 nil) (.position)))))
  ([resource-handle ids start-id]
   (let [ids (sorted-ids ids)
         start (start-index ids start-id)]
     (coll #(doto (IdsLeaf. resource-handle ids start nil) (.position))))))

(defn- suffix-id
  "Returns the id in the key `kb`, which has position zero, from `start` up to
  `end-size` bytes before its end. Leaves the position of `kb` at zero."
  ^String [^ByteBuffer kb ^long start ^long end-size]
  (bb/set-position! kb start)
  (let [id (bb/get-iso-8859-1-string! kb (- (bb/limit kb) start end-size))]
    (bb/set-position! kb 0)
    id))

(defn- suffix-id-compare
  "Returns a function comparing the id of a key, which it reads with
  `suffix-id` with `start` and `end-size`, with another id."
  [^long start ^long end-size]
  (fn [kb id]
    (compare (suffix-id kb start end-size) id)))

(definterface ListItemLeafImpl
  (^void position []))

(deftype ListItemLeaf [^KeyRange range rao-iter resource-handle tid
                       ^long prefix-length compare-id
                       ^:unsynchronized-mutable current]
  ListItemLeafImpl
  (position [_]
    (loop []
      (if (.inRange range)
        (let [^String id (suffix-id (.key range) prefix-length 0)
              handle (when (pos? (.length id))
                       (resource-handle tid id))]
          (.nextKey range)
          (if (and handle (not (rh/deleted? handle)))
            (set! current (ih/from-resource-handle handle))
            (recur)))
        (set! current nil))))

  IndexHandleCursor
  (current [_]
    current)

  (next [this]
    (when current
      (.position this)))

  (advance [this id]
    (when (and current (neg? (compare (ih/id current) id)))
      (.advanceTo range id compare-id max-sequential-skips)
      (.position this)))

  (close [_]
    (try
      (.close range)
      (finally
        (.close ^AutoCloseable rao-iter)))))

(defn- open-list-item [db tid ^bytes prefix ^bytes seek-key]
  (let [range (open-range db :resource-value-index prefix seek-key)
        rao-iter (try
                   (kv/new-iterator (:snapshot db) :resource-as-of-index)
                   (catch Throwable e
                     (.close range)
                     (throw e)))
        leaf (ListItemLeaf. range rao-iter (rao/resource-handle-fn db rao-iter)
                            tid (alength prefix)
                            (suffix-id-compare (alength prefix) 0) nil)]
    (positioned leaf #(.position leaf))))

(defn list-item-coll
  "Returns a cursor collection of the index handles of the existing resources
  of type `tid` in `db` whose ids end the keys of the ResourceSearchParamValue
  index starting with `prefix`, ordered by id, starting at `start-id`
  (optional).

  The `prefix` ends with `tid`, so that the keys end with the ids of the
  referenced resources, like the keys of the items of a list. Looks up the
  resource handle of each id it stops at with an iterator of its own."
  ([db tid prefix]
   (coll #(open-list-item db tid prefix prefix)))
  ([db tid prefix start-id]
   (coll #(open-list-item db tid prefix (concat-bytes prefix start-id)))))

(defn- emitted-rf
  "A reducing function returning true for every input, which records that a
  filter-like transducer emitted its input."
  ([result] result)
  ([_ _] true))

(definterface TypeListLeafImpl
  (resourceHandle [^String id])
  (^void position []))

(deftype TypeListLeaf [^KeyRange range db ^long tid ^long prefix-length
                       filter-rf compare-id ^ByteBuffer vb
                       ^:unsynchronized-mutable current]
  TypeListLeafImpl
  (resourceHandle [_ id]
    (let [{:keys [t since-t]} db
          t (long t)
          since-t (long since-t)]
      (loop [handle nil]
        (if (and (.inRange range)
                 (= id (suffix-id (.key range) prefix-length codec/t-size)))
          (let [handle (or handle
                           (let [kb (.key range)
                                 key-t (long (read-t! kb (- (.limit kb) codec/t-size)))]
                             (when (and (< since-t key-t) (<= key-t t))
                               (.readValue range vb)
                               (rh/resource-handle! tid id key-t t vb))))]
            (.nextKey range)
            (recur handle))
          handle))))

  (position [this]
    (loop []
      (if (.inRange range)
        (let [handle (.resourceHandle this (suffix-id (.key range) prefix-length
                                                      codec/t-size))]
          (if (and handle (not (rh/deleted? handle)) (true? (filter-rf nil handle)))
            (set! current (ih/from-resource-handle handle))
            (recur)))
        (set! current nil))))

  IndexHandleCursor
  (current [_]
    current)

  (next [this]
    (when current
      (.position this)))

  (advance [this id]
    (when (and current (neg? (compare (ih/id current) id)))
      (.advanceTo range id compare-id max-sequential-skips)
      (.position this)))

  (close [_]
    (try
      (filter-rf nil)
      (finally
        (.close range)))))

(defn- type-list-prefix ^bytes [tid]
  (-> (bb/allocate codec/tid-size) (bb/put-int! tid) (bb/array)))

(defn- open-type-list-range
  "Opens the key range of the type list leaf like `open-range`. Completes
  `filter-rf` if that throws, adding an exception of the completion as
  suppressed."
  [db filter-rf prefix seek-key]
  (try
    (open-range db :resource-as-of-index prefix seek-key)
    (catch Throwable e
      (try
        (filter-rf nil)
        (catch Throwable t
          (.addSuppressed e t)))
      (throw e))))

(defn- open-type-list [db tid xform ^bytes prefix ^bytes seek-key]
  (let [filter-rf (xform emitted-rf)
        leaf (TypeListLeaf. (open-type-list-range db filter-rf prefix seek-key)
                            db tid (alength prefix) filter-rf
                            (suffix-id-compare (alength prefix) codec/t-size)
                            (bb/allocate rao/max-value-size) nil)]
    (positioned leaf #(.position leaf))))

(defn type-list-coll
  "Returns a cursor collection of the index handles of the current versions of
  the resources of type `tid` in `db` that the filter-like transducer `xform`
  passes, ordered by id, starting at `start-id` (optional).

  Reads the resource handles from the ResourceAsOf index like the type list
  does and applies `xform` to the resource handle of each id it stops at.
  Completes `xform` when the cursor is closed."
  ([db tid xform]
   (let [prefix (type-list-prefix tid)]
     (coll #(open-type-list db tid xform prefix prefix))))
  ([db tid xform start-id]
   (let [prefix (type-list-prefix tid)]
     (coll #(open-type-list db tid xform prefix (concat-bytes prefix start-id))))))
