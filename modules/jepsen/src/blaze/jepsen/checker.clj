(ns blaze.jepsen.checker
  "Checks that concurrent operations on one patient are linearizable, that
  transactions over several patients are strictly serializable and that writes
  are applied only if their preconditions are met.

  Blaze orders all transactions by their logical time `t`, which is also the
  version of the patient they write. So the results of the operations contain the
  order in which they took effect. The checker verifies that this order fits
  real time and explains all results, without searching for another one.

  The following operations on one patient are supported. Their results contain:

   * :write - the :version written and its :value
   * :read  - either the newest :version, which is 0 if there is no patient, and
              its :value, or all :versions, newest first, and their values as
              :value
   * :reset - the :version, which is the `t` of the last change of the history
              after its old versions were deleted, or 0 if there is no patient

  The values of all writes have to be different.

  Operations on several patients have the format of `elle.rw-register`. Their
  :value is a vector of `[:w patient value]` or `[:r patient value]` tuples. In
  their results, :versions contains the version of each of these patients, which
  is 0 if there is no patient. Such an operation either only writes or only
  reads.

  Operations that look up resources and then write some of them, if the versions
  found are still the current ones, contain in their results:

   * :outcome  - :applied, :conflict if Blaze rejected the write, or :refused if
                 the client didn't send it
   * :expected - a map of resource to the version expected, unless refused
   * :version  - the version of the write, if applied
   * :changes  - a map of each resource changed to its new content, if applied"
  (:require
   [jepsen.checker :as checker]
   [jepsen.history :as h]
   [jepsen.tests.cycle.wr :as wr]))

(def ^:private max-num-examples
  "The maximum number of errors and failed operations in a result."
  10)

(defn- examples [coll]
  (into [] (take max-num-examples) coll))

(defn- ok-ops [client-ops]
  (filterv h/ok? client-ops))

(defn- all-ok?
  "Returns true if every invocation in `client-ops` has a successful completion."
  [client-ops]
  (= (count (filterv h/invoke? client-ops)) (count (ok-ops client-ops))))

(def ^:private failed-requests-result
  {:valid? :unknown
   :error "Can't check the order because of failed requests."})

(defn- errors-result [errors]
  (cond-> {:valid? (empty? errors)}
    (seq errors)
    (assoc :error-count (count errors) :errors (examples errors))))

;; ---- States ----------------------------------------------------------------

