package io.kotandem.cli.project

private const val SWIFT_STANDARD_RESPONSE_CODEC = "io.kotandem.contract.response.StandardResponseCodec"

/** 为生成的 Swift 客户端追加 URLSession 传输、路由元数据、适配器和统一客户端入口。 */
internal fun appendSwiftTransport(text: StringBuilder, manifest: ContractManifest, names: SdkNames) {
    fun line(value: String = "") {
        text.append(value).append('\n')
    }

    line()
    line("/// One field violation returned by a KoTandem HTTP JSON endpoint.")
    line("public struct KotandemFieldViolation: Codable, Equatable, Sendable {")
    line("    public let field: String")
    line("    public let code: String")
    line("    public init(field: String, code: String) {")
    line("        self.field = field")
    line("        self.code = code")
    line("    }")
    line("}")
    line()
    line("/// Stable framework error codes emitted by KoTandem servers and transports.")
    line("public enum KotandemErrorCode: String, CaseIterable, Sendable {")
    line("    case invalidRequest = \"invalid_request\"")
    line("    case unauthenticated = \"unauthenticated\"")
    line("    case forbidden = \"forbidden\"")
    line("    case notFound = \"not_found\"")
    line("    case conflict = \"conflict\"")
    line("    case rateLimited = \"rate_limited\"")
    line("    case overloaded = \"overloaded\"")
    line("    case serviceUnavailable = \"service_unavailable\"")
    line("    case deadlineExceeded = \"deadline_exceeded\"")
    line("    case outcomeUnknown = \"outcome_unknown\"")
    line("    case internalError = \"internal_error\"")
    line("    case payloadTooLarge = \"payload_too_large\"")
    line("    case unsupportedMediaType = \"unsupported_media_type\"")
    line("    case transportError = \"transport_error\"")
    line("    case serializationError = \"serialization_error\"")
    line("    case invalidDelivery = \"invalid_delivery\"")
    line("    case slowConsumer = \"slow_consumer\"")
    line("    case unknownError = \"unknown_error\"")
    line("}")
    val businessErrorCodes = manifest.apis.flatMap { it.methods }.flatMap { it.errorCodes }.distinct().sorted()
    if (businessErrorCodes.isNotEmpty()) {
        line()
        line("/// Declared application BusinessError codes from the KoTandem contract manifest.")
        line("public enum KotandemBusinessErrorCode: String, CaseIterable, Sendable {")
        val caseNames = swiftCamelCaseNames(businessErrorCodes, "KotandemBusinessErrorCode")
        for ((index, code) in businessErrorCodes.withIndex()) {
            line("    case ${caseNames[index]} = ${swiftStringLiteral(code)}")
        }
        line("}")
    }
    line()
    line("/// Stable transport error with a public code and optional HTTP status/field violations.")
    line("public struct KotandemSDKError: Error, Equatable, Sendable {")
    line("    public let code: String")
    line("    public let status: Int?")
    line("    public let fields: [KotandemFieldViolation]")
    line("    public init(code: String, status: Int? = nil, fields: [KotandemFieldViolation] = []) {")
    line("        self.code = code")
    line("        self.status = status")
    line("        self.fields = fields")
    line("    }")
    line("    /// True when the error code represents an application BusinessError rather than a framework error.")
    line("    public var isBusinessError: Bool { KotandemErrorCode(rawValue: code) == nil }")
    if (businessErrorCodes.isNotEmpty()) {
        line("    /// Typed business error code when this error matches a contract-declared BusinessError.")
        line("    public var businessErrorCode: KotandemBusinessErrorCode? { KotandemBusinessErrorCode(rawValue: code) }")
    }
    line("    /// Match a framework error code.")
    line("    public func matches(_ expected: KotandemErrorCode) -> Bool { code == expected.rawValue }")
    if (businessErrorCodes.isNotEmpty()) {
        line("    /// Match a contract-declared application BusinessError code.")
        line("    public func matches(_ expected: KotandemBusinessErrorCode) -> Bool { code == expected.rawValue }")
    }
    line("    /// Match an application BusinessError code.")
    line("    public func matches(_ expected: String) -> Bool { code == expected }")
    line("}")
    line()
    line("private struct KotandemRawError: Decodable {")
    line("    let code: String?")
    line("    let message: String?")
    line("    let fields: [KotandemFieldViolation]?")
    line("}")
    line()
    line("private struct KotandemStandardEnvelope<Payload: Decodable>: Decodable {")
    line("    let code: Int")
    line("    let message: String?")
    line("    let data: Payload?")
    line("    let fields: [KotandemFieldViolation]?")
    line("}")
    line()
    line("private struct KotandemDeliveryEnvelope<Element: Decodable>: Decodable {")
    line("    let error: String?")
    line("    let revision: Int64?")
    line("    let snapshot: Bool?")
    line("    let value: Element?")
    line("}")
    line()
    line("private struct KotandemRouteInfo: Sendable {")
    line("    let method: String")
    line("    let path: String")
    line("    let http: Bool")
    line("    let wholeBody: Bool")
    line("    let bodyField: String?")
    line("    let pathFields: [(String, String)]")
    line("    let queryFields: [(String, String)]")
    line("    let standardResponse: Bool")
    line("    let streaming: Bool")
    line("}")
    line()
    line("private let kotandemRouteInfo: [String: KotandemRouteInfo] = [")
    for (method in manifest.apis.flatMap { it.methods }.sortedBy { it.route }) {
        val requestName = names.requests.getValue(method.route)
        val parameters = method.parameters.sortedBy { it.name }
        val propertyNames = swiftPropertyNames(parameters.map { it.name }, requestName)
        val bound = parameters.mapIndexed { index, parameter ->
            Triple(parameter, propertyNames[index], parameter.binding?.lowercase())
        }
        val pathFields = bound.filter { it.third == "path" }.joinToString(", ") {
            "(${swiftStringLiteral(it.second)}, ${swiftStringLiteral(it.first.externalName ?: it.first.name)})"
        }
        val queryFields = bound.filter { it.third == "query" }.joinToString(", ") {
            "(${swiftStringLiteral(it.second)}, ${swiftStringLiteral(it.first.externalName ?: it.first.name)})"
        }
        val bodyField = bound.firstOrNull { it.third == "body" }?.second
        val path = when {
            method.streaming -> "/events/${method.route}"
            method.httpMethod != null -> method.httpPath ?: "/"
            else -> "/rpc/${method.route}"
        }
        line(
            "    ${swiftStringLiteral(method.route)}: KotandemRouteInfo(" +
                "method: ${swiftStringLiteral(if (method.streaming) "GET" else (method.httpMethod ?: "POST").uppercase())}, " +
                "path: ${swiftStringLiteral(path)}, " +
                "http: ${method.httpMethod != null}, " +
                "wholeBody: ${method.httpMethod == null && !method.streaming}, " +
                "bodyField: ${bodyField?.let(::swiftStringLiteral) ?: "nil"}, " +
                "pathFields: [$pathFields], queryFields: [$queryFields], " +
                "standardResponse: ${method.response == SWIFT_STANDARD_RESPONSE_CODEC}, " +
                "streaming: ${method.streaming}),",
        )
    }
    line("]")
    line()
    line("/// Options for the generated URLSession transport.")
    line("public struct KotandemURLSessionTransportOptions: Sendable {")
    line("    public var baseURL: URL")
    line("    public var token: String?")
    line("    public var routePrefix: String")
    line("    public var useWebSocket = false")
    line("    public var reconnect = false")
    line("    public var maxReconnectAttempts = 5")
    line("    public var reconnectInitialDelayMillis: UInt64 = 250")
    line("    public var reconnectMaxDelayMillis: UInt64 = 5_000")
    line("    public var headers: [String: String]")
    line("    public init(baseURL: URL, token: String? = nil, routePrefix: String = \"\", headers: [String: String] = [:]) {")
    line("        self.baseURL = baseURL")
    line("        self.token = token")
    line("        self.routePrefix = routePrefix")
    line("        self.headers = headers")
    line("    }")
    line("}")
    line()
    line("private func kotandemString(_ value: Any?) -> String? {")
    line("    guard let value = value, !(value is NSNull) else { return nil }")
    line("    if let text = value as? String { return text }")
    line("    if let number = value as? NSNumber { return number.stringValue }")
    line("    return String(describing: value)")
    line("}")
    line()
    line("private func kotandemPathComponent(_ value: String) -> String {")
    line("    let allowed = CharacterSet(charactersIn: \"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~\")")
    line("    return value.addingPercentEncoding(withAllowedCharacters: allowed) ?? value")
    line("}")
    line()
    line("private func kotandemError(status: Int?, data: Data) -> KotandemSDKError {")
    line("    if let raw = try? JSONDecoder().decode(KotandemRawError.self, from: data) {")
    line("        let code = raw.code ?? raw.message ?? \"unknown_error\"")
    line("        return KotandemSDKError(code: code, status: status, fields: raw.fields ?? [])")
    line("    }")
    line("    return KotandemSDKError(code: \"unknown_error\", status: status)")
    line("}")
    line()
    line("/// URLSession transport for unary RPC/HTTP calls and SSE subscriptions.")
    line("public final class KotandemURLSessionTransport: KotandemTransport, @unchecked Sendable {")
    line("    private let options: KotandemURLSessionTransportOptions")
    line("    private let session: URLSession")
    line("    public init(options: KotandemURLSessionTransportOptions, session: URLSession = .shared) {")
    line("        self.options = options")
    line("        self.session = session")
    line("    }")
    line()
    line("    private func urlRequest(info: KotandemRouteInfo, object: [String: Any]) throws -> URLRequest {")
    line("        var path = info.path")
    line("        for (field, external) in info.pathFields {")
    line("            let value = kotandemString(object[field]) ?? \"\"")
    line("            path = path.replacingOccurrences(of: \"{\" + external + \"}\", with: kotandemPathComponent(value))")
    line("        }")
    line("        if info.http && !options.routePrefix.isEmpty {")
    line("            let prefix = options.routePrefix")
    line("            let trimmed = prefix.hasSuffix(\"/\") ? String(prefix.dropLast()) : prefix")
    line("            if !trimmed.isEmpty { path = (trimmed.hasPrefix(\"/\") ? trimmed : \"/\" + trimmed) + (path.hasPrefix(\"/\") ? path : \"/\" + path) }")
    line("        }")
    line("        var base = options.baseURL.absoluteString")
    line("        while base.hasSuffix(\"/\") { base.removeLast() }")
    line("        guard var components = URLComponents(string: base + (path.hasPrefix(\"/\") ? path : \"/\" + path)) else {")
    line("            throw KotandemSDKError(code: \"invalid_url\")")
    line("        }")
    line("        var query = components.queryItems ?? []")
    line("        for (field, external) in info.queryFields {")
    line("            if let values = object[field] as? [Any] {")
    line("                for value in values { if let text = kotandemString(value) { query.append(URLQueryItem(name: external, value: text)) } }")
    line("            } else if let text = kotandemString(object[field]) {")
    line("                query.append(URLQueryItem(name: external, value: text))")
    line("            }")
    line("        }")
    line("        if !query.isEmpty { components.queryItems = query }")
    line("        guard let url = components.url else { throw KotandemSDKError(code: \"invalid_url\") }")
    line("        var request = URLRequest(url: url)")
    line("        for (name, value) in options.headers { request.setValue(value, forHTTPHeaderField: name) }")
    line("        if let token = options.token { request.setValue(\"Bearer \" + token, forHTTPHeaderField: \"Authorization\") }")
    line("        return request")
    line("    }")
    line()
    line("    public func call<Request: Encodable, Response: Decodable>(route: String, request: Request) async throws -> Response {")
    line("        guard let info = kotandemRouteInfo[route], !info.streaming else { throw KotandemSDKError(code: \"unknown_route\") }")
    line("        let encoded = try JSONEncoder().encode(request)")
    line("        let object = (try? JSONSerialization.jsonObject(with: encoded)) as? [String: Any] ?? [:]")
    line("        var urlRequest = try urlRequest(info: info, object: object)")
    line("        urlRequest.httpMethod = info.method")
    line("        if info.wholeBody {")
    line("            urlRequest.httpBody = encoded")
    line("            urlRequest.setValue(\"application/json\", forHTTPHeaderField: \"Content-Type\")")
    line("        } else if let field = info.bodyField, let value = object[field], !(value is NSNull) {")
    line("            urlRequest.httpBody = try JSONSerialization.data(withJSONObject: value, options: [])")
    line("            urlRequest.setValue(\"application/json\", forHTTPHeaderField: \"Content-Type\")")
    line("        }")
    line("        let (data, response) = try await session.data(for: urlRequest)")
    line("        guard let http = response as? HTTPURLResponse else { throw KotandemSDKError(code: \"transport_error\") }")
    line("        if !(200..<300).contains(http.statusCode) { throw kotandemError(status: http.statusCode, data: data) }")
    line("        if info.standardResponse {")
    line("            let envelope = try JSONDecoder().decode(KotandemStandardEnvelope<Response>.self, from: data)")
    line("            if envelope.code != 0 {")
    line("                throw KotandemSDKError(code: envelope.message ?? \"unknown_error\", status: http.statusCode, fields: envelope.fields ?? [])")
    line("            }")
    line("            guard let payload = envelope.data else { throw KotandemSDKError(code: \"serialization_error\", status: http.statusCode) }")
    line("            return payload")
    line("        }")
    line("        return try JSONDecoder().decode(Response.self, from: data)")
    line("    }")
    line()
    line("    public func stream<Request: Encodable, Element: Decodable>(route: String, request: Request) -> AsyncThrowingStream<Element, Error> {")
    line("        AsyncThrowingStream(bufferingPolicy: options.useWebSocket ? .bufferingOldest(64) : .unbounded) { continuation in")
    line("            let task = Task {")
    line("                do {")
    line("                    guard let info = kotandemRouteInfo[route], info.streaming else { throw KotandemSDKError(code: \"unknown_route\") }")
    line("                    let encoded = try JSONEncoder().encode(request)")
    line("                    let object = (try? JSONSerialization.jsonObject(with: encoded)) as? [String: Any] ?? [:]")
    line("""
                    if self.options.useWebSocket {
                        guard let token = self.options.token, !token.isEmpty else { throw KotandemSDKError(code: "unauthenticated") }
                        let endpoint = self.options.baseURL.appendingPathComponent("sync").appendingPathComponent(route)
                        guard var parts = URLComponents(url: endpoint, resolvingAgainstBaseURL: false),
                              parts.scheme == "https" || parts.scheme == "http" else { throw KotandemSDKError(code: "invalid_url") }
                        parts.scheme = parts.scheme == "https" ? "wss" : "ws"
                        guard let url = parts.url else { throw KotandemSDKError(code: "invalid_url") }
                        var revision: Int64?
                        var attempt = 0
                        while !Task.isCancelled {
                            var handshake = URLRequest(url: url)
                            for (key, value) in self.options.headers { handshake.setValue(value, forHTTPHeaderField: key) }
                            let socket = self.session.webSocketTask(with: handshake)
                            socket.maximumMessageSize = 1_048_576
                            socket.resume()
                            do {
                                try await withTaskCancellationHandler(operation: {
                                    var payloadObject: [String: Any] = ["token": token, "input": object]
                                    if let cursor = revision { payloadObject["after"] = NSNumber(value: cursor) }
                                    let start = try JSONSerialization.data(withJSONObject: payloadObject)
                                    try await socket.send(.string(String(decoding: start, as: UTF8.self)))
                                    while !Task.isCancelled {
                                        guard case .string(let payload) = try await socket.receive() else {
                                            throw KotandemSDKError(code: "invalid_delivery")
                                        }
                                        let frame = try JSONDecoder().decode(KotandemDeliveryEnvelope<Element>.self, from: Data(payload.utf8))
                                        if let error = frame.error { throw KotandemSDKError(code: error) }
                                        attempt = 0
                                        if let next = frame.revision {
                                            guard let value = frame.value, next >= 0,
                                                  frame.snapshot == true || (next > 0 && revision == next - 1)
                                            else { throw KotandemSDKError(code: "invalid_delivery") }
                                            revision = next
                                            switch continuation.yield(value) {
                                            case .terminated: return
                                            case .enqueued: break
                                            case .dropped: throw KotandemSDKError(code: "slow_consumer")
                                            @unknown default: throw KotandemSDKError(code: "invalid_delivery")
                                            }
                                            try await socket.send(.string("{\"revision\":" + String(next) + "}"))
                                        } else {
                                            guard frame.value == nil && frame.snapshot != true else { throw KotandemSDKError(code: "invalid_delivery") }
                                            try await socket.send(.string("{}"))
                                        }
                                    }
                                }, onCancel: { socket.cancel(with: .goingAway, reason: nil) })
                                socket.cancel(with: .goingAway, reason: nil)
                                continuation.finish()
                                return
                            } catch {
                                socket.cancel(with: .goingAway, reason: nil)
                                if error is KotandemSDKError || error is CancellationError || Task.isCancelled {
                                    throw error
                                }
                                if !self.options.reconnect || attempt >= self.options.maxReconnectAttempts {
                                    throw error
                                }
                                let shift = UInt64(min(attempt, 20))
                                let delayMillis = min(self.options.reconnectMaxDelayMillis, self.options.reconnectInitialDelayMillis << shift)
                                attempt += 1
                                try await Task.sleep(nanoseconds: delayMillis * 1_000_000)
                            }
                        }
                        continuation.finish()
                        return
                    }
    """.trimEnd())
    line("                    var urlRequest = try self.urlRequest(info: info, object: object)")
    line("                    urlRequest.httpMethod = \"GET\"")
    line("                    urlRequest.setValue(\"text/event-stream\", forHTTPHeaderField: \"Accept\")")
    line("                    if let url = urlRequest.url, var components = URLComponents(url: url, resolvingAgainstBaseURL: false) {")
    line("                        var query = components.queryItems ?? []")
    line("                        query.append(URLQueryItem(name: \"input\", value: String(data: encoded, encoding: .utf8) ?? \"null\"))")
    line("                        components.queryItems = query")
    line("                        urlRequest.url = components.url")
    line("                    }")
    line("                    let (bytes, response) = try await self.session.bytes(for: urlRequest)")
    line("                    guard let http = response as? HTTPURLResponse else { throw KotandemSDKError(code: \"transport_error\") }")
    line("                    if !(200..<300).contains(http.statusCode) {")
    line("                        var data = Data()")
    line("                        for try await byte in bytes { data.append(byte) }")
    line("                        throw kotandemError(status: http.statusCode, data: data)")
    line("                    }")
    line("                    var eventName = \"message\"")
    line("                    var dataLines: [String] = []")
    line("                    func flush() throws {")
    line("                        let payload = dataLines.joined(separator: \"\\n\")")
    line("                        let name = eventName")
    line("                        eventName = \"message\"")
    line("                        dataLines.removeAll()")
    line("                        if name == \"error\" {")
    line("                            let error = kotandemError(status: nil, data: Data(payload.utf8))")
    line("                            throw KotandemSDKError(code: error.code, status: nil, fields: error.fields)")
    line("                        }")
    line("                        if name == \"delivery\" && !payload.isEmpty {")
    line("                            let frame = try JSONDecoder().decode(KotandemDeliveryEnvelope<Element>.self, from: Data(payload.utf8))")
    line("                            if let error = frame.error { throw KotandemSDKError(code: error) }")
    line("                            if let value = frame.value { continuation.yield(value) }")
    line("                        }")
    line("                    }")
    line("                    for try await line in bytes.lines {")
    line("                        if line.isEmpty { try flush(); continue }")
    line("                        if line.hasPrefix(\":\") { continue }")
    line("                        let colon = line.firstIndex(of: \":\")")
    line("                        let name = colon.map { index in String(line[line.startIndex..<index]) } ?? line")
    line("                        var value = colon.map { String(line[line.index(after: $0)..<line.endIndex]) } ?? \"\"")
    line("                        if value.hasPrefix(\" \") { value.removeFirst() }")
    line("                        if name == \"event\" { eventName = value } else if name == \"data\" { dataLines.append(value) }")
    line("                    }")
    line("                    try flush()")
    line("                    continuation.finish()")
    line("                } catch {")
    line("                    continuation.finish(throwing: error)")
    line("                }")
    line("            }")
    line("            continuation.onTermination = { _ in task.cancel() }")
    line("        }")
    line("    }")
    line("}")
    line()
    line("/// Unified entry point for the generated adapters and URLSession transport.")
    line("public final class KotandemClient {")
    line("    public let transport: any KotandemTransport")
    line("    public init(transport: any KotandemTransport) { self.transport = transport }")
    line("    public convenience init(options: KotandemURLSessionTransportOptions) {")
    line("        self.init(transport: KotandemURLSessionTransport(options: options))")
    line("    }")
    line("    public convenience init(baseURL: URL, token: String? = nil, routePrefix: String = \"\", headers: [String: String] = [:]) {")
    line("        self.init(options: KotandemURLSessionTransportOptions(baseURL: baseURL, token: token, routePrefix: routePrefix, headers: headers))")
    line("    }")
    line("}")
    line()

    val adapterNames = mutableMapOf<String, String>()
    val used = mutableSetOf<String>()
    used += names.types.values
    used += names.clients.values
    used += names.factories.values
    used += names.requests.values
    for (api in manifest.apis.sortedBy { it.name }) {
        var candidate = names.clients.getValue(api.name) + "Adapter"
        while (candidate in used) candidate += "2"
        used += candidate
        adapterNames[api.name] = candidate
        line("/// Generated adapter for `${api.name}` over any KotandemTransport.")
        line("public final class $candidate: ${names.clients.getValue(api.name)} {")
        line("    private let transport: any KotandemTransport")
        line("    public init(transport: any KotandemTransport) { self.transport = transport }")
        for (method in api.methods.sortedBy { it.route }) {
            val request = names.requests.getValue(method.route)
            val result = swiftType(method.returns, names)
            val camel = swiftCallableName(method.method)
            if (method.streaming) {
                line("    public func $camel(request: $request) async throws -> AsyncThrowingStream<$result, Error> {")
                line("        transport.stream(route: ${swiftStringLiteral(method.route)}, request: request)")
                line("    }")
            } else {
                line("    public func $camel(request: $request) async throws -> $result {")
                line("        try await transport.call(route: ${swiftStringLiteral(method.route)}, request: request)")
                line("    }")
            }
        }
        line("}")
        line()
    }

    line("public extension KotandemClient {")
    val usedProperties = mutableSetOf<String>()
    for (api in manifest.apis.sortedBy { it.name }) {
        val base = names.clients.getValue(api.name).removeSuffix("Client").replaceFirstChar { it.lowercase() }
        var property = base.ifEmpty { "api" }
        while (property in usedProperties) property += "2"
        usedProperties += property
        line("    var $property: ${adapterNames.getValue(api.name)} { ${adapterNames.getValue(api.name)}(transport: transport) }")
    }
    line("}")
}
