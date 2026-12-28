package com.macedonga.visor.core.assistant

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject

/** How the assistant answers. The key stays in this app's private storage. */
enum class KeySwitchMode {
    AUTO_PAID_FIRST,
    MANUAL_PAID,
    MANUAL_FREE,
}

data class AssistantConfig(
    val keySwitchMode: KeySwitchMode = KeySwitchMode.AUTO_PAID_FIRST,
    val enabled: Boolean = true,
    val provider: Provider = Provider.CLAUDE,
    val apiKey: String = "",
    val model: String = "",
    // The model that writes each day's lines in the diary; empty, the answers' model.
    val linesModel: String = "",
    val baseUrl: String = "https://api.openai.com/v1",
    val webSearch: Boolean = false,
    val liveWebSearch: Boolean = true,
    // Send the glasses' microphone audio straight to the model instead of a transcript.
    val audioInput: Boolean = false,
    // Let a visual question use the glasses' camera.
    val vision: Boolean = true,
    // Include a photo from the glasses' camera with every question while vision is on.
    val alwaysPhoto: Boolean = false,
    // Skip unchanged frames via 32x32 luma diff during 1 fps Live AI vision streaming.
    val smartFrameGating: Boolean = true,
    // Mean luma difference threshold (0..255) for smart frame gating.
    val smartFrameDiff: Float = 8.5f,
    // Let a partner-language voice command take a photo; it turns on the glasses' Robusta switch, not Developer mode.
    val voicePhotos: Boolean = false,
    // Who says the answers: the glasses' own voice, the phone's engine streamed to them, or a cloud service.
    val tts: TtsPath = TtsPath.GLASSES,
    // The cloud speech service, OpenAI compatible; the key stays out of backups like the model's.
    val ttsBaseUrl: String = "https://api.openai.com/v1",
    val ttsApiKey: String = "",
    val ttsModel: String = "",
    val ttsVoice: String = "",
    // On-device offline TTS pack id and speaker id (used when tts == TtsPath.LOCAL).
    val localTtsModel: String = "",
    val localTtsVoice: String = "0",
    val localTtsSpeed: Float = 1.0f,
    val localTtsPitch: Float = 1.0f,
    val localTtsNumSteps: Int = 5,
    // Phone system TTS engine/voice/speed/pitch (used when tts == TtsPath.PHONE or phone fallback).
    val phoneTtsEngine: String = "",
    val phoneTtsVoice: String = "",
    val phoneTtsSpeed: Float = 1.0f,
    val phoneTtsPitch: Float = 1.0f,
    // In-app Edge neural TTS (free, online with offline Supertonic fallback).
    val edgeTtsVoice: String = DEFAULT_EDGE_KOREAN_VOICE,
    val edgeTtsSpeed: Float = 1.0f,
    val edgeTtsPitch: Float = 1.0f,
    // No spoken answer when every tool the model used did what was asked, such as music that now plays.
    val quietAfterActions: Boolean = false,
    // The language the wearer speaks, as a BCP 47 tag, when the glasses have no pack for it; empty, the glasses' own.
    // The phone then hears every question, the model answers in it, and the phone's voice speaks.
    val speechLanguage: String = "",
    val instructions: String = "",
    // How long a conversation is remembered after its last question.
    val memoryMinutes: Int = 10,
    // How long the glasses wait for an answer before they give up, written to them on connect.
    val answerWaitSeconds: Int = 45,
    // The ChatGPT account signed in for the ChatGPT provider, by its email; empty when signed out.
    val chatGpt: String = "",
    // Live AI: null answers with speech recognition and the model above; a live provider connects over audio.
    val liveProvider: Provider? = null,
    val liveApiKey: String = "",
    val liveBaseUrl: String = "https://api.openai.com/v1",
    val liveModel: String = "",
    val liveVoice: String = "",
    // Questions the wearer's own wake phrase starts go to this OpenAI-compatible server instead (#100); off while empty.
    val phraseBaseUrl: String = "",
    val phraseApiKey: String = "",
    val kakaoRestApiKey: String = "",
    val googleMapsApiKey: String = "",
    val phraseModel: String = "",
    // Home quick-switching routing mode and external OCI model slot (does not re-register svc15).
    val routingMode: RoutingMode = RoutingMode.GEMINI_DIRECT,
    val externalAiSlot: ExternalAiSlot = ExternalAiSlot.SERVER_DEFAULT,
    // Optional backup (e.g., free-tier) API key; primary apiKey always stays preferred.
    val backupApiKey: String = "",
    // Fail over to backupApiKey on 402/429 and probe primary again after cooldown.
    val autoKeySwitch: Boolean = false,
    // Minutes to wait after a credit (402) refusal before probing primary apiKey again.
    val keyRetryMinutes: Int = 15,
    // Free-tier symmetric slots (keeps paid/primary slots untouched)
    val freeApiKey: String = "",
    val freeModel: String = "",
    val freeLinesModel: String = "",
    val freeBaseUrl: String = "",
    val freeLiveProvider: Provider? = null,
    val freeLiveApiKey: String = "",
    val freeLiveBaseUrl: String = "https://api.openai.com/v1",
    val freeLiveModel: String = "",
    val freeLiveVoice: String = "",
    // Dedicated translation slots (paid & free symmetric)
    val translateProvider: Provider? = null,
    val translateApiKey: String = "",
    val translateBaseUrl: String = "https://api.openai.com/v1",
    val translateModel: String = "",
    val translateVoice: String = "",
    val freeTranslateProvider: Provider? = null,
    val freeTranslateApiKey: String = "",
    val freeTranslateBaseUrl: String = "https://api.openai.com/v1",
    val freeTranslateModel: String = "",
    val freeTranslateVoice: String = "",
    val translateSourceLang: String = "auto",
    val translateTargetLang: String = "ko-KR",
    val translateOfflineStt: Boolean = true,
    val diagWavEnabled: Boolean = false,
    val translateSpeed: Float = 1.15f,
    val translatePitch: Float = 1.0f,
) {
    /** True when the auxiliary OCI / custom OpenAI-compatible server URL is configured. */
    val hasOciServer: Boolean get() = phraseBaseUrl.isNotBlank()

    /** The model parameter sent to the OCI router for the selected external slot. */
    val effectiveOciModel: String get() = when (externalAiSlot) {
        ExternalAiSlot.SERVER_DEFAULT -> phraseModel
        else -> externalAiSlot.modelId
    }

    /** Configuration targeting the auxiliary OCI router, or null while no URL is configured. */
    val ociConfig: AssistantConfig? get() = if (phraseBaseUrl.isBlank()) null
        else copy(
            keySwitchMode = KeySwitchMode.MANUAL_PAID,
            provider = Provider.OPENAI_COMPATIBLE,
            baseUrl = phraseBaseUrl,
            apiKey = phraseApiKey,
            backupApiKey = "",
            autoKeySwitch = false,
            freeApiKey = "",
            model = effectiveOciModel,
            linesModel = "",
        )

    /** The model for a question the custom wake phrase started, or null when that phrase uses the main one. */
    val phraseConfig: AssistantConfig? get() = ociConfig

    /** A model can answer: a service needs its key or sign-in, an OpenAI-compatible server may need neither. */
    val isManualFree: Boolean get() = keySwitchMode == KeySwitchMode.MANUAL_FREE

    val hasModel: Boolean get() = (routingMode == RoutingMode.OCI_EXTERNAL && hasOciServer) || when (provider) {
        Provider.OPENAI_COMPATIBLE -> true
        Provider.CHATGPT -> chatGpt.isNotEmpty()
        else -> if (isManualFree) freeApiKey.ifBlank { backupApiKey }.isNotBlank() else apiKey.isNotBlank()
    }

    /** The API address: the service's own, or the one typed in for an OpenAI-compatible server. */
    val api: String get() = if (provider == Provider.OPENAI_COMPATIBLE) baseUrl else provider.api

    /** The model asked: the one chosen, or the provider's own default. */
    val answerModel: String get() = model.ifBlank { provider.defaultModel }

    /** Live AI uses the same provider as the main model, so its key and server address are shared. */
    val liveSameProvider: Boolean get() = liveProvider != null && liveProvider == provider

    val effectiveLiveKey: String get() = if (liveSameProvider) liveApiKey.ifBlank { apiKey } else liveApiKey

    val effectiveLiveApi: String get() = when (val p = liveProvider) {
        null -> ""
        Provider.OPENAI_COMPATIBLE -> if (liveSameProvider) baseUrl else liveBaseUrl
        else -> p.api
    }

    val effectiveLiveModel: String get() = liveModel.ifBlank { liveProvider?.liveDefaultModel.orEmpty() }

    val usesLocalLiveVoice: Boolean get() = isLocalLiveVoice(liveVoice)

    val effectiveLiveVoice: String get() = if (usesLocalLiveVoice) "" else when (val p = liveProvider) {
        Provider.GEMINI -> normalizeGeminiVoiceId(liveVoice).ifBlank {
            normalizeGeminiVoiceId(ttsVoice).ifBlank { DEFAULT_GEMINI_TTS_VOICE }
        }
        null -> ""
        else -> liveVoice.trim().ifBlank { p.liveDefaultVoice }
    }

    /** A live audio-to-audio model is chosen and ready to open a session. */
    val hasLiveModel: Boolean get() = when (liveProvider) {
        null -> false
        Provider.OPENAI_COMPATIBLE -> effectiveLiveApi.isNotBlank() && effectiveLiveModel.isNotBlank()
        else -> effectiveLiveKey.isNotBlank() && effectiveLiveModel.isNotBlank()
    }

    /** Chat config projected onto the active tier (Paid vs MANUAL_FREE). */
    val activeChatConfig: AssistantConfig get() {
        if (!isManualFree) return this
        val fKey = freeApiKey.ifBlank { backupApiKey }
        return copy(
            apiKey = fKey,
            freeApiKey = fKey,
            baseUrl = freeBaseUrl.ifBlank { baseUrl },
            model = freeModel.ifBlank { model },
            linesModel = freeLinesModel.ifBlank { linesModel },
        )
    }

    /** Live AI config projected onto the active tier (Paid vs MANUAL_FREE). */
    val activeLiveConfig: AssistantConfig get() {
        if (!isManualFree) return this
        val p = freeLiveProvider ?: return copy(liveProvider = null)
        val freeChatKey = freeApiKey.ifBlank { backupApiKey }
        val resolvedKey = when {
            freeLiveApiKey.isNotBlank() -> freeLiveApiKey
            p == provider -> freeChatKey
            else -> ""
        }
        return copy(
            apiKey = freeChatKey,
            freeApiKey = freeChatKey,
            baseUrl = freeBaseUrl.ifBlank { baseUrl },
            liveProvider = p,
            liveApiKey = resolvedKey,
            liveBaseUrl = freeLiveBaseUrl.ifBlank { liveBaseUrl },
            liveModel = freeLiveModel,
            liveVoice = freeLiveVoice,
        )
    }
}

