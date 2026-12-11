# Intersecting Large Clauses

- Start Date: 2026-12-11
- Status: Accepted
- Updates: [Cursors Inside the Collections of Ordered Index Handles](2026-12-09-index-handle-cursors-design.md) in "Step 2" and "Open Questions"
- Issues: #4901

## Summary

The query plan of a type query intersects every clause that supports ordered index handles, whatever its estimated scan size, instead of matching the clauses whose estimated scan size is 10 times the smallest one or more. It passes them to the intersection ordered by ascending estimated scan size, so that the smallest clause leads and every larger clause is advanced only to the ids all smaller clauses share. Only clauses without ordered index handles are still matched. This is step 2 of the cursor design: since step 1, the intersection skips over the keys of a large clause with `advance`, and advancing a union costs at most one seek per child and candidate, while the matcher of a token clause seeks once per requested value and candidate. Results stay the same. Only the query plan shown by `__explain` and the performance change.

## Motivation

`type-query-plan*` splits the clauses supporting ordered index handles with `plan/group-by-estimated-scan-size`: the clauses whose estimated scan size is less than 10 times the smallest one are intersected, the others are matched per candidate with the ResourceSearchParamValue index, together with the clauses that don't support ordered index handles. The factor dates from the time the intersection walked every index handle of its children, so that intersecting a clause of 100 index handles with one of 100,000 read all 100,000.

