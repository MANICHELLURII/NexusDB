# M8 performance engineering

M7 baseline: `bcd0bf7d0bb41865146a241e182fe0d546c99e9e` (`v0.7.0`). All measurements are from an isolated, single-host deployment. They provide no evidence about multi-host scaling.

## Reproduce

Use separate Compose project names and volumes for each image and replication setting. Set `NEXUS_IMAGE`, `NEXUS_HTTP_PORT`, `NEXUS_DB_PASSWORD`, `NEXUS_NODE_SECRET` and `NEXUS_JWT_KEY_BASE64` in a private environment file outside Git. Use loopback ports and leave PostgreSQL, Redis and the nodes on Compose's internal networks. Use a throwaway `NEXUS_TOKEN_TTL=PT3H` for the endurance run, and restore the default when returning to normal use. Run one cluster under load at a time. Match the JVM, Docker allocations and limits across images.

```powershell
docker compose --env-file <private-env> -p nexusdb-m8-base up --no-build -d --wait
./benchmarks/run_m8.ps1 -Project nexusdb-m8-base -OutputDirectory D:/m8/base
docker compose --env-file <private-env> -p nexusdb-m8-base stop
# Repeat with the candidate image and a fresh nexusdb-m8-after project.
./benchmarks/run_m8.ps1 -Project nexusdb-m8-after -OutputDirectory D:/m8/after
./benchmarks/run_m8.ps1 -Project nexusdb-m8-after -OutputDirectory D:/m8/sustained -Suite sustained
# Run -Suite transfers on separate RF=1/W=1 and RF=2/W=2 projects.
```

The k6 runner shares the coordinator container's network namespace and accesses its loopback interface. Each trial uses one synthetic owner, 512 KiB deterministic fixtures and a fixed number of active virtual users. Warm trials issue 20 preliminary GETs for the fixture. The cold trial omits prewarming, so the hot fixture can become warm during the test. Fresh TCP connection trials disable public HTTP connection reuse. The warm-up requests, authentication and fixture creation are excluded from the custom operation trends. Use p50, p95 and p99 from those trends. The throughput estimate divides successful payload bytes by the configured active load duration. In-flight operations can finish during the grace interval, which can inflate this estimate for short runs. Failures and throttling are counted separately. The resource snapshots produced by the runner are post-trial readings and cumulative container network and disk counters. They do not establish resource peaks under load.

The historical workload downloads a version after a later version is committed and checks SHA-256 for each successful download. The competing update workload submits parallel writes with the same ETag and counts conflicts separately. The mixed workload runs one duplicate upload, three historical downloads and six metadata reads per ten iterations. Duplicate bytes do not grow the underlying chunk dataset during endurance traffic, although successful commits still grow version metadata.

## M7 versus M8 short trials

Metadata latency below is for successful responses only. Values are medians of the trial p50/p95/p99 statistics in milliseconds. Each entry uses three 8-second trials.

| Workload | Clients | M7 p50 / p95 / p99 | M8 p50 / p95 / p99 | M7 / M8 successful samples | M7 / M8 HTTP 429 |
|---|---:|---:|---:|---:|---:|
| Warm metadata | 1 | 17.43 / 31.16 / 43.30 | 11.61 / 23.54 / 35.39 | 1,035 / 1,658 | 0 / 0 |
| Warm metadata | 10 | 52.73 / 111.31 / 169.37 | 22.89 / 52.65 / 85.24 | 3,698 / 8,387 | 0 / 0 |
| Warm metadata | 50 | 145.09 / 453.87 / 620.64 | 77.62 / 181.76 / 261.04 | 6,616 / 13,963 | 0 / 41 |
| Warm metadata | 100 | 154.67 / 601.67 / 826.96 | 89.48 / 285.07 / 365.83 | 11,132 / 17,883 | 0 / 6,628 |
| Fresh connections | 50 | 67.55 / 160.01 / 245.98 | 49.53 / 121.19 / 168.84 | 14,148 / 17,618 | 8 / 3,378 |
| Cold start, warms during trial | 50 | 51.80 / 135.23 / 199.61 | 54.87 / 150.46 / 195.70 | 17,912 / 16,945 | 2,314 / 4,613 |

