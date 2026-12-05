# Conditional Delete

The conditional delete operation allows deleting all resources matching certain criteria. The same search parameter as in the search type interaction can be used. The search is always strict, so it will fail on any unknown search parameter.

```
DELETE [base]/[type]?[search parameters]
```

By default, delete is only performed if one resource matches. However, it's possible to allow deleting multiple resources by setting the [environment variable](../../deployment/environment-variables.md) `ALLOW_MULTIPLE_DELETE` to `true`.

> [!NOTE]
> Blaze runs all writes as transactions one at a time in a single total order (actual serial execution). A transaction can only start once the previous one has finished, so a conditional delete matching many resources becomes one large transaction that blocks all smaller ones until it completes. See [Actual Serial Execution](../../architecture.md#actual-serial-execution) for details.

> [!NOTE]
> Due to stability concerns, there is a fix limit of 10,000 resources that can be deleted by this interaction. In case more than 10,000 resources match, an OperationOutcome with code `too-costly` is returned.

The successful response will have the status code `204 No Content` with no payload by default. However, it's possible to specify a return preference of `OperationOutcome` by setting the `Prefer` header to `return=OperationOutcome`. In this case a success OperationOutcome with a diagnostic of the number of deleted resources is returned and the `Preference-Applied` header lists `return=OperationOutcome`. Other values of `return` are ignored and not listed. See [Preferences](../prefer.md).

### Example

```json 
{
  "resourceType": "OperationOutcome",
  "issue": [
    {
      "severity": "success",
      "code": "success",
      "diagnostics": "Successfully deleted 120 Provenances."
    }
  ]
}
```

## Value Sets <Badge type="warning" text="Since 1.14.0"/>

Search parameters with the `in` modifier are expanded. If all value sets of a search parameter expand to no codes, no resource can match, so nothing would ever be deleted. Because such a condition is most likely a mistake, Blaze returns a `422 Unprocessable Entity` with an `OperationOutcome` naming the value set and deletes nothing.

Because the condition is stored together with the codes of its value sets, the value sets of a condition can expand to at most 10,000 codes in total. A condition with more codes results in a `409 Conflict` with an `OperationOutcome` with code `too-costly`.

## Read-Only and Internal Resources

Like the [delete](delete.md) interaction, the conditional delete can't delete [read-only](delete.md#read-only-resources) resources. If one of the matching resources is read-only, Blaze returns a `409 Conflict` with an `OperationOutcome` and deletes no resource at all.

Since version 1.14.0, the same applies to resources carrying the security label `internal` with the system [`https://blaze-server.org/fhir/CodeSystem/AccessControl`](/fhir/CodeSystem-AccessControl.html){target="_self"} in `meta.security`.
