package io.kotandem.codegen.generator

import java.io.File
import org.jetbrains.kotlin.cli.jvm.compiler.EnvironmentConfigFiles
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.com.intellij.psi.PsiErrorElement
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtAnnotationEntry
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProjectionKind
import org.jetbrains.kotlin.psi.KtPsiFactory
import org.jetbrains.kotlin.psi.KtSuperTypeEntry
import org.jetbrains.kotlin.psi.KtTypeAlias
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.KtUserType

/** 保存已检查的公开接口，生成期间不持有编译器资源。 */
internal data class Api(val packageName: String, val name: String, val methods: List<Method>) {
    val requestPackage = packageName.removeSuffix(".api") + ".request"
}

/** 将 Kotlin 方法签名、请求类型与共享协议策略对应起来。 */
internal data class Method(
    val name: String,
    val route: String,
    val params: List<Param>,
    val result: String,
    val streaming: Boolean,
    val readOnly: Boolean = false,
    val idempotent: Boolean = false,
    val anonymous: Boolean = false,
    val roles: List<String> = emptyList(),
    val permissions: List<String> = emptyList(),
    val resultType: ValueType = ValueType(result),
    val http: HttpSpec? = null,
    val responseCodec: String? = null,
    val roleGroups: List<Set<String>> = emptyList(),
    val permissionGroups: List<Set<String>> = emptyList(),
    val apiVersion: String? = null,
    val deprecatedSince: String? = null,
    val deprecatedReplacement: String? = null,
    val errorCodes: List<String> = emptyList(),
    val syncedQuery: SyncedQuerySpec? = null,
) {
    val request = name.replaceFirstChar { it.uppercaseChar() }
}

/** 编译期 `@SyncedQuery` 声明，描述离线同步实体名和缓存键参数。 */
internal data class SyncedQuerySpec(
    val entity: String,
    val keyParam: String?,
)

/** HTTP 动词与最终路径模板，路径已包含接口 Group 前缀。 */
internal data class HttpSpec(val verb: String, val path: String)

/** 生成器内部记录的参数绑定位置。 */
internal enum class BindingKind { PATH, QUERY, BODY }

/** 参数名同时是 JSON 字段名，类型在生成前按显式导入展开，并保留参数上的校验规则。 */
internal data class Param(
    val name: String,
    val type: String,
    val valueType: ValueType = ValueType(type),
    val rules: List<ValidationRule> = emptyList(),
    val binding: BindingKind? = null,
    val externalName: String = name,
)

private const val ANNOTATION = "io.kotandem.contract.codec.RpcMethod"
private const val SYNCED_QUERY_ANNOTATION = "io.kotandem.contract.codec.SyncedQuery"
private const val ERROR_CODES_ANNOTATION = "io.kotandem.contract.error.ErrorCodes"
private const val ROUTE_PACKAGE = "io.kotandem.contract.route"
private const val RESPONSE_PACKAGE = "io.kotandem.contract.response"
private val httpAnnotations = mapOf(
    "Get" to "GET",
    "Post" to "POST",
    "Put" to "PUT",
    "Patch" to "PATCH",
    "Delete" to "DELETE",
)
private val bindingAnnotations = mapOf(
    "Path" to BindingKind.PATH,
    "Query" to BindingKind.QUERY,
    "Body" to BindingKind.BODY,
)
private val responseAnnotations = mapOf(
    "ResponseFormat" to "$RESPONSE_PACKAGE.ResponseFormat",
    "StandardResponse" to "$RESPONSE_PACKAGE.StandardResponse",
    "RawResponse" to "$RESPONSE_PACKAGE.RawResponse",
)
internal const val STANDARD_RESPONSE_CODEC = "$RESPONSE_PACKAGE.StandardResponseCodec"
internal const val RAW_RESPONSE_CODEC = "$RESPONSE_PACKAGE.RawResponseCodec"
private val semanticAnnotations = mapOf(
    "ReadOnly" to "io.kotandem.contract.codec.ReadOnly",
    "Idempotent" to "io.kotandem.contract.codec.Idempotent",
    "Anonymous" to "io.kotandem.contract.codec.Anonymous",
    "RequireRole" to "io.kotandem.contract.authorization.RequireRole",
    "RequirePermission" to "io.kotandem.contract.authorization.RequirePermission",
)
private val permissionPattern = Regex("[A-Za-z][A-Za-z0-9_.:-]{0,63}")
private val businessErrorCodePattern = Regex("[a-z][a-z0-9_]{0,63}")
private val frameworkErrorCodes = setOf(
    "invalid_request", "unauthenticated", "forbidden", "not_found", "conflict",
    "payload_too_large", "unsupported_media_type", "rate_limited", "internal_error",
    "outcome_unknown", "deadline_exceeded", "overloaded", "service_unavailable",
    "unknown_error", "transport_error", "serialization_error", "invalid_delivery", "slow_consumer",
)
private val identifier = Regex("[a-z][A-Za-z0-9]*")
private val routeSegment = Regex("[a-z][a-z0-9_]*")
private val routePattern = Regex("[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)*")
private val pathParameter = Regex("[A-Za-z][A-Za-z0-9_]*")
internal val packagePattern = Regex("[a-z][a-z0-9]*(\\.[a-z][a-z0-9]*)+")
internal val builtins = setOf(
    "String", "Boolean", "Char", "Byte", "Short", "Int", "Long", "Float", "Double", "Unit",
    "ByteArray", "List", "Set", "Map",
)

