# M4 profiling and benchmark

## Before optimization

The baseline used the tagged M3 image on the same Windows 11 Docker Desktop host. During the metadata profile PostgreSQL recorded 2,150 point-query executions totaling 292.094 ms, or 0.136 ms per call. The object lookup ran in 0.396 ms in the sampled EXPLAIN ANALYZE, including two subqueries used to choose a fixture. The planner chose a sequential scan over roughly 115 rows in a small cached relation. The primary key and existing owner/order and version-generation indexes remain appropriate. The larger M4 fixture selected the existing objects_pkey index and filtered the owner. Its sampled plan took 1.051 ms including the fixture subqueries. A second covering index would add a write cost without evidence that it would improve this workload.

There was one SQL statement per M3 point request and no observed N+1 pattern. Thirteen pool samples showed ten idle JDBC backends and zero active at sampling time. Thread dumps sampled parked servlet workers and did not show sustained Hikari acquisition waits. This sampling cannot exclude brief queues. Docker samples showed up to 176% app CPU and about 332–362 MiB app memory, versus up to 11% PostgreSQL CPU in the same sampled period.

At 50 clients, two profiling runs with a fresh TCP connection per request produced 354–432 ms p95. Reusing connections yielded 235 ms p95 in a separate 300-request run. PostgreSQL execution was too small to explain the observed latency. Connection churn and application/client scheduling dominated the measured symptom. The profile did not isolate baseline JWT CPU cost. M4 adds a timer for JWT validation, a narrow JDBC authorization projection, and explicit queue limits.

## Reproduce

