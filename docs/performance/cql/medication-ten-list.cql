library "medication-ten-list"
using FHIR version '4.0.0'
include FHIRHelpers version '4.0.0'

codesystem rxnorm: 'http://www.nlm.nih.gov/research/umls/rxnorm'

context Unfiltered

define "Medication Refs":
  [Medication: {
    Code '1803932' from rxnorm,
    Code '1736854' from rxnorm,
    Code '583214' from rxnorm,
    Code '854252' from rxnorm,
    Code '1804799' from rxnorm,
    Code '309362' from rxnorm,
    Code '1000126' from rxnorm,
    Code '2123111' from rxnorm,
    Code '854235' from rxnorm,
    Code '198440' from rxnorm
  }] M
    return 'Medication/' + M.id

context Patient

define InInitialPopulation:
  exists from [MedicationAdministration] M
    where M.medication.reference in "Medication Refs"