At 50 warm clients, M7 p95 ranged from 363.19 to 502.31 ms and M8 from 155.13 to 220.51 ms. The candidate missed the 150 ms target in all three trials. The 100-client and fresh-connection comparisons show a substantial rate-limit difference alongside the successful-response latency difference. The runs were non-interleaved, and some initial baseline results preceded a Docker Desktop restart. They establish observations for these configurations, with limited attribution to an individual code change.

| RF=2 workload, 10 clients | M7 median MiB/s | M8 median MiB/s | M7 p50 / p95 / p99 (ms) | M8 p50 / p95 / p99 (ms) | M7 / M8 samples |
|---|---:|---:|---:|---:|---:|
| Unique upload | 3.12 | 3.50 | 259.64 / 485.72 / 519.46 | 234.62 / 407.86 / 439.47 | 152 / 146 |
| Duplicate upload | 16.56 | 17.44 | 249.56 / 608.33 / 1,102.28 | 220.72 / 472.31 / 1,671.46 | 770 / 900 |
| Historical download | 39.31 | 40.31 | 117.45 / 208.39 / 248.53 | 106.57 / 224.46 / 286.16 | 1,720 / 1,858 |

All three transfer cases used three trials per milestone and reported no HTTP 429 or 503 responses. The unique-upload population was small and included short-trial outliers. Its per-trial p95 ranged from 353.24 to 2,772.49 ms on M7 and 322.53 to 4,759.33 ms on M8. All 3,578 historical downloads matched SHA-256. Across the three dedicated M8 competing-update trials, 500 writes won, 500 stale writes were rejected and the authoritative head matched the winning response for every verified race. M7 saw 257 verified races and the same winning-head property.

At 100 clients, the three short mixed trials had median successful payload rates of 5.88 MiB/s upload and 3.31 MiB/s download on M7, versus 11.31 and 21.69 MiB/s on M8. Each virtual user starts the cycle with an upload. M7 recorded no successful in-scenario metadata reads within these short trials, so the workloads reached different operation mixes. M7 reported 15 HTTP 503s and eight unexpected responses across 593 iterations. M8 reported neither across its three short trials. The endurance result below covers the long-run behavior.

## RF=1 and RF=2

Each configuration ran three 8-second trials per case with 10 clients. RF=1 used W=1 in separate volumes.

| Workload | RF=1 median MiB/s | RF=2 median MiB/s | RF=1 p50 / p95 / p99 (ms) | RF=1 / RF=2 samples |
|---|---:|---:|---:|---:|
| Unique upload | 2.50 | 3.50 | 491.27 / 982.44 / 1,098.34 | 115 / 146 |
| Duplicate upload | 14.25 | 17.44 | 274.96 / 494.97 / 3,090.49 | 622 / 900 |
| Historical download | 27.38 | 40.31 | 149.59 / 348.66 / 473.14 | 1,473 / 1,858 |

All RF=1 downloads matched SHA-256. The RF=1 run recorded 395,837,440 logical bytes and 61,341,696 unique live chunk bytes, saving 334,495,744 bytes before replication overhead. Its node volumes held 61,341,696 bytes, matching one physical copy per unique chunk. The RF=2 short deployment held 155,189,248 payload bytes, two full copies of each of its 148 distinct 512 KiB payloads. Its replication overhead was 77,594,624 bytes above the unique payload baseline. The configurations ran sequentially with different dataset sizes. The throughput differences do not isolate the cost of replication.

## Profiling and candidate changes

The host was a Windows 11 machine with an Intel Core i5-1235U. Docker Desktop reported 12 logical CPUs and 3,941,818,368 bytes of VM memory. The coordinator used a 768 MiB maximum heap and a 1,152 MiB container limit. The three storage nodes each used a 128 MiB heap and 256 MiB container limit. RF=2 and W=2 were enabled for the baseline and candidate. The candidate reuses the exact M7 runtime image with the new JAR added.

