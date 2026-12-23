# Conditional Reads of Histories

- Start Date: 2026-12-22
- Status: Accepted
- Issues: #4975

## Summary

The history reads and the delete history interaction return an `ETag` header that identifies the last change of the history. A client that sends it back in the `If-None-Match` header of a history read gets a `304 Not Modified` if the history hasn't changed since then. The existing indices already contain the last change, so their format stays the same. Because the pages of a history contain links that expire, the `ETag` also changes every two hours.

## Motivation

A client that keeps a copy of a history, like one following the changes of a resource, a type or the whole system, has to load the history again to find out whether it's still up to date. The history reads return neither an `ETag` nor a `Last-Modified` header.

The version of the newest entry doesn't help either. It stays the same if the history is deleted, because the current version remains. The [delete history](../docs/api/interaction/delete-history.md) interaction itself returns nothing that would allow to tell the history before and after it apart. The Jepsen tests need exactly that to check whether deleting a history is linearizable (#4124).

### Goals

* The `ETag` of a history changes whenever the history changes, also if versions are deleted. Apart from that, it only changes if the paging links have to be renewed.
* A client can find out whether a history has changed without loading its versions again.
* The delete history interaction returns the `ETag` of the remaining history.
* No change of the index format and no additional index entries to read.

### Non-Goals

* No `ETag` header for the [delete history version](../docs/api/interaction/delete-history-version.md) interaction. The deleted version no longer exists, so there is nothing the header could describe.
* No support of the `If-Modified-Since` header. Its resolution is only one second, so it could miss a change. The conditional read of a single resource stays unsupported as well.

## Design

### ETag of Histories

The history of a resource is a resource in the sense of HTTP, with a URL of its own. Deleting it with the [delete history](../docs/api/interaction/delete-history.md) interaction doesn't remove it, but reduces it to the current version of the resource. In the response to a request that changes a resource, [HTTP](https://www.rfc-editor.org/rfc/rfc9110.html#section-8.8) defines the `ETag` as the validator of the new representation. So the `ETag` returned here is the validator of the reduced history, not that of the FHIR resource. FHIR defines no `ETag` for this interaction, but HTTP allows it.

The validator of a history is the `t` of its *last change*, the last transaction that added a version to it or removed one from it. Between two changes, the history stays the same, so the `t` identifies its state.