/** Who says the answer out loud. */
enum class TtsPath { GLASSES, PHONE, CLOUD, LOCAL, EDGE }

/** Home one-tap routing mode: switching this never drops the glasses svc15 channel. */
enum class RoutingMode(val label: String, val subtitle: String) {
    GEMINI_DIRECT("Gemini 직결", "기본 대화 · 음성 · 카메라 직결"),
    OCI_EXTERNAL("OCI 외부 AI", "OCI 라우터 경유 외부 AI"),
    MULTI_AI_SYNTHESIS("AI 취합", "Gemini가 외부 AI 의견을 취합 요약"),
}

/** External provider slot passed to the OCI router when OCI 외부 AI mode is active. */
enum class ExternalAiSlot(val label: String, val modelId: String) {
    SERVER_DEFAULT("서버 기본값", ""),
    GROQ("Groq", "groq"),
    OPENAI("OpenAI", "openai"),
    CEREBRAS("Cerebras", "cerebras"),
    OPENROUTER("OpenRouter", "openrouter"),
}

/** Languages the wearer can speak that the glasses have no pack for, heard and spoken by the phone. */
val SPEECH_LANGUAGES = listOf(
    "ru-RU", "uk-UA", "pl-PL", "cs-CZ", "ro-RO", "hu-HU", "el-GR", "sv-SE", "da-DK", "nb-NO", "fi-FI",
    "he-IL", "ar-SA", "vi-VN", "id-ID", "th-TH",
)

