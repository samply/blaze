# Converts a document Bundle into a batch Bundle which reads all resources of
# the document.
{
  resourceType: "Bundle",
  type: "batch",
  entry: [.entry[] | {
    request: {method: "GET", url: "\(.resource.resourceType)/\(.resource.id)"}
  }]
}
