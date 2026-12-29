"""Run Native tests and RPC persistence checks against an isolated Unix-socket cluster."""
from contextlib import contextmanager
import json
import os
from pathlib import Path
import secrets
import shutil
import subprocess
import sys
import tempfile
import time

from test_auth import verify_accounts
from test_native import ROOT, binary, exercise, process_env, running_backend


def postgres_bin():
    if "KOTANDEM_PG_BIN" in os.environ:
        return Path(os.environ["KOTANDEM_PG_BIN"])
    if shutil.which("initdb"):
        return Path(shutil.which("initdb")).parent
    if shutil.which("pg_config"):
        return Path(subprocess.check_output(["pg_config", "--bindir"], text=True).strip())
    return Path("/opt/homebrew/opt/postgresql@17/bin")


def verify_migrations(target, info, sql, directory):
    from concurrent.futures import ThreadPoolExecutor

    app = binary("backend", target)
    secret = secrets.token_hex(16)
    config = directory / "migration.json"
    config.write_text(json.dumps({"kotandem": {"application": {"environment": "test"},
        "datasource": {"default": {"connection": "${TEST_CONNECTION}"}}}}))

    connection = f"{info} password={secret}"

    def run(*args, code=0):
        result = subprocess.run([app, *args, "--config", config], env=dict(process_env(None), TEST_CONNECTION=connection),
                                capture_output=True, timeout=15, text=True)
        assert secret not in result.stderr + result.stdout
        assert result.returncode == code, (result.stdout, result.stderr)
        return json.loads(result.stdout)

    assert run("--migration-status") == {"event": "migration.status", "version": 0, "applied": 0, "pending": 14}
    assert sql("-Atc", "SELECT to_regnamespace('kotandem') IS NULL").strip() == "t"
    with ThreadPoolExecutor(2) as workers:
        results = list(workers.map(run, ["--migrate", "--migrate"]))
    assert sorted(item["applied"] for item in results) == [0, 14]
    assert all(item["event"] == "migration.complete" and item["version"] == 14 for item in results)
    assert run("--migration-status")["pending"] == 0
    sql("-c", "UPDATE kotandem.users SET username = 'Preserved' WHERE id = '10001'")
    assert run("--migrate")["applied"] == 0
    assert sql("-Atc", "SELECT username FROM kotandem.user_updates").strip() == "Preserved"
    assert sql("-Atc", "SELECT count(*) FROM kotandem.kotandem_migrations").strip() == "14"
    assert sql("-Atc", "SELECT 'security_invoker=true' = ANY(reloptions) FROM pg_catalog.pg_class "
                       "WHERE oid = 'kotandem.active_sessions'::regclass AND relkind = 'v'").strip() == "t"
    assert sql("-Atc", "SELECT count(*) FROM kotandem.inbox_messages").strip() == "0"
    assert sql("-Atc", "SELECT count(*) FROM information_schema.columns WHERE table_schema = 'kotandem' "
                       "AND table_name = 'outbox_messages' AND column_name IN ('lease_id', 'version')").strip() == "2"
    verify_history_window(sql)
    sql("-c", "ALTER TABLE kotandem.users ALTER COLUMN username DROP NOT NULL")
    assert run("--migrate", code=3) == {
        "event": "schema.invalid", "field": "kotandem.users.username", "reason": "nullability"}
    token = secrets.token_hex(32)
    start = subprocess.run([app, "--config", config], env=dict(process_env(token), TEST_CONNECTION=connection), capture_output=True, text=True, timeout=12)
    assert start.returncode == 3 and '"event":"schema.invalid"' in start.stdout and "server.ready" not in start.stdout
    assert not any(value in start.stdout + start.stderr for value in (secret, token, "Preserved"))
    sql("-c", "UPDATE kotandem.kotandem_migrations SET checksum = 'changed' WHERE version = 2")
    for command in ("--migration-status", "--migrate"):
        assert run(command, code=3) == {"event": "migration.conflict", "reason": "history"}
    print("Read-only status, concurrent migration, checksum, idempotence and startup validation passed")


