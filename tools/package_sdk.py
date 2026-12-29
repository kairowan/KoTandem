"""Package the installed CLI and precompiled Gradle modules as one GitHub Release asset."""
import argparse
from pathlib import Path
import shutil
import subprocess
import tempfile

from package_release import FORMAT, RELEASE_DIR, ROOT, _revision, _toolchain, validate_version, write_bundle

CLI = ROOT / "kotandem-cli/build/install/release-cli"
INPUTS = ("LICENSE", "gradlew", "gradlew.bat", "gradle/libs.versions.toml", "gradle/wrapper/gradle-wrapper.jar",
          "gradle/wrapper/gradle-wrapper.properties", "tools/standards.gradle.kts")


def copy(source, destination):
    if source.is_symlink() or not source.is_file() or not source.stat().st_size:
        raise ValueError(f"Invalid SDK input: {source.name}")
    destination.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(source, destination)


def package_sdk(version, repository):
    validate_version(version)
    if version.endswith("-SNAPSHOT"):
        raise ValueError("Use a fixed version for a GitHub Release")
    actual = subprocess.check_output([CLI / "bin/kotandem-cli", "--version"], text=True).strip()
    if actual != "KoTandem CLI " + version:
        raise ValueError("CLI version differs from the requested SDK version")
    RELEASE_DIR.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=RELEASE_DIR) as temp:
        sdk = Path(temp) / "sdk"
        for name in INPUTS:
            copy(ROOT / name, sdk / name)
        copy(ROOT / "docs/release/README.md", sdk / "README.md")
        copy(CLI / "bin/kotandem-cli", sdk / "bin/kotandem-cli")
        for jar in (CLI / "lib").glob("*.jar"):
            copy(jar, sdk / "lib" / jar.name)
        (sdk / "kotandem").write_text(
            '#!/bin/sh\nset -eu\nexport KOTANDEM_HOME="$(CDPATH= cd -- "$(dirname "$0")" && pwd)"\n'
            'exec "$KOTANDEM_HOME/bin/kotandem-cli" "$@"\n', encoding="utf-8")
        (sdk / "kotandem-sdk.version").write_text(version + "\n", encoding="utf-8")

        # Gradle resolves exact versions from the embedded repository. The archive manifest covers every file.
        group = Path("io/kotandem")
        modules = set()
        for source in sorted((repository / group).glob(f"*/{version}/*")):
            if source.suffix not in {".jar", ".klib", ".module", ".pom", ".json"}:
                continue
            name = source.parent.parent.name
            if not source.name.startswith(f"{name}-{version}"):
                raise ValueError(f"Unexpected SDK file: {source.name}")
            copy(source, sdk / "repository" / group / name / version / source.name)
            if source.suffix == ".pom":
                modules.add(name)
        required = {"io.kotandem.gradle.plugin", "kotandem-gradle-plugin", "kotandem-bom", "kotandem-codegen-jvm",
                    "kotandem-client-js", "kotandem-client-iosarm64", "kotandem-client-iossimulatorarm64"}
        required.update("kotandem-server-" + target for target in ("linuxarm64", "linuxx64", "macosarm64", "jvm"))
        if required - modules:
            raise ValueError(f"Missing SDK modules: {sorted(required - modules)}")
        return write_bundle(sdk, "kotandem-sdk-" + version, version, {
            "format": FORMAT, "name": "KoTandem", "target": "sdk", "variant": "release",
            "sourceRevision": _revision(), "toolchain": _toolchain(),
        })


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--version", required=True)
    parser.add_argument("--repository", type=Path, required=True)
    args = parser.parse_args()
    package_sdk(args.version, args.repository)