/** The waits offered: 20 is the glasses' own; their watchdog ends a turn still processing at 60. */
val ANSWER_WAITS = listOf(20, 30, 45, 55)

class AssistantConfigStore(context: Context) {

    private val prefs = context.getSharedPreferences("assistant", Context.MODE_PRIVATE).also { p ->
        ApiKeyFailover.attachPersistence(
            load = { slot ->
                runCatching {
                    val raw = p.getString("key_failover_$slot", null) ?: return@runCatching null
                    val o = org.json.JSONObject(raw)
                    KeyFailoverStatus(
                        activeSlot = o.optString("slot"),
                        primaryKeyFingerprint = o.optString("fp"),
                        usingBackup = o.optBoolean("backup"),
                        reason = o.optString("reason").takeIf { it.isNotEmpty() }?.let { FailoverReason.valueOf(it) },
                        nextRetryAtMs = o.optLong("nextRetryAtMs"),
                        limitRetryCount = o.optInt("limitRetryCount"),
                        lastPrimaryError = o.optString("lastErr"),
                        probing = false,
                        manualLock = o.optString("manualLock").takeIf { it.isNotEmpty() },
                        dailyExhausted = o.optBoolean("daily"),
                    )
                }.getOrNull()
            },
            save = { slot, s ->
                if (!s.usingBackup && s.manualLock == null) {
                    p.edit().remove("key_failover_$slot").apply()
                } else {
                    val raw = org.json.JSONObject()
                        .put("slot", s.activeSlot)
                        .put("fp", s.primaryKeyFingerprint)
                        .put("backup", s.usingBackup)
                        .put("reason", s.reason?.name.orEmpty())
                        .put("nextRetryAtMs", s.nextRetryAtMs)
                        .put("limitRetryCount", s.limitRetryCount)
                        .put("lastErr", s.lastPrimaryError)
                        .put("manualLock", s.manualLock.orEmpty())
                        .put("daily", s.dailyExhausted)
                        .toString()
                    p.edit().putString("key_failover_$slot", raw).apply()
                }
            },
        )
    }

    private val _config = MutableStateFlow(load())
    val config: StateFlow<AssistantConfig> = _config.asStateFlow()

    fun applyKeySwitchMode(mode: KeySwitchMode) {
        prefs.edit().putString("key_switch_mode", mode.name).apply()
        _config.update { it.copy(keySwitchMode = mode) }
    }


    private val _sessionVoices = MutableStateFlow(prefs.getStringSet(SESSION_VOICES, null).orEmpty().toSet())
    /** Voices the glasses spoke session turns in, where the phone speaks. */
    val sessionVoices: StateFlow<Set<String>> = _sessionVoices.asStateFlow()

    fun markSessionVoice(voice: String) = setSessionVoices { it + voice }

    /** A plain turn in [voice]: the glasses speak it again, as after Visor turned their session path off. */
    fun forgetSessionVoice(voice: String) = setSessionVoices { it - voice }

    private fun setSessionVoices(change: (Set<String>) -> Set<String>) {
        _sessionVoices.update(change)
        prefs.edit().putStringSet(SESSION_VOICES, _sessionVoices.value).apply()
    }

    /** The [Fields] found for an address and model, kept until either changes. */
    fun fields(key: String): Fields? = runCatching {
        JSONObject(prefs.getString(FIELDS, null) ?: return null).optJSONObject(key)
            ?.let { Fields(it.getBoolean("reasoning_off"), it.getBoolean("completion_tokens"), it.optBoolean("thinks")) }
    }.getOrNull()

    fun keep(key: String, fields: Fields) {
        val all = runCatching { JSONObject(prefs.getString(FIELDS, null) ?: "{}") }.getOrDefault(JSONObject())
        all.put(key, JSONObject().put("reasoning_off", fields.reasoningOff).put("completion_tokens", fields.completionTokens).put("thinks", fields.thinks))
        prefs.edit().putString(FIELDS, all.toString()).apply()
    }

    private val _noSearch = MutableStateFlow(prefs.getStringSet(NO_SEARCH, null).orEmpty().toSet())
    /** The provider and model pairs that refused a web search, so their answers go without it. */
    val noSearch: StateFlow<Set<String>> = _noSearch.asStateFlow()

    fun cannotSearch(c: AssistantConfig): Boolean = modelKey(c) in _noSearch.value

    fun markCannotSearch(c: AssistantConfig) = setNoSearch(_noSearch.value + modelKey(c))

    private fun setNoSearch(keys: Set<String>) {
        _noSearch.value = keys
        prefs.edit().putStringSet(NO_SEARCH, keys).apply()
    }

    private val _noAudio = MutableStateFlow(prefs.getStringSet(NO_AUDIO, null).orEmpty().toSet())
    /** The provider and model pairs that refused audio input, so their answers go from the transcript. */
    val noAudio: StateFlow<Set<String>> = _noAudio.asStateFlow()

    fun cannotHear(c: AssistantConfig): Boolean = modelKey(c) in _noAudio.value

    fun markCannotHear(c: AssistantConfig) = setNoAudio(_noAudio.value + modelKey(c))

    private fun setNoAudio(keys: Set<String>) {
        _noAudio.value = keys
        prefs.edit().putStringSet(NO_AUDIO, keys).apply()
    }

