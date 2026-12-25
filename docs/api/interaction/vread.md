# Versioned Read

The versioned read interaction accesses a specific version of a resource. The available versions of a resource can be discovered via the [history](history-instance.md) interaction.

```
GET [base]/[type]/[id]/_history/[vid]
```

On success, Blaze returns the requested version of the resource with a `200 OK`. As with the [read](read.md) interaction, the response contains an `ETag` header with the version id and a `Last-Modified` header with the transaction time of that version:

```
HTTP/1.1 200 OK
Last-Modified: Tue, 24 Jun 2025 09:03:22 GMT
ETag: W/"23"
```

## Summary <Badge type="warning" text="Since 1.15.0"/>

As with the [read](read.md#summary) interaction, the `_summary` parameter set to `true` returns only the summary elements of the requested version, marked with the `SUBSETTED` tag:

```
GET [base]/[type]/[id]/_history/[vid]?_summary=true
```

Unsupported values are handled the same way as in the [read](read.md#summary) interaction.

## Binary Resources <Badge type="warning" text="Since 1.12.0"/>

As with the [read](read.md) interaction, every version of a `Binary` resource can be retrieved either as FHIR resource or in binary form. Blaze decides based on the `Accept` header of the request:

* `application/fhir+json` and `application/fhir+xml` (as well as `*/*` or a missing `Accept` header) return the `Binary` resource itself, with its content Base64 encoded in `Binary.data`,
* every other media type returns the raw content of `Binary.data`.

```sh
curl -H 'Accept: application/pdf' "http://localhost:8080/fhir/Binary/AT4S2E5FQTPTIQPP/_history/2"
```

As with the [read](read.md#binary-resources) interaction, the `_format` query parameter takes precedence over the `Accept` header and its value decides in the same way. <Badge type="warning" text="Since 1.15.0"/>

```sh
curl "http://localhost:8080/fhir/Binary/AT4S2E5FQTPTIQPP/_history/2?_format=application/pdf"
```

The `Content-Type` header of such a binary response is taken from `Binary.contentType` of that version, defaulting to `application/octet-stream` if that property is missing. Blaze doesn't match it against the media types requested in the `Accept` header or the `_format` parameter. If the `Accept` header decides, both kinds of response carry the header `Vary: Accept`, see [Content Negotiation](../../api.md#vary). <Badge type="warning" text="Since 1.15.0"/>

The [`_summary`](#summary) parameter doesn't apply to the raw content and is ignored in that case. <Badge type="warning" text="Since 1.15.0"/>

## Preferences

The versioned read interaction honors the preference `handling` in the check of the [`_summary`](#summary) parameter. See [Preferences](../prefer.md).

The versioned read interaction honors the preference `blaze.max-binary-size`, but never omits the raw content of a `Binary` resource. See [Maximum Binary Size](../prefer.md#maximum-binary-size). <Badge type="warning" text="Since 1.15.0"/>

## Handling Errors

| Status Code                | Description                                                                                                                     |
|----------------------------|---------------------------------------------------------------------------------------------------------------------------------|
| `400 Bad Request`          | The id or the version id given in the URL is invalid. Both are restricted to 64 characters of `A-Z`, `a-z`, `0-9`, `-` and `.`. |
| `404 Not Found`            | The given version of the resource doesn't exist.                                                                                |
| `410 Gone`                 | The given version marks the deletion of the resource. The `ETag` and `Last-Modified` headers refer to the deletion.             |
| `422 Unprocessable Entity` | The `_summary` parameter has an unsupported value and the `Prefer` header is set to `handling=strict`. See [Summary](#summary). |

All error responses contain an `OperationOutcome` with details in the body. `404 Not Found` responses carry a `Cache-Control: no-cache` header because a resource version with the given id may come into existence later.

## Deleted Histories

Versions removed via the [delete history](delete-history.md) or the [delete history version](delete-history-version.md) interaction are no longer accessible and will result in a `404 Not Found`. The current version of the resource stays accessible.
