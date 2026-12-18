# Preferences

Clients can state preferences in the `Prefer` header defined by [RFC 7240][1]. Blaze ignores preferences it doesn't support and preferences with invalid values. Several preferences can be combined in one header, separated by commas:

```
Prefer: return=representation, handling=strict
```

If a preference is sent more than once, only its first instance counts, as defined in [RFC 7240][1].

Blaze supports the following preferences:

| Preference              | Values                                          | Honored by                                                                                                                                                                                                                                                       |
|-------------------------|-------------------------------------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `return`                | `minimal`, `representation`, `OperationOutcome` | [create](interaction/create.md), [update](interaction/update.md), [conditional delete](interaction/delete-type.md), [batch](interaction/batch.md), [transaction](interaction/transaction.md), [Measure $evaluate-measure](operation/measure-evaluate-measure.md) |
| `handling`              | `strict`, `lenient`                             | [read](interaction/read.md), [vread](interaction/vread.md), [search-type](interaction/search-type.md), [search-system](interaction/search-system.md) and the compartment search                                                                                  |
| `respond-async`         | none                                            | search-type with `_summary=count`, [$cql](operation/cql.md), [Measure $evaluate-measure](operation/measure-evaluate-measure.md), see [Asynchronous Requests](../api.md#asynchronous-requests)                                                                    |
| `blaze.max-binary-size` | a non-negative integer                          | every response with a FHIR body, see [Maximum Binary Size](#maximum-binary-size)                                                                                                                                                                                 |

## Preference-Applied <Badge type="warning" text="Since 1.15.0"/>

The `Preference-Applied` response header lists every preference Blaze applied to a response, with the value it applied, as defined in [RFC 7240][1]. Blaze lists a preference in the successful responses of the interactions and operations honoring it, see the table above, if the request sent it with a valid value. So a client can tell a preference that wasn't applied from one that was. The preference `respond-async` is only listed in the `202 Accepted` of a request Blaze processes asynchronously, not in a synchronous response to a request that asked for it. The preference `blaze.max-binary-size` is listed in every successful response with a FHIR body to a request that sent it with a valid value, whether or not content was omitted. It isn't listed in responses without a body, like the `202 Accepted` of an asynchronous request.

Error responses don't list any preference. Several applied preferences are listed in one header, like:

```http
Preference-Applied: respond-async, handling=strict
```

## Maximum Binary Size <Badge type="warning" text="Since 1.15.0"/>

```
Prefer: blaze.max-binary-size=<bytes>
```

With the preference `blaze.max-binary-size`, Blaze omits the content of every `base64Binary` value larger than the given number of bytes from the response, except `Attachment.hash`, which is a hash of the content and not content itself. This covers the `data` of a `Binary` resource as well as the inline `data` of attachments, like in `DocumentReference.content`, `DiagnosticReport.presentedForm` or `Media.content`, and in extensions. The size counts the bytes of the content, not of its base64 encoding, like `Attachment.size` does. So `0` omits all non-empty content.

The preference applies to every response with a FHIR body: reads, searches including the resources added by `_include` and `_revinclude`, histories, create and update with `return=representation`, batches, transactions, operations like [$graph](operation/graph.md) and [Patient $everything](operation/patient-everything.md), the results of [asynchronous requests](../api.md#asynchronous-requests) and the [Admin API](admin.md). It applies after `_summary` and `_elements`, so content those parameters keep is still omitted if it's larger than the size.

Blaze ignores values that aren't non-negative integers, also with `Prefer: handling=strict`, and returns all content as without the preference.

### Omitted Content

An omitted value has no content but carries the [Omitted Binary Size](/fhir/en/StructureDefinition-omitted-binary-size.html){target="_self"} extension, holding the size of the content in bytes. Other elements, like `Attachment.size` and `Attachment.hash`, stay as they are stored.

Resources containing omitted content are tagged `SUBSETTED`. That includes contained resources and the resources containing them, the resources of `Bundle` entries and the resources of `Parameters`. The `Bundle`s and `Parameters` Blaze generates as response to searches, histories, batches, transactions, operations and asynchronous requests aren't tagged, because they aren't representations of stored resources. That also holds for such a `Bundle` or `Parameters` nested in another one, like the result of a search or operation in a batch: generated `Bundle`s of type `searchset`, `history`, `batch-response` and `transaction-response` and generated `Parameters` are never tagged, only the resources in them. Stored ones, carrying a `meta.versionId`, are tagged like any other stored resource. A stored `Bundle`, read by its id, is tagged if one of its entries contains omitted content. As with `_summary`, resources tagged `SUBSETTED` can't be used as the base of an [update](interaction/update.md).

A `Binary` of 12 MB, read with a size of 1 KiB:

```http
GET /fhir/Binary/0
Accept: application/fhir+json
Prefer: blaze.max-binary-size=1024
```

```http
HTTP/1.1 200 OK
Content-Type: application/fhir+json;charset=utf-8
Preference-Applied: blaze.max-binary-size=1024
Vary: Prefer, Accept
```

```json
{
  "resourceType": "Binary",
  "id": "0",
  "meta": {
    "versionId": "1",
    "lastUpdated": "2026-12-01T10:00:00Z",
    "tag": [
      {
        "system": "http://terminology.hl7.org/CodeSystem/v3-ObservationValue",
        "code": "SUBSETTED"
      }
    ]
  },
  "contentType": "application/pdf",
  "_data": {
    "extension": [
      {
        "url": "https://blaze-server.org/fhir/StructureDefinition/omitted-binary-size",
        "valueUnsignedInt": 12486347
      }
    ]
  }
}
```

### Getting the Content

The raw content of a `Binary` resource, read with a non-FHIR media type in the `Accept` header or the `_format` parameter, is never omitted. See [Binary Resources](interaction/read.md#binary-resources). The content of an attachment is only available by reading its resource without the preference.

### Paging

The preference isn't part of any paging link, so it applies only to the pages requested with it.

## Vary <Badge type="warning" text="Since 1.15.0"/>

Because responses can depend on preferences, every response of the FHIR API carries the header `Vary: Prefer`, also if the request didn't contain a `Prefer` header. That includes responses without body, like a `201 Created` with `return=minimal`, a `202 Accepted` of an asynchronous request or a `304 Not Modified`. That also includes the raw content of a `Binary` resource, which `return` decides about on update, also if the update creates the resource, and whose read lists `handling`.

[1]: <https://www.rfc-editor.org/rfc/rfc7240.html>
