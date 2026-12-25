"""Create a separate Gradle build, then exercise the generated Native pair."""
import http.client
from pathlib import Path
import secrets
import subprocess
import sys
import tempfile

from test_native import ROOT, process_env, wait_for_port


def init_project(parent, *args, valid=True):
    result = subprocess.run([ROOT / "kotandem", "init", *args], cwd=parent, env=process_env(None),
                            capture_output=True, text=True, timeout=300)
    assert result.returncode == (0 if valid else 2), result.stderr


def build(project):
    result = subprocess.run(["./build.sh"], cwd=project, env=process_env(None),
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=900)
    if result.returncode:
        raise RuntimeError(result.stdout)
    return result.stdout


def exercise(project, target):
    def binary(role):
        return project / role / "build/bin" / target / "debugExecutable" / (role + ".kexe")

    token = secrets.token_hex(32)
    env = process_env(token)
    env.pop("KOTANDEM_CONFIG")
    env.pop("KOTANDEM_CLIENT_CONFIG")
    with tempfile.NamedTemporaryFile() as log:
        (project / "config/application-local.yaml").write_text("kotandem:\n  server:\n    port: 0\n")
        preview = subprocess.run([binary("server"), "--check-config"], cwd=project, env=env,
                                 capture_output=True, text=True, timeout=15, check=True)
        assert '"port":0' in preview.stdout and token not in preview.stdout + preview.stderr
        server = subprocess.Popen([binary("server")], cwd=project, env=env, stdout=log, stderr=log)
        try:
            port = wait_for_port(server, log.name)
            conn = http.client.HTTPConnection("127.0.0.1", port, timeout=8)
            try:
                conn.request("POST", "/rpc/v1.greeting.hello", b'{"name":"Ada"}', {"Content-Type": "application/json"})
                assert conn.getresponse().status == 401
            finally:
                conn.close()
            (project / "config/client-local.yaml").write_text(f"kotandem:\n  client:\n    port: {port}\n")
            default = subprocess.run([binary("client")], cwd=project, env=env, capture_output=True,
                                     text=True, timeout=15, check=True)
            assert default.stdout.strip() == "Hello, KoTandem!"
            result = subprocess.run([binary("client"), str(port), "世界"], cwd=project, env=env,
                                    capture_output=True, text=True, timeout=15, check=True)
            assert result.stdout.strip() == "Hello, 世界!"
            assert token not in result.stderr
        finally:
            server.terminate()
            try:
                server.wait(timeout=5)
            except subprocess.TimeoutExpired:
                server.kill()
                server.wait()
        assert token.encode() not in Path(log.name).read_bytes()


def check_same_name(project, target):
    definition = project / "build.gradle.kts"
    source = project / "contract/src/commonMain/kotlin/dev/example/demo/contract/api/GreetingApi.kt"
    other = source.parents[1] / "other/GreetingApi.kt"
    other.parent.mkdir()
    other.write_text(source.read_text().replace("contract.api", "contract.other")
                     .replace("v1.greeting.hello", "v1.other.hello"))
    definition.write_text(definition.read_text().replace("kotandem {", """kotandem {
    rpc("dev.example.demo.contract.other.GreetingApi", project(":contract"), project(":client"),
        project(":server"), "dev.example.demo.client.other", "dev.example.demo.server.other")
"""))
    result = subprocess.run(["./gradlew", f"-PkoTarget={target}", "generateGreetingApi",
                             ":client:compileKotlin" + target[0].upper() + target[1:]],
                            cwd=project, env=process_env(None), text=True,
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=300)
    assert result.returncode == 0, result.stdout
    for package in ("api", "other"):
        assert f":generateRpc.dev.example.demo.contract.{package}.GreetingApi" in result.stdout, result.stdout


