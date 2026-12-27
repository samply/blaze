library "q74-gender-medication"
using FHIR version '4.0.0'
include FHIRHelpers version '4.0.0'

codesystem rxnorm: 'http://www.nlm.nih.gov/research/umls/rxnorm'

context Unfiltered

define EnoxaparinRefs:
  from ([Medication: Code '854235' from rxnorm] union
    [Medication: Code '854252' from rxnorm]) M
  return 'Medication/' + M.id

context Patient

define InInitialPopulation:
  Patient.gender = 'female' and
  exists (
    from [MedicationRequest] M
    where M.medication.reference in EnoxaparinRefs)
