(ns blaze.elm.compiler.library.patient-criteria
  "Splits the forms of criteria on Patients into clauses of a type query and the
  leftover, the part of the criterion the clauses don't cover."
  (:require
   [blaze.elm.compiler.core :as core]))

(def ^:private gender-form
  "The form of `Patient.gender` compared with a string."
  '(call "ToString" (:gender (singleton-from (retrieve-resource)))))

(defn- compared-gender
  "Returns the string the `equal` form compares the gender of the Patient with,
  or nil if it compares something else."
  {:arglists '([form])}
  [[_ a b]]
  (cond
    (and (= gender-form a) (string? b)) b
    (and (= gender-form b) (string? a)) a))

(defn- genders
  "Returns the distinct genders of which a Patient has to have one, so that
  `form` is true, or nil if `form` tests anything else than the gender."
  [form]
  (cond
    (core/operator-form? '#{equal} form)
    (some-> (compared-gender form) vector)

    (core/operator-form? '#{or} form)
    (let [operand-genders (map genders (rest form))]
      (when (every? some? operand-genders)
        (into [] (comp cat (distinct)) operand-genders)))))

(declare split)

(defn- split-and
  "Splits each operand of the `and` form.

  The :clauses are distinct, because definitions that refer to others more than
  once can repeat the same comparison exponentially often and each clause costs
  time in the query."
  [form]
  (let [splits (map split (rest form))
        clauses (into [] (comp (mapcat :clauses) (distinct)) splits)]
    {:clauses clauses
     :leftover (if (seq clauses)
                 (apply list 'and (map :leftover splits))
                 form)}))

(defn split
  "Splits `form` of a criterion in the Patient context into :clauses of a type
  query on Patient and the form of the :leftover.

  The `form` is true for a Patient if and only if the type query finds the
  Patient and the leftover is true. If one of them is not true, `form` can be
  either false or null. So the split can only be used where false and null make
  no difference, like in the criteria of populations.

  The :clauses are empty and the :leftover is `form` if no part of `form` can be
  covered by clauses. The :leftover is `true` if the clauses cover all of it."
  [form]
  (if-let [genders (genders form)]
    {:clauses [(into ["gender"] genders)] :leftover true}
    (if (core/operator-form? '#{and} form)
      (split-and form)
      {:clauses [] :leftover form})))
