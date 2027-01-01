(ns blaze.fhir.spec.resource-test
  (:require
   [blaze.fhir.parsing-context]
   [blaze.fhir.spec.resource :as res]
   [blaze.fhir.spec.resource-spec]
   [blaze.fhir.spec.type :as type]
   [blaze.fhir.spec.type.system :as system]
   [blaze.fhir.structure-definition-repo :as sdr]
   [blaze.fhir.test-util :refer [structure-definition-repo]]
   [blaze.test-util :as tu]
   [clojure.spec.test.alpha :as st]
   [clojure.string :as str]
   [clojure.test :as test :refer [deftest is testing]]
   [cognitect.anomalies :as anom]
   [integrant.core :as ig]
   [jsonista.core :as j]
   [juxt.iota :refer [given]])
  (:import
   [com.fasterxml.jackson.dataformat.cbor CBORFactory]
   [java.io ByteArrayInputStream IOException InputStream SequenceInputStream]))

(set! *warn-on-reflection* true)
(st/instrument)

(test/use-fixtures :each tu/fixture)

(def ^:private json-context
  (ig/init-key
   :blaze.fhir/parsing-context
   {:structure-definition-repo structure-definition-repo}))

(defn- parse-json
  ([source]
   (res/parse-json json-context source))
  ([type source]
   (res/parse-json json-context type source)))

