# Paging of Value Scans

- Start Date: 2026-11-25
- Status: Accepted
- Updated By: [Cursors Inside the Collections of Ordered Index Handles](2026-12-09-index-handle-cursors-design.md) in "Interface"
- Issues: #4778, #4491, #4495, #4782, #4784, #4792, #4803

## Summary

The value scan search params (string, number, quantity, composite token-quantity and date) scan the union of the ranges of their search values once and output each version of a resource only at its first value, the smallest of its values matching a search value. Whether a value is the first one follows from the values of its version alone, so a page continues at its start resource without knowing what earlier pages returned, in time linear in the entries it scans. Types whose versions have at most one value on a search param skip that check. Chained search params output each version only for its first target, the matching resource it references with the smallest id. A query scans these search params only if none of its clauses returns index handles ordered by id and it isn't sorted. Otherwise it only matches them.

## Motivation

Some search params find resources by scanning the SearchParamValueResource index over ranges of values: string, number, quantity, composite token-quantity and date. Their index has one entry per value and version of a resource, ordered by value and then by id. So a scan can meet a resource more than once: at several values of one version, at values of older versions and, with several search values like `family=a,b`, in the scan of each value.

A type query scans only some of its clauses and matches the others against the resources it finds. Token, reference, uri, composite token-token, list and near search params, and chained search params with at most 10,000 targets, return their index handles ordered by id. A query with such clauses scans them and intersects their index handles, and a sorted query scans its sort clause. Only a query with neither scans its first clause in index order. So `Patient?family=a` and `Observation?date=2020&value-quantity=gt5` are affected by the problems below, but `Observation?code=x&date=2020` isn't, because it scans `code` and only matches `date`.

Today the first page removes these repeats with a set of ids, which works only within one run of the query. The next pages start at a position derived from the start resource and don't know which resources earlier pages returned, so resources get lost, are returned again or paging never ends (#4778, #4491, #4495). With several search values, every page reruns the query from the beginning and drops results until it reaches the start resource, so paging through all results is quadratic.

Chained search params, like `subject:Patient.gender=female`, are scanned in index order if they have more than 10,000 targets or are nested. They scan the resources referencing each matching referenced resource, so they meet a version once for every matching resource it references. Today they remove these repeats with sets of ids that grow with the scan.

### Terms

* The **value scan search params** are string, number, quantity, composite token-quantity and date.
* **Ordered index handles** are index handles ordered by id. A query scanning clauses with ordered index handles takes the **ordered path**. A query without such clauses and without `_sort` takes the **unordered path** and scans its first clause in index order.
* An **entry** is a key of the SearchParamValueResource index: a value, a resource id and the hash prefix of the version that has the value. Entries are in **index order**, by value and then by id.
* A **search value** is one compiled value of a clause, like `a` and `b` in `family=a,b`.
* The **range** of a search value is the key range of the index holding all entries matching it. For date, it can also hold entries that don't match, because the index orders date values by their lower bound only.
* The **first value** of a version is its smallest value on the search param that matches any search value of the clause.
* A **target** of a version for a chained search param is a resource of the type of the chain that the version references through the reference search param of the chain, like a patient in `subject` of an Observation for `subject:Patient.gender`. The **first target** of a version is its target with the smallest id that matches the search param at the end of the chain.

### Goals

* `index-handles` gets all search values of a clause and outputs each version at most once, for every search param, on every page.
* A page of the value scan search params continues at its start resource and costs time linear in the entries it scans, also with several search values and with ranges like `ge5`.
* Overlapping search values, like `family=a,ab` or `value-quantity=ge5,le7`, scan the overlap only once.
* A chained search param outputs each version at most once, and a page continues at its start resource.

### Non-Goals

* No change to the index structure.
* No change to how the other search params, like token, list, near, composite token-token and `_has`, scan for one search value, apart from where token search params start (see Interface).
* No order of the results is guaranteed to clients. Without `_sort`, FHIR guarantees none.

## Usage

