# CQL

## Compilation and Evaluation Pipeline

```
╭───────────────────────╮
│ CQL → ELM Translation │
╰───────────┬───────────╯
╭───────────┴───────────╮
│      ELM Parsing      │
╰───────────┬───────────╯
╭───────────┴───────────╮
│ Parameter Resolution  │
╰───────────┬───────────╯
╭───────────┴───────────╮
│   Form Compilation    │
╰───────────┬───────────╯
╭───────────┴───────────╮
│  Unfiltered Context   │ 
│      Evaluation       │
╰───────────┬───────────╯
╭───────────┴───────────╮
│   Patient Criteria    │
│     Optimization      │
╰───────────┬───────────╯
╭───────────┴───────────╮
│ Reference Resolution  │
╰───────────┬───────────╯
╭───────────┴───────────╮
│     Optimization      │
╰───────────┬───────────╯
╭───────────┴───────────╮
│  Bloom filter attach  │
╰───────────┬───────────╯
╭───────────┴───────────╮
│   Parallel Patient    │ 
│  Context Evaluation   │
╰───────────────────────╯            
```

```
╭──────────────╮   ╭───────────────────────────────╮  ╭────────────────────────╮
│   Patient    │   │   MedicationAdministration    │  │   Medciation: ATC 1234 │ 
╰──────────────╯   ╰───────────────────────────────╯  ╰────────────────────────╯ 

╭──────────────╮   ╭───────────────────────────────╮
│   Patient    │   │   Observation: loinc 788-7    │
╰──────────────╯   ╰───────────────────────────────╯

```

### CQL → ELM Translation

The Expression Logical Model (ELM) is the abstract syntax tree (AST) form of CQL. Blaze uses the CQL → ELM translator from the [Clinical Quality Framework][1] project. After that translation, the ELM expressions are available in JSON form and are parsed into Clojure data structures. The function doing this is `blaze.cql.translator/translate`.

### ELM Parsing

