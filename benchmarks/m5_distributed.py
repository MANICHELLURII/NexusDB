"""Run two verified transfer trials and a resumable add/drain exercise on a disposable Compose cluster."""
import argparse
import hashlib
import json
import random
import secrets
import subprocess
from time import perf_counter, sleep
from uuid import UUID

from m3_api import Api, MIB, OBJECTS, batch, percentile

ADMIN = "/internal/admin/storage"


def docker(*args):
    return subprocess.check_output(["docker", *args], text=True).strip()


def percentiles(values):
    return {"p50": percentile(values, .5), "p95": percentile(values, .95), "p99": percentile(values, .99)}


def authenticate(api, pg):
    credentials = {"username": "dist-" + secrets.token_hex(8), "password": secrets.token_urlsafe(24)}
    for attempt in range(15):
        response = api.request("POST", "/api/v1/auth/register", body=credentials, expected=(201, 503))
        if response[0] == 201:
            break
        sleep(1)
    else:
        raise RuntimeError("Redis-backed authentication did not become ready")
    account = UUID(response[2]["id"])
    docker("exec", pg, "psql", "-U", "nexusdb", "-d", "nexusdb", "-c",
           f"UPDATE accounts SET role='ADMIN' WHERE id='{account}'::uuid")
    api.token = api.request("POST", "/api/v1/auth/login", body=credentials)[2]["accessToken"]


def plans(api, generation):
    page = ""
    while page is not None:
        result = api.request("POST", f"{ADMIN}/migrations/plan?generation={generation}&limit=200&after={page}")[2]
        yield from result["migrations"]
        page = result["nextAfter"]


def change(api, node, address, state, generation):
    return api.request("PUT", f"{ADMIN}/nodes/{node}",
                       body={"address": address, "state": state, "generation": generation})[2]["generation"]


def download(api, entry, expected=(200,)):
    object_id, version_id, digest = entry
    return api.request("GET", f"{OBJECTS}/{object_id}/versions/{version_id}/content", expected=expected,
                       content_hash=digest if expected == (200,) else None)


def start_node(container):
    docker("start", container)
    for _ in range(45):
        state = docker("inspect", "-f", "{{.State.Health.Status}}", container)
        if state == "healthy":
            return
        sleep(1)
    raise RuntimeError(f"{container} never became healthy")