    /**
     * Another provider, with the key and models it had last time; the ones left keep theirs for the way back. A
     * ChatGPT sign-in stays with ChatGPT.
     */
    fun switchProvider(to: Provider) {
        val c = _config.value
        if (c.provider == to) return
        val slots = runCatching { JSONObject(prefs.getString(SLOTS, null) ?: "{}") }.getOrDefault(JSONObject())
        slots.put(
            c.provider.name,
            JSONObject()
                .put("key", c.apiKey)
                .put("backupKey", c.backupApiKey)
                .put("model", c.model)
                .put("lines", c.linesModel)
                .put("freeKey", c.freeApiKey)
                .put("freeModel", c.freeModel)
                .put("freeLines", c.freeLinesModel)
                .put("freeUrl", c.freeBaseUrl),
        )
        prefs.edit().putString(SLOTS, slots.toString()).apply()
        val slot = slots.optJSONObject(to.name)
        // If Live AI was sharing the old provider's key, keep that key on Live AI now that the main provider moved.
        val carriedLiveKey = if (c.liveProvider == c.provider && c.liveApiKey.isBlank()) c.apiKey else c.liveApiKey
        val carriedLiveUrl = if (c.liveProvider == Provider.OPENAI_COMPATIBLE && c.provider == Provider.OPENAI_COMPATIBLE) c.baseUrl else c.liveBaseUrl
        val freeChatKey = c.freeApiKey.ifBlank { c.backupApiKey }
        val carriedFreeLiveKey = if (c.freeLiveProvider == c.provider && c.freeLiveApiKey.isBlank()) freeChatKey else c.freeLiveApiKey
        val carriedFreeLiveUrl = if (c.freeLiveProvider == Provider.OPENAI_COMPATIBLE && c.provider == Provider.OPENAI_COMPATIBLE) c.freeBaseUrl.ifBlank { c.baseUrl } else c.freeLiveBaseUrl
        update {
            it.copy(
                provider = to,
                apiKey = slot?.optString("key").orEmpty(),
                backupApiKey = slot?.optString("backupKey").orEmpty(),
                model = slot?.optString("model").orEmpty(),
                linesModel = slot?.optString("lines").orEmpty(),
                freeApiKey = slot?.optString("freeKey").orEmpty(),
                freeModel = slot?.optString("freeModel").orEmpty(),
                freeLinesModel = slot?.optString("freeLines").orEmpty(),
                freeBaseUrl = slot?.optString("freeUrl").orEmpty(),
                liveApiKey = carriedLiveKey,
                liveBaseUrl = carriedLiveUrl,
                freeLiveApiKey = carriedFreeLiveKey,
                freeLiveBaseUrl = carriedFreeLiveUrl,
            )
        }
    }

    /** Another Live AI provider (or null for the main text model), keeping each provider's key, model and voice. */
    fun switchLiveProvider(to: Provider?) {
        val c = _config.value
        if (c.liveProvider == to) return
        val liveSlots = runCatching { JSONObject(prefs.getString(LIVE_SLOTS, null) ?: "{}") }.getOrDefault(JSONObject())
        c.liveProvider?.let { prev ->
            liveSlots.put(
                prev.name,
                JSONObject().put("key", c.effectiveLiveKey).put("model", c.liveModel).put("voice", c.liveVoice).put("url", c.effectiveLiveApi),
            )
            prefs.edit().putString(LIVE_SLOTS, liveSlots.toString()).apply()
        }
        if (to == null) {
            update { it.copy(liveProvider = null) }
            return
        }
        val slot = liveSlots.optJSONObject(to.name)
        val mainSlots = runCatching { JSONObject(prefs.getString(SLOTS, null) ?: "{}") }.getOrDefault(JSONObject())
        val key = slot?.optString("key").orEmpty().ifBlank { mainSlots.optJSONObject(to.name)?.optString("key").orEmpty() }
        update {
            it.copy(
                liveProvider = to,
                liveApiKey = key,
                liveModel = slot?.optString("model").orEmpty(),
                liveVoice = slot?.optString("voice").orEmpty(),
                liveBaseUrl = if (to == Provider.OPENAI_COMPATIBLE) slot?.optString("url")?.takeIf { u -> u.isNotBlank() } ?: it.liveBaseUrl else it.liveBaseUrl,
            )
        }
    }

    /** Another Free-tier Live AI provider, keeping its own key, model, voice and URL separate from paid slots. */
    fun switchFreeLiveProvider(to: Provider?) {
        val c = _config.value
        if (c.freeLiveProvider == to) return
        val freeLiveSlots = runCatching { JSONObject(prefs.getString(FREE_LIVE_SLOTS, null) ?: "{}") }.getOrDefault(JSONObject())
        c.freeLiveProvider?.let { prev ->
            freeLiveSlots.put(
                prev.name,
                JSONObject()
                    .put("key", c.freeLiveApiKey)
                    .put("model", c.freeLiveModel)
                    .put("voice", c.freeLiveVoice)
                    .put("url", c.freeLiveBaseUrl),
            )
            prefs.edit().putString(FREE_LIVE_SLOTS, freeLiveSlots.toString()).apply()
        }
        if (to == null) {
            update { it.copy(freeLiveProvider = null) }
            return
        }
        val slot = freeLiveSlots.optJSONObject(to.name)
        update {
            it.copy(
                freeLiveProvider = to,
                freeLiveApiKey = slot?.optString("key").orEmpty(),
                freeLiveModel = slot?.optString("model").orEmpty(),
                freeLiveVoice = slot?.optString("voice").orEmpty(),
                freeLiveBaseUrl = if (to == Provider.OPENAI_COMPATIBLE) {
                    slot?.optString("url")?.takeIf { u -> u.isNotBlank() } ?: it.freeLiveBaseUrl
                } else it.freeLiveBaseUrl,
            )
        }
    }

    /** Every provider's saved key and models, including the active one, for an encrypted backup. */
    fun exportSlots(): JSONObject {
        val slots = runCatching { JSONObject(prefs.getString(SLOTS, null) ?: "{}") }.getOrDefault(JSONObject())
        val c = _config.value
        slots.put(
            c.provider.name,
            JSONObject()
                .put("key", c.apiKey)
                .put("backupKey", c.backupApiKey)
                .put("model", c.model)
                .put("lines", c.linesModel)
                .put("freeKey", c.freeApiKey)
                .put("freeModel", c.freeModel)
                .put("freeLines", c.freeLinesModel)
                .put("freeUrl", c.freeBaseUrl),
        )
        return slots
    }

