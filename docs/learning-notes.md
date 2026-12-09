# Learning notes

- **Content addressing and idempotency.** Trace how a SHA-256 key lets concurrent clients agree on the same immutable chunk without allocating a coordinated identifier.
- **Chunk boundaries.** Compare fixed-size and content-defined chunking. Insert one byte at the beginning of a sample and inspect how many chunks remain reusable.
- **Atomicity and durability.** Distinguish namespace publication, forced file data, directory synchronization, and transaction recovery. Trace a crash before and after publication.
- **Binary formats and schema evolution.** Decode a manifest from its bytes. Design a second version that can coexist with the original format.
- **Integrity and failure injection.** Alter a chunk, remove a chunk, and reverse references in a manifest. Identify which verification stage detects each failure.
- **Measurement.** Report logical bytes, unique chunk file lengths, allocated disk space, and metadata separately. Benchmark throughput and memory independently of deduplication savings.
