"""Exercise the opt-in Native loopback probe with real HTTP/1.1 sockets."""
from contextlib import ExitStack
from http.client import HTTPConnection, parse_headers
import argparse
import json
from pathlib import Path
import secrets
import socket

from test_native import ROOT, running_backend


def verify(target, executable, test_streams=False, *, probe=True):
    token = secrets.token_hex(32)
    ids = set()

    def request(body=b'{"id":"10001"}', path="v1.user.get", credential=token, extra=""):
        return (f"POST /rpc/{path} HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer {credential}\r\n"
                f"Content-Type: application/json\r\nContent-Length: {len(body)}\r\n{extra}\r\n").encode() + body

    def expect(stream, status):
        line = stream.readline()
        assert line.startswith(f"HTTP/1.1 {status} ".encode()), line
        headers = parse_headers(stream)
        for name in ("Content-Length", "Cache-Control", "X-Request-Id", "X-Trace-Id"):
            assert len(headers.get_all(name, [])) == 1, name
        assert "Transfer-Encoding" not in headers
        if status == 401:
            assert headers["WWW-Authenticate"] == "Bearer"
        assert headers["Cache-Control"] == "no-store"
        request_id = headers["X-Request-Id"]
        for identifier in (request_id, headers["X-Trace-Id"]):
            assert identifier and identifier not in ids, "Missing or repeated request/trace ID"
            ids.add(identifier)
        body = json.loads(stream.read(int(headers["Content-Length"])))
        if status == 200:
            assert body == {"id": "10001", "username": "Ada"}, body
        else:
            assert set(body) == {"code"}, body

    with ExitStack() as pending:
        with running_backend(target, token, variant="release", executable=executable, event_loop_probe=probe) as port:
            def connect():
                return socket.create_connection(("127.0.0.1", port), timeout=4)

            # A stalled upload must not block another client or prevent SIGTERM shutdown.
            pending.enter_context(connect()).sendall(request()[:-4])
            # Read each reply before sending the next frame so the direct path can
            # reuse its offsets. Duplicate headers must still reach the full parser.
            with connect() as client, client.makefile("rb") as stream:
                update = b'{"id":"10001","request":{"username":"Grace"}}'
                for frame, status in [
                    (request().replace(b"Bearer ", b"bEaReR "), 200),
                    (request(credential="bad token"), 401),
                    (request(extra="Idempotency-Key: unexpected\r\n"), 400),
                    (request(), 200),
                    (request(update, "v1.user.update", extra="Idempotency-Key: bad key\r\n"), 400),
                    (request(update, "v1.user.update", extra="Idempotency-Key: a\r\nIdempotency-Key: b\r\n"), 400),
                    (request(), 200),
                ]:
                    client.sendall(frame)
                    expect(stream, status)
            with connect() as client, client.makefile("rb") as stream:
                for frame, status in [
                    (request(), 200),
                    (request(extra=f"Authorization: Bearer {token}\r\n"), 401),
                    (request(), 200),
                ]:
                    client.sendall(frame)
                    expect(stream, status)
            with connect() as client, client.makefile("rb") as stream:
                frame = request()
                client.sendall(frame[:12])
                with connect() as abandoned:
                    abandoned.sendall(frame[:-1])
                client.sendall(frame[12:-3])
                client.sendall(frame[-3:] + request(credential="wrong") + request())
                for status in (200, 401, 200):
                    expect(stream, status)
                head, body = request(extra="Expect: 100-continue\r\n").split(b"\r\n\r\n", 1)
                client.sendall(head + b"\r\n\r\n")
                assert stream.readline() == b"HTTP/1.1 100 Continue\r\n"
                assert stream.readline() == b"\r\n"
                client.sendall(body)
                expect(stream, 200)
                chunked = request().split(b"Content-Length:", 1)[0] + b"Transfer-Encoding: chunked\r\n\r\n"
                client.sendall(chunked + b"2\r\n" + body[:2] + b"\r\n")
                client.sendall(b"%x\r\n" % len(body[2:]) + body[2:] + b"\r\n0\r\n\r\n")
                expect(stream, 200)
                # A long burst must preserve response order while another client makes progress.
                statuses = [200, 401] * 48
                client.sendall(b"".join(request(credential=token if code == 200 else "wrong") for code in statuses))
                with connect() as peer, peer.makefile("rb") as other:
                    peer.sendall(request(path="v1.user.get?check=1"))
                    expect(other, 200)
                for status in statuses:
                    expect(stream, status)
                for frame, status in [
                    (request(extra=f"Authorization: Bearer {token}\r\n"), 401),
                    (request(b'{"id":"10002"}'), 403),
                    (request(b'{"id":"\xff"}'), 400),
                    (request(path="v1.user.update"), 400),
                    (request(extra="Content-Encoding: unsupported\r\n"), 415),
                    (request(extra="Connection: close\r\n"), 200),
                ]:
                    client.sendall(frame)
                    expect(stream, status)
                assert stream.read(1) == b""
            with connect() as client, client.makefile("rb") as stream:
                client.sendall(request(extra="Expect: unknown\r\n").split(b"\r\n\r\n", 1)[0] + b"\r\n\r\n")
                assert stream.readline().startswith(b"HTTP/1.1 417 ")
            with connect() as client, client.makefile("rb") as stream:
                client.sendall(request())
                client.shutdown(socket.SHUT_WR)
                expect(stream, 200)
            for path, upgrade in (("/sync/v1.user.observe", "other"), ("/rpc/v1.user.get", "websocket")):
                with connect() as client, client.makefile("rb") as stream:
                    client.sendall((f"GET {path} HTTP/1.1\r\nHost: localhost\r\nConnection: Upgrade\r\n"
                                    f"Upgrade: {upgrade}\r\n\r\n").encode())
                    assert stream.readline().startswith(b"HTTP/1.1 400 ")
            # Send partial frames across a batch, then complete them in reverse order.
            with ExitStack() as clients:
                streams = []
                for index in range(20):
                    peer = clients.enter_context(connect())
                    stream = clients.enter_context(peer.makefile("rb"))
                    frame = request(credential=token if index % 2 else "wrong")
                    peer.sendall(frame[:-1])
                    streams.append((peer, stream, frame[-1:], 200 if index % 2 else 401))
                for peer, _, tail, _ in reversed(streams):
                    peer.sendall(tail + request(extra="Connection: close\r\n"))
                for _, stream, _, status in streams:
                    expect(stream, status)
                    expect(stream, 200)
                    assert stream.read(1) == b""
            # Exceed the simultaneous connection limit over time, exercising descriptor reuse.
            for _ in range(64):
                with connect() as client, client.makefile("rb") as stream:
                    client.sendall(request(extra="Connection: close\r\n"))
                    expect(stream, 200)
                    assert stream.read(1) == b""
            if test_streams:
                verify_streams(port, token, pending)
    print("Event loop framing, authorization, disconnect, descriptor reuse and shutdown passed")


