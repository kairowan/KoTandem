"""Build a target-specific, reproducible SDK archive. Only maintainers need Cargo."""
import argparse
import os
from pathlib import Path
import subprocess
import tempfile
import zipfile

from package_release import ROOT, project_version, release_stem, sha256_file

TRIPLES = {
    "macosArm64": "aarch64-apple-darwin",
    "linuxArm64": "aarch64-unknown-linux-gnu",
    "linuxX64": "x86_64-unknown-linux-gnu",
}
SOURCE = ROOT / "kotandem-server/src"
ENGINE = SOURCE / "rustMain/engine"


def build(target, profile, postgres=False):
    triple = TRIPLES[target]
    version = os.getenv("KOTANDEM_VERSION", project_version())
    release_stem(version, target, "release")
    if postgres and profile != "performance":
        raise ValueError("PostgreSQL readiness requires performance")
    mode = {"standard": "compact", "performance": "release"}[profile]
    output = ROOT / "build/runtime"
    cargo = output / "cargo"
    command = ["cargo", "build", "--locked", "--target", triple, "--profile", mode,
               "--target-dir", str(cargo), "--no-default-features"]
    if postgres:
        command += ["--features", "postgres"]
    subprocess.run(command, cwd=ENGINE, check=True)
    feature = "postgres" if postgres else "http"
    name = f"kotandem-runtime-{version}-{target}-{profile}-{feature}.zip"
    metadata = f"format=1\nsdk={version}\ntarget={target}\nprofile={profile}\nfeature={feature}\n"
    files = {
        "runtime.properties": metadata.encode(),
        "libkotandem_transport.a": (cargo / triple / mode / "libkotandem_transport.a").read_bytes(),
        "rustTransport.def": (ENGINE / "rustTransport.def").read_bytes(),
        "transport.h": (ENGINE / "transport.h").read_bytes(),
    }
    for group in ("socketMain", "rustMain", "rustPostgresMain" if postgres else "rustHttpMain"):
        for source in (SOURCE / group / "kotlin/io/kotandem/server/transport").glob("*.kt"):
            files["kotlin/" + source.name] = source.read_bytes()
    with tempfile.TemporaryDirectory(dir=output) as tmp:
        archive = Path(tmp) / name
        with zipfile.ZipFile(archive, "w") as bundle:
            for path, data in sorted(files.items()):
                bundle.writestr(zipfile.ZipInfo(path), data, compress_type=zipfile.ZIP_DEFLATED)
        digest = sha256_file(archive)
        receipt = Path(tmp) / (name + ".sha256")
        receipt.write_text(f"{digest}  {name}\n")
        archive.replace(output / name)
        receipt.replace(output / receipt.name)
    print(f"{output / name}  {digest}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("target", choices=TRIPLES)
    parser.add_argument("profile", choices=["standard", "performance"])
    parser.add_argument("--postgres", action="store_true")
    build(**vars(parser.parse_args()))
