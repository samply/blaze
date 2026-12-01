library "synderai-hba1c"
using FHIR version '4.0.0'
include FHIRHelpers version '4.0.0'

codesystem loinc: 'http://loinc.org'

context Patient

// Patients with an HbA1c of at least 48 mmol/mol
define InInitialPopulation:
  exists [Observation: Code '59261-8' from loinc] O where O.value as Quantity >= 48 'mmol/mol'
