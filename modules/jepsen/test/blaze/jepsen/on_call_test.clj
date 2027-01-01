(ns blaze.jepsen.on-call-test
  (:require
   [blaze.anomaly :as ba]
   [blaze.anomaly-spec]
   [blaze.async.comp :as ac]
   [blaze.fhir-client :as fhir-client]
   [blaze.fhir.spec.type :as type]
   [blaze.jepsen.on-call :as on-call]
   [blaze.jepsen.on-call-spec]
   [blaze.test-util :as tu]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [deftest is testing]]
   [jepsen.checker :as checker]
   [jepsen.client :as client]
   [jepsen.generator :as gen]
   [jepsen.generator.test :as gen-test]
   [jepsen.history :as h]
   [juxt.iota :refer [given]]))

(st/instrument)

(test/use-fixtures :each tu/fixture)

(def base-uri "base-uri-101512")
(def context {:base-uri base-uri :timeout 10000})
(def short-timeout-context (assoc context :timeout 10))
(def id "id-101530")

(defn- with-version [resource version]
  (assoc resource :meta (type/meta {:versionId (type/id (str version))})))

(defn- role [doctor active]
  {:fhir/type :fhir/PractitionerRole :id (str id "-" doctor)
   :identifier [(type/identifier {:value (type/string id)})]
   :active (type/boolean active)})

(defn- group [& doctors]
  {:fhir/type :fhir/Group :id id
   :type #fhir/code "practitioner"
   :actual #fhir/boolean true
   :member
   (mapv
    (fn [doctor]
      {:fhir/type :fhir.Group/member
       :entity (type/reference {:reference (type/string (str "Practitioner/" id "-" doctor))})})
    doctors)})

(defn- write-entry [version]
  {:fhir/type :fhir.Bundle/entry
   :response
   {:fhir/type :fhir.Bundle.entry/response
    :status #fhir/string "200"
    :etag (type/string (format "W/\"%d\"" version))}})

(def ^:private precondition-failed
  (ba/conflict "Unexpected response status 412."))

(defn- transact
  "Returns a replacement of `fhir-client/transact` that expects a transaction with
  `entries`, tuples of URL, ifMatch and resource, and returns `result`."
  [entries result]
  (fn [base-uri bundle _]
    (assert (= blaze.jepsen.on-call-test/base-uri base-uri))
    (assert (= "transaction" (-> bundle :type :value)))
    (is (= entries
           (mapv (fn [{:keys [resource] {:keys [method url ifMatch]} :request}]
                   (assert (= "PUT" (:value method)))
                   [(:value url) (:value ifMatch) resource])
                 (:entry bundle))))
    (ac/completed-future result)))

(defn- search-roles [& roles]
  (fn [base-uri type opts]
    (assert (= blaze.jepsen.on-call-test/base-uri base-uri))
    (assert (= "PractitionerRole" type))
    (assert (= {"identifier" id "active" "true"} (:query-params opts)))
    (ac/completed-future roles)))

(defn- read-resource [resource]
  (fn [base-uri type id _]
    (assert (= blaze.jepsen.on-call-test/base-uri base-uri))
    (assert (= (name (:fhir/type resource)) type))
    (assert (= (:id resource) id))
    (ac/completed-future resource)))

(defn- update-resource
  "Returns a replacement of `fhir-client/update` that expects `resource`, whose
  version it sends as If-Match header, and returns `result`."
  [resource result]
  (fn [base-uri actual-resource _]
    (assert (= blaze.jepsen.on-call-test/base-uri base-uri))
    (is (= resource actual-resource))
    (ac/completed-future result)))

(defn- unexpected-write [_ _ _]
  (ac/completed-future (ba/fault "unexpected write")))

(def ^:private refused
  {:type :ok :outcome :refused})

(def ^:private changes
  {:leave-role on-call/leave-role!
   :join-role on-call/join-role!
   :leave-group on-call/leave-group!
   :join-group on-call/join-group!})

