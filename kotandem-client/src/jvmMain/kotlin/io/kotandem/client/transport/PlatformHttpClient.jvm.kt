package io.kotandem.client.transport

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.okhttp.OkHttp

internal actual fun platformHttpClient(configure: HttpClientConfig<*>.() -> Unit): HttpClient =
    HttpClient(OkHttp) {
        // 连接失败时不要透明重试可能已生效的写请求。
        engine { config { retryOnConnectionFailure(false) } }
        configure()
    }
