# M1 architecture

The Spring Boot CLI wires the JDK-only engine to local storage adapters. The engine accepts a chunk store and a manifest store through interfaces. Ingest reads one fixed-size chunk at a time, updates a rolling whole-file SHA-256 digest, and publishes the manifest after all chunk writes succeed. Payload memory scales with chunk size and concurrent writers. Manifest memory scales with the number of chunk references.

```text
store/
  chunks/ab/cd/<64 lowercase hex characters>
  manifests/<UUID>.nxm
```

Chunks are immutable through the API. An existing chunk is verified using the size and digest from one opened file. Paths are derived from a strict SHA-256 identifier or a Java UUID. Reads request no-follow behavior on the final component. Store and output directories and their ancestors must be controlled by the caller. M1 does not provide containment against a local actor who can replace ancestor directories, create aliases, or edit store data directly. Keep output outside the store.

Chunk sizes range from 1 byte through 16 MiB, with a 4 MiB default. Each manifest is capped at 65,536 references. The default chunk size supports up to 256 GiB per file, and smaller chunk sizes reduce that limit. Ingest rejects an excess reference before publishing that chunk. The reference and chunk limits keep size arithmetic within a signed 64-bit integer.

## Manifest version 1

Each manifest is written using Java DataOutputStream. Integers use big-endian encoding. A UTF field begins with a two-byte unsigned byte count followed by Java modified UTF-8. Filenames are metadata and have the format's 65,535-byte encoded limit.

| Field | Encoding |
|---|---|
| Magic and version | Four ASCII bytes, NXM1 |
| Manifest ID | Two 64-bit UUID halves, most significant first |
| Original filename | UTF field |
| Original file size | 64-bit byte count |
| Creation timestamp | 64-bit Unix epoch second and 32-bit nanosecond adjustment |
| Whole-file SHA-256 | UTF field containing 64 lowercase hex characters |
| Reference count | 32-bit count |
| Ordered references | Repeated UTF hash field followed by a 32-bit positive chunk size |

An empty file has zero references and the SHA-256 of an empty stream. Array order and repeated hashes are preserved. Before allocating reference storage, the loader checks the count and plausible logical size, then matches the exact remaining encoded byte length against the count using the opened file handle. It verifies the embedded UUID, validates filename bounds and encoding, requires fixed-length lowercase hashes, checks chunk sizes and their sum, and checks for trailing data again after reading. The UUID identifies an ingest event. Re-ingesting the same file can create another manifest while reusing chunk objects.

## Failure behavior

Reconstruction streams each chunk into a same-directory staging file while verifying its length and hash. It verifies the whole-file size and hash before forcing and publishing the staged file with a hard link. The final name must be absent. Concurrent restores to one name can publish at most one result. An existing file, integrity failure, or interruption detected before publication leaves the destination intact. Cancellation that races with the publication operation can arrive after a valid result is visible.

Ordinary failures remove staging files. Process termination or cleanup failure can leave temporary files. A cleanup error after successful publication can make the call report an error even though the complete destination is visible. Failed ingests can leave published chunks with no manifest. M1 has no garbage collection. Directory entries are not explicitly synced, so atomic visibility and restart recovery after normal shutdown do not guarantee power-loss durability. Sources should remain stable during ingest. SHA-256 checks detect corruption against recorded hashes. A writer with access to the entire store can alter both the data and its metadata.

See the [publication ADR](adr/0001-atomic-local-publication.md) for filesystem assumptions.

## M2 local version history

M2 keeps M1 chunks and manifests unchanged and adds three directories.

| Path | Purpose |
|---|---|
| `versions/<uuid>.nxv` | Immutable version record |
| `refs/ref-<object>` | Current version UUID for a named object |
| `ref-locks/lock-<object>` | Persistent file used for cross-process locking |

Object names are lowercase ASCII, begin with a letter or digit, and contain at most 64 characters. Subsequent positions may include underscores and hyphens. CLI version IDs are canonical lowercase UUIDs. A version can extend only the current head supplied as its expected parent. History validates object ownership, missing records, and cycles. The parent chain defines order even if wall-clock timestamps move backwards.

Version records use the four ASCII bytes NXV1, followed by the version UUID, object name, manifest UUID, optional parent UUID, timestamp, and optional commit message. Named references contain the four ASCII bytes NXR1 and one UUID. Numbers are big-endian. A UUID has two 64-bit halves, most significant first. Strings use an unsigned 16-bit byte length and Java modified UTF-8. Each optional field begins with a one-byte marker of 0 or 1. Timestamps are signed 64-bit Unix epoch seconds followed by a 32-bit nanosecond adjustment. The message is limited to 4,096 UTF-16 units. Both formats reject trailing bytes.

History reads from one observed head. Historical operations currently traverse the chain in memory. The version diff aligns chunk references by index. Shared positions are reused or changed, and unmatched tails are added or removed. The additional content-reuse count includes newer references whose chunk occurs anywhere in the older manifest, including repeated references.

