"""WebSocket protocol checks for the isolated cluster started by test_postgres.py."""
from contextlib import contextmanager
import json
from pathlib import Path
import secrets
import subprocess
import tempfile
from threading import Thread
import time

from websockets.sync.client import connect
from websockets.sync.server import serve

from test_native import binary, process_env, running_backend


@contextmanager
def subscribe(port, token, user="10001", after=None):
    with connect(f"ws://127.0.0.1:{port}/sync/v1.user.observe", close_timeout=2) as ws:
        start = {"token": token, "input": {"id": user}}
        if after is not None:
            start["after"] = after
        ws.send(json.dumps(start))
        yield ws


def receive(ws):
    return json.loads(ws.recv(timeout=8))


def ack(ws, revision):
    ws.send(json.dumps({"revision": revision}))


def verify_replay(target, info, sql):
    token = secrets.token_hex(32)
    update = "UPDATE kotandem.users SET username = '{}' WHERE id = '10001';"
    with running_backend(target, token, postgres=info, sensitive=("uncommitted",)) as port:
        client = binary("user-client", target)
        current = subprocess.run([client, str(port)], env=process_env(token), check=True,
                                 timeout=12, capture_output=True)
        with connect(f"ws://127.0.0.1:{port}/sync/v1.user.observe?procedure=v1.user.get") as ws:
            assert receive(ws) == {"error": "invalid_request"}
        with connect(f"ws://127.0.0.1:{port}/sync/v1.user.observe") as ws:
            ws.send(json.dumps({"token": token, "input": {"id": "10001", "role": "admin"}}))
            assert receive(ws) == {"error": "invalid_request"}
        with subscribe(port, token, after=-1) as ws:
            assert receive(ws) == {"error": "invalid_request"}
        with subscribe(port, token) as ws:
            snapshot = receive(ws)
            assert snapshot["snapshot"] and snapshot["value"] == json.loads(current.stdout)
            cursor = snapshot["revision"]
            sql("-c", "BEGIN;" + update.format("uncommitted") + "ROLLBACK;")
            sql("-c", update.format("first"))
            try:
                ws.recv(timeout=0.6)
                raise AssertionError("Data arrived before acknowledgement")
            except TimeoutError:
                pass
            ack(ws, cursor)
            first = receive(ws)
            assert first["revision"] == cursor + 1 and first["value"]["username"] == "first"
            ack(ws, cursor)
            assert receive(ws) == {"error": "invalid_request"}
        sql("-c", update.format("second") + update.format("third"))
        with subscribe(port, token, after=cursor + 1) as ws:
            for index, name in enumerate(("second", "third"), 2):
                frame = receive(ws)
                assert frame == {"revision": cursor + index, "value": {"id": "10001", "username": name}}
                ack(ws, cursor + index)
            assert receive(ws) == {}
            ws.send("{}")
            sql("-c", update.format("live"))
            assert receive(ws)["value"]["username"] == "live"
        sql("-c", "DO $$ BEGIN FOR i IN 1..130 LOOP " + update.format("latest") + " END LOOP; END $$;")
        assert sql("-Atc", "SELECT count(*) FROM kotandem.user_updates WHERE user_id='10001'").strip() == "128"
        with subscribe(port, token, after=cursor) as ws:
            reset = receive(ws)
            assert reset["snapshot"] and reset["value"]["username"] == "latest"
            assert reset["revision"] == cursor + 134
    print("PostgreSQL subscription rollback, ACK, heartbeat, replay and snapshot reset passed")
    verify_offline_profiles(target, info, sql)


def verify_revocation(port, device, other, rpc):
    access = device["accessToken"]
    with subscribe(port, access, user=other) as ws:
        assert receive(ws) == {"error": "forbidden"}
    with subscribe(port, access, user=device["userId"]) as ws:
        initial = receive(ws)
        assert initial["snapshot"] and initial["value"]["id"] == device["userId"]
        assert rpc("auth.logout", {}, access) is True
        ack(ws, initial["revision"])
        assert receive(ws) == {"error": "unauthenticated"}
    print("Subscription ownership and active session revocation passed")


