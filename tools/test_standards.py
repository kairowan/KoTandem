"""Run the actual Gradle rule against isolated positive and negative fixtures."""
from pathlib import Path
from shutil import copyfile
from subprocess import run, STDOUT, PIPE
from tempfile import TemporaryDirectory

ROOT = Path(__file__).resolve().parents[1]
WRAPPER = ROOT / "examples/engineering/gradlew"
VALID = """package io.kotandem.core.logging

/**
 * Project Name: KoTandem
 * Class Name: Event
 * Description: 定义日志事件的稳定编号。
 */
@Deprecated("class Example")
enum class Event { READY }
"""
SHORT = """package io.kotandem.core.logging

/** 接收生命周期事件。 */
interface Log
"""
MULTIPLE = SHORT + """
/**
 * 定义日志事件的稳定编号。
 */
@Deprecated("Use the new event codes")
enum class Event { READY }
"""

with TemporaryDirectory() as tmp:
    root = Path(tmp)
    project = root / "examples/engineering"
    project.mkdir(parents=True)
    (root / "tools").mkdir()
    copyfile(ROOT / "tools/standards.gradle.kts", root / "tools/standards.gradle.kts")
    (project / "settings.gradle.kts").write_text('rootProject.name = "fixture"\n')
    (project / "build.gradle.kts").write_text(
        'apply(from = "../../tools/standards.gradle.kts")\ntasks.register("compileKotlinJvm")\n'
    )
    source = root / "kotandem-core/src/commonMain/kotlin/io/kotandem/core/logging/Event.kt"
    source.parent.mkdir(parents=True)

    def check(text, expected=()):
        source.write_text(text, encoding="utf-8")
        result = run([WRAPPER, "compileKotlinJvm", "--configuration-cache"], cwd=project,
                     stdout=PIPE, stderr=STDOUT, text=True)
        if bool(result.returncode) != bool(expected) or not all(x in result.stdout for x in expected):
            raise AssertionError(result.stdout)

    check(VALID)
    check(MULTIPLE)
    check(SHORT + "typealias Callback = () -> Unit\nfun emit() {}", ["Log 的 KDoc"])
    check(SHORT + "{ /** 保存事件。 */ class Nested }", ["Log 的 KDoc", "Nested 的 KDoc"])
    check(MULTIPLE.replace("接收生命周期事件。", " "), ["Log 的 KDoc"])
    check(MULTIPLE.replace("接收生命周期事件。", "TODO"), ["Log 的 KDoc"])
    check(VALID.replace("Class Name: Event", "Class Name: OldName") + "/** 接收事件。 */ interface Log",
          ["Event 的 KDoc"])
    check(VALID.replace("KoTandem", "Other"), ["Event 的 KDoc"])
    check(VALID.replace("Project Name:", "- Project Name:"), ["Event 的 KDoc"])
    check(VALID.replace("Class Name:", "Class Name"), ["Event 的 KDoc"])
    check(VALID.replace("Description:", "Description："), ["Event 的 KDoc"])
    check(VALID.replace("Description:", "类描述:"), ["Event 的 KDoc"])
    check(VALID.replace("Class Name: Event", "Class Name: OldName"), ["Event 的 KDoc"])
    check(VALID.replace("Project Name: KoTandem\n * Class Name: Event", "Class Name: Event\n * Project Name: KoTandem"),
          ["Event 的 KDoc"])
    check(VALID.replace("定义日志事件的稳定编号。", " "), ["Event 的 KDoc"])
    check(VALID + "class Missing { object Nested }", ["Missing 的 KDoc", "Nested 的 KDoc"])
    check(VALID.replace("core.logging", "client.transport\nimport java.util.*"),
          ["匹配 kotlin/", "io.kotandem.core.", "禁止星号导入", "平台类型"])
    check(VALID)
    print("KoTandem standards regression checks passed")
