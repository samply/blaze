# Consistency Guaranties

The FHIR specification is not overly clear whether a FHIR server should ensure the ACID (atomicity, consistency, isolation, durability) properties. For Blaze we like to provide a consistency model suitable for handling medical data. We test our claims using the [Jepsen][1] framework. 

# Linearizability on a Single Resource

Reads and writes of a single resource are [linearizable][2]. That means:

* Each of them behaves as if it took effect at a single point in time between its request and its response. So all of them have one order, which is the order of the resource's versions.
* A read returns the version of the last write before it in this order. Once a write completed, every read that starts afterwards returns the version written or a newer one, on whichever node.
* Reads don't go back in time. Once a read returned a version, no read that starts after it completed returns an older one.

The guarantee applies to individual requests as well as to transactions:

* a [read](api/interaction/read.md) returns the current version of the resource
* an [instance history](api/interaction/history-instance.md) returns all versions up to the current one, except deleted ones, also if it spans several pages
* an [update](api/interaction/update.md) writes the resource, either as individual request or as part of a [transaction](api/interaction/transaction.md) bundle

The Jepsen tests `register` and `resource-history` check this on the standalone and the distributed setup. They write a single patient, with individual requests and with transactions, and concurrently read its current version or its history. The history test also [deletes the old versions](api/interaction/delete-history.md) from time to time. The Jepsen test `independent-register` does the same as `register` with many patients at once on the standalone setup.

# Strict Serializability of Transactions

Transactions that write several resources and requests that read several resources are [strictly serializable][3]. That means:

* All of them behave as if they were executed one after the other. A read sees either all changes of a transaction or none.
* This order fits real time. A read sees all changes of every transaction that completed before the read started, on whichever node.

The guarantee applies to requests that read all resources from a single database state:

