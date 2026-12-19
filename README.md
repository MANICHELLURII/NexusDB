# NexusDB

NexusDB is a version-controlled content-addressable storage engine for Java 21 with local and distributed modes. It streams files into fixed-size chunks, deduplicates identical chunks, and persists ordered manifests for verified reconstruction across process restarts.

## Run the server

Copy `.env.example` to `.env`. Set a random PostgreSQL password, a distinct JWT key made from at least 32 random bytes encoded as Base64, and a separate random internal node token of at least 32 characters. Keep `.env` out of Git.

```powershell
Copy-Item .env.example .env
# Fill in the three required values before starting Compose.
docker compose build nexusdb
docker compose up -d
Invoke-RestMethod http://localhost:8080/readyz
```

Open Swagger UI at `http://localhost:8080/swagger-ui.html`. Compose publishes the coordinator to loopback. PostgreSQL and Redis are private services, and three storage nodes use a separate internal network and their own persistent volumes. For a packaged JAR with existing PostgreSQL and Redis services, set `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD`, `NEXUS_JWT_KEY_BASE64`, and `NEXUS_STORAGE_ROOT`. Set `SPRING_DATA_REDIS_HOST` and `SPRING_DATA_REDIS_PORT` when Redis is on a separate host or port, then run `java -jar target/nexusdb-0.7.0-SNAPSHOT.jar server`. Use a fresh server storage root. Local CLI examples below use local mode by default and also accept the explicit `local` prefix.

The server defaults to a 512 MiB upload ceiling, 16 concurrent transfers, and a 15-minute token lifetime. Override them with `NEXUS_MAX_UPLOAD_BYTES`, `NEXUS_MAX_CONCURRENT_TRANSFERS`, and `NEXUS_TOKEN_TTL`. Run `mvnw.cmd clean verify` with Docker Desktop using Linux containers, or `sh mvnw clean verify` on Linux. The PostgreSQL and Redis integration suite fails if Docker is unavailable. Hosted CI runs the full suite on Ubuntu and the local regression suite on Windows.

See the [API reference](docs/api.md), [M4 benchmark results](docs/benchmarks/m4-results.md), and [metadata publication ADR](docs/adr/0003-postgresql-authority-and-payload-publication.md).


M4 defaults to 80 HTTP workers, a 128-entry connector work queue, ten database pool connections, and sixteen active transfers globally and per account. Redis snapshots have a 60-second TTL. See `.env.example` for controls. ADMIN accounts can read `/actuator/metrics` and run the read-only `/actuator/reconciliation` scan. During Redis outages, registration and login return 503 with Retry-After. Existing bearer sessions use conservative local rate limits and PostgreSQL-backed authorization. See the [cache and recovery ADR](docs/adr/0004-generation-scoped-cache-and-recovery.md).


## Operate distributed placement

Compose starts with three active nodes and 128 virtual nodes per physical node. A packaged server uses local payloads unless `NEXUS_DISTRIBUTED=true` is set with initial `NEXUS_STORAGE_NODES` and `NEXUS_NODE_SECRET`. A node process starts with `java -jar nexusdb.jar storage-node` and requires its own ID, volume root and internal token. Keep HTTP node listeners private. Use a fresh database for distributed mode when upgrading a locally backed deployment.

ADMIN operators can inspect `GET /internal/admin/storage/topology`, change node state with `PUT /internal/admin/storage/nodes/{id}`, create durable jobs with `POST /internal/admin/storage/migrations/plan?generation=<generation>`, and run or resume a job with `POST /internal/admin/storage/migrations/{id}`. Use the returned cursor to plan subsequent pages. Drain and evacuate a node before removing it. Reconciliation reports unreachable nodes, missing placements, incomplete moves, and retained copy candidates.

