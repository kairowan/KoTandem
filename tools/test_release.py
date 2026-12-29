"""Verify a packaged release archive and, when the target matches the host, boot its backend for a smoke check."""
import argparse
import http.client
import json
import os
from pathlib import Path
import platform
import re
import signal
import subprocess
import sys
import tarfile
import tempfile
import time


ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(Path(__file__).resolve().parent))
from package_release import RELEASE_DIR, TARGETS, VARIANTS, project_version, release_stem, sha256_file  # noqa: E402


TOKEN = "release-check-" + "a" * 32


def host_target():
    machine = platform.machine().lower()
    if platform.system() == "Darwin" and machine in ("arm64", "aarch64"):
        return "macosArm64"
    if platform.system() == "Linux" and machine in ("x86_64", "amd64"):
        return "linuxX64"
    if platform.system() == "Linux" and machine in ("aarch64", "arm64"):
        return "linuxArm64"
    return None


def verify_checksum(archive):
    sidecar = archive.with_name(archive.name + ".sha256")
    assert sidecar.is_file(), "Missing checksum sidecar: {}".format(sidecar)
    fields = sidecar.read_text(encoding="utf-8").split()
    assert len(fields) == 2 and fields[1] == archive.name, sidecar.read_text(encoding="utf-8")
    assert fields[0] == sha256_file(archive), "Release archive checksum does not match"


def extract(archive, root, stem, executables=("bin/backend.kexe", "bin/user-client.kexe")):
    with tarfile.open(archive, "r:gz") as tar:
        members = tar.getmembers()
        assert members, "Release archive is empty"
        for member in members:
            path = Path(member.name)
            assert not path.is_absolute() and ".." not in path.parts, member.name
            assert member.isfile() or member.isdir(), "Unexpected archive member: {}".format(member.name)
            assert member.name == stem or member.name.startswith(stem + "/"), member.name
        for name in executables:
            member = tar.getmember(stem + "/" + name)
            assert member.mode & 0o111, "Executable bit missing: {}".format(name)
        try:
            tar.extractall(root, filter="data")
        except TypeError:
            tar.extractall(root)
    bundle = root / stem
    assert bundle.is_dir(), "Archive does not contain {}".format(stem)
    assert [path.name for path in root.iterdir()] == [stem], "Unexpected top-level archive files"
    return bundle


def verify_contents(bundle, version, target, variant):
    manifest = json.loads((bundle / "manifest.json").read_text(encoding="utf-8"))
    assert manifest["format"] == 1 and manifest["name"] == "KoTandem"
    assert manifest["version"] == version
    assert manifest["target"] == target and manifest["variant"] == variant
    revision = manifest.get("sourceRevision")
    assert revision is None or re.fullmatch(r"[0-9a-fA-F]{7,64}", revision), revision
    assert manifest.get("toolchain", {}).get("kotlin"), "Missing Kotlin toolchain version"
    assert manifest.get("toolchain", {}).get("gradle"), "Missing Gradle toolchain version"
    files = manifest["files"]
    assert isinstance(files, list) and files
    listed = {}
    for entry in files:
        relative = entry["path"]
        path = Path(relative)
        assert not path.is_absolute() and ".." not in path.parts, relative
        assert relative not in listed, relative
        listed[relative] = entry
        actual = bundle / path
        assert actual.is_file(), "Manifest file is missing: {}".format(relative)
        assert entry["bytes"] == actual.stat().st_size, "Size mismatch: {}".format(relative)
        assert entry["sha256"] == sha256_file(actual), "Digest mismatch: {}".format(relative)
    actual_files = sorted(
        path.relative_to(bundle).as_posix()
        for path in bundle.rglob("*")
        if path.is_file() and path.relative_to(bundle).as_posix() != "manifest.json"
    )
    assert sorted(listed) == actual_files, "Manifest does not list exactly the archive files"
    return listed


def verify_manifest(bundle, version, target, variant):
    listed = verify_contents(bundle, version, target, variant)
    assert len([path for path in listed if path.startswith("sql/") and path.endswith(".sql")]) >= 6
    assert not any(
        path.startswith("config/") and re.search(r"-local\.(?:yaml|yml|json)$", path) for path in listed
    ), "A local configuration file must not be packaged"
    required = {
        "bin/backend.kexe",
        "bin/user-client.kexe",
        "config/application.yaml",
        "config/application-local.example.yaml",
        "config/application-production.yaml",
        "config/client.yaml",
        "README.md",
        "DEPLOY.md",
        "deploy/systemd/kotandem.service",
        "deploy/nginx/kotandem.conf",
        "sql/001_users.sql",
        "sql/006_idempotency.sql",
        "sql/007_outbox.sql",
        "sql/008_outbox_leases.sql",
        "sql/009_idempotency_tenant.sql",
        "sql/010_inbox.sql",
        "sql/011_message_archive.sql",
        "sql/012_user_update_window.sql",
        "sql/013_active_sessions.sql",
        "sql/014_idempotency_lookup.sql",
    }
    missing = sorted(required - set(listed))
    assert not missing, "Required release files are missing: {}".format(missing)