def check_repositories(project, target):
    # Exercise opt-in persistence in an independent build without adding data to the greeting template.
    definition = project / "build.gradle.kts"
    definition.write_text(definition.read_text().replace(
        "implementation(coroutineLibrary)",
        'implementation(coroutineLibrary)\n                if (role == "server") implementation("io.kotandem:kotandem-data:$sdkVersion")'
    ).replace("kotandem {", 'kotandem {\n    repositories(project(":server"), "dev.example.demo.server.persistence")\n    transactions(project(":server"), "dev.example.demo.server.persistence")'))
    source = project / "server/src/commonMain/kotlin/dev/example/demo/server/persistence/Members.kt"
    source.parent.mkdir()
    source.write_text("""package dev.example.demo.server.persistence

import io.kotandem.data.annotation.CreatedAt
import io.kotandem.data.annotation.Entity
import io.kotandem.data.annotation.Id
import io.kotandem.data.annotation.Repository
import io.kotandem.data.annotation.SoftDelete
import io.kotandem.data.annotation.Transactional
import io.kotandem.data.annotation.UpdatedAt
import io.kotandem.data.annotation.Version
import io.kotandem.data.annotation.Writable
import io.kotandem.data.pool.ConnectionPool
import io.kotandem.data.repository.Page
import io.kotandem.data.statement.SqlResult
import io.kotandem.data.transaction.Isolation
import io.kotandem.data.transaction.SqlConnection
import kotlinx.coroutines.Dispatchers

/** 保存成员的编号与可选显示名。 */
@Entity("members", "demo")
internal class Member(@Id val memberId: Long, @Writable val displayName: String?)

/** 按主键维护成员，按显示名分页读取。 */
@Repository(Member::class)
internal interface Members {
    suspend fun insert(memberId: Long, displayName: String?): Member
    suspend fun insertAll(rows: List<Member>): Int
    suspend fun updateAll(rows: List<Member>): Int
    suspend fun findByDisplayName(displayName: String?, limit: Int, offset: Long): Page<Member>
    suspend fun deleteById(memberId: Long): Member?
}

/** 文档的版本和生命周期字段由仓储管理。 */
@Entity("documents", "demo")
internal class Document(
    @Id val id: Long,
    @Writable val title: String,
    @Version val revision: Long,
    @SoftDelete val removed: Boolean,
    @CreatedAt val created: Long,
    @UpdatedAt val updated: Long,
)

/** 按当前版本修改或移除文档。 */
@Repository(Document::class)
internal interface Documents {
    suspend fun updateById(id: Long, revision: Long, title: String): Document?
    suspend fun deleteById(id: Long, revision: Long): Document?
}

/** 两次仓储写入必须共享同一事务。 */
internal interface MemberChanges {
    @Transactional(isolation = Isolation.SERIALIZABLE, timeoutMillis = 5000)
    suspend fun save(member: Member, fail: Boolean): Int
}

internal suspend fun checkTransactions() {
    val log = mutableListOf<String>()
    val db = ConnectionPool(1, Dispatchers.Default) {
        object : SqlConnection {
            override fun begin() = error("Expected isolation")
            override fun begin(isolation: Isolation) { log.add(isolation.name) }
            override fun commit() { log.add("commit") }
            override fun rollback() { log.add("rollback") }
            override fun close() { log.add("close") }
            override fun query(sql: String, parameters: List<String?>): List<List<String?>> = error("Expected fetch")
            override fun fetch(sql: String, parameters: List<String?>): SqlResult {
                log.add(sql.substringBefore(' '))
                return SqlResult(listOf("count"), listOf(listOf("1")))
            }
        }
    }
    val records = GeneratedMembers(db)
    val changes = TransactionalMemberChanges(db, object : MemberChanges {
        override suspend fun save(member: Member, fail: Boolean): Int {
            val count = records.insertAll(listOf(member))
            require(!fail)
            return count + records.updateAll(listOf(member))
        }
    })
    try {
        check(changes.save(Member(1L, null), false) == 2)
        val failed = runCatching { changes.save(Member(2L, "Lin"), true) }
        check(failed.exceptionOrNull() is IllegalArgumentException)
    } finally {
        db.close()
    }
    check(log == listOf("SERIALIZABLE", "INSERT", "UPDATE", "commit", "SERIALIZABLE", "INSERT", "rollback", "close"))
}
""")
    main = project / "server/src/nativeMain/kotlin/dev/example/demo/server/bootstrap/Main.kt"
    updated = main.read_text().replace("= kotandemApplication(", """= if (args.firstOrNull() == "--test-transactions") {
    kotlinx.coroutines.runBlocking { dev.example.demo.server.persistence.checkTransactions() }
} else kotandemApplication(""", 1)
    assert "--test-transactions" in updated, "Failed to inject --test-transactions into generated Main.kt"
    main.write_text(updated)
    command = ["./gradlew", f"-PkoTarget={target}", ":server:linkDebugExecutable" + target[0].upper() + target[1:]]
    for repeat in (False, True):
        result = subprocess.run(command, cwd=project, env=process_env(None), text=True,
                                stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=300)
        assert result.returncode == 0, result.stdout
        if repeat:
            assert ":generateServerRepositories UP-TO-DATE" in result.stdout, result.stdout
            assert ":generateServerTransactions UP-TO-DATE" in result.stdout, result.stdout
    binary = project / "server/build/bin" / target / "debugExecutable/server.kexe"
    subprocess.run([binary, "--test-transactions"], cwd=project, env=process_env(None), check=True, timeout=15)
    source.write_text(source.read_text().replace("@Writable val", "val", 1))
    invalid = subprocess.run(command, cwd=project, env=process_env(None), text=True, capture_output=True, timeout=180)
    assert invalid.returncode != 0 and "invalid writable field displayName" in invalid.stderr + invalid.stdout