The delete history interaction and the reads of the history of an [instance](../docs/api/interaction/history-instance.md), a [type](../docs/api/interaction/history-type.md) and the whole [system](../docs/api/interaction/history-system.md) return that `t` as the first part of the `ETag` header and the time of its transaction in the `Last-Modified` header. The second part is described in [Paging Links](#paging-links):

```
HTTP/1.1 204 No Content
Last-Modified: Tue, 22 Dec 2026 09:03:22 GMT
ETag: W/"23-7"
```

* If there are no old versions to delete, the delete history interaction doesn't change the history. So its `ETag` contains the `t` of the earlier last change instead of that of its own transaction.
* If there is no history, because the resource doesn't exist or no resource of the type was ever created, both headers are missing.
* All pages of a history are read from the database value of the first page, so their `ETag`s all contain the same `t`.

The `ETag` of a history must not be used in the `If-Match` header of an update of the FHIR resource, because it belongs to another URL. It isn't a version, so such an update always fails with a `412 Precondition Failed`. The page of the delete history interaction in the API documentation warns about that.

The function `delete-history` of our FHIR client returns the `ETag` instead of nothing.

FHIR requires the `ETag` of a single resource to be its version id, but doesn't define an `ETag` for histories. So its content can be chosen freely.

For clients, the `ETag` is opaque. The API documentation says so and shows no real value, because we could never change the format if clients interpreted it. Only our own Jepsen tests (#4124) may do that, because we can change them together with the format.

### Paging Links

A page with a next link becomes useless some time after it was created, even if the history doesn't change. The [links expire](../docs/api.md#paging-sessions) after three to five hours, because the key they were encrypted with is removed. If the `ETag` only contained the `t`, a cache would be told again and again that its copy is still up to date, although the next link in it no longer works.

So the second part of the `ETag` is the ID of the key Blaze currently uses to encrypt paging links. In `W/"23-7"`, the last change is 23 and the key ID is 7.

* As long as the key is the current one, links encrypted with it work for at least three more hours. So after a `304`, the next link in the copy of the client is as good as a new one.
* Blaze changes the current key every two hours. The next conditional read then returns the complete page with new links and a new `ETag`.
* All nodes share the keys, so they return the same `ETag`, apart from the short time in which a new key is distributed.
* All histories have the key ID in their `ETag`, not only pages with a next link. So the `ETag` of the delete history interaction is the same as the one of a history read after it, regardless of the page size.
* The key ID isn't sensitive. It's a sequential number that is independent of the key itself and that each paging link already contains unencrypted.

The page ID cipher provides the key ID by the new function `primary-key-id`.

### Finding the Last Change

The existing indices already contain the last change. Their format stays the same:

* **Instance:** the greater one of the `t` of the newest version and the greatest `purged-at` of the entries of the resource in the `ResourceAsOf` index. Values of `purged-at` after the `t` of the database are ignored, because these versions aren't deleted yet from the point of view of that database. Counting the versions for `Bundle.total` already reads all these entries, including the deleted ones, so one pass returns both.
* **Type and system:** the `t` in the key of the newest entry of the `TypeStats` or `SystemStats` index at the `t` of the database. Every transaction that adds or deletes versions writes such an entry. It's the entry that is also read for `Bundle.total`, found with one additional seek.

With the `_since` parameter, the last change of an instance is taken from the entries after that instant only, because deleting an older version doesn't change the result. If there are no such entries, there is no last change, so both headers are missing and the empty page is always returned completely.

For a type or the system with `_since`, it's the greater one of two values: the last change of the complete history and the `t` of the last transaction at or before the instant, after which the result starts. That can be later than the last change of the result, but never earlier. The second value is needed if the clock of the server is set back. A new transaction can then get a time before the instant, although older transactions have a later one. Because the result starts after that new transaction, the older versions are no longer part of it. The last change of the complete history doesn't show that, if the new transaction changed something else.

Entries with a `purged-at` are never removed from the indices today. If they are removed one day, the entry with the greatest `purged-at` of each resource has to be kept. Otherwise the `ETag` would go back to the version of the newest entry, which was also the `ETag` before the deletion. A client having the complete history in its cache would then be told that it's still up to date. The documentation of the `ResourceAsOf` index states this rule.

### Conditional History Reads

If the `If-None-Match` header of a history read contains the current `ETag`, Blaze returns a `304 Not Modified` without a body, but with both headers:

```
GET [base]/Patient/0/_history
If-None-Match: W/"23-7"

HTTP/1.1 304 Not Modified
Last-Modified: Tue, 22 Dec 2026 09:03:22 GMT
ETag: W/"23-7"
```

* No versions are loaded, encoded and sent. For the history of an instance, its index entries are still read to find the last change. For a type or the system, one entry is enough.
* Pages with a next link are treated like all others, because their `ETag` changes before the link expires.
* Successful responses and the `304` carry `Cache-Control: no-cache`. A `Last-Modified` header without it allows a cache to use a response for some time without asking Blaze. With it, the cache may keep the response, but has to ask each time, which the `304` makes cheap.
* The responses already carry the right `Vary` header, so a cache keeps JSON and XML apart, as well as responses to different preferences.
* It also works for the history reads of an instance and a type in batches and transactions by `Bundle.entry.request.ifNoneMatch`. The history of the system isn't supported there.
* The function parsing the `If-None-Match` header moves from the module `rest-api`, where the capabilities interaction uses it, to `rest-util`.

### Documentation

The pages of the delete history interaction and the three history reads describe the headers, and the latter ones also the conditional read. The pages of the batch and transaction interactions name it as well. The section "Conditional Read" of the [read](../docs/api/interaction/read.md) interaction still applies to the read of a single resource, so `CapabilityStatement.rest.resource.conditionalRead` stays `not-supported`.

## Drawbacks

* The `ETag` depends on the entries of deleted versions. So these entries can't all be removed from the indices one day.
* The `ETag` also changes every two hours if the history doesn't change, which leads to a complete response each time. That's also the case for histories without a next link, which wouldn't need it.
* For an instance, the `304` doesn't save the reading of the index entries. With many versions, that takes some time.
* If the database is restored from a backup, the same `t` is assigned again to other transactions. An `ETag` from before the restore can then match a different history, so that a client is told that its old copy is still up to date. The same applies to in-memory storage after a restart. The `ETag` of a single resource has the same problem.
* The `ETag` stays the same if Blaze is restarted with a new version or a different `BASE_URL`. Until the next key change, a `304` can then confirm an old copy, whose URLs still contain the old base URL or which the new version would render differently.

## Alternatives

1. **The `t` of the last change together with the ID of the paging key (chosen).** The `t` changes exactly if the history changes and is already in the indices. The key ID keeps the paging links usable.
2. **The `t` of the database.** It's easier to get, but it changes with every transaction. So clients would hardly ever get a `304`.
3. **The newest version together with the number of versions.** This also changes exactly if the history of an instance changes, and it doesn't depend on the entries of deleted versions. However, it isn't a `t`, so it doesn't tell when a history was deleted.
4. **An additional index with the last change of each resource.** The entries of deleted versions could then be removed without restriction. However, it would need more space, a migration and additional work for each write.

Alternatives to the key ID:

1. **Only the `t`, and always returning pages with a next link completely.** Nearly all histories of types and the system have several pages. So they would hardly ever lead to a `304`.
2. **Only the `t`, and accepting expired links.** On a server without writes, a cache would return a page with a broken next link until the history changes.
3. **The key ID only for pages with a next link.** Histories without one would keep their `ETag` for longer. However, there would be two formats, and the `ETag` of the delete history interaction couldn't be compared with that of a page with a next link.

Further decisions:

* **A deletion that removes nothing keeps the `ETag`.** If a resource has only one version, created at `t` = 5, deleting its history in transaction 9 changes nothing. So the `ETag` still contains 5. With 9, clients would load the same history again, and the `ETag` wouldn't match that of the next history read.
* **Responses carry `Cache-Control: no-cache`.** HTTP allows caches to guess from `Last-Modified` how long a response can be used without asking the server. A cache could then return a history without its newest versions. With `no-cache`, it can store the response, but has to ask Blaze before each use.

## Prior Art

* [RFC 9110](https://www.rfc-editor.org/rfc/rfc9110.html#section-8.8) defines validators, and in section 13 conditional requests. [RFC 9111](https://www.rfc-editor.org/rfc/rfc9111.html#section-4.2.2) allows caches to estimate how long a response with a `Last-Modified` header stays fresh.
* FHIR defines [conditional reads](https://hl7.org/fhir/http.html#cread) for the read interaction only, and an `ETag` for the delete interaction, but not for deleting a history.

## Future Work

* Conditional reads of a single resource.
* The Jepsen tests will use the `ETag` of the deletion under concurrent writes, reads and deletions (#4124).
* Conditional searches. FHIR doesn't define an `ETag` for them either, but their results can also depend on other types, on search parameters being re-indexed and on external terminology services. So the last change isn't enough for all of them.

## Verification

* The unit tests of the four interactions check the following cases:
  * The `ETag` of the history reads changes if a version is added, if the history is deleted and if a single version is deleted.
  * It doesn't change with transactions on other resources, or on other types in case of the type history.
  * It contains the same `t` on all pages, also if the history is deleted in between.
  * Deleting a history without old versions returns the previous `ETag`, and that of a resource that doesn't exist returns none.
  * A matching `If-None-Match` header leads to a `304`, also on a page with a next link.
  * After a change of the paging key, a page is returned completely with a new `ETag`.
* The unit tests of the database check the last change directly, also with `_since` and with a clock that is set back.
* The integration tests check the documented behaviour against a running server, by the scripts `conditional-history-read.sh`, `delete-history.sh`, `delete-history-version.sh` and `patient-purge.sh` in `.github/scripts`. They don't cover the change of the paging key, because it happens only every two hours.
