package com.macedonga.visor.core.assistant

import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Why a cloud speech service gave no audio, in its own words where it gave any. */
class SpeechError(message: String) : Exception(message)

// The path is not on this service; the other request shape may be.
private class NotHere : Exception()

// "OpenAI compatible" speech has two shapes: POST audio/speech answers with the audio; some services (MiMo)
// only have chat completions with an audio object, answered base64 in the message.
private enum class SpeechShape { AUDIO_SPEECH, CHAT_AUDIO }

private val shapes = ConcurrentHashMap<String, SpeechShape>()

internal const val GEMINI_API_BASE = "https://generativelanguage.googleapis.com"
internal const val DEFAULT_GEMINI_TTS_VOICE = "Kore"
const val DEFAULT_GEMINI_TTS_MODEL = "gemini-3.8-flash-lite-tts"
private val GEMINI_RATE_REGEX = Regex("""rate\s*=\s*(\d+)""", RegexOption.IGNORE_CASE)

/** Curated Korean-friendly voice preset shown in Meta AI voice settings with per-item preview. */
data class KoreanVoicePreset(val id: String, val label: String, val tone: String)

const val KOREAN_PREVIEW_SAMPLE =
    "안녕하세요. 바이저 스마트 안경 한국어 음성 미리듣기입니다. 지금 목소리가 자연스럽게 들리시나요?"

val KOREAN_TTS_PRESETS = listOf(
    KoreanVoicePreset("Kore", "Kore · 또렷한 여성 (기본)", "명확하고 단정한 안내 톤"),
    KoreanVoicePreset("Aoede", "Aoede · 자연스러운 여성", "부드럽고 친근한 대화 톤"),
    KoreanVoicePreset("Zephyr", "Zephyr · 밝은 여성", "경쾌하고 산뜻한 톤"),
    KoreanVoicePreset("Leda", "Leda · 차분한 여성", "차분하고 안정감 있는 톤"),
    KoreanVoicePreset("Callirrhoe", "Callirrhoe · 부드러운 여성", "편안하고 여유로운 톤"),
    KoreanVoicePreset("Despina", "Despina · 매끄러운 여성", "또렷하고 부드러운 낭독 톤"),
    KoreanVoicePreset("Puck", "Puck · 경쾌한 남성", "자연스럽고 활기찬 톤"),
    KoreanVoicePreset("Charon", "Charon · 차분한 남성", "신뢰감 있는 정보 전달 톤"),
    KoreanVoicePreset("Fenrir", "Fenrir · 힘 있는 남성", "또렷하고 존재감 있는 톤"),
    KoreanVoicePreset("Orus", "Orus · 중저음 남성", "묵직하고 차분한 톤"),
)

fun koreanVoicePreset(id: String): KoreanVoicePreset? =
    KOREAN_TTS_PRESETS.firstOrNull { it.id.equals(id.trim(), ignoreCase = true) }

/** True when [voice] is a custom AI Studio voice identifier (voice_...). */
fun isCustomVoiceId(voice: String): Boolean = voice.trim().startsWith("voice_", ignoreCase = true)

internal val GEMINI_TTS_VOICES = listOf(
    "Kore", "Zephyr", "Puck", "Charon", "Fenrir", "Leda", "Orus", "Aoede",
    "Callirrhoe", "Autonoe", "Enceladus", "Iapetus", "Umbriel", "Algieba",
    "Despina", "Erinome", "Algenib", "Rasalgethi", "Laomedeia", "Achernar",
    "Alnilam", "Schedar", "Gacrux", "Pulcherrima", "Achird", "Zubenelgenubi",
    "Vindemiatrix", "Sadachbia", "Sadaltager", "Sulafat",
)

/** True when requests should go directly to Gemini's native generateContent TTS API (without hijacking custom proxies). */
internal fun isGeminiTts(baseUrl: String, model: String): Boolean {
    val b = baseUrl.trim().lowercase()
    val m = model.trim().lowercase().removePrefix("models/")
    if (b.contains("generativelanguage.googleapis.com")) return true
    return b.isEmpty() && m.startsWith("gemini-") && m.contains("tts")
}

internal fun geminiTtsUrl(baseUrl: String, model: String): String {
    val root = baseUrl.trim().trimEnd('/')
        .ifBlank { GEMINI_API_BASE }
        .let { b ->
            when {
                b.endsWith("/v1beta/openai") -> b.removeSuffix("/openai")
                b.endsWith("/v1/openai") -> b.removeSuffix("/v1/openai") + "/v1beta"
                b.endsWith("/v1beta/models") -> b.removeSuffix("/models")
                b.endsWith("/v1beta") -> b
                b.endsWith("/v1") -> b.removeSuffix("/v1") + "/v1beta"
                else -> "$b/v1beta"
            }
        }
    val cleanModel = model.trim().removePrefix("models/")
    return "$root/models/${URLEncoder.encode(cleanModel, "UTF-8")}:generateContent"
}

