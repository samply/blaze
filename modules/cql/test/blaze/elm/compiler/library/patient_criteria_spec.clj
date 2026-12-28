(ns blaze.elm.compiler.library.patient-criteria-spec
  (:require
   [blaze.db.api-spec]
   [blaze.elm.compiler :as-alias c]
   [blaze.elm.compiler.library.patient-criteria :as patient-criteria]
   [blaze.elm.compiler.library.patient-criteria.spec]
   [blaze.elm.compiler.spec]
   [clojure.spec.alpha :as s]))

(s/fdef patient-criteria/split
  :args (s/cat :form ::c/form)
  :ret (s/keys :req-un [::patient-criteria/clauses ::patient-criteria/leftover]))
