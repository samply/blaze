# Documenting and Testing How to Prevent Write Skew

- Start Date: 2026-12-30
- Status: Accepted
- Issues: #5028

## Summary

The documentation explains how a client can keep an invariant that depends on what it has read before, using the example of doctors on call: at least one doctor has to be on call at any time, while doctors can go off call concurrently. It shows two ways to model this in FHIR, each as the only source of the information: one Group with all doctors on call, which is recommended, or one PractitionerRole per doctor. Both work with the preconditions Blaze already has. A new Jepsen test `on-call` runs both ways on the standalone and the distributed setup. It checks that somebody is on call in every database state and that Blaze accepted each write only if its preconditions were met. A new load test shows how many of these compare-and-set (CAS) changes per second each way is able to handle.

## Motivation

A FHIR transaction can't first read something and then decide, based on the result, what to write. The FHIR specification defines that the `GET` entries of a transaction bundle are [processed after its writes](https://hl7.org/fhir/R4/http.html#trules). Only the conditions the specification defines, like `ifMatch` and `ifNoneExist`, make a write depend on the state of the database. This is a property of the FHIR API and not of Blaze, whose transactions are strictly serializable. So a client that has to check something first sends a read and a write as separate requests. Other transactions can complete in between. If two doctors go off call at the same time, both can see two doctors on call, and afterwards nobody is. This anomaly is called write skew.

Blaze has all that is needed to prevent it, but the documentation doesn't say how. The section about [managing resource contention](../docs/api/interaction/update.md#managing-resource-contention) covers only updates of a single resource. It isn't obvious what an `If-Match` should refer to if the condition is the result of a search.

The Jepsen tests don't cover this either. In all of them, the writes don't depend on reads and have no preconditions. The design of the [test over several patients](2026-12-30-jepsen-multi-patient-transactions-design.md) names it as future work.

### Goals

* Show in `docs/consistency.md`, by example, what write skew is and two ways to prevent it.
* Say which way fits which kind of condition, and which mistakes make a solution ineffective.
* Show with Jepsen that both ways keep the invariant under concurrent requests, on the standalone and the distributed setup.
* Find every write that Blaze accepts although one of its preconditions isn't met, even if the invariant still holds.
* No failure of the Jepsen test without an error in Blaze or its environment.
* Show with a load test up to which rate of changes each way works, and publish the results next to those of the other load tests.

### Non-Goals

* No extension of the FHIR API for reading and deciding inside of a transaction, like a precondition on the result of a search. The example doesn't need it. See [Reading and Deciding Inside of a Transaction](#reading-and-deciding-inside-of-a-transaction).
* No change of any production code.
* No check whether searches return the state they should. The test over several patients does that. A search returning an old state only leads to a conflict here.
* No faults like killed nodes or network partitions.
* No load test in the CI and none of the distributed setup. Like the other load tests, it's run manually on the systems under test.

## Usage

The new section "Preserving Invariants Across Requests" follows the one about strict serializability in `docs/consistency.md`. The [transaction](../docs/api/interaction/transaction.md) and [update](../docs/api/interaction/update.md) pages link to it.

**One Group for all doctors (recommended).** The Group contains the doctors on call as members. Alice's client reads the Group, checks that it has at least two members and updates it without Alice, with the version it has read in the `If-Match` header.

**One PractitionerRole per doctor.** The role is active while the doctor is on call. Alice's client searches with `PractitionerRole?active=true` and finds Alice and Bob. It sends a transaction with two entries, each with the version from the search in `request.ifMatch`:

| Entry                       | Content             | Purpose                             |
|-----------------------------|---------------------|-------------------------------------|
| `PUT PractitionerRole/alice` | `active` is `false` | takes Alice off call                |
| `PUT PractitionerRole/bob`   | unchanged           | ensures that Bob is still on call   |

In both cases, the second of two conflicting writes fails with a `412 Precondition Failed`, and the client starts again with the lookup.

## Design

### Why Both Ways Work

