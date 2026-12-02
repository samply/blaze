# Search Type

```
GET [base]/[type]?param1=value&...
POST [base]/[type]/_search
```

## Handling Errors

By default, Blaze ignores unknown or unsupported search parameters. If you prefer to get an error instead, you can set the `Prefer` header to `handling=strict`.

| Status Code                | Description                                                                                                                                             |
|----------------------------|---------------------------------------------------------------------------------------------------------------------------------------------------------|
| `400 Bad Request`          | A search parameter is unknown or unsupported and the `Prefer` header is set to `handling=strict`. The `OperationOutcome` details the search parameters. |
| `422 Unprocessable Entity` | The `_summary` parameter has an unsupported value, like `text` or `data`, and the `Prefer` header is set to `handling=strict`.                          |

All error responses contain an `OperationOutcome` with details in the body.

## Implemented Modifiers

The following search param modifiers are supported:

| Modifier     | Types     | Description                                                                                                                                                                                                                                                                                                                                                                                                           |
|--------------|-----------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `below`      | uri       | Tests whether the value in a resource is or is subsumed by the supplied parameter value (is-a, or hierarchical relationships).                                                                                                                                                                                                                                                                                        |
| `in`         | token     | The search parameter is a URI (relative or absolute) that identifies a value set, and the search parameter tests whether the coding is in the specified value set. The reference may be literal (to an address where the value set can be found) or logical (a reference to ValueSet.url). If the server can treat the reference as a literal URL, it does, else it tries to match known logical ValueSet.url values. |
| `identifier` | reference | Tests whether the `Reference.identifier` in a resource matches the supplied parameter value.                                                                                                                                                                                                                                                                                                                          |
| `:[type]`    | reference | Tests whether the value in a resource points to a resource of the supplied parameter type (e.g., `:Patient`).                                                                                                                                                                                                                                                                                                         |

See [search modifiers][4] for a complete list of modifiers

## Search Parameters

The following common search parameters, defined on all resources, are supported:

| Name           | Since  | Description                                |
|----------------|--------|--------------------------------------------|
| `_has`         |        | reverse chaining                           |
| `_id`          |        | logical resource id                        |
| `_lastUpdated` | 0.12.0 | date of last update                        |
| `_list`        |        | resources referenced by a list             |
| `_profile`     | 0.12.0 | profiles the resource claims to conform to |
| `_security`    | 1.11.0 | security labels applied to the resource    |
| `_source`      | 1.11.0 | where the resource comes from              |
| `_tag`         | 0.27.1 | tags applied to the resource               |

### _profile

Search for `Resource.meta.profile` is supported using the `_profile` search param with exact match or using the `below` modifier as in `_profile:below` with major and minor version prefix match. [Semver][1] is expected for version numbers so a search value of `<url>|1` will find all versions with major version `1` and a search value of `<url>|1.2` will find all versions with major version `1` and minor version `2`. Patch versions are not supported with the `below` modifier.

## Search Result Parameters

