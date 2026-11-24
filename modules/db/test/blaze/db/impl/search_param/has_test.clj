(ns blaze.db.impl.search-param.has-test
  (:require
   [blaze.anomaly :as ba]
   [blaze.byte-string-spec]
   [blaze.db.impl.codec :as codec]
   [blaze.db.impl.index.index-handle-test-util :as ih-tu]
   [blaze.db.impl.protocols :as p]
   [blaze.db.impl.search-param :as search-param]
   [blaze.db.impl.search-param-spec]
   [blaze.db.impl.search-param.has]
   [blaze.db.impl.search-param.has-spec]
   [blaze.db.search-param-registry :as sr]
   [blaze.db.search-param-registry-spec]
   [blaze.db.test-util :as dtu :refer [with-db with-system-data]]
   [blaze.fhir.hash-spec]
   [blaze.fhir.spec.type :as type]
   [blaze.module.test-util :refer [with-system]]
   [blaze.test-util :as tu]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [deftest is testing]]
   [taoensso.timbre :as log]))

(st/instrument)
(log/set-min-level! :trace)

(test/use-fixtures :each tu/fixture)

(deftest estimated-scan-size-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (let [search-param (sr/get search-param-registry "_has" "Resource")]
      (is (ba/unsupported? (p/-estimated-scan-size search-param nil nil nil nil))))))

(deftest ordered-index-handles-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (let [search-param (sr/get search-param-registry "_has" "Resource")]
      (is (false? (p/-supports-ordered-index-handles search-param nil nil nil nil)))
      (is (ba/unsupported? (p/-ordered-index-handles search-param nil nil nil nil)))
      (is (ba/unsupported? (p/-ordered-index-handles search-param nil nil nil nil nil))))))

(deftest ordered-compartment-index-handles-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (let [search-param (sr/get search-param-registry "_has" "Resource")]
      (is (false? (p/-supports-ordered-compartment-index-handles search-param nil nil)))
      (is (ba/unsupported? (p/-ordered-compartment-index-handles search-param nil nil nil nil nil)))
      (is (ba/unsupported? (p/-ordered-compartment-index-handles search-param nil nil nil nil nil nil))))))

(deftest validate-modifier-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (testing "unknown modifier is ignored"
      (is (nil? (search-param/validate-modifier
                 (sr/get search-param-registry "_has" "Resource") "unknown"))))))

(defn- observation [id patient-id code]
  {:fhir/type :fhir/Observation :id id
   :subject (type/reference {:reference (type/string (str "Patient/" patient-id))})
   :code (type/codeable-concept {:coding [(type/coding {:code (type/code code)})]})})

(deftest index-handles-test
  (with-system-data [{:blaze.db/keys [node] search-param-registry ::dtu/search-param-registry} dtu/config]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]
      [:put {:fhir/type :fhir/Patient :id "1"}]
      ;; the codes differ from other tests, because the cache of _has is global
      [:put (observation "0" "0" "c")]
      [:put (observation "1" "0" "d")]
      [:put (observation "2" "1" "d")]]]

    (let [search-param (sr/get search-param-registry "_has" "Resource")
          modifier "Observation:patient:code"
          compiled-values (search-param/compile-values search-param modifier ["c" "d"])
          patient-tid (codec/tid "Patient")]
      (with-db [db node]
        (testing "a resource matching both values is returned once"
          (is (= ["0" "1"] (ih-tu/version-ids (search-param/index-handles search-param db patient-tid modifier compiled-values)))))

        (testing "starting at the second patient"
          (is (= ["1"] (ih-tu/version-ids (search-param/index-handles search-param db patient-tid modifier compiled-values "1")))))))))