**Group.** The state the condition depends on is a single resource. An accepted update is based on the state right before it, so any condition on the members can be ensured. In return, all changes conflict with each other, even if the invariant would still hold.

**PractitionerRoles.** Alice's transaction is accepted only if Bob's role still has the version in which it was active. So Bob is on call in the state after the transaction. This holds for each transaction taking a doctor off call, so somebody is on call in every state. One other doctor is enough, regardless of how many are on call. A doctor going on call in the meantime does no harm.

The precondition is stricter than the invariant, because it requires a particular doctor to be on call and not just anybody. "Bob or Carol is on call" can't be expressed: all `ifMatch` conditions of a transaction have to be met, and the alternatives a single `ifMatch` allows are versions of the same resource. So the client has to choose one of the doctors found. If Bob leaves while Carol goes on call, Alice's transaction fails, although she could leave. The same happens if anything else in Bob's role changes. Such a conflict is safe, and it's resolved by starting again, because the new search finds Carol. The documentation mentions it. The test accepts it as well, because Bob's role has a newer version then (rule 5 under [Checks](#checks)).

This relies on Blaze checking `ifMatch` on an entry with unchanged content. On the node that receives the request, such an entry becomes a `keep` command instead of a `put` if the node already has the version given. Both commands check the version when the transaction is indexed, on the database state right before it. So both paths have to be right, and the test exercises both.

It doesn't work for an upper limit, like at most three doctors on call. Two clients can each put a different doctor on call, and neither transaction contains the role changed by the other one.

### Reading and Deciding Inside of a Transaction

Blaze has what it takes internally. When it applies a transaction, it has access to the complete database state right before that transaction. It already evaluates searches on that state, for conditional creates and conditional deletes. So it could also evaluate a condition like "at least two roles are active" and reject the transaction otherwise. Datomic works like this: its transaction functions read the state right before the transaction, decide on the changes and can abort the transaction.

But the FHIR API has no way to express such a condition. Blaze would have to define an extension of its own that isn't part of the standard. Clients using it would depend on Blaze, and a server that ignores the extension would execute the writes without checking the condition. Because the example works with the preconditions of the standard, this design doesn't add one.

### Rules for the Documentation

* The text says that the separation of the read and the write comes from the FHIR API, so that it doesn't read like a limitation of Blaze.
* The two ways are alternatives. Each is shown as the only source of who is on call. The text says not to combine them, because that would store the same information twice.
* The Group comes first and is recommended if the reader can choose. PractitionerRoles are the alternative if the information already exists as separate resources, or if a single Group would lead to too many conflicts.
* A table compares them, so that readers can choose: what a write consists of, what it conflicts with, and whether lower and upper limits can be ensured.
* These mistakes are named, because each of them looks right and is accepted by Blaze:
  * `ifMatch` only on the role being changed
  * the other role without `ifMatch`, which puts a doctor back on call
  * `If-Match` as header of the transaction request, which has no effect
  * an update of the Group without `If-Match`, which also puts a doctor back on call
* The example takes a doctor off call with an update, not with a delete, because Blaze ignores `If-Match` on deletes.
* The section names the Jepsen test and what it checks. That sentence is added together with the test, not before.

### Workload

* One run tests both ways at once, with separate resources. So a single run per setup is enough.
* There are 3 doctors. The first operation creates all resources in one transaction, with all doctors on call. The others start after it completed. The IDs have a random prefix per run, and the search is limited to the roles of the run by an identifier.
* 32 threads take doctors on and off call, half of each, evenly split between the two ways. The doctor is selected at random.
* An operation consists of the lookup and, if the client may write, one write. After a conflict, it isn't repeated. A later operation takes its place.
* Taking a doctor off call is refused by the client if the doctor isn't on call or is the only one. Going on call is refused if the doctor is already on call. So every accepted write changes the content and creates a new version.
* With PractitionerRoles, going on call reads the role of the doctor and updates it with `If-Match`. The other doctor of the transaction is selected at random from the doctors found.
* The test takes 60 seconds. As in the test over several patients, a new operation may start every 0.2 ms on average, so nearly all threads are waiting for a response. The timeout of 10 seconds applies to an operation as a whole. Both setups use the same rate.

