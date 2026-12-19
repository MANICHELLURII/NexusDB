# Local portfolio demonstration

Use a disposable distributed Compose project with RF=2 and W=2. Prepare the local environment file from the repository example.

```powershell
$env:NEXUS_HTTP_PORT = '18090'
docker compose -p nexusdb-m9-demo up --build -d --wait
python -B benchmarks/m9_demo.py --project nexusdb-m9-demo --port 18090
```

The script creates two deterministic 8 MiB versions that share one 4 MiB chunk. It compares the versions, restores the first version by SHA-256, rolls back and checks its hash again. The three revisions account for 24 MiB logical and 12 MiB unique chunk bytes. This object-scoped calculation excludes physical replication and database storage.

To demonstrate failure and repair, add `--inject-failure`. The probe writes a separate replicated object, stops its primary node, verifies reads through another copy, waits for a completed repair job, restarts the node and verifies another read. Keep this action on the disposable project. The utility provisions a local operator account for its administrative observations.

## Dashboard and live observability

```powershell
$env:NEXUS_API_ORIGIN = 'http://127.0.0.1:18090'
npm --prefix dashboard ci
npm --prefix dashboard run dev
```

Open `http://127.0.0.1:5173`. Sign in as an ordinary account to exercise upload, comparison and rollback. Use a separate operator account for the Operations view. Register a local account named `portfolio-operator` in the UI, promote it in this disposable database, then sign in again.

```powershell
docker compose -p nexusdb-m9-demo exec -T postgres psql -U nexusdb -d nexusdb -c "UPDATE accounts SET role='ADMIN' WHERE username='portfolio-operator';"
```

The Operations page displays live readiness probes, replica and repair statistics, cataloged storage bytes and Actuator metrics. The optional observability overlay adds Grafana, Prometheus, Alertmanager and Jaeger. [Deployment guide](deployment.md)

## Screenshot checklist

- Object browser with revisions one through three visible.
- Version comparison showing the reused and changed chunk counts.
- Cluster topology with observed node health and its generation.
- A real repair job after the outage and the scripted SHA-256 result.
- Grafana request or storage panels and a Jaeger trace from the optional overlay.
- A narrow-screen view and both color themes. Keep credentials, bearer tokens and private operator identifiers out of captures.

## Browser smoke checks

Build the frontend, use Playwright Chromium or specify an installed browser channel, and provide the local operator credentials in the shell. The tests create an ordinary account and send real backend requests.

```powershell
npm --prefix dashboard test
npm --prefix dashboard run build
# Set NEXUS_SMOKE_ADMIN and NEXUS_SMOKE_PASSWORD for the operator.
$env:NEXUS_BROWSER_CHANNEL = 'msedge'
npm --prefix dashboard run smoke
docker compose -p nexusdb-m9-demo stop
```

The browser suite covers owner login and operator denial, pagination and search, upload, diff, historical download, rollback, theme switching and mobile operator metrics. Compose stop preserves the local volumes.
