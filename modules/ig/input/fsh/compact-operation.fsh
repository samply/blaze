Instance: compact
InstanceOf: OperationDefinition
Usage: #definition
* url = "https://blaze-server.org/fhir/OperationDefinition/compact"
* name = "Compact"
* title = "Compact a Database Column Family"
* status = #active
* kind = #operation
* description = "Compacts a column family of one of the RocksDB databases of Blaze. RocksDB compacts automatically, but in certain situations a manual compaction can be useful. The response is always async according to the Asynchronous Interaction Request Pattern. The progress is also available from the underlying CompactJob Task resource."
* affectsState = true
* code = #compact
* system = true
* type = false
* instance = false
* inputProfile = Canonical(CompactParameters)
* insert CompactOperationParameters

Profile: CompactParameters
Parent: Parameters
Id: CompactParameters
Title: "Compact Parameters"
Description: "The in parameters of the $compact operation."
* insert CompactParametersSlices

Instance: CompactParametersExample
InstanceOf: CompactParameters
Description: "The in parameters of a compaction of the search param value index."
* parameter[database].name = "database"
* parameter[database].valueCode = #index
* parameter[columnFamily].name = "column-family"
* parameter[columnFamily].valueCode = #search-param-value-index
