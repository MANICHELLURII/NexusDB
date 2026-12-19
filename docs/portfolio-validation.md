# Local portfolio validation

The M9 backend passed 91 tests, including all 16 server integration tests. Owner-scoped search is exercised with both the owner and a separate account. JaCoCo reports 78.42% line and 59.60% branch coverage. The dashboard unit suite contains four passing tests, and the TypeScript and Vite production build succeeded.

The local npm audit reported zero advisories for the resolved dashboard dependencies. The lockfile declares MIT, Apache-2.0, CC-BY-4.0, ISC and BSD-3-Clause licenses across its package entries. The owner confirmed permission to license the original NexusDB source under Apache 2.0. The dependency manifests reference separately licensed packages and the repository includes attribution for the captured icons. The existing supporting-image release gate remains in effect. [Project license](../LICENSE) · [Security closure](m7-security-closure.md)

Repository checks found no tracked paths covered by Git ignore rules. Dashboard dependencies, build outputs, browser test artifacts, environment files and Maven output are ignored. A limited scan of the source and documentation found no PEM private-key markers or AWS access-key ID patterns.

Both Playwright smoke tests passed in Edge against the production dashboard preview and a local three-node Compose stack. The owner test covered search, paging, upload, version comparison, historical download, rollback and sign-out. It also exercised the API's operator denial. The second test verified live operator topology and accounting at a 390 px viewport.

The separate portfolio demo measured 24 MiB of logical history and 12 MiB of unique chunks, verified two historical restores, and observed Actuator health UP. The beta outage exercise verified 31 degraded reads, observed its first failover at 563 ms and saw repair complete in 7.91 seconds. Degraded-read p95 was 4.60 seconds, so this one run does not replace the M8 load record.

## Publication audit

The pre-M9 history includes eight milestone commits. The object inventory and path scan found no generated archives, database backups, logs or host-specific personal paths in reachable Git content. The largest historical blob was 53,445 bytes. Gitleaks flagged a cross-line match where the example node-secret assignment was empty and the next line was a configuration toggle. Reviewing both lines showed that they contained no credential. Git retains the existing commit identity and email metadata.

The dashboard captures use a local three-node cluster with synthetic object data and a temporary operator. Both screenshots are included in the README. Lucide and Feather attribution is included with the captures. The project's own license and third-party package license terms have separate scope. [Icon notices](licenses/lucide-and-feather.txt)
