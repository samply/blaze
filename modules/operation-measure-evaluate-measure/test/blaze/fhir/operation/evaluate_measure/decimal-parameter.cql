library "decimal-parameter"
using FHIR version '4.0.0'
include FHIRHelpers version '4.0.0'

parameter "Value" Decimal

context Patient

define InInitialPopulation:
  "Value" + 1.0 = 1.0
