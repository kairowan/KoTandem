"""Account-mode checks against disposable backend databases."""
from concurrent.futures import ThreadPoolExecutor
import hashlib
import http.client
import json
import secrets
import select
import subprocess
import time

from test_native import ROOT, binary, process_env, running_backend


def verify_accounts(target, info, sql, check_revocation=None, settings=None):
    if info is not None:
        sql("-f", ROOT / "samples/backend/sql/002_auth.sql")
    password = "琴" + secrets.token_hex(20)
    private = [password]

    def rpc(method, body, access=None, expected=200):
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=12)
        headers = {"Content-Type": "application/json"}
        if access:
            headers["Authorization"] = "Bearer " + access
        try:
            conn.request("POST", "/rpc/v1." + method, json.dumps(body).encode(), headers)
            response = conn.getresponse()
            payload = json.loads(response.read())
            assert response.getheader("Cache-Control") == "no-store"
            if isinstance(payload, dict) and "accessToken" in payload:
                private.extend([payload["accessToken"], payload["refreshToken"]])
            if expected is None:
                return response.status, payload
            assert response.status == expected, (method, response.status, expected)
            if expected != 200:
                assert payload == {"code": {400: "invalid_request", 401: "unauthenticated",
                                            403: "forbidden", 429: "rate_limited"}[expected]}
            return payload
        finally:
            conn.close()

    def credentials(name, secret=password):
        return {"credentials": {"login": name, "password": secret}}

    def refresh(tokens, expected=200):
        return rpc("auth.refresh", {"grant": {"refreshToken": tokens["refreshToken"]}}, expected=expected)

    def read(tokens, expected=200):
        return rpc("user.get", {"id": tokens["userId"]}, tokens["accessToken"], expected)

    def query(statement):
        if info is None:
            # The two polling backends use the current database and epoch milliseconds.
            statement = statement.replace("kotandem.", "").replace("now() - interval '1 second'", "0")
            return sql(statement).strip()
        return sql("-Atc", statement).strip()

    with running_backend(target, None, postgres=info, sensitive=private, settings=settings) as port:
        rpc("auth.register", credentials("alice", "short"), expected=400)
        injected = credentials("alice")
        injected["credentials"]["role"] = "admin"
        rpc("auth.register", injected, expected=400)
        for name in ("alice", "bob"):
            assert rpc("auth.register", credentials(name)) is True
        assert rpc("auth.register", credentials("alice", password + "x")) is True
        assert query("SELECT count(*) FROM kotandem.accounts") == "2"
        assert query("SELECT count(*) FROM kotandem.users") == "3"
        rpc("auth.login", credentials("alice", password + "x"), expected=401)
        rpc("auth.login", credentials("missing"), expected=401)
        alice = rpc("auth.login", credentials("alice"))
        bob = rpc("auth.login", credentials("bob"))
        assert read(alice)["id"] == alice["userId"]
        rpc("user.get", {"id": bob["userId"]}, alice["accessToken"], 403)
        rpc("user.get", {"id": alice["userId"]}, alice["refreshToken"], 401)
        rpc("auth.logout", {}, expected=401)
        rpc("auth.revoke", {"userId": bob["userId"]}, alice["accessToken"], 403)
        hashes = query("SELECT password_hash FROM kotandem.accounts").splitlines()
        assert len(set(hashes)) == 2
        for record in hashes:
            version, salt, derived = record.split(":")
            assert version == "scrypt-32768-8-3"
            assert len(bytes.fromhex(salt)) == 16 and len(bytes.fromhex(derived)) == 32
            if hasattr(hashlib, "scrypt"):
                assert hashlib.scrypt(password.encode(), salt=bytes.fromhex(salt), n=32768, r=8, p=3,
                                      maxmem=67108864, dklen=32).hex() == derived
        stored = query("SELECT access_hash,refresh_hash FROM kotandem.sessions")
        for token in private[1:]:
            assert token not in stored and hashlib.sha256(token.encode()).hexdigest() in stored

    if info is not None:
        def check_lookup(transactions, connection=info, **overrides):
            nonlocal port
            counters = {}
            with running_backend(target, None, postgres=connection, sensitive=private, database_counters=counters,
                                 settings=dict(settings or {}, **overrides)) as port:
                assert read(alice)["username"] == "Member"
                assert read(bob)["id"] == bob["userId"]
            assert counters["rpc_total"] == 2 and counters["sql_total"] == 4, counters
            assert counters["transactions_total"] == transactions, counters

        check_lookup(2)
        sql("-f", ROOT / "samples/backend/sql/013_active_sessions.sql")
        check_lookup(0)
        check_lookup(2, KOTANDEM_PG_TRANSACTION_TIMEOUT_MS="5000")
        check_lookup(2, KOTANDEM_POOL_RELOAD_INTERVAL_MS="60000")
        # An application role can still use the original join before the view grant is deployed.
        query("CREATE ROLE session_reader LOGIN")
        query("GRANT USAGE ON SCHEMA kotandem TO session_reader")
        query("GRANT SELECT ON ALL TABLES IN SCHEMA kotandem TO session_reader")
        query("REVOKE SELECT ON kotandem.active_sessions FROM session_reader")
        reader = info + " user=session_reader"
        check_lookup(2, reader)
        query("GRANT SELECT ON kotandem.active_sessions TO session_reader")
        check_lookup(0, reader)
        query("ALTER VIEW kotandem.active_sessions SET (security_invoker = false)")
        try:
            check_lookup(2, reader)
        finally:
            query("ALTER VIEW kotandem.active_sessions SET (security_invoker = true)")
        query("ALTER TABLE kotandem.sessions ENABLE ROW LEVEL SECURITY")
        try:
            check_lookup(2)
        finally:
            query("ALTER TABLE kotandem.sessions DISABLE ROW LEVEL SECURITY")

    with running_backend(target, None, postgres=info, sensitive=private, settings=settings) as port:
        assert read(alice)["username"] == "Member"
        rotated = refresh(alice)
        read(alice, 401)
        read(rotated)
        refresh(alice, 401)
        read(rotated, 401)
        refresh(rotated, 401)
        read(bob)
        device = rpc("auth.login", credentials("bob"))
        if check_revocation:
            check_revocation(port, device, alice["userId"], rpc)
        else:
            assert rpc("auth.logout", {}, device["accessToken"]) is True
        read(device, 401)
        refresh(device, 401)
        read(bob)
        # Changes to granted roles take effect without another login.
        query("UPDATE kotandem.accounts SET role = 'admin' WHERE login = 'bob'")
        query("UPDATE kotandem.sessions SET access_until = now() - interval '1 second'")
        read(bob, 401)
        bob = refresh(bob)
        target_user = rpc("auth.login", credentials("alice"))
        rpc("auth.login", credentials("alice"))
        assert rpc("auth.revoke", {"userId": target_user["userId"]}, bob["accessToken"]) == 2
        read(target_user, 401)
        query("UPDATE kotandem.accounts SET role = 'user' WHERE login = 'bob'")
        rpc("auth.revoke", {"userId": target_user["userId"]}, bob["accessToken"], 403)
        race = rpc("auth.login", credentials("alice"))
        with ThreadPoolExecutor(max_workers=2) as pool:
            results = list(pool.map(lambda _: refresh(race, None), range(2)))
        assert sorted(status for status, _ in results) == [200, 401]
        read(next(pair for status, pair in results if status == 200), 401)
        query("UPDATE kotandem.sessions SET refresh_until = now() - interval '1 second'")
        read(bob, 401)
        refresh(bob, 401)
        read(bob, 401)
        for args, expected in [
            (["--register", str(port)], "accepted"),
            ([str(port), "林音"], "林音"),
            (["--watch", str(port), "1"], "林音"),
        ]:
            cli = subprocess.run([binary("user-client", target), *args], input=password + "\n",
                                 env=dict(process_env(None), KOTANDEM_LOGIN="charlie"),
                                 capture_output=True, text=True, timeout=15)
            assert cli.returncode == 0 and expected in cli.stdout
            assert password not in cli.stdout and "Token" not in cli.stdout
        if check_revocation:
            watcher = subprocess.Popen([binary("user-client", target), "--watch", str(port), "2"],
                                       env=dict(process_env(None), KOTANDEM_LOGIN="charlie"),
                                       stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
            try:
                watcher.stdin.write(password + "\n")
                watcher.stdin.flush()
                assert select.select([watcher.stdout], [], [], 12)[0]
                assert json.loads(watcher.stdout.readline())["username"] == "林音"
                query("""UPDATE kotandem.sessions SET access_until = now() - interval '1 second'
                         WHERE user_id = (SELECT user_id FROM kotandem.accounts WHERE login = 'charlie')""")
                deadline = time.monotonic() + 10
                while query("""SELECT count(*) FROM kotandem.used_refresh r
                               JOIN kotandem.sessions s ON s.id = r.session_id
                               JOIN kotandem.accounts a ON a.user_id = s.user_id WHERE login = 'charlie'""") != "1":
                    assert watcher.poll() is None and time.monotonic() < deadline, "No refresh during subscription"
                    time.sleep(0.1)
                query("""UPDATE kotandem.users SET username = 'renewed'
                         WHERE id = (SELECT user_id FROM kotandem.accounts WHERE login = 'charlie')""")
                output, errors = watcher.communicate(timeout=12)
                assert watcher.returncode == 0 and json.loads(output)["username"] == "renewed"
                assert password not in output + errors and "Token" not in output + errors
            finally:
                if watcher.poll() is None:
                    watcher.kill()
                    watcher.wait()
            query("""UPDATE kotandem.users SET username = '林音'
                     WHERE id = (SELECT user_id FROM kotandem.accounts WHERE login = 'charlie')""")
            print("Native subscription token rotation and cursor recovery passed")
        assert query("""SELECT count(*) FROM kotandem.sessions JOIN kotandem.accounts USING (user_id)
                        WHERE login = 'charlie'""") == "0"
        # Independent UTF-8 vector from Python hashlib.scrypt, also checked on builds without that API.
        vector = ("scrypt-32768-8-3:000102030405060708090a0b0c0d0e0f:"
                  "9beecb0a2b63f0cf56118a78a394b4fb74acd65f3277830c4f18c1dc6b107cd6")
        query(f"UPDATE kotandem.accounts SET password_hash = '{vector}' WHERE login = 'charlie'")
        cli_session = rpc("auth.login", credentials("charlie", "Sample-KoTandem-密码!"))
        assert read(cli_session)["username"] == "林音"
        for _ in range(8):
            rpc("auth.login", credentials("absent"), expected=401)
        rpc("auth.login", credentials("absent"), expected=429)
    print("Account registration, Native login, session rotation, replay protection and roles passed:", target)
