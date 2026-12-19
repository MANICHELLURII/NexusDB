# Learning notes

- **Content addressing and idempotency.** Trace how a SHA-256 key lets concurrent clients agree on the same immutable chunk without allocating a coordinated identifier.
- **Chunk boundaries.** Compare fixed-size and content-defined chunking. Insert one byte at the beginning of a sample and inspect how many chunks remain reusable.
- **Atomicity and durability.** Distinguish namespace publication, forced file data, directory synchronization, and transaction recovery. Trace a crash before and after publication.
- **Binary formats and schema evolution.** Decode a manifest from its bytes. Design a second version that can coexist with the original format.
- **Integrity and failure injection.** Alter a chunk, remove a chunk, and reverse references in a manifest. Identify which verification stage detects each failure.
- **Measurement.** Report logical bytes, unique chunk file lengths, allocated disk space, and metadata separately. Benchmark throughput and memory independently of deduplication savings.

## M2 local versions

- **Optimistic concurrency.** Have two writers observe one head and race a commit. Trace how the lock and the second expected-head check prevent a lost update.
- **Immutable history.** Compare the parent and manifest IDs of a rollback version to see how it reuses historical bytes while recording a new event.
- **Publication ordering.** Inject a reference-write failure after the record is published. Inspect the orphan and identify which objects an eventual reachability-based collector would need to retain.
- **Process boundaries.** Compare a JVM lock with an OS file lock. Explain why deleting the lock file during normal operation can break coordination.

## M3 single-node service

- **Transactions and conditional updates.** Trace two updates with the same If-Match header through PostgreSQL row locking and predicate re-evaluation.
- **Database and filesystem consistency.** Compare a rejected upload, a database rollback, and a missing committed chunk. Identify which recovery actions require a matched metadata and payload backup.
- **Resource-level authorization.** Compare authentication, ownership lookup, and the write-time authorization predicate. Check which errors can leak resource existence.
- **Streaming and latency.** Measure the trade-off between streaming an unverified download and verifying a disk spool before sending success. Compare throughput to high-percentile metadata latency under concurrent traffic.

## M4 performance and recovery

- **Attribution.** Compare PostgreSQL execution time with server and client timing. Repeat requests using fresh and reused connections. Avoid inferring an index problem from end-to-end percentiles.
- **Cache consistency.** Pause a loader after the authorization snapshot, commit a new version, then release the old loader. Trace which cache key any subsequent reader can use.
- **Backpressure.** Compare admission limits, rate limits, connection limits and transaction lock contention. Measure rejected requests alongside successful latency.
- **Reconciliation.** Trace an upload that has published one chunk while its transaction is still open. Explain why an unreferenced file cannot be safely deleted from a live scan.

## M5 distributed placement

- **Token distribution.** Compare physical and virtual nodes using the same input digests. Calculate standard deviation and the maximum deviation from equal shares.
- **Placement and topology.** Follow a read before and after adding a node. Identify why membership alone cannot prove where an existing payload resides.
- **Migration crashes.** Pause before copy, after target verification, and after placement update. Determine which copy a reader uses and how the pending job resumes.
- **Availability.** Stop the only authoritative node for a chunk. Compare the retryable error with a missing payload on a reachable node. Design the replication and repair policy needed for M6.

## M6 reliability

- **Write acknowledgements.** Trace a partial replica write followed by a failed head update. Identify which facts PostgreSQL can assert and which describe remote state observed earlier.
- **Read failover.** Corrupt the preferred replica and compare the verified read with complete replica loss. Analyze why a partial stream must be discarded before switching copies.
- **Lease fencing.** Expire a repair lease while its worker is copying data. Determine why the stale worker cannot publish a location even after it finishes.
- **Garbage collection.** Use all historical versions as roots. Recheck a candidate after a version adds a reference, and compare database fencing with node write blocking.

## M7 operational hardening

- **Instrumentation boundaries.** Compare bounded route labels with per-object IDs. Follow an upload from its correlation ID through the replica worker pool and into node spans.
- **Alert lifecycle.** Stop one node, record alert hold time and repair progress, then confirm the alert clears once scraping resumes.
- **Backup integrity.** Restore the matching database and node volumes in a new deployment. Check independent hashes for historical versions before opening traffic.
- **Privileges.** Demote an administrator while an access token is still valid and confirm the old token loses its authority.

## M8 performance engineering

- **Failure timing.** Delay response headers, then compare that result with a stalled response body. A soft timeout can reroute a read without declaring the first copy unhealthy.
- **Database round trips.** Compare an indexed query's execution time with end-to-end latency. Inspect the number of calls independently of the time needed to execute each one.
- **Load accounting.** Separate successful payload throughput from rejected traffic and capture client and server resource consumption. Closed-loop load on a single host makes the generator and the services compete for resources.
