(ns blaze.db.impl.search-param.near-test
  (:require
   [blaze.anomaly :as ba :refer [when-ok]]
   [blaze.byte-string-spec]
   [blaze.db.impl.codec :as codec]
   [blaze.db.impl.cursor :as cursor]
   [blaze.db.impl.cursor-test-util :as ctu]
   [blaze.db.impl.index.index-handle :as ih]
   [blaze.db.impl.protocols :as p]
   [blaze.db.impl.search-param :as search-param]
   [blaze.db.impl.search-param-spec]
   [blaze.db.impl.search-param.near :as near]
   [blaze.db.impl.search-param.near.spec]
   [blaze.db.kv-test-util :as kv-tu]
   [blaze.db.search-param-registry :as sr]
   [blaze.db.search-param-registry-spec]
   [blaze.db.test-util :as dtu :refer [with-db with-system-data]]
   [blaze.fhir.hash :as hash]
   [blaze.fhir.hash-spec]
   [blaze.fhir.spec.type :as type]
   [blaze.module.test-util :refer [with-system]]
   [blaze.test-util :as tu :refer [satisfies-prop]]
   [clojure.alpha.spec :as s]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [deftest is testing]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]
   [cognitect.anomalies :as anom]
   [juxt.iota :refer [given]]
   [taoensso.timbre :as log]))

(st/instrument)
(log/set-min-level! :trace)

(test/use-fixtures :each tu/fixture)

(defn- near-param [search-param-registry]
  (sr/get search-param-registry "near" "Location"))

(deftest near-param-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]

    (given (near-param search-param-registry)
      :name := "near"
      :code := "near")))

(deftest validate-modifier-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (testing "unknown modifier"
      (given (search-param/validate-modifier
              (near-param search-param-registry) "unknown")
        ::anom/category := ::anom/incorrect
        ::anom/message := "Unknown modifier `unknown` on search parameter `near`."))))

(defn- compile-near-value [search-param-registry value]
  (when-ok [values (search-param/compile-values (near-param search-param-registry) nil [value])]
    (first values)))

(deftest compile-value-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (testing "With unit km"
      (given (compile-near-value search-param-registry "-83.694810|42.256500|11.20|km")
        :latitude := -83.69481M
        :longitude := 42.2565M
        :distance := 11200M))

    (testing "random input"
      (satisfies-prop 1000
        (prop/for-all [s gen/string]
          (let [val (ba/try-anomaly (compile-near-value search-param-registry s))]
            (or (ba/anomaly? val)
                (s/valid? ::near/compiled-value val))))))

    (testing "With unit m"
      (given (compile-near-value search-param-registry "-83.694810|42.256500|11200|m")
        :latitude := -83.69481M
        :longitude := 42.2565M
        :distance := 11200M))

    (testing "Without unit"
      (given (compile-near-value search-param-registry "-83.694810|42.256500|5")
        :latitude := -83.69481M
        :longitude := 42.2565M
        :distance := 5000M))

    (testing "Without unit and distance"
      (given (compile-near-value search-param-registry "-83.694810|42.256500")
        :latitude := -83.69481M
        :longitude := 42.2565M
        :distance := 1000M)
      (given (compile-near-value search-param-registry "0|0|||")
        :latitude := 0M
        :longitude := 0M
        :distance := 1000M)
      (given (compile-near-value search-param-registry "0|0||mi_us") ; works as missing dist ignores unit
        :latitude := 0M
        :longitude := 0M
        :distance := 1000M))

    (testing "coordinates are rounded to 8 decimal places"
      (given (compile-near-value search-param-registry "51.507220005|-0.127499994999")
        :latitude := 51.50722001M
        :longitude := -0.12749999M)
      (given (compile-near-value search-param-registry "5E-9|4E-9")
        :latitude := 1E-8M
        [:longitude zero?] := true))

    (testing "coordinates with extreme exponents are zero"
      (doseq [value ["1E-10" "1E-100000000" "-1E-2147483647" "0E2147483648"]]
        (testing value
          (given (deref (future (compile-near-value search-param-registry
                                                    (str value "|" value)))
                        5000 ::timeout)
            :latitude := 0M
            :longitude := 0M))))

    (testing "With invalid latitude"
      (given (compile-near-value search-param-registry "")
        ::anom/category := ::anom/incorrect
        ::anom/message := "Error in search parameter `near`: Missing argument `latitude`.")
      (given (compile-near-value search-param-registry "invalid")
        ::anom/category := ::anom/incorrect
        ::anom/message := "Error in search parameter `near`: Error parsing argument `latitude`. Invalid decimal value `invalid`.")
      (given (compile-near-value search-param-registry "90.1|0")
        ::anom/category := ::anom/incorrect
        ::anom/message := "Error in search parameter `near`: Invalid argument `90.1` for latitude, must be between -90.0 and 90.0."))

    (testing "With invalid longitude"
      (given (compile-near-value search-param-registry "0")
        ::anom/category := ::anom/incorrect
        ::anom/message := "Error in search parameter `near`: Missing argument `longitude`.")
      (given (compile-near-value search-param-registry "0|")
        ::anom/category := ::anom/incorrect
        ::anom/message := "Error in search parameter `near`: Missing argument `longitude`.")
      (given (compile-near-value search-param-registry "0|invalid")
        ::anom/category := ::anom/incorrect
        ::anom/message := "Error in search parameter `near`: Error parsing argument `longitude`. Invalid decimal value `invalid`.")
      (given (compile-near-value search-param-registry "0|180.1")
        ::anom/category := ::anom/incorrect
        ::anom/message := "Error in search parameter `near`: Invalid argument `180.1` for longitude, must be between -180.0 and 180.0."))

    (testing "With invalid distance"
      (given (compile-near-value search-param-registry "0|0|a")
        ::anom/category := ::anom/incorrect
        ::anom/message := "Error in search parameter `near`: Error parsing argument `distance`. Invalid decimal value `a`."))

    (testing "With invalid unit"
      (given (compile-near-value search-param-registry "0|0|1||")
        ::anom/category := ::anom/incorrect
        ::anom/message := "Error in search parameter `near`: Unsupported unit `|`. Supported are 'km', 'm'.")
      (given (compile-near-value search-param-registry "0|0|1|mi_us")
        ::anom/category := ::anom/incorrect
        ::anom/message := "Error in search parameter `near`: Unsupported unit `mi_us`. Supported are 'km', 'm'."))))

