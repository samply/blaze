(ns blaze.terminology-service.local.value-set.vcl
  (:require
   [blaze.anomaly :as ba]
   [blaze.async.comp :as ac]
   [blaze.terminology-service.local.value-set.core :as c]
   [blaze.terminology-service.local.value-set.vcl.parser :as parser]
   [clojure.string :as str]
   [cognitect.anomalies :as anom]
   [ring.util.codec :as ring-codec]))

(defn- extract-expr [url]
  ((ring-codec/form-decode-map (subs url (inc (str/index-of url \?)))) "v1"))

(defn parse-expr
  "Parses the VCL expression `expr` and returns a ValueSet resource with the
  corresponding compose or an anomaly if `expr` is invalid."
  [expr]
  (ba/exceptionally
   (parser/parse expr)
   (fn [e]
     (update e ::anom/message (partial str (format "Invalid VCL expression `%s`. " expr))))))

(defmethod c/find :vcl
  [_ url & [_version]]
  (ac/completed-future
   (parse-expr (extract-expr url))))
