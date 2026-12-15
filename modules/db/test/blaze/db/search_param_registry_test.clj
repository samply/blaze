(ns blaze.db.search-param-registry-test
  (:require
   [blaze.anomaly :as ba]
   [blaze.db.impl.search-param.core :as sc]
   [blaze.db.search-param-registry :as sr]
   [blaze.db.search-param-registry-spec]
   [blaze.fhir-path :as fhir-path]
   [blaze.fhir.test-util :refer [structure-definition-repo]]
   [blaze.module.test-util :refer [given-failed-system with-system]]
   [blaze.test-util :as tu]
   [clojure.spec.alpha :as s]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [are deftest is testing]]
   [cognitect.anomalies :as anom]
   [integrant.core :as ig]
   [juxt.iota :refer [given]]
   [taoensso.timbre :as log]))

(st/instrument)
(log/set-min-level! :trace)

(test/use-fixtures :each tu/fixture)

(def ^:private config
  {:blaze.db/search-param-registry
   {:structure-definition-repo structure-definition-repo}})

(def config-extra
  (assoc-in
   config
   [:blaze.db/search-param-registry :extra-bundle-file]
   "../../.github/custom-search-parameters-test/custom-search-parameters.json"))

(deftest standard-expressions-round-trip-test
  (doseq [{{:keys [url expression]} :resource} (sr/read-standard-entries)
          :when expression
          :let [form (fhir-path/parse expression)]]
    (testing url
      (testing "unparse and parse"
        (is (= form (fhir-path/parse (fhir-path/unparse form)))))

      (testing "compile and form"
        (is (= form (fhir-path/form (fhir-path/compile form))))))))

(defn- config-with-extra-bundle [file]
  (assoc-in config [:blaze.db/search-param-registry :extra-bundle-file]
            (str "test-resources/" file)))