    /** Merges saved provider slots from an encrypted backup. */
    fun importSlots(incoming: JSONObject) {
        val slots = runCatching { JSONObject(prefs.getString(SLOTS, null) ?: "{}") }.getOrDefault(JSONObject())
        for (name in incoming.keys()) {
            val o = incoming.optJSONObject(name) ?: continue
            if (Provider.entries.none { it.name == name }) continue
            val prev = slots.optJSONObject(name)
            slots.put(
                name,
                JSONObject()
                    .put("key", o.optString("key"))
                    .put("model", o.optString("model"))
                    .put("lines", o.optString("lines"))
                    .put("backupKey", if (o.has("backupKey")) o.optString("backupKey") else prev?.optString("backupKey").orEmpty())
                    .put("freeKey", if (o.has("freeKey")) o.optString("freeKey") else prev?.optString("freeKey").orEmpty())
                    .put("freeModel", if (o.has("freeModel")) o.optString("freeModel") else prev?.optString("freeModel").orEmpty())
                    .put("freeLines", if (o.has("freeLines")) o.optString("freeLines") else prev?.optString("freeLines").orEmpty())
                    .put("freeUrl", if (o.has("freeUrl")) o.optString("freeUrl") else prev?.optString("freeUrl").orEmpty()),
            )
        }
        prefs.edit().putString(SLOTS, slots.toString()).apply()
    }

    /** Every Live AI provider's saved key, model, voice and URL, including the active one, for an encrypted backup. */
    fun exportLiveSlots(): JSONObject {
        val slots = runCatching { JSONObject(prefs.getString(LIVE_SLOTS, null) ?: "{}") }.getOrDefault(JSONObject())
        val c = _config.value
        c.liveProvider?.let { p ->
            slots.put(
                p.name,
                JSONObject().put("key", c.effectiveLiveKey).put("model", c.liveModel).put("voice", c.liveVoice).put("url", c.effectiveLiveApi),
            )
        }
        return slots
    }

    /** Merges saved Live AI provider slots from an encrypted backup. */
    fun importLiveSlots(incoming: JSONObject) {
        val slots = runCatching { JSONObject(prefs.getString(LIVE_SLOTS, null) ?: "{}") }.getOrDefault(JSONObject())
        for (name in incoming.keys()) {
            val o = incoming.optJSONObject(name) ?: continue
            if (Provider.entries.none { it.name == name && it.live }) continue
            slots.put(
                name,
                JSONObject()
                    .put("key", o.optString("key"))
                    .put("model", o.optString("model"))
                    .put("voice", o.optString("voice"))
                    .put("url", o.optString("url")),
            )
        }
        prefs.edit().putString(LIVE_SLOTS, slots.toString()).apply()
    }

    /** Every Free-tier Live AI provider's saved key, model, voice and URL, including the active one, for an encrypted backup. */
    fun exportFreeLiveSlots(): JSONObject {
        val slots = runCatching { JSONObject(prefs.getString(FREE_LIVE_SLOTS, null) ?: "{}") }.getOrDefault(JSONObject())
        val c = _config.value
        c.freeLiveProvider?.let { p ->
            slots.put(
                p.name,
                JSONObject()
                    .put("key", c.freeLiveApiKey)
                    .put("model", c.freeLiveModel)
                    .put("voice", c.freeLiveVoice)
                    .put("url", c.freeLiveBaseUrl),
            )
        }
        return slots
    }

    /** Merges saved Free-tier Live AI provider slots from an encrypted backup. */
    fun importFreeLiveSlots(incoming: JSONObject) {
        val slots = runCatching { JSONObject(prefs.getString(FREE_LIVE_SLOTS, null) ?: "{}") }.getOrDefault(JSONObject())
        for (name in incoming.keys()) {
            val o = incoming.optJSONObject(name) ?: continue
            if (Provider.entries.none { it.name == name && it.live }) continue
            slots.put(
                name,
                JSONObject()
                    .put("key", o.optString("key"))
                    .put("model", o.optString("model"))
                    .put("voice", o.optString("voice"))
                    .put("url", o.optString("url")),
            )
        }
        prefs.edit().putString(FREE_LIVE_SLOTS, slots.toString()).apply()
    }

    /** Switch home routing mode without toggling assistant enabled state. */
    fun setRoutingMode(mode: RoutingMode) = update { it.copy(routingMode = mode) }

    /** Switch OCI external AI slot without toggling assistant enabled state. */
    fun setExternalAiSlot(slot: ExternalAiSlot) = update { it.copy(externalAiSlot = slot) }

