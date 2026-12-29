"""Assemble linked native executables, configuration, migrations and deployment notes into a versioned archive."""
import argparse
import gzip
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tarfile
import tempfile


ROOT = Path(__file__).resolve().parents[1]
TARGETS = ("macosArm64", "linuxX64", "linuxArm64")
VARIANTS = ("debug", "release")
RELEASE_DIR = ROOT / "build/release"
FORMAT = 1
_VERSION = re.compile(r"^[0-9]+\.[0-9]+\.[0-9]+(?:-[0-9A-Za-z.-]+)?(?:\+[0-9A-Za-z.-]+)?$")


def project_version():
    text = (ROOT / "gradle.properties").read_text(encoding="utf-8")
    values = [line.split("=", 1)[1].strip() for line in text.splitlines() if line.startswith("koVersion=")]
    if len(values) != 1:
        raise SystemExit("gradle.properties must contain exactly one koVersion value")
    return values[0]


def validate_version(version):
    if not _VERSION.fullmatch(version) or ".." in version:
        raise ValueError("Version must be a semantic version without path characters")


def release_stem(version, target, variant):
    if target not in TARGETS or variant not in VARIANTS:
        raise ValueError("Unsupported target or variant")
    validate_version(version)
    suffix = "" if variant == "release" else "-debug"
    return "kotandem-{}-{}{}".format(version, target, suffix)


def sha256_file(path):
    digest = hashlib.sha256()
    with Path(path).open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def _shell_value(text, pattern):
    found = re.search(pattern, text, re.MULTILINE)
    return found.group(1) if found else None


def _toolchain():
    versions = (ROOT / "gradle/libs.versions.toml").read_text(encoding="utf-8")
    wrapper = (ROOT / "gradle/wrapper/gradle-wrapper.properties").read_text(encoding="utf-8")
    kotlin = _shell_value(versions, r'^kotlin\s*=\s*"([^"]+)"')
    gradle = _shell_value(wrapper, r"gradle-([0-9.]+)-(?:bin|all)\.zip")
    return {key: value for key, value in (("kotlin", kotlin), ("gradle", gradle)) if value}


def _revision():
    revision = os.environ.get("GITHUB_SHA") or os.environ.get("KOTANDEM_SOURCE_REVISION")
    if revision and re.fullmatch(r"[0-9a-fA-F]{7,64}", revision):
        return revision
    try:
        result = subprocess.run(
            ["git", "-C", str(ROOT), "rev-parse", "HEAD"],
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            text=True,
            timeout=5,
        )
    except (OSError, subprocess.SubprocessError):
        return None
    value = result.stdout.strip()
    return value if result.returncode == 0 and re.fullmatch(r"[0-9a-fA-F]{7,64}", value) else None


def _inputs(target, variant):
    executable = "{}Executable".format(variant)
    names = ("backend", "user-client")
    items = []
    for name in names:
        source = ROOT / "samples" / name / "build/bin" / target / executable / (name + ".kexe")
        items.append((source, Path("bin") / (name + ".kexe")))
    for name in (
        "application.yaml",
        "application-production.yaml",
        "application-test.yaml",
        "application-local.example.yaml",
        "client.yaml",
    ):
        items.append((ROOT / "config" / name, Path("config") / name))
    for source in sorted((ROOT / "samples/backend/sql").glob("*.sql")):
        items.append((source, Path("sql") / source.name))
    items.append((ROOT / "README.md", Path("README.md")))
    items.append((ROOT / "gradle.properties", Path("gradle.properties")))
    items.append((ROOT / "deploy/README.md", Path("DEPLOY.md")))
    items.append((ROOT / "deploy/README.md", Path("deploy/README.md")))
    items.append((ROOT / "deploy/systemd/kotandem.service", Path("deploy/systemd/kotandem.service")))
    items.append((ROOT / "deploy/nginx/kotandem.conf", Path("deploy/nginx/kotandem.conf")))
    return items