internal fun geminiTtsBody(text: String, voice: String): JSONObject =
    JSONObject()
        .put(
            "contents",
            JSONArray().put(
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", "Read the following text aloud:\n$text")),
                ),
            ),
        )
        .put(
            "generationConfig",
            JSONObject()
                .put("responseModalities", JSONArray().put("AUDIO"))
                .put(
                    "speechConfig",
                    JSONObject().put(
                        "voiceConfig",
                        JSONObject().put(
                            "prebuiltVoiceConfig",
                            JSONObject().put("voiceName", voice.trim().ifBlank { DEFAULT_GEMINI_TTS_VOICE }),
                        ),
                    ),
                ),
        )

internal fun parseGeminiTtsAudio(json: String): SpeechPcm {
    val root = try {
        JSONObject(json)
    } catch (_: org.json.JSONException) {
        throw SpeechError("Gemini TTS returned invalid JSON")
    }
    root.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }?.let {
        throw SpeechError(it)
    }
    val candidates = root.optJSONArray("candidates")
        ?: throw SpeechError("Gemini TTS returned no candidates")
    if (candidates.length() == 0) {
        throw SpeechError("Gemini TTS returned no candidates")
    }
    val firstCandidate = candidates.optJSONObject(0)
    val parts = firstCandidate?.optJSONObject("content")?.optJSONArray("parts")
        ?: throw SpeechError("Gemini TTS returned no audio parts")
    val chunks = ArrayList<ByteArray>()
    var mimeType = ""
    for (i in 0 until parts.length()) {
        val inline = parts.optJSONObject(i)?.let { p ->
            p.optJSONObject("inlineData") ?: p.optJSONObject("inline_data")
        } ?: continue
        val data = inline.optString("data")
        if (data.isBlank()) continue
        if (mimeType.isBlank()) {
            mimeType = inline.optString("mimeType").ifBlank { inline.optString("mime_type") }
        }
        chunks += decodeBase64(data)
    }
    if (chunks.isEmpty()) {
        val reason = firstCandidate.optString("finishReason")
        throw SpeechError(
            if (reason.isNotBlank()) "Gemini TTS returned no audio ($reason)"
            else "Gemini TTS returned no audio",
        )
    }
    val lowerMime = mimeType.lowercase()
    val firstIsWav = lowerMime.contains("wav") ||
        (chunks[0].size > 12 && String(chunks[0], 0, 4) == "RIFF" && String(chunks[0], 8, 4) == "WAVE")
    if (firstIsWav) {
        val parsed = chunks.map { parseWav(it) }
        val rate = parsed.first().rate
        val allSamples = ShortArray(parsed.sumOf { it.samples.size })
        var pos = 0
        for (p in parsed) {
            p.samples.copyInto(allSamples, pos)
            pos += p.samples.size
        }
        return SpeechPcm(allSamples, rate)
    }
    val total = chunks.sumOf { it.size }
    val audio = ByteArray(total)
    var offset = 0
    for (chunk in chunks) {
        chunk.copyInto(audio, offset)
        offset += chunk.size
    }
    val rate = GEMINI_RATE_REGEX.find(mimeType)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 } ?: 24_000
    val evenLen = audio.size and 1.inv()
    if (evenLen <= 0) throw SpeechError("Gemini TTS returned empty audio")
    return SpeechPcm(bytesToPcm(audio, evenLen), rate)
}

/** [text] spoken by the cloud speech service. The first call to an address finds out which shape it answers. */
suspend fun cloudSpeech(config: AssistantConfig, text: String): SpeechPcm = withContext(Dispatchers.IO) {
    val base = config.ttsBaseUrl.trim().trimEnd('/')
    if (config.ttsModel.isBlank()) throw SpeechError("no speech model is chosen")
    if (isGeminiTts(base, config.ttsModel)) {
        val apiKey = effectiveGeminiTtsKey(config)
        if (apiKey.isBlank()) throw SpeechError("Gemini TTS API key is missing")
        val answer = requestGemini(config, geminiTtsUrl(base, config.ttsModel), text, apiKey)
        return@withContext parseGeminiTtsAudio(answer)
    }
    if (base.isEmpty()) throw SpeechError("no speech service is set")
    val known = shapes[base]
    for (shape in known?.let(::listOf) ?: SpeechShape.entries) {
        try {
            val wav = request(config, base, text, shape)
            shapes[base] = shape
            return@withContext parseWav(wav)
        } catch (_: NotHere) {
        }
    }
    throw SpeechError(if (known != null) "the service answered 404" else "the service has neither audio/speech nor audio in chat completions")
}

