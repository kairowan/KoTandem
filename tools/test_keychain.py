"""Verify CLI credentials against an isolated macOS keychain or Linux Secret Service and temporary PostgreSQL."""
import argparse
from contextlib import contextmanager, nullcontext
import ctypes
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import tempfile

from test_native import ROOT, binary, process_env, running_backend
from test_postgres import isolated_postgres


@contextmanager
def temporary_keychain(directory):
    security = ctypes.CDLL("/System/Library/Frameworks/Security.framework/Security")
    core = ctypes.CDLL("/System/Library/Frameworks/CoreFoundation.framework/CoreFoundation")
    ref = ctypes.c_void_p()
    path = directory / "test.keychain"
    secret = secrets.token_hex(32).encode()
    create = security.SecKeychainCreate
    create.argtypes = [ctypes.c_char_p, ctypes.c_uint32, ctypes.c_char_p, ctypes.c_bool,
                       ctypes.c_void_p, ctypes.POINTER(ctypes.c_void_p)]
    result = create(os.fsencode(path), len(secret), secret, False, None, ctypes.byref(ref))
    if result or not ref.value:
        raise RuntimeError("Isolated keychain creation failed")
    try:
        yield str(path)
    finally:
        deleted = security.SecKeychainDelete(ref)
        core.CFRelease(ref)
        assert deleted == 0


def verify(target, info, sql, directory, keychain):
    client = binary("user-client", target)
    secret = secrets.token_hex(24)
    state = directory / "profiles.json"
    env = dict(process_env(None), KOTANDEM_LOGIN="keychain_test")

    def run(command, *args, expected=0, path=state, login="keychain_test", chain=keychain, offline_bus=False):
        settings = dict(env, KOTANDEM_LOGIN=login)
        if chain is not None:
            settings["KOTANDEM_CLIENT_KEYCHAIN"] = chain
        if offline_bus:
            settings["DBUS_SESSION_BUS_ADDRESS"] = f"unix:path={directory}/missing"
        result = subprocess.run([client, "--keychain", path, str(port), command, *args],
                                input=secret + "\n" if command == "login" else "",
                                env=settings,
                                text=True, capture_output=True, timeout=18)
        assert secret not in result.stdout + result.stderr
        assert result.returncode == expected, (command, result.returncode)
        return result.stdout.strip()

    with running_backend(target, None, postgres=info, sensitive=[secret]) as port:
        subprocess.run([client, "--register", str(port)], input=secret + "\n", env=env, capture_output=True,
                       check=True, text=True, timeout=18)
        assert run("login", path="relative.json", expected=1) == "invalid_request"
        if keychain is not None:
            assert run("login", chain="relative.keychain", expected=1) == "offline_error"
        assert not state.exists()
        assert run("login") == "authenticated"
        assert run("login", expected=1) == "conflict"
        profile = json.loads(run("get"))
        assert profile["username"] == "Member"
        assert run("cached", login="other_user", expected=1) == "unauthenticated"
        assert run("cached", path=directory / "another.json", expected=1) == "unauthenticated"
    if keychain is None:
        assert run("cached", offline_bus=True, expected=1) == "offline_error"
    assert json.loads(run("cached"))["username"] == "Member"
    assert run("queue", "Offline") == "queued"
    assert json.loads(run("status"))[0]["state"] == "PENDING"
    with running_backend(target, None, postgres=info, sensitive=[secret], listen_port=port):
        assert json.loads(run("flush"))["username"] == "Offline"
        assert json.loads(run("watch", "1"))["username"] == "Offline"
        assert run("queue", "Pending") == "queued"
        queued = json.loads(run("status"))[0]
        sql("-c", "UPDATE kotandem.sessions SET access_until=now() - interval '1 minute'")
        assert run("flush", expected=1) == "unauthenticated"
        assert run("cached", expected=1) == "unauthenticated"
        assert run("login") == "authenticated"
        assert json.loads(run("status")) == [dict(queued, state="RETRY", attempts=1)]
        assert run("sync") == "synced"
        assert json.loads(run("cached"))["username"] == "Pending"
        assert json.loads(run("status")) == []
        assert run("logout") == "logged_out"
        assert run("status", expected=1) == "unauthenticated"
        assert sql("-Atc", "SELECT count(*) FROM kotandem.sessions WHERE access_until > now()").strip() == "0"
        assert run("login") == "authenticated"
    assert run("forget") == "forgotten"
    assert run("status", expected=1) == "unauthenticated"
    content = state.read_text()
    assert all(value not in content for value in (secret, "accessToken", "refreshToken", "keychain_test"))
    assert set(re.findall(r"[0-9a-f]{64}", content)) == {profile["id"]}
    print(target, "keychain login, offline reads and writes, restart, server rejection and logout passed")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("target", nargs="?", default="macosArm64", choices=["macosArm64", "linuxX64", "linuxArm64"])
    target = parser.parse_args().target
    if not __debug__:
        parser.error("Run without Python optimization so credential checks are enabled")
    if target.startswith("linux") and os.environ.get("KOTANDEM_TEST_SECRET_SERVICE") != "1":
        parser.error("Use tools/test_secret_service.sh to create a disposable Linux keyring")
    with tempfile.TemporaryDirectory() as temp, (
        temporary_keychain(Path(temp)) if target == "macosArm64" else nullcontext()
    ) as path:
        with isolated_postgres() as (_, info, sql, _):
            for migration in sorted((ROOT / "samples/backend/sql").glob("*.sql")):
                sql("-f", migration)
            verify(target, info, sql, Path(temp), path)
