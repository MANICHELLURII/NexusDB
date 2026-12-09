"""Measure an isolated NexusDB Compose project with deterministic verified RF workloads."""
import argparse
import hashlib
import http.client
import json
import os
import random
import secrets
import subprocess
from pathlib import Path
from time import perf_counter, sleep

from m3_api import Api, MIB, OBJECTS, batch
from m5_distributed import ADMIN, authenticate, docker, download, percentiles, start_node


def sql(project, statement):
    return docker("exec", f"{project}-postgres-1", "psql", "-U", "nexusdb", "-d", "nexusdb", "-Atc", statement)


def ready(api):
    for _ in range(90):
        try:
            if api.request("GET", "/actuator/health/readiness")[2]["status"] == "UP":
                return
        except (OSError, RuntimeError, http.client.HTTPException):
            pass
        sleep(1)
    raise RuntimeError("Coordinator did not become ready")


def mode(project, flag):
    environment = dict(os.environ, NEXUS_STORAGE_MAINTENANCE=str(flag).lower())
    subprocess.run(["docker", "compose", "-p", project, "up", "--no-build", "--no-deps",
                    "--force-recreate", "-d", "storage-a", "storage-b", "storage-c", "nexusdb"],
                   env=environment, check=True)


def physical(project):
    return sum(int(line) for service in ("storage-a", "storage-b", "storage-c")
               for line in docker("exec", f"{project}-{service}-1", "find", "/var/lib/nexusdb/chunks",
                                  "-type", "f", "-printf", "%s\n").splitlines())


def put(api, object_id, data, etag='"empty"', expected=(201,)):
    return api.request("POST", f"{OBJECTS}/{object_id}/versions", body=data,
                       headers={"Content-Type": "application/octet-stream", "If-Match": etag}, expected=expected)


def body(seed, size):
    return random.Random(0x4E5800 + seed).randbytes(size)


def fixture(api, label):
    return api.request("POST", OBJECTS, body={"name": label}, expected=(201,))[2]["id"]


def metadata(api, ids, clients, samples):
    values, _ = batch(samples, clients, lambda i: api.request("GET", f"{OBJECTS}/{ids[i % len(ids)]}")[3])
    return percentiles(values)


def seed_orphan(project, data):
    digest = hashlib.sha256(data).hexdigest()
    # All components of the node path are derived from a local fixture hash.
    directory = f"/var/lib/nexusdb/chunks/{digest[:2]}/{digest[2:4]}"
    subprocess.run(["docker", "exec", "-i", f"{project}-storage-c-1", "sh", "-ec",
                    'mkdir -p "$1"; cat > "$1/$2"', "sh", directory, digest], input=data, check=True)
    return digest


