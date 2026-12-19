# NexusDB

**A versioned, content-addressed object store with a replicated storage prototype.** NexusDB stores object history in PostgreSQL and writes immutable chunks to storage nodes. It includes a Java CLI, a REST API, and a React management console for object history and cluster operations.

**Status.** Portfolio engineering prototype. Public release is blocked by supporting-image vulnerabilities. Sustained-load transport failures and throughput regressions remain open. [Security gate](docs/m7-security-closure.md) · [Performance record](docs/benchmarks/m8-results.md)

## Dashboard

Version history and the operator view captured from a local three-node cluster populated with synthetic objects.

![NexusDB object browser with three revisions of a sample release manifest](docs/images/dashboard-objects.png)

![NexusDB operator dashboard with live topology, replica status and storage accounting](docs/images/dashboard-operations.png)

Dashboard icons are from Lucide and Feather. [Third-party license notices](docs/licenses/lucide-and-feather.txt)

## Quick start

Requirements are Java 21, Docker with Linux containers, Node.js 20.19+ and npm. Maven is supplied by the Wrapper.

```powershell
Copy-Item .env.example .env
# Set the PostgreSQL password, JWT signing key and internal node token in .env.
docker compose up --build -d --wait
npm --prefix dashboard ci
npm --prefix dashboard run dev
```

Open the console at `http://127.0.0.1:5173` and create an account. The API and its Swagger UI run on port 8080. Use the `NEXUS_API_ORIGIN` environment variable to point the dashboard at another loopback API port. The development server and production preview proxy requests on the same origin, including authenticated operator reads. User access tokens stay in memory for the browser session. For the local CLI, run `java -jar target/nexusdb-0.7.0-SNAPSHOT.jar demo target` after building the JAR.

## Architecture

```mermaid
flowchart LR
    UI["React console"] -->|REST and bearer token| API["Spring Boot coordinator"]
    CLI["Local CLI"] --> FS["Local chunk and version store"]
    API --> PG[("PostgreSQL · versions, placements, jobs")]
    API --> REDIS[("Redis · cache and rate control")]
    API -->|Verified chunk I/O| A["Storage node alpha"]
    API -->|Verified chunk I/O| B["Storage node beta"]
    API -->|Verified chunk I/O| C["Storage node gamma"]
    API --> OBS["Prometheus, Grafana, Jaeger"]
```

Java 21 and Spring Boot implement the coordinator and node processes. PostgreSQL stores version and placement metadata. Redis supports cache and rate control. The frontend uses React, TypeScript and Vite. Docker Compose runs the distributed prototype. JUnit, Testcontainers, JaCoCo, Vitest, Playwright and k6 cover integration, coverage, browser flows and load.

### Upload and replication

```mermaid
sequenceDiagram
    participant U as Client
    participant C as Coordinator
    participant A as Replica alpha
    participant B as Replica beta
    participant P as PostgreSQL
    U->>C: Upload with If-Match
    C->>P: Check owner and expected head
    par Selected replica
        C->>A: Publish chunk and verify digest
        A-->>C: Verified acknowledgement
    and Distinct replica
        C->>B: Publish chunk and verify digest
        B-->>C: Verified acknowledgement
    end
    C->>P: Record placements, then publish version and conditional head
    P-->>C: Commit or reject stale head
    C-->>U: Version and new ETag or HTTP 412
```

### Historical download and failover

```mermaid
sequenceDiagram
    participant U as Client
    participant C as Coordinator
    participant P as PostgreSQL
    participant A as Preferred replica
    participant B as Alternate replica
    U->>C: Request a historical version
    C->>P: Authorize and resolve ordered manifest
    C->>A: Read chunk
    alt Preferred attempt verifies
        A-->>C: Chunk bytes
    else Timeout, missing data or invalid digest
        C->>B: Read alternate
        B-->>C: Chunk bytes
    end
    C->>C: Verify SHA-256 and assemble file
    C-->>U: Verified file or retryable failure
```

### Automatic repair

```mermaid
sequenceDiagram
    participant W as Repair worker
    participant P as PostgreSQL
    participant S as Healthy source
    participant T as Target node
    W->>P: Claim queued repair and lease
    W->>S: Read and verify a live chunk
    W->>T: Write and verify the copy
    W->>P: Publish replica if lease and topology still match
    P-->>W: Commit repair outcome
```

