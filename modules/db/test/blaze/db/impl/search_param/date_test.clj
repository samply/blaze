(ns blaze.db.impl.search-param.date-test
  (:require
   [blaze.anomaly :as ba]
   [blaze.byte-buffer :as bb]
   [blaze.byte-string-spec]
   [blaze.db.impl.codec :as codec]
   [blaze.db.impl.codec.date :as codec-date]
   [blaze.db.impl.index.index-handle-test-util :as ih-tu]
   [blaze.db.impl.index.resource-search-param-value :as r-sp-v]
   [blaze.db.impl.index.search-param-value-resource-spec]
   [blaze.db.impl.index.search-param-value-resource-test-util :as sp-vr-tu]
   [blaze.db.impl.protocols :as p]
   [blaze.db.impl.search-param :as search-param]
   [blaze.db.impl.search-param-spec]
   [blaze.db.impl.search-param.date :as spd]
   [blaze.db.impl.search-param.date-spec]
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
   [taoensso.timbre :as log])
  (:import
   [java.time Instant]))

(set! *warn-on-reflection* true)
(st/instrument)
(log/set-min-level! :trace)

(test/use-fixtures :each tu/fixture)

;; Observation.effective has at most one value, Immunization.reaction.date
;; several.
(deftest index-handles-test
  (with-system-data [{:blaze.db/keys [node] search-param-registry ::dtu/search-param-registry} dtu/config]
    [[[:put {:fhir/type :fhir/Observation :id "0"
             :effective #fhir/dateTime #system/date-time "2020-01-01"}]
      [:put {:fhir/type :fhir/Observation :id "1"
             :effective #fhir/dateTime #system/date-time "2020-01-02"}]
      [:put {:fhir/type :fhir/Immunization :id "0"
             :reaction [{:fhir/type :fhir.Immunization/reaction
                         :date #fhir/dateTime #system/date-time "2020-01-01"}
                        {:fhir/type :fhir.Immunization/reaction
                         :date #fhir/dateTime #system/date-time "2020-01-02"}]}]]]

    (with-db [db node]
      (testing "the values of versions with at most one value aren't walked"
        (with-redefs [r-sp-v/first-value-filter
                      (fn [& _] (throw (Exception. "walk-150012")))]
          (let [search-param (sr/get search-param-registry "date" "Observation")
                compiled-values (search-param/compile-values search-param nil ["2020"])
                tid (codec/tid "Observation")]
            (is (= ["0" "1"] (ih-tu/version-ids (search-param/index-handles search-param db tid nil compiled-values))))
            (is (= ["1"] (ih-tu/version-ids (search-param/index-handles search-param db tid nil compiled-values "1")))))))

      (testing "a version with several values is returned once"
        (let [search-param (sr/get search-param-registry "reaction-date" "Immunization")
              compiled-values (search-param/compile-values search-param nil ["2020"])
              tid (codec/tid "Immunization")]
          (is (= ["0"] (ih-tu/version-ids (search-param/index-handles search-param db tid nil compiled-values)))))))))

(defn birth-date-param [search-param-registry]
  (sr/get search-param-registry "birthdate" "Patient"))

(defn last-updated-param [search-param-registry]
  (sr/get search-param-registry "_lastUpdated" "Patient"))

(deftest birth-date-param-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (given (birth-date-param search-param-registry)
      :name := "birthdate"
      :code := "birthdate"
      :c-hash := (codec/c-hash "birthdate"))))

(deftest validate-modifier-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (testing "unknown modifier"
      (given (search-param/validate-modifier
              (birth-date-param search-param-registry) "unknown")
        ::anom/category := ::anom/incorrect
        ::anom/message := "Unknown modifier `unknown` on search parameter `birthdate`."))

    (testing "modifier not implemented"
      (given (search-param/validate-modifier
              (birth-date-param search-param-registry) "missing")
        ::anom/category := ::anom/unsupported
        ::anom/message := "Unsupported modifier `missing` on search parameter `birthdate`."))))

(deftest compile-value-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (testing "invalid date value"
      (given (search-param/compile-values
              (birth-date-param search-param-registry) nil ["a"])
        ::anom/category := ::anom/incorrect
        ::anom/message := "Error in search parameter `birthdate`: Invalid date-time value `a`."))

    (testing "less than"
      (given (search-param/compile-values
              (birth-date-param search-param-registry) nil ["lt2020"])
        [0 :op] := :lt
        [0 :lower-bound] := (codec-date/encode-lower-bound #system/date"2020")))))

(deftest estimated-scan-size-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (doseq [search-param-fn [birth-date-param last-updated-param]]
      (let [search-param (search-param-fn search-param-registry)]
        (is (ba/unsupported? (p/-estimated-scan-size search-param nil nil nil nil)))))))

(deftest ordered-index-handles-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (doseq [search-param-fn [birth-date-param last-updated-param]]
      (let [search-param (search-param-fn search-param-registry)]
        (is (false? (p/-supports-ordered-index-handles search-param nil nil nil nil)))
        (is (ba/unsupported? (p/-ordered-index-handles search-param nil nil nil nil)))
        (is (ba/unsupported? (p/-ordered-index-handles search-param nil nil nil nil nil)))))))

(deftest ordered-compartment-index-handles-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (doseq [search-param-fn [birth-date-param last-updated-param]]
      (let [search-param (search-param-fn search-param-registry)]
        (is (false? (p/-supports-ordered-compartment-index-handles search-param nil nil)))
        (is (ba/unsupported? (p/-ordered-compartment-index-handles search-param nil nil nil nil nil)))
        (is (ba/unsupported? (p/-ordered-compartment-index-handles search-param nil nil nil nil nil nil)))))))

(defn- lower-bound-instant [date-range-bytes]
  (-> date-range-bytes
      codec-date/lower-bound-bytes
      codec/decode-number
      Instant/ofEpochSecond))

(defn- upper-bound-instant [date-range-bytes]
  (-> date-range-bytes
      codec-date/upper-bound-bytes
      codec/decode-number
      Instant/ofEpochSecond))

(defn- index-entries [search-param linked-compartments hash resource]
  (vec (search-param/index-entries search-param linked-compartments hash resource)))

(deftest index-entries-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (testing "Patient"
      (testing "birthDate"
        (let [patient {:fhir/type :fhir/Patient
                       :id "id-142629"
                       :birthDate #fhir/date #system/date "2020-02-04"}
              hash (hash/generate patient)
              [[_ k0]]
              (index-entries
               (birth-date-param search-param-registry) [] hash patient)]

          (testing "the entry is about both bounds of `2020-02-04`"
            (given (sp-vr-tu/decode-key-human (bb/wrap k0))
              :code := "birthdate"
              :type := "Patient"
              [:v-hash lower-bound-instant] := (Instant/parse "2020-02-04T00:00:00Z")
              [:v-hash upper-bound-instant] := (Instant/parse "2020-02-04T23:59:59Z")
              :id := "id-142629"
              :hash-prefix := (hash/prefix hash)))))

      (testing "death-date"
        (let [patient
              {:fhir/type :fhir/Patient
               :id "id-142629"
               :deceased #fhir/dateTime #system/date-time "2019-11-17T00:14:29+01:00"}
              hash (hash/generate patient)
              [[_ k0]]
              (index-entries
               (sr/get search-param-registry "death-date" "Patient")
               [] hash patient)]

          (testing "the entry is about both bounds of `2019-11-16T23:14:29Z`"
            (given (sp-vr-tu/decode-key-human (bb/wrap k0))
              :code := "death-date"
              :type := "Patient"
              [:v-hash lower-bound-instant] := (Instant/parse "2019-11-16T23:14:29Z")
              [:v-hash upper-bound-instant] := (Instant/parse "2019-11-16T23:14:29Z")
              :id := "id-142629"
              :hash-prefix := (hash/prefix hash))))))

    (testing "Encounter"
      (testing "date"
        (let [encounter
              {:fhir/type :fhir/Encounter :id "id-160224"
               :period
               #fhir/Period
                {:start #fhir/dateTime #system/date-time "2019-11-17T00:14:29+01:00"
                 :end #fhir/dateTime #system/date-time "2019-11-17T00:44:29+01:00"}}
              hash (hash/generate encounter)
              [[_ k0]]
              (index-entries
               (sr/get search-param-registry "date" "Encounter")
               [] hash encounter)]

          (testing "the entry is about the lower bound of the start and the upper
                  bound of the end of the period"
            (given (sp-vr-tu/decode-key-human (bb/wrap k0))
              :code := "date"
              :type := "Encounter"
              [:v-hash lower-bound-instant] := (Instant/parse "2019-11-16T23:14:29Z")
              [:v-hash upper-bound-instant] := (Instant/parse "2019-11-16T23:44:29Z")
              :id := "id-160224"
              :hash-prefix := (hash/prefix hash))))

        (testing "without start"
          (let [encounter
                {:fhir/type :fhir/Encounter :id "id-160224"
                 :period
                 #fhir/Period
                  {:end #fhir/dateTime #system/date-time "2019-11-17"}}
                hash (hash/generate encounter)
                [[_ k0]]
                (index-entries
                 (sr/get search-param-registry "date" "Encounter")
                 [] hash encounter)]

            (testing "the entry is about the min bound as lower bound and the upper bound of the end of the period"
              (given (sp-vr-tu/decode-key-human (bb/wrap k0))
                :code := "date"
                :type := "Encounter"
                [:v-hash lower-bound-instant] := (Instant/parse "0001-01-01T00:00:00Z")
                [:v-hash upper-bound-instant] := (Instant/parse "2019-11-17T23:59:59Z")
                :id := "id-160224"
                :hash-prefix := (hash/prefix hash)))))

        (testing "without end"
          (let [encounter
                {:fhir/type :fhir/Encounter :id "id-160224"
                 :period
                 #fhir/Period
                  {:start #fhir/dateTime #system/date-time "2019-11-17T00:14:29+01:00"}}
                hash (hash/generate encounter)
                [[_ k0]]
                (index-entries
                 (sr/get search-param-registry "date" "Encounter")
                 [] hash encounter)]

            (testing "the entry is about the lower bound of the start and the max upper bound"
              (given (sp-vr-tu/decode-key-human (bb/wrap k0))
                :code := "date"
                :type := "Encounter"
                [:v-hash lower-bound-instant] := (Instant/parse "2019-11-16T23:14:29Z")
                [:v-hash upper-bound-instant] := (Instant/parse "9999-12-31T23:59:59Z")
                :id := "id-160224"
                :hash-prefix := (hash/prefix hash)))))

        (testing "without start and end"
          (let [encounter
                {:fhir/type :fhir/Encounter :id "id-160224"
                 :period #fhir/Period{}}
                hash (hash/generate encounter)
                [[_ k0]]
                (index-entries
                 (sr/get search-param-registry "date" "Encounter")
                 [] hash encounter)]

            (testing "the entry is about the min bound of the start and the max upper bound"
              (given (sp-vr-tu/decode-key-human (bb/wrap k0))
                :code := "date"
                :type := "Encounter"
                [:v-hash lower-bound-instant] := (Instant/parse "0001-01-01T00:00:00Z")
                [:v-hash upper-bound-instant] := (Instant/parse "9999-12-31T23:59:59Z")
                :id := "id-160224"
                :hash-prefix := (hash/prefix hash)))))))

    (testing "DiagnosticReport"
      (testing "issued"
        (let [patient {:fhir/type :fhir/DiagnosticReport
                       :id "id-155607"
                       :issued #fhir/instant #system/date-time "2019-11-17T00:14:29.917+01:00"}
              hash (hash/generate patient)
              [[_ k0]]
              (index-entries
               (sr/get search-param-registry "issued" "DiagnosticReport")
               [] hash patient)]

          (testing "the entry is about both bounds of `2019-11-17T00:14:29.917+01:00`"
            (given (sp-vr-tu/decode-key-human (bb/wrap k0))
              :code := "issued"
              :type := "DiagnosticReport"
              [:v-hash lower-bound-instant] := (Instant/parse "2019-11-16T23:14:29Z")
              [:v-hash upper-bound-instant] := (Instant/parse "2019-11-16T23:14:29Z")
              :id := "id-155607"
              :hash-prefix := (hash/prefix hash))))))

    (testing "FHIRPath evaluation problem"
      (let [resource {:fhir/type :fhir/DiagnosticReport :id "foo"}
            hash (hash/generate resource)]

        (with-redefs [fhir-path/eval (fn [_ _ _] {::anom/category ::anom/fault})]
          (given (search-param/index-entries
                  (sr/get search-param-registry "issued" "DiagnosticReport")
                  [] hash resource)
            ::anom/category := ::anom/fault)))))

  (testing "skip warning"
    (is (nil? (spd/index-entries "" nil)))))
