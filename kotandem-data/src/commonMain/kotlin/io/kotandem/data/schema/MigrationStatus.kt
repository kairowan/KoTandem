package io.kotandem.data.schema

/** 当前迁移记录的版本、本次应用数和待执行数。 */
class MigrationStatus(val version: Int, val applied: Int, val pending: Int)

/** 迁移历史与当前脚本不一致时拒绝继续，不回显数据库中的脚本名称或摘要。 */
class MigrationConflict(val reason: String) : IllegalStateException("Migration conflict: $reason")
