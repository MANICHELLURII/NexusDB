# M7 operational validation

## Build and static checks

- The full Windows Maven Wrapper build passed 88 tests while Docker Desktop was healthy, including PostgreSQL, Redis, and storage nodes. JaCoCo reported 78.7% line coverage (2029/2577) and 58.4% branch coverage (666/1140).
- After correcting node logging initialization, the complete build was rerun. Testcontainers could not connect to Docker Desktop, so the server integration class failed during setup. The separately selected final local suite passed all 72 tests. Its lower coverage reflects the omitted integration class.
- SpotBugs reported zero high-priority findings. Source formatting, workflow YAML parsing, Compose configuration validation, dashboard JSON parsing, and Prometheus and Alertmanager configuration validators passed.
- A Maven-generated CycloneDX dependency SBOM contained 121 components. The portable vulnerability scanner download timed out. Hosted GitHub Actions, image scanning, and tagged publication were unavailable for local validation. The workflows are configured and publication remains disabled unless separately dispatched for a tag.
- Grafana's registry tag was checked. The overlay pins 13.3.2 and disables SQL Expressions and automatic plugin preinstallation. Grafana 12.1.0 was excluded after review of vendor advisories. [Grafana security advisory](https://grafana.com/security/security-advisories/cve-2026-27876/)

## Live signals

Two loopback drills used the verified packaged storage-node process, Prometheus 3.5.0, and Alertmanager 0.28.1 on Windows. Prometheus observed usable bytes from the real node. Alertmanager fired 21.3â€“21.5 seconds after process termination and cleared 4.2â€“10.3 seconds after restart. Both alert behavior and the first failed-deletion alert were also checked with synthetic rule tests.

A local OTLP/HTTP receiver captured the coordinator transport and storage-node spans. An isolated catalog fixture drove the production replica worker through real HTTP. The driver verified reconstructed bytes and checked that PUT and GET client spans shared their operation trace with the linked node spans. The node logger emitted the same trace ID in JSON. This drill covered the replica executor and storage protocol. It did not exercise a public Spring request through Jaeger.

The full Compose Grafana dashboard and Jaeger UI drill was blocked. The Grafana image pull exhausted free space on the system drive, and Docker Desktop returned image-store I/O errors. The service terminated unexpectedly on restart. The checksum-pinned Windows fallback timed out after downloading about 7 MiB of its 470 MiB archive. Generated JAR and Maven cache files were moved to D: after hash verification to free system-drive space.

## Recovery

The packaged coordinator reached HTTP startup and emitted its graceful Tomcat shutdown marker. The first Compose drill exposed a readiness check that assumed an HTTP reason phrase. The health command now checks the numeric status. Fresh deployment, coordinated backup and restore, and post-restore historical hashes could not be verified after Docker Desktop failed. A local archive fixture verified SHA-256 hashing and traversal rejection in the backup utility. This is only a file-validation check.

The [deployment guide](deployment.md) and [recovery runbook](recovery.md) describe the remaining live drills.

## Recovery follow-up — December 9, 2026

Docker Desktop's Linux backend was stopped and its Engine pipe was absent. C: had about 148 MiB free at inspection and D: had about 117 GiB free. The earlier image unpack filled C:. Docker's VM log then recorded containerd ingest and Bolt metadata I/O failures, followed by WSL loop-device read errors. The logs establish disk exhaustion as the trigger. They do not establish permanent filesystem corruption.

With approval, both stopped VHDX files were copied to D: and verified against the originals with SHA-256. The backup and checksum manifest are in the separate offline backup directory. Docker Desktop's official CLI subsequently started Engine 29.10.1. Compose 5.8.1, existing images, and existing PostgreSQL and node volumes were visible. The disk remains on C:. The Windows control tool could not open Settings, and the supported move awaits a manual Desktop settings change. No reset, unregister, prune, or volume deletion was performed.

The first recovered build passed all 16 server integration tests. The large-file local test exhausted C: because JUnit's temporary directory was still there. After redirecting temporary files to D: and applying dependency patches, the next full run executed 88 tests with one error in the maintenance GC scenario. Its internal node health request timed out. A separate JaCoCo report from that run measured 76.3% line coverage (1969/2580) and 54.8% branch coverage (625/1140). These figures come from a run that did not pass.

The patched JAR and SHA-256 release checksum were generated locally without tagging or publishing. The final container archive remains unverified. Grafana and the coordinated restore are still pending. The verified Desktop VHDX copy is an environment-preservation backup and does not validate the application restore procedure.

### Advisory results

