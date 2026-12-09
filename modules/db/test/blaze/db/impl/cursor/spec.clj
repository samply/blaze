(ns blaze.db.impl.cursor.spec
  (:require
   [blaze.db.impl.cursor :as cursor]
   [clojure.spec.alpha :as s]))

(s/def ::cursor/coll
  cursor/cursor-coll?)
