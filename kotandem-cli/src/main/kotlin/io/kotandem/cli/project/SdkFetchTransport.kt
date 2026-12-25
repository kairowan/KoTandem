package io.kotandem.cli.project

private const val TS_STANDARD_RESPONSE_CODEC = "io.kotandem.contract.response.StandardResponseCodec"

/** 为生成的 TypeScript 客户端追加 fetch/SSE 传输实现和路由元数据。 */
internal fun appendTypeScriptFetchTransport(text: StringBuilder, manifest: ContractManifest) {
    text.appendLine()
    text.appendLine("/** Options for automatic WebSocket subscription reconnect with cursor resume. */")
    text.appendLine("export interface KotandemReconnectOptions {")
    text.appendLine("    readonly maxAttempts?: number;")
    text.appendLine("    readonly initialDelayMs?: number;")
    text.appendLine("    readonly maxDelayMs?: number;")
    text.appendLine("}")
    text.appendLine()
    text.appendLine("/** Options for the generated fetch transport. */")
    text.appendLine("export interface KotandemFetchTransportOptions {")
    text.appendLine("    readonly baseUrl: string;")
    text.appendLine("    readonly webSocket?: (url: string) => WebSocket;")
    text.appendLine("    readonly reconnect?: boolean | KotandemReconnectOptions;")
    text.appendLine("    readonly fetch?: typeof fetch;")
    text.appendLine("    readonly token?: string | (() => string | null | undefined | Promise<string | null | undefined>);")
    text.appendLine("    readonly routePrefix?: string;")
    text.appendLine("    readonly headers?: Readonly<Record<string, string>>;")
    text.appendLine("}")
    text.appendLine()
    text.appendLine("/** Framework-level error codes emitted by KoTandem transports and servers. */")
    text.appendLine(
        "export type KotandemFrameworkErrorCode = \"invalid_request\" | \"unauthenticated\" | \"forbidden\" | " +
            "\"not_found\" | \"conflict\" | \"rate_limited\" | \"overloaded\" | \"service_unavailable\" | " +
            "\"deadline_exceeded\" | \"outcome_unknown\" | \"internal_error\" | \"payload_too_large\" | " +
            "\"unsupported_media_type\" | \"transport_error\" | \"serialization_error\" | \"invalid_delivery\" | " +
            "\"slow_consumer\" | \"unknown_error\";",
    )
    text.appendLine()
    val businessErrorCodes = manifest.apis.flatMap { it.methods }.flatMap { it.errorCodes }.distinct().sorted()
    if (businessErrorCodes.isNotEmpty()) {
        text.appendLine("/** Declared application BusinessError codes from the KoTandem contract manifest. */")
        text.appendLine("export const KotandemBusinessErrorCodes = {")
        for (code in businessErrorCodes) {
            text.appendLine("    ${code.uppercase()}: ${tsStringLiteral(code)},")
        }
        text.appendLine("} as const;")
        text.appendLine()
        text.appendLine("/** Union of all declared application BusinessError codes. */")
        text.appendLine("export type KotandemBusinessErrorCode = (typeof KotandemBusinessErrorCodes)[keyof typeof KotandemBusinessErrorCodes];")
        text.appendLine()
        text.appendLine("/** Union of KoTandem framework and declared application error codes. */")
        text.appendLine("export type KotandemErrorCode = KotandemFrameworkErrorCode | KotandemBusinessErrorCode;")
    } else {
        text.appendLine("/** Union of KoTandem framework error codes. */")
        text.appendLine("export type KotandemErrorCode = KotandemFrameworkErrorCode;")
    }
    text.appendLine()
    text.appendLine("const kotandemFrameworkErrorCodes: ReadonlySet<string> = new Set([")
    text.appendLine(
        "    \"invalid_request\", \"unauthenticated\", \"forbidden\", \"not_found\", \"conflict\", " +
            "\"rate_limited\", \"overloaded\", \"service_unavailable\", \"deadline_exceeded\", \"outcome_unknown\", " +
            "\"internal_error\", \"payload_too_large\", \"unsupported_media_type\", \"transport_error\", " +
            "\"serialization_error\", \"invalid_delivery\", \"slow_consumer\", \"unknown_error\",",
    )
    text.appendLine("]);")
    text.appendLine()
    text.appendLine("/** Stable HTTP/transport error emitted by the generated fetch transport. */")
    text.appendLine("export class KotandemHttpError extends Error {")
    text.appendLine("    readonly code: string;")
    text.appendLine("    readonly status: number | null;")
    text.appendLine("    readonly fields: ReadonlyArray<{ field: string; code: string }>;")
    text.appendLine("    constructor(code: string, status: number | null = null, fields: ReadonlyArray<{ field: string; code: string }> = []) {")
    text.appendLine("        super(code);")
    text.appendLine("        this.name = \"KotandemHttpError\";")
    text.appendLine("        this.code = code;")
    text.appendLine("        this.status = status;")
    text.appendLine("        this.fields = fields;")
    text.appendLine("    }")
    text.appendLine("    /** True when the error code belongs to an application BusinessError rather than a framework error. */")
    text.appendLine("    get isBusinessError(): boolean {")
    text.appendLine("        return !kotandemFrameworkErrorCodes.has(this.code);")
    text.appendLine("    }")
    text.appendLine("    /** Match a specific framework or application BusinessError code. */")
    text.appendLine("    isCode(expected: KotandemErrorCode | (string & {})): boolean {")
    text.appendLine("        return this.code === expected;")
    text.appendLine("    }")
    text.appendLine("}")
    text.appendLine()
    text.appendLine("/** Type guard for catching KoTandem transport and BusinessError failures cleanly. */")
    text.appendLine("export function isKotandemError(error: unknown, code?: KotandemErrorCode | (string & {})): error is KotandemHttpError {")
    text.appendLine("    return error instanceof KotandemHttpError && (code === undefined || error.code === code);")
    text.appendLine("}")
    text.appendLine()
    text.appendLine("interface KotandemRouteMetadata {")
    text.appendLine("    readonly method: string;")
    text.appendLine("    readonly path: string;")
    text.appendLine("    readonly http: boolean;")
    text.appendLine("    readonly wholeBody: boolean;")
    text.appendLine("    readonly bodyField: string | null;")
    text.appendLine("    readonly pathFields: ReadonlyArray<readonly [string, string]>;")
    text.appendLine("    readonly queryFields: ReadonlyArray<readonly [string, string]>;")
    text.appendLine("    readonly standardResponse: boolean;")
    text.appendLine("    readonly streaming: boolean;")
    text.appendLine("}")
    text.appendLine()
    text.appendLine("const kotandemRouteMetadata: Record<RpcRoute, KotandemRouteMetadata> = {")
    for (method in manifest.apis.flatMap { it.methods }.sortedBy { it.route }) {
        val binding = method.parameters.map { it to it.binding?.lowercase() }
        val pathFields = binding.filter { it.second == "path" }.joinToString(", ") {
            "[${tsStringLiteral(it.first.name)}, ${tsStringLiteral(it.first.externalName ?: it.first.name)}]"
        }
        val queryFields = binding.filter { it.second == "query" }.joinToString(", ") {
            "[${tsStringLiteral(it.first.name)}, ${tsStringLiteral(it.first.externalName ?: it.first.name)}]"
        }
        val bodyField = binding.firstOrNull { it.second == "body" }?.first?.name
        val path = when {
            method.streaming -> "/events/${method.route}"
            method.httpMethod != null -> method.httpPath ?: "/"
            else -> "/rpc/${method.route}"
        }
        text.appendLine("    ${tsStringLiteral(method.route)}: {")
        text.appendLine("        method: ${tsStringLiteral(if (method.streaming) "GET" else (method.httpMethod ?: "POST").lowercase())},")
        text.appendLine("        path: ${tsStringLiteral(path)},")
        text.appendLine("        http: ${method.httpMethod != null},")
        text.appendLine("        wholeBody: ${method.httpMethod == null && !method.streaming},")
        text.appendLine("        bodyField: ${bodyField?.let(::tsStringLiteral) ?: "null"},")
        text.appendLine("        pathFields: [$pathFields],")
        text.appendLine("        queryFields: [$queryFields],")
        text.appendLine("        standardResponse: ${method.response == TS_STANDARD_RESPONSE_CODEC},")
        text.appendLine("        streaming: ${method.streaming},")
        text.appendLine("    },")
    }
    text.appendLine("};")
    text.appendLine()
    text.append(tsFetchRuntime())
    text.appendLine()
}

