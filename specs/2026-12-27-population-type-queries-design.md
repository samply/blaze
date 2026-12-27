# Evaluating Patient Criteria via Type Queries

- Start Date: 2026-12-27
- Status: Accepted
- Issues: #4945

## Summary

`$evaluate-measure` evaluates the criterion of a population for every Patient in the database. Parts of a criterion that only compare the gender of the Patient with a string are replaced by a type query on the search param `gender`, so that only the Patients found by that query are evaluated, and only against the rest of the criterion. If there is no rest and only the number of Patients is needed, the query is just counted. The Patient resources no longer have to be loaded to read their gender.

## Motivation

Criteria like the following are often slow in production at MII sites:

```cql
library Retrieve version '1.0.0'
using FHIR version '4.0.0'
include FHIRHelpers version '4.0.0'

context Patient

define Criterion:
  Patient.gender = 'female' or
  Patient.gender = 'male'

define InInitialPopulation:
  Criterion
```

The expression is evaluated for each handle `d/type-list` returns for the type Patient. Evaluating `Patient.gender` pulls the content of the Patient resource. With millions of Patients, most of the time is spent loading resources, although the search index already knows the gender of each Patient.

Since #4944, CQL expressions can be analysed and rewritten as forms, and the form of a compiled expression can be compiled again. That's the base of this design.

### Goals

* Criteria that consist only of gender comparisons, combined with `and` and `or`, are evaluated without loading Patient resources.
* Criteria that combine gender comparisons with other conditions by `and` are evaluated only for the Patients with a matching gender.
* A criterion consisting only of gender comparisons is counted by the database, if only the count is needed.
* The populations of a MeasureReport stay the same.

### Non-Goals

* Other operators than `=`: `~`, `!=`, `in` with a list and `in` with a value set.
* Other properties of the Patient, like `birthDate`. Date search params match by precision and intervals, so whether a comparison and a search clause mean the same needs its own analysis.
* Evaluation of a single subject. It loads at most one Patient.
* Populations with a population basis. Their criteria return lists of resources instead of booleans.
* Criteria of stratifiers. They return a value for each member of a population and don't select members.
* The `$cql` operation. It evaluates expressions without iterating over Patients.

## Design

The criterion of a population is an expression definition in the Patient context. The design splits it into two parts:

* the **clauses** of a type query on Patient, like `["gender" "female" "male"]`, and
* the **leftover**, the criterion without the parts the clauses cover. It is `true` if the clauses cover all of it.

A Patient belongs to the population if it's found by the type query and the leftover evaluates to true.

### Splitting a Criterion

The split is a pure function from the form of a criterion to its clauses and the form of its leftover. It has three rules.

**Comparison.** The form of `Patient.gender = 'female'` is

```clojure
(equal (call "ToString" (:gender (singleton-from (retrieve-resource)))) "female")
```

A form of this shape, with any string and with the operands in either order, becomes the clause `["gender" "female"]` and the leftover `true`. The other operand has to be a string literal in the form. That includes parameters, because their values are already part of the forms.

**Or.** An `or` becomes one clause holding the values of both operands without duplicates, if each operand is a comparison or itself such an `or`. The leftover is `true`. If any other operand is involved, the whole `or` is leftover, because a Patient not found by the clause could still fulfil the other operand.

**And.** Both operands of an `and` are split. The clauses are the clauses of both operands without duplicates. Duplicates wouldn't change the result, but the query spends time on each clause, and definitions that refer to others more than once can repeat the same comparison exponentially often. The leftover is the `and` of both leftovers, which the compiler folds, so that `(and true x)` becomes `x` and `(and true true)` becomes `true`.

Every other form is leftover as a whole. In particular, nothing is extracted below `not`, `xor`, `if`, `case`, queries and calls of user-defined functions.

Examples, with `G` for the gender form above:

