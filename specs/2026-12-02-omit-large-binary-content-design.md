# Omitting Large Binary Content

- Start Date: 2026-12-02
- Status: Accepted
- Issues: #4838

## Summary

A client can send the preference `Prefer: blaze.max-binary-size=<bytes>`, and Blaze omits every `base64Binary` value whose content is larger from the FHIR response, except `Attachment.hash`, in every interaction and operation. Each omitted value is replaced by an extension stating its size, and the resources containing an omitted value are tagged `SUBSETTED`, but not the envelopes Blaze generates around them, like the `Bundle` of a search. `Preference-Applied` lists this preference together with the other preferences Blaze applies (#4843). The content is omitted when the response is encoded as FHIR, so a single place covers all responses, and the bodies of responses to clients not sending the preference stay as they are.

## Motivation

Binary content is always part of a resource in a response: the `data` of a `Binary` and the inline `data` of an `Attachment`, e.g. in `DocumentReference.content` or `DiagnosticReport.presentedForm`. A single resource can carry many megabytes of it, which is enough to crash a client with little memory. That happened to the frontend on the demo server, which runs with 128 MiB, when it showed a `Binary` of 12 MB (#4804).

`_summary` and `_elements` can't prevent that in general. They decide by element, not by size: a client that wants complete resources except for large content can't ask for that. It gets either everything, including content of many megabytes, or loses the non-summary elements of all resources. And they aren't available on every result: `$graph` has no `_summary`, and a result mixing types, like the system history or a search with `_include`, can only be summarized as a whole. A client loading `Binary` resources only as summary would still get their content in mixed results and in attachments of other resources, and would lose all elements of a `Binary` that aren't part of its summary.

### Goals

* A client can ask Blaze to omit binary content above a size it chooses, with a single request header that works on every interaction and operation answering with FHIR resources.
* All resources of a response are covered, see [Scope](#scope).
* The client can tell which content was omitted and how large it is.
* The client can tell whether Blaze applied the preference.
* A resource with omitted content can't be stored back by accident, also if the content was omitted in a nested resource, like an entry of a stored `Bundle`.
* The bodies of responses to clients that don't send the preference stay byte-for-byte the same and cost nothing extra to produce.

### Non-Goals

* No limit on the size of other elements, like long strings or a narrative. Only `base64Binary` values are omitted.
* No limit on the size of a whole response. The size applies to each value on its own.
* No savings in Blaze itself. Resources are read from the resource store and parsed in full as today. What gets smaller is the serialized response, its transfer and the memory the client needs. Storing binary content separately from resources would be a much larger design of its own.
* No change to the raw content of a `Binary` read with a non-FHIR `Accept` header. That is the way to download the content of a `Binary`.
* No memory-safe way to get the content of a single attachment. See [Drawbacks](#drawbacks) and [Future Work](#future-work).
* No change to request bodies. Content sent by a client is stored in full.
* No support in GraphQL, whose responses aren't FHIR resources.

## Usage

The frontend, or any other client, sends the preference with every request whose response it doesn't want to contain large content. The size is the client's choice. The following examples use 1 KiB.

### Large Content

A `Binary` of 12 MB:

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
    "tag": [{
      "system": "http://terminology.hl7.org/CodeSystem/v3-ObservationValue",
      "code": "SUBSETTED"
    }]
  },
  "contentType": "application/pdf",
  "_data": {
    "extension": [{
      "url": "https://blaze-server.org/fhir/StructureDefinition/omitted-binary-size",
      "valueUnsignedInt": 12486347
    }]
  }
}
```

The content can still be downloaded with a non-FHIR `Accept` header. The preference doesn't affect it, even if it's sent:

```http
GET /fhir/Binary/0
Accept: application/pdf
Prefer: blaze.max-binary-size=1024
```

```http
HTTP/1.1 200 OK
Content-Type: application/pdf
Vary: Prefer, Accept
```

The body holds all 12486347 bytes.

### Small Content

A `Binary` with 7 bytes of content is returned as stored, because its content isn't larger than the size. The preference was still applied:

```http
HTTP/1.1 200 OK
Preference-Applied: blaze.max-binary-size=1024
Vary: Prefer, Accept
```

```json
{
  "resourceType": "Binary",
  "id": "1",
  "meta": {"versionId": "2", "lastUpdated": "2026-12-01T10:00:00Z"},
  "contentType": "text/plain",
  "data": "MTA1NjE0Cg=="
}
```

### Attachments in a Search

A search for `DocumentReference` resources including their patients. Only the large attachment is omitted, the small one stays. The `DocumentReference` containing the omitted value is tagged. The `Patient` isn't, and neither is the `Bundle`, which Blaze generates for the search, the same as with `_summary`:

```http
GET /fhir/DocumentReference?_include=DocumentReference:subject
Prefer: blaze.max-binary-size=1024
```

```json
{
  "resourceType": "Bundle",
  "type": "searchset",
  "entry": [{
    "resource": {
      "resourceType": "DocumentReference",
      "id": "0",
      "meta": {
        "versionId": "3",
        "tag": [{"system": "http://terminology.hl7.org/CodeSystem/v3-ObservationValue", "code": "SUBSETTED"}]
      },
      "content": [{
        "attachment": {
          "contentType": "application/pdf",
          "_data": {"extension": [{"url": "https://blaze-server.org/fhir/StructureDefinition/omitted-binary-size", "valueUnsignedInt": 3145728}]}
        }
      }, {
        "attachment": {"contentType": "text/plain", "data": "MTA1NjE0Cg=="}
      }]
    }
  }, {
    "resource": {"resourceType": "Patient", "id": "0", "meta": {"versionId": "1"}}
  }]
}
```

The same holds for the result of `$graph`, the system history and all other responses listed under [Scope](#scope).

### A Stored Bundle

A stored document `Bundle` with a large attachment in one of its entries, read by its id with the preference, is tagged at the top as well, because it's a stored resource. Updating it with that representation is rejected, as for any resource tagged `SUBSETTED`:

```http
PUT /fhir/Bundle/0
Content-Type: application/fhir+json

{"resourceType": "Bundle", "id": "0", "meta": {"versionId": "1", "tag": [{"system": "http://terminology.hl7.org/CodeSystem/v3-ObservationValue", "code": "SUBSETTED"}]}, "type": "document", ...}
```

```http
HTTP/1.1 400 Bad Request
```

### Without or With an Invalid Preference

Without the preference, or with a value that isn't a non-negative integer like `blaze.max-binary-size=large`, the body is the same as today, with all content, and `Preference-Applied` doesn't list the preference. As every response, it carries `Vary: Prefer`. An invalid value is ignored also with `Prefer: handling=strict`.

## Design

### Preference

```
Prefer: blaze.max-binary-size=<bytes>
```

The value is a non-negative integer. A `base64Binary` value is omitted if the size of its content is larger than the value, so `0` omits all non-empty content. Any other value makes the preference invalid, and an invalid preference is ignored, also with `handling=strict`. The preference can be combined with other preferences in the same header, like `return=representation` or `respond-async`.

The size counts the bytes of the content, not of its base64 encoding, like `Attachment.size` does. It's computed from the base64 string without decoding it: three quarters of its length, minus the number of trailing `=`. That's exact for well-formed base64, which is all Blaze accepts in new JSON and XML content. Values stored before, or read from CBOR, which doesn't check the encoding, may not be well-formed. For them, the computed size is an estimate, which is used both for the decision and for the extension.

### Elements

All values of the type `base64Binary`, wherever they occur in a resource. In FHIR R4 these are, among others, `Binary.data`, `Attachment.data` and `Signature.data`. Attachments occur in many resources, like `DocumentReference`, `DiagnosticReport`, `Media`, `Library` and `Communication`, and in extensions as `valueAttachment`. Selecting values by type rather than by a list of elements means no list has to be maintained.

`Attachment.hash` is the only exception. It has the type `base64Binary`, but it holds the SHA-1 hash of the content, not content. It is the only `base64Binary` element in R4 that describes other content instead of holding it. A SHA-1 hash has 20 bytes, so every size below 20 would omit it. A client then couldn't verify content it fetches by `Attachment.url`, and a resource whose attachment has only a `url` and a `hash` would be tagged `SUBSETTED`, although it carries no content at all. The hash stays as stored, like `Attachment.size`.

### Marking

An omitted value is replaced by a `base64Binary` without a value, carrying the extension `https://blaze-server.org/fhir/StructureDefinition/omitted-binary-size` with a `valueUnsignedInt` of the size of the content in bytes. FHIR allows a primitive with extensions but without a value. Extensions the value already had are kept.

An `unsignedInt` holds sizes up to 2^31-1 bytes. In Blaze, a `base64Binary` value is a Java string, which holds at most 2^31-1 characters, so the content of an inline value can't exceed about 1.6 GB, which is below that bound. `Attachment.size` of FHIR R4 has the same type and the same limit. Should binary content ever be stored outside resources and exceed the bound, the extension can follow the pattern Blaze uses for `Bundle.total` with its grand total extension: a `valueUnsignedInt` without a value, carrying an extension with the size as string.

The stored elements `Attachment.size` and `Attachment.hash` stay as they are, also if they are missing. They are data of the author of the resource: FHIR doesn't require a server to fill them in, and Blaze stores them as sent, without computing or checking them. Keeping the size in the extension separates what Blaze generates from what is stored, so a client still sees the stored resource, minus the omitted values. `Binary` has no such elements anyway. The hash isn't computed either, because that would require decoding the content and hashing it on every response, and it serves to verify fetched content rather than to decide whether to fetch it.

### Tagging

`SUBSETTED` marks a representation as a subset of a source resource. So the resources tagged are those that are representations of stored resources, not the envelopes Blaze generates around them:

* **The root of the response body** is tagged if it contains an omitted value and is a representation of a stored resource. Stored resources carry `meta.versionId`, which Blaze sets on every version it stores, while the envelopes Blaze generates don't: the `Bundle`s of searches, histories, batches and transactions, the `Bundle`s returned by operations like `$graph` and `$everything`, and the `Parameters` returned by operations. A stored `Bundle` read by its id is tagged, an envelope isn't, the same as with `_summary`, which tags only the entries of a search.
* **Every resource below the root**, at any depth, is tagged if it contains an omitted value: the resources of the entries of a `Bundle`, the resources of a `Parameters`, and every resource with a contained resource containing one, together with that contained resource.
* **Except the envelopes nested below the root.** Generated `Bundle`s of type `searchset`, `history`, `batch-response` and `transaction-response` and generated `Parameters` are envelopes wherever they appear, like the result of a search or an operation in the entry of a batch or of an asynchronous request. They aren't tagged themselves, but the resources in them are, so a search or operation answered in a batch is tagged the same way as answered directly. As at the root, they are told apart from stored resources by the missing `meta.versionId`: a stored `Bundle` of such a type, or a stored `Parameters`, found below the root, like in the result of a search, is tagged, so it can't be stored back by accident. A stored resource containing a generated envelope is still tagged at the top if it's the root.

`$expand` returns the stored `ValueSet` with its expansion, keeping its `meta.versionId`, so it's tagged as root if it contains an omitted value. That's what the rule intends, because it's derived from a stored resource.

Blaze rejects updates of resources tagged `SUBSETTED` and such entries of batches and transactions, so a client can't store a resource with omitted content by accident. That includes a stored `Bundle` whose content was omitted in one of its entries, because it's tagged at the top. Creates don't check the tag today, see [Drawbacks](#drawbacks).

### Response Headers

Blaze lists every preference it applied to a response in `Preference-Applied` (#4843). `blaze.max-binary-size=<value>` is added after the preferences the interaction or operation lists, like `Preference-Applied: handling=strict, blaze.max-binary-size=1024`.

`blaze.max-binary-size=<value>` is listed if the preference is valid and the response has a FHIR body, whether any content was omitted. It tells the client that Blaze honored the preference, so it can rely on getting no content above the size. The `SUBSETTED` tag and the extension in the resources show whether content was actually omitted. It isn't listed in error responses, whose body is an `OperationOutcome` without binary content. It also isn't listed in the `202 Accepted` of an asynchronous request, which has no FHIR body. The response fetching the result lists it, according to the preference of that request.

Every response carries `Vary: Prefer` (#4843) and, if the `Accept` header chose its format, `Vary: Accept` (#4844). So a cache doesn't serve a response with omitted content to a client that didn't ask for it, or the other way around. This design adds no `Vary` header of its own.

### Scope

The preference applies to every response with a FHIR body. The root of the body is tagged if it's a stored resource, see [Tagging](#tagging):

| Response                                           | Covered                                                               | Root            |
|----------------------------------------------------|-----------------------------------------------------------------------|-----------------|
| read, vread                                        | the resource                                                          | stored resource |
| search-type, search-system, search-compartment     | the matches and the resources added by `_include` and `_revinclude`   | envelope        |
| history-instance, history-type, history-system     | all versions                                                          | envelope        |
| create, update with `return=representation`        | the returned resource                                                 | stored resource |
| batch, transaction                                 | the resources in the response entries                                 | envelope        |
| operations, like `$graph` and `$everything`        | the returned resource, `Bundle` or the resources in a `Parameters`    | envelope, except a returned stored resource |
| asynchronous requests                              | the result, according to the preference of the request fetching it    | envelope        |
| admin API                                          | the returned resources, like jobs                                     | stored resource, or envelope for searches |
| raw content of a `Binary` (non-FHIR `Accept`)      | not covered                                                           |                 |

Within a resource, all `base64Binary` values are covered, including those in contained resources and in extensions.

### Interaction with `_summary` and `_elements`

The preference applies to the response after `_summary` and `_elements`, so it always has the last word. Content the parameters omit stays out. Content they keep is omitted if it's larger than the size. For example, `_elements=content` on a `DocumentReference` keeps the attachments, but their large content is omitted. `_summary=true` already omits `Binary.data`, so the preference only adds something there for attachments that are summary elements of other resources.

### Paging

The preference isn't part of any URL. Self links, paging links and page tokens stay unchanged, and a client sends the preference with every page it requests. A page requested without it contains all content.

### Getting the Content

The content of a `Binary` is downloaded with a non-FHIR `Accept` header, which the preference doesn't affect. The content of an attachment is only available by reading its resource again without the preference, which returns all attachments of the resource as base64 in a FHIR body, see [Drawbacks](#drawbacks).

### Where Content is Omitted

Responses are encoded in three places, which all end in the encoding of a FHIR body as JSON or XML:

* The general encoding of FHIR responses, used by most interactions and operations.
* The read and vread of `Binary`, which either encode a FHIR body or, for a non-FHIR `Accept` header, return the raw content, decoded from `Binary.data`.
* The admin API, which encodes its responses itself.

The content is omitted in the branches encoding a FHIR body, after the format was decided, so that every response with a FHIR body is covered and the raw content never is. Omitting it before the decision would make the raw download of a `Binary` empty, because the raw content is decoded from the very value that is omitted. If the request carries no valid preference, the body is encoded as today, so other responses cost nothing extra.

The transformation walks the body: a resource, a `Bundle` with its entries, or a `Parameters` with its parameters, and in each resource all elements, including contained resources. FHIR values in Blaze are generic maps, so the walk is generic and doesn't depend on resource types. It visits each element once, as serialization does, so its cost grows with the size of the response.

### Documentation

The preference gets a section on the page `docs/api/prefer.md`, which describes all preferences Blaze supports (#4843). The pages of the interactions and operations in the [Scope](#scope) link to it, with a since badge of the milestone v1.15.0 of #4838: `docs/api/interaction/read.md`, `vread.md`, `search-type.md`, `search-system.md`, `history-instance.md`, `history-type.md`, `history-system.md`, `create.md`, `update.md`, `batch.md`, `transaction.md` and `docs/api/operation/graph.md`, `patient-everything.md`. The extension is defined in the Blaze implementation guide (`modules/ig`).

## Drawbacks

* There's no memory-safe way to get the content of a single attachment. Reading its resource again without the preference returns all attachments of the resource as base64 in a FHIR body, which is the case the preference avoids. A client like the frontend, which offers inline content as `data:` links, can only show the size of an omitted attachment. A `Binary` doesn't have this problem, because its raw content can be downloaded.
* The size limits each value, not the response. A search returning 50 resources with an attachment just below the size still returns 50 times that much content.
* Blaze still reads and parses the full content and holds it in memory while building the response. The preference protects the client, not Blaze.
* Every response with the preference is walked once more before it's serialized.
* Creates don't check the `SUBSETTED` tag today, only updates and entries of batches and transactions. A client posting a resource with omitted content as new resource stores it without that content. That gap exists for `_summary` already.
* Clients have to know the extension to tell the size of omitted content. Clients that don't know it still see the `SUBSETTED` tag.

## Alternatives

### How the Client Asks

1. **A preference of the `Prefer` header (RFC 7240) (chosen).** Preferences are optional by definition: a server that doesn't know one ignores it, which is the behavior wanted here. The header isn't part of the URL, so links and page tokens stay as they are.
2. **A query parameter, like `_summary`.** It would be part of the URL and therefore of the links Blaze builds, and other servers reject unknown parameters under strict handling.
3. **A custom header.** Works like a preference, but outside the mechanism HTTP defines for this.
4. **A server setting**, like the maximum auto-inflate size of Smile CDR. It applies to all clients alike, so the frontend and API clients, which want complete resources, couldn't share a server.

### Where Content is Omitted

1. **When the response is encoded as FHIR (chosen).** One rule in the encoding of FHIR bodies covers all interactions and operations, including future ones.
2. **When resources are read.** A new content variant next to the complete and the summary one, which skips large values while parsing the CBOR from the resource store, like the summary variant skips non-summary elements. It would save parsing and memory in Blaze as well. But every place reading resources for a response, more than a dozen across interactions and operations, would have to pass the variant on, and the resource cache, keyed by type, hash and variant, would hold one entry per size a client chooses.
3. **In each interaction.** Like `_summary` today. The most work, and easy to miss in new operations, as `$graph` shows, which supports no `_summary`.
4. **Inside the serializers.** Omitting values while writing JSON or XML would save the extra walk. But the `meta` of a resource is written before its content, so whether to tag it isn't known yet when it's written, and JSON and XML have separate writers, so the rule would have to be implemented twice.

### Size

1. **A size per value, chosen by the client (chosen).** Small content, like the CQL in `Library.content` or a small image, stays, so clients like the frontend can still show it. Whether a value is omitted depends only on the value, so it's predictable.
2. **Omitting all content.** A fixed preference without a value, like `omit-attachment-data`, would fit a content variant when reading (Alternative 2 under [Where](#where-content-is-omitted-1)), but also omits small content. A size of `0` covers this case.
3. **A total size per response**, like the maximum auto-inflate size of Smile CDR. It would bound the response, but whether a value is omitted would depend on the values before it, so the same resource could come with or without its content depending on the search it's found by and its position on the page.

### Elements

1. **All `base64Binary` values, except `Attachment.hash` (chosen).** This covers `Binary.data` in mixed results like the one of `$graph`, which started this design, and needs no list of elements. The single exception is the hash of the content, which isn't content itself, see [Elements](#elements).
2. **All `base64Binary` values without exception.** A size below 20 would also omit `Attachment.hash`, see [Elements](#elements).
3. **Only `base64Binary` values of non-summary elements.** The definitions of FHIR mark all content elements as non-summary and `Attachment.hash` as summary, so no exception would be needed. But `Parameters.parameter.value[x]` is a summary element, so a `valueBase64Binary` in a `Parameters` would never be omitted. The omission would also have to know the element of each value, not only its type.
4. **Only `Attachment.data`.** Leaves `Binary.data` in mixed results uncovered.

### Marking

1. **`SUBSETTED` tag plus an extension with the size (chosen).** The extension works the same for every `base64Binary` value, so a client doesn't need to know the types containing one.
2. **`SUBSETTED` tag only.** The client could see that something is missing, but not what and how much.
3. **Setting `Attachment.size` if it's missing.** `Binary` has no such element, so the extension would be needed anyway. It would mix stored and generated values: a client couldn't tell whether a `size` was stored or computed, and a wrong stored `size` would contradict the computed one.
4. **The standard extension `data-absent-reason`.** It states why a value is missing in the data, not that it's omitted from this representation, so a client couldn't tell stored absence from omitted content. None of its codes fits, and it carries no size.

### Tagging

1. **The root if it's a stored resource, and every resource below it containing an omitted value (chosen).** Consistent with `_summary`, which doesn't tag the envelopes Blaze generates, and it still protects stored `Bundle`s and resources with contained resources, because the guard against storing subsetted resources checks the tag of the top-level resource only.
2. **Every resource containing an omitted value, including the envelopes.** Simpler, but tags generated `Bundle`s and `Parameters`, which aren't subsets of any source resource, unlike with `_summary`.
3. **Only the resource holding the value**, as `_summary` tags the entries of a search. A stored `Bundle` with omitted content in an entry could be stored back without that content.

### Invalid Values

1. **Ignored, also with `handling=strict` (chosen).** RFC 7240 lets a server ignore any preference, Blaze already ignores invalid values of `return`, and a `Preference-Applied` without the preference tells the client that it wasn't applied. RFC 7240 defines `handling` for the processing of a request as a whole, and FHIR applies it to search parameters, so clients may not expect it to apply to other preferences.
2. **Rejected with 400 under `handling=strict`**, as Blaze does for unsupported `_summary` values.

### `Preference-Applied`

1. **Whenever the preference is valid (chosen).** The client learns that Blaze supports the preference, which it can't learn from a response without large content otherwise. Whether something was omitted is shown in the resources.
2. **Only if something was omitted**, as Fedora and OData do. The client couldn't tell an unsupported preference from a response without large content.

### Name

`blaze.max-binary-size`. RFC 7240 defines the name of a preference as a plain token and says nothing about prefixes. The `blaze.` prefix is a convention, like the `odata.` prefix of the OData preferences, marking the preference as specific to Blaze. OData 4.01 later dropped the prefix, so `odata.maxpagesize` became `maxpagesize`, and services have to support both names since. Blaze would accept the same cost should FHIR ever standardize such a preference.

Not `omit-values`, which OData registered with another meaning. And not a new value of `return`, which RFC 7240 defines (Section 4.2) and FHIR extends with `OperationOutcome`: only the first instance of a preference counts and its values are mutually exclusive, so it couldn't be combined with `return=representation`.

## Prior Art

* **RFC 7240** (Prefer Header for HTTP) defines the preferences `respond-async` (Section 4.1), `return` with `minimal` and `representation` (Section 4.2), `wait` (Section 4.3) and `handling` with `strict` and `lenient` (Section 4.4). A server ignores preferences it doesn't support (Section 2), can confirm applied preferences with `Preference-Applied` (Section 3), and has to list `Prefer` in `Vary` if the response depends on a preference, regardless of whether the client sent it (Section 2). Preferences are registered with IANA under Specification Required (Section 5). The registry has no preference limiting sizes; `odata.maxpagesize` limits the number of items.
* **FHIR** uses `return`, adding the value `OperationOutcome`, `handling`, applied to search parameters, and `respond-async` for asynchronous requests. `_summary` and `_elements` (search.html#summary, #elements) subset by element and require the `SUBSETTED` tag. `Attachment.size` is the number of bytes before base64 encoding, and "allows applications to determine whether they should fetch the content automatically in advance, or refuse to fetch it at all"; it's called redundant if the content is inline, but useful if it's referenced by `url`. `Attachment.hash` is the SHA-1 of the bytes, meant to detect technical failures, not as a signature (datatypes.html#Attachment). Both are optional, and FHIR doesn't require a server to fill them in. `Binary` has neither and can be read as raw content (binary.html).
* **OData 4.01** `omit-values`: a service omitting values must say so with `Preference-Applied`. OData 4.01 also dropped the `odata.` prefix of its preferences, keeping the prefixed names valid.
* **W3C LDP 1.0 Section 7.2 and the Fedora API**: `Prefer: return=representation; include=…; omit=…` select parts of a representation, confirmed with `Preference-Applied`.
* **DICOMweb (PS3.18 Section 10.4.3.3.2 and F.2.6)**: large values in metadata are replaced by a `BulkDataURI` above a size threshold, from which the client fetches them.
* **Smile CDR and HAPI FHIR** ([Binary Data](https://smilecdr.com/docs/fhir_repository/binary_data.html)), the closest analog:
  * The *maximum auto-inflate size* omits binary content from reads and searches by size, but as a server setting, as a total budget per response, only for content stored externally, and with a link to the content instead.
  * `$binary-access-read?path=<FHIRPath>` returns the raw content of any `base64Binary` element, like `GET /DocumentReference/[id]/$binary-access-read?path=DocumentReference.content.attachment` or `path=Binary.data`. It's the model for the operation under [Future Work](#future-work). `$binary-access-write` writes content and is out of scope, see [Non-Goals](#non-goals).
  * Raw `Media` content is served for an `Accept` header matching its content type or `_output=data`, the same idea as the raw read of a `Binary` in Blaze.
  * Externalized storage (database blob, filesystem, S3) moves content out of resources, the separate storage left to a design of its own under [Non-Goals](#non-goals).
  * HAPI FHIR marks externalized content as a `_data` without a value, carrying the extension `http://hapifhir.io/fhir/StructureDefinition/externalized-binary-id`, the same shape as the marking of this design.

## Future Work

* An operation returning the raw content of a single `base64Binary` element, modeled on `$binary-access-read?path=<FHIRPath>` of HAPI FHIR, reusing its name and parameter, so that a client can fetch the content of an attachment without reading all attachments of its resource.
* Checking the `SUBSETTED` tag on create as well, like on update.
* Omitting content when reading resources (Alternative 2 under [Where](#where-content-is-omitted-1)), for a fixed size, to save parsing and memory in Blaze as well.
* Computing or checking `Attachment.size` and `Attachment.hash` on create and update, so that stored values always match the content. That changes stored data and the behavior of writes, so it's a decision of its own.
* Registering the preference with IANA.
* The frontend sending the preference with every backend request, which lets it show `Binary` resources and attachments completely, except for large content.

## Verification

* The examples under [Usage](#usage) as integration tests against a running Blaze: reading a `Binary`, searching a `DocumentReference` with its attachments and `_include`, and updating a stored document `Bundle` read with the preference.
* The roots of all responses in the [Scope](#scope) table are tagged as listed there.
* `Preference-Applied` lists `blaze.max-binary-size` as described under [Response Headers](#response-headers), also together with other applied preferences, like `handling=strict, blaze.max-binary-size=1024`.
* The raw read of a `Binary` with the preference returns the complete content, in a test of the raw read of `Binary` and in the integration tests.
* Unit tests of the encoding of FHIR bodies showing that bodies of responses without the preference are unchanged.
