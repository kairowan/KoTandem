"""Measure successful loopback user.get RPCs against disposable servers on this host."""
import argparse
from concurrent.futures import ProcessPoolExecutor, ThreadPoolExecutor
from contextlib import contextmanager
from functools import partial
import http.client
import json
import multiprocessing
from pathlib import Path
import platform
import resource
import secrets
import socket
import struct
import subprocess
import sys
import tempfile
from threading import Barrier
from time import perf_counter, perf_counter_ns, sleep, time_ns

from test_native import ROOT, process_env, running_backend, wait_for_port
from test_postgres import isolated_postgres
from test_redis import isolated_redis
from test_soak import (
    add_backend_options, backend_settings, bind_cpus, check_backend_options, gc_summary, gc_thread_cpu_ms, rss_high_water_kib,
    sample_process, service_affinity, workload_time,
)


REFERENCES = {
    "fastapi": [sys.executable, ROOT / "tools/benchmark_fastapi.py"],
    "pgx": [ROOT / "tools/reference/go/build/pgx"],
    "java": [ROOT / "tools/reference/ktor/build/install/ktor-reference/bin/java-reference"],
    "ktor": [ROOT / "tools/reference/ktor/build/install/ktor-reference/bin/ktor-reference"],
}


RUST_MODES = ("rust-router", "rust-codec", "rust-io", "rust-rpc")


@contextmanager
def reference_backend(backend, token, postgres, directory, on_start, executable=None):
    with tempfile.NamedTemporaryFile() as log:
        server = subprocess.Popen(
            [executable] if backend in RUST_MODES else REFERENCES[backend], env=process_env(None),
            stdin=subprocess.PIPE, stdout=log, text=True,
        )
        try:
            with server.stdin:
                json.dump({"token": token, "postgres": postgres, "mode": backend,
                           "directory": str(directory) if directory else None}, server.stdin)
            port = wait_for_port(server, log.name, 0.001)
            on_start(server.pid)
            yield port
        finally:
            server.terminate()
            try:
                status = server.wait(timeout=8)
                if backend in RUST_MODES and status != 0:
                    raise RuntimeError(f"Rust worker shutdown failed ({status})")
            except subprocess.TimeoutExpired:
                server.kill()
                server.wait()
                raise


def init_process(barrier, client_cpus):
    bind_cpus(client_cpus)
    # A multiprocessing barrier can only be passed when the worker process starts.
    global _process_barrier
    _process_barrier = barrier


# Linux LP64 on x86_64 and aarch64. Older Python versions omit this constant.
TIMESTAMP_NS = getattr(socket, "SO_TIMESTAMPNS", 35)
TIMESPEC = struct.Struct("@ll")


def first_byte_ms(sock, started):
    # Peek so HTTPConnection still consumes and validates the entire response.
    data, controls, flags, _ = sock.recvmsg(1, socket.CMSG_SPACE(TIMESPEC.size), socket.MSG_PEEK)
    seen = time_ns()
    if data and not flags & socket.MSG_CTRUNC:
        for level, kind, value in controls:
            if level == socket.SOL_SOCKET and kind == TIMESTAMP_NS and len(value) == TIMESPEC.size:
                seconds, nanos = TIMESPEC.unpack(value)
                arrived = seconds * 1_000_000_000 + nanos
                if 0 <= nanos < 1_000_000_000 and started <= arrived <= seen:
                    return (arrived - started) / 1_000_000
    raise RuntimeError("Missing or inconsistent Linux receive timestamp")


def socket_summary(samples):
    slow = [(total, first) for total, first in samples if total >= 1]
    return dict(
        to_first_byte=latency_summary([first for _, first in samples]),
        after_first_byte=latency_summary([total - first for total, first in samples]),
        slow_count=len(slow),
        slow_mean_to_first_byte_ms=round(sum(first for _, first in slow) / len(slow), 3) if slow else None,
        slow_mean_after_first_byte_ms=round(sum(total - first for total, first in slow) / len(slow), 3) if slow else None,
    )


def scheduler_snapshot(tasks):
    """Sum lifetime counters for live server threads, including startup and warmup."""
    try:
        threads = set(tasks.iterdir())
        cpu_ns = wait_ns = slices = 0
        for thread in threads:
            cpu, wait, count = map(int, (thread / "schedstat").read_text().split())
            if min(cpu, wait, count) < 0:
                return None
            cpu_ns += cpu
            wait_ns += wait
            slices += count
        if not cpu_ns or not slices or threads != set(tasks.iterdir()):
            return None
        return dict(threads=len(threads), cpu_ns=cpu_ns, runqueue_ns=wait_ns, timeslices=slices)
    except (OSError, ValueError):
        return None


