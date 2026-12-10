# M7 security closure

## Spring upgrade and advisory applicability

Spring Boot 3.5.16 managed Spring Framework 6.2.19. Both advisory fixes are available on the 6.2 line in 6.2.20 through Spring Enterprise. The open-source fix is 7.0.9. NexusDB now uses Spring Boot 4.1.3 and its managed Spring Framework 7.0.11 without an independent Framework override. The migration uses the corresponding Spring MVC, Flyway and test starters, Jackson 3, and Boot-managed Testcontainers 2. [Spring Enterprise 6.2.20](https://enterprise.spring.io/projects/spring-framework/6.2.20/) · [Boot 4.1 system requirements](https://docs.spring.io/spring-boot/4.1/system-requirements.html)

- CVE-2026-47884 requires XSLT view rendering with a catch-all mapping and an implicit view name. NexusDB exposes REST endpoints and has no XSLT view configuration. Spring rates it medium. The prior package scanners rated it critical. [Spring advisory](https://spring.io/security/cve-2026-47884/)
- CVE-2026-47890 requires server-sent view fragments containing attacker-controlled data that is streamed to other users. NexusDB uses binary object streams and JSON responses without SSE view fragments. Spring rates it low. The prior package scanners rated it critical. [Spring advisory](https://spring.io/security/cve-2026-47890/)
- CVE-2026-136270 is a local glibc privilege escalation involving a privileged secure-execution program. The previous rehearsal had glibc 2.35-0ubuntu3.18. The release Dockerfile requires 2.35-0ubuntu3.19 or newer while retaining the non-root runtime user. [Ubuntu security notice](https://ubuntu.com/security/notices/USN-9730-1)

OSV reported 27 unique advisories before the first patches and five after those patches. It reported zero across 148 Maven components after the Boot 4 migration.

## Supporting images

Counts are high and critical package or binary rows. A single CVE can appear under several packages or binaries. All rows stay visible in the release decision.

| Image | Previous high / critical | Current high / critical |
|---|---:|---:|
| PostgreSQL 16.16 Alpine | 25 / 1 | 25 / 1 |
| Redis 7.4.12 Alpine | 7 / 0 | 7 / 0 |
| Prometheus 3.16.0 | 106 / 4 | 2 / 0 |
| Alertmanager 0.35.1 | 95 / 2 | 2 / 0 |
| Grafana 13.4.0 | 23 / 0 | 9 / 0 |
| Jaeger 2.23.0 | 13 / 0 | 13 / 0 |

### Applicability and patch requirements

- PostgreSQL’s remaining critical row, CVE-2025-68121, is in the Go standard library compiled into the bundled gosu privilege-drop helper. The flaw requires TLS session resumption after trust roots change. NexusDB’s PostgreSQL entrypoint uses gosu for process privilege changes. The scanner did not establish a reachable TLS call path in gosu. A patched upstream helper must be rebuilt with a fixed Go release. [Go advisory](https://pkg.go.dev/vuln/GO-2026-4337)
- Prometheus, Alertmanager and Jaeger report CVE-2026-78661. It requires parsing untrusted HTML with the affected Go parser. Rebuilt binaries need golang.org/x/net 0.62.0 or newer. The development endpoints are bound to loopback, which limits external access. Library reachability is still unverified. [Red Hat advisory](https://access.redhat.com/security/cve/cve-2026-78661)
- The Redis and Grafana OpenSSL package rows involve QUIC connection or stream handling. The development configuration does not expose a QUIC service. The BusyBox row concerns its HTTP daemon, which the project does not enable. Patched upstream base packages are still required. [OpenSSL advisories](https://www.openssl-library.org/news/timeline/) · [BusyBox advisory](https://www.suse.com/security/cve/CVE-2026-140044.html)
- Grafana bundles Tempo components. CVE-2026-21728 requires a vulnerable Tempo query service and CVE-2026-28377 requires its configuration endpoint with S3 SSE-C. This deployment uses Jaeger and has no Tempo backend or S3 SSE-C. The Grafana image still contains the reported code. [Tempo query advisory](https://grafana.com/security/security-advisories/cve-2026-21728/) · [Tempo S3 advisory](https://grafana.com/security/security-advisories/cve-2026-28377/)
- Jaeger also contains an OpenTelemetry Collector gRPC decoder advisory, which requires access to a receiver using the affected decompression path. The collector is on the private operations network and the app sends OTLP/HTTP. Its Alpine OS rows require use of affected HTTP-daemon, QUIC, regex, or gzip code. A vendor rebuild with patched Collector and OS packages is still required. [Collector advisory](https://github.com/advisories/GHSA-vf52-ppm4-c35w)

### Exact scanner inventory

Fix versions below refer to the affected component. A component fix is not evidence that the container vendor has published an updated image.

#### PostgreSQL 16.16 Alpine

| Advisory | Severity | Component and installed version | Fix reported by scanner |
|---|---|---|---|
| [CVE-2025-61726](https://avd.aquasec.com/nvd/cve-2025-61726) | HIGH | stdlib v1.24.6 | 1.24.12, 1.25.6 |
| [CVE-2025-61729](https://avd.aquasec.com/nvd/cve-2025-61729) | HIGH | stdlib v1.24.6 | 1.24.11, 1.25.5 |
| [CVE-2025-68121](https://avd.aquasec.com/nvd/cve-2025-68121) | CRITICAL | stdlib v1.24.6 | 1.24.13, 1.25.7, 1.26.0-rc.3 |
| [CVE-2026-111943](https://avd.aquasec.com/nvd/cve-2026-111943) | HIGH | stdlib v1.24.6 | 1.26.10, 1.27.3 |
| [CVE-2026-25679](https://avd.aquasec.com/nvd/cve-2026-25679) | HIGH | stdlib v1.24.6 | 1.25.8, 1.26.1 |
| [CVE-2026-27145](https://avd.aquasec.com/nvd/cve-2026-27145) | HIGH | stdlib v1.24.6 | 1.25.11, 1.26.4 |
| [CVE-2026-32280](https://avd.aquasec.com/nvd/cve-2026-32280) | HIGH | stdlib v1.24.6 | 1.25.9, 1.26.2 |
| [CVE-2026-32281](https://avd.aquasec.com/nvd/cve-2026-32281) | HIGH | stdlib v1.24.6 | 1.25.9, 1.26.2 |
| [CVE-2026-32283](https://avd.aquasec.com/nvd/cve-2026-32283) | HIGH | stdlib v1.24.6 | 1.25.9, 1.26.2 |
| [CVE-2026-33811](https://avd.aquasec.com/nvd/cve-2026-33811) | HIGH | stdlib v1.24.6 | 1.25.10, 1.26.3 |
| [CVE-2026-33814](https://avd.aquasec.com/nvd/cve-2026-33814) | HIGH | stdlib v1.24.6 | 1.25.10, 1.26.3 |
| [CVE-2026-33818](https://avd.aquasec.com/nvd/cve-2026-33818) | HIGH | stdlib v1.24.6 | 1.25.13, 1.26.6, 1.27.0-rc.3 |
| [CVE-2026-39820](https://avd.aquasec.com/nvd/cve-2026-39820) | HIGH | stdlib v1.24.6 | 1.25.10, 1.26.3 |
| [CVE-2026-39821](https://avd.aquasec.com/nvd/cve-2026-39821) | HIGH | stdlib v1.24.6 | 1.25.13, 1.26.6, 1.27.0-rc.3 |
| [CVE-2026-39822](https://avd.aquasec.com/nvd/cve-2026-39822) | HIGH | stdlib v1.24.6 | 1.25.12, 1.26.5, 1.27.0-rc.2 |
| [CVE-2026-39836](https://avd.aquasec.com/nvd/cve-2026-39836) | HIGH | stdlib v1.24.6 | 1.25.10, 1.26.3 |
| [CVE-2026-42499](https://avd.aquasec.com/nvd/cve-2026-42499) | HIGH | stdlib v1.24.6 | 1.25.10, 1.26.3 |
| [CVE-2026-42504](https://avd.aquasec.com/nvd/cve-2026-42504) | HIGH | stdlib v1.24.6 | 1.25.11, 1.26.4 |
| [CVE-2026-56853](https://avd.aquasec.com/nvd/cve-2026-56853) | HIGH | stdlib v1.24.6 | 1.25.13, 1.26.6, 1.27.0-rc.3 |
| [CVE-2026-56858](https://avd.aquasec.com/nvd/cve-2026-56858) | HIGH | stdlib v1.24.6 | 1.25.13, 1.26.6, 1.27.0-rc.3 |
| [CVE-2026-56859](https://avd.aquasec.com/nvd/cve-2026-56859) | HIGH | stdlib v1.24.6 | 1.25.13, 1.26.6, 1.27.0-rc.3 |
| [CVE-2026-56860](https://avd.aquasec.com/nvd/cve-2026-56860) | HIGH | stdlib v1.24.6 | 1.25.13, 1.26.6, 1.27.0-rc.3 |
| [CVE-2026-56862](https://avd.aquasec.com/nvd/cve-2026-56862) | HIGH | stdlib v1.24.6 | 1.25.13, 1.26.6, 1.27.0-rc.3 |
| [CVE-2026-78667](https://avd.aquasec.com/nvd/cve-2026-78667) | HIGH | stdlib v1.24.6 | 1.26.9, 1.27.2 |
| [CVE-2026-78669](https://avd.aquasec.com/nvd/cve-2026-78669) | HIGH | stdlib v1.24.6 | 1.26.9, 1.27.2 |
| [CVE-2026-97031](https://avd.aquasec.com/nvd/cve-2026-97031) | HIGH | stdlib v1.24.6 | 1.26.9, 1.27.2 |

#### Redis 7.4.12 Alpine

| Advisory | Severity | Component and installed version | Fix reported by scanner |
|---|---|---|---|
| [CVE-2026-107494](https://avd.aquasec.com/nvd/cve-2026-107494) | HIGH | libcrypto3 3.5.9-r0, libssl3 3.5.9-r0 | 3.5.10-r0 |
| [CVE-2026-124709](https://avd.aquasec.com/nvd/cve-2026-124709) | HIGH | libcrypto3 3.5.9-r0, libssl3 3.5.9-r0 | 3.5.9-r2 |
| [CVE-2026-140044](https://avd.aquasec.com/nvd/cve-2026-140044) | HIGH | busybox 1.37.0-r20, busybox-binsh 1.37.0-r20, ssl_client 1.37.0-r20 | 1.37.0-r21 |

#### Prometheus 3.16.0

| Advisory | Severity | Component and installed version | Fix reported by scanner |
|---|---|---|---|
| [CVE-2026-78661](https://avd.aquasec.com/nvd/cve-2026-78661) | HIGH | golang.org/x/net v0.61.0 | 0.62.0 |

#### Alertmanager 0.35.1

| Advisory | Severity | Component and installed version | Fix reported by scanner |
|---|---|---|---|
| [CVE-2026-78661](https://avd.aquasec.com/nvd/cve-2026-78661) | HIGH | golang.org/x/net v0.61.0 | 0.62.0 |

#### Grafana 13.4.0

| Advisory | Severity | Component and installed version | Fix reported by scanner |
|---|---|---|---|
| [CVE-2026-107494](https://avd.aquasec.com/nvd/cve-2026-107494) | HIGH | libcrypto3 3.5.9-r0, libssl3 3.5.9-r0 | 3.5.10-r0 |
| [CVE-2026-124709](https://avd.aquasec.com/nvd/cve-2026-124709) | HIGH | libcrypto3 3.5.9-r0, libssl3 3.5.9-r0 | 3.5.9-r2 |
| [CVE-2026-140044](https://avd.aquasec.com/nvd/cve-2026-140044) | HIGH | busybox 1.37.0-r31, busybox-binsh 1.37.0-r31, ssl_client 1.37.0-r31 | 1.37.0-r32 |
| [CVE-2026-21728](https://avd.aquasec.com/nvd/cve-2026-21728) | HIGH | github.com/grafana/tempo v1.5.1-0.20260910130453-bcfe9f230c1d | 2.8.4, 2.9.2, 2.10.2 |
| [CVE-2026-28377](https://avd.aquasec.com/nvd/cve-2026-28377) | HIGH | github.com/grafana/tempo v1.5.1-0.20260910130453-bcfe9f230c1d | 2.10.3 |

#### Jaeger 2.23.0

| Advisory | Severity | Component and installed version | Fix reported by scanner |
|---|---|---|---|
| [CVE-2026-107494](https://avd.aquasec.com/nvd/cve-2026-107494) | HIGH | libcrypto3 3.5.8-r0, libssl3 3.5.8-r0 | 3.5.10-r0 |
| [CVE-2026-107891](https://avd.aquasec.com/nvd/cve-2026-107891) | HIGH | musl 1.2.6-r2, musl-utils 1.2.6-r2 | 1.2.6-r3 |
| [CVE-2026-124709](https://avd.aquasec.com/nvd/cve-2026-124709) | HIGH | libcrypto3 3.5.8-r0, libssl3 3.5.8-r0 | 3.5.9-r2 |
| [CVE-2026-140044](https://avd.aquasec.com/nvd/cve-2026-140044) | HIGH | busybox 1.37.0-r31, busybox-binsh 1.37.0-r31, ssl_client 1.37.0-r31 | 1.37.0-r32 |
| [CVE-2026-78661](https://avd.aquasec.com/nvd/cve-2026-78661) | HIGH | golang.org/x/net v0.61.0 | 0.62.0 |
| [CVE-2026-85091](https://avd.aquasec.com/nvd/cve-2026-85091) | HIGH | zlib 1.3.2-r0 | 1.3.2-r1 |
| [GHSA-vf52-ppm4-c35w](https://github.com/advisories/GHSA-vf52-ppm4-c35w) | HIGH | go.opentelemetry.io/collector/config/configgrpc v1.69.0, go.opentelemetry.io/collector/config/confighttp v0.163.0 | 1.71.0 |

## Release artifact verification

Docker Desktop moved its existing WSL data image to D: through its disk-image-location setting. Its post-restart inventory retained all 35 previously inventoried volumes and 14 images. The earlier SHA-256-verified offline backup was retained in its separate directory.

The actual multi-stage Dockerfile built with base pulls and no cached build layers. The image inspected as UID/GID 10001:10001 and contained libc6, libc-bin, and locales at 2.35-0ubuntu3.19. Trivy 0.69.3 scanned the exported image archive and found zero high or critical rows in both Ubuntu packages and the packaged JAR. The prior runtime rehearsal had three high OS package rows and two critical Java rows.

The local release bundle includes the JAR extracted from the built image, the compressed Docker archive, the dependency and image CycloneDX SBOMs, JSON scanner reports and SHA256SUMS. The archive was decompressed and checked against the exact scanned tar. Fourteen checksums verified. No release was published.

The CI gate now scans the image references that Compose resolves, and the tagged release job scans the exact archive it would publish. The supporting-image findings above continue to block publication under that gate. No advisory was suppressed. The CI configuration was checked locally and was not run on GitHub.

Final Java 21 Maven Wrapper clean verify passed 88 tests with zero failures, errors, or skips, including 16 server integration tests against the pinned PostgreSQL and Redis images. Tests covered OpenAPI, API behavior, authentication, replication and failover, repair, and garbage collection. JaCoCo reported 78.72% line coverage (2031/2580) and 58.68% branch coverage (669/1140). The updated Prometheus configuration and rules and Alertmanager configuration passed with their upgraded binaries.
