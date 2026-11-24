(ns blaze.db.impl.search-param.string-test
  (:require
   [blaze.anomaly :as ba]
   [blaze.byte-buffer :as bb]
   [blaze.byte-string-spec]
   [blaze.db.impl.codec :as codec]
   [blaze.db.impl.index.index-handle-test-util :as ih-tu]
   [blaze.db.impl.index.resource-search-param-value :as r-sp-v]
   [blaze.db.impl.index.resource-search-param-value-test-util :as r-sp-v-tu]
   [blaze.db.impl.index.search-param-value-resource-test-util :as sp-vr-tu]
   [blaze.db.impl.protocols :as p]
   [blaze.db.impl.search-param :as search-param]
   [blaze.db.impl.search-param-spec]
   [blaze.db.impl.search-param.string :as sps]
   [blaze.db.impl.search-param.string-spec]
   [blaze.db.impl.search-param.util :as u]
   [blaze.db.search-param-registry :as sr]
   [blaze.db.search-param-registry-spec]
   [blaze.db.test-util :as dtu :refer [with-db with-system-data]]
   [blaze.fhir-path :as fhir-path]
   [blaze.fhir.hash :as hash]
   [blaze.fhir.hash-spec]
   [blaze.module.test-util :refer [with-system]]
   [blaze.test-util :as tu]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [deftest is testing]]
   [cognitect.anomalies :as anom]
   [juxt.iota :refer [given]]
   [taoensso.timbre :as log]))

(set! *warn-on-reflection* true)
(st/instrument)
(log/set-min-level! :trace)

(test/use-fixtures :each tu/fixture)

(defn phonetic-param [search-param-registry]
  (sr/get search-param-registry "phonetic" "Patient"))

(deftest phonetic-param-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (given (phonetic-param search-param-registry)
      :name := "phonetic"
      :code := "phonetic"
      :c-hash := (codec/c-hash "phonetic"))))

(deftest estimated-scan-size-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (let [search-param (phonetic-param search-param-registry)]
      (is (ba/unsupported? (p/-estimated-scan-size search-param nil nil nil nil))))))

(deftest ordered-index-handles-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (let [search-param (phonetic-param search-param-registry)]
      (is (false? (p/-supports-ordered-index-handles search-param nil nil nil nil)))
      (is (ba/unsupported? (p/-ordered-index-handles search-param nil nil nil nil)))
      (is (ba/unsupported? (p/-ordered-index-handles search-param nil nil nil nil nil))))))

(deftest ordered-compartment-index-handles-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (let [search-param (phonetic-param search-param-registry)]
      (is (false? (p/-supports-ordered-compartment-index-handles search-param nil nil)))
      (is (ba/unsupported? (p/-ordered-compartment-index-handles search-param nil nil nil nil nil)))
      (is (ba/unsupported? (p/-ordered-compartment-index-handles search-param nil nil nil nil nil nil))))))

(defn- index-entries [search-param linked-compartments hash resource]
  (vec (search-param/index-entries search-param linked-compartments hash resource)))

