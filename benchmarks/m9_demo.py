"""Run the version and replica demonstration against a disposable NexusDB project."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import secrets
from uuid import UUID

from m3_api import Api, OBJECTS
from m5_distributed import authenticate, download
from m6_reliability import body, put, sql
from m8_failure import main as failure_demo


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--project", required=True)
    parser.add_argument("--port", type=int, default=8080)
    parser.add_argument("--inject-failure", action="store_true", help="Stop and recover one node in this project")
    parser.add_argument("--failure-report", type=Path, default=Path("target/m9-failure.json"))
    args = parser.parse_args()
    if not re.fullmatch(r"nexusdb-m(?:8|9)-[a-z0-9-]+", args.project):
        parser.error("Use a disposable nexusdb-m9-* Compose project")

    api = Api(f"http://127.0.0.1:{args.port}")
    authenticate(api, args.project + "-postgres-1")
    name = "portfolio-" + secrets.token_hex(4)
    object_id = UUID(api.request("POST", OBJECTS, body={"name": name}, expected=(201,))[2]["id"])
    object_path = f"{OBJECTS}/{object_id}"
    size = 4 * 1024 * 1024
    shared = body(2026, size)
    versions = [shared + body(seed, size) for seed in (11, 12)]
    _, first_tag, first, _ = put(api, object_id, versions[0])
    _, second_tag, second, _ = put(api, object_id, versions[1], first_tag)
    comparison = api.request("GET", f"{object_path}/diff?before={first['id']}&after={second['id']}")[2]
    assert comparison["reused"] == 1 and comparison["changed"] == 1, comparison
    original_digest = hashlib.sha256(versions[0]).hexdigest()
    download(api, (object_id, first["id"], original_digest))
    rolled = api.request("POST", object_path + "/rollback", body={"versionId": first["id"]},
                         headers={"If-Match": second_tag}, expected=(201,))[2]
    assert rolled["generation"] == 3
    download(api, (object_id, rolled["id"], original_digest))
    accounting = sql(args.project, f"""
        WITH v AS (SELECT m.id,m.size FROM versions v JOIN manifests m ON v.manifest_id=m.id
                   WHERE v.object_id='{object_id}'::uuid),
        unique_chunks AS (SELECT DISTINCT mc.chunk_hash FROM v JOIN manifest_chunks mc ON mc.manifest_id=v.id)
        SELECT (SELECT sum(size) FROM v),
               (SELECT sum(c.size) FROM unique_chunks u JOIN chunks c ON c.hash=u.chunk_hash)
        """)
    logical, unique = map(int, accounting.split("|"))
    assert logical == 6 * size and unique == 3 * size
    health = api.request("GET", "/actuator/health")[2]["status"]
    meters = api.request("GET", "/actuator/metrics")[2]["names"]
    print(json.dumps({"object": name, "versions": [first["id"], second["id"], rolled["id"]],
                      "reused_chunks": comparison["reused"], "changed_chunks": comparison["changed"],
                      "logical_bytes": logical, "unique_chunk_bytes": unique,
                      "deduplicated_bytes": logical - unique, "verified_restores": 2,
                      "actuator_health": health, "metric_count": len(meters)}, indent=2))
    if args.inject_failure:
        args.failure_report.parent.mkdir(parents=True, exist_ok=True)
        failure_demo(["--project", args.project, "--port", str(args.port), "--output", str(args.failure_report)])
        print(args.failure_report.read_text(encoding="utf-8"))


if __name__ == "__main__":
    main()
