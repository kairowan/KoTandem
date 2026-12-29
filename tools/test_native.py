"""Exercise the loopback server and typed client as two real Native processes."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager, nullcontext
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
import re
from pathlib import Path
import secrets
import select
import signal
import subprocess
import tempfile
import time
from threading import Thread


ROOT = Path(__file__).resolve().parents[1]


def wait_for_port(server, log, poll_interval=0.05):
    deadline = time.monotonic() + 20
    with open(log, encoding="utf-8") as stream:
        while time.monotonic() < deadline and server.poll() is None:
            offset = stream.tell()
            line = stream.readline()
            if not line.endswith("\n"):
                stream.seek(offset)
                time.sleep(poll_interval)
            else:
                # Ktor can write its own startup message before its newline on the same stream.
                ready = re.search(r'"event":"server\.ready","port":([0-9]{1,5})[,}]', line)
                if ready and 1 <= int(ready[1]) <= 65535:
                    return int(ready[1])
    raise RuntimeError("Native server did not become ready")


def exercise(port, client, token):
    def rpc(method, body, status, error, auth=token, content="application/json", chunked=False):
        headers = {"Content-Type": content}
        if auth:
            headers["Authorization"] = "Bearer " + auth
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=8)
        try:
            conn.request("POST", "/rpc/" + method, [body] if chunked else body, headers,
                         encode_chunked=chunked)
            response = conn.getresponse()
            assert response.status == status, (method, status, response.status)
            assert json.loads(response.read()) == {"code": error}
        finally:
            conn.close()

    def call(*args, credential=token):
        return subprocess.run([client, str(port), *args], env=process_env(credential),
                              capture_output=True, timeout=15, text=True)

    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=8)
    try:
        conn.request("GET", "/health")
        response = conn.getresponse()
        assert response.status == 200 and json.loads(response.read()) == {"status": "ok"}
        conn.request("GET", "/ready")
        response = conn.getresponse()
        assert response.status == 200 and response.getheader("Cache-Control") == "no-store"
        assert json.loads(response.read()) == {"status": "ready"}
    finally:
        conn.close()
    first = call()
    assert first.returncode == 0 and json.loads(first.stdout) == {"id": "10001", "username": "Ada"}
    denied = call(credential="invalid")
    assert denied.returncode == 1 and denied.stdout.strip() == "unauthenticated"
    rpc("v1.user.get", b'{}', 401, "unauthenticated", auth=None)
    rpc("v1.user.get", b'{"id":"2"}', 403, "forbidden")
    rpc("v1.user.unknown", b'{}', 404, "not_found")
    rpc("v1.user.get", b'{}', 415, "unsupported_media_type", content="text/plain")
    rpc("v1.user.get", b'{"id":"\xff"}', 400, "invalid_request")
    rpc("v1.user.get", b'{', 400, "invalid_request")
    rpc("v1.user.get", b'{}', 400, "invalid_request")
    rpc("v1.user.update", b'{"id":"10001","request":{"username":"Eve","role":"admin"}}',
        400, "invalid_request")
    for chunked in (False, True):
        rpc("v1.user.get", b' ' * 65537, 413, "payload_too_large", chunked=chunked)
    assert json.loads(call().stdout)["username"] == "Ada"
    denied = subprocess.run([client, "--watch", str(port), "1"], env=process_env("invalid"),
                            capture_output=True, timeout=12, text=True)
    assert denied.returncode == 1 and denied.stdout.strip() == "unauthenticated"
    watcher = subprocess.Popen([client, "--watch", str(port), "3"], env=process_env(token),
                               stdout=subprocess.PIPE, text=True)
    try:
        assert select.select([watcher.stdout], [], [], 12)[0], "Missing initial snapshot"
        assert json.loads(watcher.stdout.readline()) == {"id": "10001", "username": "Ada"}
        for name in ("KoTandem", "林音"):
            result = call(name)
            assert result.returncode == 0 and json.loads(result.stdout)["username"] == name
        rest, _ = watcher.communicate(timeout=15)
        assert watcher.returncode == 0
        assert [json.loads(line)["username"] for line in rest.splitlines()] == ["KoTandem", "林音"]
    finally:
        if watcher.poll() is None:
            watcher.kill()
            watcher.wait()
    result = call()
    assert result.returncode == 0 and json.loads(result.stdout) == {"id": "10001", "username": "林音"}


def process_env(token):
    env = {k: v for k, v in os.environ.items() if not k.startswith(("PG", "KOTANDEM_"))
           or k in ("KOTANDEM_LIBPQ", "KOTANDEM_LIBCRYPTO")}
    # Never inherit a developer's application-local.yaml, even when running from the SDK root.
    env["KOTANDEM_CONFIG"] = str(ROOT / "tools/fixtures/server.yaml")
    env["KOTANDEM_CLIENT_CONFIG"] = str(ROOT / "tools/fixtures/client.yaml")
    if token is not None:
        env["KOTANDEM_TOKEN"] = token
    return env


def binary(name, target, variant="debug"):
    return ROOT / "samples" / name / "build/bin" / target / (variant + "Executable") / (name + ".kexe")


def database_delta(ready, completed):
    """Export only cumulative counters between readiness and the final RPC log snapshot."""
    keys = ("pool_acquired_total", "pool_wait_us_total", "pool_timeouts_total", "pool_cancelled_total",
            "sql_total", "sql_duration_us_total", "transactions_total", "transaction_duration_us_total")
    first, last = ready.get("database"), completed.get("database")
    if not isinstance(first, dict) or not isinstance(last, dict):
        return {}
    result = {}
    for key in keys:
        before, after = first.get(key), last.get(key)
        if type(before) is not int or type(after) is not int or not 0 <= before <= after:
            return {}
        result[key] = after - before
    count = completed.get("rpc_total")
    if ready.get("rpc_total") != 0 or type(count) is not int or count <= 0:
        return {}
    return dict(result, rpc_total=count)


def check_log_privacy(line, private, secret_pattern):
    if any(value in line for value in private) or (secret_pattern and secret_pattern.search(line)):
        raise AssertionError("Private data in backend logs")


def stream_snapshots(source, log, private, secret_pattern):
    """Drain soak stdout continuously. Publish readiness immediately and retain the last RPC for counters."""
    ready = False
    final = None
    with source:
        for raw in source:
            line = raw.decode("utf-8")
            check_log_privacy(line, private, secret_pattern)
            if not raw.endswith(b"\n"):
                raise AssertionError("Incomplete backend log line")
            if not ready and '"event":"server.ready"' in line:
                log.write(raw)
                log.flush()
                ready = True
            elif '"event":"rpc.completed"' in line:
                final = raw
    if final is not None:
        log.write(final)
        log.flush()


@contextmanager
def running_backend(target, token, variant="debug", postgres=None, sensitive=(), events=None, redis=None,
                    settings=None, stop_signal=signal.SIGTERM, on_start=None, listen_port=0, expected_log=None,
                    executable=None, ready_poll_interval=0.05, secret_pattern=None, database_counters=None,
                    stream_logs=False, gc_epochs=None, event_loop_probe=False):
    """Start a backend, yield its port, and optionally pass the PID to ``on_start``."""
    env = process_env(token)
    if settings:
        env.update(settings)
    if redis is not None:
        env["KOTANDEM_REDIS_SOCKET"], env["KOTANDEM_REDIS_NAMESPACE"] = redis
    if token is None:
        env["KOTANDEM_AUTH"] = "accounts"
    if postgres is not None:
        env["KOTANDEM_POSTGRES"] = postgres
    if stream_logs and (events is not None or expected_log is not None):
        raise ValueError("Full log assertions require file capture")
    private = ["林音", "reject_this", "O'Connor", *sensitive]
    if token:
        private.append(token)
    if postgres:
        private.append(postgres)
    capture = None
    pool = ThreadPoolExecutor(1) if stream_logs else nullcontext()
    with tempfile.NamedTemporaryFile() as log, tempfile.NamedTemporaryFile() as errors, pool as reader:
        server = subprocess.Popen([executable or binary("backend", target, variant), str(listen_port)], env=env,
                                  stdout=subprocess.PIPE if stream_logs else log, stderr=errors)
        try:
            if stream_logs:
                capture = reader.submit(stream_snapshots, server.stdout, log, private, secret_pattern)
            port = wait_for_port(server, log.name, ready_poll_interval)
            if on_start is not None:
                on_start(server.pid)
            yield port
        finally:
            server.send_signal(stop_signal)
            try:
                server.wait(timeout=8)
            except subprocess.TimeoutExpired:
                server.kill()
                server.wait()
                raise
            if capture is not None:
                capture.result()
            assert server.returncode == 0, ("Native shutdown failed", server.returncode)
        # Scan long-running workloads in one pass without loading both log files into memory.
        completed = False
        probe_detected = False
        ready_line = final_line = None
        occurrences = 0
        for path in (log.name, errors.name):
            with open(path, encoding="utf-8") as stream:
                for line in stream:
                    completed |= "rpc.completed" in line
                    if expected_log is not None:
                        occurrences += line.count(expected_log)
                    check_log_privacy(line, private, secret_pattern)
                    if path == errors.name and line == "KOTANDEM_EVENT_LOOP ready\n":
                        probe_detected = True
                    if path == errors.name and line.startswith("KOTANDEM_GC "):
                        if gc_epochs is None:
                            raise ValueError("GC probe executable requires --gc-probe")
                        if line == "KOTANDEM_GC ready\n":
                            continue
                        if not re.fullmatch(r"KOTANDEM_GC(?: [0-9]+){5}(?:(?: [0-9]+){3})?\n", line):
                            raise ValueError("Invalid GC probe record")
                        gc_epochs.append(tuple(map(int, line.split()[1:])))
                    if database_counters is not None and path == log.name and '{"timestamp":' in line:
                        if '"event":"server.ready"' in line:
                            ready_line = line
                        elif '"event":"rpc.completed"' in line:
                            final_line = line
        if probe_detected != event_loop_probe:
            raise ValueError("Event loop probe executable and --event-loop-probe must match")
        assert completed
        if ready_line and final_line:
            # Native launchers can prefix the first log line. Decode only two snapshots, even in a 24 h run.
            snapshots = [json.loads(line[line.index('{"timestamp":'):]) for line in (ready_line, final_line)]
            database_counters.update(database_delta(*snapshots))
        if expected_log is not None:
            assert occurrences == 1, expected_log
        if events is not None:
            for line in Path(log.name).read_text().splitlines():
                index = line.find('{"timestamp":')
                if index >= 0:
                    event = json.loads(line[index:])
                    assert event["level"] in {"INFO", "WARN", "ERROR"}
                    assert event["dropped_total"] == event["write_failures_total"] == 0, (event["event"], event["dropped_total"], event["write_failures_total"])
                    events.append(event)


def verify_drain(target, variant, token):
    """Complete an already accepted request during the Native signal shutdown grace period."""
    with tempfile.NamedTemporaryFile() as log:
        server = subprocess.Popen([binary("backend", target, variant), "0"], env=process_env(token),
                                  stdout=log, stderr=log)
        try:
            port = wait_for_port(server, log.name)
            conn = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
            try:
                body = b'{"id":"10001"}'
                conn.putrequest("POST", "/rpc/v1.user.get")
                conn.putheader("Authorization", "Bearer " + token)
                conn.putheader("Content-Type", "application/json")
                conn.putheader("Content-Length", str(len(body)))
                conn.endheaders(body[:-1])
                time.sleep(0.2)
                server.terminate()
                time.sleep(0.1)
                conn.send(body[-1:])
                response = conn.getresponse()
                assert response.status == 200 and json.loads(response.read())["id"] == "10001"
            finally:
                conn.close()
            assert server.wait(timeout=8) == 0
            assert b"rpc.completed" in Path(log.name).read_bytes()
        finally:
            if server.poll() is None:
                server.kill()
                server.wait()
    print("Native SIGTERM drained an in-flight RPC and flushed its completion event")


def verify_memory_idempotency(port, token):
    key = "smoke-" + secrets.token_hex(8)
    body = json.dumps({"id": "10001", "request": {"username": "林音"}}).encode()

    def request(method, payload, idempotency_key=None):
        headers = {"Content-Type": "application/json", "Authorization": "Bearer " + token}
        if idempotency_key is not None:
            headers["Idempotency-Key"] = idempotency_key
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=8)
        try:
            conn.request("POST", "/rpc/" + method, payload, headers)
            response = conn.getresponse()
            data = response.read()
            assert response.headers.get_content_type() == "application/json"
            assert int(response.getheader("Content-Length")) == len(data)
            vary = {name.strip().lower() for value in response.headers.get_all("Vary", []) for name in value.split(",")}
            assert "accept" in vary
            return response.status, json.loads(data), response.getheader("Idempotent-Replayed")
        finally:
            conn.close()

    first = request("v1.user.update", body, key)
    assert first == (200, {"id": "10001", "username": "林音"}, None), first
    replay = request("v1.user.update", body, key)
    assert replay == (200, first[1], "true"), replay
    conflict = request("v1.user.update", json.dumps({
        "id": "10001", "request": {"username": "Different"},
    }).encode(), key)
    assert conflict == (409, {"code": "conflict"}, None), conflict
    assert request("v1.user.get", b'{"id":"10001"}', key)[0] == 400
    assert request("v1.user.update", body, "bad key")[0] == 400
    assert request("v1.user.get", b'{"id":"10001"}')[0] == 200
    print("Memory idempotency replay, conflict and header validation passed")


def verify_configuration(target, variant, token):
    server = binary("backend", target, variant)

    def check(env, *args, expected=0):
        result = subprocess.run([server, "--check-config", *args], env=env,
                                capture_output=True, text=True, timeout=5)
        assert result.returncode == expected
        assert all(marker not in result.stdout + result.stderr for marker in (token, "private-marker"))
        return json.loads(result.stdout)

    demo = dict(process_env(token), KOTANDEM_PORT="8001", KOTANDEM_ENV="test", KOTANDEM_TEST_PORT="8002")
    settings = check(demo)
    assert settings["port"] == 8002 and settings["modules"] == ["profiles", "updates", "idempotency"]
    assert check(demo, "0")["port"] == 0
    assert settings["files"] is False
    assert check(dict(demo, KOTANDEM_FILE_DIRECTORY="/tmp/private-marker"))["files"] is True
    for path in ("private-marker", "/", "/tmp/../private-marker", "/tmp/./private-marker"):
        assert check(dict(demo, KOTANDEM_FILE_DIRECTORY=path), expected=2)["key"] == "FILE_DIRECTORY"
    assert settings["pg_reuse_profile_transaction"] is False and not settings["pg_combine_profile_rename"]
    probe = dict(demo, KOTANDEM_POSTGRES="private-marker", KOTANDEM_PG_COMBINE_PROFILE_RENAME="true")
    assert check(probe, expected=2)["key"] == "PG_COMBINE_PROFILE_RENAME"
    probe["KOTANDEM_PG_REUSE_PROFILE_TRANSACTION"] = "true"
    assert check(probe)["pg_combine_profile_rename"] is True
    assert settings["pg_prepare_profile_transaction"] is False
    prepared = dict(probe, KOTANDEM_PG_PREPARE_PROFILE_TRANSACTION="true")
    combined = check(prepared)
    assert combined["pg_prepare_profile_transaction"] and combined["pg_combine_profile_rename"]
    del prepared["KOTANDEM_PG_COMBINE_PROFILE_RENAME"]
    assert check(prepared)["pg_prepare_profile_transaction"] is True
    assert check(dict(probe, KOTANDEM_PG_COMBINE_PROFILE_RENAME="yes"), expected=2)["key"] == "PG_COMBINE_PROFILE_RENAME"
    assert check(dict(demo, KOTANDEM_PG_REUSE_PROFILE_TRANSACTION="true"), expected=2)["key"] == "PG_REUSE_PROFILE_TRANSACTION"
    assert settings["rust_workers"] == 2
    assert check(dict(demo, KOTANDEM_RUST_WORKERS="1"))["rust_workers"] == 1
    assert check(dict(demo, KOTANDEM_RUST_WORKERS="5"), expected=2)["key"] == "RUST_WORKERS"
    assert settings["gc_trigger_percent"] == 60
    assert check(dict(demo, KOTANDEM_GC_TRIGGER_PERCENT="90"))["gc_trigger_percent"] == 90
    assert check(dict(demo, KOTANDEM_GC_TRIGGER_PERCENT="50"), expected=2)["key"] == "GC_TRIGGER_PERCENT"
    reload_env = dict(demo, KOTANDEM_OTLP_RELOAD_INTERVAL_MS="50")
    assert check(reload_env, expected=2)["key"] == "OTLP_ENDPOINT"
    preview = check(dict(reload_env, KOTANDEM_OTLP_ENDPOINT="http://private-marker:4318"))
    assert preview["otlp_reload_interval_ms"] == 50
    assert check(demo, "private-marker", expected=2) == {"event": "config.invalid", "key": "PORT"}
    production = dict(process_env(None), KOTANDEM_ENV="production", KOTANDEM_POSTGRES="private-marker",
                      KOTANDEM_REDIS_SOCKET="/private-marker", KOTANDEM_REDIS_NAMESPACE="private-marker",
                      KOTANDEM_LIBPQ="/missing", KOTANDEM_LIBCRYPTO="/missing")
    settings = check(production)
    forbidden = dict(production, KOTANDEM_PG_REUSE_PROFILE_TRANSACTION="true", KOTANDEM_PG_COMBINE_PROFILE_RENAME="true")
    assert check(forbidden, expected=2)["key"] == "PG_COMBINE_PROFILE_RENAME"
    forbidden["KOTANDEM_PG_PREPARE_PROFILE_TRANSACTION"] = "true"
    assert check(forbidden, expected=2)["key"] == "PG_COMBINE_PROFILE_RENAME"
    assert check(dict(production, KOTANDEM_PG_REUSE_PROFILE_TRANSACTION="true"))["pg_reuse_profile_transaction"] is True
    assert settings["auth"] == "accounts" and settings["modules"] == [
        "database", "idempotency", "stored-users", "updates", "redis", "profiles",
        "session-lookup", "credential-limits", "authentication",
    ]
    assert settings["profile_cache"] is True and settings["profile_invalidation"] is False
    invalidation = dict(production, KOTANDEM_REDIS_PROFILE_INVALIDATION="true")
    assert check(invalidation)["profile_invalidation"] is True
    assert check(dict(invalidation, KOTANDEM_REDIS_PROFILE_CACHE="false"), expected=2)["key"] == "REDIS_PROFILE_INVALIDATION"
    assert check(dict(production, KOTANDEM_REDIS_PROFILE_INVALIDATION="private-marker"), expected=2)["key"] == "REDIS_PROFILE_INVALIDATION"
    limits_only = check(dict(production, KOTANDEM_REDIS_PROFILE_CACHE="false"))
    assert limits_only["profile_cache"] is False and "credential-limits" in limits_only["modules"]
    invalid = check(dict(production, KOTANDEM_REDIS_PROFILE_CACHE="private-marker"), expected=2)
    assert invalid["key"] == "REDIS_PROFILE_CACHE"
    assert check(dict(production, KOTANDEM_TOKEN=token), expected=2)["key"] == "TOKEN"

    with tempfile.TemporaryDirectory() as tmp:
        path = Path(tmp) / "custom.yaml"
        env = dict(process_env(token), KOTANDEM_CONFIG=str(path))
        assert check(env, expected=2)["key"] == "CONFIG_FILE"
        path.write_text("kotandem:\n  runtime:\n    gcTriggerPercent: 75\n    rustWorkers: 3\n  server:\n    port: 9011\n"
                        "  redis:\n    profileCache: false\n")
        assert check(dict(production, KOTANDEM_CONFIG=str(path)))["profile_cache"] is False
        path.with_name("custom-development.yaml").write_text("kotandem:\n  logging:\n    capacity: 12\n")
        path.with_name("custom-local.yaml").write_text("kotandem:\n  server:\n    port: 9012\n")
        preview = check(env)
        assert preview["port"] == 9012 and preview["log_capacity"] == 12
        assert preview["rust_workers"] == 3
        assert check(dict(env, KOTANDEM_RUST_WORKERS="4"))["rust_workers"] == 4
        assert preview["gc_trigger_percent"] == 75
        assert check(dict(env, KOTANDEM_GC_TRIGGER_PERCENT="90"))["gc_trigger_percent"] == 90
        assert check(dict(env, KOTANDEM_PORT="9013"))["port"] == 9013
        assert check(env, "9014")["port"] == 9014
        path.write_text("kotandem:\n  datasource:\n    default:\n"
                        "      reuseProfileTransaction: true\n      prepareProfileTransaction: true\n")
        prepared_env = dict(env, KOTANDEM_POSTGRES="private-marker")
        assert check(prepared_env)["pg_prepare_profile_transaction"] is True
        assert not check(dict(prepared_env, KOTANDEM_PG_PREPARE_PROFILE_TRANSACTION="false"))["pg_prepare_profile_transaction"]
        path.write_text("kotandem:\n  datasource:\n    default:\n      pool:\n"
                        "        idleTimeoutMillis: 125\n        maxLifetimeMillis: 500\n")
        preview = check(env)
        assert not preview["postgres"] and preview["pg_idle_timeout_ms"] == 125
        assert preview["pg_max_lifetime_ms"] == 500
        assert preview["pg_transaction_timeout_ms"] == 0
        assert preview["pg_monitoring_enabled"] and preview["pg_slow_query_ms"] == 200
        assert not preview["pg_log_statements"] and not preview["pg_trace_transactions"]
        path.write_text("kotandem: {datasource: {default: {monitoring: {slowQueryMillis: 15, traceTransactions: true}}}}")
        observed = check(dict(env, KOTANDEM_PG_LOG_STATEMENTS="true"))
        assert observed["pg_log_statements"] and observed["pg_trace_transactions"] and observed["pg_slow_query_ms"] == 15
        assert not observed["postgres"]
        invalid = check(dict(env, KOTANDEM_PG_TRACE_TRANSACTIONS="private-marker"), expected=2)
        assert invalid == {"event": "config.invalid", "key": "PG_TRACE_TRANSACTIONS"}
        path.write_text("kotandem: {datasource: {default: {transaction: {timeoutMillis: 425}}}}")
        assert check(env)["pg_transaction_timeout_ms"] == 425
        assert check(dict(env, KOTANDEM_PG_TRANSACTION_TIMEOUT_MS="250"))["pg_transaction_timeout_ms"] == 250
        invalid = check(dict(env, KOTANDEM_PG_TRANSACTION_TIMEOUT_MS="private-marker"), expected=2)
        assert invalid == {"event": "config.invalid", "key": "PG_TRANSACTION_TIMEOUT_MS"}
        assert check(dict(env, KOTANDEM_PG_MAX_LIFETIME_MS="0"))["pg_max_lifetime_ms"] == 0
        invalid = check(dict(env, KOTANDEM_PG_IDLE_TIMEOUT_MS="private-marker"), expected=2)
        assert invalid == {"event": "config.invalid", "key": "PG_IDLE_TIMEOUT_MS"}
        path.write_text("kotandem:\n  auth:\n    token: private-marker\n")
        assert check(env, expected=2)["key"] == "TOKEN"
        path.write_text("kotandem:\n  server:\n    port: [private-marker\n")
        assert check(env, expected=2)["key"] == "CONFIG_FORMAT"
        assert check(production, "--config", str(ROOT / "tools/fixtures/server.yaml"))["auth"] == "accounts"
    # Verify the selected limit reaches the real server, beyond the dry-run summary.
    with running_backend(target, token, variant, settings={
        "KOTANDEM_ENV": "test", "KOTANDEM_TEST_MAX_REQUEST_BYTES": "128",
    }) as port:
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=8)
        try:
            conn.request("POST", "/rpc/v1.user.get", b" " * 129,
                         {"Content-Type": "application/json", "Authorization": "Bearer " + token})
            result = conn.getresponse()
            assert result.status == 413 and json.loads(result.read()) == {"code": "payload_too_large"}
        finally:
            conn.close()
    print("Configuration precedence, redaction, module order and request limit passed")


@contextmanager
def trace_receiver():
    """Capture trace IDs on a private loopback endpoint without retaining request bodies."""
    received = set()

    class Handler(BaseHTTPRequestHandler):
        def do_POST(self):
            if self.path != "/v1/traces":
                self.send_error(404)
                return
            payload = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            for resource in payload["resourceSpans"]:
                for scope in resource["scopeSpans"]:
                    received.update(span["traceId"] for span in scope["spans"])
            self.send_response(200)
            self.end_headers()
            self.wfile.write(b"{}")

        def log_message(self, *args):
            pass

    with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
        thread = Thread(target=server.serve_forever, args=(0.05,))
        thread.start()
        try:
            yield f"http://127.0.0.1:{server.server_port}", received
        finally:
            server.shutdown()
            thread.join()


def verify_otlp_reload(target, variant, token):
    with tempfile.TemporaryDirectory() as tmp, trace_receiver() as first, trace_receiver() as second:
        path = Path(tmp) / "reload.json"

        def configure(receiver, **static):
            otlp = {"endpoint": receiver[0], "intervalMillis": 50, "reloadIntervalMillis": 50}
            staged = path.with_suffix(".tmp")
            staged.write_text(json.dumps({"kotandem": {"monitoring": {"otlp": otlp}, **static}}))
            staged.replace(path)

        def verify_trace(receiver):
            deadline = time.monotonic() + 6
            sent = set()
            while time.monotonic() < deadline:
                trace_id = secrets.token_hex(16)
                sent.add(trace_id)
                conn = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
                try:
                    conn.request("POST", "/rpc/v1.user.get", b'{"id":"10001"}', {
                        "Content-Type": "application/json", "X-Trace-Id": trace_id, "Authorization": "Bearer " + token,
                    })
                    response = conn.getresponse()
                    assert response.status == 200
                    response.read()
                finally:
                    conn.close()
                time.sleep(0.1)
                if sent.intersection(receiver[1]):
                    return
            raise AssertionError("Trace did not reach expected OTLP endpoint")

        configure(first)
        with running_backend(target, token, variant, settings={"KOTANDEM_CONFIG": str(path)},
                             sensitive=(first[0], second[0])) as port:
            verify_trace(first)
            configure(second, logging={"capacity": 128})
            time.sleep(0.2)
            verify_trace(first)
            assert not second[1]
            configure(second)
            verify_trace(second)
        assert first[1].isdisjoint(second[1]), "Reload replayed previously exported traces"
    print("OTLP endpoint reload and static setting rejection passed")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("target", choices=["linuxX64", "linuxArm64", "macosArm64"])
    parser.add_argument("variant", choices=["debug", "release"], default="debug", nargs="?")
    args = parser.parse_args()
    verify_native(args.target, args.variant)


def verify_native(target, variant):
    token = secrets.token_hex(32)
    verify_configuration(target, variant, token)
    verify_otlp_reload(target, variant, token)
    verify_drain(target, variant, token)
    with running_backend(target, token, variant, stop_signal=signal.SIGINT) as port:
        exercise(port, binary("user-client", target, variant), token)
        verify_memory_idempotency(port, token)
    print("Native client/server checks passed:", target, variant)


if __name__ == "__main__":
    main()
