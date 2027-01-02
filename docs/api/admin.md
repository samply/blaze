# Admin API

> [!NOTE]
> To enable the Admin API, set the environment variable `ENABLE_ADMIN_API` to true. By default, this API is disabled for security.

> [!CAUTION]
> The Admin API exposes sensitive system information about your Blaze environment. Always enable [authentication](../authentication.md) when using the Admin API to prevent unauthorized access.

## Authentication

If [authentication](../authentication.md) is enabled, all endpoints of the Admin API require a valid token.

### Unauthorized Response

Requests without a valid token are answered with `401 Unauthorized`. The body of that response matches the format of the endpoint:

* JSON endpoints, like `/fhir/__admin/dbs`, return a small JSON object:

```json
{"msg": "Authentication required."}
```

* FHIR endpoints, like `/fhir/__admin/Task`, return an OperationOutcome with the issue code `login`.

#### WWW-Authenticate <Badge type="warning" text="Since 1.15.0"/>

Every `401 Unauthorized` response has a `WWW-Authenticate` header as [RFC 6750](https://www.rfc-editor.org/rfc/rfc6750#section-3) requires. Its realm is `OPENID_PROVIDER_ISSUER`. Requests without a bearer token get no error code, requests with a rejected token get `invalid_token`:

```text
WWW-Authenticate: Bearer realm="https://keycloak.example.com/realms/blaze"
WWW-Authenticate: Bearer realm="https://keycloak.example.com/realms/blaze", error="invalid_token"
```

See [Authentication](../authentication.md#unauthorized-responses) for details.

#### Service Unavailable <Badge type="warning" text="Since 1.15.0"/>

As long as Blaze has no usable public key of the OpenID provider, for example right after the start or after the provider published a JWK Set without usable key, a request with a bearer token can't be checked and is answered with `503 Service Unavailable` without `WWW-Authenticate` header. JSON endpoints return the reason as `msg`, FHIR endpoints an OperationOutcome with the issue code `transient`.

## Create a Job <Badge type="warning" text="Since 1.15.0"/>

Jobs are [Task](http://hl7.org/fhir/R4/task.html) resources. A new job is created by posting a Task to the job endpoint:

```
POST [base]/__admin/Task
```

Clients can create jobs of the following types. The type is given by the profile in `Task.meta.profile` and by the code in `Task.code`, which have to fit together:

| Profile                                                                             | Code         | Purpose                                                                                                   |
|-------------------------------------------------------------------------------------|--------------|-----------------------------------------------------------------------------------------------------------|
| [ReIndexJob](/fhir/en/StructureDefinition-ReIndexJob.html){target="_self"}   | `re-index`  | (re)indexes a search parameter                                                                            |
| [CompactJob](/fhir/en/StructureDefinition-CompactJob.html){target="_self"}   | `compact`   | compacts a column family of a database, also available as [\$compact](./operation/compact.md)            |
| [DiskPerfJob](/fhir/en/StructureDefinition-DiskPerfJob.html){target="_self"} | `disk-perf` | measures the performance of the disk of a database, also available as [\$disk-perf](./operation/disk-perf.md) |

Jobs of the type AsyncInteractionJob can't be created this way. Blaze creates them itself for [asynchronous requests](prefer.md).

### Rules

The profile of each job type describes its parameters. In addition, Blaze checks the following rules:

* `status` has to be `ready` and `statusReason` and `businessStatus` have to be absent
* `intent` has to be `order`
* `authoredOn` has to be present
* `output` has to be absent
* `identifier` must not contain a job number, because Blaze assigns it
* `input` has to contain every required parameter and must not contain unknown or repeated parameters of the CodeSystem of the job type

A job violating one of the rules is answered with `400 Bad Request` and an OperationOutcome. Its issue contains a message in `diagnostics` and the element in `expression`. The issue code is `required` if something is missing and `value` if something is wrong. Only the first violation is reported.

Other elements, like `priority`, are stored without being checked against the profile. Additional profiles and identifiers are allowed.

### Example

```sh
curl -s -H 'Content-Type: application/fhir+json' \
  -d '{
    "resourceType": "Task",
    "meta": {
      "profile": ["https://blaze-server.org/fhir/StructureDefinition/ReIndexJob"]
    },
    "status": "ready",
    "intent": "order",
    "code": {
      "coding": [{
        "system": "https://blaze-server.org/fhir/CodeSystem/JobType",
        "code": "re-index"
      }]
    },
    "authoredOn": "2027-01-02T12:00:00Z",
    "input": [{
      "type": {
        "coding": [{
          "system": "https://blaze-server.org/fhir/CodeSystem/ReIndexJobParameter",
          "code": "search-param-url"
        }]
      },
      "valueCanonical": "http://hl7.org/fhir/SearchParameter/Resource-profile"
    }]
  }' \
  "http://localhost:8080/fhir/__admin/Task"
```