def verify_streams(port, token, pending):
    from test_sync import ack, receive, subscribe

    def events(credential, cursor=None, lifetime=pending):
        client = HTTPConnection("127.0.0.1", port, timeout=4)
        lifetime.callback(client.close)
        headers = {"Authorization": "Bearer " + credential}
        if cursor is not None:
            headers["Last-Event-ID"] = str(cursor)
        client.request("GET", "/events/v1.user.observe?input=%7B%22id%22%3A%2210001%22%7D", headers=headers)
        response = lifetime.enter_context(client.getresponse())
        if credential != token:
            assert response.status == 401, response.status
            response.read()
            return
        assert response.status == 200, response.status
        assert response.chunked and not response.getheader("Content-Length")
        assert response.getheader("Content-Type").startswith("text/event-stream")
        return response

    def frame(response):
        fields = {}
        while True:
            line = response.readline()
            assert line, fields
            if not line.strip():
                return fields
            key, value = line.decode().strip().split(":", 1)
            fields[key] = value.strip()

    def delivery(response):
        assert int(frame(response)["retry"]) > 0
        event = frame(response)
        data = json.loads(event["data"])
        assert event["event"] == "delivery" and int(event["id"]) == data["revision"]
        return data

    events("wrong")
    with subscribe(port, "wrong") as ws:
        assert receive(ws) == {"error": "unauthenticated"}
    # Reconnect more often than the per-user limit before the next heartbeat.
    for _ in range(12):
        with ExitStack() as lifetime:
            snapshot = delivery(events(token, lifetime=lifetime))
            assert snapshot["snapshot"] and snapshot["value"] == {"id": "10001", "username": "Ada"}
    with subscribe(port, token) as ws:
        assert receive(ws) == snapshot
        client = HTTPConnection("127.0.0.1", port, timeout=4)
        try:
            client.request("POST", "/rpc/v1.user.update", '{"id":"10001","request":{"username":"Grace"}}',
                           {"Authorization": "Bearer " + token, "Idempotency-Key": secrets.token_hex(16),
                            "Content-Type": "application/json"})
            result = client.getresponse()
            assert result.status == 200, result.status
            value = json.loads(result.read())
            assert value == {"id": "10001", "username": "Grace"}
        finally:
            client.close()
        # Leave SSE open across shutdown. An unacknowledged socket must not block another subscriber.
        cursor = snapshot["revision"]
        update = delivery(events(token, cursor))
        assert update["revision"] == cursor + 1 and update["value"] == value
        try:
            ws.recv(timeout=0.3)
            raise AssertionError("Delivery before acknowledgement")
        except TimeoutError:
            pass
        ack(ws, cursor)
        assert receive(ws) == update
        ack(ws, update["revision"])
    with subscribe(port, token, after=cursor) as ws:
        assert receive(ws) == update
    print("Chunked SSE, WebSocket authorization, ACK backpressure and cursor recovery passed")


