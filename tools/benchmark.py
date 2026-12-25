"""Measure successful loopback user.get RPCs against disposable servers on this host."""
import argparse
from concurrent.futures import ProcessPoolExecutor, ThreadPoolExecutor
from contextlib import contextmanager
from functools import partial
import http.client
import json
import multiprocessing
from pathlib import Path
import resource
import secrets
import subprocess
import sys
import tempfile
from threading import Barrier
from time import perf_counter, sleep

from test_native import ROOT, process_env, running_backend, wait_for_port
from test_postgres import isolated_postgres
from test_redis import isolated_redis
from test_soak import add_backend_options, backend_settings, check_backend_options, rss_high_water_kib, sample_process


REFERENCES = {
    "fastapi": [sys.executable, ROOT / "tools/benchmark_fastapi.py"],
    "pgx": [ROOT / "tools/reference/go/build/pgx"],
    "ktor": [ROOT / "tools/reference/ktor/build/install/ktor-reference/bin/ktor-reference"],
}


@contextmanager
def reference_backend(backend, token, postgres, directory, on_start):
    with tempfile.NamedTemporaryFile() as log:
        server = subprocess.Popen(
            REFERENCES[backend], env=process_env(None),
            stdin=subprocess.PIPE, stdout=log, text=True,
        )
        try:
            with server.stdin:
                json.dump({"token": token, "postgres": postgres,
                           "directory": str(directory) if directory else None}, server.stdin)
            port = wait_for_port(server, log.name, 0.001)
            on_start(server.pid)
            yield port
        finally:
            server.terminate()
            try:
                server.wait(timeout=8)
            except subprocess.TimeoutExpired:
                server.kill()
                server.wait()
                raise


def init_process(barrier):
    # A multiprocessing barrier can only be passed when the worker process starts.
    global _process_barrier
    _process_barrier = barrier


def worker(index, port, headers, options, start=None):
    if start is None:
        start = _process_barrier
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