(deftest match-extension-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (let [search-param (near-param search-param-registry)
          compiled-values (search-param/compile-values
                           search-param nil
                           ["51.50722|-0.12750|900" "51.3397|12.3731|900"])]

      (testing "a location with position gets its minimal distance"
        (given ((p/-match-extension-fn search-param nil compiled-values)
                {:fhir/type :fhir/Location :id "0"
                 :position
                 {:fhir/type :fhir.Location/position
                  :latitude #fhir/decimal 51.3398M
                  :longitude #fhir/decimal 12.3731M}})
          :fhir/type := :fhir/Extension
          :url := "http://hl7.org/fhir/StructureDefinition/location-distance"
          [:value :fhir/type] := :fhir/Distance
          [:value :value :value] :? #(< 11M % 12M)
          [:value :unit] := #fhir/string "m"
          [:value :system] := #fhir/uri "http://unitsofmeasure.org"
          [:value :code] := #fhir/code "m"))

      (testing "a location without position has no match extension"
        (is (nil? ((p/-match-extension-fn search-param nil compiled-values)
                   {:fhir/type :fhir/Location :id "0"}))))

      (testing "a location with incomplete position has no match extension"
        (is (nil? ((p/-match-extension-fn search-param nil compiled-values)
                   {:fhir/type :fhir/Location :id "0"
                    :position
                    {:fhir/type :fhir.Location/position
                     :latitude #fhir/decimal 51.3398M}})))))))

(deftest match-extension-extreme-position-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (let [search-param (near-param search-param-registry)
          match-extension (p/-match-extension-fn
                           search-param nil
                           (search-param/compile-values search-param nil ["1|1"]))
          extension (fn [latitude longitude]
                      (deref (future
                               (match-extension
                                {:fhir/type :fhir/Location :id "0"
                                 :position
                                 {:fhir/type :fhir.Location/position
                                  :latitude (type/decimal (bigdec latitude))
                                  :longitude (type/decimal (bigdec longitude))}}))
                             5000 ::timeout))]

      (testing "coordinates very close to zero are handled like zero"
        (doseq [value ["1E-10" "1E-100000000" "-1E-2147483647" "0E+2147483648"]]
          (testing value
            (is (= (extension "0" "0")
                   (extension value "0")
                   (extension "0" value))))))

      (testing "a location with a coordinate of 1000 degrees or more has no match extension"
        (doseq [value ["1000" "-1000" "1E+400" "1E+100000000" "1E+2147483648"]]
          (testing value
            (is (nil? (extension value "0")))
            (is (nil? (extension "0" value)))))))))

(deftest ordered-compartment-index-handles-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (let [search-param (near-param search-param-registry)]
      (is (false? (p/-supports-ordered-compartment-index-handles search-param nil nil)))
      (is (ba/unsupported? (p/-ordered-compartment-index-handles search-param nil nil nil nil nil)))
      (is (ba/unsupported? (p/-ordered-compartment-index-handles search-param nil nil nil nil nil nil))))))

(defn- index-entries [search-param linked-compartments hash resource]
  (vec (search-param/index-entries search-param linked-compartments hash resource)))

(deftest index-entries-test
  (with-system [{search-param-registry ::dtu/search-param-registry} dtu/search-param-registry-config]
    (let [location {:fhir/type :fhir/Location :id "id-140855"}
          hash (hash/generate location)]
      (is (empty? (index-entries
                   (near-param search-param-registry) [] hash location))))))

(def ^:private small-id-gen
  (gen/elements ["0" "1" "2" "3" "a" "b" "ab"]))

(defn- location [id place]
  (cond-> {:fhir/type :fhir/Location :id id}
    (not= :none place)
    (assoc :position
           {:fhir/type :fhir.Location/position
            :latitude (if (= :near place) #fhir/decimal 51.3398M #fhir/decimal 10M)
            :longitude #fhir/decimal 12.3731M})))

(deftest ordered-index-handles-test
  (testing "returns the current versions of the locations near in id order"
    (satisfies-prop 20
      (prop/for-all [first-places (gen/map small-id-gen (gen/elements [:near :far :none]))
                     current-places (gen/map small-id-gen (gen/elements [:near :far :none]))
                     deleted (gen/set small-id-gen)
                     start-id small-id-gen
                     ops (ctu/ops-gen small-id-gen)]
        (with-system-data [{:blaze.db/keys [node] search-param-registry ::dtu/search-param-registry} dtu/config]
          (cond-> [[[:put {:fhir/type :fhir/Patient :id "0"}]
                    [:put {:fhir/type :fhir/Patient :id "z"}]]]
            (seq first-places)
            (conj (mapv (fn [[id place]] [:put (location id place)]) first-places))
            (seq current-places)
            (conj (mapv (fn [[id place]] [:put (location id place)]) current-places))
            (seq deleted)
            (conj (mapv #(vector :delete "Location" %) deleted)))

          (let [search-param (near-param search-param-registry)
                compiled-values (search-param/compile-values search-param nil ["51.3397|12.3731|900"])
                tid (codec/tid "Location")
                places (merge first-places current-places)
                expected (sort (keep (fn [[id place]]
                                       (when (and (= :near place) (not (deleted id)))
                                         id))
                                     places))
                result (volatile! false)]
            (with-db [db node]
              (let [coll (p/-ordered-index-handles search-param db tid nil compiled-values)]
                (vreset! result
                         (and (cursor/cursor-coll? coll)
                              (= expected (mapv ih/id (into [] coll)))
                              (= (filter #(<= 0 (compare % start-id)) expected)
                                 (mapv ih/id (into [] (p/-ordered-index-handles search-param db tid nil compiled-values start-id))))
                              (= (ctu/expected-positions expected ops)
                                 (ctu/actual-positions coll ops))
                              (zero? (dtu/num-borrowed-iterators db))))))
            @result))))))

(deftest ordered-index-handles-open-failure-test
  (testing "a leaf whose seek fails closes its iterators"
    (with-system-data [{:blaze.db/keys [node] search-param-registry ::dtu/search-param-registry} dtu/config]
      [[[:put (location "0" :near)]]]

      (let [search-param (near-param search-param-registry)
            compiled-values (search-param/compile-values search-param nil ["51.3397|12.3731|900"])
            tid (codec/tid "Location")]
        (with-db [db node]
          (let [failing-db (assoc db :snapshot (kv-tu/failing-seek-snapshot (:snapshot db) :resource-as-of-index))]
            (is (thrown-with-msg? Exception #"seek failed"
                                  (into [] (p/-ordered-index-handles search-param failing-db tid nil compiled-values))))
            (is (thrown-with-msg? Exception #"seek failed"
                                  (into [] (p/-ordered-index-handles search-param failing-db tid nil compiled-values "0"))))
            (is (zero? (dtu/num-borrowed-iterators db)))))))))

(deftest ordered-index-handles-t-test
  (with-system-data [{:blaze.db/keys [node] search-param-registry ::dtu/search-param-registry} dtu/config]
    [[[:put (location "0" :near)]
      [:put (location "1" :near)]]
     [[:put (location "0" :far)]]
     [[:put (location "2" :near)]]]

    (let [search-param (near-param search-param-registry)
          compiled-values (search-param/compile-values search-param nil ["51.3397|12.3731|900"])
          tid (codec/tid "Location")
          ids #(mapv ih/id (into [] (p/-ordered-index-handles search-param % tid nil compiled-values)))]
      (testing "an older database value sees the versions of its t"
        (with-db [db node 1]
          (is (= ["0" "1"] (ids db)))))

      (testing "the current database value"
        (with-db [db node]
          (is (= ["1" "2"] (ids db)))

          (testing "since t sees only the resources changed after it"
            (is (= ["2"] (ids (assoc db :since-t 2))))))))))
