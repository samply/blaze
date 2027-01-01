# Transaction

The transaction interaction allows submitting a set of actions to be performed inside a single transaction. Blaze supports the full set of ACID (atomicity, consistency, isolation, durability) properties. Transactions are always performed atomically and in isolation. Actions from other individual requests or actions from batch interactions will not interleave with any actions from a transaction interaction.

```
POST [base]
```

> [!NOTE]
> Blaze provides the isolation level Serializable through **actual serial execution**, running all transactions one at a time in a single, totally ordered log. A transaction can only start once the previous one has finished, so a large transaction (e.g. one that writes many thousands of resources) **blocks all smaller transactions** submitted after it until it completes. Keep transactions small to avoid delaying latency-sensitive writes. See [Actual Serial Execution](../../architecture.md#actual-serial-execution) for details.

The request body has to be a Bundle of type `transaction`. The following methods are supported in `Bundle.entry.request.method`:

| Method   | Description                                                                                                                                                                     |
|----------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `GET`    | [read](read.md), [versioned read](vread.md), [search](search-type.md), history of an [instance](history-instance.md) or a [type](history-type.md), including conditional reads via `Bundle.entry.request.ifNoneMatch`, and other read-only interactions. They are executed after the writes, against the new database state.    |
| `POST`   | [create](create.md), including conditional create via `Bundle.entry.request.ifNoneExist`.                                                                                      |
| `PUT`    | [update](update.md), including version-aware updates via `Bundle.entry.request.ifMatch` and updates of not yet existing resources via `Bundle.entry.request.ifNoneMatch`.      |
| `DELETE` | [delete](delete.md) by id, [conditional delete](delete-type.md) via `DELETE [type]?[search parameters]` and [delete history version](delete-history-version.md).                |

The methods `HEAD` and `PATCH` are not supported and will result in a `422 Unprocessable Entity`, unknown methods in a `400 Bad Request`, each with an `OperationOutcome`. Other writes, like operations, searches via `POST` or [delete history](delete-history.md), are only supported in [batches](batch.md) and will result in a `422 Unprocessable Entity` in transactions.

A [choice element](https://hl7.org/fhir/R4/formats.html#choice) like `Observation.value[x]` can have a value of only one type. If a resource of any entry contains values of different types, like `valueQuantity` and `valueString`, Blaze rejects the whole transaction with a `400 Bad Request` and an `OperationOutcome`. <Badge type="warning" text="Since 1.15.0"/>

## Writes That Depend on Reads

Because reads are executed after the writes, a transaction can't first read something and then decide, based on the result, what to write. A client that has to do this sends a read followed by a transaction with `Bundle.entry.request.ifMatch` conditions. See [Preserving Invariants Across Requests](../../consistency.md#preserving-invariants-across-requests) for an example.

## Processing Rules 

References in transaction bundles are resolved according to [Resolving references in Bundles][1]. Especially absolute URIs like URNs and URLs can be used as well as relative references in entries with absolute RESTful fullUrls.

## Response

On success, Blaze returns a `200 OK` with a Bundle of type `transaction-response`. The response bundle contains one entry for each entry of the request bundle, in the same order. Each entry contains the status, `ETag` value, last modified time and — for newly created resources — the location under `Bundle.entry.response`:

```json
{
  "resourceType": "Bundle",
  "type": "transaction-response",
  "entry": [
    {
      "response": {
        "status": "201",
        "location": "[base]/Patient/DD7MLX6H7OGJN7SD/_history/23",
        "etag": "W/\"23\"",
        "lastModified": "2025-06-24T09:03:22Z"
      }
    }
  ]
}
```

By default, response entries of writes don't contain the resources themselves. Setting the `Prefer` header to `return=representation` will return the created or updated resources under `Bundle.entry.resource`. Transactions don't return `OperationOutcome`s in their entries, so `return=OperationOutcome` is ignored. See [Preferences](../prefer.md).

The transaction interaction honors the preference `blaze.max-binary-size` for the resources in the response entries. See [Maximum Binary Size](../prefer.md#maximum-binary-size). <Badge type="warning" text="Since 1.15.0"/>

## Handling Errors

Transactions are processed atomically: if any entry fails, no changes are applied at all. In that case Blaze returns an error status matching the failed entry (e.g. `409 Conflict` on a referential integrity violation or `412 Precondition Failed` on a failed precondition) with a single `OperationOutcome` detailing the error. For errors detected while validating the bundle, the offending entry is given in `OperationOutcome.issue.expression`, e.g. `Bundle.entry[0].request.url`.

A transaction can act on each resource only once. The only exception are [delete history version](delete-history-version.md) entries, which can delete several versions of the same resource. Two entries acting on the same resource, like an update and a delete of `Patient/0`, result in a `400 Bad Request`. Its `OperationOutcome` names both actions in `issue.diagnostics` and gives both entries in `issue.expression`, e.g. `Bundle.entry[0]` and `Bundle.entry[1]`, each in the order they appear in the Bundle. If the conflict only shows once a conditional create or conditional delete is resolved to a resource, the transaction fails with a `409 Conflict` instead, without the entries.

## Access Control Codes <Badge type="warning" text="Since 1.14.0"/>

The rules of the [create](create.md), [update](update.md) and [delete](delete.md) interactions regarding resources carrying codes of the CodeSystem [`https://blaze-server.org/fhir/CodeSystem/AccessControl`](/fhir/en/CodeSystem-AccessControl.html){target="_self"} also apply to the entries of a transaction. A client can't create or update a resource carrying such a code and can't change or delete an `internal` resource or delete any of its historical versions. Such an entry fails the whole transaction with a `409 Conflict`.

## Conditional Create

It's possible to use conditional create in transaction requests. However, references to already existing resources currently can't be resolved. If you need this feature, please vote on the issue [Implement Conditional References](https://github.com/samply/blaze/issues/433).

## Value Sets <Badge type="warning" text="Since 1.14.0"/>

Search parameters with the `in` modifier in conditional creates and conditional deletes are expanded, as described for the [create](create.md#value-sets) and the [conditional delete](delete-type.md#value-sets) interaction. A conditional create or conditional delete with a value set that expands to no codes fails the whole transaction with a `422 Unprocessable Entity`. One whose value sets expand to more than 10,000 codes fails it with a `409 Conflict` and the issue code `too-costly`.

[1]: <https://hl7.org/fhir/bundle.html#references>