/** 一次生成任务共享一个语法解析环境，解析结束后释放编译器资源。 */
@OptIn(org.jetbrains.kotlin.K1Deprecation::class, CompilerConfiguration.Internals::class)
internal fun <T> withKotlinParser(block: (KtPsiFactory) -> T): T {
    val disposable = Disposer.newDisposable()
    try {
        val environment = KotlinCoreEnvironment.createForProduction(
            disposable, CompilerConfiguration(), EnvironmentConfigFiles.JVM_CONFIG_FILES,
        )
        return block(KtPsiFactory(environment.project, false))
    } finally {
        Disposer.dispose(disposable)
    }
}

internal fun KtFile.explicitImports(source: String): Map<String, String> {
    val imports = mutableMapOf<String, String>()
    for (directive in importDirectives) {
        val path = directive.importedFqName?.asString()
        require(!directive.isAllUnder && directive.alias == null && path != null && path == directive.importedReference?.text) {
            "$source: use explicit imports without aliases"
        }
        require(imports.put(path.substringAfterLast('.'), path) == null) { "$source: ambiguous import $path" }
    }
    return imports
}

/** 解析共享接口声明，支持契约源根内的接口继承与非泛型顶层类型别名展开。 */
internal fun parseApi(
    qualifiedName: String,
    source: String,
    contractSources: File? = null,
): Api = withKotlinParser { parser ->
    val name = qualifiedName.substringAfterLast('.')
    val file = parser.createFile("$name.kt", source.replace("\r\n", "\n"))
    val error = PsiTreeUtil.findChildOfType(file, PsiErrorElement::class.java)
    require(error == null) { "$qualifiedName: ${error?.errorDescription}" }
    val pkg = file.packageFqName.asString()
    require(pkg.matches(packagePattern) && "$pkg.$name" == qualifiedName &&
        name.matches(Regex("[A-Z][A-Za-z0-9]*"))) { "Invalid RPC interface name: $qualifiedName" }
    val typeAliases = collectContractTypeAliases(file, contractSources, parser)
    val methods = parseApiMethods(
        qualifiedName = qualifiedName,
        file = file,
        contractSources = contractSources,
        parser = parser,
        typeAliases = typeAliases,
        visiting = linkedSetOf(),
    )
    require(methods.isNotEmpty()) {
        "$qualifiedName: expected a non-empty, non-generic interface"
    }
    val names = mutableSetOf<String>()
    val routes = mutableSetOf<String>()
    for (method in methods) {
        require(names.add(method.name)) { "$name: overloaded method ${method.name}" }
        require(routes.add(method.route)) { "$name: duplicate route ${method.route}" }
    }
    require(methods.all { it.http != null } || methods.none { it.http != null }) {
        "$name: cannot mix @RpcMethod and HTTP route methods"
    }
    val endpoints = methods.mapNotNull { it.http?.let { http -> http.verb to http.path } }
    require(endpoints.distinct().size == endpoints.size) { "$name: duplicate HTTP route" }
    Api(pkg, name, methods.sortedBy { it.route })
}

