# ADR 0003 — PostgreSQL metadata authority and filesystem payloads

Status accepted for M3.

Local mode continues to use binary manifests, version records, and file-locked references. Server mode uses PostgreSQL as its only metadata authority. An atomic marker binds a storage root to local mode or a PostgreSQL store UUID. Server mode rejects an unmarked root with legacy local metadata. Run the two modes on separate roots. The database and its assigned filesystem volume form one backup and restore unit. There is no automatic CLI-to-server import.

Server mode streams uploads to the immutable M1 chunk store outside the database transaction. The upload limit applies to both declared and actual bytes. A short PostgreSQL transaction conditionally updates the object head and generation with the expected UUID, using null-safe comparison. The head foreign key is deferred until transaction commit. The transaction also inserts the manifest, ordered references, and version. A failure rolls back all metadata including the head. Rollback reuses an existing manifest in a new version row. Parent and head references are constrained to the same object.

Two requests can stage chunks before one loses the head update. Rejected or interrupted uploads and database failures can leave files with no committed references. M3 leaves these files in place because another transaction may still need them. Back up the database and filesystem at a coordinated point with writers quiesced. They do not participate in one crash-atomic transaction. If a restored database points to a missing or damaged chunk, verification fails. Reconcile against a matched backup before resuming writes.

Downloads reconstruct into a temporary disk file and verify chunk hashes, lengths, and the whole-file digest before starting a successful response. This allows bounded heap use and preserves integrity reporting at the cost of a disk spool and extra I/O. Ordinary requests remove their spool files. Process termination can leave a spool file. A configured semaphore limits simultaneous transfers per application instance.

The authority marker protects cooperating M3 processes. Keep this marker and the storage directory under administrator control. A pre-M3 binary that bypasses the protocol must never access a server volume. The marker associates a root with a database identity. Operators must keep that database paired with its original volume or a coordinated backup.

The API omits chunk addresses and storage accounting. Shared physical deduplication is not designed to equalize request timing across owners. Account or object quotas, rate limiting, token revocation, and automated recovery are outside M3.
