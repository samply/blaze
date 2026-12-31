(ns blaze.jepsen.transaction-simulation
  "Simulates threads writing and reading several patients of a server at once,
  which can have a bug.

  The histories have the format the checkers of transactions expect."
  (:import
   [java.util ArrayList Collection Collections Random]))

(set! *warn-on-reflection* true)

(def ^:private ^:const bug-rate
  "The probability that an operation is affected by the bug."
  0.1)

(def ^:private ^:const max-staleness
  "The maximum number of transactions an outdated state is behind."
  5)

(def ^:private empty-server
  "The states by the `t` of the transaction that created them.

  A state is a map of patient to a tuple of its version and value."
  {:last-t 0 :states (sorted-map 0 {})})

(defn- state-at [{:keys [states]} t]
  (val (first (rsubseq states <= t))))

(defn- current-state [{:keys [last-t] :as server}]
  (state-at server last-t))

(defn- outdated-state [{:keys [last-t] :as server} ^Random random]
  (state-at server (max 0 (- last-t (inc (.nextInt random max-staleness))))))

(defn- write-mops [state t mops]
  (reduce (fn [state [_ patient value]] (assoc state patient [t value])) state mops))

(defn- write
  "A partly visible write has a state of its own, half a `t` before the actual
  one, in which only the first patient is changed."
  [{:keys [last-t] :as server} {[mop :as mops] :value :as op} bug]
  (let [t (inc last-t)
        state (current-state server)
        visible-mops (cond-> mops (= :lost-change bug) (subvec 1))]
    [(cond-> (assoc server :last-t t)
       (= :partly-visible-write bug)
       (assoc-in [:states (- t 0.5)] (write-mops state t [mop]))
       true
       (assoc-in [:states t] (write-mops state t visible-mops)))
     (assoc op :versions (mapv (constantly t) mops))]))

(defn- states-to-read
  "Returns a sequence of the states from which each patient is read."
  [{:keys [last-t] :as server} bug random]
  (case bug
    :stale-read (repeat (outdated-state server random))
    :torn-read (cycle [(current-state server) (outdated-state server random)])
    :partly-visible-write (repeat (state-at server (- last-t 0.5)))
    (repeat (current-state server))))

(defn- read-result [bug [version value]]
  (case bug
    :wrong-version [(dec version) value]
    :unknown-value [version (- value)]
    [version value]))

(defn- read-patients [server {mops :value :as op} bug random]
  (let [results (mapv (fn [state [_ patient]]
                        (read-result bug (get state patient [0 nil])))
                      (states-to-read server bug random) mops)]
    (assoc op
           :versions (mapv first results)
           :value (mapv (fn [[f patient] [_ value]] [f patient value]) mops results))))

(defn- execute
  "Returns a tuple of the new server and the result of `op`."
  [server {:keys [f] :as op} bug random]
  (case f
    :write (write server op bug)
    :read [server (read-patients server op bug random)]))

(defn- random-patients
  "Returns 2 to `num-patients` patients in random order."
  [^Random random num-patients]
  (let [patients (ArrayList. ^Collection (range num-patients))]
    (Collections/shuffle patients random)
    (subvec (vec patients) 0 (+ 2 (.nextInt random (dec num-patients))))))

(defn- new-op [^Random random num-patients process value]
  (let [patients (random-patients random num-patients)]
    (if (.nextBoolean random)
      {:process process :f :write :value (mapv (fn [patient] [:w patient value]) patients)}
      {:process process :f :read :value (mapv (fn [patient] [:r patient nil]) patients)})))

(defn- first-ops
  "Returns the invocation and the completion of a write of all patients."
  [{:keys [num-patients]}]
  (let [op {:process 0 :f :write :value (mapv (fn [patient] [:w patient 1]) (range num-patients))}
        [server result] (write empty-server op nil)]
    [server [(assoc op :type :invoke :index 0 :time 0)
             (assoc result :type :ok :index 1 :time 1)]]))

(defn history
  "Returns the operations of `threads` threads executing `num-ops` requests after
  a first one that writes all patients.

  At each step, a random thread invokes a request, has it executed by the server
  or receives its result. The `bug` affects random operations. The same `seed`
  gives the same history."
  [{:keys [bug seed threads num-ops] :as opts}]
  (let [random (Random. seed)
        bug! #(when (and bug (< (.nextDouble random) bug-rate)) bug)
        [server ops] (first-ops opts)]
    (loop [server server running {} num-invoked 0 history ops]
      (let [process (long (.nextInt random threads))
            {:keys [state op]} (running process)
            index (long (count history))
            append #(conj history (assoc %1 :type %2 :index index :time index))]
        (cond
          (and (= num-ops num-invoked) (empty? running))
          history

          (= :invoked state)
          (let [[server op] (execute server op (bug!) random)]
            (recur server (assoc running process {:state :executed :op op})
                   num-invoked history))

          (= :executed state)
          (recur server (dissoc running process) num-invoked (append op :ok))

          (= num-ops num-invoked)
          (recur server running num-invoked history)

          :else
          (let [op (new-op random (:num-patients opts) process (+ 2 num-invoked))]
            (recur server (assoc running process {:state :invoked :op op})
                   (inc num-invoked) (append op :invoke))))))))

;; ---- Replay ----------------------------------------------------------------

(defn- replay-states
  "Returns a sorted map of `t` to the state after applying all writes up to it."
  [history]
  (->> (filterv (fn [{:keys [type f]}] (and (= :ok type) (= :write f))) history)
       (sort-by (comp first :versions))
       (reduce
        (fn [[states state] {[t] :versions mops :value}]
          (let [state (write-mops state t mops)]
            [(assoc states t state) state]))
        [(sorted-map 0 {}) {}])
       (first)))

(defn- matches? [state {:keys [versions value]}]
  (every? (fn [[version [_ patient value]]]
            (= [version value] (get state patient [0 nil])))
          (map vector versions value)))

(defn- replay-position
  "Returns the `t` of the earliest state not before `min-t` that explains the
  result of `op` or nil if there is none."
  [states min-t {:keys [f] [t] :versions :as op}]
  (if (= :write f)
    (when (< min-t t) t)
    (some (fn [[t state]] (when (matches? state op) t))
          (subseq states >= min-t))))

(defn replay-valid?
  "Returns true if a replay of the writes in the order of their `t` explains the
  results of all operations in `history` and fits real time.

  This is the version order checker for several patients. It serves as reference
  for the checkers of transactions."
  [history]
  (let [states (replay-states history)]
    (loop [[{:keys [type process] :as op} & ops] history current-t 0 min-ts {}]
      (cond
        (nil? op) true
        (= :invoke type) (recur ops current-t (assoc min-ts process current-t))
        :else (if-let [t (replay-position states (min-ts process) op)]
                (recur ops (long (max current-t t)) min-ts)
                false)))))
