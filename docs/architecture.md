# M1 architecture

The Spring Boot CLI wires the JDK-only engine to local storage adapters. The engine accepts a chunk store and a manifest store through interfaces. Ingest reads one fixed-size chunk at a time, updates a rolling whole-file SHA-256 digest, and publishes the manifest after all chunk writes succeed. Payload memory scales with chunk size and concurrent writers. Manifest memory scales with the number of chunk references.

```text
store/
  chunks/ab/cd/<64 lowercase hex characters>
  manifests/<UUID>.nxm
```

Chunks are immutable through the API. An existing chunk is verified using the size and digest from one opened file. Paths are derived from a strict SHA-256 identifier or a Java UUID. Reads request no-follow behavior on the final component. Store and output directories and their ancestors must be controlled by the caller. M1 does not provide containment against a local actor who can replace ancestor directories, create aliases, or edit store data directly. Keep output outside the store.

Chunk sizes range from 1 byte through 16 MiB, with a 4 MiB default. Each manifest is capped at 65,536 references. The default chunk size supports up to 256 GiB per file, and smaller chunk sizes reduce that limit. Ingest rejects an excess reference before publishing that chunk. The reference and chunk limits keep size arithmetic within a signed 64-bit integer.

## Manifest version 1

Each manifest is written using Java DataOutputStream. Integers use big-endian encoding. A UTF field begins with a two-byte unsigned byte count followed by Java modified UTF-8. Filenames are metadata and have the format's 65,535-byte encoded limit.

| Field | Encoding |
|---|---|
| Magic and version | Four ASCII bytes, NXM1 |
| Manifest ID | Two 64-bit UUID halves, most significant first |
| Original filename | UTF field |
| Original file size | 64-bit byte count |
| Creation timestamp | 64-bit Unix epoch second and 32-bit nanosecond adjustment |
| Whole-file SHA-256 | UTF field containing 64 lowercase hex characters |
| Reference count | 32-bit count |
| Ordered references | Repeated UTF hash field followed by a 32-bit positive chunk size |

An empty file has zero references and the SHA-256 of an empty stream. Array order and repeated hashes are preserved. Before allocating reference storage, the loader checks the count and plausible logical size, then matches the exact remaining encoded byte length against the count using the opened file handle. It verifies the embedded UUID, validates filename bounds and encoding, requires fixed-length lowercase hashes, checks chunk sizes and their sum, and checks for trailing data again after reading. The UUID identifies an ingest event. Re-ingesting the same file can create another manifest while reusing chunk objects.

## Failure behavior

Reconstruction streams each chunk into a same-directory staging file while verifying its length and hash. It verifies the whole-file size and hash before forcing and publishing the staged file with a hard link. The final name must be absent. Concurrent restores to one name can publish at most one result. An existing file, integrity failure, or interruption detected before publication leaves the destination intact. Cancellation that races with the publication operation can arrive after a valid result is visible.

Ordinary failures remove staging files. Process termination or cleanup failure can leave temporary files. A cleanup error after successful publication can make the call report an error even though the complete destination is visible. Failed ingests can leave published chunks with no manifest. M1 has no garbage collection. Directory entries are not explicitly synced, so atomic visibility and restart recovery after normal shutdown do not guarantee power-loss durability. Sources should remain stable during ingest. SHA-256 checks detect corruption against recorded hashes. A writer with access to the entire store can alter both the data and its metadata.

See the [publication ADR](adr/0001-atomic-local-publication.md) for filesystem assumptions.
