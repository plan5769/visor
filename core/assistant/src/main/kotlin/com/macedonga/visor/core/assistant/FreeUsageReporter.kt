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

    fun inferExhaustedScope(reason: String?): String {
        val m = reason.orEmpty().lowercase()
        val isMin = listOf(
            "per minute", "per-minute", "tpm", "rpm",
            "input_token_count", "tokens per minute", "requests per minute",
        ).any { it in m }
        if (isMin) return "minute"
        val isDay = listOf(
            "per day", "per-day", "daily", "rpd", "tpd",
            "requestsperday", "tokensperday", "requests per day", "tokens per day",
        ).any { it in m }
        return if (isDay) "turn" else "minute"
    }

    fun report(
        baseUrl: String,
        tokens: Int,
        requests: Int = 1,
        exhausted: Boolean = false,
        authToken: String = "",
        exhaustedScope: String = "",
        detail: String = "",
    ) {
        val cleanBase = baseUrl.trim().trimEnd('/')
        if (cleanBase.isEmpty()) return
        val token = authToken.trim()
        val scope = when (exhaustedScope.trim().lowercase()) {
            "minute" -> "minute"
            "turn", "day", "daily" -> "turn"
            else -> ""
        }
        val scopeField = if (scope.isNotEmpty()) ",\"exhausted_scope\":\"$scope\"" else ""
        val cleanDetail = detail.replace(Regex("[^a-zA-Z0-9_:=,./+ -]"), "").trim().take(180)
        val detailField = if (cleanDetail.isNotEmpty()) ",\"detail\":\"$cleanDetail\"" else ""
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
                val payload = """{"tokens":${tokens.coerceAtLeast(0)},"requests":${requests.coerceAtLeast(0)},"exhausted":$exhausted$scopeField$detailField}"""
                conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                conn.responseCode
                conn.disconnect()
            }
        }
    }
}
