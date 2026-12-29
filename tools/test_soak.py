"""Run a bounded full-chain stability workload against a disposable Native backend.

Use ``--hours 24`` for the release gate. The same script accepts a small duration for
CI smoke checks; a short run is not evidence of 24-hour stability.

The final JSON keeps the original fields (target, variant, storage, hours, workers,
requests, elapsed_seconds, p50_ms, p95_ms, p99_ms) and adds separated read/write
latency summaries, error accounting, and server process samples. RSS is sampled from
Linux procfs or ``ps`` (used on macOS where procfs is absent); file descriptors and
TCP connections come from procfs or ``lsof``. Unsupported platforms report the
metric with ``available: false`` instead of fabricating a value. Subscription and
backlog counters are not collected by this HTTP-only workload and are always null.

``load_seconds`` and ``load_requests_per_second`` exclude backend startup, the
final readiness probe and shutdown. The latter counts successful profile RPCs.
JSON fields include ``rss_kib``, ``threads``, ``file_descriptors``, ``connections`` (each with
start/end/max), ``latency_ms`` (total/read/write), ``error_rate``, ``errors``,
``subscriptions`` and ``backlog``.
"""
import argparse
from bisect import bisect_right
from concurrent.futures import ProcessPoolExecutor, ThreadPoolExecutor
from contextlib import contextmanager, nullcontext
import ctypes
from functools import partial
import http.client
import json
import math
import multiprocessing
import os
from pathlib import Path
import random
import re
import secrets
import shutil
import signal
import subprocess
import sys
import tempfile
import threading
import time

from test_native import ROOT, running_backend
from test_postgres import isolated_postgres, postgres_bin
from test_redis import isolated_redis


FIELD_NAMES = ("rss_kib", "threads", "file_descriptors", "connections")


def workload_time():
    # On macOS Python 3.9 monotonic() and perf_counter() each start at process launch.
    # Session deadlines and the measurement window need a common origin across spawned clients.
    return time.clock_gettime(time.CLOCK_MONOTONIC)


def percentile(samples, fraction):
    if not samples:
        return 0.0
    ordered = sorted(samples)
    return round(ordered[max(0, math.ceil(len(ordered) * fraction) - 1)], 3)


class Samples:
    """One bounded reservoir for all workers, even if their request rates differ."""

    def __init__(self, limit=100_000, context=None):
        self.limit = limit
        self.count = context.RawValue("Q") if context else ctypes.c_ulonglong()
        self.values = context.RawArray("d", limit) if context else (ctypes.c_double * limit)()
        self._lock = context.Lock() if context else threading.Lock()

    def add(self, value):
        with self._lock:
            index = self.count.value
            self.count.value = index + 1
            slot = index if index < self.limit else secrets.randbelow(index + 1)
            if slot < self.limit:
                self.values[slot] = value

    def snapshot(self):
        with self._lock:
            return self.count.value, self.values[:min(self.count.value, self.limit)]


def latency_summary(samples):
    count, values = samples.snapshot()
    if not count:
        return {"count": 0, "p50": None, "p95": None, "p99": None}
    return {
        "count": count,
        "p50": percentile(values, 0.50),
        "p95": percentile(values, 0.95),
        "p99": percentile(values, 0.99),
    }


def _read_text(path):
    try:
        with open(path, "r", encoding="utf-8") as stream:
            return stream.read()
    except (OSError, UnicodeError):
        return None


def _status_value(text, field):
    if text is None:
        return None
    for line in text.splitlines():
        if line.startswith(field + ":"):
            parts = line.split()
            if len(parts) >= 2:
                try:
                    value = int(parts[1])
                    return value if value >= 0 else None
                except ValueError:
                    return None
    return None


def _linux_rss_kib(pid, field="VmRSS"):
    return _status_value(_read_text("/proc/{}/status".format(pid)), field)


def rss_high_water_kib(pid):
    """Peak resident memory of a still-running Linux process, independent of sample timing."""
    return _linux_rss_kib(pid, "VmHWM") if sys.platform.startswith("linux") else None


def _ps_rss_kib(pid):
    try:
        result = subprocess.run(
            ["ps", "-o", "rss=", "-p", str(pid)], capture_output=True, text=True, timeout=5
        )
    except (OSError, subprocess.SubprocessError):
        return None
    if result.returncode != 0:
        return None
    for line in result.stdout.splitlines():
        value = line.strip()
        if value.isdigit():
            return int(value)
    return None


def _linux_fd_count(pid):
    try:
        return len(os.listdir("/proc/{}/fd".format(pid)))
    except OSError:
        return None


def _linux_connection_count(pid):
    fd_dir = "/proc/{}/fd".format(pid)
    try:
        entries = os.listdir(fd_dir)
    except OSError:
        return None
    inodes = set()
    for name in entries:
        try:
            target = os.readlink(os.path.join(fd_dir, name))
        except OSError:
            continue
        if target.startswith("socket:[") and target.endswith("]"):
            inodes.add(target[len("socket:["):-1])
    readable = False
    total = 0
    for table in ("tcp", "tcp6"):
        text = _read_text("/proc/{}/net/{}".format(pid, table))
        if text is None:
            continue
        readable = True
        for line in text.splitlines()[1:]:
            parts = line.split()
            if len(parts) > 9 and parts[9] in inodes:
                total += 1
    return total if readable else None


def _lsof_fd_count(pid):
    if shutil.which("lsof") is None:
        return None
    try:
        result = subprocess.run(
            ["lsof", "-nP", "-p", str(pid), "-Fn"],
            capture_output=True, text=True, timeout=10,
        )
    except (OSError, subprocess.SubprocessError):
        return None
    if not result.stdout:
        return None
    return sum(1 for line in result.stdout.splitlines() if line.startswith("f"))


def _lsof_connection_count(pid):
    if shutil.which("lsof") is None:
        return None
    try:
        result = subprocess.run(
            ["lsof", "-nP", "-a", "-p", str(pid), "-iTCP", "-Fn"],
            capture_output=True, text=True, timeout=10,
        )
    except (OSError, subprocess.SubprocessError):
        return None
    if not result.stdout:
        return None
    return sum(1 for line in result.stdout.splitlines() if line.startswith("f"))


