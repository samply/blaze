(ns blaze.elm.compiler.library.patient-criteria-test
  (:require
   [blaze.elm.compiler.library.patient-criteria :as patient-criteria]
   [blaze.elm.compiler.library.patient-criteria-spec]
   [blaze.test-util :as tu]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [are deftest is testing]]
   [juxt.iota :refer [given]]))

(st/instrument)

(test/use-fixtures :each tu/fixture)

(def ^:private gender
  '(call "ToString" (:gender (singleton-from (retrieve-resource)))))

(defn- gender= [value]
  (list 'equal gender value))

(def ^:private has-condition
  '(exists (retrieve-related "Patient" (context-resource) "Condition")))

(deftest split-test
  (testing "gender comparisons are replaced by clauses"
    (are [form clauses leftover]
         (= {:clauses clauses :leftover leftover} (patient-criteria/split form))

      (gender= "female")
      [["gender" "female"]]
      true

      (list 'equal "female" gender)
      [["gender" "female"]]
      true

      (list 'or (gender= "female") (gender= "male"))
      [["gender" "female" "male"]]
      true

      (list 'or (list 'or (gender= "female") (gender= "male")) (gender= "other"))
      [["gender" "female" "male" "other"]]
      true

      (list 'or (gender= "female") (list 'or (gender= "male") (gender= "female")))
      [["gender" "female" "male"]]
      true

      (list 'and (gender= "female") has-condition)
      [["gender" "female"]]
      (list 'and true has-condition)

      (list 'and has-condition (gender= "female"))
      [["gender" "female"]]
      (list 'and has-condition true)

      (list 'and (list 'or (gender= "female") (gender= "male")) (list 'not has-condition))
      [["gender" "female" "male"]]
      (list 'and true (list 'not has-condition))

      (list 'and (gender= "female") (gender= "male"))
      [["gender" "female"] ["gender" "male"]]
      '(and true true)

      (list 'and nil (gender= "female"))
      [["gender" "female"]]
      '(and nil true)

      (list 'and (list 'and has-condition '(expr-ref "A")) (list 'and '(expr-ref "B") (gender= "female")))
      [["gender" "female"]]
      (list 'and (list 'and has-condition '(expr-ref "A")) (list 'and '(expr-ref "B") true))))

  (testing "the clauses don't contain duplicates"
    (let [same-operands #(list 'and % %)
          nested-and (nth (iterate same-operands (gender= "female")) 3)]
      (is (= [["gender" "female"]] (:clauses (patient-criteria/split nested-and)))))

    (testing "of different depth"
      (is (= [["gender" "female"] ["gender" "male"]]
             (:clauses
              (patient-criteria/split
               (list 'and
                     (list 'and (gender= "female") (gender= "male"))
                     (gender= "female"))))))))

  (testing "everything else stays leftover as a whole"
    (are [form] (= {:clauses [] :leftover form} (patient-criteria/split form))
      nil
      true
      false
      has-condition
      '(expr-ref "A")
      (list 'and has-condition has-condition)

      ;; an or with another operand
      (list 'or (gender= "female") has-condition)
      (list 'or has-condition (gender= "female"))
      (list 'or nil (gender= "female"))
      (list 'or (gender= "female") (list 'and (gender= "male") has-condition))

      ;; other operators
      (list 'not (gender= "female"))
      (list 'xor (gender= "female") (gender= "male"))
      (list 'if has-condition (gender= "female") (gender= "male"))
      (list 'equivalent gender "female")

      ;; other operands
      (list 'equal gender nil)
      (list 'equal gender gender)
      (list 'equal gender '(expr-ref "Gender"))
      (list 'equal "female" "female")
      '(equal (:gender (singleton-from (retrieve-resource))) "female")
      '(equal (call "ToString" (:gender P)) "female")
      '(equal (call "ToString" (:language (singleton-from (retrieve-resource)))) "de")
      '(equal (call "ToDate" (:birthDate (singleton-from (retrieve-resource)))) "2020")

      ;; a user-defined function
      (list (list 'fn [] (gender= "female")))))

  (testing "the leftover keeps the metadata of its forms"
    (let [has-condition (vary-meta has-condition assoc ::key ::value)]
      (given (patient-criteria/split (list 'and (gender= "female") has-condition))
        [:leftover #(nth % 2) meta ::key] := ::value))

    (let [form (vary-meta has-condition assoc ::key ::value)]
      (is (= ::value (-> (patient-criteria/split form) :leftover meta ::key))))))
