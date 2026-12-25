#!/usr/bin/env python3
"""Stage, verify, bundle, and upload KoTandem Maven Central releases.

All credentials and signing keys are read strictly from environment variables
(CENTRAL_USERNAME, CENTRAL_PASSWORD, SIGNING_KEY, SIGNING_PASSWORD) and are
never stored in or printed by this script.
"""

from __future__ import annotations

import argparse
import base64
import fnmatch
import hashlib
import os
import pathlib
import shutil
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request
import uuid
import xml.etree.ElementTree as ET
import zipfile

ROOT = pathlib.Path(__file__).resolve().parent.parent
DEFAULT_GROUP = "io.github.kairowan"
DEFAULT_STAGING_DIR = ROOT / "build" / "central-staging"

FORBIDDEN_TRACKED_PATTERNS = (
    ".env",
    ".env.*",
    "local.properties",
    "publish.local.properties",
    "gradle-local.properties",
    "*.gpg",
    "*.asc",
    "*.key",
    "*.pem",
    "*.p12",
    "*.jks",
    "secring*",
    "config/*-local.yaml",
    "config/*-local.yml",
    "config/*-local.json",
    "config/*.secret.*",
)

FORBIDDEN_SECRET_MARKERS = (
    "BEGIN PGP PRIVATE KEY BLOCK",
    "BEGIN RSA PRIVATE KEY",
    "BEGIN OPENSSH PRIVATE KEY",
    "BEGIN PRIVATE KEY",
)

CHECKSUM_SUFFIXES = (".md5", ".sha1", ".sha256", ".sha512")


def run(cmd: list[str], env: dict[str, str] | None = None) -> None:
    print("+", " ".join(cmd), flush=True)
    subprocess.run(cmd, cwd=ROOT, env=env, check=True)


def check_git_secrets() -> None:
    result = subprocess.run(
        ["git", "ls-files"],
        cwd=ROOT,
        check=True,
        capture_output=True,
        text=True,
    )
    tracked = [line.strip() for line in result.stdout.splitlines() if line.strip()]
    violations: list[str] = []
    for rel in tracked:
        name = pathlib.PurePosixPath(rel).name
        for pattern in FORBIDDEN_TRACKED_PATTERNS:
            if fnmatch.fnmatch(rel, pattern) or fnmatch.fnmatch(name, pattern):
                violations.append(f"Tracked secret/local config file forbidden: {rel}")
                break
        if rel.startswith(("config/", ".github/workflows/")) or rel == "gradle.properties":
            path = ROOT / rel
            if path.is_file():
                text = path.read_text(encoding="utf-8", errors="ignore")
                for marker in FORBIDDEN_SECRET_MARKERS:
                    if marker in text:
                        violations.append(f"Private key marker found in tracked file: {rel}")
    if violations:
        raise SystemExit("Secret-hygiene check failed:\n" + "\n".join(f"  - {v}" for v in violations))
    print("Secret-hygiene check passed: zero tracked local configs or private keys.", flush=True)


def stage(args: argparse.Namespace) -> None:
    check_git_secrets()
    staging_dir = pathlib.Path(args.staging_dir).resolve()
    if staging_dir.exists():
        shutil.rmtree(staging_dir)
    staging_dir.mkdir(parents=True, exist_ok=True)
    repo_url = staging_dir.as_uri()

    gradle = str(ROOT / "gradlew")
    common_flags = [
        "--console=plain",
        "--configuration-cache",
        f"-PkoGroup={args.group}",
        f"-PkoVersion={args.version}",
        f"-PkoPublishUrl={repo_url}",
    ]
    if args.require_signing:
        common_flags.append("-PkoRequireSigning=true")

    root_cmd = [gradle, *common_flags]
    if args.target:
        root_cmd.append(f"-PkoTarget={args.target}")
    root_cmd.append("publishAllPublicationsToStagingRepository")
    run(root_cmd)

    plugin_cmd = [
        gradle,
        "-p",
        "kotandem-gradle-plugin",
        *common_flags,
        "publishAllPublicationsToStagingRepository",
    ]
    run(plugin_cmd)
    print(f"Staged {args.group}:{args.version} into {staging_dir}", flush=True)


def _strip_ns(tag: str) -> str:
    return tag.split("}", 1)[-1] if "}" in tag else tag


def _find_text(element: ET.Element, *path: str) -> str:
    cur = element
    for part in path:
        nxt = None
        for child in cur:
            if _strip_ns(child.tag) == part:
                nxt = child
                break
        if nxt is None:
            return ""
        cur = nxt
    return (cur.text or "").strip()


