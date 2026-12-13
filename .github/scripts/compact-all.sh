#!/bin/bash
set -euo pipefail

# Compacts all column families in parallel, at most PARALLELISM at a time
# (default 4), and fails if any compaction fails.

base="http://localhost:8080/fhir"
parallelism="${PARALLELISM:-4}"

xargs -P "$parallelism" -L 1 blazectl --server "$base" compact <<EOC
index search-param-value-index
index resource-value-index
index compartment-search-param-value-index
index compartment-resource-type-index
index active-search-params
index tx-success-index
index tx-error-index
index t-by-instant-index
index resource-as-of-index
index type-as-of-index
index system-as-of-index
index patient-last-change-index
index type-stats-index
index system-stats-index
index cql-bloom-filter
index cql-bloom-filter-by-t
resource default
EOC
