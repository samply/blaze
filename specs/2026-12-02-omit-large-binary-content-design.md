# Leaving Out Large Binary Content

- Start Date: 2026-12-02
- Status: Proposed
- Issues: #4838

## Summary

A client can send the preference `Prefer: blaze.max-binary-size=<bytes>`, and Blaze leaves every `base64Binary` value whose content is larger out of the FHIR response, in every interaction and operation. Each left-out value is replaced by an extension stating its size, and every resource containing a left-out value is tagged `SUBSETTED`. The content is left out when the response is encoded as FHIR, so a single place covers all responses, and the bodies of responses to clients not sending the preference stay as they are.

## Motivation

Binary content is always part of a resource in a response: the `data` of a `Binary` and the inline `data` of an `Attachment`, e.g. in `DocumentReference.content` or `DiagnosticReport.presentedForm`. A single resource can carry many megabytes of it, which is enough to crash a client with little memory. That happened to the frontend on the demo server, which runs with 128 MiB, when it showed a `Binary` of 12 MB (#4804).

`_summary` and `_elements` can't prevent that in general. They decide by element, not by size: a client that wants complete resources except for large content can't ask for that. It gets either everything, including content of many megabytes, or loses the non-summary elements of all resources. And they aren't available on every result: `$graph` has no `_summary`, and a result mixing types, like the system history or a search with `_include`, can only be summarized as a whole. A client loading `Binary` resources only as summary would still get their content in mixed results and in attachments of other resources, and would lose all elements of a `Binary` that aren't part of its summary.

### Goals

* A client can ask for binary content above a size it chooses to be left out, with a single request header that works on every interaction and operation answering with FHIR resources.
* All resources of a response are covered, see [Scope](#scope).
* The client can tell which content was left out and how large it is.
* A resource with left-out content can't be stored back by accident, also if it's nested in another resource, like an entry of a stored `Bundle`.
* The bodies of responses to clients that don't send the preference stay byte-for-byte the same and cost nothing extra to produce.

### Non-Goals

* No limit on the size of other elements, like long strings or a narrative. Only `base64Binary` values are left out.
* No limit on the size of a whole response. The size applies to each value on its own.
* No savings in Blaze itself. Resources are read from the resource store and parsed in full as today. What gets smaller is the serialized response, its transfer and the memory the client needs. Storing binary content separately from resources would be a much larger design of its own.
* No change to the raw content of a `Binary` read with a non-FHIR `Accept` header. That is the way to download the content of a `Binary`.
* No memory-safe way to get the content of a single attachment. See [Drawbacks](#drawbacks) and [Future Work](#future-work).
* No change to request bodies. Content sent by a client is stored in full.
* No `Vary: Accept`. Blaze sends no `Vary` today, although `Accept` changes responses as well. That's a gap of its own.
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
Vary: Prefer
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
```

The body holds all 12486347 bytes.

### Small Content

A `Binary` with the 12 bytes `Hello Blaze\n` is returned as stored, because its content isn't larger than the size. The preference was still applied:

```http
HTTP/1.1 200 OK
Preference-Applied: blaze.max-binary-size=1024
Vary: Prefer
```

```json
{
  "resourceType": "Binary",
  "id": "1",
  "meta": {"versionId": "2", "lastUpdated": "2026-12-01T10:00:00Z"},
  "contentType": "text/plain",
  "data": "SGVsbG8gQmxhemUK"
}
```

### Attachments in a Search

A search for `DocumentReference` resources including their patients. Only the large attachment is left out, the small one stays. The `DocumentReference` containing the left-out value is tagged, and so is the `Bundle` containing it. The `Patient` isn't:

```http
GET /fhir/DocumentReference?_include=DocumentReference:subject
Prefer: blaze.max-binary-size=1024
```

```json
{
  "resourceType": "Bundle",
  "meta": {"tag": [{"system": "http://terminology.hl7.org/CodeSystem/v3-ObservationValue", "code": "SUBSETTED"}]},
  "type": "searchset",
  "entry": [{
    "resource": {
      "resourceType": "DocumentReference",
      "id": "0",
      "meta": {"tag": [{"system": "http://terminology.hl7.org/CodeSystem/v3-ObservationValue", "code": "SUBSETTED"}]},
      "content": [{
        "attachment": {
          "contentType": "application/pdf",
          "_data": {"extension": [{"url": "https://blaze-server.org/fhir/StructureDefinition/omitted-binary-size", "valueUnsignedInt": 3145728}]}
        }
      }, {
        "attachment": {"contentType": "text/plain", "data": "SGVsbG8gQmxhemUK"}
      }]
    }
  }, {
    "resource": {"resourceType": "Patient", "id": "0"}
  }]
}
```

The same holds for the result of `$graph`, the system history and all other responses listed under [Scope](#scope).

### A Stored Bundle

A stored document `Bundle` with a large attachment in one of its entries, read with the preference, is tagged at the top as well. Updating it with that representation is rejected, as for any resource tagged `SUBSETTED`:

```http
PUT /fhir/Bundle/0
Content-Type: application/fhir+json

{"resourceType": "Bundle", "id": "0", "meta": {"tag": [{"system": "http://terminology.hl7.org/CodeSystem/v3-ObservationValue", "code": "SUBSETTED"}]}, "type": "document", ...}
```

```http
HTTP/1.1 400 Bad Request
```

### Without or With an Invalid Preference

Without the preference, or with a value that isn't a non-negative integer like `blaze.max-binary-size=large`, the body is the same as today, with all content and without `Preference-Applied`. The response carries `Vary: Prefer` as every FHIR response does. An invalid value is ignored also with `Prefer: handling=strict`.

## Design

### Preference

```
Prefer: blaze.max-binary-size=<bytes>
```

The value is a non-negative integer. A `base64Binary` value is left out if the size of its content is larger than the value, so `0` leaves out all non-empty content. Any other value makes the preference invalid, and an invalid preference is ignored, also with `handling=strict`. The preference can be combined with other preferences in the same header, like `return=representation` or `respond-async`.

The size counts the bytes of the content, not of its base64 encoding, like `Attachment.size` does. It's computed from the base64 string without decoding it: three quarters of its length, minus the number of trailing `=`. That's exact for well-formed base64, which is all Blaze accepts in new JSON and XML content. Values stored before, or read from CBOR, which doesn't check the encoding, may not be well-formed. For them, the computed size is an estimate, which is used both for the decision and for the extension.

### Elements

All values of the type `base64Binary`, wherever they occur in a resource. In FHIR R4 these are, among others, `Binary.data`, `Attachment.data` and `Signature.data`. Attachments occur in many resources, like `DocumentReference`, `DiagnosticReport`, `Media`, `Library` and `Communication`, and in extensions as `valueAttachment`. Selecting values by type rather than by a list of elements means no list has to be maintained.

### Marking

A left-out value is replaced by a `base64Binary` without a value, carrying the extension `https://blaze-server.org/fhir/StructureDefinition/omitted-binary-size` with a `valueUnsignedInt` of the size of the content in bytes. FHIR allows a primitive with extensions but without a value. Extensions the value already had are kept.

Every resource containing a left-out value, at any depth, gets the `SUBSETTED` meta tag: the resource holding the value, and every resource enclosing it, like a resource with a contained resource, a `Bundle` with an entry or a `Parameters` with a resource. Response `Bundle`s of searches and histories are tagged as well, unlike with `_summary`, because there's no way to tell them from stored `Bundle`s that a client could store back. Blaze rejects updates of resources tagged `SUBSETTED` and such entries of batches and transactions, so a client can't store a resource without its content by accident, including a stored `Bundle` whose content was left out in one of its entries. Creates don't check the tag today, see [Drawbacks](#drawbacks).

The stored elements `Attachment.size` and `Attachment.hash` stay as they are, also if they are missing. They are data of the author of the resource: FHIR doesn't require a server to fill them in, and Blaze stores them as sent, without computing or checking them. Keeping the size in the extension separates what Blaze generates from what is stored, so a client still sees the stored resource, minus the left-out values. `Binary` has no such elements anyway. The hash isn't computed either, because that would require decoding the content and hashing it on every response, and it serves to verify fetched content rather than to decide whether to fetch it.

### Response Headers

If the preference is valid, a response with a FHIR body carries `Preference-Applied: blaze.max-binary-size=<value>`, whether or not any content was left out. It tells the client that Blaze honoured the preference, so it can rely on getting no content above the size. Whether content was actually left out is shown in the resources by the `SUBSETTED` tag and the extension. `Preference-Applied` lists only this preference. Blaze doesn't report other preferences, like `return` or `handling`, today, and this design doesn't change that.

Error responses, whose body is an `OperationOutcome` without binary content, don't carry `Preference-Applied`. Neither does the `202 Accepted` of an asynchronous request, which has no FHIR body. The response fetching its result carries it, according to the preference of that request.

Every response with a FHIR body carries `Vary: Prefer`, also if the request didn't send the preference, as RFC 7240 requires for responses that depend on a preference. Otherwise a cache could serve a response with left-out content to a client that didn't ask for it, or the other way around. The raw content of a `Binary` doesn't carry it, because the preference never changes it.

### Scope

The preference applies to every response with a FHIR body:

| Response                                           | Covered                                                               |
|----------------------------------------------------|-----------------------------------------------------------------------|
| read, vread                                        | the resource                                                          |
| search-type, search-system, search-compartment     | the matches and the resources added by `_include` and `_revinclude`   |
| history-instance, history-type, history-system     | all versions                                                          |
| create, update with `return=representation`        | the returned resource                                                 |
| batch, transaction                                 | the resources in the response entries                                 |
| operations, like `$graph` and `$everything`        | the returned resource, `Bundle` or the resources in a `Parameters`    |
| asynchronous requests                              | the result, according to the preference of the request fetching it    |
| admin API                                          | the returned resources, like jobs                                     |
| raw content of a `Binary` (non-FHIR `Accept`)      | not covered                                                           |

Within a resource, all `base64Binary` values are covered, including those in contained resources and in extensions.

### Interaction with `_summary` and `_elements`

The preference applies to the response after `_summary` and `_elements`, so it always has the last word. Content the parameters leave out stays out. Content they keep is left out if it's larger than the size. For example, `_elements=content` on a `DocumentReference` keeps the attachments, but their large content is left out. `_summary=true` already leaves out `Binary.data`, so the preference only adds something there for attachments that are summary elements of other resources.

### Paging

The preference isn't part of any URL. Self links, paging links and page tokens stay unchanged, and a client sends the preference with every page it requests. A page requested without it contains all content.

### Getting the Content

The content of a `Binary` is downloaded with a non-FHIR `Accept` header, which the preference doesn't affect. The content of an attachment is only available by reading its resource again without the preference, which returns all attachments of the resource as base64 in a FHIR body, see [Drawbacks](#drawbacks).

### Where Content is Left Out

Responses are encoded in three places, which all end in the encoding of a FHIR body as JSON or XML:

* The general encoding of FHIR responses, used by most interactions and operations.
* The read and vread of `Binary`, which either encode a FHIR body or, for a non-FHIR `Accept` header, return the raw content, decoded from `Binary.data`.
* The admin API, which encodes its responses itself.

The content is left out in the branches encoding a FHIR body, after the format was decided, so that every response with a FHIR body is covered and the raw content never is. Leaving it out before the decision would make the raw download of a `Binary` empty, because the raw content is decoded from the very value that is left out. If the request carries no valid preference, the body is encoded as today, so other responses cost nothing extra.

The transformation walks the body: a resource, a `Bundle` with its entries, or a `Parameters` with its parameters, and in each resource all elements, including contained resources. FHIR values in Blaze are generic maps, so the walk is generic and doesn't depend on resource types. It visits each element once, as serialization does, so its cost grows with the size of the response.

### Documentation

The preference gets its own page `docs/api/prefer.md`, describing all preferences Blaze supports, because they apply to many interactions. The pages of the interactions and operations in the [Scope](#scope) link to it, with a since badge of the milestone v1.15.0 of #4838: `docs/api/interaction/read.md`, `vread.md`, `search-type.md`, `search-system.md`, `history-instance.md`, `history-type.md`, `history-system.md`, `create.md`, `update.md`, `batch.md`, `transaction.md` and `docs/api/operation/graph.md`, `patient-everything.md`. The extension is defined in the Blaze implementation guide (`modules/ig`).

## Drawbacks

* There's no memory-safe way to get the content of a single attachment. Reading its resource again without the preference returns all attachments of the resource as base64 in a FHIR body, which is the case the preference avoids. A client like the frontend, which offers inline content as `data:` links, can only show the size of a left-out attachment. A `Binary` doesn't have this problem, because its raw content can be downloaded.
* The size limits each value, not the response. A search returning 50 resources with an attachment just below the size still returns 50 times that much content.
* Blaze still reads and parses the full content and holds it in memory while building the response. The preference protects the client, not Blaze.
* Every response with the preference is walked once more before it's serialized.
* Response `Bundle`s of searches and histories are tagged `SUBSETTED` if one of their entries contains a left-out value, unlike with `_summary`, where only the entries are tagged. Clients deciding by the tag of a search `Bundle` see it as incomplete.
* Creates don't check the `SUBSETTED` tag today, only updates and entries of batches and transactions. A client posting a resource with left-out content as new resource stores it without that content. That gap exists for `_summary` already.
* `Vary: Prefer` makes caches keep a response per distinct `Prefer` header, also for preferences that don't change the response, like `handling=strict`.
* Clients have to know the extension to tell the size of left-out content. Clients that don't know it still see the `SUBSETTED` tag.

## Alternatives

### How the Client Asks

1. **A preference of the `Prefer` header (RFC 7240). Chosen.** Preferences are optional by definition: a server that doesn't know one ignores it, which is the behaviour wanted here. The header isn't part of the URL, so links and page tokens stay as they are.
2. **A query parameter, like `_summary`.** It would be part of the URL and therefore of the links Blaze builds, and other servers reject unknown parameters under strict handling.
3. **A custom header.** Works like a preference, but outside the mechanism HTTP defines for this.
4. **A server setting**, like the maximum auto-inflate size of Smile CDR. It applies to all clients alike, so the frontend and API clients, which want complete resources, couldn't share a server.

### Where Content is Left Out

1. **When the response is encoded as FHIR. Chosen.** One rule in the encoding of FHIR bodies covers all interactions and operations, including future ones.
2. **When resources are read.** A new content variant next to the complete and the summary one, which skips large values while parsing the CBOR from the resource store, like the summary variant skips non-summary elements. It would save parsing and memory in Blaze as well. But every place reading resources for a response, more than a dozen across interactions and operations, would have to pass the variant on, and the resource cache, keyed by type, hash and variant, would hold one entry per size a client chooses.
3. **In each interaction.** Like `_summary` today. The most work, and easy to miss in new operations, as `$graph` shows, which supports no `_summary`.
4. **Inside the serializers.** Leaving values out while writing JSON or XML would save the extra walk. But the `meta` of a resource is written before its content, so whether to tag it isn't known yet when it's written, and JSON and XML have separate writers, so the rule would have to be implemented twice.

### Size

1. **A size per value, chosen by the client. Chosen.** Small content, like the CQL in `Library.content` or a small image, stays, so clients like the frontend can still show it. Whether a value is left out depends only on the value, so it's predictable.
2. **Leaving out all content.** A fixed preference without a value, like `omit-attachment-data`, would fit a content variant when reading (Alternative 2 under [Where](#where-content-is-left-out-1)), but also leaves out small content. A size of `0` covers this case.
3. **A total size per response**, like the maximum auto-inflate size of Smile CDR. It would bound the response, but whether a value is left out would depend on the values before it, so the same resource could come with or without its content depending on the search it's found by and its position on the page.

### Elements

1. **All `base64Binary` values. Chosen.** This covers `Binary.data` in mixed results like the one of `$graph`, which started this design, and needs no list of elements.
2. **Only `Attachment.data`.** Leaves `Binary.data` in mixed results uncovered.

### Marking

1. **`SUBSETTED` tag plus an extension with the size. Chosen.** The extension works the same for every `base64Binary` value, so a client doesn't need to know the types containing one.
2. **`SUBSETTED` tag only.** The client could see that something is missing, but not what and how much.
3. **Setting `Attachment.size` if it's missing.** `Binary` has no such element, so the extension would be needed anyway. It would mix stored and generated values: a client couldn't tell whether a `size` was stored or computed, and a wrong stored `size` would contradict the computed one.
4. **The standard extension `data-absent-reason`.** It states why a value is missing in the data, not that it's left out of this representation, so a client couldn't tell stored absence from left-out content. None of its codes fits, and it carries no size.

### Tagging

1. **Every resource containing a left-out value, at any depth. Chosen.** The guard against storing subsetted resources checks the tag of the top-level resource only, so a stored `Bundle` or a resource with a contained resource has to be tagged itself.
2. **Only the resource holding the value**, as `_summary` tags the entries of a search. A stored `Bundle` with left-out content in an entry could be stored back without that content.

### Invalid Values

1. **Ignored, also with `handling=strict`. Chosen.** RFC 7240 lets a server ignore any preference, Blaze already ignores invalid values of `return`, and the missing `Preference-Applied` tells the client that the preference wasn't applied. `handling=strict` is the FHIR idiom for search parameters, and clients may not expect it to apply to preferences.
2. **Rejected with 400 under `handling=strict`**, as Blaze does for unsupported `_summary` values.

### `Preference-Applied`

1. **Whenever the preference is valid. Chosen.** The client learns that Blaze supports the preference, which it can't learn from a response without large content otherwise. Whether something was left out is shown in the resources.
2. **Only if something was left out**, as Fedora and OData do. The client couldn't tell an unsupported preference from a response without large content.

### Name

`blaze.max-binary-size`, prefixed like the OData preferences are prefixed with `odata.`, because it's specific to Blaze. Not `omit-values`, which OData registered with another meaning, and not a new value of `return`, which FHIR defines.

## Prior Art

* **RFC 7240** (Prefer Header for HTTP): a server ignores preferences it doesn't support (Section 2), can confirm applied preferences with `Preference-Applied` (Section 3), and has to list `Prefer` in `Vary` if the response depends on a preference, regardless of whether the client sent it (Section 2). Preferences are registered with IANA under Specification Required (Section 5). The registry has no preference limiting sizes; `odata.maxpagesize` limits the number of items.
* **OData 4.01** `omit-values`: a service leaving out values must say so with `Preference-Applied`.
* **W3C LDP 1.0 Section 7.2 and the Fedora API**: `Prefer: return=representation; include=…; omit=…` select parts of a representation, confirmed with `Preference-Applied`.
* **DICOMweb (PS3.18 Section 10.4.3.3.2 and F.2.6)**: large values in metadata are replaced by a `BulkDataURI` above a size threshold, from which the client fetches them.
* **Smile CDR and HAPI FHIR** ([Binary Data](https://smilecdr.com/docs/fhir_repository/binary_data.html)), the closest analog:
  * The *maximum auto-inflate size* leaves binary content out of reads and searches by size, but as a server setting, as a total budget per response, only for content stored externally, and with a link to the content instead.
  * `$binary-access-read?path=<FHIRPath>` returns the raw content of any `base64Binary` element, like `GET /DocumentReference/[id]/$binary-access-read?path=DocumentReference.content.attachment` or `path=Binary.data`. It's the model for the operation under [Future Work](#future-work). `$binary-access-write` writes content and is out of scope, see [Non-Goals](#non-goals).
  * Raw `Media` content is served for an `Accept` header matching its content type or `_output=data`, the same idea as the raw read of a `Binary` in Blaze.
  * Externalized storage (database blob, filesystem, S3) moves content out of resources, the separate storage left to a design of its own under [Non-Goals](#non-goals).
  * HAPI FHIR marks externalized content as a `_data` without a value, carrying the extension `http://hapifhir.io/fhir/StructureDefinition/externalized-binary-id`, the same shape as the marking of this design.
* **FHIR**: `_summary` and `_elements` (search.html#summary, #elements) subset by element and require the `SUBSETTED` tag. `Attachment.size` is the number of bytes before base64 encoding, and "allows applications to determine whether they should fetch the content automatically in advance, or refuse to fetch it at all"; it's called redundant if the content is inline, but useful if it's referenced by `url`. `Attachment.hash` is the SHA-1 of the bytes, meant to detect technical failures, not as a signature (datatypes.html#Attachment). Both are optional, and FHIR doesn't require a server to fill them in. `Binary` has neither and can be read as raw content (binary.html).

## Open Questions

* **The size the frontend sends.** It's a frontend setting, decided when the frontend starts using the preference, which is a separate change.

## Future Work

* An operation returning the raw content of a single `base64Binary` element, modelled on `$binary-access-read?path=<FHIRPath>` of HAPI FHIR, reusing its name and parameter, so that a client can fetch the content of an attachment without reading all attachments of its resource.
* Checking the `SUBSETTED` tag on create as well, like on update.
* `Vary: Accept` on all responses whose content depends on the `Accept` header.
* Leaving content out when reading resources (Alternative 2 under [Where](#where-content-is-left-out-1)), for a fixed size, to save parsing and memory in Blaze as well.
* Computing or checking `Attachment.size` and `Attachment.hash` on create and update, so that stored values always match the content. That changes stored data and the behaviour of writes, so it's a decision of its own.
* Registering the preference with IANA.
* The frontend sending the preference with every backend request, which lets it show `Binary` resources and attachments completely, except for large content.

## Verification

* The examples under [Usage](#usage) as integration tests against a running Blaze, including `$graph`, the system history, a search with `_include` and updating a stored `Bundle` read with the preference.
* The raw read of a `Binary` with the preference returns the complete content, in a test of the raw read of `Binary` and in the integration tests.
* Unit tests of the encoding of FHIR bodies showing that bodies of responses without the preference are unchanged.