def migrate(api, moves):
    elapsed = 0
    retryable = 0
    for move in moves:
        start = perf_counter()
        for _ in range(12):
            response = api.request("POST", f"{ADMIN}/migrations/{move['id']}", expected=(200, 503))
            if response[0] == 200:
                result = response[2]
                break
            retryable += 1
            sleep(1)
        else:
            raise RuntimeError("Migration remained unavailable after retries")
        elapsed += perf_counter() - start
        if result["state"] != "DONE":
            raise RuntimeError(f"Move did not finish: {result['state']}")
    size = sum(entry["size"] for entry in moves)
    return {"chunks": len(moves), "bytes": size, "seconds": round(elapsed, 6), "retryable_responses": retryable,
            "mib_per_s": round(size / MIB / elapsed, 3) if elapsed else 0}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("origin")
    parser.add_argument("--project", default="nexusdb-m5-bench")
    parser.add_argument("--bytes", dest="size", type=int, default=512 * 1024)
    parser.add_argument("--metadata-samples", type=int, default=150)
    args = parser.parse_args()
    if not 1 <= args.size <= 4 * MIB or args.metadata_samples < 100:
        parser.error("Use 1–4 MiB per chunk (or smaller positive byte counts) and at least 100 metadata samples")

    api = Api(args.origin)
    project = args.project
    authenticate(api, f"{project}-postgres-1")
    active = api.request("GET", ADMIN + "/topology")[2]
    if active["distribution"] and any(row["chunks"] for row in active["distribution"]):
        raise RuntimeError("Use a fresh cluster without stored chunks")
    report = {"payload_bytes": args.size, "vnode_count": active["virtualNodes"], "trials": []}
    by_hash = {}
    seq = 0
    prefix = secrets.token_hex(4)
    for trial in (1, 2):
        for clients in (1, 10, 50):
            count = max(4, clients)
            objects = [api.request("POST", OBJECTS, body={"name": f"m5-{prefix}-{seq+i}"}, expected=(201,))[2]["id"]
                       for i in range(count)]
            offset = seq
            seq += count

            def upload(i):
                payload = random.Random(0x4D3500 + offset + i).randbytes(args.size)
                digest = hashlib.sha256(payload).hexdigest()
                result = api.request("POST", f"{OBJECTS}/{objects[i]}/versions", body=payload,
                                     headers={"Content-Type": "application/octet-stream", "If-Match": '"empty"'},
                                     expected=(201,))
                if result[2]["sha256"] != digest:
                    raise RuntimeError("Unexpected upload digest")
                return (objects[i], result[2]["id"], digest), result[3]

            uploads, upload_time = batch(count, clients, upload)
            entries = [entry for entry, _ in uploads]
            by_hash.update((entry[2], entry) for entry in entries)
            downloads, download_time = batch(count, clients, lambda i: download(api, entries[i])[3])
            for index in range(20):
                api.request("GET", f"{OBJECTS}/{objects[index % count]}")
            metadata, _ = batch(args.metadata_samples, clients,
                                lambda i: api.request("GET", f"{OBJECTS}/{objects[i % count]}")[3])
            report["trials"].append({"trial": trial, "clients": clients, "transfers": count,
                "metadata_samples": len(metadata), "upload_mib_s": round(count * args.size / MIB / upload_time, 3),
                "download_mib_s": round(count * args.size / MIB / download_time, 3),
                "upload_latency_ms": percentiles([seconds for _, seconds in uploads]),
                "download_latency_ms": percentiles(downloads), "metadata_latency_ms": percentiles(metadata)})
    initial = api.request("GET", ADMIN + "/topology")[2]
    report["initial_distribution"] = initial["distribution"]
    generation = change(api, "delta", "http://storage-d:8090", "ACTIVE", initial["generation"])
    forward = list(plans(api, generation))
    if not forward or any(move["target"] != "delta" for move in forward):
        raise RuntimeError("Unexpected expansion placement plan")
    delta = f"{project}-storage-d-1"
    selected = forward[0]
    docker("stop", delta)
    try:
        api.request("POST", f"{ADMIN}/migrations/{selected['id']}", expected=(503,))
        state = api.request("GET", f"{ADMIN}/migrations/{selected['id']}")[2]["state"]
        if state != "PENDING":
            raise RuntimeError("A failed copy changed migration state")
        download(api, by_hash[selected["hash"]])
    finally:
        start_node(delta)
    report["expansion"] = migrate(api, forward)
    report["expanded_distribution"] = api.request("GET", ADMIN + "/topology")[2]["distribution"]
    batch(len(forward), 10, lambda i: download(api, by_hash[forward[i]["hash"]]))

    unaffected = next(digest for digest in by_hash if digest not in {move["hash"] for move in forward})
    selected_content = by_hash[selected["hash"]]
    docker("stop", delta)
    try:
        attempt = download(api, selected_content, expected=(503,))
        download(api, by_hash[unaffected])
        report["outage"] = {"http": attempt[0], "request_ms": round(attempt[3] * 1000, 3),
                            "unaffected_verified": True, "interrupted_migration": state}
    finally:
        start_node(delta)
    start = perf_counter()
    for _ in range(12):
        try:
            download(api, selected_content)
            break
        except RuntimeError as failure:
            if ": 503 " not in str(failure):
                raise
            sleep(1)
    else:
        raise RuntimeError("Authoritative node did not recover")
    report["outage"]["after_node_ready_ms"] = round((perf_counter() - start) * 1000, 3)

    draining = change(api, "delta", "http://storage-d:8090", "DRAINING", generation)
    reverse = list(plans(api, draining))
    report["drain"] = migrate(api, reverse)
    batch(len(reverse), 10, lambda i: download(api, by_hash[reverse[i]["hash"]]))
    api.request("DELETE", f"{ADMIN}/nodes/delta?generation={draining}")
    final = api.request("GET", ADMIN + "/topology")[2]
    report["removed_generation"] = final["generation"]
    report["final_distribution"] = final["distribution"]
    if sum(item["chunks"] for item in report["final_distribution"]) != len(by_hash):
        raise RuntimeError("Placement accounting changed")
    command = ("find", "/var/lib/nexusdb/chunks", "-type", "f")
    retained = [line for line in docker("exec", delta, *command).splitlines() if len(line.rsplit("/", 1)[-1]) == 64]
    report["retained_delta_copies"] = len(retained)
    if len(retained) < len(forward):
        raise RuntimeError("Source copies were removed")
    report["verified_transfer_downloads"] = len(by_hash)
    report["verified_migration_downloads"] = len(forward) + len(reverse)
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
