(ns blaze.db.impl.search-param.number-test
  (:require
   [blaze.anomaly :as ba :refer [when-ok]]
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
   [blaze.db.impl.search-param.number :as spn]
   [blaze.db.impl.search-param.util-spec]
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

(defn probability-param [search-param-registry]
  (sr/get search-param-registry "probability" "RiskAssessment"))

(defn compile-number-value [search-param-registry value]
  (when-ok [values (-> (probability-param search-param-registry)
                       (search-param/compile-values nil [value]))]
    (first values)))

(deftest validate-modifier-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (testing "unknown modifier"
      (given (search-param/validate-modifier
              (probability-param search-param-registry) "unknown")
        ::anom/category := ::anom/incorrect
        ::anom/message := "Unknown modifier `unknown` on search parameter `probability`."))

    (testing "modifier not implemented"
      (given (search-param/validate-modifier
              (probability-param search-param-registry) "missing")
        ::anom/category := ::anom/unsupported
        ::anom/message := "Unsupported modifier `missing` on search parameter `probability`."))))

(deftest compile-value-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (testing "eq"
      (given (compile-number-value search-param-registry "23.4")
        :op := :eq
        :lower-bound := (codec/number 23.35M)
        :upper-bound := (codec/number 23.45M))

      (given (compile-number-value search-param-registry "0.1")
        :op := :eq
        :lower-bound := (codec/number 0.05M)
        :upper-bound := (codec/number 0.15M))

      (given (compile-number-value search-param-registry "0")
        :op := :eq
        :lower-bound := (codec/number -0.5M)
        :upper-bound := (codec/number 0.5M))

      (given (compile-number-value search-param-registry "0.0")
        :op := :eq
        :lower-bound := (codec/number -0.05M)
        :upper-bound := (codec/number 0.05M)))

    (testing "gt lt ge le"
      (doseq [op [:gt :lt :ge :le]]
        (given (compile-number-value search-param-registry (str (name op) "23"))
          :op := op
          :exact-value := (codec/number 23M))

        (given (compile-number-value search-param-registry (str (name op) "0.1"))
          :op := op
          :exact-value := (codec/number 0.1M))))

    (testing "invalid decimal value"
      (given (search-param/compile-values
              (probability-param search-param-registry) nil ["a"])
        ::anom/category := ::anom/incorrect
        ::anom/message := "Error in search parameter `probability`: Invalid decimal value `a`."))

    (testing "unsupported prefix"
      (given (search-param/compile-values
              (probability-param search-param-registry) nil ["ne23"])
        ::anom/category := ::anom/unsupported
        ::anom/message := "Error in search parameter `probability`: Unsupported prefix `ne`."))))

(deftest estimated-scan-size-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (let [search-param (probability-param search-param-registry)]
      (is (ba/unsupported? (p/-estimated-scan-size search-param nil nil nil nil))))))

(deftest ordered-index-handles-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (let [search-param (probability-param search-param-registry)]
      (is (false? (p/-supports-ordered-index-handles search-param nil nil nil nil)))
      (is (ba/unsupported? (p/-ordered-index-handles search-param nil nil nil nil)))
      (is (ba/unsupported? (p/-ordered-index-handles search-param nil nil nil nil nil))))))

(deftest ordered-compartment-index-handles-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (let [search-param (probability-param search-param-registry)]
      (is (false? (p/-supports-ordered-compartment-index-handles search-param nil nil)))
      (is (ba/unsupported? (p/-ordered-compartment-index-handles search-param nil nil nil nil nil)))
      (is (ba/unsupported? (p/-ordered-compartment-index-handles search-param nil nil nil nil nil nil))))))

(defn- index-entries [search-param linked-compartments hash resource]
  (vec (search-param/index-entries search-param linked-compartments hash resource)))

