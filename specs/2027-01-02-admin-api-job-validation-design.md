# Validating Jobs in the Admin API Without HAPI

- Start Date: 2027-01-02
- Status: Accepted
- Issues: #5053, #3954

## Summary

The Admin API checks jobs submitted to `POST /__admin/Task` with a small amount of Blaze-owned code instead of the FHIR validator of the HAPI project. The Admin API itself checks what all job types have in common: the profile, the code, the status, the intent, the authoring date and that the job has neither an output nor a job number. The parameters of each job type are described once, as EDN in the module of the job. The code builds its specs from that description, and the build of the Blaze Implementation Guide (IG) generates the corresponding parts of the job profiles and OperationDefinitions from it. So the Admin API, the operations, the execution of a job and the IG can't drift apart. A rejected job is answered with a `400 Bad Request` and an OperationOutcome whose message names the problem. Jobs can only be created with the status `ready`, and async interaction jobs can no longer be created through the Admin API. This removes six JARs with about 35 MB from the classpath.

## Motivation

Blaze should get rid of all HAPI dependencies. The Admin API is the first step, because it uses them in one place only: the component `:blaze.admin-api/validator` validates the Task resources of submitted jobs with `org.hl7.fhir.validation`, the engine behind `validator_cli.jar`.

That engine is made for validating any resource against any profile. Blaze uses it for four fixed profiles and pays for it with

* six JARs with about 35 MB, each of which has to be tracked for CVEs: `org.hl7.fhir.validation`, `org.hl7.fhir.convertors`, `org.hl7.fhir.r4`, `org.hl7.fhir.model`, `org.hl7.fhir.support` and `commons-collections4`,
* about 2.5 s of initialization and about 28 MB of heap,
* frozen copies of the profiles of version 0.1.0 of the implementation guide (IG), and an additional step in the build of `fhir-structure` that extracts definitions only the validator needs, and
* messages that are hard to understand. The frontend shows the first one to the user, for example `The System URI could not be determined for the code 'foo' in the ValueSet 'https://blaze-server.org/fhir/ValueSet/Database'`.