The initial OSV scan queried 121 Maven components and identified 27 unique advisories. Compatible patch updates moved Jackson to 2.21.7, Netty to 4.1.137.Final, Tomcat to 10.1.59, and PostgreSQL JDBC to 42.7.12. Rescanning the updated 121-component SBOM returned five advisories, including three moderate findings and two critical Spring MVC findings. Neither affected feature is configured by NexusDB. The public 6.2 line had no patched artifact available in Maven Central at verification. The advisory records list a fix in 7.0.9. These remain dependency-policy blockers. [Spring SSE fragment advisory](https://github.com/advisories/GHSA-j9f9-w8pj-32f8) · [Spring XSLT view advisory](https://github.com/advisories/GHSA-pc63-qcmh-9cmg)

Trivy 0.69.3 scanned remote images without writing layers to Docker's C: image store. Finding counts are package and target rows and can include multiple rows for one CVE.

| Image | High | Critical |
|---|---:|---:|
| PostgreSQL 16 Alpine | 25 | 1 |
| Redis 7.4 Alpine | 7 | 0 |
| Jaeger 2.8.0 | 86 | 4 |
| Prometheus 3.5.0 | 106 | 4 |
| Grafana 13.3.2 | 23 | 0 |
| Alertmanager 0.28.1 | 95 | 2 |

The critical rows include OpenSSL package findings in Jaeger, a gRPC dependency finding in Jaeger and Prometheus, and a Go standard-library finding in PostgreSQL's image and the monitoring images. These are scanner results for the tested image manifests. The release gate remains open pending updated images, vulnerability triage, and a scan of the final NexusDB image.

## Recovery follow-up — December 10, 2026

C: had 1.26 GiB free at recheck. Docker's data image was still on C:. Docker Desktop started through its official CLI, and Engine 29.10.1 responded. With temporary files and build output on D:, the patched Java 21 Maven Wrapper clean verify passed all 88 tests, including 16 server integration tests. Final JaCoCo coverage was 78.72% line (2031/2580) and 58.51% branch (667/1140).

The Compose drill confirmed graceful coordinator shutdown and readiness after restart. The backup utility sealed the PostgreSQL dump and all four storage archives. Restoration into fresh PostgreSQL and storage volumes recovered the current object head and returned both expected SHA-256 values.

| Version | Verified SHA-256 |
|---|---|
| Historical | 0c4b0e1af0970d922beee44c5923e7bdc9d6355484da5d87365fcca1e37e3c34 |
| Current | 7851bc5ab3918164e5a063769730aaf721450459c0f62ca908640f54451cfeaa |

The patched JAR was also layered onto the cached non-root NexusDB runtime and exported as a checksummed Docker archive. This rehearsal used the final patched build without rebuilding the full multi-stage release Dockerfile. The archive and its checksum are on D:. No image or JAR was published.

Trivy scanned the exported runtime rehearsal archive with both OS and Java advisory databases. It reported three high Ubuntu package rows for CVE-2026-136270 in libc-bin, libc6, and locales. The cached runtime contained 2.35-0ubuntu3.18 and the scan lists 2.35-0ubuntu3.19 as the fix. It also confirmed the two critical Spring MVC advisories in the packaged JAR (CVE-2026-47884 and CVE-2026-47890). Updating and scanning the full release runtime remains blocked by C: headroom. No findings were suppressed.

The original cached Jaeger 2.8.0 image reported an executable format error even though Docker reported linux/amd64. The upstream Jaeger 2.23.0 amd64 replacement passed its version check in a read-only non-root container and is pinned in the observability Compose overlay.

The Jaeger 2.23.0 replacement scan reported 13 high and zero critical findings, compared with 86 high and four critical rows for 2.8.0. The Grafana 13.3.2 scan reported 23 high and zero critical rows, and Alertmanager 0.28.1 reported 95 high and two critical rows. These image findings remain release blockers until the affected packages are updated or the findings are individually triaged.

The live monitoring drill passed after adding an ingress network to the four monitoring services. Docker Desktop had refused the published loopback connections while those services were attached only to the internal network. The coordinator and nodes still expose metrics to Prometheus over the private operations network.

Verified Grafana 13.3.2 on Windows with the project dashboard and a live Prometheus coordinator query through Grafana's datasource proxy. Grafana ran from D: using the repository provisioning with the datasource URL set to the published loopback Prometheus port. The Grafana container itself was not pulled. Jaeger 2.23.0 ran in Compose and returned four spans for an actual upload, including storage-node spans linked to the coordinator's PUT spans. The disposable deployments were stopped without removing their volumes.

## Final security closure follow-up

The open-source Spring remediation, supported Docker Desktop move, exact release-image scan, remaining supporting-image CVEs, and release blockers are recorded in the [M7 security closure report](m7-security-closure.md).
