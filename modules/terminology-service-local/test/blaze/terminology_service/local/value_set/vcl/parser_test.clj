(ns blaze.terminology-service.local.value-set.vcl.parser-test
  (:require
   [blaze.fhir.spec]
   [blaze.terminology-service.local.value-set.vcl.parser :as parser]
   [blaze.terminology-service.local.value-set.vcl.parser-spec]
   [blaze.test-util :as tu]
   [clojure.spec.alpha :as s]
   [clojure.spec.test.alpha :as st]
   [clojure.string :as str]
   [clojure.test :as test :refer [are deftest is testing]]
   [cognitect.anomalies :as anom]
   [juxt.iota :refer [given]]))

(st/instrument)

(test/use-fixtures :each tu/fixture)

(defn- simplify-filter [{:keys [property op value]}]
  [(:value property) (:value op) (:value value)])

(defn- simplify-component [{:keys [system concept filter] value-sets :valueSet}]
  (cond-> {}
    system (assoc :system (:value system))
    concept (assoc :codes (mapv (comp :value :code) concept))
    filter (assoc :filters (mapv simplify-filter filter))
    value-sets (assoc :value-sets (mapv :value value-sets))))

(defn- simplify
  "Reduces `value-set` to the plain values of its includes and excludes."
  {:arglists '([value-set])}
  [{{:keys [include exclude]} :compose}]
  (cond-> {:include (mapv simplify-component include)}
    exclude (assoc :exclude (mapv simplify-component exclude))))

(defn- includes [expr]
  (:include (simplify (parser/parse expr))))

(defn- filters [expr]
  (:filters (first (includes expr))))

(deftest parse-test
  (testing "returns a valid ValueSet"
    (are [expr] (s/valid? :fhir/ValueSet (parser/parse expr))
      "*"
      "(http://s)(a;b)"
      "(http://s)a<<b,c=d"
      "(http://s)*-(http://s)a"
      "^http://v"))

  (testing "codes"
    (are [expr result] (= result (includes expr))
      "a" [{:codes ["a"]}]
      " a " [{:codes ["a"]}]
      "(http://s)a" [{:system "http://s" :codes ["a"]}]
      "(http://s|1.0)a" [{:system "http://s|1.0" :codes ["a"]}]
      "(http://s)26465-5" [{:system "http://s" :codes ["26465-5"]}]
      "(http://s)a_b" [{:system "http://s" :codes ["a_b"]}]
      "(http://s)(a)" [{:system "http://s" :codes ["a"]}]
      "((http://s)a)" [{:system "http://s" :codes ["a"]}]
      "(http://s)(a;b;c)" [{:system "http://s" :codes ["a" "b" "c"]}]
      "(http://s) ( a ; b )" [{:system "http://s" :codes ["a" "b"]}]))

  (testing "quoted codes"
    (are [expr code] (= [{:codes [code]}] (includes expr))
      "\"E10.1\"" "E10.1"
      "\"a b\"" "a b"
      "\"(a)\"" "(a)"
      "\"a\\\"b\"" "a\"b"
      "\"a\\\\b\"" "a\\b"
      "\"a\\db\"" "a\\db")

    (testing "can be long"
      (let [code (str/join (repeat 100000 "a\\d"))]
        (is (= [{:codes [code]}] (includes (str "\"" code "\"")))))))

  (testing "all codes"
    (are [expr result] (= result (includes expr))
      "*" [{:filters [["concept" "exists" "true"]]}]
      "(http://s)*" [{:system "http://s" :filters [["concept" "exists" "true"]]}]
      "(http://s)(*)" [{:system "http://s" :filters [["concept" "exists" "true"]]}]))

  (testing "filter operators"
    (are [expr filter] (= [filter] (filters expr))
      "p=c" ["p" "=" "c"]
      "p=\"c d\"" ["p" "=" "c d"]
      "\"p q\"=c" ["p q" "=" "c"]
      "p<<c" ["p" "is-a" "c"]
      "p << c" ["p" "is-a" "c"]
      "p~<<c" ["p" "is-not-a" "c"]
      "p<c" ["p" "descendent-of" "c"]
      "p<!c" ["p" "child-of" "c"]
      "p!!<c" ["p" "descendent-leaf" "c"]
      "p>>c" ["p" "generalizes" "c"]
      "p/\"a|b\"" ["p" "regex" "a|b"]
      "p?true" ["p" "exists" "true"]
      "p^c" ["p" "in" "c"]
      "p^{c}" ["p" "in" "c"]
      "p^{c,d}" ["p" "in" "c,d"]
      "p^http://v" ["p" "in" "http://v"]
      "p~^{c,d}" ["p" "not-in" "c,d"]))

  (testing "filter lists become implicit VCL value sets"
    (are [expr filter] (= [filter] (filters expr))
      "(http://s)p^{q=a}"
      ["p" "in" "http://fhir.org/VCL?v1=%28http://s%29%28q%3Da%29"]
      "(http://s)p^{q^{r=a},s?true}"
      ["p" "in" "http://fhir.org/VCL?v1=%28http://s%29%28q^{r%3Da},s%3Ftrue%29"]
      "(http://s){q=a}.p"
      ["p" "=" "http://fhir.org/VCL?v1=%28http://s%29%28q%3Da%29"]
      "{q=a}.p"
      ["p" "=" "http://fhir.org/VCL?v1=%28q%3Da%29"]))

  (testing "values of a property"
    (are [expr filter] (= [filter] (filters expr))
      "c.p" ["p" "=" "c"]
      "\"c d\".p" ["p" "=" "c d"]
      "*.p" ["p" "=" "*"]
      "{c,d}.p" ["p" "=" "c,d"]
      "http://v .p" ["p" "=" "http://v"]))

  (testing "value sets"
    (are [expr result] (= result (includes expr))
      "^http://v" [{:value-sets ["http://v"]}]
      "^(http://v)" [{:value-sets ["http://v"]}]
      "^http://v|1.0" [{:value-sets ["http://v|1.0"]}]
      "(^http://v;^http://w)" [{:value-sets ["http://v"]} {:value-sets ["http://w"]}]))

  (testing "conjunction"
    (are [expr result] (= result (includes expr))
      "(http://s)p=a,q=b"
      [{:system "http://s" :filters [["p" "=" "a"] ["q" "=" "b"]]}]
      "(http://s)p=a,q=b,r=c"
      [{:system "http://s" :filters [["p" "=" "a"] ["q" "=" "b"] ["r" "=" "c"]]}]
      "(http://s)a,b"
      [{:system "http://s" :codes ["a" "b"]}]
      "(http://s)p=a,(http://t)b,q=c"
      [{:system "http://s" :filters [["p" "=" "a"] ["q" "=" "c"]]}
       {:system "http://t" :codes ["b"]}]))

  (testing "disjunction"
    (are [expr result] (= result (includes expr))
      "(http://s)a;(http://t)b"
      [{:system "http://s" :codes ["a"]} {:system "http://t" :codes ["b"]}]
      "(p=a;(http://t)b)"
      [{:filters [["p" "=" "a"]]}
       {:system "http://t" :codes ["b"]}]
      "((a;b);c)"
      [{:codes ["a" "b"]} {:codes ["c"]}]
      "(p=a,q=b;(http://t)b)"
      [{:filters [["p" "=" "a"] ["q" "=" "b"]]}
       {:system "http://t" :codes ["b"]}]))

  (testing "exclusion"
    (are [expr result] (= result (simplify (parser/parse expr)))
      "(http://s)*-(http://s)a"
      {:include [{:system "http://s" :filters [["concept" "exists" "true"]]}]
       :exclude [{:system "http://s" :codes ["a"]}]}
      "(http://s)*-(p=a;(http://s)b)"
      {:include [{:system "http://s" :filters [["concept" "exists" "true"]]}]
       :exclude [{:filters [["p" "=" "a"]]}
                 {:system "http://s" :codes ["b"]}]}
      "(p=a -(http://s)b)"
      {:include [{:filters [["p" "=" "a"]]}]
       :exclude [{:system "http://s" :codes ["b"]}]}))

  (testing "errors"
    (are [expr message] (= {::anom/category ::anom/incorrect
                            ::anom/message message}
                           (parser/parse expr))
      nil "VCL expression cannot be empty"
      "" "VCL expression cannot be empty"
      " " "VCL expression cannot be empty"
      "#" "Unexpected character: # at position 0"
      "a>b" "Unexpected character: > at position 1"
      "a~b" "Unexpected character: ~ at position 1"
      "a!b" "Unexpected character: ! at position 1"
      "a=\"b" "Unterminated quoted string at position 2"
      "\"a\\\"" "Unterminated quoted string at position 0"
      "(" "Expected code at position 1"
      "(a" "Expected CLOSE but got EOF at position 2"
      "(a;)" "Expected code at position 3"
      "(http://s" "Expected CLOSE but got EOF at position 9"
      "(http://s)" "Expected code, codeList, STAR, URI or filterList at position 10"
      "a b" "Expected EOF but got SCODE at position 2"
      "a;b,c" "Expected EOF but got COMMA at position 3"
      "a,b<<" "Expected code at position 5"
      "a,(" "Expected code at position 3"
      "a;" "Expected code, codeList, STAR, URI or filterList at position 2"
      "a -" "Expected code, codeList, STAR, URI or filterList at position 3"
      "a=b<<c" "Expected EOF but got IS_A at position 3"
      "a/b" "Expected quoted string at position 2"
      "^a" "Expected URI after ^ at position 1"
      "^(http://v" "Expected CLOSE but got EOF at position 10"
      "((http://s" "Expected CLOSE but got EOF at position 10"
      "{=,a}.p" "Expected code at position 1"
      "^(a)" "Expected URI but got SCODE at position 2"
      "http://v" "Expected DOT but got EOF at position 8"
      "a." "Expected code at position 2"
      "{a,b" "Expected RCRLY but got EOF at position 4"
      "{a," "Expected code at position 3"
      "{a=b" "Expected RCRLY but got EOF at position 4"
      "p^{" "Expected code at position 3"
      "p^{a" "Expected RCRLY but got EOF at position 4"
      "p^{a," "Expected code at position 5"
      "p^{a=b" "Expected RCRLY but got EOF at position 6"))

  (testing "the anomaly of a nested expression is returned"
    (given (parser/parse "((http://s)p=a;(http://t)q=)")
      ::anom/category := ::anom/incorrect
      ::anom/message := "Expected code at position 27")))