def _stage(staging, target, variant):
    for source, relative in _inputs(target, variant):
        if not source.is_file() or source.stat().st_size == 0:
            raise SystemExit("Missing build input: {}".format(source.relative_to(ROOT)))
        destination = staging / relative
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source, destination)
        if relative.parts[0] == "bin":
            destination.chmod(0o755)
        else:
            destination.chmod(0o644)
    manifest = {
        "format": FORMAT,
        "name": "KoTandem",
        "version": None,
        "target": target,
        "variant": variant,
        "sourceRevision": _revision(),
        "toolchain": _toolchain(),
        "files": [],
    }
    return manifest


def _manifest(staging, manifest):
    files = []
    for path in sorted(staging.rglob("*"), key=lambda item: item.relative_to(staging).as_posix()):
        if not path.is_file():
            continue
        relative = path.relative_to(staging).as_posix()
        if relative == "manifest.json":
            continue
        files.append({"path": relative, "bytes": path.stat().st_size, "sha256": sha256_file(path)})
    manifest["files"] = files
    return manifest


def _write_archive(staging, archive, top):
    with archive.open("wb") as raw:
        with gzip.GzipFile(fileobj=raw, filename="", mode="wb", mtime=0, compresslevel=9) as compressed:
            with tarfile.open(fileobj=compressed, mode="w", format=tarfile.GNU_FORMAT) as tar:
                root = tarfile.TarInfo(top)
                root.type = tarfile.DIRTYPE
                root.mode = 0o755
                root.uid = root.gid = 0
                root.uname = root.gname = ""
                root.mtime = 0
                tar.addfile(root)
                for path in sorted(staging.rglob("*"), key=lambda item: item.relative_to(staging).as_posix()):
                    relative = path.relative_to(staging).as_posix()
                    info = tar.gettarinfo(str(path), arcname=top + "/" + relative)
                    info.uid = info.gid = 0
                    info.uname = info.gname = ""
                    info.mtime = 0
                    if path.is_dir():
                        info.mode = 0o755
                        tar.addfile(info)
                    else:
                        info.mode = 0o755 if relative.startswith("bin/") or relative in ("kotandem", "gradlew") else 0o644
                        with path.open("rb") as content:
                            tar.addfile(info, content)


def write_bundle(staging, stem, version, manifest):
    archive = RELEASE_DIR / (stem + ".tar.gz")
    manifest["version"] = version
    _manifest(staging, manifest)
    (staging / "manifest.json").write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2, sort_keys=True) + "\n", encoding="utf-8"
    )
    temporary_archive = staging.parent / archive.name
    _write_archive(staging, temporary_archive, stem)
    digest = sha256_file(temporary_archive)
    receipt = temporary_archive.with_name(archive.name + ".sha256")
    receipt.write_text("{}  {}\n".format(digest, archive.name), encoding="utf-8")
    os.replace(temporary_archive, archive)
    os.replace(receipt, RELEASE_DIR / receipt.name)
    print("Release bundle: {}".format(archive.relative_to(ROOT)))
    print("SHA-256: {}".format(digest))
    return archive


def package(target, variant, version):
    RELEASE_DIR.mkdir(parents=True, exist_ok=True)
    stem = release_stem(version, target, variant)
    with tempfile.TemporaryDirectory(dir=str(RELEASE_DIR)) as temporary:
        staging = Path(temporary) / "bundle"
        staging.mkdir()
        return write_bundle(staging, stem, version, _stage(staging, target, variant))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("target", choices=TARGETS)
    parser.add_argument("variant", nargs="?", default="release", choices=VARIANTS)
    parser.add_argument("--version", default=None, help="defaults to koVersion in gradle.properties")
    args = parser.parse_args()
    version = args.version or os.environ.get("KOTANDEM_VERSION") or project_version()
    package(args.target, args.variant, version)


if __name__ == "__main__":
    main()
