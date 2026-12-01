# Outputs the type/id of every resource of the input document Bundle that
# differs from the resource at the same position in the batch-response Bundle
# $response[0], which has to contain the resources read with
# doc-to-batch-read.jq.
#
# Besides the meta.versionId and meta.lastUpdated, which the server sets, the
# only expected difference is that the urn:uuid references between the
# resources of the document are resolved to relative references.

(reduce .entry[] as $e ({}; .[$e.fullUrl] = "\($e.resource.resourceType)/\($e.resource.id)")) as $refs
| [.entry[].resource
   | walk(if type == "object" and (.reference | type) == "string" then .reference |= ($refs[.] // .) else . end)] as $expected
| [$response[0].entry[].resource
   | del(.meta.versionId, .meta.lastUpdated)
   | if .meta == {} then del(.meta) else . end] as $actual
| range($expected | length)
| select($expected[.] != $actual[.])
| "\($expected[.].resourceType)/\($expected[.].id)"