;; ChargeItem.factorOverride has at most one value,
;; RiskAssessment.prediction.probability several.
(deftest index-handles-test
  (with-system-data [{:blaze.db/keys [node] search-param-registry ::dtu/search-param-registry} dtu/config]
    [[[:put {:fhir/type :fhir/ChargeItem :id "0"
             :factorOverride #fhir/decimal 1M}]
      [:put {:fhir/type :fhir/ChargeItem :id "1"
             :factorOverride #fhir/decimal 2M}]
      [:put {:fhir/type :fhir/RiskAssessment :id "0"
             :prediction
             [{:fhir/type :fhir.RiskAssessment/prediction
               :probability #fhir/decimal 0.1M}
              {:fhir/type :fhir.RiskAssessment/prediction
               :probability #fhir/decimal 0.2M}]}]]]

    (with-db [db node]
      (testing "the values of versions with at most one value aren't walked"
        (with-redefs [r-sp-v/first-value-filter
                      (fn [& _] (throw (Exception. "walk-132719")))]
          (let [search-param (sr/get search-param-registry "factor-override" "ChargeItem")
                compiled-values (search-param/compile-values search-param nil ["ge1"])
                tid (codec/tid "ChargeItem")]
            (is (= ["0" "1"] (ih-tu/version-ids (search-param/index-handles search-param db tid nil compiled-values))))
            (is (= ["1"] (ih-tu/version-ids (search-param/index-handles search-param db tid nil compiled-values "1")))))))

      (testing "a version with several values is returned once"
        (let [search-param (probability-param search-param-registry)
              compiled-values (search-param/compile-values search-param nil ["ge0.1"])
              tid (codec/tid "RiskAssessment")]
          (is (= ["0"] (ih-tu/version-ids (search-param/index-handles search-param db tid nil compiled-values)))))))))

(deftest index-entries-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (testing "RiskAssessment probability"
      (let [risk-assessment
            {:fhir/type :fhir/RiskAssessment
             :id "id-163630"
             :prediction
             [{:fhir/type :fhir.RiskAssessment/prediction
               :probability #fhir/decimal 0.9M}]}
            hash (hash/generate risk-assessment)
            [[_ k0] [_ k1]]
            (index-entries
             (sr/get search-param-registry "probability" "RiskAssessment")
             [] hash risk-assessment)]

        (testing "first SearchParamValueResource key is about `value`"
          (given (sp-vr-tu/decode-key-human (bb/wrap k0))
            :code := "probability"
            :type := "RiskAssessment"
            :v-hash := (codec/number 0.9M)
            :id := "id-163630"
            :hash-prefix := (hash/prefix hash)))

        (testing "first ResourceSearchParamValue key is about `value`"
          (given (r-sp-v-tu/decode-key-human (bb/wrap k1))
            :type := "RiskAssessment"
            :id := "id-163630"
            :hash-prefix := (hash/prefix hash)
            :code := "probability"
            :v-hash := (codec/number 0.9M)))))

    (testing "MolecularSequence variant-start"
      (let [risk-assessment
            {:fhir/type :fhir/MolecularSequence
             :id "id-170736"
             :variant
             [{:fhir/type :fhir.MolecularSequence/variant
               :start #fhir/integer 1}]}
            hash (hash/generate risk-assessment)
            [[_ k0] [_ k1]]
            (index-entries
             (sr/get search-param-registry "variant-start" "MolecularSequence")
             [] hash risk-assessment)]

        (testing "first SearchParamValueResource key is about `value`"
          (given (sp-vr-tu/decode-key-human (bb/wrap k0))
            :code := "variant-start"
            :type := "MolecularSequence"
            :v-hash := (codec/number 1M)
            :id := "id-170736"
            :hash-prefix := (hash/prefix hash)))

        (testing "first ResourceSearchParamValue key is about `value`"
          (given (r-sp-v-tu/decode-key-human (bb/wrap k1))
            :type := "MolecularSequence"
            :id := "id-170736"
            :hash-prefix := (hash/prefix hash)
            :code := "variant-start"
            :v-hash := (codec/number 1M)))))

    (testing "FHIRPath evaluation problem"
      (let [resource {:fhir/type :fhir/RiskAssessment :id "foo"}
            hash (hash/generate resource)]

        (with-redefs [fhir-path/eval (fn [_ _ _] {::anom/category ::anom/fault})]
          (given (search-param/index-entries
                  (sr/get search-param-registry "probability" "RiskAssessment")
                  [] hash resource)
            ::anom/category := ::anom/fault)))))

  (testing "skip warning"
    (is (nil? (spn/index-entries "" nil)))))
