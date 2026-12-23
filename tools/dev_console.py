"""Read-only local console. Never return raw log lines, user input, tokens or queued payloads."""
import argparse
from collections import Counter
from html import escape
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import secrets
import sqlite3

ROOT = Path(__file__).resolve().parents[1]
COUNTERS = {
    "请求": ("rpc_total", "rpc_5xx_total", "dropped_total", "write_failures_total"),
    "订阅": ("subscriptions_closed_total", "acknowledged_total", "notifications_total", "disconnects_total"),
    "缓存": ("cache_hits_total", "cache_misses_total", "cache_failures_total"),
    "数据库": ("pool_capacity", "pool_active", "pool_idle", "pool_waiting", "pool_timeouts_total",
              "sql_total", "sql_slow_total", "sql_failed_total", "rollbacks_total"),
}


def offline(path):
    if path.suffix == ".sqlite":
        db = sqlite3.connect(path.resolve().as_uri() + "?mode=ro", uri=True, timeout=1)
        try:
            rows = db.execute("SELECT scope, content FROM offline_v1 WHERE kind='text'")
            for scope, content in rows:
                yield bytes.fromhex(scope).decode(), bytes.fromhex(content).decode()
        finally:
            db.close()
    else:
        for item in json.loads(path.read_text())["entries"]:
            yield item["namespace"], item.get("text", "")


def queue_counts(path):
    counts = Counter()
    for scope, value in offline(path):
        if scope.startswith("offline.queue:"):
            state = json.loads(value)["state"]
            if state in ("PENDING", "RETRY", "REJECTED", "CONFLICT"):
                counts[state] += 1
        elif scope.startswith("offline.cursor:"):
            counts["订阅游标"] += 1
    return counts


def recent(path, routes):
    rows, metrics = [], {}
    with path.open("rb") as log:
        log.seek(max(0, path.stat().st_size - 2_000_000))
        for line in log:
            try:
                event = json.loads(line)
            except (ValueError, UnicodeError):
                continue
            if not isinstance(event, dict):
                continue
            if event.get("event") == "rpc.completed":
                name = event.get("procedure")
                status, duration = event.get("status"), event.get("duration_ms")
                if type(status) is int and type(duration) is int:
                    rows.append((name if isinstance(name, str) and name in routes else "其他", status, duration))
            for source in (event, event.get("database")):
                if isinstance(source, dict):
                    for group in COUNTERS.values():
                        for key in group:
                            if type(source.get(key)) is int:
                                metrics[key] = source[key]
    return rows[-30:][::-1], metrics


def readiness(port):
    connection = http.client.HTTPConnection("127.0.0.1", port, timeout=1)
    try:
        connection.request("GET", "/health/ready")
        response = connection.getresponse()
        return "已就绪" if response.status == 200 else "未就绪"
    except (OSError, http.client.HTTPException):
        return "无法连接"
    finally:
        connection.close()


def table(columns, rows):
    def row(tag, values):
        return "<tr>" + "".join(f"<{tag}>{escape(str(x))}</{tag}>" for x in values) + "</tr>"
    return "<table>" + row("th", columns) + "".join(row("td", values) for values in rows) + "</table>"


def render(args):
    manifest = json.loads(args.contract.read_text())
    routes = {m["route"]: m for api in manifest["apis"] for m in api["methods"]}
    title = readiness(args.port) if args.port else "未指定服务端口"
    blocks = ["""<!doctype html><html lang="zh-CN"><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>KoTandem · 开发控制台</title><style>
body{background:#f3f5f7;color:#182d3d;max-width:1080px;margin:36px auto;padding:0 20px;font:15px/1.6 system-ui}
header{display:flex;align-items:center;gap:20px;flex-wrap:wrap}a{color:#006657}h1{font-size:23px}h2{font-size:17px}
section{background:white;border:1px solid #d8e1e6;padding:16px;margin:16px 0;border-radius:12px;overflow:auto}
aside{display:grid;grid-template-columns:repeat(auto-fit,minmax(290px,1fr));gap:12px}
table{width:100%;border-collapse:collapse;text-align:left}th,td{border-bottom:1px solid #edf1f3;padding:6px}
td:first-child{font-family:monospace}th{color:#496175}strong{color:#006657}</style>
<header><h1>KoTandem · 开发控制台</h1>""", f'<strong>{title}</strong><a href="">刷新</a></header>']
    if args.events:
        rows, metrics = recent(args.events, routes)
        blocks.append("<aside>")
        for name, keys in COUNTERS.items():
            blocks.append(f"<section><h2>{name}</h2>" + table(["指标", "值"], [(k, metrics.get(k, "—")) for k in keys]) + "</section>")
        blocks.append("</aside><section><h2>最近 30 次调用</h2>")
        blocks.append(table(["过程", "状态", "耗时 (ms)"], rows) + "</section>")
    if args.offline:
        blocks.append("<section><h2>本机离线文件</h2>" +
                      table(["状态", "数量"], sorted(queue_counts(args.offline).items())) + "</section>")
    blocks.append("<section><h2>共享契约</h2>")
    blocks.append(table(["过程", "调用方式", "身份", "幂等键"], [
        (route, "订阅" if m["streaming"] else "单次", "匿名" if m["anonymous"] else "登录",
         "需要" if m["idempotent"] else "—") for route, m in sorted(routes.items())
    ]) + "</section></html>")
    return "".join(blocks).encode()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    current = ROOT / "samples/user-contract/build/reports/contract-manifest.json"
    parser.add_argument("--contract", type=Path, default=current if current.exists() else ROOT / "samples/user-contract/contract.json")
    parser.add_argument("--events", type=Path)
    parser.add_argument("--offline", type=Path)
    parser.add_argument("--port", type=int)
    args = parser.parse_args()
    if args.port is not None and not 0 < args.port < 65536:
        parser.error("Invalid backend port")
    path = "/" + secrets.token_urlsafe(24)

    class Console(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def do_GET(self):
            if self.path != path or self.headers.get("Host") != authority:
                self.send_error(404)
                return
            try:
                body = render(args)
            except (OSError, ValueError, KeyError, TypeError, sqlite3.Error):
                self.send_error(503, "Local data unavailable")
                return
            self.send_response(200)
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'")
            self.send_header("Referrer-Policy", "no-referrer")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

    with ThreadingHTTPServer(("127.0.0.1", 0), Console) as server:
        authority = f"127.0.0.1:{server.server_port}"
        print(f"http://{authority}{path}", flush=True)
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass


if __name__ == "__main__":
    main()
