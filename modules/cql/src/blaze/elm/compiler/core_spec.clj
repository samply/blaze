(ns blaze.elm.compiler.core-spec
  (:require
   [blaze.elm.compiler :as-alias c]
   [blaze.elm.compiler.core :as core]
   [blaze.elm.compiler.core.spec]
   [blaze.elm.compiler.library.spec]
   [blaze.elm.compiler.spec]
   [blaze.elm.spec]
   [blaze.util-spec]
   [clojure.spec.alpha :as s]
   [cognitect.anomalies :as anom])
  (:import
   [java.time.temporal ChronoUnit]))

(s/fdef core/expr?
  :args (s/cat :x any?)
  :ret boolean?)

(s/fdef core/static?
  :args (s/cat :x any?)
  :ret boolean?)

(s/fdef core/not-normalized-anom
  :args (s/cat :type string?)
  :ret ::anom/anomaly)

(s/fdef core/identifier-form
  :args (s/cat :name string?)
  :ret (s/or :symbol simple-symbol? :string string?))

(s/fdef core/identifier-ref-form
  :args (s/cat :name string?)
  :ret (s/or :symbol simple-symbol? :ref (s/cat :head #{'ref} :name string?)))

(s/fdef core/type-symbol
  :args (s/cat :name (s/nilable string?))
  :ret (s/nilable qualified-symbol?))

(s/fdef core/identifier-name
  :args (s/cat :binding-form (s/or :symbol simple-symbol? :string string?))
  :ret string?)

(s/fdef core/sub-forms
  :args (s/cat :form ::c/form)
  :ret (s/coll-of ::c/form))

(s/fdef core/operator-form?
  :args (s/cat :operators (s/coll-of symbol? :kind set?) :form ::c/form)
  :ret boolean?)

(s/fdef core/with-operand-names
  :args (s/cat :context map? :names (s/coll-of string?))
  :ret map?)

(s/fdef core/bloom-filter-allowed?
  :args (s/cat :context map? :form ::c/form)
  :ret boolean?)

(s/fdef core/function-call-form
  :args (s/cat :name (s/nilable string?) :op-names (s/coll-of string?)
               :body-form ::c/form :op-forms (s/coll-of ::c/form))
  :ret list?)

(s/fdef core/with-display-form
  :args (s/cat :form ::core/form :display-form ::c/form)
  :ret ::core/form)

(s/fdef core/attached-display-form
  :args (s/cat :form ::c/form)
  :ret (s/nilable ::c/form))

(s/fdef core/display-form
  :args (s/cat :expression core/expr?)
  :ret ::c/form)

(s/fdef core/resolve-function-def
  :args (s/cat :context ::core/resolve-function-def-context :name string?
               :arity nat-int?)
  :ret (s/or :function-def :blaze.elm.compiler/function-def
             :anomaly ::anom/anomaly))

(s/fdef core/parse-operand
  :args (s/cat :context map? :optimizations set? :operand :elm/expression)
  :ret ::c/form)

(s/fdef core/operands
  :args (s/cat :form seq? :min nat-int? :max (s/? nat-int?))
  :ret vector?)

(s/fdef core/to-chrono-unit
  :args (s/cat :precision :elm.date/precision)
  :ret (partial instance? ChronoUnit))

(s/fdef core/postwalk
  :args (s/cat :f ifn? :form ::c/form)
  :ret ::c/form)

(s/fdef core/identifier-ref-name
  :args (s/cat :form ::c/form)
  :ret (s/nilable string?))
