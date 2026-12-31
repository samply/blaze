(ns blaze.jepsen.multi-patient-test
  (:require
   [blaze.anomaly :as ba]
   [blaze.anomaly-spec]
   [blaze.async.comp :as ac]
   [blaze.fhir-client :as fhir-client]
   [blaze.fhir.spec.type :as type]
   [blaze.jepsen.multi-patient :as multi-patient]
   [blaze.jepsen.multi-patient-spec]
   [blaze.test-util :as tu]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [deftest is testing]]
   [jepsen.checker :as checker]
   [jepsen.client :as client]
   [jepsen.generator :as gen]
   [jepsen.generator.test :as gen-test]
   [jepsen.history :as h]
   [jepsen.store :as store]
   [juxt.iota :refer [given]])
  (:import
   [java.nio.file Files]
   [java.nio.file.attribute FileAttribute]))

(set! *warn-on-reflection* true)
(st/instrument)

(test/use-fixtures :each tu/fixture)

(def base-uri "base-uri-120112")
(def context {:base-uri base-uri :timeout 10000})
(def short-timeout-context (assoc context :timeout 10))
(def id "id-120145")

(defn- patient [key version value]
  {:fhir/type :fhir/Patient :id (str id "-" key)
   :meta (type/meta {:versionId (type/id (str version))})
   :multipleBirth (type/integer value)})

(defn- response [status & {:as more}]
  (merge {:fhir/type :fhir.Bundle.entry/response :status (type/string status)} more))

(defn- write-entry [version]
  {:fhir/type :fhir.Bundle/entry
   :response (response "200" :etag (type/string (format "W/\"%d\"" version)))})

(defn- read-entry [patient]
  {:fhir/type :fhir.Bundle/entry :resource patient :response (response "200")})

(defn- error-entry [status]
  {:fhir/type :fhir.Bundle/entry :response (response status)})

(defn- transact
  "Returns a replacement of `fhir-client/transact` that expects a bundle of
  `type` with `requests`, tuples of method and URL, and returns `entries`."
  [type requests entries]
  (fn [base-uri bundle _]
    (assert (= blaze.jepsen.multi-patient-test/base-uri base-uri))
    (assert (= type (-> bundle :type :value)))
    (assert (= requests (mapv (comp (juxt (comp :value :method) (comp :value :url)) :request)
                              (:entry bundle))))
    (ac/completed-future {:fhir/type :fhir/Bundle :entry entries})))

(deftest write-test
  (testing "all patients get the value in one transaction"
    (let [resources (atom nil)
          transact (transact "transaction" [["PUT" "Patient/id-120145-0"]
                                            ["PUT" "Patient/id-120145-3"]]
                             [(write-entry 42) (write-entry 42)])]
      (with-redefs [fhir-client/transact
                    (fn [base-uri bundle opts]
                      (reset! resources (mapv :resource (:entry bundle)))
                      (transact base-uri bundle opts))]
        (is (= {:type :ok :versions [42 42]}
               (multi-patient/write! context id [[:w 0 17] [:w 3 17]])))
        (is (= [(dissoc (patient 0 42 17) :meta) (dissoc (patient 3 42 17) :meta)]
               @resources)))))

  (testing "the outcome of a failed write is unknown"
    (with-redefs [fhir-client/transact
                  (fn [_ _ _] (ac/completed-future (ba/fault "msg-120512")))]
      (is (= {:type :info :error "msg-120512"}
             (multi-patient/write! context id [[:w 0 17]])))))

  (testing "a response that never ends"
    (with-redefs [fhir-client/transact (fn [_ _ _] (ac/future))]
      (is (= {:type :info :error "timeout"}
             (multi-patient/write! short-timeout-context id [[:w 0 17]]))))))

(def ^:private read-requests
  [["GET" "Patient/id-120145-0"] ["GET" "Patient/id-120145-3"]])

(def ^:private read-mops
  [[:r 0 nil] [:r 3 nil]])