The validator also doesn't work for async interaction jobs. It always throws an exception, because it can't resolve the reference to the request bundle (#3954).

### Current Behaviour

`POST /__admin/Task` is the only way to submit a job as Task resource. The jobs created by `$compact`, `$disk-perf` and `Prefer: respond-async` don't pass the validator.

The following was measured by sending variations of valid jobs through Blaze's parser and the validator on `main` (bb15041).

| Variation | Parser | Validator |
|---|---|---|
| unknown property, wrong JSON type, invalid date | rejects | |
| `status`, `intent`, `code` or `authoredOn` missing | accepts | rejects |
| unknown `status`, `intent` or `priority` | accepts | rejects |
| `code` of another job type, `code` without `display` | accepts | rejects |
| required parameter missing, given twice or of the wrong type | accepts | rejects |
| unknown code in the parameter code system of the job type, like `file-siz` | accepts | rejects |
| unknown database or column family, value out of range, wrong unit | accepts | rejects |
| relative search parameter URL | accepts | rejects |
| `status` `on-hold` or `in-progress` without matching `statusReason` | accepts | rejects |
| output of the wrong type, unknown extension | accepts | rejects |
| input with a type of another code system | accepts | accepts |
| `status` `completed`, or `on-hold` with reason `paused` | accepts | accepts |
| `status` `ready` with reason `paused` | accepts | accepts |
| `intent` other than `order`, like `plan` | accepts | accepts |
| absolute URL of an unknown search parameter | accepts | accepts |
| column family that doesn't exist in the given database | accepts | accepts |

So the parser covers the syntax only. Everything else has to be checked by the code replacing the validator, or given up deliberately.

### Where Parameters Are Described Today

The parameters of a job exist up to four times, all written by hand: in the job profile, in the OperationDefinition, in the specs of the job module and in the parameter specs of the operation. The texts already differ. The ranges of `$disk-perf` are only part of the documentation text of its OperationDefinition.

### Jobs That Can't Be Executed

The job scheduler isn't prepared for some of the accepted jobs. A job that is `ready` but has a status reason can't be started, because its state isn't part of the coded status transitions. It fails with a message that calls this a bug in Blaze.

### Goals

* The module `admin-api` has no dependency on `ca.uhn.hapi.fhir/*`, `org.fhir/ucum` or `jackson-datatype-jsr310`.
* Every job the frontend creates is still accepted, with the current and with the legacy canonicals.
* Every job that can't be executed because of its type, its status or the form of its parameters is rejected when it's submitted, not when it's executed.
* Each rejection has a message that names the element or the parameter and says what is expected.
* The parameters of a job are described in one place, its job module. The Admin API, the operation, the execution of the job and the IG use that description.
* No generated file is committed.

### Non-Goals

* No validation against profiles. Blaze doesn't read the profiles of the jobs at all. The [external validator](../docs/validation/external-validator.md) exists for resources of the main database.
* No removal of HAPI from `terminology-service-local`. It needs `hapi-fhir-base`, `org.hl7.fhir.r5`, `org.hl7.fhir.utilities` and `org.fhir/ucum`, so these stay on the classpath of Blaze for now.
* No generation of whole profiles. Outputs, examples and descriptions stay hand-written FSH.
* No check of things only the execution can know, like whether the search parameter exists or whether the database is stored locally. Such a job fails when it's executed, as today.

## Usage

A client creates jobs as before. What changes is the answer to a job that isn't accepted. A compact job with the database `foo` gets

```json
{
  "resourceType": "OperationOutcome",
  "issue": [
    {
      "severity": "error",
      "code": "value",
      "diagnostics": "Invalid value for parameter `database`. Should be one of `index`, `transaction` or `resource` but was `foo`.",
      "expression": ["Task.input"]
    }
  ]
}
```

### Changes for Clients

| Submitted job | Today | New |
|---|---|---|
| `status` other than `ready` | accepted, if the status reason fits | rejected |
| `statusReason` present | accepted, if it fits | rejected |
| `businessStatus` present | accepted | rejected |
| `output` present | accepted, if it conforms to the profile | rejected |
| `intent` other than `order` | accepted | rejected |
| `identifier` with a job number | accepted, hides the assigned number | rejected |
| `AsyncInteractionJob` | `500 Internal Server Error` | rejected |
| `code` without or with another `display` | rejected | accepted |
| unknown `priority` or extension | rejected | accepted |
| disk-perf `phase-duration` below 0.001 s | accepted | rejected |

The stricter rules affect clients that create a job as `on-hold` to resume it later. They have to create the job when it should run.

The operations `$compact` and `$disk-perf` get stricter too, because they share the specs: an unknown column family or, in the case of `$disk-perf`, an unknown database or a phase duration below 0.001 s is answered with a `400 Bad Request`. Today the operation creates a job that fails.

## Design

### Overview

The middleware `wrap-validate-job` stays in place between parsing the resource and creating the job. It applies two checks in this order and stops at the first problem:

1. The **common checks**, pure functions in `blaze.admin-api.job`.
2. The **parameter check** of the job type, `blaze.job.util/params`.

Both return an anomaly if the job isn't accepted. The middleware `wrap-error`, which already surrounds it, turns the anomaly into the response. The checks are pure and never throw, so the crash of #3954 can't happen anymore.

### Common Checks

| # | Rule | Issue code | Expression |
|---|---|---|---|
| 1 | `meta.profile` names exactly one of the job types that can be created | `value` | `Task.meta.profile` |
| 2 | `code` has a coding of the JobType code system with the code of that job type | `required` if missing, else `value` | `Task.code` |
| 3 | `status` is `ready` | `required` if missing, else `value` | `Task.status` |
| 4 | `statusReason` and `businessStatus` are absent | `value` | `Task.statusReason` or `Task.businessStatus` |
| 5 | `intent` is `order` | `required` if missing, else `value` | `Task.intent` |
| 6 | `authoredOn` is present | `required` | `Task.authoredOn` |
| 7 | `output` is absent | `value` | `Task.output` |
| 8 | `identifier` has no job number | `value` | `Task.identifier` |

Before these rules, a resource that isn't a Task is rejected. The parser checks the type of a resource only in JSON, not in XML.

The job types that can be created are a map from the name of the profile to the job type:

```clojure
{"CompactJob" :compact
 "DiskPerfJob" :disk-perf
 "ReIndexJob" :re-index}
```

Rule 1 accepts the current and the legacy canonical of a profile, and both together, because they name the same job type. Other profiles are ignored, as today. A job that names two job types is rejected, because it can't be both. If no profile fits, the outcome stays as it is today, with `No allowed profile found.` in `details.text`.

Rule 2 uses `blaze.job.util/job-type`, the function the job scheduler uses to find the handler of a job. So a job that passes the check is always executed by the handler whose parameters were checked.

Rules 3 to 5, 7 and 8 aren't part of the profiles, because a profile describes a job during its whole life. They only apply when a job is created.

Rules 3 and 4 make sure that a new job starts at the beginning of its life. All other states are reached by the job scheduler or by `$pause`, `$resume` and `$cancel`. The `businessStatus` holds the sub status of a cancelled job. The job scheduler considers it in its status transitions, so a new job that has one couldn't change to `failed` if it fails at the start. It would stay `ready`.

Rule 7 follows from that: the outputs are the results of the execution. The output `next-resource` of a re-index job even determines where a resumed job continues.

Rule 8 exists, because Blaze assigns the job number when it creates the job. A number submitted by the client is kept today and comes before the assigned one, so Blaze and the frontend show the number of the client. The rule applies to identifiers with the current or the legacy system of the job number. Other identifiers are accepted and kept.

### Parameters per Job Type

The multimethod `blaze.job.util/params` returns the parameters of a job as a plain map or an anomaly. It dispatches on the job type, like the existing `response-resource`, and each job module implements it in the namespace of its job.

```clojure
(job-util/params compact-job)
;; => {:database "index" :column-family "resource-as-of-index"}

(job-util/params disk-perf-job)
;; => {:file-size 4M :max-concurrency 32}
```

The map is the one the function `job` of the same module takes to create the job. So `params` is the inverse of `job`, and the existing specs `::job-compact/params` and `::job-disk-perf/params` describe its value. Default values aren't added. They stay part of the execution.

The parameters are:

| Job type | Parameter | Required | Type | Allowed values |
|---|---|---|---|---|
| compact | `database` | yes | code | one of `index`, `transaction` and `resource` |
| compact | `column-family` | yes | code | one of the column families of the ColumnFamily code system |
| re-index | `search-param-url` | yes | canonical | an absolute URL |
| disk-perf | `database` | no | code | one of `index`, `transaction` and `resource` |
| disk-perf | `file-size` | no | Quantity in `GiBy` | a decimal between 1 MiB and 64 GiB |
| disk-perf | `phase-duration` | no | Quantity in `s` | a decimal between 0.001 and 300 |
| disk-perf | `max-concurrency` | no | positiveInt | an integer between 1 and 1024 |

These rules apply to all job types:

* A required parameter that is missing is rejected.
* A parameter given more than once is rejected. The execution would silently use the first one.
* An unknown code in the parameter code system of the job type is rejected. Otherwise a misspelled optional parameter like `file-siz` would be ignored, and the job would run with the default value.
* An input with a type of another code system is ignored, because the slicing of the job profiles is open.
* A value of the wrong FHIR type is rejected, even if its content fits, like a `valueString` instead of a `valueCode`.
* A value without content, which has only an extension, is rejected like an invalid value.
* A Quantity needs the system `http://unitsofmeasure.org` and the exact unit code. Nothing is converted.
* Codes are found under the current and the legacy canonical, as `blaze.job.util/input-value` does it today.

That a canonical has to be an absolute URL is a rule of its type and not part of the description. An absolute URL starts with a scheme, so `urn:` URLs are accepted. A fragment like `#foo` isn't, in contrast to today, because it can't refer to a search parameter.

### Describing the Parameters

Each of the three job modules describes its parameters in a resource `parameters.edn`, for example `blaze/job/disk_perf/parameters.edn` in `modules/job-disk-perf/resources`:

```clojure
{:id "disk-perf"
 :name "DiskPerf"
 :parameters
 [{:code "database"
   :type :code
   :value-set "Database"
   :default "index"
   :short "Database"
   :definition "The name of the database on which directory volume the benchmark runs."}
  {:code "file-size"
   :type :decimal
   :unit {:code "GiBy" :display "gibibyte"}
   :min 0.0009765625M
   :max 64M
   :default 4M
   :short "File Size"
   :definition "The size of the test file to write and read."}]}
```

| Key | Meaning |
|---|---|
| `:code` | the code of `Task.input.type` and the name of the operation parameter |
| `:type` | the FHIR type of the value |
| `:unit` | the UCUM unit; the Task has a Quantity then, the operation a plain number |
| `:required` | whether the parameter has to be given, `false` if absent |
| `:value-set` | the name of the value set with the allowed codes |
| `:min`, `:max` | the inclusive bounds of the value |
| `:default` | the value the execution uses if the parameter isn't given |
| `:short`, `:definition` | the texts for the IG; the default value is appended to the definition, and in the OperationDefinition the unit and the bounds, too |

It's EDN and not Clojure code, so that the build of the IG can read it without loading Blaze. A spec describes the format, and a unit test in each job module checks its file, so a misspelled key is found in the CI.

The codes of `:value-set` stay in the IG, because the CodeSystems Database and ColumnFamily describe the databases and not the jobs. The module `db` already contains copies of them, and the allowed codes are read from there. Each of the two ValueSets includes the whole CodeSystem of the same name, so reading the CodeSystem is enough.

### Use in the Code

The namespace `blaze.job.parameter` in `job-util` reads the description from the classpath when the `spec` namespace of a job module is loaded. The specs are built from it, for example:

```clojure
(s/def ::job-disk-perf/file-size
  (parameter/value-spec disk-perf-parameter/description "file-size"))
```

These specs describe plain values like strings and decimals. The namespace also provides

* the check of the inputs of a job, which the implementations of `params` call with the description of their job type,
* the `param-specs` of `$compact` and `$disk-perf`, which are written by hand today. As today, an operation also accepts a value of another FHIR type with valid content, like a `valueString` instead of a `valueCode`, and
* the default values.

The messages are built from the description as well, so that they always name the current bounds and codes.

The handlers read their parameters with `params` too, which replaces their own checks. They still have to handle the anomaly, because a job can also come from an older version of Blaze. In this case the job fails with the message, as today.

### Generating the FSH

The new module `modules/job-fsh` turns a description into FSH. It depends on Clojure only and never gets onto the classpath of Blaze. For each job type it writes one file with RuleSets:

| RuleSet | Content | Inserted in |
|---|---|---|
| `DiskPerfJobParameterCodes` | the codes of the parameters | CodeSystem `DiskPerfJobParameter` |
| `DiskPerfJobInputs` | the slices of `Task.input` | profile `DiskPerfJob` |
| `DiskPerfOperationParameters` | the input parameters | OperationDefinition `disk-perf` |
| `DiskPerfParametersSlices` | the slices of `Parameters.parameter` with the bounds | new profile `DiskPerfParameters` |

The hand-written FSH inserts them, so headers, outputs and examples stay where they are:

```
Profile: DiskPerfJob
Parent: Job
Description: "A job measuring the performance of the disk volume of one of the database directories of Blaze."
* code = JobType#disk-perf
* insert DiskPerfJobInputs
* output ^slicing.discriminator.type = #pattern
```

An OperationDefinition can't express bounds itself. So `$compact` and `$disk-perf` get a profile of their Parameters resource, which their OperationDefinitions name in `inputProfile`. These profiles are hand-written too, with a header and the insert of their RuleSet. A re-index job has no operation yet. Its two RuleSets for operations are generated but not used until `$re-index` (#4506) exists.

### Building the IG

The target `build` of `modules/ig/Makefile` first runs the generator for all job modules and then SUSHI. The generator writes to `modules/ig/input/fsh/generated`, which is ignored by Git and emptied before each run, so neither stale nor edited files survive.

There is no cycle between the modules. The generator reads only the EDN files and needs neither the job modules to be prepared nor the output of the IG. The order of a fresh checkout stays the same: `make build-ig` first, then everything else.

Consequences for the build:

* Building the IG needs Clojure. Locally it's required anyway. In the CI, the job `ig` of `build.yml` and the action `setup-ig-render`, which renders the IG for pull requests, the documentation and releases, have to install it.
* `release.yml` publishes the IG only if `modules/ig` changed since the last published version. The check has to include the EDN files and `modules/job-fsh`, because otherwise a changed parameter wouldn't be published.
* `job-scheduler`, `job-async-interaction` and the three job modules copy their profiles from the IG today. Only the validator reads these copies, so this step is removed from all five. Two other modules copy resources from the IG too, and these copies stay, because Blaze reads them itself: `db` needs the search parameters of jobs and the CodeSystems Database and ColumnFamily, and `operation-patient-purge` needs the GraphDefinition of its operation. Only the two ValueSets in `db` are removed.

### Changes of the Profiles

* **Bounds instead of invariants.** The three ranges of `DiskPerfJob` are FHIRPath invariants today. They become `minValueDecimal`, `maxValueDecimal` and `maxValuePositiveInt`, which FHIR has for this purpose. Other validators check them as well. The bounds of FHIR are inclusive, so the phase duration, which has to be greater than 0 today, gets the lower bound 0.001 s. The job measures in whole milliseconds, so a shorter duration would be 0.
* **Quantities need a value.** The value of a Quantity gets the cardinality `1..1`, like its system and code today.
* **No `display` in the pattern of `code`.** A job without it conforms to its profile then. Blaze doesn't read it.
* **The same texts everywhere.** The job profile and the OperationDefinition describe a parameter with the same words.

The frozen profiles of version 0.1.0 aren't needed anymore. Both canonicals are checked by the same rules.

### Errors

The anomalies have the category `incorrect`, the issue code under `:fhir/issue`, and the expression under `:fhir.issue/expression`. `blaze.handler.util/error-response` turns them into a `400 Bad Request` with one issue. Parameter problems have the expression `Task.input`, and the message names the parameter. A missing parameter has the issue code `required`, every other parameter problem `value`.

Only the first problem is reported. The frontend shows only one anyway.

### What Is Removed

* the namespaces `blaze.admin-api.validator` and `blaze.admin-api.validator.spec`, the component `:blaze.admin-api/validator` and its key in the configuration of `:blaze/admin-api`
* the dependencies `hapi-fhir-base`, `org.hl7.fhir.validation`, `org.fhir/ucum`, `jackson-datatype-jsr310` and the pin of `opentelemetry-api` from `modules/admin-api/deps.edn`
* the frozen profiles under `modules/admin-api/resources/blaze/admin-api/v0_1_0`
* the extraction of single definitions in `modules/fhir-structure/build.clj`
* the copies of the profiles in `job-scheduler`, `job-async-interaction`, `job-compact`, `job-disk-perf` and `job-re-index`, together with their prep step
* the copies of the ValueSets Database and ColumnFamily in `db`

The profiles themselves stay in the IG. They remain the documentation of the jobs for clients.

## Drawbacks

* Blaze gets its own small format for parameters and a generator for it. Both have to be extended when a parameter needs a new kind of rule.
* The FSH in `modules/ig` doesn't show the details of the parameters. That's a minor drawback, because the profiles and OperationDefinitions are still there and name the RuleSets they insert. The details are in the EDN file of the job module, in a shorter form.
* A change of the generated FSH isn't visible in the diff of a pull request. The rendering of the IG, which the CI uploads for each pull request, shows it.
* The IG can no longer be built with Node alone.
* The messages are generated, so they are a bit more technical than hand-written ones, like `between 0.0009765625 and 64 GiBy` instead of `between 1 MiB and 64 GiB`.
* A job with an unknown extension or priority is accepted, although it doesn't conform to its profile.
* Unknown extensions are stored without being understood, including modifier extensions.
* A client that submits a job with several problems finds them one by one.
* Clients that compare the messages of the OperationOutcome have to be changed.

## Alternatives

### Whether to Create Jobs as Task Resources

* **Keep `POST /__admin/Task` for the three job types the frontend creates (chosen).** The jobs section of the frontend works with jobs directly. It creates a Task and shows it right away, because the response contains the created Task.
* **Create jobs with operations only.** `$compact` and `$disk-perf` exist, and `$re-index` is planned (#4506), so no validation of Task resources would be needed at all. But an operation answers with the status URL of the Asynchronous Interaction Request Pattern. That URL tells when the request is finished and says nothing about the Task behind it. The frontend would have to derive the job from the URL, which isn't part of its contract.

### How to Validate

* **A: Blaze-owned checks with specs built from the description of the parameters (chosen).** They cover what the execution needs and add no dependency. The parameter rules exist only once.
* **B: Keep the validator.** It checks the profiles completely, but it's the reason for the dependencies to be removed.
* **C: Write a validator for a larger subset of StructureDefinition.** It would also check elements like `output`, and would need general slicing and FHIRPath invariants. Nothing of that is needed for creating a job.
* **D: Use the external validator.** It exists already, but it's a separate service. The Admin API has to work without it.
* **E: No check at submission.** The handlers already fail a job with invalid parameters. But the user would get a created job instead of an error at the form, and a job without a known type or with a wrong status can't be handled by any handler.

### Where the Parameters Are Described

* **As EDN in the job module, with generated FSH (chosen).** It's the only option with a single source for the job profile, the OperationDefinition, the Parameters profile and the code. A prototype of the generator has about 55 lines. With it, SUSHI builds the same CodeSystems and, apart from the unified texts, the same inputs in the profiles of all three jobs as hand-written FSH.
* **In the job profile, read by the code.** Blaze would read the rules about `Task.input` from the StructureDefinition when the code is loaded. That needs a reader for a part of StructureDefinition, and the OperationDefinition would still be written by hand.
* **In the OperationDefinition and its `inputProfile`, read by the code.** They describe parameters more directly than `Task.input`. But the job profile would be written by hand, and `$re-index` would have to exist first.
* **As hand-written specs, compared with the profiles in tests.** Every rule would exist several times. The comparison needs a reader for the profiles and example jobs checked by HAPI in the CI. So it's more work for a weaker result.

### Whether to Commit the Generated FSH

* **Generate it in every build of the IG (chosen).** A generated file can't be stale or edited by hand, and the repository contains each rule only once.
* **Commit it and compare it in a test.** The IG could still be built without Clojure, and the diff would show the changes. But the repository would contain generated files.

### How to Use Specs

* **Specs of the parameter values (chosen).** The job is first turned into a plain map. The specs describe decimals, strings and integers, like the existing ones.
* **One spec for the whole Task resource.** Such a spec would have to describe codings with two canonicals and inputs in any order. It would be hard to read, and the map would still be needed for the execution.

### Where the Messages Come From

* **A message built from the description of the parameter (chosen).** The frontend shows `diagnostics` to the user, so the text has to be understandable. The description knows the type, the bounds and the codes, which is all a message needs.
* **Translate `s/explain-data` into issues.** This would work for every spec without further effort and would report all problems at once. But the problems contain predicates like `(<= 0.0009765625M % 64M)`, which aren't meant for users. The description has the same information in a form that is easier to put into words.

### Further Decisions

* **Async interaction jobs can't be created through the Admin API.** Such a job refers to a request bundle in the admin database, and the Admin API has no endpoint to create one. They never worked there, so nothing is lost. The profile is treated like any other unknown one, which also solves #3954. Jobs created with `Prefer: respond-async` aren't affected.
* **`draft` isn't allowed.** The job scheduler ignores such a job, and the Admin API can't update a job, so nothing could ever make it `ready`. The job would never be executed.
* **`intent` has to be `order`.** The validator accepts every intent, but a job is always an order, and Blaze creates its own jobs that way.
* **`statusReason`, `businessStatus` and the job number are rejected, not removed.** Removing them silently would change what the client has submitted.
* **The combination of database and column family isn't checked.** Which column families a database has is known to the key-value store only. The job fails at execution, as today.

## Future Work

* Remove HAPI from `terminology-service-local`, which is the last module using it.

## Verification

* The unit tests of each job module cover every rule of [Parameters per Job Type](#parameters-per-job-type), and check that `params` returns what was given to `job`.
* The tests of `create-job` in `blaze.admin-api-test` stay, with the new messages, for both canonicals. Tests for each of the [Common Checks](#common-checks) and for an async interaction job are added.
* Unit tests of `blaze.job.parameter` cover each kind of rule.
* Unit tests of `modules/job-fsh` compare the generated FSH for each kind of rule with the expected text.
* The unit tests of the job modules use bounds written by hand, so that an unintended change of a description is noticed.
* The CI validates the IG with the HL7 validator as today. This includes the generated parts and the example jobs. Before and after the change, the differentials of the three job profiles are compared by hand.
* `.github/scripts/admin-api/create-invalid-jobs.sh` tests the rejections documented in `docs/api/admin.md`, which gets a section about creating jobs. The documentation of `$compact` and `$disk-perf` is updated where the operations get stricter, and their scripts test it.
* `clojure -X:deps tree` shows that the six JARs named in the motivation are gone.
* A job of each type submitted from the frontend is still created. This is checked by hand against a local server, if no test covers it.
