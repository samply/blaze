# Prescan of the Values of Token Search Params

- Start Date: 2026-12-07
- Status: Accepted
- Updated By: [Cursors Inside the Collections of Ordered Index Handles](2026-12-09-index-handle-cursors-design.md) in "Terms", "Goals", "Prescan", "Union" and "Laziness"
- Issues: #4857

## Summary

A token clause with several search values, like `Condition?code:in=…` with a value set of 100,000 codes, returns the union by id of the index handles of all its values. Today this union opens one RocksDB iterator for every value at once, also for the values without any entry in the index, which costs gigabytes of native memory for large value sets. Before the union, a prescan with a single iterator finds the values with entries in the index, at or after the start resource when paging, walking the sorted values in key order and skipping the ones without entries. The union then opens one iterator per present value only, as it does today for all values. The results, their order by id and paging stay the same.

## Motivation

`Condition?code:in=http://fhir.org/VCL?v1=(http://snomed.info/sct)concept<<64572001` expands a value set of about 100,000 SNOMED CT codes into the compiled values of one token clause. `blaze.db.impl.search-param.token/ordered-index-handles` returns the union by id of the index handles of each value with `u/union-index-handles`. It builds a balanced tree of `UnionIterator`s whose constructors call `.iterator()` on their children, and every leaf creates and seeks its RocksDB iterator in `.iterator()`. So all 100,000 RocksDB iterators are open before the first index handle is returned and stay open until the end of the request, also the ones of values without entries.

In the reproduction of #4857 with the `synthea-1000` data, where 100 of the 100,000 codes are present, one request adds 1.4 to 2.2 GiB of native memory, about 14 to 22 KiB per iterator. A RocksDB iterator holds an arena and one child iterator for each memtable, each L0 file and each non-empty level, so its size depends on the shape of the LSM tree and no setting bounds it. The memory grows linearly with the number of values and with the number of concurrent requests. In CI, the kernel OOM killer kills the data server in the step `Download All Disease Condition Resources` of the job `integration-test-extern-terminology` in about 5 % of the runs.

A database uses only a small part of the codes of large value sets like the one above. So most of the iterators scan nothing.

The same union serves chained search params with at most 10,000 targets, which pass the targets as values to the reference search param, and compartment queries, which scan the CompartmentSearchParamValueResource index the same way.

### Terms

* A **value** is one compiled value of a token clause: a 4-byte hash or, for literal references, a tid followed by an id.
* The **prefix** of a scan is `c-hash | tid` in the SearchParamValueResource index and `co-c-hash | co-res-id 0x00 | c-hash | tid` in the CompartmentSearchParamValueResource index.
* The **range** of a value is the key range of the index holding its entries: the keys starting with the prefix, the value and a null byte.
* The **target key** of a value is the start of its range on the first page of a search. On a page with a start id, it's `prefix | value 0x00 | start-id | size`, where `size` is the byte holding the length of the start id.
* A value is **present** if its range holds a key at or after its target key.

### Goals

* A token clause with several values opens one RocksDB iterator per present value and one for the prescan, not one per value.
* The seeks of the prescan are bounded by the values the index holds for the search param and type, not by the requested values: at most two per requested value with entries, one per other value with entries and one more.
* On a page with a start id, values without entries at or after the start resource open no iterator.
* The union returns the same index handles in the same order as today, with and without a start id, in type, compartment and chained queries, and is reducible and iterable as today.

### Non-Goals

* No bound on the iterators of a clause independent of the data. A database using 20,000 codes of a value set still opens 20,000 iterators for it (see Drawbacks and Future Work).
* No limit on the number of values a value set may expand to. It would reject queries that work today.
* No change to the union itself, to `blaze.coll`, `UnionIterator` and `IntersectionIterator`.
* No change to the value scan search params, the list and near search params and the disjunctions of compartment queries.
* No change to the index structure.
* No fix of #4791. The prescan compares keys only by their bytes and drops only scans that return nothing, so the union returns the same index handles as today, including the order of #4791 for ids of 45, 46 or 48 to 57 characters.

## Usage

Clients observe no change: the results, their order and the paging links stay the same, and no page under `docs/api/` changes. Operators see the native memory of searches with large value sets drop, and `blaze_rocksdb_iterators_created_total{name="index"}` grow by the number of present values plus one per token clause instead of by the number of its values. No setting is added.

## Design

### Scope

`token/ordered-index-handles` prescans the values if there are two or more, in the SearchParamValueResource index of type queries and in the CompartmentSearchParamValueResource index of compartment queries. This covers token, reference and uri search params, identifier search params, composite token-token search params and chained search params with at most 10,000 targets, which all go through it. A single value keeps the plain scan.

### Value Order