(deftest read-bundle-test
  (doseq [type ["transaction" "batch"]]
    (testing type
      (testing "patients are assigned by their id"
        (with-redefs [fhir-client/transact
                      (transact type read-requests [(read-entry (patient 3 37 12))
                                                    (read-entry (patient 0 42 17))])]
          (is (= {:type :ok :value [[:r 0 17] [:r 3 12]] :versions [42 37]}
                 (multi-patient/read-bundle context type id read-mops)))))

      (testing "missing patient"
        (with-redefs [fhir-client/transact
                      (transact type read-requests [(error-entry "404")
                                                    (read-entry (patient 3 37 12))])]
          (is (= {:type :ok :value [[:r 0 nil] [:r 3 12]] :versions [0 37]}
                 (multi-patient/read-bundle context type id read-mops)))))

      (testing "an entry with another status makes the whole read fail"
        (with-redefs [fhir-client/transact
                      (transact type read-requests [(read-entry (patient 0 42 17))
                                                    (error-entry "503")])]
          (is (= {:type :fail :error "Unexpected response status 503."}
                 (multi-patient/read-bundle context type id read-mops)))))

      (testing "failure"
        (with-redefs [fhir-client/transact
                      (fn [_ _ _] (ac/completed-future (ba/fault "msg-121033")))]
          (is (= {:type :fail :error "msg-121033"}
                 (multi-patient/read-bundle context type id read-mops)))))

      (testing "a response that never ends"
        (with-redefs [fhir-client/transact (fn [_ _ _] (ac/future))]
          (is (= {:type :fail :error "timeout"}
                 (multi-patient/read-bundle short-timeout-context type id read-mops))))))))

(defn- search-type
  "Returns a replacement of `fhir-client/search-type` that expects
  `query-params` and returns `result`."
  [query-params result]
  (fn [base-uri type opts]
    (assert (= blaze.jepsen.multi-patient-test/base-uri base-uri))
    (assert (= "Patient" type))
    (assert (= query-params (:query-params opts)))
    (ac/completed-future result)))

(deftest read-search-test
  (testing "patients are assigned by their id"
    (with-redefs [fhir-client/search-type
                  (search-type {"_id" "id-120145-0,id-120145-3" "_count" 1}
                               [(patient 3 37 12) (patient 0 42 17)])]
      (is (= {:type :ok :value [[:r 0 17] [:r 3 12]] :versions [42 37]}
             (multi-patient/read-search context {"_count" 1} id read-mops)))))

  (testing "missing patient"
    (with-redefs [fhir-client/search-type
                  (search-type {"_id" "id-120145-0,id-120145-3"} [(patient 3 37 12)])]
      (is (= {:type :ok :value [[:r 0 nil] [:r 3 12]] :versions [0 37]}
             (multi-patient/read-search context {} id read-mops)))))

  (testing "failure"
    (with-redefs [fhir-client/search-type
                  (fn [_ _ _] (ac/completed-future (ba/fault "msg-121433")))]
      (is (= {:type :fail :error "msg-121433"}
             (multi-patient/read-search context {} id read-mops)))))

  (testing "a response that never ends"
    (with-redefs [fhir-client/search-type (fn [_ _ _] (ac/future))]
      (is (= {:type :fail :error "timeout"}
             (multi-patient/read-search short-timeout-context {} id read-mops))))))

(deftest client-test
  (let [client (multi-patient/->Client context)
        invoke! #(client/invoke! client {:id id} {:type :invoke :f %1 :value %2})
        patients [(patient 0 42 17) (patient 3 37 12)]]
    (testing "write"
      (with-redefs [fhir-client/transact
                    (transact "transaction" [["PUT" "Patient/id-120145-0"]] [(write-entry 42)])]
        (is (= {:type :ok :f :write :value [[:w 0 17]] :versions [42]}
               (invoke! :write [[:w 0 17]])))))

    (testing "reads with a bundle"
      (doseq [[f type] {:read-transaction "transaction" :read-batch "batch"}]
        (with-redefs [fhir-client/transact
                      (transact type read-requests (mapv read-entry patients))]
          (is (= {:type :ok :f f :value [[:r 0 17] [:r 3 12]] :versions [42 37]}
                 (invoke! f read-mops))))))

    (testing "reads with a search"
      (doseq [[f query-params] {:read-search {} :read-pages {"_count" 1}}]
        (with-redefs [fhir-client/search-type
                      (search-type (assoc query-params "_id" "id-120145-0,id-120145-3")
                                   patients)]
          (is (= {:type :ok :f f :value [[:r 0 17] [:r 3 12]] :versions [42 37]}
                 (invoke! f read-mops))))))))