On the distributed setup, the ingress distributes the requests over both nodes in turn. So the lookup and the write of an operation often go to different nodes, and conflicting writes are received by different nodes.

### Operations

Each completion contains the outcome, the versions expected by the write and, if it was accepted, its `t` and the resources changed with their new content:

```clojure
{:f :leave-role  :value 0 :outcome :applied  :expected {0 17, 2 12} :version 23 :changes {0 false}}
{:f :leave-role  :value 2 :outcome :conflict :expected {2 12, 0 17}}
{:f :join-role   :value 0 :outcome :applied  :expected {0 23} :version 31 :changes {0 true}}
{:f :leave-group :value 1 :outcome :applied  :expected {:group 40} :version 42 :changes {:group #{0 2}}}
{:f :join-group  :value 0 :outcome :refused}
```

* A `412` is an expected result, not a failed request. So the completion has the type `:ok` with the outcome `:conflict`.
* Every other error and a timeout count as failed request. As in the other tests, that makes the result `:unknown`, because it isn't known whether the write was applied.
* The `t` comes from the `versionId` of the resource returned by an update or from the `etag` of the response entry of the role changed.

### Checks

The result combines three checkers. All have to be valid.

**1. Operations.** The existing `checker/operations` with the first operation and the four kinds of changes.

**2. Outcomes.** Each kind of change has to have at least one accepted write and at least one conflict. Without conflicts, the test would prove nothing.

**3. Preconditions and invariant.** A new checker replays the accepted writes of both ways in the order of their `t` and verifies:

1. The `t` of all accepted writes are distinct.
2. For each accepted write, the versions expected are the current ones in the state right before it.
3. At least one doctor is on call in the state after it, in each of the two ways.
4. The `t` of an accepted write is greater than all versions returned by operations that completed before it was invoked.
5. For each conflict, at least one of the resources expected got a newer version by a write that was invoked before the conflict was returned. So Blaze doesn't reject writes without a reason.

Rule 3 is the promise of the documentation. Rule 2 is stricter and finds errors even if the invariant happens to hold. It's necessary for the Group: without `If-Match`, each client still writes a Group with at least one member, so rule 3 is never violated, although changes get lost.

### Load Test

The load test `on-call.js` is a k6 script in `docs/performance/load-testing`, next to the existing ones. It measures how many CAS changes per second are possible, not how well a realistic duty roster works.

* Changes arrive at random times, regardless of how fast Blaze answers. The transaction load test uses a fixed number of clients that send without a pause instead. That doesn't fit here, because the clients slow down together with Blaze, which hides an overload.
* k6 has no executor for random arrivals. It starts changes at regular intervals (`constant-arrival-rate`), so each one waits for a random time of up to one second first.
* The rates are 20, 50, 100, 200, 500 and 1,000 changes per second. They can be changed by an environment variable.
* A change toggles one of 50 doctors selected at random, half of whom are on call at the beginning. It consists of the lookup and the write, and starts again immediately after a conflict. It stays at about half of them, so the rule that one has to stay on call would practically never prevent a change. The script doesn't check it, and the test measures the conflicts only.
* The PractitionerRoles benefit disproportionately from 50 doctors, because they conflict only if two changes concern the same doctor. Real teams on call are usually smaller. For the Group, the number of doctors makes no difference, because all changes concern the same resource. The documentation says so.
* Each rate is measured with the Group and with PractitionerRoles.
* Each combination of way and rate is measured on its own for 30 seconds, after a restart of Blaze with an empty database. So no measurement is affected by a previous one, like by the remains of an overload.
* A warm-up of 20 seconds precedes each measurement. It changes other doctors with 8 clients that send without a pause and don't get into conflict with each other. Warming up at the measured rate instead could start an overload that lasts into the measurement.
* At most 1,000 changes are in progress at the same time. Further ones are dropped, because k6 needs memory for each of them. This happens only on overload.
* The results per way and rate are the changes accepted per second, the write attempts per accepted change, the errors, and the median, q95 and q99 of the time from the arrival of a change until it's accepted, including all attempts.
* `make on-call SYSTEM=<system> VERSION=<version>` runs the test three times and writes the median to `data/on-call/<system>.csv`. A run takes about 13 minutes, so all three take about 40 minutes. `reset.sh` is reused as it is. `median.sh` is extended, because its results are identified by the way and the rate instead of one level.
* The systems are LEA79, A5N46 and the new A5N46-O1, which is A5N46 with the write-ahead logs of the transaction log and the resource store on an Optane SSD. It shows how much the rates depend on the latency of syncs.
* Each system keeps only the results of the newest version. The test is about the difference between the two ways, not about the development over several versions.
* `docs/performance/load-testing.md` gets a section with the method, charts and a table of the results per system and an explanation of the overload. `docs/consistency.md` stays without numbers and links to it.

