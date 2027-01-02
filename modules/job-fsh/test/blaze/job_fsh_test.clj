(ns blaze.job-fsh-test
  (:require
   [blaze.job-fsh :as job-fsh]
   [blaze.job-fsh-spec]
   [blaze.test-util :as tu]
   [clojure.java.io :as io]
   [clojure.spec.test.alpha :as st]
   [clojure.string :as str]
   [clojure.test :as test :refer [are deftest is testing]])
  (:import
   [java.nio.file Files]
   [java.nio.file.attribute FileAttribute]))

(set! *warn-on-reflection* true)
(st/instrument)

(test/use-fixtures :each tu/fixture)

(defn- lines [& lines]
  (str (str/join "\n" lines) "\n"))

(deftest fsh-test
  (testing "required code from a value set"
    (is (= (lines
            "// Generated from the parameters.edn of the job module. Don't edit."
            ""
            "RuleSet: CompactJobParameterCodes"
            "* #column-family \"Column Family\""
            ""
            "RuleSet: CompactJobInputs"
            "* input ^slicing.discriminator.type = #pattern"
            "* input ^slicing.discriminator.path = \"type\""
            "* input ^slicing.rules = #open"
            "* input contains columnFamily 1..1"
            "* input[columnFamily] ^short = \"Column Family\""
            "* input[columnFamily] ^definition = \"The column family.\""
            "* input[columnFamily].type = CompactJobParameter#column-family"
            "* input[columnFamily].value[x] only code"
            "* input[columnFamily].valueCode from ColumnFamily"
            ""
            "RuleSet: CompactOperationParameters"
            "* parameter[+]"
            "  * name = #column-family"
            "  * use = #in"
            "  * min = 1"
            "  * max = \"1\""
            "  * documentation = \"The column family.\""
            "  * type = #code"
            "  * binding"
            "    * strength = #required"
            "    * valueSet = \"https://blaze-server.org/fhir/ValueSet/ColumnFamily\""
            ""
            "RuleSet: CompactParametersSlices"
            "* parameter ^slicing.discriminator.type = #value"
            "* parameter ^slicing.discriminator.path = \"name\""
            "* parameter ^slicing.rules = #open"
            "* parameter contains columnFamily 1..1"
            "* parameter[columnFamily] ^short = \"Column Family\""
            "* parameter[columnFamily].name = \"column-family\""
            "* parameter[columnFamily].value[x] 1..1"
            "* parameter[columnFamily].value[x] only code"
            "* parameter[columnFamily].valueCode from ColumnFamily")
           (job-fsh/fsh
            {:id "compact"
             :name "Compact"
             :parameters
             [{:code "column-family"
               :type :code
               :required true
               :value-set "ColumnFamily"
               :short "Column Family"
               :definition "The column family."}]}))))

  (testing "optional decimal with unit, bounds and default"
    (is (= (lines
            "// Generated from the parameters.edn of the job module. Don't edit."
            ""
            "RuleSet: DiskPerfJobParameterCodes"
            "* #file-size \"File Size\""
            ""
            "RuleSet: DiskPerfJobInputs"
            "* input ^slicing.discriminator.type = #pattern"
            "* input ^slicing.discriminator.path = \"type\""
            "* input ^slicing.rules = #open"
            "* input contains fileSize 0..1"
            "* input[fileSize] ^short = \"File Size\""
            "* input[fileSize] ^definition = \"The size. Defaults to 4 GiBy.\""
            "* input[fileSize].type = DiskPerfJobParameter#file-size"
            "* input[fileSize].value[x] only Quantity"
            "* input[fileSize].valueQuantity.value 1..1"
            "* input[fileSize].valueQuantity.system 1..1"
            "* input[fileSize].valueQuantity.system = UCUM"
            "* input[fileSize].valueQuantity.code 1..1"
            "* input[fileSize].valueQuantity.code = #GiBy \"gibibyte\""
            "* input[fileSize].valueQuantity.value ^minValueDecimal = 0.5"
            "* input[fileSize].valueQuantity.value ^maxValueDecimal = 64"
            ""
            "RuleSet: DiskPerfOperationParameters"
            "* parameter[+]"
            "  * name = #file-size"
            "  * use = #in"
            "  * min = 0"
            "  * max = \"1\""
            "  * documentation = \"The size. The value is given in gibibyte. Has to be between 0.5 and 64. Defaults to 4.\""
            "  * type = #decimal"
            ""
            "RuleSet: DiskPerfParametersSlices"
            "* parameter ^slicing.discriminator.type = #value"
            "* parameter ^slicing.discriminator.path = \"name\""
            "* parameter ^slicing.rules = #open"
            "* parameter contains fileSize 0..1"
            "* parameter[fileSize] ^short = \"File Size\""
            "* parameter[fileSize].name = \"file-size\""
            "* parameter[fileSize].value[x] 1..1"
            "* parameter[fileSize].value[x] only decimal"
            "* parameter[fileSize].valueDecimal ^minValueDecimal = 0.5"
            "* parameter[fileSize].valueDecimal ^maxValueDecimal = 64")
           (job-fsh/fsh
            {:id "disk-perf"
             :name "DiskPerf"
             :parameters
             [{:code "file-size"
               :type :decimal
               :unit {:code "GiBy" :display "gibibyte"}
               :min 0.5M
               :max 64M
               :default 4M
               :short "File Size"
               :definition "The size."}]}))))

  (testing "bounds of an integer without unit"
    (are [bounds rules documentation]
         (let [fsh (job-fsh/fsh
                    {:id "foo"
                     :name "Foo"
                     :parameters
                     [(merge
                       {:code "count"
                        :type :positiveInt
                        :short "Count"
                        :definition "The count."}
                       bounds)]})]
           (and (every? #(str/includes? fsh %) rules)
                (str/includes? fsh (format "* documentation = \"%s\"" documentation))))

      {:max 1024}
      ["* input[count].valuePositiveInt ^maxValuePositiveInt = 1024"
       "* parameter[count].valuePositiveInt ^maxValuePositiveInt = 1024"]
      "The count. Has to be at most 1024."

      {:min 2}
      ["* input[count].valuePositiveInt ^minValuePositiveInt = 2"
       "* parameter[count].valuePositiveInt ^minValuePositiveInt = 2"]
      "The count. Has to be at least 2."

      {}
      []
      "The count.")))

(def ^:private edn
  "{:id \"foo\" :name \"Foo\" :parameters [{:code \"count\" :type :positiveInt :short \"Count\" :definition \"The count.\"}]}")

(deftest main-test
  (let [dir (.toFile (Files/createTempDirectory "blaze" (make-array FileAttribute 0)))
        file (str (io/file dir "parameters.edn"))
        out-dir (io/file dir "out")]
    (spit file edn)

    (testing "creates the directory"
      (is (= "Generated FSH for 1 jobs.\n"
             (with-out-str (job-fsh/-main (str out-dir) file))))

      (is (str/includes? (slurp (io/file out-dir "foo-parameters.fsh"))
                         "RuleSet: FooJobInputs")))

    (testing "removes stale files"
      (spit (io/file out-dir "stale.fsh") "")
      (job-fsh/generate (str out-dir) [file])

      (is (= ["foo-parameters.fsh"] (vec (.list out-dir)))))))
