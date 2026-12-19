"""Verify a fresh upload and two historical reads after endurance."""
import argparse
import hashlib
import json
from pathlib import Path
import secrets

from m3_api import Api, OBJECTS
from m5_distributed import docker, download
from m6_reliability import body, put


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--project", required=True)
    parser.add_argument("--port", type=int, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    nodes = {
        suffix: docker("inspect", "-f", "{{.State.Health.Status}}", f"{args.project}-storage-{suffix}-1")
        for suffix in ("a", "b", "c")
    }
    for suffix, status in nodes.items():
        if status != "healthy":
            raise RuntimeError(f"Storage node {suffix} is {status}")
    api = Api(f"http://127.0.0.1:{args.port}")
    credentials = {"username": "post-" + secrets.token_hex(8), "password": secrets.token_urlsafe(24)}
    api.request("POST", "/api/v1/auth/register", body=credentials, expected=(201,))
    api.token = api.request("POST", "/api/v1/auth/login", body=credentials)[2]["accessToken"]
    identifier = api.request("POST", OBJECTS, body={"name": "post-endurance"}, expected=(201,))[2]["id"]
    etag = '"empty"'
    versions = []
    for seed in (12589, 29128):
        payload = body(seed, 512 * 1024)
        digest = hashlib.sha256(payload).hexdigest()
        _, etag, version, elapsed = put(api, identifier, payload, etag)
        if version["sha256"] != digest:
            raise RuntimeError("Post-endurance upload reported the wrong content digest")
        versions.append({"id": version["id"], "sha256": digest, "upload_ms": elapsed * 1000})
    for version in versions:
        version["download_ms"] = download(api, (identifier, version["id"], version["sha256"]))[3] * 1000
    args.output.write_text(json.dumps({"nodes": nodes, "versions": versions}, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
