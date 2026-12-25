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
JSON fields include ``rss_kib``, ``file_descriptors``, ``connections`` (each with
start/end/max), ``latency_ms`` (total/read/write), ``error_rate``, ``errors``,
``subscriptions`` and ``backlog``.
"""
import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager, nullcontext
import http.client
import json
import math
import os
from pathlib import Path
import random
import re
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


def _linux_rss_kib(pid, field="VmRSS"):
    text = _read_text("/proc/{}/status".format(pid))
    if text is None:
        return None
    for line in text.splitlines():
        if line.startswith(field + ":"):
            parts = line.split()
            if len(parts) >= 2:
                try:
                    return int(parts[1])
                except ValueError:
                    return None
    return None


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
        while time.monotonic() < deadline:
            yield
        return
    # Derive each due time from the shared origin to avoid cumulative drift on long runs.
    slot = index
    while True:
        due = started + slot / pairs_per_second
        if due >= deadline:
            break
        now = time.monotonic()
        if now < due:
            time.sleep(due - now)
            now = time.monotonic()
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


class SoakAccount:
    """Share a session between workers, rotating only between complete read/write pairs."""

    def __init__(self, port, index, refresh_seconds=720):
        password = secrets.token_hex(24)
        credentials = json.dumps({"credentials": {"login": f"soak{index}", "password": password}}).encode()
        if account_rpc(port, "register", credentials) is not True:
            raise RuntimeError("Account registration failed")
        self.subject = None
        self.condition = threading.Condition()
        self.active = 0
        self.refreshes = 0
        self.refresh_seconds = refresh_seconds
        self._install(account_rpc(port, "login", credentials))
        self.read_body = json.dumps({"id": self.subject}).encode()

    def _install(self, session):
        subject = session["userId"]
        if not isinstance(subject, str) or not subject or self.subject not in (None, subject):
            raise RuntimeError("Unexpected session identity")
        access, refresh = session["accessToken"], session["refreshToken"]
        if not all(isinstance(value, str) and re.fullmatch(r"[0-9a-f]{64}", value) for value in (access, refresh)):
            raise RuntimeError("Missing session credentials")
        self.subject = subject
        self.bearer = "Bearer " + access
        self.refresh_token = refresh
        self.renew_at = time.monotonic() + self.refresh_seconds

    @contextmanager
    def authorization(self, port):
        with self.condition:
            while time.monotonic() >= self.renew_at:
                if self.active:
                    self.condition.wait()
                    continue
                if self.refresh_token is None:
                    raise RuntimeError("Previous refresh failed")
                body = json.dumps({"grant": {"refreshToken": self.refresh_token}}).encode()
                # A lost response may already have consumed the token. Never submit it twice.
                self.refresh_token = None
                self._install(account_rpc(port, "refresh", body))
                self.refreshes += 1
                break
            self.active += 1
        try:
            yield self.bearer
        finally:
            with self.condition:
                self.active -= 1
                if not self.active:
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


def add_backend_options(parser):
    parser.add_argument("--gc-trigger-percent", type=int, help="backend GC trigger override (51..100)")
    parser.add_argument("--pool-size", type=int, help="PostgreSQL pool size override (1..256)")
    parser.add_argument("--malloc-arenas", type=int, help="set MALLOC_ARENA_MAX for a Linux glibc backend only")


def check_backend_options(parser, options):
    if options.gc_trigger_percent is not None and not 51 <= options.gc_trigger_percent <= 100:
        parser.error("--gc-trigger-percent requires 51..100")
    if options.pool_size is not None and not 1 <= options.pool_size <= 256:
        parser.error("--pool-size requires 1..256")
    if options.malloc_arenas is not None and (not options.target.startswith("linux") or options.malloc_arenas < 1):
        parser.error("--malloc-arenas requires a Linux target and a positive count")
    if options.pool_size and options.storage in ("memory", "all"):
        parser.error("--pool-size requires PostgreSQL storage")


def backend_settings(options):
    settings = {}
    if options.gc_trigger_percent is not None:
        settings["KOTANDEM_GC_TRIGGER_PERCENT"] = str(options.gc_trigger_percent)
    if options.pool_size is not None:
        settings["KOTANDEM_PG_POOL_SIZE"] = str(options.pool_size)
    if options.malloc_arenas is not None:
        # Limit only the measured Linux backend. Leave PostgreSQL and the load generator alone.
        settings["MALLOC_ARENA_MAX"] = str(options.malloc_arenas)
    return settings


def workload(options, token, postgres=None, redis=None, sql=None):
    accounts = []
    if options.accounts:
        # Isolate registration, login and their password-hashing RSS from the measured backend.
        with running_backend(options.target, None, options.variant, postgres=postgres,
                             secret_pattern=ACCOUNT_SECRET, executable=options.executable) as port:
            accounts = [SoakAccount(port, i, options.refresh_seconds) for i in range(options.accounts)]
        if len({account.subject for account in accounts}) != len(accounts):
            raise RuntimeError("Expected distinct accounts")
        token = None
    load_started = None

    def start_load():
        nonlocal load_started
        load_started = time.monotonic()

    barrier = threading.Barrier(options.workers, action=start_load, timeout=30)
    total = Samples()
    reads = Samples()
    writes = Samples()
    by_group = {}
    if options.hot_percent:
        by_group = {group: {"read": Samples(), "write": Samples()} for group in ("hot", "others")}
    started = time.monotonic()
    duration = options.hours * 3600
    pids = []
    counters = {}

    def on_start(pid):
        pids.append(pid)

    with running_backend(options.target, token, options.variant, postgres=postgres, redis=redis,
                         on_start=on_start, executable=options.executable, settings=backend_settings(options),
                         secret_pattern=ACCOUNT_SECRET if accounts else None, database_counters=counters) as port:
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

                def call(method, body, extra=None):
                    request_headers = dict(headers)
                    if extra:
                        request_headers.update(extra)
                    before = time.perf_counter()
                    connection.request("POST", "/rpc/" + method, body, request_headers)
                    response = connection.getresponse()
                    payload = response.read()
                    return response.status, payload, (time.perf_counter() - before) * 1000

                def attempt(phase, method, body, extra=None, expected_username=None):
                    stats["attempts"] += 1
                    stats[phase + "_attempts"] += 1
                    status = None
                    try:
                        status, payload, latency = call(method, body, extra)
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
                    deadline = load_started + duration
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
                            time.sleep(min(options.pause, max(0, deadline - time.monotonic())))
                except RpcFailure:
                    pass
                except Exception as exc:
                    stats["other_errors"] += 1
                    stats["error_samples"].append(f"worker: {type(exc).__name__}")
                finally:
                    connection.close()
                return stats

            with ThreadPoolExecutor(options.workers) as pool:
                worker_results = list(pool.map(worker, range(options.workers)))

            # At low rates the final scheduled pair may finish well before the window ends.
            if options.pairs_per_second and not any(r["errors"] or r["other_errors"] for r in worker_results):
                remaining = load_started + duration - time.monotonic()
                if remaining > 0:
                    time.sleep(remaining)
            load_seconds = time.monotonic() - load_started if load_started is not None else None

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

    elapsed = time.monotonic() - started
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
    return {
        "target": options.target,
        "variant": options.variant,
        "backend": options.executable.stem if options.executable else "native",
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
        "malloc_arenas": options.malloc_arenas,
        "rss_high_water_kib": high_water,
        "database": counters if counters.get("rpc_total") == expected_rpcs else None,
        "history_trigger": options.history_trigger if postgres else None,
        "pairs_per_second": options.pairs_per_second,
        "hours": options.hours,
        "workers": options.workers,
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
    parser.add_argument("--executable", type=Path, help="trusted backend binary of the same target and variant")
    parser.add_argument("--storage", choices=["memory", "postgres", "redis"], default="postgres")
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
    if options.storage == "memory" and options.accounts:
        parser.error("--accounts require PostgreSQL storage")
    if options.pairs_per_second is not None and options.pairs_per_second <= 0:
        parser.error("--pairs-per-second must be positive")
    if options.storage == "memory" and options.history_trigger:
        parser.error("--history-trigger requires PostgreSQL storage")
    if options.executable is not None:
        options.executable = options.executable.resolve()
        if not options.executable.is_file() or not os.access(options.executable, os.X_OK):
            parser.error("Expected an executable backend file")
    if (not math.isfinite(options.hours * 3600) or not options.hours > 0 or not 1 <= options.workers <= 256
            or not math.isfinite(options.pause) or options.pause < 0
            or not math.isfinite(options.sample_interval) or options.sample_interval < 0):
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
        if options.storage == "postgres":
            finish(workload(options, token, postgres=info, sql=sql))
        else:
            with isolated_redis() as (path, _, _):
                finish(workload(options, token, postgres=info, redis=(path, "soak"), sql=sql))


if __name__ == "__main__":
    main()
