"""Profile metadata over HTTP and sample the isolated Compose deployment."""
import argparse
import http.client
import json
import secrets
import subprocess
import threading
from uuid import UUID
from time import perf_counter, sleep

from m3_api import Api, OBJECTS, batch, percentile


def docker(*arguments):
    return subprocess.check_output(["docker", *arguments], text=True).strip()


def sql(container, query):
    return docker("exec", container, "psql", "-U", "nexusdb", "-d", "nexusdb", "-Atc", query)


def user(api):
    credentials = {"username": "profile-" + secrets.token_hex(8), "password": secrets.token_urlsafe(24)}
    registered = api.request("POST", "/api/v1/auth/register", body=credentials, expected=(201,))[2]
    api.token = api.request("POST", "/api/v1/auth/login", body=credentials)[2]["accessToken"]
    return registered, credentials


def metadata(api, objects, workers, samples, keepalive=False, allow_throttle=False):
    local = threading.local()
    connections = []
    lock = threading.Lock()

    def request(index):
        path = f"{OBJECTS}/{objects[index % len(objects)]}"
        if not keepalive:
            status, _, _, elapsed = api.request("GET", path, expected=(200, 429) if allow_throttle else (200,))
            return status, elapsed

        connection = getattr(local, "connection", None)
        if connection is None:
            connection = http.client.HTTPConnection(api.url.hostname, api.url.port, timeout=30)
            local.connection = connection
            with lock:
                connections.append(connection)
        start = perf_counter()
        connection.request("GET", path, headers={"Authorization": "Bearer " + api.token})
        response = connection.getresponse()
        response.read()
        if response.status != 200:
            raise RuntimeError(f"Unexpected status {response.status}")
        return 200, perf_counter() - start

    try:
        responses, total = batch(samples, workers, request)
        elapsed = [duration for status, duration in responses if status == 200]
        if not elapsed:
            raise RuntimeError("No successful metadata requests")
        return {"clients": workers, "samples": samples, "connection": "reuse" if keepalive else "new",
                "seconds": round(total, 3), "throttled": samples - len(elapsed), "p50_ms": percentile(elapsed, 0.5),
                "p95_ms": percentile(elapsed, 0.95), "p99_ms": percentile(elapsed, 0.99)}
    finally:
        for connection in connections:
            connection.close()


def statements(container):
    data = sql(container, """
        SELECT coalesce(json_agg(row_to_json(s)), '[]') FROM (
          SELECT CASE WHEN query ILIKE '%select%name%created_at%' THEN 'object metadata'
                      ELSE 'authority projection' END AS kind,
                 sum(calls) AS calls, round(sum(total_exec_time)::numeric, 3) AS execution_ms,
                 round((sum(total_exec_time) / sum(calls))::numeric, 5) AS mean_ms
          FROM pg_stat_statements WHERE dbid = (SELECT oid FROM pg_database WHERE datname = current_database())
            AND query ~* '^select ' AND query ILIKE '%FROM objects%' GROUP BY 1
        ) s
        """)
    return json.loads(data)


def metrics(api):
    def measurements(name):
        path = "/actuator/metrics/" + name
        try:
            return api.request("GET", path)[2].get("measurements", [])
        except RuntimeError as exc:
            if ": 404 " not in str(exc):
                raise
            return []

    return {name: measurements(name) for name in [
        "nexus.cache.hit", "nexus.cache.miss", "nexus.cache.error", "nexus.cache.load",
        "nexus.db.operations", "nexus.jwt.validation", "nexus.storage.transfer", "nexus.rate.decision",
        "hikaricp.connections.active", "hikaricp.connections.pending", "hikaricp.connections.acquire",
        "jvm.memory.used", "process.cpu.usage", "nexus.http.workers.active", "nexus.http.workers.queued",
        "nexus.cache.eviction"]}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("origin")
    parser.add_argument("--pg", required=True)
    parser.add_argument("--app", required=True)
    parser.add_argument("--redis")
    parser.add_argument("--samples", type=int, default=300)
    parser.add_argument("--snapshot-threads", action="store_true")
    args = parser.parse_args()

    api = Api(args.origin)
    _, credentials = user(api)
    objects = [api.request("POST", OBJECTS, body={"name": f"object-{i}"}, expected=(201,))[2]["id"]
               for i in range(100 if args.redis else 50)]
    result = {"metadata": [], "pool_samples": [], "docker_samples": []}

    plan = sql(args.pg, """
        EXPLAIN (ANALYZE, BUFFERS) SELECT id, owner_id, name, generation, head_version_id, created_at FROM objects
        WHERE id = (SELECT id FROM objects LIMIT 1) AND owner_id = (SELECT owner_id FROM objects LIMIT 1)
        """)
    result["explain"] = plan.splitlines()
    sql(args.pg, "SELECT pg_stat_statements_reset()")

    finish = threading.Event()

    def sample():
        while not finish.wait(0.4):
            result["pool_samples"].append(sql(args.pg, """
                SELECT count(*) FILTER (WHERE state = 'active'), count(*) FILTER (WHERE state = 'idle')
                FROM pg_stat_activity WHERE datname = current_database() AND application_name = 'PostgreSQL JDBC Driver'
                """))
            if len(result["pool_samples"]) % 3 == 1:
                result["docker_samples"].append(docker("stats", "--no-stream", "--format",
                    "{{.Name}} {{.CPUPerc}} {{.MemUsage}}", args.app, args.pg,
                    *([args.redis] if args.redis else [])))
            if args.snapshot_threads and len(result["pool_samples"]) in (2, 5):
                docker("kill", "--signal=QUIT", args.app)

    sampler = threading.Thread(target=sample)
    sampler.start()
    try:
        if args.redis:
            administrator = Api(args.origin)
            account, admin_credentials = user(administrator)
            account_id = UUID(account["id"])
            sql(args.pg, f"UPDATE accounts SET role='ADMIN' WHERE id='{account_id}'::uuid")
            administrator.token = administrator.request("POST", "/api/v1/auth/login", body=admin_credentials)[2]["accessToken"]
            result["initial_metrics"] = metrics(administrator)
        for offset in range(0, len(objects), 50):
            result["metadata"].append({"phase": "cold", "trial": offset // 50 + 1,
                                       **metadata(api, objects[offset:offset + 50], 50, 50)})
        for trial in range(2):
            for workers in (1, 10, 50):
                result["metadata"].append({"phase": "warm", "trial": trial + 1,
                                           **metadata(api, objects, workers, args.samples)})
        result["metadata"].append({"phase": "warm", **metadata(api, objects, 50, args.samples, True)})
        result["queries"] = statements(args.pg)
        if args.redis:
            result["online_metrics"] = metrics(administrator)
    finally:
        finish.set()
        sampler.join()
    if args.redis:
        docker("stop", args.redis)
        try:
            result["outage"] = [metadata(api, objects, 50, args.samples, allow_throttle=True) for _ in range(2)]
            result["outage_auth_status"] = api.request("POST", "/api/v1/auth/login", body=credentials,
                                                       expected=(503,))[0]
        finally:
            docker("start", args.redis)
        for _ in range(30):
            try:
                if api.request("POST", "/api/v1/auth/login", body=credentials, expected=(200, 503))[0] == 200:
                    break
            except OSError:
                pass
            sleep(1)
        else:
            raise RuntimeError("Authentication did not recover")
        result["recovered_metrics"] = metrics(administrator)
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()
