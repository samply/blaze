(ns blaze.elm.compiler.library-spec
  (:require
   [blaze.anomaly-spec]
   [blaze.db.spec]
   [blaze.elm.compiler :as-alias c]
   [blaze.elm.compiler.library :as library]
   [blaze.elm.compiler.library.spec]
   [blaze.elm.expression :as expr]
   [blaze.elm.expression.spec]
   [clojure.spec.alpha :as s]
   [cognitect.anomalies :as-alias anom]))

(s/fdef library/parse-library
  :args (s/cat :library :elm/library)
  :ret (s/or :parsed-library ::c/parsed-library :anomaly ::anom/anomaly))

(s/fdef library/compile-library
  :args (s/cat :context ::c/context :parsed-library ::c/parsed-library
               :parameters ::c/parameters)
  :ret (s/or :library ::c/library :anomaly ::anom/anomaly))

(s/fdef library/optimize-patient-criteria
  :args (s/cat :context ::c/context :expression-defs ::c/expression-defs
               :names (s/coll-of :elm/name :kind set?))
  :ret (s/or :expression-defs ::c/expression-defs :anomaly ::anom/anomaly))

(s/fdef library/resolve-all-refs
  :args (s/cat :expression-defs ::c/expression-defs)
  :ret (s/or :expression-defs ::c/expression-defs :anomaly ::anom/anomaly))

(s/fdef library/eval-unfiltered
  :args (s/cat :context ::expr/context :expression-defs ::c/expression-defs)
  :ret (s/or :expression-defs ::c/expression-defs :anomaly ::anom/anomaly))

(s/fdef library/optimize
  :args (s/cat :db :blaze.db/db :expression-defs ::c/expression-defs)
  :ret ::c/expression-defs)
