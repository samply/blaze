(ns blaze.db.impl.search-param.chained-test
  (:require
   [blaze.anomaly :as ba]
   [blaze.byte-string-spec]
   [blaze.db.impl.codec :as codec]
   [blaze.db.impl.cursor :as cursor]
   [blaze.db.impl.index.index-handle-test-util :as ih-tu]
   [blaze.db.impl.index.resource-search-param-value :as r-sp-v]
   [blaze.db.impl.protocols :as p]
   [blaze.db.impl.search-param :as search-param]
   [blaze.db.impl.search-param-spec]
   [blaze.db.impl.search-param.chained]
   [blaze.db.impl.search-param.chained-spec]
   [blaze.db.impl.search-param.util :as u]
   [blaze.db.impl.search-param.util-spec]
   [blaze.db.search-param-registry :as sr]
   [blaze.db.search-param-registry-spec]
   [blaze.db.test-util :as dtu :refer [with-db with-system-data]]
   [blaze.fhir.hash-spec]
   [blaze.fhir.spec.type :as type]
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

(deftest ordered-compartment-index-handles-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (let [[search-param] (sr/parse search-param-registry "Observation" "patient.gender")]
      (is (false? (p/-supports-ordered-compartment-index-handles search-param nil nil)))
      (is (ba/unsupported? (p/-ordered-compartment-index-handles search-param nil nil nil nil nil)))
      (is (ba/unsupported? (p/-ordered-compartment-index-handles search-param nil nil nil nil nil nil))))))

(def ^:private unsupported-estimation-search-param
  (reify p/SearchParam
    (-estimated-scan-size [_ _ _ _ _]
      (ba/unsupported))))

(deftest estimated-scan-size-test
  (testing "returns all iterators if the estimation stops early"
    (with-system-data [{:blaze.db/keys [node] search-param-registry ::dtu/search-param-registry} dtu/config]
      [(mapv
        (fn [i] [:put {:fhir/type :fhir/Patient :id (str i) :gender #fhir/code "male"}])
        (range 100))]

      (let [[search-param] (sr/parse search-param-registry "Observation" "subject:Patient.gender")
            search-param (assoc search-param :ref-search-param unsupported-estimation-search-param)
            compiled-value (p/-compile-value search-param nil "male")]
        (with-db [db node]
          (is (ba/unsupported? (p/-estimated-scan-size search-param db (codec/tid "Observation") nil compiled-value)))

          (is (zero? (dtu/num-borrowed-iterators db))))))))

(deftest validate-modifier-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (testing "parse fails on unknown modifier"
      (is (not (ba/anomaly? (sr/parse search-param-registry "Observation" "subject:Patient.gender"))))
      (is (ba/anomaly? (sr/parse search-param-registry "Observation" "subject:Patient.unknown"))))

    (let [[search-param] (sr/parse search-param-registry "Observation" "subject:Patient.gender")]
      (testing "unknown chained modifier"
        (given (search-param/validate-modifier search-param "unknown")
          ::anom/category := ::anom/incorrect
          ::anom/message := "Unknown modifier `unknown` on search parameter `gender`."))

      (testing "modifier not implemented"
        (given (search-param/validate-modifier search-param "missing")
          ::anom/category := ::anom/unsupported
          ::anom/message := "Unsupported modifier `missing` on search parameter `gender`.")))

    (let [[search-param] (sr/parse search-param-registry "Observation" "patient.organization")]
      (testing "unknown chained modifier"
        (given (search-param/validate-modifier search-param "unknown")
          ::anom/category := ::anom/incorrect
          ::anom/message := "Unknown modifier `unknown` on search parameter `organization`."))

      (testing "chained modifier not implemented"
        (given (search-param/validate-modifier search-param "missing")
          ::anom/category := ::anom/unsupported
          ::anom/message := "Unsupported modifier `missing` on search parameter `organization`."))

      (testing "implemented chained modifier"
        (is (nil? (search-param/validate-modifier search-param "Organization")))))))

(defn- reference [type id]
  (type/reference {:reference (type/string (str type "/" id))}))

(deftest index-handles-test
  (with-system-data [{:blaze.db/keys [node] search-param-registry ::dtu/search-param-registry} dtu/config]
    [[[:put {:fhir/type :fhir/Practitioner :id "0" :gender #fhir/code "male"}]
      [:put {:fhir/type :fhir/Practitioner :id "1" :gender #fhir/code "male"}]
      [:put {:fhir/type :fhir/Patient :id "0"
             :generalPractitioner [(reference "Practitioner" "0")
                                   (reference "Practitioner" "1")]}]
      [:put {:fhir/type :fhir/Patient :id "1"
             :generalPractitioner [(reference "Practitioner" "1")]}]]]

    (let [[search-param modifier] (sr/parse search-param-registry "Patient" "general-practitioner:Practitioner.gender")
          compiled-values (search-param/compile-values search-param modifier ["male"])
          patient-tid (codec/tid "Patient")]
      (with-db [db node]
        (testing "a resource found through two referenced resources is returned once"
          (is (= ["0" "1"] (sort (ih-tu/version-ids (search-param/index-handles search-param db patient-tid modifier compiled-values))))))

        (testing "starting at each result returns the remaining results"
          (let [ids (ih-tu/version-ids (search-param/index-handles search-param db patient-tid modifier compiled-values))]
            (doseq [[idx start-id] (map-indexed vector ids)]
              (is (= (subvec ids idx)
                     (ih-tu/version-ids (search-param/index-handles search-param db patient-tid modifier compiled-values start-id)))))))))))

(defn- practitioner [id family]
  {:fhir/type :fhir/Practitioner :id id
   :name [(type/human-name {:family (type/string family)})]})

(defn- patient [id & references]
  {:fhir/type :fhir/Patient :id id
   :generalPractitioner (mapv (partial apply reference) references)})

(defn- current-ids
  "Returns the ids of the current versions of `index-handles` of resources of
  type `tid`."
  [db tid index-handles]
  (into [] (comp (u/resource-handle-xf db tid) (map :id)) index-handles))

(deftest index-handles-first-target-test
  (with-system-data [{:blaze.db/keys [node] search-param-registry ::dtu/search-param-registry} dtu/non-referential-integrity-config]
    [[[:put (practitioner "0" "ab")]
      [:put (practitioner "00" "c")]
      [:put (practitioner "1" "a")]
      [:put {:fhir/type :fhir/Organization :id "0"}]
      [:put (patient "0" ["Practitioner" "0"] ["Practitioner" "1"])]
      [:put (patient "1" ["Practitioner" "1"])]
      [:put (patient "2" ["Practitioner" "00"] ["Practitioner" "1"])]
      [:put (patient "3" ["Practitioner" "01"] ["Practitioner" "1"])]
      [:put (patient "4" ["Organization" "0"] ["Practitioner" "1"])]
      [:put (patient "5" ["Practitioner" "0"])]
      [:put (patient "6" ["Practitioner" "00"])]]
     [[:put (patient "5" ["Practitioner" "1"])]]]

    (let [[search-param modifier] (sr/parse search-param-registry "Patient" "general-practitioner:Practitioner.family")
          compiled-values (search-param/compile-values search-param modifier ["a"])
          patient-tid (codec/tid "Patient")]
      (with-db [db node]
        (testing "the outer scan finds practitioner 1 before practitioner 0"
          (testing "a version is returned with its matching target of the smallest id"
            (is (= ["1" "2" "3" "4" "5" "0" "5"]
                   (ih-tu/version-ids (search-param/index-handles search-param db patient-tid modifier compiled-values))))))

        (testing "starting at each result returns the remaining results"
          (let [ids (current-ids db patient-tid (search-param/index-handles search-param db patient-tid modifier compiled-values))]
            (is (= ["1" "2" "3" "4" "5" "0"] ids))
            (doseq [[idx start-id] (map-indexed vector ids)]
              (is (= (subvec ids idx)
                     (current-ids db patient-tid (search-param/index-handles search-param db patient-tid modifier compiled-values start-id)))))))

        (testing "a start resource without a matching target returns nothing"
          (is (empty? (vec (search-param/index-handles search-param db patient-tid modifier compiled-values "6")))))

        (testing "a start resource that doesn't exist returns nothing"
          (is (empty? (vec (search-param/index-handles search-param db patient-tid modifier compiled-values "7")))))

        (is (zero? (dtu/num-borrowed-iterators db)))))))

;; Observation.subject holds at most one reference, Patient.generalPractitioner
;; several.
(deftest index-handles-single-target-test
  (with-system-data [{:blaze.db/keys [node] search-param-registry ::dtu/search-param-registry} dtu/config]
    [[[:put {:fhir/type :fhir/Patient :id "0" :gender #fhir/code "male"}]
      [:put {:fhir/type :fhir/Patient :id "1" :gender #fhir/code "male"}]
      [:put {:fhir/type :fhir/Observation :id "0" :subject (reference "Patient" "1")}]
      [:put {:fhir/type :fhir/Observation :id "1" :subject (reference "Patient" "0")}]
      [:put {:fhir/type :fhir/Observation :id "2" :subject (reference "Patient" "1")}]]]

    (let [[search-param modifier] (sr/parse search-param-registry "Observation" "subject:Patient.gender")
          compiled-values (search-param/compile-values search-param modifier ["male"])
          tid (codec/tid "Observation")]
      (with-db [db node]
        (testing "the references of versions with at most one reference aren't walked"
          (with-redefs [r-sp-v/first-value-filter
                        (fn [& _] (throw (Exception. "walk-101625")))]
            (is (= ["1" "0" "2"] (ih-tu/version-ids (search-param/index-handles search-param db tid modifier compiled-values))))

            (testing "starting at each result returns the remaining results"
              (is (= ["0" "2"] (ih-tu/version-ids (search-param/index-handles search-param db tid modifier compiled-values "0"))))
              (is (= ["2"] (ih-tu/version-ids (search-param/index-handles search-param db tid modifier compiled-values "2")))))))))))

(deftest index-handles-several-values-test
  (with-system-data [{:blaze.db/keys [node] search-param-registry ::dtu/search-param-registry} dtu/config]
    [[[:put (practitioner "0" "b")]
      [:put (practitioner "1" "a")]
      [:put (practitioner "2" "ab")]
      [:put (patient "0" ["Practitioner" "0"] ["Practitioner" "1"])]
      [:put (patient "1" ["Practitioner" "1"])]
      [:put (patient "2" ["Practitioner" "0"] ["Practitioner" "2"])]
      [:put (patient "3" ["Practitioner" "2"])]]]

    (let [[search-param modifier] (sr/parse search-param-registry "Patient" "general-practitioner:Practitioner.family")
          patient-tid (codec/tid "Patient")]
      (with-db [db node]
        (doseq [[values expected-ids] [[["a" "b"] ["0" "1" "2" "3"]]
                                       [["ab" "a"] ["0" "1" "2" "3"]]
                                       [["ab" "b"] ["0" "2" "3"]]]]
          (let [compiled-values (search-param/compile-values search-param modifier values)]
            (testing "a version referencing several matching targets is returned once"
              (is (= expected-ids (sort (ih-tu/version-ids (search-param/index-handles search-param db patient-tid modifier compiled-values))))))

            (testing "starting at each result returns the remaining results"
              (let [ids (current-ids db patient-tid (search-param/index-handles search-param db patient-tid modifier compiled-values))]
                (doseq [[idx start-id] (map-indexed vector ids)]
                  (is (= (subvec ids idx)
                         (current-ids db patient-tid (search-param/index-handles search-param db patient-tid modifier compiled-values start-id)))))))))

        (is (zero? (dtu/num-borrowed-iterators db)))))))

(defn- observation [id & references]
  {:fhir/type :fhir/Observation :id id
   :focus (mapv (partial apply reference) references)})

(deftest index-handles-nested-chain-test
  (with-system-data [{:blaze.db/keys [node] search-param-registry ::dtu/search-param-registry} dtu/config]
    [[[:put (practitioner "0" "a")]
      [:put (practitioner "1" "a")]
      [:put (practitioner "2" "b")]
      [:put (patient "0" ["Practitioner" "0"] ["Practitioner" "1"])]
      [:put (patient "1" ["Practitioner" "2"])]
      [:put (patient "2" ["Practitioner" "1"])]
      [:put (observation "0" ["Patient" "0"] ["Patient" "2"])]
      [:put (observation "1" ["Patient" "1"])]
      [:put (observation "2" ["Patient" "2"])]
      [:put (observation "3" ["Patient" "1"] ["Patient" "0"])]]]

    (let [[search-param modifier] (sr/parse search-param-registry "Observation" "focus:Patient.general-practitioner:Practitioner.family")
          compiled-values (search-param/compile-values search-param modifier ["a"])
          observation-tid (codec/tid "Observation")]
      (with-db [db node]
        (testing "a version referencing several matching targets is returned once"
          (is (= ["0" "2" "3"] (sort (ih-tu/version-ids (search-param/index-handles search-param db observation-tid modifier compiled-values))))))

        (testing "starting at each result returns the remaining results"
          (let [ids (current-ids db observation-tid (search-param/index-handles search-param db observation-tid modifier compiled-values))]
            (doseq [[idx start-id] (map-indexed vector ids)]
              (is (= (subvec ids idx)
                     (current-ids db observation-tid (search-param/index-handles search-param db observation-tid modifier compiled-values start-id)))))))

        (is (zero? (dtu/num-borrowed-iterators db)))))))

(deftest index-handles-modifier-test
  (with-system-data [{:blaze.db/keys [node] search-param-registry ::dtu/search-param-registry} dtu/config]
    [[[:put {:fhir/type :fhir/Library :id "0" :url #fhir/uri "http://example.com/library-121012"}]
      [:put (observation "0" ["Library" "0"])]
      [:put (observation "1" ["Library" "0"])]]]

    (let [[search-param modifier] (sr/parse search-param-registry "Observation" "focus:Library.url:below")
          compiled-values (search-param/compile-values search-param modifier ["http://example.com/library-121012"])
          observation-tid (codec/tid "Observation")]
      (with-db [db node]
        (testing "the modifier belongs to the search param at the end of the chain"
          (is (= "below" modifier))
          (is (= ["0" "1"] (ih-tu/version-ids (search-param/index-handles search-param db observation-tid modifier compiled-values))))
          (is (= ["1"] (ih-tu/version-ids (search-param/index-handles search-param db observation-tid modifier compiled-values "1"))))))))

  (with-system-data [{:blaze.db/keys [node] search-param-registry ::dtu/search-param-registry} dtu/config]
    [[[:put {:fhir/type :fhir/Patient :id "0"
             :generalPractitioner
             [#fhir/Reference{:identifier #fhir/Identifier{:system #fhir/uri "system-162716" :value #fhir/string "value-162721"}}]}]
      [:put {:fhir/type :fhir/Observation :id "0"
             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
      [:put {:fhir/type :fhir/Observation :id "1"
             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

    (let [[search-param modifier] (sr/parse search-param-registry "Observation" "subject:Patient.general-practitioner:identifier")
          compiled-values (search-param/compile-values search-param modifier ["system-162716|value-162721"])
          observation-tid (codec/tid "Observation")]
      (with-db [db node]
        (testing "the identifier modifier belongs to the search param at the end of the chain"
          (is (= "identifier" modifier))
          (is (= ["0" "1"] (ih-tu/version-ids (search-param/index-handles search-param db observation-tid modifier compiled-values))))
          (is (= ["1"] (ih-tu/version-ids (search-param/index-handles search-param db observation-tid modifier compiled-values "1")))))))))

(defn- male-practitioner [id]
  {:fhir/type :fhir/Practitioner :id id :gender #fhir/code "male"})

(deftest index-handles-start-target-long-id-test
  ;; the id size byte of an id with 50 chars is the char 2
  (doseq [k "abcdefgh"
          :let [target-id (str (apply str (repeat 49 \b)) k)
                longer-id (str target-id "2")]]
    (with-system-data [{:blaze.db/keys [node] search-param-registry ::dtu/search-param-registry} dtu/config]
      [[[:put (male-practitioner target-id)]
        [:put (male-practitioner longer-id)]
        [:put (patient "pa" ["Practitioner" target-id])]
        [:put (patient "pb" ["Practitioner" target-id])]
        [:put (patient "pc" ["Practitioner" longer-id])]]]

      (let [[search-param modifier] (sr/parse search-param-registry "Patient" "general-practitioner:Practitioner.gender")
            compiled-values (search-param/compile-values search-param modifier ["male"])
            patient-tid (codec/tid "Patient")]
        (with-db [db node]
          (testing "starting at each result returns the remaining results"
            (let [ids (current-ids db patient-tid (search-param/index-handles search-param db patient-tid modifier compiled-values))]
              (is (= ["pa" "pb" "pc"] (sort ids)))
              (doseq [[idx start-id] (map-indexed vector ids)]
                (is (= (subvec ids idx)
                       (current-ids db patient-tid (search-param/index-handles search-param db patient-tid modifier compiled-values start-id)))))))

          (is (zero? (dtu/num-borrowed-iterators db))))))))

(deftest index-handles-start-resource-long-id-test
  ;; the id size byte of an id with 50 chars is the char 2
  (doseq [k "abcdefgh"
          :let [start-id (str (apply str (repeat 49 \b)) k)
                longer-id (str start-id "2")]]
    (with-system-data [{:blaze.db/keys [node] search-param-registry ::dtu/search-param-registry} dtu/config]
      [[[:put (male-practitioner "0")]
        [:put (patient start-id ["Practitioner" "0"])]
        [:put (patient longer-id ["Practitioner" "0"])]]]

      (let [[search-param modifier] (sr/parse search-param-registry "Patient" "general-practitioner:Practitioner.gender")
            compiled-values (search-param/compile-values search-param modifier ["male"])
            patient-tid (codec/tid "Patient")]
        (with-db [db node]
          (testing "starting at each result returns the remaining results"
            (let [ids (current-ids db patient-tid (search-param/index-handles search-param db patient-tid modifier compiled-values))]
              (is (= [start-id longer-id] (sort ids)))
              (doseq [[idx start-id] (map-indexed vector ids)]
                (is (= (subvec ids idx)
                       (current-ids db patient-tid (search-param/index-handles search-param db patient-tid modifier compiled-values start-id)))))))

          (is (zero? (dtu/num-borrowed-iterators db))))))))

(deftest index-handles-last-updated-test
  ;; the fixed clock of the test system gives all resources the same instant
  (with-system-data [{:blaze.db/keys [node] search-param-registry ::dtu/search-param-registry} dtu/config]
    [[[:put (male-practitioner "1")]
      [:put (male-practitioner "2")]
      [:put (patient "a" ["Practitioner" "1"] ["Practitioner" "2"])]
      [:put (patient "b" ["Practitioner" "2"])]]]

    (let [[search-param modifier] (sr/parse search-param-registry "Patient" "general-practitioner:Practitioner._lastUpdated")
          patient-tid (codec/tid "Patient")]
      (with-db [db node]
        (testing "the scan of _lastUpdated finds targets that don't match"
          (let [compiled-values (search-param/compile-values search-param modifier ["ne1970-01-01T00:00:00Z"])]
            (is (empty? (ih-tu/version-ids (search-param/index-handles search-param db patient-tid modifier compiled-values))))
            (is (empty? (ih-tu/version-ids (search-param/index-handles search-param db patient-tid modifier compiled-values "a"))))
            (is (empty? (ih-tu/version-ids (search-param/ordered-index-handles search-param db patient-tid modifier compiled-values))))

            (testing "the ordered index handles are a cursor collection"
              (is (cursor/cursor-coll? (search-param/ordered-index-handles search-param db patient-tid modifier compiled-values)))
              (is (cursor/cursor-coll? (search-param/ordered-index-handles search-param db patient-tid modifier compiled-values "a"))))))

        (testing "all targets match"
          (let [compiled-values (search-param/compile-values search-param modifier ["eq1970-01-01T00:00:00Z"])]
            (is (= ["a" "b"] (sort (ih-tu/version-ids (search-param/index-handles search-param db patient-tid modifier compiled-values)))))
            (is (= ["a" "b"] (ih-tu/version-ids (search-param/ordered-index-handles search-param db patient-tid modifier compiled-values))))))

        (is (zero? (dtu/num-borrowed-iterators db)))))))

(defn- named-practitioner [id family]
  {:fhir/type :fhir/Practitioner :id id
   :name [(type/human-name {:family (type/string family)})]})

(deftest ordered-index-handles-unsorted-targets-test
  ;; the scan of the name finds the targets in the order of their names, so
  ;; that their reference values aren't sorted
  (with-system-data [{:blaze.db/keys [node] search-param-registry ::dtu/search-param-registry} dtu/config]
    [[[:put (named-practitioner "0" "bb")]
      [:put (named-practitioner "1" "ba")]
      [:put (patient "a" ["Practitioner" "0"])]
      [:put (patient "b" ["Practitioner" "1"])]]]

    (let [[search-param modifier] (sr/parse search-param-registry "Patient" "general-practitioner:Practitioner.name")
          compiled-values (search-param/compile-values search-param modifier ["b"])
          patient-tid (codec/tid "Patient")]
      (with-db [db node]
        (is (= ["a" "b"] (ih-tu/version-ids (search-param/ordered-index-handles search-param db patient-tid modifier compiled-values))))
        (is (= ["b"] (ih-tu/version-ids (search-param/ordered-index-handles search-param db patient-tid modifier compiled-values "b"))))

        (is (zero? (dtu/num-borrowed-iterators db)))))))
