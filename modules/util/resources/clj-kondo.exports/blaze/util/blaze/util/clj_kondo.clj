(ns blaze.util.clj-kondo)

(defmacro condp-identical
  "Mirrors `blaze.util/condp-identical`, so that clj-kondo lints the same
  expansion and reports the unsupported `:>>` clause form as error."
  [expr & clauses]
  (when (some #{:>>} (take-nth 2 (rest clauses)))
    (throw (ex-info "condp-identical doesn't support the :>> clause form of condp." {})))
  (let [e (gensym "expr")
        emit (fn emit [[test result & more :as clauses]]
               (case (count clauses)
                 0 `(throw (IllegalArgumentException. (str "No matching clause: " ~e)))
                 1 test
                 `(if (identical? ~e ~test) ~result ~(emit more))))]
    `(let [~e ~expr]
       ~(emit clauses))))

(defmacro cond-else
  "Mirrors `blaze.util/cond-else`, so that clj-kondo lints the same expansion
  and reports a missing default as error."
  [& clauses]
  (when (even? (count clauses))
    (throw (ex-info "cond-else requires an odd number of forms: test/result pairs followed by a default." {})))
  (let [[test result & more] clauses]
    (if more
      `(if ~test ~result (blaze.util/cond-else ~@more))
      test)))