(deftest init-test
  (testing "all doctors are on call"
    (with-redefs
     [fhir-client/transact
      (transact
       (-> [["Group/id-101530" nil (group 0 1 2)]]
           (into (map (fn [n] [(str "PractitionerRole/id-101530-" n) nil (role n true)]))
                 (range 3))
           (into (map (fn [n] [(str "Practitioner/id-101530-" n) nil
                               {:fhir/type :fhir/Practitioner :id (str id "-" n)}]))
                 (range 3)))
       {:fhir/type :fhir/Bundle :entry (vec (repeat 7 (write-entry 5)))})]
      (is (= {:type :ok :outcome :applied :expected {} :version 5
              :changes {0 true 1 true 2 true :group #{0 1 2}}}
             (on-call/init! context id)))))

  (testing "failure"
    (with-redefs [fhir-client/transact unexpected-write]
      (is (= {:type :info :error "unexpected write"} (on-call/init! context id))))))

(deftest leave-role-test
  (let [search (search-roles (with-version (role 2 true) 12)
                             (with-version (role 0 true) 17))
        entries [["PractitionerRole/id-101530-0" "W/\"17\"" (role 0 false)]
                 ["PractitionerRole/id-101530-2" "W/\"12\"" (role 2 true)]]]
    (testing "the transaction contains the unchanged role of the other doctor"
      (with-redefs [fhir-client/search-type search
                    fhir-client/transact
                    (transact entries {:fhir/type :fhir/Bundle
                                       :entry [(write-entry 23) (write-entry 12)]})]
        (is (= {:type :ok :outcome :applied :expected {0 17 2 12} :version 23
                :changes {0 false}}
               (on-call/leave-role! context id 0)))))

    (testing "conflict"
      (with-redefs [fhir-client/search-type search
                    fhir-client/transact (transact entries precondition-failed)]
        (is (= {:type :ok :outcome :conflict :expected {0 17 2 12}}
               (on-call/leave-role! context id 0)))))

    (testing "refused if the doctor isn't on call"
      (with-redefs [fhir-client/search-type search
                    fhir-client/transact unexpected-write]
        (is (= refused (on-call/leave-role! context id 1))))))

  (testing "refused if the doctor is the only one"
    (with-redefs [fhir-client/search-type (search-roles (with-version (role 0 true) 17))
                  fhir-client/transact unexpected-write]
      (is (= refused (on-call/leave-role! context id 0)))))

  (testing "one of several other doctors is selected at random"
    (with-redefs [fhir-client/search-type
                  (apply search-roles (map #(with-version (role % true) 17) (range 3)))
                  fhir-client/transact
                  (fn [_ _ _] (ac/completed-future precondition-failed))]
      (is (= #{{0 17 1 17} {0 17 2 17}}
             (into #{} (map (fn [_] (:expected (on-call/leave-role! context id 0))))
                   (range 100)))))))

(deftest join-role-test
  (let [read (read-resource (with-version (role 0 false) 23))
        expected-resource (with-version (role 0 true) 23)]
    (testing "applied"
      (with-redefs [fhir-client/read read
                    fhir-client/update
                    (update-resource expected-resource (with-version (role 0 true) 31))]
        (is (= {:type :ok :outcome :applied :expected {0 23} :version 31
                :changes {0 true}}
               (on-call/join-role! context id 0)))))

    (testing "conflict"
      (with-redefs [fhir-client/read read
                    fhir-client/update
                    (update-resource expected-resource precondition-failed)]
        (is (= {:type :ok :outcome :conflict :expected {0 23}}
               (on-call/join-role! context id 0))))))

  (testing "refused if the doctor is already on call"
    (with-redefs [fhir-client/read (read-resource (with-version (role 0 true) 23))
                  fhir-client/update unexpected-write]
      (is (= refused (on-call/join-role! context id 0))))))

(deftest leave-group-test
  (let [read (read-resource (with-version (group 0 1 2) 40))
        expected-resource (with-version (group 0 2) 40)]
    (testing "applied"
      (with-redefs [fhir-client/read read
                    fhir-client/update
                    (update-resource expected-resource (with-version (group 0 2) 42))]
        (is (= {:type :ok :outcome :applied :expected {:group 40} :version 42
                :changes {:group #{0 2}}}
               (on-call/leave-group! context id 1)))))

    (testing "conflict"
      (with-redefs [fhir-client/read read
                    fhir-client/update
                    (update-resource expected-resource precondition-failed)]
        (is (= {:type :ok :outcome :conflict :expected {:group 40}}
               (on-call/leave-group! context id 1))))))

  (testing "refused if the doctor isn't on call or is the only one"
    (with-redefs [fhir-client/read (read-resource (with-version (group 0) 40))
                  fhir-client/update unexpected-write]
      (is (= refused (on-call/leave-group! context id 0)))
      (is (= refused (on-call/leave-group! context id 1))))))

(deftest join-group-test
  (let [read (read-resource (with-version (group 2) 42))]
    (testing "applied"
      (with-redefs [fhir-client/read read
                    fhir-client/update
                    (update-resource (with-version (group 0 2) 42)
                                     (with-version (group 0 2) 43))]
        (is (= {:type :ok :outcome :applied :expected {:group 42} :version 43
                :changes {:group #{0 2}}}
               (on-call/join-group! context id 0)))))

    (testing "refused if the doctor is already on call"
      (with-redefs [fhir-client/read read
                    fhir-client/update unexpected-write]
        (is (= refused (on-call/join-group! context id 2)))))))

(deftest failure-test
  (testing "the outcome of a failed lookup or write is unknown"
    (doseq [[f doctor] {:leave-role 0 :join-role 1 :leave-group 0 :join-group 1}
            :let [change! #((changes f) % id doctor)
                  read (fn [_ type _ _]
                         (ac/completed-future
                          (with-version (if (= "Group" type) (group 0 2) (role 1 false)) 17)))
                  search (search-roles (with-version (role 0 true) 17)
                                       (with-version (role 2 true) 17))]]
      (testing (name f)
        (testing "lookup"
          (let [lookup (fn [_ _ & _] (ac/completed-future (ba/fault "msg-111503")))]
            (with-redefs [fhir-client/read lookup fhir-client/search-type lookup]
              (is (= {:type :info :error "msg-111503"} (change! context))))))

        (testing "write"
          (doseq [message ["Unexpected response status 409."
                           "Unexpected response status 503."]
                  :let [write (fn [_ _ _] (ac/completed-future (ba/conflict message)))]]
            (with-redefs [fhir-client/read read fhir-client/search-type search
                          fhir-client/update write fhir-client/transact write]
              (is (= {:type :info :error message} (change! context))))))

        (testing "a response that never ends"
          (let [write (fn [_ _ _] (ac/future))]
            (with-redefs [fhir-client/read read fhir-client/search-type search
                          fhir-client/update write fhir-client/transact write]
              (is (= {:type :info :error "timeout"}
                     (change! short-timeout-context))))))))))

(deftest client-test
  (doseq [[f var] {:leave-role #'on-call/leave-role! :join-role #'on-call/join-role!
                   :leave-group #'on-call/leave-group! :join-group #'on-call/join-group!}]
    (with-redefs-fn {var (fn [& args] {:type :ok :args args})}
      #(is (= {:type :ok :f f :value 1 :args [context id 1]}
              (client/invoke! (on-call/->Client context) {:id id}
                              {:type :invoke :f f :value 1})))))

  (with-redefs [on-call/init! (fn [& args] {:type :ok :args args})]
    (is (= {:type :ok :f :init :args [context id]}
           (client/invoke! (on-call/->Client context) {:id id} {:type :invoke :f :init})))))

(def ^:private opts
  {:nodes ["localhost:8080"] :id id :delta-time 0.001 :time-limit 60})

(deftest generator-test
  (let [history (gen-test/perfect
                 (gen/limit 2000 (:generator (on-call/blaze-test opts))))
        [first-op & ops] (filterv (comp #{:invoke} :type) history)]
    (testing "the first operation creates the resources and completes before the others start"
      (is (= :init (:f first-op)))
      (is (every? #(< (:time first-op) (:time %)) (rest history))))

    (testing "all kinds and doctors are generated about evenly"
      (let [counts (frequencies (map :f ops))]
        (is (= (set (keys changes)) (set (keys counts))))
        (is (every? #(< 400 % 600) (vals counts))))
      (let [counts (frequencies (map :value ops))]
        (is (= #{0 1 2} (set (keys counts))))
        (is (every? #(< 550 % 780) (vals counts)))))))

(defn- check [& ops]
  (checker/check (:checker (on-call/blaze-test opts)) {}
                 (h/history (map-indexed #(assoc %2 :index %1 :time %1) ops)) {}))

(defn- execute [process f result]
  [{:process process :type :invoke :f f}
   (assoc result :process process :type :ok :f f)])

(defn- applied [version expected changes]
  {:outcome :applied :version version :expected expected :changes changes})

(defn- conflict [expected]
  {:outcome :conflict :expected expected})

(def ^:private init-ops
  (execute 0 :init (applied 1 {} {0 true 1 true 2 true :group #{0 1 2}})))

(def ^:private valid-ops
  (concat
   init-ops
   (execute 0 :leave-role (applied 2 {0 1 1 1} {0 false}))
   (execute 0 :leave-role (conflict {0 1 2 1}))
   (execute 0 :join-role (applied 3 {0 2} {0 true}))
   (execute 0 :join-role (conflict {0 2}))
   (execute 0 :leave-group (applied 4 {:group 1} {:group #{1 2}}))
   (execute 0 :leave-group (conflict {:group 1}))
   (execute 0 :join-group (applied 5 {:group 4} {:group #{0 1 2}}))
   (execute 0 :join-group (conflict {:group 4}))))

(deftest checker-test
  (testing "valid"
    (given (apply check valid-ops)
      :valid? := true))

  (testing "nobody is on call according to the roles"
    (given (apply check (concat valid-ops
                                (execute 0 :leave-role (applied 6 {0 3} {0 false}))
                                (execute 0 :leave-role (applied 7 {1 1} {1 false}))
                                (execute 0 :leave-role (applied 8 {2 1} {2 false}))))
      :valid? := false
      [:preconditions :error-count] := 1
      [:preconditions :errors 0 :type] := :broken-invariant))

  (testing "nobody is on call according to the group"
    (given (apply check (concat valid-ops
                                (execute 0 :leave-group (applied 6 {:group 5} {:group #{}}))))
      :valid? := false
      [:preconditions :errors 0 :type] := :broken-invariant))

  (testing "the test proves nothing without conflicts"
    (given (apply check init-ops)
      :valid? := :unknown
      [:outcomes :valid?] := :unknown
      [:operations :missing] := (set (keys changes)))))
