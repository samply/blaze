# Matching Search Param Values With One Seek per Version

- Start Date: 2026-12-13
- Status: Accepted
- Issues: #4912

## Summary

The exact-match matchers of the ResourceSearchParamValue index seek once per requested value for each candidate version until one value matches. With two or more requested values, they walk instead: they seek once to the keys of the version on the search param and look the value of each key up in the requested values, which are sorted once when the clause is compiled. A candidate then costs one seek and a few nexts, whatever the number of requested values, also if it matches none of them. With a single requested value, the matcher keeps seeking, because one seek to the exact key is cheaper than a walk. Results stay the same.

## Motivation

A clause that isn't scanned is matched per candidate with the ResourceSearchParamValue index, whose keys are `tid | id 0x00 | hash-prefix | c-hash | value`, so that the values of one version on one search param lie next to each other, ordered by value. The exact-match matchers `r-sp-v/value-equals-filter` (on resource handles) and `r-sp-v/single-version-id-value-equals-filter` (on single version ids) are built on `i/seek-key-filter`: for each requested value, in request order, they seek to the key of the version with that value and stop at the first one that exists.

A candidate costs as many seeks as requested values up to the first one it has. A candidate without any of them costs one seek per requested value, also for the values no resource has. That makes matching expensive for large value sets:

* `code:in` with a value set of thousands of codes, a token clause with many codes, or a reference clause with many targets, matched in a type query because another clause is scanned, in a compartment query or in a query with a sort clause.
* The `medication` references of CQL queries (`d/compile-type-matcher` in `blaze.elm.compiler.queries`), which match resources against the references of all Medications with a code, which can be many.
* The first-target rule of chained search params, which matches the targets with the matcher of the inner search param.

In the measurements done for #4901, matching a clause of 500 codes cost about 240 to 250 seeks per candidate and was 25 to 60 times slower than intersecting it. But the intersection is no alternative for most of these cases: compartment queries, queries with a sort clause, the CQL engine and the first-target rule match, with no intersection to fall back on, and type queries match the clauses they don't scan. In addition, the intersection doesn't make each candidate cheaper in RocksDB, where an advance to a distant id costs a seek like the matcher, and in counting it runs on one thread while the matcher runs in chunks in parallel. A matcher whose cost doesn't grow with the number of requested values helps all of these cases and leaves the plan decision of #4901 to be made on its numbers.

### Goals

* With two or more requested values, an exact-match matcher costs one seek per candidate version and at most as many nexts as the version has values on the search param.
* With one requested value, it costs one seek per candidate version, as today.
* The matchers return the same results as today, on resource handles and on single version ids, for all search params using them.
* No allocation per key read.

### Non-Goals

* No change of the prefix matchers (`r-sp-v/value-prefix-filter` and its single version id twin), which match values starting with a requested prefix and can't look values up in a set of exact values.
* No change of the query plan. Which clauses are intersected and which are matched is the subject of #4901, decided after this change.
* No change of the index.

## Design

### Strategy by Number of Values

The matcher chooses its strategy once, when it's created, from the number of distinct requested values n:

* **n = 1:** it seeks to `prefix | value` of each candidate version and checks that the key equals it, like today.
* **n ≥ 2:** it walks, as described below.

The threshold follows the measurements below: with one value, a walk over the values of a version costs up to about 2.4 times a seek; with two values, it's faster than seeking for resources with one coding on the search param and about even for resources with three codings; from three values on, it's faster by a factor that grows with n.

### Walk

For each candidate version, the matcher:

1. seeks to the prefix `tid | id 0x00 | hash-prefix | c-hash` of the version on the search param,
2. reads the current key; if it doesn't start with the prefix, the version has no value on the search param and doesn't match,
3. looks the value of the key, the bytes after the prefix, up in the requested values; if it's one of them, the version matches,
4. stops without a match if the value is greater than the greatest requested value, because the following values of the version are greater as well,
5. otherwise moves to the next key and goes on with step 2.

A version without values on the search param costs one seek and no next. A version matching the smallest of its values costs one seek and no next. Otherwise the walk costs at most as many nexts as the version has values on the search param that are less than or equal to the greatest requested value. For a token search param, these are about three keys per coding (code, system and system with code).

### Lookup of Values

The requested values are sorted by unsigned byte order, the order of the keys (see "Sorting Once per Clause"). The value of a key is looked up by binary search, comparing the bytes of the key after the prefix with the requested values in place, without copying them. Values of different lengths, like the four-byte hashes of codes and the tid and id of references on one reference search param, compare correctly, because unsigned byte comparison is the order of the keys. The greatest requested value is the last one of the sorted values.

A value matches only if it equals a requested value in length and bytes, like today's `key-equals-target?`, so that a reference to an id doesn't match references to longer ids continuing it.

### Sorting Once per Clause

