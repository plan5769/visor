package com.macedonga.visor.core.assistant

import android.Manifest
import java.util.concurrent.ConcurrentHashMap
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.macedonga.visor.core.protocol.ThriftWriter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** What Live AI needs from the assistant around it. */
internal interface LiveAiHost {
    fun quotaScopeKey(): String = "default"
    /** A NetEvent on the message channel. */
    suspend fun event(id: Int, body: ByteArray)

    /** One turn: the model sees the camera and hears [question] (or [audio]); the answer is spoken as [subInteraction]. */
    suspend fun answer(subInteraction: String, question: String, audio: ByteArray? = null)

    /** Whether turns send the recorded microphone audio straight to the model. */
    fun wantAudio(): Boolean

    /** True when Live AI is configured to connect to a live audio-to-audio model. */
    val useLiveModel: Boolean

    /** Opens and shakes hands with the configured live audio model, or throws / returns null if unavailable. */
    suspend fun openLiveSession(locale: Locale, onFailed: (String) -> Unit): LiveModelSession?

    /** Opens and closes the [LiveAiCamera]. */
    fun cameraOn()
    fun cameraOff()
    fun note(text: String)

    /** Handles voice mode-switch / exit commands during an active session; true if consumed. */
    fun onUserSpeech(text: String): Boolean = false

    /** Called after Live AI ends and should return to normal conversation mode. */
    fun onReturnedToConversation(why: String) {}

    /** Called when quota exhaustion or cooldown forces Live AI to stop and speak a notice. */
    fun onQuotaExceeded(cooldown: Boolean, reason: String, remainingSec: Long = 0L) {}
    fun glassesAddress(): String? = null
}

/** The camera stream Live AI sees through, on 51350 as the glasses' MMAI_LIVE app. */
interface LiveAiCamera {
    fun on()
    fun setLowLightBoost(enabled: Boolean) = Unit
    suspend fun setHighResBoost(enabled: Boolean, allowRetryHigh: Boolean = true): String =
        if (enabled) "HIGH" else "VERY_LOW"
    fun resetQualityBoost() = Unit
    fun off()
    fun off(keepWarm: Boolean) = off()

    /** True once frames come. */
    val frames: Flow<Boolean>

    /** Non-null failure code when the camera stream fails to start, null otherwise. */
    val failure: Flow<String?> get() = kotlinx.coroutines.flow.emptyFlow()

    /** Current glasses thermal health reported during streaming (e.g. NORMAL, SEVERE, CRITICAL). */
    val thermal: Flow<String?> get() = kotlinx.coroutines.flow.emptyFlow()

    /** True while the underlying camera stream is starting, running, or tearing down. */
    val isBusy: Boolean get() = false

    /** ControlStreamStopped reason codes emitted by the glasses while a stream runs. */
    val stopped: Flow<Long> get() = kotlinx.coroutines.flow.emptyFlow()
}

/** Where a Live AI session has got to. */
enum class LiveAiPhase { OFF, STARTING, LISTENING, THINKING }

/**
 * Meta's Live AI with Visor as both the phone app and the server. The glasses switch their session to LIVE_AI
 * (ev289, mode 2), open an interaction for it (START_INTERACTION), start their MMAI_LIVE camera app and stream
 * the microphone on s0 with their own speech recognition unloaded. Also supports manual / Korean-mode Live AI
 * entry where Visor starts the Gemini Live session directly and bridges s0 or local Bluetooth/phone mic audio.
 */
