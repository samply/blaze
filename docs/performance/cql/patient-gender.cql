library "patient-gender"
using FHIR version '4.0.0'
include FHIRHelpers version '4.0.0'

parameter Gender String

context Patient

define Criterion:
  Patient.gender = Gender

define InInitialPopulation:
  Criterion
