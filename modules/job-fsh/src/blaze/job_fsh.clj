(ns blaze.job-fsh
  "Generates FSH RuleSets from the description of the parameters of a job.

  The RuleSets are inserted by the hand-written FSH of the Implementation
  Guide. See the README of this module."
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.string :as str]))

(set! *warn-on-reflection* true)

(def ^:private value-set-base "https://blaze-server.org/fhir/ValueSet/")

(defn- upper-first [s]
  (str (str/upper-case (subs s 0 1)) (subs s 1)))

(defn- slice-name
  "Returns the camel-cased form of the kebab-cased `code`."
  [code]
  (let [[word & words] (str/split code #"-")]
    (str/join (cons word (map upper-first words)))))

(defn- path-rule [path rule]
  (format "* %s %s" path rule))

(defn- slicing-rules [path discriminator-type discriminator-path]
  [(path-rule path (str "^slicing.discriminator.type = #" discriminator-type))
   (path-rule path (format "^slicing.discriminator.path = \"%s\"" discriminator-path))
   (path-rule path "^slicing.rules = #open")])

(defn- cardinality [{:keys [required]}]
  (if required "1..1" "0..1"))

(defn- contains-rule [path {:keys [code] :as param}]
  (format "* %s contains %s %s" path (slice-name code) (cardinality param)))

(defn- bound-rules [path {:keys [type min max]}]
  (let [type (upper-first (name type))]
    (cond-> []
      min (conj (path-rule path (format "^minValue%s = %s" type min)))
      max (conj (path-rule path (format "^maxValue%s = %s" type max))))))

(defn- value-path [path type]
  (str path ".value" (upper-first type)))

(defn- simple-value-rules [path {:keys [type value-set] :as param}]
  (let [value-path (value-path path (name type))]
    (-> [(path-rule (str path ".value[x]") (str "only " (name type)))]
        (cond-> value-set (conj (path-rule value-path (str "from " value-set))))
        (into (bound-rules value-path param)))))

(defn- quantity-value-rules [path {{:keys [code display]} :unit :as param}]
  (let [quantity-path (value-path path "Quantity")
        value-path (str quantity-path ".value")]
    (into
     [(path-rule (str path ".value[x]") "only Quantity")
      (path-rule value-path "1..1")
      (path-rule (str quantity-path ".system") "1..1")
      (path-rule (str quantity-path ".system") "= UCUM")
      (path-rule (str quantity-path ".code") "1..1")
      (path-rule (str quantity-path ".code") (format "= #%s \"%s\"" code display))]
     (bound-rules value-path param))))

(defn- default-sentence [{:keys [default]} unit-code]
  (when default
    (str "Defaults to " default (when unit-code (str " " unit-code)) ".")))

(defn- job-definition [{:keys [definition unit] :as param}]
  (str/join " " (cond-> [definition]
                  (:default param) (conj (default-sentence param (:code unit))))))

(defn- bounds-sentence [{:keys [min max]}]
  (cond
    (and min max) (format "Has to be between %s and %s." min max)
    min (format "Has to be at least %s." min)
    max (format "Has to be at most %s." max)))

(defn- operation-documentation
  "Returns the documentation of an operation parameter.

  Names the unit and the bounds, because an OperationDefinition has no elements
  for them."
  [{:keys [definition unit] :as param}]
  (str/join " " (remove nil? [definition
                              (some->> (:display unit) (format "The value is given in %s."))
                              (bounds-sentence param)
                              (default-sentence param nil)])))

(defn- code-rule [{:keys [code short]}]
  (format "* #%s \"%s\"" code short))

(defn- input-rules [code-system {:keys [code short unit] :as param}]
  (let [path (format "input[%s]" (slice-name code))]
    (into
     [(contains-rule "input" param)
      (path-rule path (format "^short = \"%s\"" short))
      (path-rule path (format "^definition = \"%s\"" (job-definition param)))
      (path-rule (str path ".type") (format "= %s#%s" code-system code))]
     (if unit
       (quantity-value-rules path param)
       (simple-value-rules path param)))))

(defn- operation-parameter-rules
  [{:keys [code type required value-set] :as param}]
  (cond->
   ["* parameter[+]"
    (str "  * name = #" code)
    "  * use = #in"
    (str "  * min = " (if required 1 0))
    "  * max = \"1\""
    (format "  * documentation = \"%s\"" (operation-documentation param))
    (str "  * type = #" (name type))]
    value-set
    (conj "  * binding"
          "    * strength = #required"
          (format "    * valueSet = \"%s%s\"" value-set-base value-set))))

(defn- parameters-slice-rules [{:keys [code short] :as param}]
  (let [path (format "parameter[%s]" (slice-name code))]
    (into
     [(contains-rule "parameter" param)
      (path-rule path (format "^short = \"%s\"" short))
      (path-rule (str path ".name") (format "= \"%s\"" code))
      (path-rule (str path ".value[x]") "1..1")]
     (simple-value-rules path param))))

(defn- rule-set [name rules]
  (str/join "\n" (cons (str "RuleSet: " name) rules)))

(defn fsh
  "Returns the FSH with the RuleSets of the job with `description`."
  {:arglists '([description])}
  [{:keys [name parameters]}]
  (str
   (str/join
    "\n\n"
    ["// Generated from the parameters.edn of the job module. Don't edit."
     (rule-set (str name "JobParameterCodes")
               (map code-rule parameters))
     (rule-set (str name "JobInputs")
               (into (slicing-rules "input" "pattern" "type")
                     (mapcat (partial input-rules (str name "JobParameter")))
                     parameters))
     (rule-set (str name "OperationParameters")
               (mapcat operation-parameter-rules parameters))
     (rule-set (str name "ParametersSlices")
               (into (slicing-rules "parameter" "value" "name")
                     (mapcat parameters-slice-rules)
                     parameters))])
   "\n"))

(defn- generate-file [dir file]
  (let [{:keys [id] :as description} (edn/read-string (slurp file))
        target (io/file dir (str id "-parameters.fsh"))]
    (io/make-parents target)
    (spit target (fsh description))))

(defn generate
  "Writes the FSH of the jobs described in `files` into `dir`, one file per job.

  Deletes all other files in `dir`."
  [dir files]
  (run! io/delete-file (.listFiles (io/file dir)))
  (run! (partial generate-file dir) files))

(defn -main [dir & files]
  (generate dir files)
  (println "Generated FSH for" (count files) "jobs."))
