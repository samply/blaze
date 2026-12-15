## Synthea Test Data Generator

## Build

```sh
docker build . -t synthea
```

## Run

```sh
docker run -v "$(pwd)/output:/gen/output" synthea 100
```

## Post-Process Bundles

While Synthea is running, it's important to run already the post-process loop. Otherwise the amount of data Synthea generates will likely fill your disk with uncompressed FHIR bundles. 

```sh
./post-process-bundle-loop.sh output/fhir
```

## Upload Bundles 

```sh
blazectl upload --server http://localhost:8080/fhir output/fhir
```

## Create Medication References

Synthea codes the medication of MedicationAdministration resources inline in `medicationCodeableConcept`, but the Medication queries of the [CQL performance tests](../cql.md#medication) select MedicationAdministration resources by references to Medication resources. After the upload, the following script replaces the `medicationCodeableConcept` of every MedicationAdministration with a `medicationReference` to a random Medication with the same RxNorm code. Synthea creates many Medication resources with the same code, like 45 k for the code `854252` in the 1M dataset, so that the queries match each MedicationAdministration against many references.

```sh
./create-medication-references.sh http://localhost:8080/fhir
```

Compact the database afterwards, like with `.github/scripts/compact-all.sh`.
