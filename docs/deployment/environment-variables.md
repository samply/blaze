<script setup lang="ts">
  const release = import.meta.env.VITE_LATEST_RELEASE;
  const digest = import.meta.env.VITE_LATEST_DIGEST;
  const tag = release.substring(1);
</script>

# Configuration

## Frontend

### Environment Variables

The frontend doesn't start if `BACKEND_BASE_URL` is missing or empty, or, unless [`ENABLE_AUTH`](#enable-auth) is `false`, one of `AUTH_CLIENT_ID`, `AUTH_CLIENT_SECRET`, `AUTH_ISSUER` or `AUTH_SECRET` is missing or empty, and names the missing ones in its log.

#### `ORIGIN` <Badge type="warning" text="Since 0.26"/> <Badge type="danger" text="Removed 1.13.0"/>

No longer used. The base URL of the frontend as accessed by the browser is derived from the request instead, using the `Host` header, or the header named in [`HOST_HEADER`](#host-header), and the header named in [`PROTOCOL_HEADER`](#protocol-header), with `https` as default protocol. If `ORIGIN` is still set, a warning is logged at startup, and an error the first time the origin derived from a request differs from it.

#### `BACKEND_BASE_URL` <Badge type="warning" text="Since 0.26"/>

The `BASE_URL` of the backend as reachable by the frontend.

#### `MAX_BINARY_SIZE` <Badge type="warning" text="Since 1.15.0"/>

The maximum size in bytes of binary content, like the data of a `Binary` resource or of an attachment, that the frontend loads from the backend. The backend omits larger content, see [Maximum Binary Size](../api/prefer.md#maximum-binary-size). So the memory the frontend uses doesn't grow with the size of the content. The frontend shows the size of omitted content, and the content of a `Binary` resource stays available for download. The value has to be a non-negative integer up to `2^31-1`. Otherwise, the frontend doesn't start.

**Default:** `65536`

#### `ENABLE_AUTH` <Badge type="warning" text="Since 1.14.0"/>

Set this to `false` to deploy the frontend without login, for example as a demo server. Without login, the admin section is removed, because everybody could use it: the **Admin** navigation item and the user menu are hidden, and the admin pages answer with 404. The `AUTH_*` variables aren't needed then, and requests to the backend are sent without an access token, so the backend has to run without [`OPENID_PROVIDER_URL`](#openid-provider-url). The admin API of the backend should stay disabled by not setting [`ENABLE_ADMIN_API`](#enable-admin-api), because it is reachable without login as well.

**Default:** `true`

#### `AUTH_CLIENT_ID` <Badge type="warning" text="Since 0.26"/>

The client ID of the OAuth client used to communicate with the auth provider.

#### `AUTH_CLIENT_SECRET` <Badge type="warning" text="Since 0.26"/>

The client secret of the OAuth client used to communicate with the auth provider.

#### `AUTH_ISSUER` <Badge type="warning" text="Since 0.26"/>

The base URL of the auth provider. For Keycloak that is the realm base URL.

#### `AUTH_SECRET` <Badge type="warning" text="Since 0.26"/>

A secret random string that is used to encrypt the session cookie. This should be a minimum of 32 characters, random string. On UNIX systems you can use openssl rand -hex 32 to generate one.

#### `PROTOCOL_HEADER` <Badge type="warning" text="Since 0.26"/>

Set this to `x-forwarded-proto` if the frontend is deployed behind a reverse proxy. Without it, the frontend assumes it is accessed via `https`.

#### `HOST_HEADER` <Badge type="warning" text="Since 0.26"/>

Set this to `x-forwarded-host` if the frontend is deployed behind a reverse proxy which doesn't keep the `Host` header.

The forwarded host has to be the one the browser uses, including a non-standard port like in `https://blaze.example.com:8443`. With nginx, forward `$http_host`, which keeps the port, not `$host`, which drops it:

```nginx
proxy_set_header X-Forwarded-Host $http_host;
```

Otherwise, the origin of the frontend derived from the request differs from the one the browser uses, and sign-in fails with `Invalid origin`, as do form actions and the links in responses of the backend. The frontend logs an error the first time a request of the browser shows such a difference.

#### `NODE_EXTRA_CA_CERTS` <Badge type="warning" text="Since 0.26"/>

The name of a file with additional CA certificates needed to access especially the auth provider.

## Backend

Blaze backend is configured solely through environment variables. There is a default for every variable. So all variables are optional. 

Some of the environment variables depend on the storage variant chosen. The storage variant can be set through the `STORAGE` env var. The default is `standalone,` with `in-memory` and `distributed` as the other options. The following sections list the relevant environment variables by storage variant.

### Standalone

The three database directories must not exist on the first start of Blaze and will be created by Blaze itself. It's possible to put this three directories on different disks in order to improve performance.

#### `INDEX_DB_DIR` <Badge type="warning" text="Since 0.8"/>

The directory were the index database files are stored.                                                                                          |

**Default:** `/app/data/index`

#### `INDEX_DB_WAL_DIR` <Badge type="warning" text="Since 0.18"/>

The directory were the index database write ahead log (WAL) files are stored.

**Default:** Same dir as index database files.

#### `TRANSACTION_DB_DIR` <Badge type="warning" text="Since 0.8"/>

The directory were the transaction log files are stored. This directory must not exist on the first start of Blaze and will be created by Blaze.

**Default:** `/app/data/transaction`

#### `TRANSACTION_DB_WAL_DIR` <Badge type="warning" text="Since 0.18"/>

The directory were the transaction log write ahead log (WAL) files are stored.

**Default:** Same dir as transaction database files.

#### `RESOURCE_DB_DIR` <Badge type="warning" text="Since 0."/>

The directory were the resource files are stored. This directory must not exist on the first start of Blaze and will be created by.

**Default:** `/app/data/resource`

#### `RESOURCE_DB_WAL_DIR` <Badge type="warning" text="Since 0.18"/>

The directory were the resource write ahead log (WAL) files are stored.

**Default:** Same dir as resource database files.

#### `RESOURCE_DB_DIRECT_READS` <Badge type="warning" text="Since 1.13.0"/>

Enables [direct reads][10] in the resource database, so that reading resource contents bypasses the page cache of the operating system. The resource database has no block cache, so with this option, every read of a resource that isn't in the resource cache goes to the disk.

This option can help if the database is much larger than the available RAM, the database is stored on a fast SSD and many resources are accessed. Without direct reads, the contents of these resources fill the page cache and push out the blocks of the index database, so that the index has to be read from disk again. With direct reads, the page cache is left to the index database. The option doesn't help if the whole database fits into the page cache, and it makes reading the same resources repeatedly slower, because they are no longer cached by the operating system.

With this option, every resource read waits for the disk, so [`DB_RESOURCE_STORE_KV_THREADS`](#db-resource-store-kv-threads) determines how many reads are in flight at the same time. Set it high enough to keep the SSD busy, like 64 for a fast NVMe SSD. More threads than the SSD can serve in parallel don't increase the throughput.

Compactions of the resource database also read with direct I/O if this option is enabled. Because compaction reads no longer benefit from the readahead of the operating system, RocksDB reads ahead itself in chunks of `DB_COMPACTION_READAHEAD_SIZE` (RocksDB default 2 MiB). Don't set it to 0 together with this option.

**Default:** false

#### `DB_BLOCK_CACHE_SIZE` <Badge type="warning" text="Since 0.8"/>

The size of the [block cache][2] of the DB in MiB. This cache is outside of the JVM heap.

**Default:** 128

#### `DB_BLOCK_CACHE_TYPE` <Badge type="warning" text="Since 1.15.0"/>

The type of the [block cache][2] of the DB. The `lru` cache is split into shards, each protected by a lock, which every read of a block takes. If many threads read the same blocks, they wait for each other on that lock. This happens in CQL evaluations on systems with many cores. The `hyper-clock` cache reads blocks without taking a lock, so it scales with the number of threads. RocksDB generally recommends the `hyper-clock` cache over the `lru` cache. The default stays `lru`, so that existing installations keep their behaviour.

**Default:** `lru`

**Valid Values:** `lru`, `hyper-clock`

#### `DB_RESOURCE_CACHE_SIZE` <Badge type="warning" text="Since 0.8"/> <Badge type="danger" text="Deprecated 1.5.0"/>

The size of the resource cache of the DB in number of resources. (Deprecated) Replaced with `DB_RESOURCE_CACHE_SIZE_RATIO`.

**Default:** 100000

#### `DB_RESOURCE_CACHE_SIZE_RATIO` <Badge type="warning" text="Since 1.5.0"/>

The ratio of JVM heap size that is allocated to the resource cache. A value of 0 disables the resource cache and a value of 0.8 is the maximum. Together with [`DB_RESOURCE_HANDLE_CACHE_SIZE_RATIO`](#db-resource-handle-cache-size-ratio), the ratio is at most 0.8. If both exceed 0.8 together, both are lowered by the same amount and a warning is logged.

**Default:** 0.25

#### `DB_RESOURCE_HANDLE_CACHE_SIZE_RATIO` <Badge type="warning" text="Since 1.13.0"/>

The ratio of JVM heap size that is allocated to the resource handle cache. It speeds up FHIR searches, reads and CQL evaluation. A value of 0 disables the resource handle cache and a value of 0.8 is the maximum. Together with [`DB_RESOURCE_CACHE_SIZE_RATIO`](#db-resource-cache-size-ratio), the ratio is at most 0.8. If both exceed 0.8 together, both are lowered by the same amount and a warning is logged. See [Resource Handle Cache](../implementation/database.md#resource-handle-cache) for details.

**Default:** 0.1

#### `DB_SCALE_FACTOR` <Badge type="warning" text="Since 1.4"/>

Scales sizes of DB in-memory buffers and SST files. See also: [Production Configuration](../production-configuration.md#db-scale-factor).

**Default:** 1

**Valid Values:** 1, 2, 4, 8, 16

#### `DB_MAX_BACKGROUND_JOBS` <Badge type="warning" text="Since 0.8"/>

The maximum number of the [background jobs][3] used for DB compactions.

**Default:** 4

#### `DB_MAX_SUBCOMPACTIONS` <Badge type="warning" text="Since 1.11.0"/>

The maximum number of threads a single DB compaction is partitioned into by key range ([subcompactions][9]). Because RocksDB runs at most one L0 compaction per column family at a time, raising this is the way to speed up that compaction on systems with many cores. Try 4 or 8 if write stalls occur during import while CPU and disk utilization stay low.

**Default:** 1

#### `DB_RESOURCE_INDEXER_THREADS` <Badge type="warning" text="Since 0.8"/>

The number threads used for indexing resources. Try 8 or 16 depending on your hardware. See also: [Production Configuration](../production-configuration.md#resource-indexer-concurrency).

**Default:** 4

#### `DB_RESOURCE_INDEXER_BATCH_SIZE` <Badge type="warning" text="Since 0.8"/> <Badge type="danger" text="Deprecated 0.11"/>

The number of resources which are indexed in a batch. (Deprecated)

**Default:** 1

#### `DB_RESOURCE_STORE_KV_THREADS` <Badge type="warning" text="Since 0.17"/>

The number of threads used for reading and writing resources. It should be set to the maximum expected transaction concurrency. See also: [Production Configuration](../production-configuration.md#resource-store-write-concurrency).

More threads than the disk can serve in parallel don't increase the throughput.

**Default:** 4

### In-memory

#### `DB_RESOURCE_INDEXER_THREADS` <Badge type="warning" text="Since 0.8"/>

The number threads used for indexing resources. Try 8 or 16 depending on your hardware. See also: [Production Configuration](../production-configuration.md#resource-indexer-concurrency).

**Default:** 4

#### `DB_RESOURCE_INDEXER_BATCH_SIZE` <Badge type="warning" text="Since 0.8"/> <Badge type="danger" text="Deprecated 0.11"/>

The number of resources which are indexed in a batch. (Deprecated)

**Default:** 1

### Distributed

The distributed storage variant only uses the index database locally. 

#### `INDEX_DB_DIR` <Badge type="warning" text="Since 0.8"/>

The directory were the index database files are stored.

**Default:** `/app/data/index`

#### `INDEX_DB_WAL_DIR` <Badge type="warning" text="Since 0.18"/>

The directory were the index database write ahead log (WAL) files are stored.

**Default:** Same dir as index database files.

#### `DB_BLOCK_CACHE_SIZE` <Badge type="warning" text="Since 0.8"/>

The size of the [block cache][2] of the DB in MiB. This cache is outside of the JVM heap.

**Default:** 128

#### `DB_BLOCK_CACHE_TYPE` <Badge type="warning" text="Since 1.15.0"/>

The type of the [block cache][2] of the DB. The `lru` cache is split into shards, each protected by a lock, which every read of a block takes. If many threads read the same blocks, they wait for each other on that lock. This happens in CQL evaluations on systems with many cores. The `hyper-clock` cache reads blocks without taking a lock, so it scales with the number of threads. RocksDB generally recommends the `hyper-clock` cache over the `lru` cache. The default stays `lru`, so that existing installations keep their behaviour.

**Default:** `lru`

**Valid Values:** `lru`, `hyper-clock`

#### `DB_RESOURCE_CACHE_SIZE` <Badge type="warning" text="Since 0.8"/> <Badge type="danger" text="Deprecated 1.5.0"/>

The size of the resource cache of the DB in number of resources. (Deprecated) Replaced with `DB_RESOURCE_CACHE_SIZE_RATIO`.

**Default:** 100000

#### `DB_RESOURCE_CACHE_SIZE_RATIO` <Badge type="warning" text="Since 1.5.0"/>

The ratio of JVM heap size that is allocated to the resource cache. A value of 0 disables the resource cache and a value of 0.8 is the maximum. Together with [`DB_RESOURCE_HANDLE_CACHE_SIZE_RATIO`](#db-resource-handle-cache-size-ratio), the ratio is at most 0.8. If both exceed 0.8 together, both are lowered by the same amount and a warning is logged.

**Default:** 0.25

#### `DB_RESOURCE_HANDLE_CACHE_SIZE_RATIO` <Badge type="warning" text="Since 1.13.0"/>

The ratio of JVM heap size that is allocated to the resource handle cache. It speeds up FHIR searches, reads and CQL evaluation. A value of 0 disables the resource handle cache and a value of 0.8 is the maximum. Together with [`DB_RESOURCE_CACHE_SIZE_RATIO`](#db-resource-cache-size-ratio), the ratio is at most 0.8. If both exceed 0.8 together, both are lowered by the same amount and a warning is logged. See [Resource Handle Cache](../implementation/database.md#resource-handle-cache) for details.

**Default:** 0.1

#### `DB_MAX_BACKGROUND_JOBS` <Badge type="warning" text="Since 0.8"/>

The maximum number of the [background jobs][3] used for DB compactions.

**Default:** 4

#### `DB_MAX_SUBCOMPACTIONS` <Badge type="warning" text="Since 1.11.0"/>

The maximum number of threads a single DB compaction is partitioned into by key range ([subcompactions][9]). Because RocksDB runs at most one L0 compaction per column family at a time, raising this is the way to speed up that compaction on systems with many cores. Try 4 or 8 if write stalls occur during import while CPU and disk utilization stay low.

**Default:** 1

#### `DB_RESOURCE_INDEXER_THREADS` <Badge type="warning" text="Since 0.8"/>

The number threads used for indexing resources. Try 8 or 16 depending on your hardware. See also: [Production Configuration](../production-configuration.md#resource-indexer-concurrency).

**Default:** 4

#### `DB_RESOURCE_INDEXER_BATCH_SIZE` <Badge type="warning" text="Since 0.8"/> <Badge type="danger" text="Deprecated 0.11"/>

The number of resources which are indexed in a batch. (Deprecated)

**Default:** 1

#### `DB_RESOURCE_STORE_KV_THREADS` <Badge type="warning" text="Since 0.17"/>

The number of threads used for reading and writing resources. It should be set to the maximum expected transaction concurrency. See also: [Production Configuration](../production-configuration.md#resource-store-write-concurrency).

More threads than the disk can serve in parallel don't increase the throughput.

**Default:** 4

#### `DB_KAFKA_BOOTSTRAP_SERVERS` <Badge type="warning" text="Since 0.8"/>

A comma separated list of bootstrap servers for the Kafka transaction log.

**Default:** localhost:9092

#### `DB_KAFKA_MAX_REQUEST_SIZE` <Badge type="warning" text="Since 0.8"/>

The maximum size of a encoded transaction able to send to the Kafka transaction log in bytes.

**Default:** 1048576

#### `DB_KAFKA_COMPRESSION_TYPE` <Badge type="warning" text="Since 0.11"/>

The compression type for transaction data generated by the producer. Valid values are `none`, `gzip`, `snappy`, `lz4`, or `zstd`.

**Default:** snappy

#### `DB_KAFKA_SECURITY_PROTOCOL` <Badge type="warning" text="Since 0.11"/>

Protocol used to communicate with brokers. Valid values are: PLAINTEXT and SSL.

**Default:** PLAINTEXT

#### `DB_KAFKA_SSL_TRUSTSTORE_LOCATION` <Badge type="warning" text="Since 0.11"/>

The location of the trust store file.

#### `DB_KAFKA_SSL_TRUSTSTORE_PASSWORD` <Badge type="warning" text="Since 0.11"/>

The password for the trust store file. If a password is not set, trust store file configured will still be used, but integrity checking is disabled.

#### `DB_KAFKA_SSL_KEYSTORE_LOCATION` <Badge type="warning" text="Since 0.11"/>

The location of the key store file. This is optional for client and can be used for two-way authentication for client.

#### `DB_KAFKA_SSL_KEYSTORE_PASSWORD` <Badge type="warning" text="Since 0.11"/>

The store password for the key store file. This is optional for client and only needed if DB_KAFKA_SSL_KEYSTORE_LOCATION is configured.

#### `DB_KAFKA_SSL_KEY_PASSWORD` <Badge type="warning" text="Since 0.11"/>

The password of the private key in the key store file. This is required for clients only if two-way authentication is configured.

#### `DB_CASSANDRA_CONTACT_POINTS` <Badge type="warning" text="Since 0.8"/>

A comma separated list of contact points for the Cassandra resource store.

**Default:** localhost:9042

#### `DB_CASSANDRA_USERNAME` <Badge type="warning" text="Since 0.11"/>

The username for the Cassandra authentication.

**Default:** cassandra

#### `DB_CASSANDRA_PASSWORD` <Badge type="warning" text="Since 0.11"/>

The password for the Cassandra authentication.

**Default:** cassandra

#### `DB_CASSANDRA_KEY_SPACE` <Badge type="warning" text="Since 0.8"/>

The Cassandra key space were the `resources` table is located.

**Default:** blaze

#### `DB_CASSANDRA_PUT_CONSISTENCY_LEVEL` <Badge type="warning" text="Since 0.8"/>

Cassandra consistency level for resource put (insert) operations. Has to be set to `ONE` on a non-replicated keyspace.

**Default:** TWO

#### `DB_CASSANDRA_REQUEST_TIMEOUT` <Badge type="warning" text="Since 0.11"/>

Timeout in milliseconds for all requests to the Cassandra cluster.

**Default:** 2000

More information about distributed deployment are available [here](distributed-backend.md). 

### Common Environment Variables

#### `PROXY_HOST` <Badge type="warning" text="Since 0.6"/>

REMOVED: use -Dhttp.proxyHost

#### `PROXY_PORT` <Badge type="warning" text="Since 0.6"/>

REMOVED: use -Dhttp.proxyPort

#### `PROXY_USER` <Badge type="warning" text="Since 0.6.1"/>

REMOVED: try [SOCKS Options][1]

#### `PROXY_PASSWORD` <Badge type="warning" text="Since 0.6.1"/>

REMOVED: try [SOCKS Options][1]

#### `CONNECTION_TIMEOUT` <Badge type="warning" text="Since 0.6.3"/>

connection timeout for outbound HTTP requests

#### `REQUEST_TIMEOUT` <Badge type="warning" text="Since 0.6.3"/>

REMOVED

#### `TERM_SERVICE_URI` <Badge type="warning" text="Since 0.6"/> <Badge type="danger" text="Deprecated 0.11"/>

Base URI of the terminology service

**Default:** [http://tx.fhir.org/r4][6]

#### `BASE_URL`

The URL under which Blaze is accessible by clients. The [FHIR API](../api.md) will be accessible under `BASE_URL/CONTEXT_PATH`. Possible `X-Forwarded-Host`, `X-Forwarded-Proto` and `Forwarded` request headers will override this URL.

**Default:** `http://localhost:8080`

#### `CONTEXT_PATH` <Badge type="warning" text="Since 0.11"/>

Context path under which the FHIR RESTful API will be accessible.

**Default:** `/fhir`

#### `SERVER_PORT`

The port of the main HTTP server

**Default:** 8080

#### `METRICS_SERVER_PORT` <Badge type="warning" text="Since 0.6"/>

The port of the Prometheus metrics server

**Default:** 8081

#### `LOG_LEVEL` <Badge type="warning" text="Since 0.6"/>

one of trace, debug, info, warn or error

**Default:** info

#### `JVM_METRICS_LOGGER_INTERVAL` <Badge type="warning" text="Since 1.7"/>

The interval at which JVM heap, non-heap, and GC metrics are logged at DEBUG level when heap usage is below the warn threshold. Must be an ISO-8601 duration string.

**Default:** PT5M

#### `JVM_METRICS_LOGGER_WARN_FACTOR` <Badge type="warning" text="Since 1.7"/>

How many times more frequently metrics are logged at WARN level compared to the default interval when heap usage is at or above the warn threshold. Must be a positive integer.

**Default:** 5

#### `JVM_METRICS_LOGGER_WARN_THRESHOLD` <Badge type="warning" text="Since 1.7"/>

The heap usage percentage (1–99) at or above which metrics are logged at WARN level and at the shorter warn interval.

**Default:** 80

#### `JAVA_TOOL_OPTIONS`

| Name                      | Default | Since | Description                                                  |
|:--------------------------|:--------|:------|:-------------------------------------------------------------|
| -&NoBreak;Xmx4g           | -       |       | The maximum amount of heap memory.                           |
| -&NoBreak;Dhttp.proxyHost | -       | v0.11 | The hostname of the proxy server for outbound HTTP requests. |
| -&NoBreak;Dhttp.proxyPort | 80      | v0.11 | The port of the proxy server.                                |

Please note that `http.proxyHost` has to be a plain hostname like `proxy.example.com`, not a URL. Example usage with Docker:

```sh
docker run -e JAVA_TOOL_OPTIONS="-Dhttp.proxyHost=proxy.example.com -Dhttp.proxyPort=8080" samply/blaze
```

#### `USE_SYSTEM_CA_CERTS`

This feature is inherited from the [eclipse-temurin][7] base image. When set to `true`, the backend will process CA certificates placed in the `/certificates` directory inside the container. Certificates should be in PEM format with a `.crt` file extension. They will be added to both the JVM truststore and the system CA store, and used for all HTTP clients.

Example usage with Docker:

```sh
docker run -v $(pwd)/certs:/certificates/ -e USE_SYSTEM_CA_CERTS=true samply/blaze
```

Alternatively, you can use the `OPENID_CLIENT_TRUST_STORE` or `EXTERN_TERMINOLOGY_SERVICE_CLIENT_TRUST_STORE` environment variables to specify custom trust stores for specific services.

#### `FHIR_OPERATION_EVALUATE_MEASURE_THREADS` <Badge type="warning" text="Since 0.8"/>

The number threads used for [$evaluate-measure](../api/operation/measure-evaluate-measure.md) executions. The default is the number of available processors (CPUs). For measures that do not load lots of resources from disk the default is the right choice. However, if some of the measures load lots of resources directly from disk, it can be beneficial to set the number of threads to 2x or 4x the number of available processors. Be sure to increase `DB_RESOURCE_STORE_KV_THREADS` accordingly to be able to use the increased I/O capabilities.

**Default:** number of CPU cores

#### `FHIR_OPERATION_EVALUATE_MEASURE_TIMEOUT` <Badge type="warning" text="Since 0.19"/>

Timeout in milliseconds for synchronous [$evaluate-measure](../api/operation/measure-evaluate-measure.md) executions. It's recommended to set this as short as possible in order to prevent bad designed CQL queries to impede other CQL queries and the overall performance of the server. 

**Default:** 3600000 (1h)

#### `FHIR_OPERATION_EVALUATE_MEASURE_REPORT_PERSISTENCE` <Badge type="warning" text="Since 1.10.0"/>

Controls whether a `POST` [$evaluate-measure](../api/operation/measure-evaluate-measure.md) request persists the generated [MeasureReport](https://hl7.org/fhir/R4/measurereport.html). With the default value `true`, the report is stored and the operation returns `201 Created` with a `Location` header (the historic behaviour). Set it to `false` to return the report inline with `200 OK` without persisting it. This is useful because the `parameters` input is only available via `POST`, so clients that only want to pass parameters no longer have their reports persisted as a side effect. For `reportType=subject-list` the referenced `List` resources are still persisted even when this option is `false`, because the report references them. Because Blaze has no authorization, every persisted `MeasureReport` is readable by every authenticated client; disabling persistence avoids storing reports a client never asked to store.

**Default:** `true`

#### `OPENID_PROVIDER_URL` <Badge type="warning" text="Since 0.11"/>

[OpenID Connect][4] provider URL to enable [authentication][5]

#### `OPENID_CLIENT_TRUST_STORE` <Badge type="warning" text="Since 0.26"/>

A PKCS #12 trust store containing CA certificates needed for the [OpenID Connect][4] provider. The PKCS #12 trust store has to be generated by the Java keytool. OpenSSL will not work.

```sh
keytool -importcert -storetype PKCS12 -keystore "trust-store.p12" \
  -storepass "..." -alias ca -file "cert.pem" -noprompt
```

#### `OPENID_CLIENT_TRUST_STORE_PASS` <Badge type="warning" text="Since 0.26"/>

The password for the PKCS #12 trust store.

#### `OPENID_PROVIDER_ISSUER` <Badge type="warning" text="Since 1.7.0"/>

Expected issuer (`iss`) claim for JWT validation. Tokens with a non-matching `iss` claim are rejected. Usually that is the issuer published in the OpenID configuration of `OPENID_PROVIDER_URL`. It is also the realm of the `WWW-Authenticate` header of 401 responses, so it must not contain a `"`, a `\` or a control character.

Mandatory if `OPENID_PROVIDER_URL` is set, unless [`OPENID_LEGACY_MODE`](#openid-legacy-mode) is enabled <Badge type="warning" text="Since 1.15.0"/>. In legacy mode, issuer validation is skipped and a warning is logged at startup if it isn't set.

#### `OPENID_AUDIENCE` <Badge type="warning" text="Since 1.7.0"/>

Expected audience (`aud`) claim for JWT validation. Tokens whose `aud` claim does not contain this value are rejected. If you deploy Blaze with frontend, that should be identical to the `AUTH_CLIENT_ID`.

Mandatory if `OPENID_PROVIDER_URL` is set, unless [`OPENID_LEGACY_MODE`](#openid-legacy-mode) is enabled <Badge type="warning" text="Since 1.15.0"/>. In legacy mode, audience validation is skipped and a warning is logged at startup if it isn't set.

#### `OPENID_LEGACY_MODE` <Badge type="warning" text="Since 1.15.0"/>

Enables the legacy validation of access tokens, which keeps the rules of Blaze versions before 1.15.0: `OPENID_PROVIDER_ISSUER` and `OPENID_AUDIENCE` are optional, the `alg` and `crit` headers aren't checked, tokens without `exp` are accepted, and `exp` and `nbf` are checked without leeway. The legacy mode is deprecated and planned for removal in the next major version. See [Authentication](../authentication.md#modes) for details.

**Default:** `false`

#### `ENFORCE_REFERENTIAL_INTEGRITY` <Badge type="warning" text="Since 0.14"/>

Enforce referential integrity on resource create, update and delete. It's enabled by default but can be disabled on proxy/middleware/secondary systems were a primary system ensures referential integrity.

**Default:** true

#### `DB_SYNC_TIMEOUT` <Badge type="warning" text="Since 0.15"/>

Timeout in milliseconds for all reading FHIR interactions acquiring the newest database state. All reading FHIR interactions have to acquire the last database state known at the time the request arrived in order to ensure [consistency](../consistency.md). That database state might not be ready immediately because indexing might be still undergoing. In such a situation, the request has to wait for the database state becoming available. If the database state won't be available before the timeout expires, a 503 Service Unavailable response will be returned. Please increase this timeout if you experience such 503 responses, and you are not able to improve indexing performance or lower transaction load.

**Default:** 10000

#### `DB_MAX_IN_FLIGHT_TRANSACTIONS` <Badge type="warning" text="Since 1.11.0"/>

The maximum number of transactions that were submitted but are not yet indexed. Submitting a transaction while that maximum is reached will return a 503 Service Unavailable response instead, asking the client to try again later. Because such a transaction is rejected before any of its data is written, lowering this value bounds the memory the not yet indexed transactions occupy. Please increase it if you experience such 503 responses under a write load your system can otherwise sustain.

**Default:** 1024

#### `DB_SEARCH_PARAM_BUNDLE` <Badge type="warning" text="Since 0.21"/>

Name of a custom search parameter bundle file. Per default, Blaze supports FHIR Search on all FHIR R4 search parameters. However Blaze can be configured to support custom search parameters by specifying the file name of a search parameter bundle in the environment variable `DB_SEARCH_PARAM_BUNDLE`. If such a bundle file name is specified, Blaze will index newly written resources using the search parameters defined in that file. Existing resources can be re-indexed. More information on re-indexing can be found in the [Frontend Docs](../frontend.md).

Every search parameter of the bundle needs a URL, a code and an expression. A value that is blank or isn't a string counts as none. It must not have the URL of another search parameter, nor the same code as another search parameter on one of its base types, neither in the bundle nor among the built-in search parameters. The built-in search parameters are the FHIR R4 ones and the ones Blaze uses for its jobs. The same-code rule includes search parameters with the base `Resource`, which apply to all types. The code of a search parameter of the bundle must also not start with an underscore, because such codes are reserved for built-in search parameters. Otherwise, Blaze doesn't start and names the search parameters, or the zero-based position in the bundle of a search parameter without URL, code or expression. <Badge type="warning" text="Since 1.15.0"/>

##### Example Config

```yaml-vue
services:
  blaze:
    image: "samply/blaze:{{ tag }}@{{ digest }}"
    environment:
      DB_SEARCH_PARAM_BUNDLE: "/app/custom-search-parameters.json"
    ports:
    - "8080:8080"
    volumes:
    - "custom-search-parameters.json:/app/custom-search-parameters.json:ro"
    - "blaze-data:/app/data"
volumes:
  blaze-data:
```

#### `ENABLE_ADMIN_API` <Badge type="warning" text="Since 0.26"/>

Set to `true` if the optional Admin API should be enabled. Needed by the frontend.

**Default:** `false`

#### `CQL_EXPR_CACHE_SIZE` <Badge type="warning" text="Since 0.28"/>

Size of the CQL expression cache in MiB. This cache is part of the JVM heap. Will be disabled if not given.

#### `CQL_EXPR_CACHE_REFRESH` <Badge type="warning" text="Since 0.28"/>

The duration after which a Bloom filter of the CQL expression cache will be refreshed.

**Default:** PT24H

#### `CQL_EXPR_CACHE_THREADS` <Badge type="warning" text="Since 0.28"/>

The maximum number of parallel Bloom filter calculations for the CQL expression cache.

**Default:** 4

#### `ALLOW_MULTIPLE_DELETE` <Badge type="warning" text="Since 0.30"/>

Allow deleting multiple resources using [Conditional Delete](../api/interaction/delete-type.md).

**Default:** false

#### `ENABLE_INTERACTION_DELETE_HISTORY` <Badge type="warning" text="Since 0.30.1"/>

Enable the [Delete History](../api/interaction/delete-history.md) interaction.

**Default:** `false`

#### `ENABLE_INTERACTION_DELETE_HISTORY_VERSION` <Badge type="warning" text="Since 1.14.0"/>

Enable the [Delete History Version](../api/interaction/delete-history-version.md) interaction.

**Default:** `false`

#### `ENABLE_OPERATION_GRAPH` <Badge type="warning" text="Since 1.14.0"/>

Enable the [Operation \$graph](../api/operation/graph.md).

**Default:** `false`

#### `ENABLE_OPERATION_PATIENT_PURGE` <Badge type="warning" text="Since 0.30.1"/>

Enable the [Operation \$purge on Patient](../api/operation/patient-purge.md).

**Default:** `false`

#### `PAGE_STORE_EXPIRE` <Badge type="warning" text="Since 1.0.2"/>

The duration after page store entries expire without being accessed. The metric `blaze_page_store_estimated_size` shows the number of entries in the page store, separately for the label `type` values `token` and `clause`. Each paging link references one token, which in turn references the clauses of its query. Clauses hold the actual query params, like long lists of patient references, and are shared between tokens.

In the `standalone` and `in-memory` storage variants, the page store is kept in memory only. The default matches the maximum lifetime of a [paging link](../api.md#expire), so the query params of every paging link that is still usable are found in the page store. With a lower value, paging links of searches issued via POST can stop working before they expire. Lower that value only if the page store gets too large. Before version 1.12.0, the default was PT1H.

In the `distributed` storage variant, the page store is a cache in front of Cassandra, where entries don't expire. Entries that expired from the cache are reloaded from Cassandra, so the value doesn't affect how long paging links work. It only trades memory for fewer Cassandra reads.

**Default:** PT5H (`standalone` and `in-memory`), PT1H (`distributed`)

#### `ENABLE_TERMINOLOGY_SERVICE` <Badge type="warning" text="Since 0.31"/>

Enable the [Terminology Service](../terminology-service.md). This enables terminology operations in [CQL Queries](../cql-queries.md), but it's recommended to separate the terminology server from a data server were CQL queries are run. Please use the env var `EXTERN_TERMINOLOGY_SERVICE_URL` to connect to an external terminology service for data servers. 

Enabling the terminology service is exclusive to using an external terminology service via `EXTERN_TERMINOLOGY_SERVICE_URL`. Please use either the internal or the external terminology service.

**Default:** `false`

#### `TERMINOLOGY_SERVICE_GRAPH_CACHE_SIZE` <Badge type="warning" text="Since 0.32"/>

Number of concepts the graph cache should hold.

**Default:** 100000

#### `ENABLE_TERMINOLOGY_LOINC` <Badge type="warning" text="Since 0.32"/>

Enable LOINC for the Terminology Service by using the value `true`. LOINC doesn't need release files.

**Default:** `false`

#### `ENABLE_TERMINOLOGY_SNOMED_CT` <Badge type="warning" text="Since 0.31"/>

Enable SNOMED CT for the Terminology Service by using the value `true`.

**Default:** `false`

#### `SNOMED_CT_RELEASE_PATH` <Badge type="warning" text="Since 0.31"/>

Path of an official SNOMED CT release.

#### `EXTERN_TERMINOLOGY_SERVICE_URL` <Badge type="warning" text="Since 1.3.0"/>

Terminology service URL to make terminology operations available in [CQL Queries](../cql-queries.md).

Using an external terminology service is exclusive to using the internal terminology service via `ENABLE_TERMINOLOGY_SERVICE`. Please use either the internal or the external terminology service.

#### `EXTERN_TERMINOLOGY_SERVICE_CLIENT_TRUST_STORE` <Badge type="warning" text="Since 1.3.0"/>

A PKCS #12 trust store containing CA certificates needed for the external terminology service. The PKCS #12 trust store has to be generated by the Java keytool. OpenSSL will not work.

```sh
keytool -importcert -storetype PKCS12 -keystore "trust-store.p12" \
  -storepass "..." -alias ca -file "cert.pem" -noprompt
```

#### `EXTERN_TERMINOLOGY_SERVICE_CLIENT_TRUST_STORE_PASS` <Badge type="warning" text="Since 1.3.0"/>

The password for the PKCS #12 trust store.

#### `EXTERN_TERMINOLOGY_SERVICE_OPENID_PROVIDER_URL` <Badge type="warning" text="Since 1.7.0"/>

[OpenID Connect][4] provider URL to enable authentication against the external terminology service using the OAuth2 Client Credentials flow. Setting this variable activates the feature.

#### `EXTERN_TERMINOLOGY_SERVICE_OPENID_CLIENT_ID` <Badge type="warning" text="Since 1.7.0"/>

OAuth2 client ID used for the Client Credentials flow against the external terminology service.

#### `EXTERN_TERMINOLOGY_SERVICE_OPENID_CLIENT_SECRET` <Badge type="warning" text="Since 1.7.0"/>

OAuth2 client secret used for the Client Credentials flow against the external terminology service.

#### `EXTERN_TERMINOLOGY_SERVICE_OPENID_CLIENT_TRUST_STORE` <Badge type="warning" text="Since 1.7.0"/>

A PKCS #12 trust store containing CA certificates needed for the [OpenID Connect][4] provider of the external terminology service. The PKCS #12 trust store has to be generated by the Java keytool. OpenSSL will not work.

```sh
keytool -importcert -storetype PKCS12 -keystore "trust-store.p12" \
  -storepass "..." -alias ca -file "cert.pem" -noprompt
```

#### `EXTERN_TERMINOLOGY_SERVICE_OPENID_CLIENT_TRUST_STORE_PASS` <Badge type="warning" text="Since 1.7.0"/>

The password for the PKCS #12 trust store.

#### `EXTERN_VALIDATOR_URL` <Badge type="warning" text="Since 1.11.0"/>

Base URL of an external FHIR validator like the [MII FHIR Validator][8]. Setting this variable enables external profile validation: every incoming resource of a create, update or transaction/batch interaction is forwarded to `<EXTERN_VALIDATOR_URL>/validateResource` for schema and profile validation before persistence.

#### `VALIDATOR_FAILURE_MODE` <Badge type="warning" text="Since 1.11.0"/>

Controls what happens when a resource fails external validation. One of:

* `tag-only` — store the invalid resource, but add a tag with system [`https://blaze-server.org/fhir/CodeSystem/ValidationStatus`](/fhir/en/CodeSystem-ValidationStatus.html){target="_self"} and code `invalid` to its meta.
* `tag-outcome` — like `tag-only`, but additionally store the validator's OperationOutcome as a contained resource referenced from a meta extension.
* `reject` — reject the resource with `400 Bad Request` and an OperationOutcome describing the validation issues.

If the external validator is unreachable, the write is always rejected with `503 Service Unavailable` (fail closed).

**Default:** `tag-outcome`

#### `EXTERN_VALIDATOR_MAX_CONCURRENCY` <Badge type="warning" text="Since 1.11.0"/>

The maximum number of validation requests sent to the external validator concurrently. Requests beyond this limit are queued until a slot becomes available. Lower this value to protect a validator that can't handle many parallel requests; raise it to increase throughput.

**Default:** `4`

#### `EXTERN_VALIDATOR_CLIENT_TRUST_STORE` <Badge type="warning" text="Since 1.11.0"/>

A PKCS #12 trust store containing CA certificates needed for the external validator. The PKCS #12 trust store has to be generated by the Java keytool. OpenSSL will not work.

```sh
keytool -importcert -storetype PKCS12 -keystore "trust-store.p12" \
  -storepass "..." -alias ca -file "cert.pem" -noprompt
```

#### `EXTERN_VALIDATOR_CLIENT_TRUST_STORE_PASS` <Badge type="warning" text="Since 1.11.0"/>

The password for the PKCS #12 trust store.

[1]: <https://docs.oracle.com/en/java/javase/11/docs/api/java.base/java/net/doc-files/net-properties.html#Proxies>
[2]: <https://github.com/facebook/rocksdb/wiki/Setup-Options-and-Basic-Tuning#block-cache-size>
[3]: <https://github.com/facebook/rocksdb/wiki/Thread-Pool>
[4]: <https://openid.net/connect/>
[5]: <../authentication.md>
[6]: <http://tx.fhir.org/r4>
[7]: https://hub.docker.com/_/eclipse-temurin#can-i-add-my-internal-ca-certificates-to-the-truststore
[8]: <https://github.com/medizininformatik-initiative/mii-fhir-validator>
[9]: <https://github.com/facebook/rocksdb/wiki/Subcompaction>
[10]: <https://github.com/facebook/rocksdb/wiki/Direct-IO>
