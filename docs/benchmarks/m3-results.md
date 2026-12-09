# M3 API benchmark

## Reproduce

Start an empty deployment using the [Compose instructions](../../README.md#run-the-m3-server). With Python 3.10 or newer, run the following from the repository root.

```powershell
python benchmarks/m3_api.py http://127.0.0.1:8080
docker compose exec -T nexusdb find /var/lib/nexusdb/chunks -type f -printf '%s\n'
docker compose exec -T postgres psql -U nexusdb -d nexusdb -Atc 'SELECT sum(m.size) FROM versions v JOIN manifests m ON m.id=v.manifest_id'
```

Sum the reported chunk file lengths and compare them with the database's logical byte count. Use a fresh Compose project and fresh volumes for a comparable run. Physical storage is measured from the operator side and is absent from the REST API.

## Workload and methodology

- The client runs on the Docker host and connects over IPv4 HTTP loopback. Using the numeric address avoids hostname and IPv6 fallback overhead. It creates a test account and reuses one access token. Each request opens a new connection. Authentication setup, object creation, and metadata warm-up are outside the timed phases.
- Each transfer round uploads and downloads the same deterministic 4 MiB payload. The rounds use 1, 10, and 50 client workers, with 4, 10, and 50 uploads and matching downloads. Download timing includes the server verification spool and client SHA-256 verification. Throughput divides aggregate logical MiB by wall time.
- After 20 warm-up metadata requests in each round, the client measures 300 authenticated object GET requests at that concurrency. Percentiles use nearest rank. The workload sends transfer and metadata phases separately.
- A final barrier releases 50 concurrent uploads of the same 64 KiB payload to one empty object with the same initial ETag. The client verifies the winning file outside the race timer.
- This is one run with OS and database caches left intact. Later transfer rounds reuse existing chunks. The measurements do not characterize unique-data throughput, TLS overhead, sustained load, or a remote network. The storage figures count chunk file lengths and exclude PostgreSQL, metadata, filesystem allocation, and temporary spools.

## Observed results

Measured December 9, 2026 on Windows 11 build 26300 with an Intel Core i5-1235U (10 cores, 12 logical processors), 7.69 GiB host RAM, and an SK hynix BC711 NVMe SSD. Docker Desktop 29.10.1 reported 12 CPUs and 3,941,810,176 bytes of VM memory. The server ran in the Compose Linux container on Eclipse Temurin 21.0.13.1 with a 768 MiB maximum heap, 16 transfer slots, PostgreSQL 16.16, and a Docker named storage volume. The client ran on Python 3.10.11 over IPv4 localhost.

| Clients | Uploads / verified downloads | Upload seconds / MiB/s | Download seconds / MiB/s | Metadata p50 / p95 / p99 (ms) |
|---:|---:|---:|---:|---:|
| 1 | 4 / 4 | 1.083616 / 14.77 | 0.760652 / 21.03 | 25.217 / 45.643 / 49.632 |
| 10 | 10 / 10 | 2.148589 / 18.62 | 2.899937 / 13.79 | 94.378 / 164.262 / 341.662 |
| 50 | 50 / 50 | 10.509680 / 19.03 | 10.272299 / 19.47 | 319.618 / 679.754 / 740.944 |

The 50-way update race took 1.122840 s. One request returned 201 and 49 returned 412. All 64 timed downloads and the winning race version passed SHA-256 verification. The 4 MiB payload digest was `d6333166d21dc9dc53e626cfeab9e8b3c8e6173f99568ebbd51446ff74e111a6`.

PostgreSQL recorded 268,500,992 logical version bytes. The storage volume held 2 chunk files totaling 4,259,840 bytes. That saved 264,241,152 payload bytes (98.41%). All timed transfers reused one deterministic dataset, so this ratio describes an intentionally duplicate-heavy workload.