def verify_history_window(sql):
    # Use a single session so both the test role and the synthetic profiles disappear on rollback.
    rows = sql("-qAtc", """
        BEGIN;
        INSERT INTO kotandem.users(id, username) VALUES ('window', 'seed'), ('other', 'seed');
        UPDATE kotandem.users SET username = 'untouched' WHERE id = 'other';
        DO $$ BEGIN
            FOR i IN 1..128 LOOP
                UPDATE kotandem.users SET username = i::text, avatar = 'old' WHERE id = 'window';
            END LOOP;
        END $$;
        SAVEPOINT full_window;
        UPDATE kotandem.users SET username = 'new', avatar = NULL WHERE id = 'window';
        SELECT count(*), min(revision), max(revision) FROM kotandem.user_updates WHERE user_id = 'window';
        SELECT username, avatar IS NULL FROM kotandem.user_updates WHERE user_id = 'window' AND revision = 129;
        SELECT n_tup_upd FROM pg_stat_xact_user_tables WHERE relid = 'kotandem.user_updates'::regclass;
        ROLLBACK TO full_window;
        SELECT count(*), min(revision), max(revision) FROM kotandem.user_updates WHERE user_id = 'window';
        SELECT username, avatar FROM kotandem.user_updates WHERE user_id = 'window' AND revision = 1;

        DELETE FROM kotandem.user_updates WHERE user_id = 'window' AND revision = 1;
        UPDATE kotandem.users SET username = 'gap' WHERE id = 'window';
        CREATE ROLE history_writer;
        GRANT USAGE ON SCHEMA kotandem TO history_writer;
        GRANT SELECT, UPDATE ON kotandem.users TO history_writer;
        GRANT SELECT, INSERT, DELETE ON kotandem.user_updates TO history_writer;
        SET LOCAL ROLE history_writer;
        UPDATE kotandem.users SET username = 'legacy' WHERE id = 'window';
        RESET ROLE;
        SELECT count(*), min(revision), max(revision) FROM kotandem.user_updates WHERE user_id = 'window';
        SELECT username FROM kotandem.user_updates WHERE user_id = 'window' AND revision >= 129 ORDER BY revision;
        SELECT username FROM kotandem.user_updates WHERE user_id = 'other';

        INSERT INTO kotandem.user_updates(user_id, revision, username) VALUES ('window', 1, 'imported');
        DO $$ BEGIN
            FOR i IN 131..256 LOOP
                UPDATE kotandem.users SET username = i::text WHERE id = 'window';
            END LOOP;
        END $$;
        SELECT count(*), min(revision), max(revision) FROM kotandem.user_updates WHERE user_id = 'window';

        GRANT UPDATE ON kotandem.user_updates TO history_writer;
        ALTER TABLE kotandem.user_updates ENABLE ROW LEVEL SECURITY;
        CREATE POLICY read_history ON kotandem.user_updates FOR SELECT USING (true);
        CREATE POLICY add_history ON kotandem.user_updates FOR INSERT WITH CHECK (true);
        CREATE POLICY drop_history ON kotandem.user_updates FOR DELETE USING (true);
        CREATE POLICY deny_change ON kotandem.user_updates FOR UPDATE USING (true) WITH CHECK (false);
        SET LOCAL ROLE history_writer;
        UPDATE kotandem.users SET username = 'policy' WHERE id = 'window';
        SELECT count(*), min(revision), max(revision) FROM kotandem.user_updates WHERE user_id = 'window';
        SELECT username FROM kotandem.user_updates WHERE user_id = 'window' AND revision = 257;
        ROLLBACK;
    """).splitlines()
    assert rows == ["128|2|129", "new|t", "1", "128|1|128", "1|old", "128|3|130", "gap", "legacy",
                    "untouched", "128|129|256", "128|130|257", "policy"], rows
    print("History reuse, rollback, gaps, periodic cleanup, privileges, row policies and user isolation passed")