Clients see the following changes. The first two concern only queries on the unordered path that scan a value scan or chained search param (see Motivation):

* Paging works without losses, repeats or endless next links, and paging through several search values is linear.
* The order of the results changes in three cases: results of `lt` and `le` come in ascending instead of descending order, results of several search values come in index order instead of one search value after the other, and a result of a chained search param referencing several matching resources comes with the one with the smallest id instead of the one found first. No order was guaranteed.
* Chained search params no longer return resources referencing only targets that don't match the search param at the end, like `_lastUpdated`, or that its postprocessing removes, like a patient with another `identifier` of the same hash (#4803).
* Compartment queries, and type queries whose plan only matches a clause, no longer return resources that the postprocessing of that clause removes.
* Number and quantity searches with `gt` and `lt` no longer miss a resource with a value equal to the bound and another value beyond it, and date searches no longer miss a resource whose matching date isn't its smallest one, in chained search params and in clauses a query only matches (see Matchers).
* Chained search params with a modifier at the end, like `derived-from:Observation.focus:Library.url:below`, no longer find nothing when they scan the reference search param unordered, which nested chains always do and other chains with more than 10,000 targets (#4784).

Two changes are observable through the DB API only, because neither FHIR searches nor CQL produce the queries: queries consisting only of disjunctions without ordered index handles and chained search params needing postprocessing in a disjunction with other clauses are rejected with an `unsupported` anomaly (see Disjunctions). So no page under `docs/api/` changes.

An operator whose custom search param bundle, given by `DB_SEARCH_PARAM_BUNDLE`, defines a search param without URL, code or expression, with an invalid expression, with the URL of another search param, with the type and code of a built-in search param or of another custom one, or with a code starting with an underscore gets an error, and Blaze doesn't start. A URL, code or expression that is blank or isn't a string counts as none. The error names the search params, or the position in the bundle of a search param missing one of them:

```text
The search params `http://hl7.org/fhir/SearchParameter/individual-birthdate` and `http://example.com/SearchParameter/patient-birthdate` have the same code `birthdate` on the type `Patient`.
```

That is a deliberate breaking change for custom bundles overriding built-in search params or using such codes. Entries of the bundle that aren't SearchParameters are skipped with a warning.

## Design

### Constraints

* Only the resource-handle step of the query knows the current version of a resource. The search param must not resolve current resource handles for the entries it scans, because a second lookup per entry would count as a second miss of the resource handle cache and insert every scanned resource.
* Two versions of a resource are assumed not to share a hash prefix. The matchers of the search params already rely on that.
* The scans must not hold memory growing with the number of entries they scan, because the heap a query may use isn't known. A set of the versions output so far would hold about 100 bytes per version, tens of GiB for a count over hundreds of millions of resources.
* The matcher of a search param is assumed not to match resources its scan doesn't find. The first-target rule of chained search params relies on that.
* String search values are assumed not to contain the character U+0000. The keys of the SearchParamValueResource index end each value with a null byte, so a range starting at a smaller value followed by a null byte, like `a\u0000b`, would also hold keys of that smaller value (#4786).

### Scan

`index-handles` merges the ranges of the search values into disjoint intervals and scans them in index order. So every entry of the union is visited once, and none outside of it. Overlapping search values scan their overlap once. In particular, several date search values whose operators scan the whole search param (`gt`, `ge`, `le`, `ne`, `eb` and `ap`) scan it once.

The value scan search params share this scan in `blaze.db.impl.search-param.value-scan`. A search param only describes its search values as ranges, each with a start, an end and an optional filter on values. Only date has filters, the ones of its operators.

### Rule

Every version is output once, at its first value. The scan outputs only entries matching a search value and checks them before grouping them into index handles, because index handles don't carry the value.

For each entry, the scan seeks in the ResourceSearchParamValue index at the type, id and hash prefix of the entry, the search param and the start of the union. From there it walks the values of the version in index order. The first value lying in a range and passing its filter is the first value of the version, and the entry is output if its value equals it. With one search value without filter, the first value the walk reads is always the answer.

The check depends only on the entry and the values of its version. So it holds no memory growing with the entries scanned, every page decides the same way, and an entry is output immediately, so a `take` of the caller still ends the reduction early. The resource-handle step looks up each version once, drops older versions as before, and so outputs every resource once.

### Order

The results come in index order of the first values of their current versions, and by id for equal values. This holds for all operators, including `lt` and `le`, and for any number of search values.

### Paging

With a start id, `index-handles` looks up the resource handle of the start resource, determines the first value of its current version and continues the scan at the entry with that value and version. The versions returned on earlier pages have their first values before that entry, so no version is returned twice.

The seek key of that entry ends with the hash prefix of the version. In the keys, the id is followed by a byte holding its size, and for ids of 45, 46 or 48 to 57 characters this byte is a valid id character. So the entries of a longer id that continues the start id with that character can sort between that size byte and the hash prefix. They come before the start resource on the first page, and a seek key ending with the size byte would return them again.

### Single Values

The walk costs one seek per scanned entry, which made counting and downloading date searches like `Observation?date=2013-06` slower. Most search params, like `date` on `Observation.effective`, point at an element with at most one value. If every version of a type has at most one entry in the union, every entry holds the first value of its version, so the scan skips the walk. Paging seeks to the entry of the start resource as before.

Whether a type has at most one entry per version follows from two facts:

* The **single-value paths** are the paths of the elements of R4 resources whose `max` is `1` for the element and all its ancestors in the base StructureDefinitions, like `Observation.effective`, but not `Patient.name.family`. Each comes with the codes of the types of its element.
* The **element path** of a branch of the union operator `|` of the expression of a search param is the path the branch navigates along, if it starts at a resource type and only navigates to elements and filters them with `as`, `ofType` or `where`. So `(Observation.value as Quantity)` has the element path `Observation.value`. A branch doing anything else, like `Patient.extension('…')`, has none.

A resource type of the search param has at most one value per version if all branches starting at that type have the same element path and that path is a single-value path. A branch without element path or starting at an abstract type like `Resource` disables this for all types, because its elements could belong to any type. The registry computes these types when it creates a search param, analysing the expressions as FHIRPath forms.

A value can have more than one entry, depending on the search param:

* Date and number index one entry per value.
* String indexes one entry per string, but one per line, city and so on of an Address, and one per given and family name of a HumanName. So a single-value path counts only if none of its types is Address or HumanName.
* Quantity indexes one entry per unit form of a value, each with its own key prefix. A search value matches entries with one unit prefix only, so the walk is skipped only if all search values have the same unit, like `ge1|mg,le5|mg` or `1,2`.

Composite token-quantity search params keep the walk.

The entries of all search params with the same code on a type share one key prefix, so a single-value search param needs to be the only one with its code on a type. That's why the registry rejects custom search params repeating the type and code of another search param (see Usage).

### Chained

A chained search param like `subject:Patient.gender=female` has two scans. The **outer scan** finds the targets matching the search param at the end of the chain, here the female patients, in the order of that search param. It keeps only the targets that the matcher of that search param matches, because the scan of some search params, like `_lastUpdated`, finds more resources than match. For each target, an **inner scan** finds the versions referencing it through the reference search param, here the Observations with the patient as subject, in id order. A version referencing several matching targets is met in the inner scan of each.

Every version is output once, in the inner scan of its first target. For each entry of an inner scan, the scan seeks in the ResourceSearchParamValue index at the type, id and hash prefix of the version, the reference search param and the target type. From there it walks the references of the version in id order, the walk of the value scans (see Rule). Reaching the target of the inner scan keeps the entry. A reference before it is resolved and matched against the search param at the end of the chain, and the entry is dropped if the referenced resource matches. Most versions reference one resource of the target type, so the walk resolves nothing.

If the reference search param has at most one value per version on the type of the chained search param (see Single Values), like `subject` on `Observation.subject`, every entry of an inner scan references the first target of its version, and the scan skips the walk.

The results come in the order in which the outer scan finds their first targets, and by id for the same first target.

With a start id, the scan looks up the resource handle of the start resource and its first target, resolving and matching the targets of its current version in id order. It continues the outer scan at that first target, with its inner scan starting at the start resource, followed by the inner scans of the targets after it. The versions returned on earlier pages are output in inner scans before that position.

Some search params need their matches **postprocessed** after the resource-handle step of the query. The index of `identifier` holds only hashes of its values, so its scan and matcher also find resources with another value of the same hash. A canonical URL with a version is found by the URL alone. The query postprocesses the matches of all its clauses, also of the clauses it only matches. A chained search param postprocesses its matches if the search param at the end of the chain does: it keeps a resource only if one of the targets of its current version passes the matcher and the postprocessing of that search param. The first-target rule uses the matcher only, so a version is still output once, and postprocessing drops it if none of its targets passes.

### Interface

* `p/-index-handles` in `modules/db-protocols` takes the list of compiled values instead of a single one, in both arities, and outputs each version at most once. With a start id, it starts at the start resource, whatever the number of compiled values.
* The value scan search params meet that contract with the scan, rule and paging above, chained search params with the first-target rule. Their inner scans get no modifier, because the modifier belongs to the search param at the end of the chain (#4784).
* With several compiled values, token search params, also composite token-token, return their ordered index handles, the union by id of the scans of their compiled values.
* With a start id, token search params seek to the key of the current version of the start resource, like the value scans (see Paging), also in the CompartmentSearchParamValueResource index of compartment queries (#4792). That key exists only in the scans of the values that version has. The other scans of a union, of other values, targets or linking search params, seek to the start id and its size. In them, the entries of a longer id that continues the start id with the character of its size byte usually weren't returned before, because the union orders them after the start resource. With several such ids, the union can return one of them before the start resource, which is #4791.
* With several compiled values, the remaining search params, like `_id`, `_lastUpdated`, list, near and `_has`, concatenate their scans per compiled value and drop repeated versions with a version set, in a shared helper in `blaze.db.impl.search-param.util`. With a start id, the helper drops results until the current version of the start resource, because an older version of it can come earlier. Paging them stays quadratic.
* `unordered-resource-handles` always calls `index-handles` with the start id and no longer needs `distinct-by-id` and `drop-while-not-start-id`, because the resource-handle step outputs each resource once.

### Disjunctions

A disjunction is a clause of several search params, like `[["status" "final"] ["date" "2025"]]`. The only producers are compartment queries, with the reference search params linking a type to the compartment, like `subject` and `performer` of Observation in the Patient compartment. They support ordered index handles, so these disjunctions take the ordered path and union their index handles by id.

A disjunction with a search param without ordered index handles can't take the ordered path. As one of several clauses it's matched, so the planner of the unordered path prefers a clause with a single search param as its first clause. A query whose clauses for the unordered path are all such disjunctions fails with an `unsupported` anomaly, for example "Unsupported disjunction of the search params `status` and `date` without another clause to scan." Whether chained search params support ordered index handles depends on the data, so the check happens when the query plan is made, and `type-query`, `count-query` and `explain-query` return the anomaly. A system query returns the anomaly of its first type query that has one (#4782).

### Matchers

The matchers of number, quantity and date search params test the values of a version against the ranges of the search values, like their scans. For each range, they walk the values of the version from the start of the range and match if a value below its end passes the filter of the range. The matcher of string search params tests the search values as prefixes, which are its ranges. So the matchers match the resources their scans find.

## Drawbacks

* Every page and every count pays one lookup per scanned entry, apart from the types with at most one entry per version (see Single Values). The lookups of one scan share one iterator, as the lookups of the matchers do.
* The resource-handle step still looks up the older versions whose first value differs from that of the current version.
* A chained search param pays one lookup per target of its outer scan for the matcher and one lookup per entry of its inner scans, apart from the types whose versions reference at most one resource. For versions referencing several resources of the target type, it also resolves and matches the ones before the target of the inner scan, which can admit them to the resource handle cache.
* A chained search param that needs postprocessing resolves the targets of each match and applies the matcher and the postprocessing of the search param at the end of the chain. For `identifier`, that pulls the targets.
* The search params using the version set pay one set operation per version with several compiled values, also as the search param at the end of a chain.
* Custom search param bundles with the search params listed in Usage no longer load.
* The order of the results changes in three cases (see Usage). No order was guaranteed, but clients may rely on the old one.

## Alternatives

### Approaches

1. **Scan the union of the ranges once and output each version only at its first value (chosen).** Whether an entry holds the first value of its version follows from the values of that version alone, which one lookup in the ResourceSearchParamValue index returns. No page needs to know what earlier pages returned, and a page can seek directly to its start. Costs one lookup per scanned entry.
2. **Carry the scan position in the page link and allow repeats.** The next page continues exactly where the last one stopped, without lookups. But a resource with several matching values is returned on several pages, so clients see it more than once and the results disagree with `total`.
3. **Return results in id order.** Paging by id needs no knowledge of earlier pages. But the results either come from a scan over all resources of the type with a matcher, which is linear in the size of the type instead of in the matches, or from merging one id-ordered run per distinct value, which is no longer linear.

### Decisions

Chained search params face the same choice between remembering the versions output so far and deciding from the version alone. They get the same kind of rule (chosen): a version is output only for its first target, which the references of the version tell.

Chained search params with a search param at the end that needs postprocessing either apply its postprocessing to the targets of their matches (chosen) or are rejected as unsupported. Rejecting them would reject chains like `subject:Patient.identifier`, which are among the most common ones.

Types with at most one entry per version skip the walk (chosen, see Single Values). Another approach would mark in the index which entries hold the first value of their version, so that no search param needs the walk. It needs an index change, which is a non-goal.

## Verification

Tests of the DB API cover the following cases.

* Paging through all results of every operator equals the first page and returns no version twice, for resources with several matching values, for resources whose values changed between versions and with several search values, disjoint (`family=a,b`) and overlapping (`family=a,ab`, `value-quantity=ge5,le7`).
* The same for ids where one is a prefix of another and at least 45 characters long, also where the longer id continues the shorter one with the character of its size byte, for value scans, token search params and compartment queries. A page starting at the shorter id returns the longer one if it's in another scan of a union, of another value, target or linking search param.
* Paging through a string search equals the first page for a version with a value and the same value followed by the character U+0000.
* The value scan search params skip the walk for types with at most one entry per version, also with a start id, and keep it for Address and HumanName elements and for quantity search values with different units. The single-value paths and element paths follow their definitions.
* A chained search outputs a version referencing several matching resources once, in the inner scan of the one with the smallest id, also if the outer scan finds another one first, and if a reference with a smaller id points to a resource that doesn't match, doesn't exist or has another type. It skips the walk for reference search params with at most one value per version.
* Paging through a chained search equals the first page, also for references changed between versions, for long ids continuing other ids, for several search values and for a nested chain.
* A chained search with a modifier at the end finds the matching resources on the unordered path, also in a nested chain.
* A chained search with `_lastUpdated` or `identifier` at the end returns only resources referencing matching targets, on the ordered path, as the second clause and as a clause the query only matches. With `identifier`, it's rejected in a disjunction with other clauses. A compartment query and a patient type query matching `identifier` postprocess that clause, and a sorted query postprocesses each clause once.
* The number, quantity and date matchers match a version with a value equal to the bound of `gt` or `lt` and another value beyond it, and a version whose matching date isn't its smallest one.
* Paging through the other search params with several search values, like `_has` with two values, equals the first page and returns no version twice. Token search params return them ordered by id.
* A query whose only clause is a disjunction of a token and a date search param fails with the `unsupported` anomaly in `type-query`, with and without a start id, `count-query` and `explain-query`. Next to a clause with a single string search param, the string clause is scanned and the disjunction matched. A system query with such a clause returns the anomaly, also with a start and in its count.
* The registry rejects custom search param bundles with each of the search params listed in Usage.
