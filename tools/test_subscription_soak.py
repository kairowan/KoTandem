"""Exercise PostgreSQL subscription recovery under delayed ACKs and repeated disconnects."""
import argparse
import http.client
import json
import math
import os
from pathlib import Path
import secrets
import sys
import time

from test_native import ROOT, running_backend
from test_postgres import isolated_postgres
from test_sync import ack, receive, subscribe


def run(options, port, token):
    writes = 0
    reconnects = 0
    delivered = 0
    peak_lag = 0
    slowest_recovery = 0
    connection = http.client.HTTPConnection("127.0.0.1", port, timeout=10)

    def write():
        nonlocal writes
        name = f"Change-{writes + 1}"
        body = json.dumps({"id": "10001", "request": {"username": name}})
        connection.request("POST", "/rpc/v1.user.update", body, {
            "Content-Type": "application/json", "Authorization": "Bearer " + token,
            "Idempotency-Key": secrets.token_hex(16),
        })
        response = connection.getresponse()
        assert response.status == 200, response.status
        assert json.loads(response.read())["username"] == name
        writes += 1

    def change(ws):
        deadline = time.monotonic() + 12
        while time.monotonic() < deadline:
            frame = receive(ws)
            if frame:
                return frame
            ws.send("{}")  # Heartbeat while caught up.
        raise TimeoutError("Subscription stalled while waiting for a committed revision")

    started = time.monotonic()
    next_progress = 300
    try:
        with subscribe(port, token) as ws:
            snapshot = change(ws)
            assert snapshot["snapshot"] and snapshot["value"]["username"] == "Ada"
            initial = cursor = snapshot["revision"]
            ack(ws, cursor)
        while True:
            with subscribe(port, token, after=cursor) as ws:
                for _ in range(options.batch):
                    write()
                peak_lag = max(peak_lag, initial + writes - cursor)
                pending = change(ws)
                assert pending["revision"] == cursor + 1
                # Disconnect after delivery but before committing or acknowledging this frame.
                ws.socket.close()
            time.sleep(options.pause)
            write()  # Another update commits while the subscriber is offline.
            peak_lag = max(peak_lag, initial + writes - cursor)
            before = time.monotonic()
            with subscribe(port, token, after=cursor) as ws:
                reconnects += 1
                while delivered < writes:
                    frame = change(ws)
                    if pending is not None:
                        assert frame == pending
                        pending = None
                    assert frame == {"revision": cursor + 1,
                                     "value": {"id": "10001", "username": f"Change-{delivered + 1}"}}
                    time.sleep(options.ack_delay)
                    cursor += 1
                    delivered += 1
                    ack(ws, cursor)
                slowest_recovery = max(slowest_recovery, time.monotonic() - before)
            elapsed = time.monotonic() - started
            if elapsed >= next_progress:
                print(f"elapsed={elapsed:.1f}s applied={delivered} reconnects={reconnects} lag={initial + writes - cursor}",
                      file=sys.stderr, flush=True)
                next_progress += 300
            if elapsed >= options.seconds:
                break
        assert cursor == initial + writes and delivered == writes
        return dict(target=options.target, variant=options.variant, elapsed_seconds=round(elapsed, 3),
                    writes=writes, applied=delivered, reconnects=reconnects, max_lag_revisions=peak_lag,
                    final_lag_revisions=initial + writes - cursor, ack_delay_seconds=options.ack_delay,
                    offline_seconds=options.pause, max_recovery_ms=round(slowest_recovery * 1000, 3))
    finally:
        connection.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("target", choices=["macosArm64", "linuxX64", "linuxArm64"])
    parser.add_argument("--variant", choices=["debug", "release"], default="release")
    parser.add_argument("--executable", type=Path, help="Use a trusted local Native backend executable")
    parser.add_argument("--seconds", type=float, default=60)
    parser.add_argument("--pause", type=float, default=1)
    parser.add_argument("--ack-delay", type=float, default=0.1)
    parser.add_argument("--batch", type=int, default=3)
    options = parser.parse_args()
    if not __debug__ or not (math.isfinite(options.seconds) and options.seconds > 0 and
                             0 <= options.pause <= 60 and 0 <= options.ack_delay <= 1 and 1 <= options.batch <= 100):
        parser.error("Enable assertions and use positive seconds, pause 0..60, ACK delay 0..1 and batch 1..100")
    if options.executable:
        options.executable = options.executable.resolve()
        if not options.executable.is_file() or not os.access(options.executable, os.X_OK):
            parser.error("Expected an executable backend file")
    with isolated_postgres() as (_, info, sql, _):
        for migration in sorted((ROOT / "samples/backend/sql").glob("*.sql")):
            sql("-f", migration)
        token = secrets.token_hex(32)
        with running_backend(options.target, token, options.variant, postgres=info, executable=options.executable) as port:
            result = run(options, port, token)
    if options.executable:
        result["backend"] = options.executable.stem
    print(json.dumps(result))


if __name__ == "__main__":
    main()
