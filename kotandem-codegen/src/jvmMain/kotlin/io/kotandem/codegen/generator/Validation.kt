package io.kotandem.codegen.generator

import java.io.File
import org.jetbrains.kotlin.com.intellij.psi.PsiErrorElement
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtAnnotationEntry
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtEscapeStringTemplateEntry
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtLiteralStringTemplateEntry
import org.jetbrains.kotlin.psi.KtNullableType
import org.jetbrains.kotlin.psi.KtProjectionKind
import org.jetbrains.kotlin.psi.KtStringTemplateExpression
import org.jetbrains.kotlin.psi.KtTypeAlias
import org.jetbrains.kotlin.psi.KtTypeElement
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.KtUserType

private const val VALIDATION_PACKAGE = "io.kotandem.contract.validation"
private val validationAnnotations = mapOf(
    "NotBlank" to "$VALIDATION_PACKAGE.NotBlank",
    "Length" to "$VALIDATION_PACKAGE.Length",
    "NoControlCharacters" to "$VALIDATION_PACKAGE.NoControlCharacters",
    "Trimmed" to "$VALIDATION_PACKAGE.Trimmed",
    "Range" to "$VALIDATION_PACKAGE.Range",
    "Size" to "$VALIDATION_PACKAGE.Size",
    "Matches" to "$VALIDATION_PACKAGE.Matches",
)
private val integerTypes = setOf("Byte", "Short", "Int", "Long")
private val collectionTypes = setOf("List", "Set")
private val integerLiteral = Regex("-?[0-9][0-9_]*[lL]?")

/** 描述解析后的契约类型，保留空值与泛型参数供校验分析使用。 */
internal data class ValueType(
    val name: String,
    val arguments: List<ValueType> = emptyList(),
    val nullable: Boolean = false,
) {
    /** 渲染为与接口源码一致的完整类型字符串。 */
    fun render(): String = buildString {
        append(name)
        if (arguments.isNotEmpty()) append(arguments.joinToString(", ", "<", ">") { it.render() })
        if (nullable) append('?')
    }
}

/** 复制参数或属性上支持的校验注解，不保留注解对象。 */
internal enum class ValidationConstraint(val code: String) {
    NotBlank("not_blank"),
    Length("length"),
    NoControlCharacters("no_control_characters"),
    Trimmed("trimmed"),
    Range("range"),
    Size("size"),
    Matches("matches"),
}

/** 携带已校验的注解边界和正则表达式。 */
internal data class ValidationRule(
    val constraint: ValidationConstraint,
    val minimum: Long = 0,
    val maximum: Long = Long.MAX_VALUE,
    val pattern: String = "",
)

/** 记录一个主构造器属性的类型与已声明的校验规则。 */
internal data class ValidationProperty(
    val name: String,
    val type: ValueType,
    val rules: List<ValidationRule>,
)

/** 保存一个参考类型的可校验主构造器属性及是否实现同构 [Validatable]。 */
internal data class ValidationType(
    val properties: List<ValidationProperty>,
    val validatable: Boolean = false,
)

/** 保存扫描契约源根得到的参考类型索引，未登记的类型按未知类型跳过。 */
internal data class ValidationTypes(val types: Map<String, ValidationType>)

internal val emptyValidationTypes = ValidationTypes(emptyMap())

/** 保存参数到叶子规则的访问表达式与字段路径，路径以方法参数名为前缀。 */
internal data class ValidationCheck(
    val path: String,
    val expression: String,
    val nullable: Boolean,
    val type: ValueType,
    val rules: List<ValidationRule>,
    val validatable: Boolean = false,
)

