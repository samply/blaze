(ns blaze.elm.compiler.queries-test
  "10. Queries

  Section numbers are according to
  https://cql.hl7.org/04-logicalspecification.html."
  (:require
   [blaze.anomaly :as ba]
   [blaze.db.api-stub :as api-stub :refer [with-db with-system-data]]
   [blaze.elm.code :as code]
   [blaze.elm.code-spec]
   [blaze.elm.compiler :as c]
   [blaze.elm.compiler.core :as core]
   [blaze.elm.compiler.core-spec]
   [blaze.elm.compiler.queries :as queries]
   [blaze.elm.compiler.test-util :as ctu :refer [has-form]]
   [blaze.elm.literal :as elm]
   [blaze.elm.literal-spec]
   [blaze.elm.protocols :as p]
   [blaze.elm.util-spec]
   [blaze.fhir.spec.generators :as fg]
   [blaze.fhir.spec.type :as type]
   [blaze.fhir.spec.type.system.spec]
   [blaze.test-util :refer [satisfies-prop]]
   [blaze.util-spec]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [are deftest is testing]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]
   [cognitect.anomalies :as anom]
   [java-time.api :as time]
   [juxt.iota :refer [given]])
  (:import
   [java.time OffsetDateTime]))

(set! *warn-on-reflection* true)
(st/instrument)
(ctu/instrument-compile)

(defn- fixture [f]
  (st/instrument)
  (ctu/instrument-compile)
  (f)
  (st/unstrument))

(test/use-fixtures :each fixture)