def verify(target, env, info, sql):
    migration = ROOT / "samples/backend/sql/001_users.sql"
    sql("-f", migration)
    unmanaged = subprocess.run([binary("backend", target), "--migrate"],
                               env=dict(process_env(None), KOTANDEM_POSTGRES=info),
                               text=True, capture_output=True, timeout=15)
    assert unmanaged.returncode == 3 and json.loads(unmanaged.stdout)["reason"] == "unmanaged"
    assert sql("-Atc", "SELECT to_regclass('kotandem.kotandem_migrations') IS NULL").strip() == "t"
    token = secrets.token_hex(32)
    client = binary("user-client", target)
    # A pre-sync installation must still serve ordinary calls before the migration.
    before = []
    with running_backend(target, token, postgres=info, events=before,
                         settings={"KOTANDEM_PG_IDLE_TIMEOUT_MS": "125"}) as port:
        def read_profile():
            result = subprocess.run([client, str(port)], env=process_env(token),
                                    capture_output=True, timeout=15, text=True, check=True)
            assert json.loads(result.stdout)["username"] == "Ada"

        read_profile()
        # This isolated database has no listener yet. The server must release its idle connections without another RPC.
        deadline = time.monotonic() + 5
        while sql("-Atc", "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() "
                           "AND backend_type = 'client backend' AND pid <> pg_backend_pid()").strip() != "0":
            assert time.monotonic() < deadline, "Idle PostgreSQL connections were not retired"
            time.sleep(0.05)
        read_profile()
    assert any(event["event"] == "sync.disabled" for event in before)
    metrics = [e["database"] for e in before if e["event"] == "rpc.completed"]
    assert metrics[-1]["pool_retired_total"] >= 1 and metrics[-1]["pool_opened_total"] >= 2
    assert metrics[-1]["sql_total"] > metrics[0]["sql_total"] > 0
    sql("-f", ROOT / "samples/backend/sql/003_user_updates.sql")
    sql("-f", ROOT / "samples/backend/sql/007_outbox.sql")
    sql("-f", ROOT / "samples/backend/sql/008_outbox_leases.sql")
    # Enabling the relay on an old schema must fail before opening the HTTP port or touching Redis.
    partial = subprocess.run(
        [binary("backend", target), "0"],
        env=dict(process_env(token), KOTANDEM_POSTGRES=info, KOTANDEM_REDIS_SOCKET="/missing",
                 KOTANDEM_REDIS_NAMESPACE="test", KOTANDEM_REDIS_PROFILE_INVALIDATION="true"),
        text=True, capture_output=True, timeout=8,
    )
    assert partial.returncode == 2 and "server.ready" not in partial.stdout
    assert '"key":"REDIS_PROFILE_INVALIDATION"' in partial.stdout
    assert all(value not in partial.stdout + partial.stderr for value in (token, info, "/missing"))
    sql("-f", ROOT / "samples/backend/sql/010_inbox.sql")
    sql("-f", ROOT / "samples/backend/sql/011_message_archive.sql")
    sql("-f", ROOT / "samples/backend/sql/012_user_update_window.sql")
    tests = ROOT / "kotandem-data-postgres/build/integration/bin" / target / "debugTest/test.kexe"
    result = subprocess.run([tests], env=dict(env, KOTANDEM_TEST_POSTGRES=info),
                            text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=35)
    assert "private_connection_value" not in result.stdout
    print(result.stdout)
    result.check_returncode()
    assert "PostgresTest" in result.stdout
    # v1.user.update is declared @Idempotent, so its generated client always supplies a key.
    sql("-f", ROOT / "samples/backend/sql/006_idempotency.sql")
    sql("-f", ROOT / "samples/backend/sql/009_idempotency_tenant.sql")
    legacy = []
    with running_backend(target, token, postgres=info, events=legacy,
                         settings={"KOTANDEM_PG_MONITORING_ENABLED": "false"}) as port:
        exercise(port, client, token)
    assert any(event["event"] == "sync.polling" for event in legacy)
    assert all("database" not in e for e in legacy)
    sql("-f", ROOT / "samples/backend/sql/004_user_notifications.sql")
    sql("-f", migration)
    sql("-c", "ALTER TABLE kotandem.users ADD CHECK (username <> 'reject_this')")
    traced = []
    with running_backend(target, token, postgres=info, events=traced,
                         settings={"KOTANDEM_PG_LOG_STATEMENTS": "true",
                                   "KOTANDEM_PG_TRACE_TRANSACTIONS": "true"}) as port:
        def call(*args):
            return subprocess.run([client, str(port), *args], env=process_env(token),
                                  capture_output=True, timeout=15, text=True)

        assert json.loads(call().stdout)["username"] == "林音"
        failed = call("reject_this")
        assert failed.returncode == 1 and failed.stdout.strip() == "invalid_request"
        assert json.loads(call().stdout)["username"] == "林音"
        name = "O'Connor; --"
        assert json.loads(call(name).stdout)["username"] == name
    statements = [e for e in traced if e["event"] in ("sql.completed", "sql.slow")]
    assert any(e["operation"] == "SELECT" and "transaction_id" not in e for e in statements)
    transactions = {e["transaction_id"]: e["transaction_status"] for e in traced if e["event"] == "transaction.completed"}
    updates = [e for e in statements if e["operation"] == "UPDATE" and e["parameter_count"] == 2]
    assert [(e["outcome"], transactions[e["transaction_id"]]) for e in updates] == [
        ("FAILURE", "ROLLED_BACK"), ("SUCCESS", "COMMITTED")]
    # Count driver calls inside each transaction. The replay lookup needs a fresh snapshot after the lock.
    for update in updates:
        operations = [e["operation"] for e in statements if e.get("transaction_id") == update["transaction_id"]]
        expected = ["WITH", "SELECT", "UPDATE"]
        if update["outcome"] == "SUCCESS":
            expected.append("INSERT")
        assert operations == expected, operations
    assert sql("-Atc", "SELECT username FROM kotandem.users WHERE id = '10001'").strip() == name


