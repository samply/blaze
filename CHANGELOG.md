# Changelog

## v1.14.1

### Notes

This release fixes a denial of service vulnerability. We recommend that everyone running Blaze update. No re-indexing is needed.

### Security

* Fix Node Stop on Decimals with Extreme Exponents ([GHSA-8743-gjf9-fwh7](https://github.com/samply/blaze/security/advisories/GHSA-8743-gjf9-fwh7))

## v1.14.0

### Notes

This release fixes [CVE-2026-114938](https://github.com/samply/blaze/issues/4699). We recommend that everyone running Blaze update. The workaround `-XX:-UseBASE64Intrinsics` in the `JAVA_TOOL_OPTIONS` environment variable, which was needed before, can be removed after the update.

Please check the following changes when updating:

* The operation `$purge` on Patient and the delete history interaction are no longer alpha. Both stay behind their feature toggles.
* The operation `$purge` on Patient no longer purges all resources of the Patient compartment. It purges only resources that belong to the patient, as selected by the GraphDefinition [`PatientPurge`](https://blaze-server.org/fhir/GraphDefinition-PatientPurge.html), so resources of other patients are kept. Please see [Selected Resources](https://blaze-server.org/api/operation/patient-purge.html#selected-resources) for details.
* The Admin API no longer serves an OpenAPI spec at `/fhir/__admin/openapi.json`.
* The indexer metrics now carry a `node` label, and the panels of the Grafana dashboard filter by it. Please import the new [blaze-dashboard.json](https://github.com/samply/blaze/releases/download/v1.14.0/blaze-dashboard.json) of this release, as described in [Import the Blaze Dashboard](https://blaze-server.org/monitoring.html#import-the-blaze-dashboard).

### Survey

Please take one minute to fill out the short [Blaze Usage Survey](https://tally.so/r/gD7VGP) — your feedback helps us prioritize future development.

### Security

* Make All Java Dependencies Visible to Image Scanners ([#4565](https://github.com/samply/blaze/issues/4565))
* Upgrade Java Libraries With Known Vulnerabilities ([#4566](https://github.com/samply/blaze/issues/4566))
* Mitigate CVE-2026-114938 via JAVA_TOOL_OPTIONS ([#4699](https://github.com/samply/blaze/issues/4699))
* Publish OpenVEX Statements for Blaze Images ([#4732](https://github.com/samply/blaze/issues/4732))

### Enhancements

* Implement Operation $graph ([#2793](https://github.com/samply/blaze/issues/2793))
* Render the Implementation Guide and Attach It to the Release ([#3743](https://github.com/samply/blaze/issues/3743))
* Update LOINC to Version 2.83 ([#4534](https://github.com/samply/blaze/issues/4534))
* Allow Deploying the Frontend Without Login ([#4540](https://github.com/samply/blaze/issues/4540))
* Implement the Delete History Version Interaction ([#4583](https://github.com/samply/blaze/issues/4583))
* Authorize Transactions by Caller Permissions ([#4602](https://github.com/samply/blaze/issues/4602))
* Support the $graph Operation on All Resource Types ([#4611](https://github.com/samply/blaze/issues/4611))
* Publish the Implementation Guide at Its Canonical URLs ([#4676](https://github.com/samply/blaze/issues/4676))
* Serve the Implementation Guide at blaze-server.org/fhir ([#4679](https://github.com/samply/blaze/issues/4679))

### Performance

* Speed Up Referential Integrity Check of Deletes ([#4621](https://github.com/samply/blaze/issues/4621))
* Skip Deleted Referrers Before Resolving Them ([#4631](https://github.com/samply/blaze/issues/4631))
* Make advance-t! Cheaper per Transaction ([#4656](https://github.com/samply/blaze/issues/4656))
* Store Transaction Entries With Its Success Marker ([#4658](https://github.com/samply/blaze/issues/4658))
* Check Write References Against the Command Index ([#4659](https://github.com/samply/blaze/issues/4659))
* Skip Resource Handle Cache Update Without Updates ([#4663](https://github.com/samply/blaze/issues/4663))

### Bugfixes

* Fix Error Polling Async Status of On-Hold Job ([#4527](https://github.com/samply/blaze/issues/4527))
* Fix Unauthenticated Admin API Requests Returning 500 ([#4572](https://github.com/samply/blaze/issues/4572))
* Fix Patient $purge Not Removing Deleted or Reassigned Compartment Resources ([#4577](https://github.com/samply/blaze/issues/4577))
* Drop Number of Changes on Since Databases ([#4579](https://github.com/samply/blaze/issues/4579))
* Fix Versioned Read in Batch and Transaction Bundles ([#4590](https://github.com/samply/blaze/issues/4590))
* Fix Patient $purge Purging Resources of Other Patients ([#4596](https://github.com/samply/blaze/issues/4596))
* Fix CQL List Operators on Retrieve Results ([#4622](https://github.com/samply/blaze/issues/4622))
* Move Value Set Expansion out of the Database ([#4640](https://github.com/samply/blaze/issues/4640))
* Fix Doubled Modifier of Chained Search Params ([#4662](https://github.com/samply/blaze/issues/4662))
* Add Node Label to Indexer Metrics ([#4677](https://github.com/samply/blaze/issues/4677))

### Documentation

* Document How Patient $purge Selects Resources ([#4582](https://github.com/samply/blaze/issues/4582))
* Update Demo Server Links ([#4588](https://github.com/samply/blaze/issues/4588))
* Document the $graph Operation ([#4608](https://github.com/samply/blaze/issues/4608))
* Use Latest nginx and Keycloak Images in Docs ([#4702](https://github.com/samply/blaze/issues/4702))
* Define the Missing Artifacts in the Implementation Guide ([#4738](https://github.com/samply/blaze/issues/4738))
* Clean Up the Patient $purge Operation Docs ([#4743](https://github.com/samply/blaze/issues/4743))
* Remove the CVE-2026-114938 Workaround ([#4763](https://github.com/samply/blaze/issues/4763))

### Maintenance

* Pick Up Pending Jobs on Job Scheduler Start ([#4541](https://github.com/samply/blaze/issues/4541))
* Simplify Rendering of Resources in the Frontend ([#4543](https://github.com/samply/blaze/issues/4543))
* Enforce Job Status Transitions ([#4545](https://github.com/samply/blaze/issues/4545))
* Remove Alpha State of Patient $purge and Delete History ([#4557](https://github.com/samply/blaze/issues/4557))
* Remove Unused buddy-core Dependency From rest-util ([#4571](https://github.com/samply/blaze/issues/4571))
* Use Jsonista Instead of Cheshire for Page IDs ([#4574](https://github.com/samply/blaze/issues/4574))
* Move GraphDefinition Compiler into Own Module ([#4584](https://github.com/samply/blaze/issues/4584))
* Validate GraphDefinition on Compile ([#4585](https://github.com/samply/blaze/issues/4585))
* Prefer do-sync Over a Single then-apply ([#4615](https://github.com/samply/blaze/issues/4615))
* Don't Implement Counted on Reducible Collections ([#4617](https://github.com/samply/blaze/issues/4617))
* Omit Unused LOINC Files from Uberjar ([#4626](https://github.com/samply/blaze/issues/4626))
* Ignore Build-Only Vulnerabilities in Frontend OSV Scan ([#4627](https://github.com/samply/blaze/issues/4627))
* Add Timers for the Commit of Transactions ([#4645](https://github.com/samply/blaze/issues/4645))
* Add Profiling to the Transaction Load Test ([#4647](https://github.com/samply/blaze/issues/4647))
* Add transact-then Function to the DB API ([#4688](https://github.com/samply/blaze/issues/4688))
* Remove Unused ANTLR 4 Tool Dependency ([#4706](https://github.com/samply/blaze/issues/4706))
* Exclude JNR Native Libraries of the Cassandra Driver ([#4708](https://github.com/samply/blaze/issues/4708))
* Remove Unused Test Dependencies ([#4709](https://github.com/samply/blaze/issues/4709))
* Ship the Declared Clojure Version in the Uberjar ([#4710](https://github.com/samply/blaze/issues/4710))
* Exclude Unused Metrics Libraries of the Cassandra Driver ([#4715](https://github.com/samply/blaze/issues/4715))
* Exclude OkHttp, Okio and Kotlin Stdlib From HAPI Deps ([#4719](https://github.com/samply/blaze/issues/4719))
* Replace Muuntaja Parse with Own Header Parsing ([#4720](https://github.com/samply/blaze/issues/4720))
* Exclude Unused Jepsen Dependencies ([#4726](https://github.com/samply/blaze/issues/4726))
* Remove OpenAPI Spec from Admin API ([#4731](https://github.com/samply/blaze/issues/4731))
* Strip Unused Native Libraries from Uberjar ([#4754](https://github.com/samply/blaze/issues/4754))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/133?closed=1).

## v1.13.0

### Notes

This release fixes [CVE-2026-111497](https://github.com/samply/blaze/issues/4524) in the backend image. We recommend that everyone running the Blaze Docker image update.

Please check the following changes when updating:

* The frontend no longer uses the environment variable `ORIGIN`. It derives its origin from the `Host` header, or the header named in `HOST_HEADER`, and the header named in `PROTOCOL_HEADER`, with `https` as default protocol. If the frontend runs behind a reverse proxy, make sure these headers are set up as described in the [environment variables](https://blaze-server.org/deployment/environment-variables.html#frontend).
* The frontend no longer starts if one of `BACKEND_BASE_URL`, `AUTH_CLIENT_ID`, `AUTH_CLIENT_SECRET`, `AUTH_ISSUER` or `AUTH_SECRET` is missing or empty.
* The frontend now signs users in with Better Auth instead of Auth.js, so users have to sign in again after the update. Its cookies are about 6 KB, so a reverse proxy has to accept request headers of that size.
* The Blaze backend image no longer contains `curl`. Health checks using `curl` will fail and have to be migrated to `wget`, e.g. `["CMD", "wget", "--spider", "http://localhost:8080/health"]`.
* The new resource handle cache takes 10% of the JVM heap by default. Use `DB_RESOURCE_HANDLE_CACHE_SIZE_RATIO` to change that.

### Survey

Please take one minute to fill out the short [Blaze Usage Survey](https://tally.so/r/gD7VGP) — your feedback helps us prioritize future development.

### Security

* Fix CVE-2026-111497 in the Backend Image ([#4524](https://github.com/samply/blaze/issues/4524))

### Enhancements

* Add Option for Direct Reads in the Resource Store ([#4483](https://github.com/samply/blaze/issues/4483))

### Performance

* Add Resource Handle Cache Keyed by Type and Id ([#4381](https://github.com/samply/blaze/issues/4381))
* Count Reducible Collections Without Boxing ([#4487](https://github.com/samply/blaze/issues/4487))
* Deduplicate Search Results by Id With a Mutable Set ([#4488](https://github.com/samply/blaze/issues/4488))

### Bugfixes

* Fix Shared Bloom Filters for Function Calls With the Same Name ([#4430](https://github.com/samply/blaze/issues/4430))
* Fix CQL Expressions Without Form ([#4459](https://github.com/samply/blaze/issues/4459))
* Close Iterators of Abandoned Transducers ([#4485](https://github.com/samply/blaze/issues/4485))

### Maintenance

* Migrate Frontend to SvelteKit 3 ([#4469](https://github.com/samply/blaze/issues/4469))
* Replace Auth.js With Better Auth ([#4470](https://github.com/samply/blaze/issues/4470))
* Pool Iterators per Thread and Fail Use After Close ([#4475](https://github.com/samply/blaze/issues/4475))
* Replace Deprecated Keycloak Admin Env Vars ([#4479](https://github.com/samply/blaze/issues/4479))
* Fix Compilation of IndexHandle on Java 21 ([#4480](https://github.com/samply/blaze/issues/4480))
* Use blaze-server.org Canonical in Custom Search Params ([#4500](https://github.com/samply/blaze/issues/4500))
* Remove curl from the Blaze Image ([#4519](https://github.com/samply/blaze/issues/4519))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/131?closed=1).

## v1.12.1

### Notes

This release fixes [CVE-2026-84782](https://github.com/samply/blaze/issues/4457) in the Docker base image. We recommend that everyone running the Blaze Docker image update.

### Survey

Please take one minute to fill out the short [Blaze Usage Survey](https://tally.so/r/gD7VGP) — your feedback helps us prioritize future development.

### Security

* Use eclipse-temurin:25-jre-noble as Base Image ([#4457](https://github.com/samply/blaze/issues/4457))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/132?closed=1).

## v1.12.0

### Notes

This release fixes [CVE-2026-111497](https://github.com/samply/blaze/issues/4452) in the frontend. We recommend that everyone running the frontend update.

### Survey

Please take one minute to fill out the short [Blaze Usage Survey](https://tally.so/r/gD7VGP) — your feedback helps us prioritize future development.

### Security

* Fix CVE-2026-111497 ([#4452](https://github.com/samply/blaze/issues/4452))

### Enhancements

* Support Canonical Library Refs with Version ([#2717](https://github.com/samply/blaze/issues/2717))
* Accept URL Encoded Dollar Sign in Operation URLs ([#4157](https://github.com/samply/blaze/issues/4157))
* Increase Default Page Store Expiry to 5 Hours ([#4342](https://github.com/samply/blaze/issues/4342))

### Performance

* Improve JSON/CBOR Parsing Performance ([#4257](https://github.com/samply/blaze/issues/4257))
* Improve Performance of Resource Type Detection ([#4263](https://github.com/samply/blaze/issues/4263))
* Add ASCII Fast Path to URI Validation ([#4270](https://github.com/samply/blaze/issues/4270))
* Replace condp identical? with Inlining Macro ([#4315](https://github.com/samply/blaze/issues/4315))
* Split Primitive Interners by Extension Data ([#4317](https://github.com/samply/blaze/issues/4317))
* Encode LUIDs Without BigInteger and Guava Base32 ([#4355](https://github.com/samply/blaze/issues/4355))
* Remove Meta From Resource Handles ([#4384](https://github.com/samply/blaze/issues/4384))
* Store the Hash Inline in Resource Handles ([#4389](https://github.com/samply/blaze/issues/4389))
* Remove the FHIR Type From Resource Handles ([#4391](https://github.com/samply/blaze/issues/4391))
* Open Patient Last Change Iterator Only Once in CQL ([#4426](https://github.com/samply/blaze/issues/4426))

### Bugfixes

* Prohibit use of Unencrypted Paging Params ([#3164](https://github.com/samply/blaze/issues/3164))
* Restore OCI Labels of Docker Images ([#4378](https://github.com/samply/blaze/issues/4378))
* Fix Aggregate Operators on Quantity Lists ([#4394](https://github.com/samply/blaze/issues/4394))
* Fix Normalizing Such-That and Sort Expressions of Queries ([#4395](https://github.com/samply/blaze/issues/4395))
* Fix Interval Type Detection on Date Arithmetic ([#4396](https://github.com/samply/blaze/issues/4396))
* Fix Use of Closed Batch DB in $cql Operation ([#4417](https://github.com/samply/blaze/issues/4417))
* Retry Cassandra Requests When All Nodes Failed ([#4236](https://github.com/samply/blaze/issues/4236))
* Complete Kafka Last-T Future Off the Last-T Thread ([#4307](https://github.com/samply/blaze/issues/4307))
* Fix Error on Invalid _id or _list Search Values ([#4418](https://github.com/samply/blaze/issues/4418))
* Fix Cassandra Page Store Returning Nil on Miss ([#4347](https://github.com/samply/blaze/issues/4347))
* Reject Null Elements in Primitive Arrays ([#4253](https://github.com/samply/blaze/issues/4253))
* Keep modifierExtension in Bundle.entry.search ([#4255](https://github.com/samply/blaze/issues/4255))
* Fix Identifier memSize Ignoring Assigner ([#4258](https://github.com/samply/blaze/issues/4258))
* Find References in Nested Complex Types ([#4259](https://github.com/samply/blaze/issues/4259))
* Fix Null List Fields in Empty Complex Types ([#4284](https://github.com/samply/blaze/issues/4284))
* Fix FHIR Integer Without Value Equal to Integer 0 ([#4290](https://github.com/samply/blaze/issues/4290))
* Fix Ambiguous Page Store Token Hashing ([#4341](https://github.com/samply/blaze/issues/4341))
* Fix Ignored Parameters in Patient $everything ([#4156](https://github.com/samply/blaze/issues/4156))
* Support Binary Accept Headers in vread Interaction ([#4185](https://github.com/samply/blaze/issues/4185))
* Fix Error on Invalid Resource Id in Instance-Level URLs ([#4421](https://github.com/samply/blaze/issues/4421))
* Honor $expand Parameters on Existing Expansions ([#4237](https://github.com/samply/blaze/issues/4237))
* Fix Error After Frontend Session Expiry ([#4082](https://github.com/samply/blaze/issues/4082))
* Keep Return-To Target When Signing In ([#4144](https://github.com/samply/blaze/issues/4144))
* Do Not Cache Failed StructureDefinition Loads ([#4146](https://github.com/samply/blaze/issues/4146))
* Fix Rendering of Canonical References ([#4220](https://github.com/samply/blaze/issues/4220))

### Documentation

* Paging Session Documentation Contradicts the Implementation ([#4131](https://github.com/samply/blaze/issues/4131))
* Repeat Transaction Load Test Runs per System ([#4344](https://github.com/samply/blaze/issues/4344))
* Update FHIR Search Performance Numbers for A5N46 ([#4380](https://github.com/samply/blaze/issues/4380))
* Update FHIR Search Performance Numbers for LEA79 ([#4387](https://github.com/samply/blaze/issues/4387))
* Add Complex CQL Performance Query ([#4410](https://github.com/samply/blaze/issues/4410))
* Add AI Chat Animation to CQL Queries Docs ([#4415](https://github.com/samply/blaze/issues/4415))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/130?closed=1).

## v1.11.0

### Survey

Please take one minute to fill out the short [Blaze Usage Survey](https://tally.so/r/gD7VGP) — your feedback helps us prioritize future development.

### Summary

**Small transactions are written much faster.**

Not every workload writes big bundles. An ETL pipeline streams resources out of a hospital information system as they appear. An interoperability engine forwards a single Observation per HL7 v2 message. A client simply POSTs one resource at a time.

For all of them the size of a transaction is decided by the data source, not by Blaze. So such a workload can only go faster if Blaze processes more transactions per second.

Blaze now handles many small transactions together. It records them in its transaction log in batches, it takes the work of notifying subscribers about changed resources out of the indexing path, and it indexes the resources of several transactions at the same time.

Measured with the [transaction load test](https://blaze-server.org/performance/load-testing.html#transaction) on an enterprise server with fast SSDs, throughput went up from about 5,300 to about 18,000 transactions per second. That factor of 3.4 takes a five-hour import down to about an hour and a half.

Single writes get their answer sooner as well, because a transaction no longer has to wait for everything submitted ahead of it. On that server, with 128 clients writing at the same time, half of all transactions are answered within 7.8 ms and 99 percent within 12 ms.

On consumer grade hardware the gain is even bigger. There a sync to disk takes milliseconds rather than microseconds, and recording the transactions in batches spreads that cost over many of them.

The same test went from 163 to 1,974 transactions per second with 64 clients — twelve times as much — and reaches 4,064 transactions per second with 128 clients. Even the slowest one percent of the transactions is answered within 42 ms now, compared to 1.8 s before.

Overload gives a clear answer now, too. If far more transactions arrive than Blaze can process, it rejects them with `503 Service Unavailable`, so the memory usage stays bounded. The limit of 1,024 transactions that are submitted but not yet fully processed leaves room for 1,024 clients writing at the same time and can be changed with `DB_MAX_IN_FLIGHT_TRANSACTIONS`.

**Disk performance can be measured from within Blaze.**

Blaze is designed for fast local NVMe storage, and slow disks are the most common reason for a slow deployment.

Blaze now brings its own disk performance measurement, which runs as a job. It can be started in the Jobs section of the admin UI or through the new system-level [$disk-perf](https://blaze-server.org/api/operation/disk-perf.html) operation, for which blazectl v1.5 provides a `disk-perf` subcommand.

The measurement uses an I/O profile similar to the one the databases of Blaze produce: sequential writes like the ones during compactions, random reads of database blocks at rising concurrency like the ones during queries, and small appends each followed by a sync to disk like the ones of the write-ahead logs.

Besides the raw numbers — throughput, IOPS, latency percentiles and syncs per second — the job reports a score between 0 and 100 together with a rating from excellent to insufficient. That way operators can tell whether their storage is fast enough before going into production. The database page of the admin UI shows the results of the most recent run.

### Enhancements

* Add Disk Performance Measurement Job ([#3895](https://github.com/samply/blaze/issues/3895))
* Support Canonical URLs in Search Params ([#3344](https://github.com/samply/blaze/issues/3344))

### Performance

* Improve Throughput of Small Transactions ([#4103](https://github.com/samply/blaze/issues/4103))

### Bugfixes

* Fix Serialisation of Contained Resources ([#3998](https://github.com/samply/blaze/issues/3998))
* Fix Parsing of Negative Time Zone Offsets ([#4012](https://github.com/samply/blaze/issues/4012))
* Fix Null Bounds in Converted FHIR Period Intervals ([#3913](https://github.com/samply/blaze/issues/3913))
* Implement Multiply for Integer ([#113](https://github.com/samply/blaze/issues/113))
* Accept `_summary=false` on Search With Strict Handling ([#4051](https://github.com/samply/blaze/issues/4051))
* Use Search Param Code in CapabilityStatement ([#3955](https://github.com/samply/blaze/issues/3955))
* Map Unavailable Anomaly to 503 and Transient ([#4050](https://github.com/samply/blaze/issues/4050))
* Retry Job Number Increment on Concurrent Update ([#4057](https://github.com/samply/blaze/issues/4057))
* Add Node Label to Node Duration Metric ([#4067](https://github.com/samply/blaze/issues/4067))
* Fix Empty `_include` Dropdown in Search Form ([#4069](https://github.com/samply/blaze/issues/4069))
* Fix Flashing Loading Indicator on Search Pages ([#3994](https://github.com/samply/blaze/issues/3994))
* Fix Dropdown Item Hover Color in Dark Mode ([#4061](https://github.com/samply/blaze/issues/4061))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/128?closed=1).

## v1.10.1

### Survey

Please take one minute to fill out the short [Blaze Usage Survey](https://tally.so/r/gD7VGP) — your feedback helps us prioritize future development.

### Bugfixes

* Fix Interval Type Detection for Converted FHIR Values ([#3795](https://github.com/samply/blaze/issues/3795))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/129?closed=1).

## v1.10.0

### Survey

Please take one minute to fill out the short [Blaze Usage Survey](https://tally.so/r/gD7VGP) — your feedback helps us prioritize future development.

### Enhancements

* Add `parameters` Input to $evaluate-measure ([#3745](https://github.com/samply/blaze/issues/3745))
* Add Option to Disable MeasureReport Persistence ([#3755](https://github.com/samply/blaze/issues/3755))

### Performance

* Pull Match Resources During the Type Search Scan ([#3720](https://github.com/samply/blaze/issues/3720))

### Bugfixes

* Constrain Paging Link Header Size ([#3759](https://github.com/samply/blaze/issues/3759))
* Report Modifier below as Unsupported for Type Non-Canonicals ([#3635](https://github.com/samply/blaze/issues/3635))

### Documentation

* Improve FHIR Search Performance Documentation ([#3766](https://github.com/samply/blaze/issues/3766))
* Document CA Certificate Injection ([#3575](https://github.com/samply/blaze/issues/3575))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/127?closed=1).

## v1.9.0

### Survey

Please take one minute to fill out the short [Blaze Usage Survey](https://tally.so/r/gD7VGP) — your feedback helps us prioritize future development.

### Performance

* Optimize _lastUpdated Search Parameter ([#3624](https://github.com/samply/blaze/issues/3624))

### Bugfixes

* Fix Wrong _lastUpdated Search Results After No-op Updates ([#3710](https://github.com/samply/blaze/issues/3710))
* Fix Use of Bloom Filters Newer Than the Database ([#3698](https://github.com/samply/blaze/issues/3698))

### Maintenance

* Update LOINC to Version 2.82 ([#3711](https://github.com/samply/blaze/issues/3711))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/125?closed=1).

## v1.8.0

### Survey

Please take one minute to fill out the short [Blaze Usage Survey](https://tally.so/r/gD7VGP) — your feedback helps us prioritize future development.

### Enhancements

* Implement FHIR Search Chaining longer than one Hop ([#3606](https://github.com/samply/blaze/issues/3606))
* Implement Previous Page Links ([#3636](https://github.com/samply/blaze/issues/3636))
* Add CodeSystem $lookup operation to Frontend UI ([#3521](https://github.com/samply/blaze/issues/3521))

### Performance

* Replace ByteBuffer with ByteString.Builder for Index Key Encoding ([#3630](https://github.com/samply/blaze/issues/3630))

### Bugfixes

* Fix Error Combining Composite Token-Token Params ([#3642](https://github.com/samply/blaze/issues/3642))
* History Index Access Scans Whole Index When since-t Is Set ([#3625](https://github.com/samply/blaze/issues/3625))
* Reject null elements in repeating elements of FHIR complex types ([#3620](https://github.com/samply/blaze/issues/3620))
* Implement missing -optimize method on Interval record ([#3613](https://github.com/samply/blaze/issues/3613))

### Documentation

* Document Commit and Issue Title Conventions ([#3679](https://github.com/samply/blaze/issues/3679))
* Document apply-time WriteBatch structure in v1 database docs ([#3648](https://github.com/samply/blaze/issues/3648))
* Correct and expand database index documentation ([#3632](https://github.com/samply/blaze/issues/3632))
* Fix Section Level of Search Type – Query Plan ([#3622](https://github.com/samply/blaze/issues/3622))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/124?closed=1).

## v1.7.0

### Notes

JWT validation now supports enforcing the `iss` (issuer) and `aud` (audience) claims. It is strongly recommended to set the `OPENID_PROVIDER_ISSUER` and `OPENID_AUDIENCE` environment variables to prevent tokens minted for other applications from being accepted by Blaze.

### Survey

Please take one minute to fill out the short [Blaze Usage Survey](https://tally.so/r/gD7VGP) — your feedback helps us prioritize future development.

### Security

* Fix JWT Validation to Enforce iss and aud Claims ([#3552](https://github.com/samply/blaze/issues/3552))

### Enhancements

* Implement CQL ValueSet Retrieve ([#3279](https://github.com/samply/blaze/issues/3279))
* Implement the in Modifier for Token Search Params ([#1970](https://github.com/samply/blaze/issues/1970))
* Implement $versions Operation ([#3594](https://github.com/samply/blaze/issues/3594))
* Implement filter parameter on ValueSet/$expand ([#3570](https://github.com/samply/blaze/issues/3570))
* Add OIDC Auth for External Terminology Service ([#3537](https://github.com/samply/blaze/issues/3537))
* Periodically Log JVM Memory and GC Usage ([#3522](https://github.com/samply/blaze/issues/3522))

### Performance

* Add Write-Through Cache Support to Local Page Store ([#3548](https://github.com/samply/blaze/issues/3548))

### Bugfixes

* Fix Paging on Type Search with Non-existing Patient References ([#3601](https://github.com/samply/blaze/issues/3601))
* Fix HTTP Status 500 when Searching Resources in a Transaction ([#3584](https://github.com/samply/blaze/issues/3584))
* Escalate Cassandra Read Consistency from ONE to QUORUM on Not-Found Retry ([#3561](https://github.com/samply/blaze/issues/3561))

### Documentation

* Fix Missing Favicon in Docs ([#3524](https://github.com/samply/blaze/issues/3524))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/121?closed=1).

## v1.6.2

### Bugfixes

* Fix SNOMED CT CodeSystem Generation ([#3456](https://github.com/samply/blaze/issues/3456))
* Resolve Versions in Terminology Service ([#3470](https://github.com/samply/blaze/issues/3470))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/123?closed=1).

## v1.6.1

### Maintenance

* Update SNOMED CT Release Versions ([#3435](https://github.com/samply/blaze/issues/3435))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/122?closed=1).

## v1.6.0

### Enhancements

* Support Multiple Codings in Terminology Operations ([#3347](https://github.com/samply/blaze/issues/3347))

### Bugfixes

* Fix Incomplete CQL Operator Normalization ([#3386](https://github.com/samply/blaze/issues/3386))
 
The full changelog can be found [here](https://github.com/samply/blaze/milestone/119?closed=1).

## v1.5.1

### Bugfixes

* Fix FHIR _lastUpdated Inequality Search False Positives ([#3367](https://github.com/samply/blaze/issues/3367))
* Fix Missing FHIR Types in OperationOutcome ([#3365](https://github.com/samply/blaze/issues/3365))
* Fix CQL Operator InCodeSystem with external TS ([#3349](https://github.com/samply/blaze/issues/3349))
* Fix Sorting by _lastUpdated ([#904](https://github.com/samply/blaze/issues/904))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/120?closed=1).

## v1.5.0

### Notes

The sizing of the resource cache is changed from count-based to size-based. The env var `DB_RESOURCE_CACHE_SIZE` is replaced by the env var `DB_RESOURCE_CACHE_SIZE_RATIO`. It's default is `0.25` so that 25 % of the Java Heap memory is used for the resource cache. That default should be safe for most deployments. It can be increased but not over `0.8` or 80 %. Please only increase the ratio if [Monitoring](https://blaze-server.org/monitoring.html) is available.

Health checks are now officially supported via `wget`. In case you use `curl` for health checks, please replace it with `wget`. The `curl` command will be removed from the images in release v1.6.

### Enhancements

* Switch Resource Cache Sizing from Count to Memory-Based ([#3253](https://github.com/samply/blaze/issues/3253))
* Implement $cql Operation ([#3230](https://github.com/samply/blaze/issues/3230))
* Implement CQL Operator InCodeSystem ([#3157](https://github.com/samply/blaze/issues/3157))
* Implement Basic VCL Support ([#3275](https://github.com/samply/blaze/issues/3275))
* Offer Health Checks ([#3338](https://github.com/samply/blaze/issues/3338))

### Bugfixes

* Disable CompartmentResourceType Index Usage ([#3294](https://github.com/samply/blaze/issues/3294))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/117?closed=1).

## v1.4.2

The security fix is relevant for the frontend. Please update.

### Security

* Fix CVE-2025-15467: Out-of-bounds Write

## v1.4.1

### Security

* Fix CVE-2025-64756: glob Command Injection ([#3212](https://github.com/samply/blaze/pull/3212))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/118?closed=1).

## v1.4.0

### Notes

Review the new `DB_SCALE_FACTOR` configuration option. If your Blaze server stores more than 50,000 patients or 50 million resources, increase this factor following the [Production Configuration Guide](https://blaze-server.org/production-configuration.html). Increasing the scale factor from 1 to 4 yielded approximately 1.5× faster transactions in our measurements. Additionally, this reduces the number of database files, which helps avoid `ulimit` issues.  

### Enhancements

* Introduce Scale Factor Config for Large Databases ([#2434](https://github.com/samply/blaze/issues/2434))
* Enable RocksDB WAL Sync ([#3204](https://github.com/samply/blaze/issues/3204))

### Documentation

* Rename Tuning Guide ([#3199](https://github.com/samply/blaze/issues/3199))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/116?closed=1).

## v1.3.1

### Bugfixes

* Problem with :iterate and _revinclude in search parameters ([#3143](https://github.com/samply/blaze/issues/3143))
* Fix Startup Failure on BASE_URL with Trailing Slash ([#3150](https://github.com/samply/blaze/issues/3150))
* Fix Resolution of Overloaded CQL Functions ([#3170](https://github.com/samply/blaze/issues/3170))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/115?closed=1).

## v1.3.0

### Enhancements

* Implement ValueSet References ([#110](https://github.com/samply/blaze/issues/110))
* Implement CQL Instance Expression for FHIR Types ([#3126](https://github.com/samply/blaze/issues/3126))
* Fail on Unsupported FHIR Search Modifier ([#2951](https://github.com/samply/blaze/issues/2951))

### Performance

* Optimize Chained Queries ([#3131](https://github.com/samply/blaze/issues/3131))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/114?closed=1). 

## v1.2.0

### Enhancements

* Implement _since for Patient $everything ([#1636](https://github.com/samply/blaze/issues/1636))
* Fetch All Public Keys from the OIDC Provider ([#3090](https://github.com/samply/blaze/issues/3090))

### Performance

* Prevent Cache Thrashing During Large Resource Scans ([#3086](https://github.com/samply/blaze/issues/3086))
* Improve Performance of FHIR Search Queries with 10k Values ([#3112](https://github.com/samply/blaze/issues/3112))
* Allow to Cache Larger CQL Expressions ([#3113](https://github.com/samply/blaze/issues/3113))
* Optimize DateTime Parsing ([#3064](https://github.com/samply/blaze/issues/3064))
* Remove Duplicate Search Params and Values ([#3036](https://github.com/samply/blaze/issues/3036))

### Bugfixes

* Fix Incorrect Search on Resources with Varying ID Length ([#3103](https://github.com/samply/blaze/issues/3103))
* Fix Regression In Resource Memory Consumption ([#3008](https://github.com/samply/blaze/issues/3008))
* Allow Strings with Unicode Chars Outside U+FFF ([#2984](https://github.com/samply/blaze/issues/2984))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/112?closed=1).

## v1.1.2

### Bugfixes

* Fix Paging on _id Parameter with Unsorted IDs ([#2960](https://github.com/samply/blaze/issues/2960))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/113?closed=1).

## v1.1.1

### Bugfixes

* Fix Paging with FHIR Search _id Parameter ([#2953](https://github.com/samply/blaze/issues/2953))

### Minor Enhancements

* Implement Frontend Dark Mode ([#2926](https://github.com/samply/blaze/issues/2926))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/111?closed=1).

## v1.1.0

### Enhancements

* Improve FHIR Search Performance for Multiple Params and Values ([#799](https://github.com/samply/blaze/issues/799))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/110?closed=1).

## v1.0.4

### Bugfixes

* Fix Query Sort in CQL ([#1315](https://github.com/samply/blaze/issues/1315))
* Mark Resources in Normal UI View as Subsetted ([#2756](https://github.com/samply/blaze/issues/2756))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/109?closed=1).

## v1.0.3

### Minor Enhancements

* Support Resolving Relative References in Transaction Bundles ([#2734](https://github.com/samply/blaze/issues/2734))
* Search for text/cql Content in Library ([#2718](https://github.com/samply/blaze/issues/2718))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/108?closed=1).

## v1.0.2

### Bugfixes

* Fix Stale Page Links ([#2719](https://github.com/samply/blaze/issues/2719))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/107?closed=1).

## v1.0.1

### Bugfixes

* Fix Consent Resource policyRule Property ([#2700](https://github.com/samply/blaze/issues/2700))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/106?closed=1).

## v1.0.0

### Notes

The version 1.0.0 is fully compatible with development versions starting with zero like all versions since v0.11.0. An upgrade to v1.0.0 with an existing database is no problem at all. The timing to go to v1.0.0 was overdue because Blaze is stable for at least two years now and is widely used in production. In conclusion, this version is not special except for it's actual number.  

One important aspect of a version 1.0.0 was added: Docker Image Signing. Docker images can now be verified to be build on GitHub on a certain tag like v1.0.0. The documentation to run the verification locally can be found [here](https://blaze-server.org/deployment.html).

### Enhancements

* Implement Summary Mode for all Resources ([#199](https://github.com/samply/blaze/issues/199))
* Implement Async Request Pattern for POST Requests ([#2648](https://github.com/samply/blaze/issues/2648))
* Implement BCP 47 Code System ([#2505](https://github.com/samply/blaze/issues/2505))

### Security

* Remove CORS Header ([#2691](https://github.com/samply/blaze/issues/2691))
* Sign Docker Images ([#2678](https://github.com/samply/blaze/pull/2678))

### Bugfixes

* Fix missing Value Access in Some DateTime Types ([#2686](https://github.com/samply/blaze/issues/2686))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/85?closed=1).

## v0.34.0

### Notes

This is mostly a bug-fix release with some [Terminology Service](https://blaze-server.org/terminology-service.html) enhancements. 

### Enhancements

* Add Terminology Operations UI ([#2544](https://github.com/samply/blaze/issues/2544))
* Support system-version Parameter on ValueSet $validate-code ([#2536](https://github.com/samply/blaze/issues/2536))
* Implement Summary Mode for Code Systems and Value Sets ([#2527](https://github.com/samply/blaze/issues/2527))
* Add LOINC Answer List Property answer-list ([#2471](https://github.com/samply/blaze/issues/2471))

### Bugfixes

* Fix Low and High Property Access on Interval ([#2467](https://github.com/samply/blaze/issues/2467))
* Fix SNOMED CT Versions ([#2515](https://github.com/samply/blaze/issues/2515))
* Fix Conditional Delete in Transaction ([#2574](https://github.com/samply/blaze/issues/2574))
* Remove Maximum String Length on JSON Payload ([#2577](https://github.com/samply/blaze/issues/2577))
* Fix False Positives while Searching for References ([#2592](https://github.com/samply/blaze/issues/2592))
* Fix Thread Deadlock on Large Batches ([#2584](https://github.com/samply/blaze/issues/2584))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/105?closed=1).

## v0.33.0

### Enhancements

* Support Custom Profiles ([#979](https://github.com/samply/blaze/issues/979))
* Implement Direct Upload and Download of Binary Content at the Binary Endpoint ([#2009](https://github.com/samply/blaze/issues/2009))
* Terminology Service SCT Multi-Module Support ([#2448](https://github.com/samply/blaze/issues/2448))
* Include System Operations in the Capability Statement ([#1788](https://github.com/samply/blaze/issues/1788))
* Improve Error Message while Fetching the Public Key ([#2379](https://github.com/samply/blaze/issues/2379))

### Bugfixes

* Mask Settings containing Secrets in Admin API ([#2403](https://github.com/samply/blaze/issues/2403))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/104?closed=1).

## v0.32.0

### New Features

* First Preview of Terminology Services ([#2377](https://github.com/samply/blaze/issues/2377))

### Bugfixes

* Fix Issues with Rebuilding the PatientLastChange Index ([#2372](https://github.com/samply/blaze/issues/2372))
* Fix Negative Total Values in History Bundles Generated ([#2357](https://github.com/samply/blaze/issues/2357))

### Documentation

The generated documentation (https://blaze-server.org/) was improved considerably and is now preferred over using direct Markdown files from the repository. 

## UI

* Add Logo and Lexend Font to UI ([#2323](https://github.com/samply/blaze/pull/2323))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/103?closed=1).

## v0.31.0

### Enhancements

* Implement Direct Download of Binary Content at the Binary Endpoint ([#2108](https://github.com/samply/blaze/issues/2108))
* Implement Parameter _total in FHIR Search ([#2226](https://github.com/samply/blaze/issues/2226)) ([docs](https://github.com/samply/blaze/blob/5efaa3a21ed4005ab7bfa876c58ebb31110a6829/docs/api.md?plain=1#L110))
* Create Operation $compact ([#208](https://github.com/samply/blaze/issues/208)) ([docs](https://github.com/samply/blaze/blob/main/docs/api/operation/compact.md))
  
### Bugfixes

* Fix Optimised FHIR Search with Subject References ([#2293](https://github.com/samply/blaze/issues/2293))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/100?closed=1).

## v0.30.2

### Performance

* Improve FHIR Search Performance with Subject References ([#2161](https://github.com/samply/blaze/issues/2161))

### Documentation

* Add Note About Fix Context Path When Using the UI ([#2135](https://github.com/samply/blaze/issues/2135))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/102?closed=1).

## v0.30.1

### Bugfixes

* Fix Returning Resources with Non-Matching Identifier ([#2111](https://github.com/samply/blaze/issues/2111))

### Enhancements (alpha)

* Implement the delete-history Command ([#1382](https://github.com/samply/blaze/issues/1382)) ([docs](https://github.com/samply/blaze/blob/main/docs/api/interaction/delete-history.md))
* Implement Operation $purge on Patient ([#1298](https://github.com/samply/blaze/issues/1298)) ([docs](https://github.com/samply/blaze/blob/main/docs/api/operation/patient-purge.md))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/99?closed=1).

## v0.30.0

### Enhancements

* Implement Conditional Delete ([#1953](https://github.com/samply/blaze/issues/1953))
* Encrypt Query Params in Page Links ([#1995](https://github.com/samply/blaze/issues/1995))

### Bugfixes

* Fix False Positives while Checking Referential Integrity ([#2015](https://github.com/samply/blaze/issues/2015))
* Patient $everything Ignores Query Params when Paging ([#2014](https://github.com/samply/blaze/issues/2014))
* Fix Parsing of Dates starting with a Zero in the Year Component ([#2003](https://github.com/samply/blaze/issues/2003))
* Fix Status Code of Type-Level $evaluate-measure Operation ([#512](https://github.com/samply/blaze/issues/512))
* CQL Now Should return a LocalDateTime ([#1966](https://github.com/samply/blaze/issues/1966))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/94?closed=1).

## v0.29.3

### Bugfixes

* Add Hack to allow FHIRPath As Type Specifier on Collections ([#1568](https://github.com/samply/blaze/issues/1568))

### Performance

* Optimize CQL by Removing Retrieve Expressions with Non-Matching Codes ([#1952](https://github.com/samply/blaze/issues/1952))

### Minor Enhancements

* Support Search Parameters with Type uri and Data Type url ([#1956](https://github.com/samply/blaze/issues/1956))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/97?closed=1).

## v0.29.2

### Notes

This is a minor performance update which adds further optimizations on top of [#1899](https://github.com/samply/blaze/issues/1899). The optimizations eliminate whole logic branches in case Medication resources don't match.  

### Performance

* Optimize CQL Exists over Empty Lists into False ([#1943](https://github.com/samply/blaze/issues/1943))
* Optimize CQL Logical Expressions ([#1944](https://github.com/samply/blaze/issues/1944))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/96?closed=1).

## v0.29.1

### Bugfixes

* Fix Error While Optimizing CQL Queries ([#1942](https://github.com/samply/blaze/issues/1942))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/95?closed=1).

## v0.29.0

### Performance

* Improve Performance Evaluating MedicationAdministration Queries ([#1899](https://github.com/samply/blaze/issues/1899))

### Enhancements

* Implement the ToConcept Function and Equivalence on Concept ([#1872](https://github.com/samply/blaze/issues/1872))

### Bugfixes

* Ignore Unknown Values of the _summary Search Param ([#1863](https://github.com/samply/blaze/issues/1863))

### Minor Enhancements

* Add Patient Compartment Definition to Capability Statement ([#1858](https://github.com/samply/blaze/issues/1858))

### Documentation

* Update CQL Performance Documentation ([#1880](https://github.com/samply/blaze/issues/1880))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/93?closed=1).

## v0.28.0

**!!! IMPORTANT !!!**

This release contains database schema additions, so that the database can't be opened with older versions of Blaze. Downgrades are not possible.

### Notes

A new index called `PatientLastChange` which will be automatically created and filled at the startup of Blaze. The index is used for the new CQL cache feature ([#1051](https://github.com/samply/blaze/issues/1051)). Except for the caching, Blaze will work fully during index buildup. The index will be ready once the log message "Finished building PatientLastChange index of main node." appears.

After the index buildup, the CQL Cache can be activated by setting `CQL_EXPR_CACHE_SIZE` to a size of heap memory in MiB and restarting Blaze. 

### New Features

* Cache Results of the Exists CQL Expression ([#1051](https://github.com/samply/blaze/issues/1051))

### Bugfixes

* Fix JSON Rendering in UI ([#1813](https://github.com/samply/blaze/issues/1813))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/91?closed=1).

## v0.28.0-rc.1

### New Features

* Cache Results of the Exists CQL Expression ([#1051](https://github.com/samply/blaze/issues/1051))

### Bugfixes

* Fix JSON Rendering in UI ([#1813](https://github.com/samply/blaze/issues/1813))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/91?closed=1).

## v0.27.1

### Enhancements

* Enable FHIR Search by _tag ([#1801](https://github.com/samply/blaze/issues/1801))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/92?closed=1).

## v0.27.0

### New Features

* Support Asynchronous Interaction Request Pattern ([#1735](https://github.com/samply/blaze/issues/1735))

### Bugfixes

* Fix Delivering too Many Search Results in Some Cases ([#1685](https://github.com/samply/blaze/issues/1685))

### Performance

* Lower Memory Consumption while Evaluating Stratifiers ([#1723](https://github.com/samply/blaze/issues/1723))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/88?closed=1).

## v0.26.2

### Operation

* Remove Need for FHIR Validator Local Package Cache ([#1709](https://github.com/samply/blaze/issues/1709))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/89?closed=1).

## v0.26.1

### Bugfixes

* Fix Rendering of Recursive FHIR Structures ([#1552](https://github.com/samply/blaze/issues/1648))
* Fix Rendering of Primitive Extensions ([#1552](https://github.com/samply/blaze/issues/1677))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/87?closed=1).

## v0.26.0

### Notes

This version of Blaze comes the first time with a frontend (Web UI). That frontend is required to use the new [Job System](https://github.com/samply/blaze/blob/v0.26.0/docs/frontend.md#job-system) which starts with a job for incremental update of indices. The deployment documentation including the new frontend container can be found [here](https://github.com/samply/blaze/v0.26.0/develop/docs/deployment/full-standalone.md). 

If the frontend is not needed, nothing will change for the deployment of the Blaze container.

This version will also create two new directories in the data volume called `admin-index` and `admin-transaction`. That directories will contain the administrative database storing the jobs of the job system. That database works identically to the main database but is separated in order to not interfere with the normal FHIR resources.

### Enhancements

* Implement Incremental Update of Indices ([#1442](https://github.com/samply/blaze/issues/1442)) 

* Implement a Persistent Job Scheduler ([#1486](https://github.com/samply/blaze/issues/1486))

* Implement Date Ranges for Patient $everything ([#1581](https://github.com/samply/blaze/issues/1581))

### Changes

Only relevant in the the integrated frontend was already used.

* Separate Frontend from Blaze ([#1569](https://github.com/samply/blaze/pull/1569))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/86?closed=1).

## v0.25.0

### Notes

If you don't have [referential integrity disabled](https://github.com/samply/blaze/blob/v0.26.0/docs/importing-data.md#disabling-referential-integrity-checks), with v0.26.0, you will no longer be able to delete resources which are referenced by other resources. 

### Enhancements

* Maintain Referential Integrity while Deleting Resources ([#543](https://github.com/samply/blaze/issues/543))

### Bugfixes

* Fix XML Output for Resources with Control Chars ([#1552](https://github.com/samply/blaze/issues/1552))
* Make History Paging Stable ([#1509](https://github.com/samply/blaze/issues/1509))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/82?closed=1).

## v0.24.1

### Notes

Please update from v0.24.0 if you use variable length logical id's.

### Bugfixes

* Fix Error While Reading Non-Existent Resource ([#1475](https://github.com/samply/blaze/issues/1475))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/84?closed=1).
 
## v0.24.0

### Notes

This release contains performance improvements for FHIR search and CQL. Counting the number of resources by using `_summary=count` in FHIR search with more than one search parameter uses all cores now and so is up to 10 times faster than before. CQL queries which test the existence of multiple condition codes are up to twice as fast.

### Enhancements

* Implement Below Modifier for Canonical References ([#1418](https://github.com/samply/blaze/issues/1418))
* Add Admin UI ([#1408](https://github.com/samply/blaze/pull/1408))

### Bugfixes

* Fix FHIR Search Combination of Sorting and Token Search ([#1431](https://github.com/samply/blaze/issues/1431))
* FHIR Search _id Queries Should Not Return Deleted Patients ([#1415](https://github.com/samply/blaze/issues/1397))

### Performance

* Improve FHIR Search Count Performance ([#1466](https://github.com/samply/blaze/pull/1466))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/76?closed=1).

## v0.23.4

### Bugfixes

* Fix Error while Evaluating Measure with Population Basis Boolean ([#1397](https://github.com/samply/blaze/issues/1397))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/83?closed=1).

## v0.23.3

### Bugfixes

* Fix Quantity Comparison with Incompatible Units Fails ([#1385](https://github.com/samply/blaze/issues/1385))

### Minor Enhancements

* Implement Paging for the $everything Operation ([#1348](https://github.com/samply/blaze/issues/1348))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/81?closed=1).

## v0.23.2

### Bugfixes

* Include Supporting Resources in Patient $everything ([#1306](https://github.com/samply/blaze/issues/1306))

### Minor Enhancements

* Support filtering for elements in CapabilityStatement ([#1250](https://github.com/samply/blaze/issues/1250))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/80?closed=1).

## v0.23.1

### Bugfixes

* Fix Operation Patient $everything returns Duplicate Entries ([#1287](https://github.com/samply/blaze/issues/1287))

### Minor Enhancements

* Improve Error Reporting on CQL Parsing Problems ([#1275](https://github.com/samply/blaze/issues/1275))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/79?closed=1).

## v0.23.0

### Enhancements

* Implement Full Support for Relationship Queries ([#493](https://github.com/samply/blaze/issues/493))
* Implement FHIR Search Sorting by ID ([#1254](https://github.com/samply/blaze/issues/1254))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/74?closed=1).

## v0.22.3

### Bugfixes

* Fix Empty Results in Certain Reverse Chaining FHIR Search Queries ([#1215](https://github.com/samply/blaze/issues/1215))

### Performance

* Remove Usage of Small Direct Byte Buffers ([#1176](https://github.com/samply/blaze/pull/1176))
* Replace Allocation Heavy Functions ([#1198](https://github.com/samply/blaze/pull/1198))

### Operation

* Add Put Metric to Resource Store ([#1187](https://github.com/samply/blaze/pull/1187))

### Documentation

* Update CQL Performance Documentation ([#1177](https://github.com/samply/blaze/pull/1177))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/78?closed=1).

## v0.22.2

### Enhancements

* Index all Value Types of Numerical Search Params ([#1165](https://github.com/samply/blaze/issues/1165))

### Bugfixes

* Fix Error Handling on Non-Existing Patient ([#1104](https://github.com/samply/blaze/issues/1104))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/77?closed=1).

## v0.22.1

### Bugfixes

* Resolve Relative Attachment.url Values Like References ([#804](https://github.com/samply/blaze/issues/804))

### Performance

* Skip Indexing Unnecessary Compartment Values ([#1045](https://github.com/samply/blaze/pull/1045))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/75?closed=1).

## v0.22.0

It's not recommended to downgrade from this version to an older version because [#1041](https://github.com/samply/blaze/pull/1041) introduces a new transaction command called `keep` that would be ignored by older versions. However the transaction log is only read at the moment transactions happen or if the index is rebuild. So it will be ok to downgrade in emergency without rebuilding the index.

### New Features

* Implement Operation Patient $everything ([#1037](https://github.com/samply/blaze/pull/1037))
* Add Basic Frontend ([#951](https://github.com/samply/blaze/pull/951))
 
### Enhancements

* Ensure History Changes only if Resource Changes ([#1041](https://github.com/samply/blaze/pull/1041))

### Performance

* Improve Database Sync Efficiency ([#1039](https://github.com/samply/blaze/pull/1039))

### Bugfixes

* Fix Evaluate Measure Generating Duplicate List IDs ([#1036](https://github.com/samply/blaze/pull/1036))
* Fix Comparison of Length Result not Possible in CQL ([#1035](https://github.com/samply/blaze/pull/1035))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/68?closed=1).

## v0.21.0

### New Features

* Add Support for Custom Search Parameters ([#1025](https://github.com/samply/blaze/pull/1025))
* Add Link Headers ([#1003](https://github.com/samply/blaze/pull/1003))

### Performance

* Make Count Queries Parallel ([#998](https://github.com/samply/blaze/pull/998))

### Operation

* Add RocksDB Block Cache Usage Metrics ([#1008](https://github.com/samply/blaze/pull/1008))
* Add RocksDB Table Reader Usage Metric ([#1011](https://github.com/samply/blaze/pull/1011))

### Bugfixes

* Fix High Memory Usage of RocksDB ([#1030](https://github.com/samply/blaze/issues/1030))
* Fix Low Capacity of Paging Tokens ([#1029](https://github.com/samply/blaze/issues/1029))
* Fix Non-Stable Paging ([#1000](https://github.com/samply/blaze/pull/1000))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/64?closed=1).

## v0.20.6

### Bugfixes

* Fix Gender Values with Extensions Not Found in CQL ([#993](https://github.com/samply/blaze/issues/993))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/72?closed=1).

## v0.20.5

### Bugfixes

* Fix Extended Birth Date in CQL ([#985](https://github.com/samply/blaze/pull/985))
* Fix Extended Instant ([#984](https://github.com/samply/blaze/pull/984))

### Minor Enhancements

* Add Profiles to Capability Statement ([#983](https://github.com/samply/blaze/issues/983))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/71?closed=1).

## v0.20.4

### Bugfixes

* Fix Date Equal Search and Add Missing Prefixes ([#975](https://github.com/samply/blaze/pull/975))
* Handle Case of Missing Resource Contents ([#974](https://github.com/samply/blaze/pull/974))
* Fix Null Resource in Transactions Result in a 500 ([#969](https://github.com/samply/blaze/pull/969))

### Minor Enhancements

* Support for Search prefixes sa and eb ([#666](https://github.com/samply/blaze/issues/666))

### Performance

* Improve Date Search Performance ([#977](https://github.com/samply/blaze/pull/977))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/70?closed=1).

## v0.20.3

### Documentation

* Generate GitHub Pages from Documentation ([#955](https://github.com/samply/blaze/pull/955))

### Performance

* Improve Performance Evaluating Measures without Stratifier ([#962](https://github.com/samply/blaze/pull/962))
* Strip Narrative from Structure Definitions ([#959](https://github.com/samply/blaze/pull/959))

### Minor Enhancements

* Add First Link to Searchset Bundles ([#961](https://github.com/samply/blaze/pull/961))

### Operation

* Add Estimated Size to Cache Metrics ([#963](https://github.com/samply/blaze/pull/963))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/69?closed=1).

## v0.20.2

### Other

* Update Dependencies ([#943](https://github.com/samply/blaze/pull/943))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/65?closed=1).

## v0.20.1

### Bugfixes

* Fix URL Generation ([#932](https://github.com/samply/blaze/pull/932))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/63?closed=1).

## v0.20.0

### New Features

* Implement Special Search Parameter _elements ([#923](https://github.com/samply/blaze/pull/923))

* Implement First Parts of Operation $graphql ([#924](https://github.com/samply/blaze/pull/924))  

### Bugfixes

* Fix Indexing Error during Soundex Calculation ([#928](https://github.com/samply/blaze/pull/928))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/59?closed=1).

## v0.19.4

### Bugfixes

* Allow Writing Large Binary Resources in XML Format ([#919](https://github.com/samply/blaze/pull/919))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/62?closed=1).

## v0.19.3

### Bugfixes

* Fix System Search Paging ([#910](https://github.com/samply/blaze/pull/910))

### Documentation

* Extend Documentation of Data Sync ([#911](https://github.com/samply/blaze/pull/911))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/61?closed=1).

## v0.19.2

### Bugfixes

* Fix _lastUpdated Search Returning a Resource more than Once ([#882](https://github.com/samply/blaze/issues/882))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/60?closed=1).

## v0.19.1

### Security

* Update Dependencies ([#898](https://github.com/samply/blaze/pull/898))
* Update Dependencies ([#899](https://github.com/samply/blaze/pull/899))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/58?closed=1).

## v0.19.0

### New Features

* Add Evaluate Measure Timeout ([#888](https://github.com/samply/blaze/pull/888))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/38?closed=1).

## v0.18.6

### Documentation

* Enhance Development Docs ([#878](https://github.com/samply/blaze/pull/878))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/57?closed=1).

## v0.18.5

### New Features

* Support HTTP Header If-None-Match in Update Interactions ([#782](https://github.com/samply/blaze/issues/782))
* Add a Backport of R5 Quantity Stratum Values ([#853](https://github.com/samply/blaze/pull/853))
* Return CodeableConcepts as is for Strata ([#851](https://github.com/samply/blaze/pull/851))
* Implement CQL ToRatio ([#840](https://github.com/samply/blaze/pull/840))
* Implement CQL Concept Data Type ([#839](https://github.com/samply/blaze/pull/839))

### Bugfixes

* Fix Date Search ([#864](https://github.com/samply/blaze/pull/864))

### Operation

* Decrease Size of Docker Image ([#858](https://github.com/samply/blaze/pull/858))

## v0.18.4

### Bugfixes

* Fix CQL Function Argument Hiding ([#835](https://github.com/samply/blaze/pull/835))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/55?closed=1).

## v0.18.3

### Operation

* Revert Purging curl for Future Docker Health Checks ([#831](https://github.com/samply/blaze/pull/831))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/54?closed=1).

## v0.18.2

### Bugfixes

* Fix Storage of Bundles with References ([#822](https://github.com/samply/blaze/pull/822))

### Security

* Update Dependencies ([#824](https://github.com/samply/blaze/pull/824))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/53?closed=1).

## v0.18.1

### Security

* Update Dependencies ([#817](https://github.com/samply/blaze/pull/817))
* Uninstall wget because of CVE-2021-31879 ([#801](https://github.com/samply/blaze/pull/801))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/52?closed=1).

## v0.18.0

### New Features

* Allow Population Basis Differ from Subject in Measures ([#768](https://github.com/samply/blaze/pull/768))
* Implement Sorting by _lastUpdated ([#98](https://github.com/samply/blaze/issues/98))
* Allow Metadata Requests in Batches ([#781](https://github.com/samply/blaze/pull/781))
* Allow to Set Separate RocksDB WAL Dirs ([#791](https://github.com/samply/blaze/pull/791))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/36?closed=1).

## v0.17.12

### Security

* Migrate to Eclipse Temurin because OpenJDK is Deprecated ([#773](https://github.com/samply/blaze/issues/773))

### Bugfixes

* Remove Bare Polymorph JSON Properties ([#772](https://github.com/samply/blaze/pull/772))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/51?closed=1).

## v0.17.11

### Bugfixes

* Fix Quantity Indexing without Value ([#764](https://github.com/samply/blaze/issues/764))
* Fix Deserialisation of Primitive Values in Extensions ([#767](https://github.com/samply/blaze/issues/767))

### Other Improvements

* Implement Functions in CQL ([#766](https://github.com/samply/blaze/pull/766))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/50?closed=1).

## v0.17.10

### Bugfixes

* Fix Reference Resolution on Extended Primitive References ([#758](https://github.com/samply/blaze/issues/758))

### Other Improvements

* Implement CQL ConvertsToTime ([#759](https://github.com/samply/blaze/pull/759))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/48?closed=1).

## v0.17.9

### Other Improvements

* Implement CQL ToTime and rearrange ToDate and ToDateTime ([#747](https://github.com/samply/blaze/pull/747))
* Improve CQL Error Message on Subtract ([#755](https://github.com/samply/blaze/pull/755))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/47?closed=1).

## v0.17.8

### Other

* Switch to Media Type text/cql-identifier for CQL Expressions ([#748](https://github.com/samply/blaze/pull/748))
* Update Dependencies ([#749](https://github.com/samply/blaze/pull/749))
* Update Dependencies ([#746](https://github.com/samply/blaze/pull/746))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/46?closed=1).

## v0.17.7

### Other

* Introduce Database Versioning ([#738](https://github.com/samply/blaze/pull/738))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/45?closed=1).

## v0.17.6

### Performance

* Improve Interning of Complex Types ([#725](https://github.com/samply/blaze/issues/725))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/44?closed=1).

## v0.17.5

### Bugfixes

* Allow Extensions on Date Data Type ([#371](https://github.com/samply/blaze/issues/371))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/43?closed=1).

## v0.17.4

### Bugfixes

* Return an Error on Incorrect Content-Type for Search Requests ([#524](https://github.com/samply/blaze/issues/524))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/42?closed=1).

## v0.17.3

### Bugfixes

* Fix Content Negotiation ([#710](https://github.com/samply/blaze/pull/710))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/41?closed=1).

## v0.17.2

### Bugfixes

* Fix Server Errors Because of Unencoded Error Outputs ([#706](https://github.com/samply/blaze/pull/706))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/40?closed=1).

## v0.17.1

### Performance Improvements

* Implement Parallel Multi-Get in KV Resource Store ([#699](https://github.com/samply/blaze/pull/699))

* Intern Some Extensions ([#696](https://github.com/samply/blaze/pull/696))

### Operation

* Add Metrics to KV Resource Store ([#698](https://github.com/samply/blaze/pull/698))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/39?closed=1).

## v0.17.0

### New Features

* Chained Search Params ([#691](https://github.com/samply/blaze/pull/691))

* Implement CQL ToBoolean ([#682](https://github.com/samply/blaze/pull/682))

* Add Reverse Include Values into CapabilityStatement ([#688](https://github.com/samply/blaze/pull/688))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/30?closed=1).

## v0.16.5

### Security

* Update Jackson Databind to v2.13.2.2 ([#668](https://github.com/samply/blaze/pull/668))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/35?closed=1).

## v0.16.4

### Security

* Update Jackson Databind to v2.13.2.1 ([#659](https://github.com/samply/blaze/pull/659))
* Remove Unused Oracle Linux Packages ([#653](https://github.com/samply/blaze/pull/653))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/34?closed=1).

## v0.16.3

### Bugfixes

* Trim Values in FHIR Search ([#644](https://github.com/samply/blaze/pull/644))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/33?closed=1).

## v0.16.2

### Bugfixes

* Fix Authentication in Batch Requests ([#641](https://github.com/samply/blaze/pull/641))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/32?closed=1).

## v0.16.1

### Performance Improvements

* Improve CQL Quantity Creation ([#621](https://github.com/samply/blaze/pull/621))
* Improve FHIRPath Performance ([#617](https://github.com/samply/blaze/pull/617))
* Intern Uri, Canonical, Code, Coding and CodeableConcept ([#628](https://github.com/samply/blaze/pull/628))
* Use Records For HumanName and Address, Intern Meta ([#633](https://github.com/samply/blaze/pull/633))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/31?closed=1).

## v0.16.0

### New Features

* Implement CQL FHIRHelpers ToInterval Function ([#612](https://github.com/samply/blaze/pull/612))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/23?closed=1).

## v0.15.6

### Other

* Update Dependencies ([#603](https://github.com/samply/blaze/pull/603))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/29?closed=1).

## v0.15.5

### New Features

* Implement FHIRPath Function extension ([#598](https://github.com/samply/blaze/pull/598))

### Bugfixes

* Fix NPE in Reference Resolution ([#599](https://github.com/samply/blaze/pull/599))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/28?closed=1).

## v0.15.4

### Bugfixes

* Consume the Whole Inputstream of Request Payloads ([#594](https://github.com/samply/blaze/pull/594))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/27?closed=1).

## v0.15.3

### Security

* Update Dependencies ([#585](https://github.com/samply/blaze/pull/585))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/26?closed=1).

## v0.15.2

### Security

* Update Google Protobuf to v3.19.2 ([#583](https://github.com/samply/blaze/pull/583))

### Other Improvements

* Enhance CQL Implementation ([#582](https://github.com/samply/blaze/pull/582))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/25?closed=1).

## v0.15.1

### Security

* Fix CVE-2021-3712 in Package openssl-libs 1:1.1.1k-4.el8 ([#574](https://github.com/samply/blaze/pull/574))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/24?closed=1).

## v0.15.0

### Operation

* Allow Setting the Database Sync Timeout ([#566](https://github.com/samply/blaze/pull/566))

### Bugfixes

* Ensure Error Response on Invalid Value in FHIR Search ([#563](https://github.com/samply/blaze/pull/563))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/20?closed=1).

## v0.14.1

### Other

* Update Dependencies ([#561](https://github.com/samply/blaze/pull/561))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/22?closed=1).

## v0.14.0

### New Features

* Allow Disabling Referential Integrity ([#544](https://github.com/samply/blaze/pull/544))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/11?closed=1).

## v0.13.5

### Bugfixes

* Fix Insufficient Configured Threads for the Metrics Server ([#557](https://github.com/samply/blaze/pull/557))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/21?closed=1).

## v0.13.4

### Bugfixes

* Fix Health Handler ([#553](https://github.com/samply/blaze/pull/553))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/19?closed=1).

## v0.13.3

### Bugfixes

* Fix Failing Metrics Endpoint ([#547](https://github.com/samply/blaze/pull/547))

### Security

* Fix CVE-2021-37137 in Package io.netty:netty-codec ([#548](https://github.com/samply/blaze/pull/548))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/18?closed=1).

## v0.13.2

### Security

* Migrate from Aleph to Jetty ([#538](https://github.com/samply/blaze/pull/538))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/17?closed=1).

## v0.13.1

### Bugfixes

* Fix Encoding of Parameters at Operation POST Requests ([#513](https://github.com/samply/blaze/issues/513))

### Other

* Move to OpenJDK ([#518](https://github.com/samply/blaze/issues/518))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/16?closed=1).

## v0.13.0

### New Features

* Implement CQL ParameterDef and ParameterRef ([#506](https://github.com/samply/blaze/issues/506))

### Bugfixes

* Implement Normalization of Conditional Operators ([#504](https://github.com/samply/blaze/issues/504))

### Other

* Update Java to v17 ([#503](https://github.com/samply/blaze/issues/503))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/15?closed=1).

## v0.12.2

### Bugfixes

* Fix DB Sync After Failing Transaction ([#498](https://github.com/samply/blaze/issues/498))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/14?closed=1).

## v0.12.1

### Bugfixes

* Fix Failing OPTIONS Request ([#490](https://github.com/samply/blaze/issues/490))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/13?closed=1).

## v0.12.0

### New Features

* Support _profile Search Parameter ([#427](https://github.com/samply/blaze/issues/427))
* Support _lastUpdated Search Parameter ([#428](https://github.com/samply/blaze/issues/428))
* Add Measure Evaluation Duration to MeasureReport ([#437](https://github.com/samply/blaze/issues/437))
* Implement Read-Only Transactions ([#440](https://github.com/samply/blaze/issues/440))
* Implement Subject Parameter in $evaluate-measure ([#451](https://github.com/samply/blaze/issues/451))
* Ensure Linearizability on Single Resource Read and Write Operations ([#450](https://github.com/samply/blaze/issues/450))

### Performance Improvements

* Tune RocksDB Settings for Improving Imports ([#432](https://github.com/samply/blaze/issues/432))

### Bugfixes

* Ensure Next-Links in Search Results can be Resolved by GET ([#463](https://github.com/samply/blaze/issues/463))
* Fix Resizing of Buffers at Read ([#475](https://github.com/samply/blaze/issues/475))
* Fix Indexing of lastUpdated for Deleted Resources ([#469](https://github.com/samply/blaze/issues/469))

The full changelog can be found [here](https://github.com/samply/blaze/milestone/10?closed=1).

## v0.11.1

### Security

* Migrate to from AdoptOpenJDK Eclipse Temurin ([#462](https://github.com/samply/blaze/issues/462))

## v0.11.0

**!!! IMPORTANT !!!**

The database schema has changed! Please start with a fresh database docker volume/directory.

### New Features

* Implement Search Param _include ([#345](https://github.com/samply/blaze/issues/345))
* Implement Search Param _revinclude ([#342](https://github.com/samply/blaze/issues/342))
* Implement Conditional Create ([#359](https://github.com/samply/blaze/issues/359))
* Allow Multiple Includes with same Type ([#351](https://github.com/samply/blaze/issues/351))
* Fall Back to Literal Reference Resolution on $evaluate-measure ([#357](https://github.com/samply/blaze/issues/357))
* Use Implementation of ge/le for gt/lt in Date Search Params ([#410](https://github.com/samply/blaze/issues/410))
* Override the base URL when Forwarded Headers are Present ([#408](https://github.com/samply/blaze/issues/408))
* Implement Search Parameters of Type Number ([#391](https://github.com/samply/blaze/issues/391))

### Performance Improvements

* Improve Transaction Performance ([#373](https://github.com/samply/blaze/issues/373))
* Refactor Reference Extraction ([#368](https://github.com/samply/blaze/issues/368))
* Introduce Record for Attachment ([#364](https://github.com/samply/blaze/issues/364))
* Implement a Transaction Cache ([#340](https://github.com/samply/blaze/issues/340))
* Create Instance and Versioned URLs by Hand ([#339](https://github.com/samply/blaze/issues/339))
* Use LUID's instead of Random UUID's ([#338](https://github.com/samply/blaze/issues/338))
* Improve Performance of JSON Bundle Encoding ([#336](https://github.com/samply/blaze/issues/336))
* Bundle Entries of a Page Should be a Vector ([#318](https://github.com/samply/blaze/issues/318))
* Improve Performance of JSON Unforming ([#308](https://github.com/samply/blaze/issues/308))
* Improve Performance of Resource Handle Function ([#307](https://github.com/samply/blaze/issues/307))
* Improve Hashing Performance ([#297](https://github.com/samply/blaze/issues/297))
* Use Jsonista for Better JSON Encoding/Decoding Performance ([#34](https://github.com/samply/blaze/issues/34))

### Other Improvements

* Fix and Enhance OpenID Connect Auth ([#372](https://github.com/samply/blaze/issues/372))
* Rename CQL Context Unspecified into Unfiltered ([#317](https://github.com/samply/blaze/issues/317))
* Migrate to a Java 15 Runtime ([#315](https://github.com/samply/blaze/issues/315))

### Bugfixes

* Fix Total Counter on Recreating a Resource ([#341](https://github.com/samply/blaze/issues/341))
* Fix FHIR Date Search ([#327](https://github.com/samply/blaze/issues/327))
* Fix Inconsistent Paged Results on Disjunctive FHIR Searches ([#324](https://github.com/samply/blaze/issues/324))
* Fix JSON Generation of Instant Values ([#320](https://github.com/samply/blaze/issues/320))
* Make Lists of Values of OR Search Parameters Unique ([#293](https://github.com/samply/blaze/issues/293))
* Fix Issue Parsing of Large CQL Queries Never Finishes ([#214](https://github.com/samply/blaze/issues/214))