def sample_process(pid):
    """Return one point-in-time metric sample, or None for an unavailable field.

    Each field is ``{"value": int, "source": "procfs" | "ps" | "lsof"}`` or None.
    Never raises and never invents a value for a platform without a usable source.
    """
    sample = {name: None for name in FIELD_NAMES}
    linux = sys.platform.startswith("linux")

    # Use the same procfs snapshot for RSS and the number of live threads.
    status = _read_text("/proc/{}/status".format(pid)) if linux else None
    threads = _status_value(status, "Threads")
    if threads:
        sample["threads"] = {"value": threads, "source": "procfs"}
    rss = _status_value(status, "VmRSS")
    if rss is not None:
        sample["rss_kib"] = {"value": rss, "source": "procfs"}
    else:
        rss = _ps_rss_kib(pid)
        if rss is not None:
            sample["rss_kib"] = {"value": rss, "source": "ps"}

    fds = _linux_fd_count(pid) if linux else None
    if fds is not None:
        sample["file_descriptors"] = {"value": fds, "source": "procfs"}
    else:
        fds = _lsof_fd_count(pid)
        if fds is not None:
            sample["file_descriptors"] = {"value": fds, "source": "lsof"}

    connections = _linux_connection_count(pid) if linux else None
    if connections is not None:
        sample["connections"] = {"value": connections, "source": "procfs"}
    else:
        connections = _lsof_connection_count(pid)
        if connections is not None:
            sample["connections"] = {"value": connections, "source": "lsof"}
    return sample


def empty_process_metrics(reason):
    return {
        name: {
            "available": False,
            "start": None,
            "end": None,
            "max": None,
            "samples": 0,
            "source": None,
            "reason": reason,
        }
        for name in FIELD_NAMES
    }


class ProcessSampler:
    """Collect cheap process metrics on a background thread until stop()."""

    def __init__(self, pid, interval=1.0):
        self.pid = pid
        self.interval = interval
        self._metrics = empty_process_metrics(f"no sample available from platform tools ({sys.platform})")
        self._lock = threading.Lock()
        self._stop = threading.Event()
        self._thread = None

    def start(self):
        self._sample()
        self._thread = threading.Thread(target=self._run, name="kotandem-soak-sampler", daemon=True)
        self._thread.start()
        return self

    def _sample(self):
        try:
            measured = sample_process(self.pid)
        except Exception:
            # A sampler must never abort or fake a workload result.
            return
        with self._lock:
            for name in FIELD_NAMES:
                entry = measured.get(name)
                if entry is None:
                    continue
                value = entry["value"]
                metric = self._metrics[name]
                if not metric["available"]:
                    self._metrics[name] = dict(available=True, source=entry["source"], start=value,
                                               end=value, min=value, max=value, samples=1)
                else:
                    metric["end"] = value
                    metric["min"] = min(metric["min"], value)
                    metric["max"] = max(metric["max"], value)
                    metric["samples"] += 1

    def _run(self):
        while not self._stop.wait(self.interval):
            self._sample()

    def stop(self):
        self._stop.set()
        if self._thread is not None:
            self._thread.join(timeout=max(5.0, self.interval * 2))
        self._sample()
        return self.summary()

    def summary(self):
        with self._lock:
            return {name: dict(metric) for name, metric in self._metrics.items()}


class RpcFailure(Exception):
    """Marker for a worker exception already counted as a failed RPC attempt."""


def check_profile(payload, expected_username=None, *, subject="10001"):
    profile = json.loads(payload)
    if not isinstance(profile, dict) or profile.get("id") != subject or not isinstance(profile.get("username"), str):
        raise ValueError("Unexpected profile")
    # Concurrent writers may replace the name before the next read, but each write must echo its own value.
    if expected_username is not None and profile["username"] != expected_username:
        raise ValueError("Unexpected update response")


def pair_starts(index, workers, pairs_per_second, started, deadline):
    """Stagger workers and skip missed periods instead of queuing overdue pairs."""
    if not pairs_per_second:
        while workload_time() < deadline:
            yield
        return
    # Derive each due time from the shared origin to avoid cumulative drift on long runs.
    slot = index
    while True:
        due = started + slot / pairs_per_second
        if due >= deadline:
            break
        now = workload_time()
        if now < due:
            time.sleep(due - now)
            now = workload_time()
        if now >= deadline:
            break
        slot += (1 + int((now - due) * pairs_per_second / workers)) * workers
        yield


def account_rpc(port, method, credentials):
    connection = http.client.HTTPConnection("127.0.0.1", port, timeout=15)
    try:
        connection.request("POST", "/rpc/v1.auth." + method, credentials, {"Content-Type": "application/json"})
        response = connection.getresponse()
        if response.status != 200:
            raise RuntimeError(f"Account {method} failed: HTTP {response.status}")
        return json.loads(response.read())
    finally:
        connection.close()


# Generated passwords are 48 hex digits and issued tokens are 64. Check logs without
# retaining a growing list of all previous credentials over a long run.
ACCOUNT_SECRET = re.compile(r"[0-9a-f]{48}")


class SessionState(ctypes.Structure):
    """Fixed-size credentials and rotation state, always accessed under the account condition."""

    _fields_ = [
        ("access", ctypes.c_char * 64), ("refresh", ctypes.c_char * 64),
        ("renew_at", ctypes.c_double), ("active", ctypes.c_int), ("refreshes", ctypes.c_longlong),
    ]


