package io.kotandem.data.schema

/** 迁移语句的顶层操作分类，包含受管迁移允许的语句类型和无法识别的其他语句。 */
enum class MigrationOperation { CREATE, ALTER, INSERT, UPDATE, DELETE, DROP, COMMENT, GRANT, REVOKE, TRUNCATE, OTHER }

/** 版本脚本的静态风险标记，只表达分类，不带 SQL 原文、参数值或数据内容。 */
enum class MigrationRisk {
    NO_TRANSACTION,
    DROP_COLUMN,
    DROP_TABLE,
    DROP_OTHER,
    TRUNCATE,
    UPDATE_WITHOUT_WHERE,
    DELETE_WITHOUT_WHERE,
    TYPE_CHANGE,
    DATA_LOSS_CANDIDATE,
}

/** 一条迁移语句的安全摘要：语句序号、操作类别与风险，不保存 SQL 文本。 */
class MigrationChange(
    val statement: Int,
    val operation: MigrationOperation,
    val risks: List<MigrationRisk>,
) {
    init {
        require(statement > 0) { "Migration statement numbers start at one" }
    }
}

/**
 * 版本脚本的离线预览：按语句给出操作摘要与风险，供 CLI 和迁移审阅在连接数据库前使用。
 *
 * 分析只做词法掩码和关键词判断，不执行 SQL、不连接数据库，也不保留语句原文。字符串字面量、
 * 引号标识符和注释中的内容不参与风险判断。危险标记是保守的候选提示，不能替代对数据和锁的
 * 人工评审：[DATA_LOSS_CANDIDATE] 覆盖删除表或列、TRUNCATE、无 WHERE 的 UPDATE/DELETE 以及
 * 修改列类型；普通索引或约束的 DROP 只记为 [MigrationRisk.DROP_OTHER]。
 *
 * [MigrationPreview.of] 分析受管 [Migration] 的事务体语句；当前代码生成器已剥离并强制
 * `BEGIN; ... COMMIT;` 包络，执行器也在事务内运行，所以此类预览不产生
 * [MigrationRisk.NO_TRANSACTION]。[MigrationPreview.ofStatements] 接收未包裹的原始语句时，
 * 只有首尾分别是 `BEGIN` 与 `COMMIT` 才视为有事务，否则给出 [MigrationRisk.NO_TRANSACTION]。
 */
class MigrationPreview internal constructor(
    val version: Int,
    val name: String,
    val inTransaction: Boolean,
    val statementCount: Int,
    val changes: List<MigrationChange>,
    val operationCounts: Map<MigrationOperation, Int>,
) {
    /** 去重后按枚举顺序排列的风险；无事务语句也包括在内。 */
    val risks: List<MigrationRisk> = buildList {
        if (!inTransaction) add(MigrationRisk.NO_TRANSACTION)
        for (change in changes) addAll(change.risks)
    }.distinct().sorted()

    companion object {
        /** 分析受管迁移清单保存的事务体语句；迁移执行器保证该事务边界。 */
        fun of(migration: Migration): MigrationPreview =
            analyze(migration.version, migration.name, migration.statements, inTransaction = true)

        /** 分析已经切分的原始版本语句，检查首尾事务包络后生成预览。 */
        fun ofStatements(version: Int, name: String, statements: List<String>): MigrationPreview {
            require(version > 0 && name.matches(Regex("[a-z][a-z0-9_]*"))) { "Invalid migration preview identity" }
            require(statements.isNotEmpty() && statements.all { '\u0000' !in it }) { "Invalid migration statements" }
            val enveloped = statements.size >= 2 && isEnvelope(statements.first(), "BEGIN") &&
                isEnvelope(statements.last(), "COMMIT")
            val body = if (enveloped) statements.subList(1, statements.lastIndex) else statements
            return analyze(version, name, body, enveloped)
        }
    }
}

private fun isEnvelope(statement: String, keyword: String): Boolean =
    maskSql(statement).trim().uppercase() == keyword

private fun analyze(
    version: Int,
    name: String,
    statements: List<String>,
    inTransaction: Boolean,
): MigrationPreview {
    val changes = statements.mapIndexed { index, statement -> analyzeStatement(index + 1, statement) }
    val counts = LinkedHashMap<MigrationOperation, Int>()
    for (operation in MigrationOperation.entries) {
        val count = changes.count { it.operation == operation }
        if (count > 0) counts[operation] = count
    }
    return MigrationPreview(version, name, inTransaction, statements.size, changes, counts.toMap())
}

