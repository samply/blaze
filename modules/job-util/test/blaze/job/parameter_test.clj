(ns blaze.job.parameter-test
  (:require
   [blaze.fhir.canonical :as canonical]
   [blaze.fhir.spec.type :as type]
   [blaze.fhir.util :as fu]
   [blaze.fhir.util-spec]
   [blaze.job.parameter :as parameter]
   [blaze.job.parameter-spec]
   [blaze.job.parameter.spec]
   [blaze.test-util :as tu]
   [clojure.java.io :as io]
   [clojure.spec.alpha :as s]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [are deftest is testing]]
   [cognitect.anomalies :as anom]
   [juxt.iota :refer [given]])
  (:import
   [java.io File]))

(set! *warn-on-reflection* true)
(st/instrument)

(test/use-fixtures :each tu/fixture)

(def ^:private url
  {:code "url" :type :canonical :required true :short "URL" :definition "The URL."})

(def ^:private color
  {:code "color" :type :code :value-set "Color" :codes ["red" "green" "blue"]
   :default "red" :short "Color" :definition "The color."})

(def ^:private size
  {:code "size" :type :decimal :unit {:code "GiBy" :display "gibibyte"}
   :min 0.5M :max 64M :default 4M :short "Size" :definition "The size."})

(def ^:private max-count
  {:code "max-count" :type :positiveInt :max 10 :short "Max Count" :definition "The max count."})

(def ^:private description
  {:id "foo" :name "Foo" :parameters [url color size max-count]})

(deftest read-description-test
  (with-redefs [io/resource (let [resource io/resource]
                              (fn [name]
                                (if (= "description.edn" name)
                                  (doto (File/createTempFile "description" ".edn")
                                    (spit (pr-str {:id "foo" :name "Foo"
                                                   :parameters
                                                   [(-> (assoc color :value-set "Database")
                                                        (dissoc :codes))
                                                    size]})))
                                  (resource name))))]
    (given (parameter/read-description "description.edn")
      :id := "foo"
      :name := "Foo"
      [:parameters count] := 2
      [:parameters 0 :codes] := ["index" "transaction" "resource"]
      [:parameters 1] := size)))

(deftest description-spec-test
  (is (s/valid? ::parameter/description description))

  (are [param] (not (s/valid? ::parameter/description (assoc description :parameters [param])))
    (assoc size :maximum 1M)
    (assoc-in size [:unit :name] "foo")
    (assoc max-count :unit {:code "s" :display "seconds"})
    (dissoc color :value-set)
    (assoc url :value-set "Color")
    (assoc url :type :string)
    (dissoc url :definition)))

(deftest value-spec-test
  (testing "canonical"
    (are [value] (s/valid? (parameter/value-spec description "url") value)
      "http://hl7.org/fhir/SearchParameter/Resource-profile"
      "urn:uuid:53fefa32-fcbb-4ff8-8a92-55ee120877b7")

    (are [value] (not (s/valid? (parameter/value-spec description "url") value))
      "foo"
      "#foo"
      "http:"
      "http://example.com/a b"
      1
      nil))

  (testing "code"
    (are [value] (s/valid? (parameter/value-spec description "color") value)
      "red" "green" "blue")

    (are [value] (not (s/valid? (parameter/value-spec description "color") value))
      "yellow" 1 nil))

  (testing "decimal"
    (are [value] (s/valid? (parameter/value-spec description "size") value)
      0.5M 1M 64M)

    (are [value] (not (s/valid? (parameter/value-spec description "size") value))
      0.4M 64.1M 1 "1" nil))

  (testing "decimal with one or no bound"
    (are [bounds value] (s/valid? (parameter/value-spec (assoc description :parameters [(apply dissoc size bounds)]) "size") value)
      [:min] 0.4M
      [:max] 64.1M
      [:min :max] 0.4M)

    (are [bounds value] (not (s/valid? (parameter/value-spec (assoc description :parameters [(apply dissoc size bounds)]) "size") value))
      [:min] 64.1M
      [:max] 0.4M))

  (testing "positiveInt"
    (are [value] (s/valid? (parameter/value-spec description "max-count") value)
      1 10)

    (are [value] (not (s/valid? (parameter/value-spec description "max-count") value))
      0 11 1M "1" nil)))