class SoakAccount:
    """Share a session between workers, rotating only between complete read/write pairs."""

    def __init__(self, port, index, refresh_seconds=720, context=None):
        password = secrets.token_hex(24)
        credentials = json.dumps({"credentials": {"login": f"soak{index}", "password": password}}).encode()
        if account_rpc(port, "register", credentials) is not True:
            raise RuntimeError("Account registration failed")
        self.subject = None
        self.condition = context.Condition() if context else threading.Condition()
        self.state = context.RawValue(SessionState) if context else SessionState()
        self.refresh_seconds = refresh_seconds
        self._install(account_rpc(port, "login", credentials))
        self.read_body = json.dumps({"id": self.subject}).encode()

    @property
    def refreshes(self):
        return self.state.refreshes

    def _install(self, session):
        subject = session["userId"]
        if not isinstance(subject, str) or not subject or self.subject not in (None, subject):
            raise RuntimeError("Unexpected session identity")
        access, refresh = session["accessToken"], session["refreshToken"]
        if not all(isinstance(value, str) and re.fullmatch(r"[0-9a-f]{64}", value) for value in (access, refresh)):
            raise RuntimeError("Missing session credentials")
        self.subject = subject
        self.state.access = access.encode("ascii")
        self.state.refresh = refresh.encode("ascii")
        self.state.renew_at = workload_time() + self.refresh_seconds

    @contextmanager
    def authorization(self, port):
        with self.condition:
            while workload_time() >= self.state.renew_at:
                if self.state.active:
                    self.condition.wait()
                    continue
                if not self.state.refresh:
                    raise RuntimeError("Previous refresh failed")
                body = json.dumps({"grant": {"refreshToken": self.state.refresh.decode("ascii")}}).encode()
                # A lost response may already have consumed the token. Never submit it twice.
                self.state.refresh = b""
                self._install(account_rpc(port, "refresh", body))
                self.state.refreshes += 1
                break
            self.state.active += 1
        try:
            yield "Bearer " + self.state.access.decode("ascii")
        finally:
            with self.condition:
                self.state.active -= 1
                if not self.state.active:
                    self.condition.notify_all()


def account_slot(sequence, count, hot_percent, rng):
    if hot_percent is None:
        return sequence % count
    return 0 if rng.randrange(100) < hot_percent else rng.randrange(1, count)


def account_history_matches(sql, expected):
    # New profiles start at revision zero. The composite key makes count and bounds sufficient
    # to prove that each replay window contains every expected revision exactly once.
    rows = sql("-Atc", """
        SELECT u.id, u.revision, count(h.revision), min(h.revision), max(h.revision)
        FROM kotandem.users u JOIN kotandem.accounts a ON a.user_id = u.id
        LEFT JOIN kotandem.user_updates h ON h.user_id = u.id
        GROUP BY u.id
    """).splitlines()
    actual = dict(row.split("|", 1) for row in rows)
    return all(expected.values()) and actual == {
        subject: f"{n}|{min(128, n)}|{max(1, n - 127)}|{n}" for subject, n in expected.items()
    }


def cpu_list(value):
    ids = value.split(",")
    if not all(re.fullmatch(r"[0-9]+", item) for item in ids):
        raise argparse.ArgumentTypeError("Expected comma-separated CPU numbers")
    return sorted(set(map(int, ids)))


def bind_cpus(cpus):
    if cpus is not None:
        os.sched_setaffinity(0, cpus)
        if os.sched_getaffinity(0) != set(cpus):
            raise RuntimeError("Requested CPU affinity unavailable")


@contextmanager
def service_affinity(options):
    # PostgreSQL, Redis and all server threads inherit this mask at creation.
    original = os.sched_getaffinity(0) if options.service_cpus is not None else None
    try:
        bind_cpus(options.service_cpus)
        yield
    finally:
        bind_cpus(original)


def add_backend_options(parser):
    parser.add_argument("--gc-probe", type=Path, metavar="EXECUTABLE",
                        help="Correlate requests with sampled Linux Native GC pauses (diagnostic only)")
    parser.add_argument("--service-cpus", type=cpu_list, help="Linux CPU IDs for server and database, e.g. 0,1")
    parser.add_argument("--client-cpus", type=cpu_list, help="disjoint Linux CPU IDs for load processes, e.g. 2,3")
    parser.add_argument("--gc-heap-mib", type=int, nargs=3, metavar=("MIN", "TARGET", "MAX"),
                        help="GC probe only, ordered initial heap settings in MiB (1..256)")
    parser.add_argument("--gc-trigger-percent", type=int, help="backend GC trigger override (51..100)")
    parser.add_argument("--rust-workers", type=int, choices=range(1, 5),
                        help="network workers for a Rust transport executable (1..4)")
    parser.add_argument("--pool-size", type=int, help="PostgreSQL pool size override (1..256)")
    parser.add_argument("--malloc-arenas", type=int, help="set MALLOC_ARENA_MAX for a Linux glibc backend only")


def check_backend_options(parser, options):
    if getattr(options, "rust_workers", None) and not (
            getattr(options, "executable", None) or getattr(options, "compare_native", None)):
        parser.error("--rust-workers requires --executable or --compare-native")
    if getattr(options, "gc_probe", None):
        if not sys.platform.startswith("linux") or not options.target.startswith("linux") or options.variant != "release":
            parser.error("--gc-probe requires a Linux release probe and a Linux host")
        if any(getattr(options, key, None) for key in ("executable", "socket_timing", "references", "compare_native")):
            parser.error("--gc-probe requires a separate run without other probes or executables")
        if getattr(options, "hours", 0) * 3600 > 60:
            parser.error("--gc-probe retains request intervals in memory, limit the load window to 60 seconds")
        options.gc_probe = options.gc_probe.resolve()
        if not options.gc_probe.is_file() or not os.access(options.gc_probe, os.X_OK):
            parser.error("Expected an executable GC probe")
    if options.service_cpus is not None or options.client_cpus is not None:
        if not (options.processes and options.service_cpus and options.client_cpus):
            parser.error("CPU isolation requires --processes, --service-cpus and --client-cpus")
        if not options.target.startswith("linux") or not hasattr(os, "sched_getaffinity"):
            parser.error("CPU isolation requires Linux")
        service, clients = set(options.service_cpus), set(options.client_cpus)
        if service & clients or not (service | clients) <= os.sched_getaffinity(0):
            parser.error("Specify disjoint sets of available CPUs")
    sizes = getattr(options, "gc_heap_mib", None)
    if sizes and (not options.gc_probe or not 1 <= sizes[0] <= sizes[1] <= sizes[2] <= 256):
        parser.error("--gc-heap-mib requires --gc-probe and 1 <= MIN <= TARGET <= MAX <= 256")
    if options.gc_trigger_percent is not None and not 51 <= options.gc_trigger_percent <= 100:
        parser.error("--gc-trigger-percent requires 51..100")
    if options.pool_size is not None and not 1 <= options.pool_size <= 256:
        parser.error("--pool-size requires 1..256")
    if options.malloc_arenas is not None and (not options.target.startswith("linux") or options.malloc_arenas < 1):
        parser.error("--malloc-arenas requires a Linux target and a positive count")
    if options.pool_size and options.storage in ("memory", "all"):
        parser.error("--pool-size requires PostgreSQL storage")


