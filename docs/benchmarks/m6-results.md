# M6 replication and recovery benchmark

## Reproduce

Use Docker Desktop and Python 3.9 or later. Follow the [server setup](../../README.md#run-the-server) to set temporary database, JWT and node credentials. Run each replication policy in a separate, fresh Compose project. This harness promotes a disposable account, stops a storage node and performs a destructive sweep of deliberately seeded data. Use disposable volumes.

```powershell
docker compose build nexusdb
New-Item -ItemType Directory -Force target/benchmarks | Out-Null
$env:NEXUS_NODE_TIMEOUT_MILLIS = '12000'
$env:NEXUS_REPAIR_INTERVAL_MILLIS = '1500'
$env:NEXUS_GC_GRACE_SECONDS = '0'
$run = 0
foreach ($rf in 1, 2, 2) {
    $run++
    $project = "nexusdb-m6-rf$rf-run$run"
    $env:NEXUS_REPLICATION_FACTOR = "$rf"
    $env:NEXUS_WRITE_QUORUM = "$rf"
    $env:NEXUS_HTTP_PORT = "$(18085 + $rf)"
    docker compose -p $project up --no-build -d
    python benchmarks/m6_reliability.py "http://127.0.0.1:$env:NEXUS_HTTP_PORT" --project $project --rf $rf --output "target/benchmarks/m6-rf$rf-run$run.json"
    $result = $LASTEXITCODE
    docker compose -p $project stop
    if ($result -ne 0) { throw "Benchmark failed for RF=$rf" }
}
```

Use a fresh project name for any repeat. Keep the one-day default grace period for operational collection unless your retention policy explicitly specifies a different value.

## Method

- The Windows 11 x64 host used an Intel Core i5-1235U, 7.69 GiB RAM and Docker Desktop 29.10.1. The Docker VM exposed 12 logical CPUs and 3.67 GiB RAM. The container runtime used Temurin Java 21, PostgreSQL 16 and Redis 7. The measured image reused the local Temurin layer from M5 with the M6 verified JAR. All three node processes and the dependencies shared one physical host.
- Each policy ran two normal trials. Each trial used 4, 10 and 50 transfers in each direction at 1, 10 and 50 clients, respectively. Each upload used one deterministic unique 512 KiB payload within the configured 4 MiB chunk size. The driver verified every normal download against its fixture SHA-256. It counted physical bytes from each node's chunk directory and measured logical and unique bytes from the committed catalog. One additional version reused an existing payload for the deduplication check.
- Each normal trial and client level used 20 metadata warm-up operations and 150 measured GETs. Measurements include the local HTTP driver, application, and network. Transfer throughput is total payload bytes divided by wall time, including client scheduling and fixture generation on upload. Cache state and JVM compilation may vary across runs. No OS caches were flushed. Compare results within this workload. The [M4 performance issues](m4-results.md#open-performance-issues) remain open.
- The RF=1 baseline used the first M6 package. That package lacked the new operator replica-inspection route, which the normal workload does not call. Both RF=2 outage drills use the rebuilt package with the route present.
- After normal RF=2 measurements, the driver stopped one authoritative replica node and timed verified reads after the stop completed. It measured 150 metadata requests at 50 clients during the outage. Repair elapsed time runs from the completed stop to the first check confirming two `READY` replicas on surviving nodes for every live chunk. The driver begins polling after the reads, metadata requests and rejected write, so the measured duration is an upper bound on repair completion. Repair bytes count each verified target copy once.
- The collection fixture was a deterministic 256 KiB orphan on a separate node volume. The harness performed a live dry run, restarted all nodes and coordinator in maintenance, and timed the sweep request. The sweep time excludes startup and shutdown. Deletion audit and pre/post-maintenance SHA-256 checks are independent of the elapsed-time calculation.

## Normal API measurements

Throughput uses MiB/s. Latency columns give p50 / p95 / p99 in ms.

| RF / W | Deployment | Trial | Clients | Upload | Download | Metadata latency |
|---|---:|---:|---:|---:|---:|---|
| 1 / 1 | 1 | 1 | 1 | 2.090 | 3.651 | 37.25 / 69.76 / 79.48 |
| 1 / 1 | 1 | 1 | 10 | 8.477 | 9.526 | 56.76 / 81.03 / 105.66 |
| 1 / 1 | 1 | 1 | 50 | 9.855 | 12.543 | 178.13 / 358.22 / 390.66 |
| 1 / 1 | 1 | 2 | 1 | 5.143 | 6.990 | 17.00 / 36.63 / 40.96 |
| 1 / 1 | 1 | 2 | 10 | 8.757 | 9.855 | 67.31 / 136.24 / 159.51 |
| 1 / 1 | 1 | 2 | 50 | 5.086 | 7.379 | 234.21 / 371.17 / 417.35 |
| 2 / 2 | 1 | 1 | 1 | 1.994 | 4.105 | 25.70 / 48.05 / 55.91 |
| 2 / 2 | 1 | 1 | 10 | 8.080 | 16.738 | 53.84 / 321.94 / 330.74 |
| 2 / 2 | 1 | 1 | 50 | 6.535 | 10.977 | 190.36 / 458.13 / 529.95 |
| 2 / 2 | 1 | 2 | 1 | 4.058 | 7.044 | 18.89 / 37.91 / 41.01 |
| 2 / 2 | 1 | 2 | 10 | 12.472 | 16.219 | 38.99 / 65.24 / 80.35 |
| 2 / 2 | 1 | 2 | 50 | 7.366 | 16.563 | 149.11 / 259.46 / 373.52 |
| 2 / 2 | 2 | 1 | 1 | 1.662 | 3.439 | 20.13 / 38.35 / 45.70 |
| 2 / 2 | 2 | 1 | 10 | 7.349 | 7.108 | 49.31 / 72.02 / 93.08 |
| 2 / 2 | 2 | 1 | 50 | 9.853 | 13.752 | 183.40 / 341.37 / 376.42 |
| 2 / 2 | 2 | 2 | 1 | 5.591 | 8.638 | 19.00 / 35.86 / 42.41 |
| 2 / 2 | 2 | 2 | 10 | 12.734 | 22.530 | 45.71 / 72.79 / 85.99 |
| 2 / 2 | 2 | 2 | 50 | 9.795 | 15.009 | 232.41 / 340.13 / 416.40 |

### Storage accounting

| RF / W | Logical version bytes | Unique referenced bytes | Physical replica bytes | Deduplicated bytes | Replica overhead bytes |
|---|---:|---:|---:|---:|---:|
| 1 / 1 | 67,633,152 | 67,108,864 | 67,108,864 | 524,288 | 0 |
| 2 / 2 | 67,633,152 | 67,108,864 | 134,217,728 | 524,288 | 67,108,864 |

Each deployment completed 128 SHA-256-verified normal downloads. The repeated payload saved 512 KiB before applying the replication policy.

## Single-node outage and collection

| RF=2 deployment | Node stopped | First verified failover (ms) | 20 failover reads p50 / p95 / p99 (ms) | Verified reads | Degraded metadata p50 / p95 / p99 (ms) | Repair bytes | Repair observed (s) | Repair MiB/s |
|---|---|---:|---|---:|---|---:|---:|---:|
| 1 | gamma | 4256.07 | 242.26 / 445.31 / 451.61 | 21 | 191.81 / 327.10 / 353.19 | 45,088,768 | 24.317 | 1.768 |
| 2 | gamma | 4200.97 | 266.84 / 305.02 / 319.90 | 21 | 142.61 / 234.26 / 290.10 | 45,088,768 | 22.624 | 1.901 |

| RF=2 deployment | Dry-run deletes | Sweep deletes | Sweep failures | Reclaimed bytes | Seeded orphan bytes audited | Sweep seconds |
|---|---:|---:|---:|---:|---:|---:|
| 1 | 0 | 62 | 0 | 32,243,712 | 262,144 | 7.529 |
| 2 | 0 | 55 | 0 | 28,573,696 | 262,144 | 6.861 |

A write below W returned HTTP 503 and left the head unchanged in each recorded RF=2 outage.

Both the original version and the current version passed SHA-256 verification after maintenance in each recorded RF=2 deployment.
