"""Exercise the Rust transport with the ordinary Native backend and a disposable database."""
import argparse
from contextlib import closing
from http.client import HTTPConnection
import json
from pathlib import Path
import secrets
import socket
import struct
import subprocess
from time import monotonic, sleep
from tempfile import TemporaryDirectory

from test_event_loop import verify, verify_accounts
from test_native import ROOT, binary, running_backend


def verify_files(target, executable):
    token = secrets.token_hex(32)
    data = bytes(range(256)) * 512 + b"end"
    with TemporaryDirectory() as root:
        def server(port=0):
            return running_backend(target, token, variant="release", executable=executable, listen_port=port,
                                   settings={"KOTANDEM_FILE_DIRECTORY": root,
                                             "KOTANDEM_RUST_WORKERS": "4" if port else "1"})

        def call(method, path="", body=None, status=200, auth=token, **extra):
            headers = {"Authorization": "Bearer " + auth, **extra}
            client.request(method, "/files/transport-1" + path, body, headers)
            with client.getresponse() as response:
                result = response.read()
                assert response.status == status, (method, path, response.status)
                if method in ("GET", "HEAD") and not path and status in (200, 206):
                    assert response.headers.get_all("Content-Length") == [str(len(data) if method == "HEAD" else len(result))]
                    assert not response.chunked
                return result

        def chunk(offset, end, status=200):
            return call("PATCH", "/upload", data[offset:end], status,
                        **{"Content-Range": f"bytes {offset}-{end - 1}/{len(data)}",
                           "Content-Type": "application/octet-stream"})

        with server() as port, closing(HTTPConnection("127.0.0.1", port, timeout=8)) as client:
            init = json.dumps(dict(name="payload.txt", contentType="text/plain", totalSize=len(data)))
            call("POST", "/upload", init, 401, "wrong", **{"Content-Type": "application/json"})
            call("POST", "/upload", init, **{"Content-Type": "application/json"})
            chunk(0, 4097)
        # Rebind the same port with four workers after stopping the single-worker listener.
        with server(port) as resumed, closing(HTTPConnection("127.0.0.1", resumed, timeout=8)) as client:
            assert resumed == port
            assert json.loads(call("GET", "/upload"))["uploadedBytes"] == 4097
            chunk(0, 4097, 409)
            for start in range(4097, len(data), 32768):
                chunk(start, min(len(data), start + 32768))
            call("POST", "/upload/complete", b"")
            call("GET", status=403, **{"X-Tenant-Id": "other"})
            call("GET", status=400, **{"X-Tenant-Id": "bad tenant"})
            call("HEAD", status=401, auth="wrong")
            call("HEAD")
            assert call("GET", Range="bytes=3-4097", status=206) == data[3:4098]
            call("GET", status=401, auth="wrong")
            assert call("GET") == data
            call("DELETE")
            call("GET", status=404)
            for method, credential, status in (("GET", "wrong", 401), ("HEAD", token, 200), ("GET", token, 200)):
                client.request(method, "/metrics", headers={"Authorization": "Bearer " + credential})
                with client.getresponse() as response:
                    assert response.status == status
                    assert response.getheader("Cache-Control") == "no-store"
                    body = response.read()
                    if status == 200:
                        assert bool(body) == (method == "GET")
                        assert response.getheader("Content-Type").startswith("text/plain")
        assert not any(p.is_file() for p in (Path(root) / "sessions").rglob("*"))
    print("File authentication, restart, conflict, HEAD, range and full download passed")


