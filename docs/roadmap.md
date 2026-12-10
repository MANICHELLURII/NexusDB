# Roadmap

1. **M1 â€” Local object engine.** Streaming ingest, deduplication, manifests, and verified restore. Tagged `v0.1.0`.
2. **M2 â€” Local version history.** Immutable parent links, named references, compare-and-swap, historical checkout, diff, and forward rollback. Tagged `v0.2.0`.
3. **M3 â€” Authenticated single-node service.** PostgreSQL metadata, filesystem payloads, REST version operations, and ownership authorization. Tagged `v0.3.0`.
4. **M4 â€” Single-node performance and recovery.** Redis caching, request limits, and read-only reconciliation. Tagged `v0.4.0`. [Fresh-connection latency and upload throughput remain open](benchmarks/m4-results.md#open-performance-issues).
5. **M5 â€” Distributed placement.** Internal storage nodes, consistent hashing, durable placements, and resumable verified migration. Tagged `v0.5.0`.
6. **M6 â€” Replication and repair.** Verified replicas and write acknowledgements, read failover, durable repair and fenced garbage collection. Tagged \`v0.6.0\`.
7. **M7 â€” Availability and operations.** Define coordinator and metadata availability, restore drills, durable operational controls, and multi-host measurements.
