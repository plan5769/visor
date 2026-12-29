package com.macedonga.visor.core.assistant

import android.content.Context
import com.macedonga.visor.core.assistant.mcp.ToolAction
import kotlinx.coroutines.channels.Channel
import com.macedonga.visor.core.connection.objects
import java.net.URLEncoder
import java.util.Base64
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject

/** Playout and diary sink for a [LiveModelSession]. */
internal interface LivePlayout {
    fun recordTurn(
        turnId: String,
        startedAt: Long,
        question: String,
        answer: String,
        photo: ByteArray?,
        remembered: List<String>,
        actions: List<ToolAction>,
    )

    fun pushAudio(turnId: String, samples: ShortArray, rate: Int, question: String, answer: String)

    fun finishAudio(turnId: String)

    suspend fun awaitAudioIdle()

    val isSpeaking: Boolean

    fun interrupt()

    fun release() {}

    fun recordTxPcm(pcmBytes: ByteArray, rate: Int) {}

    fun note(text: String)
}

internal enum class LiveProtocol { GEMINI, OPENAI_GPT_LIVE, OPENAI_REALTIME }

internal fun liveProtocolFor(provider: Provider, model: String): LiveProtocol = when {
    provider == Provider.GEMINI -> LiveProtocol.GEMINI
    model.trim().lowercase().startsWith("gpt-live") -> LiveProtocol.OPENAI_GPT_LIVE
    else -> LiveProtocol.OPENAI_REALTIME
}

internal fun toWsBase(httpBase: String): String {
    val s = httpBase.trim().trimEnd('/')
    return when {
        s.startsWith("wss://", ignoreCase = true) || s.startsWith("ws://", ignoreCase = true) -> s
        s.startsWith("https://", ignoreCase = true) -> "wss://" + s.substring(8)
        s.startsWith("http://", ignoreCase = true) -> "ws://" + s.substring(7)
        else -> "wss://$s"
    }
}

/**
 * A bidirectional WebSocket audio-to-audio session for Live AI across Gemini Live (`BidiGenerateContent`),
 * OpenAI GPT-Live (`/v1/live/sessions`), and OpenAI / Grok / compatible Realtime (`/v1/realtime`).
 */