| Name             | Since  | Description                                                     |
|------------------|--------|-----------------------------------------------------------------|
| `_sort`          |        | see [Sorting](#sorting)                                         |
| `_count`         |        | the default page size is 50 and the maximum page size is 10.000 |
| `_include`       | 0.11.0 | supported, except the wildcard `*`                              |
| `_revinclude`    | 0.11.0 | supported, except the wildcard `*`                              |
| `_summary`       | 1.0.0  | `true`, `count` and `false` are supported                       |
| `_total`         | 0.31.0 | `accurate` is supported                                         |
| `_elements`      |        | fully supported                                                 |
| `_contained`     |        | not supported                                                   |
| `_containedType` |        | not supported                                                   |
| `__explain`      | 1.1.0  | see [Query Plan](#query-plan)                                   |

## Token in Modifier

The `in` modifier works only in case either the external or the internal terminology service is enabled. More information is available in the [Terminology Service](../../terminology-service.md) section.

### Value Set Expansion <Badge type="warning" text="Since 1.14.0"/>

Paging is stable under value set expansion. All pages of a search use the same expansion, also if the value set changes while paging.

A search with a value set that expands to no codes returns no resources.

## Date Search

When searching for date/time with a search parameter value without timezone like `2024` or `2024-02-16`, Blaze calculates the range of the search parameter values based on [UTC][2]. That means that a resource with a date/time value staring at `2024-01-01T00:00:00+01:00` will be not found by a search with `2024`. Please comment on [issue #1498](https://github.com/samply/blaze/issues/1498) if you like to have this situation improved.

## Geopositional Search

Blaze implements the [positional](https://hl7.org/fhir/R4/location.html#positional) search parameter `near` for resources with a geospatial position (i.e., Location). The search parameter takes a latitude, longitude, distance and unit as search parameter values in the form `longitude|latitude[|distance[|unit]]`. Defaults for `distance` and `unit` are `1` and `km`. The [Haversine formula](https://en.wikipedia.org/wiki/Haversine_formula) is used to calculate the distance between the search parameter value and the resource's location, which simplifies calculation by assuming a spherical earth and has an error of less than approximately 0.5%.

## Sorting

The special search parameter `_sort` supports the values `_id`, `_lastUpdated` and `-_lastUpdated`.

## Preferences

The search-type interaction honors the preference `handling`, also on paging requests. With `_summary=count`, it honors `respond-async` as well, see [Asynchronous Requests](../../api.md#asynchronous-requests). See [Preferences](../prefer.md).

The search-type interaction honors the preference `blaze.max-binary-size`. See [Maximum Binary Size](../prefer.md#maximum-binary-size). <Badge type="warning" text="Since 1.15.0"/>

## Paging

The search-type interaction supports paging which is described in depth in the separate [paging sessions](../../api.md#paging-sessions) section.

## Patient Search Optimization

Searches including both token parameters and patient references are optimized. For Blaze to detect such a query, the search value of the token parameter has to use the syntax `[system]|[code]`, and the reference has to be an unambiguous patient reference. The following search parameter URLs are possible:

### Patient Param

Here the [`patient`][3] search param, available for multiple resource types, ensures that references have to be patient references.

```
[base]/[type]?[token-param]=[system]|[code]&patient=[id]
``` 

### Subject Param with Patient Reference

Here the `Patient/` prefix in the reference ensures that the `id` is a patient ID.

```
[base]/[type]?[token-param]=[system]|[code]&[reference-param]=Patient/[id]
```

## Query Plan <Badge type="warning" text="Since 1.1"/>

To understand how Blaze executes a search, you can request a query plan by setting the `__explain` search parameter to `true`. The server will then return an `OperationOutcome` as the first entry in the result bundle, with the query plan contained in its `diagnostics` field.

The query plan follows this format:

```
[TYPE: <type>;] SCANS(<ordering>): <scans>; SEEKS: <seeks>
```

Here's what each part means:

*   **TYPE**: (Optional) The query execution type. Currently, the only possible value is `compartment`.
*   **SCANS**: A list of search parameters that will be resolved by the more performant index scanning method.
*   **ordering**: Specifies if the scans are `ordered` (the default) or `unordered`. Unordered scans are a fallback.
*   **SEEKS**: A list of search parameters that will be resolved by index seeking.

Blaze's query optimizer generally places `token` type search parameters in `SCANS` and all other types in `SEEKS`. If a query has multiple `token` parameters, the optimizer uses internal statistics to pick the most specific one (with the smallest index segment) for the `SCANS` part to ensure the best performance. The query engine will first perform the scan and then filter the results using the seeks. See [Order of the Scans](#order-of-the-scans) for queries with more than one scan.

**Example 1**

A `GET` request to `/Observation?status=final&date=2025&__explain=true` will result in the following `diagnostics` string in the `OperationOutcome`:

```
SCANS(ordered): status; SEEKS: date
```

The `status` search parameter is of type `token`, while the `date` search parameter is of type `date`. Therefore, `status` is used for scanning the index. The query execution will scan the `status` index for all Observation resources with a status of `final` and then check if the `effectiveDateTime` is in `2025` for each of those resources. This allows for efficient pagination, as subsequent pages can be retrieved quickly by seeking to the correct starting point in the `status` index.

**Example 2**

A `GET` request to `/Observation?status=final&code=http://loinc.org|9843-4&__explain=true` will result in the following `diagnostics` string in the `OperationOutcome`:

```
SCANS(ordered): code; SEEKS: status
```

Both the `status` and `code` search parameters are of type `token`. However, the index segment for the LOINC code `9843-4` is much smaller than for the status `final`, because fewer Observation resources contain that LOINC code. The query execution will scan the `code` index for all Observation resources with the code `http://loinc.org|9843-4` and then check for each of those resources if the `status` is `final`. This allows for efficient pagination, as subsequent pages can be retrieved quickly by seeking to the correct starting point in the `code` index.

### Order of the Scans <Badge type="warning" text="Since 1.15.0"/>

If `SCANS` lists more than one search parameter, the query engine intersects their scans. The scans are listed in the order of the intersection: by ascending estimated size of their index segments, the smallest one first. The first scan reads its index segment, and every other scan only skips forward to the resources all scans before it have found. Search parameters with index segments of the same estimated size keep the order of the query.

**Example 3**

A `GET` request to `/Condition?clinical-status=active&code=http://snomed.info/sct|38341003&__explain=true` will result in the following `diagnostics` string in the `OperationOutcome`, in a database in which fewer Conditions have the SNOMED CT code `38341003` (hypertensive disorder) than the clinical status `active`, but not 10 times fewer:

```
SCANS(ordered): code, clinical-status; SEEKS: NONE
```

Both search parameters are scanned, because their index segments differ in size by less than a factor of 10. The `code` scan is listed first, although `clinical-status` comes first in the query, because its index segment is smaller. The query execution scans the `code` index and skips forward in the `clinical-status` index to each Condition found, checking whether it's active.

[1]: <https://semver.org>
[2]: <https://en.wikipedia.org/wiki/Coordinated_Universal_Time>
[3]: <https://hl7.org/fhir/R4/searchparameter-registry.html#clinical-patient>
[4]: https://hl7.org/fhir/R4/search.html#modifiers
