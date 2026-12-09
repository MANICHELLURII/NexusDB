"""Run against a fresh NexusDB benchmark deployment with administrative storage accounting outside HTTP."""

import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
import http.client
import json
import math
import platform
import random
import secrets
from threading import Barrier
from time import perf_counter
from urllib.parse import urlsplit


MIB = 1024 * 1024
OBJECTS = "/api/v1/objects"


class Api:
    def __init__(self, base):
        self.url = urlsplit(base)
        if self.url.scheme not in {"http", "https"} or not self.url.hostname or self.url.path not in {"", "/"}:
            raise ValueError("Use an HTTP(S) origin without a URL path")
        self.token = None

    def request(self, method, path, *, body=None, headers=None, expected=(200,), content_hash=None):
        request_headers = dict(headers or {})
        if self.token:
            request_headers["Authorization"] = "Bearer " + self.token
        if isinstance(body, dict):
            body = json.dumps(body).encode()
            request_headers["Content-Type"] = "application/json"
        connect = http.client.HTTPSConnection if self.url.scheme == "https" else http.client.HTTPConnection
        connection = connect(self.url.hostname, self.url.port, timeout=180)
        start = perf_counter()
        try:
            connection.request(method, path, body=body, headers=request_headers)
            response = connection.getresponse()
            if response.status not in expected:
                raise RuntimeError(f"{method} {path}: {response.status} {response.read(512)!r}")
            if content_hash:
                digest = hashlib.sha256()
                while block := response.read(64 * 1024):
                    digest.update(block)
                if digest.hexdigest() != content_hash:
                    raise RuntimeError(f"SHA-256 mismatch for {path}")
                result = None
            else:
                result = json.loads(response.read())
            return response.status, response.getheader("ETag"), result, perf_counter() - start
        finally:
            connection.close()


def batch(count, workers, operation):
    with ThreadPoolExecutor(max_workers=workers) as pool:
        start = perf_counter()
        results = list(pool.map(operation, range(count)))
        return results, perf_counter() - start


def percentile(seconds, fraction):
    values = sorted(seconds)
    return round(1000 * values[math.ceil(len(values) * fraction) - 1], 3)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("base", help="HTTP origin of a fresh benchmark deployment")
    parser.add_argument("--metadata-samples", type=int, default=300)
    args = parser.parse_args()
    if args.metadata_samples < 100:
        parser.error("--metadata-samples must be at least 100")

    api = Api(args.base)
    credentials = {"username": "bench-" + secrets.token_hex(8), "password": secrets.token_urlsafe(24)}
    api.request("POST", "/api/v1/auth/register", body=credentials, expected=(201,))
    api.token = api.request("POST", "/api/v1/auth/login", body=credentials)[2]["accessToken"]

    payload = random.Random(2026).randbytes(4 * MIB)
    expected_hash = hashlib.sha256(payload).hexdigest()
    upload_headers = {"Content-Type": "application/octet-stream", "If-Match": '"empty"', "X-Filename": "sample.bin"}
    report = {"client_platform": platform.platform(), "payload_bytes": len(payload), "sha256": expected_hash,
              "metadata_warmup_per_round": 20, "rounds": []}
    published = 0
    for clients in (1, 10, 50):
        transfers = max(4, clients)
        objects = [api.request("POST", OBJECTS, body={"name": f"round-{clients}-{index}"}, expected=(201,))[2]["id"]
                   for index in range(transfers)]
        uploaded, upload_time = batch(transfers, clients, lambda i: api.request(
            "POST", f"{OBJECTS}/{objects[i]}/versions", body=payload, headers=upload_headers, expected=(201,)))
        versions = [response[2]["id"] for response in uploaded]
        if any(response[2]["sha256"] != expected_hash for response in uploaded):
            raise RuntimeError("Server reported an unexpected upload digest")
        _, download_time = batch(transfers, clients, lambda i: api.request(
            "GET", f"{OBJECTS}/{objects[i]}/versions/{versions[i]}/content", content_hash=expected_hash))
        for index in range(20):
            api.request("GET", f"{OBJECTS}/{objects[index % transfers]}")
        observations, _ = batch(args.metadata_samples, clients, lambda i: api.request(
            "GET", f"{OBJECTS}/{objects[i % transfers]}")[3])
        volume = transfers * len(payload) / MIB
        report["rounds"].append({"clients": clients, "uploads": transfers, "verified_downloads": transfers,
                                 "upload_seconds": round(upload_time, 6), "upload_mib_per_s": round(volume / upload_time, 2),
                                 "download_seconds": round(download_time, 6), "download_mib_per_s": round(volume / download_time, 2),
                                 "metadata_samples": len(observations), "metadata_p50_ms": percentile(observations, 0.50),
                                 "metadata_p95_ms": percentile(observations, 0.95), "metadata_p99_ms": percentile(observations, 0.99)})
        published += transfers

    race_object = api.request("POST", OBJECTS, body={"name": "conflict"}, expected=(201,))[2]["id"]
    gate = Barrier(50)
    race_payload = payload[:64 * 1024]

    def race(_):
        gate.wait(timeout=60)
        return api.request("POST", f"{OBJECTS}/{race_object}/versions", body=race_payload,
                           headers=upload_headers, expected=(201, 412))

    responses, elapsed = batch(50, 50, race)
    winners = [response[2] for response in responses if response[0] == 201]
    rejected = sum(response[0] == 412 for response in responses)
    report["conflicts"] = {"attempts": 50, "payload_bytes": len(race_payload), "published": len(winners),
                           "precondition_failed": rejected, "seconds": round(elapsed, 6)}
    if len(winners) != 1 or rejected != 49:
        raise RuntimeError(f"Unexpected competing update responses: {report['conflicts']}")
    api.request("GET", f"{OBJECTS}/{race_object}/versions/{winners[0]['id']}/content",
                content_hash=hashlib.sha256(race_payload).hexdigest())
    report["logical_version_bytes"] = published * len(payload) + len(race_payload)
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