internal class LiveModelSession(
    parentScope: CoroutineScope,
    private val config: AssistantConfig,
    private val locale: Locale,
    private val toolset: LiveToolset,
    private val playout: LivePlayout,
    private val frameProvider: suspend () -> ByteArray?,
    private val onSessionFailed: (String) -> Unit = {},
    private val wsUrlOverride: String? = null,
    httpClient: OkHttpClient = defaultWsClient,
    private val systemPromptOverride: String? = null,
    private val onUserTranscript: (String) -> Boolean = { false },
    private val localSynthesizer: (suspend (String) -> SpeechPcm)? = null,
    private val translationTargetCode: String = "ko",
    private val offlineSttContext: Context? = null,
    private val offlineSttLocale: Locale? = null,
    private val offlineTranslator: (suspend (String) -> String)? = null,
    private val isTranslateSession: Boolean = false,
    private val fallbackConfig: AssistantConfig? = null,
    private val failoverController: ApiKeyFailoverController? = null,
    private val failoverSlotId: String? = null,
    private val failoverPrimaryKey: String? = null,
    private val failoverBaseCreditMinutes: Int = 15,
    private val videoIntervalMsProvider: () -> Long = { GEMINI_VIDEO_INTERVAL_MS },
    private val smartGatingProvider: () -> Pair<Boolean, Float> = { true to SMART_FRAME_DIFF_THRESHOLD },
    private val isLiveCameraOnProvider: () -> Boolean = { false },
    private val onLowLightChanged: (Boolean) -> Unit = {},
) {
    @Volatile private var lastCommandTurn: Any? = null
    @Volatile private var lastLookAtViewAtMs = 0L
    private val failoverLock = Any()
    @Volatile private var switchedToFallback = false
    @Volatile private var activeCfg: AssistantConfig = config
    @Volatile private var provider = checkNotNull(config.liveProvider) { "no live provider set" }
    @Volatile private var model = config.effectiveLiveModel
    @Volatile private var protocol = liveProtocolFor(provider, model)
    @Volatile private var isDedicatedTranslate = "translate" in model.lowercase()
    private val useOfflineSttTranslate =
        config.translateOfflineStt && offlineSttContext != null && offlineSttLocale != null && offlineTranslator != null && localSynthesizer != null
    private val useLocalTts = (useOfflineSttTranslate || isLocalLiveVoice(config.liveVoice)) && localSynthesizer != null
    // Force-AUDIO models (e.g. gemini-4-live) play native 24kHz PCM directly instead of discarding it and re-synthesizing.
    private val activeLocalTts: Boolean
        get() = useOfflineSttTranslate || (useLocalTts && (protocol != LiveProtocol.GEMINI || sentTextModality))
    internal val isUsingLocalTts: Boolean get() = activeLocalTts
    internal val activeVoiceName: String get() = voice.ifBlank { "default" }
    private var vadWasSpeech = false
    private val pendingGatePcm = ArrayDeque<Pair<ByteArray, Int>>()
    private var pendingGateBytes = 0
    @Volatile private var voice = if (protocol == LiveProtocol.GEMINI && isLocalLiveVoice(config.liveVoice)) {
        normalizeGeminiVoiceId(config.ttsVoice).ifBlank { "Kore" }
    } else {
        config.effectiveLiveVoice
    }
    @Volatile private var localTtsJob: Job? = null
    private var offlineEars: GlassesEars? = null
    @Volatile private var offlineEmittedPrefix: String = ""
    @Volatile private var offlinePartialJob: Job? = null
    private val uplinkVad = VoiceActivityGate(sampleRate = 16_000, hangoverMs = if (isTranslateSession) 450L else 650L)
    private val vadPreroll = ArrayDeque<ShortArray>()
    private var vadPrerollSamples = 0
    @Volatile private var lastUplinkSendAtMs: Long = 0L
    @Volatile private var lastVoiceActivityAtMs: Long = 0L
    private val vadSkippedChunks = AtomicInteger(0)
    private val pendingTtsText = StringBuilder()
    private var streamedTtsInTurn = false
    private val cancelledTtsTurns = LinkedHashSet<String>()
    private val ttsQueue = Channel<Triple<String, String, String>>(Channel.UNLIMITED)
    private var ttsWorkerJob: Job? = null
    @Volatile private var key = config.effectiveLiveKey
    @Volatile private var api = config.effectiveLiveApi
    private val vision = config.vision && provider != Provider.GROK
    private val webSearch = !isTranslateSession && config.liveWebSearch && (provider == Provider.GEMINI || provider == Provider.OPENAI || provider == Provider.GROK)
    @Volatile private var isFreeGeminiKey: Boolean =
        provider == Provider.GEMINI && (
            config.isManualFree ||
                (config.freeApiKey.isNotBlank() && key.trim() == config.freeApiKey.trim()) ||
                (config.backupApiKey.isNotBlank() && key.trim() == config.backupApiKey.trim())
            )

    private fun isQuotaText(text: String, httpCode: Int? = null): Boolean {
        if (httpCode == 429 || httpCode == 402) return true
        val low = text.lowercase(Locale.US)
        return listOf(
            "quota", "billing", "429", "402", "resource_exhausted",
            "depleted", "credits", "rate limit", "rate_limit", "too many requests",
            "perday", "per_day", "per day", "perminute", "per_minute", "per minute",
            "limit: 0",
        ).any { it in low }
    }

    private fun tryFailoverToPaid(detail: String, httpCode: Int? = null): Boolean {
        val fb = fallbackConfig ?: return false
        val ctrl = failoverController ?: return false
        val slot = failoverSlotId ?: return false
        val pKey = failoverPrimaryKey ?: return false
        if (closed.get()) return false
        synchronized(failoverLock) {
            if (switchedToFallback || closed.get()) return false
            switchedToFallback = true
        }
        val reason = if (
            httpCode == 402 || listOf("credit", "billing", "prepayment", "depleted", "insufficient_quota")
                .any { detail.contains(it, ignoreCase = true) }
        ) {
            FailoverReason.CREDIT
        } else {
            FailoverReason.LIMIT
        }
        ctrl.onPrimaryFailoverRefusal(
            slotId = slot,
            primaryKey = pKey,
            reason = reason,
            baseCreditMinutes = failoverBaseCreditMinutes,
            detail = detail,
            freeFirst = true,
        )
        val qScope = FreeUsageReporter.inferExhaustedScope(detail)
        reportGeminiLiveFreeUsage(
            tokens = 0,
            requests = if (qScope == "turn") 1 else 0,
            exhausted = true,
            exhaustedScope = qScope,
        )
        val oldWs = ws
        ws = null
        runCatching { oldWs?.cancel() }
        resumptionHandle = null
        goAwayReconnects = 0
        val nextProvider = fb.liveProvider ?: provider
        val nextModel = fb.effectiveLiveModel.ifBlank { model }
        val nextProtocol = liveProtocolFor(nextProvider, nextModel)
        activeCfg = fb
        provider = nextProvider
        model = nextModel
        protocol = nextProtocol
        isDedicatedTranslate = "translate" in nextModel.lowercase()
        voice = if (nextProtocol == LiveProtocol.GEMINI && isLocalLiveVoice(fb.liveVoice)) {
            normalizeGeminiVoiceId(fb.ttsVoice).ifBlank { "Kore" }
        } else {
            fb.effectiveLiveVoice
        }
        key = fb.effectiveLiveKey
        api = fb.effectiveLiveApi
        isFreeGeminiKey = false
        playout.note("Live AI: 무료 한도 소진 → 유료 자동 전환 ($nextModel)")
        playout.note("Live AI quota detail: ${detail.take(220)}")
        if (detail.length > 220) playout.note("Live AI quota tail: ${detail.takeLast(220)}")
        connect(resuming = readyDeferred.isCompleted)
        return true
    }
    private fun tryFallbackTextToAudio(reason: String, expectWs: WebSocket? = ws): Boolean {
        if (readyDeferred.isCompleted || closed.get()) return false
        if (expectWs != null && ws !== expectWs) return false
        val modelId = "models/" + model.removePrefix("models/")
        val thinkingErr = reason.contains("thinking", ignoreCase = true) || reason.contains("unknown name", ignoreCase = true)
        if (sentThinkingConfig && (thinkingErr || !sentTextModality)) {
            synchronized(thinkingConfigUnsupported) { thinkingConfigUnsupported += modelId }
            sentThinkingConfig = false
            resumptionHandle = null
            val oldWs = ws
            ws = null
            runCatching { oldWs?.cancel() }
            playout.note("Live AI: thinkingConfig unsupported ($reason) → 해제 후 재연결 ($modelId)")
            connect(resuming = false)
            return true
        }
        if (!sentTextModality) return false
        textModalityUnsupported += modelId
        markAudioOnlyLiveModel(modelId)
        onAudioOnlyModelDetected?.invoke(modelId)
        sentTextModality = false
        resumptionHandle = null
        val oldWs = ws
        ws = null
        runCatching { oldWs?.cancel() }
        playout.note("Live AI: TEXT modality unsupported ($reason) → AUDIO 자동 전환 ($modelId)")
        connect(resuming = false)
        return true
    }
    private val freePanelBase: String = FreeUsageReporter.resolvePanelBase(config.baseUrl, config.phraseBaseUrl)
    @kotlin.jvm.Volatile internal var onSessionReady: (() -> Unit)? = null
    @kotlin.jvm.Volatile internal var muteInputUntilMs: Long = 0L
    @kotlin.jvm.Volatile private var sentTextModality: Boolean = false
    @kotlin.jvm.Volatile private var sentThinkingConfig: Boolean = false
    private val consecutiveEmptyTurns = java.util.concurrent.atomic.AtomicInteger(0)
    private fun isModalityErr(msg: String): Boolean = listOf(
        "modalit", "response_modalit", "voice", "speech",
        "thinking", "unknown name",
        "unsupported", "not supported", "invalid argument",
    ).any { msg.contains(it, ignoreCase = true) }
    @kotlin.jvm.Volatile private var diagLastInTrAtMs: Long = 0L

    // Unsolicited ("ghost") turns: model output with no transcript or tool response since the last answer began.
    @kotlin.jvm.Volatile private var lastTurnInputAtMs: Long = 0L
    @kotlin.jvm.Volatile private var lastAnswerStartAtMs: Long = 0L
    @kotlin.jvm.Volatile private var ghostTurn: Boolean? = null

    @kotlin.jvm.Volatile private var lastToolReplyAtMs: Long = 0L

    /** No user input since the last answer began, and not a follow-up to a recent tool result. */
    private fun noRecentInput(): Boolean =
        lastTurnInputAtMs <= lastAnswerStartAtMs && System.currentTimeMillis() - lastToolReplyAtMs > 10_000L

    private fun noteTurnInput() {
        lastTurnInputAtMs = System.currentTimeMillis()
        if (ghostTurn == true) ghostTurn = null
    }

    /** Decided once per model turn, at its first output. Translate sessions are never gated. */
    private fun isGhostTurn(): Boolean {
        if (isTranslateSession || !systemPromptOverride.isNullOrBlank()) return false
        ghostTurn?.let { return it }
        val ghost = noRecentInput()
        ghostTurn = ghost
        if (ghost) {
            playout.note("Live AI diag: dropped unsolicited model turn (no user input)")
        } else {
            lastAnswerStartAtMs = System.currentTimeMillis()
        }
        return ghost
    }
    @kotlin.jvm.Volatile private var diagFirstPcmAtMs: Long = 0L
    private val pcmRateRegex = Regex("rate\\s*=\\s*(\\d+)", RegexOption.IGNORE_CASE)
    private var diagLastMime: String = ""
    private var diagPcmQuietChunks: Int = 10
    private val diagAttackSamples = mutableListOf<String>()
    private val diagKnownTopKeys = setOf(
        "setupComplete", "error", "sessionResumptionUpdate", "goAway",
        "usageMetadata", "serverContent", "toolCallCancellation", "toolCall",
    )
    private val diagKnownScKeys = setOf(
        "interrupted", "inputTranscription", "outputTranscription",
        "modelTurn", "generationComplete", "turnComplete",
    )
    private val diagTopKeysSeen = HashSet<String>()
    private val diagScKeysSeen = HashSet<String>()
    private var diagRxWinStartMs: Long = 0L
    private var diagRxChunks: Int = 0
    private var diagRxActive: Int = 0
    private var diagRxMaxRms: Int = 0
    private var diagRxSamples: Long = 0L
    private var diagRxZeros: Long = 0L
    private val diagT0Ms: Long = System.currentTimeMillis()
    private var diagLastOutTrAtMs: Long = 0L
    private var diagLastActivePcmAtMs: Long = 0L
    private var diagWasSilent: Boolean = true
    private var diagInTrLines: Int = 0
    private var diagOutTrLines: Int = 0
    private val sessionFailedNotified = java.util.concurrent.atomic.AtomicBoolean(false)
    private val sentChunks = java.util.concurrent.atomic.AtomicInteger(0)
    private val mutedChunks = java.util.concurrent.atomic.AtomicInteger(0)
    private val lastUplinkLogMs = java.util.concurrent.atomic.AtomicLong(0L)

    private fun maybeLogUplink() {
        val now = System.currentTimeMillis()
        val prev = lastUplinkLogMs.get()
        if (now - prev >= 8_000L && lastUplinkLogMs.compareAndSet(prev, now)) {
            val vFrames = sentVideoFrames.getAndSet(0)
            val vSkip = skippedVideoFrames.getAndSet(0)
            val vAgeMs = if (lastVideoSentAtMs > 0L) now - lastVideoSentAtMs else -1L
            playout.note("Live AI uplink: sent=${sentChunks.getAndSet(0)} muted=${mutedChunks.getAndSet(0)} vadSkip=${vadSkippedChunks.getAndSet(0)} vFrames=$vFrames vSkip=$vSkip vAgeMs=$vAgeMs")
        }
    }

    private fun notifySessionFailed(detail: String) {
        if (sessionFailedNotified.compareAndSet(false, true)) {
            onSessionFailed(detail)
        }
    }
    @kotlin.jvm.Volatile private var goAwayReconnects: Int = 0
    @kotlin.jvm.Volatile private var sessionReadyAtMs: Long = 0L
    private val activeToolIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val cancelledToolIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private var diagTurnPcmBytes = 0
    private val diagTurnText = StringBuilder()
    private val diagTurnOutTr = StringBuilder()

    private fun reportGeminiLiveFreeUsage(
        tokens: Int,
        requests: Int = 1,
        exhausted: Boolean = false,
        exhaustedScope: String = "",
    ) {
        if (!isFreeGeminiKey || freePanelBase.isEmpty()) return
        FreeUsageReporter.report(
            freePanelBase,
            tokens = tokens,
            requests = requests,
            exhausted = exhausted,
            authToken = config.phraseApiKey,
            exhaustedScope = exhaustedScope,
        )
    }

    private val scope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))
    private val client = httpClient
    private val inputRate = if (protocol == LiveProtocol.GEMINI) 16_000 else 24_000
    private val micResampler = PcmResampler(16_000, inputRate)

    // Coalesce microphone audio to ~40 ms frames and hold early speech while the handshake finishes.
    private val micLock = Any()
    private val minSendBytes = if (protocol == LiveProtocol.GEMINI && "translate" in model.lowercase()) {
        inputRate / 10 * 2
    } else {
        inputRate / 25 * 2
    }
    private var micStaging = ByteArray(0)
    private val earlyAudio = ArrayDeque<ByteArray>()
    private var earlyBytes = 0

    @Volatile
    private var ws: WebSocket? = null
    private var readyDeferred = CompletableDeferred<Unit>()
    @Volatile
    private var ready = false
    private val closed = AtomicBoolean(false)
    private var videoJob: Job? = null
    @Volatile private var lastVideoSentAtMs = 0L
    private val sentVideoFrames = AtomicInteger(0)
    private val skippedVideoFrames = AtomicInteger(0)
    @Volatile private var lastSentLuma: ByteArray? = null
    private var idleTurnJob: Job? = null
    @Volatile
    private var lastAudioDeltaMs = 0L
    private val activeToolCalls = AtomicInteger(0)
    private val commandEpoch = AtomicInteger(0)
    private var suppressTurnCompletesLeft = 0
    private var suppressCommandSetAtMs = 0L

    @Volatile
    private var resumptionHandle: String? = null
    private val alreadyConnectedRetries = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile
    private var latestFrame: ByteArray? = null
    private var legacyRealtimeRetried = false
    private var carryByte = -1
    @Volatile
    private var lastVisionSentMs = 0L

    private class TurnState(
        val id: String = UUID.randomUUID().toString(),
        val startedAt: Long = System.currentTimeMillis(),
        var photo: ByteArray? = null,
    ) {
        val question = StringBuilder()
        val answer = StringBuilder()
        val remembered = ArrayList<String>()
        val actions = ArrayList<ToolAction>()
        var lastItemId = ""
        var itemStart = 0
        var audioSent = false
        var done = false
    }

    private data class CallSpec(val id: String, val name: String, val arguments: String)

    private val stateLock = Any()
    private var currentTurn: TurnState? = null
    private val pendingCalls = LinkedHashMap<String, CallSpec>()
    private val handledCallIds: MutableSet<String> = Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap())

    private fun markTtsTurnCancelledLocked(turnId: String) {
        cancelledTtsTurns.add(turnId)
        while (cancelledTtsTurns.size > 64) {
            val it = cancelledTtsTurns.iterator()
            if (it.hasNext()) { it.next(); it.remove() } else break
        }
    }

    private fun isTtsTurnCancelled(turnId: String): Boolean =
        synchronized(stateLock) { turnId in cancelledTtsTurns }

    private fun startTtsWorkerIfNeeded() {
        if (!useLocalTts || ttsWorkerJob != null) return
        val synth = localSynthesizer ?: return
        fun trimTranslateSilence(samples: ShortArray, rate: Int): ShortArray {
            if (samples.size < rate / 10) return samples
            var first = -1
            var last = -1
            for (i in samples.indices) {
                if (kotlin.math.abs(samples[i].toInt()) >= 240) {
                    if (first < 0) first = i
                    last = i
                }
            }
            if (first < 0 || last < first) return samples
            val padHead = (rate * 30) / 1000
            val padTail = (rate * 80) / 1000
            val start = (first - padHead).coerceAtLeast(0)
            val end = (last + padTail + 1).coerceAtMost(samples.size)
            return if (start == 0 && end == samples.size) samples else samples.copyOfRange(start, end)
        }
        ttsWorkerJob = scope.launch {
            for (firstItem in ttsQueue) {
                if (closed.get()) break
                val isTr = isTranslateSession || isDedicatedTranslate
                val batch = ArrayList<Triple<String, String, String>>(4)
                batch.add(firstItem)
                if (isTr && firstItem.third.isNotEmpty()) {
                    while (true) {
                        val next = ttsQueue.tryReceive().getOrNull() ?: break
                        batch.add(next)
                    }
                    val lastTextIdx = batch.indexOfLast { it.third.isNotEmpty() && !isTtsTurnCancelled(it.first) }
                    if (lastTextIdx > 0) {
                        val keepTurnId = batch[lastTextIdx].first
                        var dropped = 0
                        val kept = ArrayList<Triple<String, String, String>>(2)
                        for (idx in batch.indices) {
                            val item = batch[idx]
                            if (idx < lastTextIdx && item.first != keepTurnId) {
                                if (item.third.isNotEmpty() && !isTtsTurnCancelled(item.first)) {
                                    dropped++
                                    synchronized(stateLock) { markTtsTurnCancelledLocked(item.first) }
                                }
                            } else {
                                kept.add(item)
                            }
                        }
                        if (dropped > 0) playout.note("Live AI: skipped $dropped stale translate TTS item(s)")
                        batch.clear()
                        batch.addAll(kept)
                    }
                }
                for ((turnId, q, text) in batch) {
                    if (closed.get()) break
                    if (isTtsTurnCancelled(turnId)) continue
                    if (text.isEmpty()) {
                        playout.finishAudio(turnId)
                        continue
                    }
                    try {
                        val synthT0 = System.currentTimeMillis()
                        val pcm = synth(text)
                        val synthMs = System.currentTimeMillis() - synthT0
                        if (closed.get() || pcm.samples.isEmpty() || isTtsTurnCancelled(turnId)) continue
                        val samples = if (isTr) trimTranslateSilence(pcm.samples, pcm.rate) else pcm.samples
                        val durMs = (samples.size * 1000L) / pcm.rate.coerceAtLeast(1)
                        val muteMs = if (isTr) 0L else durMs + 250L
                        if (muteMs > 0L) {
                            muteInputUntilMs = maxOf(muteInputUntilMs, System.currentTimeMillis() + muteMs)
                        }
                        playout.note("Live AI: tr/local TTS (${text.length} chars, synth=${synthMs}ms, dur=${durMs}ms, ${pcm.rate}Hz, ${pcm.gainStats.ifBlank { LocalTtsManager.lastGainStats }}, ${pcm.synthStats}, mute=${muteMs}ms)")
                        playout.pushAudio(turnId, samples, pcm.rate, q, text)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (e: Exception) {
                        playout.note("Live AI: local TTS failed (${e.message})")
                    }
                }
            }
        }
    }

    private fun handleOfflinePartial(rawText: String) {
        val text = rawText.trim()
        if (text.length < 3 || closed.get()) return
        val delta = if (offlineEmittedPrefix.isNotEmpty() && text.startsWith(offlineEmittedPrefix)) {
            text.removePrefix(offlineEmittedPrefix).trim()
        } else {
            text
        }
        if (delta.isEmpty()) return
        val hasPunct = delta.last() in "。？！.?!"
        if (delta.length < 3 && !hasPunct) return
        offlinePartialJob?.cancel()
        offlinePartialJob = scope.launch {
            delay(if (hasPunct) 120L else 400L)
            if (closed.get()) return@launch
            offlineEmittedPrefix = text
            handleOfflineTranslateUtterance(delta, fromPartial = true)
        }
    }

    private fun handleOfflineTranslateUtterance(rawText: String, fromPartial: Boolean = false) {
        var text = rawText.trim()
        if (!fromPartial) {
            offlinePartialJob?.cancel()
            offlinePartialJob = null
            val emitted = offlineEmittedPrefix
            offlineEmittedPrefix = ""
            if (emitted.isNotEmpty()) {
                text = when {
                    text == emitted -> ""
                    text.startsWith(emitted) -> text.removePrefix(emitted).trim()
                    else -> text
                }
            }
        }
        if (text.isEmpty() || closed.get()) return
        if (onUserTranscript(text)) return
        val translator = offlineTranslator ?: return
        val turnId = "tr-${UUID.randomUUID()}"
        val started = System.currentTimeMillis()
        scope.launch {
            try {
                playout.note("Live AI offlineIn: \"$text\"")
                val translated = translator(text).trim()
                if (closed.get() || translated.isEmpty()) return@launch
                playout.note("Live AI offlineOut: \"$translated\" (${System.currentTimeMillis() - started}ms)")
                playout.recordTurn(turnId, started, text, translated, null, emptyList(), emptyList())
                ttsQueue.trySend(Triple(turnId, text, translated))
                ttsQueue.trySend(Triple(turnId, text, ""))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                playout.note("Live AI offline translate failed: ${e.message}")
            }
        }
    }

    /** Opens the WebSocket (or offline STT translate pipeline) and waits for readiness. */
    suspend fun start() {
        try {
            startTtsWorkerIfNeeded()
            if (useOfflineSttTranslate) {
                val ctx = checkNotNull(offlineSttContext)
                val srcLocale = checkNotNull(offlineSttLocale)
                SpeechModels.prepare(ctx, srcLocale, playout::note)
                offlineEars = GlassesEars(
                    ctx,
                    srcLocale,
                    onUtterance = { text, _, _ -> handleOfflineTranslateUtterance(text) },
                    onProblem = { playout.note("Live AI offlineEars: $it") },
                    onPartial = { text -> handleOfflinePartial(text) },
                    preferOnDevice = true,
                ).also { it.start() }
                ready = true
                lastUplinkSendAtMs = System.currentTimeMillis()
                readyDeferred.complete(Unit)
                playout.note("Live AI: offline-STT translate listening (${srcLocale.toLanguageTag()} -> $translationTargetCode, zero audio tokens)")
                onSessionReady?.invoke()
                return
            }
            connect(resuming = false)
            withTimeout(HANDSHAKE_TIMEOUT_MS) { readyDeferred.await() }
            if (vision && !isDedicatedTranslate) {
                videoJob = scope.launch { refreshFrames() }
            }
        } catch (e: Throwable) {
            close()
            throw e
        }
    }

    /** 16 kHz mono PCM from the glasses' s0 Opus microphone stream. */
    fun hearPcm16k(samples: ShortArray) {
        if (closed.get() || samples.isEmpty()) return
        val now = System.currentTimeMillis()
        if (useOfflineSttTranslate) {
            if (now < muteInputUntilMs) {
                mutedChunks.incrementAndGet()
                maybeLogUplink()
                return
            }
            uplinkVad.onPcmFrame(samples, now)
            val speechActive = uplinkVad.isSpeechActive(now)
            if (speechActive) lastVoiceActivityAtMs = now
            val outSamples = uplinkVad.boostIfQuiet(samples, speechActive)
            offlineEars?.hearPcm(outSamples)
            return
        }
        var sendStreamEnd = false
        var tailBytes: ByteArray? = null
        val bytes: ByteArray? = synchronized(micLock) {
            if (now < muteInputUntilMs) {
                vadWasSpeech = false
                vadPreroll.clear()
                vadPrerollSamples = 0
                mutedChunks.incrementAndGet()
                maybeLogUplink()
                return@synchronized null
            }
            uplinkVad.onPcmFrame(samples, now)
            val speechActive = uplinkVad.isSpeechActive(now)
            val needKeepalive = ready && lastUplinkSendAtMs > 0L && (now - lastUplinkSendAtMs) >= VAD_KEEPALIVE_MS
            if (!speechActive && !needKeepalive) {
                if (vadWasSpeech && ready && protocol == LiveProtocol.GEMINI) {
                    vadWasSpeech = false
                    sendStreamEnd = true
                    if (micStaging.isNotEmpty()) {
                        tailBytes = micStaging
                        micStaging = ByteArray(0)
                    }
                }
                vadPreroll.addLast(samples.copyOf())
                vadPrerollSamples += samples.size
                while (vadPrerollSamples > VAD_PREROLL_MAX_SAMPLES && vadPreroll.isNotEmpty()) {
                    vadPrerollSamples -= vadPreroll.removeFirst().size
                }
                vadSkippedChunks.incrementAndGet()
                maybeLogUplink()
                return@synchronized null
            }
            if (speechActive) {
                vadWasSpeech = true
                lastVoiceActivityAtMs = now
                while (vadPreroll.isNotEmpty()) {
                    val pre = uplinkVad.boostIfQuiet(vadPreroll.removeFirst(), true)
                    val resPre = micResampler.push(pre)
                    if (resPre.isNotEmpty()) micStaging += pcmToBytes(resPre)
                }
                vadPrerollSamples = 0
            }
            val toFeed = if (speechActive) uplinkVad.boostIfQuiet(samples, true) else samples
            val resampled = micResampler.push(toFeed)
            if (resampled.isNotEmpty()) micStaging += pcmToBytes(resampled)
            if (micStaging.isEmpty() || (!needKeepalive && micStaging.size < minSendBytes)) return@synchronized null
            val chunk = micStaging
            micStaging = ByteArray(0)
            if (!ready) {
                while (earlyBytes + chunk.size > MAX_EARLY_BYTES && earlyAudio.isNotEmpty()) {
                    earlyBytes -= earlyAudio.removeFirst().size
                }
                earlyAudio.addLast(chunk)
                earlyBytes += chunk.size
                return@synchronized null
            }
            chunk
        }
        if (tailBytes != null) sendAudioChunk(tailBytes!!)
        if (sendStreamEnd) {
            runCatching { ws?.send(JSONObject().put("realtimeInput", JSONObject().put("audioStreamEnd", true)).toString()) }
        }
        if (bytes != null) sendAudioChunk(bytes)
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        ready = false
        resumptionHandle = null
        latestFrame = null
        videoJob?.cancel()
        idleTurnJob?.cancel()
        localTtsJob?.cancel()
        localTtsJob = null
        pendingTtsText.setLength(0)
        while (ttsQueue.tryReceive().isSuccess) { /* drain stale chunks */ }
        ttsWorkerJob?.cancel()
        ttsWorkerJob = null
        ttsQueue.close()
        offlineEars?.stop()
        offlineEars = null
        synchronized(micLock) {
            earlyAudio.clear()
            earlyBytes = 0
            micStaging = ByteArray(0)
            vadPreroll.clear()
            vadPrerollSamples = 0
        }
        if (!readyDeferred.isCompleted) {
            readyDeferred.completeExceptionally(CancellationException("LiveModelSession closed"))
        }
        val socket = ws
        ws = null
        if (socket != null) {
            if (protocol == LiveProtocol.OPENAI_GPT_LIVE) {
                runCatching { socket.send(JSONObject().put("type", "session.close").toString()) }
            }
            runCatching { socket.close(1000, null) }
        }
        playout.interrupt()
        playout.release()
        scope.cancel()
    }

    private val wsGen = AtomicInteger(0)

    private fun connect(resuming: Boolean) {
        if (closed.get()) return
        if (resuming) {
            ready = false
            readyDeferred = CompletableDeferred()
        }
        val url = wsUrlOverride ?: when (protocol) {
            LiveProtocol.GEMINI -> GEMINI_WS_URL
            LiveProtocol.OPENAI_GPT_LIVE -> "${toWsBase(api)}/live/sessions"
            LiveProtocol.OPENAI_REALTIME -> "${toWsBase(api)}/realtime?model=" + URLEncoder.encode(model, "UTF-8")
        }
        val req = Request.Builder().url(url).apply {
            when (protocol) {
                LiveProtocol.GEMINI -> if (key.isNotBlank()) header("x-goog-api-key", key)
                LiveProtocol.OPENAI_GPT_LIVE, LiveProtocol.OPENAI_REALTIME -> if (key.isNotBlank()) header("Authorization", "Bearer $key")
            }
        }.build()
        playout.note("Live AI: connecting to ${provider.title.ifEmpty { "server" }} ($model)")
        val gen = wsGen.incrementAndGet()
        val prevWs = ws
        ws = null
        if (prevWs != null) runCatching { prevWs.cancel() }
        ws = client.newWebSocket(req, Listener(gen))
    }

    private inner class Listener(private val gen: Int) : WebSocketListener() {
        private var updateSent = false

        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (closed.get() || gen != wsGen.get()) return
            when (protocol) {
                LiveProtocol.GEMINI -> sendGeminiSetup(webSocket)
                LiveProtocol.OPENAI_GPT_LIVE -> sendGptLiveStart(webSocket)
                LiveProtocol.OPENAI_REALTIME -> {
                    // OpenAI and Grok send session.created first; if a compatible server stays quiet, send session.update anyway.
                    scope.launch {
                        delay(700)
                        if (!closed.get() && ws === webSocket && !updateSent) {
                            updateSent = true
                            sendRealtimeUpdate(webSocket, legacy = false)
                        }
                    }
                }
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (gen != wsGen.get()) return
            handleMessage(webSocket, text) { updateSent = true }
        }

        // Gemini BidiGenerateContent delivers UTF-8 JSON inside binary WebSocket frames.
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (gen != wsGen.get()) return
            handleMessage(webSocket, bytes.utf8()) { updateSent = true }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            runCatching { webSocket.close(code, null) }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (closed.get() || ws !== webSocket) return
            val detail = reason.ifBlank { "code $code" }
            val isQuotaClose = isQuotaText(detail)
            if (isQuotaClose && tryFailoverToPaid(detail)) return
            if (!isQuotaClose && (code in setOf(1002, 1003, 1007, 1008, 1011) || isModalityErr(detail)) && tryFallbackTextToAudio("closed: $detail", webSocket)) return
            if (!readyDeferred.isCompleted) {
                if (protocol == LiveProtocol.GEMINI &&
                    detail.contains("already connected", ignoreCase = true) &&
                    alreadyConnectedRetries.get() < 2
                ) {
                    val attempt = alreadyConnectedRetries.incrementAndGet()
                    val retryResume = attempt == 1 && resumptionHandle != null
                    if (!retryResume) resumptionHandle = null
                    val waitMs = if (retryResume) 2_000L else 300L
                    playout.note("Live AI: session still held by server ($detail); retrying in ${waitMs}ms (resume=$retryResume, $attempt/2)")
                    scope.launch {
                        delay(waitMs)
                        if (!closed.get() && ws === webSocket) connect(resuming = retryResume)
                    }
                    return
                }
                readyDeferred.completeExceptionally(IllegalStateException("connection closed ($detail)"))
                playout.note("Live AI: live connection closed before ready ($detail)")
                notifySessionFailed(detail)
                return
            }
            val lower = detail.lowercase()
            if (isQuotaClose || "inactivity" in lower || "not found" in lower || "expired" in lower) {
                resumptionHandle = null
            }
            val translateOnly = protocol == LiveProtocol.GEMINI && "translate" in model.lowercase()
            val canResume = resumptionHandle != null
            if (sessionReadyAtMs > 0L && System.currentTimeMillis() - sessionReadyAtMs >= 60_000L) {
                goAwayReconnects = 0
            }
            if (!isQuotaClose && code != 1000 && protocol == LiveProtocol.GEMINI && (canResume || translateOnly) && goAwayReconnects < 2) {
                goAwayReconnects += 1
                playout.note("Live AI: reconnecting Gemini session ($detail, $goAwayReconnects/2)")
                val waitMs = if (canResume) 800L else 300L
                scope.launch {
                    delay(waitMs)
                    if (!closed.get() && ws === webSocket) connect(resuming = canResume)
                }
            } else {
                playout.note("Live AI: live connection closed ($detail)")
                notifySessionFailed(detail)
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (closed.get() || ws !== webSocket) return
            val httpCode = response?.code
            val respBody = runCatching { response?.peekBody(512)?.string().orEmpty() }.getOrDefault("")
            val detail = response?.let { "HTTP ${it.code}" } ?: (t.message ?: t.javaClass.simpleName)
            val quotaDetail = listOfNotNull(
                detail,
                response?.message?.takeIf { it.isNotBlank() },
                respBody.takeIf { it.isNotBlank() },
                t.message?.takeIf { it.isNotBlank() },
            ).joinToString(" ").take(240)
            if (isQuotaText(quotaDetail, httpCode) && tryFailoverToPaid(quotaDetail, httpCode)) return
            if ((httpCode == 400 || isModalityErr(quotaDetail)) && tryFallbackTextToAudio("failed: $detail", webSocket)) return
            if (!readyDeferred.isCompleted) {
                readyDeferred.completeExceptionally(IllegalStateException(detail, t))
                playout.note("Live AI: live connection failed before ready ($detail)")
                notifySessionFailed(detail)
                return
            }
            val isHttp4xx = httpCode != null && httpCode in 400..499
            val translateOnly = protocol == LiveProtocol.GEMINI && "translate" in model.lowercase()
            val canResume = resumptionHandle != null
            if (sessionReadyAtMs > 0L && System.currentTimeMillis() - sessionReadyAtMs >= 60_000L) {
                goAwayReconnects = 0
            }
            if (!isHttp4xx && protocol == LiveProtocol.GEMINI && (canResume || translateOnly) && goAwayReconnects < 2) {
                goAwayReconnects += 1
                playout.note("Live AI: connection dropped ($detail); reconnecting ($goAwayReconnects/2)")
                scope.launch {
                    delay(if (canResume) 1_800L else 400L)
                    if (!closed.get() && ws === webSocket) connect(resuming = canResume)
                }
                return
            }
            playout.note("Live AI: live connection failed ($detail)")
            notifySessionFailed(detail)
        }
    }

    private fun markReady() {
        if (closed.get()) return
        if (!switchedToFallback) {
            val ctrl = failoverController
            val slot = failoverSlotId
            val pKey = failoverPrimaryKey
            if (ctrl != null && slot != null && pKey != null) {
                ctrl.onPrimarySuccess(slot, pKey)
            }
        }
        sessionReadyAtMs = System.currentTimeMillis()
        val pending = synchronized(micLock) {
            ready = true
            val copy = earlyAudio.toList()
            earlyAudio.clear()
            earlyBytes = 0
            copy
        }
        lastUplinkSendAtMs = System.currentTimeMillis()
        readyDeferred.complete(Unit)
        playout.note("Live AI: $model is listening")
        onSessionReady?.invoke()
        if (System.currentTimeMillis() >= muteInputUntilMs) {
            for (chunk in pending) sendAudioChunk(chunk)
        }
    }

    private fun sendAudioChunk(pcmBytes: ByteArray) {
        val socket = ws ?: return
        if (!ready || closed.get() || pcmBytes.isEmpty()) return
        if (System.currentTimeMillis() < muteInputUntilMs) {
            mutedChunks.incrementAndGet()
            maybeLogUplink()
            return
        }
        playout.recordTxPcm(pcmBytes, inputRate)
        val b64 = Base64.getEncoder().encodeToString(pcmBytes)
        val msg = when (protocol) {
            LiveProtocol.GEMINI -> JSONObject().put(
                "realtimeInput",
                JSONObject().put("audio", JSONObject().put("mimeType", "audio/pcm;rate=16000").put("data", b64)),
            )
            LiveProtocol.OPENAI_GPT_LIVE -> JSONObject().put("type", "session.input_audio.append").put("audio", b64)
            LiveProtocol.OPENAI_REALTIME -> JSONObject().put("type", "input_audio_buffer.append").put("audio", b64)
        }
        socket.send(msg.toString())
        lastUplinkSendAtMs = System.currentTimeMillis()
        sentChunks.incrementAndGet()
        maybeLogUplink()
    }

    fun lastVideoAtMs(): Long = lastVideoSentAtMs

    fun sendContextNote(text: String) {
        val socket = ws ?: return
        if (!ready || closed.get() || text.isBlank()) return
        if (protocol == LiveProtocol.GEMINI) {
            val part = JSONObject().put("text", text)
            val turn = JSONObject().put("role", "user").put("parts", JSONArray().put(part))
            val msg = JSONObject().put(
                "clientContent",
                JSONObject().put("turns", JSONArray().put(turn)).put("turnComplete", false),
            )
            socket.send(msg.toString())
        }
    }

    fun speakLiveAnnouncement(exactPhrase: String) {
        val socket = ws ?: return
        if (!ready || closed.get() || exactPhrase.isBlank()) return
        if (protocol == LiveProtocol.GEMINI) {
            noteTurnInput()
            synchronized(stateLock) {
                pendingToolUserText.setLength(0)
                pendingToolUserTextAtMs = 0L
            }
            val prompt = "[System] Immediately say ONLY this exact Korean sentence aloud with no extra words, greeting, or explanation: $exactPhrase"
            val part = JSONObject().put("text", prompt)
            val turn = JSONObject().put("role", "user").put("parts", JSONArray().put(part))
            val msg = JSONObject().put(
                "clientContent",
                JSONObject().put("turns", JSONArray().put(turn)).put("turnComplete", true),
            )
            socket.send(msg.toString())
            playout.note("Live AI: requested live announcement \"$exactPhrase\"")
        }
    }


    @Volatile private var lowLightBoostActive: Boolean = false
    private var lowLightStreak = 0
    private var brightStreak = 0
    private fun updateLowLightState(meanLuma: Float?, nowMs: Long) {
        if (meanLuma == null) return
        if (meanLuma < 55f) {
            lowLightStreak++
            brightStreak = 0
            if (lowLightStreak >= 2 && !lowLightBoostActive) {
                lowLightBoostActive = true
                onLowLightChanged(true)
                playout.note("Live AI vision: low-light boost ON (luma=${meanLuma.toInt()} at $nowMs)")
            }
        } else if (meanLuma > 85f) {
            brightStreak++
            lowLightStreak = 0
            if (brightStreak >= 5 && lowLightBoostActive) {
                lowLightBoostActive = false
                onLowLightChanged(false)
                playout.note("Live AI vision: low-light boost OFF (luma=${meanLuma.toInt()} at $nowMs)")
            }
        } else {
            lowLightStreak = 0
            brightStreak = 0
        }
    }
    internal val isLowLightBoostActive: Boolean get() = lowLightBoostActive

    @Volatile private var lastHighResPhoto: ByteArray? = null
    @Volatile private var lastHighResPhotoAtMs: Long = 0L

    fun clearLatestFrame() {
        latestFrame = null
        lastSentLuma = null
        lastVideoSentAtMs = 0L
        lowLightStreak = 0
        brightStreak = 0
        if (lowLightBoostActive) {
            lowLightBoostActive = false
            onLowLightChanged(false)
        }
    }

    private fun computeLuma32(jpeg: ByteArray): ByteArray? = runCatching {
        val opts = android.graphics.BitmapFactory.Options().apply {
            inSampleSize = 4
            inPreferredConfig = android.graphics.Bitmap.Config.RGB_565
        }
        val decoded = android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts) ?: return@runCatching null
        val small = try {
            android.graphics.Bitmap.createScaledBitmap(decoded, 32, 32, true)
        } catch (t: Throwable) {
            decoded.recycle()
            throw t
        }
        try {
            val pixels = IntArray(32 * 32)
            small.getPixels(pixels, 0, 32, 0, 0, 32, 32)
            ByteArray(pixels.size) { i ->
                val p = pixels[i]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                ((77 * r + 150 * g + 29 * b) shr 8).toByte()
            }
        } finally {
            if (small !== decoded) small.recycle()
            decoded.recycle()
        }
    }.getOrNull()

    private fun meanLumaDiff(a: ByteArray, b: ByteArray): Float {
        if (a.size != b.size || a.isEmpty()) return 255f
        var sum = 0
        for (i in a.indices) {
            sum += kotlin.math.abs((a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF))
        }
        return sum.toFloat() / a.size
    }

    @Volatile private var forceNextFrame = false

    fun requestImmediateFrameSend() {
        forceNextFrame = true
    }

    suspend fun sendFrameNow(): Boolean {
        if (!vision || closed.get() || protocol != LiveProtocol.GEMINI || !ready) return false
        val socket = ws ?: return false
        val jpeg = runCatching { frameProvider() }.getOrNull() ?: return false
        latestFrame = jpeg
        val b64 = Base64.getEncoder().encodeToString(jpeg)
        val msg = JSONObject().put(
            "realtimeInput",
            JSONObject().put("video", JSONObject().put("mimeType", "image/jpeg").put("data", b64)),
        )
        socket.send(msg.toString())
        val (gatingOn, _) = smartGatingProvider()
        lastSentLuma = if (gatingOn) computeLuma32(jpeg) else null
        lastVideoSentAtMs = System.currentTimeMillis()
        sentVideoFrames.incrementAndGet()
        return true
    }

    private suspend fun refreshFrames() {
        if (!vision) return
        while (scope.isActive && !closed.get()) {
            val jpeg = runCatching { frameProvider() }.getOrNull()
            if (jpeg != null) {
                latestFrame = jpeg
                val socket = ws
                if (protocol == LiveProtocol.GEMINI && ready && socket != null) {
                    val now = System.currentTimeMillis()
                    val (gatingOn, diffThreshold) = smartGatingProvider()
                    val luma = computeLuma32(jpeg)
                    val meanLuma = luma?.let { arr ->
                        var s = 0
                        for (b in arr) s += (b.toInt() and 0xFF)
                        s.toFloat() / arr.size
                    }
                    updateLowLightState(meanLuma, now)
                    val prev = lastSentLuma
                    val speechSync = lastVoiceActivityAtMs > lastVideoSentAtMs && (now - lastVoiceActivityAtMs) <= 4_000L
                    val heartbeatDue = lastVideoSentAtMs == 0L || (now - lastVideoSentAtMs) >= SMART_FRAME_HEARTBEAT_MS
                    val sceneChanged = !gatingOn || prev == null || luma == null || meanLumaDiff(prev, luma) >= diffThreshold
                    val bypassGate = forceNextFrame
                    if (bypassGate) forceNextFrame = false
                    if (bypassGate || speechSync || heartbeatDue || sceneChanged) {
                        val b64 = Base64.getEncoder().encodeToString(jpeg)
                        val msg = JSONObject().put(
                            "realtimeInput",
                            JSONObject().put("video", JSONObject().put("mimeType", "image/jpeg").put("data", b64)),
                        )
                        socket.send(msg.toString())
                        lastSentLuma = luma
                        lastVideoSentAtMs = System.currentTimeMillis()
                        sentVideoFrames.incrementAndGet()
                    } else {
                        skippedVideoFrames.incrementAndGet()
                    }
                }
            }
            delay(videoIntervalMsProvider().coerceIn(800L, 5_000L))
        }
    }

    // --- Handshakes ----------------------------------------------------------

    private fun sendGeminiSetup(socket: WebSocket) {
        val modelId = "models/" + model.removePrefix("models/")
        val isLiveTranslate = "translate" in modelId.lowercase()
        val isKnownAudioOnly = isAudioOnlyGeminiLiveModel(
            modelId,
            synchronized(textModalityUnsupported) { textModalityUnsupported.toSet() },
        )
        val useTextOnly = useLocalTts && !isLiveTranslate && !isKnownAudioOnly
        sentTextModality = useTextOnly
        val genConfig = JSONObject().put("responseModalities", JSONArray().put(if (useTextOnly) "TEXT" else "AUDIO"))
        if (isLiveTranslate) {
            genConfig.put(
                "translationConfig",
                JSONObject()
                    .put("targetLanguageCode", translationTargetCode.ifBlank { "ko" })
                    .put("echoTargetLanguage", false),
            )
        }
        val sendVoice = if (
            useTextOnly ||
            (isLiveTranslate &&
                (config.liveVoice.isBlank() || isLocalLiveVoice(config.liveVoice) || isCustomVoiceId(voice)))
        ) {
            ""
        } else {
            voice
        }
        playout.note("Live AI setup: model=$modelId mod=${if (useTextOnly) "TEXT" else "AUDIO"} local=$activeLocalTts (cfgLocal=$useLocalTts)")
        if (sendVoice.isNotBlank()) {
            genConfig.put(
                "speechConfig",
                JSONObject().put("voiceConfig", JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", sendVoice))),
            )
        }
        // Minimize thinking latency on Gemini Live models; unsupported models auto-recover via thinkingConfigUnsupported.
        val modelLower = modelId.lowercase()
        val thinkingBlocked = synchronized(thinkingConfigUnsupported) { modelId in thinkingConfigUnsupported }
        sentThinkingConfig = false
        if (!isLiveTranslate && !isTranslateSession && !thinkingBlocked) {
            if ("thinking" in modelLower) {
                genConfig.put("thinkingConfig", JSONObject().put("thinkingLevel", "low"))
                sentThinkingConfig = true
            } else if ("3.8-live" !in modelLower && "4-live" !in modelLower) {
                genConfig.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                sentThinkingConfig = true
            }
        }
        val tools = JSONArray()
        if (!isLiveTranslate) {
            val decls = JSONArray()
            for (i in 0 until toolset.geminiDeclarations.length()) {
                val d = toolset.geminiDeclarations.optJSONObject(i) ?: continue
                if (d.optString("name") != "web_search") decls.put(d)
            }
            if (decls.length() > 0) {
                tools.put(JSONObject().put("functionDeclarations", decls))
            }
        }
        val baseInstructions = systemPromptOverride?.takeIf { it.isNotBlank() }
            ?: if (isLiveTranslate) {
                "Translate spoken speech naturally and accurately into Korean. " +
                    "Preserve the speaker's tone and meaning without commentary, greetings, or standalone fillers/interjections (such as 음, 아, 오, 에, 응, あの, うん)."
            } else {
                toolset.instructions
            }
        val instructions = if (!isLiveTranslate && !isTranslateSession && webSearch) {
            baseInstructions + " Keep recent visual and location context when interpreting ambiguous words."
        } else {
            baseInstructions
        }
        val setup = JSONObject()
            .put("model", modelId)
            .put("generationConfig", genConfig)
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", instructions))))
            .put("inputAudioTranscription", JSONObject())
            .apply { if (!useTextOnly) put("outputAudioTranscription", JSONObject()) }
        if (!isLiveTranslate) {
            val (triggerTok, targetTok) = if (isTranslateSession) "800" to "300" else "24000" to "12000"
            setup.put("contextWindowCompression", JSONObject().put("triggerTokens", triggerTok).put("slidingWindow", JSONObject().put("targetTokens", targetTok)))
            setup.put("sessionResumption", JSONObject().apply { resumptionHandle?.let { put("handle", it) } })
        }
        if (tools.length() > 0) setup.put("tools", tools)
        if (!isLiveTranslate) {
            setup.put(
                "realtimeInputConfig",
                JSONObject().put(
                    "automaticActivityDetection",
                    JSONObject()
                        .put("disabled", false)
                        .put("endOfSpeechSensitivity", if (isTranslateSession) "END_SENSITIVITY_HIGH" else "END_SENSITIVITY_LOW")
                        .put("prefixPaddingMs", 240)
                        .put("silenceDurationMs", if (isTranslateSession) 240 else 480),
                ),
            )
        }
        val fnCount = (0 until tools.length()).sumOf { tools.optJSONObject(it)?.optJSONArray("functionDeclarations")?.length() ?: 0 }
        val sysObj = setup.optJSONObject("systemInstruction") ?: setup.optJSONObject("system_instruction")
        val sysChars = sysObj?.optJSONArray("parts")?.optJSONObject(0)?.optString("text")?.length ?: 0
        val fnNames = (0 until tools.length()).flatMap { i ->
            val arr = tools.optJSONObject(i)?.optJSONArray("functionDeclarations")
            if (arr == null) emptyList() else (0 until arr.length()).mapNotNull { j ->
                arr.optJSONObject(j)?.optString("name")?.takeIf { it.isNotEmpty() }
            }
        }
        val thinkCfg = genConfig.optJSONObject("thinkingConfig")?.toString() ?: "none"
        val vadMs = setup.optJSONObject("realtimeInputConfig")?.optJSONObject("automaticActivityDetection")?.optInt("silenceDurationMs", -1) ?: -1
        val cwcObj = setup.optJSONObject("contextWindowCompression")
        val cwcLabel = if (cwcObj != null) "${cwcObj.optString("triggerTokens")}/${cwcObj.optJSONObject("slidingWindow")?.optString("targetTokens")}" else "off"
        playout.note("Live AI setup: voice='${config.liveVoice}' eff='$sendVoice' local=$activeLocalTts hasSynth=${localSynthesizer != null} gSearch=$webSearch sysChars=$sysChars fns=$fnCount toolsChars=${tools.toString().length} fnNames=[${fnNames.joinToString(",")}] think=$thinkCfg vadMs=$vadMs cwc=$cwcLabel")
        socket.send(JSONObject().put("setup", setup).toString())
    }

    private fun sendGptLiveStart(socket: WebSocket) {
        val voicePrompt = "You are the voice of Visor in a pair of Meta smart glasses. Speak naturally and concisely in " +
            "${locale.getDisplayLanguage(Locale.ENGLISH)}, matching the language the wearer speaks. No lists, markdown, emoji or URLs. " +
            "Rely on your responses backend whenever tools, memories, web search or the camera view are needed."
        val audio = JSONObject().put("format", JSONObject().put("type", "audio/pcm").put("rate", 24_000))
        if (voice.isNotBlank()) audio.put("output", JSONObject().put("voice", voice))
        val delegationModel = config.model.takeIf { config.provider == Provider.OPENAI && it.isNotBlank() && !isLiveModelId(it) }
            ?: DEFAULT_GPT_LIVE_BACKEND
        val responsesTools = JSONArray()
        if (webSearch) responsesTools.put(JSONObject().put("type", "web_search"))
        for (i in 0 until toolset.openAiTools.length()) responsesTools.put(toolset.openAiTools.get(i))
        val responses = JSONObject()
            .put("model", delegationModel)
            .put("instructions", toolset.instructions)
        if (responsesTools.length() > 0) responses.put("tools", responsesTools).put("tool_choice", "auto")
        val session = JSONObject()
            .put("model", model)
            .put("instructions", voicePrompt)
            .put("audio", audio)
            .put("delegation", JSONObject().put("type", "responses").put("responses", responses))
        socket.send(JSONObject().put("type", "session.start").put("session", session).toString())
    }

    private fun sendRealtimeUpdate(socket: WebSocket, legacy: Boolean) {
        val session = when {
            provider == Provider.GROK -> {
                val tools = JSONArray()
                if (webSearch) tools.put(JSONObject().put("type", "web_search"))
                for (i in 0 until toolset.openAiTools.length()) tools.put(toolset.openAiTools.get(i))
                JSONObject()
                    .put("instructions", toolset.instructions)
                    .put("turn_detection", JSONObject().put("type", "server_vad"))
                    .put(
                        "audio",
                        JSONObject()
                            .put("input", JSONObject().put("format", JSONObject().put("type", "audio/pcm").put("rate", 24_000)))
                            .put("output", JSONObject().put("format", JSONObject().put("type", "audio/pcm").put("rate", 24_000))),
                    )
                    .apply {
                        if (voice.isNotBlank()) put("voice", voice)
                        if (tools.length() > 0) put("tools", tools)
                    }
            }
            legacy -> {
                JSONObject()
                    .put("modalities", JSONArray().put("text").put("audio"))
                    .put("instructions", toolset.instructions)
                    .put("input_audio_format", "pcm16")
                    .put("output_audio_format", "pcm16")
                    .put("turn_detection", JSONObject().put("type", "server_vad"))
                    .apply {
                        if (voice.isNotBlank()) put("voice", voice)
                        if (toolset.openAiTools.length() > 0) put("tools", toolset.openAiTools).put("tool_choice", "auto")
                    }
            }
            else -> {
                val inputAudio = JSONObject()
                    .put("format", JSONObject().put("type", "audio/pcm").put("rate", 24_000))
                    .put("turn_detection", JSONObject().put("type", "semantic_vad"))
                if (provider == Provider.OPENAI) {
                    inputAudio.put("transcription", JSONObject().put("model", "gpt-4o-mini-transcribe"))
                }
                val outputAudio = JSONObject().put("format", JSONObject().put("type", "audio/pcm").put("rate", 24_000))
                if (voice.isNotBlank()) outputAudio.put("voice", voice)
                JSONObject()
                    .put("type", "realtime")
                    .put("output_modalities", JSONArray().put("audio"))
                    .put("instructions", toolset.instructions)
                    .put("audio", JSONObject().put("input", inputAudio).put("output", outputAudio))
                    .apply {
                        if (toolset.openAiTools.length() > 0) put("tools", toolset.openAiTools).put("tool_choice", "auto")
                    }
            }
        }
        socket.send(JSONObject().put("type", "session.update").put("session", session).toString())
    }

    // --- Incoming events -----------------------------------------------------

    private fun handleMessage(socket: WebSocket, raw: String, markUpdateSent: () -> Unit) {
        if (closed.get() || raw.isBlank()) return
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return
        when (protocol) {
            LiveProtocol.GEMINI -> handleGemini(socket, json)
            LiveProtocol.OPENAI_GPT_LIVE -> handleGptLive(socket, json)
            LiveProtocol.OPENAI_REALTIME -> handleRealtime(socket, json, markUpdateSent)
        }
    }

    private fun handleGemini(socket: WebSocket, json: JSONObject) {
        val unknownTop = mutableListOf<String>()
        val topKeys = json.keys()
        while (topKeys.hasNext()) {
            val k = topKeys.next()
            if (k !in diagKnownTopKeys && synchronized(stateLock) { diagTopKeysSeen.add(k) }) {
                unknownTop.add(k)
            }
        }
        if (unknownTop.isNotEmpty()) {
            playout.note("Live AI jsonTop+: ${unknownTop.joinToString(",")}")
        }
        if (json.has("setupComplete")) {
            alreadyConnectedRetries.set(0)
            markReady()
            return
        }
        json.optJSONObject("error")?.let { err ->
            val msg = err.optString("message").ifEmpty { err.toString() }
            val code = err.optInt("code", 0)
            val status = err.optString("status")
            val fatalMsg = buildString {
                if (code > 0) append("HTTP ").append(code).append(' ')
                if (status.isNotBlank()) append(status).append(": ")
                append(msg)
            }.trim()
            val isQuotaErr = code == 429 || code == 402 || listOf(
                "quota", "billing", "resource_exhausted", "429",
                "depleted", "credits", "rate limit", "rate_limit", "too many requests",
            ).any { fatalMsg.contains(it, ignoreCase = true) }
            if (isQuotaErr) {
                resumptionHandle = null
                if (tryFailoverToPaid(fatalMsg, code.takeIf { it > 0 })) return
                val qScope = FreeUsageReporter.inferExhaustedScope(fatalMsg)
                reportGeminiLiveFreeUsage(
                    tokens = 0,
                    requests = if (qScope == "turn") 1 else 0,
                    exhausted = true,
                    exhaustedScope = qScope,
                )
            }
            if (!isQuotaErr && (code == 400 || code == 0 || isModalityErr(fatalMsg))) {
                if (tryFallbackTextToAudio("error: $fatalMsg")) return
            }
            if (!readyDeferred.isCompleted) {
                readyDeferred.completeExceptionally(IllegalStateException(fatalMsg))
                playout.note("Live AI: Gemini error before ready: $fatalMsg")
                notifySessionFailed(fatalMsg)
            } else if (isQuotaErr) {
                playout.note("Live AI: Gemini quota error: $fatalMsg")
                notifySessionFailed(fatalMsg)
            } else {
                playout.note("Live AI: Gemini error: $fatalMsg")
                notifySessionFailed(fatalMsg)
            }
            return
        }
        json.optJSONObject("sessionResumptionUpdate")?.let { upd ->
            val resumable = if (upd.has("resumable")) upd.optBoolean("resumable", true) else true
            if (resumable) {
                upd.optString("newHandle").takeIf { it.isNotEmpty() }?.let { resumptionHandle = it }
            } else {
                resumptionHandle = null
            }
        }
        json.optJSONObject("goAway")?.let {
            val translateOnly = protocol == LiveProtocol.GEMINI && "translate" in model.lowercase()
            val canResume = resumptionHandle != null
            if ((canResume || translateOnly) && goAwayReconnects < 2) {
                goAwayReconnects += 1
                if (canResume) {
                    playout.note("Live AI: server requested reconnect ($goAwayReconnects/2); resuming session")
                    runCatching { socket.close(1000, null) }
                    connect(resuming = true)
                } else {
                    playout.note("Live AI: translate session goAway ($goAwayReconnects/2); opening fresh session")
                    runCatching { socket.close(1000, null) }
                    connect(resuming = false)
                }
                return
            } else {
                resumptionHandle = null
                playout.note("Live AI: goAway reconnect limit reached; closing session")
                runCatching { socket.close(1000, null) }
                notifySessionFailed("goAway reconnect limit reached")
                return
            }
        }
        json.optJSONObject("usageMetadata")?.let { usage ->
            val pTok = usage.optInt("promptTokenCount", 0)
            val rTok = if (usage.has("responseTokenCount")) usage.optInt("responseTokenCount", 0) else usage.optInt("candidatesTokenCount", 0)
            val tTok = usage.optInt("totalTokenCount", 0)
            val tok = if (tTok > 0) tTok else pTok + rTok
            if (tok > 0) {
                val tier = if (isFreeGeminiKey) "free" else "paid"
                playout.note("Live AI tokens ($tier): in=$pTok out=$rTok tot=$tok raw=$usage")
            }
            if (tok > 0 && isFreeGeminiKey && freePanelBase.isNotEmpty()) {
                FreeUsageReporter.report(
                    freePanelBase,
                    tokens = tok,
                    requests = 1,
                    exhausted = false,
                    authToken = config.phraseApiKey,
                    detail = "src=live in=$pTok out=$rTok tot=$tTok",
                )
            }
        }
        json.optJSONObject("serverContent")?.let { sc ->
            val unknownSc = mutableListOf<String>()
            val scKeys = sc.keys()
            while (scKeys.hasNext()) {
                val k = scKeys.next()
                if (k !in diagKnownScKeys && synchronized(stateLock) { diagScKeysSeen.add(k) }) {
                    unknownSc.add(k)
                }
            }
            if (unknownSc.isNotEmpty()) {
                playout.note("Live AI jsonSc+: ${unknownSc.joinToString(",")}")
            }
            if (sc.optBoolean("interrupted")) {
            ghostTurn = null
                val (pcm, outTr, txt) = synchronized(stateLock) {
                    val snap = Triple(diagTurnPcmBytes, diagTurnOutTr.toString(), diagTurnText.toString())
                    diagTurnPcmBytes = 0
                    pendingGatePcm.clear()
                    pendingGateBytes = 0
                    diagFirstPcmAtMs = 0L
                    diagLastInTrAtMs = 0L
                    diagTurnOutTr.setLength(0)
                    diagTurnText.setLength(0)
                    snap
                }
                if (!systemPromptOverride.isNullOrBlank()) {
                    playout.note("Live AI diag: interrupted (kept audio in translate) pcm=$pcm outTr=\"$outTr\" txt=\"$txt\"")
                    finishModelTurn()
                } else {
                    playout.note("Live AI diag: interrupted pcm=$pcm outTr=\"$outTr\" txt=\"$txt\"")
                    interruptTurn()
                }
            }
            sc.optJSONObject("inputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let { delta ->
                val nowIn = System.currentTimeMillis()
                diagLastInTrAtMs = nowIn
            noteTurnInput()
                var inTrLog: String? = null
                synchronized(stateLock) {
                    val cur = currentTurn
                    if (cur == null || cur.done || (pendingToolUserTextAtMs > 0L && nowIn - pendingToolUserTextAtMs > 20_000L)) {
                        pendingToolUserText.setLength(0)
                    }
                    pendingToolUserText.append(delta)
                    pendingToolUserTextAtMs = nowIn
                    if (diagInTrLines < 80) {
                        diagInTrLines++
                        val clean = delta.replace("\n", " ").replace("\r", " ")
                        inTrLog = "Live AI inTr: t=${nowIn - diagT0Ms} \"$clean\""
                    }
                }
                inTrLog?.let(playout::note)
                appendUserTranscript(delta, replace = false)
            }
            sc.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() && !isGhostTurn() }?.let { delta ->
                var outTrLog: String? = null
                synchronized(stateLock) {
                    if (diagTurnOutTr.length < 120) diagTurnOutTr.append(delta)
                    if (diagOutTrLines < 120) {
                        diagOutTrLines++
                        val nowTr = System.currentTimeMillis()
                        val tMs = nowTr - diagT0Ms
                        val gapMs = if (diagLastOutTrAtMs > 0L) nowTr - diagLastOutTrAtMs else -1L
                        val actAgo = if (diagLastActivePcmAtMs > 0L) nowTr - diagLastActivePcmAtMs else -1L
                        diagLastOutTrAtMs = nowTr
                        val clean = delta.replace("\n", " ").replace("\r", " ")
                        outTrLog = "Live AI outTr: t=$tMs gap=$gapMs actAgo=$actAgo \"$clean\""
                    }
                }
                outTrLog?.let(playout::note)
                if (!sentTextModality && !isCommandTurnSuppressed()) {
                    appendAssistantTranscript(delta, replace = false)
                    if (activeLocalTts) enqueueLocalTtsDelta(delta)
                }
            }
            sc.optJSONObject("modelTurn")?.optJSONArray("parts")?.objects()?.forEach { part ->
                if (isCommandTurnSuppressed() || isGhostTurn()) return@forEach
                val textPart = part.optString("text")
                if (textPart.isNotEmpty()) {
                    synchronized(stateLock) {
                        if (diagTurnText.length < 120) {
                            if (part.optBoolean("thought")) diagTurnText.append("[T]")
                            diagTurnText.append(textPart)
                        }
                    }
                    if (sentTextModality && !part.optBoolean("thought")) {
                        appendAssistantTranscript(textPart, replace = false)
                        if (activeLocalTts) enqueueLocalTtsDelta(textPart)
                    }
                }
                val inline = part.optJSONObject("inlineData") ?: return@forEach
                val mime = inline.optString("mimeType")
                if (mime.startsWith("audio/pcm", ignoreCase = true)) {
                    val pcmRate = pcmRateRegex.find(mime)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 8_000..48_000 } ?: 24_000
                    val b64 = inline.optString("data")
                    if (b64.isNotEmpty()) {
                        val decoded = Base64.getDecoder().decode(b64)
                        val nowMs = System.currentTimeMillis()
                        var mimeChanged = false
                        val ttfaLog = synchronized(stateLock) {
                            diagTurnPcmBytes += decoded.size
                            if (mime != diagLastMime) {
                                diagLastMime = mime
                                mimeChanged = true
                            }
                            if (diagFirstPcmAtMs == 0L) {
                                diagFirstPcmAtMs = nowMs
                                if (diagLastInTrAtMs > 0L) nowMs - diagLastInTrAtMs else -1L
                            } else {
                                Long.MIN_VALUE
                            }
                        }
                        if (mimeChanged) {
                            playout.note("Live AI pcmMime: mime='$mime' parsedRate=$pcmRate bytes=${decoded.size}")
                        }
                        if (ttfaLog != Long.MIN_VALUE) {
                            playout.note("Live AI lat: firstPcmMs=$ttfaLog (since last inputTr)")
                        }
                        emitPcmBytes(decoded, pcmRate)
                    }
                }
            }
            if (sc.optBoolean("generationComplete") && !isCommandTurnSuppressed()) {
                val nowMs = System.currentTimeMillis()
                val sinceIn = if (diagLastInTrAtMs > 0L) nowMs - diagLastInTrAtMs else -1L
                val genMs = if (diagFirstPcmAtMs > 0L) nowMs - diagFirstPcmAtMs else -1L
                playout.note("Live AI diag: generationComplete sinceInMs=$sinceIn genMs=$genMs")
            }
            if (sc.optBoolean("turnComplete")) {
            val wasGhost = ghostTurn == true
            ghostTurn = null
                val (pcm, outTr, txt) = synchronized(stateLock) {
                    val snap = Triple(diagTurnPcmBytes, diagTurnOutTr.toString(), diagTurnText.toString())
                    diagTurnPcmBytes = 0
                    pendingGatePcm.clear()
                    pendingGateBytes = 0
                    diagFirstPcmAtMs = 0L
                    diagLastInTrAtMs = 0L
                    diagTurnOutTr.setLength(0)
                    diagTurnText.setLength(0)
                    snap
                }
                val hasToolCallInFrame = (json.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.length() ?: 0) > 0
                if (consumeSuppressedTurnComplete(hasToolCallInFrame) || wasGhost) {
                    playout.note("Live AI diag: suppressed turnComplete for local command pcm=$pcm outTr=\"$outTr\" txt=\"$txt\"")
                    synchronized(stateLock) {
                        pendingToolUserText.setLength(0)
                        pendingToolUserTextAtMs = 0L
                    }
                } else {
                    playout.note("Live AI diag: turnComplete pcm=$pcm outTr=\"$outTr\" txt=\"$txt\"")
                    if (!hasToolCallInFrame && (pcm > 0 || outTr.isNotBlank() || txt.isNotBlank())) {
                        synchronized(stateLock) {
                            pendingToolUserText.setLength(0)
                            pendingToolUserTextAtMs = 0L
                        }
                    }
                    finishModelTurn()
                }
            }
        }
        json.optJSONObject("toolCallCancellation")?.optJSONArray("ids")?.let { arr ->
            val cancelled = (0 until arr.length()).mapNotNull { i ->
                arr.optString(i).takeIf { it.isNotEmpty() }?.also { id ->
                    if (id in activeToolIds) cancelledToolIds.add(id)
                }
            }
            if (cancelled.isNotEmpty()) {
                playout.note("Live AI: toolCallCancellation ids=${cancelled.joinToString(",")}")
            }
        }
        json.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.objects()?.takeIf { it.isNotEmpty() }?.let { calls ->
            val targetSocket = socket
            if (!isTranslateSession && systemPromptOverride.isNullOrBlank() && (ghostTurn == true || (ghostTurn == null && noRecentInput()))) {
                // Never run tools (camera, photo, ...) for a turn the wearer did not ask for.
                val rejected = JSONArray()
                for (call in calls) {
                    val res = JSONObject().put("name", call.optString("name"))
                        .put("response", JSONObject().put("error", "rejected: the wearer said nothing; do not execute or reply"))
                    call.optString("id").takeIf { it.isNotEmpty() }?.let { res.put("id", it) }
                    rejected.put(res)
                }
                if (!closed.get() && ws === targetSocket) {
                    targetSocket.send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", rejected)).toString())
                }
                playout.note("Live AI diag: rejected unsolicited toolCall: ${calls.joinToString(",") { it.optString("name") }}")
            } else if (isCommandTurnSuppressed()) {
                val turnCompleteInFrame = json.optJSONObject("serverContent")?.optBoolean("turnComplete") == true
                synchronized(stateLock) {
                    if (!turnCompleteInFrame) {
                        suppressTurnCompletesLeft = (suppressTurnCompletesLeft + 1).coerceAtMost(2)
                    }
                    suppressCommandSetAtMs = System.currentTimeMillis()
                }
                val cancelResponses = JSONArray()
                for (call in calls) {
                    val name = call.optString("name")
                    val id = call.optString("id")
                    val res = JSONObject()
                        .put("name", name)
                        .put("response", JSONObject().put("error", "cancelled: handled locally by the app; do not execute or reply"))
                    if (id.isNotEmpty()) res.put("id", id)
                    cancelResponses.put(res)
                }
                if (!closed.get() && ws === targetSocket && cancelResponses.length() > 0) {
                    targetSocket.send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", cancelResponses)).toString())
                }
                playout.note("Live AI: cancelled toolCall after local command: ${calls.joinToString(",") { it.optString("name") }}")
            } else {
                val batchEpoch = commandEpoch.get()
                val batchIds = calls.mapNotNull { it.optString("id").takeIf(String::isNotEmpty) }
                batchIds.forEach(activeToolIds::add)
                activeToolCalls.incrementAndGet()
                scope.launch {
                    try {
                        val responses = JSONArray()
                        var attachedPhoto: ByteArray? = null
                        var skippedPhoto = false
                        for (call in calls) {
                            if (commandEpoch.get() != batchEpoch) break
                            val name = call.optString("name")
                            val id = call.optString("id")
                            if (id.isNotEmpty() && id in cancelledToolIds) continue
                            if (name == "look_at_view") {
                                val nowMs = System.currentTimeMillis()
                                val liveStreaming = isLiveCameraOnProvider() && lastVideoSentAtMs > 0L && (nowMs - lastVideoSentAtMs) <= SMART_FRAME_HEARTBEAT_MS + 5_000L
                                val recentPhotoCall = lastLookAtViewAtMs > 0L && (nowMs - lastLookAtViewAtMs) < 6_000L
                                if (liveStreaming || recentPhotoCall) {
                                    skippedPhoto = true
                                    val skipMsg = if (liveStreaming) {
                                        "Live video frames are already streaming in this session. Do NOT guess small or blurry text; if text is unreadable, ask '잘 안 보여요. 720p로 화질을 올려서 확인해 볼까요?' and call read_original_photo(confirmed=true) ONLY after the wearer confirms."
                                    } else {
                                        "A photo from the glasses was just provided moments ago. Answer the wearer's last question directly from that image. Do NOT call look_at_view again."
                                    }
                                    val res = JSONObject()
                                        .put("name", name)
                                        .put("response", JSONObject().put("result", skipMsg))
                                    if (id.isNotEmpty()) res.put("id", id)
                                    responses.put(res)
                                    continue
                                }
                            }
                            val args = call.optJSONObject("args") ?: JSONObject()
                            val outcome = runToolAndRecord(name, args)
                            if (commandEpoch.get() != batchEpoch) break
                            if (id.isNotEmpty() && id in cancelledToolIds) continue
                            if (outcome.photo != null) {
                                attachedPhoto = outcome.photo
                                if (name == "look_at_view") lastLookAtViewAtMs = System.currentTimeMillis()
                            }
                            val res = JSONObject()
                                .put("name", name)
                                .put("response", JSONObject().put(if (outcome.result.isError) "error" else "result", outcome.result.text.take(MAX_TOOL_OUTPUT)))
                            if (id.isNotEmpty()) res.put("id", id)
                            responses.put(res)
                        }
                        if (!closed.get() && ws === targetSocket && commandEpoch.get() == batchEpoch) {
                            attachedPhoto?.let { jpeg ->
                                val b64 = Base64.getEncoder().encodeToString(jpeg)
                                val mediaMsg = JSONObject().put(
                                    "realtimeInput",
                                    JSONObject().put("video", JSONObject().put("mimeType", "image/jpeg").put("data", b64)),
                                )
                                targetSocket.send(mediaMsg.toString())
                                lastVideoSentAtMs = System.currentTimeMillis()
                            }
                            if (responses.length() > 0) {
                                noteTurnInput()
                                lastToolReplyAtMs = System.currentTimeMillis()
                                targetSocket.send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", responses)).toString())
                                playout.note("Live AI toolResp: fns=[${calls.joinToString(",") { it.optString("name") }}] photo=${attachedPhoto != null} skippedPhoto=$skippedPhoto")
                            }
                        } else if (!closed.get() && ws === targetSocket && commandEpoch.get() != batchEpoch) {
                            val cancelResponses = JSONArray()
                            for (call in calls) {
                                val res = JSONObject()
                                    .put("name", call.optString("name"))
                                    .put("response", JSONObject().put("error", "cancelled: handled locally by the app; do not execute or reply"))
                                val id = call.optString("id")
                                if (id.isNotEmpty()) res.put("id", id)
                                cancelResponses.put(res)
                            }
                            if (cancelResponses.length() > 0) {
                                targetSocket.send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", cancelResponses)).toString())
                            }
                            playout.note("Live AI: cancelled in-flight toolCall after local command: ${calls.joinToString(",") { it.optString("name") }}")
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        playout.note("Live AI: tool execution failed: ${e.message}")
                    } finally {
                        batchIds.forEach { id ->
                            activeToolIds.remove(id)
                            cancelledToolIds.remove(id)
                        }
                        activeToolCalls.decrementAndGet()
                    }
                }
            }
        }
    }

    private fun handleGptLive(socket: WebSocket, json: JSONObject) {
        when (json.optString("type")) {
            "session.started" -> markReady()
            "session.input_transcript.delta" -> {
                val delta = json.optString("delta")
                if (delta.isNotEmpty()) {
                    val wasNew = isFreshUserTurn()
                    if (wasNew && playout.isSpeaking) interruptTurn()
                    appendUserTranscript(delta, replace = false)
                    if (wasNew && vision) sendVisionFrame(socket, "response.item.create")
                }
            }
            "session.output_transcript.delta" -> {
                val delta = json.optString("delta")
                if (delta.isNotEmpty()) appendAssistantTranscript(delta, replace = false)
            }
            "session.output_audio.delta" -> {
                val b64 = json.optString("audio").ifEmpty { json.optString("delta") }
                if (b64.isNotEmpty()) {
                    emitPcmBytes(Base64.getDecoder().decode(b64), 24_000)
                    scheduleGptLiveTurnEnd()
                }
            }
            "response.event" -> {
                val ev = json.optJSONObject("event") ?: return
                when (ev.optString("type")) {
                    "response.output_item.done" -> collectFunctionCall(ev.optJSONObject("item"))
                    "response.done" -> {
                        ev.optJSONObject("response")?.optJSONArray("output")?.objects()?.forEach(::collectFunctionCall)
                        val calls = drainPendingCalls()
                        if (calls.isNotEmpty()) {
                            runOpenAiToolCalls(socket, calls, itemCreateType = "response.item.create")
                        }
                    }
                }
            }
            "error" -> {
                val msg = json.optJSONObject("error")?.optString("message").orEmpty().ifEmpty { json.toString() }
                if (!readyDeferred.isCompleted) readyDeferred.completeExceptionally(IllegalStateException(msg))
                else playout.note("Live AI: $msg")
            }
        }
    }

    private fun handleRealtime(socket: WebSocket, json: JSONObject, markUpdateSent: () -> Unit) {
        when (json.optString("type")) {
            "session.created" -> {
                markUpdateSent()
                sendRealtimeUpdate(socket, legacy = false)
                // Minimal compatible servers may not emit session.updated; mark ready shortly if no error came.
                scope.launch {
                    delay(1_200)
                    if (!closed.get() && ws === socket && !readyDeferred.isCompleted) markReady()
                }
            }
            "session.updated" -> markReady()
            "input_audio_buffer.speech_started" -> {
                val wasSpeaking = playout.isSpeaking
                interruptTurn()
                if (wasSpeaking) socket.send(JSONObject().put("type", "response.cancel").toString())
                startNewUserTurn()
                if (vision) sendVisionFrame(socket, "conversation.item.create")
            }
            "conversation.item.input_audio_transcription.delta" -> {
                val delta = json.optString("delta")
                if (delta.isNotEmpty()) appendUserTranscript(delta, replace = false, itemId = json.optString("item_id"))
            }
            "conversation.item.input_audio_transcription.completed" -> {
                val text = json.optString("transcript").trim()
                if (text.isNotEmpty()) appendUserTranscript(text, replace = true, itemId = json.optString("item_id"))
            }
            "response.output_audio_transcript.delta", "response.audio_transcript.delta" -> {
                val delta = json.optString("delta")
                if (delta.isNotEmpty()) appendAssistantTranscript(delta, replace = false)
            }
            "response.output_audio_transcript.done", "response.audio_transcript.done" -> {
                val text = json.optString("transcript").trim()
                if (text.isNotEmpty()) appendAssistantTranscript(text, replace = true)
            }
            "response.output_audio.delta", "response.audio.delta" -> {
                val b64 = json.optString("delta")
                if (b64.isNotEmpty()) emitPcmBytes(Base64.getDecoder().decode(b64), 24_000)
            }
            "response.output_audio.done", "response.audio.done" -> {
                synchronized(stateLock) { currentTurn?.id }?.let(playout::finishAudio)
            }
            "response.output_item.done" -> collectFunctionCall(json.optJSONObject("item"))
            "response.function_call_arguments.done" -> {
                val callId = json.optString("call_id")
                val name = json.optString("name")
                if (callId.isNotEmpty() && name.isNotEmpty()) {
                    synchronized(stateLock) {
                        if (callId !in handledCallIds) pendingCalls[callId] = CallSpec(callId, name, json.optString("arguments"))
                    }
                }
            }
            "response.done" -> {
                json.optJSONObject("response")?.optJSONArray("output")?.objects()?.forEach(::collectFunctionCall)
                val calls = drainPendingCalls()
                if (calls.isNotEmpty()) {
                    runOpenAiToolCalls(socket, calls, itemCreateType = "conversation.item.create")
                } else {
                    finishModelTurn()
                }
            }
            "error" -> {
                val msg = json.optJSONObject("error")?.optString("message").orEmpty().ifEmpty { json.toString() }
                if (!ready && !legacyRealtimeRetried && provider != Provider.GROK &&
                    ("session.type" in msg || "output_modalities" in msg || "unknown_parameter" in msg.lowercase())
                ) {
                    legacyRealtimeRetried = true
                    sendRealtimeUpdate(socket, legacy = true)
                    return
                }
                if (!readyDeferred.isCompleted) readyDeferred.completeExceptionally(IllegalStateException(msg))
                else if ("cancellation failed" !in msg.lowercase() && "no active response" !in msg.lowercase()) {
                    playout.note("Live AI: $msg")
                }
            }
        }
    }

    // --- Turn, vision & tool helpers -----------------------------------------

    private fun collectFunctionCall(item: JSONObject?) {
        if (item == null || item.optString("type") != "function_call") return
        val callId = item.optString("call_id").ifEmpty { item.optString("id") }
        val name = item.optString("name")
        if (callId.isEmpty() || name.isEmpty()) return
        synchronized(stateLock) {
            if (callId !in handledCallIds) {
                pendingCalls[callId] = CallSpec(callId, name, item.optString("arguments"))
            }
        }
    }

    private fun drainPendingCalls(): List<CallSpec> = synchronized(stateLock) {
        if (pendingCalls.isEmpty()) return emptyList()
        val list = pendingCalls.values.toList()
        pendingCalls.clear()
        list.forEach { handledCallIds += it.id }
        list
    }

    private fun runOpenAiToolCalls(socket: WebSocket, calls: List<CallSpec>, itemCreateType: String) {
        activeToolCalls.incrementAndGet()
        scope.launch {
            try {
                var attachedPhoto: ByteArray? = null
                for (call in calls) {
                    val args = runCatching { JSONObject(call.arguments) }.getOrDefault(JSONObject())
                    val outcome = runToolAndRecord(call.name, args)
                    val outItem = JSONObject()
                        .put("type", "function_call_output")
                        .put("call_id", call.id)
                        .put("output", outcome.result.text.take(MAX_TOOL_OUTPUT))
                    socket.send(JSONObject().put("type", itemCreateType).put("item", outItem).toString())
                    if (outcome.photo != null) attachedPhoto = outcome.photo
                }
                if (attachedPhoto != null && vision) {
                    sendImageItem(socket, itemCreateType, attachedPhoto)
                }
                playout.awaitAudioIdle()
                socket.send(JSONObject().put("type", "response.create").toString())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                playout.note("Live AI: tool execution failed: ${e.message}")
            } finally {
                activeToolCalls.decrementAndGet()
            }
        }
    }

    private val pendingToolUserText = StringBuilder()
    private var pendingToolUserTextAtMs: Long = 0L

    private suspend fun currentTurnUserTextForTool(name: String): String {
        fun read(): String = synchronized(stateLock) {
            val cur = currentTurn
            val activeText = if (cur != null && !cur.done) cur.question.toString().trim() else ""
            if (activeText.isNotEmpty()) {
                activeText
            } else {
                val snap = pendingToolUserText.toString().trim()
                if (snap.isNotEmpty() && pendingToolUserTextAtMs > 0L && System.currentTimeMillis() - pendingToolUserTextAtMs <= 20_000L) {
                    snap
                } else {
                    ""
                }
            }
        }
        var text = read()
        if (!toolset.shouldWaitForTranscript(name, text)) return text
        val deadline = System.currentTimeMillis() + 500L
        var lastLen = text.length
        var lastGrowAt = System.currentTimeMillis()
        while (System.currentTimeMillis() < deadline && !closed.get()) {
            kotlinx.coroutines.delay(50L)
            val next = read()
            text = next
            if (!toolset.shouldWaitForTranscript(name, text)) return text
            val now = System.currentTimeMillis()
            if (next.length > lastLen) {
                lastLen = next.length
                lastGrowAt = now
            } else if (next.isNotEmpty() && now - lastGrowAt >= 200L) {
                return text
            }
        }
        return text
    }

    private suspend fun runToolAndRecord(name: String, args: JSONObject): LiveToolOutcome {
        val userText = currentTurnUserTextForTool(name)
        val recentHighRes = lastHighResPhoto?.takeIf { System.currentTimeMillis() - lastHighResPhotoAtMs <= 60_000L }
        val streamFrame = if (vision) runCatching { frameProvider() }.getOrNull()?.also { latestFrame = it } ?: latestFrame else null
        val isSaveMemo = name == "save_memo" || name.endsWith("__save_memo")
        val latest = if (isSaveMemo) (recentHighRes ?: streamFrame) else (streamFrame ?: recentHighRes)
        val outcome = toolset.call(name, args, latest, userText)
        if (outcome.photo != null) {
            latestFrame = outcome.photo
            if (name == "read_original_photo" || name == "set_camera_resolution" || name == "look_at_view" || isSaveMemo) {
                lastHighResPhoto = outcome.photo
                lastHighResPhotoAtMs = System.currentTimeMillis()
            }
        }
        if (outcome.result.isError && outcome.result.text.startsWith("[GUARD_BLOCKED]")) {
            playout.note("Live AI guard: blocked $name userText=\"${userText.take(60)}\"")
        }
        synchronized(stateLock) {
            val turn = ensureTurnLocked()
            if (outcome.photo != null) turn.photo = outcome.photo
            turn.remembered += outcome.remembered
            turn.actions += outcome.actions
            syncTurnLocked(turn)
        }
        return outcome
    }

    private fun sendVisionFrame(socket: WebSocket, itemCreateType: String) {
        val now = System.currentTimeMillis()
        if (now - lastVisionSentMs < MIN_VISION_GAP_MS) return
        lastVisionSentMs = now
        scope.launch {
            val jpeg = runCatching { frameProvider() }.getOrNull()?.also { latestFrame = it } ?: latestFrame ?: return@launch
            synchronized(stateLock) {
                val turn = ensureTurnLocked()
                if (turn.photo == null) turn.photo = jpeg
                syncTurnLocked(turn)
            }
            sendImageItem(socket, itemCreateType, jpeg)
        }
    }

    private fun sendImageItem(socket: WebSocket, itemCreateType: String, jpeg: ByteArray) {
        val dataUrl = "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(jpeg)
        val content = JSONArray()
            .put(JSONObject().put("type", "input_text").put("text", "Current view from the wearer's glasses."))
            .put(JSONObject().put("type", "input_image").put("image_url", dataUrl))
        val item = JSONObject().put("type", "message").put("role", "user").put("content", content)
        socket.send(JSONObject().put("type", itemCreateType).put("item", item).toString())
    }

    private fun scheduleGptLiveTurnEnd() {
        lastAudioDeltaMs = System.nanoTime() / 1_000_000
        if (idleTurnJob?.isActive == true) return
        idleTurnJob = scope.launch {
            while (isActive && !closed.get()) {
                delay(150)
                val idleMs = System.nanoTime() / 1_000_000 - lastAudioDeltaMs
                if (idleMs >= GPT_LIVE_AUDIO_IDLE_MS && activeToolCalls.get() == 0) {
                    finishModelTurn()
                    return@launch
                }
            }
        }
    }

    private fun isFreshUserTurn(): Boolean = synchronized(stateLock) {
        val t = currentTurn
        t == null || t.done || t.audioSent
    }

    private fun startNewUserTurn() = synchronized(stateLock) {
        carryByte = -1
        val cur = currentTurn
        if (cur == null || cur.done || cur.audioSent || cur.answer.isNotEmpty() || cur.actions.isNotEmpty()) {
            currentTurn = TurnState(photo = if (vision) latestFrame else null)
        }
    }

    private fun isCommandTurnSuppressed(): Boolean = synchronized(stateLock) {
        if (suppressTurnCompletesLeft <= 0) {
            false
        } else if (System.currentTimeMillis() - suppressCommandSetAtMs > 7_000L) {
            suppressTurnCompletesLeft = 0
            suppressCommandSetAtMs = 0L
            false
        } else {
            true
        }
    }

    private fun consumeSuppressedTurnComplete(hasToolCallInFrame: Boolean): Boolean = synchronized(stateLock) {
        if (suppressTurnCompletesLeft <= 0) {
            false
        } else if (System.currentTimeMillis() - suppressCommandSetAtMs > 7_000L) {
            suppressTurnCompletesLeft = 0
            suppressCommandSetAtMs = 0L
            false
        } else {
            if (!hasToolCallInFrame) {
                suppressTurnCompletesLeft--
                if (suppressTurnCompletesLeft <= 0) suppressCommandSetAtMs = 0L
            }
            currentTurn?.done = true
            true
        }
    }

    private fun appendUserTranscript(text: String, replace: Boolean, itemId: String = "") {
        val snapshot: Pair<Any, String> = synchronized(stateLock) {
            val cur = currentTurn
            val isFreshTurn = cur == null || (cur.done && !(replace && cur.question.isEmpty()))
            if (isFreshTurn && text.any { it.isLetterOrDigit() }) {
                suppressTurnCompletesLeft = 0
                suppressCommandSetAtMs = 0L
            }
            val turn = when {
                cur == null -> TurnState(photo = if (vision) latestFrame else null).also { currentTurn = it }
                // An async completed transcript arriving right after a fast answer fills that turn's question.
                replace && cur.question.isEmpty() -> cur
                cur.done -> TurnState(photo = if (vision) latestFrame else null).also { currentTurn = it }
                else -> cur
            }
            if (itemId.isNotEmpty() && itemId != turn.lastItemId) {
                if (turn.question.isNotEmpty() && !turn.question.endsWith(' ')) turn.question.append(' ')
                turn.lastItemId = itemId
                turn.itemStart = turn.question.length
            }
            if (replace) {
                turn.question.setLength(turn.itemStart)
                turn.question.append(text)
            } else {
                turn.question.append(text)
            }
            syncTurnLocked(turn)
            turn to turn.question.toString()
        }
        if (lastCommandTurn !== snapshot.first && onUserTranscript(snapshot.second)) {
            lastCommandTurn = snapshot.first
            commandEpoch.incrementAndGet()
            synchronized(stateLock) {
                suppressTurnCompletesLeft = 1
                suppressCommandSetAtMs = System.currentTimeMillis()
                pendingGatePcm.clear()
                pendingGateBytes = 0
            }
            interruptTurn()
        }
    }

    private fun appendAssistantTranscript(text: String, replace: Boolean) {
        val toFlush: List<Pair<ByteArray, Int>> = synchronized(stateLock) {
            val cur = currentTurn
            val turn = if (cur == null || cur.done) {
                TurnState(photo = if (vision) latestFrame else null).also { currentTurn = it }
            } else cur
            if (replace) {
                if (turn.answer.isEmpty()) turn.answer.append(text)
            } else {
                turn.answer.append(text)
            }
            syncTurnLocked(turn)
            if (pendingGatePcm.isNotEmpty() && turn.answer.isNotBlank()) {
                val list = pendingGatePcm.toList()
                pendingGatePcm.clear()
                pendingGateBytes = 0
                list
            } else {
                emptyList()
            }
        }
        for ((pcmBytes, pcmRate) in toFlush) {
            emitPcmBytes(pcmBytes, pcmRate, bypassGate = true)
        }
    }

    private fun emitPcmBytes(raw: ByteArray, rate: Int, bypassGate: Boolean = false) {
        if (activeLocalTts || raw.isEmpty() || closed.get()) return
        if (isTranslateSession && !bypassGate) {
            val held = synchronized(stateLock) {
                val t = currentTurn
                val hasOutText = (t != null && !t.done && t.answer.isNotBlank()) ||
                    (diagLastOutTrAtMs > 0L && System.currentTimeMillis() - diagLastOutTrAtMs < 1_500L)
                if (!hasOutText) {
                    if (pendingGateBytes < 24_000 * 2) {
                        pendingGatePcm.addLast(raw.copyOf() to rate)
                        pendingGateBytes += raw.size
                    }
                    true
                } else {
                    false
                }
            }
            if (held) return
        }
        val samples: ShortArray
        val turnId: String
        val q: String
        val a: String
        var attackLog: String? = null
        var rxStatLog: String? = null
        var activeOnsetLog: String? = null
        synchronized(stateLock) {
            val combined = if (carryByte >= 0) {
                ByteArray(raw.size + 1).also {
                    it[0] = carryByte.toByte()
                    System.arraycopy(raw, 0, it, 1, raw.size)
                }
            } else raw
            val even = combined.size and 1.inv()
            carryByte = if (combined.size > even) combined[even].toInt() and 0xFF else -1
            if (even == 0) return
            samples = bytesToPcm(combined, even)
            if (samples.isNotEmpty()) {
                var sumSq = 0.0
                var peak = 0
                for (s in samples) {
                    val v = s.toInt()
                    sumSq += v.toDouble() * v
                    val av = if (v < 0) -v else v
                    if (av > peak) peak = av
                }
                val rms = kotlin.math.sqrt(sumSq / samples.size).toInt()
                var zeros = 0L
                for (s in samples) {
                    if (s.toInt() == 0) zeros++
                }
                val nowRx = System.currentTimeMillis()
                if (diagRxWinStartMs == 0L) diagRxWinStartMs = nowRx
                diagRxChunks++
                if (rms >= 120) {
                    diagRxActive++
                    val onsetNow = System.currentTimeMillis()
                    if (diagWasSilent) {
                        diagWasSilent = false
                        activeOnsetLog = "Live AI rxOnset: t=${onsetNow - diagT0Ms} rms=$rms"
                    }
                    diagLastActivePcmAtMs = onsetNow
                    if (!isTranslateSession && rate > 0) {
                        val chunkMs = (samples.size * 1000L) / rate.toLong()
                        val guardUntil = onsetNow + chunkMs + 320L
                        if (guardUntil > muteInputUntilMs) muteInputUntilMs = guardUntil
                    }
                } else if (rms < 30 && diagLastActivePcmAtMs > 0L && System.currentTimeMillis() - diagLastActivePcmAtMs >= 600L) {
                    diagWasSilent = true
                }
                if (rms > diagRxMaxRms) diagRxMaxRms = rms
                diagRxSamples += samples.size
                diagRxZeros += zeros
                if (nowRx - diagRxWinStartMs >= 5_000L) {
                    val zeroPct = if (diagRxSamples > 0L) (diagRxZeros * 100L / diagRxSamples) else 0L
                    rxStatLog = "Live AI rxStat: rate=$rate chunks=$diagRxChunks active=$diagRxActive maxRms=$diagRxMaxRms zeroPct=$zeroPct%"
                    diagRxWinStartMs = nowRx
                    diagRxChunks = 0
                    diagRxActive = 0
                    diagRxMaxRms = 0
                    diagRxSamples = 0L
                    diagRxZeros = 0L
                }
                if (rms < 120) {
                    if (diagAttackSamples.isNotEmpty()) {
                        attackLog = "Live AI pcmAttack: rate=$rate seq=[${diagAttackSamples.joinToString(", ")}]"
                        diagAttackSamples.clear()
                    }
                    diagPcmQuietChunks = (diagPcmQuietChunks + 1).coerceAtMost(100)
                } else if (diagPcmQuietChunks >= 2 || diagAttackSamples.isNotEmpty()) {
                    diagPcmQuietChunks = 0
                    val durMs = samples.size * 1000L / rate.coerceAtLeast(1)
                    diagAttackSamples.add("${durMs}ms:$rms/$peak")
                    if (diagAttackSamples.size >= 6) {
                        attackLog = "Live AI pcmAttack: rate=$rate seq=[${diagAttackSamples.joinToString(", ")}]"
                        diagAttackSamples.clear()
                    }
                }
            }
            val turn = if (currentTurn == null || currentTurn!!.done) {
                TurnState(photo = if (vision) latestFrame else null).also { currentTurn = it }
            } else currentTurn!!
            turn.audioSent = true
            syncTurnLocked(turn)
            turnId = turn.id
            q = turn.question.toString().trim()
            a = turn.answer.toString().trim()
        }
        attackLog?.let(playout::note)
        activeOnsetLog?.let(playout::note)
        rxStatLog?.let(playout::note)
        playout.pushAudio(turnId, samples, rate, q, a)
    }

    private fun finishModelTurn() {
        val (turnId, q, a) = synchronized(stateLock) {
            carryByte = -1
            val turn = currentTurn ?: return
            if (turn.done) return
            turn.done = true
            syncTurnLocked(turn)
            Triple(turn.id, turn.question.toString().trim(), turn.answer.toString().trim())
        }
        if (q.isNotEmpty()) playout.note("Live AI heard: \"$q\"")
        if (activeLocalTts) {
            if (isTtsTurnCancelled(turnId)) return
            val (tail, hadStreamed) = synchronized(stateLock) {
                val rem = pendingTtsText.toString().trim()
                pendingTtsText.setLength(0)
                val was = streamedTtsInTurn
                streamedTtsInTurn = false
                rem to was
            }
            val toSpeak = when {
                tail.isNotEmpty() -> tail
                !hadStreamed && a.isNotEmpty() -> a
                else -> ""
            }
            val isTr = isTranslateSession || isDedicatedTranslate
            val normTail = toSpeak.replace(Regex("""[^\p{L}\p{N}]+"""), "")
            val validTail = toSpeak.isNotEmpty() && (!isTr || normTail.length >= 2)
            var sentEmptyReprompt = false
            if (validTail || hadStreamed) {
                consecutiveEmptyTurns.set(0)
            }
            if (validTail && !closed.get()) {
                ttsQueue.trySend(Triple(turnId, q, toSpeak))
            } else if (!hadStreamed && a.isEmpty()) {
                if (activeToolCalls.get() > 0) {
                    playout.note("Live AI: empty outputTranscription while toolCall active (reprompt skipped)")
                } else if (!isTr && !closed.get() && consecutiveEmptyTurns.incrementAndGet() <= 1) {
                    val prompt = if ((config.speechLanguage.startsWith("ko", ignoreCase = true) || (config.speechLanguage.isBlank() && java.util.Locale.getDefault().language == "ko"))) "잘 못 들었어요. 다시 말씀해 주세요." else "Could you say that again?"
                    playout.note("Live AI: empty outputTranscription -> reprompt")
                    ttsQueue.trySend(Triple(turnId, q, prompt))
                    sentEmptyReprompt = true
                } else {
                    playout.note("Live AI: empty outputTranscription (local TTS skipped)")
                }
            } else if (toSpeak.isNotEmpty() && !validTail) {
                playout.note("Live AI: skipped short translate tail \"$toSpeak\"")
            }
            if ((validTail || hadStreamed || sentEmptyReprompt) && !closed.get()) {
                ttsQueue.trySend(Triple(turnId, q, ""))
            }
            return
        }
        playout.finishAudio(turnId)
    }

    private fun enqueueLocalTtsDelta(delta: String) {
        var readySentence: Triple<String, String, String>? = null
        synchronized(stateLock) {
            pendingTtsText.append(delta)
            val curText = pendingTtsText.toString()
            var cutLen = curText.indexOfLast { it == '.' || it == '?' || it == '!' || it == '。' || it == '？' || it == '！' || it == '\n' }.let { if (it >= 1) it + 1 else -1 }
            if (cutLen < 0 && !streamedTtsInTurn && !isTranslateSession && !isDedicatedTranslate && curText.length >= 50) {
                val comma = curText.indexOf(',')
                if (comma in 22..48) {
                    cutLen = comma + 1
                } else {
                    val m = Regex("(?:지만|는데|니까|이라서|라서|아서|어서|해서|면서|며|고)\\s+").find(curText)
                    if (m != null && m.range.last + 1 in 24..48) cutLen = m.range.last + 1
                }
            }
            if (cutLen > 0) {
                val piece = curText.substring(0, cutLen).trim()
                pendingTtsText.delete(0, cutLen)
                // R1_OUTTR_FRAGMENT_GUARD: drop single-char/filler fragments in translate mode
                val normPiece = piece.replace(Regex("""[^\p{L}\p{N}]+"""), "")
                val validPiece = piece.isNotEmpty() && (!(isTranslateSession || isDedicatedTranslate) || normPiece.length >= 2)
                if (validPiece) {
                    val turn = ensureTurnLocked()
                    streamedTtsInTurn = true
                    readySentence = Triple(turn.id, turn.question.toString().trim(), piece)
                }
            }
        }
        readySentence?.let { ttsQueue.trySend(it) }
    }

    private fun interruptTurn() {
        idleTurnJob?.cancel()
        localTtsJob?.cancel()
        localTtsJob = null
        val interruptedQ = synchronized(stateLock) {
            val hadOutput = streamedTtsInTurn || pendingTtsText.isNotEmpty()
            pendingTtsText.setLength(0)
            streamedTtsInTurn = false
            pendingGatePcm.clear()
            pendingGateBytes = 0
            carryByte = -1
            val cur = currentTurn
            val q = cur?.question?.toString()?.trim().orEmpty()
            if (cur != null && (cur.audioSent || cur.answer.isNotEmpty() || cur.actions.isNotEmpty() || hadOutput)) {
                markTtsTurnCancelledLocked(cur.id)
                cur.done = true
            }
            q
        }
        while (ttsQueue.tryReceive().isSuccess) Unit
        if (interruptedQ.isNotEmpty()) playout.note("Live AI heard (interrupted): \"$interruptedQ\"")
        playout.interrupt()
    }

    private fun ensureTurnLocked(): TurnState {
        val cur = currentTurn
        if (cur != null && !cur.done) return cur
        return TurnState(photo = if (vision) latestFrame else null).also { currentTurn = it }
    }

    private fun syncTurnLocked(turn: TurnState) {
        val q = turn.question.toString().trim()
        val a = turn.answer.toString().trim()
        if (q.isEmpty() && a.isEmpty() && turn.actions.isEmpty() && !turn.audioSent) return
        playout.recordTurn(
            turnId = turn.id,
            startedAt = turn.startedAt,
            question = q.ifEmpty { "…" },
            answer = a,
            photo = turn.photo,
            remembered = turn.remembered.toList(),
            actions = turn.actions.toList(),
        )
    }

    internal companion object {
        private val textModalityUnsupported = java.util.Collections.synchronizedSet(HashSet<String>())
        private val thinkingConfigUnsupported = HashSet<String>()
        @Volatile internal var onAudioOnlyModelDetected: ((String) -> Unit)? = null

        internal fun seedAudioOnlyModels(models: Set<String>) {
            if (models.isNotEmpty()) {
                textModalityUnsupported.addAll(models)
                seedAudioOnlyLiveModels(models)
            }
        }
        const val GEMINI_WS_URL =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        const val DEFAULT_GPT_LIVE_BACKEND = "gpt-6-luna"
        const val HANDSHAKE_TIMEOUT_MS = 12_000L
        const val GEMINI_VIDEO_INTERVAL_MS = 1_000L
        const val SMART_FRAME_HEARTBEAT_MS = 25_000L
        const val SMART_FRAME_DIFF_THRESHOLD = 8.5f
        const val VAD_KEEPALIVE_MS = 85_000L
        const val VAD_PREROLL_MAX_SAMPLES = 16_000 * 400 / 1000
        const val MAX_TOOL_OUTPUT = 1_000
        const val GPT_LIVE_AUDIO_IDLE_MS = 650L
        const val MIN_VISION_GAP_MS = 2_500L
        // ~8 seconds of 24 kHz 16-bit mono PCM held while the WebSocket shakes hands.
        const val MAX_EARLY_BYTES = 16_000 * 2 * 2

        val defaultWsClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .build()
        }
    }
}
