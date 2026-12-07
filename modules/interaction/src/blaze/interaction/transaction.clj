(ns blaze.interaction.transaction
  "FHIR batch/transaction interaction.

  https://www.hl7.org/fhir/http.html#transaction"
  (:refer-clojure :exclude [str])
  (:require
   [blaze.anomaly :as ba :refer [if-ok when-ok]]
   [blaze.async.comp :as ac :refer [do-sync]]
   [blaze.coll.core :as coll]
   [blaze.db.api :as d]
   [blaze.fhir.spec.type :as type]
   [blaze.handler.fhir.util :as fhir-util]
   [blaze.handler.util :as handler-util]
   [blaze.interaction.transaction.bundle :as bundle]
   [blaze.interaction.util :as iu]
   [blaze.luid :as luid]
   [blaze.module :as m]
   [blaze.rest-api :as-alias rest-api]
   [blaze.spec]
   [blaze.util :refer [str]]
   [blaze.validator :as validator]
   [blaze.validator.spec]
   [blaze.value-set-expander.spec]
   [clojure.spec.alpha :as s]
   [cognitect.anomalies :as anom]
   [integrant.core :as ig]
   [reitit.core :as reitit]
   [reitit.ring]
   [ring.util.response :as ring]
   [taoensso.timbre :as log]))

(set! *warn-on-reflection* true)

(def ^:private transaction-interactions
  "The interactions of write requests, that are executed as transaction
  operations."
  #{"create" "update" "delete" "conditional-delete-type"
    "delete-history-version"})

(defn- unsupported-request-anom [{{:keys [method url]} :request} idx]
  (ba/unsupported
   (format "Unsupported %s request URL `%s` in transactions." (:value method)
           (:value url))
   :fhir/issue "not-supported"
   :fhir.issue/expression (format "Bundle.entry[%d].request.url" idx)))

(defn- check-transaction-entry
  "Returns the validated `entry` if it can be executed in a transaction.
  Otherwise returns an anomaly.

  Read requests are executed by the batch handler after the transaction. Write
  requests have to have an interaction that is executed as transaction
  operation."
  [{{:keys [method]} :request ::fhir-util/keys [interaction] :as entry} idx]
  (if (or (= "GET" (:value method)) (transaction-interactions interaction))
    entry
    (unsupported-request-anom entry idx)))

(defn- check-entry [router idx entry]
  (when-ok [entry (fhir-util/validate-entry router idx entry)]
    (check-transaction-entry entry idx)))

(defn- check-entries [batch-handler entries]
  (transduce
   (comp (map-indexed (partial check-entry (reitit.ring/get-router batch-handler)))
         (halt-when ba/anomaly?))
   conj
   []
   entries))

(defn- prepare-entry [res {{:keys [method]} :request :as entry}]
  (case (:value method)
    "POST"
    (let [entry (update entry :resource assoc :id (luid/head (::luid/generator res)))]
      (-> (update res ::luid/generator luid/next)
          (update :entries conj entry)))

    (update res :entries conj entry)))

