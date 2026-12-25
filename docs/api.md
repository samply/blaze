# FHIR API

Blaze exposes a [FHIR RESTful API][1] under the default context path of `/fhir`. The [CapabilityStatement][2] exposed under `/fhir/metadata` can be used to discover the capabilities of Blaze. Everything stated there can be considered to be implemented correctly. If you find any discrepancies, please open an [issue][3].

A public demo server is available at [https://r4.blaze-server.org/fhir/][9] to try out the API.

## Interactions

### Instance Level

* [Read](api/interaction/read.md)
* [Versioned Read](api/interaction/vread.md)
* [Update](api/interaction/update.md)
* [Delete](api/interaction/delete.md)
* [Delete History](api/interaction/delete-history.md) <Badge type="warning" text="Since 0.30.1"/> <Badge type="tip" text="Stable 1.14.0"/>
* [Delete History Version](api/interaction/delete-history-version.md) <Badge type="warning" text="Since 1.14.0"/>
* [History](api/interaction/history-instance.md)

### Type Level

* [Create](api/interaction/create.md)
* [Delete](api/interaction/delete-type.md)
* [Search](api/interaction/search-type.md)
* [History](api/interaction/history-type.md)

### System Level

* [Capabilities](api/interaction/capabilities.md)
* [Transaction](api/interaction/transaction.md)
* [Batch](api/interaction/batch.md)
* [Search](api/interaction/search-system.md)
* [History](api/interaction/history-system.md)

## Operations

The following Operations are implemented:

* [$compact](api/operation/compact.md) <Badge type="warning" text="Since 0.31"/>
* [$cql](api/operation/cql.md) <Badge type="warning" text="Since 1.5.0"/>
* [$disk-perf](api/operation/disk-perf.md) <Badge type="warning" text="Since 1.11"/>
* [$graphql](http://hl7.org/fhir/resource-operation-graphql.html)
* [$totals](api/operation/totals.md) <Badge type="warning" text="Since 0.24"/>
* [Resource $graph](api/operation/graph.md) <Badge type="warning" text="Since 1.14.0"/>
* [Measure $evaluate-measure](api/operation/measure-evaluate-measure.md)
* [Patient $everything](api/operation/patient-everything.md) <Badge type="warning" text="Since 0.22"/>
* [Patient $purge](api/operation/patient-purge.md) <Badge type="warning" text="Since 0.30.1"/> <Badge type="tip" text="Stable 1.14.0"/>
* [CodeSystem $lookup](api/operation/code-system-lookup.md) <Badge type="warning" text="Since 1.7.0"/>
* [CodeSystem $validate-code](api/operation/code-system-validate-code.md) <Badge type="warning" text="Since 0.32"/>
* [ValueSet $expand](api/operation/value-set-expand.md) <Badge type="warning" text="Since 0.32"/>
* [ValueSet $validate-code](api/operation/value-set-validate-code.md) <Badge type="warning" text="Since 0.32"/>

## Preferences

Clients can state preferences in the `Prefer` header, like `return=minimal` to get no body on create and update, `handling=strict` to get errors on unknown search parameters or `blaze.max-binary-size` to omit large binary content from responses <Badge type="warning" text="Since 1.15.0"/>. The `Preference-Applied` response header lists the preferences Blaze applied. See [Preferences](api/prefer.md).

## Asynchronous Requests

Some requests like $evaluate-measure or complex FHIR searches with `_summary=count` can take longer as a typical HTTP request response cycle should be open. Typical HTTP request timeouts from client and intermediates are 30 seconds. Requests that take longer than that would require special handling. In oder to overcome that synchronous request handling, FHIR specifies [Asynchronous Request Patterns](http://hl7.org/fhir/R5/async.html).

Blaze implements the [Asynchronous Interaction Request Pattern][8] from FHIR R5. Internally, Blaze records the request as an [AsyncInteractionRequestBundle](/fhir/en/StructureDefinition-AsyncInteractionRequestBundle.html){target="_self"}, tracks its processing with an [AsyncInteractionJob](/fhir/en/StructureDefinition-AsyncInteractionJob.html){target="_self"} and stores the result as an [AsyncInteractionResponseBundle](/fhir/en/StructureDefinition-AsyncInteractionResponseBundle.html){target="_self"}.

### Example FHIR Search Request

To initiate a sync request, the HTTP header `Prefer` has to set to `respond-async`:

```sh
curl -svH 'Prefer: respond-async' "http://localhost:8080/fhir/Observation?code=http://loinc.org|8310-5&_summary=count" 
```

The response will look like this:

```text
HTTP/1.1 202 Accepted
Content-Location: http://localhost:8080/fhir/__async-status/DD7MLX6H7OGJN7SD
Preference-Applied: respond-async
```

The status code 202 indicates that the request was accepted and will continue to be processed in the background. The `Content-Location` header contains an opaque URL to a status endpoint.

> [!NOTE]
> Please be aware that Blaze will respond synchronously if the response is available in time or the async handling isn't implemented yet. Clients always have to be able to handle synchronous responses as well.  

Polling that status endpoint:

```sh
curl -svH 'Accept: application/fhir+json' "http://localhost:8080/fhir/__async-status/DD7MLX6H7OGJN7SD" 
```

will either result in a intermediate result like this:

```text
HTTP/1.1 202 Accepted
X-Progress: in-progress
```

The `X-Progress` header is one of `ready`, `in-progress` or `on-hold` <Badge type="warning" text="Since 1.14.0"/>. A request is `on-hold` if its processing was paused or Blaze was shut down while processing it.

or in the final response:

```text
HTTP/1.1 200 OK
Content-Type: application/fhir+json;charset=utf-8
Content-Length: 412
```

The response itself will be a Bundle of type `batch-response`:

```json
{
  "resourceType": "Bundle",
  "type": "batch-response",
  "entry": [
    {
      "response": {
        "status": "200"
      },
      "resource": {
        "resourceType": "Bundle",
        "id": "DD7MLX6JZHGD5YSA",
        "type": "searchset",
        "total": 1689,
        "link": [
          {
            "relation": "self",
            "url": "http://localhost:8080/fhir/Observation?code=http%3A%2F%2Floinc.org%7C8310-5&_summary=count&_count=50"
          }
        ]
      }
    }
  ]
}
```

### Cancelling an Async Request

Async requests can be cancelled before they are completed:

```sh
curl -svXDELETE "http://localhost:8080/fhir/__async-status/DD7MLX6H7OGJN7SD"
```

## Paging Sessions

Interactions and operations that return a large list of resources support paging via Bundle resources. The various Bundle resources are interlinked via the next link. Type-level searches additionally provide a previous link for backwards navigation. The process of retrieving a part of or all Bundle resources (pages) of a large response forms a paging session. Paging sessions have the following properties: 

### Stable

Paging sessions operate on a stable database snapshot. Next and previous links point to custom paging session endpoints. Those links expire in order to constrain the usage of a paging session (see Expire). That also means that clients which have access to a paging session, will be able to access resources that were deleted or changed after the session started, for as long as their paging links stay valid.

### Expire

Paging links expire because the encryption key they were encrypted with is rotated out of the key set (see Encrypted). A paging link stays usable for at least three hours and is guaranteed to be unusable five hours after it was handed out.

Every page response carries freshly encrypted links, so a session that is paged continuously renews itself. Only links that are left unused expire.

For searches issued via POST and for searches whose query params are too long for a URL, the query params are additionally kept in the page store. Its entries expire after the duration given by [`PAGE_STORE_EXPIRE`](deployment/environment-variables.md#page-store-expire) (five hours by default) without being accessed, and every page request of the session refreshes them. That default matches the maximum lifetime of a paging link, so the query params of every link that is still usable are found in the page store. In the distributed storage variant, the page store is backed by Cassandra, where entries don't expire at all.

### Fast

Paging sessions don't require initial setup time and show constant costs per page in most cases. In fact paging sessions don't require book keeping at server side at all. Their state is solely communicated via link URLs. For search requests with more than one parameter, page costs can vary because of internal query handling.

### Encrypted

The variable part of paging URLs is encrypted to ensure confidentiality and integrity of the paging parameters. Confidentiality is important in case some of the original query parameters contain sensitive information. To mitigate the risk of exposing this data, FHIR searches are often executed via POST requests, which helps prevent sensitive information from being logged in URLs. Consequently, it is essential that paging URLs do not reveal any confidential data. Integrity is important, because it should not be possible to manipulate the paging URL in order to access a different paging session.

Paging links are completely opaque and have to be followed as is. Clients must not construct or modify them. The state of a paging session is only accepted from a paging link handed out by Blaze. It can't be supplied via query or form params, so a request that tries to do so returns the first page instead of continuing a paging session.

#### Encryption Key Management

<dl>
  <dt>Key Rotation</dt>
  <dd>Encryption keys are rotated every hour. At most three keys are stored at any time. A new key is first added as a non-primary key, becomes the primary key used for encryption on the next rotation and is only removed three rotations after it stopped being primary. That way a paging link stays decryptable for at least three and at most five hours after it was created.</dd>
  <dt>Storage</dt>
  <dd>Currently, encryption keys are stored in plain text within the admin database. While these keys are not accessible via an API, they are also not encrypted with an external key encryption method.</dd>
  <dt>Future Improvements</dt>
  <dd>Implementing external key encryption is feasible but would require additional infrastructure. If you believe that key encryption is necessary, please open an issue for further discussion.</dd>
</dl>

### Backwards Navigation

Type-level and system-level search results additionally contain a previous link, allowing clients to page backwards through a result set. Because paging sessions keep no server-side state (see Fast), the previous link encodes the chain of preceding page positions. To keep paging URLs bounded in size, this chain is limited to the most recent 10 pages. When paging back further than that, the previous link is omitted, although the page isn't the first one (see First Link). Use the first link to jump to the start of the result set instead.

### First Link <Badge type="warning" text="Since 1.15.0"/>

Type-level and system-level search results carry a first link pointing to the start of the result set only on pages that have a predecessor. So the absence of the first link tells a client that it is at the start of the result set. Before version 1.15.0, the first page carried a first link pointing to itself.

### Self Link <Badge type="warning" text="Since 1.15.0"/>

Every search result page carries a self link describing the search that was performed. It is a GET search URL with the search parameters actually used, including `_count`, so that clients can review which parameters were applied. All pages of a search carry the same self link. It holds no paging state, so following it starts a new search on the current database and returns its first page. Use the first, previous and next links to navigate within a paging session.

Unlike the other paging links, the self link carries the search parameters in clear, also for searches issued via POST. Clients shall review the returned parameters in the self link to ensure proper processing of results.

### Link Header

The navigation links of a page are also returned in the `Link` header according to [RFC 8288][11]. This applies to the search (system, type and compartment) and history (system, type and instance) interactions and to the job history of the admin API. The self link is never included, because it carries the search parameters in clear, which can contain sensitive information, and response headers are commonly logged. A response whose only link is the self link, like a search with `_summary=count` or without matches, has no `Link` header. Before version 1.15.0, the self link was included.

Because the size of the header is limited to 2048 bytes, links are dropped from it if it would get larger. The previous link is dropped first, followed by the first link. The next link is kept as long as it fits; otherwise the `Link` header is omitted. The links in the Bundle resource are never dropped.

## Content Negotiation

Blaze returns FHIR resources as JSON or XML. The format is chosen as follows:

* The `_format` query parameter takes precedence over the `Accept` header. Supported values are `json`, `xml`, `application/fhir+json`, `application/fhir+xml`, `application/json`, `application/xml`, `text/json` and `text/xml`. For a `Binary` resource, Blaze reads the `_format` value like the `Accept` header and also accepts the short forms `json` and `xml`. FHIR media types return the resource, and every other media type returns its raw content, see [Binary Resources](api/interaction/read.md#binary-resources). <Badge type="warning" text="Since 1.15.0"/>
* Otherwise the first supported media type of the `Accept` header is used, after sorting its media types by descending q-value. Media types with the same q-value keep their order, except `*/*`, which comes last. Media types with a q-value of 0 are not acceptable and are ignored. `*/*` and `application/*` select `application/fhir+json` and `text/*` selects `text/json`.
* Without an `Accept` header, Blaze returns `application/fhir+json`.
* If the `Accept` header contains no supported media type, Blaze answers with `406 Not Acceptable`.

The `Accept` header is parsed according to [RFC 9110][10]: media types and parameter names are case-insensitive and quoted parameter values may contain commas and semicolons.

### Vary <Badge type="warning" text="Since 1.15.0"/>

If Blaze chooses the format of a response by the `Accept` header, the response carries the header `Vary: Accept`, according to [RFC 9110][12]. Thus a cache between client and Blaze stores a separate response for each `Accept` header. This also applies if the request has no `Accept` header, to responses without body, like a `304 Not Modified`, to a `406 Not Acceptable` and to the raw content of a `Binary` resource.

If the `_format` query parameter selects the format, the response doesn't depend on the `Accept` header. Then the response doesn't carry `Vary: Accept`.

Responses also vary by the `Prefer` header. See [Preferences](api/prefer.md#vary).

## Absolute URLs

Blaze has to generate absolute URLs of its own in links and Location headers. By default Blaze assumes to be accessible under `http://localhost:8080`. The [environment variable](deployment/environment-variables.md) `BASE_URL` can be used to change this.

Besides the static `BASE_URL` setting, Blaze also respects the reverse proxy headers X-Forwarded-Host, X-Forwarded-Proto and [Forwarded][4] to generate its base URL dynamically.

[1]: <https://hl7.org/fhir/R4/http.html>
[2]: <https://hl7.org/fhir/R4/capabilitystatement.html>
[3]: <https://github.com/samply/blaze/issues>
[4]: <https://datatracker.ietf.org/doc/html/rfc7239>
[5]: <https://hl7.org/fhir/http.html#capabilities>
[6]: <https://semver.org>
[7]: <https://en.wikipedia.org/wiki/Coordinated_Universal_Time>
[8]: <http://hl7.org/fhir/R5/async-bundle.html>
[9]: <https://r4.blaze-server.org/fhir/>
[10]: <https://www.rfc-editor.org/rfc/rfc9110#name-accept>
[11]: <https://www.rfc-editor.org/rfc/rfc8288>
[12]: <https://www.rfc-editor.org/rfc/rfc9110#name-vary>
