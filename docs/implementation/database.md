# Database Implementation

## Overview

The database architecture of Blaze is influenced by [Datomic][1] and [XTDB][2]. Both databases have a strong foundation in functional programming and [persistent data structures][3], leading to immutable databases.

## Immutable Database

The core concept behind Blaze's database is immutability. The entire database at a specific point in time is treated as a single, immutable value. The database evolves over time by transitioning from one immutable value to the next through transactions. Time is modeled explicitly, with each database value being assigned a logical timestamp `t` that increases monotonically.

```
+-------------+                   +-------------+
| Value (t=1) | -> Transaction -> | Value (t=2) |
+-------------+                   +-------------+
```

Instead of copying the entire database for each new version, Blaze uses structural sharing, a technique common in persistent data structures. This means that while each database value appears as a complete, independent snapshot from the outside, the underlying implementation is highly efficient.

> [!NOTE] 
> This contrasts with traditional relational databases, which were designed in an era of expensive storage and therefore use an update-in-place model.

A similar technique, [copy-on-write][4], is used in many areas of computing, including modern filesystems.

This immutable architecture has a significant advantage: reads do not require coordination. Because each database value can be referenced by its unique `t`, any number of queries can access the same immutable snapshot of the database over any period. When data is replicated across multiple nodes, queries can run in parallel, all accessing the same coherent database value.

For example, when paging through FHIR search results or history bundles, Blaze simply refers to the `t` of the first page to ensure that all subsequent pages are calculated against the same stable database value.

In practice, each FHIR RESTful API read request obtains the most recent database value and uses that for all queries necessary to fulfill the request.

### Scopes

A database value is valid only within a scope. The functions `with-db` and `with-sync-db` of `blaze.db.api` call a function with a database value and end its scope when the CompletableFuture returned by that function completes. The scope holds one snapshot of the key-value store from its start to its end. All reads of the database value, possibly from several threads at once, go to that snapshot, so a database value doesn't see transactions committed after its scope started. Results have to be realized before the scope ends, because reading from a database value after its scope has ended fails. A FHIR RESTful API request has one scope that ends after its response was built.

## Logical Data Model

Blaze uses a document-based data model, similar to document stores like [MongoDB][5] and XTDB. In this model, each version of a FHIR resource is a document.

This is different from a fact-based model like Datomic's, where each fact is a triple of `(entity, attribute, value)`. While the fact-based model allows for very granular changes, it requires reconstructing larger structures like resources from individual facts. In FHIR, where updates are always whole resources, a document model is a more natural fit.

Because Blaze stores all versions of a resource, not just the current one, resources cannot be indexed solely by their logical ID. Instead, Blaze uses content hashes to identify each unique resource version. In addition to the versioned document store, several indices are used to build the database values and enable efficient queries.

## Indices

There are two main categories of indices in Blaze:

*   **Transaction Indices**: These indices depend on a database value at a specific time `t` and are used to construct the database values themselves.
*   **Search Param Indices**: These indices are independent of `t` and point directly to resource versions by their content hash, enabling efficient searching.

### Transaction Indices

| Name              | Key Parts | Value                                     |
|-------------------|-----------|-------------------------------------------|
| ResourceAsOf      | type id t | content-hash, num-changes, op, purged-at? |
| TypeAsOf          | type t id | content-hash, num-changes, op, purged-at? |
| SystemAsOf        | t type id | content-hash, num-changes, op, purged-at? |
| PatientLastChange | pat-id t  | -                                         |
| TxSuccess         | t         | instant                                   |
| TxError           | t         | anomaly                                   |
| TByInstant        | instant   | t                                         |
| TypeStats         | type t    | total, num-changes                        |
| SystemStats       | t         | total, num-changes                        |

#### ResourceAsOf

The `ResourceAsOf` index is the primary index for looking up resources. It maps a resource's identifier (`type`, `id`) and a logical timestamp `t` to the `content-hash` of that resource version. It also stores the number of changes (`num-changes`) to the resource, the operation (`op`) that created this version, and an optional `purged-at` logical timestamp.

The key is encoded as a 4-byte type id (`tid`, a hash of the resource type name), the variable-length logical `id`, and the 8-byte `t`. The `t` is encoded in descending order so that, for a given `(tid, id)` prefix, scanning the index in ascending byte order yields the newest version first. The value packs the 32-byte content hash together with an 8-byte state long that encodes `num-changes` in the upper bits and the operation (`create`, `update`, `delete`) in the lower bits, optionally followed by an 8-byte `purged-at`.

This index is used to access the version of a resource at a particular point in time `t`. To find the most current version of a resource for a given `t`, the database seeks to `(tid, id, t)` and reads the first entry whose stored `t` is less than or equal to the database's `t` — which, due to the descending encoding, is the first key encountered at or after the seek position.

Index entries with a `purged-at` logical timestamp at or before the current `t` of a database are not considered part of that database.