def gc_thread_cpu_ms(pid):
    """CPU for surviving, explicitly named GC threads. Never infer GC work from other workers."""
    ticks = 0
    found = False
    for task in Path("/proc", str(pid), "task").iterdir():
        try:
            stat = (task / "stat").read_text()
        except (FileNotFoundError, ProcessLookupError):
            continue
        prefix, _, fields = stat.rpartition(")")
        name = prefix.partition("(")[2]
        if name in ("Main GC thread", "GC Timer thread", "GC finalizer pr"):
            user, system = fields.split()[11:13]
            ticks += int(user) + int(system)
            found = True
    return round(ticks * 1000 / os.sysconf("SC_CLK_TCK"), 3) if found else None


def gc_summary(epochs, phases, *, warmup=0, cpu_ms=None, heap_mib=None):
    """Intersect half-open monotonic intervals. A shared pause can affect several concurrent requests."""
    windows = []
    previous = 0
    for record in epochs:
        epoch, start, end, second, last = record[:5]
        if epoch <= previous or not 0 < start <= end or (windows and start < windows[-1][1]):
            raise ValueError("Invalid GC epoch or pause order")
        windows.append((start, end))
        if second or last:
            if not end <= second <= last:
                raise ValueError("Invalid second GC pause")
            windows.append((second, last))
        previous = epoch
    if not windows:
        raise ValueError("No GC epochs sampled, check the probe and increase the workload")
    ends = [end for _, end in windows]
    summary = dict(observed_epochs=len(epochs), missed_epochs=previous - epochs[0][0] + 1 - len(epochs))
    for name, requests in phases.items():
        residual = []
        count = hits = slow = slow_hits = slow_ns = pause_ns = 0
        for start, end in requests:
            if end < start:
                raise ValueError("Invalid request interval")
            index = bisect_right(ends, start)
            overlap = 0
            while index < len(windows) and windows[index][0] < end:
                left, right = windows[index]
                overlap += min(end, right) - max(start, left)
                index += 1
            count += 1
            residual.append((end - start - overlap) / 1e6)
            hits += overlap > 0
            if end - start >= 1_000_000:
                slow += 1
                slow_hits += overlap > 0
                slow_ns += end - start
                pause_ns += overlap
        summary[name] = dict(requests=count, overlapping=hits, slow=slow, slow_overlapping=slow_hits,
                             slow_total_ms=round(slow_ns / 1e6, 3), slow_overlap_ms=round(pause_ns / 1e6, 3))
        summary[name]["p99_excluding_pause_ms"] = percentile(residual, 0.99)
    count = warmup + sum(summary[key]["requests"] for key in phases)
    if count and all(len(e) == 8 for e in epochs):
        # Excludes allocation during collections and at the edges. Do not bridge missing epochs.
        growth = [b[5] - a[6] for a, b in zip(epochs, epochs[1:]) if b[0] == a[0] + 1]
        summary.update(
            requests_including_warmup=count, epochs_per_10k=round(len(epochs) * 10000 / count, 2),
            gc_thread_cpu_ms=cpu_ms, heap_mib=heap_mib,
            inter_gc_bytes_per_request=round(sum(growth) / count, 2)
            if growth and min(growth) >= 0 and not summary["missed_epochs"] else None,
            swept_objects_per_request=round(sum(e[7] for e in epochs) / count, 2)
            if not summary["missed_epochs"] else None,
        )
    elif heap_mib:
        raise ValueError("Heap diagnostics require an updated GC probe")
    return summary


def backend_settings(options):
    settings = {}
    if getattr(options, "rust_workers", None) is not None:
        settings["KOTANDEM_RUST_WORKERS"] = str(options.rust_workers)
    if getattr(options, "gc_heap_mib", None):
        settings["KOTANDEM_PROBE_HEAP_MIB"] = ",".join(map(str, options.gc_heap_mib))
    if options.gc_trigger_percent is not None:
        settings["KOTANDEM_GC_TRIGGER_PERCENT"] = str(options.gc_trigger_percent)
    if getattr(options, "reuse_profile_transaction", False):
        settings["KOTANDEM_PG_REUSE_PROFILE_TRANSACTION"] = "true"
    if getattr(options, "prepare_profile_transaction", False):
        settings["KOTANDEM_PG_PREPARE_PROFILE_TRANSACTION"] = "true"
    if getattr(options, "combine_profile_rename", False):
        settings["KOTANDEM_PG_COMBINE_PROFILE_RENAME"] = "true"
    if options.pool_size is not None:
        settings["KOTANDEM_PG_POOL_SIZE"] = str(options.pool_size)
    if options.malloc_arenas is not None:
        # Limit only the measured Linux backend. Leave PostgreSQL and the load generator alone.
        settings["MALLOC_ARENA_MAX"] = str(options.malloc_arenas)
    return settings


def init_worker(run, client_cpus):
    global _run
    bind_cpus(client_cpus)
    _run = run


def run_worker(index):
    return _run(index)


def start_load(origin):
    origin.value = workload_time()


