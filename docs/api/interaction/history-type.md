# History Type

The history type interaction retrieves the history of all resources of a particular type.

```
GET [base]/[type]/_history
```

The return content is a Bundle with type set to `history` containing the versions of the resources in question, sorted with newest versions first, and including versions of resource deletions. The history type interaction supports paging which is described in depth in the separate [paging sessions](../../api.md#paging-sessions) section.

The history type interaction honors the preference `blaze.max-binary-size`. See [Maximum Binary Size](../prefer.md#maximum-binary-size). <Badge type="warning" text="Since 1.15.0"/>

## Search Result Parameters

| Name       | Since | Description                                                         |
|------------|-------|---------------------------------------------------------------------|
| `_since`   | 1.0.0 | only include resource versions created at or after the given instant |
| `_summary` | 1.0.0 | `true`, `count` and `false` are supported                           |

## Total with `_since` <Badge type="warning" text="Since 1.14.0"/>

If `_since` is given, the Bundle contains no `Bundle.total`. Blaze can't determine the number of history entries after the given instant efficiently, once versions created before that instant were purged after it, for example by the [Delete History](delete-history.md) interaction or the [Operation \$purge on Patient](../operation/patient-purge.md). The [History Instance](history-instance.md) interaction still returns `Bundle.total` with `_since`.

If the given instant is before the first transaction, the result is the complete history. In that case, the Bundle contains `Bundle.total`. <Badge type="warning" text="Since 1.15.0"/>

## Conditional Read <Badge type="warning" text="Since 1.15.0"/>

The `ETag` and `Last-Modified` headers identify the last change of the history. The history changes if any resource of the type is created, updated or deleted, if old versions of such a resource are deleted, and if the operation [\$purge](../operation/patient-purge.md) removes such a resource. If no resource of the type was ever created, both headers are missing.

If a client sends that `ETag` in the `If-None-Match` header, Blaze returns a `304 Not Modified` without a body as long as the history didn't change:

```
GET [base]/Patient/_history
If-None-Match: W/"<opaque>"

HTTP/1.1 304 Not Modified
Last-Modified: Tue, 22 Dec 2026 09:03:22 GMT
ETag: W/"<opaque>"
Cache-Control: no-cache
```

> [!WARNING]
> The `ETag` is opaque. Clients must only send it back or compare it with another one, and never interpret its content. Its format can change at any time.

* The `ETag` can also have a new value although the history stays the same. Blaze then returns the complete page.
* The `next` link of a page confirmed by a `304` still works.
* The header `Cache-Control: no-cache` allows caches to store the response, but requires them to ask Blaze before each use.
* With `_since`, the `ETag` can also change without a change of the result, because changes of versions created before the given instant count as well.
* In [batches](batch.md) and [transactions](transaction.md), `Bundle.entry.request.ifNoneMatch` has the same effect.
* The `If-Modified-Since` header is not supported.

## Large Histories

For histories with more than 2^31-1 entries, the data type of `Bundle.total` can no longer store the number of history entries. In that case, for numbers higher than 2^31-1, Blaze omits the `Bundle.total` value and instead uses the [Grand Total](/fhir/en/StructureDefinition-grand-total.html){target="_self"} extension to represent the number of entries using the string data type. To stay backward compatible with existing clients and to allow downgrades to older Blaze versions, Blaze emits the extension under both the current `https://blaze-server.org/fhir` canonical and the legacy `https://samply.github.io/blaze/fhir` canonical; the legacy canonical will be removed in the next major version (v2). A bundle would look like this:

```json
{
  "resourceType": "Bundle",
  "type": "history",
  "_total": {
    "extension": [
      {
        "url": "https://blaze-server.org/fhir/StructureDefinition/grand-total",
        "valueString": "1000000000000"
      },
      {
        "url": "https://samply.github.io/blaze/fhir/StructureDefinition/grand-total",
        "valueString": "1000000000000"
      }
    ]
  }
}
```
