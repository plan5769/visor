package com.macedonga.visor.core.assistant

import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

object FreeUsageReporter {
    private val PUBLIC_LLM_HOSTS = setOf(
        "api.openai.com",
        "generativelanguage.googleapis.com",
        "api.anthropic.com",
        "openrouter.ai",
        "api.groq.com",
        "api.x.ai",
    )

    fun resolvePanelBase(primaryUrl: String, fallbackUrl: String = ""): String {
        for (candidate in listOf(primaryUrl, fallbackUrl)) {
            val base = extractBaseUrl(candidate)
            if (base.isEmpty()) continue
            val host = runCatching { URL(base).host.lowercase() }.getOrDefault("")
            if (host.isNotEmpty() && host !in PUBLIC_LLM_HOSTS) return base
        }
        return ""
    }

    fun extractBaseUrl(rawUrl: String): String {
        val u = rawUrl.trim()
        if (u.isEmpty()) return ""
        return runCatching {
            val parsed = URL(u)
            val portPart = if (parsed.port != -1) ":${parsed.port}" else ""
            "${parsed.protocol}://${parsed.host}$portPart"
        }.getOrDefault("")
    }

    fun report(baseUrl: String, tokens: Int, requests: Int = 1, exhausted: Boolean = false, authToken: String = "") {
        val cleanBase = baseUrl.trim().trimEnd('/')
        if (cleanBase.isEmpty()) return
        val token = authToken.trim()
        thread(isDaemon = true, name = "visor-free-usage-report") {
            runCatching {
                val endpoint = "$cleanBase/api/client/free_usage"
                val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 4000
                    readTimeout = 4000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    if (token.isNotEmpty()) setRequestProperty("Authorization", "Bearer $token")
                }
                val payload = """{"tokens":${tokens.coerceAtLeast(0)},"requests":${requests.coerceAtLeast(0)},"exhausted":$exhausted}"""
                conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                conn.responseCode
                conn.disconnect()
            }
        }
    }
}