private fun parseApiMethods(
    qualifiedName: String,
    file: KtFile,
    contractSources: File?,
    parser: KtPsiFactory,
    typeAliases: Map<String, ValueType>,
    visiting: MutableSet<String>,
): List<Method> {
    require(visiting.add(qualifiedName)) { "Cyclic API inheritance: ${(visiting.toList() + qualifiedName).joinToString(" -> ")}" }
    try {
        val name = qualifiedName.substringAfterLast('.')
        val pkg = file.packageFqName.asString()
        val api = file.declarations.filterIsInstance<KtClass>().singleOrNull { it.name == name }
        require(api != null && api.isInterface() && !api.isSealed() && api.typeParameters.isEmpty()) {
            "$qualifiedName: expected a non-generic interface"
        }
        val imports = file.explicitImports(name)
        val settings = parseInterfaceSettings(api.annotationEntries, imports, name)
        val inheritedMethods = mutableListOf<Method>()
        for (entry in api.superTypeListEntries) {
            require(entry is KtSuperTypeEntry) { "$qualifiedName: unsupported supertype ${entry.text}" }
            val userType = entry.typeReference?.typeElement as? KtUserType
                ?: throw IllegalArgumentException("$qualifiedName: unsupported superinterface ${entry.text}")
            require(userType.qualifier == null && userType.typeArguments.isEmpty()) {
                "$qualifiedName: superinterface must be a non-generic explicitly imported or same-package interface"
            }
            val superShort = requireNotNull(userType.referencedName)
            val superFqcn = imports[superShort] ?: "$pkg.$superShort"
            val sameFileSuper = file.declarations.filterIsInstance<KtClass>().singleOrNull { it.name == superShort }
            val superFile = if (sameFileSuper != null && superFqcn == "$pkg.$superShort") {
                file
            } else {
                val root = requireNotNull(contractSources) {
                    "$qualifiedName: superinterface $superFqcn requires --contract-sources"
                }
                val candidate = File(root, "${superFqcn.replace('.', '/')}.kt")
                require(candidate.isFile) { "$qualifiedName: superinterface source not found: $superFqcn" }
                val parsed = parser.createFile(candidate.name, candidate.readText().replace("\r\n", "\n"))
                val syntax = PsiTreeUtil.findChildOfType(parsed, PsiErrorElement::class.java)
                require(syntax == null) { "$superFqcn: ${syntax?.errorDescription}" }
                parsed
            }
            inheritedMethods += parseApiMethods(
                qualifiedName = superFqcn,
                file = superFile,
                contractSources = contractSources,
                parser = parser,
                typeAliases = typeAliases,
                visiting = visiting,
            )
        }
        val ownMethods = api.declarations.map { declaration ->
            require(declaration is KtNamedFunction) { "$name: only RPC methods may be declared" }
            parseMethod(declaration, imports, settings, typeAliases)
        }
        return inheritedMethods + ownMethods
    } finally {
        visiting.remove(qualifiedName)
    }
}

