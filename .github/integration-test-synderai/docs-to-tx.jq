# Converts a stream of document Bundles (use jq -s) into a transaction Bundle
# which creates or updates the documents themselves as Bundle resources.
{
  resourceType: "Bundle",
  type: "transaction",
  entry: [.[] | {
    resource: .,
    request: {method: "PUT", url: "Bundle/\(.id)"}
  }]
}
