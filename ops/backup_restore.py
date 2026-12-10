"""Quiesce a dedicated NexusDB Compose project and back up or restore its persistent volumes."""

import argparse
import hashlib
import json
import re
import subprocess
import tarfile
from pathlib import Path, PurePosixPath

NODES = {"alpha": "storage-a", "beta": "storage-b", "gamma": "storage-c", "delta": "storage-d"}
ROOT = "/var/lib/nexusdb"
DB = ("-U", "nexusdb", "-d", "nexusdb")


def compose(args, *command, **kwargs):
    flags = ["--profile", "expansion"] if args.expansion else []
    return subprocess.run(["docker", "compose", "-p", args.project, *flags, *command], check=True, **kwargs)


def query(args, sql):
    return compose(args, "exec", "-T", "postgres", "psql", "-v", "ON_ERROR_STOP=1", *DB, "-Atc", sql,
                   capture_output=True, text=True).stdout.strip()


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as source:
        while block := source.read(1024 * 1024):
            digest.update(block)
    return digest.hexdigest()


def volume(args, service, command, **kwargs):
    return compose(args, "run", "--no-deps", "--rm", "-T", "--entrypoint", "sh", service, "-ec", command, **kwargs)


def inspect_archive(path):
    with tarfile.open(path, mode="r|") as archive:
        for entry in archive:
            name = PurePosixPath(entry.name)
            if name.is_absolute() or ".." in name.parts or not (entry.isfile() or entry.isdir()):
                raise ValueError(f"Unsafe archive member in {path.name}")


def backup(args, services):
    args.bundle.mkdir(exist_ok=False, parents=True)
    compose(args, "stop", "nexusdb", *services[1:])
    compose(args, "up", "-d", "--wait", "postgres")
    actual = query(args, "SELECT id FROM storage_nodes ORDER BY id").splitlines()
    expected = [node for node, service in NODES.items() if service in services]
    if actual != expected or query(args, "SELECT maintenance FROM store_identity WHERE singleton") != "f":
        raise RuntimeError("Backup requires an online-policy database and all registered Compose node volumes")
    with (args.bundle / "postgres.dump").open("wb") as result:
        compose(args, "exec", "-T", "postgres", "pg_dump", *DB, "--format=custom", stdout=result)
    for service in services:
        archive = args.bundle / (service + ".tar")
        with archive.open("wb") as result:
            volume(args, service, f"tar --hard-dereference -C {ROOT} -cf - .", stdout=result)
        inspect_archive(archive)
    files = {p.name: sha256(p) for p in sorted(args.bundle.iterdir())}
    (args.bundle / "checksums.json").write_text(json.dumps(files, indent=2) + "\n", encoding="utf-8")


def restore(args, services):
    files = json.loads((args.bundle / "checksums.json").read_text(encoding="utf-8"))
    expected = {"postgres.dump", *(service + ".tar" for service in services)}
    if set(files) != expected:
        raise ValueError("Backup services differ from the restore topology")
    for name in sorted(expected):
        path = args.bundle / name
        if sha256(path) != files[name]:
            raise ValueError(f"Backup checksum mismatch for {name}")
        if name.endswith(".tar"):
            inspect_archive(path)
    running = compose(args, "ps", "--status", "running", "--services", capture_output=True, text=True).stdout.splitlines()
    if any(service in running for service in services):
        raise RuntimeError("Target coordinator and storage nodes must be stopped")
    compose(args, "up", "-d", "--wait", "postgres")
    if query(args, "SELECT NOT EXISTS(SELECT 1 FROM information_schema.tables WHERE table_schema='public')") != "t":
        raise RuntimeError("Restore requires a fresh PostgreSQL database")
    for service in services:
        volume(args, service, f'test -z "$(find {ROOT} -mindepth 1 -print -quit)"')
    with (args.bundle / "postgres.dump").open("rb") as source:
        compose(args, "exec", "-T", "postgres", "pg_restore", *DB, "--exit-on-error", "--single-transaction",
                "--no-owner", "--no-privileges", stdin=source)
    for service in services:
        with (args.bundle / (service + ".tar")).open("rb") as source:
            volume(args, service, f"tar --no-same-owner -C {ROOT} -xf -", stdin=source)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("backup", "restore"))
    parser.add_argument("--project", required=True)
    parser.add_argument("--bundle", type=Path, required=True)
    parser.add_argument("--expansion", action="store_true")
    args = parser.parse_args()
    if not re.fullmatch("[a-z0-9][a-z0-9_-]*", args.project):
        parser.error("Invalid Compose project name")
    services = ["nexusdb", "storage-a", "storage-b", "storage-c"]
    if args.expansion:
        services.append("storage-d")
    if args.action == "backup":
        backup(args, services)
        print("Backup verified and sealed. Coordinator and storage nodes remain stopped.")
    else:
        restore(args, services)
        print("Backup restored. Start the deployment in isolation and verify historical downloads.")


if __name__ == "__main__":
    main()
