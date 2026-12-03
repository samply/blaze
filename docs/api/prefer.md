# Preferences

Clients can state preferences in the `Prefer` header defined by [RFC 7240][1]. Blaze ignores preferences it doesn't support and preferences with invalid values. Several preferences can be combined in one header, separated by commas:

```
Prefer: return=representation, handling=strict
```

If a preference is sent more than once, only its first instance counts, as defined in [RFC 7240][1].

Blaze supports the following preferences:

| Preference      | Values                                          | Honoured by                                                                                                                                                                                                                                                       |
|-----------------|-------------------------------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `return`        | `minimal`, `representation`, `OperationOutcome` | [create](interaction/create.md), [update](interaction/update.md), [conditional delete](interaction/delete-type.md), [batch](interaction/batch.md), [transaction](interaction/transaction.md), [Measure $evaluate-measure](operation/measure-evaluate-measure.md) |
| `handling`      | `strict`, `lenient`                             | [read](interaction/read.md), [vread](interaction/vread.md), [search-type](interaction/search-type.md), [search-system](interaction/search-system.md) and the compartment search                                                                                    |
| `respond-async` | none                                            | search-type with `_summary=count`, [$cql](operation/cql.md), [Measure $evaluate-measure](operation/measure-evaluate-measure.md), see [Asynchronous Requests](../api.md#asynchronous-requests)                                                                   |

## Preference-Applied <Badge type="warning" text="Since 1.15.0"/>

The `Preference-Applied` response header lists every preference Blaze applied to a response, with the value it applied, as defined in [RFC 7240][1]. A preference is listed if the request sent it with a valid value and the interaction or operation honoured it. So a client can tell a preference that wasn't applied from one that was:

| Preference      | Listed in                                                                                                                                                                                                                         |
|-----------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `return`        | the successful responses of create, update, batch and transaction, of a conditional delete with `return=OperationOutcome` and of a persisting `POST` of `$evaluate-measure`. Transactions don't honour `return=OperationOutcome`. |
| `handling`      | the successful responses of read, vread and the searches, also the `202 Accepted` of an asynchronous search                                                                                                                      |
| `respond-async` | the `202 Accepted` of a request Blaze processes asynchronously, not a synchronous response to a request that asked for it                                                                                                         |

Error responses don't list any preference. Several applied preferences are listed in one header, like:

```http
Preference-Applied: respond-async, handling=strict
```

## Vary

Because responses can depend on preferences, every response of the FHIR API carries the header `Vary: Prefer`, also if the request didn't contain a `Prefer` header. That includes responses without body, like a `201 Created` with `return=minimal`, a `202 Accepted` of an asynchronous request or a `304 Not Modified`. That also includes the raw content of a `Binary` resource, which `return` decides about on update, also if the update creates the resource, and whose read lists `handling`.

[1]: <https://www.rfc-editor.org/rfc/rfc7240.html>
