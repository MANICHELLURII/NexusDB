# ADR 0001 — Atomic publication for the local store

Status accepted for M1.

A chunk, manifest, or restore is written to a temporary file in its final directory and forced to disk before publication. The adapter then creates a hard link at the final path. After the link succeeds, it removes the temporary name. The final name becomes visible with complete bytes in one filesystem operation on supported filesystems. When another writer wins the race for a chunk name, the losing writer verifies the existing content. A corrupt object causes the operation to fail and remains available for diagnosis. Manifest and restore name collisions fail with the existing entry intact.

Java's atomic-move option leaves behavior for existing destinations provider-dependent. A no-clobber hard link gives writers a single operation with the required collision behavior. A preflight existence check alone would leave a race. This design requires hard links, as provided by NTFS and common Linux local filesystems. A filesystem that rejects hard-link creation fails publication and the staging file is cleaned up if the provider allows deletion.

The design favors simple local concurrency over portability to every filesystem. Flushing a file does not establish that its directory entries survive power loss. There is no recovery journal or online cleanup protocol in M1. Directory ownership and stable path components are prerequisites. The protocol coordinates cooperating writers and does not defend against another local actor with write access to storage directories.