def verify_idempotency(target, info, sql, combined=False):
    import http.client
    from concurrent.futures import ThreadPoolExecutor

    token = secrets.token_hex(32)

    def revision():
        return int(sql("-Atc", "SELECT revision FROM kotandem.users WHERE id = '10001'").strip())

    def request(port, method, body, key=None):
        headers = {"Content-Type": "application/json", "Authorization": "Bearer " + token}
        if key is not None:
            headers["Idempotency-Key"] = key
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=12)
        try:
            conn.request("POST", "/rpc/" + method, json.dumps(body), headers)
            response = conn.getresponse()
            return response.status, json.loads(response.read()), response.getheader("Idempotent-Replayed")
        finally:
            conn.close()

    def update(port, username, key=None):
        return request(port, "v1.user.update", {"id": "10001", "request": {"username": username}}, key)

    def versioned(port, version, key):
        return request(port, "v1.user.update.versioned", {
            "id": "10001", "request": {"username": "Versioned"}, "expectedVersion": version,
        }, key)

    counters = {}
    first_version_key = "version-" + secrets.token_hex(8)
    keys = ["race-" + secrets.token_hex(8) for _ in range(4)]
    with running_backend(target, token, postgres=info, database_counters=counters, sensitive=(first_version_key,)) as port:
        before = revision()
        changed = versioned(port, before, first_version_key)
        assert changed == (200, {"id": "10001", "username": "Versioned"}, None), changed
        assert revision() == before + 1
    # 014 combines purge/lock and lookup in one client command. Update and save remain atomic.
    assert counters["rpc_total"] == counters["transactions_total"] == 1, counters
    assert counters["sql_total"] == (3 if combined else 4), counters

    # Count driver statements for a real write and check replay of the exact escaped payload.
    settings = {"KOTANDEM_PG_REUSE_PROFILE_TRANSACTION": "true"}
    if combined:
        with running_backend(target, token, postgres=info, settings=settings, database_counters=counters) as port:
            assert update(port, "Ordinary", secrets.token_hex(16))[0] == 200
        assert counters["sql_total"] == 3, counters
        # One connection must rebind data, invalidate plans after replay, and recover from rollback.
        prepared = dict(settings, KOTANDEM_PG_PREPARE_PROFILE_TRANSACTION="true", KOTANDEM_PG_POOL_SIZE="1")
        for combine in ("false", "true"):
            prepared["KOTANDEM_PG_COMBINE_PROFILE_RENAME"] = combine
            key = secrets.token_hex(16)
            with running_backend(target, token, postgres=info, settings=prepared, sensitive=(key,)) as port:
                before_prepared = revision()
                assert update(port, "First", secrets.token_hex(16)) == (200, {"id": "10001", "username": "First"}, None)
                expected = {"id": "10001", "username": "林晓"}
                assert update(port, "林晓", key) == (200, expected, None)
                assert update(port, "林晓", key) == (200, expected, "true")
                assert update(port, "Changed", key)[0] == 409
                failed = secrets.token_hex(16)
                assert update(port, "reject_this", failed) == (400, {"code": "invalid_request"}, None)
                assert update(port, "Recovered", failed) == (200, {"id": "10001", "username": "Recovered"}, None)
                assert revision() == before_prepared + 3
        settings["KOTANDEM_PG_COMBINE_PROFILE_RENAME"] = "true"
        settings["KOTANDEM_PG_PREPARE_PROFILE_TRANSACTION"] = "true"
    escaped = '林"音\\Ada'
    for avatar in (None, "portrait"):
        key = secrets.token_hex(16)
        if avatar:
            sql("-c", "UPDATE kotandem.users SET avatar = 'portrait' WHERE id = '10001'")
        expected = {"id": "10001", "username": escaped}
        if avatar:
            expected["avatar"] = avatar
        with running_backend(target, token, postgres=info, settings=settings, sensitive=(key,),
                             database_counters=counters) as port:
            assert update(port, escaped, key) == (200, expected, None)
        assert counters["transactions_total"] == counters["rpc_total"] == 1, counters
        assert counters["sql_total"] == (2 + int(bool(avatar)) if combined else 4), counters
        if avatar:
            sql("-c", "UPDATE kotandem.users SET avatar = NULL WHERE id = '10001'")
        prior = revision()
        with running_backend(target, token, postgres=info, sensitive=(key,)) as port:
            assert update(port, escaped, key) == (200, expected, "true")
        assert revision() == prior

    first_key = "idem-" + secrets.token_hex(8)
    concurrent_key = "concurrent-" + secrets.token_hex(8)
    waiting_key = "wait-" + secrets.token_hex(8)
    failure_key = "failure-" + secrets.token_hex(8)
    persisted_key = "persisted-" + secrets.token_hex(8)
    secrets_to_hide = (first_key, concurrent_key, waiting_key, failure_key, persisted_key,
                       "Idempotent", "Concurrent", "Persisted")
    # 009 must fall back to full reset even with reuse enabled. 014 also exercises exact writes and mismatches.
    with running_backend(target, token, postgres=info, sensitive=(*secrets_to_hide, first_version_key, *keys),
                         settings=settings) as port:
        assert versioned(port, before, first_version_key) == (200, changed[1], "true")
        current = revision()
        with ThreadPoolExecutor(max_workers=4) as workers:
            races = list(workers.map(lambda key: versioned(port, current, key), keys))
        assert races.count(changed) == 1 and races.count((409, {"code": "conflict"}, None)) == 3, races
        assert revision() == current + 1
        winner = keys[races.index(changed)]
        assert versioned(port, current, winner) == (200, changed[1], "true")
        retry = next(key for key in keys if key != winner)
        assert versioned(port, current + 1, retry) == changed
        assert revision() == current + 2

        first = update(port, "Idempotent", first_key)
        assert first[0] == 200 and first[1] == {"id": "10001", "username": "Idempotent"} and first[2] is None, first
        after_first = revision()
        replay = update(port, "Idempotent", first_key)
        assert replay == (200, first[1], "true") and revision() == after_first, replay
        if combined:
            # Simulate a pre-014 writer. Commit only after the new reader actually waits on our lock.
            method = "v1.user.update"
            scope = f"0:{len(method)}:{method}5:10001{waiting_key}"
            with ThreadPoolExecutor(1) as pool:
                writer = pool.submit(sql, "-c", f"""
                    BEGIN;
                    SET LOCAL application_name = 'legacy_writer';
                    SELECT pg_advisory_xact_lock(hashtextextended('{scope}', 0));
                    INSERT INTO kotandem.idempotency_keys
                        (tenant, procedure, principal, idempotency_key, request_body, response_body, expires_at)
                    SELECT tenant, procedure, principal, '{waiting_key}', request_body, response_body, expires_at
                    FROM kotandem.idempotency_keys WHERE idempotency_key = '{first_key}';
                    DO $$
                    DECLARE deadline timestamptz := clock_timestamp() + interval '5 seconds';
                    BEGIN
                        WHILE NOT EXISTS (
                            SELECT FROM pg_locks WHERE locktype = 'advisory' AND NOT granted
                              AND pg_backend_pid() = ANY(pg_blocking_pids(pid))
                        ) LOOP
                            IF clock_timestamp() > deadline THEN RAISE EXCEPTION 'No replay waiter'; END IF;
                            PERFORM pg_sleep(0.005);
                        END LOOP;
                    END $$;
                    COMMIT;
                """)
                while not writer.done():
                    if sql("-Atc", "SELECT 1 FROM pg_locks JOIN pg_stat_activity USING (pid) "
                           "WHERE application_name = 'legacy_writer' AND locktype = 'advisory' AND granted").strip():
                        break
                    time.sleep(0.01)
                result = update(port, "Idempotent", waiting_key)
                writer.result()
                assert result == replay and revision() == after_first, result
        # A failed call must roll back the purge. A replay still purges at most 32 expired keys.
        expired_prefix = "expired-" + secrets.token_hex(8) + "-"

        def expired_count():
            return int(sql("-Atc", "SELECT count(*) FROM kotandem.idempotency_keys "
                                   f"WHERE idempotency_key LIKE '{expired_prefix}%'"))

        sql("-c", "INSERT INTO kotandem.idempotency_keys "
                  "(tenant, procedure, principal, idempotency_key, request_body, response_body, expires_at) "
                  f"SELECT tenant, procedure, principal, '{expired_prefix}' || n, request_body, response_body, "
                  "now() - interval '1 second' FROM kotandem.idempotency_keys CROSS JOIN generate_series(1, 33) AS n "
                  f"WHERE idempotency_key = '{first_key}'")
        conflict = update(port, "Changed", first_key)
        assert conflict == (409, {"code": "conflict"}, None) and revision() == after_first, conflict
        assert expired_count() == 33
        assert update(port, "Idempotent", first_key) == replay
        assert expired_count() == 1

        fresh = update(port, "Idempotent", "fresh-" + secrets.token_hex(8))
        assert fresh[0] == 200 and fresh[2] is None and revision() == after_first + 1, fresh
        assert expired_count() == 0
        missing = update(port, "Legacy")
        assert missing == (400, {"code": "invalid_request"}, None), missing

        before_concurrent = revision()
        with ThreadPoolExecutor(max_workers=4) as workers:
            results = list(workers.map(lambda _: update(port, "Concurrent", concurrent_key), range(4)))
        assert all(result[0] == 200 and result[1] == {"id": "10001", "username": "Concurrent"} for result in results), results
        assert [result[2] for result in results].count(None) == 1, results
        assert [result[2] for result in results].count("true") == 3, results
        assert revision() == before_concurrent + 1

        unsupported = request(port, "v1.user.get", {"id": "10001"}, "unsupported-" + secrets.token_hex(8))
        assert unsupported == (400, {"code": "invalid_request"}, None), unsupported
        invalid = update(port, "Invalid", "bad key")
        assert invalid == (400, {"code": "invalid_request"}, None), invalid

        # A rejected idempotency insert must roll back both the profile and its history trigger.
        rejected = secrets.token_hex(16)
        sql("-c", f"ALTER TABLE kotandem.idempotency_keys ADD CHECK (idempotency_key <> '{rejected}')")
        prior = revision()
        assert update(port, "Rollback", rejected) == (400, {"code": "invalid_request"}, None)
        assert revision() == prior
        assert sql("-Atc", "SELECT count(*) FROM kotandem.user_updates WHERE username = 'Rollback'").strip() == "0"

        failed = update(port, "reject_this", failure_key)
        assert failed == (400, {"code": "invalid_request"}, None), failed
        recovered = update(port, "Recovered", failure_key)
        assert recovered[0] == 200 and recovered[1]["username"] == "Recovered" and recovered[2] is None, recovered

        assert update(port, "Persisted", persisted_key)[0] == 200
        sql("-c", "UPDATE kotandem.idempotency_keys SET expires_at = now() - interval '1 second' "
                  f"WHERE idempotency_key = '{first_key}'")
        expired = update(port, "Expired", first_key)
        assert expired[0] == 200 and expired[1]["username"] == "Expired" and expired[2] is None, expired
        assert update(port, "Expired", first_key) == (200, expired[1], "true")
        assert sql("-Atc", f"SELECT count(*) FROM kotandem.idempotency_keys "
                          f"WHERE idempotency_key = '{first_key}'").strip() == "1"

    with running_backend(target, token, postgres=info, sensitive=secrets_to_hide) as port:
        replayed = update(port, "Persisted", persisted_key)
        assert replayed == (200, {"id": "10001", "username": "Persisted"}, "true"), replayed
    print("Idempotency replay, conflict, concurrency, expiry, failure recovery and restart passed")