Step 1 of [Cursors Inside the Collections of Ordered Index Handles](2026-12-09-index-handle-cursors-design.md) (#4898) replaced the intersection by a leapfrog join on cursors. A child is moved with `advance(id)`: a leaf steps up to 8 keys and seeks if the id is further away, and a union advances only its children behind the id. So the size of a clause no longer decides what intersecting it costs, but the number of ids it's advanced to and the number of its children.

Matching a clause doesn't get cheaper with size either. The matcher of a token clause, `r-sp-v/single-version-id-value-equals-filter`, seeks once per requested value for each version of a candidate until one matches. A candidate that doesn't match costs a seek for every requested value, also for the values no resource has. For `Condition?patient=…&code=<10,000 codes>`, that is up to 10,000 seeks per Condition of the patients.

The issue names the counts of "Multiple Codes and Patient Search" with 1k and 10k codes, 1.61 s and 25.99 s on A5N46. They were measured before step 1. After step 1, they take 0.07 s and 1.08 s, so both clauses of these queries were probably intersected already. Whether a benchmark query of `docs/performance/fhir-search.md` matches a large clause today depends on the sizes of its clauses in the 1M dataset, which only `__explain` on that dataset shows (see Verification).

### Goals

* `type-query-plan*` intersects every clause supporting ordered index handles and matches only the others.
* The intersection leads with the clause of the smallest estimated scan size, and every other clause comes after the clauses with smaller estimated scan sizes.
* Results, their order and the paging links stay the same in type queries, with and without a start id, counting included.
* No query of the benchmarks named in Verification gets slower.

### Non-Goals

* No change of the matchers. They stay for clauses without ordered index handles, compartment queries, queries with a sort clause and unordered scans. A matcher independent of the number of requested values is future work of the cursor design.
* No change of compartment queries, which already intersect all clauses the compartment index supports.
* No new statistics, like the number of index handles of a clause or of the present values of a token clause, and no cost model. The rule uses only the estimated scan sizes the plan computes today.
* No bound on the number of children of a union. The bounded union of the cursor design remains future work.

## Usage

Clients get the same results. The only observable change is the query plan returned with `__explain=true`, where token clauses that were listed under `SEEKS` move to `SCANS`, ordered by their estimated scan size. For `GET /Observation?status=final&code=http://loinc.org|9843-4&__explain=true`, the diagnostics change from

```
SCANS(ordered): code; SEEKS: status
```

to

```
SCANS(ordered): code, status; SEEKS: NONE
```

The query engine scans the `code` index and advances the scan of the `status` index to the ids it finds, instead of checking the status of each Observation found. The page "Search Type" of `docs/api/interaction/search-type.md` describes the query plan and changes accordingly.

Operators see no new setting and no new metric. A query intersecting a large token clause instead of matching it opens one RocksDB iterator per value of that clause with index entries, instead of one for its matcher (see Drawbacks).

## Design

### Rule

`type-query-plan*` keeps its three cases: a single clause supporting ordered index handles is scanned, several such clauses are intersected, and without one, the first clause with a single search param is scanned unordered. Only the second case changes: all clauses supporting ordered index handles are intersected, and only the clauses that don't support them are matched. No clause supporting ordered index handles is matched because of its estimated scan size.

A clause supports ordered index handles, as today, if each of its search params does (`p/-supports-ordered-index-handles`): token, reference, uri, identifier, `_id`, `_list`, `near`, composite token-token and chained search params with few targets.

### Order of the Intersection

The plan orders the intersected clauses by ascending estimated scan size, the sum of the estimated scan sizes of the values of each search param of the clause, which it computes today already:

* A clause whose estimated scan size is an anomaly, because its search param can't estimate it, like `_list`, comes after all clauses with an estimated scan size.
* Clauses with the same estimated scan size, and clauses without one, keep the order of the query.
* A clause with an estimated scan size of zero comes first. Its value ranges hold no keys or are too small for RocksDB to estimate, so it's a good lead.

The intersection leads with its first child and advances every other child to the id of the lead only after all children before it are at that id (see "Intersection" of the cursor design). So the last clause, the one with the largest estimated scan size, is advanced only to the ids all smaller clauses share. These are exactly the candidates a matcher of that clause would check.

Today the plan passes the intersected clauses in the order of the query, while the intersection of step 1 assumes that the first one is the smallest. With the factor of 10, that cost at most a lead 10 times too large. Without the factor, the order decides which clause is walked, so the plan has to order them.

### Costs

Take the clause `C` with the largest estimated scan size, a token clause with `n` requested values, of which `v ≤ n` have index entries, the present values, and let `M` be the number of ids the smaller clauses share.

Intersecting `C` costs:

* the prescan of its values, at most two seeks per requested value with index entries, one per other value with index entries and one more, and one seek per present value to open its leaf. That is a fixed cost of about `3v` seeks and `v` iterators, independent of `M`.
* for each of the `M` ids, one `advance` of each child behind it. A child that is advanced moves past at least one of its ids, so child `i` with `c_i` ids is advanced at most `min(M, c_i)` times, and each advance costs up to 8 nexts and at most one seek. That is at most `M · v` advances, and fewer if the children are sparse.
* nothing else for an id at which `C` is ahead: the lead then advances to the id of `C`, so `C` helps skipping like every other child.

Matching `C` costs:

* one iterator, opened by the matcher.
* for each version of each of the `M` candidates, one seek per requested value up to the first one the version has. A version without any of the values costs `n` seeks, also for the values without index entries.

So per candidate, the union seeks at most `v` times and the matcher at least once and at most `n ≥ v` times. Matching is cheaper only if nearly all candidates have one of the first requested values, or if `M` is so small that the fixed cost of the union exceeds what the matcher spends on all candidates. For a clause with a single value, like `status=final`, both cost at most one seek per candidate, but the leaf reaches nearby ids by stepping, which costs less than a seek.

### Measurements

The following were measured in the development container on a RocksDB index with 5,000 Patients and 100,000 Conditions, 20 per patient, with codes drawn from 500 codes with a Zipf distribution and 90 % of the clinical status `active`. The column families were compacted and fit into the block cache, so the times are CPU bound and show no I/O. Each row counts the results of the same clauses once intersected and once with the larger clause matched, with a snapshot counting the seeks and nexts of each column family and a median of 5 runs for the time. Both plans returned the same number of results in every row.

| Clauses                                           | Hits | Today     | Intersect: seeks / nexts | ms   | Match: seeks |   ms |
|---------------------------------------------------|-----:|-----------|-------------------------:|-----:|-------------:|-----:|
| 100 patients, 10 frequent codes                   |  761 | match     |            929 / 10,268  |  3.7 |       15,483 |   16 |
| 100 patients, 500 codes (all), random order       | 2000 | match     |          2,819 / 64,539  |   33 |      478,689 |  443 |
| 100 patients, 5,000 codes (500 present)           | 2000 | match     |          3,241 / 64,539  |   43 |    5,047,400 | 4564 |
| 1,000 patients, 5,000 codes (50 rare present) ¹   |  343 | match     |          3,893 / 12,280  |   13 |    1,547,924 | 1531 |
| 100 patients, clinical-status `active` (90 %)     | 1798 | match     |            299 / 4,587   |  2.2 |        2,200 |  3.5 |
| 1,000 patients, clinical-status `resolved` ¹      | 1995 | intersect |          3,076 / 22,548  |   14 |    9,007,674 | 8427 |
| `_id` with 1 id, 500 codes (all), frequent first  |    1 | match     |            1,000 / 520   |  5.6 |          171 | 0.65 |
| `_id` with 1 id, 5,000 codes (500 present)        |    1 | match     |            1,422 / 520   |  5.9 |        2,194 |  2.2 |
| `_id` with 10 ids, 5,000 codes (500 present)      |   10 | match     |            1,422 / 680   |  7.1 |       25,361 |   24 |

¹ The patient clause with 1,000 references is the larger one and is matched.

The seeks of the intersection are the ones of the SearchParamValueResource index, the seeks of matching the ones of scanning the smaller clause there plus the ones of the matcher in the ResourceSearchParamValue index. Intersecting is faster in every row but the queries with a single `_id`, where the fixed cost of the union of 500 present values, about 1,000 seeks, exceeds what the matcher spends on one candidate. The loss there is about 5 ms. The gains are up to a factor of 600, and they grow with the number of requested values and candidates.

What can't be measured here:

* **I/O.** The seeks of a union advance leaves in different value ranges, which can load a block each, while the seeks of the matcher for one candidate fall into one block of the ResourceSearchParamValue index. With an index larger than the block cache and the page cache, like the 1M dataset on A5N46, the cost per seek differs between the two.
* **Scale.** The prescan and the leaves of a token clause with thousands of present values, and the number of open iterators, at 593 M Observations.

The benchmarks in Verification measure both.

### Iterators

A token clause opens one RocksDB iterator per present value when it's intersected, and one when it's matched. So a query that matched a large token clause with many present values opens more iterators now. Their number is bounded by the number a query with that clause alone opens today, because a single clause supporting ordered index handles is always scanned, whatever its size. The prescan of #4857 keeps it at the number of present values.

### Query Plan Output

`type-query-plan` returns the intersected clauses as `:scan-clauses` in the order of the intersection and the matched clauses as `:seek-clauses`, so `__explain` lists the scans by ascending estimated scan size. Today it lists them in the order of the query.

### Step 2

This restates the section "Step 2" of the cursor design.

Step 2 builds on step 1 and is delivered in #4901. `type-query-plan*` no longer moves ordered clauses with large estimated scan sizes to the matchers, because the intersection no longer reads all their keys. It intersects all clauses supporting ordered index handles, ordered by ascending estimated scan size, and matches only the clauses that don't support them. The rule is described in [Intersecting Large Clauses](2026-12-11-intersect-large-clauses-design.md).

### Open Questions

This restates the section "Open Questions" of the cursor design. The rule for intersecting large clauses is decided by this design, and no open question remains.

## Drawbacks

* A tiny lead with a large token clause of many present values, like `_id` with one id and a value set of 500 present codes, costs the prescan and the opening of one leaf per present value, which matching avoids. It measured 5.6 ms instead of 0.65 ms for 500 present values and grows with their number.
* Such queries open one iterator per present value of the large clause instead of one (see Iterators).
* On an index that doesn't fit into memory, a seek of a union can cost more than a seek of the matcher, because it lands in another value range. The measurements here don't show that.
* `__explain` shows other plans, and tests asserting the plans of queries with large token clauses change.
* The plan still estimates the scan size of every clause supporting ordered index handles, but uses it only for the order.

## Alternatives

1. **Intersect all ordered clauses, ordered by estimated scan size (chosen).** It's the simplest rule, it uses only what the plan computes today, and per candidate a union seeks at most as often as the matcher does. It loses only where the lead is tiny, and there by a few milliseconds.
2. **Keep the split with a larger factor.** It reduces the matched clauses, but no factor follows from the costs: whether matching is cheaper depends on the number of present values, the number of candidates and where in the requested values the candidates match, not on the ratio of the sizes.
3. **A cost model.** The plan could estimate the number of present values from the estimated scan sizes of the values, which it computes per value already, and compare `3v + M · v` with `M · n`. But `M` isn't known before the intersection, RocksDB estimates small value ranges as zero, and the estimates are in bytes, which convert to index handles only roughly. The cases where it would choose matching cost a few milliseconds.
4. **Match a large clause if its lead is small.** For example, match a clause with many values if the estimated scan size of the lead is smaller than its number of values. That covers the `_id` rows, but compares bytes with a count for every other lead. It can be added later if the benchmarks show a regression.
5. **Decide at runtime.** Start intersecting and switch to matching if the union advances too many children per candidate. It adapts to the data, but needs a cursor that changes its strategy in the middle of a reduce and has to restart at the right id, which is a lot of state for a few milliseconds.

### Decisions

* **Order by estimated scan size in the plan (chosen)** instead of in `u/intersection-index-handles`, because the plan has the sizes, and the cursor collections don't.
* **Clauses without an estimated scan size last (chosen)** instead of first or by the order of the query. They can't be compared, and the only ones today, `_list`, read a list of unknown size, so they shouldn't lead.
* **Stable order (chosen)** for clauses with the same estimated scan size, so that the plan of a query doesn't change from one run to the next.
* **No special case for search params other than tokens (chosen).** For `_id`, `_list` and `near`, an advance of their leaves costs a lookup, a seek or a few nexts, and at most one application of the filter of `near`, which the matcher applies to every candidate as well.

## Verification

* **Tests of the plan.** `type-query-plan*` intersects all clauses supporting ordered index handles, ordered by ascending estimated scan size with clauses without one last and ties in query order, and matches only the clauses that don't support them.
* **Cost test.** With a snapshot counting seeks, a type query with a small token clause and a large one with many present values seeks fewer times than matching the large one would.
* **Existing tests.** The search tests of the db module and the API tests of the interaction module return the same results. Only the assertions on the query plans change. The tests of matchers of token clauses keep covering them through queries with a sort clause or compartment queries, where clauses are still matched.
* **Benchmarks.** The following sections of `docs/performance/fhir-search.md` are run on A5N46 with the 1M dataset before and after the change, counting and downloading. Each query is also run once with `__explain=true` before and after, to see which ones changed their plan:
  * "Multiple Codes and Patient Search". The rows whose plan doesn't change must take the same time. The rows that matched a clause today should get faster, most with 1k and 10k codes. All rows have to stay at or below today's times of 0.07 s and 1.08 s for counting with 1k and 10k codes.
  * "Code and Patient Search". With 1,000 patients and codes of up to 27 M Observations, the code or the patient clause is matched today if one is 10 times the other. Such rows should get faster, the others stay the same.
  * "Multiple Search Parameter Search". `status=final` covers nearly all Observations and is probably matched today. Intersected, its leaf is advanced to the ids of the smaller clauses, by stepping where they are dense, like with laboratory and its 90 M hits, and by seeking where they are sparse, like with vital-signs. This is the benchmark for the I/O of the union seeks: vital-signs must not get slower, and laboratory should get faster.

  The results are added to the tables.
* **Native memory.** `blaze_rocksdb_iterators_created_total{name="index"}` grows per query of "Multiple Codes and Patient Search" by at most the number of present codes.