private fun tsFetchRuntime(): String = """
function kotandemJoinUrl(baseUrl: string, path: string): URL {
    const base = baseUrl.endsWith("/") ? baseUrl.slice(0, -1) : baseUrl;
    return new URL(base + (path.startsWith("/") ? path : "/" + path));
}

function kotandemReadError(status: number, text: string): KotandemHttpError {
    let body: unknown = null;
    try { body = JSON.parse(text); } catch (_) { /* keep unknown_error */ }
    if (body !== null && typeof body === "object") {
        const value = body as { code?: unknown; message?: unknown; fields?: unknown };
        const code = typeof value.code === "string" ? value.code :
            (typeof value.message === "string" ? value.message : "unknown_error");
        const fields = Array.isArray(value.fields) ? value.fields as Array<{ field: string; code: string }> : [];
        return new KotandemHttpError(code, status, fields);
    }
    return new KotandemHttpError("unknown_error", status);
}

function kotandemPrepare(meta: KotandemRouteMetadata, request: unknown, baseUrl: string, routePrefix: string) {
    const record = (request ?? {}) as Record<string, unknown>;
    let path = meta.path;
    for (const item of meta.pathFields) {
        path = path.split("{" + item[1] + "}").join(encodeURIComponent(String(record[item[0]] ?? "")));
    }
    if (meta.http && routePrefix.length > 0) {
        const prefix = routePrefix.endsWith("/") ? routePrefix.slice(0, -1) : routePrefix;
        path = prefix + (path.startsWith("/") ? path : "/" + path);
    }
    const url = kotandemJoinUrl(baseUrl, path);
    for (const item of meta.queryFields) {
        const value = record[item[0]];
        if (Array.isArray(value)) {
            for (const entry of value) url.searchParams.append(item[1], String(entry));
        } else if (value !== undefined && value !== null) {
            url.searchParams.append(item[1], String(value));
        }
    }
    let body: string | undefined;
    if (meta.wholeBody) body = JSON.stringify(request);
    else if (meta.bodyField !== null) body = JSON.stringify(record[meta.bodyField]);
    return { url: url.toString(), body };
}

/** Create a fetch/SSE transport for the generated TypeScript client. */
export function createKoTandemFetchTransport(options: KotandemFetchTransportOptions): KotandemTransport {
    const fetchImpl: typeof fetch = options.fetch ?? fetch;
    const prefix = options.routePrefix ?? "";
    const tokenSource = options.token;
    async function tokenValue(): Promise<string | null> {
        if (typeof tokenSource === "function") return (await tokenSource()) ?? null;
        return tokenSource ?? null;
    }
    return {
        async call<Response>(route: RpcRoute, request: unknown, callOptions?: KotandemCallOptions): Promise<Response> {
            const meta = kotandemRouteMetadata[route];
            if (meta.streaming) throw new Error("Use stream() for streaming route " + route);
            const prepared = kotandemPrepare(meta, request, options.baseUrl, prefix);
            const headers: Record<string, string> = { ...(options.headers ?? {}) };
            const token = await tokenValue();
            if (token !== null) headers["Authorization"] = "Bearer " + token;
            if (prepared.body !== undefined) headers["Content-Type"] = "application/json";
            const response = await fetchImpl(prepared.url, {
                method: meta.method.toUpperCase(),
                headers,
                body: prepared.body,
                signal: callOptions?.signal,
            });
            const text = await response.text();
            if (!response.ok) throw kotandemReadError(response.status, text);
            let parsed: unknown;
            try { parsed = text.trim().length === 0 ? null : JSON.parse(text); }
            catch (_) { throw new KotandemHttpError("serialization_error", response.status); }
            if (meta.standardResponse) {
                const envelope = parsed as { code?: unknown; message?: unknown; data?: unknown; fields?: unknown } | null;
                if (envelope !== null && typeof envelope === "object" && typeof envelope.code === "number") {
                    if (envelope.code !== 0) {
                        throw new KotandemHttpError(
                            typeof envelope.message === "string" ? envelope.message : "unknown_error",
                            response.status,
                            Array.isArray(envelope.fields) ? envelope.fields as Array<{ field: string; code: string }> : [],
                        );
                    }
                    return envelope.data as Response;
                }
            }
            return parsed as Response;
        },
        stream<Element>(route: RpcRoute, request: unknown, callOptions?: KotandemCallOptions): AsyncIterable<Element> {
            const meta = kotandemRouteMetadata[route];
            if (!meta.streaming) throw new Error("Route " + route + " is not streaming");
            return (async function* () {
                if (options.webSocket) {
                    const url = kotandemJoinUrl(options.baseUrl, "/sync/" + encodeURIComponent(route));
                    if (url.protocol !== "http:" && url.protocol !== "https:") throw new Error("Invalid base URL");
                    url.protocol = url.protocol === "https:" ? "wss:" : "ws:";
                    const signal = callOptions?.signal;
                    const reconnectCfg = options.reconnect === true
                        ? { maxAttempts: 5, initialDelayMs: 250, maxDelayMs: 5000 }
                        : (options.reconnect && typeof options.reconnect === "object"
                            ? {
                                maxAttempts: options.reconnect.maxAttempts ?? 5,
                                initialDelayMs: options.reconnect.initialDelayMs ?? 250,
                                maxDelayMs: options.reconnect.maxDelayMs ?? 5000,
                            }
                            : null);
                    let revision: number | undefined;
                    let attempt = 0;
                    while (true) {
                        signal?.throwIfAborted();
                        const token = await tokenValue();
                        if (!token) throw new KotandemHttpError("unauthenticated", null);
                        const socket = options.webSocket(url.toString());
                        let pending: string | undefined;
                        let failure: Error | undefined;
                        let wake: (() => void) | undefined;
                        const fail = (error: Error) => {
                            failure = error;
                            wake?.();
                        };
                        const abort = () => { fail(new DOMException("Aborted", "AbortError")); socket.close(); };
                        signal?.addEventListener("abort", abort, { once: true });
                        socket.onerror = socket.onclose = () => fail(new KotandemHttpError("transport_error", null));
                        socket.onmessage = event => {
                            if (typeof event.data !== "string" || pending !== undefined || event.data.length > 1048576) {
                                fail(new KotandemHttpError("serialization_error", null));
                            } else {
                                pending = event.data;
                                wake?.();
                            }
                        };
                        try {
                            await new Promise<void>(resolve => { wake = resolve; socket.onopen = () => resolve(); });
                            if (failure) throw failure;
                            const subscribe = revision === undefined
                                ? { token, input: request }
                                : { token, input: request, after: revision };
                            socket.send(JSON.stringify(subscribe));
                            while (true) {
                                if (pending === undefined && !failure) await new Promise<void>(resolve => { wake = resolve; });
                                if (failure) throw failure;
                                const frame = JSON.parse(pending!) as { error?: string; revision?: number; snapshot?: boolean; value?: Element };
                                pending = undefined;
                                if (frame.error) throw new KotandemHttpError(frame.error, null);
                                attempt = 0;
                                const next = frame.revision;
                                if (next != null) {
                                    if (!Number.isSafeInteger(next) || next < 0 || frame.value === undefined ||
                                        (!frame.snapshot && (revision === undefined || next !== revision + 1))) {
                                        throw new KotandemHttpError("invalid_delivery", null);
                                    }
                                    revision = next;
                                    yield frame.value;
                                } else if (frame.value !== undefined || frame.snapshot) {
                                    throw new KotandemHttpError("invalid_delivery", null);
                                }
                                signal?.throwIfAborted();
                                socket.send(JSON.stringify({ revision: next }));
                            }
                        } catch (error) {
                            const retryable = reconnectCfg !== null &&
                                error instanceof KotandemHttpError &&
                                error.code === "transport_error" &&
                                attempt < reconnectCfg.maxAttempts &&
                                !(signal?.aborted);
                            if (!retryable) throw error;
                            const delayMs = Math.min(reconnectCfg.maxDelayMs, reconnectCfg.initialDelayMs * (2 ** attempt));
                            attempt += 1;
                            await new Promise<void>((resolve, reject) => {
                                const onAbort = () => { clearTimeout(timer); reject(new DOMException("Aborted", "AbortError")); };
                                const timer = setTimeout(() => { signal?.removeEventListener("abort", onAbort); resolve(); }, delayMs);
                                signal?.addEventListener("abort", onAbort, { once: true });
                            });
                        } finally {
                            signal?.removeEventListener("abort", abort);
                            socket.close();
                        }
                    }
                }
                const url = kotandemJoinUrl(options.baseUrl, "/events/" + encodeURIComponent(route));
                url.searchParams.append("input", JSON.stringify(request));
                const headers: Record<string, string> = { ...(options.headers ?? {}) };
                const token = await tokenValue();
                if (token !== null) headers["Authorization"] = "Bearer " + token;
                headers["Accept"] = "text/event-stream";
                const response = await fetchImpl(url.toString(), { method: "GET", headers, signal: callOptions?.signal });
                if (!response.ok) throw kotandemReadError(response.status, await response.text());
                if (response.body === null) throw new KotandemHttpError("serialization_error", response.status);
                const reader = response.body.getReader();
                const decoder = new TextDecoder();
                let buffer = "";
                while (true) {
                    const chunk = await reader.read();
                    if (chunk.done) break;
                    buffer += decoder.decode(chunk.value, { stream: true });
                    buffer = buffer.replace(/\r\n/g, "\n");
                    let boundary = buffer.indexOf("\n\n");
                    while (boundary >= 0) {
                        const block = buffer.slice(0, boundary);
                        buffer = buffer.slice(boundary + 2);
                        let event = "message";
                        const data: string[] = [];
                        for (const row of block.split("\n")) {
                            if (row.length === 0 || row.startsWith(":")) continue;
                            const colon = row.indexOf(":");
                            const name = colon < 0 ? row : row.slice(0, colon);
                            let value = colon < 0 ? "" : row.slice(colon + 1);
                            if (value.startsWith(" ")) value = value.slice(1);
                            if (name === "event") event = value;
                            else if (name === "data") data.push(value);
                        }
                        const payload = data.join("\n");
                        if (event === "error") throw kotandemReadError(response.status, payload);
                        if (event === "delivery" && payload.length > 0) {
                            const frame = JSON.parse(payload) as { error?: string; revision?: number | null; value?: unknown };
                            if (typeof frame.error === "string") throw new KotandemHttpError(frame.error, null);
                            if (frame.revision !== null && frame.revision !== undefined && frame.value !== undefined) {
                                yield frame.value as Element;
                            }
                        }
                        boundary = buffer.indexOf("\n\n");
                    }
                }
            })();
        },
    };
}
""".trimStart()