@contextmanager
def isolated_postgres(*, track_commits=False):
    pg = postgres_bin()
    if not all((pg / tool).is_file() for tool in ("initdb", "pg_ctl", "psql")):
        raise SystemExit("Set KOTANDEM_PG_BIN to a PostgreSQL bin directory with initdb, pg_ctl and psql")
    env = {k: v for k, v in os.environ.items() if not k.startswith(("PG", "KOTANDEM_POSTGRES"))}
    env["LC_ALL"] = "C"
    with tempfile.TemporaryDirectory(prefix="kotandem-", dir="/tmp") as temp:
        data = Path(temp) / "data"
        info = f"host={temp} port=5432 dbname=postgres user=kotandem_test"
        ctl = [pg / "pg_ctl", "-D", data, "-w", "-s"]
        subprocess.run([pg / "initdb", "-D", data, "-U", "kotandem_test", "-E", "UTF8",
                        "--auth-local=trust", "--auth-host=reject", "--no-sync"],
                       env=env, check=True, stdout=subprocess.DEVNULL)
        options = f"-h '' -k {temp} -p 5432"
        if track_commits:
            options += " -c track_commit_timestamp=on"
        subprocess.run([*ctl, "-l", Path(temp) / "log", "-o", options, "start"],
                       env=env, check=True)
        try:
            def sql(*args, database=info):
                return subprocess.check_output([pg / "psql", "-X", "-v", "ON_ERROR_STOP=1",
                                                "-d", database, *args], env=env, text=True)
            yield env, info, sql, Path(temp)
        finally:
            subprocess.run([*ctl, "-m", "fast", "stop"], env=env, check=True)


