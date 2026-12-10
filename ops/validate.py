"""Exercise a disposable deployment and verify historical hashes and monitoring signals."""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import random
import secrets
import subprocess
from time import monotonic, sleep
from urllib.parse import urlencode
from urllib.request import Request, urlopen

OBJECTS = "/api/v1/objects"


def request(origin, path, method="GET", *, body=None, headers=None, status=200):
    with urlopen(Request(origin + path, data=body, headers=headers or {}, method=method), timeout=15) as result:
        if result.status != status:
            raise RuntimeError(f"Unexpected HTTP status {result.status}")
        return result.headers, result.read()


def api(args, path, method="GET", *, body=None, token=None, etag=None, status=200):
    headers = {}
    if isinstance(body, dict):
        headers["Content-Type"] = "application/json"
        body = json.dumps(body).encode()
    elif body is not None:
        headers["Content-Type"] = "application/octet-stream"
    if token:
        headers["Authorization"] = "Bearer " + token
    if etag:
        headers["If-Match"] = etag
    return request(args.origin, path, method, body=body, headers=headers, status=status)


def wait(check, label, seconds=100):
    deadline = monotonic() + seconds
    while monotonic() < deadline:
        try:
            if result := check():
                return result
        except OSError:
            pass
        sleep(2)
    raise RuntimeError(f"Timed out waiting for {label}")


def token(args, credentials):
    return json.loads(api(args, "/api/v1/auth/login", "POST", body=credentials)[1])["accessToken"]


def seed(args):
    credentials = {"username": "ops-" + secrets.token_hex(6), "password": secrets.token_urlsafe(32)}
    api(args, "/api/v1/auth/register", "POST", body=credentials, status=201)
    key = token(args, credentials)
    _, data = api(args, OBJECTS, "POST", body={"name": "historical-restore-test"}, token=key, status=201)
    obj = json.loads(data)["id"]
    versions = []
    etag = '"empty"'
    for seed in (7281, 2019):
        data = random.Random(seed).randbytes(128 * 1024)
        headers, result = api(args, f"{OBJECTS}/{obj}/versions", "POST", body=data, token=key, etag=etag, status=201)
        etag = headers["ETag"]
        versions.append({"version": json.loads(result)["id"], "sha256": hashlib.sha256(data).hexdigest(),
                         "trace": headers["X-Request-ID"]})
    with args.fixture.open("x", encoding="utf-8") as output:
        json.dump({"credentials": credentials, "object": obj, "versions": versions}, output)
    print("Seeded two distinct historical versions.")


def verify(args, fixture):
    key = token(args, fixture["credentials"])
    for version in fixture["versions"]:
        path = f"{OBJECTS}/{fixture['object']}/versions/{version['version']}/content"
        _, data = api(args, path, token=key)
        if hashlib.sha256(data).hexdigest() != version["sha256"]:
            raise RuntimeError("Restored SHA-256 mismatch")
    print("Two historical SHA-256 hashes verified.")


def monitoring(args, fixture):
    grafana_auth = base64.b64encode(("admin:" + os.environ["NEXUS_GRAFANA_ADMIN_PASSWORD"]).encode()).decode()
    headers = {"Authorization": "Basic " + grafana_auth}
    _, dashboard = request(args.grafana, "/api/dashboards/uid/nexusdb-operations", headers=headers)
    if not json.loads(dashboard)["dashboard"]["panels"]:
        raise RuntimeError("Grafana dashboard did not provision")
    query = urlencode({"query": 'up{job="nexusdb"}'})
    proxy = "/api/datasources/proxy/uid/nexus-prometheus/api/v1/query?" + query

    def live():
        _, data = request(args.grafana, proxy, headers=headers)
        return any(row["value"][1] == "1" for row in json.loads(data)["data"]["result"])

    wait(live, "live Prometheus metrics through Grafana")
    print("Grafana dashboard provisioned and Prometheus metrics live.")

    def trace():
        _, payload = request(args.jaeger, "/api/traces/" + fixture["versions"][-1]["trace"])
        traces = json.loads(payload)["data"]
        if not traces:
            return False
        spans = traces[0]["spans"]
        services = traces[0]["processes"]
        node = [s for s in spans if services[s["processID"]]["serviceName"] == "nexusdb-storage-node"]
        client = {s["spanID"] for s in spans if s["operationName"] == "storage.PUT"}
        return any(ref["spanID"] in client for span in node for ref in span["references"])

    wait(trace, "coordinator-to-node upload trace")
    print("Verified coordinator-to-storage-node parent spans.")

    def firing():
        _, payload = request(args.alertmanager, "/api/v2/alerts")
        return any(alert["labels"].get("alertname") == "StorageNodeUnavailable"
                   and alert["labels"].get("instance") == "storage-a:8090"
                   and alert["status"]["state"] == "active" for alert in json.loads(payload))

    container = f"{args.project}-storage-a-1"
    subprocess.run(["docker", "stop", container], check=True)
    try:
        wait(firing, "firing node alert")
        verify(args, fixture)
        print("Node alert fired in Alertmanager while historical reads succeeded.")
    finally:
        subprocess.run(["docker", "start", container], check=True)
    wait(lambda: not firing(), "resolved node alert")
    print("Alert cleared after recovery.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("seed", "verify", "monitoring"))
    parser.add_argument("--origin", required=True)
    parser.add_argument("--fixture", type=Path, required=True)
    parser.add_argument("--project")
    parser.add_argument("--grafana", default="http://127.0.0.1:3000")
    parser.add_argument("--jaeger", default="http://127.0.0.1:16686")
    parser.add_argument("--alertmanager", default="http://127.0.0.1:9093")
    args = parser.parse_args()
    wait(lambda: request(args.origin, "/readyz"), "coordinator readiness")
    if args.action == "seed":
        seed(args)
    else:
        fixture = json.loads(args.fixture.read_text(encoding="utf-8"))
        if args.action == "verify":
            verify(args, fixture)
        elif args.project:
            monitoring(args, fixture)
        else:
            parser.error("Monitoring requires a disposable Compose project")

if __name__ == "__main__":
    main()