def worker(index, *, options, port, token, accounts, barrier, origin, total, reads, writes, by_group):
    stats = {
        "attempts": 0,
        "read_attempts": 0,
        "write_attempts": 0,
        "read_errors": 0,
        "write_errors": 0,
        "errors": 0,
        "other_errors": 0,
        "read_ok": 0,
        "write_ok": 0,
        "pairs": [0] * len(accounts),
        "error_samples": [],
    }
    connection = http.client.HTTPConnection("127.0.0.1", port, timeout=10)
    sequence = index
    # Only the traffic schedule is seeded. Credentials and idempotency keys use secrets.
    rng = random.Random(index) if options.hot_percent else None
    headers = {"Content-Type": "application/json"}
    subject, read_body = "10001", b'{"id":"10001"}'
    if token is not None:
        headers["Authorization"] = "Bearer " + token

    if options.gc_probe:
        stats["intervals"] = {"read": [], "write": []}
    clock = time.perf_counter_ns if options.gc_probe else time.perf_counter

    def call(phase, method, body, extra=None):
        request_headers = dict(headers)
        if extra:
            request_headers.update(extra)
        before = clock()
        connection.request("POST", "/rpc/" + method, body, request_headers)
        response = connection.getresponse()
        payload = response.read()
        end = clock()
        if options.gc_probe:
            stats["intervals"][phase].append((before, end))
            return response.status, payload, (end - before) / 1e6
        return response.status, payload, (end - before) * 1000

    def attempt(phase, method, body, extra=None, expected_username=None):
        stats["attempts"] += 1
        stats[phase + "_attempts"] += 1
        status = None
        try:
            status, payload, latency = call(phase, method, body, extra)
            if status != 200:
                raise RuntimeError("Unexpected HTTP status")
            check_profile(payload, expected_username, subject=subject)
        except Exception as exc:
            stats["errors"] += 1
            stats[phase + "_errors"] += 1
            # Retain only bounded stable text, never tokens or payload values.
            detail = f"HTTP {status}" if status is not None and status != 200 else type(exc).__name__
            stats["error_samples"].append(f"{phase} {method}: {detail}")
            raise RpcFailure()
        total.add(latency)
        if by_group:
            by_group["hot" if slot == 0 else "others"][phase].add(latency)
        if phase == "read":
            reads.add(latency)
        else:
            writes.add(latency)
        stats[phase + "_ok"] += 1

    try:
        barrier.wait()
        load_started = origin.value
        deadline = load_started + options.hours * 3600
        for _ in pair_starts(index, options.workers, options.pairs_per_second, load_started, deadline):
            if accounts:
                slot = account_slot(sequence, len(accounts), options.hot_percent, rng)
                account = accounts[slot]
                subject, read_body = account.subject, account.read_body

            with account.authorization(port) if accounts else nullcontext() as bearer:
                if accounts:
                    headers["Authorization"] = bearer
                sequence += options.workers
                username = f"Soak-{sequence % 1000000}"
                attempt("read", "v1.user.get", read_body)
                key = secrets.token_hex(16)
                payload = json.dumps({"id": subject, "request": {"username": username}}).encode()
                attempt("write", "v1.user.update", payload, {"Idempotency-Key": key}, username)
            if accounts:
                stats["pairs"][slot] += 1
            if options.health_interval and sequence % options.health_interval == 0:
                probe = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
                try:
                    probe.request("GET", "/ready")
                    response = probe.getresponse()
                    if response.status != 200:
                        raise RuntimeError(f"health probe: HTTP {response.status}")
                    response.read()
                finally:
                    probe.close()
            if options.pause:
                time.sleep(min(options.pause, max(0, deadline - workload_time())))
    except RpcFailure:
        pass
    except Exception as exc:
        stats["other_errors"] += 1
        stats["error_samples"].append(f"worker: {type(exc).__name__}")
    finally:
        connection.close()
    stats["ended"] = workload_time()
    return stats


def install_commit_probe(sql):
    # Only in the disposable cluster. This trigger sorts before user_update and records no profile data.
    sql("-c", """
        CREATE UNLOGGED TABLE public.profile_times (started timestamptz NOT NULL);
        CREATE FUNCTION public.mark_profile_time() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
            INSERT INTO public.profile_times VALUES (clock_timestamp());
            RETURN NEW;
        END;
        $$;
        CREATE TRIGGER measure_profile BEFORE UPDATE ON kotandem.users
            FOR EACH ROW EXECUTE FUNCTION public.mark_profile_time();
    """)


def profile_commit_window(sql, writes):
    # A commit timestamp precedes lock release. Reject missing timestamps or backwards wall-clock steps.
    result = sql("-Atc", """
        SELECT count(*), count(us), min(us), percentile_disc(0.50) WITHIN GROUP (ORDER BY us),
               percentile_disc(0.95) WITHIN GROUP (ORDER BY us), percentile_disc(0.99) WITHIN GROUP (ORDER BY us)
        FROM (SELECT (extract(epoch FROM pg_xact_commit_timestamp(xmin) - started) * 1000000)::bigint AS us
              FROM public.profile_times) samples
    """).strip().split("|")
    if len(result) != 6 or not writes or result[:2] != [str(writes)] * 2 or int(result[2]) < 0:
        raise RuntimeError("Incomplete PostgreSQL profile commit timestamps")
    return dict(samples=writes, p50_us=int(result[3]), p95_us=int(result[4]), p99_us=int(result[5]))


def profile_lock_summary(lines):
    totals = dict(snapshots=0, active_updates=0, transactionid=0, tuple=0)
    for line in lines:
        if not line.startswith("profile="):
            continue  # psql watch headings
        match = re.fullmatch(r"profile=(\d+),(\d+),(\d+)\n", line)
        if not match:
            raise ValueError("Invalid PostgreSQL lock sample")
        active, transaction, row = map(int, match.groups())
        if transaction + row > active:
            raise ValueError("Inconsistent PostgreSQL lock counts")
        totals["snapshots"] += 1
        totals["active_updates"] += active
        totals["transactionid"] += transaction
        totals["tuple"] += row
    if not totals["snapshots"]:
        raise RuntimeError("No PostgreSQL lock samples")
    return totals


@contextmanager
def sample_profile_locks(postgres, diagnostics):
    # Only the isolated test database. Keep query text, subjects and backend IDs out of reports.
    command = [postgres_bin() / "psql", "-X", "-qAt", "-v", "ON_ERROR_STOP=1", "-d", postgres]
    env = {key: value for key, value in os.environ.items() if not key.startswith("PG")}
    query = r"""SELECT 'profile=' || count(*) || ',' ||
        count(*) FILTER (WHERE wait_event_type = 'Lock' AND wait_event = 'transactionid') || ',' ||
        count(*) FILTER (WHERE wait_event_type = 'Lock' AND wait_event = 'tuple')
        FROM pg_stat_activity
        WHERE datname = current_database() AND pid <> pg_backend_pid() AND state = 'active'
          AND (query ILIKE 'UPDATE "kotandem"."users" SET "username" = %'
               OR query ILIKE 'WITH updated AS (%UPDATE kotandem.users SET username = %')
\watch 0.005
"""
    with tempfile.TemporaryFile(mode="w+t") as samples:
        with subprocess.Popen(command, env=env, text=True, stdin=subprocess.PIPE, stdout=samples) as observer:
            try:
                with observer.stdin:
                    observer.stdin.write(query)
                yield
            finally:
                observer.terminate()
        if observer.returncode != -signal.SIGTERM:
            raise RuntimeError("PostgreSQL lock observer stopped unexpectedly")
        samples.seek(0)
        diagnostics["profile_locks"] = profile_lock_summary(samples)