def verify_accounts(target, executable, baseline, *, is_probe=True):
    """Run both engines on one disposable database and verify replay and revocation across engines."""
    from test_postgres import isolated_postgres
    from test_soak import ACCOUNT_SECRET, SoakAccount

    with isolated_postgres() as (_, info, sql, _):
        for path in sorted((ROOT / "samples/backend/sql").glob("*.sql")):
            if path.name[:3] in {"001", "002", "003", "004", "005", "006", "009", "012", "013", "014"}:
                sql("-f", path)

        def server(probe):
            return running_backend(target, None, variant="release", postgres=info, secret_pattern=ACCOUNT_SECRET,
                                   settings={"KOTANDEM_PG_REUSE_PROFILE_TRANSACTION": "true"},
                                   executable=executable if probe else baseline, event_loop_probe=probe and is_probe)

        key = secrets.token_hex(16)
        trace = secrets.token_hex(16)

        def call(port, method, data, status, *, replay=False, keyed=False):
            headers = {"Authorization": bearer, "Content-Type": "application/json",
                       "X-Request-Id": "probe-123", "traceparent": f"00-{trace}-0123456789abcdef-01"}
            if keyed:
                headers["Idempotency-Key"] = key
            client = HTTPConnection("127.0.0.1", port, timeout=8)
            try:
                client.request("POST", "/rpc/v1." + method, json.dumps(data), headers)
                result = client.getresponse()
                assert result.status == status, (method, result.status)
                assert result.getheader("X-Request-Id") == "probe-123" and result.getheader("X-Trace-Id") == trace
                assert result.getheader("Idempotent-Replayed") == ("true" if replay else None)
                return result.read()
            finally:
                client.close()

        with server(True) as port:
            alice, bob = SoakAccount(port, 1), SoakAccount(port, 2)
            with alice.authorization(port) as bearer:
                denied = call(port, "user.get", {"id": bob.subject}, 403)
                update = {"id": alice.subject, "request": {"username": "林晓"}}
                first = call(port, "user.update", update, 200, keyed=True)
                assert json.loads(first) == {"id": alice.subject, "username": "林晓"}
                assert call(port, "user.update", update, 200, keyed=True, replay=True) == first
                call(port, "user.update", dict(update, request={"username": "Other"}), 409, keyed=True)
        with server(False) as port:
            assert call(port, "user.get", {"id": bob.subject}, 403) == denied
            assert call(port, "user.update", update, 200, keyed=True, replay=True) == first
            assert call(port, "user.get", {"id": alice.subject}, 200) == first
            call(port, "auth.logout", {}, 200)
        with server(True) as port:
            call(port, "user.update", update, 401, keyed=True)
            call(port, "user.get", {"id": alice.subject}, 401)
        assert sql("-Atc", "SELECT count(*) FROM kotandem.user_updates").strip() == "1"
    print("Account authorization, trace context, cross-engine replay and logout passed")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("target")
    parser.add_argument("probe", type=Path)
    parser.add_argument("baseline", nargs="?", type=Path)
    parser.add_argument("--streams", action="store_true", help="test subscriptions (requires websockets)")
    args = parser.parse_args()
    verify(args.target, args.probe.resolve(), args.streams)
    if args.baseline:
        verify_accounts(args.target, args.probe.resolve(), args.baseline.resolve())
