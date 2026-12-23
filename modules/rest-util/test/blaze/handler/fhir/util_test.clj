(ns blaze.handler.fhir.util-test
  (:require
   [blaze.anomaly :as ba]
   [blaze.async.comp :as ac]
   [blaze.db.api :as d]
   [blaze.db.api-stub :as api-stub :refer [with-db with-system-data]]
   [blaze.fhir.spec.generators :as fg]
   [blaze.fhir.spec.type :as type]
   [blaze.fhir.util :as fu]
   [blaze.handler.fhir.util :as fhir-util]
   [blaze.handler.fhir.util-spec]
   [blaze.handler.util :as handler-util]
   [blaze.module.test-util :refer [with-system]]
   [blaze.test-util :as tu :refer [given-failed-future satisfies-prop]]
   [clojure.set :as set]
   [clojure.spec.alpha :as s]
   [clojure.spec.test.alpha :as st]
   [clojure.string :as str]
   [clojure.test :as test :refer [are deftest is testing]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]
   [cognitect.anomalies :as anom]
   [java-time.api :as time]
   [juxt.iota :refer [given]]
   [reitit.core :as reitit]
   [reitit.ring]
   [ring.util.response :as ring])
  (:import
   [java.time Instant ZoneOffset]
   [java.time.format DateTimeFormatter]
   [java.time.temporal ChronoUnit]))

(set! *warn-on-reflection* true)
(st/instrument)

(test/use-fixtures :each tu/fixture)

(deftest t-test
  (testing "no query param"
    (is (nil? (fhir-util/t {}))))

  (testing "invalid query param"
    (are [t] (nil? (fhir-util/t {"__t" t}))
      "<invalid>"
      "-1"
      ""))

  (testing "valid query param"
    (are [v t] (= t (fhir-util/t {"__t" v}))
      "1" 1
      ["<invalid>" "2"] 2
      ["3" "4"] 3)))

(deftest page-size-test
  (testing "no query param"
    (is (= 50 (fhir-util/page-size {}))))

  (testing "invalid query param"
    (are [size] (= 50 (fhir-util/page-size {"_count" size}))
      "<invalid>"
      "-1"
      ""))

  (testing "valid query param"
    (are [v size] (= size (fhir-util/page-size {"_count" v}))
      "0" 0
      "1" 1
      "50" 50
      "500" 500
      "1000" 1000
      "10000" 10000
      ["<invalid>" "2"] 2
      ["0" "1"] 0
      ["3" "4"] 3))

  (testing "10000 is the maximum"
    (is (= 10000 (fhir-util/page-size {"_count" "10001"})))))

(deftest page-offset-test
  (testing "no query param"
    (is (zero? (fhir-util/page-offset {}))))

  (testing "invalid query param"
    (are [offset] (zero? (fhir-util/page-offset {"__page-offset" offset}))
      "<invalid>"
      "-1"
      ""))

  (testing "valid query param"
    (are [v offset] (= offset (fhir-util/page-offset {"__page-offset" v}))
      "0" 0
      "1" 1
      "10" 10
      "100" 100
      "1000" 1000
      ["<invalid>" "2"] 2
      ["0" "1"] 0
      ["3" "4"] 3)))

(deftest page-type-test
  (testing "no query param"
    (is (nil? (fhir-util/page-type {}))))

  (testing "invalid query param"
    (are [type] (nil? (fhir-util/page-type {"__page-type" type}))
      "<invalid>"
      ""))

  (testing "valid query param"
    (are [v type] (= type (fhir-util/page-type {"__page-type" v}))
      "A" "A"
      ["<invalid>" "A"] "A"
      ["A" "B"] "A")))

(deftest page-id-test
  (testing "no query param"
    (is (nil? (fhir-util/page-id {}))))

  (testing "invalid query param"
    (are [id] (nil? (fhir-util/page-id {"__page-id" id}))
      "<invalid>"
      ""))

  (testing "valid query param"
    (are [v id] (= id (fhir-util/page-id {"__page-id" v}))
      "0" "0"
      ["<invalid>" "a"] "a"
      ["A" "b"] "A")))

(deftest page-id-stack-test
  (testing "no query param"
    (is (= [] (fhir-util/page-id-stack {}))))

  (testing "single id"
    (is (= ["0"] (fhir-util/page-id-stack {"__page-id-stack" "0"}))))

  (testing "vector of ids"
    (is (= ["0" "1"] (fhir-util/page-id-stack {"__page-id-stack" ["0" "1"]}))))

  (testing "an empty string represents the first page"
    (is (= [""] (fhir-util/page-id-stack {"__page-id-stack" [""]})))
    (is (= ["" "1"] (fhir-util/page-id-stack {"__page-id-stack" ["" "1"]}))))

  (testing "type qualified ids are used by the system-level search"
    (is (= ["Patient/0"] (fhir-util/page-id-stack {"__page-id-stack" ["Patient/0"]})))
    (is (= ["" "Patient/0" "Observation/1"]
           (fhir-util/page-id-stack {"__page-id-stack" ["" "Patient/0" "Observation/1"]}))))

  (testing "an invalid entry yields an empty stack"
    (are [v] (= [] (fhir-util/page-id-stack {"__page-id-stack" v}))
      "<invalid>"
      ["0" "<invalid>"]
      "<invalid>/0"
      "Patient/<invalid>"
      "Patient/")))