The ELM expressions of the library are parsed into [forms](#forms). Parsing resolves the names of the library, like code systems, value sets and expression and function definitions, and does no I/O, so that the parsed library depends only on the ELM library. The function used is `blaze.elm.compiler.library/parse-library`.

### Parameter Resolution

The references to parameters in the forms are replaced by the forms of their values. A parameter gets the value supplied with the request, its default if no value is supplied, or null if it has neither. Parameter resolution is part of `blaze.elm.compiler.library/compile-library`.

### Form Compilation

The forms are compiled into instances of the `blaze.elm.compiler.core/Expression` protocol. During this compilation, most operators with static operands are evaluated, value sets are expanded and database queries are compiled. The database node is used during that compilation. The function used is `blaze.elm.compiler.library/compile-library`.

### Unfiltered Context Evaluation

The expressions in the Unfiltered context are evaluated once and replaced by their results. The function used is `blaze.elm.compiler.library/eval-unfiltered`.

### Patient Criteria Optimization

A criterion of a population is evaluated on all Patients. If it tests a property of the Patient itself, every Patient resource has to be loaded. So the parts of a criterion that the database can search for are put into a type query, whose results are the Patients the rest of the criterion, the leftover, is evaluated on.

The form of the criterion is split into search clauses and the leftover by these rules:

| Form                                  | Clauses                                              | Leftover                    |
|---------------------------------------|------------------------------------------------------|-----------------------------|
| `Patient.gender` equal to a string    | `["gender" "female"]`                                | `true`                      |
| `or` of such comparisons              | one clause with all values, like `["gender" "female" "male"]` | `true`             |
| `and`                                 | the clauses of both operands without duplicates      | `and` of both leftovers     |
| everything else                       | none                                                 | the form itself             |

For example, the criterion `Patient.gender = 'female' and exists [Condition]` is evaluated by searching for female Patients and evaluating `exists [Condition]` on them. If the leftover is `true` and only the number of Patients is needed, the database counts the Patients without visiting them.

The type query and the leftover only tell for which Patients a criterion is true, and not whether it is false or null for the others. So only the evaluation of populations uses them, and only the criteria of populations are split. The definition also keeps its full expression, which is used by stratifiers and functions. If the measure is evaluated on a single subject, no criterion is split. The function used is `blaze.elm.compiler.library/optimize-patient-criteria`.

## Expression Cache

* bloom filter
  * the set we like to build is the set of expressions returning true
  * if the bloom filter returns false, we can be sure that the expression is not in the set of expressions returning true, so it will certainly return false
  * the number of expressions returning true is far less then the number of expressions returning false
  * we'll fill the Bloom filter with the expressions that returned true
  * the problem is the following
    * if we don't have filled the filter with all expression, the answer we get has no value
      * we don't know whether the expression isn't in the set because we didn't put it there or because if returned false
  * but we could use two filters
    * one for all expressions returning true and one for all returning false
    * if the expression isn't in both filters, it is new and so we have the evaluate it
  * we could use a bloom filter for each expression
    * then we would see whether we have a bloom filter or not
    * we would insert Patients for which the expression returns true
    * the first query evaluation is only used for insertion
    * after that we mark the filter as ready for query
    * now we can determine whether a expression is not true for a certain Patient
    * 

* we'll use one Bloom filter per expression
* that Bloom filters will be stored in a Caffeine cache by expression hash
  * the expression hash covers the codes of expanded value sets, so that a Bloom filter created with an outdated expansion isn't used
* each Bloom filter will be assigned the t of its creation
* the Bloom filters of all expressions of a query will be collected at the start of the query evaluation
* if a Bloom filter isn't found, its calculation will be queued and carried out asynchronously
* existing Bloom filters are immutable and will be used in query evaluation
  * the Patient ID will be used to test whether this Patient isn't in the Bloom filter
  * if the Patient ID wasn't found, the expression will return false
  * if the Patient ID is found, the expression will be evaluated normally

### Bloom Filter Calculation

* the Bloom filter will be calculated for a particular exists expression
* only exists expressions depending on nothing else than the patient and the resources related to it can have a Bloom filter, which excludes those using operands of a function or retrieves of the Unfiltered context in a function
* it will be calculated based on a database with a particular t
* that t will be assigned to the Bloom filter
* the calculation will evaluate the expression for each patent of the database
* the IDs of Patients for which the expression returns true will be put into the Bloom filter

## Or Expressions

Expressions like:

```
define InInitialPopulation:
  exists [Observation] or
  exists [Condition] or
  exists [Encounter] or
  exists [Specimen]
```

are compiled to Blaze expressions:

```clojure
(or
 (or
  (or
   (exists
    (retrieve-related "Patient" (context-resource) "Observation"))
   (exists
    (retrieve-related "Patient" (context-resource) "Condition")))
  (exists
   (retrieve-related "Patient" (context-resource) "Encounter")))
 (exists
  (retrieve-related "Patient" (context-resource) "Specimen")))
```

which can be represented as the following tree

```
     ^
   ^  |
 ^  | |
O C E S 
```

```
 ^
|  ^   
| |  ^  
S E C O  
```

## Forms

Blaze represents CQL expressions as forms, Clojure data like `(exists (retrieve-related "Patient" (context-resource) "Observation"))`. The parser turns ELM into forms and the form compiler turns forms into expressions. The form of a compiled expression, returned by `blaze.elm.compiler/form`, compiles into an equal expression again. Expressions are equal if their forms are equal, and the Bloom filters of the expression cache are stored under the hash of the printed form.

### Shapes of Forms

* **Literal values** like `1`, `1.5M`, `"foo"`, `true` and `nil`, and evaluated values like `#system/date"2020"`, are their own forms.
* **Vectors** like `[1 2 3]` are lists. A vector compiles into a list expression evaluating its elements.
* **Maps** with keyword keys like `{:a 1}` are tuples.
* **Properties** are lists headed by a keyword, like `(:gender P)`.
* **Operators** are lists headed by a symbol naming the operator, followed by the forms of its operands, like `(add 1 x)`. Operators without operands, like `(now)`, are lists as well.
* **Function calls** are an anonymous function applied to its operands, like `((fn [x] (add x 1)) 2)`. The name of the function is kept as metadata and shown by `blaze.elm.compiler.core/display-form`, like `(call "Inc" 2)`.
* **Identifiers**, the aliases of queries and the operands of functions, are symbols, like `P`. An identifier whose name isn't of the form `[A-Za-z_][A-Za-z0-9_]*`, or is one of `nil`, `true` and `false`, is bound by the string of its name, like `(fn ["my alias"] ...)`, and referenced by `(ref "my alias")`.
* **Types** are symbols in the namespace `elm`, like `elm/integer` and `elm/date-time`, for the types of ELM, in the namespace `fhir`, like `fhir/Patient`, for the types of FHIR, and `(list T)` for lists of the type `T`.

### Parsed and Compiled Forms

Parsing resolves the names of the library and does no I/O. A reference to a parameter is parsed into `(param-ref "Name")`. Before compiling, the parameter references of all definitions are replaced by the form of the supplied value of the parameter, by the form of its default if no value is supplied, or by `nil` if it has neither. A `param-ref` form can't be compiled.

The form compiler builds the expressions. It evaluates most operators with static operands, so that the form of the compiled expression can differ from the parsed form. For example, `(add 1 2)` compiles into `3` and `(start (interval elm/date true (date 2020 1 1) (date 2020 12 31) true))` into `#system/date"2020-01-01"`. The compiler also expands value sets in the clauses of retrieves, so that the compiled form holds the codes of the expansion. The display form shows the value set instead.

Some operators stay expressions also with static operands, like the aggregate functions, `concatenate`, `coalesce`, `case`, `as`, `substring`, function calls and queries.

If the evaluation of an operator with static operands fails, like `(singleton-from [1 2])`, the operator stays an expression. So the error comes up when the expression is evaluated, and only the definitions using it fail.

### Retrieves

A retrieve in the Unfiltered context is `(retrieve "Observation" clauses)`. In other contexts, a retrieve is `(retrieve-related "Patient" (context-resource) "Observation" clauses)`, which returns the resources of type `Observation` related to the `Patient` resource of the context. `(context-resource)` evaluates to the resource of the context. A retrieve of a related context, like `[Patient -> Observation]`, has the form of the related resource in place of `(context-resource)`. A retrieve of the resource of the context itself, like `[Patient]` in the Patient context, is `(retrieve-resource)`.

The optional clauses are FHIR search clauses, like `[["code" "http://loinc.org|8480-6"]]`. A value set is the clause `["code:in" "http://value-set-url"]`, which the compiler expands into the codes of the value set.

### Intervals

An interval selector is `(interval type low-closed low high high-closed)`, where `type` is the type of its points, like `elm/integer`, and `low-closed` and `high-closed` are booleans or forms of expressions evaluating to booleans. A bound is open only if its closedness is `false`. An interval with static bounds compiles into an interval value. The form of an interval value with both bounds is `(interval low high)`, like `(interval 1 5)`. An interval value with an unknown bound has the full form, like `(interval elm/long false nil 5 true)`. The type is `elm/long`, because integers are represented as longs.

### Queries

A query with one source is one of:

* `(vector-query xform source)` returns a vector of the elements of `source` transformed by `xform`.
* `(eduction-query xform source)` returns a lazy collection, used where the query result is only partially consumed, like inside `exists`.
* `(sorted-vector-query xform source sort-by)` returns a vector sorted by `sort-by`, which is a direction to sort by the elements, or a vector of a direction and an expression, like `[asc expr]`, to sort by the value of `expr` on each element. The direction is one of `asc`, `ascending`, `desc` and `descending`.

The `xform` is a transducer form built from:

* `(filter (fn [A] condition))` keeps the elements for which `condition` is true. The symbol `A` is the alias of the source.
* `(filter (fn [A] (exists (fn [B] such-that) source)))` keeps the elements having a related element in `source`, as of a `with` clause. `not-exists` in place of `exists` is a `without` clause.
* `(map (fn [A] expr))` returns `expr` for each element.
* `distinct` removes duplicates.
* `(matcher clauses)` keeps the resources matching the FHIR search `clauses`. The compiler optimizes filters on references into matchers.
* `(comp xform ...)` composes transducers.

A query without transducer is the form of its source.

### Structured Values

| Form                    | ELM        | Description                                                              |
|-------------------------|------------|--------------------------------------------------------------------------|
| `(instance type elems)` | `Instance` | An instance of the FHIR `type`, like `fhir/Coding`, or a code if `type` is `elm/code`, the only ELM type, with the elements of the map `elems`. |

### Clinical Values

| Form                             | ELM                                 | Description                                                    |
|----------------------------------|-------------------------------------|----------------------------------------------------------------|
| `(code system version code)`     | `Code`, `CodeRef`                   | A code. The `version` can be `nil`.                            |
| `(code-system system version)`   | `CodeSystemRef`                     | A code system. The `version` is optional.                      |
| `(concept code ...)`             | `Concept`, `ConceptRef`             | A concept of the `code` forms.                                 |
| `(quantity value unit)`          | `Quantity`                          | A quantity. Calendar durations like `"year"` are periods.      |
| `(ratio numerator denominator)`  | `Ratio`                             | A ratio of two `quantity` forms.                               |
| `(value-set url)`                | `ValueSetRef`                       | A value set.                                                   |

### Type Operators

| Form                                | ELM                     | Description                                                                 |
|-------------------------------------|-------------------------|-----------------------------------------------------------------------------|
| `(as type x)`                       | `As`                    | `x` if it is of `type`, null otherwise.                                     |
| `(can-convert-quantity x unit)`     | `CanConvertQuantity`    |                                                                             |
| `(children x)`                      | `Children`              |                                                                             |
| `(convert-quantity x unit)`         | `ConvertQuantity`       |                                                                             |
| `(converts-to-boolean x)`           | `ConvertsToBoolean`     |                                                                             |
| `(converts-to-date x)`              | `ConvertsToDate`        |                                                                             |
| `(converts-to-date-time x)`         | `ConvertsToDateTime`    |                                                                             |
| `(converts-to-decimal x)`           | `ConvertsToDecimal`     |                                                                             |
| `(converts-to-integer x)`           | `ConvertsToInteger`     |                                                                             |
| `(converts-to-long x)`              | `ConvertsToLong`        |                                                                             |
| `(converts-to-quantity x)`          | `ConvertsToQuantity`    |                                                                             |
| `(converts-to-ratio x)`             | `ConvertsToRatio`       |                                                                             |
| `(converts-to-string x)`            | `ConvertsToString`      |                                                                             |
| `(converts-to-time x)`              | `ConvertsToTime`        |                                                                             |
| `(descendents x)`                   | `Descendents`           |                                                                             |
| `(is type x)`                       | `Is`                    | Whether `x` is of `type`.                                                   |
| `(to-boolean x)`                    | `ToBoolean`             |                                                                             |
| `(to-chars x)`                      | `ToChars`               |                                                                             |
| `(to-concept x)`                    | `ToConcept`             |                                                                             |
| `(to-date x)`                       | `ToDate`                |                                                                             |
| `(to-date-time x)`                  | `ToDateTime`            |                                                                             |
| `(to-decimal x)`                    | `ToDecimal`             |                                                                             |
| `(to-integer x)`                    | `ToInteger`             |                                                                             |
| `(to-list x)`                       | `ToList`                |                                                                             |
| `(to-long x)`                       | `ToLong`                |                                                                             |
| `(to-quantity x)`                   | `ToQuantity`            |                                                                             |
| `(to-ratio x)`                      | `ToRatio`               |                                                                             |
| `(to-string x)`                     | `ToString`              |                                                                             |
| `(to-time x)`                       | `ToTime`                |                                                                             |

### Nullological Operators

| Form                 | ELM        | Description                                                                         |
|----------------------|------------|-------------------------------------------------------------------------------------|
| `(coalesce x ...)`   | `Coalesce` | The first non-null operand. With one operand, the first non-null element of the list `x`. |
| `(is-false x)`       | `IsFalse`  |                                                                                     |
| `(is-null x)`        | `IsNull`   |                                                                                     |
| `(is-true x)`        | `IsTrue`   |                                                                                     |

### Logical Operators

| Form        | ELM                | Description                               |
|-------------|--------------------|-------------------------------------------|
| `(and a b)` | `And`              |                                           |
| `(not x)`   | `Not`              |                                           |
| `(or a b)`  | `Or`, `Implies`    | `Implies` is normalized into `or` and `not`. |
| `(xor a b)` | `Xor`              |                                           |

### Conditional Operators

| Form                                  | ELM    | Description                                                                                               |
|---------------------------------------|--------|-----------------------------------------------------------------------------------------------------------|
| `(case comparand when then ... else)` | `Case` | The `then` of the first `when` equal to `comparand`, else `else`. Without `comparand`, so with an odd number of operands, the `then` of the first true `when`. |
| `(if condition then else)`            | `If`   |                                                                                                           |

### Comparison Operators

| Form                       | ELM                        | Description                             |
|----------------------------|----------------------------|-----------------------------------------|
| `(equal a b)`              | `Equal`, `NotEqual`        | `NotEqual` is normalized into `not` and `equal`. |
| `(equivalent a b)`         | `Equivalent`               |                                         |
| `(greater a b)`            | `Greater`                  |                                         |
| `(greater-or-equal a b)`   | `GreaterOrEqual`           |                                         |
| `(less a b)`               | `Less`                     |                                         |
| `(less-or-equal a b)`      | `LessOrEqual`              |                                         |

### Arithmetic Operators

| Form                         | ELM              | Description                                  |
|------------------------------|------------------|----------------------------------------------|
| `(abs x)`                    | `Abs`            |                                              |
| `(add a b)`                  | `Add`            |                                              |
| `(ceiling x)`                | `Ceiling`        |                                              |
| `(divide a b)`               | `Divide`         |                                              |
| `(exp x)`                    | `Exp`            |                                              |
| `(floor x)`                  | `Floor`          |                                              |
| `(ln x)`                     | `Ln`             |                                              |
| `(log x base)`               | `Log`            |                                              |
| `(max-value type)`           | `MaxValue`       | The maximum value of the ELM `type`.         |
| `(min-value type)`           | `MinValue`       | The minimum value of the ELM `type`.         |
| `(modulo a b)`               | `Modulo`         |                                              |
| `(multiply a b)`             | `Multiply`       |                                              |
| `(negate x)`                 | `Negate`         |                                              |
| `(power x exponent)`         | `Power`          |                                              |
| `(predecessor x)`            | `Predecessor`    |                                              |
| `(round x precision)`        | `Round`          | The `precision` is optional.                 |
| `(subtract a b)`             | `Subtract`       |                                              |
| `(successor x)`              | `Successor`      |                                              |
| `(truncate x)`               | `Truncate`       |                                              |
| `(truncated-divide a b)`     | `TruncatedDivide`|                                              |

### String Operators

| Form                                       | ELM              | Description                                   |
|--------------------------------------------|------------------|-----------------------------------------------|
| `(combine source separator)`               | `Combine`        | The `separator` is optional.                  |
| `(concatenate s ...)`                      | `Concatenate`    |                                               |
| `(ends-with s suffix)`                     | `EndsWith`       |                                               |
| `(indexer x index)`                        | `Indexer`        | The element of the string or list `x` at `index`. |
| `(last-position-of pattern s)`             | `LastPositionOf` |                                               |
| `(length x)`                               | `Length`         |                                               |
| `(lower s)`                                | `Lower`          |                                               |
| `(matches s pattern)`                      | `Matches`        |                                               |
| `(position-of pattern s)`                  | `PositionOf`     |                                               |
| `(replace-matches s pattern substitution)` | `ReplaceMatches` |                                               |
| `(split s separator)`                      | `Split`          |                                               |
| `(starts-with s prefix)`                   | `StartsWith`     |                                               |
| `(substring s start length)`               | `Substring`      | The `length` is optional.                     |
| `(upper s)`                                | `Upper`          |                                               |

### Date and Time Operators

| Form                                             | ELM                         | Description                                                             |
|--------------------------------------------------|-----------------------------|-------------------------------------------------------------------------|
| `(date year month day)`                          | `Date`                      | Trailing components are optional.                                       |
| `(date-from x)`                                  | `DateFrom`                  |                                                                         |
| `(date-time year month day hour ...)`            | `DateTime`                  | Up to `year month day hour minute second millisecond timezone-offset`. Trailing components are optional. |
| `(date-time-component-from x precision)`         | `DateTimeComponentFrom`     | The component of `x` with `precision`, like `"Hour"`.                   |
| `(difference-between a b precision)`             | `DifferenceBetween`         |                                                                         |
| `(duration-between a b precision)`               | `DurationBetween`           |                                                                         |
| `(now)`                                          | `Now`                       |                                                                         |
| `(same-as a b precision)`                        | `SameAs`                    | The `precision` is optional.                                            |
| `(same-or-after a b precision)`                  | `SameOrAfter`               | The `precision` is optional.                                            |
| `(same-or-before a b precision)`                 | `SameOrBefore`              | The `precision` is optional.                                            |
| `(time hour minute second millisecond)`          | `Time`                      | Trailing components are optional.                                       |
| `(time-of-day)`                                  | `TimeOfDay`                 |                                                                         |
| `(today)`                                        | `Today`                     |                                                                         |

### Interval Operators

| Form                                     | ELM                                  | Description                                                                         |
|------------------------------------------|--------------------------------------|-------------------------------------------------------------------------------------|
| `(interval type lc low high hc)`         | `Interval`                           | See [Intervals](#intervals).                                                        |
| `(after a b precision)`                  | `After`                              | The `precision` is optional.                                                        |
| `(before a b precision)`                 | `Before`                             | The `precision` is optional.                                                        |
| `(collapse source per)`                  | `Collapse`                           |                                                                                     |
| `(contains x element precision)`         | `Contains`, `In`                     | `In` is normalized into `contains`. The `precision` is optional.                    |
| `(end x)`                                | `End`                                |                                                                                     |
| `(ends a b precision)`                   | `Ends`                               | The `precision` is optional.                                                        |
| `(except a b)`                           | `Except`                             |                                                                                     |
| `(includes a b precision)`               | `Includes`, `IncludedIn`             | `IncludedIn` is normalized into `includes`. The `precision` is optional.            |
| `(intersect a b)`                        | `Intersect`                          |                                                                                     |
| `(meets-after a b precision)`            | `MeetsAfter`, `Meets`                | `Meets` is normalized into `or` of `meets-before` and `meets-after`.                |
| `(meets-before a b precision)`           | `MeetsBefore`, `Meets`               | The `precision` is optional.                                                        |
| `(overlaps a b precision)`               | `Overlaps`                           | The `precision` is optional.                                                        |
| `(point-from x)`                         | `PointFrom`                          |                                                                                     |
| `(proper-contains x element precision)`  | `ProperContains`, `ProperIn`, `OverlapsBefore`, `OverlapsAfter` | `ProperIn` is normalized into `proper-contains`. `OverlapsBefore` and `OverlapsAfter` are normalized into `proper-contains` of the start or end of the second interval. The `precision` is optional. |
| `(proper-includes a b precision)`        | `ProperIncludes`, `ProperIncludedIn` | `ProperIncludedIn` is normalized into `proper-includes`. The `precision` is optional. |
| `(start x)`                              | `Start`                              |                                                                                     |
| `(starts a b precision)`                 | `Starts`                             | The `precision` is optional.                                                        |
| `(union a b)`                            | `Union`                              |                                                                                     |
| `(width x)`                              | `Width`                              |                                                                                     |

### List Operators

| Form                                   | ELM             | Description                                                                                  |
|----------------------------------------|-----------------|----------------------------------------------------------------------------------------------|
| `(current)`                            | `Current`       | The element of the current scope. A `Current` with scope is the symbol of the scope.        |
| `(distinct x)`                         | `Distinct`      |                                                                                              |
| `(exists x)`                           | `Exists`        |                                                                                              |
| `(filter source condition A)`          | `Filter`        | The elements of `source` for which `condition` is true, with the scope `A` bound to the element. The scope is optional. |
| `(first x)`                            | `First`         |                                                                                              |
| `(flatten x)`                          | `Flatten`       |                                                                                              |
| `(for-each source element A)`          | `ForEach`       | The `element` for each element of `source`, with the scope `A` bound to the element. The scope is optional. |
| `(index-of source element)`            | `IndexOf`       |                                                                                              |
| `(last x)`                             | `Last`          |                                                                                              |
| `(singleton-from x)`                   | `SingletonFrom` |                                                                                              |
| `(slice source start end)`             | `Slice`         |                                                                                              |
| `(sort source direction)`              | `Sort`          | The `direction` is one of `:asc`, `:ascending`, `:desc` and `:descending`. Sorting by expressions isn't supported.               |
| `(times a b)`                          | `Times`         |                                                                                              |

### Aggregate Functions

| Form                         | ELM                  | Description |
|------------------------------|----------------------|-------------|
| `(all-true x)`               | `AllTrue`            |             |
| `(any-true x)`               | `AnyTrue`            |             |
| `(avg x)`                    | `Avg`                |             |
| `(count x)`                  | `Count`              |             |
| `(geometric-mean x)`         | `GeometricMean`      |             |
| `(max x)`                    | `Max`                |             |
| `(median x)`                 | `Median`             |             |
| `(min x)`                    | `Min`                |             |
| `(mode x)`                   | `Mode`               |             |
| `(population-std-dev x)`     | `PopulationStdDev`   |             |
| `(population-variance x)`    | `PopulationVariance` |             |
| `(product x)`                | `Product`            |             |
| `(std-dev x)`                | `StdDev`             |             |
| `(sum x)`                    | `Sum`                |             |
| `(variance x)`               | `Variance`           |             |

### Clinical Operators

| Form                                             | ELM                            | Description                                                  |
|--------------------------------------------------|--------------------------------|--------------------------------------------------------------|
| `(calculate-age-at birth-date as-of precision)`  | `CalculateAgeAt`, `CalculateAge` | `CalculateAge` is normalized into `CalculateAgeAt` with `(today)`. |
| `(in-code-system code code-system)`              | `InCodeSystem`                 |                                                              |
| `(in-value-set code value-set)`                  | `InValueSet`                   |                                                              |

### Queries and Identifiers

| Form                                       | ELM                            | Description                                                         |
|--------------------------------------------|--------------------------------|---------------------------------------------------------------------|
| `(vector-query xform source)`              | `Query`                        | See [Queries](#queries).                                            |
| `(eduction-query xform source)`            | `Query`                        | See [Queries](#queries).                                            |
| `(sorted-vector-query xform source sort-by)` | `Query`                      | See [Queries](#queries).                                            |
| `(ref "name")`                             | `AliasRef`, `OperandRef`       | A reference to an identifier that isn't a valid symbol.             |

An `IdentifierRef` `key` is the property `(:key (current))`.

### External Data

| Form                                                  | ELM        | Description                                  |
|-------------------------------------------------------|------------|----------------------------------------------|
| `(retrieve type clauses)`                             | `Retrieve` | See [Retrieves](#retrieves).                 |
| `(retrieve-related context-type resource type clauses)` | `Retrieve` | See [Retrieves](#retrieves).               |
| `(retrieve-resource)`                                 | `Retrieve` | The resource of the context in a list.       |
| `(context-resource)`                                  | `Retrieve` | The resource of the context, used in `retrieve-related`. |

### Reusing Logic

| Form                                 | ELM             | Description                                                                                                   |
|--------------------------------------|-----------------|---------------------------------------------------------------------------------------------------------------|
| `(expr-ref "name")`                  | `ExpressionRef` | The value of the expression definition with `name`.                                                           |
| `(expr-ref-each "context" "name")`   | `ExpressionRef` | The values of the expression definition with `name` of `context` for all resources of `context`, referenced from the Unfiltered context. |
| `(call "name" x)`                    | `FunctionRef`   | A FHIRHelpers function implemented natively, like `(call "ToString" x)`. Calls of other functions are function call forms, see [Shapes of Forms](#shapes-of-forms). |

[1]: <https://github.com/cqframework>
