# Checking Jepsen Histories by Version Order

- Start Date: 2026-12-22
- Status: Accepted
- Issues: #4124

## Summary

The Jepsen tests check that concurrent reads and writes of a patient are linearizable. Today the Knossos checker searches for an order of the operations that explains the results, which sometimes exhausts the memory and fails the build. Blaze already returns that order: every write gets a version, every read returns the version it saw, and deleting a history returns the logical time of its last change. A small checker verifies that this order fits real time and explains all results. It needs no search, so all threads can work on one patient at full speed. The nightly build and changes to the database run the tests on a runner with 8 cores, and every Jepsen job gets a time limit.

## Motivation

There are three Jepsen tests. The register test reads and writes one patient. The resource history test adds versions to one patient, reads its history and resets it by deleting the old versions. The independent register test works on 8 patients at a time with a tiny resource handle cache, to test the cache while it evicts entries.

They have the following problems:

* **The resource history test is flaky.** It failed in 2 of 114 runs between 2026-12-14 and 2026-12-20. Both times Knossos ran out of memory, once after 23 minutes and once after 2 h 45 min, although no operation had failed and the checker hadn't found an error. If writes overlap, Knossos has to consider their possible orders, whose number grows factorially. One short stall of the server is enough to pile up the writes of all 16 threads. In one of the failed runs, 11 writes were pending at once and Knossos held 9.8 million states.
* **The tests on one patient are hardly concurrent.** The request rate is kept low, so that Knossos can cope. In a CI run of 2026-12-20, on average 0.4 operations were in flight in the register test and 0.06 in the resource history test, both with 16 threads. The independent register test reached 17 on the same type of runner, so the runner isn't the limit.
* **A failed request counts as a write that didn't happen.** After a timeout, the write may still have been applied. A read returning it would then be reported as an error of Blaze.
* **The resets are never tested on the distributed setup.** Deleting the history is disabled there, so every reset is answered with 405. The test ignores that and passes.
* **No job has a time limit.** GitHub stops a job only after 6 hours.

### Goals

* Show that the transactions on one patient are linearizable, with all threads reading and writing that patient concurrently.
* No failure without an error in Blaze or its environment. The check takes seconds, no matter how many operations overlap.
* Find every violation of linearizability that Knossos would find.
* At least 8 operations in flight on average in the register test and the resource history test on the standalone setup.
* A run with failed requests or without all kinds of operations fails.
* Use the 8 cores of a paid runner where they help most, with a hard limit on the cost of a run.

### Non-Goals

* No transactions over several resources. Each write still changes one patient. See Future Work.
* No faults like killed nodes or network partitions.
* No change of any production code. The `ETag` header of the delete history interaction, which the tests need, is part of the design [Conditional Reads of Histories](2026-12-22-conditional-history-reads-design.md).

## Design

### Versions as Order

The version of a resource is the logical time `t` of the transaction that wrote it. All transactions of Blaze are totally ordered by `t`, also over several nodes. So the results of the operations contain the order that Knossos searches for:

* **Update:** the version is `meta.versionId` of the returned patient.
* **Transaction bundle:** the version is taken from the `etag` of the response entry.
* **Read:** the version is `meta.versionId` of the returned patient, or 0 if the patient doesn't exist yet.
* **History read:** each returned patient has its version in `meta.versionId`. The `ETag` of the history isn't needed, because the versions are enough to find the position of the read, as described below.
* **Reset:** the `t` of the last change of the history is taken from the first part of the `ETag` header, as described in [Conditional Reads of Histories](2026-12-22-conditional-history-reads-design.md). The second part, the ID of the paging key, is ignored. For other clients the `ETag` is opaque, but the test may rely on its format. It's the `t` of the reset itself, if it deleted versions. Otherwise, it's the version of a write or the `t` of an earlier reset. If the patient doesn't exist yet, there is no `ETag` and the version is 0.

The clients put the versions into the operations they return, next to the values.

Every write of a run has to write a different value. The value then identifies the write. Also, Blaze doesn't create a new version if an update doesn't change the resource, so two writes of the same value could share a version. The register test therefore writes ascending integers instead of random ones below 100. Even values are still written by an update and odd ones by a transaction bundle.

### Rules of the Checker

An operation *precedes* another one if it completed before the other one was invoked. The *state* of the patient is the list of its versions with their values, together with its last change. A write adds a version to the state, and a reset that deletes versions removes all but the newest one. Both make their `t` the last change. Replaying them in the order of `t` gives the state after each of them. A `t` returned by a reset that is neither 0 nor the version of a write belongs to a reset that deleted versions.