/** 解析契约模块 commonMain 源根的主构造器属性及校验注解，不解析继承和类型别名。 */
internal fun parseValidationTypes(root: File): ValidationTypes {
    val files = root.walkTopDown().filter { it.isFile && it.extension == "kt" }.sortedBy { it.path }.toList()
    require(files.isNotEmpty()) { "No Kotlin contract sources in ${root.path}" }
    return withKotlinParser { parser ->
        val sources = files.map { file ->
            val source = parser.createFile(file.name, file.readText().replace("\r\n", "\n"))
            val error = PsiTreeUtil.findChildOfType(source, PsiErrorElement::class.java)
            require(error == null) { "${file.path}: ${error?.errorDescription}" }
            Triple(file, source, source.packageFqName.asString())
        }
        val localNames = sources.flatMap { (_, source, packageName) ->
            source.declarations.filterIsInstance<KtClass>().mapNotNull { it.name }.map { packageName to it }
        }.groupBy({ it.first }, { it.second }).mapValues { it.value.toSet() }
        val types = linkedMapOf<String, ValidationType>()
        for ((_, source, packageName) in sources) {
            val imports = source.typeImports().toMutableMap()
            for (name in localNames[packageName].orEmpty()) imports.putIfAbsent(name, "$packageName.$name")
            for (declaration in source.declarations) {
                val klass = declaration as? KtClass ?: continue
                val name = klass.name ?: continue
                if (klass.isInterface() || klass.isEnum() || klass.hasModifier(KtTokens.ANNOTATION_KEYWORD) ||
                    klass.typeParameters.isNotEmpty()) continue
                val constructor = klass.primaryConstructor ?: continue
                val properties = mutableListOf<ValidationProperty>()
                for (parameter in constructor.valueParameters) {
                    val propertyName = parameter.nameIdentifier?.text ?: continue
                    val context = "$packageName.$name.$propertyName"
                    val rules = parseValidationAnnotations(parameter.annotationEntries, imports, context, false)
                    if (!parameter.hasValOrVar()) {
                        require(rules.isEmpty()) { "$context: validation annotations require a constructor property" }
                        continue
                    }
                    val type = parseValueType(parameter.typeReference, imports, strict = false)
                    if (type == null) {
                        require(rules.isEmpty()) { "$context: validation annotations require a supported property type" }
                        continue
                    }
                    properties += ValidationProperty(propertyName, type, rules)
                }
                val isValidatable = klass.superTypeListEntries.any { entry ->
                    val ref = entry.typeReference?.text?.trim()
                    ref == "$VALIDATION_PACKAGE.Validatable" ||
                        (ref == "Validatable" && imports["Validatable"] == "$VALIDATION_PACKAGE.Validatable")
                }
                types["$packageName.$name"] = ValidationType(properties, validatable = isValidatable)
            }
        }
        ValidationTypes(types)
    }
}

private fun KtFile.typeImports(): Map<String, String> {
    val imports = mutableMapOf<String, String>()
    for (directive in importDirectives) {
        val path = directive.importedFqName?.asString() ?: continue
        if (directive.isAllUnder) continue
        val name = directive.alias?.name ?: path.substringAfterLast('.')
        imports[name] = path
    }
    return imports
}

/** 解析同一包内文件的非泛型顶层类型别名，供事务与声明式包装生成器共享。 */
internal fun collectPackageTypeAliases(
    files: List<KtFile>,
    localTypes: Map<String, String>,
): Map<String, ValueType> {
    val raw = linkedMapOf<String, Pair<KtTypeReference, Map<String, String>>>()
    for (file in files) {
        val pkg = file.packageFqName.asString()
        val imports = localTypes + file.typeImports()
        for (alias in file.declarations.filterIsInstance<KtTypeAlias>()) {
            val name = alias.name ?: continue
            if (alias.typeParameters.isNotEmpty()) continue
            val target = alias.getTypeReference() ?: continue
            raw.putIfAbsent(name, target to imports)
            if (pkg.isNotEmpty()) raw.putIfAbsent("$pkg.$name", target to imports)
        }
    }
    if (raw.isEmpty()) return emptyMap()
    val resolved = linkedMapOf<String, ValueType>()
    repeat(8) {
        var changed = false
        for ((key, pair) in raw) {
            val next = parseValueType(pair.first, pair.second, strict = false, typeAliases = resolved) ?: continue
            if (resolved[key] != next) {
                resolved[key] = next
                changed = true
            }
        }
        if (!changed) return resolved
    }
    return resolved
}

/** 将类型引用展开为完整限定名；可选展开同模块非泛型类型别名，宽松模式忽略无法解析的引用。 */
internal fun parseValueType(
    reference: KtTypeReference?,
    imports: Map<String, String>,
    strict: Boolean = true,
    typeAliases: Map<String, ValueType> = emptyMap(),
): ValueType? {
    if (reference == null) {
        require(!strict) { "Expected a type" }
        return null
    }
    if (reference.annotationEntries.isNotEmpty()) {
        require(!strict) { "Expected an unannotated type" }
        return null
    }
    return parseValueElement(reference.typeElement, imports, strict, typeAliases)
}

