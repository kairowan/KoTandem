"""Generate both SDKs and verify real WebSocket subscriptions on a disposable process."""
from pathlib import Path
import os
import secrets
import select
import subprocess
import sys
import tempfile

from test_cli import SAMPLE_CONTRACT, run
from test_native import binary, process_env, running_backend

TYPESCRIPT = """
import { createKoTandemFetchTransport, createUserUpdatesClient } from "./kotandem-client";
declare const process: { env: Record<string, string> };
async function main() {
    const api = createUserUpdatesClient(createKoTandemFetchTransport({
        baseUrl: process.env.TEST_URL, token: process.env.TEST_AUTH, webSocket: url => new WebSocket(url),
    }));
    let initial = true;
    for await (const item of api.observeUser({ id: "10001" })) {
        if (initial) {
            if (item.username !== "Ada") throw new Error("unexpected snapshot");
            initial = false;
            console.log("snapshot");
            continue;
        }
        if (item.username !== "Han") throw new Error("unexpected delta");
        console.log("delta");
        return;
    }
    throw new Error("no snapshot");
}
main();
"""
SWIFT = """
import Foundation
@main struct Main {
    static func main() async throws {
        let env = ProcessInfo.processInfo.environment
        var options = KotandemURLSessionTransportOptions(baseURL: URL(string: env["TEST_URL"]!)!, token: env["TEST_AUTH"])
        options.useWebSocket = true
        let api = UserUpdatesClientAdapter(transport: KotandemURLSessionTransport(options: options))
        let stream = try await api.observeUser(request: UserUpdatesObserveUserRequest(id: "10001"))
        var initial = true
        for try await value in stream {
            if initial {
                precondition(value.username == "Ada")
                initial = false
                FileHandle.standardOutput.write(Data("snapshot\\n".utf8))
                continue
            }
            precondition(value.username == "Han")
            print("delta")
            return
        }
        fatalError("no snapshot")
    }
}
"""


def verify(target, root):
    ts, swift = root / "typescript", root / "swift"
    for language in ("typescript", "swift"):
        run(["sdk", "--contract", str(SAMPLE_CONTRACT), "--language", language, "--out", str(root / language)], root)
    (ts / "check.ts").write_text(TYPESCRIPT)
    (swift / "Check.swift").write_text(SWIFT)
    subprocess.run(["tsc", "--strict", "--skipLibCheck", "--target", "es2022", "--module", "commonjs", "check.ts"],
                   cwd=ts, check=True)
    subprocess.run(["swiftc", "KotandemClient.swift", "Check.swift", "-o", "check"], cwd=swift, check=True)
    token = secrets.token_hex(32)
    with running_backend(target, token) as port:
        client = binary("user-client", target)
        for command in (["node", ts / "check.js"], [swift / "check"]):
            subprocess.run([client, str(port), "Ada"], env=process_env(token), timeout=15, check=True, capture_output=True)
            env = dict(os.environ, TEST_AUTH=token, TEST_URL=f"http://127.0.0.1:{port}")
            with subprocess.Popen(command, env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True) as proc:
                try:
                    assert select.select([proc.stdout], [], [], 15)[0], "Missing SDK snapshot"
                    assert proc.stdout.readline().strip() == "snapshot"
                    subprocess.run([client, str(port), "Han"], env=process_env(token), timeout=15,
                                   check=True, capture_output=True)
                    output, _ = proc.communicate(timeout=15)
                    assert proc.returncode == 0 and output.strip() == "delta", command[0]
                finally:
                    if proc.poll() is None:
                        proc.kill()
    print("Generated TypeScript and Swift WebSocket snapshots, ACK and delta passed")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as directory:
        verify(sys.argv[1], Path(directory))