* a [transaction](api/interaction/transaction.md) bundle with `GET` entries
* a [batch](api/interaction/batch.md#reads) bundle with `GET` entries
* a [search](api/interaction/search-type.md), including all of its pages

Several individual requests don't share a database state, because transactions can complete between them.

The Jepsen test `multi-patient` checks this on the standalone and the distributed setup. It writes several patients per transaction and reads them concurrently with each of these requests.

# Preserving Invariants Across Requests

Transactions are [strictly serializable](#strict-serializability-of-transactions). However, a FHIR transaction can't first read something and then decide, based on the result, what to write. The FHIR specification defines that the `GET` entries of a transaction are [processed after its writes][5]. So a client that has to check something first sends two requests: a read or search and then a write. Other transactions can complete between the two. If two clients check the same condition at the same time, each write can be valid on its own, while both together break the condition. This is called write skew.

A well-known example, used by Martin Kleppmann in his talk [Transactions: myths, surprises and opportunities][4], is a hospital where at least one doctor has to be on call at any time. Alice and Bob are both on call, and both want to go off call at the same time:

1. Alice's client looks up the doctors on call and finds two, so she may leave.
2. Bob's client does the same and also finds two.
3. Alice's client takes her off call.
4. Bob's client takes him off call. Now nobody is on call.

There are two ways to model this in FHIR so that the second write fails. A single Group with all doctors on call is the simpler one and can ensure any condition, so prefer it if you can choose. One PractitionerRole per doctor fits if this information already exists as separate resources, or if a single Group would lead to too many conflicts. Use only one of the two ways. Keeping the doctors on call in both places would store the same information twice.

|                              | One Group for all doctors           | One PractitionerRole per doctor                 |
|------------------------------|-------------------------------------|-------------------------------------------------|
| A doctor is on call if       | the doctor is a member of the Group | the role is active                              |
| Write                        | update of the Group with `If-Match` | transaction with two roles, each with `ifMatch` |
| Conflicts with               | every other change of the Group     | changes of one of the two roles                 |
| At least *n* doctors on call | yes                                 | yes                                             |
| At most *n* doctors on call  | yes                                 | no                                              |

In both cases, a conflict results in a `412 Precondition Failed` and nothing is changed. The client then has to start again with the lookup. Every client that changes who is on call has to follow the same rules.

## One Group for All Doctors

A single Group contains all doctors on call as members. Alice's client reads the Group and checks that it has at least two members:

```
GET [base]/Group/on-call
```

Then it updates the Group without Alice, sending the version it has read in the `If-Match` header:

```
PUT [base]/Group/on-call
If-Match: W/"23"
```

```json
{
  "resourceType": "Group",
  "id": "on-call",
  "type": "practitioner",
  "actual": true,
  "member": [
    {
      "entity": {
        "reference": "Practitioner/bob"
      }
    }
  ]
}
```

All changes are made to the same resource, so this is the [version-aware update](api/interaction/update.md#managing-resource-contention) that also prevents lost updates. If Bob left in the meantime, the Group has a new version and the update fails. Without the `If-Match` header, the update would put Bob back on call.

Because the client sees all doctors on call and every change creates a new version of the Group, any condition on them can be ensured, including an upper limit. The price is that all changes conflict with each other, even if they concern different doctors and the condition would still be met. The client then starts again with the current members. With a few changes per second, that rarely happens. But if changes arrive so fast that several of them are waiting to be repeated, they conflict with each other and hardly any gets through. In this case, one PractitionerRole per doctor fits better. The [load test](performance/load-testing.md#doctors-on-call) measures how many changes per second each way is able to handle.

## One PractitionerRole per Doctor

If the information should stay in separate resources, each doctor has a PractitionerRole, which is active while the doctor is on call. This search returns the doctors on call:

```
GET [base]/PractitionerRole?active=true
```

An `ifMatch` with the version of Alice's role alone doesn't help, because Alice and Bob change different resources. Alice may leave because Bob is on call. So her transaction has to contain Bob's role as well. The client adds it unchanged, together with the version it found in the search:

```json
{
  "resourceType": "Bundle",
  "type": "transaction",
  "entry": [
    {
      "resource": {
        "resourceType": "PractitionerRole",
        "id": "alice",
        "active": false
      },
      "request": {
        "method": "PUT",
        "url": "PractitionerRole/alice",
        "ifMatch": "W/\"23\""
      }
    },
    {
      "resource": {
        "resourceType": "PractitionerRole",
        "id": "bob",
        "active": true
      },
      "request": {
        "method": "PUT",
        "url": "PractitionerRole/bob",
        "ifMatch": "W/\"42\""
      }
    }
  ]
}
```

Blaze checks the version of Bob's role when it executes the transaction, even though the content is unchanged. If Bob left in the meantime, the whole transaction fails, including the change of Alice's role. If the transaction succeeds, Bob's role doesn't get a new version, because its [content is identical](api/interaction/update.md#identical-content).

Please note:

* One other doctor is enough, regardless of how many are on call. To keep at least *n* doctors on call, add *n* others.
* The transaction can fail although Alice could leave. It requires that Bob in particular is still on call, not just anybody. A condition like "Bob or Carol is on call" can't be expressed, because all `ifMatch` conditions of a transaction have to be met. So the client has to choose one of them. Adding both roles would only make the condition stricter. If Bob leaves while Carol goes on call, Alice's transaction fails, even though Carol is on call. The same happens if anything else in Bob's role changes. This never breaks the condition, and it's resolved by starting again: the new search finds Carol, and the next transaction contains her role instead of Bob's.
* The version has to be given in `Bundle.entry.request.ifMatch` of each entry. An `If-Match` header on the transaction request itself has no effect.
* Don't leave out `ifMatch` for Bob's role. The transaction would then put Bob back on call if he left in the meantime.
* This way can't ensure an upper limit, like at most three doctors on call. Two clients can each activate the role of a different doctor, and neither transaction contains the role changed by the other.

The Jepsen test `on-call` checks both ways on the standalone and the distributed setup. Many clients take three doctors on and off call at the same time. The test verifies that somebody is on call in every database state, and that Blaze accepts a write only if its preconditions are met and rejects it only if they aren't.


[1]: <https://jepsen.io>
[2]: <https://jepsen.io/consistency/models/linearizable>
[3]: <https://jepsen.io/consistency/models/strict-serializable>
[4]: <https://youtu.be/5ZjhNTM8XU8>
[5]: <https://hl7.org/fhir/R4/http.html#trules>
