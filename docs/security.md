# Security and reliability review

## Defenses exercised in M7

| Finding | Severity | Action |
|---|---|---|
| Two processes could use one node volume, including a normal writer while a second process reported maintenance | High | A node holds an OS file lock for the life of its volume session. A colliding process refuses startup. Shutdown closes the lock after workers terminate. |
| A demoted administrator could keep using an unexpired administrative JWT | High | Administrative claims require a current PostgreSQL role on every use. Database failure denies the privilege. |
| Repair completion compared the lease to transaction start time, which could predate a blocking lock wait | High | Settlement compares against PostgreSQL wall-clock time after acquiring the lock. The fenced lease token and generation still gate placement publication. |
| Access tokens lacked a service audience | Medium | New tokens carry and validate `nexusdb-api`, plus canonical identity, issue time, expiry, issuer, role and HS256 signature. M6 tokens require a new login after upgrade. |
| Management telemetry could expose operational information | Medium | Prometheus scrapes an unpublished management port on the operations network. Node metrics are disabled in base Compose. Public actuator/admin routes retain access checks. |

Payload identifiers and user metadata are absent from telemetry attributes. Trace spans use fixed operation names, role-based service names, status codes, timestamps and generated trace IDs. The API generates correlation IDs independently of incoming headers. Deployment secrets stay outside Git. On an untrusted Docker host, environment variables and mounted volumes are visible to privileged operators.

## Reliability boundaries

Replica publication comes after node SHA-256 verification. PostgreSQL enforces acknowledgement count at version insertion and serializes publication against maintenance. Read failover verifies complete chunks before releasing them to reconstruction. Migrations and repair can copy the same payload, with verified idempotent storage and transactional publication. An interrupted network or database operation can leave an orphan. Repair lease expiry fences publication and cannot revoke an external RPC already sent.

Collection remains dry-run by default. Destructive collection requires one maintenance coordinator, PostgreSQL fencing and write-blocked registered node volumes. Pending repair and migration references and retained history remain protected. A crash between unlink and audit commit can lose the exact reclaimed-byte count.

## Residual risks

- Global deduplication can produce a cross-owner timing signal. Uploads still transfer and verify content across the network, and public responses omit physical placement and reuse statistics. This does not establish timing indistinguishability. Use a separate store per trust boundary where this matters.
- Internal storage traffic uses a shared bearer secret over a private Docker network. Multi-host deployments need TLS, ideally per-node mTLS, and a rotation protocol. Topology changes are trusted administrator operations. Their configured destinations carry service credentials.
- Upload byte limits, request header bounds and concurrency limits constrain abuse. Fan-out, expensive authorized requests and oversized storage volumes still need operational quotas and monitoring.
- JWTs use a single symmetric key and generally have no per-token revocation. Rotate the key and reauthenticate users during an incident. Restrict private key and backup access to operating principals.
- Monitoring, dashboards, and Jaeger are development administration surfaces. The default deployment relies on local host trust and network isolation. Gate remote deployment behind authenticated TLS access and assign separate telemetry retention controls.
- Dependency and image scanning require the CI scanner and its advisory feed. Review concrete findings before publication. A green build alone gives no vulnerability assurance.