internal class LiveAi(
    private val context: Context,
    private val scope: CoroutineScope,
    private val host: LiveAiHost,
    private val display: () -> Boolean,
) {
    private val _phase = MutableStateFlow(LiveAiPhase.OFF)
    val phase: StateFlow<LiveAiPhase> = _phase.asStateFlow()

    /** The session id from ev289, and the Live AI interaction from START_INTERACTION (or manual entry). */
    @Volatile var sessionId = ""
        private set
    @Volatile var interaction = ""
        private set
    /** True when Live AI was started directly by Visor (Korean voice trigger or Home button) rather than glasses mode 2. */
    @Volatile var manual = false
        private set

    @Volatile private var startedAtMs = 0L
    @Volatile private var pendingLocale: Locale = Locale.KOREAN

    private var ears: GlassesEars? = null
    private var micDecoder: MicOpusDecoder? = null
    @Volatile private var liveSession: LiveModelSession? = null
    private var liveStartJob: Job? = null
    private var manualMicJob: Job? = null
    @Volatile private var startingLive = false
    @Volatile internal var s0MicSeen = false
        private set
    @Volatile private var lastS0MicAtMs = 0L
    @Volatile internal var usingCommAudio = false
        private set
    @Volatile internal var localMicActive = false
        private set
    @Volatile internal var hsActive = false
        private set
    @Volatile private var routeOwnerId = ""
    @Volatile private var yieldBtMicForCamera = false
    @Volatile private var hfpRouteActive = false
    private val micRouteLock = Any()
    private val earlyPcm = ArrayDeque<ShortArray>()

    private var keepalive: Job? = null
    @Volatile internal var activeAirId = ""
    private var heardAudio = false
    private val nonce = AtomicInteger(1)
    private var micChunks = 0

    val active: Boolean get() = _phase.value != LiveAiPhase.OFF

    /** Prevents a stale session-closed event from the previous session killing a freshly re-entered 2nd Live AI session. */
    fun canCloseFromSessionState(): Boolean =
        !manual && (_phase.value != LiveAiPhase.STARTING || System.currentTimeMillis() - startedAtMs > START_GRACE_MS)

    /** ev289 with mode LIVE_AI: the glasses are switching; the camera stream is the phone's to open. */
    fun onModeLiveAi(session: String, fields: Map<Int, Any?>, locale: Locale = pendingLocale) {
        host.note("Live AI: session mode LIVE_AI for $session (${deep(fields)})")
        pendingLocale = locale
        // Protect manual Live AI / Translate session from glasses mode events.
        if (active && manual) {
            host.note("Live AI: ignoring glasses mode LIVE_AI while manual session is active")
            return
        }
        // Ignore duplicate ev289 only when this exact session already has an active or connecting audio pipeline.
        if (active && !manual && session == sessionId && (liveSession != null || startingLive || ears != null)) return
        keepalive?.cancel()
        keepalive = null
        stopAudioInputs()
        manual = false
        sessionId = session
        interaction = ""
        heardAudio = false
        micChunks = 0
        s0MicSeen = false
        lastS0MicAtMs = 0L
        startedAtMs = System.currentTimeMillis()
        _phase.value = LiveAiPhase.STARTING
        host.cameraOn()
    }

    /** START_INTERACTION for Live AI: acknowledge it the way the server does, then listen. */
    suspend fun onStartInteraction(fields: Map<Int, Any?>, locale: Locale) {
        val rawId = fields[1].asText()
        val id = rawId.ifEmpty { sessionId.ifEmpty { UUID.randomUUID().toString() } }
        if (active && manual) {
            host.note("Live AI: ignoring glasses StartInteraction ($id) while manual session is active")
            return
        }
        if (active && !manual && interaction == id && (liveSession != null || startingLive || ears != null)) {
            host.note("Live AI: ignoring duplicate StartInteraction ($id)")
            return
        }
        host.note("Live AI: start interaction $id, use case ${fields[5]}, method ${fields[3]} (${deep(fields)})")
        manual = false
        pendingLocale = locale
        interaction = id
        activeAirId = id
        heardAudio = false
        micChunks = 0
        s0MicSeen = false
        lastS0MicAtMs = 0L
        startedAtMs = System.currentTimeMillis()
        _phase.value = LiveAiPhase.STARTING
        for ((event, body) in serverHello(id)) {
            host.event(event, body)
            delay(20)
        }
        keepAirSession("AsrStartListening", id)
        startAudioPipeline(locale, id)
        keepalive?.cancel()
        keepalive = scope.launch { keepAlive() }
    }

    /**
     * Manual / Korean-mode Live AI entry (e.g. "제미나이 라이브 온" in 3p_ko_KR.0 or tapping Home's Live AI button).
     * Opens the camera stream and connects directly to the live audio model without waiting for glasses mode 2.
     */
    fun startManual(locale: Locale, reason: String) {
        if (active && manual && (startingLive || liveSession != null || System.currentTimeMillis() - startedAtMs < 2_500L)) {
            host.note("Live AI: ignoring duplicate startManual ($reason) while manual session is active/starting")
            return
        }
        if (active) end("restarting Live AI ($reason)", returnToConversation = false)
        activeQuotaKey = currentQuotaKey()
        val now = System.currentTimeMillis()
        val lock = activeQuotaLock(now)
        if (lock != null) {
            val sec = ((lock.untilMs - now) / 1000L).coerceAtLeast(1L)
            host.note("Live AI: quota cooldown for [$activeQuotaKey] (${sec}s left) - ${lock.reason}")
            host.onQuotaExceeded(cooldown = true, reason = lock.reason, remainingSec = sec)
            host.onReturnedToConversation("quota cooldown (${sec}s left)")
            return
        }
        if (!host.useLiveModel) {
            host.note("Live AI: no live model configured; cannot start manual Live AI")
            host.onReturnedToConversation("no live model configured")
            return
        }
        manual = true
        pendingLocale = locale
        val id = "manual-${UUID.randomUUID()}"
        sessionId = id
        interaction = id
        heardAudio = false
        micChunks = 0
        s0MicSeen = false
        lastS0MicAtMs = 0L
        startedAtMs = System.currentTimeMillis()
        _phase.value = LiveAiPhase.STARTING
        host.note("Live AI: manual start ($reason)")
        startAudioPipeline(locale, id)
        // If s0 mic chunks do not arrive shortly (e.g. started from Home button), fall back to phone/headset AudioRecord.
        manualMicJob?.cancel()
        if (!active || interaction != id) return
        val airId = UUID.randomUUID().toString()
        activeAirId = airId
        keepalive?.cancel()
        keepalive = scope.launch {
            host.note("Live AI: starting manual keepalive (air=$airId)")
            for ((event, body) in serverHello(airId)) {
                if (!active || interaction != id) return@launch
                host.event(event, body)
                delay(20)
            }
            if (!active || interaction != id) return@launch
            keepAirSession("AsrStartListening", airId)
            keepAlive(airId, allowManual = true)
        }
        manualMicJob = scope.launch(Dispatchers.IO) {
            delay(MANUAL_MIC_FALLBACK_MS)
            var tryBt = true
            while (scope.isActive && active && manual && interaction == id) {
                if (yieldBtMicForCamera) {
                    delay(120L)
                    continue
                }
                if (lastS0MicAtMs > 0L && System.currentTimeMillis() - lastS0MicAtMs < S0_IDLE_FALLBACK_MS) {
                    delay(400L)
                    continue
                }
                val res = captureLocalMic(id, tryBt)
                if (res == MIC_DONE) break
                if (res == MIC_FALLBACK_PHONE) {
                    tryBt = false
                }
                delay(500L)
            }
        }
    }

    private val pipelineLock = Any()
    @Volatile private var pipelineEpoch = 0L

    private data class QuotaLock(val untilMs: Long, val reason: String)
    private val quotaLocks = ConcurrentHashMap<String, QuotaLock>()
    @Volatile private var activeQuotaKey: String = "default"

    private fun currentQuotaKey(): String {
        val raw = runCatching<String> { host.quotaScopeKey() }.getOrNull()?.trim()
        return if (raw.isNullOrEmpty()) "default" else raw
    }

    private fun activeQuotaLock(nowMs: Long = System.currentTimeMillis()): QuotaLock? {
        val key = activeQuotaKey
        val lock = quotaLocks[key] ?: return null
        if (nowMs >= lock.untilMs) {
            quotaLocks.remove(key, lock)
            return null
        }
        return lock
    }

    private fun isQuotaFailure(reason: String?): Boolean {
        val r = reason.orEmpty().lowercase()
        return "quota" in r || "billing" in r || "429" in r || "402" in r ||
            "resource_exhausted" in r || "depleted" in r || "credits" in r ||
            "rate limit" in r || "rate_limit" in r || "too many requests" in r
    }

    private fun handleLiveFailure(locale: Locale, rawReason: String) {
        if (isQuotaFailure(rawReason)) {
            val key = activeQuotaKey
            quotaLocks[key] = QuotaLock(System.currentTimeMillis() + 60_000L, rawReason)
            host.note("Live AI: quota exceeded for [$key], pausing auto-retry for 60s (no fallback to chat): $rawReason")
            host.onQuotaExceeded(cooldown = false, reason = rawReason, remainingSec = 60L)
            end("quota exceeded: $rawReason", returnToConversation = true)
            return
        }
        fallbackToEars(locale, rawReason)
    }

    private fun startAudioPipeline(locale: Locale, id: String) {
        val myEpoch = synchronized(pipelineLock) { ++pipelineEpoch }
        stopAudioInputs()
        if (host.useLiveModel) {
            val ok = synchronized(pipelineLock) {
                if (!active || interaction != id || pipelineEpoch != myEpoch) {
                    false
                } else {
                    startingLive = true
                    true
                }
            }
            if (!ok) return
            val decoder = runCatching {
                MicOpusDecoder { host.note("Live AI: $it") }
            }.getOrElse {
                if (pipelineEpoch == myEpoch) startingLive = false
                if (manual) {
                    host.note("Live AI: no Opus decoder (${it.message}); returning to conversation mode")
                    end("no Opus decoder (${it.message})", returnToConversation = true)
                    return
                }
                host.note("Live AI: no Opus decoder (${it.message}); fallback")
                startEars(locale)
                if (active && interaction == id && pipelineEpoch == myEpoch) {
                    _phase.value = LiveAiPhase.LISTENING
                }
                return
            }
            if (!active || interaction != id || pipelineEpoch != myEpoch) {
                if (pipelineEpoch == myEpoch) startingLive = false
                decoder.close()
                return
            }
            micDecoder = decoder
            val failureHandled = java.util.concurrent.atomic.AtomicBoolean(false)
            liveStartJob = scope.launch {
                val opened = try {
                    activeQuotaKey = currentQuotaKey()
                    val now = System.currentTimeMillis()
                    val lock = activeQuotaLock(now)
                    if (lock != null) {
                        val sec = ((lock.untilMs - now) / 1000L).coerceAtLeast(1L)
                        host.note("Live AI: quota cooldown for [$activeQuotaKey] (${sec}s left) - ${lock.reason}")
                        host.onQuotaExceeded(cooldown = true, reason = lock.reason, remainingSec = sec)
                        end("quota cooldown (${sec}s left)", returnToConversation = true)
                        return@launch
                    }
                    host.openLiveSession(locale) { detail ->
                        scope.launch {
                            if (active && interaction == id && pipelineEpoch == myEpoch && failureHandled.compareAndSet(false, true)) {
                                handleLiveFailure(locale, detail.ifBlank { "live audio dropped" })
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (active && interaction == id && pipelineEpoch == myEpoch && failureHandled.compareAndSet(false, true)) {
                        handleLiveFailure(locale, "live model failed (${e.message})")
                    }
                    return@launch
                }
                if (!active || interaction != id || pipelineEpoch != myEpoch) {
                    opened?.close()
                    return@launch
                }
                if (opened == null) {
                    val lock = activeQuotaLock()
                    if (lock != null) {
                        val sec = ((lock.untilMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(1L)
                        host.note("Live AI: quota cooldown active for [$activeQuotaKey]; skipping chat fallback")
                        host.onQuotaExceeded(cooldown = true, reason = lock.reason, remainingSec = sec)
                        end("quota cooldown (${sec}s left)", returnToConversation = true)
                    } else {
                        fallbackToEars(locale, "no live model ready")
                    }
                    return@launch
                }
                var displaced: LiveModelSession? = null
                var stale = false
                val buffered = synchronized(earlyPcm) {
                    if (!active || interaction != id || pipelineEpoch != myEpoch) {
                        stale = true
                        emptyList()
                    } else {
                        displaced = liveSession
                        liveSession = opened
                        startingLive = false
                        earlyPcm.toList().also { earlyPcm.clear() }
                    }
                }
                displaced?.close()
                if (stale) {
                    opened.close()
                    return@launch
                }
                if (active && interaction == id && pipelineEpoch == myEpoch) {
                    _phase.value = LiveAiPhase.LISTENING
                }
                if (!manual) {
                    buffered.forEach(opened::hearPcm16k)
                }
            }
        } else {
            startingLive = false
            startEars(locale)
            if (active && interaction == id && pipelineEpoch == myEpoch) {
                _phase.value = LiveAiPhase.LISTENING
            }
        }
    }

    /**
     * Re-entry safeguard: on a 2nd Live AI session some glasses firmware streams s0 audio right after ev289 mode 2
     * without sending a fresh START_INTERACTION. Bootstrap the audio pipeline here so Gemini still connects.
     */
    private fun ensurePipelineBootstrapped(streamInteraction: String) {
        if (!active || manual) return
        val id = synchronized(pipelineLock) {
            if (!active || manual || micDecoder != null || ears != null || startingLive) {
                return
            }
            val nextId = interaction.ifEmpty {
                streamInteraction.ifEmpty { sessionId.ifEmpty { UUID.randomUUID().toString() } }
            }
            interaction = nextId
            startingLive = true
            nextId
        }
        host.note("Live AI: bootstrapping audio pipeline for $id without START_INTERACTION")
        startAudioPipeline(pendingLocale, id)
        if (!manual) {
            scope.launch {
                for ((event, body) in serverHello(id)) {
                    host.event(event, body)
                    delay(20)
                }
                keepAirSession("AsrStartListening", id)
            }
            keepalive?.cancel()
            keepalive = scope.launch { keepAlive() }
        }
    }

    private fun feedLocalPcm(samples: ShortArray) {
        if (!active || samples.isEmpty()) return
        val session = liveSession
        if (session != null) {
            session.hearPcm16k(samples)
        } else if (startingLive) {
            synchronized(earlyPcm) {
                val live = liveSession
                if (live != null) {
                    live.hearPcm16k(samples)
                } else if (startingLive) {
                    if (earlyPcm.size >= MAX_EARLY_CHUNKS) earlyPcm.removeFirst()
                    earlyPcm.addLast(samples)
                }
            }
        } else {
            ears?.hearPcm(samples)
        }
    }

    private fun captureLocalMic(id: String, allowBt: Boolean): Int {
        if (!active || !manual || interaction != id) return MIC_DONE
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            host.note("Live AI: microphone permission is needed for manual Live AI")
            return MIC_DONE
        }
        if (!allowBt && lastS0MicAtMs > 0L && System.currentTimeMillis() - lastS0MicAtMs < S0_IDLE_FALLBACK_MS) {
            return MIC_RETRY
        }
        val am = context.getSystemService(android.media.AudioManager::class.java)
        val glassesAddr = host.glassesAddress()?.takeIf { it.isNotBlank() }
        val btList = if (allowBt) {
            am?.availableCommunicationDevices.orEmpty().filter {
                it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    it.type == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET
            }
        } else emptyList()
        val glassesDev = (if (glassesAddr != null) {
            btList.firstOrNull { it.address.equals(glassesAddr, ignoreCase = true) }
        } else null) ?: btList.firstOrNull { d ->
            val n = d.productName.toString().lowercase()
            "meta" in n || "ray-ban" in n || "rayban" in n || "oakley" in n ||
                "zebra" in n || "skyler" in n || "wayfarer" in n || "headliner" in n
        }

        if (allowBt && glassesDev == null) {
            val allDevs = am?.availableCommunicationDevices.orEmpty()
                .joinToString { "${it.type}:${it.productName}" }
            host.note("Live AI mic: no glasses BT headset matched (devs=[$allDevs]); skipping non-glasses HFP")
            return MIC_FALLBACK_PHONE
        }

        var prevMode = 0
        var ownsRoute = false
        if (!active || !manual || interaction != id) return MIC_DONE
        if (allowBt && am != null && glassesDev != null) {
            synchronized(micRouteLock) {
                if (!active || !manual || interaction != id) return MIC_DONE
                prevMode = am.mode
                val modeOk = runCatching {
                    am.mode = android.media.AudioManager.MODE_IN_COMMUNICATION
                }.isSuccess
                val routed = runCatching { am.setCommunicationDevice(glassesDev) }.getOrDefault(false)
                if (modeOk && routed) {
                    routeOwnerId = id
                    ownsRoute = true
                    hfpRouteActive = true
                    usingCommAudio = true
                } else {
                    runCatching { am.clearCommunicationDevice() }
                    runCatching { am.mode = prevMode }
                    host.note("Live AI mic: failed to route HFP/SCO to ${glassesDev.productName} (type ${glassesDev.type})")
                    return MIC_FALLBACK_PHONE
                }
            }
        }

        fun releaseRoute() {
            if (ownsRoute && am != null) {
                synchronized(micRouteLock) {
                    if (routeOwnerId == id) {
                        runCatching { am.clearCommunicationDevice() }
                        runCatching { am.mode = prevMode }
                        routeOwnerId = ""
                        hfpRouteActive = false
                    }
                }
            }
        }

        val minBuf = AudioRecord.getMinBufferSize(
            LOCAL_MIC_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            host.note("Live AI: invalid AudioRecord buffer size ($minBuf)")
            usingCommAudio = false
            releaseRoute()
            return MIC_DONE
        }

        val recorder = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                LOCAL_MIC_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf * 2, LOCAL_MIC_CHUNK_SAMPLES * 4),
            )
        }.getOrElse {
            host.note("Live AI: could not open microphone (${it.message})")
            usingCommAudio = false
            releaseRoute()
            return MIC_DONE
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            host.note("Live AI: microphone failed to initialize")
            usingCommAudio = false
            releaseRoute()
            return MIC_DONE
        }

        var result = MIC_RETRY
        var aec: android.media.audiofx.AcousticEchoCanceler? = null
        var ns: android.media.audiofx.NoiseSuppressor? = null
        try {
            if (ownsRoute && am != null && glassesDev != null) {
                val inputDev = am.getDevices(android.media.AudioManager.GET_DEVICES_INPUTS).firstOrNull {
                    it.type == glassesDev.type && it.address.equals(glassesDev.address, ignoreCase = true)
                }
                if (inputDev != null) recorder.setPreferredDevice(inputDev)
            } else if (!ownsRoute && am != null) {
                val builtinMic = am.getDevices(android.media.AudioManager.GET_DEVICES_INPUTS).firstOrNull {
                    it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC
                }
                if (builtinMic != null && runCatching { recorder.setPreferredDevice(builtinMic) }.getOrDefault(false)) {
                    host.note("Live AI mic: pinned phone fallback to built-in mic (${builtinMic.productName})")
                }
            }
            val sid = recorder.audioSessionId
            if (android.media.audiofx.AcousticEchoCanceler.isAvailable()) {
                aec = runCatching {
                    android.media.audiofx.AcousticEchoCanceler.create(sid)?.apply { enabled = true }
                }.getOrNull()
            }
            // Glasses HFP/SCO headset already runs on-device noise suppression; skip double NS on BT route.
            if (!ownsRoute && android.media.audiofx.NoiseSuppressor.isAvailable()) {
                ns = runCatching {
                    android.media.audiofx.NoiseSuppressor.create(sid)?.apply { enabled = true }
                }.getOrNull()
            }
            localMicActive = true
            val label = if (ownsRoute && glassesDev != null) {
                "glasses headset ${glassesDev.productName} (type ${glassesDev.type})"
            } else {
                "phone mic fallback (VOICE_COMMUNICATION)"
            }
            host.note("Live AI mic: opening $label aec=${aec?.enabled == true} ns=${ns?.enabled == true}")
            recorder.startRecording()
            val buf = ShortArray(LOCAL_MIC_CHUNK_SAMPLES)
            val startMs = System.currentTimeMillis()
            var lastRouteTryMs = startMs
            var lastLogMs = startMs
            var lastForeignWarnMs = 0L
            var lostSinceMs = 0L
            var everConnected = false
            var peak = 0
            var fed = 0
            while (scope.isActive && active && manual && interaction == id) {
                if (ownsRoute && yieldBtMicForCamera) {
                    host.note("Live AI mic: yielding HFP/SCO route for camera startup")
                    result = MIC_RETRY
                    break
                }
                if (!ownsRoute && lastS0MicAtMs > 0L && System.currentTimeMillis() - lastS0MicAtMs < S0_IDLE_FALLBACK_MS) {
                    break
                }
                val read = recorder.read(buf, 0, buf.size)
                if (!active || !manual || interaction != id) break
                if (read < 0) {
                    host.note("Live AI: microphone read error ($read)")
                    break
                }
                val now = System.currentTimeMillis()
                val routed = recorder.routedDevice
                val onAnyBt = routed != null && (
                    routed.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        routed.type == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET
                    )
                val routedAddr = routed?.address.orEmpty()
                val isGlassesRoute = routed != null && (
                    (glassesDev != null && routedAddr.isNotEmpty() && routedAddr.equals(glassesDev.address, ignoreCase = true)) ||
                        (glassesAddr != null && routedAddr.isNotEmpty() && routedAddr.equals(glassesAddr, ignoreCase = true)) ||
                        (glassesDev != null && routedAddr.isEmpty() && routed.productName.toString().equals(glassesDev.productName.toString(), ignoreCase = true))
                    )
                val onHs = onAnyBt && isGlassesRoute
                val onForeignBt = onAnyBt && !isGlassesRoute
                if (onForeignBt && now - lastForeignWarnMs >= 3_000L) {
                    lastForeignWarnMs = now
                    host.note("Live AI mic: foreign BT route ignored (dev=${routed?.productName ?: "none"} addr=$routedAddr type=${routed?.type ?: -1} ownsRoute=$ownsRoute)")
                }
                if (ownsRoute) {
                    if (onHs) {
                        lostSinceMs = 0L
                        if (!hsActive) {
                            hsActive = true
                            everConnected = true
                            host.note("Live AI mic: headset active (${routed?.productName}, addr=$routedAddr, type=${routed?.type}) after ${now - startMs}ms")
                        }
                    } else {
                        if (hsActive) {
                            hsActive = false
                            host.note("Live AI mic: headset route lost (now ${routed?.productName ?: "none"}, addr=$routedAddr, type=${routed?.type ?: -1})")
                        }
                        if (everConnected && lostSinceMs == 0L) lostSinceMs = now
                        if (!everConnected && now - startMs >= SCO_ATTACH_TIMEOUT_MS) {
                            host.note("Live AI mic: HFP/SCO timeout after ${SCO_ATTACH_TIMEOUT_MS}ms (routed=${routed?.productName ?: "none"} addr=$routedAddr); falling back")
                            result = MIC_FALLBACK_PHONE
                            break
                        }
                        if (everConnected && lostSinceMs > 0L && now - lostSinceMs >= SCO_ATTACH_TIMEOUT_MS) {
                            host.note("Live AI mic: HFP/SCO stayed lost for ${SCO_ATTACH_TIMEOUT_MS}ms (routed=${routed?.productName ?: "none"} addr=$routedAddr); falling back")
                            result = MIC_FALLBACK_PHONE
                            break
                        }
                        if (am != null && glassesDev != null && now - lastRouteTryMs >= 1_500L) {
                            lastRouteTryMs = now
                            runCatching { am.setCommunicationDevice(glassesDev) }
                        }
                    }
                }
                if (read > 0 && (if (ownsRoute) onHs else !onForeignBt)) {
                    for (i in 0 until read) {
                        val a = kotlin.math.abs(buf[i].toInt())
                        if (a > peak) peak = a
                    }
                    feedLocalPcm(if (read == buf.size) buf.copyOf() else buf.copyOf(read))
                    fed++
                }
                if (now - lastLogMs >= 5_000L) {
                    lastLogMs = now
                    host.note("Live AI mic: dev=${routed?.productName ?: "none"}(${routed?.type ?: -1}) onHs=$onHs aec=${aec?.enabled == true} ns=${ns?.enabled == true} peak=$peak fed=$fed")
                    peak = 0
                    fed = 0
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            host.note("Live AI: microphone capture stopped (${e.message})")
        } finally {
            localMicActive = false
            hsActive = false
            usingCommAudio = false
            runCatching { aec?.release() }
            runCatching { ns?.release() }
            runCatching { recorder.stop() }
            runCatching { recorder.release() }
            releaseRoute()
        }
        return result
    }

    private fun startEars(locale: Locale): GlassesEars =
        GlassesEars(context, locale, onUtterance = ::heard, onProblem = { host.note("Live AI: $it") }, keepAudio = host.wantAudio()).also {
            ears = it
            it.start()
        }

    private fun fallbackToEars(locale: Locale, why: String) {
        if (!active) return
        host.note("Live AI: $why; returning to conversation mode")
        end("$why; returning to conversation mode", returnToConversation = true)
    }

    private fun stopAudioInputs() {
        liveStartJob?.cancel()
        liveStartJob = null
        manualMicJob?.cancel()
        manualMicJob = null
        startingLive = false
        liveSession?.close()
        liveSession = null
        micDecoder?.reportOdd()
        micDecoder?.close()
        micDecoder = null
        synchronized(earlyPcm) { earlyPcm.clear() }
        ears?.stop()
        ears = null
    }

    /** The glasses' own header for their microphone stream. */
    fun onMicHeader(streamInteraction: String, fields: String) {
        host.note("Live AI: microphone stream $fields")
        if (active) ensurePipelineBootstrapped(streamInteraction)
    }

    /** A chunk of the microphone. The first one is the audio payload the server acknowledges as received. */
    fun onMic(chunk: ByteArray) {
        if (!active) return
        s0MicSeen = true
        lastS0MicAtMs = System.currentTimeMillis()
        if (manual && localMicActive && hsActive) return
        if (micChunks++ < 3) host.note("Live AI: microphone chunk ${chunk.size} bytes ${chunk.toHexString(0, minOf(24, chunk.size))}")
        ensurePipelineBootstrapped(interaction)
        if (!heardAudio && interaction.isNotEmpty() && !manual) {
            heardAudio = true
            scope.launch { firstPayload(PAYLOAD_AUDIO) }
        }
        val decoder = micDecoder
        if (decoder != null) {
            decoder.decode(chunk) { samples, _ ->
                feedLocalPcm(samples)
            }
        } else {
            ears?.hear(chunk)
        }
    }

    /** Called when the glasses close a 3p interaction so manual Live AI switches immediately to local mic. */
    fun onGlassesMicClosed() {
        if (!active || !manual) return
        lastS0MicAtMs = 0L
    }

    /** The camera's first frame, acknowledged as the video payload. */
    fun onFirstFrame() {
        if (active && interaction.isNotEmpty() && !manual) scope.launch { firstPayload(PAYLOAD_VIDEO) }
    }

    private suspend fun firstPayload(type: Int) {
        val id = interaction
        host.event(EV_LIVE_AI_CLIENT_RECEIVED_FIRST_FRAME, ThriftWriter().str(1, id).i32(2, type).i32(3, 0).done())
        delay(20)
        val now = System.currentTimeMillis()
        host.event(
            EV_LIVE_AI_STREAM_INITIATION_ACK,
            ThriftWriter().i32(1, type).i64(2, now).i64(3, now).str(4, id).str(5, "$SERVER_HOST:tsp_lla/assistant/sgserver").done(),
        )
        host.note("Live AI: acknowledged the first ${if (type == PAYLOAD_AUDIO) "audio" else "video"}")
        if (type == PAYLOAD_AUDIO && active && interaction == id) _phase.value = LiveAiPhase.LISTENING
    }

    /** An utterance the ears finished: a sub-interaction opens with its speech, then the answer follows. */
    private fun heard(text: String, startMs: Long, endMs: Long) {
        if (!active) return
        if (host.onUserSpeech(text)) return
        if (LIVE_AI_STOP_PHRASE.matches(text.trim())) {
            end("stopped by voice: $text")
            return
        }
        val sub = UUID.randomUUID().toString()
        val audio = if (host.wantAudio()) ears?.wav(startMs, endMs) else null
        host.note("Live AI: heard \"$text\" ($startMs to $endMs ms)")
        val id = interaction
        scope.launch {
            if (!manual) {
                host.event(EV_START_OF_USER_SPEECH, ThriftWriter().str(1, sub).i64(2, startMs).done())
                host.event(EV_FINAL_TRANSCRIPTION, ThriftWriter().str(1, text).i32(2, 0).str(4, "").bool(7, false).str(8, sub).i64(13, endMs).done())
            }
            // Ended while those went out: the session stays off.
            if (!active || interaction != id) return@launch
            _phase.value = LiveAiPhase.THINKING
            try {
                host.answer(sub, text, audio)
            } finally {
                if (active && interaction == id) _phase.value = LiveAiPhase.LISTENING
            }
        }
    }

    /** FrameKeepAlive and KeepWearableAirSessionAlive, as the app keeps a session it is serving. */
    private suspend fun keepAlive(airId: String = interaction, allowManual: Boolean = false) {
        while (scope.isActive && active && (allowManual || !manual)) {
            delay(KEEPALIVE_MS)
            host.event(EV_FRAME_KEEP_ALIVE, ThriftWriter().i64(1, System.currentTimeMillis()).i32(2, nonce.getAndIncrement()).done())
            keepAirSession("LiveAiSession", airId)
        }
    }

    /** KeepWearableAirSessionAlive; a Display also gets the interaction it belongs to. */
    private suspend fun keepAirSession(reason: String, id: String) {
        val keep = ThriftWriter().str(1, reason).i32(2, AIR_SESSION_MS).i32(3, nonce.getAndIncrement())
        if (display()) keep.str(4, id)
        host.event(EV_KEEP_AIR_SESSION_ALIVE, keep.done())
    }

    /** The glasses ended it, or the link went: stop listening and close the camera. */
    /** Temporarily release the glasses' HFP/SCO call mic so the app manager grants priority to camera startup. */
    suspend fun pauseHfpForCamera(reason: String, waitMs: Long = 1_200L) {
        if (!active || !manual) return
        yieldBtMicForCamera = true
        host.note("Live AI: yielding HFP/SCO mic for camera ($reason)")
        val deadline = System.currentTimeMillis() + waitMs
        while ((hfpRouteActive || usingCommAudio) && System.currentTimeMillis() < deadline) {
            delay(40L)
        }
        delay(250L)
    }

    /** Re-acquire the glasses' HFP/SCO call mic after camera startup settles. */
    fun resumeHfpAfterCamera(reason: String) {
        if (!yieldBtMicForCamera) return
        yieldBtMicForCamera = false
        host.note("Live AI: resuming HFP/SCO mic ($reason)")
    }

    fun end(why: String, returnToConversation: Boolean = true) {
        yieldBtMicForCamera = false
        hfpRouteActive = false
        val wasActive = active
        val wasManual = manual
        val prevInteraction = interaction
        val prevAirId = activeAirId
        val hadState = wasActive || wasManual || interaction.isNotEmpty() || sessionId.isNotEmpty() ||
            liveSession != null || liveStartJob != null || manualMicJob != null || ears != null
        synchronized(pipelineLock) { ++pipelineEpoch }
        if (wasActive) host.note("Live AI: ended ($why)")
        _phase.value = LiveAiPhase.OFF
        keepalive?.cancel()
        keepalive = null
        activeAirId = ""
        stopAudioInputs()
        if (wasActive && (prevAirId.isNotEmpty() || prevInteraction.isNotEmpty())) {
            scope.launch {
                val closeId = prevAirId.ifEmpty { prevInteraction }
                if (closeId.isNotEmpty() && !closeId.startsWith("manual-")) {
                    runCatching {
                        host.event(
                            EV_MWA_VOICE_INTERACTION_COMPLETE,
                            interactionComplete(closeId, "", expectsAnswer = false, followUp = false),
                        )
                    }
                    runCatching {
                        val dropKeep = ThriftWriter().str(1, "LiveAiEnded").i32(2, 0).i32(3, nonce.getAndIncrement())
                        if (display()) dropKeep.str(4, closeId)
                        host.event(EV_KEEP_AIR_SESSION_ALIVE, dropKeep.done())
                    }
                }
                if (prevInteraction.isNotEmpty() && prevInteraction != closeId && !prevInteraction.startsWith("manual-")) {
                    runCatching {
                        host.event(
                            EV_MWA_VOICE_INTERACTION_COMPLETE,
                            interactionComplete(prevInteraction, "", expectsAnswer = false, followUp = false),
                        )
                    }
                }
            }
        }
        interaction = ""
        sessionId = ""
        heardAudio = false
        micChunks = 0
        s0MicSeen = false
        lastS0MicAtMs = 0L
        localMicActive = false
        hsActive = false
        usingCommAudio = false
        manual = false
        startedAtMs = 0L
        if (wasActive) host.cameraOff()
        if (returnToConversation && hadState) host.onReturnedToConversation(why)
    }

    private companion object {
        const val PAYLOAD_AUDIO = 1
        const val PAYLOAD_VIDEO = 2
        const val KEEPALIVE_MS = 5_000L
        const val AIR_SESSION_MS = 10_000
        const val MAX_EARLY_CHUNKS = 50
        const val START_GRACE_MS = 1_500L
        const val MANUAL_MIC_FALLBACK_MS = 1_200L
        const val S0_IDLE_FALLBACK_MS = 2_000L
        const val LOCAL_MIC_RATE = 16_000
        const val LOCAL_MIC_CHUNK_SAMPLES = 640
        const val SCO_ATTACH_TIMEOUT_MS = 4_000L
        const val MIC_DONE = 0
        const val MIC_RETRY = 1
        const val MIC_FALLBACK_PHONE = 2
        val LIVE_AI_STOP_PHRASE = Regex(
            """^(제미나이\s*라이브\s*(오프|꺼|꺼줘|종료|끝|중지)|라이브\s*(에이아이|ai)?\s*(오프|꺼|꺼줘|종료|끝|중지)|stop\s+live\s+ai|end\s+live\s+ai)[.!?,~\s]*$""",
            RegexOption.IGNORE_CASE,
        )
    }
}
