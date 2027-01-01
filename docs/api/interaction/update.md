# Update

The update interaction creates a new current version for an existing resource or creates an initial version if no resource already exists for the given id.

```
PUT [base]/[type]/[id]
```

> [!NOTE]
> Blaze runs all writes as transactions one at a time in a single total order (actual serial execution). A transaction can only start once the previous one has finished, so a large transaction blocks all smaller ones — including this update — until it completes. See [Actual Serial Execution](../../architecture.md#actual-serial-execution) for details.

The request body has to be a resource with an `id` element that matches the `[id]` in the URL. If the `id` is missing or doesn't match, Blaze returns a `400 Bad Request` with an `OperationOutcome`. Any `meta.versionId` and `meta.lastUpdated` values in the request body are ignored.

A [choice element](https://hl7.org/fhir/R4/formats.html#choice) like `Observation.value[x]` can have a value of only one type. If the request body contains values of different types, like `valueQuantity` and `valueString`, Blaze returns a `400 Bad Request` with an `OperationOutcome`. <Badge type="warning" text="Since 1.15.0"/>

On success, Blaze returns either a `200 OK` if an already existing resource was updated or a `201 Created` if a new resource was created. In both cases the response contains an `ETag` header with the version id of the resource and a `Last-Modified` header. On creation, a `Location` header with the version-specific URL of the resource is returned as well.

By default, the response body contains the updated resource. This can be controlled with the [`Prefer`](../prefer.md) header:

| Value                        | Description                                                   |
|------------------------------|---------------------------------------------------------------|
| `return=representation`      | Return the updated resource (default).                        |
| `return=minimal`             | Return no body.                                               |
| `return=OperationOutcome`    | Return an `OperationOutcome` instead of the resource.         |

With `return=representation`, the update interaction honors the preference `blaze.max-binary-size`. See [Maximum Binary Size](../prefer.md#maximum-binary-size). <Badge type="warning" text="Since 1.15.0"/>

## Update as Create

Blaze allows a client to create a resource with a client-assigned id by updating a resource that doesn't exist yet. In this case an initial version of the resource is created and a `201 Created` is returned. Blaze advertises this behaviour with `CapabilityStatement.rest.resource.updateCreate` set to `true`.

## Identical Content

Blaze keeps track over the history of all updates of each resource. However, if the content of the resource update is equal to the current version of the resource, no new history entry is created. Usually such identical content updates will only cost a very small amount of transaction handling storage but no additional resource or index storage.

Such an update returns a `200 OK` with the version id of the current version in the `ETag` header. This also applies if several clients create the same resource with identical content at the same time. Only the client whose update created the resource gets a `201 Created`.

## Managing Resource Contention

In order to prevent lost updates, a client can perform a version-aware update by sending an `If-Match` header with the version id of the resource it expects to update:

```
If-Match: W/"23"
```

Blaze only performs the update if the current version id of the resource matches one of the version ids in the `If-Match` header. Otherwise it returns a `412 Precondition Failed`. A comma-separated list of version ids is supported, in which case the update succeeds if any of the version ids matches the current one.

If the update is only allowed as long as a condition on several resources is met, see [Preserving Invariants Across Requests](../../consistency.md#preserving-invariants-across-requests).

## Read-Only Resources

Some resources like base FHIR StructureDefinition resources are read-only and can't be updated. That resources contain two tags with code `read-only` — one with the system [`https://blaze-server.org/fhir/CodeSystem/AccessControl`](/fhir/en/CodeSystem-AccessControl.html){target="_self"} and one with the legacy system `https://samply.github.io/blaze/fhir/CodeSystem/AccessControl`. Blaze emits both so that downgrading to an older Blaze version, which enforces read-only via the legacy tag, keeps these resources protected; the legacy tag will be removed in the next major version (v2).

Resources a client tagged `read-only` before version 1.14.0 stay read-only as well.

## Internal Resources <Badge type="warning" text="Since 1.14.0"/>

Resources Blaze owns itself can carry the security label `internal` with the system `https://blaze-server.org/fhir/CodeSystem/AccessControl` in `meta.security`. Such resources can't be updated. Blaze returns a `409 Conflict` with an `OperationOutcome` instead.

## Access Control Codes <Badge type="warning" text="Since 1.14.0"/>

The codes of the CodeSystem `https://blaze-server.org/fhir/CodeSystem/AccessControl` belong to Blaze alone. Blaze uses them to label resources it owns itself, like base FHIR StructureDefinition resources, which are tagged `read-only`. Clients can't set them. So a resource carrying any code of that CodeSystem, or of its legacy system `https://samply.github.io/blaze/fhir/CodeSystem/AccessControl`, in `meta.tag` or in `meta.security` can't be written by an update. Blaze returns a `409 Conflict` with an `OperationOutcome` instead. This also applies to copies of Blaze-owned resources that still carry the `read-only` tag, so these codes have to be removed before writing such a copy.

Writing a read-only or internal resource back with [identical content](#identical-content) still succeeds, because it doesn't change the resource.

## Conditional Update

Blaze supports the wildcard variant of the [conditional update][1] using an `If-None-Match: *` header. With this header, the update is only performed if no version of the resource exists yet. If a resource with the given id already exists, Blaze returns a `412 Precondition Failed` instead of overwriting it:

```
If-None-Match: *
```

This is useful to safely create a resource with a client-assigned id without risking to overwrite an already existing one.

The general, search-based conditional update via `PUT [base]/[type]?[search parameters]` is not implemented yet. Accordingly Blaze advertises `CapabilityStatement.rest.resource.conditionalUpdate` as `false`. Please see issue [#361](https://github.com/samply/blaze/issues/361) for more information.

[1]: <https://hl7.org/fhir/http.html#cond-update>
