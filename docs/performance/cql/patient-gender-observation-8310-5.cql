library "patient-gender-observation-8310-5"
using FHIR version '4.0.0'
include FHIRHelpers version '4.0.0'

codesystem loinc: 'http://loinc.org'

parameter Gender String

context Patient

define InInitialPopulation:
  Patient.gender = Gender and
  exists [Observation: Code '8310-5' from loinc]