def _ensure_checksums(path: pathlib.Path) -> None:
    data = path.read_bytes()
    for algo, suffix in (("md5", ".md5"), ("sha1", ".sha1")):
        out = path.with_name(path.name + suffix)
        if not out.exists():
            digest = hashlib.new(algo, data).hexdigest()
            out.write_text(digest, encoding="utf-8")


def _is_artifact_file(path: pathlib.Path) -> bool:
    name = path.name
    if name.startswith("maven-metadata.xml"):
        return False
    if name.endswith(".asc") or name.endswith(CHECKSUM_SUFFIXES):
        return False
    return True


def verify(args: argparse.Namespace) -> None:
    check_git_secrets()
    staging_dir = pathlib.Path(args.staging_dir).resolve()
    if not staging_dir.is_dir():
        raise SystemExit(f"Staging directory does not exist: {staging_dir}")

    expected_prefix = args.group.replace(".", "/") + "/"
    require_signing = args.require_signing or bool(os.environ.get("SIGNING_KEY", "").strip())

    poms: list[pathlib.Path] = []
    errors: list[str] = []

    for path in sorted(staging_dir.rglob("*")):
        if not path.is_file():
            continue
        rel = path.relative_to(staging_dir).as_posix()
        if not rel.startswith(expected_prefix):
            errors.append(f"Artifact outside verified Maven Central namespace '{expected_prefix}': {rel}")
            continue
        if path.name.endswith(".pom"):
            poms.append(path)
        if _is_artifact_file(path):
            _ensure_checksums(path)
            if require_signing and not path.with_name(path.name + ".asc").is_file():
                errors.append(f"Missing PGP signature (.asc) for {rel}")

    if not poms:
        raise SystemExit(f"No POM files found under {staging_dir}")

    for pom_path in poms:
        rel_pom = pom_path.relative_to(staging_dir).as_posix()
        root = ET.parse(pom_path).getroot()
        for field_path in (
            ("name",),
            ("description",),
            ("url",),
            ("licenses", "license", "name"),
            ("licenses", "license", "url"),
            ("developers", "developer", "id"),
            ("scm", "url"),
            ("scm", "connection"),
        ):
            if not _find_text(root, *field_path):
                errors.append(f"POM {rel_pom} is missing required Maven Central field <{'/'.join(field_path)}>")

        packaging = _find_text(root, "packaging") or "jar"
        version_dir = pom_path.parent
        sibling_names = {p.name for p in version_dir.iterdir() if p.is_file()}
        has_binary = any(
            (n.endswith(".jar") or n.endswith(".klib"))
            and not n.endswith("-sources.jar")
            and not n.endswith("-javadoc.jar")
            for n in sibling_names
        )
        if packaging != "pom" and has_binary:
            if not any(n.endswith("-javadoc.jar") for n in sibling_names):
                errors.append(f"Missing -javadoc.jar in {version_dir.relative_to(staging_dir).as_posix()}")
            if not any(n.endswith("-sources.jar") for n in sibling_names):
                errors.append(f"Missing -sources.jar in {version_dir.relative_to(staging_dir).as_posix()}")

    if errors:
        raise SystemExit(
            f"Maven Central verification failed ({len(errors)} issue(s)):\n"
            + "\n".join(f"  - {e}" for e in errors[:40])
        )
    signing_note = "with PGP signatures" if require_signing else "unsigned (local check)"
    print(
        f"Maven Central verification passed: {len(poms)} publications under {args.group} ({signing_note}).",
        flush=True,
    )


