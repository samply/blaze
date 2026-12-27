library "q71-gender-condition-exclusion"
using FHIR version '4.0.0'
include FHIRHelpers version '4.0.0'

codesystem sct: 'http://snomed.info/sct'

context Patient

define "Female or Male":
  Patient.gender = 'female' or
  Patient.gender = 'male'

define Inclusion:
  "Female or Male" and
  exists [Condition: Code '59621000' from sct]

define Exclusion:
  exists [Condition: Code '44054006' from sct]

define InInitialPopulation:
  Inclusion and not Exclusion