private fun analyzeStatement(number: Int, statement: String): MigrationChange {
    val masked = maskSql(statement).uppercase()
    val keyword = Regex("^\\s*([A-Z]+)").find(masked)?.groupValues?.get(1)
    val operation = when (keyword) {
        "CREATE" -> MigrationOperation.CREATE
        "ALTER" -> MigrationOperation.ALTER
        "INSERT" -> MigrationOperation.INSERT
        "UPDATE" -> MigrationOperation.UPDATE
        "DELETE" -> MigrationOperation.DELETE
        "DROP" -> MigrationOperation.DROP
        "COMMENT" -> MigrationOperation.COMMENT
        "GRANT" -> MigrationOperation.GRANT
        "REVOKE" -> MigrationOperation.REVOKE
        "TRUNCATE" -> MigrationOperation.TRUNCATE
        else -> MigrationOperation.OTHER
    }
    val risks = mutableListOf<MigrationRisk>()
    var droppedColumn = false
    var droppedTable = false
    var droppedOther = false
    for (match in Regex("\\bDROP\\s+([A-Z_]+)").findAll(masked)) {
        when (match.groupValues[1]) {
            "COLUMN" -> droppedColumn = true
            "TABLE" -> droppedTable = true
            else -> droppedOther = true
        }
    }
    if (droppedColumn) risks.add(MigrationRisk.DROP_COLUMN)
    if (droppedTable) risks.add(MigrationRisk.DROP_TABLE)
    if (droppedOther) risks.add(MigrationRisk.DROP_OTHER)
    if (Regex("\\bTRUNCATE\\b").containsMatchIn(masked)) risks.add(MigrationRisk.TRUNCATE)
    if (operation == MigrationOperation.UPDATE && !Regex("\\bWHERE\\b").containsMatchIn(masked)) {
        risks.add(MigrationRisk.UPDATE_WITHOUT_WHERE)
    }
    if (operation == MigrationOperation.DELETE && !Regex("\\bWHERE\\b").containsMatchIn(masked)) {
        risks.add(MigrationRisk.DELETE_WITHOUT_WHERE)
    }
    if (operation == MigrationOperation.ALTER &&
        Regex("\\bALTER\\s+COLUMN\\b[\\s\\S]*?\\b(TYPE|SET\\s+DATA\\s+TYPE)\\b").containsMatchIn(masked)
    ) {
        risks.add(MigrationRisk.TYPE_CHANGE)
    }
    val dataLoss = risks.any {
        it == MigrationRisk.DROP_COLUMN || it == MigrationRisk.DROP_TABLE || it == MigrationRisk.TRUNCATE ||
            it == MigrationRisk.UPDATE_WITHOUT_WHERE || it == MigrationRisk.DELETE_WITHOUT_WHERE ||
            it == MigrationRisk.TYPE_CHANGE
    }
    if (dataLoss) risks.add(MigrationRisk.DATA_LOSS_CANDIDATE)
    return MigrationChange(number, operation, risks.distinct().sorted())
}

/** 把注释、字符串字面量和引号标识符内容替换为空白，只留下可安全识别的 SQL 关键词。 */
private fun maskSql(sql: String): String {
    val out = StringBuilder(sql.length)
    var index = 0
    while (index < sql.length) {
        val char = sql[index]
        when {
            sql.startsWith("--", index) -> {
                while (index < sql.length && sql[index] != '\n') index++
                out.append(' ')
            }
            sql.startsWith("/*", index) -> {
                var depth = 1
                index += 2
                while (index < sql.length && depth > 0) {
                    when {
                        sql.startsWith("/*", index) -> {
                            depth++
                            index += 2
                        }
                        sql.startsWith("*/", index) -> {
                            depth--
                            index += 2
                        }
                        else -> index++
                    }
                }
                out.append(' ')
            }
            char == '\'' -> {
                val escape = index > 0 && (sql[index - 1] == 'e' || sql[index - 1] == 'E') &&
                    (index < 2 || !isWordPart(sql[index - 2]))
                index++
                out.append(' ')
                while (index < sql.length) {
                    val current = sql[index]
                    if (escape && current == '\\') {
                        index += 2
                    } else if (current == '\'') {
                        if (sql.getOrNull(index + 1) == '\'') index += 2 else {
                            index++
                            break
                        }
                    } else index++
                }
            }
            char == '"' -> {
                index++
                out.append(' ')
                while (index < sql.length) {
                    if (sql[index] == '"') {
                        if (sql.getOrNull(index + 1) == '"') index += 2 else {
                            index++
                            break
                        }
                    } else index++
                }
            }
            char == '$' && (sql.getOrNull(index + 1)?.let { it == '$' || it.isLetter() || it == '_' } == true) -> {
                var end = index + 1
                while (end < sql.length && sql[end] != '$' && isWordPart(sql[end], allowDollar = false)) end++
                if (sql.getOrNull(end) != '$') {
                    out.append(' ')
                    index++
                } else {
                    val tag = sql.substring(index, end + 1)
                    val close = sql.indexOf(tag, end + 1)
                    index = if (close < 0) sql.length else close + tag.length
                    out.append(' ')
                }
            }
            else -> {
                out.append(char)
                index++
            }
        }
    }
    return out.toString()
}

private fun isWordPart(char: Char, allowDollar: Boolean = true): Boolean =
    char.isLetterOrDigit() || char == '_' || (allowDollar && char == '$')
