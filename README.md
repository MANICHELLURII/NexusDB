# NexusDB

NexusDB M1 is a local content-addressable object storage engine for Java 21. It streams files into fixed-size chunks, stores identical chunks once, and persists ordered manifests for verified reconstruction across process restarts.

## Build and run

Run these commands in PowerShell with JDK 21 and `JAVA_HOME` configured.

```powershell
.\mvnw.cmd --batch-mode clean verify
java -jar target/nexusdb-0.1.0-SNAPSHOT.jar demo target
```

On Linux, use `sh mvnw --batch-mode clean verify` and the same Java command. The Wrapper downloads Maven on first use. The demo creates a fresh directory under the supplied parent, ingests two eight-byte files with one shared four-byte chunk, and verifies both restored files. The byte counts use chunk file lengths and exclude manifests, sources, restored files, and filesystem allocation overhead. The Windows verification run measured 16 logical bytes and 12 unique chunk bytes, saving 4 bytes (25%). Both restored files matched their originals byte for byte and by SHA-256.

Use separate invocations to store and restore your own file.

```powershell
java -jar target/nexusdb-0.1.0-SNAPSHOT.jar put storage .\sample.bin
java -jar target/nexusdb-0.1.0-SNAPSHOT.jar get storage 'printed-manifest-uuid' .\restored.bin
```

Replace the UUID placeholder with the ID printed by `put`. An optional final `put` argument sets the chunk size in bytes. The default is 4 MiB. Restore requires an unused destination in an existing directory and fails if that name is already occupied. Storage and restores require hard-link support on the destination filesystem. Chunk sizes range from 1 byte to 16 MiB, and each manifest can reference up to 65,536 chunks.

## Reproduce the M1 benchmark

Build the project first. From PowerShell at the repository root, run the harness for all five scenarios.

```powershell
New-Item -ItemType Directory -Force target/benchmarks/classes | Out-Null
javac -cp target/classes -d target/benchmarks/classes benchmarks/M1Benchmark.java
foreach ($case in 'A','B','C','D','E') {
    $heap = if ($case -eq 'E') { '64m' } else { '256m' }
    java "-Xms$heap" "-Xmx$heap" -cp 'target/classes;target/benchmarks/classes' M1Benchmark $case target/benchmarks |
        Tee-Object -FilePath "target/benchmarks/$case.txt"
    if ($LASTEXITCODE -ne 0) { throw "Benchmark $case failed" }
}
```

On Linux, run the equivalent commands from the repository root.

```sh
mkdir -p target/benchmarks/classes
javac -cp target/classes -d target/benchmarks/classes benchmarks/M1Benchmark.java || exit 1
for case_id in A B C D E; do
    heap=256m
    if [ "$case_id" = E ]; then heap=64m; fi
    java "-Xms$heap" "-Xmx$heap" -cp target/classes:target/benchmarks/classes \
        M1Benchmark "$case_id" target/benchmarks > "target/benchmarks/$case_id.txt" || exit 1
    cat "target/benchmarks/$case_id.txt"
done
```

Allow at least 2 GiB of free space on a filesystem that supports hard links. Each invocation deletes its working dataset when it exits normally. The commands retain raw reports under the ignored `target/` directory.

The recorded Windows run stored 200 MiB of identical input in 100 MiB of chunk payload. Replacing five aligned chunks raised unique payload to 120 MiB. Four concurrent ingests of identical 100 MiB files stored one 100 MiB copy at 180.98 MiB/s aggregate logical ingest throughput. A 512 MiB file completed ingest and verified restore with a 64 MiB JVM heap.

See the [benchmark results and methodology](docs/benchmarks/m1-results.md).

- [Architecture and on-disk format](docs/architecture.md)
- [Publication decision](docs/adr/0001-atomic-local-publication.md)
- [Roadmap](docs/roadmap.md)
- [Learning notes](docs/learning-notes.md)