def main(target, sync=False, redis=False):
    with isolated_postgres() as (env, info, sql, directory):
        if redis:
            from test_redis import verify_driver, verify_shared
            verify_driver(target)
        sql("-c", "CREATE DATABASE migration_test")
        isolated = info.replace("dbname=postgres", "dbname=migration_test")
        verify_migrations(target, isolated, lambda *args: sql(*args, database=isolated), directory)
        verify(target, env, info, sql)
        if sync:
            from test_sync import verify_cluster, verify_replay, verify_revocation, verify_reconnect
            verify_replay(target, info, sql)
        sql("-f", ROOT / "samples/backend/sql/005_user_update_partitions.sql")
        sql("-f", ROOT / "samples/backend/sql/006_idempotency.sql")
        sql("-f", ROOT / "samples/backend/sql/009_idempotency_tenant.sql")
        if sync:
            verify_cluster(target, info, sql)
            verify_reconnect(target)
        verify_idempotency(target, info, sql)
        sql("-f", ROOT / "samples/backend/sql/014_idempotency_lookup.sql")
        verify_idempotency(target, info, sql, combined=True)
        verify_accounts(target, info, sql, verify_revocation if sync else None)
        if redis:
            verify_shared(target, info, sql)
    print("PostgreSQL transactions, RPC and restart persistence passed:", target)


if __name__ == "__main__":
    main(sys.argv[1], sync=sys.argv[2:] == ["--sync"], redis=sys.argv[2:] == ["--redis"])