The checker goes through the history once and gives every operation a position in the order of `t`:

1. The position of a write is its version. The versions of all writes are distinct, and each is greater than the positions of all preceding operations.
2. The position of a read or reset is the earliest one at which the state matches its result and which isn't less than the position of any preceding operation. A history read has to return the whole state, and a read of the register its newest version. For a reset, the last change has to be the returned `t`, and the state has to consist of a single version, or of none if the returned `t` is 0.
3. If one or more resets return the same `t`, which is neither 0 nor the version of a write, one of them deleted the versions. So for at least one of them, the positions of all preceding operations have to be less than that `t`.
4. If a reset returns a `t` that is neither 0 nor the version of a write, the state before that `t` has at least two versions. Otherwise, there was nothing to delete, and the reset had to return the last change instead.

The history is valid if every operation has such a position and the last two rules hold. The operations ordered by position, with the write or the deleting reset first, are then a linearization. Taking the earliest position is always the best choice, because it leaves the most room for the operations after it. So no search is needed.

For example, a patient has the versions 5 and 7, and a reset with the `t` 8 deletes version 5. A history read that returns the versions 7 and 5 has position 7, and one that returns only version 7 has position 8. If the first of these reads was invoked after the reset completed, its position would have to be at least 8, where the state no longer matches. So the history is invalid.

The checker is a Jepsen checker in a namespace of its own and is used by all three tests. The independent register test wraps it in `independent/checker` and otherwise stays as it is, because it needs many patients to make the cache evict entries. Knossos is only used to test the checker.

### Failed Requests

The tests inject no faults, so every request has to succeed. A run with a failed request gets the result `:valid? :unknown`, which fails the run, and the result lists the errors. The same applies if one of the kinds of operations of the test is missing from the history. So the checker never has to guess whether a failed write was applied, and a disabled interaction, like the resets on the distributed setup, can't go unnoticed. The job of the distributed setup enables deleting the history.

* A failed write or reset completes as `:info`, which is Jepsen's type for an unknown outcome, and a failed read as `:fail`.
* A 404 of a read is not a failure, but the state before the first write.
* Every request has a timeout of 10 seconds, which includes receiving the whole response. The timeout of the Java HTTP client alone isn't enough, because it ends with the headers of the response before Java 26. Without a timeout, a single lost response would block a thread and with it the whole test. The longest request in the four CI logs examined took 1 second.
* The register test sends invalid writes on purpose, to have failing transactions in between. The checks of the order and of the failed requests ignore them. A separate check gives the result `:unknown` if there was none or if Blaze didn't reject one of them as a conflict.

The result also contains the number of operations of each kind and the average number of operations in flight. The latter doesn't decide about success, because it depends on the runner.

### Workload

* The register test and the resource history test use one patient and 32 threads. All threads read and write.
* The delay between requests is lowered until at least 8 operations are in flight on average on the free runner. The distributed setup gets the highest rate it sustains without failing requests.
* The resource history test resets the history at random: each operation is a reset with a probability of 1 in 60. After 240 reads and writes without a reset, one follows in any case, so that the history reads stay small. About one in seven of them still spans more than one page of 50 versions. A reset no longer waits for the running operations. So on the standalone setup, resets overlap with reads, writes and each other, and some find no versions to delete. At the lower request rate of the distributed setup, resets rarely overlap with each other.
* The resource history test no longer warms up the server. The warm-up was added to avoid overlapping writes, which are wanted now.
* Jepsen no longer logs each operation, because of the high request rate. The history is still written to the store directory.
* A test still takes 60 seconds.

### CI

`jepsen-test`, which runs all three tests on the standalone setup, chooses its runner by the change:

| Event                                                                                    | Runner                            |
|------------------------------------------------------------------------------------------|-----------------------------------|
| nightly build                                                                            | `ubicloud-standard-8-ubuntu-2404` |
| pull request or merge group changing `modules/db`, `modules/rocksdb` or `modules/jepsen` | `ubicloud-standard-8-ubuntu-2404` |
| everything else                                                                          | `ubuntu-24.04`                    |

A small job in front of it uses git to determine the files changed since the base of the pull request or merge group. If it can't determine the changed files, it chooses the free runner. `modules/jepsen` is included, so that a change of the tests runs on the 8 cores before it's merged and not first in the nightly build.