def workload(options, token, postgres=None, redis=None, sql=None):
    diagnostics = {}
    probe = options.event_loop_probe is not None
    if probe:
        diagnostics["event_loop_comparison"] = True
    executable = options.event_loop_probe or options.gc_probe or options.executable
    epochs = [] if options.gc_probe else None
    context = multiprocessing.get_context("spawn") if options.processes else None
    accounts = []
    if options.accounts:
        # Isolate registration, login and their password-hashing RSS from the measured backend.
        with running_backend(options.target, None, options.variant, postgres=postgres,
                             secret_pattern=ACCOUNT_SECRET, executable=executable,
                             gc_epochs=[] if options.gc_probe else None, event_loop_probe=probe) as port:
            accounts = [SoakAccount(port, i, options.refresh_seconds, context) for i in range(options.accounts)]
        if len({account.subject for account in accounts}) != len(accounts):
            raise RuntimeError("Expected distinct accounts")
        token = None
    if options.combine_profile_rename:
        diagnostics["combined_profile_rename"] = True
    if options.profile_commit_window:
        install_commit_probe(sql)
    origin = context.RawValue("d", -1) if context else ctypes.c_double(-1)
    barrier = (context or threading).Barrier(options.workers, action=partial(start_load, origin), timeout=30)
    total = Samples(context=context)
    reads = Samples(context=context)
    writes = Samples(context=context)
    by_group = {}
    if options.hot_percent:
        by_group = {group: {phase: Samples(context=context) for phase in ("read", "write")}
                    for group in ("hot", "others")}
    started = workload_time()
    duration = options.hours * 3600
    pids = []
    counters = {}

    def on_start(pid):
        pids.append(pid)

    with running_backend(options.target, token, options.variant, postgres=postgres, redis=redis,
                         on_start=on_start, executable=executable, settings=backend_settings(options), gc_epochs=epochs,
                         secret_pattern=ACCOUNT_SECRET if accounts else None, database_counters=counters,
                         stream_logs=options.stream_logs, event_loop_probe=probe) as port:
        pid = pids[0] if pids else None
        sampler = None
        if pid is not None and options.sample_interval > 0:
            sampler = ProcessSampler(pid, options.sample_interval).start()
        try:
            run = partial(worker, options=options, port=port, token=token, accounts=accounts, barrier=barrier,
                          origin=origin, total=total, reads=reads, writes=writes, by_group=by_group)
            if context:
                # Locks, condition variables and shared memory must travel at spawn, not via the task queue.
                executor = ProcessPoolExecutor(options.workers, mp_context=context, initializer=init_worker,
                                               initargs=(run, options.client_cpus))
                run = run_worker
            else:
                executor = ThreadPoolExecutor(options.workers)
            observer = sample_profile_locks(postgres, diagnostics) if options.profile_locks else nullcontext()
            with executor as pool, observer:
                worker_results = list(pool.map(run, range(options.workers)))

            if options.gc_probe:
                gc_cpu = gc_thread_cpu_ms(pid)
            load_started = origin.value if origin.value >= 0 else None
            ended = max(result["ended"] for result in worker_results)
            # At low rates the final scheduled pair may finish well before the window ends.
            if options.pairs_per_second and not any(r["errors"] or r["other_errors"] for r in worker_results):
                remaining = load_started + duration - workload_time()
                if remaining > 0:
                    time.sleep(remaining)
                ended = max(ended, load_started + duration)
            # For process clients exclude shutdown and IPC. Keep the original thread timer.
            if not context:
                ended = workload_time()
            load_seconds = ended - load_started if load_started is not None else None

            readiness_failures = 0
            readiness_errors = []
            final = http.client.HTTPConnection("127.0.0.1", port, timeout=8)
            try:
                final.request("GET", "/ready")
                response = final.getresponse()
                if response.status != 200:
                    readiness_failures += 1
                    readiness_errors.append(f"final readiness: HTTP {response.status}")
                response.read()
            except Exception as exc:
                readiness_failures += 1
                readiness_errors.append(f"final readiness: {type(exc).__name__}: {str(exc)[:200]}")
            finally:
                final.close()
        finally:
            if sampler is not None:
                process_summary = sampler.stop()
            elif pid is None:
                process_summary = empty_process_metrics(
                    "backend PID was not reported by running_backend on_start"
                )
            else:
                process_summary = empty_process_metrics("sampling disabled by --sample-interval 0")
            # Capture the process high-water mark before shutdown, even for peaks between samples.
            high_water = rss_high_water_kib(pid) if sampler is not None else None

    elapsed = workload_time() - started
    total_count, total_values = total.snapshot()
    total_attempts = sum(result["attempts"] for result in worker_results)
    errors = sum(result["errors"] for result in worker_results)
    other_errors = sum(result["other_errors"] for result in worker_results)
    error_samples = []
    for result in worker_results:
        error_samples.extend(result["error_samples"])
    error_samples.extend(readiness_errors)
    if not total_attempts and not other_errors:
        other_errors += 1
        error_samples.append("No profile RPCs attempted during the load window")
    pairs = [sum(result["pairs"][i] for result in worker_results) for i in range(len(accounts))]
    if accounts:
        expected = {account.subject: count for account, count in zip(accounts, pairs)}
        if not account_history_matches(sql, expected):
            other_errors += 1
            error_samples.append("Missing account traffic or unexpected profile history")
        sessions = sql("-Atc", """
            SELECT s.user_id, count(DISTINCT s.id), count(r.digest)
            FROM kotandem.sessions s LEFT JOIN kotandem.used_refresh r ON r.session_id = s.id
            GROUP BY s.user_id
        """).splitlines()
        if dict(row.split("|", 1) for row in sessions) != {a.subject: f"1|{a.refreshes}" for a in accounts}:
            other_errors += 1
            error_samples.append("Unexpected session or refresh count")
    error_rate = round(errors / total_attempts, 6) if total_attempts else 0.0
    expected_rpcs = total_attempts + sum(account.refreshes for account in accounts)
    if options.profile_commit_window:
        diagnostics["profile_commit_window"] = profile_commit_window(sql, sum(r["write_ok"] for r in worker_results))
    if options.gc_probe:
        diagnostics["gc_timing"] = gc_summary(epochs, {
            phase: [pair for result in worker_results for pair in result["intervals"][phase]]
            for phase in ("read", "write")
        }, cpu_ms=gc_cpu, heap_mib=options.gc_heap_mib)
    return {
        "target": options.target,
        **diagnostics,
        "variant": options.variant,
        "backend": executable.stem if executable else "native",
        "storage": options.storage,
        "accounts": len(accounts),
        "auth_schema": options.auth_schema,
        "pairs_per_account": pairs,
        "refresh_seconds": options.refresh_seconds if accounts else None,
        "refreshes_per_account": [a.refreshes for a in accounts],
        "hot_percent": options.hot_percent,
        "account_latency_ms": {
            group: {phase: latency_summary(samples) for phase, samples in phases.items()}
            for group, phases in by_group.items()
        },
        "gc_trigger_percent": options.gc_trigger_percent,
        "pool_size": options.pool_size,
        "rust_workers": options.rust_workers,
        "malloc_arenas": options.malloc_arenas,
        "rss_high_water_kib": high_water,
        "database": counters if counters.get("rpc_total") == expected_rpcs else None,
        "history_trigger": options.history_trigger if postgres else None,
        "idempotency_schema": options.idempotency_schema if postgres else None,
        "pairs_per_second": options.pairs_per_second,
        "hours": options.hours,
        "workers": options.workers,
        "client": "processes" if options.processes else "threads",
        "stream_logs": options.stream_logs,
        "reuse_profile_transaction": options.reuse_profile_transaction,
        "prepare_profile_transaction": options.prepare_profile_transaction,
        "client_cpus": options.client_cpus,
        "service_cpus": options.service_cpus,
        "requests": total_count,
        "elapsed_seconds": round(elapsed, 3),
        "load_seconds": round(load_seconds, 6) if load_seconds is not None else None,
        "load_requests_per_second": round(total_count / load_seconds, 3) if load_seconds else None,
        "p50_ms": percentile(total_values, 0.50),
        "p95_ms": percentile(total_values, 0.95),
        "p99_ms": percentile(total_values, 0.99),
        "attempts": total_attempts,
        "read_attempts": sum(result["read_attempts"] for result in worker_results),
        "write_attempts": sum(result["write_attempts"] for result in worker_results),
        "read_requests": sum(result["read_ok"] for result in worker_results),
        "write_requests": sum(result["write_ok"] for result in worker_results),
        "errors": errors,
        "read_errors": sum(result["read_errors"] for result in worker_results),
        "write_errors": sum(result["write_errors"] for result in worker_results),
        "other_errors": other_errors,
        "readiness_failures": readiness_failures,
        "error_rate": error_rate,
        "error_samples": error_samples[:10],
        "latency_ms": {
            "total": latency_summary(total),
            "read": latency_summary(reads),
            "write": latency_summary(writes),
        },
        "rss_kib": process_summary["rss_kib"],
        "threads": process_summary["threads"],
        "file_descriptors": process_summary["file_descriptors"],
        "connections": process_summary["connections"],
        "sample_interval_seconds": options.sample_interval,
        "subscriptions": None,
        "backlog": None,
        "notes": [
            "subscriptions and backlog are not collected: the HTTP soak workload opens no "
            "WebSocket subscription and the backend exposes no reliable backlog gauge"
        ],
    }


