package io.kotandem.data.schema

/**
 * Project Name: KoTandem
 * Class Name: Migration
 * Description: 保存已审核版本脚本的编号、名称、内容摘要和按顺序执行的语句。
 */
class Migration(val version: Int, val name: String, val checksum: String, statements: List<String>) {
    val statements = statements.toList()

    init {
        require(version > 0 && name.matches(Regex("[a-z][a-z0-9_]*")))
        require(checksum.matches(Regex("[0-9a-f]{64}")))
        val allowed = Regex("^(CREATE|ALTER|INSERT|UPDATE|DELETE|DROP|COMMENT|GRANT|REVOKE)\\s", RegexOption.IGNORE_CASE)
        require(this.statements.isNotEmpty() && this.statements.all { '\u0000' !in it && allowed.containsMatchIn(it) })
    }
}
