(ns blaze.fhir.fuzz.impl
  "Checks of the fuzz target. A violated check throws an `AssertionError`,
  which Jazzer reports as a finding."
  (:require
   [blaze.anomaly :as ba]))

(set! *warn-on-reflection* true)

(defn- finding [msg data]
  (throw (AssertionError. (str msg " " (pr-str data)))))

(defn- write [write-fn value]
  (let [bytes (write-fn value)]
    (if (ba/anomaly? bytes)
      (finding "Can't write a parsed value." {:value value :anomaly bytes})
      bytes)))

(defn check-round-trip
  "Writes `value` with `write-fn` and checks that `parse-fn` returns it
  unchanged. Returns the written bytes. `format` is the name of the format used
  in the message of a finding."
  [format parse-fn write-fn value]
  (let [bytes (write write-fn value)
        reparsed (parse-fn bytes)]
    (when-not (= value reparsed)
      (finding (str "The " format " round trip changed the value.")
               {:value value :reparsed reparsed}))
    bytes))

(defn check-summary
  "Checks that the summary variant of the CBOR `bytes` of a resource of `type`
  parses with `parse-fn`, which takes the type, the variant and the bytes."
  [parse-fn type bytes]
  (let [summary (parse-fn type :summary bytes)]
    (when (ba/anomaly? summary)
      (finding "Can't parse the summary of a written value." {:type type :anomaly summary}))))
