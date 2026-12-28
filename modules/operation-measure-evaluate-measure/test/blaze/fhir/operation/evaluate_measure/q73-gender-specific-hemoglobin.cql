library "q73-gender-specific-hemoglobin"
using FHIR version '4.0.0'
include FHIRHelpers version '4.0.0'

codesystem loinc: 'http://loinc.org'

context Patient

define Hemoglobin:
  [Observation: Code '718-7' from loinc]

define InInitialPopulation:
  (Patient.gender = 'female' and
    exists (from Hemoglobin O where O.value as Quantity < 12 'g/dL')) or
  (Patient.gender = 'male' and
    exists (from Hemoglobin O where O.value as Quantity < 13 'g/dL'))
