(ns blaze.db.impl.search-param.token-test
  (:require
   [blaze.anomaly :as ba]
   [blaze.byte-buffer :as bb]
   [blaze.coll.core :as coll]
   [blaze.db.api :as d]
   [blaze.db.impl.codec :as codec]
   [blaze.db.impl.cursor :as cursor]
   [blaze.db.impl.cursor-test-util :as ctu]
   [blaze.db.impl.index.index-handle :as ih]
   [blaze.db.impl.index.resource-search-param-value-test-util :as r-sp-v-tu]
   [blaze.db.impl.index.search-param-value-resource-spec]
   [blaze.db.impl.index.search-param-value-resource-test-util :as sp-vr-tu]
   [blaze.db.impl.protocols :as p]
   [blaze.db.impl.search-param :as search-param]
   [blaze.db.impl.search-param-spec]
   [blaze.db.impl.search-param.token :as spt]
   [blaze.db.impl.search-param.token-spec]
   [blaze.db.kv-test-util :as kv-tu]
   [blaze.db.search-param-registry :as sr]
   [blaze.db.search-param-registry-spec]
   [blaze.db.test-util :as dtu :refer [with-db with-system-data]]
   [blaze.fhir-path :as fhir-path]
   [blaze.fhir.hash :as hash]
   [blaze.fhir.hash-spec]
   [blaze.fhir.spec.type :as type]
   [blaze.module.test-util :refer [with-system]]
   [blaze.test-util :as tu :refer [given-thrown satisfies-prop]]
   [clojure.set :as set]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [are deftest is testing]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]
   [cognitect.anomalies :as anom]
   [juxt.iota :refer [given]]
   [taoensso.timbre :as log]))

(st/instrument)
(log/set-min-level! :trace)

(test/use-fixtures :each tu/fixture)

(defn code-param [search-param-registry]
  (sr/get search-param-registry "code" "Observation"))

(deftest code-param-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (given (code-param search-param-registry)
      :name := "code"
      :code := "code"
      :c-hash := (codec/c-hash "code"))))

(defn id-param [search-param-registry]
  (sr/get search-param-registry "_id" "Resource"))

(defn identifier-param [search-param-registry]
  (sr/get search-param-registry "identifier" "Patient"))

(deftest ordered-compartment-index-handles-test
  (testing "id params"
    (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
      (let [search-param (id-param search-param-registry)]
        (is (false? (p/-supports-ordered-compartment-index-handles search-param nil nil)))
        (is (ba/unsupported? (p/-ordered-compartment-index-handles search-param nil nil nil nil nil)))
        (is (ba/unsupported? (p/-ordered-compartment-index-handles search-param nil nil nil nil nil nil))))))

  (testing "identifier params"
    (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
      (let [search-param (identifier-param search-param-registry)]
        (is (false? (p/-supports-ordered-compartment-index-handles search-param nil nil)))
        (is (ba/unsupported? (p/-ordered-compartment-index-handles search-param nil nil nil nil nil)))
        (is (ba/unsupported? (p/-ordered-compartment-index-handles search-param nil nil nil nil nil nil)))))))

