(ns blaze.db.api-test
  "Main high-level test of all database API functions."
  (:require
   [blaze.anomaly :as ba :refer [when-ok]]
   [blaze.anomaly-spec]
   [blaze.async.comp :as ac]
   [blaze.async.comp-spec]
   [blaze.async.flow :as flow]
   [blaze.byte-string :as bs]
   [blaze.byte-string-builder :as bsb]
   [blaze.coll.core :as coll]
   [blaze.db.api :as d]
   [blaze.db.api-spec]
   [blaze.db.impl.bytes :as bytes]
   [blaze.db.impl.codec :as codec]
   [blaze.db.impl.codec.date :as codec-date]
   [blaze.db.impl.db-spec]
   [blaze.db.impl.index.resource-search-param-value-test-util :as r-sp-v-tu]
   [blaze.db.impl.index.search-param-value-resource-test-util :as sp-vr-tu]
   [blaze.db.kv :as kv]
   [blaze.db.kv.mem-spec]
   [blaze.db.node :as node]
   [blaze.db.node-spec]
   [blaze.db.node.duplicates :as dup]
   [blaze.db.node.resource-indexer :as resource-indexer]
   [blaze.db.node.tx-indexer.util :as tx-u]
   [blaze.db.permissions :as p]
   [blaze.db.resource-handle-cache :as rhc]
   [blaze.db.resource-store :as rs]
   [blaze.db.search-param-registry]
   [blaze.db.test-util :as dtu :refer [config internal-label internal-patient-0
                                       non-referential-integrity-config
                                       read-only-patient-0 read-only-tag
                                       read-only-tag-legacy transact-internal
                                       wait-for with-db with-system-data]]
   [blaze.db.tx-log :as tx-log]
   [blaze.db.tx-log-spec]
   [blaze.db.tx-log.local-spec]
   [blaze.fhir.hash :as hash]
   [blaze.fhir.spec.generators :as fg]
   [blaze.fhir.spec.type :as type]
   [blaze.fhir.spec.type.system :as system]
   [blaze.fhir.test-util :refer [structure-definition-repo]]
   [blaze.fhir.test-util.graph-definition :as g-tu]
   [blaze.metrics.core :as metrics]
   [blaze.module.test-util :refer [with-system]]
   [blaze.test-util :as tu :refer [given-failed-future satisfies-prop with-global-log-capture]]
   [blaze.time :as bt]
   [clojure.math.combinatorics :as combo]
   [clojure.spec.alpha :as s]
   [clojure.spec.test.alpha :as st]
   [clojure.string :as str]
   [clojure.test :as test :refer [are deftest is testing]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]
   [cognitect.anomalies :as anom]
   [integrant.core :as ig]
   [java-time.api :as time]
   [juxt.iota :refer [given]]
   [prometheus.alpha :as prom]
   [taoensso.timbre :as log])
  (:import
   [blaze.db.impl.query.type PatientTypeQuery]
   [com.google.common.base CaseFormat]
   [java.time Clock Instant]
   [java.util.concurrent Flow$Subscriber TimeUnit]))

(set! *warn-on-reflection* true)
(st/instrument)
(log/set-min-level! :trace)
(tu/set-default-locale-english!)                            ; important for the thousands separator in 10,000

(test/use-fixtures :each tu/fixture)

(def ^:private delayed-executor
  (ac/delayed-executor 1 TimeUnit/SECONDS))

(defmethod ig/init-key ::slow-resource-store [_ {:keys [resource-store]}]
  (reify rs/ResourceStore
    (-get [_ key]
      (-> (rs/get resource-store key)
          (ac/then-apply-async identity delayed-executor)))
    (-multi-get [_ keys]
      (-> (rs/multi-get resource-store keys)
          (ac/then-apply-async identity delayed-executor)))
    (-put [_ entries]
      (-> (rs/put! resource-store entries)
          (ac/then-apply-async identity delayed-executor)))))

(def ^:private slow-resource-store-system
  (merge-with
   merge
   config
   {:blaze.db/node
    {:resource-store (ig/ref ::slow-resource-store)}
    :blaze.db/resource-cache
    {:resource-store (ig/ref ::slow-resource-store)}
    ::node/resource-indexer
    {:resource-store (ig/ref ::slow-resource-store)}
    ::slow-resource-store
    {:resource-store (ig/ref ::rs/kv)}}))

(defmethod ig/init-key ::resource-store-failing-on-put [_ _]
  (reify rs/ResourceStore
    (-put [_ _]
      (ac/completed-future {::anom/category ::anom/fault}))))

(def ^:private resource-store-failing-on-put-system
  (merge-with
   merge
   config
   {:blaze.db/node
    {:resource-store (ig/ref ::resource-store-failing-on-put)}
    :blaze.db/resource-cache
    {:resource-store (ig/ref ::resource-store-failing-on-put)}
    ::node/resource-indexer
    {:resource-store (ig/ref ::resource-store-failing-on-put)}
    ::resource-store-failing-on-put {}}))

(deftest node-test
  (with-system [{:blaze.db/keys [node]} config]
    (with-db [db node]
      (is (identical? node (d/node db))))))

(defn- t-of [db]
  (ac/completed-future (d/t db)))

(deftest with-db-test
  (testing "calls f with the database value at the current t"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0"}]]]

      (is (= 1 @(d/with-db node t-of)))))

  (testing "returns the result of the future returned by f"
    (with-system [{:blaze.db/keys [node]} config]
      (is (= ::result @(d/with-db node (fn [_] (ac/completed-future ::result)))))))

  (testing "fails with the anomaly of the failed future returned by f"
    (with-system [{:blaze.db/keys [node]} config]
      (given-failed-future (d/with-db node (fn [_] (ac/completed-future (ba/fault "msg-163021"))))
        ::anom/category := ::anom/fault
        ::anom/message := "msg-163021")))

  (testing "fails if f throws"
    (with-system [{:blaze.db/keys [node]} config]
      (given-failed-future (d/with-db node (fn [_] (ba/throw-anom (ba/fault "msg-163106"))))
        ::anom/category := ::anom/fault
        ::anom/message := "msg-163106")))

  (testing "fails with the anomaly returned by f"
    (with-system [{:blaze.db/keys [node]} config]
      (given-failed-future (d/with-db node (fn [_] (ba/fault "msg-101511")))
        ::anom/category := ::anom/fault
        ::anom/message := "msg-101511")))

  (testing "the scope ends"
    (doseq [[name result-fn] [["on a completed future" #(ac/completed-future nil)]
                              ["on a failed future" #(ac/completed-future (ba/fault))]
                              ["on an anomaly" ba/fault]
                              ["when f throws" #(ba/throw-anom (ba/fault))]]]
      (testing name
        (with-system-data [{:blaze.db/keys [node]} config]
          [[[:create {:fhir/type :fhir/Patient :id "0"}]]]

          (let [db (volatile! nil)]
            @(-> (d/with-db node (fn [x] (vreset! db x) (result-fn)))
                 (ac/exceptionally (constantly nil)))

            (testing "reading after the end of the scope throws a fault"
              (given (ba/try-anomaly (d/resource-handle @db "Patient" "0"))
                ::anom/category := ::anom/fault
                ::anom/message := "The snapshot is closed.")))))))

  (testing "the scope ends only after the future returned by f completes"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0"}]]]

      (let [db (volatile! nil)
            result (ac/future)
            future (d/with-db node (fn [x] (vreset! db x) result))]

        (testing "reading within the scope works"
          (given (d/resource-handle @db "Patient" "0")
            :id := "0"))

        (ac/complete! result nil)
        @future

        (testing "reading after the end of the scope throws a fault"
          (given (ba/try-anomaly (d/resource-handle @db "Patient" "0"))
            ::anom/category := ::anom/fault)))))

  (testing "the database value is usable from several threads within its scope"
    (with-system-data [{:blaze.db/keys [node]} config]
      [(mapv #(vector :create {:fhir/type :fhir/Patient :id (str %)}) (range 100))]

      (is (= (repeat 10 100)
             @(d/with-db node
                (fn [db]
                  (let [futures (mapv (fn [_] (ac/supply-async #(coll/count-reducible (d/type-list db "Patient"))))
                                      (range 10))]
                    (-> (ac/all-of futures)
                        (ac/then-apply (fn [_] (mapv ac/join futures)))))))))))

  (testing "the database value doesn't see transactions committed after the scope started"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0"}]]]

      (is (= [1 nil]
             @(d/with-db node
                (fn [db]
                  @(d/transact node [[:create {:fhir/type :fhir/Patient :id "1"}]])
                  (ac/completed-future
                   [(coll/count-reducible (d/type-list db "Patient"))
                    (d/resource-handle db "Patient" "1")]))))))))

(deftest with-sync-db-test
  (doseq [config [config (assoc-in config [:blaze.db/node :storage] :distributed)]]
    (testing "on already available database value"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:create {:fhir/type :fhir/Patient :id "0"}]]]

        (is (= 1 @(d/with-sync-db node 1 t-of)))))

    (testing "on currently unavailable database value"
      (with-system [{:blaze.db/keys [node]} config]
        (let [future (d/with-sync-db node 1 t-of)]
          @(d/transact node [[:create {:fhir/type :fhir/Patient :id "0"}]])

          (is (= 1 @future)))))

    (testing "with t, the database value is at exactly t"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:create {:fhir/type :fhir/Patient :id "0"}]]
         [[:create {:fhir/type :fhir/Patient :id "1"}]]]

        (is (= [1 1] @(d/with-sync-db node 1
                        (fn [db]
                          (ac/completed-future
                           [(d/t db) (coll/count-reducible (d/type-list db "Patient"))])))))))

    (testing "errored transactions are ignored"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:create {:fhir/type :fhir/Observation :id "0"}]]]

        @(-> (d/transact node [[:create
                                {:fhir/type :fhir/Observation :id "1"
                                 :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]])
             (ac/exceptionally (constantly nil)))

        (is (= 1 @(d/with-sync-db node t-of)))))

    (testing "on database value being available after two transactions"
      (with-system [{:blaze.db/keys [node]} config]
        (let [future (d/with-sync-db node 2 t-of)]
          @(d/transact node [[:create {:fhir/type :fhir/Patient :id "0"}]])
          @(d/transact node [[:create {:fhir/type :fhir/Patient :id "1"}]])

          (is (= 2 @future))))

      (testing "without t"
        (with-system-data [{:blaze.db/keys [node]} config]
          [[[:create {:fhir/type :fhir/Patient :id "0"}]]
           [[:create {:fhir/type :fhir/Patient :id "1"}]]]

          (is (= 2 @(d/with-sync-db node t-of))))))

    (testing "the scope ends"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:create {:fhir/type :fhir/Patient :id "0"}]]]

        (let [db (volatile! nil)]
          @(d/with-sync-db node 1 (fn [x] (vreset! db x) (ac/completed-future nil)))

          (given (ba/try-anomaly (d/resource-handle @db "Patient" "0"))
            ::anom/category := ::anom/fault))))

    (testing "fails if f throws"
      (with-system [{:blaze.db/keys [node]} config]
        (given-failed-future (d/with-sync-db node (fn [_] (ba/throw-anom (ba/fault "msg-163524"))))
          ::anom/category := ::anom/fault
          ::anom/message := "msg-163524")))

    (testing "cancelling"
      (with-system [{:blaze.db/keys [node]} config]
        (let [future (d/with-sync-db node 2 t-of)]
          (ac/cancel! future)
          @(d/transact node [[:create {:fhir/type :fhir/Patient :id "0"}]])
          (is (ac/canceled? future)))))))

(deftest transact-returns-t-test
  (testing "returns the t of the transaction"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0"}]]]

      (is (= 2 @(d/transact node [[:create {:fhir/type :fhir/Patient :id "1"}]]))))))

(defn- t-and-patient-ids [db]
  (ac/completed-future
   [(d/t db) (mapv :id (d/type-list db "Patient"))]))

(deftest transact-then-test
  (testing "calls f with the database value at the t of the transaction"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0"}]]]

      (is (= [2 ["0" "1"]]
             @(d/transact-then node [[:create {:fhir/type :fhir/Patient :id "1"}]]
                               t-and-patient-ids)))))

  (testing "fails with the transaction error without calling f"
    (with-system [{:blaze.db/keys [node]} config]
      (let [called (volatile! false)]
        (given-failed-future
         (d/transact-then
          node
          [[:put {:fhir/type :fhir/Patient :id "0"}]
           [:put {:fhir/type :fhir/Patient :id "0"}]]
          (fn [_] (vreset! called true) (ac/completed-future nil)))
          ::anom/category := ::anom/incorrect
          :blaze.db/tx-cmd-indices := [0 1])

        (is (false? @called)))))

  (testing "fails if f throws"
    (with-system [{:blaze.db/keys [node]} config]
      (given-failed-future
       (d/transact-then node [[:create {:fhir/type :fhir/Patient :id "0"}]]
                        (fn [_] (ba/throw-anom (ba/fault "msg-104512"))))
        ::anom/category := ::anom/fault
        ::anom/message := "msg-104512")))

  (testing "fails if f returns an anomaly"
    (with-system [{:blaze.db/keys [node]} config]
      (given-failed-future
       (d/transact-then node [[:create {:fhir/type :fhir/Patient :id "0"}]]
                        (fn [_] (ba/fault "msg-111014")))
        ::anom/category := ::anom/fault
        ::anom/message := "msg-111014")))

  (testing "without permissions, a read-only resource can't be updated"
    (with-system [{:blaze.db/keys [node]} config]
      (transact-internal node [[:create read-only-patient-0]])

      (given-failed-future
       (d/transact-then node [[:put (assoc read-only-patient-0 :gender #fhir/code "female")]]
                        t-of)
        ::anom/category := ::anom/conflict)))

  (testing "internal code can update a read-only resource"
    (with-system [{:blaze.db/keys [node]} config]
      (transact-internal node [[:create read-only-patient-0]])

      (is (= 2 @(d/transact-then node [[:put (assoc read-only-patient-0 :gender #fhir/code "female")]]
                                 p/internal t-of))))))

(defn- create-tx-op [resource-gen]
  (gen/fmap (partial vector :create) resource-gen))

(defn- unique-ids? [tx-ops]
  (= (count tx-ops) (count (into #{} (map (comp :id second)) tx-ops))))

(defn- create-tx [resource-gen max-ops]
  (gen/such-that unique-ids? (gen/vector (create-tx-op resource-gen) 1 max-ops) 1000))

(defn- kebab->pascal [s]
  (.to CaseFormat/LOWER_HYPHEN CaseFormat/UPPER_CAMEL s))

(def mixed-resource-gen
  (let [observation-gen
        (gen/vector
         (fg/observation
          :id (gen/fmap str gen/uuid)
          :subject (fg/reference :reference (gen/return #fhir/string "Patient/0"))
          :performer (gen/fmap vector (fg/reference :reference (gen/return #fhir/string "Practitioner/0"))))
         0 10)
        encounter-gen
        (gen/vector
         (fg/encounter
          :id (gen/fmap str gen/uuid)
          :subject (fg/reference :reference (gen/return #fhir/string "Patient/0")))
         0 10)
        procedure-gen
        (gen/vector
         (fg/procedure
          :id (gen/fmap str gen/uuid)
          :subject (fg/reference :reference (gen/return #fhir/string "Patient/0")))
         0 10)
        medication-administration-gen
        (gen/vector
         (fg/medication-administration
          :id (gen/fmap str gen/uuid)
          :medication (fg/reference :reference (gen/return #fhir/string "Medication/0"))
          :subject (fg/reference :reference (gen/return #fhir/string "Patient/0")))
         0 10)]
    (gen/let [observations observation-gen
              encounters encounter-gen
              procedures procedure-gen
              medication-administrations medication-administration-gen]
      (concat observations encounters procedures medication-administrations))))

(defn- pull-resource [db type id]
  (some->> (d/resource-handle db type id) (d/pull db)))

(deftest transact-create-test
  (testing "one Patient"
    (with-system [{:blaze.db/keys [node]} config]
      @(d/transact node [[:create {:fhir/type :fhir/Patient :id "0"}]])

      (with-db [db node]
        (given @(pull-resource db "Patient" "0")
          :fhir/type := :fhir/Patient
          :id := "0"
          [:meta :versionId] := #fhir/id "1"
          [meta :blaze.db/op] := :create))))

  (testing "one Patient with one Observation"
    (with-system-data [{:blaze.db/keys [node]} config]
      ;; create ops are purposely disordered in order to test the
      ;; reference dependency ordering algorithm
      [[[:create
         {:fhir/type :fhir/Observation :id "0"
          :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:create {:fhir/type :fhir/Patient :id "0"}]]]

      (with-db [db node]
        (given @(pull-resource db "Patient" "0")
          :fhir/type := :fhir/Patient
          :id := "0"
          [:meta :versionId] := #fhir/id "1"
          [meta :blaze.db/op] := :create)

        (given @(pull-resource db "Observation" "0")
          :fhir/type := :fhir/Observation
          :id := "0"
          [:subject :reference] := #fhir/string "Patient/0"
          [:meta :versionId] := #fhir/id "1"
          [meta :blaze.db/op] := :create))))

  (testing "one Observation while deleting the referenced Patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0"}]]]

      (given-failed-future
       (d/transact node [[:delete "Patient" "0"]
                         [:create
                          {:fhir/type :fhir/Observation :id "0"
                           :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]])
        ::anom/category := ::anom/conflict
        ::anom/message := "Referential integrity violated. Resource `Patient/0` should be deleted but is referenced from `Observation/0`.")))

  (testing "a resource can't be created again with the same id"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0"}]]]

      (given-failed-future (d/transact node [[:create {:fhir/type :fhir/Patient :id "0"}]])
        ::anom/category := ::anom/conflict
        ::anom/message := "Resource `Patient/0` already exists in the database with t = 1 and can't be created again.")))

  (testing "a resource can't be created again with the same id after it was deleted"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0"}]]
       [[:delete "Patient" "0"]]]

      (given-failed-future (d/transact node [[:create {:fhir/type :fhir/Patient :id "0"}]])
        ::anom/category := ::anom/conflict
        ::anom/message := "Resource `Patient/0` already exists in the database with t = 2 and can't be created again."))))

(defn- call-with-db
  "Calls `f` with the database value at the current t of `node` and returns
  its result, that has to be realized."
  [node f]
  @(d/with-db node (comp ac/completed-future f)))

(defn- pull-type-list
  ([db type]
   @(d/pull-many db (vec (d/type-list db type))))
  ([db type start-id]
   @(d/pull-many db (vec (d/type-list db type start-id)))))

(deftest ^:slow transact-create-property-test
  (doseq [gen `[fg/activity-definition fg/allergy-intolerance fg/bundle fg/claim
                fg/code-system fg/condition fg/consent fg/diagnostic-report
                fg/encounter fg/imaging-study fg/library fg/medication-administration
                fg/observation fg/patient fg/procedure fg/task fg/value-set]]
    (satisfies-prop 10
      (prop/for-all [tx-ops (create-tx ((resolve gen)) 20)]
        (with-system-data [{:blaze.db/keys [node]} config]
          [tx-ops]

          (= (count tx-ops)
             (call-with-db node #(count (pull-type-list % (kebab->pascal (name gen)))))))))))

(deftest transact-conditional-create-test
  (testing "on empty database"
    (with-system [{:blaze.db/keys [node]} config]
      (with-db [db node @(d/transact node [[:create
                                            {:fhir/type :fhir/Patient :id "0"}
                                            [["identifier" "111033"]]]])]
        (testing "the Patient was created"
          (given @(pull-resource db "Patient" "0")
            :fhir/type := :fhir/Patient
            :id := "0"
            [:meta :versionId] := #fhir/id "1"
            [meta :blaze.db/op] := :create)))))

  (testing "on non-matching Patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :identifier [#fhir/Identifier{:value #fhir/string "094808"}]}]]]

      (with-db [db node @(d/transact node [[:create
                                            {:fhir/type :fhir/Patient :id "1"}
                                            [["identifier" "111033"]]]])]
        (testing "the Patient was created"
          (given @(pull-resource db "Patient" "1")
            :fhir/type := :fhir/Patient
            :id := "1"
            [:meta :versionId] := #fhir/id "2"
            [meta :blaze.db/op] := :create)))))

  (testing "on matching Patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :identifier [#fhir/Identifier{:value #fhir/string "111033"}]}]]]

      (with-db [db node @(d/transact node [[:create
                                            {:fhir/type :fhir/Patient :id "1"}
                                            [["identifier" "111033"]]]])]
        (testing "no new patient is created"
          (is (= 1 (d/type-total db "Patient")))))))

  (testing "on multiple matching Patients"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :birthDate #fhir/date #system/date "2020"}]
        [:put {:fhir/type :fhir/Patient :id "1"
               :birthDate #fhir/date #system/date "2020"}]]]

      (testing "causes a transaction abort with conflict"
        (given-failed-future
         (d/transact
          node
          [[:create
            {:fhir/type :fhir/Patient :id "1"}
            [["birthdate" "2020"]]]])
          ::anom/category := ::anom/conflict
          ::anom/message := "Conditional create of a Patient with query `birthdate=2020` failed because at least the two matches `Patient/0/_history/1` and `Patient/1/_history/1` were found."))))

  (testing "on deleting the matching Patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :identifier [#fhir/Identifier{:value #fhir/string "153229"}]}]]]

      (testing "causes a transaction abort with conflict"
        (given-failed-future
         (d/transact
          node
          [[:create
            {:fhir/type :fhir/Patient :id "foo"}
            [["identifier" "153229"]]]
           [:delete "Patient" "0"]])
          ::anom/category := ::anom/conflict
          ::anom/message := "Duplicate transaction commands `create Patient?identifier=153229 (resolved to id 0)` and `delete Patient/0`."))))

  (testing "failing query"
    (with-system [{:blaze.db/keys [node]} config]
      (given-failed-future
       (d/transact
        node
        [[:create
          {:fhir/type :fhir/Patient :id "0"}
          [["foo" "bar"]]]])
        ::anom/category := ::anom/incorrect
        ::anom/message := "Conditional create of a Patient with query `foo=bar` failed. Cause: The search-param with code `foo` and type `Patient` was not found.")))

  (testing "unexpanded value set"
    (with-system [{:blaze.db/keys [node]} config]
      (given-failed-future
       (d/transact
        node
        [[:create
          {:fhir/type :fhir/Patient :id "0"}
          [["gender:in" "url-095210"]]]])
        ::anom/category := ::anom/fault
        ::anom/message := "Conditional create of a Patient with query `gender:in=url-095210` contains the unexpanded value set `url-095210`. Value sets have to be expanded into plain token clauses before transacting."
        :blaze.db/unexpanded-value-set := "url-095210")

      (testing "nothing was written to the transaction log"
        (is (zero? @(tx-log/last-t (:tx-log node))))))))

(deftest transact-access-control-test
  (testing "a client can't create resources labelled with AccessControl codes"
    (doseq [[meta code] [[(type/meta {:tag [read-only-tag]}) "read-only"]
                         [(type/meta {:tag [read-only-tag-legacy]}) "read-only"]
                         [(type/meta {:security [internal-label]}) "internal"]]
            op [:create :put]]
      (with-system [{:blaze.db/keys [node]} config]
        (given-failed-future (d/transact node [[op {:fhir/type :fhir/Patient :id "0"
                                                    :meta meta}]])
          ::anom/category := ::anom/conflict
          ::anom/message := (format "Can't %s the resource `Patient/0` labelled with the AccessControl code `%s`."
                                    (if (= :create op) "create" "update") code))

        (testing "internal code can"
          (is (= 2 (transact-internal node [[op {:fhir/type :fhir/Patient :id "0"
                                                 :meta meta}]])))))))

  (testing "a client can't copy a read-only resource under a new id"
    (with-system [{:blaze.db/keys [node]} config]
      (transact-internal node [[:create read-only-patient-0]])

      (given-failed-future (d/transact node [[:create (assoc read-only-patient-0 :id "1")]])
        ::anom/category := ::anom/conflict
        ::anom/message := "Can't create the resource `Patient/1` labelled with the AccessControl code `read-only`.")))

  (testing "a client can write a read-only resource back unchanged"
    (with-system [{:blaze.db/keys [node]} config]
      (transact-internal node [[:create read-only-patient-0]])

      (is (= 2 @(d/transact node [[:put read-only-patient-0]])))

      (with-db [db node]
        (given (d/resource-handle db "Patient" "0")
          :num-changes := 1))))

  (testing "a conditional create of a labelled resource matching an existing
            resource writes nothing and succeeds without permissions"
    (with-system [{:blaze.db/keys [node]} config]
      (transact-internal node [[:create read-only-patient-0]])

      (is (= 2 @(d/transact node [[:create (assoc read-only-patient-0 :id "1")
                                   [["_id" "0"]]]])))

      (with-db [db node]
        (is (nil? (d/resource-handle db "Patient" "1"))))))

  (testing "internal code can update and delete a read-only resource"
    (with-system [{:blaze.db/keys [node]} config]
      (transact-internal node [[:create read-only-patient-0]])

      (is (= 2 (transact-internal node [[:put (assoc read-only-patient-0 :gender #fhir/code "female")]])))
      (is (= 3 (transact-internal node [[:delete "Patient" "0"]])))))

  (testing "a client can't change an internal resource"
    (with-system [{:blaze.db/keys [node]} config]
      (transact-internal node [[:create internal-patient-0]])

      (given-failed-future (d/transact node [[:put {:fhir/type :fhir/Patient :id "0"}]])
        ::anom/category := ::anom/conflict
        ::anom/message := "Can't update the internal resource `Patient/0`.")

      (given-failed-future (d/transact node [[:delete "Patient" "0"]])
        ::anom/category := ::anom/conflict
        ::anom/message := "Can't delete the internal resource `Patient/0`.")

      (testing "also not by a conditional delete"
        (given-failed-future (d/transact node [[:conditional-delete "Patient" [["_id" "0"]]]])
          ::anom/category := ::anom/conflict
          ::anom/message := "Can't delete the internal resource `Patient/0`."))

      (testing "also not by a patient purge"
        (given-failed-future (d/transact node [[:patient-purge "0"]])
          ::anom/category := ::anom/conflict
          ::anom/message := "Can't purge the internal resource `Patient/0`."))

      (testing "internal code can"
        (is (= 6 (transact-internal node [[:delete "Patient" "0"]]))))))

  (testing "a client can't delete the history of an internal resource"
    (with-system [{:blaze.db/keys [node]} config]
      (transact-internal node [[:create internal-patient-0]])
      (transact-internal node [[:put (assoc internal-patient-0 :gender #fhir/code "male")]])
      (transact-internal node [[:put (assoc internal-patient-0 :gender #fhir/code "female")]])

      (given-failed-future (d/transact node [[:delete-history "Patient" "0"]])
        ::anom/category := ::anom/conflict
        ::anom/message := "Can't delete the history of the internal resource `Patient/0`.")

      (testing "also not version by version in one transaction"
        (given-failed-future (d/transact node [[:delete-history-version "Patient" "0" 1]
                                               [:delete-history-version "Patient" "0" 2]])
          ::anom/category := ::anom/conflict
          ::anom/message := "Can't delete a history version of the internal resource `Patient/0`."))

      (testing "internal code can"
        (is (= 6 (transact-internal node [[:delete-history-version "Patient" "0" 1]
                                          [:delete-history-version "Patient" "0" 2]])))
        (with-db [db node]
          (is (= 1 (count (vec (d/instance-history db "Patient" "0"))))))))))

(defn- total-num-of-instance-changes
  "Returns the total number of changes (versions) of the resource with the given
  `type` and `id` starting as-of `db`.

  Only changes after the `since-t` of `db` are counted."
  [db type id]
  (:num-changes (d/instance-history-stats db type id)))

(defn- total-num-of-type-changes
  "Returns the total number of changes (versions) of resources with the given
  `type` starting as-of `db` or nil on a since-db."
  [db type]
  (:num-changes (d/type-history-stats db type)))

(defn- total-num-of-system-changes
  "Returns the total number of changes (versions) of resources starting as-of
  `db` or nil on a since-db."
  [db]
  (:num-changes (d/system-history-stats db)))

(deftest transact-put-test
  (testing "on empty database"
    (with-system [{:blaze.db/keys [node]} config]
      (with-db [db node @(d/transact node [[:put {:fhir/type :fhir/Patient :id "0"}]])]
        (testing "the patient is upserted"
          (given (d/resource-handle db "Patient" "0")
            :op := :put
            :num-changes := 1)))))

  (testing "one Patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (testing "the Patient was created"
        (with-db [db node]
          (given @(pull-resource db "Patient" "0")
            :fhir/type := :fhir/Patient
            :id := "0"
            [:meta :versionId] := #fhir/id "1"
            [meta :blaze.db/op] := :put)))))

  (testing "one Patient with an Extension on birthDate"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :birthDate
               #fhir/date
                {:extension [#fhir/Extension{:url "foo" :value #fhir/code "bar"}]
                 :value #system/date "2022"}}]]]

      (testing "the Patient was created"
        (with-db [db node]
          (given @(pull-resource db "Patient" "0")
            :fhir/type := :fhir/Patient
            :id := "0"
            [:meta :versionId] := #fhir/id "1"
            [meta :blaze.db/op] := :put
            [:birthDate :extension 0 :url] := "foo"
            [:birthDate :extension 0 :value] := #fhir/code "bar"
            [:birthDate :value] := #system/date "2022")))))

  (testing "one Patient with one Observation"
    (with-system-data [{:blaze.db/keys [node]} config]
      ;; the create ops are purposely disordered in order to test the
      ;; reference dependency ordering algorithm
      [[[:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:put {:fhir/type :fhir/Patient :id "0"}]]]

      (testing "the Patient was created"
        (with-db [db node]
          (given @(pull-resource db "Patient" "0")
            :fhir/type := :fhir/Patient
            :id := "0"
            [:meta :versionId] := #fhir/id "1"
            [meta :blaze.db/op] := :put)))

      (testing "the Observation was created"
        (with-db [db node]
          (given @(pull-resource db "Observation" "0")
            :fhir/type := :fhir/Observation
            :id := "0"
            [:meta :versionId] := #fhir/id "1"
            [:subject :reference] := #fhir/string "Patient/0"
            [meta :blaze.db/op] := :put)))))

  (testing "updating one Patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "male"}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "female"}]]]

      (with-db [db node]
        (given @(pull-resource db "Patient" "0")
          :fhir/type := :fhir/Patient
          :id := "0"
          [:meta :versionId] := #fhir/id "2"
          :gender := #fhir/code "female"
          [meta :blaze.db/op] := :put)))

    (testing "with if-none-match"
      (testing "of any"
        (with-system-data [{:blaze.db/keys [node]} config]
          [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

          (given-failed-future
           (d/transact
            node
            [[:put {:fhir/type :fhir/Patient :id "0"} [:if-none-match :any]]])
            ::anom/category := ::anom/conflict
            ::anom/message := "Resource `Patient/0` already exists.")))

      (testing "of any on a deleted Patient"
        (with-system-data [{:blaze.db/keys [node]} config]
          [[[:put {:fhir/type :fhir/Patient :id "0"}]]
           [[:delete "Patient" "0"]]]

          (given-failed-future
           (d/transact
            node
            [[:put {:fhir/type :fhir/Patient :id "0"} [:if-none-match :any]]])
            ::anom/category := ::anom/conflict
            ::anom/message := "Resource `Patient/0` already exists.")))

      (testing "of 1"
        (with-system-data [{:blaze.db/keys [node]} config]
          [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

          (given-failed-future
           (d/transact
            node
            [[:put {:fhir/type :fhir/Patient :id "0"} [:if-none-match 1]]])
            ::anom/category := ::anom/conflict
            ::anom/message := "Resource `Patient/0` with version 1 already exists."))))

    (testing "with identical content"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:create {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "female"}]]]

        (with-db [db node @(d/transact node [[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "female"}]])]
          (testing "versionId is still 1"
            (given @(pull-resource db "Patient" "0")
              :fhir/type := :fhir/Patient
              :id := "0"
              [:meta :versionId] := #fhir/id "1"
              :gender := #fhir/code "female"
              [meta :blaze.db/op] := :create))

          (testing "instance history contains only one entry"
            (is (= 1 (total-num-of-instance-changes db "Patient" "0")))
            (is (= 1 (coll/count-reducible (d/instance-history db "Patient" "0")))))

          (testing "type history contains only one entry"
            (is (= 1 (total-num-of-type-changes db "Patient")))
            (is (= 1 (coll/count-reducible (d/type-history db "Patient")))))

          (testing "system history contains only one entry"
            (is (= 1 (total-num-of-system-changes db)))
            (is (= 1 (coll/count-reducible (d/system-history db)))))))))

  (testing "recreating a deleted Patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "male"}]]
       [[:delete "Patient" "0"]]]

      (with-db [db node @(d/transact node [[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "female"}]])]
        (testing "the Patient exists again"
          (given @(pull-resource db "Patient" "0")
            :fhir/type := :fhir/Patient
            :id := "0"
            [:meta :versionId] := #fhir/id "3"
            :gender := #fhir/code "female"
            [meta :blaze.db/op] := :put))

        (testing "the Patient is counted again"
          (is (= 1 (d/type-total db "Patient"))))

        (testing "the instance history contains all three versions"
          (is (= 3 (total-num-of-instance-changes db "Patient" "0")))
          (given (vec (d/instance-history db "Patient" "0"))
            count := 3
            [0 :op] := :put
            [1 :op] := :delete
            [2 :op] := :create)))))

  (testing "Diamond Reference Dependencies"
    (with-system-data [{:blaze.db/keys [node]} config]
      ;; the create ops are purposely disordered in order to test the
      ;; reference dependency ordering algorithm
      [[[:put {:fhir/type :fhir/List
               :id "0"
               :entry
               [{:fhir/type :fhir.List/entry
                 :item #fhir/Reference{:reference #fhir/string "Observation/0"}}
                {:fhir/type :fhir.List/entry
                 :item #fhir/Reference{:reference #fhir/string "Observation/1"}}]}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:put {:fhir/type :fhir/Observation :id "1"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:put {:fhir/type :fhir/Patient :id "0"}]]]

      (with-db [db node]
        (given @(pull-resource db "Patient" "0")
          :fhir/type := :fhir/Patient
          :id := "0"
          [:meta :versionId] := #fhir/id "1"
          [meta :blaze.db/op] := :put)

        (given @(pull-resource db "Observation" "0")
          :fhir/type := :fhir/Observation
          :id := "0"
          [:meta :versionId] := #fhir/id "1"
          [:subject :reference] := #fhir/string "Patient/0"
          [meta :blaze.db/op] := :put)

        (given @(pull-resource db "Observation" "1")
          :fhir/type := :fhir/Observation
          :id := "1"
          [:meta :versionId] := #fhir/id "1"
          [:subject :reference] := #fhir/string "Patient/0"
          [meta :blaze.db/op] := :put)

        (given @(pull-resource db "List" "0")
          :fhir/type := :fhir/List
          :id := "0"
          [:meta :versionId] := #fhir/id "1"
          [:entry 0 :item :reference] := #fhir/string "Observation/0"
          [:entry 1 :item :reference] := #fhir/string "Observation/1"
          [meta :blaze.db/op] := :put))))

  (testing "read-only resources can't be updated"
    (doseq [tag [read-only-tag read-only-tag-legacy]
            meta [(type/meta {:tag [tag]}) nil]]
      (with-system [{:blaze.db/keys [node]} config]
        (transact-internal node [[:create {:fhir/type :fhir/Patient :id "0"
                                           :meta (type/meta {:tag [tag]})}]])

        (let [patient (cond-> {:fhir/type :fhir/Patient :id "0"
                               :gender #fhir/code "female"}
                        meta (assoc :meta meta))]
          (given-failed-future (d/transact node [[:put patient]])
            ::anom/category := ::anom/conflict
            ::anom/message := "Can't update the read-only resource `Patient/0`."))))))

(deftest transact-delete-test
  (testing "on empty database"
    (with-system [{:blaze.db/keys [node]} config]
      (with-db [db node @(d/transact node [[:delete "Patient" "0"]])]
        (testing "the patient is deleted"
          (given (d/resource-handle db "Patient" "0")
            :op := :delete
            :num-changes := 1)))

      (testing "doing a second delete"
        (with-db [db node @(d/transact node [[:delete "Patient" "0"]])]
          (testing "the patient is still deleted and still only has one change"
            (given (d/resource-handle db "Patient" "0")
              :op := :delete
              :num-changes := 1))))))

  (testing "patient with an observation referencing it"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0"}]
        [:create {:fhir/type :fhir/Observation :id "0"
                  :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

      (testing "deleting only the patient fails"
        (given-failed-future
         (d/transact node [[:delete "Patient" "0"]])
          ::anom/category := ::anom/conflict
          ::anom/message := "Referential integrity violated. Resource `Patient/0` should be deleted but is referenced from `Observation/0`."))

      (testing "deleting the patient and the observation in one transaction succeeds"
        (with-db [db node @(d/transact node [[:delete "Patient" "0"] [:delete "Observation" "0"]])]
          (given (d/resource-handle db "Patient" "0")
            :op := :delete
            :num-changes := 2)
          (given (d/resource-handle db "Observation" "0")
            :op := :delete
            :num-changes := 2)))))

  (testing "referential integrity checks are not affected by hash collisions"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create
         {:fhir/type :fhir/Encounter
          :id "A597AEF8855D993D92B063CC69194E33A57F07760034D054150054BCDABFE332"}]
        [:create
         {:fhir/type :fhir/Encounter
          :id "1577C74A3D24F812C29FC372B5B0D9D325AA86A05A541598BF3734247EEAAE5C"}]
        [:create
         {:fhir/type :fhir/Observation :id "0"
          :encounter #fhir/Reference{:reference #fhir/string "Encounter/1577C74A3D24F812C29FC372B5B0D9D325AA86A05A541598BF3734247EEAAE5C"}}]]]

      (testing "deleting the unreferenced encounter succeeds"
        (with-db [db node @(d/transact node [[:delete "Encounter" "A597AEF8855D993D92B063CC69194E33A57F07760034D054150054BCDABFE332"]])]
          (given (d/resource-handle db "Encounter" "A597AEF8855D993D92B063CC69194E33A57F07760034D054150054BCDABFE332")
            :op := :delete
            :num-changes := 2)))))

  (testing "encounter with a condition referencing it"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Encounter :id "0"}]
        [:create {:fhir/type :fhir/Condition :id "0"
                  :encounter #fhir/Reference{:reference #fhir/string "Encounter/0"}}]]]

      (testing "deleting only the encounter fails"
        (given-failed-future
         (d/transact node [[:delete "Encounter" "0"]])
          ::anom/category := ::anom/conflict
          ::anom/message := "Referential integrity violated. Resource `Encounter/0` should be deleted but is referenced from `Condition/0`."))

      (testing "deleting the encounter and the condition in the same transaction succeeds"
        (with-db [db node @(d/transact node [[:delete "Encounter" "0"] [:delete "Condition" "0"]])]
          (given (d/resource-handle db "Encounter" "0")
            :op := :delete
            :num-changes := 2)
          (given (d/resource-handle db "Condition" "0")
            :op := :delete
            :num-changes := 2)))))

  (testing "a patient with several resources referencing it"
    (satisfies-prop 10
      (prop/for-all [resources mixed-resource-gen]
        (with-system-data [{:blaze.db/keys [node]} config]
          [(into [[:create {:fhir/type :fhir/Patient :id "0"}]
                  [:create {:fhir/type :fhir/Medication :id "0"}]
                  [:create {:fhir/type :fhir/Practitioner :id "0"}]]
                 (map (partial vector :create))
                 resources)]
          (let [make-delete-command (fn [{id :id type :fhir/type}] [:delete (name type) id])
                delete-list (into [[:delete "Patient" "0"]] (map make-delete-command) resources)]
            (with-db [db node @(d/transact node delete-list)]
              (doseq [[_ type id] delete-list]
                (given (d/resource-handle db type id)
                  :op := :delete
                  :num-changes := 2)))
            true)))))

  (testing "patient with an observation referencing it without enforcing referential integrity"
    (with-system-data [{:blaze.db/keys [node]} non-referential-integrity-config]
      [[[:create {:fhir/type :fhir/Patient :id "0"}]
        [:create {:fhir/type :fhir/Observation :id "0"
                  :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]
      (with-db [db node @(d/transact node [[:delete "Patient" "0"]])]
        (given (d/resource-handle db "Patient" "0")
          :op := :delete
          :num-changes := 2)
        (given (d/resource-handle db "Observation" "0")
          :op := :create
          :num-changes := 1))))

  (testing "read-only resources are not deletable"
    (doseq [tag [read-only-tag read-only-tag-legacy]]
      (with-system [{:blaze.db/keys [node]} config]
        (transact-internal node [[:create {:fhir/type :fhir/Patient :id "0"
                                           :meta (type/meta {:tag [tag]})}]])

        (given-failed-future (d/transact node [[:delete "Patient" "0"]])
          ::anom/category := ::anom/conflict
          ::anom/message := "Can't delete the read-only resource `Patient/0`.")))))

(defmacro forv
  "Like for but returns a vector instead of a sequence."
  [& args]
  `(vec (for ~@args)))

(deftest transact-conditional-delete-test
  (testing "one matching patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0"
                  :identifier [#fhir/Identifier{:value #fhir/string "181205"}]}]
        [:create {:fhir/type :fhir/Patient :id "1"
                  :identifier [#fhir/Identifier{:value #fhir/string "164453"}]}]]]

      (with-db [db node @(d/transact node [[:conditional-delete "Patient"
                                            [["identifier" "181205"]]]])]
        (testing "the patient is deleted"
          (given (d/resource-handle db "Patient" "0")
            :op := :delete
            :num-changes := 2))

        (testing "the other patient still exists"
          (given (d/resource-handle db "Patient" "1")
            :op := :create
            :num-changes := 1)))))

  (testing "no match"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0"
                  :identifier [#fhir/Identifier{:value #fhir/string "181205"}]}]]]

      (with-db [db node @(d/transact node [[:conditional-delete "Patient"
                                            [["identifier" "foo"]]]])]
        (testing "the patient isn't deleted"
          (given (d/resource-handle db "Patient" "0")
            :op := :create
            :num-changes := 1)))))

  (testing "two matching patients"
    (testing "is forbidden by default"
      (with-system-data [{:blaze.db/keys [node]} config]
        [(forv [id ["0" "1"]]
           [:create {:fhir/type :fhir/Patient :id id
                     :identifier [#fhir/Identifier{:value #fhir/string "181205"}]}])]

        (testing "with query"
          (given-failed-future (d/transact node [[:conditional-delete "Patient" [["identifier" "181205"]]]])
            ::anom/category := ::anom/conflict
            ::anom/message := "Conditional delete of one single Patient with query `identifier=181205` failed because at least the two matches `Patient/0/_history/1` and `Patient/1/_history/1` were found."
            :http/status := 412))

        (testing "without query (matching all patients)"
          (given-failed-future (d/transact node [[:conditional-delete "Patient"]])
            ::anom/category := ::anom/conflict
            ::anom/message := "Conditional delete of one single Patient without a query failed because at least the two matches `Patient/0/_history/1` and `Patient/1/_history/1` were found."
            :http/status := 412))))

    (testing "works if allowed"
      (testing "with query"
        (with-system-data [{:blaze.db/keys [node]} (assoc-in config [:blaze.db/node :allow-multiple-delete] true)]
          [(forv [id ["0" "1"]]
             [:create {:fhir/type :fhir/Patient :id id
                       :identifier [#fhir/Identifier{:value #fhir/string "181205"}]}])
           [[:create {:fhir/type :fhir/Patient :id "2"
                      :identifier [#fhir/Identifier{:value #fhir/string "164453"}]}]]]

          (with-db [db node @(d/transact node [[:conditional-delete "Patient"
                                                [["identifier" "181205"]]]])]
            (testing "both patients are deleted"
              (doseq [id ["0" "1"]]
                (given (d/resource-handle db "Patient" id)
                  :op := :delete
                  :num-changes := 2)))

            (testing "the third patient still exists"
              (given (d/resource-handle db "Patient" "2")
                :op := :create
                :num-changes := 1)))))))

  (testing "three patients"
    (with-system-data [{:blaze.db/keys [node]} (assoc-in config [:blaze.db/node :allow-multiple-delete] true)]
      [(forv [id ["0" "1" "2"]]
         [:create {:fhir/type :fhir/Patient :id id}])]

      (with-db [db node @(d/transact node [[:conditional-delete "Patient"]])]
        (testing "all patients are deleted"
          (doseq [id ["0" "1" "2"]]
            (given (d/resource-handle db "Patient" id)
              :op := :delete
              :num-changes := 2))))))

  (testing "patient with an observation referencing it"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0"
                  :identifier [#fhir/Identifier{:value #fhir/string "181205"}]}]
        [:create {:fhir/type :fhir/Observation :id "0"
                  :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

      (testing "deleting only the patient fails"
        (given-failed-future
         (d/transact node [[:conditional-delete "Patient" [["identifier" "181205"]]]])
          ::anom/category := ::anom/conflict
          ::anom/message := "Referential integrity violated. Resource `Patient/0` should be deleted but is referenced from `Observation/0`."))

      (testing "deleting the patient and the observation in one transaction succeeds"
        (with-db [db node @(d/transact node [[:conditional-delete "Patient"
                                              [["identifier" "181205"]]]
                                             [:delete "Observation" "0"]])]
          (given (d/resource-handle db "Patient" "0")
            :op := :delete
            :num-changes := 2)
          (given (d/resource-handle db "Observation" "0")
            :op := :delete
            :num-changes := 2)))))

  (testing "two patients with observations referencing them"
    (with-system-data [{:blaze.db/keys [node]} (assoc-in config [:blaze.db/node :allow-multiple-delete] true)]
      (forv [id ["0" "1"]]
        [[:create {:fhir/type :fhir/Patient :id id
                   :identifier [#fhir/Identifier{:value #fhir/string "181205"}]}]
         [:create {:fhir/type :fhir/Observation :id id
                   :subject (type/reference {:reference (type/string (str "Patient/" id))})}]])

      (testing "deleting only the patients fails"
        (given-failed-future
         (d/transact node [[:conditional-delete "Patient" [["identifier" "181205"]]]])
          ::anom/category := ::anom/conflict
          ::anom/message := "Referential integrity violated. Resource `Patient/0` should be deleted but is referenced from `Observation/0`."))

      (testing "deleting the patients and the observations in one transaction succeeds"
        (with-db [db node @(d/transact node [[:conditional-delete "Patient"
                                              [["identifier" "181205"]]]
                                             [:delete "Observation" "0"]
                                             [:delete "Observation" "1"]])]
          (doseq [id ["0" "1"]]
            (given (d/resource-handle db "Patient" id)
              :op := :delete
              :num-changes := 2))
          (doseq [id ["0" "1"]]
            (given (d/resource-handle db "Observation" id)
              :op := :delete
              :num-changes := 2))))))

  (testing "Encounter and Condition referencing each other"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Encounter :id "0"
               :diagnosis
               [{:fhir/type :fhir.Encounter/diagnosis
                 :condition #fhir/Reference{:reference #fhir/string "Condition/0"}}]}]
        [:put {:fhir/type :fhir/Condition :id "0"
               :encounter #fhir/Reference{:reference #fhir/string "Encounter/0"}}]]]

      (testing "deleting both types in one transaction succeeds"
        (with-db [db node @(d/transact node [[:conditional-delete "Encounter"]
                                             [:conditional-delete "Condition"]])]
          (given (d/resource-handle db "Encounter" "0")
            :op := :delete
            :num-changes := 2)
          (given (d/resource-handle db "Condition" "0")
            :op := :delete
            :num-changes := 2)))))

  (testing "on updating the matching Patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :identifier [#fhir/Identifier{:value #fhir/string "140151"}]}]]]

      (testing "causes a transaction abort with conflict"
        (given-failed-future
         (d/transact
          node
          [[:conditional-delete "Patient" [["identifier" "140151"]]]
           [:put {:fhir/type :fhir/Patient :id "0"}]])
          ::anom/category := ::anom/conflict
          ::anom/message := "Duplicate transaction commands `delete Patient/0` and `put Patient/0`."))))

  (testing "failing query"
    (with-system [{:blaze.db/keys [node]} config]
      (given-failed-future (d/transact node [[:conditional-delete "Patient" [["foo" "bar"]]]])
        ::anom/category := ::anom/incorrect
        ::anom/message := "Conditional delete of Patients with query `foo=bar` failed. Cause: The search-param with code `foo` and type `Patient` was not found.")))

  (testing "unexpanded value set"
    (with-system [{:blaze.db/keys [node]} config]
      (given-failed-future (d/transact node [[:conditional-delete "Patient" [["gender:in" "url-095501"]]]])
        ::anom/category := ::anom/fault
        ::anom/message := "Conditional delete of Patients with query `gender:in=url-095501` contains the unexpanded value set `url-095501`. Value sets have to be expanded into plain token clauses before transacting."
        :blaze.db/unexpanded-value-set := "url-095501")

      (testing "nothing was written to the transaction log"
        (is (zero? @(tx-log/last-t (:tx-log node)))))))

  (testing "the in modifier on a non-token search param is an ordinary failing query"
    (with-system [{:blaze.db/keys [node]} config]
      (given-failed-future (d/transact node [[:conditional-delete "Patient" [["name:in" "url-100211"]]]])
        ::anom/category := ::anom/incorrect
        ::anom/message := "Conditional delete of Patients with query `name:in=url-100211` failed. Cause: Unknown modifier `in` on search parameter `name`."))))

(deftest transact-conditional-delete-too-many-test
  (log/set-min-level! :info)
  (st/unstrument)
  (testing "works up to 10,000 matches"
    (testing "with query"
      (with-system-data [{:blaze.db/keys [node]} (assoc-in config [:blaze.db/node :allow-multiple-delete] true)]
        [(forv [id (range 10000)]
           [:create {:fhir/type :fhir/Patient :id (str id)
                     :identifier [#fhir/Identifier{:value #fhir/string "181205"}]}])]

        (with-db [db node @(d/transact node [[:conditional-delete "Patient"
                                              [["identifier" "181205"]]]])]
          (testing "all patients are deleted"
            (is (zero? (d/type-total db "Patient")))))))

    (testing "without query (matching all patients)"
      (with-system-data [{:blaze.db/keys [node]} (assoc-in config [:blaze.db/node :allow-multiple-delete] true)]
        [(forv [id (range 10000)]
           [:create {:fhir/type :fhir/Patient :id (str id)}])]

        (with-db [db node @(d/transact node [[:conditional-delete "Patient"]])]
          (testing "all patients are deleted"
            (is (zero? (d/type-total db "Patient"))))))))

  (testing "fails on more then 10,000 matches"
    (testing "with query"
      (with-system-data [{:blaze.db/keys [node]} (assoc-in config [:blaze.db/node :allow-multiple-delete] true)]
        [(forv [id (range 10001)]
           [:create {:fhir/type :fhir/Patient :id (str id)
                     :identifier [#fhir/Identifier{:value #fhir/string "181205"}]}])]

        (given-failed-future (d/transact node [[:conditional-delete "Patient" [["identifier" "181205"]]]])
          ::anom/category := ::anom/conflict
          ::anom/message := "Conditional delete of Patients with query `identifier=181205` failed because more than 10,000 matches were found."
          :fhir/issue := "too-costly")))

    (testing "without query (matching all patients)"
      (with-system-data [{:blaze.db/keys [node]} (assoc-in config [:blaze.db/node :allow-multiple-delete] true)]
        [(forv [id (range 10001)]
           [:create {:fhir/type :fhir/Patient :id (str id)
                     :identifier [#fhir/Identifier{:value #fhir/string "181205"}]}])]

        (given-failed-future (d/transact node [[:conditional-delete "Patient"]])
          ::anom/category := ::anom/conflict
          ::anom/message := "Conditional delete of all Patients failed because more than 10,000 matches were found."
          :fhir/issue := "too-costly")))))

(defn- pull-instance-history
  ([db type id]
   @(d/pull-many db (vec (d/instance-history db type id))))
  ([db type id start-t]
   @(d/pull-many db (vec (d/instance-history db type id start-t)))))

(defn- pull-type-history
  ([db type]
   @(d/pull-many db (vec (d/type-history db type))))
  ([db type start-t]
   @(d/pull-many db (vec (d/type-history db type start-t))))
  ([db type start-t start-id]
   @(d/pull-many db (vec (d/type-history db type start-t start-id)))))

(defn- pull-system-history
  ([db]
   @(d/pull-many db (vec (d/system-history db))))
  ([db start-t]
   @(d/pull-many db (vec (d/system-history db start-t))))
  ([db start-t start-type]
   @(d/pull-many db (vec (d/system-history db start-t start-type))))
  ([db start-t start-type start-id]
   @(d/pull-many db (vec (d/system-history db start-t start-type start-id)))))

(deftest transact-delete-history-test
  (testing "one patient with one version"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0"}]]]

      (with-db [db-before node]
        (with-db [db-after node @(d/transact node [[:delete-history "Patient" "0"]])]
          (testing "nothing changed"
            (testing "the patient is the same"
              (is (= (d/resource-handle db-before "Patient" "0")
                     (d/resource-handle db-after "Patient" "0"))))

            (testing "the instance histories are the same"
              (is (= (total-num-of-instance-changes db-before "Patient" "0")
                     (total-num-of-instance-changes db-after "Patient" "0")))
              (is (= (vec (d/instance-history db-before "Patient" "0"))
                     (vec (d/instance-history db-after "Patient" "0")))))

            (testing "the type histories are the same"
              (is (= (total-num-of-type-changes db-before "Patient")
                     (total-num-of-type-changes db-after "Patient")))
              (is (= (vec (d/type-history db-before "Patient"))
                     (vec (d/type-history db-after "Patient")))))

            (testing "the system histories are the same"
              (is (= (total-num-of-system-changes db-before)
                     (total-num-of-system-changes db-after)))
              (is (= (vec (d/system-history db-before))
                     (vec (d/system-history db-after))))))))))

  (testing "one patient with two versions"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean false}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

      (with-db [db-before node]
        (with-db [db-after node @(d/transact node [[:delete-history "Patient" "0"]])]
          (testing "the patient"
            (let [patient @(pull-resource db-after "Patient" "0")]

              (testing "is active"
                (given patient
                  :active := #fhir/boolean true))

              (testing "the instance history contains only that patient"
                (is (= 1 (total-num-of-instance-changes db-after "Patient" "0")))
                (is (= [patient] (pull-instance-history db-after "Patient" "0"))))))

          (testing "the type history contains only one entry"
            (is (= 1 (total-num-of-type-changes db-after "Patient")))
            (given (pull-type-history db-after "Patient")
              count := 1
              [0 :active] := #fhir/boolean true))

          (testing "the system history contains only one entry"
            (is (= 1 (total-num-of-system-changes db-after)))
            (given (pull-system-history db-after)
              count := 1
              [0 :active] := #fhir/boolean true))

          (testing "the instance history of db-before still contains two entries"
            (given (pull-instance-history db-before "Patient" "0")
              count := 2
              [0 :active] := #fhir/boolean true
              [1 :active] := #fhir/boolean false))

          (testing "the type history of db-before still contains two entries"
            (is (= 2 (total-num-of-type-changes db-before "Patient")))
            (given (pull-type-history db-before "Patient")
              count := 2
              [0 :active] := #fhir/boolean true
              [1 :active] := #fhir/boolean false))

          (testing "the system history of db-before still contains two entries"
            (is (= 2 (total-num-of-system-changes db-before)))
            (given (pull-system-history db-before)
              count := 2
              [0 :active] := #fhir/boolean true
              [1 :active] := #fhir/boolean false))))))

  (testing "two patients, one with one version and the other with two versions"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0"}]
        [:create {:fhir/type :fhir/Patient :id "1" :active #fhir/boolean false}]]
       [[:put {:fhir/type :fhir/Patient :id "1" :active #fhir/boolean true}]]]

      (with-db [db-after node @(d/transact node [[:delete-history "Patient" "0"]
                                                 [:delete-history "Patient" "1"]])]
        (testing "the patient 1"
          (let [patient @(pull-resource db-after "Patient" "1")]

            (testing "is active"
              (given patient
                :active := #fhir/boolean true))

            (testing "the instance history contains only that patient"
              (is (= 1 (total-num-of-instance-changes db-after "Patient" "1")))
              (is (= [patient] (pull-instance-history db-after "Patient" "1"))))))

        (testing "the type history contains two entries"
          (is (= 2 (total-num-of-type-changes db-after "Patient")))
          (given (pull-type-history db-after "Patient")
            count := 2
            [0 :active] := #fhir/boolean true
            [1 :id] := "0"))

        (testing "the system history contains two entries"
          (is (= 2 (total-num-of-system-changes db-after)))
          (given (pull-system-history db-after)
            count := 2
            [0 :active] := #fhir/boolean true
            [1 :id] := "0")))))

  (testing "one deleted patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0"}]]
       [[:delete "Patient" "0"]]]

      (with-db [db-before node]
        (with-db [db-after node @(d/transact node [[:delete-history "Patient" "0"]])]
          (testing "the patient is still deleted"
            (given (d/resource-handle db-after "Patient" "0")
              :op := :delete))

          (testing "the instance history contains only one entry"
            (given (vec (d/instance-history db-after "Patient" "0"))
              count := 1
              [0 :op] := :delete))

          (testing "the type history contains only one entry"
            (is (= 1 (total-num-of-type-changes db-after "Patient")))
            (given (vec (d/type-history db-after "Patient"))
              count := 1
              [0 :op] := :delete))

          (testing "the system history contains only one entry"
            (is (= 1 (total-num-of-system-changes db-after)))
            (given (vec (d/system-history db-after))
              count := 1
              [0 :op] := :delete))

          (testing "the instance history of db-before still contains two entries"
            (given (vec (d/instance-history db-before "Patient" "0"))
              count := 2
              [0 :op] := :delete
              [1 :op] := :create))

          (testing "the type history of db-before still contains two entries"
            (is (= 2 (total-num-of-type-changes db-before "Patient")))
            (given (vec (d/type-history db-before "Patient"))
              count := 2
              [0 :op] := :delete
              [1 :op] := :create))

          (testing "the system history of db-before still contains two entries"
            (is (= 2 (total-num-of-system-changes db-before)))
            (given (vec (d/system-history db-before))
              count := 2
              [0 :op] := :delete
              [1 :op] := :create))))))

  (testing "adding a new version on top of a deleted history"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean false}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]
       [[:delete-history "Patient" "0"]]]

      (with-db [db-before node]
        (with-db [db-after node @(d/transact node [[:put {:fhir/type :fhir/Patient :id "0"
                                                          :gender #fhir/code "male"}]])]
          (testing "the patient is male"
            (given @(pull-resource db-after "Patient" "0")
              :gender := #fhir/code "male"))

          (testing "the instance history contains two entries"
            (given (pull-instance-history db-after "Patient" "0")
              count := 2
              [0 :gender] := #fhir/code "male"
              [1 :active] := #fhir/boolean true))

          (testing "the type history contains two entries"
            (is (= 2 (total-num-of-type-changes db-after "Patient")))
            (given (pull-type-history db-after "Patient")
              count := 2
              [0 :gender] := #fhir/code "male"
              [1 :active] := #fhir/boolean true))

          (testing "the system history contains two entries"
            (is (= 2 (total-num-of-system-changes db-after)))
            (given (pull-system-history db-after)
              count := 2
              [0 :gender] := #fhir/code "male"
              [1 :active] := #fhir/boolean true))

          (testing "the instance history of db-before still contains only one entry"
            (given (pull-instance-history db-before "Patient" "0")
              count := 1
              [0 :active] := #fhir/boolean true))

          (testing "the type history of db-before still contains only one entry"
            (is (= 1 (total-num-of-type-changes db-before "Patient")))
            (given (pull-type-history db-before "Patient")
              count := 1
              [0 :active] := #fhir/boolean true))

          (testing "the system history of db-before still contains only one entry"
            (is (= 1 (total-num-of-system-changes db-before)))
            (given (pull-system-history db-before)
              count := 1
              [0 :active] := #fhir/boolean true)))))))

(deftest ^:slow transact-delete-history-too-many-test
  (log/set-min-level! :info)
  (st/unstrument)
  (testing "works with up to 100,000 history entries"
    (with-system-data [{:blaze.db/keys [node]} config]
      (forv [_ (range 50000)
             active [#fhir/boolean true #fhir/boolean false]]
        [[:put {:fhir/type :fhir/Patient :id "0" :active active}]])

      (with-db [db-before node]
        (with-db [db-after node @(d/transact node [[:delete-history "Patient" "0"]])]
          (testing "the patient"
            (let [patient @(pull-resource db-after "Patient" "0")]

              (testing "is not active"
                (given patient
                  :active := #fhir/boolean false))

              (testing "the instance history contains only that patient"
                (is (= [patient] (pull-instance-history db-after "Patient" "0"))))))

          (testing "the instance history of db-before still contains 100,000 entries"
            (is (= 100000 (coll/count-reducible (d/instance-history db-before "Patient" "0")))))))))

  (testing "fails on more then 100,000 history entries"
    (with-system-data [{:blaze.db/keys [node]} config]
      (into
       [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean false}]]]
       (for [_ (range 50000)
             active [#fhir/boolean true #fhir/boolean false]]
         [[:put {:fhir/type :fhir/Patient :id "0" :active active}]]))

      (given-failed-future (d/transact node [[:delete-history "Patient" "0"]])
        ::anom/category := ::anom/conflict
        ::anom/message := "Deleting the history of `Patient/0` failed because there are more than 100,000 history entries."
        :fhir/issue := "too-costly"))))

(deftest transact-delete-history-version-test
  (testing "one patient with one version"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0"}]]]

      (testing "the current version can't be deleted"
        (given-failed-future (d/transact node [[:delete-history-version "Patient" "0" 1]])
          ::anom/category := ::anom/conflict
          ::anom/message := "Can't delete the current version `1` of the resource `Patient/0`."))

      (testing "deleting a non-existing version changes nothing"
        (with-db [db-before node]
          (with-db [db-after node @(d/transact node [[:delete-history-version "Patient" "0" 2]])]
            (is (= (vec (d/instance-history db-before "Patient" "0"))
                   (vec (d/instance-history db-after "Patient" "0"))))
            (is (= (total-num-of-type-changes db-before "Patient")
                   (total-num-of-type-changes db-after "Patient")))
            (is (= (total-num-of-system-changes db-before)
                   (total-num-of-system-changes db-after))))))))

  (testing "one patient with three versions"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "male"}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "female"}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "other"}]]]

      (with-db [db-before node]
        (with-db [db-after node @(d/transact node [[:delete-history-version "Patient" "0" 2]])]
          (testing "the patient is unchanged"
            (given @(pull-resource db-after "Patient" "0")
              :gender := #fhir/code "other"))

          (testing "the instance history contains the other two versions"
            (is (= 2 (total-num-of-instance-changes db-after "Patient" "0")))
            (given (pull-instance-history db-after "Patient" "0")
              count := 2
              [0 :gender] := #fhir/code "other"
              [1 :gender] := #fhir/code "male"))

          (testing "the instance history starting at the deleted version skips it"
            (given (pull-instance-history db-after "Patient" "0" 2)
              count := 1
              [0 :gender] := #fhir/code "male"))

          (testing "the type history contains the other two versions"
            (is (= 2 (total-num-of-type-changes db-after "Patient")))
            (given (pull-type-history db-after "Patient")
              count := 2
              [0 :gender] := #fhir/code "other"
              [1 :gender] := #fhir/code "male"))

          (testing "the system history contains the other two versions"
            (is (= 2 (total-num-of-system-changes db-after)))
            (given (pull-system-history db-after)
              count := 2
              [0 :gender] := #fhir/code "other"
              [1 :gender] := #fhir/code "male"))

          (testing "the instance history of db-before still contains three entries"
            (given (pull-instance-history db-before "Patient" "0")
              count := 3
              [0 :gender] := #fhir/code "other"
              [1 :gender] := #fhir/code "female"
              [2 :gender] := #fhir/code "male"))

          (testing "the type history of db-before still contains three entries"
            (is (= 3 (total-num-of-type-changes db-before "Patient")))
            (is (= 3 (count (pull-type-history db-before "Patient")))))

          (testing "the system history of db-before still contains three entries"
            (is (= 3 (total-num-of-system-changes db-before)))
            (is (= 3 (count (pull-system-history db-before)))))

          (testing "deleting the version again changes nothing"
            (with-db [db-after-2 node @(d/transact node [[:delete-history-version "Patient" "0" 2]])]
              (is (= 2 (total-num-of-instance-changes db-after-2 "Patient" "0")))
              (is (= 2 (total-num-of-type-changes db-after-2 "Patient")))
              (is (= 2 (total-num-of-system-changes db-after-2)))))))))

  (testing "deleting two versions of one patient together"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "male"}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "female"}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "other"}]]]

      (with-db [db-after node @(d/transact node [[:delete-history-version "Patient" "0" 1]
                                                 [:delete-history-version "Patient" "0" 2]])]
        (testing "the instance history contains only the current version"
          (is (= 1 (total-num-of-instance-changes db-after "Patient" "0")))
          (given (pull-instance-history db-after "Patient" "0")
            count := 1
            [0 :gender] := #fhir/code "other"))

        (testing "the type and system history contain only the current version"
          (is (= 1 (total-num-of-type-changes db-after "Patient")))
          (is (= 1 (total-num-of-system-changes db-after)))))))

  (testing "one deleted patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0"}]]
       [[:delete "Patient" "0"]]]

      (with-db [db-after node @(d/transact node [[:delete-history-version "Patient" "0" 1]])]
        (testing "the patient is still deleted"
          (given (d/resource-handle db-after "Patient" "0")
            :op := :delete))

        (testing "the instance history contains only the deletion"
          (given (vec (d/instance-history db-after "Patient" "0"))
            count := 1
            [0 :op] := :delete))))))

(deftest transact-patient-purge-test
  (testing "one created patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0"}]]]

      (with-db [db-after node @(d/transact node [[:patient-purge "0"]])]
        (testing "the patient is gone"
          (is (nil? (d/resource-handle db-after "Patient" "0")))
          (is (zero? (total-num-of-instance-changes db-after "Patient" "0")))
          (is (zero? (total-num-of-type-changes db-after "Patient")))
          (is (zero? (total-num-of-system-changes db-after)))
          (is (coll/empty? (d/instance-history db-after "Patient" "0")))
          (is (coll/empty? (d/type-history db-after "Patient")))
          (is (coll/empty? (d/system-history db-after)))
          (is (coll/empty? (d/changes db-after)))))

      (testing "purging it again"
        (with-db [db-after node @(d/transact node [[:patient-purge "0"]])]
          (testing "the patient is still gone"
            (is (nil? (d/resource-handle db-after "Patient" "0")))
            (is (zero? (total-num-of-instance-changes db-after "Patient" "0")))
            (is (zero? (total-num-of-type-changes db-after "Patient")))
            (is (zero? (total-num-of-system-changes db-after)))
            (is (coll/empty? (d/instance-history db-after "Patient" "0")))
            (is (coll/empty? (d/type-history db-after "Patient")))
            (is (coll/empty? (d/system-history db-after)))
            (is (coll/empty? (d/changes db-after)))))))

    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0"}]]]

      (testing "purging a non-exiting patient"
        (with-db [db-after node @(d/transact node [[:patient-purge "1"]])]
          (testing "the existing patient is fine"
            (given (d/resource-handle db-after "Patient" "0")
              :id := "0"
              :op := :create))

          (testing "the purged patient doesn't exist"
            (is (nil? (d/resource-handle db-after "Patient" "1"))))))))

  (testing "one deleted patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0"}]]
       [[:delete "Patient" "0"]]]

      (with-db [db-after node @(d/transact node [[:patient-purge "0"]])]
        (testing "the patient is gone"
          (is (nil? (d/resource-handle db-after "Patient" "0")))
          (is (zero? (total-num-of-instance-changes db-after "Patient" "0")))
          (is (zero? (total-num-of-type-changes db-after "Patient")))
          (is (zero? (total-num-of-system-changes db-after)))
          (is (coll/empty? (d/instance-history db-after "Patient" "0")))
          (is (coll/empty? (d/type-history db-after "Patient")))
          (is (coll/empty? (d/system-history db-after)))
          (is (coll/empty? (d/changes db-after)))))))

  (testing "two patients"
    (testing "purging both"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:create {:fhir/type :fhir/Patient :id "0"}]
          [:create {:fhir/type :fhir/Patient :id "1"}]]]

        (with-db [db-after node @(d/transact node [[:patient-purge "0"]
                                                   [:patient-purge "1"]])]
          (testing "both patients are gone"
            (is (nil? (d/resource-handle db-after "Patient" "0")))
            (is (nil? (d/resource-handle db-after "Patient" "1")))
            (is (zero? (total-num-of-instance-changes db-after "Patient" "0")))
            (is (zero? (total-num-of-instance-changes db-after "Patient" "1")))
            (is (zero? (total-num-of-type-changes db-after "Patient")))
            (is (zero? (total-num-of-system-changes db-after)))
            (is (coll/empty? (d/instance-history db-after "Patient" "0")))
            (is (coll/empty? (d/instance-history db-after "Patient" "1")))
            (is (coll/empty? (d/type-history db-after "Patient")))
            (is (coll/empty? (d/system-history db-after)))
            (is (coll/empty? (d/changes db-after)))))))

    (testing "purging only one"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:create {:fhir/type :fhir/Patient :id "0"}]
          [:create {:fhir/type :fhir/Patient :id "1"}]]]

        (with-db [db-after node @(d/transact node [[:patient-purge "0"]])]
          (testing "only the first patient is gone"
            (is (nil? (d/resource-handle db-after "Patient" "0")))
            (is (= "1" (:id (d/resource-handle db-after "Patient" "1"))))
            (is (zero? (total-num-of-instance-changes db-after "Patient" "0")))
            (is (= 1 (total-num-of-instance-changes db-after "Patient" "1")))
            (is (= 1 (total-num-of-type-changes db-after "Patient")))
            (is (= 1 (total-num-of-system-changes db-after)))
            (is (coll/empty? (d/instance-history db-after "Patient" "0")))
            (is (= 1 (coll/count-reducible (d/instance-history db-after "Patient" "1"))))
            (is (= 1 (coll/count-reducible (d/type-history db-after "Patient"))))
            (is (= 1 (coll/count-reducible (d/system-history db-after))))
            (is (coll/empty? (d/changes db-after))))))))

  (testing "three patients created in different transactions"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0"}]]
       [[:create {:fhir/type :fhir/Patient :id "1"}]]
       [[:create {:fhir/type :fhir/Patient :id "2"}]]]

      (testing "purging the middle one"
        (with-db [db-after node @(d/transact node [[:patient-purge "1"]])]
          (testing "the type history contains the two remaining patients"
            (is (= 2 (total-num-of-type-changes db-after "Patient")))
            (given (pull-type-history db-after "Patient")
              count := 2
              [0 :id] := "2"
              [1 :id] := "0"))

          (testing "the system history contains the two remaining patients"
            (is (= 2 (total-num-of-system-changes db-after)))
            (given (pull-system-history db-after)
              count := 2
              [0 :id] := "2"
              [1 :id] := "0"))))))

  (testing "one patient with one observation"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0"}]
        [:create {:fhir/type :fhir/Observation :id "0"
                  :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

      (with-db [db-after node @(d/transact node [[:patient-purge "0"]])]
        (testing "the patient and the observation are gone"
          (is (nil? (d/resource-handle db-after "Patient" "0")))
          (is (nil? (d/resource-handle db-after "Observation" "0")))
          (is (zero? (total-num-of-instance-changes db-after "Patient" "0")))
          (is (zero? (total-num-of-instance-changes db-after "Observation" "0")))
          (is (zero? (total-num-of-type-changes db-after "Patient")))
          (is (zero? (total-num-of-type-changes db-after "Observation")))
          (is (zero? (total-num-of-system-changes db-after)))
          (is (coll/empty? (d/instance-history db-after "Patient" "0")))
          (is (coll/empty? (d/instance-history db-after "Observation" "0")))
          (is (coll/empty? (d/type-history db-after "Patient")))
          (is (coll/empty? (d/type-history db-after "Observation")))
          (is (coll/empty? (d/system-history db-after)))
          (is (coll/empty? (d/changes db-after)))))))

  (testing "one patient with one observation and one encounter"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0"}]
        [:create {:fhir/type :fhir/Encounter :id "0"
                  :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:create {:fhir/type :fhir/Observation :id "0"
                  :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
                  :encounter #fhir/Reference{:reference #fhir/string "Encounter/0"}}]]]

      (with-db [db-after node @(d/transact node [[:patient-purge "0"]])]
        (testing "the patient, the observation and the encounter are gone"
          (is (nil? (d/resource-handle db-after "Patient" "0")))
          (is (nil? (d/resource-handle db-after "Encounter" "0")))
          (is (nil? (d/resource-handle db-after "Observation" "0")))
          (is (zero? (total-num-of-instance-changes db-after "Patient" "0")))
          (is (zero? (total-num-of-instance-changes db-after "Encounter" "0")))
          (is (zero? (total-num-of-instance-changes db-after "Observation" "0")))
          (is (zero? (total-num-of-type-changes db-after "Patient")))
          (is (zero? (total-num-of-type-changes db-after "Encounter")))
          (is (zero? (total-num-of-type-changes db-after "Observation")))
          (is (zero? (total-num-of-system-changes db-after)))
          (is (coll/empty? (d/instance-history db-after "Patient" "0")))
          (is (coll/empty? (d/instance-history db-after "Encounter" "0")))
          (is (coll/empty? (d/instance-history db-after "Observation" "0")))
          (is (coll/empty? (d/type-history db-after "Patient")))
          (is (coll/empty? (d/type-history db-after "Encounter")))
          (is (coll/empty? (d/type-history db-after "Observation")))
          (is (coll/empty? (d/system-history db-after)))
          (is (coll/empty? (d/changes db-after)))))))

  (testing "one patient with one MedicationAdministration and Medication"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Medication :id "0"}]
        [:put {:fhir/type :fhir/MedicationAdministration :id "0"
               :medication #fhir/Reference{:reference #fhir/string "Medication/0"}
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

      (with-db [db-after node @(d/transact node [[:patient-purge "0"]])]
        (testing "the Medication stays"
          (is (nil? (d/resource-handle db-after "Patient" "0")))
          (is (nil? (d/resource-handle db-after "MedicationAdministration" "0")))
          (is (= "0" (:id (d/resource-handle db-after "Medication" "0"))))
          (is (zero? (total-num-of-instance-changes db-after "Patient" "0")))
          (is (zero? (total-num-of-instance-changes db-after "MedicationAdministration" "0")))
          (is (= 1 (total-num-of-instance-changes db-after "Medication" "0")))
          (is (zero? (total-num-of-type-changes db-after "Patient")))
          (is (zero? (total-num-of-type-changes db-after "MedicationAdministration")))
          (is (= 1 (total-num-of-type-changes db-after "Medication")))
          (is (= 1 (total-num-of-system-changes db-after)))
          (is (coll/empty? (d/instance-history db-after "Patient" "0")))
          (is (coll/empty? (d/instance-history db-after "MedicationAdministration" "0")))
          (is (= 1 (coll/count-reducible (d/instance-history db-after "Medication" "0"))))
          (is (coll/empty? (d/type-history db-after "Patient")))
          (is (coll/empty? (d/type-history db-after "MedicationAdministration")))
          (is (= 1 (coll/count-reducible (d/type-history db-after "Medication"))))
          (is (= 1 (coll/count-reducible (d/system-history db-after))))
          (is (coll/empty? (d/changes db-after)))))))

  (testing "purge one patient and delete another in the same transaction"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0"}]]
       [[:create {:fhir/type :fhir/Patient :id "1"}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

      (with-db [db-after node @(d/transact node [[:patient-purge "0"]
                                                 [:delete "Patient" "1"]])]
        (testing "both patients are gone"
          (is (coll/empty? (d/type-list db-after "Patient"))))

        (testing "patient history contains two entries from patient 1"
          (is (= 2 (total-num-of-type-changes db-after "Patient")))
          (is (= ["1" "1"] (mapv :id (d/type-history db-after "Patient")))))

        (testing "system history contains two entries from patient 1"
          (is (= 2 (total-num-of-system-changes db-after)))
          (is (= ["1" "1"] (mapv :id (d/system-history db-after))))))))

  (testing "purge, create and purge a patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0"}]]
       [[:patient-purge "0"]]]

      (with-db [db-after node @(d/transact node [[:create {:fhir/type :fhir/Patient :id "0"}]])]
        (testing "the patient exists"
          (is (= ["0"] (mapv :id (d/type-list db-after "Patient")))))

        (testing "instance history contains one entry"
          (is (= 1 (total-num-of-instance-changes db-after "Patient" "0")))
          (is (= ["0"] (mapv :id (d/instance-history db-after "Patient" "0")))))

        (testing "type history contains one entry"
          (is (= 1 (total-num-of-type-changes db-after "Patient")))
          (is (= ["0"] (mapv :id (d/type-history db-after "Patient")))))

        (testing "system history contains one entry"
          (is (= 1 (total-num-of-system-changes db-after)))
          (is (= ["0"] (mapv :id (d/system-history db-after))))))))

  (testing "one patient linked by another patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Patient :id "1"
               :link [{:fhir/type :fhir.Patient/link
                       :other #fhir/Reference{:reference #fhir/string "Patient/0"}
                       :type #fhir/code "seealso"}]}]]]

      (given-failed-future (d/transact node [[:patient-purge "0"]])
        ::anom/category := ::anom/conflict
        ::anom/message := "Referential integrity violated. Resource `Patient/0` should be deleted but is referenced from `Patient/1`.")))

  (testing "one patient linked by another patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0"}]
        [:create {:fhir/type :fhir/Patient :id "1"}]
        [:create {:fhir/type :fhir/Encounter :id "0"
                  :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:create {:fhir/type :fhir/Observation :id "1"
                  :subject #fhir/Reference{:reference #fhir/string "Patient/1"}
                  :encounter #fhir/Reference{:reference #fhir/string "Encounter/0"}}]]]

      (given-failed-future (d/transact node [[:patient-purge "0"]])
        ::anom/category := ::anom/conflict
        ::anom/message := "Referential integrity violated. Resource `Encounter/0` should be deleted but is referenced from `Observation/1`.")))

  (doseq [cmd [[:create {:fhir/type :fhir/Patient :id "0"}]
               [:delete "Patient" "0"]
               [:delete-history "Patient" "0"]
               [:delete-history-version "Patient" "0" 1]
               [:put {:fhir/type :fhir/Patient :id "0"}]]]
    (testing (format "purging an doing a %s the same patient in one transaction fails" (name (first cmd)))
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:create {:fhir/type :fhir/Patient :id "0"}]]]

        (given-failed-future (d/transact node [[:patient-purge "0"] cmd])
          ::anom/category := ::anom/conflict
          ::anom/message := (format "Duplicate transaction commands `purge Patient/0` and `%s Patient/0%s`."
                                    (name (first cmd))
                                    (if (= :delete-history-version (first cmd)) "/_history/1" "")))))))

(defn- index-sizes
  "Returns the numbers of commands indexed by `dup/index` while `f` runs, to
  check them for duplicates or to check references against them."
  [f]
  (let [sizes (atom [])
        index dup/index]
    (with-redefs [dup/index (fn [cmds]
                              (swap! sizes conj (count cmds))
                              (index cmds))]
      (f))
    @sizes))

(deftest transact-patient-purge-create-again-test
  (testing "a patient created again after its purge"
    (doseq [system-config [dtu/no-resource-handle-cache-config config]]
      (with-system-data [{:blaze.db/keys [node]} system-config]
        [[[:create {:fhir/type :fhir/Patient :id "0"}]]]

        (with-db [db-before node]
          @(d/transact node [[:patient-purge "0"]])
          @(d/transact node [[:create {:fhir/type :fhir/Patient :id "0"
                                       :gender #fhir/code "male"}]])

          (testing "the database value before the purge still sees the purged
                    version, also when read repeatedly"
            (dotimes [_ 2]
              (given (d/resource-handle db-before "Patient" "0")
                :t := 1)))

          (testing "a database value after the create sees the new version"
            (with-db [db-after node]
              (given (d/resource-handle db-after "Patient" "0")
                :t := 3)

              (given @(d/pull node (d/resource-handle db-after "Patient" "0"))
                :gender := #fhir/code "male"))))))))

(deftest transact-patient-purge-duplicate-check-test
  (testing "the expansion of a transaction with a single patient purge isn't
            indexed, neither to check it for duplicates, because the expansion
            of a command acts on every resource at most once, nor to check
            references against it, because it writes nothing"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0"}]
        [:create {:fhir/type :fhir/Observation :id "0"
                  :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

      (is (every? #{1} (index-sizes
                        #(deref (d/transact node [[:patient-purge "0"]]))))))))

(def ^:private num-several-parts-observations
  "A number of Observations whose purge commands are verified in several
  parts."
  1000)

(deftest transact-patient-purge-several-parts-test
  (testing "a patient whose purge commands are verified in several parts is
            purged together with its resources"
    (with-system-data [{:blaze.db/keys [node]} config]
      [(into
        [[:create {:fhir/type :fhir/Patient :id "0"}]]
        (map
         (fn [i]
           [:create {:fhir/type :fhir/Observation :id (str i)
                     :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]))
        (range num-several-parts-observations))]

      (with-db [db-after node @(d/transact node [[:patient-purge "0"]])]
        (is (nil? (d/resource-handle db-after "Patient" "0")))
        (is (coll/empty? (d/type-list db-after "Observation")))))))

(def ^:private purge-graph
  "The canonical of the GraphDefinition used in the purge tests."
  "http://example.com/purge|1")

(defn- purge-graph-def
  "Returns a GraphDefinition with the canonical of `purge-graph` and a link from
  the Patient to the nodes of each `[type params]` tuple of `links`."
  [& {:keys [id links security] :or {id "0" security [internal-label]}}]
  (let [node-id #(str (str/lower-case %1) "-" %2)]
    (-> (g-tu/graph-def
         :nodes (into [(g-tu/node "patient" "Patient")]
                      (map-indexed (fn [i [type]] (g-tu/node (node-id type i) type)))
                      links)
         :link (into []
                     (map-indexed (fn [i [type params]] (g-tu/link "patient" (node-id type i) :params params)))
                     links))
        (assoc :id id
               :url #fhir/uri "http://example.com/purge"
               :version #fhir/string "1")
        (cond-> (seq security) (assoc :meta (type/meta {:security security}))))))

(def ^:private default-purge-links
  [["Observation" "subject={ref}"]
   ["Coverage" "beneficiary={ref}"]
   ["Encounter" "patient={ref}"]])

(defn- literal-ref [s]
  (type/reference {:reference (type/string s)}))

(def ^:private resources-of-patient-0-and-1
  "Resources of Patient/0 and Patient/1. Only the Observation/0 and the
  Encounter/0 are about Patient/0. The others only reference Patient/0 in a
  role other than the one the resource is about."
  [[:create {:fhir/type :fhir/Patient :id "0"}]
   [:create {:fhir/type :fhir/Patient :id "1"}]
   [:create {:fhir/type :fhir/Observation :id "0"
             :subject (literal-ref "Patient/0")
             :performer [(literal-ref "Patient/1")]}]
   [:create {:fhir/type :fhir/Encounter :id "0"
             :subject (literal-ref "Patient/0")}]
   [:create {:fhir/type :fhir/Observation :id "1"
             :subject (literal-ref "Patient/1")
             :performer [(literal-ref "Patient/0")]}]
   [:create {:fhir/type :fhir/Coverage :id "0"
             :subscriber (literal-ref "Patient/0")
             :beneficiary (literal-ref "Patient/1")}]
   [:create {:fhir/type :fhir/Group :id "0"
             :type #fhir/code "person"
             :actual #fhir/boolean true
             :member
             [{:fhir/type :fhir.Group/member :entity (literal-ref "Patient/0")}
              {:fhir/type :fhir.Group/member :entity (literal-ref "Patient/1")}]}]])

(defn- remaining-ids [db]
  (into #{} (map (juxt (comp name :fhir/type) :id)) (d/system-list db)))

(deftest transact-patient-purge-graph-test
  (testing "without referential integrity"
    (with-system-data [{:blaze.db/keys [node]} non-referential-integrity-config]
      [resources-of-patient-0-and-1]

      (transact-internal node [[:create (purge-graph-def :links default-purge-links)]])

      (with-db [db-after node @(d/transact node [[:patient-purge "0" purge-graph]])]
        (testing "only the patient and the resources about it are gone"
          (is (= #{["GraphDefinition" "0"] ["Patient" "1"] ["Observation" "1"]
                   ["Coverage" "0"] ["Group" "0"]}
                 (remaining-ids db-after))))

        (testing "the history of the purged resources is gone"
          (is (coll/empty? (d/instance-history db-after "Patient" "0")))
          (is (coll/empty? (d/instance-history db-after "Observation" "0")))
          (is (coll/empty? (d/instance-history db-after "Encounter" "0")))))))

  (testing "with referential integrity"
    (with-system-data [{:blaze.db/keys [node]} config]
      [resources-of-patient-0-and-1]

      (transact-internal node [[:create (purge-graph-def :links default-purge-links)]])

      (testing "the purge fails because of the remaining references"
        (given-failed-future (d/transact node [[:patient-purge "0" purge-graph]])
          ::anom/category := ::anom/conflict
          ::anom/message := "Referential integrity violated. Resource `Patient/0` should be deleted but is referenced from `Coverage/0`, `Group/0`, `Observation/1`."))

      (testing "after removing the remaining references"
        @(d/transact
          node
          [[:put {:fhir/type :fhir/Observation :id "1"
                  :subject (literal-ref "Patient/1")}]
           [:put {:fhir/type :fhir/Coverage :id "0"
                  :subscriber (literal-ref "Patient/1")
                  :beneficiary (literal-ref "Patient/1")}]
           [:put {:fhir/type :fhir/Group :id "0"
                  :type #fhir/code "person"
                  :actual #fhir/boolean true
                  :member
                  [{:fhir/type :fhir.Group/member :entity (literal-ref "Patient/1")}]}]])

        (testing "the purge succeeds"
          (with-db [db-after node @(d/transact node [[:patient-purge "0" purge-graph]])]
            (is (= #{["GraphDefinition" "0"] ["Patient" "1"] ["Observation" "1"]
                     ["Coverage" "0"] ["Group" "0"]}
                   (remaining-ids db-after))))))))

  (testing "a non-existing patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0"}]]]

      (testing "doesn't need the GraphDefinition"
        (with-db [db-after node @(d/transact node [[:patient-purge "1" purge-graph]])]
          (is (= #{["Patient" "0"]} (remaining-ids db-after)))))))

  (testing "a patient referenced from itself"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0"
                  :link [{:fhir/type :fhir.Patient/link
                          :other (literal-ref "Patient/0")
                          :type #fhir/code "seealso"}]}]]]

      (transact-internal node [[:create (purge-graph-def :links default-purge-links)]])

      (with-db [db-after node @(d/transact node [[:patient-purge "0" purge-graph]])]
        (is (= #{["GraphDefinition" "0"]} (remaining-ids db-after))))))

  (testing "fails on"
    (testing "missing GraphDefinition"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:create {:fhir/type :fhir/Patient :id "0"}]]]

        (given-failed-future (d/transact node [[:patient-purge "0" purge-graph]])
          ::anom/category := ::anom/fault
          ::anom/message := "The GraphDefinition `http://example.com/purge|1` for purging Patients wasn't found.")))

    (testing "GraphDefinition with another version"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:create {:fhir/type :fhir/Patient :id "0"}]]]

        (transact-internal node [[:create (purge-graph-def :links default-purge-links)]])

        (given-failed-future (d/transact node [[:patient-purge "0" "http://example.com/purge|2"]])
          ::anom/category := ::anom/fault
          ::anom/message := "The GraphDefinition `http://example.com/purge|2` for purging Patients wasn't found.")))

    (testing "GraphDefinition without internal security label"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:create {:fhir/type :fhir/Patient :id "0"}]
          [:create (purge-graph-def :links default-purge-links :security [])]]]

        (given-failed-future (d/transact node [[:patient-purge "0" purge-graph]])
          ::anom/category := ::anom/fault
          ::anom/message := "The GraphDefinition `http://example.com/purge|1` for purging Patients wasn't found.")))

    (testing "two GraphDefinitions"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:create {:fhir/type :fhir/Patient :id "0"}]]]

        (transact-internal node [[:create (purge-graph-def :id "0" :links default-purge-links)]
                                 [:create (purge-graph-def :id "1" :links default-purge-links)]])

        (given-failed-future (d/transact node [[:patient-purge "0" purge-graph]])
          ::anom/category := ::anom/fault
          ::anom/message := "Found more than one GraphDefinition `http://example.com/purge|1` for purging Patients.")))

    (testing "invalid GraphDefinition"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:create {:fhir/type :fhir/Patient :id "0"}]]]

        (transact-internal node [[:create (purge-graph-def :links [["Observation" "subject={ref},foo"]])]])

        (given-failed-future (d/transact node [[:patient-purge "0" purge-graph]])
          ::anom/category := ::anom/fault
          ::anom/message := "Invalid GraphDefinition `http://example.com/purge|1` for purging Patients: Invalid link with params `subject={ref},foo` with the value `{ref}` combined with other values.")))

    (testing "GraphDefinition outside the restricted subset"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:create {:fhir/type :fhir/Patient :id "0"}]]]

        (transact-internal node [[:create (purge-graph-def :links [["Observation" "status=final&subject={ref}"]])]])

        (given-failed-future (d/transact node [[:patient-purge "0" purge-graph]])
          ::anom/category := ::anom/fault
          ::anom/message := "Invalid GraphDefinition `http://example.com/purge|1` for purging Patients: Invalid link to node `observation-0` with params other than a single parameter with the value `{ref}`.")))

    (testing "GraphDefinition with a link using"
      (doseq [[code msg]
              [["foo" "an unknown search parameter"]
               ["code" "a search parameter of type `token` instead of `reference`"]
               ["specimen" "a reference search parameter not targeting Patient"]]]
        (with-system-data [{:blaze.db/keys [node]} config]
          [[[:create {:fhir/type :fhir/Patient :id "0"}]]]

          (transact-internal node [[:create (purge-graph-def :links [["Observation" (str code "={ref}")]])]])

          (given-failed-future (d/transact node [[:patient-purge "0" purge-graph]])
            ::anom/category := ::anom/fault
            ::anom/message := (format "Invalid GraphDefinition `http://example.com/purge|1` for purging Patients: The link to `Observation` uses %s with code `%s`." msg code)))))))

(defn- expand-patient-purge-duration-sum []
  (:histogram/sum (prom/get tx-u/duration-seconds "main" "expand-patient-purge")))

(deftest transact-patient-purge-graph-duration-test
  (testing "the duration of the expansion includes pulling the GraphDefinition,
            which takes at least one second with the slow resource store"
    (with-system-data [{:blaze.db/keys [node]} slow-resource-store-system]
      [[[:create {:fhir/type :fhir/Patient :id "0"}]]]

      (transact-internal node [[:create (purge-graph-def :links default-purge-links)]])

      (let [sum-before (expand-patient-purge-duration-sum)]
        @(d/transact node [[:patient-purge "0" purge-graph]])

        (is (<= 1 (- (expand-patient-purge-duration-sum) sum-before)))))))

(deftest ^:slow transact-patient-purge-too-many-test
  (log/set-min-level! :info)
  (st/unstrument)
  (testing "works with up to 100,000 history entries"
    (with-system-data [{:blaze.db/keys [node]} config]
      (forv [_ (range 50000)
             active [#fhir/boolean true #fhir/boolean false]]
        [[:put {:fhir/type :fhir/Patient :id "0" :active active}]])

      (with-db [db-before node]
        (with-db [db-after node @(d/transact node [[:patient-purge "0"]])]
          (testing "the patient is gone"
            (is (nil? (d/resource-handle db-after "Patient" "0")))
            (is (zero? (total-num-of-instance-changes db-after "Patient" "0")))
            (is (zero? (total-num-of-type-changes db-after "Patient")))
            (is (zero? (total-num-of-system-changes db-after)))
            (is (coll/empty? (d/instance-history db-after "Patient" "0")))
            (is (coll/empty? (d/type-history db-after "Patient")))
            (is (coll/empty? (d/system-history db-after)))
            (is (coll/empty? (d/changes db-after))))

          (testing "the instance history of db-before still contains 100,000 entries"
            (is (= 100000 (coll/count-reducible (d/instance-history db-before "Patient" "0")))))))))

  (testing "fails on more then 100,000 history entries"
    (with-system-data [{:blaze.db/keys [node]} config]
      (into
       [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean false}]]]
       (for [_ (range 50000)
             active [#fhir/boolean true #fhir/boolean false]]
         [[:put {:fhir/type :fhir/Patient :id "0" :active active}]]))

      (given-failed-future (d/transact node [[:patient-purge "0"]])
        ::anom/category := ::anom/conflict
        ::anom/message := "Deleting the history of `Patient/0` failed because there are more than 100,000 history entries."
        :fhir/issue := "too-costly"))))

(deftest transact-test
  (testing "a transaction with duplicate resources fails"
    (testing "two puts"
      (with-system [{:blaze.db/keys [node]} config]
        (given-failed-future
         (d/transact
          node
          [[:put {:fhir/type :fhir/Patient :id "0"}]
           [:put {:fhir/type :fhir/Patient :id "0"}]])
          ::anom/category := ::anom/incorrect
          ::anom/message := "Duplicate transaction commands `put Patient/0` and `put Patient/0`."
          :blaze.db/tx-cmd-indices := [0 1])))

    (testing "one put and one delete"
      (with-system [{:blaze.db/keys [node]} config]
        (given-failed-future
         (d/transact
          node
          [[:put {:fhir/type :fhir/Patient :id "0"}]
           [:delete "Patient" "0"]])
          ::anom/category := ::anom/incorrect
          ::anom/message := "Duplicate transaction commands `put Patient/0` and `delete Patient/0`."
          :blaze.db/tx-cmd-indices := [0 1])))

    (testing "one put and one delete history"
      (with-system [{:blaze.db/keys [node]} config]
        (given-failed-future
         (d/transact
          node
          [[:put {:fhir/type :fhir/Patient :id "0"}]
           [:delete-history "Patient" "0"]])
          ::anom/category := ::anom/incorrect
          ::anom/message := "Duplicate transaction commands `put Patient/0` and `delete-history Patient/0`."
          :blaze.db/tx-cmd-indices := [0 1])))

    (testing "one put and one delete history version"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]]
         [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

        (given-failed-future
         (d/transact
          node
          [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean false}]
           [:delete-history-version "Patient" "0" 1]])
          ::anom/category := ::anom/incorrect
          ::anom/message := "Duplicate transaction commands `put Patient/0` and `delete-history-version Patient/0/_history/1`."
          :blaze.db/tx-cmd-indices := [0 1])

        (testing "the transaction isn't submitted"
          (with-db [db node]
            (is (= 2 (d/t db)))))))

    (testing "two delete history versions of the same version"
      (with-system [{:blaze.db/keys [node]} config]
        (given-failed-future
         (d/transact
          node
          [[:delete-history-version "Patient" "0" 1]
           [:delete-history-version "Patient" "0" 1]])
          ::anom/category := ::anom/incorrect
          ::anom/message := "Duplicate transaction commands `delete-history-version Patient/0/_history/1` and `delete-history-version Patient/0/_history/1`."
          :blaze.db/tx-cmd-indices := [0 1]))))

  (testing "failed transactions don't leave behind any inspectable data"
    (with-system [{:blaze.db/keys [node]} config]
      (testing "creating an active patient successfully"
        @(d/transact
          node
          [[:create {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]))

      (testing "updating that patient to active=false in a failing transaction"
        (given-failed-future
         (d/transact
          node
          [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean false}]
           [:create {:fhir/type :fhir/Observation :id "0"
                     :subject #fhir/Reference{:reference #fhir/string "Patient/1"}}]])
          ::anom/category := ::anom/conflict))

      (testing "creating a second patient in order to add a successful transaction on top"
        @(d/transact node [[:create {:fhir/type :fhir/Patient :id "1"}]]))

      (with-db [db node]
        (testing "the second patient is found in `db`"
          (given (d/resource-handle db "Patient" "1")
            :id := "1"))

        (testing "the first patient is still active"
          (given @(pull-resource db "Patient" "0")
            :id := "0"
            :active := #fhir/boolean true)))))

  (testing "a transaction violating referential integrity fails"
    (testing "creating an Observation were the subject doesn't exist"
      (testing "create"
        (with-system [{:blaze.db/keys [node]} config]
          (given-failed-future
           (d/transact
            node
            [[:create
              {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]])
            ::anom/category := ::anom/conflict
            ::anom/message := "Referential integrity violated. Resource `Patient/0` doesn't exist.")))

      (testing "put"
        (with-system [{:blaze.db/keys [node]} config]
          (given-failed-future
           (d/transact
            node
            [[:put
              {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]])
            ::anom/category := ::anom/conflict
            ::anom/message := "Referential integrity violated. Resource `Patient/0` doesn't exist."))))

    (testing "creating a List where the entry item will be deleted in the same transaction"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:create {:fhir/type :fhir/Observation :id "0"}]
          [:create {:fhir/type :fhir/Observation :id "1"}]]]

        (given-failed-future
         (d/transact
          node
          [[:create
            {:fhir/type :fhir/List :id "0"
             :entry
             [{:fhir/type :fhir.List/entry
               :item #fhir/Reference{:reference #fhir/string "Observation/0"}}
              {:fhir/type :fhir.List/entry
               :item #fhir/Reference{:reference #fhir/string "Observation/1"}}]}]
           [:delete "Observation" "1"]])
          ::anom/category := ::anom/conflict
          ::anom/message := "Referential integrity violated. Resource `Observation/1` should be deleted but is referenced from `List/0`."))))

  (testing "not enforcing referential integrity"
    (testing "creating an Observation where the subject doesn't exist"
      (testing "create"
        (with-system-data [{:blaze.db/keys [node]} non-referential-integrity-config]
          [[[:create
             {:fhir/type :fhir/Observation :id "0"
              :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

          (with-db [db node]
            (given @(pull-resource db "Observation" "0")
              :fhir/type := :fhir/Observation
              :id := "0"
              [:meta :versionId] := #fhir/id "1"
              [:subject :reference] := #fhir/string "Patient/0"
              [meta :blaze.db/op] := :create))))))

  (testing "creating 1000 transactions in parallel"
    (with-system [{:blaze.db/keys [node]} slow-resource-store-system]
      (let [futures
            (mapv
             #(d/transact node [[:create {:fhir/type :fhir/Patient :id (str %)}]])
             (range 1000))]

        (testing "wait for all transactions finishing"
          @(ac/all-of futures))

        (testing "since we created a patient in every transaction"
          (testing "the number of patients equals the t of the database"
            (is
             (every?
              true?
              (map
               (fn [t]
                 (= t @(d/with-sync-db node t #(ac/completed-future (d/type-total % "Patient")))))
               (range 1000)))))))))

  (testing "with failing resource storage"
    (testing "on put"
      (with-system [{:blaze.db/keys [node]} resource-store-failing-on-put-system]
        (given-failed-future
         (d/transact node [[:put {:fhir/type :fhir/Patient :id "0"}]])
          ::anom/category := ::anom/fault))))

  ;; a failing resource indexer fails the node, so the caller learns that the
  ;; node stopped, while the error itself only goes to the log
  (testing "with failing resource indexer"
    (with-redefs
     [resource-indexer/index-resource
      (fn [_ _ _ _]
        (ac/failed-future (ex-info "msg-121724" (ba/fault "" ::x ::y))))]
      (with-system [{:blaze.db/keys [node]} config]
        (with-global-log-capture [captured "Error while resource indexing: "]
          (given-failed-future
           (d/transact node [[:put {:fhir/type :fhir/Patient :id "0"}]])
            ::anom/category := ::anom/unavailable
            ::anom/message := "The database node `main` stopped because of an unrecoverable error."
            ::x := nil)

          (given (deref captured 1000 ::timeout)
            :level := :error
            [:vargs 1] := "msg-121724"))))))

(def ^:private publishing-lag-config
  (assoc config ::node/publishing-lag-collector
         {:nodes {:blaze.db/node (ig/ref :blaze.db/node)}}))

(defn- publishing-lag
  "Returns the current value of the publishing lag gauge `metric` of `collector`
  of the subscriber with `name`."
  [collector metric name]
  (->> (metrics/collect collector)
       (some #(when (= metric (:name %)) (:samples %)))
       (some #(when (= name (last (:label-values %))) (:value %)))))

(defn- queued-lag
  "Returns the number of transactions currently queued for the subscriber with
  `name`."
  [collector name]
  (publishing-lag collector "blaze_db_node_publishing_lag_transactions" name))

(defn- t-lag
  "Returns the distance in t the examination of the subscriber with `name` is
  currently behind the t of the node."
  [collector name]
  (publishing-lag collector "blaze_db_node_publishing_lag_t" name))

(defn- queue-capacity-config
  "Returns a config with the queue capacity of the changed resources
  subscriptions of the node set to `queue-capacity`, so that a subscriber that
  doesn't consume is behind with a full queue after that many transactions."
  [queue-capacity]
  (assoc-in config [:blaze.db/node :queue-capacity] queue-capacity))

(defn- collect-changed-resources!
  "Subscribes a collector with `name` to the resource handles of `type` changed
  on `node`.

  Returns a CompletableFuture that will complete with a vector of all published
  resource handle vectors after the subscriber received onComplete."
  ([node type]
   (collect-changed-resources! node type "test"))
  ([node type name]
   (let [future (ac/future)]
     (d/subscribe-changes! node type name (flow/collector future))
     future)))

(defn- cancelling-subscriber
  "Returns a subscriber that cancels its subscription immediately, delivering
  `cancelled` afterwards."
  [cancelled]
  (reify Flow$Subscriber
    (onSubscribe [_ subscription]
      (flow/cancel! subscription)
      (deliver cancelled true))
    (onNext [_ _])
    (onError [_ _])
    (onComplete [_])))

(defn- blocking-subscriber
  "Returns a subscriber that blocks in onNext until `release` is delivered,
  delivering `blocking` after it started to block."
  [blocking release]
  (let [subscription (volatile! nil)]
    (reify Flow$Subscriber
      (onSubscribe [_ s]
        (vreset! subscription s)
        (flow/request! s 1))
      (onNext [_ _]
        (deliver blocking true)
        @release
        (flow/request! @subscription 1))
      (onError [_ _])
      (onComplete [_]))))

(defn- recording-type-history
  "Returns a replacement for `d/type-history` that records the database, the
  type, the window of transactions and the transactions actually examined of
  each call in `calls` before delegating to the original.

  The window of a call is the start-t it was called with, which defaults to the
  t of the database used, together with its since-t. The scanned transactions
  are recorded while the reducible collection of the call is consumed, so they
  show how far the scan of the type history really went."
  [calls]
  (let [type-history d/type-history]
    (fn [db type & more]
      (let [scanned (atom [])]
        (swap! calls conj {:db db :type type :since-t (d/since-t db)
                           :start-t (or (first more) (d/t db))
                           :scanned scanned})
        (eduction
         (map (fn [handle] (swap! scanned conj (:t handle)) handle))
         (apply type-history db type more))))))

(defn- gated-type-history
  "Returns a replacement for `d/type-history` that blocks the first call made
  after `armed` was delivered until `release` is delivered, delivering
  `blocked` when it starts to block.

  Blocking the publishing loop inside a round lets the test change the state of
  the node while that round is in progress, so that the following round finds
  subscriptions at different queued-t ready at the same time."
  [armed blocked release]
  (let [type-history d/type-history
        gated (atom false)]
    (fn [& args]
      (when (and (realized? armed) (compare-and-set! gated false true))
        (deliver blocked true)
        @release)
      (apply type-history args))))

(defn- deliveries
  "Returns a vector of `n` promises, one per expected delivery of a
  `delivering-subscriber`."
  [n]
  (vec (repeatedly n promise)))

(defn- delivering-subscriber
  "Returns a subscriber that requests nothing on its own, delivering its
  `subscription` in onSubscribe, so that the test controls when it consumes,
  and the i-th resource handle vector it receives to the i-th promise of
  `deliveries`, so that the test can wait for individual deliveries."
  [subscription deliveries]
  (let [n (atom -1)]
    (reify Flow$Subscriber
      (onSubscribe [_ s] (deliver subscription s))
      (onNext [_ handles] (some-> (nth deliveries (swap! n inc) nil) (deliver handles)))
      (onError [_ _])
      (onComplete [_]))))

(defn- non-requesting-subscriber
  "Returns a subscriber that never requests anything, delivering `completed`
  after it received onComplete."
  ([] (non-requesting-subscriber (promise)))
  ([completed]
   (reify Flow$Subscriber
     (onSubscribe [_ _])
     (onNext [_ _])
     (onError [_ _])
     (onComplete [_] (deliver completed true)))))

(defn- failing-subscriber
  "Returns a subscriber that throws an exception with `msg` in onNext,
  completing `future` exceptionally with the error it receives."
  [msg future]
  (reify Flow$Subscriber
    (onSubscribe [_ s] (flow/request! s 1))
    (onNext [_ _] (throw (Exception. ^String msg)))
    (onError [_ e] (ac/complete-exceptionally! future e))
    (onComplete [_])))

(def ^:private cancelled-subscriber-msg
  "Remove the changed Task resources subscriber test because it cancelled its subscription.")

(def ^:private slow-subscriber-msg
  "The changed Task resources subscriber test doesn't consume fast enough. Transactions are still indexed, but its publishing lag will grow.")

(deftest subscribe-changes-test
  (testing "a subscriber that cancels its subscription is dropped"
    (with-system [{:blaze.db/keys [node]} config]
      (with-global-log-capture [captured cancelled-subscriber-msg]
        (let [cancelled (promise)
              processor (flow/take 1)
              future (flow/collect processor)]
          (is (nil? (d/subscribe-changes! node "Task" "test"
                                          (cancelling-subscriber cancelled))))
          (d/subscribe-changes! node "Task" "other" processor)

          (is (true? (deref cancelled 10000 nil)))

          (testing "the cancelled subscription is removed"
            (given (deref captured 10000 ::timeout)
              :level := :warn))

          @(d/transact node [[:create {:fhir/type :fhir/Task :id "0"}]])

          (testing "the other subscriber still receives the handles"
            (given (deref future 10000 ::timeout)
              count := 1
              [0 count] := 1
              [0 0 :fhir/type] := :fhir/Task
              [0 0 :id] := "0"))))))

  (testing "a subscriber that cancels in onSubscribe isn't published to"
    ;; the subscription isn't registered while its subscriber receives
    ;; onSubscribe, so cancelling removes nothing. Registering it afterwards
    ;; without noticing that it ended would publish to it forever
    (with-global-log-capture [_ cancelled-subscriber-msg]
      (with-system [{:blaze.db/keys [node]
                     ::node/keys [publishing-lag-collector]} publishing-lag-config]
        (let [cancelled (promise)]
          (d/subscribe-changes! node "Task" "test" (cancelling-subscriber cancelled))

          (is (true? (deref cancelled 10000 nil)))

          (testing "the subscription is gone, so it has no publishing lag either"
            (is (nil? (queued-lag publishing-lag-collector "test")))
            (is (nil? (t-lag publishing-lag-collector "test"))))))))

  (testing "with a subscriber failing in onNext, the subscription is dropped"
    (with-system [{:blaze.db/keys [node]} config]
      (with-global-log-capture
        [captured "Remove the changed Task resources subscriber test because of: msg-104953"]
        (let [future (ac/future)
              processor (flow/take 1)
              other-future (flow/collect processor)]
          (d/subscribe-changes! node "Task" "test" (failing-subscriber "msg-104953" future))
          (d/subscribe-changes! node "Task" "other" processor)

          @(d/transact node [[:create {:fhir/type :fhir/Task :id "0"}]])

          (testing "the failing subscriber receives the error"
            (given-failed-future future
              ::anom/message := "msg-104953"))

          (testing "the failing subscription is removed"
            (given (deref captured 10000 ::timeout)
              :level := :warn))

          (testing "the other subscriber still receives the handles"
            (given (deref other-future 10000 ::timeout)
              count := 1
              [0 0 :id] := "0"))))))

  (testing "an error while determining the changed handles stops the node"
    (with-system [{:blaze.db/keys [node]} config]

      (let [future (collect-changed-resources! node "Task")]

        (with-redefs [d/type-history (fn [& _] (throw (Exception. "msg-121500")))]

          @(d/transact node [[:create {:fhir/type :fhir/Task :id "0"}]])

          (testing "the subscriber learns that the node stopped instead of being left with a silent gap"
            (given-failed-future future
              ::anom/category := ::anom/unavailable
              ::anom/message := "The database node `main` stopped because of an unrecoverable error."))

          (testing "the node doesn't complete transactions anymore"
            (given-failed-future (node/tx-result node 100)
              ::anom/category := ::anom/unavailable
              ::anom/message := "The database node `main` stopped because of an unrecoverable error."))))))

  (testing "an indexing error closes the subscriptions"
    (with-redefs
     [resource-indexer/index-resource
      (fn [_ _ _ _]
        (ac/failed-future (ba/ex-anom (ba/fault "msg-134851"))))]
      (with-system [{:blaze.db/keys [node]} config]

        (let [future (collect-changed-resources! node "Task")]

          (given-failed-future (d/transact node [[:create {:fhir/type :fhir/Task :id "0"}]])
            ::anom/category := ::anom/unavailable
            ::anom/message := "The database node `main` stopped because of an unrecoverable error.")

          (testing "the subscriber learns that the node stopped"
            (given-failed-future future
              ::anom/category := ::anom/unavailable
              ::anom/message := "The database node `main` stopped because of an unrecoverable error."))))))

  (testing "a subscriber that doesn't consume fast enough"
    (let [lag-collector (promise)]
      (with-system [{:blaze.db/keys [node]
                     ::node/keys [publishing-lag-collector]}
                    (assoc-in publishing-lag-config [:blaze.db/node :queue-capacity] 1)]
        (deliver lag-collector publishing-lag-collector)

        (let [blocking (promise)
              release (promise)
              processor (flow/take 2)
              future (flow/collect processor)]
          (d/subscribe-changes! node "Task" "slow" (blocking-subscriber blocking release))
          (d/subscribe-changes! node "Patient" "fast" processor)

          (try
            @(d/transact node [[:create {:fhir/type :fhir/Task :id "0"}]])

            (is (true? (deref blocking 10000 nil)))

            ;; fills the queue of the slow subscriber, so that the following
            ;; transactions can't be queued for it anymore
            @(d/transact node [[:create {:fhir/type :fhir/Task :id "1"}]])
            @(d/transact node [[:create {:fhir/type :fhir/Task :id "2"}]])

            (testing "the subscriber of the other type still receives its handles"
              @(d/transact node [[:create {:fhir/type :fhir/Patient :id "0"}]])
              @(d/transact node [[:create {:fhir/type :fhir/Patient :id "1"}]])

              (given (deref future 10000 ::timeout)
                count := 2
                [0 0 :id] := "0"
                [1 0 :id] := "1"))

            (testing "the queued transactions of the slow subscriber are exposed"
              (is (pos? (queued-lag publishing-lag-collector "slow"))))

            (testing "the distance its examination is behind the node is exposed"
              ;; unlike the queued transactions, this doesn't saturate at the
              ;; queue capacity, so it shows how far behind the subscriber is
              (is (pos? (t-lag publishing-lag-collector "slow"))))

            (testing "the subscriber of the other type has no lag"
              (is (zero? (queued-lag publishing-lag-collector "fast")))
              (is (zero? (t-lag publishing-lag-collector "fast"))))

            (finally
              ;; releases the blocking subscriber, so that closing the node
              ;; doesn't have to wait for it
              (deliver release nil)))))))

  (testing "a subscriber that is behind with a full queue is logged as slow"
    ;; a round queues everything it determined, so a subscription only falls
    ;; behind when the publishing loop finds its queue full while transactions
    ;; are left to publish
    (with-global-log-capture [captured slow-subscriber-msg]
      (with-system [{:blaze.db/keys [node]} (queue-capacity-config 2)]
        (d/subscribe-changes! node "Task" "test" (non-requesting-subscriber))

        ;; fills the queue of the subscriber, which doesn't demand anything
        ;; yet, so that it lags behind by all the following transactions
        @(d/transact node [[:create {:fhir/type :fhir/Task :id "0"}]])
        @(d/transact node [[:create {:fhir/type :fhir/Task :id "1"}]])
        @(d/transact node [[:create {:fhir/type :fhir/Task :id "2"}]])

        (given (deref captured 10000 ::timeout)
          :level := :warn))))

  (testing "a subscriber that lags behind catches up in windows of at most its free slots"
    (let [calls (atom [])]
      (with-redefs [d/type-history (recording-type-history calls)]
        (with-system [{:blaze.db/keys [node]} (queue-capacity-config 4)]
          (let [subscription (promise)
                deliveries (deliveries 2)]
            (d/subscribe-changes! node "Task" "test" (delivering-subscriber subscription deliveries))

            ;; fills the queue of the subscriber, which doesn't demand anything
            ;; yet, so that it lags behind by all the following transactions
            @(d/transact node [[:create {:fhir/type :fhir/Task :id "0"}]])
            @(d/transact node [[:create {:fhir/type :fhir/Task :id "1"}]])
            @(d/transact node [[:create {:fhir/type :fhir/Task :id "2"}]])
            @(d/transact node [[:create {:fhir/type :fhir/Task :id "3"}]])
            @(d/transact node [[:create {:fhir/type :fhir/Task :id "4"}]])
            @(d/transact node [[:create {:fhir/type :fhir/Task :id "5"}]])
            @(d/transact node [[:create {:fhir/type :fhir/Task :id "6"}]])
            @(d/transact node [[:create {:fhir/type :fhir/Task :id "7"}]])

            (let [rounds (count @calls)]

              (testing "the subscriber receives the transactions it lags behind"
                ;; consuming half of the queue wakes up the publishing loop, so
                ;; that it determines the changed handles again while the
                ;; subscription is still far behind the t of the node
                (flow/request! (deref subscription 10000 nil) 2)

                (given (deref (nth deliveries 1) 10000 ::timeout)
                  count := 1
                  [0 :id] := "1"))

              (testing "the window of the next round covers only the space freed"
                ;; the queue of four holds the first four transactions, of which
                ;; two were consumed, so the round examines the two transactions
                ;; after them instead of the four its capacity would allow
                (is (true? (wait-for calls #(< rounds (count %)))))

                (given (last @calls)
                  :since-t := 4
                  :start-t := 6))))))))

  (testing "with a subscriber that lags behind and another one that is caught up"
    (let [armed (promise)
          blocked (promise)
          release (promise)
          calls (atom [])]
      (with-redefs [d/type-history (recording-type-history calls)]
        (with-redefs [d/type-history (gated-type-history armed blocked release)]
          (with-system [{:blaze.db/keys [node]} (queue-capacity-config 1)]
            (let [slow-subscription (promise)
                  fast-subscription (promise)
                  fast-deliveries (deliveries 4)]
              (d/subscribe-changes! node "Task" "slow" (delivering-subscriber slow-subscription (deliveries 1)))
              (d/subscribe-changes! node "Patient" "fast" (delivering-subscriber fast-subscription fast-deliveries))
              (flow/request! (deref fast-subscription 10000 nil) 100)

              (try
                ;; fills the queue of the slow subscriber, so that its queued-t
                ;; stays at this transaction
                @(d/transact node [[:create {:fhir/type :fhir/Task :id "0"}]])

                @(d/transact node [[:create {:fhir/type :fhir/Patient :id "0"}]])
                @(d/transact node [[:create {:fhir/type :fhir/Task :id "1"}]
                                   [:create {:fhir/type :fhir/Patient :id "1"}]])
                @(d/transact node [[:create {:fhir/type :fhir/Patient :id "2"}]])

                ;; the fast subscriber examined all transactions of the node by
                ;; now, so that the publishing loop waits for the next one
                (given (deref (nth fast-deliveries 2) 10000 ::timeout)
                  [0 :id] := "2")

                (deliver armed true)

                ;; frees the queue of the slow subscriber, so that the
                ;; publishing loop starts a round with only it ready and blocks
                ;; in it
                (flow/request! (deref slow-subscription 10000 nil) 1)
                (is (true? (deref blocked 10000 nil)))

                ;; makes the fast subscription ready again while that round is in
                ;; progress, so that the next round finds both ready, the slow one
                ;; far behind the fast one
                @(d/transact node [[:create {:fhir/type :fhir/Patient :id "3"}]])
                (deliver release nil)

                (testing "the one that lags behind doesn't set the other one back"
                  ;; a round has to end at the end of the window it was
                  ;; determined for. Determining a single window from the
                  ;; smallest queued-t of all ready subscriptions would end the
                  ;; round of a subscriber that is caught up before its
                  ;; queued-t, setting it back and delivering the transactions
                  ;; in between a second time.
                  (given (deref (nth fast-deliveries 3) 10000 ::timeout)
                    count := 1
                    [0 :id] := "3"))

                ;; the round that examines both types is the last one, because
                ;; it leaves the slow subscriber with a full queue and the fast
                ;; one caught up
                (is (true? (wait-for calls #(= #{"Task" "Patient"}
                                               (into #{} (map :type) (take-last 2 %))))))

                (let [{task "Task" patient "Patient"}
                      (into {} (map (juxt :type identity)) (take-last 2 @calls))]

                  (testing "the changed handles of both types are determined with a single database value"
                    (is (identical? (:db task) (:db patient)))

                    (testing "spanning the windows of both subscriptions"
                      (given task
                        :since-t := 2
                        :start-t := 3)

                      (given patient
                        :since-t := 2
                        :start-t := 5)))

                  (testing "the transactions of the type that is caught up are not re-examined"
                    ;; the database value reaches back to the queued-t of the
                    ;; subscriber that lags behind, but the type history of the
                    ;; other type stops at the first transaction it doesn't need
                    ;; anymore, without reaching the changed Patient of the
                    ;; transaction the subscriber that lags behind is examined
                    ;; for
                    (is (= [5 4] @(:scanned patient)))))

                (finally
                  ;; releases the publishing loop, so that closing the node
                  ;; doesn't have to wait for it
                  (deliver release nil)))))))))

  (testing "closing the node doesn't wait for a subscriber that never consumes"
    (with-global-log-capture [dropped "Dropped the changed Task resources of 1 transaction(s) for the subscriber test because the node was closed before it consumed them."]
      (with-global-log-capture [unexamined "Never examined the transactions after t = 1 up to t = 2 for the changed Task resources subscriber test because the node was closed before they could be published to it."]
        (let [completed (promise)]
          ;; would block forever on a regression, because closing the node waits
          ;; for the publishing to finish
          (with-system [{:blaze.db/keys [node]} (queue-capacity-config 1)]
            (d/subscribe-changes! node "Task" "test" (non-requesting-subscriber completed))

            @(d/transact node [[:create {:fhir/type :fhir/Task :id "0"}]])
            @(d/transact node [[:create {:fhir/type :fhir/Task :id "1"}]]))

          (testing "the subscriber completes"
            (is (true? (deref completed 10000 nil))))

          (testing "the queued transaction is logged as dropped"
            (given (deref dropped 10000 ::timeout)
              :level := :warn))

          (testing "the transaction its queue had no space for is logged as never examined"
            (given (deref unexamined 10000 ::timeout)
              :level := :warn))))))

  (testing "closing the node waits for a delivery in progress"
    ;; a delivery is subscriber code running against the node, so closing has to
    ;; wait for it. Otherwise Integrant would start to shut down the components
    ;; the node depends on while a subscriber still queries it
    (let [blocking (promise)
          release (promise)
          {:blaze.db/keys [node] :as system} (ig/init config)]
      (d/subscribe-changes! node "Task" "test" (blocking-subscriber blocking release))

      @(d/transact node [[:create {:fhir/type :fhir/Task :id "0"}]])

      (is (true? (deref blocking 10000 nil)))

      ;; yields whether the delivery finished before the system was halted
      (let [halted (future (ig/halt! system) (realized? release))]

        (testing "halting doesn't finish while the delivery is in progress"
          (is (identical? ::timeout (deref halted 100 ::timeout))))

        (deliver release true)

        (testing "halting finishes after the delivery finished"
          (is (true? (deref halted 10000 ::timeout)))))))

  (testing "closing the node waits for the delivery of a cancelled subscription"
    ;; cancelling removes the subscription from the node, but its thread still
    ;; runs subscriber code until the delivery it is in finished
    (with-global-log-capture [_ cancelled-subscriber-msg]
      (let [blocking (promise)
            release (promise)
            subscription (volatile! nil)
            {:blaze.db/keys [node] :as system} (ig/init config)]
        (d/subscribe-changes!
         node "Task" "test"
         (reify Flow$Subscriber
           (onSubscribe [_ s] (vreset! subscription s) (flow/request! s 1))
           (onNext [_ _]
             (flow/cancel! @subscription)
             (deliver blocking true)
             @release)
           (onError [_ _])
           (onComplete [_])))

        @(d/transact node [[:create {:fhir/type :fhir/Task :id "0"}]])

        (is (true? (deref blocking 10000 nil)))

        ;; yields whether the delivery finished before the system was halted
        (let [halted (future (ig/halt! system) (realized? release))]

          (testing "halting doesn't finish while the delivery is in progress"
            (is (identical? ::timeout (deref halted 100 ::timeout))))

          (deliver release true)

          (testing "halting finishes after the delivery finished"
            (is (true? (deref halted 10000 ::timeout))))))))

  ;; the error that stopped the node isn't reported, because it can come from
  ;; any depth of the node. It is logged where it happens instead
  (testing "a subscriber subscribed after the node failed receives the failure"
    (with-redefs
     [resource-indexer/index-resource
      (fn [_ _ _ _]
        (ac/failed-future (ba/ex-anom (ba/fault "msg-142136"))))]
      (with-system [{:blaze.db/keys [node]} config]

        (let [future (collect-changed-resources! node "Task")]

          (given-failed-future (d/transact node [[:create {:fhir/type :fhir/Task :id "0"}]])
            ::anom/category := ::anom/unavailable
            ::anom/message := "The database node `main` stopped because of an unrecoverable error.")

          ;; completes after the subscriptions were closed
          (given-failed-future future
            ::anom/category := ::anom/unavailable
            ::anom/message := "The database node `main` stopped because of an unrecoverable error."))

        (testing "the subscriber receives the failure instead of waiting forever"
          (given-failed-future (collect-changed-resources! node "Task")
            ::anom/category := ::anom/unavailable
            ::anom/message := "The database node `main` stopped because of an unrecoverable error.")))))

  (testing "a subscriber subscribed after the node was closed completes"
    (let [node (promise)]
      (with-system [{n :blaze.db/node} config]
        (deliver node n))

      (testing "the subscriber completes instead of waiting forever"
        (is (= [] (deref (collect-changed-resources! @node "Task") 10000 ::timeout))))))

  (testing "closing the node completes the subscribers"
    (let [future (promise)]
      (with-system [{:blaze.db/keys [node]} config]
        (deliver future (collect-changed-resources! node "Task")))

      (is (= [] (deref @future 10000 ::timeout)))))

  (testing "with one task"
    (with-system [{:blaze.db/keys [node]} config]

      (let [processor (flow/take 1)
            future (flow/collect processor)]
        (d/subscribe-changes! node "Task" "test" processor)

        @(d/transact node [[:create {:fhir/type :fhir/Task :id "0"}]])

        (given @future
          count := 1
          [0 count] := 1
          [0 0 :fhir/type] := :fhir/Task
          [0 0 :id] := "0"))))

  (testing "with two tasks in one transaction"
    (with-system [{:blaze.db/keys [node]} config]

      (let [processor (flow/take 1)
            future (flow/collect processor)]
        (d/subscribe-changes! node "Task" "test" processor)

        @(d/transact node [[:create {:fhir/type :fhir/Task :id "0"}]
                           [:create {:fhir/type :fhir/Task :id "1"}]])

        (given @future
          count := 1
          [0 count] := 2
          [0 0 :fhir/type] := :fhir/Task
          [0 0 :id] := "0"
          [0 1 :fhir/type] := :fhir/Task
          [0 1 :id] := "1"))))

  (testing "with two tasks in two transaction"
    (with-system [{:blaze.db/keys [node]} config]

      (let [processor (flow/take 2)
            future (flow/collect processor)]
        (d/subscribe-changes! node "Task" "test" processor)

        @(d/transact node [[:create {:fhir/type :fhir/Task :id "0"}]])
        @(d/transact node [[:create {:fhir/type :fhir/Task :id "1"}]])

        (given @future
          count := 2
          [0 count] := 1
          [0 0 :fhir/type] := :fhir/Task
          [0 0 :id] := "0"
          [1 count] := 1
          [1 0 :fhir/type] := :fhir/Task
          [1 0 :id] := "1"))))

  (testing "transactions not changing resources of the type are not published"
    (with-system [{:blaze.db/keys [node]} config]

      (let [processor (flow/take 1)
            future (flow/collect processor)]
        (d/subscribe-changes! node "Task" "test" processor)

        ;; would be published as empty vector of resource handles on a regression
        @(d/transact node [[:create {:fhir/type :fhir/Patient :id "0"}]])
        @(d/transact node [[:create {:fhir/type :fhir/Task :id "0"}]])

        (given @future
          count := 1
          [0 count] := 1
          [0 0 :fhir/type] := :fhir/Task
          [0 0 :id] := "0"))))

  (testing "with one task after one failing transaction"
    (with-system [{:blaze.db/keys [node]} config]

      (let [processor (flow/take 1)
            future (flow/collect processor)]
        (d/subscribe-changes! node "Task" "test" processor)

        ;; failing transaction is not published
        (given-failed-future (d/transact node [[:put {:fhir/type :fhir/Task :id "0"}
                                                [:if-match 2]]])
          ::anom/category := ::anom/conflict)

        @(d/transact node [[:create {:fhir/type :fhir/Task :id "0"}]])

        (given @future
          count := 1
          [0 count] := 1
          [0 0 :fhir/type] := :fhir/Task
          [0 0 :id] := "0"))))

  (testing "with two subscribers of the same type"
    (with-system [{:blaze.db/keys [node]} config]

      (let [processor-1 (flow/take 1)
            processor-2 (flow/take 1)
            future-1 (flow/collect processor-1)
            future-2 (flow/collect processor-2)
            type-history d/type-history
            num-scans (atom 0)]
        (d/subscribe-changes! node "Task" "test-1" processor-1)
        (d/subscribe-changes! node "Task" "test-2" processor-2)

        (with-redefs [d/type-history
                      (fn [& args]
                        (swap! num-scans inc)
                        (apply type-history args))]

          @(d/transact node [[:create {:fhir/type :fhir/Task :id "0"}]])

          (doseq [future [future-1 future-2]]
            (given @future
              count := 1
              [0 count] := 1
              [0 0 :fhir/type] := :fhir/Task
              [0 0 :id] := "0"))

          ;; the changed handles are determined only once for both subscriptions
          (is (= 1 @num-scans))))))

  (testing "publishing doesn't block the indexer"
    (let [num-scans (atom 0)]
      (with-system [{:blaze.db/keys [node]
                     ::node/keys [publishing-lag-collector]} publishing-lag-config]

        (let [processor (flow/take 3)
              future (flow/collect processor)
              type-history d/type-history
              publishing-started (promise)
              release-publishing (promise)]
          (d/subscribe-changes! node "Task" "test" processor)

          ;; blocks the first publishing round until release-publishing is
          ;; delivered
          (with-redefs [d/type-history
                        (fn [& args]
                          (swap! num-scans inc)
                          (deliver publishing-started true)
                          @release-publishing
                          (apply type-history args))]

            (try
              (let [first-tx (d/transact node [[:create {:fhir/type :fhir/Task :id "0"}]])]

                (is (true? (deref publishing-started 10000 nil)))

                ;; the following transactions are still indexed, so the derefs
                ;; have to be bounded because they would block forever on a
                ;; regression
                (is (some? (deref (d/transact node [[:create {:fhir/type :fhir/Task :id "1"}]])
                                  10000 nil)))
                (is (some? (deref (d/transact node [[:create {:fhir/type :fhir/Task :id "2"}]])
                                  10000 nil)))

                (testing "the three unpublished transactions are exposed as the distance in t"
                  ;; nothing is queued yet, because the round that determines
                  ;; their changed handles is still blocked. So a publisher that
                  ;; is slow is only visible in the distance
                  (is (zero? (queued-lag publishing-lag-collector "test")))
                  (is (= 3.0 (t-lag publishing-lag-collector "test"))))

                (deliver release-publishing nil)

                @first-tx

                (testing "every transaction is published separately and in order"
                  (given @future
                    count := 3
                    [0 count] := 1
                    [0 0 :id] := "0"
                    [1 count] := 1
                    [1 0 :id] := "1"
                    [2 count] := 1
                    [2 0 :id] := "2")))
              (finally
                ;; the publishing blocks the changed resources publisher thread,
                ;; which would never be released if a deref above throws,
                ;; because closing the node waits for the publishing to finish
                (deliver release-publishing nil))))))

      (testing "the transactions committed while publishing are coalesced into one round"
        (is (= 2 @num-scans))))))

(def system-clock-config
  (assoc-in config [::tx-log/local :clock] (ig/ref :blaze.test/system-clock)))

(def step-clock-config
  (assoc-in config [::tx-log/local :clock] (ig/ref :blaze.test/step-clock)))

(defn- count-type-query [db type clauses]
  (when-ok [query (d/compile-type-query db type clauses)]
    @(d/count-query db query)))

(defn- pull-type-query
  ([db type clauses]
   (ba/try-anomaly
    (when-ok [handles (d/type-query db type clauses)]
      @(d/pull-many db (vec handles)))))
  ([db type clauses start-id]
   (ba/try-anomaly
    (when-ok [handles (d/type-query db type clauses start-id)]
      @(d/pull-many db (vec handles))))))

(defmacro given-type-query
  "Combines `pull-type-query` with `count-type-query`. Assumes that the first
  line of assertions is `count := x` because it takes the count from it."
  [db type clauses & [_count-sym _eq-sym count :as body]]
  `(do (given (pull-type-query ~db ~type ~clauses)
         ~@body)
       (is (= ~count (count-type-query ~db ~type ~clauses)))))

(defn- pull-compartment-query
  ([db code id type clauses]
   (when-ok [handles (d/compartment-query db code id type clauses)]
     @(d/pull-many db (vec handles))))
  ([db code id type clauses start-id]
   (when-ok [handles (d/compartment-query db code id type clauses start-id)]
     @(d/pull-many db (vec handles)))))

(defn- pull-system-list
  ([db]
   @(d/pull-many db (vec (d/system-list db))))
  ([db start-type start-id]
   @(d/pull-many db (vec (d/system-list db start-type start-id)))))

(defn- count-system-query [db clauses]
  (when-ok [query (d/compile-system-query db clauses)]
    @(d/count-query db query)))

(defn- pull-system-query
  ([db clauses]
   (ba/try-anomaly
    (when-ok [handles (d/system-query db clauses)]
      @(d/pull-many db (vec handles)))))
  ([db clauses start-type start-id]
   (ba/try-anomaly
    (when-ok [query (d/compile-system-query db clauses)]
      @(d/pull-many db (vec (d/execute-query db query start-type start-id)))))))

(defmacro given-system-query
  "Combines `pull-system-query` with `count-system-query`. Assumes that the
  first line of assertions is `count := x` because it takes the count from it."
  [db clauses & [_count-sym _eq-sym count :as body]]
  `(do (given (pull-system-query ~db ~clauses)
         ~@body)
       (is (= ~count (count-system-query ~db ~clauses)))))

(def ^:private plus-1 (time/plus Instant/EPOCH (time/seconds 1)))
(def ^:private plus-2 (time/plus Instant/EPOCH (time/seconds 2)))
(def ^:private plus-4 (time/plus Instant/EPOCH (time/seconds 4)))

(def ^:private since-step-clock-config
  "Like `step-clock-config` but with the first transaction at `plus-1`."
  (assoc step-clock-config :blaze.test/step-clock {:start plus-1}))

(deftest since-test
  (testing "with one patient only"
    (with-system-data [{:blaze.db/keys [node]} since-step-clock-config]
      [[[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "male"}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "female"}]]]

      (with-db [db node 1]
        (is (= 1 (:t (d/resource-handle db "Patient" "0")))))
      (is (= plus-1 (:blaze.db.tx/instant (d/tx node 1))))

      (with-db [db-2 node]
        (is (= 2 (:t (d/resource-handle db-2 "Patient" "0"))))
        (is (= plus-2 (:blaze.db.tx/instant (d/tx node 2))))

        (testing "since-t"
          (is (= 0 (d/since-t db-2)))
          (is (= 0 (d/since-t (d/since db-2 Instant/EPOCH))))
          (is (= 1 (d/since-t (d/since db-2 plus-1)))))

        (testing "multiple calls to since"
          (is (= 1 (-> db-2 (d/since Instant/EPOCH) (d/since plus-1) d/since-t))))

        (let [db-1->2 (d/since db-2 plus-1)
              dbs [db-1->2 db-2]]
          (testing "since db looks the same as db"
            (doseq [db dbs]
              (given @(pull-resource db "Patient" "0")
                :id := "0"
                [:meta :versionId] := #fhir/id "2"
                :gender := #fhir/code "female"))
            (is (apply = (map d/t dbs)))
            (is (apply = (map d/t dbs))))

          (testing "total on since-db is not implemented"
            (given (d/type-total db-1->2 "Patient")
              ::anom/category := ::anom/unsupported
              ::anom/message := "Total is not supported on since-dbs.")
            (given (d/system-total db-1->2)
              ::anom/category := ::anom/unsupported
              ::anom/message := "Total is not supported on since-dbs."))

          (testing "the total number of type and system changes is missing on a since-db"
            (is (nil? (total-num-of-type-changes db-1->2 "Patient")))
            (is (nil? (total-num-of-system-changes db-1->2))))

          (testing "since-db history is truncated"
            (is (apply < (map #(total-num-of-instance-changes % "Patient" "0") dbs)))
            (doseq [val [(pull-instance-history db-1->2 "Patient" "0")
                         (pull-type-history db-1->2 "Patient")
                         (pull-system-history db-1->2)]]
              (given val
                count := 1
                [0 :gender] := #fhir/code "female"
                [0 :meta :versionId] := #fhir/id "2"))
            (is (= (total-num-of-instance-changes db-1->2 "Patient" "0") 1)))))))

  (testing "with multiple resources"
    (with-system-data [{:blaze.db/keys [node]} since-step-clock-config]
      [[[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "male"}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "female"}]]
       [[:put {:fhir/type :fhir/Patient :id "1" :gender #fhir/code "male"}]
        [:put {:fhir/type :fhir/Condition :id "2"
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "system"
                    :code #fhir/code "code-a"}]}
               :subject #fhir/Reference{:reference #fhir/string "Patient/1"}}]]
       [[:put {:fhir/type :fhir/Patient :id "1" :gender #fhir/code "female"}]]]

      (with-db [db-4 node]
        (testing "since-t"
          (is (= 0 (d/since-t db-4)))
          (is (= 0 (d/since-t (d/since db-4 Instant/EPOCH))))
          (is (= 2 (d/since-t (d/since db-4 plus-2))))
          (is (= 4 (d/since-t (d/since db-4 plus-4)))))

        (testing "multiple calls to since"
          (is (= 0 (-> db-4 (d/since plus-4) (d/since Instant/EPOCH) d/since-t)))
          (is (= 2 (-> db-4 (d/since plus-4) (d/since plus-2) d/since-t)))
          (is (= 2 (-> db-4 (d/since Instant/EPOCH) (d/since plus-2) d/since-t)))
          (is (= 4 (-> db-4 (d/since Instant/EPOCH) (d/since plus-4) d/since-t))))

        (testing "db since EPOCH is same as db"
          (let [db-0->4 (d/since db-4 Instant/EPOCH)
                dbs [db-4 db-0->4]]
            (is (apply = (map d/t dbs)))
            (is (apply = (map d/t dbs)))
            (is (apply = (map d/since-t dbs)))
            (is (apply = (map d/system-total dbs)))
            (is (apply = (map #(d/type-total % "Patient") dbs)))
            (is (apply = (map #(pull-type-list % "Patient") dbs)))
            (is (apply = (map #(pull-type-history % "Patient") dbs)))
            (is (apply = (map #(pull-instance-history % "Patient" "0") dbs)))
            (is (apply = (map #(pull-instance-history % "Patient" "1") dbs)))
            (is (apply = (map pull-system-list dbs)))
            (is (apply = (map pull-system-history dbs)))
            (is (apply = (map #(d/resource-handle % "Patient" "0") dbs)))
            (is (apply = (map #(d/resource-handle % "Patient" "1") dbs)))
            (is (apply = (map total-num-of-system-changes dbs)))
            (is (apply = (map #(total-num-of-type-changes % "Patient") dbs)))
            (is (apply = (map #(total-num-of-instance-changes % "Patient" "0") dbs)))
            (is (apply = (map #(total-num-of-instance-changes % "Patient" "1") dbs)))))

        (let [db2->4 (d/since db-4 plus-2)
              dbs [db2->4 db-4]]
          (testing "since db looks the same as db for changed instances"
            (doseq [db dbs]
              (given @(pull-resource db "Patient" "1")
                :id := "1"
                [:meta :versionId] := #fhir/id "4"
                :gender := #fhir/code "female"))

            (is (apply = (map d/t dbs)))
            (is (apply = (map d/t dbs)))
            (is (apply = (map #(total-num-of-instance-changes % "Patient" "1") dbs))))

          (testing "since db has limited view"
            (is (apply < (map #(total-num-of-instance-changes % "Patient" "0") dbs)))

            (given (pull-type-list db2->4 "Patient")
              count := 1
              [0 :id] := "1"
              [0 :meta :versionId] := #fhir/id "4")

            (is (nil? (d/resource-handle db2->4 "Patient" "0")))

            (given @(pull-resource db2->4 "Patient" "1")
              :id := "1"
              [:meta :versionId] := #fhir/id "4")

            (given (pull-system-history db2->4)
              count := 3
              [0 :id] := "1"
              [0 :fhir/type] := :fhir/Patient
              [0 :meta :versionId] := #fhir/id "4"
              [0 :gender] := #fhir/code "female"
              [1 :id] := "2"
              [1 :fhir/type] := :fhir/Condition
              [1 :meta :versionId] := #fhir/id "3"
              [2 :id] := "1"
              [2 :fhir/type] := :fhir/Patient
              [2 :meta :versionId] := #fhir/id "3"
              [2 :gender] := #fhir/code "male")

            (given (pull-system-list db2->4)
              count := 2
              [0 :id] := "2"
              [0 :fhir/type] := :fhir/Condition
              [0 :meta :versionId] := #fhir/id "3"
              [1 :id] := "1"
              [1 :fhir/type] := :fhir/Patient
              [1 :meta :versionId] := #fhir/id "4"
              [1 :gender] := #fhir/code "female")

            (given-type-query db2->4 "Patient" [["gender" "female"]]
              count := 1
              [0 :id] := "1")

            (given (pull-type-history db2->4 "Patient")
              count := 2
              [0 :id] := "1"
              [0 :meta :versionId] := #fhir/id "4"
              [0 :gender] := #fhir/code "female"
              [1 :id] := "1"
              [1 :meta :versionId] := #fhir/id "3"
              [1 :gender] := #fhir/code "male")

            (given (pull-instance-history db2->4 "Patient" "1")
              count := 2
              [0 :meta :versionId] := #fhir/id "4"
              [0 :gender] := #fhir/code "female"
              [1 :meta :versionId] := #fhir/id "3"
              [1 :gender] := #fhir/code "male")

            (let [clauses [["code" "system|code-a"]]]
              (with-db [db node]
                (given (pull-compartment-query db "Patient" "1" "Condition" clauses)
                  count := 1
                  [0 :fhir/type] := :fhir/Condition
                  [0 :id] := "2"
                  [0 :meta :versionId] := #fhir/id "3")))))

        (testing "db since now is empty"
          (let [db-4->4 (d/since db-4 plus-4)
                dbs [db-4->4 db-4]]
            (is (apply = (map d/t dbs)))
            (is (apply = (map d/t dbs)))
            (is (empty? (pull-type-list db-4->4 "Patient")))
            (is (empty? (pull-type-history db-4->4 "Patient")))
            (is (empty? (pull-instance-history db-4->4 "Patient" "0")))
            (is (empty? (pull-instance-history db-4->4 "Patient" "1")))
            (is (empty? (pull-system-list db-4->4)))
            (is (empty? (pull-system-history db-4->4)))
            (is (nil? (d/resource-handle db-4->4 "Patient" "0")))
            (is (nil? (d/resource-handle db-4->4 "Patient" "1")))
            (is (zero? (total-num-of-instance-changes db-4->4 "Patient" "0")))
            (is (zero? (total-num-of-instance-changes db-4->4 "Patient" "1"))))))))

  (testing "an instant of a transaction newer than the database"
    (with-system-data [{:blaze.db/keys [node]} since-step-clock-config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

      (with-db [db node 1]
        (let [db (d/since db plus-2)]
          (testing "since-t doesn't exceed t"
            (is (= 1 (d/since-t db))))

          (testing "the instance total is zero"
            (is (= 0 (total-num-of-instance-changes db "Patient" "0"))))

          (testing "the history is empty"
            (is (coll/empty? (d/system-history db)))
            (is (coll/empty? (d/type-history db "Patient")))
            (is (coll/empty? (d/instance-history db "Patient" "0"))))))))

  (testing "a history purge after since-t of versions created before"
    (with-system-data [{:blaze.db/keys [node]} since-step-clock-config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]
       [[:delete-history "Patient" "0"]]]

      (with-db [db node]
        (let [db (d/since db plus-2)]
          (testing "the history is empty"
            (is (coll/empty? (d/system-history db)))
            (is (coll/empty? (d/type-history db "Patient")))
            (is (coll/empty? (d/instance-history db "Patient" "0"))))

          (testing "the instance total is zero"
            (is (zero? (total-num-of-instance-changes db "Patient" "0"))))

          (testing "the total number of type and system changes is missing"
            (is (nil? (total-num-of-type-changes db "Patient")))
            (is (nil? (total-num-of-system-changes db)))))))))

(deftest t-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]]
     [[:put {:fhir/type :fhir/Patient :id "1"}]]]

    (testing "the newest t is 2"
      (with-db [db node]
        (is (= 2 (d/t db)))))

    (testing "the t of a DB at 1 is 1"
      (with-db [db node 1]
        (is (= 1 (d/t db)))))

    (testing "the printed representation contains the t"
      (with-db [db node]
        (is (= "Db[t=2]" (pr-str db)))))))

(deftest tx-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put {:fhir/type :fhir/Patient :id "id-142136"}]]]

    (with-db [db node]
      (given (d/tx db (d/t db))
        :blaze.db.tx/instant := Instant/EPOCH))))

;; ---- Instance-Level Functions ----------------------------------------------

(deftest resource-handle-test
  (testing "a new node does not contain a resource"
    (with-system [{:blaze.db/keys [node]} config]
      (with-db [db node]
        (is (nil? (d/resource-handle db "Patient" "foo"))))))

  (testing "a resource handle"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0"}]]]

      (with-db [db node]
        (let [resource-handle (d/resource-handle db "Patient" "0")]
          (testing "is actually one"
            (is (some? (d/resource-handle? resource-handle))))

          (testing "is not deleted"
            (is (not (d/deleted? resource-handle))))))))

  (testing "doesn't find a resource handle with prefix of its id"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "00"}]]]

      (with-db [db node]
        (is (nil? (d/resource-handle db "Patient" "0"))))))

  (testing "a node contains a resource after a create transaction"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0"}]]]

      (testing "pull"
        (with-db [db node]
          (given @(pull-resource db "Patient" "0")
            :fhir/type := :fhir/Patient
            :id := "0"
            [:meta :versionId] := #fhir/id "1"
            [meta :blaze.db/tx :blaze.db/t] := 1
            [meta :blaze.db/num-changes] := 1
            [meta :blaze.resource/hash] := nil)))

      (testing "pull-content"
        (with-db [db node]
          (given @(d/pull-content node (d/resource-handle db "Patient" "0"))
            :fhir/type := :fhir/Patient
            :id := "0"
            :meta := nil)))

      (testing "number of changes is 1"
        (with-db [db node]
          (is (= 1 (:num-changes (d/resource-handle db "Patient" "0"))))))))

  (testing "a node contains a resource after a put transaction"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (with-db [db node]
        (given @(pull-resource db "Patient" "0")
          :fhir/type := :fhir/Patient
          :id := "0"
          [:meta :versionId] := #fhir/id "1"
          [meta :blaze.db/tx :blaze.db/t] := 1
          [meta :blaze.db/num-changes] := 1))))

  (testing "a deleted resource"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]
       [[:delete "Patient" "0"]]]

      (testing "is not deleted"
        (with-db [db node]
          (is (d/deleted? (d/resource-handle db "Patient" "0")))))

      (testing "is flagged"
        (with-db [db node]
          (given @(pull-resource db "Patient" "0")
            :fhir/type := :fhir/Patient
            :id := "0"
            [:meta :versionId] := #fhir/id "2"
            [meta :blaze.db/op] := :delete
            [meta :blaze.db/tx :blaze.db/t] := 2))))))

;; ---- Type-Level Functions --------------------------------------------------

(deftest type-list-and-total-test
  (testing "a new node has no patients"
    (with-system [{:blaze.db/keys [node]} config]
      (with-db [db node]
        (is (coll/empty? (d/type-list db "Patient")))
        (is (zero? (d/type-total db "Patient"))))))

  (testing "a node with one patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (with-db [db node]
        (testing "has one list entry"
          (is (= 1 (d/type-total db "Patient"))))

        (testing "contains that patient"
          (given (pull-type-list db "Patient")
            count := 1
            [0 :fhir/type] := :fhir/Patient
            [0 :id] := "0"
            [0 :meta :fhir/type] := :fhir/Meta
            [0 :meta :versionId] := #fhir/id "1"
            [0 :meta :lastUpdated] := #fhir/instant #system/date-time "1970-01-01T00:00:00Z")))))

  (testing "a node with one deleted patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]
       [[:delete "Patient" "0"]]]

      (testing "doesn't contain it in the list"
        (with-db [db node]
          (is (coll/empty? (d/type-list db "Patient")))
          (is (zero? (d/type-total db "Patient")))))))

  (testing "a node with one recreated patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]
       [[:delete "Patient" "0"]]
       [[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (testing "has one list entry"
        (with-db [db node]
          (is (= 1 (coll/count-reducible (d/type-list db "Patient"))))
          (is (= 1 (d/type-total db "Patient")))))))

  (testing "a node with two patients in two transactions"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]
       [[:put {:fhir/type :fhir/Patient :id "1"}]]]

      (with-db [db node]
        (testing "has two list entries"
          (is (= 2 (d/type-total db "Patient"))))

        (testing "contains both patients in id order"
          (given (pull-type-list db "Patient")
            count := 2
            [0 :fhir/type] := :fhir/Patient
            [0 :id] := "0"
            [0 :meta :versionId] := #fhir/id "1"
            [1 :fhir/type] := :fhir/Patient
            [1 :id] := "1"
            [1 :meta :versionId] := #fhir/id "2"))

        (testing "it is possible to start with the second patient"
          (given (pull-type-list db "Patient" "1")
            count := 1
            [0 :fhir/type] := :fhir/Patient
            [0 :id] := "1"
            [0 :meta :versionId] := #fhir/id "2"))

        (testing "overshooting the start-id returns an empty collection"
          (is (zero? (coll/count-reducible (d/type-list db "Patient" "2"))))))))

  (testing "a node with two patients in one transaction"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Patient :id "1"}]]]

      (with-db [db node]
        (testing "has two list entries"
          (is (= 2 (d/type-total db "Patient"))))

        (testing "contains both patients in id order"
          (given (pull-type-list db "Patient")
            count := 2
            [0 :fhir/type] := :fhir/Patient
            [0 :id] := "0"
            [0 :meta :versionId] := #fhir/id "1"
            [1 :fhir/type] := :fhir/Patient
            [1 :id] := "1"
            [1 :meta :versionId] := #fhir/id "1"))

        (testing "it is possible to start with the second patient"
          (given (pull-type-list db "Patient" "1")
            count := 1
            [0 :fhir/type] := :fhir/Patient
            [0 :id] := "1"
            [0 :meta :versionId] := #fhir/id "1"))

        (testing "overshooting the start-id returns an empty collection"
          (is (coll/empty? (d/type-list db "Patient" "2")))))))

  (testing "a node with one updated patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean false}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

      (with-db [db node]
        (testing "has one list entry"
          (is (= 1 (d/type-total db "Patient"))))

        (testing "contains the updated patient"
          (given (pull-type-list db "Patient")
            count := 1
            [0 :fhir/type] := :fhir/Patient
            [0 :id] := "0"
            [0 :active] := #fhir/boolean true
            [0 :meta :versionId] := #fhir/id "2")))))

  (testing "a node with resources of different types"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]
       [[:put {:fhir/type :fhir/Observation :id "0"}]]]

      (testing "has one patient list entry"
        (with-db [db node]
          (is (= 1 (coll/count-reducible (d/type-list db "Patient"))))
          (is (= 1 (d/type-total db "Patient")))))

      (testing "has one observation list entry"
        (with-db [db node]
          (is (= 1 (coll/count-reducible (d/type-list db "Observation"))))
          (is (= 1 (d/type-total db "Observation")))))))

  (testing "the database is immutable"
    (testing "while updating a patient"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean false}]]]

        (with-db [db node]
          @(d/transact node [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]])

          (testing "the original database"
            (testing "has still only one list entry"
              (is (= 1 (d/type-total db "Patient"))))

            (testing "contains still the original patient"
              (given (pull-type-list db "Patient")
                count := 1
                [0 :fhir/type] := :fhir/Patient
                [0 :id] := "0"
                [0 :active] := #fhir/boolean false
                [0 :meta :versionId] := #fhir/id "1"))))))

    (testing "while adding another patient"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

        (with-db [db node]
          @(d/transact node [[:put {:fhir/type :fhir/Patient :id "1"}]])

          (testing "the original database"
            (testing "has still only one patient"
              (is (= 1 (d/type-total db "Patient"))))

            (testing "contains still only the first patient"
              (given (pull-type-list db "Patient")
                count := 1
                [0 :fhir/type] := :fhir/Patient
                [0 :id] := "0"
                [0 :meta :versionId] := #fhir/id "1")))))))

  (testing "resources will be returned in lexical id order"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Patient :id "00"}]]]

      (with-db [db node]
        (given (pull-type-list db "Patient")
          count := 2
          [0 :id] := "0"
          [1 :id] := "00"))))

  (testing "type lists can be processed twice"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Patient :id "1"}]]]

      (with-db [db node]
        (let [coll (d/type-list db "Patient")]
          (is (= "0" (:id (coll/first coll))))
          (is (= ["0" "1"] (mapv :id coll))))))))

(defn- explain-type-query [db type clauses]
  (when-ok [query (d/compile-type-query db type clauses)]
    (d/explain-query db query)))

(defn- check-start-ids
  "Checks that the type query of `clauses` starting at each of its results
  returns the remaining results. Returns the ids of all results."
  [db type clauses]
  (let [ids (mapv :id (pull-type-query db type clauses))]
    (doseq [[idx start-id] (map-indexed vector ids)]
      (testing (str "starting at " start-id)
        (is (= (subvec ids idx)
               (mapv :id (pull-type-query db type clauses start-id))))))
    ids))

(deftest type-query-test
  (with-system [{:blaze.db/keys [node]} config]
    (testing "a new node has no patients"
      (with-db [db node]
        (is (coll/empty? (d/type-query db "Patient" [["gender" "male"]])))
        (is (coll/empty? (d/type-query db "Patient" [["gender" "male"]] "0")))))

    (testing "sort clauses are only allowed at first position"
      (with-db [db node]
        (given (d/type-query db "Patient" [["gender" "male"]
                                           [:sort "_lastUpdated" :desc]])
          ::anom/category := ::anom/incorrect
          ::anom/message := "Sort clauses are only allowed at first position.")))

    (testing "unknown search-param in sort clause"
      (with-db [db node]
        (given (d/type-query db "Patient" [[:sort "foo" :desc]])
          ::anom/category := ::anom/incorrect
          ::anom/message := "Unknown search-param `foo` in sort clause."))))

  (testing "a node with one patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

      (with-db [db node]
        (testing "the patient can be found"
          (given-type-query db "Patient" [["active" "true"]]
            count := 1
            [0 :fhir/type] := :fhir/Patient
            [0 :id] := "0"))

        (testing "an unknown search-param errors"
          (given (d/type-query db "Patient" [["foo" "bar"]
                                             ["active" "true"]])
            ::anom/category := ::anom/not-found
            ::anom/message := "The search-param with code `foo` and type `Patient` was not found.")

          (testing "with start id"
            (given (d/type-query db "Patient" [["foo" "bar"]
                                               ["active" "true"]]
                                 "0")
              ::anom/category := ::anom/not-found
              ::anom/message := "The search-param with code `foo` and type `Patient` was not found."))))))

  (testing "a node with two patients in one transaction"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]
        [:put {:fhir/type :fhir/Patient :id "1" :active #fhir/boolean false}]]]

      (with-db [db node]
        (testing "only the active patient will be found"
          (given-type-query db "Patient" [["active" "true"]]
            count := 1
            [0 :fhir/type] := :fhir/Patient
            [0 :id] := "0"))

        (testing "only the non-active patient will be found"
          (given-type-query db "Patient" [["active" "false"]]
            count := 1
            [0 :fhir/type] := :fhir/Patient
            [0 :id] := "1"))

        (testing "both patients will be found"
          (given-type-query db "Patient" [["active" "true" "false"]]
            count := 2
            [0 :fhir/type] := :fhir/Patient
            [0 :id] := "0"
            [1 :fhir/type] := :fhir/Patient
            [1 :id] := "1")))))

  (testing "search by token"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]
        [:put {:fhir/type :fhir/Patient :id "1" :active #fhir/boolean false}]
        [:put {:fhir/type :fhir/Patient :id "2" :active #fhir/boolean true}]]
       [[:delete "Patient" "2"]]]

      (with-db [db node]
        (testing "the deleted patient isn't returned"
          (given-type-query db "Patient" [["active" "true"]]
            count := 1
            [0 :fhir/type] := :fhir/Patient
            [0 :id] := "0"))))

    (testing "works with variable length ids"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/Patient :id "1" :active #fhir/boolean true}]
          [:put {:fhir/type :fhir/Patient :id "10" :active #fhir/boolean true}]]]

        (with-db [db node]
          (given-type-query db "Patient" [["active" "true"]]
            count := 2
            [0 :fhir/type] := :fhir/Patient
            [0 :id] := "1"
            [1 :fhir/type] := :fhir/Patient
            [1 :id] := "10")))))

  (testing "does not find the deleted active patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]
        [:put {:fhir/type :fhir/Patient :id "1" :active #fhir/boolean true}]]
       [[:delete "Patient" "1"]]]

      (with-db [db node]
        (given-type-query db "Patient" [["active" "true"]]
          count := 1
          [0 :fhir/type] := :fhir/Patient
          [0 :id] := "0"))))

  (testing "does not find the updated patient that is no longer active"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]
        [:put {:fhir/type :fhir/Patient :id "1" :active #fhir/boolean true}]]
       [[:put {:fhir/type :fhir/Patient :id "1" :active #fhir/boolean false}]]]

      (with-db [db node]
        (given-type-query db "Patient" [["active" "true"]]
          count := 1
          [0 :fhir/type] := :fhir/Patient
          [0 :id] := "0"))))

  (testing "a node with three patients in one transaction"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]
        [:put {:fhir/type :fhir/Patient :id "1" :active #fhir/boolean false}]
        [:put {:fhir/type :fhir/Patient :id "2" :active #fhir/boolean true}]]]

      (with-db [db node]
        (testing "two active patients will be found"
          (let [clauses [["active" "true"]]]
            (given-type-query db "Patient" clauses
              count := 2
              [0 :id] := "0"
              [1 :id] := "2")

            (testing "it is possible to start with the second patient"
              (given (pull-type-query db "Patient" clauses "2")
                count := 1
                [0 :id] := "2")))))))

  (testing "Patient phonetic"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :name [#fhir/HumanName{:family #fhir/string "Doe" :given [#fhir/string "John"]}]}]]]

      (with-db [db node]
        (testing "family"
          (given-type-query db "Patient" [["phonetic" "Day"]]
            count := 1
            [0 :id] := "0")

          (testing "with matcher"
            (let [matcher (d/compile-type-matcher node "Patient" [["phonetic" "Day"]])
                  xform (d/matcher-transducer db matcher)]
              (given (into [] xform (d/type-list db "Patient"))
                count := 1
                [0 :id] := "0"))))

        (testing "given"
          (given-type-query db "Patient" [["phonetic" "Jane"]]
            count := 1
            [0 :id] := "0")))))

  (testing "Patient with very long name"
    (let [long-name (apply str (repeat 1000 "a"))]
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/Patient :id "0"
                 :active #fhir/boolean true
                 :name [(type/human-name {:family (type/string long-name)})]}]]]

        (with-db [db node]
          (testing "as first clause"
            (given (pull-type-query db "Patient" [["family" long-name]])
              count := 1
              [0 :id] := "0"))

          (testing "as second clause"
            (given (pull-type-query db "Patient" [["active" "true"]
                                                  ["family" long-name]])
              count := 1
              [0 :id] := "0"))))))

  (testing "Patient with random name"
    (satisfies-prop 100
      (prop/for-all [name fg/string-value]
        (with-system-data [{:blaze.db/keys [node]} config]
          [[[:put {:fhir/type :fhir/Patient :id "0"
                   :active #fhir/boolean true
                   :name [(type/human-name {:family (type/string name)})]}]]]

          (call-with-db node
                        (fn [db]
                          (testing "as first clause"
                            (given-type-query db "Patient" [["family" name]]
                              count := 1
                              [0 :id] := "0"))

                          (testing "as second clause"
                            (given-type-query db "Patient" [["active" "true"]
                                                            ["family" name]]
                              count := 1
                              [0 :id] := "0"))))))))

  (testing "Patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "id-0"
               :meta #fhir/Meta{:profile [#fhir/canonical "http://example.com/profile-uri-145024"]}
               :identifier [#fhir/Identifier{:value #fhir/string "0"}]
               :active #fhir/boolean false
               :gender #fhir/code "male"
               :birthDate #fhir/date #system/date "2020-02-08"
               :deceased #fhir/boolean true
               :address
               [#fhir/Address{:line [#fhir/string "Philipp-Rosenthal-Straße 27"]
                              :city #fhir/string "Leipzig"}]
               :name [#fhir/HumanName{:family #fhir/string "Müller"}]}]
        [:put {:fhir/type :fhir/Patient :id "id-1"
               :active #fhir/boolean true
               :gender #fhir/code "female"
               :birthDate #fhir/date #system/date "2020-02"
               :address [#fhir/Address{:city #fhir/string "Berlin"}]
               :telecom
               [#fhir/ContactPoint
                 {:system #fhir/code "email"
                  :value #fhir/string "foo@bar.baz"}
                #fhir/ContactPoint
                 {:system #fhir/code "phone"
                  :value #fhir/string "0815"}]}]
        [:put {:fhir/type :fhir/Patient :id "id-2"
               :active #fhir/boolean false
               :gender #fhir/code "female"
               :birthDate #fhir/date #system/date "2020"
               :deceased #fhir/dateTime #system/date-time "2020-03"
               :address
               [#fhir/Address{:line [#fhir/string "Liebigstraße 20a"]
                              :city #fhir/string "Leipzig"}]
               :name [#fhir/HumanName{:family #fhir/string "Schmidt"}]}]
        [:put {:fhir/type :fhir/Patient :id "id-3"
               :birthDate #fhir/date #system/date "2019"}]
        [:put {:fhir/type :fhir/Patient :id "id-4"
               :birthDate #fhir/date #system/date "2021"}]
        [:put {:fhir/type :fhir/Patient :id "id-5"}]]
       [[:delete "Patient" "id-5"]]]

      (with-db [db node]
        (testing "_id"
          (given-type-query db "Patient" [["_id" "id-1"]]
            count := 1
            [0 :id] := "id-1"))

        (testing "_lastUpdated"
          (testing "all resources are created at EPOCH"
            (given-type-query db "Patient" [["_lastUpdated" "1970-01-01"]]
              count := 5))

          (testing "no resource is created after EPOCH"
            (given-type-query db "Patient" [["_lastUpdated" "gt1970-01-02"]]
              count := 0)))

        (testing "_profile"
          (given-type-query db "Patient" [["_profile" "http://example.com/profile-uri-145024"]]
            count := 1
            [0 :id] := "id-0"))

        (testing "active"
          (given-type-query db "Patient" [["active" "true"]]
            count := 1
            [0 :id] := "id-1"))

        (testing "gender and active"
          (given-type-query db "Patient" [["gender" "female"]
                                          ["active" "true" "false"]]
            count := 2
            [0 :id] := "id-1"
            [1 :id] := "id-2"))

        (testing "address with line"
          (testing "in first position"
            (given-type-query db "Patient" [["address" "Liebigstraße"]]
              count := 1
              [0 :id] := "id-2"))

          (testing "in second position"
            (given-type-query db "Patient" [["gender" "female"]
                                            ["address" "Liebigstraße"]]
              count := 1
              [0 :id] := "id-2")))

        (testing "address with city"
          (testing "full result"
            (given-type-query db "Patient" [["address" "Leipzig"]]
              count := 2
              [0 :id] := "id-0"
              [1 :id] := "id-2"))

          (testing "it is possible to start with the second patient"
            (given (pull-type-query db "Patient" [["address" "Leipzig"]] "id-2")
              count := 1
              [0 :id] := "id-2")))

        (testing "address-city full"
          (given-type-query db "Patient" [["address-city" "Leipzig"]]
            count := 2
            [0 :id] := "id-0"
            [1 :id] := "id-2"))

        (testing "address-city prefix"
          (testing "full result"
            (given-type-query db "Patient" [["address-city" "Leip"]]
              count := 2
              [0 :id] := "id-0"
              [1 :id] := "id-2"))

          (testing "it is possible to start with the second patient"
            (given (pull-type-query db "Patient" [["address-city" "Leip"]] "id-2")
              count := 1
              [0 :id] := "id-2")))

        (testing "address-city and family prefix"
          (given-type-query db "Patient" [["address-city" "Leip"]
                                          ["family" "Sch"]]
            count := 1
            [0 :id] := "id-2"))

        (testing "address-city and gender"
          (given-type-query db "Patient" [["address-city" "Leipzig"]
                                          ["gender" "female"]]
            count := 1
            [0 :id] := "id-2"))

        (testing "gender and address-city with multiple values"
          (given-type-query db "Patient" [["gender" "female"]
                                          ["address-city" "Leipzig" "Berlin"]]
            count := 2
            [0 :id] := "id-1"
            [1 :id] := "id-2"))

        (testing "birthdate"
          (testing "without a prefix (same as eq)"
            (testing "with day precision"
              (testing "fully containing three patients"
                (given-type-query db "Patient" [["birthdate" "2020"]]
                  count := 3
                  [0 :id] := "id-2"
                  [1 :id] := "id-1"
                  [2 :id] := "id-0")

                (testing "it is possible to start with the second patient"
                  (given (pull-type-query db "Patient" [["birthdate" "2020"]] "id-1")
                    count := 2
                    [0 :id] := "id-1"
                    [1 :id] := "id-0"))

                (testing "it is possible to start with the third patient"
                  (given (pull-type-query db "Patient" [["birthdate" "2020"]] "id-0")
                    count := 1
                    [0 :id] := "id-0")))

              (testing "fully containing two patients"
                (given-type-query db "Patient" [["birthdate" "2020-02"]]
                  count := 2
                  [0 :id] := "id-1"
                  [1 :id] := "id-0")

                (testing "it is possible to start with the second patient"
                  (given (pull-type-query db "Patient" [["birthdate" "2020-02"]] "id-0")
                    count := 1
                    [0 :id] := "id-0")))

              (testing "fully containing one patient"
                (given-type-query db "Patient" [["birthdate" "2020-02-08"]]
                  count := 1
                  [0 :id] := "id-0"))

              (testing "fully containing no patient"
                (given-type-query db "Patient" [["birthdate" "2020-02-09"]]
                  count := 0))))

          (testing "with `eq` prefix"
            (given-type-query db "Patient" [["birthdate" "eq2020"]]
              count := 3
              [0 :id] := "id-2"
              [1 :id] := "id-1"
              [2 :id] := "id-0"))

          (testing "with ge prefix"
            (testing "with day precision"
              (testing "overlapping four patients"
                (testing "starting at the most specific birthdate"
                  (given-type-query db "Patient" [["birthdate" "ge2020-02-08"]]
                    count := 4
                    [0 :id] := "id-2"
                    [1 :id] := "id-1"
                    [2 :id] := "id-0"
                    [3 :id] := "id-4")

                  (testing "it is possible to start with the second patient"
                    (given (pull-type-query db "Patient" [["birthdate" "ge2020-02-08"]] "id-1")
                      count := 3
                      [0 :id] := "id-1"
                      [1 :id] := "id-0"
                      [2 :id] := "id-4"))

                  (testing "it is possible to start with the third patient"
                    (given (pull-type-query db "Patient" [["birthdate" "ge2020-02-08"]] "id-0")
                      count := 2
                      [0 :id] := "id-0"
                      [1 :id] := "id-4"))

                  (testing "it is possible to start with the fourth patient"
                    (given (pull-type-query db "Patient" [["birthdate" "ge2020-02-08"]] "id-4")
                      count := 1
                      [0 :id] := "id-4")))

                (testing "starting before the most specific birthdate"
                  (given-type-query db "Patient" [["birthdate" "ge2020-02-07"]]
                    count := 4
                    [0 :id] := "id-2"
                    [1 :id] := "id-1"
                    [2 :id] := "id-0"
                    [3 :id] := "id-4")))

              (testing "overlapping three patients"
                (testing "starting after the most specific birthdate"
                  (given-type-query db "Patient" [["birthdate" "ge2020-02-09"]]
                    count := 3
                    [0 :id] := "id-2"
                    [1 :id] := "id-1"
                    [2 :id] := "id-4"))

                (testing "starting at the last day of 2020-02"
                  (given-type-query db "Patient" [["birthdate" "ge2020-02-29"]]
                    count := 3
                    [0 :id] := "id-2"
                    [1 :id] := "id-1"
                    [2 :id] := "id-4")))

              (testing "overlapping two patients"
                (testing "starting at the first day of 2020-03"
                  (given-type-query db "Patient" [["birthdate" "ge2020-03-01"]]
                    count := 2
                    [0 :id] := "id-2"
                    [1 :id] := "id-4"))

                (testing "starting at the last day of 2020"
                  (given-type-query db "Patient" [["birthdate" "ge2020-12-31"]]
                    count := 2
                    [0 :id] := "id-2"
                    [1 :id] := "id-4")))

              (testing "overlapping one patient"
                (testing "starting at the first day of 2021"
                  (given-type-query db "Patient" [["birthdate" "ge2021-01-01"]]
                    count := 1
                    [0 :id] := "id-4")))

              (testing "overlapping no patient"
                (testing "starting at the first day of 2022"
                  (given-type-query db "Patient" [["birthdate" "ge2022-01-01"]]
                    count := 0)))))

          (testing "with gt prefix"
            (testing "with day precision"
              (testing "overlapping three patients"
                (testing "starting at the most specific birthdate"
                  (given-type-query db "Patient" [["birthdate" "gt2020-02-08"]]
                    count := 3
                    [0 :id] := "id-2"
                    [1 :id] := "id-1"
                    [2 :id] := "id-4")

                  (testing "it is possible to start with the second patient"
                    (given (pull-type-query db "Patient" [["birthdate" "gt2020-02-08"]] "id-1")
                      count := 2
                      [0 :id] := "id-1"
                      [1 :id] := "id-4"))

                  (testing "it is possible to start with the third patient"
                    (given (pull-type-query db "Patient" [["birthdate" "gt2020-02-08"]] "id-4")
                      count := 1
                      [0 :id] := "id-4")))

                (testing "starting before the most specific birthdate"
                  (given-type-query db "Patient" [["birthdate" "gt2020-02-07"]]
                    count := 4
                    [0 :id] := "id-2"
                    [1 :id] := "id-1"
                    [2 :id] := "id-0"
                    [3 :id] := "id-4")))

              (testing "overlapping three patients"
                (testing "starting after the most specific birthdate"
                  (given-type-query db "Patient" [["birthdate" "gt2020-02-09"]]
                    count := 3
                    [0 :id] := "id-2"
                    [1 :id] := "id-1"
                    [2 :id] := "id-4"))

                (testing "starting at the last day of 2020-02"
                  (given-type-query db "Patient" [["birthdate" "gt2020-02-29"]]
                    count := 2
                    [0 :id] := "id-2"
                    [1 :id] := "id-4")))

              (testing "overlapping two patients"
                (testing "starting at the first day of 2020-03"
                  (given-type-query db "Patient" [["birthdate" "gt2020-03-01"]]
                    count := 2
                    [0 :id] := "id-2"
                    [1 :id] := "id-4"))

                (testing "starting at the last day of 2020"
                  (given-type-query db "Patient" [["birthdate" "gt2020-12-31"]]
                    count := 1
                    [0 :id] := "id-4")))

              (testing "overlapping one patient"
                (testing "starting at the first day of 2021"
                  (given-type-query db "Patient" [["birthdate" "gt2021-01-01"]]
                    count := 1
                    [0 :id] := "id-4")))

              (testing "overlapping no patient"
                (testing "starting at the first day of 2022"
                  (given-type-query db "Patient" [["birthdate" "gt2022-01-01"]]
                    count := 0)))))

          (testing "with lt prefix"
            (testing "with day precision"
              (testing "overlapping three patients"
                (testing "starting at the most specific birthdate"
                  (given-type-query db "Patient" [["birthdate" "lt2020-02-08"]]
                    count := 3
                    [0 :id] := "id-3"
                    [1 :id] := "id-2"
                    [2 :id] := "id-1")

                  (testing "it is possible to start with the second patient"
                    (given (pull-type-query db "Patient" [["birthdate" "lt2020-02-08"]] "id-2")
                      count := 2
                      [0 :id] := "id-2"
                      [1 :id] := "id-1"))

                  (testing "it is possible to start with the third patient"
                    (given (pull-type-query db "Patient" [["birthdate" "lt2020-02-08"]] "id-1")
                      count := 1
                      [0 :id] := "id-1")))

                (testing "starting after the most specific birthdate"
                  (given-type-query db "Patient" [["birthdate" "lt2020-02-09"]]
                    count := 4
                    [0 :id] := "id-3"
                    [1 :id] := "id-2"
                    [2 :id] := "id-1"
                    [3 :id] := "id-0")))))

          (testing "with le prefix"
            (testing "with day precision"
              (testing "overlapping four patients"
                (testing "starting at the most specific birthdate"
                  (given-type-query db "Patient" [["birthdate" "le2020-02-08"]]
                    count := 4
                    [0 :id] := "id-3"
                    [1 :id] := "id-2"
                    [2 :id] := "id-1"
                    [3 :id] := "id-0")

                  (testing "it is possible to start with the second patient"
                    (given (pull-type-query db "Patient" [["birthdate" "le2020-02-08"]] "id-2")
                      count := 3
                      [0 :id] := "id-2"
                      [1 :id] := "id-1"
                      [2 :id] := "id-0"))

                  (testing "it is possible to start with the third patient"
                    (given (pull-type-query db "Patient" [["birthdate" "le2020-02-08"]] "id-1")
                      count := 2
                      [0 :id] := "id-1"
                      [1 :id] := "id-0"))

                  (testing "it is possible to start with the fourth patient"
                    (given (pull-type-query db "Patient" [["birthdate" "le2020-02-08"]] "id-0")
                      count := 1
                      [0 :id] := "id-0")))

                (testing "starting after the most specific birthdate"
                  (given-type-query db "Patient" [["birthdate" "le2020-02-09"]]
                    count := 4
                    [0 :id] := "id-3"
                    [1 :id] := "id-2"
                    [2 :id] := "id-1"
                    [3 :id] := "id-0")))

              (testing "overlapping three patients"
                (testing "starting before the most specific birthdate"
                  (given-type-query db "Patient" [["birthdate" "le2020-02-07"]]
                    count := 3
                    [0 :id] := "id-3"
                    [1 :id] := "id-2"
                    [2 :id] := "id-1"))

                (testing "starting at the first day of 2020-02"
                  (given-type-query db "Patient" [["birthdate" "le2020-02-01"]]
                    count := 3
                    [0 :id] := "id-3"
                    [1 :id] := "id-2"
                    [2 :id] := "id-1")))

              (testing "overlapping two patients"
                (testing "starting at the last day of 2020-01"
                  (given-type-query db "Patient" [["birthdate" "le2020-01-31"]]
                    count := 2
                    [0 :id] := "id-3"
                    [1 :id] := "id-2"))

                (testing "starting at the first day of 2020"
                  (given-type-query db "Patient" [["birthdate" "le2020-01-01"]]
                    count := 2
                    [0 :id] := "id-3"
                    [1 :id] := "id-2")))

              (testing "overlapping one patient"
                (testing "starting at the last day of 2019"
                  (given-type-query db "Patient" [["birthdate" "le2019-12-31"]]
                    count := 1
                    [0 :id] := "id-3")))

              (testing "overlapping no patient"
                (testing "starting at the last day of 2018"
                  (given-type-query db "Patient" [["birthdate" "le2018-12-31"]]
                    count := 0)))))

          (testing "with ap prefix"
            (testing "with day precision"
              (testing "overlapping three patients"
                (given-type-query db "Patient" [["birthdate" "ap2020-02-08"]]
                  count := 3
                  [0 :id] := "id-2"
                  [1 :id] := "id-1"
                  [2 :id] := "id-0")

                (testing "it is possible to start with the second patient"
                  (given (pull-type-query db "Patient" [["birthdate" "ap2020-02-08"]] "id-1")
                    count := 2
                    [0 :id] := "id-1"
                    [1 :id] := "id-0"))

                (testing "it is possible to start with the third patient"
                  (given (pull-type-query db "Patient" [["birthdate" "ap2020-02-08"]] "id-0")
                    count := 1
                    [0 :id] := "id-0")))

              (testing "overlapping two patients"
                (doseq [date ["ap2020-02-07" "ap2020-02-09"]]
                  (given-type-query db "Patient" [["birthdate" date]]
                    count := 2
                    [0 :id] := "id-2"
                    [1 :id] := "id-1"))

                (testing "it is possible to start with the second patient"
                  (doseq [date ["ap2020-02-07" "ap2020-02-09"]]
                    (given (pull-type-query db "Patient" [["birthdate" date]] "id-1")
                      count := 1
                      [0 :id] := "id-1"))))

              (testing "overlapping one patient"
                (doseq [date ["ap2020-01-31" "ap2020-03-01"]]
                  (given-type-query db "Patient" [["birthdate" date]]
                    count := 1
                    [0 :id] := "id-2")))

              (testing "overlapping no patient"
                (doseq [date ["ap2018-12-31" "ap2022-01-01"]]
                  (given-type-query db "Patient" [["birthdate" date]]
                    count := 0))))

            (testing "with month precision"
              (testing "overlapping three patients"
                (given-type-query db "Patient" [["birthdate" "ap2020-02"]]
                  count := 3
                  [0 :id] := "id-2"
                  [1 :id] := "id-1"
                  [2 :id] := "id-0")

                (testing "it is possible to start with the second patient"
                  (given (pull-type-query db "Patient" [["birthdate" "ap2020-02"]] "id-1")
                    count := 2
                    [0 :id] := "id-1"
                    [1 :id] := "id-0"))

                (testing "it is possible to start with the third patient"
                  (given (pull-type-query db "Patient" [["birthdate" "ap2020-02"]] "id-0")
                    count := 1
                    [0 :id] := "id-0")))

              (testing "overlapping one patient"
                (given-type-query db "Patient" [["birthdate" "ap2020-03"]]
                  count := 1
                  [0 :id] := "id-2"))

              (testing "overlapping no patient"
                (doseq [date ["ap2018-12" "ap2022-01"]]
                  (given-type-query db "Patient" [["birthdate" date]]
                    count := 0))))

            (testing "with year precision"
              (testing "overlapping three patients"
                (given-type-query db "Patient" [["birthdate" "ap2020"]]
                  count := 3
                  [0 :id] := "id-2"
                  [1 :id] := "id-1"
                  [2 :id] := "id-0")

                (testing "it is possible to start with the second patient"
                  (given (pull-type-query db "Patient" [["birthdate" "ap2020"]] "id-1")
                    count := 2
                    [0 :id] := "id-1"
                    [1 :id] := "id-0"))

                (testing "it is possible to start with the third patient"
                  (given (pull-type-query db "Patient" [["birthdate" "ap2020"]] "id-0")
                    count := 1
                    [0 :id] := "id-0")))

              (testing "overlapping no patient"
                (doseq [date ["ap2018" "ap2022"]]
                  (given-type-query db "Patient" [["birthdate" date]]
                    count := 0))))))

        (testing "gender and birthdate"
          (given-type-query db "Patient" [["gender" "male" "female"]
                                          ["birthdate" "2020-02"]]
            count := 2
            [0 :id] := "id-0"
            [1 :id] := "id-1"))

        (testing "gender and birthdate with multiple values"
          (given-type-query db "Patient" [["gender" "male" "female"]
                                          ["birthdate" "2020-02-09" "2020"]]
            count := 3
            [0 :id] := "id-0"
            [1 :id] := "id-1"
            [2 :id] := "id-2"))

        (testing "gender and birthdate with prefix"
          (testing "with ge prefix"
            (given-type-query db "Patient" [["gender" "male" "female"]
                                            ["birthdate" "ge2020"]]
              count := 3
              [0 :id] := "id-0"
              [1 :id] := "id-1"
              [2 :id] := "id-2")

            (given-type-query db "Patient" [["gender" "male" "female"]
                                            ["birthdate" "ge2020-02-07"]]
              count := 3
              [0 :id] := "id-0"
              [1 :id] := "id-1"
              [2 :id] := "id-2"))

          (testing "with gt prefix"
            (given-type-query db "Patient" [["gender" "male" "female"]
                                            ["birthdate" "gt2020"]]
              count := 0)

            (given-type-query db "Patient" [["gender" "male" "female"]
                                            ["birthdate" "gt2020-02-07"]]
              count := 3
              [0 :id] := "id-0"
              [1 :id] := "id-1"
              [2 :id] := "id-2"))

          (testing "with le prefix"
            (given-type-query db "Patient" [["gender" "male" "female"]
                                            ["birthdate" "le2020"]]
              count := 3
              [0 :id] := "id-0"
              [1 :id] := "id-1"
              [2 :id] := "id-2")

            (given-type-query db "Patient" [["gender" "male" "female"]
                                            ["birthdate" "le2020-02"]]
              count := 3
              [0 :id] := "id-0"
              [1 :id] := "id-1"
              [2 :id] := "id-2")

            (given-type-query db "Patient" [["gender" "male" "female"]
                                            ["birthdate" "le2021"]]
              count := 3
              [0 :id] := "id-0"
              [1 :id] := "id-1"
              [2 :id] := "id-2"))

          (testing "with lt prefix"
            (given-type-query db "Patient" [["gender" "male" "female"]
                                            ["birthdate" "lt2020"]]
              count := 0)

            (given-type-query db "Patient" [["gender" "male" "female"]
                                            ["birthdate" "lt2020-02"]]
              count := 1
              [0 :id] := "id-2")

            (given-type-query db "Patient" [["gender" "male" "female"]
                                            ["birthdate" "lt2021"]]
              count := 3
              [0 :id] := "id-0"
              [1 :id] := "id-1"
              [2 :id] := "id-2")))

        (testing "deceased"
          (given-type-query db "Patient" [["deceased" "true"]]
            count := 2
            [0 :id] := "id-0"
            [1 :id] := "id-2"))

        (testing "email"
          (given-type-query db "Patient" [["email" "foo@bar.baz"]]
            count := 1
            [0 :id] := "id-1"))

        (testing "family lower-case"
          (given-type-query db "Patient" [["family" "schmidt"]]
            count := 1
            [0 :id] := "id-2"))

        (testing "gender"
          (given-type-query db "Patient" [["gender" "male"]]
            count := 1
            [0 :id] := "id-0"))

        (testing "identifier"
          (given-type-query db "Patient" [["identifier" "0"]]
            count := 1
            [0 :id] := "id-0"))

        (testing "telecom"
          (given-type-query db "Patient" [["telecom" "0815"]]
            count := 1
            [0 :id] := "id-1")))))

  (testing "Practitioner"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Practitioner
               :id "id-0"
               :name
               [#fhir/HumanName
                 {:family #fhir/string "Müller"
                  :given [#fhir/string "Hans" #fhir/string "Martin"]}]}]]]

      (with-db [db node]
        (testing "name"
          (testing "using family"
            (given-type-query db "Practitioner" [["name" "müller"]]
              count := 1
              [0 :id] := "id-0"))

          (testing "using first given"
            (given-type-query db "Practitioner" [["name" "hans"]]
              count := 1
              [0 :id] := "id-0"))

          (testing "using second given"
            (given-type-query db "Practitioner" [["name" "martin"]]
              count := 1
              [0 :id] := "id-0"))))))

  (testing "Specimen"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Specimen
               :id "id-0"
               :type
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "https://fhir.bbmri.de/CodeSystem/SampleMaterialType"
                    :code #fhir/code "dna"}]}
               :collection
               {:fhir/type :fhir.Specimen/collection
                :bodySite
                #fhir/CodeableConcept
                 {:coding
                  [#fhir/Coding
                    {:system #fhir/uri "urn:oid:2.16.840.1.113883.6.43.1"
                     :code #fhir/code "C77.4"}]}}}]]]

      (with-db [db node]
        (testing "bodysite"
          (testing "using system|code"
            (given-type-query db "Specimen" [["bodysite" "urn:oid:2.16.840.1.113883.6.43.1|C77.4"]]
              count := 1
              [0 :id] := "id-0"))

          (testing "using code"
            (given-type-query db "Specimen" [["bodysite" "C77.4"]]
              count := 1
              [0 :id] := "id-0"))

          (testing "using system|"
            (given-type-query db "Specimen" [["bodysite" "urn:oid:2.16.840.1.113883.6.43.1|"]]
              count := 1
              [0 :id] := "id-0")))

        (testing "type"
          (given-type-query db "Specimen" [["type" "https://fhir.bbmri.de/CodeSystem/SampleMaterialType|dna"]]
            count := 1
            [0 :id] := "id-0"))

        (testing "bodysite and type"
          (testing "using system|code"
            (given-type-query db "Specimen" [["bodysite" "urn:oid:2.16.840.1.113883.6.43.1|C77.4"]
                                             ["type" "https://fhir.bbmri.de/CodeSystem/SampleMaterialType|dna"]]
              count := 1
              [0 :id] := "id-0"))

          (testing "using code"
            (given-type-query db "Specimen" [["bodysite" "urn:oid:2.16.840.1.113883.6.43.1|C77.4"]
                                             ["type" "dna"]]
              count := 1
              [0 :id] := "id-0"))

          (testing "using system|"
            (given-type-query db "Specimen" [["bodysite" "urn:oid:2.16.840.1.113883.6.43.1|C77.4"]
                                             ["type" "https://fhir.bbmri.de/CodeSystem/SampleMaterialType|"]]
              count := 1
              [0 :id] := "id-0"))

          (testing "does not match"
            (testing "using system|code"
              (given-type-query db "Specimen" [["bodysite" "urn:oid:2.16.840.1.113883.6.43.1|C77.4"]
                                               ["type" "https://fhir.bbmri.de/CodeSystem/SampleMaterialType|urine"]]
                count := 0)))))))

  (testing "ActivityDefinition"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/ActivityDefinition
               :id "id-0"
               :url #fhir/uri "url-111619"
               :description #fhir/markdown "desc-121208"}]
        [:put {:fhir/type :fhir/ActivityDefinition
               :id "id-1"
               :url #fhir/uri "url-111721"}]]]

      (with-db [db node]
        (testing "url"
          (given-type-query db "ActivityDefinition" [["url" "url-111619"]]
            count := 1
            [0 :id] := "id-0"))

        (testing "description"
          (given-type-query db "ActivityDefinition" [["description" "desc-121208"]]
            count := 1
            [0 :id] := "id-0")))))

  (testing "CodeSystem"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/CodeSystem :id "id-0"
               :version #fhir/string "version-122443"}]
        [:put {:fhir/type :fhir/CodeSystem :id "id-1"
               :version #fhir/string "version-122456"}]]]

      (with-db [db node]
        (testing "version"
          (given-type-query db "CodeSystem" [["version" "version-122443"]]
            count := 1
            [0 :id] := "id-0")))))

  (testing "MedicationKnowledge"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/MedicationKnowledge :id "0"
               :monitoringProgram
               [{:fhir/type :fhir.MedicationKnowledge/monitoringProgram
                 :name #fhir/string "name-123124"}]}]
        [:put {:fhir/type :fhir/MedicationKnowledge :id "1"}]]]

      (with-db [db node]
        (testing "monitoring-program-name"
          (given-type-query db "MedicationKnowledge" [["monitoring-program-name" "name-123124"]]
            count := 1
            [0 :id] := "0")))))

  (testing "DocumentReference"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/DocumentReference :id "0"
               :content
               [{:fhir/type :fhir.DocumentReference/content
                 :attachment #fhir/Attachment{:url #fhir/url "url-164344"}}]}]
        [:put {:fhir/type :fhir/DocumentReference :id "1"}]]]

      (with-db [db node]
        (testing "location"
          (given-type-query db "DocumentReference" [["location" "url-164344"]]
            count := 1
            [0 :id] := "0")))))

  (testing "Medication"
    (testing "with one ingredient reference"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/Medication :id "0"
                 :ingredient
                 [{:fhir/type :fhir.Medication/ingredient
                   :item #fhir/Reference{:reference #fhir/string "Substance/0"}}]}]
          [:put {:fhir/type :fhir/Substance :id "0"}]
          [:put {:fhir/type :fhir/Medication :id "1"}]]]

        (with-db [db node]
          (testing "ingredient"
            (given-type-query db "Medication" [["ingredient" "Substance/0"]]
              count := 1
              [0 :id] := "0")))))

    (testing "with two ingredient references"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/Medication :id "0"
                 :ingredient
                 [{:fhir/type :fhir.Medication/ingredient
                   :item #fhir/Reference{:reference #fhir/string "Substance/0"}}
                  {:fhir/type :fhir.Medication/ingredient
                   :item #fhir/Reference{:reference #fhir/string "Substance/1"}}]}]
          [:put {:fhir/type :fhir/Substance :id "0"}]
          [:put {:fhir/type :fhir/Substance :id "1"}]
          [:put {:fhir/type :fhir/Medication :id "1"}]]]

        (with-db [db node]
          (testing "ingredient"
            (given-type-query db "Medication" [["ingredient" "Substance/0"]]
              count := 1
              [0 :id] := "0"))))))

  (testing "Observation"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Observation :id "id-0"
               :status #fhir/code "final"
               :value
               #fhir/Quantity
                {:value #fhir/decimal 23.42M
                 :unit #fhir/string "kg/m²"
                 :code #fhir/code "kg/m2"
                 :system #fhir/uri "http://unitsofmeasure.org"}}]
        [:put {:fhir/type :fhir/Observation :id "id-1"
               :status #fhir/code "final"
               :value
               #fhir/Quantity
                {:value #fhir/decimal 23.42M
                 :unit #fhir/string "kg/m²"
                 :code #fhir/code "kg/m2"
                 :system #fhir/uri "http://unitsofmeasure.org"}}]]]

      (with-db [db node]
        (testing "full result"
          (let [clauses [["value-quantity" "23.42"]]]
            (given (pull-type-query db "Observation" clauses)
              count := 2
              [0 :id] := "id-0"
              [1 :id] := "id-1")))

        (testing "it is possible to start with the second observation"
          (let [clauses [["value-quantity" "23.42"]]]
            (given (pull-type-query db "Observation" clauses "id-1")
              count := 1
              [0 :id] := "id-1"))))))

  (testing "quantity search doesn't overshoot into other types"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Observation :id "id-0"
               :value
               #fhir/Quantity
                {:value #fhir/decimal 0M
                 :unit #fhir/string "m"
                 :code #fhir/code "m"
                 :system #fhir/uri "http://unitsofmeasure.org"}}]
        [:put {:fhir/type :fhir/TestScript
               :id "id-0"
               :useContext
               [#fhir/UsageContext
                 {:value
                  #fhir/Quantity
                   {:value #fhir/decimal 0M
                    :unit #fhir/string "m"
                    :code #fhir/code "m"
                    :system #fhir/uri "http://unitsofmeasure.org"}}]}]]]

      (with-db [db node]
        (testing "ResourceSearchParamValue index looks like it should"
          (is (= (r-sp-v-tu/decode-index-entries
                  (:kv-store node)
                  :type :id :hash-prefix :code :v-hash)
                 [["Observation" "id-0" #blaze/hash-prefix"36A9F36D"
                   "value-quantity" #blaze/byte-string"0000000080"]
                  ["Observation" "id-0" #blaze/hash-prefix"36A9F36D"
                   "value-quantity" #blaze/byte-string"5C38E45A80"]
                  ["Observation" "id-0" #blaze/hash-prefix"36A9F36D"
                   "value-quantity" #blaze/byte-string"9B780D9180"]
                  ["Observation" "id-0" #blaze/hash-prefix"36A9F36D"
                   "combo-value-quantity" #blaze/byte-string"0000000080"]
                  ["Observation" "id-0" #blaze/hash-prefix"36A9F36D"
                   "combo-value-quantity" #blaze/byte-string"5C38E45A80"]
                  ["Observation" "id-0" #blaze/hash-prefix"36A9F36D"
                   "combo-value-quantity" #blaze/byte-string"9B780D9180"]
                  ["Observation" "id-0" #blaze/hash-prefix"36A9F36D"
                   "_lastUpdated" #blaze/byte-string"80008001"]
                  ["TestScript" "id-0" #blaze/hash-prefix"9668006A"
                   "context-quantity" #blaze/byte-string"0000000080"]
                  ["TestScript" "id-0" #blaze/hash-prefix"9668006A"
                   "context-quantity" #blaze/byte-string"5C38E45A80"]
                  ["TestScript" "id-0" #blaze/hash-prefix"9668006A"
                   "context-quantity" #blaze/byte-string"9B780D9180"]
                  ["TestScript" "id-0" #blaze/hash-prefix"9668006A"
                   "_lastUpdated" #blaze/byte-string"80008001"]])))

        (testing "TestScript would be found"
          (let [clauses [["context-quantity" "0"]]]
            (given (pull-type-query db "TestScript" clauses)
              count := 1
              [0 :id] := "id-0")))

        (testing "greater equal"
          (let [clauses [["value-quantity" "ge0"]]]
            (given (pull-type-query db "Observation" clauses)
              count := 1
              [0 :id] := "id-0"))))))

  (testing "Date order"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient
               :id "id-0"
               :birthDate #fhir/date #system/date "1900"}]
        [:put {:fhir/type :fhir/Patient
               :id "id-1"
               :birthDate #fhir/date #system/date "1960"}]
        [:put {:fhir/type :fhir/Patient
               :id "id-2"
               :birthDate #fhir/date #system/date "1970"}]
        [:put {:fhir/type :fhir/Patient
               :id "id-3"
               :birthDate #fhir/date #system/date "1980"}]
        [:put {:fhir/type :fhir/Patient
               :id "id-4"
               :birthDate #fhir/date #system/date "2020"}]
        [:put {:fhir/type :fhir/Patient
               :id "id-5"
               :birthDate #fhir/date #system/date "2100"}]]]

      (with-db [db node]
        (given-type-query db "Patient" [["birthdate" "ge1900"]]
          count := 6
          [0 :id] := "id-0"
          [1 :id] := "id-1"
          [2 :id] := "id-2"
          [3 :id] := "id-3"
          [4 :id] := "id-4"
          [5 :id] := "id-5"))))

  (testing "type number"
    (testing "Decimal"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/RiskAssessment
                 :id "id-0"
                 :method
                 #fhir/CodeableConcept
                  {:coding
                   [#fhir/Coding
                     {:system #fhir/uri "system-164844"
                      :code #fhir/code "code-164847"}]}
                 :prediction
                 [{:fhir/type :fhir.RiskAssessment/prediction
                   :probability #fhir/decimal 0.9M}]}]
          [:put {:fhir/type :fhir/RiskAssessment
                 :id "id-1"
                 :status #fhir/code "final"
                 :prediction
                 [{:fhir/type :fhir.RiskAssessment/prediction
                   :probability #fhir/decimal 0.1M}]}]
          [:put {:fhir/type :fhir/RiskAssessment
                 :id "id-2"
                 :method
                 #fhir/CodeableConcept
                  {:coding
                   [#fhir/Coding
                     {:system #fhir/uri "system-164844"
                      :code #fhir/code "code-164847"}]}
                 :prediction
                 [{:fhir/type :fhir.RiskAssessment/prediction
                   :probability #fhir/decimal 0.5M}]}]]]

        (with-db [db node]
          (given-type-query db "RiskAssessment" [["probability" "ge0.5"]]
            count := 2
            [0 :id] := "id-2"
            [1 :id] := "id-0")

          (testing "it is possible to start with the second risk assessment"
            (given (pull-type-query db "RiskAssessment" [["probability" "ge0.5"]] "id-0")
              count := 1
              [0 :id] := "id-0"))

          (testing "as second clause"
            (given-type-query db "RiskAssessment" [["method" "code-164847"]
                                                   ["probability" "ge0.5"]]
              count := 2
              [0 :id] := "id-0"
              [1 :id] := "id-2")

            (testing "it is possible to start with the second risk assessment"
              (given (pull-type-query db "RiskAssessment" [["method" "code-164847"]
                                                           ["probability" "ge0.5"]]
                                      "id-2")
                count := 1
                [0 :id] := "id-2")))

          (testing "with matcher"
            (let [matcher (d/compile-type-matcher node "RiskAssessment" [["probability" "ge0.5"]])
                  xform (d/matcher-transducer db matcher)]
              (given (into [] xform (d/type-list db "RiskAssessment"))
                count := 2
                [0 :id] := "id-0"
                [1 :id] := "id-2"))))))

    (testing "Integer"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/MolecularSequence
                 :id "id-0"
                 :variant
                 [{:fhir/type :fhir.MolecularSequence/variant
                   :start #fhir/integer 1}]}]
          [:put {:fhir/type :fhir/MolecularSequence
                 :id "id-1"
                 :variant
                 [{:fhir/type :fhir.MolecularSequence/variant
                   :start #fhir/integer 2}]}]]]

        (with-db [db node]
          (given-type-query db "MolecularSequence" [["variant-start" "1"]]
            count := 1
            [0 :id] := "id-0")

          (given-type-query db "MolecularSequence" [["variant-start" "2"]]
            count := 1
            [0 :id] := "id-1"))))))

(deftest type-query-id-test
  (testing "single ID search"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]
        [:put {:fhir/type :fhir/Patient :id "1" :active #fhir/boolean false}]
        [:put {:fhir/type :fhir/Patient :id "2"}]]
       [[:delete "Patient" "2"]]]

      (with-db [db node]
        (doseq [id ["0" "1"]]
          (given-type-query db "Patient" [["_id" id]]
            count := 1
            [0 :fhir/type] := :fhir/Patient
            [0 :id] := id)

          (testing "it is possible to start with that id"
            (given (pull-type-query db "Patient" [["_id" id]] id)
              count := 1
              [0 :fhir/type] := :fhir/Patient
              [0 :id] := id))

          (testing "will find nothing if started with another id"
            (is (empty? (pull-type-query db "Patient" [["_id" id]] "2")))))

        (testing "doesn't find the deleted resource"
          (given-type-query db "Patient" [["_id" "2"]]
            count := 0)

          (is (empty? (pull-type-query db "Patient" [["_id" "2"]] "2"))))

        (testing "finds nothing with id not in database"
          (given-type-query db "Patient" [["_id" "3"]]
            count := 0)

          (is (empty? (pull-type-query db "Patient" [["_id" "3"]] "3"))))

        (testing "finds more than one patient"
          (given-type-query db "Patient" [["_id" "0" "1"]]
            count := 2
            [0 :fhir/type] := :fhir/Patient
            [0 :id] := "0"
            [1 :fhir/type] := :fhir/Patient
            [1 :id] := "1"))

        (testing "as second clause"
          (let [clauses [["active" "true"] ["_id" "0"]]]
            (given-type-query db "Patient" clauses
              count := 1
              [0 :fhir/type] := :fhir/Patient
              [0 :id] := "0")

            (given (explain-type-query db "Patient" clauses)
              :scan-type := :ordered
              [:scan-clauses count] := 2
              [:scan-clauses 0 :code] := "active"
              [:scan-clauses 1 :code] := "_id"))

          (let [clauses [["active" "true"] ["_id" "1"]]]
            (given-type-query db "Patient" clauses
              count := 0)

            (given (explain-type-query db "Patient" clauses)
              :scan-type := :ordered
              [:scan-clauses count] := 2
              [:scan-clauses 0 :code] := "active"
              [:scan-clauses 1 :code] := "_id"))))))

  (testing "multiple ID search"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Patient :id "1"}]
        [:put {:fhir/type :fhir/Patient :id "2"}]
        [:put {:fhir/type :fhir/Patient :id "3"}]
        [:put {:fhir/type :fhir/Patient :id "4"}]
        [:put {:fhir/type :fhir/Patient :id "5"}]]]

      (with-db [db node]
        (doseq [ids (combo/permutations ["1" "3" "4"])]
          (let [clauses [(into ["_id"] ids)]]
            (given-type-query db "Patient" clauses
              count := 3
              [0 :id] := "1"
              [1 :id] := "3"
              [2 :id] := "4")

            (testing "it is possible to start with the second patient"
              (given (pull-type-query db "Patient" clauses "3")
                count := 2
                [0 :id] := "3"
                [1 :id] := "4"))

            (testing "it is possible to start with the third patient"
              (given (pull-type-query db "Patient" clauses "4")
                count := 1
                [0 :id] := "4"))

            (testing "using a non-matching ID doesn't fail"
              (testing "in the middle starts at the next ID"
                (given (pull-type-query db "Patient" clauses "2")
                  count := 2
                  [0 :id] := "3"
                  [1 :id] := "4"))

              (testing "at the end"
                (given (pull-type-query db "Patient" clauses "5")
                  count := 0))))))))

  (testing "IDs with common prefix"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "xa"}]
        [:put {:fhir/type :fhir/Patient :id "xb"}]]]

      (with-db [db node]
        (testing "doesn't find patients with a prefix of the ID"
          (given-type-query db "Patient" [["_id" "x"]]
            count := 0))

        (given-type-query db "Patient" [["_id" "xa"]]
          count := 1)

        (given-type-query db "Patient" [["_id" "xb"]]
          count := 1))))

  (testing "invalid IDs"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

      (doseq [id [(apply str (repeat 65 "a")) "Ł" "a b" ""]
              clauses [[["_id" id]]
                       [["_id" "0" id]]
                       [["active" "true"] ["_id" id]]]]
        (with-db [db node]
          (given (d/type-query db "Patient" clauses)
            ::anom/category := ::anom/incorrect
            ::anom/message := (format "Error in search parameter `_id`: Invalid resource id `%s`." id))

          (given (d/type-query db "Patient" clauses "0")
            ::anom/category := ::anom/incorrect
            ::anom/message := (format "Error in search parameter `_id`: Invalid resource id `%s`." id))))))

  (testing "as seek clause"
    (with-system-data [{:blaze.db/keys [node]} config]
      [(forv [id (range 100)]
         [:put {:fhir/type :fhir/Patient :id (str id)
                :active #fhir/boolean true}])]

      (with-db [db node]
        (doseq [id (repeatedly 10 #(rand-nth (range 100)))]
          (let [clauses [["active" "true"] ["_id" (str id)]]]
            (given-type-query db "Patient" clauses
              count := 1
              [0 :fhir/type] := :fhir/Patient
              [0 :id] := (str id))

            (given (explain-type-query db "Patient" clauses)
              :scan-type := :ordered
              [:scan-clauses count] := 1
              [:scan-clauses 0 :code] := "_id"
              [:seek-clauses count] := 1
              [:seek-clauses 0 :code] := "active")))))))

(deftest ^:slow type-query-id-property-test
  (log/set-min-level! :warn)

  (testing "random ids"
    (satisfies-prop 50
      (prop/for-all [ids (gen/set (s/gen :blaze.resource/id) {:min-elements 1 :max-elements 1000})]
        (with-system-data [{:blaze.db/keys [node]} config]
          [(mapv #(vector :create {:fhir/type :fhir/Patient :id %}) ids)]

          (call-with-db node
                        (fn [db]
                          (let [ids (shuffle (take 100 ids))
                                clauses [(into ["_id"] ids)]
                                sorted-ids (sort ids)
                                start-id (rand-nth sorted-ids)]
                            (and (= (into [] (map :id) (d/type-query db "Patient" clauses))
                                    sorted-ids)
                                 (= (into [] (map :id) (d/type-query db "Patient" clauses start-id))
                                    (drop-while #(not= start-id %) sorted-ids)))))))))))

(deftest type-query-sort-postprocess-test
  ;; the second patient is put later, so that it comes after the first one
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put {:fhir/type :fhir/Patient :id "0"
             :identifier [#fhir/Identifier{:value #fhir/string "value-91896"}]}]]
     [[:put {:fhir/type :fhir/Patient :id "1"
             :identifier [#fhir/Identifier{:value #fhir/string "value-116129"}]}]]]

    (with-db [db node]
      (testing "the identifiers of both patients have the same hash"
        (is (= (codec/v-hash "value-91896") (codec/v-hash "value-116129"))))

      (testing "each candidate is pulled once to postprocess the identifier"
        (let [clauses [[:sort "_lastUpdated" :asc] ["identifier" "value-91896"]]
              pull d/pull
              num-pulls (atom 0)]
          (with-redefs [d/pull (fn [& args] (swap! num-pulls inc) (apply pull args))]
            (is (= ["0"] (mapv :id (d/type-query db "Patient" clauses))))
            (is (= 2 @num-pulls))

            (testing "starting at the first patient"
              (reset! num-pulls 0)
              (is (= ["0"] (mapv :id (d/type-query db "Patient" clauses "0"))))
              (is (= 2 @num-pulls)))))))))

(deftest type-query-sort-test
  (testing "sorting by _id"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Patient :id "1"}]]]

      (with-db [db node]
        (testing "ascending"
          (let [clauses [[:sort "_id" :asc]]]
            (given-type-query db "Patient" clauses
              count := 2
              [0 :fhir/type] := :fhir/Patient
              [0 :id] := "0"
              [1 :fhir/type] := :fhir/Patient
              [1 :id] := "1")

            (given (explain-type-query db "Patient" clauses)
              :scan-type := :ordered
              [:scan-clauses count] := 1
              [:scan-clauses 0 :code] := "_id"
              :seek-clauses :? empty?)

            (testing "it is possible to start with the second patient"
              (given (pull-type-query db "Patient" clauses "1")
                count := 1
                [0 :fhir/type] := :fhir/Patient
                [0 :id] := "1"))))

        (testing "descending"
          (given (d/type-query db "Patient" [[:sort "_id" :desc]])
            ::anom/category := ::anom/unsupported
            ::anom/message := "Unsupported sort direction `desc` for search param `_id`.")))))

  (testing "a node with two patients in two transactions"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :birthDate #fhir/date #system/date "2021"}]]
       [[:put {:fhir/type :fhir/Patient :id "1"
               :birthDate #fhir/date #system/date "2020"}]]]

      (with-db [db node]
        (testing "the oldest (transaction) patient comes first"
          (let [clauses [[:sort "_lastUpdated" :asc]]]
            (given-type-query db "Patient" clauses
              count := 2
              [0 :id] := "0"
              [1 :id] := "1")

            (given (explain-type-query db "Patient" clauses)
              :query-type := :type
              :scan-type := :ordered
              [:scan-clauses count] := 1
              [:scan-clauses 0 :code] := "_lastUpdated"
              [:scan-clauses 0 :modifier] := "asc"
              :seek-clauses :? empty?)))

        (testing "the newest (transaction) patient comes first"
          (let [clauses [[:sort "_lastUpdated" :desc]]]
            (given-type-query db "Patient" clauses
              count := 2
              [0 :id] := "1"
              [1 :id] := "0")

            (given (explain-type-query db "Patient" clauses)
              :query-type := :type
              :scan-type := :ordered
              [:scan-clauses count] := 1
              [:scan-clauses 0 :code] := "_lastUpdated"
              [:scan-clauses 0 :modifier] := "desc"
              :seek-clauses :? empty?)))

        (testing "the oldest (birthDate) patient comes first"
          (let [clauses [[:sort "birthdate" :asc]]]
            (given-type-query db "Patient" clauses
              count := 2
              [0 :id] := "1"
              [1 :id] := "0")

            (given (explain-type-query db "Patient" clauses)
              :query-type := :type
              :scan-type := :ordered
              [:scan-clauses count] := 1
              [:scan-clauses 0 :code] := "birthdate"
              [:scan-clauses 0 :modifier] := "asc"
              :seek-clauses :? empty?)))

        (testing "the newest (birthDate) patient comes first"
          (let [clauses [[:sort "birthdate" :desc]]]
            (given-type-query db "Patient" clauses
              count := 2
              [0 :id] := "0"
              [1 :id] := "1")

            (given (explain-type-query db "Patient" clauses)
              :query-type := :type
              :scan-type := :ordered
              [:scan-clauses count] := 1
              [:scan-clauses 0 :code] := "birthdate"
              [:scan-clauses 0 :modifier] := "desc"
              :seek-clauses :? empty?))))))

  (testing "a node with three patients in three transactions"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]
       [[:put {:fhir/type :fhir/Patient :id "1"}]]
       [[:put {:fhir/type :fhir/Patient :id "2"}]]]

      (with-db [db node]
        (testing "the oldest patient comes first"
          (let [clauses [[:sort "_lastUpdated" :asc]]]
            (given-type-query db "Patient" clauses
              count := 3
              [0 :id] := "0"
              [1 :id] := "1"
              [2 :id] := "2")

            (testing "it is possible to start with the second patient"
              (given (pull-type-query db "Patient" clauses "1")
                count := 2
                [0 :id] := "1"
                [1 :id] := "2"))))

        (testing "the newest patient comes first"
          (let [clauses [[:sort "_lastUpdated" :desc]]]
            (given-type-query db "Patient" clauses
              count := 3
              [0 :id] := "2"
              [1 :id] := "1"
              [2 :id] := "0")

            (testing "it is possible to start with the second patient"
              (given (pull-type-query db "Patient" clauses "1")
                count := 2
                [0 :id] := "1"
                [1 :id] := "0")))))))

  (testing "sorting works together with token search"
    (with-system-data [{:blaze.db/keys [node]} step-clock-config]
      [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]
       [[:put {:fhir/type :fhir/Patient :id "1" :active #fhir/boolean false}]]
       [[:put {:fhir/type :fhir/Patient :id "2" :active #fhir/boolean true}]]
       [[:put {:fhir/type :fhir/Patient :id "3" :active #fhir/boolean true}]]
       [[:delete "Patient" "3"]]]

      (with-db [db node]
        (let [clauses [[:sort "_lastUpdated" :asc] ["active" "true"]]]
          (given-type-query db "Patient" clauses
            count := 2
            [0 :id] := "0"
            [1 :id] := "2")

          (testing "it is possible to start with the second patient"
            (given (pull-type-query db "Patient" clauses "2")
              count := 1
              [0 :id] := "2")))))))

(deftest ^:slow type-query-sort-property-test
  (log/set-min-level! :warn)

  (testing "sorting by _id"
    (testing "random ids"
      (satisfies-prop 100
        (prop/for-all [ids (gen/set (s/gen :blaze.resource/id) {:min-elements 1 :max-elements 100})]
          (with-system-data [{:blaze.db/keys [node]} config]
            [(mapv #(vector :create {:fhir/type :fhir/Patient :id %}) ids)]

            (call-with-db node
                          (fn [db]
                            (= (into [] (map :id) (d/type-query db "Patient" [[:sort "_id" :asc]]))
                               (sort ids))))))))))

(deftest type-query-version-test
  (testing "only the latest version matches"
    (testing "token search param"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]
         [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean false}]]
         [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true
                 :birthDate #fhir/date #system/date "2020"}]]]

        (with-db [db node]
          (given-type-query db "Patient" [["active" "true"]]
            count := 1
            [0 :fhir/type] := :fhir/Patient
            [0 :id] := "0"
            [0 :birthDate] := #fhir/date #system/date "2020"))))

    (testing "date search param"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true
                 :birthDate #fhir/date #system/date "2025"}]]
         [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true
                 :birthDate #fhir/date #system/date "2024"}]]
         [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true
                 :birthDate #fhir/date #system/date "2025"
                 :gender #fhir/code "female"}]]]

        (with-db [db node]
          (doseq [clauses [[["birthdate" "2025"]]
                           [["active" "true"]
                            ["birthdate" "2025"]]]]
            (given (pull-type-query db "Patient" clauses)
              count := 1
              [0 :fhir/type] := :fhir/Patient
              [0 :id] := "0"
              [0 :gender] := #fhir/code "female"))))))

  (testing "the latest version doesn't match"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean false}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true
               :birthDate #fhir/date #system/date "2020"}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean false}]]]

      (with-db [db node]
        (given-type-query db "Patient" [["active" "true"]]
          count := 0)))))

(deftest type-query-search-param-list-test
  (testing "a node with two patients, one observation and one list in one transaction"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Patient :id "1"}]
        [:put {:fhir/type :fhir/Observation :id "0"}]
        [:put {:fhir/type :fhir/List :id "0"
               :entry
               [{:fhir/type :fhir.List/entry
                 :item #fhir/Reference {:reference #fhir/string "Patient/0"}}
                {:fhir/type :fhir.List/entry
                 :item #fhir/Reference {:reference #fhir/string "Observation/0"}}]}]]]

      (with-db [db node]
        (testing "returns only the patient referenced in the list"
          (given-type-query db "Patient" [["_list" "0"]]
            count := 1
            [0 :fhir/type] := :fhir/Patient
            [0 :id] := "0"))

        (testing "returns only the observation referenced in the list"
          (given-type-query db "Observation" [["_list" "0"]]
            count := 1
            [0 :fhir/type] := :fhir/Observation
            [0 :id] := "0")))))

  (testing "a node with four patients and one list in one transaction"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Patient :id "1"}]
        [:put {:fhir/type :fhir/Patient :id "2"}]
        [:put {:fhir/type :fhir/Patient :id "3"}]
        [:put {:fhir/type :fhir/List :id "0"
               :entry
               [{:fhir/type :fhir.List/entry
                 :item #fhir/Reference {:reference #fhir/string "Patient/0"}}
                {:fhir/type :fhir.List/entry
                 :item #fhir/Reference {:reference #fhir/string "Patient/2"}}
                {:fhir/type :fhir.List/entry
                 :item #fhir/Reference {:reference #fhir/string "Patient/3"}}]}]]]

      (with-db [db node]
        (testing "it is possible to start with the second patient"
          (given (pull-type-query db "Patient" [["_list" "0"]] "2")
            count := 2
            [0 :id] := "2"
            [1 :id] := "3")))))

  (testing "a node with four patients and two lists in one transaction"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Patient :id "1"}]
        [:put {:fhir/type :fhir/Patient :id "2"}]
        [:put {:fhir/type :fhir/Patient :id "3"}]
        [:put {:fhir/type :fhir/Patient :id "4"}]
        [:put {:fhir/type :fhir/List :id "0"
               :entry
               [{:fhir/type :fhir.List/entry
                 :item #fhir/Reference {:reference #fhir/string "Patient/2"}}
                {:fhir/type :fhir.List/entry
                 :item #fhir/Reference {:reference #fhir/string "Patient/0"}}]}]
        [:put {:fhir/type :fhir/List :id "1"
               :entry
               [{:fhir/type :fhir.List/entry
                 :item #fhir/Reference {:reference #fhir/string "Patient/3"}}
                {:fhir/type :fhir.List/entry
                 :item #fhir/Reference {:reference #fhir/string "Patient/4"}}]}]]]

      (with-db [db node]
        (testing "returns the patients of both lists"
          (let [clauses [["_list" "0" "1"]]]
            (given-type-query db "Patient" clauses
              count := 4
              [0 :id] := "0"
              [1 :id] := "2"
              [2 :id] := "3"
              [3 :id] := "4")

            (testing "it is possible to start with the second patient"
              (given (pull-type-query db "Patient" clauses "2")
                count := 3
                [0 :id] := "2"
                [1 :id] := "3"
                [2 :id] := "4"))

            (testing "it is possible to start with the third patient"
              (given (pull-type-query db "Patient" clauses "3")
                count := 2
                [0 :id] := "3"
                [1 :id] := "4")))))))

  (testing "doesn't return the deleted patient"
    (with-system-data [{:blaze.db/keys [node]} non-referential-integrity-config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Patient :id "1"}]
        [:put {:fhir/type :fhir/Patient :id "2"}]
        [:put {:fhir/type :fhir/Patient :id "3"}]
        [:put {:fhir/type :fhir/List :id "0"
               :entry
               [{:fhir/type :fhir.List/entry
                 :item #fhir/Reference {:reference #fhir/string "Patient/0"}}
                {:fhir/type :fhir.List/entry
                 :item #fhir/Reference {:reference #fhir/string "Patient/2"}}
                {:fhir/type :fhir.List/entry
                 :item #fhir/Reference {:reference #fhir/string "Patient/3"}}]}]]
       [[:delete "Patient" "2"]]]

      (with-db [db node]
        (given-type-query db "Patient" [["_list" "0"]]
          count := 2
          [0 :id] := "0"
          [1 :id] := "3"))))

  (testing "a deleted list"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/List :id "0"
               :entry
               [{:fhir/type :fhir.List/entry
                 :item #fhir/Reference {:reference #fhir/string "Patient/0"}}]}]]
       [[:delete "List" "0"]]]

      (with-db [db node]
        (testing "doesn't reference anything"
          (given-type-query db "Patient" [["_list" "0"]]
            count := 0)

          (testing "it is possible to start with some patient"
            (given (pull-type-query db "Patient" [["_list" "0"]] "0")
              count := 0))))))

  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put {:fhir/type :fhir/Patient :id "x"}]
      [:put {:fhir/type :fhir/Patient :id "xa"}]
      [:put {:fhir/type :fhir/Patient :id "xb"}]
      [:put {:fhir/type :fhir/List :id "0"
             :entry
             [{:fhir/type :fhir.List/entry
               :item #fhir/Reference {:reference #fhir/string "Patient/xa"}}]}]
      [:put {:fhir/type :fhir/List :id "1"
             :entry
             [{:fhir/type :fhir.List/entry
               :item #fhir/Reference {:reference #fhir/string "Patient/xb"}}]}]]]

    (with-db [db node]
      (testing "doesn't find patients with a prefix of the referenced item"
        (given-type-query db "Patient" [["_list" "0"]]
          count := 1
          [0 :id] := "xa")

        (given-type-query db "Patient" [["_list" "1"]]
          count := 1
          [0 :id] := "xb"))))

  (testing "invalid list IDs"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/List :id "0"
               :entry
               [{:fhir/type :fhir.List/entry
                 :item #fhir/Reference {:reference #fhir/string "Patient/0"}}]}]]]

      (doseq [id [(apply str (repeat 65 "a")) "Ł" "a b" "" "$current-problems"]
              clauses [[["_list" id]]
                       [["_list" "0" id]]]]
        (with-db [db node]
          (given (d/type-query db "Patient" clauses)
            ::anom/category := ::anom/incorrect
            ::anom/message := (format "Error in search parameter `_list`: Invalid resource id `%s`." id))

          (given (d/type-query db "Patient" clauses "0")
            ::anom/category := ::anom/incorrect
            ::anom/message := (format "Error in search parameter `_list`: Invalid resource id `%s`." id)))))))

(deftest type-query-has-test
  (testing "Special Search Parameter _has"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :active #fhir/boolean true}]
        [:put {:fhir/type :fhir/Patient :id "1"
               :active #fhir/boolean false}]
        [:put {:fhir/type :fhir/Patient :id "2"
               :active #fhir/boolean false}]
        [:put {:fhir/type :fhir/Patient :id "3"
               :active #fhir/boolean false}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "http://loinc.org"
                    :code #fhir/code "8480-6"}]}
               :value
               #fhir/Quantity
                {:value #fhir/decimal 130M
                 :code #fhir/code "mm[Hg]"
                 :system #fhir/uri "http://unitsofmeasure.org"}}]
        [:put {:fhir/type :fhir/Observation :id "1"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "http://loinc.org"
                    :code #fhir/code "8480-6"}]}
               :value
               #fhir/Quantity
                {:value #fhir/decimal 150M
                 :code #fhir/code "mm[Hg]"
                 :system #fhir/uri "http://unitsofmeasure.org"}}]
        [:put {:fhir/type :fhir/Observation :id "2"
               :subject #fhir/Reference{:reference #fhir/string "Patient/1"}
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "http://loinc.org"
                    :code #fhir/code "8480-6"}]}
               :value
               #fhir/Quantity
                {:value #fhir/decimal 100M
                 :code #fhir/code "mm[Hg]"
                 :system #fhir/uri "http://unitsofmeasure.org"}}]
        [:put {:fhir/type :fhir/Observation :id "3"
               :subject #fhir/Reference{:reference #fhir/string "Patient/3"}
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "http://loinc.org"
                    :code #fhir/code "8480-6"}]}
               :value
               #fhir/Quantity
                {:value #fhir/decimal 10M
                 :code #fhir/code "mm[Hg]"
                 :system #fhir/uri "http://unitsofmeasure.org"}}]]]

      (with-db [db node]
        (testing "select the Patient with >= 130 mm[Hg]"
          (given-type-query db "Patient" [["_has:Observation:patient:code-value-quantity" "8480-6$ge130"]]
            count := 1
            [0 :id] := "0"))

        (testing "select the Patient with 100 mm[Hg]"
          (let [clauses [["_has:Observation:patient:code-value-quantity" "8480-6$100"]]]
            (given (pull-type-query db "Patient" clauses)
              count := 1
              [0 :id] := "1")))

        (testing "select all Patients"
          (let [clauses [["_has:Observation:patient:code-value-quantity" "8480-6$ge100"]]]
            (given (pull-type-query db "Patient" clauses)
              count := 2
              [0 :id] := "0"
              [1 :id] := "1"))

          (testing "it is possible to start with the second patient"
            (let [clauses [["_has:Observation:patient:code-value-quantity" "8480-6$ge100"]]]
              (given (pull-type-query db "Patient" clauses "1")
                count := 1
                [0 :id] := "1"))))

        (testing "as second clause"
          (testing "select the non-active Patient with = 10 mm[Hg]"
            (let [clauses [["active" "false"]
                           ["_has:Observation:patient:code-value-quantity" "8480-6$10"]]]
              (given (pull-type-query db "Patient" clauses)
                count := 1
                [0 :id] := "3"))))))

    (testing "errors"
      (testing "missing modifier"
        (with-system [{:blaze.db/keys [node]} config]
          (with-db [db node]
            (given (d/type-query db "Patient" [["_has" ""]])
              ::anom/category := ::anom/incorrect
              ::anom/message := "Error in search parameter `_has`: Missing modifier."))))

      (testing "missing type"
        (with-system [{:blaze.db/keys [node]} config]
          (with-db [db node]
            (given (d/type-query db "Patient" [["_has:" ""]])
              ::anom/category := ::anom/incorrect
              ::anom/message := "Error in search parameter `_has:`: Missing type."))))

      (testing "missing chaining search param"
        (with-system [{:blaze.db/keys [node]} config]
          (with-db [db node]
            (given (d/type-query db "Patient" [["_has:foo" ""]])
              ::anom/category := ::anom/incorrect
              ::anom/message := "Error in search parameter `_has:foo`: Missing chaining search param."))))

      (testing "missing search param"
        (with-system [{:blaze.db/keys [node]} config]
          (with-db [db node]
            (given (d/type-query db "Patient" [["_has:foo:bar" ""]])
              ::anom/category := ::anom/incorrect
              ::anom/message := "Error in search parameter `_has:foo:bar`: Missing search param."))))

      (testing "main search param not found"
        (with-system [{:blaze.db/keys [node]} config]
          (with-db [db node]
            (given (d/type-query db "Patient" [["_has:Observation:patient:foo" ""]])
              ::anom/category := ::anom/not-found
              ::anom/message := "Error in search parameter `_has:Observation:patient:foo`: The search-param with code `foo` and type `Observation` was not found."))))

      (testing "chain search param not found"
        (with-system [{:blaze.db/keys [node]} config]
          (with-db [db node]
            (given (d/type-query db "Patient" [["_has:Observation:foo:code" ""]])
              ::anom/category := ::anom/not-found
              ::anom/message := "Error in search parameter `_has:Observation:foo:code`: The search-param with code `foo` and type `Observation` was not found."))))

      (testing "invalid value"
        (with-system [{:blaze.db/keys [node]} config]
          (with-db [db node]
            (given (d/type-query db "Patient" [["_has:Observation:patient:date" "invalid"]])
              ::anom/category := ::anom/incorrect
              ::anom/message := "Error in search parameter `_has:Observation:patient:date`: Invalid date-time value `invalid`.")))))))

(defn- observation-with-code [id patient-id code]
  {:fhir/type :fhir/Observation :id id
   :subject (type/reference {:reference (type/string (str "Patient/" patient-id))})
   :code (type/codeable-concept {:coding [(type/coding {:code (type/code code)})]})})

(deftest type-query-has-multiple-values-start-id-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]
      [:put {:fhir/type :fhir/Patient :id "1"}]
      [:put {:fhir/type :fhir/Patient :id "2"}]
      [:put (observation-with-code "0" "0" "a")]
      [:put (observation-with-code "1" "0" "b")]
      [:put (observation-with-code "2" "1" "a")]
      [:put (observation-with-code "3" "2" "b")]]]

    (with-db [db node]
      (let [clauses [["_has:Observation:patient:code" "a" "b"]]]
        (testing "starting at a result returns the remaining results"
          (is (= ["0" "1" "2"] (check-start-ids db "Patient" clauses))))

        (is (= 3 (count-type-query db "Patient" clauses)))))))

(deftest type-query-condition-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put {:fhir/type :fhir/Patient :id "id-0"}]
      [:put {:fhir/type :fhir/Condition :id "id-0"
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:system #fhir/uri "http://fhir.de/CodeSystem/dimdi/icd-10-gm"
                  :code #fhir/code "C71.4"}]}
             :subject #fhir/Reference{:reference #fhir/string "Patient/id-0"}
             :onset #fhir/Age{:value #fhir/decimal 63M}}]
      [:put {:fhir/type :fhir/Condition :id "id-1"}]]]

    (with-db [db node]
      (testing "patient"
        (given-type-query db "Condition" [["patient" "id-0"]]
          count := 1
          [0 :id] := "id-0"))

      (testing "code"
        (testing "duplicate values have no effect (#293)"
          (given-type-query db "Condition" [["code" "C71.4" "C71.4"]]
            count := 1
            [0 :id] := "id-0"))

        (testing "the query clauses keep duplicate values"
          (let [clauses [["code" "C71.4" "C71.4"]]]
            (is (= clauses (d/query-clauses (d/compile-type-query node "Condition" clauses)))))))

      (testing "onset-age"
        (given-type-query db "Condition" [["onset-age" "63"]]
          count := 1
          [0 :id] := "id-0"))))

  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put {:fhir/type :fhir/Condition :id "0"
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:code #fhir/code "0"}]}}]
      [:put {:fhir/type :fhir/Condition :id "3"
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:code #fhir/code "0"}]}}]
      [:put {:fhir/type :fhir/Condition :id "4"
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:code #fhir/code "0"}]}}]
      [:put {:fhir/type :fhir/Condition :id "1"
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:code #fhir/code "1"}]}}]
      [:put {:fhir/type :fhir/Condition :id "2"
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:code #fhir/code "1"}]}}]]]

    (with-db [db node]
      (testing "code"
        (given-type-query db "Condition" [["code" "0" "1"]]
          count := 5
          [0 :id] := "0"
          [1 :id] := "1"
          [2 :id] := "2"
          [3 :id] := "3"
          [4 :id] := "4")

        (testing "it is possible to start with the second condition"
          (given (pull-type-query db "Condition" [["code" "0" "1"]] "1")
            count := 4
            [0 :id] := "1"
            [1 :id] := "2"
            [2 :id] := "3"
            [3 :id] := "4"))

        (testing "it is possible to start with the third condition"
          (given (pull-type-query db "Condition" [["code" "0" "1"]] "2")
            count := 3
            [0 :id] := "2"
            [1 :id] := "3"
            [2 :id] := "4")))))

  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put {:fhir/type :fhir/Condition :id "0"
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding{:code #fhir/code "foo"}
                #fhir/Coding{:code #fhir/code "bar"}]}
             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
      [:put {:fhir/type :fhir/Condition :id "1"
             :subject #fhir/Reference{:reference #fhir/string "Patient/1"}}]
      [:put {:fhir/type :fhir/Patient :id "0"
             :gender #fhir/code "female"}]
      [:put {:fhir/type :fhir/Patient :id "1"
             :gender #fhir/code "male"}]]]

    (with-db [db node]
      (testing "duplicates are removed"
        (given-type-query db "Condition" [["code" "foo" "bar"]]
          count := 1
          [0 :id] := "0"))

      (testing "forward chaining to Patient"
        (given-type-query db "Condition" [["patient.gender" "male"]]
          count := 1
          [0 :fhir/type] := :fhir/Condition
          [0 :id] := "1")))))

(def ^:private custom-search-param-config
  (-> config
      (dissoc ::dtu/search-param-registry)
      (assoc-in [:blaze.db/node :search-param-registry]
                (ig/ref :blaze.db/search-param-registry))
      (assoc-in [::node/resource-indexer :search-param-registry]
                (ig/ref :blaze.db/search-param-registry))
      (assoc
       :blaze.db/search-param-registry
       {:structure-definition-repo structure-definition-repo
        :extra-bundle-file "test-resources/custom-search-parameters.json"})))

(deftest type-query-consent-test
  (let [nested-provision
        {:fhir/type :fhir.Consent/provision
         :provision
         [{:fhir/type :fhir.Consent/provision
           :type #fhir/code "permit"
           :code
           [#fhir/CodeableConcept
             {:coding
              [#fhir/Coding
                {:system #fhir/uri "urn:oid:2.16.840.1.113883.3.1937.777.24.5.3"
                 :code #fhir/code "2.16.840.1.113883.3.1937.777.24.5.3.6"}
               #fhir/Coding
                {:system #fhir/uri "urn:oid:2.16.840.1.113883.3.1937.777.24.5.3"
                 :code #fhir/code "2.16.840.1.113883.3.1937.777.24.5.3.8"}]}]}]}]
    (with-system-data [{:blaze.db/keys [node]} custom-search-param-config]
      [[[:put {:fhir/type :fhir/Consent :id "0"
               :provision nested-provision}]
        [:put {:fhir/type :fhir/Consent :id "1"
               :provision nested-provision}]
        [:put {:fhir/type :fhir/Consent :id "2"
               :provision
               {:fhir/type :fhir.Consent/provision
                :type #fhir/code "permit"
                :code
                [#fhir/CodeableConcept
                  {:coding
                   [#fhir/Coding
                     {:system #fhir/uri "urn:oid:2.16.840.1.113883.3.1937.777.24.5.3"
                      :code #fhir/code "2.16.840.1.113883.3.1937.777.24.5.3.8"}]}]}}]
        [:put {:fhir/type :fhir/Consent :id "3"}]
        [:put {:fhir/type :fhir/Consent :id "4"
               :provision
               {:fhir/type :fhir.Consent/provision
                :provision
                [{:fhir/type :fhir.Consent/provision
                  :type #fhir/code "deny"
                  :code
                  [#fhir/CodeableConcept
                    {:coding
                     [#fhir/Coding
                       {:system #fhir/uri "urn:oid:2.16.840.1.113883.3.1937.777.24.5.3"
                        :code #fhir/code "2.16.840.1.113883.3.1937.777.24.5.3.8"}]}]}
                 {:fhir/type :fhir.Consent/provision
                  :type #fhir/code "permit"
                  :code
                  [#fhir/CodeableConcept
                    {:coding
                     [#fhir/Coding
                       {:system #fhir/uri "urn:oid:2.16.840.1.113883.3.1937.777.24.5.3"
                        :code #fhir/code "2.16.840.1.113883.3.1937.777.24.5.3.5"}]}]}]}}]]]

      (with-db [db node]
        (testing "custom search param with expression Consent.provision.provision.code"
          (testing "using code"
            (given-type-query db "Consent" [["provision-provision-code" "2.16.840.1.113883.3.1937.777.24.5.3.8"]]
              count := 3
              [0 :id] := "0"
              [1 :id] := "1"
              [2 :id] := "4")

            (testing "it is possible to start with the second consent"
              (given (pull-type-query db "Consent" [["provision-provision-code" "2.16.840.1.113883.3.1937.777.24.5.3.8"]] "1")
                count := 2
                [0 :id] := "1"
                [1 :id] := "4")))

          (testing "using system|code"
            (given-type-query db "Consent" [["provision-provision-code" "urn:oid:2.16.840.1.113883.3.1937.777.24.5.3|2.16.840.1.113883.3.1937.777.24.5.3.8"]]
              count := 3
              [0 :id] := "0"
              [1 :id] := "1"
              [2 :id] := "4")

            (testing "it is possible to start with the second consent"
              (given (pull-type-query db "Consent" [["provision-provision-code" "urn:oid:2.16.840.1.113883.3.1937.777.24.5.3|2.16.840.1.113883.3.1937.777.24.5.3.8"]] "1")
                count := 2
                [0 :id] := "1"
                [1 :id] := "4")))

          (testing "not matching code"
            (given-type-query db "Consent" [["provision-provision-code" "2.16.840.1.113883.3.1937.777.24.5.3.7"]]
              count := 0)))

        (testing "custom search param with expression Consent.provision.provision.type"
          (given-type-query db "Consent" [["provision-provision-type" "permit"]]
            count := 3
            [0 :id] := "0"
            [1 :id] := "1"
            [2 :id] := "4")

          (testing "it is possible to start with the second consent"
            (given (pull-type-query db "Consent" [["provision-provision-type" "permit"]] "1")
              count := 2
              [0 :id] := "1"
              [1 :id] := "4"))

          (testing "deny"
            (given-type-query db "Consent" [["provision-provision-type" "deny"]]
              count := 1
              [0 :id] := "4")))

        (testing "custom composite search param of code and type"
          (testing "using code"
            (given-type-query db "Consent" [["provision-provision-code-type" "2.16.840.1.113883.3.1937.777.24.5.3.8$permit"]]
              count := 2
              [0 :id] := "0"
              [1 :id] := "1")

            (testing "it is possible to start with the second consent"
              (given (pull-type-query db "Consent" [["provision-provision-code-type" "2.16.840.1.113883.3.1937.777.24.5.3.8$permit"]] "1")
                count := 1
                [0 :id] := "1")))

          (testing "using system|code"
            (given-type-query db "Consent" [["provision-provision-code-type" "urn:oid:2.16.840.1.113883.3.1937.777.24.5.3|2.16.840.1.113883.3.1937.777.24.5.3.8$permit"]]
              count := 2
              [0 :id] := "0"
              [1 :id] := "1")

            (testing "it is possible to start with the second consent"
              (given (pull-type-query db "Consent" [["provision-provision-code-type" "urn:oid:2.16.840.1.113883.3.1937.777.24.5.3|2.16.840.1.113883.3.1937.777.24.5.3.8$permit"]] "1")
                count := 1
                [0 :id] := "1")))

          (testing "code and type of the same provision"
            (given-type-query db "Consent" [["provision-provision-code-type" "2.16.840.1.113883.3.1937.777.24.5.3.8$deny"]]
              count := 1
              [0 :id] := "4"))

          (testing "code and type of different provisions don't match"
            (given-type-query db "Consent" [["provision-provision-code-type" "2.16.840.1.113883.3.1937.777.24.5.3.5$deny"]]
              count := 0)))))))

(deftest type-query-measure-report-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put {:fhir/type :fhir/MeasureReport
             :id "id-144132"
             :measure #fhir/canonical "http://example.com/fhir/Measure/181106"}]]]

    (with-db [db node]
      (testing "measure"
        (let [clauses [["measure" "http://example.com/fhir/Measure/181106"]]]
          (given (pull-type-query db "MeasureReport" clauses)
            count := 1
            [0 :id] := "id-144132"))))))

(deftest type-query-observation-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put {:fhir/type :fhir/Observation :id "id-0"
             :meta #fhir/Meta{:profile [#fhir/canonical "http://example.com/profile-uri-091902"]}
             :status #fhir/code "final"
             :effective
             #fhir/Period
              {:start #fhir/dateTime #system/date-time "2021-02-23T15:12:45+01:00"
               :end #fhir/dateTime #system/date-time "2021-02-23T16:00:00+01:00"}
             :value
             #fhir/Quantity
              {:value #fhir/decimal 0M
               :unit #fhir/string "kg/m²"
               :code #fhir/code "kg/m2"
               :system #fhir/uri "http://unitsofmeasure.org"}}]
      [:put {:fhir/type :fhir/Observation :id "id-1"
             :meta #fhir/Meta{:profile [#fhir/canonical "http://example.com/profile-uri-091902|1.1.0"]}
             :status #fhir/code "final"
             :effective #fhir/dateTime #system/date-time "2021-02-25"
             :value
             #fhir/Quantity
              {:value #fhir/decimal 1M
               :unit #fhir/string "kg/m²"
               :code #fhir/code "kg/m2"
               :system #fhir/uri "http://unitsofmeasure.org"}}]
      [:put {:fhir/type :fhir/Observation :id "id-2"
             :meta #fhir/Meta{:profile [#fhir/canonical "http://example.com/profile-uri-091902|2.4.7"]}
             :status #fhir/code "final"
             :value
             #fhir/Quantity
              {:value #fhir/decimal 2.11M
               :unit #fhir/string "kg/m²"
               :code #fhir/code "kg/m2"
               :system #fhir/uri "http://unitsofmeasure.org"}}]
      [:put {:fhir/type :fhir/Observation :id "id-3"
             :meta #fhir/Meta{:profile [#fhir/canonical "http://example.com/profile-uri-091902|2.3.9"]}
             :status #fhir/code "final"
             :value
             #fhir/Quantity
              {:value #fhir/decimal 3M
               :unit #fhir/string "kg/m²"
               :code #fhir/code "kg/m2"
               :system #fhir/uri "http://unitsofmeasure.org"}}]]]

    (with-db [db node]
      (testing "_profile"
        (testing "full URL and version matching without modifier"
          (given-type-query db "Observation" [["_profile" "http://example.com/profile-uri-091902"]]
            count := 1
            [0 :id] := "id-0")
          (given-type-query db "Observation" [["_profile" "http://example.com/profile-uri-091902|2.4.7"]]
            count := 1
            [0 :id] := "id-2"))

        (testing "below with URL only"
          (let [clauses [["_profile:below" "http://example.com/profile-uri-091902"]]]
            (given-type-query db "Observation" clauses
              count := 4
              [0 :id] := "id-0"
              [1 :id] := "id-1"
              [2 :id] := "id-2"
              [3 :id] := "id-3")

            (given (explain-type-query db "Observation" clauses)
              :scan-type := :ordered
              [:scan-clauses count] := 1
              [:scan-clauses 0 :code] := "_profile"
              [:scan-clauses 0 :modifier] := "below"
              :seek-clauses :? empty?)

            (testing "it is possible to start with the second observation"
              (given (pull-type-query db "Observation" clauses "id-1")
                count := 3
                [0 :id] := "id-1"
                [1 :id] := "id-2"
                [2 :id] := "id-3"))

            (testing "it is possible to start with the third observation"
              (given (pull-type-query db "Observation" clauses "id-2")
                count := 2
                [0 :id] := "id-2"
                [1 :id] := "id-3"))))

        (testing "below with URL and major version 1"
          (given-type-query db "Observation" [["_profile:below" "http://example.com/profile-uri-091902|1"]]
            count := 1
            [0 :id] := "id-1"))

        (testing "below with URL and major version 2"
          (given-type-query db "Observation" [["_profile:below" "http://example.com/profile-uri-091902|2"]]
            count := 2
            [0 :id] := "id-2"
            [1 :id] := "id-3")

          (testing "it is possible to start with the second observation"
            (given (pull-type-query db "Observation" [["_profile:below" "http://example.com/profile-uri-091902|2"]] "id-2")
              count := 2
              [0 :id] := "id-2"
              [1 :id] := "id-3")))

        (testing "below with URL and minor version 2.4"
          (given-type-query db "Observation" [["_profile:below" "http://example.com/profile-uri-091902|2.4"]]
            count := 1
            [0 :id] := "id-2")))

      (testing "date"
        (testing "with year precision"
          (given-type-query db "Observation" [["date" "2021"]]
            count := 2
            [0 :id] := "id-0"
            [1 :id] := "id-1"))

        (testing "with day precision"
          (testing "before the period"
            (given-type-query db "Observation" [["date" "2021-02-22"]]
              count := 0))

          (testing "within the period"
            (given-type-query db "Observation" [["date" "2021-02-23"]]
              count := 1
              [0 :id] := "id-0"))

          (testing "after the period"
            (given-type-query db "Observation" [["date" "2021-02-24"]]
              count := 0)))

        (testing "with second precision"
          (testing "before the start of the period"
            (given-type-query db "Observation" [["date" "ap2021-02-23T15:12:44+01:00"]]
              count := 0))

          (testing "at the start of the period"
            (given-type-query db "Observation" [["date" "ap2021-02-23T15:12:45+01:00"]]
              count := 1
              [0 :id] := "id-0"))

          (testing "within the period"
            (doseq [date ["ap2021-02-23T15:12:46+01:00"
                          "ap2021-02-23T15:30:00+01:00"
                          "ap2021-02-23T15:59:59+01:00"]]
              (given-type-query db "Observation" [["date" date]]
                count := 1
                [0 :id] := "id-0")))

          (testing "at the end of the period"
            (given-type-query db "Observation" [["date" "ap2021-02-23T16:00:00+01:00"]]
              count := 1
              [0 :id] := "id-0"))

          (testing "after the end of the period"
            (given-type-query db "Observation" [["date" "ap2021-02-23T16:00:01+01:00"]]
              count := 0))))

      (testing "value-quantity"
        (testing "without unit"
          (given-type-query db "Observation" [["value-quantity" "2.11"]]
            count := 1
            [0 :id] := "id-2"))

        (testing "with minimal unit"
          (let [clauses [["value-quantity" "2.11|kg/m2"]]]
            (given (pull-type-query db "Observation" clauses)
              count := 1
              [0 :id] := "id-2")))

        (testing "with human unit"
          (let [clauses [["value-quantity" "2.11|kg/m²"]]]
            (given (pull-type-query db "Observation" clauses)
              count := 1
              [0 :id] := "id-2")))

        (testing "with full unit"
          (let [clauses [["value-quantity" "2.11|http://unitsofmeasure.org|kg/m2"]]]
            (given (pull-type-query db "Observation" clauses)
              count := 1
              [0 :id] := "id-2")))

        (testing "with lesser precision"
          (let [clauses [["value-quantity" "2.1"]]]
            (given (pull-type-query db "Observation" clauses)
              count := 1
              [0 :id] := "id-2")))

        (testing "with even lesser precision"
          (let [clauses [["value-quantity" "2"]]]
            (given (pull-type-query db "Observation" clauses)
              count := 1
              [0 :id] := "id-2")))

        (testing "with two values"
          (let [clauses [["value-quantity" "0" "3"]]]
            (given (pull-type-query db "Observation" clauses)
              count := 2
              [0 :id] := "id-0"
              [1 :id] := "id-3")))

        (testing "with prefix"
          (testing "not equal"
            (given (d/type-query db "Observation" [["value-quantity" "ne2.11"]])
              ::anom/category := ::anom/unsupported
              ::anom/message := "Error in search parameter `value-quantity`: Unsupported prefix `ne`."))

          (testing "greater than"
            (let [clauses [["value-quantity" "gt2.11"]]]
              (given (pull-type-query db "Observation" clauses)
                count := 1
                [0 :id] := "id-3"))

            (testing "with lesser precision"
              (let [clauses [["value-quantity" "gt2.1"]]]
                (given (pull-type-query db "Observation" clauses)
                  count := 2
                  [0 :id] := "id-2"
                  [1 :id] := "id-3"))

              (testing "it is possible to start with the second observation"
                (let [clauses [["value-quantity" "gt2.1"]]]
                  (given (pull-type-query db "Observation" clauses "id-3")
                    count := 1
                    [0 :id] := "id-3"))))

            (testing "with even lesser precision"
              (let [clauses [["value-quantity" "gt2"]]]
                (given (pull-type-query db "Observation" clauses)
                  count := 2
                  [0 :id] := "id-2"
                  [1 :id] := "id-3"))))

          (testing "less than"
            (let [clauses [["value-quantity" "lt2.11"]]]
              (given (pull-type-query db "Observation" clauses)
                count := 2
                [0 :id] := "id-0"
                [1 :id] := "id-1"))

            (testing "it is possible to start with the second observation"
              (let [clauses [["value-quantity" "lt2.11"]]]
                (given (pull-type-query db "Observation" clauses "id-1")
                  count := 1
                  [0 :id] := "id-1")))

            (testing "with lesser precision"
              (let [clauses [["value-quantity" "lt2.1"]]]
                (given (pull-type-query db "Observation" clauses)
                  count := 2
                  [0 :id] := "id-0"
                  [1 :id] := "id-1")))

            (testing "with even lesser precision"
              (let [clauses [["value-quantity" "lt2"]]]
                (given (pull-type-query db "Observation" clauses)
                  count := 2
                  [0 :id] := "id-0"
                  [1 :id] := "id-1"))))

          (testing "greater equal"
            (let [clauses [["value-quantity" "ge2.11"]]]
              (given (pull-type-query db "Observation" clauses)
                count := 2
                [0 :id] := "id-2"
                [1 :id] := "id-3"))

            (testing "it is possible to start with the second observation"
              (let [clauses [["value-quantity" "ge2.11"]]]
                (given (pull-type-query db "Observation" clauses "id-3")
                  count := 1
                  [0 :id] := "id-3")))

            (testing "with lesser precision"
              (let [clauses [["value-quantity" "ge2.1"]]]
                (given (pull-type-query db "Observation" clauses)
                  count := 2
                  [0 :id] := "id-2"
                  [1 :id] := "id-3")))

            (testing "with even lesser precision"
              (let [clauses [["value-quantity" "ge2"]]]
                (given (pull-type-query db "Observation" clauses)
                  count := 2
                  [0 :id] := "id-2"
                  [1 :id] := "id-3"))))

          (testing "less equal"
            (let [clauses [["value-quantity" "le2.11"]]]
              (given (pull-type-query db "Observation" clauses)
                count := 3
                [0 :id] := "id-0"
                [1 :id] := "id-1"
                [2 :id] := "id-2"))

            (testing "it is possible to start with the second observation"
              (let [clauses [["value-quantity" "le2.11"]]]
                (given (pull-type-query db "Observation" clauses "id-1")
                  count := 2
                  [0 :id] := "id-1"
                  [1 :id] := "id-2")))

            (testing "with lesser precision"
              (let [clauses [["value-quantity" "le2.1"]]]
                (given (pull-type-query db "Observation" clauses)
                  count := 2
                  [0 :id] := "id-0"
                  [1 :id] := "id-1")))

            (testing "with even lesser precision"
              (let [clauses [["value-quantity" "le2"]]]
                (given (pull-type-query db "Observation" clauses)
                  count := 2
                  [0 :id] := "id-0"
                  [1 :id] := "id-1"))))

          (testing "starts after"
            (given (d/type-query db "Observation" [["value-quantity" "sa2.11"]])
              ::anom/category := ::anom/unsupported
              ::anom/message := "Error in search parameter `value-quantity`: Unsupported prefix `sa`."))

          (testing "ends before"
            (given (d/type-query db "Observation" [["value-quantity" "eb2.11"]])
              ::anom/category := ::anom/unsupported
              ::anom/message := "Error in search parameter `value-quantity`: Unsupported prefix `eb`."))

          (testing "approximately"
            (given (d/type-query db "Observation" [["value-quantity" "ap2.11"]])
              ::anom/category := ::anom/unsupported
              ::anom/message := "Error in search parameter `value-quantity`: Unsupported prefix `ap`.")))

        (testing "with more than one value"
          (let [clauses [["value-quantity" "2.11|kg/m2" "1|kg/m2"]]]
            (given (pull-type-query db "Observation" clauses)
              count := 2
              [0 :id] := "id-1"
              [1 :id] := "id-2")))

        (testing "with invalid decimal value"
          (given (d/type-query db "Observation" [["value-quantity" "a"]])
            ::anom/category := ::anom/incorrect
            ::anom/message := "Error in search parameter `value-quantity`: Invalid decimal value `a`.")))

      (testing "status and value-quantity"
        (let [clauses [["status" "final"] ["value-quantity" "2.11|kg/m2"]]]
          (given (pull-type-query db "Observation" clauses)
            count := 1
            [0 :id] := "id-2"))

        (testing "with lesser precision"
          (let [clauses [["status" "final"] ["value-quantity" "2.1|kg/m2"]]]
            (given (pull-type-query db "Observation" clauses)
              count := 1
              [0 :id] := "id-2")))

        (testing "with two values"
          (let [clauses [["status" "final"] ["value-quantity" "0" "3"]]]
            (given (pull-type-query db "Observation" clauses)
              count := 2
              [0 :id] := "id-0"
              [1 :id] := "id-3")))

        (testing "with prefix"
          (testing "not equal"
            (let [clauses [["status" "final"] ["value-quantity" "ne2.11|kg/m2"]]]
              (given (d/type-query db "Observation" clauses)
                ::anom/category := ::anom/unsupported
                ::anom/message := "Error in search parameter `value-quantity`: Unsupported prefix `ne`.")))

          (testing "greater than"
            (let [clauses [["status" "final"] ["value-quantity" "gt2.11|kg/m2"]]]
              (given (pull-type-query db "Observation" clauses)
                count := 1
                [0 :id] := "id-3"))

            (testing "with lesser precision"
              (let [clauses [["status" "final"] ["value-quantity" "gt2.1|kg/m2"]]]
                (given (pull-type-query db "Observation" clauses)
                  count := 2
                  [0 :id] := "id-2"
                  [1 :id] := "id-3"))))

          (testing "less than"
            (let [clauses [["status" "final"] ["value-quantity" "lt2.11|kg/m2"]]]
              (given (pull-type-query db "Observation" clauses)
                count := 2
                [0 :id] := "id-0"
                [1 :id] := "id-1")))

          (testing "greater equal"
            (given-type-query db "Observation" [["status" "final"]
                                                ["value-quantity" "ge2.11|kg/m2"]]
              count := 2
              [0 :id] := "id-2"
              [1 :id] := "id-3"))

          (testing "less equal"
            (let [clauses [["status" "final"] ["value-quantity" "le2.11|kg/m2"]]]
              (given (pull-type-query db "Observation" clauses)
                count := 3
                [0 :id] := "id-0"
                [1 :id] := "id-1"
                [2 :id] := "id-2"))

            (testing "with lesser precision"
              (let [clauses [["status" "final"] ["value-quantity" "le2.1|kg/m2"]]]
                (given (pull-type-query db "Observation" clauses)
                  count := 2
                  [0 :id] := "id-0"
                  [1 :id] := "id-1"))))

          (testing "starts after"
            (let [clauses [["status" "final"] ["value-quantity" "sa2.11|kg/m2"]]]
              (given (d/type-query db "Observation" clauses)
                ::anom/category := ::anom/unsupported
                ::anom/message := "Error in search parameter `value-quantity`: Unsupported prefix `sa`.")))

          (testing "ends before"
            (let [clauses [["status" "final"] ["value-quantity" "eb2.11|kg/m2"]]]
              (given (d/type-query db "Observation" clauses)
                ::anom/category := ::anom/unsupported
                ::anom/message := "Error in search parameter `value-quantity`: Unsupported prefix `eb`.")))

          (testing "approximately"
            (let [clauses [["status" "final"] ["value-quantity" "ap2.11|kg/m2"]]]
              (given (d/type-query db "Observation" clauses)
                ::anom/category := ::anom/unsupported
                ::anom/message := "Error in search parameter `value-quantity`: Unsupported prefix `ap`."))))

        (testing "with more than one value"
          (let [clauses [["status" "final"] ["value-quantity" "2.11|kg/m2" "1|kg/m2"]]]
            (given (pull-type-query db "Observation" clauses)
              count := 2
              [0 :id] := "id-1"
              [1 :id] := "id-2"))))

      (testing "value-quantity and status"
        (given-type-query db "Observation" [["value-quantity" "2.11|kg/m2"] ["status" "final"]]
          count := 1
          [0 :id] := "id-2"))

      (testing "status and sort by _lastUpdated"
        (given-type-query db "Observation" [[:sort "_lastUpdated" :asc] ["status" "final"]]
          count := 4))

      (testing "three clauses"
        (given-type-query db "Observation" [["_profile:below" "http://example.com/profile-uri-091902"]
                                            ["status" "final"]
                                            ["date" "2021"]]
          count := 2
          [0 :id] := "id-0"
          [1 :id] := "id-1")))))

(deftest type-query-value-set-url-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put {:fhir/type :fhir/ValueSet :id "id-0"
             :url #fhir/uri "http://example.com/vs-091902"
             :version #fhir/string "1.0.0"
             :status #fhir/code "active"}]
      [:put {:fhir/type :fhir/ValueSet :id "id-1"
             :url #fhir/uri "http://example.com/vs-091902"
             :version #fhir/string "2.4.1"
             :status #fhir/code "active"}]
      [:put {:fhir/type :fhir/ValueSet :id "id-2"
             :url #fhir/uri "http://example.com/vs-091902"
             :version #fhir/string "2.7.3"
             :status #fhir/code "active"}]
      [:put {:fhir/type :fhir/ValueSet :id "id-3"
             :url #fhir/uri "http://example.com/vs-other"
             :version #fhir/string "1.0.0"
             :status #fhir/code "active"}]
      [:put {:fhir/type :fhir/ValueSet :id "id-4"
             :url #fhir/uri "http://example.com/vs-091902"
             :status #fhir/code "active"}]]]

    (with-db [db node]
      (testing "url"
        (testing "exact match without version finds all versions"
          (given-type-query db "ValueSet" [["url" "http://example.com/vs-091902"]]
            count := 4
            [0 :id] := "id-0"
            [1 :id] := "id-1"
            [2 :id] := "id-2"
            [3 :id] := "id-4"))

        (testing "exact match with version finds only matching version"
          (given-type-query db "ValueSet" [["url" "http://example.com/vs-091902|1.0.0"]]
            count := 1
            [0 :id] := "id-0"))

        (testing "exact match with wrong version finds nothing"
          (given-type-query db "ValueSet" [["url" "http://example.com/vs-091902|9.9.9"]]
            count := 0))

        (testing "below with URL only matches all versions"
          (given-type-query db "ValueSet" [["url:below" "http://example.com/vs-091902"]]
            count := 4
            [0 :id] := "id-0"
            [1 :id] := "id-1"
            [2 :id] := "id-2"
            [3 :id] := "id-4"))

        (testing "below with URL and major version 1"
          (given-type-query db "ValueSet" [["url:below" "http://example.com/vs-091902|1"]]
            count := 1
            [0 :id] := "id-0"))

        (testing "below with URL and major version 2"
          (given-type-query db "ValueSet" [["url:below" "http://example.com/vs-091902|2"]]
            count := 2
            [0 :id] := "id-1"
            [1 :id] := "id-2"))

        (testing "below with URL and minor version 2.4"
          (given-type-query db "ValueSet" [["url:below" "http://example.com/vs-091902|2.4"]]
            count := 1
            [0 :id] := "id-1"))

        (testing "below with URL and patch version 2.4.1"
          (given-type-query db "ValueSet" [["url:below" "http://example.com/vs-091902|2.4.1"]]
            count := 1
            [0 :id] := "id-1"))

        (testing "below with URL and non-matching major version 3"
          (given-type-query db "ValueSet" [["url:below" "http://example.com/vs-091902|3"]]
            count := 0))

        (testing "resource without version is NOT found by versioned exact url"
          (given-type-query db "ValueSet" [["url" "http://example.com/vs-091902|1.0.0"]]
            count := 1
            [0 :id] := "id-0"))

        (testing "mixed values: one unversioned, one exact versioned"
          (given-type-query db "ValueSet"
                            [["url" "http://example.com/vs-other" "http://example.com/vs-091902|2.4.1"]]
            count := 2
            [0 :id] := "id-1"
            [1 :id] := "id-3"))

        (testing "mixed values: one unversioned, one below with major version"
          (given-type-query db "ValueSet"
                            [["url:below" "http://example.com/vs-other" "http://example.com/vs-091902|2"]]
            count := 3
            [0 :id] := "id-1"
            [1 :id] := "id-2"
            [2 :id] := "id-3"))))))

(deftest type-query-observation-code-value-quantity-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put {:fhir/type :fhir/Observation :id "id-0"
             :status #fhir/code "final"
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:system #fhir/uri "http://loinc.org"
                  :code #fhir/code "8480-6"}]}
             :value
             #fhir/Quantity
              {:value #fhir/decimal 130M
               :code #fhir/code "mm[Hg]"
               :system #fhir/uri "http://unitsofmeasure.org"}}]
      [:put {:fhir/type :fhir/Observation :id "id-1"
             :status #fhir/code "final"
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:system #fhir/uri "http://loinc.org"
                  :code #fhir/code "8480-6"}]}
             :value
             #fhir/Quantity
              {:value #fhir/decimal 150M
               :code #fhir/code "mm[Hg]"
               :system #fhir/uri "http://unitsofmeasure.org"}}]
      [:put {:fhir/type :fhir/Observation :id "id-2"
             :status #fhir/code "final"
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:system #fhir/uri "http://loinc.org"
                  :code #fhir/code "8462-4"}]}
             :value
             #fhir/Quantity
              {:value #fhir/decimal 90M
               :code #fhir/code "mm[Hg]"
               :system #fhir/uri "http://unitsofmeasure.org"}}]
      [:put {:fhir/type :fhir/Observation :id "id-3"
             :status #fhir/code "final"
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:system #fhir/uri "http://loinc.org"
                  :code #fhir/code "8462-4"}]}
             :value
             #fhir/Quantity
              {:value #fhir/decimal 70M
               :code #fhir/code "mm[Hg]"
               :system #fhir/uri "http://unitsofmeasure.org"}}]]]

    (with-db [db node]
      (testing "missing second value part"
        (given (d/type-query db "Observation" [["code-value-quantity" "8480-6"]])
          ::anom/category := ::anom/incorrect
          ::anom/message := "Error in search parameter `code-value-quantity`: Miss the second part is composite search value `8480-6`."))

      (testing "invalid quantity value part"
        (given (d/type-query db "Observation" [["code-value-quantity" "8480-6$a"]])
          ::anom/category := ::anom/incorrect
          ::anom/message := "Error in search parameter `code-value-quantity`: Invalid decimal value `a`."))

      (testing "as first clause"
        (given-type-query db "Observation" [["code-value-quantity" "8480-6$ge140"]]
          count := 1
          [0 :id] := "id-1")

        (given-type-query db "Observation" [["code-value-quantity" "http://loinc.org|8462-4$ge90|mm[Hg]"]]
          count := 1
          [0 :id] := "id-2"))

      (testing "as second clause"
        (given-type-query db "Observation" [["status" "final"]
                                            ["code-value-quantity" "http://loinc.org|8480-6$ge140|mm[Hg]"]]
          count := 1
          [0 :id] := "id-1"))

      (testing "with matcher"
        (let [matcher (d/compile-type-matcher node "Observation" [["code-value-quantity" "8480-6$ge140"]])
              xform (d/matcher-transducer db matcher)]
          (given (into [] xform (d/type-list db "Observation"))
            count := 1
            [0 :id] := "id-1")))

      (testing "with individual code and value-quantity clauses"
        (given-type-query db "Observation" [["code" "http://loinc.org|8480-6"]
                                            ["value-quantity" "ge140|mm[Hg]"]]
          count := 1
          [0 :id] := "id-1"))

      (testing "resulting on more than one observation"
        (testing "as first clause"
          (testing "code as system|code"
            (testing "value as value|unit"
              (let [clauses [["code-value-quantity" "http://loinc.org|8480-6$ge130|mm[Hg]"]]]
                (given (pull-type-query db "Observation" clauses)
                  count := 2
                  [0 :id] := "id-0"
                  [1 :id] := "id-1")))
            (testing "value as value"
              (let [clauses [["code-value-quantity" "http://loinc.org|8480-6$ge130"]]]
                (given (pull-type-query db "Observation" clauses)
                  count := 2
                  [0 :id] := "id-0"
                  [1 :id] := "id-1"))))
          (testing "code as code"
            (testing "value as value|unit"
              (let [clauses [["code-value-quantity" "8480-6$ge130|mm[Hg]"]]]
                (given (pull-type-query db "Observation" clauses)
                  count := 2
                  [0 :id] := "id-0"
                  [1 :id] := "id-1")))
            (testing "value as value"
              (let [clauses [["code-value-quantity" "8480-6$ge130"]]]
                (given (pull-type-query db "Observation" clauses)
                  count := 2
                  [0 :id] := "id-0"
                  [1 :id] := "id-1"))))

          (testing "it is possible to start with the second observation"
            (testing "code as system|code"
              (testing "value as value|unit"
                (let [clauses [["code-value-quantity" "http://loinc.org|8480-6$ge130|mm[Hg]"]]]
                  (given (pull-type-query db "Observation" clauses "id-1")
                    count := 1
                    [0 :id] := "id-1")))
              (testing "value as value"
                (let [clauses [["code-value-quantity" "http://loinc.org|8480-6$ge130"]]]
                  (given (pull-type-query db "Observation" clauses "id-1")
                    count := 1
                    [0 :id] := "id-1"))))
            (testing "code as code"
              (testing "value as value|unit"
                (let [clauses [["code-value-quantity" "8480-6$ge130|mm[Hg]"]]]
                  (given (pull-type-query db "Observation" clauses "id-1")
                    count := 1
                    [0 :id] := "id-1")))
              (testing "value as value"
                (let [clauses [["code-value-quantity" "8480-6$ge130"]]]
                  (given (pull-type-query db "Observation" clauses "id-1")
                    count := 1
                    [0 :id] := "id-1"))))))

        (testing "as second clause"
          (testing "code as system|code"
            (testing "value as value|unit"
              (let [clauses [["status" "final"]
                             ["code-value-quantity" "http://loinc.org|8480-6$ge130|mm[Hg]"]]]
                (given (pull-type-query db "Observation" clauses)
                  count := 2
                  [0 :id] := "id-0"
                  [1 :id] := "id-1")))
            (testing "value as value"
              (let [clauses [["status" "final"]
                             ["code-value-quantity" "http://loinc.org|8480-6$ge130"]]]
                (given (pull-type-query db "Observation" clauses)
                  count := 2
                  [0 :id] := "id-0"
                  [1 :id] := "id-1"))))
          (testing "code as code"
            (testing "value as value|unit"
              (let [clauses [["status" "final"]
                             ["code-value-quantity" "8480-6$ge130|mm[Hg]"]]]
                (given (pull-type-query db "Observation" clauses)
                  count := 2
                  [0 :id] := "id-0"
                  [1 :id] := "id-1")))
            (testing "value as value"
              (let [clauses [["status" "final"]
                             ["code-value-quantity" "8480-6$ge130"]]]
                (given (pull-type-query db "Observation" clauses)
                  count := 2
                  [0 :id] := "id-0"
                  [1 :id] := "id-1"))))

          (testing "it is possible to start with the second observation"
            (testing "code as system|code"
              (testing "value as value|unit"
                (let [clauses [["status" "final"]
                               ["code-value-quantity" "http://loinc.org|8480-6$ge130|mm[Hg]"]]]
                  (given (pull-type-query db "Observation" clauses "id-1")
                    count := 1
                    [0 :id] := "id-1")))
              (testing "value as value"
                (let [clauses [["status" "final"]
                               ["code-value-quantity" "http://loinc.org|8480-6$ge130"]]]
                  (given (pull-type-query db "Observation" clauses "id-1")
                    count := 1
                    [0 :id] := "id-1"))))
            (testing "code as code"
              (testing "value as value|unit"
                (let [clauses [["status" "final"]
                               ["code-value-quantity" "8480-6$ge130|mm[Hg]"]]]
                  (given (pull-type-query db "Observation" clauses "id-1")
                    count := 1
                    [0 :id] := "id-1")))
              (testing "value as value"
                (let [clauses [["status" "final"]
                               ["code-value-quantity" "8480-6$ge130"]]]
                  (given (pull-type-query db "Observation" clauses "id-1")
                    count := 1
                    [0 :id] := "id-1"))))))

        (testing "with individual code and value-quantity clauses"
          (testing "code as system|code"
            (testing "value as value|unit"
              (let [clauses [["code" "http://loinc.org|8480-6"]
                             ["value-quantity" "ge130|mm[Hg]"]]]
                (given (pull-type-query db "Observation" clauses)
                  count := 2
                  [0 :id] := "id-0"
                  [1 :id] := "id-1")))
            (testing "value as value"
              (let [clauses [["code" "http://loinc.org|8480-6"]
                             ["value-quantity" "ge130"]]]
                (given (pull-type-query db "Observation" clauses)
                  count := 2
                  [0 :id] := "id-0"
                  [1 :id] := "id-1"))))
          (testing "code as code"
            (testing "value as value|unit"
              (let [clauses [["code" "8480-6"]
                             ["value-quantity" "ge130|mm[Hg]"]]]
                (given (pull-type-query db "Observation" clauses)
                  count := 2
                  [0 :id] := "id-0"
                  [1 :id] := "id-1")))
            (testing "value as value"
              (let [clauses [["code" "8480-6"]
                             ["value-quantity" "ge130"]]]
                (given (pull-type-query db "Observation" clauses)
                  count := 2
                  [0 :id] := "id-0"
                  [1 :id] := "id-1"))))

          (testing "it is possible to start with the second observation"
            (testing "code as system|code"
              (testing "value as value|unit"
                (let [clauses [["code" "http://loinc.org|8480-6"]
                               ["value-quantity" "ge130|mm[Hg]"]]]
                  (given (pull-type-query db "Observation" clauses "id-1")
                    count := 1
                    [0 :id] := "id-1")))
              (testing "value as value"
                (let [clauses [["code" "http://loinc.org|8480-6"]
                               ["value-quantity" "ge130"]]]
                  (given (pull-type-query db "Observation" clauses "id-1")
                    count := 1
                    [0 :id] := "id-1"))))
            (testing "code as code"
              (testing "value as value|unit"
                (let [clauses [["code" "8480-6"]
                               ["value-quantity" "ge130|mm[Hg]"]]]
                  (given (pull-type-query db "Observation" clauses "id-1")
                    count := 1
                    [0 :id] := "id-1")))
              (testing "value as value"
                (let [clauses [["code" "8480-6"]
                               ["value-quantity" "ge130"]]]
                  (given (pull-type-query db "Observation" clauses "id-1")
                    count := 1
                    [0 :id] := "id-1"))))))))))

(deftest type-query-observation-code-value-concept-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put {:fhir/type :fhir/Observation :id "0"
             :status #fhir/code "final"
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:system #fhir/uri "http://loinc.org"
                  :code #fhir/code "94564-2"
                  :display #fhir/string "SARS-CoV-2 (COVID-19) IgM Ab [Presence]"}]}
             :value
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:system #fhir/uri "http://snomed.info/sct"
                  :code #fhir/code "260373001"
                  :display #fhir/string "Detected (qualifier value)"}]}}]
      [:put {:fhir/type :fhir/Observation :id "1"
             :status #fhir/code "final"
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:system #fhir/uri "http://loinc.org"
                  :code #fhir/code "94564-2"
                  :display #fhir/string "SARS-CoV-2 (COVID-19) IgM Ab [Presence]"}]}
             :value
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:system #fhir/uri "http://snomed.info/sct"
                  :code #fhir/code "260415000"
                  :display #fhir/string "Not detected (qualifier value)"}]}}]
      [:put {:fhir/type :fhir/Observation :id "2"
             :status #fhir/code "final"
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:system #fhir/uri "http://loinc.org"
                  :code #fhir/code "94564-2"
                  :display #fhir/string "SARS-CoV-2 (COVID-19) IgM Ab [Presence]"}]}
             :value
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:system #fhir/uri "http://snomed.info/sct"
                  :code #fhir/code "260373001"
                  :display #fhir/string "Detected (qualifier value)"}]}}]]]

    (with-db [db node]
      (testing "missing second value part"
        (given (d/type-query db "Observation" [["code-value-concept" "http://loinc.org|94564-2"]])
          ::anom/category := ::anom/incorrect
          ::anom/message := "Error in search parameter `code-value-concept`: Miss the second part is composite search value `http://loinc.org|94564-2`."))

      (testing "as first clause"
        (testing "code as system|code"
          (testing "value as system|code"
            (given-type-query db "Observation" [["code-value-concept" "http://loinc.org|94564-2$http://snomed.info/sct|260373001"]]
              count := 2
              [0 :id] := "0"
              [1 :id] := "2"))

          (testing "value as code"
            (given-type-query db "Observation" [["code-value-concept" "http://loinc.org|94564-2$260373001"]]
              count := 2
              [0 :id] := "0"
              [1 :id] := "2")))

        (testing "code as code"
          (testing "value as system|code"
            (given-type-query db "Observation" [["code-value-concept" "94564-2$http://snomed.info/sct|260373001"]]
              count := 2
              [0 :id] := "0"
              [1 :id] := "2"))

          (testing "value as code"
            (given-type-query db "Observation" [["code-value-concept" "94564-2$260373001"]]
              count := 2
              [0 :id] := "0"
              [1 :id] := "2")))

        (testing "it is possible to start with the second observation"
          (testing "code as system|code"
            (testing "value as system|code"
              (given (pull-type-query db "Observation" [["code-value-concept" "http://loinc.org|94564-2$http://snomed.info/sct|260373001"]] "2")
                count := 1
                [0 :id] := "2"))

            (testing "value as code"
              (given (pull-type-query db "Observation" [["code-value-concept" "http://loinc.org|94564-2$260373001"]] "2")
                count := 1
                [0 :id] := "2")))

          (testing "code as code"
            (testing "value as system|code"
              (given (pull-type-query db "Observation" [["code-value-concept" "94564-2$http://snomed.info/sct|260373001"]] "2")
                count := 1
                [0 :id] := "2"))

            (testing "value as code"
              (given (pull-type-query db "Observation" [["code-value-concept" "94564-2$260373001"]] "2")
                count := 1
                [0 :id] := "2")))))

      (testing "as second clause"
        (testing "code as system|code"
          (testing "value as system|code"
            (given-type-query db "Observation" [["status" "final"]
                                                ["code-value-concept" "http://loinc.org|94564-2$http://snomed.info/sct|260373001"]]
              count := 2
              [0 :id] := "0"
              [1 :id] := "2"))

          (testing "value as code"
            (given-type-query db "Observation" [["status" "final"]
                                                ["code-value-concept" "http://loinc.org|94564-2$260373001"]]
              count := 2
              [0 :id] := "0"
              [1 :id] := "2")))

        (testing "code as code"
          (testing "value as system|code"
            (given-type-query db "Observation" [["status" "final"]
                                                ["code-value-concept" "94564-2$http://snomed.info/sct|260373001"]]
              count := 2
              [0 :id] := "0"
              [1 :id] := "2"))

          (testing "value as code"
            (given-type-query db "Observation" [["status" "final"]
                                                ["code-value-concept" "94564-2$260373001"]]
              count := 2
              [0 :id] := "0"
              [1 :id] := "2"))))

      (testing "with multiple values"
        (let [clauses [["code-value-concept" "http://loinc.org|94564-2$http://snomed.info/sct|260373001"
                        "http://loinc.org|94564-2$http://snomed.info/sct|260415000"]]]
          (given-type-query db "Observation" clauses
            count := 3
            [0 :id] := "0"
            [1 :id] := "1"
            [2 :id] := "2")

          (testing "it is possible to start with the second observation"
            (given (pull-type-query db "Observation" clauses "1")
              count := 2
              [0 :id] := "1"
              [1 :id] := "2"))))

      (testing "with matcher"
        (let [matcher (d/compile-type-matcher node "Observation" [["code-value-concept" "94564-2$260373001"]])
              xform (d/matcher-transducer db matcher)]
          (given (into [] xform (d/type-list db "Observation"))
            count := 2
            [0 :id] := "0"
            [1 :id] := "2"))))))

(deftest type-query-observation-code-value-concept-combined-test
  (testing "combining a more selective token clause with a composite
  token-token clause (#3642)"
    ;; All Observations share the same code-value-concept, but only one has
    ;; status `preliminary`. The composite clause therefore has a more than 10x
    ;; larger estimated scan size than the status clause and is promoted to an
    ;; other-clause that is filtered via -single-version-id-matcher.
    (let [code #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "http://loinc.org"
                    :code #fhir/code "94564-2"}]}
          value #fhir/CodeableConcept
                 {:coding
                  [#fhir/Coding
                    {:system #fhir/uri "http://snomed.info/sct"
                     :code #fhir/code "260373001"}]}]
      (with-system-data [{:blaze.db/keys [node]} config]
        [(into [[:put {:fhir/type :fhir/Observation :id "prelim"
                       :status #fhir/code "preliminary"
                       :code code :value value}]]
               (map (fn [i]
                      [:put {:fhir/type :fhir/Observation :id (str i)
                             :status #fhir/code "final"
                             :code code :value value}]))
               (range 11))]

        (with-db [db node]
          (testing "the composite token-token clause is planned as a seek clause"
          ;; Guards that the data actually triggers the
          ;; -single-version-id-matcher branch. If this fails (e.g. after a
          ;; change to the scan-factor), the query below no longer exercises
          ;; that branch.
            (given (explain-type-query db "Observation"
                                       [["status" "preliminary"]
                                        ["code-value-concept" "http://loinc.org|94564-2$http://snomed.info/sct|260373001"]])
              :scan-type := :ordered
              [:scan-clauses count] := 1
              [:scan-clauses 0 :code] := "status"
              [:seek-clauses count] := 1
              [:seek-clauses 0 :code] := "code-value-concept"))

          (given-type-query db "Observation"
                            [["status" "preliminary"]
                             ["code-value-concept" "http://loinc.org|94564-2$http://snomed.info/sct|260373001"]]
            count := 1
            [0 :id] := "prelim"))))))

(deftest type-query-observation-code-subject-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]
      [:put {:fhir/type :fhir/Patient :id "1"}]
      [:put {:fhir/type :fhir/Group :id "0"}]
      [:put {:fhir/type :fhir/Group :id "1"}]
      [:put {:fhir/type :fhir/Observation :id "0"
             :category
             [#fhir/CodeableConcept
               {:coding
                [#fhir/Coding
                  {:system #fhir/uri "system-182245"
                   :code #fhir/code "code-182257"}]}]
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:system #fhir/uri "http://loinc.org"
                  :code #fhir/code "94564-2"}]}
             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
      [:put {:fhir/type :fhir/Observation :id "1"
             :category
             [#fhir/CodeableConcept
               {:coding
                [#fhir/Coding
                  {:system #fhir/uri "system-182245"
                   :code #fhir/code "code-182257"}]}]
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:system #fhir/uri "http://loinc.org"
                  :code #fhir/code "8480-6"}]}
             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
      [:put {:fhir/type :fhir/Observation :id "2"
             :category
             [#fhir/CodeableConcept
               {:coding
                [#fhir/Coding
                  {:system #fhir/uri "system-182245"
                   :code #fhir/code "code-182257"}]}]
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:system #fhir/uri "http://loinc.org"
                  :code #fhir/code "94564-2"}]}
             :subject #fhir/Reference{:reference #fhir/string "Patient/1"}}]
      [:put {:fhir/type :fhir/Observation :id "3"
             :category
             [#fhir/CodeableConcept
               {:coding
                [#fhir/Coding
                  {:system #fhir/uri "system-182245"
                   :code #fhir/code "code-182257"}]}]
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:system #fhir/uri "http://loinc.org"
                  :code #fhir/code "94564-2"}]}
             :subject #fhir/Reference{:reference #fhir/string "Group/0"}}]
      [:put {:fhir/type :fhir/Observation :id "4"
             :category
             [#fhir/CodeableConcept
               {:coding
                [#fhir/Coding
                  {:system #fhir/uri "system-182245"
                   :code #fhir/code "code-182257"}]}]
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:system #fhir/uri "http://loinc.org"
                  :code #fhir/code "94564-2"}]}
             :subject #fhir/Reference{:reference #fhir/string "Group/1"}}]]]

    (with-db [db node]
      (doseq [code ["http://loinc.org|94564-2" "94564-2"]]
        (testing "as first clause"
          (testing "with one patient"
            (doseq [subject-clause [["subject" "Patient/0"]
                                    ["patient" "Patient/0"]
                                    ["patient" "0"]]
                    clauses [[subject-clause ["code" code]]]]
              (given-type-query db "Observation" clauses
                count := 1
                [0 :id] := "0")

              (when (= "http://loinc.org|94564-2" code)
                (given (explain-type-query db "Observation" clauses)
                  :query-type := :compartment
                  :scan-type := :ordered
                  [:scan-clauses count] := 1
                  [:scan-clauses 0 :code] := "code"
                  [:scan-clauses 0 :values] := ["http://loinc.org|94564-2"]
                  :seek-clauses :? empty?))

              (when (= "94564-2" code)
                (given (explain-type-query db "Observation" clauses)
                  :query-type := :type
                  :scan-type := :ordered
                  [:scan-clauses count] := 2
                  [:scan-clauses 1 :code] := "code"
                  [:scan-clauses 1 :values] := ["94564-2"]
                  :seek-clauses :? empty?))))

          (testing "with one group"
            (given-type-query db "Observation" [["subject" "Group/0"] ["code" code]]
              count := 1
              [0 :id] := "3"))

          (testing "with two patients"
            (doseq [subject-clause [["subject" "Patient/0" "Patient/1"]
                                    ["patient" "Patient/0" "Patient/1"]
                                    ["patient" "Patient/0" "1"]
                                    ["patient" "0" "Patient/1"]
                                    ["patient" "0" "1"]]]
              (doseq [clauses [[subject-clause
                                ["code" code]]
                               [subject-clause
                                ["code" code]
                                ["category" "system-182245|code-182257"]]]]
                (given-type-query db "Observation" clauses
                  count := 2
                  [0 :id] := "0"
                  [1 :id] := "2")

                (testing "it is possible to start with the second observation"
                  (given (pull-type-query db "Observation" clauses "2")
                    count := 1
                    [0 :id] := "2")))))

          (testing "with two groups"
            (let [clauses [["subject" "Group/0" "Group/1"] ["code" code]]]
              (given-type-query db "Observation" clauses
                count := 2
                [0 :id] := "3"
                [1 :id] := "4")

              (testing "it is possible to start with the second observation"
                (given (pull-type-query db "Observation" clauses "4")
                  count := 1
                  [0 :id] := "4")))))

        (testing "as second clause"
          (testing "with one patient"
            (doseq [subject-clause [["subject" "Patient/0"]
                                    ["patient" "Patient/0"]
                                    ["patient" "0"]]]
              (given-type-query db "Observation" [["code" code] subject-clause]
                count := 1
                [0 :id] := "0")))

          (testing "with one group"
            (let [clauses [["code" code] ["subject" "Group/0"]]]
              (given-type-query db "Observation" clauses
                count := 1
                [0 :id] := "3")))

          (testing "with two patients"
            (doseq [subject-clause [["subject" "Patient/0" "Patient/1"]
                                    ["patient" "Patient/0" "Patient/1"]
                                    ["patient" "Patient/0" "1"]
                                    ["patient" "0" "Patient/1"]
                                    ["patient" "0" "1"]]]
              (let [clauses [["code" code] subject-clause]]
                (given-type-query db "Observation" clauses
                  count := 2
                  [0 :id] := "0"
                  [1 :id] := "2")

                (testing "it is possible to start with the second observation"
                  (given (pull-type-query db "Observation" clauses "2")
                    count := 1
                    [0 :id] := "2")))))

          (testing "with two groups"
            (let [clauses [["code" code] ["subject" "Group/0" "Group/1"]]]
              (given-type-query db "Observation" clauses
                count := 2
                [0 :id] := "3"
                [1 :id] := "4")

              (testing "it is possible to start with the second observation"
                (given (pull-type-query db "Observation" clauses "4")
                  count := 1
                  [0 :id] := "4")))))

        (testing "with both subject and patient parameters"
          (testing "with one patient"
            (doseq [ref ["Patient/0" "0"]
                    clauses [[["code" code]
                              ["subject" "Patient/0"]
                              ["patient" ref]]
                             [["code" code]
                              ["patient" ref]
                              ["subject" "Patient/0"]]]]
              (given-type-query db "Observation" clauses
                count := 1
                [0 :id] := "0")))

          (testing "with two patients"
            (let [clauses [["code" code]
                           ["subject" "Patient/0" "Patient/1"]
                           ["patient" "Patient/0" "Patient/1"]]]
              (given-type-query db "Observation" clauses
                count := 2
                [0 :id] := "0"
                [1 :id] := "2")))))))

  (testing "start-id works"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Patient :id "1"}]
        [:put {:fhir/type :fhir/Observation :id "3"
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "http://loinc.org"
                    :code #fhir/code "94564-2"}]}
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:put {:fhir/type :fhir/Observation :id "2"
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "http://loinc.org"
                    :code #fhir/code "8480-6"}]}
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:put {:fhir/type :fhir/Observation :id "1"
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "http://loinc.org"
                    :code #fhir/code "94564-2"}]}
               :subject #fhir/Reference{:reference #fhir/string "Patient/1"}}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "http://loinc.org"
                    :code #fhir/code "8480-6"}]}
               :subject #fhir/Reference{:reference #fhir/string "Patient/1"}}]]]

      (with-db [db node]
        (let [clauses [["patient" "0" "1"]
                       ["code" "http://loinc.org|94564-2" "http://loinc.org|8480-6"]]]
          (given-type-query db "Observation" clauses
            count := 4
            [0 :id] := "2"
            [1 :id] := "3"
            [2 :id] := "0"
            [3 :id] := "1")

          (testing "it is possible to start with the second observation"
            (given (pull-type-query db "Observation" clauses "3")
              count := 3
              [0 :id] := "3"
              [1 :id] := "0"
              [2 :id] := "1"))

          (testing "it is possible to start with the third observation"
            (given (pull-type-query db "Observation" clauses "0")
              count := 2
              [0 :id] := "0"
              [1 :id] := "1")))))))

(deftest type-query-procedure-code-subject-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]
      [:put {:fhir/type :fhir/Patient :id "1"}]
      [:put {:fhir/type :fhir/Group :id "0"}]
      [:put {:fhir/type :fhir/Group :id "1"}]
      [:put {:fhir/type :fhir/Procedure :id "0"
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:system #fhir/uri "http://snomed.info/sct"
                  :code #fhir/code "243141005"
                  :display #fhir/string "Mechanically assisted spontaneous ventilation (regime/therapy)"}]}
             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
      [:put {:fhir/type :fhir/Procedure :id "1"
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:system #fhir/uri "http://snomed.info/sct"
                  :code #fhir/code "243141005"
                  :display #fhir/string "Mechanically assisted spontaneous ventilation (regime/therapy)"}]}
             :subject #fhir/Reference{:reference #fhir/string "Patient/1"}}]
      [:put {:fhir/type :fhir/Procedure :id "2"
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:system #fhir/uri "http://snomed.info/sct"
                  :code #fhir/code "243141005"
                  :display #fhir/string "Mechanically assisted spontaneous ventilation (regime/therapy)"}]}
             :subject #fhir/Reference{:reference #fhir/string "Group/0"}}]
      [:put {:fhir/type :fhir/Procedure :id "3"
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:system #fhir/uri "http://snomed.info/sct"
                  :code #fhir/code "243141005"
                  :display #fhir/string "Mechanically assisted spontaneous ventilation (regime/therapy)"}]}
             :subject #fhir/Reference{:reference #fhir/string "Group/1"}}]]]

    (with-db [db node]
      (doseq [code ["http://snomed.info/sct|243141005" "243141005"]]
        (testing "as first clause"
          (testing "with one patient"
            (doseq [subject-clause [["subject" "Patient/0"]
                                    ["patient" "Patient/0"]
                                    ["patient" "0"]]]
              (let [clauses [subject-clause ["code" code]]]
                (given (pull-type-query db "Procedure" clauses)
                  count := 1
                  [0 :id] := "0")

                (testing "count query"
                  (is (= 1 (count-type-query db "Procedure" clauses)))))))

          (testing "with one group"
            (let [clauses [["subject" "Group/0"] ["code" code]]]
              (given (pull-type-query db "Procedure" clauses)
                count := 1
                [0 :id] := "2")

              (testing "count query"
                (is (= 1 (count-type-query db "Procedure" clauses))))))

          (testing "with two patients"
            (doseq [subject-clause [["subject" "Patient/0" "Patient/1"]
                                    ["patient" "Patient/0" "Patient/1"]
                                    ["patient" "Patient/0" "1"]
                                    ["patient" "0" "Patient/1"]
                                    ["patient" "0" "1"]]]
              (let [clauses [subject-clause ["code" code]]]
                (given (pull-type-query db "Procedure" clauses)
                  count := 2
                  [0 :id] := "0"
                  [1 :id] := "1")

                (testing "it is possible to start with the second Procedure"
                  (given (pull-type-query db "Procedure" clauses "1")
                    count := 1
                    [0 :id] := "1"))

                (testing "count query"
                  (is (= 2 (count-type-query db "Procedure" clauses)))))))

          (testing "with two groups"
            (let [clauses [["subject" "Group/0" "Group/1"] ["code" code]]]
              (given (pull-type-query db "Procedure" clauses)
                count := 2
                [0 :id] := "2"
                [1 :id] := "3")

              (testing "it is possible to start with the second Procedure"
                (given (pull-type-query db "Procedure" clauses "3")
                  count := 1
                  [0 :id] := "3"))

              (testing "count query"
                (is (= 2 (count-type-query db "Procedure" clauses)))))))

        (testing "as second clause"
          (testing "with one patient"
            (doseq [subject-clause [["subject" "Patient/0"]
                                    ["patient" "Patient/0"]
                                    ["patient" "0"]]]
              (let [clauses [["code" code] subject-clause]]
                (given (pull-type-query db "Procedure" clauses)
                  count := 1
                  [0 :id] := "0")

                (testing "count query"
                  (is (= 1 (count-type-query db "Procedure" clauses)))))))

          (testing "with one group"
            (let [clauses [["code" code] ["subject" "Group/0"]]]
              (given (pull-type-query db "Procedure" clauses)
                count := 1
                [0 :id] := "2")

              (testing "count query"
                (is (= 1 (count-type-query db "Procedure" clauses))))))

          (testing "with two patients"
            (doseq [subject-clause [["subject" "Patient/0" "Patient/1"]
                                    ["patient" "Patient/0" "Patient/1"]
                                    ["patient" "Patient/0" "1"]
                                    ["patient" "0" "Patient/1"]
                                    ["patient" "0" "1"]]]
              (let [clauses [["code" code] subject-clause]]
                (given (pull-type-query db "Procedure" clauses)
                  count := 2
                  [0 :id] := "0"
                  [1 :id] := "1")

                (testing "it is possible to start with the second Procedure"
                  (given (pull-type-query db "Procedure" clauses "1")
                    count := 1
                    [0 :id] := "1"))

                (testing "count query"
                  (is (= 2 (count-type-query db "Procedure" clauses)))))))

          (testing "with two groups"
            (let [clauses [["code" code] ["subject" "Group/0" "Group/1"]]]
              (given (pull-type-query db "Procedure" clauses)
                count := 2
                [0 :id] := "2"
                [1 :id] := "3")

              (testing "it is possible to start with the second Procedure"
                (given (pull-type-query db "Procedure" clauses "3")
                  count := 1
                  [0 :id] := "3"))

              (testing "count query"
                (is (= 2 (count-type-query db "Procedure" clauses)))))))

        (testing "with both subject and patient parameters"
          (testing "with one patient"
            (doseq [ref ["Patient/0" "0"]
                    clauses [[["code" code]
                              ["subject" "Patient/0"]
                              ["patient" ref]]
                             [["code" code]
                              ["patient" ref]
                              ["subject" "Patient/0"]]]]
              (given (pull-type-query db "Procedure" clauses)
                count := 1
                [0 :id] := "0")

              (testing "count query"
                (is (= 1 (count-type-query db "Procedure" clauses))))))

          (testing "with two patients"
            (let [clauses [["code" code]
                           ["subject" "Patient/0" "Patient/1"]
                           ["patient" "Patient/0" "Patient/1"]]]
              (given (pull-type-query db "Procedure" clauses)
                count := 2
                [0 :id] := "0"
                [1 :id] := "1")

              (testing "count query"
                (is (= 2 (count-type-query db "Procedure" clauses))))))))))

  (testing "procedure with non-resolving patient reference"
    (with-system-data [{:blaze.db/keys [node]} non-referential-integrity-config]
      [[[:put {:fhir/type :fhir/Procedure :id "0"
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "http://snomed.info/sct"
                    :code #fhir/code "243141005"}]}
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:put {:fhir/type :fhir/Procedure :id "1"
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "http://snomed.info/sct"
                    :code #fhir/code "243141005"}]}
               :subject #fhir/Reference{:reference #fhir/string "Patient/1"}}]]]

      (with-db [db node]
        (let [clauses [["code" "http://snomed.info/sct|243141005"]
                       ["patient" "Patient/0" "Patient/1"]]]
          (testing "patient-type query optimazation is used"
            (given (explain-type-query db "Procedure" clauses)
              :query-type := :compartment))

          (testing "all procedures are found"
            (given (pull-type-query db "Procedure" clauses)
              count := 2
              [0 :id] := "0"
              [1 :id] := "1"))

          (testing "it is possible to start with the second procedure"
            (given (pull-type-query db "Procedure" clauses "1")
              count := 1
              [0 :id] := "1")))

        (testing "_include of the non-existing patient returns nothing"
          (let [procedure (d/resource-handle db "Procedure" "0")]
            (is (coll/empty? (d/include db procedure "patient")))))))))

(deftest type-query-observation-date-subject-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]
      [:put {:fhir/type :fhir/Patient :id "1"}]
      [:put {:fhir/type :fhir/Observation :id "0"
             :effective #fhir/dateTime #system/date-time "1990-06-14T12:24:48Z"
             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
      [:put {:fhir/type :fhir/Observation :id "1"
             :effective #fhir/dateTime #system/date-time "1990-06-14T12:24:48Z"
             :subject #fhir/Reference{:reference #fhir/string "Patient/1"}}]]]

    (with-db [db node]
      (testing "as first clause"
        (testing "with one patient"
          (doseq [subject ["Patient/0" "0"]]
            (let [clauses [["subject" subject]
                           ["date" "1990-06-14T12:24:48Z"]]]
              (given (pull-type-query db "Observation" clauses)
                count := 1
                [0 :id] := "0")

              (testing "count query"
                (is (= 1 (count-type-query db "Observation" clauses)))))))

        (testing "with two patients"
          (doseq [subjects [["Patient/0" "Patient/1"] ["0" "1"]]]
            (let [clauses [(into ["subject"] subjects)
                           ["date" "1990-06-14T12:24:48Z"]]]
              (given (pull-type-query db "Observation" clauses)
                count := 2
                [0 :id] := "0"
                [1 :id] := "1")

              (testing "it is possible to start with the second observation"
                (given (pull-type-query db "Observation" clauses "1")
                  count := 1
                  [0 :id] := "1"))

              (testing "count query"
                (is (= 2 (count-type-query db "Observation" clauses))))))))

      (testing "as second clause"
        (testing "with one patient"
          (doseq [subject ["Patient/0" "0"]]
            (let [clauses [["date" "1990-06-14T12:24:48Z"]
                           ["subject" subject]]]
              (given (pull-type-query db "Observation" clauses)
                count := 1
                [0 :id] := "0")

              (testing "count query"
                (is (= 1 (count-type-query db "Observation" clauses)))))))

        (testing "with two patients"
          (doseq [subjects [["Patient/0" "Patient/1"] ["0" "1"]]]
            (let [clauses [["date" "1990-06-14T12:24:48Z"]
                           (into ["subject"] subjects)]]
              (given (pull-type-query db "Observation" clauses)
                count := 2
                [0 :id] := "0"
                [1 :id] := "1")

              (testing "count query"
                (is (= 2 (count-type-query db "Observation" clauses)))))))))))

(deftest type-query-list-test
  (testing "item"
    (testing "with no modifier"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]
          [:put {:fhir/type :fhir/Patient :id "1"}]]
         [[:put {:fhir/type :fhir/List
                 :id "id-150545"
                 :entry
                 [{:fhir/type :fhir.List/entry
                   :item
                   #fhir/Reference
                    {:reference #fhir/string "Patient/0"}}]}]
          [:put {:fhir/type :fhir/List
                 :id "id-143814"
                 :entry
                 [{:fhir/type :fhir.List/entry
                   :item
                   #fhir/Reference
                    {:reference #fhir/string "Patient/1"}}]}]]]

        (with-db [db node]
          (given-type-query db "List" [["item" "Patient/1"]]
            count := 1
            [0 :id] := "id-143814"))))

    (testing "with identifier modifier"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/List
                 :id "id-123058"
                 :entry
                 [{:fhir/type :fhir.List/entry
                   :item
                   #fhir/Reference
                    {:identifier
                     #fhir/Identifier
                      {:system #fhir/uri "system-122917"
                       :value #fhir/string "value-122931"}}}]}]
          [:put {:fhir/type :fhir/List
                 :id "id-143814"
                 :entry
                 [{:fhir/type :fhir.List/entry
                   :item
                   #fhir/Reference
                    {:identifier
                     #fhir/Identifier
                      {:system #fhir/uri "system-122917"
                       :value #fhir/string "value-143818"}}}]}]]]

        (with-db [db node]
          (let [clauses [["item:identifier" "system-122917|value-122931"]]]
            (given (pull-type-query db "List" clauses)
              count := 1
              [0 :id] := "id-123058"))))))

  (testing "code and item"
    (testing "with identifier modifier"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/List
                 :id "id-123058"
                 :code
                 #fhir/CodeableConcept
                  {:coding
                   [#fhir/Coding
                     {:system #fhir/uri "system-152812"
                      :code #fhir/code "code-152819"}]}
                 :entry
                 [{:fhir/type :fhir.List/entry
                   :item
                   #fhir/Reference
                    {:identifier
                     #fhir/Identifier
                      {:system #fhir/uri "system-122917"
                       :value #fhir/string "value-122931"}}}]}]
          [:put {:fhir/type :fhir/List
                 :id "id-143814"
                 :code
                 #fhir/CodeableConcept
                  {:coding
                   [#fhir/Coding
                     {:system #fhir/uri "system-152812"
                      :code #fhir/code "code-152819"}]}
                 :entry
                 [{:fhir/type :fhir.List/entry
                   :item
                   #fhir/Reference
                    {:identifier
                     #fhir/Identifier
                      {:system #fhir/uri "system-122917"
                       :value #fhir/string "value-143818"}}}]}]]]

        (with-db [db node]
          (let [clauses [["code" "system-152812|code-152819"]
                         ["item:identifier" "system-122917|value-143818"]]]
            (given (pull-type-query db "List" clauses)
              count := 1
              [0 :id] := "id-143814")))))))

(deftest type-query-reference-type-modifier-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put {:fhir/type :fhir/Practitioner :id "1"}]
      [:put {:fhir/type :fhir/Organization :id "1"}]
      [:put {:fhir/type :fhir/Patient :id "0"
             :generalPractitioner
             [#fhir/Reference{:reference #fhir/string "Practitioner/1"}]}]
      [:put {:fhir/type :fhir/Patient :id "1"
             :generalPractitioner
             [#fhir/Reference{:reference #fhir/string "Organization/1"}]}]
      [:put {:fhir/type :fhir/Patient :id "2"
             :generalPractitioner
             [#fhir/Reference{:reference #fhir/string "Organization/1"}
              #fhir/Reference{:reference #fhir/string "Practitioner/1"}]}]
      [:put {:fhir/type :fhir/Observation :id "0"
             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
             :performer
             [#fhir/Reference{:reference #fhir/string "Practitioner/1"}]}]
      [:put {:fhir/type :fhir/Observation :id "1"
             :subject #fhir/Reference{:reference #fhir/string "Patient/1"}}]
      [:put {:fhir/type :fhir/Observation :id "2"
             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
             :performer
             [#fhir/Reference{:reference #fhir/string "Organization/1"}]}]
      [:put {:fhir/type :fhir/Observation :id "3"
             :subject #fhir/Reference{:reference #fhir/string "Patient/2"}}]]]

    (with-db [db node]
      (testing "a bare id without modifier matches references of every type"
        (given-type-query db "Patient" [["general-practitioner" "1"]]
          count := 3
          [0 :id] := "0"
          [1 :id] := "1"
          [2 :id] := "2"))

      (testing "scan"
        (testing "a bare id matches only references of the type of the modifier"
          (given-type-query db "Patient" [["general-practitioner:Practitioner" "1"]]
            count := 2
            [0 :id] := "0"
            [1 :id] := "2")

          (given-type-query db "Patient" [["general-practitioner:Organization" "1"]]
            count := 2
            [0 :id] := "1"
            [1 :id] := "2"))

        (testing "paging with a start id"
          (is (= ["0" "2"] (check-start-ids db "Patient" [["general-practitioner:Practitioner" "1"]]))))

        (testing "a typed value of the type of the modifier"
          (given-type-query db "Patient" [["general-practitioner:Practitioner" "Practitioner/1"]]
            count := 2
            [0 :id] := "0"
            [1 :id] := "2"))

        (testing "a typed value of a type other than the type of the modifier"
          (given (pull-type-query db "Patient" [["general-practitioner:Practitioner" "Organization/1"]])
            ::anom/category := ::anom/incorrect
            ::anom/message := "Error in search parameter `general-practitioner:Practitioner`: The value `Organization/1` is neither an id nor a reference of the type `Practitioner` of the modifier.")))

      (testing "single target search param"
        (given-type-query db "Observation" [["patient:Patient" "0"]]
          count := 2
          [0 :id] := "0"
          [1 :id] := "2"))

      (testing "chained search param with type modifier at its last segment"
        (given-type-query db "Observation" [["subject:Patient.general-practitioner:Practitioner" "1"]]
          count := 3
          [0 :id] := "0"
          [1 :id] := "2"
          [2 :id] := "3")

        (given-type-query db "Observation" [["subject:Patient.general-practitioner:Organization" "1"]]
          count := 2
          [0 :id] := "1"
          [1 :id] := "3")

        (testing "paging with a start id"
          (is (= ["0" "2" "3"] (check-start-ids db "Observation" [["subject:Patient.general-practitioner:Practitioner" "1"]])))
          (is (= ["1" "3"] (check-start-ids db "Observation" [["subject:Patient.general-practitioner:Organization" "1"]]))))

        (testing "a typed value of a type other than the type of the modifier"
          (given (pull-type-query db "Observation" [["subject:Patient.general-practitioner:Practitioner" "Organization/1"]])
            ::anom/category := ::anom/incorrect
            ::anom/message := "Error in search parameter `subject:Patient.general-practitioner:Practitioner`: The value `Organization/1` is neither an id nor a reference of the type `Practitioner` of the modifier.")))

      (testing "compartment query"
        (given (pull-compartment-query db "Patient" "0" "Observation" [["performer:Practitioner" "1"]])
          count := 1
          [0 :id] := "0")

        (given (pull-compartment-query db "Patient" "0" "Observation" [["performer:Organization" "1"]])
          count := 1
          [0 :id] := "2")))))

(defn- patient-with-general-practitioner [id reference]
  [:put {:fhir/type :fhir/Patient :id id
         :generalPractitioner [(type/reference {:reference (type/string reference)})]}])

(deftest type-query-reference-type-modifier-match-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [(into
      [[:put {:fhir/type :fhir/Practitioner :id "1"}]
       [:put {:fhir/type :fhir/Organization :id "1"}]
       (patient-with-general-practitioner "o" "Organization/1")]
      (map #(patient-with-general-practitioner (format "%02d" %) "Practitioner/1"))
      (range 20))]

    (testing "the type modifier clause is matched, because its 20 references to Practitioner/1 make its scan large compared to the scan of two ids"
      (with-db [db node]
        (let [clauses [["_id" "01" "02"] ["general-practitioner:Practitioner" "1"]]]
          (given-type-query db "Patient" clauses
            count := 2
            [0 :id] := "01"
            [1 :id] := "02")

          (given (explain-type-query db "Patient" clauses)
            [:scan-clauses count] := 1
            [:scan-clauses 0 :code] := "_id"
            [:seek-clauses count] := 1
            [:seek-clauses 0 :code] := "general-practitioner")

          (testing "paging with a start id"
            (is (= ["01" "02"] (check-start-ids db "Patient" clauses)))))

        (testing "a reference of another type doesn't match"
          (let [clauses [["_id" "01" "o"] ["general-practitioner:Practitioner" "1"]]]
            (given-type-query db "Patient" clauses
              count := 1
              [0 :id] := "01")

            (given (explain-type-query db "Patient" clauses)
              [:seek-clauses 0 :code] := "general-practitioner")))))))

(deftest type-query-encounter-test
  (testing "duplicates are removed"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Encounter :id "0"
               :diagnosis
               [{:fhir/type :fhir.Encounter/diagnosis
                 :condition #fhir/Reference{:reference #fhir/string "Condition/0"}}
                {:fhir/type :fhir.Encounter/diagnosis
                 :condition #fhir/Reference{:reference #fhir/string "Condition/1"}}]}]
        [:put {:fhir/type :fhir/Encounter :id "1"
               :diagnosis
               [{:fhir/type :fhir.Encounter/diagnosis
                 :condition #fhir/Reference{:reference #fhir/string "Condition/1"}}
                {:fhir/type :fhir.Encounter/diagnosis
                 :condition #fhir/Reference{:reference #fhir/string "Condition/2"}}]}]
        [:put {:fhir/type :fhir/Condition :id "0"}]
        [:put {:fhir/type :fhir/Condition :id "1"}]
        [:put {:fhir/type :fhir/Condition :id "2"}]]]

      (with-db [db node]
        (testing "on pulling all resource handles"
          (given-type-query db "Encounter" [["diagnosis" "Condition/0" "Condition/1" "Condition/2"]]
            count := 2
            [0 :id] := "0"
            [1 :id] := "1"))

        (testing "on pulling the second page"
          (given (pull-type-query db "Encounter" [["diagnosis" "Condition/0" "Condition/1" "Condition/2"]] "1")
            count := 1
            [0 :id] := "1")))))

  (testing "Encounter.length (Duration)"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Encounter :id "0"
               :length #fhir/Duration{:value #fhir/decimal 1M :code #fhir/code"s"}}]
        [:put {:fhir/type :fhir/Encounter :id "1"
               :length #fhir/Duration{:value #fhir/decimal 2M :code #fhir/code"s"}}]
        [:put {:fhir/type :fhir/Encounter :id "2"
               :length #fhir/Duration{:value #fhir/decimal 1M :code #fhir/code"s"}}]]]

      (with-db [db node]
        (let [clauses [["length" "1|s"]]]
          (testing "on pulling all resource handles"
            (given-type-query db "Encounter" clauses
              count := 2
              [0 :id] := "0"
              [1 :id] := "2"))

          (testing "it is possible to start with the second observation"
            (given (pull-type-query db "Encounter" clauses "2")
              count := 1
              [0 :id] := "2"))))))

  (testing "subject with changed encounter"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Patient :id "1"}]
        [:put {:fhir/type :fhir/Patient :id "2"}]
        [:put {:fhir/type :fhir/Patient :id "3"}]
        [:put {:fhir/type :fhir/Encounter :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:put {:fhir/type :fhir/Encounter :id "1"
               :subject #fhir/Reference{:reference #fhir/string "Patient/1"}}]
        [:put {:fhir/type :fhir/Encounter :id "2"
               :subject #fhir/Reference{:reference #fhir/string "Patient/2"}}]
        [:put {:fhir/type :fhir/Encounter :id "3"
               :subject #fhir/Reference{:reference #fhir/string "Patient/3"}}]]
       ;; The patient is removed to exclude the Encounter 2 from the result
       [[:put {:fhir/type :fhir/Encounter :id "2"}]]]

      (with-db [db node]
        (let [clauses [["subject" "Patient/0" "Patient/1" "Patient/2" "Patient/3"]]]
          (given-type-query db "Encounter" clauses
            count := 3
            [0 :id] := "0"
            [1 :id] := "1"
            [2 :id] := "3")

          (given (explain-type-query db "Encounter" clauses)
            :query-type := :type
            :scan-type := :ordered
            [:scan-clauses count] := 1
            [:scan-clauses 0 :code] := "subject"
            [:scan-clauses 0 :values] := ["Patient/0" "Patient/1" "Patient/2" "Patient/3"]
            :seek-clauses :? empty?)

          (is (= (d/query-clauses (d/compile-type-query node "Encounter" clauses))
                 [["subject" "Patient/0" "Patient/1" "Patient/2" "Patient/3"]]))

          (testing "it is possible to start with the second observation"
            (given (pull-type-query db "Encounter" clauses "1")
              count := 2
              [0 :id] := "1"
              [1 :id] := "3"))

          (testing "using a start ID of an Encounter not part of the result works"
            (given (pull-type-query db "Encounter" clauses "2")
              count := 1
              [0 :id] := "3"))))))

  (testing "subject and date with changed encounter"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Patient :id "1"}]
        [:put {:fhir/type :fhir/Patient :id "2"}]
        [:put {:fhir/type :fhir/Patient :id "3"}]
        [:put {:fhir/type :fhir/Patient :id "4"}]
        [:put {:fhir/type :fhir/Encounter :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
               :period #fhir/Period{:start #fhir/dateTime #system/date-time "2020-01-01"
                                    :end #fhir/dateTime #system/date-time "2020-01-01"}}]
        [:put {:fhir/type :fhir/Encounter :id "1"
               :subject #fhir/Reference{:reference #fhir/string "Patient/1"}
               :period #fhir/Period{:start #fhir/dateTime #system/date-time "2020-02-01"
                                    :end #fhir/dateTime #system/date-time "2020-02-01"}}]
        [:put {:fhir/type :fhir/Encounter :id "2"
               :subject #fhir/Reference{:reference #fhir/string "Patient/2"}
               :period #fhir/Period{:start #fhir/dateTime #system/date-time "2020-03-01"
                                    :end #fhir/dateTime #system/date-time "2020-03-01"}}]
        [:put {:fhir/type :fhir/Encounter :id "3"
               :subject #fhir/Reference{:reference #fhir/string "Patient/3"}
               :period #fhir/Period{:start #fhir/dateTime #system/date-time "2020-04-01"
                                    :end #fhir/dateTime #system/date-time "2020-04-01"}}]
        [:put {:fhir/type :fhir/Encounter :id "4"
               :subject #fhir/Reference{:reference #fhir/string "Patient/4"}
               :period #fhir/Period{:start #fhir/dateTime #system/date-time "2020-05-01"
                                    :end #fhir/dateTime #system/date-time "2020-05-01"}}]]
       ;; The patient is removed to exclude the Encounter 2 from the result
       [[:put {:fhir/type :fhir/Encounter :id "2"
               :period #fhir/Period{:start #fhir/dateTime #system/date-time "2020-03-01"
                                    :end #fhir/dateTime #system/date-time "2020-03-01"}}]]]

      (with-db [db node]
        (let [clauses [["subject" "Patient/0" "Patient/1" "Patient/2" "Patient/3"
                        "Patient/4"]
                       ["date" "ge2020-01-01"]
                       ["date" "le2020-04-01"]]]
          (given-type-query db "Encounter" clauses
            count := 3
            [0 :id] := "0"
            [1 :id] := "1"
            [2 :id] := "3")

          (given (explain-type-query db "Encounter" clauses)
            :query-type := :type
            :scan-type := :ordered
            [:scan-clauses count] := 1
            [:scan-clauses 0 :code] := "subject"
            [:scan-clauses 0 :values] := ["Patient/0" "Patient/1" "Patient/2" "Patient/3" "Patient/4"]
            [:seek-clauses count] := 2
            [:seek-clauses 0 :code] := "date"
            [:seek-clauses 0 :values] := ["ge2020-01-01"]
            [:seek-clauses 1 :code] := "date"
            [:seek-clauses 1 :values] := ["le2020-04-01"])

          (is (= (d/query-clauses (d/compile-type-query node "Encounter" clauses))
                 [["subject" "Patient/0" "Patient/1" "Patient/2" "Patient/3" "Patient/4"]
                  ["date" "ge2020-01-01"]
                  ["date" "le2020-04-01"]]))

          (testing "it is possible to start with the second observation"
            (given (pull-type-query db "Encounter" clauses "1")
              count := 2
              [0 :id] := "1"
              [1 :id] := "3"))

          (testing "using a start ID of an Encounter not part of the result works"
            (given (pull-type-query db "Encounter" clauses "2")
              count := 1
              [0 :id] := "3"))))))

  (testing "subject, class and date"
    (testing "with changed encounter"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]
          [:put {:fhir/type :fhir/Patient :id "1"}]
          [:put {:fhir/type :fhir/Patient :id "2"}]
          [:put {:fhir/type :fhir/Patient :id "3"}]
          [:put {:fhir/type :fhir/Patient :id "4"}]
          [:put {:fhir/type :fhir/Encounter :id "0"
                 :class #fhir/Coding
                         {:system #fhir/uri "http://terminology.hl7.org/CodeSystem/v3-ActCode"
                          :code #fhir/code "IMP"}
                 :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
                 :period #fhir/Period{:start #fhir/dateTime #system/date-time "2020-01-01"
                                      :end #fhir/dateTime #system/date-time "2020-01-01"}}]
          [:put {:fhir/type :fhir/Encounter :id "1"
                 :class #fhir/Coding
                         {:system #fhir/uri "http://terminology.hl7.org/CodeSystem/v3-ActCode"
                          :code #fhir/code "IMP"}
                 :subject #fhir/Reference{:reference #fhir/string "Patient/1"}
                 :period #fhir/Period{:start #fhir/dateTime #system/date-time "2020-02-01"
                                      :end #fhir/dateTime #system/date-time "2020-02-01"}}]
          [:put {:fhir/type :fhir/Encounter :id "2"
                 :class #fhir/Coding
                         {:system #fhir/uri "http://terminology.hl7.org/CodeSystem/v3-ActCode"
                          :code #fhir/code "IMP"}
                 :subject #fhir/Reference{:reference #fhir/string "Patient/2"}
                 :period #fhir/Period{:start #fhir/dateTime #system/date-time "2020-03-01"
                                      :end #fhir/dateTime #system/date-time "2020-03-01"}}]
          [:put {:fhir/type :fhir/Encounter :id "3"
                 :class #fhir/Coding
                         {:system #fhir/uri "http://terminology.hl7.org/CodeSystem/v3-ActCode"
                          :code #fhir/code "IMP"}
                 :subject #fhir/Reference{:reference #fhir/string "Patient/3"}
                 :period #fhir/Period{:start #fhir/dateTime #system/date-time "2020-04-01"
                                      :end #fhir/dateTime #system/date-time "2020-04-01"}}]
          [:put {:fhir/type :fhir/Encounter :id "4"
                 :class #fhir/Coding
                         {:system #fhir/uri "http://terminology.hl7.org/CodeSystem/v3-ActCode"
                          :code #fhir/code "IMP"}
                 :subject #fhir/Reference{:reference #fhir/string "Patient/4"}
                 :period #fhir/Period{:start #fhir/dateTime #system/date-time "2020-05-01"
                                      :end #fhir/dateTime #system/date-time "2020-05-01"}}]]
         ;; The patient is removed to exclude the Encounter 2 from the result
         [[:put {:fhir/type :fhir/Encounter :id "2"
                 :class #fhir/Coding
                         {:system #fhir/uri "http://terminology.hl7.org/CodeSystem/v3-ActCode"
                          :code #fhir/code "IMP"}
                 :period #fhir/Period{:start #fhir/dateTime #system/date-time "2020-03-01"
                                      :end #fhir/dateTime #system/date-time "2020-03-01"}}]]]

        (with-db [db node]
          (let [clauses [["subject" "Patient/0" "Patient/1" "Patient/2" "Patient/3"
                          "Patient/4"]
                         ["class" "http://terminology.hl7.org/CodeSystem/v3-ActCode|IMP"]
                         ["date" "ge2020-01-01"]
                         ["date" "le2020-04-01"]]]
            (given-type-query db "Encounter" clauses
              count := 3
              [0 :id] := "0"
              [1 :id] := "1"
              [2 :id] := "3")

            (given (explain-type-query db "Encounter" clauses)
              :query-type := :compartment
              :scan-type := :ordered
              [:scan-clauses count] := 1
              [:scan-clauses 0 :code] := "class"
              [:scan-clauses 0 :values] := ["http://terminology.hl7.org/CodeSystem/v3-ActCode|IMP"]
              [:seek-clauses count] := 2
              [:seek-clauses 0 :code] := "date"
              [:seek-clauses 0 :values] := ["ge2020-01-01"]
              [:seek-clauses 1 :code] := "date"
              [:seek-clauses 1 :values] := ["le2020-04-01"])

            (is (= (d/query-clauses (d/compile-type-query node "Encounter" clauses))
                   [["subject" "Patient/0" "Patient/1" "Patient/2" "Patient/3" "Patient/4"]
                    ["class" "http://terminology.hl7.org/CodeSystem/v3-ActCode|IMP"]
                    ["date" "ge2020-01-01"]
                    ["date" "le2020-04-01"]]))

            (testing "it is possible to start with the second observation"
              (given (pull-type-query db "Encounter" clauses "1")
                count := 2
                [0 :id] := "1"
                [1 :id] := "3"))

            (testing "using a start ID of an Encounter not part of the result causes an error"
              (given (pull-type-query db "Encounter" clauses "2")
                ::anom/category := ::anom/fault
                ::anom/message := "Patient resource handle referenced from `Encounter/2` not found in database with t=2 and since-t=0."))

            (testing "using a start ID of a non-existing Encounter causes an error"
              (given (pull-type-query db "Encounter" clauses "5")
                ::anom/category := ::anom/fault
                ::anom/message := "Resource handle `Encounter/5` not found in database with t=2 and since-t=0."))))))

    (testing "with deleted encounter"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]
          [:put {:fhir/type :fhir/Patient :id "1"}]
          [:put {:fhir/type :fhir/Patient :id "2"}]
          [:put {:fhir/type :fhir/Patient :id "3"}]
          [:put {:fhir/type :fhir/Patient :id "4"}]
          [:put {:fhir/type :fhir/Encounter :id "0"
                 :class #fhir/Coding
                         {:system #fhir/uri "http://terminology.hl7.org/CodeSystem/v3-ActCode"
                          :code #fhir/code "IMP"}
                 :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
                 :period #fhir/Period{:start #fhir/dateTime #system/date-time "2020-01-01"
                                      :end #fhir/dateTime #system/date-time "2020-01-01"}}]
          [:put {:fhir/type :fhir/Encounter :id "1"
                 :class #fhir/Coding
                         {:system #fhir/uri "http://terminology.hl7.org/CodeSystem/v3-ActCode"
                          :code #fhir/code "IMP"}
                 :subject #fhir/Reference{:reference #fhir/string "Patient/1"}
                 :period #fhir/Period{:start #fhir/dateTime #system/date-time "2020-02-01"
                                      :end #fhir/dateTime #system/date-time "2020-02-01"}}]
          [:put {:fhir/type :fhir/Encounter :id "2"
                 :class #fhir/Coding
                         {:system #fhir/uri "http://terminology.hl7.org/CodeSystem/v3-ActCode"
                          :code #fhir/code "IMP"}
                 :subject #fhir/Reference{:reference #fhir/string "Patient/2"}
                 :period #fhir/Period{:start #fhir/dateTime #system/date-time "2020-03-01"
                                      :end #fhir/dateTime #system/date-time "2020-03-01"}}]
          [:put {:fhir/type :fhir/Encounter :id "3"
                 :class #fhir/Coding
                         {:system #fhir/uri "http://terminology.hl7.org/CodeSystem/v3-ActCode"
                          :code #fhir/code "IMP"}
                 :subject #fhir/Reference{:reference #fhir/string "Patient/3"}
                 :period #fhir/Period{:start #fhir/dateTime #system/date-time "2020-04-01"
                                      :end #fhir/dateTime #system/date-time "2020-04-01"}}]
          [:put {:fhir/type :fhir/Encounter :id "4"
                 :class #fhir/Coding
                         {:system #fhir/uri "http://terminology.hl7.org/CodeSystem/v3-ActCode"
                          :code #fhir/code "IMP"}
                 :subject #fhir/Reference{:reference #fhir/string "Patient/4"}
                 :period #fhir/Period{:start #fhir/dateTime #system/date-time "2020-05-01"
                                      :end #fhir/dateTime #system/date-time "2020-05-01"}}]]
         [[:delete "Encounter" "2"]]]

        (with-db [db node]
          (let [clauses [["subject" "Patient/0" "Patient/1" "Patient/2" "Patient/3"
                          "Patient/4"]
                         ["class" "http://terminology.hl7.org/CodeSystem/v3-ActCode|IMP"]
                         ["date" "ge2020-01-01"]
                         ["date" "le2020-04-01"]]]
            (given-type-query db "Encounter" clauses
              count := 3
              [0 :id] := "0"
              [1 :id] := "1"
              [2 :id] := "3")

            (given (explain-type-query db "Encounter" clauses)
              :query-type := :compartment
              :scan-type := :ordered
              [:scan-clauses count] := 1
              [:scan-clauses 0 :code] := "class"
              [:scan-clauses 0 :values] := ["http://terminology.hl7.org/CodeSystem/v3-ActCode|IMP"]
              [:seek-clauses count] := 2
              [:seek-clauses 0 :code] := "date"
              [:seek-clauses 0 :values] := ["ge2020-01-01"]
              [:seek-clauses 1 :code] := "date"
              [:seek-clauses 1 :values] := ["le2020-04-01"])

            (is (= (d/query-clauses (d/compile-type-query node "Encounter" clauses))
                   [["subject" "Patient/0" "Patient/1" "Patient/2" "Patient/3" "Patient/4"]
                    ["class" "http://terminology.hl7.org/CodeSystem/v3-ActCode|IMP"]
                    ["date" "ge2020-01-01"]
                    ["date" "le2020-04-01"]]))

            (testing "it is possible to start with the second observation"
              (given (pull-type-query db "Encounter" clauses "1")
                count := 2
                [0 :id] := "1"
                [1 :id] := "3"))

            (testing "using a start ID of a non-existing Encounter causes an error"
              (given (pull-type-query db "Encounter" clauses "2")
                ::anom/category := ::anom/fault
                ::anom/message := "Resource handle `Encounter/2` not found in database with t=2 and since-t=0."))))))))

(deftest type-query-multiple-clauses-test
  (testing "with two token search params"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Observation :id "0"
               :status #fhir/code "final"
               :code #fhir/CodeableConcept
                      {:coding
                       [#fhir/Coding
                         {:system #fhir/uri "http://loinc.org"
                          :code #fhir/code "94564-2"}]}}]
        [:put {:fhir/type :fhir/Observation :id "1"
               :status #fhir/code "preliminary"
               :code #fhir/CodeableConcept
                      {:coding
                       [#fhir/Coding
                         {:system #fhir/uri "http://loinc.org"
                          :code #fhir/code "94564-2"}]}}]
        [:put {:fhir/type :fhir/Observation :id "2"
               :status #fhir/code "final"
               :code #fhir/CodeableConcept
                      {:coding
                       [#fhir/Coding
                         {:system #fhir/uri "http://loinc.org"
                          :code #fhir/code "8462-4"}]}}]
        [:put {:fhir/type :fhir/Observation :id "3"
               :status #fhir/code "preliminary"
               :code #fhir/CodeableConcept
                      {:coding
                       [#fhir/Coding
                         {:system #fhir/uri "http://loinc.org"
                          :code #fhir/code "8462-4"}]}}]]]

      (with-db [db node]
        (let [clauses [["status" "final"] ["code" "94564-2"]]]
          (given-type-query db "Observation" clauses
            count := 1
            [0 :id] := "0")

          (given (explain-type-query db "Observation" clauses)
            :scan-type := :ordered
            [:scan-clauses count] := 2
            [:scan-clauses 0 :code] := "status"
            [:scan-clauses 1 :code] := "code"))

        (given-type-query db "Observation" [["status" "preliminary"] ["code" "94564-2"]]
          count := 1
          [0 :id] := "1")

        (given-type-query db "Observation" [["status" "final"] ["code" "8462-4"]]
          count := 1
          [0 :id] := "2")

        (given-type-query db "Observation" [["status" "preliminary"] ["code" "8462-4"]]
          count := 1
          [0 :id] := "3")

        (testing "first clause with multiple values"
          (given-type-query db "Observation" [["status" "final" "preliminary"] ["code" "94564-2"]]
            count := 2
            [0 :id] := "0"
            [1 :id] := "1")

          (testing "it is possible to start with the second observation"
            (given (pull-type-query db "Observation" [["status" "final" "preliminary"] ["code" "94564-2"]] "1")
              count := 1
              [0 :id] := "1")))

        (given-type-query db "Observation" [["status" "final"] ["code" "94564-2" "8462-4"]]
          count := 2
          [0 :id] := "0"
          [1 :id] := "2")

        (given-type-query db "Observation" [["status" "final" "preliminary"] ["code" "94564-2" "8462-4"]]
          count := 4
          [0 :id] := "0"
          [1 :id] := "1"
          [2 :id] := "2"
          [3 :id] := "3"))))

  (testing "with one token and one date search param"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Observation :id "0"
               :status #fhir/code "final"
               :effective #fhir/dateTime #system/date-time "2025"}]
        [:put {:fhir/type :fhir/Observation :id "1"
               :status #fhir/code "preliminary"
               :effective #fhir/dateTime #system/date-time "2025"}]
        [:put {:fhir/type :fhir/Observation :id "2"
               :status #fhir/code "final"
               :effective #fhir/dateTime #system/date-time "2026"}]
        [:put {:fhir/type :fhir/Observation :id "3"
               :status #fhir/code "preliminary"
               :effective #fhir/dateTime #system/date-time "2026"}]]]

      (with-db [db node]
        (let [clauses [["status" "final"] ["date" "2025"]]]
          (given-type-query db "Observation" clauses
            count := 1
            [0 :id] := "0")

          (given (explain-type-query db "Observation" clauses)
            :scan-type := :ordered
            [:scan-clauses count] := 1
            [:scan-clauses 0 :code] := "status"
            [:seek-clauses count] := 1
            [:seek-clauses 0 :code] := "date"))

        (given-type-query db "Observation" [["status" "preliminary"] ["date" "2025"]]
          count := 1
          [0 :id] := "1")

        (given-type-query db "Observation" [["status" "final"] ["date" "2026"]]
          count := 1
          [0 :id] := "2")

        (given-type-query db "Observation" [["status" "preliminary"] ["date" "2026"]]
          count := 1
          [0 :id] := "3")

        (given-type-query db "Observation" [["status" "final" "preliminary"] ["date" "2025"]]
          count := 2
          [0 :id] := "0"
          [1 :id] := "1")

        (given-type-query db "Observation" [["status" "final"] ["date" "2025" "2026"]]
          count := 2
          [0 :id] := "0"
          [1 :id] := "2")

        (given-type-query db "Observation" [["status" "final" "preliminary"] ["date" "2025" "2026"]]
          count := 4
          [0 :id] := "0"
          [1 :id] := "1"
          [2 :id] := "2"
          [3 :id] := "3")))))

(deftest type-query-disjunction-test
  (testing "with two token search params"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Observation :id "0"
               :status #fhir/code "final"
               :code #fhir/CodeableConcept
                      {:coding
                       [#fhir/Coding
                         {:system #fhir/uri "http://loinc.org"
                          :code #fhir/code "94564-2"}]}}]
        [:put {:fhir/type :fhir/Observation :id "1"
               :status #fhir/code "preliminary"
               :code #fhir/CodeableConcept
                      {:coding
                       [#fhir/Coding
                         {:system #fhir/uri "http://loinc.org"
                          :code #fhir/code "94564-2"}]}}]
        [:put {:fhir/type :fhir/Observation :id "2"
               :status #fhir/code "final"
               :code #fhir/CodeableConcept
                      {:coding
                       [#fhir/Coding
                         {:system #fhir/uri "http://loinc.org"
                          :code #fhir/code "8462-4"}]}}]
        [:put {:fhir/type :fhir/Observation :id "3"
               :status #fhir/code "preliminary"
               :code #fhir/CodeableConcept
                      {:coding
                       [#fhir/Coding
                         {:system #fhir/uri "http://loinc.org"
                          :code #fhir/code "8462-4"}]}}]]]

      (with-db [db node]
        (let [clauses [[["status" "final"] ["code" "94564-2"]]]]
          (given-type-query db "Observation" clauses
            count := 3
            [0 :id] := "0"
            [1 :id] := "1"
            [2 :id] := "2")

          (given (explain-type-query db "Observation" clauses)
            :scan-type := :ordered
            [:scan-clauses count] := 2
            [:scan-clauses 0 :code] := "status"
            [:scan-clauses 1 :code] := "code"
            :seek-clauses :? empty?)

          (testing "it is possible to start with the second observation"
            (given (pull-type-query db "Observation" clauses "1")
              count := 2
              [0 :id] := "1"
              [1 :id] := "2")))

        (let [clauses [[["code" "94564-2"] ["status" "final"]]]]
          (given-type-query db "Observation" clauses
            count := 3
            [0 :id] := "0"
            [1 :id] := "1"
            [2 :id] := "2")

          (given (explain-type-query db "Observation" clauses)
            :scan-type := :ordered
            [:scan-clauses count] := 2
            [:scan-clauses 0 :code] := "code"
            [:scan-clauses 1 :code] := "status"
            :seek-clauses :? empty?)

          (testing "it is possible to start with the second observation"
            (given (pull-type-query db "Observation" clauses "1")
              count := 2
              [0 :id] := "1"
              [1 :id] := "2")))))

    (testing "with additional, single date search param"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/Observation :id "0"
                 :status #fhir/code "final"
                 :code #fhir/CodeableConcept
                        {:coding
                         [#fhir/Coding
                           {:system #fhir/uri "http://loinc.org"
                            :code #fhir/code "94564-2"}]}
                 :effective #fhir/dateTime #system/date-time "2025"}]
          [:put {:fhir/type :fhir/Observation :id "1"
                 :status #fhir/code "preliminary"
                 :code #fhir/CodeableConcept
                        {:coding
                         [#fhir/Coding
                           {:system #fhir/uri "http://loinc.org"
                            :code #fhir/code "94564-2"}]}
                 :effective #fhir/dateTime #system/date-time "2025"}]
          [:put {:fhir/type :fhir/Observation :id "2"
                 :status #fhir/code "final"
                 :code #fhir/CodeableConcept
                        {:coding
                         [#fhir/Coding
                           {:system #fhir/uri "http://loinc.org"
                            :code #fhir/code "8462-4"}]}
                 :effective #fhir/dateTime #system/date-time "2025"}]
          [:put {:fhir/type :fhir/Observation :id "3"
                 :status #fhir/code "preliminary"
                 :code #fhir/CodeableConcept
                        {:coding
                         [#fhir/Coding
                           {:system #fhir/uri "http://loinc.org"
                            :code #fhir/code "8462-4"}]}
                 :effective #fhir/dateTime #system/date-time "2025"}]
          [:put {:fhir/type :fhir/Observation :id "4"
                 :status #fhir/code "final"
                 :effective #fhir/dateTime #system/date-time "2026"}]]]

        (with-db [db node]
          (doseq [clauses [[[["status" "final"] ["code" "94564-2"]] ["date" "2025"]]
                           [["date" "2025"] [["status" "final"] ["code" "94564-2"]]]]]
            (given-type-query db "Observation" clauses
              count := 3
              [0 :id] := "0"
              [1 :id] := "1"
              [2 :id] := "2")

            (given (explain-type-query db "Observation" clauses)
              :scan-type := :ordered
              [:scan-clauses count] := 2
              [:scan-clauses 0 :code] := "status"
              [:scan-clauses 1 :code] := "code"
              [:seek-clauses count] := 1
              [:seek-clauses 0 :code] := "date")

            (testing "it is possible to start with the second observation"
              (given (pull-type-query db "Observation" clauses "1")
                count := 2
                [0 :id] := "1"
                [1 :id] := "2")))))))

  (testing "with one token and one date search param"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Observation :id "0"
               :status #fhir/code "final"
               :effective #fhir/dateTime #system/date-time "2025"}]
        [:put {:fhir/type :fhir/Observation :id "1"
               :status #fhir/code "preliminary"
               :effective #fhir/dateTime #system/date-time "2025"}]
        [:put {:fhir/type :fhir/Observation :id "2"
               :status #fhir/code "final"
               :effective #fhir/dateTime #system/date-time "2026"}]
        [:put {:fhir/type :fhir/Observation :id "3"
               :status #fhir/code "preliminary"
               :effective #fhir/dateTime #system/date-time "2026"}]]]

      (with-db [db node]
        (doseq [[clauses codes] [[[[["status" "final"] ["date" "2025"]]] "`status` and `date`"]
                                 [[[["date" "2025"] ["status" "final"]]] "`date` and `status`"]]]
          (let [msg (format "Unsupported disjunction of the search params %s without another clause to scan." codes)]
            (testing "type-query"
              (given (d/type-query db "Observation" clauses)
                ::anom/category := ::anom/unsupported
                ::anom/message := msg)

              (testing "with start id"
                (given (d/type-query db "Observation" clauses "1")
                  ::anom/category := ::anom/unsupported
                  ::anom/message := msg)))

            (testing "count-query"
              (given-failed-future (d/count-query db (d/compile-type-query db "Observation" clauses))
                ::anom/category := ::anom/unsupported
                ::anom/message := msg))

            (testing "explain-query"
              (given (explain-type-query db "Observation" clauses)
                ::anom/category := ::anom/unsupported
                ::anom/message := msg))))))

    (testing "with additional, single string search param"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/Observation :id "0"
                 :status #fhir/code "final"
                 :effective #fhir/dateTime #system/date-time "2025"
                 :value #fhir/string "foo"}]
          [:put {:fhir/type :fhir/Observation :id "1"
                 :status #fhir/code "preliminary"
                 :effective #fhir/dateTime #system/date-time "2025"
                 :value #fhir/string "foo"}]
          [:put {:fhir/type :fhir/Observation :id "2"
                 :status #fhir/code "final"
                 :effective #fhir/dateTime #system/date-time "2026"
                 :value #fhir/string "foo"}]
          [:put {:fhir/type :fhir/Observation :id "3"
                 :status #fhir/code "preliminary"
                 :effective #fhir/dateTime #system/date-time "2026"
                 :value #fhir/string "foo"}]
          [:put {:fhir/type :fhir/Observation :id "4"
                 :status #fhir/code "final"
                 :value #fhir/string "bar"}]]]

        (with-db [db node]
          (doseq [clauses [[[["status" "final"] ["date" "2025"]] ["value-string" "foo"]]
                           [["value-string" "foo"] [["status" "final"] ["date" "2025"]]]]]
            (given-type-query db "Observation" clauses
              count := 3
              [0 :id] := "0"
              [1 :id] := "1"
              [2 :id] := "2")

            (given (explain-type-query db "Observation" clauses)
              :scan-type := :unordered
              [:scan-clauses count] := 1
              [:scan-clauses 0 :code] := "value-string"
              [:seek-clauses count] := 2
              [:seek-clauses 0 :code] := "status"
              [:seek-clauses 1 :code] := "date")

            (testing "starting at a result returns the remaining results"
              (is (= ["0" "1" "2"] (check-start-ids db "Observation" clauses))))))))

    (testing "with additional, single token search param"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/Observation :id "0"
                 :status #fhir/code "final"
                 :code #fhir/CodeableConcept
                        {:coding
                         [#fhir/Coding
                           {:system #fhir/uri "http://loinc.org"
                            :code #fhir/code "94564-2"}]}
                 :effective #fhir/dateTime #system/date-time "2025"}]
          [:put {:fhir/type :fhir/Observation :id "1"
                 :status #fhir/code "preliminary"
                 :code #fhir/CodeableConcept
                        {:coding
                         [#fhir/Coding
                           {:system #fhir/uri "http://loinc.org"
                            :code #fhir/code "94564-2"}]}
                 :effective #fhir/dateTime #system/date-time "2025"}]
          [:put {:fhir/type :fhir/Observation :id "2"
                 :status #fhir/code "final"
                 :code #fhir/CodeableConcept
                        {:coding
                         [#fhir/Coding
                           {:system #fhir/uri "http://loinc.org"
                            :code #fhir/code "94564-2"}]}
                 :effective #fhir/dateTime #system/date-time "2026"}]
          [:put {:fhir/type :fhir/Observation :id "3"
                 :status #fhir/code "preliminary"
                 :code #fhir/CodeableConcept
                        {:coding
                         [#fhir/Coding
                           {:system #fhir/uri "http://loinc.org"
                            :code #fhir/code "94564-2"}]}
                 :effective #fhir/dateTime #system/date-time "2026"}]
          [:put {:fhir/type :fhir/Observation :id "4"
                 :status #fhir/code "final"}]]]

        (with-db [db node]
          (doseq [clauses [[["code" "94564-2"] [["status" "final"] ["date" "2025"]]]
                           [[["status" "final"] ["date" "2025"]] ["code" "94564-2"]]]]
            (given-type-query db "Observation" clauses
              count := 3
              [0 :id] := "0"
              [1 :id] := "1"
              [2 :id] := "2")

            (given (explain-type-query db "Observation" clauses)
              :scan-type := :ordered
              [:scan-clauses count] := 1
              [:scan-clauses 0 :code] := "code"
              [:seek-clauses count] := 2
              [:seek-clauses 0 :code] := "status"
              [:seek-clauses 1 :code] := "date")

            (testing "it is possible to start with the second observation"
              (given (pull-type-query db "Observation" clauses "1")
                count := 2
                [0 :id] := "1"
                [1 :id] := "2"))))))))

(deftest type-query-date-equal-test
  (testing "with second precision"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Observation :id "0"
               :status #fhir/code "final"
               :effective #fhir/dateTime #system/date-time "1990-06-14T12:24:47Z"}]
        [:put {:fhir/type :fhir/Observation :id "1"
               :status #fhir/code "final"
               :effective #fhir/dateTime #system/date-time "1990-06-14T12:24:48Z"}]
        [:put {:fhir/type :fhir/Observation :id "2"
               :status #fhir/code "final"
               :effective #fhir/dateTime #system/date-time "1990-06-14T12:24:48Z"}]
        [:put {:fhir/type :fhir/Observation :id "3"
               :status #fhir/code "final"
               :effective #fhir/dateTime #system/date-time "1990-06-14T12:24:48Z"}]
        [:put {:fhir/type :fhir/Observation :id "4"
               :status #fhir/code "final"
               :effective #fhir/dateTime #system/date-time "1990-06-14T12:24:49Z"}]]]

      (with-db [db node]
        (let [clauses [["date" "1990-06-14T12:24:48Z"]]]
          (given-type-query db "Observation" clauses
            count := 3
            [0 :id] := "1"
            [1 :id] := "2"
            [2 :id] := "3")

          (given (explain-type-query db "Observation" clauses)
            :scan-type := :unordered
            [:scan-clauses count] := 1
            [:scan-clauses 0 :code] := "date"
            :seek-clauses :? empty?)

          (testing "it is possible to start with the second observation"
            (given (pull-type-query db "Observation" clauses "2")
              count := 2
              [0 :id] := "2"
              [1 :id] := "3")))

        (testing "as second clause"
          (let [clauses [["status" "final"] ["date" "1990-06-14T12:24:48Z"]]]
            (given-type-query db "Observation" clauses
              count := 3
              [0 :id] := "1"
              [1 :id] := "2"
              [2 :id] := "3")

            (given (explain-type-query db "Observation" clauses)
              :scan-type := :ordered
              [:scan-clauses count] := 1
              [:scan-clauses 0 :code] := "status"
              [:seek-clauses count] := 1
              [:seek-clauses 0 :code] := "date")

            (testing "it is possible to start with the second observation"
              (given (pull-type-query db "Observation" clauses "2")
                count := 2
                [0 :id] := "2"
                [1 :id] := "3"))))))))

(deftest type-query-date-not-equal-test
  (testing "with second precision"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Observation :id "0"
               :status #fhir/code "final"
               :effective #fhir/dateTime #system/date-time "1990-06-14T12:24:47Z"}]
        [:put {:fhir/type :fhir/Observation :id "1"
               :status #fhir/code "final"
               :effective #fhir/dateTime #system/date-time "1990-06-14T12:24:48Z"}]
        [:put {:fhir/type :fhir/Observation :id "2"
               :status #fhir/code "final"
               :effective #fhir/dateTime #system/date-time "1990-06-14T12:24:48Z"}]
        [:put {:fhir/type :fhir/Observation :id "3"
               :status #fhir/code "final"
               :effective #fhir/dateTime #system/date-time "1990-06-14T12:24:48Z"}]
        [:put {:fhir/type :fhir/Observation :id "4"
               :status #fhir/code "final"
               :effective #fhir/dateTime #system/date-time "1990-06-14T12:24:49Z"}]]]

      (with-db [db node]
        (given-type-query db "Observation" [["date" "ne1990-06-14T12:24:48Z"]]
          count := 2
          [0 :id] := "0"
          [1 :id] := "4")

        (testing "it is possible to start with the second observation"
          (given (pull-type-query db "Observation" [["date" "ne1990-06-14T12:24:48Z"]] "4")
            count := 1
            [0 :id] := "4"))

        (testing "as second clause"
          (given-type-query db "Observation" [["status" "final"] ["date" "ne1990-06-14T12:24:48Z"]]
            count := 2
            [0 :id] := "0"
            [1 :id] := "4")

          (testing "it is possible to start with the second observation"
            (given (pull-type-query db "Observation" [["status" "final"]
                                                      ["date" "ne1990-06-14T12:24:48Z"]]
                                    "4")
              count := 1
              [0 :id] := "4")))))))

(deftest type-query-date-greater-than-test
  (testing "year precision"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :birthDate #fhir/date #system/date "1990"}]
        [:put {:fhir/type :fhir/Patient :id "1"
               :birthDate #fhir/date #system/date "1991"}]
        [:put {:fhir/type :fhir/Patient :id "2"
               :birthDate #fhir/date #system/date "1992"}]]]

      (with-db [db node]
        (given-type-query db "Patient" [["birthdate" "gt1990"]]
          count := 2
          [0 :id] := "1"
          [1 :id] := "2")

        (testing "it is possible to start with the second patient"
          (given (pull-type-query db "Patient" [["birthdate" "gt1990"]] "2")
            count := 1
            [0 :id] := "2")))))

  (testing "day precision"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :birthDate #fhir/date #system/date "2022-12-14"}]
        [:put {:fhir/type :fhir/Patient :id "1"
               :birthDate #fhir/date #system/date "2022-12-15"}]]]

      (with-db [db node]
        (given-type-query db "Patient" [["birthdate" "gt2022-12-14"]]
          count := 1
          [0 :id] := "1"))))

  (testing "as second clause"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :gender #fhir/code "male"
               :birthDate #fhir/date #system/date "2022-12-14"}]
        [:put {:fhir/type :fhir/Patient :id "1"
               :gender #fhir/code "male"
               :birthDate #fhir/date #system/date "2022-12-15"}]]]

      (with-db [db node]
        (given-type-query db "Patient" [["gender" "male"]
                                        ["birthdate" "gt2022-12-14"]]
          count := 1
          [0 :id] := "1")))))

(deftest type-query-date-less-than-test
  (testing "year precision"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :birthDate #fhir/date #system/date "1970"}]]
       [[:put {:fhir/type :fhir/Patient :id "0"
               :birthDate #fhir/date #system/date "1990"}]
        [:put {:fhir/type :fhir/Patient :id "1"
               :birthDate #fhir/date #system/date "1989"}]
        [:put {:fhir/type :fhir/Patient :id "2"
               :birthDate #fhir/date #system/date "1988"}]]]

      (with-db [db node]
        (doseq [clauses [[["birthdate" "lt1990"]]
                         [["birthdate" "lt1990" "le1989"]]]]
          (given-type-query db "Patient" clauses
            count := 2
            [0 :id] := "2"
            [1 :id] := "1")

          (testing "it is possible to start with the second patient"
            (given (pull-type-query db "Patient" clauses "1")
              count := 1
              [0 :id] := "1"))))))

  (testing "day precision"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :birthDate #fhir/date #system/date "2022-12-14"}]
        [:put {:fhir/type :fhir/Patient :id "1"
               :birthDate #fhir/date #system/date "2022-12-13"}]]]

      (with-db [db node]
        (given-type-query db "Patient" [["birthdate" "lt2022-12-14"]]
          count := 1
          [0 :id] := "1"))))

  (testing "as second clause"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :gender #fhir/code "male"
               :birthDate #fhir/date #system/date "2022-12-14"}]
        [:put {:fhir/type :fhir/Patient :id "1"
               :gender #fhir/code "male"
               :birthDate #fhir/date #system/date "2022-12-13"}]]]

      (with-db [db node]
        (given-type-query db "Patient" [["gender" "male"]
                                        ["birthdate" "lt2022-12-14"]]
          count := 1
          [0 :id] := "1")))))

(deftest type-query-date-greater-equal-test
  (testing "year precision"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :birthDate #fhir/date #system/date "1990"}]
        [:put {:fhir/type :fhir/Patient :id "1"
               :birthDate #fhir/date #system/date "1991"}]
        [:put {:fhir/type :fhir/Patient :id "2"
               :birthDate #fhir/date #system/date "1992"}]]]

      (with-db [db node]
        (given-type-query db "Patient" [["birthdate" "ge1990"]]
          count := 3
          [0 :id] := "0"
          [1 :id] := "1"
          [2 :id] := "2")

        (testing "it is possible to start with the second patient"
          (given (pull-type-query db "Patient" [["birthdate" "ge1990"]] "1")
            count := 2
            [0 :id] := "1"
            [1 :id] := "2")))))

  (testing "day precision"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :birthDate #fhir/date #system/date "2022-12-14"}]
        [:put {:fhir/type :fhir/Patient :id "1"
               :birthDate #fhir/date #system/date "2022-12-15"}]]]

      (with-db [db node]
        (given-type-query db "Patient" [["birthdate" "ge2022-12-14"]]
          count := 2
          [0 :id] := "0"
          [1 :id] := "1"))))

  (testing "as second clause"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :gender #fhir/code "male"
               :birthDate #fhir/date #system/date "2022-12-14"}]
        [:put {:fhir/type :fhir/Patient :id "1"
               :gender #fhir/code "male"
               :birthDate #fhir/date #system/date "2022-12-15"}]]]

      (with-db [db node]
        (given-type-query db "Patient" [["gender" "male"]
                                        ["birthdate" "ge2022-12-14"]]
          count := 2
          [0 :id] := "0"
          [1 :id] := "1")))))

(deftest type-query-date-less-equal-test
  (testing "year precision"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :birthDate #fhir/date #system/date "1970"}]]
       [[:put {:fhir/type :fhir/Patient :id "0"
               :birthDate #fhir/date #system/date "1990"}]
        [:put {:fhir/type :fhir/Patient :id "1"
               :birthDate #fhir/date #system/date "1989"}]
        [:put {:fhir/type :fhir/Patient :id "2"
               :birthDate #fhir/date #system/date "1988"}]]]

      (with-db [db node]
        (given-type-query db "Patient" [["birthdate" "le1990"]]
          count := 3
          [0 :id] := "2"
          [1 :id] := "1"
          [2 :id] := "0")

        (testing "it is possible to start with the second patient"
          (given (pull-type-query db "Patient" [["birthdate" "le1990"]] "1")
            count := 2
            [0 :id] := "1"
            [1 :id] := "0")))))

  (testing "day precision"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :birthDate #fhir/date #system/date "2022-12-14"}]
        [:put {:fhir/type :fhir/Patient :id "1"
               :birthDate #fhir/date #system/date "2022-12-13"}]]]

      (with-db [db node]
        (given-type-query db "Patient" [["birthdate" "le2022-12-14"]]
          count := 2
          [0 :id] := "1"
          [1 :id] := "0"))))

  (testing "as second clause"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :gender #fhir/code "male"
               :birthDate #fhir/date #system/date "2022-12-14"}]
        [:put {:fhir/type :fhir/Patient :id "1"
               :gender #fhir/code "male"
               :birthDate #fhir/date #system/date "2022-12-13"}]]]

      (with-db [db node]
        (given-type-query db "Patient" [["gender" "male"]
                                        ["birthdate" "le2022-12-14"]]
          count := 2
          [0 :id] := "0"
          [1 :id] := "1")))))

(deftest type-query-date-starts-after-test
  (testing "year precision"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :birthDate #fhir/date #system/date "1990"}]
        [:put {:fhir/type :fhir/Patient :id "1"
               :birthDate #fhir/date #system/date "1991"}]
        [:put {:fhir/type :fhir/Patient :id "2"
               :birthDate #fhir/date #system/date "1992"}]]]

      (with-db [db node]
        (given-type-query db "Patient" [["birthdate" "sa1990"]]
          count := 2
          [0 :id] := "1"
          [1 :id] := "2")

        (testing "it is possible to start with the second patient"
          (given (pull-type-query db "Patient" [["birthdate" "sa1990"]] "2")
            count := 1
            [0 :id] := "2")))))

  (testing "day precision"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :birthDate #fhir/date #system/date "2022-12-14"}]
        [:put {:fhir/type :fhir/Patient :id "1"
               :birthDate #fhir/date #system/date "2022-12-15"}]]]

      (with-db [db node]
        (given-type-query db "Patient" [["birthdate" "sa2022-12-14"]]
          count := 1
          [0 :id] := "1"))))

  (testing "as second clause"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :gender #fhir/code "male"
               :birthDate #fhir/date #system/date "2022-12-14"}]
        [:put {:fhir/type :fhir/Patient :id "1"
               :gender #fhir/code "male"
               :birthDate #fhir/date #system/date "2022-12-15"}]]]

      (with-db [db node]
        (given-type-query db "Patient" [["gender" "male"]
                                        ["birthdate" "sa2022-12-14"]]
          count := 1
          [0 :id] := "1")))))

(deftest type-query-date-ends-before-test
  (testing "year precision"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :birthDate #fhir/date #system/date "1970"}]]
       [[:put {:fhir/type :fhir/Patient :id "0"
               :birthDate #fhir/date #system/date "1990"}]
        [:put {:fhir/type :fhir/Patient :id "1"
               :birthDate #fhir/date #system/date "1989"}]
        [:put {:fhir/type :fhir/Patient :id "2"
               :birthDate #fhir/date #system/date "1988"}]]]

      (with-db [db node]
        (given-type-query db "Patient" [["birthdate" "eb1990"]]
          count := 2
          [0 :id] := "2"
          [1 :id] := "1")

        (testing "it is possible to start with the second patient"
          (given (pull-type-query db "Patient" [["birthdate" "eb1990"]] "1")
            count := 1
            [0 :id] := "1")))))

  (testing "day precision"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :birthDate #fhir/date #system/date "2022-12-14"}]
        [:put {:fhir/type :fhir/Patient :id "1"
               :birthDate #fhir/date #system/date "2022-12-13"}]]]

      (with-db [db node]
        (given-type-query db "Patient" [["birthdate" "eb2022-12-14"]]
          count := 1
          [0 :id] := "1"))))

  (testing "as second clause"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :gender #fhir/code "male"
               :birthDate #fhir/date #system/date "2022-12-14"}]
        [:put {:fhir/type :fhir/Patient :id "1"
               :gender #fhir/code "male"
               :birthDate #fhir/date #system/date "2022-12-13"}]]]

      (with-db [db node]
        (given-type-query db "Patient" [["gender" "male"]
                                        ["birthdate" "eb2022-12-14"]]
          count := 1
          [0 :id] := "1")))))

(defn- goal [id & due-dates]
  {:fhir/type :fhir/Goal :id id
   :target (mapv #(hash-map :fhir/type :fhir.Goal/target :due %) due-dates)})

(deftest type-query-date-start-id-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put (goal "0" #fhir/date #system/date "2020-01-01"
                  #fhir/date #system/date "2022-01-01")]
      [:put (goal "1" #fhir/date #system/date "2021-01-01")]
      [:put (goal "2" #fhir/date #system/date "2019-01-01"
                  #fhir/date #system/date "2023-01-01")]
      [:put (goal "3" #fhir/date #system/date "2024-01-01")]
      [:put (goal "4" #fhir/date #system/date "2021-06-01")]]
     ;; the index entry of the first version of goal 3 stays
     [[:put (goal "3" #fhir/date #system/date "2018-06-01")]]]

    (with-db [db node]
      (doseq [[values ids] [[["eq2021"] ["1" "4"]]
                            [["ne2021"] ["3" "2" "0"]]
                            [["gt2021"] ["0" "2"]]
                            [["lt2021"] ["3" "2" "0"]]
                            [["ge2021"] ["1" "4" "0" "2"]]
                            [["le2021"] ["3" "2" "0" "1" "4"]]
                            [["sa2021"] ["0" "2"]]
                            [["eb2021"] ["3" "2" "0"]]
                            [["ap2021"] ["1" "4"]]
                            [["lt2020" "ge2022"] ["3" "2" "0"]]
                            [["ge2020" "le2022"] ["3" "2" "0" "1" "4"]]
                            [["eq2021" "eq2019"] ["2" "1" "4"]]
                            [["sa2022" "eb2019"] ["3" "2"]]]]
        (let [clauses [(into ["target-date"] values)]]
          (testing (str "values " values)
            (testing "starting at a result returns the remaining results"
              (is (= ids (check-start-ids db "Goal" clauses))))

            (is (= (count ids) (count-type-query db "Goal" clauses)))))))))

(deftest type-query-date-encounter-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put {:fhir/type :fhir/Encounter :id "E1"
             :period #fhir/Period{:start #fhir/dateTime #system/date-time "1999-08"
                                  :end #fhir/dateTime #system/date-time "2000-04"}}]]
     [[:put {:fhir/type :fhir/Encounter :id "E2"
             :period #fhir/Period{:start #fhir/dateTime #system/date-time "2000-03"
                                  :end #fhir/dateTime #system/date-time "2000-10"}}]]
     [[:put {:fhir/type :fhir/Encounter :id "E3"
             :period #fhir/Period{:start #fhir/dateTime #system/date-time "1999-11"
                                  :end #fhir/dateTime #system/date-time "2001-04"}}]]
     [[:put {:fhir/type :fhir/Encounter :id "E4"
             :period #fhir/Period{:start #fhir/dateTime #system/date-time "2000-09"
                                  :end #fhir/dateTime #system/date-time "2001-07"}}]]]

    (with-db [db node]
      (let [num-encounter #(coll/count-reducible (d/type-query db "Encounter" %))]
        (are [year n] (= n (num-encounter [["date" (format "gt%d-01-01" year)]
                                           ["date" (format "lt%d-01-01" (inc year))]]))
          1999 2
          2000 4
          2001 2)

        (are [year n] (= n (num-encounter [["date" (format "sa%d-01-01" year)]
                                           ["date" (format "eb%d-01-01" (inc year))]]))
          1999 0
          2000 1
          2001 0)

        (are [year n] (= n (num-encounter [["date" (str year)]]))
          1999 0
          2000 1
          2001 0)

        (are [year n] (= n (num-encounter [["date" (str "ap" year)]]))
          1999 2
          2000 4
          2001 2)))))

(def encounter-gen
  (let [date-time (fg/dateTime :extension (gen/return nil)
                               :value (gen/fmap (comp system/parse-date-time (partial apply format "%04d-%02d-%02d"))
                                                (gen/tuple (gen/choose 1999 2001) fg/month fg/day)))]
    (fg/encounter
     :id (gen/fmap str gen/uuid)
     :meta (gen/return nil)
     :identifier (gen/return nil)
     :status (gen/return #fhir/code "finished")
     :type (gen/return nil)
     :priority (gen/return nil)
     :subject (gen/return nil)
     :period (fg/period :extension (gen/return nil)
                        :start date-time :end date-time))))

(deftest ^:slow type-query-date-encounter-eq-sa-eb-test
  (log/set-min-level! :warn)

  (satisfies-prop 100
    (prop/for-all [year (gen/choose 1999 2001)
                   tx-ops (create-tx encounter-gen 10)]
      (with-system-data [{:blaze.db/keys [node]} config]
        [tx-ops]

        (call-with-db node
                      (fn [db]
                        (let [num-encounter #(coll/count-reducible (d/type-query db "Encounter" %))]
                          (= (num-encounter [["date" (str year)]])
                             (num-encounter [["date" (format "sa%d-12-31" (dec year))]
                                             ["date" (format "eb%d-01-01" (inc year))]])))))))))

(deftest ^:slow type-query-date-encounter-ap-gt-lt-test
  (log/set-min-level! :warn)

  (satisfies-prop 100
    (prop/for-all [year (gen/choose 1999 2001)
                   tx-ops (create-tx encounter-gen 10)]
      (with-system-data [{:blaze.db/keys [node]} config]
        [tx-ops]

        (call-with-db node
                      (fn [db]
                        (let [num-encounter #(coll/count-reducible (d/type-query db "Encounter" %))]
                          (= (num-encounter [["date" (str "ap" year)]])
                             (num-encounter [["date" (format "ge%d-01-01" year)]
                                             ["date" (format "lt%d-01-01" (inc year))]])))))))))

(defn- range-below [date-time]
  [Long/MIN_VALUE (system/date-time-lower-bound date-time)])

(defn- range-above [date-time]
  [(system/date-time-lower-bound date-time) Long/MAX_VALUE])

(defn- date-time-range [date-time]
  [(system/date-time-lower-bound date-time)
   (system/date-time-upper-bound date-time)])

(defn- fhir-date-time-range [x]
  (case (:fhir/type x)
    :fhir/Period
    [(system/date-time-lower-bound (:value (:start x)))
     (system/date-time-upper-bound (:value (:end x)))]
    (:fhir/dateTime :fhir/instant)
    [(system/date-time-lower-bound (:value x))
     (system/date-time-upper-bound (:value x))]))

(defn- fully-contains? [[x1 x2] [y1 y2]]
  (<= x1 y1 y2 x2))

(defn- equal
  "The range of the parameter value fully contains the range of the resource
  value."
  [param-value]
  (let [param-range (date-time-range param-value)]
    (fn [resource-value]
      (fully-contains? param-range (fhir-date-time-range resource-value)))))

(defn- not-equal
  "The range of the parameter value does not fully contain the range of the
  resource value."
  [param-value]
  (let [param-range (date-time-range param-value)]
    (fn [resource-value]
      (not (fully-contains? param-range (fhir-date-time-range resource-value))))))

(defn- overlaps? [[x1 x2] [y1 y2]]
  (and (<= x1 y2) (<= y1 x2)))

(defn- greater-than
  "The range above the parameter value intersects (i.e. overlaps) with the range
  of the resource value."
  [param-value]
  (let [param-range (range-above param-value)]
    (fn [resource-value]
      (overlaps? param-range (fhir-date-time-range resource-value)))))

(defn- less-than
  "The range below the parameter value intersects (i.e. overlaps) with the range
  of the resource value."
  [param-value]
  (let [param-range (range-below param-value)]
    (fn [resource-value]
      (overlaps? (fhir-date-time-range resource-value) param-range))))

(defn- greater-equal
  "The range above the parameter value intersects (i.e. overlaps) with the range
  of the resource value, or the range of the parameter value fully contains the
  range of the resource value."
  [param-value]
  (let [greater-than (greater-than param-value)
        equal (equal param-value)]
    (fn [resource-value]
      (or (greater-than resource-value)
          (equal resource-value)))))

(defn- less-equal
  "The range below the parameter value intersects (i.e. overlaps) with the range
  of the resource value or the range of the parameter value fully contains the
  range of the resource value."
  [param-value]
  (let [less-than (less-than param-value)
        equal (equal param-value)]
    (fn [resource-value]
      (or (less-than resource-value)
          (equal resource-value)))))

(defn- starts-after
  "The range of the parameter value does not overlap with the range of the
  resource value, and the range above the parameter value contains the range of
  the resource value."
  [param-value]
  (let [param-range (date-time-range param-value)
        param-range-above (range-above param-value)]
    (fn [resource-value]
      (when-let [value-range (fhir-date-time-range resource-value)]
        (and (not (overlaps? param-range value-range))
             (fully-contains? param-range-above value-range))))))

(defn- ends-before
  "The range of the parameter value does not overlap with the range of the
  resource value, and the range below the parameter value contains the range of
  the resource value."
  [param-value]
  (let [param-range (date-time-range param-value)
        param-range-below (range-below param-value)]
    (fn [resource-value]
      (when-let [value-range (fhir-date-time-range resource-value)]
        (and (not (overlaps? param-range value-range))
             (fully-contains? param-range-below value-range))))))

(defn- approximately
  "The range of the parameter value overlaps with the range of the resource
  value."
  [param-value]
  (let [param-range (date-time-range param-value)]
    (fn [resource-value]
      (overlaps? param-range (fhir-date-time-range resource-value)))))

(defn- every-found-observation-matches? [pred db prefix date-time]
  (let [pull (partial pull-type-query db "Observation")
        pred (comp (pred date-time) :effective)
        observations (pull [["date" (str prefix date-time)]])]
    (and (every? pred observations)
         (or (< (count observations) 2)
             (every? pred (pull [["date" (str prefix date-time)]]
                                (:id (first observations)))))
         (every? pred (pull [["status" "final"]
                             ["date" (str prefix date-time)]])))))

(def ^:private num-date-tests 50)

(def observation-gen
  (fg/observation
   :id (gen/fmap str gen/uuid)
   :meta (gen/return nil)
   :identifier (gen/return nil)
   :basedOn (gen/return nil)
   :partOf (gen/return nil)
   :status (gen/return #fhir/code "final")
   :category (gen/return nil)
   :code (gen/return nil)
   :subject (gen/return nil)
   :focus (gen/return nil)
   :encounter (gen/return nil)
   :issued (gen/return nil)
   :performer (gen/return nil)
   :value (gen/return nil)
   :dataAbsentReason (gen/return nil)
   :interpretation (gen/return nil)
   :note (gen/return nil)
   :bodySite (gen/return nil)
   :method (gen/return nil)
   :specimen (gen/return nil)
   :device (gen/return nil)
   :referenceRange (gen/return nil)
   :hasMember (gen/return nil)
   :derivedFrom (gen/return nil)
   :component (gen/return nil)))

(deftest ^:slow type-query-date-equal-generative-test
  (log/set-min-level! :warn)

  (satisfies-prop num-date-tests
    (prop/for-all [date-time (fg/dateTime-value)
                   tx-ops (create-tx observation-gen num-date-tests)]
      (with-system-data [{:blaze.db/keys [node]} config]
        [tx-ops]
        (call-with-db node #(every-found-observation-matches? equal % "" date-time))))))

(deftest ^:slow type-query-date-not-equal-generative-test
  (log/set-min-level! :warn)

  (satisfies-prop num-date-tests
    (prop/for-all [date-time (fg/dateTime-value)
                   tx-ops (create-tx observation-gen num-date-tests)]
      (with-system-data [{:blaze.db/keys [node]} config]
        [tx-ops]
        (call-with-db node #(every-found-observation-matches? not-equal % "ne" date-time))))))

(deftest ^:slow type-query-date-greater-than-generative-test
  (log/set-min-level! :warn)

  (satisfies-prop num-date-tests
    (prop/for-all [date-time (fg/dateTime-value)
                   tx-ops (create-tx observation-gen num-date-tests)]
      (with-system-data [{:blaze.db/keys [node]} config]
        [tx-ops]
        (call-with-db node #(every-found-observation-matches? greater-than % "gt" date-time))))))

(deftest ^:slow type-query-date-less-than-generative-test
  (log/set-min-level! :warn)

  (satisfies-prop num-date-tests
    (prop/for-all [date-time (fg/dateTime-value)
                   tx-ops (create-tx observation-gen num-date-tests)]
      (with-system-data [{:blaze.db/keys [node]} config]
        [tx-ops]
        (call-with-db node #(every-found-observation-matches? less-than % "lt" date-time))))))

(deftest ^:slow type-query-date-greater-equal-generative-test
  (log/set-min-level! :warn)

  (satisfies-prop num-date-tests
    (prop/for-all [date-time (fg/dateTime-value)
                   tx-ops (create-tx observation-gen num-date-tests)]
      (with-system-data [{:blaze.db/keys [node]} config]
        [tx-ops]
        (call-with-db node #(every-found-observation-matches? greater-equal % "ge" date-time))))))

(deftest ^:slow type-query-date-less-equal-generative-test
  (log/set-min-level! :warn)

  (satisfies-prop num-date-tests
    (prop/for-all [date-time (fg/dateTime-value)
                   tx-ops (create-tx observation-gen num-date-tests)]
      (with-system-data [{:blaze.db/keys [node]} config]
        [tx-ops]
        (call-with-db node #(every-found-observation-matches? less-equal % "le" date-time))))))

(deftest ^:slow type-query-date-starts-after-generative-test
  (log/set-min-level! :warn)

  (satisfies-prop num-date-tests
    (prop/for-all [date-time (fg/dateTime-value)
                   tx-ops (create-tx observation-gen num-date-tests)]
      (with-system-data [{:blaze.db/keys [node]} config]
        [tx-ops]
        (call-with-db node #(every-found-observation-matches? starts-after % "sa" date-time))))))

(deftest ^:slow type-query-date-ends-before-generative-test
  (log/set-min-level! :warn)

  (satisfies-prop num-date-tests
    (prop/for-all [date-time (fg/dateTime-value)
                   tx-ops (create-tx observation-gen num-date-tests)]
      (with-system-data [{:blaze.db/keys [node]} config]
        [tx-ops]
        (call-with-db node #(every-found-observation-matches? ends-before % "eb" date-time))))))

(deftest ^:slow type-query-date-approximately-generative-test
  (log/set-min-level! :warn)

  (satisfies-prop num-date-tests
    (prop/for-all [date-time (fg/dateTime-value)
                   tx-ops (create-tx observation-gen num-date-tests)]
      (with-system-data [{:blaze.db/keys [node]} config]
        [tx-ops]
        (call-with-db node #(every-found-observation-matches? approximately % "ap" date-time))))))

(deftest type-query-last-updated-test
  (testing "sorting returns every resource only once"
    (testing "with real update"
      (with-system-data [{:blaze.db/keys [node]} step-clock-config]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]]
         [[:put {:fhir/type :fhir/Patient :id "1"}]]]

        @(d/transact node [[:put {:fhir/type :fhir/Patient :id "0"
                                  :active #fhir/boolean true}]])

        (testing "ascending"
          (let [clauses [[:sort "_lastUpdated" :asc]]]
            (with-db [db node]
              (given-type-query db "Patient" clauses
                count := 2
                [0 :id] := "1"
                [1 :id] := "0"))

            (testing "it is possible to start with the second patient"
              (with-db [db node]
                (given (pull-type-query db "Patient" clauses "0")
                  count := 1
                  [0 :id] := "0")))))

        (testing "descending"
          (let [clauses [[:sort "_lastUpdated" :desc]]]
            (with-db [db node]
              (given-type-query db "Patient" clauses
                count := 2
                [0 :id] := "0"
                [1 :id] := "1"))

            (testing "it is possible to start with the second patient"
              (with-db [db node]
                (given (pull-type-query db "Patient" clauses "1")
                  count := 1
                  [0 :id] := "1")))))))

    (testing "with no-op update"
      (with-system-data [{:blaze.db/keys [node]} step-clock-config]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]]
         [[:put {:fhir/type :fhir/Patient :id "1"}]]]

        @(d/transact node [[:put {:fhir/type :fhir/Patient :id "0"}]])

        (testing "ascending"
          (let [clauses [[:sort "_lastUpdated" :asc]]]
            (with-db [db node]
              (given-type-query db "Patient" clauses
                count := 2
                [0 :id] := "0"
                [1 :id] := "1"))

            (testing "it is possible to start with the second patient"
              (with-db [db node]
                (given (pull-type-query db "Patient" clauses "1")
                  count := 1
                  [0 :id] := "1")))))

        (testing "descending"
          (let [clauses [[:sort "_lastUpdated" :desc]]]
            (with-db [db node]
              (given-type-query db "Patient" clauses
                count := 2
                [0 :id] := "1"
                [1 :id] := "0"))

            (testing "it is possible to start with the second patient"
              (with-db [db node]
                (given (pull-type-query db "Patient" clauses "0")
                  count := 1
                  [0 :id] := "0"))))))))

  (testing "inequality searches do return every resource only once"
    (testing "with real update"
      (with-system-data [{:blaze.db/keys [node]} step-clock-config]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]]
         [[:put {:fhir/type :fhir/Patient :id "1"}]]]

        @(d/transact node [[:put {:fhir/type :fhir/Patient :id "0"
                                  :active #fhir/boolean true}]])

        (with-db [db node]
          (given-type-query db "Patient" [["_lastUpdated" "ge1970-01-01"]]
            count := 2
            [0 :id] := "0"
            [1 :id] := "1"))

        (with-db [db node]
          (given-type-query db "Patient" [["_lastUpdated" "lt1970-01-02"]]
            count := 2
            [0 :id] := "0"
            [1 :id] := "1"))))

    (testing "with no-op update"
      (with-system-data [{:blaze.db/keys [node]} step-clock-config]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]]
         [[:put {:fhir/type :fhir/Patient :id "1"}]]]

        @(d/transact node [[:put {:fhir/type :fhir/Patient :id "0"}]])

        (with-db [db node]
          (given-type-query db "Patient" [["_lastUpdated" "ge1970-01-01"]]
            count := 2
            [0 :id] := "1"
            [1 :id] := "0"))

        (with-db [db node]
          (given-type-query db "Patient" [["_lastUpdated" "lt1970-01-02"]]
            count := 2
            [0 :id] := "1"
            [1 :id] := "0")))))

  (testing "inequality search"
    (with-system-data [{:blaze.db/keys [node]} step-clock-config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]
       [[:put {:fhir/type :fhir/Patient :id "1"}]]
       [[:put {:fhir/type :fhir/Patient :id "2"}]]
       [[:put {:fhir/type :fhir/Patient :id "3"}]]]

      (with-db [db node]
        (testing "eq"
          (doseq [id ["0" "1" "2" "3"]]
            (given-type-query db "Patient" [["_lastUpdated" (format "1970-01-01T00:00:0%sZ" id)]]
              count := 1
              [0 :id] := id)))

        (testing "ge"
          (given-type-query db "Patient" [["_lastUpdated" "ge1970-01-01T00:00:01Z"]]
            count := 3
            [0 :id] := "3"
            [1 :id] := "2"
            [2 :id] := "1")

          (testing "it is possible to start with the second patient"
            (given (pull-type-query db "Patient" [["_lastUpdated" "ge1970-01-01T00:00:01Z"]] "2")
              count := 2
              [0 :id] := "2"
              [1 :id] := "1")))

        (testing "gt"
          (given-type-query db "Patient" [["_lastUpdated" "gt1970-01-01T00:00:01Z"]]
            count := 2
            [0 :id] := "3"
            [1 :id] := "2")

          (testing "it is possible to start with the second patient"
            (given (pull-type-query db "Patient" [["_lastUpdated" "gt1970-01-01T00:00:01Z"]] "2")
              count := 1
              [0 :id] := "2")))

        (testing "le"
          (given-type-query db "Patient" [["_lastUpdated" "le1970-01-01T00:00:02Z"]]
            count := 3
            [0 :id] := "2"
            [1 :id] := "1"
            [2 :id] := "0")

          (testing "it is possible to start with the second patient"
            (given (pull-type-query db "Patient" [["_lastUpdated" "le1970-01-01T00:00:02Z"]] "1")
              count := 2
              [0 :id] := "1"
              [1 :id] := "0")))

        (testing "lt"
          (given-type-query db "Patient" [["_lastUpdated" "lt1970-01-01T00:00:02Z"]]
            count := 2
            [0 :id] := "1"
            [1 :id] := "0")

          (testing "it is possible to start with the second patient"
            (given (pull-type-query db "Patient" [["_lastUpdated" "lt1970-01-01T00:00:02Z"]] "0")
              count := 1
              [0 :id] := "0"))))))

  (testing "a no-op update doesn't make a resource match at the no-op timestamp"
    (with-system-data [{:blaze.db/keys [node]} step-clock-config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      @(d/transact node [[:put {:fhir/type :fhir/Patient :id "0"}]])

      (testing "the no-op update keeps version 1 and lastUpdated 1970-01-01T00:00:00Z"
        (with-db [db node]
          (given-type-query db "Patient" [["_lastUpdated" "eq1970-01-01T00:00:00Z"]]
            count := 1
            [0 :id] := "0"
            [0 :meta :versionId] := #fhir/id "1"
            [0 :meta :lastUpdated] := #fhir/instant #system/date-time "1970-01-01T00:00:00Z")))

      (testing "searching at the no-op update timestamp returns nothing"
        (doseq [value ["eq1970-01-01T00:00:01Z" "ge1970-01-01T00:00:01Z"
                       "gt1970-01-01T00:00:00Z" "sa1970-01-01T00:00:01Z"]]
          (with-db [db node]
            (given-type-query db "Patient" [["_lastUpdated" value]]
              count := 0))))))

  (testing "updating back to the original state is no problem"
    (with-system-data [{:blaze.db/keys [node]} step-clock-config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :active #fhir/boolean false}]]
       [[:put {:fhir/type :fhir/Patient :id "0"
               :active #fhir/boolean true}]]
       [[:put {:fhir/type :fhir/Patient :id "0"
               :active #fhir/boolean false}]]]

      (with-db [db node]
        (testing "there are three history entries"
          (is (= 3 (coll/count-reducible (d/instance-history db "Patient" "0")))))

        (testing "search for past _lastUpdated returns nothing"
          (given-type-query db "Patient" [["_lastUpdated" "ge1970-01-01T00:00:01Z"]
                                          ["_lastUpdated" "le1970-01-01T00:00:01Z"]]
            count := 0))

        (testing "search for current _lastUpdated returns one entry"
          (given-type-query db "Patient" [["_lastUpdated" "ge1970-01-01T00:00:00Z"]
                                          ["_lastUpdated" "le1970-01-01T00:00:02Z"]]
            count := 1
            [0 :id] := "0"))

        (testing "SearchParamValueResource index"
          (is (= (->> (sp-vr-tu/decode-index-entries (:kv-store node) :code :v-hash)
                      (filter (fn [[code]] (= "_lastUpdated" code)))
                      (map (fn [[_ value]] value)))
                 [(codec-date/encode-range #system/date-time "1970-01-01T00:00:00Z")
                  (codec-date/encode-range #system/date-time "1970-01-01T00:00:01Z")
                  (codec-date/encode-range #system/date-time "1970-01-01T00:00:02Z")])))

        (testing "ResourceSearchParamValue index looks like it should"
          (is (= (->> (r-sp-v-tu/decode-index-entries (:kv-store node) :code :hash-prefix :v-hash)
                      (filter (fn [[code]] (= "_lastUpdated" code)))
                      (map rest))
                 [[750927770 (codec-date/encode-range #system/date-time "1970-01-01T00:00:01Z")]
                  [1329668693 (codec-date/encode-range #system/date-time "1970-01-01T00:00:00Z")]
                  [1329668693 (codec-date/encode-range #system/date-time "1970-01-01T00:00:02Z")]]))))))

  (testing "all prefixes work"
    (with-system-data [{:blaze.db/keys [node]} step-clock-config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :active #fhir/boolean true}]]]

      (with-db [db node]
        (doseq [value ["eq1970-01-01" "ne1969-12-31" "gt1969-12-31" "lt1970-01-02" "ge1970-01-01"
                       "le1970-01-01" "sa1969-12-31" "eb1970-01-02" "ap1970-01-01"]]
          (testing "as a matcher clause"
            (given-type-query db "Patient" [["active" "true"] ["_lastUpdated" value]]
              count := 1
              [0 :id] := "0"))

          (testing "as the sole scan clause"
            (given-type-query db "Patient" [["_lastUpdated" value]]
              count := 1
              [0 :id] := "0"))))))

  (testing "a search whose range lies entirely before the oldest possible instant returns nothing"
    (with-system-data [{:blaze.db/keys [node]} step-clock-config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (with-db [db node]
        (doseq [value ["le1850" "lt1850" "eb1850"]]
          (given-type-query db "Patient" [["_lastUpdated" value]]
            count := 0)))))

  (testing "starting with a non-matching id doesn't fail"
    (with-system-data [{:blaze.db/keys [node]} step-clock-config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (with-db [db node]
        (testing "inequality search"
          (given (pull-type-query db "Patient" [["_lastUpdated" "ge1970-01-01"]] "1")
            count := 0))

        (testing "ascending sort"
          (given (pull-type-query db "Patient" [[:sort "_lastUpdated" :asc]] "1")
            count := 0))

        (testing "descending sort"
          (given (pull-type-query db "Patient" [[:sort "_lastUpdated" :desc]] "1")
            count := 0))))))

(deftest type-query-forward-chaining-test
  (testing "Encounter"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Encounter :id "0"
               :period #fhir/Period{:start #fhir/dateTime #system/date-time "2016"}
               :diagnosis
               [{:fhir/type :fhir.Encounter/diagnosis
                 :condition
                 #fhir/Reference{:reference #fhir/string "Condition/0"}}
                {:fhir/type :fhir.Encounter/diagnosis
                 :condition
                 #fhir/Reference{:reference #fhir/string "Condition/2"}}]}]
        [:put {:fhir/type :fhir/Encounter :id "1"
               :status #fhir/code "finished"
               :period #fhir/Period{:start #fhir/dateTime #system/date-time "2016"}
               :diagnosis
               [{:fhir/type :fhir.Encounter/diagnosis
                 :condition
                 #fhir/Reference{:reference #fhir/string "Condition/1"}}]}]
        [:put {:fhir/type :fhir/Encounter :id "2"
               :status #fhir/code "finished"
               :period #fhir/Period{:start #fhir/dateTime #system/date-time "2016"}
               :diagnosis
               [{:fhir/type :fhir.Encounter/diagnosis
                 :condition
                 #fhir/Reference{:reference #fhir/string "Condition/0"}}]}]
        [:put {:fhir/type :fhir/Condition
               :id "0"
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding{:code #fhir/code "foo"}]}}]
        [:put {:fhir/type :fhir/Condition
               :id "1"
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding{:code #fhir/code "bar"}]}}]
        [:put {:fhir/type :fhir/Condition
               :id "2"
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding{:code #fhir/code "foo"}]}}]]]

      (with-db [db node]
        (testing "finds no Encounters on non-existing Conditions"
          (let [clauses [["diagnosis:Condition.code" "non-existing"]]]
            (given-type-query db "Encounter" clauses
              count := 0)

            (given (explain-type-query db "Encounter" clauses)
              :scan-type := :ordered
              [:scan-clauses count] := 1
              [:scan-clauses 0 :code] := "diagnosis:Condition.code"))

          (testing "with date parameter"
            (let [clauses [["diagnosis:Condition.code" "non-existing"]
                           ["date" "ge2015-01-01"]]]
              (given-type-query db "Encounter" clauses
                count := 0)

              (given (explain-type-query db "Encounter" clauses)
                :scan-type := :ordered
                [:scan-clauses count] := 1
                [:scan-clauses 0 :code] := "diagnosis:Condition.code"
                [:seek-clauses count] := 1
                [:seek-clauses 0 :code] := "date")))

          (testing "with second token parameter"
            (let [clauses [["diagnosis:Condition.code" "non-existing"]
                           ["status" "finished"]]]
              (given-type-query db "Encounter" clauses
                count := 0)

              (given (explain-type-query db "Encounter" clauses)
                :scan-type := :ordered
                [:scan-clauses count] := 2
                [:scan-clauses 0 :code] := "diagnosis:Condition.code"
                [:scan-clauses 1 :code] := "status"
                :seek-clauses :? empty?))))

        (testing "Encounter with foo Condition"
          (let [clauses [["diagnosis:Condition.code" "foo"]]]
            (given-type-query db "Encounter" clauses
              count := 2
              [0 :fhir/type] := :fhir/Encounter
              [0 :id] := "0"
              [1 :fhir/type] := :fhir/Encounter
              [1 :id] := "2")

            (given (explain-type-query db "Encounter" clauses)
              :scan-type := :ordered
              [:scan-clauses count] := 1
              [:scan-clauses 0 :code] := "diagnosis:Condition.code")

            (testing "it is possible to start with the second Encounter"
              (given (pull-type-query db "Encounter" clauses "2")
                count := 1
                [0 :fhir/type] := :fhir/Encounter
                [0 :id] := "2")))

          (testing "with date parameter"
            (let [clauses [["diagnosis:Condition.code" "foo"]
                           ["date" "ge2015-01-01"]]]
              (given-type-query db "Encounter" clauses
                count := 2
                [0 :fhir/type] := :fhir/Encounter
                [0 :id] := "0"
                [1 :fhir/type] := :fhir/Encounter
                [1 :id] := "2")

              (given (explain-type-query db "Encounter" clauses)
                :scan-type := :ordered
                [:scan-clauses count] := 1
                [:scan-clauses 0 :code] := "diagnosis:Condition.code"
                [:seek-clauses count] := 1
                [:seek-clauses 0 :code] := "date")

              (testing "it is possible to start with the second Encounter"
                (given (pull-type-query db "Encounter" clauses "2")
                  count := 1
                  [0 :fhir/type] := :fhir/Encounter
                  [0 :id] := "2"))))

          (testing "with second token parameter"
            (let [clauses [["diagnosis:Condition.code" "foo"]
                           ["status" "finished"]]]
              (given-type-query db "Encounter" clauses
                count := 1
                [0 :fhir/type] := :fhir/Encounter
                [0 :id] := "2")

              (given (explain-type-query db "Encounter" clauses)
                :scan-type := :ordered
                [:scan-clauses count] := 2
                [:scan-clauses 0 :code] := "status"
                [:scan-clauses 1 :code] := "diagnosis:Condition.code"
                :seek-clauses :? empty?))))

        (testing "Encounter with bar Condition"
          (given-type-query db "Encounter" [["diagnosis:Condition.code" "bar"]]
            count := 1
            [0 :fhir/type] := :fhir/Encounter
            [0 :id] := "1")

          (testing "with date parameter"
            (given-type-query db "Encounter" [["diagnosis:Condition.code" "bar"]
                                              ["date" "ge2015-01-01"]]
              count := 1
              [0 :fhir/type] := :fhir/Encounter
              [0 :id] := "1"))

          (testing "with second token parameter"
            (given-type-query db "Encounter" [["diagnosis:Condition.code" "bar"]
                                              ["status" "finished"]]
              count := 1
              [0 :fhir/type] := :fhir/Encounter
              [0 :id] := "1")))

        (testing "search param foo is not found"
          (given (pull-type-query db "Encounter" [["foo.bar" "foo"]])
            ::anom/category := ::anom/not-found
            ::anom/message := "The search-param with code `foo` and type `Encounter` was not found."))

        (testing "search param bar is not found"
          (given (pull-type-query db "Encounter" [["diagnosis:Condition.bar" "foo"]])
            ::anom/category := ::anom/not-found
            ::anom/message := "The search-param with code `bar` and type `Condition` was not found."))

        (testing "diagnosis.code has ambiguous type"
          (given (pull-type-query db "Encounter" [["diagnosis.code" "foo"]])
            ::anom/category := ::anom/incorrect
            ::anom/message := "Ambiguous target types `Condition, Procedure` in the chain `diagnosis.code`. Please use a modifier to constrain the type."))

        (testing "class is not a reference search parameter"
          (given (pull-type-query db "Encounter" [["class.code" "foo"]])
            ::anom/category := ::anom/incorrect
            ::anom/message := "The search parameter with code `class` in the chain `class.code` must be of type reference but has type `token`."))

        (testing "chain with non-reference intermediate segment"
          (given (pull-type-query db "Encounter" [["diagnosis:Condition.code.system" "foo"]])
            ::anom/category := ::anom/incorrect
            ::anom/message := "The search parameter with code `code` in the chain `diagnosis:Condition.code.system` must be of type reference but has type `token`.")

          (given (pull-type-query db "Condition" [["encounter.type.system" "foo"]])
            ::anom/category := ::anom/incorrect
            ::anom/message := "The search parameter with code `type` in the chain `encounter.type.system` must be of type reference but has type `token`."))

        (testing "chain with ambiguous intermediate segment"
          (given (pull-type-query db "Encounter" [["diagnosis:Condition.subject.name" "foo"]])
            ::anom/category := ::anom/incorrect
            ::anom/message := "Ambiguous target types `Group, Patient` in the chain `diagnosis:Condition.subject.name`. Please use a modifier to constrain the type.")))))

  (testing "Encounter -> Condition -> Patient (3-hop chain)"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :name [#fhir/HumanName{:family #fhir/string "Foo"}]}]
        [:put {:fhir/type :fhir/Patient :id "1"
               :name [#fhir/HumanName{:family #fhir/string "Bar"}]}]
        [:put {:fhir/type :fhir/Condition :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:put {:fhir/type :fhir/Condition :id "1"
               :subject #fhir/Reference{:reference #fhir/string "Patient/1"}}]
        [:put {:fhir/type :fhir/Encounter :id "0"
               :diagnosis
               [{:fhir/type :fhir.Encounter/diagnosis
                 :condition
                 #fhir/Reference{:reference #fhir/string "Condition/0"}}]}]
        [:put {:fhir/type :fhir/Encounter :id "1"
               :diagnosis
               [{:fhir/type :fhir.Encounter/diagnosis
                 :condition
                 #fhir/Reference{:reference #fhir/string "Condition/1"}}]}]]]

      (with-db [db node]
        (testing "finds Encounter via 3-hop chain"
          (given (pull-type-query db "Encounter" [["diagnosis:Condition.patient.family" "Foo"]])
            count := 1
            [0 :fhir/type] := :fhir/Encounter
            [0 :id] := "0"))

        (testing "no match for non-existing leaf value"
          (given (pull-type-query db "Encounter" [["diagnosis:Condition.patient.family" "non-existing"]])
            count := 0))

        (testing "second name finds the other Encounter"
          (given (pull-type-query db "Encounter" [["diagnosis:Condition.patient.family" "Bar"]])
            count := 1
            [0 :id] := "1")))))

  (testing "Encounter -> Condition -> Patient (3-hop chain) with modifier on intermediate"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :name [#fhir/HumanName{:family #fhir/string "Foo"}]}]
        [:put {:fhir/type :fhir/Condition :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:put {:fhir/type :fhir/Encounter :id "0"
               :diagnosis
               [{:fhir/type :fhir.Encounter/diagnosis
                 :condition
                 #fhir/Reference{:reference #fhir/string "Condition/0"}}]}]]]

      (with-db [db node]
        (testing "subject:Patient disambiguates the ambiguous reference"
          (given (pull-type-query db "Encounter" [["diagnosis:Condition.subject:Patient.family" "Foo"]])
            count := 1
            [0 :id] := "0")))))

  (testing "Observation"
    (testing "one Patient"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/Patient :id "0"
                 :gender #fhir/code "male"}]
          [:put {:fhir/type :fhir/Observation :id "0"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
          [:put {:fhir/type :fhir/Observation :id "1"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

        (with-db [db node]
          (given-type-query db "Observation" [["patient.gender" "male"]]
            count := 2
            [0 :fhir/type] := :fhir/Observation
            [0 :id] := "0"
            [1 :fhir/type] := :fhir/Observation
            [1 :id] := "1"))))

    (testing "two Patients"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/Patient :id "0"
                 :gender #fhir/code "male"}]
          [:put {:fhir/type :fhir/Patient :id "1"
                 :gender #fhir/code "male"}]
          [:put {:fhir/type :fhir/Observation :id "0"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
          [:put {:fhir/type :fhir/Observation :id "1"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
          [:put {:fhir/type :fhir/Observation :id "2"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/1"}}]
          [:put {:fhir/type :fhir/Observation :id "3"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/1"}}]]]

        (with-db [db node]
          (given-type-query db "Observation" [["patient.gender" "male"]]
            count := 4
            [0 :fhir/type] := :fhir/Observation
            [0 :id] := "0"
            [1 :fhir/type] := :fhir/Observation
            [1 :id] := "1"
            [2 :fhir/type] := :fhir/Observation
            [2 :id] := "2"
            [3 :fhir/type] := :fhir/Observation
            [3 :id] := "3"))))

    (testing "three Patients"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/Patient :id "0"
                 :gender #fhir/code "male"}]
          [:put {:fhir/type :fhir/Patient :id "1"
                 :gender #fhir/code "male"}]
          [:put {:fhir/type :fhir/Patient :id "2"
                 :gender #fhir/code "male"}]
          [:put {:fhir/type :fhir/Observation :id "0"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
          [:put {:fhir/type :fhir/Observation :id "1"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
          [:put {:fhir/type :fhir/Observation :id "2"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/1"}}]
          [:put {:fhir/type :fhir/Observation :id "3"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/1"}}]
          [:put {:fhir/type :fhir/Observation :id "4"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/2"}}]
          [:put {:fhir/type :fhir/Observation :id "5"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/2"}}]]]

        (with-db [db node]
          (given-type-query db "Observation" [["patient.gender" "male"]]
            count := 6
            [0 :fhir/type] := :fhir/Observation
            [0 :id] := "0"
            [1 :fhir/type] := :fhir/Observation
            [1 :id] := "1"
            [2 :fhir/type] := :fhir/Observation
            [2 :id] := "2"
            [3 :fhir/type] := :fhir/Observation
            [3 :id] := "3"
            [4 :fhir/type] := :fhir/Observation
            [4 :id] := "4"
            [5 :fhir/type] := :fhir/Observation
            [5 :id] := "5"))))

    (testing "10001 Patients to disable optimizations"
      (with-system-data [{:blaze.db/keys [node]} config]
        [(forv [i (range 20002)]
           [:put {:fhir/type :fhir/Patient :id (str i)
                  :active (type/boolean (odd? i))}])
         [[:put {:fhir/type :fhir/Observation :id "0"
                 :status #fhir/code "final"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
          [:put {:fhir/type :fhir/Observation :id "1"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/1"}}]
          [:put {:fhir/type :fhir/Observation :id "2"
                 :status #fhir/code "final"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/2"}}]
          [:put {:fhir/type :fhir/Observation :id "3"
                 :status #fhir/code "final"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/3"}}]
          [:put {:fhir/type :fhir/Observation :id "4"
                 :status #fhir/code "final"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/4"}}]
          [:put {:fhir/type :fhir/Observation :id "5"
                 :status #fhir/code "final"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/5"}}]]]

        (with-db [db node]
          (let [clauses [["patient.active" "true"]]]
            (given-type-query db "Observation" clauses
              count := 3
              [0 :fhir/type] := :fhir/Observation
              [0 :id] := "1"
              [1 :fhir/type] := :fhir/Observation
              [1 :id] := "3"
              [2 :fhir/type] := :fhir/Observation
              [2 :id] := "5")

            (given (explain-type-query db "Observation" clauses)
              :scan-type := :unordered
              [:scan-clauses count] := 1
              [:scan-clauses 0 :code] := "patient.active"
              :seek-clauses :? empty?)

            (testing "it is possible to start with the second Observation"
              (given (pull-type-query db "Observation" clauses "3")
                count := 2
                [0 :fhir/type] := :fhir/Observation
                [0 :id] := "3"
                [1 :fhir/type] := :fhir/Observation
                [1 :id] := "5")))

          (testing "with other search params"
            (let [clauses [["status" "final"] ["patient.active" "true"]]]
              (given-type-query db "Observation" clauses
                count := 2
                [0 :fhir/type] := :fhir/Observation
                [0 :id] := "3"
                [1 :fhir/type] := :fhir/Observation
                [1 :id] := "5")

              (given (explain-type-query db "Observation" clauses)
                :scan-type := :ordered
                [:scan-clauses count] := 1
                [:scan-clauses 0 :code] := "status"
                [:seek-clauses count] := 1
                [:seek-clauses 0 :code] := "patient.active")

              (testing "it is possible to start with the second Observation"
                (given (pull-type-query db "Observation" clauses "5")
                  count := 1
                  [0 :fhir/type] := :fhir/Observation
                  [0 :id] := "5"))))))))

  (testing "DocumentReference"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/DocumentReference :id "111430"
               :identifier [#fhir/Identifier
                             {:system #fhir/uri "system-111302"
                              :value #fhir/string "value-111304"}]}]
        [:put {:fhir/type :fhir/DocumentReference :id "105551"
               :identifier [#fhir/Identifier
                             {:system #fhir/uri "system-111302"
                              :value #fhir/string "value-111304"}]
               :author [#fhir/Reference{:reference #fhir/string "Organization/105545"}]}]
        [:put {:fhir/type :fhir/DocumentReference :id "111917"
               :identifier [#fhir/Identifier
                             {:system #fhir/uri "system-111302"
                              :value #fhir/string "value-111304"}]
               :author [#fhir/Reference{:reference #fhir/string "Organization/111026"}]}]
        [:put {:fhir/type :fhir/DocumentReference :id "111020"
               :author [#fhir/Reference{:reference #fhir/string "Organization/111026"}]}]
        [:put {:fhir/type :fhir/DocumentReference :id "111206"
               :author [#fhir/Reference{:reference #fhir/string "Patient/111115"}]}]
        [:put {:fhir/type :fhir/Patient :id "111115"
               :identifier [#fhir/Identifier
                             {:system #fhir/uri "system-105539"
                              :value #fhir/string "value-105542"}]}]
        [:put {:fhir/type :fhir/Organization :id "105545"
               :identifier [#fhir/Identifier
                             {:system #fhir/uri "system-105539"
                              :value #fhir/string "value-105542"}]}]
        [:put {:fhir/type :fhir/Organization :id "111026"
               :identifier [#fhir/Identifier
                             {:system #fhir/uri "system-105539"
                              :value #fhir/string "value-111043"}]}]]]

      (with-db [db node]
        (given-type-query db "DocumentReference" [["author:Organization.identifier" "system-105539|value-105542"]]
          count := 1
          [0 :fhir/type] := :fhir/DocumentReference
          [0 :id] := "105551")

        (testing "as second clause"
          (given-type-query db "DocumentReference" [["identifier" "system-111302|value-111304"]
                                                    ["author:Organization.identifier" "system-105539|value-105542"]]
            count := 1
            [0 :fhir/type] := :fhir/DocumentReference
            [0 :id] := "105551")))))

  (testing "identifier with a colliding hash"
    (is (= (codec/v-hash "value-91896") (codec/v-hash "value-116129")))

    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :identifier [#fhir/Identifier{:value #fhir/string "value-91896"}]}]
        [:put {:fhir/type :fhir/Patient :id "1"
               :identifier [#fhir/Identifier{:value #fhir/string "value-116129"}]}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:put {:fhir/type :fhir/Observation :id "1"
               :subject #fhir/Reference{:reference #fhir/string "Patient/1"}}]]]

      (with-db [db node]
        (given-type-query db "Observation" [["subject:Patient.identifier" "value-91896"]]
          count := 1
          [0 :id] := "0")

        (testing "as second clause"
          (given-type-query db "Observation" [["_id" "0" "1"]
                                              ["subject:Patient.identifier" "value-91896"]]
            count := 1
            [0 :id] := "0"))))

    (testing "as seek clause"
      (with-system-data [{:blaze.db/keys [node]} config]
        [(into
          [[:put {:fhir/type :fhir/Patient :id "0"
                  :identifier [#fhir/Identifier{:value #fhir/string "value-91896"}]}]
           [:put {:fhir/type :fhir/Patient :id "1"
                  :identifier [#fhir/Identifier{:value #fhir/string "value-116129"}]}]
           [:put {:fhir/type :fhir/Observation :id "0"
                  :code #fhir/CodeableConcept{:coding [#fhir/Coding{:system #fhir/uri "system-145410" :code #fhir/code "code-145415"}]}
                  :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
           [:put {:fhir/type :fhir/Observation :id "1"
                  :code #fhir/CodeableConcept{:coding [#fhir/Coding{:system #fhir/uri "system-145410" :code #fhir/code "code-145415"}]}
                  :subject #fhir/Reference{:reference #fhir/string "Patient/1"}}]]
          (map (fn [i]
                 [:put {:fhir/type :fhir/Observation :id (str "other-" i)
                        :subject #fhir/Reference{:reference #fhir/string "Patient/1"}}]))
          (range 40))]

        (with-db [db node]
          (let [clauses [["code" "system-145410|code-145415"]
                         ["subject:Patient.identifier" "value-91896"]]]
            (given (explain-type-query db "Observation" clauses)
              [:scan-clauses count] := 1
              [:scan-clauses 0 :code] := "code"
              [:seek-clauses count] := 1
              [:seek-clauses 0 :code] := "subject:Patient.identifier")

            (given-type-query db "Observation" clauses
              count := 1
              [0 :id] := "0"))))))

  (testing "nested chain with a modifier at the end"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Library :id "0"
               :url #fhir/uri "http://example.com/library-121012"}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :focus [#fhir/Reference{:reference #fhir/string "Library/0"}]}]
        [:put {:fhir/type :fhir/Observation :id "1"
               :derivedFrom [#fhir/Reference{:reference #fhir/string "Observation/0"}]}]]]

      (with-db [db node]
        (given-type-query db "Observation" [["derived-from:Observation.focus:Library.url:below" "http://example.com/library-121012"]]
          count := 1
          [0 :id] := "1"))))

  (testing "invalid IDs"
    (with-system [{:blaze.db/keys [node]} config]
      (doseq [id [(apply str (repeat 65 "a")) "Ł" "a b" ""]
              [type code] [["Observation" "subject:Patient._id"]
                           ["Encounter" "diagnosis:Condition.subject:Patient._id"]]]
        (with-db [db node]
          (given (d/type-query db type [[code id]])
            ::anom/category := ::anom/incorrect
            ::anom/message := (format "Error in search parameter `%s`: Invalid resource id `%s`." code id)))))))

(deftest type-query-returns-all-iterators-test
  (testing "stopping early on a union of lists"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Patient :id "1"}]
        [:put {:fhir/type :fhir/Patient :id "2"}]
        [:put {:fhir/type :fhir/Patient :id "3"}]
        [:put {:fhir/type :fhir/List :id "0"
               :entry
               [{:fhir/type :fhir.List/entry
                 :item #fhir/Reference {:reference #fhir/string "Patient/0"}}
                {:fhir/type :fhir.List/entry
                 :item #fhir/Reference {:reference #fhir/string "Patient/1"}}]}]
        [:put {:fhir/type :fhir/List :id "1"
               :entry
               [{:fhir/type :fhir.List/entry
                 :item #fhir/Reference {:reference #fhir/string "Patient/2"}}
                {:fhir/type :fhir.List/entry
                 :item #fhir/Reference {:reference #fhir/string "Patient/3"}}]}]]]

      (with-db [db node]
        (given (coll/first (d/type-query db "Patient" [["_list" "0" "1"]]))
          :id := "0")

        (is (zero? (dtu/num-borrowed-iterators db))))))

  (testing "chained search with more references than handled in ordered mode"
    (with-system-data [{:blaze.db/keys [node]} config]
      [(conj
        (mapv
         (fn [i] [:put {:fhir/type :fhir/Patient :id (str i) :gender #fhir/code "male"}])
         (range 10100))
        [:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference {:reference #fhir/string "Patient/0"}}])]

      (with-db [db node]
        (given (vec (d/type-query db "Observation" [["subject:Patient.gender" "male"]]))
          count := 1
          [0 :id] := "0")

        (is (zero? (dtu/num-borrowed-iterators db)))))))

(defn- patient-w-identifier [i]
  {:fhir/type :fhir/Patient :id (str i)
   :identifier [(type/identifier {:value (type/string (str i))})]})

(deftest ^:slow type-query-identifier-non-matching-test
  (log/set-min-level! :info)
  (st/unstrument)
  (testing "doesn't return non-matching resources"
    (let [test-size 200000]
      (with-system-data [{:blaze.db/keys [node]} config]
        [(mapv (fn [i] [:create (patient-w-identifier i)]) (range test-size))]

        (with-db [db node]
          (is (every?
               #(= 1 @(d/count-query db (d/compile-type-query node "Patient" [["identifier" (str %)]])))
               (range test-size))))))))

(deftest type-query-identifier-test
  (testing "works with non-unique identifiers"
    (doseq [system [nil #fhir/uri "foo"]]
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/Patient :id "0"
                 :active #fhir/boolean true
                 :identifier
                 [(type/identifier {:system system :value #fhir/string "0"})]}]
          [:put {:fhir/type :fhir/Patient :id "1"
                 :active #fhir/boolean true
                 :identifier
                 [(type/identifier {:system system :value #fhir/string "0"})]}]
          [:put {:fhir/type :fhir/Patient :id "2"
                 :active #fhir/boolean true
                 :identifier
                 [(type/identifier {:system system :value #fhir/string "0"})]}]]]

        (with-db [db node]
          (doseq [value (if system ["0" "foo|0"] ["0" "|0"])]
            (given-type-query db "Patient" [["identifier" value]]
              count := 3
              [0 :id] := "0"
              [1 :id] := "1"
              [2 :id] := "2")

            (testing "it is possible to start with the second patient"
              (given (pull-type-query db "Patient" [["identifier" value]] "1")
                count := 2
                [0 :id] := "1"
                [1 :id] := "2"))

            (testing "as second clause"
              (given-type-query db "Patient" [["active" "true"]
                                              ["identifier" value]]
                count := 3
                [0 :id] := "0"
                [1 :id] := "1"
                [2 :id] := "2")))))))

  (testing "system search"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :active #fhir/boolean true
               :identifier
               [#fhir/Identifier{:system #fhir/uri "system-115849"}]}]
        [:put {:fhir/type :fhir/Patient :id "1"
               :active #fhir/boolean true
               :identifier
               [#fhir/Identifier{:system #fhir/uri "system-115849"}]}]]]

      (with-db [db node]
        (given-type-query db "Patient" [["identifier" "system-115849|"]]
          count := 2
          [0 :id] := "0"
          [1 :id] := "1")

        (testing "it is possible to start with the second patient"
          (given (pull-type-query db "Patient" [["identifier" "system-115849|"]] "1")
            count := 1
            [0 :id] := "1"))

        (testing "as second clause"
          (given-type-query db "Patient" [["active" "true"] ["identifier" "system-115849|"]]
            count := 2
            [0 :id] := "0"
            [1 :id] := "1")))))

  (testing "doesn't find the Observation with identifier with hash collision"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Observation :id "0"
               :identifier
               [#fhir/Identifier{:value #fhir/string "2404351199702_20240422094702_DELTA-HE"}]}]]]

      (with-db [db node]
        (is (empty? (pull-type-query db "Observation" [["identifier" "2410301332030_20241009113701_FDP-D"]])))))

    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Observation :id "0"
               :identifier
               [#fhir/Identifier{:value #fhir/string "2404351199702_20240422094702_DELTA-HE"}]}]]
       [[:put {:fhir/type :fhir/Observation :id "1"
               :identifier
               [#fhir/Identifier{:value #fhir/string "2404351199702_20240422094702_DELTA-HE"}]}]]]

      (with-db [db node]
        (is (empty? (pull-type-query db "Observation" [["identifier" "2410301332030_20241009113701_FDP-D"]] "1")))))

    (testing "as second clause"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/Observation :id "0"
                 :status #fhir/code "final"
                 :identifier
                 [#fhir/Identifier{:value #fhir/string "2404351199702_20240422094702_DELTA-HE"}]}]]]

        (with-db [db node]
          (is (empty? (pull-type-query db "Observation" [["status" "final"]
                                                         ["identifier" "2410301332030_20241009113701_FDP-D"]])))))))

  (testing "finding multiple patients"
    (with-system-data [{:blaze.db/keys [node]} config]
      (for [id (range 10)]
        [[:put {:fhir/type :fhir/Patient :id (str id)
                :identifier [(type/identifier {:value (type/string (format "pat-%d" id))})]}]])

      (with-db [db node]
        (let [clauses [["identifier" "pat-2" "pat-4" "pat-8"]]]
          (given-type-query db "Patient" clauses
            count := 3
            [0 :id] := "2"
            [1 :id] := "4"
            [2 :id] := "8")

          (testing "it is possible to start with the second patient"
            (given (pull-type-query db "Patient" clauses "4")
              count := 2
              [0 :id] := "4"
              [1 :id] := "8")))))))

(deftest type-query-tag-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put {:fhir/type :fhir/Patient :id "0"
             :meta #fhir/Meta{:tag [#fhir/Coding{:code #fhir/code "code-084033"}]}}]
      [:put {:fhir/type :fhir/Patient :id "1"}]
      [:put {:fhir/type :fhir/Patient :id "2"
             :meta #fhir/Meta{:tag [#fhir/Coding{:code #fhir/code "code-084517"}]}}]]]

    (with-db [db node]
      (given-type-query db "Patient" [["_tag" "code-084033"]]
        count := 1
        [0 :id] := "0")

      (given-type-query db "Patient" [["_tag" "code-084517"]]
        count := 1
        [0 :id] := "2"))))

(deftest type-query-security-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put {:fhir/type :fhir/Patient :id "0"
             :meta #fhir/Meta{:security [#fhir/Coding{:system #fhir/uri "system-100958" :code #fhir/code "code-101003"}]}}]
      [:put {:fhir/type :fhir/Patient :id "1"}]
      [:put {:fhir/type :fhir/Patient :id "2"
             :meta #fhir/Meta{:security [#fhir/Coding{:system #fhir/uri "system-100958" :code #fhir/code "code-101010"}]}}]]]

    (with-db [db node]
      (given-type-query db "Patient" [["_security" "system-100958|code-101003"]]
        count := 1
        [0 :id] := "0")

      (given-type-query db "Patient" [["_security" "system-100958|code-101010"]]
        count := 1
        [0 :id] := "2"))))

(deftest type-query-source-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put {:fhir/type :fhir/Patient :id "0"
             :meta #fhir/Meta{:source #fhir/uri "source-101439"}}]
      [:put {:fhir/type :fhir/Patient :id "1"}]
      [:put {:fhir/type :fhir/Patient :id "2"
             :meta #fhir/Meta{:source #fhir/uri "source-101448"}}]]]

    (with-db [db node]
      (given-type-query db "Patient" [["_source" "source-101439"]]
        count := 1
        [0 :id] := "0")

      (given-type-query db "Patient" [["_source" "source-101448"]]
        count := 1
        [0 :id] := "2"))))

(deftest type-query-id-prefix-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put {:fhir/type :fhir/Patient :id "x"}]
      [:put {:fhir/type :fhir/Patient :id "xa"}]
      [:put {:fhir/type :fhir/Patient :id "xb"}]
      [:put {:fhir/type :fhir/Observation :id "0"
             :subject #fhir/Reference{:reference #fhir/string "Patient/xa"}}]
      [:put {:fhir/type :fhir/Observation :id "1"
             :subject #fhir/Reference{:reference #fhir/string "Patient/xb"}}]
      [:put {:fhir/type :fhir/Observation :id "2"
             :subject #fhir/Reference{:reference #fhir/string "Patient/xb"}}]]]

    (with-db [db node]
      (testing "doesn't find patients with a prefix of the queried reference"
        (doseq [clause [["subject" "Patient/x"] ["patient" "x"]]]
          (given-type-query db "Observation" [clause]
            count := 0)))

      (doseq [clause [["subject" "Patient/xa"] ["patient" "xa"]]]
        (given-type-query db "Observation" [clause]
          count := 1))

      (doseq [clause [["subject" "Patient/xb"] ["patient" "xb"]]]
        (given-type-query db "Observation" [clause]
          count := 2
          [0 :id] := "1"
          [1 :id] := "2")

        (testing "it is possible to start with the second observation"
          (given (pull-type-query db "Observation" [clause] "2")
            count := 1
            [0 :id] := "2"))))))

(deftest type-query-reference-id-prefix-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [(into
      [[:put {:fhir/type :fhir/Patient :id "x"}]
       [:put {:fhir/type :fhir/Patient :id "xa"}]
       [:put {:fhir/type :fhir/Observation :id "0"
              :code
              #fhir/CodeableConcept
               {:coding
                [#fhir/Coding
                  {:system #fhir/uri "http://loinc.org"
                   :code #fhir/code "94564-2"}]}
              :subject #fhir/Reference{:reference #fhir/string "Patient/xa"}}]]
      ;; the other observations make the estimated scan sizes of the reference
      ;; clauses to both patients so large, that they are used as matchers
      ;; instead of being scanned
      (for [[patient-id ids] [["x" (range 1 21)] ["xa" (range 21 41)]]
            id ids]
        [:put {:fhir/type :fhir/Observation :id (str id)
               :subject (literal-ref (str "Patient/" patient-id))}]))]

    (with-db [db node]
      (testing "doesn't find observations referencing a patient whose id starts with the queried id"
        (doseq [ref-clause [["subject" "Patient/x"] ["patient" "x"]]
                :let [clauses [["code" "94564-2"] ref-clause]]]
          (given-type-query db "Observation" clauses
            count := 0)

          (given (explain-type-query db "Observation" clauses)
            [:scan-clauses 0 :code] := "code"
            [:seek-clauses 0 :code] := (first ref-clause))

          (testing "in a type matcher"
            (let [matcher (d/compile-type-matcher db "Observation" [ref-clause])]
              (is (false? (d/matches? db matcher (d/resource-handle db "Observation" "0")))))))

        (testing "in a compartment query"
          (is (empty? (pull-compartment-query db "Patient" "x" "Observation"
                                              [["code" "94564-2"]])))))

      (testing "finds the observation referencing the queried patient"
        (doseq [ref-clause [["subject" "Patient/xa"] ["patient" "xa"]]
                :let [clauses [["code" "94564-2"] ref-clause]]]
          (given-type-query db "Observation" clauses
            count := 1
            [0 :id] := "0")

          (given (explain-type-query db "Observation" clauses)
            [:scan-clauses 0 :code] := "code"
            [:seek-clauses 0 :code] := (first ref-clause))

          (testing "in a type matcher"
            (let [matcher (d/compile-type-matcher db "Observation" [ref-clause])]
              (is (true? (d/matches? db matcher (d/resource-handle db "Observation" "0")))))))

        (testing "in a compartment query"
          (given (pull-compartment-query db "Patient" "xa" "Observation"
                                         [["code" "94564-2"]])
            count := 1
            [0 :id] := "0"))))))

(deftest type-query-string-prefix-start-id-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put {:fhir/type :fhir/Patient :id "0"
             :name [#fhir/HumanName{:family #fhir/string "aa"}]}]
      [:put {:fhir/type :fhir/Patient :id "1"
             :name [#fhir/HumanName{:family #fhir/string "ab"}]}]
      [:put {:fhir/type :fhir/Patient :id "2"
             :name [#fhir/HumanName{:family #fhir/string "ac"}
                    #fhir/HumanName{:family #fhir/string "b"}]}]
      [:put {:fhir/type :fhir/Patient :id "3"
             :name [#fhir/HumanName{:family #fhir/string "ba"}]}]]]

    (with-db [db node]
      (testing "a start resource with a longer value than the query value"
        (given (pull-type-query db "Patient" [["family" "a"]] "1")
          count := 2
          [0 :id] := "1"
          [1 :id] := "2"))

      (testing "a start resource with a non-matching first value"
        (given (pull-type-query db "Patient" [["family" "b"]] "2")
          count := 2
          [0 :id] := "2"
          [1 :id] := "3")))))

(deftest type-query-string-prefix-start-id-multiple-matching-values-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put {:fhir/type :fhir/Patient :id "0"
             :name [#fhir/HumanName{:family #fhir/string "aa"}
                    #fhir/HumanName{:family #fhir/string "ac"}]}]
      [:put {:fhir/type :fhir/Patient :id "1"
             :name [#fhir/HumanName{:family #fhir/string "ab"}
                    #fhir/HumanName{:family #fhir/string "ae"}]}]
      [:put {:fhir/type :fhir/Patient :id "2"
             :name [#fhir/HumanName{:family #fhir/string "ab"}]}]
      [:put {:fhir/type :fhir/Patient :id "3"
             :name [#fhir/HumanName{:family #fhir/string "ad"}]}]]
     ;; the index entry of the first version of patient 3 stays
     [[:put {:fhir/type :fhir/Patient :id "3"
             :name [#fhir/HumanName{:family #fhir/string "b"}]}]]]

    (with-db [db node]
      (testing "starting at a result returns the remaining results"
        (is (= ["0" "1" "2"] (check-start-ids db "Patient" [["family" "a"]])))))))

(defn- patient-with-family [id family]
  {:fhir/type :fhir/Patient :id id
   :name [(type/human-name {:family (type/string family)})]})

(deftest type-query-string-start-id-long-ids-test
  (let [id-0 (apply str (repeat 50 "a"))
        id-1 (str id-0 "0")]
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put (patient-with-family id-0 "a")]
        [:put (patient-with-family id-1 "a")]]]

      (with-db [db node]
        (testing "starting at a result returns the remaining results"
          (testing "the size of the shorter id sorts after the last char of the longer id"
            (is (= [id-1 id-0] (check-start-ids db "Patient" [["family" "a"]])))))))))

(defn- size-char-id-pairs
  "Returns pairs of ids where the second id continues the first one with the
  character of its size byte.

  Whether the second id sorts between the seek key of the first id and its
  entry depends on the hash of the first id, so several pairs are returned.
  The ids start with `c` (default `b`)."
  ([]
   (size-char-id-pairs \b))
  ([c]
   (for [k (range 8)
         :let [id-0 (str (apply str (repeat 49 c)) k)]]
     [id-0 (str id-0 (char (count id-0)))])))

(deftest type-query-string-start-id-long-ids-size-char-test
  (let [id-pairs (size-char-id-pairs)]
    (with-system-data [{:blaze.db/keys [node]} config]
      [(into []
             (comp (map-indexed
                    (fn [k [id-0 id-1]]
                      [[:put (patient-with-family id-0 (str "f" k))]
                       [:put (patient-with-family id-1 (str "f" k))]]))
                   cat)
             id-pairs)]

      (with-db [db node]
        (testing "the next char of the longer id is the size of the shorter id"
          (doseq [[k id-pair] (map-indexed vector id-pairs)]
            (testing (str "family f" k)
              (testing "starting at a result returns the remaining results"
                (is (= (set id-pair)
                       (set (check-start-ids db "Patient"
                                             [["family" (str "f" k)]]))))))))))))

(defn- patient-with-identifier [id value]
  {:fhir/type :fhir/Patient :id id
   :identifier [(type/identifier {:value (type/string value)})]})

(deftest type-query-token-start-id-long-ids-size-char-test
  (let [id-pairs (size-char-id-pairs)]
    (with-system-data [{:blaze.db/keys [node]} config]
      [(into []
             (comp (map-indexed
                    (fn [k [id-0 id-1]]
                      [[:put (patient-with-identifier id-0 (str "i" k))]
                       [:put (patient-with-identifier id-1 (str "i" k))]]))
                   cat)
             id-pairs)]

      (with-db [db node]
        (testing "the next char of the longer id is the size of the shorter id"
          (doseq [[k id-pair] (map-indexed vector id-pairs)]
            (testing (str "identifier i" k)
              (testing "starting at a result returns the remaining results"
                (is (= (set id-pair)
                       (set (check-start-ids db "Patient"
                                             [["identifier" (str "i" k)]]))))))))))))

(deftest type-query-token-start-id-long-ids-size-char-several-values-test
  (let [id-pairs (size-char-id-pairs)]
    (with-system-data [{:blaze.db/keys [node]} config]
      [(into []
             (comp (map-indexed
                    (fn [k [id-0 id-1]]
                      [[:put (patient-with-identifier id-0 (str "i" k))]
                       [:put (patient-with-identifier id-1 (str "j" k))]]))
                   cat)
             id-pairs)]

      (with-db [db node]
        (testing "the ids have different values"
          (doseq [[k [id-0 :as id-pair]] (map-indexed vector id-pairs)
                  :let [clauses [["identifier" (str "i" k) (str "j" k)]]]]
            (testing (str "identifier i" k " or j" k)
              (is (= id-pair (mapv :id (pull-type-query db "Patient" clauses))))

              (testing "starting at the shorter id returns both"
                (is (= id-pair (mapv :id (pull-type-query db "Patient" clauses id-0))))))))))))

(defn- observation-with-subject [id patient-id]
  {:fhir/type :fhir/Observation :id id
   :subject (type/reference {:reference (type/string (str "Patient/" patient-id))})})

(deftest type-query-chained-start-id-long-ids-size-char-test
  (let [id-pairs (size-char-id-pairs)
        same-target-id-pairs (size-char-id-pairs \c)]
    (with-system-data [{:blaze.db/keys [node]} config]
      [(into []
             (comp (map-indexed
                    (fn [k [[id-0 id-1] [id-2 id-3]]]
                      [[:put (patient-with-family (str "pa" k) (str "f" k))]
                       [:put (patient-with-family (str "pb" k) (str "f" k))]
                       [:put (patient-with-family (str "pc" k) (str "g" k))]
                       [:put (observation-with-subject id-0 (str "pa" k))]
                       [:put (observation-with-subject id-1 (str "pb" k))]
                       [:put (observation-with-subject id-2 (str "pc" k))]
                       [:put (observation-with-subject id-3 (str "pc" k))]]))
                   cat)
             (map vector id-pairs same-target-id-pairs))]

      (with-db [db node]
        (testing "the ids reference different targets"
          (doseq [[k [id-0 :as id-pair]] (map-indexed vector id-pairs)
                  :let [clauses [["subject:Patient.family" (str "f" k)]]]]
            (testing (str "family f" k)
              (is (= id-pair (mapv :id (pull-type-query db "Observation" clauses))))

              (testing "starting at the shorter id returns both"
                (is (= id-pair (mapv :id (pull-type-query db "Observation" clauses id-0))))))))

        (testing "the ids reference the same target"
          (doseq [[k id-pair] (map-indexed vector same-target-id-pairs)]
            (testing (str "family g" k)
              (testing "starting at a result returns the remaining results"
                (is (= (set id-pair)
                       (set (check-start-ids db "Observation"
                                             [["subject:Patient.family" (str "g" k)]]))))))))))))

(deftest type-query-string-start-id-resource-handle-cache-test
  (with-system-data [{:blaze.db/keys [node resource-handle-cache]} config]
    [[[:create (patient-with-family "0" "a")]
      [:create (patient-with-family "1" "a")]
      [:create (patient-with-family "2" "a")]]]

    (with-db [db node]
      (is (= ["1" "2"] (mapv :id (pull-type-query db "Patient" [["family" "a"]]
                                                  "1"))))

      (testing "the resource following the start resource is looked up only once"
        (is (nil? (rhc/get resource-handle-cache (codec/tid "Patient") "2"
                           (d/t db))))))))

(defn- patient-with-families [id & families]
  {:fhir/type :fhir/Patient :id id
   :name (mapv #(type/human-name {:family (type/string %)}) families)})

(deftest type-query-string-start-id-nul-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put (patient-with-families "z" "a" "a\u0000b")]
      [:put (patient-with-families "y" "a")]]]

    (with-db [db node]
      (testing "a null char after a value doesn't change the first value"
        (testing "starting at a result returns the remaining results"
          (is (= ["y" "z"] (check-start-ids db "Patient" [["family" "a"]]))))))))

(deftest type-query-string-multiple-values-start-id-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put (patient-with-families "0" "aa" "b")]
      [:put (patient-with-families "1" "ab")]
      [:put (patient-with-families "2" "ba")]
      [:put (patient-with-families "3" "ac")]
      [:put (patient-with-families "4" "c")]]
     ;; the index entry of the first version of patient 3 stays
     [[:put (patient-with-families "3" "bb")]]]

    (with-db [db node]
      (doseq [[values ids] [[["a" "b"] ["0" "1" "2" "3"]]
                            [["b" "a"] ["0" "1" "2" "3"]]
                            [["a" "ab"] ["0" "1"]]
                            [["ab" "a"] ["0" "1"]]
                            [["b" "bb" "c"] ["0" "2" "3" "4"]]]]
        (let [clauses [(into ["family"] values)]]
          (testing (str "values " values)
            (testing "starting at a result returns the remaining results"
              (is (= ids (check-start-ids db "Patient" clauses))))

            (is (= (count ids) (count-type-query db "Patient" clauses)))))))))

(deftest type-query-string-start-id-not-found-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put (patient-with-family "0" "a")]
      [:put (patient-with-family "1" "a")]
      [:put (patient-with-family "2" "b")]]
     [[:delete "Patient" "1"]]]

    (with-db [db node]
      (doseq [start-id ["1" "2" "3"]]
        (testing (str "start id " start-id)
          (is (empty? (pull-type-query db "Patient" [["family" "a"]] start-id))))))))

(defn- combo-quantity-observation
  "Returns an Observation with `id` having the first of `values` as value and
  the remaining as component values."
  [id [value & component-values]]
  {:fhir/type :fhir/Observation :id id
   :value (type/quantity {:value (type/decimal value)})
   :component
   (mapv
    (fn [value]
      {:fhir/type :fhir.Observation/component
       :code #fhir/CodeableConcept{:text #fhir/string "foo"}
       :value (type/quantity {:value (type/decimal value)})})
    component-values)})

(deftest type-query-quantity-start-id-multiple-matching-values-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put (combo-quantity-observation "0" [3M 7M])]
      [:put (combo-quantity-observation "1" [6M])]
      [:put (combo-quantity-observation "2" [4M 8M])]
      [:put (combo-quantity-observation "3" [5M 5.04M])]
      [:put (combo-quantity-observation "4" [5.02M])]]]

    (with-db [db node]
      (doseq [value ["ge5" "gt5" "le6" "lt6" "eq5" "5"]]
        (testing value
          (testing "starting at a result returns the remaining results"
            (check-start-ids db "Observation" [["combo-value-quantity" value]])))))))

;; In the following tests, a version has a value equal to the bound of a
;; comparison and another value satisfying it. The _id clause makes the query
;; match the comparison instead of scanning it.

(defn- type-query-ids [db type clauses]
  (mapv :id (pull-type-query db type clauses)))

(deftest type-query-quantity-matcher-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put (combo-quantity-observation "0" [5M 7M])]
      [:put (combo-quantity-observation "1" [5M 3M])]
      [:put (combo-quantity-observation "2" [5M])]
      [:put {:fhir/type :fhir/DiagnosticReport :id "0"
             :result [#fhir/Reference{:reference #fhir/string "Observation/0"}]}]
      [:put {:fhir/type :fhir/DiagnosticReport :id "1"
             :result [#fhir/Reference{:reference #fhir/string "Observation/1"}]}]
      [:put {:fhir/type :fhir/DiagnosticReport :id "2"
             :result [#fhir/Reference{:reference #fhir/string "Observation/2"}]}]]]

    (with-db [db node]
      (doseq [[value ids] [["gt5" ["0"]] ["lt5" ["1"]]]]
        (testing value
          (testing "matched"
            (is (= ids (type-query-ids db "Observation" [["_id" "0" "1" "2"]
                                                         ["combo-value-quantity" value]]))))

          (testing "chained"
            (is (= ids (type-query-ids db "DiagnosticReport" [["result:Observation.combo-value-quantity" value]])))))))))

(defn- timed-medication-request [id & events]
  {:fhir/type :fhir/MedicationRequest :id id
   :dosageInstruction
   [(type/dosage {:timing (type/timing {:event (vec events)})})]})

(defn- medication-administration [id request-id]
  {:fhir/type :fhir/MedicationAdministration :id id
   :request (type/reference {:reference (type/string (str "MedicationRequest/" request-id))})})

;; In the following test, the matching date of a version isn't its smallest
;; date.

(deftest type-query-date-matcher-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put (timed-medication-request "0" #fhir/dateTime #system/date-time "2020"
                                      #fhir/dateTime #system/date-time "2022")]
      [:put (timed-medication-request "1" #fhir/dateTime #system/date-time "2020")]
      [:put (medication-administration "0" "0")]
      [:put (medication-administration "1" "1")]]]

    (with-db [db node]
      (doseq [value ["eq2022" "gt2021" "ge2021" "sa2021" "ap2022"]]
        (testing value
          (testing "matched"
            (is (= ["0"] (type-query-ids db "MedicationRequest" [["_id" "0" "1"]
                                                                 ["date" value]]))))

          (testing "chained"
            (is (= ["0"] (type-query-ids db "MedicationAdministration" [["request:MedicationRequest.date" value]])))))))))

(deftest type-query-quantity-multiple-values-start-id-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put (combo-quantity-observation "0" [3M 7M])]
      [:put (combo-quantity-observation "1" [6M])]
      [:put (combo-quantity-observation "2" [4M 8M])]
      [:put (combo-quantity-observation "3" [5M 5.04M])]
      [:put (combo-quantity-observation "4" [9M])]]
     ;; the index entry of the first version of observation 4 stays
     [[:put (combo-quantity-observation "4" [2M])]]]

    (with-db [db node]
      (doseq [[values ids] [[["ge5" "le7"] ["4" "0" "2" "3" "1"]]
                            [["le7" "ge5"] ["4" "0" "2" "3" "1"]]
                            [["ge8" "lt4"] ["4" "0" "2"]]
                            [["gt7" "lt3" "4"] ["4" "2"]]
                            [["5" "6"] ["3" "1"]]]]
        (let [clauses [(into ["combo-value-quantity"] values)]]
          (testing (str "values " values)
            (testing "starting at a result returns the remaining results"
              (is (= ids (check-start-ids db "Observation" clauses))))

            (is (= (count ids) (count-type-query db "Observation" clauses)))))))))

(defn- quantity-observation [id value code]
  {:fhir/type :fhir/Observation :id id
   :value (type/quantity {:value (type/decimal value) :code (type/code code)})})

(deftest type-query-quantity-multiple-units-start-id-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put (quantity-observation "0" 5M "mg")]
      [:put (quantity-observation "1" 4M "g")]
      [:put (quantity-observation "2" 3M "g")]
      [:put (quantity-observation "3" 5M "g")]]]

    (with-db [db node]
      (let [clauses [["value-quantity" "5|mg" "ge4|g"]]]
        (testing "starting at a result returns the remaining results"
          (is (= ["0" "1" "3"] (sort (check-start-ids db "Observation" clauses)))))))))

(defn- risk-assessment [id & probabilities]
  {:fhir/type :fhir/RiskAssessment :id id
   :prediction
   (mapv
    (fn [probability]
      {:fhir/type :fhir.RiskAssessment/prediction
       :probability (type/decimal probability)})
    probabilities)})

(deftest type-query-number-start-id-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put (risk-assessment "0" 0.3M 0.7M)]
      [:put (risk-assessment "1" 0.6M)]
      [:put (risk-assessment "2" 0.4M 0.8M)]
      [:put (risk-assessment "3" 0.5M)]
      [:put (risk-assessment "4" 0.9M)]]
     ;; the index entry of the first version of risk assessment 4 stays
     [[:put (risk-assessment "4" 0.2M)]]]

    (with-db [db node]
      (doseq [[values ids] [[["ge0.5"] ["3" "1" "0" "2"]]
                            [["gt0.5"] ["1" "0" "2"]]
                            [["le0.5"] ["4" "0" "2" "3"]]
                            [["lt0.5"] ["4" "0" "2"]]
                            [["0.5"] ["3"]]
                            [["ge0.7" "lt0.4"] ["4" "0" "2"]]]]
        (let [clauses [(into ["probability"] values)]]
          (testing (str "values " values)
            (testing "starting at a result returns the remaining results"
              (is (= ids (check-start-ids db "RiskAssessment" clauses))))

            (is (= (count ids) (count-type-query db "RiskAssessment" clauses)))))))))

;; The following tests page through search params with at most one value per
;; version, which the value scan outputs without a walk over the values of
;; versions.

(deftest type-query-number-matcher-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put (risk-assessment "0" 0.5M 0.7M)]
      [:put (risk-assessment "1" 0.5M 0.3M)]
      [:put (risk-assessment "2" 0.5M)]]]

    (with-db [db node]
      (doseq [[value ids] [["gt0.5" ["0"]] ["lt0.5" ["1"]]]]
        (testing value
          (is (= ids (type-query-ids db "RiskAssessment" [["_id" "0" "1" "2"]
                                                          ["probability" value]]))))))))

(defn- effective-observation [id effective]
  {:fhir/type :fhir/Observation :id id :effective effective})

(deftest type-query-date-single-value-start-id-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put (effective-observation "0" #fhir/dateTime #system/date-time "2020-01-01")]
      [:put (effective-observation "1" #fhir/dateTime #system/date-time "2021-01-01")]
      [:put (effective-observation "2" #fhir/dateTime #system/date-time "2019-01-01")]
      [:put (effective-observation "3" #fhir/dateTime #system/date-time "2024-01-01")]
      [:put (effective-observation "4" #fhir/dateTime #system/date-time "2021-06-01")]]
     ;; the index entry of the first version of observation 3 stays
     [[:put (effective-observation "3" #fhir/dateTime #system/date-time "2018-06-01")]]]

    (with-db [db node]
      (doseq [[values ids] [[["ge2020"] ["0" "1" "4"]]
                            [["lt2021"] ["3" "2" "0"]]
                            [["eq2021" "eq2019"] ["2" "1" "4"]]
                            [["lt2020" "ge2024"] ["3" "2"]]
                            [["ge2020" "le2021"] ["3" "2" "0" "1" "4"]]]]
        (let [clauses [(into ["date"] values)]]
          (testing (str "values " values)
            (testing "starting at a result returns the remaining results"
              (is (= ids (check-start-ids db "Observation" clauses))))

            (is (= (count ids) (count-type-query db "Observation" clauses)))))))))

(defn- charge-item [id factor-override]
  {:fhir/type :fhir/ChargeItem :id id
   :factorOverride (type/decimal factor-override)})

(deftest type-query-number-single-value-start-id-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put (charge-item "0" 0.3M)]
      [:put (charge-item "1" 0.6M)]
      [:put (charge-item "2" 0.4M)]
      [:put (charge-item "3" 0.5M)]
      [:put (charge-item "4" 0.9M)]]
     ;; the index entry of the first version of charge item 4 stays
     [[:put (charge-item "4" 0.2M)]]]

    (with-db [db node]
      (doseq [[values ids] [[["ge0.5"] ["3" "1"]]
                            [["le0.5"] ["4" "0" "2" "3"]]
                            [["0.5"] ["3"]]
                            [["ge0.6" "lt0.4"] ["4" "0" "1"]]
                            [["ge0.3" "le0.5"] ["4" "0" "2" "3" "1"]]]]
        (let [clauses [(into ["factor-override"] values)]]
          (testing (str "values " values)
            (testing "starting at a result returns the remaining results"
              (is (= ids (check-start-ids db "ChargeItem" clauses))))

            (is (= (count ids) (count-type-query db "ChargeItem" clauses)))))))))

(deftest type-query-quantity-single-value-start-id-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put (quantity-observation "0" 3M "mg")]
      [:put (quantity-observation "1" 6M "mg")]
      [:put (quantity-observation "2" 4M "mg")]
      [:put (quantity-observation "3" 5M "mg")]
      [:put (quantity-observation "4" 9M "mg")]]
     ;; the index entry of the first version of observation 4 stays
     [[:put (quantity-observation "4" 2M "mg")]]]

    (with-db [db node]
      (doseq [[values ids] [[["ge5|mg"] ["3" "1"]]
                            [["ge6|mg" "lt4|mg"] ["4" "0" "1"]]
                            [["ge6" "lt4"] ["4" "0" "1"]]
                            [["ge3|mg" "le5|mg"] ["4" "0" "2" "3" "1"]]]]
        (let [clauses [(into ["value-quantity"] values)]]
          (testing (str "values " values)
            (testing "starting at a result returns the remaining results"
              (is (= ids (check-start-ids db "Observation" clauses))))

            (is (= (count ids) (count-type-query db "Observation" clauses)))))))))

(defn- account [id name]
  {:fhir/type :fhir/Account :id id :name (type/string name)})

(deftest type-query-string-single-value-start-id-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put (account "0" "ab")]
      [:put (account "1" "b")]
      [:put (account "2" "abb")]
      [:put (account "3" "ac")]
      [:put (account "4" "a")]]
     ;; the index entry of the first version of account 4 stays
     [[:put (account "4" "c")]]]

    (with-db [db node]
      (doseq [[values ids] [[["a"] ["0" "2" "3"]]
                            [["a" "c"] ["0" "2" "3" "4"]]
                            [["ab" "b"] ["0" "2" "1"]]
                            [["a" "ab"] ["0" "2" "3"]]]]
        (let [clauses [(into ["name"] values)]]
          (testing (str "values " values)
            (testing "starting at a result returns the remaining results"
              (is (= ids (check-start-ids db "Account" clauses))))

            (is (= (count ids) (count-type-query db "Account" clauses)))))))))

(defn- code-quantity-observation [id & code-values]
  {:fhir/type :fhir/Observation :id id
   :component
   (mapv
    (fn [[code value]]
      {:fhir/type :fhir.Observation/component
       :code (type/codeable-concept {:coding [(type/coding {:code (type/code code)})]})
       :value (type/quantity {:value (type/decimal value)})})
    code-values)})

(deftest type-query-composite-token-quantity-start-id-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put (code-quantity-observation "0" ["a" 3M] ["a" 7M])]
      [:put (code-quantity-observation "1" ["a" 6M] ["b" 1M])]
      [:put (code-quantity-observation "2" ["b" 4M] ["a" 8M])]
      [:put (code-quantity-observation "3" ["a" 5M])]]]

    (with-db [db node]
      (doseq [[values ids] [[["a$ge5"] ["3" "1" "0" "2"]]
                            [["a$lt7"] ["0" "3" "1"]]]]
        (let [clauses [(into ["component-code-value-quantity"] values)]]
          (testing (str "values " values)
            (testing "starting at a result returns the remaining results"
              (is (= ids (check-start-ids db "Observation" clauses)))))))

      (testing "values of two codes"
        (let [clauses [["component-code-value-quantity" "a$ge7" "b$lt5"]]]
          (testing "starting at a result returns the remaining results"
            (testing "the order of the codes depends on their hashes"
              (is (= ["0" "1" "2"] (sort (check-start-ids db "Observation" clauses)))))))))))

(deftest type-query-location-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put {:fhir/type :fhir/Location :id "0"
             :name #fhir/string "London"
             :status #fhir/code "suspended"
             :position
             {:fhir/type :fhir.Location/position
              :latitude #fhir/decimal 51.50722M
              :longitude #fhir/decimal -0.12750M}}]
      [:put {:fhir/type :fhir/Location :id "1"
             :name #fhir/string "Leipzig"
             :status #fhir/code "active"
             :position
             {:fhir/type :fhir.Location/position
              :latitude #fhir/decimal 51.3397M
              :longitude #fhir/decimal 12.3731M}}]
      [:put {:fhir/type :fhir/Location :id "2"
             :name #fhir/string "Jakarta"
             :status #fhir/code "active"
             :position
             {:fhir/type :fhir.Location/position
              :latitude #fhir/decimal -6.2M
              :longitude #fhir/decimal 106.8167M}}]]]

    (with-db [db node]
      (let [london-900km ["near" "51.50722|-0.12750|900"]
            london-florence-900km ["near" "51.50722|-0.12750|900" "43.77925|11.24626|900"]
            langsa-1550km ["near" "4.48|97.9633|1550"]
            in-leipzig ["near" "51.3396|12.3730|15|m"]]

        (given (explain-type-query db "Location" [in-leipzig])
          :scan-type := :ordered
          [:scan-clauses count] := 1
          [:scan-clauses 0 :code] := "near"
          :seek-clauses :? empty?)

        (testing "near"
          (testing "with unit"
            (given-type-query db "Location" [in-leipzig]
              count := 1
              [0 :name] := #fhir/string "Leipzig"))

          (testing "without unit"
            (given-type-query db "Location" [london-900km]
              count := 2
              [0 :name] := #fhir/string "London"
              [1 :name] := #fhir/string "Leipzig"))

          (testing "with more than one value"
            (given-type-query db "Location" [london-florence-900km]
              count := 2
              [0 :name] := #fhir/string "London"
              [1 :name] := #fhir/string "Leipzig"))

          (testing "it is possible to start with the second location"
            (given (pull-type-query db "Location" [london-900km] "1")
              count := 1
              [0 :name] := #fhir/string "Leipzig")

            (testing "with more than one value"
              (given (pull-type-query db "Location" [london-florence-900km] "1")
                count := 1
                [0 :name] := #fhir/string "Leipzig"))))

        (testing "status and near"
          (let [clauses [["status" "active"] langsa-1550km]]
            (given (pull-type-query db "Location" clauses)
              count := 1
              [0 :name] := #fhir/string "Jakarta"))

          (testing "with more than one value"
            (let [clauses [["status" "active"] london-florence-900km]]
              (given (pull-type-query db "Location" clauses)
                count := 1
                [0 :name] := #fhir/string "Leipzig")))

          (testing "with many values enforcing a seek for `near`"
            (with-system-data [{:blaze.db/keys [node]} config]
              [(into [[:put {:fhir/type :fhir/Location :id "0"
                             :name #fhir/string "London"
                             :status #fhir/code "suspended"
                             :position
                             {:fhir/type :fhir.Location/position
                              :latitude #fhir/decimal 51.50722M
                              :longitude #fhir/decimal -0.12750M}}]]
                     (map (fn [idx]
                            [:put {:fhir/type :fhir/Location :id (str (inc idx))
                                   :name #fhir/string "Leipzig"
                                   :status #fhir/code "active"
                                   :position
                                   {:fhir/type :fhir.Location/position
                                    :latitude #fhir/decimal 51.3397M
                                    :longitude #fhir/decimal 12.3731M}}]))
                     (range 100))]

              (with-db [db node]
                (let [clauses [["status" "suspended"] london-900km]]
                  (given (pull-type-query db "Location" clauses)
                    count := 1
                    [0 :name] := #fhir/string "London")

                  (given (explain-type-query db "Location" clauses)
                    :scan-type := :ordered
                    [:scan-clauses count] := 1
                    [:scan-clauses 0 :code] := "status"
                    [:seek-clauses count] := 1
                    [:seek-clauses 0 :code] := "near"))))))))))

(defn- patient-type-query? [x]
  (instance? PatientTypeQuery x))

(defn- pull-query [db query & args]
  @(d/pull-many db (vec (apply d/execute-query db query args))))

(defn- pull-compiled-compartment-query
  ([db query comp-id]
   @(d/pull-many db (vec (d/execute-compartment-query db query comp-id))))
  ([db query comp-id start-id]
   @(d/pull-many db (vec (d/execute-compartment-query db query comp-id start-id)))))

(deftest compile-type-query-test
  (testing "a node with one patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

      (testing "the patient can be found"
        (with-db [db node]
          (doseq [target [node db]]
            (given (pull-query db (d/compile-type-query target "Patient" [["active" "true"]]))
              count := 1
              [0 :fhir/type] := :fhir/Patient
              [0 :id] := "0"))))

      (testing "sort clause comes first"
        (with-db [db node]
          (doseq [target [node db]]
            (given (-> (d/compile-type-query target "Patient" [[:sort "_id" :asc]
                                                               ["active" "true"]])
                       (d/query-clauses))
              count := 2
              [0] := [:sort "_id" :asc]
              [1] := ["active" "true"]))))

      (testing "chained search param with modifier at its last segment"
        (with-db [db node]
          (doseq [target [node db]
                  clauses [[["subject:Patient.general-practitioner:Practitioner" "0"]]
                           [["encounter:Encounter.subject:Patient.general-practitioner:Practitioner" "0"]]]]
            (is (= clauses (d/query-clauses (d/compile-type-query target "Observation" clauses)))))))

      (testing "PatientTypeQuery"
        (testing "patient and code"
          (with-db [db node]
            (doseq [target [node db]
                    type ["Condition" "DiagnosticReport" "MedicationAdministration"
                          "MedicationRequest" "MedicationStatement" "Observation"
                          "Procedure"]
                    subjects [["Patient/0" "Patient/1"] ["0" "1"]]
                    clauses [[["code" "system|code"]
                              (into ["patient"] subjects)]
                             [(into ["patient"] subjects)
                              ["code" "system|code"]]]]
              (is (patient-type-query? (d/compile-type-query target type clauses))))))

        (testing "patient and category"
          (with-db [db node]
            (doseq [target [node db]
                    type ["Consent"]
                    subjects [["Patient/0" "Patient/1"] ["0" "1"]]]

              (let [clauses [["category" "system|code"]
                             (into ["patient"] subjects)]]
                (is (patient-type-query? (d/compile-type-query target type clauses)))))))

        (testing "patient and class"
          (with-db [db node]
            (doseq [target [node db]
                    type ["Encounter"]
                    subjects [["Patient/0" "Patient/1"] ["0" "1"]]]

              (let [clauses [["class" "system|code"]
                             (into ["patient"] subjects)]]
                (is (patient-type-query? (d/compile-type-query target type clauses)))))))

        (testing "patient and modality"
          (with-db [db node]
            (doseq [target [node db]
                    type ["ImagingStudy"]
                    subjects [["Patient/0" "Patient/1"] ["0" "1"]]]

              (let [clauses [["modality" "system|code"]
                             (into ["patient"] subjects)]]
                (is (patient-type-query? (d/compile-type-query target type clauses)))))))

        (testing "patient and type"
          (with-db [db node]
            (doseq [target [node db]
                    type ["Account" "Specimen"]
                    subjects [["Patient/0" "Patient/1"] ["0" "1"]]]

              (let [clauses [["type" "system|code"]
                             (into ["patient"] subjects)]]
                (is (patient-type-query? (d/compile-type-query target type clauses)))))))

        (testing "patient and status"
          (with-db [db node]
            (doseq [target [node db]
                    type ["Account" "Observation" "Specimen"]
                    status ["system|code" "code"]
                    subjects [["Patient/0" "Patient/1"] ["0" "1"]]]

              (let [clauses [["status" status]
                             (into ["patient"] subjects)]]
                (is (patient-type-query? (d/compile-type-query target type clauses)))))))

        (testing "subject and code"
          (with-db [db node]
            (doseq [target [node db]
                    type ["Condition" "DiagnosticReport" "MedicationAdministration"
                          "MedicationRequest" "MedicationStatement" "Observation"
                          "Procedure"]]

              (let [clauses [["code" "system|code"]
                             ["subject" "Patient/0" "Patient/1"]]]
                (is (patient-type-query? (d/compile-type-query target type clauses)))))))

        (testing "subject and class"
          (with-db [db node]
            (doseq [target [node db]
                    type ["Encounter"]]

              (let [clauses [["class" "system|code"]
                             ["subject" "Patient/0" "Patient/1"]]]
                (is (patient-type-query? (d/compile-type-query target type clauses)))))))

        (testing "subject and category"
          (with-db [db node]
            (doseq [target [node db]
                    type ["AdverseEvent"]]

              (let [clauses [["category" "system|code"]
                             ["subject" "Patient/0" "Patient/1"]]]
                (is (patient-type-query? (d/compile-type-query target type clauses)))))))

        (testing "subject and modality"
          (with-db [db node]
            (doseq [target [node db]
                    type ["ImagingStudy"]]

              (let [clauses [["modality" "system|code"]
                             ["subject" "Patient/0" "Patient/1"]]]
                (is (patient-type-query? (d/compile-type-query target type clauses)))))))

        (testing "subject and type"
          (with-db [db node]
            (doseq [target [node db]
                    type ["Account" "Specimen"]]

              (let [clauses [["type" "system|code"]
                             ["subject" "Patient/0" "Patient/1"]]]
                (is (patient-type-query? (d/compile-type-query target type clauses)))))))

        (testing "subject and status"
          (with-db [db node]
            (doseq [target [node db]
                    type ["Account" "Observation" "Specimen"]
                    status ["system|code" "code"]]

              (let [clauses [["status" status]
                             ["subject" "Patient/0" "Patient/1"]]]
                (is (patient-type-query? (d/compile-type-query target type clauses))))))))

      (testing "an unknown search-param errors"
        (with-db [db node]
          (doseq [target [node db]]
            (given (d/compile-type-query target "Patient" [["foo" "bar"]
                                                           ["active" "true"]])
              ::anom/category := ::anom/not-found
              ::anom/message := "The search-param with code `foo` and type `Patient` was not found."))))

      (testing "invalid date"
        (with-db [db node]
          (doseq [target [node db]]
            (given (d/compile-type-query target "Patient" [["birthdate" "invalid"]])
              ::anom/category := ::anom/incorrect
              ::anom/message := "Error in search parameter `birthdate`: Invalid date-time value `invalid`.")))))))

(deftest compile-type-query-lenient-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]
      [:put {:fhir/type :fhir/Patient :id "1"}]]]

    (testing "the patient can be found"
      (with-db [db node]
        (doseq [target [node db]]
          (given (pull-query db (d/compile-type-query-lenient target "Patient" [["active" "true"]]))
            count := 1
            [0 :fhir/type] := :fhir/Patient
            [0 :id] := "0"))))

    (testing "an unknown search-param is ignored"
      (with-db [db node]
        (doseq [target [node db]]
          (given (pull-query db (d/compile-type-query-lenient target "Patient" [["foo" "bar"] ["active" "true"]]))
            count := 1
            [0 :fhir/type] := :fhir/Patient
            [0 :id] := "0")))

      (testing "one unknown search parameter will result in an empty query"
        (with-db [db node]
          (doseq [target [node db]]
            (let [clauses [["foo" "bar"]]
                  query (d/compile-type-query-lenient target "Patient" clauses)]
              (testing "all patients are found"
                (given (pull-query db query)
                  count := 2
                  [0 :id] := "0"
                  [1 :id] := "1"))

              (testing "it is possible to start with the second patient"
                (given (pull-query db query "1")
                  count := 1
                  [0 :id] := "1"))

              (testing "the query clauses are empty"
                (is (empty? (d/query-clauses query))))

              (testing "explain query"
                (given (d/explain-query db query)
                  :scan-type := nil
                  :scan-clauses :? empty?
                  :seek-clauses :? empty?))

              (testing "count query"
                (is (= 2 @(d/count-query db query)))))))))

    (testing "invalid date"
      (given (d/compile-type-query-lenient node "Patient" [["birthdate" "invalid"]])
        ::anom/category := ::anom/incorrect
        ::anom/message := "Error in search parameter `birthdate`: Invalid date-time value `invalid`."))

    (testing "sort parameter"
      (let [query (d/compile-type-query-lenient
                   node "Patient" [[:sort "_lastUpdated" :asc]])]
        (is (= [[:sort "_lastUpdated" :asc]] (d/query-clauses query)))))))

(def ^:private location-distance-url
  "http://hl7.org/fhir/StructureDefinition/location-distance")

(defn- match-extensions [db query]
  (mapv (d/match-extension-fn query) (pull-query db query)))

(deftest match-extension-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]
      [:put {:fhir/type :fhir/Observation :id "0"
             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:system #fhir/uri "system-104521"
                  :code #fhir/code "code-104525"}]}}]
      [:put {:fhir/type :fhir/Location :id "0"
             :name #fhir/string "London"
             :status #fhir/code "active"
             :position
             {:fhir/type :fhir.Location/position
              :latitude #fhir/decimal 51.50722M
              :longitude #fhir/decimal -0.12750M}}]
      [:put {:fhir/type :fhir/Location :id "1"
             :name #fhir/string "Leipzig"
             :status #fhir/code "active"
             :position
             {:fhir/type :fhir.Location/position
              :latitude #fhir/decimal 51.3397M
              :longitude #fhir/decimal 12.3731M}}]]]

    (with-db [db node]
      (testing "type query with near"
        (let [query (d/compile-type-query db "Location" [["near" "51.50722|-0.12750|900"]])]
          (given (match-extensions db query)
            count := 2
            [0 count] := 1
            [0 0 :fhir/type] := :fhir/Extension
            [0 0 :url] := location-distance-url
            [0 0 :value :fhir/type] := :fhir/Distance
            [0 0 :value :value :value] :? zero?
            [0 0 :value :unit] := #fhir/string "m"
            [0 0 :value :system] := #fhir/uri "http://unitsofmeasure.org"
            [0 0 :value :code] := #fhir/code "m"
            [1 count] := 1
            [1 0 :url] := location-distance-url
            [1 0 :value :value :value] :? #(< 860000M % 870000M))))

      (testing "type query with near with more than one value uses the minimal distance"
        (let [query (d/compile-type-query db "Location" [["near" "51.50722|-0.12750|900" "51.3397|12.3731|900"]])]
          (given (match-extensions db query)
            count := 2
            [0 count] := 1
            [0 0 :value :value :value] :? zero?
            [1 count] := 1
            [1 0 :value :value :value] :? zero?)))

      (testing "type query with two near clauses"
        (let [query (d/compile-type-query db "Location" [["near" "51.50722|-0.12750|900"]
                                                         ["near" "51.3397|12.3731|900"]])]
          (given (match-extensions db query)
            count := 2
            [0 count] := 2
            [0 0 :value :value :value] :? zero?
            [0 1 :value :value :value] :? #(< 860000M % 870000M)
            [1 count] := 2
            [1 0 :value :value :value] :? #(< 860000M % 870000M)
            [1 1 :value :value :value] :? zero?)))

      (testing "type query with status and near"
        (let [query (d/compile-type-query db "Location" [["status" "active"]
                                                         ["near" "51.3397|12.3731|1"]])]
          (given (match-extensions db query)
            count := 1
            [0 count] := 1
            [0 0 :value :value :value] :? zero?)))

      (testing "type query without near"
        (let [query (d/compile-type-query db "Location" [["status" "active"]])]
          (is (nil? (d/match-extension-fn query)))))

      (testing "empty type query"
        (let [query (d/compile-type-query db "Location" [])]
          (is (nil? (d/match-extension-fn query)))))

      (testing "patient type query"
        (let [query (d/compile-type-query db "Observation" [["patient" "0"]
                                                            ["code" "system-104521|code-104525"]])]
          (is (patient-type-query? query))
          (is (nil? (d/match-extension-fn query)))))

      (testing "system query"
        (let [query (d/compile-system-query db [["_id" "0"]])]
          (is (nil? (d/match-extension-fn query)))))

      (testing "empty system query"
        (let [query (d/compile-system-query db [])]
          (is (nil? (d/match-extension-fn query)))))

      (testing "compartment query"
        (let [query (d/compile-compartment-query db "Patient" "Observation"
                                                 [["code" "system-104521|code-104525"]])]
          (is (nil? (d/match-extension-fn query)))))

      (testing "compartment seek query"
        (let [query (d/compile-compartment-query db "Patient" "Observation"
                                                 [["code" "code-104525"]])]
          (is (nil? (d/match-extension-fn query)))))

      (testing "compartment list query"
        (let [query (d/compile-compartment-query db "Patient" "Observation")]
          (is (nil? (d/match-extension-fn query))))))))

(deftest ^:slow count-query-test
  (log/set-min-level! :warn)

  (testing "different sizes"
    (satisfies-prop 25
      (prop/for-all [n (gen/large-integer* {:min 1 :max 10000})]
        (with-system-data [{:blaze.db/keys [node]} config]
          [(forv [id (range n)]
             [:put {:fhir/type :fhir/Patient :id (str id)
                    :active #fhir/boolean true}])]

          (call-with-db node #(= n (count-type-query % "Patient" [["active" "true"]]))))))))

(defn- observation-status-or-date [id]
  (cond-> {:fhir/type :fhir/Observation :id (str id)
           :code #fhir/CodeableConcept
                  {:coding
                   [#fhir/Coding
                     {:system #fhir/uri "http://loinc.org"
                      :code #fhir/code "94564-2"}]}}
    (= 0 (rem id 3)) (assoc :status #fhir/code "final")
    (= 1 (rem id 3)) (assoc :status #fhir/code "preliminary"
                            :effective #fhir/dateTime #system/date-time "2025")
    (= 2 (rem id 3)) (assoc :status #fhir/code "preliminary")))

(deftest count-query-disjunction-test
  (log/set-min-level! :info)
  (st/unstrument)
  (testing "a disjunction seek clause over several parallel counted chunks"
    (with-system-data [{:blaze.db/keys [node]} config]
      (forv [offset (range 0 30000 10000)]
        (forv [id (range offset (+ offset 10000))]
          [:put (observation-status-or-date id)]))

      (with-db [db node]
        (let [clauses [["code" "94564-2"] [["status" "final"] ["date" "2025"]]]]
          (given (explain-type-query db "Observation" clauses)
            :scan-type := :ordered
            [:scan-clauses count] := 1
            [:seek-clauses count] := 2)

          (dotimes [_ 5]
            (is (= 20000 (count-type-query db "Observation" clauses)))))))))

(deftest type-query-disjunction-postprocess-test
  (with-system [{:blaze.db/keys [node]} config]
    (doseq [[code clauses]
            [["identifier" [[["identifier" "foo"] ["status" "final"]]]]
             ["identifier" [[:sort "_lastUpdated" :asc]
                            [["status" "final"] ["identifier" "foo"]]]]
             ["_lastUpdated" [[["_lastUpdated" "gt1970-01-02"] ["status" "final"]]]]
             ["subject:Patient.identifier"
              [[["subject:Patient.identifier" "foo"] ["status" "final"]]]]]]
      (let [msg (format "Unsupported search param `%s` in a disjunction with other clauses." code)]
        (testing "compile-type-query"
          (given (d/compile-type-query node "Observation" clauses)
            ::anom/category := ::anom/unsupported
            ::anom/message := msg))

        (testing "type-query"
          (with-db [db node]
            (given (d/type-query db "Observation" clauses)
              ::anom/category := ::anom/unsupported
              ::anom/message := msg)))))))

(def ^:private data-absent-reason-unknown
  #fhir/Extension
   {:url "http://hl7.org/fhir/StructureDefinition/data-absent-reason"
    :value #fhir/code "unknown"})

(deftest matcher-transducer-test
  (testing "returns all iterators before the scope closes its snapshot"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

      (let [matcher (d/compile-type-matcher node "Patient" [["active" "true"]])]
        (given (dtu/num-borrowed-iterators-on-close
                #(deref
                  (d/with-db
                    node
                    (fn [db]
                      (ac/completed-future
                       (into [] (d/matcher-transducer db matcher)
                             (d/type-list db "Patient")))))))
          count := 1
          [0] := 0)))))

(deftest compile-type-matcher-test
  (testing "token search params"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :active #fhir/boolean true :gender #fhir/code "male"}]
        [:put {:fhir/type :fhir/Patient :id "1"
               :gender #fhir/code "male"}]
        [:put {:fhir/type :fhir/Patient :id "2"
               :active #fhir/boolean true :gender #fhir/code "female"}]
        [:put {:fhir/type :fhir/Patient :id "3"
               :gender #fhir/code "female"}]]]

      (testing "one clause"
        (with-db [db node]
          (doseq [target [node db]]
            (let [matcher (d/compile-type-matcher target "Patient" [["active" "true"]])
                  xform (d/matcher-transducer db matcher)]
              (given (into [] xform (d/type-list db "Patient"))
                count := 2
                [0 :fhir/type] := :fhir/Patient
                [0 :id] := "0"
                [1 :fhir/type] := :fhir/Patient
                [1 :id] := "2"))

            (let [matcher (d/compile-type-matcher target "Patient" [["gender" "male"]])
                  xform (d/matcher-transducer db matcher)]
              (given (into [] xform (d/type-list db "Patient"))
                count := 2
                [0 :fhir/type] := :fhir/Patient
                [0 :id] := "0"
                [1 :fhir/type] := :fhir/Patient
                [1 :id] := "1")))))

      (testing "two clauses"
        (with-db [db node]
          (doseq [target [node db]]
            (doseq [clauses [[["active" "true"] ["gender" "male"]]
                             [["gender" "male"] ["active" "true"]]]]
              (let [matcher (d/compile-type-matcher target "Patient" clauses)
                    xform (d/matcher-transducer db matcher)]
                (given (into [] xform (d/type-list db "Patient"))
                  count := 1
                  [0 :fhir/type] := :fhir/Patient
                  [0 :id] := "0")))

            (doseq [clauses [[["active" "true"] ["gender" "female"]]
                             [["gender" "female"] ["active" "true"]]]]
              (let [matcher (d/compile-type-matcher target "Patient" clauses)
                    xform (d/matcher-transducer db matcher)]
                (given (into [] xform (d/type-list db "Patient"))
                  count := 1
                  [0 :fhir/type] := :fhir/Patient
                  [0 :id] := "2"))))))

      (testing "clauses can be read back"
        (given (d/matcher-clauses (d/compile-type-matcher node "Patient" [["active" "true"] ["gender" "female"]]))
          count := 2
          [0] := ["active" "true"]
          [1] := ["gender" "female"]))

      (testing "an unknown search-param errors"
        (with-db [db node]
          (doseq [target [node db]]
            (given (d/compile-type-matcher target "Patient" [["foo" "bar"]])
              ::anom/category := ::anom/not-found
              ::anom/message := "The search-param with code `foo` and type `Patient` was not found."))))

      (testing "invalid date"
        (with-db [db node]
          (doseq [target [node db]]
            (given (d/compile-type-matcher target "Patient" [["birthdate" "invalid"]])
              ::anom/category := ::anom/incorrect
              ::anom/message := "Error in search parameter `birthdate`: Invalid date-time value `invalid`."))))))

  (testing "token identifier search param"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :identifier [#fhir/Identifier{:value #fhir/string "foo"}]}]
        [:put {:fhir/type :fhir/Patient :id "1"
               :identifier [#fhir/Identifier{:value #fhir/string "bar"}]}]]]

      (with-db [db node]
        (doseq [target [node db]
                [value id] [["foo" "0"]
                            ["bar" "1"]]]
          (let [matcher (d/compile-type-matcher target "Patient" [["identifier" value]])
                xform (d/matcher-transducer db matcher)]
            (given (into [] xform (d/type-list db "Patient"))
              count := 1
              [0 :fhir/type] := :fhir/Patient
              [0 :id] := id))))))

  (testing "date search param"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :birthDate #fhir/date #system/date "2025"}]
        [:put {:fhir/type :fhir/Patient :id "1"
               :birthDate #fhir/date #system/date "2023"}]]]

      (with-db [db node]
        (doseq [target [node db]
                [value id] [["2025" "0"]
                            ["ne2025" "1"]
                            ["lt2025" "1"]
                            ["le2024" "1"]
                            ["gt2023" "0"]
                            ["ge2024" "0"]
                            ["sa2023" "0"]
                            ["eb2025" "1"]
                            ["ap2025" "0"]]]
          (let [matcher (d/compile-type-matcher target "Patient" [["birthdate" value]])
                xform (d/matcher-transducer db matcher)]
            (given (into [] xform (d/type-list db "Patient"))
              count := 1
              [0 :fhir/type] := :fhir/Patient
              [0 :id] := id))))))

  (testing "quantity search param"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Observation :id "0"
               :value
               #fhir/Quantity
                {:code #fhir/code "kg/m2"
                 :unit #fhir/string "kg/m²"
                 :system #fhir/uri "http://unitsofmeasure.org"
                 :value #fhir/decimal 42M}}]
        [:put {:fhir/type :fhir/Observation :id "1"
               :value
               #fhir/Quantity
                {:code #fhir/code "kg/m2"
                 :unit #fhir/string "kg/m²"
                 :system #fhir/uri "http://unitsofmeasure.org"
                 :value #fhir/decimal 23M}}]]]

      (with-db [db node]
        (doseq [target [node db]
                [value id] [["23" "1"]
                            ["gt23" "0"]
                            ["lt42" "1"]]]
          (let [matcher (d/compile-type-matcher target "Observation" [["value-quantity" value]])
                xform (d/matcher-transducer db matcher)]
            (given (into [] xform (d/type-list db "Observation"))
              count := 1
              [0 :fhir/type] := :fhir/Observation
              [0 :id] := id))))))

  (testing "chained search param"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :gender #fhir/code "male"}]
        [:put {:fhir/type :fhir/Patient :id "1"
               :gender #fhir/code "female"}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:put {:fhir/type :fhir/Observation :id "1"
               :subject #fhir/Reference{:reference #fhir/string "Patient/1"}}]]]

      (with-db [db node]
        (doseq [target [node db]]
          (let [matcher (d/compile-type-matcher target "Observation" [["patient.gender" "male"]])
                xform (d/matcher-transducer db matcher)]
            (given (into [] xform (d/type-list db "Observation"))
              count := 1
              [0 :fhir/type] := :fhir/Observation
              [0 :id] := "0"))))))

  (testing "near search param"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Location :id "0"
               :position
               {:fhir/type :fhir.Location/position          ; Berlin
                :latitude #fhir/decimal 52.5200M :longitude #fhir/decimal 13.4050M}}]
        [:put {:fhir/type :fhir/Location :id "1"
               :position
               {:fhir/type :fhir.Location/position          ; Cologne
                :latitude #fhir/decimal 50.9334M :longitude #fhir/decimal 6.9619M}}]
        [:put {:fhir/type :fhir/Location :id "2"
               :position
               {:fhir/type :fhir.Location/position          ; Jakarta
                :latitude #fhir/decimal -6.2M :longitude #fhir/decimal 106.8167M}}]]]

      (with-db [db node]
        (doseq [target [node db]
                [_ query id] [[:Berlin "52.5201|13.4051|15|m" "0"]
                              [:Leipzig "51.3397|12.3731|150|km" "0"]
                              [:Paris "48.8566|2.3522|403|km" "1"]
                              [:Perth "-31.953512|115.857048|3014|km" "2"]]]
          (let [matcher (d/compile-type-matcher target "Location" [["near" query]])
                xform (d/matcher-transducer db matcher)]
            (given (into [] xform (d/type-list db "Location"))
              count := 1
              [0 :fhir/type] := :fhir/Location
              [0 :id] := id)))))

    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Location :id "0"
               :position
               {:fhir/type :fhir.Location/position
                :latitude (type/decimal {:extension [data-absent-reason-unknown]})
                :longitude #fhir/decimal 13.4050M}}]
        [:put {:fhir/type :fhir/Location :id "1"
               :position
               {:fhir/type :fhir.Location/position
                :latitude #fhir/decimal 50.9334M
                :longitude (type/decimal {:extension [data-absent-reason-unknown]})}}]]]

      (with-db [db node]
        (let [matcher (d/compile-type-matcher db "Location" [["near" "52.5201|13.4051|15|m"]])
              xform (d/matcher-transducer db matcher)]
          (given (into [] xform (d/type-list db "Location"))
            count := 0))))))

(deftest compile-system-matcher-test
  (with-system [{:blaze.db/keys [node]} config]
    (transact-internal node [[:put {:fhir/type :fhir/Patient :id "0"
                                    :meta (type/meta {:tag [read-only-tag-legacy]})}]
                             [:put {:fhir/type :fhir/Patient :id "1"}]])

    (with-db [db node]
      (doseq [target [node db]]
        (testing "tag only"
          (let [matcher (d/compile-system-matcher target [["_tag" "https://samply.github.io/blaze/fhir/CodeSystem/AccessControl|read-only"]])
                xform (d/matcher-transducer db matcher)]
            (given (into [] xform (d/type-list db "Patient"))
              count := 1
              [0 :id] := "0")))

        (testing "tag and id"
          (let [matcher (d/compile-system-matcher target [[["_tag" "https://samply.github.io/blaze/fhir/CodeSystem/AccessControl|read-only"]
                                                           ["_id" "1"]]])
                xform (d/matcher-transducer db matcher)]
            (given (into [] xform (d/type-list db "Patient"))
              count := 2
              [0 :id] := "0"
              [1 :id] := "1")))))

    (testing "clauses can be read back"
      (testing "tag only"
        (is (= (d/matcher-clauses (d/compile-system-matcher node [["_tag" "https://samply.github.io/blaze/fhir/CodeSystem/AccessControl|read-only"]]))
               [["_tag" "https://samply.github.io/blaze/fhir/CodeSystem/AccessControl|read-only"]])))

      (testing "tag and id"
        (is (= (d/matcher-clauses (d/compile-system-matcher node [[["_tag" "https://samply.github.io/blaze/fhir/CodeSystem/AccessControl|read-only"]
                                                                   ["_id" "1"]]]))
               [[["_tag" "https://samply.github.io/blaze/fhir/CodeSystem/AccessControl|read-only"]
                 ["_id" "1"]]]))))

    (testing "an unknown search-param errors"
      (with-db [db node]
        (doseq [target [node db]]
          (given (d/compile-system-matcher target [["foo" "bar"]])
            ::anom/category := ::anom/not-found
            ::anom/message := "The search-param with code `foo` and type `Resource` was not found."))))))

;; ---- System-Level Functions ------------------------------------------------

(deftest system-list-and-total-test
  (testing "a new node has no resources"
    (with-system [{:blaze.db/keys [node]} config]
      (with-db [db node]
        (is (zero? (coll/count-reducible (d/system-list db))))
        (is (zero? (d/system-total db))))))

  (testing "a node with one patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (with-db [db node]
        (testing "has one list entry"
          (is (= 1 (d/system-total db))))

        (testing "contains that patient"
          (given (pull-system-list db)
            count := 1
            [0 :fhir/type] := :fhir/Patient
            [0 :id] := "0"
            [0 :meta :versionId] := #fhir/id "1")))))

  (testing "a node with one deleted patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]
       [[:delete "Patient" "0"]]]

      (testing "doesn't contain it in the list"
        (with-db [db node]
          (is (coll/empty? (d/system-list db)))
          (is (zero? (d/system-total db)))))))

  (testing "a node with two resources in two transactions"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]
       [[:put {:fhir/type :fhir/Observation :id "0"}]]]

      (with-db [db node]
        (testing "has two list entries"
          (is (= 2 (d/system-total db))))

        (testing "contains both resources in the order of their type hashes"
          (given (pull-system-list db)
            count := 2
            [0 :fhir/type] := :fhir/Observation
            [0 :id] := "0"
            [0 :meta :versionId] := #fhir/id "2"
            [1 :fhir/type] := :fhir/Patient
            [1 :id] := "0"
            [1 :meta :versionId] := #fhir/id "1"))

        (testing "it is possible to start with the patient"
          (given (pull-system-list db "Patient" "0")
            count := 1
            [0 :fhir/type] := :fhir/Patient
            [0 :id] := "0"
            [0 :meta :versionId] := #fhir/id "1"))

        (testing "starting with Measure also returns the patient,
                because in type hash order, Measure comes before
                Patient but after Observation"
          (given (pull-system-list db "Measure" "0")
            count := 1
            [0 :fhir/type] := :fhir/Patient
            [0 :id] := "0"
            [0 :meta :versionId] := #fhir/id "1"))

        (testing "overshooting the start-id returns an empty collection"
          (is (zero? (coll/count-reducible (d/system-list db "Patient" "1")))))))))

(deftest system-query-test
  (testing "a new node has no resources"
    (with-system [{:blaze.db/keys [node]} config]
      (with-db [db node]
        (is (coll/empty? (d/system-query db [["_id" "0"]])))

        (testing "an unknown search-param errors"
          (given (d/system-query db [["foo" "bar"]])
            ::anom/category := ::anom/not-found
            ::anom/message := "The search-param with code `foo` and type `Resource` was not found.")))))

  (testing "_has"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Patient :id "1"}]
        [:put {:fhir/type :fhir/Group :id "0"}]
        [:put {:fhir/type :fhir/Group :id "1"}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "http://loinc.org"
                    :code #fhir/code "8480-6"}]}}]
        [:put {:fhir/type :fhir/Observation :id "1"
               :subject #fhir/Reference{:reference #fhir/string "Group/0"}
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "http://loinc.org"
                    :code #fhir/code "8480-6"}]}}]]]

      (with-db [db node]
        (let [clauses [["_has:Observation:subject:code" "8480-6"]]]
          (testing "finds the referenced resources of all types in the order of
                  their type hashes"
            (given-system-query db clauses
              count := 2
              [0 :fhir/type] := :fhir/Patient
              [0 :id] := "0"
              [1 :fhir/type] := :fhir/Group
              [1 :id] := "0"))

          (testing "it is possible to start with the group"
            (given (pull-system-query db clauses "Group" "0")
              count := 1
              [0 :fhir/type] := :fhir/Group
              [0 :id] := "0"))

          (testing "clauses can be read back"
            (is (= (d/query-clauses (d/compile-system-query node clauses))
                   clauses))))

        (testing "in combination with _id"
          (given-system-query db [["_has:Observation:subject:code" "8480-6"]
                                  ["_id" "0"]]
            count := 2
            [0 :fhir/type] := :fhir/Patient
            [0 :id] := "0"
            [1 :fhir/type] := :fhir/Group
            [1 :id] := "0"))

        (testing "errors"
          (testing "missing modifier"
            (given (d/system-query db [["_has" ""]])
              ::anom/category := ::anom/incorrect
              ::anom/message := "Error in search parameter `_has`: Missing modifier."))

          (testing "main search param not found"
            (given (d/system-query db [["_has:Observation:subject:foo" ""]])
              ::anom/category := ::anom/not-found
              ::anom/message := "Error in search parameter `_has:Observation:subject:foo`: The search-param with code `foo` and type `Observation` was not found."))))))

  (testing "_id"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Patient :id "1"}]
        [:put {:fhir/type :fhir/Observation :id "0"}]]]

      (with-db [db node]
        (testing "finds the resources of all types"
          (given-system-query db [["_id" "0"]]
            count := 2
            [0 :fhir/type] := :fhir/Observation
            [0 :id] := "0"
            [1 :fhir/type] := :fhir/Patient
            [1 :id] := "0")))))

  (testing "_lastUpdated"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Observation :id "0"}]]]

      (with-db [db node]
        (testing "finds the resources of all types"
          (given-system-query db [["_lastUpdated" "1970-01-01"]]
            count := 2
            [0 :fhir/type] := :fhir/Observation
            [0 :id] := "0"
            [1 :fhir/type] := :fhir/Patient
            [1 :id] := "0"))

        (testing "finds nothing after the last update"
          (given-system-query db [["_lastUpdated" "gt1970-01-02"]]
            count := 0)))))

  (testing "_list"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Patient :id "1"}]
        [:put {:fhir/type :fhir/Observation :id "0"}]
        [:put {:fhir/type :fhir/Observation :id "1"}]
        [:put {:fhir/type :fhir/List :id "0"
               :entry
               [{:fhir/type :fhir.List/entry
                 :item #fhir/Reference{:reference #fhir/string "Patient/0"}}
                {:fhir/type :fhir.List/entry
                 :item #fhir/Reference{:reference #fhir/string "Observation/0"}}]}]]]

      (with-db [db node]
        (let [clauses [["_list" "0"]]]
          (testing "finds the resources of all types referenced in the list in
                  the order of their type hashes"
            (given-system-query db clauses
              count := 2
              [0 :fhir/type] := :fhir/Observation
              [0 :id] := "0"
              [1 :fhir/type] := :fhir/Patient
              [1 :id] := "0"))

          (testing "it is possible to start with the patient"
            (given (pull-system-query db clauses "Patient" "0")
              count := 1
              [0 :fhir/type] := :fhir/Patient
              [0 :id] := "0"))

          (testing "clauses can be read back"
            (is (= (d/query-clauses (d/compile-system-query node clauses))
                   clauses))))

        (testing "a non-existing list doesn't reference anything"
          (given-system-query db [["_list" "1"]]
            count := 0)))))

  (testing "_profile"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :meta #fhir/Meta{:profile [#fhir/canonical "profile-uri-151511"]}}]
        [:put {:fhir/type :fhir/Patient :id "1"}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :meta #fhir/Meta{:profile [#fhir/canonical "profile-uri-151511"]}}]]]

      (with-db [db node]
        (testing "finds the resources of all types claiming to conform to the
                profile"
          (given-system-query db [["_profile" "profile-uri-151511"]]
            count := 2
            [0 :fhir/type] := :fhir/Observation
            [0 :id] := "0"
            [1 :fhir/type] := :fhir/Patient
            [1 :id] := "0")))))

  (testing "_security"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :meta #fhir/Meta{:security [#fhir/Coding{:system #fhir/uri "system-104222" :code #fhir/code "code-104229"}]}}]
        [:put {:fhir/type :fhir/Patient :id "1"}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :meta #fhir/Meta{:security [#fhir/Coding{:system #fhir/uri "system-104222" :code #fhir/code "code-104229"}]}}]
        [:put {:fhir/type :fhir/Observation :id "1"}]]]

      (with-db [db node]
        (testing "finds the resources of all types carrying the security label"
          (given-system-query db [["_security" "system-104222|code-104229"]]
            count := 2
            [0 :fhir/type] := :fhir/Observation
            [0 :id] := "0"
            [1 :fhir/type] := :fhir/Patient
            [1 :id] := "0")))))

  (testing "_source"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :meta #fhir/Meta{:source #fhir/uri "source-104735"}}]
        [:put {:fhir/type :fhir/Patient :id "1"}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :meta #fhir/Meta{:source #fhir/uri "source-104735"}}]
        [:put {:fhir/type :fhir/Observation :id "1"}]]]

      (with-db [db node]
        (testing "finds the resources of all types coming from the source"
          (given-system-query db [["_source" "source-104735"]]
            count := 2
            [0 :fhir/type] := :fhir/Observation
            [0 :id] := "0"
            [1 :fhir/type] := :fhir/Patient
            [1 :id] := "0")))))

  (testing "_tag"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :meta #fhir/Meta{:tag [#fhir/Coding{:system #fhir/uri "system-141141" :code #fhir/code "code-141146"}]}}]
        [:put {:fhir/type :fhir/Patient :id "1"}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :meta #fhir/Meta{:tag [#fhir/Coding{:system #fhir/uri "system-141141" :code #fhir/code "code-141146"}]}}]
        [:put {:fhir/type :fhir/Observation :id "1"}]]]

      (let [clauses [["_tag" "system-141141|code-141146"]]]
        (testing "finds the tagged resources of all types in the order of
                  their type hashes"
          (with-db [db node]
            (given-system-query db clauses
              count := 2
              [0 :fhir/type] := :fhir/Observation
              [0 :id] := "0"
              [1 :fhir/type] := :fhir/Patient
              [1 :id] := "0")))

        (testing "it is possible to start with the patient"
          (with-db [db node]
            (given (pull-system-query db clauses "Patient" "0")
              count := 1
              [0 :fhir/type] := :fhir/Patient
              [0 :id] := "0")))

        (testing "starting with Measure also returns the patient, because in
                  type hash order, Measure comes before Patient but after
                  Observation"
          (with-db [db node]
            (given (pull-system-query db clauses "Measure" "0")
              count := 1
              [0 :fhir/type] := :fhir/Patient
              [0 :id] := "0")))

        (testing "overshooting the start-id returns an empty collection"
          (with-db [db node]
            (given (pull-system-query db clauses "Patient" "1")
              count := 0)))

        (testing "clauses can be read back"
          (is (= (d/query-clauses (d/compile-system-query node clauses))
                 clauses))))

      (testing "deleted resources aren't found"
        @(d/transact node [[:delete "Observation" "0"]])

        (with-db [db node]
          (given-system-query db [["_tag" "system-141141|code-141146"]]
            count := 1
            [0 :fhir/type] := :fhir/Patient
            [0 :id] := "0")))))

  (testing "_tag finds resources of types without own search parameters"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Parameters :id "0"
               :meta #fhir/Meta{:tag [#fhir/Coding{:system #fhir/uri "system-141141" :code #fhir/code "code-141146"}]}}]
        [:put {:fhir/type :fhir/Binary :id "0"
               :meta #fhir/Meta{:tag [#fhir/Coding{:system #fhir/uri "system-141141" :code #fhir/code "code-141146"}]}}]
        [:put {:fhir/type :fhir/Patient :id "0"
               :meta #fhir/Meta{:tag [#fhir/Coding{:system #fhir/uri "system-141141" :code #fhir/code "code-141146"}]}}]]]

      (with-db [db node]
        (given-system-query db [["_tag" "system-141141|code-141146"]]
          count := 3
          [0 :fhir/type] := :fhir/Parameters
          [0 :id] := "0"
          [1 :fhir/type] := :fhir/Binary
          [1 :id] := "0"
          [2 :fhir/type] := :fhir/Patient
          [2 :id] := "0"))))

  (testing "_tag and _id"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :meta #fhir/Meta{:tag [#fhir/Coding{:system #fhir/uri "system-141141" :code #fhir/code "code-141146"}]}}]
        [:put {:fhir/type :fhir/Patient :id "1"
               :meta #fhir/Meta{:tag [#fhir/Coding{:system #fhir/uri "system-141141" :code #fhir/code "code-141146"}]}}]
        [:put {:fhir/type :fhir/Observation :id "0"}]]]

      (with-db [db node]
        (given-system-query db [["_tag" "system-141141|code-141146"]
                                ["_id" "1"]]
          count := 1
          [0 :fhir/type] := :fhir/Patient
          [0 :id] := "1"))))

  (testing "multiple _tag values are combined with logical or"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :meta #fhir/Meta{:tag [#fhir/Coding{:system #fhir/uri "system-141141" :code #fhir/code "code-141146"}]}}]
        [:put {:fhir/type :fhir/Patient :id "1"
               :meta #fhir/Meta{:tag [#fhir/Coding{:system #fhir/uri "system-141141" :code #fhir/code "code-155945"}]}}]
        [:put {:fhir/type :fhir/Patient :id "2"}]]]

      (with-db [db node]
        (given-system-query db [["_tag" "system-141141|code-141146"
                                 "system-141141|code-155945"]]
          count := 2
          [0 :fhir/type] := :fhir/Patient
          [0 :id] := "0"
          [1 :fhir/type] := :fhir/Patient
          [1 :id] := "1"))))

  (testing "empty clauses return all resources"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Observation :id "0"}]]]

      (with-db [db node]
        (given-system-query db []
          count := 2
          [0 :fhir/type] := :fhir/Observation
          [0 :id] := "0"
          [1 :fhir/type] := :fhir/Patient
          [1 :id] := "0")

        (testing "it is possible to start with the patient"
          (given (pull-system-query db [] "Patient" "0")
            count := 1
            [0 :fhir/type] := :fhir/Patient
            [0 :id] := "0"))

        (testing "clauses read back are empty"
          (is (empty? (d/query-clauses (d/compile-system-query node []))))))))

  (testing "query plan"
    (with-system [{:blaze.db/keys [node]} config]
      (with-db [db node]
        (doseq [clauses [[["_id" "0"]] []]]
          (is (= {:query-type :system}
                 (d/explain-query db (d/compile-system-query db clauses)))))))))

(deftest system-query-disjunction-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

    (with-db [db node]
      (let [clauses [[["_has:Observation:patient:code" "x"] ["_tag" "foo"]]]
            msg "Unsupported disjunction of the search params `_has` and `_tag` without another clause to scan."]
        (testing "system-query"
          (given (d/system-query db clauses)
            ::anom/category := ::anom/unsupported
            ::anom/message := msg))

        (testing "execute-query with start type and id"
          (given (d/execute-query db (d/compile-system-query db clauses) "Patient" "0")
            ::anom/category := ::anom/unsupported
            ::anom/message := msg))

        (testing "count-query"
          (given-failed-future (d/count-query db (d/compile-system-query db clauses))
            ::anom/category := ::anom/unsupported
            ::anom/message := msg))))))

(deftest compile-system-query-test
  (with-system [{:blaze.db/keys [node]} config]

    (testing "an unknown search-param errors"
      (with-db [db node]
        (doseq [target [node db]]
          (given (d/compile-system-query target [["foo" "bar"]])
            ::anom/category := ::anom/not-found
            ::anom/message := "The search-param with code `foo` and type `Resource` was not found."))))

    (testing "sort clauses are unsupported"
      (with-db [db node]
        (doseq [target [node db]]
          (given (d/compile-system-query target [[:sort "_lastUpdated" :asc]])
            ::anom/category := ::anom/unsupported
            ::anom/message := "Sort clauses aren't supported in system-level queries."))))))

(deftest compile-system-query-lenient-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put {:fhir/type :fhir/Patient :id "0"
             :meta #fhir/Meta{:tag [#fhir/Coding{:system #fhir/uri "system-141141" :code #fhir/code "code-141146"}]}}]
      [:put {:fhir/type :fhir/Patient :id "1"}]
      [:put {:fhir/type :fhir/Observation :id "0"}]]]

    (testing "an unknown search-param is ignored"
      (with-db [db node]
        (doseq [target [node db]]
          (let [query (d/compile-system-query-lenient target [["foo" "bar"]
                                                              ["_tag" "system-141141|code-141146"]])]
            (given @(d/pull-many node (vec (d/execute-query db query)))
              count := 1
              [0 :fhir/type] := :fhir/Patient
              [0 :id] := "0")

            (testing "the clause with the unknown search-param is dropped"
              (is (= (d/query-clauses query)
                     [["_tag" "system-141141|code-141146"]])))))))

    (testing "with all clauses dropped, all resources are returned"
      (let [query (d/compile-system-query-lenient node [["foo" "bar"]])]
        (with-db [db node]
          (given @(d/pull-many node (vec (d/execute-query db query)))
            count := 3
            [0 :fhir/type] := :fhir/Observation
            [0 :id] := "0"
            [1 :fhir/type] := :fhir/Patient
            [1 :id] := "0"
            [2 :fhir/type] := :fhir/Patient
            [2 :id] := "1"))

        (testing "clauses read back are empty"
          (is (empty? (d/query-clauses query))))))))

;; ---- Compartment-Level Functions -------------------------------------------

(defn- pull-compartment-type-list
  ([node code id type]
   (ba/try-anomaly
    @(d/with-db node
       (fn [db]
         (when-ok [handles (d/compartment-type-list db code id type)]
           (d/pull-many node (vec handles)))))))
  ([node code id type start-id]
   (ba/try-anomaly
    @(d/with-db node
       (fn [db]
         (when-ok [handles (d/compartment-type-list db code id type start-id)]
           (d/pull-many node (vec handles))))))))

(deftest compartment-type-list-test
  (testing "a new node has an empty list of resources in the Patient/0 compartment"
    (with-system [{:blaze.db/keys [node]} config]
      (is (empty? (pull-compartment-type-list node "Patient" "0" "Observation")))))

  (testing "a node contains one Observation in the Patient/0 compartment"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]
       [[:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

      (given (pull-compartment-type-list node "Patient" "0" "Observation")
        count := 1
        [0 :fhir/type] := :fhir/Observation
        [0 :id] := "0"
        [0 :meta :versionId] := #fhir/id "2")))

  (testing "a node contains two resources in the Patient/0 compartment"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]
       [[:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]
       [[:put {:fhir/type :fhir/Observation :id "1"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

      (given (pull-compartment-type-list node "Patient" "0" "Observation")
        count := 2
        [0 :fhir/type] := :fhir/Observation
        [0 :id] := "0"
        [0 :meta :versionId] := #fhir/id "2"
        [1 :fhir/type] := :fhir/Observation
        [1 :id] := "1"
        [1 :meta :versionId] := #fhir/id "3")))

  (testing "a deleted resource does not show up"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]
       [[:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]
       [[:delete "Observation" "0"]]]

      (is (empty? (pull-compartment-type-list node "Patient" "0" "Observation")))))

  (testing "it is possible to start at a later id"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]
       [[:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]
       [[:put {:fhir/type :fhir/Observation :id "1"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]
       [[:put {:fhir/type :fhir/Observation :id "2"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

      (given (pull-compartment-type-list node "Patient" "0" "Observation" "1")
        count := 2
        [0 :fhir/type] := :fhir/Observation
        [0 :id] := "1"
        [0 :meta :versionId] := #fhir/id "3"
        [1 :fhir/type] := :fhir/Observation
        [1 :id] := "2"
        [1 :meta :versionId] := #fhir/id "4")))

  (testing "Unknown compartment results in an error"
    (with-system [{:blaze.db/keys [node]} config]
      (given (pull-compartment-type-list node "Foo" "bar" "Condition")
        ::anom/category := ::anom/unsupported
        ::anom/message := "Unsupported `Foo` compartment query of type `Condition`.")

      (testing "with start-id"
        (with-db [db node]
          (given (d/compartment-type-list db "Foo" "bar" "Condition" "0")
            ::anom/category := ::anom/unsupported
            ::anom/message := "Unsupported `Foo` compartment query of type `Condition`."))))))

(defn- explain-compartment-query [db code type clauses]
  (ba/try-anomaly
   (when-ok [query (d/compile-compartment-query db code type clauses)]
     (d/explain-query db query))))

(deftest compartment-query-test
  (testing "a new node has an empty list of resources in the Patient/0 compartment"
    (with-system [{:blaze.db/keys [node]} config]
      (let [clauses [["code" "foo"]]]
        (with-db [db node]
          (is (coll/empty? (d/compartment-query db "Patient" "0" "Observation" clauses)))

          (given (explain-compartment-query db "Patient" "Observation" clauses)
            :query-type := :type
            :scan-type := :ordered
            [:scan-clauses count] := 3
            [:scan-clauses 0 :code] := "subject"
            [:scan-clauses 1 :code] := "performer"
            [:scan-clauses 2 :code] := "code"
            :seek-clauses :? empty?)))))

  (testing "returns the Observation in the Patient/0 compartment"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "system-191514"
                    :code #fhir/code "code-191518"}]}}]]]

      (with-db [db node]
        (let [clauses [["code" "system-191514|code-191518"]]]
          (given (pull-compartment-query db "Patient" "0" "Observation" clauses)
            count := 1
            [0 :fhir/type] := :fhir/Observation
            [0 :id] := "0")

          (given (explain-compartment-query db "Patient" "Observation" clauses)
            :query-type := :compartment
            :scan-type := :ordered
            [:scan-clauses count] := 1
            [:scan-clauses 0 :code] := "code"
            :seek-clauses :? empty?)))))

  (testing "returns only the matching Observation in the Patient/0 compartment"
    (let [observation
          (fn [id code]
            {:fhir/type :fhir/Observation :id id
             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
             :code
             (type/codeable-concept
              {:coding
               [(type/coding
                 {:system #fhir/uri "system"
                  :code code})]})})]
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]
          [:put (observation "0" #fhir/code "code-1")]
          [:put (observation "1" #fhir/code "code-2")]
          [:put (observation "2" #fhir/code "code-3")]]]

        (with-db [db node]
          (given (pull-compartment-query
                  db "Patient" "0" "Observation"
                  [["code" "system|code-2"]])
            count := 1
            [0 :fhir/type] := :fhir/Observation
            [0 :id] := "1")))))

  (testing "returns only the matching versions"
    (let [observation
          (fn [id code]
            {:fhir/type :fhir/Observation :id id
             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
             :code
             (type/codeable-concept
              {:coding
               [(type/coding
                 {:system #fhir/uri "system"
                  :code code})]})})]
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]
          [:put (observation "0" #fhir/code "code-1")]
          [:put (observation "1" #fhir/code "code-2")]
          [:put (observation "2" #fhir/code "code-2")]
          [:put (observation "3" #fhir/code "code-2")]]
         [[:put (observation "0" #fhir/code "code-2")]
          [:put (observation "1" #fhir/code "code-1")]
          [:put (observation "3" #fhir/code "code-2")]]]

        (with-db [db node]
          (doseq [clauses [[["code" "system|code-2"]]
                           [["code" "code-2"]]]]
            (given (pull-compartment-query
                    db "Patient" "0" "Observation"
                    clauses)
              count := 3
              [0 :fhir/type] := :fhir/Observation
              [0 :id] := "0"
              [0 :meta :versionId] := #fhir/id "2"
              [1 :fhir/type] := :fhir/Observation
              [1 :id] := "2"
              [1 :meta :versionId] := #fhir/id "1"
              [2 :fhir/type] := :fhir/Observation
              [2 :id] := "3"
              [2 :meta :versionId] := #fhir/id "1")

            (testing "it is possible to start with the second observation"
              (given (pull-compartment-query
                      db "Patient" "0" "Observation"
                      clauses "2")
                count := 2
                [0 :fhir/type] := :fhir/Observation
                [0 :id] := "2"
                [0 :meta :versionId] := #fhir/id "1"
                [1 :fhir/type] := :fhir/Observation
                [1 :id] := "3"
                [1 :meta :versionId] := #fhir/id "1")))))))

  (testing "doesn't return deleted resources"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "system"
                    :code #fhir/code "code"}]}}]]
       [[:delete "Observation" "0"]]]

      (with-db [db node]
        (is (coll/empty? (d/compartment-query
                          db "Patient" "0" "Observation"
                          [["code" "system|code"]]))))))

  (testing "finds resources after deleted ones"
    (let [observation
          (fn [id code]
            {:fhir/type :fhir/Observation :id id
             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
             :code
             (type/codeable-concept
              {:coding
               [(type/coding
                 {:system #fhir/uri "system"
                  :code code})]})})]
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]
          [:put (observation "0" #fhir/code "code")]
          [:put (observation "1" #fhir/code "code")]]
         [[:delete "Observation" "0"]]]

        (with-db [db node]
          (given (pull-compartment-query
                  db "Patient" "0" "Observation"
                  [["code" "system|code"]])
            count := 1
            [0 :fhir/type] := :fhir/Observation
            [0 :id] := "1")))))

  (testing "returns the Observation in the Patient/0 compartment on the second criteria value"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "system-191514"
                    :code #fhir/code "code-191518"}]}}]]]

      (with-db [db node]
        (given (pull-compartment-query
                db "Patient" "0" "Observation"
                [["code" "foo|bar" "system-191514|code-191518"]])
          count := 1
          [0 :fhir/type] := :fhir/Observation
          [0 :id] := "0"))))

  (testing "with one patient and two observations"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :category
               [#fhir/CodeableConcept
                 {:coding
                  [#fhir/Coding
                    {:system #fhir/uri "system-182245"
                     :code #fhir/code "code-182257"}]}]
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "system-191514"
                    :code #fhir/code "code-191518"}]}
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
               :value
               #fhir/Quantity
                {:code #fhir/code "kg/m2"
                 :unit #fhir/string "kg/m²"
                 :system #fhir/uri "http://unitsofmeasure.org"
                 :value #fhir/decimal 42M}}]
        [:put {:fhir/type :fhir/Observation :id "1"
               :category
               [#fhir/CodeableConcept
                 {:coding
                  [#fhir/Coding
                    {:system #fhir/uri "system-182245"
                     :code #fhir/code "code-182257"}]}]
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "system-191514"
                    :code #fhir/code "code-191518"}]}
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

      (with-db [db node]
        (testing "matches code and category criteria"
          (let [clauses [["code" "system-191514|code-191518"]
                         ["category" "system-182245|code-182257"]]]
            (given (pull-compartment-query
                    db "Patient" "0" "Observation"
                    clauses)
              count := 2
              [0 :fhir/type] := :fhir/Observation
              [0 :id] := "0"
              [1 :id] := "1")

            (given (explain-compartment-query db "Patient" "Observation" clauses)
              :query-type := :compartment
              :scan-type := :ordered
              [:scan-clauses count] := 2
              [:scan-clauses 0 :code] := "code"
              [:scan-clauses 1 :code] := "category"
              :seek-clauses :? empty?)

            (testing "it is possible to start with the second observation"
              (given (pull-compartment-query
                      db "Patient" "0" "Observation"
                      clauses "1")
                count := 1
                [0 :fhir/type] := :fhir/Observation
                [0 :id] := "1"))))

        (testing "matches code and value-quantity criteria"
          (let [clauses [["code" "system-191514|code-191518"]
                         ["value-quantity" "42"]]]
            (given (pull-compartment-query
                    db "Patient" "0" "Observation"
                    clauses)
              count := 1
              [0 :fhir/type] := :fhir/Observation
              [0 :id] := "0")

            (given (explain-compartment-query db "Patient" "Observation" clauses)
              :query-type := :compartment
              :scan-type := :ordered
              [:scan-clauses count] := 1
              [:scan-clauses 0 :code] := "code"
              [:seek-clauses count] := 1
              [:seek-clauses 0 :code] := "value-quantity")))

        (testing "returns nothing because of non-matching second criteria"
          (is (coll/empty? (d/compartment-query
                            db "Patient" "0" "Observation"
                            [["code" "system-191514|code-191518"]
                             ["value-quantity" "23"]])))))))

  (testing "returns an anomaly on unknown search param code"
    (with-system [{:blaze.db/keys [node]} config]
      (with-db [db node]
        (given (d/compartment-query db "Patient" "0" "Observation"
                                    [["unknown" "foo"]])
          ::anom/category := ::anom/not-found)

        (testing "with start-id"
          (given (d/compartment-query db "Patient" "0" "Observation"
                                      [["unknown" "foo"]] "0")
            ::anom/category := ::anom/not-found)))))

  (testing "Unknown compartment results in an error"
    (with-system [{:blaze.db/keys [node]} config]
      (with-db [db node]
        (given (d/compartment-query db "Foo" "bar" "Condition"
                                    [["code" "baz"]])
          ::anom/category := ::anom/unsupported
          ::anom/message := "Unsupported `Foo` compartment query of type `Condition`."))))

  (testing "Unknown type is not a problem"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "id-0"}]]]

      (with-db [db node]
        (given (d/compartment-query db "Patient" "id-0" "Foo" [["code" "baz"]])
          ::anom/category := ::anom/not-found
          ::anom/message := "The search-param with code `code` and type `Foo` was not found."))))

  (testing "works with types"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Condition :id "1"
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "system"
                    :code #fhir/code "code-a"}]}
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:put {:fhir/type :fhir/Condition :id "2"
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "system"
                    :code #fhir/code "code-b"}]}
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:put {:fhir/type :fhir/Observation :id "1"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "system"
                    :code #fhir/code "code-a"}]}}]]]

      (with-db [db node]
        (testing "only returns the condition"
          (given (pull-compartment-query db "Patient" "0" "Condition"
                                         [["code" "system|code-a"]])
            count := 1
            [0 :fhir/type] := :fhir/Condition
            [0 :id] := "1")))))

  (testing "works with date search params"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Condition :id "1"
               :onset #fhir/dateTime #system/date-time "2025-07-25"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:put {:fhir/type :fhir/Condition :id "2"
               :onset #fhir/dateTime #system/date-time "2025-07-26"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:put {:fhir/type :fhir/Condition :id "3"
               :onset #fhir/dateTime #system/date-time "2025-07-24"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

      (with-db [db node]
        (testing "only returns the condition with onset <= 2025-07-25"
          (let [clauses [["onset-date" "le2025-07-25"]]]
            (given (pull-compartment-query db "Patient" "0" "Condition"
                                           clauses)
              count := 2
              [0 :fhir/type] := :fhir/Condition
              [0 :id] := "1"
              [1 :id] := "3")

            (given (explain-compartment-query db "Patient" "Condition" clauses)
              :query-type := :type
              :scan-type := :ordered
              [:scan-clauses count] := 2
              [:scan-clauses 0 :code] := "patient"
              [:scan-clauses 1 :code] := "asserter"
              [:seek-clauses count] := 1
              [:seek-clauses 0 :code] := "onset-date")

            (testing "it is possible to start with the second observation"
              (given (pull-compartment-query db "Patient" "0" "Condition"
                                             clauses "3")
                count := 1
                [0 :fhir/type] := :fhir/Condition
                [0 :id] := "3"))))))))

(defn- patient-0-observation-with-code [id code]
  {:fhir/type :fhir/Observation :id id
   :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
   :code (type/codeable-concept
          {:coding [(type/coding {:system #fhir/uri "system-121614"
                                  :code (type/code code)})]})})

(deftest compartment-query-token-start-id-long-ids-size-char-test
  (let [id-pairs (size-char-id-pairs)]
    (with-system-data [{:blaze.db/keys [node]} config]
      [(into [[:put {:fhir/type :fhir/Patient :id "0"}]]
             (comp (map-indexed
                    (fn [k [id-0 id-1]]
                      [[:put (patient-0-observation-with-code id-0 (str "c" k))]
                       [:put (patient-0-observation-with-code id-1 (str "c" k))]]))
                   cat)
             id-pairs)]

      (with-db [db node]
        (testing "the next char of the longer id is the size of the shorter id"
          (doseq [[k id-pair] (map-indexed vector id-pairs)
                  :let [clauses [["code" (str "system-121614|c" k)]]
                        ids (mapv :id (pull-compartment-query
                                       db "Patient" "0" "Observation" clauses))]]
            (testing (str "code c" k)
              (is (= (set id-pair) (set ids)))

              (testing "starting at a result returns the remaining results"
                (doseq [[idx start-id] (map-indexed vector ids)]
                  (is (= (subvec ids idx)
                         (mapv :id (pull-compartment-query
                                    db "Patient" "0" "Observation" clauses
                                    start-id)))))))))))))

(deftest compartment-query-token-start-id-long-ids-size-char-several-values-test
  (let [id-pairs (size-char-id-pairs)]
    (with-system-data [{:blaze.db/keys [node]} config]
      [(into [[:put {:fhir/type :fhir/Patient :id "0"}]]
             (comp (map-indexed
                    (fn [k [id-0 id-1]]
                      [[:put (patient-0-observation-with-code id-0 (str "c" k))]
                       [:put (patient-0-observation-with-code id-1 (str "d" k))]]))
                   cat)
             id-pairs)]

      (with-db [db node]
        (testing "the ids have different values"
          (doseq [[k [id-0 :as id-pair]] (map-indexed vector id-pairs)
                  :let [clauses [["code" (str "system-121614|c" k)
                                  (str "system-121614|d" k)]]]]
            (testing (str "code c" k " or d" k)
              (is (= id-pair (mapv :id (pull-compartment-query
                                        db "Patient" "0" "Observation" clauses))))

              (testing "starting at the shorter id returns both"
                (is (= id-pair (mapv :id (pull-compartment-query
                                          db "Patient" "0" "Observation" clauses
                                          id-0))))))))))))

(defn- observation-with-performer [id patient-id]
  {:fhir/type :fhir/Observation :id id
   :performer [(type/reference {:reference (type/string (str "Patient/" patient-id))})]})

(defn- check-compartment-type-list-start-ids
  "Checks that the compartment type list starting at each of its results
  returns the remaining results. Returns the ids of all results."
  [node code id type]
  (let [ids (mapv :id (pull-compartment-type-list node code id type))]
    (doseq [[idx start-id] (map-indexed vector ids)]
      (testing (str "starting at " start-id)
        (is (= (subvec ids idx)
               (mapv :id (pull-compartment-type-list node code id type
                                                     start-id))))))
    ids))

(deftest compartment-type-list-start-id-long-ids-size-char-test
  (let [id-pairs (size-char-id-pairs)
        same-link-id-pairs (size-char-id-pairs \c)]
    (with-system-data [{:blaze.db/keys [node]} config]
      [(into []
             (comp (map-indexed
                    (fn [k [[id-0 id-1] [id-2 id-3]]]
                      [[:put {:fhir/type :fhir/Patient :id (str "pa" k)}]
                       [:put {:fhir/type :fhir/Patient :id (str "pb" k)}]
                       [:put (observation-with-subject id-0 (str "pa" k))]
                       [:put (observation-with-performer id-1 (str "pa" k))]
                       [:put (observation-with-subject id-2 (str "pb" k))]
                       [:put (observation-with-subject id-3 (str "pb" k))]]))
                   cat)
             (map vector id-pairs same-link-id-pairs))]

      (testing "the ids are linked by different search params"
        (doseq [[k [id-0 :as id-pair]] (map-indexed vector id-pairs)]
          (testing (str "Patient/pa" k)
            (is (= id-pair (mapv :id (pull-compartment-type-list
                                      node "Patient" (str "pa" k) "Observation"))))

            (testing "starting at the shorter id returns both"
              (is (= id-pair (mapv :id (pull-compartment-type-list
                                        node "Patient" (str "pa" k) "Observation"
                                        id-0))))))))

      (testing "the ids are linked by the same search param"
        (doseq [[k id-pair] (map-indexed vector same-link-id-pairs)]
          (testing (str "Patient/pb" k)
            (testing "starting at a result returns the remaining results"
              (is (= (set id-pair)
                     (set (check-compartment-type-list-start-ids
                           node "Patient" (str "pb" k) "Observation")))))))))))

(deftest compartment-query-postprocess-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]
      [:put {:fhir/type :fhir/Observation :id "0"
             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
             :code #fhir/CodeableConcept{:coding [#fhir/Coding{:system #fhir/uri "system-155622" :code #fhir/code "code-155627"}]}
             :identifier [#fhir/Identifier{:value #fhir/string "value-91896"}]}]
      [:put {:fhir/type :fhir/Observation :id "1"
             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
             :code #fhir/CodeableConcept{:coding [#fhir/Coding{:system #fhir/uri "system-155622" :code #fhir/code "code-155627"}]}
             :identifier [#fhir/Identifier{:value #fhir/string "value-116129"}]}]]]

    (with-db [db node]
      (testing "the identifiers of both observations have the same hash"
        (is (= (codec/v-hash "value-91896") (codec/v-hash "value-116129"))))

      (testing "compartment query matching the identifier"
        (let [clauses [["code" "system-155622|code-155627"]
                       ["identifier" "value-91896"]]]
          (given (explain-compartment-query db "Patient" "Observation" clauses)
            [:scan-clauses count] := 1
            [:scan-clauses 0 :code] := "code"
            [:seek-clauses count] := 1
            [:seek-clauses 0 :code] := "identifier")

          (given (pull-compartment-query db "Patient" "0" "Observation" clauses)
            count := 1
            [0 :id] := "0")))

      (testing "patient type query matching the identifier"
        (let [clauses [["patient" "Patient/0"]
                       ["code" "system-155622|code-155627"]
                       ["identifier" "value-91896"]]]
          (given (explain-type-query db "Observation" clauses)
            :query-type := :compartment
            [:scan-clauses count] := 1
            [:scan-clauses 0 :code] := "code"
            [:seek-clauses count] := 1
            [:seek-clauses 0 :code] := "identifier")

          (given-type-query db "Observation" clauses
            count := 1
            [0 :id] := "0"))))))

(deftest compartment-query-disjunction-test
  (testing "with two token search params"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :status #fhir/code "final"
               :code #fhir/CodeableConcept
                      {:coding
                       [#fhir/Coding
                         {:system #fhir/uri "http://loinc.org"
                          :code #fhir/code "94564-2"}]}
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:put {:fhir/type :fhir/Observation :id "1"
               :status #fhir/code "preliminary"
               :code #fhir/CodeableConcept
                      {:coding
                       [#fhir/Coding
                         {:system #fhir/uri "http://loinc.org"
                          :code #fhir/code "94564-2"}]}
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:put {:fhir/type :fhir/Observation :id "2"
               :status #fhir/code "final"
               :code #fhir/CodeableConcept
                      {:coding
                       [#fhir/Coding
                         {:system #fhir/uri "http://loinc.org"
                          :code #fhir/code "8462-4"}]}
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:put {:fhir/type :fhir/Observation :id "3"
               :status #fhir/code "preliminary"
               :code #fhir/CodeableConcept
                      {:coding
                       [#fhir/Coding
                         {:system #fhir/uri "http://loinc.org"
                          :code #fhir/code "8462-4"}]}
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

      (with-db [db node]
        (let [clauses [[["status" "final"] ["code" "http://loinc.org|94564-2"]]]]
          (given (pull-compartment-query db "Patient" "0" "Observation" clauses)
            count := 3
            [0 :id] := "0"
            [1 :id] := "1"
            [2 :id] := "2")

          (given (explain-compartment-query db "Patient" "Observation" clauses)
            :query-type := :compartment
            :scan-type := :ordered
            [:scan-clauses count] := 2
            [:scan-clauses 0 :code] := "status"
            [:scan-clauses 1 :code] := "code"
            :seek-clauses :? empty?))))))

(deftest compile-compartment-query-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]
      [:put {:fhir/type :fhir/Observation :id "0"
             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:system #fhir/uri "system-191514"
                  :code #fhir/code "code-191518"}]}}]
      [:put {:fhir/type :fhir/Observation :id "1"
             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

    (with-db [db node]
      (doseq [target [node db]]
        (testing "with invalid compartment"
          (given (d/compile-compartment-query target "Foo" "Observation")
            ::anom/category := ::anom/unsupported
            ::anom/message := "Unsupported `Foo` compartment query of type `Observation`."))

        (testing "with invalid sort clause"
          (given (d/compile-compartment-query target "Foo" "Observation"
                                              [[:sort "_id" :asc]])
            ::anom/category := ::anom/unsupported
            ::anom/message := "Sorting is unsupported in compartment queries."))

        (testing "without clauses"
          (given (let [query (d/compile-compartment-query
                              target "Patient" "Observation")]
                   (pull-compiled-compartment-query db query "0"))
            count := 2
            [0 :fhir/type] := :fhir/Observation
            [0 :id] := "0"
            [1 :fhir/type] := :fhir/Observation
            [1 :id] := "1")

          (testing "with start-id"
            (given (let [query (d/compile-compartment-query
                                target "Patient" "Observation")]
                     (pull-compiled-compartment-query db query "0" "1"))
              count := 1
              [0 :fhir/type] := :fhir/Observation
              [0 :id] := "1")))

        (testing "with code clause"
          (given (let [query (d/compile-compartment-query
                              target "Patient" "Observation"
                              [["code" "system-191514|code-191518"]])]
                   (pull-compiled-compartment-query db query "0"))
            count := 1
            [0 :fhir/type] := :fhir/Observation
            [0 :id] := "0"))))))

(deftest compile-compartment-query-lenient-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]
      [:put {:fhir/type :fhir/Observation :id "0"
             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:system #fhir/uri "system-191514"
                  :code #fhir/code "code-191518"}]}}]]]

    (with-db [db node]
      (doseq [target [node db]]
        (testing "with invalid sort clause"
          (given (ba/try-anomaly
                  (d/compile-compartment-query-lenient target "Foo" "Observation"
                                                       [[:sort "_id" :asc]]))
            ::anom/category := ::anom/unsupported
            ::anom/message := "Sorting is unsupported in compartment queries."))

        (testing "with system|code"
          (let [clauses [["code" "system-191514|code-191518"]]
                query (d/compile-compartment-query-lenient
                       target "Patient" "Observation"
                       clauses)]
            (given (pull-compiled-compartment-query db query "0")
              count := 1
              [0 :fhir/type] := :fhir/Observation
              [0 :id] := "0")

            (is (= clauses (d/query-clauses query)))

            (given (d/explain-query db query)
              :query-type := :compartment
              :scan-type := :ordered
              [:scan-clauses count] := 1
              [:scan-clauses 0 :code] := "code"
              :seek-clauses :? empty?)))

        (testing "with code only"
          (let [clauses [["code" "code-191518"]]
                query (d/compile-compartment-query-lenient
                       target "Patient" "Observation"
                       clauses)]
            (given (pull-compiled-compartment-query db query "0")
              count := 1
              [0 :fhir/type] := :fhir/Observation
              [0 :id] := "0")

            (is (= clauses (d/query-clauses query)))

            (given (d/explain-query db query)
              :query-type := :type
              :scan-type := :ordered
              [:scan-clauses count] := 3
              [:scan-clauses 0 :code] := "subject"
              [:scan-clauses 1 :code] := "performer"
              [:scan-clauses 2 :code] := "code"
              :seek-clauses :? empty?)))

        (testing "an unknown search-param is ignored"
          (let [query (d/compile-compartment-query-lenient
                       target "Patient" "Observation"
                       [["foo" "bar"]])]
            (given (pull-compiled-compartment-query db query "0")
              count := 1
              [0 :fhir/type] := :fhir/Observation
              [0 :id] := "0")

            (is (empty? (d/query-clauses query)))

            (given (d/explain-query db query)
              :query-type := :type
              :scan-type := :ordered
              [:scan-clauses count] := 2
              [:scan-clauses 0 :code] := "subject"
              [:scan-clauses 1 :code] := "performer"
              :seek-clauses :? empty?)))))))

(def ^:private unsupported-in-modifier-msg
  "Error in search parameter `%s:in`: Unsupported modifier `in` on search parameter `%s`.")

(deftest query-token-in-test
  (testing "the database doesn't support the in modifier"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Condition :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "http://fhir.de/CodeSystem/bfarm/icd-10-gm"
                    :code #fhir/code "C71.4"}]}}]]]

      (with-db [db node]
        (testing "type query"
          (given (d/type-query db "Condition" [["code:in" "url-150142"]])
            ::anom/category := ::anom/unsupported
            ::anom/message := (format unsupported-in-modifier-msg "code" "code")))

        (testing "lenient handling doesn't drop the clause"
          (given (d/compile-type-query-lenient db "Condition" [["code:in" "url-150142"]])
            ::anom/category := ::anom/unsupported
            ::anom/message := (format unsupported-in-modifier-msg "code" "code")))

        (testing "compartment query"
          (given (d/compartment-query db "Patient" "0" "Condition" [["code:in" "url-150142"]])
            ::anom/category := ::anom/unsupported
            ::anom/message := (format unsupported-in-modifier-msg "code" "code")))

        (testing "system query"
          (given (d/compile-system-query-lenient db [["_tag:in" "url-150142"]])
            ::anom/category := ::anom/unsupported
            ::anom/message := (format unsupported-in-modifier-msg "_tag" "_tag")))

        (testing "chained search param"
          (given (d/type-query db "Condition" [["subject:Patient.gender:in" "url-150142"]])
            ::anom/category := ::anom/unsupported
            ::anom/message := (format unsupported-in-modifier-msg "subject:Patient.gender" "gender")))

        (testing "the in modifier on a non-token search param stays unsupported"
          (given (d/type-query db "Patient" [["name:in" "url-150142"]])
            ::anom/category := ::anom/incorrect)))))

  (testing "an expanded value set is a plain token clause"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Condition :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
               :clinicalStatus
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "http://terminology.hl7.org/CodeSystem/condition-clinical"
                    :code #fhir/code "active"}]}
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "http://fhir.de/CodeSystem/bfarm/icd-10-gm"
                    :code #fhir/code "C71.4"}]}}]
        [:put {:fhir/type :fhir/Condition :id "1"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "http://fhir.de/CodeSystem/bfarm/icd-10-gm"
                    :code #fhir/code "C69.4"}]}}]]]

      (let [code-clause ["code"
                         "http://fhir.de/CodeSystem/bfarm/icd-10-gm|C69.4"
                         "http://fhir.de/CodeSystem/bfarm/icd-10-gm|C71.4"]]
        (with-db [db node]
          (testing "alone"
            (given-type-query db "Condition" [code-clause]
              count := 2
              [0 :id] := "0"
              [1 :id] := "1"))

          (testing "combined with another clause"
            (given-type-query db "Condition" [code-clause ["clinical-status" "active"]]
              count := 1
              [0 :id] := "0"))

          (testing "in a compartment query"
            (given (pull-compartment-query db "Patient" "0" "Condition" [code-clause])
              count := 2))

          (testing "in a reverse chain"
            (given-type-query db "Patient" [["_has:Condition:patient:code" "http://fhir.de/CodeSystem/bfarm/icd-10-gm|C71.4"]]
              count := 1)))))))

(deftest patient-compartment-last-change-t-test
  (testing "non-existing patient"
    (with-system [{:blaze.db/keys [node]} config]

      (testing "just returns nil"
        (with-db [db node]
          (is (nil? (d/patient-compartment-last-change-t db "0")))))))

  (testing "single patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (testing "has no resources in its compartment"
        (with-db [db node]
          (is (nil? (d/patient-compartment-last-change-t db "0")))))))

  (testing "observation created in same transaction as patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

      (with-db [db node]
        (is (= 1 (d/patient-compartment-last-change-t db "0"))))))

  (testing "observation created after the patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]
       [[:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

      (testing "the last change comes from the second transaction"
        (with-db [db node]
          (is (= 2 (d/patient-compartment-last-change-t db "0")))))

      (testing "at t=1 there was no change"
        (with-db [db node 1]
          (is (nil? (d/patient-compartment-last-change-t db "0")))))))

  (testing "patient with last change in t=1 isn't affected by later patient added in t=2"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]
       [[:put {:fhir/type :fhir/Patient :id "1"}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/1"}}]]]

      (with-db [db node]
        (is (nil? (d/patient-compartment-last-change-t db "0")))))))

(defn- patient-compartment-last-change-ts [db]
  (into
   #{}
   (d/patient-compartment-last-change-t-xf
    db (fn [handle t] [(:id handle) t]))
   (d/type-list db "Patient")))

(deftest patient-compartment-last-change-t-xf-test
  (with-system-data [{:blaze.db/keys [node]} config]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]
      [:put {:fhir/type :fhir/Patient :id "1"}]]
     [[:put {:fhir/type :fhir/Observation :id "0"
             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

    (testing "the last change of patient 0 comes from the second transaction and patient 1 has no resources"
      (with-db [db node]
        (is (= #{["0" 2] ["1" nil]} (patient-compartment-last-change-ts db)))))

    (testing "at t=1 there was no change"
      (with-db [db node 1]
        (is (= #{["0" nil] ["1" nil]} (patient-compartment-last-change-ts db)))))

    (testing "early termination"
      (with-db [db node]
        (is (= 1 (count (into [] (comp (d/patient-compartment-last-change-t-xf db vector) (take 1))
                              (d/type-list db "Patient")))))))

    (testing "without input"
      (with-db [db node]
        (is (empty? (into [] (d/patient-compartment-last-change-t-xf db vector) [])))))))

(defmethod ig/init-key ::defective-resource-store [_ {:keys [hashes-to-store]}]
  (let [store (atom {})]
    (reify rs/ResourceStore
      (-get [_ key]
        (ac/completed-future (get @store (second key))))
      (-multi-get [_ keys]
        (ac/completed-future
         (into
          {}
          (keep
           (fn [[_type hash :as key]]
             (some->> (get @store hash) (vector key))))
          keys)))
      (-put [_ entries]
        (swap! store merge (select-keys entries hashes-to-store))
        (ac/completed-future nil)))))

(defn- defective-resource-store-config
  "Returns the config of a system only storing resource contents of given hashes."
  [& hashes-to-store]
  (merge-with
   merge
   config
   {:blaze.db/node
    {:resource-store (ig/ref ::defective-resource-store)}
    :blaze.db/resource-cache
    {:resource-store (ig/ref ::defective-resource-store)}
    ::node/resource-indexer
    {:resource-store (ig/ref ::defective-resource-store)}
    ::defective-resource-store
    {:hashes-to-store hashes-to-store}}))

(deftest pull-test
  (testing "success"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (with-db [db node]
        (let [resource-handle (d/resource-handle db "Patient" "0")]
          (doseq [target [node db]]
            (given @(d/pull target resource-handle)
              :fhir/type := :fhir/Patient
              :id := "0"
              [:meta :versionId] := #fhir/id "1"
              [:meta :lastUpdated] := #fhir/instant #system/date-time "1970-01-01T00:00:00Z")))))

    (testing "summary"
      (testing "CodeSystem"
        (with-system-data [{:blaze.db/keys [node]} config]
          [[[:put {:fhir/type :fhir/CodeSystem :id "0"
                   :url #fhir/uri "system-115910"
                   :version #fhir/string "version-170327"
                   :content #fhir/code "complete"
                   :concept
                   [{:fhir/type :fhir.CodeSystem/concept
                     :code #fhir/code "code-115927"}]}]]]

          (with-db [db node]
            (let [resource-handle (d/resource-handle db "CodeSystem" "0")]
              (doseq [target [node db]]
                (given @(d/pull target resource-handle :summary)
                  :fhir/type := :fhir/CodeSystem
                  :id := "0"
                  [:meta :versionId] := #fhir/id "1"
                  [:meta :lastUpdated] := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"
                  [:meta :tag 0 :system] := #fhir/uri "http://terminology.hl7.org/CodeSystem/v3-ObservationValue"
                  [:meta :tag 0 :code] := #fhir/code "SUBSETTED"
                  :url := #fhir/uri "system-115910"
                  :version := #fhir/string "version-170327"
                  :content := #fhir/code "complete"
                  :concept := nil))))))

      (testing "ValueSet"
        (with-system-data [{:blaze.db/keys [node]} config]
          [[[:put {:fhir/type :fhir/ValueSet :id "0"
                   :url #fhir/uri "value-set-154043"
                   :compose
                   {:fhir/type :fhir.ValueSet/compose
                    :include
                    [{:fhir/type :fhir.ValueSet.compose/include
                      :system #fhir/uri "system-115910"}]}}]]]

          (with-db [db node]
            (let [resource-handle (d/resource-handle db "ValueSet" "0")]
              (doseq [target [node db]]
                (given @(d/pull target resource-handle :summary)
                  :fhir/type := :fhir/ValueSet
                  :id := "0"
                  [:meta :versionId] := #fhir/id "1"
                  [:meta :lastUpdated] := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"
                  [:meta :tag 0 :system] := #fhir/uri "http://terminology.hl7.org/CodeSystem/v3-ObservationValue"
                  [:meta :tag 0 :code] := #fhir/code "SUBSETTED"
                  :url := #fhir/uri "value-set-154043"
                  :compose := nil))))))))

  (testing "resource content not-found"
    (with-system-data [{:blaze.db/keys [node]} (defective-resource-store-config)]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (with-db [db node]
        (let [resource-handle (d/resource-handle db "Patient" "0")]
          (doseq [target [node db]]
            (given-failed-future (d/pull target resource-handle)
              ::anom/category := ::anom/not-found
              ::anom/message := (format "The resource content of `Patient/0` with hash `%s` was not found."
                                        (:hash resource-handle)))))))))

(deftest pull-content-test
  (testing "success"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (with-db [db node]
        (let [resource-handle (d/resource-handle db "Patient" "0")]
          (doseq [target [node db]]
            (given @(d/pull-content target resource-handle)
              :fhir/type := :fhir/Patient
              :id := "0"
              :meta := nil))))))

  (testing "resource content not-found"
    (with-system-data [{:blaze.db/keys [node]} (defective-resource-store-config)]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (with-db [db node]
        (let [resource-handle (d/resource-handle db "Patient" "0")]
          (given-failed-future (d/pull-content node resource-handle)
            ::anom/category := ::anom/not-found
            ::anom/message := (format "The resource content of `Patient/0` with hash `%s` was not found."
                                      (:hash resource-handle))))))))

(deftest pull-many-test
  (doseq [skip-cache-insertion [true false nil]]
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "system-191514"
                    :code #fhir/code "code-191518"}]}}]]]

      (with-db [db node]
        (doseq [target [node db]]
          (given @(d/pull-many
                   target (vec (d/type-list db "Observation"))
                   (cond-> {}
                     (some? skip-cache-insertion)
                     (assoc :skip-cache-insertion? skip-cache-insertion)))
            count := 1
            [0 :fhir/type] := :fhir/Observation
            [0 :id] := "0"
            [0 :meta :tag] :? empty?
            [0 :code :coding 0 :code] := #fhir/code "code-191518"
            [0 :subject :reference] := #fhir/string "Patient/0")))))

  (testing "summary"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/CodeSystem :id "0"
               :url #fhir/uri "system-115910"
               :version #fhir/string "version-170327"
               :content #fhir/code "complete"
               :concept
               [{:fhir/type :fhir.CodeSystem/concept
                 :code #fhir/code "code-115927"}]}]
        [:put {:fhir/type :fhir/ValueSet :id "0"
               :url #fhir/uri "value-set-154043"
               :compose
               {:fhir/type :fhir.ValueSet/compose
                :include
                [{:fhir/type :fhir.ValueSet.compose/include
                  :system #fhir/uri "system-115910"}]}}]]]

      (with-db [db node]
        (let [code-system-handle (d/resource-handle db "CodeSystem" "0")
              value-set-handle (d/resource-handle db "ValueSet" "0")]
          (doseq [target [node db]]
            (given @(d/pull-many target [code-system-handle value-set-handle] {:variant :summary})
              count := 2
              [0 :fhir/type] := :fhir/CodeSystem
              [0 :id] := "0"
              [0 :meta :versionId] := #fhir/id "1"
              [0 :meta :lastUpdated] := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"
              [0 :meta :tag 0 :system] := #fhir/uri "http://terminology.hl7.org/CodeSystem/v3-ObservationValue"
              [0 :meta :tag 0 :code] := #fhir/code "SUBSETTED"
              [0 :url] := #fhir/uri "system-115910"
              [0 :version] := #fhir/string "version-170327"
              [0 :content] := #fhir/code "complete"
              [0 :concept] := nil
              [1 :fhir/type] := :fhir/ValueSet
              [1 :id] := "0"
              [1 :meta :versionId] := #fhir/id "1"
              [1 :meta :lastUpdated] := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"
              [1 :meta :tag 0 :system] := #fhir/uri "http://terminology.hl7.org/CodeSystem/v3-ObservationValue"
              [1 :meta :tag 0 :code] := #fhir/code "SUBSETTED"
              [1 :url] := #fhir/uri "value-set-154043"
              [1 :compose] := nil))))))

  (testing "pull only certain elements"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "system-191514"
                    :code #fhir/code "code-191518"}]}}]]]

      (with-db [db node]
        (doseq [target [node db]]
          (given @(d/pull-many target (vec (d/type-list db "Observation")) {:elements [:subject]})
            count := 1
            [0 :fhir/type] := :fhir/Observation
            [0 :id] := "0"
            [0 :meta :tag 0 :system] := #fhir/uri "http://terminology.hl7.org/CodeSystem/v3-ObservationValue"
            [0 :meta :tag 0 :code] := #fhir/code "SUBSETTED"
            [0 :code] := nil
            [0 :subject :reference] := #fhir/string "Patient/0")))))

  (testing "pull a single non-existing hash"
    (with-system-data [{:blaze.db/keys [node]} (defective-resource-store-config)]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (with-db [db node]
        (let [resource-handle (d/resource-handle db "Patient" "0")]
          (given-failed-future (d/pull-many node [resource-handle])
            ::anom/category := ::anom/not-found
            ::anom/message := (format "The resource content of `Patient/0` with hash `%s` was not found."
                                      (:hash resource-handle)))))))

  (testing "pull an existing and a non-existing hash"
    (let [patient-0 {:fhir/type :fhir/Patient :id "0"}
          patient-hash-0 (hash/generate patient-0)]
      (with-system-data [{:blaze.db/keys [node]} (defective-resource-store-config patient-hash-0)]
        [[[:put patient-0]
          [:put {:fhir/type :fhir/Patient :id "1"}]]]

        (with-db [db node]
          (let [existing-rh (d/resource-handle db "Patient" "0")
                non-existing-rh (d/resource-handle db "Patient" "1")]
            (given-failed-future (d/pull-many node [existing-rh non-existing-rh])
              ::anom/category := ::anom/not-found
              ::anom/message := (format "The resource content of `Patient/1` with hash `%s` was not found."
                                        (:hash non-existing-rh)))))))))

(deftest pull-fn-test
  (testing "success"
    (doseq [skip-cache-insertion [true false nil]]
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

        (with-db [db node]
          (let [resource-handle (d/resource-handle db "Patient" "0")]
            (doseq [target [node db]]
              (let [pull (d/pull-fn
                          target
                          (cond-> {}
                            (some? skip-cache-insertion)
                            (assoc :skip-cache-insertion? skip-cache-insertion)))]
                (given @(pull resource-handle)
                  :fhir/type := :fhir/Patient
                  :id := "0"
                  [:meta :versionId] := #fhir/id "1"
                  [:meta :lastUpdated] := #fhir/instant #system/date-time "1970-01-01T00:00:00Z"))))))))

  (testing "summary"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/CodeSystem :id "0"
               :url #fhir/uri "system-115910"
               :version #fhir/string "version-170327"
               :content #fhir/code "complete"
               :concept
               [{:fhir/type :fhir.CodeSystem/concept
                 :code #fhir/code "code-115927"}]}]]]

      (with-db [db node]
        (let [resource-handle (d/resource-handle db "CodeSystem" "0")]
          (doseq [target [node db]]
            (let [pull (d/pull-fn target {:variant :summary})]
              (given @(pull resource-handle)
                :fhir/type := :fhir/CodeSystem
                :id := "0"
                [:meta :versionId] := #fhir/id "1"
                [:meta :tag 0 :system] := #fhir/uri "http://terminology.hl7.org/CodeSystem/v3-ObservationValue"
                [:meta :tag 0 :code] := #fhir/code "SUBSETTED"
                :url := #fhir/uri "system-115910"
                :version := #fhir/string "version-170327"
                :content := #fhir/code "complete"
                :concept := nil)))))))

  (testing "pull only certain elements"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "system-191514"
                    :code #fhir/code "code-191518"}]}}]]]

      (with-db [db node]
        (let [resource-handle (d/resource-handle db "Observation" "0")]
          (doseq [target [node db]]
            (let [pull (d/pull-fn target {:elements [:subject]})]
              (given @(pull resource-handle)
                :fhir/type := :fhir/Observation
                :id := "0"
                [:meta :tag 0 :system] := #fhir/uri "http://terminology.hl7.org/CodeSystem/v3-ObservationValue"
                [:meta :tag 0 :code] := #fhir/code "SUBSETTED"
                :code := nil
                [:subject :reference] := #fhir/string "Patient/0")))))))

  (testing "deleted resource"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]
       [[:delete "Patient" "0"]]]

      (with-db [db node]
        (let [resource-handle (d/resource-handle db "Patient" "0")]
          (doseq [target [node db]]
            (let [pull (d/pull-fn target)]
              (given @(pull resource-handle)
                :fhir/type := :fhir/Patient
                :id := "0"
                [:meta :versionId] := #fhir/id "2"
                [meta :blaze.db/op] := :delete)))))))

  (testing "resource content not-found"
    (with-system-data [{:blaze.db/keys [node]} (defective-resource-store-config)]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (with-db [db node]
        (let [resource-handle (d/resource-handle db "Patient" "0")]
          (doseq [target [node db]]
            (let [pull (d/pull-fn target)]
              (given-failed-future (pull resource-handle)
                ::anom/category := ::anom/not-found
                ::anom/message := (format "The resource content of `Patient/0` with hash `%s` was not found."
                                          (:hash resource-handle))))))))))

(deftest pull-opts-spec-test
  (testing "valid"
    (are [opts] (s/valid? :blaze.db/pull-opts opts)
      {}
      {:variant :summary}
      {:elements [:subject]}))

  (testing "invalid"
    (is (not (s/valid? :blaze.db/pull-opts "not-a-map")))))

;; ---- Instance-Level History Functions --------------------------------------

(deftest instance-history-test
  (testing "a new node has an empty instance history"
    (with-system [{:blaze.db/keys [node]} config]
      (with-db [db node]
        (is (coll/empty? (d/instance-history db "Patient" "0")))
        (is (zero? (total-num-of-instance-changes db "Patient" "0"))))))

  (testing "a node with one patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (testing "has one history entry"
        (with-db [db node]
          (is (= 1 (total-num-of-instance-changes db "Patient" "0")))))

      (testing "contains that patient"
        (with-db [db node]
          (given (pull-instance-history db "Patient" "0")
            count := 1
            [0 :fhir/type] := :fhir/Patient
            [0 :id] := "0"
            [0 :meta :versionId] := #fhir/id "1")))

      (testing "has an empty history on another patient"
        (with-db [db node]
          (is (coll/empty? (d/instance-history db "Patient" "1")))
          (is (zero? (total-num-of-instance-changes db "Patient" "1")))))))

  (testing "a node with one deleted patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]
       [[:delete "Patient" "0"]]]

      (testing "has two history entries"
        (with-db [db node]
          (is (= 2 (total-num-of-instance-changes db "Patient" "0")))))

      (with-db [db node]
        (let [patients (pull-instance-history db "Patient" "0")]
          (is (= 2 (count patients)))

          (testing "the first history entry is the patient marked as deleted"
            (given patients
              [0 :fhir/type] := :fhir/Patient
              [0 :id] := "0"
              [0 :meta :versionId] := #fhir/id "2"
              [0 meta :blaze.db/op] := :delete))

          (testing "the second history entry is the patient marked as created"
            (given patients
              [1 :fhir/type] := :fhir/Patient
              [1 :id] := "0"
              [1 :meta :versionId] := #fhir/id "1"
              [1 meta :blaze.db/op] := :put))))))

  (testing "a node with one patient with two versions and another patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]
        [:put {:fhir/type :fhir/Patient :id "1"}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean false}]]]

      (testing "the first patient has two history entries"
        (with-db [db node]
          (is (= 2 (total-num-of-instance-changes db "Patient" "0")))))

      (testing "contains both versions in reverse transaction order"
        (with-db [db node]
          (given (pull-instance-history db "Patient" "0")
            count := 2
            [0 :active] := #fhir/boolean false
            [1 :active] := #fhir/boolean true)))

      (testing "it is possible to start with the older transaction"
        (with-db [db node]
          (given (pull-instance-history db "Patient" "0" 1)
            count := 1
            [0 :active] := #fhir/boolean true)))

      (testing "overshooting the start-t returns an empty collection"
        (with-db [db node]
          (is (coll/empty? (d/instance-history db "Patient" "0" 0)))))))

  (testing "using since"
    (with-system-data [{:blaze.db/keys [node] :blaze.test/keys [system-clock]}
                       system-clock-config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (Thread/sleep 2000)
      (let [since (bt/instant system-clock)
            _ (Thread/sleep 2000)]
        (with-db [db node @(d/transact node [[:put {:fhir/type :fhir/Patient :id "0"
                                                    :active #fhir/boolean true}]])]
          (testing "has one history entry"
            (is (= 1 (total-num-of-instance-changes (d/since db since) "Patient" "0"))))

          (testing "contains the patient"
            (given (pull-instance-history (d/since db since) "Patient" "0")
              count := 1
              [0 :id] := "0"))))))

  (testing "the database is immutable"
    (testing "while updating a patient"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean false}]]]

        (with-db [db node]
          @(d/transact node [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]])

          (testing "the original database"
            (testing "has still only one history entry"
              (is (= 1 (total-num-of-instance-changes db "Patient" "0"))))

            (testing "contains still the original patient"
              (given (pull-instance-history db "Patient" "0")
                count := 1
                [0 :fhir/type] := :fhir/Patient
                [0 :id] := "0"
                [0 :active] := #fhir/boolean false
                [0 :meta :versionId] := #fhir/id "1")))))))

  (testing "doesn't spill over into other IDs with the same prefix"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "a"}]
        [:put {:fhir/type :fhir/Patient :id "aa"}]]]

      (testing "the original database"
        (testing "has still only one history entry"
          (with-db [db node]
            (is (= 1 (total-num-of-instance-changes db "Patient" "a")))))

        (testing "contains still the original patient"
          (with-db [db node]
            (given (pull-instance-history db "Patient" "a")
              count := 1
              [0 :fhir/type] := :fhir/Patient
              [0 :id] := "a"
              [0 :meta :versionId] := #fhir/id "1")))))))

(deftest historic-resource-handle-test
  (testing "a new node has no historic resource handles"
    (with-system [{:blaze.db/keys [node]} config]
      (with-db [db node]
        (is (nil? (d/historic-resource-handle db "Patient" "0" 0))))))

  (testing "a patient with three versions and another patient changed in between"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "male"}]]
       [[:put {:fhir/type :fhir/Patient :id "1"}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "female"}]]
       [[:delete "Patient" "0"]]]

      (with-db [db node]
        (testing "returns the historic version"
          (given (d/historic-resource-handle db "Patient" "0" 1)
            :fhir/type := :fhir/Patient
            :id := "0"
            :t := 1
            :op := :put)

          (given (d/historic-resource-handle db "Patient" "0" 3)
            :t := 3
            :op := :put))

        (testing "returns the current version, also if it's a deletion"
          (given (d/historic-resource-handle db "Patient" "0" 4)
            :t := 4
            :op := :delete))

        (testing "returns nil at a t at which only the other patient changed"
          (is (nil? (d/historic-resource-handle db "Patient" "0" 2))))

        (testing "returns nil at a t after the t of the database"
          (is (nil? (d/historic-resource-handle db "Patient" "0" 5))))

        (testing "returns nil on another patient at the t of a version"
          (is (nil? (d/historic-resource-handle db "Patient" "1" 1)))))))

  (testing "a deleted historic version"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "male"}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "female"}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "other"}]]
       [[:delete-history-version "Patient" "0" 2]]]

      (with-db [db node]
        (testing "returns nil on the deleted version"
          (is (nil? (d/historic-resource-handle db "Patient" "0" 2))))

        (testing "doesn't return the older version instead"
          (given (d/historic-resource-handle db "Patient" "0" 1)
            :t := 1)))))

  (testing "a history deleted with delete-history"
    (with-system-data [{:blaze.db/keys [node]} config]
      (conj
       (mapv (fn [i] [[:put {:fhir/type :fhir/Patient :id "0"
                             :active (type/boolean (even? i))}]])
             (range 10))
       [[:delete-history "Patient" "0"]])

      (with-db [db node]
        (testing "returns nil on the purged versions"
          (doseq [t (range 1 10)]
            (is (nil? (d/historic-resource-handle db "Patient" "0" t)))))

        (testing "looks up the version without walking the purged older versions"
          (let [nexts (atom 0)
                next! kv/next!]
            (with-redefs [kv/next! (fn [iter] (swap! nexts inc) (next! iter))]
              (is (nil? (d/historic-resource-handle db "Patient" "0" 9))))
            (is (zero? @nexts))))

        (testing "returns the current version"
          (given (d/historic-resource-handle db "Patient" "0" 10)
            :t := 10))))))

;; ---- Type-Level History Functions ------------------------------------------

(deftest type-history-test
  (testing "a new node has an empty type history"
    (with-system [{:blaze.db/keys [node]} config]
      (with-db [db node]
        (is (coll/empty? (d/type-history db "Patient")))
        (is (zero? (total-num-of-type-changes db "Patient"))))))

  (testing "a node with one patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (testing "has one history entry"
        (with-db [db node]
          (is (= 1 (total-num-of-type-changes db "Patient")))))

      (testing "contains that patient"
        (with-db [db node]
          (given (pull-type-history db "Patient")
            count := 1
            [0 :fhir/type] := :fhir/Patient
            [0 :id] := "0"
            [0 :meta :versionId] := #fhir/id "1")))

      (testing "has an empty observation history"
        (with-db [db node]
          (is (coll/empty? (d/type-history db "Observation")))
          (is (zero? (total-num-of-type-changes db "Observation")))))))

  (testing "a node with one deleted patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]
       [[:delete "Patient" "0"]]]

      (testing "has two history entries"
        (with-db [db node]
          (is (= 2 (total-num-of-type-changes db "Patient")))))

      (with-db [db node]
        (let [patients (pull-type-history db "Patient")]
          (is (= 2 (count patients)))

          (testing "the first history entry is the patient marked as deleted"
            (given patients
              [0 :fhir/type] := :fhir/Patient
              [0 :id] := "0"
              [0 :meta :versionId] := #fhir/id "2"
              [0 meta :blaze.db/op] := :delete))

          (testing "the second history entry is the patient marked as created"
            (given patients
              [1 :fhir/type] := :fhir/Patient
              [1 :id] := "0"
              [1 :meta :versionId] := #fhir/id "1"
              [1 meta :blaze.db/op] := :put))))))

  (testing "a node with two patients in two transactions"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]
       [[:put {:fhir/type :fhir/Patient :id "1"}]]]

      (testing "has two history entries"
        (with-db [db node]
          (is (= 2 (total-num-of-type-changes db "Patient")))))

      (testing "contains both patients in reverse transaction order"
        (with-db [db node]
          (given (vec (d/type-history db "Patient"))
            count := 2
            [0 :id] := "1"
            [1 :id] := "0")))

      (testing "it is possible to start with the older transaction"
        (with-db [db node]
          (given (vec (d/type-history db "Patient" 1))
            count := 1
            [0 :id] := "0")))

      (testing "overshooting the start-t returns an empty collection"
        (with-db [db node]
          (is (coll/empty? (d/type-history db "Patient" 0)))))))

  (testing "a node with two patients in one transaction"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Patient :id "1"}]]]

      (testing "has two history entries"
        (with-db [db node]
          (is (= 2 (total-num-of-type-changes db "Patient")))))

      (testing "contains both patients in the order of their ids"
        (with-db [db node]
          (given (pull-type-history db "Patient")
            count := 2
            [0 :id] := "0"
            [1 :id] := "1")))

      (testing "it is possible to start with the second patient"
        (with-db [db node]
          (given (pull-type-history db "Patient" 1 "1")
            count := 1
            [0 :id] := "1")))))

  (testing "using since"
    (with-system-data [{:blaze.db/keys [node] :blaze.test/keys [system-clock]}
                       system-clock-config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (Thread/sleep 200)
      (let [since (bt/instant system-clock)
            _ (Thread/sleep 200)]
        (with-db [db node @(d/transact node [[:put {:fhir/type :fhir/Patient :id "1"}]])]
          (testing "the total number of changes is missing"
            (is (nil? (total-num-of-type-changes (d/since db since) "Patient"))))

          (testing "contains the patient"
            (given (pull-type-history (d/since db since) "Patient")
              count := 1
              [0 :id] := "1"))))))

  (testing "the database is immutable"
    (testing "while updating a patient"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean false}]]]

        (with-db [db node]
          @(d/transact node [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]])

          (testing "the original database"
            (testing "has still only one history entry"
              (is (= 1 (total-num-of-type-changes db "Patient"))))

            (testing "contains still the original patient"
              (given (pull-type-history db "Patient")
                count := 1
                [0 :fhir/type] := :fhir/Patient
                [0 :id] := "0"
                [0 :active] := #fhir/boolean false
                [0 :meta :versionId] := #fhir/id "1"))))))

    (testing "while adding another patient"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

        (with-db [db node]
          @(d/transact node [[:put {:fhir/type :fhir/Patient :id "1"}]])

          (testing "the original database"
            (testing "has still only one history entry"
              (is (= 1 (total-num-of-type-changes db "Patient"))))

            (testing "contains still the first patient"
              (given (pull-type-history db "Patient")
                count := 1
                [0 :fhir/type] := :fhir/Patient
                [0 :id] := "0"
                [0 :meta :versionId] := #fhir/id "1"))))))))

;; ---- System-Level History Functions ----------------------------------------

(deftest system-history-test
  (testing "a new node has an empty system history"
    (with-system [{:blaze.db/keys [node]} config]
      (with-db [db node]
        (is (coll/empty? (d/system-history db)))
        (is (zero? (total-num-of-system-changes db))))))

  (testing "a node with one patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (testing "has one history entry"
        (with-db [db node]
          (is (= 1 (total-num-of-system-changes db)))))

      (testing "contains that patient"
        (with-db [db node]
          (given (pull-system-history db)
            count := 1
            [0 :fhir/type] := :fhir/Patient
            [0 :id] := "0"
            [0 :meta :versionId] := #fhir/id "1")))))

  (testing "a node with one deleted patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]
       [[:delete "Patient" "0"]]]

      (testing "has two history entries"
        (with-db [db node]
          (is (= 2 (total-num-of-system-changes db)))))

      (with-db [db node]
        (let [patients (pull-system-history db)]
          (is (= 2 (count patients)))

          (testing "the first history entry is the patient marked as deleted"
            (given patients
              [0 :fhir/type] := :fhir/Patient
              [0 :id] := "0"
              [0 :meta :versionId] := #fhir/id "2"
              [0 meta :blaze.db/op] := :delete))

          (testing "the second history entry is the patient marked as created"
            (given patients
              [1 :fhir/type] := :fhir/Patient
              [1 :id] := "0"
              [1 :meta :versionId] := #fhir/id "1"
              [1 meta :blaze.db/op] := :put))))))

  (testing "a node with one patient and one observation in two transactions"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]
       [[:put {:fhir/type :fhir/Observation :id "0"}]]]

      (testing "has two history entries"
        (with-db [db node]
          (is (= 2 (total-num-of-system-changes db)))))

      (testing "contains both resources in reverse transaction order"
        (with-db [db node]
          (given (pull-system-history db)
            count := 2
            [0 :fhir/type] := :fhir/Observation
            [1 :fhir/type] := :fhir/Patient)))

      (testing "it is possible to start with the older transaction"
        (with-db [db node]
          (given (pull-system-history db 1)
            count := 1
            [0 :fhir/type] := :fhir/Patient)))))

  (testing "a node with one patient and one observation in one transaction"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Observation :id "0"}]]]

      (testing "has two history entries"
        (with-db [db node]
          (is (= 2 (total-num-of-system-changes db)))))

      (testing "contains both resources in the order of their type hashes"
        (with-db [db node]
          (given (pull-system-history db)
            count := 2
            [0 :fhir/type] := :fhir/Observation
            [1 :fhir/type] := :fhir/Patient)))

      (testing "it is possible to start with the patient"
        (with-db [db node]
          (given (pull-system-history db 1 "Patient")
            count := 1
            [0 :fhir/type] := :fhir/Patient)))))

  (testing "a node with two patients in one transaction"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Patient :id "1"}]]]

      (testing "has two history entries"
        (with-db [db node]
          (is (= 2 (total-num-of-system-changes db)))))

      (testing "contains both patients"
        (with-db [db node]
          (given (pull-system-history db)
            count := 2
            [0 :id] := "0"
            [1 :id] := "1")))

      (testing "it is possible to start with the second patient"
        (with-db [db node]
          (given (pull-system-history db 1 "Patient" "1")
            count := 1
            [0 :id] := "1")))))

  (testing "using since"
    (with-system-data [{:blaze.db/keys [node] :blaze.test/keys [system-clock]}
                       system-clock-config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (Thread/sleep 200)
      (let [since (bt/instant system-clock)
            _ (Thread/sleep 200)]
        (with-db [db node @(d/transact node [[:put {:fhir/type :fhir/Patient :id "1"}]])]
          (testing "the total number of changes is missing"
            (is (nil? (total-num-of-system-changes (d/since db since)))))

          (testing "contains the patient"
            (given (pull-system-history (d/since db since))
              count := 1
              [0 :id] := "1"))))))

  (testing "the database is immutable"
    (testing "while updating a patient"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean false}]]]

        (with-db [db node]
          @(d/transact node [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]])

          (testing "the original database"
            (testing "has still only one history entry"
              (is (= 1 (total-num-of-system-changes db))))

            (testing "contains still the original patient"
              (given (pull-system-history db)
                count := 1
                [0 :fhir/type] := :fhir/Patient
                [0 :id] := "0"
                [0 :active] := #fhir/boolean false
                [0 :meta :versionId] := #fhir/id "1"))))))

    (testing "while adding another patient"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

        (with-db [db node]
          @(d/transact node [[:put {:fhir/type :fhir/Patient :id "1"}]])

          (testing "the original database"
            (testing "has still only one history entry"
              (is (= 1 (total-num-of-system-changes db))))

            (testing "contains still the first patient"
              (given (pull-system-history db)
                count := 1
                [0 :fhir/type] := :fhir/Patient
                [0 :id] := "0"
                [0 :meta :versionId] := #fhir/id "1"))))))))

(defn- settable-clock
  "Returns a clock that always shows the instant in the atom `instant`."
  [instant]
  (proxy [Clock] []
    (instant [] @instant)))

(deftest history-stats-test
  (testing "a new node has no changes"
    (with-system [{:blaze.db/keys [node]} config]
      (with-db [db node]
        (given (d/instance-history-stats db "Patient" "0")
          :num-changes := 0
          :last-change-t := nil)
        (given (d/type-history-stats db "Patient")
          :num-changes := 0
          :last-change-t := nil)
        (given (d/system-history-stats db)
          :num-changes := 0
          :last-change-t := nil))))

  (testing "the last change is the one of the newest version"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean false}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

      (with-db [db node]
        (given (d/instance-history-stats db "Patient" "0")
          :num-changes := 2
          :last-change-t := 2)
        (given (d/type-history-stats db "Patient")
          :num-changes := 2
          :last-change-t := 2)
        (given (d/system-history-stats db)
          :num-changes := 2
          :last-change-t := 2))

      (testing "changes of other resources"
        (with-db [db node @(d/transact node [[:put {:fhir/type :fhir/Patient :id "1"}]])]
          (testing "don't change the instance history"
            (given (d/instance-history-stats db "Patient" "0")
              :num-changes := 2
              :last-change-t := 2))

          (testing "change the type history"
            (given (d/type-history-stats db "Patient")
              :num-changes := 3
              :last-change-t := 3))))

      (testing "changes of other types"
        (with-db [db node @(d/transact node [[:put {:fhir/type :fhir/Medication :id "0"}]])]
          (testing "don't change the type history"
            (given (d/type-history-stats db "Patient")
              :num-changes := 3
              :last-change-t := 3))

          (testing "change the system history"
            (given (d/system-history-stats db)
              :num-changes := 4
              :last-change-t := 4))))))

  (testing "a deletion is a change"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]
       [[:delete "Patient" "0"]]]

      (with-db [db node]
        (given (d/instance-history-stats db "Patient" "0")
          :num-changes := 2
          :last-change-t := 2)
        (given (d/type-history-stats db "Patient")
          :num-changes := 2
          :last-change-t := 2)
        (given (d/system-history-stats db)
          :num-changes := 2
          :last-change-t := 2))))

  (testing "deleting the history is a change"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean false}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

      (with-db [db-before node]
        (with-db [db node @(d/transact node [[:delete-history "Patient" "0"]])]
          (given (d/instance-history-stats db "Patient" "0")
            :num-changes := 1
            :last-change-t := 3)
          (given (d/type-history-stats db "Patient")
            :num-changes := 1
            :last-change-t := 3)
          (given (d/system-history-stats db)
            :num-changes := 1
            :last-change-t := 3))

        (testing "but not in the database before"
          (given (d/instance-history-stats db-before "Patient" "0")
            :num-changes := 2
            :last-change-t := 2)
          (given (d/type-history-stats db-before "Patient")
            :num-changes := 2
            :last-change-t := 2)
          (given (d/system-history-stats db-before)
            :num-changes := 2
            :last-change-t := 2))

        (testing "but not if there are no old versions left"
          (with-db [db node @(d/transact node [[:delete-history "Patient" "0"]])]
            (is (= 4 (d/t db)))
            (given (d/instance-history-stats db "Patient" "0")
              :num-changes := 1
              :last-change-t := 3)
            (given (d/type-history-stats db "Patient")
              :num-changes := 1
              :last-change-t := 3)
            (given (d/system-history-stats db)
              :num-changes := 1
              :last-change-t := 3)))

        (testing "a new version is the last change again"
          (with-db [db node @(d/transact node [[:put {:fhir/type :fhir/Patient :id "0"}]])]
            (given (d/instance-history-stats db "Patient" "0")
              :num-changes := 2
              :last-change-t := 5)
            (given (d/type-history-stats db "Patient")
              :num-changes := 2
              :last-change-t := 5)
            (given (d/system-history-stats db)
              :num-changes := 2
              :last-change-t := 5))))))

  (testing "deleting a single version is a change"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean false}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]
       [[:delete-history-version "Patient" "0" 2]]
       [[:delete-history-version "Patient" "0" 1]]]

      (with-db [db node 4]
        (given (d/instance-history-stats db "Patient" "0")
          :num-changes := 2
          :last-change-t := 4))

      (with-db [db node]
        (given (d/instance-history-stats db "Patient" "0")
          :num-changes := 1
          :last-change-t := 5)
        (given (d/type-history-stats db "Patient")
          :num-changes := 1
          :last-change-t := 5)
        (given (d/system-history-stats db)
          :num-changes := 1
          :last-change-t := 5))))

  (testing "a failed transaction isn't a change"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (given-failed-future (d/transact node [[:create {:fhir/type :fhir/Patient :id "0"}]])
        ::anom/category := ::anom/conflict)

      (with-db [db node]
        (given (d/instance-history-stats db "Patient" "0")
          :num-changes := 1
          :last-change-t := 1)
        (given (d/type-history-stats db "Patient")
          :num-changes := 1
          :last-change-t := 1)
        (given (d/system-history-stats db)
          :num-changes := 1
          :last-change-t := 1))))

  (testing "doesn't spill over into other IDs with the same prefix"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "a"}]]
       [[:put {:fhir/type :fhir/Patient :id "aa"}]]]

      (with-db [db node]
        (given (d/instance-history-stats db "Patient" "a")
          :num-changes := 1
          :last-change-t := 1))))

  (testing "using since"
    (with-system-data [{:blaze.db/keys [node]} since-step-clock-config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean false}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

      (testing "deleting a version before since doesn't change the instance history"
        (with-db [db node @(d/transact node [[:delete-history-version "Patient" "0" 1]])]
          (let [db (d/since db plus-1)]
            (given (d/instance-history-stats db "Patient" "0")
              :num-changes := 2
              :last-change-t := 3)

            (testing "the number of changes isn't available for types and the system"
              (given (d/type-history-stats db "Patient")
                :num-changes := nil
                :last-change-t := 4)
              (given (d/system-history-stats db)
                :num-changes := nil
                :last-change-t := 4)))))

      (testing "deleting a version after since changes the instance history"
        (with-db [db node @(d/transact node [[:delete-history-version "Patient" "0" 2]])]
          (given (d/instance-history-stats (d/since db plus-1) "Patient" "0")
            :num-changes := 1
            :last-change-t := 5)))))

  (testing "the clock is set back"
    (let [instant (atom plus-1)]
      (with-system-data [{:blaze.db/keys [node]}
                         (assoc-in config [::tx-log/local :clock] (settable-clock instant))]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

        (reset! instant plus-4)
        (with-db [db node @(d/transact node [[:put {:fhir/type :fhir/Patient :id "1"}]])]
          (let [db (d/since db plus-2)]
            (is (= 1 (count (vec (d/type-history db "Patient")))))
            (is (= 1 (count (vec (d/system-history db)))))
            (given (d/type-history-stats db "Patient")
              :last-change-t := 2)
            (given (d/system-history-stats db)
              :last-change-t := 2)))

        (reset! instant plus-2)
        ;; there are no old versions, so this transaction itself changes nothing
        (with-db [db node @(d/transact node [[:delete-history "Patient" "0"]])]
          (let [db (d/since db plus-2)]
            (testing "the history since an instant loses a version"
              (is (= 0 (count (vec (d/type-history db "Patient")))))
              (is (= 0 (count (vec (d/system-history db))))))

            (testing "which is a change"
              (given (d/type-history-stats db "Patient")
                :last-change-t := 3)
              (given (d/system-history-stats db)
                :last-change-t := 3))

            (testing "a type without any changes still has no last change"
              (given (d/type-history-stats db "Medication")
                :last-change-t := nil))))))))

(deftest changes-test
  (testing "a node with one patient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (testing "has that patient changed"
        (with-db [db node]
          (given @(d/pull-many node (vec (d/changes db)))
            count := 1
            [0 :fhir/type] := :fhir/Patient
            [0 :id] := "0"
            [0 :meta :versionId] := #fhir/id "1"))))))

(deftest include-test
  (testing "Observation"
    (doseq [code ["subject" "patient"]]
      (testing code
        (with-system-data [{:blaze.db/keys [node]} config]
          [[[:put {:fhir/type :fhir/Patient :id "0"}]
            [:put {:fhir/type :fhir/Patient :id "1"}]
            [:put {:fhir/type :fhir/Observation :id "0"
                   :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

          (with-db [db node]
            (let [observation (d/resource-handle db "Observation" "0")]
              (testing "without target type"
                (given (vec (d/include db observation code))
                  count := 1
                  [0 :fhir/type] := :fhir/Patient
                  [0 :id] := "0"))

              (testing "with target type"
                (given (vec (d/include db observation code "Patient"))
                  count := 1
                  [0 :fhir/type] := :fhir/Patient
                  [0 :id] := "0")))))))

    (testing "encounter"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]
          [:put {:fhir/type :fhir/Encounter :id "0"}]
          [:put {:fhir/type :fhir/Observation :id "0"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
                 :encounter #fhir/Reference{:reference #fhir/string "Encounter/0"}}]]]

        (with-db [db node]
          (let [observation (d/resource-handle db "Observation" "0")]
            (given (vec (d/include db observation "encounter"))
              count := 1
              [0 :fhir/type] := :fhir/Encounter
              [0 :id] := "0")))))

    (testing "with Group subject"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]
          [:put {:fhir/type :fhir/Group :id "0"}]
          [:put {:fhir/type :fhir/Observation :id "0"
                 :subject #fhir/Reference{:reference #fhir/string "Group/0"}}]]]

        (with-db [db node]
          (let [observation (d/resource-handle db "Observation" "0")]
            (testing "returns group with subject param"
              (given (vec (d/include db observation "subject"))
                count := 1
                [0 :fhir/type] := :fhir/Group
                [0 :id] := "0"))

            (testing "returns nothing with patient param"
              (is (coll/empty? (d/include db observation "patient"))))

            (testing "returns group with subject param and Group target type"
              (given (vec (d/include db observation "subject" "Group"))
                count := 1
                [0 :fhir/type] := :fhir/Group
                [0 :id] := "0"))

            (testing "returns nothing with subject param and Patient target type"
              (is (coll/empty? (d/include db observation "subject" "Patient"))))))))

    (testing "non-reference search parameter code"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/Observation :id "0"
                 :code
                 #fhir/CodeableConcept
                  {:coding
                   [#fhir/Coding
                     {:system #fhir/uri "http://loinc.org"
                      :code #fhir/code "8480-6"}]}}]]]

        (with-db [db node]
          (let [observation (d/resource-handle db "Observation" "0")]
            (is (coll/empty? (d/include db observation "code"))))))))

  (testing "Patient"
    (testing "non-reference search parameter family"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/Patient :id "0"
                 :name [#fhir/HumanName{:family #fhir/string "Müller"}]}]]]

        (with-db [db node]
          (let [patient (d/resource-handle db "Patient" "0")]
            (is (coll/empty? (d/include db patient "family")))))))))

(deftest rev-include-test
  (testing "Patient"
    (doseq [code ["subject" "patient"]]
      (testing (str "Observation with search parameter " code)
        (with-system-data [{:blaze.db/keys [node]} config]
          [[[:put {:fhir/type :fhir/Patient :id "0"}]
            [:put {:fhir/type :fhir/Observation :id "0"
                   :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
            [:put {:fhir/type :fhir/Observation :id "1"
                   :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

          (with-db [db node]
            (let [patient (d/resource-handle db "Patient" "0")]
              (given (vec (d/rev-include db patient "Observation" code))
                count := 2
                [0 :fhir/type] := :fhir/Observation
                [0 :id] := "0"
                [1 :fhir/type] := :fhir/Observation
                [1 :id] := "1"))))))

    (testing "non-reference search parameter code"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]
          [:put {:fhir/type :fhir/Observation :id "0"
                 :code
                 #fhir/CodeableConcept
                  {:coding
                   [#fhir/Coding
                     {:system #fhir/uri "http://loinc.org"
                      :code #fhir/code "8480-6"}]}}]]]

        (with-db [db node]
          (let [patients (d/resource-handle db "Patient" "0")]
            (is (coll/empty? (d/rev-include db patients "Observation" "code")))))))

    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "x"}]
        [:put {:fhir/type :fhir/Patient :id "xa"}]
        [:put {:fhir/type :fhir/Patient :id "xb"}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/xa"}}]
        [:put {:fhir/type :fhir/Observation :id "1"
               :subject #fhir/Reference{:reference #fhir/string "Patient/xb"}}]]]

      (with-db [db node]
        (testing "doesn't find resources were the ID of the patient is a prefix of the reference"
          (is (coll/empty? (d/rev-include db (d/resource-handle db "Patient" "x") "Observation" "subject"))))

        (given (vec (d/rev-include db (d/resource-handle db "Patient" "xa") "Observation" "subject"))
          count := 1
          [0 :fhir/type] := :fhir/Observation
          [0 :id] := "0")

        (given (vec (d/rev-include db (d/resource-handle db "Patient" "xb") "Observation" "subject"))
          count := 1
          [0 :fhir/type] := :fhir/Observation
          [0 :id] := "1")))))

(deftest patient-everything-test
  (testing "with patient only"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (with-db [db node]
        (let [patient (d/resource-handle db "Patient" "0")]
          (given (vec (d/patient-everything db patient))
            count := 1
            [0 :fhir/type] := :fhir/Patient
            [0 :id] := "0")))))

  (testing "with three resources"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:put {:fhir/type :fhir/Condition :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:put {:fhir/type :fhir/Specimen :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

      (with-db [db node]
        (let [patient (d/resource-handle db "Patient" "0")]
          (given (vec (d/patient-everything db patient))
            count := 4
            [0 :fhir/type] := :fhir/Patient
            [0 :id] := "0"
            [1 :fhir/type] := :fhir/Condition
            [1 :id] := "0"
            [2 :fhir/type] := :fhir/Observation
            [2 :id] := "0"
            [3 :fhir/type] := :fhir/Specimen
            [3 :id] := "0")))))

  (testing "With MedicationAdministration because it is reachable twice via
            the search param `patient` and `subject`.

            This test should assure that MedicationAdministration resources
            are returned only once."
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/MedicationAdministration :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

      (with-db [db node]
        (let [patient (d/resource-handle db "Patient" "0")]
          (given (vec (d/patient-everything db patient))
            count := 2
            [0 :fhir/type] := :fhir/Patient
            [0 :id] := "0"
            [1 :fhir/type] := :fhir/MedicationAdministration
            [1 :id] := "0")))))

  (testing "one MedicationAdministration with referenced Medication"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Medication :id "0"}]
        [:put {:fhir/type :fhir/MedicationAdministration :id "0"
               :medication #fhir/Reference{:reference #fhir/string "Medication/0"}
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

      (with-db [db node]
        (let [patient (d/resource-handle db "Patient" "0")]
          (testing "contains also the Medication"
            (given (vec (d/patient-everything db patient))
              count := 3
              [0 :fhir/type] := :fhir/Patient
              [0 :id] := "0"
              [1 :fhir/type] := :fhir/MedicationAdministration
              [1 :id] := "0"
              [2 :fhir/type] := :fhir/Medication
              [2 :id] := "0"))))))

  (testing "two MedicationAdministrations with two referenced Medications"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Medication :id "0"}]
        [:put {:fhir/type :fhir/Medication :id "1"}]
        [:put {:fhir/type :fhir/MedicationAdministration :id "0"
               :medication #fhir/Reference{:reference #fhir/string "Medication/0"}
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:put {:fhir/type :fhir/MedicationAdministration :id "1"
               :medication #fhir/Reference{:reference #fhir/string "Medication/1"}
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

      (with-db [db node]
        (let [patient (d/resource-handle db "Patient" "0")]
          (testing "contains both Medications"
            (given (vec (d/patient-everything db patient))
              count := 5
              [0 :fhir/type] := :fhir/Patient
              [0 :id] := "0"
              [1 :fhir/type] := :fhir/MedicationAdministration
              [1 :id] := "0"
              [2 :fhir/type] := :fhir/Medication
              [2 :id] := "0"
              [3 :fhir/type] := :fhir/MedicationAdministration
              [3 :id] := "1"
              [4 :fhir/type] := :fhir/Medication
              [4 :id] := "1"))))))

  (testing "two MedicationAdministrations with one referenced Medication"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Medication :id "0"}]
        [:put {:fhir/type :fhir/MedicationAdministration :id "0"
               :medication #fhir/Reference{:reference #fhir/string "Medication/0"}
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:put {:fhir/type :fhir/MedicationAdministration :id "1"
               :medication #fhir/Reference{:reference #fhir/string "Medication/0"}
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

      (with-db [db node]
        (let [patient (d/resource-handle db "Patient" "0")]
          (testing "contains the Medication only once"
            (given (vec (d/patient-everything db patient))
              count := 4
              [0 :fhir/type] := :fhir/Patient
              [0 :id] := "0"
              [1 :fhir/type] := :fhir/MedicationAdministration
              [1 :id] := "0"
              [2 :fhir/type] := :fhir/Medication
              [2 :id] := "0"
              [3 :fhir/type] := :fhir/MedicationAdministration
              [3 :id] := "1"))))))

  (testing "no duplicates are returned"
    (satisfies-prop 10
      (prop/for-all [resources mixed-resource-gen]
        (with-system-data [{:blaze.db/keys [node]} config]
          [(into [[:put {:fhir/type :fhir/Patient :id "0"}]
                  [:put {:fhir/type :fhir/Medication :id "0"}]
                  [:put {:fhir/type :fhir/Practitioner :id "0"}]]
                 (map (partial vector :create))
                 resources)]

          (call-with-db node
                        (fn [db]
                          (let [patient (d/resource-handle db "Patient" "0")
                                res (vec (d/patient-everything db patient))]
                            (= (count (set res)) (count res)))))))))

  (testing "with start date"
    (testing "Observation"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]
          [:put {:fhir/type :fhir/Observation :id "0"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
          [:put {:fhir/type :fhir/Observation :id "1"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
                 :effective #fhir/dateTime #system/date-time "2024-01-04T23:45:50Z"}]]]

        (with-db [db node]
          (let [patient (d/resource-handle db "Patient" "0")]
            (given (vec (d/patient-everything db patient #system/date"2024" nil))
              count := 2
              [0 :fhir/type] := :fhir/Patient
              [0 :id] := "0"
              [1 :fhir/type] := :fhir/Observation
              [1 :id] := "1")))))

    (testing "Encounter"
      (with-system-data [{:blaze.db/keys [node]} config]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]
          [:put {:fhir/type :fhir/Encounter :id "0"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
          [:put {:fhir/type :fhir/Encounter :id "1"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
                 :period #fhir/Period{:start #fhir/dateTime #system/date-time "2024-01-04T23:45:50Z"}}]]]

        (with-db [db node]
          (let [patient (d/resource-handle db "Patient" "0")]
            (given (vec (d/patient-everything db patient #system/date"2024" nil))
              count := 2
              [0 :fhir/type] := :fhir/Patient
              [0 :id] := "0"
              [1 :fhir/type] := :fhir/Encounter
              [1 :id] := "1"))))))

  (testing "with end date"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:put {:fhir/type :fhir/Observation :id "1"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
               :effective #fhir/dateTime #system/date-time "2024-01-04T23:45:50Z"}]]]

      (with-db [db node]
        (let [patient (d/resource-handle db "Patient" "0")]
          (given (vec (d/patient-everything db patient nil #system/date"2024"))
            count := 2
            [0 :fhir/type] := :fhir/Patient
            [0 :id] := "0"
            [1 :fhir/type] := :fhir/Observation
            [1 :id] := "1")))))

  (testing "with start and end date"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:put {:fhir/type :fhir/Observation :id "1"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
               :effective #fhir/dateTime #system/date-time "2024-01-04T23:45:50Z"}]
        [:put {:fhir/type :fhir/Observation :id "2"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
               :effective #fhir/dateTime #system/date-time "2025-01-04T23:45:50Z"}]]]

      (with-db [db node]
        (let [patient (d/resource-handle db "Patient" "0")]
          (given (vec (d/patient-everything db patient #system/date"2024" #system/date"2024"))
            count := 2
            [0 :fhir/type] := :fhir/Patient
            [0 :id] := "0"
            [1 :fhir/type] := :fhir/Observation
            [1 :id] := "1")))))

  (testing "doesn't include the deleted observation"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:put {:fhir/type :fhir/Observation :id "1"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]
       [[:delete "Observation" "0"]]]

      (with-db [db node]
        (let [patient (d/resource-handle db "Patient" "0")]
          (given (vec (d/patient-everything db patient))
            count := 2
            [0 :fhir/type] := :fhir/Patient
            [0 :id] := "0"
            [1 :fhir/type] := :fhir/Observation
            [1 :id] := "1"))))))

(deftest db-test
  (testing "resource-handle"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0"}]]]

      (with-db [db node]
        (let [resource-handle (d/resource-handle db "Patient" "0")]
          (testing "pull"
            (given @(d/pull db resource-handle)
              :fhir/type := :fhir/Patient
              :id := "0"
              [:meta :versionId] := #fhir/id "1"))

          (testing "pull-content"
            (given @(d/pull-content db resource-handle)
              :fhir/type := :fhir/Patient
              :id := "0"
              :meta := nil))))))

  (testing "type-list-and-total"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (with-db [db node]
        (is (= 1 (coll/count-reducible (d/type-list db "Patient"))))
        (is (= 1 (d/type-total db "Patient"))))))

  (testing "compile-type-query"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

      (with-db [db node]
        (given (pull-query db (d/compile-type-query db "Patient" [["active" "true"]]))
          count := 1
          [0 :id] := "0"))))

  (testing "compile-type-query-lenient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

      (with-db [db node]
        (given (pull-query db (d/compile-type-query-lenient db "Patient" [["active" "true"]]))
          count := 1
          [0 :id] := "0"))))

  (testing "compile-system-query"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (with-db [db node]
        (given (pull-query db (d/compile-system-query db [["_id" "0"]]))
          count := 1
          [0 :id] := "0"))))

  (testing "compile-system-query-lenient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (with-db [db node]
        (given (pull-query db (d/compile-system-query-lenient db [["_id" "0"]]))
          count := 1
          [0 :id] := "0"))))

  (testing "system-list-and-total"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (with-db [db node]
        (is (= 1 (coll/count-reducible (d/system-list db))))
        (is (= 1 (d/system-total db))))))

  (testing "compile-compartment-query"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "system-191514"
                    :code #fhir/code "code-191518"}]}}]]]

      (with-db [db node]
        (given (let [query (d/compile-compartment-query
                            db "Patient" "Observation"
                            [["code" "system-191514|code-191518"]])]
                 (pull-compiled-compartment-query db query "0"))
          count := 1
          [0 :fhir/type] := :fhir/Observation
          [0 :id] := "0"))))

  (testing "compile-compartment-query-lenient"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
               :code
               #fhir/CodeableConcept
                {:coding
                 [#fhir/Coding
                   {:system #fhir/uri "system-191514"
                    :code #fhir/code "code-191518"}]}}]]]

      (with-db [db node]
        (given (let [query (d/compile-compartment-query-lenient
                            db "Patient" "Observation"
                            [["code" "system-191514|code-191518"]])]
                 (pull-compiled-compartment-query db query "0"))
          count := 1
          [0 :fhir/type] := :fhir/Observation
          [0 :id] := "0"))))

  (testing "node"
    (with-system [{:blaze.db/keys [node]} config]
      (with-db [db node]
        (is (identical? node (d/node db))))))

  (testing "pull"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0"}]]]

      (with-db [db node]
        (given @(pull-resource db "Patient" "0")
          :fhir/type := :fhir/Patient
          :id := "0"
          [:meta :versionId] := #fhir/id "1"))))

  (testing "pull-content"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:create {:fhir/type :fhir/Patient :id "0"}]]]

      (with-db [db node]
        (given @(d/pull-content db (d/resource-handle db "Patient" "0"))
          :fhir/type := :fhir/Patient
          :id := "0"
          :meta := nil))))

  (testing "pull-many"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

      (with-db [db node]
        (testing "full pull"
          (given (pull-type-list db "Patient")
            count := 1
            [0 :id] := "0"
            [0 :active] := #fhir/boolean true))

        (testing "elements pull"
          (given @(d/pull-many db (vec (d/type-list db "Patient")) {:elements [:id]})
            count := 1
            [0 :id] := "0"
            [0 :active] := nil)))))

  (testing "tx"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "id-142136"}]]]

      (with-db [db node]
        (given (d/tx db (d/t db))
          :blaze.db.tx/instant := Instant/EPOCH)))))

(defn- patient-profile-create-op [id]
  [:create {:fhir/type :fhir/Patient :id (format "%05d" id)
            :meta #fhir/Meta{:profile [#fhir/canonical "profile-uri-145024"]}}])

(defn- observation-create-op [id]
  [:create {:fhir/type :fhir/Observation :id (format "%05d" id)
            :category
            [(type/codeable-concept
              {:coding
               [(type/coding
                 {:system #fhir/uri "system-141902"
                  :code (type/code (format "%05d" id))})]})]}])

(defn- condition-create-op [id]
  [:create {:fhir/type :fhir/Condition :id (format "%05d" id)}])

(deftest ^:slow re-index-test
  (log/set-min-level! :warn)

  (testing "unknown search param"
    (with-system [{:blaze.db/keys [node]} config]
      (with-db [db node]
        (given (d/re-index-total db "unknown")
          ::anom/category := ::anom/not-found
          ::anom/message := "Search parameter with URL `unknown` not found.")

        (given-failed-future (d/re-index db "unknown")
          ::anom/category := ::anom/not-found
          ::anom/message := "Search parameter with URL `unknown` not found."))

      (testing "with start type and id"
        (with-db [db node]
          (given-failed-future (d/re-index db "unknown" "Patient" "0")
            ::anom/category := ::anom/not-found
            ::anom/message := "Search parameter with URL `unknown` not found.")))))

  (testing "profile"
    (let [search-param-url "http://hl7.org/fhir/SearchParameter/Resource-profile"]
      (testing "one resource"
        (with-system-data [{:blaze.db/keys [node]} config]
          [[(patient-profile-create-op 0)]]

          (with-db [db node]
            (is (= 1 (d/re-index-total db search-param-url)))

            (given @(d/re-index db search-param-url)
              :num-resources := 1
              :next := nil))))

      (testing "10001 resources"
        (with-system-data [{:blaze.db/keys [node]} config]
          [(mapv patient-profile-create-op (range 10001))]

          (with-db [db node]
            (is (= 10001 (d/re-index-total db search-param-url)))

            (testing "returns Patient with id 10000 as the next one to re-index"
              (given @(d/re-index db search-param-url)
                :num-resources := 10000
                [:next :id] := "10000"))

            (testing "can start with that next Patient"
              (given @(d/re-index db search-param-url
                                  "Patient" "10000")
                :num-resources := 1
                :next := nil)))))))

  (testing "Observation category"
    (let [search-param-url "http://hl7.org/fhir/SearchParameter/Observation-category"]
      (testing "one resource"
        (with-system-data [{:blaze.db/keys [node]} config]
          [[(observation-create-op 0)]]

          (with-db [db node]
            (is (= 1 (d/re-index-total db search-param-url)))

            (given @(d/re-index db search-param-url)
              :num-resources := 1
              :next := nil))))

      (testing "10001 resources"
        (with-system-data [{:blaze.db/keys [node]} config]
          [(mapv observation-create-op (range 10001))]

          (with-db [db node]
            (is (= 10001 (d/re-index-total db search-param-url)))

            (testing "returns Observation with id 10000 as the next one to re-index"
              (given @(d/re-index db search-param-url)
                :num-resources := 10000
                [:next :id] := "10000"))

            (testing "can start with that next Observation"
              (given @(d/re-index db search-param-url
                                  "Observation" "10000")
                :num-resources := 1
                :next := nil)))))))

  (testing "multiple base types"
    (let [search-param-url "http://hl7.org/fhir/SearchParameter/clinical-code"]
      (testing "1001 Condition and 10000 Observation resources"
        (with-system-data [{:blaze.db/keys [node]} config]
          [(mapv condition-create-op (range 10001))
           (mapv observation-create-op (range 10000))]

          (with-db [db node]
            (is (= 20001 (d/re-index-total db search-param-url)))

            (testing "returns Condition with id 10000 as the next one to re-index"
              (given @(d/re-index db search-param-url)
                :num-resources := 10000
                [:next :fhir/type] := :fhir/Condition
                [:next :id] := "10000"))

            (testing "can start with that next Condition"
              (given @(d/re-index db search-param-url
                                  "Condition" "10000")
                :num-resources := 10000
                [:next :fhir/type] := :fhir/Observation
                [:next :id] := "09999"))

            (testing "can start with that next Observation"
              (given @(d/re-index db search-param-url
                                  "Observation" "09999")
                :num-resources := 1
                :next := nil))))))))

(deftest sequential-test
  (testing "the collections of the database are sequential and not iterable"
    (with-system-data [{:blaze.db/keys [node]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "male"}]]]

      (with-db [db node]
        (doseq [coll [(d/type-list db "Patient")
                      (d/system-list db)
                      (d/type-query db "Patient" [["gender" "male"]])
                      (d/type-query db "Patient" [["gender" "male"] ["_id" "0"]])
                      (d/instance-history db "Patient" "0")
                      (d/type-history db "Patient")
                      (d/system-history db)]]
          (is (sequential? coll))
          (is (not (instance? Iterable coll))))))))

(defn- malformed-key
  "Returns a key of the SearchParamValueResource index in the range of `c-hash`,
  `tid` and `value` whose size byte reads the id `a` although the key has the
  id characters `da`."
  [c-hash tid value]
  (-> (bsb/allocate (+ 9 (bs/size value) 7))
      (bsb/put-int! c-hash)
      (bsb/put-int! tid)
      (bsb/put-null-terminated-byte-string! value)
      (bsb/put-iso-8859-1-string! "da")
      (bsb/put-byte! 1)
      (bsb/put-int! 1)
      bsb/to-bytes))

(deftest index-entries-in-unreadable-order-test
  (testing "a search fails with a fault"
    (with-system-data [{:blaze.db/keys [node] kv-store [::kv/mem :blaze.db/index-kv-store]} config]
      [[[:put {:fhir/type :fhir/Patient :id "c" :gender #fhir/code "male"}]]]

      (kv/put! kv-store [[:search-param-value-index
                          (malformed-key (codec/c-hash "gender") (codec/tid "Patient")
                                         (codec/v-hash "male"))
                          bytes/empty]])

      (with-db [db node]
        (given (ba/try-anomaly (into [] (d/type-query db "Patient" [["gender" "male"]])))
          ::anom/category := ::anom/fault
          ::anom/message := "The index entries of the resource ids `c` and `a` are in an order this search can't read (#4791)."))))

  (testing "a transaction reading the range fails with a fault"
    (with-system-data [{:blaze.db/keys [node] kv-store [::kv/mem :blaze.db/index-kv-store]} config]
      [[[:put {:fhir/type :fhir/Patient :id "c"}]
        [:put {:fhir/type :fhir/Patient :id "z"}]
        [:put {:fhir/type :fhir/Observation :id "c"
               :subject #fhir/Reference{:reference #fhir/string "Patient/c"}}]
        ;; so that the delete check doesn't skip the type Observation
        [:put {:fhir/type :fhir/Observation :id "z"
               :subject #fhir/Reference{:reference #fhir/string "Patient/z"}}]]
       [[:delete "Observation" "c"]]]

      (kv/put! kv-store [[:search-param-value-index
                          (malformed-key (codec/c-hash "subject") (codec/tid "Observation")
                                         (codec/tid-id (codec/tid "Patient") "c"))
                          bytes/empty]])

      (given-failed-future (d/transact node [[:delete "Patient" "c"]])
        ::anom/category := ::anom/fault
        ::anom/message := "The index entries of the resource ids `c` and `a` are in an order this search can't read (#4791)."))))
