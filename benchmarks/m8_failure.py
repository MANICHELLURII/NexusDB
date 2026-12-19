"""Measure one node outage and repair while a separate k6 workload is active."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import secrets
from time import perf_counter, sleep

from m3_api import Api, OBJECTS, batch
from m5_distributed import ADMIN, authenticate, docker, download, percentiles, start_node
from m6_reliability import body, put, sql


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--project", required=True)
    parser.add_argument("--port", type=int, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args(argv)
    if not re.fullmatch("nexusdb-m(?:8|9)-[a-z0-9-]+", args.project):
        parser.error("Use a dedicated NexusDB benchmark Compose project")

    api = Api(f"http://127.0.0.1:{args.port}")
    authenticate(api, args.project + "-postgres-1")
    identifier = api.request("POST", OBJECTS, body={"name": "fault-" + secrets.token_hex(5)}, expected=(201,))[2]["id"]
    payload = body(81130, 512 * 1024)
    digest = hashlib.sha256(payload).hexdigest()
    version = put(api, identifier, payload)[2]["id"]
    fixture = (identifier, version, digest)
    locations = api.request("GET", f"{ADMIN}/replicas/{digest}")[2]
    if len(locations) < 2:
        raise RuntimeError("The failure fixture must be replicated")
    victim = locations[0]["node"]["id"]
    node_suffix = {"alpha": "a", "beta": "b", "gamma": "c"}[victim]
    container = f"{args.project}-storage-{node_suffix}-1"
    normal = download(api, fixture)[3]
    docker("stop", "--time", "1", container)
    since = perf_counter()
    try:
        first = download(api, fixture)[3]
        durations, _ = batch(30, 10, lambda _: download(api, fixture)[3])
        while perf_counter() - since < 150:
            remaining = int(sql(args.project, f"""
                SELECT count(*) FROM replica_repairs
                WHERE hash='{digest}' AND state='DONE'
                """))
            if remaining:
                break
            sleep(1)
        else:
            raise RuntimeError("Repair completion was not observed within 150 seconds")
        repaired_in = perf_counter() - since
    finally:
        start_node(container)

    after_recovery = download(api, fixture)[3]
    args.output.write_text(json.dumps({
        "victim": victim, "chunk_bytes": len(payload), "sha256": digest,
        "before_ms": normal * 1000, "first_failover_ms": first * 1000,
        "failed_node_downloads": len(durations) + 1, "failed_node_ms": percentiles(durations),
        "repair_observed_seconds_from_stop": repaired_in, "after_restart_ms": after_recovery * 1000,
    }, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
