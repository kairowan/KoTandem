"""Run the Native backend against isolated SQLite or Oracle MySQL. Never use an existing database."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import http.client
import json
from pathlib import Path
import secrets
import socket
import sqlite3
import subprocess
import tempfile
import time

from test_auth import verify_accounts
from test_native import binary, exercise, process_env, running_backend


@contextmanager
def isolated_mysql(root, home):
    executable = next(home / d / "mysqld" for d in ("bin", "sbin") if (home / d / "mysqld").exists())
    client = home / "bin/mysql"
    library = next(path for directory in ("lib", "lib64", "lib/x86_64-linux-gnu", "lib/aarch64-linux-gnu") for name in ("libmysqlclient.dylib", "libmysqlclient.so")
                   if (path := home / directory / name).is_file())
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    password = secrets.token_hex(24)
    init = root / "init.sql"
    init.write_text(f"ALTER USER 'root'@'localhost' IDENTIFIED BY '{password}';\n"
                    "CREATE DATABASE sample_db CHARACTER SET utf8mb4;\n"
                    f"CREATE USER 'sample'@'127.0.0.1' IDENTIFIED BY '{password}';\n"
                    "GRANT ALL ON sample_db.* TO 'sample'@'127.0.0.1';\n")
    options = root / "client.cnf"
    options.write_text(f"[client]\nuser=sample\npassword={password}\nhost=127.0.0.1\nport={port}\n")
    base = [executable, "--no-defaults", f"--basedir={home}", f"--datadir={root / 'data'}",
            f"--log-error={root / 'mysql.log'}", f"--secure-file-priv={root}"]
    subprocess.run([*base, "--initialize-insecure"], check=True, timeout=90)
    process = subprocess.Popen([*base, "--bind-address=127.0.0.1", f"--port={port}", "--mysqlx=OFF",
                                f"--socket={root / 'db.sock'}", f"--pid-file={root / 'mysql.pid'}",
                                "--skip-log-bin", "--skip-name-resolve", f"--init-file={init}"])

    def sql(statement):
        result = subprocess.run([client, f"--defaults-file={options}", "--protocol=TCP", "--batch",
                                 "--skip-column-names", "--default-character-set=utf8mb4", "sample_db"],
                                input=statement, text=True, capture_output=True, timeout=10, check=True)
        return result.stdout

    try:
        deadline = time.monotonic() + 30
        while process.poll() is None and time.monotonic() < deadline:
            try:
                if sql("SELECT 1").strip() == "1":
                    break
            except subprocess.CalledProcessError:
                time.sleep(0.2)
        else:
            raise RuntimeError("Temporary MySQL did not start")
        yield dict(driver="mysql", host="127.0.0.1", port=port, database="sample_db", username="sample",
                   password="${SAMPLE_PASSWORD}"), dict(KOTANDEM_MYSQL=str(library), SAMPLE_PASSWORD=password), sql
    finally:
        if process.poll() is None:
            process.terminate()
            process.wait(timeout=30)


@contextmanager
def isolated_sqlite(root):
    path = root / "sample.db"

    def sql(statement):
        with sqlite3.connect(path) as db:
            return "\n".join("|".join(map(str, row)) for row in db.execute(statement))

    yield dict(driver="sqlite", database=str(path)), {}, sql


def verify(target, root, datasource, settings, sql):
    config = root / "backend.json"
    config.write_text(json.dumps({"kotandem": {"datasource": {"default": datasource}}}))
    settings["KOTANDEM_CONFIG"] = str(config)
    token = secrets.token_hex(32)
    env = dict(process_env(token), **settings)

    def command(arg, expected=0):
        result = subprocess.run([binary("backend", target), arg], env=env, capture_output=True, text=True, timeout=30)
        output = result.stdout + result.stderr
        assert all(value not in output for value in (token, str(root), settings.get("SAMPLE_PASSWORD", "private-marker")))
        assert result.returncode == expected, (arg, result.returncode, result.stdout)
        return json.loads(result.stdout)

    assert command("--check-config")["driver"] == datasource["driver"]
    assert not (root / "sample.db").exists()
    assert command("--migration-status")["pending"] == 1
    with ThreadPoolExecutor(max_workers=2) as pool:
        assert sorted(result["applied"] for result in pool.map(command, ["--migrate"] * 2)) == [0, 1]
    assert command("--migration-status")["pending"] == 0
    assert command("--migrate")["applied"] == 0

    def update(port, name, tenant="a", version=None):
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=8)
        try:
            body = {"id": "10001", "request": {"username": name}}
            route = "/rpc/v1.user.update"
            if version is not None:
                body["expectedVersion"] = version
                route += ".versioned"
            conn.request("POST", route, json.dumps(body), {
                "Content-Type": "application/json", "Authorization": "Bearer " + token,
                "Idempotency-Key": "restart", "X-Tenant-Id": tenant,
            })
            result = conn.getresponse()
            result.read()
            return result.status, result.getheader("Idempotent-Replayed")
        finally:
            conn.close()

    with running_backend(target, token, settings=settings) as port:
        exercise(port, binary("user-client", target), token)
        initial_keys = int(sql("SELECT count(*) FROM idempotency_keys"))
        with ThreadPoolExecutor(max_workers=2) as pool:
            results = list(pool.map(lambda _: update(port, "Ada"), range(2)))
            assert results.count((200, None)) == results.count((200, "true")) == 1, results
    with running_backend(target, token, settings=settings) as port:
        assert update(port, "Ada") == (200, "true")
        assert update(port, "Changed") == (409, None)
        assert update(port, "Changed", "b") == (200, None)
    assert sql("SELECT revision FROM users WHERE id = '10001'").strip() == "4"
    assert sql("SELECT count(*) FROM user_updates").strip() == "4"
    # Force a history collision after UPDATE. No profile or replay may survive rollback.
    sql("INSERT INTO user_updates(user_id, revision, username) VALUES ('10001', 5, 'reserved')")
    with running_backend(target, token, settings=settings) as port:
        assert update(port, "Rollback", "c") == (409, None)
        assert sql("SELECT revision FROM users WHERE id = '10001'").strip() == "4"
        current_keys = int(sql("SELECT count(*) FROM idempotency_keys"))
        assert current_keys == initial_keys + 2, (initial_keys, current_keys)
        sql("DELETE FROM user_updates WHERE revision = 5")
        assert update(port, "Retry", "c") == (200, None)
        sql("UPDATE idempotency_keys SET expires_at = 0")
        assert update(port, "Expired", "c") == (200, None)
        with ThreadPoolExecutor(max_workers=2) as pool:
            results = list(pool.map(lambda n: update(port, n, n, 6), ("first", "second")))
        assert sorted(status for status, _ in results) == [200, 409], results
        assert sql("SELECT revision FROM users WHERE id = '10001'").strip() == "7"
    def resize(capacity):
        changed = dict(datasource, pool=dict(reloadIntervalMillis=50, maximumSize=capacity))
        staged = root / "next.json"
        staged.write_text(json.dumps({"kotandem": {"datasource": {"default": changed}}}))
        staged.replace(config)

    resize(1)
    try:
        with running_backend(target, token, settings=settings, expected_log="database.pool.reloaded") as port:
            resize(0)
            time.sleep(0.2)
            assert update(port, "still-active", "pool-old") == (200, None)
            resize(3)
            time.sleep(0.6)
            assert update(port, "resized", "pool-new") == (200, None)
    finally:
        config.write_text(json.dumps({"kotandem": {"datasource": {"default": datasource}}}))
    verify_accounts(target, None, sql, settings=settings)
    assert sql("SELECT count(*) FROM used_refresh r LEFT JOIN sessions s ON s.id=r.session_id WHERE s.id IS NULL").strip() == "0"
    sql("UPDATE kotandem_migrations SET checksum = 'changed' WHERE version = 1")
    for arg in ("--migration-status", "--migrate"):
        assert command(arg, expected=3) == {"event": "migration.conflict", "reason": "history"}
    print("Migration, polling, restart, tenant idempotency and accounts passed:", datasource["driver"])


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("target", choices=["linuxX64", "linuxArm64", "macosArm64"])
    parser.add_argument("--mysql-home", type=Path)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="ko-db-", dir="/tmp") as tmp:
        root = Path(tmp)
        database = isolated_mysql(root, args.mysql_home.resolve()) if args.mysql_home else isolated_sqlite(root)
        with database as values:
            verify(args.target, root, *values)
