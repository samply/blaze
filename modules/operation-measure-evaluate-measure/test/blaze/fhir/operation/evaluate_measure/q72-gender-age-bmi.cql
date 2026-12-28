library "q72-gender-age-bmi"
using FHIR version '4.0.0'
include FHIRHelpers version '4.0.0'

codesystem loinc: 'http://loinc.org'

context Patient

define InInitialPopulation:
  exists (
    from [Observation: Code '39156-5' from loinc] O
    where O.value as Quantity > 30 'kg/m2') and
  AgeInYearsAt(@2021-01-01) >= 50 and
  Patient.gender = 'female'
