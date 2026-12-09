# Roadmap

1. **M1 — Local object engine.** Streaming ingest, deduplication, manifests, and verified restore. Tagged `v0.1.0`.
2. **M2 — Local version history.** Immutable parent links, named references, compare-and-swap, historical checkout, diff, and forward rollback. Tagged `v0.2.0`.
3. **M3 — Authenticated single-node service.** PostgreSQL metadata, filesystem payloads, REST version operations, ownership authorization, and measured local API workloads.
4. **M4 — Single-node performance and recovery.** Profile metadata, add Redis caching and request limits, and verify read-only reconciliation.
5. **M5 — Replication and repair.** Define multi-node consistency and recovery, then test partitions, data loss, and repair.