(defn- parameters [& nvs]
  (apply fu/parameters nvs))

(deftest param-specs-test
  (let [param-specs (parameter/param-specs description)]
    (testing "valid parameters"
      (is (= {:url "http://example.com" :color "red" :size 1M :max-count 2}
             (fu/coerce-params
              param-specs
              (parameters
               "url" #fhir/canonical "http://example.com"
               "color" #fhir/code "red"
               "size" #fhir/decimal 1M
               "max-count" #fhir/positiveInt 2)))))

    (testing "the message names only the existing bounds and unit"
      (are [param value expectation]
           (= (str "Invalid value for parameter `size`. Should be " expectation ".")
              (::anom/message
               (fu/coerce-params
                (parameter/param-specs (assoc description :parameters [param]))
                (parameters "size" value))))
        (dissoc size :min) #fhir/decimal 65M "a decimal of at most 64 GiBy but was `65`"
        (dissoc size :max) #fhir/decimal 0.4M "a decimal of at least 0.5 GiBy but was `0.4`"
        (dissoc size :min :max :unit) #fhir/decimal{:extension [#fhir/Extension{:url "foo"}]}
        "a decimal but has no value"
        (-> (assoc max-count :code "size") (dissoc :max)) #fhir/positiveInt{:extension [#fhir/Extension{:url "foo"}]}
        "an integer of at least 1 but has no value"
        (assoc max-count :code "size" :min 2) #fhir/positiveInt 1
        "an integer between 2 and 10 but was `1`"))

    (testing "missing required parameter"
      (given (fu/coerce-params param-specs (parameters "color" #fhir/code "red"))
        ::anom/category := ::anom/incorrect
        ::anom/message := "Missing required parameter `url`."))

    (testing "invalid value"
      (given (fu/coerce-params param-specs (parameters "size" #fhir/decimal 65M))
        ::anom/category := ::anom/incorrect
        ::anom/message := "Invalid value for parameter `size`. Should be a decimal between 0.5 and 64 GiBy but was `65`."))

    (testing "other types with a valid plain value are accepted"
      (is (= {:url "http://example.com" :color "red" :max-count 2}
             (fu/coerce-params
              param-specs
              (parameters
               "url" #fhir/uri "http://example.com"
               "color" #fhir/string "red"
               "max-count" #fhir/integer 2)))))

    (testing "other types are named if the value is invalid"
      (given (fu/coerce-params param-specs (parameters "size" #fhir/integer 1))
        ::anom/message := "Invalid value for parameter `size`. Should be of type `decimal` but was of type `integer`."))

    (testing "missing value"
      (given (fu/coerce-params param-specs {:fhir/type :fhir/Parameters
                                            :parameter
                                            [{:fhir/type :fhir.Parameters/parameter
                                              :name #fhir/string "size"}]})
        ::anom/message := "Invalid value for parameter `size`. Should be a decimal between 0.5 and 64 GiBy but has no value."))))

(def ^:private parameter-path "CodeSystem/FooJobParameter")

(defn- input
  ([code value]
   (input (canonical/url parameter-path) code value))
  ([system code value]
   (cond->
    {:fhir/type :fhir.Task/input
     :type (type/codeable-concept
            {:coding [(type/coding {:system (type/uri system) :code (type/code code)})]})}
     value (assoc :value value))))

(defn- job [& inputs]
  {:fhir/type :fhir/Task :id "0" :input (vec inputs)})

(def ^:private url-input
  (input "url" #fhir/canonical "http://example.com"))

(defn- size-quantity [m]
  (type/quantity
   (merge {:value #fhir/decimal 1M
           :system #fhir/uri "http://unitsofmeasure.org"
           :code #fhir/code "GiBy"}
          m)))

(deftest job-params-test
  (testing "only required parameters"
    (is (= {:url "http://example.com"}
           (parameter/job-params description (job url-input)))))

  (testing "all parameters"
    (is (= {:url "http://example.com" :color "green" :size 1M :max-count 2}
           (parameter/job-params
            description
            (job (input "max-count" #fhir/positiveInt 2)
                 (input "size" (size-quantity {}))
                 (input "color" #fhir/code "green")
                 url-input)))))

  (testing "legacy code system"
    (is (= {:url "http://example.com"}
           (parameter/job-params
            description
            (job (input (canonical/old-url parameter-path) "url"
                        #fhir/canonical "http://example.com"))))))

  (testing "inputs of other code systems are ignored"
    (is (= {:url "http://example.com"}
           (parameter/job-params
            description
            (job url-input (input "http://example.com/foo" "url" #fhir/string "bar"))))))

  (testing "missing required parameter"
    (given (parameter/job-params description (job))
      ::anom/category := ::anom/incorrect
      ::anom/message := "Missing required parameter `url`."
      :fhir/issue := "required"
      :fhir.issue/expression := "Task.input"))

  (testing "invalid inputs"
    (are [inputs message]
         (given (parameter/job-params description (apply job url-input inputs))
           ::anom/category := ::anom/incorrect
           ::anom/message := message
           :fhir/issue := "value"
           :fhir.issue/expression := "Task.input")

      [url-input]
      "The parameter `url` is given more than once."

      [(input "siz" (size-quantity {}))]
      "Unknown parameter `siz`. Should be one of `url`, `color`, `size` or `max-count`."

      [(input "color" #fhir/code "yellow")]
      "Invalid value for parameter `color`. Should be one of `red`, `green` or `blue` but was `yellow`."

      [(input "color" #fhir/string "red")]
      "Invalid value for parameter `color`. Should be of type `code` but was of type `string`."

      [(input "color" nil)]
      "Invalid value for parameter `color`. Should be one of `red`, `green` or `blue` but has no value."

      [(input "color" #fhir/code{:extension [#fhir/Extension{:url "foo" :value #fhir/string "bar"}]})]
      "Invalid value for parameter `color`. Should be one of `red`, `green` or `blue` but has no value."

      [(input "size" #fhir/decimal 1M)]
      "Invalid value for parameter `size`. Should be of type `Quantity` but was of type `decimal`."

      [(input "size" (size-quantity {:code #fhir/code "MiBy"}))]
      "Invalid value for parameter `size`. Should have the unit code `GiBy` of the system `http://unitsofmeasure.org`."

      [(input "size" (size-quantity {:system nil}))]
      "Invalid value for parameter `size`. Should have the unit code `GiBy` of the system `http://unitsofmeasure.org`."

      [(input "size" (size-quantity {:value nil}))]
      "Invalid value for parameter `size`. Should be a decimal between 0.5 and 64 GiBy but has no value."

      [(input "size" (size-quantity {:value #fhir/decimal 0.1M}))]
      "Invalid value for parameter `size`. Should be a decimal between 0.5 and 64 GiBy but was `0.1`."

      [(input "max-count" #fhir/positiveInt 11)]
      "Invalid value for parameter `max-count`. Should be an integer between 1 and 10 but was `11`."))

  (testing "non-absolute URL"
    (given (parameter/job-params description (job (input "url" #fhir/canonical "foo")))
      ::anom/message := "Invalid value for parameter `url`. Should be an absolute URL but was `foo`."))

  (testing "partial bounds and single codes"
    (are [param input message]
         (given (parameter/job-params (assoc description :parameters [param]) (job input))
           ::anom/message := message)

      (dissoc size :min)
      (input "size" (size-quantity {:value #fhir/decimal 65M}))
      "Invalid value for parameter `size`. Should be a decimal of at most 64 GiBy but was `65`."

      (dissoc size :max)
      (input "size" (size-quantity {:value #fhir/decimal 0.1M}))
      "Invalid value for parameter `size`. Should be a decimal of at least 0.5 GiBy but was `0.1`."

      (assoc color :codes ["red"])
      (input "color" #fhir/code "blue")
      "Invalid value for parameter `color`. Should be one of `red` but was `blue`.")))

(deftest with-defaults-test
  (is (= {:color "red" :size 4M}
         (parameter/with-defaults description {})))

  (is (= {:color "blue" :size 4M :max-count 2}
         (parameter/with-defaults description {:color "blue" :max-count 2}))))