/**
 * The voices the speech service lists for its model on GET audio/voices, an extension some services have (#154):
 * `{"voices": ["alba", ...]}`, or LocalAI's `{"data": [{"model": ..., "voices": [...]}]}` (from #155). Empty when it
 * has no list, and the voice is then typed in. Gemini native TTS returns its built-in voices directly.
 */
suspend fun speechVoices(config: AssistantConfig): List<String> = withContext(Dispatchers.IO) {
    val base = config.ttsBaseUrl.trim().trimEnd('/')
    if (isGeminiTts(base, config.ttsModel)) return@withContext GEMINI_TTS_VOICES
    if (base.isEmpty()) return@withContext emptyList()
    val model = config.ttsModel.takeIf { it.isNotBlank() }?.let { "?model=" + URLEncoder.encode(it, "UTF-8") }.orEmpty()
    val http = URL("$base/audio/voices$model").openConnection() as HttpURLConnection
    try {
        http.connectTimeout = 8_000
        http.readTimeout = 10_000
        // The key goes to the service the wearer typed, never where a redirect points.
        http.instanceFollowRedirects = false
        if (config.ttsApiKey.isNotBlank()) http.setRequestProperty("Authorization", "Bearer ${config.ttsApiKey.trim()}")
        if (http.responseCode !in 200..299) return@withContext emptyList()
        val answer = JSONObject(http.inputStream.use { it.readBytes().decodeToString() })
        val data = answer.optJSONArray("data")
        val groups = data?.let { d -> (0 until d.length()).mapNotNull { d.optJSONObject(it)?.takeIf { g -> g.has("voices") } } }.orEmpty()
        val list = answer.optJSONArray("voices")
            ?: (groups.firstOrNull { it.optString("model") == config.ttsModel.trim() } ?: groups.singleOrNull())?.optJSONArray("voices")
            ?: data?.takeIf { groups.isEmpty() }
            ?: return@withContext emptyList()
        (0 until list.length()).mapNotNull { i ->
            when (val v = list.opt(i)) {
                is String -> v
                is JSONObject -> v.optString("id").ifBlank { v.optString("voice_id") }.ifBlank { v.optString("name") }
                else -> null
            }?.takeIf { it.isNotBlank() }
        }.distinct()
    } catch (_: java.io.IOException) {
        emptyList()
    } catch (_: org.json.JSONException) {
        emptyList()
    } finally {
        http.disconnect()
    }
}

/** Gemini TTS key: uses dedicated ttsApiKey, or shares the main Gemini key when main provider is Gemini. */
fun effectiveGeminiTtsKey(config: AssistantConfig): String =
    config.ttsApiKey.trim().ifBlank {
        if (config.provider.search == WebSearch.GEMINI) config.apiKey.trim() else ""
    }

/** Says [line] in the cloud voice on this phone's speaker: no model and no glasses. */
suspend fun previewSpeech(config: AssistantConfig, line: String) = playAloud(cloudSpeech(config, line))

/** Previews a specific [voice] (preset or custom voice_...) on the phone speaker without altering saved settings. */
suspend fun previewVoice(
    config: AssistantConfig,
    voice: String,
    line: String = KOREAN_PREVIEW_SAMPLE,
) {
    val cleanVoice = voice.trim().ifBlank { DEFAULT_GEMINI_TTS_VOICE }
    val targetModel = config.ttsModel.trim().ifBlank {
        if (isGeminiTts(config.ttsBaseUrl, config.ttsModel) || config.provider.search == WebSearch.GEMINI) {
            DEFAULT_GEMINI_TTS_MODEL
        } else {
            config.ttsModel
        }
    }
    val targetBase = config.ttsBaseUrl.trim().ifBlank {
        if (isGeminiTts(config.ttsBaseUrl, targetModel)) GEMINI_API_BASE else config.ttsBaseUrl
    }
    val target = config.copy(
        ttsBaseUrl = targetBase,
        ttsModel = targetModel,
        ttsVoice = cleanVoice,
        ttsApiKey = config.ttsApiKey.ifBlank { effectiveGeminiTtsKey(config) },
    )
    previewSpeech(target, line)
}

// WAV, not raw PCM: its header carries the rate, whatever the service samples at.
private fun body(config: AssistantConfig, text: String, shape: SpeechShape): JSONObject = when (shape) {
    SpeechShape.AUDIO_SPEECH -> JSONObject().put("model", config.ttsModel).put("input", text)
        .put("voice", config.ttsVoice.ifBlank { "alloy" }).put("response_format", "wav")
    // The text to say goes in the assistant's message; the user's would be a style instruction.
    SpeechShape.CHAT_AUDIO -> JSONObject().put("model", config.ttsModel)
        .put("messages", JSONArray().put(JSONObject().put("role", "assistant").put("content", text)))
        .put("audio", JSONObject().put("format", "wav").apply { if (config.ttsVoice.isNotBlank()) put("voice", config.ttsVoice) })
}