See the [reference publication ADR](adr/0002-local-version-references.md) for locking, interruption, orphan records, and durability.

## M3 server mode

The default CLI and explicit local mode use the M1 and M2 metadata adapters. Explicit server mode boots Spring MVC, Security, Flyway, and Spring Data JPA. PostgreSQL holds accounts, objects, versions, manifests, deduplicated chunk metadata, and ordered manifest positions. JPA repositories handle account and object reads. The server metadata repository executes the conditional update and ordered SQL writes in one transaction while reusing the same manifest model and filesystem chunk adapter as local mode.

Ownership is scoped by the authenticated account UUID. ADMIN can read and update any object. Physical chunk addresses are private to the storage layer. Roles and expiration are validated when authenticating each signed access token. A storage authority marker associates the filesystem root with the selected database identity or local mode.

See the [transaction and recovery ADR](adr/0003-postgresql-authority-and-payload-publication.md) and the [REST API guide](api.md).

## M4 operational controls

Object metadata and history consult a generation-scoped local and Redis cache after PostgreSQL authorizes access. Version metadata is immutable and keyed by verified owner, object, and version. Every write uses the same PostgreSQL conditional update from M3. Redis also holds short-lived rate buckets. Authentication fails closed during Redis outages, while authenticated object requests use an aggregate and per-account local fallback.

The operator reconciliation endpoint checks a read-only metadata snapshot against filesystem objects and stages. Reports separate confirmed integrity violations from transient or aged candidates. See the [cache and recovery ADR](adr/0004-generation-scoped-cache-and-recovery.md).

## M5 distributed payload mode

```mermaid
flowchart LR
    Client -->|public REST and JWT| Coordinator
    Coordinator -->|metadata, topology, placement and jobs| PostgreSQL
    Coordinator -->|cache and rate limits| Redis
    Coordinator -->|internal verified HTTP chunks| A["alpha node volume"]
    Coordinator -->|internal verified HTTP chunks| B["beta node volume"]
    Coordinator -->|internal verified HTTP chunks| C["gamma node volume"]
```

A new chunk uses the current ring. A committed chunk uses its PostgreSQL placement. During a move, the coordinator copies and verifies the target before atomically switching the catalog pointer, and it retains the source file. Downloads and distributed rollbacks verify authoritative content. The versions and manifests remain in PostgreSQL and the public version API is unchanged.

See the [placement ADR](adr/0005-distributed-chunk-placement.md) for complexity and failure windows.

## M6 replicas and recovery

The placement catalog stores one M5 anchor and any verified replicas for a chunk. The coordinator submits candidate writes in parallel and collects W acknowledgements before the PostgreSQL version transaction. Reads verify whole chunks and can continue using another cataloged replica. Repair discovers live under-replicated chunks and uses expiring PostgreSQL leases to publish a verified copy. Maintenance collection revalidates roots and redundancy before deletion. See the [replication ADR](adr/0006-verified-replication-and-maintenance-sweep.md) and the [recovery runbook](recovery.md).

## M7 operations

The coordinator exposes request, transfer and bounded catalog telemetry to Prometheus on a separate port. The node metrics listener is reachable only through private deployment networks. Grafana provisions its datasource and dashboard from versioned files. Alertmanager accepts rules through Prometheus and uses a local receiver. Coordinator requests generate correlation IDs, propagate W3C context through replica workers and HTTP requests, and export bounded OTLP/HTTP batches to Jaeger. The backup process coordinates PostgreSQL and volume copies during a quiescent interval. [Deployment guide](deployment.md)

## M8 read path

When the catalog lists another ready replica, the first read gets up to 350 ms for response headers, including time waiting for a transport permit, and up to 750 ms total for a verified body. A short timeout defers that replica without recording a failure. The coordinator can retry it within the overall deadline if the alternate replicas fail. Each response must pass full length and SHA-256 checks. The read path uses the shared HTTP connection pool and keeps one active replica request per chunk.

The storage node limits concurrent connections and controls disk work with a separate admission semaphore. Readiness remains independent of disk admission. Reads have a 500 ms admission window to absorb brief bursts, and writes try once at the node. Requests that exhaust admission receive explicit backpressure. Duplicate writes verify both the incoming stream and the stored copy before acknowledging. Replica catalog updates publish verified rows in one ordered statement and advance the observation revision on each row.

An object metadata read projects the name, creation time, owner, current head and cache generation in one PostgreSQL query. The row authorizes the request before the cache lookup. A cache miss builds the response from that same row, and conditional writes still use the authoritative head.

## M9 management console

The React console uses a loopback same-origin proxy and keeps bearer tokens in memory. Search applies a name-substring filter alongside the server's existing owner constraint before pagination. Upload and rollback send the observed head as a strong ETag. The operator view appears only after a successful ADMIN-protected request. It reads observed node health and repair status from the storage admin API and uses Actuator for accounting and performance metrics. Missing telemetry is shown as unavailable.
