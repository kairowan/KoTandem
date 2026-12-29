"""Consume only the extracted GitHub SDK, without a source checkout or mavenLocal()."""
import argparse
import json
import os
from pathlib import Path
import subprocess
import tempfile

from package_release import RELEASE_DIR, sha256_file, validate_version
from test_native_runtime import exercise
from test_release import extract, host_target, verify_checksum, verify_contents


def verify(version):
    validate_version(version)
    stem = "kotandem-sdk-" + version
    archive = RELEASE_DIR / (stem + ".tar.gz")
    verify_checksum(archive)
    env = os.environ.copy()
    env.pop("KOTANDEM_HOME", None)
    with tempfile.TemporaryDirectory(prefix="kotandem release ") as tmp:
        root = Path(tmp)
        sdk = extract(archive, root, stem, ("kotandem", "bin/kotandem-cli", "gradlew"))
        files = verify_contents(sdk, version, "sdk", "release")
        assert not any("local.properties" in name or name.endswith((".key", ".pem", ".asc")) for name in files)
        assert (sdk / "kotandem-sdk.version").read_text().strip() == version
        for path in (sdk / "repository").rglob("*.module"):
            module = json.loads(path.read_text())
            assert module["component"]["version"] == version
            for variant in module["variants"]:
                if "available-at" in variant:
                    target = (path.parent / variant["available-at"]["url"]).resolve()
                    assert sdk.resolve() in target.parents and target.is_file(), target
                for item in variant.get("files", []):
                    artifact = (path.parent / item["url"]).resolve()
                    assert sdk.resolve() in artifact.parents and artifact.is_file(), artifact
                    assert artifact.stat().st_size == item["size"] and sha256_file(artifact) == item["sha256"], artifact

        cli = sdk / "kotandem"
        assert subprocess.check_output([cli, "--version"], text=True, env=env).strip() == "KoTandem CLI " + version
        bad = subprocess.run([cli, "init", "mismatch", "--sdk-version", "invalid"], cwd=root, env=env)
        assert bad.returncode and not (root / "mismatch").exists()
        subprocess.run([cli, "init", "mobile", "--preset", "fullstack"], cwd=root, env=env, check=True)
        assert (root / "mobile/ios/Mobile.xcodeproj/project.pbxproj").is_file()
        assert (root / "mobile/android/src/main/kotlin/io/kotandem/example/mobile/android/store/RoomLocalStore.kt").is_file()
        for name, preset in (("shop", "backend"), ("hello", "minimal")):
            subprocess.run([cli, "init", name, "--preset", preset], cwd=root, env=env, check=True)
            project = root / name
            settings = (project / "settings.gradle.kts").read_text()
            assert "includeBuild" not in settings and "mavenLocal()" not in settings
            assert str(sdk) not in settings and version in settings
            gradle = ["./gradlew", "--console=plain", "--configuration-cache"]
            if preset == "backend":
                subprocess.run([cli, "doctor"], cwd=project, env=env, check=True)
                subprocess.run(gradle + ["-PkoTarget=jvm", ":server:jvmTest", ":client:jvmTest"],
                               cwd=project, env=env, check=True)
            else:
                target = host_target()
                assert target
                task = ":server:linkDebugExecutable" + target[0].upper() + target[1:]
                subprocess.run(gradle + ["-PkoTarget=" + target, task], cwd=project, env=env, check=True)
                exercise(project / "server/build/bin" / target / "debugExecutable/server.kexe")
    print("Extracted SDK, Gradle plugin, generated JVM project and Native RPC passed")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--version", required=True)
    verify(parser.parse_args().version)