def verify_read_cancellation(target, executable):
    from test_postgres import isolated_postgres, postgres_bin

    token = secrets.token_hex(32)
    route = "/rpc/v1.user.get"
    body = b'{"id":"10001"}'
    headers = {"Authorization": "Bearer " + token, "Content-Type": "application/json"}

    def read(client, expected):
        client.request("POST", route, body, headers)
        with client.getresponse() as response:
            data = response.read()
            assert response.status == expected, response.status
            return data

    def blocked(expected):
        deadline = monotonic() + 1.5
        while monotonic() < deadline:
            count = sql("-Atc", "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() "
                        "AND state = 'active' AND wait_event_type = 'Lock'").strip()
            if int(count) == expected:
                return
            sleep(0.02)
        raise AssertionError(f"Expected {expected} blocked queries")

    with isolated_postgres() as (env, info, sql, _):
        for migration in sorted((ROOT / "samples/backend/sql").glob("*.sql")):
            sql("-f", migration)
        settings = {"KOTANDEM_REQUEST_TIMEOUT_MS": "3000", "KOTANDEM_PG_POOL_SIZE": "1"}
        with running_backend(target, token, "release", postgres=info, executable=executable,
                             settings=settings) as port, closing(HTTPConnection("127.0.0.1", port, timeout=6)) as client:
            original = read(client, 200)
            for auth, last, status in ((token, b"\xff", 400), ("wrong", body[-1:], 401), (token, body[-1:], 200)):
                client.putrequest("POST", route)
                client.putheader("Authorization", "Bearer " + auth)
                client.putheader("Content-Type", "application/json")
                client.putheader("Content-Length", str(len(body)))
                client.endheaders(body[:-1])
                sleep(0.02)
                client.send(last)
                with client.getresponse() as response:
                    assert response.status == status, response.status
                    response.read()
                assert read(client, 200) == original
            with subprocess.Popen([postgres_bin() / "psql", "-XAtq", "-v", "ON_ERROR_STOP=1", "-d", info],
                                  env=env, text=True, stdin=subprocess.PIPE, stdout=subprocess.PIPE) as lock:
                try:
                    lock.stdin.write("BEGIN; LOCK kotandem.users IN ACCESS EXCLUSIVE MODE; SELECT 1;\n")
                    lock.stdin.flush()
                    assert lock.stdout.readline().strip() == "1"
                    with socket.create_connection(("127.0.0.1", port), timeout=6) as early:
                        head = (f"POST {route} HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer {token}\r\n"
                                f"Content-Type: application/json\r\nContent-Length: {len(body)}\r\n\r\n")
                        early.sendall(head.encode() + body)
                        blocked(1)
                        early.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack("ii", 1, 0))
                    blocked(0)
                    read(client, 504)
                    blocked(0)
                finally:
                    lock.stdin.close()
                    lock.wait(timeout=5)
            assert read(client, 200) == original
            # A half-close is different from a reset. The response is still owed.
            client.request("POST", route, body, headers)
            client.sock.shutdown(socket.SHUT_WR)
            with client.getresponse() as response:
                assert response.status == 200 and response.read() == original
    print("PostgreSQL reset, deadline, one-slot recovery and HTTP half-close passed")


def verify_integrations(target, engine):
    """Only replace the backend executable lookup. Keep real clients, databases and assertions."""
    from unittest.mock import patch
    import test_native
    import test_postgres

    def select(name, platform, variant="debug"):
        return engine if name == "backend" else binary(name, platform, variant)

    with patch.object(test_native, "binary", select), patch.object(test_postgres, "binary", select):
        test_native.verify_native(target, "debug")
        test_postgres.main(target, sync=True, redis=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("target", choices=["linuxArm64", "linuxX64", "macosArm64"])
    parser.add_argument("executable", type=Path)
    parser.add_argument("--full", action="store_true", help="Also run Native client, PostgreSQL, sync and Redis suites")
    args = parser.parse_args()
    if not __debug__:
        parser.error("Enable Python assertions")
    engine = args.executable.resolve()
    verify(args.target, engine, True, probe=False)
    verify_files(args.target, engine)
    verify_accounts(args.target, engine, binary("backend", args.target, "release"), is_probe=False)
    verify_read_cancellation(args.target, engine)
    if args.full:
        verify_integrations(args.target, engine)
