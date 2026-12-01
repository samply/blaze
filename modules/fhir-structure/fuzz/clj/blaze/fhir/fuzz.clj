(ns blaze.fhir.fuzz
  "The Jazzer fuzz target in `fuzz/java`.

  The target function takes the fuzzed input and returns normally if the
  parsers and writers behave correctly. Parsing has to return either a value or
  an anomaly; any exception escaping it is a finding. See `blaze.fhir.fuzz.impl`
  for the other checks."
  (:require
   [blaze.anomaly :as ba]
   [blaze.fhir.fuzz.impl :as impl]
   [blaze.fhir.parsing-context]
   [blaze.fhir.spec :as fhir-spec]
   [blaze.fhir.spec.resource :as res]
   [blaze.fhir.structure-definition-repo]
   [blaze.fhir.writing-context]
   [integrant.core :as ig]))

(set! *warn-on-reflection* true)

(defn json-target
  "Returns a function taking JSON bytes, parsed like data from clients.

  A resource the parser accepts has to survive a round trip through the JSON
  writer unchanged. It is also written as CBOR and parsed back like resources
  from the resource store, which trusts data written by Blaze itself: the
  complete variant has to come back unchanged and the summary variant has to
  parse."
  []
  (let [repo (ig/init-key :blaze.fhir/structure-definition-repo {})
        parsing-context (ig/init-key :blaze.fhir/parsing-context
                                     {:structure-definition-repo repo})
        resource-store-context (ig/init-key :blaze.fhir/parsing-context
                                            {:structure-definition-repo repo
                                             :fail-on-unknown-property false
                                             :include-summary-only true
                                             :mode :internal})
        writing-context (ig/init-key :blaze.fhir/writing-context
                                     {:structure-definition-repo repo})
        parse-json #(res/parse-json parsing-context %)
        write-json #(fhir-spec/write-json-as-bytes writing-context %)
        parse-cbor #(res/parse-cbor resource-store-context %1 %2 %3)
        write-cbor #(fhir-spec/write-cbor writing-context %)]
    (fn [source]
      (let [resource (parse-json source)]
        (when-not (ba/anomaly? resource)
          (let [type (name (:fhir/type resource))]
            (impl/check-round-trip "JSON" parse-json write-json resource)
            (->> (impl/check-round-trip "CBOR" #(parse-cbor type :complete %) write-cbor resource)
                 (impl/check-summary parse-cbor type))))))))
