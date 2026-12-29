"""Loopback-only checks of request ownership, validation and libpq worker recovery."""
from concurrent.futures import ThreadPoolExecutor
from http.client import HTTPConnection
import json
from pathlib import Path
import secrets
import socket
import subprocess
import sys
from time import monotonic, sleep

from benchmark import RUST_MODES, reference_backend
from test_native import ROOT
from test_postgres import isolated_postgres, postgres_bin


def check(port, token, expected):
    auth = {"Authorization": "Bearer " + token, "Content-Type": "application/json"}

    def call(body, status, headers=auth, path="/rpc/v1.user.get"):
        connection = HTTPConnection("127.0.0.1", port, timeout=8)
        try:
            connection.request("POST", path, body, headers)
            response = connection.getresponse()
            data = response.read()
            assert response.status == status, (response.status, status)
            if status == 200:
                assert json.loads(data) == expected
        finally:
            connection.close()

    good = b'{"id":"10001"}'
    call(b'["10001"]', 400)
    call(good, 401, {})
    call(good, 401, dict(auth, Authorization="Bearer wrong"))
    call(good, 404, path="/rpc/v1.user.update")
    call(b'{"id":"10002"}', 403)
    call(b'{"id":""}', 400)
    call(b'{"id":"10001","role":"admin"}', 400)
    call(b'{"id":"\xff"}', 400)
    call(b'x' * 65537, 413)
    call(b'{"id":"1000\\u0031"}', 200)
    wire = (f"POST /rpc/v1.user.get HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer {token}\r\n"
            f"Content-Length: {len(good)}\r\n").encode()
    with socket.create_connection(("127.0.0.1", port), timeout=5) as client:
        client.sendall(wire + b"Authorization: Bearer invalid\r\n\r\n" + good)
        assert client.recv(256).startswith(b"HTTP/1.1 401")
    with socket.create_connection(("127.0.0.1", port), timeout=5) as client:
        client.sendall(wire + b"\r\n" + good)
        # Disconnect before Kotlin completes, then reuse the same workers for new connections.
    with ThreadPoolExecutor(8) as clients:
        list(clients.map(lambda _: call(good, 200), range(32)))


def check_deadline(port, token, info, env, sql):
    # Hold the table exclusively so the active libpq read must suspend past its deadline.
    with subprocess.Popen([postgres_bin() / "psql", "-XAtq", "-v", "ON_ERROR_STOP=1", "-d", info],
                          env=env, text=True, stdin=subprocess.PIPE, stdout=subprocess.PIPE) as lock:
        try:
            lock.stdin.write("BEGIN; LOCK kotandem.users IN ACCESS EXCLUSIVE MODE; SELECT 1;\n")
            lock.stdin.flush()
            assert lock.stdout.readline().strip() == "1"
            def wait_for_blocked_read(expected):
                until = monotonic() + 2
                while monotonic() < until:
                    count = sql("-Atc", "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() "
                                "AND state = 'active' AND wait_event_type = 'Lock'").strip()
                    if int(count) == expected:
                        return
                    sleep(0.02)
                raise AssertionError(f"Expected {expected} blocked queries")

            # The lock remains held. The first query must disappear before the 5 s server timeout.
            with socket.create_connection(("127.0.0.1", port), timeout=5) as early:
                early.sendall((f"POST /rpc/v1.user.get HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer {token}\r\n"
                               'Content-Length: 14\r\n\r\n{"id":"10001"}').encode())
                wait_for_blocked_read(1)
            wait_for_blocked_read(0)
            client = HTTPConnection("127.0.0.1", port, timeout=9)
            try:
                client.request("POST", "/rpc/v1.user.get", b'{"id":"10001"}', {"Authorization": "Bearer " + token})
                reply = client.getresponse()
                reply.read()
                assert reply.status == 504, reply.status
            finally:
                client.close()
        finally:
            lock.stdin.close()
            lock.wait(timeout=5)


def main(executable):
    token = secrets.token_hex(32)
    with isolated_postgres() as (env, info, sql, directory):
        sql("-f", ROOT / "samples/backend/sql/001_users.sql")
        sql("-c", """UPDATE kotandem.users SET username='林"音', avatar='' WHERE id='10001'""")
        for mode in RUST_MODES:
            with reference_backend(mode, token, info, directory, lambda _: None, executable) as port:
                if mode == "rust-rpc":
                    check_deadline(port, token, info, env, sql)
                check(port, token, {"id": "10001", "username": '林"音', "avatar": ""})
            print(mode, "passed", flush=True)


if __name__ == "__main__":
    main(Path(sys.argv[1]).resolve())
