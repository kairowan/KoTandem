"""Measure successful loopback user.get RPCs against disposable Native backends."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import http.client
import json
import math
import secrets
from threading import Barrier
from time import perf_counter

from test_native import ROOT, running_backend
from test_postgres import isolated_postgres
from test_redis import isolated_redis


def measure(options, storage, postgres=None, redis=None):
    token = secrets.token_hex(32)
    headers = {"Content-Type": "application/json", "Authorization": "Bearer " + token}
    start = Barrier(options.workers, timeout=30)
    with running_backend(options.target, token, options.variant, postgres=postgres, redis=redis) as port:
        def worker(index):
            connection = http.client.HTTPConnection("127.0.0.1", port, timeout=10)

            def request():
                before = perf_counter()
                connection.request("POST", "/rpc/v1.user.get", b'{"id":"10001"}', headers)
                response = connection.getresponse()
                data = response.read()
                elapsed = perf_counter() - before
                if response.status != 200 or json.loads(data) != {"id": "10001", "username": "Ada"}:
                    raise RuntimeError(f"Unexpected RPC result (HTTP {response.status})")
                return elapsed * 1000

            try:
                for _ in range(options.warmup):
                    request()
                start.wait()
                begin = perf_counter()
                times = [request() for _ in range(index, options.requests, options.workers)]
                return begin, perf_counter(), times
            except Exception:
                start.abort()
                raise
            finally:
                connection.close()

        with ThreadPoolExecutor(options.workers) as pool:
            runs = list(pool.map(worker, range(options.workers)))
    duration = max(end for _, end, _ in runs) - min(begin for begin, _, _ in runs)
    samples = sorted(t for _, _, times in runs for t in times)
    percentiles = {f"p{p}_ms": round(samples[math.ceil(len(samples) * p / 100) - 1], 3)
                   for p in (50, 95, 99)}
    return dict(target=options.target, variant=options.variant, storage=storage, workers=options.workers,
                warmup_per_worker=options.warmup, requests=len(samples),
                requests_per_second=round(len(samples) / duration, 1), **percentiles)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("target", choices=["linuxX64", "linuxArm64", "macosArm64"])
    parser.add_argument("--variant", choices=["debug", "release"], default="debug")
    parser.add_argument("--storage", choices=["memory", "postgres", "redis", "all"], default="memory")
    parser.add_argument("--requests", type=int, default=1000)
    parser.add_argument("--workers", type=int, default=4)
    parser.add_argument("--warmup", type=int, default=10)
    options = parser.parse_args()
    if not 1 <= options.workers <= options.requests or options.warmup < 0:
        parser.error("Require 1 <= workers <= requests and warmup >= 0")
    if options.storage in ("all", "memory"):
        print(json.dumps(measure(options, "memory")), flush=True)
    if options.storage != "memory":
        with isolated_postgres() as (_, info, sql, _):
            for script in ("001_users.sql", "003_user_updates.sql", "004_user_notifications.sql",
                           "005_user_update_partitions.sql"):
                sql("-f", ROOT / "samples/backend/sql" / script)
            if options.storage in ("all", "postgres"):
                print(json.dumps(measure(options, "postgres", info)), flush=True)
            if options.storage in ("all", "redis"):
                with isolated_redis() as (path, command, _):
                    result = measure(options, "redis", info, (path, "benchmark"))
                    stats = dict(line.split(":", 1) for line in command("INFO", "stats").splitlines()
                                 if ":" in line)
                    hits = int(stats["keyspace_hits"])
                    misses = int(stats["keyspace_misses"])
                    if hits + misses != options.requests + options.workers * options.warmup or hits == 0:
                        raise RuntimeError("Expected cache reads and hits, check Redis availability or increase warmup")
                    print(json.dumps(dict(result, hits_including_warmup=hits, misses_including_warmup=misses)))


if __name__ == "__main__":
    main()