def worker(index, port, headers, options, start=None):
    if start is None:
        start = _process_barrier
    connection = http.client.HTTPConnection("127.0.0.1", port, timeout=10)
    timing = options.socket_timing
    clock = perf_counter_ns if options.gc_probe else perf_counter

    def request():
        if timing and connection.sock is None:
            connection.connect()
            connection.sock.setsockopt(socket.SOL_SOCKET, TIMESTAMP_NS, 1)
        before = clock()
        if timing:
            started = time_ns()
        connection.request("POST", "/rpc/v1.user.get", b'{"id":"10001"}', headers)
        if timing:
            first = first_byte_ms(connection.sock, started)
        response = connection.getresponse()
        data = response.read()
        end = clock()
        if response.status != 200 or json.loads(data) != {"id": "10001", "username": "Ada"}:
            raise RuntimeError(f"Unexpected RPC result (HTTP {response.status})")
        if options.gc_probe:
            return before, end
        elapsed = end - before
        if timing:
            if first > elapsed * 1000:
                raise RuntimeError("Receive timestamp exceeds monotonic request duration")
            return elapsed * 1000, first
        return elapsed * 1000

    try:
        for _ in range(options.warmup):
            request()
        start.wait()
        begin = workload_time()
        times = [request() for _ in range(index, options.requests, options.workers)]
        return begin, workload_time(), times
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
    epochs = [] if options.gc_probe else None
    server = (reference_backend(backend, token, postgres, directory, processes.append, executable)
              if backend in REFERENCES or backend in RUST_MODES
              else running_backend(options.target, token, options.variant, postgres=postgres, redis=redis,
                                   on_start=processes.append, executable=options.gc_probe or executable,
                                   gc_epochs=epochs, event_loop_probe=bool(options.event_loop_probe and executable),
                                   ready_poll_interval=0.001,
                                   settings=backend_settings(options), database_counters=counters))
    started = perf_counter()
    with server as port:
        ready_ms = round((perf_counter() - started) * 1000, 2)

        if options.processes:
            context = multiprocessing.get_context("spawn")
            barrier = context.Barrier(options.workers, timeout=30)
            executor = ProcessPoolExecutor(options.workers, mp_context=context, initializer=init_process,
                                           initargs=(barrier, options.client_cpus))
            start = None
        else:
            executor = ThreadPoolExecutor(options.workers)
            start = Barrier(options.workers, timeout=30)
        with executor as pool:
            run = partial(worker, port=port, headers=headers, options=options, start=start)
            runs = list(pool.map(run, range(options.workers)))
            measured = sample_process(processes[0])
            rss = measured["rss_kib"]
            threads = measured.get("threads")
        idle_rss = None
        if options.idle_seconds:
            sleep(options.idle_seconds)
            idle_rss = sample_process(processes[0])["rss_kib"]
        high_water = rss_high_water_kib(processes[0])
        if options.gc_probe:
            gc_cpu = gc_thread_cpu_ms(processes[0])
        if options.socket_timing:
            scheduler = scheduler_snapshot(Path("/proc", str(processes[0]), "task"))
        # Clients and ps/lsof have exited. Only the server is reaped at context exit.
        reaped_before = child_cpu_seconds()
    server_cpu_ms = (child_cpu_seconds() - reaped_before) * 1000
    duration = max(end for _, end, _ in runs) - min(begin for begin, _, _ in runs)
    samples = [t for _, _, times in runs for t in times]
    diagnostics = {}
    if backend in RUST_MODES:
        diagnostics["rust_probe"] = True
    if options.event_loop_probe:
        diagnostics["event_loop_comparison"] = True
    if options.gc_probe:
        diagnostics["gc_timing"] = gc_summary(epochs, {"read": samples}, warmup=options.workers * options.warmup,
                                              cpu_ms=gc_cpu, heap_mib=options.gc_heap_mib)
        samples = [(end - start) / 1e6 for start, end in samples]
    if options.socket_timing:
        diagnostics["socket_timing"] = socket_summary(samples)
        diagnostics["socket_timing"]["server_scheduler"] = scheduler
        samples = [total for total, _ in samples]
    variant = {"fastapi": "python", "ktor": "jvm", "java": "jvm", "pgx": "go"}.get(
        backend, "probe" if backend in RUST_MODES else options.variant)
    configured = backend not in REFERENCES and backend not in RUST_MODES
    return dict(target=options.target, variant=variant,
                storage=storage, workers=options.workers, backend=backend, ready_ms=ready_ms,
                client_cpus=options.client_cpus, service_cpus=options.service_cpus,
                client="processes" if options.processes else "threads",
                rss_after_kib=rss["value"] if rss else None,
                threads_after=threads["value"] if threads else None,
                rss_high_water_kib=high_water,
                database=counters if counters.get("rpc_total") == len(samples) + options.workers * options.warmup else None,
                gc_trigger_percent=options.gc_trigger_percent if configured else None,
                pool_size=options.pool_size if configured else None,
                rust_workers=options.rust_workers if configured and executable else None,
                malloc_arenas=options.malloc_arenas if configured else None,
                idle_seconds=options.idle_seconds, rss_idle_kib=idle_rss["value"] if idle_rss else None,
                warmup_per_worker=options.warmup, requests=len(samples),
                server_cpu_ms=round(server_cpu_ms, 2),
                requests_per_second=round(len(samples) / duration, 1), **latency_summary(samples), **diagnostics)


