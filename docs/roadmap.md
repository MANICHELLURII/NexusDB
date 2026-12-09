# Roadmap

1. **M1 — Local object engine.** Implement verified streaming ingest, deduplication, manifest persistence, and restore.
2. **M2 — Local version history.** Add immutable version records with parent links and named references. Establish compare-and-swap semantics for updating a reference and test concurrent writers and restart recovery.
3. **M3 — Networked object access.** Define an idempotent protocol for chunk transfer and manifest retrieval. Measure throughput, retries, and partial failures on one node.
4. **M4 — Replication and repair.** Introduce multiple nodes with explicit consistency guarantees and test network partitions, data loss, and repair.