;; the start resource of a page always exists, but the scans don't rely on it
(deftest start-resource-not-found-test
  (with-system-data [{:blaze.db/keys [node] search-param-registry ::dtu/search-param-registry} dtu/config]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]
      [:put {:fhir/type :fhir/Observation :id "0"
             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
             :code #fhir/CodeableConcept{:coding [#fhir/Coding{:system #fhir/uri "system-151007" :code #fhir/code "code-151012"}]}}]]]

    (let [search-param (code-param search-param-registry)
          compiled-values (search-param/compile-values search-param nil ["system-151007|code-151012"])
          observation-tid (codec/tid "Observation")
          compartment [(codec/c-hash "Patient") "0"]]
      (with-db [db node]
        (testing "the scan finds the Observation"
          (is (= 1 (count (vec (search-param/index-handles search-param db observation-tid nil compiled-values "0")))))
          (is (= 1 (count (vec (search-param/ordered-compartment-index-handles search-param db compartment observation-tid nil compiled-values "0"))))))

        (testing "the scan returns nothing if the start resource doesn't exist"
          ;; the id - sorts before the id 0
          (is (empty? (vec (search-param/index-handles search-param db observation-tid nil compiled-values "-"))))
          (is (empty? (vec (search-param/ordered-compartment-index-handles search-param db compartment observation-tid nil compiled-values "-")))))))))

(deftest index-handles-several-values-test
  (with-system-data [{:blaze.db/keys [node] search-param-registry ::dtu/search-param-registry} dtu/config]
    [[[:put {:fhir/type :fhir/Observation :id "0"
             :code #fhir/CodeableConcept{:coding [#fhir/Coding{:system #fhir/uri "system-151007" :code #fhir/code "code-b"}]}}]
      [:put {:fhir/type :fhir/Observation :id "1"
             :code #fhir/CodeableConcept{:coding [#fhir/Coding{:system #fhir/uri "system-151007" :code #fhir/code "code-a"}]}}]]]

    (let [search-param (code-param search-param-registry)
          compiled-values (search-param/compile-values search-param nil ["system-151007|code-a" "system-151007|code-b"])
          observation-tid (codec/tid "Observation")
          ids #(mapv ih/id %)]
      (with-db [db node]
        (testing "the index handles are ordered by id"
          (is (= ["0" "1"] (ids (search-param/index-handles search-param db observation-tid nil compiled-values))))
          (is (= ["0" "1"] (ids (search-param/index-handles search-param db observation-tid nil compiled-values "0")))))

        (testing "starting at the second id"
          (is (= ["1"] (ids (search-param/index-handles search-param db observation-tid nil compiled-values "1")))))

        (testing "the ordered index handles reject unsorted values"
          (given-thrown (spt/ordered-index-handles
                         (fn [_] []) (fn [_] []) (rseq compiled-values))
            :clojure.spec.alpha/failure := :instrument)
          (given-thrown (spt/ordered-index-handles
                         db observation-tid (fn [_ _] []) (fn [_ _] [])
                         (rseq compiled-values) "0")
            :clojure.spec.alpha/failure := :instrument))))))

(defn- counting-db
  "Returns `db` with a snapshot counting its iterators in the atom `counts`."
  [db counts]
  (assoc db :snapshot (kv-tu/counting-snapshot (:snapshot db) counts)))

(deftest index-handles-many-values-test
  (with-system-data [{:blaze.db/keys [node] search-param-registry ::dtu/search-param-registry} dtu/config]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]
      [:put {:fhir/type :fhir/Observation :id "0"
             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
             :code #fhir/CodeableConcept{:coding [#fhir/Coding{:system #fhir/uri "system-151007" :code #fhir/code "code-b"}]}}]
      [:put {:fhir/type :fhir/Observation :id "1"
             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
             :code #fhir/CodeableConcept{:coding [#fhir/Coding{:system #fhir/uri "system-151007" :code #fhir/code "code-a"}]}}]]]

    (let [search-param (code-param search-param-registry)
          ;; 1,000 values of which only code-a and code-b have entries
          compiled-values (search-param/compile-values
                           search-param nil
                           (into ["system-151007|code-a" "system-151007|code-b"]
                                 (map #(str "system-151007|code-" %))
                                 (range 998)))
          observation-tid (codec/tid "Observation")
          compartment [(codec/c-hash "Patient") "0"]
          ids #(mapv ih/id %)]
      (with-db [db node]
        (testing "opens one iterator per value with entries and one for the prescan"
          (let [counts (atom {})]
            (is (= ["0" "1"] (ids (search-param/index-handles search-param (counting-db db counts) observation-tid nil compiled-values))))
            (is (= 3 (get-in @counts [:search-param-value-index :iterators])))))

        (testing "with start id, opens no iterator for values without entries at or after the start resource"
          (let [counts (atom {})]
            (is (= ["1"] (ids (search-param/index-handles search-param (counting-db db counts) observation-tid nil compiled-values "1"))))
            (is (= 2 (get-in @counts [:search-param-value-index :iterators])))))

        (testing "in compartment"
          (testing "opens one iterator per value with entries and one for the prescan"
            (let [counts (atom {})]
              (is (= ["0" "1"] (ids (search-param/ordered-compartment-index-handles search-param (counting-db db counts) compartment observation-tid nil compiled-values))))
              (is (= 3 (get-in @counts [:compartment-search-param-value-index :iterators])))))

          (testing "with start id, opens no iterator for values without entries at or after the start resource"
            (let [counts (atom {})]
              (is (= ["1"] (ids (search-param/ordered-compartment-index-handles search-param (counting-db db counts) compartment observation-tid nil compiled-values "1"))))
              (is (= 2 (get-in @counts [:compartment-search-param-value-index :iterators]))))))

        (testing "returns nothing if no value has entries"
          (let [compiled-values (search-param/compile-values search-param nil ["system-151007|code-0" "system-151007|code-1"])]
            (is (empty? (vec (search-param/index-handles search-param db observation-tid nil compiled-values))))
            (is (empty? (vec (search-param/index-handles search-param db observation-tid nil compiled-values "0"))))
            (is (empty? (vec (search-param/ordered-compartment-index-handles search-param db compartment observation-tid nil compiled-values))))))))))

(defn- index-entries [search-param linked-compartments hash resource]
  (vec (search-param/index-entries search-param linked-compartments hash resource)))

(deftest index-entries-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (testing "Observation _id"
      (let [observation
            {:fhir/type :fhir/Observation
             :id "id-161849"}
            hash (hash/generate observation)]

        (testing "ids don't need to be indexed"
          (is (coll/empty? (search-param/index-entries
                            (sr/get search-param-registry "_id" "Observation")
                            [] hash observation))))))

    (testing "Observation _profile"
      (let [observation
            {:fhir/type :fhir/Observation :id "id-165627"
             :meta #fhir/Meta{:profile [#fhir/canonical "uri-091902|2.3.9"]}}
            hash (hash/generate observation)
            [[_ k0] [_ k1] [_ k2] [_ k3] [_ k4] [_ k5] [_ k6] [_ k7]]
            (index-entries (sr/get search-param-registry "_profile" "Observation")
                           [] hash observation)]

        (testing "first SearchParamValueResource key is about `url|version`"
          (given (sp-vr-tu/decode-key-human (bb/wrap k0))
            :code := "_profile"
            :type := "Observation"
            :v-hash := (codec/v-hash "uri-091902|2.3.9")
            :id := "id-165627"
            :hash-prefix := (hash/prefix hash)))

        (testing "first ResourceSearchParamValue key is about `url|version`"
          (given (r-sp-v-tu/decode-key-human (bb/wrap k1))
            :type := "Observation"
            :id := "id-165627"
            :hash-prefix := (hash/prefix hash)
            :code := "_profile"
            :v-hash := (codec/v-hash "uri-091902|2.3.9")))

        (testing "second SearchParamValueResource key is about `url`"
          (given (sp-vr-tu/decode-key-human (bb/wrap k2))
            :code := "_profile:below"
            :type := "Observation"
            :v-hash := (codec/v-hash "uri-091902")
            :id := "id-165627"
            :hash-prefix := (hash/prefix hash)))

        (testing "second ResourceSearchParamValue key is about `url`"
          (given (r-sp-v-tu/decode-key-human (bb/wrap k3))
            :type := "Observation"
            :id := "id-165627"
            :hash-prefix := (hash/prefix hash)
            :code := "_profile:below"
            :v-hash := (codec/v-hash "uri-091902")))

        (testing "third SearchParamValueResource key is about `url|major-version`"
          (given (sp-vr-tu/decode-key-human (bb/wrap k4))
            :code := "_profile:below"
            :type := "Observation"
            :v-hash := (codec/v-hash "uri-091902|2")
            :id := "id-165627"
            :hash-prefix := (hash/prefix hash)))

        (testing "third ResourceSearchParamValue key is about `url|major-version`"
          (given (r-sp-v-tu/decode-key-human (bb/wrap k5))
            :type := "Observation"
            :id := "id-165627"
            :hash-prefix := (hash/prefix hash)
            :code := "_profile:below"
            :v-hash := (codec/v-hash "uri-091902|2")))

        (testing "fourth SearchParamValueResource key is about `url|major-version.minor-version`"
          (given (sp-vr-tu/decode-key-human (bb/wrap k6))
            :code := "_profile:below"
            :type := "Observation"
            :v-hash := (codec/v-hash "uri-091902|2.3")
            :id := "id-165627"
            :hash-prefix := (hash/prefix hash)))

        (testing "fourth ResourceSearchParamValue key is about `url|major-version.minor-version`"
          (given (r-sp-v-tu/decode-key-human (bb/wrap k7))
            :type := "Observation"
            :id := "id-165627"
            :hash-prefix := (hash/prefix hash)
            :code := "_profile:below"
            :v-hash := (codec/v-hash "uri-091902|2.3")))))

    (testing "ValueSet url without version"
      (let [value-set
            {:fhir/type :fhir/ValueSet :id "id-094531"
             :url #fhir/uri "http://example.com/vs-105914"}
            hash (hash/generate value-set)
            entries (into [] (index-entries (sr/get search-param-registry "url" "ValueSet")
                                            [] hash value-set))
            [_ k0] (nth entries 0)
            [_ k1] (nth entries 1)]

        (testing "produces a single exact unversioned url index entry (no below entry)"
          (is (= 2 (count entries))))

        (testing "SearchParamValueResource key is exact unversioned url"
          (given (sp-vr-tu/decode-key-human (bb/wrap k0))
            :code := "url"
            :type := "ValueSet"
            :v-hash := (codec/v-hash "http://example.com/vs-105914")
            :id := "id-094531"
            :hash-prefix := (hash/prefix hash)))

        (testing "ResourceSearchParamValue key is exact unversioned url"
          (given (r-sp-v-tu/decode-key-human (bb/wrap k1))
            :type := "ValueSet"
            :id := "id-094531"
            :hash-prefix := (hash/prefix hash)
            :code := "url"
            :v-hash := (codec/v-hash "http://example.com/vs-105914")))))

    (testing "ValueSet url with version"
      (let [value-set
            {:fhir/type :fhir/ValueSet :id "id-104832"
             :url #fhir/uri "http://example.com/vs-105914"
             :version #fhir/string "1.2.3"}
            hash (hash/generate value-set)
            entries (into [] (index-entries (sr/get search-param-registry "url" "ValueSet")
                                            [] hash value-set))
            [_ k0] (nth entries 0)
            [_ k1] (nth entries 1)]

        (testing "produces a single exact unversioned url index entry, identical to the unversioned case (version handling moved to postprocess)"
          (is (= 2 (count entries))))

        (testing "SearchParamValueResource key is exact unversioned url"
          (given (sp-vr-tu/decode-key-human (bb/wrap k0))
            :code := "url"
            :type := "ValueSet"
            :v-hash := (codec/v-hash "http://example.com/vs-105914")
            :id := "id-104832"
            :hash-prefix := (hash/prefix hash)))

        (testing "ResourceSearchParamValue key is exact unversioned url"
          (given (r-sp-v-tu/decode-key-human (bb/wrap k1))
            :type := "ValueSet"
            :id := "id-104832"
            :hash-prefix := (hash/prefix hash)
            :code := "url"
            :v-hash := (codec/v-hash "http://example.com/vs-105914")))))

    (testing "Observation code"
      (let [observation
            {:fhir/type :fhir/Observation
             :id "id-183201"
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:system #fhir/uri "system-171339"
                  :code #fhir/code "code-171327"}]}}
            hash (hash/generate observation)
            [[_ k0] [_ k1] [_ k2] [_ k3] [_ k4] [_ k5]]
            (index-entries
             (code-param search-param-registry) [] hash observation)]

        (testing "first SearchParamValueResource key is about `code`"
          (given (sp-vr-tu/decode-key-human (bb/wrap k0))
            :code := "code"
            :type := "Observation"
            :v-hash := (codec/v-hash "code-171327")
            :id := "id-183201"
            :hash-prefix := (hash/prefix hash)))

        (testing "first ResourceSearchParamValue key is about `code`"
          (given (r-sp-v-tu/decode-key-human (bb/wrap k1))
            :type := "Observation"
            :id := "id-183201"
            :hash-prefix := (hash/prefix hash)
            :code := "code"
            :v-hash := (codec/v-hash "code-171327")))

        (testing "second SearchParamValueResource key is about `system|`"
          (given (sp-vr-tu/decode-key-human (bb/wrap k2))
            :code := "code"
            :type := "Observation"
            :v-hash := (codec/v-hash "system-171339|")
            :id := "id-183201"
            :hash-prefix := (hash/prefix hash)))

        (testing "second ResourceSearchParamValue key is about `system|`"
          (given (r-sp-v-tu/decode-key-human (bb/wrap k3))
            :type := "Observation"
            :id := "id-183201"
            :hash-prefix := (hash/prefix hash)
            :code := "code"
            :v-hash := (codec/v-hash "system-171339|")))

        (testing "third SearchParamValueResource key is about `system|code`"
          (given (sp-vr-tu/decode-key-human (bb/wrap k4))
            :code := "code"
            :type := "Observation"
            :v-hash := (codec/v-hash "system-171339|code-171327")
            :id := "id-183201"
            :hash-prefix := (hash/prefix hash)))

        (testing "third ResourceSearchParamValue key is about `system|code`"
          (given (r-sp-v-tu/decode-key-human (bb/wrap k5))
            :type := "Observation"
            :id := "id-183201"
            :hash-prefix := (hash/prefix hash)
            :code := "code"
            :v-hash := (codec/v-hash "system-171339|code-171327")))))

    (testing "Observation code without system"
      (let [observation
            {:fhir/type :fhir/Observation
             :id "id-183201"
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:code #fhir/code "code-134035"}]}}
            hash (hash/generate observation)
            [[_ k0] [_ k1] [_ k2] [_ k3]]
            (index-entries
             (code-param search-param-registry) [] hash observation)]

        (testing "first SearchParamValueResource key is about `code`"
          (given (sp-vr-tu/decode-key-human (bb/wrap k0))
            :code := "code"
            :type := "Observation"
            :v-hash := (codec/v-hash "code-134035")
            :id := "id-183201"
            :hash-prefix := (hash/prefix hash)))

        (testing "first ResourceSearchParamValue key is about `code`"
          (given (r-sp-v-tu/decode-key-human (bb/wrap k1))
            :type := "Observation"
            :id := "id-183201"
            :hash-prefix := (hash/prefix hash)
            :code := "code"
            :v-hash := (codec/v-hash "code-134035")))

        (testing "second SearchParamValueResource key is about `|code`"
          (given (sp-vr-tu/decode-key-human (bb/wrap k2))
            :code := "code"
            :type := "Observation"
            :v-hash := (codec/v-hash "|code-134035")
            :id := "id-183201"
            :hash-prefix := (hash/prefix hash)))

        (testing "second ResourceSearchParamValue key is about `|code`"
          (given (r-sp-v-tu/decode-key-human (bb/wrap k3))
            :type := "Observation"
            :id := "id-183201"
            :hash-prefix := (hash/prefix hash)
            :code := "code"
            :v-hash := (codec/v-hash "|code-134035")))))

    (testing "Observation code with system only"
      (let [observation
            {:fhir/type :fhir/Observation
             :id "id-183201"
             :code
             #fhir/CodeableConcept
              {:coding
               [#fhir/Coding
                 {:system #fhir/uri "system-171339"}]}}
            hash (hash/generate observation)
            [[_ k0] [_ k1]]
            (index-entries
             (code-param search-param-registry) [] hash observation)]

        (testing "first SearchParamValueResource key is about `system|`"
          (given (sp-vr-tu/decode-key-human (bb/wrap k0))
            :code := "code"
            :type := "Observation"
            :v-hash := (codec/v-hash "system-171339|")
            :id := "id-183201"
            :hash-prefix := (hash/prefix hash)))

        (testing "first ResourceSearchParamValue key is about `system|`"
          (given (r-sp-v-tu/decode-key-human (bb/wrap k1))
            :type := "Observation"
            :id := "id-183201"
            :hash-prefix := (hash/prefix hash)
            :code := "code"
            :v-hash := (codec/v-hash "system-171339|")))))

    (testing "Patient active"
      (doseq [active [true false]]
        (let [patient
              {:fhir/type :fhir/Patient :id "id-122929"
               :active (type/boolean active)}
              hash (hash/generate patient)
              [[_ k0] [_ k1]]
              (index-entries
               (sr/get search-param-registry "active" "Patient")
               [] hash patient)]

          (testing "first SearchParamValueResource key is about `value`"
            (given (sp-vr-tu/decode-key-human (bb/wrap k0))
              :code := "active"
              :type := "Patient"
              :v-hash := (codec/v-hash (str active))
              :id := "id-122929"
              :hash-prefix := (hash/prefix hash)))

          (testing "first ResourceSearchParamValue key is about `value`"
            (given (r-sp-v-tu/decode-key-human (bb/wrap k1))
              :type := "Patient"
              :id := "id-122929"
              :hash-prefix := (hash/prefix hash)
              :code := "active"
              :v-hash := (codec/v-hash (str active))))))

      (testing "boolean without values doesn't produce index entries"
        (let [patient
              {:fhir/type :fhir/Patient :id "id-122929"
               :active #fhir/boolean{:id "foo"}}
              hash (hash/generate patient)]
          (is (empty? (index-entries
                       (sr/get search-param-registry "active" "Patient")
                       [] hash patient))))))

    (testing "Patient identifier"
      (let [patient
            {:fhir/type :fhir/Patient :id "id-122929"
             :identifier
             [#fhir/Identifier
               {:system #fhir/uri "system-123000"
                :value #fhir/string "value-123005"}]}
            hash (hash/generate patient)
            [[_ k0] [_ k1] [_ k2] [_ k3] [_ k4] [_ k5]]
            (index-entries
             (sr/get search-param-registry "identifier" "Patient")
             [] hash patient)]

        (testing "first SearchParamValueResource key is about `value`"
          (given (sp-vr-tu/decode-key-human (bb/wrap k0))
            :code := "identifier"
            :type := "Patient"
            :v-hash := (codec/v-hash "value-123005")
            :id := "id-122929"
            :hash-prefix := (hash/prefix hash)))

        (testing "first ResourceSearchParamValue key is about `value`"
          (given (r-sp-v-tu/decode-key-human (bb/wrap k1))
            :type := "Patient"
            :id := "id-122929"
            :hash-prefix := (hash/prefix hash)
            :code := "identifier"
            :v-hash := (codec/v-hash "value-123005")))

        (testing "second SearchParamValueResource key is about `system|`"
          (given (sp-vr-tu/decode-key-human (bb/wrap k2))
            :code := "identifier"
            :type := "Patient"
            :v-hash := (codec/v-hash "system-123000|")
            :id := "id-122929"
            :hash-prefix := (hash/prefix hash)))

        (testing "second ResourceSearchParamValue key is about `system|`"
          (given (r-sp-v-tu/decode-key-human (bb/wrap k3))
            :type := "Patient"
            :id := "id-122929"
            :hash-prefix := (hash/prefix hash)
            :code := "identifier"
            :v-hash := (codec/v-hash "system-123000|")))

        (testing "third SearchParamValueResource key is about `system|value`"
          (given (sp-vr-tu/decode-key-human (bb/wrap k4))
            :code := "identifier"
            :type := "Patient"
            :v-hash := (codec/v-hash "system-123000|value-123005")
            :id := "id-122929"
            :hash-prefix := (hash/prefix hash)))

        (testing "third ResourceSearchParamValue key is about `system|value`"
          (given (r-sp-v-tu/decode-key-human (bb/wrap k5))
            :type := "Patient"
            :id := "id-122929"
            :hash-prefix := (hash/prefix hash)
            :code := "identifier"
            :v-hash := (codec/v-hash "system-123000|value-123005")))))

    (testing "Patient identifier without system"
      (let [patient
            {:fhir/type :fhir/Patient :id "id-122929"
             :identifier
             [#fhir/Identifier
               {:value #fhir/string "value-140132"}]}
            hash (hash/generate patient)
            [[_ k0] [_ k1] [_ k2] [_ k3]]
            (index-entries
             (sr/get search-param-registry "identifier" "Patient")
             [] hash patient)]

        (testing "first SearchParamValueResource key is about `value`"
          (given (sp-vr-tu/decode-key-human (bb/wrap k0))
            :code := "identifier"
            :type := "Patient"
            :v-hash := (codec/v-hash "value-140132")
            :id := "id-122929"
            :hash-prefix := (hash/prefix hash)))

        (testing "first ResourceSearchParamValue key is about `value`"
          (given (r-sp-v-tu/decode-key-human (bb/wrap k1))
            :type := "Patient"
            :id := "id-122929"
            :hash-prefix := (hash/prefix hash)
            :code := "identifier"
            :v-hash := (codec/v-hash "value-140132")))

        (testing "third SearchParamValueResource key is about `|value`"
          (given (sp-vr-tu/decode-key-human (bb/wrap k2))
            :code := "identifier"
            :type := "Patient"
            :v-hash := (codec/v-hash "|value-140132")
            :id := "id-122929"
            :hash-prefix := (hash/prefix hash)))

        (testing "third ResourceSearchParamValue key is about `|value`"
          (given (r-sp-v-tu/decode-key-human (bb/wrap k3))
            :type := "Patient"
            :id := "id-122929"
            :hash-prefix := (hash/prefix hash)
            :code := "identifier"
            :v-hash := (codec/v-hash "|value-140132")))))

    (testing "Patient identifier with system only"
      (let [patient
            {:fhir/type :fhir/Patient :id "id-122929"
             :identifier
             [#fhir/Identifier
               {:system #fhir/uri "system-140316"}]}
            hash (hash/generate patient)
            [[_ k0] [_ k1]]
            (index-entries
             (sr/get search-param-registry "identifier" "Patient")
             [] hash patient)]

        (testing "second SearchParamValueResource key is about `system|`"
          (given (sp-vr-tu/decode-key-human (bb/wrap k0))
            :code := "identifier"
            :type := "Patient"
            :v-hash := (codec/v-hash "system-140316|")
            :id := "id-122929"
            :hash-prefix := (hash/prefix hash)))

        (testing "second ResourceSearchParamValue key is about `system|`"
          (given (r-sp-v-tu/decode-key-human (bb/wrap k1))
            :type := "Patient"
            :id := "id-122929"
            :hash-prefix := (hash/prefix hash)
            :code := "identifier"
            :v-hash := (codec/v-hash "system-140316|")))))

    (testing "Patient deceased"
      (testing "no value"
        (let [patient {:fhir/type :fhir/Patient :id "id-142629"}
              hash (hash/generate patient)
              [[_ k0] [_ k1]]
              (index-entries
               (sr/get search-param-registry "deceased" "Patient")
               [] hash patient)]

          (testing "SearchParamValueResource key"
            (given (sp-vr-tu/decode-key-human (bb/wrap k0))
              :code := "deceased"
              :type := "Patient"
              :v-hash := (codec/v-hash "false")
              :id := "id-142629"
              :hash-prefix := (hash/prefix hash)))

          (testing "ResourceSearchParamValue key"
            (given (r-sp-v-tu/decode-key-human (bb/wrap k1))
              :type := "Patient"
              :id := "id-142629"
              :hash-prefix := (hash/prefix hash)
              :code := "deceased"
              :v-hash := (codec/v-hash "false")))))

      (testing "true value"
        (let [patient {:fhir/type :fhir/Patient
                       :id "id-142629"
                       :deceased #fhir/boolean true}
              hash (hash/generate patient)
              [[_ k0] [_ k1]]
              (index-entries
               (sr/get search-param-registry "deceased" "Patient")
               [] hash patient)]

          (testing "SearchParamValueResource key"
            (given (sp-vr-tu/decode-key-human (bb/wrap k0))
              :code := "deceased"
              :type := "Patient"
              :v-hash := (codec/v-hash "true")
              :id := "id-142629"
              :hash-prefix := (hash/prefix hash)))

          (testing "ResourceSearchParamValue key"
            (given (r-sp-v-tu/decode-key-human (bb/wrap k1))
              :type := "Patient"
              :id := "id-142629"
              :hash-prefix := (hash/prefix hash)
              :code := "deceased"
              :v-hash := (codec/v-hash "true")))))

      (testing "dateTime value"
        (let [patient
              {:fhir/type :fhir/Patient
               :id "id-142629"
               :deceased #fhir/dateTime #system/date-time "2019-11-17T00:14:29+01:00"}
              hash (hash/generate patient)
              [[_ k0] [_ k1]]
              (index-entries
               (sr/get search-param-registry "deceased" "Patient")
               [] hash patient)]

          (testing "SearchParamValueResource key"
            (given (sp-vr-tu/decode-key-human (bb/wrap k0))
              :code := "deceased"
              :type := "Patient"
              :v-hash := (codec/v-hash "true")
              :id := "id-142629"
              :hash-prefix := (hash/prefix hash)))

          (testing "ResourceSearchParamValue key"
            (given (r-sp-v-tu/decode-key-human (bb/wrap k1))
              :type := "Patient"
              :id := "id-142629"
              :hash-prefix := (hash/prefix hash)
              :code := "deceased"
              :v-hash := (codec/v-hash "true"))))))

    (testing "Specimen bodysite"
      (let [specimen {:fhir/type :fhir/Specimen
                      :id "id-105153"
                      :collection
                      {:fhir/type :fhir.Specimen/collection
                       :bodySite
                       #fhir/CodeableConcept
                        {:coding
                         [#fhir/Coding
                           {:system #fhir/uri "system-103824"
                            :code #fhir/code "code-103812"}]}}}
            hash (hash/generate specimen)
            [[_ k0] [_ k1] [_ k2] [_ k3] [_ k4] [_ k5]]
            (index-entries
             (sr/get search-param-registry "bodysite" "Specimen")
             [] hash specimen)]

        (testing "first SearchParamValueResource key is about `code`"
          (given (sp-vr-tu/decode-key-human (bb/wrap k0))
            :code := "bodysite"
            :type := "Specimen"
            :v-hash := (codec/v-hash "code-103812")
            :id := "id-105153"
            :hash-prefix := (hash/prefix hash)))

        (testing "first ResourceSearchParamValue key is about `code`"
          (given (r-sp-v-tu/decode-key-human (bb/wrap k1))
            :type := "Specimen"
            :id := "id-105153"
            :hash-prefix := (hash/prefix hash)
            :code := "bodysite"
            :v-hash := (codec/v-hash "code-103812")))

        (testing "second SearchParamValueResource key is about `system|`"
          (given (sp-vr-tu/decode-key-human (bb/wrap k2))
            :code := "bodysite"
            :type := "Specimen"
            :v-hash := (codec/v-hash "system-103824|")
            :id := "id-105153"
            :hash-prefix := (hash/prefix hash)))

        (testing "second ResourceSearchParamValue key is about `system|`"
          (given (r-sp-v-tu/decode-key-human (bb/wrap k3))
            :type := "Specimen"
            :id := "id-105153"
            :hash-prefix := (hash/prefix hash)
            :code := "bodysite"
            :v-hash := (codec/v-hash "system-103824|")))

        (testing "third SearchParamValueResource key is about `system|code`"
          (given (sp-vr-tu/decode-key-human (bb/wrap k4))
            :code := "bodysite"
            :type := "Specimen"
            :v-hash := (codec/v-hash "system-103824|code-103812")
            :id := "id-105153"
            :hash-prefix := (hash/prefix hash)))

        (testing "third ResourceSearchParamValue key is about `system|code`"
          (given (r-sp-v-tu/decode-key-human (bb/wrap k5))
            :type := "Specimen"
            :id := "id-105153"
            :hash-prefix := (hash/prefix hash)
            :code := "bodysite"
            :v-hash := (codec/v-hash "system-103824|code-103812")))))

    (testing "Encounter class"
      (let [specimen
            {:fhir/type :fhir/Encounter :id "id-105153"
             :class
             #fhir/Coding
              {:system #fhir/uri "http://terminology.hl7.org/CodeSystem/v3-ActCode"
               :code #fhir/code "AMB"}}
            hash (hash/generate specimen)
            [[_ k0] [_ k1] [_ k2] [_ k3] [_ k4] [_ k5]]
            (index-entries
             (sr/get search-param-registry "class" "Encounter")
             [] hash specimen)]

        (testing "first SearchParamValueResource key is about `code`"
          (given (sp-vr-tu/decode-key-human (bb/wrap k0))
            :code := "class"
            :type := "Encounter"
            :v-hash := (codec/v-hash "AMB")
            :id := "id-105153"
            :hash-prefix := (hash/prefix hash)))

        (testing "first ResourceSearchParamValue key is about `code`"
          (given (r-sp-v-tu/decode-key-human (bb/wrap k1))
            :type := "Encounter"
            :id := "id-105153"
            :hash-prefix := (hash/prefix hash)
            :code := "class"
            :v-hash := (codec/v-hash "AMB")))

        (testing "second SearchParamValueResource key is about `system|`"
          (given (sp-vr-tu/decode-key-human (bb/wrap k2))
            :code := "class"
            :type := "Encounter"
            :v-hash := (codec/v-hash "http://terminology.hl7.org/CodeSystem/v3-ActCode|")
            :id := "id-105153"
            :hash-prefix := (hash/prefix hash)))

        (testing "second ResourceSearchParamValue key is about `system|`"
          (given (r-sp-v-tu/decode-key-human (bb/wrap k3))
            :type := "Encounter"
            :id := "id-105153"
            :hash-prefix := (hash/prefix hash)
            :code := "class"
            :v-hash := (codec/v-hash "http://terminology.hl7.org/CodeSystem/v3-ActCode|")))

        (testing "third SearchParamValueResource key is about `system|code`"
          (given (sp-vr-tu/decode-key-human (bb/wrap k4))
            :code := "class"
            :type := "Encounter"
            :v-hash := (codec/v-hash "http://terminology.hl7.org/CodeSystem/v3-ActCode|AMB")
            :id := "id-105153"
            :hash-prefix := (hash/prefix hash)))

        (testing "third ResourceSearchParamValue key is about `system|code`"
          (given (r-sp-v-tu/decode-key-human (bb/wrap k5))
            :type := "Encounter"
            :id := "id-105153"
            :hash-prefix := (hash/prefix hash)
            :code := "class"
            :v-hash := (codec/v-hash "http://terminology.hl7.org/CodeSystem/v3-ActCode|AMB")))))

    (testing "ImagingStudy series"
      (let [specimen {:fhir/type :fhir/ImagingStudy
                      :id "id-105153"
                      :series
                      [{:fhir/type :fhir.ImagingStudy/series
                        :uid #fhir/id "1.2.840.99999999.1.59354388.1582528879516"}]}
            hash (hash/generate specimen)
            [[_ k0] [_ k1]]
            (index-entries
             (sr/get search-param-registry "series" "ImagingStudy")
             [] hash specimen)]

        (testing "SearchParamValueResource key is about `id`"
          (given (sp-vr-tu/decode-key-human (bb/wrap k0))
            :code := "series"
            :type := "ImagingStudy"
            :v-hash := (codec/v-hash "1.2.840.99999999.1.59354388.1582528879516")
            :id := "id-105153"
            :hash-prefix := (hash/prefix hash)))

        (testing "ResourceSearchParamValue key"
          (given (r-sp-v-tu/decode-key-human (bb/wrap k1))
            :type := "ImagingStudy"
            :id := "id-105153"
            :hash-prefix := (hash/prefix hash)
            :code := "series"
            :v-hash := (codec/v-hash "1.2.840.99999999.1.59354388.1582528879516")))))

    (testing "CodeSystem version"
      (let [resource {:fhir/type :fhir/CodeSystem
                      :id "id-111846"
                      :version #fhir/string "version-122621"}
            hash (hash/generate resource)
            [[_ k0] [_ k1]]
            (index-entries
             (sr/get search-param-registry "version" "CodeSystem")
             [] hash resource)]

        (testing "SearchParamValueResource key"
          (given (sp-vr-tu/decode-key-human (bb/wrap k0))
            :code := "version"
            :type := "CodeSystem"
            :v-hash := (codec/v-hash "version-122621")
            :id := "id-111846"
            :hash-prefix := (hash/prefix hash)))

        (testing "ResourceSearchParamValue key"
          (given (r-sp-v-tu/decode-key-human (bb/wrap k1))
            :type := "CodeSystem"
            :id := "id-111846"
            :hash-prefix := (hash/prefix hash)
            :code := "version"
            :v-hash := (codec/v-hash "version-122621")))))

    (testing "FHIRPath evaluation problem"
      (let [resource {:fhir/type :fhir/Patient :id "foo"}
            hash (hash/generate resource)]

        (with-redefs [fhir-path/eval (fn [_ _ _] {::anom/category ::anom/fault})]
          (given (search-param/index-entries
                  (sr/get search-param-registry "code" "Observation")
                  [] hash resource)
            ::anom/category := ::anom/fault))))

    (testing "skip warning"
      (is (nil? (spt/index-entries "" nil))))))

(defn subject-param [search-param-registry]
  (sr/get search-param-registry "subject" "Observation"))

(defn patient-param [search-param-registry]
  (sr/get search-param-registry "patient" "Condition"))

(defn compartment-ids [search-param resource]
  (vec (search-param/compartment-ids search-param resource)))

(deftest compartment-ids-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (testing "Observation"
      (let [subject-param (subject-param search-param-registry)]

        (testing "with literal reference"
          (let [observation {:fhir/type :fhir/Observation :id "0"
                             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
            (is (= ["0"] (compartment-ids subject-param observation)))))

        (testing "without reference"
          (let [observation {:fhir/type :fhir/Observation :id "0"}]
            (is (empty? (compartment-ids subject-param observation)))))

        (testing "with reference without reference value"
          (let [observation {:fhir/type :fhir/Observation :id "0"
                             :subject #fhir/Reference{:display #fhir/string "foo"}}]
            (is (empty? (compartment-ids subject-param observation)))))

        (testing "with absolute reference"
          (let [observation {:fhir/type :fhir/Observation :id "0"
                             :subject #fhir/Reference{:reference #fhir/string "http://server.org/Patient/0"}}]
            (is (empty? (compartment-ids subject-param observation)))))))

    (testing "Condition"
      (let [patient-param (patient-param search-param-registry)]

        (testing "with literal reference"
          (let [condition {:fhir/type :fhir/Condition :id "0"
                           :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
            (is (= ["0"] (compartment-ids patient-param condition)))))

        (testing "without reference"
          (let [condition {:fhir/type :fhir/Condition :id "0"}]
            (is (empty? (compartment-ids patient-param condition)))))

        (testing "with reference without reference value"
          (let [condition {:fhir/type :fhir/Condition :id "0"
                           :subject #fhir/Reference{:display #fhir/string "foo"}}]
            (is (empty? (compartment-ids patient-param condition)))))

        (testing "with absolute reference"
          (let [condition {:fhir/type :fhir/Condition :id "0"
                           :subject #fhir/Reference{:reference #fhir/string "http://server.org/Patient/0"}}]
            (is (empty? (compartment-ids patient-param condition)))))))))

(defn profile-param [search-param-registry]
  (sr/get search-param-registry "_profile" "Observation"))

(defn- canonical-url-param [search-param-registry]
  (sr/get search-param-registry "url" "CapabilityStatement"))

(defn- non-canonical-url-param [search-param-registry]
  (sr/get search-param-registry "url" "Subscription"))

(deftest validate-modifier-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (testing "_id"
      (testing "unknown modifier"
        (given (search-param/validate-modifier
                (id-param search-param-registry) "unknown")
          ::anom/category := ::anom/incorrect
          ::anom/message := "Unknown modifier `unknown` on search parameter `_id`.")))

    (testing "identifier"
      (testing "unknown modifier"
        (given (search-param/validate-modifier
                (identifier-param search-param-registry) "unknown")
          ::anom/category := ::anom/incorrect
          ::anom/message := "Unknown modifier `unknown` on search parameter `identifier`."))

      (testing "modifier not implemented"
        (given (search-param/validate-modifier
                (identifier-param search-param-registry) "of-type")
          ::anom/category := ::anom/unsupported
          ::anom/message := "Unsupported modifier `of-type` on search parameter `identifier`.")))

    (testing "uri"
      (testing "unknown modifier"
        (given (search-param/validate-modifier
                (profile-param search-param-registry) "unknown")
          ::anom/category := ::anom/incorrect
          ::anom/message := "Unknown modifier `unknown` on search parameter `_profile`."))

      (testing "modifier not implemented"
        (given (search-param/validate-modifier
                (profile-param search-param-registry) "missing")
          ::anom/category := ::anom/unsupported
          ::anom/message := "Unsupported modifier `missing` on search parameter `_profile`."))

      (testing "implemented modifier"
        (is (nil? (search-param/validate-modifier (profile-param search-param-registry) "below"))))

      (testing "below implemented for canonical-url params"
        (is (nil? (search-param/validate-modifier (canonical-url-param search-param-registry) "below"))))

      (testing "below not implemented for non-canonical url params"
        (given (search-param/validate-modifier (non-canonical-url-param search-param-registry) "below")
          ::anom/category := ::anom/unsupported
          ::anom/message := "Unsupported modifier `below` on search parameter `url`.")))

    (testing "token"
      (testing "unknown modifier"
        (given (search-param/validate-modifier
                (code-param search-param-registry) "unknown")
          ::anom/category := ::anom/incorrect
          ::anom/message := "Unknown modifier `unknown` on search parameter `code`."))

      (testing "modifier not implemented"
        (given (search-param/validate-modifier
                (code-param search-param-registry) "code-text")
          ::anom/category := ::anom/unsupported
          ::anom/message := "Unsupported modifier `code-text` on search parameter `code`.")))

    (testing "reference"
      (testing "unknown modifier"
        (given (search-param/validate-modifier
                (subject-param search-param-registry) "unknown")
          ::anom/category := ::anom/incorrect
          ::anom/message := "Unknown modifier `unknown` on search parameter `subject`."))

      (testing "modifier not implemented"
        (given (search-param/validate-modifier
                (subject-param search-param-registry) "contains")
          ::anom/category := ::anom/unsupported
          ::anom/message := "Unsupported modifier `contains` on search parameter `subject`."))

      (testing "implemented modifier Location"
        (is (nil? (search-param/validate-modifier
                   (subject-param search-param-registry) "Location"))))

      (testing "unknown modifier Organization"
        (given (search-param/validate-modifier
                (subject-param search-param-registry) "Organization")
          ::anom/category := ::anom/incorrect
          ::anom/message := "Unknown modifier `Organization` on search parameter `subject`."))

      (testing "implemented modifier identifier"
        (is (nil? (search-param/validate-modifier (subject-param search-param-registry) "identifier"))))

      (testing "implemented modifier Organization"
        (let [[search-param] (sr/parse search-param-registry "Observation" "performer")]
          (is (nil? (search-param/validate-modifier
                     search-param "Organization"))))))))

(deftest type-modifier-test
  (with-system-data [{:blaze.db/keys [node] search-param-registry ::dtu/search-param-registry} dtu/config]
    [[[:put {:fhir/type :fhir/Practitioner :id "1"}]
      [:put {:fhir/type :fhir/Organization :id "1"}]
      [:put {:fhir/type :fhir/Patient :id "0"
             :generalPractitioner
             [#fhir/Reference{:reference #fhir/string "Practitioner/1"}]}]
      [:put {:fhir/type :fhir/Patient :id "1"
             :generalPractitioner
             [#fhir/Reference{:reference #fhir/string "Organization/1"}]}]]]

    (let [search-param (sr/get search-param-registry "general-practitioner" "Patient")
          patient-tid (codec/tid "Patient")]
      (with-db [db node]
        (doseq [[modifier id] [["Practitioner" "0"] ["Organization" "1"]]]
          (testing (str "with type modifier " modifier)
            (let [compiled-values (search-param/compile-values search-param modifier ["1"])]
              (testing "the compiled value contains the type of the modifier"
                (is (= [(codec/tid-id (codec/tid modifier) "1")] compiled-values)))

              (testing "the scan size is estimated"
                (is (= 1 (search-param/estimated-scan-size search-param db patient-tid modifier compiled-values))))

              (testing "the matcher finds only the patient referencing that type"
                (is (= [id] (mapv :id (into [] (search-param/matcher search-param db modifier compiled-values) (d/type-list db "Patient")))))))))

        (testing "a typed value with the type of the modifier"
          (is (= [(codec/tid-id (codec/tid "Practitioner") "1")]
                 (search-param/compile-values search-param "Practitioner" ["Practitioner/1"]))))

        (testing "values that are neither an id nor a reference of the type of the modifier"
          (doseq [value ["Organization/1" "a_b" "Practitioner/a_b"
                         "Practitioner/1/_history/1"
                         "http://localhost/fhir/Practitioner/1"
                         "urn:uuid:5a8a9d3e-2c3b-4d4f-9b1a-7d6c3e2f1a0b"]]
            (given (search-param/compile-values search-param "Practitioner" [value])
              ::anom/category := ::anom/incorrect
              ::anom/message := (format "Error in search parameter `general-practitioner:Practitioner`: The value `%s` is neither an id nor a reference of the type `Practitioner` of the modifier." value))))

        (testing "without modifier"
          (testing "a value that isn't a valid id compiles to its hash"
            (is (= [(codec/v-hash "a_b")]
                   (search-param/compile-values search-param nil ["a_b"])))))))))

(def ^:private critical-id
  "An id of 50 characters. Its size byte is the character 2."
  (str (apply str (repeat 49 "b")) "1"))

(def ^:private continuing-id
  "An id continuing `critical-id` with the character of its size byte."
  (str critical-id "2"))

(defn- identifier [value]
  (type/identifier {:value (type/string value)}))

(defn- patients-txs
  "Returns the transactions of the patients of #4791. The `variant` changes
  the hash of the critical patient."
  [variant]
  [[[:put {:fhir/type :fhir/Patient :id critical-id
           :gender #fhir/code "male"
           :identifier [(identifier "a1") (identifier "c1")
                        (identifier (str "variant-" variant))]}]
    [:put {:fhir/type :fhir/Patient :id continuing-id
           :gender #fhir/code "female"
           :identifier [(identifier "a1")]}]]])

(defn- concept [code]
  (type/codeable-concept
   {:coding [(type/coding {:system (type/uri "system-174512")
                           :code (type/code code)})]}))

(defn- observations-txs
  "Returns the transactions of the observations of #4791 in the compartment of
  Patient/0. The `variant` changes the hash of the critical observation."
  [variant]
  [[[:put {:fhir/type :fhir/Patient :id "0"}]
    [:put {:fhir/type :fhir/Observation :id critical-id
           :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
           :category [(concept "male")]
           :code (type/codeable-concept
                  {:coding [(type/coding {:system (type/uri "system-174512")
                                          :code #fhir/code "a1"})
                            (type/coding {:system (type/uri "system-174512")
                                          :code #fhir/code "c1"})
                            (type/coding {:system (type/uri "system-174512")
                                          :code (type/code (str "variant-" variant))})]})}]
    [:put {:fhir/type :fhir/Observation :id continuing-id
           :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
           :category [(concept "female")]
           :code (concept "a1")}]]])

(defn- query-ids
  ([db type clauses]
   (into [] (map :id) (d/type-query db type clauses)))
  ([db type clauses start-id]
   (into [] (map :id) (d/type-query db type clauses start-id))))

(defn- compartment-query-ids
  ([db type clauses]
   (into [] (map :id) (d/compartment-query db "Patient" "0" type clauses)))
  ([db type clauses start-id]
   (into [] (map :id) (d/compartment-query db "Patient" "0" type clauses
                                           start-id))))

(deftest critical-ids-test
  (doseq [variant (range 8)]
    (testing (str "variant " variant)
      (testing "type queries"
        (with-system-data [{:blaze.db/keys [node]} dtu/config]
          (patients-txs variant)

          (with-db [db node]
            (are [clauses ids] (= ids (query-ids db "Patient" clauses))
              [["identifier" "a1"]] [critical-id continuing-id]
              [["identifier" "a1"] ["gender" "male"]] [critical-id]
              [["gender" "male"] ["identifier" "a1"]] [critical-id]
              [["identifier" "a1" "c1"]] [critical-id continuing-id])

            (testing "every page starting at a result returns the rest"
              (are [clauses start-id ids] (= ids (query-ids db "Patient" clauses start-id))
                [["identifier" "a1"]] critical-id [critical-id continuing-id]
                [["identifier" "a1"]] continuing-id [continuing-id]
                [["identifier" "a1" "c1"]] critical-id [critical-id continuing-id]
                [["identifier" "a1" "c1"]] continuing-id [continuing-id])))))

      (testing "compartment queries"
        (with-system-data [{:blaze.db/keys [node]} dtu/config]
          (observations-txs variant)

          (with-db [db node]
            (are [clauses ids] (= ids (compartment-query-ids db "Observation" clauses))
              [["code" "system-174512|a1"]] [critical-id continuing-id]
              [["code" "system-174512|a1"] ["category" "system-174512|male"]] [critical-id]
              [["category" "system-174512|male"] ["code" "system-174512|a1"]] [critical-id]
              [["code" "system-174512|a1" "system-174512|c1"]] [critical-id continuing-id])

            (testing "every page starting at a result returns the rest"
              (are [clauses start-id ids] (= ids (compartment-query-ids db "Observation" clauses start-id))
                [["code" "system-174512|a1"]] critical-id [critical-id continuing-id]
                [["code" "system-174512|a1"]] continuing-id [continuing-id]
                [["code" "system-174512|a1" "system-174512|c1"]] critical-id [critical-id continuing-id]
                [["code" "system-174512|a1" "system-174512|c1"]] continuing-id [continuing-id]))))))))

(def ^:private small-id-gen
  (gen/elements ["0" "1" "2" "3" "a" "b" "ab"]))

(deftest id-ordered-index-handles-test
  (testing "returns the existing resources of the ids in id order"
    (satisfies-prop 20
      (prop/for-all [existing (gen/set small-id-gen)
                     deleted (gen/set small-id-gen)
                     ids (gen/vector-distinct small-id-gen {:min-elements 1 :max-elements 5})
                     start-id small-id-gen
                     ops (ctu/ops-gen small-id-gen)]
        (with-system-data [{:blaze.db/keys [node] search-param-registry ::dtu/search-param-registry} dtu/config]
          (cond-> [(into [[:put {:fhir/type :fhir/Patient :id "z"}]]
                         (map #(vector :put {:fhir/type :fhir/Patient :id %}))
                         (into existing deleted))]
            (seq deleted)
            (conj (mapv #(vector :delete "Patient" %) deleted)))

          (let [search-param (id-param search-param-registry)
                tid (codec/tid "Patient")
                expected (sort (filter (set/difference existing deleted) ids))
                result (volatile! false)]
            (with-db [db node]
              (let [coll (p/-ordered-index-handles search-param db tid nil ids)]
                (vreset! result
                         (and (cursor/cursor-coll? coll)
                              (= expected (mapv ih/id (into [] coll)))
                              (= (filter #(<= 0 (compare % start-id)) expected)
                                 (mapv ih/id (into [] (p/-ordered-index-handles search-param db tid nil ids start-id))))
                              (= (ctu/expected-positions expected ops)
                                 (ctu/actual-positions coll ops))))))
            @result))))))

(defn- observation-with-code [id code]
  {:fhir/type :fhir/Observation :id id
   :status #fhir/code "final"
   :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
   :code (type/codeable-concept
          {:coding [(type/coding {:system (type/uri "system-155301")
                                  :code (type/code code)})
                    (type/coding {:system (type/uri "system-155301")
                                  :code (type/code (str "other-" code))})]})})

(def ^:private requested-codes
  "Codes of which some are present and some aren't."
  (mapv #(str "system-155301|code-" %) [1 3 4 9 12]))

(deftest value-order-test
  (with-system-data [{:blaze.db/keys [node]} dtu/config]
    [(into [[:put {:fhir/type :fhir/Patient :id "0"}]]
           (map #(vector :put (observation-with-code (str %) (str "code-" %))))
           (range 8))]

    (with-db [db node]
      (let [type-matcher (d/compile-type-matcher db "Observation" [(into ["code"] requested-codes)])]
        (doseq [codes (take 10 (iterate shuffle requested-codes))
                :let [code-clause (into ["code"] codes)]]
          (testing (str "with codes in order " codes)
            (testing "type queries"
              (are [clauses ids] (= ids (query-ids db "Observation" clauses))
                [code-clause] ["1" "3" "4"]
                [["status" "final"] code-clause] ["1" "3" "4"]
                [code-clause ["status" "final"]] ["1" "3" "4"])

              (testing "with sort clause"
                (is (= #{"1" "3" "4"} (set (query-ids db "Observation" [[:sort "_lastUpdated" :asc] code-clause])))))

              (testing "every page starting at a result returns the rest"
                (are [start-id ids] (= ids (query-ids db "Observation" [["status" "final"] code-clause] start-id))
                  "1" ["1" "3" "4"]
                  "3" ["3" "4"]
                  "4" ["4"]))

              (testing "counting"
                (is (= 3 @(d/count-query db (d/compile-type-query db "Observation" [["status" "final"] code-clause]))))))

            (testing "compartment queries"
              (are [clauses ids] (= ids (compartment-query-ids db "Observation" clauses))
                [code-clause] ["1" "3" "4"]
                [["status" "final"] code-clause] ["1" "3" "4"]))

            (testing "matchers"
              (let [matcher (d/compile-type-matcher db "Observation" [code-clause])]
                (is (= ["1" "3" "4"] (into [] (comp (d/matcher-transducer db matcher) (map :id))
                                           (d/type-list db "Observation"))))
                (is (= ["1" "3" "4"] (into [] (comp (d/matcher-transducer db type-matcher) (map :id))
                                           (d/type-list db "Observation"))))))))))))