| Criterion                                                 | Clauses                               | Leftover               |
|-----------------------------------------------------------|---------------------------------------|------------------------|
| `(equal G "female")`                                      | `[["gender" "female"]]`               | `true`                 |
| `(or (equal G "female") (equal G "male"))`                | `[["gender" "female" "male"]]`        | `true`                 |
| `(and (equal G "female") (exists …))`                     | `[["gender" "female"]]`               | `(and true (exists …))` |
| `(or (equal G "female") (exists …))`                      | none                                  | the criterion          |
| `(and (or (equal G "female") (equal G "male")) (not …))`  | `[["gender" "female" "male"]]`        | `(and true (not …))`   |
| `(and (equal G "female") (equal G "male"))`               | `[["gender" "female"] ["gender" "male"]]` | `(and true true)`  |
| `(not (equal G "female"))`                                | none                                  | the criterion          |

### Why the Split Is Correct

A population counts a Patient if its criterion is true, and treats false and null alike. An `and` is true if and only if both operands are true. An `or` is true if and only if at least one operand is true. So below `and` and `or`, starting from the criterion, an operand can be replaced by anything that is true for the same Patients, no matter whether it is false or null for the others. Below `not` that doesn't hold: for a Patient without gender, the comparison is null and so is its negation, while the negation of "not found by the query" would be true.

A comparison is true for the same Patients the clause finds:

* The search param `gender` indexes the value of `Patient.gender`. A gender without a value, for example one having only a data absent reason, isn't indexed, and its comparison is null.
* Token values are matched as a whole and case-sensitive for elements of type `code`, like `=` compares strings.
* The code `gender` always refers to the standard search param. The search param registry refuses a custom search param on Patient with the same code. So the mapping from the property `:gender` to the search param is hard-coded.

Like every token search, the query compares hashes of the values.

### Place in the Pipeline

The library is prepared in these steps today: `parse-library` → `compile-library` → `eval-unfiltered` → `resolve-all-refs` → `optimize` → `attach-cache`. The split goes between `eval-unfiltered` and `resolve-all-refs`. At this place, the forms of the definitions in the Patient context are well suited:

* `compile-library` has replaced parameters by their values and references to other definitions in the Patient context by their expressions. So the split doesn't have to follow references: the form of `InInitialPopulation` in the example is already the `or` of `Criterion`.
* References to definitions in the Unfiltered context are still `(expr-ref "Name")`. Only `resolve-all-refs` replaces them by the values `eval-unfiltered` calculated, and these can hold resources, whose forms don't compile.

A definition is split if

* it's in the Patient context,
* it's the criterion of a population, and
* the measure is evaluated over all subjects and not for a single one.

Splitting other definitions would have no effect. The definitions a criterion refers to are already part of its form, and those only used by stratifiers are never searched for. If the split finds clauses, the clauses are compiled with `d/compile-type-query` and the leftover with `blaze.elm.compiler/compile`. The definition gets the compiled query under `:type-query` and the compiled leftover under `:leftover`. Its `:expression` stays the full expression. Definitions without clauses stay as they are.

Only the evaluation of a population uses `:type-query` and `:leftover`. Everything else that uses a definition needs its value on every Patient and finds it under `:expression`: stratifiers, their components and functions, which look up the definitions they refer to by name during the evaluation. So a definition can be the criterion of a population and of a stratifier at once.

The following steps process the leftover like the expression:

* `resolve-all-refs` resolves the references of both. The leftover is a part of the expression, so it has no references the expression doesn't have.
* `optimize` optimizes both.
* `attach-cache` attaches the cache to both. The Bloom filters of the leftover are among those of the expression. So only those of the expression are reported, and the `bloom-filter-ratio` extension of the MeasureReport counts each of them once.

The split is timed as its own phase `optimize-patient-criteria` of the metric `fhir_evaluate_measure_duration_seconds`.

### Keeping Value Sets for Display

The form of a retrieve with a value set holds the codes of the expansion, because equality and the keys of the Bloom filters depend on them. The clause with the value set is attached to the clauses of the form as metadata, and the display form, used in trace logs, shows it instead of the codes.

The split keeps the parts of a form it doesn't replace as they are, including their metadata. So the leftover still has this metadata, but compiling it would drop it, because the compiler only attaches it to clauses it has expanded itself, and the clauses of the leftover already hold the codes.

