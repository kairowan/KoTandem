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

JSON fields include ``rss_kib``, ``file_descriptors``, ``connections`` (each with
start/end/max), ``latency_ms`` (total/read/write), ``error_rate``, ``errors``,
``subscriptions`` and ``backlog``.
"""
import argparse
from concurrent.futures import ThreadPoolExecutor
import http.client
import json
import math
import os
import secrets
import shutil
import subprocess
import sys
import threading
import time

from test_native import ROOT, running_backend
from test_postgres import isolated_postgres
from test_redis import isolated_redis


FIELD_NAMES = ("rss_kib", "file_descriptors", "connections")


def percentile(samples, fraction):
    if not samples:
        return 0.0
    ordered = sorted(samples)
    return round(ordered[max(0, math.ceil(len(ordered) * fraction) - 1)], 3)


class Samples:
    """Bounded, thread-safe reservoir so a long run cannot grow memory without a limit."""

    def __init__(self, limit=100_000):
        self.limit = limit
        self.values = []
        self.count = 0
        self._lock = threading.Lock()

    def add(self, value):
        with self._lock:
            self.count += 1
            if len(self.values) < self.limit:
                self.values.append(value)
            else:
                slot = secrets.randbelow(self.count)
                if slot < self.limit:
                    self.values[slot] = value

    def snapshot(self):
        with self._lock:
            return self.count, list(self.values)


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


def _linux_rss_kib(pid):
    text = _read_text("/proc/{}/status".format(pid))
    if text is None:
        return None
    for line in text.splitlines():
        if line.startswith("VmRSS:"):
            parts = line.split()
            if len(parts) >= 2:
                try:
                    return int(parts[1])
                except ValueError:
                    return None
    return None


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

    rss = _linux_rss_kib(pid) if linux else None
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
        self._values = {name: [] for name in FIELD_NAMES}
        self._sources = {}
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
                self._values[name].append(entry["value"])
                self._sources.setdefault(name, entry["source"])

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
        result = {}
        with self._lock:
            values = {name: list(self._values[name]) for name in FIELD_NAMES}
            sources = dict(self._sources)
        for name in FIELD_NAMES:
            measured = values[name]
            if not measured:
                result[name] = {
                    "available": False,
                    "start": None,
                    "end": None,
                    "max": None,
                    "samples": 0,
                    "source": sources.get(name),
                    "reason": "no sample available from platform tools ({})".format(sys.platform),
                }
            else:
                result[name] = {
                    "available": True,
                    "start": measured[0],
                    "end": measured[-1],
                    "max": max(measured),
                    "min": min(measured),
                    "samples": len(measured),
                    "source": sources.get(name),
                }
        return result


class RpcFailure(Exception):
    """Marker for a worker exception already counted as a failed RPC attempt."""


def workload(options, token, postgres=None, redis=None):
    headers = {"Content-Type": "application/json", "Authorization": "Bearer " + token}
    barrier = threading.Barrier(options.workers, timeout=30)
    total = Samples()
    reads = Samples()
    writes = Samples()
    started = time.monotonic()
    deadline = started + options.hours * 3600
    pids = []

    def on_start(pid):
        pids.append(pid)

    with running_backend(options.target, token, options.variant, postgres=postgres, redis=redis,
                         on_start=on_start) as port:
        pid = pids[0] if pids else None
        sampler = None
        if pid is not None and options.sample_interval > 0:
            sampler = ProcessSampler(pid, options.sample_interval).start()
        try:
            def worker(index):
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
                    "error_samples": [],
                }
                connection = http.client.HTTPConnection("127.0.0.1", port, timeout=10)
                sequence = index

                def call(method, body, extra=None):
                    request_headers = dict(headers)
                    if extra:
                        request_headers.update(extra)
                    before = time.perf_counter()
                    connection.request("POST", "/rpc/" + method, body, request_headers)
                    response = connection.getresponse()
                    payload = response.read()
                    if response.status != 200:
                        raise RuntimeError(f"{method}: HTTP {response.status}: {payload[:120]!r}")
                    return payload, (time.perf_counter() - before) * 1000

                def attempt(phase, method, body, extra=None):
                    stats["attempts"] += 1
                    stats[phase + "_attempts"] += 1
                    try:
                        _, latency = call(method, body, extra)
                    except Exception as exc:
                        stats["errors"] += 1
                        stats[phase + "_errors"] += 1
                        # Retain only bounded stable text, never tokens or payload values.
                        stats["error_samples"].append(
                            f"{phase} {method}: {type(exc).__name__}: {str(exc)[:200]}"
                        )
                        raise RpcFailure()
                    total.add(latency)
                    if phase == "read":
                        reads.add(latency)
                    else:
                        writes.add(latency)
                    stats[phase + "_ok"] += 1

                try:
                    barrier.wait()
                    while time.monotonic() < deadline:
                        sequence += options.workers
                        username = f"Soak-{sequence % 1000000}"
                        attempt("read", "v1.user.get", b'{"id":"10001"}')
                        key = secrets.token_hex(16)
                        payload = json.dumps({"id": "10001", "request": {"username": username}}).encode()
                        attempt("write", "v1.user.update", payload, {"Idempotency-Key": key})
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
                            time.sleep(options.pause)
                except RpcFailure:
                    pass
                except Exception as exc:
                    stats["other_errors"] += 1
                    stats["error_samples"].append(
                        f"health: {type(exc).__name__}: {str(exc)[:200]}"
                    )
                finally:
                    connection.close()
                return stats

            with ThreadPoolExecutor(options.workers) as pool:
                worker_results = list(pool.map(worker, range(options.workers)))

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

    elapsed = time.monotonic() - started
    total_count, total_values = total.snapshot()
    total_attempts = sum(result["attempts"] for result in worker_results)
    errors = sum(result["errors"] for result in worker_results)
    other_errors = sum(result["other_errors"] for result in worker_results)
    error_samples = []
    for result in worker_results:
        error_samples.extend(result["error_samples"])
    error_samples.extend(readiness_errors)
    error_rate = round(errors / total_attempts, 6) if total_attempts else 0.0
    return {
        "target": options.target,
        "variant": options.variant,
        "storage": options.storage,
        "hours": options.hours,
        "workers": options.workers,
        "requests": total_count,
        "elapsed_seconds": round(elapsed, 3),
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
    parser.add_argument("--storage", choices=["memory", "postgres", "redis"], default="postgres")
    parser.add_argument("--hours", type=float, default=24.0,
                        help="workload duration per scenario; the release gate uses 24")
    parser.add_argument("--workers", type=int, default=4)
    parser.add_argument("--pause", type=float, default=0.0)
    parser.add_argument("--health-interval", type=int, default=500)
    parser.add_argument("--sample-interval", type=float, default=1.0,
                        help="seconds between server RSS/file-descriptor/connection samples (0 disables)")
    options = parser.parse_args()
    if (not options.hours > 0 or not 1 <= options.workers <= 256 or options.pause < 0
            or options.sample_interval < 0):
        parser.error("Require positive hours, 1..256 workers, non-negative pause and sample interval")
    token = secrets.token_hex(32)
    if options.storage == "memory":
        finish(workload(options, token))
        return
    with isolated_postgres() as (_, info, sql, _):
        for name in ("001_users.sql", "003_user_updates.sql", "004_user_notifications.sql",
                     "005_user_update_partitions.sql", "006_idempotency.sql", "007_outbox.sql",
                     "008_outbox_leases.sql", "009_idempotency_tenant.sql"):
            sql("-f", ROOT / "samples/backend/sql" / name)
        if options.storage == "postgres":
            finish(workload(options, token, postgres=info))
        else:
            with isolated_redis() as (path, _, _):
                finish(workload(options, token, postgres=info, redis=(path, "soak")))


if __name__ == "__main__":
    main()