The last change of the history of a resource is the greater one of the `t` of its newest version and the greatest `purged-at` at or before the `t` of the database. The `ETag` of the [instance history](../api/interaction/history-instance.md#conditional-read) is derived from it. If entries with a `purged-at` are ever physically removed from the index, the one with the greatest `purged-at` of each resource has to be kept. Otherwise the `ETag` would go back to its value before the deletion, and clients would be told that their copy of the complete history is still up to date.

##### Example

The following `ResourceAsOf` index:

| Key (type, id, t) | Value (content-hash, num-changes, op) |
|-------------------|---------------------------------------|
| Patient, 0, 4     | -, 3, delete                          |
| Patient, 0, 3     | b7e3e5f8, 2, update                   |
| Patient, 0, 1     | ba9c9b24, 1, create                   |
| Patient, 1, 2     | 6744ed32, 1, create                   |

provides the basis for the following database values:

| t   | type    | id  | content-hash |
|-----|---------|-----|--------------|
| 1   | Patient | 0   | ba9c9b24     |
| 2   | Patient | 0   | ba9c9b24     |
| 2   | Patient | 1   | 6744ed32     |
| 3   | Patient | 0   | b7e3e5f8     |
| 3   | Patient | 1   | 6744ed32     |
| 4   | Patient | 1   | 6744ed32     |

The database value with `t=1` contains one patient with `id=0` and content hash `ba9c9b24`, because the second patient was created later at `t=2`. The index access algorithm will not find an entry for the patient with `id=1` on a database value with `t=1` because there is no index key with `type=Patient`, `id=1` and `t<=1`. However, the database value with `t=2` will contain the patient with `id=1` and additionally contains the patient with `id=0` because there is a key with `type=Patient`, `id=0` and `t<=2`. Next, the database value with `t=3` still contains the same content hash for the patient with `id=1` and reflects the update on patient with `id=0` because the key `(Patient, 0, 3)` is now the one with the greatest `t<=3`, resulting in the content hash `b7e3e5f8`. Finally, the database value with `t=4` doesn't contain the patient with `id=0` anymore, because it was deleted. As can be seen in the index, deleting a resource is done by adding the information that it was deleted at some point in time.

In addition to direct resource lookups, the `ResourceAsOf` index is used for listing all versions of a particular resource, all resources of a particular type, and all resources in the database. Listings are done by scanning through the index and for the non-history case, skipping versions not appropriate for the logical timestamp `t` of the database value.

##### Resource Handle Cache

Resolving a resource handle by `type` and `id`, as `d/resource-handle` does and as every search does for each of its matches, needs a seek in the `ResourceAsOf` index. The resource handle cache (`modules/db/src/blaze/db/resource_handle_cache.clj`) replaces that seek with a hash map lookup. It maps `(tid, id)` to the resource handle of the **newest** version of that resource. The `t` isn't part of the key, so that entries stay valid over transactions. It's a [Caffeine](https://github.com/ben-manes/caffeine) cache bounded by memory, which evicts entries when it's full. It takes 10% of the JVM heap by default, set by [`DB_RESOURCE_HANDLE_CACHE_SIZE_RATIO`](../deployment/environment-variables.md#db-resource-handle-cache-size-ratio), where a ratio of 0 disables it. Together with the resource cache, it takes at most 0.8 of the JVM heap. Only the node of the main database has a resource handle cache, the node of the admin database has none.

The fundamental principle of the cache is that an entry always holds the newest version of its resource. An entry is never outdated: it's either current or absent. So an entry is right for every database value whose `t` isn't older than the `t` of the cached handle, because no newer version exists. A database value with an older `t` can't use the entry and has to seek in the index instead. An absent entry is always safe, because then the reader seeks in the index as it would without the cache. All the rules below exist to keep this principle: the indexer updates present entries before a new `t` becomes visible to readers, and a reader inserts a handle only if it's sure that no newer version was written in the meantime.

**Reading.** A reader with a database value at `t` uses an entry only if the `t` of the cached handle isn't newer than its own `t`. In that case the cached handle is the newest version overall and so also the right one for that database value. Otherwise, on a miss or with an entry newer than its own `t` (older database values, like the ones of paging requests or `as-of` database values), the reader seeks in the index as without the cache. The `since-t` of a database value is applied to the handle after the lookup. Lookups that find nothing aren't cached.

**Updating.** The update of the indexer only changes entries already present. It never inserts the new versions a transaction writes, so that imports don't flood the cache with handles no query asked for. The update covers every new version a transaction writes and every purged resource, whose entry it removes. Deleting the history of a resource, or a single historical version of it, doesn't touch its entry, because the cache only holds current versions. It runs as part of step 3 of [applying a transaction](#apply-time-mechanics), after the `TxSuccess` entry was written and before the new `t` becomes visible to readers. The lookups the indexer does itself while expanding and verifying a transaction, like the ones of the referential integrity check, are the ones of a reader at the `t` before the transaction. So they insert like any other reader, as described next. That way a resource referenced by many others, like a Patient referenced by the Observations created over time, ends up in the cache.

**Inserting.** A reader that misses inserts the handle it loaded only if it passes three checks, which the following paragraphs describe.

**Doorkeeper.** The doorkeeper lets a reader insert a key only on its second miss. A Bloom filter records the first miss. Without the doorkeeper, a scan over more resources than the cache holds would insert every resource it misses, and Caffeine would evict nearly all of them again. Caffeine does that eviction work under a single lock, which limits such a scan to the throughput of one core, and the churn evicts entries the scan would hit.

A Bloom filter can't forget a key, because the bits of a key are shared with other keys. With every distinct key it records, more of its bits are set and its false positive rate rises. Once nearly all bits are set, almost every key is a false positive, so the doorkeeper would let every key in on its first miss and wouldn't hold back a scan anymore. So the doorkeeper records only a window of distinct keys that missed. Once the window is full, it starts over with an empty Bloom filter. The Bloom filter is sized for the window, so that its false positive rate is about 1 % when the window is full.

The window is about the number of entries the cache can hold. A key that misses again only after more distinct keys than the cache can hold wouldn't have survived in the cache anyway, so remembering its first miss longer wouldn't help. A smaller window would reject keys that would have been hit. The window is measured in distinct keys and not in time, because how long an entry survives in the cache depends on the number of other keys inserted, not on time.

* The window is a tumbling one, not a sliding one. So a key whose second miss comes after `d` other distinct keys missed is inserted with a probability of about `1 - d/w` for a window of `w` keys, and not at all if `d` is at least `w`.
* The Bloom filter is a blocked one: it keeps all bits of a key in a single block of 512 bits, the size of a CPU cache line, so that recording or checking a key reads a single CPU cache line. The Bloom filter has 10 bits for each key a full window holds, about 0.6 % of the memory of the cache.
* The doorkeeper only decides which keys are inserted, not how many. The cache evicts as usual if more keys pass the doorkeeper than it can hold.

**Recent writes.** A reader that loaded a handle from an older database value must not insert it after the indexer skipped the missing entry, because the cache would then hold an outdated handle that looks valid for every later database value. This is prevented by the recent writes:

* The indexer records the `t` of the last write of every key it updates or skips.
* A reader at `t` may insert a key only if no write of that key newer than `t` is recorded. It checks this inside the per-key atomic operation of the cache, the same one the indexer uses for its update and the recording.

For a single key, the insert of a reader and the update of the indexer are serialized. If the reader comes first, the indexer finds the entry and replaces it. If the indexer comes first, the write is already recorded and the reader on the older `t` doesn't insert. Because the recent writes belong to the transactions of a single node, each node needs its own cache.

**Floor.** The recent writes are bounded to 262,144 writes, about 32 MiB with resource ids of 16 chars. Once there are more, the indexer prunes the oldest transactions. The floor is the `t` up to which writes aren't recorded anymore:

* Pruning first raises the floor to the `t` of the transaction and then removes its records, unless a newer write of the same key replaced them.
* A reader may only insert if its `t` is at least the floor, because the writes not newer than the floor aren't recorded anymore. The reader reads the record of its key before the floor, so that it sees the raised floor if it misses a record removed by pruning.
* The floor starts at the maximum, so that no reader inserts until the node sets it to the `t` of the last transaction indexed before its start. The writes before the start aren't recorded, so readers of older database values must not insert.

In summary, a reader that misses inserts the handle it loaded only if the doorkeeper admits the key, no write of the key newer than its own `t` is recorded and its `t` is at least the floor. So readers of older database values still insert all keys no later transaction wrote, and the cache warms up under continuous writes. Only readers whose `t` is below the floor insert nothing. Together with the update of the indexer, the recent writes and the floor ensure that every handle in the cache is the newest version of its resource.

**Statistics.** The cache records its hits and misses itself instead of Caffeine, because Caffeine counts every present entry as a hit, even if it's newer than the `t` of the reader, which has to seek then. So a lookup that finds an entry newer than the `t` of the reader counts as a miss. The hits and misses count the lookups of all readers, the indexer included.

**Memory.** An entry occupies about 205 bytes plus the length of the resource id, or about 260 bytes plus the length of the resource id with a JVM heap size of 32 GiB or more, where references need 8 instead of 4 bytes.

#### TypeAsOf

The `TypeAsOf` index contains the same information as the `ResourceAsOf` index, but with a different key order: `type`, `t`, and `id`. This ordering is optimized for listing the history of all resources of a particular type in reverse chronological order.

#### SystemAsOf

Similarly, the `SystemAsOf` index uses the key order `t`, `type`, and `id` to provide a global, time-ordered view of all resources in the database.

#### PatientLastChange

The `PatientLastChange` index tracks all changes to resources within a patient's compartment in reverse chronological order. This allows for efficient detection of the last change in a patient's compartment, which is used by the CQL cache to invalidate cached results.

The key is composed of the raw patient `id` bytes followed by an 8-byte `t` encoded in descending order, so that for a given patient a forward seek lands on the most recent change at or before a given `t`.

#### TxSuccess

The `TxSuccess` index maps the logical timestamp `t` to the real-world `java.time.Instant` of a successful transaction. The underlying column family is configured with a reverse comparator so that an ascending scan visits the most recent transaction first — useful for finding the latest `t` on startup.

> [!NOTE] 
> Blaze is not bitemporal like XTDB. The time recorded in the history of resources is the transaction time, not a business time. This means that the history reflects the sequence of transactions as they happened and cannot be altered.

#### TxError

The `TxError` index stores information about failed transactions, including the reason for the failure.

#### TByInstant

The `TByInstant` index is the reverse of `TxSuccess`, mapping a real-world `java.time.Instant` to a logical timestamp `t`. This is used to support the `_since` parameter in history queries. Like `TxSuccess`, the column family uses a reverse comparator so that scans return the most recent instant first.

#### TypeStats

The `TypeStats` index keeps track of the total number of resources and the number of changes for each resource type at a given `t`. This is used to efficiently populate the total count in type-level search and history queries. Only transactions that add or remove versions of resources of a type write an entry for it. So the `t` of the newest entry is the last change of the [type history](../api/interaction/history-type.md#conditional-read), from which its `ETag` is derived.

#### SystemStats

The `SystemStats` index does the same as `TypeStats`, but for the entire system, providing total counts for system-level queries.

Both indices are maintained by the transaction indexer alone, which applies the transactions of a node strictly in order on a single thread. So the head value of each of them — the entry at the `t` of the last indexed transaction — is always the one the indexer wrote itself. The node keeps those head values in memory (`modules/db/src/blaze/db/node/stats.clj`), seeded once at startup, and takes the updated ones over after the entries of a transaction were stored. That way a transaction adds its increments to a value it already has instead of seeking it, while the entries themselves keep being written, because database values read them at arbitrary `t`.

### Search Param Indices

These indices are independent of `t` and are used to find resources based on their content.

| Name                                | Key Parts                                                      | Value |
|-------------------------------------|----------------------------------------------------------------|-------|
| SearchParamValueResource            | search-param, type, value, id, hash-prefix                     | -     |
| ResourceSearchParamValue            | type, id, hash-prefix, search-param, value                     | -     |
| CompartmentSearchParamValueResource | comp-code, comp-id, search-param, type, value, id, hash-prefix | -     |
| CompartmentResourceType             | comp-code, comp-id, type, id                                   | -     |
| ActiveSearchParams                  | id                                                             | -     |

#### SearchParamValueResource

The `SearchParamValueResource` index is the primary index for searching. It maps a search parameter and its value to the resources that contain that value. The key is composed of:

*   `search-param`: A 4-byte hash of the search parameter's code.
*   `type`: A 4-byte hash of the resource type.
*   `value`: The encoded value of the search parameter.
*   `id`: The logical ID of the resource.
*   `hash-prefix`: A 4-byte prefix of the resource's content hash.

The usage of this index depends on the search parameter's type.

##### Number

**TODO: continue...**

##### Date/DateTime

Search parameters of type `date` are used to search in data elements with date/time and period data types. All date types stand for an interval of a start point in time up to an end point in time. So date search uses interval arithmetic to find hits. For each value of a resource, the lower bound is encoded followed by the upper bound. Both bounds are encodes as numbers representing the seconds since epoch. UTC is used for local dates. The lower bound is separated by an null byte from the upper bound so that all resources are sorted by the lower bound first and the upper bound second.

For the different modifier, the search works the following way:

###### Equal (eq)

The query interval `q` has to fully contain the value interval `v`. So the lower bound of `v` has to lie in `q`, and the scan covers only the values with such a lower bound: it starts at the lower bound of `q` and ends after the values whose lower bound equals the upper bound of `q`. A filter drops the values whose upper bound lies after `q`.

###### Less Than or Equal

**TODO: continue...**

###### Example

| search-param | type        | value                  | id | hash-prefix |
|--------------|-------------|------------------------|----|-------------|
| date         | Observation | 2025-01-01, 2025-01-31 | 1  | 6744ed32    |
| date         | Observation | 2025-02-01, 2025-02-28 | 2  | b7e3e5f8    |
| date         | Observation | 2025-03-01, 2025-03-31 | 1  | ba9c9b24    |

Search for `2025` results in the index handles `[1, [6744ed32]]`, `[2, [b7e3e5f8]]` and `[1, [ba9c9b24]]`. Note that the index handles are ordered by value, not by id, and that the two versions of resource 1 come in separate index handles. The scan is described in [Scan of Value Ranges](#scan-of-value-ranges).

##### String

**TODO: continue...**

##### Token

Search parameters of type `token` are used for exact matches of codes and identifiers. To support various search syntaxes, the value is encoded in four ways:

*   `code`: The code without system.
*   `system|code`: The code scoped by the system.
*   `|code`: The code if the resource doesn't specify a system.
*   `system|`: The system independent of the code, used to find all resources with any code in that system.

These strings are then hashed using the 32-bit [Murmur3][7] algorithm to create a fixed-length value, saving space and improving performance.

###### Example

For this example, we don't use the hashed versions of the key parts except for the content-hash.

| Key (search-param, type, value, id, content-hash) |
|---------------------------------------------------|
| gender, Patient, female, 1, 6744ed32              |
| gender, Patient, female, 2, b7e3e5f8              |
| gender, Patient, male, 0, ba9c9b24                |

In case one searches for female patients, Blaze will seek into the index with the key prefix (gender, Patient, female) and scan over it while the prefix stays the same. The result will be the `[id, hash]` tuples:
* `[1, 6744ed32]` and
* `[2, b7e3e5f8]`.

That tuples are further processed against the `ResourceAsOf` index in order to check whether the resource versions are valid regarding to the current `t`.

| search-param | type        | value       | id | hash-prefix |
|--------------|-------------|-------------|----|-------------|
| status       | Observation | preliminary | 1  | 6744ed32    |
| status       | Observation | preliminary | 1  | ba9c9b24    |
| status       | Observation | final       | 1  | b7e3e5f8    |

Search for `preliminary` results in an index handle of `[1 [6744ed32 ba9c9b24]]`. Search for `final` results in an index handle of `[1 [b7e3e5f8]]`. The union will give a index handle of `[1 [6744ed32 b7e3e5f8 ba9c9b24]]`.

##### Reference

**TODO: continue...**

##### Composite

**TODO: continue...**

##### Quantity

**TODO: continue...**

##### URI

**TODO: continue...**

##### Special

**TODO: continue...**

#### ResourceSearchParamValue

The `ResourceSearchParamValue` index is used to verify if a resource contains a specific search parameter value. Its key is ordered by resource (`type`, `id`, `hash-prefix`) first, then by search parameter and value.

#### CompartmentSearchParamValueResource

This index is used to find resources within a specific compartment that match a given search parameter value.

#### CompartmentResourceType

This index is used to find all resources of a specific type that belong to a given compartment. The components of its key are:

* `comp-code` - a 4-byte hash of the compartment code, ex. `Patient`
* `comp-id` - the logical id of the compartment, ex. the logical id of the Patient
* `type` - a 4-byte hash of the resource type of the resource that belongs to the compartment, ex. `Observation`
* `id` - the logical id of the resource that belongs to the compartment, ex. the logical id of the Observation

#### ActiveSearchParams

This column family is reserved for tracking the set of active search parameters but is currently not used. The set of available search parameters is built in memory at startup by the search parameter registry from the bundled FHIR `SearchParameter` resources, not from this index.

## Transaction Handling

1.  A transaction bundle is POSTed to an arbitrary node.
2.  This node submits the transaction commands to a central transaction log.
3.  All nodes (including the submitting node) receive the transaction commands from the log and apply them to their local state.

### Submit-Time Admission Control

The node is the only place a transaction is turned away. The transaction log accepts whatever is submitted to it, so a transaction the node decided to go ahead with is on its way to being indexed.

The node makes that decision before it writes anything, by limiting the number of *in-flight* transactions — submitted but not yet indexed — to `DB_MAX_IN_FLIGHT_TRANSACTIONS`. A submit that finds no free place returns a busy anomaly, leaving the resource store and the transaction log untouched. A submit that takes one goes on to write its resource contents into the resource store and only then its commands into the transaction log, because every node applying the transaction has to be able to read those contents. The place is freed once the transaction was indexed, or right away if the transaction never made it into the transaction log, because storing its contents or submitting its commands failed.

That limit is what bounds the memory of the in-memory buffer of the [local transaction log](../architecture.md#transaction-log): the buffer only retains transaction data the poller hasn't acknowledged yet, and the poller acknowledges everything it has indexed. Because the limit is enforced per node, it applies to a Kafka transaction log as well, where it bounds how far a node's own submissions can run ahead of its indexing.

### Apply-Time Mechanics

A transaction is applied to the local index in three layers, ordered so that the visibility-gating row (`TxSuccess`) is never written before anything else of that transaction:

1.  **Search-parameter indexing — parallel, one WriteBatch per resource.** The resource indexer (`modules/db/src/blaze/db/node/resource_indexer.clj`) indexes one resource at a time on an executor pool: its `SearchParamValueResource`, `ResourceSearchParamValue`, `CompartmentSearchParamValueResource`, and `CompartmentResourceType` entries are written as a per-resource `WriteBatch`. These batches commit in parallel and out of order with respect to each other.
2.  **Transaction verification — one WriteBatch per part of a large transaction.** The tx-indexer (`modules/db/src/blaze/db/node/tx_indexer.clj`) verifies the whole transaction against `db-before`, resulting in its transaction index entries for `ResourceAsOf`, `TypeAsOf`, `SystemAsOf`, `PatientLastChange`, `TypeStats`, and `SystemStats`. It verifies the commands of a large transaction in parts in parallel and keeps the entries of each part apart. If there are several parts, each one is written in a `WriteBatch` of its own, *before* the search-param futures are joined, which is why there are three steps and not two. These batches commit in parallel and out of order with respect to each other, like the ones of step 1. Most transactions fit into a single part. Their entries aren't written in this step but in the one of step 3.
3.  **Transaction commit — one WriteBatch.** After the search-param futures complete, `TxSuccess` and `TByInstant` are written in a final `WriteBatch`, together with the transaction index entries of a transaction that fits into a single part. Every write costs a fixed amount of time for joining the write group of RocksDB, regardless of its size, so a small transaction is applied with a single write of the indexer thread. The parts of a large transaction aren't written in this batch, because they would lose both their parallel commit and their overlap with step 1. The success marker can't go with one of those parts either, because it must only land after all of them and after step 1. The head of `TxSuccess` is the authoritative current `t` of the local database value; rows in earlier-written CFs with a higher `t` are not yet visible to readers.

If the tx-indexer rejects the transaction (e.g. referential integrity, version mismatch), that rejection happens inside step 2, in its verification against `db-before` and before any entries are produced, so step 2 writes no batch. The final `WriteBatch` of step 3 then carries only a `TxError` entry instead of `TxSuccess`, `TByInstant` and the transaction index entries, so the head of `TxSuccess` doesn't move and the transaction produces no new database value. The search-param batches of step 1 that were already dispatched committed before that, so their entries stay behind, while the rest are skipped. These entries are inert, but not unreachable. A query scans the `SearchParamValueResource` index and does see them, because that scan is what produces its index handles in the first place. What discards them is the seek into `ResourceAsOf` that turns an index handle into a resource handle: it looks up the version of that resource at the `t` of the database value and compares its content hash with the `hash-prefix` of the entry. A rejected transaction wrote no `ResourceAsOf` row, so that seek finds the version before it — or no version at all — and the `hash-prefix` doesn't match, which drops the entry from the result. The entries are never part of a result and are not garbage-collected.

Step 1 of a transaction doesn't only overlap the step 2 of that same transaction. The indexing loop keeps it going across transaction boundaries, so it also overlaps the steps 2 and 3 of the transactions before it. That is described in [Resource Indexing Pipeline](#resource-indexing-pipeline).

A crash between the step 2 batches of a large transaction and its step 3 batch produces a similar situation at the transaction level: `ResourceAsOf` (and the other AsOf indices) carry rows at some `t > head(TxSuccess)`, possibly only the ones of some parts. Startup uses `head(TxSuccess)` as the current `t`, so those rows are invisible until — and unless — the same transaction is re-applied from the log and the step 3 batch lands. Re-applying it writes the same rows again, because the verification against `db-before` yields the same entries. A purge doesn't break this either, although it rewrites the rows of existing versions: it marks them as purged at its `t`, and a reader ignores marks newer than the `t` of its database value.

### Resource Indexing Pipeline

Step 1 is the only one of the three layers that isn't order dependent. An index entry of a resource is keyed by the content hash of that resource, so it says nothing about which transaction wrote it and stays inert until a `ResourceAsOf` row references it. Only step 3 of its own transaction has to wait for it, which is what splitting the apply into three steps buys: step 2 of a transaction already runs while its own resources are still being indexed.

The indexing loop extends that beyond a single transaction. It dispatches the resources of a transaction and moves on instead of waiting for them, so the resource indexer executor keeps working while the loop verifies and commits the transactions before it. `poll!` delivers up to 500 transactions at once, and the loop walks them in order.

Two numbers bound what may be in flight, both derived from the width of the executor, so that `DB_RESOURCE_INDEXER_THREADS` governs the pipeline as a whole and no separate environment variable exists:

*   The **chunk** of `2 × threads` resources is the unit in which resources are dispatched and, for a transaction this node didn't submit itself, also the unit of the resource store fetch.
*   The **look-ahead** of `4 × chunk` resources, so `8 × threads`, is the maximum the loop may have dispatched but not awaited yet — across transaction boundaries as well as inside a single transaction. There is no escape hatch for a large transaction. Deriving it from the chunk keeps it a whole number of chunks, so a chunk always fits into it and the loop can always dispatch, and four of them fit, so the fetch of the next chunk overlaps the indexing of the current one and the pool doesn't idle between chunks.

```mermaid
---
config:
  flowchart:
    wrappingWidth: 300
    rankSpacing: 60
    subGraphTitleMargin:
      top: 5
      bottom: 5
---
flowchart TB
    log[("Transaction Log")]

    subgraph indexer ["Indexer Thread"]
        dispatch["dispatch the next chunk of the<br>earliest transaction that has one"]
        verify["step 2 of the head transaction:<br>verify it and store the parts<br>of a large one"]
        await["await the chunk<br>dispatched first"]
        commit["step 3 of the head transaction:<br>write its success marker with<br>the entries of a small one,<br>advance t"]
        dispatch -->|"look-ahead full"| verify
        verify -->|"head transaction<br>verified already"| await
        await -->|"head transaction<br>has no chunk outstanding"| commit
        commit -.->|"next transaction"| dispatch
    end

    subgraph pool ["Resource Indexer Executor"]
        task["one task per resource:<br>its search param and<br>compartment index entries"]
    end

    store[("Resource Store")]

    log -->|"poll, up to 500<br>transactions in order"| dispatch
    store -.->|"one multi-get per chunk,<br>unless the transaction<br>carries a local payload"| dispatch
    dispatch -->|"chunk of<br>2 × threads resources"| task
    task --> await
```

One step of the loop dispatches the next chunk of the earliest transaction that still has one, as long as that chunk fits into the look-ahead. If it doesn't fit, the loop runs step 2 of the head transaction, unless it did that already — verifying it and, if it is a large transaction, storing the parts of its transaction index entries, both of which are independent of its own resources. If that is done as well, the loop awaits the chunk it dispatched first, which frees its place in the look-ahead. And once the head transaction has no chunk outstanding, step 3 commits it, after which the loop checks whether the node is closing before it moves on to the next transaction. That check per transaction is what makes closing responsive independently of the size of the batch.

Only step 3 of a transaction needs its resources. Because step 2 of the next transaction has to run against the database value that step 3 established, the steps 2 and 3 stay strictly serialized in transaction order, while step 1 runs ahead of both.

A rejected transaction stops there. Step 2 drops the chunks it hasn't dispatched yet, because a transaction that produces no version references none of the index entries they would write, and a later transaction that legitimately needs one of those resources carries its hash in its own commands and indexes it. The chunks already dispatched are still awaited, so nothing outlives the loop, and their `index-resources` duration is still observed, because they were indexed and did cost time. That bounds the work a rejected transaction wastes by the look-ahead instead of by its size: a bundle of 100.000 resources that fails referential integrity indexes at most one look-ahead worth of them instead of all.

Where the resources of a chunk come from depends on who submitted the transaction. If this node did, the transaction data carries them as its local payload and no fetch is needed. Otherwise the loop fetches the chunk from the resource store with a single `multi-get`. Both paths cover the same set of resources: kept resources are excluded because they didn't change and so are already indexed, and commands like delete carry no hash and are excluded that way.

The following steps of a loop with a look-ahead of two chunks, over transactions of one chunk each, show how the dispatching runs ahead of the applying:

```mermaid
---
config:
  sequence:
    width: 140
    actorMargin: 35
---
sequenceDiagram
    participant idx as Indexer Thread
    participant pool as Resource Indexer<br>Executor
    participant kv as Index Store

    idx--)pool: dispatch the chunk of t=1
    idx--)pool: dispatch the chunk of t=2
    Note over idx,pool: the look-ahead is full, so<br>nothing is dispatched until<br>a chunk was awaited

    Note over idx: step 2 of t=1:<br>verify it
    Note over idx,kv: step 2 doesn't wait for the<br>resources of its own transaction

    pool--)idx: the chunk of t=1 is indexed
    idx--)pool: dispatch the chunk of t=3
    Note over idx,pool: dispatching comes before<br>committing, so the pool doesn't<br>idle while t=1 is committed
    Note over idx,kv: t=1 can be committed because<br>the chunk of t=1 is indexed
    idx->>kv: step 3 of t=1:<br>transaction index entries<br>and TxSuccess, advance t

    Note over idx: step 2 of t=2:<br>verify it
    pool--)idx: the chunk of t=2 is indexed
    idx--)pool: dispatch the chunk of t=4
    idx->>kv: step 3 of t=2:<br>transaction index entries<br>and TxSuccess, advance t
```

Chunks are awaited in dispatch order and transactions are applied in order, so the order of the observable effects is the same as if every transaction were indexed on its own. That holds for a failure as well: a resource indexing error surfaces in transaction order even if it completed earlier, and stops the node the way any indexing error does.

Both bounds matter beyond keeping the pool busy, because the resource indexing of a single transaction is unbounded without them. A chunk is fetched with a single `multi-get` and is only dispatched if it fits into the look-ahead, so the look-ahead is what bounds both the number of concurrent queries against the resource store and the number of decoded resources held in memory. The chunk size is the granularity of that fetch, not the bound: several chunks may have their fetch in flight at once, up to a look-ahead worth of resources. A transaction with 100.000 resources is indexed chunk by chunk like any other, instead of issuing 100.000 concurrent queries and holding every decoded resource in memory before a single index entry is written. That matters most in a distributed setup, where every node fetches the resources of every transaction from Cassandra.

Whatever is still dispatched when the loop ends is awaited before it exits — on a normal end, on closing the node and on an error alike — so no resource indexing task outlives the indexing loop and none runs against stores that are already shutting down. That drain is bounded by the look-ahead as well. A transaction whose resources were indexed but that was never applied, because the node was closed in between, leaves index entries behind. They are the same class of inert leftover as the ones of a rejected transaction, and the next start re-indexes from the committed `t` and rewrites them idempotently.

`blaze_db_node_index_batch_transactions` is the number of transactions of one indexed batch, empty batches excluded. It is what the loop has to overlap across: a batch of one leaves only the overlap inside that transaction, while a batch sitting at the maximum poll size of 500 means the indexer doesn't keep up with the transaction rate.

Because the ops overlap, the durations of `blaze_db_node_duration_seconds` must not be summed to obtain the time of the indexing thread. `index-resources` measures the resource indexing of one transaction, from the dispatch of its first chunk until all of its chunks completed, so it includes the resource store fetch and the time chunks spend queued behind earlier ones. It is observed even for a transaction whose verification failed, because its resources were indexed and did cost time either way. `store-tx-commit-entries` measures the single write of step 3, and `store-tx-entries` the writes of the parts of a large transaction in step 2, so a small transaction doesn't observe the latter. What shows that the pipeline works is the throughput together with `thread_pool_executor_active_count` of the resource indexer executor rising towards `DB_RESOURCE_INDEXER_THREADS`.

`await-resources` is the counterpart of that, measured per chunk instead of per transaction: the time the loop spends blocked until the chunk it dispatched first is indexed. It is the only op during which the indexer thread does no work of its own, so `rate(blaze_db_node_duration_seconds_sum{op="await-resources"}[5m])` reads as the fraction of its time the loop waits for the resource indexing to catch up. Rising towards one second per second, it means the resource indexing is the bottleneck: the look-ahead is full, so the loop can't dispatch, and the transactions before the one it waits for are verified and stored already. A small steady value is normal, because the last transaction of a batch has to be awaited whether or not anything is behind.

### Changed Resources Publishing

Each node runs two threads, plus one thread per subscriber. The **indexer thread** polls the transaction log and applies the transaction data as described above. The **changed resources publisher thread** determines the resource handles changed in each transaction and queues them into the subscription of each interested subscriber. The **thread of each subscription** delivers the queued handles to its subscriber, one delivery per transaction, in transaction order.

Components inside Blaze subscribe to the changed resources of a resource type in order to react to changes made on any node of a distributed cluster. The job scheduler uses it to pick up `Task` resources, and the page id cipher uses it to pick up rotated keys.

```mermaid
---
config:
  flowchart:
    wrappingWidth: 300
    rankSpacing: 60
    subGraphTitleMargin:
      top: 5
      bottom: 5
---
flowchart TB
    log[("Transaction Log")]

    subgraph indexer ["Indexer Thread"]
        apply["apply transaction data<br>advance t"]
    end

    subgraph publisher ["Changed Resources Publisher Thread"]
        window["one window per subscription:<br>after its queued-t, at most<br>its free queue slots"]
        batch["one database value over<br>the union of all windows"]
        handles["changed handles per type,<br>from the type history over<br>the union of its windows"]
        window --> batch --> handles
    end

    subgraph subscription ["Subscription of one Subscriber"]
        queue["bounded queue<br>one handle vector<br>per transaction"]
        drain["delivery"]
        queue --> drain
    end

    log -->|poll| apply
    apply -.->|"wake up"| window
    handles -->|"queue handles,<br>advance queued-t"| queue
    handles -.->|"skipped while full,<br>retried in a later round"| queue
    drain -->|onNext| subscriber["Subscriber"]
    drain -.->|"wake up after half<br>the capacity was freed"| window
```

All threads run independently of each other:

*   A transaction is visible in database values as soon as it is indexed, independent of whether it was already published. Publishing never slows indexing down, so it also never slows down the response time of the FHIR RESTful API requests submitting the transactions.
*   Publishing can lag behind indexing, either because determining the changed handles takes long or because a subscriber doesn't consume fast enough. Transactions committed while a publishing round is in progress are coalesced into the next round, so that the changed handles of multiple transactions are determined with a single database value. That lag is exposed per resource type and subscriber as two metrics. `blaze_db_node_publishing_lag_transactions` is the number of transactions whose changed handles were queued but not delivered yet, so it is bounded by the queue capacity. `blaze_db_node_publishing_lag_t` is the distance in `t` between the last transaction the node indexed and the point in time up to which transactions were examined for the subscriber, which is unbounded. That distance is an upper bound on the transactions the subscriber still receives handles for, not a count of them: it spans the failed transactions, which change no resources at all, and the successful ones that changed no resource of the type of the subscriber. How many of them there are is exactly what determining the changed handles finds out, so it isn't known before a transaction was examined.

Each subscription owns a bounded queue and tracks its **queued-t**, the point in time up to which all transactions were examined for its subscriber. The publisher thread never blocks: it skips a subscription whose queue is full, retrying in a later round. The thread of a subscription wakes the publisher thread up after it freed half the capacity of its queue, so a retry doesn't depend on the next transaction to happen. Waking it up at the first free slot instead would degenerate a subscription that lags behind into one round per delivered transaction. That's why a single publisher thread is sufficient, no matter how many subscribers exist.

A round determines the changed handles per **window** of transactions, bounded on both ends. The window of a subscription starts after its queued-t and ends at its free queue slots at the latest, because the handles of more transactions can't be queued into it anyway. So a subscription that lags behind catches up over multiple rounds instead of every round examining all transactions it lags behind, and no round determines handles it has to drop again. Both bounds keep the work and the memory of a single round proportional to the queue capacity instead of to the lag.

The following rounds of a subscription with a queue capacity of two show how both bounds play out over time:

```mermaid
---
config:
  sequence:
    width: 140
    actorMargin: 35
---
sequenceDiagram
    participant idx as Indexer Thread
    participant pub as Publisher Thread
    participant sub as Subscription<br>queue capacity 2
    participant s as Subscriber

    idx->>idx: apply t=1
    idx--)pub: wake up
    pub->>pub: round (0, 1]
    pub->>sub: handles of t=1,<br>queued-t = 1

    idx->>idx: apply t=2 to t=5
    idx--)pub: wake up
    Note over idx,pub: transactions committed<br>during a round are coalesced<br>into the next one
    pub->>pub: round (1, 2]
    Note over pub,sub: the window ends at the<br>free queue slots, of which<br>one is left
    pub->>sub: handles of t=2,<br>queued-t = 2

    sub->>s: onNext, handles of t=1
    sub--)pub: wake up after half the<br>capacity was freed
    sub->>s: onNext, handles of t=2
    pub->>pub: round (2, 4]
    pub->>sub: handles of t=3 and t=4,<br>queued-t = 4
    Note over pub,sub: t=5 follows in a later round,<br>so a subscription that lags<br>behind catches up over<br>multiple rounds
```

All windows of a round are served by a **single database value** — one snapshot of the key-value store — spanning their union, no matter how far apart the subscriptions are. Inside it, the type history of a type is examined only over the union of the windows of its own subscriptions, so that a subscription that lags behind doesn't make the history of the types of the subscriptions that are caught up be examined from its own queued-t.

This isolates the subscribers from each other in two ways. A subscriber that doesn't consume fast enough only fills up its own queue, while the other subscribers still receive their handles. And a subscriber that blocks in its delivery method only blocks the thread of its own subscription. Closing a node is never delayed by a subscriber that doesn't consume, only by a delivery already in progress.

Publishing is lossless as long as the node runs. Because the subscribers are essential parts of Blaze, a subscriber that doesn't consume fast enough is never dropped and transactions are never skipped in order to catch up — the handles stay queued and the queued-t doesn't advance beyond them. A permanently growing `blaze_db_node_publishing_lag_t` means a subscriber is stuck and should be alerted on. Its `blaze_db_node_publishing_lag_transactions` sitting at the queue capacity tells that the subscriber itself is the one that doesn't consume, while a distance growing with an empty queue points at the publisher instead.

Closing the node is the one point at which transactions are lost. Because closing doesn't wait for a subscriber that doesn't consume, the publisher thread stops after the last round that had space, leaving a subscription with a full queue behind at its queued-t. Closing then drops what that subscription didn't deliver yet — the queued handles and the transactions after its queued-t — before its subscriber receives onComplete. Both are logged as a warning naming the subscriber: the queued handles as the number of transactions lost, the ones after the queued-t as the range of `t` they span, because they were never examined, so how many of them changed resources of the type isn't known and can't be found out anymore. That range is also what tells the point in time the subscriber is up to date to.

Delivery stops at that point instead of draining the queue, because a delivery is subscriber code: the job scheduler starts jobs from it and transacts, the page id cipher reads resources. Running that after the node was closed would race the shutdown of the components the node depends on, and a transaction submitted then would never be indexed, because the indexing loop has already stopped. For the same reason, a closed node rejects transactions with an `unavailable` anomaly, and futures waiting for a `t` that will never be indexed — from `tx-result` or `sync` — complete exceptionally instead of waiting forever. Only a delivery that is already in progress finishes, since its handles left the queue before closing. Closing waits for it, after the indexer and the publisher thread stopped, because returning while a subscriber still queries the node would let Integrant shut down the key-value and resource stores under it. Dropping the queues is what bounds that wait to a single delivery per subscription.

A subscriber that cancels its subscription is dropped, because a cancelled subscriber doesn't receive any signal anymore. Continuing to publish to it would silently discard the handles of all following transactions instead of exposing them as publishing lag. The same happens to a subscriber whose delivery method throws, because a subscriber that can't process the handles of one transaction can't process the following ones either. It receives that error.

A subscriber that throws while it receives its subscription is never subscribed at all. Such a subscriber can't receive that error, because the reactive streams spec considers its subscription as cancelled, so the error is thrown back at the component subscribing instead. Since the subscribers of Blaze subscribe while they are initialized, this fails the start of the system rather than leaving that component running with a subscription that never delivers anything.

Determining the changed handles is not optional. If it fails, the node stops in the same way it stops on an indexing error, because continuing would leave the subscribers with a silent gap. Subscribers receive onError in that case and onComplete after the node was closed.

### Closing a Node

Closing a node stops its indexing loop and then waits, in this order, for the indexer thread to exit, for the publisher thread to exit and for the last delivery of each subscription. None of these waits is bounded by a timeout, and there is consequently no shutdown timeout to configure.

The indexer thread finishes the transaction it is currently applying before it exits, and then awaits the chunks it has dispatched beyond that transaction, so that no resource indexing task outlives its loop. Both are waits on the search-parameter indexing of step 1 above. With `STORAGE=distributed` that includes a wait on the external resource store, so a store that doesn't answer keeps the node from closing and the container is eventually killed by its runtime. What the loop has to wait for is bounded by the look-ahead, not by the size of a transaction.

That's deliberate. Blaze doesn't optimize for a graceful shutdown in every situation, because it has to survive being killed anyway. The transaction log is the source of truth and the apply-time mechanics above are built so that a process dying at an arbitrary point comes back with a consistent local index and re-applies whatever didn't finish. A kill during shutdown is just another crash.

A timeout wouldn't make such a shutdown clean, only late and then unsafe. Returning from closing while the indexer thread or a subscriber still runs lets Integrant shut down the key-value and resource stores under that code, which is exactly what the waits exist to prevent. So bounding them would trade a shutdown that hangs — and is then killed, leaving recoverable state — for one that returns and runs indexing or subscriber code against half-stopped components. Waiting without a bound is the safer of the two.

### Node Failure

A node fails if anything escapes the loop of its indexer thread or the loop of its publisher thread. That is about the machinery, not about a single transaction: a transaction the tx-indexer rejects is ordinary operation and is committed as a `TxError` as described above. A node fails when applying or publishing itself can't continue.

Exceptions of the key-value store are part of that set. Blaze doesn't catch `RocksDBException` on the read and write path — only the property lookups of the RocksDB module convert it into an anomaly — so a store that fails while a transaction is applied or while the changed handles of a publishing round are determined propagates up to the loop and fails the node. That is intentional. A store that just threw leaves the state of the local index unknown, and there is no altitude below the node at which continuing would be safe.

A failed node remembers that it failed and stops its indexing loop:

*   `submit-tx` fails every transaction from then on with an `unavailable` anomaly stating that the node stopped because of an unrecoverable error.
*   Futures waiting for a `t` — from `tx-result` or `sync` — fail with that same anomaly instead of waiting for a transaction that will never be indexed. This includes the caller of the transaction whose indexing failed. That transaction is stored durable in the transaction log and will be indexed at the next start, so there is nothing more to tell that caller either.
*   The publisher thread exits and closes all subscriptions with that anomaly, so every subscriber receives onError.
*   Reads keep working. Database values are still served, but at the `t` of the last indexed transaction, so the local index is frozen and silently ages from that point on.

What a node does **not** keep is the error that failed it. That error is logged as `Error while indexing` or `Error while publishing changed resources`, together with its stack trace, and goes nowhere else. It can come from any depth of the node — an exception of the key-value store for example — so handing it to callers would expose internals of the server, stack trace included, to arbitrary clients, and would keep doing so for every request until the node is restarted. Nothing needs it there: the log line has the error together with its context, while a caller only has to learn that the node stopped and that retrying won't help. Ordinary transaction errors are unaffected by this, because they are committed as `TxError` and reported to their caller as described above — only a node that failed reports a general anomaly.

Rejecting transactions with `unavailable` rather than a fault is deliberate. The node can't accept transactions anymore, which is the same situation a closed node is in, and the FHIR RESTful API turns it into a `503`.

This state is permanent. Nothing retries, and the node is never brought back — recovery is a restart of the process. That is the same reasoning as for closing a node above: the transaction log is the source of truth and the apply-time mechanics are built so that a process dying at an arbitrary point comes back with a consistent local index and re-applies whatever didn't finish. So restarting is a path Blaze has to support anyway, while continuing on a store whose state is unknown, or after a publishing round that failed, isn't. A node that keeps accepting transactions in that situation would trade an outage that is recoverable for an index that quietly diverges, and one that keeps publishing would leave the subscribers with a gap they can't detect.

That altitude is deliberate and doesn't extend downwards. An error of a single subscription — a subscriber whose delivery method throws — concerns neither the node nor the other subscribers and only ends that subscription, as described above. The indexer and publisher threads are shared by everything the node does, which is why a failure there fails the node.

## Transaction Commands

Blaze supports several transaction commands:

*   **`create`**: Creates a new resource.
*   **`put`**: Creates or updates a resource.
*   **`keep`**: An optimized `put` for cases where the resource is unlikely to have changed.
*   **`delete`**: Deletes a resource.
*   **`conditional-delete`**: Deletes resources based on search criteria.
*   **`delete-history`**: Deletes the history of a resource.
*   **`delete-history-version`**: Deletes a single historical version of a resource.
*   **`patient-purge`**: Removes all data associated with a patient.

### Create

The `create` command is used to create a resource.

#### Properties

| Name          | Required | Data Type     | Description                                     |
|---------------|----------|---------------|-------------------------------------------------|
| type          | yes      | string        | resource type                                   |
| id            | yes      | string        | resource id                                     |
| hash          | yes      | hash          | resource content hash                           |
| refs          | no       | list          | references to other resources                   |
| if-none-exist | no       | search-clause | will only be executed if search returns nothing |

### Put

The `put` command is used to create or update a resource.

#### Properties

| Name          | Required | Data Type     | Description                                 |
|---------------|----------|---------------|---------------------------------------------|
| type          | yes      | string        | resource type                               |
| id            | yes      | string        | resource id                                 |
| hash          | yes      | hash          | resource content hash                       |
| refs          | no       | list          | references to other resources               |
| if-match      | no       | number        | the t the resource to update has to match   |
| if-none-match | no       | "*" or number | the t the resource to update must not match |

### Keep

The `keep` command can be used instead of a `put` command if it's likely that the update of the resource will result in no changes. In that sense, the `keep` command is an optimization of the `put` command that has to be retried if it fails.

#### Properties

| Name     | Required | Data Type | Description                                                   |
|----------|----------|-----------|---------------------------------------------------------------|
| type     | yes      | string    | resource type                                                 |
| id       | yes      | string    | resource id                                                   |
| hash     | yes      | hash      | the resource content hash the resource to update has to match |
| if-match | no       | number    | the t the resource to update has to match                     |

### Delete

The `delete` command is used to delete a resource.

#### Properties

| Name       | Required | Data Type | Description                      |
|------------|----------|-----------|----------------------------------|
| type       | yes      | string    | resource type                    |
| id         | yes      | string    | resource id                      |
| check-refs | no       | boolean   | use referential integrity checks |

### Conditional Delete

The `conditional-delete` command is used to delete possibly multiple resources by selection criteria.

#### Properties

| Name           | Required | Data Type | Description                                      |
|----------------|----------|-----------|--------------------------------------------------|
| type           | yes      | string    | resource type                                    |
| clauses        | no       | string    | clauses to use to search for resources to delete |
| check-refs     | no       | boolean   | use referential integrity checks                 |
| allow-multiple | no       | boolean   | allow deleting multiple resources                |

### Delete History

The `delete-history` command is used to delete the history of a resource.

#### Properties

| Name       | Required | Data Type | Description                      |
|------------|----------|-----------|----------------------------------|
| type       | yes      | string    | resource type                    |
| id         | yes      | string    | resource id                      |

#### Execution

* get all instance history entries
* add the `t` of the transaction as `purged-at?` to the value of each of the history entries not only in the ResourceAsOf index, but also in the TypeAsOf and SystemAsOf index
* remove the number of history entries purged from the number of changes of `type` and the whole system

### Delete History Version

The `delete-history-version` command is used to delete a single historical version of a resource.

#### Properties

| Name       | Required | Data Type | Description                      |
|------------|----------|-----------|----------------------------------|
| type       | yes      | string    | resource type                    |
| id         | yes      | string    | resource id                      |
| t          | yes      | number    | the t of the version to delete   |

#### Execution

Unlike all other commands, a transaction can contain several `delete-history-version` commands for the same resource, as long as they delete different versions. They can't be combined with other commands on that resource.

* get the historic resource handle with `t`; if there is none, do nothing
* fail with a conflict if that handle is the current version of the resource
* add the `t` of the transaction as `purged-at?` to the value of that entry not only in the ResourceAsOf index, but also in the TypeAsOf and SystemAsOf index
* remove one from the number of changes of `type` and the whole system

### Patient Purge

The `patient-purge` command is used to remove all current and historical versions of a patient and of the resources about it.

#### Properties

| Name       | Required | Data Type | Description                                                     |
|------------|----------|-----------|-----------------------------------------------------------------|
| id         | yes      | string    | patient id                                                      |
| check-refs | no       | boolean   | use referential integrity checks                                |
| graph      | no       | string    | canonical `url\|version` of the GraphDefinition selecting the resources |

#### Expansion

The command expands into one `purge` command for the patient and one for each resource selected:

* if `graph` is given, the GraphDefinition with that `url` and `version` and the security label `internal` is resolved in the database before the transaction. Only a GraphDefinition Blaze installed itself carries that label. It must consist only of one hop reverse links from the Patient with params of the form `<code>={ref}`, where `code` is a reference search parameter targeting Patient. Each link selects the resources of its type referencing the patient through that search parameter. Because the GraphDefinition is resolved in the database before the transaction, a replay of the transaction log uses the revision valid at that time.
* without `graph`, all resources of the patient compartment are selected

The expansion fails with a fault if the GraphDefinition can't be found, isn't unique or is invalid, because only Blaze itself passes the canonical of a GraphDefinition it installed.

With `check-refs`, the `purge` command of the patient also carries the search parameters through which the transaction purges every resource referencing the patient. These are the search parameters of the selection of the types having resources, together with their twins. Twins are two built-in search parameters of a type that index the same references to Patients, like `subject` and `patient` of Observation, where `patient` restricts the references of `subject` to Patients. The referential integrity check of the patient leaves these search parameters out, so that it doesn't read the index entries of all selected resources a second time.

## Queries

### Type Query

A type query retrieves all resources of a specific type that match a set of search parameter clauses. The execution of a type query is a two-phase process: query planning and query execution.

#### Query Planning

The goal of the query planning phase is to find the most efficient way to execute the query. This is done by splitting the search parameter clauses into two groups:

*   **SCANS**: A small set of clauses that will be used to scan an index.
*   **SEEKS**: The remaining clauses that will be used to filter the results from the scan.

The query planner tries to find the clause with the highest selectivity for the `SCANS` group. The selectivity of a clause is determined by the type of the search parameter and the values being searched for.

Generally, search parameters of type `token` are good candidates for `SCANS` because they often have a high selectivity. Other types like `date` or `quantity` are usually placed in the `SEEKS` group.

If a query contains multiple `token` search parameters, the query planner estimates the size of the index segment that needs to be scanned for each of them. The clause with the smallest estimated scan size is chosen for the `SCANS` group. Other `token` clauses might be added to the `SCANS` group if their estimated scan size is not much larger than the smallest one. The clauses of the `SCANS` group are ordered by ascending estimated scan size, so that the intersection of their scans leads with the smallest one.

#### Query Execution

After the query planning is complete, the query is executed. The execution distinguishes between index scans and index seeks.

##### Index Scan

The query execution starts by scanning the `SearchParamValueResource` index for all **index handles** that match the clauses in the `SCANS` group. An index handle is a lightweight pointer to a resource, containing the resource ID and a collection of hash prefixes. This is a continuous read of a segment of the index, resulting in a stream of index handles.

###### Union and Intersection of Scans

The index scan becomes more complex if multiple values are supplied for one search parameter or if multiple search parameters are used for the scan.

*   **Union of Scans (Logical OR)**: If a search parameter in the `SCANS` group has multiple values (e.g. `(d/type-query db "Patient" [["gender" "male" "female"]])`), the query execution will perform an index scan for each value. The individual streams of index handles are then combined into a single stream by a **stream union** operation. The resulting stream contains all index handles from all scans, with duplicates removed. Every scan holds its own iterator of the key-value store, and a search parameter can have many codes, of which a database uses only a few. So token search parameters first **prescan** their values: a single iterator walks the sorted values against the index, skips the values without index entries and finds the ones having entries, on a page at or after its start resource. Only these values are scanned.

*   **Intersection of Scans (Logical AND)**: If there are multiple search parameters in the `SCANS` group (e.g. `(d/type-query db "Observation" [["status" "final"] ["code" "..."]])`), the query execution will perform an index scan for each search parameter. The individual streams of index handles are then combined into a single stream by a **stream intersection** operation. The resulting stream contains only those index handles that are present in all scanned streams. The intersection leads with its first scan and advances the other scans to the id of the lead, like a leapfrog join: a scan steps over a few keys and seeks if the id is further away, so that it skips the ids the lead doesn't have instead of reading them.

The scans, unions and intersections are **cursors**, which step through index handles ordered by id and can advance to an id. A query returns reducible collections of them, which open their cursors when they are reduced and close them before the reduce returns, so that no iterator of the key-value store escapes. The keys of the `SearchParamValueResource` index order an id of 45 to 63 characters after the longer ids continuing it with certain characters. The scans return such ids in id order nevertheless, looking up their resource handles where two ids following each other share their first 45 characters or more.

##### Index Seek

For each **index handle** from the index scan, the query execution will then check if it also matches the clauses in the `SEEKS` group. This is also done using index seeks, but instead of looking up values in the `SearchParamValue-Resource` index, it uses the `ResourceSearchParamValue` index to efficiently verify if a given resource (represented by its index handle) has the required values for the `SEEKS` clauses.

A scan is more performant than many individual seeks. Therefore, the query planner tries to minimize the number of seeks by selecting the most specific clause for the scan, which will produce the smallest number of index handles that need to be checked in the second phase.

Finally, the index handles that survive the filtering process are converted into full **resource handles**. A resource handle is a more detailed pointer to a resource version, containing not only the resource ID and hash, but also the logical timestamp `t` of that version. This conversion requires an additional seek into the `ResourceAsOf` index for each index handle. This final seek is crucial because it guarantees that the returned resources are consistent with the state of the database at the specific point in time (`t`) of the query.

##### Scan of Value Ranges

Search parameters of type `string`, `number`, `quantity` and `date`, and composite search parameters combining a token with a quantity, can't produce index handles ordered by id, because their index entries are ordered by value first. If no clause of a query can produce them, the query scans the first clause of a single search parameter unordered and seeks the other clauses. For the search parameters above, that scan is a scan of value ranges.

Each value of the clause describes a **range** of index entries: the entries from a start value up to an end value, which isn't part of the range and can be missing. For dates, a filter can drop entries of the range, because the index orders dates by their lower bound only. For example:

* `family=ab` matches all names starting with `ab`, so its range starts at `ab` and ends at `ac`.
* `value-quantity=ge5|kg` starts at `5 kg` and ends after the last value in `kg`.
* `date=2025` starts at the lower bound of 2025 and ends after the last value whose lower bound lies in 2025. Its filter drops the values whose upper bound lies after 2025.
* `date=ge2025` covers all values, because a value starting before 2025 can still end in it. Its filter decides.

The ranges of all values of the clause are sorted by their start and merged into disjoint intervals where they overlap or touch. The scan reads each interval once, in index order. So overlapping values like `family=a,ab` read their common entries only once.

###### First Values

A version of a resource can have several values in these intervals, like a patient with the family names `ab` and `ac` for the clause `family=a`, and every value has its own index entry. The scan outputs every version only once, at its **first value**: the smallest of its values matching one of the ranges. So the index handles come in the order of the first values of their versions, and in the order of their ids for equal first values.

For every entry, the scan checks whether its value is the first value of its version. It walks the values of that version in the `ResourceSearchParamValue` index, from the beginning of the intervals up to the first value matching one of the ranges, and outputs the entry only if both values are equal. The check depends only on the entry and the values of its version, so every page decides the same way. It costs one lookup per entry.

Many search parameters have at most one index entry per version of a resource type, like `date` on Observation, whose element `effective` doesn't repeat. For such a type, the scan skips the check, because every entry holds the first value of its version. An element has at most one value if neither it nor one of its ancestor elements repeats. Every such value has one index entry, except for strings of the types `Address` and `HumanName`, which index several of their parts, and quantities, which index every value with and without its unit. For quantities, the scan skips the check only if all values of the clause have the same unit, or all have none, because then all ranges lie within the entries of one encoding.

###### Paging

A page with a start id continues after the resources of earlier pages. It looks up the current version of the start resource and its first value, and seeks to the index entry of that version with that value. The seek key includes the hash prefix of the version, so the scan starts exactly at that entry. The versions of earlier pages have their first values before that entry, so the page never outputs them again, and every page reads only its own part of the intervals.

The index entries of older versions are part of the scan as well. The conversion to resource handles drops them, because a query returns only the current version of a resource. So every resource is returned once.

###### Example

For this example, we don't encode the values.

| search-param | type    | value | id | hash-prefix |
|--------------|---------|-------|----|-------------|
| family       | Patient | a     | 2  | 6744ed32    |
| family       | Patient | ab    | 1  | b7e3e5f8    |
| family       | Patient | ab    | 3  | ba9c9b24    |
| family       | Patient | ac    | 1  | b7e3e5f8    |

The clause `family=a` has a range from `a` to `b`. Without a start id, the scan outputs the index handles `[2 [6744ed32]]`, `[1 [b7e3e5f8]]` and `[3 [ba9c9b24]]`. It drops the entry with `ac`, because the first value of patient 1 is `ab`, not `ac`.

With two results per page, the second page starts at patient 3. Its first value is `ab`, so the page seeks to the entry `ab, 3, ba9c9b24` and outputs it. The entry with `ac` follows, which the page drops as well, so it doesn't return patient 1 again.

#### Example

Consider the following query:

```clojure
(d/type-query db "Observation" [["status" "final"] ["code" "http://loinc.org|9843-4"]])
```

Both `status` and `code` are `token` search parameters. The query planner will estimate the number of Observation resources with `status=final` and the number of Observation resources with `code=http://loinc.org|9843-4`. Let's assume that there are far fewer observations with that specific LOINC code than observations with the status `final`.

The query plan will be:

*   **SCANS**: `code=http://loinc.org|9843-4`
*   **SEEKS**: `status=final`

The query execution will then:

1.  Scan the `SearchParamValueResource` index for all Observation **index handles** with `code=http://loinc.org|9843-4`.
2.  For each of these **index handles**, it will perform a seek in the `ResourceSearchParamValue` index to check if the resource has a `status` of `final`.
3.  The surviving **index handles** are then converted to **resource handles**.

This is much more efficient than scanning all observations with `status=final` and then checking the code for each of them.

## Value Sets

A search clause with a `token` search parameter and the `in` modifier, like `["code:in" "http://example.com/ValueSet/foo"]`, matches resources with a code from that value set. The codes of a value set are the result of its expansion by the terminology service, which can change over time, for example if a code system is updated. The database has to be deterministic: a query against a database value has to return the same resources whenever it runs, which only holds if it doesn't depend on anything outside of the database. That also covers the conditions of conditional creates and deletes, which every node runs while indexing a transaction. So the database doesn't expand value sets. Instead, callers expand them into plain token clauses before they hand clauses to the database.

### Value Set Expander

The value set expander (`modules/value-set-expander`) replaces every clause with a `token` search parameter and the `in` modifier by a plain token clause of the same search parameter. That clause holds the distinct `system|code` values of all value sets of the clause in sorted order, so `["code:in" "url-1" "url-2"]` becomes `["code" "system-1|code-1" "system-1|code-2" ...]`. Chained search parameters are expanded as well, so `subject:Patient.gender:in` becomes `subject:Patient.gender`. Clauses with the `in` modifier on search parameters of other types are kept, so that the database rejects them as usual.

Every expanded clause carries the clause it was expanded from in its metadata. That is used to show the clauses as the client wrote them, for example in the self link of a search. CQL uses it to show value sets unexpanded in the display form of expressions, for example in logs and in the list of Bloom filters. The forms of expressions, which are the keys of the expression cache, hold the codes of the expansion instead. A Bloom filter holds the patients for which an expression returned true with the expansion at its creation, so its key has to change if the expansion changes. Otherwise patients with a code that was added to the value set later would be missed.

Expansions are cached by the URL of the value set. The cache holds up to 1000 expansions and refreshes an expansion one hour after it was loaded. Failed expansions aren't cached.

The callers are the search interactions, the conditional create and conditional delete interactions, transaction and batch bundles, CQL retrieves and the link parameters of `$graph`.

### Empty Value Sets

A clause whose value sets all expand to no codes can't become a plain token clause, because such a clause needs at least one value. No resource can match it. What follows depends on the caller:

*   **Searches:** In a disjunction, the clause is dropped. If a clause or a disjunction can't match any resource, the whole search can't, so Blaze answers with an empty bundle without querying the database.
*   **CQL retrieves and `$graph` links:** They return no resources.
*   **Conditions of writes:** The `If-None-Exist` clauses of a conditional create and the clauses of a conditional delete, also in transaction and batch bundles, fail with a `422 Unprocessable Entity`. Such a condition would never match, so a conditional create would always create and a conditional delete would never delete, which is most likely not what the client intended.

### Large Value Sets

The conditions of writes are stored in the transaction log together with the codes of their value sets. A large value set would make a single record of the transaction log too large, for example larger than the default maximum message size of 1 MB of Kafka, and a bulk load would store its codes once per command. So the value sets of a condition can expand to at most 10,000 codes in total. A condition with more codes fails with a `409 Conflict` and the issue code `too-costly`, like other requests whose costs are limited. Searches, CQL retrieves and `$graph` links aren't limited, because their expanded clauses aren't stored in the transaction log.

### Paging

All pages of a search have to use the same expansion, also if the value set changes or its cached expansion is refreshed while paging. So the expanded clauses of a search are kept in the page store, also for searches issued via GET, and the paging links refer to them by their token. Tokens are derived from the SHA-256 hash of the clauses, so the same clauses share one token. Next to the token, the page id carries the clauses as the client wrote them, so that the self link of every page shows the `in` modifier as given.

### Guards in the Database

The database rejects value sets wherever they show up:

*   **Queries:** The database doesn't support the `in` modifier on token search parameters, so compiling a query with a clause that still holds a value set fails with an unsupported anomaly. The modifier is rejected when the values of the clause are compiled, not when the modifier is validated, so that lenient compilation, which drops clauses with invalid modifiers, doesn't drop the clause and return too many resources.
*   **Transactions:** `d/transact` rejects the `create` and `conditional-delete` commands whose clauses hold a value set, before anything is written to the resource store or the transaction log.
*   **Indexing:** Earlier versions of Blaze expanded value sets while indexing, so the transaction log can still contain commands whose clauses hold a value set. Indexing such a transaction fails the node (see [Node Failure](#node-failure)) with a message naming the `t` of the transaction and the value set.

## RocksDB Details

RocksDB is used for all three databases (index, transaction, and resource) in the standalone storage variant, and for the index database in the distributed variant.

## WAL Sync Strategy

RocksDB uses a Write-Ahead Log (WAL) to enable recovery of unflushed memtables after a crash. WAL writes can be configured as either synced or unsynced. In unsynced mode, writes go only to the OS page cache, and the OS determines when to persist them to disk. This mode risks data loss in the event of a server crash.

Blaze enables WAL sync for the transaction and resource databases in standalone mode to ensure durability. WAL sync is disabled for the index database to optimize write performance. If writes to the index database are lost due to a crash, Blaze automatically re-indexes the missing transactions on the next startup. This design is safe because Blaze treats the transaction database as an application-level WAL. The transaction and resource databases together contain all data needed to reconstruct the index database.   

[1]: <https://www.datomic.com>
[2]: <https://xtdb.com>
[3]: <https://en.wikipedia.org/wiki/Persistent_data_structure>
[4]: <https://en.wikipedia.org/wiki/Copy-on-write>
[5]: <https://www.mongodb.com>
[6]: <https://www.hl7.org/fhir/search.html#token>
[7]: <https://en.wikipedia.org/wiki/MurmurHash>
