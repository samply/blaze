(ns blaze.db.api
  "Public Database API.

  A database node provides access to a set of database values.

  A database value is an immutable, indexed set of resources at a certain point
  in time `t`."
  (:refer-clojure :exclude [str])
  (:require
   [blaze.anomaly :refer [when-ok]]
   [blaze.async.comp :as ac]
   [blaze.db.impl.codec :as codec]
   [blaze.db.impl.index.resource-handle :as rh]
   [blaze.db.impl.protocols :as p]
   [blaze.db.node.protocols :as np]
   [blaze.util :refer [str]]
   [taoensso.timbre :as log]))

(defn with-db
  "Calls `f` with the database value at the current `t` of `node`.

  Does not communicate with the transaction log, nor block.

  The database value is valid only within a scope that ends when the
  CompletableFuture returned by `f` completes, either normally or
  exceptionally, or when `f` returns something else or throws. So `f` has to
  realize its results before its future completes. Reducible collections
  returned by database functions can't be reduced after the scope has ended.

  Returns a CompletableFuture that will complete with the result of the future
  returned by `f` after the scope has ended. Fails with the anomaly returned or
  thrown by `f` and with a fault if `f` returns neither a CompletableFuture nor
  an anomaly."
  [node f]
  (np/-with-db node f))

(defn with-sync-db
  "Used to coordinate with other nodes.

  When called without `t`, first syncs with the last `t` of the transaction log
  and then calls `f` with the database value guaranteed to include all
  transactions that were submitted at the time `with-sync-db` was called.
  Communicates with the transaction log.

  When called with `t`, waits until `t` is available and then calls `f` with
  the database value at exactly `t`. Does not communicate with the transaction
  log.

  The database value is valid only within a scope like the one of `with-db`.

  Returns a CompletableFuture that will complete with the result of the future
  returned by `f` after the scope has ended or will complete exceptionally if
  syncing fails. Fails with a busy anomaly if the database value isn't
  available within the sync timeout of `node`, without calling `f`. The sync
  timeout doesn't apply to `f`."
  ([node f]
   (np/-with-sync-db node f))
  ([node t f]
   (np/-with-sync-db node t f)))

