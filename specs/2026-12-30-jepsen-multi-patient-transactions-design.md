# Testing Transactions over Several Patients with Jepsen

- Start Date: 2026-12-30
- Status: Accepted
- Issues: #5024

## Summary

A new Jepsen test checks that transactions over several patients are strictly serializable. Each write changes 2 to 5 patients in one transaction bundle. Separate requests read 2 to 5 of the same patients on a single database state, with a transaction bundle or a batch bundle that contains only `GET` entries or with a search for several IDs, whose result comes on one page or on several. So far, the documentation doesn't promise a single state for the reads of a batch. This design adds that promise, which the implementation already keeps. Elle, the transaction checker that comes with Jepsen, searches the history for cycles. It gets the order of the writes from Blaze, as the `t` of each transaction. A small check of our own covers what Elle can't see: whether the versions Blaze returns are right.

## Motivation

All existing Jepsen tests read and write one patient per operation. They show that each patient on its own is linearizable, as described in [Checking Jepsen Histories by Version Order](2026-12-22-jepsen-version-order-checker-design.md). They can't show that a transaction over several patients is atomic and isolated. The following errors would go unnoticed:

* A read sees the changes of a transaction on one patient, but not on another.
* A read sees two patients at different database states.
* A read that starts after a transaction completed sees only some of its changes, for example on another node.

The [transaction](../docs/api/interaction/transaction.md) documentation promises atomicity and isolation, and the earlier design names this test as future work.

### Goals

* Show that transactions writing several patients and requests reading several patients are strictly serializable, on the standalone and the distributed setup.
* Read only with requests for which Blaze guarantees a single database state.
* Document that guarantee for the reads of a batch, also if the batch contains writes.
* Show that all pages of a search come from the same database state.
* Find torn reads, partly visible writes, stale reads and wrong versions.
* No failure without an error in Blaze or its environment. The check takes seconds.
* At least 8 operations in flight on average on the standalone setup.

### Non-Goals

* No transactions that read and write. Blaze executes the `GET` entries of a transaction after its writes, so a write can never depend on a read of the same transaction. See Future Work.
* No resets, deletes, creates or conditional writes.
* No faults like killed nodes or network partitions.
* No change of any production code.

## Design

### Which Reads See a Single Database State

A test of isolation is only meaningful if the read itself is supposed to see one database state. Three kinds of requests come into question:

