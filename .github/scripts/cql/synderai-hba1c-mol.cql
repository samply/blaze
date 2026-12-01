library "synderai-hba1c-mol"
using FHIR version '4.0.0'
include FHIRHelpers version '4.0.0'

codesystem loinc: 'http://loinc.org'

context Patient

// Same as synderai-hba1c, but with the unit mol/mol, which has to be converted
define InInitialPopulation:
  exists [Observation: Code '59261-8' from loinc] O where O.value as Quantity >= 0.048 'mol/mol'
