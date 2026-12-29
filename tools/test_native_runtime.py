"""End-to-end gate for optional Rust in a fresh, independent SDK project."""
import argparse
import http.client
import json
from pathlib import Path
import secrets
import subprocess
import tempfile

from check_native_size import failures, measure
from native_runtime import TRIPLES
from package_release import sha256_file
from test_native import process_env, wait_for_port
from test_scaffold import init_project


def exercise(server):
    token = secrets.token_hex(32)
    env = process_env(token)
    with tempfile.NamedTemporaryFile() as log:
        proc = subprocess.Popen([server, "0"], env=env, stdout=log, stderr=log)
        try:
            port = wait_for_port(proc, log.name)
            for auth in (False, True):
                headers = {"Content-Type": "application/json"}
                if auth:
                    headers["Authorization"] = "Bearer " + token
                connection = http.client.HTTPConnection("127.0.0.1", port, timeout=10)
                try:
                    connection.request("POST", "/rpc/v1.greeting.hello", b'{"name":"Ada"}', headers)
                    response = connection.getresponse()
                    assert response.status == (200 if auth else 401), response.status
                    if auth:
                        assert json.loads(response.read()) == "Hello, Ada!"
                finally:
                    connection.close()
        finally:
            proc.terminate()
            try:
                proc.wait(timeout=15)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()
                raise
        assert token.encode() not in Path(log.name).read_bytes()


def verify(target, bundle):
    assert not failures("standard", 8_000_000, 3_000_000)
    assert failures("standard", 8_000_001, 3_000_001) == ["stripped_bytes", "gzip_bytes"]
    cap = target[0].upper() + target[1:]
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        project = root / "demo"
        init_project(root, "demo", "--package", "dev.example.demo")
        # A generated project must not execute Cargo, even on a host that built the archive.
        cargo = root / "cargo"
        cargo.write_text("#!/bin/sh\ntouch \"$(dirname \"$0\")/cargo-invoked\"\nexit 1\n")
        cargo.chmod(0o755)
        env = process_env(None)
        env["PATH"] = f"{root}:{env['PATH']}"

        def gradle(task, profile, digest, failure=None):
            args = ["./gradlew", "--configuration-cache", f"-PkoTarget={target}", f"-PkoRuntime={profile}"]
            if digest:
                args += [f"-PkoRuntimeBundle={bundle}", f"-PkoRuntimeSha256={digest}"]
            result = subprocess.run(args + [task], cwd=project, env=env, timeout=900,
                                    stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
            if failure:
                assert result.returncode and failure in result.stdout, result.stdout[-3000:]
            else:
                assert result.returncode == 0, result.stdout[-3000:]
            return result.stdout

        sha = sha256_file(bundle)
        gradle(":server:prepareKoTandemRuntime", "standard", "0" * 64, "Runtime SHA-256 mismatch")
        gradle(":server:prepareKoTandemRuntime", "performance", sha, "Runtime SDK, target, profile or feature mismatch")
        executable = project / "server/build/bin" / target / "releaseExecutable/server.kexe"
        for profile in ("standard", "minimal"):
            log = gradle(f":server:linkReleaseExecutable{cap}", profile, sha if profile == "standard" else None)
            assert ("prepareKoTandemRuntime" in log) == (profile == "standard")
            names = subprocess.check_output(["nm", str(executable)], text=True)
            assert ("kt_listen" in names) == (profile == "standard")
            assert "kt_pg_watch" not in names
            out = root / (profile + ".kexe")
            report = measure(executable, profile, out)
            print(json.dumps(report), flush=True)
            assert not report["failures"]
            exercise(out)
        assert not (root / "cargo-invoked").exists()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("target", choices=TRIPLES)
    parser.add_argument("standard_http_bundle", type=Path)
    args = parser.parse_args()
    verify(args.target, args.standard_http_bundle.resolve())