private fun parseValueElement(
    element: KtTypeElement?,
    imports: Map<String, String>,
    strict: Boolean,
    typeAliases: Map<String, ValueType>,
): ValueType? =
    when (element) {
        is KtNullableType -> parseValueElement(element.innerType, imports, strict, typeAliases)?.copy(nullable = true)
        is KtUserType -> {
            val name = requireNotNull(element.referencedName) { "Expected a named type" }
            if (element.qualifier != null) {
                require(!strict) { "Import $name explicitly" }
                return null
            }
            val base = imports[name] ?: name.takeIf { it in builtins }
            val aliased = if (element.typeArguments.isEmpty()) {
                (base?.let { typeAliases[it] } ?: typeAliases[name])
            } else {
                null
            }
            if (aliased != null) {
                aliased
            } else if (base == null) {
                require(!strict) { "Missing explicit import for $name" }
                buildValueType(name, element, imports, false, typeAliases)
            } else {
                require(!strict || !base.startsWith("kotlinx.coroutines.flow.")) {
                    "Unsupported nested or input stream: $base"
                }
                buildValueType(base, element, imports, strict, typeAliases)
            }
        }
        else -> {
            require(!strict) { "Unsupported type: ${element?.text}" }
            null
        }
    }

private fun buildValueType(
    base: String,
    element: KtUserType,
    imports: Map<String, String>,
    strict: Boolean,
    typeAliases: Map<String, ValueType>,
): ValueType? {
    val arguments = mutableListOf<ValueType>()
    for (projection in element.typeArguments) {
        if (projection.projectionKind != KtProjectionKind.NONE) {
            require(!strict) { "Unsupported type projection: ${projection.text}" }
            return null
        }
        val argument = parseValueType(projection.typeReference, imports, strict, typeAliases) ?: return null
        arguments += argument
    }
    return ValueType(base, arguments)
}

/** 按源码顺序解析一个参数或属性上的校验注解，未知注解可按调用场景拒绝或忽略。 */
internal fun parseValidationAnnotations(
    entries: List<KtAnnotationEntry>,
    imports: Map<String, String>,
    context: String,
    rejectUnknown: Boolean,
): List<ValidationRule> {
    val rules = mutableListOf<ValidationRule>()
    val seen = mutableSetOf<ValidationConstraint>()
    for (entry in entries) {
        val name = entry.shortName?.asString() ?: continue
        val expected = validationAnnotations[name]
        if (expected == null) {
            require(!rejectUnknown) { "$context: unsupported annotation @$name" }
            continue
        }
        require(entry.useSiteTarget == null && entry.typeReference?.text == name && imports[name] == expected) {
            "$context: import @$expected explicitly"
        }
        val rule = parseValidationRule(entry, name, context)
        require(seen.add(rule.constraint)) { "$context: duplicate @$name" }
        rules += rule
    }
    return rules
}

private fun parseValidationRule(entry: KtAnnotationEntry, name: String, context: String): ValidationRule =
    when (name) {
        "NotBlank" -> {
            requireNoArguments(entry, name, context)
            ValidationRule(ValidationConstraint.NotBlank)
        }
        "NoControlCharacters" -> {
            requireNoArguments(entry, name, context)
            ValidationRule(ValidationConstraint.NoControlCharacters)
        }
        "Trimmed" -> {
            requireNoArguments(entry, name, context)
            ValidationRule(ValidationConstraint.Trimmed)
        }
        "Matches" -> {
            val arguments = annotationArguments(entry, listOf("pattern"), context)
            val expression = arguments["pattern"] ?: throw IllegalArgumentException("$context: @Matches needs a pattern")
            val pattern = stringLiteral(expression)
                ?: throw IllegalArgumentException("$context: @Matches pattern must be a string literal")
            try {
                Regex(pattern)
            } catch (error: IllegalArgumentException) {
                throw IllegalArgumentException("$context: invalid @Matches pattern", error)
            }
            ValidationRule(ValidationConstraint.Matches, pattern = pattern)
        }
        "Length" -> boundedRule(entry, name, context, ValidationConstraint.Length, 0, Int.MAX_VALUE.toLong(), true)
        "Size" -> boundedRule(entry, name, context, ValidationConstraint.Size, 0, Int.MAX_VALUE.toLong(), true)
        "Range" -> boundedRule(entry, name, context, ValidationConstraint.Range, Long.MIN_VALUE, Long.MAX_VALUE, false)
        else -> throw IllegalArgumentException("$context: unsupported validation annotation @$name")
    }

private fun boundedRule(
    entry: KtAnnotationEntry,
    name: String,
    context: String,
    constraint: ValidationConstraint,
    defaultMin: Long,
    defaultMax: Long,
    intBounds: Boolean,
): ValidationRule {
    val arguments = annotationArguments(entry, listOf("min", "max"), context)
    val minimum = integerArgument(arguments["min"], "min", defaultMin, context, intBounds)
    val maximum = integerArgument(arguments["max"], "max", defaultMax, context, intBounds)
    require(minimum <= maximum) { "$context: @$name min must not exceed max" }
    if (constraint == ValidationConstraint.Length || constraint == ValidationConstraint.Size) {
        require(minimum >= 0) { "$context: @$name min must be non-negative" }
    }
    return ValidationRule(constraint, minimum, maximum)
}

