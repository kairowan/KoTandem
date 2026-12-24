"""Run the real Keychain test on a disposable, fully booted iPhone simulator."""
import json
import os
from pathlib import Path
import subprocess


ROOT = Path(__file__).resolve().parents[1]


def simctl(*args):
    return subprocess.check_output(["xcrun", "simctl", *args], text=True, timeout=300).strip()


def main():
    xcode = Path("/Applications/Xcode.app/Contents/Developer")
    if not os.environ.get("DEVELOPER_DIR") and xcode.is_dir():
        selected = subprocess.check_output(["xcode-select", "-p"], text=True).strip()
        if selected == "/Library/Developer/CommandLineTools":
            os.environ["DEVELOPER_DIR"] = str(xcode)
    runtimes = json.loads(simctl("list", "runtimes", "--json"))["runtimes"]
    iphones = [
        (runtime, device)
        for runtime in runtimes
        if runtime["isAvailable"] and runtime["identifier"].startswith("com.apple.CoreSimulator.SimRuntime.iOS-")
        if "arm64" in runtime.get("supportedArchitectures", ["arm64"])
        for device in runtime["supportedDeviceTypes"]
        if device["productFamily"] == "iPhone"
    ]
    if not iphones:
        raise SystemExit("Install an ARM64 iOS Simulator runtime in Xcode before running this test")
    runtime, device = max(iphones, key=lambda item: tuple(map(int, item[0]["version"].split("."))))
    print(f"Testing Keychain on {device['name']} with {runtime['name']} ({runtime['buildversion']})", flush=True)
    udid = simctl("create", "KoTandem Keychain", device["identifier"], runtime["identifier"])
    try:
        simctl("bootstatus", udid, "-b")
        subprocess.run([
            "./gradlew", "-PkoTarget=iosSimulatorArm64", f"-PkoKeychainSimulator={udid}",
            ":kotandem-offline:iosSimulatorArm64Test", "--rerun",
            "--tests", "io.kotandem.offline.store.IosKeychainCredentialStoreTest.isolatedItems",
        ], cwd=ROOT, check=True)
    finally:
        simctl("delete", udid)


if __name__ == "__main__":
    main()