(defn- check-and-prepare-bundle
  "Checks the bundle and returns its entries.

  Returns an anomaly in case of errors."
  [{:keys [batch-handler] :as context}
   {resource-type :fhir/type :keys [type] entries :entry :as bundle}]
  (let [type (:value type)]
    (cond
      (nil? bundle)
      (ba/incorrect
       "Missing Bundle."
       :fhir/issue "invalid")

      (not= :fhir/Bundle resource-type)
      (ba/incorrect
       (format "Expected a Bundle resource but got a %s resource."
               (name resource-type))
       :fhir/issue "value")

      (not (#{"batch" "transaction"} type))
      (ba/incorrect
       (format "Expected a Bundle type of batch or transaction but was `%s`." type)
       :fhir/issue "value")

      :else
      (if (= "transaction" type)
        (when-ok [entries (check-entries batch-handler entries)]
          (-> (reduce
               prepare-entry
               {::luid/generator (m/luid-generator context) :entries []}
               entries)
              :entries))
        entries))))

(defmulti build-response-entry
  "Builds the response entry of `request-entry` using the `db` after the
  transaction."
  {:arglists '([context idx entry])}
  (fn [_ _ {{:keys [method]} :request}] (:value method)))

(defn- location [context type id vid]
  (fhir-util/versioned-instance-url context type id vid))

(defn- created-entry
  [{:blaze/keys [db] :as context} type {:keys [id] :as handle}]
  (let [tx (d/tx db (:t handle))
        vid (str (:blaze.db/t tx))]
    {:fhir/type :fhir.Bundle/entry
     :response
     {:fhir/type :fhir.Bundle.entry/response
      :status #fhir/string "201"
      :location (type/uri (location context type id vid))
      :etag (type/string (str "W/\"" vid "\""))
      :lastModified (handler-util/instant tx)}}))

(defn- noop-entry [db handle]
  (let [tx (d/tx db (:t handle))
        vid (str (:blaze.db/t tx))]
    {:fhir/type :fhir.Bundle/entry
     :response
     {:fhir/type :fhir.Bundle.entry/response
      :status #fhir/string "200"
      :etag (type/string (str "W/\"" vid "\""))
      :lastModified (handler-util/instant tx)}}))

(defn- resource-content-not-found-msg [{:blaze.db/keys [resource-handle]}]
  (format "The transaction was successful but the resource content of `%s/%s` with hash `%s` was not found during response creation."
          (name (:fhir/type resource-handle)) (:id resource-handle)
          (:hash resource-handle)))

(defn- resource-content-not-found-anom [e]
  (assoc e
         ::anom/category ::anom/fault
         ::anom/message (resource-content-not-found-msg e)
         :fhir/issue "incomplete"))

(defn- pull [db handle]
  (-> (d/pull db handle)
      (ac/exceptionally resource-content-not-found-anom)))

(defn- matching-handle
  "Returns the handle of the resource matching the conditional clauses of the
  create operation of `entry`, which hold expanded value sets unlike the
  If-None-Exist of `entry`."
  {:arglists '([db type entry])}
  [db type {[_ _ clauses] :tx-op}]
  (when-ok [handles (d/type-query db type clauses)]
    (coll/first handles)))

(defmethod build-response-entry "POST"
  [{:blaze/keys [db] return-preference :blaze.preference/return :as context}
   _
   {{:fhir/keys [type] :keys [id]} :resource :as entry}]
  (let [type (name type)]
    ;; if the resource handle with `id` exists, it was created in the
    ;; transaction because a new id is created for POST requests
    (if-let [handle (d/resource-handle db type id)]
      (if (identical? :blaze.preference.return/representation return-preference)
        (do-sync [resource (pull db handle)]
          (assoc (created-entry context type handle) :resource resource))
        (ac/completed-future (created-entry context type handle)))
      (if-ok [handle (matching-handle db type entry)]
        (if (identical? :blaze.preference.return/representation return-preference)
          (do-sync [resource (pull db handle)]
            (assoc (noop-entry db handle) :resource resource))
          (ac/completed-future (noop-entry db handle)))
        ac/completed-future))))

(defn- update-entry
  [{:blaze/keys [db] :as context} type tx-op old-handle {:keys [id] :as handle}]
  (let [tx (d/tx db (:t handle))
        vid (str (:blaze.db/t tx))
        created (and (not (iu/keep? tx-op))
                     (or (nil? old-handle) (identical? :delete (:op old-handle))))]
    {:fhir/type :fhir.Bundle/entry
     :response
     (cond->
      {:fhir/type :fhir.Bundle.entry/response
       :status (type/string (if created "201" "200"))
       :etag (type/string (str "W/\"" vid "\""))
       :lastModified (handler-util/instant tx)}
       created
       (assoc :location (type/uri (location context type id vid))))}))

(defmethod build-response-entry "PUT"
  [{:blaze/keys [db] return-preference :blaze.preference/return :as context}
   _
   {{:fhir/keys [type] :keys [id]} :resource :keys [tx-op]}]
  (let [type (name type)
        [new-handle old-handle] (into [] (take 2) (d/instance-history db type id))]
    (if (identical? :blaze.preference.return/representation return-preference)
      (do-sync [resource (pull db new-handle)]
        (assoc (update-entry context type tx-op old-handle new-handle) :resource resource))
      (ac/completed-future (update-entry context type tx-op old-handle new-handle)))))

(defn- deleted-entry
  "Returns the response entry of a delete, which carries the version of the
  deletion."
  [db]
  (let [t (d/t db)]
    {:fhir/type :fhir.Bundle/entry
     :response
     {:fhir/type :fhir.Bundle.entry/response
      :status #fhir/string "204"
      :etag (type/string (str "W/\"" t "\""))
      :lastModified (handler-util/instant (d/tx db t))}}))

(def ^:private deleted-history-version-entry
  "The response entry of a delete history version, which carries no version,
  because the deletion doesn't create one."
  {:fhir/type :fhir.Bundle/entry
   :response
   {:fhir/type :fhir.Bundle.entry/response
    :status #fhir/string "204"}})

(defmethod build-response-entry "DELETE"
  [{:blaze/keys [db]} _ {::fhir-util/keys [interaction]}]
  (ac/completed-future
   (if (= "delete-history-version" interaction)
     deleted-history-version-entry
     (deleted-entry db))))

(defmethod build-response-entry "GET" [context idx entry]
  (fhir-util/execute-batch-entry context idx entry))

(defn- build-response-entries* [context entries]
  (into [] (map-indexed (partial build-response-entry context)) entries))

(defn- build-response-entries [context entries]
  (ac/all-values (build-response-entries* context entries)))

(defmulti process-entries
  "Processes `entries` according to the batch or transaction rules.

  In case of a batch bundle, returns a CompletableFuture that will complete with
  the response entries.

  In case of a transaction bundle, returns a CompletableFuture that will
  complete with the response entries or will complete exceptionally with an
  anomaly in case of errors."
  {:arglists '([context type entries])}
  (fn [_ type _] (:value type)))

(defmethod process-entries "batch"
  [context _ entries]
  (fhir-util/process-batch-entries context entries))

(defn- build-response-entries-fn [context entries]
  #(build-response-entries (assoc context :blaze/db %) entries))

(defn- tx-op-entry-indices
  "Returns the positions in `entries` of the entries with a transaction
  operation, in the order of their operations."
  [entries]
  (into [] (keep-indexed (fn [idx {:keys [tx-op]}] (when tx-op idx))) entries))

(defn- entry-expression [idx]
  (format "Bundle.entry[%d]" idx))

(defn- with-entry-expressions
  "Returns `anomaly` with the entries of `entries` as issue expressions, whose
  transaction operations it names under :blaze.db/tx-cmd-indices, if any."
  [entries {:blaze.db/keys [tx-cmd-indices] :as anomaly}]
  (cond-> anomaly
    tx-cmd-indices
    (assoc :fhir.issue/expression
           (mapv (comp entry-expression (tx-op-entry-indices entries))
                 tx-cmd-indices))))

(defn- transact* [{:keys [node] :as context} entries]
  (let [tx-ops (bundle/tx-ops entries)
        build-response-entries (build-response-entries-fn context entries)]
    (if (empty? tx-ops)
      (d/with-sync-db node build-response-entries)
      (-> (d/transact node tx-ops)
          (ac/exceptionally (partial with-entry-expressions entries))
          (ac/then-compose #(d/with-sync-db node % build-response-entries))))))

(defn- transact [{:keys [node value-set-expander] :as context} entries]
  (-> (bundle/expand-value-sets value-set-expander entries)
      (ac/then-compose
       (fn [entries]
         (d/with-db node #(ac/completed-future (bundle/assoc-tx-ops % entries)))))
      (ac/then-compose (partial transact* context))))

(defn- validate-entry-resource
  [validator {{:keys [method]} :request :keys [resource] :as entry}]
  (if (and resource (#{"POST" "PUT"} (:value method)))
    (do-sync [resource (validator/validate validator resource)]
      (assoc entry :resource resource))
    (ac/completed-future entry)))

(defn- validate-entry-resources
  "Validates the resources of all create/update `entries` with `validator` and
  returns a CompletableFuture that completes with the possibly tagged entries or
  completes exceptionally with an anomaly."
  [validator entries]
  (ac/all-values (mapv (partial validate-entry-resource validator) entries)))

(defn- process-transaction-entries [context entries]
  (ac/retry2 #(transact context entries)
             #(and (ba/conflict? %) (= "keep" (-> % :blaze.db/tx-cmd :op))
                   (nil? (:http/status %)))))

(defmethod process-entries "transaction"
  [{:keys [validator] :as context} _ entries]
  (if validator
    (-> (validate-entry-resources validator entries)
        (ac/then-compose (partial process-transaction-entries context)))
    (process-transaction-entries context entries)))

(defn- honored-return-preference
  "Returns the return preference of `headers` if the processing of a Bundle of
  `type` honors it, else nil.

  Transactions return no OperationOutcomes in their entries, so they don't
  honor the return preference `OperationOutcome`."
  [type headers]
  (let [return-preference (handler-util/preference headers "return")]
    (when-not (and (= "transaction" (:value type))
                   (identical? :blaze.preference.return/OperationOutcome return-preference))
      return-preference)))

(defn- process-context
  "Returns the context for processing a Bundle of `type`, holding the return
  preference of `request` only if the processing honors it."
  [context type {:keys [headers] :blaze/keys [base-url] ::reitit/keys [router]}]
  (let [return-preference (honored-return-preference type headers)]
    (cond->
     (assoc context
            :blaze/base-url base-url
            ::reitit/router router)
      return-preference
      (assoc :blaze.preference/return return-preference))))

(defn- process [{:keys [node] :as context} type entries]
  (if (= "batch" (:value type))
    (d/with-sync-db node
      #(process-entries (assoc context :blaze/db %) type entries))
    (process-entries context type entries)))

(defn- response-bundle [context type entries]
  {:fhir/type :fhir/Bundle
   :id (m/luid context)
   :type (type/code (str (:value type) "-response"))
   :entry entries})

(defn- bundle-response
  "Returns the response with the Bundle of `response-entries`, listing the
  return preference of the process `context`, which holds only an honored
  one, as applied."
  {:arglists '([context type response-entries])}
  [{return-preference :blaze.preference/return :as context} type response-entries]
  (cond-> (ring/response (response-bundle context type response-entries))
    return-preference
    (handler-util/append-applied-preference return-preference)))

(defmethod m/pre-init-spec :blaze.interaction/transaction [_]
  (s/keys :req-un [:blaze.db/node ::rest-api/batch-handler :blaze/clock :blaze/rng-fn
                   :blaze/value-set-expander]
          :opt-un [:blaze/validator]))

(defmethod ig/init-key :blaze.interaction/transaction [_ context]
  (log/info "Init FHIR transaction interaction handler")
  (fn [{{:keys [type] :as bundle} :body :as request}]
    (if-ok [entries (check-and-prepare-bundle context bundle)]
      (let [context (process-context context type request)]
        (do-sync [response-entries (if (empty? entries)
                                     (ac/completed-future [])
                                     (process context type entries))]
          (bundle-response context type response-entries)))
      ac/completed-future)))
