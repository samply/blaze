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


[1]: <https://jepsen.io>
[2]: <https://jepsen.io/consistency/models/linearizable>
[3]: <https://jepsen.io/consistency/models/strict-serializable>
