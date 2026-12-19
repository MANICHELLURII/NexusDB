# NexusDB resume material

NexusDB is a Java 21 engineering prototype for versioned, content-addressed object storage. It combines a transactional PostgreSQL catalog, replicated filesystem payloads, SHA-256 verification and a React management console.

## Resume bullets

- Built a Java 21 content-addressed object store with immutable version history and SHA-256-verified restoration, storing **300 MiB of logical version data in 140 MiB of unique chunks** in a deterministic three-version workload.
- Implemented PostgreSQL-backed optimistic concurrency with conditional head updates and rollback. Verified **542 successful updates and 542 stale-write rejections** across concurrent trials, with zero lost updates observed.
- Built and tested replicated storage with automated repair. During a **30-minute, 100-client** load run, verified **68,009 downloads** by SHA-256. In a separate node-outage exercise, verified **31 degraded reads** and observed repair within **7.60 seconds**.

[Local version benchmark](benchmarks/m2-results.md) · [Sustained-load and failure report](benchmarks/m8-results.md)

## Technical skills

Java 21, Spring Boot, PostgreSQL, SQL transactions, Redis, REST, React, TypeScript, Docker Compose, SHA-256 content addressing, consistent hashing, optimistic concurrency, replication, Prometheus, Grafana, OpenTelemetry, JUnit, Testcontainers, Vitest, Playwright and k6.

## 60-second explanation

I built NexusDB to study how a versioned object store behaves when storage and metadata fail independently. The service splits files into fixed-size chunks, identifies them by SHA-256 and keeps object history in PostgreSQL. Repeated chunks can be reused across versions. Writes require verified replica acknowledgements and use an ETag to conditionally advance the object head. Rollback creates a new version, which preserves the rest of the history. The React console exposes object history and administrator-only cluster health. I ran an isolated 100-client endurance test that verified more than 68,000 downloads and a node failure exercise that verified 31 reads while a peer was down. The load test also exposed dropped work, download errors and slow first failover. I documented those limits and kept the public release blocked.