private suspend fun requestGemini(config: AssistantConfig, url: String, text: String, apiKey: String): String =
    suspendCancellableCoroutine { call ->
        val http = URL(url).openConnection() as HttpURLConnection
        call.invokeOnCancellation { thread { http.disconnect() } }
        try {
            http.requestMethod = "POST"
            http.doOutput = true
            http.instanceFollowRedirects = false
            http.connectTimeout = 8_000
            http.readTimeout = 30_000
            http.setRequestProperty("Content-Type", "application/json")
            http.setRequestProperty("x-goog-api-key", apiKey.trim())
            val payload = geminiTtsBody(text, config.ttsVoice).toString().toByteArray(Charsets.UTF_8)
            http.outputStream.use { it.write(payload) }
            val code = http.responseCode
            if (code !in 200..299) {
                val words = http.errorStream?.use { it.readBytes().decodeToString() }.orEmpty()
                val message = runCatching { JSONObject(words).getJSONObject("error").getString("message") }.getOrNull()
                throw SpeechError(message ?: words.take(200).ifBlank { "HTTP $code" })
            }
            val answer = http.inputStream.use { it.readBytes().decodeToString() }
            if (call.isActive) call.resume(answer)
        } catch (error: Exception) {
            if (call.isActive) call.resumeWithException(error)
        } finally {
            http.disconnect()
        }
    }

/** Cancelled with its turn: a blocking read ignores cancellation, so the connection is closed under it. */
private suspend fun request(config: AssistantConfig, base: String, text: String, shape: SpeechShape): ByteArray =
    suspendCancellableCoroutine { call ->
        val chat = shape == SpeechShape.CHAT_AUDIO
        val http = URL(if (chat) "$base/chat/completions" else "$base/audio/speech").openConnection() as HttpURLConnection
        call.invokeOnCancellation { thread { http.disconnect() } }
        try {
            http.requestMethod = "POST"
            http.doOutput = true
            http.connectTimeout = 8_000
            http.readTimeout = 20_000
            http.setRequestProperty("Content-Type", "application/json")
            if (config.ttsApiKey.isNotBlank()) http.setRequestProperty("Authorization", "Bearer ${config.ttsApiKey.trim()}")
            http.outputStream.use { it.write(body(config, text, shape).toString().toByteArray(Charsets.UTF_8)) }
            val code = http.responseCode
            if (code !in 200..299) {
                val words = http.errorStream?.use { it.readBytes().decodeToString() }.orEmpty()
                val message = runCatching { JSONObject(words).getJSONObject("error").getString("message") }.getOrNull()
                // A 404 with the API's own error is an answer (an unknown model); a bare one is a missing path.
                if (code == 404 && message == null) throw NotHere()
                throw SpeechError(message ?: words.take(200).ifBlank { "HTTP $code" })
            }
            val answer = http.inputStream.use { it.readBytes() }
            val out = if (!chat) answer
            else {
                val data = runCatching {
                    JSONObject(answer.decodeToString()).getJSONArray("choices").getJSONObject(0)
                        .getJSONObject("message").getJSONObject("audio").getString("data")
                }.getOrElse { throw SpeechError("the service sent no audio in its answer") }
                decodeBase64(data)
            }
            if (call.isActive) call.resume(out)
        } catch (error: Exception) {
            if (call.isActive) call.resumeWithException(error)
        } finally {
            http.disconnect()
        }
    }

private fun decodeBase64(input: String): ByteArray {
    val cleaned = buildString(input.length) {
        for (c in input) {
            if (!c.isWhitespace()) append(c)
        }
    }
    if (cleaned.isEmpty()) return ByteArray(0)
    var out = ByteArray((cleaned.length / 4) * 3 + 3)
    var outLen = 0
    var buf = 0
    var bits = 0
    for (c in cleaned) {
        val v = when (c) {
            in 'A'..'Z' -> c - 'A'
            in 'a'..'z' -> c - 'a' + 26
            in '0'..'9' -> c - '0' + 52
            '+', '-' -> 62
            '/', '_' -> 63
            '=' -> break
            else -> throw SpeechError("invalid base64 audio data")
        }
        buf = (buf shl 6) or v
        bits += 6
        if (bits >= 8) {
            bits -= 8
            if (outLen == out.size) out = out.copyOf(out.size * 2)
            out[outLen++] = ((buf shr bits) and 0xFF).toByte()
        }
    }
    return out.copyOf(outLen)
}
