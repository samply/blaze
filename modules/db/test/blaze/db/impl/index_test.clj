(ns blaze.db.impl.index-test
  (:require
   [blaze.anomaly :as ba]
   [blaze.byte-string :as bs]
   [blaze.coll.core :as coll]
   [blaze.db.impl.codec :as codec]
   [blaze.db.impl.index :as index]
   [blaze.db.impl.index-spec]
   [blaze.db.kv-test-util :as kv-tu]
   [blaze.db.kv.mem]
   [blaze.db.kv.mem-spec]
   [blaze.db.test-util :as dtu :refer [with-db with-system-data]]
   [blaze.fhir.spec.type :as type]
   [blaze.module.test-util :refer [with-system]]
   [blaze.test-util :as tu]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [deftest is testing]]
   [cognitect.anomalies :as anom]
   [juxt.iota :refer [given]]))

(st/instrument)

(test/use-fixtures :each tu/fixture)

(deftest resolve-search-params-test
  (testing "sort clauses are only allowed at first position"
    (testing "second position"
      (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
        (doseq [lenient? [true false]]
          (given (ba/try-anomaly (index/resolve-search-params
                                  search-param-registry "Patient"
                                  [["gender" "male"] [:sort "_lastUpdated" :desc]] lenient?))
            ::anom/category := ::anom/incorrect
            ::anom/message := "Sort clauses are only allowed at first position."))))

    (testing "inside disjunction"
      (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
        (doseq [lenient? [true false]]
          (given (ba/try-anomaly (index/resolve-search-params
                                  search-param-registry "Patient"
                                  [[[:sort "_lastUpdated" :desc] ["gender" "male"]]] lenient?))
            ::anom/category := ::anom/incorrect
            ::anom/message := "Sort clauses are only allowed at first position.")))))

  (testing "invalid clauses are detected"
    (testing "search clause"
      (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
        (given (ba/try-anomaly (st/with-instrument-disabled
                                 (index/resolve-search-params search-param-registry "Observation"
                                                              [["code"]] false)))
          ::anom/category := ::anom/incorrect
          ::anom/message := "Clause `[\"code\"]` isn't valid.")))

    (testing "sort clause"
      (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
        (given (ba/try-anomaly (st/with-instrument-disabled
                                 (index/resolve-search-params search-param-registry "Observation"
                                                              [[:sort "code" :invalid]] false)))
          ::anom/category := ::anom/incorrect
          ::anom/message := "Clause `[:sort \"code\" :invalid]` isn't valid."))))

  (testing "with lenient handling"
    (testing "unknown search clauses are ignored"
      (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
        (is (empty? (index/resolve-search-params search-param-registry "Observation"
                                                 [["foo" "bar"]] true)))))

    (testing "unkown sort clauses cause an error"
      (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
        (given (ba/try-anomaly (index/resolve-search-params search-param-registry "Observation"
                                                            [[:sort "foo" :asc]] true))
          ::anom/category := ::anom/incorrect
          ::anom/message := "Unknown search-param `foo` in sort clause."))))

  (testing "without lenient handling"
    (testing "unknown search clauses cause an error"
      (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
        (given (ba/try-anomaly (index/resolve-search-params search-param-registry "Observation"
                                                            [["foo" "bar"]] false))
          ::anom/category := ::anom/not-found
          ::anom/message := "The search-param with code `foo` and type `Observation` was not found.")))

    (testing "unkown sort clauses cause an error"
      (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
        (given (ba/try-anomaly (index/resolve-search-params search-param-registry "Observation"
                                                            [[:sort "foo" :asc]] true))
          ::anom/category := ::anom/incorrect
          ::anom/message := "Unknown search-param `foo` in sort clause."))))

  (testing "valid clause"
    (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
      (given (index/resolve-search-params search-param-registry "GraphDefinition"
                                          [["url" "foo"]] false)
        :sort-clause := nil
        [:search-clauses count] := 1
        [:search-clauses 0 count] := 1
        [:search-clauses 0 0 count] := 4
        [:search-clauses 0 0 0 :code] := "url"
        [:search-clauses 0 0 1] := nil
        [:search-clauses 0 0 2 0] := "foo"
        [:search-clauses 0 0 3 0] :? bs/byte-string?)))

  (testing "modifier handling"
    (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
      (let [resolve-sp
            (fn [param lenient]
              (ba/try-anomaly (index/resolve-search-params
                               search-param-registry "Observation" [[param "Patient/1"]] lenient)))]
        (testing "without modifier"
          (is (not (ba/anomaly? (resolve-sp "patient" false))))
          (is (not (ba/anomaly? (resolve-sp "patient" true)))))

        (testing "implemented modifier"
          (is (not (ba/anomaly? (resolve-sp "subject:Patient" false))))
          (is (not (ba/anomaly? (resolve-sp "subject:Patient" true)))))

        (testing "unknown modifier"
          (testing "strict gives anomaly"
            (is (ba/anomaly? (resolve-sp "patient:unknown" false))))

          (testing "lenient ignores"
            (is (not (ba/anomaly? (resolve-sp "patient:unknown" true))))))

        (testing "modifier not implemented"
          (testing "strict gives anomaly"
            (is (ba/anomaly? (resolve-sp "value-string:exact" false))))

          (testing "lenient ignores"
            (is (not (ba/anomaly? (resolve-sp "value-string:exact" true)))))))))

  (testing "disjunction"
    (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
      (given (index/resolve-search-params search-param-registry "Observation"
                                          [[["status" "final"] ["code" "94564-2"]]]
                                          false)
        :sort-clause := nil
        [:search-clauses count] := 1
        [:search-clauses 0 count] := 2
        [:search-clauses 0 0 count] := 4
        [:search-clauses 0 0 0 :code] := "status"
        [:search-clauses 0 1 count] := 4
        [:search-clauses 0 1 0 :code] := "code"))))