def finish(result):
    print(json.dumps(result), flush=True)
    failures = result["errors"] + result["other_errors"] + result["readiness_failures"]
    if failures:
        print(
            "Soak workload failed: {} RPC error(s), {} other error(s), {} readiness failure(s)".format(
                result["errors"], result["other_errors"], result["readiness_failures"]
            ),
            file=sys.stderr,
        )
        raise SystemExit(1)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("target", choices=["linuxX64", "linuxArm64", "macosArm64"])
    parser.add_argument("--variant", choices=["debug", "release"], default="debug")
    parser.add_argument("--event-loop-probe", type=Path, metavar="EXECUTABLE",
                        help="exercise the test-only Native loopback engine including account setup (diagnostic only)")
    parser.add_argument("--executable", type=Path, help="trusted backend binary of the same target and variant")
    parser.add_argument("--storage", choices=["memory", "postgres", "redis"], default="postgres")
    parser.add_argument("--idempotency-schema", choices=["009", "014"],
                        help="tenant keys only (009) or install the combined lock and lookup function (014)")
    parser.add_argument("--history-trigger", choices=["003", "012"],
                        help="PostgreSQL history trigger migration to benchmark (default: 012)")
    parser.add_argument("--hours", type=float, default=24.0,
                        help="workload duration per scenario; the release gate uses 24")
    parser.add_argument("--workers", type=int, default=4)
    parser.add_argument("--accounts", type=int, help="1..30 real test accounts, distributed across workers")
    parser.add_argument("--auth-schema", choices=["002", "013"],
                        help="account tables only (002) or add the active session view (013, PostgreSQL 15+)")
    parser.add_argument("--refresh-seconds", type=int, help="rotate active account sessions every 1..720 s (default 720)")
    parser.add_argument("--hot-percent", type=int, help="share of pairs for the first account (1..99 percent)")
    parser.add_argument("--profile-commit-window", action="store_true",
                        help="measure BEFORE UPDATE to commit timestamp in an isolated cluster (diagnostic only)")
    parser.add_argument("--profile-locks", action="store_true",
                        help="Sample active PostgreSQL profile UPDATE lock waits every 5 ms (diagnostic only)")
    parser.add_argument("--processes", action="store_true", help="Use one client process per worker")
    parser.add_argument("--combine-profile-rename", action="store_true",
                        help="test-only PostgreSQL update and idempotency write experiment")
    parser.add_argument("--prepare-profile-transaction", action="store_true",
                        help="prepare the selected audited statements per PostgreSQL connection (requires reuse)")
    parser.add_argument("--reuse-profile-transaction", action="store_true",
                        help="allow session reuse for the audited PostgreSQL 014 profile write sequence")
    parser.add_argument("--stream-logs", action="store_true",
                        help="scan measured server stdout continuously, retaining only the ready and last RPC lines")
    add_backend_options(parser)
    pacing = parser.add_mutually_exclusive_group()
    pacing.add_argument("--pause", type=float, default=0.0)
    pacing.add_argument("--pairs-per-second", type=int,
                        help="target read/write pairs per second across all workers, skipping missed periods")
    parser.add_argument("--health-interval", type=int, default=500)
    parser.add_argument("--sample-interval", type=float, default=1.0,
                        help="seconds between server RSS/file-descriptor/connection samples (0 disables)")
    options = parser.parse_args()
    if options.accounts is not None and not 1 <= options.accounts <= 30:
        parser.error("--accounts requires 1..30 accounts (60 registration/login attempts per minute)")
    if options.auth_schema and not options.accounts:
        parser.error("--auth-schema requires --accounts")
    if options.refresh_seconds is not None and (not options.accounts or not 1 <= options.refresh_seconds <= 720):
        parser.error("--refresh-seconds requires --accounts and 1..720 seconds")
    options.refresh_seconds = options.refresh_seconds or 720
    if options.hot_percent is not None and (not 1 <= options.hot_percent <= 99 or (options.accounts or 0) < 2):
        parser.error("--hot-percent requires 1..99 and at least two accounts")
    check_backend_options(parser, options)
    if options.profile_commit_window and (
        options.storage != "postgres" or not 0 < options.hours * 3600 <= 60 or options.gc_probe
    ):
        parser.error("--profile-commit-window requires a separate PostgreSQL run of at most 60 seconds without --gc-probe")
    if options.profile_locks and (options.storage != "postgres" or options.hours * 3600 > 60 or options.gc_probe):
        parser.error("--profile-locks requires a separate PostgreSQL run of at most 60 seconds without --gc-probe")
    if options.prepare_profile_transaction and not options.reuse_profile_transaction:
        parser.error("--prepare-profile-transaction requires --reuse-profile-transaction")
    if options.combine_profile_rename and not options.reuse_profile_transaction:
        parser.error("--combine-profile-rename requires --reuse-profile-transaction")
    if options.reuse_profile_transaction and (options.storage != "postgres" or options.idempotency_schema == "009"):
        parser.error("--reuse-profile-transaction requires PostgreSQL storage with schema 014")
    if options.storage == "memory" and options.accounts:
        parser.error("--accounts require PostgreSQL storage")
    if options.pairs_per_second is not None and options.pairs_per_second <= 0:
        parser.error("--pairs-per-second must be positive")
    if options.storage == "memory" and options.idempotency_schema:
        parser.error("--idempotency-schema requires PostgreSQL storage")
    if options.storage == "memory" and options.history_trigger:
        parser.error("--history-trigger requires PostgreSQL storage")
    if options.event_loop_probe is not None:
        if (options.variant != "release" or options.storage == "redis" or options.workers > 32
                or options.hours * 3600 > 60 or options.executable or options.gc_probe
                or options.combine_profile_rename or options.profile_commit_window or options.profile_locks):
            parser.error("--event-loop-probe requires a separate memory or PostgreSQL release run, <=32 clients and <=60 s")
        options.event_loop_probe = options.event_loop_probe.resolve()
        if not options.event_loop_probe.is_file() or not os.access(options.event_loop_probe, os.X_OK):
            parser.error("Expected an executable event loop probe")
    if options.executable is not None:
        options.executable = options.executable.resolve()
        if not options.executable.is_file() or not os.access(options.executable, os.X_OK):
            parser.error("Expected an executable backend file")
    if (not math.isfinite(options.hours * 3600) or not options.hours > 0 or not 1 <= options.workers <= 256
            or not math.isfinite(options.pause) or options.pause < 0
            or not math.isfinite(options.sample_interval) or options.sample_interval < 0):
        parser.error("Require positive hours, 1..256 workers, non-negative pause and sample interval")
    with service_affinity(options):
        run_scenarios(options, parser)


