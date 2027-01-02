(ns blaze.job.parameter
  "Parameters of jobs.

  Each job module describes the parameters of its job in an EDN file. This
  namespace derives everything from that description that deals with parameters
  in the code: specs of values, the parameters of a job and the param specs of
  the operation creating the job. The Implementation Guide is generated from the
  same description by the module `job-fsh`."
  (:refer-clojure :exclude [str])
  (:require
   [blaze.anomaly :as ba :refer [when-ok]]
   [blaze.fhir.canonical :as canonical]
   [blaze.job.util :as job-util]
   [blaze.util :refer [str]]
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [jsonista.core :as j]))

(set! *warn-on-reflection* true)

(def ^:private ucum "http://unitsofmeasure.org")

(defn- value-set-codes
  "Returns the codes of the value set with `name`, which includes the whole
  CodeSystem of the same name."
  [name]
  (with-open [rdr (io/reader (io/resource (format "blaze/db/CodeSystem-%s.json" name)))]
    (mapv :code (:concept (j/read-value rdr j/keyword-keys-object-mapper)))))

(defn- assoc-codes [{:keys [value-set] :as param}]
  (cond-> param value-set (assoc :codes (value-set-codes value-set))))

(defn read-description
  "Reads the description of the parameters of a job from the classpath resource
  with `name`.

  Adds the allowed `:codes` to each parameter with a value set."
  [name]
  (-> (edn/read-string (slurp (io/resource name)))
      (update :parameters (partial mapv assoc-codes))))