internal fun annotationArguments(
    entry: KtAnnotationEntry,
    names: List<String>,
    context: String,
): Map<String, KtExpression> {
    val arguments = linkedMapOf<String, KtExpression>()
    var positional = 0
    for (argument in entry.valueArguments) {
        val named = argument.getArgumentName()?.asName?.asString()
        val name = if (named == null) {
            require(positional < names.size) { "$context: too many annotation arguments" }
            names[positional++]
        } else named
        require(name in names) { "$context: unknown annotation argument $name" }
        require(argument.getArgumentName() == null || names.indexOf(name) >= positional) {
            "$context: annotation argument $name duplicates a positional argument"
        }
        val expression = argument.getArgumentExpression()
            ?: throw IllegalArgumentException("$context: missing annotation argument $name")
        require(arguments.put(name, expression) == null) { "$context: duplicate annotation argument $name" }
    }
    return arguments
}

private fun requireNoArguments(entry: KtAnnotationEntry, name: String, context: String) {
    require(entry.valueArguments.isEmpty()) { "$context: @$name accepts no arguments" }
}

private fun integerArgument(
    expression: KtExpression?,
    name: String,
    default: Long,
    context: String,
    intBounds: Boolean,
): Long {
    if (expression == null) return default
    val value = integerLiteral(expression)
        ?: throw IllegalArgumentException("$context: $name must be an integer literal")
    if (intBounds) require(value in Int.MIN_VALUE..Int.MAX_VALUE) { "$context: $name is outside Int range" }
    return value
}

private fun integerLiteral(expression: KtExpression): Long? {
    val text = expression.text.trim().removePrefix("kotlin.")
    val constant = when (text) {
        "Int.MAX_VALUE" -> Int.MAX_VALUE.toLong()
        "Int.MIN_VALUE" -> Int.MIN_VALUE.toLong()
        "Long.MAX_VALUE" -> Long.MAX_VALUE
        "Long.MIN_VALUE" -> Long.MIN_VALUE
        else -> null
    }
    if (constant != null) return constant
    if (!integerLiteral.matches(text)) return null
    return text.removeSuffix("L").removeSuffix("l").replace("_", "").toLongOrNull()
}

internal fun stringLiteral(expression: KtExpression): String? {
    val template = expression as? KtStringTemplateExpression ?: return null
    if (template.hasInterpolation()) return null
    return buildString {
        for (entry in template.entries) {
            when (entry) {
                is KtLiteralStringTemplateEntry -> append(entry.text)
                is KtEscapeStringTemplateEntry -> append(entry.unescapedValue)
                else -> return null
            }
        }
    }
}

/** 为每个方法按参数顺序递归展开已引用 DTO 的校验检查，遇到循环类型时停止下降。 */
internal fun Api.validationChecks(types: ValidationTypes): Map<String, List<ValidationCheck>> = buildMap {
    for (method in methods) {
        val checks = mutableListOf<ValidationCheck>()
        for (param in method.params) {
            collectValidationChecks(
                types, method.name, param.name, "request.${param.name}", false,
                param.valueType, param.rules, emptyList(), checks,
            )
        }
        if (checks.isNotEmpty()) put(method.name, checks)
    }
}

private fun collectValidationChecks(
    types: ValidationTypes,
    owner: String,
    path: String,
    expression: String,
    nullable: Boolean,
    type: ValueType,
    rules: List<ValidationRule>,
    active: List<String>,
    sink: MutableList<ValidationCheck>,
) {
    validateRuleTypes(owner, path, type, rules)
    val effectiveNullable = nullable || type.nullable
    val enforced = rules.filterNot(ValidationRule::isVacuous)
    if (enforced.isNotEmpty()) sink += ValidationCheck(path, expression, effectiveNullable, type, enforced)
    if (type.arguments.isNotEmpty() || type.name in active) return
    val declaration = types.types[type.name] ?: return
    if (declaration.validatable) {
        sink += ValidationCheck(path, expression, effectiveNullable, type, emptyList(), validatable = true)
    }
    for (property in declaration.properties) {
        collectValidationChecks(
            types, owner, "$path.${property.name}",
            expression + (if (effectiveNullable) "?." else ".") + property.name,
            effectiveNullable, property.type, property.rules, active + type.name, sink,
        )
    }
}

