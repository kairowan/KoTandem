"""Measure a release executable without changing the original or its debug symbols."""
import argparse
import gzip
import json
from pathlib import Path
import platform
import shutil
import struct
import subprocess
import tempfile

from package_release import sha256_file

LIMITS = {"minimal": 6_000_000, "standard": 8_000_000, "performance": 12_000_000}


def target_of(path):
    with path.open("rb") as stream:
        header = stream.read(20)
    if len(header) == 20 and header[:6] == b"\x7fELF\x02\x01":
        machine = struct.unpack_from("<H", header, 18)[0]
        if machine in (62, 183):
            return "linuxX64" if machine == 62 else "linuxArm64"
    if header[:8] == b"\xcf\xfa\xed\xfe\x0c\x00\x00\x01":
        return "macosArm64"
    raise ValueError("Expected a Linux x64/ARM64 or macOS ARM64 executable")


def compact(source, destination, target):
    shutil.copyfile(source, destination)
    destination.chmod(0o755)
    if target == "macosArm64":
        subprocess.run(["strip", "-x", destination], check=True)
        subprocess.run(["codesign", "--force", "--sign", "-", destination], check=True)
        subprocess.run(["codesign", "--verify", destination], check=True)
    else:
        arch = "aarch64" if target == "linuxArm64" else "x86_64"
        tool = shutil.which("llvm-strip") or shutil.which(f"{arch}-linux-gnu-strip")
        if not tool and platform.system() == "Linux" and platform.machine() == arch:
            tool = shutil.which("strip")
        if not tool:
            raise RuntimeError("Put llvm-strip or a matching GNU strip on PATH")
        subprocess.run([tool, "--strip-unneeded", destination], check=True)
    if target_of(destination) != target:
        raise ValueError("Unexpected target after stripping")


def failures(profile, size, compressed):
    failed = []
    if size > LIMITS[profile]:
        failed.append("stripped_bytes")
    if profile == "standard" and compressed > 3_000_000:
        failed.append("gzip_bytes")
    return failed


def measure(source, profile, output=None):
    target = target_of(source)
    with tempfile.TemporaryDirectory() as tmp:
        binary = Path(tmp) / source.name
        compact(source, binary, target)
        size = binary.stat().st_size
        compressed = len(gzip.compress(binary.read_bytes(), compresslevel=6, mtime=0))
        failed = failures(profile, size, compressed)
        if output and not failed:
            with output.open("xb") as dest, binary.open("rb") as src:
                shutil.copyfileobj(src, dest)
            output.chmod(0o755)
        return dict(target=target, profile=profile, original_bytes=source.stat().st_size,
                    stripped_bytes=size, gzip_bytes=compressed, original_sha256=sha256_file(source),
                    stripped_sha256=sha256_file(binary), failures=failed)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("profile", choices=LIMITS)
    parser.add_argument("executable", type=Path)
    parser.add_argument("--output", type=Path, help="Save a passing copy to a new path (macOS uses ad hoc signing)")
    args = parser.parse_args()
    report = measure(args.executable, args.profile, args.output)
    print(json.dumps(report))
    raise SystemExit(int(bool(report["failures"])))
