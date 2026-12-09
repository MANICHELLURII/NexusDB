# ADR 0002 — Local version records and compare-and-swap references

Status accepted for M2.

A version holds one manifest ID and at most one parent version ID. The current named reference is the root for history traversal. Checkout, diff and rollback accept versions reachable from that object's reference. Rollback appends a record with the current head as parent and the selected historical manifest as content. Existing records and manifests remain immutable.

Writers take a JVM lock stripe keyed by name, then an exclusive OS file lock on a stable per-object lock file. Keeping the lock file in place prevents cooperating processes from locking different filesystem objects for the same name. A stripe collision can serialize unrelated objects within one JVM. The reference is reread under the OS lock. A mismatched expected parent produces a conflict carrying both expected and actual IDs. Commit ingestion runs outside the lock and the preflight check only avoids work for already-stale requests.

After the check, the writer forces and publishes the immutable version using the M1 hard-link protocol. It then writes and forces a temporary reference and requests atomic replacement with Java NIO. A provider that cannot atomically replace the existing reference causes the update to fail. No fallback rewrites a reference in place. Readers open the reference once and can see either complete pointer. History uses the observed pointer as its snapshot and follows immutable records.

A failure before replacing the reference leaves the previous history reachable. A version published before that failure becomes an orphan. A conflict after ingest can also leave unreferenced manifests and chunks. No automatic reclamation runs in M2. Ordinary unwinding closes locks and removes staging files. Process exit releases OS locks on supported filesystems. Interruptible waits and a check before the atomic move allow early cancellation. Cancellation or an I/O error racing with publication can leave a successful update visible. Reread the head before retrying an uncertain result.

The design targets local filesystems and cooperating writers. It requires hard links, file locks, and atomic replacement on the store filesystem. File data is forced but directory entries are not explicitly synced. Atomic visibility provides no guarantee that both record and reference survive power loss, or that they survive in publication order. A dangling pointer is reported as an integrity failure.