`jepsen-distributed-test` stays on `ubuntu-24.04`.

If a test fails, both jobs upload the store directory with the history as an artifact. It's packed into an archive, because the names of its directories contain colons, which aren't allowed in artifacts.

Each test gets `timeout-minutes: 4`. A test running into this limit counts as failed, so its history is uploaded. A job running into its own limit is cancelled instead, without an upload. Both jobs get `timeout-minutes: 15`. The longest of 8 recent runs of `jepsen-test` took 9 minutes, including the setup. `pre-push-image` already treats a cancelled job as failed, so a job that runs into the limit blocks the merge.

`ubicloud-standard-8` costs $0.005 per minute. A run of 6 to 9 minutes costs 3 to 5 cents, and the limit caps it at about 8 cents.

## Drawbacks

* We maintain a checker of our own instead of using an established one. An error in it could hide an error of Blaze. The comparison with Knossos described under Verification reduces that risk.
* The checker trusts the versions. It's stricter than linearizability: it also rejects histories for which another order than that of the versions exists. This is intended, because such a version order would be an error of Blaze as well.
* A single failed request fails the run, even if Blaze handled the rest correctly. Without injected faults, a failed request is worth looking at anyway.
* A run with a failed request isn't checked for its order. It fails, but the result doesn't tell whether there is a violation as well.
* A reset without an `ETag` counts as one of a patient that doesn't exist yet. If Blaze left out the `ETag` by mistake, the checker would only notice it after the first write or a read of its result completed.
* The tests don't cover every interaction. Resets run together with history reads, but not with reads of the patient itself. Deletes, conditional writes, reads of a single version, searches and the histories of a type or the whole system aren't tested at all.
* The nightly build tests on another runner than most pull requests. So it can find errors that don't show up when running a pull request again.

## Alternatives

1. **Check by version order (chosen).** One patient, no limit on the overlap and a check that takes about a second.
2. **Several patients with 4 threads each**, as proposed in [#4973](https://github.com/samply/blaze/pull/4973). It bounds the search of Knossos, but it also reduces the concurrency per patient, which is what the test is about.
3. **Knossos with few writers and many readers on one patient.** A small change, but in a simulation with all threads always busy, 4 writers and 28 readers exhausted a 3 GB heap after 500 operations.
4. **Knossos on a larger runner.** Each additional overlapping write multiplies the cost by more than 10, so more memory buys at most one or two more threads. More concurrency makes the failures more likely.
5. **Elle**, the checker for transactions that comes with Jepsen. It finds dependency cycles in histories of appends and reads and scales well. However, it has to infer the order that Blaze already returns, and it has no notion of a reset.

Further decisions:

* **The tests run on every pull request**, not only on changes of the database. Transactions also depend on other modules, like `interaction` and `db-tx-log`, and the free runner costs nothing.
* **The checker uses the `ETag` returned by deleting the history.** Without it, the checker would have to infer from the reads when a reset happened. In simulations with 5 threads and injected errors, such rules missed 28 of 928 histories that Knossos rejected. With the version of the reset, the checker found all of them, and its rules are simpler.
* **A failed request fails the run**, instead of treating it as a write that may have happened. That case needs additional rules, and the version of a failed reset would be unknown again.

## Open Questions

Left to the implementation:

* The delays between requests, which have to be measured on both runners.

## Future Work

* Transactions writing several patients at once, checked for atomicity. The same version on all patients of a transaction makes this possible with the same approach.
* More threads per patient in the independent register test.

## Verification

* The unit tests of the checker contain at least one valid and one invalid history for each rule, a history with a failed request and one without an operation of one kind.
* A test compares the checker with Knossos on small simulated histories with fixed seeds, with and without injected errors. The checker must accept every history of a correct server. It must reject every history that Knossos rejects.

  A prototype already did this. With resets, it accepted all 400 histories of a correct server. Of 2,000 histories with five kinds of injected errors, it rejected all 961 that Knossos rejected and another 56 due to the stricter version order. Without resets, it rejected all 895 of 1,500 histories with stale reads that Knossos rejected and another 172.
* A history of 60,000 operations by 32 threads is checked in a few seconds. The prototype took less than a second.
* A build of Blaze that is changed to return a stale version now and then must fail the register test. This is a manual check that isn't committed.
* `jepsen-test` passes 10 times in a row on each of the two runners, with at least 8 operations in flight on average in the register test and the resource history test.