def run_scenarios(options, parser):
    token = secrets.token_hex(32)
    if options.storage == "memory":
        finish(workload(options, token))
        return
    with isolated_postgres(track_commits=options.profile_commit_window) as (_, info, sql, _):
        for name in ("001_users.sql", "003_user_updates.sql", "004_user_notifications.sql",
                     "005_user_update_partitions.sql", "006_idempotency.sql", "007_outbox.sql",
                     "008_outbox_leases.sql", "009_idempotency_tenant.sql"):
            sql("-f", ROOT / "samples/backend/sql" / name)
        if options.accounts:
            sql("-f", ROOT / "samples/backend/sql/002_auth.sql")
            supports_view = int(sql("-Atc", "SHOW server_version_num")) >= 150000
            options.auth_schema = options.auth_schema or ("013" if supports_view else "002")
            if options.auth_schema == "013":
                if not supports_view:
                    parser.error("--auth-schema 013 requires PostgreSQL 15 or later")
                sql("-f", ROOT / "samples/backend/sql/013_active_sessions.sql")
        options.history_trigger = options.history_trigger or "012"
        if options.history_trigger == "012":
            sql("-f", ROOT / "samples/backend/sql/012_user_update_window.sql")
        options.idempotency_schema = options.idempotency_schema or "014"
        if options.idempotency_schema == "014":
            sql("-f", ROOT / "samples/backend/sql/014_idempotency_lookup.sql")
        if options.storage == "postgres":
            finish(workload(options, token, postgres=info, sql=sql))
        else:
            with isolated_redis() as (path, _, _):
                finish(workload(options, token, postgres=info, redis=(path, "soak"), sql=sql))


if __name__ == "__main__":
    main()
