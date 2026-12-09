# M5 placement and distributed workload

## Reproduce

Use the [server setup](../../README.md#run-the-server) with fresh PostgreSQL and node volumes. Build the coordinator image once, then start the three-node topology and the optional expansion process. The fourth process has no placements until the benchmark adds it.

```powershell
$env:NEXUS_HTTP_PORT = '18085'
$env:NEXUS_NODE_TIMEOUT_MILLIS = '15000'
docker compose -p nexusdb-m5-measured build nexusdb
docker compose -p nexusdb-m5-measured --profile expansion up --no-build -d
java -cp target/classes benchmarks/M5Ring.java
python benchmarks/m5_distributed.py http://127.0.0.1:18085 --project nexusdb-m5-measured
```

Use the Maven Wrapper to build `target/classes` for the ring simulation. The API harness creates a disposable account and promotes it in the benchmark database so it can exercise the operator routes. It stops and starts the fourth storage process. Do not run it against a shared or production deployment.

## Method

- The simulation used two sets of 50,000 unique deterministic SHA-256 values. All ring variants used the same keys per set. Population standard deviation is calculated across three node counts. Maximum deviation is relative to the ideal equal share of 16,666.7 keys. Remapping compares the same keys after adding delta. Modulo uses the same unsigned hash prefix and a stable node order.
- The two API trials used deterministic, distinct 512 KiB bodies. Every upload is one unique chunk with the default 4 MiB chunking policy. Both trials used 4, 10, and 50 transfers at the respective concurrency levels and 150 measured metadata GETs per level after 20 warm-up requests. The driver verified every downloaded SHA-256 hash. Aggregate throughput includes worker time and payload generation. Request latency excludes payload generation.
- Migrations ran sequentially through the operator endpoint. Byte counts are logical bytes copied over the source and target network hops, counted once per chunk. Elapsed time includes HTTP, verification, staging, placement updates, and any reported retries. Node stop and startup wait are measured separately from the move loop. Reconciliation and volume data were retained for review.
- The Windows 11 x64 host used an Intel Core i5-1235U, 7.69 GiB RAM, and Docker Desktop 29.10.1. The coordinator and nodes used Temurin Java 21 on the same host, with coordinator ingress over IPv4 loopback and node traffic on the internal Docker network. Docker used separate named volumes. This is a same-host network test with no bandwidth shaping or independent-machine failure isolation. No cold OS cache controls were applied.
- The recorded runtime reused the previously built Temurin image layer with the verified M5 JAR. The public API workload uses unique 512 KiB chunks, so it is not a direct comparison with M4's duplicate-heavy 4 MiB workload. The [M4 regressions remain open](m4-results.md#open-performance-issues).

## Ring measurements

| Run | Virtual nodes per physical node | Alpha / beta / gamma | Standard deviation (keys) | Max deviation | Remapped 3 → 4 |
|---:|---|---:|---:|---:|---:|
| 1 | 1 | 40403 / 1534 / 8063 | 16994.45 | 142.42% | 50.28% |
| 1 | 32 | 14426 / 16872 / 18702 | 1751.70 | 13.44% | 22.56% |
| 1 | 128 | 16563 / 15649 / 17788 | 876.31 | 6.73% | 23.97% |
| 1 | 256 | 15358 / 16823 / 17819 | 1010.76 | 7.85% | 25.54% |
| 1 | modulo | 16640 / 16806 / 16554 | 104.59 | 0.84% | 75.24% |
| 2 | 1 | 40440 / 1525 / 8035 | 17019.08 | 142.64% | 50.06% |
| 2 | 32 | 14110 / 16963 / 18927 | 1977.66 | 15.34% | 22.47% |
| 2 | 128 | 16366 / 15824 / 17810 | 838.19 | 6.86% | 23.71% |
| 2 | 256 | 15087 / 17102 / 17811 | 1153.89 | 9.48% | 25.47% |
| 2 | modulo | 16856 / 16585 / 16559 | 134.30 | 1.14% | 74.78% |

The 128-token configuration reduced maximum deviation compared with one and 32 tokens for these node IDs. The 256-token case remapped closer to 25%, with somewhat greater imbalance than 128 in this particular ring. Modulo distributed this dataset more evenly across a fixed membership and remapped roughly three quarters of keys on expansion.

## API and migration measurements

| Trial | Clients | Transfers each direction | Upload MiB/s | Download MiB/s | Upload p50 / p95 / p99 ms | Download p50 / p95 / p99 ms | Metadata p50 / p95 / p99 ms |
|---:|---:|---:|---:|---:|---:|---:|---:|
| 1 | 1 | 4 | 1.005 | 2.686 | 438.86 / 656.34 / 656.34 | 163.04 / 240.91 / 240.91 | 26.37 / 43.05 / 50.55 |
| 1 | 10 | 10 | 7.308 | 9.009 | 504.09 / 639.37 / 639.37 | 517.87 / 543.29 / 543.29 | 74.68 / 130.37 / 153.77 |
| 1 | 50 | 50 | 11.845 | 16.332 | 1437.29 / 1852.07 / 1862.87 | 1182.30 / 1465.45 / 1493.95 | 141.23 / 245.99 / 290.79 |
| 2 | 1 | 4 | 5.386 | 8.396 | 82.94 / 93.05 / 93.05 | 59.16 / 64.64 / 64.64 | 9.93 / 32.54 / 34.44 |
| 2 | 10 | 10 | 15.212 | 18.561 | 259.29 / 276.78 / 276.78 | 238.66 / 265.41 / 265.41 | 42.90 / 74.33 / 84.26 |
| 2 | 50 | 50 | 17.713 | 17.051 | 714.61 / 1030.84 / 1046.95 | 1264.00 / 1350.29 / 1367.45 | 140.55 / 266.79 / 307.75 |

PostgreSQL recorded 128 chunks and 67,108,864 authoritative bytes. Initial placement was alpha 38, beta 33, gamma 57. These 128 keys had a population standard deviation of 10.34 chunks and a maximum deviation of 33.59% from an equal share. After adding delta, placement was alpha 32, beta 28, delta 33, gamma 35. The 33 moves represented 25.78% of the live fixture. Removing delta after drain restored the original three-node counts.

| Move | Chunks | Bytes | Seconds | MiB/s | Retryable responses during measured move loop |
|---|---:|---:|---:|---:|---:|
| Add delta | 33 | 17,301,504 | 6.329224 | 2.607 | 4 |
| Drain delta | 33 | 17,301,504 | 3.413522 | 4.834 | 0 |

All 128 transfer downloads and 66 migration downloads matched their source hashes. Stopping delta during a planned copy returned 503 and left the job pending. The old placement remained readable, and the same job completed after delta restarted. Once delta held the authoritative placement, a second stop produced 503 in 5548.66 ms. A different node's content still verified. The affected download verified 4274.45 ms after the Docker health check reported ready, including client retries. The delta volume retained 33 copies after logical removal.

An exploratory run exposed migration failures during recovery with a direct network-to-network publisher. The measured build separated source verification and destination upload with a bounded staging file and shortened positive DNS caching in Compose so a restarted node's address can be rediscovered.