def bundle(args: argparse.Namespace) -> pathlib.Path:
    staging_dir = pathlib.Path(args.staging_dir).resolve()
    out_zip = pathlib.Path(args.output or (ROOT / "build" / f"central-bundle-{args.version}.zip")).resolve()
    out_zip.parent.mkdir(parents=True, exist_ok=True)

    count = 0
    with zipfile.ZipFile(out_zip, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for path in sorted(staging_dir.rglob("*")):
            if not path.is_file():
                continue
            if path.name.startswith("maven-metadata.xml"):
                continue
            arcname = path.relative_to(staging_dir).as_posix()
            zf.write(path, arcname)
            count += 1
    if count == 0:
        raise SystemExit(f"No files written to bundle from {staging_dir}")
    print(f"Created Maven Central bundle: {out_zip} ({count} files)", flush=True)
    return out_zip


def upload(args: argparse.Namespace) -> None:
    username = os.environ.get("CENTRAL_USERNAME", "").strip()
    password = os.environ.get("CENTRAL_PASSWORD", "").strip()
    if not username or not password:
        raise SystemExit("Set CENTRAL_USERNAME and CENTRAL_PASSWORD environment variables to upload to Maven Central")

    bundle_path = pathlib.Path(args.bundle or (ROOT / "build" / f"central-bundle-{args.version}.zip")).resolve()
    if not bundle_path.is_file():
        raise SystemExit(f"Bundle zip does not exist: {bundle_path}")

    token = base64.b64encode(f"{username}:{password}".encode("utf-8")).decode("ascii")
    boundary = f"----KoTandemBoundary{uuid.uuid4().hex}"
    body = bytearray()
    body.extend(f"--{boundary}\r\n".encode("ascii"))
    body.extend(
        f'Content-Disposition: form-data; name="bundle"; filename="{bundle_path.name}"\r\n'.encode("utf-8")
    )
    body.extend(b"Content-Type: application/octet-stream\r\n\r\n")
    body.extend(bundle_path.read_bytes())
    body.extend(f"\r\n--{boundary}--\r\n".encode("ascii"))

    query = urllib.parse.urlencode(
        {
            "name": f"kotandem-{args.version}",
            "publishingType": args.publishing_type,
        }
    )
    url = f"https://central.sonatype.com/api/v1/publisher/upload?{query}"
    req = urllib.request.Request(
        url,
        data=bytes(body),
        method="POST",
        headers={
            "Authorization": f"Bearer {token}",
            "Content-Type": f"multipart/form-data; boundary={boundary}",
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=300) as resp:
            deployment_id = resp.read().decode("utf-8", errors="replace").strip()
            print(f"Uploaded to Sonatype Central Portal (HTTP {resp.status}). Deployment ID: {deployment_id}", flush=True)
    except urllib.error.HTTPError as exc:
        detail = exc.read().decode("utf-8", errors="replace")
        raise SystemExit(f"Sonatype Central upload failed (HTTP {exc.code}): {detail}") from exc


def main() -> None:
    parser = argparse.ArgumentParser(description="KoTandem Maven Central release helper")
    sub = parser.add_subparsers(dest="command", required=True)

    def add_common(p: argparse.ArgumentParser) -> None:
        p.add_argument("--version", required=True, help="Release version, e.g. 0.0.1")
        p.add_argument("--group", default=DEFAULT_GROUP, help=f"Maven groupId (default: {DEFAULT_GROUP})")
        p.add_argument("--staging-dir", default=str(DEFAULT_STAGING_DIR), help="Local staging directory")
        p.add_argument("--require-signing", action="store_true", help="Fail unless PGP signatures exist")

    p_stage = sub.add_parser("stage", help="Publish root modules, BOM, and Gradle plugin into staging dir")
    add_common(p_stage)
    p_stage.add_argument("--target", default=None, help="Optional single koTarget (omit for all targets)")

    p_verify = sub.add_parser("verify", help="Verify secret hygiene and Maven Central compliance")
    add_common(p_verify)

    p_bundle = sub.add_parser("bundle", help="Create Central Portal upload zip (excluding maven-metadata.xml)")
    add_common(p_bundle)
    p_bundle.add_argument("--output", default=None, help="Output zip path")

    p_upload = sub.add_parser("upload", help="Upload bundle zip to Sonatype Central Portal")
    p_upload.add_argument("--version", required=True, help="Release version, e.g. 0.0.1")
    p_upload.add_argument("--bundle", default=None, help="Bundle zip path")
    p_upload.add_argument(
        "--publishing-type",
        choices=("USER_MANAGED", "AUTOMATIC"),
        default="AUTOMATIC",
        help="Sonatype Central Portal publishing mode",
    )

    p_all = sub.add_parser("all", help="Run stage -> verify -> bundle (and optionally upload)")
    add_common(p_all)
    p_all.add_argument("--target", default=None, help="Optional single koTarget (omit for all targets)")
    p_all.add_argument("--output", default=None, help="Output zip path")
    p_all.add_argument("--upload", action="store_true", help="Upload bundle to Sonatype Central Portal")
    p_all.add_argument(
        "--publishing-type",
        choices=("USER_MANAGED", "AUTOMATIC"),
        default="AUTOMATIC",
        help="Sonatype Central Portal publishing mode",
    )

    args = parser.parse_args()
    if args.command == "stage":
        stage(args)
    elif args.command == "verify":
        verify(args)
    elif args.command == "bundle":
        bundle(args)
    elif args.command == "upload":
        upload(args)
    elif args.command == "all":
        stage(args)
        verify(args)
        zip_path = bundle(args)
        if args.upload:
            args.bundle = str(zip_path)
            upload(args)


if __name__ == "__main__":
    main()
