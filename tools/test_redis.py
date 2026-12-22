"""Exercise Native Redis commands on disposable Unix and authenticated loopback connections."""
from contextlib import contextmanager
import http.client
import json
import secrets
import socket
from pathlib import Path
import subprocess
import tempfile
import time

from test_native import ROOT, process_env, running_backend


@contextmanager
def isolated_redis():
    with tempfile.TemporaryDirectory(dir="/tmp", prefix="kotandem-redis-") as temp:
        path = str(Path(temp) / "redis.sock")
        env = process_env(None)
        env.pop("REDISCLI_AUTH", None)
        server = subprocess.Popen(["redis-server", "--port", "0", "--unixsocket", path,
                                   "--unixsocketperm", "700", "--dir", temp, "--save", "",
                                   "--appendonly", "no"], env=env, stdout=subprocess.DEVNULL)
        try:
            deadline = time.monotonic() + 8
            while not Path(path).is_socket():
                if server.poll() is not None or time.monotonic() > deadline:
                    raise RuntimeError("Private Redis instance failed to start")
                time.sleep(0.05)

            def command(*args):
                return subprocess.check_output(["redis-cli", "-s", path, "--raw", *args],
                                               timeout=4, env=env, text=True).rstrip("\n")
            assert command("PING") == "PONG"
            yield path, command, server
        finally:
            if server.poll() is None:
                server.terminate()
                server.wait(timeout=5)


def verify_driver(target):
    tests = ROOT / "kotandem-cache-redis/build/integration/bin" / target / "debugTest/test.kexe"
    with isolated_redis() as (path, _, _):
        subprocess.run([tests], env=dict(process_env(None), KOTANDEM_TEST_REDIS=path),
                       timeout=25, check=True)


def verify_configured_tcp(target, info):
    """Use the real application file and no legacy DSN or socket overrides."""
    pg = dict(item.split("=", 1) for item in info.split())
    token = secrets.token_hex(32)
    secret = secrets.token_hex(32)
    with isolated_redis() as (path, command, _):
        with socket.socket() as reservation:
            reservation.bind(("127.0.0.1", 0))
            port = reservation.getsockname()[1]
        assert command("CONFIG", "SET", "bind", "127.0.0.1") == "OK"
        env = dict(process_env(None), REDISCLI_AUTH=secret)
        response = subprocess.check_output(["redis-cli", "-s", path, "-x", "CONFIG", "SET", "requirepass"],
                                           text=True, input=secret, timeout=4)
        assert response.strip() == "OK"

        def authenticated(*args):
            return subprocess.check_output(["redis-cli", "-s", path, "--raw", *args],
                                           timeout=4, env=env, text=True).strip()

        assert authenticated("CONFIG", "SET", "port", str(port)) == "OK"
        config = Path(path).parent / "file.yaml"
        config.write_text(f"""kotandem:
  server:
    host: 127.0.0.1
    port: 0
  datasource:
    default:
      driver: postgresql
      host: {pg["host"]}
      port: {pg["port"]}
      database: {pg["dbname"]}
      username: {pg["user"]}
  redis:
    enabled: true
    transport: tcp
    host: 127.0.0.1
    port: {port}
    namespace: configured
    database: 2
    password: ${{REDIS_SECRET}}
""")
        settings = {"KOTANDEM_CONFIG": str(config), "REDIS_SECRET": secret}
        with running_backend(target, token, settings=settings, sensitive=[secret, pg["host"]]) as http_port:
            conn = http.client.HTTPConnection("127.0.0.1", http_port, timeout=8)
            try:
                def connections():
                    return int(next(line.split(":")[1] for line in authenticated("INFO", "stats").splitlines()
                                    if line.startswith("total_connections_received:")))

                def read_profile():
                    conn.request("POST", "/rpc/v1.user.get", b'{"id":"10001"}',
                                 {"Content-Type": "application/json", "Authorization": "Bearer " + token})
                    result = conn.getresponse()
                    assert result.status == 200 and json.loads(result.read())["id"] == "10001"

                before = connections()
                for _ in range(12):
                    read_profile()
                # One application connection and one redis-cli for the second INFO.
                assert connections() - before == 2

                def pooled_client():
                    clients = [line for line in authenticated("CLIENT", "LIST").splitlines() if " db=2 " in line]
                    assert len(clients) == 1
                    return clients[0].split()[0].split("=")[1]

                # Disconnect only this test's authenticated socket. A later request must open a fresh one.
                victim = pooled_client()
                assert authenticated("CLIENT", "KILL", "ID", victim) == "1"
                read_profile()
                read_profile()
                assert pooled_client() != victim
            finally:
                conn.close()
            assert authenticated("-n", "2", "KEYS", "kotandem:configured:v1:cache:*")
            assert not authenticated("-n", "0", "KEYS", "kotandem:configured:v1:cache:*")
    print("File-configured PostgreSQL, authenticated TCP Redis and SELECT passed")


