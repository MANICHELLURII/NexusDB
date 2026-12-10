# ADR 0007 â€” Private operational telemetry and coordinated recovery

The coordinator exposes Prometheus on a dedicated unpublished management port. Nodes provide capacity and workload metrics on an internal network. Prometheus, Alertmanager, Grafana and Jaeger ship as an optional Compose overlay so the local CLI and base deployment remain independent of monitoring.

Requests get a coordinator-generated correlation ID. The same trace context crosses the replica executor and internal HTTP transport. Storage nodes adopt context only after authenticating the request. OTLP JSON export uses batches, short timeouts and a bounded queue. Export failures drop spans and increment a diagnostic counter rather than affecting storage correctness. Metrics and traces omit tenant, object, version, chunk, credentials, and filesystem identifiers. See the [OTLP/HTTP specification](https://opentelemetry.io/docs/specs/otlp/#otlphttp).

Backups coordinate a PostgreSQL logical dump with stopped payload writers and copies of the corresponding volumes. This method accepts downtime and preserves the same authority and topology identities. Restore requires a fresh target, validates checksums and archive members before applying data, and depends on an independent historical hash check before reopening traffic.