(defn- condition [patient-idx code-idx]
  [:put {:fhir/type :fhir/Condition
         :id (format "%02d-%02d" patient-idx code-idx)
         :code (type/codeable-concept
                {:coding [(type/coding {:system (type/uri "system")
                                        :code (type/code (str "code-" code-idx))})]})
         :subject (type/reference {:reference (type/string (str "Patient/" patient-idx))})}])

(defn- counted-db [db counts]
  (assoc db :snapshot (kv-tu/counting-snapshot (:snapshot db) counts)))

(defn- num-seeks [counts]
  (transduce (keep :seeks) + (vals counts)))

(defn- seeks-and-count
  "Returns the number of seeks and the count of the resource handles of
  `query-fn` called with a db counting its seeks."
  [db query-fn]
  (let [counts (atom {})
        num (coll/count-reducible (query-fn (counted-db db counts)))]
    [(num-seeks @counts) num]))

(deftest type-query-large-clause-test
  (with-system-data [{:blaze.db/keys [node]} dtu/config]
    [(into [] (map #(vector :put {:fhir/type :fhir/Patient :id (str %)})) (range 20))
     (into [] (for [p (range 20) c (range 20)] (condition p c)))]

    (with-db [db node]
      (let [tid (codec/tid "Condition")
            {[patient-clause code-clause :as search-clauses] :search-clauses}
            (index/resolve-search-params
             (:blaze.db/search-param-registry dtu/root-system) "Condition"
             [["patient" "0"]
              (into ["code"] (map #(str "system|code-" %)) (range 99 -1 -1))]
             false)
            [intersect-seeks intersect-count]
            (seeks-and-count db #(index/type-query % tid {:search-clauses search-clauses}))
            [match-seeks match-count]
            (seeks-and-count db #(index/ordered-resource-handles % tid [patient-clause] [code-clause]))]

        (testing "the large code clause is intersected after the patient clause"
          (given (index/type-query-plan db tid {:search-clauses search-clauses})
            [:scan-clauses 0 :code] := "patient"
            [:scan-clauses 1 :code] := "code"
            :seek-clauses :? empty?))

        (testing "intersecting and matching the code clause find the same resources"
          (is (= 20 intersect-count match-count)))

        (testing "intersecting the code clause seeks less than matching it"
          (is (< (* 2 intersect-seeks) match-seeks)))))))