def experiment(args):
    api = Api(args.origin)
    ready(api)
    authenticate(api, f"{args.project}-postgres-1")
    report = {"rf": args.rf, "write_quorum": args.rf, "payload_bytes": args.size, "trials": []}
    prefix = secrets.token_hex(4)
    entries = []
    offset = 0
    if sql(args.project, "SELECT count(*) FROM versions") != "0":
        raise RuntimeError("Use a fresh benchmark database")

    for trial in (1, 2):
        for clients in (1, 10, 50):
            count = max(4, clients)
            ids = [fixture(api, f"m6-{prefix}-{offset+i}") for i in range(count)]

            def upload(i):
                data = body(offset + i, args.size)
                digest = hashlib.sha256(data).hexdigest()
                response = put(api, ids[i], data)
                if response[2]["sha256"] != digest:
                    raise RuntimeError("Upload SHA-256 disagreed with the fixture")
                return (ids[i], response[2]["id"], digest), response[3]

            uploaded, upload_time = batch(count, clients, upload)
            new = [entry for entry, _ in uploaded]
            entries.extend(new)
            downloads, download_time = batch(count, clients, lambda i: download(api, new[i])[3])
            for i in range(20):
                api.request("GET", f"{OBJECTS}/{ids[i % count]}")
            report["trials"].append({"trial": trial, "clients": clients, "transfers": count,
                "upload_mib_s": round(count * args.size / MIB / upload_time, 3),
                "download_mib_s": round(count * args.size / MIB / download_time, 3),
                "upload_latency_ms": percentiles([elapsed for _, elapsed in uploaded]),
                "download_latency_ms": percentiles(downloads),
                "metadata_samples": args.samples, "metadata_latency_ms": metadata(api, ids, clients, args.samples)})
            offset += count

    target = entries[0]
    duplicate = put(api, target[0], body(0, args.size), '"' + target[1] + '"')
    next_head = duplicate[2]["id"]
    logical = int(sql(args.project, "SELECT sum(m.size) FROM versions v JOIN manifests m ON m.id=v.manifest_id"))
    unique = int(sql(args.project, "SELECT sum(size) FROM chunks c WHERE EXISTS(SELECT 1 FROM manifest_chunks m WHERE c.hash=m.chunk_hash)"))
    physical_bytes = physical(args.project)
    if unique != len(entries) * args.size or physical_bytes != unique * args.rf:
        raise RuntimeError("Physical and unique accounting disagreed")
    report["normal_storage"] = {"logical_bytes": logical, "unique_bytes": unique, "physical_bytes": physical_bytes,
                                "deduplicated_bytes": logical - unique, "replica_overhead_bytes": physical_bytes - unique}
    report["normal_verified_downloads"] = len(entries)
    Path(args.output).write_text(json.dumps(report, indent=2), encoding="utf-8")
    if args.rf == 1:
        return report

    locations = api.request("GET", f"{ADMIN}/replicas/{target[2]}")[2]
    victim = locations[0]["node"]["id"]
    dead = f"{args.project}-storage-" + {"alpha": "a", "beta": "b", "gamma": "c"}[victim] + "-1"
    docker("stop", dead)
    since = perf_counter()
    try:
        first_latency = download(api, target)[3]
        affected, _ = batch(20, 10, lambda _: download(api, target)[3])
        degraded = metadata(api, [entry[0] for entry in entries], 50, args.samples)
        rejected = put(api, target[0], body(0, args.size), '"' + next_head + '"', expected=(503,))
        if api.request("GET", f"{OBJECTS}/{target[0]}")[2]["headVersionId"] != next_head:
            raise RuntimeError("A deficient write moved the object head")

        observed = 0
        for _ in range(180):
            missing = int(sql(args.project, f"""
                SELECT count(*) FROM chunks c WHERE EXISTS(SELECT 1 FROM manifest_chunks m WHERE m.chunk_hash=c.hash)
                AND (SELECT count(*) FROM chunk_replicas r WHERE r.hash=c.hash AND r.state='READY'
                      AND r.node_id<>'{victim}')<2
                """))
            if missing == 0:
                observed = perf_counter() - since
                break
            sleep(1)
        if not observed:
            raise RuntimeError("Repair did not restore redundancy before the deadline")
        stats = sql(args.project, """
            SELECT count(*),coalesce(sum(c.size),0) FROM replica_repairs r
            JOIN chunks c ON c.hash=r.hash WHERE r.state='DONE'
            """)
        repaired, repaired_bytes = map(int, stats.split("|"))
        report["outage"] = {"victim": victim, "first_failover_ms": round(1000 * first_latency, 3),
                            "verified_during_outage": len(affected) + 1, "failover_ms": percentiles(affected),
                            "metadata_samples": args.samples, "metadata_ms": degraded, "write_status": rejected[0],
                            "repair_chunks": repaired, "repair_bytes": repaired_bytes,
                            "completion_seconds_from_stop": round(observed, 6),
                            "repair_mib_s_including_detection": round(repaired_bytes / MIB / observed, 3)}
    finally:
        start_node(dead)
    Path(args.output).write_text(json.dumps(report, indent=2), encoding="utf-8")

    orphan = body(93021, 256 * 1024)
    digest = seed_orphan(args.project, orphan)
    dry = api.request("POST", ADMIN + "/gc")[2]
    if not dry["dryRun"] or dry["deleted"] != 0:
        raise RuntimeError("Dry-run deleted fixture files")
    mode(args.project, True)
    ready(api)
    try:
        start = perf_counter()
        sweep = api.request("POST", ADMIN + "/gc?dryRun=false")[2]
        seconds = perf_counter() - start
        if sweep["reclaimedBytes"] < len(orphan):
            raise RuntimeError("Collection did not reclaim the orphan")
        audit = sql(args.project, f"SELECT sum(reclaimed) FROM gc_audit WHERE item='{digest}' AND outcome='DELETED'")
        if int(audit) != len(orphan):
            raise RuntimeError("Deletion audit disagreed with seeded orphan size")
        if api.request("GET", f"{OBJECTS}/{target[0]}", expected=(503,))[0] != 503:
            raise RuntimeError("Public object access was not fenced")
        report["gc"] = {"dry_run": dry, "sweep": sweep, "seconds": round(seconds, 6),
                        "orphan_audited_bytes": int(audit)}
    finally:
        api.request("POST", ADMIN + "/maintenance/end")
        mode(args.project, False)
        ready(api)
    download(api, target)
    download(api, (target[0], next_head, target[2]))
    report["gc"]["historical_and_current_verified"] = True
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("origin")
    parser.add_argument("--project", required=True)
    parser.add_argument("--rf", type=int, choices=(1, 2), required=True)
    parser.add_argument("--output", required=True)
    parser.add_argument("--size", type=int, default=512 * 1024)
    parser.add_argument("--samples", type=int, default=150)
    args = parser.parse_args()
    if not 1 <= args.size <= 4 * MIB or args.samples < 100:
        parser.error("Choose single-chunk payloads and at least 100 metadata requests")
    report = experiment(args)
    Path(args.output).write_text(json.dumps(report, indent=2), encoding="utf-8")
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
