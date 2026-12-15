# Planning Type Queries Once per Search

- Start Date: 2026-12-15
- Status: Proposed
- Issues: #4942

## Summary

Today a type query is planned each time it's executed, counted or explained, and each page of a search compiles its query again. This design adds a planning phase between compilation and execution. Queries are still compiled on the node without a database. `d/plan-query` plans a compiled query with a database and returns a planned query bound to the `t` of that database, which holds the scan clauses in their final order and the resolved targets of chained search params, also of chains longer than two. Execution, counting and explaining run the planned query. The node keeps two caches: compiled queries keyed by their clauses and planned queries keyed by `t` and the compiled query. All pages of a search use the same `t`, so later pages neither compile nor plan again. Results, their order and the paging links stay the same.

## Motivation

`blaze.db.impl.index/type-query-plan*` decides which clauses of a type query are scanned and in which order. It asks every clause whether it supports ordered index handles and, with more than one such clause, estimates the scan size of each. `type-query`, `type-query-total` and `type-query-plan` call it each time they run, so the plan is made:

* **on every page.** A page request carries `__t` and `__page-id` and, for POST searches and expanded value sets, a page store token. It compiles the clauses again (`blaze.interaction.search-type/compile-type-query`) and executes the query with the start id, which plans again with the database at `__t`. All pages of a search use the same database value, so all these plans are equal.
* **up to three times per request.** The scan plans, the total of `_total=accurate` and `_summary=count` plans through `type-query-total` and `_explain` plans through `type-query-plan`.

Most clauses plan cheaply: a token clause checks support for free and estimates its scan size with one `getApproximateSizes` call per value. A chained search param like `diagnosis:Condition.code=foo` on Encounter doesn't. It finds its targets, the Conditions matching `code=foo`, by scanning the inner clause, looking up the current resource handle of each version and matching it (`ref-resource-handles` in `blaze.db.impl.search-param.chained`). It does that:

1. in `-supports-ordered-index-handles`, to check that there are at most 10,000 targets,
2. in `-estimated-scan-size`, once per compiled value, followed by one `getApproximateSizes` call per target,
3. in `-ordered-index-handles` (`compiled-ref-values`), when the clause is scanned.

So a chained clause with N targets costs up to 3·N resource handle lookups and matcher seeks and N JNI calls per page, although its targets never change between the pages of a search.

The CQL engine compiles its queries on the node, without a database, when it compiles a library, and runs them with the database of the evaluation. Compiled libraries aren't cached yet. Once they are, a library has to be compiled independently of the database, so that an evaluation only optimizes the cached library with its database. Query compilation has to stay free of the database for that.

### Goals

* Compilation of queries stays on the node and needs no database.
* A planned query holds everything the plan needs from the database, so executing, counting and explaining it doesn't plan again.
* A request executing, counting and explaining a type or system query plans it once.
* The pages of a search plan their query once on a node, as long as the planned query stays in its cache, and don't compile it again, as long as the compiled query stays in its cache.
* A chained search param finds its targets once per plan, also in chains longer than two. Scanning the clause reads them from the planned query.
* Results, their order, totals, `_explain` output and paging links stay the same.

### Non-Goals

