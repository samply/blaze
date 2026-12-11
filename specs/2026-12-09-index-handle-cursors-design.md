# Cursors Inside the Collections of Ordered Index Handles

- Start Date: 2026-12-09
- Status: Accepted
- Updated By: [Intersecting Large Clauses](2026-12-11-intersect-large-clauses-design.md) in "Step 2" and "Open Questions"
- Updates: [Paging of Value Scans](2026-11-25-value-scan-paging-design.md) in "Interface"
- Updates: [Prescan of the Values of Token Search Params](2026-12-07-token-value-prescan-design.md) in "Terms", "Goals", "Prescan", "Union" and "Laziness"
- Issues: #4898, #4791

## Summary

The clauses of a type or compartment query return collections of index handles ordered by id, which the query unions and intersects. Today these collections are reducible and `Iterable`, and the unions and intersections of `blaze.coll` pull from the `java.util.Iterator`s of their children, which hold RocksDB iterators the caller has to close. This design keeps the collections reducible from the outside, but builds them inside from cursors: a db-internal interface with `current`, `next`, `advance(id)` and `close`. A collection holds only a factory of its cursor. Its `reduce` builds the tree of cursors, loops over it and closes it, so no iterator escapes. Union and intersection cursors nest, and the intersection skips ahead with `advance(id)` like a leapfrog join instead of walking every index handle of its larger children. The first step gives every producer of ordered index handles a cursor that can advance to an id, replaces the union and intersection of index handles with cursors and removes every `Iterable` holding resources, together with `UnionIterator`, `IntersectionIterator` and `TransformerIterator`. The leaves return their ids in id order for ids of every length, also where the keys of the index don't (#4791), with checks that cost next to nothing for ids of up to 44 characters. It changes no query plan. The second step, later work, lets the query plan intersect large clauses instead of matching them.

## Motivation

`blaze.db.impl.index/type-query` and `compartment-query` turn the clauses of a query into collections of index handles ordered by id. A clause with several values, like `code=a,b` or `code:in=…`, unions the index handles of its values, a disjunction of clauses unions the ones of its clauses, and a conjunction intersects the ones of its disjunctions. `blaze.db.impl.search-param.util/union-index-handles` and `intersection-index-handles` do this with `coll/union` and `coll/intersection` of `modules/coll`, which build balanced trees of `UnionIterator`s and `IntersectionIterator`s.

`reduce` is push-based: the collection drives the loop and calls the reducing function with each item. Two reducible collections can't be merged in order that way without materializing all but one of them, dropping the order or running them on threads. So the merges need pull-based stepping, and today they get it from the `Iterable` side of the index collections:

* `blaze.db.impl.iterators/coll` is reducible and `Iterable`. Its `.iterator()` creates a RocksDB iterator, wraps it in a `KvEntryIterator` and pipes it through the transducer of the collection with the `TransformerIterator` of `coll/eduction`, which needs a buffer and has to complete the transducer when it's closed.
* `coll/union`, `coll/intersection` and `coll/eduction` are `Iterable` only so that they can be nested in each other. Each `reduce` of them calls `.iterator()` and closes the iterator with `with-open`.
* `u/present-values-union-index-handles` of the prescan of #4857 is `Iterable` for the same reason.

This has four problems.

**Iterators escape.** Anyone holding an index collection can call `.iterator()`, directly or through `seq`, `first` or `iterator-seq`, and has to close the iterator. Nothing enforces that. A missed close leaks a pooled RocksDB iterator until the snapshot closes. `TransformerIterator` exists only so that closing an iterator completes the transducers on top of it, which adds a buffer and a second completion path next to `reduce`. The `with-open` pattern of `reduce` is correct, but the iterator protocol makes every other use a hazard.

**Intersections can't skip.** An `IntersectionIterator` advances the child with the smaller id by one index handle. Intersecting a clause with 100 index handles and one with 100,000 walks all 100,000, reading every key of every version. So `blaze.db.impl.index.plan/group-by-estimated-scan-size` scans only clauses whose estimated scan size lies within a factor of 10 of the smallest one, and matches the larger ones per resource with the ResourceSearchParamValue index. For a token clause, that matcher (`r-sp-v/value-equals-filter`) seeks once per requested value for every candidate resource until one matches. For `Condition?patient=…&code:in=…` with a value set of 10,000 codes, that is up to 10,000 seeks per Condition of the patients. The section "Multiple Codes and Patient Search" of `docs/performance/fhir-search.md` shows the effect: 1k hits with 10k codes for 1,000 patients take 26 s on A5N46, while 121 k hits with 10 codes take 0.08 s.

**No room for other merge strategies.** A bounded union of a pool of iterators (approach 4 of the token value prescan design) needs control over when child iterators are opened and closed. `UnionIterator` opens its children in its constructor and closes them when it's closed.

**The keys aren't always in id order.** The merges assume that every collection is ordered by id, but the keys of the SearchParamValueResource and CompartmentSearchParamValueResource indices order an id of 45 to 63 characters after longer ids continuing it with certain characters (#4791). With such ids, an intersection can lose resources, a union can return resources twice, and a page of a union starting at such an id can lose ids continuing it. Nothing detects that. With the merges moving into the db module and the leaves seeking, the leaves are the place to read the keys in id order.

### Terms

* An **index handle** (`blaze.db.impl.index.IndexHandle`) is an id with the hashes of the versions of that id a clause matches. Index handles of one id are merged with `ih/union` and `ih/intersection`.
* An **ordered collection** is a reducible collection of index handles ordered by id with `ih/id-comp`, each id at most once, as returned by `-ordered-index-handles` and `-ordered-compartment-index-handles`.
* A **cursor** is a stateful, single-threaded position in a sequence of index handles ordered by id, with `current`, `next`, `advance(id)` and `close`.
* A **leaf** is a cursor reading a key range of a kv store.
* A **cursor collection** is an ordered collection whose `reduce` opens a cursor from its factory.
* A **critical id** is an id of 45 to 63 characters. Only the keys of a critical id can come after the keys of a longer id continuing it (see "Critical Ids").

### Goals

* Union and intersection of ordered collections run on cursors.
* No collection of the db module or of `blaze.coll` is `Iterable`. `UnionIterator`, `IntersectionIterator`, `TransformerIterator` and `KvEntryIterator` are gone.
* An intersection moves its children forward with `advance(id)`, so that a child reads only the keys at or after the id the other children are positioned at, up to a bounded number of steps before its leaf seeks.
* A cursor collection is reducible (`IReduceInit`), so transducers, `coll/eduction`, `coll/first`, `coll/count-reducible` and `coll/partition-all` keep working on top of it. Each `reduce` opens its own cursors and closes all of them before it returns, also if it's stopped with `reduced` or the reducing function throws.
* Every reducible collection of the db module and of `modules/coll` is `Sequential`, also the kv collections of `blaze.db.impl.iterators`, which aren't today, so that `sequential?` tells every collection the db returns from a single value.
* Unions and intersections of cursor collections nest without opening anything: the tree of cursors is built only by the outermost `reduce`.
* Where no critical id is displaced (see "Critical Ids"), the results and their order stay the same as today, in type, compartment and chained queries, with and without a start id. The number of open RocksDB iterators doesn't grow.
* Ordered collections are in id order for ids of every length. With critical ids, unions, intersections and pages return the right results, or the search fails with a fault if a leaf meets keys in an order it can't account for. No search returns wrong results silently. That fixes #4791, which the change of step 1 closes.
* The checks for critical ids cost next to nothing where no critical id can be involved: a comparison of its length for an id of up to 44 characters, and a comparison with the next key for a longer id that shares less than its first 45 characters with it. They cost no lookup and no seek there. Lookups and seeks are spent only where two ids following each other in a range share their first 45 characters or more.
* Step 2: the query plan intersects ordered clauses with large estimated scan sizes instead of matching them, where that is cheaper.