Across the M7 short metadata and transfer workloads, PostgreSQL recorded 2,153 replica UPSERTs at 15.260 ms mean execution time, compared with 55,422 authorized object queries at 0.282 ms. The maintenance check ran 56,995 times at 0.284 ms mean. In the different M8 endurance workload snapshot, PostgreSQL reported 774 replica UPSERTs at 31.850 ms versus 1,809 object authorization and metadata projections at 0.275 ms. Replica updates on the same chunk are serialized by PostgreSQL and advance the revision used to fence failure observations. Skipping those increments could make a stale failure override a later verified publication. This bottleneck remains. The authorized object read now fetches all response fields in one round trip on cache misses. A representative small-table plan returned one row in 1.578 ms, including fixture selector subqueries.

The coordinator already used a shared JDK HTTP connection pool and bounded parallel replica writes. This candidate retains both. The slow-header change avoids waiting the full per-node timeout before trying another ready replica. It does not shorten the deadline for a stalled response body. Duplicate uploads still verify bytes and honor the configured write quorum. The short trials observed higher median upload throughput with wide variation, and the original M4 regression remains open.

## Failure injection and verification

During the 100-client candidate mixed run, `m8_failure.py` stopped beta. The targeted 512 KiB download took 3,697.08 ms immediately before the stop and 4,419.95 ms on the first failover. The following 30 verified reads at 10 extra clients had p50/p95/p99 of 2,844.34/6,290.02/6,323.07 ms. All 31 degraded reads and the post-restart read matched SHA-256. A completed repair job was observed 16.94 seconds after the stop command returned. This saturated run missed the sub-second failover target.

```powershell
python -B benchmarks/m8_failure.py --project nexusdb-m8-after --port 18090 --output D:/m8/failure.json
python -B benchmarks/summarize_m8.py D:/m8/after --seconds 8
```

A snapshot around injection showed coordinator CPU of 791.30% (about 7.9 logical CPUs), 652.7 MiB of used memory, 13.8 MB read and 1.05 MB written at the block interface and 1.83 MB received and 99.6 MB sent at the container network interface. I/O values are cumulative since container start. A concurrent catalog snapshot showed 209,190,912 logical bytes, 1,572,864 unique live chunk bytes and 3,670,016 bytes across ready replica records. The latter includes a repaired copy and is not a physical volume census.

At 20:53 local time, the physical node payload census found 5,242,880 bytes across all three node volumes while PostgreSQL reported 9,721,348,096 logical bytes and 1,572,864 unique live bytes. The logical-to-unique savings were 9,719,775,232 bytes for this deliberately duplicate-heavy fixture. Retained and extra copies after repair contribute to the 3,670,016 bytes above the unique live dataset. This physical result includes repair history and should not be read as a clean RF=2 overhead measurement. At the same checkpoint the coordinator used 767 MiB and reported 28.1 GB of cumulative block writes despite the small retained dataset. Repeated staging and full verification remain possible sources of write amplification.

The Java 21 Maven Wrapper clean verify build passed 89 tests, including all 16 server integration tests, with zero failures or skips. JaCoCo measured 78.53% line and 58.83% branch coverage. A focused regression verifies that a preferred node that stalls before sending headers can be bypassed without marking that replica unreachable.

## 100-client endurance outcome

The candidate completed 30 minutes of mixed traffic with 100 k6 virtual users on December 11, 2026, including the deliberate beta outage. The following results include the outage and recovery.

| Operation | Successful samples | p50 | p95 | p99 | Payload rate |
|---|---:|---:|---:|---:|---:|
| Metadata | 183,710 | 129.84 ms | 378.93 ms | 750.77 ms | — |
| Duplicate upload | 23,761 | 1,124.70 ms | 2,387.38 ms | 4,728.98 ms | 6.60 MiB/s |
| Historical download | 91,926 | 998.55 ms | 2,010.51 ms | 3,894.43 ms | 25.54 MiB/s |

The run produced 306,434 iterations, 6,928 service-unavailable responses, 105 rate-limit responses and four unexpected responses. Those failures accounted for 2.30% of mixed iterations. All successful historical downloads matched SHA-256. The dedicated conflict workload is required to validate lost-update behavior with competing clients.