### Integration

* The test is a namespace `blaze.jepsen.on-call` in `modules/jepsen`, with the checks in `blaze.jepsen.checker` and a target `on-call-test` in the `Makefile`.
* `jepsen-test` and `jepsen-distributed-test` run it after the test over several patients, with `timeout-minutes: 4` for the step. It adds less than 2 minutes to each job. If the limit of 15 minutes per job gets too tight, it's raised.
* A script `.github/scripts/on-call.sh` in the `integration-test` job tests each documented statement one after the other, without concurrency: the `412` in both ways, that nothing was changed then, the unchanged version of the other role, and the results of the mistakes named above.
* The implementation builds on the test over several patients and its documentation (#5024), which is merged.

## Drawbacks

* Both ways depend on every client following the rules. Blaze can't enforce the invariant.
* Under high contention, many writes end in a conflict. In the prototype, more than 80 % of the attempts to go off call that reached Blaze did on the standalone setup. That is a result of the workload with 3 doctors and 32 threads, not of normal use.
* The check is our own code, unlike Elle.
* Each Jepsen job takes more than a minute longer.
* The load test was run on LEA79, A5N46 and A5N46-O1 only. There are no results of LEA47.

## Alternatives

How to prevent write skew:

1. **Existing preconditions, documented with an example (chosen).** Needs no change of Blaze and uses only what the FHIR specification defines.
2. **A precondition on the result of a search,** for example that at least two roles match. It would cover upper limits with separate resources as well. But it would be a non-standard extension, and the example doesn't need it. See [Reading and Deciding Inside of a Transaction](#reading-and-deciding-inside-of-a-transaction).
3. **A precondition on the `t` of the search.** It would reject a write if anything in the database changed since the search. That is simple, but every unrelated write would cause a conflict, and it would be a non-standard extension, too.
4. **Conditional create.** `If-None-Exist` doesn't help, because it fails if several resources match, which is just the case in which a doctor may leave.
5. **A shared resource that each transaction changes in addition to the roles.** It works, but only if its content really changes, because Blaze creates no new version for identical content. In a trial with unchanged content, nobody was on call in 308 of 2,599 states. The Group achieves the same without additional resource, so the documentation doesn't mention it.

How to test it:

1. **Replay by `t` with our own checker (chosen).** The check is simple, reports the invariant in terms of the example and also verifies the reasons for conflicts.
2. **Elle.** It can find write skew as a cycle, if the lookup and the write are given as one transaction. But it needs a unique value for each write, while a role is only active or not, and it knows nothing about conflicts or the invariant.
3. **Extending the test over several patients** by preconditions. The workload would be more general, but not recognizable as the example of the documentation.

How to measure the load:

1. **A k6 script next to the existing load tests (chosen).** Uses the same tool, systems and scripts.
2. **The Java program of the first measurement.** It has truly random arrivals and no limit on waiting changes, but it would be a second tool to maintain.
3. **As part of the Jepsen test.** The CI machines are too small and vary too much for that, and the Jepsen test needs as many conflicts as possible with only 3 doctors.

Further decisions:

* **Recommend the Group.** It's a single version-aware update of one resource and can ensure any condition, including upper limits. With PractitionerRoles, the client has to choose a particular other doctor. Conflicts don't speak for the Group: in the prototype, 346 changes were accepted with it and 557 with PractitionerRoles under the same load. PractitionerRoles stay in the documentation, because they show how to ensure a condition across several resources, which is the actual write skew.
* **Both ways in one run** instead of two runs, because of the time limit of the jobs.
* **No control in the load test.** The measurements below also sent the requests of the PractitionerRoles without `ifMatch`, to see what the system is able to do without conflicts. The load test leaves that out, because it says nothing about the Group, which needs different requests, and makes the test half as long again.
* **3 doctors.** With 5 doctors, the prototype reached the critical state with a single doctor on call less often: 70 of 1,344 instead of 131 of 557 states with PractitionerRoles.

## Prior Art

* The example is from Martin Kleppmann, who uses it in his talk [Transactions: myths, surprises and opportunities](https://youtu.be/5ZjhNTM8XU8).
* In SQL databases without serializable isolation, the usual solution is `SELECT ... FOR UPDATE` on the rows the decision depends on. The unchanged role with `ifMatch` is the optimistic counterpart.
* In Datomic, a [transaction function](https://docs.datomic.com/transactions/transaction-functions.html) could count the doctors on call and abort the transaction.

## Future Work

* Support `If-Match` on deletes, or reject it instead of ignoring it.
* An example with an upper limit in the Jepsen test, using the Group.

## Verification

* The unit tests contain at least one valid and one invalid history for each of the five rules, one with a failed request and one without conflicts.
* A prototype in Python with the workload above and rules 1, 2, 3 and 5 ran against Blaze 1.14.1. Standalone took 12 seconds, distributed with two nodes, Kafka and Cassandra 20 seconds:

  | Setup       | Way               | Accepted | Conflicts | States with one doctor | Errors |
  |-------------|-------------------|----------|-----------|------------------------|--------|
  | standalone  | PractitionerRoles | 557      | 2,907     | 131                    | 0      |
  | standalone  | Group             | 346      | 2,816     | 120                    | 0      |
  | distributed | PractitionerRoles | 149      | 387       | 40                     | 0      |
  | distributed | Group             | 91       | 449       | 30                     | 0      |

* The prototype finds clients that leave out a precondition. Each run took 8 seconds on the standalone and 10 seconds on the distributed setup:

  | Setup       | Missing precondition      | Accepted | Nobody on call (rule 3) | Outdated version (rule 2) |
  |-------------|---------------------------|----------|-------------------------|---------------------------|
  | standalone  | other role left out       | 1,011    | 119                     | 272                       |
  | standalone  | Group without `If-Match`  | 3,049    | 0                       | 3,004                     |
  | distributed | other role left out       | 140      | 20                      | 35                        |
  | distributed | Group without `If-Match`  | 419      | 0                       | 405                       |

* A second script measured the contention against Blaze 1.14.1. Changes arrive at random times (Poisson process), regardless of how fast Blaze answers. Each change toggles one of 50 doctors selected at random. It consists of the lookup and the write, and starts again immediately after a conflict. The control sends the same requests as with PractitionerRoles, but without `ifMatch`. So it shows what the machine is able to do without conflicts.

  Write attempts per accepted change. "Overload" means that changes arrive faster than they are accepted, with the number accepted per second:

  | Setup       | Changes per second | Group                     | PractitionerRoles           | Control, accepted per second |
  |-------------|--------------------|---------------------------|-----------------------------|------------------------------|
  | standalone  | 20                 | 1.1                       | 1.0                         |                              |
  | standalone  | 50                 | 1.3                       | 1.0                         |                              |
  | standalone  | 100                | 1.6                       | 1.0                         |                              |
  | standalone  | 200                | overload, 16 to 19        | 1.0                         |                              |
  | standalone  | 500                | overload, 4 to 5          | 1.2, or overload, 249 to 281 | 498                         |
  | standalone  | 1,000              | overload, 2               | overload, 37 to 56          | overload, 639                |
  | distributed | 10                 | 1.1                       |                             |                              |
  | distributed | 20                 | 1.4 to 1.5, or overload, 9 to 12 | 1.0                  |                              |
  | distributed | 50                 | overload, 6 to 9          | 1.0                         |                              |
  | distributed | 100                | overload, 5               | 1.1 to 1.2                  | 96                           |
  | distributed | 200                | overload, 3               | overload, 67 to 119         | 194 to 197                   |

  * The Group needs few attempts up to a limit. Beyond it, waiting changes conflict with each other, so that the number accepted collapses instead of staying at the limit. In these runs, the limit was between 100 and 150 changes per second on the standalone setup and at about 20 on the distributed one. There, a run right after the start was overloaded and later ones weren't.
  * PractitionerRoles need hardly more than one attempt up to 400 changes per second on the standalone and 100 on the distributed setup. They are overloaded earlier than the control, too.
  * On the standalone setup, 1,000 changes per second are more than the machine is able to do even without conflicts. On the distributed setup, 500 changes per second with PractitionerRoles already led to connection errors, so higher rates weren't measured.

  Each run took 6 to 15 seconds. Blaze, Kafka, Cassandra and the clients shared 4 cores, so the values show the order of magnitude only. They aren't published. The results of the [load test](#load-test) on the systems under test are. The Jepsen test doesn't check them, because they say nothing about correctness.
* The load test ran on LEA79, A5N46 and A5N46-O1 against development builds of Blaze 1.15.0 with the same code. Changes accepted per second as median of three runs, with the write attempts per accepted change in parentheses. "Overload" means that fewer changes are accepted than arrive:

  | Changes per second | LEA79, Group | LEA79, Roles | A5N46, Group | A5N46, Roles  | A5N46-O1, Group | A5N46-O1, Roles |
  |--------------------|--------------|--------------|--------------|---------------|-----------------|-----------------|
  | 20                 | 20 (1.0)     | 20 (1.0)     | 20 (1.5)     | 20 (1.0)      | 20 (1.0)        | 20 (1.0)        |
  | 50                 | 49 (1.1)     | 49 (1.0)     | overload, 25 | 49 (1.0)      | 49 (1.1)        | 49 (1.0)        |
  | 100                | 98 (1.1)     | 98 (1.0)     | overload, 13 | 98 (1.1)      | 98 (1.2)        | 98 (1.0)        |
  | 200                | 197 (1.2)    | 197 (1.0)    | overload, 8  | 196 (1.2)     | 196 (1.4)       | 197 (1.0)       |
  | 500                | 492 (2.5)    | 492 (1.0)    | overload, 6  | 491 (2.0)     | overload, 30    | 492 (1.0)       |
  | 1,000              | overload, 37 | 983 (1.0)    | overload, 6  | overload, 325 | overload, 23    | 983 (1.0)       |

  No change ended with an error. About 2 % of the changes are missing even without an overload, because they hadn't started when the measurement ended, due to the random delay at the start. It shows the same behaviour as the second script. The Group handles 500 changes per second on LEA79, 200 on A5N46-O1 and 20 on A5N46. A5N46 and A5N46-O1 differ only in the disk of the two write-ahead logs, so the limit depends mainly on the latency of syncs. The times are in [the documentation](../docs/performance/load-testing.md#doctors-on-call).
* The duration of the warm-up was measured with the k6 script against Blaze 1.14.1 on the standalone setup of the machine of the second script, after a restart with an empty database. With PractitionerRoles and 300 changes per second, 99 were accepted per second after 1 second of warm-up, but 288 after both 10 and 20 seconds. At a load without overload, the Group needed 1.6 attempts after 1 second and 1.4 to 1.5 after 10 and 20 seconds. So 10 seconds are enough there. The load test uses twice as much, because other systems can take longer. The throughput of the warm-up itself still grew slightly after that.
* A build of Blaze that doesn't check `ifMatch` on entries with unchanged content must fail the test. This is a manual check that isn't committed.
* Both jobs pass 10 times in a row.