    fun update(change: (AssistantConfig) -> AssistantConfig) {
        val before = _config.value
        val next = change(before)
        // Turned on again, search and audio are tried again with every model.
        if (next.webSearch && !before.webSearch && _noSearch.value.isNotEmpty()) setNoSearch(emptySet())
        if (next.audioInput && !before.audioInput && _noAudio.value.isNotEmpty()) setNoAudio(emptySet())
        // What a server took holds for the address and models it was found with.
        val moved = next.provider != before.provider || next.baseUrl != before.baseUrl || next.model != before.model ||
            next.linesModel != before.linesModel
        prefs.edit()
            .apply { if (moved) remove(FIELDS) }
            .putBoolean("enabled", next.enabled)
            .putString("provider", next.provider.name)
            .putString("api_key", next.apiKey)
            .putString("backup_api_key", next.backupApiKey)
            .putString("free_api_key", next.freeApiKey)
            .putString("free_model", next.freeModel)
            .putString("free_lines_model", next.freeLinesModel)
            .putString("free_base_url", next.freeBaseUrl)
            .putString("free_live_provider", next.freeLiveProvider?.name.orEmpty())
            .putString("free_live_api_key", next.freeLiveApiKey)
            .putString("free_live_base_url", next.freeLiveBaseUrl)
            .putString("free_live_model", next.freeLiveModel)
            .putString("free_live_voice", next.freeLiveVoice)
            .putString("translate_provider", next.translateProvider?.name.orEmpty())
            .putString("translate_api_key", next.translateApiKey)
            .putString("translate_base_url", next.translateBaseUrl)
            .putString("translate_model", next.translateModel)
            .putString("translate_voice", next.translateVoice)
            .putString("free_translate_provider", next.freeTranslateProvider?.name.orEmpty())
            .putString("free_translate_api_key", next.freeTranslateApiKey)
            .putString("free_translate_base_url", next.freeTranslateBaseUrl)
            .putString("free_translate_model", next.freeTranslateModel)
            .putString("free_translate_voice", next.freeTranslateVoice)
            .putString("translate_source_lang", next.translateSourceLang)
            .putString("translate_target_lang", next.translateTargetLang)
            .putBoolean("translate_offline_stt", next.translateOfflineStt)
            .putBoolean("diag_wav_enabled", next.diagWavEnabled)
            .putFloat("translate_speed", next.translateSpeed.coerceIn(0.85f, 1.25f))
            .putFloat("translate_pitch", next.translatePitch.coerceIn(0.90f, 1.10f))
            .putString("key_switch_mode", next.keySwitchMode.name)
            .putBoolean("auto_key_switch", next.autoKeySwitch)
            .putInt("key_retry_minutes", next.keyRetryMinutes)
            .putString("model", next.model)
            .putString("lines_model", next.linesModel)
            .putString("base_url", next.baseUrl)
            .putBoolean("web_search", next.webSearch)
            .putBoolean("live_web_search", next.liveWebSearch)
            .putBoolean("audio_input", next.audioInput)
            .putBoolean("vision", next.vision)
            .putBoolean("always_photo", next.alwaysPhoto)
            .putBoolean("smart_frame_gating", next.smartFrameGating)
            .putFloat("smart_frame_diff", next.smartFrameDiff)
            .putBoolean("voice_photos", next.voicePhotos)
            .putString("tts", next.tts.name)
            .putString("tts_base_url", next.ttsBaseUrl)
            .putString("tts_api_key", next.ttsApiKey)
            .putString("tts_model", next.ttsModel)
            .putString("tts_voice", next.ttsVoice)
            .putString("local_tts_model", next.localTtsModel)
            .putString("local_tts_voice", next.localTtsVoice)
            .putFloat("local_tts_speed", next.localTtsSpeed.coerceIn(0.75f, 1.35f))
            .putFloat("local_tts_pitch", next.localTtsPitch.coerceIn(0.88f, 1.12f))
            .putInt("local_tts_num_steps", next.localTtsNumSteps.coerceIn(3, 12))
            .putString("phone_tts_engine", next.phoneTtsEngine)
            .putString("phone_tts_voice", next.phoneTtsVoice)
            .putFloat("phone_tts_speed", next.phoneTtsSpeed.coerceIn(0.75f, 1.35f))
            .putFloat("phone_tts_pitch", next.phoneTtsPitch.coerceIn(0.85f, 1.15f))
            .putString("edge_tts_voice", next.edgeTtsVoice)
            .putFloat("edge_tts_speed", next.edgeTtsSpeed.coerceIn(0.75f, 1.35f))
            .putFloat("edge_tts_pitch", next.edgeTtsPitch.coerceIn(0.85f, 1.15f))
            .putString("phrase_base_url", next.phraseBaseUrl)
            .putString("phrase_api_key", next.phraseApiKey)
            .putString("kakao_rest_api_key", next.kakaoRestApiKey)
            .putString("google_maps_api_key", next.googleMapsApiKey)
            .putString("phrase_model", next.phraseModel)
            .putBoolean("quiet_after_actions", next.quietAfterActions)
            .putString("speech_language", next.speechLanguage)
            .putString("instructions", next.instructions)
            .putInt("memory_minutes", next.memoryMinutes)
            .putInt("answer_wait_s", next.answerWaitSeconds)
            .putString("chatgpt", next.chatGpt)
            .putString("live_provider", next.liveProvider?.name.orEmpty())
            .putString("live_api_key", next.liveApiKey)
            .putString("live_base_url", next.liveBaseUrl)
            .putString("live_model", next.liveModel)
            .putString("live_voice", next.liveVoice)
            .putString("routing_mode", next.routingMode.name)
            .putString("external_ai_slot", next.externalAiSlot.name)
            .apply()
        _config.value = next
    }

