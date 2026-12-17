(ns blaze.elm.compiler.forms-doc-test
  "Keeps the reference of forms in the CQL implementation docs complete."
  (:require
   [blaze.elm.compiler]
   [blaze.elm.compiler.core :as core]
   [blaze.test-util :as tu]
   [clojure.set :as set]
   [clojure.spec.test.alpha :as st]
   [clojure.string :as str]
   [clojure.test :as test :refer [deftest is testing]]))

(st/instrument)

(test/use-fixtures :each tu/fixture)

(def ^:private doc-path
  "../../docs/implementation/cql.md")

(defn- forms-section
  "Returns the lines of the section `Forms` of the markdown `lines`."
  [lines]
  (->> (drop-while #(not= "## Forms" %) lines)
       (rest)
       (take-while #(not (str/starts-with? % "## ")))))

(defn- table-head
  "Returns the head of the form in the first column of the table row `line`, or
  nil if `line` isn't a table row starting with a form."
  [line]
  (some->> (re-find #"^\|\s*`\(([^\s()`]+)" line) second symbol))

(defn- documented-heads [doc]
  (into #{} (keep table-head) (forms-section (str/split-lines doc))))

(defn- compile-op-heads
  "Returns the dispatch values of `compile-op` without the default method and
  the methods of tests, which are namespaced symbols."
  []
  (into #{} (filter #(and (symbol? %) (nil? (namespace %))))
        (keys (methods core/compile-op))))

(deftest forms-doc-test
  (let [documented (documented-heads (slurp doc-path))
        compiled (compile-op-heads)]

    (testing "the docs contain forms"
      (is (< 100 (count documented))))

    (testing "every form with a compile method is documented"
      (is (= #{} (set/difference compiled documented))))

    (testing "every documented form has a compile method"
      (is (= #{} (set/difference documented compiled))))))