The values of a clause are compiled once, when the query is compiled. A compiled query uses its matchers more often than that: it creates them once per page in the mapping of index handles to resource handles, and counting instantiates their transducers once per chunk. Sorting the values in a matcher would cost n log n comparisons each time it's done there, about 130,000 for a value set of 10,000 codes.

So the compiled values of the search params using the exact-match matchers (token, identifier and composite token-token search params) are sorted by unsigned byte order once, when the clause is compiled, and the matcher takes them as they are. The natural order of the compiled values, `blaze.ByteString.compareTo`, is already the unsigned byte order. Other search params keep their compiled values in the order of their first occurrence, as `search-param/compile-values` returns them, because their compiled values aren't byte strings, like the ranges of date search params.

The implementation has to verify that nothing using the compiled values of these search params depends on the order of the request. The ordered index handles of a token clause are a union by id, and the estimated scan size is a sum, which don't. A matcher with a single value has only one order.

#### Sorted Values as a Precondition

The prescan of #4857, which sorts the values each time it runs today, uses the sorted values as they are and no longer sorts them. So sorted values become a precondition of both the prescan and the exact-match matchers, not an assumption, and every caller has to pass them sorted:

* Type and compartment queries pass the compiled values of their clauses, which are sorted when the clause is compiled.
* Composite token-token search params pass their own compiled values through the same functions of the token search params, sorted the same way.
* Chained search params don't pass compiled values of the query to the reference search param. They build the reference values of the targets the inner clause finds when the query runs (`compiled-ref-values`), in the order of that scan, and pass them to the ordered index handles of the reference search param, which run the prescan. They sort these reference values, at most 10,000 per execution, before they pass them on. That costs what the prescan spends on sorting them today.

The specs of the functions taking these values, the prescan, the ordered index handles of token search params and the exact-match matchers, require them to be sorted by unsigned byte order and without duplicates. A caller passing unsorted values then fails a test with spec instrumentation, instead of making the prescan skip present values or the matcher miss matches silently.

### Users

The change is inside `r-sp-v/value-equals-filter` and `r-sp-v/single-version-id-value-equals-filter`, so all their users get it without changes: the token search params (`SearchParamToken` with all its modifiers, such as `:in` after expansion, type modifiers and `:below` of canonicals, and `SearchParamTokenIdentifier`) and the composite token-token search params. Through them it applies to:

* the matched clauses of type queries, in paging, counting and queries with a sort clause,
* the clauses of compartment queries that aren't scanned,
* the first-target rule of chained search params,
* `d/compile-type-matcher` and `d/matches?`, which the CQL engine uses.

The postprocessing of matches, such as the version check of canonical references or the check of identifiers, stays as it is and runs after the matcher.

### Iterators

Like today, a matcher transducer creates one iterator of the ResourceSearchParamValue index when it's initialized and closes it when it's completed. Seeking and walking use the same iterator.

### Measurements

The measurements were done on a RocksDB index in a development container with four cores, compacted and fully cached, on 200,000 Condition versions of synthetic data with one coding each and on 100,000 with three codings each, comparing a prototype of the walk with today's seeks (`bench_threshold.clj`, not committed). The requested values were n random codes of the data in random order (all present), half of them replaced by codes no resource has (half present) or only such codes (none present). Both matchers found the same versions in all cases. The table shows the time of the walk relative to seeking, over two rounds.

With one coding per Condition (three keys per version on `code`):

|   n | all present | half present | none present | seeks per version (seek) | nexts per version (walk) |
|----:|------------:|-------------:|-------------:|-------------------------:|-------------------------:|
|   1 |   1.46–1.96 |    0.65–1.05 |    0.82–0.87 |                        1 |                  0.1–2.8 |
|   2 |   0.70–0.71 |    0.48–0.54 |    0.86–1.00 |                        2 |                  0.7–2.6 |
|   3 |   0.49–0.60 |    0.47–0.54 |    0.45–0.60 |                        3 |                  2.6–3.0 |
|   4 |   0.38–0.39 |    0.41–0.50 |    0.34–0.42 |                        4 |                  2.6–3.0 |
|   8 |        0.19 |         0.29 |         0.21 |                        8 |                  2.7–3.0 |
|  16 |        0.13 |         0.12 |         0.11 |                       16 |                  2.6–3.0 |
|  64 |        0.02 |         0.03 |         0.03 |                    61–64 |                  2.7–3.0 |
| 500 |        0.01 |         0.00 |         0.00 |                  262–500 |                  1.0–3.0 |

With three codings per Condition (about nine keys per version on `code`):