(def comma-with-spaces-gen
  (let [spaces #(apply str (repeat % " "))]
    (gen/let [pre (gen/choose 0 5)
              post (gen/choose 0 5)]
      (str (spaces pre) "," (spaces post)))))

(def fields-gen
  (gen/let [fields (gen/vector (gen/such-that (comp not empty?) gen/string-alphanumeric) 1 10)
            separators (gen/vector comma-with-spaces-gen (dec (count fields)))]
    {:vector (mapv keyword fields)
     :string (str/join (cons (first fields) (interleave separators (rest fields))))}))

(deftest summary-test
  (testing "no query param"
    (is (= :complete (fhir-util/summary {}))))

  (testing "non true query param"
    (are [summary] (= :complete (fhir-util/summary {"_summary" summary}))
      "<invalid>"
      ["<invalid>" "<invalid>"]
      "false"
      ["false" "false"]
      "data"
      "text"
      "count"))

  (testing "true query param"
    (are [summary] (= :summary (fhir-util/summary {"_summary" summary}))
      "true"
      ["<invalid>" "true"]
      ["false" "true"]
      ["true" "false"])))

(deftest elements-test
  (testing "_elements is not present"
    (are [x] (empty? (fhir-util/elements x))
      nil
      {}))

  (testing "_elements is present"
    (satisfies-prop 100
      (prop/for-all [fields (gen/vector fields-gen)]
        (let [values (mapv :string fields)
              values (cond
                       (< 1 (count values)) values
                       (empty? values) ""
                       :else (first values))
              query-params {"_elements" values}]
          (= (set (fhir-util/elements query-params))
             (apply set/union (map (comp set :vector) fields))))))))

(deftest since-test
  (testing "no query param"
    (is (nil? (fhir-util/since {}))))

  (testing "invalid query param"
    (are [t] (nil? (fhir-util/since {"_since" t}))
      "<invalid>"
      "-1"
      ""))

  (testing "valid query param"
    (are [v t] (= t (fhir-util/since {"_since" v}))
      "2015-02-07T13:28:17+02:00" (Instant/ofEpochSecond 1423308497)
      ["<invalid>" "2015-02-07T13:28:17+02:00"] (Instant/ofEpochSecond 1423308497)
      ["2015-02-07T13:28:17+02:00" "2015-02-07T13:28:17Z"] (Instant/ofEpochSecond 1423308497))))

(deftest date-test
  (testing "missing"
    (are [query-params] (nil? (fhir-util/date query-params "start"))
      nil
      {}
      {"end" "2024"}))

  (testing "invalid"
    (given (fhir-util/date {"start" "invalid"} "start")
      ::anom/category := ::anom/incorrect
      ::anom/message := "The value `invalid` of the query param `start` is no valid date."))

  (testing "valid"
    (satisfies-prop 1000
      (prop/for-all [name gen/string-alphanumeric
                     value fg/date-value]
        (let [query-params {name (str value)}]
          (= value (fhir-util/date query-params name)))))))

(def router
  (reitit/router
   [[""
     {}
     ["/Patient" {:name :Patient/type}]
     ["/Patient/{id}" {:name :Patient/instance}]
     ["/Patient/{id}/_history/{vid}" {:name :Patient/versioned-instance}]]]
   {:syntax :bracket
    :path "/fhir"}))

(def context
  {:blaze/base-url "http://localhost:8080"
   ::reitit/router router})

(deftest type-url-test
  (is (= "http://localhost:8080/fhir/Patient"
         (fhir-util/type-url context "Patient"))))

(deftest instance-url-test
  (is (= "http://localhost:8080/fhir/Patient/0"
         (fhir-util/instance-url context "Patient" "0"))))

(deftest versioned-instance-url-test
  (is (= "http://localhost:8080/fhir/Patient/0/_history/1"
         (fhir-util/versioned-instance-url context "Patient" "0" "1"))))

(deftest last-modified-test
  (testing "the day always has two digits"
    (are [instant s] (= s (fhir-util/last-modified {:blaze.db/t 1 :blaze.db.tx/instant (Instant/parse instant)}))
      "1970-01-01T00:00:00Z" "Thu, 01 Jan 1970 00:00:00 GMT"
      "2026-12-09T23:59:59.999Z" "Wed, 09 Dec 2026 23:59:59 GMT"
      "2026-12-22T09:03:22Z" "Tue, 22 Dec 2026 09:03:22 GMT"))

  (testing "can be parsed back to the instant with a precision of one second"
    (satisfies-prop 1000
      (prop/for-all [{:blaze.db.tx/keys [instant] :as tx} (s/gen :blaze.db/tx)]
        (= (.truncatedTo ^Instant instant ChronoUnit/SECONDS)
           (->> (fhir-util/last-modified tx)
                (.parse DateTimeFormatter/RFC_1123_DATE_TIME)
                (Instant/from)))))))

(deftest etag-test
  (satisfies-prop 1000
    (prop/for-all [{:blaze.db/keys [t] :as tx} (s/gen :blaze.db/tx)]
      (= (format "W/\"%d\"" t) (fhir-util/etag tx)))))

(deftest if-none-match->tags-test
  (testing "works with nil"
    (is (= #{} (fhir-util/if-none-match->tags nil))))

  (testing "examples"
    (are [value tags] (= tags (fhir-util/if-none-match->tags value))
      "W/\"foo\"" #{"foo"}
      "\"foo\"" #{"foo"}
      "W/\"foo\", \"bar\"" #{"foo" "bar"}))

  (testing "works with all input strings"
    (satisfies-prop 10000
      (prop/for-all [s gen/string]
        (let [tags (fhir-util/if-none-match->tags s)]
          (and (set? tags) (every? string? tags)))))))

(deftest pull-test
  (testing "not-found"
    (with-system [{:blaze.db/keys [node]} api-stub/mem-node-config]
      (with-db [db node]
        (given-failed-future (fhir-util/pull db "Patient" "0")
          ::anom/category := ::anom/not-found
          ::anom/message := "Resource `Patient/0` was not found."))))

  (testing "deleted"
    (with-system-data [{:blaze.db/keys [node]} api-stub/mem-node-config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]
       [[:delete "Patient" "0"]]]

      (with-db [db node]
        (given-failed-future (fhir-util/pull db "Patient" "0")
          ::anom/category := ::anom/not-found
          ::anom/message := "Resource `Patient/0` was deleted."
          :http/status := 410
          :http/headers := [["Last-Modified" "Thu, 01 Jan 1970 00:00:00 GMT"]
                            ["ETag" "W/\"2\""]]
          :fhir/issue := "deleted"))))

  (testing "found"
    (with-system-data [{:blaze.db/keys [node]} api-stub/mem-node-config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

      (with-db [db node]
        (given @(fhir-util/pull db "Patient" "0")
          :fhir/type := :fhir/Patient
          :id := "0")))

    (testing "summary variant"
      (with-system-data [{:blaze.db/keys [node]} api-stub/mem-node-config]
        [[[:put {:fhir/type :fhir/CodeSystem :id "0"
                 :url #fhir/uri "system-115910"
                 :version #fhir/string "version-170327"
                 :content #fhir/code "complete"
                 :concept
                 [{:fhir/type :fhir.CodeSystem/concept
                   :code #fhir/code "code-115927"}]}]]]

        (with-db [db node]
          (given @(fhir-util/pull db "CodeSystem" "0" :summary)
            :fhir/type := :fhir/CodeSystem
            :id := "0"
            :concept := nil)))))

  (testing "pull error"
    (with-redefs
     [d/pull (fn [_ _ _] (ac/completed-future (ba/fault)))]
      (with-system-data [{:blaze.db/keys [node]} api-stub/mem-node-config]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

        (with-db [db node]
          (given-failed-future (fhir-util/pull db "Patient" "0")
            ::anom/category := ::anom/fault
            :fhir/issue := "incomplete"))))))

(deftest pull-historic-test
  (testing "not-found"
    (with-system [{:blaze.db/keys [node]} api-stub/mem-node-config]
      (with-db [db node]
        (given-failed-future (fhir-util/pull-historic db "Patient" "0" 0)
          ::anom/category := ::anom/not-found
          ::anom/message := "Resource `Patient/0` with version `0` was not found.")))

    (with-system-data [{:blaze.db/keys [node]} api-stub/mem-node-config]
      [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean false}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]
       [[:delete-history "Patient" "0"]]]

      (with-db [db node]
        (given-failed-future (fhir-util/pull-historic db "Patient" "0" 1)
          ::anom/category := ::anom/not-found
          ::anom/message := "Resource `Patient/0` with version `1` was not found."))))

  (testing "found"
    (with-system-data [{:blaze.db/keys [node]} api-stub/mem-node-config]
      [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean false}]]
       [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

      (testing "version 1"
        (with-db [db node]
          (given @(fhir-util/pull-historic db "Patient" "0" 1)
            :fhir/type := :fhir/Patient
            :id := "0"
            :active := #fhir/boolean false)))

      (testing "version 2"
        (with-db [db node]
          (given @(fhir-util/pull-historic db "Patient" "0" 2)
            :fhir/type := :fhir/Patient
            :id := "0"
            :active := #fhir/boolean true))))

    (testing "summary variant"
      (with-system-data [{:blaze.db/keys [node]} api-stub/mem-node-config]
        [[[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean false
                 :multipleBirth #fhir/boolean true}]]
         [[:put {:fhir/type :fhir/Patient :id "0" :active #fhir/boolean true}]]]

        (with-db [db node]
          (given @(fhir-util/pull-historic db "Patient" "0" 1 :summary)
            :fhir/type := :fhir/Patient
            :id := "0"
            :active := #fhir/boolean false
            :multipleBirth := nil
            [:meta :tag 0 :code] := #fhir/code "SUBSETTED"))))

    (testing "deleted version"
      (with-system-data [{:blaze.db/keys [node]} api-stub/mem-node-config]
        [[[:delete "Patient" "0"]]]

        (with-db [db node]
          (given-failed-future (fhir-util/pull-historic db "Patient" "0" 1)
            ::anom/category := ::anom/not-found
            ::anom/message := "Resource `Patient/0` was deleted in version `1`."
            :http/status := 410
            :http/headers := [["Last-Modified" "Thu, 01 Jan 1970 00:00:00 GMT"]
                              ["ETag" "W/\"1\""]]
            :fhir/issue := "deleted")))))

  (testing "pull error"
    (with-redefs
     [d/pull (fn [_ _ _] (ac/completed-future (ba/fault)))]
      (with-system-data [{:blaze.db/keys [node]} api-stub/mem-node-config]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]]]

        (with-db [db node]
          (given-failed-future (fhir-util/pull-historic db "Patient" "0" 1)
            ::anom/category := ::anom/fault
            :fhir/issue := "incomplete"))))))

(deftest match-type-query-params-test
  (is (= ["Patient" nil] (fhir-util/match-type-query-params "Patient")))
  (is (= ["Patient" ""] (fhir-util/match-type-query-params "Patient?")))
  (is (= ["Patient" "name-164520=value-164527"] (fhir-util/match-type-query-params "Patient?name-164520=value-164527")))

  (are [url] (nil? (fhir-util/match-type-query-params url))
    ""
    "a"
    "0"))

(defn- endpoint [interaction handler]
  {:interaction interaction :handler handler})

(defn- resource-routes [type handler]
  [[(str "/" type)
    {:get (endpoint "search-type" handler)
     :post (endpoint "create" handler)
     :delete (endpoint "conditional-delete-type" handler)}]
   [(str "/" type "/_history")
    {:conflicting true
     :get (endpoint "history-type" handler)}]
   [(str "/" type "/_search")
    {:conflicting true
     :post (endpoint "search-type" handler)}]
   [(str "/" type "/{id}")
    {:conflicting true
     :get (endpoint "read" handler)
     :put (endpoint "update" handler)
     :delete (endpoint "delete" handler)}]
   [(str "/" type "/{id}/_history")
    {:conflicting true
     :get (endpoint "history-instance" handler)
     :delete (endpoint "delete-history" handler)}]
   [(str "/" type "/{id}/_history/{vid}")
    {:conflicting true
     :get (endpoint "vread" handler)
     :delete (endpoint "delete-history-version" handler)}]])

(defn- create-router
  "Returns a router with routes shaped like the ones of the batch router of the
  REST API under `context-path`, all handled by `handler`."
  [context-path handler]
  (reitit.ring/router
   (-> [["/metadata"
         {:interaction "capabilities" :get handler}]
        ["/Measure/$evaluate-measure"
         {:conflicting true :interaction "operation-type-evaluate-measure"
          :get handler :post handler}]
        ["/Measure/{id}/$evaluate-measure"
         {:conflicting true :interaction "operation-instance-evaluate-measure"
          :get handler :post handler}]
        ["/Patient/$match"
         {:conflicting true :interaction "operation-type-match"
          :post handler}]
        ["/Patient/{id}/$everything"
         {:conflicting true :interaction "operation-instance-everything"
          :get handler :post handler}]]
       (into (mapcat #(resource-routes % handler)) ["Measure" "Observation" "Patient"])
       (conj ["/Patient/{id}/{type}"
              {:conflicting true
               :get (endpoint "search-compartment" handler)}]))
   {:path (str context-path) :syntax :bracket}))

(def ^:private entry-router
  (create-router "" (fn [_])))

(defn- strip-routing-info [request]
  (dissoc request :path-params ::reitit/match ::reitit/router))

(defn- batch-handler
  "Returns a batch handler with the routes of `router` under `context-path`.

  The routes call `handler` with requests stripped of routing information, so
  that `handler` gets the requests created from bundle entries."
  [context-path handler]
  (reitit.ring/ring-handler
   (create-router context-path (comp handler strip-routing-info))))

(defn- request-entry [method url]
  {:fhir/type :fhir.Bundle/entry
   :request {:fhir/type :fhir.Bundle.entry/request
             :method (type/code method)
             :url (type/uri url)}})

(deftest validate-entry-test
  (testing "missing request"
    (satisfies-prop 10
      (prop/for-all [idx gen/nat]
        (= (fhir-util/validate-entry entry-router idx {:fhir/type :fhir.Bundle/entry})
           {::anom/category ::anom/incorrect
            ::anom/message "Missing request."
            :fhir/issue "value"
            :fhir.issue/expression (format "Bundle.entry[%d]" idx)}))))

  (testing "missing request URL"
    (satisfies-prop 10
      (prop/for-all [idx gen/nat]
        (= (fhir-util/validate-entry entry-router idx {:fhir/type :fhir.Bundle/entry
                                                       :request {:fhir/type :fhir.Bundle.entry/request}})
           {::anom/category ::anom/incorrect
            ::anom/message "Missing request URL."
            :fhir/issue "value"
            :fhir.issue/expression (format "Bundle.entry[%d].request" idx)}))))

  (testing "missing request method"
    (satisfies-prop 10
      (prop/for-all [idx gen/nat]
        (= (fhir-util/validate-entry entry-router idx {:fhir/type :fhir.Bundle/entry
                                                       :request {:fhir/type :fhir.Bundle.entry/request
                                                                 :url #fhir/uri "foo"}})
           {::anom/category ::anom/incorrect
            ::anom/message "Missing request method."
            :fhir/issue "value"
            :fhir.issue/expression (format "Bundle.entry[%d].request" idx)}))))

  (testing "unknown request method"
    (satisfies-prop 10
      (prop/for-all [method (gen/such-that (complement #{"GET" "HEAD" "POST" "PUT" "DELETE" "PATCH"}) gen/string)
                     idx gen/nat]
        (= (fhir-util/validate-entry entry-router idx {:fhir/type :fhir.Bundle/entry
                                                       :request {:fhir/type :fhir.Bundle.entry/request
                                                                 :method (type/code method)
                                                                 :url #fhir/uri "foo"}})
           {::anom/category ::anom/incorrect
            ::anom/message (format "Unknown request method `%s`." method)
            :fhir/issue "value"
            :fhir.issue/expression (format "Bundle.entry[%d].request.method" idx)}))))

  (testing "unsupported request method"
    (satisfies-prop 10
      (prop/for-all [idx gen/nat]
        (= (fhir-util/validate-entry entry-router idx {:fhir/type :fhir.Bundle/entry
                                                       :request {:fhir/type :fhir.Bundle.entry/request
                                                                 :method #fhir/code "PATCH"
                                                                 :url #fhir/uri "foo"}})
           {::anom/category ::anom/unsupported
            ::anom/message "Unsupported request method `PATCH`."
            :fhir/issue "not-supported"
            :fhir.issue/expression (format "Bundle.entry[%d].request.method" idx)}))))

  (testing "missing request URL type"
    (satisfies-prop 10
      (prop/for-all [url (gen/fmap (partial str "missing-type-") gen/nat)
                     idx gen/nat]
        (= (fhir-util/validate-entry entry-router idx {:fhir/type :fhir.Bundle/entry
                                                       :request {:fhir/type :fhir.Bundle.entry/request
                                                                 :method #fhir/code "GET"
                                                                 :url (type/uri url)}})
           {::anom/category ::anom/incorrect
            ::anom/message (format "Can't parse type from request URL `%s`." url)
            :fhir/issue "value"
            :fhir.issue/expression (format "Bundle.entry[%d].request.url" idx)}))))

  (testing "unknown request URL type"
    (satisfies-prop 10
      (prop/for-all [url (gen/fmap (partial str "UnknownType/") gen/nat)
                     idx gen/nat]
        (= (fhir-util/validate-entry entry-router idx {:fhir/type :fhir.Bundle/entry
                                                       :request {:fhir/type :fhir.Bundle.entry/request
                                                                 :method #fhir/code "GET"
                                                                 :url (type/uri url)}})
           {::anom/category ::anom/incorrect
            ::anom/message (format "Unknown type `UnknownType` in bundle entry request URL `%s`." url)
            :fhir/issue "value"
            :fhir.issue/expression (format "Bundle.entry[%d].request.url" idx)}))))

  (testing "missing resource type"
    (satisfies-prop 10
      (prop/for-all [[method url] (gen/elements [["POST" "Patient"] ["PUT" "Patient/0"]])
                     idx gen/nat]
        (= (fhir-util/validate-entry entry-router idx {:fhir/type :fhir.Bundle/entry
                                                       :request {:fhir/type :fhir.Bundle.entry/request
                                                                 :method (type/code method)
                                                                 :url (type/uri url)}})
           {::anom/category ::anom/incorrect
            ::anom/message "Missing resource type."
            :fhir/issue "required"
            :fhir.issue/expression (format "Bundle.entry[%d].resource" idx)}))))

  (testing "type mismatch"
    (satisfies-prop 10
      (prop/for-all [[method url] (gen/elements [["POST" "Patient"] ["PUT" "Patient/0"]])
                     idx gen/nat]
        (= (fhir-util/validate-entry entry-router idx {:fhir/type :fhir.Bundle/entry
                                                       :request {:fhir/type :fhir.Bundle.entry/request
                                                                 :method (type/code method)
                                                                 :url (type/uri url)}
                                                       :resource {:fhir/type :fhir/Observation}})
           {::anom/category ::anom/incorrect
            ::anom/message (format "Type mismatch between resource type `Observation` and URL `%s`." url)
            :fhir/issue "invariant"
            :fhir.issue/expression
            [(format "Bundle.entry[%d].request.url" idx)
             (format "Bundle.entry[%d].resource.resourceType" idx)]
            :fhir/operation-outcome "MSG_RESOURCE_TYPE_MISMATCH"}))))

  (testing "operation type mismatch"
    (satisfies-prop 10
      (prop/for-all [idx gen/nat]
        (= (fhir-util/validate-entry entry-router idx {:fhir/type :fhir.Bundle/entry
                                                       :request {:fhir/type :fhir.Bundle.entry/request
                                                                 :method #fhir/code "POST"
                                                                 :url #fhir/uri "Measure/$evaluate-measure"}
                                                       :resource {:fhir/type :fhir/Observation}})
           {::anom/category ::anom/incorrect
            ::anom/message "Type mismatch between resource type `Observation` and URL `Measure/$evaluate-measure`."
            :fhir/issue "invariant"
            :fhir.issue/expression
            [(format "Bundle.entry[%d].request.url" idx)
             (format "Bundle.entry[%d].resource.resourceType" idx)]
            :fhir/operation-outcome "MSG_RESOURCE_TYPE_MISMATCH"}))))

  (testing "too long request URL id"
    (satisfies-prop 10
      (prop/for-all [type (gen/elements ["Patient" "Observation"])
                     id (gen/fmap #(str/join (repeat % "a")) (gen/choose 65 100))
                     idx gen/nat]
        (let [url (str type "/" id)]
          (= (fhir-util/validate-entry entry-router idx {:fhir/type :fhir.Bundle/entry
                                                         :request {:fhir/type :fhir.Bundle.entry/request
                                                                   :method #fhir/code "PUT"
                                                                   :url (type/uri url)}
                                                         :resource {:fhir/type (keyword "fhir" type)}})
             {::anom/category ::anom/incorrect
              ::anom/message (format "The id `%s` in URL `%s` is too long. A FHIR id has to be 64 characters at most but is %d characters long." id url (count id))
              :fhir/issue "value"
              :fhir.issue/expression (format "Bundle.entry[%d].request.url" idx)
              :fhir/operation-outcome "MSG_ID_TOO_LONG"})))))

  (testing "invalid request URL id"
    (satisfies-prop 10
      (prop/for-all [type (gen/elements ["Patient" "Observation"])
                     id (gen/elements ["A_B" "a b" "a$b" "föö"])
                     idx gen/nat]
        (let [url (str type "/" id)]
          (= (fhir-util/validate-entry entry-router idx {:fhir/type :fhir.Bundle/entry
                                                         :request {:fhir/type :fhir.Bundle.entry/request
                                                                   :method #fhir/code "PUT"
                                                                   :url (type/uri url)}
                                                         :resource {:fhir/type (keyword "fhir" type)}})
             {::anom/category ::anom/incorrect
              ::anom/message (format "The id `%s` in URL `%s` is invalid. A FHIR id has to match the regular expression `[A-Za-z0-9-.]{1,64}`." id url)
              :fhir/issue "value"
              :fhir.issue/expression (format "Bundle.entry[%d].request.url" idx)
              :fhir/operation-outcome "MSG_ID_INVALID"})))))

  (testing "missing resource id"
    (satisfies-prop 10
      (prop/for-all [type (gen/elements ["Patient" "Observation"])
                     id (s/gen :blaze.resource/id)
                     idx gen/nat]
        (= (fhir-util/validate-entry entry-router idx {:fhir/type :fhir.Bundle/entry
                                                       :request {:fhir/type :fhir.Bundle.entry/request
                                                                 :method #fhir/code "PUT"
                                                                 :url (type/uri (str type "/" id))}
                                                       :resource {:fhir/type (keyword "fhir" type)}})
           {::anom/category ::anom/incorrect
            ::anom/message "Resource id is missing."
            :fhir/issue "required"
            :fhir.issue/expression (format "Bundle.entry[%d].resource.id" idx)
            :fhir/operation-outcome "MSG_RESOURCE_ID_MISSING"}))))

  (testing "id mismatch"
    (satisfies-prop 10
      (prop/for-all [type (gen/elements ["Patient" "Observation"])
                     [url-id resource-id] (gen/such-that
                                           (partial apply not=)
                                           (gen/tuple (s/gen :blaze.resource/id)
                                                      (s/gen :blaze.resource/id)))
                     idx gen/nat]
        (let [url (str type "/" url-id)]
          (= (fhir-util/validate-entry entry-router idx {:fhir/type :fhir.Bundle/entry
                                                         :request {:fhir/type :fhir.Bundle.entry/request
                                                                   :method #fhir/code "PUT"
                                                                   :url (type/uri url)}
                                                         :resource {:fhir/type (keyword "fhir" type)
                                                                    :id resource-id}})
             {::anom/category ::anom/incorrect
              ::anom/message (format "Id mismatch between resource id `%s` and URL `%s`." resource-id url)
              :fhir/issue "invariant"
              :fhir.issue/expression
              [(format "Bundle.entry[%d].request.url" idx)
               (format "Bundle.entry[%d].resource.id" idx)]
              :fhir/operation-outcome "MSG_RESOURCE_ID_MISMATCH"})))))

  (testing "SUBSETTED create"
    (satisfies-prop 10
      (prop/for-all [idx gen/nat]
        (= (fhir-util/validate-entry entry-router idx {:fhir/type :fhir.Bundle/entry
                                                       :request {:fhir/type :fhir.Bundle.entry/request
                                                                 :method #fhir/code "POST"
                                                                 :url #fhir/uri "Patient"}
                                                       :resource {:fhir/type :fhir/Patient
                                                                  :meta (type/meta {:tag [fu/subsetted]})}})
           {::anom/category ::anom/incorrect
            ::anom/message "Resources with tag SUBSETTED may be incomplete and so can't be used in updates."
            :fhir/issue "processing"
            :fhir.issue/expression (format "Bundle.entry[%d].resource" idx)}))))

  (testing "SUBSETTED update"
    (satisfies-prop 10
      (prop/for-all [id (s/gen :blaze.resource/id)
                     idx gen/nat]
        (= (fhir-util/validate-entry entry-router idx {:fhir/type :fhir.Bundle/entry
                                                       :request {:fhir/type :fhir.Bundle.entry/request
                                                                 :method #fhir/code "PUT"
                                                                 :url (type/uri (str "Patient/" id))}
                                                       :resource {:fhir/type :fhir/Patient :id id
                                                                  :meta (type/meta {:tag [fu/subsetted]})}})
           {::anom/category ::anom/incorrect
            ::anom/message "Resources with tag SUBSETTED may be incomplete and so can't be used in updates."
            :fhir/issue "processing"
            :fhir.issue/expression (format "Bundle.entry[%d].resource" idx)}))))

  (testing "metadata GET request"
    (given (fhir-util/validate-entry entry-router 0 (request-entry "GET" "metadata"))
      :fhir/type := :fhir.Bundle/entry
      [:request :method] := #fhir/code "GET"
      [:request :url] := #fhir/uri "metadata"))

  (testing "Patient GET request"
    (given (fhir-util/validate-entry entry-router 0 (request-entry "GET" "Patient"))
      :fhir/type := :fhir.Bundle/entry
      [:request :method] := #fhir/code "GET"
      [:request :url] := #fhir/uri "Patient"
      ::fhir-util/interaction := "search-type"))

  (testing "Measure/$evaluate-measure POST request"
    (given (fhir-util/validate-entry entry-router
                                     0 (assoc (request-entry "POST" "Measure/$evaluate-measure")
                                              :resource {:fhir/type :fhir/Parameters}))
      :fhir/type := :fhir.Bundle/entry
      [:request :method] := #fhir/code "POST"
      [:request :url] := #fhir/uri "Measure/$evaluate-measure"
      [:resource :fhir/type] := :fhir/Parameters
      ::fhir-util/interaction := "operation-type-evaluate-measure"))

  (testing "strips leading slashes from the request URL"
    (doseq [url ["/Patient/0" "//Patient/0"]]
      (given (fhir-util/validate-entry entry-router 0 (request-entry "DELETE" url))
        [:request :url] := #fhir/uri "Patient/0"))

    (testing "keeps the query"
      (given (fhir-util/validate-entry entry-router 0 (request-entry "DELETE" "/Patient?name=foo"))
        [:request :url] := #fhir/uri "Patient?name=foo")))

  (testing "invalid id in versioned URL"
    (given (fhir-util/validate-entry entry-router 3 (request-entry "GET" "Patient/a_b/_history/1"))
      ::anom/category := ::anom/incorrect
      ::anom/message := "The id `a_b` in URL `Patient/a_b/_history/1` is invalid. A FHIR id has to match the regular expression `[A-Za-z0-9-.]{1,64}`."
      :fhir/issue := "value"
      :fhir.issue/expression := "Bundle.entry[3].request.url"
      :fhir/operation-outcome := "MSG_ID_INVALID"))

  (testing "invalid version id"
    (given (fhir-util/validate-entry entry-router 3 (request-entry "GET" "Patient/0/_history/a_b"))
      ::anom/category := ::anom/incorrect
      ::anom/message := "The version id `a_b` in URL `Patient/0/_history/a_b` is invalid. A FHIR id has to match the regular expression `[A-Za-z0-9-.]{1,64}`."
      :fhir/issue := "value"
      :fhir.issue/expression := "Bundle.entry[3].request.url"
      :fhir/operation-outcome := "MSG_ID_INVALID"))

  (testing "versioned read request"
    (given (fhir-util/validate-entry entry-router 0 (request-entry "GET" "Patient/0/_history/2"))
      :fhir/type := :fhir.Bundle/entry
      [:request :method] := #fhir/code "GET"
      [:request :url] := #fhir/uri "Patient/0/_history/2"
      ::fhir-util/interaction := "vread"
      ::fhir-util/id := "0"
      ::fhir-util/vid := "2"))

  (testing "delete request with query"
    (given (fhir-util/validate-entry entry-router 0 (request-entry "DELETE" "Patient/0?foo=bar"))
      [:request :url] := #fhir/uri "Patient/0?foo=bar"
      ::fhir-util/interaction := "delete"
      ::fhir-util/type := "Patient"
      ::fhir-util/id := "0"))

  (testing "type request has no id"
    (given (fhir-util/validate-entry entry-router 0 (request-entry "GET" "Patient"))
      ::fhir-util/type := "Patient"
      ::fhir-util/id := nil))

  (testing "delete history request"
    (given (fhir-util/validate-entry entry-router 0 (request-entry "DELETE" "Patient/0/_history"))
      [:request :url] := #fhir/uri "Patient/0/_history"
      ::fhir-util/interaction := "delete-history"
      ::fhir-util/vid := nil))

  (testing "delete history version request"
    (given (fhir-util/validate-entry entry-router 0 (request-entry "DELETE" "Patient/0/_history/2"))
      [:request :url] := #fhir/uri "Patient/0/_history/2"
      ::fhir-util/interaction := "delete-history-version"
      ::fhir-util/type := "Patient"
      ::fhir-util/id := "0"
      ::fhir-util/vid := "2"))

  (testing "search request via POST"
    (given (fhir-util/validate-entry
            entry-router 0 (assoc (request-entry "POST" "Patient/_search")
                                  :resource {:fhir/type :fhir/Parameters}))
      [:request :url] := #fhir/uri "Patient/_search"
      ::fhir-util/interaction := "search-type"))

  (testing "keeps the request of an entry without leading slashes"
    (let [entry (request-entry "GET" "Patient/0")]
      (is (identical? (:request entry) (:request (fhir-util/validate-entry entry-router 0 entry))))))

  (testing "unknown URL"
    (doseq [url ["Patient/0/_history/1/foo" "Patient/0/Observation/foo"]]
      (given (fhir-util/validate-entry entry-router 3 (request-entry "GET" url))
        ::anom/category := ::anom/not-found
        ::anom/message := (format "Unknown request URL `%s`." url)
        :fhir/issue := "not-found"
        :fhir.issue/expression := "Bundle.entry[3].request.url")))

  (testing "method not allowed"
    (doseq [[method url] [["POST" "Patient/0"]
                          ["POST" "Patient/0/_history/2"]
                          ["PUT" "Patient"]
                          ["PUT" "Observation"]
                          ["PUT" "Patient/0/_history/2"]
                          ["PUT" "Patient/0/_history"]
                          ["PUT" "Patient/0/$everything"]
                          ["PUT" "Patient/$match"]
                          ["PUT" "Patient/_history"]
                          ["PUT" "Patient/_search"]
                          ["POST" "Patient/_history"]
                          ["POST" "Patient/0/_history"]
                          ["POST" "Patient/0/Observation"]
                          ["DELETE" "Patient/0/$everything"]
                          ["DELETE" "Patient/0/Observation"]
                          ["DELETE" "Patient/$match"]
                          ["DELETE" "Patient/_history"]
                          ["DELETE" "Patient/_search"]]]
      (given (fhir-util/validate-entry entry-router
                                       3 (assoc (request-entry method url)
                                                :resource {:fhir/type :fhir/Patient :id "0"}))
        ::anom/category := ::anom/forbidden
        ::anom/message := (format "Method %s not allowed on `%s` endpoint." method url)
        :http/status := 405
        :fhir/issue := "processing"
        :fhir.issue/expression := "Bundle.entry[3].request.method"))))

(deftest process-batch-entry-test
  (testing "missing request"
    (satisfies-prop 10
      (prop/for-all [base-url (s/gen :blaze/base-url)
                     idx gen/nat]
        (= @(fhir-util/process-batch-entry
             {:batch-handler (batch-handler "" (comp ac/completed-future ring/response))
              :blaze/base-url base-url}
             idx
             {:fhir/type :fhir.Bundle/entry})
           {:fhir/type :fhir.Bundle/entry
            :response {:fhir/type :fhir.Bundle.entry/response
                       :status #fhir/string "400"
                       :outcome {:fhir/type :fhir/OperationOutcome
                                 :issue [{:fhir/type :fhir.OperationOutcome/issue
                                          :severity #fhir/code "error"
                                          :code #fhir/code "value"
                                          :diagnostics #fhir/string "Missing request."
                                          :expression [(type/string (format "Bundle.entry[%d]" idx))]}]}}}))))

  (testing "error from batch-handler"
    (satisfies-prop 10
      (prop/for-all [base-url (s/gen :blaze/base-url)
                     error-msg gen/string
                     idx gen/nat]
        (= @(fhir-util/process-batch-entry
             {:batch-handler (batch-handler "" (fn [_] (ac/completed-future (ba/fault error-msg))))
              :blaze/base-url base-url}
             idx
             {:fhir/type :fhir.Bundle/entry
              :request {:fhir/type :fhir.Bundle.entry/request
                        :method #fhir/code "GET"
                        :url #fhir/uri "Patient"}})
           {:fhir/type :fhir.Bundle/entry
            :response {:fhir/type :fhir.Bundle.entry/response
                       :status #fhir/string "500"
                       :outcome {:fhir/type :fhir/OperationOutcome
                                 :issue [{:fhir/type :fhir.OperationOutcome/issue
                                          :severity #fhir/code "error"
                                          :code #fhir/code "exception"
                                          :diagnostics (type/string error-msg)
                                          :expression [(type/string (format "Bundle.entry[%d]" idx))]}]}}}))))

  (testing "Measure/$evaluate-measure POST request"
    (satisfies-prop 10
      (prop/for-all [base-url (s/gen :blaze/base-url)
                     context-path (gen/elements [nil "" "/fhir" "/other"])
                     idx gen/nat
                     location gen/string-alphanumeric]
        (= @(fhir-util/process-batch-entry
             {:batch-handler
              (batch-handler
               context-path
               (fn [{:keys [headers]}]
                 (ac/completed-future
                  (ring/created
                   location
                   {:fhir/type :fhir/MeasureReport
                    :extension
                    [(type/extension
                      {:url "https://samply.github.io/blaze/fhir/StructureDefinition/return-preference"
                       :value (type/code (name (handler-util/preference headers "return")))})]}))))
              :blaze/base-url base-url}
             idx
             {:fhir/type :fhir.Bundle/entry
              :request {:fhir/type :fhir.Bundle.entry/request
                        :extension
                        [#fhir/Extension
                          {:url "https://samply.github.io/blaze/fhir/StructureDefinition/return-preference"
                           :value #fhir/code "representation"}]
                        :method #fhir/code "POST"
                        :url #fhir/uri "Measure/$evaluate-measure"}
              :resource {:fhir/type :fhir/Parameters}})
           {:fhir/type :fhir.Bundle/entry
            :response
            {:fhir/type :fhir.Bundle.entry/response
             :status #fhir/string "201"
             :location (type/uri location)}
            :resource
            {:fhir/type :fhir/MeasureReport
             :extension
             [#fhir/Extension
               {:url "https://samply.github.io/blaze/fhir/StructureDefinition/return-preference"
                :value #fhir/code "representation"}]}}))))

  (testing "Patient DELETE request"
    (satisfies-prop 10
      (prop/for-all [base-url (s/gen :blaze/base-url)
                     context-path (gen/elements [nil "" "/fhir" "/other"])
                     idx gen/nat]
        (= @(fhir-util/process-batch-entry
             {:batch-handler (batch-handler context-path (constantly (ac/completed-future (ring/status 204))))
              :blaze/base-url base-url}
             idx
             {:fhir/type :fhir.Bundle/entry
              :request {:fhir/type :fhir.Bundle.entry/request
                        :method #fhir/code "DELETE"
                        :url #fhir/uri "Patient"}
              :resource {:fhir/type :fhir/Parameters}})
           {:fhir/type :fhir.Bundle/entry
            :response {:fhir/type :fhir.Bundle.entry/response
                       :status #fhir/string "204"}}))))

  (testing "Observation?code=code-100815 GET request"
    (st/unstrument [`fhir-util/process-batch-entry `fhir-util/execute-batch-entry])
    (satisfies-prop 10
      (prop/for-all [base-url (s/gen :blaze/base-url)
                     context-path (gen/elements [nil "" "/fhir" "/other"])
                     idx gen/nat]
        (= @(fhir-util/process-batch-entry
             {:batch-handler (batch-handler context-path (comp ac/completed-future ring/response))
              :blaze/base-url base-url
              :blaze/db ::db}
             idx
             {:fhir/type :fhir.Bundle/entry
              :request {:fhir/type :fhir.Bundle.entry/request
                        :method #fhir/code "GET"
                        :url #fhir/uri "Observation?code=code-100815"}})
           {:fhir/type :fhir.Bundle/entry
            :response {:fhir/type :fhir.Bundle.entry/response
                       :status #fhir/string "200"}
            :resource {:blaze/base-url base-url
                       :blaze/db ::db
                       :request-method :get
                       :uri (str context-path "/Observation")
                       :query-string "code=code-100815"}})))
    (st/instrument [`fhir-util/process-batch-entry `fhir-util/execute-batch-entry]))

  (testing "Patient/<id> PUT request"
    (satisfies-prop 10
      (prop/for-all [base-url (s/gen :blaze/base-url)
                     context-path (gen/elements [nil "" "/fhir" "/other"])
                     return-preference (gen/elements [:blaze.preference.return/minimal
                                                      :blaze.preference.return/representation
                                                      nil])
                     id (s/gen :blaze.resource/id)
                     if-match (gen/one-of [gen/string (gen/return nil)])
                     if-none-match (gen/one-of [gen/string (gen/return nil)])
                     if-none-exist (gen/one-of [gen/string (gen/return nil)])
                     tx (s/gen :blaze.db/tx)
                     location gen/string-alphanumeric
                     idx gen/nat]
        (let [{:keys [response resource] :fhir/keys [type]}
              @(fhir-util/process-batch-entry
                (cond->
                 {:batch-handler
                  (batch-handler
                   context-path
                   (fn [request]
                     (-> (ring/response request)
                         (ring/header "Last-Modified" (fhir-util/last-modified tx))
                         (ring/header "ETag" (fhir-util/etag tx))
                         (ring/header "Location" location)
                         (ac/completed-future))))
                  :blaze/base-url base-url}
                  return-preference
                  (assoc :blaze.preference/return return-preference))
                idx
                {:fhir/type :fhir.Bundle/entry
                 :request (cond->
                           {:fhir/type :fhir.Bundle.entry/request
                            :method #fhir/code "PUT"
                            :url (type/uri (str "Patient/" id))}
                            if-match
                            (assoc :ifMatch (type/string if-match))
                            if-none-match
                            (assoc :ifNoneMatch (type/string if-none-match))
                            if-none-exist
                            (assoc :ifNoneExist (type/string if-none-exist)))
                 :resource {:fhir/type :fhir/Patient :id id}})]
          (and (= type :fhir.Bundle/entry)
               (= response
                  {:fhir/type :fhir.Bundle.entry/response
                   :status #fhir/string "200"
                   :lastModified (type/instant (.atOffset ^Instant (time/truncate-to (:blaze.db.tx/instant tx) :seconds) ZoneOffset/UTC))
                   :etag (type/string (fhir-util/etag tx))
                   :location (type/uri location)})
               (= resource
                  (cond->
                   {:blaze/base-url base-url
                    :request-method :put
                    :uri (str context-path "/Patient/" id)
                    :headers {"prefer" "return=minimal"}
                    :body {:fhir/type :fhir/Patient :id id}}
                    if-match
                    (assoc-in [:headers "if-match"] if-match)
                    if-none-match
                    (assoc-in [:headers "if-none-match"] if-none-match)
                    if-none-exist
                    (assoc-in [:headers "if-none-exist"] if-none-exist)
                    return-preference
                    (assoc-in [:headers "prefer"] (str "return=" (name return-preference))))))))))

  (testing "cancel"
    (given-failed-future (fhir-util/process-batch-entry
                          {:batch-handler
                           (batch-handler
                            ""
                            (fn [{:blaze/keys [cancelled?]}]
                              (ac/completed-future (cancelled?))))
                           :blaze/base-url "foo"
                           :blaze/cancelled?
                           (constantly (ba/interrupted "msg-152801"))}
                          0
                          {:fhir/type :fhir.Bundle/entry
                           :request {:fhir/type :fhir.Bundle.entry/request
                                     :method #fhir/code "GET"
                                     :url #fhir/uri "Patient"}})
      ::anom/category := ::anom/interrupted
      ::anom/message := "msg-152801")))

(deftest execute-batch-entry-test
  (testing "doesn't validate the entry again"
    (given @(fhir-util/execute-batch-entry
             {:batch-handler (batch-handler "/fhir" (comp ac/completed-future ring/response))
              :blaze/base-url "base-url-111417"}
             0
             (request-entry "GET" "Patient/a_b"))
      [:response :status] := #fhir/string "200"
      [:resource :uri] := "/fhir/Patient/a_b")))

(deftest process-batch-entries-test
  (testing "no entry"
    (satisfies-prop 10
      (prop/for-all [base-url (s/gen :blaze/base-url)]
        (empty? @(fhir-util/process-batch-entries
                  {:batch-handler (batch-handler "" (comp ac/completed-future ring/response))
                   :blaze/base-url base-url}
                  [])))))

  (testing "Patient GET request"
    (satisfies-prop 10
      (prop/for-all [base-url (s/gen :blaze/base-url)
                     context-path (gen/elements [nil "" "/fhir" "/other"])]
        (= @(fhir-util/process-batch-entries
             {:batch-handler (batch-handler context-path (comp ac/completed-future ring/response))
              :blaze/base-url base-url}
             [{:fhir/type :fhir.Bundle/entry
               :request {:fhir/type :fhir.Bundle.entry/request
                         :method #fhir/code "GET"
                         :url #fhir/uri "Patient"}}])
           [{:fhir/type :fhir.Bundle/entry
             :response {:fhir/type :fhir.Bundle.entry/response
                        :status #fhir/string "200"}
             :resource {:blaze/base-url base-url
                        :request-method :get
                        :uri (str context-path "/Patient")}}]))))

  (testing "processing isn't bound to stack size"
    (let [num-entries 100000]
      (given @(fhir-util/process-batch-entries
               {:batch-handler (batch-handler "/fhir" (fn [_] (ac/completed-future (ring/response nil))))
                :blaze/base-url ""}
               (repeat
                num-entries
                {:fhir/type :fhir.Bundle/entry
                 :request {:fhir/type :fhir.Bundle.entry/request
                           :method #fhir/code "GET"
                           :url #fhir/uri "Patient"}}))
        count := num-entries)))

  (testing "missing request"
    (satisfies-prop 10
      (prop/for-all [base-url (s/gen :blaze/base-url)]
        (= @(fhir-util/process-batch-entries
             {:batch-handler (batch-handler "" (comp ac/completed-future ring/response))
              :blaze/base-url base-url}
             [{:fhir/type :fhir.Bundle/entry}])
           [{:fhir/type :fhir.Bundle/entry
             :response {:fhir/type :fhir.Bundle.entry/response
                        :status #fhir/string "400"
                        :outcome {:fhir/type :fhir/OperationOutcome
                                  :issue [{:fhir/type :fhir.OperationOutcome/issue
                                           :severity #fhir/code "error"
                                           :code #fhir/code "value"
                                           :diagnostics #fhir/string "Missing request."
                                           :expression [#fhir/string "Bundle.entry[0]"]}]}}}]))))

  (testing "missing request and Patient GET request"
    (satisfies-prop 10
      (prop/for-all [base-url (s/gen :blaze/base-url)]
        (= @(fhir-util/process-batch-entries
             {:batch-handler (batch-handler "" (comp ac/completed-future ring/response))
              :blaze/base-url base-url}
             [{:fhir/type :fhir.Bundle/entry}
              {:fhir/type :fhir.Bundle/entry
               :request {:fhir/type :fhir.Bundle.entry/request
                         :method #fhir/code "GET"
                         :url #fhir/uri "Patient"}}])
           [{:fhir/type :fhir.Bundle/entry
             :response {:fhir/type :fhir.Bundle.entry/response
                        :status #fhir/string "400"
                        :outcome {:fhir/type :fhir/OperationOutcome
                                  :issue [{:fhir/type :fhir.OperationOutcome/issue
                                           :severity #fhir/code "error"
                                           :code #fhir/code "value"
                                           :diagnostics #fhir/string "Missing request."
                                           :expression [#fhir/string "Bundle.entry[0]"]}]}}}
            {:fhir/type :fhir.Bundle/entry
             :response {:fhir/type :fhir.Bundle.entry/response
                        :status #fhir/string "200"}
             :resource {:blaze/base-url base-url
                        :request-method :get
                        :uri "/Patient"}}]))))

  (testing "cancel"
    (given-failed-future (fhir-util/process-batch-entries
                          {:batch-handler
                           (batch-handler
                            ""
                            (fn [{:blaze/keys [cancelled?]}]
                              (ac/completed-future (cancelled?))))
                           :blaze/base-url "foo"
                           :blaze/cancelled?
                           (constantly (ba/interrupted "msg-152801"))}
                          [{:fhir/type :fhir.Bundle/entry
                            :request {:fhir/type :fhir.Bundle.entry/request
                                      :method #fhir/code "GET"
                                      :url #fhir/uri "Patient"}}])
      ::anom/category := ::anom/interrupted
      ::anom/message := "msg-152801")))

(deftest coerce-query-boolean-test
  (testing "valid"
    (are [value coerced] (= coerced (fhir-util/coerce-query-boolean "param-boolean" value))
      "true" #fhir/boolean true
      "false" #fhir/boolean false))

  (testing "invalid"
    (doseq [value ["True" "False" "123" "1.5" "nil" ""]]
      (given (fhir-util/coerce-query-boolean "param-boolean" value)
        ::anom/category := ::anom/incorrect
        ::anom/message := "Invalid value for parameter `param-boolean`. Has to be a boolean."))))

(deftest coerce-query-integer-test
  (testing "valid"
    (are [value coerced] (= coerced (fhir-util/coerce-query-integer "param-integer" value))
      "0" #fhir/integer 0
      "123" #fhir/integer 123
      "-123" #fhir/integer -123
      "2147483647" #fhir/integer 2147483647
      "-2147483648" #fhir/integer -2147483648))

  (testing "invalid"
    (doseq [value ["true" "false" "1.5" "nil" ""]]
      (given (fhir-util/coerce-query-integer "param-integer" value)
        ::anom/category := ::anom/incorrect
        ::anom/message := "Invalid value for parameter `param-integer`. Has to be an integer.")))

  (testing "outside the range of a 32-bit integer"
    (doseq [value ["2147483648" "-2147483649" "9223372036854775808"]]
      (given (fhir-util/coerce-query-integer "param-integer" value)
        ::anom/category := ::anom/incorrect
        ::anom/message := "Invalid value for parameter `param-integer`. Has to be an integer."))))

(deftest validate-query-params-test
  (testing "empty parameter spec"
    (given (fhir-util/validate-query-params
            {}
            {"param" "param-165900"})
      [:parameter count] := 0))

  (testing "param not in spec ignored"
    (given (fhir-util/validate-query-params
            {"code" {:action :copy :coerce #(type/code %2)}}
            {"different-param" "code-165900"})
      [:parameter count] := 0))

  (testing "param action :complex not supported with GET"
    (given (fhir-util/validate-query-params
            {"coding" {:action :complex}}
            {"coding" "system-115910|code-115927"})
      ::anom/category := ::anom/unsupported
      ::anom/message := "Unsupported parameter `coding` in GET request. Please use POST."))

  (testing "param not supported"
    (given (fhir-util/validate-query-params
            {"code" {}}
            {"code" "code-165900"})
      ::anom/category := ::anom/unsupported
      ::anom/message := "Unsupported parameter `code`."))

  (testing "type/code"
    (given (fhir-util/validate-query-params
            {"code" {:action :copy :coerce #(type/code %2)}}
            {"code" "code-165900"})
      [:parameter count] := 1
      [:parameter 0 :name] := #fhir/string "code"
      [:parameter 0 :value] := #fhir/code "code-165900"))

  (testing "type/boolean"
    (doseq [value [true false]]
      (given (fhir-util/validate-query-params
              {"param-boolean" {:action :copy :coerce fhir-util/coerce-query-boolean}}
              {"param-boolean" (str value)})
        [:parameter count] := 1
        [:parameter 0 :name] := #fhir/string "param-boolean"
        [:parameter 0 :value] := (type/boolean value)))

    (doseq [value ["True" "False" "123" "1.5" "nil"]]
      (given (fhir-util/validate-query-params
              {"param-boolean" {:action :copy :coerce fhir-util/coerce-query-boolean}}
              {"param-boolean" value})
        ::anom/category := ::anom/incorrect
        ::anom/message := "Invalid value for parameter `param-boolean`. Has to be a boolean.")))

  (testing "type/integer"
    (doseq [value [123 -123]]
      (given (fhir-util/validate-query-params
              {"param-integer" {:action :copy :coerce fhir-util/coerce-query-integer}}
              {"param-integer" (str value)})
        [:parameter count] := 1
        [:parameter 0 :name] := #fhir/string "param-integer"
        [:parameter 0 :value] := (type/integer value)))

    (doseq [value ["true" "false" "1.5" "nil"]]
      (given (fhir-util/validate-query-params
              {"param-integer" {:action :copy :coerce fhir-util/coerce-query-integer}}
              {"param-integer" value})
        ::anom/category := ::anom/incorrect
        ::anom/message := "Invalid value for parameter `param-integer`. Has to be an integer.")))

  (testing "collection of strings"
    (given (fhir-util/validate-query-params
            {"code" {:action :copy :coerce #(type/code %2)}}
            {"code" ["code-1" "code-2"]})
      [:parameter count] := 2
      [:parameter 0 :name] := #fhir/string "code"
      [:parameter 0 :value] := #fhir/code "code-1"
      [:parameter 1 :name] := #fhir/string "code"
      [:parameter 1 :value] := #fhir/code "code-2")

    (testing "with an invalid value"
      (given (fhir-util/validate-query-params
              {"param-boolean" {:action :copy :coerce fhir-util/coerce-query-boolean}}
              {"param-boolean" ["true" "invalid"]})
        ::anom/category := ::anom/incorrect
        ::anom/message := "Invalid value for parameter `param-boolean`. Has to be a boolean."))))
