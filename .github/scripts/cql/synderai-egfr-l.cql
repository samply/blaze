library "synderai-egfr-l"
using FHIR version '4.0.0'
include FHIRHelpers version '4.0.0'

codesystem loinc: 'http://loinc.org'

context Patient

// Same as synderai-egfr, but with the unit L/min/{1.73_m2}, which has to be converted
define InInitialPopulation:
  exists [Observation: Code '98979-8' from loinc] O where O.value as Quantity < 0.06 'L/min/{1.73_m2}'