def verify_reconnect(target):
    cursors = []

    def stream(ws):
        start = receive(ws)
        cursors.append(start.get("after"))
        data = {"revision": 7, "value": {"id": "10001", "username": "first"}}
        if len(cursors) == 1:
            ws.send(json.dumps(dict(data, snapshot=True)))
            assert receive(ws) == {"revision": 7}
            return
        if len(cursors) <= 6:
            # A quiet but healthy subscription still confirms heartbeats between failures.
            ws.send("{}")
            assert receive(ws).get("revision") is None
            return
        ws.send(json.dumps(data))
        assert receive(ws) == {"revision": 7}
        ws.send(json.dumps({"revision": 8, "value": {"id": "10001", "username": "second"}}))

    with serve(stream, "127.0.0.1", 0, close_timeout=2) as server:
        thread = Thread(target=server.serve_forever, daemon=True)
        thread.start()
        port = server.socket.getsockname()[1]
        result = subprocess.run([binary("user-client", target), "--watch", str(port), "2"],
                                env=process_env(secrets.token_hex(32)), capture_output=True, text=True, timeout=18)
        assert result.returncode == 0 and cursors == [None] + [7] * 6, (result.returncode, cursors)
        assert [json.loads(line)["username"] for line in result.stdout.splitlines()] == ["first", "second"]
    thread.join(timeout=3)
    attempts = []

    def disconnect(ws):
        attempts.append(receive(ws).get("after"))

    with serve(disconnect, "127.0.0.1", 0, close_timeout=2) as server:
        thread = Thread(target=server.serve_forever, daemon=True)
        thread.start()
        port = server.socket.getsockname()[1]
        token = secrets.token_hex(32)
        result = subprocess.run([binary("user-client", target), "--watch", str(port), "1"],
                                env=process_env(token), capture_output=True, text=True, timeout=18)
        assert attempts == [None] * 6, attempts
        assert result.returncode == 1 and result.stdout.strip() == "network_error"
        assert token not in result.stderr
    thread.join(timeout=3)
    print("Native heartbeat recovery, duplicate suppression and bounded network failure passed")


def verify_cluster(target, info, sql):
    """Run two independent servers in the temporary cluster, including a listener failure."""
    token = secrets.token_hex(32)
    client = binary("user-client", target)
    logs = [[], []]

    def listeners(exclude=None):
        deadline = time.monotonic() + 8
        while time.monotonic() < deadline:
            rows = sql("-Atc", """SELECT pid FROM pg_stat_activity WHERE state='idle'
                                  AND query='LISTEN "kotandem_user_updates"'""")
            pids = {int(row) for row in rows.splitlines()}
            if len(pids) == 2 and exclude not in pids:
                return pids
            time.sleep(0.05)
        raise AssertionError("Expected one active listener per backend")

    def call(port, *args):
        return subprocess.run([client, str(port), *args], env=process_env(token),
                              capture_output=True, check=True, timeout=12)

    def next_data(ws, timeout=7):
        deadline = time.monotonic() + timeout
        while True:
            item = json.loads(ws.recv(timeout=max(0, deadline - time.monotonic())))
            if item:
                return item
            ws.send("{}")

    with running_backend(target, token, postgres=info, events=logs[0]) as left, \
            running_backend(target, token, postgres=info, events=logs[1]) as right:
        initial_pids = listeners()
        call(right)
        with subscribe(left, token) as a, subscribe(right, token) as b:
            first = receive(a)
            assert first == receive(b) and first["snapshot"]
            cursor = first["revision"]
            for ws in (a, b):
                ack(ws, cursor)
            # Allow both consumers to enter the wait, then mutate via one server only.
            time.sleep(0.15)
            call(left, "cross-instance")
            for ws in (a, b):
                frame = next_data(ws, 2)
                assert frame["revision"] == cursor + 1 and frame["value"]["username"] == "cross-instance"
                ack(ws, cursor + 1)
            # A committed change without its wakeup must stay pending when another bucket fires.
            time.sleep(0.15)
            sql("-c", """BEGIN;
                       ALTER TABLE kotandem.users DISABLE TRIGGER user_update_notify;
                       UPDATE kotandem.users SET username='pending' WHERE id='10001';
                       ALTER TABLE kotandem.users ENABLE TRIGGER user_update_notify;
                       INSERT INTO kotandem.users(id, username) VALUES ('10002', 'other');
                       UPDATE kotandem.users SET username='unrelated' WHERE id='10002';
                       DELETE FROM kotandem.users WHERE id='10002';
                       COMMIT;""")
            for ws in (a, b):
                try:
                    ws.recv(timeout=0.25)
                    raise AssertionError("Unrelated partition woke the subscriber")
                except TimeoutError:
                    pass
            # An unknown payload must still wake every bucket before the heartbeat.
            sql("-c", "NOTIFY kotandem_user_updates, 'v1:64'")
            for ws in (a, b):
                frame = next_data(ws, 1.5)
                assert frame["revision"] == cursor + 2 and frame["value"]["username"] == "pending"
                ack(ws, cursor + 2)
            # Only a LISTEN session in this disposable database can be terminated here.
            victim = min(initial_pids)
            assert sql("-Atc", f"SELECT pg_terminate_backend({victim})").strip() == "t"
            sql("-c", "UPDATE kotandem.users SET username='recovered' WHERE id='10001'")
            listeners(exclude=victim)
            for ws in (a, b):
                frame = next_data(ws)
                assert frame["revision"] == cursor + 3 and frame["value"]["username"] == "recovered"
                ack(ws, cursor + 3)
            # Suppress only the wakeup. Heartbeat reconciliation must read the durable update.
            sql("-c", """BEGIN;
                       ALTER TABLE kotandem.users DISABLE TRIGGER user_update_notify;
                       UPDATE kotandem.users SET username='fallback' WHERE id='10001';
                       ALTER TABLE kotandem.users ENABLE TRIGGER user_update_notify;
                       COMMIT;""")
            for ws in (a, b):
                frame = next_data(ws)
                assert frame["revision"] == cursor + 4 and frame["value"]["username"] == "fallback"
                ack(ws, cursor + 4)
        for port in (left, right):
            call(port)
    for events in logs:
        assert any(e["event"] == "sync.listening" for e in events)
        assert any(e["notifications_total"] >= 1 for e in events)
        assert any(e["event"] == "sync.closed" and e["acknowledged"] == 5 for e in events)
    assert any(e["event"] == "sync.disconnected" for events in logs for e in events)
    print("Two Native servers, partition isolation, listener recovery and missing notification reconciliation passed")