def verify_shared(target, info, sql):
    verify_configured_tcp(target, info)
    password = secrets.token_hex(24)
    creds = {"credentials": {"login": "shared_redis", "password": password}}
    hidden = [password, "shared_redis", "private-profile"]
    logs = [[], []]

    def rpc(port, method, body, access=None, expected=200, idempotency_key=None):
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=10)
        headers = {"Content-Type": "application/json"}
        if access:
            headers["Authorization"] = "Bearer " + access
        if idempotency_key is not None:
            headers["Idempotency-Key"] = idempotency_key
        try:
            conn.request("POST", "/rpc/v1." + method, json.dumps(body).encode(), headers)
            response = conn.getresponse()
            assert response.status == expected, (method, response.status, expected)
            result = json.loads(response.read())
            if expected != 200:
                assert result == {"code": {401: "unauthenticated", 403: "forbidden", 429: "rate_limited",
                                           503: "service_unavailable"}[expected]}
            return result
        finally:
            conn.close()

    with isolated_redis() as (path, command, server):
        hidden.append(path)
        options = dict(postgres=info, redis=(path, "shared"), sensitive=hidden)
        with running_backend(target, None, events=logs[0], **options) as left, \
                running_backend(target, None, events=logs[1], **options) as right:
            rpc(left, "auth.register", creds)
            session = rpc(right, "auth.login", creds)
            access = session["accessToken"]
            hidden.extend([access, session["refreshToken"]])
            user = {"id": session["userId"]}
            assert rpc(left, "user.get", user, access)["username"] == "Member"
            assert rpc(right, "user.get", user, access)["username"] == "Member"
            rpc(right, "user.get", {"id": "10001"}, access, 403)
            key = command("KEYS", "kotandem:shared:v1:cache:*")
            assert 0 < int(command("TTL", key)) <= 30
            assert json.loads(command("GET", key)) == dict(user, username="Member")
            # An invalid or misdirected cache value must never reach this user.
            command("SET", key, '{"id":"10001","username":"wrong"}', "EX", "30")
            assert rpc(left, "user.get", user, access)["username"] == "Member"
            command("SET", key, "invalid-json", "EX", "30")
            assert rpc(right, "user.get", user, access)["username"] == "Member"
            rpc(left, "user.update", dict(user, request={"username": "private-profile"}), access,
                idempotency_key=secrets.token_hex(16))
            assert rpc(right, "user.get", user, access)["username"] == "private-profile"
            sql("-c", """UPDATE kotandem.users SET username='external'
                          WHERE id=(SELECT user_id FROM kotandem.accounts WHERE login='shared_redis')""")
            assert rpc(left, "user.get", user, access)["username"] == "external"
            sql("-c", """BEGIN; UPDATE kotandem.users SET username='rollback'
                          WHERE id=(SELECT user_id FROM kotandem.accounts WHERE login='shared_redis'); ROLLBACK;""")
            assert rpc(right, "user.get", user, access)["username"] == "external"
            # Both processes must share the same eight registration/login slots.
            wrong = {"credentials": dict(creds["credentials"], password=password + "x")}
            for port in [left, right] * 3:
                rpc(port, "auth.login", wrong, expected=401)
            rpc(left, "auth.login", creds, expected=429)
            rpc(right, "auth.register", creds, expected=429)
            window = "kotandem:shared:v1:window"
            assert command("HGET", window, "total") == "8"
            assert 0 < int(command("TTL", window)) <= 60
            assert all(value not in command("HGETALL", window) for value in hidden)
            # A third instance can bypass the profile cache without receiving a separate quota.
            direct_events = []
            with running_backend(target, None, events=direct_events,
                                 settings={"KOTANDEM_REDIS_PROFILE_CACHE": "false"}, **options) as direct:
                assert rpc(direct, "user.get", user, access)["username"] == "external"
                rpc(direct, "auth.login", creds, expected=429)
            assert direct_events and all(e["cache_hits_total"] == e["cache_misses_total"] ==
                                         e["cache_failures_total"] == 0 for e in direct_events)
            # Stop only this disposable server. Reads fall back, credential checks fail closed.
            server.terminate()
            server.wait(timeout=5)
            assert rpc(right, "user.get", user, access)["username"] == "external"
            rpc(left, "auth.login", creds, expected=503)
            rpc(right, "auth.register", creds, expected=503)
            assert rpc(left, "auth.logout", {}, access) is True
            rpc(right, "user.get", user, access, 401)
    assert any(e["cache_hits_total"] >= 2 for e in logs[1])
    assert any(e["cache_failures_total"] >= 2 for e in logs[1])
    assert any(e["cache_misses_total"] >= 1 for e in logs[0])
    print("Shared cache, committed version lookup, cross-instance limits and Redis outage passed")
