"""Exercise the local read-only console with synthetic sensitive inputs."""
import http.client
import json
from pathlib import Path
import signal
import subprocess
import sys
import tempfile
from urllib.parse import urlsplit

from dev_console import ROOT


def verify(root):
    log, store = root / "events.jsonl", root / "profiles.json"
    log.write_text(json.dumps({"event": "rpc.completed", "procedure": "v1.user.get", "duration_ms": 123,
                               "status": 200, "credential": "never-show", "database": {"pool_active": 7}}))
    store.write_text(json.dumps({"entries": [{"namespace": "offline.queue:never-show",
                                             "text": json.dumps({"state": "RETRY", "payload": "never-show"})}]}))
    proc = subprocess.Popen([sys.executable, ROOT / "tools/dev_console.py", "--events", log, "--offline", store],
                            stdout=subprocess.PIPE, text=True)
    try:
        url = urlsplit(proc.stdout.readline().strip())
        assert url.hostname == "127.0.0.1"
        for path, host, expected in [(url.path, url.netloc, 200), ("/", url.netloc, 404), (url.path, "example.org", 404)]:
            conn = http.client.HTTPConnection(url.hostname, url.port, timeout=3)
            try:
                conn.request("GET", path, headers={"Host": host})
                response = conn.getresponse()
                content = response.read().decode()
                assert response.status == expected and "never-show" not in content
                if expected == 200:
                    assert all(value in content for value in ["v1.user.get", "RETRY", "123", "pool_active"])
                    assert response.getheader("Cache-Control") == "no-store"
            finally:
                conn.close()
    finally:
        proc.send_signal(signal.SIGINT)
        proc.wait(timeout=4)
    print("Loopback console, route list, counters, queue privacy and host restrictions passed")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as folder:
        verify(Path(folder))