Use Python 3.10+, Docker Desktop in Linux mode, and a fresh Compose project. Set the usual random secrets from the [server setup instructions](../../README.md#run-the-server). The example enables statement instrumentation only in the disposable benchmark database.

```powershell
$env:NEXUS_HTTP_PORT = '18084'
$env:NEXUS_PG_PRELOAD = 'pg_stat_statements'
docker compose -p nexusdb-m4-bench up --build -d
docker exec nexusdb-m4-bench-postgres-1 psql -U nexusdb -d nexusdb -c 'CREATE EXTENSION IF NOT EXISTS pg_stat_statements'
python benchmarks/m3_api.py http://127.0.0.1:18084
python benchmarks/m3_api.py http://127.0.0.1:18084
python benchmarks/m4_profile.py http://127.0.0.1:18084 --pg nexusdb-m4-bench-postgres-1 --app nexusdb-m4-bench-nexusdb-1 --redis nexusdb-m4-bench-redis-1
```

The API workload uses identical seeded 4 MiB files, 300 metadata requests per client level per run, 20 untimed metadata warm-up requests per round, and 4, 10 and 50 verified transfers in the respective rounds. Each full run uses a fresh test account and objects. OS and cache state remain warm between runs. Metadata connections are new unless the profiler labels the run as reuse. The profiler uses a 50-object fixture to measure first-touch cold-cache reads and provides separate warm and Redis outage results. It stops and restarts only the Redis container supplied by the operator. All timing is over IPv4 loopback; the results do not model WAN or TLS connections.

The host used an Intel Core i5-1235U (10 cores, 12 logical CPUs), 7.69 GiB RAM, and an SK hynix BC711 NVMe SSD. Docker Desktop 29.10.1 provided 12 vCPUs and 3,759 MiB of memory. M4 uses PostgreSQL 16.16, the same Temurin 21 runtime family and 768 MiB maximum JVM heap as M3, 16 transfer slots, and the resource limits in Compose. Measurements are aggregate throughput and per-request nearest-rank percentiles, with no allocation or cold OS cache controls.

## Results

| Build | Trial | Clients | Uploads / verified downloads | Metadata GETs | Metadata p50 / p95 / p99 (ms) | Upload MiB/s | Download MiB/s |
|---|---:|---:|---:|---:|---:|---:|---:|
| M3 | 1 | 1 | 4 / 4 | 300 | 16.25 / 30.11 / 36.12 | 9.91 | 14.04 |
| M3 | 1 | 10 | 10 / 10 | 300 | 54.31 / 89.95 / 100.61 | 24.48 | 31.73 |
| M3 | 1 | 50 | 50 / 50 | 300 | 145.55 / 231.68 / 299.94 | 28.32 | 34.23 |
| M3 | 2 | 1 | 4 / 4 | 300 | 14.19 / 33.81 / 37.06 | 24.05 | 28.40 |
| M3 | 2 | 10 | 10 / 10 | 300 | 31.46 / 44.61 / 53.13 | 45.00 | 44.07 |
| M3 | 2 | 50 | 50 / 50 | 300 | 130.83 / 271.60 / 297.61 | 36.87 | 26.00 |
| M4 | 1 | 1 | 4 / 4 | 300 | 29.17 / 53.97 / 69.66 | 10.27 | 3.82 |
| M4 | 1 | 10 | 10 / 10 | 300 | 75.43 / 119.07 / 156.89 | 6.74 | 20.83 |
| M4 | 1 | 50 | 50 / 50 | 300 | 182.60 / 339.08 / 389.77 | 12.24 | 26.28 |
| M4 | 2 | 1 | 4 / 4 | 300 | 23.40 / 45.39 / 73.99 | 14.84 | 20.06 |
| M4 | 2 | 10 | 10 / 10 | 300 | 42.54 / 103.11 / 124.36 | 16.62 | 32.52 |
| M4 | 2 | 50 | 50 / 50 | 300 | 141.68 / 222.04 / 257.31 | 20.94 | 32.77 |

Both builds had zero unexpected HTTP failures in the completed full runs. Every 50-way conflict test returned one 201 and 49 expected 412 responses. All 130 checked downloads across the two M4 trials matched their hashes. The M4 database held 537,001,984 logical bytes across both trials, backed by 4,259,840 bytes of chunk files. Dataset reuse between trials explains the measured physical total. An earlier M4 setup attempt returned 503 during the cold Redis connection. It was discarded before any measured request, and the two recorded trials ran after the connection recovered.

### Metadata profile at 50 clients

| Phase | Trial | Requests | p50 / p95 / p99 (ms) |
|---|---:|---:|---:|
| Cold keys, new connection | 1 | 50 | 95.79 / 117.74 / 120.09 |
| Cold keys, new connection | 2 | 50 | 119.34 / 168.42 / 174.32 |
| Warm keys, new connection | 1 | 300 | 102.82 / 140.60 / 166.38 |
| Warm keys, new connection | 2 | 300 | 183.35 / 376.75 / 455.06 |
| Warm keys, reused connection | 1 | 300 | 76.04 / 123.82 / 137.70 |
| Redis stopped, existing bearer | 1 | 300 | 138.62 / 229.49 / 249.37 |
| Redis stopped, existing bearer | 2 | 300 | 160.50 / 288.62 / 340.83 |

The profile observed 2,100 hits and 100 misses across 2,200 online metadata GETs, a 95.45% hit rate including the cold keys. PostgreSQL executed 2,200 authority projections averaging 0.238 ms and 100 cold object projections averaging 0.167 ms. Warm object GETs still issue one SQL statement for authoritative ownership and generation. The measured JDBC acquisition timer averaged 0.07 ms. JWT validation averaged 1.61 ms over 2,216 measured validations, including Actuator scrapes. CPU samples during profiling ranged from 108% to 743% for the app, 3.6% to 36.5% for PostgreSQL, and 3.7% to 49.5% for Redis. Sampled memory was 851–855 MiB for the app, about 65 MiB for PostgreSQL, and about 4.1 MiB for Redis. M4 resource samples followed the transfer workload and M3 resource samples preceded it, so the memory figures are not an isolated cache overhead comparison.

During the outage, the two sets of 300 existing-session requests completed without unexpected errors or 429s. A new login returned 503, and login recovered after Redis restarted. The warm in-process cache remained usable for this short outage. The integration suite separately exercised cold cache fallback and concurrent Redis quotas.

Reused connections reached 124 ms p95, compared with 235 ms for the M3 reused-connection profile. One of the two warm fresh-connection profiles also reached the target. The original full fresh-connection workload did not consistently improve. The 50-client M4 p95 ranged from 222 to 339 ms versus 232 to 272 ms for M3. Every authenticated request still pays for PostgreSQL authorization and online rate enforcement. Avoid interpreting one fast run as a sustained latency result.

## Open performance issues

- **Fresh-connection latency.** The matched workload did not show a consistent latency improvement at 50 clients. Investigate connection setup, scheduler variability, and online rate-enforcement overhead without weakening PostgreSQL authorization.
- **Upload throughput.** At 50 clients, M4 measured 12.24–20.94 MiB/s compared with 28.32–36.87 MiB/s for M3. The cause was not isolated. Retain the same workload for future comparisons.