def wait_for_ready(log, process, timeout=20):
    deadline = time.monotonic() + timeout
    with log.open("r", encoding="utf-8", errors="replace") as stream:
        while time.monotonic() < deadline and process.poll() is None:
            offset = stream.tell()
            line = stream.readline()
            if not line.endswith("\n"):
                stream.seek(offset)
            else:
                match = re.search(r'"event":"server\.ready","port":([0-9]{1,5})[,}]', line)
                if match:
                    return int(match.group(1))
            time.sleep(0.05)
    raise AssertionError("Packaged backend did not become ready:\n" + log.read_text(errors="replace")[-2000:])


def request(port, method, target, body=None, token=None):
    headers = {"Content-Type": "application/json"}
    if token is not None:
        headers["Authorization"] = "Bearer " + token
    connection = http.client.HTTPConnection("127.0.0.1", port, timeout=8)
    try:
        connection.request(method, target, body, headers)
        response = connection.getresponse()
        return response.status, json.loads(response.read())
    finally:
        connection.close()


def smoke(bundle, root):
    env = {
        key: value
        for key, value in os.environ.items()
        if not key.startswith(("KOTANDEM_", "PG"))
        or key in ("KOTANDEM_LIBPQ", "KOTANDEM_LIBCRYPTO")
    }
    env["KOTANDEM_TOKEN"] = TOKEN
    backend = bundle / "bin/backend.kexe"
    configuration = bundle / "config/application.yaml"
    checked = subprocess.run(
        [str(backend), "--check-config", "--config", str(configuration)],
        cwd=str(bundle),
        env=env,
        capture_output=True,
        text=True,
        timeout=20,
    )
    assert checked.returncode == 0, checked.stdout + checked.stderr
    summary = json.loads(checked.stdout)
    assert summary["event"] == "config.valid" and summary["auth"] == "demo"
    assert TOKEN not in checked.stdout + checked.stderr

    settings = root / "smoke.yaml"
    settings.write_text(
        "kotandem:\n  application:\n    environment: test\n  server:\n    host: 127.0.0.1\n    port: 0\n",
        encoding="utf-8",
    )
    log = root / "backend.log"
    with log.open("wb") as stream:
        process = subprocess.Popen(
            [str(backend), "--config", str(settings)],
            cwd=str(bundle),
            env=env,
            stdout=stream,
            stderr=subprocess.STDOUT,
        )
    try:
        port = wait_for_ready(log, process)
        assert request(port, "GET", "/health") == (200, {"status": "ok"})
        assert request(port, "GET", "/ready") == (200, {"status": "ready"})
        status, user = request(
            port,
            "POST",
            "/rpc/v1.user.get",
            '{"id":"10001"}',
            token=TOKEN,
        )
        assert status == 200 and user["id"] == "10001" and user.get("username"), (status, user)
        process.send_signal(signal.SIGTERM)
        assert process.wait(timeout=20) == 0, "Packaged backend did not stop cleanly"
    finally:
        if process.poll() is None:
            process.kill()
            process.wait()
    assert TOKEN not in log.read_text(encoding="utf-8", errors="replace")
    return "packaged backend started, answered RPC and stopped"


def verify(target, variant, version):
    stem = release_stem(version, target, variant)
    archive = RELEASE_DIR / (stem + ".tar.gz")
    assert archive.is_file(), "Missing {}; run ./build.sh package {} {}".format(archive, target, variant)
    verify_checksum(archive)
    with tempfile.TemporaryDirectory() as temporary:
        root = Path(temporary)
        bundle = extract(archive, root, stem)
        verify_manifest(bundle, version, target, variant)
        if host_target() == target:
            outcome = smoke(bundle, root)
        else:
            outcome = "execution skipped on this host"
    print("Release bundle verified: {} ({})".format(archive.relative_to(ROOT), outcome))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("target", nargs="?", choices=TARGETS)
    parser.add_argument("variant", nargs="?", default="release", choices=VARIANTS)
    parser.add_argument("--version", default=None)
    args = parser.parse_args()
    target = args.target or host_target()
    if target is None:
        parser.error("Cannot infer a supported host; pass a target explicitly")
    version = args.version or os.environ.get("KOTANDEM_VERSION") or project_version()
    verify(target, args.variant, version)


if __name__ == "__main__":
    main()
