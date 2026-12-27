(ns blaze.fhir.operation.evaluate-measure.measure-test
  (:require
   [blaze.anomaly :as ba :refer [when-ok]]
   [blaze.db.api :as d]
   [blaze.db.api-stub :as api-stub :refer [with-db with-system-data]]
   [blaze.elm.expression :as-alias expr]
   [blaze.elm.expression.cache :as ec]
   [blaze.elm.expression.cache.bloom-filter :as-alias bloom-filter]
   [blaze.fhir.canonical :as canonical]
   [blaze.fhir.operation.evaluate-measure.measure :as measure]
   [blaze.fhir.operation.evaluate-measure.measure-spec]
   [blaze.fhir.operation.evaluate-measure.measure.group-spec]
   [blaze.fhir.operation.evaluate-measure.measure.population-spec]
   [blaze.fhir.operation.evaluate-measure.measure.stratifier-spec]
   [blaze.fhir.operation.evaluate-measure.measure.util-spec]
   [blaze.fhir.operation.evaluate-measure.test-util :as em-tu]
   [blaze.fhir.parsing-context]
   [blaze.fhir.spec :as fhir-spec]
   [blaze.fhir.spec.type :as type]
   [blaze.fhir.test-util :refer [run-all! structure-definition-repo]]
   [blaze.fhir.util :as fu]
   [blaze.terminology-service :as-alias ts]
   [blaze.terminology-service-spec]
   [blaze.test-util :as tu :refer [given-failed-future]]
   [clojure.java.io :as io]
   [clojure.spec.alpha :as s]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [deftest is testing]]
   [cognitect.anomalies :as anom]
   [integrant.core :as ig]
   [java-time.api :as time]
   [juxt.iota :refer [given]]
   [prometheus.alpha :as prom]
   [reitit.core :as reitit]
   [taoensso.timbre :as log])
  (:import
   [java.nio.charset StandardCharsets]
   [java.util Base64]))

(set! *warn-on-reflection* true)
(st/instrument)
(log/set-min-level! :trace)

(test/use-fixtures :each tu/fixture)

(def router
  (reitit/router
   [["/Patient/{id}" {:name :Patient/instance}]
    ["/MeasureReport/{id}/_history/{vid}" {:name :MeasureReport/versioned-instance}]]
   {:syntax :bracket}))

(defmulti entry-tx-op (fn [{{:keys [method]} :request}] (:value method)))

(defmethod entry-tx-op "PUT"
  [{:keys [resource]}]
  [:put resource])

(defn- tx-ops [entries]
  (mapv entry-tx-op entries))

(defn- slurp-resource [name]
  (slurp (io/resource (str "blaze/fhir/operation/evaluate_measure/" name))))

(defn- b64-encode [s]
  (.encodeToString (Base64/getEncoder) (.getBytes ^String s)))