So the rule is: compiling the form of a compiled expression also keeps its display form. If the clauses of a retrieve form already carry a display form, the compiled retrieve takes it over. This applies to all retrieves with clauses, `retrieve` and `retrieve-related`. The names of user-defined functions, which are metadata as well, are already kept that way.

The value sets aren't expanded again. The leftover uses the codes of the first compilation.

### Evaluation

`evaluate-expression` of `blaze.fhir.operation.evaluate-measure.cql` evaluates the criteria of populations. If the definition has a `:type-query`, it takes the `:leftover` as expression and iterates over the handles `d/execute-query` returns for the query. Otherwise it iterates over `d/type-list`. Everything after that stays the same: the handles are partitioned into chunks of 1000, mapped to resources and evaluated in parallel. Both collections are ordered by id, so the order of the entries of a subject list doesn't change.

The leftover `true` isn't special here. It's evaluated for each found Patient without loading it. That's the case for subject lists and for groups with stratifiers.

### Counting

If all of the following hold, the population is counted with `d/count-query` instead:

* the definition has a `:type-query`,
* its leftover is `true`,
* the report type is `population`, and
* the group has no stratifiers.

`d/count-query` counts index entries in parallel and creates no resources.

## Drawbacks

* A criterion can have two execution paths, depending on its shape. A small change of a criterion, like adding an `or` with another condition, can make it much slower.
* `d/count-query` runs in the common pool instead of the executor of `$evaluate-measure`, and it can't be interrupted. So a timeout or a cancellation is only checked before the count.
* Errors can disappear. If a criterion fails only for Patients of another gender, the measure fails today and succeeds afterwards.
* If a definition is split, its leftover is compiled a second time, and both the expression and the leftover are resolved, optimized and get the cache attached. It's a cost per population criterion and not per Patient.

## Alternatives

### Where to Use the Search Index

* **Type query per population (chosen).** It avoids the iteration over all Patients and allows counting.
* **A matcher in the expression.** `Patient.gender = 'female'` could compile into an expression that checks the handle of the Patient with `d/compile-type-matcher`. It would work everywhere in an expression, also below `not` and `or`, but still visits each Patient and seeks in the index for each of them.
* **Caching the gender in the resource handle.** It would need a new index format for a single property.

### What to Split

* **Forms (chosen).** They are plain data, and #4944 guarantees that compiling the form of an expression gives an equal expression.
* **Expressions.** Each operator would need a new method of the `Expression` protocol, although only `and`, `or` and `equal` take part.

### How to Keep the Full Criterion

* **Keeping the leftover next to the expression (chosen).** Everything except the evaluation of populations uses the full expression without knowing about the split. In exchange, each step after the split has to process both.
* **Replacing the expression, unless a stratifier needs it.** The steps after the split would stay unchanged. But every use of a definition apart from populations would have to be found before the split, also those in the bodies of functions that stratifiers call. A use that is missed gives wrong strata.

### Mapping of Properties to Search Params

* **Hard-coded (chosen).** There is one property.
* **Derived from the expressions of the search params.** It would cover custom search params, but whether a comparison and a clause mean the same depends on the type of the search param and of the element, and would have to be decided for each combination.

## Future Work

* `in` with a list and `~` on `gender`, `Patient.gender.value` and further token properties like `Patient.active`.
* Comparisons of `birthDate` and `AgeInYears()` as date clauses.
* Replacing `exists` with a retrieve by a query over the Patients having such a resource.

## Verification

* Tests of the split as a pure function cover the table above, both orders of the operands, duplicate values and everything that has to stay leftover.
* A test compiles retrieves with a value set, compiles their forms again and checks that the display forms are equal.
* Measure tests compare populations over Patients with each gender, without gender and with a gender without value. They cover the report types `population`, `subject-list` and `subject`, stratifiers, a stratifier, a stratifier component and a stratifier function using the definition of a population, a parameter as value and a definition in the Unfiltered context referring to the criterion.
* The query `docs/performance/cql/patient-gender.cql` with the gender as parameter is added to the CQL performance queries and run once per gender, so that the durations can be compared before and after the change. The query `docs/performance/cql/patient-gender-observation-8310-5.cql` does the same for a gender combined with an Observation by `and`.