[Detailed architecture](docs/architecture.md) · [Architecture decision records](docs/adr/)

## API examples

These commands use a token acquired from `POST /api/v1/auth/login`. Use the object ID returned by create. Subsequent writes send the exact ETag reported by the server.

```bash
curl -fsS -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"name":"release"}' http://127.0.0.1:8080/api/v1/objects
curl -fsS -H "Authorization: Bearer $TOKEN" -H 'If-Match: "empty"' \
  -H "Content-Type: application/octet-stream" -H "X-Filename: release.bin" \
  --data-binary @release.bin "http://127.0.0.1:8080/api/v1/objects/$OBJECT_ID/versions"
curl -fsS -H "Authorization: Bearer $TOKEN" \
  "http://127.0.0.1:8080/api/v1/objects?q=release&page=0&size=10"
```

The console exposes upload, verified download, version comparison and rollback. Operator data requires server-side ADMIN authorization. Promote an explicitly designated account in the local database and sign in again. [API reference and access rules](docs/api.md)

## Benchmarks and trade-offs

- A deterministic local three-version workload stored **300 MiB logical in 140 MiB of unique chunk data**, saving **53.33%** before replication. [Local version measurements](docs/benchmarks/m2-results.md)
- The final 100-client endurance run completed **226,712 iterations** and verified **68,009 downloads**. It dropped **43,289 scheduled starts** and returned **five HTTP 503s**. Warm metadata p95 was **431.94 ms** at 50 clients. First failover took **4.14 seconds** in the subsequent outage exercise. [Workloads, environment and raw-result methodology](docs/benchmarks/m8-results.md)
- PostgreSQL conditional head updates prevent lost updates and make history publication transactional. Chunk writes precede metadata commit, so a failed update can leave orphan chunks. Replication improves read availability during node loss and adds bytes and write acknowledgements.
- Per-chunk hashing and reconstruction verification consume bandwidth, CPU and disk I/O. Node deadlines and queues bound resource use. Recovery and rate controls can reject traffic under pressure.

To reproduce the short load suite, start a disposable, loopback-only Compose project and run `./benchmarks/run_m8.ps1 -Project nexusdb-m8-review -OutputDirectory target/m8-review -Suite closure -Duration 12s`. Run the baseline and candidate in separate volumes with identical limits and offered rates. [Detailed commands](docs/benchmarks/m8-results.md)

## Demonstration and recovery

The local walkthrough covers object upload, deduplication, version comparison, historical restoration, rollback, a controlled node outage, automatic repair and live observability. The outage step is scoped to a disposable deployment. [Demo and screenshot checklist](docs/demo.md)

For a recovery exercise, quiesce writers, back up PostgreSQL and the node volumes as one coordinated snapshot, restore them into a fresh deployment, then verify historical SHA-256 results before accepting requests. [Recovery runbook](docs/recovery.md) · [Deployment and upgrades](docs/deployment.md) · [Alerts and dashboards](docs/operations.md)

## Validation

```powershell
.\mvnw.cmd clean verify
npm --prefix dashboard ci
npm --prefix dashboard test
npm --prefix dashboard run build
```

The M9 backend passed 91 tests, including 16 integration tests, with 78.42% line and 59.60% branch coverage. The frontend unit suite passed four tests, and the production dashboard builds with TypeScript and Vite. [Demo and smoke tests](docs/demo.md) · [Validation and hygiene audit](docs/portfolio-validation.md)

## Security and limitations

The coordinator and dashboard bind to loopback in the local setup. Administrative endpoints are server-authorized. Replica acknowledgement verifies each copy at write time. The prototype uses one PostgreSQL authority and has no multi-host benchmark or production durability guarantee. Workload failures, latency misses, and supporting-image findings are documented in the release gate. [Security review](docs/security.md) · [Supporting-image findings](docs/m7-security-closure.md)

NexusDB's original source is licensed under Apache 2.0. Third-party dependencies and assets retain their own license terms. [Project license](LICENSE) · [Icon notices](docs/licenses/lucide-and-feather.txt)

[Interview guide](docs/interview-guide.md) · [Resume material](docs/resume.md)
