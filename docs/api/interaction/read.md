# Read

The read interaction accesses the current version of a resource.

```
GET [base]/[type]/[id]
```

On success, Blaze returns the resource with a `200 OK`. The response contains an `ETag` header with the version id of the resource and a `Last-Modified` header with the transaction time of its last change:

```
HTTP/1.1 200 OK
Last-Modified: Tue, 24 Jun 2025 09:03:22 GMT
ETag: W/"23"
```

The version id in the `ETag` header is identical to `meta.versionId` of the returned resource and can be used in an `If-Match` header of a subsequent [update](update.md) to detect concurrent modifications.

## Summary <Badge type="warning" text="Since 1.15.0"/>

With the `_summary` parameter set to `true`, Blaze returns only the elements of the resource marked as summary elements in the FHIR specification. Such a resource is marked with the `SUBSETTED` tag and can't be used as the base of an [update](update.md).

```
GET [base]/[type]/[id]?_summary=true
```

The summary is useful to read the metadata of a `Binary` resource without its content, because `Binary.data` isn't a summary element. The value `false` returns the complete resource, as does a missing `_summary` parameter.

The values `text` and `data` aren't supported, and `count` is only defined for search. By default, Blaze ignores them and returns the complete resource. With the `Prefer` header set to `handling=strict`, Blaze returns a `422 Unprocessable Entity` instead.

## Binary Resources <Badge type="warning" text="Since 0.31"/>

`Binary` resources can be read either as FHIR resource or in binary form. Blaze decides based on the `Accept` header of the request:

* `application/fhir+json` and `application/fhir+xml` (as well as `*/*` or a missing `Accept` header) return the `Binary` resource itself, with its content Base64 encoded in `Binary.data`,
* every other media type returns the raw content of `Binary.data`.

```sh
curl -H 'Accept: application/pdf' "http://localhost:8080/fhir/Binary/AT4S2E5FQTPTIQPP"
```

The `_format` query parameter takes precedence over the `Accept` header. Blaze decides on its value in the same way as on the `Accept` header. In addition, the short forms `json` and `xml` return the `Binary` resource itself. So a client that can't set the `Accept` header, like a browser that follows a link, can download the raw content. <Badge type="warning" text="Since 1.15.0"/>

```sh
curl "http://localhost:8080/fhir/Binary/AT4S2E5FQTPTIQPP?_format=application/pdf"
```

The `Content-Type` header of such a binary response is taken from `Binary.contentType`, defaulting to `application/octet-stream` if that property is missing. Blaze doesn't match it against the media types requested in the `Accept` header or the `_format` parameter. If the `Accept` header decides, both kinds of response carry the header `Vary: Accept`, see [Content Negotiation](../../api.md#vary). <Badge type="warning" text="Since 1.15.0"/>

The [`_summary`](#summary) parameter doesn't apply to the raw content and is ignored in that case. <Badge type="warning" text="Since 1.15.0"/>

## Preferences

The read interaction honors the preference `handling` in the check of the [`_summary`](#summary) parameter. See [Preferences](../prefer.md).

The read interaction honors the preference `blaze.max-binary-size`, but never omits the raw content of a `Binary` resource. See [Maximum Binary Size](../prefer.md#maximum-binary-size). <Badge type="warning" text="Since 1.15.0"/>

## Handling Errors

| Status Code                | Description                                                                                                                                                                                                               |
|----------------------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `400 Bad Request`          | The id given in the URL is invalid. Ids are restricted to 64 characters of `A-Z`, `a-z`, `0-9`, `-` and `.`.                                                                                                              |
| `404 Not Found`            | No resource with the given id exists.                                                                                                                                                                                     |
| `410 Gone`                 | The resource existed but is deleted. The `ETag` and `Last-Modified` headers refer to the deletion. Past versions are still accessible via the [versioned read](vread.md) and [history](history-instance.md) interactions. |
| `422 Unprocessable Entity` | The `_summary` parameter has an unsupported value and the `Prefer` header is set to `handling=strict`. See [Summary](#summary).                                                                                           |

All error responses contain an `OperationOutcome` with details in the body.

## Conditional Read

Conditional reads via the `If-Modified-Since` or `If-None-Match` headers are not implemented yet. Accordingly Blaze advertises `CapabilityStatement.rest.resource.conditionalRead` as `not-supported`.