(defn- submit-tx [node tx-ops permissions]
  (-> (np/-submit-tx node tx-ops permissions)
      (ac/then-compose #(np/-tx-result node %))))

(defn transact
  "Submits `tx-ops` (transaction operators) with the `permissions` of the
  caller to the central transaction log and waits for the transaction to commit
  on `node`.

  Without `permissions`, the transaction can't touch resources labelled with
  an AccessControl code, like the read-only tag. Only internal code may pass
  permissions (see `blaze.db.permissions`), and only in transactions whose
  resources Blaze generated itself. It must never pass them for a write
  carrying content from a client request.

  The collection of `tx-ops` has to be non-empty.

  A transaction operator can be one of the following:

  * [:create resource clauses?]
  * [:put resource precondition?]
  * [:delete type id]

  Returns a CompletableFuture that will complete with the `t` of the
  transaction in case of success or will complete exceptionally with an anomaly
  in case of a transaction error or other errors. Use `transact-then` to obtain
  the database value after the transaction. Fails with an unavailable
  anomaly if `node` is closed, because its indexing loop wouldn't pick the
  transaction up anymore. Fails with a busy anomaly if `node` already has the
  maximum number of transactions submitted but not yet indexed, before anything
  of the transaction is written."
  ([node tx-ops]
   (submit-tx node tx-ops nil))
  ([node tx-ops permissions]
   (submit-tx node tx-ops permissions)))

(defn transact-then
  "Submits `tx-ops` (transaction operators) with the `permissions` of the
  caller like `transact` and calls `f` with the database value at the `t` of
  the transaction after it committed on `node`.

  The rules of `transact` regarding `permissions` and `tx-ops` apply. The
  database value is valid only within a scope like the one of `with-db`.

  Returns a CompletableFuture that will complete with the result of the future
  returned by `f` after the scope has ended or will complete exceptionally with
  an anomaly in case of a transaction error, without calling `f`, or in case of
  other errors."
  ([node tx-ops f]
   (-> (transact node tx-ops)
       (ac/then-compose #(with-sync-db node % f))))
  ([node tx-ops permissions f]
   (-> (transact node tx-ops permissions)
       (ac/then-compose #(with-sync-db node % f)))))

(defn subscribe-changes!
  "Subscribes `subscriber` to the resource handles of `type` changed in each
  transaction on `node`, one onNext per transaction, in transaction order.

  The `name` identifies `subscriber` in the publishing lag metric and in log
  messages, so it should be the name of the component subscribing, like
  `job-scheduler`.

  Transactions committed before the subscription was created are never
  published. Because publishing can lag behind indexing, `subscriber` can still
  receive transactions committed shortly before it was subscribed. Transactions
  that didn't change resources of `type` are skipped.

  Each subscription has its own queue and its own thread, so `subscriber`
  receives the handles of `type` regardless of how many subscribers `type`
  already has and regardless of how fast the other subscribers consume.

  Subscribers receive onComplete after `node` was closed and onError if `node`
  failed or if their onNext throws. A subscriber that cancels its subscription
  is dropped, because it can't receive handles anymore.

  Closing `node` doesn't wait for a subscriber that doesn't consume. Nothing is
  delivered to `subscriber` after `node` was closed, so the transactions it
  didn't receive yet are dropped, logged as a warning, before it receives
  onComplete. Only a delivery already in progress still finishes.

  Throws if the onSubscribe method of `subscriber` throws. Nothing is subscribed
  then, so the caller doesn't continue with a subscription that never delivers
  anything. Throwing is the only way left to report that failure, because the
  reactive streams spec considers the subscription of a subscriber that throws
  in onSubscribe as cancelled, so it can't receive onError anymore. Because
  subscribing happens while the component owning `subscriber` is initialized,
  such an error fails the start of the system.

  Returns nil."
  [node type name subscriber]
  (np/-subscribe-changes! node type name subscriber))

(defn node
  "Returns the node of `db`."
  [db]
  (p/-node db))

(defn since
  "Returns the value of `db` since some `instant`, inclusive."
  [db instant]
  (p/-since db instant))

(defn since-t
  "Returns the value of `db` since some point `t`, inclusive."
  [db]
  (p/-since-t db))

(defn t
  "Returns the `t` of `db`."
  [db]
  (p/-t db))

(defn tx
  "Returns the transaction of `t`."
  [node-or-db t]
  (p/-tx node-or-db t))

;; ---- Instance-Level Functions ----------------------------------------------

(defn resource-handle
  "Returns the resource handle with `type` and `id` or nil if its resource never
  existed.

  On a since-db, returns nil as well if the resource wasn't changed after its
  `since-t`.

  Handles of deleted resources have an :op of :delete.

  Please use `pull` to obtain the full resource."
  [db type id]
  (log/trace "fetch resource handle of" (str type "/" id))
  (p/-resource-handle db (codec/tid type) id))

(defn resource-handle?
  "Returns `true` if `x` is a resource handle."
  [x]
  (rh/resource-handle? x))

(defn deleted?
  "Returns `true` if `resource-handle` is deleted."
  [resource-handle]
  (rh/deleted? resource-handle))

;; ---- Type-Level Functions --------------------------------------------------

(defn type-list
  "Returns a reducible collection of all resource handles of `type` in `db`.

  On a since-db, only the resource handles of resources changed after its
  `since-t` are returned.

  An optional `start-id` (inclusive) can be supplied.

  Please use `pull-many` to obtain the full resources."
  ([db type]
   (p/-type-list db (codec/tid type)))
  ([db type start-id]
   (p/-type-list db (codec/tid type) start-id)))

(defn type-total
  "Returns the number of all resources of `type` in `db`.

  This is O(1) instead of O(n) when counting the number of resources returned by
  `type-list`.

  Returns an unsupported anomaly on a since-db."
  [db type]
  (p/-type-total db (codec/tid type)))

(defn type-query
  "Returns a reducible collection of all resource handles of `type` in `db`
  matching `clauses`.

  A clause is a vector were the first element is a search param code and the
  following elements are values which are combined with logical or.

  Returns an anomaly if search parameters in clauses can't be resolved.

  An optional `start-id` (inclusive) can be supplied.

  Please use `pull-many` to obtain the full resources."
  ([db type clauses]
   (log/trace "Execute type query on" type)
   (when-ok [query (p/-compile-type-query db type clauses)]
     (p/-execute-query db query)))
  ([db type clauses start-id]
   (when-ok [query (p/-compile-type-query db type clauses)]
     (p/-execute-query db query start-id))))

(defn compile-type-query
  "Same as `type-query` but in a two-step process of pre-compilation and later
  execution by `execute-query`.

  Returns an anomaly if search parameters in clauses can't be resolved."
  [node-or-db type clauses]
  (p/-compile-type-query node-or-db type clauses))

(defn compile-type-query-lenient
  "Like `compile-type-query` but ignores clauses which refer to unknown search
  parameters.

  Returns an anomaly if search values are invalid."
  [node-or-db type clauses]
  (p/-compile-type-query-lenient node-or-db type clauses))

(defn compile-type-matcher
  "Returns a matcher that can be later used in `matcher-transducer` to obtain
  a transducer that will filter resource handles of `type` matching `clauses`.

  Returns an anomaly if search parameters in clauses can't be resolved."
  [node-or-db type clauses]
  (p/-compile-type-matcher node-or-db type clauses))

;; ---- System-Level Functions ------------------------------------------------

(defn system-list
  "Returns a reducible collection of all resource handles in `db`.

  On a since-db, only the resource handles of resources changed after its
  `since-t` are returned.

  An optional `start-type` (inclusive) and `start-id` (inclusive) can be
  supplied.

  Please use `pull-many` to obtain the full resources."
  ([db]
   (p/-system-list db))
  ([db start-type start-id]
   (p/-system-list db (codec/tid start-type) start-id)))

(defn system-total
  "Returns the number of all resources in `db`.

  Returns an unsupported anomaly on a since-db."
  [db]
  (p/-system-total db))

(defn system-query
  "Returns a reducible collection of all resource handles in `db` matching
  `clauses`.

  A clause is a vector were the first element is a search param code and the
  following elements are values which are combined with logical or.

  Returns an anomaly if search parameters in clauses can't be resolved.

  Please use `pull-many` to obtain the full resources."
  [db clauses]
  (when-ok [query (p/-compile-system-query db clauses)]
    (p/-execute-query db query)))

(defn compile-system-query
  "Same as `system-query` but in a two-step process of pre-compilation and later
  execution by `execute-query`.

  Returns an anomaly if search parameters in clauses can't be resolved."
  [node-or-db clauses]
  (p/-compile-system-query node-or-db clauses))

(defn compile-system-query-lenient
  "Same as `compile-system-query` but ignores unknown search parameters.

  Returns an anomaly if search values are invalid."
  [node-or-db clauses]
  (p/-compile-system-query-lenient node-or-db clauses))

(defn compile-system-matcher
  "Returns a matcher that can be later used in `matcher-transducer` to obtain
  a transducer that will filter resource handles matching `clauses`.

  Returns an anomaly if search parameters in clauses can't be resolved."
  [node-or-db clauses]
  (p/-compile-system-matcher node-or-db clauses))

;; ---- Compartment-Level Functions -------------------------------------------

(defn compartment-type-list
  "Returns a reducible collection of all resource handles of `type` in `db`
  linked to the compartment with `code` and `id`.

  The code is the code of the compartment not necessary the same as a resource
  type. One common compartment is `Patient`.

  Returns an anomaly if the compartment isn't supported.

  An optional `start-id` (inclusive) can be supplied.

  Example:

    (compartment-type-list db \"Patient\" \"0\" \"Observation\")

  Please use `pull-many` to obtain the full resources."
  ([db code id type]
   (when-ok [query (p/-compile-compartment-query db code type)]
     (p/-execute-compartment-query db query id)))
  ([db code id type start-id]
   (when-ok [query (p/-compile-compartment-query db code type)]
     (p/-execute-compartment-query db query id start-id))))

(defn compartment-query
  "Returns a reducible collection of all resource handles of `type` in `db`
  matching `clauses` linked to the compartment with `code` and `id`.

  The code is the code of the compartment not necessary the same as a resource
  type. One common compartment is `Patient`.

  A clause is a vector were the first element is a search param code and the
  following elements are values with are combined with logical or.

  Returns an anomaly if search parameters in clauses can't be resolved.

  An optional `start-id` (inclusive) can be supplied.

  Please use `pull-many` to obtain the full resources."
  ([db code id type clauses]
   (when-ok [query (p/-compile-compartment-query db code type clauses)]
     (p/-execute-compartment-query db query id)))
  ([db code id type clauses start-id]
   (when-ok [query (p/-compile-compartment-query db code type clauses)]
     (p/-execute-compartment-query db query id start-id))))

(defn compile-compartment-query
  "Same as `compartment-type-list` or `compartment-query` but in a two-step
  process of pre-compilation and later execution by
  `execute-compartment-query`, which takes the id of the resource defining the
  compartment (`code`).

  Returns an anomaly if search parameters in `clauses` can't be resolved."
  ([node-or-db code type]
   (p/-compile-compartment-query node-or-db code type))
  ([node-or-db code type clauses]
   (p/-compile-compartment-query node-or-db code type clauses)))

(defn compile-compartment-query-lenient
  "Like `compile-compartment-query` but ignores clauses which refer to unknown
  search parameters.

  Returns an anomaly if search values are invalid."
  [node-or-db code type clauses]
  (p/-compile-compartment-query-lenient node-or-db code type clauses))

(defn in-compartment?
  "Returns true if resources of `type` can be linked to compartments with `code`.

  The code is the code of the compartment not necessary the same as a resource
  type. One common compartment is `Patient`.

  Example:
    (in-compartment? node \"Patient\" \"Observation\") ;=> true
    (in-compartment? node \"Patient\" \"Medication\")  ;=> false"
  [node-or-db code type]
  (p/-in-compartment? node-or-db code type))

;; ---- Patient-Compartment-Level Functions -----------------------------------

(defn patient-compartment-last-change-t
  "Returns the `t` of last change of any resource in the patient compartment or
  nil if the patient has no resources."
  [db patient-id]
  (p/-patient-compartment-last-change-t db patient-id))

(defn patient-compartment-last-change-t-xf
  "Returns a transducer that receives Patient resource handles and emits
  `(f resource-handle t)` where `t` is the `t` of last change of any resource in
  the patient compartment or nil if the patient has no resources.

  Use this transducer instead of calling `patient-compartment-last-change-t` for
  many patients, because it keeps only one iterator open for all resource
  handles processed."
  [db f]
  (p/-patient-compartment-last-change-t-xf db f))

;; ---- Common Query Functions ------------------------------------------------

(defn count-query
  "Returns a CompletableFuture that will complete with the count of the
  matching resource handles or will complete exceptionally with an anomaly if
  no plan can be made for `query` on `db`."
  [db query]
  (p/-count-query db query))

(defn execute-query
  "Executes a pre-compiled `query` with `args` on `db`.

  You may optimize the query before running it, especially if plan to run it
  multiple times with different arguments.

  Returns a reducible collection of all matching resource handles or an
  anomaly in case of errors (for example, when a paging argument can't be
  resolved).

  See:
   * compile-type-query
   * compile-system-query

  Please use `pull-many` to obtain the full resources."
  {:arglists '([db query & args])}
  ([db query]
   (p/-execute-query db query))
  ([db query arg1]
   (p/-execute-query db query arg1))
  ([db query arg1 arg2]
   (p/-execute-query db query arg1 arg2)))

(defn execute-compartment-query
  "Executes a pre-compiled compartment `query` on `db` with `comp-id`, the id of
  the resource defining the compartment, optionally starting with `start-id`,
  the id of a resource inside the compartment.

  Returns a reducible collection of all matching resource handles or an
  anomaly in case of errors.

  See:
   * compile-compartment-query

  Please use `pull-many` to obtain the full resources."
  ([db query comp-id]
   (p/-execute-compartment-query db query comp-id))
  ([db query comp-id start-id]
   (p/-execute-compartment-query db query comp-id start-id)))

(defn explain-query
  "Returns the plan of `query` or an anomaly if no plan can be made for it on
  `db`."
  [db query]
  (p/-explain-query db query))

(defn query-clauses
  "Returns the clauses used in `query`."
  [query]
  (p/-query-clauses query))

(defn match-extension-fn
  "Returns a function of a resource matched by `query` that returns the
  extensions that should be added to its search entry or nil if there are none.

  Returns nil if no clause of `query` produces match extensions. An example of
  a match extension is the distance of a Location resource matched by the
  `near` search parameter.

  The returned function needs the complete resource content, because a subset
  of it might miss the elements the match extensions are computed from."
  [query]
  (p/-query-match-extension-fn query))

;; ---- Common Matcher Functions ----------------------------------------------

(defn matches?
  "Returns `true` if `resource-handle` matches `matcher` in `db`."
  [db matcher resource-handle]
  (transduce
   (p/-matcher-transducer db matcher)
   (fn ([r] r) ([_ _] true))
   false
   [resource-handle]))

(defn matcher-transducer
  "Returns a transducer of `matcher` which operates on `db`."
  [db matcher]
  (p/-matcher-transducer db matcher))

(defn matcher-clauses
  "Returns the clauses of `matcher`."
  [matcher]
  (p/-matcher-clauses matcher))

;; ---- Instance-Level History Functions --------------------------------------

(defn instance-history
  "Returns a reducible collection of the history of the resource with the given
  `type` and `id` starting as-of `db` in reverse chronological order.

  The history optionally starts at `start-t` which defaults to the `t` of `db`
  and ends at the `since-t` of `db` (exclusive).

  History entries are resource handles. Please use `pull-many` to obtain the
  full resources."
  ([db type id]
   (p/-instance-history db (codec/tid type) id nil))
  ([db type id start-t]
   (p/-instance-history db (codec/tid type) id start-t)))

(defn historic-resource-handle
  "Returns the resource handle of the version with `t` of the resource with
  `type` and `id` or nil if there is no such version in `db`.

  Returns only the version with exactly `t`, not the newest one at or before
  `t`. So returns nil if the resource didn't change at `t` or that version was
  deleted from the history.

  Handles of deleted resources have an :op of :delete."
  [db type id t]
  (p/-historic-resource-handle db (codec/tid type) id t))

(defn total-num-of-instance-changes
  "Returns the total number of changes (versions) of the resource with the given
  `type` and `id` starting as-of `db`.

  Only changes after the `since-t` of `db` are counted."
  [db type id]
  (p/-total-num-of-instance-changes db (codec/tid type) id))

;; ---- Type-Level History Functions ------------------------------------------

(defn type-history
  "Returns a reducible collection of the history of resources with the given
  `type` starting as-of `db` in reverse chronological order.

  The history optionally starts at `start-t` which defaults to the `t` of `db`
  and ends at the `since-t` of `db` (exclusive).

  History entries are resource handles. Please use `pull-many` to obtain the
  full resources."
  ([db type]
   (p/-type-history db (codec/tid type) nil nil))
  ([db type start-t]
   (p/-type-history db (codec/tid type) start-t nil))
  ([db type start-t start-id]
   (p/-type-history db (codec/tid type) start-t start-id)))

(defn total-num-of-type-changes
  "Returns the total number of changes (versions) of resources with the given
  `type` starting as-of `db`.

  Returns an unsupported anomaly on a since-db, because purges of versions
  created before its `since-t` make an exact number unavailable."
  [db type]
  (p/-total-num-of-type-changes db (codec/tid type)))

;; ---- System-Level History Functions ----------------------------------------

(defn system-history
  "Returns a reducible collection of the history of all resources starting as-of
  `db` in reverse chronological order.

  The history optionally starts at `start-t` which defaults to the `t` of `db`
  and ends at the `since-t` of `db` (exclusive).

  History entries are resource handles. Please use `pull-many` to obtain the
  full resources."
  ([db]
   (p/-system-history db nil nil nil))
  ([db start-t]
   (p/-system-history db start-t nil nil))
  ([db start-t start-type]
   (p/-system-history db start-t (some-> start-type codec/tid) nil))
  ([db start-t start-type start-id]
   (p/-system-history db start-t (some-> start-type codec/tid) start-id)))

(defn total-num-of-system-changes
  "Returns the total number of changes (versions) of resources starting as-of
  `db`.

  Returns an unsupported anomaly on a since-db, because purges of versions
  created before its `since-t` make an exact number unavailable."
  [db]
  (p/-total-num-of-system-changes db))

(defn changes
  "Returns a reducible collection of all resource handles changed at the `t` of
  `db`."
  [db]
  (p/-changes db))

;; ---- Include ---------------------------------------------------------------

(defn include
  "Returns a reducible collection of resource handles that are reachable from
  `resource-handle` by the search parameter with `code` and have a type of
  `target-type` (optional).

  The search parameter has to be of type reference.

  One example are Patients that are reachable from resource handle of type
  Observation by the search parameter with code subject."
  ([db resource-handle code]
   (p/-include db resource-handle code))
  ([db resource-handle code target-type]
   (p/-include db resource-handle code target-type)))

(defn rev-include
  "Returns a reducible collection of resource handles that point to
  `resource-handle` by the search parameter with `code` and have a type of
  `source-type`.

  The search parameter has to be of type reference.

  One example are Observations that point to resource handle of type Patient by
  the search parameter with code subject."
  [db resource-handle source-type code]
  (p/-rev-include db resource-handle source-type code))

(defn patient-everything
  "Returns a reducible collection of resource handles in the compartment of
  `patient-handle` including supporting resources like Practitioners,
  Medications, Locations, Organizations etc.

  The `patient-handle` itself is returned first."
  ([db patient-handle]
   (p/-patient-everything db patient-handle nil nil))
  ([db patient-handle start end]
   (p/-patient-everything db patient-handle start end)))

;; ---- Pull ------------------------------------------------------------------

(defn pull
  "Returns a CompletableFuture that will complete with the resource of
  `resource-handle` or an anomaly in case of errors.

  Optional, a content `variant` like :complete or :summary can be given in order
  to pull only a subset of data.

  Note: If an deleted resource is pulled, a stub with type, id and meta will be
  returned."
  ([node-or-db resource-handle]
   (p/-pull node-or-db resource-handle :complete))
  ([node-or-db resource-handle variant]
   (p/-pull node-or-db resource-handle variant)))

(defn pull-content
  "Returns a CompletableFuture that will complete with the resource content of
  `resource-handle` or an anomaly in case of errors.

  Compared to `pull`, the resource content doesn't contain :versionId and
  :lastUpdated in :meta and also not :blaze.db/t, :blaze.db/num-changes,
  :blaze.db/op and :blaze.db/tx in metadata."
  [node-or-db resource-handle]
  (p/-pull-content node-or-db resource-handle :complete))

(defn pull-many
  "Returns a CompletableFuture that will complete with a vector of all resources
  of all `resource-handles` in the same order.

  The following options are available:
  * :variant - which is either :complete or :summary
  * :elements - a list of top-level keys to return instead of all

  Certain mandatory and modifier elements are returned regardless of not being
  specified in :elements. In addition the resources are marked with the tag
  SUBSETTED if one of :variant :summary or :elements are given.

  Returns a failed CompletableFuture if one pull fails."
  {:arglists '([node-or-db resource-handles opts?])}
  ([node-or-db resource-handles]
   (p/-pull-many node-or-db resource-handles {}))
  ([node-or-db resource-handles opts]
   (p/-pull-many node-or-db resource-handles opts)))

(defn pull-fn
  "Returns a function that takes a single resource handle and returns a
  CompletableFuture of its resource.

  The same options as `pull-many` are available. They are processed once, so the
  returned function can be applied to many resource handles cheaply. This allows
  pulling resources individually, for example streaming them as their handles
  become available, without the batching overhead of `pull-many`.

  The returned future completes exceptionally with an anomaly if the resource
  content was not found.

  See: `pull-many`"
  {:arglists '([node-or-db opts?])}
  ([node-or-db]
   (p/-pull-fn node-or-db {}))
  ([node-or-db opts]
   (p/-pull-fn node-or-db opts)))

;; ---- (Re) Index ------------------------------------------------------------

(defn re-index-total
  "Returns the total number of resources to re-index for the search param with
  `search-param-url`, or an anomaly in case of errors."
  [db search-param-url]
  (p/-re-index-total db search-param-url))

(defn re-index
  "Indexes the first 10000 resources of the search param with `search-param-url`.

  Optionally starts at `start-type` and `start-id`.

  Returns a CompletableFuture that will complete with a map of:
  * :num-resources - the number of resources indexed
  * :next - the resource handle to continue with"
  ([db search-param-url]
   (p/-re-index db search-param-url))
  ([db search-param-url start-type start-id]
   (p/-re-index db search-param-url start-type start-id)))