def verify_offline_profiles(target, info, sql):
    """Restart the real client on every call and restart the backend on the same local endpoint."""
    token = secrets.token_hex(32)
    client = binary("user-client", target)
    with tempfile.TemporaryDirectory() as directory:
        state = Path(directory) / "offline.json"

        def run(*args, expected=0, path=state, credential=token):
            result = subprocess.run([client, "--offline", path, str(port), *args], env=process_env(credential),
                                    text=True, capture_output=True, timeout=18)
            assert credential not in result.stdout + result.stderr
            assert result.returncode == expected, (args[0], result.returncode)
            return result.stdout.strip()

        def revision():
            return int(sql("-Atc", "SELECT revision FROM kotandem.users WHERE id='10001'"))

        with running_backend(target, token, postgres=info) as port:
            sqlite = Path(directory) / "local.sqlite"
            local = json.loads(run("watch", "1", path=sqlite))
            assert json.loads(run("cached", path=sqlite)) == local
            assert run("queue", "SQLite", path=sqlite) == "queued"
            assert json.loads(run("flush", path=sqlite))["username"] == "SQLite"
            initial = json.loads(run("get"))
            assert json.loads(run("watch", "1")) == initial
            sql("-c", "UPDATE kotandem.users SET username='offline-one' WHERE id='10001'; "
                      "UPDATE kotandem.users SET username='offline-two' WHERE id='10001'")
            assert json.loads(run("watch", "1"))["username"] == "offline-one"
            assert json.loads(run("watch", "1"))["username"] == "offline-two"
            sql("-c", "DO $$ BEGIN FOR i IN 1..130 LOOP "
                      "UPDATE kotandem.users SET username='offline-reset' WHERE id='10001'; END LOOP; END $$")
            assert json.loads(run("watch", "1"))["username"] == "offline-reset"
            assert state.stat().st_mode & 0o077 == 0
            assert token not in state.read_text()

        assert json.loads(run("cached"))["username"] == "offline-reset"
        assert json.loads(run("get"))["username"] == "offline-reset"
        assert run("queue", "  ", expected=1) == "invalid_request"
        import fcntl
        with Path(str(state) + ".lock").open("a") as lock:
            fcntl.lockf(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            assert run("queue", "competing", expected=1) == "offline_error"
        assert run("queue", "queued-first") == "queued"
        assert run("queue", "queued-last") == "queued"
        assert json.loads(run("cached"))["username"] == "offline-reset"
        assert run("flush", expected=1) in {"network_error", "connect_timeout", "socket_timeout", "request_timeout"}
        pending = json.loads(run("status"))
        assert [(item["attempts"], item["state"]) for item in pending] == [(1, "RETRY"), (0, "PENDING")]
        assert "queued-first" not in run("status") and token not in state.read_text()
        replay = Path(directory) / "replay.json"
        replay.write_bytes(state.read_bytes())
        with running_backend(target, token, postgres=info, listen_port=port):
            before = revision()
            assert json.loads(run("flush"))["username"] == "queued-last"
            assert run("status") == "[]" and revision() == before + 2
            # Lost acknowledgements must reuse the original keys and refresh from current server state.
            sql("-c", "UPDATE kotandem.users SET username='newer' WHERE id='10001'")
            assert json.loads(run("flush", path=replay))["username"] == "newer"
            assert revision() == before + 3
            assert run("queue", "device-a") == "queued"
            sql("-c", "UPDATE kotandem.users SET username='device-b' WHERE id='10001'")
            assert run("flush", expected=1) == "conflict"
            head = json.loads(run("status"))[0]
            latest = json.loads(run("latest"))
            assert latest["user"]["username"] == "device-b" and head["state"] == "CONFLICT"
            assert run("reapply", f"{head['id']}@{latest['revision']}") == "queued"
            assert json.loads(run("flush"))["username"] == "device-a"
            assert run("queue", "reject_this") == "queued"
            assert run("flush", expected=1) == "invalid_request"
            blocked = json.loads(run("status"))[0]
            assert blocked["state"] == "REJECTED"
            assert run("discard", blocked["id"]) == "discarded"
            assert run("get", credential=secrets.token_hex(32), expected=1) == "unauthenticated"
            assert run("cached", expected=1) == "not_found"
            broken = Path(directory) / "broken.json"
            broken.write_text("private-corrupt")
            assert run("queue", "no-replacement", path=broken, expected=1) == "offline_error"
            assert broken.read_text() == "private-corrupt"
    print("Native offline cache, ordered replay, idempotency, cursor recovery and snapshot reset passed")