(defn- find-param [{:keys [parameters]} code]
  (some #(when (= code (:code %)) %) parameters))

(defn- absolute-url? [x]
  (and (string? x) (some? (re-matches #"[a-zA-Z][a-zA-Z0-9+.\-]*:\S+" x))))

(defn- in-bounds? [{:keys [min max]} value]
  (and (or (nil? min) (<= min value))
       (or (nil? max) (<= value max))))

(defmulti ^:private valid-value?
  "Returns true if the plain `value` is valid for `param`."
  {:arglists '([param value])}
  (fn [{:keys [type]} _] type))

(defmethod valid-value? :code [{:keys [codes]} value]
  (boolean (some #{value} codes)))

(defmethod valid-value? :canonical [_ value]
  (absolute-url? value))

(defmethod valid-value? :decimal [param value]
  (and (decimal? value) (in-bounds? param value)))

(defmethod valid-value? :positiveInt [param value]
  (and (pos-int? value) (in-bounds? param value)))

(defn- join-or [strings]
  (if (< 1 (count strings))
    (str (str/join ", " (butlast strings)) " or " (last strings))
    (first strings)))

(defn- bounds-text [{:keys [min max]}]
  (cond
    (and min max) (format " between %s and %s" min max)
    min (format " of at least %s" min)
    max (format " of at most %s" max)))

(defmulti ^:private expectation
  "Returns a text describing the valid values of `param`."
  {:arglists '([param])}
  :type)

(defmethod expectation :code [{:keys [codes]}]
  (str "one of " (join-or (mapv #(str "`" % "`") codes))))

(defmethod expectation :canonical [_]
  "an absolute URL")

(defmethod expectation :decimal [{:keys [unit] :as param}]
  (cond-> (str "a decimal" (bounds-text param))
    unit (str " " (:code unit))))

(defmethod expectation :positiveInt [param]
  (str "an integer" (bounds-text (update param :min #(or % 1)))))

(defn value-spec
  "Returns a predicate usable as spec for plain values of the parameter with
  `code` of `description`."
  [description code]
  (partial valid-value? (find-param description code)))

(defn- value-anom [param actual]
  (ba/incorrect (format "Should be %s but %s." (expectation param) actual)))

(defn- check-value
  "Returns the plain `value` or an anomaly if it isn't valid for `param`."
  [param value]
  (cond
    (nil? value) (value-anom param "has no value")
    (valid-value? param value) value
    :else (value-anom param (format "was `%s`" value))))

(defn- check-type [expected-type {:fhir/keys [type] :as value}]
  (if (= expected-type type)
    value
    (ba/incorrect
     (format "Should be of type `%s` but was of type `%s`."
             (name expected-type) (name type)))))

(defn- fhir-type [{:keys [type]}]
  (keyword "fhir" (name type)))

(defn- coerce-value
  "Returns the plain value of the FHIR `value` of an operation parameter or an
  anomaly if it isn't valid for `param`.

  Accepts other types with a valid plain value, like a string instead of a code."
  [param {plain-value :value :as value}]
  (if (or (nil? value) (valid-value? param plain-value))
    (check-value param plain-value)
    (when-ok [_ (check-type (fhir-type param) value)]
      (check-value param plain-value))))

(defn param-specs
  "Returns the specs of the parameters of `description` for use with
  `blaze.fhir.util/coerce-params`."
  [{:keys [parameters]}]
  (into
   {}
   (map
    (fn [{:keys [code required] :as param}]
      [code (cond-> {:action :copy
                     :coerce (partial coerce-value param)}
              required (assoc :required true))]))
   parameters))

(defn- check-unit [{:keys [code]} {:keys [system] :as quantity}]
  (if (and (= ucum (:value system)) (= code (-> quantity :code :value)))
    quantity
    (ba/incorrect
     (format "Should have the unit code `%s` of the system `%s`." code ucum))))

(defn- plain-value
  "Returns the plain value of the FHIR `value` of a job input, nil if there is
  none or an anomaly if its type or unit doesn't fit to `param`."
  [{:keys [unit] :as param} value]
  (cond
    (nil? value) nil

    unit
    (when-ok [quantity (check-type :fhir/Quantity value)
              quantity (check-unit unit quantity)]
      (-> quantity :value :value))

    :else
    (when-ok [value (check-type (fhir-type param) value)]
      (:value value))))

(defn- input-anom [issue msg]
  (ba/incorrect msg :fhir/issue issue :fhir.issue/expression "Task.input"))

(defn- missing-anom [code]
  (input-anom "required" (format "Missing required parameter `%s`." code)))

(defn- duplicate-anom [code]
  (input-anom "value" (format "The parameter `%s` is given more than once." code)))

(defn- unknown-anom [description code]
  (input-anom
   "value"
   (format "Unknown parameter `%s`. Should be %s." code
           (expectation {:type :code :codes (mapv :code (:parameters description))}))))

(defn- invalid-anom [code {:cognitect.anomalies/keys [message]}]
  (input-anom "value" (format "Invalid value for parameter `%s`. %s" code message)))

(defn- param-value [{:keys [code] :as param} {:keys [value]}]
  (-> (when-ok [value (plain-value param value)]
        (check-value param value))
      (ba/exceptionally (partial invalid-anom code))))

(defn- assoc-param [inputs-by-code params {:keys [code required] :as param}]
  (let [[input & more] (inputs-by-code code)]
    (cond
      more (duplicate-anom code)
      input (when-ok [value (param-value param input)]
              (assoc params (keyword code) value))
      required (missing-anom code)
      :else params)))

(defn- parameter-system [{:keys [name]}]
  (canonical/url (str "CodeSystem/" name "JobParameter")))

(defn job-params
  "Returns the parameters of `job` as map from keyword to plain value.

  Only inputs with a type from the CodeSystem of `description` count. Parameters
  that aren't given don't appear in the map.

  Returns an anomaly if a parameter is unknown, missing, given more than once or
  has an invalid value."
  {:arglists '([description job])}
  [{:keys [parameters] :as description} {:keys [input]}]
  (let [code (comp (partial job-util/code-value (parameter-system description)) :type)
        inputs-by-code (dissoc (group-by code input) nil)]
    (if-let [code (some #(when-not (find-param description %) %) (keep code input))]
      (unknown-anom description code)
      (reduce
       (fn [params param]
         (let [params (assoc-param inputs-by-code params param)]
           (cond-> params (ba/anomaly? params) reduced)))
       {}
       parameters))))

(defn with-defaults
  "Adds the default values of `description` to `params` for all parameters not
  given."
  {:arglists '([description params])}
  [{:keys [parameters]} params]
  (reduce
   (fn [params {:keys [code default]}]
     (cond-> params
       (and (some? default) (not (contains? params (keyword code))))
       (assoc (keyword code) default)))
   params
   parameters))