(defn- dateTime-value []
  (gen/fmap #(p/to-date-time % (OffsetDateTime/now)) (fg/dateTime-value)))

(deftest sort-by-test
  (testing "date"
    (testing "asc"
      (satisfies-prop 1000
        (prop/for-all [dates (gen/vector (fg/rare-nil fg/date-value))]
          (= (sort (map time/year dates))
             (map time/year (queries/sort-by identity "asc" dates))))))

    (testing "desc"
      (satisfies-prop 1000
        (prop/for-all [dates (gen/vector (fg/rare-nil fg/date-value))]
          (= (reverse (sort (map time/year dates)))
             (map time/year (queries/sort-by identity "desc" dates)))))))

  (testing "date-time"
    (testing "asc"
      (satisfies-prop 1000
        (prop/for-all [date-times (gen/vector (fg/rare-nil (dateTime-value)))]
          (= (sort (map time/year date-times))
             (map time/year (queries/sort-by identity "asc" date-times))))))

    (testing "desc"
      (satisfies-prop 1000
        (prop/for-all [date-times (gen/vector (fg/rare-nil (dateTime-value)))]
          (= (reverse (sort (map time/year date-times)))
             (map time/year (queries/sort-by identity "desc" date-times))))))))

;; 10.1. Query
;;
;; The Query operator represents a clause-based query. The result of the query
;; is determined by the type of sources included as well as the clauses used
;; in the query.
(deftest compile-query-test
  (testing "Non-retrieve queries"
    (testing "Sort"
      (testing "ByDirection"
        (let [elm {:type "Query"
                   :source
                   [#elm/aliased-query-source [#elm/list [#elm/integer "2"
                                                          #elm/integer "1"
                                                          #elm/integer "1"]
                                               "S"]]
                   :sort {:by [{:type "ByDirection" :direction "asc"}]}}
              expr (ctu/compile {} elm)]

          (testing "eval"
            (is (= [1 2] (core/-eval expr {} nil nil))))

          (testing "form"
            (has-form expr '(sorted-vector-query distinct [2 1 1] asc)))))

      (testing "ByExpression"
        (testing "with IdentifierRef"
          (are [query res] (= res (core/-eval (ctu/compile {} query) {} nil nil))
            {:type "Query"
             :source [#elm/aliased-query-source [#elm/list [#elm/instance ["{urn:hl7-org:elm-types:r1}Code"
                                                                           {"system" #elm/string "foo"
                                                                            "code" #elm/string "c"}]
                                                            #elm/instance ["{urn:hl7-org:elm-types:r1}Code"
                                                                           {"system" #elm/string "bar"
                                                                            "code" #elm/string "c"}]]
                                                 "S"]]
             :sort
             {:by
              [{:type "ByExpression"
                :direction "asc"
                :expression
                {:type "IdentifierRef"
                 :name "system"}}]}}
            [(code/code "bar" nil "c")
             (code/code "foo" nil "c")]))))

    (testing "Return non-distinct"
      (let [elm {:type "Query"
                 :source [#elm/aliased-query-source [#elm/list [#elm/integer "1" #elm/integer "1"] "S"]]
                 :return {:distinct false :expression {:type "AliasRef" :name "S"}}}
            expr (ctu/compile {} elm)]

        (testing "eval"
          (is (= [1 1] (core/-eval expr {} nil nil))))

        (testing "form"
          (has-form expr '(vector-query (map (fn [S] S)) [1 1])))))

    (testing "with query hint optimize first"
      (let [elm {:type "Query"
                 :source [#elm/aliased-query-source [#elm/list [#elm/integer "1"
                                                                #elm/integer "1"]
                                                     "S"]]}
            expr (ctu/compile {:optimizations #{:first}} elm)]

        (testing "eval"
          (is (= [1] (into [] (core/-eval expr {} nil nil)))))

        (testing "form"
          (has-form expr '(eduction-query distinct [1 1])))))

    (testing "with query hint optimize non-distinct"
      (let [elm {:type "Query"
                 :source [#elm/aliased-query-source [#elm/list [#elm/integer "1"
                                                                #elm/integer "1"]
                                                     "S"]]}
            expr (ctu/compile {:optimizations #{:non-distinct}} elm)]

        (testing "eval"
          (is (= [1 1] (into [] (core/-eval expr {} nil nil)))))

        (testing "form"
          (has-form expr [1 1])))))

  (testing "Retrieve queries"
    (with-system-data [{:blaze.db/keys [node]} api-stub/mem-node-config]
      [[[:put {:fhir/type :fhir/Patient :id "0"
               :gender #fhir/code "female"}]
        [:put {:fhir/type :fhir/Patient :id "1"
               :gender #fhir/code "male"}]]]

      (with-db [db node]
        (let [retrieve #elm/retrieve{:type "Patient"}
              where #elm/equal[{:type "FunctionRef"
                                :name "ToString"
                                :operand [#elm/scope-property ["P" "gender"]]}
                               #elm/string "female"]
              return #elm/scope-property ["P" "gender"]]

          (testing "source only"
            (let [elm {:type "Query"
                       :source
                       [{:expression retrieve
                         :alias "P"}]}
                  expr (ctu/compile {:node node :eval-context "Unfiltered"} elm)]

              (testing "eval"
                (given (core/-eval expr {:db db} nil nil)
                  count := 2
                  [0 :fhir/type] := :fhir/Patient
                  [0 :id] := "0"
                  [1 :fhir/type] := :fhir/Patient
                  [1 :id] := "1"))

              (testing "form"
                (has-form expr '(vector-query distinct (retrieve "Patient"))))))

          (testing "with where clause"
            (let [elm {:type "Query"
                       :source
                       [{:expression retrieve
                         :alias "P"}]
                       :where where}
                  expr (ctu/compile {:node node :eval-context "Unfiltered"} elm)]

              (testing "eval"
                (given (core/-eval expr {:db db} nil nil)
                  count := 1
                  [0 :fhir/type] := :fhir/Patient
                  [0 :id] := "0"))

              (testing "form"
                (has-form expr
                  '(vector-query
                    (comp
                     (filter
                      (fn [P]
                        (equal (call "ToString" (:gender P)) "female")))
                     distinct)
                    (retrieve "Patient")))))

            (testing "with query hint optimize non-distinct"
              (let [elm {:type "Query"
                         :source
                         [{:expression retrieve
                           :alias "P"}]
                         :where where}
                    ctx {:node node :eval-context "Unfiltered"
                         :optimizations #{:non-distinct}}
                    expr (ctu/compile ctx elm)]

                (testing "eval"
                  (given (core/-eval expr {:db db} nil nil)
                    count := 1
                    [0 :fhir/type] := :fhir/Patient
                    [0 :id] := "0"))

                (testing "form"
                  (has-form expr
                    '(vector-query
                      (filter
                       (fn [P]
                         (equal (call "ToString" (:gender P)) "female")))
                      (retrieve "Patient"))))))

            (testing "with exists expression around"
              (let [elm {:type "Query"
                         :source
                         [{:expression retrieve
                           :alias "P"}]
                         :where where}
                    ctx {:node node :eval-context "Unfiltered"}
                    expr (ctu/compile ctx (elm/exists elm))]

                (testing "eval"
                  (is (true? (core/-eval expr {:db db} nil nil))))

                (testing "form"
                  (has-form expr
                    '(exists
                      (eduction-query
                       (filter
                        (fn [P]
                          (equal (call "ToString" (:gender P)) "female")))
                       (retrieve "Patient"))))))))

          (testing "with return clause"
            (let [elm {:type "Query"
                       :source
                       [{:expression retrieve
                         :alias "P"}]
                       :return {:expression return}}
                  expr (ctu/compile {:node node :eval-context "Unfiltered"} elm)]

              (testing "eval"
                (given (core/-eval expr {:db db} nil nil)
                  count := 2
                  [0] := #fhir/code "female"
                  [1] := #fhir/code "male"))

              (testing "form"
                (has-form expr
                  '(vector-query
                    (comp
                     (map (fn [P] (:gender P)))
                     distinct)
                    (retrieve "Patient")))))

            (testing "with query hint optimize non-distinct"
              (let [elm {:type "Query"
                         :source
                         [{:expression retrieve
                           :alias "P"}]
                         :return {:expression return}}
                    ctx {:node node :eval-context "Unfiltered"
                         :optimizations #{:non-distinct}}
                    expr (ctu/compile ctx elm)]

                (testing "eval"
                  (given (core/-eval expr {:db db} nil nil)
                    count := 2
                    [0] := #fhir/code "female"
                    [1] := #fhir/code "male"))

                (testing "form"
                  (has-form expr
                    '(vector-query
                      (map (fn [P] (:gender P)))
                      (retrieve "Patient")))))))

          (testing "with where and return clauses"
            (let [elm {:type "Query"
                       :source
                       [{:expression retrieve
                         :alias "P"}]
                       :where where
                       :return {:expression return}}
                  expr (ctu/compile {:node node :eval-context "Unfiltered"} elm)]

              (testing "eval"
                (given (core/-eval expr {:db db} nil nil)
                  count := 1
                  [0] := #fhir/code "female"))

              (testing "form"
                (has-form expr
                  '(vector-query
                    (comp
                     (filter
                      (fn [P]
                        (equal (call "ToString" (:gender P)) "female")))
                     (comp
                      (map
                       (fn [P] (:gender P)))
                      distinct))
                    (retrieve "Patient")))))

            (testing "with query hint optimize non-distinct"
              (let [elm {:type "Query"
                         :source
                         [{:expression retrieve
                           :alias "P"}]
                         :where where
                         :return {:expression return}}
                    ctx {:node node :eval-context "Unfiltered"
                         :optimizations #{:non-distinct}}
                    expr (ctu/compile ctx elm)]

                (testing "eval"
                  (given (core/-eval expr {:db db} nil nil)
                    count := 1
                    [0] := #fhir/code "female"))

                (testing "form"
                  (has-form expr
                    '(vector-query
                      (comp
                       (filter
                        (fn [P]
                          (equal (call "ToString" (:gender P)) "female")))
                       (map
                        (fn [P] (:gender P))))
                      (retrieve "Patient")))))))))))

  (testing "With clause"
    (with-system-data [{:blaze.db/keys [node]} api-stub/mem-node-config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Encounter :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:put {:fhir/type :fhir/Specimen :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
               :encounter #fhir/Reference{:reference #fhir/string "Encounter/0"}
               :specimen #fhir/Reference{:reference #fhir/string "Specimen/0"}}]
        [:put {:fhir/type :fhir/Observation :id "1"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

      (with-db [db node]
        (let [patient (ctu/resource db "Patient" "0")]

          (let [elm {:type "Query"
                     :source [#elm/aliased-query-source [#elm/retrieve{:type "Observation"} "O"]]
                     :relationship
                     [{:type "With"
                       :expression #elm/retrieve{:type "Encounter"}
                       :alias "E"
                       :suchThat #elm/equal [#elm/function-ref ["ToString" #elm/source-property [#elm/scope-property ["O" "encounter"] "reference"]]
                                             #elm/concatenate [#elm/string "Encounter/" #elm/scope-property ["E" "id"]]]}]}]

            (let [expr (ctu/compile {:node node :eval-context "Patient"} elm)]
              (testing "eval"
                (given (core/-eval expr {:db db} patient nil)
                  count := 1
                  [0 :fhir/type] := :fhir/Observation
                  [0 :id] := "0"))

              (testing "form"
                (has-form expr
                  '(vector-query
                    (comp
                     (filter
                      (fn [O]
                        (exists
                         (fn [E]
                           (equal
                            (call "ToString" (:reference (:encounter O)))
                            (concatenate "Encounter/" (:id E))))
                         (retrieve-related "Patient" (context-resource) "Encounter"))))
                     distinct)
                    (retrieve-related "Patient" (context-resource) "Observation")))))

            (testing "with query hint optimize non-distinct"
              (let [ctx {:node node :eval-context "Patient"
                         :optimizations #{:non-distinct}}
                    expr (ctu/compile ctx elm)]
                (testing "eval"
                  (given (core/-eval expr {:db db} patient nil)
                    count := 1
                    [0 :fhir/type] := :fhir/Observation
                    [0 :id] := "0"))

                (testing "form"
                  (has-form expr
                    '(vector-query
                      (filter
                       (fn [O]
                         (exists
                          (fn [E]
                            (equal
                             (call "ToString" (:reference (:encounter O)))
                             (concatenate "Encounter/" (:id E))))
                          (retrieve-related "Patient" (context-resource) "Encounter"))))
                      (retrieve-related "Patient" (context-resource) "Observation")))))))

          (testing "including return clause"
            (let [elm {:type "Query"
                       :source [#elm/aliased-query-source [#elm/retrieve{:type "Observation"} "O"]]
                       :relationship
                       [{:type "With"
                         :expression #elm/retrieve{:type "Encounter"}
                         :alias "E"
                         :suchThat #elm/equal [#elm/function-ref ["ToString" #elm/source-property [#elm/scope-property ["O" "encounter"] "reference"]]
                                               #elm/concatenate [#elm/string "Encounter/" #elm/scope-property ["E" "id"]]]}]
                       :return {:expression #elm/scope-property ["O" "id"]}}]

              (let [expr (ctu/compile {:node node :eval-context "Patient"} elm)]
                (testing "eval"
                  (given (core/-eval expr {:db db} patient nil)
                    count := 1
                    [0] := "0"))

                (testing "form"
                  (has-form expr
                    '(vector-query
                      (comp
                       (filter
                        (fn [O]
                          (exists
                           (fn [E]
                             (equal
                              (call "ToString" (:reference (:encounter O)))
                              (concatenate "Encounter/" (:id E))))
                           (retrieve-related "Patient" (context-resource) "Encounter"))))
                       (comp
                        (map
                         (fn [O] (:id O)))
                        distinct))
                      (retrieve-related "Patient" (context-resource) "Observation")))))

              (testing "with query hint optimize non-distinct"
                (let [ctx {:node node :eval-context "Patient"
                           :optimizations #{:non-distinct}}
                      expr (ctu/compile ctx elm)]
                  (testing "eval"
                    (given (core/-eval expr {:db db} patient nil)
                      count := 1
                      [0] := "0"))

                  (testing "form"
                    (has-form expr
                      '(vector-query
                        (comp
                         (filter
                          (fn [O]
                            (exists
                             (fn [E]
                               (equal
                                (call "ToString" (:reference (:encounter O)))
                                (concatenate "Encounter/" (:id E))))
                             (retrieve-related "Patient" (context-resource) "Encounter"))))
                         (map
                          (fn [O] (:id O))))
                        (retrieve-related "Patient" (context-resource) "Observation"))))))))

          (testing "including non-distinct return clause"
            (let [elm {:type "Query"
                       :source [#elm/aliased-query-source [#elm/retrieve{:type "Observation"} "O"]]
                       :relationship
                       [{:type "With"
                         :expression #elm/retrieve{:type "Encounter"}
                         :alias "E"
                         :suchThat #elm/equal [#elm/function-ref ["ToString" #elm/source-property [#elm/scope-property ["O" "encounter"] "reference"]]
                                               #elm/concatenate [#elm/string "Encounter/" #elm/scope-property ["E" "id"]]]}]
                       :return {:distinct false :expression #elm/scope-property ["O" "id"]}}
                  expr (ctu/compile {:node node :eval-context "Patient"} elm)]

              (testing "eval"
                (given (core/-eval expr {:db db} patient nil)
                  count := 1
                  [0] := "0"))

              (testing "form"
                (has-form expr
                  '(vector-query
                    (comp
                     (filter
                      (fn [O]
                        (exists
                         (fn [E]
                           (equal
                            (call "ToString" (:reference (:encounter O)))
                            (concatenate "Encounter/" (:id E))))
                         (retrieve-related "Patient" (context-resource) "Encounter"))))
                     (map
                      (fn [O] (:id O))))
                    (retrieve-related "Patient" (context-resource) "Observation"))))))

          (testing "including where clause"
            (let [elm {:type "Query"
                       :source [#elm/aliased-query-source [#elm/retrieve{:type "Observation"} "O"]]
                       :relationship
                       [{:type "With"
                         :expression #elm/retrieve{:type "Encounter"}
                         :alias "E"
                         :suchThat #elm/equal [#elm/function-ref ["ToString" #elm/source-property [#elm/scope-property ["O" "encounter"] "reference"]]
                                               #elm/concatenate [#elm/string "Encounter/" #elm/scope-property ["E" "id"]]]}]
                       :where #elm/equal [#elm/string "1" #elm/scope-property ["O" "id"]]}]

              (let [expr (ctu/compile {:node node :eval-context "Patient"} elm)]
                (testing "eval"
                  (is (empty? (core/-eval expr {:db db} patient nil))))

                (testing "form"
                  (has-form expr
                    '(vector-query
                      (comp
                       (filter
                        (fn [O] (equal "1" (:id O))))
                       (filter
                        (fn [O]
                          (exists
                           (fn [E]
                             (equal
                              (call "ToString" (:reference (:encounter O)))
                              (concatenate "Encounter/" (:id E))))
                           (retrieve-related "Patient" (context-resource) "Encounter"))))
                       distinct)
                      (retrieve-related "Patient" (context-resource) "Observation")))))

              (testing "with query hint optimize non-distinct"
                (let [ctx {:node node :eval-context "Patient"
                           :optimizations #{:non-distinct}}
                      expr (ctu/compile ctx elm)]
                  (testing "eval"
                    (is (empty? (core/-eval expr {:db db} patient nil))))

                  (testing "form"
                    (has-form expr
                      '(vector-query
                        (comp
                         (filter
                          (fn [O] (equal "1" (:id O))))
                         (filter
                          (fn [O]
                            (exists
                             (fn [E]
                               (equal
                                (call "ToString" (:reference (:encounter O)))
                                (concatenate "Encounter/" (:id E))))
                             (retrieve-related "Patient" (context-resource) "Encounter")))))
                        (retrieve-related "Patient" (context-resource) "Observation"))))))))

          (testing "two with clauses"
            (let [elm {:type "Query"
                       :source [#elm/aliased-query-source [#elm/retrieve{:type "Observation"} "O"]]
                       :relationship
                       [{:type "With"
                         :expression #elm/retrieve{:type "Encounter"}
                         :alias "E"
                         :suchThat #elm/equal [#elm/function-ref ["ToString" #elm/source-property [#elm/scope-property ["O" "encounter"] "reference"]]
                                               #elm/concatenate [#elm/string "Encounter/" #elm/scope-property ["E" "id"]]]}
                        {:type "With"
                         :expression #elm/retrieve{:type "Specimen"}
                         :alias "S"
                         :suchThat #elm/equal [#elm/function-ref ["ToString" #elm/source-property [#elm/scope-property ["O" "specimen"] "reference"]]
                                               #elm/concatenate [#elm/string "Specimen/" #elm/scope-property ["S" "id"]]]}]}]

              (let [expr (ctu/compile {:node node :eval-context "Patient"} elm)]
                (testing "eval"
                  (given (core/-eval expr {:db db} patient nil)
                    count := 1
                    [0 :fhir/type] := :fhir/Observation
                    [0 :id] := "0"))

                (testing "form"
                  (has-form expr
                    '(vector-query
                      (comp
                       (filter
                        (fn [O]
                          (exists
                           (fn [E]
                             (equal
                              (call "ToString" (:reference (:encounter O)))
                              (concatenate "Encounter/" (:id E))))
                           (retrieve-related "Patient" (context-resource) "Encounter"))))
                       (filter
                        (fn [O]
                          (exists
                           (fn [S]
                             (equal
                              (call "ToString" (:reference (:specimen O)))
                              (concatenate "Specimen/" (:id S))))
                           (retrieve-related "Patient" (context-resource) "Specimen"))))
                       distinct)
                      (retrieve-related "Patient" (context-resource) "Observation")))))

              (testing "with query hint optimize non-distinct"
                (let [ctx {:node node :eval-context "Patient"
                           :optimizations #{:non-distinct}}
                      expr (ctu/compile ctx elm)]
                  (testing "eval"
                    (given (core/-eval expr {:db db} patient nil)
                      count := 1
                      [0 :fhir/type] := :fhir/Observation
                      [0 :id] := "0"))

                  (testing "form"
                    (has-form expr
                      '(vector-query
                        (comp
                         (filter
                          (fn [O]
                            (exists
                             (fn [E]
                               (equal
                                (call "ToString" (:reference (:encounter O)))
                                (concatenate "Encounter/" (:id E))))
                             (retrieve-related "Patient" (context-resource) "Encounter"))))
                         (filter
                          (fn [O]
                            (exists
                             (fn [S]
                               (equal
                                (call "ToString" (:reference (:specimen O)))
                                (concatenate "Specimen/" (:id S))))
                             (retrieve-related "Patient" (context-resource) "Specimen")))))
                        (retrieve-related "Patient" (context-resource) "Observation"))))))))))))

  (testing "Without clause"
    (with-system-data [{:blaze.db/keys [node]} api-stub/mem-node-config]
      [[[:put {:fhir/type :fhir/Patient :id "0"}]
        [:put {:fhir/type :fhir/Encounter :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
        [:put {:fhir/type :fhir/Observation :id "0"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
               :encounter #fhir/Reference{:reference #fhir/string "Encounter/0"}}]
        [:put {:fhir/type :fhir/Observation :id "1"
               :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]]]

      (let [elm {:type "Query"
                 :source [#elm/aliased-query-source [#elm/retrieve{:type "Observation"} "O"]]
                 :relationship
                 [{:type "Without"
                   :expression #elm/retrieve{:type "Encounter"}
                   :alias "E"
                   :suchThat #elm/equal [#elm/function-ref ["ToString" #elm/source-property [#elm/scope-property ["O" "encounter"] "reference"]]
                                         #elm/concatenate [#elm/string "Encounter/" #elm/scope-property ["E" "id"]]]}]}
            expr (ctu/compile {:node node :eval-context "Patient"} elm)]
        (with-db [db node]
          (let [patient (ctu/resource db "Patient" "0")]

            (testing "eval"
              (given (core/-eval expr {:db db} patient nil)
                count := 1
                [0 :fhir/type] := :fhir/Observation
                [0 :id] := "1"))

            (testing "form"
              (has-form expr
                '(vector-query
                  (comp
                   (filter
                    (fn [O]
                      (not-exists
                       (fn [E]
                         (equal
                          (call "ToString" (:reference (:encounter O)))
                          (concatenate "Encounter/" (:id E))))
                       (retrieve-related "Patient" (context-resource) "Encounter"))))
                   distinct)
                  (retrieve-related "Patient" (context-resource) "Observation")))))))))

  (testing "Sort"
    (testing "ByExpression"
      (with-system-data [{:blaze.db/keys [node]} api-stub/mem-node-config]
        [[[:put {:fhir/type :fhir/Patient :id "0"}]
          [:put {:fhir/type :fhir/Encounter :id "0"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
                 :period #fhir/Period{:start #fhir/dateTime #system/date-time "2025-05-15"}}]
          [:put {:fhir/type :fhir/Encounter :id "1"
                 :subject #fhir/Reference{:reference #fhir/string "Patient/0"}
                 :period #fhir/Period{:start #fhir/dateTime #system/date-time "2025-05-16"}}]]]

        (let [elm {:type "Query"
                   :source
                   [#elm/aliased-query-source [#elm/retrieve{:type "Encounter"} "E"]]
                   :sort
                   {:type "SortClause",
                    :by
                    [{:type "ByExpression"
                      :expression
                      {:type "Property"
                       :path "start.value"
                       :source
                       {:type "IdentifierRef"
                        :name "period"
                        :resultTypeName "{http://hl7.org/fhir}Period"}
                       :resultTypeName "{http://hl7.org/fhir}dateTime"}
                      :resultTypeName "{urn:hl7-org:elm-types:r1}DateTime"
                      :direction "asc"}]}}
              expr (ctu/compile {:node node :eval-context "Patient"} elm)]
          (with-db [db node]
            (let [patient (ctu/resource db "Patient" "0")]

              (testing "eval"
                (is (= ["0" "1"] (map :id (core/-eval expr {:db db} patient nil))))))))))))

(deftest compile-query-medication-reference-test
  (with-system-data [{:blaze.db/keys [node]} api-stub/mem-node-config]
    [[[:put {:fhir/type :fhir/Patient :id "0"}]
      [:put {:fhir/type :fhir/MedicationAdministration :id "0"
             :medication #fhir/Reference{:reference #fhir/string "Medication/0"}
             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
      [:put {:fhir/type :fhir/MedicationAdministration :id "1"
             :medication #fhir/Reference{:reference #fhir/string "Medication/1"}
             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
      [:put {:fhir/type :fhir/MedicationStatement :id "0"
             :medication #fhir/Reference{:reference #fhir/string "Medication/0"}
             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
      [:put {:fhir/type :fhir/MedicationStatement :id "1"
             :medication #fhir/Reference{:reference #fhir/string "Medication/1"}
             :subject #fhir/Reference{:reference #fhir/string "Patient/0"}}]
      [:put {:fhir/type :fhir/Medication :id "0"}]
      [:put {:fhir/type :fhir/Medication :id "1"}]]]

    (doseq [medication-type ["MedicationAdministration"
                             "MedicationStatement"]]
      (let [elm {:type "Query"
                 :source [(elm/aliased-query-source [(elm/retrieve {:type medication-type}) "M"])]
                 :where #elm/contains[#elm/list [#elm/string "Medication/0"] #elm/function-ref["ToString" #elm/source-property [#elm/scope-property ["M" "medication"] "reference"]]]}

            expr (ctu/compile {:node node :eval-context "Patient"
                               :optimizations #{:first :non-distinct}} elm)]
        (with-db [db node]
          (let [expr (c/optimize expr db)
                patient (ctu/resource db "Patient" "0")]

            (testing "eval"
              (given (into [] (core/-eval expr {:db db} patient nil))
                count := 1
                [0 :fhir/type] := (keyword "fhir" medication-type)
                [0 :id] := "0"))

            (testing "form"
              (has-form expr
                (list 'eduction-query
                      '(matcher [["medication" "Medication/0"]])
                      (list 'retrieve-related "Patient" '(context-resource) medication-type))))

            (testing "the form compiles to an equal expression"
              (is (= expr (c/compile {:node node :eval-context "Patient"} (c/form expr)))))))))

    (testing "in Unfiltered context"
      (let [elm {:type "Query"
                 :source [(elm/aliased-query-source [(elm/retrieve {:type "MedicationStatement"}) "M"])]
                 :where #elm/contains[#elm/list [#elm/string "Medication/0"] #elm/function-ref["ToString" #elm/source-property [#elm/scope-property ["M" "medication"] "reference"]]]}

            expr (ctu/compile {:node node :eval-context "Unfiltered"
                               :optimizations #{:first :non-distinct}} elm)]
        (with-db [db node]
          (let [expr (c/optimize expr db)]

            (testing "eval"
              (given (into [] (core/-eval expr {:db db} nil nil))
                count := 1
                [0 :fhir/type] := :fhir/MedicationStatement
                [0 :id] := "0"))

            (testing "form"
              (has-form expr
                '(eduction-query
                  (matcher [["medication" "Medication/0"]])
                  (retrieve "MedicationStatement"))))

            (testing "the form compiles to an equal expression"
              (is (= expr (c/compile {:node node :eval-context "Unfiltered"} (c/form expr)))))))))

    (testing "empty list in contains optimizes to an overall empty list"
      (let [elm {:type "Query"
                 :source [(elm/aliased-query-source [(elm/retrieve {:type "MedicationAdministration"}) "M"])]
                 :where #elm/contains[#elm/list [] #elm/function-ref["ToString" #elm/source-property [#elm/scope-property ["M" "medication"] "reference"]]]}

            expr (ctu/compile {:node node :eval-context "Patient"
                               :optimizations #{:first :non-distinct}} elm)]
        (with-db [db node]
          (let [expr (c/optimize expr db)
                patient (ctu/resource db "Patient" "0")]

            (testing "eval"
              (is (empty? (core/-eval expr {:db db} patient nil))))

            (testing "form"
              (has-form expr []))))))))

;; 10.3. AliasRef
;;
;; The AliasRef expression allows for the reference of a specific source within
;; the scope of a query.
(deftest compile-alias-ref-test
  (let [expr (ctu/compile {} {:type "AliasRef" :name "foo"})]
    (testing "eval"
      (is (= ::result (core/-eval expr {} nil {"foo" ::result}))))

    (testing "form"
      (has-form expr 'foo))))

;; 10.7. IdentifierRef
;;
;; The IdentifierRef type defines an expression that references an identifier
;; that is either unresolved, or has been resolved to an attribute in an
;; unambiguous iteration scope such as a sort. Implementations should attempt to
;; resolve the identifier, only throwing an error at compile-time (or run-time
;; for an interpretive system) if the identifier reference cannot be resolved.
(deftest compile-identifier-ref-test
  (let [expr (ctu/compile {} {:type "IdentifierRef" :name "foo"})]

    (testing "form"
      (has-form expr '(:foo (current)))))

  (testing "the value of a FHIR decimal with an extreme exponent"
    (let [expr (ctu/compile {} {:type "IdentifierRef" :name "value"})]
      (are [value res] (= res (core/-eval expr nil nil (type/decimal value)))
        5E-11M 5E-11M
        (bigdec "1E-2147483647") 0M
        (bigdec "1E+2147483648") nil))))

;; TODO 10.9. QueryLetRef
;;
;; The QueryLetRef expression allows for the reference of a specific let
;; definition within the scope of a query.

(deftest compile-query-form-test
  (testing "unknown transducer"
    (given (ba/try-anomaly (ctu/compile-form {} '(vector-query (foo) [1])))
      ::anom/category := ::anom/incorrect
      ::anom/message := "Invalid transducer form `(foo)` in query."))

  (testing "transducer that isn't a list"
    (given (ba/try-anomaly (ctu/compile-form {} '(vector-query 1 [1])))
      ::anom/category := ::anom/incorrect
      ::anom/message := "Invalid transducer form `1` in query."))

  (testing "filter without function"
    (given (ba/try-anomaly (ctu/compile-form {} '(vector-query (filter 1) [1])))
      ::anom/category := ::anom/incorrect
      ::anom/message := "Invalid transducer form `1` in query."))

  (testing "matcher on a source that isn't a retrieve"
    (given (ba/try-anomaly (ctu/compile-form {} '(vector-query (matcher []) [1])))
      ::anom/category := ::anom/incorrect
      ::anom/message := "Invalid source `[1]` of a query with a matcher.")))

(deftest resolve-refs-query-test
  (let [expression-defs {"X" {:expression 2} "Y" {:expression [1]}}]
    (testing "return clause"
      (let [expr (ctu/compile-form {} '(vector-query (map (fn [A] (expr-ref "X"))) (expr-ref "Y")))]
        (has-form (core/-resolve-refs expr expression-defs)
          '(vector-query (map (fn [A] 2)) [1]))))

    (testing "sort by expression"
      (let [expr (ctu/compile-form {} '(sorted-vector-query distinct (expr-ref "Y") [asc (expr-ref "X")]))]
        (has-form (core/-resolve-refs expr expression-defs)
          '(sorted-vector-query distinct [1] [asc 2]))))))

(deftest parse-query-test
  (testing "more than one source"
    (given (ba/try-anomaly
            (ctu/parse {} {:type "Query"
                           :source [{:alias "A" :expression #elm/list []}
                                    {:alias "B" :expression #elm/list []}]}))
      ::anom/category := ::anom/unsupported
      ::anom/message := "Unsupported number of 2 sources in query.")))