(deftest index-entries-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (testing "Patient phonetic"
      (testing "missing family is not a problem"
        (let [patient {:fhir/type :fhir/Patient
                       :id "id-164114"
                       :name [#fhir/HumanName{}]}
              hash (hash/generate patient)]

          (is (empty? (index-entries
                       (phonetic-param search-param-registry) [] hash
                       patient)))))

      (testing "unmappable char in family is not a problem"
        (let [patient {:fhir/type :fhir/Patient
                       :id "id-164114"
                       :name [#fhir/HumanName{:family #fhir/string "Õ"}]}
              hash (hash/generate patient)]

          (is (empty? (index-entries
                       (phonetic-param search-param-registry) [] hash
                       patient)))))

      (let [patient {:fhir/type :fhir/Patient
                     :id "id-122929"
                     :name [#fhir/HumanName{:family #fhir/string "family-102508"}]}
            hash (hash/generate patient)
            [[_ k0] [_ k1]]
            (index-entries
             (phonetic-param search-param-registry) [] hash patient)]

        (testing "SearchParamValueResource key"
          (given (sp-vr-tu/decode-key-human (bb/wrap k0))
            :code := "phonetic"
            :type := "Patient"
            :v-hash := (codec/string (u/soundex "family-102508"))
            :id := "id-122929"
            :hash-prefix := (hash/prefix hash)))

        (testing "ResourceSearchParamValue key"
          (given (r-sp-v-tu/decode-key-human (bb/wrap k1))
            :type := "Patient"
            :id := "id-122929"
            :hash-prefix := (hash/prefix hash)
            :code := "phonetic"
            :v-hash := (codec/string (u/soundex "family-102508"))))))

    (testing "Patient address"
      (let [patient {:fhir/type :fhir/Patient
                     :id "id-122929"
                     :address
                     [#fhir/Address{:line [#fhir/string "line-120252"]
                                    :city #fhir/string "city-105431"}]}
            hash (hash/generate patient)
            [[_ k0] [_ k1] [_ k2] [_ k3]]
            (index-entries
             (sr/get search-param-registry "address" "Patient")
             [] hash patient)]

        (testing "first entry is about `line`"
          (testing "SearchParamValueResource key"
            (given (sp-vr-tu/decode-key-human (bb/wrap k0))
              :code := "address"
              :type := "Patient"
              :v-hash := (codec/string "line 120252")
              :id := "id-122929"
              :hash-prefix := (hash/prefix hash)))

          (testing "ResourceSearchParamValue key"
            (given (r-sp-v-tu/decode-key-human (bb/wrap k1))
              :type := "Patient"
              :id := "id-122929"
              :hash-prefix := (hash/prefix hash)
              :code := "address"
              :v-hash := (codec/string "line 120252"))))

        (testing "first entry is about `city`"
          (testing "SearchParamValueResource key"
            (given (sp-vr-tu/decode-key-human (bb/wrap k2))
              :code := "address"
              :type := "Patient"
              :v-hash := (codec/string "city 105431")
              :id := "id-122929"
              :hash-prefix := (hash/prefix hash)))

          (testing "ResourceSearchParamValue key"
            (given (r-sp-v-tu/decode-key-human (bb/wrap k3))
              :type := "Patient"
              :id := "id-122929"
              :hash-prefix := (hash/prefix hash)
              :code := "address"
              :v-hash := (codec/string "city 105431"))))))

    (testing "ActivityDefinition description"
      (let [resource {:fhir/type :fhir/ActivityDefinition
                      :id "id-121344"
                      :description #fhir/markdown "desc-121328"}
            hash (hash/generate resource)
            [[_ k0] [_ k1]]
            (index-entries
             (sr/get search-param-registry "description" "ActivityDefinition")
             [] hash resource)]

        (testing "SearchParamValueResource key"
          (given (sp-vr-tu/decode-key-human (bb/wrap k0))
            :code := "description"
            :type := "ActivityDefinition"
            :v-hash := (codec/string "desc 121328")
            :id := "id-121344"
            :hash-prefix := (hash/prefix hash)))

        (testing "ResourceSearchParamValue key"
          (given (r-sp-v-tu/decode-key-human (bb/wrap k1))
            :type := "ActivityDefinition"
            :id := "id-121344"
            :hash-prefix := (hash/prefix hash)
            :code := "description"
            :v-hash := (codec/string "desc 121328")))))

    (testing "FHIRPath evaluation problem"
      (let [resource {:fhir/type :fhir/ActivityDefinition :id "foo"}
            hash (hash/generate resource)]

        (with-redefs [fhir-path/eval (fn [_ _ _] {::anom/category ::anom/fault})]
          (given (search-param/index-entries
                  (sr/get search-param-registry "description" "ActivityDefinition")
                  [] hash resource)
            ::anom/category := ::anom/fault))))

    (testing "skip warning"
      (is (nil? (sps/index-entries "" nil))))))

(deftest validate-modifier-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (testing "unknown modifier"
      (given (search-param/validate-modifier
              (phonetic-param search-param-registry) "unknown")
        ::anom/category := ::anom/incorrect
        ::anom/message := "Unknown modifier `unknown` on search parameter `phonetic`."))

    (testing "modifier not implemented"
      (given (search-param/validate-modifier
              (phonetic-param search-param-registry) "text")
        ::anom/category := ::anom/unsupported
        ::anom/message := "Unsupported modifier `text` on search parameter `phonetic`."))))

(deftest index-handles-test
  (with-system-data [{:blaze.db/keys [node] search-param-registry ::dtu/search-param-registry} dtu/config]
    [[[:put {:fhir/type :fhir/Patient :id "0"
             :name [#fhir/HumanName{:family #fhir/string "ab"}
                    #fhir/HumanName{:family #fhir/string "abc"}]}]
      [:put {:fhir/type :fhir/Patient :id "1"
             :name [#fhir/HumanName{:family #fhir/string "b"}]}]
      [:put {:fhir/type :fhir/Patient :id "2"
             :name [#fhir/HumanName{:family #fhir/string "abb"}]}]]]

    (let [search-param (sr/get search-param-registry "family" "Patient")
          patient-tid (codec/tid "Patient")]
      (with-db [db node]
        (let [version-ids
              (fn
                ([values]
                 (ih-tu/version-ids
                  (search-param/index-handles
                   search-param db patient-tid nil
                   (search-param/compile-values search-param nil values))))
                ([values start-id]
                 (ih-tu/version-ids
                  (search-param/index-handles
                   search-param db patient-tid nil
                   (search-param/compile-values search-param nil values)
                   start-id))))]
          (testing "a version with several matching values is returned once"
            (is (= ["0" "2"] (version-ids ["a"])))

            (testing "starting at a result returns the remaining results"
              (is (= ["0" "2"] (version-ids ["a"] "0")))
              (is (= ["2"] (version-ids ["a"] "2")))))

          (testing "overlapping values"
            (is (= ["0" "2"] (version-ids ["a" "ab"]))))

          (testing "disjoint values"
            (is (= ["0" "2" "1"] (version-ids ["b" "a"])))

            (testing "starting at the last result"
              (is (= ["1"] (version-ids ["b" "a"] "1"))))))))))

;; Account.name is a string with at most one value, Location.address an Address
;; with at most one value, but several indexed strings. The city of location 1
;; sorts between the strings of location 0.
(deftest single-value-index-handles-test
  (with-system-data [{:blaze.db/keys [node] search-param-registry ::dtu/search-param-registry} dtu/config]
    [[[:put {:fhir/type :fhir/Account :id "0" :name #fhir/string "foo 0"}]
      [:put {:fhir/type :fhir/Account :id "1" :name #fhir/string "foo 1"}]
      [:put {:fhir/type :fhir/Location :id "0"
             :address #fhir/Address{:line [#fhir/string "foo street"]
                                    :city #fhir/string "foo city"}}]
      [:put {:fhir/type :fhir/Location :id "1"
             :address #fhir/Address{:city #fhir/string "foo d"}}]]]

    (with-db [db node]
      (testing "the values of versions with at most one value aren't walked"
        (with-redefs [r-sp-v/first-value-filter
                      (fn [& _] (throw (Exception. "walk-143015")))]
          (let [search-param (sr/get search-param-registry "name" "Account")
                compiled-values (search-param/compile-values search-param nil ["foo"])
                tid (codec/tid "Account")]
            (is (= ["0" "1"] (ih-tu/version-ids (search-param/index-handles search-param db tid nil compiled-values))))
            (is (= ["1"] (ih-tu/version-ids (search-param/index-handles search-param db tid nil compiled-values "1"))))

            (testing "starting at a missing resource returns no results"
              (is (empty? (ih-tu/version-ids (search-param/index-handles search-param db tid nil compiled-values "2"))))))))

      (testing "a version with one value but several indexed strings is returned once"
        (let [search-param (sr/get search-param-registry "address" "Location")
              compiled-values (search-param/compile-values search-param nil ["foo"])
              tid (codec/tid "Location")]
          (is (= ["0" "1"] (ih-tu/version-ids (search-param/index-handles search-param db tid nil compiled-values)))))))))
