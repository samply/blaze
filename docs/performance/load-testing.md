# Load Testing

## Systems

The following system was used for the performance evaluation:

| System   | Provider | CPU         | Cores |     RAM | SSD                                                  |
|----------|----------|-------------|------:|--------:|------------------------------------------------------|
| A5N46    | on-prem  | Ryzen 9900X |    24 |  96 GiB | 4 TB Samsung 990 Pro                                 |
| A5N46-O1 | on-prem  | Ryzen 9900X |    24 |  96 GiB | 4 TB Samsung 990 Pro, WALs on 16 GB Intel Optane M10 |
| LEA47    | on-prem  | EPYC 7543P  |    16 | 128 GiB | 3.2 TB Intel P5600 over vSAN                         |
| LEA79    | on-prem  | EPYC 9555   |   128 | 512 GiB | 12.8 TB Huawei OceanDisk 300P                        |

All systems were configured according to the [Production Configuration](../production-configuration.md) guide. Deviating from it, all runs on all systems use a `DB_RESOURCE_STORE_KV_THREADS` of 128 instead of the default of 4, matching the highest concurrency level of the sweep. That variable sizes the thread pool the resource store uses to read and write resources. Every transaction hands all its resources to that pool as one unit, so the pool size caps how many transactions can write to the resource database at the same time. RocksDB merges concurrent writers into [group commits][3]: the writers waiting at any moment are batched into a single write-ahead log write followed by a single fsync, so the cost of that fsync — which dominates a write on systems with slow syncs — is shared by the whole group. With only four threads, at most four transactions can join a group, whereas 128 threads allow much larger groups and so a considerably higher write throughput. Sizing the pool to the concurrency also keeps it from becoming a queue of its own; see [Resource Store Write Concurrency](../production-configuration.md#resource-store-write-concurrency).

For the same reason, all systems use a `DB_RESOURCE_INDEXER_THREADS` of 128 instead of the default of 4. That variable sizes the thread pool that indexes the resources of the transactions, one resource per thread at a time. With the small transactions of this test, the default goes unnoticed on disks with slow syncs, because the disk limits the throughput long before the indexer does. On LEA79, however, four threads cap the transaction load test at about 8,000 transactions/s from 8 clients on, less than half of what the system reaches with 128 threads; see [Resource Indexer Concurrency](../production-configuration.md#resource-indexer-concurrency).

In addition, the JVM heap of all systems is fixed at its maximum size by setting `-Xms` to the value of `-Xmx`. Left to size the heap itself, the JVM starts with a small one and can shrink it again during a run. On LEA79, such a shrink in the middle of the sweep was followed by a burst of garbage collection pauses that more than doubled the q99 at 64 clients.

## Datasets

The following datasets were used:

| Dataset | History  | # Pat. ¹ | # Res. ² | # Obs. ³ | Size on SSD |
|---------|----------|---------:|---------:|---------:|------------:|
| 1M      | 10 years |      1 M |   1044 M |    593 M |    1045 GiB |

¹ Number of Patients, ² Total Number of Resources, ³ Number of Observations

## Methods

The load testing tool [k6][1] is used to create load from another host in the same network as the test system.

Each test is a k6 script in the `load-testing` directory and is run via the `Makefile`. The FHIR base URL of the system under test — for example a Blaze running in a Docker container — is passed via the `BASE` environment variable:

```sh
BASE=http://localhost:8080/fhir k6 run patient-everything.js
```

The optional `DURATION` environment variable (default 60 s) sets how long each concurrency level runs.

The transaction test reads the version of the system under test from its CapabilityStatement and writes it into the `version` column of its results, so that each result file carries the version it was measured against.

Single runs of the transaction test vary by about 5 % in throughput, so each measurement consists of three runs, of which the per-level median is published. Every run needs an empty server, so for this test k6 runs on the system under test itself, where Blaze is started via the `docker-compose-<system>.yml` of that system. In front of every run, the `reset.sh` script shuts Blaze down, deletes the contents of the host directory the Compose file mounts as data volume and of the host directories mounted below it, like separate WAL directories, starts Blaze again and waits for it to become healthy.

The results of several Blaze versions are kept side by side, so that the development of the performance can be followed over time. A version is either a release like `1.10.0` or, for a development build, the version the build reports in the CapabilityStatement, like `1.15.0-alpha.3.61+a74d4aa4f`. It is derived from the last release tag and contains the number of commits since then and the commit hash. Builds from before 1.15.0-alpha.3 report only the commit hash. The `transaction` target of the `Makefile` runs the test on one system, named by `SYSTEM`, against one version. To measure a release, pass its version in `VERSION`. Blaze is then started from the image `samply/blaze:<version>`, and k6 fails the run if the server reports another version:

```sh
make transaction SYSTEM=LEA47 VERSION=1.10.0
```

Without `VERSION`, the target measures a development build. Blaze is then started from the image `blaze:latest`, which has to be built on the system under test beforehand. The version is not known when calling `make`, so the target takes it from the running server:

```sh
make transaction SYSTEM=LEA47
```

To measure another image instead, like the current main branch, name it in `IMAGE`. The results are named after the version the server reports, so they are named correctly whatever image runs. Compose pulls an image only if it's missing, so pull it beforehand to measure its newest build:

```sh
docker pull samply/blaze:main
IMAGE=samply/blaze:main make transaction SYSTEM=LEA47
```

The target always runs, even if the results of that version already exist, and replaces them. Each system keeps the results of at most one development build, so a new development run replaces the previous one. A release run also replaces the development build of that system if its commit is contained in the release, that is, if it is an ancestor of the release tag `v<version>`. The check needs the tags, so run `git fetch --tags` beforehand. If git doesn't know the commit or the tag, the development run is kept and a warning is printed. Only the results of releases accumulate.

The median of the three runs is written to `load-testing/data/transaction/<system>/<version>.csv`, and the single runs are kept in `load-testing/data/raw/transaction/<system>/<version>-<run>.csv`. When the testing method changes, all stored releases are run again with the new method, so that all results of a system were measured the same way.

The transaction test sweeps over the concurrency levels 1 to 128, one after the other. The optional `VUS` environment variable restricts it to a single level, which is what to use while profiling the server: the batches of the transaction log and the resource store grow with the number of concurrent clients, so every level has its own ratio of per-batch to per-entry work that a profile over the whole sweep would blur. Such a run reports its result line on stdout instead of writing the CSV, so it leaves the committed sweep data alone:

```sh
BASE=http://localhost:8080/fhir VUS=64 DURATION=300 k6 run transaction.js
```

To record a profile of Blaze at a single level, use the `profile-transaction.sh` script described in [Profiling](profiling.md#transaction-load-test).

## Single Patient Reads

### Results

| Dataset | System | VUs | Req/s |  med |  q95 |  q99 |
|---------|--------|----:|------:|-----:|-----:|-----:|
| 1M      | A5N46  |   1 |  1405 | 0.50 | 0.74 | 1.47 |
| 1M      | A5N46  |   2 |  3907 | 0.45 | 0.57 | 0.67 |
| 1M      | A5N46  |   4 |  7248 | 0.53 | 0.59 | 0.69 |
| 1M      | A5N46  |   8 | 13381 | 0.55 | 0.67 | 0.88 |
| 1M      | A5N46  |  16 | 23678 | 0.60 | 0.82 | 1.21 |
| 1M      | A5N46  |  32 | 38314 | 0.73 | 1.13 | 1.90 |
| 1M      | A5N46  |  48 | 45679 | 0.89 | 1.58 | 3.22 |
| 1M      | A5N46  |  64 | 48868 | 1.07 | 2.20 | 4.12 |

## Patient Everything

### Results

| Dataset | System | VUs | Req/s |   med |   q95 |   q99 |
|---------|--------|----:|------:|------:|------:|------:|
| 1M      | A5N46  |   1 | 40.50 |  15.7 |  28.3 |  54.7 |
| 1M      | A5N46  |   2 | 73.07 |  16.9 |  31.7 |  41.7 |
| 1M      | A5N46  |   4 | 162.9 |  21.9 |  42.3 |  59.0 |
| 1M      | A5N46  |   8 | 234.9 |  30.5 |  60.1 |  90.2 |
| 1M      | A5N46  |  16 | 261.2 |  57.6 |  98.7 | 125.1 |
| 1M      | A5N46  |  32 | 258.7 | 119.4 | 174.3 | 202.1 |

## Transaction

This write test measures the throughput and latency of small [FHIR transactions][2].

The [`transaction.js`](load-testing/transaction.js) script repeatedly `POST`s a small transaction bundle to the FHIR base URL. Each bundle creates one Patient and one Observation, where the Observation references the Patient via a bundle-internal URN, so reference resolution is exercised as well. The Patient's birthDate and the Observation's systolic blood pressure are randomized per transaction, so the date and quantity search-param indices see a realistic spread of values instead of a single repeated entry. New resources are created on every request, so the database grows over the course of the run.

All runs start from an empty database and grow it with every request, so there is no fixed dataset. The test was run on four systems to show how strongly transaction throughput depends on disk performance (see [Disk Performance](disk-perf.md)): LEA79 stores its data on a local NVMe disk with an fsync latency of a few microseconds, LEA47 accesses its disk over vSAN with an fsync latency of about 2 ms, and A5N46 uses a local consumer NVMe SSD that acknowledges a sync only once the data has reached the flash, at about 5 ms. A5N46-O1 is A5N46 with the write-ahead logs of the transaction log and the resource store on a separate Optane SSD, so it shows how much of the difference these two logs account for.

### Results

Every transaction durably writes its transaction log entry and its resources before it is answered, so the disk's sync behaviour sets the processing time. It does not cap the throughput, though: the transaction log batches all transactions submitted while the previous write was in flight into a single write followed by one fsync, and the resource store group-commits its concurrent writers the same way. The batches grow with the number of concurrent clients, so throughput scales past the disk's raw fsync rate.

All values are the per-level medians of three runs. The charts show the newest run of each system by default, and the text below describes that run. It's Blaze 1.14.1 on LEA79, A5N46 and A5N46-O1, and a development build at commit `5773c58b` on LEA47. The buttons above each chart select the versions to show, and up to two of them can be compared in the same chart.

<VersionedLineChart dir="load-testing/data/transaction/LEA47"
  title="Transaction (LEA47)"
  x-log :x-min="1" :x-max="128" :x-ticks="[1, 2, 4, 8, 16, 32, 64, 128]" />

LEA47 scales to about 2630 transactions/s at 32 clients — more than five transactions per fsync at its 484 fsyncs/s — and on to 3327 at 64 clients, but gains little beyond that with 3621 at 128 clients, about seven and a half transactions per fsync. The median processing time roughly doubles at each of the last two levels instead, from 11 ms at 32 clients to 18 ms at 64 and 34 ms at 128, with a q99 of 74 ms at 128 clients. With the throughput staying put while the concurrency doubles, the clients added beyond 64 only queue.

<VersionedLineChart dir="load-testing/data/transaction/LEA79"
  title="Transaction (LEA79)"
  x-log :x-min="1" :x-max="128" :x-ticks="[1, 2, 4, 8, 16, 32, 64, 128]" />

LEA79 syncs from a write cache in a few microseconds and is not disk-bound at all: throughput scales to about 12,600 transactions/s at 16 clients and grows more slowly from there, to about 16,600 at 64 and 18,100 at 128 clients, with a median processing time of 6.3 ms and a q99 of 9.2 ms at 128 clients.

<VersionedLineChart dir="load-testing/data/transaction/A5N46"
  title="Transaction (A5N46)"
  x-log :x-min="1" :x-max="128" :x-ticks="[1, 2, 4, 8, 16, 32, 64, 128]" />

A5N46 shows the batching most clearly. Its drive syncs at only 178/s, which keeps the median processing time between 30 and 38 ms from 4 clients on — but with the batches growing along the concurrency, throughput roughly doubles with every doubling of clients: 227 transactions/s at 8 clients, 902 at 32, 1806 at 64 and 3565 at 128 clients, twenty transactions per fsync.

The processing time never leaves that plateau: the median stays there and the q99 between 42 and 44 ms at every level up to 128 clients, so the time a client waits for the disk doesn't depend on how many others share the fsync. That is what makes the doubling possible in the first place, and it holds only as long as the resource store has a free thread for every client — which is why these runs size its pool to the highest concurrency level of the sweep.

The lower throughput compared to the older versions most likely comes from the system and not from Blaze. It was slower when 1.14.1 was measured: in repeated measurements with a single client, 1.13.0 also reached only 76 to 83 transactions/s instead of 88, and 1.14.1 75 to 81.

<VersionedLineChart dir="load-testing/data/transaction/A5N46-O1"
  title="Transaction (A5N46-O1)"
  x-log :x-min="1" :x-max="128" :x-ticks="[1, 2, 4, 8, 16, 32, 64, 128]" />

A5N46-O1 differs from A5N46 only in the disk of the two write-ahead logs, but behaves like LEA79. A single client already reaches about 1,200 transactions/s instead of 77, with a median processing time of 0.5 ms instead of 12.5 ms. Throughput scales to about 10,000 transactions/s at 16 clients and grows more slowly from there, to about 15,100 at 64 and 16,100 at 128 clients, with a median processing time of 7.6 ms and a q99 of 10.9 ms at 128 clients. That's 89 % of the throughput of LEA79, which has more than five times as many cores.

| Clients | A5N46 [1/s] | A5N46-O1 [1/s] | Factor | A5N46 Median [ms] | A5N46-O1 Median [ms] |
|--------:|------------:|---------------:|-------:|------------------:|---------------------:|
|       1 |          77 |          1,216 |   15.9 |              12.5 |                  0.5 |
|       2 |          94 |          2,577 |   27.5 |              20.1 |                  0.5 |
|       4 |         119 |          4,523 |   38.0 |              29.9 |                  0.7 |
|       8 |         227 |          6,621 |   29.2 |              36.9 |                  1.0 |
|      16 |         488 |          9,987 |   20.5 |              29.8 |                  1.4 |
|      32 |         902 |         12,927 |   14.3 |              37.3 |                  2.2 |
|      64 |       1,806 |         15,134 |    8.4 |              37.4 |                  4.1 |
|     128 |       3,565 |         16,075 |    4.5 |              38.1 |                  7.6 |

The gain is largest at few clients, because there are few transactions to share an fsync, so A5N46 spends most of its time waiting for the disk. With more clients, A5N46 catches up through its growing batches, but still reaches less than a quarter of the throughput of A5N46-O1 at 128 clients. Everything else, including the databases themselves, is still on the consumer SSD. So on a system with slow syncs, a small second SSD with fast syncs for these two logs is enough for such small transactions, set via [`TRANSACTION_DB_WAL_DIR`](../deployment/environment-variables.md#transaction-db-wal-dir) and [`RESOURCE_DB_WAL_DIR`](../deployment/environment-variables.md#resource-db-wal-dir).

## Doctors on Call

This write test measures how many concurrent changes the two ways to [preserve invariants across requests](../consistency.md#preserving-invariants-across-requests) are able to handle: one Group with all doctors on call, updated with `If-Match`, and one PractitionerRole per doctor, updated in a transaction with `ifMatch`. So it measures how many compare-and-set (CAS) changes per second Blaze is able to handle: changes that are only accepted if the resources they are based on are still current.

In the [`on-call.js`](load-testing/on-call.js) script, changes arrive at random times, regardless of how fast Blaze answers. The [transaction test](#transaction) uses a fixed number of clients instead, which slow down together with the server and so would hide an overload. Each change takes one of 50 doctors, selected at random, on or off call. It consists of the lookup and the write, and starts again immediately if the write fails with a `412 Precondition Failed`.

The example is slightly unrealistic, because the test is about the CAS changes, not about a duty roster. Real teams on call are usually smaller and change far less often. At the beginning, half of the 50 doctors are on call, and because the doctors are selected at random, it stays at about half of them. So the rule that somebody has to stay on call practically never prevents a change, and the test measures the conflicts only.

The PractitionerRoles benefit disproportionately from the large number of doctors. They conflict only if two changes concern the same doctor, which would happen more often with fewer doctors. With the Group, all changes concern the same resource, regardless of the number of doctors.

Every measurement starts with an empty server of its own, so that it isn't affected by a previous one, like by the remains of an overload. Before it, a warm-up of 20 seconds changes other doctors with 8 clients that don't get into conflict with each other. Without it, a cold server can be overloaded at rates it handles well otherwise.

The test measures 20, 50, 100, 200, 500 and 1,000 changes per second for 30 seconds each, with both ways. At most 1,000 changes are in progress at the same time, further ones are dropped.

The results contain the changes accepted per second, the write attempts per accepted change, the number of changes that ended with an error, and the time from the arrival of a change until it's accepted, including all attempts. If fewer changes are accepted than arrive, the system is overloaded. With the Group, the number accepted then doesn't stay at the limit but collapses, because the changes waiting to be repeated conflict with each other.

As with the transaction test, Blaze runs on the system under test itself, and the median of three runs is taken per way and rate. All three take about 40 minutes:

```sh
make on-call SYSTEM=LEA47 VERSION=1.14.1
```

Without `VERSION`, the image `blaze:latest` is tested. To test another image, like the current main branch, name it in `IMAGE` and leave out `VERSION`, because the run fails if the server reports another version:

```sh
docker pull samply/blaze:main
IMAGE=samply/blaze:main make on-call SYSTEM=LEA47
```

The median is written to `load-testing/data/on-call/<system>.csv` and the single runs to `load-testing/data/raw/on-call/<system>-<run>.csv`. They replace the results of the previous version, and the column `version` contains the version the server reported.

The script itself runs a single measurement and prints its result, which can be used for a short test:

```sh
BASE=http://localhost:8080/fhir WAY=group RATE=50 DURATION=10 k6 run on-call.js
```

### Results

All three systems ran a development build of Blaze 1.15.0 with the same code. No change ended with an error. All values are the medians of three runs. In all of them, the same rates led to an overload. A few changes haven't started when a measurement ends, because of the random arrival, so about 2 % less than the given rate are accepted even without an overload. Where no changes are missing, the curves of both ways lie on top of each other.

#### LEA79

<OnCallChart src="load-testing/data/on-call/LEA79.csv"
  title="Doctors on Call (Accepted Changes, LEA79)" />

<OnCallChart src="load-testing/data/on-call/LEA79.csv" metric="time"
  title="Doctors on Call (Time, LEA79)" />

| Changes/s | Way               | Accepted/s | Attempts | Median [ms] | q99 [ms] |
|----------:|-------------------|-----------:|---------:|------------:|---------:|
|        20 | Group             |         20 |      1.0 |           2 |        4 |
|        20 | PractitionerRoles |         20 |      1.0 |           2 |        3 |
|        50 | Group             |         49 |      1.1 |           1 |        4 |
|        50 | PractitionerRoles |         49 |      1.0 |           1 |        3 |
|       100 | Group             |         98 |      1.1 |           1 |        5 |
|       100 | PractitionerRoles |         98 |      1.0 |           1 |        3 |
|       200 | Group             |        197 |      1.2 |           1 |        6 |
|       200 | PractitionerRoles |        197 |      1.0 |           1 |        3 |
|       500 | Group             |        492 |      2.5 |           2 |       30 |
|       500 | PractitionerRoles |        492 |      1.0 |           1 |        3 |
|     1,000 | Group             |   overload |          |             |          |
|     1,000 | PractitionerRoles |        983 |      1.0 |           1 |        4 |

#### A5N46

<OnCallChart src="load-testing/data/on-call/A5N46.csv"
  title="Doctors on Call (Accepted Changes, A5N46)" />

<OnCallChart src="load-testing/data/on-call/A5N46.csv" metric="time"
  title="Doctors on Call (Time, A5N46)" />

| Changes/s | Way               | Accepted/s | Attempts | Median [ms] | q99 [ms] |
|----------:|-------------------|-----------:|---------:|------------:|---------:|
|        20 | Group             |         20 |      1.5 |          16 |      170 |
|        20 | PractitionerRoles |         20 |      1.0 |          16 |       36 |
|        50 | Group             |   overload |          |             |          |
|        50 | PractitionerRoles |         49 |      1.0 |          15 |       50 |
|       100 | Group             |   overload |          |             |          |
|       100 | PractitionerRoles |         98 |      1.1 |          30 |       86 |
|       200 | Group             |   overload |          |             |          |
|       200 | PractitionerRoles |        196 |      1.2 |          36 |      121 |
|       500 | Group             |   overload |          |             |          |
|       500 | PractitionerRoles |        491 |      2.0 |          60 |      284 |
|     1,000 | Group             |   overload |          |             |          |
|     1,000 | PractitionerRoles |   overload |          |             |          |

#### A5N46-O1

A5N46-O1 is A5N46 with the write-ahead logs of the transaction log and the resource store on a separate Optane SSD.

<OnCallChart src="load-testing/data/on-call/A5N46-O1.csv"
  title="Doctors on Call (Accepted Changes, A5N46-O1)" />

<OnCallChart src="load-testing/data/on-call/A5N46-O1.csv" metric="time"
  title="Doctors on Call (Time, A5N46-O1)" />

| Changes/s | Way               | Accepted/s | Attempts | Median [ms] | q99 [ms] |
|----------:|-------------------|-----------:|---------:|------------:|---------:|
|        20 | Group             |         20 |      1.0 |           3 |        7 |
|        20 | PractitionerRoles |         20 |      1.0 |           3 |        5 |
|        50 | Group             |         49 |      1.1 |           2 |        7 |
|        50 | PractitionerRoles |         49 |      1.0 |           2 |        5 |
|       100 | Group             |         98 |      1.2 |           2 |        7 |
|       100 | PractitionerRoles |         98 |      1.0 |           2 |        5 |
|       200 | Group             |        196 |      1.4 |           2 |        9 |
|       200 | PractitionerRoles |        197 |      1.0 |           2 |        4 |
|       500 | Group             |   overload |          |             |          |
|       500 | PractitionerRoles |        492 |      1.0 |           2 |        5 |
|     1,000 | Group             |   overload |          |             |          |
|     1,000 | PractitionerRoles |        983 |      1.0 |           1 |        7 |

The Group handles 500 changes per second on LEA79, 200 on A5N46-O1, but only 20 on A5N46. All changes update the same resource, so they can only be accepted one after the other. How many that are per second depends on how long a single change takes, and so mainly on the disk. At low rates, that's a median of 1 to 2 ms on LEA79, 2 to 3 ms on A5N46-O1 and 16 ms on A5N46. A5N46 and A5N46-O1 differ only in the disk of the two write-ahead logs, so moving them to a disk with fast syncs already increases the rate the Group handles from 20 to 200 changes per second.

PractitionerRoles conflict only if two changes concern the same doctor, as the one going on or off call or as the other one. So changes of different doctors are accepted concurrently. LEA79 and A5N46-O1 handle all rates measured with hardly more than one attempt, and A5N46 up to 500 changes per second with two attempts.

The charts of the times and the tables have no values for an overload, because they depend on how many changes are allowed to be in progress. The number accepted collapses there: with the Group at 1,000 changes per second, LEA79 accepted only 37 per second, A5N46-O1 23 and A5N46 6.

[1]: <https://k6.io>
[2]: <https://www.hl7.org/fhir/http.html#transaction>
[3]: <https://github.com/facebook/rocksdb/wiki/WAL-Performance>
