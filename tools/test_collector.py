"""Check actual span ingestion by a local upstream Collector. No remote exporter."""
from pathlib import Path
import http.client
import json
import secrets
import socket
import subprocess
import sys
import tempfile
import time

from test_native import running_backend


def verify(target, executable):
    with tempfile.TemporaryDirectory() as temp, socket.socket() as reserved:
        reserved.bind(("127.0.0.1", 0))
        port = reserved.getsockname()[1]
        receiver = f"127.0.0.1:{port}"
        config = Path(temp) / "collector.yaml"
        config.write_text(json.dumps({
            "receivers": {"otlp": {"protocols": {"http": {"endpoint": receiver}}}},
            "exporters": {"debug": {"verbosity": "detailed"}},
            "service": {"telemetry": {"metrics": {"level": "none"}},
                        "pipelines": {"traces": {"receivers": ["otlp"], "exporters": ["debug"]}}},
        }))
        log = Path(temp) / "collector.log"
        reserved.close()
        with log.open("wb") as output:
            collector = subprocess.Popen([executable, "--config", config], stdout=output, stderr=output)
            try:
                deadline = time.monotonic() + 15
                while True:
                    assert collector.poll() is None, "Collector startup failed"
                    try:
                        with socket.create_connection(("127.0.0.1", port), timeout=1):
                            break
                    except OSError:
                        assert time.monotonic() < deadline, "Collector startup timed out"
                        time.sleep(0.1)
                token = secrets.token_hex(32)
                trace = secrets.token_hex(16)
                settings = dict(KOTANDEM_OTLP_ENDPOINT="http://" + receiver, KOTANDEM_OTLP_INTERVAL_MS="100")
                with running_backend(target, token, settings=settings) as server:
                    conn = http.client.HTTPConnection("127.0.0.1", server, timeout=5)
                    try:
                        conn.request("POST", "/rpc/v1.user.get", b'{"id":"10001"}', {
                            "Content-Type": "application/json", "X-Trace-Id": trace,
                            "Authorization": "Bearer " + token,
                        })
                        result = conn.getresponse()
                        assert result.status == 200
                        result.read()
                    finally:
                        conn.close()
                    deadline = time.monotonic() + 8
                    while trace not in log.read_text():
                        assert time.monotonic() < deadline, "Collector did not decode the requested trace"
                        time.sleep(0.1)
            finally:
                if collector.poll() is None:
                    collector.terminate()
                    collector.wait(timeout=10)
        text = log.read_text()
        assert token not in text and "v1.user.get" in text
        print("OTLP Collector decoded the requested trace and RPC name without credentials")


if __name__ == "__main__":
    verify(*sys.argv[1:])
