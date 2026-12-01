# Converts a document Bundle into a transaction Bundle which creates or updates
# all resources of the document under their ids. The fullUrls of the document
# are kept, so that Blaze resolves the urn:uuid references between them.
{
  resourceType: "Bundle",
  type: "transaction",
  entry: [.entry[] | {
    fullUrl,
    resource,
    request: {method: "PUT", url: "\(.resource.resourceType)/\(.resource.id)"}
  }]
}
