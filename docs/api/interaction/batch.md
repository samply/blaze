# Batch

The batch interaction allows submitting a set of actions to be performed as a single HTTP request. The semantics of the individual actions described in the `batch` Bundle are identical of the semantics of the corresponding individual request. The actions are performed in order, but the write actions can be interleaved by other individual requests or actions from other batch interactions. The reads, searches and history reads of a batch all see the same database state, as described under [Reads](#reads).

```
POST [base]
```

> [!NOTE]
> Each write action in a batch becomes its own transaction, and Blaze runs all transactions one at a time in a single total order (actual serial execution). A transaction can only start once the previous one has finished, so a large transaction — whether from this batch or another request — blocks all smaller ones until it completes. To keep write actions atomic and isolated as a group, use a [transaction](transaction.md) bundle instead. See [Actual Serial Execution](../../architecture.md#actual-serial-execution) for details.

The request body has to be a Bundle of type `batch`. The following methods are supported in `Bundle.entry.request.method`:

| Method   | Description                                                                                                                                                                |
|----------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `GET`    | [read](read.md), [versioned read](vread.md), [search](search-type.md), history of an [instance](history-instance.md) or a [type](history-type.md), including conditional reads via `Bundle.entry.request.ifNoneMatch`, [capabilities](capabilities.md) via `metadata` and read-only operations like [Measure $evaluate-measure](../operation/measure-evaluate-measure.md). |
| `POST`   | [create](create.md), including conditional create via `Bundle.entry.request.ifNoneExist`, and operations invoked with a `Parameters` resource.                             |
| `PUT`    | [update](update.md), including version-aware updates via `Bundle.entry.request.ifMatch` and updates of not yet existing resources via `Bundle.entry.request.ifNoneMatch`.  |
| `DELETE` | [delete](delete.md) by id, [conditional delete](delete-type.md) via `DELETE [type]?[search parameters]`, [delete history](delete-history.md) and [delete history version](delete-history-version.md). |

The methods `HEAD` and `PATCH` are not supported and will result in an error entry with status `422`, unknown methods in an error entry with status `400`.

A [choice element](https://hl7.org/fhir/R4/formats.html#choice) like `Observation.value[x]` can have a value of only one type. If a resource of any entry contains values of different types, like `valueQuantity` and `valueString`, Blaze rejects the whole batch with a `400 Bad Request` and an `OperationOutcome`. <Badge type="warning" text="Since 1.15.0"/>

## Reads

The [reads](read.md), [versioned reads](vread.md), [searches](search-type.md) and history reads of a batch return resources from the same database state. It's the state that is current when Blaze starts to process the batch, before its first entry.

* That state contains every transaction that completed before the client sent the batch. A transaction that was still running at that time may or may not be part of it. Either way, all of these reads agree: they see all of its changes or none.
* The resources returned don't contain changes made by the write actions of the same batch, regardless of the order of the entries. To read what was written, use a [transaction](transaction.md) bundle, whose `GET` entries see the state after its writes, or a separate request after the batch.

For example, if `Patient/0` exists, a batch with the entries `PUT Patient/0` and `GET Patient/0` updates the patient, but returns its version before the update. The same entries in a transaction bundle return the updated version.

These rules are specific to Blaze. The FHIR specification doesn't define which state the reads of a batch see, so don't rely on them with other servers.

> [!WARNING]
> We don't recommend sending batches that read resources they also write, like the one above. FHIR R4 only forbids dependencies between entries that change something on the server, but FHIR R6 advises against all dependencies between the entries of a batch. Use a [transaction](transaction.md) bundle or separate requests instead.

## Response

Blaze returns a `200 OK` with a Bundle of type `batch-response`. The response bundle contains one entry for each entry of the request bundle, in the same order. Each entry contains the status and further details like `ETag` value, last modified time and location under `Bundle.entry.response`. For successful reads and searches, the resource or search result Bundle is returned under `Bundle.entry.resource`.

## Preferences

The batch interaction passes the preference `return` on to the interactions of its entries. See [Preferences](../prefer.md).

The batch interaction honors the preference `blaze.max-binary-size` for the resources in the response entries. See [Maximum Binary Size](../prefer.md#maximum-binary-size). <Badge type="warning" text="Since 1.15.0"/>

## Access Control Codes <Badge type="warning" text="Since 1.14.0"/>

The rules of the [create](create.md), [update](update.md) and [delete](delete.md) interactions regarding resources carrying codes of the CodeSystem [`https://blaze-server.org/fhir/CodeSystem/AccessControl`](/fhir/en/CodeSystem-AccessControl.html){target="_self"} also apply to the entries of a batch. A client can't create or update a resource carrying such a code and can't change or delete an `internal` resource or delete any of its historical versions. Such an entry fails with status `409`.

## Value Sets <Badge type="warning" text="Since 1.14.0"/>

Search parameters with the `in` modifier in conditional creates and conditional deletes are expanded as described for the [create](create.md#value-sets) and the [conditional delete](delete-type.md#value-sets) interaction. An entry with a value set that expands to no codes fails with status `422`, and one whose value sets expand to more than 10,000 codes fails with status `409` and the issue code `too-costly`.

## Handling Errors

In contrast to the [transaction](transaction.md) interaction, actions in a batch are processed independently: a failing action doesn't affect the other actions. Errors are reported per entry via `Bundle.entry.response.status` and an `OperationOutcome` under `Bundle.entry.response.outcome`, while the batch request itself still returns a `200 OK`:

```json
{
  "resourceType": "Bundle",
  "type": "batch-response",
  "entry": [
    {
      "response": {
        "status": "404",
        "outcome": {
          "resourceType": "OperationOutcome",
          "issue": [
            {
              "severity": "error",
              "code": "not-found",
              "diagnostics": "Resource `Patient/0` was not found.",
              "expression": ["Bundle.entry[0]"]
            }
          ]
        }
      }
    }
  ]
}
```
