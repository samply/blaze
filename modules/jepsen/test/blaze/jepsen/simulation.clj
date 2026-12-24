(ns blaze.jepsen.simulation
  "Simulates threads working concurrently on one patient of a server, which can
  have a bug."
  (:require
   [knossos.model :as model])
  (:import
   [java.util Random]
   [knossos.model Model]))

(set! *warn-on-reflection* true)

(def ^:private ^:const bug-rate
  "The probability that an operation is affected by the bug."
  0.15)

(defn- update-patient [patient t entries]
  (assoc patient :last-change t :entries entries :previous (:entries patient)))

(defn- write [{:keys [last-t] {:keys [entries]} :patient :as server} {:keys [value] :as op}]
  (let [t (inc last-t)]
    [(-> (assoc server :last-t t)
         (update :patient update-patient t (cons [t value] entries)))
     (assoc op :version t)]))

(defn- reset [{:keys [last-t] {:keys [entries last-change]} :patient :as server} op bug]
  (let [t (inc last-t)]
    (cond
      (= :ignored-reset bug)
      [(assoc server :last-t t) (assoc op :version t)]

      (next entries)
      [(-> (assoc server :last-t t)
           (update :patient update-patient t (take 1 entries)))
       (assoc op :version t)]

      :else
      [server (assoc op :version (or last-change 0))])))

(defn- visible-entries [{:keys [entries previous]} bug]
  (case bug
    :stale-read previous
    :undone-reset (if (< (count entries) (count previous)) previous entries)
    :early-reset (take 1 entries)
    :lost-version (if (< 2 (count entries))
                    (cons (first entries) (drop 2 entries))
                    entries)
    entries))

(defn- read-patient [{:keys [patient]} op kinds bug]
  (let [entries (visible-entries patient bug)]
    (if (= :register kinds)
      (let [[version value] (or (first entries) [0 nil])]
        (assoc op :version version :value value))
      (assoc op :versions (mapv first entries) :value (mapv second entries)))))

(defn- execute
  "Returns a tuple of the new server and the result of `op`."
  [server {:keys [f] :as op} kinds bug]
  (case f
    :write (write server op)
    :reset (reset server op bug)
    :read [server (read-patient server op kinds bug)]))

(defn- new-op [^Random random kinds reset-rate process value]
  (let [f (cond
            (and (= :history kinds) (< (.nextDouble random) reset-rate)) :reset
            (.nextBoolean random) :read
            :else :write)]
    {:process process :f f :value (when (= :write f) value)}))

(defn history
  "Returns the operations of `threads` threads executing `num-ops` requests.

  At each step, a random thread invokes a request, has it executed by the server
  or receives its result. The `kinds` are either `:register` for reads of the
  newest version or `:history` for reads of all versions and resets. The `bug`
  affects random operations. The same `seed` gives the same history."
  [{:keys [kinds bug seed threads num-ops reset-rate] :or {reset-rate 0.1}}]
  (let [random (Random. seed)
        bug! #(when (and bug (< (.nextDouble random) bug-rate)) bug)]
    (loop [server {:last-t 0} running {} num-invoked 0 history []]
      (let [process (long (.nextInt random threads))
            {:keys [state op]} (running process)
            index (long (count history))
            append #(conj history (assoc op :type % :index index :time index))]
        (cond
          (and (= num-ops num-invoked) (empty? running))
          history

          (= :invoked state)
          (let [[server op] (execute server op kinds (bug!))]
            (recur server (assoc running process {:state :executed :op op})
                   num-invoked history))

          (= :executed state)
          (recur server (dissoc running process) num-invoked (append :ok))

          (= num-ops num-invoked)
          (recur server running num-invoked history)

          :else
          (let [op (new-op random kinds reset-rate process num-invoked)]
            (recur server (assoc running process {:state :invoked :op op})
                   (inc num-invoked)
                   (conj history (assoc op :type :invoke :index index :time index)))))))))

(defn- result-values
  "Returns a map of the index of each invocation in `history` to the value of its
  completion."
  [history]
  (-> (reduce
       (fn [{:keys [running] :as ret} {:keys [type process index value]}]
         (if (= :invoke type)
           (assoc-in ret [:running process] index)
           (assoc-in ret [:values (running process)] value)))
       {:running {} :values {}}
       history)
      :values))

(defn knossos-history
  "Converts `history` for Knossos, which doesn't know versions and needs the
  results of reads at their invocation as well."
  [history]
  (let [values (result-values history)]
    (mapv
     (fn [{:keys [index] :as op}]
       (-> (select-keys op [:process :type :f :value])
           (assoc :value (get values index (:value op)))))
     history)))

(defrecord History [values]
  Model
  (step [model {:keys [f value]}]
    (case f
      :write (->History (cons value values))
      :reset (->History (take 1 values))
      :read (if (= (seq values) (seq value))
              model
              (model/inconsistent (str (pr-str values) "≠" (pr-str value)))))))

(defn history-model
  "Returns the Knossos model of a patient with all its versions."
  []
  (->History nil))

(defn register-model
  "Returns the Knossos model of a patient with its newest version."
  []
  (model/register))