|   n | all present | half present | none present | seeks per version (seek) | nexts per version (walk) |
|----:|------------:|-------------:|-------------:|-------------------------:|-------------------------:|
|   1 |   2.23–2.36 |    0.85–1.04 |    0.87–1.05 |                        1 |                     0.3–6.3 |
|   2 |   0.97–1.00 |         0.73 |    1.12–1.15 |                        2 |                     2.1–5.7 |
|   3 |   0.84–0.89 |    0.78–0.79 |    0.79–0.88 |                        3 |                     5.7–6.9 |
|   4 |   0.64–0.66 |    0.53–0.56 |    0.59–0.62 |                        4 |                     5.7–6.9 |
|   8 |   0.30–0.32 |         0.36 |    0.31–0.36 |                        8 |                     6.0–6.9 |
|  16 |   0.17–0.20 |         0.16 |    0.16–0.20 |                       16 |                     5.7–6.9 |
|  64 |   0.04–0.05 |    0.05–0.06 |    0.04–0.05 |                    55–64 |                     5.3–6.9 |
| 500 |        0.01 |         0.01 |         0.01 |                  136–500 |                     1.0–6.9 |

With more values per version, a walk reads more keys, so that two requested values are about even with seeking (0.73 to 1.15), while three or more are still faster. The threshold of two favours the common case of resources with one coding on the search param, where two values cost 30 to 50 % less with walking, and costs at most about 15 % with three codings.

A seek cost about five nexts in these measurements. Profiles on A5N46 and LEA79 showed about six to seven, which makes walking relatively cheaper there.

## Drawbacks

* A matcher with two requested values walks all values of a version up to the greater requested value. For versions with many values on the search param, like resources with many codings, that can cost more than the two seeks it replaces: up to about 15 % more with three codings in the measurements.
* The two strategies are two code paths with a threshold that is a measured constant, not derived from the data.
* The compiled values of token, identifier and composite token-token search params are sorted, while the ones of the other search params keep the order of the request, so that the order of compiled values depends on the search param.
* Binary search costs about log₂ n byte comparisons per key read, about 14 for 10,000 values, where a hash set would cost one hash and one comparison. The measurements show no growth of the cost per version from 8 to 500 values.

## Alternatives

1. **Walk for n ≥ 2, seek for n = 1 (chosen).** It removes the growth with n, keeps the single value case as cheap as today and needs only the number of requested values to decide.
2. **Always walk.** Simpler, but up to 2 times slower for single values, which are the most common clauses, like `status=final`.
3. **Always seek, but only the values present for the type**, found with the prescan of #4857. It bounds the seeks by the present values instead of the requested ones, but that is still hundreds of seeks per candidate for large value sets with many present values, and it costs a prescan per matcher.
4. **Decide per version.** Seek while the number of requested values not yet tried is small, walk otherwise, or step a few keys before seeking, like the leaves of the cursors. It can't know the number of values of a version before reading them, so it would guess as well, with more state.

### Decisions

* **Sorted values with binary search (chosen)** instead of a hash set. A hash set needs the value of each key as an object to hash and compare, which means an allocation per key read or a hash table of its own over byte ranges. Binary search compares the bytes of the key in place, works for values of any length and provides the greatest value for the early stop. Built once per clause, both are equally cheap to create, so that doesn't decide between them. For token values, which are all four-byte hashes, a hash set of ints without objects would be possible later if a profile shows the binary search.
* **Sorting when the clause is compiled (chosen)** instead of when the matcher is created, which happens once per page.
* **Stop past the greatest requested value (chosen).** The values of a version are ordered, so the rest can't match. It makes a walk without match cost no next if all values of the version are greater than the requested ones.
* **Threshold on the number of distinct values (chosen),** counted after the compilation of the values, which already removes duplicates.

## Verification

* **Equivalence tests.** On random data with several versions per resource, several codings per resource, references to ids of different length continuing each other, and values of different lengths on one search param, the walking matcher keeps the same resource handles and single version ids as seeking per value, for one, two and many requested values, with present and absent values.
* **Order of compiled values.** The compiled values of token, identifier and composite token-token clauses are sorted by unsigned byte order, with duplicates removed, whatever the order of the request, and searches return the same results and pages for any order of the requested values.
* **Precondition of sorted values.** The prescan no longer sorts. Chained searches with targets whose reference values come out of the inner scan unsorted return the same results as before. The specs of the prescan, of the ordered index handles of token search params and of the exact-match matchers reject unsorted values.
* **Cost tests.** With a snapshot counting seeks, a matcher with two or more requested values seeks once per candidate version, and one with a single requested value seeks once per candidate version as well.
* **Existing tests.** The search tests of the db module, the API tests of the interaction module and the tests of the CQL engine pass unchanged.
* **Benchmarks.** The sections "Medication" and "Medication Ten" of `docs/performance/cql.md`, which match many `medication` references per candidate, should get faster. The sections of `docs/performance/fhir-search.md` with matched clauses of single values, like `status=final` in "Multiple Search Parameter Search", must not get slower.
