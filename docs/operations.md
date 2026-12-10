# Operations signals and alerts

Use the [deployment guide](deployment.md) to start the monitoring overlay. Alertmanager retains alerts and silences locally and sends no external notifications. The Grafana dashboard combines application and storage signals without account, object, version, hash, path, or secret labels. Prometheus adds stable scrape-target labels for the configured node services.

## Alert thresholds

| Alert | Severity | Threshold | First operator action |
|---|---|---|---|
| Coordinator unavailable | Critical | Scrape down for 30 s | Check liveness, readiness and database connectivity. |
| Storage node unavailable | Warning | Node scrape down for 20 s | Check the node volume, surviving reads and repair progress. |
| Under-replicated content | Warning | Any live chunk below RF for 1 min | Protect surviving nodes and inspect repair. |
| Repair backlog | Warning | More than 50 queued or running for 5 min | Check the worker, target capacity and retry backoff. |
| Failed repair | Critical | Any failed job for 1 min | Resolve the failure and retry the job. |
| Slow API | Warning | Five-minute p95 above 1 s for 5 min, with more than 1 request/s | Inspect HTTP worker utilization, pool saturation and traces. |
| API errors | Warning | Five-minute 5xx fraction above 5% for 2 min, with more than 1 request/s | Inspect dependency health and trace operation status. |
| Low capacity | Critical | Less than 10% usable space for 2 min | Provision space and review maintenance collection. |
| PostgreSQL down | Critical | Coordinator probe fails for 30 s | Check connectivity, the database process and matched backups. |
| Redis down | Warning | Coordinator probe fails for 30 s | Check the cache and verify authentication fails closed. |
| Migration failed | Warning | A failed attempt appeared in the last 15 min | Check the pending job and rerun after the cause is resolved. |
| Maintenance deletion failed | Warning | A failed deletion appeared in the last 15 min | Review the audit and preserve the maintenance fence. |

The catalog sample runs every 15 seconds by default. A value of `-1` means the sample is unavailable. The PostgreSQL gauge also drops when the catalog query fails. Under-replication includes recorded adverse replica states, explicitly unavailable nodes and failed coordinator probes. The replica byte measures are catalog estimates for referenced READY copies. They exclude orphan files, obsolete copies outside READY state, staging bytes and filesystem overhead. Volume availability comes from filesystem counters. Docker volumes on one disk can report the same capacity.

Payload throughput counts successful committed uploads and bytes delivered by completed downloads. The API p95 alert uses matched route templates. Trace export is best effort. Queue or export losses never block the API or storage write paths.

## Drill

In a disposable project, run the overlay with `NEXUS_TRACE_SAMPLE=1`. The fixture contains a temporary username and password and should stay outside Git.

```powershell
python ops/validate.py seed --origin http://127.0.0.1:8080 --fixture target/m7-fixture.json
python ops/validate.py monitoring --origin http://127.0.0.1:8080 --fixture target/m7-fixture.json --project nexusdb
```

The harness reads the provisioned dashboard through Grafana, checks a trace with linked coordinator and node spans, pauses a node, verifies historical content during the outage and waits for its Alertmanager alert to clear. It restarts the stopped node on failure.
