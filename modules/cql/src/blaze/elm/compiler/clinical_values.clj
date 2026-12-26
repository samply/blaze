(ns blaze.elm.compiler.clinical-values
  "3. Clinical Values

  Section numbers are according to
  https://cql.hl7.org/04-logicalspecification.html."
  (:require
   [blaze.anomaly :as ba :refer [throw-anom]]
   [blaze.elm.code :as code]
   [blaze.elm.code-system :as code-system]
   [blaze.elm.compiler.core :as core]
   [blaze.elm.concept :refer [concept]]
   [blaze.elm.date-time :as date-time]
   [blaze.elm.quantity :refer [quantity]]
   [blaze.elm.ratio :refer [ratio]]
   [blaze.elm.value-set :as vs]))

;; 3.1. Code
(defn- find-code-system-def
  "Returns the code-system-def with `name` from `library` or nil if not found."
  {:arglists '([library name])}
  [{{code-system-defs :def} :codeSystems} name]
  (some #(when (= name (:name %)) %) code-system-defs))

(defn- code-system-not-found-anom [name]
  (ba/not-found
   (format "Can't find the code system `%s`." name)
   :name name))

(defn- resolve-code-system-def
  "Returns the code-system-def with `name` from `library` or throws a not-found
  anomaly."
  [library name]
  (or (find-code-system-def library name)
      (throw-anom (code-system-not-found-anom name))))

(defmethod core/parse* :elm.compiler.type/code
  [{:keys [library]} {{system-name :name} :system :keys [code]}]
  ;; TODO: look into other libraries (:libraryName)
  (let [{system :id :keys [version]} (resolve-code-system-def library system-name)]
    (list 'code system version code)))

(defmethod core/compile-op 'code
  [_ form]
  (let [[system version code] (core/operands form 3)]
    (code/code system version code)))

;; 3.2. CodeDef
;;
;; Not needed because it's not an expression.

;; 3.3. CodeRef
(defn- find-code-def
  "Returns the code-def with `name` from `library` or nil if not found."
  {:arglists '([library name])}
  [{{code-defs :def} :codes} name]
  (some #(when (= name (:name %)) %) code-defs))

(defmethod core/parse* :elm.compiler.type/code-ref
  [{:keys [library]} {:keys [name]}]
  ;; TODO: look into other libraries (:libraryName)
  (when-let [{{system-name :name} :codeSystem code :id} (find-code-def library name)]
    (when system-name
      (let [{system :id :keys [version]} (resolve-code-system-def library system-name)]
        (list 'code system version code)))))

;; 3.4. CodeSystemDef
;;
;; Not needed because it's not an expression.

;; 3.5. CodeSystemRef
(defn- code-system-form [{system :id :keys [version]}]
  (if version
    (list 'code-system system version)
    (list 'code-system system)))

(defmethod core/parse* :elm.compiler.type/code-system-ref
  [{:keys [library]} {:keys [name]}]
  ;; TODO: look into other libraries (:libraryName)
  (code-system-form (resolve-code-system-def library name)))

(defmethod core/compile-op 'code-system
  [{:keys [terminology-service]} form]
  (let [[system version] (core/operands form 1 2)]
    (code-system/code-system terminology-service system version)))

;; 3.6. Concept
(defmethod core/parse* :elm.compiler.type/concept
  [context {:keys [codes]}]
  (apply list 'concept (map (partial core/parse* context) codes)))

(defmethod core/compile-op 'concept
  [context [_ & codes]]
  (concept (mapv (partial core/compile* context) codes)))

;; 3.7. ConceptDef
;;
;; Not needed because it's not an expression.

;; 3.8. ConceptRef
(defn- find-concept-def
  "Returns the concept-def with `name` from `library` or nil if not found."
  {:arglists '([library name])}
  [{{concept-defs :def} :concepts} name]
  (some #(when (= name (:name %)) %) concept-defs))

(defmethod core/parse* :elm.compiler.type/concept-ref
  [context {:keys [name]}]
  (when-let [{codes-refs :code} (find-concept-def (:library context) name)]
    (apply list 'concept (map #(core/parse* context (assoc % :type "CodeRef")) codes-refs))))

;; 3.9. Quantity
(defmethod core/parse* :elm.compiler.type/quantity
  [_ {:keys [value unit] :or {unit "1"}}]
  (when value
    (list 'quantity value unit)))

(defmethod core/compile-op 'quantity
  [_ form]
  (let [[value unit] (core/operands form 2)]
    (case unit
      ("year" "years") (date-time/period value 0 0)
      ("month" "months") (date-time/period 0 value 0)
      ("week" "weeks") (date-time/period 0 0 (* value 7 24 3600000))
      ("day" "days") (date-time/period 0 0 (* value 24 3600000))
      ("hour" "hours") (date-time/period 0 0 (* value 3600000))
      ("minute" "minutes") (date-time/period 0 0 (* value 60000))
      ("second" "seconds") (date-time/period 0 0 (* value 1000))
      ("millisecond" "milliseconds") (date-time/period 0 0 value)
      (quantity value unit))))

;; 3.10. Ratio
(defn- quantity-form [{:keys [value unit]}]
  (list 'quantity value (or unit "1")))

(defmethod core/parse* :elm.compiler.type/ratio
  [_ {:keys [numerator denominator]}]
  (list 'ratio (quantity-form numerator) (quantity-form denominator)))

(defn- invalid-ratio-quantity-anom [form]
  (ba/incorrect (format "Invalid quantity `%s` in ratio form." (pr-str form))
                :form form))

(defn- ratio-quantity
  "Returns the quantity of the `(quantity value unit)` form of a numerator or
  denominator of a ratio.

  Units are always UCUM units here, also if they are named like the calendar
  durations of quantity literals."
  [form]
  (if (and (seq? form) (= 'quantity (first form)))
    (let [[value unit] (core/operands form 2)]
      (quantity value unit))
    (throw-anom (invalid-ratio-quantity-anom form))))

(defmethod core/compile-op 'ratio
  [_ form]
  (let [[numerator denominator] (core/operands form 2)]
    (ratio (ratio-quantity numerator) (ratio-quantity denominator))))

;; 3.11. ValueSetDef
;;
;; Not needed because it's not an expression.

;; 3.12. ValueSetRef
(defn- find-value-set-def
  "Returns the value-set-def with `name` from `library` or nil if not found."
  {:arglists '([library name])}
  [{{value-set-defs :def} :valueSets} name]
  (some #(when (= name (:name %)) %) value-set-defs))

(defn- value-set-not-found-anom [name]
  (ba/not-found
   (format "Can't find the value set `%s`." name)
   :name name))

(defmethod core/parse* :elm.compiler.type/value-set-ref
  [{:keys [library]} {:keys [name]}]
  ;; TODO: look into other libraries (:libraryName)
  (if-let [{:keys [id]} (find-value-set-def library name)]
    (list 'value-set id)
    (throw-anom (value-set-not-found-anom name))))

(defmethod core/compile-op 'value-set
  [{:keys [terminology-service]} form]
  (let [[url] (core/operands form 1)]
    (vs/value-set terminology-service url)))
