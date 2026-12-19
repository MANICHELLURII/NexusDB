# M2 local version benchmarks


Build the project, then run from the repository root. The demo retains its dataset and outputs under the ignored `target/benchmarks/` directory and needs about 1 GiB of free space.

```powershell
New-Item -ItemType Directory -Force target/benchmarks/classes | Out-Null
javac -cp target/classes -d target/benchmarks/classes benchmarks/M2Demo.java
java -Xms256m -Xmx256m -cp 'target/classes;target/benchmarks/classes' M2Demo target/benchmarks
```

On Linux, create the classes directory with `mkdir -p target/benchmarks/classes` and use `target/classes:target/benchmarks/classes` as the Java classpath. The demo writes three deterministic 100 MiB revisions, replacing five aligned 4 MiB chunks in each successor. It checks out all three revisions, rolls back to the baseline, and verifies the four output hashes. Timings use one local invocation with no explicit warm-up, and exclude dataset creation and the independent hash checks.

On Windows 11 with Java 21.0.2, NTFS on NVMe, and a 256 MiB JVM heap, three revisions stored **300 MiB logical in 140 MiB of unique chunk data**, saving 53.33%. After rollback the history accounted for 400 MiB logical with the same 140 MiB of chunks, saving 65%. These counts exclude metadata, inputs, restore outputs, and filesystem allocation overhead.

| Timed operation | Observed latency |
|---|---:|
| Commits 1Ã¢â‚¬â€œ3 | 1,665.939 / 1,177.688 / 1,062.099 ms |
| Head / history / diff | 3.008 / 6.285 / 36.131 ms |
| Checkouts 1Ã¢â‚¬â€œ3 | 1,030.952 / 1,263.096 / 874.210 ms |
| Rollback / rollback checkout | 43.298 / 1,112.927 ms |

All four restored hashes matched. The second-to-third diff showed 20 reused and five changed positions. These are single-run observations with the OS cache left intact.

See the [reference publication ADR](../adr/0002-local-version-references.md) for locking and crash limitations.