    private fun load(): AssistantConfig {
        val d = AssistantConfig()
        val baseUrl = prefs.getString("base_url", d.baseUrl).orEmpty()
        val provider = runCatching { Provider.valueOf(prefs.getString("provider", null).orEmpty()) }.getOrDefault(d.provider)
        val liveBaseUrl = prefs.getString("live_base_url", d.liveBaseUrl).orEmpty()
        val rawLiveProvider = prefs.getString("live_provider", "").orEmpty()
            .takeIf { it.isNotEmpty() }
            ?.let { runCatching { Provider.valueOf(it) }.getOrNull() }
            ?.takeIf { it.live }
        val liveProvider = if (rawLiveProvider == Provider.OPENAI_COMPATIBLE) Provider.at(liveBaseUrl)?.takeIf { it.live } ?: rawLiveProvider else rawLiveProvider
        return AssistantConfig(
        keySwitchMode = runCatching { KeySwitchMode.valueOf(prefs.getString("key_switch_mode", null) ?: "") }.getOrDefault(KeySwitchMode.AUTO_PAID_FIRST),
            enabled = prefs.getBoolean("enabled", d.enabled),
            // A known service's address typed in by hand is that service's preset.
            provider = if (provider == Provider.OPENAI_COMPATIBLE) Provider.at(baseUrl) ?: provider else provider,
            apiKey = prefs.getString("api_key", d.apiKey).orEmpty(),
            backupApiKey = prefs.getString("backup_api_key", d.backupApiKey).orEmpty(),
            freeApiKey = prefs.getString("free_api_key", d.freeApiKey).orEmpty(),
            freeModel = migrateGeminiChatModel(prefs.getString("free_model", d.freeModel).orEmpty()),
            freeLinesModel = migrateGeminiChatModel(prefs.getString("free_lines_model", d.freeLinesModel).orEmpty()),
            freeBaseUrl = prefs.getString("free_base_url", d.freeBaseUrl).orEmpty(),
            freeLiveProvider = prefs.getString("free_live_provider", "").orEmpty().takeIf { it.isNotBlank() }?.let { runCatching { Provider.valueOf(it) }.getOrNull() },
            freeLiveApiKey = prefs.getString("free_live_api_key", d.freeLiveApiKey).orEmpty(),
            freeLiveBaseUrl = prefs.getString("free_live_base_url", d.freeLiveBaseUrl).orEmpty(),
            freeLiveModel = migrateGeminiLiveModel(prefs.getString("free_live_model", d.freeLiveModel).orEmpty()),
            freeLiveVoice = prefs.getString("free_live_voice", d.freeLiveVoice).orEmpty(),
            translateProvider = prefs.getString("translate_provider", "").orEmpty().takeIf { it.isNotBlank() }?.let { runCatching { Provider.valueOf(it) }.getOrNull() },
            translateApiKey = prefs.getString("translate_api_key", d.translateApiKey).orEmpty(),
            translateBaseUrl = prefs.getString("translate_base_url", d.translateBaseUrl).orEmpty(),
            translateModel = migrateGeminiLiveModel(prefs.getString("translate_model", d.translateModel).orEmpty()),
            translateVoice = prefs.getString("translate_voice", d.translateVoice).orEmpty(),
            freeTranslateProvider = prefs.getString("free_translate_provider", "").orEmpty().takeIf { it.isNotBlank() }?.let { runCatching { Provider.valueOf(it) }.getOrNull() },
            freeTranslateApiKey = prefs.getString("free_translate_api_key", d.freeTranslateApiKey).orEmpty(),
            freeTranslateBaseUrl = prefs.getString("free_translate_base_url", d.freeTranslateBaseUrl).orEmpty(),
            freeTranslateModel = migrateGeminiLiveModel(prefs.getString("free_translate_model", d.freeTranslateModel).orEmpty()),
            freeTranslateVoice = prefs.getString("free_translate_voice", d.freeTranslateVoice).orEmpty(),
            translateSourceLang = prefs.getString("translate_source_lang", d.translateSourceLang).orEmpty().ifBlank { "auto" },
            translateTargetLang = prefs.getString("translate_target_lang", d.translateTargetLang).orEmpty().ifBlank { "ko-KR" },
            translateOfflineStt = prefs.getBoolean("translate_offline_stt", d.translateOfflineStt),
            diagWavEnabled = prefs.getBoolean("diag_wav_enabled", d.diagWavEnabled),
            translateSpeed = prefs.getFloat("translate_speed", d.translateSpeed).coerceIn(0.85f, 1.25f),
            translatePitch = prefs.getFloat("translate_pitch", d.translatePitch).coerceIn(0.90f, 1.10f),
            autoKeySwitch = prefs.getBoolean("auto_key_switch", d.autoKeySwitch),
            keyRetryMinutes = prefs.getInt("key_retry_minutes", d.keyRetryMinutes).coerceIn(1, 240),
            model = migrateGeminiChatModel(prefs.getString("model", d.model).orEmpty()),
            linesModel = migrateGeminiChatModel(prefs.getString("lines_model", d.linesModel).orEmpty()),
            baseUrl = baseUrl,
            webSearch = prefs.getBoolean("web_search", d.webSearch),
            liveWebSearch = prefs.getBoolean("live_web_search", d.liveWebSearch).let { saved ->
                if (!prefs.getBoolean("live_search_v1", false)) {
                    prefs.edit().putBoolean("live_web_search", true).putBoolean("live_search_v1", true).apply()
                    true
                } else {
                    saved
                }
            },
            audioInput = prefs.getBoolean("audio_input", d.audioInput),
            vision = prefs.getBoolean("vision", d.vision),
            alwaysPhoto = prefs.getBoolean("always_photo", d.alwaysPhoto),
            smartFrameGating = prefs.getBoolean("smart_frame_gating", d.smartFrameGating),
            smartFrameDiff = prefs.getFloat("smart_frame_diff", d.smartFrameDiff).coerceIn(3f, 25f),
            voicePhotos = prefs.getBoolean("voice_photos", d.voicePhotos),
            // Before "tts", a boolean chose the glasses' voice or the phone's.
            tts = prefs.getString("tts", null)?.let { runCatching { TtsPath.valueOf(it) }.getOrNull() }
                ?: if (prefs.getBoolean("glasses_voice", true)) TtsPath.GLASSES else TtsPath.PHONE,
            ttsBaseUrl = prefs.getString("tts_base_url", d.ttsBaseUrl).orEmpty(),
            ttsApiKey = prefs.getString("tts_api_key", d.ttsApiKey).orEmpty(),
            ttsModel = prefs.getString("tts_model", d.ttsModel).orEmpty(),
            ttsVoice = prefs.getString("tts_voice", d.ttsVoice).orEmpty(),
            localTtsModel = prefs.getString("local_tts_model", d.localTtsModel).orEmpty(),
            localTtsVoice = prefs.getString("local_tts_voice", d.localTtsVoice).orEmpty(),
            localTtsSpeed = prefs.getFloat("local_tts_speed", d.localTtsSpeed).coerceIn(0.75f, 1.35f),
            localTtsPitch = prefs.getFloat("local_tts_pitch", d.localTtsPitch).coerceIn(0.88f, 1.12f).let { rawPitch ->
                if (!prefs.getBoolean("local_tts_perf_v1", false) && rawPitch in 0.98f..1.03f && rawPitch != 1.0f) {
                    prefs.edit().putFloat("local_tts_pitch", 1.0f).apply()
                    1.0f
                } else {
                    rawPitch
                }
            },
            localTtsNumSteps = prefs.getInt("local_tts_num_steps", d.localTtsNumSteps).coerceIn(3, 12).let { rawSteps ->
                if (!prefs.getBoolean("local_tts_perf_v1", false)) {
                    val nextSteps = if (rawSteps > 5) 4 else rawSteps
                    prefs.edit()
                        .putInt("local_tts_num_steps", nextSteps)
                        .putBoolean("local_tts_perf_v1", true)
                        .apply()
                    nextSteps
                } else {
                    rawSteps
                }
            },
            phoneTtsEngine = prefs.getString("phone_tts_engine", d.phoneTtsEngine).orEmpty(),
            phoneTtsVoice = prefs.getString("phone_tts_voice", d.phoneTtsVoice).orEmpty(),
            phoneTtsSpeed = prefs.getFloat("phone_tts_speed", d.phoneTtsSpeed).coerceIn(0.75f, 1.35f),
            phoneTtsPitch = prefs.getFloat("phone_tts_pitch", d.phoneTtsPitch).coerceIn(0.85f, 1.15f),
            edgeTtsVoice = prefs.getString("edge_tts_voice", d.edgeTtsVoice).orEmpty().ifBlank { DEFAULT_EDGE_KOREAN_VOICE },
            edgeTtsSpeed = prefs.getFloat("edge_tts_speed", d.edgeTtsSpeed).coerceIn(0.75f, 1.35f),
            edgeTtsPitch = prefs.getFloat("edge_tts_pitch", d.edgeTtsPitch).coerceIn(0.85f, 1.15f),
            phraseBaseUrl = prefs.getString("phrase_base_url", d.phraseBaseUrl).orEmpty(),
            phraseApiKey = prefs.getString("phrase_api_key", d.phraseApiKey).orEmpty(),
            kakaoRestApiKey = prefs.getString("kakao_rest_api_key", d.kakaoRestApiKey).orEmpty(),
            googleMapsApiKey = prefs.getString("google_maps_api_key", d.googleMapsApiKey).orEmpty(),
            phraseModel = prefs.getString("phrase_model", d.phraseModel).orEmpty(),
            quietAfterActions = prefs.getBoolean("quiet_after_actions", d.quietAfterActions),
            speechLanguage = prefs.getString("speech_language", d.speechLanguage).orEmpty(),
            instructions = prefs.getString("instructions", d.instructions).orEmpty(),
            memoryMinutes = prefs.getInt("memory_minutes", d.memoryMinutes),
            answerWaitSeconds = prefs.getInt("answer_wait_s", d.answerWaitSeconds),
            chatGpt = prefs.getString("chatgpt", d.chatGpt).orEmpty(),
            liveProvider = liveProvider,
            liveApiKey = prefs.getString("live_api_key", d.liveApiKey).orEmpty(),
            liveBaseUrl = liveBaseUrl,
            liveModel = migrateGeminiLiveModel(prefs.getString("live_model", d.liveModel).orEmpty()),
            liveVoice = prefs.getString("live_voice", d.liveVoice).orEmpty(),
            routingMode = prefs.getString("routing_mode", null)
                ?.let { runCatching { RoutingMode.valueOf(it) }.getOrNull() }
                ?.takeUnless { it == RoutingMode.MULTI_AI_SYNTHESIS }
                ?: d.routingMode,
            externalAiSlot = prefs.getString("external_ai_slot", null)
                ?.let { runCatching { ExternalAiSlot.valueOf(it) }.getOrNull() }
                ?: d.externalAiSlot,
        )
    }