See the [M5 benchmark](docs/benchmarks/m5-results.md), [placement and recovery ADR](docs/adr/0005-distributed-chunk-placement.md), and [open M4 performance issues](docs/benchmarks/m4-results.md#open-performance-issues).


## Operate replicated storage

Distributed mode defaults to two distinct verified replicas and two write acknowledgements (RF=2, W=2). A deployment can configure RF and W before first M6 startup. Existing M5 payload locations are imported, and background repair fills missing replicas without rewriting version history. A new version requires W acknowledgements for each chunk. Reads can fail over to another verified copy during a node outage.

ADMIN operators can inspect `GET /internal/admin/storage/replicas/{hash}` and `GET /internal/admin/storage/repairs`, and retry a failed job with `POST /internal/admin/storage/repairs/{id}/retry`.

Garbage collection defaults to a dry run. Destructive collection requires a maintenance coordinator, a persisted database barrier, and write-blocked nodes. Review the [recovery runbook](docs/recovery.md) before enabling it. See the [replication ADR](docs/adr/0006-verified-replication-and-maintenance-sweep.md) and [M6 benchmark](docs/benchmarks/m6-results.md).

## Deploy and monitor

The optional Compose overlay provisions Prometheus, Grafana, Alertmanager and Jaeger. See the [deployment guide](docs/deployment.md), [alert reference](docs/operations.md), [security review](docs/security.md) and [recovery runbook](docs/recovery.md).

## Build and run the local CLI

Run these commands in PowerShell with JDK 21 and `JAVA_HOME` configured.

```powershell
.\mvnw.cmd --batch-mode clean verify
java -jar target/nexusdb-0.7.0-SNAPSHOT.jar demo target
```

On Linux, use `sh mvnw --batch-mode clean verify` and the same Java command. The Wrapper downloads Maven on first use. The demo creates a fresh directory under the supplied parent, ingests two eight-byte files with one shared four-byte chunk, and verifies both restored files. The byte counts use chunk file lengths and exclude manifests, sources, restored files, and filesystem allocation overhead. The Windows verification run measured 16 logical bytes and 12 unique chunk bytes, saving 4 bytes (25%). Both restored files matched their originals byte for byte and by SHA-256.

Use separate invocations to store and restore your own file.

```powershell
java -jar target/nexusdb-0.7.0-SNAPSHOT.jar put storage .\sample.bin
java -jar target/nexusdb-0.7.0-SNAPSHOT.jar get storage 'printed-manifest-uuid' .\restored.bin
```

Replace the UUID placeholder with the ID printed by `put`. An optional final `put` argument sets the chunk size in bytes. The default is 4 MiB. Restore requires an unused destination in an existing directory and fails if that name is already occupied. Storage and restores require hard-link support on the destination filesystem. Chunk sizes range from 1 byte to 16 MiB, and each manifest can reference up to 65,536 chunks.

## Manage local versions

Use `none` as the expected head for a new object. For another commit or a rollback, supply the head UUID you observed. A conflict reports the actual head so you can inspect the new version before retrying. History prints newest first. Checkout requires an unused output path.

```powershell
$jar = 'target/nexusdb-0.7.0-SNAPSHOT.jar'
java -jar $jar commit storage sample .\sample.bin none 'initial import'
$first = java -jar $jar head storage sample
java -jar $jar commit storage sample .\updated.bin $first 'second version'
$second = java -jar $jar head storage sample
java -jar $jar history storage sample
java -jar $jar diff storage sample $first $second
java -jar $jar checkout storage sample $first .\original.bin
java -jar $jar rollback storage sample $first $second 'restore original content'
```

Rollback publishes a new version that reuses a historical manifest. The head advances, and all previous versions remain in history. Diff reports added, removed, reused, and changed positions, plus content reused across positions.

### Reproduce the M2 storage demo

Build the project, then run from the repository root. The demo retains its dataset and outputs under the ignored `target/benchmarks/` directory and needs about 1 GiB of free space.

```powershell
New-Item -ItemType Directory -Force target/benchmarks/classes | Out-Null
javac -cp target/classes -d target/benchmarks/classes benchmarks/M2Demo.java
java -Xms256m -Xmx256m -cp 'target/classes;target/benchmarks/classes' M2Demo target/benchmarks
```

On Linux, create the classes directory with `mkdir -p target/benchmarks/classes` and use `target/classes:target/benchmarks/classes` as the Java classpath. The demo writes three deterministic 100 MiB revisions, replacing five aligned 4 MiB chunks in each successor. It checks out all three revisions, rolls back to the baseline, and verifies the four output hashes. Timings use one local invocation with no explicit warm-up, and exclude dataset creation and the independent hash checks.

On Windows 11 with Java 21.0.2, NTFS on NVMe, and a 256 MiB JVM heap, three revisions stored **300 MiB logical in 140 MiB of unique chunk data**, saving 53.33%. After rollback the history accounted for 400 MiB logical with the same 140 MiB of chunks, saving 65%. These counts exclude metadata, inputs, restore outputs, and filesystem allocation overhead.

| Timed operation | Observed latency |
|---|---:|
| Commits 1Ã¢â‚¬â€œ3 | 1,665.939 / 1,177.688 / 1,062.099 ms |
| Head / history / diff | 3.008 / 6.285 / 36.131 ms |
| Checkouts 1Ã¢â‚¬â€œ3 | 1,030.952 / 1,263.096 / 874.210 ms |
| Rollback / rollback checkout | 43.298 / 1,112.927 ms |

All four restored hashes matched. The second-to-third diff showed 20 reused and five changed positions. These are single-run observations with the OS cache left intact.

See the [reference publication ADR](docs/adr/0002-local-version-references.md) for locking and crash limitations.

## Reproduce the M1 benchmark

Build the project first. From PowerShell at the repository root, run the harness for all five scenarios.

```powershell
New-Item -ItemType Directory -Force target/benchmarks/classes | Out-Null
javac -cp target/classes -d target/benchmarks/classes benchmarks/M1Benchmark.java
foreach ($case in 'A','B','C','D','E') {
    $heap = if ($case -eq 'E') { '64m' } else { '256m' }
    java "-Xms$heap" "-Xmx$heap" -cp 'target/classes;target/benchmarks/classes' M1Benchmark $case target/benchmarks |
        Tee-Object -FilePath "target/benchmarks/$case.txt"
    if ($LASTEXITCODE -ne 0) { throw "Benchmark $case failed" }
}
```

On Linux, run the equivalent commands from the repository root.

```sh
mkdir -p target/benchmarks/classes
javac -cp target/classes -d target/benchmarks/classes benchmarks/M1Benchmark.java || exit 1
for case_id in A B C D E; do
    heap=256m
    if [ "$case_id" = E ]; then heap=64m; fi
    java "-Xms$heap" "-Xmx$heap" -cp target/classes:target/benchmarks/classes \
        M1Benchmark "$case_id" target/benchmarks > "target/benchmarks/$case_id.txt" || exit 1
    cat "target/benchmarks/$case_id.txt"
done
```

Allow at least 2 GiB of free space on a filesystem that supports hard links. Each invocation deletes its working dataset when it exits normally. The commands retain raw reports under the ignored `target/` directory.

The recorded Windows run stored 200 MiB of identical input in 100 MiB of chunk payload. Replacing five aligned chunks raised unique payload to 120 MiB. Four concurrent ingests of identical 100 MiB files stored one 100 MiB copy at 180.98 MiB/s aggregate logical ingest throughput. A 512 MiB file completed ingest and verified restore with a 64 MiB JVM heap.

See the [benchmark results and methodology](docs/benchmarks/m1-results.md).

- [Architecture and on-disk format](docs/architecture.md)
- [Publication decision](docs/adr/0001-atomic-local-publication.md)
- [Roadmap](docs/roadmap.md)
- [Learning notes](docs/learning-notes.md)
## M8 performance validation

The [M8 benchmark record](docs/benchmarks/m8-results.md) contains the single-host baseline, k6 workloads and reproduction commands. Use a disposable, loopback-only Compose deployment. The [public release gate](docs/m7-security-closure.md) remains open.