private fun collectContractTypeAliases(
    primaryFile: KtFile,
    contractSources: File?,
    parser: KtPsiFactory,
): Map<String, ValueType> {
    val parsedFiles = mutableListOf(primaryFile)
    if (contractSources != null && contractSources.isDirectory) {
        val primaryPkg = primaryFile.packageFqName.asString()
        val files = contractSources.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .sortedBy { it.path }
            .toList()
        for (kt in files) {
            val parsed = parser.createFile(kt.name, kt.readText().replace("\r\n", "\n"))
            if (PsiTreeUtil.findChildOfType(parsed, PsiErrorElement::class.java) != null) continue
            if (parsed.packageFqName.asString() == primaryPkg && parsed.name == primaryFile.name) continue
            parsedFiles.add(parsed)
        }
    }
    val raw = linkedMapOf<String, Pair<KtTypeReference, Map<String, String>>>()
    val localShortByPkg = mutableMapOf<String, MutableSet<String>>()
    for (kt in parsedFiles) {
        val pkg = kt.packageFqName.asString()
        for (decl in kt.declarations) {
            if (decl is KtTypeAlias && decl.typeParameters.isEmpty() && decl.name != null) {
                localShortByPkg.getOrPut(pkg) { mutableSetOf() }.add(decl.name!!)
            } else if (decl is KtClass && decl.name != null) {
                localShortByPkg.getOrPut(pkg) { mutableSetOf() }.add(decl.name!!)
            }
        }
    }
    for (kt in parsedFiles) {
        val pkg = kt.packageFqName.asString()
        val imports = kt.importDirectives.mapNotNull { directive ->
            if (directive.isAllUnder || directive.alias != null) return@mapNotNull null
            val path = directive.importedFqName?.asString() ?: return@mapNotNull null
            path.substringAfterLast('.') to path
        }.toMap().toMutableMap()
        for (local in localShortByPkg[pkg].orEmpty()) imports.putIfAbsent(local, "$pkg.$local")
        for (alias in kt.declarations.filterIsInstance<KtTypeAlias>()) {
            val aliasName = alias.name ?: continue
            if (alias.typeParameters.isNotEmpty()) continue
            val target = alias.getTypeReference() ?: continue
            val fqcn = if (pkg.isNotEmpty()) "$pkg.$aliasName" else aliasName
            raw.putIfAbsent(fqcn, target to imports)
            if (kt === primaryFile) raw.putIfAbsent(aliasName, target to imports)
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

/** 接口上的分组和响应声明，方法解析时继承并在方法自身声明处覆盖。 */
private data class InterfaceSettings(
    val apiName: String,
    val group: String? = null,
    val rpcGroup: String? = null,
    val responseCodec: String? = null,
    val roles: List<String> = emptyList(),
    val permissions: List<String> = emptyList(),
    val apiVersion: String? = null,
    val errorCodes: List<String> = emptyList(),
)

private fun parseInterfaceSettings(
    entries: List<KtAnnotationEntry>,
    imports: Map<String, String>,
    context: String,
): InterfaceSettings {
    var group: String? = null
    var rpcGroup: String? = null
    for (entry in entries) {
        when (entry.shortName?.asString()) {
            "Group" -> {
                require(group == null) { "$context: duplicate @Group" }
                requireAnnotationImport(entry, "Group", "$ROUTE_PACKAGE.Group", imports, context)
                val path = literalAnnotationArgument(entry, "path", context)
                    ?: throw IllegalArgumentException("$context: @Group needs a path")
                require(
                    path.startsWith("/") && path.none { it == '?' || it == '#' || it.isWhitespace() || it == '{' || it == '}' },
                ) { "$context: @Group path must be an absolute literal prefix" }
                group = path.trimEnd('/')
            }
            "RpcGroup" -> {
                require(rpcGroup == null) { "$context: duplicate @RpcGroup" }
                requireAnnotationImport(entry, "RpcGroup", "$ROUTE_PACKAGE.RpcGroup", imports, context)
                val groupName = literalAnnotationArgument(entry, "name", context)
                    ?: throw IllegalArgumentException("$context: @RpcGroup needs a name")
                require(groupName.matches(routeSegment)) { "$context: invalid @RpcGroup name" }
                rpcGroup = groupName
            }
        }
    }
    val inherited = parseInheritedPermissions(entries, imports, context)
    return InterfaceSettings(
        context, group, rpcGroup, parseResponseCodec(entries, imports, context),
        inherited.first, inherited.second, parseApiVersion(entries, imports, context),
        parseErrorCodes(entries, imports, context),
    )
}

private fun parseInheritedPermissions(
    entries: List<KtAnnotationEntry>,
    imports: Map<String, String>,
    context: String,
): Pair<List<String>, List<String>> {
    var roles: List<String>? = null
    var permissions: List<String>? = null
    for (entry in entries) {
        when (entry.shortName?.asString()) {
            "RequireRole" -> {
                require(roles == null) { "$context: duplicate @RequireRole" }
                requireAnnotationImport(
                    entry, "RequireRole", "io.kotandem.contract.authorization.RequireRole", imports, context,
                )
                roles = entry.stringArguments().also {
                    require(it.isNotEmpty() && it.all(permissionPattern::matches)) { "Invalid @RequireRole" }
                }
            }
            "RequirePermission" -> {
                require(permissions == null) { "$context: duplicate @RequirePermission" }
                requireAnnotationImport(
                    entry, "RequirePermission", "io.kotandem.contract.authorization.RequirePermission",
                    imports, context,
                )
                permissions = entry.stringArguments().also {
                    require(it.isNotEmpty() && it.all(permissionPattern::matches)) { "Invalid @RequirePermission" }
                }
            }
        }
    }
    return (roles ?: emptyList()) to (permissions ?: emptyList())
}

private fun parseMethod(
    fn: KtNamedFunction,
    imports: Map<String, String>,
    settings: InterfaceSettings,
    typeAliases: Map<String, ValueType> = emptyMap(),
): Method {
    val name = fn.nameIdentifier?.text.orEmpty()
    val type = fn.typeReference?.typeElement as? KtUserType
    val streaming = type?.referencedName == "Flow" && imports["Flow"] == "kotlinx.coroutines.flow.Flow"
    if (streaming) require(!fn.hasModifier(KtTokens.SUSPEND_KEYWORD)) { "Streaming RPC returns a cold Flow without suspend" }
    require(name.matches(identifier) && (streaming || fn.hasModifier(KtTokens.SUSPEND_KEYWORD)) && !fn.hasBody() &&
        fn.receiverTypeReference == null && fn.contextParameters.isEmpty() && fn.typeParameters.isEmpty() &&
        fn.hasDeclaredReturnType()) {
        "$name: expected an abstract suspend function with an explicit return type and no receiver or generics"
    }
    val httpEntries = fn.annotationEntries.filter { it.shortName?.asString() in httpAnnotations }
    val rpcEntries = fn.annotationEntries.filter { it.shortName?.asString() == "RpcMethod" }
    require(httpEntries.size + rpcEntries.size == 1 && rpcEntries.size <= 1) {
        "$name: expected @RpcMethod or exactly one HTTP route annotation"
    }
    val httpEntry = httpEntries.singleOrNull()
    val rpcEntry = rpcEntries.singleOrNull()
    var http: HttpSpec? = null
    val route: String
    if (httpEntry != null) {
        val annotationName = httpEntry.shortName?.asString().orEmpty()
        val verb = httpAnnotations.getValue(annotationName)
        requireAnnotationImport(httpEntry, annotationName, "$ROUTE_PACKAGE.$annotationName", imports, name)
        require(settings.rpcGroup == null) { "$name: @RpcGroup cannot be combined with HTTP routes" }
        val path = literalAnnotationArgument(httpEntry, "path", name).orEmpty()
        require(path.isEmpty() || path.startsWith("/")) { "$name: HTTP path must start with /" }
        http = HttpSpec(verb, composeHttpPath(settings.group, path, name))
        route = derivedRoute(settings.apiName, fn.nameIdentifier?.text.orEmpty())
    } else {
        require(settings.group == null) { "$name: @Group requires HTTP route methods" }
        requireAnnotationImport(rpcEntry!!, "RpcMethod", ANNOTATION, imports, name)
        val literal = literalAnnotationArgument(rpcEntry, "name", name)
            ?: throw IllegalArgumentException("$name: expected @RpcMethod with a literal dotted route of up to 128 characters")
        route = if (settings.rpcGroup != null) {
            require(literal.matches(routeSegment)) { "$name: @RpcGroup requires a single-segment @RpcMethod name" }
            "${settings.rpcGroup}.$literal"
        } else {
            literal
        }
        require(route.matches(routePattern) && route.length <= 128) {
            "$name: expected @RpcMethod with a literal dotted route of up to 128 characters"
        }
    }
    val params = fn.valueParameters.map { param ->
        val field = param.nameIdentifier?.text.orEmpty()
        require(field.matches(identifier) && !param.isVarArg && !param.hasDefaultValue() &&
            param.annotationEntries.none { it.useSiteTarget != null }) { "$name: unsupported parameter $field" }
        val type = requireNotNull(parseValueType(param.typeReference, imports, typeAliases = typeAliases)) {
            "$name: expected a parameter type"
        }
        val bindingEntries = param.annotationEntries.filter { it.shortName?.asString() in bindingAnnotations }
        if (http == null) {
            require(bindingEntries.isEmpty()) { "$name: HTTP parameter annotations require an HTTP route" }
        }
        val binding = if (http == null) null else {
            require(bindingEntries.size == 1) { "$name: parameter $field needs exactly one @Path, @Query or @Body" }
            parseBinding(bindingEntries.single(), imports, field, "$name.$field")
        }
        val rules = parseValidationAnnotations(
            param.annotationEntries.filterNot { it.shortName?.asString() in bindingAnnotations },
            imports,
            "$name.$field",
            true,
        )
        Param(field, type.render(), type, rules, binding?.first, binding?.second ?: field)
    }
    require(params.distinctBy { it.name }.size == params.size) { "$name: duplicate parameter" }
    if (http != null) {
        require(!streaming) { "$name: HTTP routes do not support Flow subscriptions" }
        requireHttpBindings(http.path, params, name)
    }
    val resultType = if (streaming) {
        val element = type.typeArguments.singleOrNull()
        require(element != null && element.projectionKind == KtProjectionKind.NONE && type.qualifier == null &&
            fn.typeReference?.annotationEntries?.isEmpty() == true) { "Expected Flow<T>" }
        requireNotNull(parseValueType(element.typeReference, imports, typeAliases = typeAliases)) { "Expected Flow<T>" }
    } else requireNotNull(parseValueType(fn.typeReference, imports, typeAliases = typeAliases)) { "Expected a return type" }
    val result = resultType.render()
    val policy = parsePolicy(fn, imports)
    val responseCodec = parseResponseCodec(fn.annotationEntries, imports, name) ?: settings.responseCodec
    val apiVersion = parseApiVersion(fn.annotationEntries, imports, name) ?: settings.apiVersion
    val deprecated = parseDeprecatedApi(fn.annotationEntries, imports, name)
    val errorCodes = (settings.errorCodes + parseErrorCodes(fn.annotationEntries, imports, name)).distinct().sorted()
    val syncedQuery = parseSyncedQuery(fn.annotationEntries, imports, name, streaming, params)
    require(!streaming || responseCodec == null) { "$name: response format applies to unary calls only" }
    require(
        !(policy.anonymous && (
            policy.idempotent || policy.roles.isNotEmpty() || policy.permissions.isNotEmpty() ||
                settings.roles.isNotEmpty() || settings.permissions.isNotEmpty()
            )),
    ) {
        "$name: anonymous methods cannot require identity or idempotency"
    }
    return Method(
        name, route, params, result, streaming,
        readOnly = policy.readOnly,
        idempotent = policy.idempotent,
        anonymous = policy.anonymous,
        roles = policy.roles,
        permissions = policy.permissions,
        resultType = resultType,
        http = http,
        responseCodec = responseCodec,
        roleGroups = if (settings.roles.isEmpty()) emptyList() else listOf(settings.roles.toSet()),
        permissionGroups = if (settings.permissions.isEmpty()) emptyList() else listOf(settings.permissions.toSet()),
        apiVersion = apiVersion,
        deprecatedSince = deprecated?.first,
        deprecatedReplacement = deprecated?.second,
        errorCodes = errorCodes,
        syncedQuery = syncedQuery,
    )
}

private fun parseErrorCodes(
    entries: List<KtAnnotationEntry>,
    imports: Map<String, String>,
    context: String,
): List<String> {
    val selected = entries.filter { it.shortName?.asString() == "ErrorCodes" }
    require(selected.size <= 1) { "$context: duplicate @ErrorCodes" }
    val entry = selected.singleOrNull() ?: return emptyList()
    requireAnnotationImport(entry, "ErrorCodes", ERROR_CODES_ANNOTATION, imports, context)
    val codes = entry.stringArguments()
    for (code in codes) {
        require(businessErrorCodePattern.matches(code)) { "$context: invalid @ErrorCodes value '$code'" }
        require(code !in frameworkErrorCodes) { "$context: @ErrorCodes value '$code' conflicts with framework error code" }
    }
    return codes.distinct().sorted()
}

private fun parseApiVersion(entries: List<KtAnnotationEntry>, imports: Map<String, String>, context: String): String? {
    val selected = entries.filter { it.shortName?.asString() == "ApiVersion" }
    require(selected.size <= 1) { "$context: duplicate @ApiVersion" }
    val entry = selected.singleOrNull() ?: return null
    requireAnnotationImport(entry, "ApiVersion", "$ROUTE_PACKAGE.ApiVersion", imports, context)
    val value = literalAnnotationArgument(entry, "value", context)
        ?: throw IllegalArgumentException("$context: @ApiVersion needs a value")
    require(value.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,31}"))) { "$context: invalid @ApiVersion" }
    return value
}

private fun parseDeprecatedApi(
    entries: List<KtAnnotationEntry>,
    imports: Map<String, String>,
    context: String,
): Pair<String, String?>? {
    val selected = entries.filter { it.shortName?.asString() == "DeprecatedApi" }
    require(selected.size <= 1) { "$context: duplicate @DeprecatedApi" }
    val entry = selected.singleOrNull() ?: return null
    requireAnnotationImport(entry, "DeprecatedApi", "$ROUTE_PACKAGE.DeprecatedApi", imports, context)
    val arguments = parseNamedStringArguments(entry, setOf("since", "replacement"), context)
    val since = arguments["since"] ?: throw IllegalArgumentException("$context: @DeprecatedApi needs since")
    val replacement = arguments["replacement"]?.takeIf { it.isNotEmpty() }
    require(since.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,31}"))) { "$context: invalid @DeprecatedApi since" }
    require(replacement == null || Regex("[a-z][a-zA-Z0-9]*").matches(replacement)) {
        "$context: invalid @DeprecatedApi replacement"
    }
    return since to replacement
}

private fun parseNamedStringArguments(
    entry: KtAnnotationEntry,
    allowed: Set<String>,
    context: String,
): Map<String, String> = buildMap {
    for (argument in entry.valueArguments) {
        val name = argument.getArgumentName()?.asName?.asString()
            ?: throw IllegalArgumentException("$context: expected named string arguments")
        require(name in allowed && put(name, argumentString(argument, context)) == null) {
            "$context: invalid annotation argument: $name"
        }
    }
}

private fun argumentString(argument: org.jetbrains.kotlin.psi.ValueArgument, context: String): String {
    val text = argument.getArgumentExpression()?.text.orEmpty()
    val value = text.removeSurrounding("\"")
    require(text == "\"$value\"") { "$context: expected a string literal" }
    return value
}

private fun requireAnnotationImport(
    entry: KtAnnotationEntry,
    short: String,
    expected: String,
    imports: Map<String, String>,
    context: String,
) {
    require(entry.typeReference?.text == short && imports[short] == expected) {
        "$context: import @$short ($expected) explicitly"
    }
}

private fun literalAnnotationArgument(entry: KtAnnotationEntry, argumentName: String, context: String): String? {
    if (entry.valueArguments.isEmpty()) return null
    val argument = entry.valueArguments.singleOrNull()
        ?: throw IllegalArgumentException("$context: expected at most one string argument")
    val named = argument.getArgumentName()?.asName?.asString()
    require(named == null || named == argumentName) { "$context: expected the $argumentName argument" }
    val text = argument.getArgumentExpression()?.text.orEmpty()
    val value = text.removeSurrounding("\"")
    require(text == "\"$value\"") { "$context: expected a string literal" }
    return value
}

private fun parseResponseCodec(
    entries: List<KtAnnotationEntry>,
    imports: Map<String, String>,
    context: String,
): String? {
    val selected = entries.filter { it.shortName?.asString() in responseAnnotations }
    require(selected.size <= 1) { "$context: choose at most one response format annotation" }
    val entry = selected.singleOrNull() ?: return null
    val name = entry.shortName?.asString().orEmpty()
    requireAnnotationImport(entry, name, responseAnnotations.getValue(name), imports, context)
    return when (name) {
        "RawResponse" -> {
            requireNoArguments(entry)
            RAW_RESPONSE_CODEC
        }
        "StandardResponse" -> {
            requireNoArguments(entry)
            STANDARD_RESPONSE_CODEC
        }
        "ResponseFormat" -> {
            require(entry.valueArguments.size == 1) { "$context: @ResponseFormat needs one class literal" }
            val text = entry.valueArguments.single().getArgumentExpression()?.text.orEmpty()
            require(text.endsWith("::class")) { "$context: @ResponseFormat needs a class literal" }
            val type = text.removeSuffix("::class").trim()
            require(type.matches(Regex("[A-Za-z_][A-Za-z0-9_.]*"))) { "$context: invalid @ResponseFormat codec" }
            val qualified = if ('.' in type) type else imports[type]
            require(qualified != null) { "$context: import the @ResponseFormat codec explicitly" }
            qualified
        }
        else -> error("Unreachable response annotation")
    }
}

private fun parseBinding(
    entry: KtAnnotationEntry,
    imports: Map<String, String>,
    field: String,
    context: String,
): Pair<BindingKind, String> {
    val short = entry.shortName?.asString().orEmpty()
    requireAnnotationImport(entry, short, "$ROUTE_PACKAGE.$short", imports, context)
    val kind = bindingAnnotations.getValue(short)
    if (kind == BindingKind.BODY) {
        requireNoArguments(entry)
        return kind to field
    }
    val external = literalAnnotationArgument(entry, "name", context).orEmpty().ifEmpty { field }
    require(external.matches(pathParameter)) { "$context: invalid HTTP parameter name" }
    return kind to external
}

private val staticPathSegment = Regex("[A-Za-z0-9._~-]+")
private val pathPlaceholderSegment = Regex("\\{[A-Za-z][A-Za-z0-9_]*}")
private val pathPlaceholder = Regex("\\{([A-Za-z][A-Za-z0-9_]*)}")

private fun composeHttpPath(group: String?, path: String, context: String): String {
    val prefix = group?.trimEnd('/').orEmpty()
    val suffix = path.trimEnd('/')
    val joined = (prefix + suffix).ifEmpty { "/" }
    require(joined.startsWith("/")) { "$context: HTTP path must start with /" }
    if (joined != "/") {
        for (segment in joined.removePrefix("/").split('/')) {
            require(segment.matches(staticPathSegment) || segment.matches(pathPlaceholderSegment)) {
                "$context: unsupported HTTP path segment '$segment'"
            }
        }
    }
    return joined
}

private fun requireHttpBindings(path: String, params: List<Param>, context: String) {
    val placeholders = pathPlaceholder.findAll(path).map { it.groupValues[1] }.toList()
    val pathNames = params.filter { it.binding == BindingKind.PATH }.map { it.externalName }
    require(placeholders.distinct().size == placeholders.size) { "$context: duplicate HTTP path placeholder" }
    require(pathNames.distinct().size == pathNames.size) { "$context: duplicate @Path parameter name" }
    require(placeholders.toSet() == pathNames.toSet()) {
        "$context: HTTP path placeholders must match @Path parameters"
    }
    val queryNames = params.filter { it.binding == BindingKind.QUERY }.map { it.externalName }
    require(queryNames.distinct().size == queryNames.size) { "$context: duplicate @Query parameter name" }
    require(params.count { it.binding == BindingKind.BODY } <= 1) { "$context: only one @Body is allowed" }
}

/** 为 HTTP 声明派生不随 URL 改变的稳定过程标识，例如 UserApi.getUser -> user_api.get_user。 */
private fun derivedRoute(apiName: String, methodName: String): String {
    fun snake(value: String): String =
        value.replace(Regex("([a-z0-9])([A-Z])"), "$1_$2").lowercase()
    val stem = apiName.removeSuffix("Api").ifEmpty { apiName }
    return snake(stem) + "." + snake(methodName)
}

/** 一次方法解析得到的协议语义，生成阶段再展开为共享元数据。 */
private data class SemanticPolicy(
    val readOnly: Boolean = false,
    val idempotent: Boolean = false,
    val anonymous: Boolean = false,
    val roles: List<String> = emptyList(),
    val permissions: List<String> = emptyList(),
)

private fun parsePolicy(fn: KtNamedFunction, imports: Map<String, String>): SemanticPolicy {
    var readOnly = false
    var idempotent = false
    var anonymous = false
    var roles = emptyList<String>()
    var permissions = emptyList<String>()
    val seen = mutableSetOf<String>()
    for (entry in fn.annotationEntries) {
        val name = entry.shortName?.asString() ?: continue
        if (name == "RpcMethod" || name in httpAnnotations || name in responseAnnotations ||
            name == "ApiVersion" || name == "DeprecatedApi" || name == "ErrorCodes" || name == "SyncedQuery"
        ) continue
        val expected = semanticAnnotations[name] ?: throw IllegalArgumentException("Unsupported RPC annotation: $name")
        require(imports[name] == expected && entry.typeReference?.text == name) {
            "Expected explicitly imported @$name"
        }
        require(seen.add(name)) { "Duplicate @$name" }
        when (name) {
            "ReadOnly" -> {
                requireNoArguments(entry)
                readOnly = true
            }
            "Idempotent" -> {
                requireNoArguments(entry)
                idempotent = true
            }
            "Anonymous" -> {
                requireNoArguments(entry)
                anonymous = true
            }
            "RequireRole" -> roles = entry.stringArguments().also {
                require(it.isNotEmpty() && it.all(permissionPattern::matches)) { "Invalid @RequireRole" }
            }
            "RequirePermission" -> permissions = entry.stringArguments().also {
                require(it.isNotEmpty() && it.all(permissionPattern::matches)) { "Invalid @RequirePermission" }
            }
        }
    }
    return SemanticPolicy(readOnly, idempotent, anonymous, roles, permissions)
}

private fun requireNoArguments(entry: KtAnnotationEntry) {
    require(entry.valueArguments.isEmpty()) { "Expected no annotation arguments" }
}

private fun KtAnnotationEntry.stringArguments(): List<String> {
    require(valueArguments.isNotEmpty()) { "Expected at least one string argument" }
    return valueArguments.map { argument ->
        require(argument.getArgumentName() == null) { "Use positional string arguments" }
        val text = argument.getArgumentExpression()?.text.orEmpty()
        val value = text.removeSurrounding("\"")
        require(text == "\"$value\"" && value.length in 1..64 && value.all { it in '!'..'~' }) {
            "Expected a bounded literal string"
        }
        value
    }
}

private val syncedEntityPattern = Regex("[a-z][a-z0-9._-]{0,63}")

private fun parseSyncedQuery(
    entries: List<KtAnnotationEntry>,
    imports: Map<String, String>,
    context: String,
    streaming: Boolean,
    params: List<Param>,
): SyncedQuerySpec? {
    val matched = entries.filter { it.shortName?.asString() == "SyncedQuery" }
    if (matched.isEmpty()) return null
    require(matched.size == 1) { "$context: duplicate @SyncedQuery" }
    require(streaming) { "$context: @SyncedQuery requires a streaming Flow<T> method" }
    val entry = matched.single()
    requireAnnotationImport(entry, "SyncedQuery", SYNCED_QUERY_ANNOTATION, imports, context)
    var entity: String? = null
    var keyParam: String? = null
    for ((index, argument) in entry.valueArguments.withIndex()) {
        val argName = argument.getArgumentName()?.asName?.asString()
        val value = argumentString(argument, context)
        when {
            argName == "entity" || (argName == null && index == 0) -> {
                require(entity == null) { "$context: duplicate @SyncedQuery entity" }
                entity = value
            }
            argName == "keyParam" || (argName == null && index == 1) -> {
                require(keyParam == null) { "$context: duplicate @SyncedQuery keyParam" }
                keyParam = value
            }
            else -> throw IllegalArgumentException("$context: unsupported @SyncedQuery argument: $argName")
        }
    }
    val resolvedEntity = requireNotNull(entity) { "$context: @SyncedQuery requires an entity literal" }
    require(syncedEntityPattern.matches(resolvedEntity)) { "$context: invalid @SyncedQuery entity '$resolvedEntity'" }
    val resolvedKeyParam = when {
        !keyParam.isNullOrEmpty() -> {
            require(params.any { it.name == keyParam }) {
                "$context: @SyncedQuery keyParam '$keyParam' does not match any method parameter"
            }
            keyParam
        }
        params.size == 1 -> params.single().name
        params.isEmpty() -> null
        else -> throw IllegalArgumentException("$context: @SyncedQuery with multiple parameters requires explicit keyParam")
    }
    return SyncedQuerySpec(entity = resolvedEntity, keyParam = resolvedKeyParam)
}

internal fun renderType(
    reference: KtTypeReference?,
    imports: Map<String, String>,
    typeAliases: Map<String, ValueType> = emptyMap(),
): String {
    require(reference != null && reference.annotationEntries.isEmpty()) { "Expected an unannotated type" }
    return requireNotNull(parseValueType(reference, imports, typeAliases = typeAliases)).render()
}
