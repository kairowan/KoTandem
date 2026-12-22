package io.kotandem.cli.project

private fun lineAt(text: String, index: Int): Int = text.take(index).count { it == '\n' } + 1

/** 找到与指定开括号配对的闭括号，跳过注释、字符串和字符字面量。 */
internal fun matchingDelimiter(text: String, openIndex: Int): Int {
    val open = text.getOrNull(openIndex) ?: throw CliRuntimeException("Missing opening delimiter")
    val close = when (open) {
        '{' -> '}'
        '(' -> ')'
        '[' -> ']'
        else -> throw CliRuntimeException("Unsupported delimiter")
    }
    var depth = 0
    var index = openIndex
    while (index < text.length) {
        val char = text[index]
        when {
            char == '/' && index + 1 < text.length && text[index + 1] == '/' -> {
                index = text.indexOf('\n', index).let { if (it < 0) text.length else it + 1 }
                continue
            }
            char == '/' && index + 1 < text.length && text[index + 1] == '*' -> {
                index = skipBlockComment(text, index)
                continue
            }
            char == '"' -> {
                index = skipStringLiteral(text, index)
                continue
            }
            char == '\'' -> {
                index = skipCharLiteral(text, index)
                continue
            }
            char == open -> depth++
            char == close -> {
                depth--
                if (depth == 0) return index
            }
        }
        index++
    }
    throw CliRuntimeException("Unbalanced '$open' on line ${lineAt(text, openIndex)}")
}

/** 对 Gradle Kotlin 脚本做轻量括号配对检查，不替代完整编译。 */
internal fun kotlinDelimiterProblem(text: String): String? {
    val stack = mutableListOf<Pair<Char, Int>>()
    var index = 0
    while (index < text.length) {
        val char = text[index]
        when {
            char == '/' && index + 1 < text.length && text[index + 1] == '/' -> {
                index = text.indexOf('\n', index).let { if (it < 0) text.length else it + 1 }
                continue
            }
            char == '/' && index + 1 < text.length && text[index + 1] == '*' -> {
                index = skipBlockComment(text, index)
                continue
            }
            char == '"' -> {
                index = skipStringLiteral(text, index)
                continue
            }
            char == '\'' -> {
                index = skipCharLiteral(text, index)
                continue
            }
            char == '{' || char == '(' || char == '[' -> stack.add(char to index)
            char == '}' || char == ')' || char == ']' -> {
                val expected = when (char) {
                    '}' -> '{'
                    ')' -> '('
                    else -> '['
                }
                val opening = stack.removeLastOrNull()
                if (opening == null) return "Unexpected '$char' on line ${lineAt(text, index)}"
                if (opening.first != expected) return "Mismatched '$char' on line ${lineAt(text, index)}"
            }
        }
        index++
    }
    val opening = stack.lastOrNull() ?: return null
    return "Unclosed '${opening.first}' on line ${lineAt(text, opening.second)}"
}

private fun skipBlockComment(text: String, start: Int): Int {
    var depth = 0
    var index = start
    while (index + 1 < text.length) {
        if (text[index] == '/' && text[index + 1] == '*') {
            depth++
            index += 2
        } else if (text[index] == '*' && text[index + 1] == '/') {
            depth--
            index += 2
            if (depth == 0) return index
        } else {
            index++
        }
    }
    throw CliRuntimeException("Unterminated block comment")
}

private fun skipStringLiteral(text: String, start: Int): Int {
    val raw = text.startsWith("\"\"\"", start)
    var index = start + if (raw) 3 else 1
    while (index < text.length) {
        if (raw && text.startsWith("\"\"\"", index)) return index + 3
        val char = text[index]
        if (!raw && char == '\\') {
            index += 2
            continue
        }
        if (!raw && char == '"') return index + 1
        if (char == '$' && index + 1 < text.length && text[index + 1] == '{') {
            index = matchingDelimiter(text, index + 1) + 1
            continue
        }
        index++
    }
    throw CliRuntimeException("Unterminated string literal")
}

private fun skipCharLiteral(text: String, start: Int): Int {
    var index = start + 1
    while (index < text.length) {
        when (text[index]) {
            '\\' -> index += 2
            '\'' -> return index + 1
            else -> index++
        }
    }
    throw CliRuntimeException("Unterminated character literal")
}
