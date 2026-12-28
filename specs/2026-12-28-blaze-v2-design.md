# Blaze v2: Core Storage Redesign and Patient Sharding

- Start Date: 2026-12-28
- Status: Proposed
- Issues: #3644

## Summary

Blaze v2 replaces the storage layer. Every resource gets a fixed-width internal id that takes the place of the logical id in all index keys. A single RocksDB database per node holds the indices and the resource bodies and is authoritative, while the transaction log only keeps recent transactions. A write-time rewrite stage resolves references on every node in the same way and makes conditional references and conditional updates possible. The heavy data, bodies and most indices, is sharded by patient compartment, so that storage capacity and CQL throughput grow with the number of nodes, while identity, version metadata and transaction order stay global. Standalone is the cluster with one node and one shard, running the same code. A network protocol, state sync, migrates v1 databases, lets nodes join and moves shards.

## Motivation

Today every Blaze index key (and every search-param index value) carries the FHIR **logical id** as a variable-length byte string up to 64 chars. A meaningful share of real deployments use SHA-256-hex (64 random chars) as the id. This is the worst case for RocksDB on three fronts simultaneously: maximum key size, no prefix locality (ids are uncorrelated), and degraded bloom-filter selectivity.

The content-hash–keyed resource store was inherited from XTDB's immutable-document model. With conditional references and conditional updates (planned for v2), Blaze must rewrite resource bodies at write time, so the "content is immutable, deduplicates naturally" assumption no longer holds. The hash is random (bad for KV locality) and yields no realistic dedup across `(type, id)` pairs.

A distributed deployment has a second problem. Every node applies every transaction in full and indexes every resource, so every node holds the complete database. That bounds a deployment's resource count by what fits on one machine, and it caps CQL aggregate throughput at one JVM's parallelism budget regardless of cluster size.

The third problem is the unbounded, immutable transaction log. Blaze processes personal data, data subjects have a right to erasure, and a log that keeps every command forever makes true deletion impossible.

### Goals

* Index keys have a fixed width wherever they carry a resource id. The total on-disk size shrinks by at least 30 % for deployments with SHA-256-hex ids, and point-read latency improves by at least 20 %, both compared to v1.
* Conditional references and conditional updates work, with the same outcome on every node.
* Deleting a history and purging a patient remove the resource content for good, once the retention window of the transaction log has passed.
* A deployment needs no Cassandra. State is in one RocksDB database per node. The transaction log stays pluggable (local in-memory and Kafka).
* Each node holds only a partition of `:patient-scoped` data; the cluster's bodies and search/compartment/reference indices are split by patient compartment.
* Compartment-scoped reads (`Patient/{X}/...`, single-patient CQL evaluation) run fully on one shard with no inter-node RPC for the query itself.
* CQL aggregate queries over a patient population evaluate per-shard in parallel; coordinator aggregates partial results.
* Replication factor `R ≥ 1` per shard; loss of a single node never loses a shard.
* Online shard moves between existing nodes; shard count is fixed at deploy.
* Global transaction order, atomic cross-compartment transactions, and deterministic apply across nodes are preserved.
* Standalone and distributed deployments run the same code path, with standalone as the single-shard case.
* A v1 database is migrated with its full version history, while v1 keeps serving production traffic.

### Non-Goals