def latency_summary(samples):
    # Nearest rank, including small smoke runs where p99.9 is simply the maximum.
    ordered = sorted(samples)
    summary = {}
    for rank, key in ((500, "p50_ms"), (950, "p95_ms"), (990, "p99_ms"), (999, "p99_9_ms")):
        summary[key] = round(ordered[(len(ordered) * rank - 1) // 1000], 3)
    summary["at_least_1ms"] = sum(value >= 1 for value in ordered)
    return summary


def child_cpu_seconds():
    usage = resource.getrusage(resource.RUSAGE_CHILDREN)
    return usage.ru_utime + usage.ru_stime


def measure(options, storage, postgres=None, redis=None, backend="native", executable=None, directory=None):
    token = secrets.token_hex(32)
    headers = {"Content-Type": "application/json", "Authorization": "Bearer " + token}
    processes = []
    counters = {}
    server = (reference_backend(backend, token, postgres, directory, processes.append) if backend in REFERENCES
              else running_backend(options.target, token, options.variant, postgres=postgres, redis=redis,
                                   on_start=processes.append, executable=executable, ready_poll_interval=0.001,
                                   settings=backend_settings(options), database_counters=counters))
    started = perf_counter()
    with server as port:
        ready_ms = round((perf_counter() - started) * 1000, 2)

        if options.processes:
            context = multiprocessing.get_context("spawn")
            barrier = context.Barrier(options.workers, timeout=30)
            executor = ProcessPoolExecutor(options.workers, mp_context=context, initializer=init_process,
                                           initargs=(barrier,))
            start = None
        else:
            executor = ThreadPoolExecutor(options.workers)
            start = Barrier(options.workers, timeout=30)
        with executor as pool:
            run = partial(worker, port=port, headers=headers, options=options, start=start)
            runs = list(pool.map(run, range(options.workers)))
            rss = sample_process(processes[0])["rss_kib"]
        idle_rss = None
        if options.idle_seconds:
            sleep(options.idle_seconds)
            idle_rss = sample_process(processes[0])["rss_kib"]
        high_water = rss_high_water_kib(processes[0])
        # Clients and ps/lsof have exited. Only the server is reaped at context exit.
        reaped_before = child_cpu_seconds()
    server_cpu_ms = (child_cpu_seconds() - reaped_before) * 1000
    duration = max(end for _, end, _ in runs) - min(begin for begin, _, _ in runs)
    samples = [t for _, _, times in runs for t in times]
    variant = {"fastapi": "python", "ktor": "jvm", "pgx": "go"}.get(backend, options.variant)
    return dict(target=options.target, variant=variant,
                storage=storage, workers=options.workers, backend=backend, ready_ms=ready_ms,
                client="processes" if options.processes else "threads",
                rss_after_kib=rss["value"] if rss else None,
                rss_high_water_kib=high_water,
                database=counters if counters.get("rpc_total") == len(samples) + options.workers * options.warmup else None,
                gc_trigger_percent=options.gc_trigger_percent if backend not in REFERENCES else None,
                pool_size=options.pool_size if backend not in REFERENCES else None,
                malloc_arenas=options.malloc_arenas if backend not in REFERENCES else None,
                idle_seconds=options.idle_seconds, rss_idle_kib=idle_rss["value"] if idle_rss else None,
                warmup_per_worker=options.warmup, requests=len(samples),
                server_cpu_ms=round(server_cpu_ms, 2),
                requests_per_second=round(len(samples) / duration, 1), **latency_summary(samples))


def compare(options, storage, postgres=None, directory=None):
    servers = [("native", None)]
    servers.extend((path.stem, path) for path in options.compare_native)
    servers.extend((name, None) for name in options.references)
    for index in range(options.rounds):
        for backend, binary in servers:
            result = measure(options, storage, postgres, backend=backend, executable=binary, directory=directory)
            print(json.dumps(dict(result, round=index + 1)), flush=True)
        servers.append(servers.pop(0))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("target", choices=["linuxX64", "linuxArm64", "macosArm64"])
    parser.add_argument("--variant", choices=["debug", "release"], default="debug")
    parser.add_argument("--storage", choices=["memory", "postgres", "redis", "all"], default="memory")
    parser.add_argument("--requests", type=int, default=1000)
    parser.add_argument("--workers", type=int, default=4)
    parser.add_argument("--warmup", type=int, default=10)
    parser.add_argument("--processes", action="store_true", help="Use one client process per worker")
    parser.add_argument("--idle-seconds", type=int, default=0,
                        help="Also sample RSS after this many idle seconds (default: disabled)")
    parser.add_argument("--rounds", type=int, default=1, help="Rotate launch order between rounds")
    parser.add_argument("--compare-native", type=Path, action="append", default=[],
                        help="Also run this trusted local backend executable (repeatable)")
    for name in REFERENCES:
        parser.add_argument("--" + name, action="append_const", dest="references", const=name,
                            help="Include the optional " + name + " reference")
    parser.set_defaults(references=[])
    add_backend_options(parser)
    options = parser.parse_args()
    check_backend_options(parser, options)
    if options.idle_seconds < 0:
        parser.error("Require non-negative idle seconds")
    if options.rounds < 1:
        parser.error("Require positive rounds")
    if options.storage in ("all", "redis") and (options.references or options.compare_native or options.rounds > 1):
        parser.error("Comparisons require --storage memory or postgres")
    options.compare_native = [path.resolve() for path in options.compare_native]
    if len(set(options.references)) != len(options.references):
        parser.error("Do not repeat a reference backend")
    for name in options.references:
        if not Path(REFERENCES[name][0]).is_file():
            parser.error(f"Build the {name} reference before benchmarking")
    names = [path.stem for path in options.compare_native] + ["native", *REFERENCES]
    if len(set(names)) != len(names) or not all(path.is_file() for path in options.compare_native):
        parser.error("Supply distinct existing binaries with unique names not reserved by reference backends")
    if not 1 <= options.workers <= options.requests or options.warmup < 0:
        parser.error("Require 1 <= workers <= requests and warmup >= 0")
    if options.storage in ("all", "memory"):
        compare(options, "memory")
    if options.storage != "memory":
        with isolated_postgres() as (_, info, sql, directory):
            for script in ("001_users.sql", "003_user_updates.sql", "004_user_notifications.sql",
                           "005_user_update_partitions.sql"):
                sql("-f", ROOT / "samples/backend/sql" / script)
            if options.storage in ("all", "postgres"):
                compare(options, "postgres", info, directory)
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
