Instance: Measure-evaluate-measure
InstanceOf: OperationDefinition
Usage: #definition
* url = "https://blaze-server.org/fhir/OperationDefinition/Measure-evaluate-measure"
* name = "EvaluateMeasure"
* title = "Evaluate Measure"
* status = #active
* kind = #operation
* description = "Calculates a Measure and returns the result as a MeasureReport. The operation follows the evaluate-measure operation of FHIR R4 (http://hl7.org/fhir/OperationDefinition/Measure-evaluate-measure) but doesn't support its practitioner and lastReceivedOn inputs. In addition, it supports two inputs of the evaluate-measure operation of FHIR R5: a Measure resource in the measure input and the parameters input."
* comment = "Invoked with POST, the operation persists the MeasureReport by default and returns 201 Created with a Location header. Persistence can be disabled by the operator. A MeasureReport of a Measure resource supplied in the measure input is never persisted. Invoked with GET, nothing is persisted. For the report type subject-list, the List resources holding the subject ids are always persisted, so that the references in the MeasureReport resolve."
* code = #evaluate-measure
* resource = #Measure
* system = false
* type = true
* instance = true
* parameter[+]
  * name = #periodStart
  * use = #in
  * min = 1
  * max = "1"
  * documentation = "The start of the measurement period. In keeping with the semantics of the FHIR search date parameter, the period starts at the beginning of the period implied by the supplied value. E.g. a value of 2014 sets the period start to 2014-01-01."
  * type = #date
* parameter[+]
  * name = #periodEnd
  * use = #in
  * min = 1
  * max = "1"
  * documentation = "The end of the measurement period. The period ends at the end of the period implied by the supplied value. E.g. a value of 2014 sets the period end to 2014-12-31."
  * type = #date
* parameter[+]
  * name = #measure
  * use = #in
  * min = 0
  * max = "1"
  * documentation = "The measure to evaluate, either as reference or, as in FHIR R5, as Measure resource. The Measure resource is only supported via POST, has to have a url and can't be used on a Measure instance. The Library holding the CQL can be contained in it. The parameter is only required, and only used, when the operation is invoked on the Measure type rather than on a Measure instance."
  * type = #string
  * searchType = #reference
* parameter[+]
  * name = #reportType
  * use = #in
  * min = 0
  * max = "1"
  * documentation = "The type of measure report: subject, subject-list or population. Defaults to subject if a subject is supplied, otherwise population. The value subject-list is only supported via POST."
  * type = #code
* parameter[+]
  * name = #subject
  * use = #in
  * min = 0
  * max = "1"
  * documentation = "The subject the measure is calculated for, either a reference like Patient/123 or a bare resource id. If omitted, the measure is calculated over all subjects."
  * type = #string
  * searchType = #reference
* parameter[+]
  * name = #parameters
  * use = #in
  * min = 0
  * max = "1"
  * documentation = "Input parameters that are made available by name to the CQL evaluation, overriding the default values declared in the library of the measure. Taken from FHIR R5. Only supported via POST."
  * type = #Parameters
* parameter[+]
  * name = #return
  * use = #out
  * min = 1
  * max = "1"
  * documentation = "The result of the measure calculation."
  * type = #MeasureReport