(deftest init-test
  (testing "nil config"
    (given-failed-system {:blaze.db/search-param-registry nil}
      :key := :blaze.db/search-param-registry
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `map?))

  (testing "missing config"
    (given-failed-system {:blaze.db/search-param-registry {}}
      :key := :blaze.db/search-param-registry
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `(fn ~'[%] (contains? ~'% :structure-definition-repo))
      [:cause-data ::s/problems 1] := nil))

  (testing "invalid structure-definition-repo"
    (given-failed-system (assoc-in config [:blaze.db/search-param-registry :structure-definition-repo] ::invalid)
      :key := :blaze.db/search-param-registry
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :via] := [:blaze.fhir/structure-definition-repo]
      [:cause-data ::s/problems 0 :val] := ::invalid))

  (testing "invalid extra-bundle-file"
    (given-failed-system (assoc-in config [:blaze.db/search-param-registry :extra-bundle-file] ::invalid)
      :key := :blaze.db/search-param-registry
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :via] := [::sr/extra-bundle-file]
      [:cause-data ::s/problems 0 :val] := ::invalid))

  (testing "not-found extra-bundle-file"
    (given-failed-system (assoc-in config [:blaze.db/search-param-registry :extra-bundle-file] "foo")
      :key := :blaze.db/search-param-registry
      :reason := ::ig/build-threw-exception))

  (testing "invalid search param"
    (with-redefs [sc/search-param (fn [_ _] (ba/incorrect))]
      (given-failed-system config
        :key := :blaze.db/search-param-registry
        :reason := ::ig/build-threw-exception)))

  (testing "search params with the same code on the same type"
    (given-failed-system (config-with-extra-bundle "search-parameters-same-code-same-type.json")
      :key := :blaze.db/search-param-registry
      :reason := ::ig/build-threw-exception
      [:cause-data ::anom/category] := ::anom/conflict
      [:cause-data ::anom/message] := "The search params `http://hl7.org/fhir/SearchParameter/clinical-date` and `url-151912` have the same code `date` on the type `Observation`."))

  (testing "a search param on Resource with the code of a search param on a type"
    (given-failed-system (config-with-extra-bundle "search-parameters-same-code-resource-base.json")
      :key := :blaze.db/search-param-registry
      :reason := ::ig/build-threw-exception
      [:cause-data ::anom/category] := ::anom/conflict
      [:cause-data ::anom/message] := "The search params `http://hl7.org/fhir/SearchParameter/ActivityDefinition-date` and `url-152237` have the same code `date` on the type `ActivityDefinition`."))

  (testing "a search param on a type with the code of a search param on Resource"
    (given-failed-system (config-with-extra-bundle "search-parameters-same-code-type-base.json")
      :key := :blaze.db/search-param-registry
      :reason := ::ig/build-threw-exception
      [:cause-data ::anom/category] := ::anom/conflict
      [:cause-data ::anom/message] := "The search params `url-104637` and `url-152331` have the same code `custom-104637` on the type `Observation`."))

  (testing "a search param with a code starting with an underscore"
    (given-failed-system (config-with-extra-bundle "search-parameters-underscore-code.json")
      :key := :blaze.db/search-param-registry
      :reason := ::ig/build-threw-exception
      [:cause-data ::anom/category] := ::anom/incorrect
      [:cause-data ::anom/message] := "The custom search param `url-104512` has the code `__issued` starting with an underscore, which is reserved for built-in search params."))

  (testing "a search param without URL"
    (testing "is rejected before its code starting with an underscore"
      (given-failed-system (config-with-extra-bundle "search-parameters-missing-url.json")
        :key := :blaze.db/search-param-registry
        :reason := ::ig/build-threw-exception
        [:cause-data ::anom/category] := ::anom/incorrect
        [:cause-data ::anom/message] := "Entry 1 of the custom search param bundle has no URL."))

    (testing "is also one with a blank URL"
      (given-failed-system (config-with-extra-bundle "search-parameters-blank-url.json")
        :key := :blaze.db/search-param-registry
        :reason := ::ig/build-threw-exception
        [:cause-data ::anom/category] := ::anom/incorrect
        [:cause-data ::anom/message] := "Entry 1 of the custom search param bundle has no URL.")))

  (testing "a search param without code is rejected"
    (given-failed-system (config-with-extra-bundle "search-parameters-missing-code.json")
      :key := :blaze.db/search-param-registry
      :reason := ::ig/build-threw-exception
      [:cause-data ::anom/category] := ::anom/incorrect
      [:cause-data ::anom/message] := "Entry 1 of the custom search param bundle has no code."))

  (testing "a search param with an empty expression is rejected"
    (given-failed-system (config-with-extra-bundle "search-parameters-empty-expression.json")
      :key := :blaze.db/search-param-registry
      :reason := ::ig/build-threw-exception
      [:cause-data ::anom/category] := ::anom/incorrect
      [:cause-data ::anom/message] := "Entry 1 of the custom search param bundle has no expression."))

  (testing "a search param with a URL, code or expression that isn't a string is rejected"
    (doseq [[field name] [["url" "URL"] ["code" "code"] ["expression" "expression"]]]
      (given-failed-system (config-with-extra-bundle (format "search-parameters-non-string-%s.json" field))
        :key := :blaze.db/search-param-registry
        :reason := ::ig/build-threw-exception
        [:cause-data ::anom/category] := ::anom/incorrect
        [:cause-data ::anom/message] := (format "Entry 1 of the custom search param bundle has no %s." name))))

  (testing "a search param with an invalid expression is rejected naming its URL"
    (given-failed-system (config-with-extra-bundle "search-parameters-invalid-expression.json")
      :key := :blaze.db/search-param-registry
      :reason := ::ig/build-threw-exception
      [:cause-data ::anom/category] := ::anom/incorrect
      [:cause-data ::anom/message] := "The search param `url-141729` can't be created: unknown function `foo` in expression `Observation.foo()`"))

  (testing "a search param with a repeated base"
    (with-system [{:blaze.db/keys [search-param-registry]} (config-with-extra-bundle "search-parameters-repeated-base.json")]
      (given (sr/get search-param-registry "issued" "Observation")
        :url := "url-120118")))

  (testing "a search param with the URL of another search param"
    (given-failed-system (config-with-extra-bundle "search-parameters-same-url.json")
      :key := :blaze.db/search-param-registry
      :reason := ::ig/build-threw-exception
      [:cause-data ::anom/category] := ::anom/conflict
      [:cause-data ::anom/message] := "The search param `http://hl7.org/fhir/SearchParameter/clinical-date` is defined twice."))

  (testing "entries without a SearchParameter are skipped with a warning"
    (tu/with-global-log-capture [operation-outcome "Skip entry 0 of the custom search param bundle, because it isn't a SearchParameter."]
      (tu/with-global-log-capture [missing-resource "Skip entry 1 of the custom search param bundle, because it isn't a SearchParameter."]
        (with-system [{:blaze.db/keys [search-param-registry]} (config-with-extra-bundle "search-parameters-other-entries.json")]
          (given (sr/get search-param-registry "issued" "Observation")
            :url := "url-113427")
          (given (deref operation-outcome 0 nil)
            :level := :warn)
          (given (deref missing-resource 0 nil)
            :level := :warn)))))

  (testing "with nil extra bundle file"
    (is (->> (ig/init (assoc-in
                       config
                       [:blaze.db/search-param-registry :extra-bundle-file]
                       nil))
             :blaze.db/search-param-registry
             (s/valid? :blaze.db/search-param-registry))))

  (testing "without extra bundle file"
    (is (->> (:blaze.db/search-param-registry (ig/init config))
             (s/valid? :blaze.db/search-param-registry))))

  (testing "with extra bundle file"
    (is (->> (:blaze.db/search-param-registry (ig/init config-extra))
             (s/valid? :blaze.db/search-param-registry)))))

