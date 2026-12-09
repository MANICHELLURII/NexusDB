# NexusDB M1 benchmark results

Measured on December 9, 2026 on Windows 11 Home Single Language x64, build 26300, with Oracle JDK 21.0.2+13-LTS-58. The host reported an Intel Core i5-1235U (10 cores, 12 logical processors), 8,259,358,720 bytes of physical RAM (7.69 GiB), and an SK hynix BC711 NVMe SSD. Input files, storage, and outputs were on the same NTFS C: volume.

## Functional validation

The offline Maven Wrapper clean verify build passed 46 JUnit cases, including three independent Java publishers, a 40 MiB round trip in a child JVM with a 24 MiB maximum heap, manifest corruption and truncation, interrupted reconstruction, destination collision, and unsupported hard links.

The benchmark independently checked every restored file against the source and manifest SHA-256 values and asserted the expected number of unique chunk bytes per scenario. All 11 restores verified, including the 512 MiB case with a 64 MiB maximum heap. Timing excludes those independent hash checks. The engine's own integrity checks are included in timing.

## Measurements

All cases used 4,194,304-byte chunks. Throughput is logical MiB per second. Heap is the configured initial and maximum Java heap. Logical bytes divided by unique chunk bytes gives the deduplication ratio. Savings is the fraction of logical bytes eliminated.

| Case | Dataset | Logical bytes | Unique chunk bytes | Ratio | Savings | Ingest time / MiB/s | Restore time / MiB/s | Ingest / restore workers | JVM heap | Verified files |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| A | Two identical 100 MiB files | 209715200 | 104857600 | 2.0000× | 50% | 3.166458 s / 63.16 | 3.273103 s / 61.10 | 1 / 1 | 256 MiB | 2 |
| B | Two 100 MiB files, five aligned chunks replaced | 209715200 | 125829120 | 1.6667× | 40% | 2.871611 s / 69.65 | 2.485262 s / 80.47 | 1 / 1 | 256 MiB | 2 |
| C | Two distinct 100 MiB files | 209715200 | 209715200 | 1.0000× | 0% | 3.400704 s / 58.81 | 2.606166 s / 76.74 | 1 / 1 | 256 MiB | 2 |
| D | Four concurrent ingests of identical 100 MiB files | 419430400 | 104857600 | 4.0000× | 75% | 2.210214 s / 180.98 | 5.896514 s / 67.84 | 4 / 1 | 256 MiB | 4 |
| E | One 512 MiB file | 536870912 | 536870912 | 1.0000× | 0% | 9.027811 s / 56.71 | 7.772593 s / 65.87 | 1 / 1 | 64 MiB | 1 |

Verified SHA-256 values by input, in source order. The D row uses the baseline hash four times.

| Cases | Input | SHA-256 |
|---|---|---|
| A, B, C, D | Baseline 100 MiB | `4b00d9a334e930acbe618ee4748f46e68e3e84f5f7b681df8f46bc4803e1f875` |
| B | Five aligned replacements | `28278f148efc83b55a8737a7f368901c50be5a940a65bf904bf5d0d97ceb5e90` |
| C | Distinct 100 MiB | `89a0b275428588cb17f5bccc8eabb369bb286c5a45cbddfe0fd67843d09ef9fe` |
| E | 512 MiB | `a429f048c14b61c01b0f868d2e2a4e8968743c27c3a6f78b6538708413a6af16` |

## Methodology and limitations

- Build with the Maven Wrapper and follow the [reproduction commands](../../README.md#reproduce-the-m1-benchmark). The [harness](../../benchmarks/M1Benchmark.java) generates deterministic pseudo-random data one buffer at a time. B replaces zero-based chunk positions 0, 5, 10, 15, and 20. C replaces all 25 positions. D starts four in-JVM writers behind a common gate. The independent-JVM concurrency test belongs to functional validation.
- Each scenario runs in a fresh JVM. It first runs an untimed two-file, 16 MiB per file warm-up that exercises ingest, duplicate publication, verification, and restore. The measured scenario uses a new store. There is one timed observation per scenario. No attempt was made to stabilize JIT compilation, repeat trials, or calculate latency percentiles.
- Ingest timings include reading and hashing sources, verifying existing chunks, writing and flushing new chunks and manifests, and publication. Restore timings include manifest loading, chunk and whole-file integrity checks, writing and flushing outputs, and publication. Dataset generation, worker setup, byte counting, the independent digest checks, and cleanup are excluded. Restore uses one worker in every case. Fresh adapter instances load manifests from storage.
- Dataset creation immediately precedes ingest and restore follows ingest. The OS page cache was left intact. CPU scheduling, SSD caching, and antivirus activity can affect timings. These are local observations, with no cold-cache or sustained throughput claim. D has a different workload from A and does not establish a four-writer speedup.
- Unique bytes sum stored chunk file lengths. Manifests, filesystem allocation and metadata, source datasets, and reconstructed files are excluded. The heap limits describe Java heap only. Native memory and OS file cache were not measured. No power-loss test was performed.