| Request                             | One database state? | Promised by the documentation?                               |
|-------------------------------------|---------------------|--------------------------------------------------------------|
| Transaction bundle with only `GET`s | yes                 | yes, transactions are isolated from all other requests       |
| Search with `_id=a,b,c`             | yes                 | yes, a paging session operates on a stable database snapshot |
| Batch bundle with only `GET`s       | yes                 | not yet, see [Reads of a Batch](#reads-of-a-batch)           |

The test uses all three. Each gets its database value from a single call of `with-sync-db`. On both setups, it sees every transaction that completed before the request started, on whichever node. That is what the test checks.

The three kinds of requests open the database value in different places:

* **Transaction bundle:** without write entries there are no transaction operations, so `blaze.interaction.transaction` opens one database value and builds all response entries with it. Each `GET` entry is passed to the batch handler together with that database value.
* **Batch bundle:** `blaze.interaction.transaction` opens one database value before it processes the first entry, and passes it to the batch handler with every entry. The routes of the batch handler don't have the middleware that opens a database value per request.
* **Search:** the `wrap-db` middleware opens one database value for the request. Page links carry its `t`, so further pages see the same state. The test uses two variants of the search:
  * **On one page:** with the default page size of 50, all patients fit on the first page.
  * **On several pages:** with `_count=1`, each patient comes on a page of its own. The client follows the next links until there is none left. Writes can happen between two pages, and on the distributed setup, the pages can come from different nodes. So this variant checks that the next link keeps the state of the first page.

Reading each patient with a request of its own gives no single state.

Two runs against Blaze 1.15.0-alpha.3 on the standalone setup confirm this. In each, 32 threads wrote and read 2 to 5 of 5 patients. The first took 30 seconds, the second 25 seconds:

| Run | Read                    | Reads | Torn  | Stale |
|-----|-------------------------|-------|-------|-------|
| 1   | transaction bundle      | 5,213 | 0     | 0     |
| 1   | batch bundle            | 5,179 | 0     | 0     |
| 1   | search on one page      | 5,179 | 0     | 0     |
| 1   | one request per patient | 5,164 | 4,800 | 0     |
| 2   | search on several pages | 6,540 | 0     | 0     |
| 2   | one request per patient | 6,575 | 6,089 | 0     |

One request per patient reveals torn reads in both runs, so the load is high enough. A search with `_count=1` needs just as many requests, but none of its results was torn.

### Reads of a Batch

The documentation of the [batch](../docs/api/interaction/batch.md) interaction says that its actions "can be interleaved by other individual requests or actions from other batch interactions". That stays true for the writes. For the reads, it gets the following promise:

1. The reads, versioned reads, searches and history reads of a batch return resources from the same database state. It's the state that is current when Blaze starts to process the batch, before its first entry.
2. That state contains every transaction that completed before the client sent the batch. A transaction that was still running when the client sent the batch may or may not be part of the state, because the two requests overlap. Either way, all of these reads agree: they see all of its changes or none.
3. The resources returned don't contain changes made by the writes of the batch, regardless of the order of the entries. A client that wants to read what it has written uses a [transaction](../docs/api/interaction/transaction.md) bundle, whose `GET` entries see the state after the writes, or a separate request after the batch.

The rules describe what Blaze already does, so no production code changes. Clients can already observe this behaviour, so changing it would be a breaking change.

The FHIR specification doesn't define which state the reads of a batch see, so the rules are a promise of Blaze alone:

* FHIR R4 forbids only interdependencies between entries "that cause change on the server". A batch that updates a patient and also reads it is therefore allowed.
* FHIR R4 also considers batches to be executed in the same order as transactions, so with the `GET` entries last, but adds that the order should not matter. By that order one would rather expect a read to return the new state, as it does in a transaction bundle. Blaze returns the old one. The documentation names this difference.
* FHIR R6 closes the gap for reads ([FHIR-51049](https://jira.hl7.org/browse/FHIR-51049)): "Batches SHOULD not have interdependencies between entries such that they cannot be processed independently, irrespective of whether they cause change on the server." So the documentation advises against batches that read resources they also write.

For example, `Patient/0` has the value 1. In a batch with the entries `PUT Patient/0` with the value 2, `GET Patient/0` and `GET Patient/0/_history`, the read returns the value 1 and the history doesn't contain the new version.

A run against Blaze 1.15.0-alpha.3 on the standalone setup confirms the rules for mixed batches, too. In 20 seconds, 32 threads sent 11,533 batches with three reads and two writes, with other transactions in between. No batch had torn or stale reads, and none saw its own writes.

### Workload

* The test uses 5 patients and 32 threads. The IDs have a random prefix per run. Few patients make it likely that transactions overlap.
* The first operation writes all 5 patients. The others start after it completed, so every read has to find its patients.
* Then the threads mix writes and reads, half of each. The reads are split evenly between the four kinds: transaction bundle, batch bundle, search on one page and search on several pages. Each operation selects 2 to 5 patients at random.
* A write is a transaction bundle with one `PUT` per patient. All patients of a write get the same value in `multipleBirthInteger`. The values ascend from write to write, so each value identifies its write and always creates a new version.
* On both setups, the threads send their requests practically without a pause. As in the register test on the standalone setup, a new operation may start every 0.2 ms on average, which is faster than Blaze answers, so nearly all threads are waiting for a response. The existing tests limit the rate on the distributed setup to one operation every 10 ms. The new test runs without that limit, because the distributed setup sustains the full load, as described in [Verification](#verification).
* The test takes 60 seconds. The timeout of 10 seconds and the logging follow the existing tests.

### Operations

The operations use the format of `elle.rw-register`, with the versions next to the values:

```clojure
{:f :write            :value [[:w 0 17] [:w 3 17]]          :versions [42 42]}
{:f :read-transaction :value [[:r 0 17] [:r 1 12] [:r 3 17]] :versions [42 37 42]}
{:f :read-batch       :value [[:r 0 17] [:r 2 12]]           :versions [42 37]}
{:f :read-search      :value [[:r 1 12] [:r 3 17]]           :versions [37 42]}
{:f :read-pages       :value [[:r 0 17] [:r 1 12]]           :versions [42 37]}
```

* The versions of a write come from the `etag` of each response entry, those of a read from `meta.versionId` of each patient.
* The results of a read are assigned to the patients by their ID, not by their position, because a search returns its matches in an order of its own.
* A search on several pages is one operation. It starts with the request of the first page and ends with the response of the last one. If one of the pages fails, the whole read is a failed request. The timeout of 10 seconds applies to all pages together.
* A patient that is missing, either as an entry with status 404 or because the search doesn't return it, is read as value `nil` with version 0. That isn't a failed request, but Elle reports it, because the first write already created all patients.
* An entry with any other status than 200 or 404 makes the whole read a failed request.

### Checks

The result combines three checkers. All have to be valid.

**1. Operations.** The existing `checker/operations` with the five kinds of operations. As in the other tests, a failed request or a missing kind of operation gives the result `:unknown`, which fails the run. In that case, the other two checks don't run. This also matters for Elle, because the `t` of a failed write is unknown.

**2. Versions.** Elle trusts the `t` it gets and doesn't look at the versions of the reads. It also ignores a value that nobody wrote. So a check of our own verifies in one pass:

1. All patients of a write have the same version. It's the `t` of the transaction.
2. The `t` of all writes are distinct.
3. For every value read, there is a write of that value to that patient, and its `t` is the version read.
4. The `t` of a write is greater than all versions returned by operations that completed before the write was invoked.

**3. Strict serializability.** `elle.rw-register`, called through `jepsen.tests.cycle.wr/checker`, with these options:

* `:consistency-models [:strict-serializable]`. Elle then also takes the real-time order into account.
* `:transaction-order`, a map from the `:index` of the completion of each write to its `t`. It has to be built from the history, so our checker creates the one of Jepsen inside of its `check` function.

`:transaction-order` tells Elle in which order the values of each patient were written. Only the writes need an entry, because Elle derives the version order from writes only. From it, Elle knows for each read which write comes next, and a torn or stale read becomes a cycle. For example, `t` 42 writes patients 0 and 3. A read that returns the new value of patient 0 comes after `t` 42. If it returns the old value of patient 3, it also comes before `t` 42. Elle reports this cycle as `G-single-item`.

Without `:transaction-order`, Elle knows only that every value comes after the initial state and which write each read has seen. It then misses most errors, as shown under Verification. The options `:linearizable-keys?` and `:sequential-keys?` aren't used, because Elle documents them as possibly incorrect.

### Integration

* The test is a namespace `blaze.jepsen.multi-patient` in `modules/jepsen`, with the checks in `blaze.jepsen.checker`. A single target `multi-patient-test` is enough, because both setups use the same rate.
* Elle is already a dependency of Jepsen, so no new one is needed.
* Loading Elle also loads AWT, which fails on a machine without a display. All tests load Elle with the namespace of the checks. So the aliases of all tests, including the one of the unit tests, set `-Djava.awt.headless=true`.
* Elle writes its explanations into the store directory, which both jobs already upload if a test fails. Its plots are disabled, because without Graphviz they let the whole check fail with an exception.
* Both `jepsen-test` and `jepsen-distributed-test` run the target after the resource history test. Each step gets `timeout-minutes: 4`. The limit of 15 minutes per job stays, because the longest run took 9 minutes and the test adds less than 2.
* `docs/consistency.md` gets a section that states the guarantee for transactions and names the three kinds of reads. The section on the linearizability of a single resource, which was still a TODO, describes what the existing tests check.
* `docs/api/interaction/batch.md` gets a section with the rules of [Reads of a Batch](#reads-of-a-batch), and its introduction limits the interleaving to the writes. The section has no version badge, because the behaviour isn't new.
* `.github/scripts/batch.sh` tests a mixed batch: a read, a search and a history read after an update in the same batch return the state before it. The bundle deliberately goes against the advice of FHIR R6, because the third rule can't be tested otherwise. The Jepsen test sends only batches without writes.

## Drawbacks

* Two checkers have to be understood, Elle and the one of the versions. Neither is sufficient on its own.
* With `:transaction-order`, Elle relies on Blaze for the order. This is the same trade-off as in the earlier design. Rules 1 to 4 reduce the risk that a wrong `t` hides an error.
* The writes don't depend on reads. So the test can't find anomalies like lost updates by clients or write skew.
* Elle accepts any order that explains the results, not only that of `t`. In the simulation, one of 119 histories with a lost change was rejected only by a replay in the order of `t`.
* The promise for batches binds the implementation. If Blaze ever processes the entries of a batch in parallel or on several nodes, it has to pass the `t` along. This is cheap, because every database value can be opened by its `t`.
* Each Jepsen job takes more than a minute longer.

## Alternatives

1. **Elle with `:transaction-order` and a check of the versions (chosen).** Elle is an established checker, independent of our own code. It names the anomaly it finds and shows the cycle.
2. **Extending our version order checker to several patients.** It would replay the writes in the order of `t` and search the earliest state that matches each read. That is a small change without a second checker, and in the simulation, it rejected every history that the chosen approach rejected, and one more. However, it would again be only our own code that judges Blaze. It's a good fallback if Elle causes trouble, and useful in the unit tests, where the two can be compared.
3. **Elle without `:transaction-order`.** It would be independent of the `t`, but misses most errors.
4. **Elle with lists (`elle.list-append`).** Elle can derive the order from the lists read, without any `t`. But Blaze has no append. A client would have to read the list, extend it and write it back with `If-Match`, which mostly fails under high contention.
5. **Knossos** with a model of several registers. Its search grows factorially with overlapping writes, which is why it was replaced.

Further decisions:

* **Several kinds of reads instead of one.** They take different paths through Blaze: the bundles read each patient by its ID, the search uses a query. A transaction bundle and a batch bundle open their database value in different places. The search on several pages is the only one that opens it again by its `t`, for each further page.
* **Promise a single state for the reads of a batch**, instead of leaving it to the implementation. Reading on one state costs Blaze practically nothing and is an advantage for clients.
* **The state before the first entry, also for mixed batches.** If a read saw the writes in front of it, the reads of a batch would see different states, and the entries would depend on each other. Reading the state after all writes, as in a transaction, would delay the reads until the writes are done, and it would be unclear what they see if a write fails. Limiting the promise to batches without writes would leave open what happens otherwise.
* **The existing tests keep the version order checker.** Elle together with the check of the versions could replace it in the two register tests, but not in the resource history test, because Elle has no notion of a reset. So the version order checker would have to stay anyway, and nearly all of its code with it.
* **The same 5 patients during the whole test.** Elle usually switches to new keys, because it has to infer the version order. With the order given, that isn't necessary, and few patients keep the contention high.

## Prior Art

* Jepsen tests many databases with `elle.rw-register` or `elle.list-append`. `:transaction-order` was added for databases that expose their own order, which is the case here.
* The FHIR specification requires that a transaction succeeds or fails as a whole and that its `GET` entries are processed after the writes. It doesn't say whether the reads of a batch or a transaction see the same state.

## Future Work

* Batches with writes as part of the Jepsen test, to check the rules of [Reads of a Batch](#reads-of-a-batch) under load. Each write of a batch is a transaction with a `t` of its own, while all its reads belong to the state before them. So a batch has to be split into several concurrent operations for Elle.
* Transaction bundles with `PUT` and `GET` entries. The reads then have to see exactly the state at the `t` of the transaction.
* Writes that depend on reads, using `If-Match`, to test for lost updates and write skew.
* Deletes and creates as part of the transactions.

## Verification

* The unit tests contain at least one valid and one invalid history for each of the four rules, for a torn read, a stale read and a partly visible write, and one with a failed request.
* A test runs both checks on simulated histories with fixed seeds, with and without injected errors, and compares them with a replay in the order of `t`. Histories of a correct server must be accepted.

  A prototype with Elle 0.2.8, the version Jepsen 0.3.16 depends on, already did this. Each row has 150 histories with 60 operations by 8 threads on 4 patients, where each operation has the error with a probability of 10 %. Not every injected error is visible in the results, so the replay is the reference:

  | Injected error                   | Elle without order | Elle with order | Versions | Both checks | Replay |
  |----------------------------------|--------------------|-----------------|----------|-------------|--------|
  | none                             | 0                  | 0               | 0        | 0           | 0      |
  | stale read                       | 35                 | 129             | 0        | 129         | 129    |
  | torn read                        | 45                 | 142             | 0        | 142         | 142    |
  | write visible in two steps       | 10                 | 111             | 0        | 111         | 111    |
  | change of one patient lost       | 6                  | 118             | 0        | 118         | 119    |
  | wrong version returned by a read | 0                  | 0               | 144      | 144         | 144    |
  | value read that nobody wrote     | 0                  | 0               | 144      | 144         | 144    |

  In 45 further histories on 5 patients, the `t` of two successive writes to different patients were swapped. Elle accepted all of them, and rule 4 rejected all of them.
* Elle checks a history of 100,000 operations by 32 threads in about 10 seconds. The prototype took 8 seconds on 4 cores.
* A build of Blaze that is changed to open a database value for each `GET` entry of a transaction or batch must fail the test. The same applies to a build that answers further pages of a search on the current state. This is a manual check that isn't committed.
* Both jobs pass 10 times in a row, with at least 8 operations in flight on average on the standalone setup.

  They did so in CI, without a single failed request. So the distributed setup needs no limit of the rate. The ranges cover the 10 runs of each setup:

  | Setup       | Operations per run | In flight on average |
  |-------------|--------------------|----------------------|
  | standalone  | 128,755 to 217,594 | 9.9 to 28            |
  | distributed | 8,724 to 21,845    | 28 to 30             |
