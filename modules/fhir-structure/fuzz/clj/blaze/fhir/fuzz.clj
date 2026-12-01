(ns blaze.fhir.fuzz
  "Checks run by the Jazzer fuzz targets in `fuzz/java`.

  A target function takes the fuzzed input and returns normally if the parser
  behaves correctly. Parsing has to return either a value or an anomaly; any
  exception escaping it is a finding. A parsed value has to survive a round trip
  through the corresponding writer unchanged; otherwise an `AssertionError` is
  thrown, which Jazzer reports as a finding as well."
  (:require
   [blaze.anomaly :as ba]
   [blaze.fhir.parsing-context]
   [blaze.fhir.spec :as fhir-spec]
   [blaze.fhir.spec.resource :as res]
   [blaze.fhir.structure-definition-repo :as sdr]
   [blaze.fhir.writing-context]
   [clojure.java.io :as io]
   [integrant.core :as ig]))

(set! *warn-on-reflection* true)

(defn- structure-definition-repo []
  (ig/init-key :blaze.fhir/structure-definition-repo {}))

(defn- writing-context [repo]
  (ig/init-key :blaze.fhir/writing-context {:structure-definition-repo repo}))

(defn- finding [msg data]
  (throw (AssertionError. (str msg " " (pr-str data)))))

(defn- write [write-fn value]
  (let [bytes (write-fn value)]
    (if (ba/anomaly? bytes)
      (finding "Can't write a parsed value." {:value value :anomaly bytes})
      bytes)))

(defn- check-round-trip [parse-fn write-fn value]
  (let [bytes (write write-fn value)
        reparsed (parse-fn bytes)]
    (when-not (= value reparsed)
      (finding "The round trip changed the value."
               {:value value :reparsed reparsed :written (String. ^bytes bytes "UTF-8")}))))

(defn json-target
  "Returns a function taking JSON bytes, parsed like data from clients."
  []
  (let [repo (structure-definition-repo)
        parsing-context (ig/init-key :blaze.fhir/parsing-context
                                     {:structure-definition-repo repo})
        writing-context (writing-context repo)
        parse #(res/parse-json parsing-context %)
        write #(fhir-spec/write-json-as-bytes writing-context %)]
    (fn [source]
      (let [resource (parse source)]
        (when-not (ba/anomaly? resource)
          (check-round-trip parse write resource))))))

(defn resource-types
  "Returns the names of all resource types, the CBOR target can parse."
  []
  (into [] (keep #(when (= "resource" (:kind %)) (:name %)))
        (sdr/resources (structure-definition-repo))))

(defn- cbor-seed
  "Returns the input of the CBOR target for the CBOR `bytes` of a resource of
  `type`. The `FuzzedDataProvider` consumes primitives from the end, so the
  index of the type comes after the CBOR bytes, followed by the summary flag."
  [types type summary bytes]
  (byte-array (concat bytes [(.indexOf ^java.util.List types type)
                             (if summary 1 0)])))

(defn write-cbor-seeds
  "Writes seed inputs for the CBOR target into the directory `out`, created
  from the JSON resources in the directory `in`."
  [{:keys [in out]}]
  (let [repo (structure-definition-repo)
        parsing-context (ig/init-key :blaze.fhir/parsing-context
                                     {:structure-definition-repo repo})
        writing-context (writing-context repo)
        types (resource-types)]
    (.mkdirs (io/file out))
    (doseq [^java.io.File file (.listFiles (io/file in))
            :let [resource (res/parse-json parsing-context (slurp file))]
            :when (not (ba/anomaly? resource))
            :let [type (name (:fhir/type resource))
                  bytes (fhir-spec/write-cbor writing-context resource)]
            summary [false true]]
      (io/copy (cbor-seed types type summary bytes)
               (io/file out (str (.getName file) (when summary ".summary") ".cbor"))))))

(defn cbor-target
  "Returns a function taking a resource type, a variant (`true` for summary)
  and CBOR bytes, parsed like resources from the resource store.

  Only complete resources are checked for a round trip, because parsing the
  summary variant marks the resource with a SUBSETTED tag."
  []
  (let [repo (structure-definition-repo)
        parsing-context (ig/init-key :blaze.fhir/parsing-context
                                     {:structure-definition-repo repo
                                      :fail-on-unknown-property false
                                      :include-summary-only true
                                      :mode :internal})
        writing-context (writing-context repo)
        write #(fhir-spec/write-cbor writing-context %)]
    (fn [type summary source]
      (if summary
        (res/parse-cbor parsing-context type :summary source)
        (let [parse #(res/parse-cbor parsing-context type :complete %)
              resource (parse source)]
          (when-not (ba/anomaly? resource)
            (check-round-trip parse write resource)))))))
