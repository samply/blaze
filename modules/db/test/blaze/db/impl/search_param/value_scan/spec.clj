(ns blaze.db.impl.search-param.value-scan.spec
  (:require
   [blaze.byte-string :refer [byte-string?]]
   [blaze.db.impl.search-param.value-scan :as-alias vs]
   [clojure.spec.alpha :as s]))

(s/def ::vs/start
  byte-string?)

(s/def ::vs/end
  (s/nilable byte-string?))

(s/def ::vs/filter
  (s/nilable ifn?))

(s/def ::vs/range
  (s/keys :req-un [::vs/start] :opt-un [::vs/end ::vs/filter]))