### Non-Goals

* No change to the index structure.
* No change of the key layout. #4791 is fixed by reading the keys of a value range in id order (see "Critical Ids"), not by moving the size byte of the keys, which would need a migration of both indices.
* No cursors outside the db module. The cursor interface is internal. The public API of the db (`d/type-query` and friends) keeps returning reducible collections.
* No change of the unordered scans: the value scan of #4778, the scans of `-index-handles`, of sort clauses and of the `_lastUpdated` and type lists. They aren't merged by id.
* No bounded union in this design. It fits in later as another cursor (see Future Work).
* No change of the matchers of the ResourceSearchParamValue index in this design (see Future Work).

## Usage

Clients observe no change: the results, their order and the paging links stay the same, and no page under `docs/api/` changes. The only exception are databases holding a critical id, an id of 45 to 63 characters, that is a proper prefix of another id (#4791). For them, searches with token, reference and uri search params return the resources in id order and no longer lose or repeat resources in intersections, unions and on later pages. These searches get slower, because the ids involved cost lookups and seeks. Ids of 46 characters and more that share their first 45 characters with their neighbours in the index cost a lookup now and then, also in a database without critical ids (see Drawbacks). If a search ever meets index entries in an order it can't account for, it fails with status 500 and an OperationOutcome naming the ids instead of returning wrong results. Operators see no new setting and no new metric. With step 1, intersections of clauses of different sizes read fewer keys. With step 2, queries intersecting a small and a large clause get faster.

Contributors writing a search param see the change. An ordered collection is built from a cursor factory instead of an iterable collection:

```clojure
;; a leaf of the SearchParamValueResource index, which gets the db instead of
;; its snapshot, because it looks up resource handles for critical ids
(sp-vr/index-handles-full-value db c-hash tid value)
;; => a cursor collection, reducible, not Iterable

;; union and intersection take cursor collections and return one
(u/intersection-index-handles
 [(u/union-index-handles [code-a code-b])
  patient-x])
;; => nothing is opened yet

(into [] (take 10) *1)
;; => opens the tree of cursors, reads up to 10 index handles, closes all
```

Code that needs to step through an ordered collection by hand can't call `.iterator()` any more, but reduces it or, inside the db module, combines it with other cursor collections. The same holds for every other kv collection of `blaze.db.impl.iterators` and for `coll/eduction`: they are reducible only.

## Design

### Cursor Interface

A Java interface `blaze.db.impl.index.cursor.IndexHandleCursor` in the db module. The union and intersection cursors are Java classes in the same package, and the leaves and cursor collections live in the Clojure namespace `blaze.db.impl.cursor`:

```java
public interface IndexHandleCursor extends AutoCloseable {
    IndexHandle current();   // the index handle at the position, null if exhausted
    void next();             // moves past the current id
    void advance(String id); // moves forward to the first index handle with an id >= id
    void close();            // releases all resources, called once
}
```

The rules every cursor follows:

* A cursor is positioned at its first index handle, or is exhausted, when it's created. There is no separate "start" call, so the loop is `for (var h = c.current(); h != null; c.next(), h = c.current())`.
* Ids strictly increase with `ih/id-comp` (`String.compareTo`) along `next`.
* `advance(id)` only moves forward. If the current id is at or after `id`, it does nothing. Afterwards the cursor is at the first index handle with an id at or after `id`, which is the same position stepping with `next` while the current id is before `id` reaches. This equivalence is part of the contract, so that advancing never changes a result, only its cost.
* `next` and `advance` on an exhausted cursor do nothing.
* `close` releases every resource the cursor and its children hold, also if some of them throw. A cursor is closed exactly once, by the cursor collection or the cursor that opened it, also if it's exhausted before. It releases nothing earlier.
* A cursor is confined to the thread that opened it. The reduce of a cursor collection runs on one thread, and the iterator pool of a snapshot is per thread.
* `current` returns an immutable `IndexHandle`, which the consumer may keep. Leaves may reuse their key buffers, but not the index handles they returned.

The interface is specific to index handles and ids, not generic over items and comparators, because `advance` needs a key encoding per leaf to seek, and only the db module needs it (see Alternatives).

### Leaves

Every producer of ordered collections returns a cursor collection of a leaf, or of a union or intersection of leaves. There are four kinds of leaves.

**Value ranges.** A leaf of this kind reads the keys of one value of one search param from a kv iterator, groups consecutive keys of the same id into one index handle, like `ByIdGrouper/ofSearchParamValueResourceKeys` does today, and stops at the end of the range of the value. It covers two indices, with one implementation, because both end their keys with `value 0x00 | id | size | hash-prefix`:

* The range of a value in the SearchParamValueResource index, prefix `c-hash | tid`, as returned by `sp-vr/index-handles-full-value`. This serves token, reference, uri and identifier search params, composite token-token search params and chained search params, which pass their targets to the reference search param.
* The range of a value in the CompartmentSearchParamValueResource index, prefix `co-c-hash | co-res-id 0x00 | c-hash | tid`, as returned by `c-sp-vr/index-handles`.

The keys of a value range aren't in id order where critical ids continue each other. A value range leaf returns its ids in id order all the same (see "Critical Ids"). It looks up resource handles for that, so it's built from the `db` and the `tid` of its resources, not only from a snapshot.

`sp-vr/index-handles-full-value` also has readers outside of queries, which reduce the leaf of one reference: `d/rev-include`, the referential integrity check of deletes and the expansion of patient purges in the transaction indexer. They get the same cursor collection and so the same resources as today, in id order also where critical ids are displaced.

**Ids.** The `_id` search param has a leaf over its sorted, distinct ids. It looks up the resource handle of each id and skips ids without an existing resource. `advance(id)` moves forward in the sorted ids without stepping, because a lookup costs as much as a seek.

**List items.** The `_list` search param has a leaf over the ResourceSearchParamValue keys of the items of the list, which end with `tid | id` of the referenced resource and are ordered by its id. It looks up the resource handle of each referenced resource it stops at and moves on if that resource doesn't exist or is deleted. Its seek key for `advance(id)` is the key ending with `tid | id`.

**Filtered type lists.** The `near` search param has a leaf over the resource handles of the type list of the ResourceAsOf index, filtered by its matcher, which it applies to the resource handle of each id it stops at, moving on if the matcher drops it. Its seek key for `advance(id)` is the first key of `id`. The matcher is a filter-like transducer: it emits at most one output per input, in order. The leaf applies it with a reducing function that records whether it emitted, like `coll/disjunction-filter` does, so that no buffer is needed, and completes it on close.

An empty cursor collection replaces the empty vectors that producers return today for clauses without matches.

All leaves follow the contract of `advance(id)`. On a page with a start id, the ids, list item and filtered type list leaves open at the start id like today's collections of `_id`, `_list` and `near`.

A value range leaf opens at the first key of the range or, with a start id, with a single seek to `prefix | value 0x00 | start-id`. That is the position `advance(start-id)` reaches from the first key, without the seek to the first key. In a union of many values, most leaves don't hold the start resource, so this saves the second seek per leaf that today's `seek-exact-or` start of #4792 does if the key of the current version doesn't exist. The index handle of the start id may hold more versions than today's, which started at the key of the current version, but the resource handle mapper keeps only the current version, so the results stay the same.

The lookup of the start resource stays as an existence guard. With a start id, a clause of value range leaves looks up the current resource handle of the start resource once, with the `db` and the `tid` its leaves are built from, as `token/ordered-index-handles` does today. If the start resource doesn't exist or is deleted, the clause returns an empty cursor collection, without running the prescan or opening a leaf. Every page of a search uses the same database value, so the start resource, which the previous page found as the first resource of the next one, always exists. But the scans don't rely on it, like the value scans of "Paging of Value Scans". The leaves need nothing from the lookup. The lookup costs at most one seek per clause and page, and with the resource handle cache usually none in addition, because the start resource is the first result of the page, so the resource handle mapper needs the same resource handle anyway.

The start is the same for start ids of every length. Today's start of #4792, at the key of the current version of the start resource if it exists and at `prefix | value 0x00 | start-id | size` otherwise, goes away. The ids continuing a critical start id are due after it, but that start skips the ones whose keys come before the key it seeks to (see "Critical Ids"). This restates the start of token search params of "Paging of Value Scans" (see "Changes to Paging of Value Scans").

Opening a leaf that reads a kv iterator borrows it, positions it at its start and reads up to the first index handle, so that the cursor is positioned there or exhausted when it's returned, as the contract demands. If the seek or the first read throws, the iterator is closed before the exception propagates, so a failed open leaks nothing. Opening at the first key and opening at a start id are separate functions or arities, not one function taking a `nil` start id, so that the call site shows which start a leaf gets, for all four kinds of leaves.

Three kinds of leaves look up resource handles: the ids and list item leaves for every id they stop at, and the value range leaf for its candidates (see "Critical Ids"). All use the lookup of the `db` with its resource handle cache. The list item leaf owns one iterator of the ResourceAsOf index for its lookups, like the transducer of `u/reference-resource-handle-mapper` does today: it borrows the iterator when it opens and closes it in `close`, together with its kv iterator. The ids leaf and the value range leaf own none. A lookup of theirs that misses the cache borrows an iterator of the ResourceAsOf index and gives it back right after, like `rao/resource-handle` does today. A clause can union thousands of value range leaves, and an iterator of their own in each would double the open iterators of the clause, while most leaves never look up anything.

`advance(id)` of a leaf reading a kv iterator, which are the value range, list item and filtered type list leaves:

1. If the current id is at or after `id`, it does nothing.
2. It steps the kv iterator with `next` up to `max-sequential-skips` times (8, like RocksDB's `max_sequential_skip_in_iterations`) and stops as soon as the id of the current key is at or after `id`. A seek costs much more than reading the next key, so close targets are reached by stepping.
3. Otherwise, it seeks the kv iterator to its seek key of `id` and steps on while the id of the current key is before `id`. Where the keys are in id order, that never happens, so it costs the one comparison step 2 does anyway.

A value range leaf then positions on the id of the key it stopped at by the rules of "Critical Ids", like on `next` and when it opens. Without critical ids, that is the id of that key.

While stepping, a leaf only decodes the ids of the keys and compares them with `id`. It looks up resource handles and applies filters, like the list item and filtered type list leaves do, only at the key it stops at. So stepping costs only key reads in all three leaves. If the resource at that key doesn't exist or is filtered out, the leaf moves on like `next` does.

The seek key of a value range leaf is `prefix | value 0x00 | id`, without the size byte. It is at or before every key of an id at or after `id`: such an id either continues `id` or differs from it at a character before its end, which sorts its key after the seek key in both cases. Where the keys are in id order, every key after the seek key belongs to an id at or after `id`. So the seek skips exactly what stepping would skip, as the contract of `advance` demands, and the comparison after it never steps. It only steps over keys of critical ids that are proper prefixes of `id` and sort after the seek key because of their size byte (see "Critical Ids").

Leaves reading kv iterators are implemented in Clojure as `deftype`s implementing `IndexHandleCursor`, because the kv iterators are only accessible through the `blaze.db.kv` protocols, while the key decoding and grouping stays in Java next to `ByIdGrouper` and `SearchParamValueResource`.

### Index Handles Without Hashes

`IndexHandle.intersection` is the only producer of index handles without hashes. It returns `null` instead, if the two index handles share no hash, and `ih/intersection` returns `nil` with the spec `:ret (s/nilable ::index/handle)`. Its Javadoc and docstring say so. Returning `null` instead of an `Optional` keeps a miss free of allocations, while today every miss allocates an empty index handle.

So every index handle holds at least one hash: a `Single` exactly one and a `Multi` at least two. The tests of `blaze.db.impl.index.index-handle` that build an index handle without hashes from `ih/intersection` are rewritten for `nil`. The empty index handle, its shared empty array and the case of length 0 in `ofSorted` go away, and the class Javadoc no longer mentions empty index handles. `conj` and `union` produce no index handles without hashes from index handles with hashes, so nothing else changes.

### Union

A union cursor holds its child cursors in a priority queue by current id. Its current index handle is the `ih/union` of the current index handles of all children at the smallest id, which is what today's tree of `UnionIterator`s returns.

* `next` advances all children at the smallest id.
* `advance(id)` advances the children whose current id is before `id` and no others.
* A child that is exhausted leaves the queue. The union closes all its children when it's closed, the exhausted ones as well (see Decisions).
* A union of two children may compare them directly instead of using a queue, as long as the results are the same.

The priority queue is a binary min-heap that is part of the union cursor (see Decisions), with these rules:

* It's sized once, when the union opens, with the number of its children: the present values the prescan found for a token clause, or the clauses of a disjunction. A union never gains children.
* Moving a child forward costs one sift from its place, at most about `log2 n` comparisons of ids. The child isn't taken off the queue and put back, which would cost two sifts.

The heap is stored in arrays (see Decisions):

* Two parallel arrays hold the child cursors and their current ids. The id of a child is cached when it moves, so that sifting compares the cached strings without calling `current()` through the interface and without reading the index handles. The children of slot `i` are at `2i+1` and `2i+2`, so there are no node objects, and the top levels of the heap stay in nearby slots.
* Slot 0 holds a child with the smallest id. The children at the smallest id are the top of the heap and the slots below it holding the same id.
* After a child at the top moved forward, its cached id is updated and it's sifted down from the top in one pass (`updateTop` in Lucene).
* An exhausted child swaps places with the last entry of the heap, which is sifted down, and the size of the heap decreases by one. So the exhausted child stays in the arrays behind the heap, and the union closes all slots, inside and behind the heap, when it's closed. The arrays never grow or shrink.

The property tests of the union cover the heap completely.

The prescan of #4857 stays: the children of the union of a token clause are the leaves of its present values only. It runs on the first open of the cursor of the collection, before any leaf is opened, and only once per collection, as today. Its target key on a page with a start id becomes `prefix | value 0x00 | start-id`, the key the leaves seek to. With the size byte of the start id, as today, it misses a value whose only entries at or after the start id belong to ids continuing a critical start id with a character below its size byte. For ids that aren't critical, both keys find the same values (see "Changes to the Prescan of the Values of Token Search Params").

### Intersection

An intersection cursor leads with its first child and advances the others, like Lucene's `ConjunctionDISI` and the leapfrog join:

1. Take the current id of the lead as the target.
2. Advance each other child to the target. If one ends up after it, advance the lead to that id and go back to 1. If one is exhausted, the intersection is exhausted.
3. If all children are at the target, it computes the `ih/intersection` of their current index handles. If that is `nil`, because no version matches all children, the lead moves to its next id and it goes back to 1. Otherwise the result is the current index handle.

`next` moves the lead to its next id and leapfrogs again. `advance(id)` advances the lead and leapfrogs. Like the union, the intersection closes its children when it's closed, not when it's exhausted.

The order of the children decides which is walked and which are skipped over. The query plan passes the clauses of a conjunction ordered by ascending estimated scan size, which it computes already, so that the smallest clause leads.

An intersection makes the same number of comparisons as today in the worst case, when the ids of its children interleave densely: every advance reaches its target by stepping. It reads fewer keys when the children differ in size, because the larger ones skip over the ids the lead doesn't have.

### Cursor Collections

A cursor collection is a `deftype` implementing `IReduceInit` and `Sequential` that holds a cursor factory, a function of no arguments opening a cursor. It isn't `Iterable` and has no other state. Its `reduce`:

* opens the cursor,
* calls the reducing function with each current index handle and advances with `next`,
* stops when the cursor is exhausted or the result is `reduced`, returning the dereferenced result,
* closes the cursor in a `finally`, also if opening a child or the reducing function throws.

The factory of a collection created with a start id passes the start id down to its leaves, so that every leaf is positioned at the start when it's opened. A union or intersection takes no part in the start: it opens its children, which are already positioned. The cursor tree isn't moved to the start with `advance` after opening, because that would cost a second seek per leaf.

Opening a composite cursor opens its children in order. If opening one of them throws, it closes the ones already opened before it rethrows.

A protocol, for example `CursorSource` with `-cursor-factory`, marks cursor collections. `u/union-index-handles` and `u/intersection-index-handles` return a cursor collection whose factory opens the union or intersection of the factories of their inputs. So nested unions and intersections build one tree of cursors when the outermost collection is reduced, and nothing before. A union or intersection of a single collection returns that collection, and one of no collections returns an empty cursor collection.

So union and intersection move from `modules/coll` into the db module: their cursors are Java classes next to `IndexHandleCursor`, and `u/union-index-handles` and `u/intersection-index-handles` keep their names but build cursor collections instead of calling `coll/union` and `coll/intersection`, which are removed (see "Removal of Iterators"). `modules/coll` keeps no sorted merge.

Union and intersection take only cursor collections. There is no adapter for other collections. Passing anything else is a bug that the specs of `u/union-index-handles` and `u/intersection-index-handles` catch in tests.

### Removal of Iterators

With all producers on cursors, nothing pulls from an iterator any more. Step 1 removes:

* In the db module: the `Iterable` side of `blaze.db.impl.iterators/coll`, which all kv collections (`keys`, `prefix-keys`, `entries`, …) share, together with `KvEntryIterator` and `kv-iterable`, and the `Iterable` side of `u/present-values-union-index-handles`.
* In `modules/coll`: `coll/union`, `coll/intersection`, `UnionIterator`, `IntersectionIterator`, the `Iterable` side of `coll/eduction` with `TransformerIterator`, the `Iterable` side of `blaze.coll.Chunk` (see below), and the spec `:blaze/sorted-iterable`. `coll/eduction` stays as a reducible only eduction, because 37 namespaces use it.

A collection that isn't `Iterable` can't be used with `seq`, `first`, `empty?`, `iterator-seq` or `sequence`, which would have left its iterator open. No production code of any module does that. With the `Iterable` sides removed on a copy of the code, the tests of the 13 modules consuming these collections passed, and only tests of the two modules owning them failed:

* In `modules/coll`, the tests of `coll/eduction` and of the chunks that call `seq` or `.iterator()`, and the tests of `coll/union` and `coll/intersection`, which go away with them.
* In the db module, the tests of `blaze.db.impl.iterators` and of `blaze.db.impl.search-param.util` that call `seq` or `.iterator()` on a collection, and one assertion of the API tests that calls `empty?` on the result of `d/rev-include`.

The ones comparing results are rewritten to reduce, with `into`, `coll/first` or `coll/empty?`. The ones testing the iterators themselves are removed.

`blaze.coll.Chunk`, the chunks of `coll/partition-all`, loses its `Iterable` side as well. It holds no resources, but nothing iterates it: its only production use, the counting of `type-query-total`, reduces each chunk with `coll/eduction` and `coll/count-reducible`. So no `Iterable` is left in `modules/coll`.

Every reducible collection of the db module and of `modules/coll` is `Sequential`. The consumers of the db tell a collection from a single value by `sequential?`, without calling `seq`: the CQL engine flattens what is `sequential?`, and the evaluation of measures rejects a stratifier expression returning it. Today `coll/eduction`, `with-open-coll`, the chunks, the unions and the intersections carry the marker, but the kv collections of `blaze.db.impl.iterators` don't. So `d/type-query` returns a collection that is `sequential?`, while `d/type-list`, `d/system-list` and the history functions return ones that aren't. Nothing breaks today, because the CQL engine wraps the collections of the db that become CQL lists in a `coll/eduction`, but the next consumer asking `sequential?` would take a type list for a single value. With step 1, the kv collections and the cursor collections carry the marker as well.

A collection that is `Sequential` but not `Iterable` makes the functions of Clojure throw that call `seq` on everything `sequential?`: `=` with a vector or list, and `flatten`. Without the marker, `=` returns `false` and `flatten` keeps the collection as one item. Both are mistakes of code that has to reduce the collection, and an exception shows them earlier.

### Step 2

Step 2 builds on step 1 and is later work, delivered in an issue of its own. `type-query-plan*` no longer moves ordered clauses with large estimated scan sizes to the matchers only because they are large, because the intersection no longer reads all their keys. The cost of advancing a union grows with its number of children, so the rule deciding between intersecting and matching a large clause becomes part of the implementation of this step and needs its own measurements (see Open Questions).

### Critical Ids

The keys of a value range can order two ids differently than `ih/id-comp`, but only if one of them is a proper prefix of the other and has at least 45 characters (#4791). Take such an id `S` and a longer id `X` continuing it. The keys of `S` end with `S | size(S) | hash-prefix`, the ones of `X` with `S | X[len S] | …`. If the character `X[len S]` sorts before the size byte of `S`, the keys of `X` come before the keys of `S`. If it equals the size byte, the bytes after it decide, so the keys of `X` can come before the keys of `S`, after them or between the keys of two versions of `S`.

An id is **critical** if it has 45 to 63 characters. Only the keys of a critical id can come after keys of an id continuing it: ids of up to 44 characters have a size byte below every id character, and no id continues an id of 64 characters, the maximum. A critical id is **displaced** in a value range if one of its keys comes after a key of an id continuing it. Blaze ids have 16 characters, UUIDs 36 and SHA-256 hashes in hex 64, so most databases hold no critical id. But critical ids are valid ids, and ids of varying length, like dotted OIDs, continue each other.

#4791, "Paging of Value Scans" and the prescan design name ids of 45, 46 or 48 to 57 characters instead. Those are the lengths whose size byte is an id character, `-`, `.` or a digit, so that an id can continue them with that character, the second case above. The range of critical ids is wider because of the first case: an id of 47 or of 58 to 63 characters has a size byte that is no id character, but `-` and `.`, and from 58 characters on also the digits, sort below it. A test on today's code loses resources in intersections for ids of 47 and of 60 characters as well. Those documents are records and stay as they are.

The cursor contract has no exception for critical ids: a value range leaf returns its ids in id order, each id once, also where ids are displaced. Union, intersection and paging rely on nothing else, so they need no rules of their own. The leaf follows the rules below.

**Order of the keys.** Two keys following each other are out of id order only if the id of the second one is critical and a proper prefix of the id of the first one. So an id is displaced only behind ids continuing it, and all keys between a key of an id continuing a critical id `d` and a later key of `d` start with `d` as well, at the position of the id.

**Candidates.** When a leaf positions on an id `c`, at its start, on `next` or in `advance`, it reads the keys of `c` following each other and stops at the key after them. A **candidate** of `c` is a proper prefix `d` of `c` for which all of the following holds:

1. `d` is critical.
2. The character of `c` after `d` doesn't sort after the size byte of `d`: `c[len d] <= len d`.
3. `d` is at or after the lower bound of the leaf: after the id the leaf returned before, and at or after its start id and the target of its last `advance`.
4. The key after the keys of `c` belongs to the range and starts with `d` as well.

Only a candidate can have a key after the keys of `c` and still be due before `c`. (1) and (2) are the condition under which a key of `d` sorts after a key of `c`. An id before the lower bound isn't due any more. (4) follows from the order of the keys. So an id of up to 45 characters has no candidates, which the leaf sees by its length. For a longer id, the leaf compares its key with the next key, which it has read already, and has no candidates if both share less than the first 45 bytes of the id.

**Examining a candidate.** The leaf examines the candidates of `c` in ascending length, which is their id order. It looks up the resource handle of the candidate at the `t` of the `db`, like the ids leaf does, and, if there is one, seeks to the key with the hash prefix of that resource handle, `prefix | value 0x00 | d | size(d) | hash-prefix`. If the range holds that key, the leaf returns an index handle of `d` with that hash prefix, before the longer candidates and `c`. Otherwise it returns nothing for `d`, because the resource handle mapper would drop the entries of its other versions anyway. The index handle holds only that version for the same reason, and because the keys of the other versions of `d` lie among the keys of the ids continuing it. The leaf seeks with its own kv iterator and then back to the key it stopped at, so examining a candidate borrows no second iterator and doesn't change the position of the leaf.

**Keys of one id apart.** If `c` is critical and the key after its keys starts with `c | size(c)`, more keys of `c` can follow after keys of ids continuing `c` with the character of its size byte. The leaf then looks up the resource handle of `c` as well and adds its hash prefix to the index handle of `c` if the range holds the key of that version.

**Skipping.** The leaf skips every key whose id is before its lower bound. Those are the keys of the candidates it examined, later keys of critical ids it returned, and keys of critical ids that are proper prefixes of the start id or of a target and sort after the seek key.

**Failing.** With these rules, a leaf returns the ids of every range in id order. It still checks each key it skips: its id has to be a critical id that the leaf examined or returned, or an id before the start id or the target of the last `advance`. If it's neither, the keys are in an order these rules don't account for, and the leaf fails instead of skipping the key. For this check, the leaf remembers the critical id it examined or returned last for each of the 19 critical lengths. That is enough, because the keys of a critical id and of the ids continuing it lie next to each other, without a key of another id of its length between them.

Failing means that the reduce throws an anomaly of category `::anom/fault` with a message naming both ids and #4791, like "The index entries of the resource ids `X` and `S` are in an order this search can't read (#4791)." The server responds with status 500, as for every fault, and a transaction whose referential integrity check or purge expansion reads such a range fails with that anomaly, like with every fault of the transaction indexer. It's an error of the server, not of the request, and it isn't used for control flow.

**Costs.** For an id of up to 44 characters, the rules cost one comparison of its length. For a longer id, they cost one comparison of its key with the next key, which ends at the first byte that differs. Lookups and seeks happen only for candidates and for critical ids whose keys can lie apart, so only where two ids following each other in a range share their first 45 characters or more. A candidate costs one lookup of a resource handle and, if the resource exists, one seek to its key and one back to the position of the leaf. By (3), a prefix that the id returned before starts with is no candidate, so a leaf examines a critical prefix at most once while it steps through the ids sharing it.

A leaf can't tell without the lookup whether a candidate exists, so long ids that share long prefixes cost lookups also if no critical id exists. For ids of one length that differ only in their last characters, like numbers padded with leading zeros to 50 or 64 characters, that is about one lookup per ten ids: the prefix one character shorter than the ids is shared by up to ten of them and examined at the first. Random ids of 64 characters, like SHA-256 hashes in hex, share less than 45 characters with their neighbours and cost none.

The ids, list item and filtered type list leaves need none of this: their keys don't end an id with a size byte, so an id sorts before the ids continuing it.

### Changes to Paging of Value Scans

The start of the scans of token search params changes: they seek once per scan to the start id, for start ids of every length, instead of to the key of the current version of the start resource (#4792), while the lookup of the start resource stays (see Leaves and "Critical Ids"). This replaces the section "Interface" of [Paging of Value Scans](2026-11-25-value-scan-paging-design.md), which is restated here in full.

#### Interface

* `p/-index-handles` in `modules/db-protocols` takes the list of compiled values instead of a single one, in both arities, and outputs each version at most once. With a start id, it starts at the start resource, whatever the number of compiled values.
* The value scan search params meet that contract with the scan, rule and paging above, chained search params with the first-target rule. Their inner scans get no modifier, because the modifier belongs to the search param at the end of the chain (#4784).
* With several compiled values, token search params, also composite token-token, return their ordered index handles, the union by id of the scans of their compiled values.
* With a start id, token search params, also composite token-token, look up the start resource once and return nothing if it doesn't exist, as before. They start every scan of a union, of each compiled value, target or linking search param, with one seek to `value 0x00 | start-id`, whether the scan holds the start resource or not, also in the CompartmentSearchParamValueResource index of compartment queries. Each scan returns the index handles of its ids at or after the start id, ordered by id. This holds for start ids of every length, because the scans return critical ids in id order as well (see "Critical Ids" of [Cursors Inside the Collections of Ordered Index Handles](2026-12-09-index-handle-cursors-design.md)). The start at the key of the current version of the start resource, and at the start id and its size in the scans not holding that key (#4792), is gone.
* With several compiled values, the remaining search params, like `_id`, `_lastUpdated`, list, near and `_has`, concatenate their scans per compiled value and drop repeated versions with a version set, in a shared helper in `blaze.db.impl.search-param.util`. With a start id, the helper drops results until the current version of the start resource, because an older version of it can come earlier. Paging them stays quadratic.
* `unordered-resource-handles` always calls `index-handles` with the start id and no longer needs `distinct-by-id` and `drop-while-not-start-id`, because the resource-handle step outputs each resource once.

### Changes to the Prescan of the Values of Token Search Params

The target key of the prescan on a page with a start id loses the size byte of the start id, so that it's the key the leaves seek to. The union gets leaves instead of scans, and its collection is reducible only. This replaces the sections "Terms", "Goals", "Prescan", "Union" and "Laziness" of [Prescan of the Values of Token Search Params](2026-12-07-token-value-prescan-design.md), which are restated here in full. The Non-Goals of that design describe its own scope and stay as they are: it left the union, `blaze.coll` and #4791 alone, which this design changes.

#### Terms

* A **value** is one compiled value of a token clause: a 4-byte hash or, for literal references, a tid followed by an id.
* The **prefix** of a scan is `c-hash | tid` in the SearchParamValueResource index and `co-c-hash | co-res-id 0x00 | c-hash | tid` in the CompartmentSearchParamValueResource index.
* The **range** of a value is the key range of the index holding its entries: the keys starting with the prefix, the value and a null byte.
* The **target key** of a value is the start of its range on the first page of a search. On a page with a start id, it's `prefix | value 0x00 | start-id`, the key the value range leaf of the value seeks to.
* A value is **present** if its range holds a key at or after its target key.

#### Goals

* A token clause with several values opens one RocksDB iterator per present value and one for the prescan, not one per value.
* The seeks of the prescan are bounded by the values the index holds for the search param and type, not by the requested values: at most two per requested value with entries, one per other value with entries and one more.
* On a page with a start id, values without a key at or after their target key open no iterator.
* The union returns the same index handles in the same order as a union over all values, with and without a start id, in type, compartment and chained queries. It's reducible, but no longer iterable.

#### Prescan

The prescan uses one iterator. It seeks to the target key of the first value and then repeats:

1. If the current key doesn't start with the prefix, the prescan ends.
2. The prescan walks forward to the first remaining value whose range ends after the current key. If there is none, the prescan ends.
3. If the current key lies in the range of a requested value and at or after its target key, the value is present. The prescan seeks to the target key of the next requested value.
4. If the current key lies in the range of a requested value but before its target key, the prescan seeks to that target key.
5. Otherwise, the current key lies in the range of a value not requested, and the prescan seeks to the target key of the next requested value after it.

On the first page, every key of a range lies at or after its target key, so step 4 never happens. With a start id, a seek ending in the range of a later value usually lands on its first key, whose id comes before the start id, and step 4 costs one more seek. Every seek but the last lands in the range of a value with entries. A requested value is landed in at most twice, at its first key and at its target key, and a value not requested at most once, because the next seek goes beyond its range. So the prescan does at most two seeks per requested value with entries, one per other value with entries and one more. The requested values without entries cost only comparisons. It reads one key per seek and closes its iterator before the union opens any.

The target key holds the start id, but neither its size byte nor the hash prefix of the current version of the start resource. Every key of an id at or after the start id lies at or after it: such an id either continues the start id or differs from it at a character before its end. So every value whose leaf returns an index handle on the page is present, whatever the length of the start id.

The reverse doesn't hold in one case. The keys of a critical id that is a proper prefix of the start id lie after the target key as well, and the leaf skips them, because that id comes before the start id (see "Critical Ids"). A value with no other keys at or after its target key is present, and its leaf is opened and ends without returning anything, which changes no result. With a start id that no critical id is a proper prefix of, a value is present exactly if its leaf returns an index handle.

#### Union

The present values are passed to the union: one value range leaf per value, from `index-handles-full-value` or `c-sp-vr/index-handles`, opened at the start id when paging, combined by `u/union-index-handles`. A union over a subset of the values that leaves out only values whose leaves return nothing returns the same index handles as the union over all values, so the results, their order and the paging stay the same.

If no value is present, the clause returns an empty cursor collection. If one value is present, it returns the cursor collection of the leaf of that value.

#### Laziness

The prescan runs when the collection is reduced, not when it's created, because query plans create the collections of their clauses before they decide to consume them. It runs before the cursor of the collection opens any leaf, and only once per collection, even if the collection is reduced several times. Each page of a search creates its own collection, so it prescans once.

### Corner Cases

* **Same id in several children of a union.** Merged with `ih/union` into one index handle, as today.
* **Intersection without common hashes.** If the children share an id, but no version matches all of them, for example because an older version matched one clause and the current version another one, the resource isn't a match. Today's intersection emits an index handle without hashes, which the next step drops, after looking up the current resource handle in vain if the query has no other clauses. The intersection cursor emits nothing for it, which changes no result and saves that lookup. Nested in a union or intersection, an index handle without hashes added nothing or emptied the result as well.
* **`reduced` in the middle of a union.** The collection closes the whole tree, including children never advanced.
* **Reduce twice.** Each `reduce` opens its own cursors. The prescan of a token clause runs once per collection, as today.
* **Counting.** `type-query-total` partitions the index handles on the reducing thread and counts the chunks on other threads. The cursors stay on the reducing thread, the chunks are immutable.
* **Paging.** Each page creates its collections with the start id, and every leaf opens with one seek to the start id. The intersection advances its children only after that.
* **Start resource doesn't exist.** A clause of value range leaves returns an empty cursor collection, as today's token scans return nothing (see Leaves). No page of a search gets there, because its start id and its database value come from the page before.
* **Displaced id in an intersection.** Take an id `S` of 50 characters whose hash prefix starts with `0xF0`, one clause matching `S` and another one matching `S`, `S-` and `S.`. The keys of the second clause are in the order `S-`, `S.`, `S`. Its leaf positions on `S-`, finds the candidate `S`, returns `S` first and `S-` and `S.` after it, and skips the key of `S` when it gets there. The intersection returns `S`, in both orders of the clauses.
* **Page starting at a critical id.** With a clause matching `S` and one matching `S0`, the page starting at `S` returns `S` and `S0`. The leaf of the second clause seeks to `S` and stops at the key of `S0`, which the start of #4792 at `S | size(S)` skipped, because `0` sorts before the size byte of `S`.
* **Critical id without a matching current version.** If the resource of a candidate doesn't exist at the `t` of the database, or the range holds no key with the hash prefix of its resource handle, as for a deleted resource, the leaf returns nothing for it and skips its keys. Without the rules for critical ids, the leaf would return its index handle and the resource handle mapper would drop it, so the results are the same.
* **Critical id with several matching versions.** The index handle of a displaced id holds only the hash prefix of its current version, while the one of any other id holds all its versions in the range. The resource handle mapper keeps only the current version of both.

## Drawbacks

* Step 1 is a large change: all producers of ordered collections, the merges and the iterator support of `blaze.db.impl.iterators` and `modules/coll` change at once. Splitting it would need an adapter from iterators to cursors, which would be thrown away later.
* A priority queue costs more than a binary merge for unions of few children, and leapfrogging costs more than walking when the children interleave densely. The direct comparison of two children and the sequential skips of the leaves keep these costs small, but the benchmarks have to show it.
* The leaves are split between Clojure, for the kv protocol, and Java, for the key decoding, which makes them harder to read than a single class.
* The value range leaf carries the rules for critical ids: candidates, lookups of resource handles, a lower bound and a safeguard. That is state and code which databases without critical ids never need, but which all of them run through for ids of 45 characters and more.
* Long ids that share their first 45 characters or more with the next id of a range cost lookups, also in a database without any critical id, because a leaf can't tell without a lookup whether a critical prefix of an id exists. Numbers padded with leading zeros to 50 or 64 characters cost about one lookup per ten ids, each a seek in the ResourceAsOf index for an id that doesn't exist, which the resource handle cache doesn't hold. Ids of up to 44 characters and long ids without such neighbours, like SHA-256 hashes in hex, cost none (see "Critical Ids").
* The index handle of a displaced id holds only its current version, unlike every other index handle. No result depends on it, but it's an exception in the contract of ordered collections.
* If a leaf ever meets keys the rules for critical ids don't account for, the search fails with status 500 instead of returning results. No such order is known.
* Pages with a start id keep the lookup of the start resource, as today.
* The cursors are mutable, stateful objects. They are confined to the db module and to the reduce of their collection, but they need careful tests of their close behaviour.

## Alternatives

### Approaches

1. **Cursors inside reducible collections (chosen).** The collections stay reducible, the cursors never leave the reduce that opens them, and advancing to an id becomes possible. It needs new code in the db module, which replaces the iterator merges of `modules/coll`.
2. **Add `advance` to the iterators.** An `AdvancingIterator` sub-interface of `java.util.Iterator`, implemented by `KvEntryIterator`, `UnionIterator` and `IntersectionIterator`. It's a smaller change, but keeps iterators escaping through `Iterable`, and `TransformerIterator` can't advance, because a transducer may drop or reorder items, so every eduction between a leaf and a merge would end advancing.
3. **Generic cursors in `modules/coll`.** A cursor over items with a comparator and a target type for `advance`. Only the db module merges by id, the seek of a leaf needs the key encoding of its index, and a generic interface needs a key type parameter. A generic version can be extracted later if another module needs it.
4. **Materialize all but one side.** Unions and intersections could read all but the largest child into sorted arrays and merge them while reducing the largest. The heap grows with the matches, and advancing is still impossible for the largest child.
5. **Threads.** Each child reduces on its own thread into a bounded queue, and the merge pulls from the queues. It costs a thread per leaf, and closing needs interrupting producers. A clause of 10,000 present values would need 10,000 threads.
6. **Lazy sequences.** Clojure's lazy sequences pull, but have no close, so they hold RocksDB iterators until garbage collection.

### Decisions

* **Leaves open at the start id (chosen)**, with one seek to `prefix | value 0x00 | start-id`, instead of opening at the first key and calling `advance(start-id)` on the root, which costs a second seek per leaf, or of today's start at the key of the current version, which costs a second seek per leaf that doesn't hold the start resource.
* **One start for start ids of every length (chosen)** instead of keeping the start of #4792 for critical start ids. That start seeks to `start-id | size` in the leaves not holding the start resource and so skips the ids continuing the start id with a character below its size byte, which are due on the page. With leaves returning critical ids in id order, the seek to the start id is right for every id, and the hash of the start resource isn't needed.
* **Keep the lookup of the start resource (chosen)** as an existence guard, although the leaves no longer need its hash, instead of dropping it. Dropping it would save at most one seek per clause and page, and with the resource handle cache usually nothing, because the resource handle mapper looks up the same resource handle for the first result of the page. Keeping it keeps today's contract: a token scan returns nothing if the start resource doesn't exist, like the value scans, instead of the entries at or after the start id.
* **Priority queue for unions (chosen)** instead of a balanced tree of binary union cursors. Both cost about `log2 n` comparisons per result, so the queue isn't faster. It's simpler: one cursor instead of `n - 1`, `advance` touches only the children behind the target without state to keep in sync across levels, and exhausted children are dropped without restructuring. It's also the structure of Lucene's disjunctions. A tree of binary union cursors could advance as well, and would be an adequate alternative.
* **A heap inside the union cursor (chosen)** instead of one of a library, because no library in the db module offers what the union needs. `java.util.PriorityQueue` has no operation re-sifting a changed top and would need a wrapper object per child to cache its id. Lucene's `PriorityQueue` has `updateTop`, but `lucene-core` isn't a dependency of the db module and is too large to add for a heap of about 50 lines. Guava's `MinMaxPriorityQueue` is double-ended and has no `updateTop` either, and fastutil isn't a dependency.
* **A heap in parallel arrays with cached ids (chosen)** instead of an array of entry objects or a tree of node objects. It needs no allocation per child, keeps the top levels in nearby slots and compares cached ids while sifting, without calling `current()` through the interface. Re-sifting a changed top in one pass is what Lucene's disjunctions do with `updateTop`.
* **Sequential skips before seeking (chosen)**, with a fixed limit of 8 like RocksDB, instead of a cost model per leaf. The leaves don't know how dense their ids are, and a constant is easy to test and to tune with the benchmarks.
* **The name `advance` (chosen)**, as in Lucene's `DocIdSetIterator`, instead of `seek` as in the leapfrog triejoin paper. A seek of a kv iterator, `kv/seek!`, moves to its target in either direction, while `advance` only moves forward and does nothing if the cursor is already at or past the target. Keeping `seek` for the kv iterators makes the difference visible: a leaf advances with a few `next` calls or a seek.
* **All producers and the removal of iterators in step 1 (chosen)**, and only the query plan in step 2. Migrating the value range leaves first and the other producers later would need an adapter from iterators to cursors in between, and two ways of merging side by side. The query plan is a change of another kind: it decides between strategies and needs measurements, while step 1 returns the same results as today and can be checked against a model.
* **Step 1 advances already (chosen).** The leaves of step 1 seek when they advance, so that the intersection leapfrogs from the start, and the benchmarks of step 1 show whether seeking pays off before step 2 changes the query plan. The alternative of plain stepping in step 1 would make step 1 a pure refactoring, but leave its benefit unmeasured.
* **Close all children when the union closes (chosen)** instead of closing a child as soon as it's exhausted. The iterator pool of a snapshot keeps an iterator that is given back open until the snapshot closes. So closing a child early frees no native memory and doesn't lower the number of open iterators, which peaks when the union opens. It would only let a later borrow on the same thread reuse the iterator, and a tree of cursors opens all its leaves at once. Closing every cursor once, at the end, is the simpler contract, and it matters, because an iterator may be given back to its pool only once.
* **Return critical ids in id order in the leaves (chosen)** instead of the alternatives below. It's the only one that keeps searches with critical ids working without a migration, and it costs lookups and seeks only where ids share their first 45 characters or more.
  * *Detect and fail.* A leaf that only detects displaced ids and fails needs the same examination of candidates, because the keys of a displaced id come late: an intersection can end, and a page can be full, before a leaf reads them, so comparing each key with the one before detects nothing in time. It would save no lookup, and it would fail plain scans, `_revinclude` and the referential integrity check of deletes, which return the right resources today.
  * *Ignore #4791.* Intersections keep losing resources and unions keep repeating them, silently.
  * *Compare ids as the keys order them.* The order of the keys depends on the hash prefixes where a continuation starts with the character of the size byte, so two leaves can order the same two ids differently, and no comparator fits all leaves.
  * *Change the key layout,* so that the keys sort by id, the second fix #4791 names. It removes the problem at its root, but needs a migration of both indices of every database, also of the ones without critical ids.
* **The current version only for displaced ids (chosen)** instead of collecting all their versions. The other keys of a displaced id lie among the keys of the ids continuing it, so collecting them means reading an unbounded number of keys before the leaf can return the id. One lookup and one seek find the only version that can become a result.
* **Lookup of the resource handle before the seek (chosen)** instead of seeking to `d | size(d)` in the range and reading on until a key of the candidate `d` shows up. That read is unbounded as well, because the keys of ids continuing `d` with the character of its size byte lie between its keys. The lookup costs one seek in the ResourceAsOf index or a hit in the resource handle cache, and no seek in the range if the resource doesn't exist.
* **Lookups for long ids with shared prefixes (chosen)** instead of a marker per type telling the leaves whether the type holds a critical id. The marker would spare the lookups in databases without critical ids, but it's persisted state the transaction indexer has to maintain, and existing databases would have to scan their ids once to set it. The lookups cost at most about one per ten ids, each a seek next to the one the resource handle mapper does for every result anyway.
* **Fail as a safeguard only (chosen).** The fault isn't part of how critical ids are handled. It's the check that the rules account for every key a leaf skips, so that a gap in them, or a broken key, stops the search instead of changing its results. The fault, status 500, says that the server can't answer, not that the request was wrong.

## Prior Art

* **Leapfrog Triejoin** (Veldhuizen, "Leapfrog Triejoin: A Simple, Worst-Case Optimal Join Algorithm", ICDT 2014) intersects sorted iterators with `key`, `next`, `seek` and `atEnd` by seeking each iterator to the largest current key of the others. The intersection cursor is the unary case of it, the leapfrog join. The interface is the same as the cursor interface of this design, with `advance` for its forward-only `seek`.
* **XTDB 1.x** implements worst-case optimal joins with leapfrog over RocksDB in Clojure. Its index protocol has `seek-values` and `next-values` and works on keys of RocksDB indices like the leaves here.
* **Lucene** iterates postings with `DocIdSetIterator`, which has `docID()`, `nextDoc()` and `advance(target)`, with `NO_MORE_DOCS` for the end, matching `current`, `next` and `advance`. Its `ConjunctionDISI` leads with the iterator of the lowest cost and advances the others to its doc, and its disjunctions keep their sub-iterators in a priority queue by doc id, the `DisiPriorityQueue`, and advance only the ones behind the target.
* **RocksDB** steps up to `max_sequential_skip_in_iterations` (default 8) entries over hidden versions before it reseeks, for the same reason the leaves step before they seek.
* **next.jdbc** returns from `plan` a reducible that opens the connection and the result set inside `reduce` and closes them before `reduce` returns, so that no result set escapes. Cursor collections follow this pattern.

## Open Questions

* **Rule for intersecting large clauses (step 2).** Advancing a union costs one seek per child behind the target. For a large value set with many present values and dense candidates, matching can still be cheaper. The rule could compare the estimated scan size of the lead with the number of children of the large clause, but needs measurements.

## Future Work

* **Bounded union.** A union of a pool of K leaves and buffered reads for the other values (approach 4 of the token value prescan design) bounds the RocksDB iterators of a clause by a constant. It's another cursor and fits in without changes to its consumers.
* **Matchers of large value sets.** The matcher of a token clause seeks once per requested value per candidate. Walking the keys of the candidate for the search param once and looking up their values in a hash set would make matching independent of the number of requested values. That's useful independent of this design for clauses that stay matchers.
* **Compartment queries with matchers.** Compartment queries intersect only clauses supported by the compartment index. With leaves that advance, the type index could take part in their intersection as well.
* **Ids of fixed length.** With the ids of fixed length of v2, no id continues another one, so no id is displaced, and the rules for critical ids go away.

## Verification

* **Property tests of the combinators.** On random sorted vectors of index handles with random hashes and shared ids, the union and intersection cursors return the same index handles in the same order as a model merging the vectors into a sorted map by id, which drops ids whose intersection has no hashes, and which `coll/union` also matches before it's removed, for 0 to 20 children, nested in random trees of unions and intersections. Random `advance` calls interleaved with `next` reach the same positions as stepping.
* **Property tests of the leaves.** On a database with random resources and index entries of both indices, with several versions per id, other values, other types and compartments, a value range leaf returns the same index handles as a model grouping the keys of the range by id, without start id, and with a start id as well, starting at the start id, and random advances reach the positions stepping reaches. The generated ids have at most 44 characters, so that no id has a candidate.
* **Property tests of critical ids.** On ranges with ids of 44 to 64 characters continuing each other, with characters below, equal to and above the size bytes, several versions per id, hash prefixes below, around and above the size bytes, and resources that don't exist at the `t` of the database, the resource handles of a value range leaf equal a model sorting the resources whose current version matches by id. The same holds for unions, intersections and random trees of both, without start id, from every result as start id, with random advances on a single leaf, and with `max-sequential-skips` of 0, 1 and 8. No run fails with the fault. Each leaf returns its ids strictly increasing.
* **Tests of #4791.** The three queries of #4791 return the results the issue expects, for hash prefixes of `S` sorting low and high, in type queries and with the same data in compartment queries, and every page starting at one of their results returns the rest. The corner cases "Displaced id in an intersection" and "Page starting at a critical id" return the results stated there. The tests of #4792 still pass. `d/rev-include`, the referential integrity check of deletes and the expansion of patient purges return the same resources as before for these ids.
* **Cost tests of critical ids.** With a database counting the lookups of resource handles and the seeks of its kv iterators, a value range leaf over ids of up to 44 characters, and one over random ids of 64 characters, looks up no resource handle and seeks only in `advance` and once at its start, also with a start id and whether it holds the start resource or not.
* **Safeguard test.** A range holding a key with a wrong size byte, which reads as an id the leaf has passed without examining it, makes the reduce fail with the fault naming both ids, in a search with status 500, and makes a transaction reading the range fail.
* **Property tests of the other leaves.** The ids, list item and filtered type list leaves return the same index handles as today's collections of `_id`, `_list` and `near`, with and without start id, and random advances reach the positions stepping reaches.
* **Close tests.** With a kv store counting open iterators, every reduce closes all iterators: when the cursor ends, when the reducing function returns `reduced`, when it throws and when opening a child throws. Every iterator is given back to its pool exactly once, also the ones of children exhausted before the union ends.
* **Advance tests.** With a kv store counting seeks and nexts, the intersection of a leaf of 10 ids with one of 100,000 reads at most about 10 × (8 + 1) keys from the larger leaf and seeks at most 10 times in it.
* **Existing tests.** The search tests of the db module and the API tests of the interaction module pass unchanged, including the test that a token scan returns nothing if the start resource doesn't exist. The only tests that change are the ones named in "Removal of Iterators" and "Index Handles Without Hashes": the ones calling `seq`, `empty?` or `.iterator()` on a collection, and the ones building an index handle without hashes.
* **Tests of `Sequential`.** `sequential?` is true for the cursor collections, for the kv collections of `blaze.db.impl.iterators` and for the results of `d/type-list`, `d/system-list`, `d/type-query` and the history functions, and none of them is `Iterable`.
* **Performance.** The tests of `docs/performance/fhir-search.md` are run before and after each step on the 1M dataset. Step 1 must show no regression in "Simple Code Search", "Multiple Codes Search", "Multiple Codes Search – ValueSet" and "Multiple Search Parameter Search", and should show fewer key reads in "Multiple Search Parameter Search", "Code and Patient Search" and "Multiple Codes and Patient Search" where clauses of different sizes are intersected. Step 2 should cut the times of "Multiple Codes and Patient Search" with 1k and 10k codes, which take 1.61 s and 25.99 s for counting on A5N46 today. The results are added to the tables.
* **Native memory.** `blaze_rocksdb_iterators_created_total{name="index"}` grows by no more than today per query, and the reproduction of #4857 shows no higher peak RSS than after its fix.