(defmacro given-parse-json
  {:arglists '([data & body] [type data & body])}
  [type-or-data & more]
  (if (string? type-or-data)
    `(given (parse-json ~type-or-data (j/write-value-as-string ~(first more))) ~@(rest more))
    `(given (parse-json (j/write-value-as-string ~type-or-data)) ~@more)))

(def ^:private cbor-context
  (ig/init-key
   :blaze.fhir/parsing-context
   {:structure-definition-repo structure-definition-repo
    :fail-on-unknown-property false
    :include-summary-only true
    :mode :internal}))

(defn- parse-cbor
  ([type source]
   (parse-cbor type :complete source))
  ([type variant source]
   (res/parse-cbor cbor-context type variant source)))

(def ^:private cbor-factory
  (-> (CBORFactory/builder)
      (.build)))

(def ^:private cbor-object-mapper
  (j/object-mapper {:factory cbor-factory :encode-key-fn true}))

(defmacro given-parse-cbor
  {:arglists '[type data & body]}
  [type data & more]
  `(given (parse-cbor ~type (j/write-value-as-bytes ~data cbor-object-mapper)) ~@more))

(defmacro given-parse-cbor-summary
  {:arglists '[type data & body]}
  [type data & more]
  `(given (parse-cbor ~type :summary (j/write-value-as-bytes ~data cbor-object-mapper)) ~@more))

(defn- complex-type [type]
  (some #(when (= type (:type %)) %) (sdr/complex-types structure-definition-repo)))

(deftest create-type-handlers-test
  (testing "fails on a complex type element without a field in its Java class"
    (let [coding (update-in (complex-type "Coding") [:snapshot :element] conj
                            {:path "Coding.foo" :max "1" :type [{:code "string"}]})]
      (given (res/create-type-handlers [coding] {})
        ::anom/category := ::anom/fault
        ::anom/message := "The complex type `Coding` has no field `foo`.")))

  (testing "fails on an element with an unsupported type"
    (let [coding (update-in (complex-type "Coding") [:snapshot :element]
                            (partial mapv #(cond-> %
                                             (= "Coding.version" (:path %))
                                             (assoc :type [{:code "http://hl7.org/fhirpath/System.Boolean"}]))))]
      (given (res/create-type-handlers [coding] {})
        ::anom/category := ::anom/unsupported
        ::anom/message := "Unsupported type `boolean`."))))

(deftest parse-json-patient-test
  (testing "unknown property"
    (given-parse-json "Patient"
      {:unknown "foo"}
      ::anom/category := ::anom/incorrect
      ::anom/message := "Invalid JSON representation of a resource. Unknown property `unknown`."))

  (testing "duplicate property"
    (given (parse-json "Patient" "{\"gender\":\"male\",\"gender\":\"female\"}")
      ::anom/category := ::anom/incorrect
      ::anom/message := "Invalid JSON representation of a resource. Duplicate property `gender`."
      [:fhir/issues 0 :fhir.issues/expression] := "Patient"))

  (testing "wrong value type"
    (given-parse-json "Patient"
      {:id 0}
      ::anom/category := ::anom/incorrect
      ::anom/message := "Invalid JSON representation of a resource. Error on integer value 0. Expected type is `string`."))

  (testing "end of input"
    (given (parse-json "Patient" "{\"id\":")
      ::anom/message := "Invalid JSON representation of a resource. Unexpected end of input."
      [:fhir/issues 0 :fhir.issues/expression] := "Patient"))

  (testing "type autodiscovery"
    (given-parse-json
     {:resourceType "Patient"
      :id "id-122232"}
      :fhir/type := :fhir/Patient
      :id := "id-122232"))

  (testing "id"
    (given-parse-json "Patient"
      {:id "id-122232"}
      :id := "id-122232"))

  (testing "active"
    (given-parse-json "Patient"
      {:active true}
      :active := #fhir/boolean true))

  (testing "name"
    (testing "one name without array"
      (given-parse-json "Patient"
        {:name {:family "family-170804"}}
        :name := [#fhir/HumanName{:family #fhir/string "family-170804"}]))

    (testing "one name"
      (given-parse-json "Patient"
        {:name [{:family "family-170804"}]}
        :name := [#fhir/HumanName{:family #fhir/string "family-170804"}]))

    (testing "two names"
      (given-parse-json "Patient"
        {:name [{:family "family-170813"}
                {:family "family-170825"}]}
        :name := [#fhir/HumanName{:family #fhir/string "family-170813"}
                  #fhir/HumanName{:family #fhir/string "family-170825"}]))

    (testing "invalid primitive string"
      (given-parse-json "Patient"
        {:name "foo"}
        ::anom/category := ::anom/incorrect
        ::anom/message := "Invalid JSON representation of a resource. Error on value `foo`. Expected type is `HumanName`."
        [:fhir/issues 0 :fhir.issues/expression] := "Patient.name")

      (testing "in array"
        (given-parse-json "Patient"
          {:name ["foo"]}
          ::anom/category := ::anom/incorrect
          ::anom/message := "Invalid JSON representation of a resource. Error on value `foo`. Expected type is `HumanName`."
          [:fhir/issues 0 :fhir.issues/expression] := "Patient.name[0]")

        (testing "as second value"
          (given-parse-json "Patient"
            {:name [{:family "foo"} "bar"]}
            ::anom/category := ::anom/incorrect
            ::anom/message := "Invalid JSON representation of a resource. Error on value `bar`. Expected type is `HumanName`."
            [:fhir/issues 0 :fhir.issues/expression] := "Patient.name[1]")))))

  (testing "gender"
    (doseq [gender ["male" "female" "other" "unknown"]]
      (given-parse-json "Patient"
        {:gender gender}
        :gender := (type/code gender)))

    (testing "extended properties after value"
      (testing "id"
        (given-parse-json "Patient"
          {:gender "female" :_gender {:id "id-124022"}}
          :gender := #fhir/code{:id "id-124022" :value "female"})

        (testing "invalid"
          (given-parse-json "Patient"
            {:gender "female" :_gender {:id 0}}
            ::anom/category := ::anom/incorrect
            ::anom/message := "Invalid JSON representation of a resource. Error on integer value 0. Expected type is `string`."
            [:fhir/issues 0 :fhir.issues/expression] := "Patient.gender.id")))

      (testing "extension"
        (testing "one extension without array"
          (given-parse-json "Patient"
            {:gender "female"
             :_gender {:extension {:url "url-102118" :valueString "value-102132"}}}
            :gender := #fhir/code
                        {:extension
                         [#fhir/Extension
                           {:url "url-102118"
                            :value #fhir/string "value-102132"}]
                         :value "female"}))

        (testing "one extension"
          (given-parse-json "Patient"
            {:gender "female"
             :_gender {:extension [{:url "url-102118" :valueString "value-102132"}]}}
            :gender := #fhir/code
                        {:extension
                         [#fhir/Extension
                           {:url "url-102118"
                            :value #fhir/string "value-102132"}]
                         :value "female"}))

        (testing "two extensions"
          (given-parse-json "Patient"
            {:gender "female"
             :_gender {:extension
                       [{:url "url-102118" :valueString "value-102132"}
                        {:url "url-110205" :valueString "value-110211"}]}}
            :gender := #fhir/code
                        {:extension
                         [#fhir/Extension
                           {:url "url-102118"
                            :value #fhir/string "value-102132"}
                          #fhir/Extension
                           {:url "url-110205"
                            :value #fhir/string "value-110211"}]
                         :value "female"}))

        (testing "unknown property"
          (given-parse-json "Patient"
            {:gender "female" :_gender {:prop-161857 "foo"}}
            ::anom/category := ::anom/incorrect
            ::anom/message := "Invalid JSON representation of a resource. Unknown property `prop-161857`."
            [:fhir/issues 0 :fhir.issues/expression] := "Patient.gender"))

        (testing "parsing error"
          (given (parse-json "Patient" "{\"gender\":\"female\",\"_gender\":{0}}")
            ::anom/category := ::anom/incorrect
            ::anom/message := "Invalid JSON representation of a resource. JSON parsing error."
            [:fhir/issues 0 :fhir.issues/expression] := "Patient.gender"))))

    (testing "extended properties before value"
      (testing "id"
        (given-parse-json "Patient"
          {:_gender {:id "id-124240"} :gender "other"}
          :gender := #fhir/code{:id "id-124240" :value "other"})

        (testing "invalid"
          (given-parse-json "Patient"
            {:_gender {:id 0} :gender "female"}
            ::anom/category := ::anom/incorrect
            ::anom/message := "Invalid JSON representation of a resource. Error on integer value 0. Expected type is `string`."
            [:fhir/issues 0 :fhir.issues/expression] := "Patient.gender.id")))

      (testing "unknown property"
        (given-parse-json "Patient"
          {:_gender {:prop-161857 "foo"} :gender "female"}
          ::anom/category := ::anom/incorrect
          ::anom/message := "Invalid JSON representation of a resource. Unknown property `prop-161857`."
          [:fhir/issues 0 :fhir.issues/expression] := "Patient.gender")))

    (testing "extended properties without value"
      (testing "id"
        (given-parse-json "Patient"
          {:_gender {:id "id-124240"}}
          :gender := #fhir/code{:id "id-124240"})

        (testing "invalid"
          (given-parse-json "Patient"
            {:_gender {:id 0}}
            ::anom/category := ::anom/incorrect
            ::anom/message := "Invalid JSON representation of a resource. Error on integer value 0. Expected type is `string`."
            [:fhir/issues 0 :fhir.issues/expression] := "Patient.gender.id")))

      (testing "unknown property"
        (given-parse-json "Patient"
          {:_gender {:prop-161857 "foo"}}
          ::anom/category := ::anom/incorrect
          ::anom/message := "Invalid JSON representation of a resource. Unknown property `prop-161857`."
          [:fhir/issues 0 :fhir.issues/expression] := "Patient.gender"))

      (testing "invalid"
        (given-parse-json "Patient"
          {:_gender 0}
          ::anom/category := ::anom/incorrect
          ::anom/message := "Invalid JSON representation of a resource. Error on integer value 0. Expected type is `primitive extension map`."
          [:fhir/issues 0 :fhir.issues/expression] := "Patient.gender"))))

  (testing "birthDate"
    (given-parse-json "Patient"
      {:birthDate "2025"}
      :birthDate := #fhir/date #system/date "2025")

    (testing "invalid date"
      (given-parse-json "Patient"
        {:birthDate "2025-13"}
        ::anom/category := ::anom/incorrect
        ::anom/message := "Invalid JSON representation of a resource. Error on value `2025-13`. Expected type is `date`. Invalid value for MonthOfYear (valid values 1 - 12): 13"
        [:fhir/issues 0 :fhir.issues/expression] := "Patient.birthDate")

      (given (parse-json "Patient" "{\"birthDate\": 9223372036854775808}")
        ::anom/category := ::anom/incorrect
        ::anom/message := "Invalid JSON representation of a resource. Numeric value (9223372036854775808) out of range of long (-9223372036854775808 - 9223372036854775807)"
        [:fhir/issues 0 :fhir.issues/expression] := "Patient.birthDate"))

    (testing "empty extended properties without value are invalid"
      (doseq [extended-value [{} {:extension []}]]
        (given-parse-json "Patient"
          {:_birthDate extended-value}
          ::anom/category := ::anom/incorrect
          ::anom/message := "Invalid JSON representation of a resource. Error on value null. Expected type is `date`."
          [:fhir/issues 0 :fhir.issues/expression] := "Patient.birthDate")))

    (testing "empty extended properties with value are valid"
      (doseq [data [{:_birthDate {}
                     :birthDate "2025"}
                    {:birthDate "2025"
                     :_birthDate {}}]]
        (given-parse-json "Patient"
          data
          :fhir/type := :fhir/Patient
          :birthDate := #fhir/date #system/date "2025")))

    (testing "internal mode drops empty extended properties without value"
      (doseq [extended-value [{} {:extension []}]]
        (given-parse-cbor "Patient"
          {:_birthDate extended-value}
          :fhir/type := :fhir/Patient
          :birthDate := nil))))

  (testing "deceasedBoolean"
    (doseq [value [true false]]
      (given-parse-json "Patient"
        {:deceasedBoolean value}
        :deceased := (type/boolean value))))

  (testing "deceasedDateTime"
    (given-parse-json "Patient"
      {:deceasedDateTime "2025"}
      :deceased := #fhir/dateTime #system/date-time "2025"))

  (testing "multipleBirthBoolean"
    (given-parse-json "Patient"
      {:multipleBirthBoolean false}
      :multipleBirth := #fhir/boolean false)

    (testing "extended properties after value"
      (given-parse-json "Patient"
        {:multipleBirthBoolean false
         :_multipleBirthBoolean {:id "id-172212"}}
        :multipleBirth := #fhir/boolean{:id "id-172212" :value false})))

  (testing "multipleBirthInteger"
    (doseq [value [Integer/MIN_VALUE -1 0 1 Integer/MAX_VALUE]]
      (given-parse-json "Patient"
        {:multipleBirthInteger value}
        :multipleBirth := (type/integer value)))

    (testing "too large"
      (given-parse-json "Patient"
        {:multipleBirthInteger (inc Integer/MAX_VALUE)}
        ::anom/message := "Invalid JSON representation of a resource. Invalid integer value `2147483648`."
        [:fhir/issues 0 :fhir.issues/expression] := "Patient.multipleBirth")

      (given (parse-json "Patient" "{\"multipleBirthInteger\": 9223372036854775808}")
        ::anom/message := "Invalid JSON representation of a resource. Numeric value (9223372036854775808) out of range of long (-9223372036854775808 - 9223372036854775807)"
        [:fhir/issues 0 :fhir.issues/expression] := "Patient.multipleBirth")))

  (testing "contact"
    (given-parse-json "Patient"
      {:contact
       [{:gender "female"}]}
      [:contact count] := 1
      [:contact 0 :gender] := #fhir/code "female")))

(deftest parse-json-type-handlers-test
  (testing "type-handlers are linked to the type-handlers created together"
    (let [context (assoc json-context
                         :HumanName (:HumanName cbor-context)
                         :CodeableConcept (:CodeableConcept cbor-context))]

      (testing "replacing a complex type handler doesn't affect other handlers"
        (doseq [data [{:name [{:family "family-121314" :unknown "foo"}]}
                      {:maritalStatus {:text "text-121344" :unknown "foo"}}]]
          (given (res/parse-json context "Patient" (j/write-value-as-string data))
            ::anom/category := ::anom/incorrect
            ::anom/message := "Invalid JSON representation of a resource. Unknown property `unknown`."))))))

(deftest parse-json-observation-test
  (testing "unknown property"
    (given-parse-json "Observation"
      {:valueUnknown 0}
      ::anom/category := ::anom/incorrect
      ::anom/message := "Invalid JSON representation of a resource. Unknown property `valueUnknown`."
      [:fhir/issues 0 :fhir.issues/expression] := "Observation")))

(deftest parse-json-bundle-test
  (given-parse-json "Bundle"
    {:type "collection"
     :entry
     [{:resource
       {:resourceType "Patient"
        :gender "female"}}]}
    ::anom/message := nil
    :fhir/type := :fhir/Bundle
    :type := #fhir/code "collection"
    [:entry count] := 1
    [:entry 0 :fhir/type] := :fhir.Bundle/entry
    [:entry 0 :resource :fhir/type] := :fhir/Patient
    [:entry 0 :resource :gender] := #fhir/code "female"))

(deftest parse-json-resource-type-resource-test
  (testing "the abstract type Resource isn't supported"
    (testing "at top-level"
      (given-parse-json
       {:resourceType "Resource"}
        ::anom/category := ::anom/unsupported
        ::anom/message := "Invalid JSON representation of a resource. Unsupported type `Resource`."))

    (testing "in a Bundle entry"
      (given-parse-json "Bundle"
        {:type "collection"
         :entry [{:resource {:resourceType "Resource"}}]}
        ::anom/category := ::anom/unsupported
        ::anom/message := "Invalid JSON representation of a resource. Unsupported type `Resource`."))))

(defn- bundle-with-entry-resource [resource-json]
  (str "{\"type\":\"collection\",\"entry\":[{\"resource\":" resource-json "}]}"))

(deftest parse-json-resource-handler-test
  (testing "resourceType as first property"
    (testing "at top-level"
      (given (parse-json "{\"resourceType\":\"Patient\",\"gender\":\"female\"}")
        :fhir/type := :fhir/Patient
        :gender := #fhir/code "female"))

    (testing "in a Bundle entry"
      (given (parse-json "Bundle" (bundle-with-entry-resource "{\"resourceType\":\"Patient\",\"gender\":\"female\"}"))
        [:entry 0 :resource :fhir/type] := :fhir/Patient
        [:entry 0 :resource :gender] := #fhir/code "female")))

  (testing "resourceType after other properties"
    (testing "at top-level"
      (given (parse-json "{\"gender\":\"female\",\"name\":[{\"family\":\"family-163826\"}],\"resourceType\":\"Patient\",\"active\":true}")
        :fhir/type := :fhir/Patient
        :gender := #fhir/code "female"
        :name := [#fhir/HumanName{:family #fhir/string "family-163826"}]
        :active := #fhir/boolean true))

    (testing "in a Bundle entry"
      (given (parse-json "Bundle" (bundle-with-entry-resource "{\"gender\":\"female\",\"name\":[{\"family\":\"family-163826\"}],\"resourceType\":\"Patient\",\"active\":true}"))
        [:entry 0 :resource :fhir/type] := :fhir/Patient
        [:entry 0 :resource :gender] := #fhir/code "female"
        [:entry 0 :resource :name] := [#fhir/HumanName{:family #fhir/string "family-163826"}]
        [:entry 0 :resource :active] := #fhir/boolean true))

    (testing "with unknown property"
      (given (parse-json "Bundle" (bundle-with-entry-resource "{\"unknown\":{\"a\":1},\"resourceType\":\"Patient\"}"))
        ::anom/category := ::anom/incorrect
        ::anom/message := "Invalid JSON representation of a resource. Unknown property `unknown`."
        [:fhir/issues 0 :fhir.issues/expression] := "Bundle.entry[0].resource")))

  (testing "keeps the precision of decimal values"
    (doseq [resource ["{\"resourceType\":\"Observation\",\"valueQuantity\":{\"value\":1.10}}"
                      "{\"valueQuantity\":{\"value\":1.10},\"resourceType\":\"Observation\"}"]]
      (given (parse-json "Bundle" (bundle-with-entry-resource resource))
        [:entry 0 :resource :value :value :value str] := "1.10")))

  (testing "duplicate property"
    (doseq [resource ["{\"resourceType\":\"Patient\",\"gender\":\"male\",\"gender\":\"female\"}"
                      "{\"gender\":\"male\",\"gender\":\"female\",\"resourceType\":\"Patient\"}"
                      "{\"gender\":\"male\",\"resourceType\":\"Patient\",\"gender\":\"female\"}"]]
      (given (parse-json "Bundle" (bundle-with-entry-resource resource))
        ::anom/category := ::anom/incorrect
        ::anom/message := "Invalid JSON representation of a resource. Duplicate property `gender`."
        [:fhir/issues 0 :fhir.issues/expression] := "Bundle.entry[0].resource")))

  (testing "different second resourceType"
    (given (parse-json "Bundle" (bundle-with-entry-resource "{\"resourceType\":\"Patient\",\"resourceType\":\"Observation\"}"))
      ::anom/category := ::anom/incorrect
      ::anom/message := "Invalid JSON representation of a resource. Incorrect resource type `Observation`. Expected type is `Patient`."
      [:fhir/issues 0 :fhir.issues/expression] := "Bundle.entry[0].resource"))

  (testing "missing resourceType"
    (doseq [resource ["{}" "{\"gender\":\"female\"}" "{\"name\":[{\"family\":\"family-163826\"}]}"]]
      (given (parse-json "Bundle" (bundle-with-entry-resource resource))
        ::anom/category := ::anom/incorrect
        ::anom/message := "Invalid JSON representation of a resource. Missing property `resourceType`."
        [:fhir/issues 0 :fhir.issues/expression] := "Bundle.entry[0].resource")))

  (testing "resourceType isn't a string"
    (doseq [[resource value] [["{\"resourceType\":1}" "integer value 1"]
                              ["{\"resourceType\":{\"a\":1}}" "object start"]
                              ["{\"gender\":\"female\",\"resourceType\":1}" "integer value 1"]]]
      (given (parse-json "Bundle" (bundle-with-entry-resource resource))
        ::anom/category := ::anom/incorrect
        ::anom/message := (format "Invalid JSON representation of a resource. Error on %s. Expected type is `string`." value)
        [:fhir/issues 0 :fhir.issues/expression] := "Bundle.entry[0].resource.resourceType")))

  (testing "second resourceType isn't a string"
    (doseq [[resource value] [["{\"resourceType\":\"Patient\",\"resourceType\":1}" "integer value 1"]
                              ["{\"resourceType\":\"Patient\",\"resourceType\":null}" "value null"]
                              ["{\"resourceType\":\"Patient\",\"resourceType\":{}}" "object start"]
                              ["{\"gender\":\"female\",\"resourceType\":\"Patient\",\"resourceType\":1}" "integer value 1"]]]
      (given (parse-json "Bundle" (bundle-with-entry-resource resource))
        ::anom/category := ::anom/incorrect
        ::anom/message := (format "Invalid JSON representation of a resource. Error on %s. Expected type is `string`." value)
        [:fhir/issues 0 :fhir.issues/expression] := "Bundle.entry[0].resource.resourceType")))

  (testing "unsupported resourceType"
    (doseq [resource ["{\"resourceType\":\"Foo\"}" "{\"gender\":\"female\",\"resourceType\":\"Foo\"}"]]
      (given (parse-json "Bundle" (bundle-with-entry-resource resource))
        ::anom/category := ::anom/unsupported
        ::anom/message := "Invalid JSON representation of a resource. Unsupported type `Foo`.")))

  (testing "non-resource types aren't supported"
    (doseq [[type json] [["HumanName" "{\"resourceType\":\"HumanName\",\"family\":\"x\"}"]
                         ["HumanName" "{\"family\":\"x\",\"resourceType\":\"HumanName\"}"]
                         ["Bundle.entry" "{\"resourceType\":\"Bundle.entry\",\"fullUrl\":\"x\"}"]
                         ["Bundle.entry" "{\"fullUrl\":\"x\",\"resourceType\":\"Bundle.entry\"}"]]]
      (testing "at top-level"
        (given (parse-json json)
          ::anom/category := ::anom/unsupported
          ::anom/message := (format "Invalid JSON representation of a resource. Unsupported type `%s`." type)))

      (testing "in a Bundle entry"
        (given (parse-json "Bundle" (bundle-with-entry-resource json))
          ::anom/category := ::anom/unsupported
          ::anom/message := (format "Invalid JSON representation of a resource. Unsupported type `%s`." type)))))

  (testing "nested resource before the resourceType"
    (doseq [contained ["{\"resourceType\":\"Patient\",\"gender\":\"female\"}"
                       "{\"gender\":\"female\",\"resourceType\":\"Patient\"}"]
            :let [observation (format "{\"contained\":[%s],\"status\":\"final\",\"resourceType\":\"Observation\",\"id\":\"0\"}" contained)]]
      (testing "at top-level"
        (given (parse-json observation)
          :fhir/type := :fhir/Observation
          :id := "0"
          :status := #fhir/code "final"
          [:contained 0 :fhir/type] := :fhir/Patient
          [:contained 0 :gender] := #fhir/code "female"))

      (testing "in a Bundle entry"
        (given (parse-json "Bundle" (bundle-with-entry-resource observation))
          [:entry 0 :resource :fhir/type] := :fhir/Observation
          [:entry 0 :resource :id] := "0"
          [:entry 0 :resource :status] := #fhir/code "final"
          [:entry 0 :resource :contained 0 :fhir/type] := :fhir/Patient
          [:entry 0 :resource :contained 0 :gender] := #fhir/code "female"))))

  (testing "end of input"
    (doseq [json ["{\"type\":\"collection\",\"entry\":[{\"resource\":{\"resourceType\":\"Patient\",\"gender\":"
                  "{\"type\":\"collection\",\"entry\":[{\"resource\":{\"name\":[{\"family\":"]]
      (given (parse-json "Bundle" json)
        ::anom/category := ::anom/incorrect
        ::anom/message := "Invalid JSON representation of a resource. Unexpected end of input."
        [:fhir/issues 0 :fhir.issues/expression] := "Bundle.entry[0].resource")))

  (testing "parsing error"
    (doseq [json ["{\"type\":\"collection\",\"entry\":[{\"resource\":{\"resourceType\":\"Patient\",\"gender\":0e]}}]}"
                  "{\"type\":\"collection\",\"entry\":[{\"resource\":{\"name\":[{\"family\":0e]}]}}]}"]]
      (given (parse-json "Bundle" json)
        ::anom/category := ::anom/incorrect
        ::anom/message := "Invalid JSON representation of a resource. JSON parsing error."
        [:fhir/issues 0 :fhir.issues/expression] := "Bundle.entry[0].resource")))

  (testing "errors before the resourceType at top-level have no expression"
    (doseq [[json msg] [["{}" "Missing property `resourceType`."]
                        ["{\"gender\":\"female\"}" "Missing property `resourceType`."]
                        ["{\"gender\":" "Unexpected end of input."]
                        ["{\"gender\":\"a" "Unexpected end of input while reading a string value."]
                        ["{\"name\":[{\"family\":0e]}]}" "JSON parsing error."]]]
      (given (parse-json json)
        ::anom/category := ::anom/incorrect
        ::anom/message := (str "Invalid JSON representation of a resource. " msg)
        [:fhir/issues 0 :fhir.issues/diagnostics] := msg
        [:fhir/issues 0 :fhir.issues/expression] := nil)))

  (testing "CBOR"
    (doseq [resource [{:resourceType "Observation" :valueQuantity {:value 1.10M}}
                      {:valueQuantity {:value 1.10M} :resourceType "Observation"}]]
      (given-parse-cbor "Bundle"
        {:type "collection" :entry [{:resource resource}]}
        [:entry 0 :resource :fhir/type] := :fhir/Observation
        [:entry 0 :resource :value :value :value str] := "1.10"))

    (testing "float values are independent of property order"
      (doseq [resource [{:resourceType "Observation" :valueQuantity {:value (float 1.1)}}
                        {:valueQuantity {:value (float 1.1)} :resourceType "Observation"}]]
        (given-parse-cbor "Bundle"
          {:type "collection" :entry [{:resource resource}]}
          [:entry 0 :resource :value :value :value str] := "1.1")))

    (testing "summary types aren't supported"
      (given-parse-cbor "Bundle"
        {:type "collection" :entry [{:resource {:resourceType "summary/Patient"}}]}
        ::anom/category := ::anom/unsupported
        ::anom/message := "Invalid JSON representation of a resource. Unsupported type `summary/Patient`."))))

(deftest parse-cbor-summary-resource-handler-test
  (testing "nested resources are parsed as summary"
    (testing "Bundle.entry.resource"
      (given-parse-cbor-summary "Bundle"
        {:resourceType "Bundle"
         :type "collection"
         :entry [{:resource {:resourceType "Patient"
                             :id "0"
                             :text {:status "generated"}
                             :gender "female"}}]}
        :fhir/type := :fhir/Bundle
        [:meta :tag 0 :code] := #fhir/code "SUBSETTED"
        [:entry 0 :resource :fhir/type] := :fhir/Patient
        [:entry 0 :resource :id] := "0"
        [:entry 0 :resource :meta :tag 0 :code] := #fhir/code "SUBSETTED"
        [:entry 0 :resource :gender] := #fhir/code "female"
        [:entry 0 :resource :text] := nil))

    (testing "Parameters.parameter.resource"
      (given-parse-cbor-summary "Parameters"
        {:resourceType "Parameters"
         :parameter [{:name "patient"
                      :resource {:resourceType "Patient"
                                 :id "0"
                                 :text {:status "generated"}}}]}
        :fhir/type := :fhir/Parameters
        [:parameter 0 :resource :fhir/type] := :fhir/Patient
        [:parameter 0 :resource :id] := "0"
        [:parameter 0 :resource :text] := nil)))

  (testing "summary types aren't supported"
    (given-parse-cbor-summary "Bundle"
      {:type "collection" :entry [{:resource {:resourceType "summary/Patient"}}]}
      ::anom/category := ::anom/unsupported
      ::anom/message := "Invalid JSON representation of a resource. Unsupported type `summary/Patient`.")))

(def ^:private lenient-json-context
  (ig/init-key
   :blaze.fhir/parsing-context
   {:structure-definition-repo structure-definition-repo
    :fail-on-unknown-property false}))

(def ^:private limit-exceeded-msg
  "Limit on nesting depth, property name length or number length exceeded.")

(defn- digits [n]
  (str/join (repeat n "1")))

(defn- bytes-of
  "Returns a byte array of `parts` which are either strings, encoded as UTF-8, or
  single unsigned bytes."
  [& parts]
  (byte-array (mapcat #(if (string? %) (.getBytes ^String % "UTF-8") [(unchecked-byte %)]) parts)))

(defmacro given-parse-error
  "Asserts that `result` is an anomaly with a single issue with `msg` at
  `expression`."
  [result msg expression]
  `(given ~result
     ::anom/category := ::anom/incorrect
     ::anom/message := (str "Invalid JSON representation of a resource. " ~msg)
     [:fhir/issues count] := 1
     [:fhir/issues 0 :fhir.issues/code] := "invariant"
     [:fhir/issues 0 :fhir.issues/diagnostics] := ~msg
     [:fhir/issues 0 :fhir.issues/expression] := ~expression))

(deftest parse-json-malformed-string-test
  (doseq [[name value msg]
          [["unescaped control character" ["\"a" 1 "\""]
            "Illegal unquoted character ((CTRL-CHAR, code 1)): has to be escaped using backslash to be included in string value"]
           ["invalid UTF-8" ["\"a" 0xff "\""]
            "Invalid UTF-8 start byte 0xff"]
           ["unknown escape sequence" ["\"\\x\""]
            "Unrecognized character escape 'x' (code 120)"]
           ["unknown escape sequence with a line separator" ["\"\\\u2028\""]
            "Unrecognized character escape '\u2028' (code 8232 / 0x2028)"]
           ["invalid Unicode escape sequence" ["\"\\u00z0\""]
            "Unexpected character ('z' (code 122)): expected a hex-digit for character escape sequence"]]]
    (testing name
      (testing "in a primitive property"
        (given-parse-error (parse-json "Patient" (apply bytes-of (concat ["{\"gender\":"] value ["}"])))
          msg "Patient.gender"))

      (testing "in an array"
        (given-parse-error (parse-json "Patient" (apply bytes-of (concat ["{\"name\":[{\"given\":["] value ["]}]}"])))
          msg "Patient.name[0].given"))

      (testing "in the id"
        (given-parse-error (parse-json "Patient" (apply bytes-of (concat ["{\"id\":"] value ["}"])))
          msg "Patient.id"))

      (testing "in a property not expecting a string"
        (given-parse-error (parse-json "Patient" (apply bytes-of (concat ["{\"active\":"] value ["}"])))
          msg "Patient.active"))

      (testing "in the resourceType"
        (given-parse-error (parse-json (apply bytes-of (concat ["{\"resourceType\":"] value ["}"])))
          msg "resourceType"))

      (testing "before the resourceType"
        (given-parse-error (parse-json (apply bytes-of (concat ["{\"gender\":"] value [",\"resourceType\":\"Patient\"}"])))
          msg nil))

      (testing "in an unknown property that is skipped"
        (given-parse-error (res/parse-json lenient-json-context "Patient" (apply bytes-of (concat ["{\"foo\":{\"bar\":"] value ["}}"])))
          msg "Patient"))))

  (testing "in a property name"
    (doseq [[name msg] [[["a" 1] "Illegal unquoted character ((CTRL-CHAR, code 1)): has to be escaped using backslash to be included in name"]
                        [["\\x"] "Unrecognized character escape 'x' (code 120)"]]]
      (given-parse-error (parse-json "Patient" (apply bytes-of (concat ["{\""] name ["\":1}"])))
        msg "Patient")))

  (testing "end of input inside of an escape sequence"
    (doseq [escape-sequence ["\\" "\\u00"]]
      (testing "in a value"
        (given-parse-error (parse-json "Patient" (str "{\"gender\":\"a" escape-sequence))
          "Unexpected end of input in an escape sequence." "Patient.gender"))

      (testing "in a property name"
        (given-parse-error (parse-json "Patient" (str "{\"gend" escape-sequence))
          "Unexpected end of input in an escape sequence." "Patient"))))

  (testing "other errors don't expose internals of the parser"
    (doseq [value ["foo" "[1}" "/" "+1"]]
      (given-parse-error (res/parse-json lenient-json-context "Patient" (format "{\"foo\":%s}" value))
        "JSON parsing error." "Patient"))))

(deftest parse-json-malformed-number-test
  (doseq [[value msg] [["1e10000000000" "Invalid decimal value `1e10000000000`."]
                       ["1.1e10000000000" "Invalid decimal value `1.1e10000000000`."]]]
    (testing "in a decimal property"
      (given-parse-error (parse-json "Quantity" (format "{\"value\":%s}" value))
        msg "Quantity.value"))

    (testing "in a decimal property with cardinality many"
      (doseq [json-value [value (format "[%s]" value) (format "[1,%s]" value)]]
        (given-parse-error (parse-json "MolecularSequence" (format "{\"quality\":{\"roc\":{\"precision\":%s}}}" json-value))
          msg "MolecularSequence.quality[0].roc.precision")))

    (testing "in a property not expecting a number"
      (given-parse-error (parse-json "Patient" (format "{\"gender\":%s}" value))
        msg "Patient.gender"))

    (testing "before the resourceType"
      (given-parse-error (parse-json (format "{\"valueQuantity\":{\"value\":%s},\"resourceType\":\"Observation\"}" value))
        msg nil))))

(deftest parse-json-limit-exceeded-test
  (testing "nesting depth"
    (given-parse-error (parse-json (str "{\"foo\":" (str/join (repeat 1001 "["))))
      limit-exceeded-msg nil)

    (testing "in an unknown property that is skipped"
      (given-parse-error (res/parse-json lenient-json-context "Patient" (str "{\"foo\":" (str/join (repeat 1001 "["))))
        limit-exceeded-msg "Patient")))

  (testing "number length"
    (doseq [value [(digits 1001) (str "1." (digits 1000))]]
      (given-parse-error (parse-json "Quantity" (format "{\"value\":%s}" value))
        limit-exceeded-msg "Quantity")

      (testing "before the resourceType"
        (given-parse-error (parse-json (format "{\"valueQuantity\":{\"value\":%s},\"resourceType\":\"Observation\"}" value))
          limit-exceeded-msg nil))))

  (testing "property name length"
    (given-parse-error (parse-json "Patient" (format "{\"%s\":1}" (digits 50001)))
      limit-exceeded-msg "Patient")))

(defn- utf-32-with-invalid-char
  "Returns `start-of-json` followed by a string value that contains a character
  above the Unicode range, encoded as UTF-32.

  The string value is longer than the read buffer of the parser, so that the
  invalid character is found while reading the value and not already before."
  [start-of-json]
  (byte-array
   (concat (.getBytes (str start-of-json "\"" (digits 10000)) "UTF-32BE")
           (bytes-of 0x7f 0x7f 0x7f 0x7f))))

(deftest parse-json-invalid-encoding-test
  (doseq [source [;; EOF inside of the first character
                  (bytes-of 0 0 0xfe 0xff 0 0)
                  ;; EOF inside of the second character
                  (bytes-of 0 0 0 0x7b 0 0)
                  ;; character above the Unicode range
                  (bytes-of 0 0 0 0x7b 0x7f 0x7f 0x7f 0x7f)
                  ;; unsupported byte order
                  (bytes-of 0 0 0xff 0xfe 0 0)]]
    (testing "with type"
      (given-parse-error (parse-json "Patient" source)
        "Invalid character encoding." "Patient")

      (given-parse-error (parse-json "Patient" (ByteArrayInputStream. source))
        "Invalid character encoding." "Patient"))

    (testing "without type"
      (given-parse-error (parse-json source)
        "Invalid character encoding." nil)))

  (testing "inside of a string value"
    (testing "in a primitive property"
      (given-parse-error (parse-json "Patient" (utf-32-with-invalid-char "{\"gender\":"))
        "Invalid character encoding." "Patient.gender"))

    (testing "in an array"
      (given-parse-error (parse-json "Patient" (utf-32-with-invalid-char "{\"name\":[{\"given\":["))
        "Invalid character encoding." "Patient.name[0].given"))

    (testing "in a property not expecting a string"
      (given-parse-error (parse-json "Patient" (utf-32-with-invalid-char "{\"active\":"))
        "Invalid character encoding." "Patient.active"))

    (testing "in the resourceType"
      (given-parse-error (parse-json (utf-32-with-invalid-char "{\"resourceType\":"))
        "Invalid character encoding." "resourceType"))

    (testing "before the resourceType"
      (given-parse-error (parse-json (utf-32-with-invalid-char "{\"gender\":"))
        "Invalid character encoding." nil))

    (testing "in an unknown property that is skipped"
      (given-parse-error (res/parse-json lenient-json-context "Patient" (utf-32-with-invalid-char "{\"foo\":{\"bar\":"))
        "Invalid character encoding." "Patient"))))

(defn- failing-input-stream
  "Returns an input stream that fails after `source` is read."
  [source]
  (SequenceInputStream.
   (ByteArrayInputStream. (bytes-of source))
   (proxy [InputStream] []
     (read
       ([] (throw (IOException. "msg-131540")))
       ([_ _ _] (throw (IOException. "msg-131540")))))))

(deftest parse-json-source-error-test
  (testing "errors reading from the source aren't reported as malformed input"
    (doseq [source ["" "{\"gender\":" "{\"gender\":\"a"]]
      (is (thrown-with-msg? IOException #"msg-131540"
                            (parse-json "Patient" (failing-input-stream source)))))))

(deftest parse-cbor-malformed-test
  (testing "end of input after the property name"
    (given-parse-error (parse-cbor "Quantity" (bytes-of 0xbf 0x65 "value"))
      "Unexpected end of input." "Quantity")

    (given-parse-error (parse-cbor "MolecularSequence" (bytes-of 0xbf 0x67 "quality" 0xbf 0x63 "roc" 0xbf 0x69 "precision"))
      "Unexpected end of input." "MolecularSequence.quality[0].roc"))

  (testing "invalid UTF-8"
    (given-parse-error (parse-cbor "Quantity" (bytes-of 0xbf 0x64 "unit" 0x62 "a" 0xff 0xff))
      "Invalid UTF-8 start byte 0xff" "Quantity.unit"))

  (testing "decimal values without a decimal representation"
    (doseq [[value msg] [[[0xf9 0x7e 0x00] "Invalid decimal value `NaN`."]
                         [[0xf9 0x7c 0x00] "Invalid decimal value `Infinity`."]
                         [[0xf9 0xfc 0x00] "Invalid decimal value `-Infinity`."]]]
      (given-parse-error (parse-cbor "Quantity" (apply bytes-of (concat [0xbf 0x65 "value"] value [0xff])))
        msg "Quantity.value"))))

(deftest parse-json-skip-unknown-property-test
  (testing "valid values are skipped"
    (doseq [value ["1" "\"a\"" "null" "[1,{\"a\":[2]}]" "{\"a\":[1,{}]}"]]
      (given (res/parse-json lenient-json-context "Patient" (format "{\"foo\":%s,\"gender\":\"male\"}" value))
        :fhir/type := :fhir/Patient
        :gender := #fhir/code "male")

      (given (res/parse-json lenient-json-context "HumanName" (format "{\"foo\":%s,\"family\":\"a\"}" value))
        :fhir/type := :fhir/HumanName
        :family := #fhir/string "a")))

  (testing "end of input"
    (doseq [value ["" "[" "{\"a\":"]]
      (given-parse-error (res/parse-json lenient-json-context "Patient" (str "{\"foo\":" value))
        "Unexpected end of input." "Patient")

      (given-parse-error (res/parse-json lenient-json-context "HumanName" (str "{\"foo\":" value))
        "Unexpected end of input." "HumanName")))

  (testing "end of input inside of a string value"
    (doseq [value ["\"a" "[\"a" "{\"a\":\"a"]]
      (given-parse-error (res/parse-json lenient-json-context "Patient" (str "{\"foo\":" value))
        "Unexpected end of input while reading a string value." "Patient"))))

(deftest parse-json-choice-element-test
  (testing "values of different types"
    (doseq [[type json field-name existing-type choice-element]
            [["Patient"
              "{\"_deceasedDateTime\":{\"extension\":[{\"url\":\"foo\"}]},\"deceasedBoolean\":false}"
              "deceasedBoolean" "dateTime" "deceased[x]"]
             ["Patient"
              "{\"deceasedBoolean\":false,\"_deceasedDateTime\":{\"extension\":[{\"url\":\"foo\"}]}}"
              "_deceasedDateTime" "boolean" "deceased[x]"]
             ["Observation"
              "{\"valueQuantity\":{},\"valueString\":\"foo\"}"
              "valueString" "Quantity" "value[x]"]
             ["Observation"
              "{\"valueQuantity\":{\"value\":1},\"valueString\":\"foo\"}"
              "valueString" "Quantity" "value[x]"]
             ["Observation"
              "{\"valueQuantity\":{\"value\":1},\"_valueString\":{\"id\":\"foo\"}}"
              "_valueString" "Quantity" "value[x]"]
             ["Observation"
              "{\"valueCodeableConcept\":{\"text\":\"foo\"},\"valueString\":\"bar\"}"
              "valueString" "CodeableConcept" "value[x]"]
             ["Observation"
              "{\"valueString\":\"foo\",\"valueQuantity\":{\"value\":1}}"
              "valueQuantity" "string" "value[x]"]
             ["Observation"
              "{\"valueQuantity\":{\"value\":1},\"valueCodeableConcept\":{\"text\":\"foo\"}}"
              "valueCodeableConcept" "Quantity" "value[x]"]
             ["Observation"
              "{\"valueInteger\":1,\"valueString\":\"foo\"}"
              "valueString" "integer" "value[x]"]
             ["Observation"
              "{\"_valueDateTime\":{\"id\":\"foo\"},\"valueTime\":\"10:00:00\"}"
              "valueTime" "dateTime" "value[x]"]
             ["Extension"
              "{\"url\":\"foo\",\"_valueCode\":{\"id\":\"foo\"},\"valueString\":\"bar\"}"
              "valueString" "code" "value[x]"]]]
      (given (parse-json type json)
        ::anom/category := ::anom/incorrect
        ::anom/message := (format "Invalid JSON representation of a resource. Property `%s` conflicts with the existing value of type `%s`. Only one value is allowed for `%s`."
                                  field-name existing-type choice-element)
        [:fhir/issues 0 :fhir.issues/code] := "invariant"
        [:fhir/issues 0 :fhir.issues/expression] := type)))

  (testing "the conflict is reported even if the second value is invalid"
    (doseq [[json field-name existing-type]
            [["{\"valueQuantity\":{\"value\":1},\"valueString\":1}" "valueString" "Quantity"]
             ["{\"valueQuantity\":{\"value\":1},\"_valueString\":1}" "_valueString" "Quantity"]
             ["{\"valueString\":\"foo\",\"valueQuantity\":1}" "valueQuantity" "string"]]]
      (given (parse-json "Observation" json)
        ::anom/category := ::anom/incorrect
        ::anom/message := (format "Invalid JSON representation of a resource. Property `%s` conflicts with the existing value of type `%s`. Only one value is allowed for `value[x]`."
                                  field-name existing-type))))

  (testing "value and extended properties of the same type"
    (doseq [json ["{\"deceasedDateTime\":\"2020\",\"_deceasedDateTime\":{\"id\":\"foo\"}}"
                  "{\"_deceasedDateTime\":{\"id\":\"foo\"},\"deceasedDateTime\":\"2020\"}"]]
      (given (parse-json "Patient" json)
        :deceased := (type/dateTime {:id "foo" :value #system/date-time"2020"})))))

(deftest parse-json-questionnaire-test
  (given-parse-json "Questionnaire"
    {:item {:linkId "id-130845"}}
    :fhir/type := :fhir/Questionnaire
    [:item count] := 1
    [:item 0 :linkId] := #fhir/string "id-130845")

  (testing "recursive item"
    (given-parse-json "Questionnaire"
      {:item {:item {:linkId "id-130845"}}}
      :fhir/type := :fhir/Questionnaire
      [:item count] := 1
      [:item 0 :item count] := 1
      [:item 0 :item 0 :linkId] := #fhir/string "id-130845")))

(deftest parse-json-care-plan-test
  (given-parse-json "CarePlan"
    {:instantiatesUri [" "]}
    ::anom/category := ::anom/incorrect
    ::anom/message := "Invalid JSON representation of a resource. Error on value ` `. Expected type is `uri, regex (?U)[\\p{Print}&&[^\\p{Blank}]]*`."
    [:fhir/issues 0 :fhir.issues/expression] := "CarePlan.instantiatesUri"))

(deftest parse-json-molecular-sequence-test
  (testing "multiple decimal values"
    (doseq [[values extended-properties]
            [[1M [{:id "id-140530"}]]
             [1.1M [{:id "id-140530"}]]
             [[1M 2M] [nil {:id "id-140556"}]]
             [[1M 1.1M] [{:id "id-140622"}]]
             [[1.1M 1M] [{:id "id-140636"} {:id "id-140636"}]]
             [[1M 2M 3M] [{:id "id-142643"}]]
             [[nil 2M 3M] [{:id "id-142643"} nil {:id "id-142842"}]]]
            :let [result-values (cond-> values (number? values) vector)
                  result (mapv #(type/decimal (assoc %2 :value %1))
                               result-values
                               (into extended-properties [nil nil]))]]

      (testing "extended properties before value"
        (given-parse-json "MolecularSequence"
          {:quality {:roc {:_precision extended-properties :precision values}}}
          :fhir/type := :fhir/MolecularSequence
          [:quality count] := 1
          [:quality 0 :roc :precision] := result))

      (testing "extended properties after value"
        (given-parse-json "MolecularSequence"
          {:quality {:roc {:precision values :_precision extended-properties}}}
          :fhir/type := :fhir/MolecularSequence
          [:quality count] := 1
          [:quality 0 :roc :precision] := result)))

    (testing "invalid"
      (doseq [value ["a" ["a"]]]
        (given-parse-json "MolecularSequence"
          {:quality {:roc {:precision value}}}
          ::anom/message := "Invalid JSON representation of a resource. Error on value `a`. Expected type is `decimal`."
          [:fhir/issues 0 :fhir.issues/expression] := "MolecularSequence.quality[0].roc.precision"))

      (testing "end of input"
        (doseq [value ["{\"quality\":{\"roc\":{\"precision\":0"
                       "{\"quality\":{\"roc\":{\"precision\":[0"]]
          (given (parse-json "MolecularSequence" value)
            ::anom/message := "Invalid JSON representation of a resource. Unexpected end of input."
            [:fhir/issues 0 :fhir.issues/expression] := "MolecularSequence.quality[0].roc")))

      (testing "parsing error"
        (given (parse-json "MolecularSequence" "{\"quality\":{\"roc\":{\"precision\":0e]}}}")
          ::anom/message := "Invalid JSON representation of a resource. JSON parsing error."
          [:fhir/issues 0 :fhir.issues/expression] := "MolecularSequence.quality[0].roc")))

    (testing "duplicate property"
      (doseq [json ["{\"quality\":{\"roc\":{\"precision\":1,\"precision\":1}}}"
                    "{\"quality\":{\"roc\":{\"precision\":[1],\"precision\":1}}}"
                    "{\"quality\":{\"roc\":{\"precision\":1,\"precision\":[1]}}}"
                    "{\"quality\":{\"roc\":{\"precision\":[1],\"precision\":[1]}}}"
                    "{\"quality\":{\"roc\":{\"precision\":1.1,\"precision\":1.1}}}"
                    "{\"quality\":{\"roc\":{\"precision\":[1.1],\"precision\":1.1}}}"
                    "{\"quality\":{\"roc\":{\"precision\":1.1,\"precision\":[1.1]}}}"
                    "{\"quality\":{\"roc\":{\"precision\":[1.1],\"precision\":[1.1]}}}"]]
        (given (parse-json "MolecularSequence" json)
          ::anom/category := ::anom/incorrect
          ::anom/message := "Invalid JSON representation of a resource. Duplicate property `precision`."
          [:fhir/issues 0 :fhir.issues/expression] := "MolecularSequence.quality[0].roc")))))

(deftest parse-json-extension-test
  (testing "base64Binary"
    (doseq [value ["Zm9vCg==" "YmFyCg==" "k/QGbb8eW94=" "FMtW+yB5nPg="]]
      (given-parse-json "Extension"
        {:url "foo"
         :valueBase64Binary value}
        :fhir/type := :fhir/Extension
        :value := (type/base64Binary value)))

    (testing "invalid"
      (given-parse-json "Extension"
        {:url "url-204835"
         :valueBase64Binary "a"}
        ::anom/category := ::anom/incorrect
        ::anom/message := "Invalid JSON representation of a resource. Error on value `a`. Expected type is `base64Binary, regex ([0-9a-zA-Z+/=]{4})+`."
        [:fhir/issues 0 :fhir.issues/expression] := "Extension.value"))

    (testing "CBOR parsing allows invalid values"
      (given-parse-cbor "Extension"
        {:url "foo"
         :valueBase64Binary "a"}
        :fhir/type := :fhir/Extension
        :value := (type/base64Binary "a"))))

  (testing "boolean"
    (doseq [value [true false]]
      (given-parse-json "Extension"
        {:url "foo"
         :valueBoolean value}
        :fhir/type := :fhir/Extension
        :value := (type/boolean value))))

  (testing "canonical"
    (doseq [value ["foo" "bar"]]
      (given-parse-json "Extension"
        {:url "foo"
         :valueCanonical value}
        :fhir/type := :fhir/Extension
        :value := (type/canonical value)))

    (testing "invalid"
      (given-parse-json "Extension"
        {:url "url-204835"
         :valueCanonical "\n"}
        ::anom/category := ::anom/incorrect
        ::anom/message := "Invalid JSON representation of a resource. Error on value `\n`. Expected type is `canonical, regex (?U)[\\p{Print}&&[^\\p{Blank}]]*`."
        [:fhir/issues 0 :fhir.issues/expression] := "Extension.value")))

  (testing "code"
    (doseq [value ["foo" "bar" "a b"]]
      (given-parse-json "Extension"
        {:url "foo"
         :valueCode value}
        :fhir/type := :fhir/Extension
        :value := (type/code value))))

  (testing "date"
    (doseq [value ["2025" "2025-03" "2025-03-15"]]
      (given-parse-json "Extension"
        {:url "url-204835"
         :valueDate value}
        :fhir/type := :fhir/Extension
        :url := "url-204835"
        :value := (type/date (system/parse-date value)))

      (testing "extended properties before value"
        (given-parse-json "Extension"
          {:url "url-204835"
           :_valueDate {:id "id-162932"}
           :valueDate value}
          :fhir/type := :fhir/Extension
          :url := "url-204835"
          :value := (type/date {:id "id-162932" :value (system/parse-date value)})))

      (testing "extended properties after value"
        (given-parse-json "Extension"
          {:url "url-204835"
           :valueDate value
           :_valueDate {:id "id-162932"}}
          :fhir/type := :fhir/Extension
          :url := "url-204835"
          :value := (type/date {:id "id-162932" :value (system/parse-date value)}))))

    (testing "invalid"
      (given-parse-json "Extension"
        {:url "url-204835"
         :valueDate "foo"}
        ::anom/category := ::anom/incorrect
        ::anom/message := "Invalid JSON representation of a resource. Error on value `foo`. Expected type is `date`. Can't parse `foo` as System.Date because it doesn't has the right length."
        [:fhir/issues 0 :fhir.issues/expression] := "Extension.value")

      (given-parse-json "Extension"
        {:url "url-204835"
         :valueDate "abcd"}
        ::anom/category := ::anom/incorrect
        ::anom/message := "Invalid JSON representation of a resource. Error on value `abcd`. Expected type is `date`. Text cannot be parsed to a Date. Expected a digit at index 0."
        [:fhir/issues 0 :fhir.issues/expression] := "Extension.value")

      (given-parse-json "Extension"
        {:url "url-204835"
         :valueDate "2025-02-29"}
        ::anom/category := ::anom/incorrect
        ::anom/message := "Invalid JSON representation of a resource. Error on value `2025-02-29`. Expected type is `date`. Invalid date 'February 29' as '2025' is not a leap year"
        [:fhir/issues 0 :fhir.issues/expression] := "Extension.value")

      (doseq [value ["+026-02-28" "2026x02x28" "0000-01-01"]]
        (given-parse-json "Patient"
          {:birthDate value}
          ::anom/category := ::anom/incorrect
          [:fhir/issues 0 :fhir.issues/expression] := "Patient.birthDate"))))

  (testing "dateTime"
    (doseq [value ["2025" "2025-03" "2025-03-15" "2025-03-15T15:22:13"
                   "2025-03-15T15:22:13Z" "2025-03-15T15:22:13+02:00"]]
      (given-parse-json "Extension"
        {:url "url-204835"
         :valueDateTime value}
        :fhir/type := :fhir/Extension
        :url := "url-204835"
        :value := (type/dateTime (system/parse-date-time value))))

    (testing "extended properties before value"
      (doseq [date-time ["2025" "2025-03" "2025-03-15" "2025-03-15T15:22:13"
                         "2025-03-15T15:22:13Z" "2025-03-15T15:22:13+02:00"]]
        (given-parse-json "Extension"
          {:url "url-204835"
           :_valueDateTime {:id "id-162932"}
           :valueDateTime date-time}
          :fhir/type := :fhir/Extension
          :url := "url-204835"
          :value := (type/dateTime {:id "id-162932" :value (system/parse-date-time date-time)}))))

    (testing "extended properties after value"
      (doseq [value ["2025" "2025-03" "2025-03-15" "2025-03-15T15:22:13"
                     "2025-03-15T15:22:13Z" "2025-03-15T15:22:13+02:00"]]
        (given-parse-json "Extension"
          {:url "url-204835"
           :valueDateTime value
           :_valueDateTime {:id "id-162932"}}
          :fhir/type := :fhir/Extension
          :url := "url-204835"
          :value := (type/dateTime {:id "id-162932" :value (system/parse-date-time value)}))))

    (testing "invalid"
      (given-parse-json "Extension"
        {:url "url-204835"
         :valueDateTime "foo"}
        ::anom/category := ::anom/incorrect
        ::anom/message := "Invalid JSON representation of a resource. Error on value `foo`. Expected type is `date-time`. Text cannot be parsed to a DateTime"
        [:fhir/issues 0 :fhir.issues/expression] := "Extension.value")

      (given-parse-json "Extension"
        {:url "url-204835"
         :valueDateTime "abcd"}
        ::anom/category := ::anom/incorrect
        ::anom/message := "Invalid JSON representation of a resource. Error on value `abcd`. Expected type is `date-time`. Text cannot be parsed to a DateTime. Expected a digit at index 0."
        [:fhir/issues 0 :fhir.issues/expression] := "Extension.value")

      (given-parse-json "Extension"
        {:url "url-204835"
         :valueDateTime "2025-02-29"}
        ::anom/category := ::anom/incorrect
        ::anom/message := "Invalid JSON representation of a resource. Error on value `2025-02-29`. Expected type is `date-time`. Invalid date 'February 29' as '2025' is not a leap year"
        [:fhir/issues 0 :fhir.issues/expression] := "Extension.value")

      (doseq [value ["-622002-28T12:00Z" "2026x02x28T12:00:00Z"
                     "+026-02-28T12:00:00Z" "0000-01-01T00:00:00Z"]]
        (given-parse-json "Observation"
          {:effectiveDateTime value}
          ::anom/category := ::anom/incorrect
          [:fhir/issues 0 :fhir.issues/expression] := "Observation.effective"))))

  (testing "decimal"
    (doseq [value [-1M 0M 1M -1.1M 1.1M]]
      (given-parse-json "Extension"
        {:url "foo"
         :valueDecimal value}
        :fhir/type := :fhir/Extension
        :value := (type/decimal value)))

    (testing "invalid"
      (given-parse-json "Extension"
        {:url "url-204835"
         :valueDecimal "foo"}
        ::anom/category := ::anom/incorrect
        ::anom/message := "Invalid JSON representation of a resource. Error on value `foo`. Expected type is `decimal`."
        [:fhir/issues 0 :fhir.issues/expression] := "Extension.value")

      (given-parse-json "Extension"
        {:url "url-204835"
         :valueDecimal true}
        ::anom/category := ::anom/incorrect
        ::anom/message := "Invalid JSON representation of a resource. Error on boolean value true. Expected type is `decimal`."
        [:fhir/issues 0 :fhir.issues/expression] := "Extension.value")))

  (testing "id"
    (doseq [value ["foo" "bar"]]
      (given-parse-json "Extension"
        {:url "foo"
         :valueId value}
        :fhir/type := :fhir/Extension
        :value := (type/id value)))

    (testing "invalid"
      (given-parse-json "Extension"
        {:url "url-204835"
         :valueId 0}
        ::anom/category := ::anom/incorrect
        ::anom/message := "Invalid JSON representation of a resource. Error on integer value 0. Expected type is `id`."
        [:fhir/issues 0 :fhir.issues/expression] := "Extension.value")

      (given-parse-json "Extension"
        {:url "url-204835"
         :valueId ""}
        ::anom/category := ::anom/incorrect
        ::anom/message := "Invalid JSON representation of a resource. Error on value ``. Expected type is `id, regex [A-Za-z0-9\\-\\.]{1,64}`."
        [:fhir/issues 0 :fhir.issues/expression] := "Extension.value")))

  (testing "instant"
    (doseq [value ["2015-02-07T13:28:17.239+02:00" "2017-01-01T00:00:00Z"]]
      (given-parse-json "Extension"
        {:url "foo"
         :valueInstant value}
        :fhir/type := :fhir/Extension
        :value := (type/instant (system/parse-date-time value))))

    (testing "invalid"
      (given-parse-json "Extension"
        {:url "foo"
         :valueInstant "2015-02-07T13:28:17.239"}
        ::anom/category := ::anom/incorrect
        ::anom/message := "Invalid JSON representation of a resource. Error on value `2015-02-07T13:28:17.239`. Expected type is `instant, regex ([0-9]([0-9]([0-9][1-9]|[1-9]0)|[1-9]00)|[1-9]000)-(0[1-9]|1[0-2])-(0[1-9]|[1-2][0-9]|3[0-1])T([01][0-9]|2[0-3]):[0-5][0-9]:([0-5][0-9]|60)(\\.[0-9]+)?(Z|(\\+|-)((0[0-9]|1[0-3]):[0-5][0-9]|14:00))`."
        [:fhir/issues 0 :fhir.issues/expression] := "Extension.value")))

  (testing "integer"
    (doseq [value [-1 0 1]]
      (given-parse-json "Extension"
        {:url "foo"
         :valueInteger value}
        :fhir/type := :fhir/Extension
        :value := (type/integer value))))

  (testing "markdown"
    (doseq [value ["foo" "bar" "𝗔𝗗𝗗𝗜𝗧𝗜𝗢𝗡𝗔𝗟 𝗨𝗦𝗖𝗗𝗜" "\t" "\r" "\n" "" "\001e"]]
      (given-parse-json "Extension"
        {:url "foo"
         :valueMarkdown value}
        :fhir/type := :fhir/Extension
        :value := (type/markdown value))))

  (testing "oid"
    (doseq [value ["urn:oid:2.16.840.1.113883.3.1937.777.24.2.1791"
                   "urn:oid:2.16.840.1.113883.3.1937.777.24.5.3"]]
      (given-parse-json "Extension"
        {:url "foo"
         :valueOid value}
        :fhir/type := :fhir/Extension
        :value := (type/oid value)))

    (testing "invalid"
      (given-parse-json "Extension"
        {:url "url-204835"
         :valueOid "foo"}
        ::anom/category := ::anom/incorrect
        ::anom/message := "Invalid JSON representation of a resource. Error on value `foo`. Expected type is `oid, regex urn:oid:[0-2](\\.(0|[1-9][0-9]*))+`."
        [:fhir/issues 0 :fhir.issues/expression] := "Extension.value")))

  (testing "positiveInt"
    (doseq [value [1 2 Integer/MAX_VALUE]]
      (given-parse-json "Extension"
        {:url "foo"
         :valuePositiveInt value}
        :fhir/type := :fhir/Extension
        :value := (type/positiveInt value)))

    (testing "too large"
      (given-parse-json "Extension"
        {:url "foo"
         :valuePositiveInt (inc Integer/MAX_VALUE)}
        ::anom/message := "Invalid JSON representation of a resource. Invalid positiveInt value `2147483648`."
        [:fhir/issues 0 :fhir.issues/expression] := "Extension.value")))

  (testing "string"
    (doseq [value ["value-204935" "𝗔𝗗𝗗𝗜𝗧𝗜𝗢𝗡𝗔𝗟 𝗨𝗦𝗖𝗗𝗜" "\t" "\r" "\n" "" "\001e"]]
      (given-parse-json "Extension"
        {:url "url-204835"
         :valueString value}
        :fhir/type := :fhir/Extension
        :url := "url-204835"
        :value := (type/string value))))

  (testing "time"
    (doseq [value ["15:22:13" "15:22:13.1" "15:22:13.12" "15:22:13.123"]]
      (given-parse-json "Extension"
        {:url "url-204835"
         :valueTime value}
        :fhir/type := :fhir/Extension
        :url := "url-204835"
        :value := (type/time (system/parse-time value))))

    (testing "extended properties before value"
      (doseq [value ["15:22:13" "15:22:13.1" "15:22:13.12" "15:22:13.123"]]
        (given-parse-json "Extension"
          {:url "url-204835"
           :_valueTime {:id "id-162932"}
           :valueTime value}
          :fhir/type := :fhir/Extension
          :url := "url-204835"
          :value := (type/time {:id "id-162932" :value (system/parse-time value)}))))

    (testing "extended properties after value"
      (doseq [value ["15:22:13" "15:22:13.1" "15:22:13.12" "15:22:13.123"]]
        (given-parse-json "Extension"
          {:url "url-204835"
           :valueTime value
           :_valueTime {:id "id-162932"}}
          :fhir/type := :fhir/Extension
          :url := "url-204835"
          :value := (type/time {:id "id-162932" :value (system/parse-time value)}))))

    (testing "invalid"
      (given-parse-json "Extension"
        {:url "url-204835"
         :valueTime "15:60:00"}
        ::anom/category := ::anom/incorrect
        ::anom/message := "Invalid JSON representation of a resource. Error on value `15:60:00`. Expected type is `time`. Text '15:60:00' could not be parsed: Invalid value for MinuteOfHour (valid values 0 - 59): 60"
        [:fhir/issues 0 :fhir.issues/expression] := "Extension.value")))

  (testing "unsignedInt"
    (doseq [value [0 1 Integer/MAX_VALUE]]
      (given-parse-json "Extension"
        {:url "foo"
         :valueUnsignedInt value}
        :fhir/type := :fhir/Extension
        :value := (type/unsignedInt value)))

    (testing "too large"
      (given-parse-json "Extension"
        {:url "foo"
         :valueUnsignedInt (inc Integer/MAX_VALUE)}
        ::anom/message := "Invalid JSON representation of a resource. Invalid unsignedInt value `2147483648`."
        [:fhir/issues 0 :fhir.issues/expression] := "Extension.value")))

  (testing "uri"
    (doseq [value ["foo" "bar" "" "!" "~" "http://example.com/fhir|1.0.0"
                   "http://example.com/\u00FC" "\u00FC" "\uD83D\uDE00"]]
      (given-parse-json "Extension"
        {:url "foo"
         :valueUri value}
        :fhir/type := :fhir/Extension
        :value := (type/uri value)))

    (testing "invalid"
      (doseq [value ["\n" " " "a b" "\t" "\u007F" "\u00A0" "\u2028" "\u00FC b"]]
        (given-parse-json "Extension"
          {:url "url-204835"
           :valueUri value}
          ::anom/category := ::anom/incorrect
          ::anom/message := (format "Invalid JSON representation of a resource. Error on value `%s`. Expected type is `uri, regex (?U)[\\p{Print}&&[^\\p{Blank}]]*`." value)
          [:fhir/issues 0 :fhir.issues/expression] := "Extension.value"))))

  (testing "url"
    (doseq [value ["foo" "bar"]]
      (given-parse-json "Extension"
        {:url "foo"
         :valueUrl value}
        :fhir/type := :fhir/Extension
        :value := (type/url value)))

    (testing "with id"
      (given-parse-json "Extension"
        {:url "foo"
         :valueUrl "url-171021"
         :_valueUrl {:id "id-170249"}}
        :fhir/type := :fhir/Extension
        :value := (type/url {:id "id-170249" :value "url-171021"})))

    (testing "with extension"
      (given-parse-json "Extension"
        {:url "foo"
         :valueUrl "url-171021"
         :_valueUrl {:extension {:url "url-170854"}}}
        :fhir/type := :fhir/Extension
        :value := (type/url {:extension [#fhir/Extension{:url "url-170854"}] :value "url-171021"})))

    (testing "invalid"
      (given-parse-json "Extension"
        {:url "url-204835"
         :valueUrl "\n"}
        ::anom/category := ::anom/incorrect
        ::anom/message := "Invalid JSON representation of a resource. Error on value `\n`. Expected type is `url, regex (?U)[\\p{Print}&&[^\\p{Blank}]]*`."
        [:fhir/issues 0 :fhir.issues/expression] := "Extension.value")))

  (testing "uuid"
    (doseq [value ["urn:uuid:29745744-6761-44a9-ab95-fea7e45fc903"]]
      (given-parse-json "Extension"
        {:url "foo"
         :valueUuid value}
        :fhir/type := :fhir/Extension
        :value := (type/uuid value)))

    (testing "with id"
      (given-parse-json "Extension"
        {:url "foo"
         :valueUuid "urn:uuid:29745744-6761-44a9-ab95-fea7e45fc903"
         :_valueUuid {:id "id-170249"}}
        :fhir/type := :fhir/Extension
        :value := (type/uuid {:id "id-170249" :value "urn:uuid:29745744-6761-44a9-ab95-fea7e45fc903"})))

    (testing "with extension"
      (given-parse-json "Extension"
        {:url "foo"
         :valueUuid "urn:uuid:29745744-6761-44a9-ab95-fea7e45fc903"
         :_valueUuid {:extension {:url "url-170854"}}}
        :fhir/type := :fhir/Extension
        :value := (type/uuid {:extension [#fhir/Extension{:url "url-170854"}] :value "urn:uuid:29745744-6761-44a9-ab95-fea7e45fc903"})))

    (testing "invalid"
      (given-parse-json "Extension"
        {:url "url-204835"
         :valueUuid "invalid-170120"}
        ::anom/category := ::anom/incorrect
        ::anom/message := "Invalid JSON representation of a resource. Error on value `invalid-170120`. Expected type is `uuid, regex urn:uuid:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}`."
        [:fhir/issues 0 :fhir.issues/expression] := "Extension.value")))

  (testing "Address"
    (given-parse-json "Extension"
      {:url "foo"
       :valueAddress {:city "Leipzig"}}
      :fhir/type := :fhir/Extension
      :value := #fhir/Address{:city #fhir/string "Leipzig"}))

  (testing "Attachment"
    (given-parse-json "Extension"
      {:url "foo"
       :valueAttachment {:contentType "text/plain"}}
      :fhir/type := :fhir/Extension
      :value := #fhir/Attachment{:contentType #fhir/code "text/plain"}))

  (testing "CodeableConcept"
    (given-parse-json "Extension"
      {:url "foo"
       :valueCodeableConcept {:text "text-161119"}}
      :fhir/type := :fhir/Extension
      :value := #fhir/CodeableConcept{:text #fhir/string "text-161119"}))

  (testing "Coding"
    (given-parse-json "Extension"
      {:url "foo"
       :valueCoding {:code "code-161220"}}
      :fhir/type := :fhir/Extension
      :value := #fhir/Coding{:code #fhir/code "code-161220"}))

  (testing "Coding"
    (given-parse-json "Extension"
      {:url "foo"
       :valueCoding {:code "code-161220"}}
      :fhir/type := :fhir/Extension
      :value := #fhir/Coding{:code #fhir/code "code-161220"}))

  (testing "HumanName"
    (given-parse-json "Extension"
      {:url "foo"
       :valueHumanName {:family "family-161430"}}
      :fhir/type := :fhir/Extension
      :value := #fhir/HumanName{:family #fhir/string "family-161430"}))

  (testing "Identifier"
    (given-parse-json "Extension"
      {:url "foo"
       :valueIdentifier {:value "value-162019"}}
      :fhir/type := :fhir/Extension
      :value := #fhir/Identifier{:value #fhir/string "value-162019"}))

  (testing "Period"
    (given-parse-json "Extension"
      {:url "foo"
       :valuePeriod {:start "2025-03-21"}}
      :fhir/type := :fhir/Extension
      :value := #fhir/Period{:start #fhir/dateTime #system/date-time "2025-03-21"}))

  (testing "Quantity"
    (given-parse-json "Extension"
      {:url "foo"
       :valueQuantity {:value 3.141}}
      :fhir/type := :fhir/Extension
      :value := #fhir/Quantity{:value #fhir/decimal 3.141M}))

  (testing "Range"
    (given-parse-json "Extension"
      {:url "foo"
       :valueRange {:low {:value 3.141}}}
      :fhir/type := :fhir/Extension
      [:value :fhir/type] := :fhir/Range
      [:value :low] := #fhir/Quantity{:value #fhir/decimal 3.141M}))

  (testing "Ratio"
    (given-parse-json "Extension"
      {:url "foo"
       :valueRatio {:numerator {:value 3.141}}}
      :fhir/type := :fhir/Extension
      :value := #fhir/Ratio{:numerator #fhir/Quantity{:value #fhir/decimal 3.141M}}))

  (testing "Reference"
    (given-parse-json "Extension"
      {:url "foo"
       :valueReference {:reference "reference-165129"}}
      :fhir/type := :fhir/Extension
      :value := #fhir/Reference{:reference #fhir/string "reference-165129"}))

  (testing "Expression"
    (given-parse-json "Extension"
      {:url "foo"
       :valueExpression {:name "name-165516"}}
      :fhir/type := :fhir/Extension
      [:value :fhir/type] := :fhir/Expression
      [:value :name] := #fhir/id "name-165516"))

  (testing "Meta"
    (given-parse-json "Extension"
      {:url "foo"
       :valueMeta {:source "uri-171103"}}
      :fhir/type := :fhir/Extension
      :value := #fhir/Meta{:source #fhir/uri "uri-171103"})))

(deftest parse-json-human-name-test
  (testing "duplicate property"
    (doseq [json ["{\"given\":\"foo\",\"given\":\"bar\"}"
                  "{\"given\":\"foo\",\"given\":[\"bar\"]}"
                  "{\"given\":[\"foo\"],\"given\":\"bar\"}"
                  "{\"given\":[\"foo\"],\"given\":[\"bar\"]}"]]
      (given (parse-json "HumanName" json)
        ::anom/category := ::anom/incorrect
        ::anom/message := "Invalid JSON representation of a resource. Duplicate property `given`."
        [:fhir/issues 0 :fhir.issues/expression] := "HumanName")))

  (testing "invalid value"
    (doseq [value [0 [0]]]
      (given-parse-json "HumanName"
        {:given value}
        ::anom/category := ::anom/incorrect
        ::anom/message := "Invalid JSON representation of a resource. Error on integer value 0. Expected type is `string[]`."
        [:fhir/issues 0 :fhir.issues/expression] := "HumanName.given"))

    (doseq [value [0.0 [0.0]]]
      (given-parse-json "HumanName"
        {:given value}
        ::anom/category := ::anom/incorrect
        ::anom/message := "Invalid JSON representation of a resource. Error on float value 0.0. Expected type is `string[]`."
        [:fhir/issues 0 :fhir.issues/expression] := "HumanName.given")))

  (testing "Extension"
    (given-parse-json "HumanName"
      {:extension {:url "url-102118" :valueString "value-102132"}}
      :fhir/type := :fhir/HumanName
      :extension := [#fhir/Extension
                      {:url "url-102118"
                       :value #fhir/string "value-102132"}]))

  (testing "family"
    (given-parse-json "HumanName"
      {:family "family-173154"}
      :fhir/type := :fhir/HumanName
      :family := #fhir/string "family-173154"))

  (testing "given"
    (testing "invalid extended properties"
      (doseq [base [{} {:given []} {:given ["foo"]}]
              extended-properties [0 [0]]]
        (given-parse-json "HumanName"
          (assoc base :_given extended-properties)
          ::anom/category := ::anom/incorrect
          ::anom/message := "Invalid JSON representation of a resource. Error on integer value 0. Expected type is `primitive extension map`."
          [:fhir/issues 0 :fhir.issues/expression] := "HumanName.given"))

      (doseq [json ["{\"_given\":[" "{\"_given\":{"]]
        (given (parse-json "HumanName" json)
          ::anom/message := "Invalid JSON representation of a resource. Unexpected end of input."
          [:fhir/issues 0 :fhir.issues/expression] := "HumanName.given"))

      (given (parse-json "HumanName" "{\"_given\":\"")
        ::anom/message := "Invalid JSON representation of a resource. Unexpected end of input while reading a string value."
        [:fhir/issues 0 :fhir.issues/expression] := "HumanName.given"))

    (testing "no given name value"
      (testing "with extended properties"
        (testing "id"
          (doseq [extended-properties [{:id "id-165848"} [{:id "id-165848"}]]]
            (given-parse-json "HumanName"
              {:_given extended-properties}
              :fhir/type := :fhir/HumanName
              :given := [#fhir/string{:id "id-165848"}]))

          (testing "invalid"
            (doseq [extended-properties [{:id 0} [{:id 0}]]]
              (given-parse-json "HumanName"
                {:_given extended-properties}
                ::anom/category := ::anom/incorrect
                ::anom/message := "Invalid JSON representation of a resource. Error on integer value 0. Expected type is `string`."
                [:fhir/issues 0 :fhir.issues/expression] := "HumanName.given.id"))))

        (testing "extension"
          (doseq [extensions [{:url "url-182516"} [{:url "url-182516"}]]
                  extended-properties [{:extension extensions} [{:extension extensions}]]]
            (given-parse-json "HumanName"
              {:_given extended-properties}
              :fhir/type := :fhir/HumanName
              :given := [#fhir/string{:extension [#fhir/Extension{:url "url-182516"}]}]))

          (testing "invalid"
            (doseq [extended-properties [{:extension 0} [{:extension 0}]]]
              (given-parse-json "HumanName"
                {:_given extended-properties}
                ::anom/category := ::anom/incorrect
                ::anom/message := "Invalid JSON representation of a resource. Error on integer value 0. Expected type is `Extension[]`."
                [:fhir/issues 0 :fhir.issues/expression] := "HumanName.given.extension")))))

      (testing "with empty array"
        (testing "extended properties after the empty array"
          (testing "id"
            (doseq [extended-properties [{:id "id-211339"} [{:id "id-211339"}]]]
              (given-parse-json "HumanName"
                {:given []
                 :_given extended-properties}
                :fhir/type := :fhir/HumanName
                :given := [#fhir/string{:id "id-211339"}]))

            (testing "invalid"
              (doseq [extended-properties [{:id 0} [{:id 0}]]]
                (given-parse-json "HumanName"
                  {:given []
                   :_given extended-properties}
                  ::anom/category := ::anom/incorrect
                  ::anom/message := "Invalid JSON representation of a resource. Error on integer value 0. Expected type is `string`."
                  [:fhir/issues 0 :fhir.issues/expression] := "HumanName.given.id")))))

        (testing "extended properties before the empty array"
          (doseq [extended-properties [{:id "id-151600"} [{:id "id-151600"}]]]
            (given-parse-json "HumanName"
              {:_given extended-properties
               :given []}
              :fhir/type := :fhir/HumanName
              :given := [#fhir/string{:id "id-151600"}])))))

    (testing "one given name"
      (given-parse-json "HumanName"
        {:given ["given-210928"]}
        :fhir/type := :fhir/HumanName
        :given := [#fhir/string "given-210928"])

      (testing "without array"
        (given-parse-json "HumanName"
          {:given "given-205309"}
          :fhir/type := :fhir/HumanName
          :given := [#fhir/string "given-205309"]))

      (testing "extended properties after value"
        (testing "id"
          (doseq [extended-properties [{:id "id-211339"} [{:id "id-211339"}]]]
            (given-parse-json "HumanName"
              {:given ["given-210928"]
               :_given extended-properties}
              :fhir/type := :fhir/HumanName
              :given := [#fhir/string{:id "id-211339" :value "given-210928"}]))

          (testing "invalid"
            (doseq [extended-properties [{:id 0} [{:id 0}]]]
              (given-parse-json "HumanName"
                {:given ["given-210928"]
                 :_given extended-properties}
                ::anom/category := ::anom/incorrect
                ::anom/message := "Invalid JSON representation of a resource. Error on integer value 0. Expected type is `string`."
                [:fhir/issues 0 :fhir.issues/expression] := "HumanName.given.id")))))

      (testing "extended properties before value"
        (doseq [extended-properties [{:id "id-151600"} [{:id "id-151600"}]]]
          (given-parse-json "HumanName"
            {:_given extended-properties
             :given ["given-210928"]}
            :fhir/type := :fhir/HumanName
            :given := [#fhir/string{:id "id-151600" :value "given-210928"}]))))

    (testing "two given names"
      (given-parse-json "HumanName"
        {:given ["given-210928" "given-211224"]}
        :fhir/type := :fhir/HumanName
        :given := [#fhir/string "given-210928"
                   #fhir/string "given-211224"])

      (testing "extended properties before value"
        (given-parse-json "HumanName"
          {:_given [{:id "id-151310"} {:id "id-151315"}]
           :given ["given-151318" "given-151323"]}
          :fhir/type := :fhir/HumanName
          :given := [#fhir/string{:id "id-151310" :value "given-151318"}
                     #fhir/string{:id "id-151315" :value "given-151323"}])

        (testing "first given without extended properties"
          (given-parse-json "HumanName"
            {:_given [nil {:id "id-151315"}]
             :given ["given-151318" "given-151323"]}
            :fhir/type := :fhir/HumanName
            :given := [#fhir/string "given-151318"
                       #fhir/string{:id "id-151315" :value "given-151323"}]))

        (testing "second given without extended properties"
          (doseq [extended-properties [{:id "id-151315"} [{:id "id-151315"}] [{:id "id-151315"} nil]]]
            (given-parse-json "HumanName"
              {:_given extended-properties
               :given ["given-151318" "given-151323"]}
              :fhir/type := :fhir/HumanName
              :given := [#fhir/string{:id "id-151315" :value "given-151318"}
                         #fhir/string "given-151323"])))

        (testing "both givens without extended properties"
          (doseq [extended-properties [nil [] [nil] [nil nil] [nil nil nil]]]
            (given-parse-json "HumanName"
              {:_given extended-properties
               :given ["given-151318" "given-151323"]}
              :fhir/type := :fhir/HumanName
              :given := [#fhir/string "given-151318"
                         #fhir/string "given-151323"]))))

      (testing "extended properties after value"
        (given-parse-json "HumanName"
          {:given ["given-151318" "given-151323"]
           :_given [{:id "id-151310"} {:id "id-151315"}]}
          :fhir/type := :fhir/HumanName
          :given := [#fhir/string{:id "id-151310" :value "given-151318"}
                     #fhir/string{:id "id-151315" :value "given-151323"}])

        (testing "first given without extended properties"
          (given-parse-json "HumanName"
            {:given ["given-151318" "given-151323"]
             :_given [nil {:id "id-151315"}]}
            :fhir/type := :fhir/HumanName
            :given := [#fhir/string "given-151318"
                       #fhir/string{:id "id-151315" :value "given-151323"}]))

        (testing "second given without extended properties"
          (doseq [extended-properties [{:id "id-151315"} [{:id "id-151315"}] [{:id "id-151315"} nil]]]
            (given-parse-json "HumanName"
              {:given ["given-151318" "given-151323"]
               :_given extended-properties}
              :fhir/type := :fhir/HumanName
              :given := [#fhir/string{:id "id-151315" :value "given-151318"}
                         #fhir/string "given-151323"])))

        (testing "both givens without extended properties"
          (doseq [extended-properties [nil [] [nil] [nil nil] [nil nil nil]]]
            (given-parse-json "HumanName"
              {:given ["given-151318" "given-151323"]
               :_given extended-properties}
              :fhir/type := :fhir/HumanName
              :given := [#fhir/string "given-151318"
                         #fhir/string "given-151323"])))

        (testing "mixed value and extended properties"
          (given-parse-json "HumanName"
            {:given [nil "given-105549"]
             :_given [{:id "id-105603"} nil]}
            ::anom/message := nil
            :fhir/type := :fhir/HumanName
            :given := [#fhir/string{:id "id-105603"}
                       #fhir/string "given-105549"])))))

  (testing "period"
    (given-parse-json "HumanName"
      {:period {:start "2025"}}
      :fhir/type := :fhir/HumanName
      :period := #fhir/Period{:start #fhir/dateTime #system/date-time "2025"})))

(defn- null-in-primitive-array-msg [expected-type]
  (format "Invalid JSON representation of a resource. Error on value null. Expected type is `%s`." expected-type))

(deftest parse-json-null-in-primitive-array-test
  (testing "nulls without extended properties are invalid"
    (doseq [[given index] [[[nil] 0]
                           [[nil "given-120511"] 0]
                           [["given-120511" nil] 1]
                           [["given-120511" nil "given-120527"] 1]]]
      (given-parse-json "HumanName"
        {:given given}
        ::anom/category := ::anom/incorrect
        ::anom/message := (null-in-primitive-array-msg "string")
        [:fhir/issues 0 :fhir.issues/expression] := (format "HumanName.given[%d]" index))))

  (testing "null extended properties without values are invalid"
    (doseq [[extended-properties index] [[[nil {:id "id-120708"}] 0]
                                         [[{:id "id-120708"} nil {:id "id-120731"}] 1]]]
      (given-parse-json "HumanName"
        {:_given extended-properties}
        ::anom/category := ::anom/incorrect
        ::anom/message := (null-in-primitive-array-msg "string")
        [:fhir/issues 0 :fhir.issues/expression] := (format "HumanName.given[%d]" index))))

  (testing "empty extended properties without values are invalid"
    (doseq [[extended-properties index] [[[{} {:id "id-120708"}] 0]
                                         [[{:extension []} {:id "id-120708"}] 0]
                                         [[{:id "id-120708"} {} {:id "id-120731"}] 1]]]
      (given-parse-json "HumanName"
        {:_given extended-properties}
        ::anom/category := ::anom/incorrect
        ::anom/message := (null-in-primitive-array-msg "string")
        [:fhir/issues 0 :fhir.issues/expression] := (format "HumanName.given[%d]" index))))

  (testing "trailing null extended properties without values are ignored"
    (doseq [[extended-properties given] [[[nil] []]
                                         [[{:id "id-120708"} nil] [#fhir/string{:id "id-120708"}]]]]
      (given-parse-json "HumanName"
        {:_given extended-properties}
        :fhir/type := :fhir/HumanName
        :given := given)))

  (testing "trailing empty extended properties without values are ignored"
    (doseq [[extended-properties given] [[[{}] []]
                                         [[{:id "id-120708"} {}] [#fhir/string{:id "id-120708"}]]]]
      (given-parse-json "HumanName"
        {:_given extended-properties}
        :fhir/type := :fhir/HumanName
        :given := given)))

  (testing "nulls with null extended properties are invalid"
    (testing "extended properties before value"
      (given-parse-json "HumanName"
        {:_given [nil nil]
         :given ["given-120511" nil]}
        ::anom/category := ::anom/incorrect
        ::anom/message := (null-in-primitive-array-msg "string")
        [:fhir/issues 0 :fhir.issues/expression] := "HumanName.given[1]"))

    (testing "extended properties after value"
      (given-parse-json "HumanName"
        {:given ["given-120511" nil]
         :_given [nil nil]}
        ::anom/category := ::anom/incorrect
        ::anom/message := (null-in-primitive-array-msg "string")
        [:fhir/issues 0 :fhir.issues/expression] := "HumanName.given[1]")))

  (testing "nulls with empty extended properties are invalid"
    (testing "extended properties before value"
      (given-parse-json "HumanName"
        {:_given [{} {}]
         :given ["given-120511" nil]}
        ::anom/category := ::anom/incorrect
        ::anom/message := (null-in-primitive-array-msg "string")
        [:fhir/issues 0 :fhir.issues/expression] := "HumanName.given[1]"))

    (testing "extended properties after value"
      (given-parse-json "HumanName"
        {:given ["given-120511" nil]
         :_given [{} {}]}
        ::anom/category := ::anom/incorrect
        ::anom/message := (null-in-primitive-array-msg "string")
        [:fhir/issues 0 :fhir.issues/expression] := "HumanName.given[1]")))

  (testing "nulls with extended properties are valid"
    (doseq [data [{:given ["given-120511" nil]
                   :_given [nil {:id "id-120708"}]}
                  {:_given [nil {:id "id-120708"}]
                   :given ["given-120511" nil]}]]
      (given-parse-json "HumanName"
        data
        :fhir/type := :fhir/HumanName
        :given := [#fhir/string "given-120511"
                   #fhir/string{:id "id-120708"}])))

  (testing "values with empty extended properties are valid"
    (doseq [data [{:given ["given-120511" nil]
                   :_given [{} {:id "id-120708"}]}
                  {:_given [{} {:id "id-120708"}]
                   :given ["given-120511" nil]}]]
      (given-parse-json "HumanName"
        data
        :fhir/type := :fhir/HumanName
        :given := [#fhir/string "given-120511"
                   #fhir/string{:id "id-120708"}])))

  (testing "null values with a single extended property are valid"
    (doseq [data [{:given [nil]
                   :_given {:id "id-120708"}}
                  {:_given {:id "id-120708"}
                   :given [nil]}]]
      (given-parse-json "HumanName"
        data
        :fhir/type := :fhir/HumanName
        :given := [#fhir/string{:id "id-120708"}]))

    (given-parse-json "HumanName"
      {:given [nil]
       :_given {:extension [{:url "url-121004"}]}}
      :fhir/type := :fhir/HumanName
      :given := [#fhir/string{:extension [#fhir/Extension{:url "url-121004"}]}]))

  (testing "null values with a single empty extended property are invalid"
    (doseq [data [{:given [nil]
                   :_given {}}
                  {:_given {}
                   :given [nil]}]]
      (given-parse-json "HumanName"
        data
        ::anom/category := ::anom/incorrect
        ::anom/message := (null-in-primitive-array-msg "string")
        [:fhir/issues 0 :fhir.issues/expression] := "HumanName.given[0]")))

  (testing "a single empty extended property without values is invalid"
    (given-parse-json "HumanName"
      {:_given {}}
      ::anom/category := ::anom/incorrect
      ::anom/message := (null-in-primitive-array-msg "string")
      [:fhir/issues 0 :fhir.issues/expression] := "HumanName.given[0]"))

  (testing "a single value fills the leading null of extended properties"
    (given-parse-json "HumanName"
      {:_given [nil {:id "id-120708"}]
       :given "given-120511"}
      :fhir/type := :fhir/HumanName
      :given := [#fhir/string "given-120511"
                 #fhir/string{:id "id-120708"}]))

  (testing "a single value fills the leading empty extended properties"
    (given-parse-json "HumanName"
      {:_given [{} {:id "id-120708"}]
       :given "given-120511"}
      :fhir/type := :fhir/HumanName
      :given := [#fhir/string "given-120511"
                 #fhir/string{:id "id-120708"}]))

  (testing "a single value keeps all extended properties"
    (given-parse-json "HumanName"
      {:_given [{:id "id-120708"} {:id "id-120731"}]
       :given "given-120511"}
      :fhir/type := :fhir/HumanName
      :given := [#fhir/string{:id "id-120708" :value "given-120511"}
                 #fhir/string{:id "id-120731"}]))

  (testing "the first null in document order is reported"
    (given-parse-json "HumanName"
      {:given ["given-120511" nil]
       :prefix [nil]}
      ::anom/category := ::anom/incorrect
      [:fhir/issues 0 :fhir.issues/expression] := "HumanName.given[1]")

    (given-parse-json "HumanName"
      {:prefix [nil]
       :given ["given-120511" nil]}
      ::anom/category := ::anom/incorrect
      [:fhir/issues 0 :fhir.issues/expression] := "HumanName.prefix[0]"))

  (testing "decimal values"
    (given-parse-json "MolecularSequence"
      {:quality {:roc {:precision [1 nil]}}}
      ::anom/category := ::anom/incorrect
      ::anom/message := (null-in-primitive-array-msg "decimal")
      [:fhir/issues 0 :fhir.issues/expression] := "MolecularSequence.quality[0].roc.precision[1]"))

  (testing "resource"
    (given-parse-json "Questionnaire"
      {:subjectType ["Patient" nil]}
      ::anom/category := ::anom/incorrect
      ::anom/message := (null-in-primitive-array-msg "code")
      [:fhir/issues 0 :fhir.issues/expression] := "Questionnaire.subjectType[1]"))

  (testing "nested complex type"
    (given-parse-json "Patient"
      {:name [{:given ["given-120511" nil]}]}
      ::anom/category := ::anom/incorrect
      ::anom/message := (null-in-primitive-array-msg "string")
      [:fhir/issues 0 :fhir.issues/expression] := "Patient.name[0].given[1]"))

  (testing "internal mode drops remaining nulls"
    (testing "nulls without extended properties"
      (doseq [[given expected-given]
              [[[nil] []]
               [[nil "given-120511"] [#fhir/string "given-120511"]]
               [["given-120511" nil] [#fhir/string "given-120511"]]
               [["given-120511" nil "given-120527"]
                [#fhir/string "given-120511"
                 #fhir/string "given-120527"]]]]
        (given-parse-cbor "Patient"
          {:name [{:given given}]}
          :fhir/type := :fhir/Patient
          [:name 0 :given] := expected-given)))

    (testing "only null extended properties without values"
      (given-parse-cbor "Patient"
        {:name [{:_given [nil]}]}
        :fhir/type := :fhir/Patient
        [:name 0] := #fhir/HumanName{}))

    (testing "null extended properties without values"
      (doseq [[extended-properties expected-given]
              [[[nil {:id "id-120708"}] [#fhir/string{:id "id-120708"}]]
               [[{:id "id-120708"} nil] [#fhir/string{:id "id-120708"}]]
               [[{:id "id-120708"} nil {:id "id-120731"}]
                [#fhir/string{:id "id-120708"}
                 #fhir/string{:id "id-120731"}]]]]
        (given-parse-cbor "Patient"
          {:name [{:_given extended-properties}]}
          :fhir/type := :fhir/Patient
          [:name 0 :given] := expected-given)))

    (testing "empty extended properties without values"
      (doseq [[extended-properties expected-given]
              [[[{} {:id "id-120708"}] [#fhir/string{:id "id-120708"}]]
               [[{:id "id-120708"} {}] [#fhir/string{:id "id-120708"}]]
               [[{:id "id-120708"} {} {:id "id-120731"}]
                [#fhir/string{:id "id-120708"}
                 #fhir/string{:id "id-120731"}]]]]
        (given-parse-cbor "Patient"
          {:name [{:_given extended-properties}]}
          :fhir/type := :fhir/Patient
          [:name 0 :given] := expected-given)))

    (testing "nulls with null extended properties"
      (given-parse-cbor "Patient"
        {:name [{:given ["given-120511" nil]
                 :_given [nil nil]}]}
        :fhir/type := :fhir/Patient
        [:name 0 :given] := [#fhir/string "given-120511"]))

    (testing "nulls with extended properties are kept"
      (given-parse-cbor "Patient"
        {:name [{:given ["given-120511" nil]
                 :_given [nil {:id "id-120708"}]}]}
        :fhir/type := :fhir/Patient
        [:name 0 :given] := [#fhir/string "given-120511"
                             #fhir/string{:id "id-120708"}]))

    (testing "only the property with nulls is changed"
      (given-parse-cbor "Patient"
        {:name [{:family "family-121213"
                 :given [nil]
                 :prefix ["prefix-121239"]}]}
        :fhir/type := :fhir/Patient
        [:name 0] := #fhir/HumanName{:family #fhir/string "family-121213"
                                     :prefix [#fhir/string "prefix-121239"]}))

    (testing "resource"
      (doseq [[subject-type expected-subject-type]
              [[["Patient" nil] [#fhir/code "Patient"]]
               [[nil] nil]]]
        (given-parse-cbor "Questionnaire"
          {:subjectType subject-type}
          :fhir/type := :fhir/Questionnaire
          :subjectType := expected-subject-type))

      (testing "only null extended properties without values"
        (given-parse-cbor "Questionnaire"
          {:_subjectType [nil]}
          :fhir/type := :fhir/Questionnaire
          identity :? #(not (contains? % :subjectType)))))))

(deftest parse-json-empty-array-test
  (testing "resource"
    (testing "complex elements"
      (doseq [key [:name :extension :contained]]
        (given-parse-json "Patient"
          {key []}
          identity := {:fhir/type :fhir/Patient})))

    (testing "primitive elements"
      (doseq [data [{:subjectType []}
                    {:_subjectType []}
                    {:_subjectType [nil]}
                    {:_subjectType [{}]}
                    {:subjectType [] :_subjectType []}
                    {:_subjectType [nil] :subjectType []}]]
        (given-parse-json "Questionnaire"
          data
          identity := {:fhir/type :fhir/Questionnaire})))

    (testing "primitive elements with extended properties are kept"
      (doseq [data [{:subjectType [] :_subjectType [{:id "id-203412"}]}
                    {:_subjectType [{:id "id-203412"}] :subjectType []}]]
        (given-parse-json "Questionnaire"
          data
          identity := {:fhir/type :fhir/Questionnaire
                       :subjectType [#fhir/code{:id "id-203412"}]})))

    (testing "nulls after null extended properties are still invalid"
      (given-parse-json "Questionnaire"
        {:_subjectType [nil] :subjectType [nil]}
        ::anom/category := ::anom/incorrect
        ::anom/message := (null-in-primitive-array-msg "code")
        [:fhir/issues 0 :fhir.issues/expression] := "Questionnaire.subjectType[0]")))

  (testing "backbone element"
    (given-parse-json "Patient"
      {:contact [{:telecom []}]}
      identity := {:fhir/type :fhir/Patient
                   :contact [{:fhir/type :fhir.Patient/contact}]})

    (given-parse-json "MolecularSequence"
      {:quality [{:roc {:precision [] :score []}}]}
      [:quality 0 :roc] := {:fhir/type :fhir.MolecularSequence.quality/roc}))

  (testing "complex type"
    (given-parse-json "HumanName"
      {:extension [] :given []}
      identity := #fhir/HumanName{}))

  (testing "internal mode"
    (doseq [data [{:name []} {:extension []} {:contained []}]]
      (given-parse-cbor "Patient"
        data
        identity := {:fhir/type :fhir/Patient}))

    (doseq [data [{:subjectType []} {:_subjectType []} {:_subjectType [nil]}]]
      (given-parse-cbor "Questionnaire"
        data
        identity := {:fhir/type :fhir/Questionnaire}))))

(deftest parse-json-reference-test
  (testing "id"
    (given-parse-json "Reference"
      {:id "id-100759"}
      :fhir/type := :fhir/Reference
      :id := "id-100759"))

  (testing "extension"
    (given-parse-json "Reference"
      {:extension {:url "url-100907"}}
      :fhir/type := :fhir/Reference
      :extension := [#fhir/Extension{:url "url-100907"}]))

  (testing "reference"
    (given-parse-json "Reference"
      {:reference "reference-101044"}
      :fhir/type := :fhir/Reference
      :reference := #fhir/string "reference-101044"))

  (testing "type"
    (given-parse-json "Reference"
      {:type "type-101127"}
      :fhir/type := :fhir/Reference
      :type := #fhir/uri "type-101127"))

  (testing "identifier"
    (given-parse-json "Reference"
      {:identifier {:value "value-101215"}}
      :fhir/type := :fhir/Reference
      :identifier := #fhir/Identifier{:value #fhir/string "value-101215"}))

  (testing "display"
    (given-parse-json "Reference"
      {:display "display-101307"}
      :fhir/type := :fhir/Reference
      :display := #fhir/string "display-101307")))

(deftest parse-json-meta-test
  (testing "versionId"
    (given-parse-json "Meta"
      {:versionId "versionId-104855"}
      :fhir/type := :fhir/Meta
      :versionId := #fhir/id "versionId-104855"))

  (testing "lastUpdated"
    (given-parse-json "Meta"
      {:lastUpdated "0001-01-01T00:00:00Z"}
      :fhir/type := :fhir/Meta
      :lastUpdated := #fhir/instant #system/date-time "0001-01-01T00:00:00Z")

    (testing "extended properties after value"
      (given-parse-json "Meta"
        {:lastUpdated "0001-01-01T00:00:00Z"
         :_lastUpdated {:id "id-111214"}}
        :fhir/type := :fhir/Meta
        :lastUpdated := #fhir/instant{:id "id-111214" :value #system/date-time "0001-01-01T00:00:00Z"})))

  (testing "source"
    (given-parse-json "Meta"
      {:source "source-105040"}
      :fhir/type := :fhir/Meta
      :source := #fhir/uri "source-105040")))

(deftest parse-json-quantity-test
  (testing "invalid"
    (given-parse-json "Quantity"
      {:value "a"}
      ::anom/message := "Invalid JSON representation of a resource. Error on value `a`. Expected type is `decimal`."
      [:fhir/issues 0 :fhir.issues/expression] := "Quantity.value")

    (testing "end of input"
      (given (parse-json "Quantity" "{\"value\":0")
        ::anom/message := "Invalid JSON representation of a resource. Unexpected end of input."
        [:fhir/issues 0 :fhir.issues/expression] := "Quantity"))

    (testing "parsing error"
      (given (parse-json "Quantity" "{\"value\":0e}")
        ::anom/message := "Invalid JSON representation of a resource. JSON parsing error."
        [:fhir/issues 0 :fhir.issues/expression] := "Quantity"))

    (testing "invalid array"
      (given (parse-json "Quantity" "{\"value\":[")
        ::anom/message := "Invalid JSON representation of a resource. Error on array start. Expected type is `decimal`."
        [:fhir/issues 0 :fhir.issues/expression] := "Quantity.value"))

    (testing "invalid object"
      (given (parse-json "Quantity" "{\"value\":{")
        ::anom/message := "Invalid JSON representation of a resource. Error on object start. Expected type is `decimal`."
        [:fhir/issues 0 :fhir.issues/expression] := "Quantity.value"))

    (testing "invalid object"
      (given (parse-json "Quantity" "{\"value\":true")
        ::anom/message := "Invalid JSON representation of a resource. Error on boolean value true. Expected type is `decimal`."
        [:fhir/issues 0 :fhir.issues/expression] := "Quantity.value"))))

(deftest parse-json-element-definition-test
  (given-parse-json "ElementDefinition"
    {:type [{:code "string"}]}
    ::anom/message := nil
    [:type count] := 1
    [:type 0 :code] := #fhir/uri "string"))
