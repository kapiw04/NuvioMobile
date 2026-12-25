package com.nuvio.app.core.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.okhttp.OkHttpConfig
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout

internal actual fun createApiHttpClient(): HttpClient = HttpClient(OkHttp) {
    followRedirects = false
    expectSuccess = false
    install(HttpTimeout) {
        requestTimeoutMillis = 30_000
        connectTimeoutMillis = 15_000
        socketTimeoutMillis = 30_000
    }
    engine {
        config {
            followRedirects(false)
            followSslRedirects(false)
            retryOnConnectionFailure(false)
        }
        addInterceptor(NetworkErrorInterceptor())
    }
}

// Match the add-on client's IPv4 preference while retaining IPv6-only networks.
// Give OkHttp time to try another address before Supabase's 10-second deadline.
internal actual fun HttpClientEngineConfig.configureAccountRoutes() {
    if (this is OkHttpConfig) config {
        dns(IPv4FirstDns())
        connectTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
    }
}