(defn- library-entry [query]
  {:resource
   {:fhir/type :fhir/Library
    :id "1"
    :url #fhir/uri "0"
    :content
    [(type/attachment
      {:contentType #fhir/code "text/cql"
       :data (type/base64Binary (b64-encode query))})]}
   :request
   {:method #fhir/code "PUT"
    :url #fhir/uri "Library/1"}})

(def ^:private parsing-context
  (ig/init-key
   :blaze.fhir/parsing-context
   {:structure-definition-repo structure-definition-repo}))

(defn- read-data [name]
  (let [raw (slurp-resource (str name ".json"))
        bundle (fhir-spec/parse-json parsing-context "Bundle" raw)
        library (library-entry (slurp-resource (str name ".cql")))]
    (update bundle :entry conj library)))

(def ^:private config
  (assoc
   api-stub/mem-node-config
   ::expr/cache
   {:node (ig/ref :blaze.db/node)
    :executor (ig/ref :blaze.test/manual-executor)}
   :blaze.test/manual-executor {}
   :blaze.test/executor {}))

(defn- evaluate
  ([name]
   (evaluate name "population"))
  ([name report-type]
   (evaluate name report-type false))
  ([name report-type twice-for-caching]
   (with-system-data
     [{:blaze.db/keys [node]
       ::expr/keys [cache]
       :blaze.test/keys [fixed-clock fixed-rng-fn executor]
       manual-executor :blaze.test/manual-executor
       ::ts/keys [local] :blaze/keys [value-set-expander]} config]
     [(tx-ops (:entry (read-data name)))]

     (let [context {:clock fixed-clock :rng-fn fixed-rng-fn
                    ::expr/cache cache :blaze/base-url "" ::reitit/router router
                    :terminology-service local :value-set-expander value-set-expander :executor executor}
           period [#system/date "2000" #system/date "2020"]
           params {:period period :report-type report-type}
           eval #(try
                   @(d/with-db node
                      (fn [db]
                        (let [measure @(d/pull node (d/resource-handle db "Measure" "0"))]
                          (measure/evaluate-measure (assoc context :db db) measure params))))
                   (catch Exception e
                     (ex-data (ex-cause e))))]
       (if twice-for-caching
         (when-ok [_ (eval)]
           (run-all! manual-executor)
           (eval))
         (eval))))))

(defn- first-population [result]
  (if (::anom/category result)
    (prn result)
    (-> result
        :resource
        :group first
        :population first)))

(defn- first-stratifier [result]
  (if (::anom/category result)
    (prn result)
    (-> result
        :resource
        :group first
        :stratifier first)))

(defn- first-stratifier-strata [result]
  (:stratum (first-stratifier result)))

(defn- population-concept [code]
  (type/codeable-concept
   {:coding
    [(type/coding
      {:system #fhir/uri "http://terminology.hl7.org/CodeSystem/measure-population"
       :code (type/code code)})]}))

(defn- cql-expression [expr]
  (type/expression {:language #fhir/code "text/cql-identifier"
                    :expression (type/string expr)}))

(defn- initial-population-measure
  "Measure with one group with an initial population, using the Library
  `library-ref`."
  [library-ref]
  {:fhir/type :fhir/Measure :id "0"
   :library [(type/canonical library-ref)]
   :group
   [{:fhir/type :fhir.Measure/group
     :population
     [{:fhir/type :fhir.Measure.group/population
       :code (population-concept "initial-population")
       :criteria (cql-expression "InInitialPopulation")}]}]})

(defn encode-base64 [^String s]
  (-> (Base64/getEncoder)
      (.encode (.getBytes s StandardCharsets/UTF_8))
      (String. StandardCharsets/UTF_8)))

(defn library-content [content]
  (type/attachment {:contentType #fhir/code "text/cql"
                    :data (type/base64Binary (encode-base64 content))}))

(defn library [in-initial-population]
  (format "library Retrieve
  using FHIR version '4.0.0'
  include FHIRHelpers version '4.0.0'

  context Patient

  define InInitialPopulation:
    %s" in-initial-population))

(defn library-gender [in-initial-population]
  (format "library Retrieve
  using FHIR version '4.0.0'
  include FHIRHelpers version '4.0.0'

  context Patient

  define InInitialPopulation:
    %s

  define Gender:
    Patient.gender" in-initial-population))

(def library-gender-parameter
  "library Retrieve
  using FHIR version '4.0.0'
  include FHIRHelpers version '4.0.0'

  parameter Gender String default 'male'

  context Patient

  define InInitialPopulation:
    Patient.gender = Gender")

(def library-unused-failing-definition
  "library Retrieve
  using FHIR version '4.0.0'
  include FHIRHelpers version '4.0.0'

  parameter Genders List<String>

  context Patient

  define InInitialPopulation:
    Patient.gender in Genders

  define Unused:
    singleton from Genders")

(def library-encounter
  "library Retrieve
  using FHIR version '4.0.0'
  include FHIRHelpers version '4.0.0'

  context Patient

  define InInitialPopulation:
    [Encounter]")

(def library-exists-condition
  "library Retrieve
  using FHIR version '4.0.0'
  include FHIRHelpers version '4.0.0'

  context Patient

  define InInitialPopulation:
    exists [Condition]")

(def library-medication
  "library Retrieve
  using FHIR version '4.0.0'
  include FHIRHelpers version '4.0.0'

  codesystem atc: 'http://fhir.de/CodeSystem/dimdi/atc'

  context Unfiltered

  define \"Temozolomid Refs\":
    [Medication: Code 'L01AX03' from atc] M return 'Medication/' + M.id

  context Patient

  define InInitialPopulation:
    Patient.gender = 'female' and
    exists from [MedicationStatement] M
      where M.medication.reference in \"Temozolomid Refs\"")

(def library-unfiltered-conditions
  "library Retrieve
  using FHIR version '4.0.0'
  include FHIRHelpers version '4.0.0'

  context Unfiltered

  define \"All Conditions\":
    [Condition]

  context Patient

  define InInitialPopulation:
    exists (\"All Conditions\" C where C.subject.reference = 'Patient/' + Patient.id)")

(def library-patient-encounter
  "library Retrieve
  using FHIR version '4.0.0'
  include FHIRHelpers version '4.0.0'

  context Patient

  define InInitialPopulation:
    true

  define AllEncounters:
    [Encounter]

  define Gender:
    Patient.gender")

(deftest evaluate-measure-test
  (testing "Encounter population basis"
    (with-system-data
      [{:blaze.db/keys [node] :blaze.test/keys [fixed-clock fixed-rng-fn executor]
        ::ts/keys [local] :blaze/keys [value-set-expander]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Encounter :id "0-0" :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:put {:fhir/type :fhir/Patient :id "1"}]
        [:put {:fhir/type :fhir/Encounter :id "1-0" :subject #fhir/Reference{:reference #fhir/string "Patient/1"}}]
        [:put {:fhir/type :fhir/Encounter :id "1-1" :subject #fhir/Reference{:reference #fhir/string "Patient/1"}}]
        [:put {:fhir/type :fhir/Patient :id "2"}]]
       [[:put {:fhir/type :fhir/Library :id "0" :url #fhir/uri "0"
               :content [(library-content library-encounter)]}]]]

      (with-db [db node]
        (let [context {:clock fixed-clock :rng-fn fixed-rng-fn :db db
                       :executor executor :terminology-service local :value-set-expander value-set-expander
                       :blaze/base-url "" ::reitit/router router}
              measure {:fhir/type :fhir/Measure :id "0"
                       :library [#fhir/canonical "0"]
                       :group
                       [{:fhir/type :fhir.Measure/group
                         :extension
                         [#fhir/Extension
                           {:url "http://hl7.org/fhir/us/cqfmeasures/StructureDefinition/cqfm-populationBasis"
                            :value #fhir/code "Encounter"}]
                         :population
                         [{:fhir/type :fhir.Measure.group/population
                           :code (population-concept "initial-population")
                           :criteria (cql-expression "InInitialPopulation")}]}]}]

          (testing "population report"
            (let [params {:period [#system/date "2000" #system/date "2100"]
                          :report-type "population"}]
              (given (:resource @(measure/evaluate-measure context measure params))
                :fhir/type := :fhir/MeasureReport
                [:group 0 :population 0 :code :coding 0 :code] := #fhir/code "initial-population"
                [:group 0 :population 0 :count] := #fhir/integer 3)))

          (testing "subject-list report"
            (let [params {:period [#system/date "2000" #system/date "2100"]
                          :report-type "subject-list"}
                  {:keys [resource tx-ops]} @(measure/evaluate-measure context measure params)]

              (given resource
                :fhir/type := :fhir/MeasureReport
                [:group 0 :population 0 :code :coding 0 :code] := #fhir/code "initial-population"
                [:group 0 :population 0 :count] := #fhir/integer 3
                [:group 0 :population 0 :subjectResults :reference] := #fhir/string "List/AAAAAAAAAAAAAAAA")

              (given tx-ops
                [0 0] := :create
                [0 1 :id] := "AAAAAAAAAAAAAAAA"
                [0 1 :entry 0 :item :reference] := #fhir/string "Encounter/0-0"
                [0 1 :entry 1 :item :reference] := #fhir/string "Encounter/1-0"
                [0 1 :entry 2 :item :reference] := #fhir/string "Encounter/1-1")))))))

  (testing "two groups"
    (with-system-data
      [{:blaze.db/keys [node] :blaze.test/keys [fixed-clock fixed-rng-fn executor]
        ::ts/keys [local] :blaze/keys [value-set-expander]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "male"}]
        [:put {:fhir/type :fhir/Patient :id "1" :gender #fhir/code "female"}]
        [:put {:fhir/type :fhir/Encounter :id "1-0" :subject #fhir/Reference{:reference #fhir/string "Patient/1"}}]
        [:put {:fhir/type :fhir/Patient :id "2" :gender #fhir/code "female"}]
        [:put {:fhir/type :fhir/Encounter :id "2-0" :subject #fhir/Reference{:reference #fhir/string "Patient/2"}}]
        [:put {:fhir/type :fhir/Encounter :id "2-1" :subject #fhir/Reference{:reference #fhir/string "Patient/2"}}]
        [:put {:fhir/type :fhir/Patient :id "3" :gender #fhir/code "female"}]
        [:put {:fhir/type :fhir/Encounter :id "3-0" :subject #fhir/Reference{:reference #fhir/string "Patient/3"}}]
        [:put {:fhir/type :fhir/Encounter :id "3-1" :subject #fhir/Reference{:reference #fhir/string "Patient/3"}}]
        [:put {:fhir/type :fhir/Encounter :id "3-2" :subject #fhir/Reference{:reference #fhir/string "Patient/3"}}]]
       [[:put {:fhir/type :fhir/Library :id "0" :url #fhir/uri "0"
               :content [(library-content library-patient-encounter)]}]]]

      (with-db [db node]
        (let [context {:clock fixed-clock :rng-fn fixed-rng-fn :db db
                       :executor executor :terminology-service local :value-set-expander value-set-expander
                       :blaze/base-url "" ::reitit/router router}
              measure {:fhir/type :fhir/Measure :id "0"
                       :library [#fhir/canonical "0"]
                       :group
                       [{:fhir/type :fhir.Measure/group
                         :code #fhir/CodeableConcept{:text #fhir/string "group-1"}
                         :extension
                         [#fhir/Extension
                           {:url "http://hl7.org/fhir/us/cqfmeasures/StructureDefinition/cqfm-populationBasis"
                            :value #fhir/code "boolean"}]
                         :population
                         [{:fhir/type :fhir.Measure.group/population
                           :code (population-concept "initial-population")
                           :criteria (cql-expression "InInitialPopulation")}]
                         :stratifier
                         [{:fhir/type :fhir.Measure.group/stratifier
                           :code #fhir/CodeableConcept{:text #fhir/string "gender"}
                           :criteria (cql-expression "Gender")}]}
                        {:fhir/type :fhir.Measure/group
                         :code #fhir/CodeableConcept{:text #fhir/string "group-2"}
                         :extension
                         [#fhir/Extension
                           {:url "http://hl7.org/fhir/us/cqfmeasures/StructureDefinition/cqfm-populationBasis"
                            :value #fhir/code "Encounter"}]
                         :population
                         [{:fhir/type :fhir.Measure.group/population
                           :code (population-concept "initial-population")
                           :criteria (cql-expression "AllEncounters")}]}]}]

          (testing "population report"
            (let [params {:period [#system/date "2000" #system/date "2100"]
                          :report-type "population"}]
              (given (:resource @(measure/evaluate-measure context measure params))
                :fhir/type := :fhir/MeasureReport
                [:group count] := 2
                [:group 0 :code] := #fhir/CodeableConcept{:text #fhir/string "group-1"}
                [:group 0 :population 0 :code :coding 0 :code] := #fhir/code "initial-population"
                [:group 0 :population 0 :count] := #fhir/integer 4
                [:group 1 :code] := #fhir/CodeableConcept{:text #fhir/string "group-2"}
                [:group 1 :population 0 :code :coding 0 :code] := #fhir/code "initial-population"
                [:group 1 :population 0 :count] := #fhir/integer 6)))

          (testing "subject-list report"
            (let [params {:period [#system/date "2000" #system/date "2100"]
                          :report-type "subject-list"}
                  {:keys [resource tx-ops]} @(measure/evaluate-measure context measure params)]

              (given resource
                :fhir/type := :fhir/MeasureReport
                [:group count] := 2
                [:group 0 :code] := #fhir/CodeableConcept{:text #fhir/string "group-1"}
                [:group 0 :population count] := 1
                [:group 0 :population 0 :code :coding 0 :code] := #fhir/code "initial-population"
                [:group 0 :population 0 :count] := #fhir/integer 4
                [:group 0 :population 0 :subjectResults :reference] := #fhir/string "List/AAAAAAAAAAAAAAAA"
                [:group 0 :stratifier count] := 1
                [:group 0 :stratifier 0 :stratum count] := 2
                [:group 0 :stratifier 0 :stratum 0 :value :text] := #fhir/string "male"
                [:group 0 :stratifier 0 :stratum 0 :population 0 :count] := #fhir/integer 1
                [:group 0 :stratifier 0 :stratum 0 :population 0 :subjectResults :reference] := #fhir/string "List/AAAAAAAAAAAAAAAB"
                [:group 0 :stratifier 0 :stratum 1 :value :text] := #fhir/string "female"
                [:group 0 :stratifier 0 :stratum 1 :population 0 :count] := #fhir/integer 3
                [:group 0 :stratifier 0 :stratum 1 :population 0 :subjectResults :reference] := #fhir/string "List/AAAAAAAAAAAAAAAC"
                [:group 1 :code] := #fhir/CodeableConcept{:text #fhir/string "group-2"}
                [:group 1 :population count] := 1
                [:group 1 :population 0 :code :coding 0 :code] := #fhir/code "initial-population"
                [:group 1 :population 0 :count] := #fhir/integer 6
                [:group 1 :population 0 :subjectResults :reference] := #fhir/string "List/AAAAAAAAAAAAAAAD")

              (given tx-ops
                count := 4
                [0 0] := :create
                [0 1 :id] := "AAAAAAAAAAAAAAAA"
                [0 1 :entry count] := 4
                [0 1 :entry 0 :item :reference] := #fhir/string "Patient/0"
                [0 1 :entry 1 :item :reference] := #fhir/string "Patient/1"
                [0 1 :entry 2 :item :reference] := #fhir/string "Patient/2"
                [0 1 :entry 3 :item :reference] := #fhir/string "Patient/3"
                [1 0] := :create
                [1 1 :id] := "AAAAAAAAAAAAAAAB"
                [1 1 :entry count] := 1
                [1 1 :entry 0 :item :reference] := #fhir/string "Patient/0"
                [2 0] := :create
                [2 1 :id] := "AAAAAAAAAAAAAAAC"
                [2 1 :entry count] := 3
                [2 1 :entry 0 :item :reference] := #fhir/string "Patient/1"
                [2 1 :entry 1 :item :reference] := #fhir/string "Patient/2"
                [2 1 :entry 2 :item :reference] := #fhir/string "Patient/3"
                [3 0] := :create
                [3 1 :id] := "AAAAAAAAAAAAAAAD"
                [3 1 :entry count] := 6
                [3 1 :entry 0 :item :reference] := #fhir/string "Encounter/1-0"
                [3 1 :entry 1 :item :reference] := #fhir/string "Encounter/2-0"
                [3 1 :entry 2 :item :reference] := #fhir/string "Encounter/2-1"
                [3 1 :entry 3 :item :reference] := #fhir/string "Encounter/3-0"
                [3 1 :entry 4 :item :reference] := #fhir/string "Encounter/3-1"
                [3 1 :entry 5 :item :reference] := #fhir/string "Encounter/3-2")))))))

  (testing "library with syntax error"
    (with-system-data
      [{:blaze.db/keys [node] :blaze.test/keys [fixed-clock fixed-rng-fn executor]
        ::ts/keys [local] :blaze/keys [value-set-expander]} config]
      [[[:put {:fhir/type :fhir/Library :id "0" :url #fhir/uri "0"
               :content [(library-content "library Test
                                           define Error: (")]}]]]

      (with-db [db node]
        (let [context {:clock fixed-clock :rng-fn fixed-rng-fn :db db
                       :blaze/base-url "" ::reitit/router router
                       :executor executor :terminology-service local :value-set-expander value-set-expander}
              measure-id "measure-id-133021"
              measure {:fhir/type :fhir/Measure :id measure-id
                       :library [#fhir/canonical "0"]
                       :group
                       [{:fhir/type :fhir.Measure/group
                         :population
                         [{:fhir/type :fhir.Measure.group/population
                           :code (population-concept "initial-population")}]}]}
              params {:period [#system/date "2000" #system/date "2020"]
                      :report-type "population"}]

          (given-failed-future (measure/evaluate-measure context measure params)
            ::anom/category := ::anom/incorrect
            ::anom/message := "Syntax error at <EOF>"
            :measure-id := measure-id
            :fhir/issue := "value"
            :fhir.issue/expression := "Measure.library")))))

  (testing "canonical library reference with version"
    (with-system-data
      [{:blaze.db/keys [node] :blaze.test/keys [fixed-clock fixed-rng-fn executor]
        ::ts/keys [local] :blaze/keys [value-set-expander]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "male"}]
        [:put {:fhir/type :fhir/Patient :id "1" :gender #fhir/code "female"}]
        [:put {:fhir/type :fhir/Patient :id "2" :gender #fhir/code "female"}]]
       [[:put {:fhir/type :fhir/Library :id "0" :url #fhir/uri "0"
               :version #fhir/string "9.0.0"
               :content [(library-content (library "Patient.gender = 'male'"))]}]
        [:put {:fhir/type :fhir/Library :id "1" :url #fhir/uri "0"
               :version #fhir/string "10.0.0"
               :content [(library-content (library "Patient.gender = 'female'"))]}]]]

      (with-db [db node]
        (let [context {:clock fixed-clock :rng-fn fixed-rng-fn :db db
                       :executor executor :terminology-service local :value-set-expander value-set-expander
                       :blaze/base-url "" ::reitit/router router}
              params {:period [#system/date "2000" #system/date "2020"]
                      :report-type "population"}]

          (testing "without a version, the numerically highest version `10.0.0` is used"
            (let [measure (initial-population-measure "0")]
              (given (:resource @(measure/evaluate-measure context measure params))
                [:group 0 :population 0 :count] := #fhir/integer 2)))

          (testing "with a version, that exact version is used"
            (let [measure (initial-population-measure "0|9.0.0")]
              (given (:resource @(measure/evaluate-measure context measure params))
                [:group 0 :population 0 :count] := #fhir/integer 1)))

          (testing "with an unknown version, the Library is not found"
            (let [measure (initial-population-measure "0|8.0.0")]
              (given-failed-future (measure/evaluate-measure context measure params)
                ::anom/category := ::anom/incorrect
                ::anom/message := "The Library resource with canonical URI `0|8.0.0` was not found."
                :fhir/issue := "value"
                :fhir.issue/expression := "Measure.library")))

          (testing "with a blank version, the version is ignored"
            (doseq [library-ref ["0|" "0| "]]
              (let [measure (initial-population-measure library-ref)]
                (given (:resource @(measure/evaluate-measure context measure params))
                  [:group 0 :population 0 :count] := #fhir/integer 2))))))))

  (testing "missing criteria"
    (with-system-data
      [{:blaze.db/keys [node] :blaze.test/keys [fixed-clock fixed-rng-fn executor]
        ::ts/keys [local] :blaze/keys [value-set-expander]} config]
      [[[:put {:fhir/type :fhir/Library :id "0" :url #fhir/uri "0"
               :content [(library-content (library-gender true))]}]]]

      (with-db [db node]
        (let [context {:clock fixed-clock :rng-fn fixed-rng-fn :db db
                       :blaze/base-url "" ::reitit/router router
                       :executor executor :terminology-service local :value-set-expander value-set-expander}
              measure-id "measure-id-133021"
              measure {:fhir/type :fhir/Measure :id measure-id
                       :library [#fhir/canonical "0"]
                       :group
                       [{:fhir/type :fhir.Measure/group
                         :population
                         [{:fhir/type :fhir.Measure.group/population
                           :code (population-concept "initial-population")}]}]}
              params {:period [#system/date "2000" #system/date "2020"]
                      :report-type "population"}]

          (given-failed-future (measure/evaluate-measure context measure params)
            ::anom/category := ::anom/incorrect
            ::anom/message := "Missing criteria."
            :measure-id := measure-id
            :fhir/issue := "required"
            :fhir.issue/expression := "Measure.group[0].population[0]")))))

  (testing "evaluation timeout"
    (with-system-data
      [{:blaze.db/keys [node] :blaze.test/keys [fixed-clock fixed-rng-fn executor]
        ::ts/keys [local] :blaze/keys [value-set-expander]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]
       [[:put {:fhir/type :fhir/Library :id "0" :url #fhir/uri "0"
               :content [(library-content (library-gender true))]}]]]

      (with-db [db node]
        (let [context {:clock fixed-clock :rng-fn fixed-rng-fn
                       :db db :timeout (time/seconds 0)
                       :executor executor :terminology-service local :value-set-expander value-set-expander
                       :blaze/base-url "" ::reitit/router router}
              measure-id "measure-id-132321"
              measure {:fhir/type :fhir/Measure :id measure-id
                       :library [#fhir/canonical "0"]
                       :group
                       [{:fhir/type :fhir.Measure/group
                         :population
                         [{:fhir/type :fhir.Measure.group/population
                           :code (population-concept "initial-population")
                           :criteria (cql-expression "InInitialPopulation")}]}]}
              params {:period [#system/date "2000" #system/date "2020"]}]

          (doseq [report-type ["population" "subject-list"]
                  :let [params (assoc params :report-type report-type)]]

            (given-failed-future (measure/evaluate-measure context measure params)
              ::anom/category := ::anom/interrupted
              ::anom/message := "Timeout of 0 millis eclipsed while evaluating."
              :measure-id := measure-id))))))

  (testing "cancellation"
    (with-system-data
      [{:blaze.db/keys [node] :blaze.test/keys [fixed-clock fixed-rng-fn executor]
        ::ts/keys [local] :blaze/keys [value-set-expander]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]
       [[:put {:fhir/type :fhir/Library :id "0" :url #fhir/uri "0"
               :content [(library-content (library-gender true))]}]]]

      (doseq [cancelled? [(ba/interrupted "The evaluation was cancelled.") nil]]
        (with-db [db node]
          (let [context {:clock fixed-clock :rng-fn fixed-rng-fn
                         :db db :blaze/cancelled? (constantly cancelled?)
                         :executor executor :terminology-service local :value-set-expander value-set-expander
                         :blaze/base-url "" ::reitit/router router}
                measure-id "measure-id-132321"
                measure {:fhir/type :fhir/Measure :id measure-id
                         :library [#fhir/canonical "0"]
                         :group
                         [{:fhir/type :fhir.Measure/group
                           :population
                           [{:fhir/type :fhir.Measure.group/population
                             :code (population-concept "initial-population")
                             :criteria (cql-expression "InInitialPopulation")}]}]}
                params {:period [#system/date "2000" #system/date "2020"]}]

            (doseq [report-type ["population" "subject-list"]
                    :let [params (assoc params :report-type report-type)]]

              (if cancelled?
                (given-failed-future (measure/evaluate-measure context measure params)
                  ::anom/category := ::anom/interrupted
                  ::anom/message := "The evaluation was cancelled."
                  :measure-id := measure-id)

                (given @(measure/evaluate-measure context measure params)
                  [:resource :fhir/type] := :fhir/MeasureReport)))))))

    (testing "Encounter population basis"
      (with-system-data
        [{:blaze.db/keys [node] :blaze.test/keys [fixed-clock fixed-rng-fn executor]
          ::ts/keys [local] :blaze/keys [value-set-expander]} config]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]
          [:put {:fhir/type :fhir/Encounter :id "0-0" :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
          [:put {:fhir/type :fhir/Patient :id "1"}]
          [:put {:fhir/type :fhir/Encounter :id "1-0" :subject #fhir/Reference{:reference #fhir/string "Patient/1"}}]
          [:put {:fhir/type :fhir/Encounter :id "1-1" :subject #fhir/Reference{:reference #fhir/string "Patient/1"}}]
          [:put {:fhir/type :fhir/Patient :id "2"}]]
         [[:put {:fhir/type :fhir/Library :id "0" :url #fhir/uri "0"
                 :content [(library-content library-encounter)]}]]]

        (with-db [db node]
          (let [context {:clock fixed-clock :rng-fn fixed-rng-fn :db db
                         :blaze/cancelled?
                         (constantly (ba/interrupted "msg-114556"))
                         :executor executor :terminology-service local :value-set-expander value-set-expander
                         :blaze/base-url "" ::reitit/router router}
                measure {:fhir/type :fhir/Measure :id "0"
                         :library [#fhir/canonical "0"]
                         :group
                         [{:fhir/type :fhir.Measure/group
                           :extension
                           [#fhir/Extension
                             {:url "http://hl7.org/fhir/us/cqfmeasures/StructureDefinition/cqfm-populationBasis"
                              :value #fhir/code "Encounter"}]
                           :population
                           [{:fhir/type :fhir.Measure.group/population
                             :code (population-concept "initial-population")
                             :criteria (cql-expression "InInitialPopulation")}]}]}
                params {:period [#system/date "2000" #system/date "2020"]}]

            (doseq [report-type ["population" "subject-list"]
                    :let [params (assoc params :report-type report-type)]]

              (given-failed-future (measure/evaluate-measure context measure params)
                ::anom/category := ::anom/interrupted
                ::anom/message := "msg-114556"
                :measure-id := "0")))))))

  (testing "single subject"
    (doseq [subject-ref ["0" ["Patient" "0"]]
            [library count] [[(library true) 1] [(library false) 0]]]
      (with-system-data
        [{:blaze.db/keys [node] :blaze.test/keys [fixed-clock fixed-rng-fn executor]
          ::ts/keys [local] :blaze/keys [value-set-expander]} config]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]
          [:put {:fhir/type :fhir/Library :id "0" :url #fhir/uri "0"
                 :content [(library-content library)]}]]]

        (with-db [db node]
          (let [context {:clock fixed-clock :rng-fn fixed-rng-fn :db db
                         :executor executor :terminology-service local :value-set-expander value-set-expander
                         :blaze/base-url "" ::reitit/router router}
                measure {:fhir/type :fhir/Measure :id "0"
                         :url #fhir/uri "measure-155437"
                         :library [#fhir/canonical "0"]
                         :group
                         [{:fhir/type :fhir.Measure/group
                           :population
                           [{:fhir/type :fhir.Measure.group/population
                             :code (population-concept "initial-population")
                             :criteria (cql-expression "InInitialPopulation")}]}]}
                params {:period [#system/date "2000" #system/date "2020"]
                        :report-type "subject"
                        :subject-ref subject-ref}]

            (given (:resource @(measure/evaluate-measure context measure params))
              :fhir/type := :fhir/MeasureReport
              :status := #fhir/code "complete"
              :type := #fhir/code "individual"
              :measure := #fhir/canonical "measure-155437"
              [:subject :reference] := #fhir/string "Patient/0"
              :date := #fhir/dateTime #system/date-time "1970-01-01T00:00Z"
              :period := #fhir/Period{:start #fhir/dateTime #system/date-time "2000"
                                      :end #fhir/dateTime #system/date-time "2020"}
              [:group 0 :population 0 :code :coding 0 :code] := #fhir/code "initial-population"
              [:group 0 :population 0 :count :value] := count)))))

    (testing "with stratifiers"
      (doseq [[library count] [[(library-gender true) 1] [(library-gender false) 0]]]
        (with-system-data
          [{:blaze.db/keys [node] :blaze.test/keys [fixed-clock fixed-rng-fn executor]
            ::ts/keys [local] :blaze/keys [value-set-expander]} config]
          [[[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "male"}]
            [:put {:fhir/type :fhir/Library :id "0" :url #fhir/uri "0"
                   :content [(library-content library)]}]]]

          (with-db [db node]
            (let [context {:clock fixed-clock :rng-fn fixed-rng-fn :db db
                           :executor executor :terminology-service local :value-set-expander value-set-expander
                           :blaze/base-url "" ::reitit/router router}
                  measure {:fhir/type :fhir/Measure :id "0"
                           :url #fhir/uri "measure-155502"
                           :library [#fhir/canonical "0"]
                           :group
                           [{:fhir/type :fhir.Measure/group
                             :population
                             [{:fhir/type :fhir.Measure.group/population
                               :code (population-concept "initial-population")
                               :criteria (cql-expression "InInitialPopulation")}]
                             :stratifier
                             [{:fhir/type :fhir.Measure.group/stratifier
                               :code #fhir/CodeableConcept{:text #fhir/string "gender"}
                               :criteria (cql-expression "Gender")}]}]}
                  params {:period [#system/date "2000" #system/date "2020"]
                          :report-type "subject"
                          :subject-ref "0"}]

              (given (:resource @(measure/evaluate-measure context measure params))
                :fhir/type := :fhir/MeasureReport
                :status := #fhir/code "complete"
                :type := #fhir/code "individual"
                :measure := #fhir/canonical "measure-155502"
                [:subject :reference] := #fhir/string "Patient/0"
                :date := #fhir/dateTime #system/date-time "1970-01-01T00:00Z"
                :period := #fhir/Period{:start #fhir/dateTime #system/date-time "2000"
                                        :end #fhir/dateTime #system/date-time "2020"}
                [:group 0 :population 0 :code :coding 0 :code] := #fhir/code "initial-population"
                [:group 0 :population 0 :count :value] := count
                [:group 0 :stratifier 0 :code 0 :text] := #fhir/string "gender"
                [:group 0 :stratifier 0 :stratum 0 :value :text :value] := (when (= 1 count) "male")
                [:group 0 :stratifier 0 :stratum 0 :population 0 :count :value] := (when (= 1 count) 1)))))))

    (testing "invalid subject"
      (with-system-data
        [{:blaze.db/keys [node] :blaze.test/keys [fixed-clock fixed-rng-fn executor]
          ::ts/keys [local] :blaze/keys [value-set-expander]} config]
        [[[:put {:fhir/type :fhir/Library :id "0" :url #fhir/uri "0"
                 :content [(library-content (library-gender true))]}]]]

        (with-db [db node]
          (let [context {:clock fixed-clock :rng-fn fixed-rng-fn :db db
                         :blaze/base-url "" ::reitit/router router
                         :executor executor :terminology-service local :value-set-expander value-set-expander}
                measure {:fhir/type :fhir/Measure :id "0"
                         :library [#fhir/canonical "0"]
                         :group
                         [{:fhir/type :fhir.Measure/group
                           :population
                           [{:fhir/type :fhir.Measure.group/population
                             :code (population-concept "initial-population")
                             :criteria (cql-expression "InInitialPopulation")}]}]}
                params {:period [#system/date "2000" #system/date "2020"]
                        :report-type "subject"
                        :subject-ref ["Observation" "0"]}]

            (given-failed-future (measure/evaluate-measure context measure params)
              ::anom/category := ::anom/incorrect
              ::anom/message := "Type mismatch between evaluation subject `Observation` and Measure subject `Patient`.")))))

    (testing "missing subject"
      (with-system-data
        [{:blaze.db/keys [node] :blaze.test/keys [fixed-clock fixed-rng-fn executor]
          ::ts/keys [local] :blaze/keys [value-set-expander]} config]
        [[[:put {:fhir/type :fhir/Library :id "0" :url #fhir/uri "0"
                 :content [(library-content (library-gender true))]}]]]

        (with-db [db node]
          (let [context {:clock fixed-clock :rng-fn fixed-rng-fn :db db
                         :blaze/base-url "" ::reitit/router router
                         :executor executor :terminology-service local :value-set-expander value-set-expander}
                measure {:fhir/type :fhir/Measure :id "0"
                         :library [#fhir/canonical "0"]
                         :group
                         [{:fhir/type :fhir.Measure/group
                           :population
                           [{:fhir/type :fhir.Measure.group/population
                             :code (population-concept "initial-population")
                             :criteria (cql-expression "InInitialPopulation")}]}]}
                params {:period [#system/date "2000" #system/date "2020"]
                        :report-type "subject"
                        :subject-ref "0"}]

            (given-failed-future (measure/evaluate-measure context measure params)
              ::anom/category := ::anom/incorrect
              ::anom/message := "Subject with type `Patient` and id `0` was not found.")))))

    (testing "deleted subject"
      (with-system-data
        [{:blaze.db/keys [node] :blaze.test/keys [fixed-clock fixed-rng-fn executor]
          ::ts/keys [local] :blaze/keys [value-set-expander]} config]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]
          [:put {:fhir/type :fhir/Library :id "0" :url #fhir/uri "0"
                 :content [(library-content (library-gender true))]}]]
         [[:delete "Patient" "0"]]]

        (with-db [db node]
          (let [context {:clock fixed-clock :rng-fn fixed-rng-fn :db db
                         :blaze/base-url "" ::reitit/router router
                         :executor executor :terminology-service local :value-set-expander value-set-expander}
                measure {:fhir/type :fhir/Measure :id "0"
                         :library [#fhir/canonical "0"]
                         :group
                         [{:fhir/type :fhir.Measure/group
                           :population
                           [{:fhir/type :fhir.Measure.group/population
                             :code (population-concept "initial-population")
                             :criteria (cql-expression "InInitialPopulation")}]}]}
                params {:period [#system/date "2000" #system/date "2020"]
                        :report-type "subject"
                        :subject-ref "0"}]

            (given-failed-future (measure/evaluate-measure context measure params)
              ::anom/category := ::anom/incorrect
              ::anom/message := "Subject with type `Patient` and id `0` was not found.")))))))

(defn- extension-finder
  "Returns a function selecting the extension with the given `url` from a
  collection of extensions (for use as a `given` path segment)."
  [url]
  (fn [extensions]
    (some #(when (= url (:url %)) %) extensions)))

(def ^:private bloom-filter-ratio
  (extension-finder (canonical/url "StructureDefinition/bloom-filter-ratio")))

(def ^:private legacy-bloom-filter-ratio
  (extension-finder (canonical/old-url "StructureDefinition/bloom-filter-ratio")))

(defn- patient-condition-tx-ops [id]
  (cond-> [[:put {:fhir/type :fhir/Patient :id (str id)}]]
    (even? id)
    (conj [:put {:fhir/type :fhir/Condition :id (str id)
                 :subject (type/reference {:reference (type/string (str "Patient/" id))})}])))

(defn- patient-medication-tx-ops [id]
  (cond-> [[:put {:fhir/type :fhir/Patient :id (str id)
                  :gender (if (even? id) #fhir/code "female" #fhir/code "male")}]]
    (zero? (rem id 4))
    (conj [:put {:fhir/type :fhir/MedicationStatement :id (str id)
                 :medication #fhir/Reference{:reference #fhir/string "Medication/0"}
                 :subject (type/reference {:reference (type/string (str "Patient/" id))})}])))

(defn- slow-type-query
  "Returns a variant of the `type-query` function that takes at least `millis`
  longer."
  [type-query millis]
  (fn [db type clauses]
    (Thread/sleep (long millis))
    (type-query db type clauses)))

(defn- eval-duration [measure-report]
  (-> measure-report :extension first :value :value :value))

(deftest evaluate-measure-eval-duration-test
  (testing "the eval duration includes the preparation, starting with resolving the library"
    (with-system-data
      [{:blaze.db/keys [node] :blaze.test/keys [fixed-clock fixed-rng-fn executor]
        ::ts/keys [local] :blaze/keys [value-set-expander]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Library :id "0" :url #fhir/uri "0"
               :content [(library-content (library true))]}]]]

      (with-db [db node]
        (let [context {:clock fixed-clock :rng-fn fixed-rng-fn :db db
                       :executor executor :terminology-service local :value-set-expander value-set-expander
                       :blaze/base-url "" ::reitit/router router}
              measure (initial-population-measure "0")
              params {:period [#system/date "2000" #system/date "2020"]
                      :report-type "population"}]

          (with-redefs [d/type-query (slow-type-query d/type-query 100)]
            (is (<= 0.1 (eval-duration (:resource @(measure/evaluate-measure context measure params)))))))))))

(def ^:private measure-ops
  ["resolve-library" "translate" "parse" "compile" "eval-unfiltered"
   "optimize-patient-criteria" "resolve-refs" "optimize" "attach-cache"
   "evaluate"])

(defn- duration-counts []
  (into {} (map (juxt identity em-tu/duration-count)) measure-ops))

(defn- duration-count-increments
  "Returns the increments of the duration counts of all ops since the
  `previous` counts."
  [previous]
  (merge-with - (duration-counts) previous))

(deftest evaluate-measure-duration-seconds-test
  (testing "the duration of every phase is observed"
    (with-system-data
      [{:blaze.db/keys [node] ::expr/keys [cache]
        :blaze.test/keys [fixed-clock fixed-rng-fn executor]
        ::ts/keys [local] :blaze/keys [value-set-expander]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Library :id "0" :url #fhir/uri "0"
               :content [(library-content (library true))]}]]]

      (with-db [db node]
        (let [context {:clock fixed-clock :rng-fn fixed-rng-fn :db db
                       :executor executor :terminology-service local :value-set-expander value-set-expander
                       :blaze/base-url "" ::reitit/router router}
              measure (initial-population-measure "0")
              params {:period [#system/date "2000" #system/date "2020"]
                      :report-type "population"}]

          (testing "with cache"
            (let [counts (duration-counts)]
              @(measure/evaluate-measure (assoc context ::expr/cache cache) measure params)

              (given (duration-count-increments counts)
                "resolve-library" := 1
                "translate" := 1
                "parse" := 1
                "compile" := 1
                "eval-unfiltered" := 1
                "optimize-patient-criteria" := 1
                "resolve-refs" := 1
                "optimize" := 1
                "attach-cache" := 1
                "evaluate" := 1)))

          (testing "without cache"
            (let [counts (duration-counts)]
              @(measure/evaluate-measure context measure params)

              (given (duration-count-increments counts)
                "optimize" := 1
                "attach-cache" := 0
                "evaluate" := 1)))

          (testing "for a single subject"
            (let [params (assoc params :report-type "subject" :subject-ref "0")
                  counts (duration-counts)]
              @(measure/evaluate-measure context measure params)

              (given (duration-count-increments counts)
                "eval-unfiltered" := 1
                "optimize-patient-criteria" := 0
                "resolve-refs" := 1
                "evaluate" := 1)))

          (testing "also if the library isn't found"
            (let [measure (initial-population-measure "unknown-104512")
                  counts (duration-counts)]
              (given-failed-future (measure/evaluate-measure context measure params)
                ::anom/category := ::anom/incorrect
                ::anom/message := "The Library resource with canonical URI `unknown-104512` was not found.")

              (given (duration-count-increments counts)
                "resolve-library" := 1
                "translate" := 0
                "evaluate" := 0)))

          (testing "also if the evaluation is cancelled"
            (let [context (assoc context :blaze/cancelled? (constantly (ba/interrupted "msg-104738")))
                  counts (duration-counts)]
              (given-failed-future (measure/evaluate-measure context measure params)
                ::anom/category := ::anom/interrupted
                ::anom/message := "msg-104738")

              (given (duration-count-increments counts)
                "resolve-library" := 1
                "optimize" := 1
                "evaluate" := 1)))))))

  (testing "the duration of a failing phase is observed but not that of the following phases"
    (with-system-data
      [{:blaze.db/keys [node] :blaze.test/keys [fixed-clock fixed-rng-fn executor]
        ::ts/keys [local] :blaze/keys [value-set-expander]} config]
      [[[:put {:fhir/type :fhir/Library :id "0" :url #fhir/uri "0"
               :content [(library-content "library Test
                                           define Error: (")]}]
        [:put {:fhir/type :fhir/Library :id "1" :url #fhir/uri "1"
               :content [(library-content "library Test
                                           define Error: from ({1}) A, ({2}) B return A")]}]]]

      (with-db [db node]
        (let [context {:clock fixed-clock :rng-fn fixed-rng-fn :db db
                       :executor executor :terminology-service local :value-set-expander value-set-expander
                       :blaze/base-url "" ::reitit/router router}
              params {:period [#system/date "2000" #system/date "2020"]
                      :report-type "population"}]

          (testing "translate"
            (let [measure (initial-population-measure "0")
                  counts (duration-counts)]
              (given-failed-future (measure/evaluate-measure context measure params)
                ::anom/message := "Syntax error at <EOF>")

              (given (duration-count-increments counts)
                "resolve-library" := 1
                "translate" := 1
                "parse" := 0
                "compile" := 0
                "evaluate" := 0)))

          (testing "parse"
            (let [measure (initial-population-measure "1")
                  counts (duration-counts)]
              (given-failed-future (measure/evaluate-measure context measure params)
                ::anom/category := ::anom/unsupported
                ::anom/message := "Unsupported number of 2 sources in query.")

              (given (duration-count-increments counts)
                "translate" := 1
                "parse" := 1
                "compile" := 0
                "evaluate" := 0))))))))

(def library-patient-criteria
  "library Retrieve
  using FHIR version '4.0.0'
  include FHIRHelpers version '4.0.0'

  parameter GenderParam String default 'other'

  context Patient

  define FemaleOrMale:
    Patient.gender = 'female' or Patient.gender = 'male'

  define Parameter:
    Patient.gender = GenderParam

  define FemaleOrMaleWithCondition:
    FemaleOrMale and exists [Condition]

  define NotFemale:
    not (Patient.gender = 'female')

  define FemaleAndMale:
    Patient.gender = 'female' and Patient.gender = 'male'

  define Gender:
    Patient.gender

  define Everyone:
    true

  define AllConditions:
    [Condition]

  define function IsFemaleOrMale(condition Condition):
    FemaleOrMale

  context Unfiltered

  define Matches:
    FemaleOrMale

  define NumMatches:
    Count(Matches M where M return all M)

  context Patient

  define FemaleIfThreeMatches:
    Patient.gender = 'female' and NumMatches = 3")

(defn- population-measure
  "Measure with one group with an initial population with the criterion
  `population` and stratifiers with the criteria `stratifiers`."
  [population & stratifiers]
  (cond-> (assoc-in (initial-population-measure "0")
                    [:group 0 :population 0 :criteria]
                    (cql-expression population))
    stratifiers
    (assoc-in [:group 0 :stratifier]
              (mapv
               (fn [name]
                 {:fhir/type :fhir.Measure.group/stratifier
                  :code (type/codeable-concept {:text (type/string name)})
                  :criteria (cql-expression name)})
               stratifiers))))

(defn- strata-counts [stratifier]
  (into {}
        (map (fn [{:keys [value population]}]
               [(-> value :text :value) (-> population first :count :value)]))
        (:stratum stratifier)))

(defn- component-strata-counts
  "Returns a map of the value of the first component to the count of the first
  population of each stratum of `stratifier`."
  [stratifier]
  (into {}
        (map (fn [{:keys [component population]}]
               [(-> component first :value :text :value)
                (-> population first :count :value)]))
        (:stratum stratifier)))

(defn- population-basis [type]
  (type/extension
   {:url "http://hl7.org/fhir/us/cqfmeasures/StructureDefinition/cqfm-populationBasis"
    :value (type/code type)}))

(deftest evaluate-measure-patient-criteria-test
  (with-system-data
    [{:blaze.db/keys [node] :blaze.test/keys [fixed-clock fixed-rng-fn executor]
      ::ts/keys [local] :blaze/keys [value-set-expander]} config]
    [[[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "female"}]
      [:put {:fhir/type :fhir/Patient :id "1" :gender #fhir/code "male"}]
      [:put {:fhir/type :fhir/Patient :id "2" :gender #fhir/code "other"}]
      [:put {:fhir/type :fhir/Patient :id "3" :gender #fhir/code "unknown"}]
      [:put {:fhir/type :fhir/Patient :id "4"}]
      [:put {:fhir/type :fhir/Patient :id "5"
             :gender #fhir/code{:extension [#fhir/Extension{:url "foo" :value #fhir/string "bar"}]}}]
      [:put {:fhir/type :fhir/Patient :id "6" :gender #fhir/code "male"}]
      [:put {:fhir/type :fhir/Condition :id "0" :subject #fhir/Reference{:reference #fhir/string "Patient/1"}}]
      [:put {:fhir/type :fhir/Condition :id "1" :subject #fhir/Reference{:reference #fhir/string "Patient/2"}}]]
     [[:put {:fhir/type :fhir/Library :id "0" :url #fhir/uri "0"
             :content [(library-content library-patient-criteria)]}]]]

    (with-db [db node]
      (let [context {:clock fixed-clock :rng-fn fixed-rng-fn :db db
                     :executor executor :terminology-service local :value-set-expander value-set-expander
                     :blaze/base-url "" ::reitit/router router}
            evaluate (fn [measure params]
                       @(measure/evaluate-measure
                         context measure
                         (merge {:period [#system/date "2000" #system/date "2020"]
                                 :report-type "population"}
                                params)))
            population-count #(-> (first-population %) :count :value)]

        (doseq [[expression ids]
                {"FemaleOrMale" ["0" "1" "6"]
                 "Parameter" ["2"]
                 "FemaleOrMaleWithCondition" ["1"]
                 "NotFemale" ["1" "2" "3" "6"]
                 "FemaleAndMale" []
                 "FemaleIfThreeMatches" ["0"]}]
          (testing expression
            (testing "population report"
              (is (= (count ids)
                     (population-count (evaluate (population-measure expression) {})))))

            (testing "subject-list report"
              (let [{[[_ {:keys [entry]}]] :tx-ops :as result}
                    (evaluate (population-measure expression) {:report-type "subject-list"})]
                (is (= (count ids) (population-count result)))
                (is (= (mapv (partial str "Patient/") ids)
                       (mapv (comp :value :reference :item) entry)))))

            (testing "subject report"
              (doseq [id (map str (range 7))]
                (is (= (if (some #{id} ids) 1 0)
                       (population-count
                        (evaluate (population-measure expression)
                                  {:report-type "subject" :subject-ref id}))))))))

        (testing "with stratifier"
          (testing "with another expression"
            (let [result (evaluate (population-measure "FemaleOrMale" "Gender") {})]
              (is (= 3 (population-count result)))
              (is (= {"female" 1 "male" 2} (strata-counts (first-stratifier result))))))

          (testing "with an expression containing the criterion of the population"
            (let [result (evaluate (population-measure "FemaleOrMale" "FemaleOrMaleWithCondition") {})]
              (is (= 3 (population-count result)))
              (is (= {"false" 2 "true" 1} (strata-counts (first-stratifier result))))))

          (testing "with a criterion that is also the criterion of another population"
            (let [measure (-> (population-measure "NotFemale" "FemaleOrMale")
                              (update :group conj (-> (population-measure "FemaleOrMale") :group first)))
                  result (evaluate measure {})]
              (is (= 4 (population-count result)))
              (is (= {"true" 2 "false" 2} (strata-counts (first-stratifier result))))
              (is (= 3 (-> result :resource :group second :population first :count :value)))))

          (testing "with a component that is also the criterion of a population"
            (let [measure (-> (population-measure "Everyone" "Everyone")
                              (assoc-in [:group 0 :stratifier 0 :component]
                                        [{:fhir/type :fhir.Measure.group.stratifier/component
                                          :code #fhir/CodeableConcept{:text #fhir/string "FemaleOrMale"}
                                          :criteria (cql-expression "FemaleOrMale")}])
                              (update :group conj (-> (population-measure "FemaleOrMale") :group first)))
                  result (evaluate measure {})]
              (is (= 7 (population-count result)))
              (is (= {"true" 3 "false" 2 "null" 2}
                     (component-strata-counts (first-stratifier result))))))

          (testing "with a function that refers to the criterion of a population"
            (let [measure (-> (population-measure "AllConditions" "IsFemaleOrMale")
                              (assoc-in [:group 0 :extension] [(population-basis "Condition")])
                              (update :group conj (-> (population-measure "FemaleOrMale") :group first)))
                  result (evaluate measure {})]
              (is (= 2 (population-count result)))
              (is (= {"true" 1 "false" 1} (strata-counts (first-stratifier result))))
              (is (= 3 (-> result :resource :group second :population first :count :value))))))))))

(deftest evaluate-measure-count-only-test
  (testing "the database counts the Patients if only their number is needed"
    (with-system-data
      [{:blaze.db/keys [node] :blaze.test/keys [fixed-clock fixed-rng-fn executor]
        ::ts/keys [local] :blaze/keys [value-set-expander]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "female"}]
        [:put {:fhir/type :fhir/Patient :id "1" :gender #fhir/code "male"}]
        [:put {:fhir/type :fhir/Patient :id "2" :gender #fhir/code "male"}]
        [:put {:fhir/type :fhir/Library :id "0" :url #fhir/uri "0"
               :content [(library-content (library-gender "Patient.gender = 'male'"))]}]]]

      (with-db [db node]
        (let [context {:clock fixed-clock :rng-fn fixed-rng-fn :db db
                       :executor executor :terminology-service local :value-set-expander value-set-expander
                       :blaze/base-url "" ::reitit/router router}
              params {:period [#system/date "2000" #system/date "2020"]
                      :report-type "population"}]

          (with-redefs [d/type-list (em-tu/unexpected-call "type-list")
                        d/execute-query (em-tu/unexpected-call "execute-query")]
            (given (first-population @(measure/evaluate-measure context (initial-population-measure "0") params))
              :count := #fhir/integer 2)))))))

(def library-gender-medication
  "library Retrieve
  using FHIR version '4.0.0'
  include FHIRHelpers version '4.0.0'

  context Patient

  define InInitialPopulation:
    Patient.gender = 'female' and exists [MedicationStatement]")

(defn- bloom-filter-checks
  "Returns the number of times a Bloom filter of an `exists` expression was
  checked, no matter whether that avoided the evaluation of the expression."
  []
  (+ (prom/get ec/bloom-filter-useful-total "exists")
     (prom/get ec/bloom-filter-not-useful-total "exists")))

(deftest evaluate-measure-cache-test
  (testing "Condition"
    (with-system-data
      [{:blaze.db/keys [node]
        ::expr/keys [cache]
        :blaze.test/keys [fixed-clock fixed-rng-fn executor]
        manual-executor :blaze.test/manual-executor
        ::ts/keys [local] :blaze/keys [value-set-expander]} config]
      [(into [] (mapcat patient-condition-tx-ops) (range 2000))
       [[:put {:fhir/type :fhir/Library :id "0" :url #fhir/uri "0"
               :content [(library-content library-exists-condition)]}]]]

      (with-db [db node]
        (let [context {:clock fixed-clock :rng-fn fixed-rng-fn :db db
                       ::expr/cache cache :executor executor
                       :terminology-service local :value-set-expander value-set-expander
                       :blaze/base-url "" ::reitit/router router}
              measure {:fhir/type :fhir/Measure :id "0"
                       :library [#fhir/canonical "0"]
                       :group
                       [{:fhir/type :fhir.Measure/group
                         :population
                         [{:fhir/type :fhir.Measure.group/population
                           :code (population-concept "initial-population")
                           :criteria (cql-expression "InInitialPopulation")}]}]}]

          (testing "without bloom filter because it's not available yet"
            (let [params {:period [#system/date "2000" #system/date "2100"]
                          :report-type "population"}]
              (given (:resource @(measure/evaluate-measure context measure params))
                :fhir/type := :fhir/MeasureReport
              ;; current bloom-filter-ratio extension
                [:extension bloom-filter-ratio :url] := "https://blaze-server.org/fhir/StructureDefinition/bloom-filter-ratio"
                [:extension bloom-filter-ratio :value :numerator :value] := #fhir/decimal 0M
                [:extension bloom-filter-ratio :value :denominator :value] := #fhir/decimal 1M
              ;; legacy bloom-filter-ratio extension
                [:extension legacy-bloom-filter-ratio :url] := "https://samply.github.io/blaze/fhir/StructureDefinition/bloom-filter-ratio"
                [:extension legacy-bloom-filter-ratio :value :numerator :value] := #fhir/decimal 0M
                [:extension legacy-bloom-filter-ratio :value :denominator :value] := #fhir/decimal 1M
                [:group 0 :population 0 :count] := #fhir/integer 1000)))

          (run-all! manual-executor)

          (testing "with bloom filter"
            (let [params {:period [#system/date "2000" #system/date "2100"]
                          :report-type "population"}]
              (given (:resource @(measure/evaluate-measure context measure params))
                :fhir/type := :fhir/MeasureReport
                [:extension bloom-filter-ratio :value :numerator :value] := #fhir/decimal 1M
                [:extension bloom-filter-ratio :value :denominator :value] := #fhir/decimal 1M
                [:group 0 :population 0 :count] := #fhir/integer 1000))

            (given (into [] (ec/list-by-t cache))
              count := 1
              [0 ::bloom-filter/expr-form] := "(exists (retrieve-related \"Patient\" (context-resource) \"Condition\"))"))))))

  (testing "Medication"
    (with-system-data
      [{:blaze.db/keys [node]
        ::expr/keys [cache]
        :blaze.test/keys [fixed-clock fixed-rng-fn executor]
        manual-executor :blaze.test/manual-executor
        ::ts/keys [local] :blaze/keys [value-set-expander]} config]
      [[[:put {:fhir/type :fhir/Medication :id "0"
               :code #fhir/CodeableConcept{:coding [#fhir/Coding{:system #fhir/uri "http://fhir.de/CodeSystem/dimdi/atc" :code #fhir/code "L01AX03"}]}}]]
       (into [] (mapcat patient-medication-tx-ops) (range 2000))
       [[:put {:fhir/type :fhir/Library :id "0" :url #fhir/uri "0"
               :content [(library-content library-medication)]}]]]

      (with-db [db node]
        (let [context {:clock fixed-clock :rng-fn fixed-rng-fn :db db
                       ::expr/cache cache :executor executor
                       :terminology-service local :value-set-expander value-set-expander
                       :blaze/base-url "" ::reitit/router router}
              measure {:fhir/type :fhir/Measure :id "0"
                       :library [#fhir/canonical "0"]
                       :group
                       [{:fhir/type :fhir.Measure/group
                         :population
                         [{:fhir/type :fhir.Measure.group/population
                           :code (population-concept "initial-population")
                           :criteria (cql-expression "InInitialPopulation")}]}]}]

          (testing "without bloom filter because it's not available yet"
            (let [params {:period [#system/date "2000" #system/date "2100"]
                          :report-type "population"}]
              (given (:resource @(measure/evaluate-measure context measure params))
                :fhir/type := :fhir/MeasureReport
                [:extension bloom-filter-ratio :value :numerator :value] := #fhir/decimal 0M
                [:extension bloom-filter-ratio :value :denominator :value] := #fhir/decimal 1M
                [:group 0 :population 0 :count] := #fhir/integer 500)))

          (run-all! manual-executor)

          (testing "with bloom filter"
            (let [params {:period [#system/date "2000" #system/date "2100"]
                          :report-type "population"}]
              (given (:resource @(measure/evaluate-measure context measure params))
                :fhir/type := :fhir/MeasureReport
                [:extension bloom-filter-ratio :value :numerator :value] := #fhir/decimal 1M
                [:extension bloom-filter-ratio :value :denominator :value] := #fhir/decimal 1M
                [:group 0 :population 0 :count] := #fhir/integer 500))

            (given (into [] (ec/list-by-t cache))
              count := 1
              [0 ::bloom-filter/expr-form] := "(exists (eduction-query (matcher [[\"medication\" \"Medication/0\"]]) (retrieve-related \"Patient\" (context-resource) \"MedicationStatement\")))"))))))

  (testing "criterion with a type query and a leftover"
    (with-system-data
      [{:blaze.db/keys [node]
        ::expr/keys [cache]
        :blaze.test/keys [fixed-clock fixed-rng-fn executor]
        manual-executor :blaze.test/manual-executor
        ::ts/keys [local] :blaze/keys [value-set-expander]} config]
      [[[:put {:fhir/type :fhir/Medication :id "0"}]]
       (into [] (mapcat patient-medication-tx-ops) (range 40))
       [[:put {:fhir/type :fhir/Library :id "0" :url #fhir/uri "0"
               :content [(library-content library-gender-medication)]}]]]

      (with-db [db node]
        (let [context {:clock fixed-clock :rng-fn fixed-rng-fn :db db
                       ::expr/cache cache :executor executor
                       :terminology-service local :value-set-expander value-set-expander
                       :blaze/base-url "" ::reitit/router router}
              params {:period [#system/date "2000" #system/date "2100"]
                      :report-type "population"}
              evaluate #(:resource @(measure/evaluate-measure context % params))
              measure (population-measure "InInitialPopulation")]

          (testing "the Bloom filter is requested only once"
            (given (evaluate measure)
              [:extension bloom-filter-ratio :value :numerator :value] := #fhir/decimal 0M
              [:extension bloom-filter-ratio :value :denominator :value] := #fhir/decimal 1M
              [:group 0 :population 0 :count] := #fhir/integer 10))

          (run-all! manual-executor)

          (testing "the leftover uses the Bloom filter on each of the female Patients"
            (let [previous (bloom-filter-checks)]
              (given (evaluate measure)
                [:extension bloom-filter-ratio :value :numerator :value] := #fhir/decimal 1M
                [:extension bloom-filter-ratio :value :denominator :value] := #fhir/decimal 1M
                [:group 0 :population 0 :count] := #fhir/integer 10)
              (is (= 20.0 (- (bloom-filter-checks) previous)))))

          (testing "a stratifier with the same criterion uses the Bloom filter on each of the Patients in the population"
            (let [previous (bloom-filter-checks)]
              (given (evaluate (population-measure "InInitialPopulation" "InInitialPopulation"))
                [:group 0 :population 0 :count] := #fhir/integer 10
                [:group 0 :stratifier 0 strata-counts] := {"true" 10})
              (is (= 30.0 (- (bloom-filter-checks) previous)))))))))

  (testing "Query over an Unfiltered expression with each evaluation in its own database scope"
    (with-system-data
      [{:blaze.db/keys [node]
        ::expr/keys [cache]
        :blaze.test/keys [fixed-clock fixed-rng-fn executor]
        manual-executor :blaze.test/manual-executor
        ::ts/keys [local] :blaze/keys [value-set-expander]} config]
      [(into [] (mapcat patient-condition-tx-ops) (range 20))
       [[:put {:fhir/type :fhir/Library :id "0" :url #fhir/uri "0"
               :content [(library-content library-unfiltered-conditions)]}]]]

      (let [context {:clock fixed-clock :rng-fn fixed-rng-fn
                     ::expr/cache cache :executor executor
                     :terminology-service local :value-set-expander value-set-expander
                     :blaze/base-url "" ::reitit/router router}
            measure {:fhir/type :fhir/Measure :id "0"
                     :library [#fhir/canonical "0"]
                     :group
                     [{:fhir/type :fhir.Measure/group
                       :population
                       [{:fhir/type :fhir.Measure.group/population
                         :code (population-concept "initial-population")
                         :criteria (cql-expression "InInitialPopulation")}]}]}
            params {:period [#system/date "2000" #system/date "2100"]
                    :report-type "population"}
            evaluate #(:resource @(d/with-db node
                                    (fn [db]
                                      (measure/evaluate-measure (assoc context :db db) measure params))))]

        (testing "without Bloom filter because it's not available yet"
          (given (evaluate)
            :fhir/type := :fhir/MeasureReport
            [:extension bloom-filter-ratio :value :numerator :value] := #fhir/decimal 0M
            [:extension bloom-filter-ratio :value :denominator :value] := #fhir/decimal 1M
            [:group 0 :population 0 :count] := #fhir/integer 10))

        (testing "without Bloom filter because its creation didn't run yet"
          (given (evaluate)
            :fhir/type := :fhir/MeasureReport
            [:extension bloom-filter-ratio :value :numerator :value] := #fhir/decimal 0M
            [:extension bloom-filter-ratio :value :denominator :value] := #fhir/decimal 1M
            [:group 0 :population 0 :count] := #fhir/integer 10))

        (run-all! manual-executor)

        (testing "with Bloom filter created after the scopes of the evaluations have ended"
          (given (evaluate)
            :fhir/type := :fhir/MeasureReport
            [:extension bloom-filter-ratio :value :numerator :value] := #fhir/decimal 1M
            [:extension bloom-filter-ratio :value :denominator :value] := #fhir/decimal 1M
            [:group 0 :population 0 :count] := #fhir/integer 10)

          (given (into [] (ec/list-by-t cache))
            count := 1
            [0 ::bloom-filter/patient-count] := 10)))))

  (testing "Bloom filter newer than the database isn't attached"
    (with-system-data
      [{:blaze.db/keys [node]
        ::expr/keys [cache]
        :blaze.test/keys [fixed-clock fixed-rng-fn executor]
        manual-executor :blaze.test/manual-executor
        ::ts/keys [local] :blaze/keys [value-set-expander]} config]
      [(into [] (mapcat patient-condition-tx-ops) (range 2000))
       [[:put {:fhir/type :fhir/Library :id "0" :url #fhir/uri "0"
               :content [(library-content library-exists-condition)]}]]]

      (with-db [db node]
        (let [context {:clock fixed-clock :rng-fn fixed-rng-fn :db db
                       ::expr/cache cache :executor executor
                       :terminology-service local :value-set-expander value-set-expander
                       :blaze/base-url "" ::reitit/router router}
              measure {:fhir/type :fhir/Measure :id "0"
                       :library [#fhir/canonical "0"]
                       :group
                       [{:fhir/type :fhir.Measure/group
                         :population
                         [{:fhir/type :fhir.Measure.group/population
                           :code (population-concept "initial-population")
                           :criteria (cql-expression "InInitialPopulation")}]}]}
              params {:period [#system/date "2000" #system/date "2100"]
                      :report-type "population"}]

          @(d/transact node [[:delete "Condition" "0"]])

          (testing "create the Bloom filter on the newer database state"
            (with-db [db node]
              @(measure/evaluate-measure (assoc context :db db) measure params))
            (run-all! manual-executor)

            (given (into [] (ec/list-by-t cache))
              count := 1
              [0 ::bloom-filter/t] := 3))

          (testing "evaluating on the older database doesn't attach the newer Bloom filter"
            (given (:resource @(measure/evaluate-measure context measure params))
              :fhir/type := :fhir/MeasureReport
              [:extension bloom-filter-ratio :value :numerator :value] := #fhir/decimal 0M
              [:extension bloom-filter-ratio :value :denominator :value] := #fhir/decimal 1M
              [:group 0 :population 0 :count] := #fhir/integer 1000)))))))

(defmacro testing-query [name count]
  `(testing ~name
     (is (= ~count (-> (first-population (evaluate ~name)) :count :value)))))

(deftest integration-test
  (testing-query "q1" 2)

  (testing-query "q2" 1)

  (testing-query "q3" 1)

  (testing-query "q4" 1)

  (testing-query "q5" 1)

  (testing-query "q6" 1)

  (testing-query "q7" 1)

  (testing-query "q8" 1)

  (testing-query "q9" 1)

  (testing-query "q10" 1)

  (testing-query "q11" 1)

  (testing-query "q12" 1)

  (testing-query "q13" 1)

  (testing-query "q14" 1)

  (testing-query "q15" 1)

  (testing-query "q16" 1)

  (testing-query "q17" 2)

  (testing-query "q18-specimen-bmi" 1)

  (testing-query "q24" 1)

  (testing-query "q28-relationship-procedure-condition" 1)

  (testing-query "q33-incompatible-quantities" 1)

  (testing-query "q34-medication" 1)

  (testing-query "q35-literal-library-ref" 1)

  (testing-query "q36-parameter" 1)

  (testing-query "q37-overlaps" 3)

  (testing-query "q38-di-surv" 2)

  (testing-query "q39-social-sec-num" 1)

  (testing-query "q42-medication-2" 2)

  (testing-query "q43-medication-3" 2)

  (testing-query "q44-tnm-t" 1)

  (testing-query "q45-histology" 1)

  (testing-query "q46-between-date" 1)

  (testing-query "q47-managing-organization" 1)

  (testing-query "q48-concept" 2)

  (testing-query "q49-length" 1)

  (testing-query "q50-specimen-condition-reference" 1)

  (testing-query "q51-specimen-condition-reference-2" 1)

  (testing-query "q53-population-basis-boolean" 2)

  (testing "q57-mii-specimen-reference"
    ;; we have only one Bloom filter here, because the database contains only
    ;; specimen with one of the six codes
    (given (evaluate "q57-mii-specimen-reference" "population" true)
      [:resource :extension bloom-filter-ratio :value :numerator :value] := #fhir/decimal 1M
      [:resource :extension bloom-filter-ratio :value :denominator :value] := #fhir/decimal 1M
      [first-population :count] := #fhir/integer 1))

  (testing-query "q59-icd10-code-version-independent" 2)

  (testing-query "q60-medication" 2)

  (testing-query "q61-encounter-class" 2)

  (testing-query "q62-consent" 4)

  (testing-query "q63-blood-pressure" 1)

  (testing-query "q64-in-value-set-gender" 1)

  (testing-query "q65-in-code-system-gender" 2)

  (testing-query "q66-observation-specimen" 2)

  (testing-query "q67-icd10-value-set" 2)

  (testing-query "q69-encounter-during-study-period" 2)

  (testing-query "q70-period-without-end-overlaps" 2)

  (testing-query "q71-gender-condition-exclusion" 2)

  (testing-query "q72-gender-age-bmi" 2)

  (testing-query "q73-gender-specific-hemoglobin" 2)

  (testing-query "q74-gender-medication" 2)

  (let [result (evaluate "q1" "subject-list")]
    (testing "MeasureReport is valid"
      (is (s/valid? :fhir/Resource (:resource result))))

    (given (first-population result)
      :count := #fhir/integer 2
      [:subjectResults :reference] := #fhir/string "List/AAAAAAAAAAAAAAAA")

    (given (second (first (:tx-ops result)))
      :fhir/type := :fhir/List
      :id := "AAAAAAAAAAAAAAAA"
      [:entry 0 :item :reference] := #fhir/string "Patient/0"
      [:entry 1 :item :reference] := #fhir/string "Patient/3")))

(deftest stratifier-integration-test
  (let [result (evaluate "q19-stratifier-ageclass")]
    (testing "MeasureReport is valid"
      (is (s/valid? :fhir/Resource (:resource result))))

    (testing "MeasureReport type is `summary`"
      (is (= #fhir/code "summary" (-> result :resource :type))))

    (given (first-stratifier result)
      keys := [:fhir/type :code :stratum]
      :fhir/type := :fhir.MeasureReport.group/stratifier
      [:code count] := 1
      [:code 0] := #fhir/CodeableConcept{:text #fhir/string "age-class"})

    (given (first-stratifier-strata result)
      [0 :value :text] := #fhir/string "10"
      [0 :population 0 :code :coding 0 :system] := #fhir/uri "http://terminology.hl7.org/CodeSystem/measure-population"
      [0 :population 0 :code :coding 0 :code] := #fhir/code "initial-population"
      [0 :population 0 :count] := #fhir/integer 1
      [1 :value :text] := #fhir/string "70"
      [1 :population 0 :count] := #fhir/integer 2))

  (let [result (evaluate "q19-stratifier-ageclass" "subject-list")]
    (testing "MeasureReport is valid"
      (is (s/valid? :fhir/Resource (:resource result))))

    (testing "MeasureReport type is `subject-list`"
      (is (= #fhir/code "subject-list" (-> result :resource :type))))

    (given (first-stratifier-strata result)
      [0 :value :text] := #fhir/string "10"
      [0 :population 0 :count] := #fhir/integer 1
      [0 :population 0 :subjectResults :reference] := #fhir/string "List/AAAAAAAAAAAAAAAB"
      [1 :value :text] := #fhir/string "70"
      [1 :population 0 :count] := #fhir/integer 2
      [1 :population 0 :subjectResults :reference] := #fhir/string "List/AAAAAAAAAAAAAAAC")

    (given (:tx-ops result)
      [1 1 :fhir/type] := :fhir/List
      [1 1 :id] := "AAAAAAAAAAAAAAAB"
      [1 1 :status] := #fhir/code "current"
      [1 1 :mode] := #fhir/code "working"
      [1 1 :entry 0 :item :reference] := #fhir/string "Patient/0"
      [2 1 :fhir/type] := :fhir/List
      [2 1 :id] := "AAAAAAAAAAAAAAAC"
      [2 1 :entry 0 :item :reference] := #fhir/string "Patient/1"
      [2 1 :entry 1 :item :reference] := #fhir/string "Patient/2"))

  (given (first-stratifier-strata (evaluate "q20-stratifier-city"))
    [0 :value :text] := #fhir/string "Jena"
    [0 :population 0 :count] := #fhir/integer 3
    [1 :value :text] := #fhir/string "Leipzig"
    [1 :population 0 :count] := #fhir/integer 1)

  (given (first-stratifier-strata (evaluate "q21-stratifier-city-of-only-women"))
    [0 :value :text] := #fhir/string "Jena"
    [0 :population 0 :count] := #fhir/integer 2)

  (given (evaluate "q22-stratifier-multiple-cities-fail")
    ::anom/category := ::anom/incorrect
    ::anom/message := "CQL expression `City` returned more than one value for resource `Patient/0`.")

  (let [result (evaluate "q23-stratifier-ageclass-and-gender")]
    (given (first-stratifier result)
      keys := [:fhir/type :stratum]
      :fhir/type := :fhir.MeasureReport.group/stratifier)

    (given (first-stratifier-strata result)
      count := 4
      [0 keys] := [:fhir/type :component :population]
      [0 :fhir/type] := :fhir.MeasureReport.group.stratifier/stratum
      [0 :component 0 :code :text] := #fhir/string "age-class"
      [0 :component 0 :value :text] := #fhir/string "10"
      [0 :component 1 :code :text] := #fhir/string "gender"
      [0 :component 1 :value :text] := #fhir/string "male"
      [0 :population 0 :code :coding 0 :system] := #fhir/uri "http://terminology.hl7.org/CodeSystem/measure-population"
      [0 :population 0 :code :coding 0 :code] := #fhir/code "initial-population"
      [0 :population 0 :count] := #fhir/integer 1
      [1 :component 0 :value :text] := #fhir/string "70"
      [1 :component 1 :value :text] := #fhir/string "male"
      [1 :population 0 :count] := #fhir/integer 1
      [2 :component 0 :value :text] := #fhir/string "70"
      [2 :component 1 :value :text] := #fhir/string "female"
      [2 :population 0 :count] := #fhir/integer 2
      [3 :component 0 :value :text] := #fhir/string "10"
      [3 :component 1 :value :text] := #fhir/string "divers"
      [3 :population 0 :count] := #fhir/integer 1))

  (let [result (evaluate "q23-stratifier-ageclass-and-gender" "subject-list")]
    (testing "MeasureReport is valid"
      (is (s/valid? :fhir/Resource (:resource result))))

    (given (first-stratifier-strata result)
      count := 4
      [0 :component 0 :code :text] := #fhir/string "age-class"
      [0 :component 0 :value :text] := #fhir/string "10"
      [0 :component 1 :code :text] := #fhir/string "gender"
      [0 :component 1 :value :text] := #fhir/string "male"
      [0 :population 0 :code :coding 0 :system] := #fhir/uri "http://terminology.hl7.org/CodeSystem/measure-population"
      [0 :population 0 :code :coding 0 :code] := #fhir/code "initial-population"
      [0 :population 0 :count] := #fhir/integer 1
      [0 :population 0 :subjectResults :reference] := #fhir/string "List/AAAAAAAAAAAAAAAB"
      [1 :component 0 :value :text] := #fhir/string "70"
      [1 :component 1 :value :text] := #fhir/string "male"
      [1 :population 0 :count] := #fhir/integer 1
      [1 :population 0 :subjectResults :reference] := #fhir/string "List/AAAAAAAAAAAAAAAC"
      [2 :component 0 :value :text] := #fhir/string "70"
      [2 :component 1 :value :text] := #fhir/string "female"
      [2 :population 0 :count] := #fhir/integer 2
      [2 :population 0 :subjectResults :reference] := #fhir/string "List/AAAAAAAAAAAAAAAD"
      [3 :component 0 :value :text] := #fhir/string "10"
      [3 :component 1 :value :text] := #fhir/string "divers"
      [3 :population 0 :count] := #fhir/integer 1
      [3 :population 0 :subjectResults :reference] := #fhir/string "List/AAAAAAAAAAAAAAAE")

    (given (:tx-ops result)
      [1 1 :fhir/type] := :fhir/List
      [1 1 :id] := "AAAAAAAAAAAAAAAB"
      [1 1 :entry 0 :item :reference] := #fhir/string "Patient/0"
      [2 1 :fhir/type] := :fhir/List
      [2 1 :id] := "AAAAAAAAAAAAAAAC"
      [2 1 :entry 0 :item :reference] := #fhir/string "Patient/1"
      [3 1 :fhir/type] := :fhir/List
      [3 1 :id] := "AAAAAAAAAAAAAAAD"
      [3 1 :entry 0 :item :reference] := #fhir/string "Patient/2"
      [3 1 :entry 1 :item :reference] := #fhir/string "Patient/3"))

  (given (first-stratifier-strata (evaluate "q25-stratifier-collection"))
    [0 :value :text] := #fhir/string "Organization/collection-0"
    [0 :population 0 :count] := #fhir/integer 1
    [1 :value :text] := #fhir/string "Organization/collection-1"
    [1 :population 0 :count] := #fhir/integer 1)

  (given (first-stratifier-strata (evaluate "q26-stratifier-bmi"))
    [0 :value :text] := #fhir/string "37"
    [0 :population 0 :count] := #fhir/integer 1
    [1 :value :text] := #fhir/string "null"
    [1 :population 0 :count] := #fhir/integer 2)

  (given (first-stratifier-strata (evaluate "q27-stratifier-calculated-bmi"))
    [0 :value :text] := #fhir/string "26.8"
    [0 :population 0 :count] := #fhir/integer 1
    [1 :value :text] := #fhir/string "null"
    [1 :population 0 :count] := #fhir/integer 2)

  (given (first-stratifier-strata (evaluate "q29-stratifier-sample-material-type"))
    count := 2
    [0 :value :text] := #fhir/string "liquid"
    [0 :population 0 :count] := #fhir/integer 1
    [1 :value :text] := #fhir/string "tissue"
    [1 :population 0 :count] := #fhir/integer 1)

  (given (evaluate "q30-stratifier-with-missing-expression")
    ::anom/category := ::anom/incorrect
    ::anom/message := "Missing expression with name `SampleMaterialTypeCategory`."
    :expression-name := "SampleMaterialTypeCategory"
    :measure-id := "0")

  (given (first-stratifier-strata (evaluate "q31-stratifier-storage-temperature"))
    count := 2
    [0 :value :text] := #fhir/string "temperature2to10"
    [0 :population 0 :count] := #fhir/integer 1
    [1 :value :text] := #fhir/string "temperatureGN"
    [1 :population 0 :count] := #fhir/integer 1)

  (given (first-stratifier-strata (evaluate "q32-stratifier-underweight"))
    count := 2
    [0 :value :text] := #fhir/string "true"
    [0 :population 0 :count] := #fhir/integer 1
    [1 :value :text] := #fhir/string "false"
    [1 :population 0 :count] := #fhir/integer 2)

  (given (first-stratifier-strata (evaluate "q40-specimen-stratifier"))
    count := 2
    [0 :value :text] := #fhir/string "blood-plasma"
    [0 :population 0 :count] := #fhir/integer 4
    [1 :value :text] := #fhir/string "peripheral-blood-cells-vital"
    [1 :population 0 :count] := #fhir/integer 3)

  (given (first-stratifier-strata (evaluate "q41-specimen-multi-stratifier"))
    count := 4
    [0 :component 0 :code :coding 0 :code :value] := "sample-diagnosis"
    [0 :component 0 :value :text] := #fhir/string "C34.9"
    [0 :component 1 :code :coding 0 :code :value] := "sample-type"
    [0 :component 1 :value :text] := #fhir/string "blood-plasma"
    [0 :population 0 :count] := #fhir/integer 2
    [1 :component 0 :value :text] := #fhir/string "C34.9"
    [1 :component 1 :value :text] := #fhir/string "peripheral-blood-cells-vital"
    [1 :population 0 :count] := #fhir/integer 1
    [2 :component 0 :value :text] := #fhir/string "C50.9"
    [2 :component 1 :value :text] := #fhir/string "blood-plasma"
    [2 :population 0 :count] := #fhir/integer 2
    [3 :component 0 :value :text] := #fhir/string "C50.9"
    [3 :component 1 :value :text] := #fhir/string "peripheral-blood-cells-vital"
    [3 :population 0 :count] := #fhir/integer 2)

  (given (first-stratifier-strata (evaluate "q52-sort-with-missing-values"))
    count := 1
    [0 :value :text] := #fhir/string "Condition[id = 0, t = 1, last-change-t = 2]"
    [0 :population 0 :count] := #fhir/integer 1)

  (given (first-stratifier-strata (evaluate "q54-stratifier-condition-code"))
    count := 2
    [0 :value :coding 0 :system] := #fhir/uri "http://hl7.org/fhir/sid/icd-10"
    [0 :value :coding 0 :code] := #fhir/code "C41.9"
    [0 :population 0 :count] := #fhir/integer 1
    [1 :value :coding 0 :system] := #fhir/uri "http://hl7.org/fhir/sid/icd-10"
    [1 :value :coding 0 :code] := #fhir/code "C41.6"
    [1 :population 0 :count] := #fhir/integer 2)

  (given (first-stratifier-strata (evaluate "q55-stratifier-bmi-observation"))
    count := 1
    [0 :value :text] := #fhir/string "36.6 kg/m2"
    [0 :extension 0 :url] := "http://hl7.org/fhir/5.0/StructureDefinition/extension-MeasureReport.group.stratifier.stratum.value"
    [0 :extension 0 :value :value] := #fhir/decimal 36.6M
    [0 :extension 0 :value :unit] := #fhir/string "kg/m2"
    [0 :extension 0 :value :system] := #fhir/uri "http://unitsofmeasure.org"
    [0 :extension 0 :value :code] := #fhir/code "kg/m2"
    [0 :population 0 :count] := #fhir/integer 1)

  (given (first-stratifier-strata (evaluate "q56-stratifier-observation-code-value"))
    count := 2
    [0 :component 0 :code :text] := #fhir/string "code"
    [0 :component 0 :value :coding 0 :system] := #fhir/uri "http://loinc.org"
    [0 :component 0 :value :coding 0 :code] := #fhir/code "39156-5"
    [0 :component 1 :code :text] := #fhir/string "value"
    [0 :component 1 :value :text] := #fhir/string "36.6 kg/m2"
    [0 :component 1 :extension 0 :url] := "http://hl7.org/fhir/5.0/StructureDefinition/extension-MeasureReport.group.stratifier.stratum.component.value"
    [0 :component 1 :extension 0 :value :value] := #fhir/decimal 36.6M
    [0 :component 1 :extension 0 :value :unit] := #fhir/string "kg/m2"
    [0 :component 1 :extension 0 :value :system] := #fhir/uri "http://unitsofmeasure.org"
    [0 :component 1 :extension 0 :value :code] := #fhir/code "kg/m2"
    [0 :population 0 :count] := #fhir/integer 1
    [1 :component 1 :extension 0 :url] := "http://hl7.org/fhir/5.0/StructureDefinition/extension-MeasureReport.group.stratifier.stratum.component.value"
    [1 :component 0 :code :text] := #fhir/string "code"
    [1 :component 0 :value :coding 0 :system] := #fhir/uri "http://loinc.org"
    [1 :component 0 :value :coding 0 :code] := #fhir/code "8302-2"
    [1 :component 1 :code :text] := #fhir/string "value"
    [1 :component 1 :value :text] := #fhir/string "178 cm"
    [1 :component 1 :extension 0 :value :value] := #fhir/decimal 178M
    [1 :component 1 :extension 0 :value :unit] := #fhir/string "cm"
    [1 :component 1 :extension 0 :value :system] := #fhir/uri "http://unitsofmeasure.org"
    [1 :component 1 :extension 0 :value :code] := #fhir/code "cm"
    [1 :population 0 :count] := #fhir/integer 1))

(deftest queries-with-errors-test
  (testing "overly large non-parsable query"
    (given (evaluate "q58-overly-large-nonparsable-query")
      ::anom/category := ::anom/fault
      ::anom/message := "Error while parsing the ELM representation of a CQL library: Could not convert library to JSON using JAXB serializer.")))

(deftest evaluate-measure-parameters-test
  (with-system-data
    [{:blaze.db/keys [node] :blaze.test/keys [fixed-clock fixed-rng-fn executor]
      ::ts/keys [local] :blaze/keys [value-set-expander]} config]
    [[[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "male"}]
      [:put {:fhir/type :fhir/Patient :id "1" :gender #fhir/code "female"}]
      [:put {:fhir/type :fhir/Patient :id "2" :gender #fhir/code "female"}]
      [:put {:fhir/type :fhir/Library :id "0" :url #fhir/uri "0"
             :content [(library-content library-gender-parameter)]}]]]

    (with-db [db node]
      (let [context {:clock fixed-clock :rng-fn fixed-rng-fn :db db
                     :blaze/base-url "" ::reitit/router router
                     :executor executor :terminology-service local :value-set-expander value-set-expander}
            measure {:fhir/type :fhir/Measure :id "0"
                     :library [#fhir/canonical "0"]
                     :group
                     [{:fhir/type :fhir.Measure/group
                       :population
                       [{:fhir/type :fhir.Measure.group/population
                         :code (population-concept "initial-population")
                         :criteria (cql-expression "InInitialPopulation")}]}]}
            params {:period [#system/date "2000" #system/date "2020"]
                    :report-type "population"}]

        (testing "without supplied parameters the library default `male` is used"
          (given (first-population @(measure/evaluate-measure context measure params))
            :count := #fhir/integer 1))

        (testing "a supplied `Gender` parameter overrides the library default"
          (let [params (assoc params :parameters
                              (fu/parameters "Gender" #fhir/string "female"))]
            (given (first-population @(measure/evaluate-measure context measure params))
              :count := #fhir/integer 2)))

        (testing "a supplied `Gender` parameter not matching any patient"
          (let [params (assoc params :parameters
                              (fu/parameters "Gender" #fhir/string "other"))]
            (given (first-population @(measure/evaluate-measure context measure params))
              :count := #fhir/integer 0)))

        (testing "an unknown parameter results in an anomaly"
          (let [params (assoc params :parameters
                              (fu/parameters "Unknown" #fhir/string "x"))]
            (given-failed-future (measure/evaluate-measure context measure params)
              ::anom/category := ::anom/incorrect
              ::anom/message := "Unknown parameter `Unknown`."
              :measure-id := "0")))

        (testing "an unsupported parameter type results in an anomaly"
          (let [params (assoc params :parameters
                              (fu/parameters "Gender" #fhir/Quantity{:value #fhir/decimal 1M}))]
            (given-failed-future (measure/evaluate-measure context measure params)
              ::anom/category := ::anom/unsupported
              ::anom/message := "Unsupported type `Quantity` of parameter `Gender`."
              :measure-id := "0")))))))

(deftest evaluate-measure-unused-failing-definition-test
  (testing "an unused definition failing on a parameter value doesn't fail the measure"
    (with-system-data
      [{:blaze.db/keys [node] :blaze.test/keys [fixed-clock fixed-rng-fn executor]
        ::ts/keys [local] :blaze/keys [value-set-expander]} config]
      [[[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "male"}]
        [:put {:fhir/type :fhir/Patient :id "1" :gender #fhir/code "female"}]
        [:put {:fhir/type :fhir/Patient :id "2" :gender #fhir/code "other"}]
        [:put {:fhir/type :fhir/Library :id "0" :url #fhir/uri "0"
               :content [(library-content library-unused-failing-definition)]}]]]

      (with-db [db node]
        (let [context {:clock fixed-clock :rng-fn fixed-rng-fn :db db
                       :blaze/base-url "" ::reitit/router router
                       :executor executor :terminology-service local :value-set-expander value-set-expander}
              measure {:fhir/type :fhir/Measure :id "0"
                       :library [#fhir/canonical "0"]
                       :group
                       [{:fhir/type :fhir.Measure/group
                         :population
                         [{:fhir/type :fhir.Measure.group/population
                           :code (population-concept "initial-population")
                           :criteria (cql-expression "InInitialPopulation")}]}]}
              params {:period [#system/date "2000" #system/date "2020"]
                      :report-type "population"
                      :parameters
                      (fu/parameters "Genders" [#fhir/string "male" #fhir/string "female"])}]

          (given (first-population @(measure/evaluate-measure context measure params))
            :count := #fhir/integer 2))))))

(comment
  (log/set-min-level! :debug)
  (evaluate "q69-encounter-during-study-period"))