* No cheaper estimation of the scan size of chained search params, like estimating all targets in one `getApproximateSizes` call or from the fan-out of the reference search param. With this design, the estimation runs once per search instead of once per page and request, which lowers its priority (see Future Work).
* No cache of compiled CQL libraries. This design keeps query compilation free of the database, which such a cache needs, but the cache itself is separate work.
* No change of compartment queries. `CompartmentSeekQuery` plans a type query per compartment id, so its plan can't be made before the id is known. The other compartment queries plan without a database.
* No sharing of plans between nodes. A page served by another node of a distributed deployment plans again and gets the same results.
* No change of the plans themselves. The planned query holds the plan `type-query-plan*` makes today, with the same rules, like the factor of 10 between the clauses to scan (#4901) or the order of the intersection (#4905). A chained clause with more than 10,000 targets doesn't support ordered index handles, as today, so it's matched or scanned unordered, as today.
* No new matchers. Matching a chained clause stays as it is, also where the plan holds the targets of the clause.

## Usage

Clients of the FHIR API see no change. Searches with many pages and searches with chained search params get faster from the second page on.

Operators get two caches with a size setting each and the metrics of both caches (see "Caches").

Contributors plan a query before running it:

```clojure
(when-ok [query (d/compile-type-query node "Encounter" clauses)
          planned-query (d/plan-query db query)]
  (d/execute-query db planned-query page-id))
```

`d/execute-query`, `d/count-query` and `d/explain-query` still accept a compiled query and plan it themselves, through the cache, so code that runs a query once doesn't need the extra step.

## Design

### Phases

A query goes through three phases:

1. **Compile** on the node: resolve the search params, check modifiers and compile the values. It needs no database. `d/compile-type-query`, `d/compile-system-query`, `d/compile-compartment-query` and their lenient variants work as today. Called on a database, they delegate to its node, as today.
2. **Plan** with a database: `d/plan-query db query` returns a planned query or an anomaly. Anomalies the plan finds today during execution, like an unsupported disjunction without another clause to scan, are returned from `d/plan-query`.
3. **Run** the planned query: `d/execute-query`, `d/count-query` and `d/explain-query` with a database at the `t` of the plan.

### Planned Queries

A planned type query holds the `tid`, the `t` of the database it was planned with, the clauses to scan in their final order, the clauses to match, the kind of scan (ordered, unordered or sorted) and, through the resolved search params of its clauses, the targets of its chained search params (see "Resolved Chained Search Params"). It holds no database, no snapshot and no iterator, so it can be cached beyond the request that planned it.

The rules:

* A planned query runs only with a database at its `t`. With another `t`, `execute-query`, `count-query` and `explain-query` return a fault. The targets of chained search params depend on `t`, so running a plan with another database could return wrong results, not only slower ones.
* `type-query-plan*` runs only in `d/plan-query`. `type-query`, `type-query-total` and `type-query-plan` take the parts of the plan instead of planning.
* A planned system query holds one planned type query per type.
* Queries whose plan needs no database plan to themselves and aren't bound to a `t`: the empty type and system queries, type queries with a sort clause, `PatientTypeQuery` and the compartment queries.
* `explain-query` renders the plan held by the planned query, so `_explain` shows the plan the scan used.

### Resolved Chained Search Params

Planning resolves each clause before it checks the support of ordered index handles. A chained search param resolves to a resolved chained search param, a record holding the chained search param, which keeps matching (`-matcher`, `-single-version-id-matcher`) and postprocessing, and the targets of at most one level of the chain (see "Targets the Plan Holds").

The targets of a level are the current resource handles of the referenced type that its inner search param matches (the first-target rule, as `ref-resource-handles` today), as compiled reference values, in the order the scan finds them. Resolving a level stops after 10,001 targets, as the support check does today, so a level with many targets costs no more than today's support check.

**Chains longer than two.** In a chain like `focus:Patient.general-practitioner:Practitioner.family=a` on Observation, the inner search param of the chained search param `focus:Patient` is itself the chained search param `general-practitioner:Practitioner.family` on Patient. Resolution is recursive, innermost level first:

* The innermost level resolves its targets by scanning its inner clause, the Practitioners with `family=a`.
* Each outer level finds its targets with the unordered scan of the inner chained search param as today, reading the references to the targets of the inner level and keeping them with the existing first-target filter (`first-target-index-handle-xf`), here the Patients whose first general practitioner with `family=a` is one of these Practitioners. If the inner level has at most 10,000 targets, the scan takes them from the resolution of the inner level instead of scanning its inner clause again. Otherwise it scans as today.

**Targets the Plan Holds.** Once the levels are resolved, the plan holds the targets of exactly one level of a chained clause, the outermost level with at most 10,000 targets, and drops the targets of the levels inside it, which nothing reads after planning:

* **The outermost level has at most 10,000 targets.** The clause supports ordered index handles, as today. It holds its targets per compiled value and answers the questions of the plan from them, without scanning again: its estimated scan size of a compiled value is the sum of the estimated scan sizes of the reference search param for the targets of that value, as today, and its ordered index handles are the ones of the reference search param for the union of the targets of all values.
* **Only an inner level has at most 10,000 targets.** The clause doesn't support ordered index handles, as today. It holds the targets of the outermost such level, of all values together, in the order the scan found them. If the plan scans the clause unordered, the unordered scan of the levels outside the held one starts from the held targets on every page, instead of scanning the levels inside it again. Results and their order stay the same: a page starting at a start id skips the held targets before the first target of its start resource, where the scan of the inner level starts today.
* **No level has at most 10,000 targets.** The clause holds no targets and is scanned or matched as today.
* **The plan matches the clause.** The clause holds no targets, because the matcher doesn't read them.

For example, with 3 Practitioners with `family=a` and 20,000 Patients having one of them as first general practitioner, the plan holds the 3 Practitioners. If it scans the clause unordered, each page reads the Patients referencing them and the Observations referencing those Patients, without scanning the Practitioners again.

### Compiled Queries Compare by Value

The planned-query cache is keyed by the compiled query, so two compilations of the same clauses on the same node have to be equal and have the same hash. Compiled queries are records of the `tid` and the clauses. The clauses hold search params of the registry, which are the same instances for every compilation, and compiled values, which are byte strings or maps and vectors of them.

The exception today is `ChainedSearchParam`. `blaze.db.search-param-registry/parse-chain` creates it on every compilation, and its field `compile-ref-value` holds a new function each time, so two compilations of the same chained clause are never equal. The field is removed. The record calls `compile-ref-search-param-value` with its `ref-search-param` instead, so it holds only values and search params of the registry.

Every kind of search param gets a test that two compilations of the same clause are equal and have the same hash.

### Caches

The node holds two Caffeine caches. Both are internal to the node: `d/compile-*` and `d/plan-query` use them, so callers don't change. Both caches are exported by `:blaze/cache-collector` like the other caches and get panels in the dashboard.

**Compiled queries** are keyed by the kind of query (type, system or compartment), its type or compartment, the clauses as given and whether handling is lenient. Lenient handling drops clauses of unknown search params, so it changes the compiled query. The key holds no `t`: a compiled query depends only on the search param registry, which doesn't change while the node runs. The size of the cache is bounded by the total number of clause values of its entries.

**Planned queries** are keyed by the `t` of the database and the compiled query. Entries expire some minutes after their last access, because a new `t` makes them useless. The size of the cache is bounded by the total number of clause values and targets of its entries. Two requests needing the same missing plan at the same time plan it once: the second waits for the first. Anomalies aren't cached.

**Large keys.** A clause of an expanded value set holds thousands of codes, e.g. 10,000 strings of about 30 characters each. Such a key costs:

* **Hashing:** one pass over its characters per request, because the strings of the clauses are new in every request, parsed from the URL or read from the page store. That's in the order of 0.1 ms for 10,000 codes, less than reading the clauses from the page store and far less than compiling them (one hash and the sorting of 10,000 values) or planning them (one seek per value in the prescan).
* **Equality:** a hit compares the clauses with the ones of the cached key, another pass over the characters.
* **Memory:** nothing in addition. The compiled query keeps the clause values as given, for `d/query-clauses`, so the key and the entry share the strings.

The planned-query cache is keyed by the compiled query, which usually comes from the compiled-query cache. It's then the same instance as the one in the key, so its hash is already computed and the equality check stops at the identity check.

### Callers

* The search interactions (`search-type`, `search-system`) compile the query, plan it once with the database of the request and use the planned query for the scan, the total and `_explain`. A later page takes both from the caches.
* The CQL engine keeps compiling its queries when it compiles a library. `type-query-expr` and the emptiness check of `compartment-query-expr` plan their type query in `-optimize`, which gets the database of the evaluation, and run the planned query in `-eval`.

## Drawbacks

* **Memory.** A planned query with a chained clause holds up to 10,000 targets of one level, about 1 MB. Large clauses of expanded value sets stay in the compiled-query cache after their search ended. Both caches are bounded by weight.
* **A second step for contributors.** A query is compiled and planned before it's run. Running a compiled query directly plans it on the fly, so the step can be skipped where a query runs once.
* **More state in the node.** Two more caches, with settings and metrics. Their entries are values and depend only on the registry and the database at `t`, so they can't go stale, only be evicted.
* **Binding to `t`.** A planned query run with a database at another `t` fails with a fault instead of running. This turns a silent error into a visible one.

## Alternatives

**Plan per page and make the estimation cheaper (rejected).** Estimating all targets of a chained search param in one `getApproximateSizes` call, or from the fan-out of its reference search param, lowers the cost of one plan, but still runs the target scan up to three times per page. Planning once removes the cost of later pages entirely, whatever the estimation costs.

**Compile with the database and return a planned query in one step (rejected).** It would make the API smaller, because only the CQL engine compiles without a database today. But a cache of compiled CQL libraries needs the compilation of their queries to be free of the database, so that an evaluation only optimizes a cached library.

**One cache of planned queries keyed by `t` and the clauses as given (rejected).** It would cache compilation and plan in one entry, so a compiled query couldn't be reused with another `t`, like the next search with the same clauses or a cached CQL library. Two caches keep the phases apart.

**Keep the plan in the page store or in the paging links (rejected).** The page store gets a token only for POST searches and expanded value sets, would have to serialize the plan and is shared between nodes through Cassandra. A link can't hold 10,000 targets. Keeping only the order of the clauses would leave the target scan to every page.

**Key the caches by the SHA-256 hash of the clauses, as the page store does (rejected).** It saves memory only where the key doesn't share its strings with the entry, which it does, and hashing with SHA-256 costs more than Clojure's hash.

**Hold the database in the planned query (rejected).** A database holds a kv snapshot. Holding it in a cached plan would keep the snapshot open for the lifetime of the entry.

**Hold only the order of the clauses in the plan (rejected).** The scan of a chained clause would still find its targets once per page.

**Hold the targets of every level of a chain (rejected).** After planning, only the ordered scan reads the targets of the outermost level and only the unordered scan reads the targets of an inner level. The targets of the levels inside the held one would cost memory nothing reads.

**Hold only the targets of the outermost level of a chain (rejected).** A clause whose outermost level has more than 10,000 targets would hold none, so each page of its unordered scan would scan the inner levels again, although an inner level may have few targets.

## Open Questions

* The mechanism resolving clauses: a protocol implemented by the chained search param only or a method of `p/SearchParam` returning the search param itself for all others. Left to the implementation.
* Whether a database with a `since-t` can run type queries. If it can, the planned query and the key of the planned-query cache hold the `since-t` too.
* The default sizes and the expiry of the caches and the names of their environment variables, to be documented in `docs/deployment/environment-variables.md`.

## Future Work

* Cheaper estimation of the scan size of chained search params: one `getApproximateSizes` call for all targets, or the number of targets times the average size of the references to one resource of the target type.
* A cache of compiled CQL libraries, optimized per evaluation.
* Matching chained clauses with the targets the plan holds: a resource matches if its first target is in the targets of the outermost level, without running the matcher of the inner search param per target. This is a new matcher and changes no plan, so it's separate work.
* Separating the number of targets a plan holds from the number of targets an ordered scan supports. The plan could hold more than 10,000 targets for the matcher above, while the limit of the ordered scan, which unions one leaf per target, stays at 10,000.
* The rule for large clauses (#4901) can take the number of targets of a chained clause into account, because advancing the union of its targets costs more than its size suggests.

## Verification

* Tests count the plans made: a search with two pages, a total and `_explain` plans once.
* The performance measurements of `docs/performance/fhir-search.md` get a chained search over several pages, like `Encounter?diagnosis:Condition.code=…&status=finished`, run before and after the change. The second and later pages should take about as long as a page of a search without the chained clause.
