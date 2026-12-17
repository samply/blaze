(ns blaze.elm.expression.cache.bloom-filter-test
  (:require
   [blaze.db.api :as d]
   [blaze.db.api-stub :as api-stub :refer [with-db with-system-data]]
   [blaze.elm.compiler.test-util :as ctu]
   [blaze.elm.expression.cache.bloom-filter :as bloom-filter]
   [blaze.elm.expression.cache.bloom-filter-spec]
   [blaze.elm.expression.cache.codec-spec]
   [blaze.elm.expression.cache.codec.by-t-spec]
   [blaze.elm.expression.cache.codec.form :as form]
   [blaze.elm.expression.cache.codec.form-spec]
   [blaze.elm.literal]
   [blaze.elm.resource :as cr]
   [blaze.fhir.test-util]
   [blaze.module.test-util :refer [with-system]]
   [blaze.test-util]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [deftest is testing]]
   [juxt.iota :refer [given]]
   [taoensso.timbre :as log]))

(st/instrument)
(ctu/instrument-compile)
(log/set-min-level! :trace)

(defn- fixture [f]
  (st/instrument)
  (ctu/instrument-compile)
  (log/set-min-level! :trace)
  (f)
  (st/unstrument))

(test/use-fixtures :each fixture)

(deftest might-contain-test
  (testing "Bloom filter created on the same database state"
    (with-system-data [{:blaze.db/keys [node]} api-stub/mem-node-config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:put {:fhir/type :fhir/Patient :id "1"}]]]

      (let [elm #elm/exists #elm/retrieve{:type "Observation"}
            expr (ctu/compile {:node node :eval-context "Patient"} elm)]
        (with-db [db node]
          (let [bloom-filter (bloom-filter/create node expr)]

            (testing "Patient 0 with an Observation is in the Bloom filter"
              (let [resource (cr/mk-resource db (d/resource-handle db "Patient" "0"))]
                (is (true? (bloom-filter/might-contain? bloom-filter resource)))))

            (testing "Patient 1 without an Observation is definitely not in the Bloom filter"
              (let [resource (cr/mk-resource db (d/resource-handle db "Patient" "1"))]
                (is (false? (bloom-filter/might-contain? bloom-filter resource))))))))))

  (testing "Bloom filter can't be used for resources other than Patients"
    (with-system-data [{:blaze.db/keys [node]} api-stub/mem-node-config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:put {:fhir/type :fhir/Specimen :id "1"}]]]

      (let [elm #elm/exists #elm/retrieve{:type "Observation"}
            expr (ctu/compile {:node node :eval-context "Patient"} elm)]
        (with-db [db node]
          (let [bloom-filter (bloom-filter/create node expr)
                handle (d/resource-handle db "Specimen" "1")]

            (testing "with resource created by mk-resource"
              (let [resource (cr/mk-resource db handle)]
                (is (true? (bloom-filter/might-contain? bloom-filter resource)))))

            (testing "with resource created by resource-mapper"
              (let [[resource] (into [] (cr/resource-mapper db) [handle])]
                (is (true? (bloom-filter/might-contain? bloom-filter resource))))))))))

  (testing "Bloom filter older than the last change in the patient's compartment"
    (with-system-data [{:blaze.db/keys [node]} api-stub/mem-node-config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (let [elm #elm/exists #elm/retrieve{:type "Observation"}
            expr (ctu/compile {:node node :eval-context "Patient"} elm)
            bloom-filter (bloom-filter/create node expr)]

        @(d/transact node [[:put {:fhir/type :fhir/Observation :id "0"
                                  :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]])

        (testing "the Bloom filter can't be trusted for Patient 0 anymore"
          (with-db [db node]
            (let [resource (cr/mk-resource db (d/resource-handle db "Patient" "0"))]
              (is (true? (bloom-filter/might-contain? bloom-filter resource)))))))))

  (testing "Bloom filter newer than the database of the resource"
    (with-system-data [{:blaze.db/keys [node]} api-stub/mem-node-config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

      (let [elm #elm/exists #elm/retrieve{:type "Observation"}
            expr (ctu/compile {:node node :eval-context "Patient"} elm)]
        (with-db [db node]

          @(d/transact node [[:delete "Observation" "0"]])

          (testing "the Bloom filter created after the deletion doesn't contain Patient 0, but it can't be trusted for the older database"
            (let [bloom-filter (bloom-filter/create node expr)
                  resource (cr/mk-resource db (d/resource-handle db "Patient" "0"))]
              (is (true? (bloom-filter/might-contain? bloom-filter resource))))))))))

(deftest create-test
  (testing "with empty database"
    (with-system [{:blaze.db/keys [node]} api-stub/mem-node-config]
      (let [elm #elm/exists #elm/retrieve{:type "Observation"}
            expr (ctu/compile {:node node :eval-context "Patient"} elm)]

        (given (bloom-filter/create node expr)
          ::bloom-filter/t := 0
          ::bloom-filter/expr-form := "(exists (retrieve-related \"Patient\" (context-resource) \"Observation\"))"
          ::bloom-filter/patient-count := 0
          ::bloom-filter/mem-size := 11981))))

  (testing "with one Patient with one Observation"
    (with-system-data [{:blaze.db/keys [node]} api-stub/mem-node-config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

      (let [elm #elm/exists #elm/retrieve{:type "Observation"}
            expr (ctu/compile {:node node :eval-context "Patient"} elm)]

        (given (bloom-filter/create node expr)
          ::bloom-filter/t := 1
          ::bloom-filter/expr-form := "(exists (retrieve-related \"Patient\" (context-resource) \"Observation\"))"
          ::bloom-filter/patient-count := 1
          ::bloom-filter/mem-size := 11981))))

  (testing "with two Patients on of which has one Observation"
    (with-system-data [{:blaze.db/keys [node]} api-stub/mem-node-config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:put {:fhir/type :fhir/Patient :id "1"}]]]

      (let [elm #elm/exists #elm/retrieve{:type "Observation"}
            expr (ctu/compile {:node node :eval-context "Patient"} elm)]

        (given (bloom-filter/create node expr)
          ::bloom-filter/t := 1
          ::bloom-filter/expr-form := "(exists (retrieve-related \"Patient\" (context-resource) \"Observation\"))"
          ::bloom-filter/patient-count := 1
          ::bloom-filter/mem-size := 11981))))

  (testing "with a function call"
    (with-system-data [{:blaze.db/keys [node]} api-stub/mem-node-config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

      (let [ctx {:node node :eval-context "Patient"
                 :library {:statements
                           {:def [{:type "FunctionDef" :name "F" :context "Patient"
                                   :expression #elm/retrieve{:type "Observation"}}]}}}
            expr (ctu/compile ctx #elm/exists #elm/function-ref ["F"])]

        (testing "the hash is calculated from the form containing the function body"
          (given (bloom-filter/create node expr)
            ::bloom-filter/hash := (form/hash "(exists ((fn [] (retrieve-related \"Patient\" (context-resource) \"Observation\"))))")))

        (testing "the expression form contains the function name for display"
          (given (bloom-filter/create node expr)
            ::bloom-filter/expr-form := "(exists (call \"F\"))"
            ::bloom-filter/patient-count := 1))))))

(deftest recreate-test
  (testing "with empty database"
    (with-system [{:blaze.db/keys [node]} api-stub/mem-node-config]
      (let [elm #elm/exists #elm/retrieve{:type "Observation"}
            expr (ctu/compile {:node node :eval-context "Patient"} elm)
            bloom-filter (bloom-filter/create node expr)]

        (given (bloom-filter/recreate node bloom-filter expr)
          ::bloom-filter/t := 0
          ::bloom-filter/expr-form := "(exists (retrieve-related \"Patient\" (context-resource) \"Observation\"))"
          ::bloom-filter/patient-count := 0
          ::bloom-filter/mem-size := 11981))))

  (testing "with one Patient with one Observation added"
    (with-system [{:blaze.db/keys [node]} api-stub/mem-node-config]
      (let [elm #elm/exists #elm/retrieve{:type "Observation"}
            expr (ctu/compile {:node node :eval-context "Patient"} elm)
            bloom-filter (bloom-filter/create node expr)]

        @(d/transact node [[:put {:fhir/type :fhir/Patient :id "0"}]
                           [:put {:fhir/type :fhir/Observation :id "0"
                                  :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]])

        (given (bloom-filter/recreate node bloom-filter expr)
          ::bloom-filter/t := 1
          ::bloom-filter/expr-form := "(exists (retrieve-related \"Patient\" (context-resource) \"Observation\"))"
          ::bloom-filter/patient-count := 1
          ::bloom-filter/mem-size := 11981))))

  (testing "with one additional Patient with one Observation added"
    (with-system-data [{:blaze.db/keys [node]} api-stub/mem-node-config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (let [elm #elm/exists #elm/retrieve{:type "Observation"}
            expr (ctu/compile {:node node :eval-context "Patient"} elm)
            bloom-filter (bloom-filter/create node expr)]

        @(d/transact node [[:put {:fhir/type :fhir/Patient :id "1"}]
                           [:put {:fhir/type :fhir/Observation :id "1"
                                  :subject #fhir/Reference{:reference #fhir/string "Patient/1"}}]])

        (given (bloom-filter/recreate node bloom-filter expr)
          ::bloom-filter/t := 2
          ::bloom-filter/expr-form := "(exists (retrieve-related \"Patient\" (context-resource) \"Observation\"))"
          ::bloom-filter/patient-count := 1
          ::bloom-filter/mem-size := 11981)))))
