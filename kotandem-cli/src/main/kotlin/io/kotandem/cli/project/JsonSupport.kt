package io.kotandem.cli.project

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/** 仅由显式 --json 使用的稳定缩进 JSON 输出配置。 */
internal val cliJson = Json { prettyPrint = true }

/** 将 JSON 元素编码为带末尾换行的稳定文本，字段顺序由构建时的插入顺序决定。 */
internal fun encodeCliJson(element: JsonElement): String = cliJson.encodeToString(JsonElement.serializer(), element)