The final sampled coordinator footprint was 778.9 MiB and 480.49% CPU at a 1.125 GiB memory limit. Cumulative coordinator I/O was 14.1 MB read and 45.8 GB written at the block interface, and 48.8 GB received and 29.1 GB sent at the container network interface. An in-run cgroup check saw no OOM events. The dedicated benchmark developer environment uses single-host network namespace accounting, which can include traffic from k6 as well as the coordinator.

The startup probe on storage-a continued failing with connection resets after the workload ended even though its container remained running and PostgreSQL still listed it as ACTIVE. Docker reported no OOM kill. The next benchmark fixture received HTTP 503 on its initial version upload. The short comparison uses fresh volumes, and the endurance failure remains open. The fault experiment recovered beta, but it does not explain the storage-a failure.

## Security release gate

The findings and gate in [M7 security closure](../m7-security-closure.md) still apply. Grafana offers official Ubuntu and distroless variants. Those can reduce exposure to Alpine packages, but the bundled Tempo findings require a scan of the exact alternative and verification of Compose health checks. For PostgreSQL, changing the base distribution alone does not address an embedded Go runtime in the gosu binary. Verify the helper and final image together. Use official monitoring rebuilds with patched dependencies or maintain a pinned and repeatable rebuild with equivalent integration testing and scans. [Grafana image variants](https://grafana.com/docs/grafana/latest/setup-grafana/configure-docker/) · [PostgreSQL Docker build](https://github.com/docker-library/postgres/blob/master/16/alpine3.23/Dockerfile) · [Prometheus releases](https://prometheus.io/download/)

## M8 reliability closure investigation

The original alpha container had 75 consecutive health probe failures. Docker recorded connection resets, no OOM kill, and exit 143 from the later orderly shutdown. Read-only inspection found 947 GiB free in the Docker volume filesystem, 1% inode usage and zero staging files. The node volume contained its normal lock marker. Its process was already stopped, so the original descriptor table, JVM heap, queue contents and live lock ownership were unavailable. The last retained alpha request completed at 15:31:22 UTC. The retained coordinator log has 4,870 HTTP 503s on uploads and no 503s in other logged operations. Rotation and the old generic error response prevent attribution of every original 503 and 429. The preserved evidence sits outside Git in the local `m8-closure-evidence` directory.

Two transport defects can prevent health probes from making progress under pressure. The same bounded executor served disk operations and health checks. In addition, the exact Temurin 21.0.13.1 runtime interpreted the configured `45000` HTTP request and response deadline as 45,000,000 ms. With a 96-connection limit, a stalled exchange could retain a slot for 12½ hours. The closure build sets both deadlines to the verified 45,000 ms and keeps the connection cap. Connection handlers use virtual threads and authenticate private endpoints before admitting disk work through the existing worker limit. When all disk permits are in use they return HTTP 429, while readiness and the authenticated health handler bypass disk admission. The preserved evidence cannot establish which sockets occupied alpha when the original failure began. [OpenJDK HTTP server implementation](https://raw.githubusercontent.com/openjdk/jdk21u/master/src/jdk.httpserver/share/classes/sun/net/httpserver/ServerImpl.java)

The coordinator treats authenticated node 429s and exhausted coordinator storage capacity as backpressure. The API logs bounded reason descriptions separately from storage 503s and returns retry guidance. An alternate read can proceed after either a header stall or a response body stall in the preferred replica. The alternate still undergoes full SHA-256 verification. Replica publication batches its ordered UPSERTs in one SQL statement and increments each revision for observation fencing. A duplicate upload still transfers and hashes the incoming bytes and independently verifies the stored copy. It now avoids staging the repeated bytes. Cross-owner timing remains a consideration for globally deduplicated storage.

The closure workload uses `run_m8.ps1 -Suite closure -Duration 12s` with three trials per case. It schedules fixed arrival rates on both builds and limits the number of active k6 virtual users. Dropped iterations count against offered work. The mixed endurance configuration uses `-Suite closure-endurance` and schedules 150 iterations per second with 100 virtual users for 30 minutes. Every successful download is checked against the fixture digest. Use a separate fresh Compose project for the optimized endurance test, then run `m8_postcheck.py` against it.

During the matched short workload, the original catalog executed 3,056 per-replica statements for 3,056 rows, averaging 2.407 ms each and totaling 7,357 ms. The new catalog executed 1,512 batched statements for 3,024 rows, averaging 8.986 ms and totaling 13,587 ms. Batching halved statement count at similar row volume. The measured execution time increased. The measurements include concurrent writes and do not isolate row lock wait time.

| Workload | Baseline | Optimized | Baseline / optimized dropped iterations |
|---|---:|---:|---:|
| Warm metadata at 50 clients, p95 | 464.78 ms | 347.33 ms | 6,630 / 4,151 |
| Unique upload, successful throughput | 2.54 MiB/s | 3.17 MiB/s | 538 / 485 |
| Duplicate upload, successful throughput | 20.38 MiB/s | 17.67 MiB/s | 295 / 365 |
| Mixed at 100 clients, successful uploads | 6.25 MiB/s | 2.62 MiB/s | 1,164 / 3,139 |
| Mixed at 100 clients, verified downloads | 18.75 MiB/s | 7.83 MiB/s | 1,164 / 3,139 |

The baseline warm metadata case reported 73 HTTP 429s and one HTTP 503. The optimized warm metadata case reported neither. Across the optimized contention trials, 500 stale writes were rejected, no lost updates were detected, and five responses were HTTP 503. The coordinator logged `CannotGetJdbcConnectionException` five times in that run. The pool is configured for ten connections and a two-second wait. This evidence identifies database connection acquisition failures, but it does not establish pool exhaustion as the cause of every historical 503. The short mixed cases reported zero HTTP errors in both builds. Reduced mixed throughput and increased dropped work remain regressions.

During the optimized endurance run, the authenticated metrics snapshot recorded 54 transfer-admission wait timeouts and 60 waiting transfers, with four HTTP workers queued. The same snapshot showed zero Hikari acquisition timeouts and no pending borrowers. The token-bucket path recorded 592 Redis error decisions and one blocked authentication attempt. No normal or fallback token-bucket rejection series was present at that checkpoint. A separate login returned the expected HTTP 503 with `Authentication is temporarily unavailable`. This distinguishes observed transfer HTTP 429s and the fail-closed authentication path from storage node failures. PostgreSQL also had a separate snapshot with three transaction-ID lock waits and one WAL sync wait.

### Initial closure endurance and post-endurance checks

The optimized 30-minute run completed 222,316 mixed iterations and dropped 47,685 scheduled starts at the 100-client cap, about 17.7% of offered work. It returned 54 HTTP 429s, 12 HTTP 503s and zero unexpected response codes. The 429 count matched the transfer wait timeout counter. Rotated logs and the aggregate k6 output did not retain enough per-request evidence to attribute the 12 workload 503s. The separate diagnostic login failure is outside those workload counts.

| Operation | Successes | p50 / p95 / p99 | Successful payload rate |
|---|---:|---:|---:|
| Metadata | 133,387 | 23.68 / 375.33 / 1,641.71 ms | — |
| Upload | 22,219 | 146.37 / 2,739.55 / 6,031.49 ms | 6.17 MiB/s |
| Historical download | 66,644 | 122.31 / 2,790.04 / 6,122.62 ms | 18.51 MiB/s |

Every successful endurance download matched SHA-256. The sampled node probes remained healthy and no OOM kill was observed. One active-run checkpoint showed coordinator RSS below 823,000 KiB and at most 205 coordinator descriptors. The three node JVMs each had at most 33 descriptors at that checkpoint. The final coordinator Docker sample was 801.1 MiB against a 1.125 GiB limit. Cumulative coordinator block writes reached 34.2 GB. These samples characterize the measured run and do not prove behavior beyond it.

After the run, all three nodes were healthy and two fresh uploads and both version downloads matched SHA-256 on a new object. A separate controlled beta stop produced 31 verified reads while beta was down. The first failover was 4,477.43 ms. The following 30 had p50/p95/p99 of 576.18/898.10/923.44 ms, and repair was observed after 8.44 seconds. A verified read after restarting beta took 46.53 ms.

The full integration suite then exposed a regression in immediate node admission. A concurrent read during a resumed migration received HTTP-equivalent storage backpressure. The follow-up build allows reads up to 500 ms to obtain an existing node transfer permit. Writes retain immediate admission and readiness remains independent. This keeps disk concurrency fixed and bounds the number of waiting HTTP handlers through the existing connection cap.

For the follow-up run, use the exact JAR produced by `clean verify` in the same runtime base. Keep the same coordinator, Redis, PostgreSQL and node limits. Use distinct Compose projects for the short trials and endurance. The local Docker address pool was full, so the closure deployments used explicit private subnets with the same sizes and isolation across all compared projects. The follow-up collector tails the coordinator log from startup to preserve evidence before rotation.

After the admission change, the Maven Wrapper `clean verify` passed all 91 tests, including 16 server integration tests. JaCoCo measured 78.35% line and 59.46% branch coverage.

### Final matched short trials

The tested build repeated three trials from the same closure workload, using the original M8 build as the baseline. Latencies below cover successful responses.

| Workload | Baseline | Final build | Baseline / final dropped iterations |
|---|---:|---:|---:|
| Warm metadata at 50 clients, p95 | 464.78 ms | 431.94 ms | 6,630 / 6,585 |
| Unique upload, successful throughput | 2.54 MiB/s | 2.50 MiB/s | 538 / 546 |
| Duplicate upload, successful throughput | 20.38 MiB/s | 19.75 MiB/s | 295 / 338 |
| Mixed at 100 clients, successful uploads | 6.25 MiB/s | 5.12 MiB/s | 1,164 / 1,798 |
| Mixed at 100 clients, verified downloads | 18.75 MiB/s | 15.38 MiB/s | 1,164 / 1,798 |

The final warm metadata p50/p95/p99 were 198.79/431.94/567.85 ms. It returned three HTTP 503s, all accompanied by `CannotGetJdbcConnectionException`, and zero HTTP 429s. The final mixed, transfer and contention cases recorded no HTTP 429s, HTTP 503s or unexpected responses. The final contention trials recorded 542 wins and 542 stale-write rejections, with zero lost updates detected. All 1,084 successful mixed downloads matched SHA-256. The warm metadata target and the upload and mixed-load regressions remain open.

A separate ten-writer check during the final endurance workload returned one HTTP 201 and nine HTTP 412 responses. The resulting object head matched the winning version and the downloaded payload matched its SHA-256. These ten writes are outside the k6 counters.

Five download failures clustered in the final endurance run. The coordinator recorded `No valid replica is currently reachable` for each trace. Alpha and gamma logged HTTP 200 on attempts in all five traces, so a node accepting a request and sending headers did not guarantee a complete verified response at the coordinator. A subsequent catalog snapshot found all replica rows in READY state. The cause of the transfer failure remains open inside the node-to-coordinator path.

### Final endurance outcome

The final 30-minute run completed 226,712 iterations and dropped 43,289 scheduled starts, about 16.0% of offered work. It returned zero HTTP 429s, five HTTP 503s and zero unexpected response codes. The five 503s were the download failures described above. Every successful historical download matched SHA-256.

| Operation | Successful samples | p50 / p95 / p99 | Successful payload rate |
|---|---:|---:|---:|
| Metadata | 136,026 | 26.81 / 367.11 / 1,308.80 ms | — |
| Upload | 22,672 | 166.27 / 2,802.71 / 6,166.84 ms | 6.30 MiB/s |
| Historical download | 68,009 | 144.90 / 2,831.40 / 6,240.00 ms | 18.89 MiB/s |

After startup, all sampled storage probes reported healthy. No sampled container recorded an OOM kill. Coordinator RSS peaked at 802,080 KiB and ended at 798,060 KiB. Its descriptor count peaked at 197 and ended at 85. Storage-a peaked at 35 descriptors and ended at 30. These samples show bounded resource use over the run. The fresh post-endurance object accepted both versions and both downloads matched SHA-256.

The post-endurance beta stop produced 31 verified degraded downloads. First failover took 4,142.29 ms. The following 30 reads had p50/p95/p99 of 534.57/665.79/706.81 ms. Repair completed within 7.60 seconds of the stop command returning, and the verified read after restart took 248.15 ms. The first-failover target, warm metadata target and remaining download 503s block M9 readiness. The public release gate also remains in effect.
