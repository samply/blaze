library "synderai-egfr"
using FHIR version '4.0.0'
include FHIRHelpers version '4.0.0'

codesystem loinc: 'http://loinc.org'

context Patient

// Patients with an eGFR below 60 mL/min/{1.73_m2}, a unit with an annotation
define InInitialPopulation:
  exists [Observation: Code '98979-8' from loinc] O where O.value as Quantity < 60 'mL/min/{1.73_m2}'