(deftest single-value-types-test
  (let [single-value-paths '{(-> Observation :effective) #{"dateTime" "Period"}
                             (-> Observation :issued) #{"instant"}
                             (-> Observation :value) #{"Quantity" "SampledData"}
                             (-> Patient :birthDate) #{"date"}
                             (-> Location :address) #{"Address"}
                             (-> Location :name) #{"string"}}]
    (testing "types whose branches select one element with at most one value"
      (is (= #{"Observation" "Patient"}
             (sr/single-value-types
              single-value-paths
              '(union (-> Observation :effective) (-> Patient :birthDate)
                      (-> Encounter :location :period))))))

    (testing "branches filtering the same element"
      (is (= #{"Observation"}
             (sr/single-value-types
              single-value-paths
              '(union (as (-> Observation :value) fhir/Quantity)
                      (as (-> Observation :value) fhir/SampledData))))))

    (testing "branches selecting different elements of one type"
      (is (= #{} (sr/single-value-types
                  single-value-paths
                  '(union (-> Observation :effective) (-> Observation :issued))))))

    (testing "a branch without path"
      (is (= #{} (sr/single-value-types
                  single-value-paths
                  '(union (-> Observation :effective)
                          (-> Patient (fn/extension ["url-164231"])))))))

    (testing "element types with several values per element"
      (is (= #{"Location"}
             (sr/single-value-types
              single-value-paths
              '(-> Location :name)
              #{"Address" "HumanName"})))
      (is (= #{} (sr/single-value-types
                  single-value-paths
                  '(-> Location :address)
                  #{"Address" "HumanName"})))
      (is (= #{} (sr/single-value-types
                  single-value-paths
                  '(-> Observation :value)
                  #{"SampledData"}))))

    (testing "a branch on an abstract base type"
      (is (= #{} (sr/single-value-types
                  single-value-paths
                  '(union (-> Observation :effective)
                          (-> Resource :meta :lastUpdated))))))))

(deftest get-test
  (testing "default system"
    (with-system [{:blaze.db/keys [search-param-registry]} config]
      (testing "clinical-code"
        (given (sr/get search-param-registry "code" "Observation")
          :type := "token"
          :url := "http://hl7.org/fhir/SearchParameter/clinical-code"))

      (testing "not found"
        (is (nil? (sr/get search-param-registry "not-existing" "Observation"))))))

  (testing "with extra bundle file"
    (with-system [{:blaze.db/keys [search-param-registry]} config-extra]
      (testing "marital-status"
        (given (sr/get search-param-registry "marital-status" "Patient")
          :type := "token"
          :url := "https://blaze-server.org/fhir/SearchParameter/Patient-marital-status"
          :name := "PatientMaritalStatus"
          :code := "marital-status")))))

(deftest parse-test
  (with-system [{:blaze.db/keys [search-param-registry]} config]
    (testing "the code leaves out the modifier, which is nil if there is none"
      (are [type param code modifier]
           (given (sr/parse search-param-registry type param)
             count := 2
             [0 :code] := code
             [1] := modifier)
        "Observation" "code" "code" nil
        "Observation" "subject:Patient.gender" "subject:Patient.gender" nil
        "Observation" "subject:Patient.gender:in" "subject:Patient.gender" "in"
        "Observation" "subject:Patient.name:exact" "subject:Patient.name" "exact"
        "Encounter" "patient.gender:in" "patient.gender" "in"
        "Observation" "encounter:Encounter.subject:Patient.gender" "encounter:Encounter.subject:Patient.gender" nil
        "Observation" "encounter:Encounter.subject:Patient.name:exact" "encounter:Encounter.subject:Patient.name" "exact"
        "Encounter" "diagnosis:Condition.subject:Patient.family" "diagnosis:Condition.subject:Patient.family" nil
        "Encounter" "diagnosis:Condition.subject:Patient.gender:in" "diagnosis:Condition.subject:Patient.gender" "in"))))

(deftest get-by-url-test
  (testing "default system"
    (with-system [{:blaze.db/keys [search-param-registry]} config]
      (testing "clinical-code"
        (given (sr/get-by-url search-param-registry "http://hl7.org/fhir/SearchParameter/clinical-code")
          :type := "token"
          :url := "http://hl7.org/fhir/SearchParameter/clinical-code"))

      (testing "not found"
        (is (nil? (sr/get-by-url search-param-registry "not-existing"))))))

  (testing "with extra bundle file"
    (with-system [{:blaze.db/keys [search-param-registry]} config-extra]
      (testing "marital-status"
        (given (sr/get-by-url search-param-registry "https://blaze-server.org/fhir/SearchParameter/Patient-marital-status")
          :type := "token"
          :url := "https://blaze-server.org/fhir/SearchParameter/Patient-marital-status")))))

(deftest list-by-target-test
  (with-system [{:blaze.db/keys [search-param-registry]} config]
    (testing "Patient"
      (testing "every search param is of type reference"
        (is (every? (comp #{"reference"} :type)
                    (sr/list-by-target-type search-param-registry "Patient"))))

      (given (sr/list-by-target-type search-param-registry "Patient")
        count := 210
        [0 :base] := ["Account"]
        [0 :code] := "patient"
        [1 :base] := ["Account"]
        [1 :code] := "subject"
        [2 :base] := ["ActivityDefinition"]
        [2 :code] := "composed-of"))

    (testing "Encounter"
      (testing "every search param is of type reference"
        (is (every? (comp #{"reference"} :type)
                    (sr/list-by-target-type search-param-registry "Encounter"))))

      (given (sr/list-by-target-type search-param-registry "Encounter")
        count := 100
        [0 :base] := ["ActivityDefinition"]
        [0 :code] := "composed-of"))))

(deftest linked-compartments-test
  (with-system [{:blaze.db/keys [search-param-registry]} config]
    (testing "Condition subject"
      (given (sr/linked-compartments
              search-param-registry
              {:fhir/type :fhir/Condition :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/1"}})
        count := 1
        [0] := ["Patient" "1"]))

    (testing "Observation subject"
      (given (sr/linked-compartments
              search-param-registry
              {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/1"}})
        count := 1
        [0] := ["Patient" "1"])

      (testing "Group is no compartment"
        (is (empty? (sr/linked-compartments
                     search-param-registry
                     {:fhir/type :fhir/Observation :id "0"
                      :subject #fhir/Reference{:reference #fhir/string "Group/1"}})))))

    (testing "MedicationAdministration subject"
      (given (sr/linked-compartments
              search-param-registry
              {:fhir/type :fhir/MedicationAdministration :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/1"}})
        count := 1
        [0] := ["Patient" "1"]))

    (testing "MedicationAdministration subject and performer"
      (given (sr/linked-compartments
              search-param-registry
              {:fhir/type :fhir/MedicationAdministration :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/1"}
               :performer
               [{:fhir/type :fhir.MedicationAdministration/performer
                 :actor #fhir/Reference{:reference #fhir/string "Patient/2"}}]})
        count := 2
        [0] := ["Patient" "2"]
        [1] := ["Patient" "1"]))

    (testing "MedicationAdministration identical subject and performer"
      (given (sr/linked-compartments
              search-param-registry
              {:fhir/type :fhir/MedicationAdministration :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/1"}
               :performer
               [{:fhir/type :fhir.MedicationAdministration/performer
                 :actor #fhir/Reference{:reference #fhir/string "Patient/1"}}]})
        count := 1
        [0] := ["Patient" "1"]))

    (testing "a simple Patient has no compartments"
      (is (empty? (sr/linked-compartments
                   search-param-registry
                   {:fhir/type :fhir/Patient :id "0"}))))

    (testing "a simple Medication has no compartments"
      (is (empty? (sr/linked-compartments
                   search-param-registry
                   {:fhir/type :fhir/Medication :id "0"}))))

    (testing "with FHIRPath eval error"
      (with-redefs [fhir-path/eval
                    (fn [_ _ _]
                      {::anom/category ::anom/fault
                       ::anom/message "msg-121005"
                       ::x ::y})]
        (given (sr/linked-compartments
                search-param-registry
                {:fhir/type :fhir/Condition :id "0"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/1"}})
          ::anom/category := ::anom/fault
          ::anom/message := "msg-121005"
          ::x := ::y)))))

(deftest compartment-resources-test
  (testing "Patient"
    (with-system [{:blaze.db/keys [search-param-registry]} config]
      (testing "all resource types"
        (given (sr/compartment-resources search-param-registry "Patient")
          count := 66
          [0] := ["Account" ["subject"]]
          [1] := ["AdverseEvent" ["subject"]]
          [2] := ["AllergyIntolerance" ["patient" "recorder" "asserter"]]
          [3] := ["Appointment" ["actor"]]
          [65] := ["VisionPrescription" ["patient"]]))

      (testing "only Observation codes"
        (is (= (sr/compartment-resources search-param-registry "Patient" "Observation")
               ["subject" "performer"])))

      (testing "Device isn't in patient compartment"
        (is (empty? (sr/compartment-resources search-param-registry "Patient" "Device"))))

      (testing "all search params are reference search params"
        (doseq [[type codes] (sr/compartment-resources search-param-registry "Patient")
                code codes]
          (testing (str type "." code)
            (is (= "reference" (:type (sr/get search-param-registry code type))))))))))

(deftest value-set-param-code-test
  (with-system [{:blaze.db/keys [search-param-registry]} config]
    (testing "token search params with the in modifier"
      (are [type param code] (= code (sr/value-set-param-code search-param-registry type param))
        "Observation" "code:in" "code"
        "Patient" "gender:in" "gender"
        "Resource" "_tag:in" "_tag"
        "Observation" "_security:in" "_security"
        "Observation" "subject:Patient.gender:in" "subject:Patient.gender"
        "Encounter" "patient.gender:in" "patient.gender"))

    (testing "other search params"
      (are [type param] (nil? (sr/value-set-param-code search-param-registry type param))
        "Observation" "code"
        "Observation" "code:not"
        "Patient" "name:in"
        "Patient" "identifier:in"
        "Observation" "subject:in"
        "ValueSet" "url:in"
        "Observation" "subject:Patient.name:in"
        "Observation" "foo:in"
        "Patient" "_has:Observation:patient:code:in"))))