private fun validateRuleTypes(owner: String, path: String, type: ValueType, rules: List<ValidationRule>) {
    val kind = typeKind(type)
    for (rule in rules) {
        val supported = when (rule.constraint) {
            ValidationConstraint.NotBlank,
            ValidationConstraint.NoControlCharacters,
            ValidationConstraint.Trimmed,
            ValidationConstraint.Matches -> kind == "String"
            ValidationConstraint.Length -> kind == "String" || kind in collectionTypes
            ValidationConstraint.Range -> kind in integerTypes
            ValidationConstraint.Size -> kind in collectionTypes
        }
        require(supported) { "$owner: @${rule.constraint.name} is not supported on ${type.render()} at $path" }
    }
}

internal fun ValidationRule.isVacuous(): Boolean = when (constraint) {
    ValidationConstraint.Length, ValidationConstraint.Size -> minimum <= 0 && maximum >= Int.MAX_VALUE
    ValidationConstraint.Range -> minimum <= Long.MIN_VALUE && maximum >= Long.MAX_VALUE
    else -> false
}

private fun typeKind(type: ValueType): String = when (type.name) {
    "kotlin.String" -> "String"
    "kotlin.Byte" -> "Byte"
    "kotlin.Short" -> "Short"
    "kotlin.Int" -> "Int"
    "kotlin.Long" -> "Long"
    "kotlin.collections.List" -> "List"
    "kotlin.collections.Set" -> "Set"
    else -> type.name
}

/** 将方法检查渲染为无反射的 RequestValidator 对象，并复用生成类型的三行类描述。 */
internal fun StringBuilder.appendValidator(method: Method, checks: List<ValidationCheck>) {
    val name = "${method.request}Validator"
    classDoc(name, "校验 ${method.route} 的请求字段与已引用契约类型中的约束，不依赖反射。")
    appendLine("internal object $name : RequestValidator {")
    val patterns = mutableListOf<String>()
    val body = mutableListOf<String>()
    var valueIndex = 0
    for (check in checks) {
        val value = "value${valueIndex++}"
        body += "val $value = ${check.expression}"
        val indent = if (check.nullable) {
            body += "if ($value != null) {"
            "    "
        } else ""
        for (rule in check.rules) {
            val condition = ruleCondition(rule, check.type, value) { pattern ->
                val patternName = "pattern${patterns.size}"
                patterns += pattern
                patternName
            }
            body += "${indent}if ($condition) violations.add(FieldViolation(${sourceString(check.path)}, ${sourceString(rule.constraint.code)}))"
        }
        if (check.validatable) {
            body += "${indent}collectValidatableViolations($value, ${sourceString(check.path)}, violations)"
        }
        if (check.nullable) body += "}"
    }
    for ((index, pattern) in patterns.withIndex()) appendLine("    private val pattern$index = Regex(${sourceString(pattern)})")
    if (patterns.isNotEmpty()) appendLine()
    appendLine("    override fun validate(input: Any?): List<FieldViolation> {")
    appendLine("        val request = input as? ${method.request} ?: return emptyList()")
    appendLine("        val violations = mutableListOf<FieldViolation>()")
    for (line in body) appendLine("        $line")
    appendLine("        return violations")
    appendLine("    }")
    appendLine("}")
}

private fun ruleCondition(
    rule: ValidationRule,
    type: ValueType,
    value: String,
    registerPattern: (String) -> String,
): String = when (rule.constraint) {
    ValidationConstraint.NotBlank -> "$value.isBlank()"
    ValidationConstraint.NoControlCharacters -> "$value.any { it.isISOControl() }"
    ValidationConstraint.Trimmed -> "$value != $value.trim()"
    ValidationConstraint.Matches -> "!${registerPattern(rule.pattern)}.matches($value)"
    ValidationConstraint.Range -> buildList {
        if (rule.minimum > Long.MIN_VALUE) add("$value.toLong() < ${rule.minimum}L")
        if (rule.maximum < Long.MAX_VALUE) add("$value.toLong() > ${rule.maximum}L")
    }.joinToString(" || ")
    ValidationConstraint.Length -> bounds(value, if (typeKind(type) == "String") "length" else "size", rule)
    ValidationConstraint.Size -> bounds(value, "size", rule)
}

private fun bounds(value: String, property: String, rule: ValidationRule): String = buildList {
    if (rule.minimum > 0) add("$value.$property < ${rule.minimum}")
    if (rule.maximum < Int.MAX_VALUE) add("$value.$property > ${rule.maximum}")
}.joinToString(" || ")

internal fun sourceString(value: String): String = buildString {
    append('"')
    for (character in value) {
        when (character) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '$' -> append("\\$")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (character < ' ') append("\\u" + character.code.toString(16).padStart(4, '0')) else append(character)
        }
    }
    append('"')
}
