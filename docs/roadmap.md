# Roadmap

1. **M1 — Local object engine.** Verified streaming ingest, deduplication, manifest persistence, and restore. Released as `v0.1.0`.
2. **M2 — Local version history.** Immutable version records, parent links, named references, expected-head updates, historical checkout, diff, and forward rollback. Implemented for review.
3. **M3 — Networked object access.** Define an idempotent protocol for chunk transfer and manifest retrieval. Preserve explicit reference conflicts across process and transport boundaries. Measure throughput, retries, and partial failures on one node.
4. **M4 — Replication and repair.** Introduce multiple nodes with explicit consistency guarantees and test network partitions, data loss, and repair.
