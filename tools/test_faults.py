"""Inject truncated requests, overload, bad correlation headers and a restart; verify recovery."""
import argparse
import http.client
import json
import secrets
import socket
import time

from test_native import running_backend


def request(port, token, *, headers=None, method="v1.user.get", body=b'{"id":"10001"}', timeout=8):
    values = {"Content-Type": "application/json", "Authorization": "Bearer " + token}
    if headers:
        values.update(headers)
    connection = http.client.HTTPConnection("127.0.0.1", port, timeout=timeout)
    try:
        connection.request("POST", "/rpc/" + method, body, values)
        response = connection.getresponse()
        return response.status, response.read()
    finally:
        connection.close()


def partial_request(port, token, *, extra=b"", content_length=100):
    sock = socket.create_connection(("127.0.0.1", port), timeout=3)
    headers = (
        "POST /rpc/v1.user.get HTTP/1.1\r\n"
        f"Host: 127.0.0.1:{port}\r\n"
        "Authorization: Bearer " + token + "\r\n"
        "Content-Type: application/json\r\n"
        f"Content-Length: {content_length}\r\n"
    ).encode() + extra + b"\r\n"
    sock.sendall(headers + b"{")
    return sock


def read_response(sock):
    raw = b""
    while b"\r\n\r\n" not in raw:
        raw += sock.recv(4096)
    head, rest = raw.split(b"\r\n\r\n", 1)
    status = int(head.split(None, 2)[1])
    length = None
    for line in head.split(b"\r\n")[1:]:
        if line.lower().startswith(b"content-length:"):
            length = int(line.split(b":", 1)[1])
    while length is not None and len(rest) < length:
        rest += sock.recv(4096)
    return status, rest


def verify(target, variant):
    token = secrets.token_hex(32)
    settings = {
        "KOTANDEM_MAX_REQUESTS": "1",
        "KOTANDEM_MAX_PENDING_REQUESTS": "0",
        "KOTANDEM_QUEUE_TIMEOUT_MS": "100",
        "KOTANDEM_REQUEST_TIMEOUT_MS": "3000",
    }
    with running_backend(target, token, variant, settings=settings) as port:
        slow = partial_request(port, token)
        time.sleep(0.15)
        try:
            status, body = request(port, token, timeout=3)
            assert status == 503 and json.loads(body) == {"code": "overloaded"}, (status, body)
        finally:
            slow.close()
        deadline = time.monotonic() + 3
        while True:
            status, body = request(port, token)
            if status == 200:
                assert json.loads(body)["id"] == "10001"
                break
            assert time.monotonic() < deadline, (status, body)
            time.sleep(0.05)

        # The request budget applies before the body is consumed, and a malformed header is a client error.
        for headers, expected in [
            ({"X-Request-Id": "bad id"}, 400),
            ({"X-Request-Id": "a"}, 200),
            ({"X-Trace-Id": "trace_1"}, 200),
            ({"X-Request-Timeout-Ms": "0"}, 400),
            ({"X-Request-Timeout-Ms": "1"}, 504),
        ]:
            status, body = request(port, token, headers=headers)
            assert status == expected, (headers, status, body)

        slow_timeout = partial_request(port, token, extra=b"X-Request-Timeout-Ms: 50\r\n")
        try:
            slow_timeout.settimeout(2)
            status, _ = read_response(slow_timeout)
            assert status == 504, status
        finally:
            slow_timeout.close()
        assert request(port, token)[0] == 200

    with running_backend(target, token, variant) as port:
        status, body = request(port, token)
        assert status == 200 and json.loads(body)["id"] == "10001"
    print(f"Fault injection and restart recovery passed: {target}/{variant}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("target", choices=["linuxX64", "linuxArm64", "macosArm64"])
    parser.add_argument("--variant", choices=["debug", "release"], default="debug")
    options = parser.parse_args()
    verify(options.target, options.variant)


if __name__ == "__main__":
    main()