def test_scaffold(target):
    with tempfile.TemporaryDirectory(prefix="KoTandem projects ") as tmp:
        parent = Path(tmp)
        for pkg in ("bad/../path", "invalid.class"):
            init_project(parent, "invalid", "--package", pkg, valid=False)
            assert not (parent / "invalid").exists()
        init_project(parent, "default-app")
        default = parent / "default-app/contract/src/commonMain/kotlin/io/kotandem/example/defaultapp"
        assert (default / "contract/api/GreetingApi.kt").is_file()
        project = parent / "demo-app"
        project.mkdir()
        (parent / "alias").symlink_to(project, target_is_directory=True)
        init_project(parent, "alias", valid=False)
        init_project(parent, project.name, "--package", "dev.example.demo")
        definition = project / "build.gradle.kts"
        before = definition.read_bytes()
        init_project(parent, project.name, valid=False)
        assert definition.read_bytes() == before
        service = project / "server/src/commonMain/kotlin/dev/example/demo/server/service/GreetingService.kt"
        original = service.read_text()
        service.write_text(original.replace("Class Name: GreetingService", "Class Name: Invalid"))
        invalid = subprocess.run(["./gradlew", f"-PkoTarget={target}", "checkStandards"], cwd=project,
                                 env=process_env(None), text=True, capture_output=True, timeout=300)
        assert invalid.returncode != 0 and "GreetingService 的 KDoc" in invalid.stderr + invalid.stdout
        service.write_text(original)
        build(project)
        repeat = build(project)
        for task in (":generateRpc.dev.example.demo.contract.api.GreetingApi", ":generateServerAssembly"):
            assert f"{task} UP-TO-DATE" in repeat, repeat
        exercise(project, target)
        check_same_name(project, target)
        check_repositories(project, target)
        # Changing a factory dependency must invalidate the task and fail before Kotlin compilation.
        definition.write_text(definition.read_text().replace('GreetingService", "prefix"', 'GreetingService", "missing"'))
        failure = subprocess.run(["./gradlew", f"-PkoTarget={target}", ":generateServerAssembly"],
                                 cwd=project, env=process_env(None), text=True, capture_output=True, timeout=180)
        assert failure.returncode != 0 and "Missing dependency: missing" in failure.stderr + failure.stdout
        print(f"CLI, generated RPC, assembly, repositories and Native client/server checks passed: {target}")


if __name__ == "__main__":
    test_scaffold(sys.argv[1])
