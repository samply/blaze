(ns blaze.fhir.binary-omission-test
  (:require
   [blaze.fhir.binary-omission :as bo]
   [blaze.fhir.binary-omission-spec]
   [blaze.fhir.spec.type :as type]
   [blaze.fhir.test-util]
   [blaze.fhir.util :as fu]
   [blaze.test-util :as tu]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [are deftest is testing]]
   [juxt.iota :refer [given]])
  (:import
   [java.util Base64]))

(set! *warn-on-reflection* true)
(st/instrument)

(test/use-fixtures :each tu/fixture)

(def ^:private omitted-binary-size-url
  "https://blaze-server.org/fhir/StructureDefinition/omitted-binary-size")

(defn- omitted [size]
  (type/base64Binary
   {:extension
    [(type/extension
      {:url omitted-binary-size-url
       :value (type/unsignedInt size)})]}))

(defn- base64-of-size
  "Returns the base64 encoding of content with `n` bytes."
  [n]
  (.encodeToString (Base64/getEncoder) (byte-array n)))

(defn- content
  "Returns a base64Binary value with content of `n` bytes."
  [n]
  (type/base64Binary (base64-of-size n)))

(def ^:private other-tag
  #fhir/Coding{:system #fhir/uri "system-131524" :code #fhir/code "code-131530"})

(defn- binary-with-data [base64]
  {:fhir/type :fhir/Binary :id "0"
   :data (type/base64Binary base64)})

(deftest omit-large-content-test
  (testing "the size of the content is computed from the base64 string"
    (are [base64 size] (= (omitted size) (:data (bo/omit-large-content 0 (binary-with-data base64))))
      "YQ==" 1
      "YWI=" 2
      "YWJj" 3
      "YQo=" 2
      "MTA1NjE0Cg==" 7
      (base64-of-size 12) 12
      (base64-of-size 13) 13)

    (testing "malformed values result in an estimate"
      (is (= (omitted 2) (:data (bo/omit-large-content 0 (binary-with-data "YWJ"))))))

    (testing "values with a size of zero stay"
      (are [base64] (let [binary (binary-with-data base64)]
                      (identical? binary (bo/omit-large-content 0 binary)))
        ""
        "Y"
        "="
        "====")))

  (testing "a value not larger than the max size stays"
    (let [binary {:fhir/type :fhir/Binary :id "0"
                  :meta #fhir/Meta{:versionId #fhir/id "1"}
                  :data (content 12)}]
      (is (identical? binary (bo/omit-large-content 12 binary)))))

  (testing "a value without content stays"
    (let [binary {:fhir/type :fhir/Binary :id "0"
                  :meta #fhir/Meta{:versionId #fhir/id "1"}
                  :data (type/base64Binary {:id "id-131806"})}]
      (is (identical? binary (bo/omit-large-content 0 binary)))))

  (testing "a resource without values stays"
    (let [patient {:fhir/type :fhir/Patient :id "0"
                   :meta #fhir/Meta{:versionId #fhir/id "1"}
                   :gender #fhir/code "female"}]
      (is (identical? patient (bo/omit-large-content 0 patient)))))

  (testing "a value larger than the max size is omitted"
    (testing "in a stored resource, which is tagged"
      (given (bo/omit-large-content
              11 {:fhir/type :fhir/Binary :id "0"
                  :meta #fhir/Meta{:versionId #fhir/id "1"}
                  :contentType #fhir/code "application/pdf"
                  :data (content 12)})
        :fhir/type := :fhir/Binary
        :id := "0"
        [:meta :versionId] := #fhir/id "1"
        [:meta :tag] := [fu/subsetted]
        :contentType := #fhir/code "application/pdf"
        :data := (omitted 12)))

    (testing "with max size zero"
      (given (bo/omit-large-content
              0 {:fhir/type :fhir/Binary :id "0"
                 :meta #fhir/Meta{:versionId #fhir/id "1"}
                 :data #fhir/base64Binary "YQ=="})
        [:meta :tag] := [fu/subsetted]
        :data := (omitted 1)))

    (testing "in a resource without meta, which isn't tagged"
      (given (bo/omit-large-content
              0 {:fhir/type :fhir/Binary :data (content 12)})
        :meta := nil
        :data := (omitted 12)))

    (testing "keeping the existing tags"
      (given (bo/omit-large-content
              0 {:fhir/type :fhir/Binary :id "0"
                 :meta (type/meta {:versionId #fhir/id "1" :tag [other-tag]})
                 :data (content 12)})
        [:meta :tag] := [other-tag fu/subsetted]))

    (testing "not duplicating an existing SUBSETTED tag"
      (given (bo/omit-large-content
              0 {:fhir/type :fhir/Binary :id "0"
                 :meta (type/meta {:versionId #fhir/id "1" :tag [fu/subsetted]})
                 :data (content 12)})
        [:meta :tag] := [fu/subsetted]
        :data := (omitted 12)))

    (testing "keeping the id and extensions of the value"
      (let [extension (type/extension {:url "url-132108" :value #fhir/string "value-132113"})]
        (given (bo/omit-large-content
                0 {:fhir/type :fhir/Binary
                   :data (type/base64Binary
                          {:id "id-132050"
                           :extension [extension]
                           :value (base64-of-size 12)})})
          [:data :id] := "id-132050"
          [:data :extension 0] := extension
          [:data :extension 1 :url] := omitted-binary-size-url
          [:data :extension 1 :value] := #fhir/unsignedInt 12
          [:data :value] := nil))))

  (testing "attachments"
    (given (bo/omit-large-content
            12 {:fhir/type :fhir/DocumentReference :id "0"
                :meta #fhir/Meta{:versionId #fhir/id "1"}
                :content
                [{:fhir/type :fhir.DocumentReference/content
                  :attachment
                  (type/attachment
                   {:contentType #fhir/code "application/pdf"
                    :data (content 13)
                    :size #fhir/unsignedInt 1
                    :hash #fhir/base64Binary "YQo="})}
                 {:fhir/type :fhir.DocumentReference/content
                  :attachment
                  (type/attachment
                   {:contentType #fhir/code "application/pdf"
                    :data (content 12)})}]})
      [:meta :tag] := [fu/subsetted]
      [:content 0 :attachment :contentType] := #fhir/code "application/pdf"
      [:content 0 :attachment :data] := (omitted 13)
      [:content 0 :attachment :size] := #fhir/unsignedInt 1
      [:content 0 :attachment :hash] := #fhir/base64Binary "YQo="
      [:content 1 :attachment :data] := (content 12)))

  (testing "the hash of an attachment stays"
    (given (bo/omit-large-content
            0 {:fhir/type :fhir/DocumentReference :id "0"
               :meta #fhir/Meta{:versionId #fhir/id "1"}
               :content
               [{:fhir/type :fhir.DocumentReference/content
                 :attachment
                 (type/attachment
                  {:data (content 13)
                   :hash (content 20)})}]})
      [:meta :tag] := [fu/subsetted]
      [:content 0 :attachment :data] := (omitted 13)
      [:content 0 :attachment :hash] := (content 20)))

  (testing "an attachment with only a url and a hash stays"
    (let [document-reference
          {:fhir/type :fhir/DocumentReference :id "0"
           :meta #fhir/Meta{:versionId #fhir/id "1"}
           :content
           [{:fhir/type :fhir.DocumentReference/content
             :attachment
             (type/attachment
              {:url #fhir/url "url-112410"
               :hash (content 20)})}]}]
      (is (identical? document-reference (bo/omit-large-content 0 document-reference)))))

  (testing "extensions with an attachment"
    (given (bo/omit-large-content
            0 {:fhir/type :fhir/Patient :id "0"
               :meta #fhir/Meta{:versionId #fhir/id "1"}
               :extension
               [(type/extension
                 {:url "url-132607"
                  :value (type/attachment {:data (content 12)})})]})
      [:meta :tag] := [fu/subsetted]
      [:extension 0 :value :data] := (omitted 12)))

  (testing "extensions of a primitive value with an attachment"
    (given (bo/omit-large-content
            0 {:fhir/type :fhir/Patient :id "0"
               :meta #fhir/Meta{:versionId #fhir/id "1"}
               :gender
               (type/code
                {:extension
                 [(type/extension
                   {:url "url-132607"
                    :value (type/attachment {:data (content 12)})})]
                 :value "female"})})
      [:meta :tag] := [fu/subsetted]
      [:gender :value] := "female"
      [:gender :extension 0 :value :data] := (omitted 12)))

  (testing "extensions of a base64Binary value with an attachment"
    (given (bo/omit-large-content
            12 {:fhir/type :fhir/Binary :id "0"
                :meta #fhir/Meta{:versionId #fhir/id "1"}
                :data
                (type/base64Binary
                 {:extension
                  [(type/extension
                    {:url "url-140512"
                     :value (type/attachment {:data (content 13)})})]
                  :value (base64-of-size 12)})})
      [:meta :tag] := [fu/subsetted]
      [:data :value] := (base64-of-size 12)
      [:data :extension count] := 1
      [:data :extension 0 :value :data] := (omitted 13)))

  (testing "contained resources"
    (given (bo/omit-large-content
            0 {:fhir/type :fhir/DocumentReference :id "0"
               :meta #fhir/Meta{:versionId #fhir/id "1"}
               :contained
               [{:fhir/type :fhir/Binary :id "1"
                 :data (content 12)}
                {:fhir/type :fhir/Patient :id "2"}]})
      [:meta :tag] := [fu/subsetted]
      [:contained 0 :meta :tag] := [fu/subsetted]
      [:contained 0 :data] := (omitted 12)
      [:contained 1] := {:fhir/type :fhir/Patient :id "2"}))

  (testing "a generated bundle isn't tagged, but its entry resources are"
    (given (bo/omit-large-content
            0 {:fhir/type :fhir/Bundle
               :type #fhir/code "searchset"
               :entry
               [{:fhir/type :fhir.Bundle/entry
                 :resource
                 {:fhir/type :fhir/Binary :id "0"
                  :meta #fhir/Meta{:versionId #fhir/id "1"}
                  :data (content 12)}}
                {:fhir/type :fhir.Bundle/entry
                 :resource
                 {:fhir/type :fhir/Patient :id "0"
                  :meta #fhir/Meta{:versionId #fhir/id "1"}}}]})
      :meta := nil
      [:entry 0 :fhir/type] := :fhir.Bundle/entry
      [:entry 0 :resource :meta :tag] := [fu/subsetted]
      [:entry 0 :resource :data] := (omitted 12)
      [:entry 1 :resource :meta :tag] :? empty?))

  (testing "a stored bundle is tagged, and its entry resources as well"
    (given (bo/omit-large-content
            0 {:fhir/type :fhir/Bundle :id "0"
               :meta #fhir/Meta{:versionId #fhir/id "1"}
               :type #fhir/code "document"
               :entry
               [{:fhir/type :fhir.Bundle/entry
                 :resource {:fhir/type :fhir/Binary :id "0"
                            :data (content 12)}}]})
      [:meta :tag] := [fu/subsetted]
      [:entry 0 :resource :meta :tag] := [fu/subsetted]
      [:entry 0 :resource :data] := (omitted 12)))

  (testing "a stored bundle marked as envelope isn't tagged, but its entry resources are"
    (given (bo/omit-large-content
            0 {:fhir/type :fhir/Bundle :id "0"
               :meta #fhir/Meta{:versionId #fhir/id "1"}
               :type #fhir/code "batch-response"
               :entry
               [{:fhir/type :fhir.Bundle/entry
                 :resource {:fhir/type :fhir/Binary :id "0"
                            :data (content 12)}}]}
            {:envelope? true})
      [:meta :versionId] := #fhir/id "1"
      [:meta :tag] :? empty?
      [:entry 0 :resource :meta :tag] := [fu/subsetted]
      [:entry 0 :resource :data] := (omitted 12)))

  (testing "a stored resource not marked as envelope is tagged"
    (given (bo/omit-large-content
            0 {:fhir/type :fhir/Binary :id "0"
               :meta #fhir/Meta{:versionId #fhir/id "1"}
               :data (content 12)}
            {:envelope? false})
      [:meta :tag] := [fu/subsetted]
      :data := (omitted 12)))

  (testing "nested envelopes aren't tagged, but their entry resources are"
    (doseq [type ["searchset" "history" "batch-response" "transaction-response"]]
      (given (bo/omit-large-content
              0 {:fhir/type :fhir/Bundle
                 :type #fhir/code "batch-response"
                 :entry
                 [{:fhir/type :fhir.Bundle/entry
                   :resource
                   {:fhir/type :fhir/Bundle :id "0"
                    :type (type/code type)
                    :entry
                    [{:fhir/type :fhir.Bundle/entry
                      :resource
                      {:fhir/type :fhir/Binary :id "0"
                       :meta #fhir/Meta{:versionId #fhir/id "1"}
                       :data (content 12)}}]}}]})
        :meta := nil
        [:entry 0 :resource :type] := (type/code type)
        [:entry 0 :resource :meta] := nil
        [:entry 0 :resource :entry 0 :resource :meta :tag] := [fu/subsetted]
        [:entry 0 :resource :entry 0 :resource :data] := (omitted 12))))

  (testing "a nested envelope in a stored root is tagged at the root only"
    (given (bo/omit-large-content
            0 {:fhir/type :fhir/Bundle :id "0"
               :meta #fhir/Meta{:versionId #fhir/id "1"}
               :type #fhir/code "collection"
               :entry
               [{:fhir/type :fhir.Bundle/entry
                 :resource
                 {:fhir/type :fhir/Bundle :id "1"
                  :type #fhir/code "searchset"
                  :entry
                  [{:fhir/type :fhir.Bundle/entry
                    :resource {:fhir/type :fhir/Binary :id "0"
                               :data (content 12)}}]}}]})
      [:meta :tag] := [fu/subsetted]
      [:entry 0 :resource :meta] := nil
      [:entry 0 :resource :entry 0 :resource :meta :tag] := [fu/subsetted]))

  (testing "nested stored bundles of envelope types are tagged"
    (doseq [type ["searchset" "history" "batch-response" "transaction-response"]]
      (given (bo/omit-large-content
              0 {:fhir/type :fhir/Bundle
                 :type #fhir/code "searchset"
                 :entry
                 [{:fhir/type :fhir.Bundle/entry
                   :resource
                   {:fhir/type :fhir/Bundle :id "0"
                    :meta #fhir/Meta{:versionId #fhir/id "1"}
                    :type (type/code type)
                    :entry
                    [{:fhir/type :fhir.Bundle/entry
                      :resource {:fhir/type :fhir/Binary :id "0"
                                 :data (content 12)}}]}}]})
        :meta := nil
        [:entry 0 :resource :meta :versionId] := #fhir/id "1"
        [:entry 0 :resource :meta :tag] := [fu/subsetted]
        [:entry 0 :resource :entry 0 :resource :meta :tag] := [fu/subsetted])))

  (testing "nested generated parameters aren't tagged, but their resources are"
    (given (bo/omit-large-content
            0 {:fhir/type :fhir/Bundle
               :type #fhir/code "batch-response"
               :entry
               [{:fhir/type :fhir.Bundle/entry
                 :resource
                 {:fhir/type :fhir/Parameters
                  :parameter
                  [{:fhir/type :fhir.Parameters/parameter
                    :name #fhir/string "return"
                    :resource
                    {:fhir/type :fhir/Binary :id "0"
                     :meta #fhir/Meta{:versionId #fhir/id "1"}
                     :data (content 12)}}]}}]})
      :meta := nil
      [:entry 0 :resource :meta] := nil
      [:entry 0 :resource :parameter 0 :resource :meta :tag] := [fu/subsetted]
      [:entry 0 :resource :parameter 0 :resource :data] := (omitted 12)))

  (testing "nested stored parameters are tagged"
    (given (bo/omit-large-content
            0 {:fhir/type :fhir/Bundle
               :type #fhir/code "searchset"
               :entry
               [{:fhir/type :fhir.Bundle/entry
                 :resource
                 {:fhir/type :fhir/Parameters :id "0"
                  :meta #fhir/Meta{:versionId #fhir/id "1"}
                  :parameter
                  [{:fhir/type :fhir.Parameters/parameter
                    :name #fhir/string "value"
                    :value (content 12)}]}}]})
      :meta := nil
      [:entry 0 :resource :meta :tag] := [fu/subsetted]
      [:entry 0 :resource :parameter 0 :value] := (omitted 12)))

  (testing "nested bundles of other types are tagged"
    (doseq [type ["collection" "document" "message" "batch" "transaction"]]
      (given (bo/omit-large-content
              0 {:fhir/type :fhir/Bundle
                 :type #fhir/code "batch-response"
                 :entry
                 [{:fhir/type :fhir.Bundle/entry
                   :resource
                   {:fhir/type :fhir/Bundle :id "0"
                    :type (type/code type)
                    :entry
                    [{:fhir/type :fhir.Bundle/entry
                      :resource {:fhir/type :fhir/Binary :id "0"
                                 :data (content 12)}}]}}]})
        :meta := nil
        [:entry 0 :resource :meta :tag] := [fu/subsetted]
        [:entry 0 :resource :entry 0 :resource :meta :tag] := [fu/subsetted])))

  (testing "a stored root bundle of type searchset is tagged"
    (given (bo/omit-large-content
            0 {:fhir/type :fhir/Bundle :id "0"
               :meta #fhir/Meta{:versionId #fhir/id "1"}
               :type #fhir/code "searchset"
               :entry
               [{:fhir/type :fhir.Bundle/entry
                 :resource {:fhir/type :fhir/Binary :id "0"
                            :data (content 12)}}]})
      [:meta :tag] := [fu/subsetted]
      [:entry 0 :resource :meta :tag] := [fu/subsetted]))

  (testing "a generated parameters isn't tagged, but its resources are"
    (given (bo/omit-large-content
            0 {:fhir/type :fhir/Parameters
               :parameter
               [{:fhir/type :fhir.Parameters/parameter
                 :name #fhir/string "return"
                 :resource
                 {:fhir/type :fhir/Binary :id "0"
                  :meta #fhir/Meta{:versionId #fhir/id "1"}
                  :data (content 12)}}
                {:fhir/type :fhir.Parameters/parameter
                 :name #fhir/string "value"
                 :value (content 12)}]})
      :meta := nil
      [:parameter 0 :resource :meta :tag] := [fu/subsetted]
      [:parameter 0 :resource :data] := (omitted 12)
      [:parameter 1 :value] := (omitted 12)))

  (testing "non-vector sequential values"
    (given (bo/omit-large-content
            0 {:fhir/type :fhir/Bundle
               :entry
               (list {:fhir/type :fhir.Bundle/entry
                      :resource {:fhir/type :fhir/Binary :id "0"
                                 :data (content 12)}})})
      [:entry 0 :resource :meta :tag] := [fu/subsetted]
      [:entry 0 :resource :data] := (omitted 12)))

  (testing "unchanged non-vector sequential values stay"
    (let [bundle {:fhir/type :fhir/Bundle
                  :entry
                  (list {:fhir/type :fhir.Bundle/entry
                         :resource {:fhir/type :fhir/Patient :id "0"}})}]
      (is (identical? bundle (bo/omit-large-content 0 bundle)))))

  (testing "maps without type aren't tagged"
    (given (bo/omit-large-content
            0 {:fhir/type :fhir/Binary :id "0"
               :meta #fhir/Meta{:versionId #fhir/id "1"}
               :untyped {:data (content 12)}})
      [:meta :tag] := [fu/subsetted]
      [:untyped :meta] := nil
      [:untyped :data] := (omitted 12))))