* On-disk compatibility with v1 and replay of a v1 transaction log. v2 is a clean break, and the v2 command vocabulary is free to differ from v1.
* Horizontal write-throughput scaling. The single-partition tx-log remains the apply ceiling.
* Sharding the tx-log itself.
* Cross-datacenter / geo-replication (out of scope; can be layered later).
* Online change of the total shard count `N` (would require re-minting; deliberately excluded).
* Rack-aware / zone-aware replica placement in the first version of sharding (see [Future Work](#future-work)).

## Usage

### Choosing a Topology

`M=1, N=1, R=1` is the default standalone topology — degenerate single-shard with the same code path as a distributed cluster. The shard-id prefix is `0x0000`, or `0xFFFF` for `:global-replicated`-class resources; partition→node table has one entry; multi-shard query paths are exercised but trivially.

Operators expecting growth deploy standalone with `N=256, R=1` and the same code; later adding nodes runs shard-moves to redistribute. Operators who know they will stay standalone keep `N=1` for zero overhead.

The standalone variant uses the in-memory tx-log; no Kafka, no `BlobStore`, no cluster channel listening. The `cluster-server` module is built but listens only if `CLUSTER_BIND_ADDR` is configured.

### Migrating from v1

  1. Start a fresh v2 node (empty DB).
  2. `POST /__admin/mode/migration?source=https://v1/fhir`. v2 begins syncing.
  3. v2 continuously syncs. Operator polls `GET /__admin/mode` to monitor progress; reads from v2 freely (test queries, disk-usage checks, etc.). v1 keeps serving production traffic.
  4. When ready to cut over: stop writes to v1 by whatever means appropriate (load-balancer change, shutdown, or — if/when v1 gains it — an explicit v1 read-only flag).
  5. Wait for `in_sync = true` on the mode endpoint of v2.
  6. `POST /__admin/mode/live`. Precondition check (`imported_t == source_current_t`) succeeds; node transitions to live.
  7. Point client traffic at v2.
  Verify counts via `TypeStats` / `SystemStats` and a sampled `_history` audit before cutover.

### Joining and Rejoining a Cluster

- **v2 node join / rejoin**: start the new node (empty DB); `POST /__admin/mode/joining?source=https://peer/fhir`. The node syncs from the peer (peer serves directly off the live DB with native internal ids on the wire — no minting). The node refuses reads and writes throughout. On reaching `in_sync = true`, the node auto-transitions to `:live` and begins normal db sync from the cluster's tx log.

How this works for a node that owns only some shards is open, see [Q15](#q15-bootstrap-of-a-node-in-a-sharded-cluster).

### Adding a Node

1. Operator starts node `N+1` with cluster CA. Node enters `:joining`.
2. `N+1` reads `ClusterConfig` from any existing node.
3. Operator issues shard-moves giving `N+1` ownership of shards.
4. As each shard arrives, `N+1` marks it `:owned`.
5. Once all assigned shards are owned, operator transitions `N+1` to `:live`.

### Removing a Node

1. Operator calls `/__admin/mode/draining` on the node.
2. New writes for its owned shards are rejected; coordinators re-pick another replica.
3. For each owned shard, operator triggers a move to another node.
4. Once all shards are released, the node can be shut down.

### Reading Your Own Writes

A client that writes and reads through the same node always sees its own writes. A client that may reach different nodes sends the `t` of its last write, which it knows from the `ETag`, back with its reads:

```http
GET /fhir/Observation?patient=0
Prefer: blaze-min-t=4711
```

The details are in [Read Consistency](#read-consistency).

### Configuration

New environment variables of the cluster channel:

```
CLUSTER_BIND_ADDR        host:port for the cluster server (default 0.0.0.0:9080)
CLUSTER_TLS_CERT         path to this node's cluster cert
CLUSTER_TLS_KEY          path to this node's cluster key
CLUSTER_TLS_CA           path to the cluster CA cert
CLUSTER_CLIENT_TIMEOUT   client-side per-stream idle timeout (ISO-8601 duration, e.g. PT30S)
```

* `READ_CONSISTENCY`: `local` (default) or `strong`, see [Strong mode](#strong-mode).
* `MAX_READ_STALENESS`: an ISO-8601 duration, e.g. `PT10S`, see [Staleness watchdog](#staleness-watchdog).
* The `BlobStore` gets its S3 endpoint, bucket and credentials. The Cassandra variables of the resource store go away.
* The Kafka topic setting `max.message.bytes` determines which bodies are sent inline, so there is no Blaze setting for it.

## Design

### Overview

Blaze v2 consists of these parts:

1. A fixed-width **internal resource id** that replaces the logical id inside every index key, and is used as the internal handle in the join/compartment/search plumbing.
2. A write-time **rewrite stage** that resolves bundle-internal placeholders, conditional references, and conditional updates before indexing.
3. A unified **per-node RocksDB Index DB** that also holds resource bodies, in a dedicated `Resource` column family keyed by `(shard-id, internal-id, num-changes)`. The content hash is dropped as a key and the separate resource-store module goes away.
4. A **WAL-style transaction log** with bounded retention. The index is authoritative; the log is no longer a recovery mechanism. Standalone deployments use an in-memory log only. Bounded retention is also a hard requirement for GDPR compliance: `delete-history` / `patient-purge` remove bodies from the index, and the log must age out the originating commands within the retention window for that deletion to be effective.
5. A **single inline-or-spill transport mechanism** for shipping commands and bodies from submitter to apply, with an optional S3-compatible `BlobStore` for overflow in Kafka deployments.
6. **Patient sharding**, which partitions the heavy data (bodies and most indices) across nodes by patient compartment. Each node holds a slice of the cluster's resources and answers compartment-scoped queries (`Patient/{X}/$everything`, FHIR compartment search, CQL `Patient`-context evaluation) for its shards. CQL aggregate queries that walk a patient population fan out across shards and run in parallel; the coordinator joins partial results. Metadata and identity stay globally replicated, so routing, identity, and version-at-`t` lookups remain single-CF reads on any node.
7. A **state sync** protocol for bootstrap and for shard moves. Both v1 → v2 migration and late-joining v2 nodes that fell behind the tx-log retention window go through it. It's implemented by both v1 and v2 servers.

Every sharded CF carries a 2-byte `shard-id` prefix, and `ResourceAsOf` / `TypeAsOf` / `SystemAsOf` values carry a 2-byte `shard-id` field recording each version's owner shard. The same code path serves standalone and sharded deployments, with `N=1` as the single-shard case.

The design still has contradictions and gaps. They are collected under [Open Questions](#open-questions) and linked from the sections they concern.

### Topology

A v2 cluster is parameterised by three numbers:

- **`M`** — number of physical nodes. Each node runs a full v2 server process.
- **`N`** — number of logical shards, fixed at cluster creation. `N` is an operator choice; the suggested defaults are `N=1` for the standalone variant and `N=256` for the distributed variant. `N` is never changed after deploy — that constraint is what lets the storage layer treat per-version `shard-id` placement as immutable and what lets internal-id minting stay deterministic without re-mapping.
- **`R`** — replication factor (default `2`). Each shard is owned by exactly `R` distinct nodes. The topology must satisfy `M ≥ R`.

Sharding is meaningful when `M > R`; at `M = R` every shard lives on every node and the deployment is functionally equivalent to a single-instance v2 with replication. The standalone variant uses `M = 1, R = 1, N ∈ {1, 256}` — see [Choosing a Topology](#choosing-a-topology).

Every node has two classes of column-family data:

| Class               | Definition                                                                                 | Storage cost per node                                      |
|---------------------|--------------------------------------------------------------------------------------------|------------------------------------------------------------|
| Sharded             | Per-shard data (bodies + per-version sharded indices) for the shards this node owns        | `~(R/M)` of cluster heavy data                             |
| Globally replicated | Identity, version metadata, transaction success, cluster config — everything on every node | Full content; ~100–150 GB for billion-resource deployments |

Constants like the `tid` table and the placement table live in source code, not in any CF. The class of every CF is listed in [CF Placement Classes](#cf-placement-classes).

There is no dedicated coordinator role. Any node accepts FHIR requests over the public port and acts as coordinator for that request; the load balancer can spread incoming traffic uniformly without shard-awareness. Inter-node traffic runs on a separate [cluster channel](#cluster-channel) with its own port and security policy.

The partition→node assignment lives in a globally replicated `ClusterConfig` CF (see [Cluster Operations](#cluster-operations)).

### Resource Type ID (tid)

The 4-byte murmur3 hash of the type name used today is replaced by a **2-byte densely-assigned type id**. The mapping `type-name ↔ tid` lives as a static table in code (`modules/db/src/blaze/db/impl/codec/tid.clj`), seeded with all R4 resource types in alphabetical order. New types introduced by R5, R6, etc. are appended to the table; existing entries are immutable and never reused. 2 bytes accommodates 65 535 types (R4 ships ~150).

Effect across the schema: every index key that today carries a `c-hash`-style 4-byte `tid` carries a 2-byte `tid` in v2. Hash-collision concerns disappear. Type-prefix scans get a denser, more compressible prefix. The `tid` function in `modules/db/src/blaze/db/impl/codec.clj` is rewritten as a table lookup; callers stay the same.

The same principle could be applied to the 4-byte `c-hash` of search parameter codes (which are also a finite, enumerable set per FHIR version). v2 keeps `c-hash` at 4 bytes for now — the search-parameter set is larger and less stable across IGs/extensions, and the win is smaller. Marked as a follow-up.

### Transaction Timestamp (t) Encoding

The logical transaction timestamp `t` — a monotonically increasing per-cluster counter assigned at **submission** (the Kafka record offset on the `blaze-tx` topic in the distributed variant; the equivalent in-memory submission counter in standalone) — uses **44 bits** of value range. In memory `t` is a Java `long`; on disk, wherever `t` or `t-desc` appears as a key or value field, it is stored byte-aligned as **6 bytes** (big-endian, unsigned). v1 used 8 bytes. `t` is assigned to every submitted transaction, including those that later land in `TxError`; it is not contingent on successful apply.

**Range.** 2^44 ≈ 1.76 × 10^13 transactions. Sustained-rate horizons:

| Sustained rate                                                                   | Horizon      |
|----------------------------------------------------------------------------------|--------------|
| 100 tx/s (typical today)                                                         | ~5 580 years |
| 1 000 tx/s (today's serial-apply ceiling)                                        | ~558 years   |
| 10 000 tx/s (realistic per-Kafka-partition OLTP ceiling for FHIR-sized payloads) | ~56 years    |

44 bits comfortably covers any plausible Blaze deployment — including a future OLTP-style operating mode in which the apply loop is parallelised and submission throughput rises by an order of magnitude — without a second schema upgrade. The 4 bits between 44 and the byte-aligned 48 are unused on disk; in memory they are simply the high bits of the `long`, always zero.

**Reach across the schema.** Every key or value that v1 carries as 8-byte `t` or `t-desc` narrows by 2 bytes in v2:

- `ResourceAsOf`, `TypeAsOf`, `SystemAsOf` keys (`t-desc` component) and their `purged-at?` value field.
- `PatientLastChange` key (`t-desc` component).
- `TxSuccess`, `TxError` keys (sole `t` component).
- `TByInstant` value (`t`).
- `TypeStats` and `SystemStats` keys (`t` component).

For history- and time-ordered indices that every `_history`, `vread`, and CQL-cohort path reads, this is a 2-byte saving on every entry — meaningful at the volumes those CFs reach.

**Coupling to the internal id.** The same 44-bit `t` is bit-packed into the high bits of the 8-byte internal id (see [Internal ID Format](#internal-id-format)) so intra-transaction locality is preserved and the internal id never needs to widen beyond a `long`. The internal id itself is treated as opaque elsewhere: no code path decodes `t` out of an id at read or query time. The authoritative `t` for any row is the row's own `t` field; the embedding inside the id is a locality and uniqueness mechanism, not a public encoding.

**Overflow.** Approaching 2^44 is a non-event in practice, but the apply loop checks for it: a transaction whose assigned `t` would overflow fails with an `:cognitect.anomalies/conflict` anomaly recorded in `TxError`. No silent wraparound. The error is terminal.

### Internal ID Format

8 bytes — a Java `long` in memory, big-endian on disk. The 64 bits are partitioned at allocation time as:

- **High 44 bits — `t`**: the transaction timestamp at which the id was **first allocated**, same value-space as defined under [Transaction Timestamp (t) Encoding](#transaction-timestamp-t-encoding). Placing `t` in the high bits makes the long's natural numeric order coincide with `(t, counter)` order, which is what every internal-id-keyed CF needs for intra-transaction locality.
- **Low 20 bits — counter**: per-transaction allocation counter starting at 0 within each transaction. 2^20 ≈ 1.05 M allocations per transaction — around 15× the largest practical FHIR bundle and well above any operational bulk-import size.

The bit layout is an internal property of how new ids are minted; **the id is treated as opaque thereafter**. No code path decodes `t` or the counter out of an internal id at read or query time. The authoritative `t` for any version is the `t` field of the relevant `*AsOf` row; the embedding inside the id only ensures uniqueness and locality.

**Properties:**

- **Globally unique** across all resource types — the type is not encoded into the id; types are carried separately as `tid` where type-prefixed scans matter.
- **Stable for the lifetime of a resource** — assigned once, never reassigned, never reused. All versions of a resource share the same internal id.
- **Locality** — resources written in the same transaction are contiguous in internal-id order; successive transactions are contiguous in turn. This is near-ideal for RocksDB block compression, bloom filters, and bulk-load scans. The locality comes from the bit layout but the layout is never decoded at runtime — only the resulting numeric order is observed.
- The high-bit `t` value inside an id encodes **first-sight** time, not creation time: for an id allocated as a phantom for an unresolved reference, the actual create transaction is later. Since the id is opaque thereafter, this is never read; creation time is read from `ResourceAsOf`.

### Logical ↔ Internal Mapping (Allocate-on-First-Sight)

Two new column families, written as a symmetric pair in a single `WriteBatch` at allocation time:

| CF                      | Key                               | Value                              |
|-------------------------|-----------------------------------|------------------------------------|
| `LogicalIdToInternalId` | `tid (2), logical-id-bytes (≤64)` | `internal-id (8)`                  |
| `InternalIdToLogicalId` | `internal-id (8)`                 | `tid (2), logical-id-bytes (≤64)`  |

`InternalIdToLogicalId` is the authoritative mapping from an `internal-id` to its `(tid, logical-id)` — resource identity, not anything per-version. It is one entry per resource, written once at first allocation and never updated; identity is stable for the lifetime of the resource, same lifetime semantics as `LogicalIdToInternalId`. The CF is on every read path because field elision strips `id` (and `resourceType`) from the stored body — there is no fallback of "decode the body and read `.id`". It also covers cases where no body is available at all: delete tombstones never had one, and `delete-history` / `patient-purge` can remove every body-bearing version while leaving metadata rows that still need to render as `Type/id` in `_history`. `tid` is carried in the value so that callers holding only an `internal-id` — chiefly reference rendering during body materialization, where every target's `(type, logical-id)` is needed — can resolve to `(tid, logical-id)` in a single point read, without a `ResourceAsOf` seek whose `num-changes` / `op` / `purged-at?` would be discarded.

Cost: roughly the same order of magnitude as `LogicalIdToInternalId` itself — on the order of ~25 GB on disk for 1 B resources after compression for SHA-256-hex id deployments, materially less for shorter ids. Easily covered by the v2 shrinkage of `ResourceAsOf` and the search-param indices.

#### Canonical Allocation Order

To guarantee identical internal-id assignment across nodes without exchanging messages or relying on a refs list in the tx command, allocation is **sort-based**, not walk-based. Traversal of parsed bodies can use any order (including Clojure map iteration, which is not portable across JVMs and not stable across `PersistentArrayMap`/`PersistentHashMap` representations); only the final allocation order needs to be canonical.

For each transaction, applying nodes execute:

1. **Process commands in tx-submitted order** to determine each command's `(tid, logical-id)` target. For `conditional-delete` and conditional updates, resolve the search against `db(t-1) ∪ {targets already determined for earlier commands in this transaction}`. Resolution outcomes are deterministic (set-membership, exactly-one), so every node arrives at the same target set.
2. **Run the rewrite stage** on each body in command order: bundle-internal placeholder substitution, then conditional reference resolution against the same augmented db view as step 1. Substitution mutates a value at a fixed location; traversal order is irrelevant.
3. **Collect the set of `(tid, logical-id)` pairs** that appear as either command targets or as the target of any FHIR `Reference` element inside any rewritten body. Traversal of the parsed body (Clojure data) may be in any order — we only collect a set.
4. **Sort newly-appearing pairs** (those not already in `LogicalIdToInternalId`) by raw `(tid-bytes, logical-id-bytes)` ascending. This sort is the canonical order; it depends only on byte content, not on any in-memory representation.
5. **Allocate** internal ids in sorted order, advancing the per-transaction counter from 0 upward, and write each new pair to both `LogicalIdToInternalId` and `InternalIdToLogicalId` together with the rest of the transaction's tx-index `WriteBatch` — committed before the final `TxSuccess` `WriteBatch` (see [Apply-Time Mechanics](../docs/implementation/database.md#apply-time-mechanics)).

**Properties:**

- Every node sees the same set of new pairs (steps 1–3 are deterministic), sorts them by the same total order (step 4), and advances the same counter in the same order (step 5). Identical mapping on every node.
- The submitting node does **not** need to compute or carry a refs list. The v1 `:refs` field on commands is **removed** in v2 — references are derived from the rewritten body at apply time, and referential-integrity verification uses the same derived list.
- Mutual references inside the same transaction are well-defined because the full `(tid, logical-id)` set is collected before any allocation. Phantom ids (refs whose target doesn't exist) are allocated by the same mechanism — they're just pairs in the set.
- Locality is preserved within practical limits: all ids allocated by one transaction share the same high-44-bit `t` prefix (top 6 bytes of the internal-id long), so they cluster regardless of intra-transaction order.

#### Allocation Invariants

- Both CFs are **append-only**: never garbage-collected, never invalidated by `delete`, `delete-history`, or `patient-purge`. A future re-create of the same logical id reuses the same internal id, keeping audit/provenance references consistent.
- **Phantom ids** (allocated for a reference whose target is absent under ref-integrity-off) are allocated in step 5 and never need a backfill; if the target resource is later created, the mapping already has its id.
- **Mutual references inside the same transaction** are well-defined because the full set of pairs is collected in step 3 before any allocation.
- `InternalIdToLogicalId` is the **authoritative source** for the logical id of any allocated internal id. Callers (e.g. `_history` rendering of delete tombstones, CQL `Resource.id` access without body materialization, state-sync stream of all-purged resources) read it directly rather than relying on body presence.

Open: ids for phantoms on nodes bootstrapped by state sync ([Q3](#q3-ids-of-phantoms-in-state-sync)) and the logical ids of purged patients ([Q20](#q20-erasure-of-logical-ids)).

#### In-memory caches

Both mapping CFs sit behind a JVM-resident cache (Caffeine), one per direction. The CFs' properties make these caches unusually well-suited:

- **Heavy access skew.** Reference targets follow a power law: every `Observation` / `Encounter` / `Condition` / `MedicationRequest` resolves to the same handful of `Patient`s in scope; `medicationReference` resolves to a small set of `Medication` resources used thousands of times each; a small number of `Organization`s back most other things. The same skew applies in both directions — at apply time the rewrite stage looks up `(tid, logical-id) → internal-id` on every body reference; at read time materialization looks up `internal-id → (tid, logical-id)` on every body reference. A cache holding the popular 0.1–1% of resources absorbs the bulk of lookups in both cases.
- **Append-only, no invalidation.** Entries are immutable for the lifetime of the resource — load on miss, evict by size policy, never invalidate. No coordination with the apply loop is needed.
- **Tiny entries.** ~10 bytes payload per entry (`tid 2 + logical-id ≤ 64`, or 8 bytes the other way). A cache sized for 1M entries fits comfortably under 200 MB of heap and, given the access skew, typically delivers > 95% hit ratio.
- **Latency gap below the cache.** Even on a RocksDB block-cache hit, a lookup costs block-cache lock + binary search + JNI roundtrip + Java byte allocation + decode. A JVM cache holding the already-decoded value is a `ConcurrentHashMap` lookup — nanoseconds vs microseconds. For resources that materialize with many references (`Bundle`, `Composition`, `Encounter`), the per-resource fan-out makes this gap visible end-to-end.

Composition with the other caches:

- The **materialized-resource cache** absorbs hot resource reads end-to-end — no mapping-CF lookup happens at all on a hit.
- The `InternalIdToLogicalId` cache catches the skew on materialized-cache misses, on `_history` rendering (which doesn't sit behind the materialized cache because it spans many versions), and during CQL cohort materialization.
- The `LogicalIdToInternalId` cache catches the skew on the rewrite-stage write path: bundle-internal placeholder resolution, conditional reference resolution, and per-body reference translation all hit it.
- The RocksDB block cache shared across the metadata CFs (see [Block cache strategy](#block-cache-strategy)) backstops the long tail in both directions.

Each layer earns its keep on a distinct slice of the workload; together they leave very little hot work for the underlying SST blocks.

### Placement

Every resource type is classified once, from FHIR's `CompartmentDefinition/patient` augmented with operational judgement on multi-compartment-by-design types. The classification lives as a static table in `modules/db/src/blaze/db/impl/codec/placement.clj`, committed alongside the type table.

| Class                | Examples                                                                                                                                                               | Placement rule                                                           |
|----------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------|--------------------------------------------------------------------------|
| `:patient-root`      | `Patient`                                                                                                                                                              | `shard(this-version.logical-id)` — the patient is in its own compartment |
| `:patient-scoped`    | `Observation`, `Condition`, `Encounter`, `MedicationRequest`, `Procedure`, ...                                                                                         | `shard(primary-subject.logical-id)` from this version's body             |
| `:global-replicated` | `Practitioner`, `Organization`, `Medication`, `ValueSet`, `CodeSystem`, `Library`, `Measure`, `Communication`, `AuditEvent`, `Provenance`, `Composition`, `Group`, ... | Every node                                                               |

`:global-replicated` covers two distinct cases:

- **Reference data types** (Practitioner, Organization, Medication, ValueSet, ...) — small in volume, referenced by every clinical resource, kept everywhere so reference rendering is always a local lookup.
- **Multi-compartment-by-design types** (Communication, AuditEvent, Provenance, Composition, ...) — types whose patient compartment definition resolves through multiple peer reference paths that routinely point at different patients. Replicating these everywhere avoids the per-instance shard-set complexity of trying to place them on exactly the involved compartments.

#### Per-version placement

Placement is per-version, not per-resource. For each new version `v_n` of a resource, the rewrite stage computes:

```
case type-class of
  :global-replicated:                            shard-id = 0xFFFF (sentinel for "everywhere")
  :patient-root:                                 shard-id = shard(v_n.logical-id)
  :patient-scoped, subject resolves to Patient:  shard-id = shard(v_n.subject.logical-id)
  :patient-scoped, subject unresolvable:         shard-id = 0xFFFF
```

The shard function is `xxhash64(logical-id-bytes) mod N` — a fast, well-distributed mix; not a cryptographic hash. The input is the *logical* id rather than the internal id because routing decisions at HTTP-request time must be resolvable before any DB read, and the client supplies the logical id.

The shard-id is recorded in the version's `ResourceAsOf` row (see [CF Placement Classes](#cf-placement-classes)). Subsequent versions of the same resource may carry different shard-ids — a subject change or a `Patient/$merge` re-subjects later versions, and those versions land on the new shard while earlier versions remain on the original. Internal-id identity is stable across versions; placement is not.

The shard of versions without a body, like deletes, is open, see [Q11](#q11-shard-of-deleted-versions).

#### Multi-compartment membership within one version

A `:patient-scoped` version can be a compartment member of more than one patient — e.g. an `Observation` with `subject = Patient/A` and `performer = Patient/Y` is in both `A`'s and `Y`'s compartment per FHIR. Under the placement rule above, the version's body lives on `shard(A)` (the primary subject). The compartment indices on `shard(Y)` still hold entries for this version, written by the apply on `Y`'s owner — but a compartment query against `shard(Y)` that materialises this resource will perform a cross-shard body fetch from `shard(A)`. See [Read Pipeline](#read-pipeline).

This is a deliberate trade-off: optimise the common case (primary-subject compartment, fully local) and pay a cross-shard hop for the rare secondary-membership case rather than replicate bodies to every member shard.

#### Subject changes and `Patient/$merge`

A subject change from `A` to `B` at version `v_n`:

- v_{n-1} stays on `shard(A)` (its `ResourceAsOf.shard-id = shard(A)`); its body and indices are on `shard(A)`.
- v_n lands on `shard(B)`; its body and indices are on `shard(B)`.
- v_n's compartment-B index entry is on `shard(B)`. No v_n compartment-A index entry is written (the resource isn't in A's compartment anymore).
- v_{n-1}'s compartment-A index entry remains on `shard(A)` as a historical row. A compartment-A query at `t ≥ T.t` (the change transaction) walks the local index, finds this row with `num-changes = n-1`, validates against the globally-replicated `ResourceAsOf` at query `t` which returns `num-changes = n`, observes the mismatch, and discards it. The same `num-changes` equality filter used to discard stale search-param entries discards stale compartment entries — sharding adds no new read-time logic.

`Patient/$merge` is the same mechanism repeated for every resource in the source compartment: each gets a new version written to `shard(target-patient)`, while the source's historical versions remain on `shard(source-patient)`.

#### Phantom-then-create

The mapping CFs (`LogicalIdToInternalId`, `InternalIdToLogicalId`) are append-only, no `shard-id`. They're written at first allocation (phantom or real). `ResourceAsOf` is written at first real create; the shard is computed at that point. A `:patient-scoped` phantom whose real create later lacks a resolvable subject lands as `shard-id = 0xFFFF` (globally replicated) for its first version; later versions follow their own subject. No special phantom-shard handling.

The `CompartmentResource` key holds no `num-changes`, so the filter described above has nothing to compare there, see [Q10](#q10-stale-entries-of-the-compartmentresource-index).

### CF Placement Classes

Every CF is one of two placement classes. The class determines where rows physically live and whether keys carry a `shard-id` prefix. In the standalone variant the classes degenerate but the layout is the same.

| Class               | Stored where                        | Key prefix       | Apply pattern                                                |
|---------------------|-------------------------------------|------------------|---------------------------------------------------------------|
| **Global**          | Every node, full content            | No `shard-id`    | Layer 2 (tx-index) on every node; identical content cluster-wide |
| **Sharded**         | Owners of the relevant shard only   | 2-byte `shard-id` prefix on every key | Layer 1 (per-resource) only on the owning node(s) |

- **Global** CFs: `LogicalIdToInternalId`, `InternalIdToLogicalId`, `ResourceAsOf`, `TypeAsOf`, `SystemAsOf`, `TxSuccess`, `TxError`, `TByInstant`, `TypeStats`, `SystemStats`, `ClusterConfig`.
- **Sharded** CFs: `Resource`, `Base64BinaryValue`, `SearchParamValueResource`, `ResourceSearchParamValue`, `CompartmentResource`, `CompartmentSearchParamValueResource`, `PatientLastChange`, `ResourceReference`, `ReferenceResource`.

Constants live outside the CF system: the `tid` table at `modules/db/src/blaze/db/impl/codec/tid.clj` and the placement table at `modules/db/src/blaze/db/impl/codec/placement.clj` are Clojure namespaces compiled into the binary. Where the zstd dictionary comes from is stated differently in the drafts, see [Q7](#q7-origin-of-the-zstd-dictionary).

For sharded CFs, the `shard-id` is the row's **anchor shard** — the owner of the version (for `Resource`, `Base64BinaryValue`, the per-version sharded indices, and forward references), the compartment patient's shard (for compartment indices), the patient's own shard (for `PatientLastChange`), or the reference target's owner shard (for reverse references). A `:global-replicated`-class resource (e.g., a `Practitioner`, or a `:patient-scoped` version whose subject doesn't resolve) carries `shard-id = 0xFFFF` and is written on every node.

`shard-id` placement is **per-version, not per-resource**. Subsequent versions of the same resource may carry different `shard-id` values — a subject change or a `Patient/$merge` re-subjects later versions to a different patient and lands those versions on the new shard. The `shard-id` for the version-at-`t` is read from `ResourceAsOf.value`. See [Placement](#placement) for the full placement rule, the `:patient-root` / `:patient-scoped` / `:global-replicated` classification, and the per-version locality invariant.

What `shard-id` anchors per sharded CF:

| CF                                                                                      | `shard-id` anchor                                                                                                        |
|-----------------------------------------------------------------------------------------|--------------------------------------------------------------------------------------------------------------------------|
| `Resource`, `SearchParamValueResource`, `ResourceSearchParamValue`, `ResourceReference` | The version's owner (`shard(this-version.primary-subject)` per the placement rule)                                       |
| `CompartmentResource`, `CompartmentSearchParamValueResource`                            | The compartment patient's shard. A version that's a member of K patient compartments writes K rows, one per member shard |
| `PatientLastChange`                                                                     | The patient's own shard                                                                                                  |
| `ReferenceResource`                                                                     | The target's owner shard                                                                                                 |

What happens to reverse references if the owner of the target changes or isn't known yet is open, see [Q12](#q12-reverse-references-of-targets-without-a-stable-shard).

#### Why the shard-id prefix

Operational: shard moves and per-shard state-sync need to identify a shard's rows as a contiguous range. With the prefix:

- Moving shard 42 = range scan on `[42, 43)` for each sharded CF, stream to target, `RangeDelete([42, 43))` to clean up. Linear in shard 42's data, contiguous on disk.
- Without the prefix, internal-ids from different shards interleave (the shard hash distributes uniformly across the internal-id keyspace). Moving a shard would require full-CF iteration plus per-row shard lookup.

The shard-id width is 2 bytes for future-proofing (max `N = 65535`); up to 1024 shards are expected in practice. RocksDB prefix-shared block encoding amortises most of the 2-byte cost across rows of the same shard; realistic SST inflation is ≤ 1%.

### Index Layout

| Index                               | v1 Key                                                                               | v2 Key                                                                                             | v1 Value                                                     | v2 Value                                           | Notes                                                                                                                                        |
|-------------------------------------|--------------------------------------------------------------------------------------|----------------------------------------------------------------------------------------------------|--------------------------------------------------------------|----------------------------------------------------|----------------------------------------------------------------------------------------------------------------------------------------------|
| ResourceAsOf                        | `tid (4), id (≤64), t (8)`                                                           | `internal-id (8), t-desc (6)`                                                                                  | `content-hash (32), num-changes (7), op (1), purged-at? (8)` | `tid (2), num-changes (4), op (1), shard-id (2), purged-at? (6)` | `tid` moves from key to value; `content-hash` dropped; `shard-id` records this version's owner shard                          |
| TypeAsOf                            | `tid (4), t (8), id (≤64)`                                                           | `tid (2), t-desc (6), internal-id (8)`                                                                         | `content-hash (32), num-changes (7), op (1), purged-at? (8)` | `num-changes (4), op (1), shard-id (2), purged-at? (6)`          | `tid` already in key, dropped from value; type history in t order; `shard-id` records this version's owner shard              |
| SystemAsOf                          | `t (8), tid (4), id (≤64)`                                                           | `t-desc (6), tid (2), internal-id (8)`                                                                         | `content-hash (32), num-changes (7), op (1), purged-at? (8)` | `num-changes (4), op (1), shard-id (2), purged-at? (6)`          | `tid` already in key, dropped from value; system-wide history in t order; `shard-id` records this version's owner shard       |
| PatientLastChange                   | `patient-id (≤64), t-desc (8)`                                                       | `shard-id (2), patient-internal-id (8), t-desc (6)`                                                            | empty                                                        | empty                                              | Fixed-width key prefix; sharded by patient                                                                                                   |
| SearchParamValueResource            | `c-hash (4), tid (4), value (var), id (≤64), hash-prefix (4)`                        | `shard-id (2), c-hash (4), tid (2), value (var), internal-id (8), num-changes (4)`                             | empty                                                        | empty                                              | **Non-reference params only.** Random `hash-prefix` replaced by dense, ordered `num-changes`; sharded by version owner                       |
| ResourceSearchParamValue            | `tid (4), id (≤64), hash-prefix (4), c-hash (4), value (var)`                        | `shard-id (2), tid (2), internal-id (8), num-changes (4), c-hash (4), value (var)`                             | empty                                                        | empty                                              | **Non-reference params only.** Same substitution; sharded by version owner                                                                   |
| ResourceReference (new)             | —                                                                                    | `shard-id (2), internal-id (8), num-changes (4), c-hash (4), target-tid (2), target-internal-id (8)`           | —                                                            | empty                                              | Forward: this version references that target via search param `c-hash`. `target-tid` retained for typed-modifier filtering; sharded by source's owner |
| ReferenceResource (new)             | —                                                                                    | `shard-id (2), target-internal-id (8), c-hash (4), tid (2), internal-id (8), num-changes (4)`                  | —                                                            | empty                                              | Reverse: this target is referenced by that source version via search param `c-hash`. Source `tid` retained for typed `_revinclude` filtering; sharded by target's owner |
| CompartmentResource                 | `c-hash (4), comp-id (≤64), tid (4), id (≤64)`                                       | `shard-id (2), c-hash (4), comp-internal-id (8), tid (2), internal-id (8)`                                     | empty                                                        | empty                                              | Both ids become internal; sharded by compartment patient                                                                                     |
| CompartmentSearchParamValueResource | `c-hash (4), comp-id (≤64), sp (4), tid (4), value (var), id (≤64), hash-prefix (4)` | `shard-id (2), c-hash (4), comp-internal-id (8), sp (4), tid (2), value (var), internal-id (8), num-changes (4)` | empty                                                        | empty                                              | Same; sharded by compartment patient                                                                                                         |
| TxSuccess                           | `t (8)`                                                                              | `t (6)`                                                                                            | tx metadata (instant, …)                                     | tx metadata (instant, …)                           | Key narrowed; value unchanged                                                                                                                |
| TxError                             | `t (8)`                                                                              | `t (6)`                                                                                            | error details                                                | error details                                      | Key narrowed; value unchanged                                                                                                                |
| TByInstant                          | `instant`                                                                            | `instant`                                                                                          | `t (8)`                                                      | `t (6)`                                            | Value narrowed                                                                                                                               |
| TypeStats | `tid (4), t (8)` | `tid (2), t (6)` | total, num-changes | total, num-changes | Key narrowed; value unchanged |
| SystemStats | `t (8)` | `t (6)` | total, num-changes | total, num-changes | Key narrowed; value unchanged |
| ClusterConfig (new) | — | config-key | — | partition→node assignment + version counter; node registry | See [`ClusterConfig`](#clusterconfig) |
| LogicalIdToInternalId (new)         | —                                                                                    | `tid (2), logical-id (≤64)`                                                                        | —                                                            | `internal-id (8)`                                  | Allocate-on-first-sight mapping                                                                                                              |
| InternalIdToLogicalId (new)         | —                                                                                    | `internal-id (8)`                                                                                  | —                                                            | `tid (2), logical-id (≤64)`                        | Reverse of the above; one entry per resource. Source of truth for `(tid, logical-id)` when body is unavailable (delete tombstone, all-purged history) and for single-point-read reference rendering during body materialization |
| Resource (new CF in Index DB)       | `sha256 (32)` *(separate DB in v1)*                                                  | `shard-id (2), internal-id (8), num-changes (4)`                                                   | CBOR body                                                    | CBOR body with field elision + internal-id refs    | Body storage collapsed into the Index DB as the `Resource` CF; zstd + trained dictionary; no block cache; sharded by version owner. See [Resource Storage](#resource-storage) |
| Base64BinaryValue (new CF in Index DB) | —                                                                                 | `shard-id (2), internal-id (8), content-hash (16)`                                                 | —                                                            | raw `base64Binary` bytes (CBOR byte string)        | Large `base64Binary` payloads extracted from the body; content-hash keyed for cross-version dedup; BlobDB, no dictionary, no block cache; sharded by version owner. See [Large primitive values](#large-primitive-values-base64binaryvalue-cf) |

Summed sizes per entry, in bytes. `id` / `patient-id` / `comp-id` are FHIR logical ids (≤ 64 bytes); `value` is the search-parameter value (variable). v2 keys are fixed-width wherever ids appear.

| Index                               | v1 Key                                    | v2 Key                | v1 Value          | v2 Value          |
|-------------------------------------|-------------------------------------------|-----------------------|-------------------|-------------------|
| ResourceAsOf                        | 12 + id (≤ 76)                            | 14                    | 40 (+8 if purged) | 9 (+6 if purged)  |
| TypeAsOf                            | 12 + id (≤ 76)                            | 16                    | 40 (+8 if purged) | 7 (+6 if purged)  |
| SystemAsOf                          | 12 + id (≤ 76)                            | 16                    | 40 (+8 if purged) | 7 (+6 if purged)  |
| PatientLastChange                   | 8 + patient-id (≤ 72)                     | 16                    | 0                 | 0                 |
| SearchParamValueResource            | 16 + value + id (≤ 80 + value)            | 20 + value            | 0                 | 0                 |
| ResourceSearchParamValue            | 12 + id + value (≤ 76 + value)            | 20 + value            | 0                 | 0                 |
| ResourceReference (new)             | —                                         | 28                    | —                 | 0                 |
| ReferenceResource (new)             | —                                         | 28                    | —                 | 0                 |
| CompartmentResource                 | 8 + comp-id + id (≤ 136)                  | 24                    | 0                 | 0                 |
| CompartmentSearchParamValueResource | 16 + comp-id + value + id (≤ 144 + value) | 32 + value            | 0                 | 0                 |
| TxSuccess                           | 8                                         | 6                     | tx metadata       | tx metadata       |
| TxError                             | 8                                         | 6                     | error details     | error details     |
| TByInstant                          | instant                                   | instant               | 8                 | 6                 |
| TypeStats | 12 | 8 | counters | counters |
| SystemStats | 8 | 6 | counters | counters |
| LogicalIdToInternalId (new)         | —                                         | 2 + logical-id (≤ 66) | —                 | 8                 |
| InternalIdToLogicalId (new)         | —                                         | 8                     | —                 | 2 + logical-id (≤ 66) |
| Resource (CF in Index DB)           | 32                                        | 14                    | CBOR body         | reduced CBOR body |
| Base64BinaryValue (CF in Index DB)  | —                                         | 26                    | —                 | raw value bytes   |

Sharded CFs each gain 2 bytes per key for `shard-id`; `*AsOf` global CFs each gain 2 bytes per value. RocksDB's prefix-shared block encoding absorbs most of the per-row addition — realistic SST inflation is ≤ 1%.

`num-changes` is encoded as a 4-byte big-endian unsigned int (2^32 ≈ 4.3 B versions per resource), well beyond any realistic update frequency including IoT/ETL workloads that PUT the same resource in a tight loop. Overflow returns an `:cognitect.anomalies/conflict` anomaly recorded in `TxError`.

The single-version-id concept in `modules/db/src/blaze/db/impl/index/single_version_id.clj` collapses: it becomes just `num-changes`, no hash component.

### Resource Storage

In v1 the resource store is a separate module with two backends (RocksDB for standalone, Cassandra for distributed) and is independent of the Index DB. That independence was justified by the index being reconstructible from `(resource store + tx log)`: the index DB could run with WAL sync off for write performance, and the resource store could be Cassandra in distributed mode to scale body storage horizontally. Both justifications go away in v2:

- The index is **authoritative** — the index DB is operated durably regardless of the resource store's placement, via the per-transaction Layer-3 sync (see [Write Layers](#write-layers)).
- Cassandra is removed.
- The stored bytes are unusable without `InternalIdToLogicalId` (for reference rendering and elided-field reconstruction) and `TxSuccess` (for `meta.lastUpdated`); the abstraction has stopped earning its boundary.

v2 collapses resource bodies into a **`Resource` column family inside the Index DB**. Standalone goes from three RocksDB instances (index, resource, tx-log) to one — tx-log was already moving in-memory in v2. Per-CF tuning is preserved (the Resource CF has its own block size, compression, and dictionary independent of the metadata CFs).

- v1 key: `sha256 content-hash (32 bytes)`, computed from the CBOR body bytes.
- v2 key: `shard-id (2), internal-id (8), num-changes (4)`, all sourced from the preceding `ResourceAsOf` lookup. In a standalone or single-shard cluster the `shard-id` is `0x0000` (or `0xFFFF` for `:global-replicated`-class resources); in a sharded cluster it places each version on the owner shard derived from that version's primary subject — see [Placement](#placement).

**Why `internal-id` orders the CF, with no type prefix.** Because `internal-id` carries `t` in its high bits (see [Internal ID Format](#internal-id-format)), ordering the CF by `internal-id` orders it by transaction time. Two properties follow that a type-major ordering (a `tid` prefix, clustering all resources of a type together) would forfeit:

- **Creates append at the tail of the keyspace** — the low-write-amplification regime for leveled compaction — even when a single mixed-type bundle writes many resource types at once. A `tid` prefix would turn each such transaction into a full-keyspace scatter (every type's range touched at once), so every memtable flush spans the whole keyspace and overlaps all of L1, multiplying compaction cost on the dominant bulk-import path.
- **Time-ordered body scans stay sequential** — state sync, system bulk export by `t`, and system `_history` all stream bodies in `t` order. A `tid` prefix would scatter these across per-type ranges.

The per-type block compression a `tid` prefix would add is largely already captured by the trained zstd dictionary, which models cross-type FHIR structure globally, and the worst block-pollution source — large `base64Binary` payloads — is already removed to the `Base64BinaryValue` CF. The layout also stays congruent with `ResourceAsOf` (likewise `internal-id`-keyed), so a resolved handle point-reads its body by the same id.

The value is FHIR CBOR body bytes with storage-layer transforms applied at write time and inverted at read time. The transforms are independent of the rewrite stage (which produces the canonical post-rewrite body); they operate on the bytes that body would otherwise serialize to, and never affect command shape, transport encoding, content equality for version dedup, or any index key.

#### Materialization API

The collapse turns the resource store from a swap-points-for-backends abstraction into a node-level service. The boundary between "stored bytes" and "canonical FHIR" stays explicit, but it moves up: the call returns canonical FHIR and takes a small **materialization context** at call time — in practice a reader for `InternalIdToLogicalId` plus a `t → instant` lookup against `TxSuccess`, both of which the caller already has on the db value.

The cache implements the same call shape and caches the **materialized FHIR**. Caching the post-materialization form is the load-bearing choice: elided-field reconstruction is cheap (`num-changes` from the key, one point read into `InternalIdToLogicalId` for `(tid, logical-id)`, one into `TxSuccess` for `lastUpdated`), but **reference rendering** is one `InternalIdToLogicalId` lookup per reference and gets expensive on resources with many references (`Bundle`, `Composition`, `Encounter`, `MedicationRequest`). A cache that stops at the intermediate form would re-pay that fan-out on every hit. Caching the materialized form lets a hot read be a single map lookup.

The cache needs no invalidation: every input to materialization (`InternalIdToLogicalId`, `TxSuccess`) is append-only, so `(internal-id, num-changes) → FHIR` entries are valid for the cache's lifetime. The `:complete` / `:summary` variant from v1 — currently used by the resource cache to hold only the FHIR summary projection of a resource — survives at the cache layer as a shape selector, not as a key component on the underlying Resource CF (only the complete form is on disk).

#### Block cache strategy

The Resource CF runs with **no block cache** (`block_cache = nullptr` on its CF options). v1's reasoning carries over: ordinary FHIR reads (search hits, CQL cohort materialization, single-resource GETs) touch one resource per access, scattered across the keyspace; the temporal locality lives in the materialized-resource cache above, not below. The v2 `(internal-id, num-changes)` clustering does introduce real spatial locality for instance `_history` / `vread` (all versions of one resource contiguous in the CF) and scan-style reads (system/type `_history`, state sync, bulk export by `t`), but for the scan cases OS page cache and RocksDB sequential prefetch do most of the work, and for instance `_history` the working set is small and short-lived. A persistent block cache for the Resource CF would mostly hold blocks that won't be re-read in any time window the cache spans.

The metadata CFs that materialization repeatedly hits — `InternalIdToLogicalId` (every reference rendering, every `_history` row), `ResourceAsOf` (every read), `TxSuccess` (every `lastUpdated`) — share a healthy block cache within the one RocksDB instance. Those CFs have dense keyspaces and tight working sets where the same SST blocks serve millions of requests; their reuse is exactly what a block cache is for. Sharing one cache across these CFs is one operational win of the single-DB collapse (separate from the body storage, which doesn't benefit).

#### Field elision

Four fields are derivable from the storage frame and are dropped from the stored bytes:

| Elided field       | Reconstruction source                               |
|--------------------|-----------------------------------------------------|
| `resourceType`     | resource type name from the `tid` table             |
| `id`               | `InternalIdToLogicalId[internal-id]`                |
| `meta.versionId`   | `num-changes` (rendered as decimal string), but see [Q8](#q8-meaning-of-versionid) |
| `meta.lastUpdated` | `TxSuccess[t].instant` (rendered as FHIR `instant`) |

Reconstruction runs on the materialization path, where the (`internal-id`, `num-changes`, `tid`, `t`) tuple is already in scope from the preceding `ResourceAsOf` read. `InternalIdToLogicalId` is hot for `_history` rendering anyway. For small resources (`Observation`, `Condition`, `MedicationRequest` without extensions) these four fields are 15–20% of the CBOR body.

Version dedup (rewrite step 4) byte-compares the **post-elision** stored bytes against the new write's post-elision bytes — the elided fields don't participate in equality, which is correct: a "change" that only differs in `meta.lastUpdated` is a no-op at the storage layer regardless.

#### References as internal ids

Inside the stored body, every FHIR `Reference.reference` whose target was resolved to an internal id during the rewrite stage is replaced by the 8-byte internal id. Encoding uses **CBOR major-type dispatch at the `Reference.reference` slot**: the schema-aware encoder/decoder in `blaze.fhir.spec` knows that slot's value is normally a UTF-8 text string (CBOR major type 3, e.g. `"Patient/foo"`), and writes a length-8 byte string (CBOR major type 2) in its place when the reference was resolved. The decoder dispatches on the major type at that slot — text string → passthrough (unresolvable, external, or never resolved), 8-byte byte string → translate via `InternalIdToLogicalId`. No CBOR tag is involved; the marker is the major type itself, interpreted in the context of a known schema position.

Materialization translates each resolved reference back to `Type/logical-id` via a single point read into `InternalIdToLogicalId[target-internal-id]`, which carries both `tid` and `logical-id` in its value — no `ResourceAsOf` seek is needed for the rendering itself.

Per resolved reference this costs 9 bytes (1-byte CBOR prefix for the byte string + 8 id bytes) versus ≥ 12 bytes for `"Patient/x"` and ≥ 72 bytes for SHA-256-hex id deployments. Resources with many references (`Bundle`, `Composition`, `Encounter`, `MedicationRequest`, `Observation` with `component`/`hasMember`) shrink materially. Unresolved or external references (e.g. absolute URLs to other servers, references whose target is outside the database) stay as text strings; the rewrite stage flags which references it resolved.

`InternalIdToLogicalId` is already on the read path for `_history`, delete-tombstone rendering, and CQL `Resource.id` access, so the cache pressure from reference rendering shares the same SST blocks; no new CF reads are introduced per reference beyond what `_include` and reference rendering would already perform to produce a FHIR-surface response.

#### Large primitive values (`Base64BinaryValue` CF)

`base64Binary` primitive values — `Attachment.data`, `Binary.data`, `Signature.data` — are the one place a FHIR resource carries an arbitrarily large, high-entropy payload (an embedded PDF, image, or CDA document). Left inline in the `Resource` CF they defeat that CF's design on every axis: a multi-MB value is rewritten on every compaction it passes through (write amplification on the largest dataset), the trained dictionary buys nothing on high-entropy bytes, and a `_summary` / `_elements` read that never asked for the payload still pays to read and decompress it.

v2 extracts large `base64Binary` values into a dedicated **`Base64BinaryValue` column family** and leaves a placeholder in the body, reusing the **CBOR major-type dispatch** of [References as internal ids](#references-as-internal-ids): the schema-aware encoder knows a `base64Binary` slot's value is normally a CBOR text string (major type 3), and writes a fixed-length byte string (major type 2) — the value's content hash — in its place. The decoder dispatches on the major type at that slot: text string → the value is inline (small, below threshold), content-hash byte string → fetch from `Base64BinaryValue`.

**Stored as raw bytes, not base64.** FHIR transports `base64Binary` as base64 text — a flat +33% over the raw bytes, and the common payloads (already-compressed PDF/JPEG) recover none of it under compression. The extracted value is stored decoded, as a CBOR byte string. (Blaze's internal model currently holds the value as a base64 `String`; the byte-string form is the stored representation.)

**Key — `shard-id (2), internal-id (8), content-hash (16)`.** The hash is taken over the raw bytes (a 128-bit non-cryptographic hash such as xxh3-128; collision probability is negligible for these populations). The keying yields three properties:

- **Threshold spill.** Only values whose raw (decoded) size is at least **4 KB** are extracted; smaller `base64Binary` values — signatures, short inline notes — stay inline in the body, where they still compress, share the trained dictionary, and incur no extra point read. The threshold is a **fixed constant, not a configuration option**. 4 KB sits in the trough between the small-value cluster (sub-2 KB signatures and notes) and real document payloads (tens of KB to many MB), is comfortably above BlobDB's efficient floor, and is a quarter of the `Resource` block size so a sub-threshold inline value never dominates a block. The size is measured on the decoded bytes (base64 text is ≈ 1.33× larger).
- **Cross-version deduplication, for free.** The key omits `num-changes`, so every version of a resource shares one keyspace: an attachment carried unchanged across versions — a `put` that edits metadata but not the embedded document, the common case — hashes to the same key and is stored once. The write is idempotent; no reference counting is needed on the write path. The body's hash placeholder also keeps version dedup (rewrite step 4) correct through the extraction — an attachment change yields a different hash, hence a different body, hence a new version; an unchanged attachment yields an identical placeholder.
- **Local, on-demand erasure.** Because the key is prefixed by `internal-id`, `patient-purge` removes a patient's payloads with the same `shard-id`-prefixed `RangeDelete` that clears its other sharded rows. `delete-history` deletes the payloads referenced only by the removed versions: the surviving set is derived on demand by reading the (now small) surviving version bodies under that `internal-id` and collecting their placeholders. There is no persistent ref-count and no cross-resource or cross-shard bookkeeping.

**Materialization.** A read translates each placeholder back with one point read into `Base64BinaryValue` and re-inserts the value at the slot. Projections that exclude the payload (`_summary`, `_elements` without the data element, a `DocumentReference` search that doesn't return content) skip the fetch entirely — lazy loading an inline payload cannot offer. The materialized-resource cache holds the assembled form, so a hot read pays the fetch at most once.

**CF options.** `Base64BinaryValue` runs BlobDB (`enable-blob-files?` with `min-blob-size` at or below the 4 KB extraction threshold, so every extracted value lands in a blob file and the CF's LSM holds only pointers) so values live in blob files and are not rewritten on every LSM compaction — the direct fix for the write-amplification problem above. It carries no trained dictionary (useless on high-entropy bytes) and no block cache (payloads are large, cold, and cached above as part of the materialized resource), with a larger block size than the metadata CFs. The `shard-id` prefix places each payload on its resource version's owner shard, so shard moves and per-shard state-sync range over it exactly as for the `Resource` CF.

#### Trained zstd dictionary on the Resource CF

Small records compress poorly on their own: a compressor "learns" from the bytes that precede each match, and a single ~1 KB body has almost no "past" to build on. A **compression dictionary** supplies that missing context — a block of representative bytes the compressor can reference from the first byte of every record. For a corpus of structurally similar records — every FHIR body repeats the same field-name sequences, `system` URLs, and CBOR map prologues — the win is large; zstd's own small-record benchmark reports dictionaries improving the ratio several-fold while also speeding both compression and decompression ([facebook/zstd — "The case for Small Data compression"](https://github.com/facebook/zstd#the-case-for-small-data-compression)). On a small-record CF, 20–40% on top of block-only zstd is typical.

**How the dictionary is built — per SST, by RocksDB, automatically.** RocksDB does *not* accept an externally supplied fixed dictionary; its public `CompressionOptions` has no field for one. Instead, when `zstd_max_train_bytes > 0` and `max_dict_bytes > 0`, RocksDB samples up to `zstd_max_train_bytes` of data blocks from each SST as it is written (at flush and compaction), runs zstd's dictionary trainer over those samples to produce a dictionary of at most `max_dict_bytes`, and stores it in that SST's meta-block. Every block in the SST is compressed against that dictionary, and at read time the dictionary is loaded from the meta-block — pinned in memory, or cached alongside index/filter blocks — so decompression is self-contained ([RocksDB — Dictionary Compression](https://github.com/facebook/rocksdb/wiki/Dictionary-Compression)). `use_zstd_dict_trainer` selects between zstd's `ZDICT` trainer (the default, best ratio) and a cheaper non-trainer construction.

The trainer is zstd's `ZDICT_trainFromBuffer` (the COVER / fastCover family): it scans the samples for the substrings that recur most across records and packs the highest-value ones into the dictionary. zstd's guidance is a dictionary of ~100 KB trained on samples totalling ~100× that size, drawn from at least a few thousand records ([zstd `zdict.h`](https://github.com/facebook/zstd/blob/dev/lib/zdict.h)). For this CF a smaller dictionary (`max_dict_bytes` ≈ 16 KB) over a per-SST sample budget on the order of 100 KB–1 MB (`zstd_max_train_bytes`) is the starting point, to be tuned against the benchmarks.

**Why per-SST training fits here, rather than a shipped artifact.** The dictionary always reflects the *actual* stored data — a deployment's real resource mix and IGs — not a corpus frozen at build time; each SST stays self-describing (no external dictionary file to ship, version, or keep in sync with the data); and it evolves automatically as compaction rewrites SSTs. zstd stamps a dictionary id into every frame, so SSTs trained with different dictionaries coexist on disk with no migration ([RFC 8878 — Zstandard Compression](https://www.rfc-editor.org/rfc/rfc8878)).

These options are not yet exposed by Blaze's RocksDB wrapper and are tracked as wrapper work — see [Column-family options](#column-family-options).

#### Column-family options

The `Resource` CF departs from the metadata-CF defaults along three axes — **sizing** (it is the largest CF in the Index DB), **filtering** (every read is a guaranteed hit), and **compression** (trained zstd). The recommended options, in the EDN shape Blaze uses to configure a column family:

```clojure
{;; Largest CF in the Index DB, holding every resource body. Rows are
 ;; write-once-immutable — a new version is a new (internal-id, num-changes)
 ;; key; an existing key is never overwritten until delete-history /
 ;; patient-purge. That append-mostly, no-key-churn profile favours fewer,
 ;; larger files to minimise write amplification over the biggest dataset.
 :write-buffer-size-in-mb 128
 :max-bytes-for-level-base-in-mb 512        ; keep the ×4 ratio to write-buffer
 :target-file-size-base-in-mb 128

 ;; A ~16 KB block holds a dozen-plus post-elision bodies. With no block cache
 ;; (see Block cache strategy) block size is purely a compression-ratio vs
 ;; point-read-decode knob; the trained dictionary supplies cross-block
 ;; context, so blocks need not be inflated for ratio.
 :block-size #blaze/var db-block-size

 ;; Every Resource read is keyed by an (internal-id, num-changes) that a
 ;; preceding ResourceAsOf row already proved exists — the body store is never
 ;; probed for a missing key. optimize-filters-for-hits drops the bottommost
 ;; level's bloom filters (the bulk of all keys) at zero false-negative cost;
 ;; the retained upper-level filters route a point read past L0..Ln-1 to the
 ;; bottom level where the body lives.
 :bloom-filter? true
 :optimize-filters-for-hits? true

 ;; Recently written bodies are read back almost immediately — transaction
 ;; response rendering, and the rewrite stage's version-dedup byte-compare
 ;; (Rewrite Stage, step 4) which point-reads the current version's body, often
 ;; still in the memtable.
 :memtable-whole-key-filtering? true

 ;; Trained zstd dictionary (see Trained zstd dictionary on the Resource CF).
 ;; Must be set on BOTH the regular and the bottommost compression options:
 ;; RocksDB does not apply compression_opts to the bottommost level — where the
 ;; overwhelming majority of bodies live under the ZSTD-bottommost default —
 ;; unless bottommost_compression_opts is explicitly enabled.
 :zstd-dictionary-max-bytes 16384           ; 16 KiB dictionary
 :zstd-max-train-bytes 102400}              ; 100 KiB of samples per SST
```

Inherited unchanged from the defaults shared by every CF: leveled compaction with `level_compaction_dynamic_level_bytes` (a well-shaped LSM with low space amplification on a large CF) and LZ4 on the upper levels with ZSTD on the bottommost — the dictionary above attaches to the ZSTD levels.

Relative to the v1 standalone resource store, the filtering flags (`bloom-filter?`, `optimize-filters-for-hits?`, `memtable-whole-key-filtering?`) carry over unchanged but rest on a stronger guarantee: v1 relied on "callers only fetch content-hashes they computed," whereas v2 reads are gated by a `ResourceAsOf` row that proves the `(internal-id, num-changes)` exists, so a miss is structurally impossible. The sizing knobs increase (v1 used 64 / 256 / 64) because the CF now absorbs the entire resource store and is the Index DB's largest dataset; these three values are starting points to be confirmed against the perf benchmarks (see [Verification](#verification)), while the filtering and compression choices are structural and follow from the access pattern.

Two of these options are not yet expressible by the RocksDB wrapper and are tracked as wrapper work, separate from the core-storage change:

- **No block cache for this CF specifically.** The `Resource` CF opens with `setNoBlockCache(true)` while the metadata CFs share a block cache within the one Index DB (see [Block cache strategy](#block-cache-strategy)). The wrapper currently assigns a single block cache uniformly to every CF of a DB; realising the split needs a per-CF opt-out.
- **The trained-dictionary options** (`zstd-dictionary-max-bytes` / `zstd-max-train-bytes`) have no wrapper equivalent yet; they map to RocksDB `CompressionOptions` (`max_dict_bytes` / `zstd_max_train_bytes`), set on both the regular and bottommost compression options as noted above.

### Write-Time Rewrite Stage

A new stage `tx-indexer.rewrite`, invoked from `node/tx-indexer.clj` before `expand`/`verify`. Runs at apply time on every node. Inputs: the raw transaction commands as they came from the tx log. Outputs: a transformed transaction whose bodies refer only to resolved logical ids and whose internal-id plumbing is populated.

Steps, in order, on each command:

1. **Bundle-internal placeholders** (`urn:uuid:…` ↔ `fullUrl`). Substitute the assigned logical id of the same-bundle resource into the body. Today this lives in `interaction/transaction/bundle/links.clj`; in v2 it moves to the apply path so it is deterministic across nodes and survives tx-log replay.
2. **Conditional references** (e.g. body contains a reference of the form `Patient?identifier=…`). Execute the search against the db value at `t-1` augmented with resources being created in the same transaction. Must yield **exactly one** match; substitute the resolved logical reference (`Patient/foo`) into the body. Zero or >1 matches → `TxError` for the whole transaction.
3. **Conditional update targets** (`PUT Patient?identifier=…`). Resolve via the same mechanism. Zero matches → command becomes a `create` with a server-assigned logical id; one match → command becomes a `put` against that logical id; >1 → `TxError`.
4. **Version dedup.** For each `put`/`create` against an existing `(tid, logical-id)`, fetch the current version's body from the `Resource` CF and compare it with the rewritten body. If equal, the command is a no-op at the storage layer: no new version, no new search-param index entries, no `num-changes` bump. The transaction's `t` is still recorded in `TxSuccess`. This replaces the `keep` command entirely.
5. **Resolve references to internal ids**. After body rewrites, collect the canonical sort set of `(tid, logical-id)` pairs (see [Logical → Internal Mapping](#logical--internal-mapping-allocate-on-first-sight)), allocate any new internal ids, and translate references for index writes.

The submission protocol stays fire-and-forget. Submitter still writes commands to the tx log (or the in-process equivalent in standalone) without waiting on peers; the fan-out of one log → many node-local apply loops is preserved in the distributed storage variant. What changes is the **command shape**: v2 commands carry the inline body (or a blob ref for overflow) and may include conditional reference / conditional update clauses, but they no longer carry a precomputed content hash or `:refs` list. The v2 command vocabulary is defined fresh and is not constrained to be a superset of v1's.

Determinism: every step above is a pure function of the transaction's commands and the db value at `t-1`. Conditional ref resolution depends only on set membership (exactly-one), not on iteration order, so it cannot diverge across nodes. The order in which internal ids are minted is fixed by the canonical sort defined under [Logical → Internal Mapping](#logical--internal-mapping-allocate-on-first-sight), which depends only on raw bytes — not on in-memory data-structure traversal.

With several shards, the searches of steps 2 and 3 span nodes, see [Conditional clause cross-shard fan-out](#conditional-clause-cross-shard-fan-out). Open are the nodes that need a body to run these steps ([Q1](#q1-bodies-on-nodes-that-own-no-touched-shard)), who assigns logical ids ([Q9](#q9-server-assigned-logical-ids-and-placeholders)) and value sets in conditions ([Q19](#q19-value-sets-in-conditional-references)).

### Transaction Log

The retention model changes fundamentally in v2: the **index is authoritative**, the log is WAL-style with bounded retention. Nodes that fall behind the retention window catch up via the network state sync protocol (see [Node Bootstrap](#node-bootstrap-state-sync)); index rebuilds otherwise use in-place index recalculation — **never** log replay.

Bodies travel through whatever transport the variant uses, alongside the commands that reference them. The two variants below describe both the tx-log semantics *and* the body shipping that runs through it; they are not separable concerns.

#### Standalone variant

**Tx-log semantics:**

- **In-memory tx-log only.** No on-disk tx-log writes of any kind.
- **Durability comes from the index commit.** Apply is layered as in v1's three-layer structure (see [Apply-Time Mechanics](../docs/implementation/database.md#apply-time-mechanics)), now with bodies joining the per-resource batches: parallel per-resource `WriteBatch`es covering the `Resource` CF, search-param, reference, compartment, and `PatientLastChange` CFs first; then a tx-index `WriteBatch` covering the `*AsOf` family, the logical↔internal mapping CFs, and the `*Stats` counters; then the final `TxSuccess` / `TByInstant` `WriteBatch` as the visibility gate. `LogicalIdToInternalId` / `InternalIdToLogicalId` are written together with the tx-index batch (allocation is atomic with the rest of the transaction's index writes, as described under [Logical ↔ Internal Mapping](#logical--internal-mapping-allocate-on-first-sight)); the in-memory allocator hands the new mappings to the per-resource indexers via memory so they don't need the mappings on disk yet. Only this final batch is written with WAL sync (`sync = true`); the per-resource and tx-index batches are written unsynced. The single index DB has one sequential WAL, so the Layer-3 sync durably flushes every batch written before it — one fsync per transaction covers the whole three-layer commit, regardless of resource count. `d/transact` returns success only after the final batch commits and its sync returns. A crash before that point: no client got success → no data loss from the client's perspective; orphan per-resource rows are inert because reads gate on `head(TxSuccess)` and unreferenced rows are never reached. A crash after: the transaction is durable in the index.
- **In-memory structure** is a bounded ring buffer of recent transactions, sized for subscription consumers. Slow subscribers that fall behind the ring get a "resubscribe from state" signal and replay forward via `_since` against the indices.
- **No tx-log replay code path.** No tx-log CF on disk. No coordination between ingest and apply (same process, same writer).

**Body shipping (in-process pass-through):**

- There is no wire and no serialization at transport time. The in-memory tx-log holds command lists whose body slots carry the **parsed FHIR resource** (Clojure data) directly. Submitter hands the command list to the apply path inside the same process; the rewrite stage operates on the in-memory tree.
- CBOR encoding happens **only** at the storage boundary, when the rewritten body is written to the `Resource` CF. There is no inline/spill decision, no threshold, no `BlobStore`, no transport-size limit.

#### Distributed storage variant

The current tx-log implementation in this variant is Kafka; the description below describes its semantics.

**Tx-log semantics:**

- **Single topic, single partition:** `blaze-tx`. Bodies travel inline or by `BlobStore` reference within each commands message.
- **Retention:** time-based, sized to cover worst-case node downtime / replication catch-up. Not a recovery mechanism.
- **Fan-out:** unchanged. One log → many node-local apply loops. Each consumer commits offset only after the transaction's final `TxSuccess` `WriteBatch` lands.

**Body shipping (inline + spill):** bodies must be serialized for the wire and may exceed `max.message.bytes` for large submissions. A single inline-or-spill algorithm decides which bodies travel inline in the commands message and which are uploaded to an optional `BlobStore` and referenced by hash.

**Body encoding on the wire.** FHIR does not specify a CBOR wire format; the transport encoding used here is `blaze.fhir.spec`'s internal CBOR, applied uniformly so that submitter and applying nodes agree on the byte form. The interaction layer has already parsed the incoming Bundle into Blaze's internal FHIR data model; at command construction the submitter CBOR-encodes each entry's parsed body once. Those bytes are what the inline/spill algorithm sizes, what travels inline in the Kafka commands message, what's uploaded to `BlobStore`, and what `sha256` is computed over for the blob reference. Applying nodes decode them back to parsed FHIR before handing the result to the rewrite stage. The transport `sha256` is a transport-only identity / integrity check and never appears in any RocksDB key.

**Submitter:**

1. Serialize each resource body to CBOR; record sizes `[s_1 … s_N]`.
2. Discover the effective transport size limit `L`: query `max.message.bytes` via Kafka `AdminClient.describeConfigs(ConfigResource(TOPIC, "blaze-tx"))`, intersect with producer `max.request.size`. Cache with TTL; refresh on `RecordTooLargeException`.
3. Compute `total_min = base_command_metadata + N * blob_ref_slot_size`. The blob-ref slot is ≈ 40 bytes (sha256 binary 32 bytes + small wrapper; the hash subsumes integrity verification, the size is recoverable from the fetched bytes).
4. If `total_min > L` → reject submission with FHIR `OperationOutcome` (`too-costly`, HTTP 413). Pathological N; not encountered in practice.
5. Otherwise, `headroom = L − total_min`. Sort bodies **ascending** by `s_i`. For each in order: if `inline_cost(s_i) = s_i + inline_wrapper − blob_ref_wrapper ≤ headroom`, inline it and decrement headroom; else mark for spill and stop (remaining bodies are all larger, none will fit). Sort-ascending greedy is optimal for "maximize inlined count under a byte budget."
6. If any body is marked for spill **and no `BlobStore` is configured** → reject submission. Otherwise upload spilled bodies to the blob store keyed by `sha256(CBOR-bytes)` (idempotent under retry / concurrent identical uploads).
7. Publish the commands message. Each command's body slot is either `{ inline: CBOR-bytes }` or `{ blob: sha256-32-bytes }`.

**Applying node:**

1. Read commands message from Kafka.
2. For body slots with blob refs, fetch from `BlobStore` in parallel; verify `sha256(bytes) == ref` on receipt. Hash mismatch → fail the transaction with a clear operator-actionable error.
3. Inline slots: CBOR-decode to parsed FHIR data.
4. Proceed with rewrite stage, internal-id allocation, and index commit.

**Notes:**

- No separate operator-facing "Blaze inline threshold" knob; the threshold is fully derived from Kafka transport config.
- Sha256 is used as a transport identifier only; it never appears in any RocksDB index key. The v2 "no content hash as storage key" rule is unaffected.
- The inline-cost form `s_i − const` preserves ordering vs. raw `s_i`, so sort-by-size is correct.

#### BlobStore protocol

Distributed-storage-variant only.

- New protocol `BlobStore` with `put(hash, bytes)`, `get(hash) → bytes`, `delete(hash)`.
- One reference implementation in scope: **S3-compatible** (covers AWS S3, MinIO, GCS via S3 interop, Azure via S3 gateway). Keys = sha256 hex (64 chars). Random leading bytes give natural prefix distribution; no sharding scheme needed at the protocol level.
- Lifecycle: **transport-only.** Blobs are dead weight once every applying consumer has processed the referencing commands message. Default policy: time-based retention on the blob store, sized like Kafka log retention. A janitor that consults Kafka consumer-group offsets to actively delete applied blobs is a possible future optimization.
- **Configuration is optional.** Without a `BlobStore`, submissions whose CBOR size exceeds the effective transport limit are rejected upfront. Deployments with high `max.message.bytes` may never need one. The standalone variant never invokes a `BlobStore`.
- Filesystem `BlobStore` impl is not in scope.

**Failure modes:**

- **Blob store outage at apply time.** Apply loop blocks at the offending commands offset, retries with backoff. Operator-visible. Same severity as Kafka being down.
- **Sha256 mismatch on fetched blob** (transport corruption, deliberate tampering). Fail the transaction; surface to operator. Index never sees an unverified body.
- **Submitter crashes between blob upload and commands publish.** Orphan blobs sit in the blob store until time-based retention removes them. No node-side bookkeeping required.
- **Submission with overflow but no blob store configured.** Rejected at receive time with `OperationOutcome` (`too-costly`), before any partial work is performed.

#### Common to both variants

- `TxSuccess`, `TxError`, `TByInstant` are **index CFs**, not log artifacts. They remain on disk and queryable in both variants.
- The `TxLog` and `Queue` protocols (`modules/db-tx-log/`) survive but the Kafka impl simplifies (single-topic) and the standalone impl becomes in-memory.

#### Command and Message Format

The in-memory shape of a transaction — what the submitter hands to the apply path in standalone, and what gets serialized into one Kafka record in the distributed variant — is the same in both variants. Only the body slot type and the outer serialization differ.

**Transaction payload.** One transaction = one Kafka record. The record value is a CBOR-encoded list of command maps (shape below), in submission order. Transaction identity is the `t` derived from the Kafka offset (recorded in `TxSuccess` / `TxError`); the authoritative instant is the broker's `LogAppendTime` on the record (the topic must be configured with `message.timestamp.type=LogAppendTime`, as in v1); producer-retry dedup is handled by Kafka's idempotent producer.

**Schema version.** Carried as a Kafka record header `v` with a single-byte value (`0x02` for v2). The applier reads the header before dispatching to a deserializer; an unknown version fails the message into `TxError`. Keeping the version out of the payload avoids paying for it on every record and matches its role — it describes how to interpret the bytes, it isn't part of them. Standalone needs no version (in-process, code-coupled).

**Commands (v2 vocabulary).** One of: `create`, `put`, `delete`, `conditional-delete`, `conditional-update`, `delete-history`, `patient-purge`. The op is carried as the `op` field in every command map. The `type` field is the resource type name as a string, translated to `tid` at apply via the static type table (carried as the name so messages stay readable without the tid table loaded).

Negative space relative to v1: no `hash` (v1's content hash), no `refs` list, and no `keep` op. The hash is gone entirely (the resource store is keyed by `(internal-id, num-changes)`); references are walked from the rewritten body at apply; version dedup is decided at apply by byte-comparing the rewritten body against the current version (see [Rewrite Stage](#write-time-rewrite-stage), step 4). The rewrite stage is what makes deriving these at apply safe — see *Determinism* there.

##### Create

The `create` command is used to create a resource.

| Name          | Required | Data Type       | Description                                      |
|---------------|----------|-----------------|--------------------------------------------------|
| type          | yes      | string          | resource type                                    |
| bodyInline    | one-of   | bytes           | inline body bytes (see Body below)               |
| bodyBlob      | one-of   | sha256 (32 B)   | blob reference for spilled body (see Body below) |
| if-none-exist | no       | search-clause[] | will only be executed if search returns nothing  |

##### Put

The `put` command is used to create or update a resource.

| Name          | Required | Data Type     | Description                                      |
|---------------|----------|---------------|--------------------------------------------------|
| type          | yes      | string        | resource type                                    |
| id            | yes      | string        | resource id                                      |
| bodyInline    | one-of   | bytes         | inline body bytes (see Body below)               |
| bodyBlob      | one-of   | sha256 (32 B) | blob reference for spilled body (see Body below) |
| if-match      | no       | number        | the t the resource to update has to match        |
| if-none-match | no       | "*" or number | the t the resource to update must not match      |

##### Conditional Update

The `conditional-update` command is used to create or update a resource selected by search criteria. Zero matches → behaves as `create`; one match → behaves as `put` against that resource; more than one match → fails the transaction.

| Name          | Required | Data Type       | Description                                           |
|---------------|----------|-----------------|-------------------------------------------------------|
| type          | yes      | string          | resource type                                         |
| clauses       | yes      | search-clause[] | clauses to select the resource to update              |
| bodyInline    | one-of   | bytes           | inline body bytes (see Body below)                    |
| bodyBlob      | one-of   | sha256 (32 B)   | blob reference for spilled body (see Body below)      |
| if-match      | no       | number          | the t the resolved resource has to match (when found) |
| if-none-match | no       | "*" or number   | the t the resolved resource must not match            |

##### Delete

The `delete` command is used to delete a resource.

| Name       | Required | Data Type | Description                      |
|------------|----------|-----------|----------------------------------|
| type       | yes      | string    | resource type                    |
| id         | yes      | string    | resource id                      |
| check-refs | no       | boolean   | use referential integrity checks |

##### Conditional Delete

The `conditional-delete` command is used to delete possibly multiple resources by selection criteria.

| Name           | Required | Data Type       | Description                                      |
|----------------|----------|-----------------|--------------------------------------------------|
| type           | yes      | string          | resource type                                    |
| clauses        | no       | search-clause[] | clauses to use to search for resources to delete |
| check-refs     | no       | boolean         | use referential integrity checks                 |
| allow-multiple | no       | boolean         | allow to delete multiple resources               |

##### Delete History

The `delete-history` command is used to delete the history of a resource.

| Name | Required | Data Type | Description   |
|------|----------|-----------|---------------|
| type | yes      | string    | resource type |
| id   | yes      | string    | resource id   |

##### Patient Purge

The `patient-purge` command is used to remove all current and historical versions for all resources in a patient compartment.

| Name       | Required | Data Type | Description                      |
|------------|----------|-----------|----------------------------------|
| id         | yes      | string    | patient id                       |
| check-refs | no       | boolean   | use referential integrity checks |

**Body.** Bodies are encoded with FHIR-style polymorphic field naming: exactly one of `bodyInline` or `bodyBlob` is present on every body-bearing command. This flattens the schema (no nested map level) and keeps the variant explicit at the field name. `bodyBlob` is only produced by the distributed variant; standalone always uses `bodyInline`.

- `bodyInline` — body bytes in the transport encoding. In the distributed variant: `blaze.fhir.spec` internal CBOR. In the standalone variant: the parsed Clojure FHIR value itself (no serialization).
- `bodyBlob` — `sha256` (32 bytes) of the CBOR body bytes; the bytes themselves live in the `BlobStore` under this key.

**Outer message serialization (distributed variant).** Encoded with the same Jackson CBOR codec used by v1's Kafka tx-log (`modules/db-tx-log-kafka/src/blaze/db/tx_log/kafka/codec.clj`). `bodyInline` and `bodyBlob` ride as CBOR byte strings. Kafka record key is `null` (single partition; ordering comes from the partition, not the key).

**Standalone variant.** No message serialization: the ring buffer holds the command list by reference, with `bodyInline` carrying the parsed FHIR value directly. The same field shape is used so the rewrite and apply code is identical across variants; only the `bodyInline` reader differs (returns parsed FHIR directly instead of CBOR-decoding bytes).

**Version dedup is wire-invisible.** No-op detection happens at apply (rewrite step 4) by comparing the rewritten CBOR against the current version's `Resource` CF entry. The wire format records the intended write; whether it collapses to a no-op is a property of `db(t-1)`, not of the message.

### Apply Pipeline

#### Write Layers

The body write joins the per-resource indexing `WriteBatch` (Layer 1 of the three-layer apply, see [Apply-Time Mechanics](../docs/implementation/database.md#apply-time-mechanics)). For each resource in a transaction, one `WriteBatch` covers `Resource` + `Base64BinaryValue` + `SearchParamValueResource` + `ResourceSearchParamValue` + `ResourceReference` + `ReferenceResource` + `CompartmentResource` + `CompartmentSearchParamValueResource` + `PatientLastChange`. These batches commit in parallel and out of order with respect to each other, exactly as v1's per-resource search-param batches do today.

Layer 2 (tx-index batch — `ResourceAsOf`, `TypeAsOf`, `SystemAsOf`, `LogicalIdToInternalId`, `InternalIdToLogicalId`, `TypeStats`, `SystemStats`) and Layer 3 (`TxSuccess` + `TByInstant` visibility gate) are unchanged in shape; only their position relative to body writes is now formalised. The sync discipline is part of the layering: Layer 1 and Layer 2 batches are written unsynced, and Layer 3 is the transaction's only synced write (`sync = true`). With one index DB there is one sequential WAL, so the Layer-3 sync durably flushes every earlier batch of the transaction in a single fsync — the visibility gate doubles as the durability gate. This is load-bearing in v2: the index is authoritative and tx-log retention is bounded, so anything visible through `head(TxSuccess)` must already be durable; unsynced Layer-1/Layer-2 writes are safe to lose precisely because the `TxSuccess` row that would make them visible is lost with them. Crash semantics carry over: Layer 1 commits that survive past a crash without Layer 3 sit as inert rows invisible to readers (which gate on `head(TxSuccess)`). Bodies now contribute to that inert footprint, but distributed re-apply overwrites by key (same `(internal-id, num-changes)`), and standalone's inert leak per crashed-but-uncommitted transaction is bounded by Kafka-free single-writer semantics.

Materialization within the apply of one transaction is not a constraint: the materializer reads through `TxSuccess`, which only advances after Layer 3, so no in-flight transaction's bodies are ever visible before their mappings (Layer 2) and their visibility marker (Layer 3) have landed. The layer ordering reads as deliberate, not incidental.

Whether rows of a transaction that never became visible really stay inert is open, see [Q2](#q2-entries-of-transactions-that-never-became-visible).

#### Pipelining

Transactions still commit one at a time (one `WriteBatch` group per tx, in `t`-ascending order — see [Apply-Time Mechanics](../docs/implementation/database.md#apply-time-mechanics)), and the rewrite stage for tx N+1 cannot start until tx N's `TxSuccess` has landed: conditional ref / conditional update resolution and version dedup all read `db(t_N)`, and that snapshot is only visible after the prior transaction's visibility-gating batch commits. So the rewrite + commit half of the apply loop stays strictly serial.

What *can* run ahead of the apply loop, for tx N+K while tx N is still committing, is the work that has no `db` dependence. The opportunity is essentially absent in the standalone variant — the in-memory tx-log already hands the apply path parsed FHIR data, with no serialization or transport on the critical path — but matters in the distributed storage variant (Kafka tx-log + optional `BlobStore`):

- **Pull commands** from the Kafka consumer.
- **`BlobStore` prefetch** for any spilled bodies (parallel I/O).
- **CBOR decode** of inline and fetched body bytes into parsed FHIR data.

By the time tx N's `TxSuccess` lands and the apply loop pulls tx N+1, its parsed bodies are already in memory and any `BlobStore` round-trips have already been paid. Pipeline depth is bounded only by consumer queue depth and a memory budget for held-but-not-yet-applied bodies.

Within a single transaction, two further pieces are worth pulling apart from the current serial flow:

- **Reference-collection traversal** in the rewrite stage (walking each body to collect `(tid, logical-id)` for the canonical sort) can fuse with the per-resource indexing traversal — both walk the same parsed body. Currently a deliberately separate pass for clarity.
- **Conditional ref and conditional update searches** for distinct commands inside one transaction are independent reads against `db(t-1)`; they should fan out across the executor pool rather than running sequentially.

These are throughput optimisations, not correctness changes. They are listed here so the apply loop's structure is explicit in the design; landing them is a follow-up to the core v2 work.

How this compares to today's pipeline is open, see [Q22](#q22-throughput-of-the-apply-loop).

#### Per-shard fan-out

For a transaction `T` operating on resource `X`'s new version `v_n`, each applying node looks at every command and computes, for each command, which of its owned shards are touched. Three roles per (command, shard):

- **Owner** — the version's primary shard. Writes the full per-resource WriteBatch: body, non-compartment sharded indices, owner-side compartment entries, forward refs, `PatientLastChange`.
- **Compartment member (non-owner)** — a shard whose patient is a member of v_n via a non-primary path. Writes the compartment index entries for that compartment plus a `PatientLastChange` entry for the member patient (so CQL cache invalidation observes the change in this patient's compartment too).
- **Reference target** — a shard owning a target of one of v_n's forward references. Writes only the reverse-ref index entry.

Plus, on every node:

- **Layer 2 tx-index WriteBatch** — `ResourceAsOf` / `TypeAsOf` / `SystemAsOf` row for v_n with its `shard-id`, mapping CF inserts for any newly-allocated ids, `TypeStats` / `SystemStats` deltas.
- **Layer 3** — `TxSuccess` + `TByInstant`.

Each node aggregates per-shard writes from all of `T`'s commands into per-shard `WriteBatch`es and commits them in parallel — the same parallel Layer 1 as with a single shard, just pre-filtered by shard ownership.

#### Shard-aware body fetching (distributed variant)

For Kafka-based body shipping (inline/spill via `BlobStore`):

- The Kafka commands message is broadcast — every node receives the bytes.
- Inline-body CBOR decoding is skipped for commands where no owned shard is touched.
- `BlobStore` fetches are issued only for commands where at least one owned shard is touched. A bulk-import transaction with bodies in `BlobStore` ends up with each node fetching `~R/M` of the bodies — natural bandwidth distribution without coordination.

This contradicts the rewrite stage, which needs every body on every node, see [Q1](#q1-bodies-on-nodes-that-own-no-touched-shard).

#### Conditional clause cross-shard fan-out

The rewrite stage resolves conditional references (`Patient?identifier=X`) and conditional update targets against `db(t-1)`. With sharding, `db(t-1)` is spread across all shards.

For each conditional clause `C` in transaction `T`, every applying node sends a `db(t-1)` search query to one replica of each shard it doesn't own. Determinism is structural: every shard's replicas are identical at `t-1` (the apply loop's strict ordering guarantees this); every node aggregates the same per-shard responses with the same logic; every node reaches the same resolution outcome.

Cost per clause: each node owns `R·N/M` shards and searches them locally; the remaining `N − R·N/M` shards must be searched remotely, and **every one of the M nodes does this independently** (each needs the resolution outcome for its own rewrite, Layer-2 rows, and internal-id minting — there is no leader to compute it once). Cluster-wide that is `N(M − R)` small per-shard searches — for `M=10, R=2, N=256`: ~2000 — batched per peer node into `M × (M − 1)` requests (~90), each carrying the shard list to search on that peer, same dispatch shape as scatter-gather reads. Most transactions have no conditional clauses; for those, no cross-shard traffic occurs. The `M×` multiplier is what the leader-based optimisation in [Future Work](#future-work) would remove.

Conditional clauses against `:global-replicated` types (e.g. `Practitioner?identifier=…`) resolve locally — the data is on every node. Only conditional clauses against `:patient-scoped` types fan out.

#### Internal-id minting

The canonical sort over `(tid, logical-id)` pairs is byte-deterministic. Every node mints the same id for the same logical id. Each newly-minted version's `shard-id` is computed in the same step as its internal-id allocation — from the resolved subject — and recorded in the Layer 2 `ResourceAsOf` row. Same input, same algorithm, same output on every node.

#### Crash safety

The crash story of the three layers holds per node. Each node's local `head(TxSuccess)` is its authoritative `t`; rows with `t > head(TxSuccess)` are inert. Re-application from the tx-log is idempotent per-shard (same shard ownership on restart, same row keys, same end state). A rebalance during a node outage is operator-coordinated — when the node restarts and sees the new `ClusterConfig`, it `RangeDelete`s prefixes for shards it no longer owns.

### Query / Search Path

The query planner (`modules/db/src/blaze/db/impl/index/plan.clj`) is structurally unchanged: SCANS/SEEKS split, selectivity estimation, scan-size grouping. What changes:

- Index handles carry `internal-id` (8 bytes) and `num-changes` (4 bytes) instead of `logical-id` (variable) and `hash-prefix` (4 bytes).
- The final conversion to a resource handle is the same seek into `ResourceAsOf` as today, but with the v2 key shape (`internal-id (8), t-desc (6)`), returning `tid`, `num-changes`, `op`, `purged-at?` from the value.
- Reference search params no longer live in `SearchParamValueResource`/`ResourceSearchParamValue`. Reference-valued lookups go through the new `ResourceReference` / `ReferenceResource` CFs, both keyed entirely in internal ids.
- Chained search (`modules/db/src/blaze/db/impl/search_param/chained.clj`) walks `ResourceReference` (forward) hop-by-hop. The translation from a parsed reference value (`Patient/foo`) to the target internal id goes through `LogicalIdToInternalId` once at query-plan time.
- `_include` uses `ResourceReference`; `_revinclude` uses `ReferenceResource`. Both traverse internal ids; the logical ids needed for the final serialized response are read from the resource body when materializing.
- **Pagination cursor (`__page-id`)** switches from logical-id to internal-id (rendered as a fixed-width opaque token). Continuation tokens are already documented as opaque to clients; the wire shape changes but the contract does not. Tokens minted by a v1 server are not honored by v2 — acceptable given v2 is a clean break with no on-disk compatibility and tokens are short-lived.

#### Sorting

v1 sorts only a small whitelist (`_id`, `_lastUpdated`, `birthdate`); v2 defines sorting directly on the index structures so it has one principled story rather than a set of special cases.

**Default order (no `_sort`): internal-id ascending.** The internal id is fixed-width, globally unique, and carries `t` in its high bits, so internal-id order coincides with `(t, counter)` order — a stable, total order that doubles as the implicit page order. This replaces v1's logical-id ordering; the pagination cursor keys on internal-id.

**Sort semantics.** A `_sort` parameter orders results by the resource's *minimum* value for the parameter when ascending and its *maximum* when descending — the FHIR convention for multi-valued elements; for single-valued elements the two coincide. The emitted order key is `(sort-value, internal-id)`, with internal-id breaking ties, so the order is total and every cursor position is unambiguous.

**Two execution modes.** A sorted query can be driven from either side — walk the sort parameter's value-ordered index and filter, or walk the filter's matches and order them. Their costs are mirror images. With page size `P`, type cardinality `N` (from `TypeStats`), and filter result size `R`:

| Mode               | Driving stream                   | Per-page cost                                 | Memory |
|--------------------|----------------------------------|-----------------------------------------------|--------|
| **Scan-sorted**    | sort param's value-ordered index | `~P·N/R` entries scanned (stops at page fill) | O(1)   |
| **Buffered top-K** | most selective search clause     | `~R` (full filter enumeration)                | O(P)   |

- **Scan-sorted** iterates `SearchParamValueResource` — keyed `(c-hash, tid, value, internal-id, num-changes)`, `value` ahead of the ids — in key order (reverse for descending); the scan *is* the sort. All search clauses are demoted to **matchers** that post-filter each scanned candidate, so the disjunction-union machinery never runs: a single driving stream has no cross-clause duplicates to merge away. A resource with several values for the sort parameter appears once per value; the **min/max emission rule** deduplicates statelessly — emit a hit only when the scanned value equals the resource's minimal (ascending) / maximal (descending) value for the parameter, established by one point read into `ResourceSearchParamValue`. Early termination at page fill makes this mode unbeatable for broad filters.
- **Buffered top-K** runs the query exactly as the unsorted planner would — most selective clause drives, `ordered-index-handles` (distinct, id-ordered) unions and deduplicates disjunctions — and selects the page with a bounded heap: keep the `P` smallest `(sort-value, internal-id)` pairs greater than the resume bound, emit the heap in order. Memory is O(P), not O(R) — the per-page bound turns "sort the result set" into per-page top-K selection; each page re-enumerates the filter, which is cheap in exactly the regime where this mode wins. The sort value per handle is one point read into `ResourceSearchParamValue` (taking the min/max for multi-valued parameters — duplicate-free by construction, since handles are enumerated rather than values); for `_lastUpdated` it is free, because the handle already carries its version's `t`.

**Mode choice is a planner cost decision.** Scanning is cheaper iff `P·N/R < R`, i.e. `R > √(P·N)` — for `N = 100 M`, `P = 50` the crossover sits near `R ≈ 70 k` matches. Both inputs are already in the planner's vocabulary (`estimated-scan-size` for the filter side, `TypeStats` for `N`), so the choice is one more cost comparison in `plan.clj`, not new machinery.

**The continuation cursor is a bare start-id, as in v1.** The persisted cursor is the last emitted internal-id. Under `_sort` the executor re-derives the full resume bound `(sort-value, internal-id)` from it with one point read into `ResourceSearchParamValue` at the pinned `t` (or `ResourceAsOf` / `LogicalIdToInternalId` for the special parameters) — deterministic, because the snapshot is immutable across pages. The sort value never needs to round-trip through the token.

**Misestimation is corrected at runtime, not suffered.** Both modes emit the same total order and resume from the same cursor — the mode is invisible in the continuation token and may differ from page to page. A query that starts scan-sorted tracks its scanned-to-emitted ratio; when it exceeds budget, the executor aborts the scan and restarts in buffered mode from the last emitted cursor position. Nothing already emitted is wasted; the bail-out is pure cost control.

**Special parameters.** `_lastUpdated` needs no dedicated index rows: `TypeAsOf` (`tid, t-desc, internal-id`) is its value-ordered index, since `lastUpdated` is a function of `t` — iterated natively for descending, in reverse for ascending. `_id` (the logical id) sorts over `LogicalIdToInternalId` (`tid, logical-id`), which is logical-id-ordered per type; entries for phantoms and deleted resources fall to the same current-version validity check every read path applies.

**Sortable ⇔ value-ordered index.** Buffered mode alone would need only a per-handle value lookup, but scan-sorted must exist as the fallback for broad filters — where buffering is exactly what's unaffordable — so a parameter is sortable iff it has a value-ordered index, and v2 rejects `_sort` on parameters without one. The same property lets a sharded cluster merge per-shard sorted streams without buffering anywhere — see [Merge, ordering, and dedup](#merge-ordering-and-dedup).

### Cluster Channel

Inter-node communication runs on a dedicated port, separate from the public FHIR REST port. The split exists for four reasons: a different security model (mTLS between nodes vs. application auth for clients), different protocol semantics (streaming sub-queries, range scans), demand-driven streaming with explicit cancellation, and isolation from public traffic spikes.

#### Transport

- New module `modules/cluster-server/`: an HTTP/2 server bound to the cluster address.
- New module `modules/cluster-client/`: an HTTP/2 client used by every node when acting as coordinator.

Both sit directly on Jetty 12's HTTP/2 stack. Three HTTP/2 properties carry the design:

- **Multiplexing** — a node owning K shards receives one sub-query over a single connection, and the coordinator fans out to M nodes over M multiplexed streams, not N. Dispatch is per-node, not per-shard.
- **Flow control** — the per-stream window is the back-pressure signal that throttles each owner's scan to the coordinator's draw.
- **`RST_STREAM`** — the coordinator's cancellation signal when a page fills.

Responses stream: the owner emits materialized resources as the coordinator pulls, never buffering a whole page. The response body is a CBOR sequence (`application/cbor-seq`, RFC 8742) — the same framing state-sync uses — in which each resource is one self-delimiting CBOR data item. The owner writes (and flushes) one item per resource; HTTP/2 DATA frames sit below this and need not align with item boundaries, so the decoder recovers items from the byte stream regardless of how the transport chunks or coalesces them.

#### Streaming index scans to the async sink

The owner's data source is a set of RocksDB iterators: synchronous, pull-only, and not thread-safe — an iterator with its snapshot and `ReadOptions` must be opened, advanced, and closed on a single thread, and materializing each result does further point reads (`ResourceAsOf`, `InternalIdToLogicalId`). Jetty 12's write side is the inverse: `Response` is a `Content.Sink` whose `write(boolean last, ByteBuffer, Callback)` admits one write at a time and signals readiness for the next through the callback, with HTTP/2 flow control delaying that callback until the bytes are flushed.

The two are bridged with `java.util.concurrent.Flow` (`blaze.async.flow`), whose `request(n)` demand protocol is exactly Jetty's demand model:

- **Scan side — a demand-driven `Flow$Publisher`.** Each owned shard's scan is a pull-based publisher backed by one producer thread on a dedicated query executor. That thread owns the iterator and snapshot for the publisher's lifetime. `request(n)` advances the iterator up to n times, materializes each version to canonical FHIR, CBOR-encodes it, and emits it via `onNext`. Materialization runs on the producer thread, so the publisher yields ready-to-write `ByteBuffer`s and nothing is produced ahead of demand. `cancel()` — and normal end-of-scan — closes the iterator and snapshot in a `finally` on that same thread.
- **Sink side — a `Flow$Subscriber` over `Content.Sink`.** `onNext(buf)` issues `write(false, buf, cb)`; `cb.succeeded` calls `request(1)`; `cb.failed` (RST_STREAM or idle timeout) calls `subscription.cancel()`; `onComplete` issues the terminal `write(true, EMPTY)`. Requesting one item per flushed write enforces Jetty's single-in-flight-write rule and makes the back-pressure exact: because the callback is gated by the flow-control window, the iterator advances precisely as fast as the coordinator drains — an owner scans only as far as the coordinator drew.

Cancellation crosses threads safely. The Jetty callback thread only flips demand/cancel state on the subscription; the producer thread observes it and performs all native cleanup itself. No iterator is ever touched — least of all closed — from a Jetty thread.

**Multi-shard fan-in.** A per-node sub-query owning K shards opens K scan publishers, merges them through a k-way merge `Flow$Processor` (demand-propagating: the merge requests across its inputs as the sink requests from it), and feeds one `Content.Sink` subscriber. This is the inner half of the two-level merge in [Scatter-gather reads](#scatter-gather-multi-shard-reads); the per-node streams merge again at the coordinator.

Two general-purpose primitives are added to `blaze.async.flow` for this: a **pull-based publisher** (turns a blocking step + close into a `request(n)`-honoring publisher on a supplied executor) and a **k-way merge processor**. The existing `SubmissionPublisher`-based processors are push/buffered and are not used on the scan path, where eager buffering of materialized resources would both waste heap and defeat the draw-bounded scan.

**Threading.** Blocking scans run on a dedicated query executor, never on Jetty's selector/acceptor threads — those run only the non-blocking write callbacks. Peak scanner threads per node ≈ concurrent sub-queries × owned shards touched; the executor is sized accordingly and bounds in-flight scan concurrency.

#### Authentication and configuration

mTLS between nodes, anchored on a cluster-internal CA. Compromise granularity is the whole cluster, which matches the trust model (no per-endpoint scopes; a valid cluster cert grants full intra-cluster privileges).

This mTLS governs the cluster port only. The `/__admin` endpoints stay on the public-facing server under Blaze's existing admin auth (bearer token or mTLS, deployment-dependent), so external operators, the frontend, and `blazectl` reach them as before.

The environment variables are listed under [Configuration](#configuration).

#### Endpoints

Two surfaces. The **cluster port** carries node-to-node RPC only — mTLS, never exposed to clients. The **`/__admin` endpoints stay on the public-facing server**, on the same port and behind the same auth as today, so the frontend and `blazectl` reach them as before.

**Cluster port (`CLUSTER_BIND_ADDR`, mTLS, node-to-node):**

| Path                                                 | Method | Purpose                                                                              |
|------------------------------------------------------|--------|--------------------------------------------------------------------------------------|
| `/cluster/query`                                     | POST   | Per-node sub-query: query spec + `shards=…` + pinned `t`. Streaming CBOR response.   |
| `/cluster/body/{internal-id}/{num-changes}`          | GET    | Single materialized resource (for cross-shard `_include` / `_revinclude` follow-ups) |
| `/cluster/include`                                   | POST   | Batched forward reference lookup (`_include` follow-ups)                             |
| `/cluster/rev-include`                               | POST   | Batched reverse reference lookup (`_revinclude` follow-ups)                          |
| `/cluster/cql`                                       | POST   | Per-node CQL sub-query: measure + evaluation params + `shards` + pinned `t`. Single CBOR response (partial MeasureReport). |
| `/cluster/state-sync?shard=<id>&start-t=<int>`       | GET    | Per-shard state-sync source (extends `/__admin/state-sync`)                     |
| `/cluster/state-sync/status?shard=<id>`              | GET    | Source's current `t` for this shard                                                  |

**Public-facing server (operator-facing, same port and auth as today; reachable by the frontend and `blazectl`):**

| Path                                                 | Method | Purpose                                                                              |
|------------------------------------------------------|--------|--------------------------------------------------------------------------------------|
| `/__admin/cluster-config`                            | GET    | Read the current `ClusterConfig`                                                     |
| `/__admin/shard-move`                                | POST   | Propose `{shard, from, to}`; commits a config-change transaction                     |
| `/__admin/shard-move/{shard-id}`                     | GET    | Status of in-flight move                                                             |
| `/__admin/shard-move/{shard-id}`                     | DELETE | Cancel in-flight move                                                                |
| `/__admin/mode/{live\|draining\|joining\|migration}` | POST   | Node mode transitions                                                                |

The endpoints for state sync, `/__admin/state-sync` and `/__admin/state-sync/status`, are on the public-facing server as well. Operator-facing full-node bootstrap (v1→v2 migration, late join) continues to use the public `/__admin/state-sync`; the cluster-port `/cluster/state-sync?shard=` is a separate node-to-node surface used only for shard moves. v1 sources expose `/__admin/state-sync` with full-system frames (degenerate `shard=0`).

#### `/cluster/query` request

One POST per dispatched node. The request is a single CBOR map in the body (clauses contain arbitrary strings; nothing rides in the URL):

| Field         | Required | Data Type                  | Description                                                                                                        |
|---------------|----------|----------------------------|--------------------------------------------------------------------------------------------------------------------|
| `tid`         | yes      | number                     | the resource type id from the static type table (both ends compile the same table; no name translation on this channel) |
| `clauses`     | yes      | clauses                    | the parsed query, optional sort clause in first position — see below                                               |
| `shards`      | yes      | shard-id[]                 | the shards this node must scan; may include the `0xFFFF` sentinel ([dispatched to exactly one node](#merge-ordering-and-dedup)) |
| `t`           | yes      | number                     | pinned snapshot `t` ([Read Consistency](#read-consistency))                                                        |
| `compartment` | no       | `[c-hash, internal-id]`    | present for compartment-scoped sub-queries (`Patient/{X}/...`); the query then runs against the compartment indices |
| `cursors`     | no       | map shard-id → internal-id | exclusive per-shard resume positions on continuation (bare start-ids; sort resume bounds are re-derived at the owner — see [Pagination](#pagination))   |

There is no page-size field: the coordinator draws results via HTTP/2 flow control and cancels with RST_STREAM when its page is full, so the owner never needs to know the page size.

`cursors` is a map, not a single start-id, because a per-node sub-query iterates several shards and each shard's stream resumes at its own position.

**Clause format.** `clauses` carries Blaze's parsed clause format — spec `:blaze.db.query/clauses` in `modules/spec/src/blaze/spec.clj`: a vector of disjunctions (AND across the vector), each disjunction a search clause `[code value+]` or a vector of those (OR), with an optional sort clause `[:sort code :asc|:desc]` allowed in first position only (the existing `d/type-query` convention). Values are the FHIR-level value strings (`"ge2020-01-01"`, `"http://loinc.org|8480-6"`); codes may carry modifiers (`"status:not"`). The same CBOR encoding the tx log already uses for the clauses of `conditional-delete` / `conditional-update` applies.

This level — below raw FHIR search parameters, above the compiled query plan — is deliberate:

- **Raw FHIR query parameters** would make every owner re-run the interaction layer. Result-parameter handling (`_count`, `_include`, `_sort` extraction, lenient mode) and parameter validation are coordinator concerns — `_include` follow-ups, paging, and Bundle assembly all live at the coordinator — and parse errors must surface once, pre-dispatch, as a proper `OperationOutcome`, not mid-stream on M nodes.
- **The parsed clause format** is exactly the `d/type-query` API boundary the owner executes anyway, already spec'd, readable in logs, and already a cross-node wire format: v2 tx commands ship search clauses in this same shape through the tx log.
- **The compiled query plan** (resolved search params, compiled values, scan/seek split) is tied to index internals and would couple node versions; it would also pre-empt the owner's planning freedom — each owner chooses its execution (including scan-sorted vs. buffered top-K, per [Sorting](#sorting)) from its own local statistics.

The coordinator parses and validates once, rejecting invalid parameters before any dispatch; each owner compiles and plans locally.

#### `/cluster/query` response

`200 OK`, `Content-Type: application/cbor-seq`, streamed. The stream follows the same discipline as state-sync: one header frame, then result frames, then a terminal frame.

```
header := { declined?:      map shard-id → node-id[],   // shards not read-owned here, with their current owners
            config-version: int }                        // advisory ClusterConfig.version refresh hint
result := { shard:       int,                            // owning shard of this result
            id:          internal-id (8),
            num-changes: int,                            // the matched (current-at-t) version
            sort-value:  value,                          // present iff the query sorts
            resource:    bytes }                         // materialized FHIR, internal CBOR
end    := { end: true }
error  := { error: { category, message } }
```

- **`header`** comes first so the coordinator acts on it before any results arrive: `declined` is the [routing-validation](#routing-validation) outcome — the shards this node no longer read-owns, each with the owners it currently sees — letting the coordinator re-dispatch them in parallel with consuming this stream. An empty/absent `declined` means all requested shards are served.
- **`result`** frames arrive in the stream's order key — internal-id, or `(sort-value, internal-id)` under `_sort` — already merged across the node's shards by the inner k-way merge. Because that merge interleaves shards, each result carries its `shard` explicitly; without it the coordinator could not maintain the per-shard continuation cursors. `id` serves the outer merge's tiebreak and becomes the cursor value (the materialized body carries only the logical id). `num-changes` identifies the matched version for follow-up calls — `/cluster/include` seeks need `(id, num-changes)` — sparing the coordinator a `ResourceAsOf` point read per result for a value the owner already holds from its index scan. `sort-value` is the outer merge key, shipped so the coordinator never re-extracts it from the body. `resource` is the fully materialized resource — storage transforms (field elision, internal-id references) reversed by the owner — in `blaze.fhir.spec` internal CBOR; the coordinator decodes to the internal FHIR model for Bundle assembly, and client-facing serialization happens at the FHIR layer as usual. Reference follow-ups are deliberately absent: `_include` / `_revinclude` are not part of the sub-query (see [Cross-shard `_include` / `_revinclude`](#cross-shard-_include--_revinclude)) — owners stream until cancelled and cannot know which results make the page, so per-result ref work here would be speculative.
- **`end`** signals clean exhaustion of all served shards. A connection close without `end` or `error` is truncation: the coordinator re-dispatches this node's shards from its current per-shard cursors. When the coordinator cancels with RST_STREAM (page full), no terminal frame is expected — the owner just stops.
- **`error`** is the in-band terminal for anomalies raised after streaming began (the HTTP status is already committed): the owner emits the anomaly's category and message and closes. The coordinator maps it onto the request's FHIR-layer error handling. Anomalies detectable before the first frame (malformed request, unknown `tid`) are ordinary HTTP error responses instead.

#### `/cluster/include` and `/cluster/rev-include` requests and responses

One POST per node owning shards of the page's matches (see [Cross-shard `_include` / `_revinclude`](#cross-shard-_include--_revinclude)) and per direction — the two endpoints mirror `blaze.db.api`'s `include` / `rev-include` one to one; a query using both `_include` and `_revinclude` issues both in parallel. Requests and responses are single CBOR maps — no streaming; payloads are bounded by the page. The split also lets each request carry exactly what its seek needs: forward refs are per *version*, while reverse rows are keyed by the version-less target.

**`/cluster/include` request:**

| Field      | Required | Data Type                                     | Description                                                                                                      |
|------------|----------|-----------------------------------------------|--------------------------------------------------------------------------------------------------------------------|
| `t`        | yes      | number                                        | the page's pinned snapshot `t`                                                                                   |
| `handles`  | yes      | map shard-id → `[internal-id, num-changes][]` | the page's matched versions, grouped by the shard that emitted them (`shard` / `num-changes` from the result frames); the shard-id is the seek prefix |
| `includes` | yes      | `[{c-hash, target-tid?}]`                     | `_include` specs: the reference search param, optional target-type filter (`_include=Type:param:Target`)         |

Per handle and spec the owner runs one local prefix seek on `ResourceReference` under `(shard-id, internal-id, num-changes, c-hash[, target-tid])`, collecting target internal-ids. The handle's `num-changes` selects the matched version's refs; targets need no validity check — they are identities, resolved to current versions by the coordinator.

**`/cluster/rev-include` request:**

| Field      | Required | Data Type                    | Description                                                                                                      |
|------------|----------|------------------------------|--------------------------------------------------------------------------------------------------------------------|
| `t`        | yes      | number                       | the page's pinned snapshot `t`                                                                                   |
| `handles`  | yes      | map shard-id → internal-id[] | the page's matched ids, grouped by the shard that emitted them; reverse rows are keyed by the version-less target, so no `num-changes` |
| `includes` | yes      | `[{c-hash, tid}]`            | `_revinclude` specs: the reference search param and the source type (`_revinclude=Source:param`)                 |

Per handle and spec the owner runs one local prefix seek on `ReferenceResource` under `(shard-id, internal-id, c-hash, tid)`, collecting source `(internal-id, num-changes)` pairs and keeping only sources current at `t` via the usual `num-changes` equality check against `ResourceAsOf`. That check's `ResourceAsOf` read also yields each source's `shard-id`; both ride back in the response.

**`/cluster/include` response:**

| Field      | Required | Data Type                | Description                                                                                                     |
|------------|----------|--------------------------|------------------------------------------------------------------------------------------------------------------|
| `refs`     | yes      | internal-id[]            | deduplicated set of referenced target ids across the batch                                                      |
| `declined` | no       | map shard-id → node-id[] | shards in `handles` this node no longer read-owns, with their current owners — same [routing validation](#routing-validation) as `/cluster/query`; the coordinator re-issues those shards' handles to a current owner |

**`/cluster/rev-include` response:**

| Field      | Required | Data Type                                  | Description                                                                                                     |
|------------|----------|--------------------------------------------|--------------------------------------------------------------------------------------------------------------------|
| `refs`     | yes      | `[internal-id, num-changes, shard-id][]`   | deduplicated set of referencing source versions, already resolved and currency-checked at `t`                   |
| `declined` | no       | map shard-id → node-id[]                   | as above                                                                                                        |

Both endpoints return ids, not bodies. The answering node does not in general own the resources it names — forward targets live wherever their own placement put them, and reverse *sources* live on their own subjects' shards even though the reverse *index rows* sit on the match's shard — so returning bodies would force owners into nested cross-shard fetches of their own. Ids also pay off where the owner does hold the body: the coordinator dedups the union across all nodes before any body moves (include targets are heavily skewed toward a few hot reference-data resources), and `:global-replicated` targets — the most common kind — then resolve as zero-transfer local reads on the coordinator itself.

The two `refs` shapes mirror what each direction's seek holds in hand — the same asymmetry as the requests. A forward target appears in `ResourceReference` as a version-less identity (references point at resources, not versions), so its current `num-changes` and shard only exist as a `ResourceAsOf` resolution at `t`. Owner-side that resolution would run per reference occurrence, pre-dedup, repeated across nodes for hot targets; coordinator-side it runs once per unique id (`ResourceAsOf` is global, so the reads are local either way) and doubles as the inclusion filter the coordinator must apply regardless — phantom targets (no `ResourceAsOf` row) and targets deleted at `t` (tombstone) drop out of the Bundle here. So `include` returns bare ids. The reverse currency check, by contrast, has already read each surviving source's `ResourceAsOf` row: `num-changes` and `shard-id` are in hand, and returning them — a few bytes per source on a page-bounded set — spares the coordinator any `ResourceAsOf` reads for `rev-include`; sources arrive resolved, ready for body fetching. Cross-node dedup keys on the internal-id; tuples for the same source from different nodes are identical, since all owners answered at the same pinned `t`.

The multi-node source is not exotic: a multi-valued reference parameter fans one source across every target's shard by construction. `GET /Patient?…&_revinclude=Group:member` with a cohort `Group` referencing member Patients on several shards is found by each member shard's reverse scan and returned by every dispatched node holding a page match — deduplicated to one Bundle entry at the coordinator, whose body read is then local (`Group` is `:global-replicated`). Same pattern: `List:item`, `Appointment:actor`, `CareTeam:participant`. Single-valued reference params (`Observation:subject`) cannot duplicate — one reference, one shard.

Either way each direction yields one deduplicated set; Bundle assembly marks every included resource `search.mode = include` regardless of which spec produced it. Errors are ordinary HTTP error responses — the responses are single CBOR items, so no in-band error framing is needed.

### Read Pipeline

Any node accepts FHIR requests over the public port and becomes the **coordinator** for that request. The coordinator uses globally-replicated metadata to resolve routing and then dispatches sub-queries over the cluster channel to one or more owner replicas. Owners materialize their shard's matched resources using the v2 materialized-resource cache (which lives on owners only — see [Cache Topology](#cache-topology)) and stream finished FHIR back; the coordinator merges and assembles the response Bundle.

#### Routing

For a request that names a logical id:

```
internal-id ← LogicalIdToInternalId[(tid, logical-id)]              (local, Caffeine-cached)
asof-row    ← ResourceAsOf seek (internal-id, t-desc = current-t)    (local, block-cache hit)
shard       ← asof-row.shard-id
nodes       ← ClusterConfig.assignment[shard]                        (local, in-memory)
target      ← pick one replica from nodes
```

If `target == self`, dispatch sub-query to self (degenerate, single-node case). Otherwise, dispatch to `target` over the cluster channel.

For a request without a logical id (`/Observation?…`, `/_history`), the coordinator skips the first two steps and goes to the scatter-gather pattern.

#### Single-shard reads

Instance reads (`GET /Type/{id}`, `vread`, `_history` for non-re-subjected resources), compartment-scoped reads (`Patient/{X}/$everything`, `Patient/{X}/Observation?…`, single-shard CQL `Patient` context):

```
coordinator                                  owner replica
─────────────────                            ───────────────
resolves shard locally                       receives sub-query on /cluster/query
                                             with shards = [single shard]
                                              
issues /cluster/query with                   runs full FHIR query against local
shards = [resolved-shard], t                 indices, materializes results (uses
                                             local materialized-resource cache)
                                             streams CBOR-encoded FHIR resources
                                             (one CBOR item per resource)
assembles Bundle from received
resources, returns to client
```

The owner does the FHIR work; the coordinator handles Bundle assembly and any cross-shard `_include` follow-ups.

#### Scatter-gather (multi-shard) reads

Type search (`GET /Observation?…`), system history, cluster-wide CQL:

```
coordinator                                          per-node sub-query
─────────────────────                                ────────────────────────────────
for each shard s ∈ relevant-shards:                  opens parallel iterators on
    replicas[s] ← ClusterConfig.assignment[s]        each owned shard's CF prefix
    picked[s]   ← pick one read-serving replica (:owned/:outgoing, not :incoming)
                                                     runs the v2 query planner
group picked by node-id, producing                   per-shard, materializes results
by-node = node → [list of shards]                    
                                                     k-way merges per-shard streams
for each node n with shard-list L:                   
    POST /cluster/query with                         streams CBOR resources back
    shards = L, t = pinned-t                         with HTTP/2 flow control
    (parallel)                                       
                                                     pauses send when window full
k-way merges per-node streams,                       (back-pressure)
emits to client until page-size                      
                                                     on RST_STREAM (coordinator
once page reached:                                   page full), closes shard
    RST_STREAM all node streams                      iterators, scan stops
    build continuation token from                    
    per-node + per-shard cursors                     
```

**Dispatch is per-node, not per-shard.** A node owning 32 shards receives one sub-query with all 32 in `shards` and iterates them in parallel internally. Cluster-wide HTTP requests for a full-cluster query: `M` (one per node) instead of `N` (one per shard). For `:patient-scoped` types, `relevant-shards` additionally carries the `0xFFFF` sentinel — assigned to exactly one node — covering versions whose subject didn't resolve (see [Merge, ordering, and dedup](#merge-ordering-and-dedup)).

**Routing is validated per shard, not by config version.** The owner serves only the shards in `L` it still read-owns and reports any it no longer owns (with their current owners), so the coordinator re-dispatches just those — see [Routing validation](#routing-validation). Config changes touching other shards never invalidate an in-flight query.

**Two-level merge.** Per-shard streams merge inside each node first; per-node streams merge at the coordinator. Both stages use the same k-way merge implementation; the only difference is whether streams come from local iterators or HTTP/2 responses.

**Streaming + cancellation** avoid over-fetching. Asking each node for the full page size would have nodes materialize `P` resources each while the coordinator uses `~P/M`; asking each for `P/M` underfills on skewed result sets. Streaming with HTTP/2 back-pressure and RST-STREAM cancellation lets each node scan exactly as far as the coordinator drew.

#### Merge, ordering, and dedup

The cross-shard merge is a **merge, not a union** — owners hand the coordinator streams that are already disjoint, so the coordinator never deduplicates across shards.

**The root invariant is schema-level: `ResourceAsOf` records exactly one `shard-id` per version.** The value field carries a single 2-byte `shard-id` — ownership is a total, single-valued function of the version, fixed at apply time and not representable any other way. `ResourceAsOf` is a Global CF, so at any pinned `t` every node resolves, locally, each resource to its current version and that version to its unique owner shard. Disjointness of the per-shard streams derives from this:

- **Owner-anchored rows live on that shard.** Apply writes a version's `Resource` / `SearchParamValueResource` / `ResourceSearchParamValue` / `ResourceReference` rows under the version's `shard-id` — the same value later read back from `ResourceAsOf`.
- **Owners emit resolved current handles, not raw index hits.** Each owner runs the full local query — the `or`-disjunction union (`ordered-index-handles`, *distinct and id-ordered*) and the `num-changes`-equality validity check against `ResourceAsOf` — and streams distinct, current-version handles in the query's order key (internal-id by default, `(sort-value, internal-id)` under `_sort`). The validity check discards stale entries left on former owner shards (e.g. the pre-subject-change version after a `$merge`), so the only shard that can emit a resource is the unique owner of its current version.
- Hence no two shard streams ever carry the same internal-id. The two-level merge differs only here: the **inner** (per-shard) level deduplicates via the `or`-union; the **outer** (cross-shard) level cannot collide and does not.

**Three dispatch invariants** complete the proof on the coordinator side:

1. **One replica per shard.** With `R > 1` the coordinator queries exactly one replica of each shard; replicas are never double-scanned.
2. **`:global-replicated` types are never scattered.** Their data is a full copy on every node, so a type search on such a type is a single-node local query (any node holds the complete result). Scattering it would return the same rows from every node.
3. **The `0xFFFF` prefix is dispatched to exactly one node.** A `:patient-scoped` version whose subject doesn't resolve carries `shard-id = 0xFFFF` and is physically present on every node — the one case where a single-valued shard-id does not mean a single location. Those rows are real results of a type search, so the coordinator adds the sentinel to exactly one dispatched node's `shards` list; routing validation treats `0xFFFF` as read-owned by every node. Because the anchor *value* is still unique, exactly-once dispatch remains trivial.

If any invariant were violated the coordinator *would* have to union and deduplicate — which is precisely why they are invariants, not optimizations.

**Compartment indices are multi-shard by design — and never cross-shard-merged.** `CompartmentResource` / `CompartmentSearchParamValueResource` anchor on the member patient's shard, so a version in K compartments has rows on K shards. This never meets the merge because compartment queries name a single patient and dispatch to that patient's shard alone; their safety is a dispatch-shape fact, not an anchoring fact.

**Sorting across shards.** Under `_sort`, each owner delivers its shard's results in `(sort-value, internal-id)` order and the coordinator k-way-merges on the sort value carried with each streamed result, with internal-id breaking ties. *How* an owner produces that order is its own planner's cost decision per [Sorting](#sorting): scan-sorted over its `SearchParamValueResource` slice (`shard-id` prefix, then `c-hash, tid, value, …`) or buffered top-K over its filter matches. Per-shard result size and cardinality differ, so the chosen mode can differ shard to shard and page to page; the stream contract hides it from the coordinator, and the scan-to-buffered bail-out runs per shard independently. The per-shard continuation cursor — a bare internal-id — resumes either mode; the sort resume bound is re-derived at the owner (see [Pagination](#pagination)). The *sortable ⇔ value-ordered index* constraint guarantees every shard has the scan-sorted fallback for broad filters, keeping the merge streaming with no whole-result buffering anywhere.

**Reverse-reference paths are the exception and need their own treatment.** `ReferenceResource` anchors on the *target's* shard, so a source version referencing targets on different shards is listed on each of them. For `_revinclude` this is harmless: included resources are deduplicated at Bundle assembly (bounded by page size), exactly as with a single shard. For `_has`-driven primary matches it is a genuine duplicate source — the same source can be emitted by every shard owning one of its matching targets — so `_has` cannot ride the dedup-free merge; it needs coordinator-side dedup or a distinct execution plan, to be specified when the chained / `_has` / composite paths are detailed, see [Q18](#q18-chained-search-and-_has-across-shards).

#### Pagination

The continuation token (`__page-id` from v2) carries:

- The pinned `t` for cross-page snapshot consistency.
- For each dispatched node, the per-shard cursor — the last-emitted internal-id per shard the node iterated (a bare start-id, as in v1).
- The sort field (if any) and a query-hash for safety.

Encoded as CBOR + base64url. Worst-case size for an all-shards query on a 256-shard cluster: ~3 KB; typical queries (touching a handful of shards) are well under 1 KB.

On resume, the coordinator re-issues per-node sub-queries with the same `shards` lists and per-shard cursors. Under `_sort` each owner re-derives its resume bound `(sort-value, internal-id)` from the cursor id with one point read at the pinned `t` — deterministic, since the snapshot is immutable across pages — then seeks its iterators and resumes the k-way merge. A cursor resource purged between pages makes its token unresolvable; the request fails cleanly rather than mis-positioning (the same rare degradation v1 paging has under purge).

#### Cross-shard `_include` / `_revinclude`

Include processing keeps its v1 API boundary: `_include` / `_revinclude` are not query clauses — the interaction layer resolves them after the query, against the page's matches, through `blaze.db.api`'s include surface, which is unchanged. Under sharding the coordinator implements that resolution over the cluster channel rather than folding it into the sub-query, for two reasons:

- **Page membership is unknown to owners.** Owners stream until the coordinator cancels, so per-result ref work at the owner would be speculative — paid for results past the page boundary, and for `_revinclude` a wasted reverse-ref scan per over-scanned result. Include resolution inherently operates on the fixed page.
- **Both ref indices of a match are anchored on its own shard.** For a matched resource X, forward refs (`ResourceReference`, sharded by source) and reverse refs (`ReferenceResource`, sharded by target) both live on `shard(X)` — the shard that emitted X. Ref lookups therefore route exactly like the results came in.

The coordinator's include step, once the page is fixed:

1. Group the page's matched handles by the emitting shard's owning node.
2. One `POST /cluster/include` and/or `/cluster/rev-include` per node — issued in parallel when a query uses both — carrying that node's share of the page's handles, the corresponding specs, and the pinned `t` (requests and responses defined under [Cluster Channel](#cluster-channel)). The owner answers with the deduplicated set of referenced (`include`) or referencing (`rev-include`) internal-ids.
3. Dedup across nodes. `include` target ids are resolved to shard and current `num-changes` locally via `ResourceAsOf`, dropping phantoms and targets deleted at `t`; `rev-include` sources arrive already resolved.
4. Fetch bodies for what isn't already local: `:global-replicated` targets (Practitioner, Organization, Medication — the most common include targets) and own-node residents are local reads; only genuinely remote `:patient-scoped` resources go through `/cluster/body/...`, grouped per node. Subject-path includes are typically same-shard as their source, so most pages need few or no body RPCs.
5. Stitch into the final Bundle with `search.mode = include`.

#### Cache Topology

| Cache                       | Where                    | Holds                                            | Invalidation                       |
|-----------------------------|--------------------------|--------------------------------------------------|------------------------------------|
| Materialized resource cache | Owner replicas only      | `(internal-id, num-changes) → materialized FHIR` | None — stable key, immutable value |
| `LogicalIdToInternalId`     | Every node (global)      | `(tid, logical-id) → internal-id`                | None — append-only                 |
| `InternalIdToLogicalId`     | Every node (global)      | `internal-id → (tid, logical-id)`                | None — append-only                 |
| CQL expression cache        | Owner replicas only      | `(expression, shard) → Bloom filter`             | None — staleness handled by guards at use ([Per-shard Bloom-filter cache](#per-shard-bloom-filter-cache)) |
| RocksDB block cache         | Each node (its own data) | Hot SST blocks for sharded + global CFs          | LRU                                |

The materialized-resource cache deliberately lives only at owners: a resource on `shard(X)` is cached on the `R` replicas of `shard(X)`, so every coordinator forwarding to one of those replicas benefits from a centralized cache for that shard. Per-coordinator caching would replicate hot sets across `M` caches with `R/M` effective coverage.

For optional within-shard cache stickiness, the coordinator can use `hash(internal-id) mod R` to pick a primary replica deterministically — see [Future Work](#future-work).

### Database API under Sharding

The tables below describe the API as of June 2026, see [Q24](#q24-changes-in-blaze-since-the-drafts).

The FHIR REST handlers, CQL, and the admin jobs consume the database exclusively through `blaze.db.api` (`modules/db/src/blaze/db/api.clj`). The [Read Pipeline](#read-pipeline) describes the cluster mechanics; this section walks the API surface function by function and answers a sharper question: **can sharding hide entirely behind the existing API, or does the API have to change?**

The answer: the API survives almost unchanged. The [CF placement](#cf-placement-classes) split carries the result — identity (`LogicalIdToInternalId` / `InternalIdToLogicalId`), version metadata (`*AsOf`), transaction metadata (`TxSuccess` / `TxError` / `TByInstant`), and stats are globally replicated, so **every operation on resource handles, history, and totals is a local read on any coordinator**. Sharding surfaces only where search execution, body access, per-version index rows, or index writes are involved. The concrete deltas: two API additions (batched `include` / `rev-include`), one redefinition (`explain-query`), one operational redesign (`re-index`), and three functions constrained to owner-local use (`patient-compartment-last-change-t`, matcher evaluation, per-handle `include` / `rev-include`).

#### Function-by-function

**Node-level.**

| Function | Sharding effect |
|---|---|
| `db` | Returns a value at the coordinator's local `head(TxSuccess)` — node state, local, unchanged. The value's `t` governs all sub-queries; lagging owners sync up to it ([Read Consistency](#read-consistency)). |
| `sync` (0-arity) | Asks the tx log for the last **submitted** `t` (the tx log is global) and waits locally. Unchanged. (The api.clj docstring says "complete" where the semantics are "submitted" — worth fixing independently of sharding.) |
| `sync` (with `t`) | Local wait on `head(TxSuccess)`. Unchanged. The same wait runs owner-side per sub-query. |
| `transact` | Submission to the global tx log; the result wait runs on local `TxSuccess` / `TxError` (Global CFs, applied by every node). Unchanged. |
| `changed-resources-publisher` | Publishes resource *handles* derived from `TypeAsOf` at each new `t` — a Global CF, fully local. Consumers pulling bodies pay the normal `pull` routing; the job machinery's Task resources carry `shard-id = 0xFFFF` (no resolvable subject) and are local everywhere. |
| `node`, `as-of`, `since`, `since-t`, `t`, `basis-t`, `as-of-t`, `tx` | Pure accessors or point reads on `TByInstant` / `TxSuccess` — Global CFs, local. |

**Instance-level.**

| Function | Sharding effect |
|---|---|
| `resource-handle` | `LogicalIdToInternalId` + `ResourceAsOf` point reads — Global CFs, zero RPC on any node. The returned handle carries the version's `shard-id` from the `ResourceAsOf` value; that field is what routes every later body access. |
| `resource-handle?`, `deleted?` | Pure. |

**Type- and system-level.**

| Function | Sharding effect |
|---|---|
| `type-list`, `system-list` | Current-resource enumeration over Global CFs (`LogicalIdToInternalId` scan + `ResourceAsOf` currency check — the same pattern as the `_id` sort in [Sorting](#sorting)). Fully local; only body pulls fan out. |
| `type-total`, `system-total` | `TypeStats` / `SystemStats` — Global, O(1), local. |
| `type-query`, `system-query`, `compile-type-query`, `compile-system-query`, `-lenient` variants | Compilation is local (the search-param registry is code). Execution is the scatter-gather path over `/cluster/query`; the returned reducible is fed by the two-level merge. The single `start-id` argument seeds a multi-shard resume correctly: every shard's stream is emitted in the query's order key, so each owner seeks to `≥ start-id` and the merge resumes. The per-shard cursors in the continuation token are an optimization of exactly this seek, not an API requirement. |
| `compile-type-matcher`, `compile-system-matcher` | Compilation local; evaluation is owner-local — see [Matchers](#matchers). |

**Compartment-level.**

| Function | Sharding effect |
|---|---|
| `compartment-type-list`, `compartment-query`, `compile-compartment-query`, `-lenient` | Single-shard dispatch: `shard(patient-logical-id)` is computable locally before any DB read. The whole query runs on one owner. |
| `patient-compartment-last-change-t` | `PatientLastChange` is **Sharded** by patient; for a non-owned patient this would be a remote point read behind a synchronous signature. Its only consumer (`blaze.elm.resource` — the CQL Bloom-filter staleness guard) runs owner-local under the CQL fan-out, so the function is **constrained to owner-local use**. A future coordinator-side caller would force an async variant. |

**Common query functions.**

| Function | Sharding effect |
|---|---|
| `count-query` | Per-shard streams are disjoint (single `shard-id` per version — see [Merge, ordering, and dedup](#merge-ordering-and-dedup)), so per-shard counts sum. Needs a count mode on `/cluster/query` (owners count instead of materializing — a protocol addition, not an API change). Already returns a future. |
| `execute-query` | See `type-query`; a pre-compiled query ships as the parsed clause format the channel already carries. |
| `explain-query` | **Redefined.** A single plan no longer exists: each owner plans its shards independently and may pick a different execution mode per shard and per page. Returns the coordinator's dispatch plan (touched shards, picked replicas, sentinel handling), optionally with per-shard plans collected from owners. |
| `matches?`, `matcher-transducer` | Matchers post-filter handles by reading their `ResourceSearchParamValue` rows — a **Sharded** CF, owner-anchored. See [Matchers](#matchers). |
| `query-clauses`, `matcher-clauses` | Pure. |

**History.**

| Function | Sharding effect |
|---|---|
| `instance-history`, `type-history`, `system-history`, `changes` | Driven entirely by `ResourceAsOf` / `TypeAsOf` / `SystemAsOf` — Global CFs. **The whole `_history` surface is sharding-oblivious at the handle level: fully local, zero RPC.** Each entry carries its per-version `shard-id`, so the subsequent `pull-many` routes every version to its owner — including resources whose versions live on different shards after a subject change. |
| `total-num-of-instance-changes`, `total-num-of-type-changes`, `total-num-of-system-changes` | Global CFs / stats. Local. |

**Include and everything.**

| Function | Sharding effect |
|---|---|
| `include`, `rev-include` | Both ref indices of a handle anchor on the handle's own shard, so for a non-owned handle the prefix seek is remote, and the per-handle signature would put one RPC inside every page-iteration step — see [Batched include / rev-include](#batched-include--rev-include). |
| `patient-everything` | Compartment-scoped: routed wholesale to the patient's owner. Supporting resources are `:global-replicated` (local at the owner); secondary-membership bodies are the owner's cross-shard fetches. |

**Batch DB and pull.**

| Function | Sharding effect |
|---|---|
| `new-batch-db` | Snapshot/iterator reuse is a node-local optimization; remote sub-queries open per-call iterators at the pinned `t` on owners. The contract (AutoCloseable, stable view at `t`) holds regardless: versions `≤ t` are immutable. |
| `pull`, `pull-content` | The handle's `shard-id` routes: local read, `/cluster/body` RPC, or local for `0xFFFF`. Already async — the signature fits sharding as-is. |
| `pull-many` | Handles group by owner node for batched body fetches. Handles that came out of a query stream already carry their materialized resource ([prefetched bodies](#handles-carry-prefetched-bodies)) — then this is zero-RPC. `:variant` / `:elements` projection applies at the owner or coordinator. |

**Re-index.**

| Function | Sharding effect |
|---|---|
| `re-index-total` | Counting over Global CFs. Local. |
| `re-index` | **Not transparent** — see [Re-index under sharding](#re-index-under-sharding). |

#### Handles carry prefetched bodies

Owners stream fully materialized resources ([`/cluster/query` response](#clusterquery-response)), but the API contract is handles-then-`pull-many`. The reconciliation: a handle that arrives via a sub-query stream carries its already-materialized resource, and `pull` / `pull-many` on such a handle is a map lookup. Without this, every search would degrade into a second round of per-resource body RPCs. Handles minted locally (`resource-handle`, history, `type-list`) carry no body and pull through the normal shard routing.

#### Reducible collections over the network

`execute-query` results, the history collections, `include` / `rev-include`, and `patient-everything` return synchronous reducibles. Under sharding their reduction blocks on HTTP/2 streams and can fail mid-reduce with network anomalies — v1 reducibles can already throw from RocksDB read errors, but the failure modes become far more common. Two contract notes: the declined-shard re-dispatch of [routing validation](#routing-validation) happens invisibly inside the reduction; and a network failure that survives re-dispatch surfaces as an anomaly from the reduce, exactly as a storage error does today.

#### Matchers

Matchers evaluate by reading the handle's `ResourceSearchParamValue` rows, which live on the handle's owner shard. Three call-site families, three answers:

- **CQL retrieves** (`blaze.elm.compiler.queries`) — run owner-local under the [CQL fan-out](#cql-fan-out), where every evaluated handle's rows are local. No change.
- **The read-only-resource check in `tx_indexer.verify`** — runs at apply on every node against `db(t-1)` handles whose rows may be on non-owned shards. It is a deterministic search-clause check against `db(t-1)` — exactly the shape of conditional-clause resolution — and rides the same [cross-shard fan-out](#conditional-clause-cross-shard-fan-out).
- **A future coordinator-side caller** would need either owner-side evaluation (ship handle + clauses to the owner; the channel already carries both shapes) or body-based matching (evaluate clauses against the materialized body in hand). Nothing in scope needs this today; the choice is an open design question (see [Future Work](#future-work)).

#### Batched include / rev-include

`d/include` and `d/rev-include` are per-handle, and the interaction layer's include step iterates a page of handles. Per-handle RPCs would put one network round-trip inside every iteration; the cluster design batches per node instead (`/cluster/include`, `/cluster/rev-include` — see [Cross-shard `_include` / `_revinclude`](#cross-shard-_include--_revinclude)). The API therefore grows two batched entry points:

- `include-many` — a page of handles plus include specs → the deduplicated set of target handles.
- `rev-include-many` — a page of handles plus rev-include specs → the deduplicated, currency-checked set of source handles.

`modules/interaction/src/blaze/interaction/search/include.clj` ports to the batched functions. The per-handle `include` / `rev-include` remain — correct on any node, efficient on the handle's owner, and the degenerate single-handle case of the batch. Owner-local traversals (CQL, `patient-everything`) keep using them directly.

#### Re-index under sharding

`d/re-index` writes search-param index rows directly through the resource indexer — into Sharded CFs. Only a shard's owners can rewrite its rows, and all `R` replicas must, so re-index becomes a **per-owner operation over owned shards**, and the single `(start-type, start-id)` cursor stops describing cluster progress:

- The `job-re-index` job becomes a coordinator: it fans the work out per node over the cluster channel; each node re-indexes the resources of its owned shards with a local cursor.
- Progress is tracked **per shard**, not per node, so a shard move during a re-index job doesn't lose the shard's progress: the new owner resumes from the job's recorded per-shard cursor. The moved data includes whatever rows the old owner already rewrote, and re-indexing is idempotent per row, so overlap is harmless.
- `re-index-total` stays a local count.

#### Summary of the API

| Category | Functions |
|---|---|
| Fully transparent, fully local | `db`, `sync`, `transact`, `changed-resources-publisher`, all accessors, `resource-handle`, `type-list` / `system-list`, all totals and stats, the entire history surface, all compile functions |
| Transparent, with cluster work behind the API | `type-query` / `system-query` / `execute-query` / `count-query` (scatter-gather), compartment queries (single-shard dispatch), `pull` / `pull-content` / `pull-many` (shard-routed), `patient-everything`, `new-batch-db` |
| Redefined semantics | `explain-query` (dispatch plan + per-shard plans) |
| API additions | `include-many`, `rev-include-many` |
| Constrained to owner-local use | `patient-compartment-last-change-t`, `matches?` / `matcher-transducer`, per-handle `include` / `rev-include` (efficiency) |
| Operational redesign | `re-index` (per-owner execution, per-shard progress) |

### CQL Fan-Out

CQL `Patient`-context evaluation is the highest-value path for sharding. The pipeline of each node already evaluates per-patient in parallel within one JVM (see [CQL pipeline](../docs/implementation/cql.md)); sharding adds a layer of cluster-wide parallelism on top.

Population-level evaluation always runs over the complete patient population — there is no evaluation over an enumerated subset of patients (v1 semantics carry over). That makes the dispatch patient-free: the coordinator never enumerates or ships patient ids; a sub-query names shards, and each owner derives its shards' patients locally (see [Owner-local patient enumeration](#owner-local-patient-enumeration)). Single-subject evaluation (`$evaluate-measure?subject=…`, `reportType=subject`) is not a fan-out at all — it routes to the subject patient's shard like any other compartment-scoped read (see [Single-shard reads](#single-shard-reads)).

```
1. Coordinator pins t (Read Consistency), resolves the Measure and its Library
   at t, and translates + compiles the CQL library (unchanged pipeline) —
   validation only, so bad measures and libraries fail once, pre-dispatch, as a
   proper OperationOutcome.
2. Coordinator picks one read-serving replica per shard and groups shards by
   node — the same dispatch shape and per-shard routing validation as
   scatter-gather reads.
3. Dispatch one sub-query per node carrying:
   - the Measure (internal-id)
   - the evaluation parameters (measurement period, report type)
   - the node's shard list
   - the pinned t
   over POST /cluster/cql.
4. Each node resolves the Measure and Library locally at t (both are
   :global-replicated), compiles the library against its local database node,
   enumerates the patients of its assigned shards locally, and runs the
   unchanged measure-evaluation path over that patient set using the existing
   Parallel Patient Context Evaluation. Every patient is local; every retrieve
   hits local indices; every same-compartment reference target is local. No RPC
   during evaluation (but see Q13).
5. Each node returns a partial MeasureReport covering its patient set.
6. Coordinator merges the partial MeasureReports component-wise and computes
   derived values (see Merging partial MeasureReports).
```

For a deployment with `M=10` nodes and `N=256` shards evaluating a library across 10M patients, the work fans out to 10 nodes × ~25 shards/node = ~250 concurrent evaluators, each on ~40k patients. Wall-clock time is bounded by the slowest shard, not by the total patient count.

#### Owner-local patient enumeration

Each owner derives the patient set of an assigned shard locally: scan `LogicalIdToInternalId` under the `Patient` tid prefix (a Global CF — local read, logical-id-ordered), compute `shard(logical-id)` per entry, keep entries whose shard is in the sub-query's `shards` list, and drop phantoms and patients deleted at the pinned `t` via the same current-version validity check against `ResourceAsOf` that every read path applies — the `_id` sort uses this identical pattern (see [Sorting](#sorting)). The filter is exact because `:patient-root` placement is a pure function of the logical id: every version of a Patient lives on `shard(logical-id)`, and a Patient never carries the `0xFFFF` sentinel. The scan touches every patient id cluster-wide on each dispatched node, but it is a sequential local read over a dense, well-cached CF plus a per-entry hash — negligible next to expression evaluation.

#### `/cluster/cql` request and response

The sub-query names the Measure rather than carrying expression-level instructions. Measure evaluation is more than a list of expressions — population criteria, stratifiers (including multi-component ones), scoring, and report structure all live in the Measure — and `Measure` and `Library` are `:global-replicated`, so every owner resolves exactly the same bytes with a local read at the pinned `t`. Each owner runs the complete, unchanged measure-evaluation path over its patient set; the wire stays at the FHIR level: Measure identity in, MeasureReport out. Translation and compilation run per owner — deterministic, since every node compiles the same library bytes with the same build.

Request — a single CBOR map:

| Field         | Required | Data Type                          | Description                                                                          |
|---------------|----------|------------------------------------|--------------------------------------------------------------------------------------|
| `measure`     | yes      | internal-id (8)                    | the Measure to evaluate, resolved locally to its version current at `t`              |
| `period`      | yes      | `[date, date]`                     | the measurement period (`periodStart` / `periodEnd`)                                 |
| `report-type` | yes      | `"population"` \| `"subject-list"` | determines whether populations carry counts or subject internal-id lists             |
| `shards`      | yes      | shard-id[]                         | the shards this node must evaluate                                                   |
| `t`           | yes      | number                             | pinned snapshot `t` ([Read Consistency](#read-consistency))                          |

Response — a single CBOR map (no streaming: a partial report is small, and subject lists ride as packed 8-byte internal ids bounded by the node's patient count):

| Field      | Required | Data Type                     | Description                                                                                                       |
|------------|----------|-------------------------------|--------------------------------------------------------------------------------------------------------------------|
| `report`   | yes      | MeasureReport (internal CBOR) | the partial report over this node's patient set; under `subject-list`, each population carries its subjects as an internal-id array in place of a `List` reference |
| `declined` | no       | map shard-id → node-id[]      | shards not read-owned here, with their current owners — same [routing validation](#routing-validation) as `/cluster/query`; the coordinator re-dispatches those shards to a current owner |

Errors are ordinary HTTP error responses — the response is a single CBOR item, so no in-band error framing is needed.

#### Merging partial MeasureReports

Partial reports are structurally congruent — every node evaluated the same Measure at the same `t`, so groups, populations, and stratifiers align by position and code. The merge is component-wise:

- **Population counts** sum.
- **Strata** merge by stratum value, counts summing; a stratum absent in one partial report contributes zero.
- **Subject lists** (`reportType=subject-list`) concatenate — they are disjoint by shard. The coordinator resolves the internal ids to logical ids, creates the final `List` resources in a regular transaction, and references them from the merged report.
- **Derived values are computed, never merged.** A derived value such as a proportion `measureScore` is not additive; the coordinator computes it from the merged population counts.

#### Per-shard Bloom-filter cache

v2 keeps the expression cache of CQL: one Bloom filter per cacheable `exists` expression, holding the patients for which the expression evaluated to true, consulted to skip whole-expression evaluations per patient. The cache is keyed by the expression form alone — the database state a filter was built on is carried *in* the filter as its creation `t`, not in the cache key — and two guards make using a possibly-stale filter sound:

- **Per-patient staleness.** A filter's negative answer is bypassed for any patient whose compartment changed after the filter was built (`PatientLastChange` check at evaluation time).
- **No filters from the future.** A filter built on a database state newer than the evaluation's database can't be used to draw conclusions about that older state. Such filters are not attached in the first place — the attach pass sees the cache through a view bounded by the evaluation `t` — with the same check repeated at evaluation time as the semantic backstop.

Under sharding the cache splits by shard and both guards stay owner-local:

- **Keying and placement.** One filter per `(expression, shard)`, on the shard's owner replicas, built over the shard's patient subset via the same owner-local enumeration the sub-query evaluation uses. Tying filters to shards rather than to a node's owned-shard set keeps ownership changes clean: a shard move invalidates exactly that shard's filter, nothing else.
- **Local guards.** `PatientLastChange` is sharded by patient, so the per-patient staleness check is a local index read on the owner. The future-filter bound is the sub-query's pinned `t`.
- **Interaction with pinned `t`.** Sub-queries evaluate at the coordinator's pinned `t`, which can trail this owner's local head. A filter created or refreshed at the owner's head is therefore briefly newer than an incoming pinned-`t` evaluation and is simply not attached until the query's `t` catches up — a short warm-up window, not an error. The common case is unaffected: filters live for many hours between refreshes, so a filter's `t` is normally far below any query's `t`.
- **Persistence and shard moves.** Filters are derived, node-local data (an in-memory cache over a node-local persistent store, now keyed with a `shard-id` prefix). They are not part of state-sync: after a shard move the new owner builds the shard's filters lazily on first use, and the old owner drops the moved shard's entries with the same `RangeDelete` prefix cleanup as the sharded data CFs.

Cache memory and filter-build work total roughly the same as with a single shard — each shard's filter covers `1/N` of the patients — but are distributed across nodes, matching the per-shard query traffic each owner sees.

#### Cross-patient CQL

A CQL library that does cross-patient correlation (e.g. care-team-wide logic) cannot be evaluated independently per shard. For these, the coordinator falls back to pulling the relevant cohort into one node and evaluating centrally — the same path a single node uses. The shard-parallel path is for the common case of per-patient logic.

### Read Consistency

Each node has its own `head(TxSuccess)` — its position in the single global transaction order. Database acquisition stays entirely local to the coordinator:

- `d/db` returns a value at the coordinator's local head. No communication, no blocking. This is the default read acquisition (below).
- `d/sync` with `t` waits for the local head to reach a supplied `t` (session tokens, continuation tokens, vread).
- `d/sync` (0-arity) asks the tx log for the `t` of the last **submitted** transaction and waits for the coordinator's local head to reach it. The semantics are *submitted*, not *applied* — the tx log is the one serialization point, and a submitted transaction is already ordered. This is the strong-mode acquisition (below): a read acquired this way sees every write submitted anywhere before the call, with no client cooperation.

**The db value's `t` is chosen once, locally, by the coordinator.** Sub-queries carry that exact `t`; there is no cross-node `t` negotiation. An owner whose head still trails a sub-query's `t` syncs up before serving — the cluster-server handler waits for its local head to reach `t` before opening iterators, the same wait `d/sync` with `t` performs. The wait is bounded by the owner's apply lag on the shared log and cannot deadlock: the transaction at `t` is already in the log, and the owner will reach it. Reads at the pinned `t` need no snapshot coordination because versions at `t' ≤ t` are immutable; the single-partition tx-log guarantees that all shards' data at one `t` forms a coherent global snapshot.

**Replica selection is head-aware.** For each touched shard the coordinator prefers a read-serving replica whose head is already known to be `≥ t`; head observations piggyback on every cluster-channel response, so the coordinator's view of peer heads refreshes continuously at no extra cost. When no replica of a shard is known to have reached `t`, the coordinator dispatches to the freshest one and the owner-side sync covers the residual gap. Backstop: if every replica of a touched shard lags `t` beyond a configurable freshness threshold, the coordinator waits briefly or returns `412 Precondition Failed` (operator policy).

#### Default read acquisition: the local head

FHIR reads acquire the database with `d/db` — a value at the coordinator's last committed `t`. Reads never contact the tx log: **reads do not coordinate with writes.** Read latency and read availability are properties of the serving node (plus its owner sub-queries), the write path is touched by writers only, and a tx-log outage leaves reads running. This is Datomic's read model \[[Datomic](#references)\]: ambient reads at the peer's basis-`t`, with freshness carried explicitly where causality requires it.

The local head already guarantees a lot:

- **Consistent-prefix snapshots.** A db value at the local head is a correct historical state of the entire database — never torn — because there is one global `t` order and versions `≤ t` are immutable.
- **Per-node monotonic reads.** A node's head only advances; a client sticky to one coordinator gets monotonic reads for free.
- **Same-node read-your-writes.** `d/transact` completes only after the local node has committed the transaction, so a client that writes and reads through the same node always sees its own write. With load-balancer stickiness this covers most clients with no further mechanism.

What it does not guarantee is **cross-node** read-your-writes and monotonicity: a write through node A followed by a read through node B can miss the write while B's head trails A's. Session tokens close that gap.

#### Session tokens (cross-node read-your-writes)

The client carries the `t` of its last write, and every read syncs the serving node to at least that `t` — `d/sync` with `t`, a bounded local wait, still no tx-log contact. This is Datomic's basis-`t` model \[[Datomic](#references)\], and the guarantee class is the *session guarantees* of Terry et al. — read-your-writes plus, with a max-seen token, monotonic reads \[[Terry 1994](#references)\]. The freshness information travels with the client instead of being fetched from a central point, so reads stay coordination-free. Both transport directions have natural homes in the existing HTTP surface:

- **Server → client: standard FHIR already carries the token.** Blaze's `versionId` *is* the transaction's `t`. Every successful write returns it in the `ETag` header (`W/"<t>"`), the `Location` header (`.../_history/<t>`), and `meta.versionId`; in a transaction Bundle, each entry's `response.etag` carries it. Read responses carry the served `t` as a response header (and inside the continuation token), so a client that tracks the maximum `t` it has seen extends read-your-writes to monotonic reads across coordinators.
- **Client → server: a `Prefer` extension preference** \[[RFC 7240](#references)\].

  ```
  Prefer: blaze-min-t=<t>
  ```

  FHIR already uses `Prefer` for optional, server-may-ignore behaviors (`return=`, `handling=`, `respond-async`), and that is the right shape here: the preference only *raises* the read's floor above the coordinator's head, so a server that ignores it degrades to the default — detectable by the client through the absent `Preference-Applied`, never a silent contract violation by a server that advertises the preference. A coordinator that honors it answers with `Preference-Applied` and waits until its head reaches the supplied `t`.

A client-supplied `t` is untrusted input: a bogus value from the future would otherwise park the request. The same freshness backstop as for lagging owners applies — bounded wait, then `412 Precondition Failed`.

Blaze-controlled clients automate the echo: the frontend and `blazectl` carry `blaze-min-t` on every request within a session. Token-less clients that need cross-node read-after-write have two options: load-balancer stickiness (same-node read-your-writes, above) or the strong deployment mode (below).

**vread is the degenerate case.** `GET /Type/{id}/_history/{vid}` names the needed `t` in the URL itself: the handler syncs to `max(blaze-min-t, vid)` before resolving rather than serving a not-found from an older snapshot, so following a write's `Location` header works on any coordinator with no token at all.

#### Strong mode

Deployments with token-less, non-sticky clients that write through one node and immediately read through another — ETL pipelines, conformance test suites — can set the read default to **strong**: every read acquires the database with 0-arity `d/sync`, anchored on the tx log as the single point of freshness. A read on any node then sees all previously submitted writes, with no client cooperation. The costs are exactly what the default avoids: a tx-log round trip per read, and read availability coupled to tx-log reachability. Deployment-level switch: `READ_CONSISTENCY` = `local` (default) | `strong`, documented in `docs/deployment/environment-variables.md`.

#### Staleness watchdog

Local-head reads convert a stalled node from *blocking* (loud, immediate) into *serving increasingly stale data* (silent) — unacceptable past some bound in a clinical setting. The mitigation keeps coordination off the read path: a background watchdog periodically compares the local head against the tx-log head and takes the node out of read service (`503`, failing the load balancer's health check) once it has trailed the log head for longer than an operator bound (`MAX_READ_STALENESS`, an ISO-8601 duration, e.g. `PT10S`); a node that cannot reach the log to measure counts as trailing. The per-read coordination of strong mode is amortized into a heartbeat. An idle cluster is never flagged — no submissions means local head and log head coincide.

#### Availability

Requiring owners to reach the coordinator's `t` couples multi-shard read latency to apply progress. Under the default acquisition the coordinator itself never waits — its own head defines `t` — so the coupling is only the owners' residual lag behind that head; strong mode adds the coordinator's own catch-up to the log head on top. The gating set:

- **Single-shard reads** are gated by one owner: structurally identical to v1, just possibly a different node than the coordinator.
- **Scatter-gather reads** are gated by `max(apply lag)` over all touched owners — for a full type search, effectively the slowest picked node in the cluster. The p99 latency of multi-shard reads therefore tracks the cluster's worst apply jitter, not the median (per-shard head-lag metrics: see [Future Work](#future-work)).

Why this is acceptable in practice:

- **Steady-state lag is small, and sharding shrinks it.** Every node tails the same log continuously; the wait is "catch up to what was submitted a moment ago." Per-node apply work is *smaller* than in a v1 distributed deployment: Layer 1 (bodies, search-param indexing) runs only for owned shards (~`R/M` of the cluster's heavy work), and Layer 2/3 is cheap metadata.
- **`R ≥ 2` plus head-aware replica selection absorbs node-local degradation.** A node with a failing disk or a GC storm stops being picked — the same role a load balancer's health check plays for v1 replicas. A read *must* wait only when **all `R` replicas of some touched shard** trail `t`.
- **Correlated stalls are not a sharding regression.** A poison transaction or a giant bulk import stalls deterministic apply on every node in v1-distributed too. Under the default acquisition a cluster-wide stall doesn't block reads at all — nodes keep serving at the stalled head until the [staleness watchdog](#staleness-watchdog) trips; under strong mode it blocks reads exactly as in v1. Bounded wait + `412` remains the backstop wherever a wait exists.

The genuinely new trade-off is **`R = 1`**: one degraded node gates every multi-shard read cluster-wide, and there is no replica to route around it — in v1 the same node would only hurt requests routed to it. `R = 1` buys capacity at the price of coupling cluster-wide read availability to every node's health; deployments that care about read availability run `R ≥ 2`.

#### CAP / PACELC classification

Writes and reads classify differently, and stating them separately \[[Brewer 2000](#references); [Gilbert 2002](#references); [Abadi 2012](#references)\] is more honest than one cluster-wide label:

- **Writes are PC/EC.** One serialization point, no fallback: under a partition from the tx log, writes are unavailable rather than inconsistent; in normal operation they pay the log round trip and the serial apply. Identical to v1's distributed variant.
- **Default reads are PA/EL.** Local-head acquisition keeps reads available under any partition and free of coordination latency, serving consistent-prefix snapshots — immutability means a stale db value is a correct historical state, never a torn one: the failure mode is "old," never "wrong." Session tokens layer per-client read-your-writes and monotonicity on top without changing the classification — the token adds a bounded local wait, not coordination.
- **Strong-mode reads are PC/EC.** Anchored on the tx log; a read that cannot learn the last submitted `t` fails rather than answering stale.

Per partition scenario:

- **Node partitioned from the tx log.** Writes through it are unavailable (cluster-wide if the partition isolates the log itself). Strong-mode reads on it are unavailable. Default reads keep serving at the local head until the [staleness watchdog](#staleness-watchdog) takes the node out of service.
- **Node partitioned from peers, tx log reachable.** Coordinators route reads around it via other replicas. The node itself keeps applying — until the next transaction carrying a conditional clause on a `:patient-scoped` type, where the rewrite stage's [cross-shard search fan-out](#conditional-clause-cross-shard-fan-out) cannot complete: its head stops advancing and the staleness watchdog eventually takes it out of read service. In v1, a node partitioned only from its peers keeps applying indefinitely; this apply-time connectivity dependence is new with sharding (see [Failure Modes](#failure-modes)).
- **The remaining dial position.** Owners answering scatter-gather sub-queries still sync to the coordinator's pinned `t`, so cross-shard snapshots stay coherent even in the default mode. The per-request `Prefer: handling=eventual-consistency` open item would drop that too — each owner answering at its own head, accepting torn cross-shard snapshots for latency. The full dial runs strong → session token → default → eventual-consistency, trading freshness guarantees for latency and availability at each step.

#### Routing validation

Routing is validated **per shard at the owner**, not against a global config version. Each sub-query names the shards the coordinator assigned to that node (`shards = L`); the receiving node checks each `s ∈ L` against its own live `ClusterConfig.assignment[s]` and serves only the shards it currently **read-owns** (sub-state `:owned` or `:outgoing` — never `:incoming`).

- If every `s ∈ L` is read-owned, the node serves all of them.
- If some `s ∈ L` is not read-owned — it moved away, or the node is still `:incoming` — the node declines those shards and returns its current `assignment[s]` for each (the owner it now sees) in the response's `header` frame, while still streaming results for the shards it does own.
- The coordinator re-dispatches **only the declined shards** to their current owners (using the returned hint, or a refreshed local `ClusterConfig` read) and merges the late results in. Sub-queries that validated are untouched — no full restart.

This fails a sub-query for a shard only when that shard is genuinely missing from the target, so unrelated config churn — an unrelated shard move, a node-registry heartbeat, an RF change, all of which bump the global version — never disturbs a query whose shards are stable. It also closes both drift directions with one local check: a coordinator routing a moved-away shard to its old owner is declined once that owner stops read-owning it (while the transitional `:outgoing` window, which still serves reads, is correctly accepted), and a shard routed to a not-yet-ready `:incoming` node is declined rather than silently under-scanned.

`ClusterConfig.version` is retained only as an **advisory refresh hint**: a node may echo its current version so a lagging coordinator refreshes proactively. It is never a reject gate — correctness rests on per-shard ownership. Cross-page stability composes: a per-shard cursor is a shard position independent of which node serves it, so a shard that moves between pages resumes from the same cursor on its new owner.

### Node Bootstrap (State Sync)

A single network protocol — **state sync** — handles two cases that are structurally the same:

1. **v1 → v2 migration.** A fresh v2 node pulls the authoritative state from a v1 node.
2. **Late-joining v2 node.** A v2 node that joins (or rejoins) a cluster after the tx-log retention window has discarded the transactions it needs cannot catch up via the log alone. It pulls state from any healthy v2 peer, then tails the log from there.

Because both flows transport authoritative state over the network, there is no file-based migration path, no mounted v1 volume, no RocksDB snapshot copy.

**The stream carries full version history**, not just the live tip. FHIR `_history` (instance/type/system) and `vread` require every version to remain queryable on the bootstrapped node; transferring only the live state would silently degrade conformance. Transfer volume scales with total version count rather than live-resource count; operators with heavy update churn should size the bootstrap window accordingly.

#### Protocol

A new admin endpoint under `/__admin/state-sync` (new module `modules/db-state-sync/`) exposes every version of every resource. Implemented by **both v1 and v2** servers (v1 implementation back-ported alongside the v2 work). Consumed only by v2 nodes during bootstrap. Stateless on the server.

**`GET /__admin/state-sync?start-t=<int>`:**

- Server opens a `SystemAsOf` iterator. The iterator's implicit snapshot fixes the view for the duration of the call.
- Iterates rows with `t ≥ start-t` in `(t, tid, id)` order. Emits one frame per version. The iterator terminates at the end of the snapshot's content; the highest `t` actually emitted is `t_end`.
- Response: `200 OK`, `Transfer-Encoding: chunked`, `Content-Type: application/cbor-seq` (RFC 8742). The body is a sequence of self-delimiting CBOR items, one per frame.
- Final frame is `{ end: t_end }`. The client persists `t_end` as its new `start-t` for the next call (or as the tx-log tail-start once it transitions to live mode).
- A connection close without an `end` frame is treated by the client as truncation; the client retries with `start-t` set to the highest `t` it has fully imported (i.e. the highest `t` whose entire transaction was received). Earlier transactions are already on disk and need not re-stream.
- Backpressure is TCP flow control. The server's iterator advances only when the socket is writable; no application-layer credits.

**`GET /__admin/state-sync/status`:** returns a small JSON body with the source's current `t` and protocol version.

```
GET /__admin/state-sync/status
  → 200 OK
    Content-Type: application/json
    Body: { "current_t": <int>, "source_version": 1 | 2 }
```

Cheap — `current_t` is the head of `TxSuccess`. JSON for operator inspectability. Implemented by both v1 (back-ported) and v2.

**Authentication** uses the same mechanism as other Blaze admin endpoints (bearer token or mTLS, deployment-dependent). State-sync exposes the full database; no anonymous path.

**Resumability and idempotency.** The client persists `start-t` and updates it on each successful `end` frame. On retry, the client re-sends its last durably-persisted `start-t`. Some frames at the boundary `t` may be re-received; client writes are idempotent — same `(internal-id, t-desc)` keys, same values, same bodies — so applying them twice is a no-op. Frames are always emitted at transaction boundaries (all rows for one `t` are contiguous), so the boundary case is "the entire transaction at `start-t` re-streams," never a half-applied transaction.

**Convergence.**

The iterator's implicit snapshot bounds the stream at `t_end`. Mutations to rows with `t ≤ t_end` that occur after the iterator opens are caused by transactions at `t > t_end` and are not visible to this call. The client picks them up either on a subsequent `GET` (with `start-t = previous t_end + 1`) or by transitioning to tx-log tailing from `t_end + 1`.

In-place value mutations (`purged-at?` flipping on a row whose create/put has been emitted) and body deletes in the `Resource` CF ride the same path: tx-log replay on the client applies the purge transaction and brings local state in line with the source. The client tolerates `body` absent in any frame — a version purged before this call's iterator opened would have no body either.

**Frame schema:**

The stream begins with a single header frame carrying a protocol version and is followed by data frames whose shape is determined by that version.

```
header  := { version: <int>, current_t: <int> }
tx-meta := { t: <int>, instant: <int> }                          // ms since epoch
end     := { end: t_end }

// version = 1 (v1 Blaze sources)
data    := { t, tid, logical-id, num-changes, op, purged-at?, body? }

// version = 2 (v2 Blaze sources)
data    := { t, tid, internal-id, num-changes, op, purged-at?, body?, logical-id? }   // logical-id present iff num-changes = 1
```

The stream order is: one `header`, then for each transaction in ascending `t` order one `tx-meta` followed by its `data` frames, then `end`. The `tx-meta` frame carries the transaction's commit instant, which the importer writes to `TxSuccess` (and `TByInstant`) as the final per-transaction visibility-gating `WriteBatch` — see the paragraphs common to both import paths below.

- **Version 1** (v1 sources): `logical-id` read straight from v1's `SystemAsOf` key, present on every frame — the client-side mint needs `(tid, logical-id)` on every frame to drive the per-transaction canonical sort.
- **Version 2** (v2 sources): `internal-id` is the iterator's key; `logical-id` is included only on the first version of each resource (`num-changes = 1`), obtained via a point lookup in `InternalIdToLogicalId`.

The importer reads the header, dispatches once on `version`, and runs the corresponding import path for the rest of the stream. Future server releases can introduce new versions by bumping the header value.

There is no reserved `t=0` block. For v2-source frames, the imported internal ids retain whatever `t` bits the source assigned, preserving intra-transaction locality. For v1-source imports the importer assigns fresh ids using the same canonical sort the live v2 apply uses, so the resulting cluster is bit-identical to a v2-from-day-1 cluster that processed the same tx history live.

**Body availability invariant.** The client-side mint for v1 sources walks every create/put body to collect references, and the mint requires every such body to be present (a missing body would let a hidden reference escape the canonical sort, breaking determinism). The invariant is satisfied by v1's storage semantics: **v1 never deletes bodies.** Body deletion is a v2-only feature (`delete-history` / `patient-purge` removing bodies from the resource store). Since the only minting consumer is the v1→v2 importer, every body the mint needs is on the source. A frame with `op = delete` has no body, but contributes only `(tid, logical-id)` to the union — no references to walk.

**Server side (common):**

For `GET /__admin/state-sync?start-t=N`:

1. Emit the header frame `{ version: <1 | 2>, current_t: <int> }`. `current_t` is the source's current `t` (head of `TxSuccess`) at the moment the iterator opens. v1 servers emit `version: 1`; v2 servers emit `version: 2`.
2. Open a `SystemAsOf` iterator on the live DB and iterate it in reverse — `SystemAsOf` is keyed by `t-desc`, so reverse iteration yields rows in ascending `t` order, which is the order frames are emitted. Seek to `start-t`.
3. For each `t` encountered, emit one `tx-meta` frame (looked up from `TxSuccess`) immediately before the `data` frames belonging to that `t`. The transition is detected by the iterator's `t` changing relative to the previous row.
4. Emit one data frame per version reached by the iterator. Body is included for `op ∈ {create, put}` when present in the `Resource` CF. The `purged-at?` value is taken from the row's value as seen under the snapshot. Track the highest emitted `t` as `t_end`.
5. On end-of-iteration, emit `{ end: t_end }`.

**v2 source side:** the live DB has `InternalIdToLogicalId`. The handler sets `internal-id` on every frame from the iterator's key. On frames with `num-changes = 1` it also sets `logical-id` via a point lookup in `InternalIdToLogicalId`. The lookup is cheap: a `num-changes = 1` row's internal-id was allocated at the row's own `t`, so the internal-id's high-44-bit `t` prefix tracks the scan's `t`. Lookups across the scan therefore progress through `InternalIdToLogicalId` in broadly ascending key order — each SST block is loaded once and serves the cluster of lookups whose internal-ids fall into its range.

**v1 source side:** the handler reads `(t, tid, logical-id)` straight out of v1's `SystemAsOf` key, plus `(num-changes, op, purged-at?)` from the value, and emits one frame per row. Every frame carries `logical-id`; `internal-id` is never set. Minting happens on the client side.

**Client (v2 importer) side:**

The importer reads the header frame, dispatches on its `version`, and runs one of two import paths for the rest of the stream.

1. `GET /__admin/state-sync?start-t=N` against the source, where `N` is the client's durably-persisted resume point (initially `0`).
2. Read the header frame and dispatch on `version`:
   - `2` → **v2-source path** (pipelined, no minting).
   - `1` → **v1-source path** (per-transaction buffered, with client-side minting).

**v2-source path** (pipelined within a transaction). A bounded queue separates the I/O reader from a thread pool of indexer workers. Workers do not need to be sharded: every CF the importer touches is keyed by `(..., internal-id, num-changes)` or `(internal-id, t-desc)`, so writes for distinct versions never collide; mapping-CF upserts are idempotent. Apply mirrors the v1 three-layer pattern (see [Apply-Time Mechanics](../docs/implementation/database.md#apply-time-mechanics)): per-resource indexing `WriteBatch`es first, then a tx-index `WriteBatch`, then a `TxSuccess`/`TByInstant` `WriteBatch` as the visibility gate.

- **Reader thread** — for each frame in stream order:
  - If `logical-id` is present (`num-changes = 1`): record `(tid, logical-id) ↔ internal-id` in the in-memory mapping for the current transaction; mappings are flushed to `LogicalIdToInternalId` / `InternalIdToLogicalId` as part of the tx-index batch below. Idempotent — re-writes for the same resource (re-stream after retry) are no-ops.
  - Accumulate the v2-key-shape `ResourceAsOf` / `TypeAsOf` / `SystemAsOf` rows for this version into the in-progress tx-index batch.
  - If body present: hand the parsed body (with its internal id and `num-changes`) to the indexer pool, which writes the `Resource` CF entry together with the per-resource indexing batch in parallel with other resources in the same transaction.
- **Indexer workers** — for each handed-off `(version, body)`: write the `Resource` CF entry under `(internal-id, num-changes)` together with the per-resource `WriteBatch` populating `SearchParamValueResource`, `ResourceSearchParamValue`, `ResourceReference`, `ReferenceResource`, `Compartment*`, `PatientLastChange`. All these CFs are keyed with `num-changes` (or `t-desc`) as a version discriminator, so entries from distinct versions of the same resource coexist as distinct rows. Writes are independent across workers.
- **Transaction commit** — on encountering the next `tx-meta` (or `end`): wait for the in-flight per-resource batches of the just-finished transaction, commit the accumulated tx-index `WriteBatch` (mappings + `*AsOf` family + `*Stats` deltas), then commit a final `WriteBatch` with `TxSuccess` and `TByInstant`. Commits proceed in `t`-ascending order so `head(TxSuccess)` is always the durable resume point.

**v1-source path** (buffered, with client-side minting). Frames are accumulated by transaction; minting and indexing happen at each transaction boundary.

- **Per-transaction buffer.** While the reader sees frames with the same `t`, it accumulates them — each as `(t, tid, logical-id, num-changes, op, purged-at?, body?)`. When the next frame's `t` differs, the buffered transaction is complete; flush it before processing the new frame.
- **Flush sequence for a complete transaction:**
  1. **Reference collection pass.** Walk each buffered body once and extract every `Reference` element's `(tid, logical-id)`. This is a separate traversal from the indexing pass — kept deliberately distinct to leave search-param indexing untouched; the two passes can be fused as a later optimisation.
  2. **Build the union set.** Combine each frame's `(tid, logical-id)` and every reference's `(tid, logical-id)`. Filter to those not already in the client's `LogicalIdToInternalId`.
  3. **Canonical sort.** Sort the filtered new pairs by raw `(tid-bytes, logical-id-bytes)` ascending. This is the same sort v2 uses at apply time.
  4. **Allocate.** Assign internal ids in sorted order, advancing the per-transaction counter from 0. The id's `t` bits are the transaction's `t`. Mappings for `LogicalIdToInternalId` / `InternalIdToLogicalId` are accumulated in memory; they are persisted as part of the tx-index batch in step 5 so that the entire transaction's visibility is gated by `TxSuccess`.
  5. **Process frames — three-layer commit, same as live apply.**
     1. **Per-resource indexing batches (parallel).** For each buffered frame with a body, dispatch to the indexer pool: one per-resource `WriteBatch` covering the `Resource` CF entry under `(internal-id, num-changes)` together with the search-param / reference / compartment / patient-last-change CFs. References inside the body resolve via the now-accumulated mappings.
     2. **Tx-index batch.** Wait for the per-resource batches, then commit one `WriteBatch` with the mappings (`LogicalIdToInternalId` / `InternalIdToLogicalId`), the v2-key-shape `ResourceAsOf` / `TypeAsOf` / `SystemAsOf` rows for every frame in the transaction, and `TypeStats` / `SystemStats` deltas.
     3. **`TxSuccess` batch (visibility gate).** Commit `TxSuccess` and `TByInstant`. Importers commit this in `t`-ascending order.
- **Determinism.** Multiple v2 nodes importing from the same v1 source independently arrive at byte-identical internal ids: each transaction's union depends only on the source's frame bytes and the bodies referenced therein; the canonical sort is purely lexicographic; the counter resets per transaction. The body-availability invariant (v1 never deletes bodies) ensures the union is complete on every importer.

**Common to both paths:**

1. Each transaction's `tx-meta` frame (received before its `data` frames) carries `(t, instant)`. After the per-resource and tx-index batches for that transaction have committed, the importer writes `TxSuccess` and `TByInstant` in a final per-transaction `WriteBatch` — the visibility gate, mirroring v1 / v2 live apply. `TxSuccess` commits are issued in `t`-ascending order so `head(TxSuccess)` is always the durable resume point: rows in `ResourceAsOf` and the per-resource CFs may exist for `t > head(TxSuccess)` after a crash, but they're inert (readers gate on `head(TxSuccess)`) and the re-streamed frames overwrite them idempotently.
2. On `end` frame: drain the indexer pool, ensure any trailing transaction's three-layer commit has completed.

The transition to `:live` is operator-driven from `:migration` and automatic from `:joining` — see [Node mode](#node-mode).

#### Node mode

A v2 node has four modes, persisted under a single `"mode"` key in the index DB's default CF (alongside the existing `"version"` key handled by `blaze.db.node.version`), loaded at startup, never controlled by environment variables. The value is a small map:

```
{ :mode   :live | :migration | :joining | :draining
  :source <url-string>   ; present iff :mode is :migration or :joining }
```

The importer's `start-t` is derived at runtime from the highest `t` in `TxSuccess` (the latest committed transaction on the local node).

| Mode         | Use case                           | FHIR reads | FHIR writes | tx-log catch-up check | Transition to `:live`                  |
|--------------|------------------------------------|------------|-------------|-----------------------|----------------------------------------|
| `:live`      | Normal operation                   | yes        | yes         | yes (normal db sync)  | n/a                                    |
| `:migration` | v1 → v2 migration; operator-tested | yes        | no (`503`)  | skipped               | explicit via `POST /__admin/mode/live` |
| `:joining`   | v2 cluster join / rejoin           | no (`503`) | no (`503`)  | skipped               | automatic on state-sync completion     |
| `:draining`  | Releasing shards before removal    | yes (on owned shards) | no (for owned shards) | yes | none; the node is shut down once all shards are released |

What rejecting writes means for `:draining` is open, see [Q17](#q17-writes-to-draining-nodes). How `:joining` works with several shards is open, see [Q15](#q15-bootstrap-of-a-node-in-a-sharded-cluster).

**Admin API:**

```
GET  /__admin/mode
  → { mode: "live" | "migration" | "joining",
      source?: "<url>",
      imported_t?: <int>,
      source_current_t?: <int>,    // null if source unreachable
      in_sync?: <bool> }           // imported_t == source_current_t

POST /__admin/mode/migration?source=<url>
  Preconditions: mode = :live AND current_t = 0 (empty DB).
  On success: persists source URL, sets :mode = :migration, starts continuous syncing.
  Once-per-DB-lifetime.

POST /__admin/mode/joining?source=<peer-url>
  Preconditions: mode = :live AND current_t = 0 (empty DB) AND the peer's
  source_version (looked up via GET /__admin/state-sync/status on the peer) is 2.
  On success: persists peer URL, sets :mode = :joining, runs state-sync to completion,
  then auto-transitions to :live.

POST /__admin/mode/live[?force=true]
  Preconditions: mode = :migration AND (imported_t == source_current_t OR force=true).
  On success: clears :source, sets :mode = :live.
  `force=true` overrides the in-sync check — used when the source is legitimately
  unreachable (decommissioned, network partition with operator-confirmed safety).
  Note: this endpoint applies to :migration only. :joining transitions to :live on its own.
```

**Per-mode behavior:**

- **`:live`** — accepts FHIR reads and writes normally. In a v2 cluster, normal db sync (tx-log tailing with current-t checks) is active.
- **`:migration`** — continuously syncs from the persisted source (issuing `GET /__admin/state-sync?start-t=<imported_t>`, resuming on connection drop). `source_current_t` is updated from each stream's header frame. When `imported_t == source_current_t`, sync idles and polls periodically. FHIR reads allowed (operator validation); writes refused. Transition to `:live` is explicit (operator-driven, with the precondition check).
- **`:joining`** — same continuous-sync mechanism, but reads and writes are both refused while the node catches up (partial data must not be served to clients). After each state-sync call ends (`end` frame received with `end_t`), the node decides whether to transition to `:live` or run another sync, based on two checks:

  1. **Retention safety** (mandatory): `end_t + 1` must still be within the cluster's tx-log retention window — i.e. the tx-log adapter's earliest available offset corresponds to a transaction at or before `end_t + 1`. If not, the node cannot tail; it must run another state-sync.
  2. **Gap-shrink efficiency**: the node tracks `gap = current_t - end_t` after each iteration (using the next sync's header frame for a fresh `current_t`). If `gap_new >= gap_prev * R` — i.e. the previous iteration failed to shrink the gap by more than `(1 - R)` — the marginal sync is no longer worth its cost relative to tail-replay; the node transitions to `:live`. Otherwise the gap is still shrinking meaningfully and the node runs another sync. The first iteration always runs at least one follow-up (no prior gap to compare). `gap_new == 0` transitions immediately.

  `R` is a configurable threshold (default `0.5`; sensible range `[0.3, 0.9]`). The default says "keep syncing while the gap is at least halving each pass." Tunable per deployment based on the cost ratio of tx-log replay (full apply path: rewrite stage, conditional refs/updates, internal-id allocation, indexing) versus state-sync (mostly transcription); heavier conditional/reference traffic argues for a smaller `R`, simpler traffic for a larger one.

  When both checks favour transition, the node atomically sets `:mode = :live`, clears `:source`, and begins tx-log tailing from `end_t + 1`. The retention check is load-bearing because letting `:joining` exit on an `end_t` past the tx-log retention would make the node permanently broken (it could neither tail nor re-sync from where it left off).
- **`GET /__admin/mode`** uses the cached `source_current_t` from the most recent stream header. If stale, the handler calls `GET /__admin/state-sync/status` on the source to refresh.
- **Restarts** in `:migration` or `:joining` resume from the persisted source automatically.

#### Versioning and forward compatibility

The stream's header frame carries a single `version` integer. v1 servers emit `version: 1`; v2 servers emit `version: 2`; future server releases can introduce new versions by bumping it. The importer dispatches on `version` once per stream and runs the corresponding data-frame schema for the rest of the stream; v1 servers never need to read frames.

Open questions about state sync are [Q3](#q3-ids-of-phantoms-in-state-sync), [Q4](#q4-changes-state-sync-does-not-transfer), [Q5](#q5-transaction-numbers-after-a-migration) and [Q6](#q6-who-mints-the-ids-of-a-v1-source).

### Cluster Operations

#### `ClusterConfig`

A globally-replicated CF holding:

```
cluster-id        opaque identifier
N                 shard count (immutable after creation)
R                 target replication factor
assignment        shard-id (0..N-1) → ordered set of node-ids (size = current replicas of that shard)
                                       plus per-node sub-state for that shard
node-registry     node-id → { cluster-address, role, last-seen }
version           monotonically increasing change counter
```

Updates commit via the same tx-log mechanism as data (a "config-change" transaction). The change is visible cluster-wide once its `TxSuccess` lands.

`assignment[s]` entries carry per-node sub-state:

| Sub-state   | Meaning                                                  |
|-------------|----------------------------------------------------------|
| `:owned`    | Fully owned; serves reads and writes                     |
| `:incoming` | Being received from another node; reads not yet served   |
| `:outgoing` | Owned but being handed off; reads served, writes drained |

Open questions about configuration changes are collected in [Q16](#q16-configuration-changes).

#### Shard moves via state-sync per shard

For shard moves, the state-sync protocol has a `shard` query parameter. The same wire format (header + per-transaction frames + end frame) carries one shard's worth of data instead of the whole system. The source's `SystemAsOf` iterator is opened with a `shard-id == s` value filter; frames carry only the *sharded* data (bodies, search-param indices, compartment indices, reference indices, `PatientLastChange`). Globally-replicated rows (`ResourceAsOf` etc.) are already on the target.

A move of shard `S` from node `A` to node `B`:

1. **Propose.** Admin endpoint commits a config-change transaction setting `assignment[S]` to `{A: :outgoing, B: :incoming, source: A}`. Once `TxSuccess` lands, both nodes see the new state.
2. **Catch up.** `B` opens `/cluster/state-sync?shard=S&start-t=<B's current t for S>` against `A`. `A` streams everything for shard `S` up to its current `t`. `B` applies frames using the v2 importer, restricted to shard `S`.
3. **Incremental.** New transactions touching shard `S` are still applied on `A` while the stream is open. `B` re-issues the stream from where it left off (state-sync's existing resumability).
4. **Handoff.** When `B`'s lag is below threshold, a config-change transaction sets `assignment[S]` to `{B: :owned}` and removes `A`. After `TxSuccess`, `A` no longer serves shard `S`; `B` does. Atomic at `T.t`.
5. **Cleanup.** `A` issues `RangeDelete` on `shard-id = S`'s prefix in every sharded CF as a background task.

The shard-id prefix on every sharded CF is what makes step 2 a contiguous range scan and step 5 a single `RangeDelete`.

For `R > 1`, a "move" decomposes into "add new replica" + "remove old replica," each a single move of the form above. The shard always has at least `R` replicas during the transition.

What such a stream has to contain is open, see [Q14](#q14-content-of-a-shard-move).

#### Concurrent moves

Independent moves (different shards) run in parallel; each commits a small config-change transaction. Two concurrent moves of the *same* shard conflict at the config-change apply: the second one's prior-version field no longer matches `ClusterConfig.version` and fails with `409 conflict`. Operator retries.

### Failure Modes

| Failure                                            | Behavior                                                                                                                                                                      |
|----------------------------------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| Source node fails during shard catch-up            | Target retries against another replica of the source shard. If `R=1` source, operator must restore source or accept partial loss for the in-flight move.                      |
| Target node fails during shard catch-up            | Source continues serving. Config entry stays pending until operator restarts target (resumes from persisted progress) or cancels the move.                                    |
| Target node fails after handoff but before cleanup | Source's data still exists (not yet `RangeDelete`d). Operator can re-propose a move or restart target.                                                                        |
| Network partition during move                      | Stream errors; target retries with backoff. If long-lived, operator cancels and re-issues from another replica.                                                               |
| Shard routed to a node that no longer owns it      | Node serves the shards it still read-owns and declines the rest (returning their current owners); coordinator re-dispatches only those. No request lost.                      |
| Apply on owner node fails for one shard            | `head(TxSuccess)` on that node doesn't advance past `T.t`. Other shards' apply on this node also halt (single-partition tx-log = serial apply per node). Operator-actionable. |
| Owner's head trails a sub-query's pinned `t`       | Owner waits for its local apply to reach `t` before opening iterators (bounded by apply lag; the transaction is already in the log). Coordinators prefer replicas already at `t`; if all replicas of a shard lag beyond the freshness threshold, wait briefly or `412` (operator policy). |
| Node partitioned from peers, tx log reachable      | Coordinators route reads to other replicas. The node keeps applying until the next transaction with a conditional clause on a `:patient-scoped` type; there its cross-shard search fan-out blocks, its head stops advancing, and the staleness watchdog eventually takes it out of read service. Resolves when connectivity returns. |
| Node apply lags or stalls while serving local-head reads | Reads keep serving at the stalled head — correct historical snapshots, increasingly stale. The staleness watchdog takes the node out of read service (`503`) once it has trailed the tx-log head longer than `MAX_READ_STALENESS`. Strong-mode deployments block instead (bounded wait, then error). |

The pattern: state lives in `ClusterConfig` (durable, replicated); moves are resumable via state-sync's existing resumability; worst case is operator-actionable with clear next steps; no silent data loss.

### Limits

Allocation overflow (counter ≥ 2^20 in one transaction; `t ≥ 2^44`; `num-changes ≥ 2^32` on one resource) returns an `:cognitect.anomalies/conflict` anomaly; the transaction is recorded in `TxError` and rejected. Not an exception.

### Components

The rules for how the design maps to modules and components:

* The internal-id allocator is a component owned by the node. It reads the `LogicalIdToInternalId` CF.
* The `BlobStore` is an optional component. Its absence is a valid state in which the transport size limit bounds the submission size. The protocol lives in `db-blob-store`, the S3 implementation in `db-blob-store-s3`.
* State sync lives in `db-state-sync`, with the protocol, the codec, the server handler and the client for both source versions. The client-side minting shares its canonical sort with the rewrite stage. v1 ships a release with the server handler back-ported and no other changes.
* `cluster-server` and `cluster-client` hold both ends of the cluster channel, `cluster-test-util` the fixtures running several JVMs. The operator-facing `/__admin` endpoints aren't part of `cluster-server`; the public-facing server serves them.
* The `tid` table is append-only code, and so is the placement table, which also names the path of the primary-subject reference of each `:patient-scoped` type.
* A resource handle carries the internal id only. It has no logical id; comparison, equality and hash code use the internal id. The logical id is resolved on demand via `InternalIdToLogicalId`, which also works for delete tombstones and purged histories, or read from the body if that is materialized anyway.
* The CQL resource wrapper holds the internal id and resolves `:id` lazily, so that `Patient.id` still needs no body.
* The interaction layer stops resolving bundle-internal placeholders, or does so only to build the response for the client.
* `db-resource-store` and `db-resource-store-cassandra` are removed. The materialization API replaces the `ResourceStore` protocol.

### Implementation Strategy

v2 becomes Blaze 2.0. Its schema is incompatible with v1, so a deployment moves by [migration](#migrating-from-v1), not by an upgrade in place. The work is too large for one issue or one pull request. It's done in many small ones, each merged to `main` while v1 stays the version in production.

#### Modules

* v2 is built on `main` next to v1. There is no long-lived v2 branch.
* Each v1 database module v2 changes incompatibly gets a v2 module next to it. The v1 database modules are `db`, `db-protocols`, `db-stub`, `db-tx-log`, `db-tx-log-kafka`, `db-resource-store`, `db-resource-store-cassandra`, `kv` and `rocksdb`. The two resource store modules get no counterpart, because v2 has no resource store. Modules without a v1 counterpart, like `db-blob-store` and `cluster-server`, are simply new, see [Components](#components).
* The v1 database modules don't change for v2. The exception is the state sync server handler, which a v1 release has to ship as the source of the migration.
* The unit tests of the v2 modules are required to pass from their first merge. Only integration tests may fail for a while.
* All other modules are shared. Until the switch, each change to them has to work with both database versions, so they use the database through `blaze.db.api` only.

Most of the redesign stays inside the database modules, but not all of it. These parts of the shared modules are affected:

| Module                                      | Why                                                                                                             |
|---------------------------------------------|-----------------------------------------------------------------------------------------------------------------|
| `interaction`                               | Compares the content hash of resource handles, reads their logical id and resolves bundle-internal placeholders |
| `cql`                                       | The resource wrapper; the expression cache uses `blaze.db.impl.iterators` and `blaze.db.kv` directly            |
| `operation-measure-evaluate-measure`, `cql` | The fan-out over shards                                                                                         |
| `admin-api`                                 | Uses `blaze.db.kv`, RocksDB and the `PatientLastChange` index directly; gets the endpoints for state sync, node mode and cluster configuration |
| `job-compact`                               | Calls `blaze.db.kv` directly                                                                                    |
| `rest-api`, `value-set-expander`            | Use the search parameter registry of `db`                                                                       |
| Root module                                 | The system configuration `blaze.edn` with its storage variants                                                  |

The table comes from a search for uses of database internals, not from a review of each module.

#### Images

* CI builds two backend images from the same commit, one with v1 and one with v2. There is one frontend image, which works with both.
* The v2 image is tagged as experimental and never gets a tag a v1 deployment follows, like `latest` or a 1.x version.
* Until 2.0 is released, the v2 schema can change without a migration between experimental versions.

#### Build

An alias in the root `deps.edn` selects the version when Blaze is built. Without it, the build is v1. With it, the v2 modules take the place of their v1 counterparts on the classpath.

* v1 and v2 of a database module are never on the same classpath. So the v1 image contains no v2 storage code, apart from the state sync server handler.
* The alias names the v2 module under the library name of the v1 module, with `:override-deps` or `:extra-deps`. Both also replace the module for the modules depending on it. `:replace-deps` doesn't fit, because it drops all other dependencies of the project.
* An alias can replace a dependency, but not remove it. `db-resource-store-cassandra` is a direct dependency of the root project and has no v2 counterpart, so it needs a place only the v1 build uses.
* Aliases of a dependency aren't used. So each shared module needs the alias in its own `deps.edn` to run its tests against v2.
* `build.clj` creates its basis without aliases and lists the namespaces to compile, including those of the resource stores. Both have to depend on the version.

How the system configuration is split between the versions is open, see [Q25](#q25-system-configuration-of-v2).

#### Integration Tests

The integration tests use the FHIR REST API and don't know the database schema. So the same tests run against both images, and they are the acceptance criterion for v2.

* The integration test jobs get the database version as a matrix dimension. The v1 arms stay required.
* The v2 arms start with `continue-on-error`, so that a failure is visible but fails neither the pipeline nor the push of the images.
* A list in the repository names the tests v2 has to pass. A test is added as soon as it passes, and from then on its failure fails the pipeline. Without that rule, nobody would notice when a working part of v2 breaks again.
* A test is only removed from the list if the behaviour it tests is changed on purpose.
* `continue-on-error` on a job covers all its steps, and a single `integration-test` arm runs many test scripts. So the required tests need a place where their failure still counts, like a job of their own or the setting on the steps instead of the job.
* Tests that look below the REST API, like those stopping a node, reading database files or using Cassandra, need a v2 variant or are named as not applicable.

#### Switch to 2.0

v2 replaces v1 when all applicable integration tests are on the list, the [verification](#verification) of this design passes, and a v1 release with the state sync server handler is available. The switch removes the v1 database modules, the `continue-on-error` arms and the v1 image from `main`.

## Drawbacks

* **No way back and no in-place upgrade.** A migration needs a second node with enough disk space, and the transfer scales with the number of versions, not of live resources.
* **Every node keeps the metadata of the whole cluster.** The Global CFs are estimated at 100 to 150 GB for a billion resources, so the capacity doesn't scale without limit.
* **Writes don't scale.** The single-partition transaction log and the serial apply stay the ceiling, and conditional clauses on `:patient-scoped` types add searches on other nodes that every node repeats.
* **Applying transactions depends on other nodes.** A node partitioned from its peers stops at the first conditional clause on a `:patient-scoped` type. In v1 it keeps applying.
* **Multi-shard reads wait for the slowest node picked.** With `R = 1`, one degraded node affects all of them.
* **Secondary compartment memberships cost a network hop**, because a body is only stored on the shard of its primary subject.
* **The number of shards is fixed** when the cluster is created.
* **The id mapping only grows.** Its entries are never removed, also not for phantoms and purged resources.
* **More moving parts.** The cluster channel, shard moves, routing validation and node modes are new code and new operational tasks. Standalone deployments run through the same code paths without needing them.
* **Cassandra users lose their backend** for resources and have to move the bodies to the disks of the Blaze nodes.
* **Two database versions on `main`.** Until the switch, CI builds and tests two backends and takes longer, fixes to the database may be needed twice, and changes to shared modules have to work with both.

## Alternatives

### Approaches

1. **Keep the v1 storage and add features to it.** Logical ids stay in the index keys and the content hash stays the key of the resource store. Bodies rewritten at write time break the assumption behind content addressing, and the key size problem remains.
2. **Redesign the storage, but keep a complete copy on every node.** That solves the key size, the conditional features and the erasure, but the largest machine still bounds the size of a deployment and CQL doesn't get faster with more nodes.
3. **Redesign the storage and shard by patient compartment (chosen).** The internal ids and the `shard-id` in keys and values are one change of the format instead of two, and CQL in the Patient context, the most valuable path for more throughput, can be evaluated per shard.

### Decisions

**Per-version instead of per-resource placement.** Per-resource pinning (decide the shard at first allocation, freeze it) was considered and rejected for two reasons:

- **`Patient/$merge` is a first-class FHIR operation** that re-subjects every clinical resource in the source patient's compartment to the target patient. Pinning would either reject these writes or leave the merged resources stranded on the source patient's shard, violating compartment locality for the target patient's compartment query.
- **Primary-compartment locality is a structural invariant under per-version placement.** For a version `v_n` whose primary subject is patient `X`, the body and `X`'s compartment-index entry are written to `shard(X)` in the same per-resource WriteBatch — so an index entry on `shard(X)` for `X`'s compartment always finds its body locally. Pinning would break this: after a subject change, the body could stay on `shard(A)` while the new version belongs in patient `B`'s compartment on `shard(B)`, forcing every read of that resource through `B`'s compartment into a cross-shard body fetch. Per-version placement keeps the *primary* compartment query path fully local on the owner shard; the secondary-membership compartments (e.g. `performer = Patient/Y` where `Y ≠ subject`) still cross shards for body fetches, but that's the rare case rather than the rule. See [Multi-compartment membership within one version](#multi-compartment-membership-within-one-version).

* **Sort-based instead of walk-based id allocation.** Allocating ids while walking the bodies depends on the iteration order of Clojure maps, which isn't portable across JVMs. Sorting the collected pairs by their bytes depends on nothing but the data.
* **No type prefix in the `Resource` CF.** It would compress slightly better, but would scatter every write and every scan in time order over the key space, see [Resource Storage](#resource-storage).
* **One Index DB instead of a separate resource store.** The bodies can't be read without the mapping and transaction CFs any more, and a single WAL makes one fsync per transaction enough.
* **A `shard-id` prefix instead of one column family per shard.** Dropping a column family would make moving a shard cheaper, but a node owning all 256 shards would have about 2000 of them. It can be revisited if the time to move shards becomes the bottleneck.
* **The parsed clause format on the cluster channel**, instead of raw FHIR parameters or compiled query plans, see [`/cluster/query` request](#clusterquery-request).
* **Reads at the local head by default.** Anchoring every read on the transaction log costs a round trip and couples reads to its availability. That is the opt-in [strong mode](#strong-mode).
* **Routing validation per shard** instead of rejecting requests with another configuration version, which would let unrelated changes disturb queries, see [Routing validation](#routing-validation).
* **Every node resolves conditional clauses itself**, instead of a leader per transaction. That costs more searches but needs no barrier. A leader stays possible, see [Future Work](#future-work).
* **Multi-compartment types on every node.** Placing `Communication`, `AuditEvent` and similar types on exactly the involved compartments would save storage, but needs a set of shards per version.
* **State sync over the network** instead of replaying the v1 transaction log or copying files. One protocol covers migration, joining and shard moves.
* **Two database versions on `main` instead of a long-lived branch.** A branch would drift away from `main` for as long as the work takes and would end in one merge too large to review. On `main`, every part is reviewed on its own and the integration tests show how far v2 is.
* **An alias in `deps.edn` instead of a toggle at runtime.** With a toggle, one image could run both versions. But both would be on one classpath, so the v2 modules would need other namespaces and Integrant keys, the shared modules an indirection between the two, and every v1 deployment would carry the unfinished v2 code. In return for the alias, one REPL or test run sees only one version. See [Build](#build).

## Prior Art

* **XTDB** has the immutable-document model with content-hash addressing that the v1 resource store inherited. v2 leaves it.
* **Datomic** reads at the peer's basis-`t` and carries freshness explicitly where causality requires it. The read model of v2 follows it.
* **Session guarantees** of Terry et al. are what the session tokens provide.

### References

- **\[Terry 1994\]** Douglas B. Terry, Alan J. Demers, Karin Petersen, Mike J. Spreitzer, Marvin M. Theimer, Brent W. Welch: *Session Guarantees for Weakly Consistent Replicated Data.* Proceedings of the Third International Conference on Parallel and Distributed Information Systems (PDIS), Austin, TX, September 1994, pp. 140–149. IEEE Computer Society. [doi:10.1109/PDIS.1994.331722](https://doi.org/10.1109/PDIS.1994.331722)
- **\[Brewer 2000\]** Eric A. Brewer: *Towards Robust Distributed Systems.* Keynote, 19th ACM Symposium on Principles of Distributed Computing (PODC), Portland, OR, July 2000. [doi:10.1145/343477.343502](https://doi.org/10.1145/343477.343502)
- **\[Gilbert 2002\]** Seth Gilbert, Nancy Lynch: *Brewer's Conjecture and the Feasibility of Consistent, Available, Partition-Tolerant Web Services.* ACM SIGACT News 33(2), June 2002, pp. 51–59. [doi:10.1145/564585.564601](https://doi.org/10.1145/564585.564601)
- **\[Abadi 2012\]** Daniel J. Abadi: *Consistency Tradeoffs in Modern Distributed Database System Design: CAP is Only Part of the Story.* IEEE Computer 45(2), February 2012, pp. 37–42. [doi:10.1109/MC.2012.33](https://doi.org/10.1109/MC.2012.33)
- **\[RFC 7240\]** James M. Snell: *Prefer Header for HTTP.* IETF RFC 7240, June 2014. <https://www.rfc-editor.org/rfc/rfc7240>
- **\[RFC 8742\]** Carsten Bormann: *Concise Binary Object Representation (CBOR) Sequences.* IETF RFC 8742, February 2020. <https://www.rfc-editor.org/rfc/rfc8742>
- **\[Datomic\]** Nubank / Cognitect: *Datomic documentation* — the `sync` API and basis-`t` time model. <https://docs.datomic.com/>

## Open Questions

The questions have to be answered before this design is accepted, unless they say otherwise. The first group are contradictions and gaps found while merging the two drafts of June 2026 into this document. Where the drafts contradict each other, both positions are given and none is chosen.

### Q1. Bodies on Nodes That Own No Touched Shard

The core draft has every node process every body: the rewrite stage collects all references of all bodies to allocate internal ids, and version dedup compares the new body with the stored current version. The sharding draft skips decoding and fetching bodies of commands that touch no owned shard, see [Shard-aware body fetching](#shard-aware-body-fetching-distributed-variant). Both can't hold:

* Without all bodies, a node allocates other internal ids than its peers, because it misses the references in the bodies it skipped.
* The shard of a version follows from the subject in its body. So a node can't know whether it owns the shard before it has decoded the body.
* A node that doesn't own the shard of the current version has no body to compare with, so it can't tell whether a `put` changes anything. But it needs the outcome for the `*AsOf` rows, `num-changes` and the stats.
* Reverse references to `:global-replicated` targets, like a `Practitioner`, are written on every node. So nearly every clinical resource touches every node.

Possible directions are carrying the references, the subject and a content hash in the command, outside of the body, or accepting that every node decodes everything and only the indexing is sharded. The first brings back `refs` and `hash`, which the core draft removed, and doesn't cover conditional references, which are only resolved while applying. This decides the command format and should be answered first.

### Q2. Entries of Transactions That Never Became Visible

The drafts carry over from v1 that rows without a `TxSuccess` row are inert. In v1, the `hash-prefix` in the keys ensures that. In v2, the keys hold `(internal-id, num-changes)` instead, which a later transaction can use again:

* **Standalone crash.** The in-memory log loses the transaction, and after the restart the next one gets the same `t`. It allocates the same internal ids for other resources, and reaches the same `num-changes` for existing ones. Search param entries left by the lost transaction then count as entries of the new versions, and leftover `*AsOf` rows become visible with the new `TxSuccess`.
* **Rejected transaction.** v1 indexes resources before the transaction is verified. If v2 did that, the entries of a rejected `put` would belong to the next successful version with the same `num-changes`.

Distributed nodes aren't affected by the first case, because they apply the same transaction again. Possible directions are cleaning up everything above `head(TxSuccess)` at startup, never using a `t` twice, and writing Layer 1 only after verification.

### Q3. Ids of Phantoms in State Sync

A version 2 stream carries the `logical-id` only in the frame with `num-changes = 1`. A phantom has no version, so its mapping is never transferred. The new node can't render references to it, and if it applies the transaction creating the resource from the log later, it allocates another internal id than its peers. The stream needs frames for mappings without versions. The statement that the internal id of a row with `num-changes = 1` was allocated at the `t` of that row doesn't hold for former phantoms either.

### Q4. Changes State Sync Does Not Transfer

The stream iterates over versions with `t ≥ start-t`.

* **Purges.** `delete-history` and `patient-purge` set `purged-at?` on existing rows, whose `t` is older, and add no row. A client that continues with `start-t = t_end + 1` doesn't see them. A joining node gets them from the transaction log only if they are newer than its last stream, not if they happened between two of its streams. A migrating node has no access to the v1 transaction log at all, so data purged in v1 during the migration would stay in v2.
* **Transactions without versions.** Rejected transactions, purges and updates without a change have no row in `SystemAsOf`, so neither `t_end` nor `imported_t` reaches them. If the last transaction of the source is a successful one of that kind, `imported_t` never equals `source_current_t`, and `POST /__admin/mode/live` needs `force=true`.

### Q5. Transaction Numbers After a Migration

`t` is derived from the Kafka offset. A migrated database ends at the `t` of v1, while the new `blaze-tx` topic starts at offset 0. Reusing the v1 topic isn't possible, because the command vocabulary differs. So `t` needs a base that is stored somewhere all nodes see, or the topic has to be advanced.

### Q6. Who Mints the Ids of a v1 Source

The protocol has the v2 client mint the internal ids while importing, and v1 servers only stream what they have. The build sequence of the core draft and its open item about `prepare-state-sync` say that the v1 server mints them with a scratch column family. The [Node Bootstrap](#node-bootstrap-state-sync) section describes the first.

### Q7. Origin of the zstd Dictionary

[Trained zstd dictionary on the Resource CF](#trained-zstd-dictionary-on-the-resource-cf) says that RocksDB trains a dictionary per SST file and doesn't accept one from outside. The placement classes of both drafts and the build sequence speak of a dictionary shipped as a build artifact. If the first is right, the artifact doesn't exist.

### Q8. Meaning of versionId

[Field elision](#field-elision) reconstructs `meta.versionId` from `num-changes`. The section about [session tokens](#session-tokens-cross-node-read-your-writes) relies on `versionId` being the `t` of the transaction, which is what Blaze does today, and `if-match` compares with `t` as well. Using `t` would also keep the version ids and history URLs of migrated resources.

### Q9. Server-Assigned Logical Ids and Placeholders

The `create` command has no `id`, unlike in v1, and a conditional update without a match gets a server-assigned id. No section says who assigns it. It has to be the same on every node, so it must either come with the command or be derived from data all nodes share. The rewrite stage also substitutes `urn:uuid` placeholders by the `fullUrl` of the bundle entry, but no command carries a `fullUrl`.

### Q10. Stale Entries of the CompartmentResource Index

After a subject change, old compartment entries are said to be discarded because their `num-changes` doesn't match. The key of `CompartmentSearchParamValueResource` holds `num-changes`, but the one of `CompartmentResource` doesn't, and its value is empty. So `Patient/A/Observation` still finds an observation that moved to patient B. Either the key gets `num-changes`, which adds one row per version, or the entry has to be removed or checked in another way.

### Q11. Shard of Deleted Versions

The placement rule derives the shard from the subject in the body. A delete has no body, so read literally it gets `0xFFFF`. Keeping the shard of the version before it may be better, for example for the `PatientLastChange` entry of the patient, which invalidates cached CQL results.

### Q12. Reverse References of Targets Without a Stable Shard

`ReferenceResource` rows are stored on the shard of the target, and `_revinclude` seeks on the shard of its current version.

* If the target gets another subject, like an `Encounter` after `Patient/$merge`, its rows stay on the old shard, because the resources referencing it don't change. They are no longer found.
* A phantom has no `ResourceAsOf` row and so no shard, unless it's a `Patient`. Where the rows referencing it go isn't defined, nor how they get to the right shard when it's created.

### Q13. Secondary Compartment Memberships in CQL

[CQL Fan-Out](#cql-fan-out) states that no RPC happens during evaluation, because every retrieve hits local indices. But the bodies of resources that belong to a compartment only through a secondary path, like `Observation.performer`, are on another shard, and so are the `ResourceSearchParamValue` rows matchers read. Either CQL needs remote reads, these bodies and rows are replicated to the member shards, or such resources aren't part of the Patient context.

### Q14. Content of a Shard Move

* **Rows of versions owned elsewhere.** The source filters `SystemAsOf` by `shard-id == s`. Compartment entries of secondary members and reverse references are stored on shard `s`, but belong to versions of other shards, so the filter misses them.
* **Frame format.** The text says both that the wire format is the one of state sync, which carries bodies, and that the frames carry index rows.
* **The end of the handoff.** The move commits when the lag of the target is below a threshold, not zero. Who applies the remaining transactions for shard `s`, and whether the target may already serve reads, isn't defined.
* **Payloads.** How values of the `Base64BinaryValue` CF travel isn't defined, neither here nor for the bootstrap of a node.

### Q15. Bootstrap of a Node in a Sharded Cluster

The core draft lets a joining node sync the full database from one peer and go `:live` on its own. In a sharded cluster, a peer only has its own shards. The sharding draft instead gives a new node its shards by moves and lets the operator switch it to `:live`, but doesn't say how the node gets the Global CFs and the rows with `shard-id = 0xFFFF`. The endpoint `POST /__admin/mode/live` applies to `:migration` only.

### Q16. Configuration Changes

* Changes of `ClusterConfig` are transactions in the log, but the command vocabulary has no command for them.
* Heartbeats of the node registry increase `ClusterConfig.version`. Shard moves are rejected with `409` if that version changed. So a heartbeat could reject a move that conflicts with nothing. It's also open whether heartbeats should go through the transaction log at all.
* The node mode is stored in the default column family of the node in the core draft, and listed as part of `ClusterConfig` in the sharding draft. This document describes the first.

### Q17. Writes to Draining Nodes

A `:draining` node rejects writes for its owned shards. But any node accepts any write and puts it into the global log, and all replicas of the touched shards apply it. If a draining node didn't apply writes, it couldn't serve reads until its shards are handed over.

### Q18. Chained Search and `_has` Across Shards

The execution of chained search params, `_has` and composites isn't specified for more than one shard. Chained search walks `ResourceReference` hop by hop, and each hop can lead to another shard. `_has` can emit the same resource on several shards, see [Merge, ordering, and dedup](#merge-ordering-and-dedup).

### Q19. Value Sets in Conditional References

Since [Value Set Expansion outside of the Database](2026-11-11-value-set-expansion-design.md), the node receiving a request expands value sets before submitting, so that applying a transaction needs no terminology service. Conditional references are part of the bodies and are resolved while applying. So the `in` modifier in them has to be expanded or rejected before submitting.

### Q20. Erasure of Logical Ids

The mapping CFs keep the logical ids of purged patients forever. A logical id can be personal data itself, for example if it's a hash of an identifier. The erasure the bounded log is meant for would then be incomplete.

### Q21. Round Trip of Binary Content

Large `base64Binary` values are stored decoded and encoded again when read. Data written by older versions can hold base64 text that isn't well-formed or contains whitespace. It either changes by that or has to stay inline.

### Q22. Throughput of the Apply Loop

Since the drafts were written, v1 indexes the resources of later transactions while it verifies and commits earlier ones, and commits small transactions with a single write (see [Apply-Time Mechanics](../docs/implementation/database.md#apply-time-mechanics)). In v2, indexing needs the internal ids and rewritten bodies, which depend on the transaction before. So this overlap is lost, as designed, and the three separate write layers cost small transactions more. The effect on the write throughput has to be measured or the design adapted.

### Q23. Issues Decided for v2

These issues name v2 as their solution, but the design doesn't contain it yet:

* #4377: `ReferenceResource` gets an entry for every reference, also for those no search param covers, under a reserved `c-hash`. The referential integrity check of a delete then needs one seek per resource. With sharding, only the owner of the target has these rows, while every node has to reach the same outcome.
* #4386: The position of a `Location` is indexed for the `near` search.
* #1498: The timezone handling of date searches is assigned to the v2 milestone and has no decision yet.

### Q24. Changes in Blaze Since the Drafts

These parts have to be brought in line with the current state of Blaze:

* **Database values are scoped.** `with-db` and `with-sync-db` replaced plain database values and `new-batch-db` (#4474), and `subscribe-changes!` replaced `changed-resources-publisher`. The function-by-function tables under [Database API under Sharding](#database-api-under-sharding) describe the old API and lack newer functions like `historic-resource-handle`, the history stats, `execute-compartment-query` and `patient-compartment-last-change-t-xf`. Open is also what holds the snapshot on the owners.
* **New command.** `delete-history-version` deletes a single version and is missing in the command vocabulary.
* **Cursors.** Ordered index handles are read with [cursors](2026-12-09-index-handle-cursors-design.md) that can skip to an id. The unions, intersections and the per-shard merge described here should build on them. The rules for critical ids go away with ids of fixed length.
* **Paging.** [Paging of Value Scans](2026-11-25-value-scan-paging-design.md) and the [prescan of token values](2026-12-07-token-value-prescan-design.md) changed how pages resume. The sections about sorting and paging were written before them.
* **Conditional history reads.** The `ETag` of a history depends on the greatest `purged-at` per resource and on the newest stats entries, see [Conditional Reads of Histories](2026-12-22-conditional-history-reads-design.md). So these entries have to be kept and transferred.
* **Names of preferences.** `blaze-min-t` should follow `blaze.max-binary-size`, which has a dot after the vendor name.
* **Bloom filter keys.** The keys are derived from the forms of [Compiling CQL Expressions from Forms](2026-12-16-cql-forms-design.md).
* **Page store.** The page store has a Cassandra backend as well. Removing Cassandra completely needs a decision for it, too.

### Q25. System Configuration of v2

The [alias](#build) puts either the v1 or the v2 modules on the classpath, but the system configuration has to match them. Today there is a single `blaze.edn`, in the resources of the root project. No module brings a configuration of its own, and the system reads only that one file. The database components and their storage variants make up a large part of it, and v2 needs others.

The proposal is:

* **Components the shared modules refer to keep their keys.** These are `:blaze.db.main/node`, `:blaze.db.admin/node` and `:blaze.db/search-param-registry`. So the configuration of the interactions, operations and jobs doesn't notice the version. Integrant derives the namespaces to load from a key, so a component that keeps its key also keeps its namespace, like `blaze.db.node`. That works only because v1 and v2 are never on one classpath.
* **Components only v2 has get keys and namespaces of their own**, like the internal-id allocator and the `BlobStore`.
* **The database part moves out of `blaze.edn` into the database module**, including the storage variants. v1 and v2 ship it under the same resource path, so the one on the classpath is used. The path has to differ from `blaze.edn`, because only one file per path ends up in the uberjar. The system merges the part into `blaze.edn` when it starts, which is new code.

Some shared components refer to databases and caches directly and not only to the node. `:blaze.job/compact` and `:blaze/admin-api` use the index, transaction and resource databases, `:blaze/cache-collector` the transaction and resource cache. v2 has no transaction and no resource database, so these entries belong into the database part as well.

The alternative is a second complete configuration file for v2. It needs no merging, but repeats everything that doesn't concern the database, and each change has to be made twice until the switch.

This question doesn't block accepting the design, but has to be answered before the first v2 build runs.

### Questions from the Drafts

These can be left to the implementation:

- **Coordinator-side matcher evaluation.** `matches?` / `matcher-transducer` have no coordinator-side consumer today (see [Matchers](#matchers)); if one appears, decide between owner-side evaluation (ship handle + clauses) and body-based matching (evaluate clauses against the materialized body).
- **Conditional clause cross-shard fan-out cost in practice.** Real workload data on conditional-clause prevalence would settle whether independent fan-out or leader-based should be the default.
- **Compartment-index stale-entry cleanup as a background task.** Per the per-version placement rule, stale entries filter at read time via num-changes equality. A periodic compaction-time filter (drop rows whose num-changes is dominated by a later row for the same internal-id) would reclaim space for `$merge`-heavy deployments.
- **Coordinator-side connection pool sizing.** Each node's cluster-client maintains HTTP/2 connections to every peer. With high `M`, per-node pool tuning becomes a follow-up.

### Settled While Merging

Smaller inconsistencies of the drafts were settled as follows:

* The keys of `TypeStats` and `SystemStats` use the 2-byte `tid` and the 6-byte `t`, as in the sharding draft. The core draft called them unchanged.
* `Base64BinaryValue` is part of all lists of sharded CFs. The sharding draft didn't know it yet.
* In standalone deployments, resources of the class `:global-replicated` have the `shard-id` `0xFFFF`, all others `0x0000`.
* Internal ids are allocated in step 5 of the canonical order, after all bodies were rewritten. One place in the core draft had command targets allocated before.
* The `Attachment` and `Binary` payloads the sharding draft lists as an open problem are covered by the `Base64BinaryValue` CF.
* The indices are written while state sync imports each transaction. The build sequence of the core draft had a separate index rebuild after the stream.
* v2 as a whole includes sharding. What the sharding draft called unsharded v2 is the single-shard case here.

## Future Work

### Storage

- **RocksDB value-size limits for non-`base64Binary` content.** Large `base64Binary` payloads are extracted to the `Base64BinaryValue` CF (see [Large primitive values](#large-primitive-values-base64binaryvalue-cf)), so the embedded-document case no longer bloats the `Resource` CF. A single rewritten body could still in principle approach unhealthy RocksDB value sizes through non-binary content (a pathologically large narrative, or a resource with very many elements); operator-enforced per-resource size caps remain the fallback. Minor in practice.
- **Incremental maintenance of large enumerated `Group` / `List`.** FHIR R5 defines `$add` / `$remove` / `$filter` on `Group.member` and `List.entry` for maintaining very large enumerated collections without round-tripping the whole resource (`$filter` returns a `SUBSETTED` projection). **API-layer support is in scope and decouples from storage:** the operations can apply against the normal version-full-body model — the client sends only the delta, and `$filter` reuses the summary / `SUBSETTED` projection path — giving the network and ergonomics win with no storage change. What is **deferred** is *O(delta) storage*: under the full-body model an `$add` to an N-member collection rewrites an N-member body, so building a large collection incrementally is O(N²). The principled fix mirrors `ResourceAsOf` at sub-element granularity — store members as one row each with a validity interval, keyed `(shard-id, group-internal-id, member-identity)`, so `$add` writes one row, `$remove` closes one interval, and the member set at any `t` is an interval-filtered range scan, while the `Group` / `List` scalar fields keep versioning normally in the `Resource` CF. That is a real subsystem (touching version reconstruction, `_history` / `vread`, search, materialization, dedup, purge) for two resource types, so it is gated on a demonstrated workload of frequently-mutated very large enumerated collections. A criteria-based `Group` (`Group.characteristic`) or a CQL / query cohort is usually the better model for population-scale membership than an enumerated `member` list, which further narrows when the temporal-member store is worth building. `CodeSystem.concept` is **not** in scope here: concept *query* is served by the terminology subsystem's own graph/index rather than the `Resource` CF, concepts load wholesale (or live externally via `content`), FHIR defines no incremental concept operation, and `concept` is already skipped on summary reads (it is not `isSummary`).
- **Blob-store janitor.** Active deletion of applied blobs based on Kafka consumer-group offsets, as an alternative to time-based retention. Future optimization.
- **2-byte densely-assigned `c-hash` for search parameter codes** (analogous to the tid table). Smaller win than the type-id change. It saves 2 bytes per row in every sharded CF holding a `c-hash`.
- **CF-per-shard alternative to shard-id prefix.** Each shard's data in its own RocksDB column family. `DropColumnFamily` makes shard moves near-instant; per-CF compaction is cleaner. Trade is per-CF fixed overhead at scale (~2000 CFs on a node owning all 256 shards). Revisit if shard-move latency becomes the bottleneck.
* **`prepare-state-sync` pre-build on v1.** Optional operator command that materialises a permanent `LogicalIdToInternalId` CF on v1 ahead of cutover, shortening the freeze window. Worth implementing if the freeze window matters for very large deployments. It depends on [Q6](#q6-who-mints-the-ids-of-a-v1-source).
* **`--history=live-only` opt-out.** A future opt-in flag that streams only the live tip (no history) for research/non-conformant deployments that don't use the FHIR history API and want a faster bootstrap. It applies to shard moves as well. Default remains full-history.

### Performance of Reads and Applies

- **Replica stickiness via consistent hashing on `internal-id`.** Default replica selection is head-aware among replicas caught up to the pinned `t`; a `hash(internal-id) mod R` selector would additionally pin resources to a primary replica, doubling cache concentration. Operator config flag.
- **Per-instance shard sets for multi-compartment-by-design types.** Today `Communication`, `AuditEvent` etc. are `:global-replicated`. A future `ResourceAsOf.shard-id` as a *set* of shards would let high-fan-out types replicate to exactly the involved compartments. Storage win for `AuditEvent`-heavy deployments. Adds value-shape complexity.
- **Leader-based conditional-clause resolution.** A deterministic leader-per-transaction fans out cross-shard searches and broadcasts the resolution. Cuts cluster-wide RPC by `M×` for transactions with conditional clauses at the cost of a sync barrier on those transactions. Build if conditional-clause traffic dominates apply CPU.
* **Fusing the traversals.** Collecting references and indexing search params both walk the same parsed body and can become one pass.

### Operations

- **Auto-rebalancer.** The first version of sharding is operator-driven. An auto-rebalancer monitors distribution and proposes moves to balance load. Lives as a separate Integrant component with leader election.
- **Coordinated shard-move scheduling.** A scheduler serializing per-node-bandwidth across concurrent moves smooths source-node contention.
- **Live `RF` tuning.** Single `/__admin/replication-factor` endpoint that automates the move sequence. Operator quality-of-life.
- **Per-shard metrics.** Apply latency, sub-query latency, body-fetch latency, cache hit rate, sliced by `shard-id`.
- **Cross-shard request tracing.** OpenTelemetry integration at the cluster-client level.
- **Shard distribution dashboard.** Frontend visualization of `ClusterConfig.assignment` and in-progress moves.

### Protocol and Topology

- **External coordination service for `ClusterConfig`.** Pluggable source (etcd, Consul, K8s API) for dynamic environments.
- **Rack-aware / zone-aware replica placement.** Node-attribute-based `RF` constraints (e.g. "at least K racks").
- **Tunable read consistency per request.** `Prefer: handling=eventual-consistency` header to let each shard serve at its local head, accepting torn cross-shard snapshots for latency.
- **Shard-id width.** 2 bytes accommodates `N ≤ 65535`. Larger `N` would need format expansion; documented as the format boundary.

## Verification

End-to-end tests cover the database and the FHIR surface. Tests with several nodes run multiple JVMs that share a transaction log and the globally replicated metadata and own disjoint sharded data. The tests that depend on an open question are adapted once it's answered.

### Storage, Transactions and State Sync

1. **Internal id allocation** — given a sequence of synthetic transactions including resources, references to existing resources, references to non-existing resources (ref-integrity off), bundle-internal placeholders, conditional refs, and conditional updates, assert: (a) the same internal id is assigned to every reference to the same logical id, (b) phantom ids minted on first reference are reused when the resource is later created, (c) `patient-purge` and `delete-history` do not evict entries from either `LogicalIdToInternalId` or `InternalIdToLogicalId`, (d) forward and reverse mappings are consistent for every allocated id.
1a. **`_history` rendering survives purge** — delete a resource, then `delete-history` its create/put versions; assert the surviving delete tombstone still renders as `Type/id` in `_history` (logical id read from `InternalIdToLogicalId`, not from any body). Also: a resource whose only version is a delete renders correctly.
2. **Determinism** — replay the same tx log on two fresh nodes; byte-compare RocksDB snapshots (per CF) at every `t`. Must match.
3. **Conditional reference resolution** — bundle that references `Patient?identifier=X` where 0, 1, and 2 matches exist; assert success only for the 1-match case and `TxError` otherwise.
4. **Conditional update** — same matrix; assert that a 1-match resolves to a `put` (preserving internal id and incrementing `num-changes`) and a 0-match resolves to a `create` (new internal id).
5. **Inline/spill correctness (distributed storage variant)** — given a synthesised submission with bodies of varied sizes, assert: (a) all bodies inlined when total ≤ threshold, (b) overflow correctly identified and spilled when blob store present, (c) submission rejected upfront when overflow exists without a blob store, (d) sort-ascending-by-size produces the maximum-inlined-count solution under the threshold.
6. **Kafka message size discovery** — apply node configured with a low broker `max.message.bytes`; verify submitter respects it; verify a runtime config change triggers a refresh on next publish error.
7. **Standalone durability under crash** — inject crashes at various points (mid-submit, mid-rewrite, mid-`WriteBatch`, post-commit). Assert: client either gets success and the tx is persisted, or never gets success and there's nothing to recover.
8. **Subscription resync after ring overflow** — slow subscriber in standalone falls behind the in-memory ring; assert it receives a resync signal and can replay forward from `_since`.
9. **Blob store integrity** — tamper with a blob in-place; apply node detects sha256 mismatch on fetch and fails the transaction.
10. **Blob store outage** — block blob-store access during apply; apply loop blocks at the offending commands offset and retries with backoff; recovery resumes cleanly after the blob store returns.
11. **State sync — v1 → v2 migration, bit-identical to v2-native.** Stand up a v1 instance, drive a curated transaction sequence (mixed create/put/delete/conditional/refs/purge). Separately, replay the **same** transaction sequence through a fresh v2 cluster end-to-end. Then state-sync the v1 instance into a second fresh v2 cluster. Assert: every CF (`LogicalIdToInternalId`, `InternalIdToLogicalId`, `ResourceAsOf`, `TypeAsOf`, `SystemAsOf`, search/reference CFs, `Compartment*`, `TypeStats`, `SystemStats`) is byte-identical between the two v2 clusters. This proves the client-side minting algorithm produces exactly the same internal ids as live v2 apply.
12. **State sync — full history preserved.** v1 → v2 migration on a dataset with multiple versions per resource (including deletes and purges). Assert: `_history` (instance, type, system) on v2 returns the same versions in the same order as v1; `vread` for every version succeeds; tombstone metadata is preserved; purged-version metadata rows are present with bodies absent.
13. **State sync — v2 late join.** Three-node v2 cluster; write traffic until the tx-log retention window has rolled past the start; add a fourth node; verify it pulls state from a peer (peer transcribes native internal ids, no scratch CF) and converges to byte-identical CF snapshots as its peers.
14. **State sync — resumability and idempotency.** Interrupt the stream mid-import; reissue `GET ?start-t=<saved>`; verify that re-streamed frames at the transaction boundary write idempotently and the run converges to the same final state as an uninterrupted run. Exercise both source variants.
14a. **State sync — concurrent purge + tx-log catch-up.** Start a sync. While in flight, on the source run a `delete-history` / `patient-purge` whose transaction commits after the iterator's snapshot — its effect (`purged-at?` on the row, body deletion) is invisible to the stream. After `end`, the client tails the tx log from `t_end + 1`, picks up the purge transaction, and applies it locally. Assert final client state matches live source state.
14b. **State sync — source restart mid-stream.** Restart the source process mid-stream. The client retries `GET ?start-t=<saved>`; the source serves a fresh iterator. Assert convergence with an uninterrupted run.
14c. **State sync — client-side mint determinism (v1 source).** Drive a v1 source through a curated transaction sequence (mixed create/put/delete/conditional/refs across types, including same-transaction mutual references and references to absent targets under ref-integrity-off). Run state-sync into two fresh, independent v2 nodes. Assert every CF — including `LogicalIdToInternalId`, `InternalIdToLogicalId`, `ResourceAsOf`, `TypeAsOf`, `SystemAsOf`, the search/reference CFs, `Compartment*`, `TypeStats`, `SystemStats` — is byte-identical between the two v2 nodes. This proves the per-transaction canonical sort produces deterministic ids regardless of which client computes them.
14d. **State sync — client-side mint vs. live v2 apply (v1 source).** Replay the same transaction sequence used in 14c through a fresh v2 cluster end-to-end (live apply path). Compare its final CFs against a v2 node populated by state-sync from a v1 source running the same sequence. Assert byte-identity. This is the load-bearing equivalence: client-side mint must produce the same ids the live v2 apply would have minted.
14e. **State sync — body availability invariant.** Verify v1 never deletes bodies under any operation (including `delete` tombstones, which simply have no body) — needed by the mint's reference-collection pass. Construct a v1 source containing every operation kind v1 supports; assert every create/put version has its body still present.
15. **State sync — per-transaction buffering bound.** Verify the v1-source path holds at most one transaction in the importer at a time. Drive a sequence containing one very large transaction (e.g. a 100 k-resource bundle) followed by many small transactions; assert peak importer memory tracks the large transaction's body footprint, not the cumulative stream.
15a. **Node mode lifecycle.** Cover the state machine: (a) fresh node starts in `:live`; (b) `POST /__admin/mode/migration?source=...` on a live empty node succeeds, refuses subsequent FHIR writes (`503`) and accepts reads; (c) the same call on a non-empty live node returns `409`; (d) a `:migration` node restart resumes migration without operator action; (e) `POST /__admin/mode/live` while `imported_t < source_current_t` returns `409`; (f) the same call with `force=true` succeeds; (g) on success the source is cleared and writes are accepted; (h) re-entering migration on the same DB returns `409` (one-way).
15b. **Joining mode lifecycle.** (a) `POST /__admin/mode/joining?source=...` against a v2 peer on a live empty node succeeds, refuses both reads and writes (`503`) throughout; (b) restart in `:joining` resumes from the persisted source; (c) when a state-sync ends with `end_t + 1` inside tx-log retention AND the gap-shrink ratio `gap_new / gap_prev >= R` (default `R = 0.5`), the node atomically transitions to `:live`, clears `:source`, and begins tx-log tailing from `end_t + 1`; (d) if `end_t + 1` is past retention, the node stays in `:joining` and runs another sync regardless of shrink ratio; (e) if retention is satisfied but the gap is still shrinking faster than `R`, the node runs another sync to keep state-sync's cheaper transcription advantage; (f) the first iteration always runs at least one follow-up sync (no prior gap to measure); (g) `POST /__admin/mode/joining` on a non-empty live node returns `409`; (h) `POST /__admin/mode/joining` against a v1 source returns `409`.
16. **Microbenchmarks** — `modules/db/perf/` (extend existing): index size on disk, scan throughput for `SearchParamValueResource`, point-read latency for `ResourceAsOf` and the resource store. Baseline against v1 on the same Synthea dataset. Target: ≥ 30% reduction in total RocksDB on-disk size for SHA-256-hex id deployments; ≥ 20% improvement in point-read latency.

### Determinism

1. **Per-version shard determinism.** Drive the same transaction sequence (creates, puts, deletes, subject changes, conditional updates, `Patient/$merge` equivalents) through two independent clusters with identical topology. Assert byte-identical content of every sharded and globally-replicated CF on every node.
2. **Internal-id minting cross-node determinism.** Same sequence with at least one phantom-then-create and at least one bundle-internal forward reference. Assert identical id allocations and identical `ResourceAsOf.shard-id` on every node.
3. **Conditional clause cross-shard resolution.** Transaction with conditional reference whose match candidates span shards. Assert every node fans out, aggregates, and reaches the same outcome.

### Locality invariant

4. **Primary-compartment query is RPC-free.** CQL `Patient`-context library whose retrieves resolve only within each patient's compartment or to `:global-replicated` types (e.g., `[Observation: code in valueset] where Observation.subject = Patient`, joined with `Medication` and `Practitioner` references). Run against a population spread across all shards. Instrument cluster-client RPC counters. Assert zero outgoing RPCs per shard during evaluation.
5. **Secondary-membership compartment query crosses shards.** `Observation` with `subject = Patient/A` and `performer = Patient/Y` on different shards. Query `Patient/{Y}/Observation`. Assert local compartment index hit, cross-shard body fetch from `shard(A)`, correct result.

### Subject changes and `$merge`

6. **Subject change per-version placement.** Create with `subject=A`, then PUT with `subject=B`. Assert v1 on `shard(A)`, v2 on `shard(B)`, compartment-A entry for v1 only, compartment-B entry for v2 only, `ResourceAsOf` carries per-version `shard-id`.
7. **`Patient/$merge` cross-shard.** Source patient on `shard(A)`, target on `shard(B)`. Assert every clinical resource's next version is placed on `shard(B)`; source compartment query returns empty (filtered by num-changes mismatch); target compartment query returns merged-in resources.
8. **Stale-compartment-entry filter.** After subject change A→B, query `Patient/{A}/Observation`. Assert zero results.

### CQL Evaluation

9. **CQL aggregate count.** 1M synthetic patients across 256 shards. Assert cluster count matches the single-shard baseline.
10. **CQL stratification merge.** Per-stratum counts match baseline.
11. **Owner-local patient enumeration parity.** The union of the per-shard patient sets enumerated across all owners equals the cluster's patient set at the pinned `t` — no duplicates, no gaps; phantoms and deleted patients excluded.
11a. **Subject-list report merge.** `reportType=subject-list` across shards: the merged `List` contains every qualifying subject exactly once; report and `List` match the single-shard baseline.
12. **Per-shard Bloom-filter cache.** Each shard builds its own filter; second-run latency drops per-shard independently.

### Search and pagination

13. **Type search scatter-gather.** Result Bundle equals baseline.
14. **Type search with `_sort` stable across pages.** Collected pages match sorted baseline; continuation token resumes correctly.
15. **Type search `_total=accurate`.** Returned count equals sum of per-shard counts.
16. **Pagination with streaming cancellation.** Closing coordinator stream propagates to nodes; no iterator leaks.
17. **Cross-shard `_include`.** Result Bundle contains all included resources.
18. **Cross-shard `_revinclude`.** Result Bundle contains all reverse-includes.

### Shard moves

19. **Shard move bit-identical end state.** Move shard 42 from A to B. Assert B's data matches A's pre-move byte-for-byte; A holds no rows with `shard-id = 42` post-move.
20. **Shard move handoff atomicity.** Write traffic during move. Assert every transaction lands either entirely on A (pre-handoff) or entirely on B (post-handoff); no split-state transactions.
21. **Shard move resumability.** Kill target mid-stream; restart; assert final state matches single-pass move.
22. **Concurrent independent shard moves.** Two moves of distinct shards in parallel. Both complete.
23. **Concurrent conflicting shard moves rejected.** Two moves of the same shard: second returns `409 conflict` with config version.
24. **Standalone-to-distributed growth.** Start `M=1, N=256, R=1`. Add second node. Move 128 shards. Assert correct routing and atomic writes; same data inventory.

### Config and consistency

25. **Stale-routing re-dispatch.** Route a sub-query for a moved shard to its former owner; assert the owner serves its still-owned shards, declines the moved shard (reporting the current owner), and the coordinator re-dispatches only that shard to the new owner. Assert an unrelated `ClusterConfig.version` bump triggers no re-dispatch.
26. **Cross-shard read consistency at the coordinator's `t`.** Owners deliberately lagging; scatter-gather search pins the coordinator's head `t`; lagging owners sync to `t` before serving; result equals historical baseline at `t`.
26a. **Head-aware replica selection and freshness backstop.** One replica of a shard held behind `t`: the coordinator picks the caught-up replica, no wait. All replicas held behind `t` beyond the freshness threshold: the request waits briefly or returns `412`, per policy.
27. **Paginated stable snapshot.** Page 1 at pinned `t`; advance cluster; page 2 reflects `t` not latest.
27a. **Session token (`Prefer: blaze-min-t`).** Write through node A; read through node B carrying the write's `t` from the `ETag`: B waits until its head reaches `t`, the read sees the write, `Preference-Applied` is returned, and no tx-log access occurs (instrumented). A `t` from the future: bounded wait, then `412`. vread of the write's `Location` through node B succeeds with no token.
27b. **Strong mode.** `READ_CONSISTENCY=strong`: write through node A; an immediate token-less read through node B sees the write.
27c. **Staleness watchdog.** Stall one node's apply while writes continue; its reads return `503` once the staleness bound is exceeded; reads recover when apply resumes.

### Performance Targets

28. **Microbenchmarks.** Targets:
    - Compartment query latency ≤ single-shard baseline (ideally improved by smaller per-shard working sets).
    - Type search throughput ≥ 2× baseline on `M=4` (per-node parallelism).
    - CQL aggregate throughput ≥ `M × 0.8` baseline (near-linear scaling).
    - Disk per node ≤ `(R/M) × baseline-disk + ~150 GB` globally-replicated metadata (for billion-resource projection).
    - Apply throughput equal to a single shard (single-partition tx-log ceiling).
29. **Bulk-import scaling.** 1M-resource Bundle spanning every shard; Layer 1 distributes across nodes; total apply time ≤ `1/M × single-node baseline`.

### Standalone Parity

30. **`N=1` standalone.** Run the full test suite against `N=1` standalone.
31. **`N=256` standalone parity.** Same test suite against `N=256, M=1, R=1`. Same FHIR-surface behavior; verify parallel-iteration speedup on type searches microbenchmark.