(defn- writes
  "Returns a map of version to the writes with that version."
  [ok-ops]
  (group-by :version (filterv (comp #{:write} :f) ok-ops)))

(defn- deleting-resets
  "Returns a map of each `t` at which versions were deleted to the resets
  returning it.

  These are all `t` returned by resets for which there is no write, except for 0,
  which stands for no patient."
  [writes ok-ops]
  (->> (filterv (comp #{:reset} :f) ok-ops)
       (group-by :version)
       (into {} (remove (fn [[version]]
                          (or (zero? version) (contains? writes version)))))))

(defn- change
  "Returns the entries of the patient after `op`, given the `entries` before."
  {:arglists '([entries op])}
  [entries {:keys [f version value]}]
  (case f
    :write (conj entries [version value])
    :reset (cond-> entries (next entries) (-> first list))))

(defn- states
  "Returns a sorted map of the `t` of each change to the state of the patient
  after it.

  A state is a list of [version value] entries, newest first."
  [writes resets]
  (->> (mapv (comp first val) (into writes resets))
       (sort-by :version)
       (reduce
        (fn [[states entries] {:keys [version] :as op}]
          (let [entries (change entries op)]
            [(assoc states version entries) entries]))
        [(sorted-map 0 ()) ()])
       (first)))

;; ---- Positions -------------------------------------------------------------

(defn- find-position
  "Returns the `t` of the earliest state in `states` which isn't before
  `min-position`, has `version` as its newest one and matches `pred`."
  [states min-position version pred]
  (->> (subseq states >= (max min-position version))
       (take-while (fn [[_ entries]] (= version (or (ffirst entries) 0))))
       (some (fn [[t entries]] (when (pred entries) t)))))

(defn- read-position
  [states min-position {:keys [version versions value] :as op}]
  (if (contains? op :versions)
    (find-position states min-position (or (first versions) 0)
                   (partial = (mapv vector versions value)))
    (find-position states min-position version
                   #(= value (second (first %))))))

(defn- reset-position [states min-position {:keys [version]}]
  (when (and (<= min-position version)
             (or (zero? version) (= 1 (count (get states version)))))
    version))

(defn- write-position [min-position {:keys [version]}]
  (when (< min-position version)
    version))

(defn- position
  "Returns the position of `op` in the order of the changes, or nil if there is
  none which isn't before `min-position` and explains the result of `op`."
  [states min-position {:keys [f] :as op}]
  (case f
    :write (write-position min-position op)
    :read (read-position states min-position op)
    :reset (reset-position states min-position op)))

(defn- order-error [min-position {:keys [f] :as op}]
  {:type (if (= :write f) :outdated-version :no-matching-state)
   :op op
   :min-position min-position})

(defn- positions
  "Assigns a position to each operation in `client-ops`.

  The minimum position of an operation is the greatest one of all operations
  completed before it was invoked. Returns a map of :errors, the operations
  without position, and :min-positions, the minimum positions by the index of the
  completion."
  [states client-ops]
  (-> (reduce
       (fn [{:keys [current running] :as ret} {:keys [type process index] :as op}]
         (if (= :invoke type)
           (assoc-in ret [:running process] current)
           (let [min-position (running process)
                 position (position states min-position op)]
             (cond-> (assoc-in ret [:min-positions index] min-position)
               position (update :current max position)
               (nil? position) (update :errors conj (order-error min-position op))))))
       {:current 0 :running {} :min-positions {} :errors []}
       client-ops)
      (select-keys [:errors :min-positions])))

;; ---- Errors ----------------------------------------------------------------

(defn- duplicate-version-errors [writes]
  (for [[version ops] writes
        :when (next ops)]
    {:type :duplicate-version :version version :ops (examples ops)}))

(defn- missing-reset-errors
  "Returns an error for each `t` returned by resets, none of which can have
  deleted the versions, because an operation completed before each of them has
  already seen the result."
  [resets min-positions]
  (for [[version ops] resets
        :when (every? #(<= version (min-positions (:index %))) ops)]
    {:type :missing-reset :version version :ops (examples ops)}))

(defn- nothing-deleted-errors
  "Returns an error for each `t` at which `resets` claim to have deleted versions,
  although there were no old ones."
  [states resets]
  (for [[version ops] resets
        :let [[[_ entries]] (rsubseq states < version)]
        :when (not (next entries))]
    {:type :nothing-deleted :version version :ops (examples ops)}))

(defn- errors [client-ops]
  (let [ok-ops (ok-ops client-ops)
        writes (writes ok-ops)
        resets (deleting-resets writes ok-ops)
        states (states writes resets)
        {:keys [errors min-positions]} (positions states client-ops)]
    (-> (into [] (duplicate-version-errors writes))
        (into errors)
        (into (missing-reset-errors resets min-positions))
        (into (nothing-deleted-errors states resets)))))

(defrecord VersionOrder []
  checker/Checker
  (check [_ _ history _]
    (let [client-ops (h/client-ops history)]
      (if (all-ok? client-ops)
        (errors-result (errors client-ops))
        failed-requests-result))))

(defn version-order
  "Returns a checker that is valid if the operations on one patient are
  linearizable in the order of their versions.

  The result is unknown if a request failed, because it's not known whether it
  was applied."
  []
  (->VersionOrder))

;; ---- Operations ------------------------------------------------------------

(defn- pair-ops
  "Returns tuples of the invocation and completion of each operation in
  `client-ops`. The completion is nil if there is none."
  [client-ops]
  (let [{:keys [running pairs]}
        (reduce
         (fn [{:keys [running] :as ret} {:keys [type process] :as op}]
           (if (= :invoke type)
             (assoc-in ret [:running process] op)
             (-> (update ret :pairs conj [(running process) op])
                 (update :running dissoc process))))
         {:running {} :pairs []}
         client-ops)]
    (into pairs (map (fn [[_ invocation]] [invocation nil])) running)))

(defn- avg-in-flight
  "Returns the average number of operations in flight between the first
  invocation and the last completion."
  [pairs]
  (let [pairs (filterv second pairs)]
    (if (seq pairs)
      (let [start (transduce (map (comp :time first)) min Long/MAX_VALUE pairs)
            end (transduce (map (comp :time second)) max 0 pairs)
            durations (map (fn [[invocation completion]]
                             (- (:time completion) (:time invocation))))]
        (/ (double (transduce durations + pairs)) (max 1 (- end start))))
      0.0)))

(defrecord Operations [kinds]
  checker/Checker
  (check [_ _ history _]
    (let [pairs (pair-ops (h/client-ops history))
          ok? (fn [[_ completion]] (some-> completion h/ok?))
          count-by-kind (frequencies (map (comp :f first) (filterv ok? pairs)))
          missing (into #{} (remove count-by-kind) kinds)
          failed (into [] (comp (remove ok?) (map (fn [[invocation completion]]
                                                    (or completion invocation))))
                       pairs)]
      {:valid? (if (and (empty? missing) (empty? failed)) true :unknown)
       :count count-by-kind
       :missing missing
       :failed-count (count failed)
       :failed (examples failed)
       :avg-in-flight (avg-in-flight pairs)})))

(defn operations
  "Returns a checker that is valid if every request was successful and there is
  at least one operation of each of `kinds`. Otherwise, the result is unknown.

  The result contains the number of successful operations of each kind and the
  average number of operations in flight."
  [kinds]
  (->Operations kinds))

;; ---- Failing Writes ----------------------------------------------------------

(defrecord FailingWrites []
  checker/Checker
  (check [_ _ history _]
    (let [ops (filterv (comp #{:failing-write} :f) history)
          rejected-count (count (filterv (comp #{:rejected} :value) ops))
          failed (filterv #(contains? % :error) ops)]
      {:valid? (if (and (pos? rejected-count) (empty? failed)) true :unknown)
       :rejected-count rejected-count
       :failed-count (count failed)
       :failed (examples failed)})))

(defn failing-writes
  "Returns a checker that is valid if there is at least one :failing-write of the
  nemesis and Blaze rejected all of them. Otherwise, the result is unknown."
  []
  (->FailingWrites))

;; ---- Outdated Versions -------------------------------------------------------

(defn- outdated-version-errors
  "Returns an error for each write with a version that isn't greater than all
  versions returned by operations completed before it was invoked.

  The function `write-version` returns the version of an operation that is a
  write or nil otherwise. The function `returned-versions` returns all versions
  the completion of an operation contains."
  [write-version returned-versions client-ops]
  (->> client-ops
       (reduce
        (fn [{:keys [current running] :as ret} {:keys [type process] :as op}]
          (if (= :invoke type)
            (assoc-in ret [:running process] current)
            (let [min-version (running process)
                  version (write-version op)]
              (cond-> (update ret :current #(apply max % (returned-versions op)))
                (and version (<= version min-version))
                (update :errors conj {:type :outdated-version :op op
                                      :min-version min-version})))))
        {:current 0 :running {} :errors []})
       :errors))

;; ---- Transactions ----------------------------------------------------------

(defn- write-txn? [{[[f]] :value}]
  (= :w f))

(defn- write-txn-version [{:keys [versions] :as op}]
  (when (write-txn? op)
    (apply min versions)))

(defn- write-txns [ok-ops]
  (filterv write-txn? ok-ops))

(defn- different-versions-errors [write-txns]
  (for [{:keys [versions] :as op} write-txns
        :when (not (apply = versions))]
    {:type :different-versions :op op}))

(defn- written-versions
  "Returns a map of `[patient value]` tuples to the version of their write."
  [write-txns]
  (into {}
        (mapcat (fn [{:keys [versions value]}]
                  (map (fn [version [_ patient value]] [[patient value] version])
                       versions value)))
        write-txns))

(defn- no-matching-write-errors
  "Returns an error for each patient read by `read-txns` with a value nobody wrote
  or with another version than the one of its write.

  A missing patient has no value and version 0."
  [write-txns read-txns]
  (let [written-versions (written-versions write-txns)]
    (for [{:keys [versions value] :as op} read-txns
          [version [_ patient value]] (map vector versions value)
          :when (not= version (if (nil? value) 0 (written-versions [patient value])))]
      {:type :no-matching-write :op op :patient patient :version version
       :value value})))

(defn- version-errors [client-ops]
  (let [ok-ops (ok-ops client-ops)
        write-txns (write-txns ok-ops)]
    (-> (into [] (different-versions-errors write-txns))
        (into (duplicate-version-errors (group-by (comp first :versions) write-txns)))
        (into (no-matching-write-errors write-txns (remove write-txn? ok-ops)))
        (into (outdated-version-errors write-txn-version :versions client-ops)))))

(defrecord Versions []
  checker/Checker
  (check [_ _ history _]
    (let [client-ops (h/client-ops history)]
      (if (all-ok? client-ops)
        (errors-result (version-errors client-ops))
        failed-requests-result))))

(defn versions
  "Returns a checker that is valid if the versions returned by operations on
  several patients fit their values and real time.

  It complements `strict-serializability`, which relies on the versions of the
  writes and ignores the ones of the reads. The result is unknown if a request
  failed."
  []
  (->Versions))

(defn- transaction-order
  "Returns a map of the index of the completion of each write to its `t`."
  [client-ops]
  (into {} (map (fn [{:keys [index] [t] :versions}] [index t]))
        (write-txns (ok-ops client-ops))))

(defn- elle-checker
  "Returns the checker of Elle using `transaction-order`.

  Disables plots, because without Graphviz they let the whole check fail."
  [transaction-order]
  (wr/checker
   {:consistency-models [:strict-serializable]
    :transaction-order transaction-order
    :max-plot-bytes 0}))

(defrecord StrictSerializability []
  checker/Checker
  (check [_ test history opts]
    (let [client-ops (h/client-ops history)]
      (if (all-ok? client-ops)
        (checker/check (elle-checker (transaction-order client-ops)) test history opts)
        failed-requests-result))))

(defn strict-serializability
  "Returns a checker that is valid if Elle finds no cycle in the dependencies
  between the operations on several patients, given the order of the writes by
  their `t`.

  The result is unknown if a request failed."
  []
  (->StrictSerializability))

;; ---- Preconditions -----------------------------------------------------------

(defn- applied? [{:keys [outcome]}]
  (= :applied outcome))

(defn- unmet-precondition-error [versions {:keys [expected] :as op}]
  (let [current (select-keys versions (keys expected))]
    (when (not= expected current)
      {:type :unmet-precondition :op op :current current})))

(defn- broken-invariant-error [invariant contents op]
  (when-not (invariant contents)
    {:type :broken-invariant :op op :contents contents}))

(defn- replay-errors
  "Applies `applied-ops` in the order of their versions.

  Returns an error for each of them that expected other versions than the current
  ones in the state right before it and for each that results in a state in which
  `invariant` doesn't hold."
  [invariant applied-ops]
  (->> (sort-by :version applied-ops)
       (reduce
        (fn [{:keys [versions] :as ret} {:keys [version changes] :as op}]
          (let [contents (merge (:contents ret) changes)]
            {:versions (into versions (map (fn [resource] [resource version])) (keys changes))
             :contents contents
             :errors (into (:errors ret)
                           (remove nil?)
                           [(unmet-precondition-error versions op)
                            (broken-invariant-error invariant contents op)])}))
        {:versions {} :contents {} :errors []})
       :errors))

(defn- invocation-indices
  "Returns a map of resource to a sorted map of each of its versions to the index
  of the invocation of the write that created it."
  [client-ops]
  (reduce
   (fn [ret [{:keys [index]} {:keys [version changes]}]]
     (reduce (fn [ret resource]
               (update ret resource (fnil assoc (sorted-map)) version index))
             ret (keys changes)))
   {}
   (filterv (comp applied? second) (pair-ops client-ops))))

(defn- needless-conflict-errors
  "Returns an error for each conflict without a reason.

  The reason is a newer version of one of the resources expected, created by a
  write that was invoked before the conflict was returned."
  [client-ops]
  (let [invocation-indices (invocation-indices client-ops)]
    (for [{:keys [index outcome expected] :as op} client-ops
          :when (and (= :conflict outcome)
                     (not-any?
                      (fn [[resource version]]
                        (some (fn [[_ invocation-index]] (< invocation-index index))
                              (some-> (invocation-indices resource) (subseq > version))))
                      expected))]
      {:type :needless-conflict :op op})))

(defn- applied-version [{:keys [version] :as op}]
  (when (applied? op)
    version))

(defn- seen-versions [{:keys [version expected]}]
  (cond-> (vals expected) version (conj version)))

(defn- precondition-errors [invariant client-ops]
  (let [applied-ops (filterv applied? client-ops)]
    (-> (into [] (duplicate-version-errors (group-by :version applied-ops)))
        (into (replay-errors invariant applied-ops))
        (into (outdated-version-errors applied-version seen-versions client-ops))
        (into (needless-conflict-errors client-ops)))))

(defrecord Preconditions [invariant]
  checker/Checker
  (check [_ _ history _]
    (let [client-ops (h/client-ops history)]
      (if (all-ok? client-ops)
        (errors-result (precondition-errors invariant client-ops))
        failed-requests-result))))

(defn preconditions
  "Returns a checker that is valid if each write was applied if and only if the
  versions it expected were the current ones and if `invariant` holds in the
  state after each write.

  The function `invariant` is called with a map of resource to its content. The
  result is unknown if a request failed."
  [invariant]
  (->Preconditions invariant))

(defrecord Outcomes [kinds]
  checker/Checker
  (check [_ _ history _]
    (let [count-by-kind (reduce (fn [ret {:keys [f outcome]}]
                                  (update-in ret [f outcome] (fnil inc 0)))
                                {} (filterv (comp kinds :f) (ok-ops history)))
          missing (into #{}
                        (remove (partial get-in count-by-kind))
                        (for [kind kinds outcome [:applied :conflict]]
                          [kind outcome]))]
      {:valid? (if (empty? missing) true :unknown)
       :count count-by-kind
       :missing missing})))

(defn outcomes
  "Returns a checker that is valid if at least one operation of each of `kinds`
  was applied and at least one had a conflict. Otherwise, the result is unknown,
  because without conflicts the test proves nothing."
  [kinds]
  (->Outcomes kinds))

;; ---- Checker ---------------------------------------------------------------

(defn checker
  "Returns a checker of the operations on one patient, combining `version-order`
  and `operations` with `kinds`."
  [kinds]
  (checker/compose
   {:version-order (version-order)
    :operations (operations kinds)}))

(defn transactions-checker
  "Returns a checker of operations on several patients, combining `versions`,
  `strict-serializability` and `operations` with `kinds`."
  [kinds]
  (checker/compose
   {:versions (versions)
    :strict-serializability (strict-serializability)
    :operations (operations kinds)}))

(defn preconditions-checker
  "Returns a checker of writes with preconditions, combining `preconditions` with
  `invariant`, `outcomes` with `kinds` and `operations` with `kinds` and
  `init-kind`, the kind of the operation that creates the resources."
  [kinds init-kind invariant]
  (checker/compose
   {:preconditions (preconditions invariant)
    :outcomes (outcomes kinds)
    :operations (operations (conj kinds init-kind))}))
