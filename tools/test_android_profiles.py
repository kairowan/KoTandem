"""Run the Android sample against a temporary PostgreSQL backend on dedicated Android test devices."""
import argparse
import re
import secrets
import socket
import subprocess
import time
from concurrent.futures import ThreadPoolExecutor

from test_native import ROOT, running_backend
from test_postgres import isolated_postgres


APP = "io.kotandem.app.android.test"


def failure_summary(output):
    # Keep test names, exception classes and project frames, never exception messages or argument values.
    for raw in output.splitlines():
        line = raw.strip()
        case = re.fullmatch(r"\d+\) (\w+)\(io\.kotandem\.[\w.]+\)", line)
        error = re.match(r"(?:Caused by: )?([\w.]+(?:Exception|Error|Failure))(?::|$)", line)
        if case:
            yield "Failed test: " + case[1]
        elif error:
            yield "Failure type: " + error[1]
        elif re.fullmatch(r"at io\.kotandem\.[\w.$<>]+\([\w.]+:\d+\)|Tests run: \d+,\s+Failures: \d+", line):
            yield line


def check_devices(primary, peer, adb, instrument, sql):
    password = secrets.token_hex(24)
    pipe = "cache/ko-device-pipe"

    def stage(device, name):
        instrument("ProfileDeviceTest", 1, "-e", "koDeviceStage", name, device=device)

    # The temporary password travels through stdin and an app-private FIFO on each device.
    for device, name in ((primary, "queue"), (peer, "change")):
        adb("shell", "run-as", APP, "mkfifo", "-m", "600", pipe, device=device)
        try:
            with ThreadPoolExecutor(max_workers=1) as pool:
                command = ["adb", "-s", device, "shell", "-T", "run-as", APP, "sh", "-c",
                           f"'test -p {pipe} && cat > {pipe}'"]
                writer = pool.submit(subprocess.run, command, input=password, text=True, check=True, timeout=20)
                stage(device, name)
                writer.result()
        finally:
            adb("shell", "run-as", APP, "rm", pipe, device=device)

    stage(primary, "resolve")
    stage(peer, "confirm")
    history = sql("-Atc", "SELECT username FROM kotandem.user_updates WHERE user_id="
                  "(SELECT user_id FROM kotandem.accounts WHERE login='device_user') ORDER BY revision")
    assert history.splitlines() == ["PeerOne", "PeerTwo", "Local"]
    print("Two Android devices replayed both missed versions and resolved a conflicting offline write")


def check_idle(address, adb, instrument, sql):
    def stage(name):
        instrument("ProfileRecoveryTest", 1, "-e", "koStage", name, "-e", "koRetry", "true")

    def device_idle(*args):
        return adb("shell", "dumpsys", "deviceidle", *args).strip()

    if device_idle("get", "force") != "false" or device_idle("get", "deep") != "ACTIVE":
        raise RuntimeError("Use an active dedicated test device without a forced idle state")
    stage("queue")
    updates = ("SELECT count(*) FROM kotandem.user_updates WHERE username='Restored' AND user_id="
               "(SELECT user_id FROM kotandem.accounts WHERE login='retry_user')")
    try:
        # Keep the destination port reserved until real forwarding is restored.
        with socket.socket() as offline:
            offline.bind(("127.0.0.1", 0))
            adb("reverse", address, f"tcp:{offline.getsockname()[1]}")
            stage("retry")
            device_idle("force-idle", "deep")
            assert device_idle("get", "deep") == "IDLE"
            adb("reverse", address, address)
        time.sleep(12)  # Cross the first WorkManager backoff while the backend is reachable.
        assert device_idle("get", "deep") == "IDLE"
        assert sql("-Atc", updates).strip() == "0"
        adb("shell", "am", "force-stop", APP)
    finally:
        device_idle("unforce")
    assert device_idle("get", "force") == "false"
    stage("resume")
    assert sql("-Atc", updates).strip() == "1"
    print("Doze, offline backoff and original WorkManager job recovery passed")


