package com.macedonga.visor.core.identity.token

import com.macedonga.visor.core.identity.BuildConfig
import com.macedonga.visor.core.identity.UrlConnectionPost
import com.macedonga.visor.core.identity.pyUrlencode
import com.macedonga.visor.core.identity.text
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** The Meta app's own token, so not a user secret. The build reads it from local.properties. */
private fun arAppToken(): String = BuildConfig.META_AR_TOKEN.ifEmpty {
    throw TokenError("This build has no Meta app token. Add VISOR_META_AR_TOKEN to local.properties and build again.")
}

internal const val AR_HOST = "ar.graph.meta.com"

/** Meta turned the FRLA down. */
internal class LoginRefused(message: String) : TokenError(message)

/** The Meta app's user agent, sent on Meta's auth calls. */
private const val META_USER_AGENT =
    "Dalvik/2.1.0 (Linux; U; Android 15) " +
        "[FBAN/Stella;FBAV/289.0.0.25.162;FBSN/Android;FBSV/15;FBLC/en_US]"

/** A form POST to one of Meta's auth endpoints, the answer as JSON. */
internal fun authPost(url: String, fields: Map<String, String>, authorization: String? = null): JsonObject {
    val headers = buildMap<String, String> {
        authorization?.let { put("Authorization", it) }
        put("Content-Type", "application/x-www-form-urlencoded")
        put("User-Agent", META_USER_AGENT)
    }
    val reply = try {
        UrlConnectionPost.post(url, headers, pyUrlencode(fields).toByteArray(Charsets.US_ASCII))
    } catch (error: Exception) {
        // Refusals come back as replies; only a server never reached lands here.
        throw TokenError("Meta could not be reached: ${error.message}", unreachable = true)
    }
    return try {
        Json.parseToJsonElement(String(reply.body, Charsets.UTF_8)).jsonObject
    } catch (error: Exception) {
        throw TokenError("$url: HTTP ${reply.status}, not JSON")
    }
}

/** Strip accidental quotes, whitespace, or leading "OAuth " from a token value. */
private fun cleanToken(raw: String): String =
    raw.trim().removePrefix("\"").removeSuffix("\"").removePrefix("OAuth ").removePrefix("Bearer ").trim()

/** Non-secret structural summary for diagnostics (never exposes token content). */
private fun tokenShape(raw: String): String {
    val t = raw.trim()
    if (t.isEmpty()) return "empty"
    val pipes = t.count { it == '|' }
    val tag = when {
        t.startsWith("{") || t.startsWith("[") -> "JSON"
        t.startsWith("FRL|") -> "FRL|"
        t.startsWith("OC|") -> "OC|"
        t.startsWith("AR|") -> "AR|"
        t.startsWith("FRLA") -> "FRLA"
        t.startsWith("EAA") -> "EAA"
        t.startsWith("IG") -> "IG"
        pipes > 0 && t.substringBefore('|').all(Char::isDigit) -> "DIGITS|"
        pipes > 0 && t.substringBefore('|').length <= 6 && t.substringBefore('|').all(Char::isLetter) -> t.substringBefore('|') + "|"
        else -> "OTHER"
    }
    val hasWs = t.any(Char::isWhitespace)
    return "tag=$tag,pipes=$pipes,len=${t.length}" + if (hasWs) ",ws=1" else ""
}

/** Trade an FRLA for an AR access token. */
fun exchangeFrla(frla: String): Token {
    val cleanAr = cleanToken(arAppToken())
    val cleanFrla = cleanToken(frla)
    val arCandidates = buildList {
        add(cleanAr)
        // If the AR app token lost its alpha prefix (e.g. bare "<app_id>|<client_token>"), retry known Meta prefixes.
        if (cleanAr.count { it == '|' } == 1 && cleanAr.substringBefore('|').all(Char::isDigit)) {
            add("AR|$cleanAr")
            add("OC|$cleanAr")
            add("FRL|$cleanAr")
        }
    }
    var lastError: String? = null
    for (candidateAr in arCandidates) {
        val payload = authPost(
            "https://$AR_HOST/login",
            linkedMapOf(
                "access_token" to candidateAr,
                "frl_access_token" to cleanFrla,
                "logging_session_id" to UUID.randomUUID().toString(),
                "device_id" to UUID.randomUUID().toString(),
                "format" to "json",
                "generate_session_cookies" to "1",
                "generate_analytics_claim" to "1",
            ),
        )
        val err = payload.errorMessage()
        if (err == null) {
            val value = payload.text("access_token")
            if (value.isNullOrEmpty()) {
                throw LoginRefused("no access_token in the response; keys: ${payload.sortedKeys()}")
            }
            return Token(value)
        }
        lastError = err
        if ("Cannot parse access token" !in err) break
    }
    throw LoginRefused("exchange refused: $lastError [ar(${tokenShape(cleanAr)}) frla(${tokenShape(cleanFrla)})]")
}
