package io.kotandem.cli.project

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** 离线诊断项的状态；只有 FAIL 会让命令以非零退出码结束。 */
internal enum class CheckStatus(val label: String) {
    PASS("PASS"),
    WARN("WARN"),
    FAIL("FAIL"),
    SKIP("SKIP"),
}

/** 单项离线诊断的稳定标题、状态和已脱敏说明。 */
internal data class CheckResult(val status: CheckStatus, val title: String, val detail: String)

/** 收集诊断项并按固定格式输出，所有计数在打印时计算。 */
internal class DoctorReport {
    private val checks = mutableListOf<CheckResult>()

    /** 记录一项检查结果；说明只能包含键名、相对路径和计数，不得带配置值。 */
    fun add(status: CheckStatus, title: String, detail: String) {
        checks.add(CheckResult(status, title, detail))
    }

    /** 输出每个 PASS、WARN、FAIL、SKIP 项和总数。 */
    fun print() {
        for (check in checks) println("${check.status.label.padEnd(4)} ${check.title}: ${check.detail}")
        val counts = checks.groupingBy { it.status }.eachCount()
        println(
            "Doctor summary: ${counts[CheckStatus.PASS] ?: 0} passed, ${counts[CheckStatus.WARN] ?: 0} warning(s), " +
                "${counts[CheckStatus.FAIL] ?: 0} failed, ${counts[CheckStatus.SKIP] ?: 0} skipped."
        )
    }

    /** 以稳定 v1 JSON 结构输出全部检查项与汇总计数。 */
    fun toJson(): JsonObject {
        val counts = checks.groupingBy { it.status }.eachCount()
        return buildJsonObject {
            put("format", "kotandem-doctor")
            put("version", 1)
            put("ok", !failed())
            put(
                "summary",
                buildJsonObject {
                    put("passed", counts[CheckStatus.PASS] ?: 0)
                    put("warnings", counts[CheckStatus.WARN] ?: 0)
                    put("failed", counts[CheckStatus.FAIL] ?: 0)
                    put("skipped", counts[CheckStatus.SKIP] ?: 0)
                },
            )
            put(
                "checks",
                buildJsonArray {
                    for (check in checks) {
                        add(
                            buildJsonObject {
                                put("status", check.status.label)
                                put("title", check.title)
                                put("detail", check.detail)
                            },
                        )
                    }
                },
            )
        }
    }

    /** 是否有阻止成功的 FAIL 项。 */
    fun failed(): Boolean = checks.any { it.status == CheckStatus.FAIL }
}