def verify(target, serial, idle=False, peer=None, physical=False):
    if not __debug__:
        raise RuntimeError("Enable Python assertions for integration tests")
    devices = [serial] if peer is None else [serial, peer]
    if physical:
        if peer or not re.fullmatch(r"[A-Za-z0-9_.-]+", serial) or serial.startswith("emulator-"):
            raise ValueError("Select a single dedicated USB device by serial with --physical")
    elif len(set(devices)) != len(devices) or not all(re.fullmatch(r"emulator-[0-9]+", item) for item in devices):
        raise ValueError("Select distinct emulators or explicitly opt in with --physical")

    def adb(*args, device=serial):
        return subprocess.check_output(["adb", "-s", device, *args], timeout=100, text=True)

    apk = ROOT / "samples/android-client/build/outputs/apk/androidTest/debug/android-client-debug-androidTest.apk"
    if physical:
        if adb("get-state").strip() != "device" or adb("shell", "getprop", "ro.kernel.qemu").strip() == "1":
            raise RuntimeError("Expected an authorized physical test device")
        if "package:" + APP in adb("shell", "pm", "list", "packages", APP).splitlines():
            raise RuntimeError("Use a dedicated device without an existing KoTandem test installation")
        # Do not replace or remove a pre-existing installation on hardware.
        if "Success" not in adb("install", "-t", str(apk)):
            raise RuntimeError("Unable to install Android test package")
    else:
        for device in devices:
            if "Success" not in adb("install", "-r", str(apk), device=device):
                raise RuntimeError("Unable to install Android test package")
    with isolated_postgres() as (_, info, sql, _):
        for script in sorted((ROOT / "samples/backend/sql").glob("*.sql")):
            sql("-f", script)
        with running_backend(target, None, postgres=info) as port:
            address = f"tcp:{port}"
            adb("reverse", "--no-rebind", address, address)
            try:
                def instrument(test, count, *extras, device=serial):
                    output = adb("shell", "am", "instrument", "-w", "-e", "koTestPort", str(port),
                                 "-e", "class", "io.kotandem.app.android.repository." + test, *extras,
                                 APP + "/androidx.test.runner.AndroidJUnitRunner", device=device)
                    if not re.search(rf"OK \({count} tests?\)", output):
                        print(*failure_summary(output), sep="\n", flush=True)
                        raise AssertionError(f"{test} failed")

                instrument("AndroidProfilesTest", 6)
                assert sql("-Atc", "SELECT count(*) FROM kotandem.users WHERE username='Foreground'").strip() == "1"
                for unconfirmed, login in (("false", "restart_user"), ("true", "unconfirmed_user")):
                    extras = ("-e", "koUnconfirmed", unconfirmed)
                    instrument("ProfileRecoveryTest", 1, "-e", "koStage", "queue", *extras)
                    account = f"(SELECT user_id FROM kotandem.accounts WHERE login='{login}')"
                    updates = f"SELECT count(*) FROM kotandem.user_updates WHERE user_id={account} AND username='Restored'"
                    assert sql("-Atc", updates).strip() == ("1" if unconfirmed == "true" else "0")
                    sql("-c", f"UPDATE kotandem.sessions SET access_until=now()-interval '1 minute' WHERE user_id={account}")
                    instrument("ProfileRecoveryTest", 1, "-e", "koStage", "resume", *extras)
                    assert sql("-Atc", f"SELECT count(*) FROM kotandem.used_refresh r JOIN kotandem.sessions s "
                               f"ON r.session_id=s.id WHERE s.user_id={account}").strip() == "1"
                    assert sql("-Atc", updates).strip() == "1"

                if peer:
                    adb("reverse", "--no-rebind", address, address, device=peer)
                    try:
                        check_devices(serial, peer, adb, instrument, sql)
                    finally:
                        adb("reverse", "--remove", address, device=peer)

                if idle:
                    check_idle(address, adb, instrument, sql)
            finally:
                adb("reverse", "--remove", address)
    print("Android Room, WorkManager, process restart, token rotation and single committed rename passed")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("target")
    parser.add_argument("serial")
    parser.add_argument("--peer", help="Second dedicated emulator for cross-device synchronization")
    parser.add_argument("--physical", action="store_true", help="Use a dedicated USB device without the test APK")
    parser.add_argument("--idle", action="store_true", help="Force Doze temporarily on the dedicated test device")
    verify(**vars(parser.parse_args()))