def compare(options, storage, postgres=None, directory=None):
    baseline = options.event_loop_baseline
    servers = [("event-loop-baseline", baseline) if baseline else ("native", None)]
    if options.event_loop_probe:
        servers.append(("event-loop", options.event_loop_probe))
    if options.rust_probe:
        modes = RUST_MODES if storage == "postgres" else ("rust-io", "rust-rpc")
        servers.extend((mode, options.rust_probe) for mode in modes if options.rust_stages or mode == "rust-rpc")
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
    parser.add_argument("--socket-timing", action="store_true",
                        help="Diagnose first response byte arrival on Linux (excluded from performance gates)")
    parser.add_argument("--rust-probe", type=Path, metavar="EXECUTABLE",
                        help="Include a trusted Rust/Kotlin single-route diagnostic executable")
    parser.add_argument("--rust-stages", action="store_true", help="Also measure separate dispatcher and codec stages")
    parser.add_argument("--event-loop-probe", type=Path, metavar="EXECUTABLE",
                        help="Alternate the release server with the loopback-only Native user.get probe")
    parser.add_argument("--event-loop-baseline", type=Path, metavar="EXECUTABLE",
                        help="Use a previous trusted loopback probe instead of CIO with --event-loop-probe")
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
    if options.rust_stages and not options.rust_probe:
        parser.error("--rust-stages requires --rust-probe")
    if options.rust_probe:
        options.rust_probe = options.rust_probe.resolve()
        if (not options.rust_probe.is_file() or options.variant != "release"
                or options.storage not in ("memory", "postgres") or options.event_loop_probe
                or options.socket_timing or options.gc_probe or options.workers > 32
                or options.pool_size not in (None, 4) or options.gc_trigger_percent or options.malloc_arenas):
            parser.error("--rust-probe requires a release read benchmark with default settings and at most 32 clients")
    if options.event_loop_baseline:
        if not options.event_loop_probe:
            parser.error("--event-loop-baseline requires --event-loop-probe")
        options.event_loop_baseline = options.event_loop_baseline.resolve()
        if not options.event_loop_baseline.is_file():
            parser.error("Expected a trusted baseline probe executable")
    if options.event_loop_probe:
        if (options.variant != "release" or options.storage not in ("memory", "postgres")
                or options.gc_probe or options.socket_timing or options.compare_native or options.references):
            parser.error("--event-loop-probe requires a separate memory or postgres release run")
        if options.workers > 32:
            parser.error("--event-loop-probe supports at most 32 concurrent clients")
        options.event_loop_probe = options.event_loop_probe.resolve()
        if not options.event_loop_probe.is_file():
            parser.error("Expected a trusted event loop probe executable")
        if options.event_loop_baseline and options.event_loop_probe.samefile(options.event_loop_baseline):
            parser.error("Supply two distinct event loop probes")
    if options.socket_timing:
        if sys.platform != "linux" or platform.machine() not in ("aarch64", "x86_64") or TIMESPEC.size != 16:
            parser.error("--socket-timing requires 64-bit Linux on ARM64 or x86-64")
        if options.compare_native or options.references:
            parser.error("--socket-timing is diagnostic only and cannot compare backends")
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
    names = [path.stem for path in options.compare_native] + ["native", "event-loop", "event-loop-baseline", *REFERENCES, *RUST_MODES]
    if len(set(names)) != len(names) or not all(path.is_file() for path in options.compare_native):
        parser.error("Supply distinct existing binaries with unique names not reserved by reference backends")
    if not 1 <= options.workers <= options.requests or options.warmup < 0:
        parser.error("Require 1 <= workers <= requests and warmup >= 0")
    with service_affinity(options):
        run_scenarios(options)


def run_scenarios(options):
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
