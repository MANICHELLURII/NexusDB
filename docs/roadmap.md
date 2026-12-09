# Roadmap

1. **M1 — Local object engine.** Streaming ingest, deduplication, manifests, and verified restore. Tagged `v0.1.0`.
2. **M2 — Local version history.** Immutable parent links, named references, compare-and-swap, historical checkout, diff, and forward rollback. Tagged `v0.2.0`.
3. **M3 — Authenticated single-node service.** PostgreSQL metadata, filesystem payloads, REST version operations, and ownership authorization. Tagged `v0.3.0`.
4. **M4 — Single-node performance and recovery.** Redis caching, request limits, and read-only reconciliation. Tagged `v0.4.0`. [Fresh-connection latency and upload throughput remain open](benchmarks/m4-results.md#open-performance-issues).
5. **M5 — Distributed placement.** Internal storage nodes, consistent hashing, durable placements, and resumable verified migration.
6. **M6 — Replication and repair.** Define replication acknowledgement and read semantics, add durable repair, and test partitions and permanent node loss.
