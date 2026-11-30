package com.c2.companion.network

import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Shared singleton OkHttp infrastructure for C2.
 * Prevents duplicate thread pools and socket connection pools between REST calls
 * and Gemini Live WebSockets on 2 GB RAM devices.
 */
object C2Network {
    private val sharedDispatcher = Dispatcher().apply {
        maxRequests = 8
        maxRequestsPerHost = 4
    }

    private val sharedPool = ConnectionPool(
        maxIdleConnections = 3,
        keepAliveDuration = 30,
        timeUnit = TimeUnit.SECONDS,
    )

    val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dispatcher(sharedDispatcher)
            .connectionPool(sharedPool)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(24, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    val liveWebSocketClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }

    fun evictIdleConnections() {
        runCatching { sharedPool.evictAll() }
    }
}