(def ^:private opts
  {:nodes ["localhost:8080"] :id id :delta-time 0.001 :time-limit 60})

(def ^:private kinds
  #{:write :read-transaction :read-batch :read-search :read-pages})

(deftest generator-test
  (let [history (gen-test/perfect
                 (gen/limit 2000 (:generator (multi-patient/blaze-test opts))))
        [first-op & ops] (filterv (comp #{:invoke} :type) history)
        writes (filterv (comp #{:write} :f) ops)
        counts (frequencies (map :f ops))]
    (testing "the first operation writes all patients"
      (given first-op
        :f := :write
        [:value (partial map second)] := (range 5)))

    (testing "all kinds are generated, with about as many writes as reads"
      (is (= kinds (set (keys counts))))
      (is (< 800 (counts :write) 1200))
      (doseq [kind (disj kinds :write)]
        (is (< 150 (counts kind) 350))))

    (testing "each operation selects 2 to 5 different patients"
      (is (= #{2 3 4 5} (into #{} (map (comp count :value)) ops)))
      (is (every? #(apply distinct? (map second (:value %))) ops)))

    (testing "all patients of a write get the same value"
      (is (every? #(apply = (map peek (:value %))) writes)))

    (testing "the values ascend from write to write"
      (is (apply < (map (comp peek first :value) (into [first-op] writes)))))

    (testing "reads have no value"
      (is (every? #(every? nil? (map peek (:value %)))
                  (remove (comp #{:write} :f) ops))))))

(deftest generator-first-write-test
  (testing "the other operations start after the first write completed"
    (let [history (gen-test/perfect
                   (gen/limit 10 (:generator (multi-patient/blaze-test opts))))
          [first-op & ops] history]
      (is (every? #(< (:time first-op) (:time %)) ops)))))

(defn- temp-dir [& _]
  (.toFile (Files/createTempDirectory "jepsen" (make-array FileAttribute 0))))

(defn- check [& ops]
  (with-redefs [store/path! temp-dir]
    (checker/check (:checker (multi-patient/blaze-test opts)) {}
                   (h/history (map-indexed #(assoc %2 :index %1 :time %1) ops)) {})))

(defn- write-ops [t value]
  (let [mops [[:w 0 value] [:w 1 value]]]
    [{:process 0 :type :invoke :f :write :value mops}
     {:process 0 :type :ok :f :write :value mops :versions [t t]}]))

(defn- read-ops [f [version-0 value-0] [version-1 value-1]]
  [{:process 0 :type :invoke :f f :value [[:r 0 nil] [:r 1 nil]]}
   {:process 0 :type :ok :f f :value [[:r 0 value-0] [:r 1 value-1]]
    :versions [version-0 version-1]}])

(deftest checker-test
  (let [writes (concat (write-ops 1 1) (write-ops 2 2))
        reads (mapcat #(read-ops % [2 2] [2 2]) (disj kinds :write))]
    (testing "valid"
      (given (apply check (concat writes reads))
        :valid? := true))

    (testing "a torn read is invalid"
      (given (apply check (concat writes reads (read-ops :read-batch [2 2] [1 1])))
        :valid? := false
        [:strict-serializability :valid?] := false))

    (testing "a wrong version is invalid"
      (given (apply check (concat writes reads (read-ops :read-batch [2 2] [1 2])))
        :valid? := false
        [:versions :valid?] := false))

    (testing "a kind of read is missing"
      (given (apply check (concat writes (read-ops :read-batch [2 2] [2 2])))
        :valid? := :unknown
        [:operations :missing] := #{:read-transaction :read-search :read-pages}))))
