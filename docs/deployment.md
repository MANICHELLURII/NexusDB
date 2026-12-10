# Deployment guide

## Compose deployment

Use Docker Compose v2 or newer, Java 21, and the Maven Wrapper. Configure generated secrets as described in the [README](../README.md). Set memory, CPU, transfer, pool, and queue caps through `.env.example`. Render configuration with `docker compose config -q` to validate it without printing secrets.

The coordinator publishes a loopback API port. PostgreSQL and Redis are on a separate internal data network, and the three storage nodes are on an internal storage network. Keep database, coordinator and each node volume distinct. The coordinator and nodes run as UID 10001 with read-only root filesystems, writable named storage volumes and bounded temporary storage. Redis runs as a non-root user. PostgreSQL uses the official image's normal privilege drop during bootstrap.

Readiness is `GET /readyz` and includes PostgreSQL. Liveness is `GET /livez` and does not require dependencies. Redis outages degrade existing authenticated traffic and prevent login and registration. A node can be ready in maintenance while refusing writes. Allow Compose's stop grace period so Tomcat can drain requests and storage nodes can close their volume locks.

## Optional observability stack

Set `NEXUS_GRAFANA_ADMIN_PASSWORD` and use the override in addition to the base Compose file.

```powershell
docker compose -f compose.yaml -f compose.observability.yaml up -d
```

The default loopback URLs are Grafana on port 3000, Prometheus on 9090, Alertmanager on 9093, and Jaeger on 16686. The monitoring services join an ingress network so Docker Desktop can publish those loopback ports. Prometheus collects from the coordinator's unpublished management port and the three node metrics endpoints over the internal operations network. Dashboard and datasource provisioning is automatic. The fourth expansion node requires an explicit scrape target. Jaeger uses short-lived in-memory traces. Set `NEXUS_TRACE_SAMPLE=1` during a controlled drill to sample all requests.

Alertmanager stores local alert and silence state. It has a development receiver with no external integrations. The alert thresholds and actions are in the [alert reference](operations.md). Grafana administrator changes are stored in its volume. Use a separate project for development drills and restrict access to the monitoring ports.

## Upgrade and migration

1. Verify the Maven build and review the version's migration scripts and configuration.
2. Quiesce all coordinator and node writers and take a coordinated backup. Rehearse a restore to a fresh separate project before upgrading retained data.
3. Deploy the coordinator and nodes from one image version. Startup applies Flyway migrations and validates the schema, storage authority, and replication policy. Do not edit Flyway history or volume markers manually.
4. Check readiness, replica reconciliation, and historical SHA-256 downloads before opening traffic. M7 access tokens require a new login because older tokens lack the required service audience.
5. If the database migration must be rolled back, restore the matched pre-upgrade database and payload backup into a fresh project using the prior image. A binary-only downgrade does not reverse a migration.

This procedure requires downtime. The coordinator and PostgreSQL use a single active authority each. See the [recovery runbook](recovery.md).

## CI and tagged releases

CI runs Java 21 on Linux and Windows. Linux runs the full Docker integration suite. The hosted Windows job runs the filesystem and unit suite, while a Docker-enabled Windows workstation can run the full wrapper build. JaCoCo and Surefire reports are uploaded by platform. Linux additionally runs high-priority SpotBugs checks, validates monitoring rules, builds the image, generates CycloneDX source and image SBOMs, and fails on high or critical vulnerabilities.

Version tags generate a JAR, an OCI-loadable Docker image archive and SHA-256 checksums after CI passes. A separate explicit manual dispatch on the tag with publishing enabled grants the publishing job write access to GitHub Releases and GHCR. Keep it disabled until a remote repository and release policy exist.