The prescan sorts the values by their unsigned bytes. They are distinct already, because compiling the values of a clause removes duplicates (#4870). This is the order of their ranges in the index, because no value followed by a null byte is a prefix of another value: hashes have a fixed size, and the ids of literal references contain no null byte. So the ranges of the values are disjoint, and every key with the prefix lies in the range of at most one value. The prescan doesn't decode keys. It compares a key with the ends of the ranges of the sorted values, walking them forward from the current one, so that it compares each value at most a few times over the whole prescan.

### Prescan

The prescan uses one iterator. It seeks to the target key of the first value and then repeats:

1. If the current key doesn't start with the prefix, the prescan ends.
2. The prescan walks forward to the first remaining value whose range ends after the current key. If there is none, the prescan ends.
3. If the current key lies in the range of a requested value and at or after its target key, the value is present. The prescan seeks to the target key of the next requested value.
4. If the current key lies in the range of a requested value but before its target key, the prescan seeks to that target key.
5. Otherwise, the current key lies in the range of a value not requested, and the prescan seeks to the target key of the next requested value after it.

On the first page, every key of a range lies at or after its target key, so step 4 never happens. With a start id, a seek ending in the range of a later value usually lands on its first key, whose id comes before the start id, and step 4 costs one more seek. Every seek but the last lands in the range of a value with entries. A requested value is landed in at most twice, at its first key and at its target key, and a value not requested at most once, because the next seek goes beyond its range. So the prescan does at most two seeks per requested value with entries, one per other value with entries and one more. The requested values without entries cost only comparisons. It reads one key per seek and closes its iterator before the union opens any.

The target key holds the start id and its size byte, but not the hash prefix of the current version of the start resource. That is enough to decide whether the scan of a value in the union returns anything. The scan starts at the key of that version if it exists, and at the first key after `value 0x00 | start-id | size` otherwise:

* If the key of the version exists, it lies in the range at or after the target key, and the scan isn't empty.
* Otherwise, the scan starts at the target key and finds a key exactly if the range holds one at or after it.

So the hash prefix only decides where a scan starts, not whether it's empty. The keys of the start id and of longer ids continuing it with the character of its size byte all start with the target key, so the prescan doesn't depend on how they sort among each other (#4791).

### Union

The present values are passed to the union of today: one scan per value with `index-handles-full-value` or `c-sp-vr/index-handles`, with the start id and the hash of the current version of the start resource when paging, combined by `u/union-index-handles`. A union over a subset of the values that leaves out only values whose scans are empty returns the same index handles as the union over all values, so the results, their order and the paging stay the same.

If no value is present, the clause returns an empty collection. If one value is present, it returns the plain scan of that value.

### Laziness

The prescan runs when the collection is reduced or iterated, not when it's created, because query plans create the collections of their clauses before they decide to consume them. It runs only once per collection, even if the collection is reduced or iterated several times. Each page of a search creates its own collection, so it prescans once.

## Drawbacks

* The iterators of a clause are bounded by the present values, not by a constant. A large database using 20,000 codes of a value set opens 20,000 iterators for it, at 14 to 22 KiB each about 300 to 450 MiB. Chained search params with up to 10,000 targets referenced by many resources keep up to 10,000 iterators.
* Every page and every count pays the prescan. For few values, like `code=a,b`, that adds a few seeks to the scans of the union. For many values, its seeks grow with the values the index holds for the search param, which are usually far fewer than the values of a large value set.
* Every page sorts all values of the clause again, also the values without entries, and compiles them again before. For the about 100k codes of the CI step, that's the biggest cost of a download: on A5N46, a page spends about 9 ms compiling the query and about 19 ms prescanning, most of it sorting the values. So the download of the 100k test reaches 32.5 k resources per second, while the one of the 10k test reaches 137 k (see Future Work).

## Alternatives

### Approaches

1. **Prescan the present values and union them with today's union (chosen).** It removes the cost of the values without entries, which dominates for large value sets, with a small change: one function finding the present values, and the existing union.
2. **Open iterators lazily and close them when their scan ends.** The tree of `UnionIterator`s would create a child iterator on its first `hasNext` and close it when it runs out, so only the iterators of present values stay open. But every request still creates and seeks one iterator per value, 100,000 per page, and it changes `blaze.coll`, which all other unions and intersections use.
3. **Merge all values with one iterator.** The native memory is one iterator per clause. But a seek costs much more than a `next()`, and the ids of different values interleave, so nearly every index handle needs a seek. Counting millions of matches would become much slower than today.
4. **Merge with a pool of K iterators and buffers of index handles.** The values with the most entries own an iterator and are read with `next()`, the others share one iterator and read buffers of growing size with one seek each. That bounds the iterators by a constant, but needs a pool, buffers, a budget for their heap, and a rule assigning iterators by the handles consumed. Approach 1 fixes the case of #4857 with a fraction of that complexity.
5. **Scan token values with the value scan of #4778.** The value scan scans the ranges of the values in index order and outputs each version only at its first value. It opens one iterator per range at a time, so its memory is bounded, but it has three problems for token search params:
   * Its results are ordered by value, not by id. Token clauses are the main source of index handles ordered by id. Without them, queries like `Condition?code:in=…&patient=X` and compartment queries couldn't intersect their clauses and would scan one and match the others.
   * It decides with one seek in the ResourceSearchParamValue index per entry whether the entry holds the first value of its version. Token search params never skip that walk, because a coding has up to three entries and a CodeableConcept often has several codings, like a SNOMED CT and an ICD-10-GM code both in the value set. The ordered union removes duplicates for free, where the ids of the scans meet.
   * It still creates and seeks one iterator per value.
6. **Materialize the ids of all values and sort them.** One sequential scan per value and a sort by id. The heap grows with the number of matches, which the scans must not do.
7. **Limit the number of codes a value set may expand to in a search.** Simple, but it rejects queries that work today and doesn't bound the memory below the limit.

### Decisions

* The prescan runs for all token clauses with two or more values (chosen), not only above a threshold. Its cost for few values is a few seeks, and one rule is simpler to test and to reason about.
* The prescan uses the start id and its size byte (chosen) instead of ignoring the start id. Ignoring it has the same bound of seeks for the prescan, but the union then also seeks in the values whose entries all come before the start resource and keeps an iterator for each of them. The further a download gets, the more values have no entries left. The prescan doesn't need the hash prefix of the start resource (see Prescan).

## Prior Art

Lucene answers a query for a set of terms, its `TermInSetQuery`, per segment of its index. It first finds the query terms present in the segment by walking them in sorted order against the term dictionary, seeking from term to term. The prescan walks the values the same way.

With at most 16 present terms, Lucene merges the postings of the terms in a disjunction by doc id, like the union of this design. With more, its default rewrite `CONSTANT_SCORE_BLENDED_REWRITE` keeps the postings of at most 16 terms with more than 512 documents, the ones with the highest document frequency, in the disjunction. It reads the postings of all other terms right away into a set of doc ids, which becomes a bit set over the documents of the segment once it holds more than 1/128 of them, and adds that set to the disjunction.

This corresponds to approach 4 of the alternatives. Two properties make it simple in Lucene: the term dictionary holds the exact document frequency of every term, so choosing the largest terms is free, and doc ids are dense integers per segment, so a bit set of the remaining documents has a small fixed size. Blaze has neither: it knows no number of entries per value, and its ids are strings without a dense integer space.

## Future Work

* **Bounded iterators.** If databases use many codes of large value sets, approach 4 bounds the iterators of a clause by a constant. It can build on the prescan, which already finds the present values.
* **Reducible collections with cursors inside.** The collections of ordered index handles stay reducible from the outside, but are built inside from cursors with `current`, `next`, `seek(id)` and `close`, which never leave the db module. Intersections can then skip ahead with `seek(id)`, like a leapfrog join, and the index collections no longer need to be iterable. This needs its own design.
* **Reuse across pages.** The pages of a search could reuse the compiled and sorted values of a clause instead of compiling and sorting them again on every page.
* **Value scan.** The value scan opens one iterator per interval of its ranges. It could share one iterator across its intervals and skip intervals without entries like the prescan.

## Verification

* A property test compares the present values of the prescan with the values whose scans return any index handle, with and without a start id, on both indices, on random data: random values, some without entries, entries of other types or compartments, ids shared by several values, several versions per id and random start ids, also start ids of 45, 46 or 48 to 57 characters with a longer id continuing them with the character of their size byte. Because a union leaving out only empty scans returns the same index handles in the same order (see Union), this shows that the results and their order stay the same.
* A test with a key-value store that counts iterators and seeks shows one iterator per present value plus one for the prescan, at most two seeks per requested value with entries, one per other value with entries and one more in the prescan, and no iterator on a later page for a value whose entries all come before the start resource.
* The CI step `Download All Disease Condition Resources` of the job `integration-test-extern-terminology` passes repeatedly.
* The reproduction of #4857 shows the peak RSS of `Condition?code:in=…&_summary=count` close to the idle RSS, and a duration no longer than today.
* The section "Multiple Codes Search – ValueSet" of `docs/performance/fhir-search.md` gets tests of Conditions with the about 10k SNOMED CT codes of `(http://snomed.info/sct)concept<<128139000` and the about 100k SNOMED CT codes of `(http://snomed.info/sct)concept<<64572001`, the value set of the CI step. Their results after the change on the 1M dataset are added to the tables. Before the change, the 100k test took 55.89 s for counting and 6,342.55 s for downloading on A5N46, after it 2.19 s and 248.12 s. The tests with 10 and 100 codes don't get slower.