    private companion object {
        const val FIELDS = "server_fields"
        const val SESSION_VOICES = "session_voices"
        const val NO_SEARCH = "no_search"
        const val NO_AUDIO = "no_audio"
        const val SLOTS = "provider_slots"
        const val LIVE_SLOTS = "live_provider_slots"
        const val FREE_LIVE_SLOTS = "free_live_slots"

        fun modelKey(c: AssistantConfig) = "${c.provider.name} ${c.answerModel}"
    }
}

const val LIVE_VOICE_LOCAL = "local"

/** True when Live AI or Translate voice is set to use the on-device offline TTS engine. */
fun isLocalLiveVoice(id: String): Boolean = id.trim().equals(LIVE_VOICE_LOCAL, ignoreCase = true)

private val runtimeAudioOnlyLiveModels = java.util.Collections.synchronizedSet(HashSet<String>())

fun markAudioOnlyLiveModel(modelId: String) {
    val norm = "models/" + modelId.trim().removePrefix("models/").lowercase(java.util.Locale.ROOT)
    if (norm.length > 7) runtimeAudioOnlyLiveModels.add(norm)
}

fun seedAudioOnlyLiveModels(models: Set<String>) {
    models.forEach(::markAudioOnlyLiveModel)
}

fun isAudioOnlyGeminiLiveModel(model: String, extraAudioOnly: Set<String> = emptySet()): Boolean {
    val raw = model.trim().removePrefix("models/").lowercase(java.util.Locale.ROOT)
    if (raw.isEmpty()) return false
    val norm = "models/$raw"
    if (raw == "gemini-4-live" || "native-audio" in raw) return true
    val runtimeHit = synchronized(runtimeAudioOnlyLiveModels) {
        runtimeAudioOnlyLiveModels.any { it.equals(norm, ignoreCase = true) }
    }
    if (runtimeHit) return true
    return extraAudioOnly.any {
        ("models/" + it.trim().removePrefix("models/").lowercase(java.util.Locale.ROOT)) == norm
    }
}

fun isLocalLiveVoiceUnsupported(
    provider: Provider?,
    model: String,
    isTranslate: Boolean = false,
    offlineStt: Boolean = false,
    extraAudioOnly: Set<String> = emptySet(),
): Boolean {
    if (provider != Provider.GEMINI) return false
    if (isTranslate && offlineStt) return false
    val effective = model.trim().ifBlank {
        if (isTranslate) "gemini-4-live-translate" else provider.liveDefaultModel
    }
    val low = effective.lowercase(java.util.Locale.ROOT)
    if ("translate" in low) return true
    return isAudioOnlyGeminiLiveModel(effective, extraAudioOnly)
}

/** Normalizes a Gemini TTS / Live voice ID to canonical casing, or empty if unrecognized. */
fun normalizeGeminiVoiceId(id: String): String {
    val clean = id.trim()
    if (clean.isEmpty()) return ""
    return KOREAN_TTS_PRESETS.firstOrNull { it.id.equals(clean, ignoreCase = true) }?.id
        ?: GEMINI_TTS_VOICES.firstOrNull { it.equals(clean, ignoreCase = true) }
        ?: ""
}

/** All selectable Gemini voices, with Korean-friendly presets first. */
fun geminiLiveVoiceIds(): List<String> =
    (KOREAN_TTS_PRESETS.map { it.id } + GEMINI_TTS_VOICES).distinct()

private fun migrateGeminiChatModel(raw: String): String {
    val clean = raw.trim().removePrefix("models/")
    return when (clean.lowercase(java.util.Locale.US)) {
        "gemini-2.0-flash",
        "gemini-2.0-flash-lite",
        "gemini-2.5-flash-lite-preview-09-2025",
        "gemini-3.1-flash-lite-preview" -> "gemini-3.5-flash-lite"
        "gemini-3-pro-preview" -> "gemini-3.1-pro-preview"
        else -> raw
    }
}

private fun migrateGeminiLiveModel(raw: String): String {
    val clean = raw.trim().removePrefix("models/")
    return when (clean.lowercase(java.util.Locale.US)) {
        "gemini-2.5-flash-native-audio-latest" -> "gemini-live-1"
        else -> raw
    }
}
