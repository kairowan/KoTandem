"""Run the Android sample against a temporary PostgreSQL backend on an explicitly selected emulator."""
import re
import subprocess
import sys

from test_native import ROOT, running_backend
from test_postgres import isolated_postgres


def verify(target, serial):
    if not re.fullmatch(r"emulator-[0-9]+", serial):
        raise ValueError("Select a dedicated emulator")

    def adb(*args):
        return subprocess.check_output(["adb", "-s", serial, *args], timeout=100, text=True)

    apk = ROOT / "samples/android-client/build/outputs/apk/androidTest/debug/android-client-debug-androidTest.apk"
    assert "Success" in adb("install", "-r", str(apk))
    with isolated_postgres() as (_, info, sql, _):
        for script in sorted((ROOT / "samples/backend/sql").glob("*.sql")):
            sql("-f", script)
        with running_backend(target, None, postgres=info) as port:
            address = f"tcp:{port}"
            adb("reverse", "--no-rebind", address, address)
            try:
                output = adb("shell", "am", "instrument", "-w", "-e", "koTestPort", str(port),
                             "io.kotandem.app.android.test/androidx.test.runner.AndroidJUnitRunner")
                if "OK (2 tests)" not in output:
                    print(*[line for line in output.splitlines() if line.startswith(("at io.kotandem", "Tests run:"))])
                    raise AssertionError("Android profile tests failed")
                assert sql("-Atc", "SELECT count(*) FROM kotandem.users WHERE username='Android'").strip() == "1"
            finally:
                adb("reverse", "--remove", address)
    print("Android Room account login, cached read, persisted write, flush, subscription and logout passed")


if __name__ == "__main__":
    verify(*sys.argv[1:])
