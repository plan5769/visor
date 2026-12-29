package com.macedonga.visor.core.assistant

import com.macedonga.visor.core.connection.decodeInputs
import com.macedonga.visor.core.connection.isDeviceStateType
import com.macedonga.visor.core.session.ServiceData
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.merge
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Resources
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.view.textclassifier.TextClassificationManager
import android.view.textclassifier.TextLanguage
import com.macedonga.visor.core.assistant.mcp.ToolAction
import com.macedonga.visor.core.assistant.mcp.ToolResult
import com.macedonga.visor.core.connection.GlassesConnection
import com.macedonga.visor.core.connection.GlassesLink
import com.macedonga.visor.core.connection.SVC_STATUS
import com.macedonga.visor.core.connection.SnApp
import com.macedonga.visor.core.media.AirshipReceiver
import com.macedonga.visor.core.media.ExtraFiles
import com.macedonga.visor.core.media.NAMESPACE_SHARING
import com.macedonga.visor.core.media.Offer
import com.macedonga.visor.core.media.Received
import com.macedonga.visor.core.protocol.Thrift
import com.macedonga.visor.core.protocol.ThriftWriter
import com.macedonga.visor.core.protocol.Wire
import com.macedonga.visor.core.session.DataXConnection
import com.macedonga.visor.core.session.DataXMessage
import com.macedonga.visor.core.session.LinkState
import com.macedonga.visor.core.session.Responder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDate
import java.util.Base64
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

enum class AssistantPhase { OFF, WAITING, REGISTERING, LISTENING, THINKING, SPEAKING }

/** "Hey Meta" answered by this phone: svc15 registration on each link, then every turn answered with the user's model. */
class Assistant(
    private val context: Context,
    private val connection: GlassesConnection,
    private val voice: Voice,
    private val brain: Brain,
    private val store: AssistantConfigStore,
    airship: AirshipReceiver,
    /** Every turn, kept by day, with the photos the answers were given. */
    val diary: Diary,
    /** The Live view's Wi-Fi session while there is one: "Hey Meta" keeps working on it. */
    liveSession: Flow<DataXConnection?>,
    /** The Live view's Wi-Fi svc28 pushes so action button presses still arrive while BLE is paused. */
    private val liveWifiData: Flow<ServiceData> = emptyFlow(),
    /** The Live view's picture now, when one runs: the image for every question asked meanwhile. */
    private val liveFrame: suspend () -> ByteArray?,
    /** The camera stream for Live AI: on, off, and whether frames are coming. */
    private val camera: LiveAiCamera,
    /** The photos the glasses take for questions, on svc53. */
    private val glassesPhotos: GlassesPhotos,
    /** The voice the glasses speak in (assistant_voice_id), for answers in their own voice. */
    private val glassesVoice: () -> String?,
    /** The wearer asked the glasses for detailed Live AI answers (detailed_responses_live_ai_enabled). */
    private val liveAiDetailed: () -> Boolean,
    /** Conversation focus, which the phone starts when the wearer asks for it by voice. */
    private val hearing: Hearing,
    /** How long the glasses wait for an answer (assistant_on_sn.default_processing_timeout_s), when known. */
    private val processingTimeoutS: () -> Long?,
    /** The phone's player, for pausing, resuming and skipping by voice. */
    private val phone: Phone,
    /** The connected glasses have a display: each answer then comes with a card for it. */
    private val display: () -> Boolean,
    private val cameraAction: suspend (CameraAction) -> Boolean,
    /** Apps that answer the questions naming them, through the VDK. */
    private val apps: AppVoices,
    /** A full-resolution still for analysis (shutter, then import), scaled to 1600 px. */
    private val fullStill: suspend (log: (String) -> Unit) -> ByteArray? = { null },
) : Responder {
    private suspend fun takeStill(): ByteArray? = fullStill { say(it) }

    // A send on a channel the glasses closed, or after the link went, throws: it is logged, not a crash.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> say("Failed: $e") })

    private val _phase = MutableStateFlow(AssistantPhase.WAITING)
    val phase: StateFlow<AssistantPhase> = _phase.asStateFlow()

    /** Every turn, oldest first. */
    val turns: StateFlow<List<TurnRecord>> = diary.turns
    private val photos: File get() = diary.photos
    private val audioDir: File get() = diary.audio

    // Days whose lines are being written, and the last turn each failed for, so a failure is not retried until there is more.
    private val writing: MutableSet<LocalDate> = Collections.newSetFromMap(ConcurrentHashMap())
    private val linesFailed = ConcurrentHashMap<LocalDate, Long>()

    private val _notes = MutableSharedFlow<String>(extraBufferCapacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val notes: SharedFlow<String> = _notes.asSharedFlow()

    /** The wearer's own wake phrase, enrolled on the glasses: the phone hears it and leaves it out like "Hey Meta". */
    @Volatile
    var customWakePhrase: String? = null
        set(value) {
            val phrase = value?.trim()?.ifBlank { null }
            field = phrase
            val words = phrase?.split(Regex("[^\\p{L}\\p{N}]+"))?.filter { it.isNotEmpty() }.orEmpty()
            val pattern = words.joinToString("[\\s,.!?-]*") { Regex.escape(it) }.ifEmpty { null }
            customStart = pattern?.let { Regex("^$it[\\s,.!?]+", RegexOption.IGNORE_CASE) }
            customOnly = pattern?.let { Regex("^$it[\\s,.!?]*$", RegexOption.IGNORE_CASE) }
            brain.wakePhrase = phrase
        }

    @Volatile
    private var customStart: Regex? = null

    @Volatile
    private var customOnly: Regex? = null

    private fun isWakeWordOnly(text: String): Boolean =
        WAKE_WORD_ONLY.matches(text.trim()) || customOnly?.matches(text.trim()) == true

    /** [text] without the wearer's own wake phrase at its start. */
    private fun withoutCustomWake(text: String): String =
        customStart?.let { text.trim().replace(it, "").trim().ifEmpty { null } } ?: text

    /** The glasses' custom wake word enrolment, over this session. */
    val wakeWord = CustomWakeWord(
        send = { id, body ->
            val l = link
            val m0 = l?.m0
            if (l == null || m0 == null) false
            else runCatching { sendNetEvent(l, m0, netEvent(id, body)) }
                .onFailure { say("Custom wake word: event $id did not go: ${it.message}") }
                .isSuccess
        },
        headset = { ms, note, peak ->
            headsetTake(context, (connection.state.value.target?.link as? GlassesLink.Bluetooth)?.address, ms, note, peak)
        },
    )

    /**
     * A NetEvent onto the session, at [type]. As the Meta app sends them: over 1 KB, to glasses of assistant protocol 1
     * or later, as a segmented message, a header (1002) {1 type, 2 size, 3 id} then pieces (1003) {1 bytes, 2 id, 3 last}.
     */
    private suspend fun sendNetEvent(l: Link, m0: Int, event: ByteArray, type: Int = MT_NET_EVENT) {
        if (event.size <= SEGMENT_BYTES || l.protocol == 0) return l.mux.send(m0, event, messageType = type)
        val id = UUID.randomUUID().toString().encodeToByteArray()
        l.mux.send(m0, Wire.fieldVarint(1, MT_NET_EVENT.toLong()) + Wire.fieldVarint(2, event.size.toLong()) + Wire.fieldBytes(3, id), messageType = MT_SEGMENTED_HEADER)
        var at = 0
        while (at < event.size) {
            val end = minOf(event.size, at + SEGMENT_BYTES)
            val piece = Wire.fieldBytes(1, event.copyOfRange(at, end)) + Wire.fieldBytes(2, id) + Wire.fieldVarint(3, if (end == event.size) 1 else 0)
            l.mux.send(m0, piece, messageType = MT_SEGMENTED_BUFFER)
            at = end
        }
    }

    private val liveAi: LiveAi = LiveAi(context, scope, object : LiveAiHost {
        override suspend fun event(id: Int, body: ByteArray) {
            val l = link ?: return
            val m0 = l.m0 ?: return
            sendNetEvent(l, m0, netEvent(id, body))
        }

        override suspend fun answer(subInteraction: String, question: String, audio: ByteArray?) {
            link?.let { liveAnswer(it, subInteraction, question, audio) }
        }

        override fun wantAudio(): Boolean = this@Assistant.wantAudio()

        override fun quotaScopeKey(): String {
            val cfg = store.config.value
            val tier = if (cfg.autoKeySwitch) "auto" else if (cfg.isManualFree) "free" else "paid"
            val mode = if (_translateMode.value || translateTargetLang != null) "translate" else "live"
            val keySuffix = cfg.activeLiveConfig.apiKey.takeLast(6)
            return "$tier:$mode:$keySuffix"
        }

        override val useLiveModel: Boolean
            get() {
                val cfg = store.config.value
                return _translateMode.value || translateTargetLang != null ||
                    cfg.activeLiveConfig.hasLiveModel || (cfg.autoKeySwitch && cfg.hasLiveModel)
            }

        override suspend fun openLiveSession(locale: Locale, onFailed: (String) -> Unit): LiveModelSession? =
            startLiveModelSession(locale, onFailed)

        override fun cameraOn() {
            // BLE svc51350 returns 0xc001 on this firmware; Wi-Fi Live view remains untouched.
        }

        override fun cameraOff() {
            camera.off()
        }

        override fun note(text: String) = say(text)

        override fun onUserSpeech(text: String): Boolean = handleLiveUserSpeech(text)

        override fun onReturnedToConversation(why: String) {
            val wasTranslate = _translateMode.value
            liveModeSwitching = false
            lastLiveTriggerAtMs = 0L
            translateEpoch.incrementAndGet()
            translateTargetLang = null
            activeTranslateLang = null
            _translateMode.value = false
            resetLiveCameraState()
            activeLiveSession = null
            restoreLiveCallVolume()
            activeLivePlayout = null
            val l = link
            if (l != null && store.config.value.enabled) {
                setPhase(l, AssistantPhase.LISTENING)
            } else {
                _phase.value = if (!store.config.value.enabled) AssistantPhase.OFF else AssistantPhase.WAITING
            }
            announceLiveModeOff(wasTranslate, why)
        }

        override fun onQuotaExceeded(cooldown: Boolean, reason: String, remainingSec: Long) {
            announceQuotaNotice(cooldown, reason, remainingSec)
        }

        override fun glassesAddress(): String? =
            (connection.state.value.target?.link as? GlassesLink.Bluetooth)?.address
    }, display)

    @Volatile private var activeTranslateLang: String? = null
    private val TRANSLATE_EXPLICIT_EXIT = Regex(
        "(?:번역|통역|라이브|제미나이|대화\\s*모드|live\\s*ai|live\\s*mode|translate|translation|interpreter|conversation\\s*mode)",
        RegexOption.IGNORE_CASE,
    )

    @Volatile
    var onSwitchToMetaVoice: (() -> Unit)? = null

    private val switchToMetaRegex = Regex(
        """(?:메타\s*(?:ai|에이아이)?\s*모드|메타(?:로|으로)\s*(?:전환|바꿔|변경|넘겨)|보이저\s*(?:꺼줘|꺼|중지|종료|대기)|switch\s+to\s+meta(?:\s+ai)?|meta\s+mode)""",
        RegexOption.IGNORE_CASE,
    )

    private fun isSwitchToMetaCommand(text: String): Boolean =
        switchToMetaRegex.containsMatchIn(text.trim())

    @Volatile
    private var liveCameraOn = false
    @Volatile private var liveCameraJob: Job? = null
    private val liveCameraEpoch = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var lastCameraFailAtMs = 0L
    @Volatile private var lastCameraCueAtMs = 0L
    @Volatile private var lastThermalCueAtMs = 0L
    @Volatile private var lastTerminalCameraCueAtMs = 0L
    @Volatile private var lastThermalWasThrottled = false
    private val lastCameraCueKey = java.util.concurrent.atomic.AtomicReference<String?>(null)
    private val cameraCueMutex = kotlinx.coroutines.sync.Mutex()
    @Volatile private var lastActionToggleMs = 0L
    private val svc28EmptyLogs = java.util.concurrent.atomic.AtomicInteger(0)
    private val svc28Type2022Logs = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var liveModeSwitching = false
    @Volatile private var lastLiveTriggerAtMs = 0L
    @Volatile private var lastExitCueAtMs = 0L

    @Volatile
    private var activeLiveSession: LiveModelSession? = null
    @Volatile private var activeLivePlayout: LiveAudioPlayout? = null

    private val cameraOnPhrase = Regex(
        """(?:(?:안경\s*)?(?:카메라|비전|캠|화면\s*공유|시야\s*공유)\s*(?:을|를)?\s*(?:좀\s*)?(?:켜\s*(?:주세요|줘요|줘|줄래|봐\s*줘|봐\s*라|봐\s*요|봐|라고|라|요|자)|켜(?=$|[\s.!?,~])|키\s*(?:줘|자)|온(?=$|[\s.!?,~])|on\b|시작|보여\s*줘)|화면\s*(?:을|를)?\s*(?:좀\s*)?(?:보여\s*줘|봐\s*줘|공유\s*해\s*줘|공유)|(?:turn\s+on\s+(?:the\s+)?camera|camera\s+on|enable\s+camera|share\s+(?:my\s+)?(?:view|camera|screen)))""",
        RegexOption.IGNORE_CASE,
    )
    private val cameraOffPhrase = Regex(
        """(?:(?:안경\s*)?(?:카메라|비전|캠|화면\s*공유|시야\s*공유)\s*(?:을|를)?\s*(?:좀\s*)?(?:꺼\s*(?:주세요|줘요|줘|줄래|라고|라|요|자)|꺼(?=$|[\s.!?,~])|끄\s*(?:자|고)|오프|off\b|종료|중지|닫아\s*줘|닫아)|(?:turn\s+off\s+(?:the\s+)?camera|camera\s+off|disable\s+camera|stop\s+sharing))""",
        RegexOption.IGNORE_CASE,
    )
    private val visionLiveStartPhrase = Regex(
        """(?:(?:화면\s*공유|시야\s*공유|카메라|비전)\s*(?:으로\s*)?라이브(?:\s*모드|\s*에이아이|\s*ai)?\s*(?:켜|키|시작|실행)|라이브\s*(?:화면\s*공유|시야\s*공유|카메라|비전)\s*(?:켜|키|시작|실행)|(?:start\s+)?live\s+(?:vision|camera|screen\s*share))""",
        RegexOption.IGNORE_CASE,
    )
    private val visualQueryPhrase = Regex(
        """(?:뭐가\s*보여|뭐\s*보여|보여\s*줘|앞에\s*뭐|이게\s*뭐|이거\s*뭐|주변\s*보|카메라\s*보|what\s+do\s+you\s+see|what\s+is\s+this|look\s+at)""",
        RegexOption.IGNORE_CASE,
    )

    private fun handleActionButtonForVision(source: String, gesture: String) {
        if (source != "action_button") return
        // Handle a single release event so DOWN+UP never double-toggles.
        if (gesture != "SHORT_PRESS_UP" && gesture != "LONG_PRESS_UP") {
            say("Action button gesture ignored: $gesture (live=${liveAi.active})")
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastActionToggleMs < 800L) return
        if (gesture == "LONG_PRESS_UP" && !_translateMode.value && liveAi.active) {
            lastActionToggleMs = now
            say("Action button LONG_PRESS_UP inside Live AI -> stopping Live AI")
            stopLiveAi("action button long press")
            return
        }
        val session = activeLiveSession
        if (!liveAi.active || _translateMode.value || session == null) {
            if (gesture == "LONG_PRESS_UP" && !_translateMode.value && !liveAi.active) {
                lastActionToggleMs = now
                say("Action button LONG_PRESS_UP outside Live AI -> starting hands-free Live AI with vision")
                startManualLiveAi("action button vision", withVision = true)
            } else {
                say("Action button ignored outside Live AI (gesture=$gesture, active=${liveAi.active}, translate=${_translateMode.value}, session=${session != null})")
            }
            return
        }
        if (camera.isBusy && !liveCameraOn) {
            say("Action button SHORT_PRESS_UP skipped (camera stream busy)")
            return
        }
        lastActionToggleMs = now
        if (liveCameraOn) {
            turnOffLiveCamera("action button")
        } else {
            turnOnLiveCamera("action button")
        }
    }

    private fun playCameraToggleTone(on: Boolean) {
        val playout = activeLivePlayout ?: LiveAudioPlayout()
        // ON: rising D5->A5, OFF: falling E5->A4 (distinct from 440->311 error and 784->1047 entry chime).
        val freqs = if (on) intArrayOf(587, 880) else intArrayOf(660, 440)
        runCatching { playToneCue(playout, freqs, isError = false) }
    }

    private val cameraOpGate = kotlinx.coroutines.sync.Mutex()
    private val _liveCameraActive = kotlinx.coroutines.flow.MutableStateFlow(false)
    val liveCameraActive: kotlinx.coroutines.flow.StateFlow<Boolean> get() = _liveCameraActive
    private val _liveCameraStarting = kotlinx.coroutines.flow.MutableStateFlow(false)
    val liveCameraStarting: kotlinx.coroutines.flow.StateFlow<Boolean> get() = _liveCameraStarting
    private val _liveCameraThrottled = kotlinx.coroutines.flow.MutableStateFlow(false)
    val liveCameraThrottled: kotlinx.coroutines.flow.StateFlow<Boolean> get() = _liveCameraThrottled
    private val _liveCameraThermal = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val liveCameraThermal: kotlinx.coroutines.flow.StateFlow<String?> get() = _liveCameraThermal
    private val _liveCameraNotice = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val liveCameraNotice: kotlinx.coroutines.flow.StateFlow<String?> get() = _liveCameraNotice
    @Volatile private var latestCameraThermal: String? = null

    /** Headless toggle callable from notification quick action, tile, or Home card. */
    fun toggleLiveCamera(reason: String = "quick action") {
        if (!liveAi.active || _translateMode.value) {
            startManualLiveAi("$reason vision", withVision = true)
            return
        }
        if (liveCameraOn) turnOffLiveCamera(reason) else turnOnLiveCamera(reason)
    }

    /** Wait for a live frame or immediate stream failure, without a blind 30s stall. */
    private suspend fun awaitCameraReadyOrFail(timeoutMs: Long, isReady: suspend () -> Boolean): String? {
        val failureSignal = CompletableDeferred<String>()
        val failWatch = scope.launch {
            val err = camera.failure.filterNotNull().first()
            failureSignal.complete(err)
        }
        try {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (isReady()) return null
                if (failureSignal.isCompleted) return failureSignal.getCompleted()
                delay(250L)
            }
            return "TIMEOUT_${timeoutMs / 1000}S"
        } finally {
            failWatch.cancel()
        }
    }

    private data class CameraFeedback(
        val key: String,
        val spoken: String,
        val notice: String? = null,
        val isError: Boolean = false,
        val isTerminal: Boolean = false,
    )

    private fun cameraStopFeedback(code: Long, retrying: Boolean): CameraFeedback = when (code) {
        1L, 13L, 20L -> CameraFeedback("STOP_USER", "카메라가 꺼졌습니다.", null, isTerminal = true)
        4L, 16L -> CameraFeedback("STOP_BATTERY", "안경 배터리가 부족해 카메라를 껐습니다.", "배터리 부족으로 종료됨", isError = true, isTerminal = true)
        5L -> CameraFeedback("STOP_THERMAL", "안경 발열로 인해 카메라를 껐습니다.", "발열 보호로 종료됨", isError = true, isTerminal = true)
        6L -> CameraFeedback("STOP_INACTIVITY", "일정 시간 사용하지 않아 카메라가 꺼졌습니다.", "미사용으로 자동 종료됨", isTerminal = true)
        7L -> if (retrying) {
            CameraFeedback("RETRY_CAM_ERR", "안경 카메라 오류로 다시 연결하는 중입니다.", "카메라 오류로 재연결 중…", isError = true)
        } else {
            CameraFeedback("STOP_CAM_ERR", "안경 카메라 오류로 영상이 중단됐습니다.", "카메라 오류로 중단됨", isError = true, isTerminal = true)
        }
        8L -> CameraFeedback("STOP_DOFF", "안경을 벗어 카메라를 껐습니다.", "안경 벗음으로 종료됨", isTerminal = true)
        9L -> CameraFeedback("STOP_TEMPLES", "안경 다리를 접어 카메라를 껐습니다.", "다리 접음으로 종료됨", isTerminal = true)
        10L -> if (retrying) {
            CameraFeedback("RETRY_AUDIO_ERR", "안경 오디오 오류로 다시 연결하는 중입니다.", "오디오 오류로 재연결 중…", isError = true)
        } else {
            CameraFeedback("STOP_AUDIO_ERR", "안경 오디오 오류로 카메라를 껐습니다.", "오디오 오류로 종료됨", isError = true, isTerminal = true)
        }
        12L -> CameraFeedback("STOP_POWER", "안경 전력 부족으로 카메라를 껐습니다.", "전력 부족으로 종료됨", isError = true, isTerminal = true)
        14L -> CameraFeedback("STOP_TAMPER", "안경 보호 상태로 인해 카메라를 껐습니다.", "보호 상태로 종료됨", isError = true, isTerminal = true)
        15L -> CameraFeedback("STOP_HW_TOGGLE", "안경 버튼으로 카메라가 꺼졌습니다.", null, isTerminal = true)
        2L, 18L, 21L -> CameraFeedback("STOP_PREEMPT", "다른 기능이나 앱이 카메라를 사용해 꺼졌습니다.", "다른 앱 사용으로 종료됨", isTerminal = true)
        3L, 23L -> CameraFeedback("STOP_SHUTDOWN", "안경 시스템이 종료돼 카메라를 껐습니다.", "안경 시스템 종료됨", isError = true, isTerminal = true)
        11L, 17L, 22L -> if (retrying) {
            CameraFeedback("RETRY_SIGNAL", "신호가 불안정해 다시 연결하는 중입니다.", "신호 불안정 · 재연결 중…", isError = true)
        } else {
            CameraFeedback("STOP_SIGNAL", "무선 신호가 불안정하거나 전송 오류가 발생해 카메라를 껐습니다.", "신호 오류로 종료됨", isError = true, isTerminal = true)
        }
        19L -> CameraFeedback("STOP_VERSION", "안경 펌웨어에서 카메라 스트림을 지원하지 않습니다.", "펌웨어 미지원", isError = true, isTerminal = true)
        else -> CameraFeedback("STOP_OTHER_$code", "안경에서 카메라가 중단됐습니다.", "안경에서 중단됨", isError = true, isTerminal = true)
    }

    private fun cameraFailFeedback(raw: String): CameraFeedback {
        if (raw.startsWith("thermal protection:", ignoreCase = true)) {
            return CameraFeedback("THERMAL_SHUTDOWN", "안경 발열로 인해 카메라를 껐습니다.", "발열 보호로 종료됨", isError = true, isTerminal = true)
        }
        if (raw.startsWith("GLASSES_STOP_")) {
            val code = raw.removePrefix("GLASSES_STOP_").toLongOrNull() ?: -1L
            return cameraStopFeedback(code, retrying = false)
        }
        if (raw.startsWith("TIMEOUT_")) {
            return CameraFeedback("FAIL_TIMEOUT", "카메라 연결 시간이 초과됐습니다. 다시 시도해 주세요.", "연결 시간 초과", isError = true, isTerminal = true)
        }
        return when (raw) {
            "NOT_CONNECTED" -> CameraFeedback("FAIL_NOT_CONNECTED", "안경이 연결돼 있지 않아 카메라를 켤 수 없습니다.", "안경 미연결", isError = true, isTerminal = true)
            "IN_CASE" -> CameraFeedback("FAIL_IN_CASE", "안경이 케이스 안에 있어 카메라를 켤 수 없습니다.", "케이스 보관 중", isError = true, isTerminal = true)
            "WIFI_OFF" -> CameraFeedback("FAIL_WIFI_OFF", "휴대폰 와이파이가 꺼져 있어 카메라를 켤 수 없습니다.", "휴대폰 Wi-Fi 꺼짐", isError = true, isTerminal = true)
            "WIFI_DIRECT_DENIED" -> CameraFeedback("FAIL_WIFI_DIRECT", "Wi-Fi Direct 권한이 없어 카메라를 켤 수 없습니다.", "Wi-Fi Direct 권한 필요", isError = true, isTerminal = true)
            "LOCAL_NETWORK_DENIED" -> CameraFeedback("FAIL_LOCAL_NET", "근처 기기 또는 로컬 네트워크 권한이 없어 카메라를 켤 수 없습니다.", "로컬 네트워크 권한 필요", isError = true, isTerminal = true)
            "VPN" -> CameraFeedback("FAIL_VPN", "VPN이 켜져 있어 카메라를 연결할 수 없습니다. VPN을 꺼 주세요.", "VPN 사용 중 (끄기 필요)", isError = true, isTerminal = true)
            "WIFI_BUSY" -> CameraFeedback("FAIL_WIFI_BUSY", "다른 Wi-Fi 작업이 진행 중이라 카메라를 켤 수 없습니다.", "다른 Wi-Fi 작업 중", isError = true, isTerminal = true)
            "NO_KEY", "NO_NETWORK", "JOIN_FAILED" -> CameraFeedback("FAIL_WIFI_JOIN", "안경과 Wi-Fi로 연결하지 못해 카메라를 켤 수 없습니다.", "Wi-Fi 연결 실패", isError = true, isTerminal = true)
            "SESSION_FAILED" -> CameraFeedback("FAIL_SESSION", "안경에서 카메라 세션을 열지 못했습니다. 잠시 후 다시 시도해 주세요.", "세션 시작 실패", isError = true, isTerminal = true)
            "NO_VIDEO", "NO_FRAMES", "CANCELLED" -> CameraFeedback("FAIL_NO_VIDEO", "카메라에서 영상이 들어오지 않아 종료했습니다.", "영상 수신 없음", isError = true, isTerminal = true)
            "GAVE_UP" -> CameraFeedback("FAIL_GAVE_UP", "여러 번 다시 연결했지만 실패해 카메라를 껐습니다.", "재연결 실패로 종료됨", isError = true, isTerminal = true)
            else -> CameraFeedback("FAIL_$raw", "카메라를 실행하지 못했습니다. 잠시 후 다시 시도해 주세요.", "카메라 오류", isError = true, isTerminal = true)
        }
    }

    private fun cameraRetryFeedback(raw: String, attempt: Int, maxRetries: Int): CameraFeedback {
        if (raw.startsWith("GLASSES_STOP_")) {
            val code = raw.removePrefix("GLASSES_STOP_").toLongOrNull() ?: -1L
            val base = cameraStopFeedback(code, retrying = true)
            return base.copy(notice = "${base.notice ?: "시야 재연결 중"} ($attempt/$maxRetries)")
        }
        return CameraFeedback("RETRY_GENERIC", "카메라 연결이 불안정해 다시 연결하는 중입니다.", "시야 재연결 중 ($attempt/$maxRetries)…", isError = true)
    }

    private fun announceCameraCue(
        fb: CameraFeedback,
        speak: Boolean = true,
        delayBeforeSpeakMs: Long = 0L,
        cooldownMs: Long = 1_500L,
        updateNotice: Boolean = false,
        toneFreqs: IntArray? = null,
    ) {
        val now = System.currentTimeMillis()
        if (updateNotice || fb.notice != null) {
            _liveCameraNotice.value = fb.notice
        }
        if (!fb.isTerminal && fb.key == "OFF_USER" && now - lastTerminalCameraCueAtMs < 5_000L) {
            say("Camera cue suppressed (recent terminal cue): ${fb.key}")
            return
        }
        if (lastCameraCueKey.get() == fb.key && now - lastCameraCueAtMs < cooldownMs) {
            return
        }
        lastCameraCueKey.set(fb.key)
        lastCameraCueAtMs = now
        if (fb.isTerminal) {
            lastTerminalCameraCueAtMs = now
        }
        say("Camera cue [${fb.key}]: ${fb.spoken}")
        val wantSpeak = speak && fb.isError && fb.spoken.isNotBlank()
        if (!wantSpeak && toneFreqs == null) return
        val session = activeLiveSession
        if (wantSpeak && session != null) {
            val muteMs = (2_400L + fb.spoken.length * 85L).coerceIn(2_500L, 5_500L)
            val until = now + muteMs
            if (until > session.muteInputUntilMs) session.muteInputUntilMs = until
        }
        val queuedAt = now
        scope.launch(Dispatchers.IO) {
            val waitMs = if (liveAi.active && activeLivePlayout != null) maxOf(delayBeforeSpeakMs, 45L) else delayBeforeSpeakMs
            if (waitMs > 0L) delay(waitMs)
            cameraCueMutex.lock()
            try {
                if (System.currentTimeMillis() - queuedAt > 4_000L) return@launch
                val playout = activeLivePlayout
                if (playout != null && liveAi.active) {
                    val outRate = 24_000
                    val preRoll = ShortArray(outRate * (if (wantSpeak) 220 else 40) / 1000)
                    val chime = toneFreqs?.let { generateChime24k(it) } ?: ShortArray(0)
                    val gap = if (chime.isNotEmpty() && wantSpeak) ShortArray(outRate * 180 / 1000) else ShortArray(0)
                    val ttsOut = if (wantSpeak) {
                        val c = store.config.value
                        val pcm = when (c.tts) {
                            TtsPath.EDGE -> synthesizeEdgeOrLocalFallback(fb.spoken, speed = c.edgeTtsSpeed, pitch = c.edgeTtsPitch)
                            TtsPath.LOCAL -> runCatching { LocalTtsManager.synthesize(context, c.localTtsModel, c.localTtsVoice, fb.spoken, speedMultiplier = c.localTtsSpeed, numStepsOverride = c.localTtsNumSteps, pitchMultiplier = c.localTtsPitch) }.getOrNull()
                            else -> null
                        }
                        if (pcm != null && pcm.samples.isNotEmpty()) {
                            recordReferenceTtsRms(pcm.samples, pcm.rate, "cue")
                            val normCue = normalizeSpeechCuePcm(pcm.samples, pcm.rate, "cue-cam")
                            if (pcm.rate == outRate) normCue else resampleMonoPcm(normCue, pcm.rate, outRate)
                        } else null
                    } else null
                    if (ttsOut != null || (chime.isNotEmpty() && !wantSpeak)) {
                        val bodyLen = ttsOut?.size ?: 0
                        val combined = ShortArray(preRoll.size + chime.size + gap.size + bodyLen)
                        if (chime.isNotEmpty()) System.arraycopy(chime, 0, combined, preRoll.size, chime.size)
                        if (ttsOut != null) System.arraycopy(ttsOut, 0, combined, preRoll.size + chime.size + gap.size, ttsOut.size)
                        val cueId = "cue-cam-${UUID.randomUUID()}"
                        playout.pushAudio(cueId, combined, outRate, "", "")
                        playout.finishAudio(cueId)
                        return@launch
                    }
                    if (toneFreqs != null) playToneCue(playout, toneFreqs, isError = fb.isError)
                    if (wantSpeak) speakQuotaFallbackTts(fb.spoken)
                    return@launch
                }
                if (toneFreqs != null) playPcmViaAudioTrack(generateChime24k(toneFreqs), 24_000, isSpeechRef = false)
                if (wantSpeak) speakCueMessage(fb.spoken)
            } finally {
                cameraCueMutex.unlock()
            }
        }
    }

    private fun turnOnLiveCamera(reason: String, explicit: Boolean = true, silent: Boolean = false) {
        if (!liveAi.active) return
        if (_translateMode.value) {
            if (explicit) {
                announceCameraCue(CameraFeedback("GUARD_TRANSLATE", "실시간 통역 중에는 카메라를 켤 수 없습니다.", null, isError = true), cooldownMs = 3_000L)
            }
            return
        }
        val cfgNow = store.config.value
        if (!cfgNow.vision) {
            announceCameraCue(CameraFeedback("GUARD_VISION_OFF", "설정에서 비전이 꺼져 있어 카메라를 켤 수 없습니다.", "비전 꺼짐 (설정 확인)", isError = true), cooldownMs = 3_000L, updateNotice = true)
            return
        }
        val liveProv = if (cfgNow.keySwitchMode == KeySwitchMode.MANUAL_FREE) cfgNow.freeLiveProvider ?: cfgNow.liveProvider else cfgNow.liveProvider
        if (liveProv?.name == "GROK") {
            announceCameraCue(CameraFeedback("GUARD_UNSUPPORTED", "현재 모델에서는 실시간 카메라를 지원하지 않습니다.", "실시간 시야 미지원", isError = true), cooldownMs = 3_000L, updateNotice = true)
            return
        }
        val session = activeLiveSession ?: run {
            say("Live AI camera on skipped ($reason): no active LiveModelSession")
            return
        }
        if (liveCameraOn && liveCameraJob?.isActive == true) {
            say("Live AI camera on ($reason): Live AI vision already active/starting")
            if (explicit) {
                val fb = if (_liveCameraActive.value) {
                    CameraFeedback("ALREADY_ON", "카메라가 이미 켜져 있습니다.", null)
                } else {
                    CameraFeedback("ALREADY_STARTING", "카메라를 켜는 중입니다. 잠시만 기다려 주세요.", "Wi-Fi 시야 연결 중…")
                }
                announceCameraCue(fb, cooldownMs = 3_000L, toneFreqs = intArrayOf(660))
            }
            return
        }
        if (liveCameraOn && liveCameraJob?.isActive != true) {
            resetLiveCameraState()
        }
        val wasOn = liveCameraOn
        val myCamEpoch = liveCameraEpoch.incrementAndGet()
        lastTerminalCameraCueAtMs = 0L
        lastThermalWasThrottled = false
        liveCameraOn = true
        _liveCameraStarting.value = !wasOn
        if (!wasOn && !silent) {
            announceCameraCue(CameraFeedback("STARTING", "카메라를 켜는 중입니다.", "Wi-Fi 시야 연결 중…"), cooldownMs = 1_500L, updateNotice = true)
        }
        liveCameraJob?.cancel()
        liveCameraJob = scope.launch {
            var attempt = 0
            val maxAutoRetries = 2
            try {
                while (
                    liveCameraOn && liveAi.active && !_translateMode.value &&
                    activeLiveSession === session && liveCameraEpoch.get() == myCamEpoch
                ) {
                    _liveCameraActive.value = false
                    _liveCameraStarting.value = true
                    _liveCameraThrottled.value = false
                    latestCameraThermal = null
                    _liveCameraThermal.value = null

                    var ready = false
                    var failReason: String? = null
                    cameraOpGate.lock()
                    try {
                        if (attempt == 0 && session.sendFrameNow()) {
                            ready = true
                            say("Live AI camera ON ($reason): streaming active Wi-Fi frames")
                        } else {
                            if (camera.isBusy) {
                                val waitIdleUntil = System.currentTimeMillis() + 6_000L
                                while (
                                    camera.isBusy && liveCameraOn && liveAi.active &&
                                    activeLiveSession === session && liveCameraEpoch.get() == myCamEpoch &&
                                    System.currentTimeMillis() < waitIdleUntil
                                ) {
                                    delay(200L)
                                }
                            }
                            if (silent) {
                                withTimeoutOrNull(25_000L) {
                                    var quietSince = 0L
                                    while (liveCameraOn && liveAi.active) {
                                        val readyNow = connection.state.value.link == LinkState.READY && link?.m0 != null
                                        val speakingNow = activeLivePlayout?.isSpeaking == true
                                        if (readyNow && !speakingNow) {
                                            val nowMs = System.currentTimeMillis()
                                            if (quietSince == 0L) quietSince = nowMs
                                            if (nowMs - quietSince >= 1_500L) break
                                        } else {
                                            quietSince = 0L
                                        }
                                        delay(200L)
                                    }
                                }
                            }
                            if (!liveCameraOn || !liveAi.active || _translateMode.value ||
                                activeLiveSession !== session || liveCameraEpoch.get() != myCamEpoch
                            ) break
                            say("Live AI camera ON ($reason${if (attempt > 0) " retry $attempt/$maxAutoRetries" else ""}): yielding HFP mic -> starting headless Wi-Fi stream")
                            liveAi.pauseHfpForCamera(reason)
                            try {
                                camera.on()
                                failReason = awaitCameraReadyOrFail(32_000L) {
                                    !liveCameraOn || !liveAi.active || _translateMode.value ||
                                        activeLiveSession !== session || liveCameraEpoch.get() != myCamEpoch ||
                                        session.sendFrameNow()
                                }
                                ready = failReason == null && liveCameraOn && liveAi.active &&
                                    !_translateMode.value && activeLiveSession === session &&
                                    liveCameraEpoch.get() == myCamEpoch
                            } finally {
                                liveAi.resumeHfpAfterCamera(if (ready) "camera ready" else "camera ${failReason ?: "cancelled"}")
                            }
                        }
                    } finally {
                        cameraOpGate.unlock()
                    }

                    if (!liveCameraOn || !liveAi.active || _translateMode.value ||
                        activeLiveSession !== session || liveCameraEpoch.get() != myCamEpoch
                    ) break

                    if (!ready) {
                        val rawErr = failReason ?: "NO_FRAMES"
                        lastCameraFailAtMs = System.currentTimeMillis()
                        if (!silent) session.clearLatestFrame()
                        camera.off()
                        say("Live AI camera ON ($reason) failed: $rawErr (attempt=$attempt silent=$silent)")
                        if (silent && attempt < maxAutoRetries) {
                            attempt++
                            withTimeoutOrNull(10_000L) {
                                while (liveCameraOn && liveAi.active &&
                                    (connection.state.value.link != LinkState.READY || link?.m0 == null)
                                ) {
                                    delay(250L)
                                }
                            }
                            delay(1_500L)
                            continue
                        }
                        if (!silent) {
                            val failFb = cameraFailFeedback(rawErr)
                            announceCameraCue(failFb, delayBeforeSpeakMs = 0L, cooldownMs = 1_500L, updateNotice = true, toneFreqs = intArrayOf(440, 311))
                            session.sendContextNote("[System] Could not start the live video stream over Wi-Fi Direct ($rawErr). Do NOT call take_photo or record_video; tell the user live video could not start.")
                        } else {
                            liveCameraOn = false
                            _liveCameraStarting.value = false
                        }
                        break
                    }

                    lastCameraFailAtMs = 0L
                    lastTerminalCameraCueAtMs = 0L
                    lastThermalWasThrottled = false
                    val connectedAtMs = System.currentTimeMillis()
                    _liveCameraActive.value = true
                    _liveCameraStarting.value = false
                    _liveCameraThrottled.value = false
                    if (attempt > 0) {
                        if (!silent) {
                            announceCameraCue(CameraFeedback("RECOVERED", "카메라가 다시 연결됐습니다.", null), delayBeforeSpeakMs = 0L, cooldownMs = 1_500L, updateNotice = true, toneFreqs = intArrayOf(587, 880))
                            session.sendContextNote("[System] Live video stream recovered. Frames are arriving again from the glasses.")
                        }
                    } else {
                        if (!silent) {
                            announceCameraCue(CameraFeedback("ON", "카메라가 켜졌습니다.", null), delayBeforeSpeakMs = 0L, cooldownMs = 1_500L, updateNotice = true, toneFreqs = intArrayOf(587, 880))
                        }
                        if (explicit) {
                            session.sendContextNote("[System] Camera is now ON. Live video frames are arriving from the glasses.")
                        }
                    }
                    say("Live AI camera ON ($reason): headless Wi-Fi vision streaming (continuous until OFF or thermal SEVERE)")

                    val dropSignal = CompletableDeferred<Pair<String, Boolean>>()
                    val thermalWatch = launch {
                        camera.thermal.collect { health ->
                            if (!liveCameraOn || !liveAi.active || activeLiveSession !== session || liveCameraEpoch.get() != myCamEpoch) return@collect
                            if (health != latestCameraThermal) {
                                latestCameraThermal = health
                                _liveCameraThermal.value = health
                                val throttle = health == "MODERATE" || health == "WARNING" || health == "ELEVATED"
                                _liveCameraThrottled.value = throttle
                                if (throttle) {
                                    say("Live AI camera thermal $health -> throttling vision cadence to 0.5 fps")
                                    if (!lastThermalWasThrottled) {
                                        lastThermalWasThrottled = true
                                        val nowMs = System.currentTimeMillis()
                                        if (nowMs - lastThermalCueAtMs >= 30_000L) {
                                            lastThermalCueAtMs = nowMs
                                            announceCameraCue(
                                                CameraFeedback("THERMAL_THROTTLE", "안경이 따뜻해져 화면 전송 속도를 절반으로 낮춥니다.", "0.5fps 발열 감속 중"),
                                                cooldownMs = 30_000L,
                                                updateNotice = true,
                                            )
                                        }
                                    }
                                } else if ((health == "NORMAL" || health == "LIGHT") && lastThermalWasThrottled) {
                                    lastThermalWasThrottled = false
                                    val nowMs = System.currentTimeMillis()
                                    if (nowMs - lastThermalCueAtMs >= 30_000L) {
                                        lastThermalCueAtMs = nowMs
                                        announceCameraCue(
                                            CameraFeedback("THERMAL_RECOVER", "안경 온도가 안정돼 정상 속도로 돌아갑니다.", null),
                                            cooldownMs = 30_000L,
                                            updateNotice = true,
                                        )
                                    }
                                }
                            }
                            if (health == "SEVERE" || health == "CRITICAL" || health == "SHUTDOWN") {
                                say("Live AI camera thermal protection triggered ($health)")
                                dropSignal.complete("thermal protection: $health" to false)
                            }
                        }
                    }
                    val stopWatch = launch {
                        camera.stopped.collect { code ->
                            if (!liveCameraOn || !liveAi.active || activeLiveSession !== session || liveCameraEpoch.get() != myCamEpoch) return@collect
                            say("Live AI camera stream stopped by glasses (code=$code)")
                            val retryable = code in setOf(7L, 10L, 11L, 22L)
                            dropSignal.complete("GLASSES_STOP_$code" to retryable)
                        }
                    }
                    val failWatch = launch {
                        val err = camera.failure.filterNotNull().first()
                        if (!liveCameraOn || !liveAi.active || activeLiveSession !== session || liveCameraEpoch.get() != myCamEpoch) return@launch
                        say("Live AI camera stream failed while active: $err")
                        val retryable = err in setOf("GAVE_UP", "NO_VIDEO", "SESSION_FAILED")
                        dropSignal.complete(err to retryable)
                    }
                    val (dropReason, retryable) = try {
                        dropSignal.await()
                    } finally {
                        thermalWatch.cancel()
                        stopWatch.cancel()
                        failWatch.cancel()
                    }

                    if (!liveCameraOn || !liveAi.active || _translateMode.value ||
                        activeLiveSession !== session || liveCameraEpoch.get() != myCamEpoch
                    ) break

                    session.clearLatestFrame()
                    _liveCameraActive.value = false
                    _liveCameraThrottled.value = false
                    latestCameraThermal = null
                    _liveCameraThermal.value = null
                    camera.off()

                    if (System.currentTimeMillis() - connectedAtMs >= 30_000L) {
                        attempt = 0
                    }

                    if (retryable && attempt < maxAutoRetries) {
                        attempt += 1
                        _liveCameraStarting.value = true
                        val retryFb = cameraRetryFeedback(dropReason, attempt, maxAutoRetries)
                        announceCameraCue(retryFb, speak = (attempt == 1), cooldownMs = 1_500L, updateNotice = true)
                        say("Live AI camera auto-recovering after $dropReason (attempt $attempt/$maxAutoRetries)")
                        val waitIdleUntil = System.currentTimeMillis() + 6_000L
                        while (
                            camera.isBusy && liveCameraOn && liveAi.active &&
                            activeLiveSession === session && liveCameraEpoch.get() == myCamEpoch &&
                            System.currentTimeMillis() < waitIdleUntil
                        ) {
                            delay(200L)
                        }
                        delay(2_500L)
                        continue
                    }

                    lastCameraFailAtMs = System.currentTimeMillis()
                    val endFb = cameraFailFeedback(dropReason)
                    if (endFb.isError) {
                        activeLivePlayout?.let { playToneCue(it, intArrayOf(440, 311), isError = true) }
                    } else {
                        playCameraToggleTone(on = false)
                    }
                    announceCameraCue(endFb, delayBeforeSpeakMs = 220L, cooldownMs = 1_500L, updateNotice = true)
                    say("Live AI camera stopped ($dropReason); no more auto-retries")
                    session.sendContextNote("[System] Camera stream stopped ($dropReason). No video frames are arriving now; do not describe visual scenes until the user turns the camera back on.")
                    break
                }
            } finally {
                if (liveCameraEpoch.get() == myCamEpoch) {
                    liveCameraOn = false
                    liveCameraJob = null
                    _liveCameraActive.value = false
                    _liveCameraStarting.value = false
                    _liveCameraThrottled.value = false
                    latestCameraThermal = null
                    _liveCameraThermal.value = null
                }
            }
        }
    }

    private fun jpegLongSide(bytes: ByteArray): Int {
        val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        return maxOf(opts.outWidth, opts.outHeight)
    }

    private fun isCameraThermalHigh(): Boolean =
        latestCameraThermal in setOf("MODERATE", "WARNING", "ELEVATED", "SEVERE", "CRITICAL")

    private sealed class HighResOutcome {
        data class Ready(val quality: String, val jpeg: ByteArray, val reused: Boolean) : HighResOutcome()
        data object NeedsConfirmation : HighResOutcome()
        data object ThermalBlocked : HighResOutcome()
        data object CameraOff : HighResOutcome()
        data object ContinuousCapReached : HighResOutcome()
        data class TimedOut(val quality: String) : HighResOutcome()
    }

    private inner class LiveHighResController {
        private val opMutex = kotlinx.coroutines.sync.Mutex()
        @Volatile private var active = false
        @Volatile private var appliedQuality = "VERY_LOW"
        @Volatile private var holdUntilMs = 0L
        @Volatile private var burstStartedAtMs = 0L
        @Volatile private var cooldownUntilMs = 0L
        @Volatile private var decayJob: Job? = null
        @Volatile private var restoreJob: Job? = null

        suspend fun boostAndWait(confirmed: Boolean): HighResOutcome {
            if (!liveAi.active || _translateMode.value || !liveCameraOn) return HighResOutcome.CameraOff
            if (isCameraThermalHigh()) {
                camera.setLowLightBoost(false)
                restoreAsync("thermal")
                return HighResOutcome.ThermalBlocked
            }
            if (!confirmed) return HighResOutcome.NeedsConfirmation
            opMutex.lock()
            try {
                restoreJob?.cancel()
                restoreJob = null
                val t0 = System.currentTimeMillis()
                if (!liveAi.active || _translateMode.value || !liveCameraOn) return HighResOutcome.CameraOff
                if (isCameraThermalHigh()) {
                    camera.setLowLightBoost(false)
                    dropLocked("thermal", sendRestore = true)
                    return HighResOutcome.ThermalBlocked
                }
                if (!active && t0 < cooldownUntilMs) return HighResOutcome.ContinuousCapReached

                if (active && appliedQuality != "VERY_LOW") {
                    val capAt = burstStartedAtMs + MAX_CONTINUOUS_MS
                    if (t0 >= capAt) {
                        dropLocked("continuous-cap", sendRestore = true)
                        cooldownUntilMs = System.currentTimeMillis() + COOLDOWN_MS
                        return HighResOutcome.ContinuousCapReached
                    }
                    holdUntilMs = minOf(t0 + HOLD_MS, capAt)
                    scheduleDecayLocked()
                    val cur = runCatching { liveFrame() }.getOrNull()
                    if (cur != null && jpegLongSide(cur) >= minLongFor(appliedQuality)) {
                        activeLiveSession?.requestImmediateFrameSend()
                        val (side, qual) = encodeTarget(cur)
                        return HighResOutcome.Ready(appliedQuality, toModelJpeg(cur, maxSide = side, quality = qual) ?: cur, reused = true)
                    }
                }

                val baseline = runCatching { liveFrame() }.getOrNull()
                val baselineLong = baseline?.let { jpegLongSide(it) } ?: 0

                val targetQ = runCatching { camera.setHighResBoost(true) }.getOrDefault("VERY_LOW")
                if (targetQ == "VERY_LOW") return HighResOutcome.TimedOut(targetQ)
                appliedQuality = targetQ
                active = true
                burstStartedAtMs = if (burstStartedAtMs > 0L) burstStartedAtMs else t0
                holdUntilMs = minOf(t0 + HOLD_MS, burstStartedAtMs + MAX_CONTINUOUS_MS)
                scheduleDecayLocked()

                val minLong = minLongFor(targetQ)
                val deadline = System.currentTimeMillis() + WAIT_FRAME_MS
                while (System.currentTimeMillis() < deadline) {
                    if (!liveAi.active || _translateMode.value || !liveCameraOn) {
                        resetLocalOnly()
                        return HighResOutcome.CameraOff
                    }
                    if (isCameraThermalHigh()) {
                        camera.setLowLightBoost(false)
                        dropLocked("thermal", sendRestore = true)
                        return HighResOutcome.ThermalBlocked
                    }
                    val cand = runCatching { liveFrame() }.getOrNull()
                    if (cand != null) {
                        val longSide = jpegLongSide(cand)
                        if (longSide >= minLong) {
                            val isFresh = baseline == null || baselineLong < minLong || !cand.contentEquals(baseline)
                            if (isFresh) {
                                activeLiveSession?.requestImmediateFrameSend()
                                val (side, qual) = encodeTarget(cand)
                                say("Live AI high-res frame ready: ${longSide}px ($targetQ)")
                                return HighResOutcome.Ready(targetQ, toModelJpeg(cand, maxSide = side, quality = qual) ?: cand, reused = false)
                            }
                        }
                    }
                    delay(POLL_MS)
                }
                return HighResOutcome.TimedOut(targetQ)
            } finally {
                opMutex.unlock()
            }
        }

        fun restoreAsync(reason: String) {
            if (!active && appliedQuality == "VERY_LOW") return
            if (restoreJob?.isActive == true) return
            restoreJob = scope.launch {
                opMutex.lock()
                try {
                    dropLocked(reason, sendRestore = true)
                } finally {
                    opMutex.unlock()
                }
            }
        }

        fun resetLocalOnly() {
            decayJob?.cancel()
            decayJob = null
            restoreJob?.cancel()
            restoreJob = null
            active = false
            appliedQuality = "VERY_LOW"
            burstStartedAtMs = 0L
            holdUntilMs = 0L
            camera.resetQualityBoost()
        }

        private fun scheduleDecayLocked() {
            decayJob?.cancel()
            decayJob = scope.launch {
                while (true) {
                    val wait = holdUntilMs - System.currentTimeMillis()
                    if (wait <= 0L) break
                    delay(minOf(wait, 1_000L))
                }
                opMutex.lock()
                try {
                    if (active && System.currentTimeMillis() >= holdUntilMs) {
                        dropLocked("idle-timeout", sendRestore = true)
                    }
                } finally {
                    opMutex.unlock()
                }
            }
        }

        private suspend fun dropLocked(reason: String, sendRestore: Boolean) {
            decayJob?.cancel()
            decayJob = null
            if (!active && appliedQuality == "VERY_LOW") return
            active = false
            burstStartedAtMs = 0L
            holdUntilMs = 0L
            appliedQuality = "VERY_LOW"
            if (sendRestore && liveAi.active && liveCameraOn) {
                runCatching { camera.setHighResBoost(false) }
                say("Live AI high-res restored to 360p ($reason)")
            }
        }

        private fun minLongFor(q: String): Int = when (q) {
            "HIGH" -> 1100
            "MEDIUM" -> 800
            else -> 600
        }

        private fun encodeTarget(raw: ByteArray): Pair<Int, Int> {
            val longSide = jpegLongSide(raw)
            return when {
                longSide >= 1100 -> 1280 to 85
                longSide >= 800 -> 896 to 80
                else -> 640 to 75
            }
        }

        private val HOLD_MS = 30_000L
        private val MAX_CONTINUOUS_MS = 45_000L
        private val COOLDOWN_MS = 5_000L
        private val WAIT_FRAME_MS = 3_500L
        private val POLL_MS = 120L
    }

    private val liveHighResCtrl by lazy { LiveHighResController() }

    /** Stops the live stream silently, takes a full-size still over the normal link, then silently resumes the stream once BT is ready. */
    private suspend fun captureStillPausingLive(): ByteArray? {
        val resumeAfter = liveCameraOn || liveCameraJob?.isActive == true
        liveHighResCtrl.resetLocalOnly()
        turnOffLiveCamera("ocr-still", silent = true)
        camera.off()
        try {
            withTimeoutOrNull(8_000L) { while (camera.isBusy) delay(150L) }
            delay(800L)
            withTimeoutOrNull(10_000L) {
                while (connection.state.value.link != LinkState.READY || link?.m0 == null) delay(150L)
            }
            delay(300L)
            return takeStill()
        } finally {
            if (resumeAfter && liveAi.active && !_translateMode.value) {
                scope.launch {
                    delay(3_000L)
                    withTimeoutOrNull(30_000L) {
                        var quietSince = 0L
                        while (liveAi.active && !_translateMode.value && !liveCameraOn) {
                            val readyNow = connection.state.value.link == LinkState.READY && link?.m0 != null
                            val speakingNow = activeLivePlayout?.isSpeaking == true
                            if (readyNow && !speakingNow) {
                                val nowMs = System.currentTimeMillis()
                                if (quietSince == 0L) quietSince = nowMs
                                if (nowMs - quietSince >= 1_800L) break
                            } else {
                                quietSince = 0L
                            }
                            delay(200L)
                        }
                    }
                    if (liveAi.active && !_translateMode.value && !liveCameraOn) {
                        turnOnLiveCamera("ocr-still-resume", explicit = false, silent = true)
                    }
                }
            }
        }
    }

    private fun resetLiveCameraState() {
        liveHighResCtrl.resetLocalOnly()
        liveCameraEpoch.incrementAndGet()
        liveCameraOn = false
        liveCameraJob?.cancel()
        liveCameraJob = null
        _liveCameraActive.value = false
        _liveCameraStarting.value = false
        _liveCameraThrottled.value = false
        latestCameraThermal = null
        _liveCameraThermal.value = null
        _liveCameraNotice.value = null
        lastThermalWasThrottled = false
    }

    private fun turnOffLiveCamera(reason: String, silent: Boolean = false) {
        if (!liveCameraOn && liveCameraJob?.isActive != true) return
        liveCameraEpoch.incrementAndGet()
        liveCameraOn = false
        _liveCameraActive.value = false
        _liveCameraStarting.value = false
        _liveCameraThrottled.value = false
        latestCameraThermal = null
        _liveCameraThermal.value = null
        lastThermalWasThrottled = false
        liveCameraJob?.cancel()
        liveCameraJob = null
        if (!silent) {
            announceCameraCue(CameraFeedback("OFF_USER", "카메라가 꺼졌습니다.", null), delayBeforeSpeakMs = 0L, cooldownMs = 1_500L, updateNotice = true, toneFreqs = intArrayOf(660, 440))
        }
        val keepWarm = !silent && liveAi.active && !_translateMode.value &&
            !reason.contains("thermal", ignoreCase = true) &&
            !reason.contains("severe", ignoreCase = true)
        camera.off(keepWarm = keepWarm)
        if (!silent) {
            activeLiveSession?.let {
                it.clearLatestFrame()
                it.sendContextNote("[System] Camera is now OFF. No video frames are being sent; do not describe any visual scene.")
            }
        }
        say("Live AI camera OFF ($reason, silent=$silent) -> camera.off(keepWarm=$keepWarm) requested")
    }

    private suspend fun captureEv73Photo(waitMs: Long = 5_000L, maxSide: Int = 1600, quality: Int = 88): ByteArray? {
        val inFlight = pending
        if (inFlight != null && !inFlight.image.isCompleted) {
            say("Live AI ocr-ev73: reusing in-flight req=${inFlight.interaction}")
            val reused = withTimeoutOrNull(waitMs) { inFlight.image.await() }
            if (reused != null) {
                val enc = toModelJpeg(reused, maxSide = maxSide, quality = quality) ?: reused
                say("Live AI ocr-ev73: reused ok (${reused.size / 1000}KB -> ${jpegLongSide(enc)}px ${enc.size / 1000}KB)")
                return enc
            }
        }
        val l = link
        val m0 = l?.m0 ?: run {
            say("Live AI ocr-ev73: no active link/m0")
            return null
        }
        val airId = liveAi.activeAirId
        val interaction = airId.ifBlank { UUID.randomUUID().toString() }
        val killswitch = l.onFrameKillswitch[interaction]?.toString()
            ?: l.onFrameKillswitch[liveAi.interaction]?.toString()
            ?: "absent"
        val waiting = PendingImage(interaction)
        pending = waiting
        try {
            val req = ThriftWriter()
                .bool(1, false).bool(2, true).bool(3, false).str(4, interaction).done()
            val failed = runCatching {
                l.mux.send(m0, netEvent(EV_REMOTE_IMAGE_CAPTURE_REQUEST, req), messageType = MT_NET_EVENT)
            }.exceptionOrNull()
            if (failed != null) {
                say("Live AI ocr-ev73: send failed: ${failed.message}")
                return null
            }
            say("Live AI ocr-ev73: req=$interaction airId=${airId.ifEmpty { "empty" }} ks=$killswitch")
            val image = withTimeoutOrNull(waitMs) { waiting.image.await() }
            if (image != null) {
                val enc = toModelJpeg(image, maxSide = maxSide, quality = quality) ?: image
                say("Live AI ocr-ev73: captured (${image.size / 1000}KB -> ${jpegLongSide(enc)}px ${enc.size / 1000}KB)")
                return enc
            }
            say(
                "Live AI ocr-ev73: missed in ${waitMs}ms " +
                    "(svc53=${waiting.count("svc53")}, airship=${waiting.count("airship")}, " +
                    "ev74=${waiting.count("ev74")}, ev65=${waiting.count("ev65")})"
            )
            return null
        } finally {
            if (pending === waiting) pending = null
        }
    }

    private suspend fun captureLivePhoto(): ByteArray? {
        if (liveCameraOn && liveCameraJob?.isActive != true) {
            resetLiveCameraState()
        }
        val backupLive = if (liveCameraOn) {
            runCatching { liveFrame() }.getOrNull()?.let { frame ->
                toModelJpeg(frame, maxSide = 1600, quality = 88) ?: frame
            }
        } else null
        if (liveCameraOn) {
            if (backupLive != null) {
                say("Live AI photo: grabbed live Wi-Fi frame (${backupLive.size / 1000} KB)")
                return backupLive
            }
            val waitUntil = System.currentTimeMillis() + 15_000L
            while (liveCameraOn && liveAi.active && System.currentTimeMillis() < waitUntil) {
                runCatching { liveFrame() }.getOrNull()?.let { frame ->
                    say("Live AI photo: waited for live Wi-Fi frame (${frame.size / 1000} KB)")
                    return toModelJpeg(frame, maxSide = 1600, quality = 88) ?: frame
                }
                delay(250L)
            }
        }
        val ev73WaitMs = 6_000L
        val inFlight = pending
        if (inFlight != null && !inFlight.image.isCompleted) {
            say("Live AI photo: reusing in-flight ev73 req=${inFlight.interaction}")
            val reused = withTimeoutOrNull(ev73WaitMs) { inFlight.image.await() }
            if (reused != null) return toModelJpeg(reused, maxSide = 1600, quality = 88) ?: reused
        }
        val l = link
        val m0 = l?.m0
        if (l != null && m0 != null) {
            val airId = liveAi.activeAirId
            val interaction = airId.ifBlank { UUID.randomUUID().toString() }
            val killswitch = l.onFrameKillswitch[interaction]?.toString()
                ?: l.onFrameKillswitch[liveAi.interaction]?.toString()
                ?: "absent"
            val waiting = PendingImage(interaction)
            pending = waiting
            try {
                val req = ThriftWriter()
                    .bool(1, false).bool(2, true).bool(3, false).str(4, interaction).done()
                val failed = runCatching {
                    l.mux.send(m0, netEvent(EV_REMOTE_IMAGE_CAPTURE_REQUEST, req), messageType = MT_NET_EVENT)
                }.exceptionOrNull()
                if (failed != null) {
                    say("Live AI photo: ev73 send failed: ${failed.message}")
                } else {
                    say("Live AI photo: ev73 req=$interaction airId=${airId.ifEmpty { "empty" }} ks=$killswitch")
                    val image = withTimeoutOrNull(ev73WaitMs) { waiting.image.await() }
                    if (image != null) {
                        return toModelJpeg(image, maxSide = 1600, quality = 88) ?: image
                    }
                    say(
                        "Live AI photo: ev73 missed in ${ev73WaitMs}ms " +
                            "(svc53=${waiting.count("svc53")}, airship=${waiting.count("airship")}, " +
                            "ev74=${waiting.count("ev74")}, ev65=${waiting.count("ev65")})"
                    )
                }
            } finally {
                if (pending === waiting) pending = null
            }
        }
        cameraOpGate.lock()
        try {
            if (!liveAi.active) return null
            runCatching { liveFrame() }.getOrNull()?.let { frame ->
                say("Live AI photo: grabbed live Wi-Fi frame (${frame.size / 1000} KB)")
                return toModelJpeg(frame, maxSide = 1600, quality = 88) ?: frame
            }
            if (liveCameraOn) {
                say("Live AI photo: skipping one-shot fallback (live camera stream is already active/recovering)")
                return null
            }
            if (camera.isBusy) {
                say("Live AI photo: skipping one-shot fallback (camera stream busy)")
                return null
            }
            val sinceFailMs = System.currentTimeMillis() - lastCameraFailAtMs
            if (lastCameraFailAtMs > 0L && sinceFailMs < 6_000L) {
                say("Live AI photo: skipping one-shot fallback (cooldown ${(6_000L - sinceFailMs) / 1000}s)")
                return null
            }
            val startedHere = true
            say("Live AI photo: falling back to one-shot headless stream (oneshot=true)")
            var captured: ByteArray? = null
            liveAi.pauseHfpForCamera("one-shot")
            try {
                camera.on()
                val err = awaitCameraReadyOrFail(18_000L) {
                    if (!liveAi.active) return@awaitCameraReadyOrFail true
                    val frame = runCatching { liveFrame() }.getOrNull()
                    if (frame != null) {
                        captured = frame
                        true
                    } else {
                        false
                    }
                }
                captured?.let { frame ->
                    say("Live AI photo: captured one-shot Wi-Fi frame (${frame.size / 1000} KB)")
                    return toModelJpeg(frame, maxSide = 1280, quality = 85) ?: frame
                }
                if (err != null) lastCameraFailAtMs = System.currentTimeMillis()
                say("Live AI photo: one-shot capture failed (${err ?: "CANCELLED"})")
                announceCameraCue(
                    CameraFeedback("ONE_SHOT_FAIL", "지금 화면을 가져오지 못했습니다. 잠시 후 다시 시도해 주세요.", null, isError = true),
                    cooldownMs = 5_000L,
                )
                return null
            } finally {
                if (startedHere && !liveCameraOn) {
                    camera.off()
                    say("Live AI photo: one-shot camera.off() requested")
                }
                if (startedHere) liveAi.resumeHfpAfterCamera("one-shot done")
            }
        } finally {
            cameraOpGate.unlock()
        }
    }

    private fun handleLiveUserSpeech(text: String): Boolean {
        val cleaned = withoutWakeWord(text).trim()
        if (cleaned.isEmpty()) return false
        if (NavigationEngine.currentState().active && NavigationEngine.isStopNavigationCommand(cleaned)) {
            val (msg, _) = NavigationEngine.stopGuidance("live voice")
            say("Nav voice stop (live): $msg")
            scope.launch(Dispatchers.IO) { speakNavCue(msg) }
            return true
        }
        if (isSwitchToMetaCommand(cleaned)) {
            say("Live AI voice switch to Meta AI: \"$cleaned\"")
            scope.launch {
                stopLiveAi("voice switch to Meta AI", returnToConversation = false)
                onSwitchToMetaVoice?.invoke()
            }
            return true
        }
        val cleanedNoTail = cleaned.trimEnd('.', '!', '?', ',', '~', '。', '？', '！', ' ')
        val lastClause = cleanedNoTail
            .substringAfterLast('.').substringAfterLast('?').substringAfterLast('!')
            .substringAfterLast('。').substringAfterLast('？').substringAfterLast('！')
            .trim()
        val isTranslateExit = _translateMode.value && (
            Regex(
                """(?:(?:실시간\s*)?(?:통\s*역|번\s*역)\s*(?:모드)?\s*(?:을|를|도)?[,\s]*(?:그만(?:\s*(?:해(?:\s*(?:줘|주세요|요))?|하자|할게|둬))?|종료(?:\s*(?:해(?:\s*(?:줘|주세요|요))?|합니다|할게|하자|요))?|끝내(?:\s*(?:줘|주세요|요))?|끝|중지(?:\s*(?:해(?:\s*(?:줘|주세요|요))?))?|멈춰(?:\s*(?:줘|주세요|요))?|꺼(?:\s*(?:줘|주세요|요))?|끄기|끄자|오프|stop|off)|(?:stop|exit|end|quit)\s+(?:translat\w*|interpret\w*)|通訳(?:を)?(?:終了|やめて|止めて|オフ)|停止翻译|结束翻译|退出翻译)[.!?,~。？！\s]*$""",
                RegexOption.IGNORE_CASE,
            ).containsMatchIn(cleaned) ||
                Regex(
                    """^(?:종료(?:\s*(?:해(?:\s*(?:줘|주세요|요))?|합니다|할게|하자|요))?|그만(?:\s*(?:해(?:\s*(?:줘|주세요|요))?|하자|할게|둬))?|끝내(?:\s*(?:줘|주세요|요))?|중지(?:\s*(?:해(?:\s*(?:줘|주세요|요))?))?|멈춰(?:\s*(?:줘|주세요|요))?|대화\s*모드(?:로)?)$""",
                    RegexOption.IGNORE_CASE,
                ).let { it.matches(cleanedNoTail) || it.matches(lastClause) }
            )
        if ((isLiveExitCommand(cleaned) && (!_translateMode.value || TRANSLATE_EXPLICIT_EXIT.containsMatchIn(cleaned))) || isTranslateExit) {
            say("Live AI voice exit matched: \"$cleaned\"")
            scope.launch { stopLiveAi("stopped by voice: $cleaned") }
            return true
        }
        // Do not lock lastCommandTurn on a bare mode noun ("통역", "라이브 모드") while streaming deltas before "종료"/"꺼줘".
        if ((liveAi.active || _translateMode.value) && Regex("""^(?:실시간\s*)?(?:통\s*역|번\s*역|라이브)(?:\s*모드)?[.!?,~。？！\s]*$""", RegexOption.IGNORE_CASE).matches(cleaned)) {
            return false
        }
        val parsedLang = parseTranslateTarget(text)
        val targetLang = when {
            parsedLang != null -> parsedLang
            isTranslateStartCommand(cleaned) -> normalizeTranslateLangTag(store.config.value.translateSourceLang)
            else -> null
        }
        if (targetLang != null) {
            if (liveModeSwitching || (liveAi.active && liveAi.manual && _translateMode.value && activeTranslateLang == targetLang)) {
                return true
            }
            say("Voice switch to translate ($targetLang): \"$cleaned\"")
            scope.launch { startManualTranslate(targetLang, "voice switch: $cleaned") }
            return true
        }
        if (isLiveStartCommand(cleaned)) {
            if (liveModeSwitching || (liveAi.active && liveAi.manual && !_translateMode.value)) {
                return true
            }
            val switchLabel = if (_translateMode.value) "Translate voice switch to Live AI" else "Conversation voice switch to Live AI"
            say("$switchLabel: \"$cleaned\"")
            scope.launch { startManualLiveAi("voice switch: $cleaned") }
            return true
        }
        if (liveAi.active && !_translateMode.value) {
            if (cameraOffPhrase.containsMatchIn(cleaned)) {
                if (!liveCameraOn && liveCameraJob?.isActive != true) {
                    announceCameraCue(CameraFeedback("ALREADY_OFF", "카메라가 이미 꺼져 있습니다.", null), cooldownMs = 3_000L, toneFreqs = intArrayOf(440))
                } else {
                    turnOffLiveCamera("voice: $cleaned")
                }
                return true
            }
            if (cameraOnPhrase.containsMatchIn(cleaned)) {
                turnOnLiveCamera("voice: $cleaned")
                return true
            }
            if (!liveCameraOn && visualQueryPhrase.containsMatchIn(cleaned)) {
                turnOnLiveCamera("visual query: $cleaned", explicit = false)
            }
        }
        return false
    }

    private fun wantAudio(): Boolean {
        val c = store.config.value
        return c.audioInput && c.provider.audio && !store.cannotHear(c)
    }

    // The glasses' last language, kept so the speech model can be fetched at launch, before they connect.
    private val speechPrefs = context.getSharedPreferences("speech", Context.MODE_PRIVATE)
    private val livePrefs = context.getSharedPreferences("live_ai", Context.MODE_PRIVATE)
    private var lastSpeech = ""
    private var lastKoPrepared = false

    // When the current microphone stream ended.
    @Volatile
    private var micEnded: CompletableDeferred<Unit>? = null

    // The ears for one turn's microphone, and the interaction they listen for.
    @Volatile
    private var ears: GlassesEars? = null

    // --- Stage 2: preemption, wake/noise/duplicate filters, local stop, echo cooldown, OCI prefix routing ---
    private val turnLock = Any()
    private val turnSeq = AtomicLong(0L)
    @Volatile private var activeTurnJob: Job? = null
    @Volatile private var activeHoldOnJob: Job? = null
    @Volatile private var activeTurnId: String? = null
    @Volatile private var activeTurnLink: Link? = null
    @Volatile private var survivingStillTurnToken = 0L
    @Volatile private var isToolInFlight = false
    @Volatile private var toolInFlightAtMs = 0L
    private var lastAcceptedText = ""
    private var lastAcceptedAtMs = 0L

    /** Single cleanup entry point (Rule 3): cancel previous model/OCI call, ev61 keepalive, and TTS stream together. */
    private fun cancelActiveTurn(l: Link?, reason: String, resetPhase: Boolean = true) {
        val prevJob: Job?
        val prevHold: Job?
        val prevId: String?
        val prevLink: Link?
        synchronized(turnLock) {
            prevJob = activeTurnJob
            prevHold = activeHoldOnJob
            prevId = activeTurnId
            prevLink = activeTurnLink
            activeTurnJob = null
            activeHoldOnJob = null
            activeTurnId = null
            activeTurnLink = null
            isToolInFlight = false
            toolInFlightAtMs = 0L
            survivingStillTurnToken = 0L
            turnSeq.incrementAndGet()
        }
        if (prevId != null && prevLink != null && !prevLink.partnerSessions.containsKey(prevId)) {
            prevLink.closed.add(prevId)
            prevLink.preempted.add(prevId)
        }
        if (prevId != null) {
            prevLink?.isTtsStreaming = false
            prevLink?.ttsFinishedAtMs = 0L
        }
        prevHold?.cancel()
        prevJob?.cancel(CancellationException(reason))
        if (prevJob != null || prevHold != null) say("Preempted previous turn ($prevId): $reason")
        if (resetPhase && l != null && link === l && !liveAi.active && !liveModeSwitching && store.config.value.enabled) {
            setPhase(l, AssistantPhase.LISTENING)
        }
    }

    /** Keep at most one active turn; launch LAZY so activeTurnJob/activeTurnId are registered before execution starts. */
    private fun runTurn(l: Link, interaction: String, block: suspend (Long) -> Unit) {
        cancelActiveTurn(l, "new turn $interaction", resetPhase = false)
        val token: Long
        val job: Job
        synchronized(turnLock) {
            token = turnSeq.incrementAndGet()
            activeTurnId = interaction
            activeTurnLink = l
            job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    block(token)
                } finally {
                    if (turnSeq.get() == token) {
                        synchronized(turnLock) {
                            if (turnSeq.get() == token) {
                                activeHoldOnJob?.cancel()
                                activeHoldOnJob = null
                                activeTurnJob = null
                                activeTurnId = null
                                activeTurnLink = null
                                isToolInFlight = false
                                toolInFlightAtMs = 0L
                            }
                        }
                        if (link === l && !liveAi.active && !liveModeSwitching && store.config.value.enabled) {
                            setPhase(l, AssistantPhase.LISTENING)
                        }
                    }
                }
            }
            activeTurnJob = job
        }
        job.start()
    }

    private fun registerHoldOn(token: Long, job: Job) {
        val cancelNow = synchronized(turnLock) {
            if (turnSeq.get() == token) {
                activeHoldOnJob?.cancel()
                activeHoldOnJob = job
                false
            } else {
                true
            }
        }
        if (cancelNow) job.cancel()
    }

    private fun cancelHoldOn(token: Long) {
        synchronized(turnLock) {
            if (turnSeq.get() == token) {
                activeHoldOnJob?.cancel()
                activeHoldOnJob = null
            }
        }
    }

    private data class PendingToolFallback(
        val originalQuery: String,
        val failedTool: String,
        val fallbackTool: String,
        val expiresAtMs: Long,
    )

    @Volatile private var pendingToolFallback: PendingToolFallback? = null

    /** Rule 2: intercept local stop words during listening, speaking, thinking, pending confirmation, or follow-up window. */
    private fun shouldInterceptStop(l: Link, interaction: String, text: String): Boolean {
        val cleaned = withoutWakeWord(text).trim()
        if (!STOP_WORDS_ONLY.matches(cleaned)) return false
        val now = System.currentTimeMillis()
        return l.isTtsStreaming ||
            l.listening != null ||
            activeTurnJob?.isActive == true ||
            _phase.value == AssistantPhase.LISTENING ||
            _phase.value == AssistantPhase.SPEAKING ||
            _phase.value == AssistantPhase.THINKING ||
            interaction in l.answered ||
            pendingToolFallback?.takeIf { now < it.expiresAtMs } != null ||
            (l.ttsFinishedAtMs > 0L && now - l.ttsFinishedAtMs < FOLLOW_UP_STOP_WINDOW_MS) ||
            awaitingReply?.takeIf { now < it.until } != null
    }

    private fun handleLocalStop(l: Link, interaction: String, rawWords: String, knownSessionId: String = "") {
        val sid = knownSessionId.ifEmpty { l.sessionOf[interaction].orEmpty().ifEmpty { l.partnerSession(interaction)?.id.orEmpty() } }
        val isPartner = interaction in l.partnerTurns || l.partnerSession(interaction) != null || (sid.isNotEmpty() && l.partnerSessions.containsKey(sid))
        if (!l.closed.add(interaction)) return
        awaitingReply = null
        pendingToolFallback = null
        l.claimed.add(interaction)
        l.partnerSession(interaction)?.let(l::end)
        if (sid.isNotEmpty()) l.partnerSessions[sid]?.let(l::end)
        if (l.listening == interaction || (sid.isNotEmpty() && l.listening == sid)) l.listening = null
        ears?.stop()
        ears = null
        l.earsOf.remove(interaction)?.stop()
        if (sid.isNotEmpty() && sid != interaction) l.earsOf.remove(sid)?.stop()
        cancelActiveTurn(l, "local stop: $rawWords")
        if (diary.turn(interaction) == null) {
            record(TurnRecord(interaction, System.currentTimeMillis(), rawWords, answer = "", problem = STOPPED_LOCALLY))
        }
        say("Stopped locally by \"$rawWords\"")
        scope.launch {
            l.m0?.let { m0 ->
                runCatching { sendNetEvent(l, m0, voiceComplete(interaction, "", listen = false, card = null)) }
                if (isPartner && sid.isNotEmpty()) {
                    if (sid != interaction) {
                        runCatching { sendNetEvent(l, m0, voiceComplete(sid, "", listen = false, card = null)) }
                    }
                    val drop = ThriftWriter().str(1, "TurnEnded").i32(2, 0).i32(3, 1)
                    if (display()) drop.str(4, sid)
                    runCatching { l.mux.send(m0, netEvent(EV_KEEP_AIR_SESSION_ALIVE, drop.done()), messageType = MT_NET_EVENT) }
                    say("3p: closed session $sid on local stop")
                }
            }
        }
    }

    private fun normalizeTranslateLangTag(raw: String?): String {
        val s = raw?.trim()?.lowercase().orEmpty()
        return when {
            s.isEmpty() || s == "auto" || s == "자동" -> "auto"
            s.startsWith("ja") || "일본" in s || "japanese" in s -> "ja-JP"
            s.startsWith("en") || "영어" in s || "english" in s -> "en-US"
            s.startsWith("zh") || "중국" in s || "chinese" in s -> "zh-CN"
            s.startsWith("ko") || "한국" in s || "korean" in s -> "ko-KR"
            s.startsWith("es") || "스페인" in s || "spanish" in s -> "es-ES"
            s.startsWith("fr") || "프랑스" in s || "french" in s -> "fr-FR"
            s.startsWith("de") || "독일" in s || "german" in s -> "de-DE"
            s.startsWith("vi") || "베트남" in s || "vietnamese" in s -> "vi-VN"
            s.startsWith("th") || "태국" in s || "thai" in s -> "th-TH"
            else -> raw?.trim().orEmpty().ifBlank { "auto" }
        }
    }

    private fun translateLangKo(tag: String): String = when (normalizeTranslateLangTag(tag)) {
        "auto" -> "자동 감지"
        "ja-JP" -> "일본어"
        "en-US" -> "영어"
        "zh-CN" -> "중국어"
        "ko-KR" -> "한국어"
        "es-ES" -> "스페인어"
        "fr-FR" -> "프랑스어"
        "de-DE" -> "독일어"
        "vi-VN" -> "베트남어"
        "th-TH" -> "태국어"
        else -> tag
    }

    private fun translateLangEn(tag: String): String = when (normalizeTranslateLangTag(tag)) {
        "auto" -> "auto-detected foreign language"
        "ja-JP" -> "Japanese"
        "en-US" -> "English"
        "zh-CN" -> "Chinese"
        "ko-KR" -> "Korean"
        "es-ES" -> "Spanish"
        "fr-FR" -> "French"
        "de-DE" -> "German"
        "vi-VN" -> "Vietnamese"
        "th-TH" -> "Thai"
        else -> tag
    }

    private fun parseTranslateTarget(text: String): String? {
        val cleaned = withoutWakeWord(text).trim()
        if (cleaned.isEmpty() || isVisualOneShotTranslateRequest(cleaned) || !TRANSLATE_START_TRIGGER.matches(cleaned)) return null
        val s = cleaned.lowercase()
        return when {
            "일본어" in s || "japanese" in s -> "ja-JP"
            "중국어" in s || "chinese" in s -> "zh-CN"
            "영어" in s || "english" in s -> "en-US"
            "스페인어" in s || "spanish" in s -> "es-ES"
            "프랑스어" in s || "french" in s -> "fr-FR"
            "독일어" in s || "german" in s -> "de-DE"
            "베트남어" in s || "vietnamese" in s -> "vi-VN"
            "태국어" in s || "thai" in s -> "th-TH"
            "자동" in s || "auto" in s -> "auto"
            else -> null
        }
    }

    /** Stage 3: Korean & English voice triggers to enter Live AI or Translate Mode. */
    private val EXTRA_LIVE_START = Regex(
        ".*(라이브\\s*(모드|에이아이|ai)\\s*(?:를|을|로)?\\s*(?:좀|한번|한\\s*번|바로|다시|지금)?\\s*(?:켜|키|시작|실행|열어|온|전환|바꿔)|live\\s*(mode|ai)\\s*(on|start)).*",
        RegexOption.IGNORE_CASE
    )
    private val EXTRA_TRANSLATE_START = Regex(
        ".*((실시간\\s*)?통역\\s*(모드)?\\s*(?:를|을|로)?\\s*(?:좀|한번|한\\s*번|바로|다시|지금)?\\s*(켜|키|시작|실행|열어|온|해)|(실시간\\s*)?번역\\s*모드\\s*(?:를|을|로)?\\s*(?:좀|한번|한\\s*번|바로|다시|지금)?\\s*(켜|키|시작|실행|열어|온|해)|실시간\\s*번역\\s*(?:를|을|로)?\\s*(?:좀|한번|한\\s*번|바로|다시|지금)?\\s*(켜|키|시작|실행|열어|온|해)|(translate|interpreter)\\s*mode\\s*(on|start)).*",
        RegexOption.IGNORE_CASE
    )
    private val EXTRA_LIVE_EXIT = Regex(
        ".*((라이브|통역|번역)\\s*(모드|에이아이|ai)?\\s*(?:를|을|로)?\\s*(?:좀|한번|한\\s*번|바로|다시|지금)?\\s*(꺼|끄|종료|중지|그만|오프)).*",
        RegexOption.IGNORE_CASE
    )

    private fun isLiveExitCommand(cleaned: String): Boolean =
        LIVE_EXIT_TRIGGER.matches(cleaned) || EXTRA_LIVE_EXIT.matches(cleaned)

    private fun isLiveStartCommand(cleaned: String): Boolean =
        LIVE_AI_START_TRIGGER.matches(cleaned) || EXTRA_LIVE_START.matches(cleaned)

    private val VISUAL_ONE_SHOT_TRANSLATE_EXCLUDE = Regex(
        """(?:사진|찍어|찍어서|캡처|촬영|보는\s*거|보고\s*있는|눈앞|화면|간판|메뉴|글자|문서|영수증|이거\s*번역|저거\s*번역|읽어\s*줘|ocr|photo|picture|snapshot|camera|scan|read\s+this)""",
        RegexOption.IGNORE_CASE,
    )

    private fun isVisualOneShotTranslateRequest(text: String): Boolean =
        VISUAL_ONE_SHOT_TRANSLATE_EXCLUDE.containsMatchIn(text)

    private fun isTranslateStartCommand(cleaned: String): Boolean =
        !isVisualOneShotTranslateRequest(cleaned) && (TRANSLATE_START_TRIGGER.matches(cleaned) || EXTRA_TRANSLATE_START.matches(cleaned))

    private fun shouldStartLiveAi(text: String): Boolean {
        val cleaned = withoutWakeWord(text).trim()
        if (cleaned.isEmpty()) return false
        if (isLiveExitCommand(cleaned)) return false
        return isLiveStartCommand(cleaned) || visionLiveStartPhrase.containsMatchIn(cleaned) || isTranslateStartCommand(cleaned) || parseTranslateTarget(text) != null
    }

    private val ev61PartnerTurns = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun handleLiveAiVoiceTrigger(l: Link, interaction: String, rawWords: String) {
        val cleanedWords = withoutWakeWord(rawWords).trim()
        val translateLang = if (!isVisualOneShotTranslateRequest(cleanedWords)) (parseTranslateTarget(rawWords) ?: if (isTranslateStartCommand(cleanedWords)) normalizeTranslateLangTag(store.config.value.translateSourceLang) else null) else null
        val sameTargetMode = (translateLang != null && _translateMode.value && activeTranslateLang == translateLang) ||
            (translateLang == null && !_translateMode.value)
        val nowMs = System.currentTimeMillis()
        if (liveModeSwitching) {
            say("Live AI: ignored duplicate voice trigger while switching: \"$rawWords\"")
            return
        }
        if (liveAi.active && liveAi.manual && sameTargetMode) {
            say("Live AI: ignored duplicate voice trigger (already active): \"$rawWords\"")
            return
        }
        if (sameTargetMode && lastLiveTriggerAtMs > 0L && nowMs - lastLiveTriggerAtMs in 0..LIVE_TRIGGER_DEBOUNCE_MS) {
            say("Live AI: debounced duplicate voice trigger (${nowMs - lastLiveTriggerAtMs}ms): \"$rawWords\"")
            return
        }
        lastLiveTriggerAtMs = nowMs
        liveModeSwitching = true
        val preTriggerTurn = synchronized(turnLock) { activeTurnId }
        val openEv61Turn = listOfNotNull(preTriggerTurn, interaction).firstOrNull { ev61PartnerTurns.remove(it) }
        val openEv61Sid = openEv61Turn?.let { l.sessionOf[it].orEmpty() }.orEmpty()
        val triggerSid = if (interaction in l.partnerTurns || l.partnerSession(interaction) != null) {
            l.sessionOf[interaction].orEmpty().ifEmpty { l.partnerSession(interaction)?.id.orEmpty() }
        } else {
            ""
        }
        awaitingReply = null
        l.claimed.add(interaction)
        l.closed.add(interaction)
        l.partnerSessions.values.toList().forEach(l::end)
        l.currentPartner = null
        ears?.stop()
        ears = null
        val wasActive = liveAi.active
        val myEpoch = translateEpoch.incrementAndGet()
        translateTargetLang = translateLang
        activeTranslateLang = translateLang
        _translateMode.value = translateLang != null
        resetLiveCameraState()
        activeLiveSession = null
        restoreLiveCallVolume()
        activeLivePlayout = null
        val label = if (translateLang != null) "실시간 통역 시작 (자동 → 한국어)" else "Live AI 시작"
        cancelActiveTurn(l, "Live AI voice trigger: $rawWords", resetPhase = false)
        if (diary.turn(interaction) == null) {
            record(TurnRecord(interaction, System.currentTimeMillis(), rawWords, answer = label))
        }
        if (translateLang != null) {
            say("Translate mode trigger (자동 → 한국어): \"$rawWords\"")
        } else {
            say("Korean/voice Live AI trigger matched: \"$rawWords\"")
        }
        if (wasActive) {
            liveAi.end("switching mode via voice trigger", returnToConversation = false)
        }
        scope.launch {
            try {
                l.m0?.let { m0 ->
                    if (openEv61Turn != null) {
                        val silentVarm = netEvent(
                            EV_VOICE_ACTION_RESPONSE,
                            varm(openEv61Turn, "", "", onGlasses = true, voiceId = glassesVoice(), card = false),
                        )
                        runCatching { sendNetEvent(l, m0, silentVarm) }
                        kotlinx.coroutines.delay(80)
                        if (openEv61Sid.isNotEmpty() && openEv61Sid != openEv61Turn) {
                            runCatching { sendNetEvent(l, m0, voiceComplete(openEv61Sid, "", listen = false, card = null)) }
                            val drop = ThriftWriter().str(1, "TurnEnded").i32(2, 0).i32(3, 1)
                            if (display()) drop.str(4, openEv61Sid)
                            runCatching { l.mux.send(m0, netEvent(EV_KEEP_AIR_SESSION_ALIVE, drop.done()), messageType = MT_NET_EVENT) }
                            say("3p: silently closed preempted ev61 turn $openEv61Turn (session $openEv61Sid) before Live AI")
                        } else {
                            runCatching { sendNetEvent(l, m0, voiceComplete(openEv61Turn, "", listen = false, card = null)) }
                            say("3p: silently closed preempted ev61 turn $openEv61Turn before Live AI")
                        }
                    } else {
                        runCatching { sendNetEvent(l, m0, voiceComplete(interaction, "", listen = false, card = null)) }
                        if (triggerSid.isNotEmpty()) {
                            if (triggerSid != interaction) {
                                runCatching { sendNetEvent(l, m0, voiceComplete(triggerSid, "", listen = false, card = null)) }
                            }
                            val drop = ThriftWriter().str(1, "TurnEnded").i32(2, 0).i32(3, 1)
                            if (display()) drop.str(4, triggerSid)
                            runCatching { l.mux.send(m0, netEvent(EV_KEEP_AIR_SESSION_ALIVE, drop.done()), messageType = MT_NET_EVENT) }
                            say("3p: closed session $triggerSid before Live AI")
                        }
                    }
                }
                kotlinx.coroutines.delay(60)
                if (translateEpoch.get() != myEpoch) return@launch
                val withVision = translateLang == null && visionLiveStartPhrase.containsMatchIn(cleanedWords)
                val why = if (translateLang != null) "translate: $rawWords" else if (withVision) "voice vision: $rawWords" else "voice: $rawWords"
                if (withVision) {
                    startManualLiveAi(why, withVision = true, fromTrigger = true)
                } else {
                    liveAi.startManual(spoken(l), why)
                }
            } finally {
                if (translateEpoch.get() == myEpoch) liveModeSwitching = false
            }
        }
    }

    /** Manually start Live AI from the app UI without waiting for glasses mode 2. */
    fun startManualLiveAi(reason: String = "manual", withVision: Boolean = false, fromTrigger: Boolean = false) {
        val nowMs = System.currentTimeMillis()
        if (!fromTrigger && !_translateMode.value) {
            if (liveModeSwitching) {
                say("Live AI: ignored duplicate startManualLiveAi ($reason) while switching")
                if (withVision && !liveCameraOn && liveAi.active) turnOnLiveCamera(reason)
                return
            }
            if (liveAi.active && liveAi.manual && reason.startsWith("voice")) {
                if (withVision && !liveCameraOn) turnOnLiveCamera(reason)
                return
            }
            if (reason.startsWith("voice") && lastLiveTriggerAtMs > 0L && nowMs - lastLiveTriggerAtMs in 0..LIVE_TRIGGER_DEBOUNCE_MS) {
                say("Live AI: debounced duplicate startManualLiveAi ($reason)")
                return
            }
        }
        lastLiveTriggerAtMs = nowMs
        val wasActive = liveAi.active
        val myEpoch = translateEpoch.incrementAndGet()
        translateTargetLang = null
        activeTranslateLang = null
        _translateMode.value = false
        liveCameraOn = false
        _liveCameraActive.value = false
        _liveCameraStarting.value = false
        _liveCameraThrottled.value = false
        latestCameraThermal = null
        _liveCameraThermal.value = null
        liveCameraJob?.cancel()
        liveCameraJob = null
        activeLiveSession = null
        restoreLiveCallVolume()
        activeLivePlayout = null
        val l = link
        ears?.stop()
        ears = null
        cancelActiveTurn(l, "manual Live AI ($reason)", resetPhase = false)
        l?.partnerSessions?.values?.forEach(l::end)
        l?.currentPartner = null
        liveModeSwitching = true
        if (wasActive) {
            liveAi.end("switching to Live AI", returnToConversation = false)
        }
        if (withVision) {
            // Vision-First startup: claim Wi-Fi camera stream BEFORE opening HFP call mic to avoid priority refusal.
            scope.launch {
                try {
                    if (wasActive) kotlinx.coroutines.delay(250)
                    if (translateEpoch.get() != myEpoch) return@launch
                    say("Live AI Vision-First ($reason): starting headless Wi-Fi camera before HFP mic")
                    val busyWaitUntil = System.currentTimeMillis() + 6_000L
                    while (camera.isBusy && translateEpoch.get() == myEpoch && System.currentTimeMillis() < busyWaitUntil) {
                        delay(150L)
                    }
                    if (translateEpoch.get() != myEpoch) return@launch
                    camera.on()
                    val camErr = awaitCameraReadyOrFail(16_000L) {
                        translateEpoch.get() != myEpoch || runCatching { liveFrame() }.getOrNull() != null
                    }
                    if (translateEpoch.get() != myEpoch) return@launch
                    if (camErr == null) {
                        say("Live AI Vision-First ($reason): camera frames ready -> opening Live AI voice session")
                    } else {
                        say("Live AI Vision-First ($reason): camera did not start ($camErr) -> continuing voice-only")
                        announceCameraCue(cameraFailFeedback(camErr), cooldownMs = 1_500L, updateNotice = true)
                        camera.off()
                    }
                    liveAi.startManual(l?.let(::spoken) ?: locale, reason)
                    if (camErr == null) {
                        val waitSessionUntil = System.currentTimeMillis() + 8_000L
                        while (translateEpoch.get() == myEpoch && activeLiveSession == null && System.currentTimeMillis() < waitSessionUntil) {
                            delay(150L)
                        }
                        if (translateEpoch.get() == myEpoch && activeLiveSession != null) {
                            turnOnLiveCamera("vision-first: $reason", explicit = true)
                        }
                    }
                } finally {
                    if (translateEpoch.get() == myEpoch) liveModeSwitching = false
                }
            }
        } else if (wasActive) {
            scope.launch {
                try {
                    kotlinx.coroutines.delay(150)
                    if (translateEpoch.get() != myEpoch) return@launch
                    liveAi.startManual(l?.let(::spoken) ?: locale, reason)
                } finally {
                    if (translateEpoch.get() == myEpoch) liveModeSwitching = false
                }
            }
        } else {
            try {
                liveAi.startManual(l?.let(::spoken) ?: locale, reason)
            } finally {
                if (translateEpoch.get() == myEpoch) liveModeSwitching = false
            }
        }
    }

    /** Start dedicated real-time translate mode (auto-detect source -> Korean only) without altering saved Live AI model. */
    fun startManualTranslate(targetLang: String = "", reason: String = "manual translate") {
        val fixedLang = normalizeTranslateLangTag(targetLang.ifBlank { store.config.value.translateSourceLang })
        if (liveAi.active && liveAi.manual && _translateMode.value && activeTranslateLang == fixedLang && reason.startsWith("voice")) return
        val wasActive = liveAi.active
        val myEpoch = translateEpoch.incrementAndGet()
        translateTargetLang = fixedLang
        activeTranslateLang = fixedLang
        _translateMode.value = true
        resetLiveCameraState()
        activeLiveSession = null
        restoreLiveCallVolume()
        activeLivePlayout = null
        val l = link
        ears?.stop()
        ears = null
        cancelActiveTurn(l, "manual translate ($reason)", resetPhase = false)
        l?.partnerSessions?.values?.forEach(l::end)
        l?.currentPartner = null
        if (wasActive) {
            liveModeSwitching = true
            liveAi.end("switching to translate mode", returnToConversation = false)
            scope.launch {
                try {
                    kotlinx.coroutines.delay(150)
                    if (translateEpoch.get() != myEpoch) return@launch
                    liveAi.startManual(l?.let(::spoken) ?: locale, reason)
                } finally {
                    if (translateEpoch.get() == myEpoch) liveModeSwitching = false
                }
            }
        } else {
            liveModeSwitching = false
            liveAi.startManual(l?.let(::spoken) ?: locale, reason)
        }
    }

    /** Stop an active Live AI or Translate Mode session from the app UI. */
    fun stopLiveAi(reason: String = "stopped by user", returnToConversation: Boolean = true) {
        val wasSwitching = liveModeSwitching
        val wasTranslate = _translateMode.value
        liveModeSwitching = false
        lastLiveTriggerAtMs = 0L
        translateEpoch.incrementAndGet()
        translateTargetLang = null
        activeTranslateLang = null
        liveCameraOn = false
        liveCameraJob?.cancel()
        liveCameraJob = null
        _liveCameraActive.value = false
        _liveCameraStarting.value = false
        _liveCameraThrottled.value = false
        latestCameraThermal = null
        _liveCameraThermal.value = null
        camera.off()
        activeLiveSession = null
        restoreLiveCallVolume()
        activeLivePlayout = null
        if (!liveAi.active && !wasSwitching) {
            _translateMode.value = false
            liveAi.end(reason, returnToConversation = returnToConversation)
            return
        }
        liveAi.end(reason, returnToConversation = returnToConversation)
        _translateMode.value = false
        if (returnToConversation && wasSwitching) {
            val l = link
            if (l != null && store.config.value.enabled) {
                setPhase(l, AssistantPhase.LISTENING)
            } else {
                _phase.value = if (!store.config.value.enabled) AssistantPhase.OFF else AssistantPhase.WAITING
            }
            announceLiveModeOff(wasTranslate, reason)
        }
    }

    /** Toggle Live AI on/off from the Home card button. */
    fun toggleManualLiveAi() {
        if ((liveAi.active || liveModeSwitching) && !_translateMode.value) {
            stopLiveAi("toggled off in app")
        } else {
            startManualLiveAi("started from home")
        }
    }

    /** Toggle real-time translate mode on/off from the Home card button. */
    fun toggleTranslateMode(targetLang: String = "") {
        if ((liveAi.active || liveModeSwitching) && _translateMode.value) {
            stopLiveAi("translate toggled off in app")
        } else {
            startManualTranslate(targetLang, "started translate from home")
        }
    }

    /** Rules 5, 6, 7: echo cooldown, in-flight tool protection, Korean backchannel and short-utterance filter. */
    private fun shouldIgnoreEchoOrNoise(l: Link, text: String, isFreshWake: Boolean = false): Boolean {
        val cleaned = withoutWakeWord(text).trim()
        if (cleaned.isEmpty()) return true
        val now = System.currentTimeMillis()
        if (l.isTtsStreaming && !isFreshWake) {
            say("Dropped echo during TTS: \"$text\"")
            return true
        }
        val isLongNewSpeech = cleaned.filter(Char::isLetterOrDigit).length >= 8 &&
            cleaned.split(Regex("\\s+")).size >= 2
        if (!isFreshWake && !isLongNewSpeech && l.ttsFinishedAtMs > 0L && now - l.ttsFinishedAtMs in 0..ECHO_COOLDOWN_MS) {
            say("Dropped echo in cooldown: \"$text\"")
            return true
        }
        val isSubstantiveEarlyFollowUp = toolInFlightAtMs > 0L &&
            now - toolInFlightAtMs in 0..2_500L &&
            !KO_BACKCHANNEL_ONLY.matches(cleaned) &&
            !KoreanTurnPolicy.isMisheardWake(cleaned) &&
            cleaned.split(Regex("\\s+")).size >= 2 &&
            cleaned.filter(Char::isLetterOrDigit).length >= 5
        if (isToolInFlight && !isFreshWake && !shouldStartLiveAi(text) && !isLiveExitCommand(cleaned) && !isSubstantiveEarlyFollowUp) {
            say("Dropped noise during tool execution: \"$text\"")
            return true
        }
        val bare = cleaned.trimEnd('.', '!', '?', '~', ',', '…', '。', '！', '？').trim()
        if (bare in setOf("음", "어", "아", "흠", "에", "으", "음음", "어어", "음어", "어음")) {
            say("Dropped hesitation filler: \"$text\"")
            return true
        }
        if (awaitingReply?.takeIf { now < it.until } != null) return false
        if (l.lastAnswerAsked && l.ttsFinishedAtMs > 0L && now - l.ttsFinishedAtMs < FOLLOW_UP_STOP_WINDOW_MS) return false
        if (KO_BACKCHANNEL_ONLY.matches(cleaned)) {
            say("Dropped backchannel: \"$text\"")
            return true
        }
        val isOneCharQuestion = Regex("""^(?:왜|뭐|몇)[.!?,~\s]*$""").matches(cleaned)
        if (!isOneCharQuestion && cleaned.filter(Char::isLetterOrDigit).length < MIN_UTTERANCE_CHARS) {
            say("Dropped too-short utterance: \"$text\"")
            return true
        }
        return false
    }

    /** Rule 1: debounce identical utterances arriving within a short window. */
    private fun isDuplicateTurn(text: String, now: Long = System.currentTimeMillis()): Boolean {
        val norm = plain(withoutWakeWord(text))
        if (norm.isEmpty()) return false
        return synchronized(turnLock) {
            if (norm == lastAcceptedText && now - lastAcceptedAtMs in 0..DUPLICATE_TURN_WINDOW_MS) {
                true
            } else {
                lastAcceptedText = norm
                lastAcceptedAtMs = now
                false
            }
        }
    }

    /** Rule 9: keep only the portion of the answer actually played before interruption. */
    private fun truncateHeard(text: String, ratio: Double): String {
        if (text.isBlank() || ratio <= 0.05) return ""
        if (ratio >= 0.95) return text
        val cut = (text.length * ratio).toInt().coerceIn(1, text.length)
        val boundary = text.substring(0, cut).indexOfLast { it == ' ' || it == '.' || it == '!' || it == '?' || it == ',' }
        val end = if (boundary > cut / 2) boundary else cut
        return text.substring(0, end).trimEnd() + "…"
    }

    /** Rule 10: detect unfinished Korean filler/conjunction or trailing digit pauses. */
    private fun isIncompletePause(text: String): Boolean {
        val t = text.trim()
        return t.isNotEmpty() && (INCOMPLETE_PAUSE_END.containsMatchIn(t) || t.last().isDigit())
    }

    private fun isBareNounFragment(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || t.length > 9 || t.any { it == '?' || it == '!' || it == '.' }) return false
        if (t.split(Regex("\\s+")).size > 2) return false
        return !KO_PREDICATE_END.containsMatchIn(t)
    }

    /** Optional Korean OCI prefix routing: only active when phraseConfig is set; otherwise everything stays direct Gemini. */
    private fun routeOciPrefix(transcript: String): Pair<Boolean, String> {
        val trimmed = transcript.trim()
        if (store.config.value.phraseConfig == null) return false to trimmed
        return if (OCI_PREFIX_START.containsMatchIn(trimmed)) {
            true to trimmed.replace(OCI_PREFIX_START, "").trim().ifEmpty { trimmed }
        } else {
            false to trimmed
        }
    }

    /**
     * The glasses opened their microphone for [micInteraction]. They recognise a "Hey Meta" question themselves and
     * send it as ev57; a follow-up after an answer they leave to the server. Both are heard here, and an utterance
     * is answered only if no ev57 for it has come a moment after it ended.
     */
    private fun listen(l: Link, micInteraction: String) {
        if (l.partnerSessions[micInteraction]?.let(l::ended) == true) return
        l.listening?.let { l.partnerSessions[it] }?.takeIf { it.id != micInteraction }?.let(l::end)
        ears?.stop()
        val ended = CompletableDeferred<Unit>().also { micEnded = it }
        val heard = CompletableDeferred<Unit>().also { l.recognitionDone = it }
        l.listening = micInteraction
        if (micInteraction.isEmpty() || !store.config.value.enabled) return
        syncRemotePatchIfNeeded()
        val listenLocale = spoken(l)
        val curPatch = remotePatch.patch.value
        GlassesEars.defaultMaxNoMatchRestarts = curPatch.timing.maxNoMatchRestarts
        say("Listening to the microphone for $micInteraction (locale=${listenLocale.toLanguageTag()}, voice=${glassesVoice() ?: "-"}, patch=v${curPatch.version})")
        // The question as the phone hears it, every utterance before the answer: the recogniser can split it, and its
        // first piece can be the wake word heard as words of the wearer's language.
        val words = CopyOnWriteArrayList<String>().also { l.words[micInteraction] = it }
        val asked = { words.joinToString(" ").trim() }
        val stopFired = java.util.concurrent.atomic.AtomicBoolean(false)
        var partialStopJob: Job? = null
        var partialStopText = ""
        lateinit var turnEars: GlassesEars
        turnEars = GlassesEars(
            context, listenLocale,
            onUtterance = utterance@ { text, startMs, endMs ->
                val partner = l.partnerSessions[micInteraction]
                if (partner != null) {
                    partnerUtterance(l, partner, turnEars, text, startMs, endMs)
                    return@utterance
                }
                val trimmed = text.trim()
                if (isWakeWordOnly(trimmed)) return@utterance
                val interactionPreview = l.partnerInteraction(micInteraction)
                if (shouldInterceptStop(l, interactionPreview, trimmed)) {
                    partialStopJob?.cancel()
                    if (stopFired.compareAndSet(false, true)) {
                        handleLocalStop(l, interactionPreview, trimmed)
                    }
                    return@utterance
                }
                val isFreshWake = interactionPreview !in l.answered &&
                    (WAKE_WORD_START.containsMatchIn(trimmed) || customStart?.containsMatchIn(trimmed) == true)
                if (shouldIgnoreEchoOrNoise(l, trimmed, isFreshWake = isFreshWake)) return@utterance
                if (shouldStartLiveAi(trimmed)) {
                    handleLiveAiVoiceTrigger(l, interactionPreview, trimmed)
                    return@utterance
                }
                val cleaned = withoutWakeWord(trimmed)
                if ((l.foreign || micInteraction !in l.answered) && cleaned.isNotEmpty()) words += cleaned
                scope.launch {
                    val interaction = l.partnerInteraction(micInteraction)
                    if (interaction !in l.partnerTurns) delay(OWN_RECOGNITION_GRACE_MS)
                    if (interaction in l.closed || interaction in l.preempted) return@launch
                    when {
                        // The question itself, which the glasses recognised and sent as ev57.
                        interaction in l.claimed && interaction !in l.answered -> Unit
                        // After an answer: a follow-up, a sub-interaction of its own as the server opens one.
                        interaction in l.answered -> {
                            if (cleaned.isEmpty() || isDuplicateTurn(cleaned)) {
                                say("Dropped duplicate follow-up: \"$cleaned\"")
                                return@launch
                            }
                            val sub = UUID.randomUUID().toString()
                            val audio = if (wantAudio()) turnEars.wav(startMs, endMs) else null
                            say("Heard \"$cleaned\" myself: a follow-up, answered as $sub")
                            val start = netEvent(EV_START_OF_USER_SPEECH, ThriftWriter().str(1, sub).i64(2, startMs).done())
                            runCatching { l.mux.send(checkNotNull(l.m0), start, messageType = MT_NET_EVENT) }
                                .onFailure { return@launch say("The follow-up did not reach the glasses: ${it.message}") }
                            l.claimed.add(sub)
                            runTurn(l, sub) { token ->
                                answer(l, sub, if (audio != null) "" else cleaned, Visual.NONE, audio = audio, fallbackTranscript = cleaned, turnToken = token)
                            }
                        }
                        // Nothing came from the glasses: the whole question was left to the server. Their own
                        // transcript comes only after their stream ends, so wait for that, and never answer the wake word.
                        else -> {
                            if (interaction !in l.partnerTurns) {
                                // Glasses that leave every question to the server keep the microphone open (#170): no transcript of theirs is coming.
                                if (withTimeoutOrNull(MIC_END_WAIT_MS) { ended.await() } != null) delay(QUESTION_GRACE_MS)
                                else say("The glasses kept their microphone open: answering without waiting for it")
                            }
                            if (link !== l || interaction in l.closed || interaction in l.preempted) return@launch
                            val question = withoutWakeWord(asked().ifEmpty { trimmed })
                            if (question.isEmpty() || isWakeWordOnly(question)) return@launch
                            if (shouldInterceptStop(l, interaction, question)) {
                                handleLocalStop(l, interaction, question)
                                return@launch
                            }
                            if (isDuplicateTurn(question)) {
                                say("Dropped duplicate question: \"$question\"")
                                return@launch
                            }
                            if (!l.claimed.add(interaction)) return@launch
                            l.fresh.add(interaction)
                            val audio = if (wantAudio()) turnEars.wav() else null
                            l.words.remove(micInteraction)
                            say("Heard \"$question\" myself: the glasses left this question to the server")
                            runTurn(l, interaction) { token ->
                                answer(l, interaction, if (audio != null) "" else question, Visual.NONE, audio = audio, fallbackTranscript = question, turnToken = token)
                            }
                        }
                    }
                }
            },
            onProblem = ::say,
            onDone = {
                heard.complete(Unit)
                // With a speech language set, the question waits for these words instead of the glasses'.
                if (store.config.value.speechLanguage.isNotEmpty() && chosenLocale() == null) {
                    l.heard.getOrPut(micInteraction) { CompletableDeferred() }.complete(asked())
                }
            },
            onPartial = partial@ { text ->
                if (link !== l) return@partial
                val trimmed = text.trim()
                val cleaned = withoutWakeWord(trimmed).trim()
                if (cleaned.isEmpty() || isWakeWordOnly(trimmed)) {
                    partialStopJob?.cancel()
                    partialStopJob = null
                    partialStopText = ""
                    return@partial
                }
                val partner = l.partnerSessions[micInteraction]
                val targetId = partner?.interaction ?: l.partnerInteraction(micInteraction)
                if (targetId in l.closed) return@partial
                if (shouldInterceptStop(l, targetId, trimmed)) {
                    val sid = partner?.id.orEmpty()
                    if (STOP_WORDS_IMMEDIATE.matches(cleaned)) {
                        partialStopJob?.cancel()
                        partialStopJob = null
                        partialStopText = ""
                        if (stopFired.compareAndSet(false, true)) {
                            turnEars.stop()
                            ears?.stop()
                            say("Local stop immediate (partial): \"$trimmed\"")
                            scope.launch { handleLocalStop(l, targetId, trimmed, knownSessionId = sid) }
                        }
                    } else if (cleaned != partialStopText || partialStopJob?.isActive != true) {
                        partialStopJob?.cancel()
                        partialStopText = cleaned
                        partialStopJob = scope.launch {
                            delay(PARTIAL_STOP_DEBOUNCE_MS)
                            if (link === l && targetId !in l.closed && stopFired.compareAndSet(false, true)) {
                                handleLocalStop(l, targetId, trimmed, knownSessionId = sid)
                            }
                        }
                    }
                } else {
                    partialStopJob?.cancel()
                    partialStopJob = null
                    partialStopText = ""
                }
            },
            keepAudio = wantAudio(),
        ).also {
            if (l.earsOf.size >= 4) l.earsOf.keys.firstOrNull { k -> k != micInteraction }?.let(l.earsOf::remove)
            l.earsOf[micInteraction] = it
            ears = it
            it.start()
        }
        // With direct audio on, a question neither the glasses nor the phone's recogniser transcribed still has its audio.
        if (wantAudio()) scope.launch {
            ended.await()
            delay(QUESTION_GRACE_MS)
            val interaction = l.partnerInteraction(micInteraction)
            if (link !== l || interaction in l.closed || interaction in l.preempted || interaction in l.partnerTurns || interaction in l.claimed) return@launch
            val audio = turnEars.wav(minMs = UNCLAIMED_AUDIO_MS) ?: return@launch
            if (!l.claimed.add(interaction)) return@launch
            l.fresh.add(interaction)
            val question = asked()
            l.words.remove(micInteraction)
            say("Sending ${audio.size / 1000} KB of audio: the glasses left this question to the server")
            runTurn(l, interaction) { token ->
                answer(l, interaction, "", Visual.NONE, audio = audio, fallbackTranscript = question, turnToken = token)
            }
        }
    }

    /** Live AI, while the glasses run a session with this phone as its server. */
    val liveAiPhase: StateFlow<LiveAiPhase> = liveAi.phase

    private val _translateMode = kotlinx.coroutines.flow.MutableStateFlow(false)
    /** True while the active Live AI session runs in dedicated translate mode. */
    val translateMode: StateFlow<Boolean> = _translateMode
    private val translateEpoch = AtomicLong(0L)
    @Volatile private var translateTargetLang: String? = null

    private val remotePatch = RemotePatchStore(context)
    private val patchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lastPatchSyncMs = AtomicLong(0L)

    private fun remotePatchEndpoint(baseUrl: String): String {
        val raw = baseUrl.trim().removeSuffix("/")
        if (raw.isEmpty() || raw.contains("api.openai.com")) return ""
        val root = raw.removeSuffix("/v1").removeSuffix("/chat/completions")
        return "$root/api/client/patch"
    }

    private fun syncRemotePatchIfNeeded(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastPatchSyncMs.get() < 300_000L) return
        val cfg = store.config.value
        val url = remotePatchEndpoint(cfg.baseUrl)
        if (url.isEmpty()) return
        lastPatchSyncMs.set(now)
        patchScope.launch {
            val prev = remotePatch.patch.value.version
            val updated = remotePatch.sync(url, cfg.apiKey)
            GlassesEars.defaultMaxNoMatchRestarts = updated.timing.maxNoMatchRestarts
            if (updated.version > 0 && (updated.version != prev || prev == 0)) {
                say("RemotePatch synced: v${updated.version} (${updated.updatedAt.take(19)})")
            }
        }
    }

    private fun spoken(l: Link): Locale =
        chosenLocale() ?: store.config.value.speechLanguage.takeIf { it.isNotEmpty() }?.let(Locale::forLanguageTag) ?: l.locale

    /** The language of the confirmed glasses voice, else the glasses' from their 1026. */
    private val locale: Locale get() = link?.locale ?: chosenLocale() ?: phoneLocale

    /** The phone's own language (not Visor's), for speech before the glasses say theirs. */
    private val phoneLocale: Locale
        get() = Resources.getSystem().configuration.locales[0]?.takeIf { it.language.isNotEmpty() } ?: Locale.US

    private fun chosenLocale(): Locale? = glassesVoice()?.takeIf { it.startsWith("3p_") }?.removePrefix("3p_")?.substringBefore('.')
        ?.replace('_', '-')?.let(Locale::forLanguageTag)?.takeIf { it.language.isNotEmpty() }

    @Volatile
    private var link: Link? = null

    /** A 3p session: its wake check and its turn now; answered and closed are the link's sets. */
    private class PartnerSession(val id: String, val initialInteraction: String) {
        val wake = CompletableDeferred<Boolean>()
        @Volatile var microphoneEnded = false
        @Volatile var interaction = initialInteraction
        var lastSpeechEnd = -1L
        // The segments of a turn that is waiting for its last ones before it is answered.
        var joining: MutableList<String>? = null
    }

    private suspend fun awaitPartnerWake(l: Link, interaction: String): Boolean {
        val session = l.partnerSession(interaction) ?: return interaction !in l.partnerTurns
        if (link !== l || l.ended(session) || interaction in l.closed) return false
        val verified = withTimeoutOrNull(WAKE_VERIFICATION_WAIT_MS) { session.wake.await() }
        if (verified != true) {
            l.end(session)
            say("3p: wake was not verified for session ${session.id}; dropped")
            return false
        }
        return link === l && l.partnerCanAnswer(interaction)
    }

    private fun partnerUtterance(l: Link, session: PartnerSession, turnEars: GlassesEars, text: String, startMs: Long, endMs: Long) {
        if (link !== l) return
        val trimmed = text.trim()
        if (isWakeWordOnly(trimmed)) return
        val words = withoutWakeWord(trimmed)
        if (words.isEmpty()) return
        if (shouldInterceptStop(l, session.interaction, trimmed)) {
            handleLocalStop(l, session.interaction, words)
            return
        }
        val isJoiningSegment = synchronized(session) { session.joining != null }
        val isFreshWake = isJoiningSegment ||
            WAKE_WORD_START.containsMatchIn(trimmed) || customStart?.containsMatchIn(trimmed) == true
        if (shouldIgnoreEchoOrNoise(l, trimmed, isFreshWake = isFreshWake)) return
        if (shouldStartLiveAi(trimmed)) {
            handleLiveAiVoiceTrigger(l, session.interaction, words)
            return
        }
        // A turn still waiting for its last segments takes this one too.
        synchronized(session) {
            session.joining?.let { held ->
                held += words
                session.lastSpeechEnd = endMs
                return
            }
        }
        val interaction = l.claim(session, endMs) ?: return say("Dropped while answering: $text")
        l.sessionOf[interaction] = session.id
        l.partnerTurns.add(interaction)
        if (interaction == session.initialInteraction) l.fresh.add(interaction)
        val held = mutableListOf(words)
        synchronized(session) { session.joining = held }
        scope.launch {
            try {
                val joinStartedAt = System.currentTimeMillis()
                var lastSegmentAt = joinStartedAt
                val activeSpeechExtendMs = 4_500L
                val hardJoinCapMs = 8_000L
                delay(PARTNER_JOIN_MS)
                val lone = interaction == session.initialInteraction && words.trim().split(Regex("\\s+")).size == 1
                var lastCount = synchronized(session) { held.size }
                var silenceSinceChangeMs = PARTNER_JOIN_MS
                while (!session.microphoneEnded) {
                    val now = System.currentTimeMillis()
                    if (now - joinStartedAt >= hardJoinCapMs) break
                    val (curCount, joinedSoFar) = synchronized(session) { held.size to held.joinToString(" ").trim() }
                    if (curCount > lastCount) {
                        lastCount = curCount
                        lastSegmentAt = now
                        silenceSinceChangeMs = 0L
                    }
                    val hearingMore = turnEars.isActivelyHearingSpeech()
                    val clauseCapMs = if (hearingMore) activeSpeechExtendMs else TURN_STOP_TIMEOUT_MS
                    if (now - lastSegmentAt >= clauseCapMs) break
                    if (hearingMore) {
                        silenceSinceChangeMs = 0L
                        delay(JOIN_POLL_MS)
                        continue
                    }
                    val isElevInitial = interaction == session.initialInteraction && curCount == 1 && ELEVATOR_ONLY_RX.matches(joinedSoFar)
                    val tier = if (isElevInitial) {
                        TurnCompleteness.MISHEARD_WAKE
                    } else {
                        KoreanTurnPolicy.classify(joinedSoFar, isInitialSingleWord = lone && curCount == 1)
                    }
                    val neededSilenceMs = when (tier) {
                        TurnCompleteness.MISHEARD_WAKE -> 1_600L
                        TurnCompleteness.COMPLETE -> if (lastCount > 1) 220L else 180L
                        TurnCompleteness.AMBIGUOUS -> if (
                            interaction == session.initialInteraction &&
                                curCount == 1 &&
                                joinedSoFar.filter(Char::isLetterOrDigit).length <= 5
                        ) 1_200L else 450L
                        TurnCompleteness.INCOMPLETE -> 1_000L
                    }
                    if (silenceSinceChangeMs >= neededSilenceMs) break
                    delay(JOIN_POLL_MS)
                    silenceSinceChangeMs += JOIN_POLL_MS
                }
                val (question, speechEnd) = synchronized(session) {
                    session.joining = null
                    val firstWord = held.firstOrNull()?.trim().orEmpty()
                    val restJoined = if (held.size > 1) held.drop(1).joinToString(" ") else ""
                    val isFirstElevWake = interaction == session.initialInteraction &&
                        ELEVATOR_ONLY_RX.matches(firstWord) &&
                        !ELEVATOR_CONT_RX.containsMatchIn(restJoined)
                    val dropMisheardWake = held.size > 1 && (
                        MISHEARD_WAKE_WORD.matches(firstWord) ||
                            KoreanTurnPolicy.isMisheardWake(firstWord) ||
                            isFirstElevWake
                        )
                    val parts = if (dropMisheardWake) held.drop(1) else held
                    parts.joinToString(" ").trim() to session.lastSpeechEnd.coerceAtLeast(endMs)
                }
                if (link !== l || l.ended(session) || interaction in l.preempted) return@launch
                val isMisheardWakeOnly = KoreanTurnPolicy.isMisheardWake(question) ||
                    (interaction == session.initialInteraction && ELEVATOR_ONLY_RX.matches(question)) ||
                    (lone && MISHEARD_WAKE_WORD.matches(question))
                if (question.isEmpty() || isWakeWordOnly(question) || isMisheardWakeOnly) {
                    if (interaction == session.initialInteraction) {
                        synchronized(session) { if (session.interaction == interaction) l.claimed.remove(interaction) }
                    } else {
                        l.answered.add(interaction)
                        l.closed.add(interaction)
                    }
                    if (question.isNotEmpty()) say("Dropped lone misheard wake fragment: \"$question\"")
                    return@launch
                }
                if (shouldInterceptStop(l, interaction, question)) {
                    handleLocalStop(l, interaction, question)
                    return@launch
                }
                if (isDuplicateTurn(question)) {
                    if (interaction != session.initialInteraction) l.answered.add(interaction)
                    l.closed.add(interaction)
                    say("Dropped duplicate 3p question: \"$question\"")
                    return@launch
                }
                if (shouldStartLiveAi(question)) {
                    handleLiveAiVoiceTrigger(l, interaction, question)
                    return@launch
                }
                val audio = if (wantAudio()) turnEars.wav(startMs, speechEnd) else null
                if (!awaitPartnerWake(l, interaction)) return@launch
                if (interaction != session.initialInteraction) {
                    if (session.microphoneEnded) return@launch
                    val m0 = l.m0 ?: return@launch
                    l.mux.send(m0, netEvent(EV_START_REMOTE_INTERACTION, ThriftWriter().str(1, interaction).done()), messageType = MT_NET_EVENT)
                    l.mux.send(m0, netEvent(EV_START_OF_USER_SPEECH, ThriftWriter().str(1, interaction).i64(2, startMs).done()), messageType = MT_NET_EVENT)
                    l.speechStarted.add(interaction)
                }
                say("Heard \"$question\" myself in verified 3p session ${session.id}, turn $interaction")
                val cleaned3p = withoutWakeWord(question).trim()
                if (isSwitchToMetaCommand(cleaned3p)) {
                    say("3p voice switch to Meta AI: \"$question\"")
                    l.claimed.add(interaction)
                    l.closed.add(interaction)
                    l.m0?.let { m0 ->
                        runCatching { sendNetEvent(l, m0, voiceComplete(interaction, "", listen = false, card = null)) }
                    }
                    stopLiveAi("3p voice switch to Meta AI", returnToConversation = false)
                    onSwitchToMetaVoice?.invoke()
                } else if (isLiveExitCommand(cleaned3p)) {
                    say("3p voice exit matched: \"$question\"")
                    l.claimed.add(interaction)
                    l.closed.add(interaction)
                    l.m0?.let { m0 ->
                        runCatching { sendNetEvent(l, m0, voiceComplete(interaction, "", listen = false, card = null)) }
                    }
                    stopLiveAi("stopped by 3p voice: $question")
                } else if (shouldStartLiveAi(question)) {
                    handleLiveAiVoiceTrigger(l, interaction, question)
                } else {
                    runTurn(l, interaction) { token ->
                        answer(l, interaction, if (audio != null) "" else question, Visual.NONE, audio = audio, fallbackTranscript = question, turnToken = token)
                    }
                }
            } catch (cancel: CancellationException) {
                synchronized(session) { if (session.joining === held) session.joining = null }
                l.end(session)
                throw cancel
            } catch (error: Exception) {
                l.end(session)
                say("3p: could not handle turn $interaction: ${error.message}")
            }
        }
    }

    private val misheardWakePrefix = Regex(
        "^(?:(?:\\d+\\s*(?:m|미터|미타))|에미터|해임했다|혜미타|에이\\s*메타|이\\s*메타|아니면\\s*타|헤이\\s*메타|하이\\s*메타|메타야|메타|hey\\s*meta)(?:[,\\s.!?]+)",
        RegexOption.IGNORE_CASE,
    )

    /** [text] without a wake phrase at its start, such as "Hey Meta," or "Хей, мета". */
    private fun withoutWakeWord(text: String): String {
        var cur = withoutCustomWake(text.trim().replace(WAKE_WORD_START, "").trim())
        repeat(2) {
            val next = cur.replace(misheardWakePrefix, "").trim()
            if (next != cur) cur = next
        }
        return withoutCustomWake(cur)
    }

    /** svc15 state for one Bluetooth session. */
    private inner class Link(val mux: DataXConnection) {
        // Whether the current turn is a session (SCI) one, which only plays streamed answers.
        @Volatile var sessionTurn = false
        // The interaction the microphone is open for, and each request's session when the two differ.
        @Volatile var listening: String? = null
        val sessionOf = ConcurrentHashMap<String, String>()
        val earsOf = ConcurrentHashMap<String, GlassesEars>()
        @Volatile var m0: Int? = null
        @Volatile var s0: Int? = null
        // The assistant protocol version from their init answer; 0 takes no segmented messages.
        @Volatile var protocol = 0
        val m0Answered = CompletableDeferred<Unit>()
        val s0Answered = CompletableDeferred<Unit>()
        // The stream id the glasses allocate per interaction, from their own 5002.
        val streamIds = ConcurrentHashMap<String, String>()
        @Volatile var latestStream = ""
        // Interactions whose ev71 has gone out.
        val speechStarted: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
        val partnerTurns: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
        val partnerSessions = ConcurrentHashMap<String, PartnerSession>()
        val remoteClosed = ConcurrentHashMap<String, CompletableDeferred<Long>>()
        @Volatile var currentPartner: PartnerSession? = null
        fun partnerInteraction(id: String): String = partnerSessions[id]?.initialInteraction ?: id
        fun partnerSession(id: String): PartnerSession? = partnerSessions[sessionOf[id] ?: id]
        fun partnerCanAnswer(id: String): Boolean = partnerSession(id)?.let {
            verified(it) && it.interaction == id && id !in closed
        } ?: (id !in partnerTurns)
        fun ended(s: PartnerSession) = s.id in closed
        fun verified(s: PartnerSession) = s.wake.isCompleted && !ended(s)
        fun end(s: PartnerSession) {
            closed.add(s.id)
            s.microphoneEnded = true
            s.wake.complete(false)
        }
        // A start that cannot be served: closed and marked claimed, so no path answers it.
        fun drop(id: String) {
            closed += id
            claimed += id
            speechStarted += id
        }
        /** The turn for an utterance ending at [endMs]: the first, then one more once the last is answered and closed. */
        fun claim(s: PartnerSession, endMs: Long): String? = synchronized(s) {
            val first = s.initialInteraction !in claimed
            val busy = !first && (s.interaction !in answered || s.interaction !in closed || s.microphoneEnded)
            if (ended(s) || busy || endMs <= s.lastSpeechEnd) return null
            s.interaction = if (first) s.initialInteraction else UUID.randomUUID().toString()
            s.lastSpeechEnd = endMs
            claimed.add(s.interaction)
            s.interaction
        }
        // Interactions whose answer has been spoken: what is said after is a follow-up.
        val answered: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
        // Interactions the glasses have closed: an answer that comes later would talk over the next one.
        val closed: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
        // Interactions an answer path has claimed: no other path answers them.
        val claimed: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
        // Questions asked with the wake word rather than as a follow-up: they continue a conversation only right after it.
        val fresh: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
        // Questions the wearer's own wake phrase started, by the phrase: they go to its server (#100).
        val byPhrase = ConcurrentHashMap<String, String>()
        // What the phone heard on each microphone stream, for a speech language the glasses do not have.
        val heard = ConcurrentHashMap<String, CompletableDeferred<String>>()
        val words = ConcurrentHashMap<String, MutableList<String>>()
        // The glasses' assistant language, from their 1026. US until it comes: it also decides if their own voice speaks.
        @Volatile var glassesLocale: Locale = Locale.US
        val locale: Locale get() = chosenLocale() ?: glassesLocale
        // A partner (3p_) voice: the phone hears and speaks for the glasses.
        val foreign: Boolean get() = glassesVoice()?.startsWith("3p_") == true
        // The end of the microphone's current stream as the phone hears it.
        @Volatile var recognitionDone = CompletableDeferred<Unit>()
        // ev57's field 30, MobileConfig assistant_on_sn.simplify_mwa_message_forwarding. Off (the factory value),
        // the glasses act on a VARM the moment it lands and end the turn there.
        @Volatile var simplified = true
        // Segmented messages being put back together, by id: their type, size and bytes so far.
        val segments = ConcurrentHashMap<String, Triple<Int, Int, ByteArrayOutputStream>>()
        // The text the glasses read in each question's photo, from their ev65.
        private val ocr = ConcurrentHashMap<String, CompletableDeferred<String>>()
        fun ocrOf(interaction: String): CompletableDeferred<String> = ocr.getOrPut(interaction) { CompletableDeferred() }
        // The glasses' tool calls waiting for their ev312, by JSON-RPC id; and device intents waiting for their ev381.
        val calls = ConcurrentHashMap<String, CompletableDeferred<String>>()
        val handovers = ConcurrentHashMap<String, CompletableDeferred<Pair<Boolean, String>>>()
        val callIds = AtomicInteger(1)

        // The glasses' tool descriptions from tools/list, by name, and when to ask again after no answer.
        val described = ConcurrentHashMap<String, ToolDescription>()
        @Volatile var describeAgainAt = 0L
        // The Display's interactions for questions typed in the app, to the app's turn for each.
        val typedOf = ConcurrentHashMap<String, String>()
        // The model can ask for more than one photo in a turn, so keep the flag across retries.
        val onFrameKillswitch = ConcurrentHashMap<String, Boolean>()
        fun rememberKillswitch(id: String, value: Boolean?) {
            // A repeated start without the flag must not leave the earlier value behind.
            if (value == null) {
                onFrameKillswitch.remove(id)
                return
            }
            if (onFrameKillswitch.size >= 8) onFrameKillswitch.keys.firstOrNull { it != id }?.let(onFrameKillswitch::remove)
            onFrameKillswitch[id] = value
        }
        // Questions typed or handwritten on the Display (ev341): no microphone, so no stream id for the phone's voice.
        val written: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
        val preempted: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
        @Volatile var isTtsStreaming = false
        @Volatile var ttsFinishedAtMs = 0L
        @Volatile var lastAnswerAsked = false
    }

    /** A photo this side is waiting for, for one interaction. */
    private class PendingImage(val interaction: String) {
        val image = CompletableDeferred<ByteArray>()
        // What came while the photo was awaited, by source, for the log when none did.
        private val seen = ConcurrentHashMap<String, Int>()
        fun saw(source: String) { seen.merge(source, 1) { a, b -> a + b } }
        fun count(source: String): Int = seen[source] ?: 0
    }

    @Volatile
    private var pending: PendingImage? = null
    private val s0MicRx = java.util.concurrent.atomic.AtomicInteger(0)
    private val s0MicDropSwitch = java.util.concurrent.atomic.AtomicInteger(0)
    private val s0MicDropNoEars = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile
    private var s0MicTurnId: String = "" 

    /** A photo that came over airship with no question waiting: some pairs send it just before the question. */
    private class EarlyImage(val bytes: ByteArray, val from: String)

    @Volatile
    private var early: EarlyImage? = null

    /** The phone's messaging, for replies by voice and the model's message tools; set by the notification listener. */
    @Volatile
    var messaging: Messaging? = null
        set(value) {
            field = value
            brain.messaging = value
        }

    // A reply asked for and not yet dictated: the next request's words are its text.
    private class AwaitingReply(val conversation: Conversation, val until: Long)

    @Volatile
    private var awaitingReply: AwaitingReply? = null

    /** A question typed in the app and sent to the Display: started on its 1023, taken by whoever completes [asked] first. */
    private class Typed(val id: String, val text: String) {
        val started = CompletableDeferred<Unit>()
        val asked = CompletableDeferred<Unit>()
    }

    @Volatile
    private var typed: Typed? = null

    init {
        // The assistant's photo comes over airship, in a namespace the media import refuses.
        airship.extras += object : ExtraFiles {
            override fun wants(offer: Offer): Boolean {
                val namespace = offer.namespace
                val size = offer.size
                val isPhotoNamespace = namespace != "telemetry" && !namespace.contains("telemetry", ignoreCase = true)
                if (isPhotoNamespace) pending?.saw("airship")
                val waiting = (pending != null && isPhotoNamespace && size < PHOTO_MAX_BYTES) ||
                    (namespace == NAMESPACE_SHARING && store.config.value.enabled && size < EARLY_MAX_BYTES)
                if (waiting) say("Taking ${size / 1000} KB in namespace \"$namespace\" for the photo")
                return waiting
            }

            // Read here, because the receiver deletes the file; decoded off the reader.
            override fun take(received: Received) {
                val got = EarlyImage(received.file.readBytes(), "airship \"${received.offer.namespace}\"")
                early = got
                scope.launch { offerEarly(got) }
                scope.launch {
                    delay(EARLY_IMAGE_MS)
                    if (early === got) early = null
                }
            }

            override fun peek(received: Received) {
                if (pending == null || received.offer.size >= PHOTO_MAX_BYTES) return
                val bytes = received.file.readBytes()
                scope.launch { offerImage(bytes, "the media namespace") }
            }
        }
        scope.launch {
            combine(
                connection.state.map { it.link == LinkState.READY }.distinctUntilChanged(),
                store.config.map { it.enabled }.distinctUntilChanged(),
            ) { ready, enabled -> ready to enabled }.collectLatest { (ready, enabled) ->
                dropLink()
                // A pause is the Live view's move to Wi-Fi, which Live AI's own camera causes.
                if ((!enabled && liveAi.active) || (!ready && !connection.paused && !liveAi.manual)) {
                    liveAi.end(if (!enabled) "assistant disabled" else "the glasses disconnected", returnToConversation = enabled)
                }
                _phase.value = when {
                    !enabled -> AssistantPhase.OFF
                    !ready -> AssistantPhase.WAITING
                    else -> AssistantPhase.REGISTERING
                }
                if (ready && enabled) connection.submit { mux -> scope.launch { bringUp(mux) } }
            }
        }
        scope.launch { camera.frames.collect { if (it) liveAi.onFirstFrame() } }
        // A language switch restarts the glasses' assistant, which closes our channels: register again once it settles.
        scope.launch {
            connection.errors.collect { e ->
                if (e.serviceId == SVC_ASSISTANT && e.errorId in CHANNEL_GONE) link?.let { registerAgain(it, e.channelId) }
            }
        }
        // Before the glasses connect, prepare the language last heard from them.
        scope.launch {
            prepareSpeech(link?.let(::spoken) ?: chosenLocale()
                ?: store.config.value.speechLanguage.takeIf { it.isNotEmpty() }?.let(Locale::forLanguageTag)
                ?: speechPrefs.getString("language", null)?.let(Locale::forLanguageTag) ?: phoneLocale)
        }
        // A speech language of the wearer's own needs the phone's model for it.
        scope.launch {
            store.config.map { it.speechLanguage }.distinctUntilChanged().collect { tag ->
                if (tag.isNotEmpty() && chosenLocale() == null) prepareSpeech(Locale.forLanguageTag(tag))
            }
        }
        scope.launch {
            glassesPhotos.arrived.collect { (id, bytes) ->
                pending?.saw("svc53")
                if (pending != null && offerImage(bytes, "svc53 photo $id")) glassesPhotos.take(id)
            }
        }
        // A day's lines are written again once its latest conversation has closed.
        scope.launch {
            diary.turns.map { list -> list.lastOrNull()?.let { it.date to it.at } }.distinctUntilChanged().collectLatest { last ->
                val (date, at) = last ?: return@collectLatest
                val closes = at + windowMs() - System.currentTimeMillis()
                if (closes > 0) delay(closes + LINES_GRACE_MS)
                writeLines(date)
            }
        }
        // While the Live runs over Wi-Fi the Bluetooth session is paused; the assistant registers on the Wi-Fi one.
        scope.launch {
            liveSession.collectLatest { mux ->
                if (mux != null && store.config.value.enabled) {
                    say("Moving the assistant onto the Live view's Wi-Fi session")
                    bringUp(mux)
                }
            }
        }
        brain.onUsage = { say(it) }
        // Listen to svc28 pushes on both BLE and Wi-Fi Live view with explicit diagnostics (no silent drops).
        scope.launch {
            merge(connection.serviceData, liveWifiData)
                .filter { it.serviceId == SVC_STATUS }
                .collect { push ->
                    if (push.messageType == 2005) return@collect
                    val sampleHex = (if (push.payload.size > 40) push.payload.copyOf(40) else push.payload).toHexString()
                    if (!isDeviceStateType(push.messageType)) {
                        if (svc28EmptyLogs.incrementAndGet() <= 100) {
                            say("svc28 non-state type=${push.messageType} len=${push.payload.size} hex=$sampleHex")
                        }
                        return@collect
                    }
                    val inputs = runCatching { decodeInputs(push.messageType, push.payload, display()) }
                        .onFailure {
                            say("svc28 decode error type=${push.messageType} len=${push.payload.size} err=${it.message} hex=$sampleHex")
                        }
                        .getOrDefault(emptyList())
                    if (inputs.isEmpty()) {
                        val routine = push.messageType in setOf(2007, 2008, 2012, 2014, 2015, 2021, 2025, 2033, 2037, 2039)
                        val show = (!routine && svc28Type2022Logs.incrementAndGet() <= 40) || (routine && svc28EmptyLogs.incrementAndGet() <= 5)
                        if (show) {
                            say("svc28 empty type=${push.messageType} len=${push.payload.size} display=${display()} hex=$sampleHex")
                        }
                        return@collect
                    }
                    for (input in inputs) {
                        say("Glasses input: ${input.source}/${input.action} type=${push.messageType} (live=${liveAi.active}, tr=${_translateMode.value})")
                        handleActionButtonForVision(input.source, input.action)
                    }
                }
        }
    }

    private fun say(text: String) {
        _notes.tryEmit(text)
    }

    // A turn on a link that has gone leaves the phase alone.
    private fun setPhase(l: Link, p: AssistantPhase) {
        if (link === l) _phase.value = p
    }

    @Volatile
    private var again: Job? = null

    /** [channel] of [l] was closed or answered closed: if it is m0 or s0, register again once the glasses settle. */
    private fun registerAgain(l: Link, channel: Int) {
        val ours = listOfNotNull(l.m0, l.s0).map { it and 0x7FFF }
        if ((channel and 0x7FFF) !in ours) return
        synchronized(this) {
            again?.cancel()
            again = scope.launch {
                delay(REGISTER_AGAIN_MS)
                if (link !== l || connection.state.value.link != LinkState.READY) return@launch
                say("The glasses' assistant closed our channels; registering again")
                connection.submit { mux -> scope.launch { bringUp(mux) } }
            }
        }
    }

    /** The phone's speech model for [locale], asked for once per language. */
    private fun prepareSpeech(locale: Locale) {
        val tag = speechTag(locale)
        if (tag != lastSpeech) {
            lastSpeech = tag
            SpeechModels.prepare(context, locale, ::say)
        }
        if (!lastKoPrepared && !tag.startsWith("ko", ignoreCase = true)) {
            lastKoPrepared = true
            SpeechModels.prepare(context, Locale.KOREAN, ::say)
        }
        val srcTag = normalizeTranslateLangTag(store.config.value.translateSourceLang)
        if (srcTag != "auto" && !srcTag.equals(tag, ignoreCase = true)) {
            SpeechModels.prepare(context, Locale.forLanguageTag(srcTag), ::say)
        }
    }

    // --- bring-up ------------------------------------------------------------

    /** The link went or is replaced: its partner sessions end and the ears for its microphone stop. */
    private fun dropLink() {
        val old = link
        val keepForStill = synchronized(turnLock) {
            activeTurnJob?.isActive == true && survivingStillTurnToken != 0L && survivingStillTurnToken == turnSeq.get()
        }
        if (!keepForStill) {
            cancelActiveTurn(old, "link dropped", resetPhase = false)
        } else {
            say("Keeping active turn ($activeTurnId) alive across Wi-Fi still transfer")
            synchronized(turnLock) {
                activeHoldOnJob?.cancel()
                activeHoldOnJob = null
            }
        }
        old?.let { k -> k.partnerSessions.values.forEach(k::end) }
        ears?.stop()
        ears = null
        link = null
    }

    /** Register m0 and s0, declare the companion's resources, announce a session. */
    private suspend fun bringUp(mux: DataXConnection) {
        val l = Link(mux)
        dropLink()
        link = l
        try {
            val client = UUID.randomUUID().toString()
            val session = "${System.currentTimeMillis()}-${UUID.randomUUID()}"
            fun registration(endpoint: String) = Wire.fieldString(1, session) +
                Wire.fieldString(2, client) + Wire.fieldString(3, endpoint) + Wire.fieldVarint(4, 2)

            val m0 = mux.openChannel(SVC_ASSISTANT).also { l.m0 = it }
            mux.send(m0, registration("$client-m0"), messageType = MT_INIT_MESSAGE_REQUEST, serviceId = SVC_ASSISTANT)
            withTimeoutOrNull(4_000) { l.m0Answered.await() } ?: say("The glasses did not answer the assistant's message registration")
            val s0 = mux.openChannel(SVC_ASSISTANT).also { l.s0 = it }
            mux.send(s0, registration("$client-s0"), messageType = MT_INIT_STREAM_REQUEST, serviceId = SVC_ASSISTANT)
            withTimeoutOrNull(4_000) { l.s0Answered.await() } ?: say("The glasses did not answer the assistant's stream registration")

            // In this order, as the app declares them. Without them the glasses take the audio and play nothing.
            fun id() = Wire.fieldString(1, UUID.randomUUID().toString())
            val resources = listOf(
                MT_PAIRED_DEVICE_ANDROID to Wire.fieldString(1, "${System.currentTimeMillis()}-${UUID.randomUUID()}"),
                MT_AIR_RESOURCES_UNAVAILABLE to id(),
                MT_LIVE_MODE_AIR_RESOURCES_UNAVAILABLE to id(),
                MT_DEVICE_ACTIVE to ByteArray(0),
                MT_NUM_OF_DEVICES_PAIRED to "1".toByteArray(),
                MT_LIVE_MODE_AIR_RESOURCES_AVAILABLE to id(),
                MT_AIR_RESOURCES_AVAILABLE to id(),
            )
            for ((type, payload) in resources) {
                mux.send(m0, payload, messageType = type)
                delay(30)
            }
            announceSession(mux, m0)
            setPhase(l, AssistantPhase.LISTENING)
            say("Registered as the glasses' assistant (protocol ${l.protocol}): \"Hey Meta\" now comes to Visor")
            if (store.config.value.tts == TtsPath.LOCAL) {
                LocalTtsManager.preloadAsync(context, store.config.value.localTtsModel)
            }
        } catch (cancelled: CancellationException) {
            // The session went away while registering, such as a Wi-Fi one ending: not a failure.
            throw cancelled
        } catch (error: Exception) {
            if (link === l) say("Could not register as the assistant: ${error.message}")
        }
    }

    /** Four events that tell the glasses a working assistant backend is behind this client. */
    private suspend fun announceSession(mux: DataXConnection, m0: Int) {
        val sid = UUID.randomUUID().toString()
        val firstFrame = ThriftWriter().str(1, sid).i32(2, 1).i32(3, 0).done()
        for ((event, body) in serverHello(sid) + (EV_LIVE_AI_CLIENT_RECEIVED_FIRST_FRAME to firstFrame)) {
            mux.send(m0, netEvent(event, body), messageType = MT_NET_EVENT)
            delay(20)
        }
    }

    // --- the responder ---------------------------------------------------------

    override suspend fun closed(channelId: Int, connection: DataXConnection) {
        val l = link ?: return
        if (connection === l.mux) registerAgain(l, channelId)
    }

    override suspend fun respond(message: DataXMessage, connection: DataXConnection) {
        val l = link ?: return
        // The Wi-Fi session gets this responder too; only the link we registered on is ours.
        if (connection !== l.mux) return
        val payload = message.payload
        when (val type = message.info.messageType) {
            // InitChannelResponse {1 protocolVersion, 2 lifecycleId, 3 connectionId, 4 channelId}, or the bare version in
            // 4 bytes of their byte order; nothing is version 0.
            MT_INIT_MESSAGE_RESPONSE -> {
                l.protocol = when {
                    payload.size > 4 -> runCatching { Wire.parse(payload).varint(1).toInt() }.getOrDefault(0)
                    payload.size == 4 -> ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN).int
                    else -> 0
                }
                l.m0Answered.complete(Unit)
            }
            MT_INIT_STREAM_RESPONSE -> l.s0Answered.complete(Unit)
            MT_RUNNING_LOCALE -> {
                l.glassesLocale = parseLocale(payload)
                say("The glasses' assistant speaks ${l.glassesLocale.getDisplayName(Locale.ENGLISH)}" +
                    if (l.foreign) "; Visor hears and answers in ${l.locale.getDisplayName(Locale.ENGLISH)}" else "")
                speechPrefs.edit().putString("language", l.glassesLocale.toLanguageTag()).apply()
                prepareSpeech(spoken(l))
            }
            MT_STREAM_HEADER -> {
                val header = Wire.parse(payload)
                val stream = header.bytes(1).decodeToString()
                val interaction = header.bytes(2).decodeToString()
                // Short ids are real: Orca sends "2" (#145).
                if (stream.isNotBlank()) {
                    l.streamIds[interaction] = stream
                    l.latestStream = stream
                }
                if (liveAi.active) {
                    liveAi.onMicHeader(interaction, hex(payload))
                } else {
                    s0MicRx.set(0)
                    s0MicDropSwitch.set(0)
                    s0MicDropNoEars.set(0)
                    s0MicTurnId = interaction
                    if (!liveModeSwitching) listen(l, interaction)
                    else say("Mic diag: header ignored (liveModeSwitching=true) id=$interaction")
                }
            }
            // The microphone: Live AI's, or one turn's, which the server may have to recognise itself.
            MT_STREAM_AUDIO, 0 -> if (liveAi.active) {
                liveAi.onMic(payload)
            } else {
                s0MicRx.incrementAndGet()
                if (liveModeSwitching) {
                    s0MicDropSwitch.incrementAndGet()
                } else {
                    val e = ears
                    if (e == null) s0MicDropNoEars.incrementAndGet() else e.hear(payload)
                }
            }
            MT_STREAM_END -> {
                l.listening?.let { l.partnerSessions[it] }?.microphoneEnded = true
                micEnded?.complete(Unit)
                ears?.finish()
            }
            MT_STREAM_STATUS -> streamStatus(payload.decodeToString())
            // A custom wake word sample, recorded on the glasses for an enrolment.
            CustomWakeWord.MT_ENROLLMENT_HEADER, CustomWakeWord.MT_STREAMER_DATA, CustomWakeWord.MT_STREAMER_END -> wakeWord.onStream(type, payload)
            MT_ENVELOPE -> envelope(l, payload)
            // Some glasses send the same messages bare, without the envelope.
            MT_NET_EVENT, MT_START_INTERACTION, MT_SEGMENTED_HEADER, MT_SEGMENTED_BUFFER -> inner(l, type, payload)
            MT_TIME_STRETCH_ENABLED, MT_TTS_BUFFER_CONFIG, MT_MMAI_ENABLED, MT_ASSISTANT_READY, MT_STREAM_CONSUMED,
            MT_INCOMING_NOTIFICATION_RESPONSE -> Unit
            else -> say("Message type $type, ${payload.size} bytes ${hex(payload)}")
        }
    }

    private suspend fun envelope(l: Link, payload: ByteArray) {
        val m0 = l.m0 ?: return
        val env = Wire.parse(payload)
        // Unacked, the glasses resend the same envelope for minutes.
        if (env.has(1)) l.mux.send(m0, Wire.fieldVarint(1, env.varint(1)), messageType = MT_ENVELOPE_ACK)
        inner(l, env.varint(2).toInt(), env.bytes(3))
    }

    /** A start of interaction or a NetEvent, from an envelope or sent bare. */
    private suspend fun inner(l: Link, type: Int, blob: ByteArray) {
        val m0 = l.m0 ?: return
        if (type == MT_START_INTERACTION) return startInteraction(l, m0, blob)
        if (type == MT_SEGMENTED_HEADER || type == MT_SEGMENTED_BUFFER) return segment(l, type, blob)
        if (type != MT_NET_EVENT) {
            say("An envelope carrying type $type, ${blob.size} bytes ${hex(blob)}")
            return
        }
        val event = try {
            parseNetEvent(blob)
        } catch (error: Exception) {
            say("An unreadable event (${error.message})")
            return
        }
        when (event.id) {
            EV_WW_VERIFICATION_COMPLETE -> {
                val fields = runCatching { Thrift.loads(event.body) }.getOrDefault(emptyMap())
                val session = l.partnerSessions[fields[1].asText()] ?: return
                if (!l.ended(session)) session.wake.complete(true)
                if (l.verified(session)) say("3p: wake verified for session ${session.id}")
            }
            EV_SESSION_MODE_UPDATE_RESPONSE -> {
                val fields = runCatching { Thrift.loads(event.body) }.getOrDefault(emptyMap())
                val id = fields[1].asText()
                // Mode 2 is LIVE_AI: no speech confirmation, the session is the server's to serve.
                if (fields[2] == MODE_LIVE_AI) {
                    if ((liveAi.active && liveAi.manual) || liveModeSwitching) {
                        say("Live AI: ignoring glasses MODE_LIVE_AI ($id) while manual session is active or switching")
                        return
                    }
                    cancelActiveTurn(l, "mode switched to LIVE_AI", resetPhase = false)
                    l.partnerSessions.values.forEach(l::end)
                    l.currentPartner = null
                    liveAi.onModeLiveAi(id, fields, spoken(l))
                    return
                }
                if (liveAi.active && !liveAi.manual && !liveModeSwitching) liveAi.end("the session went back to mode ${fields[2]}")
                // The glasses wait for this confirmation before they hand over the transcript.
                val interaction = l.partnerInteraction(id)
                if (interaction.isNotEmpty() && l.speechStarted.add(interaction)) {
                    l.mux.send(m0, netEvent(EV_START_OF_USER_SPEECH, ThriftWriter().str(1, interaction).done()), messageType = MT_NET_EVENT)
                }
            }
            EV_SESSION_STATE_UPDATE -> {
                mirrorState(l, m0, event.body)
                val state = runCatching { Thrift.loads(event.body) }.getOrDefault(emptyMap())
                if (state[1] in PARTNER_END_STATES) {
                    l.partnerSessions.values.forEach(l::end)
                }
                if (liveAi.active && state[2] == 0L && liveAi.canCloseFromSessionState()) {
                    if (!liveAi.manual && !liveModeSwitching) liveAi.end("the session closed")
                }
            }
            EV_REMOTE_INTERACTION_COMPLETE -> {
                val fields = runCatching { Thrift.loads(event.body) }.getOrDefault(emptyMap())
                val completedId = fields[1].asText()
                val closeCode = (fields[2] as? Number)?.toLong() ?: -1L
                completedId.takeIf { it.isNotEmpty() }?.let {
                    val interaction = l.partnerInteraction(it)
                    val activePlayback = l.isTtsStreaming && activeTurnId == interaction
                    l.remoteClosed.remove(it)?.complete(closeCode)
                    l.remoteClosed.remove(interaction)?.complete(closeCode)
                    if (!activePlayback) {
                        l.closed.add(interaction)
                    }
                    // A completed turn is closed, which with its answer lets the session take the next; a failed one ends it.
                    l.partnerSession(it)?.let { session ->
                        l.remoteClosed.remove(session.id)?.complete(closeCode)
                        l.remoteClosed.remove(session.interaction)?.complete(closeCode)
                        if (!activePlayback && (it == session.id || (interaction == session.interaction && fields[2] != REMOTE_SUCCESS))) l.end(session)
                    }
                }
                say("Remote interaction complete ${deep(fields)}")
                if (!liveAi.active && s0MicTurnId.isNotEmpty()) {
                    say("Mic diag: hdr=$s0MicTurnId rx=${s0MicRx.get()} dropSwitch=${s0MicDropSwitch.get()} dropNoEars=${s0MicDropNoEars.get()}")
                }
                // Only close Live AI when the completed interaction actually belongs to the active Live AI session
                // (prevents a trailing completion from a previous turn killing a newly-entered 2nd Live AI session).
                val matchesLive = completedId.isEmpty() ||
                    completedId == liveAi.interaction ||
                    completedId == liveAi.sessionId
                if (liveAi.active && liveAi.manual) {
                    liveAi.onGlassesMicClosed()
                } else if (liveAi.active && !liveAi.manual && !liveModeSwitching && matchesLive) {
                    liveAi.end("the glasses completed the interaction")
                }
            }
            EV_FRAME_KEEP_ALIVE_RESPONSE, EV_KEEP_MWA_ALIVE -> Unit
            // The answer's display action, passed on to the phone; the glasses wait for the phone to take it.
            EV_ACTION_FULFILLMENT_REQUEST -> {
                val id = runCatching { Thrift.loads(event.body)[1].asStruct()[1].asText() }.getOrDefault("")
                l.mux.send(m0, netEvent(EV_ACTION_FULFILLMENT_RESPONSE, ThriftWriter().str(1, id).bool(2, true).done()), messageType = MT_NET_EVENT)
            }
            EV_MWA_VOICE_INTERACTION_CLOSE_REQUEST -> voiceInteractionClosed(l, event.body)
            EV_FULFILLMENT_REQUEST -> fulfillmentRequest(l, event.body)
            EV_MMAI_INTERACTION_REQUEST -> mmaiRequest(l, event.body)
            EV_DEVICE_VOICE_STATE -> voiceState(event.body)
            EV_REMOTE_IMAGE_CAPTURE_RESPONSE -> {
                pending?.saw("ev74")
                say("The glasses took the photo: ${describe(event.body)}")
            }
            CustomWakeWord.EV_RESULT -> wakeWord.onResult(runCatching { Thrift.loads(event.body) }.getOrDefault(emptyMap()))
            // ev387 acknowledges a tool call; ev396 is the tool registry sync sent at connect: nothing to answer.
            EV_MCP_REQUEST_ACK, EV_CARBON_CROSS_SURFACE -> Unit
            EV_EXTERNAL_TRANSCRIPTION_REQUEST -> externalTranscription(l, event.body)
            EV_MCP_RESPONSE -> glassesReply(l, event.body)
            EV_REMOTE_INTENT_RESPONSE -> handoverReply(l, event.body)
            else -> say("${eventName(event.id)} (${event.id}), ${event.body.size} bytes ${describe(event.body)}")
        }
    }

    /** 1023 StartInteraction: Live AI's, a typed question's, a 3p session's, or a plain turn. */
    private suspend fun startInteraction(l: Link, m0: Int, blob: ByteArray) {
        val fields = runCatching { Thrift.loads(blob) }.getOrDefault(emptyMap())
        // Keep manual Live AI / Translate isolated from glasses-initiated 3p sessions.
        if ((liveAi.active && liveAi.manual) || liveModeSwitching) {
            val sid = fields[1].asText()
            val asrCtx = fields[18].asStruct()
            val initId = asrCtx[40].asText()
            val is3p = asrCtx[30].asText().startsWith("3p_")
            say("Ignoring StartInteraction ($sid, useCase=${fields[5]}, m=${fields[3]}, inv=${asrCtx[25]}, 3p=$is3p) while manual Live AI/Translate is active: ${deep(fields)}")
            if (is3p && sid.isNotBlank() && initId.isNotBlank() && initId != sid) {
                l.drop(sid)
                l.drop(initId)
                try {
                    val initBody = ThriftWriter().str(1, initId).done()
                    l.mux.send(m0, netEvent(EV_START_REMOTE_INTERACTION, initBody), messageType = MT_NET_EVENT)
                    l.mux.send(m0, netEvent(EV_START_OF_USER_SPEECH, initBody), messageType = MT_NET_EVENT)
                    delay(40L)
                    val ack = netEvent(EV_VOICE_ACTION_RESPONSE, varm(initId, "", "", onGlasses = true, voiceId = glassesVoice(), card = false))
                    sendNetEvent(l, m0, ack)
                    delay(40L)
                    sendNetEvent(l, m0, voiceComplete(sid, "", listen = false, card = null))
                    val drop = ThriftWriter().str(1, "TurnEnded").i32(2, 0).i32(3, 1)
                    if (display()) drop.str(4, sid)
                    l.mux.send(m0, netEvent(EV_KEEP_AIR_SESSION_ALIVE, drop.done()), messageType = MT_NET_EVENT)
                    say("3p: silently closed ignored StartInteraction session=$sid init=$initId")
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    say("3p: silent close failed for session=$sid (${t.message})")
                }
            }
            return
        }
        // After a switch to LIVE_AI the next interaction is the session's.
        if (fields[5] == LIVE_AI_USE_CASE || (liveAi.phase.value == LiveAiPhase.STARTING && !liveAi.manual)) {
            cancelActiveTurn(l, "switching to Live AI", resetPhase = false)
            l.currentPartner?.let(l::end)
            l.currentPartner = null
            liveAi.onStartInteraction(fields, spoken(l))
            return
        }
        // Use case 7 opens a session ("SCI", English): there the glasses never speak text from the phone.
        l.sessionTurn = fields[5] == SESSION_USE_CASE
        val id = fields[1].asText()
        val curId = activeTurnId
        val curSession = curId?.let { l.sessionOf[it] }
        if (id.isNotEmpty() && curId != null && id != curId && id != curSession && !l.partnerSessions.containsKey(id)) {
            cancelActiveTurn(l, "preempted by StartInteraction $id", resetPhase = false)
        }
        l.rememberKillswitch(id, namedKillswitch(fields))
        // On a voice's session turns the glasses never speak the phone's text, so the phone speaks; a plain turn undoes it.
        fields[4].asText().takeIf { it.isNotEmpty() && !it.startsWith("3p_") }?.let { voice ->
            val marked = voice in store.sessionVoices.value
            if (l.sessionTurn && !marked) {
                store.markSessionVoice(voice)
                say("$voice runs session turns: the phone speaks")
            } else if (!l.sessionTurn && marked) {
                store.forgetSessionVoice(voice)
                say("$voice runs plain turns again")
            }
        }
        // 55 isTranscriptionRequest: a turn that starts from text, as the question typed in the app does.
        if (fields[55] == true && id.isNotEmpty()) typed?.let { t ->
            l.typedOf[id] = t.id
            t.started.complete(Unit)
        }
        say("Start interaction ${deep(fields)}")
        val serverAsrContext = fields[18].asStruct()
        if (serverAsrContext[30].asText().startsWith("3p_")) {
            startPartner(l, m0, id, serverAsrContext[40].asText())
        } else {
            l.currentPartner?.let(l::end)
            l.currentPartner = null
        }
    }

    /** A 3p session's first turn [interaction]: confirmed to the glasses with ev337 and ev71. */
    private suspend fun startPartner(l: Link, m0: Int, session: String, interaction: String) {
        if (session.isBlank() || interaction.isBlank() || interaction == session) {
            l.drop(session)
            return say("3p: missing or colliding initInteractionId for session $session; dropped")
        }
        val known = l.partnerSessions[session]
        if (known != null) {
            if (known.initialInteraction != interaction) say("3p: conflicting start for session $session; dropped")
            return
        }
        if (l.sessionOf.containsKey(interaction) || l.partnerSessions.containsKey(interaction) || session in l.partnerTurns) {
            l.drop(session)
            return say("3p: reused session or interaction ID; dropped")
        }
        l.partnerSessions.values.forEach(l::end)
        val partner = PartnerSession(session, interaction)
        l.partnerSessions[session] = partner
        l.currentPartner = partner
        l.sessionOf[interaction] = session
        l.partnerTurns.add(interaction)
        val body = ThriftWriter().str(1, interaction).done()
        l.mux.send(m0, netEvent(EV_START_REMOTE_INTERACTION, body), messageType = MT_NET_EVENT)
        l.mux.send(m0, netEvent(EV_START_OF_USER_SPEECH, body), messageType = MT_NET_EVENT)
        l.speechStarted.add(interaction)
        say("3p: sent ev337 and ev71 for $interaction in session $session")
    }

    /** A tool call's answer, ev312 {1 jsonContent}: handed to the call waiting for its JSON-RPC id. */
    private fun glassesReply(l: Link, body: ByteArray) {
        val json = runCatching { Thrift.loads(body)[1].asText() }.getOrDefault("")
        val id = runCatching { JSONObject(json).opt("id")?.toString() }.getOrNull() ?: return say("An unreadable tool answer")
        l.calls[id]?.complete(json)
    }

    /** ev381 {1 requestId, 2 success, 3 message}: the glasses' answer to a device intent they were asked to run. */
    private fun handoverReply(l: Link, body: ByteArray) {
        val f = runCatching { Thrift.loads(body) }.getOrNull() ?: return
        l.handovers[f[1].asText()]?.complete((f[2] == true) to f[3].asText())
    }

    /**
     * ev59 MwaVoiceInteractionCloseRequest {1 interactionId, 2 audioLogData {3 transcription}}: the glasses end a turn. One
     * they never asked about they did themselves, as "play something": it goes in the diary with its words.
     */
    private fun voiceInteractionClosed(l: Link, body: ByteArray) {
        val f = runCatching { Thrift.loads(body) }.getOrNull() ?: return
        val id = f[1].asText().takeIf { it.isNotEmpty() } ?: return
        val interaction = l.partnerInteraction(id)
        l.closed.add(interaction)
        val partner = l.partnerSession(id) ?: l.currentPartner
        if (partner != null) {
            if (id == partner.id) l.end(partner)
            if (!l.verified(partner) || interaction !in l.partnerTurns) return
        }
        val words = f[2].asStruct()[3].asText().trim()
        if (interaction in l.claimed || words.isEmpty() || isWakeWordOnly(words)) return
        say("The glasses did \"$words\" themselves")
        val turn = claimTyped(l, interaction, words)
        if (turn != null) return update(turn) { it.copy(problem = ON_GLASSES) }
        record(TurnRecord(interaction, System.currentTimeMillis(), words, problem = ON_GLASSES))
    }

    /** The app's turn when [interaction] is the question typed there, now claimed; null once the app answered it. */
    private fun claimTyped(l: Link, interaction: String, words: String): String? {
        val t = typed
        val id = l.typedOf[interaction] ?: t?.takeIf { plain(it.text) == plain(words) }?.id ?: return null
        if (t != null && t.id == id) {
            typed = null
            t.started.complete(Unit)
            if (!t.asked.complete(Unit)) return null
        }
        l.typedOf[interaction] = id
        return id
    }

    /** ev341 ExternalTranscriptionRequest: a question typed or handwritten, on the Display or in the app; no audio comes. */
    private fun externalTranscription(l: Link, body: ByteArray) {
        if (!display()) return say("${eventName(EV_EXTERNAL_TRANSCRIPTION_REQUEST)} ($EV_EXTERNAL_TRANSCRIPTION_REQUEST), ${body.size} bytes ${describe(body)}")
        if (l.m0 == null || l.s0 == null) return say("A question came before the assistant channels were up; dropped")
        val f = runCatching { Thrift.loads(body) }.getOrNull() ?: return say("An unreadable transcription request, ${body.size} bytes ${hex(body)}")
        val interaction = f[1].asText()
        val words = f[2].asText().trim()
        if (interaction.isEmpty() || words.isEmpty() || !l.claimed.add(interaction)) return
        val turn = claimTyped(l, interaction, words)
        if (turn == null) l.fresh.add(interaction)
        l.written.add(interaction)
        say("Read \"$words\" (${if (f[4] == true) "handwritten" else "typed"}${if (turn != null) " in the app" else ""})")
        val question = turn?.let { diary.turn(it)?.question } ?: words
        runTurn(l, interaction) { token ->
            answer(l, interaction, question, Visual.NONE, turn = turn ?: interaction, turnToken = token)
        }
    }

    /** 1002 opens a segmented message, 1003 carries its pieces; the whole one goes on as its own type. */
    private suspend fun segment(l: Link, type: Int, blob: ByteArray) {
        val f = Wire.parse(blob)
        val id = f.bytes(if (type == MT_SEGMENTED_HEADER) 3 else 2).decodeToString()
        if (type == MT_SEGMENTED_HEADER) {
            l.segments[id] = Triple(f.varint(1).toInt(), f.varint(2).toInt(), ByteArrayOutputStream())
            return
        }
        val (kind, size, bytes) = l.segments[id] ?: return say("A segment of unknown message $id")
        bytes.write(f.bytes(1))
        if (f.varint(3) == 0L) return
        l.segments.remove(id)
        if (bytes.size() != size) return say("Segmented message $id came to ${bytes.size()} bytes of $size")
        inner(l, kind, bytes.toByteArray())
    }

    /**
     * ev65 MmaiInteractionRequest {1 interactionId, 2 ocrResult, 3 ocrPatchUuids}: the text the glasses' own OCR read in
     * the photo for a visual question. ocrResult is base64 of a gzipped struct: {1 lines, each {1 box, 2 word indices},
     * 2 words, each {2 text}}, lines top to bottom.
     */
    private fun mmaiRequest(l: Link, body: ByteArray) {
        val f = runCatching { Thrift.loads(body) }.getOrNull() ?: return say("An unreadable MmaiInteractionRequest")
        val interaction = f[1].asText()
        pending?.saw("ev65")
        val text = runCatching {
            val ocr = Thrift.loads(GZIPInputStream(Base64.getDecoder().decode(f[2].asText()).inputStream()).use { it.readBytes() })
            val words = (ocr[2] as? List<*>).orEmpty().map { it.asStruct()[2].asText() }
            (ocr[1] as? List<*>).orEmpty().map { line ->
                (line.asStruct()[2] as? List<*>).orEmpty().mapNotNull { words.getOrNull((it as? Long)?.toInt() ?: -1) }.joinToString(" ")
            }.filter { it.isNotBlank() }.joinToString("\n")
        }.getOrElse { return say("Unreadable OCR from the glasses (${it.message})") }
        say("The glasses read ${text.lines().size} lines of text in the photo")
        l.ocrOf(interaction).complete(text)
    }

    /** ev339 echoed straight back as ev333, field for field. */
    private suspend fun mirrorState(l: Link, m0: Int, body: ByteArray) {
        val state = runCatching { Thrift.loads(body) }.getOrNull() ?: return
        val w = ThriftWriter()
        for (f in state.keys.sorted()) {
            val v = state[f]
            if (v is Long) w.i32(f, v.toInt())
        }
        l.mux.send(m0, netEvent(EV_SESSION_STATE_BROADCAST, w.done()), messageType = MT_NET_EVENT)
    }

    /** ev307: the live transcript, or what the glasses are about to say themselves. */
    private fun voiceState(body: ByteArray) {
        val f = runCatching { Thrift.loads(body) }.getOrNull() ?: return
        val words = f.values.filterIsInstance<String>().firstOrNull { it.isNotBlank() && !isUuid(it) } ?: return
        say("Glasses: \"$words\"")
    }

    private fun fulfillmentRequest(l: Link, body: ByteArray) {
        if (l.m0 == null || l.s0 == null) return say("A question came before the assistant channels were up; dropped")
        val m = runCatching { Thrift.loads(body) }.getOrNull() ?: return say("An unreadable question, ${body.size} bytes ${hex(body)}")
        val interaction = l.partnerInteraction(m[1].asText())
        val partner = l.partnerSession(interaction) ?: l.currentPartner
        if (partner != null) {
            if (l.foreign || l.ended(partner) || interaction in l.closed || interaction !in l.partnerTurns) return
            if (!l.verified(partner)) {
                scope.launch { if (awaitPartnerWake(l, interaction)) fulfillmentRequest(l, body) }
                return
            }
            if (link !== l || !l.partnerCanAnswer(interaction)) return
        }
        val transcript = m[2].asStruct()[1].asStruct()[1].asText()
        if (interaction.isEmpty() || !l.claimed.add(interaction)) return
        if (!l.foreign && transcript.isNotBlank() && isWakeWordOnly(transcript)) return
        if (!l.foreign && transcript.isNotBlank() && shouldInterceptStop(l, interaction, transcript)) {
            handleLocalStop(l, interaction, transcript)
            return
        }
        if (m[11] !in FOLLOW_UP_INVOCATIONS) l.fresh.add(interaction)
        // ev57 field 59, wakewordInfo {4 text}: the phrase that woke the glasses. Neither Hey Meta nor Hey Muse is the wearer's own.
        val woken = m[59].asStruct()[4].asText().trim()
        val phrase = store.config.value.phraseConfig
        if (woken.isNotEmpty() && phrase != null && !WAKE_WORD_ONLY.matches(woken.replace('_', ' ')) && !woken.contains("muse", ignoreCase = true)) {
            l.byPhrase[interaction] = woken
            say("Woken by \"$woken\": the question goes to ${phrase.baseUrl}")
        }
        // In a session the request has its own id; the microphone's is the session's, and it is the same turn.
        if (interaction !in l.partnerTurns) {
            l.listening?.takeIf { it != interaction }?.let {
                l.sessionOf[interaction] = it
                l.claimed.add(it)
            }
        }
        m[8].asText().takeIf { it.isNotBlank() && !l.streamIds.containsKey(interaction) }?.let { l.streamIds[interaction] = it }
        l.simplified = m[30] != false
        val visual = Visual.from(m)
        say("Heard \"$transcript\" (request ${describe(body)}, understanding ${describeRead(m[2])})")
        // The question typed in the app: no audio, and the model answers it whatever the glasses made of it.
        claimTyped(l, interaction, transcript)?.let { turn ->
            say("The Display asked the question typed in the app")
            val question = diary.turn(turn)?.question ?: transcript
            runTurn(l, interaction) { token ->
                answer(l, interaction, question, visual, toolbox(l, m), turn, turnToken = token)
            }
            return
        }
        // The glasses' own understanding of the request, e.g. IN:REPLY_MESSAGE, and its slots: fields 23 and 26, or the
        // OnDeviceIntent {1 name, 4 slots} that Meta's schema puts in 55 and in understanding.nluResult, with 23 and 26 flags.
        val nlu = m[55].asStruct().ifEmpty { m[2].asStruct()[2].asStruct()[2].asStruct() }
        val intent = m[23].asText().ifEmpty { nlu[1].asText() }
        val slots = m[26] as? Map<*, *> ?: nlu[4]
        say("Understood $intent, slots ${deep(slots)}")
        if (wantAudio() && awaitingReply?.takeIf { System.currentTimeMillis() < it.until } == null) {
            if (intent == "IN:START_LIVE_AI" || (intent == "IN:WAKE_WORD" && interaction in l.closed)) {
                doneWithoutModel(intent)
                return
            }
            val mic = l.listening ?: interaction
            val turnEars = l.earsOf[mic] ?: ears
            val ended = micEnded
            val followUp = m[11] in FOLLOW_UP_INVOCATIONS || l.foreign
            val glasses = toolbox(l, m)
            if (l.foreign) ears?.finish()
            scope.launch {
                if (!followUp && ended != null) withTimeoutOrNull(AUDIO_TAIL_MS) { ended.await() }
                if (link !== l || interaction in l.closed || interaction in l.preempted) return@launch
                val audio = turnEars?.wav()
                if (audio != null) {
                    if (!l.foreign && !followUp && transcript.isNotBlank() && isDuplicateTurn(transcript)) {
                        l.closed.add(interaction)
                        say("Dropped duplicate audio turn: \"$transcript\"")
                        return@launch
                    }
                    say("Sending ${audio.size / 1000} KB of audio to the model")
                    runTurn(l, interaction) { token ->
                        answer(l, interaction, "", visual, glasses, audio = audio, fallbackTranscript = transcript, turnToken = token)
                    }
                } else if (!l.foreign) {
                    say("No microphone audio came for $interaction; answering from transcript")
                    if (!doneWithoutModel(intent)) dispatch(l, interaction, transcript, intent, slots, visual, body, glasses)
                } else {
                    say("No microphone audio came for $interaction")
                }
            }
            return
        }
        // The wearer speaks a language the glasses have no pack for: their words and their understanding of them are
        // not the wearer's. The phone's, in that language, answer instead; the glasses' only if the phone heard nothing.
        if (store.config.value.speechLanguage.isNotEmpty() && chosenLocale() == null) {
            val mic = l.listening ?: interaction
            scope.launch {
                // The whole stream as heard; if the recogniser is still at it, what it has heard so far.
                val own = (withTimeoutOrNull(OWN_WORDS_MS) { l.heard.getOrPut(mic) { CompletableDeferred() }.await() }
                    ?: l.words[mic]?.joinToString(" "))?.trim()
                l.heard.remove(mic)
                l.words.remove(mic)
                if (link !== l || interaction in l.closed || interaction in l.preempted) return@launch
                val chosen = own?.takeIf { it.isNotEmpty() } ?: transcript
                if (isWakeWordOnly(chosen)) return@launch
                if (shouldInterceptStop(l, interaction, chosen)) {
                    handleLocalStop(l, interaction, chosen)
                    return@launch
                }
                val cleaned = withoutWakeWord(chosen).ifEmpty { chosen }
                if (isDuplicateTurn(cleaned)) {
                    l.closed.add(interaction)
                    say("Dropped duplicate speechLanguage turn: \"$cleaned\"")
                    return@launch
                }
                if (own.isNullOrEmpty()) say("The phone heard nothing; answering the glasses' words") else say("Heard \"$own\" myself")
                runTurn(l, interaction) { token ->
                    answer(l, interaction, cleaned, visual, turnToken = token)
                }
            }
            return
        }
        // A language the glasses do not hear: their words and their understanding of them are noise, the phone's stand.
        if (l.foreign) {
            val heard = l.recognitionDone
            val mic = l.listening ?: interaction
            val glasses = toolbox(l, m)
            // The question has ended. In a follow-up the glasses keep the microphone open past it, and the phone's
            // recogniser gives its words only at the end of the audio, so it is told the end here.
            ears?.finish()
            scope.launch {
                withTimeoutOrNull(HEARD_WAIT_MS) { heard.await() }
                if (link !== l || interaction in l.closed || interaction in l.preempted) return@launch
                val text = l.words[mic]?.joinToString(" ")?.trim().orEmpty()
                val language = l.locale.getDisplayLanguage(Locale.ENGLISH)
                if (text.isEmpty() || isWakeWordOnly(text)) {
                    say("Heard nothing in $language myself for $interaction")
                    val allowRetry = allowUnclearRetry()
                    runTurn(l, interaction) { token ->
                        speakTurn(l, interaction, "", "Tell the wearer you did not catch the question.", listen = allowRetry, turnToken = token)
                    }
                    return@launch
                }
                if (shouldInterceptStop(l, interaction, text)) {
                    handleLocalStop(l, interaction, text)
                    return@launch
                }
                say("Heard \"$text\" myself, in $language")
                // Duplicate debounce runs inside dispatch() once so it doesn't self-drop.
                dispatch(l, interaction, text, "", null, visual, body, glasses)
            }
            return
        }
        if (doneWithoutModel(intent)) return
        dispatch(l, interaction, transcript, intent, slots, visual, body, toolbox(l, m))
    }

    /** An intent the glasses or the phone carry out themselves, with nothing for the model to answer: true when [intent] is one. */
    private fun doneWithoutModel(intent: String): Boolean {
        when (intent) {
            // The glasses fulfil this one themselves, by switching the session to Live AI; an answer would talk over it.
            "IN:START_LIVE_AI" -> say("Live AI asked for; the glasses start it themselves")
            // "Hey Meta" and nothing after it: the glasses close the turn at once.
            "IN:WAKE_WORD" -> Unit
            // Meta's server answers these with an action Visor cannot write; the phone starts and stops it itself.
            "IN:START_CONVERSATION_FOCUS", "IN:STOP_CONVERSATION_FOCUS", "IN:PAUSE_CONVERSATION_FOCUS", "IN:RESUME_CONVERSATION_FOCUS" -> {
                say("Conversation focus: $intent")
                when (intent) {
                    "IN:START_CONVERSATION_FOCUS" -> hearing.start(null)
                    "IN:RESUME_CONVERSATION_FOCUS" -> hearing.resume()
                    else -> hearing.stop()
                }
            }
            // The same for a group conversation: the glasses' group app (svc28 app 47) finds or opens the group itself.
            "IN:START_GROUP_CONVERSATION", "IN:JOIN_GROUP_CONVERSATION", "IN:LEAVE_GROUP_CONVERSATION" -> {
                val type = if (intent == "IN:LEAVE_GROUP_CONVERSATION") SnApp.MT_STOP_APP else SnApp.MT_START_APP
                connection.submit { it.sendOnService(SVC_STATUS, type, SnApp.app(APP_GROUP_CONVERSATIONS)) }
                say("Group conversation: $intent")
            }
            else -> return false
        }
        return true
    }

    /** A question in words: a dictated reply, a reply asked for, a media control done on the phone, or an answer. */
    private fun dispatch(
        l: Link, interaction: String, transcript: String, intent: String, slots: Any?, visual: Visual, body: ByteArray, glasses: GlassesToolbox?,
    ) {
        val waiting = awaitingReply?.takeIf { System.currentTimeMillis() < it.until }
        val cleaned = withoutWakeWord(transcript)
        when {
            // The glasses' own words for giving up.
            waiting != null && intent in CANCEL_INTENTS -> {
                awaitingReply = null
                say("Reply to ${waiting.conversation.sender} cancelled ($intent)")
            }
            // The message itself, as the glasses heard it: their content slot, else the whole utterance.
            waiting != null -> runTurn(l, interaction) { token ->
                sendReply(l, interaction, transcript, waiting.conversation, slot(slots, "SL:CONTENT_EXACT").ifEmpty { transcript }, token)
            }
            shouldInterceptStop(l, interaction, transcript) -> handleLocalStop(l, interaction, transcript)
            shouldStartLiveAi(transcript) -> handleLiveAiVoiceTrigger(l, interaction, transcript)
            intent == "IN:REPLY_MESSAGE" -> runTurn(l, interaction) { token ->
                replyRequested(l, interaction, transcript, slot(slots, "SL:CONTENT_EXACT"), token)
            }
            // A device action the glasses understood: they run it, and the model answers only if they do not.
            display() && intent in DEVICE_INTENTS -> runTurn(l, interaction) { token ->
                if (!handOver(l, interaction, transcript, body, intent, token)) {
                    answer(l, interaction, cleaned.ifEmpty { transcript }, visual, glasses, turnToken = token)
                }
            }
            // Left to the server by the glasses: the phone's player does them at once.
            intent in MEDIA_CONTROLS -> runTurn(l, interaction) { token ->
                mediaControl(l, interaction, transcript, MEDIA_CONTROLS.getValue(intent), token)
            }
            isDuplicateTurn(cleaned) -> {
                l.closed.add(interaction)
                say("Dropped duplicate request: \"$cleaned\"")
            }
            else -> {
                val query = cleaned.ifEmpty { transcript }
                // A question that names an app goes to the app, not the model. A partner turn keeps Meta's own flow.
                val claim = if (interaction in l.partnerTurns) null else apps.claim(query)
                if (claim != null) runTurn(l, interaction) { token -> appAnswer(l, interaction, query, intent, claim, token) }
                else runTurn(l, interaction) { token -> answer(l, interaction, query, visual, glasses, turnToken = token) }
            }
        }
    }

    /** [claim]'s app answers the question, in the glasses' voice; when it does not in time, the wearer hears so. */
    private suspend fun appAnswer(
        l: Link, interaction: String, transcript: String, intent: String, claim: AppClaim, turnToken: Long = turnSeq.get(),
    ) {
        if (!awaitPartnerWake(l, interaction) || interaction in l.preempted || turnSeq.get() != turnToken) return
        val started = System.currentTimeMillis()
        record(TurnRecord(interaction, started, transcript))
        say("${claim.app} answers $interaction")
        setPhase(l, AssistantPhase.THINKING)
        val waiting = scope.launch { holdOn(l, interaction, turnToken) }.also { registerHoldOn(turnToken, it) }
        val budget = (processingTimeoutS() ?: FACTORY_PROCESSING_S) * 1000 - DELIVERY_MS
        val reply = try {
            isToolInFlight = true
            toolInFlightAtMs = System.currentTimeMillis()
            apps.answer(claim, interaction, transcript, intent, budget)
        } catch (e: CancellationException) {
            cancelHoldOn(turnToken)
            throw e
        } catch (e: Exception) {
            say("${claim.app} failed to answer: ${e.message}")
            null
        } finally {
            if (turnSeq.get() == turnToken) {
                isToolInFlight = false
                toolInFlightAtMs = 0L
            }
        }
        if (reply == null) {
            cancelHoldOn(turnToken)
            update(interaction) { it.copy(problem = "${claim.app} did not answer") }
            return speakTurn(l, interaction, transcript, "Tell the wearer that the app ${claim.app} did not answer.", listen = false, turnToken = turnToken)
        }
        val answered = listOf(ToolAction(claim.app, "answered", true))
        update(interaction) { it.copy(answer = reply.text, modelMs = System.currentTimeMillis() - started, actions = answered) }
        if (l.simplified) cancelHoldOn(turnToken)
        try {
            val sentMs = deliver(l, interaction, transcript, reply.text, listen = reply.listen, diaryTurnId = interaction, turnToken = turnToken)
            l.answered.add(interaction)
            update(interaction) { it.copy(sentMs = sentMs) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            say("${claim.app}'s answer did not reach the glasses: ${error.message}")
            update(interaction) { it.copy(problem = error.why()) }
        } finally {
            cancelHoldOn(turnToken)
            if (turnSeq.get() == turnToken) setPhase(l, AssistantPhase.LISTENING)
        }
    }

    /** The Display's own tools for this turn, as Meta's server names them (ev57 field 54). */
    private fun toolbox(l: Link, m: Map<Int, Any?>): GlassesToolbox? {
        if (!display()) return null
        val advertised = (m[54] as? List<*>).orEmpty().flatMap { server -> (server.asStruct()[2] as? List<*>).orEmpty().map { it.asText() } }
        return glassesToolbox(advertised, { full, input -> glassesCall(l, full, input) }, { names -> describeTools(l, names) })
    }

    /**
     * The glasses' own descriptions of [names] (MCP tools/list over ev311), for tools Visor does not know, such as a
     * web app's: asked once a link and kept, and not again for a minute after an ask they did not answer.
     */
    private suspend fun describeTools(l: Link, names: List<String>): Map<String, ToolDescription> {
        fun known() = names.mapNotNull { n -> (l.described[n] ?: l.described[n.substringAfterLast('.')])?.let { n to it } }.toMap()
        if (names.all { n -> l.described.containsKey(n) || l.described.containsKey(n.substringAfterLast('.')) }) return known()
        if (System.currentTimeMillis() < l.describeAgainAt) return known()
        val json = mcp(l, "tools/list", JSONObject(), DESCRIBE_WAIT_MS)
        val found = json?.let(::toolDescriptions).orEmpty()
        if (found.isEmpty()) {
            l.describeAgainAt = System.currentTimeMillis() + DESCRIBE_RETRY_MS
            say("The glasses did not describe their tools ${names.joinToString()}")
        } else {
            l.described.putAll(found)
            say("The glasses described ${found.size} tools")
        }
        return known()
    }

    // --- replying ------------------------------------------------------------

    private suspend fun replyRequested(
        l: Link, interaction: String, transcript: String, content: String, turnToken: Long = turnSeq.get(),
    ) {
        val conversation = messaging?.lastAnnounced()
        if (conversation != null && content.isNotEmpty()) return sendReply(l, interaction, transcript, conversation, content, turnToken)
        record(TurnRecord(interaction, System.currentTimeMillis(), transcript))
        if (conversation == null) return speakTurn(l, interaction, transcript, "Tell the wearer there is no message to reply to.", listen = false, turnToken = turnToken)
        awaitingReply = AwaitingReply(conversation, System.currentTimeMillis() + REPLY_WAIT_MS)
        say("Asking what to reply to ${conversation.sender} on ${conversation.app}")
        speakTurn(l, interaction, transcript, "Ask the wearer what they want to reply to ${conversation.sender}.", listen = true, turnToken = turnToken)
    }

    private suspend fun sendReply(
        l: Link, interaction: String, transcript: String, conversation: Conversation, text: String, turnToken: Long = turnSeq.get(),
    ) {
        awaitingReply = null
        record(TurnRecord(interaction, System.currentTimeMillis(), transcript))
        val messenger = messaging
        val why = if (messenger == null) "the notification listener is not running" else messenger.reply(conversation, text)
        say(if (why == null) "Replied to ${conversation.sender} on ${conversation.app}: \"$text\"" else "Could not reply to ${conversation.sender}: $why")
        speakTurn(
            l, interaction, transcript,
            if (why == null) "Tell the wearer the reply to ${conversation.sender} was sent." else "Tell the wearer the reply to ${conversation.sender} could not be sent.",
            listen = (why == null),
            turnToken = turnToken,
        )
    }

    private suspend fun mediaControl(
        l: Link, interaction: String, transcript: String, control: MediaControl, turnToken: Long = turnSeq.get(),
    ) {
        val done = phone.control(control)
        record(TurnRecord(interaction, System.currentTimeMillis(), transcript, actions = listOf(control.action(done))))
        say(if (done.failure == null) "${control.what}: done in ${done.app.ifEmpty { "the phone's player" }}" else "${control.what} did not work: ${done.failure}")
        speakTurn(
            l, interaction, transcript,
            if (done.failure == null) "Tell the wearer in two or three words that ${control.done}."
            else "Tell the wearer briefly that it did not work: ${done.failure}.",
            listen = (done.failure == null),
            turnToken = turnToken,
        )
    }

    /**
     * A tool call on the glasses: ev311 {1 jsonContent} with a JSON-RPC id, answered by ev312 with the same id. Only
     * while the turn is open, which is while the model is asked.
     */
    private suspend fun glassesCall(l: Link, full: String, input: JSONObject): ToolResult {
        if (l.m0 == null) return ToolResult("the glasses are not connected", true)
        val json = mcp(l, "tools/call", JSONObject().put("name", full).put("arguments", input), MCP_WAIT_MS)
        // R2_PHOTO_TIMEOUT_TAG
        say(if (json == null) "The glasses did not answer $full (pending=${pending != null}, link=${link != null})" else "The glasses answered $full")
        return json?.let(::glassesResult) ?: ToolResult("no answer from the glasses", true)
    }

    // One JSON-RPC request to the glasses' MCP runtime (ev311), and its answer (ev312) with the same id, or null.
    private suspend fun mcp(l: Link, method: String, params: JSONObject, waitMs: Long): String? {
        val m0 = l.m0 ?: return null
        val id = l.callIds.getAndIncrement().toString()
        val reply = CompletableDeferred<String>()
        l.calls[id] = reply
        try {
            val request = JSONObject().put("jsonrpc", "2.0").put("id", id.toInt()).put("method", method).put("params", params)
            sendNetEvent(l, m0, netEvent(EV_MCP_REQUEST, ThriftWriter().str(1, request.toString()).done()))
            return withTimeoutOrNull(waitMs) { reply.await() }
        } finally {
            l.calls.remove(id)
        }
    }

    /**
     * A device intent the glasses understood, handed back as ev380 {1 requestId, 2 interactionId, 3 intent}, the intent
     * as they sent it. True when they ran it and the wearer hears it done; false leaves the turn to the model.
     */
    private suspend fun handOver(
        l: Link, interaction: String, transcript: String, body: ByteArray, intent: String, turnToken: Long = turnSeq.get(),
    ): Boolean {
        val m0 = l.m0 ?: return false
        val raw = Thrift.rawStruct(body, 55) ?: return false
        val requestId = UUID.randomUUID().toString()
        val answer = CompletableDeferred<Pair<Boolean, String>>()
        l.handovers[requestId] = answer
        val (done, message) = try {
            sendNetEvent(l, m0, netEvent(EV_REMOTE_INTENT_REQUEST, ThriftWriter().str(1, requestId).str(2, interaction).struct(3, raw).done()))
            withTimeoutOrNull(INTENT_WAIT_MS) { answer.await() } ?: (false to "no answer")
        } finally {
            l.handovers.remove(requestId)
        }
        say("Glasses intent $intent handed back: ${if (done) "done" else "not done"} ($message)")
        if (!done) return false
        if (diary.turn(interaction) == null) record(TurnRecord(interaction, System.currentTimeMillis(), transcript))
        speakTurn(l, interaction, transcript, "Tell the wearer in two or three words that it is done.", turnToken = turnToken)
        return true
    }

    /** Speak, as this interaction's answer, a sentence the model writes from [what] in the glasses' language. */
    private suspend fun speakTurn(
        l: Link, interaction: String, transcript: String, what: String, listen: Boolean = true, turnToken: Long = turnSeq.get(),
    ) {
        if (!awaitPartnerWake(l, interaction) || interaction in l.preempted || turnSeq.get() != turnToken) {
            return update(interaction) { it.copy(problem = if (interaction in l.preempted) PREEMPTED_NOTE else "the glasses closed this question") }
        }
        setPhase(l, AssistantPhase.THINKING)
        try {
            val text = brain.phrase(what, spoken(l))
            update(interaction) { it.copy(answer = text) }
            deliver(l, interaction, transcript, text, listen = listen, diaryTurnId = interaction, turnToken = turnToken)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            say("Could not answer: ${error.message}")
            update(interaction) { it.copy(problem = error.why()) }
        } finally {
            if (turnSeq.get() == turnToken) setPhase(l, AssistantPhase.LISTENING)
        }
    }

    // --- answering -----------------------------------------------------------

    /** [turn] is the diary's turn for it: the interaction's own, or the app's for a question typed there. */
    private suspend fun answer(
        l: Link, interaction: String, transcript: String, visual: Visual, glasses: GlassesToolbox? = null, turn: String = interaction,
        audio: ByteArray? = null, fallbackTranscript: String = "", turnToken: Long = turnSeq.get(),
    ) {
        if (!awaitPartnerWake(l, interaction) || interaction in l.preempted || turnSeq.get() != turnToken) return
        val started = System.currentTimeMillis()
        if (turn == interaction) record(TurnRecord(interaction, started, transcript))
        if (audio != null) keepAudio(turn, audio)
        if (interaction in l.partnerTurns) {
            try {
                val words = transcript.ifEmpty { fallbackTranscript }
                preamble(l, interaction, words, words)
                say("3p: sent final transcription for $interaction")
            } catch (error: Exception) {
                l.partnerSession(interaction)?.let(l::end)
                say("Could not finish the 3p question: ${error.message}")
                update(turn) { it.copy(problem = error.why()) }
                return
            }
        }
        setPhase(l, AssistantPhase.THINKING)
        var problem = ""
        // During the Live every question comes with the picture: the wearer is showing it.
        val live = if (store.config.value.vision) runCatching { liveFrame() }.getOrNull()?.let { toModelJpeg(it, maxSide = 1280, quality = 85) } else null
        if (live != null) say("Answering with the Live view's picture")
        val partner = interaction in l.partnerTurns
        val rawCommandText = transcript.ifBlank { fallbackTranscript }
        val normalizedCmd = withoutWakeWord(rawCommandText)
        val bareRaw = rawCommandText.trim().trimEnd('.', '!', '?', '~', ',', '…', '。', '！', '？').trim()
        val bareNorm = normalizedCmd.trim().trimEnd('.', '!', '?', '~', ',', '…', '。', '！', '？').trim()
        val standaloneWakes = setOf("에메타", "에미터", "헤이미터", "헤이 미터", "매매타", "매매타 베타", "해임했다", "혜미타", "메타야", "메타", "헬멧타", "헬멧 타", "헬메타", "헬메 타", "해미타", "해미 타", "헤미타", "헤미 타", "해메타", "헤메타", "해이타", "헤이타", "애미타", "애미 타", "에미타", "에미 타", "헤비타", "헤비 타", "해비타", "해비 타", "헤비메탈", "헤비 메탈", "1m", "100m")
        if (bareRaw in standaloneWakes || bareNorm in standaloneWakes) {
            cancelHoldOn(turnToken)
            say("0-token dropped standalone misheard wake: \"$rawCommandText\"")
            if (turnSeq.get() == turnToken) setPhase(l, AssistantPhase.LISTENING)
            return
        }
        val directCamera = matchCameraKeyword(rawCommandText, spoken(l))
            ?: matchCameraKeyword(withoutCustomWake(rawCommandText), spoken(l))
            ?: matchCameraKeyword(normalizedCmd, spoken(l))
        val alwaysPhoto = store.config.value.alwaysPhoto
        val isPhotoMemoBlocked = Regex(
            """(?:(?:저장|메모|기록)\s*(?:했니|했어|했냐|했나|했는지|한\s*거야|한\s*건가|됐니|됐어|됐나|됐는지|할\s*수\s*있|되니|되나|돼요|하지\s*마|하지\s*말|안\s*해|안\s*하|말고|마세요|마라|필요\s*없|하는\s*법|방법|기능|어떻게)|""" +
                """(?:저장|메모|기록)(?:해|하)?\s*(?:달라고\s*(?:하|그럴|하면|그러면)|하면|할\s*때|할때|하는\s*거지|하라고\s*하면)|""" +
                """(?:왜|어떻게|어디에?|언제)\s*(?:자꾸\s*|계속\s*|자동으로\s*)?(?:사진|메모|저장|기록|찍)|""" +
                """찍지\s*(?:마|말)|사진\s*(?:말고|없이|빼고|안\s*찍|넣지\s*마|첨부하지\s*마)|(?:메모|텍스트|글|내용)만\s*저장)""",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(rawCommandText)
        val hasVisualMemoTarget = Regex(
            """(?:찍어(?:서)?|찍고|촬영\s*(?:해|해서|하고)|사진(?:도|이랑|과|으로|을|까지)?\s*(?:같이|함께|찍|저장|첨부|넣어|메모)|화면\s*(?:속|에|내용|캡처)|보이는\s*(?:거|것|내용|글|화면)|보고\s*있는|앞에\s*(?:있는|보이는)|눈앞|영수증|명함|간판|메뉴판|문서|라벨|표지판)""",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(rawCommandText)
        val hasMemoSaveCommand = Regex(
            """(?:저장\s*(?:해\s*(?:줘|줘요|줘라|주세요|달라(?:고)?|라|놔|둬|놓아|주라|줄래(?:요)?|주실래(?:요)?|주시겠|주겠|줄\s*수\s*있)|해줘|해주세요|해라|해놔|해둬|좀\s*해|부탁)|""" +
                """메모\s*(?:해\s*(?:줘|줘요|줘라|주세요|달라(?:고)?|라|놔|둬|놓아|주라|줄래(?:요)?|주실래(?:요)?|주시겠|주겠|줄\s*수\s*있)|해줘|해주세요|해라|해놔|해둬|좀\s*해|부탁)|""" +
                """(?:메모|노트|oci|오씨아이)(?:에|로|으로)?\s*(?:저장|기록|적어|남겨)\s*(?:해\s*(?:줘|줘요|줘라|주세요|달라(?:고)?|라|놔|둬|줄래(?:요)?|주실래(?:요)?|주시겠|주겠|줄\s*수\s*있)|해줘|해주세요|줘|줘요|줘라|주세요|달라(?:고)?|놔|둬|놓아|라|주라|줄래(?:요)?|주실래(?:요)?|주시겠|주겠|줄\s*수\s*있|좀|부탁)|""" +
                """기록\s*(?:해\s*(?:줘|줘요|줘라|주세요|달라(?:고)?|라|놔|둬|줄래(?:요)?|주실래(?:요)?|주시겠|주겠|줄\s*수\s*있)|해줘|해주세요|해라|남겨\s*(?:줘|줘요|둬|놔|주세요|줄래(?:요)?)|좀\s*해|부탁)|""" +
                """(?:적어|남겨)\s*(?:줘|줘요|줘라|주세요|둬|놔|놓아|달라(?:고)?|라|주라|줄래(?:요)?|주실래(?:요)?|주시겠|주겠|줄\s*수\s*있)|""" +
                """(?:메모|기록|저장)\s*(?:해|좀)[.!~\s]*$)""",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(rawCommandText)
        val isPhotoMemoAsk = directCamera == null && store.config.value.vision &&
            !isPhotoMemoBlocked && hasVisualMemoTarget && hasMemoSaveCommand
        val visualQuestion = directCamera == null && (live != null || isPhotoMemoAsk || (store.config.value.vision &&
            (alwaysPhoto || visual.glassesCaptured || visual.glassesWantImage || KoreanTurnPolicy.isKoreanVisualRequest(rawCommandText) || isVisualAnalysisRequest(rawCommandText) || (!partner && audio == null && soundsVisual(transcript)))))
        var usedWifiStill = false
        val waiting = scope.launch { holdOn(l, interaction, turnToken) }.also { registerHoldOn(turnToken, it) }
        val image = live ?: if (visualQuestion) {
            try {
                photo(l, interaction, visual)
            } catch (cancel: CancellationException) {
                cancelHoldOn(turnToken)
                throw cancel
            }
        } else null
        if (image != null) keepPhoto(turn, image)
        fun checkCameraTurn(needsCamera: Boolean = true) {
            check(!needsCamera || store.config.value.vision) { "camera use is disabled" }
            check(link === l && interaction !in l.closed && (!partner || l.partnerCanAnswer(interaction))) { "the glasses closed this question" }
        }
        val capturePhoto: (suspend () -> ByteArray?)? = if ((partner || audio != null) && store.config.value.vision && !visualQuestion) {
            {
                check(store.config.value.vision) { "camera use is disabled" }
                check(turnSeq.get() == turnToken && interaction !in l.preempted) { "the glasses closed this question" }
                photo(l, interaction, visual).also { captured ->
                    check(turnSeq.get() == turnToken && interaction !in l.preempted) { "the glasses closed this question" }
                    if (captured != null) keepPhoto(turn, captured)
                }
            }
        } else null
        val cameraForTurn: (suspend (CameraAction) -> Boolean)? = if (directCamera != null || (partner && !visualQuestion)) {
            { action ->
                checkCameraTurn(action != CameraAction.STOP_RECORDING)
                // Once sent, what the glasses did is the result, even if they closed the turn meanwhile.
                cameraAction(action)
            }
        } else null
        // The glasses' OCR of the photo they took comes just after the question; a model without vision has only this.
        val read = if (visual.glassesCaptured) {
            try {
                if (image != null) l.ocrOf(interaction).takeIf { it.isCompleted }?.await()
                else withTimeoutOrNull(OCR_WAIT_MS) { l.ocrOf(interaction).await() }
            } catch (cancel: CancellationException) {
                cancelHoldOn(turnToken)
                throw cancel
            }
        } else null
        val note = listOfNotNull(
            (if (alwaysPhoto && !visual.glassesCaptured && !visual.glassesWantImage) {
                "A photo from the glasses was requested with this question, but it did not arrive; mention that only if the question needs what the wearer sees."
            } else if (l.onFrameKillswitch[interaction] == true) {
                // Otherwise the wearer never learns where the switch is (#180).
                "The wearer seems to ask about what they see, but the photo from the glasses did not arrive. The glasses have a camera killswitch on that may block it: say so briefly, and that it can be turned off in Visor, under Settings, Advanced, Feature flags."
            } else {
                "The wearer seems to ask about what they see, but the photo from the glasses did not arrive; say so briefly."
            }).takeIf { visualQuestion && image == null && read.isNullOrBlank() },
            read?.takeIf { it.isNotBlank() }?.let { "The glasses' OCR read this text in what the wearer sees, line by line, with errors: ${it.take(MAX_OCR)}" },
            "The phone heard this question, wake word and all: its first words may be ${customWakePhrase?.let { "\"Hey Meta\" or \"$it\"" } ?: "\"Hey Meta\""} misheard, even as a number. Leave them out."
                .takeIf { l.foreign && audio == null },
        ).joinToString(" ")
        // The phrase server takes the question when woken by its phrase, the enrolled custom phrase (#100),
        // or the optional Korean OCI prefix when phraseConfig is configured.
        val (ociMatched, routedQuestion) = routeOciPrefix(withoutWakeWord(transcript))
        val fallbackOciMatched = !ociMatched && transcript.isBlank() && fallbackTranscript.isNotBlank() &&
            routeOciPrefix(withoutWakeWord(fallbackTranscript)).first
        val byPhrase = store.config.value.phraseConfig != null &&
            (l.byPhrase.containsKey(interaction) || customStart?.containsMatchIn(transcript.trim()) == true || ociMatched || fallbackOciMatched)
        if (ociMatched || fallbackOciMatched) say("Korean OCI prefix matched: routing to ${store.config.value.phraseBaseUrl}")
        else if (byPhrase && !l.byPhrase.containsKey(interaction)) say("The question starts with \"$customWakePhrase\": it goes to ${store.config.value.phraseBaseUrl}")
        val missingRequiredPhoto = visualQuestion && image == null &&
            read.isNullOrBlank() &&
            !(alwaysPhoto && !visual.glassesCaptured &&
                !visual.glassesWantImage)
        var specTts: SpeculativeTtsPipeline? = null
        var specTtftMs = -1L
        val reply = if (missingRequiredPhoto) {
            val ks = l.onFrameKillswitch[interaction] == true
            say("0-token local reply: missing photo (ks=$ks)")
            val msg = if (spoken(l).language == "ko") {
                if (ks) {
                    "안경 카메라 차단 설정이 켜져 있어 사진을 받지 못했습니다. " +
                        "Visor 설정의 고급 기능 플래그에서 꺼 주세요."
                } else {
                    "안경에서 사진이 넘어오지 않아 확인할 수 없습니다. " +
                        "배터리나 연결 상태를 확인한 뒤 다시 시도해 주세요."
                }
            } else {
                if (ks) {
                    "The glasses camera killswitch may block photos. " +
                        "Turn it off in Visor Settings > Advanced > Feature flags."
                } else {
                    "No photo arrived from the glasses, so I cannot see " +
                        "what is in front of you. Please try again."
                }
            }
            Reply(msg)
        } else try {
            // The glasses give up after their processing timeout; speech and streaming need the last seconds of it.
            val budget = (processingTimeoutS() ?: FACTORY_PROCESSING_S) * 1000 - DELIVERY_MS
            val left = (budget - (System.currentTimeMillis() - started)).coerceIn(MIN_MODEL_MS, TURN_MAX_WAIT_MS)
            isToolInFlight = true
            toolInFlightAtMs = System.currentTimeMillis()
            val cfgTurn = store.config.value
            val writtenTurn = l.typedOf.containsKey(interaction) || interaction in l.written
            val sameLangTurn = spoken(l).language == l.glassesLocale.language
            val ownVoiceTurn = cfgTurn.tts == TtsPath.GLASSES && !l.foreign && cfgTurn.speechLanguage.isEmpty() && sameLangTurn
            val useSpecTts = !writtenTurn && !ownVoiceTurn && (cfgTurn.tts == TtsPath.LOCAL || cfgTurn.tts == TtsPath.EDGE)
            val earlyTranscript = transcript.ifBlank { fallbackTranscript }
            val earlyTarget = if (useSpecTts && interaction !in l.partnerTurns && l.m0 != null && l.s0 != null) {
                EarlyStreamTarget(
                    l = l,
                    interaction = interaction,
                    transcript = earlyTranscript,
                    diaryTurnId = turn,
                    turnToken = turnToken,
                    turnStartedAtMs = started,
                    complete = !l.sessionTurn,
                )
            } else null
            val pf = pendingToolFallback?.takeIf { System.currentTimeMillis() < it.expiresAtMs }
            if (pf != null) pendingToolFallback = null
            val activeFallback = pf?.takeIf { TOOL_FALLBACK_YES.matches(bareNorm) }
            val fallbackForcedTool = activeFallback?.fallbackTool
            val fallbackRejected = pf != null && activeFallback == null && TOOL_FALLBACK_NO.matches(bareNorm)
            val queryForBrain = activeFallback?.originalQuery ?: routedQuestion
            if (activeFallback != null) say("Tool fallback confirmed: ${activeFallback.failedTool} -> ${activeFallback.fallbackTool} for \"$queryForBrain\"")
            else if (fallbackRejected) say("Tool fallback declined by \"$bareNorm\"")
            val specEnabled = useSpecTts && !fallbackRejected && !usedWifiStill && link === l
            if (specEnabled) specTts = SpeculativeTtsPipeline(cfgTurn, spoken(l), earlyTarget = earlyTarget)
            val effectiveLeft = when {
                usedWifiStill -> maxOf(left, 22_000L)
                capturePhoto != null -> maxOf(left, 32_000L)
                else -> left
            }
            if (fallbackRejected) {
                Reply(if (spoken(l).language == "ko") "알겠어요." else "Okay.", ends = true)
            } else {
                withTimeout(effectiveLeft) {
                    brain.answer(
                        queryForBrain, spoken(l), pastOf(turn), image, note, glasses = glasses,
                        canEnd = interaction !in l.partnerTurns, capturePhoto = capturePhoto, cameraAction = cameraForTurn,
                        audio = if (fallbackForcedTool != null) null else audio,
                        fallbackQuestion = if (fallbackForcedTool != null) "" else withoutWakeWord(fallbackTranscript),
                        byPhrase = byPhrase,
                        budgetMs = (effectiveLeft - 400L).coerceAtLeast(if (image != null || usedWifiStill) 18_000L else if (capturePhoto != null) 28_000L else 4_500L),
                        onTextDelta = if (specEnabled) { delta ->
                            if (specTtftMs < 0L) specTtftMs = System.currentTimeMillis() - started
                            specTts?.onDelta(delta)
                        } else null,
                        onStreamReset = if (specEnabled) { ->
                            if (specTts?.hasOpenedStream != true) specTtftMs = -1L
                            specTts?.reset()
                        } else null,
                        forcedTool = fallbackForcedTool,
                    )
                }
            }
        } catch (timeout: TimeoutCancellationException) {
            val waited = System.currentTimeMillis() - started
            say("Model timed out after $waited ms (withTimeout)")
            problem = "no answer in ${waited / 1000} s"
            Reply(if (spoken(l).language == "ko") "응답이 늦어지고 있어요. 다시 말씀해 주세요." else fallback(spoken(l)))
        } catch (cancel: CancellationException) {
            withContext(NonCancellable) { specTts?.abortAndJoin(preempted = true) }
            cancelHoldOn(turnToken)
            throw cancel
        } catch (error: Exception) {
            problem = error.why() + lanHint(error)
            val blockedByPolicy = problem.contains("PROHIBITED_CONTENT", ignoreCase = true) ||
                problem.contains("SAFETY", ignoreCase = true) ||
                problem.contains("BLOCKLIST", ignoreCase = true)
            val replyText = if (blockedByPolicy && spoken(l).language == "ko") {
                "안전 정책상 답변하기 어려운 내용이에요."
            } else {
                fallback(spoken(l))
            }
            Reply(replyText)
        } finally {
            if (turnSeq.get() == turnToken) {
                isToolInFlight = false
                toolInFlightAtMs = 0L
            }
        }
        if (problem.isEmpty() && reply.fallback != null) {
            pendingToolFallback = PendingToolFallback(
                reply.fallback.originalQuery,
                reply.fallback.failedTool,
                reply.fallback.fallbackTool,
                System.currentTimeMillis() + TOOL_FALLBACK_WINDOW_MS,
            )
            say("Tool fallback awaiting confirmation: ${reply.fallback.failedTool} -> ${reply.fallback.fallbackTool}")
        }
        val text = reply.text
        val diaryText = text.ifEmpty { reply.actions.asAnswer() }
        val shownQuestion = transcript.ifBlank { fallbackTranscript }
        if (audio != null && shownQuestion.isBlank() && !reply.heardAudio && problem.isEmpty()) {
            say("This model refused audio; answered from the transcript")
        }
        // Without simplified forwarding the VARM follows the audio, and the glasses keep waiting for it until then.
        if (l.simplified && interaction !in l.partnerTurns) cancelHoldOn(turnToken)
        val modelMs = System.currentTimeMillis() - started
        if (problem.isNotEmpty()) say("The model did not answer: $problem")
        else say("Model answered in $modelMs ms (${text.length} chars, audio=${reply.heardAudio}, actions=${reply.actions.size})")
        val linkLostToWifiStill = usedWifiStill &&
            turnSeq.get() == turnToken &&
            interaction !in l.preempted &&
            (link !== l || interaction in l.closed || (interaction in l.partnerTurns && !l.partnerCanAnswer(interaction)))
        if (!linkLostToWifiStill && (
                interaction in l.closed || interaction in l.preempted || turnSeq.get() != turnToken ||
                    (interaction in l.partnerTurns && (link !== l || !l.partnerCanAnswer(interaction)))
                )
        ) {
            specTts?.abortAndJoin(preempted = true)
            cancelHoldOn(turnToken)
            say("The glasses closed or preempted this turn before the answer was ready (${modelMs / 1000} s); not sending it")
            // A turn whose every action worked and that has nothing to say lost nothing to the close.
            val done = text.isEmpty() && problem.isEmpty() && reply.actions.isNotEmpty() && reply.actions.all { it.ok }
            update(turn) { it.copy(question = shownQuestion.ifEmpty { it.question }, answer = diaryText, problem = if (done) "" else ANSWER_TOO_LATE, modelMs = modelMs, remembered = reply.remembered, actions = reply.actions) }
            if (turnSeq.get() == turnToken) setPhase(l, AssistantPhase.LISTENING)
            return
        }
        update(turn) { it.copy(question = shownQuestion.ifEmpty { it.question }, answer = diaryText, problem = problem, modelMs = modelMs, remembered = reply.remembered, actions = reply.actions) }
        // Rule 10: do not reopen automatic follow-up listening right after an error.
        val unclearErr = problem.contains("no question was heard", ignoreCase = true) ||
            problem.contains("empty answer", ignoreCase = true)
        val unclearReply = problem.isEmpty() && isUnclearReprompt(text)
        val shouldListen = when {
            reply.ends -> false
            unclearErr || unclearReply -> allowUnclearRetry()
            problem.isEmpty() -> { consecutiveUnclear.set(0); true }
            else -> false
        }
        if (!shouldListen && problem.isEmpty()) say("The model ended the conversation: the glasses stop listening after this answer")
        // Every tool did what was asked and that is the answer, such as music that now plays: the turn ends without a word.
        val quiet = store.config.value.quietAfterActions && !(specTts?.hasOpenedStream == true) && problem.isEmpty() && (!l.sessionTurn || interaction in l.partnerTurns) &&
            reply.actions.isNotEmpty() && reply.actions.all { it.ok } && !ASKS.containsMatchIn(text)
        try {
            val activeSpec = specTts?.takeIf { !quiet && !linkLostToWifiStill && problem.isEmpty() && text.isNotBlank() }
            if (activeSpec == null) specTts?.abortAndJoin(preempted = false)
            val deliverStartMs = System.currentTimeMillis()
            val sentMs = if (linkLostToWifiStill) {
                withTimeoutOrNull(12_000L) {
                    while (turnSeq.get() == turnToken && connection.state.value.link != LinkState.READY) {
                        delay(150L)
                    }
                }
                delay(350L)
                if (!quiet && text.isNotBlank() && turnSeq.get() == turnToken) {
                    val speakStart = System.currentTimeMillis()
                    say("Delivering answer via Bluetooth audio after Wi-Fi still import (${text.length} chars)")
                    speakCueMessage(text)
                    System.currentTimeMillis() - speakStart
                } else {
                    0L
                }
            } else if (quiet) {
                speakOnGlasses(l, interaction, shownQuestion, "", listen = shouldListen, turnToken = turnToken)
                0L
            } else {
                deliver(
                    l, interaction, shownQuestion, text, listen = shouldListen,
                    heardAudio = reply.heardAudio, diaryTurnId = turn, turnToken = turnToken,
                    speculativeTts = activeSpec, turnStartedAtMs = started, ttftMs = specTtftMs,
                )
            }
            if (problem.isEmpty() && text.isNotBlank()) {
                val totalMs = System.currentTimeMillis() - started
                val deliverMs = System.currentTimeMillis() - deliverStartMs
                say("Turn perf: ttft=${specTtftMs}ms earlyOpen=${activeSpec?.openedAtElapsedMs ?: -1L}ms model=${modelMs}ms deliver=${deliverMs}ms total=${totalMs}ms specChunks=${activeSpec?.queuedChunkCount ?: 0} early=${activeSpec?.hasOpenedStream == true}")
            }
            l.answered.add(interaction)
            l.sessionOf[interaction]?.let { l.answered.add(it) }
            update(turn) { it.copy(sentMs = sentMs) }
            if (problem.isEmpty() && turnSeq.get() == turnToken) {
                warmFallbackPhrasesAsync(spoken(l))
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            specTts?.abortAndJoin(preempted = false)
            val closedBeforePlayback = error.message?.contains("closed this 3p turn before playback", ignoreCase = true) == true
            if (closedBeforePlayback && !quiet && text.isNotBlank() && turnSeq.get() == turnToken && interaction !in l.preempted) {
                say("3p turn closed before playback; delivering answer via Bluetooth audio (${text.length} chars)")
                runCatching { speakCueMessage(text) }.onFailure { fbErr ->
                    say("BT audio fallback after 3p close failed: ${fbErr.message}")
                }
                l.answered.add(interaction)
                l.sessionOf[interaction]?.let { l.answered.add(it) }
                update(turn) { it.copy(problem = "") }
            } else {
                if (turnSeq.get() == turnToken) l.partnerSession(interaction)?.let(l::end)
                say("The answer did not reach the glasses: ${error.message}")
                update(turn) { it.copy(problem = error.why()) }
            }
        } finally {
            if (survivingStillTurnToken == turnToken) survivingStillTurnToken = 0L
            cancelHoldOn(turnToken)
            if (turnSeq.get() == turnToken) {
                val activeLink = link
                if (activeLink != null) setPhase(activeLink, AssistantPhase.LISTENING)
            }
        }
    }

    /**
     * Keep a partner turn open through response generation and TTS; other turns retain their ev392 keepalive.
     */
    private suspend fun holdOn(l: Link, interaction: String, turnToken: Long = turnSeq.get()) {
        val partner = interaction in l.partnerTurns
        var seq = 1
        var partnerSeq = 0
        if (partner) {
            if (ev61PartnerTurns.size > 24) ev61PartnerTurns.clear()
            ev61PartnerTurns.add(interaction)
            say("3p: keeping $interaction open with ev61")
        } else delay(HOLD_ON_MS)
        while (link === l && interaction !in l.closed && interaction !in l.preempted && turnSeq.get() == turnToken) {
            val m0 = l.m0 ?: return
            val keep = if (partner) {
                partnerSeq++
                netEvent(EV_PARTIAL_VOICE_INTERACTION_FULFILLMENT_RESPONSE, ThriftWriter().str(2, interaction).bool(3, false).done())
            } else {
                netEvent(EV_KEEP_AIR_SESSION_ALIVE, ThriftWriter().str(1, "AwaitingResponse").i32(2, 20_000).i32(3, seq++).done())
            }
            // m0 closed or the link gone: nothing is waiting any more.
            if (runCatching { l.mux.send(m0, keep, messageType = MT_NET_EVENT) }.isFailure) return
            if (partner && partnerSeq > 1) say("3p: refreshed ev61 #$partnerSeq for $interaction")
            delay(if (partner) minOf(HOLD_ON_MS, 5_000L) else HOLD_ON_MS)
        }
    }

    /** One Live AI turn: the camera's picture now, the model, and the answer spoken as [sub]. */
    private suspend fun liveAnswer(l: Link, sub: String, question: String, audio: ByteArray? = null) {
        val started = System.currentTimeMillis()
        val session = liveAi.sessionId.ifEmpty { liveAi.interaction }
        val initialQuestion = if (audio != null) "" else question
        record(TurnRecord(sub, started, initialQuestion, source = TurnSource.LIVE_AI, session = session, conversation = "live-$session"))
        if (audio != null) keepAudio(sub, audio)
        val image = runCatching { liveFrame() }.getOrNull()?.let { toModelJpeg(it, maxSide = 1280, quality = 85) }
        if (image != null) keepPhoto(sub, image)
        var problem = ""
        val reply = try {
            brain.answer(initialQuestion, spoken(l), pastOf(sub), image, liveAiNote(), audio = audio, fallbackQuestion = question)
        } catch (error: Exception) {
            problem = error.why() + lanHint(error)
            Reply(fallback(spoken(l)))
        }
        val text = reply.text
        val shownQuestion = if (audio != null && !reply.heardAudio) question else initialQuestion
        update(sub) { it.copy(question = shownQuestion.ifEmpty { it.question }, answer = text, problem = problem, modelMs = System.currentTimeMillis() - started, remembered = reply.remembered, actions = reply.actions) }
        try {
            deliver(l, sub, shownQuestion, text, live = true, heardAudio = reply.heardAudio)
        } catch (error: Exception) {
            say("Live AI: the answer did not reach the glasses: ${error.message}")
            update(sub) { it.copy(problem = error.why()) }
        }
    }

    private suspend fun startLiveModelSession(locale: Locale, onFailed: (String) -> Unit): LiveModelSession? {
        val c = store.config.value
        val chatCfg = c.activeChatConfig
        val liveCfg = c.activeLiveConfig
        val targetLang = translateTargetLang ?: activeTranslateLang.takeIf { _translateMode.value }
        translateTargetLang = null
        if (targetLang != null) {
            val srcTag = normalizeTranslateLangTag(targetLang.ifBlank { c.translateSourceLang })
            val dstTag = normalizeTranslateLangTag(c.translateTargetLang).takeIf { it != "auto" } ?: "ko-KR"
            activeTranslateLang = srcTag 
            _translateMode.value = true
            val myEpoch = translateEpoch.get()
            val freeChatKey = c.freeApiKey.ifBlank { c.backupApiKey }.trim()
            val paidTrProvider = c.translateProvider ?: Provider.GEMINI
            val paidLiveSame = c.liveProvider == paidTrProvider
            val paidTrFallbackKey = (if (paidLiveSame) c.effectiveLiveKey else "").ifBlank {
                if (paidTrProvider == Provider.GEMINI) effectiveGeminiTtsKey(c) else ""
            }
            val paidTrKey = c.translateApiKey.ifBlank { paidTrFallbackKey }.trim()
            val paidTrModel = c.translateModel.ifBlank {
                if (paidLiveSame) c.effectiveLiveModel else ""
            }.ifBlank {
                if (paidTrProvider == Provider.GEMINI) "gemini-4-live-translate" else paidTrProvider.liveDefaultModel
            }
            val paidTrBaseUrl = c.translateBaseUrl.ifBlank { if (paidLiveSame) c.liveBaseUrl else "" }
            val paidTrVoice = c.translateVoice.ifBlank { if (paidLiveSame) c.liveVoice else "" }
            val paidTranslateConfig = c.copy(
                keySwitchMode = KeySwitchMode.MANUAL_PAID,
                liveProvider = paidTrProvider,
                liveApiKey = paidTrKey,
                liveBaseUrl = paidTrBaseUrl,
                baseUrl = if (paidTrProvider == Provider.OPENAI_COMPATIBLE) paidTrBaseUrl else c.baseUrl,
                liveModel = paidTrModel,
                liveVoice = paidTrVoice,
                vision = false,
                webSearch = false,
                liveWebSearch = false,
            )

            val freeTrProvider = c.freeTranslateProvider ?: if (c.autoKeySwitch) paidTrProvider else Provider.GEMINI
            val effFreeLiveProvider = c.freeLiveProvider ?: if (c.autoKeySwitch) c.liveProvider else null
            val freeLiveSame = effFreeLiveProvider == freeTrProvider
            val freeLiveResolvedKey = c.freeLiveApiKey.trim().ifBlank {
                if (effFreeLiveProvider == c.provider) freeChatKey else ""
            }
            val freeTrFallbackKey = (if (freeLiveSame) freeLiveResolvedKey else "").ifBlank {
                if (freeTrProvider == Provider.GEMINI && c.provider == Provider.GEMINI) freeChatKey else ""
            }
            val freeTrKey = c.freeTranslateApiKey.ifBlank { freeTrFallbackKey }.trim()
            val freeTrModel = c.freeTranslateModel.ifBlank {
                if (c.autoKeySwitch) paidTrModel
                else if (freeLiveSame) c.freeLiveModel
                else ""
            }.ifBlank {
                if (freeTrProvider == Provider.GEMINI) "gemini-4-live-translate" else freeTrProvider.liveDefaultModel
            }
            val freeTrBaseUrl = c.freeTranslateBaseUrl.ifBlank {
                if (freeLiveSame) c.freeLiveBaseUrl.ifBlank { if (c.autoKeySwitch) paidTrBaseUrl else "" }
                else if (c.autoKeySwitch) paidTrBaseUrl else ""
            }
            val freeTrVoice = c.freeTranslateVoice.ifBlank {
                if (freeLiveSame) c.freeLiveVoice.ifBlank { if (c.autoKeySwitch) paidTrVoice else "" }
                else if (c.autoKeySwitch) paidTrVoice else ""
            }
            val freeTranslateConfig = c.copy(
                keySwitchMode = KeySwitchMode.MANUAL_FREE,
                apiKey = freeChatKey,
                freeApiKey = freeChatKey,
                baseUrl = if (freeTrProvider == Provider.OPENAI_COMPATIBLE) freeTrBaseUrl else c.freeBaseUrl.ifBlank { c.baseUrl },
                liveProvider = freeTrProvider,
                liveApiKey = freeTrKey,
                liveBaseUrl = freeTrBaseUrl,
                liveModel = freeTrModel,
                liveVoice = freeTrVoice,
                vision = false,
                webSearch = false,
                liveWebSearch = false,
            )

            val trAutoFailover = c.autoKeySwitch &&
                freeTrKey.isNotBlank() &&
                paidTrKey.isNotBlank() &&
                freeTrKey != paidTrKey
            var trFallbackCfg: AssistantConfig? = null
            var trFailoverSlot: String? = null
            var trFailoverPrimary: String? = null
            val translateConfig = when {
                trAutoFailover -> {
                    val slot = "TRANSLATE:${freeTrProvider.name}"
                    val attempt = ApiKeyFailover.translateController.chooseAttempt(slot, freeTrKey, paidTrKey, true)
                    if (attempt.kind == KeyAttemptKind.BACKUP) {
                        say("Translate mode: 무료 한도 소진 중 → 유료 자동 전환 ($paidTrModel)")
                        paidTranslateConfig
                    } else {
                        trFallbackCfg = paidTranslateConfig
                        trFailoverSlot = slot
                        trFailoverPrimary = freeTrKey
                        freeTranslateConfig
                    }
                }
                c.autoKeySwitch -> if (freeTrKey.isNotBlank()) freeTranslateConfig else paidTranslateConfig
                c.isManualFree -> freeTranslateConfig
                else -> paidTranslateConfig
            }
            val chosenProvider = translateConfig.liveProvider ?: Provider.GEMINI
            val translateKey = translateConfig.effectiveLiveKey
            val translateModel = translateConfig.effectiveLiveModel
            if (chosenProvider != Provider.OPENAI_COMPATIBLE && translateKey.isBlank()) {
                if (translateEpoch.get() == myEpoch) {
                    _translateMode.value = false
                    activeTranslateLang = null
                }
                say("Translate mode failed: ${chosenProvider.title} API key is missing")
                playToneCue(LiveAudioPlayout(), intArrayOf(440, 311), isError = true)
                return null
            }
            val srcEn = translateLangEn(srcTag)
            val dstEn = translateLangEn(dstTag)
            val srcKo = translateLangKo(srcTag)
            val dstKo = translateLangKo(dstTag)
            val targetIso = Locale.forLanguageTag(dstTag).language.ifBlank { "ko" }
            val hasLocalTtsPack = LocalTtsManager.firstInstalledPack(context) != null
            val canLocalTtsForTarget = hasLocalTtsPack && targetIso == "ko"
            // P3_OFFLINE_STT_STRICT_GUARD: block silent escalation to Live audio stream when offline STT is unready.
            val srcLocale = Locale.forLanguageTag(srcTag)
            if (srcTag != "auto" && c.translateOfflineStt && SpeechModels.installed.isEmpty()) {
                try {
                    SpeechModels.supports(context, srcLocale)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                }
            }
            val offlineSttReady = SpeechModels.isOnDeviceReady(srcLocale)
            if (srcTag != "auto" && c.translateOfflineStt && !offlineSttReady) {
                say("Translate blocked (P3): on-device STT not ready for $srcTag; skipping Live stream escalation.")
                playToneCue(LiveAudioPlayout(), intArrayOf(440, 311), isError = true)
                _translateMode.value = false
                activeTranslateLang = null
                return null
            }
            val useOfflineTranslate = srcTag != "auto" && c.translateOfflineStt && canLocalTtsForTarget && offlineSttReady
            val isDedicatedTranslate = "translate" in translateModel.lowercase()
            val prompt = if (isDedicatedTranslate) {
                val srcHint = if (srcTag == "auto") "all spoken foreign speech" else "spoken $srcEn speech"
                "Translate $srcHint into concise, natural $dstEn only. Keep sentences short and direct, omit filler words, no commentary."
            } else {
                val srcHint = if (srcTag == "auto") "Auto-detect the foreign language." else "Listen for $srcEn speech."
                "You are a simultaneous interpreter. $srcHint Translate strictly into natural $dstEn only, with no commentary or replies. Stay silent if already $dstEn or noise."
            }
            val toolset = brain.liveTools(locale, prompt, hasCamera = false, capturePhoto = null, includeTools = false)
            val dirLabel = "$srcKo → $dstKo" + if (useOfflineTranslate) " [오프라인STT+텍스트]" else ""
            say("Translate mode: opening $translateModel ($dirLabel)")
            val translatePlayout = LiveAudioPlayout()
            val spokenCue = if (srcTag == "auto") "통역모드가 켜졌습니다." else "${srcKo} 통역모드가 켜졌습니다."
            val session = LiveModelSession(
                scope,
                translateConfig,
                locale,
                toolset,
                translatePlayout,
                { null },
                onSessionFailed = { detail ->
                    playToneCue(translatePlayout, intArrayOf(440, 311), isError = true)
                    onFailed(detail)
                    if (translateEpoch.get() == myEpoch) {
                        _translateMode.value = false
                        activeTranslateLang = null
                    }
                },
                systemPromptOverride = prompt,
                onUserTranscript = ::handleLiveUserSpeech,
                localSynthesizer = if (canLocalTtsForTarget) { t ->
                    val cfgNow = store.config.value
                    val spd = cfgNow.translateSpeed.coerceIn(0.85f, 1.25f)
                    if (cfgNow.tts == TtsPath.EDGE && targetIso.equals("ko", ignoreCase = true)) {
                        synthesizeEdgeOrLocalFallback(t, speed = spd, localSpeed = spd)
                            ?: synthesizeLocalLive(t, spd)
                    } else {
                        synthesizeLocalLive(t, spd)
                    }
                } else null,
                translationTargetCode = targetIso,
                offlineSttContext = if (useOfflineTranslate) context else null,
                offlineSttLocale = if (useOfflineTranslate) Locale.forLanguageTag(srcTag) else null,
                offlineTranslator = if (useOfflineTranslate) { t -> brain.translateFast(t, srcEn, dstEn) } else null,
                isTranslateSession = true,
                fallbackConfig = trFallbackCfg,
                failoverController = if (trFallbackCfg != null) ApiKeyFailover.translateController else null,
                failoverSlotId = trFailoverSlot,
                failoverPrimaryKey = trFailoverPrimary,
                failoverBaseCreditMinutes = c.keyRetryMinutes,
            )
            activeLiveSession = session
            session.onSessionReady = {
                playLiveEntryFeedback(translatePlayout, session, spokenCue)
                scope.launch(Dispatchers.IO) {
                    kotlinx.coroutines.delay(2_500L)
                    warmCueMessage("통역모드가 꺼졌습니다.")
                }
            }
            session.start()
            return session
        }
        _translateMode.value = false
        activeTranslateLang = null
        val paidLiveCfg = c.copy(keySwitchMode = KeySwitchMode.MANUAL_PAID)
        val freeChatKeyForLive = c.freeApiKey.ifBlank { c.backupApiKey }.trim()
        val effFreeLiveProv = c.freeLiveProvider ?: if (c.autoKeySwitch) c.liveProvider else null
        val effFreeLiveKey = c.freeLiveApiKey.trim().ifBlank {
            if (effFreeLiveProv == c.provider) freeChatKeyForLive else ""
        }
        val freeLiveCfg = if (effFreeLiveProv != null) {
            c.copy(
                keySwitchMode = KeySwitchMode.MANUAL_FREE,
                apiKey = freeChatKeyForLive,
                freeApiKey = freeChatKeyForLive,
                baseUrl = c.freeBaseUrl.ifBlank { c.baseUrl },
                liveProvider = effFreeLiveProv,
                liveApiKey = effFreeLiveKey,
                liveBaseUrl = c.freeLiveBaseUrl.ifBlank { c.liveBaseUrl },
                liveModel = c.freeLiveModel.ifBlank { if (c.autoKeySwitch) c.liveModel else "" },
                liveVoice = c.freeLiveVoice.ifBlank { if (c.autoKeySwitch) c.liveVoice else "" },
            )
        } else {
            c.copy(keySwitchMode = KeySwitchMode.MANUAL_FREE, liveProvider = null)
        }

        val liveAutoFailover = c.autoKeySwitch &&
            freeLiveCfg.hasLiveModel &&
            paidLiveCfg.hasLiveModel &&
            freeLiveCfg.effectiveLiveKey.trim() != paidLiveCfg.effectiveLiveKey.trim()
        var liveFallbackCfg: AssistantConfig? = null
        var liveFailoverSlot: String? = null
        var liveFailoverPrimary: String? = null
        val chosenLiveCfg = when {
            liveAutoFailover -> {
                val fKey = freeLiveCfg.effectiveLiveKey.trim()
                val pKey = paidLiveCfg.effectiveLiveKey.trim()
                val slot = "LIVE:${freeLiveCfg.liveProvider!!.name}"
                val freeModelClean = freeLiveCfg.effectiveLiveModel.removePrefix("models/")
                if (c.freeLiveModel.isBlank() && freeLiveCfg.liveProvider == Provider.GEMINI &&
                    freeModelClean.equals("gemini-4-live", ignoreCase = true)
                ) {
                    say("Live AI: 무료 Live 모델 미지정(유료 전용 $freeModelClean) → 유료 키 즉시 사용 (${paidLiveCfg.effectiveLiveModel})")
                    paidLiveCfg
                } else {
                    val attempt = ApiKeyFailover.liveController.chooseAttempt(slot, fKey, pKey, true)
                    if (attempt.kind == KeyAttemptKind.BACKUP) {
                        say("Live AI: 무료 한도 소진 중 → 유료 자동 전환 (${paidLiveCfg.effectiveLiveModel})")
                        paidLiveCfg
                    } else {
                        liveFallbackCfg = paidLiveCfg
                        liveFailoverSlot = slot
                        liveFailoverPrimary = fKey
                        freeLiveCfg
                    }
                }
            }
            c.autoKeySwitch -> if (freeLiveCfg.hasLiveModel) freeLiveCfg else paidLiveCfg
            else -> liveCfg
        }

        val provider = chosenLiveCfg.liveProvider ?: run {
            say("Live AI failed: ${if (chosenLiveCfg.isManualFree) "무료" else "유료"} Live 제공업체가 미설정 상태입니다.")
            playToneCue(LiveAudioPlayout(), intArrayOf(440, 311), isError = true)
            return null
        }
        if (!chosenLiveCfg.hasLiveModel) {
            say("Live AI failed: ${if (chosenLiveCfg.isManualFree) "무료" else "유료"} ${provider.title} API 키 또는 모델이 비어 있습니다.")
            playToneCue(LiveAudioPlayout(), intArrayOf(440, 311), isError = true)
            return null
        }
        val protocol = liveProtocolFor(provider, chosenLiveCfg.effectiveLiveModel)
        resetLiveCameraState()
        val hasCamera = chosenLiveCfg.vision && provider != Provider.GROK
        val capturePhoto: (suspend () -> ByteArray?)? = if (hasCamera) {
            { captureLivePhoto() }
        } else null
        val note = if (hasCamera) {
            "Check the latest [System] Camera ON/OFF note before saying whether the camera is on."
        } else {
            "Camera is off."
        }
        val setCameraResolution: (suspend (String, Boolean) -> LiveToolOutcome)? = if (hasCamera) {
            { action, confirmed ->
                when (action) {
                    "normal", "low", "reset", "360p" -> {
                        liveHighResCtrl.restoreAsync("tool-normal")
                        LiveToolOutcome(ToolResult("Camera resolution restored to 360p.", false), null, emptyList(), emptyList())
                    }
                    else -> when (val res = liveHighResCtrl.boostAndWait(confirmed)) {
                        is HighResOutcome.Ready -> {
                            val label = if (res.quality == "HIGH") "720p" else "504p"
                            val noteMsg = if (res.reused) {
                                "Camera is already at $label (auto-resets to 360p after 30s idle). Read the attached fresh $label frame carefully. If text is still too small or blurry to read, state plainly that it is hard to read and advise moving closer. Do NOT guess and do NOT offer taking an original photo."
                            } else {
                                "Camera raised to $label (auto-resets to 360p after 30s idle). Read the attached fresh $label frame carefully. If text is still too small or blurry to read at $label, state plainly that it is hard to read and advise moving closer. Do NOT guess and do NOT offer taking an original photo."
                            }
                            LiveToolOutcome(ToolResult(noteMsg, false), res.jpeg, emptyList(), emptyList())
                        }
                        HighResOutcome.NeedsConfirmation ->
                            LiveToolOutcome(
                                ToolResult("NEEDS_CONFIRMATION: Do NOT guess blurry text. Ask briefly: '잘 안 보여요. 720p로 화질을 올려서 확인해 볼까요?' Call set_camera_resolution(action='boost', confirmed=true) only after the wearer agrees.", false),
                                null, emptyList(), emptyList(),
                            )
                        HighResOutcome.ThermalBlocked ->
                            LiveToolOutcome(
                                ToolResult("Glasses are warm, so resolution cannot be raised to 720p right now. Briefly tell the wearer and advise moving closer. Do NOT guess the text.", true),
                                null, emptyList(), emptyList(),
                            )
                        HighResOutcome.ContinuousCapReached ->
                            LiveToolOutcome(
                                ToolResult("720p high resolution hit its 45s continuous limit and reset to 360p. Briefly tell the wearer and advise moving closer. Do NOT guess the text.", true),
                                null, emptyList(), emptyList(),
                            )
                        HighResOutcome.CameraOff ->
                            LiveToolOutcome(
                                ToolResult("Live camera is not active right now.", true),
                                null, emptyList(), emptyList(),
                            )
                        is HighResOutcome.TimedOut ->
                            LiveToolOutcome(
                                ToolResult("Switching to higher resolution timed out before a fresh frame arrived. Ask the wearer to hold still briefly and try once more.", true),
                                null, emptyList(), emptyList(),
                            )
                    }
                }
            }
        } else null
        val readOriginalPhoto: (suspend (Boolean) -> LiveToolOutcome)? = if (hasCamera) {
            { confirmed ->
                if (!liveAi.active || _translateMode.value) {
                    LiveToolOutcome(ToolResult("Live AI is not active right now.", true), null, emptyList(), emptyList())
                } else if (!confirmed) {
                    val askPhrase = if (liveCameraOn) {
                        "잘 안 보여요. 720p로 화질을 올려서 확인해 볼까요?"
                    } else {
                        "잘 안 보이는데 사진으로 찍어서 확인해 볼까요?"
                    }
                    LiveToolOutcome(
                        ToolResult("NEEDS_CONFIRMATION: Do NOT guess blurry text yet. Ask briefly: '$askPhrase' Call read_original_photo(confirmed=true) ONLY after the wearer agrees.", false),
                        null, emptyList(), emptyList(),
                    )
                } else {
                    if (liveCameraOn) {
                        when (val res = liveHighResCtrl.boostAndWait(true)) {
                            is HighResOutcome.Ready -> {
                                val label = if (res.quality == "HIGH") "720p" else "504p"
                                val still = res.jpeg
                                val ocr = brain.analyzeStillForLive(still, locale)
                                say("Live AI OCR [$label reused=${res.reused}] (${still.size / 1000} KB): ${if (ocr.isBlank()) "empty" else "${ocr.length} chars"}")
                                val msg = if (ocr.isNotBlank()) {
                                    "Frame captured ($label, auto-resets to 360p after 30s idle) and attached.\n[OCR & Visual Readout]\n$ocr\n[End Readout]\nUse ONLY the clearly legible text above to answer the wearer or populate save_memo(content=...). Do NOT guess blurry or missing characters."
                                } else {
                                    "Frame captured ($label, auto-resets to 360p after 30s idle) and attached, but no clear text could be decoded. Say plainly that it is hard to read and advise moving closer without guessing."
                                }
                                LiveToolOutcome(ToolResult(msg, false), still, emptyList(), emptyList())
                            }
                            HighResOutcome.ThermalBlocked ->
                                LiveToolOutcome(
                                    ToolResult("Glasses are warm, so resolution cannot be raised to 720p right now. Briefly tell the wearer and advise moving closer. Do NOT guess the text.", true),
                                    null, emptyList(), emptyList(),
                                )
                            HighResOutcome.ContinuousCapReached ->
                                LiveToolOutcome(
                                    ToolResult("720p high resolution hit its 45s continuous limit and reset to 360p. Briefly tell the wearer and advise moving closer. Do NOT guess the text.", true),
                                    null, emptyList(), emptyList(),
                                )
                            HighResOutcome.CameraOff ->
                                LiveToolOutcome(
                                    ToolResult("Live camera is not active right now. Do NOT guess the text.", true),
                                    null, emptyList(), emptyList(),
                                )
                            HighResOutcome.NeedsConfirmation ->
                                LiveToolOutcome(
                                    ToolResult("NEEDS_CONFIRMATION: Ask briefly: '잘 안 보여요. 720p로 화질을 올려서 확인해 볼까요?' Call read_original_photo(confirmed=true) only after agreement.", false),
                                    null, emptyList(), emptyList(),
                                )
                            is HighResOutcome.TimedOut ->
                                LiveToolOutcome(
                                    ToolResult("Switching to 720p timed out before a fresh frame arrived. Briefly tell the wearer to hold still and try once more. Do NOT guess the text.", true),
                                    null, emptyList(), emptyList(),
                                )
                        }
                    } else {
                        val still = captureLivePhoto()
                        if (still != null) {
                            val ocr = brain.analyzeStillForLive(still, locale)
                            say("Live AI OCR [bt-ev73] (${still.size / 1000} KB): ${if (ocr.isBlank()) "empty" else "${ocr.length} chars"}")
                            val msg = if (ocr.isNotBlank()) {
                                "Live camera is off so 720p is unavailable; a Bluetooth thumbnail was captured and attached.\n[OCR & Visual Readout]\n$ocr\n[End Readout]\nUse ONLY the clearly legible text above to answer the wearer or populate save_memo(content=...). If anything is still missing or blurry, suggest saying '카메라 켜 줘' for 720p or moving closer without guessing."
                            } else {
                                "Live camera is off so 720p is unavailable; a Bluetooth thumbnail was captured, but no clear text could be decoded. Say plainly that it is hard to read and suggest saying '카메라 켜 줘' for 720p or moving closer. Do NOT guess."
                            }
                            LiveToolOutcome(ToolResult(msg, false), still, emptyList(), emptyList())
                        } else {
                            LiveToolOutcome(
                                ToolResult("Could not capture a photo. Say only that the photo capture failed. Do NOT guess the text.", true),
                                null, emptyList(), emptyList(),
                            )
                        }
                    }
                }
            }
        } else null
        val identifyPlace: (suspend (String, Int) -> LiveToolOutcome) = { signText, radiusMeters ->
            val (text, isErr) = NavigationEngine.identifyNearbyPlaces(context, signText, radiusMeters)
            LiveToolOutcome(ToolResult(text, isErr), null, emptyList(), emptyList())
        }
        val checkPrice: (suspend (String, String) -> LiveToolOutcome) = { query, kind ->
            val res = brain.checkPrice(query, kind, locale)
            LiveToolOutcome(res, null, emptyList(), emptyList())
        }
        val clockAction: (suspend (String, Int, Int, Int, String) -> LiveToolOutcome) = { action, seconds, hour, minute, label ->
            val outcome = try {
                when (action) {
                    "set_timer" -> {
                        if (seconds !in 1..86_400) {
                            ToolResult("Invalid timer duration. Provide seconds between 1 and 86400.", true)
                        } else {
                            val intent = android.content.Intent(android.provider.AlarmClock.ACTION_SET_TIMER)
                                .putExtra(android.provider.AlarmClock.EXTRA_LENGTH, seconds)
                                .putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, true)
                                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                            if (label.isNotBlank()) intent.putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, label.take(60))
                            context.startActivity(intent)
                            val h = seconds / 3600
                            val m = (seconds % 3600) / 60
                            val sec = seconds % 60
                            val dur = listOfNotNull(
                                if (h > 0) "${h}h" else null,
                                if (m > 0) "${m}m" else null,
                                if (sec > 0) "${sec}s" else null,
                            ).joinToString(" ")
                            ToolResult("OK ($dur). Reply ONLY: 타이머를 맞췄습니다.", false)
                        }
                    }
                    "set_alarm" -> {
                        if (hour !in 0..23 || minute !in 0..59) {
                            ToolResult("Invalid alarm time. Provide hour (0-23) and minute (0-59).", true)
                        } else {
                            val intent = android.content.Intent(android.provider.AlarmClock.ACTION_SET_ALARM)
                                .putExtra(android.provider.AlarmClock.EXTRA_HOUR, hour)
                                .putExtra(android.provider.AlarmClock.EXTRA_MINUTES, minute)
                                .putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, true)
                                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                            if (label.isNotBlank()) intent.putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, label.take(60))
                            context.startActivity(intent)
                            val hh = hour.toString().padStart(2, '0')
                            val mm = minute.toString().padStart(2, '0')
                            ToolResult("OK ($hh:$mm). Reply ONLY: 알람을 맞췄습니다.", false)
                        }
                    }
                    "show_timers" -> {
                        val intent = android.content.Intent("android.intent.action.SHOW_TIMERS")
                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(intent)
                        ToolResult("OK. Reply ONLY: 타이머 화면을 열었습니다.", false)
                    }
                    "show_alarms" -> {
                        val intent = android.content.Intent(android.provider.AlarmClock.ACTION_SHOW_ALARMS)
                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(intent)
                        ToolResult("OK. Reply ONLY: 알람 화면을 열었습니다.", false)
                    }
                    else -> ToolResult("Unknown clock action '$action'. Use set_timer, set_alarm, show_timers, or show_alarms.", true)
                }
            } catch (e: android.content.ActivityNotFoundException) {
                ToolResult("No clock app on the phone could handle '$action'.", true)
            } catch (e: Exception) {
                ToolResult("Failed to run clock action '$action': ${e.message?.take(100) ?: e.javaClass.simpleName}", true)
            }
            LiveToolOutcome(outcome, null, emptyList(), emptyList())
        }
        val webLookup: (suspend (String) -> LiveToolOutcome) = { query ->
            LiveToolOutcome(brain.webLookup(query, locale), null, emptyList(), emptyList())
        }
        val toolset = brain.liveTools(locale, note, hasCamera = hasCamera, capturePhoto = capturePhoto, cameraAction = cameraAction, setCameraResolution = setCameraResolution, readOriginalPhoto = readOriginalPhoto, identifyPlace = null, checkPrice = null, clockAction = null, webLookup = webLookup)
        val livePlayout = LiveAudioPlayout()
        val gatedFrame: suspend () -> ByteArray? = {
            if (liveAi.active && !_translateMode.value && liveCameraOn) {
                runCatching { liveFrame() }.getOrNull()?.let { raw ->
                    val thermalHigh = isCameraThermalHigh()
                    val lowLight = activeLiveSession?.isLowLightBoostActive == true
                    if (thermalHigh) {
                        if (lowLight) camera.setLowLightBoost(false)
                        liveHighResCtrl.restoreAsync("thermal")
                    }
                    val rawLong = jpegLongSide(raw)
                    val (side, qual) = when {
                        thermalHigh -> 640 to 68
                        rawLong >= 1100 -> 1280 to 85
                        rawLong >= 800 -> 896 to 80
                        else -> 640 to 75
                    }
                    toModelJpeg(raw, maxSide = side, quality = qual) ?: raw
                }
            } else {
                null
            }
        }
        livePrefs.getStringSet("audio_only_models", null)?.let { LiveModelSession.seedAudioOnlyModels(it) }
        LiveModelSession.onAudioOnlyModelDetected = { modelId ->
            val cur = livePrefs.getStringSet("audio_only_models", null).orEmpty().toSet()
            if (modelId !in cur) {
                livePrefs.edit().putStringSet("audio_only_models", cur + modelId).apply()
            }
        }
        val session = LiveModelSession(
            scope,
            chosenLiveCfg,
            locale,
            toolset,
            livePlayout,
            gatedFrame,
            onSessionFailed = { detail ->
                playToneCue(livePlayout, intArrayOf(440, 311), isError = true)
                onFailed(detail)
            },
            onUserTranscript = ::handleLiveUserSpeech,
            localSynthesizer = if (c.tts == TtsPath.EDGE || LocalTtsManager.firstInstalledPack(context) != null) {
                { t ->
                    val cfgNow = store.config.value
                    if (cfgNow.tts == TtsPath.EDGE) {
                        synthesizeEdgeOrLocalFallback(t, speed = cfgNow.edgeTtsSpeed, pitch = cfgNow.edgeTtsPitch)
                            ?: synthesizeLocalLive(t)
                    } else {
                        synthesizeLocalLive(t)
                    }
                }
            } else {
                null
            },
            fallbackConfig = liveFallbackCfg,
            failoverController = if (liveFallbackCfg != null) ApiKeyFailover.liveController else null,
            failoverSlotId = liveFailoverSlot,
            videoIntervalMsProvider = {
                when (latestCameraThermal) {
                    "MODERATE", "WARNING", "ELEVATED" -> 2_000L
                    else -> LiveModelSession.GEMINI_VIDEO_INTERVAL_MS
                }
            },
            failoverPrimaryKey = liveFailoverPrimary,
            failoverBaseCreditMinutes = c.keyRetryMinutes,
            smartGatingProvider = {
                val cfgNow = store.config.value
                cfgNow.smartFrameGating to cfgNow.smartFrameDiff.coerceIn(3f, 25f)
            },
            onLowLightChanged = { low ->
                val thermalHigh = latestCameraThermal in setOf("MODERATE", "WARNING", "ELEVATED", "SEVERE", "CRITICAL")
                camera.setLowLightBoost(false)
            },
            isLiveCameraOnProvider = { liveCameraOn && _liveCameraActive.value },
        )
        activeLiveSession = session
        activeLivePlayout = livePlayout
        session.onSessionReady = {
            playLiveEntryFeedback(livePlayout, session, "", liveGreeting = "라이브 모드로 전환했습니다.")
            scope.launch(Dispatchers.IO) {
                kotlinx.coroutines.delay(2_500L)
                warmCueMessage("라이브 모드가 꺼졌습니다.")
            }
        }
        session.start()
        return session
    }


    private fun generateChime24k(freqsHz: IntArray, noteMs: Int = 85, gapMs: Int = 20, gain: Double = 0.20): ShortArray {
        val rate = 24_000
        val noteSamples = rate * noteMs / 1000
        val gapSamples = rate * gapMs / 1000
        val fade = (rate * 10 / 1000).coerceAtLeast(1)
        val total = freqsHz.size * noteSamples + (freqsHz.size - 1).coerceAtLeast(0) * gapSamples
        val out = ShortArray(total)
        var pos = 0
        for ((idx, hz) in freqsHz.withIndex()) {
            for (i in 0 until noteSamples) {
                val env = when {
                    i < fade -> i.toDouble() / fade
                    i > noteSamples - fade -> (noteSamples - i).toDouble() / fade
                    else -> 1.0
                }
                val sample = kotlin.math.sin(2.0 * Math.PI * hz * i / rate) * gain * env
                out[pos++] = (sample * Short.MAX_VALUE).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
            if (idx < freqsHz.lastIndex) pos += gapSamples
        }
        return out
    }

    @Volatile private var lastEntryCueAtMs = 0L
    @Volatile private var lastErrorCueAtMs = 0L

    private fun playToneCue(playout: LivePlayout, freqsHz: IntArray, isError: Boolean = false) {
        val now = System.currentTimeMillis()
        if (isError) {
            if (now - lastErrorCueAtMs < 400L) return
            lastErrorCueAtMs = now
        } else {
            if (now - lastEntryCueAtMs < 400L) return
            lastEntryCueAtMs = now
        }
        val cueId = "cue-tone-${UUID.randomUUID()}"
        val pcm = generateChime24k(freqsHz)
        playout.pushAudio(cueId, pcm, 24_000, "", "")
        playout.finishAudio(cueId)
    }

    private fun splitFirstClause(sentence: String, minFirst: Int = 16, maxFirst: Int = 58): List<String> {
        if (sentence.length <= 42) return listOf(sentence)
        for (m in FIRST_CLAUSE_PUNCT_REGEX.findAll(sentence)) {
            val cut = m.range.first + 1
            val restStart = m.range.last + 1
            if (cut in minFirst..maxFirst && sentence.length - restStart >= 12) {
                return listOf(sentence.substring(0, cut).trim(), sentence.substring(restStart).trim())
            }
        }
        if (sentence.length > 56) {
            for (m in FIRST_CLAUSE_KO_REGEX.findAll(sentence)) {
                val cut = m.range.first
                val restStart = m.range.last + 1
                if (cut in 18..50 && sentence.length - restStart >= 14) {
                    return listOf(sentence.substring(0, cut).trim(), sentence.substring(restStart).trim())
                }
            }
        }
        return listOf(sentence)
    }

    private fun splitSpeechChunks(text: String, maxLen: Int = 90, splitFirst: Boolean = true): List<String> =
        KoreanTurnPolicy.splitSpeechChunks(text, maxLen, splitFirst)

    private suspend fun synthesizeEdgeOrLocalFallback(
        text: String,
        speed: Float,
        pitch: Float = store.config.value.edgeTtsPitch,
        voice: String = store.config.value.edgeTtsVoice,
        localSpeed: Float = store.config.value.localTtsSpeed,
    ): SpeechPcm? {
        val c = store.config.value
        val edgePcm = runCatching {
            withTimeoutOrNull(8_000L) {
                EdgeTtsClient.synthesize(
                    text = text,
                    voice = voice.ifBlank { DEFAULT_EDGE_KOREAN_VOICE },
                    speed = speed,
                    pitch = pitch,
                )
            }
        }.getOrNull()
        if (edgePcm != null && edgePcm.samples.isNotEmpty()) {
            say("Live Edge TTS: ${text.length} chars (${EdgeTtsClient.lastStats})")
            return edgePcm
        }
        if (LocalTtsManager.firstInstalledPack(context) == null) return null
        return runCatching {
            LocalTtsManager.synthesize(
                context,
                c.localTtsModel,
                c.localTtsVoice,
                text,
                speedMultiplier = localSpeed,
                numStepsOverride = c.localTtsNumSteps,
                pitchMultiplier = c.localTtsPitch,
            )
        }.getOrNull()
    }

    init {
        NavigationEngine.bindRuntime(
            configProvider = { store.config.value },
            speakCue = { msg -> speakNavCue(msg) },
            log = ::say,
        )
    }

    private suspend fun speakNavCue(text: String) {
        if (text.isBlank()) return
        val waitUntil = System.currentTimeMillis() + 9_000L
        var waitedForSpeech = false
        while ((link?.isTtsStreaming == true || activeLivePlayout?.isSpeaking == true) && System.currentTimeMillis() < waitUntil) {
            waitedForSpeech = true
            delay(150L)
        }
        if (waitedForSpeech) delay(350L)
        say("Nav cue: $text")
        val session = activeLiveSession
        if (session != null) {
            val muteMs = (2_400L + text.length * 90L).coerceIn(2_600L, 6_500L)
            val until = System.currentTimeMillis() + muteMs
            if (until > session.muteInputUntilMs) session.muteInputUntilMs = until
        }
        speakCueMessage(text)
        activeLiveSession?.let { s ->
            val tailMute = System.currentTimeMillis() + 700L
            if (tailMute > s.muteInputUntilMs) s.muteInputUntilMs = tailMute
        }
    }

    private suspend fun synthesizeCueOrCloudPcm(text: String): SpeechPcm? {
        val c = store.config.value
        if (c.tts == TtsPath.EDGE) {
            return synthesizeEdgeOrLocalFallback(text, speed = c.edgeTtsSpeed, pitch = c.edgeTtsPitch)
        }
        if (c.tts == TtsPath.LOCAL) {
            return runCatching {
                LocalTtsManager.synthesize(
                    context, c.localTtsModel, c.localTtsVoice, text,
                    speedMultiplier = c.localTtsSpeed,
                    numStepsOverride = c.localTtsNumSteps,
                    pitchMultiplier = c.localTtsPitch,
                )
            }.getOrNull()
        }
        val cloudReady = c.ttsModel.isNotBlank() && (
            if (isGeminiTts(c.ttsBaseUrl, c.ttsModel)) effectiveGeminiTtsKey(c).isNotBlank()
            else c.ttsBaseUrl.isNotBlank()
            )
        if (c.tts != TtsPath.PHONE && (c.tts == TtsPath.CLOUD || cloudReady)) {
            val cloud = runCatching {
                withTimeoutOrNull(CLOUD_SPEECH_WAIT_MS) { cloudSpeech(c, text) }
            }.onFailure { err ->
                say("Speech (BT audio): cloud TTS failed (${err.message}); falling back to phone TTS")
            }.getOrNull()
            if (cloud != null && cloud.samples.isNotEmpty()) {
                say("Speech (BT audio): ${text.length} characters from ${c.ttsModel}")
                return cloud
            }
        }
        return null
    }

    private suspend fun speakCueMessage(text: String) {
        val pcm = synthesizeCueOrCloudPcm(text)
        if (pcm != null && pcm.samples.isNotEmpty()) {
            playPcmViaAudioTrack(pcm.samples, pcm.rate, isSpeechRef = true)
        } else {
            speakQuotaFallbackTts(text)
        }
    }

    private val cuePcmCache = ConcurrentHashMap<String, Pair<ShortArray, Int>>()

    private fun cueCacheKey(text: String): String {
        val c = store.config.value
        return "${c.tts}|${c.ttsModel}|${c.ttsBaseUrl}|${c.edgeTtsSpeed}|${c.edgeTtsPitch}|${c.localTtsModel}|${c.localTtsVoice}|${c.localTtsSpeed}|${c.localTtsPitch}|$text"
    }

    private suspend fun warmCueMessage(text: String) {
        val key = cueCacheKey(text)
        if (cuePcmCache.containsKey(key)) return
        val pcm = synthesizeCueOrCloudPcm(text)
        if (pcm != null && pcm.samples.isNotEmpty()) {
            cuePcmCache[key] = pcm.samples.copyOf() to pcm.rate
        }
    }

    private suspend fun speakCachedCueMessage(text: String) {
        val key = cueCacheKey(text)
        cuePcmCache[key]?.let { (samples, rate) ->
            say("Mode cue (cached): ${text.length} chars")
            playPcmViaAudioTrack(samples.copyOf(), rate, isSpeechRef = true)
            return
        }
        val pcm = synthesizeCueOrCloudPcm(text)
        if (pcm != null && pcm.samples.isNotEmpty()) {
            val frozen = pcm.samples.copyOf()
            cuePcmCache[key] = frozen to pcm.rate
            playPcmViaAudioTrack(frozen.copyOf(), pcm.rate, isSpeechRef = true)
        } else {
            speakQuotaFallbackTts(text)
        }
    }

    private fun announceLiveModeOff(wasTranslate: Boolean, reason: String) {
        val r = reason.lowercase()
        if ("quota" in r || "switching to" in r || "switching mode" in r ||
            "voice switch to meta" in r || "assistant disabled" in r || "restarting live ai" in r
        ) return
        val now = System.currentTimeMillis()
        if (now - lastExitCueAtMs < 800L) return
        lastExitCueAtMs = now
        val msg = if (wasTranslate) "통역모드가 꺼졌습니다." else "라이브 모드가 꺼졌습니다."
        say("Mode cue (off): $msg ($reason)")
        scope.launch(Dispatchers.IO) {
            val cueNow = System.currentTimeMillis()
            if (cueNow - lastErrorCueAtMs >= 1_500L) {
                playPcmViaAudioTrack(generateChime24k(intArrayOf(587, 440)), 24_000)
            }
            speakCachedCueMessage(msg)
        }
    }

    private fun resampleMonoPcm(samples: ShortArray, srcRate: Int, dstRate: Int): ShortArray {
        if (samples.isEmpty() || srcRate <= 0 || dstRate <= 0 || srcRate == dstRate) return samples
        val outLen = ((samples.size.toLong() * dstRate) / srcRate).toInt().coerceAtLeast(1)
        val out = ShortArray(outLen)
        val ratio = srcRate.toDouble() / dstRate.toDouble()
        for (i in 0 until outLen) {
            val pos = i * ratio
            val idx = pos.toInt()
            val frac = pos - idx
            val s0 = samples[idx.coerceAtMost(samples.lastIndex)].toDouble()
            val s1 = samples[(idx + 1).coerceAtMost(samples.lastIndex)].toDouble()
            out[i] = (s0 + (s1 - s0) * frac).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return out
    }

    private fun playLiveEntryFeedback(
        playout: LivePlayout,
        session: LiveModelSession,
        spokenKo: String,
        liveGreeting: String = "",
    ) {
        lastExitCueAtMs = 0L
        val until = System.currentTimeMillis() + 2_200L
        if (until > session.muteInputUntilMs) session.muteInputUntilMs = until
        scope.launch(Dispatchers.IO) {
            val pcmPair: Pair<ShortArray, Int>? = if (spokenKo.isNotBlank()) {
                val ck = cueCacheKey(spokenKo)
                cuePcmCache[ck]?.let { (s, r) ->
                    say("Live AI entry cue (cached): ${spokenKo.length} chars")
                    s.copyOf() to r
                } ?: synthesizeCueOrCloudPcm(spokenKo)?.takeIf { it.samples.isNotEmpty() }?.let { fresh ->
                    cuePcmCache[ck] = fresh.samples.copyOf() to fresh.rate
                    fresh.samples to fresh.rate
                }
            } else null
            if (activeLiveSession !== session) return@launch
            val waitStart = System.currentTimeMillis()
            if (liveAi.manual) {
                while (activeLiveSession === session && System.currentTimeMillis() - waitStart < 1_800L) {
                    if (liveAi.hsActive || liveAi.s0MicSeen || (liveAi.localMicActive && !liveAi.usingCommAudio)) break
                    kotlinx.coroutines.delay(30L)
                }
            }
            if (activeLiveSession !== session) return@launch
            val waitedMs = System.currentTimeMillis() - waitStart
            if (liveAi.hsActive) kotlinx.coroutines.delay(120L)
            if (activeLiveSession !== session) return@launch
            val glassesAudioMissing = liveAi.manual && !liveAi.hsActive && liveAi.localMicActive
            if (glassesAudioMissing) {
                say("Live AI audio warning: glasses BT headset not connected; using phone mic / non-glasses audio output")
            }
            if (spokenKo.isBlank()) {
                say("Live AI entry cue (beep+live): waited=${waitedMs}ms hs=${liveAi.hsActive} comm=${liveAi.usingCommAudio} greeting=${liveGreeting.isNotBlank()}")
                playToneCue(playout, intArrayOf(784, 1047))
                if (liveGreeting.isNotBlank()) {
                    val effGreeting = if (glassesAudioMissing) "안경 오디오가 미연결 상태입니다. $liveGreeting" else liveGreeting
                    val muteUntil = System.currentTimeMillis() + (if (glassesAudioMissing) 3_600L else 2_200L)
                    if (muteUntil > session.muteInputUntilMs) session.muteInputUntilMs = muteUntil
                    kotlinx.coroutines.delay(220L)
                    if (activeLiveSession === session) {
                        session.speakLiveAnnouncement(effGreeting)
                    }
                }
                return@launch
            }
            if (pcmPair != null && pcmPair.first.isNotEmpty()) {
                val pcmSamples = pcmPair.first
                val pcmRate = pcmPair.second
                val outRate = if (session.isUsingLocalTts && pcmRate > 0) pcmRate else 24_000
                val preRoll = ShortArray(outRate * 220 / 1000)
                val chimeRaw = generateChime24k(intArrayOf(784, 1047))
                val chime = if (outRate == 24_000) chimeRaw else resampleMonoPcm(chimeRaw, 24_000, outRate)
                val gap = ShortArray(outRate * 240 / 1000)
                val ttsOut = if (pcmRate == outRate) pcmSamples else resampleMonoPcm(pcmSamples, pcmRate, outRate)
                val combined = ShortArray(preRoll.size + chime.size + gap.size + ttsOut.size)
                System.arraycopy(chime, 0, combined, preRoll.size, chime.size)
                System.arraycopy(ttsOut, 0, combined, preRoll.size + chime.size + gap.size, ttsOut.size)
                val totalMs = combined.size * 1000L / outRate.toLong()
                val muteUntil = System.currentTimeMillis() + totalMs + 350L
                if (muteUntil > session.muteInputUntilMs) session.muteInputUntilMs = muteUntil
                say("Live AI entry cue: waited=${waitedMs}ms hs=${liveAi.hsActive} localMic=${liveAi.localMicActive} comm=${liveAi.usingCommAudio} srcRate=$pcmRate outRate=$outRate totalMs=$totalMs")
                val cueId = "cue-tts-${UUID.randomUUID()}"
                playout.pushAudio(cueId, combined, outRate, "", "")
                playout.finishAudio(cueId)
            } else {
                val muteUntil = System.currentTimeMillis() + 2_200L
                if (muteUntil > session.muteInputUntilMs) session.muteInputUntilMs = muteUntil
                say("Live AI entry cue (fallback): waited=${waitedMs}ms hs=${liveAi.hsActive} comm=${liveAi.usingCommAudio}")
                playToneCue(playout, intArrayOf(784, 1047))
                kotlinx.coroutines.delay(450L)
                if (activeLiveSession !== session) return@launch
                speakQuotaFallbackTts(spokenKo)
            }
        }
    }

    @Volatile private var lastQuotaNoticeAtMs = 0L

    private fun announceQuotaNotice(cooldown: Boolean, reason: String, remainingSec: Long) {
        val now = System.currentTimeMillis()
        if (now - lastQuotaNoticeAtMs < 2_500L) return
        lastQuotaNoticeAtMs = now
        val msg = when {
            cooldown && remainingSec > 0L -> "API 한도 초과 대기 중입니다. 약 ${remainingSec}초 후 다시 시도해 주세요. 대화 모드로 돌아갑니다."
            cooldown -> "API 한도 초과 대기 중입니다. 잠시 후 다시 시도해 주세요. 대화 모드로 돌아갑니다."
            else -> "API 한도가 초과되어 라이브 모드를 종료하고 대화 모드로 돌아갑니다."
        }
        say("Live AI quota notice: $msg ($reason)")
        scope.launch(Dispatchers.IO) {
            val cueNow = System.currentTimeMillis()
            if (cueNow - lastErrorCueAtMs >= 600L) {
                lastErrorCueAtMs = cueNow
                playPcmViaAudioTrack(generateChime24k(intArrayOf(440, 311)), 24_000)
            }
            val c = store.config.value
            val pcm = when (c.tts) {
                TtsPath.EDGE -> synthesizeEdgeOrLocalFallback(msg, speed = c.edgeTtsSpeed, pitch = c.edgeTtsPitch)
                TtsPath.LOCAL -> runCatching { LocalTtsManager.synthesize(context, c.localTtsModel, c.localTtsVoice, msg, speedMultiplier = c.localTtsSpeed, numStepsOverride = c.localTtsNumSteps, pitchMultiplier = c.localTtsPitch) }.getOrNull()
                else -> null
            }
            if (pcm != null && pcm.samples.isNotEmpty()) {
                playPcmViaAudioTrack(pcm.samples, pcm.rate, isSpeechRef = true)
            } else {
                speakQuotaFallbackTts(msg)
            }
        }
    }

    private val audioGainPrefs by lazy {
        context.getSharedPreferences("live_audio_gain", Context.MODE_PRIVATE)
    }
    @Volatile private var cachedRefVoiceRms: Double = -1.0
    @Volatile private var savedCallVol: Int? = null
    @Volatile private var callVolBoostedThisSession: Boolean = false
    @Volatile private var lastNormalMusicVolRatio: Double = -1.0

    private fun currentRefVoiceRms(): Double {
        if (cachedRefVoiceRms != UNIFIED_SPEECH_RMS) {
            cachedRefVoiceRms = UNIFIED_SPEECH_RMS
            audioGainPrefs.edit().putFloat("ref_rms", UNIFIED_SPEECH_RMS.toFloat()).apply()
        }
        return UNIFIED_SPEECH_RMS
    }

    private fun normalizeGainVoiceId(raw: String): String =
        raw.trim().lowercase(Locale.ROOT).ifBlank { "default" }

    private fun readStoredVoiceRms(voiceId: String): Double? {
        val v = audioGainPrefs.getFloat("rms_${normalizeGainVoiceId(voiceId)}", 0f).toDouble()
        return v.takeIf { it in 1200.0..16000.0 }
    }

    private fun measureActiveChunkEnergy(pcm: ShortArray): Pair<Double, Long> {
        if (pcm.isEmpty()) return 0.0 to 0L
        var sumSq = 0.0
        for (s in pcm) {
            val d = s.toDouble()
            sumSq += d * d
        }
        val rms = kotlin.math.sqrt(sumSq / pcm.size)
        return if (rms >= 400.0) sumSq to pcm.size.toLong() else 0.0 to 0L
    }

    private fun recordReferenceTtsRms(samples: ShortArray, rate: Int, tag: String) {
        if (samples.isEmpty() || rate <= 0) return
        val minSamples = (rate.toLong() * 4L) / 10L
        val chunkSize = (rate / 5).coerceAtLeast(1024)
        var sumSq = 0.0
        var active = 0L
        var off = 0
        while (off < samples.size) {
            val end = minOf(samples.size, off + chunkSize)
            var cSq = 0.0
            for (i in off until end) {
                val d = samples[i].toDouble()
                cSq += d * d
            }
            val len = end - off
            if (kotlin.math.sqrt(cSq / len) >= 400.0) {
                sumSq += cSq
                active += len.toLong()
            }
            off = end
        }
        if (active < minSamples) return
        val measured = kotlin.math.sqrt(sumSq / active)
        if (cachedRefVoiceRms != UNIFIED_SPEECH_RMS) {
            cachedRefVoiceRms = UNIFIED_SPEECH_RMS
            audioGainPrefs.edit().putFloat("ref_rms", UNIFIED_SPEECH_RMS.toFloat()).apply()
        }
        say("Audio gain ref fixed ($tag): meas=${measured.toInt()} ref=${UNIFIED_SPEECH_RMS.toInt()}")
    }

    private fun normalizeSpeechCuePcm(samples: ShortArray, rate: Int, logTag: String = ""): ShortArray {
        val minSamples = (rate.toLong() * 3L) / 10L
        val chunkSize = (rate / 5).coerceAtLeast(1024)
        var sumSq = 0.0
        var active = 0L
        var off = 0
        while (off < samples.size) {
            val end = minOf(samples.size, off + chunkSize)
            var cSq = 0.0
            for (i in off until end) {
                val d = samples[i].toDouble()
                cSq += d * d
            }
            val len = end - off
            if (kotlin.math.sqrt(cSq / len) >= 400.0) {
                sumSq += cSq
                active += len.toLong()
            }
            off = end
        }
        if (active < minSamples) return samples
        val rms = kotlin.math.sqrt(sumSq / active)
        val gain = (UNIFIED_SPEECH_RMS / rms).toFloat().coerceIn(0.35f, 2.00f)
        if (kotlin.math.abs(gain - 1.0f) < 0.04f) return samples
        if (logTag.isNotEmpty()) {
            say("Audio gain norm ($logTag): rms=${rms.toInt()} -> ${UNIFIED_SPEECH_RMS.toInt()} g=${String.format(Locale.US, "%.2f", gain)}")
        }
        return applyGainSoftLimit(samples, gain)
    }

    private fun computeLiveVoiceGain(voiceId: String, comm: Boolean, callVolHigh: Boolean = false): Float {
        val stored = readStoredVoiceRms(voiceId) ?: 4500.0
        return (UNIFIED_SPEECH_RMS / stored).toFloat().coerceIn(0.35f, 2.00f)
    }

    private fun updateLiveVoiceRms(voiceId: String, route: String, measuredRms: Double, callVolHigh: Boolean = false) {
        val key = normalizeGainVoiceId(voiceId)
        val clamped = measuredRms.coerceIn(1500.0, 14000.0)
        val prev = readStoredVoiceRms(key)
        val updated = if (prev != null) prev * 0.75 + clamped * 0.25 else clamped
        val nextGain = (UNIFIED_SPEECH_RMS / updated).toFloat().coerceIn(0.35f, 2.00f)
        audioGainPrefs.edit()
            .putFloat("rms_$key", updated.toFloat())
            .putFloat("gain_${key}_$route", nextGain)
            .apply()
        say("Live AI gain learned: voice=$key route=$route meas=${clamped.toInt()} rms=${updated.toInt()} nextMult=${String.format(Locale.US, "%.2f", nextGain)}")
    }

    private fun applyGainSoftLimit(pcm: ShortArray, gain: Float): ShortArray {
        val out = ShortArray(pcm.size)
        val knee = 24000f
        val headroom = 8760f
        for (i in pcm.indices) {
            val x = pcm[i] * gain
            val absX = kotlin.math.abs(x)
            val y = if (absX <= knee) {
                x
            } else {
                val sign = if (x >= 0f) 1f else -1f
                val excess = (absX - knee) / headroom
                sign * (knee + headroom * kotlin.math.tanh(excess.toDouble()).toFloat())
            }
            out[i] = y.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return out
    }

    private fun maybeBoostLiveCallVolume(am: android.media.AudioManager?, comm: Boolean, isCue: Boolean) {
        if (isCue || am == null) return
        if (!comm) {
            callVolBoostedThisSession = false
            return
        }
        if (callVolBoostedThisSession) return
        callVolBoostedThisSession = true
        runCatching {
            val callVol = am.getStreamVolume(android.media.AudioManager.STREAM_VOICE_CALL)
            val callMax = am.getStreamMaxVolume(android.media.AudioManager.STREAM_VOICE_CALL)
            val musicVol = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
            val musicMax = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
            if (callMax <= 0 || musicMax <= 0) return
            val curRatio = musicVol.toDouble() / musicMax.toDouble()
            val target = kotlin.math.round(curRatio * callMax).toInt().coerceIn(if (curRatio > 0.0) 1 else 0, callMax)
            if (target != callVol) {
                if (savedCallVol == null) savedCallVol = callVol
                am.setStreamVolume(android.media.AudioManager.STREAM_VOICE_CALL, target, 0)
                say("Live AI volume sync: callVol $callVol -> $target/$callMax (music $musicVol/$musicMax)")
            }
        }.onFailure { err ->
            say("Live AI volume sync skipped: ${err.javaClass.simpleName}: ${err.message}")
        }
    }

    private fun restoreLiveCallVolume() {
        val prev = savedCallVol
        savedCallVol = null
        callVolBoostedThisSession = false
        if (prev == null) return
        runCatching {
            val am = context.getSystemService(android.media.AudioManager::class.java) ?: return
            val cur = am.getStreamVolume(android.media.AudioManager.STREAM_VOICE_CALL)
            if (cur != prev) {
                am.setStreamVolume(android.media.AudioManager.STREAM_VOICE_CALL, prev, 0)
                say("Live AI volume restored: callVol $cur -> $prev")
            }
        }.onFailure { err ->
            say("Live AI volume restore skipped: ${err.javaClass.simpleName}: ${err.message}")
        }
    }

    private suspend fun playPcmViaAudioTrack(samples: ShortArray, rate: Int, isSpeechRef: Boolean = false) {
        if (samples.isEmpty() || rate <= 0) return
        runCatching {
            val am = context.getSystemService(android.media.AudioManager::class.java)
            if (am != null && am.mode == android.media.AudioManager.MODE_NORMAL) {
                val mVol = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
                val mMax = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
                if (mMax > 0) lastNormalMusicVolRatio = mVol.toDouble() / mMax.toDouble()
            }
        }
        val playSamples = if (isSpeechRef) {
            recordReferenceTtsRms(samples, rate, "cue")
            normalizeSpeechCuePcm(samples, rate, "cue")
        } else {
            samples
        }
        val minBuf = AudioTrack.getMinBufferSize(
            rate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) return
        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(rate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(maxOf(minBuf * 2, rate / 5 * 2))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull() ?: return
        try {
            track.play()
            val wakePad = ShortArray(rate * 200 / 1000)
            withContext(Dispatchers.IO) {
                track.write(wakePad, 0, wakePad.size, AudioTrack.WRITE_BLOCKING)
                track.write(playSamples, 0, playSamples.size, AudioTrack.WRITE_BLOCKING)
            }
            kotlinx.coroutines.delay(260L)
        } finally {
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }

    private suspend fun speakQuotaFallbackTts(text: String) {
        val done = CompletableDeferred<Unit>()
        var tts: android.speech.tts.TextToSpeech? = null
        withContext(Dispatchers.Main) {
            try {
                tts = android.speech.tts.TextToSpeech(context.applicationContext) { status ->
                    val engine = tts
                    if (status != android.speech.tts.TextToSpeech.SUCCESS || engine == null) {
                        done.complete(Unit)
                        return@TextToSpeech
                    }
                    engine.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    )
                    val langRes = engine.setLanguage(Locale.KOREAN)
                    if (langRes == android.speech.tts.TextToSpeech.LANG_MISSING_DATA ||
                        langRes == android.speech.tts.TextToSpeech.LANG_NOT_SUPPORTED
                    ) {
                        engine.language = Locale.getDefault()
                    }
                    engine.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {}
                        override fun onDone(utteranceId: String?) { done.complete(Unit) }
                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) { done.complete(Unit) }
                        override fun onError(utteranceId: String?, errorCode: Int) { done.complete(Unit) }
                    })
                    val rc = engine.speak(
                        text,
                        android.speech.tts.TextToSpeech.QUEUE_FLUSH,
                        null,
                        "quota-${UUID.randomUUID()}",
                    )
                    if (rc != android.speech.tts.TextToSpeech.SUCCESS) done.complete(Unit)
                }
            } catch (_: Exception) {
                done.complete(Unit)
            }
        }
        withTimeoutOrNull(8_000L) { done.await() }
        withContext(Dispatchers.Main) {
            runCatching { tts?.stop() }
            runCatching { tts?.shutdown() }
        }
    }

    /** Streams a live model's PCM output onto s0 as real-time Opus frames, aborting on barge-in. */
    private inner class LiveAudioPlayout : LivePlayout {
        private val lock = Any()

        fun hasSpeechBurst(): Boolean = synchronized(lock) {
            val cur = activeBurst
            cur != null && !cur.interrupted && !cur.turnId.startsWith("cue-")
        }
        private var activeBurst: AudioBurst? = null
        private var lastBurst: AudioBurst? = null
        private val openedTurns: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
        private val sharedTrackLock = Any()
        private var sharedTrack: AudioTrack? = null
        private var sharedRate: Int = 0
        private var sharedComm: Boolean = false
        private var trackReleased: Boolean = false
        private var trackInUse: Int = 0
        @Volatile private var lastAudioWriteEndedAtMs: Long = 0L

        override val isSpeaking: Boolean
            get() = synchronized(lock) { activeBurst?.done?.isCompleted == false }

        override fun note(text: String) = say(text)

        private val wavLock = Any()
        private var diagStamp: String = ""
        private var diagTxRate: Int = 0
        private var diagRxRate: Int = 0
        private var diagTxBuf: ByteArrayOutputStream? = null
        private var diagRxBuf: ByteArrayOutputStream? = null
        private var diagTxMaxBytes: Int = 0
        private var diagRxMaxBytes: Int = 0
        private var diagClosed: Boolean = false

        private fun ensureDiagStampLocked(): String {
            if (diagStamp.isEmpty()) {
                diagStamp = java.text.SimpleDateFormat("HHmmss", Locale.US).format(java.util.Date())
            }
            return diagStamp
        }

        override fun recordTxPcm(pcmBytes: ByteArray, rate: Int) {
            if (!store.config.value.diagWavEnabled || pcmBytes.isEmpty() || rate <= 0) return
            synchronized(wavLock) {
                if (diagClosed) return
                var buf = diagTxBuf
                if (buf == null) {
                    diagTxRate = rate
                    diagTxMaxBytes = rate * 2 * 45
                    buf = ByteArrayOutputStream(minOf(diagTxMaxBytes, 256 * 1024))
                    diagTxBuf = buf
                    ensureDiagStampLocked()
                }
                if (diagTxRate != rate) return
                val room = diagTxMaxBytes - buf.size()
                if (room > 0) {
                    val take = minOf(room, pcmBytes.size) and 1.inv()
                    if (take > 0) buf.write(pcmBytes, 0, take)
                }
            }
        }

        private fun recordRxPcm(samples: ShortArray, rate: Int) {
            if (samples.isEmpty() || rate <= 0) return
            val bytes = pcmToBytes(samples)
            synchronized(wavLock) {
                if (diagClosed) return
                var buf = diagRxBuf
                if (buf == null) {
                    diagRxRate = rate
                    diagRxMaxBytes = rate * 2 * 45
                    buf = ByteArrayOutputStream(minOf(diagRxMaxBytes, 256 * 1024))
                    diagRxBuf = buf
                    ensureDiagStampLocked()
                }
                if (diagRxRate != rate) return
                val room = diagRxMaxBytes - buf.size()
                if (room > 0) {
                    val take = minOf(room, bytes.size) and 1.inv()
                    if (take > 0) buf.write(bytes, 0, take)
                }
            }
        }

        private fun flushDiagWavs() {
            if (!store.config.value.diagWavEnabled) return
            val snap = synchronized(wavLock) {
                if (diagClosed) return
                diagClosed = true
                val tx = diagTxBuf?.toByteArray()
                val rx = diagRxBuf?.toByteArray()
                val txR = diagTxRate
                val rxR = diagRxRate
                val st = diagStamp
                diagTxBuf = null
                diagRxBuf = null
                if ((tx == null || tx.isEmpty()) && (rx == null || rx.isEmpty())) null
                else Triple(st, tx to txR, rx to rxR)
            } ?: return
            scope.launch(Dispatchers.IO) {
                val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "audio_diag")
                runCatching { dir.mkdirs() }
                fun writeWav(name: String, pcm: ByteArray, rate: Int) {
                    val file = File(dir, name)
                    val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                        put("RIFF".toByteArray(Charsets.US_ASCII))
                        putInt(36 + pcm.size)
                        put("WAVE".toByteArray(Charsets.US_ASCII))
                        put("fmt ".toByteArray(Charsets.US_ASCII))
                        putInt(16)
                        putShort(1)
                        putShort(1)
                        putInt(rate)
                        putInt(rate * 2)
                        putShort(2)
                        putShort(16)
                        put("data".toByteArray(Charsets.US_ASCII))
                        putInt(pcm.size)
                    }.array()
                    java.io.FileOutputStream(file).use {
                        it.write(header)
                        it.write(pcm)
                    }
                    val durMs = pcm.size * 1000L / (rate * 2L).coerceAtLeast(1L)
                    say("Live AI diagWav: ${file.absolutePath} (${pcm.size}B, ${durMs}ms, ${rate}Hz)")
                }
                val (stamp, txPair, rxPair) = snap
                txPair.first?.takeIf { it.isNotEmpty() }?.let { pcm ->
                    runCatching { writeWav("tx_${stamp}_${txPair.second}.wav", pcm, txPair.second) }
                        .onFailure { say("Live AI diagWav tx failed: ${it.message}") }
                }
                rxPair.first?.takeIf { it.isNotEmpty() }?.let { pcm ->
                    runCatching { writeWav("rx_${stamp}_${rxPair.second}.wav", pcm, rxPair.second) }
                        .onFailure { say("Live AI diagWav rx failed: ${it.message}") }
                }
            }
        }

        override fun release() {
            flushDiagWavs()
            synchronized(sharedTrackLock) {
                trackReleased = true
                val t = sharedTrack
                if (t != null) {
                    runCatching { t.pause(); t.flush(); t.stop() }
                    if (trackInUse == 0) {
                        runCatching { t.release() }
                        sharedTrack = null
                        sharedRate = 0
                        sharedComm = false
                    }
                }
            }
        }

        private fun isTrackReleased(): Boolean = synchronized(sharedTrackLock) { trackReleased }

        private fun acquireSharedTrack(rate: Int, comm: Boolean): Pair<AudioTrack, Boolean>? {
            val minBuf = AudioTrack.getMinBufferSize(
                rate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuf <= 0) {
                say("Live AI: invalid AudioTrack buffer size ($minBuf)")
                return null
            }
            val usage = if (comm) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA
            val bufBytes = maxOf(minBuf * 2, rate * 2 / 5) and 1.inv()
            synchronized(sharedTrackLock) {
                if (trackReleased) return null
                val existing = sharedTrack
                if (existing != null && sharedRate == rate && sharedComm == comm &&
                    existing.state == AudioTrack.STATE_INITIALIZED
                ) {
                    trackInUse++
                    return existing to true
                }
                if (existing != null && trackInUse == 0) {
                    runCatching { existing.pause(); existing.flush(); existing.stop(); existing.release() }
                    sharedTrack = null
                    sharedRate = 0
                    sharedComm = false
                }
                val created = runCatching {
                    AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(usage)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build(),
                        )
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setSampleRate(rate)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .build(),
                        )
                        .setBufferSizeInBytes(bufBytes)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build()
                }.getOrElse {
                    say("Live AI: could not open AudioTrack (${it.message})")
                    return null
                }
                if (created.state != AudioTrack.STATE_INITIALIZED) {
                    runCatching { created.release() }
                    say("Live AI: AudioTrack failed to initialize (rate=$rate)")
                    return null
                }
                sharedTrack = created
                sharedRate = rate
                sharedComm = comm
                trackInUse++
                return created to false
            }
        }

        private fun finishSharedTrackUse(track: AudioTrack, drop: Boolean) {
            synchronized(sharedTrackLock) {
                if (trackInUse > 0) trackInUse--
                if ((trackReleased || drop || sharedTrack !== track) && trackInUse == 0) {
                    runCatching { track.pause(); track.flush(); track.stop(); track.release() }
                    if (sharedTrack === track) {
                        sharedTrack = null
                        sharedRate = 0
                        sharedComm = false
                    }
                }
            }
        }

        private fun pauseFlushSharedTrack(track: AudioTrack) {
            synchronized(sharedTrackLock) {
                if (sharedTrack === track) {
                    runCatching { track.pause(); track.flush() }
                }
            }
        }

        override fun recordTurn(
            turnId: String,
            startedAt: Long,
            question: String,
            answer: String,
            photo: ByteArray?,
            remembered: List<String>,
            actions: List<ToolAction>,
        ) {
            val existing = diary.turn(turnId)
            if (existing == null) {
                val session = liveAi.sessionId.ifEmpty { liveAi.interaction }
                record(
                    TurnRecord(
                        interactionId = turnId,
                        at = startedAt,
                        question = question,
                        answer = answer,
                        modelMs = if (answer.isNotEmpty()) System.currentTimeMillis() - startedAt else 0,
                        source = TurnSource.LIVE_AI,
                        session = session,
                        conversation = "live-$session",
                        remembered = remembered,
                        actions = actions,
                    ),
                )
                if (photo != null) keepPhoto(turnId, photo)
            } else {
                update(turnId) { prev ->
                    prev.copy(
                        question = question.ifEmpty { prev.question },
                        answer = answer.ifEmpty { prev.answer },
                        modelMs = if (prev.modelMs == 0L && answer.isNotEmpty()) System.currentTimeMillis() - startedAt else prev.modelMs,
                        remembered = if (remembered.isNotEmpty()) remembered else prev.remembered,
                        actions = if (actions.isNotEmpty()) actions else prev.actions,
                    )
                }
                if (photo != null && existing.image.isEmpty()) keepPhoto(turnId, photo)
            }
        }

        override fun pushAudio(turnId: String, samples: ShortArray, rate: Int, question: String, answer: String) {
            if (!turnId.startsWith("cue-") && store.config.value.diagWavEnabled) recordRxPcm(samples, rate)
            var reopenedMsg: String? = null
            val burst = synchronized(lock) {
                val cur = activeBurst
                if (turnId.startsWith("cue-") && cur != null && !cur.closing && !cur.turnId.startsWith("cue-") && !cur.interrupted) {
                    null
                } else if (cur != null && !cur.closing && cur.turnId == turnId && !cur.interrupted) {
                    if (question.isNotEmpty()) cur.question = question
                    val norm = answer.trim()
                    if (norm.isNotEmpty()) {
                        val prevA = cur.answer.trim()
                        cur.answer = when {
                            prevA.isEmpty() || norm.startsWith(prevA) -> norm
                            prevA.startsWith(norm) -> prevA
                            else -> "$prevA $norm"
                        }
                    }
                    cur
                } else {
                    cur?.let { prev ->
                        prev.closing = true
                        prev.chunks.close()
                    }
                    val sub = if (openedTurns.add(turnId)) turnId else UUID.randomUUID().toString()
                    if (sub != turnId) {
                        reopenedMsg = "Live AI diag: reopened burst turnId=$turnId sub=$sub prevClosing=${cur?.closing} prevInt=${cur?.interrupted}"
                    }
                    val prev = cur ?: lastBurst
                    AudioBurst(sub, turnId, rate, question, answer, prev?.done).also {
                        activeBurst = it
                        lastBurst = it
                        it.start()
                    }
                }
            } ?: return
            reopenedMsg?.let(::say)
            burst.chunks.trySend(samples)
        }

        override fun finishAudio(turnId: String) {
            synchronized(lock) {
                val cur = activeBurst
                if (cur != null && cur.turnId == turnId) {
                    cur.closing = true
                    cur.chunks.close()
                }
            }
        }

        override suspend fun awaitAudioIdle() {
            val cur = synchronized(lock) { activeBurst } ?: return
            cur.closing = true
            cur.chunks.close()
            cur.done.await()
        }

        override fun interrupt() {
            val cur = synchronized(lock) { activeBurst.also { activeBurst = null } } ?: return
            cur.interrupted = true
            cur.closing = true
            cur.chunks.close()
            cur.abortTrack()
            cur.job?.cancel()
        }

        private inner class AudioBurst(
            val sub: String,
            val turnId: String,
            val rate: Int,
            @Volatile var question: String,
            @Volatile var answer: String,
            val previousDone: CompletableDeferred<Unit>?,
        ) {
            val chunks = Channel<ShortArray>(Channel.UNLIMITED)
            val done = CompletableDeferred<Unit>()
            private val trackLock = Any()
            private var activeTrack: AudioTrack? = null
            @Volatile var closing = false
            @Volatile var interrupted = false
            var job: Job? = null

            fun abortTrack() {
                val t = synchronized(trackLock) { activeTrack } ?: return
                pauseFlushSharedTrack(t)
            }

            fun start() {
                job = scope.launch {
                    try {
                        previousDone?.await()
                    } catch (e: CancellationException) {
                        done.complete(Unit)
                        throw e
                    }
                    if (interrupted) {
                        done.complete(Unit)
                        return@launch
                    }
                    if (liveAi.manual) {
                        val lNow = link
                        say("Live AI audio route: AudioTrack (manual=true s0=${lNow?.s0 != null} latestStream=${lNow?.latestStream?.ifEmpty { "empty" } ?: "nolink"})")
                        playViaAudioTrack()
                        return@launch
                    }
                    val encoder = runCatching { StreamingOpusEncoder(rate) }.getOrElse {
                        say("Live AI: no Opus encoder (${it.message})")
                        done.complete(Unit)
                        return@launch
                    }
                    val pendingPackets = ArrayDeque<OpusPacket>()
                    var headerSent = false
                    var openedLink: Link? = null
                    var openedMono = 0L
                    var startNs = 0L
                    var dueUs = 0L
                    var sentUs = 0L

                    suspend fun emitBatch(batch: List<OpusPacket>): Boolean {
                        if (!headerSent) {
                            openedMono = System.nanoTime() / 1_000_000
                            val l = openSubStream(sub, question, answer, openedMono) ?: return false
                            openedLink = l
                            startNs = System.nanoTime()
                            headerSent = true
                            sendSubFrame(l, batch, first = true, sub = sub, q = question, a = answer)
                        } else {
                            sendSubFrame(openedLink ?: return false, batch, first = false, sub = sub, q = question, a = answer)
                        }
                        val dur = batch.sumOf { it.durationUs }
                        dueUs += dur
                        sentUs += dur
                        val wait = dueUs / 1000 - (System.nanoTime() - startNs) / 1_000_000
                        if (wait > 0 && !interrupted) delay(wait)
                        return true
                    }

                    try {
                        for (pcm in chunks) {
                            if (interrupted) break
                            encoder.encode(pcm).forEach(pendingPackets::addLast)
                            while (pendingPackets.size >= 2 && !interrupted) {
                                val pair = listOf(pendingPackets.removeFirst(), pendingPackets.removeFirst())
                                if (!emitBatch(pair)) break
                            }
                        }
                        if (!interrupted) {
                            encoder.finish().forEach(pendingPackets::addLast)
                            while (pendingPackets.isNotEmpty() && !interrupted) {
                                val batch = if (pendingPackets.size >= 2) {
                                    listOf(pendingPackets.removeFirst(), pendingPackets.removeFirst())
                                } else {
                                    listOf(pendingPackets.removeFirst())
                                }
                                if (!emitBatch(batch)) break
                            }
                        }
                    } catch (_: CancellationException) {
                    } catch (e: Exception) {
                        say("Live AI: audio stream failed: ${e.message}")
                    } finally {
                        encoder.close()
                        val l = openedLink
                        if (headerSent && l != null) {
                            withContext(NonCancellable) {
                                runCatching { closeSubStream(l, sub, question, answer, openedMono) }
                                update(turnId) { it.copy(sentMs = it.sentMs + sentUs / 1000) }
                                setPhase(l, AssistantPhase.LISTENING)
                                if (answer.isNotBlank()) say("Live AI answered${if (interrupted) " (interrupted)" else ""}: \"$answer\"")
                            }
                        }
                        done.complete(Unit)
                    }
                }
            }

            /** Plays Gemini Live PCM directly over a reused AudioTrack to reduce turn latency and reconnect glitches. */
            private suspend fun playViaAudioTrack() {
                val comm = liveAi.usingCommAudio
                val acquired = acquireSharedTrack(rate, comm) ?: run {
                    done.complete(Unit)
                    return
                }
                val (track, reused) = acquired
                var sentSamples = 0L
                var trackBroken = false
                var chunkCount = 0
                var lastChunkAtMs = 0L
                var maxGapMs = 0L
                var minChunkMs = Int.MAX_VALUE
                var maxChunkMs = 0
                var lastStatLogMs = System.currentTimeMillis()
                val startUnderruns = runCatching { track.underrunCount }.getOrDefault(-1)
                val isCue = turnId.startsWith("cue-")
                val isLocalTtsTurn = activeLiveSession?.isUsingLocalTts == true
                val useAdaptiveSpeed = false
                var curSpeed = 1.0f
                var speedSupported = true
                var speedSwitches = 0
                var skippedSil = 0
                var lastSpeedChangeMs = 0L
                val l = link
                val am = context.getSystemService(android.media.AudioManager::class.java)
                if (!comm && am != null && am.mode == android.media.AudioManager.MODE_NORMAL) {
                    val mVol = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
                    val mMax = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
                    if (mMax > 0) lastNormalMusicVolRatio = mVol.toDouble() / mMax.toDouble()
                }
                maybeBoostLiveCallVolume(am, comm, isCue)
                val callVolHigh = comm && am != null && run {
                    val mx = am.getStreamMaxVolume(android.media.AudioManager.STREAM_VOICE_CALL)
                    mx > 0 && am.getStreamVolume(android.media.AudioManager.STREAM_VOICE_CALL) * 5 >= mx * 4
                }
                val gainVoiceId = if (isLocalTtsTurn) "local:${store.config.value.localTtsModel.ifBlank { "auto" }}:${store.config.value.localTtsVoice.ifBlank { "0" }}" else (activeLiveSession?.activeVoiceName ?: "default")
                val gainRoute = if (comm) "COMM" else "MEDIA"
                val turnGain = if (isCue) 1.0f else computeLiveVoiceGain(gainVoiceId, comm, callVolHigh)
                var gainSumSq = 0.0
                var gainActiveSamples = 0L
                if (reused) {
                    say("Live AI audio: rate=$rate usage=${if (comm) "COMM" else "MEDIA"} reused=true mode=${am?.mode}")
                } else {
                    val callVol = am?.getStreamVolume(android.media.AudioManager.STREAM_VOICE_CALL) ?: -1
                    val callMax = am?.getStreamMaxVolume(android.media.AudioManager.STREAM_VOICE_CALL) ?: -1
                    val musicVol = am?.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) ?: -1
                    val musicMax = am?.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC) ?: -1
                    val outs = am?.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)
                        ?.joinToString { "${it.type}:${it.productName}" }.orEmpty()
                    say("Live AI audio: rate=$rate usage=${if (comm) "COMM" else "MEDIA"} reused=false mode=${am?.mode} callVol=$callVol/$callMax musicVol=$musicVol/$musicMax outs=[$outs]")
                }
                try {
                    if (interrupted || isTrackReleased()) return
                    synchronized(trackLock) { activeTrack = track }
                    if (interrupted || isTrackReleased()) return
                    runCatching { if (android.os.Build.VERSION.SDK_INT >= 21) track.setVolume(1.0f) else @Suppress("DEPRECATION") track.setStereoVolume(1.0f, 1.0f) }
                    if (!reused || track.playState != AudioTrack.PLAYSTATE_PLAYING) track.play()
                    if (!useAdaptiveSpeed) {
                        runCatching {
                            val cfgPitch = store.config.value.translatePitch.coerceIn(0.90f, 1.10f)
                            val cfgSpeed = if (_translateMode.value && !isLocalTtsTurn) store.config.value.translateSpeed.coerceIn(0.85f, 1.25f) else 1.0f
                            if (!isLocalTtsTurn && (track.playbackParams.speed != cfgSpeed || track.playbackParams.pitch != cfgPitch)) {
                                runCatching {
                                    track.playbackParams = android.media.PlaybackParams().setSpeed(cfgSpeed).setPitch(cfgPitch)
                                }
                            }
                        }
                    }
                    val trRouted = runCatching { track.routedDevice?.let { "${it.type}:${it.productName}" } ?: "none" }.getOrDefault("err")
                    val commDev = runCatching { am?.communicationDevice?.let { "${it.type}:${it.productName}" } ?: "none" }.getOrDefault("err")
                    val trRate = runCatching { track.sampleRate }.getOrDefault(-1)
                    val trBuf = runCatching { track.bufferSizeInFrames }.getOrDefault(-1)
                    val trCap = runCatching { track.bufferCapacityInFrames }.getOrDefault(-1)
                    val trPbRate = runCatching { track.playbackRate }.getOrDefault(-1)
                    val trSid = runCatching { track.audioSessionId }.getOrDefault(-1)
                    val trUnd = runCatching { track.underrunCount }.getOrDefault(-1)
                    say("Live AI audioHw: turn=${if (turnId.startsWith("cue-")) "cue" else "model"} reused=$reused sid=$trSid rate=$trRate pbRate=$trPbRate bufF=$trBuf capF=$trCap underrunAbs=$trUnd routed=[$trRouted] commDev=[$commDev]")
                    if (!isCue) {
                        say("Live AI gain: voice=$gainVoiceId route=$gainRoute mult=${String.format(Locale.US, "%.2f", turnGain)} refRms=${currentRefVoiceRms().toInt()} voiceRms=${readStoredVoiceRms(gainVoiceId)?.toInt() ?: -1}")
                    }
                    l?.let { setPhase(it, AssistantPhase.SPEAKING) }
                    val slice = (rate / 20).coerceAtLeast(1024)
                    if (!useAdaptiveSpeed) {
                        val alreadyPaddedCue = turnId.startsWith("cue-tts-") || turnId.startsWith("cue-cam-")
                        val idleMs = if (lastAudioWriteEndedAtMs > 0L) System.currentTimeMillis() - lastAudioWriteEndedAtMs else Long.MAX_VALUE
                        val preRollMs = if (alreadyPaddedCue) 0 else when {
                            !reused -> 220
                            idleMs >= 650L -> 140
                            else -> 0
                        }
                        if (preRollMs > 0 && !interrupted) {
                            val wakePad = ShortArray(rate * preRollMs / 1000)
                            val padWritten = withContext(Dispatchers.IO) {
                                track.write(wakePad, 0, wakePad.size, AudioTrack.WRITE_BLOCKING)
                            }
                            if (padWritten < 0) trackBroken = true
                        }
                        if (!trackBroken) for (pcm in chunks) {
                            if (interrupted) break
                            if (pcm.isEmpty()) continue
                            val chunkNow = System.currentTimeMillis()
                            if (lastChunkAtMs > 0L) {
                                val gap = chunkNow - lastChunkAtMs
                                if (gap > maxGapMs) maxGapMs = gap
                            }
                            lastChunkAtMs = chunkNow
                            chunkCount++
                            val cMs = (pcm.size * 1000L / rate.coerceAtLeast(1)).toInt()
                            if (cMs < minChunkMs) minChunkMs = cMs
                            if (cMs > maxChunkMs) maxChunkMs = cMs
                            if (!isCue && chunkNow - lastStatLogMs >= 5_000L) {
                                lastStatLogMs = chunkNow
                                val curU = runCatching { track.underrunCount }.getOrDefault(-1)
                                val deltaU = if (startUnderruns >= 0 && curU >= 0) curU - startUnderruns else -1
                                val sentMsNow = sentSamples * 1000L / rate.coerceAtLeast(1)
                                say("Live AI audioStat: sentMs=$sentMsNow chunks=$chunkCount chunkMs=$minChunkMs..$maxChunkMs underruns=$deltaU maxGapMs=$maxGapMs")
                            }
                            if (!isCue) {
                                val (sq, cnt) = measureActiveChunkEnergy(pcm)
                                if (cnt > 0L) {
                                    gainSumSq += sq
                                    gainActiveSamples += cnt
                                }
                            }
                            val outPcm = if (!isCue && kotlin.math.abs(turnGain - 1.0f) >= 0.02f) {
                                applyGainSoftLimit(pcm, turnGain)
                            } else {
                                pcm
                            }
                            var off = 0
                            while (off < outPcm.size && !interrupted) {
                                val count = minOf(slice, outPcm.size - off)
                                val written = withContext(Dispatchers.IO) {
                                    track.write(outPcm, off, count, AudioTrack.WRITE_BLOCKING)
                                }
                                if (written < 0) {
                                    trackBroken = true
                                    break
                                }
                                if (written == 0) break
                                off += written
                                sentSamples += written
                            }
                            if (trackBroken) break
                        }
                        if (sentSamples > 0L) lastAudioWriteEndedAtMs = System.currentTimeMillis()
                        if (!isCue && !trackBroken && gainActiveSamples >= (rate.toLong() * 6L) / 10L) {
                            updateLiveVoiceRms(gainVoiceId, gainRoute, kotlin.math.sqrt(gainSumSq / gainActiveSamples), callVolHigh)
                        }
                    } else {
                        withContext(Dispatchers.IO) {
                            val targetSpeed = 1.25f
                            val catchupSpeed = 1.45f
                            val prebufferFrames = (rate.toLong() * 350L) / 1000L
                            val prebufferMaxWaitMs = 265L
                            val speedUpMs = 340L
                            val speedDownMs = 190L
                            val catchupMs = 800L
                            var trimmedMsTotal = 0L

                            fun trimOnsetSilence(pcm: ShortArray): ShortArray {
                                val maxTrim = (rate * 140) / 1000
                                val pad = (rate * 8) / 1000
                                val limit = minOf(pcm.size, maxTrim + pad)
                                var firstActive = -1
                                for (i in 0 until limit) {
                                    if (kotlin.math.abs(pcm[i].toInt()) >= 160) {
                                        firstActive = i
                                        break
                                    }
                                }
                                val cut = if (firstActive < 0) {
                                    minOf(maxTrim, (pcm.size - (rate * 110) / 1000).coerceAtLeast(0))
                                } else {
                                    (firstActive - pad).coerceIn(0, maxTrim)
                                }
                                if (cut <= (rate * 15) / 1000 || cut >= pcm.size) return pcm
                                trimmedMsTotal += (cut * 1000L) / rate.coerceAtLeast(1)
                                return pcm.copyOfRange(cut, pcm.size)
                            }
                            val maxTrackFrames = if (trCap > 0) trCap.toLong() * 2L else rate.toLong()
                            val kotlinQueue = kotlin.collections.ArrayDeque<ShortArray>()
                            var headChunk: ShortArray? = null
                            var headOff = 0
                            var kotlinQueuedFrames = 0L
                            var inTrackFrames = 0L
                            var lastHead = runCatching { track.playbackHeadPosition.toLong() and 0xFFFFFFFFL }.getOrDefault(0L)
                            var burstActive = false
                            var playingBurst = false
                            var burstStartMs = 0L
                            var consecQuiet = 0
                            var inputClosed = false

                            fun isQuietChunk(pcm: ShortArray): Boolean {
                                var peak = 0
                                var sumSq = 0.0
                                for (sample in pcm) {
                                    val v = kotlin.math.abs(sample.toInt())
                                    if (v > peak) peak = v
                                    sumSq += v.toDouble() * v.toDouble()
                                }
                                val rms = kotlin.math.sqrt(sumSq / pcm.size.coerceAtLeast(1))
                                return rms < 40.0 && peak < 180
                            }

                            fun startBurstPlayback() {
                                playingBurst = true
                                if (track.playState != AudioTrack.PLAYSTATE_PLAYING) runCatching { track.play() }
                                lastHead = runCatching { track.playbackHeadPosition.toLong() and 0xFFFFFFFFL }.getOrDefault(0L)
                                inTrackFrames = 0L
                            }

                            fun updatePlaybackHead() {
                                val curHead = runCatching { track.playbackHeadPosition.toLong() and 0xFFFFFFFFL }.getOrDefault(lastHead)
                                val delta = (curHead - lastHead) and 0xFFFFFFFFL
                                lastHead = curHead
                                if (delta in 1L..(rate.toLong() * 5L)) {
                                    inTrackFrames = (inTrackFrames - delta).coerceIn(0L, maxTrackFrames)
                                }
                            }

                            fun applySpeed(want: Float, force: Boolean = false) {
                                if (!speedSupported) return
                                if (!force && kotlin.math.abs(want - curSpeed) < 0.01f) return
                                val nowMs = System.currentTimeMillis()
                                if (!force && want > 1.0f && nowMs - lastSpeedChangeMs < 200L) return
                                val applied = runCatching {
                                    track.playbackParams = android.media.PlaybackParams()
                                        .setSpeed(want).setPitch(1.0f)
                                        .setAudioFallbackMode(android.media.PlaybackParams.AUDIO_FALLBACK_MODE_FAIL)
                                    track.playbackParams.speed
                                }.recoverCatching {
                                    track.playbackParams = android.media.PlaybackParams().setSpeed(want).setPitch(1.0f)
                                    track.playbackParams.speed
                                }
                                applied.onSuccess { actual ->
                                    if (kotlin.math.abs(want - curSpeed) >= 0.01f) speedSwitches++
                                    curSpeed = actual
                                    lastSpeedChangeMs = nowMs
                                    if (speedSwitches <= 8 || force) {
                                        val bufMsNow = (kotlinQueuedFrames + inTrackFrames) * 1000L / rate.coerceAtLeast(1)
                                        say("Live AI speed: want=$want actual=$actual bufMs=$bufMsNow sw=$speedSwitches")
                                    }
                                }.onFailure { err ->
                                    speedSupported = false
                                    curSpeed = 1.0f
                                    say("Live AI speed: unsupported (${err.javaClass.simpleName}: ${err.message}); staying 1.0x")
                                }
                            }

                            fun handleIncoming(pcm: ShortArray) {
                                if (pcm.isEmpty()) return
                                val chunkNow = System.currentTimeMillis()
                                if (lastChunkAtMs > 0L) {
                                    val gap = chunkNow - lastChunkAtMs
                                    if (gap > maxGapMs) maxGapMs = gap
                                }
                                lastChunkAtMs = chunkNow
                                chunkCount++
                                val cMs = (pcm.size * 1000L / rate.coerceAtLeast(1)).toInt()
                                if (cMs < minChunkMs) minChunkMs = cMs
                                if (cMs > maxChunkMs) maxChunkMs = cMs
                                if (chunkNow - lastStatLogMs >= 5_000L) {
                                    lastStatLogMs = chunkNow
                                    val curU = runCatching { track.underrunCount }.getOrDefault(-1)
                                    val deltaU = if (startUnderruns >= 0 && curU >= 0) curU - startUnderruns else -1
                                    val sentMsNow = sentSamples * 1000L / rate.coerceAtLeast(1)
                                    val spdStr = String.format(java.util.Locale.US, "%.2f", curSpeed)
                                    say("Live AI audioStat: sentMs=$sentMsNow chunks=$chunkCount chunkMs=$minChunkMs..$maxChunkMs underruns=$deltaU maxGapMs=$maxGapMs spd=$spdStr sw=$speedSwitches skipSil=$skippedSil trimMs=$trimmedMsTotal")
                                }
                                if (!isQuietChunk(pcm)) {
                                    consecQuiet = 0
                                    val effective = if (!burstActive) {
                                        burstActive = true
                                        playingBurst = false
                                        burstStartMs = chunkNow
                                        trimOnsetSilence(pcm)
                                    } else {
                                        pcm
                                    }
                                    kotlinQueue.addLast(effective)
                                    kotlinQueuedFrames += effective.size
                                } else {
                                    consecQuiet++
                                    if (burstActive && consecQuiet == 1) {
                                        kotlinQueue.addLast(pcm)
                                        kotlinQueuedFrames += pcm.size
                                        if (!playingBurst) startBurstPlayback()
                                    } else {
                                        skippedSil++
                                    }
                                }
                            }

                            say("Live AI speed: enabled target=$targetSpeed catchup=$catchupSpeed prebufMs=350 trimOnset=140ms")
                            while (!interrupted && !trackBroken) {
                                val first: ShortArray? = if (!inputClosed) {
                                    if (!burstActive && headChunk == null && kotlinQueue.isEmpty()) {
                                        val res = chunks.receiveCatching()
                                        if (res.isClosed) { inputClosed = true; null } else res.getOrNull()
                                    } else {
                                        val imm = chunks.tryReceive()
                                        if (imm.isSuccess) imm.getOrNull()
                                        else if (imm.isClosed) { inputClosed = true; null }
                                        else {
                                            val polled = kotlinx.coroutines.withTimeoutOrNull(25L) { chunks.receiveCatching() }
                                            if (polled != null) {
                                                if (polled.isClosed) { inputClosed = true; null } else polled.getOrNull()
                                            } else null
                                        }
                                    }
                                } else null
                                if (first != null) handleIncoming(first)
                                while (!inputClosed && !interrupted) {
                                    val more = chunks.tryReceive()
                                    if (more.isSuccess) more.getOrNull()?.let { handleIncoming(it) }
                                    else {
                                        if (more.isClosed) inputClosed = true
                                        break
                                    }
                                }
                                if (interrupted) break
                                if (inputClosed && headChunk == null && kotlinQueue.isEmpty()) break

                                val now = System.currentTimeMillis()
                                if (burstActive && !playingBurst) {
                                    if (inputClosed || kotlinQueuedFrames >= prebufferFrames || (now - burstStartMs) >= prebufferMaxWaitMs) {
                                        startBurstPlayback()
                                    }
                                }

                                if (playingBurst) {
                                    updatePlaybackHead()
                                    val bufMsBefore = (kotlinQueuedFrames + inTrackFrames) * 1000L / rate.coerceAtLeast(1)
                                    val want = when {
                                        bufMsBefore >= catchupMs -> catchupSpeed
                                        bufMsBefore >= speedUpMs -> targetSpeed
                                        bufMsBefore <= speedDownMs -> 1.0f
                                        else -> curSpeed
                                    }
                                    applySpeed(want)

                                    var trackFull = false
                                    while (!interrupted && !trackBroken) {
                                        val arr = headChunk ?: if (kotlinQueue.isNotEmpty()) {
                                            kotlinQueue.removeFirst().also { headChunk = it; headOff = 0 }
                                        } else break
                                        val count = minOf(slice, arr.size - headOff)
                                        val written = track.write(arr, headOff, count, AudioTrack.WRITE_NON_BLOCKING)
                                        if (written < 0) { trackBroken = true; break }
                                        if (written == 0) { trackFull = true; break }
                                        headOff += written
                                        sentSamples += written
                                        inTrackFrames = (inTrackFrames + written).coerceAtMost(maxTrackFrames)
                                        kotlinQueuedFrames = (kotlinQueuedFrames - written).coerceAtLeast(0L)
                                        if (headOff >= arr.size) { headChunk = null; headOff = 0 }
                                    }
                                    if (trackBroken || interrupted) break

                                    updatePlaybackHead()
                                    val bufMsAfter = (kotlinQueuedFrames + inTrackFrames) * 1000L / rate.coerceAtLeast(1)
                                    if (bufMsAfter <= speedDownMs && curSpeed > 1.0f) applySpeed(1.0f)
                                    if (!inputClosed && headChunk == null && kotlinQueue.isEmpty() && consecQuiet >= 2) {
                                        applySpeed(1.0f)
                                        burstActive = false
                                        playingBurst = false
                                        inTrackFrames = 0L
                                    } else if (inputClosed && trackFull) {
                                        kotlinx.coroutines.delay(25L)
                                    }
                                }
                            }
                        }
                    }
                } catch (_: CancellationException) {
                } catch (e: Exception) {
                    trackBroken = true
                    say("Live AI: local audio playout failed: ${e.message}")
                } finally {
                    withContext(NonCancellable) {
                        val t = synchronized(trackLock) { activeTrack.also { activeTrack = null } }
                        if (t != null && interrupted) {
                            pauseFlushSharedTrack(t)
                        }
                        if (useAdaptiveSpeed && !trackBroken && !isTrackReleased() && kotlin.math.abs(curSpeed - 1.0f) >= 0.01f) {
                            runCatching {
                                track.playbackParams = android.media.PlaybackParams().setSpeed(1.0f).setPitch(1.0f)
                            }
                        }
                        val hasQueuedNext = synchronized(lock) { activeBurst !== this@AudioBurst && activeBurst != null }
                        if (!interrupted && !trackBroken && sentSamples > 0L && !hasQueuedNext) delay(280L)
                        if (chunkCount > 0 && !turnId.startsWith("cue-")) {
                            val endU = runCatching { track.underrunCount }.getOrDefault(-1)
                            val deltaU = if (startUnderruns >= 0 && endU >= 0) endU - startUnderruns else -1
                            val sentMsFinal = sentSamples * 1000L / rate.coerceAtLeast(1)
                            say("Live AI audioStat (end): rate=$rate sentMs=$sentMsFinal chunks=$chunkCount chunkMs=$minChunkMs..$maxChunkMs underruns=$deltaU underrunAbs=$endU maxGapMs=$maxGapMs spd=${String.format(java.util.Locale.US, "%.2f", curSpeed)} sw=$speedSwitches skipSil=$skippedSil")
                        }
                        finishSharedTrackUse(track, drop = trackBroken)
                        synchronized(lock) { if (lastBurst === this@AudioBurst) lastBurst = null }
                        val sentMs = sentSamples * 1000L / rate
                        if (sentMs > 0) update(turnId) { it.copy(sentMs = it.sentMs + sentMs) }
                        l?.let { if (!hasQueuedNext) setPhase(it, AssistantPhase.LISTENING) }
                        if (answer.isNotBlank()) say("Live AI answered${if (interrupted) " (interrupted)" else ""}: \"$answer\"")
                    }
                    done.complete(Unit)
                }
            }
        }

        private suspend fun openSubStream(sub: String, q: String, a: String, mono: Long): Link? {
            val l = link ?: return null
            val m0 = l.m0 ?: return null
            val s0 = l.s0 ?: return null
            preamble(l, sub, q.ifEmpty { "…" }, a.ifEmpty { "…" })
            val e388 = ThriftWriter().i64(1, System.currentTimeMillis()).i64(2, mono).str(3, sub).done()
            l.mux.send(m0, netEvent(EV_TTS_START_INFO, e388), messageType = MT_NET_EVENT)
            delay(20)
            val streamId = l.streamIds[sub] ?: l.latestStream
            val header = (if (streamId.isNotEmpty()) Wire.fieldString(1, streamId) else ByteArray(0)) +
                Wire.fieldString(2, sub) + Wire.fieldVarint(4, 1) + Wire.fieldVarint(7, 1) + Wire.fieldVarint(19, 1)
            if (streamId.isEmpty()) say("Live AI: no stream id from the glasses; audio may not play")
            l.mux.send(s0, header, messageType = MT_STREAM_HEADER)
            setPhase(l, AssistantPhase.SPEAKING)
            return l
        }

        private suspend fun sendSubFrame(l: Link, packets: List<OpusPacket>, first: Boolean, sub: String, q: String, a: String) {
            val s0 = checkNotNull(l.s0)
            val m0 = checkNotNull(l.m0)
            val frame = packets.fold(ByteArray(0)) { acc, p ->
                acc + ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(p.data.size).array() + p.data
            }
            if (first) {
                l.mux.send(s0, frame, messageType = MT_STREAM_AUDIO)
                if (l.simplified) {
                    sendNetEvent(l, m0, netEvent(EV_VOICE_ACTION_RESPONSE, varm(sub, q.ifEmpty { "…" }, a.ifEmpty { "…" })))
                }
            } else {
                // Bare header: tagged with type 0, only the first 40 ms would ever play.
                l.mux.send(s0, frame)
            }
        }

        private suspend fun closeSubStream(l: Link, sub: String, q: String, a: String, mono: Long) {
            val s0 = l.s0 ?: return
            val m0 = l.m0 ?: return
            delay(150); l.mux.send(s0, ByteArray(0), messageType = MT_STREAM_END)
            if (!l.simplified) {
                sendNetEvent(l, m0, netEvent(EV_VOICE_ACTION_RESPONSE, varm(sub, q.ifEmpty { "…" }, a.ifEmpty { "…" })))
            }
            val e389 = ThriftWriter().i64(1, System.currentTimeMillis()).i64(2, mono).i64(3, 7000).str(4, sub).done()
            for (event in listOf(netEvent(EV_TTS_END_INFO, e389), answerAlive(mono))) {
                l.mux.send(m0, event, messageType = MT_NET_EVENT)
                delay(20)
            }
        }
    }

    /** [jpeg] as [turn]'s photo, in the diary once it is on disk. */
    private fun keepPhoto(turn: String, jpeg: ByteArray) {
        val file = File(photos, "$turn.jpg")
        if (runCatching { photos.mkdirs(); file.writeBytes(jpeg) }.isSuccess) update(turn) { it.copy(image = file.path) }
    }

    /** [wav] as [turn]'s question audio, in the diary once it is on disk. */
    private fun keepAudio(turn: String, wav: ByteArray) {
        val file = File(audioDir, "$turn.wav")
        if (runCatching { audioDir.mkdirs(); file.writeBytes(wav) }.isSuccess) update(turn) { it.copy(audio = file.path) }
    }

    /** Why a home-network model can't be reached on Android 17 without the local network permission (#184), or "". */
    private fun lanHint(error: Throwable): String {
        if (Build.VERSION.SDK_INT < 37 || context.checkSelfPermission(LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED) return ""
        val words = generateSequence(error) { it.cause }.joinToString(" ") { it.message.orEmpty() }
        return if (HOME_ADDRESS.containsMatchIn(words)) ". Visor may not use the local network: allow it in Settings > Meta AI" else ""
    }

    /**
     * The photo for a visual question: inline in the request, or the file the glasses send over
     * airship. If they did not take one, ask with RemoteImageCaptureRequest (73); they answer 74
     * with the image's id and then send the file.
     */
    private suspend fun photo(l: Link, interaction: String, visual: Visual): ByteArray? {
        // Enabled, the flag may keep the glasses from taking the photo; the log reports it as a possible cause, not a
        // proven one.
        val killswitch = l.onFrameKillswitch[interaction]?.toString() ?: "absent"
        say("Photo for the question: imageUuid ${present(visual.imageUuid)}, captureHandle ${present(visual.captureHandle)}, " +
            "inline ${visual.inline?.let { "${it.size} bytes" } ?: "none"}, MMAI_ONFRAME_KILLSWITCH $killswitch")
        glassesPhotos.take(visual.imageUuid)?.let { bytes ->
            toModelJpeg(bytes, maxSide = 2048, quality = 90)?.let {
                say("The photo had come already on svc53, ${bytes.size / 1000} KB")
                return it
            }
        }
        visual.inline?.let { bytes ->
            toModelJpeg(bytes, maxSide = 2048, quality = 90)?.let {
                say("The photo came inside the request, ${bytes.size / 1000} KB")
                return it
            }
        }
        val waiting = PendingImage(interaction)
        pending = waiting
        try {
            early?.let { offerEarly(it) }
            if (waiting.image.isCompleted) return waiting.image.await()
            if (!visual.glassesCaptured) {
                val m0 = l.m0 ?: return null
                val request = ThriftWriter().bool(1, false).bool(2, true).bool(3, false).str(4, interaction).done()
                val failed = runCatching { l.mux.send(m0, netEvent(EV_REMOTE_IMAGE_CAPTURE_REQUEST, request), messageType = MT_NET_EVENT) }.exceptionOrNull()
                if (failed != null) {
                    say("Could not ask the glasses for a photo: ${failed.message}")
                    return null
                }
                say("Asked the glasses for a photo with ev73 ${request.toHexString()}")
            } else {
                say("The glasses took a photo (${visual.imageUuid.ifEmpty { visual.captureHandle }}); waiting for it")
            }
            val image = withTimeoutOrNull(PHOTO_WAIT_MS) { waiting.image.await() }
            if (image == null) {
                // The flag may block the photo, but it is no proof: say so on the line that reports the miss, not only
                // in the code.
                val mayBlock = if (killswitch == "true") {
                    ". MMAI_ONFRAME_KILLSWITCH is true, which may block assistant photos: assistant_on_sn.mmai_onframe_killswitch in Settings > Advanced > Feature flags"
                } else {
                    ""
                }
                say("No photo arrived in ${PHOTO_WAIT_MS / 1000} s; during the wait svc53 ${waiting.count("svc53")}, " +
                    "airship ${waiting.count("airship")}, ev74 ${waiting.count("ev74")}, ev65 ${waiting.count("ev65")}$mayBlock")
            }
            return image
        } finally {
            if (pending === waiting) pending = null
        }
    }

    /** Hand [bytes] to the question waiting for a photo; true once it has one. */
    private fun offerImage(bytes: ByteArray, from: String): Boolean {
        val waiting = pending ?: return false
        if (waiting.image.isCompleted) return true
        val jpeg = toModelJpeg(bytes, maxSide = 2048, quality = 90)
        if (jpeg == null) {
            say("A file of ${bytes.size / 1000} KB from $from is not an image I can read: ${hex(bytes)}")
            return false
        }
        if (waiting.image.complete(jpeg)) {
            val rawOpts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            val encOpts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            runCatching { android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, rawOpts) }
            runCatching { android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, encOpts) }
            val rawFmt = rawOpts.outMimeType?.substringAfter("/") ?: "?"
            val sig = bytes.take(12).joinToString("") { "%02x".format(it) }
            say("Got the photo from $from, ${bytes.size / 1000} KB (raw=${rawOpts.outWidth}x${rawOpts.outHeight} $rawFmt ${bytes.size}B sig=$sig -> enc=${encOpts.outWidth}x${encOpts.outHeight} ${jpeg.size}B)")
        }
        return true
    }

    // Used once: a later question must not get it.
    private fun offerEarly(got: EarlyImage) {
        if (offerImage(got.bytes, got.from) && early === got) early = null
    }

    /**
     * Speak [text] as [interaction]'s answer in the voice chosen; with [listen] false the glasses stop listening after
     * it. The milliseconds of audio sent, 0 in the glasses' voice.
     */
    private suspend fun deliver(
        l: Link, interaction: String, transcript: String, text: String, listen: Boolean = true, live: Boolean = false,
        heardAudio: Boolean = false, diaryTurnId: String = interaction, turnToken: Long = turnSeq.get(),
        speculativeTts: SpeculativeTtsPipeline? = null, turnStartedAtMs: Long = 0L, ttftMs: Long = -1L,
    ): Long {
        // A typed or handwritten question has no stream id for the phone's voice. The glasses' own voice speaks only their language.
        val written = l.typedOf.containsKey(interaction) || interaction in l.written
        val c = store.config.value
        val partner = interaction in l.partnerTurns
        val answerLocale = if (heardAudio) detectedLocale(text, spoken(l)) else spoken(l)
        val sameLanguage = answerLocale.language == l.glassesLocale.language
        val ownVoice = c.tts == TtsPath.GLASSES && !l.foreign && c.speechLanguage.isEmpty() && sameLanguage
        if ((text.isEmpty() && partner) || (!l.sessionTurn && (written || ownVoice))) {
            speculativeTts?.abortAndJoin(preempted = false)
            speakOnGlasses(l, interaction, transcript, text, listen, turnToken = turnToken)
            return 0
        }
        // A session turn ends on the VARM; there, and in Live AI, ev60 would end the whole session. A typed one ends on its card.
        val card = if (written && display() && text.isNotEmpty()) answerCard(text) else null
        val complete = written || (!l.sessionTurn && !live && !partner)
        if ((c.tts == TtsPath.LOCAL || c.tts == TtsPath.EDGE) && text.isNotBlank()) {
            return deliverChunkedStreaming(
                l, interaction, transcript, text, answerLocale, complete, listen, card, diaryTurnId, turnToken, live,
                speculativeTts = speculativeTts, turnStartedAtMs = turnStartedAtMs, ttftMs = ttftMs,
            )
        }
        speculativeTts?.abortAndJoin(preempted = false)
        val packets = synthesise(text, answerLocale)
        stream(
            l, interaction, transcript, text, packets,
            complete = complete, listen = listen, card = card,
            diaryTurnId = diaryTurnId, turnToken = turnToken, isLive = live,
        )
        return packets.sumOf { it.durationUs } / 1000
    }

    /** The language [text] is written in when it clearly differs from [fallback], so a multilingual reply speaks in its own tongue. */
    private suspend fun detectedLocale(text: String, fallback: Locale): Locale = withContext(Dispatchers.Default) {
        if (text.isBlank()) return@withContext fallback
        val scripts = text.codePoints().mapToObj(Character.UnicodeScript::of).toArray()
        when {
            scripts.any { it == Character.UnicodeScript.HIRAGANA || it == Character.UnicodeScript.KATAKANA } ->
                return@withContext if (fallback.language == "ja") fallback else Locale.JAPANESE
            scripts.any { it == Character.UnicodeScript.HANGUL } ->
                return@withContext if (fallback.language == "ko") fallback else Locale.KOREAN
            scripts.any { it == Character.UnicodeScript.HAN } ->
                return@withContext if (fallback.language == "zh") fallback else Locale.SIMPLIFIED_CHINESE
            scripts.any { it == Character.UnicodeScript.CYRILLIC } ->
                if (fallback.language !in setOf("ru", "uk")) return@withContext Locale.forLanguageTag("ru-RU")
            scripts.any { it == Character.UnicodeScript.ARABIC } ->
                return@withContext if (fallback.language == "ar") fallback else Locale.forLanguageTag("ar-SA")
            scripts.any { it == Character.UnicodeScript.HEBREW } ->
                return@withContext if (fallback.language == "he") fallback else Locale.forLanguageTag("he-IL")
            scripts.any { it == Character.UnicodeScript.DEVANAGARI } ->
                return@withContext if (fallback.language == "hi") fallback else Locale.forLanguageTag("hi-IN")
            scripts.any { it == Character.UnicodeScript.THAI } ->
                return@withContext if (fallback.language == "th") fallback else Locale.forLanguageTag("th-TH")
            scripts.any { it == Character.UnicodeScript.GREEK } ->
                return@withContext if (fallback.language == "el") fallback else Locale.forLanguageTag("el-GR")
        }
        if (text.length < 12) return@withContext fallback
        runCatching {
            val detected = context.getSystemService(TextClassificationManager::class.java)?.textClassifier
                ?.detectLanguage(TextLanguage.Request.Builder(text).build()) ?: return@withContext fallback
            if (detected.localeHypothesisCount == 0) return@withContext fallback
            val top = detected.getLocale(0)
            if (detected.getConfidenceScore(top) >= 0.75f) top.toLocale() else fallback
        }.getOrDefault(fallback)
    }

    /** The answer as audio: Cloud/Gemini TTS whenever selected or configured, with no silent fallback to phone TTS. */
    private suspend fun synthesizeLocalLive(
        text: String,
        speed: Float = store.config.value.localTtsSpeed,
    ): SpeechPcm {
        val c = store.config.value
        return LocalTtsManager.synthesize(
            context, c.localTtsModel, c.localTtsVoice, text,
            speedMultiplier = speed,
            numStepsOverride = c.localTtsNumSteps,
            pitchMultiplier = c.localTtsPitch,
        )
    }

    private suspend fun speakPhone(text: String, locale: Locale): List<OpusPacket> {
        val c = store.config.value
        return voice.speak(
            text = text,
            locale = locale,
            enginePackage = c.phoneTtsEngine,
            voiceName = c.phoneTtsVoice,
            speed = c.phoneTtsSpeed,
            pitch = c.phoneTtsPitch,
        )
    }

    private suspend fun synthesise(text: String, locale: Locale): List<OpusPacket> {
        val c = store.config.value
        if (c.tts == TtsPath.EDGE) {
            try {
                val audio = withTimeoutOrNull(12_000L) {
                    EdgeTtsClient.synthesize(
                        text = text,
                        voice = c.edgeTtsVoice,
                        speed = c.edgeTtsSpeed,
                        pitch = c.edgeTtsPitch,
                    )
                } ?: throw SpeechError("no answer in 12 s")
                say("Speech: ${text.length} characters from edge ${c.edgeTtsVoice.ifBlank { DEFAULT_EDGE_KOREAN_VOICE }} (${EdgeTtsClient.lastStats})")
                return voice.encode(audio)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                say("Speech: edge TTS failed (${error.message}); falling back to offline/phone TTS")
                try {
                    val localAudio = LocalTtsManager.synthesize(
                        context, c.localTtsModel, c.localTtsVoice, text,
                        speedMultiplier = c.localTtsSpeed,
                        numStepsOverride = c.localTtsNumSteps,
                        pitchMultiplier = c.localTtsPitch,
                    )
                    say("Speech: edge fallback used local ${c.localTtsModel.ifBlank { "auto" }}")
                    return voice.encode(localAudio)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    return speakPhone(text, locale)
                }
            }
        }
        if (c.tts == TtsPath.LOCAL) {
            try {
                val audio = LocalTtsManager.synthesize(context, c.localTtsModel, c.localTtsVoice, text, speedMultiplier = c.localTtsSpeed, numStepsOverride = c.localTtsNumSteps, pitchMultiplier = c.localTtsPitch)
                val encStartMs = System.currentTimeMillis()
                val encoded = voice.encode(audio)
                val encMs = System.currentTimeMillis() - encStartMs
                say("Speech: ${text.length} characters from local ${c.localTtsModel.ifBlank { "auto" }} (sid=${c.localTtsVoice.ifBlank { "0" }}, ${audio.synthStats}, encMs=$encMs)")
                return encoded
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                say("Speech: local TTS failed (${error.message}); falling back to phone TTS")
                return speakPhone(text, locale)
            }
        }
        val cloudReady = c.ttsModel.isNotBlank() && (
            if (isGeminiTts(c.ttsBaseUrl, c.ttsModel)) effectiveGeminiTtsKey(c).isNotBlank()
            else c.ttsBaseUrl.isNotBlank()
            )
        if (c.tts != TtsPath.PHONE && c.tts != TtsPath.EDGE && (c.tts == TtsPath.CLOUD || cloudReady)) {
            try {
                val audio = withTimeoutOrNull(CLOUD_SPEECH_WAIT_MS) { cloudSpeech(c, text) }
                    ?: throw SpeechError("no answer in ${CLOUD_SPEECH_WAIT_MS / 1000} s")
                say("Speech: ${text.length} characters from ${c.ttsModel}")
                return voice.encode(audio)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                say("Speech: cloud TTS failed (${error.message}); falling back to phone TTS")
            }
        }
        say("Speech: using phone TTS (tts=${c.tts}, foreign=${link?.foreign}, speechLang=${c.speechLanguage.ifEmpty { "auto" }}, sessionTurn=${link?.sessionTurn})")
        return speakPhone(text, locale)
    }

    /** ev71, ev52 and ev342, with explicit NetEvent types for partner turns and tagged type 0 otherwise. */
    private suspend fun preamble(l: Link, interaction: String, transcript: String, text: String) {
        val m0 = checkNotNull(l.m0)
        val responseType = if (interaction in l.partnerTurns) MT_NET_EVENT else 0
        val e71 = ThriftWriter().str(1, interaction).done()
        val e52 = ThriftWriter().str(1, transcript.ifEmpty { text }).i32(2, 0).str(4, "").bool(7, false).str(8, interaction).done()
        val e342 = ThriftWriter().str(1, interaction).bool(2, false).str(3, REPLY_INTENT).bool(4, false).done()
        for ((type, event, body) in listOf(
            Triple(MT_NET_EVENT, EV_START_OF_USER_SPEECH, e71),
            Triple(responseType, EV_FINAL_TRANSCRIPTION, e52),
            Triple(responseType, EV_ON_PHONE_UNDERSTANDING, e342),
        )) {
            if (event == EV_START_OF_USER_SPEECH && interaction in l.partnerTurns) continue
            sendNetEvent(l, m0, netEvent(event, body), type)
            delay(20)
        }
    }

    /**
     * The answer in the glasses' own voice: a VARM that streams nothing, then ev60 with the text, which is what makes
     * them speak it with their own TTS.
     */
    private suspend fun speakOnGlasses(
        l: Link, interaction: String, transcript: String, text: String, listen: Boolean = true, turnToken: Long = turnSeq.get(),
    ) {
        val m0 = checkNotNull(l.m0)
        val partner = interaction in l.partnerTurns
        check(!partner || (link === l && l.partnerCanAnswer(interaction))) { "The glasses closed this 3p turn before the answer" }
        if (interaction in l.preempted || turnSeq.get() != turnToken) throw CancellationException("preempted before speakOnGlasses")
        if (!partner) preamble(l, interaction, transcript, text)
        setPhase(l, AssistantPhase.SPEAKING)
        l.lastAnswerAsked = listen && ASKS.containsMatchIn(text)
        val voiceId = glassesVoice()
        val card = if (display() && text.isNotEmpty()) answerCard(text) else null
        val answer = netEvent(EV_VOICE_ACTION_RESPONSE, varm(interaction, transcript, text, onGlasses = true, voiceId = voiceId, card = card != null))
        val complete = voiceComplete(interaction, text, listen, card)
        // Without simplified forwarding the VARM is acted on as it lands, so the text must be there before it.
        val events = when {
            partner -> listOf(answer)
            l.simplified -> listOf(answer, complete)
            else -> listOf(complete, answer)
        }
        if (text.isNotEmpty()) l.isTtsStreaming = true
        try {
            for (event in events) {
                sendNetEvent(l, m0, event)
                delay(20)
            }
            if (partner && text.isEmpty() && !listen) {
                delay(80)
                val sid = l.sessionOf[interaction].orEmpty()
                if (sid.isNotEmpty() && sid != interaction) {
                    sendNetEvent(l, m0, voiceComplete(sid, "", listen = false, card = null))
                    val drop = ThriftWriter().str(1, "TurnEnded").i32(2, 0).i32(3, 1)
                    if (display()) drop.str(4, sid)
                    l.mux.send(m0, netEvent(EV_KEEP_AIR_SESSION_ALIVE, drop.done()), messageType = MT_NET_EVENT)
                    say("3p: closed session $sid after silent turn $interaction")
                }
            } else {
                l.mux.send(m0, answerAlive(System.nanoTime() / 1_000_000), messageType = MT_NET_EVENT)
            }
            say(if (text.isEmpty()) "Ended the turn without a word: every tool did what was asked" else "Answered in the glasses' voice${voiceId?.let { " ($it)" }.orEmpty()}: \"$text\"")
        } finally {
            withContext(NonCancellable) {
                l.isTtsStreaming = false
                if ((text.isNotEmpty() || partner) && turnSeq.get() == turnToken) {
                    val finishedAt = System.currentTimeMillis()
                    l.ttsFinishedAtMs = finishedAt
                    val silenceWaitMs = when {
                        text.isEmpty() && !listen -> 0L
                        l.lastAnswerAsked -> 7_000L
                        else -> 5_000L
                    }
                    scope.launch {
                        delay(silenceWaitMs)
                        if (link === l && l.ttsFinishedAtMs == finishedAt && !l.isTtsStreaming && turnSeq.get() == turnToken) {
                            if ((text.isEmpty() && !listen) || ears?.isActivelyHearingSpeech() != true) {
                                l.currentPartner?.let(l::end)
                                ears?.finish()
                            }
                        }
                    }
                }
            }
        }
    }

    /** Stream phone speech; partner turns with simplified forwarding send the VARM before audio. */
    private data class EarlyStreamTarget(
        val l: Link,
        val interaction: String,
        val transcript: String,
        val diaryTurnId: String,
        val turnToken: Long,
        val turnStartedAtMs: Long,
        val complete: Boolean,
    )

    private data class FinalStreamMeta(
        val text: String,
        val transcript: String,
        val listen: Boolean,
        val card: String?,
        val complete: Boolean,
    )

    private inner class SpeculativeTtsPipeline(
        private val cfg: AssistantConfig,
        private val locale: Locale,
        private val earlyTarget: EarlyStreamTarget? = null,
    ) {
        private val lock = Any()
        private val pending = StringBuilder()
        private val queuedRaw = StringBuilder()
        private val earlyOpened = java.util.concurrent.atomic.AtomicBoolean(false)
        private val mdLinkRx = Regex("\\[([^\\]]+)\\]\\([^)]+\\)")
        private val citeRx = Regex("\\[\\d+(?:\\s*[,–-]\\s*\\d+)*\\]")
        private val urlRx = Regex("https?://\\S+")
        private val multiSpaceRx = Regex("[ \\t]{2,}")
        private val spacePunctRx = Regex(" +([.,;:!?])")
        private val wsRx = Regex("\\s+")
        private val koClauseRx = Regex("(?:지만|는데|니까|이라서|라서|아서|어서|해서|면서|며|고)\\s+")

        val hasEarlyStream: Boolean get() = earlyTarget != null
        val hasOpenedStream: Boolean get() = earlyOpened.get()

        @Volatile var queuedChunkCount: Int = 0
            private set
        @Volatile var openedAtElapsedMs: Long = -1L
            private set
        @Volatile private var ttftMs: Long = -1L
        @Volatile private var earlyFailed = false
        @Volatile private var abortedMidStream = false
        @Volatile private var cancelled = false
        @Volatile private var finishedInput = false
        @Volatile private var finalMeta: FinalStreamMeta? = null

        private var epoch: Int = 0
        private var textCh = Channel<String>(Channel.UNLIMITED)
        private var pcmCh = Channel<Pair<Int, kotlin.Result<SpeechPcm>>>(Channel.UNLIMITED)
        private var finalMetaDeferred = CompletableDeferred<FinalStreamMeta?>()
        private var sentUsDeferred = CompletableDeferred<Long>()
        private var workerJob: Job
        private var earlyStreamJob: Job? = null
        private var abortedJobToJoin: Job? = null

        init {
            workerJob = launchWorker(textCh, pcmCh)
            earlyStreamJob = earlyTarget?.let {
                launchEarlyStream(epoch, it, pcmCh, finalMetaDeferred, sentUsDeferred)
            }
        }

        private fun launchWorker(
            inCh: Channel<String>,
            outCh: Channel<Pair<Int, kotlin.Result<SpeechPcm>>>,
        ): Job = if (cfg.tts == TtsPath.EDGE) {
            scope.launch(Dispatchers.IO) {
                val ordered = Channel<Pair<Int, Deferred<kotlin.Result<SpeechPcm>>>>(Channel.UNLIMITED)
                val sender = launch(Dispatchers.IO) {
                    try {
                        for (chunk in inCh) {
                            val d = async(Dispatchers.IO) { runCatching { synthesizeChunkPcm(cfg, chunk, locale) } }
                            ordered.trySend(chunk.length to d)
                        }
                    } finally {
                        ordered.close()
                    }
                }
                try {
                    for ((len, d) in ordered) outCh.trySend(len to d.await())
                } catch (c: CancellationException) {
                    throw c
                } finally {
                    sender.cancel()
                    outCh.close()
                }
            }
        } else {
            scope.launch(Dispatchers.Default) {
                try {
                    var idx = 0
                    for (chunk in inCh) {
                        val ci = idx++
                        outCh.trySend(chunk.length to runCatching { synthesizeChunkPcm(cfg, chunk, locale, chunkIndex = ci) })
                    }
                } catch (c: CancellationException) {
                    throw c
                } finally {
                    outCh.close()
                }
            }
        }

        private fun cleanForSpeech(s: String): String =
            mdLinkRx.replace(s.replace(citeRx, "")) { it.groupValues[1] }
                .replace(urlRx, "")
                .replace("*", "")
                .replace("`", "")
                .replace("#", "")
                .replace(multiSpaceRx, " ")
                .replace(spacePunctRx, "$1")

        private fun findFirstClauseSplit(s: String): Int {
            val openBr = s.lastIndexOf('[')
            val closeBr = s.lastIndexOf(']')
            if (openBr > closeBr && s.length < 60) return -1
            val mdMid = s.lastIndexOf("](")
            if (mdMid >= 0 && s.indexOf(')', mdMid + 2) < 0 && s.length < 90) return -1
            val firstEnd = KoreanTurnPolicy.findSentenceEnd(s, startFrom = 0, streaming = true)
            if (cfg.tts == TtsPath.LOCAL) {
                if (firstEnd > 0) {
                    val firstSub = s.substring(0, firstEnd)
                    val firstCleanLen = cleanForSpeech(firstSub).trim().length
                    if (firstCleanLen > 52) {
                        val subCut = KoreanTurnPolicy.findLocalClauseCut(firstSub, minCut = 20, maxCut = 48, minRest = 10)
                        if (subCut in 1..firstEnd) return subCut
                        return firstEnd.coerceAtMost(s.length)
                    }
                    if (queuedChunkCount == 0 && firstCleanLen in 1..19) {
                        val secondEnd = KoreanTurnPolicy.findSentenceEnd(s, startFrom = firstEnd, streaming = true)
                        if (secondEnd > firstEnd) {
                            val twoCleanLen = cleanForSpeech(s.substring(0, secondEnd)).trim().length
                            if (twoCleanLen <= 54) return secondEnd.coerceAtMost(s.length)
                            val remBudget = (52 - firstCleanLen).coerceIn(20, 44)
                            val subCut = KoreanTurnPolicy.findLocalClauseCut(s.substring(firstEnd, secondEnd), minCut = 16, maxCut = remBudget, minRest = 10)
                            if (subCut > 0 && firstEnd + subCut <= s.length) return firstEnd + subCut
                            return firstEnd.coerceAtMost(s.length)
                        }
                        if (s.length - firstEnd >= 42) {
                            val remBudget = (52 - firstCleanLen).coerceIn(20, 44)
                            val subCut = KoreanTurnPolicy.findLocalClauseCut(s.substring(firstEnd), minCut = 16, maxCut = remBudget, minRest = 10)
                            if (subCut > 0 && firstEnd + subCut <= s.length) return firstEnd + subCut
                            return firstEnd.coerceAtMost(s.length)
                        }
                        return -1
                    }
                    return firstEnd.coerceAtMost(s.length)
                }
                if (s.length >= 56) {
                    val subCut = KoreanTurnPolicy.findLocalClauseCut(s, minCut = 20, maxCut = 48, minRest = 10)
                    if (subCut in 1..s.length) return subCut
                }
                return -1
            }
            if (firstEnd > 0) return firstEnd.coerceAtMost(s.length)
            if (queuedChunkCount == 0 && s.length >= 45) {
                val comma = s.indexOf(',')
                if (comma in 20..48) return comma + 1
                val m = koClauseRx.find(s)
                if (m != null && m.range.last + 1 in 22..48) return m.range.last + 1
            }
            return -1
        }

        private fun computeTail(
            finalText: String,
            queuedStr: String,
            allowAnchorFallback: Boolean,
        ): Pair<Boolean, String> {
            val cleanFinal = cleanForSpeech(finalText).trim()
            val nQueued = cleanForSpeech(queuedStr).replace(wsRx, "")
            val nFinal = cleanFinal.replace(wsRx, "")
            if (nQueued.isNotEmpty() && nFinal.startsWith(nQueued)) {
                var matched = 0
                var idx = 0
                while (idx < cleanFinal.length && matched < nQueued.length) {
                    if (!cleanFinal[idx].isWhitespace()) matched++
                    idx++
                }
                return true to cleanFinal.substring(idx).trim()
            }
            if (!allowAnchorFallback) return false to ""
            val anchorLen = minOf(8, nQueued.length)
            if (anchorLen >= 4) {
                val anchor = nQueued.takeLast(anchorLen)
                val pos = nFinal.indexOf(anchor)
                if (pos >= 0) {
                    val targetNonWs = pos + anchorLen
                    var matched = 0
                    var idx = 0
                    while (idx < cleanFinal.length && matched < targetNonWs) {
                        if (!cleanFinal[idx].isWhitespace()) matched++
                        idx++
                    }
                    return true to cleanFinal.substring(idx).trim()
                }
            }
            return true to ""
        }

        private fun launchEarlyStream(
            myEpoch: Int,
            target: EarlyStreamTarget,
            inPcm: Channel<Pair<Int, kotlin.Result<SpeechPcm>>>,
            metaDef: CompletableDeferred<FinalStreamMeta?>,
            outSentUs: CompletableDeferred<Long>,
        ): Job = scope.launch(Dispatchers.Default) {
            val l = target.l
            val mux = l.mux
            val interaction = target.interaction
            val m0 = l.m0
            val s0 = l.s0
            if (m0 == null || s0 == null) {
                earlyFailed = true
                outSentUs.complete(-1L)
                return@launch
            }
            val waitT0 = System.currentTimeMillis()
            val firstPair = inPcm.receiveCatching().getOrNull()
            if (firstPair == null) {
                outSentUs.complete(-1L)
                return@launch
            }
            val firstRes = firstPair.second
            val firstErr = firstRes.exceptionOrNull()
            if (firstErr is CancellationException) {
                outSentUs.complete(-1L)
                throw firstErr
            }
            if (firstRes.isFailure) {
                earlyFailed = true
                outSentUs.complete(-1L)
                return@launch
            }
            val firstPcm = firstRes.getOrThrow()
            val encoder = runCatching { StreamingOpusEncoder(firstPcm.rate) }.getOrElse {
                earlyFailed = true
                outSentUs.complete(-1L)
                return@launch
            }
            val committed = synchronized(lock) {
                if (cancelled || epoch != myEpoch || interaction in l.closed || interaction in l.preempted || turnSeq.get() != target.turnToken) {
                    false
                } else {
                    earlyOpened.set(true)
                    openedAtElapsedMs = System.currentTimeMillis() - target.turnStartedAtMs
                    true
                }
            }
            if (!committed) {
                runCatching { encoder.close() }
                outSentUs.complete(-1L)
                return@launch
            }
            val ttsWaitMs = System.currentTimeMillis() - waitT0
            var startedStreaming = false
            var headerSent = false
            var finished = false
            var answerSent = false
            var start = 0L
            var dueUs = 0L
            var sentUs = 0L
            var mono = 0L
            var encodedChars = firstPair.first
            var diagText = ""
            try {
                cancelHoldOn(target.turnToken)
                val firstChunkHint = synchronized(lock) { queuedRaw.toString().ifBlank { target.transcript } }
                preamble(l, interaction, target.transcript, firstChunkHint)
                mono = System.nanoTime() / 1_000_000
                mux.send(
                    m0,
                    netEvent(EV_TTS_START_INFO, ThriftWriter().i64(1, System.currentTimeMillis()).i64(2, mono).str(3, interaction).done()),
                    messageType = MT_NET_EVENT,
                )
                delay(20)
                val streamInteraction = if (interaction in l.partnerTurns) l.sessionOf.getValue(interaction) else interaction
                val streamId = l.streamIds[interaction] ?: l.streamIds[streamInteraction] ?: l.latestStream
                val header = (if (streamId.isNotEmpty()) Wire.fieldString(1, streamId) else ByteArray(0)) +
                    Wire.fieldString(2, interaction) + Wire.fieldVarint(4, 1) + Wire.fieldVarint(7, 1) + Wire.fieldVarint(19, 1)
                if (streamId.isEmpty()) say("No stream id from the glasses for this answer; it may not play")
                l.isTtsStreaming = true
                startedStreaming = true
                var firstFrameSent = false
                val pendingPackets = ArrayDeque<OpusPacket>()
                val spacer = ShortArray((firstPcm.rate * 40) / 1000)

                suspend fun maybeSendSimplifiedAnswer() {
                    if (!l.simplified || answerSent) return
                    val fm = finalMeta ?: return
                    answerSent = true
                    diagText = fm.text
                    l.lastAnswerAsked = fm.listen && ASKS.containsMatchIn(fm.text)
                    val card = fm.card
                    sendNetEvent(l, m0, netEvent(EV_VOICE_ACTION_RESPONSE, varm(interaction, fm.transcript, fm.text, card = card != null)))
                }

                suspend fun flushPairs(flushAll: Boolean) {
                    while (pendingPackets.size >= 2 || (flushAll && pendingPackets.isNotEmpty())) {
                        if (interaction in l.preempted || turnSeq.get() != target.turnToken) {
                            throw CancellationException("preempted during early playback")
                        }
                        val p0 = pendingPackets.removeFirst()
                        val chunk = if (pendingPackets.isNotEmpty()) listOf(p0, pendingPackets.removeFirst()) else listOf(p0)
                        val frame = chunk.fold(ByteArray(0)) { acc, pk ->
                            acc + ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(pk.data.size).array() + pk.data
                        }
                        if (!firstFrameSent) {
                            firstFrameSent = true
                            start = System.nanoTime()
                            mux.send(s0, frame, messageType = MT_STREAM_AUDIO)
                            maybeSendSimplifiedAnswer()
                        } else {
                            mux.send(s0, frame)
                            maybeSendSimplifiedAnswer()
                        }
                        val chunkUs = chunk.sumOf { it.durationUs }
                        sentUs += chunkUs
                        dueUs += chunkUs
                        val wait = dueUs / 1000 - (System.nanoTime() - start) / 1_000_000
                        if (wait > 0) delay(wait) else if (wait < -80L) start = System.nanoTime() - dueUs * 1000L
                    }
                }

                if (interaction in l.preempted || turnSeq.get() != target.turnToken) {
                    throw CancellationException("preempted before early header")
                }
                mux.send(s0, header, messageType = MT_STREAM_HEADER)
                headerSent = true
                setPhase(l, AssistantPhase.SPEAKING)
                val engineLabel = if (cfg.tts == TtsPath.EDGE) {
                    "edge ${cfg.edgeTtsVoice.ifBlank { DEFAULT_EDGE_KOREAN_VOICE }}"
                } else {
                    "local ${cfg.localTtsModel.ifBlank { "auto" }}"
                }
                say("Speech: early-open (ttsWait=${ttsWaitMs}ms, ttft=${ttftMs}ms, toAudio=${openedAtElapsedMs}ms) from $engineLabel (${firstPcm.synthStats}, ${firstPcm.gainStats})")
                val refTag = if (cfg.tts == TtsPath.EDGE) "edge" else "local-${cfg.localTtsModel.ifBlank { "auto" }}"
                recordReferenceTtsRms(firstPcm.samples, firstPcm.rate, refTag)
                val normEarlyFirst = normalizeSpeechCuePcm(firstPcm.samples, firstPcm.rate, refTag)
                if (firstPcm.rate > 0) pendingPackets.addAll(encoder.encode(ShortArray(firstPcm.rate * 120 / 1000)))
                pendingPackets.addAll(encoder.encode(normEarlyFirst))
                flushPairs(false)

                var chunkIdx = 1
                for ((len, res) in inPcm) {
                    val err = res.exceptionOrNull()
                    if (err is CancellationException) throw err
                    if (res.isFailure) {
                        say("Speech: early TTS failed on chunk ${chunkIdx + 1} (${err?.message}); finishing early")
                        break
                    }
                    val pcm = res.getOrThrow()
                    if (pcm.rate != firstPcm.rate) {
                        say("Speech: rate changed (${firstPcm.rate} -> ${pcm.rate}); skipping chunk ${chunkIdx + 1}")
                        chunkIdx++
                        continue
                    }
                    if (pcm.samples.isNotEmpty()) {
                        recordReferenceTtsRms(pcm.samples, pcm.rate, refTag)
                        val normChunk = normalizeSpeechCuePcm(pcm.samples, pcm.rate, refTag)
                        if (spacer.isNotEmpty()) pendingPackets.addAll(encoder.encode(spacer))
                        pendingPackets.addAll(encoder.encode(normChunk))
                    }
                    encodedChars += len
                    chunkIdx++
                    flushPairs(false)
                }
                pendingPackets.addAll(encoder.finish())
                flushPairs(true)

                val fm = metaDef.await() ?: run {
                    abortedMidStream = true
                    throw CancellationException("final metadata aborted")
                }
                diagText = fm.text
                l.lastAnswerAsked = fm.listen && ASKS.containsMatchIn(fm.text)
                maybeSendSimplifiedAnswer()
                delay(150)
                mux.send(s0, ByteArray(0), messageType = MT_STREAM_END)
                val fmCard = fm.card
                if (!l.simplified) {
                    sendNetEvent(l, m0, netEvent(EV_VOICE_ACTION_RESPONSE, varm(interaction, fm.transcript, fm.text, card = fmCard != null)))
                }
                if (fm.complete) {
                    sendNetEvent(l, m0, voiceComplete(interaction, fm.text, fm.listen, fmCard, streamed = true))
                }
                val e389 = ThriftWriter().i64(1, System.currentTimeMillis()).i64(2, mono).i64(3, 7000).str(4, interaction).done()
                for (event in listOf(netEvent(EV_TTS_END_INFO, e389), answerAlive(mono))) {
                    mux.send(m0, event, messageType = MT_NET_EVENT)
                    delay(20)
                }
                finished = true
                say("Answered: \"${fm.text}\"")
                outSentUs.complete(sentUs / 1000)
            } catch (cancel: CancellationException) {
                withContext(NonCancellable) {
                    val reallyPreempted = turnSeq.get() != target.turnToken || interaction in l.preempted || interaction in l.closed
                    if (reallyPreempted && diagText.isNotEmpty()) {
                        val elapsedUs = if (start > 0L) (System.nanoTime() - start) / 1_000L else 0L
                        val actualUs = minOf(sentUs, elapsedUs)
                        val estTotal = if (encodedChars > 0 && sentUs > 0L) sentUs.toDouble() * diagText.length / encodedChars else 0.0
                        update(target.diaryTurnId) {
                            it.copy(
                                answer = truncateHeard(diagText, if (estTotal > 0.0) (actualUs / estTotal).coerceIn(0.0, 1.0) else 0.0),
                                playedMs = actualUs / 1000L,
                                problem = PREEMPTED_NOTE,
                            )
                        }
                    }
                    if (headerSent) {
                        runCatching { mux.send(s0, ByteArray(0), messageType = MT_STREAM_END) }
                        runCatching {
                            mux.send(
                                m0,
                                netEvent(EV_TTS_END_INFO, ThriftWriter().i64(1, System.currentTimeMillis()).i64(2, mono).i64(3, 0).str(4, interaction).done()),
                                messageType = MT_NET_EVENT,
                            )
                        }
                    }
                    if (!outSentUs.isCompleted) outSentUs.complete(-1L)
                }
                throw cancel
            } catch (error: Exception) {
                withContext(NonCancellable) {
                    if (headerSent) {
                        runCatching { mux.send(s0, ByteArray(0), messageType = MT_STREAM_END) }
                        runCatching {
                            mux.send(
                                m0,
                                netEvent(EV_TTS_END_INFO, ThriftWriter().i64(1, System.currentTimeMillis()).i64(2, mono).i64(3, 0).str(4, interaction).done()),
                                messageType = MT_NET_EVENT,
                            )
                        }
                    }
                    if (!outSentUs.isCompleted) outSentUs.completeExceptionally(error)
                }
            } finally {
                runCatching { encoder.close() }
                withContext(NonCancellable) {
                    if (startedStreaming) l.isTtsStreaming = false
                    if (finished && turnSeq.get() == target.turnToken) l.ttsFinishedAtMs = System.currentTimeMillis()
                }
            }
        }

        fun onDelta(delta: String) {
            if (cancelled || finishedInput || abortedMidStream || delta.isEmpty()) return
            val toSend = ArrayList<String>(2)
            synchronized(lock) {
                if (cancelled || finishedInput || abortedMidStream) return
                if (ttftMs < 0L && earlyTarget != null) {
                    ttftMs = System.currentTimeMillis() - earlyTarget.turnStartedAtMs
                }
                pending.append(delta)
                while (true) {
                    val cur = pending.toString()
                    val cut = findFirstClauseSplit(cur)
                    if (cut <= 0) break
                    val rawPiece = cur.substring(0, cut)
                    pending.delete(0, cut)
                    val piece = cleanForSpeech(rawPiece).trim()
                    if (piece.isNotEmpty()) {
                        queuedRaw.append(piece)
                        queuedChunkCount++
                        toSend += piece
                    }
                }
            }
            for (p in toSend) textCh.trySend(p)
        }

        fun reset() {
            synchronized(lock) {
                if (cancelled || finishedInput) return
                pending.setLength(0)
                queuedRaw.setLength(0)
                queuedChunkCount = 0
                epoch++
                textCh.close()
                workerJob.cancel()
                if (earlyOpened.get()) {
                    abortedMidStream = true
                    finalMetaDeferred.complete(null)
                    abortedJobToJoin = earlyStreamJob
                    earlyStreamJob?.cancel()
                    earlyStreamJob = null
                    return
                }
                earlyStreamJob?.cancel()
                earlyFailed = false
                ttftMs = -1L
                textCh = Channel(Channel.UNLIMITED)
                pcmCh = Channel(Channel.UNLIMITED)
                finalMetaDeferred = CompletableDeferred()
                sentUsDeferred = CompletableDeferred()
                workerJob = launchWorker(textCh, pcmCh)
                earlyStreamJob = earlyTarget?.let {
                    launchEarlyStream(epoch, it, pcmCh, finalMetaDeferred, sentUsDeferred)
                }
            }
        }

        suspend fun finishEarlyAndAwait(meta: FinalStreamMeta): Long? {
            if (earlyTarget == null) return null
            val joinAbort: Job?
            val curIn: Channel<String>
            val curMetaDef: CompletableDeferred<FinalStreamMeta?>
            val curSentDef: CompletableDeferred<Long>
            val curEarlyJob: Job?
            val queuedStr: String
            val count: Int
            val openedNow: Boolean
            val failedNow: Boolean
            val abortedNow: Boolean
            synchronized(lock) {
                if (cancelled) return null
                finishedInput = true
                queuedStr = queuedRaw.toString()
                count = queuedChunkCount
                openedNow = earlyOpened.get()
                failedNow = earlyFailed
                abortedNow = abortedMidStream
                joinAbort = abortedJobToJoin
                abortedJobToJoin = null
                curIn = textCh
                curMetaDef = finalMetaDeferred
                curSentDef = sentUsDeferred
                curEarlyJob = earlyStreamJob
            }
            if (abortedNow) {
                withTimeoutOrNull(1_500L) { joinAbort?.join() }
                return null
            }
            if (failedNow || (!openedNow && count <= 0) || curEarlyJob == null) {
                abortAndJoin(preempted = false)
                return null
            }
            val (okToContinue, tail) = computeTail(meta.text, queuedStr, allowAnchorFallback = openedNow)
            if (!okToContinue) {
                abortAndJoin(preempted = false)
                return null
            }
            if (tail.isNotEmpty()) {
                for (tc in splitSpeechChunks(tail, maxLen = if (cfg.tts == TtsPath.LOCAL) 48 else 65, splitFirst = false)) {
                    curIn.trySend(tc)
                }
            }
            curIn.close()
            finalMeta = meta
            curMetaDef.complete(meta)
            val result = try {
                curSentDef.await()
            } finally {
                withContext(NonCancellable) {
                    withTimeoutOrNull(1_500L) { curEarlyJob.join() }
                }
            }
            return if (result >= 0L) result else null
        }

        fun finishAndConsume(finalText: String): Pair<Channel<Pair<Int, kotlin.Result<SpeechPcm>>>, Job>? {
            if (cancelled) return null
            val queuedStr: String
            val count: Int
            val inCh: Channel<String>
            val outCh: Channel<Pair<Int, kotlin.Result<SpeechPcm>>>
            val job: Job
            synchronized(lock) {
                finishedInput = true
                queuedStr = queuedRaw.toString()
                count = queuedChunkCount
                inCh = textCh
                outCh = pcmCh
                job = workerJob
            }
            if (count <= 0) { cancel(); return null }
            val (ok, tail) = computeTail(finalText, queuedStr, allowAnchorFallback = false)
            if (!ok) { cancel(); return null }
            if (tail.isNotEmpty()) {
                for (tc in splitSpeechChunks(tail, maxLen = if (cfg.tts == TtsPath.LOCAL) 48 else 65, splitFirst = false)) inCh.trySend(tc)
            }
            inCh.close()
            return outCh to job
        }

        suspend fun abortAndJoin(preempted: Boolean) {
            val jobToJoin: Job?
            val abortedJoin: Job?
            synchronized(lock) {
                cancelled = true
                textCh.close()
                workerJob.cancel()
                finalMetaDeferred.complete(null)
                jobToJoin = earlyStreamJob
                earlyStreamJob = null
                abortedJoin = abortedJobToJoin
                abortedJobToJoin = null
            }
            if (preempted) {
                jobToJoin?.cancel()
                abortedJoin?.cancel()
            } else {
                jobToJoin?.cancel()
            }
            withContext(NonCancellable) {
                withTimeoutOrNull(1_500L) {
                    jobToJoin?.join()
                    abortedJoin?.join()
                }
            }
        }

        fun cancel() {
            synchronized(lock) {
                cancelled = true
                textCh.close()
                workerJob.cancel()
                finalMetaDeferred.complete(null)
                earlyStreamJob?.cancel()
                earlyStreamJob = null
                abortedJobToJoin?.cancel()
                abortedJobToJoin = null
            }
        }
    }

    private suspend fun synthesizeChunkPcm(c: AssistantConfig, chunk: String, locale: Locale, chunkIndex: Int = 0): SpeechPcm {
        if (c.tts == TtsPath.EDGE) {
            return try {
                withTimeoutOrNull(10_000L) {
                    EdgeTtsClient.synthesize(text = chunk, voice = c.edgeTtsVoice, speed = c.edgeTtsSpeed, pitch = c.edgeTtsPitch)
                } ?: throw SpeechError("edge chunk timeout")
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                LocalTtsManager.synthesize(context, c.localTtsModel, c.localTtsVoice, chunk, speedMultiplier = c.localTtsSpeed, numStepsOverride = c.localTtsNumSteps, pitchMultiplier = c.localTtsPitch, isContinuation = chunkIndex > 0)
            }
        }
        return LocalTtsManager.synthesize(
            context,
            c.localTtsModel,
            c.localTtsVoice,
            chunk,
            speedMultiplier = c.localTtsSpeed,
            numStepsOverride = c.localTtsNumSteps,
            pitchMultiplier = c.localTtsPitch,
            isContinuation = chunkIndex > 0,
        )
    }

    private suspend fun deliverChunkedStreaming(
        l: Link, interaction: String, transcript: String, text: String, locale: Locale,
        complete: Boolean, listen: Boolean, card: String?, diaryTurnId: String, turnToken: Long, isLive: Boolean,
        speculativeTts: SpeculativeTtsPipeline? = null, turnStartedAtMs: Long = 0L, ttftMs: Long = -1L,
    ): Long {
        val c = store.config.value
        if (speculativeTts != null && speculativeTts.hasEarlyStream) {
            val earlySentMs = speculativeTts.finishEarlyAndAwait(
                FinalStreamMeta(text = text, transcript = transcript, listen = listen, card = card, complete = complete),
            )
            if (earlySentMs != null) return earlySentMs
        }
        val specReady = if (speculativeTts != null && !speculativeTts.hasEarlyStream) speculativeTts.finishAndConsume(text) else null
        val pcmChannel: Channel<Pair<Int, kotlin.Result<SpeechPcm>>>
        val producer: Job
        val usedSpec = specReady != null
        val chunkCountLabel: String
        if (specReady != null) {
            pcmChannel = specReady.first
            producer = specReady.second
            chunkCountLabel = "sse-spec"
        } else {
            val chunks = splitSpeechChunks(text, maxLen = if (c.tts == TtsPath.LOCAL) 48 else 65, splitFirst = (c.tts != TtsPath.LOCAL))
            if (chunks.isEmpty()) return 0L
            chunkCountLabel = "${chunks.size} chunks"
            pcmChannel = Channel(Channel.UNLIMITED)
            producer = if (c.tts == TtsPath.EDGE) {
                scope.launch(Dispatchers.IO) {
                    try {
                        val deferreds = chunks.map { ch -> ch.length to async(Dispatchers.IO) { runCatching { synthesizeChunkPcm(c, ch, locale) } } }
                        for ((len, d) in deferreds) pcmChannel.trySend(len to d.await())
                    } catch (cancel: CancellationException) { throw cancel }
                    finally { pcmChannel.close() }
                }
            } else {
                scope.launch(Dispatchers.Default) {
                    try {
                        for ((ci, ch) in chunks.withIndex()) pcmChannel.trySend(ch.length to runCatching { synthesizeChunkPcm(c, ch, locale, chunkIndex = ci) })
                    } catch (cancel: CancellationException) { throw cancel }
                    finally { pcmChannel.close() }
                }
            }
        }
        val waitT0 = System.currentTimeMillis()
        try {
            val firstPair = pcmChannel.receiveCatching().getOrNull()
            val firstRes = firstPair?.second
            val firstErr = firstRes?.exceptionOrNull()
            if (firstErr is CancellationException) throw firstErr
            if (firstRes == null || firstRes.isFailure) {
                producer.cancel()
                say("Speech: ${c.tts.name.lowercase()} TTS failed (${firstErr?.message ?: "no audio"}); falling back to phone TTS")
                val fb = speakPhone(text, locale)
                stream(l, interaction, transcript, text, fb, complete, listen, card, diaryTurnId, turnToken, isLive)
                return fb.sumOf { it.durationUs } / 1000
            }
            val firstPcm = firstRes.getOrThrow()
            val ttsWaitMs = System.currentTimeMillis() - waitT0
            val totalToAudioMs = if (turnStartedAtMs > 0L) System.currentTimeMillis() - turnStartedAtMs else -1L
            val prefetchedPair: Pair<Int, kotlin.Result<SpeechPcm>>? = null
            val mux = l.mux; val m0 = checkNotNull(l.m0); val s0 = checkNotNull(l.s0)
            check(interaction !in l.partnerTurns || (link === l && l.partnerCanAnswer(interaction))) { "The glasses closed this 3p turn before playback" }
            if (!isLive && (interaction in l.preempted || turnSeq.get() != turnToken)) throw CancellationException("preempted before stream")
            val encoder = runCatching { StreamingOpusEncoder(firstPcm.rate) }.getOrElse { err ->
                producer.cancel()
                say("Speech: no StreamingOpusEncoder (${err.message}); falling back to one-shot encode")
                val fb = synthesise(text, locale)
                stream(l, interaction, transcript, text, fb, complete, listen, card, diaryTurnId, turnToken, isLive)
                return fb.sumOf { it.durationUs } / 1000
            }
            var startedStreaming = false; var headerSent = false; var finished = false
            var start = 0L; var dueUs = 0L; var sentUs = 0L; var mono = 0L; var encodedChars = firstPair?.first ?: 0
            try {
                if (interaction !in l.partnerTurns) preamble(l, interaction, transcript, text)
                val answer = netEvent(EV_VOICE_ACTION_RESPONSE, varm(interaction, transcript, text, card = card != null))
                val answerBeforeAudio = l.simplified && interaction in l.partnerTurns
                if (answerBeforeAudio) sendNetEvent(l, m0, answer)
                mono = System.nanoTime() / 1_000_000
                mux.send(m0, netEvent(EV_TTS_START_INFO, ThriftWriter().i64(1, System.currentTimeMillis()).i64(2, mono).str(3, interaction).done()), messageType = MT_NET_EVENT)
                delay(20)
                val streamInteraction = if (interaction in l.partnerTurns) l.sessionOf.getValue(interaction) else interaction
                val streamId = l.streamIds[interaction] ?: l.streamIds[streamInteraction] ?: l.latestStream
                val header = (if (streamId.isNotEmpty()) Wire.fieldString(1, streamId) else ByteArray(0)) +
                    Wire.fieldString(2, interaction) + Wire.fieldVarint(4, 1) + Wire.fieldVarint(7, 1) + Wire.fieldVarint(19, 1)
                if (streamId.isEmpty()) say("No stream id from the glasses for this answer; it may not play")
                l.isTtsStreaming = true; startedStreaming = true
                l.lastAnswerAsked = listen && ASKS.containsMatchIn(text)
                var firstFrameSent = false
                val pendingPackets = ArrayDeque<OpusPacket>()
                val spacer = ShortArray((firstPcm.rate * 40) / 1000)
                suspend fun flushPairs(flushAll: Boolean) {
                    while (pendingPackets.size >= 2 || (flushAll && pendingPackets.isNotEmpty())) {
                        check(interaction !in l.partnerTurns || (link === l && l.partnerCanAnswer(interaction))) { "The glasses closed this 3p turn during playback" }
                        if (!isLive && (interaction in l.preempted || turnSeq.get() != turnToken)) throw CancellationException("preempted during playback")
                        val p0 = pendingPackets.removeFirst()
                        val chunk = if (pendingPackets.isNotEmpty()) listOf(p0, pendingPackets.removeFirst()) else listOf(p0)
                        val frame = chunk.fold(ByteArray(0)) { acc, pk -> acc + ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(pk.data.size).array() + pk.data }
                        if (!firstFrameSent) {
                            firstFrameSent = true; start = System.nanoTime()
                            mux.send(s0, frame, messageType = MT_STREAM_AUDIO)
                            if (l.simplified && !answerBeforeAudio) sendNetEvent(l, m0, answer)
                        } else mux.send(s0, frame)
                        val chunkUs = chunk.sumOf { it.durationUs }
                        sentUs += chunkUs; dueUs += chunkUs
                        val wait = dueUs / 1000 - (System.nanoTime() - start) / 1_000_000
                        if (wait > 0) delay(wait) else if (wait < -80L) start = System.nanoTime() - dueUs * 1000L
                    }
                }
                mux.send(s0, header, messageType = MT_STREAM_HEADER); headerSent = true
                setPhase(l, AssistantPhase.SPEAKING)
                val engineLabel = if (c.tts == TtsPath.EDGE) "edge ${c.edgeTtsVoice.ifBlank { DEFAULT_EDGE_KOREAN_VOICE }}" else "local ${c.localTtsModel.ifBlank { "auto" }}"
                say("Speech: streaming ${text.length} chars ($chunkCountLabel, spec=$usedSpec, ttsWait=${ttsWaitMs}ms, ttft=${ttftMs}ms, toAudio=${totalToAudioMs}ms) from $engineLabel (${firstPcm.synthStats}, ${firstPcm.gainStats})")
                val refTag = if (c.tts == TtsPath.EDGE) "edge" else "local-${c.localTtsModel.ifBlank { "auto" }}"
                recordReferenceTtsRms(firstPcm.samples, firstPcm.rate, refTag)
                val normStreamFirst = normalizeSpeechCuePcm(firstPcm.samples, firstPcm.rate, refTag)
                if (firstPcm.rate > 0) pendingPackets.addAll(encoder.encode(ShortArray(firstPcm.rate * 120 / 1000)))
                pendingPackets.addAll(encoder.encode(normStreamFirst)); flushPairs(false)
                var chunkIdx = 1
                var pendingPrefetch = prefetchedPair
                val keepAliveSilence = if (c.tts == TtsPath.LOCAL && firstPcm.rate > 0) ShortArray((firstPcm.rate * 80) / 1000) else ShortArray(0)
                while (true) {
                    val pair: Pair<Int, kotlin.Result<SpeechPcm>> = if (pendingPrefetch != null) {
                        val p = pendingPrefetch
                        pendingPrefetch = null
                        p
                    } else {
                        val poll = pcmChannel.tryReceive()
                        if (poll.isSuccess) {
                            poll.getOrThrow()
                        } else if (poll.isClosed) {
                            break
                        } else {
                            check(interaction !in l.partnerTurns || (link === l && l.partnerCanAnswer(interaction))) { "The glasses closed this 3p turn during playback" }
                            if (!isLive && (interaction in l.preempted || turnSeq.get() != turnToken)) throw CancellationException("preempted waiting chunk")
                            if (firstFrameSent && keepAliveSilence.isNotEmpty() && pendingPackets.size < 2) {
                                val behindMs = (System.nanoTime() - start) / 1_000_000 - dueUs / 1000
                                if (behindMs >= 100L) {
                                    pendingPackets.addAll(encoder.encode(keepAliveSilence))
                                    flushPairs(false)
                                }
                            }
                            delay(40L)
                            continue
                        }
                    }
                    val (len, res) = pair
                    val err = res.exceptionOrNull()
                    if (err is CancellationException) throw err
                    if (res.isFailure) { say("Speech: TTS failed on chunk ${chunkIdx + 1} (${err?.message}); finishing early"); break }
                    val pcm = res.getOrThrow()
                    if (store.config.value.tts == TtsPath.LOCAL) {
                        say("Speech chunk ${chunkIdx + 1}: (${pcm.synthStats}, ${pcm.gainStats})")
                    }
                    if (pcm.rate != firstPcm.rate) { say("Speech: rate changed (${firstPcm.rate} -> ${pcm.rate}); skipping chunk ${chunkIdx + 1}"); chunkIdx++; continue }
                    if (pcm.samples.isNotEmpty()) {
                        recordReferenceTtsRms(pcm.samples, pcm.rate, refTag)
                        val normChunk = normalizeSpeechCuePcm(pcm.samples, pcm.rate, refTag)
                        if (spacer.isNotEmpty()) pendingPackets.addAll(encoder.encode(spacer))
                        pendingPackets.addAll(encoder.encode(normChunk))
                    }
                    encodedChars += len
                    chunkIdx++; flushPairs(false)
                }
                pendingPackets.addAll(encoder.finish()); flushPairs(true)
                delay(150); mux.send(s0, ByteArray(0), messageType = MT_STREAM_END)
                if (!l.simplified) sendNetEvent(l, m0, answer)
                if (complete) sendNetEvent(l, m0, voiceComplete(interaction, text, listen, card, streamed = true))
                val e389 = ThriftWriter().i64(1, System.currentTimeMillis()).i64(2, mono).i64(3, 7000).str(4, interaction).done()
                for (event in listOf(netEvent(EV_TTS_END_INFO, e389), answerAlive(mono))) { mux.send(m0, event, messageType = MT_NET_EVENT); delay(20) }
                finished = true; say("Answered: \"$text\"")
            } catch (cancel: CancellationException) {
                withContext(NonCancellable) {
                    val elapsedUs = if (start > 0L) (System.nanoTime() - start) / 1_000L else 0L
                    val actualUs = minOf(sentUs, elapsedUs)
                    val estTotal = if (encodedChars > 0 && sentUs > 0L) sentUs.toDouble() * text.length / encodedChars else 0.0
                    update(diaryTurnId) { it.copy(answer = truncateHeard(text, if (estTotal > 0.0) (actualUs / estTotal).coerceIn(0.0, 1.0) else 0.0), playedMs = actualUs / 1000L, problem = PREEMPTED_NOTE) }
                    if (headerSent) {
                        runCatching { mux.send(s0, ByteArray(0), messageType = MT_STREAM_END) }
                        runCatching { mux.send(m0, netEvent(EV_TTS_END_INFO, ThriftWriter().i64(1, System.currentTimeMillis()).i64(2, mono).i64(3, 0).str(4, interaction).done()), messageType = MT_NET_EVENT) }
                    }
                }
                throw cancel
            } finally {
                runCatching { encoder.close() }
                withContext(NonCancellable) {
                    if (startedStreaming) l.isTtsStreaming = false
                    if (finished && (isLive || turnSeq.get() == turnToken)) l.ttsFinishedAtMs = System.currentTimeMillis()
                }
            }
            return sentUs / 1000
        } finally { producer.cancel() }
    }

    private suspend fun deliverLocalStreaming(
        l: Link, interaction: String, transcript: String, text: String, locale: Locale,
        complete: Boolean, listen: Boolean, card: String?, diaryTurnId: String, turnToken: Long, isLive: Boolean,
    ): Long {
        val c = store.config.value
        val chunks = splitSpeechChunks(text, maxLen = 40, splitFirst = true)
        if (chunks.isEmpty()) return 0L
        val pcmChannel = Channel<kotlin.Result<SpeechPcm>>(Channel.UNLIMITED)
        val producer = scope.launch(Dispatchers.Default) {
            try {
                for (chunk in chunks) pcmChannel.trySend(kotlin.Result.success(LocalTtsManager.synthesize(context, c.localTtsModel, c.localTtsVoice, chunk, speedMultiplier = c.localTtsSpeed, numStepsOverride = c.localTtsNumSteps, pitchMultiplier = c.localTtsPitch)))
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { pcmChannel.trySend(kotlin.Result.failure(error)) }
            finally { pcmChannel.close() }
        }
        try {
            val firstRes = pcmChannel.receiveCatching().getOrNull()
            val firstErr = firstRes?.exceptionOrNull()
            if (firstErr is CancellationException) throw firstErr
            if (firstRes == null || firstRes.isFailure) {
                producer.cancel()
                say("Speech: local TTS failed (${firstErr?.message ?: "no audio"}); falling back to phone TTS")
                val fb = speakPhone(text, locale)
                stream(l, interaction, transcript, text, fb, complete, listen, card, diaryTurnId, turnToken, isLive)
                return fb.sumOf { it.durationUs } / 1000
            }
            val firstPcm = firstRes.getOrThrow()
            if (chunks.size == 1) {
                val encStartMs = System.currentTimeMillis()
                val paddedPcm = if (firstPcm.rate > 0) {
                    val leadPad = ShortArray((firstPcm.rate * 120) / 1000)
                    SpeechPcm(leadPad + firstPcm.samples, firstPcm.rate, firstPcm.gainStats, firstPcm.synthStats)
                } else {
                    firstPcm
                }
                val packets = voice.encode(paddedPcm)
                val encMs = System.currentTimeMillis() - encStartMs
                say("Speech: ${text.length} characters from local ${c.localTtsModel.ifBlank { "auto" }} (sid=${c.localTtsVoice.ifBlank { "0" }}, ${firstPcm.synthStats}, ${firstPcm.gainStats}, encMs=$encMs)")
                stream(l, interaction, transcript, text, packets, complete, listen, card, diaryTurnId, turnToken, isLive)
                return packets.sumOf { it.durationUs } / 1000
            }
            val mux = l.mux; val m0 = checkNotNull(l.m0); val s0 = checkNotNull(l.s0)
            check(interaction !in l.partnerTurns || (link === l && l.partnerCanAnswer(interaction))) { "The glasses closed this 3p turn before playback" }
            if (!isLive && (interaction in l.preempted || turnSeq.get() != turnToken)) throw CancellationException("preempted before stream")
            val encoder = runCatching { StreamingOpusEncoder(firstPcm.rate) }.getOrElse { err ->
                producer.cancel()
                say("Speech: no StreamingOpusEncoder (${err.message}); falling back to one-shot encode")
                val fb = synthesise(text, locale)
                stream(l, interaction, transcript, text, fb, complete, listen, card, diaryTurnId, turnToken, isLive)
                return fb.sumOf { it.durationUs } / 1000
            }
            var startedStreaming = false; var headerSent = false; var finished = false
            var start = 0L; var dueUs = 0L; var sentUs = 0L; var mono = 0L; var encodedChars = chunks[0].length
            try {
                if (interaction !in l.partnerTurns) preamble(l, interaction, transcript, text)
                val answer = netEvent(EV_VOICE_ACTION_RESPONSE, varm(interaction, transcript, text, card = card != null))
                val answerBeforeAudio = l.simplified && interaction in l.partnerTurns
                if (answerBeforeAudio) sendNetEvent(l, m0, answer)
                mono = System.nanoTime() / 1_000_000
                mux.send(m0, netEvent(EV_TTS_START_INFO, ThriftWriter().i64(1, System.currentTimeMillis()).i64(2, mono).str(3, interaction).done()), messageType = MT_NET_EVENT)
                delay(20)
                val streamInteraction = if (interaction in l.partnerTurns) l.sessionOf.getValue(interaction) else interaction
                val streamId = l.streamIds[interaction] ?: l.streamIds[streamInteraction] ?: l.latestStream
                val header = (if (streamId.isNotEmpty()) Wire.fieldString(1, streamId) else ByteArray(0)) +
                    Wire.fieldString(2, interaction) + Wire.fieldVarint(4, 1) + Wire.fieldVarint(7, 1) + Wire.fieldVarint(19, 1)
                if (streamId.isEmpty()) say("No stream id from the glasses for this answer; it may not play")
                l.isTtsStreaming = true; startedStreaming = true
                l.lastAnswerAsked = listen && ASKS.containsMatchIn(text)
                var firstFrameSent = false
                val pendingPackets = ArrayDeque<OpusPacket>()
                val spacer = ShortArray((firstPcm.rate * 40) / 1000)
                suspend fun flushPairs(flushAll: Boolean) {
                    while (pendingPackets.size >= 2 || (flushAll && pendingPackets.isNotEmpty())) {
                        check(interaction !in l.partnerTurns || (link === l && l.partnerCanAnswer(interaction))) { "The glasses closed this 3p turn during playback" }
                        if (!isLive && (interaction in l.preempted || turnSeq.get() != turnToken)) throw CancellationException("preempted during playback")
                        val p0 = pendingPackets.removeFirst()
                        val chunk = if (pendingPackets.isNotEmpty()) listOf(p0, pendingPackets.removeFirst()) else listOf(p0)
                        val frame = chunk.fold(ByteArray(0)) { acc, pk -> acc + ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(pk.data.size).array() + pk.data }
                        if (!firstFrameSent) {
                            firstFrameSent = true; start = System.nanoTime()
                            mux.send(s0, frame, messageType = MT_STREAM_AUDIO)
                            if (l.simplified && !answerBeforeAudio) sendNetEvent(l, m0, answer)
                        } else mux.send(s0, frame)
                        val chunkUs = chunk.sumOf { it.durationUs }
                        sentUs += chunkUs; dueUs += chunkUs
                        val wait = dueUs / 1000 - (System.nanoTime() - start) / 1_000_000
                        if (wait > 0) delay(wait) else if (wait < -80L) start = System.nanoTime() - dueUs * 1000L
                    }
                }
                mux.send(s0, header, messageType = MT_STREAM_HEADER); headerSent = true
                setPhase(l, AssistantPhase.SPEAKING)
                say("Speech: streaming ${text.length} characters (${chunks.size} chunks) from local ${c.localTtsModel.ifBlank { "auto" }} (sid=${c.localTtsVoice.ifBlank { "0" }}, ${firstPcm.synthStats}, ${firstPcm.gainStats})")
                val localRefTag = "local-${c.localTtsModel.ifBlank { "auto" }}"
                recordReferenceTtsRms(firstPcm.samples, firstPcm.rate, localRefTag)
                val normLocalFirst = normalizeSpeechCuePcm(firstPcm.samples, firstPcm.rate, localRefTag)
                if (firstPcm.rate > 0) pendingPackets.addAll(encoder.encode(ShortArray(firstPcm.rate * 120 / 1000)))
                pendingPackets.addAll(encoder.encode(normLocalFirst)); flushPairs(false)
                var chunkIdx = 1
                for (res in pcmChannel) {
                    val err = res.exceptionOrNull()
                    if (err is CancellationException) throw err
                    if (res.isFailure) { say("Speech: local TTS failed on chunk ${chunkIdx + 1} (${err?.message}); finishing early"); break }
                    val pcm = res.getOrThrow()
                    if (store.config.value.tts == TtsPath.LOCAL) {
                        say("Speech chunk ${chunkIdx + 1}: (${pcm.synthStats}, ${pcm.gainStats})")
                    }
                    if (pcm.rate != firstPcm.rate) { say("Speech: rate changed (${firstPcm.rate} -> ${pcm.rate}); skipping chunk ${chunkIdx + 1}"); chunkIdx++; continue }
                    if (pcm.samples.isNotEmpty()) {
                        recordReferenceTtsRms(pcm.samples, pcm.rate, localRefTag)
                        val normLocalChunk = normalizeSpeechCuePcm(pcm.samples, pcm.rate, localRefTag)
                        if (spacer.isNotEmpty()) pendingPackets.addAll(encoder.encode(spacer))
                        pendingPackets.addAll(encoder.encode(normLocalChunk))
                    }
                    if (chunkIdx < chunks.size) encodedChars += chunks[chunkIdx].length
                    chunkIdx++; flushPairs(false)
                }
                pendingPackets.addAll(encoder.finish()); flushPairs(true)
                delay(150); mux.send(s0, ByteArray(0), messageType = MT_STREAM_END)
                if (!l.simplified) sendNetEvent(l, m0, answer)
                if (complete) sendNetEvent(l, m0, voiceComplete(interaction, text, listen, card, streamed = true))
                val e389 = ThriftWriter().i64(1, System.currentTimeMillis()).i64(2, mono).i64(3, 7000).str(4, interaction).done()
                for (event in listOf(netEvent(EV_TTS_END_INFO, e389), answerAlive(mono))) { mux.send(m0, event, messageType = MT_NET_EVENT); delay(20) }
                finished = true; say("Answered: \"$text\"")
            } catch (cancel: CancellationException) {
                withContext(NonCancellable) {
                    val elapsedUs = if (start > 0L) (System.nanoTime() - start) / 1_000L else 0L
                    val actualUs = minOf(sentUs, elapsedUs)
                    val estTotal = if (encodedChars > 0 && sentUs > 0L) sentUs.toDouble() * text.length / encodedChars else 0.0
                    update(diaryTurnId) { it.copy(answer = truncateHeard(text, if (estTotal > 0.0) (actualUs / estTotal).coerceIn(0.0, 1.0) else 0.0), playedMs = actualUs / 1000L, problem = PREEMPTED_NOTE) }
                    if (headerSent) {
                        runCatching { mux.send(s0, ByteArray(0), messageType = MT_STREAM_END) }
                        runCatching { mux.send(m0, netEvent(EV_TTS_END_INFO, ThriftWriter().i64(1, System.currentTimeMillis()).i64(2, mono).i64(3, 0).str(4, interaction).done()), messageType = MT_NET_EVENT) }
                    }
                }
                throw cancel
            } finally {
                runCatching { encoder.close() }
                withContext(NonCancellable) {
                    if (startedStreaming) l.isTtsStreaming = false
                    if (finished && (isLive || turnSeq.get() == turnToken)) l.ttsFinishedAtMs = System.currentTimeMillis()
                }
            }
            return sentUs / 1000
        } finally { producer.cancel() }
    }

    private suspend fun stream(
        l: Link, interaction: String, transcript: String, text: String, packets: List<OpusPacket>, complete: Boolean, listen: Boolean,
        card: String? = null, diaryTurnId: String = interaction, turnToken: Long = turnSeq.get(), isLive: Boolean = false,
    ) {
        val mux = l.mux
        val m0 = checkNotNull(l.m0)
        val s0 = checkNotNull(l.s0)
        check(interaction !in l.partnerTurns || (link === l && l.partnerCanAnswer(interaction))) { "The glasses closed this 3p turn before playback" }
        if (!isLive && (interaction in l.preempted || turnSeq.get() != turnToken)) throw CancellationException("preempted before stream")
        if (interaction !in l.partnerTurns) preamble(l, interaction, transcript, text)
        val answer = netEvent(EV_VOICE_ACTION_RESPONSE, varm(interaction, transcript, text, card = card != null))
        val answerBeforeAudio = l.simplified && interaction in l.partnerTurns
        if (answerBeforeAudio) sendNetEvent(l, m0, answer)
        val mono = System.nanoTime() / 1_000_000
        val e388 = ThriftWriter().i64(1, System.currentTimeMillis()).i64(2, mono).str(3, interaction).done()
        mux.send(m0, netEvent(EV_TTS_START_INFO, e388), messageType = MT_NET_EVENT)
        delay(20)

        // Field 1 is the stream the glasses allocated. Without it they drop the stream silently.
        val streamInteraction = if (interaction in l.partnerTurns) l.sessionOf.getValue(interaction) else interaction
        val streamId = l.streamIds[interaction] ?: l.streamIds[streamInteraction] ?: l.latestStream
        val header = (if (streamId.isNotEmpty()) Wire.fieldString(1, streamId) else ByteArray(0)) +
            Wire.fieldString(2, interaction) + Wire.fieldVarint(4, 1) + Wire.fieldVarint(7, 1) + Wire.fieldVarint(19, 1)
        if (streamId.isEmpty()) say("No stream id from the glasses for this answer; it may not play")

        l.isTtsStreaming = true
        l.lastAnswerAsked = listen && ASKS.containsMatchIn(text)
        var headerSent = false
        var finished = false
        var start = 0L
        var sentUs = 0L
        val totalUs = packets.sumOf { it.durationUs }
        try {
            mux.send(s0, header, messageType = MT_STREAM_HEADER)
            headerSent = true
            setPhase(l, AssistantPhase.SPEAKING)
            start = System.nanoTime()
            var dueUs = 0L
            for ((i, chunk) in packets.chunked(2).withIndex()) {
                check(interaction !in l.partnerTurns || (link === l && l.partnerCanAnswer(interaction))) { "The glasses closed this 3p turn during playback" }
                if (!isLive && (interaction in l.preempted || turnSeq.get() != turnToken)) throw CancellationException("preempted during playback")
                val frame = chunk.fold(ByteArray(0)) { acc, p ->
                    acc + ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(p.data.size).array() + p.data
                }
                if (i == 0) {
                    mux.send(s0, frame, messageType = MT_STREAM_AUDIO)
                    if (l.simplified && !answerBeforeAudio) sendNetEvent(l, m0, answer)
                } else {
                    // A bare header: tagged with type 0, only the first 40 ms would ever play.
                    mux.send(s0, frame)
                }
                val chunkUs = chunk.sumOf { it.durationUs }
                sentUs += chunkUs
                dueUs += chunkUs
                val wait = dueUs / 1000 - (System.nanoTime() - start) / 1_000_000
                if (wait > 0) delay(wait)
            }
            mux.send(s0, ByteArray(0), messageType = MT_STREAM_END)
            if (!l.simplified) sendNetEvent(l, m0, answer)
            // Without it the glasses stay in their answering state with the mic on, and never offer a follow-up.
            if (complete) sendNetEvent(l, m0, voiceComplete(interaction, text, listen, card, streamed = true))

            val e389 = ThriftWriter().i64(1, System.currentTimeMillis()).i64(2, mono).i64(3, 7000).str(4, interaction).done()
            for (event in listOf(netEvent(EV_TTS_END_INFO, e389), answerAlive(mono))) {
                mux.send(m0, event, messageType = MT_NET_EVENT)
                delay(20)
            }
            finished = true
            say("Answered: \"$text\"")
        } catch (cancel: CancellationException) {
            withContext(NonCancellable) {
                val elapsedUs = if (start > 0L) (System.nanoTime() - start) / 1_000L else 0L
                val actualUs = minOf(sentUs, elapsedUs)
                val ratio = if (totalUs > 0L) (actualUs.toDouble() / totalUs.toDouble()).coerceIn(0.0, 1.0) else 0.0
                val heard = truncateHeard(text, ratio)
                update(diaryTurnId) { it.copy(answer = heard, playedMs = actualUs / 1000L, problem = PREEMPTED_NOTE) }
                if (headerSent) {
                    runCatching { mux.send(s0, ByteArray(0), messageType = MT_STREAM_END) }
                    val e389 = ThriftWriter().i64(1, System.currentTimeMillis()).i64(2, mono).i64(3, 0).str(4, interaction).done()
                    runCatching { mux.send(m0, netEvent(EV_TTS_END_INFO, e389), messageType = MT_NET_EVENT) }
                }
            }
            throw cancel
        } finally {
            withContext(NonCancellable) {
                l.isTtsStreaming = false
                if (finished && (isLive || turnSeq.get() == turnToken)) {
                    l.ttsFinishedAtMs = System.currentTimeMillis()
                }
            }
        }
    }

    /**
     * ev60. An answer that asks something has the glasses listen for the reply, without the wake word; any other answer
     * offers a follow-up, as the VARM's own shouldSmartFollowUp does.
     */
    private fun voiceComplete(interaction: String, text: String, listen: Boolean, card: String?, streamed: Boolean = false) = netEvent(
        EV_MWA_VOICE_INTERACTION_COMPLETE,
        interactionComplete(
            interaction, text, expectsAnswer = listen && ASKS.containsMatchIn(text), followUp = listen && text.isNotEmpty(), card = card,
            streamed = streamed,
        ),
    )

    /** ev392 VoiceActionResponseMessage: the answer has gone. */
    private fun answerAlive(mono: Long) =
        netEvent(EV_KEEP_AIR_SESSION_ALIVE, ThriftWriter().str(1, "VoiceActionResponseMessage").i32(2, (mono and 0xFFFF).toInt()).i32(3, 1).done())

    /** 5005: `<streamId>_<interactionId>_<pcmBytes>_<ms>`, the PCM bytes the glasses played. */
    private fun streamStatus(text: String) {
        val parts = text.split("_")
        if (parts.size < 4) return say("Stream status $text")
        val ms = parts.last().toLongOrNull() ?: return
        val pcm = parts[parts.size - 2].toLongOrNull() ?: return
        val interaction = parts.subList(1, parts.size - 2).joinToString("_")
        update(link?.typedOf?.get(interaction) ?: interaction) { it.copy(playedMs = pcm / PCM_BYTES_PER_MS) }
        if (pcm < (ms - PLAYED_SLACK_MS) * PCM_BYTES_PER_MS) say("The glasses played only ${pcm / PCM_BYTES_PER_MS} ms of $ms ms")
    }

    private val consecutiveUnclear = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var warmedTtsKey: String = ""
    @Volatile private var warmingTts: Boolean = false
    private fun allowUnclearRetry(): Boolean = consecutiveUnclear.incrementAndGet() <= 1
    private fun isUnclearReprompt(text: String): Boolean {
        val t = text.trim()
        return t == "잘 이해하지 못했어요. 다시 말씀해 주세요." ||
            t == "I didn't catch that. Please say it again."
    }
    private fun warmFallbackPhrasesAsync(locale: Locale) {
        val c = store.config.value
        if (c.tts != TtsPath.LOCAL || warmingTts) return
        val key = "${c.localTtsModel}:${c.localTtsVoice}:${c.localTtsSpeed}:" +
            "${c.localTtsPitch}:${c.localTtsNumSteps}:${locale.language}"
        if (warmedTtsKey == key) return
        val phrases = if (locale.language == "ko") listOf(
            "응답이 늦어지고 있어요. 다시 말씀해 주세요.",
            "잘 이해하지 못했어요. 다시 말씀해 주세요.",
            "잘 못 들었어요. 다시 말씀해 주세요.",
        ) else listOf(
            "That took too long. Please say it again.",
            "I didn't catch that. Please say it again.",
        )
        val expectedSeq = turnSeq.get()
        warmingTts = true
        scope.launch(Dispatchers.Default) {
            try {
                var doneAll = true
                delay(12_000L)
                for (phrase in phrases) {
                    if (turnSeq.get() != expectedSeq || liveAi.active || link?.isTtsStreaming == true) { doneAll = false; break }
                    runCatching {
                        LocalTtsManager.synthesize(
                            context, c.localTtsModel, c.localTtsVoice, phrase,
                            speedMultiplier = c.localTtsSpeed,
                            numStepsOverride = c.localTtsNumSteps,
                            pitchMultiplier = c.localTtsPitch,
                        )
                    }.onFailure { doneAll = false }
                }
                if (doneAll) warmedTtsKey = key
            } finally {
                warmingTts = false
            }
        }
    }

    private fun fallback(locale: Locale): String {
        val (none, sorry) = FALLBACKS[locale.toLanguageTag().substringBefore('-')] ?: FALLBACKS.getValue("en")
        return if (store.config.value.hasModel) sorry else none
    }

    /** Ask the model from the phone, without the glasses or the diary. */
    suspend fun ask(question: String): String = brain.answer(question, locale).text

    /**
     * A question typed or dictated in the app, answered there as text. It continues [conversation] if given, else
     * the open one. The id of its turn.
     */
    fun askFromPhone(question: String, conversation: String? = null): String {
        val id = UUID.randomUUID().toString()
        record(TurnRecord(id, System.currentTimeMillis(), question.trim(), source = TurnSource.PHONE, conversation = conversation.orEmpty()))
        scope.launch { answerHere(id) }
        return id
    }

    /** A question typed in the app, asked on a Display through its svc28 text query; null when it cannot be. Its turn's id. */
    fun askOnDisplay(question: String, conversation: String? = null): String? {
        val text = question.trim()
        val l = link
        if (plain(text).isEmpty() || !display() || l == null || l.m0 == null || l.s0 == null || typed != null) return null
        val id = UUID.randomUUID().toString()
        record(TurnRecord(id, System.currentTimeMillis(), text, source = TurnSource.PHONE, conversation = conversation.orEmpty()))
        val t = Typed(id, text)
        typed = t
        connection.submit { if (!t.asked.isCompleted) it.sendOnService(SVC_STATUS, SnApp.MT_SNINTENT, textQueryIntent(text)) }
        say("Asked the Display \"$text\"")
        scope.launch {
            val started = withTimeoutOrNull(TYPED_WAIT_MS) { t.started.await() } != null
            if (started) withTimeoutOrNull(TYPED_WAIT_MS) { t.asked.await() }
            // Taken by the glasses' words meanwhile, or now by the app.
            if (!t.asked.complete(Unit)) return@launch
            link?.typedOf?.values?.removeAll { it == id }
            if (typed === t) typed = null
            say(if (started) "The Display started the typed question but did not ask it; answering in the app" else "The Display did not take the typed question; answering in the app")
            answerHere(id)
        }
        return id
    }

    private fun liveAiNote(): String = LIVE_AI_NOTE + if (liveAiDetailed()) LIVE_AI_DETAILED else LIVE_AI_BRIEF

    /** [id]'s question again, with the model and settings as they are now; the new answer replaces the old one. */
    fun askAgain(id: String) {
        if (diary.turn(id) == null) return
        diary.update(id) { it.copy(answer = "", problem = "", remembered = emptyList(), actions = emptyList(), modelMs = 0) }
        scope.launch { answerHere(id) }
    }

    /** The conversation a question asked now from the app would continue, or null when it would start a new one. */
    fun openConversation(): String? = diary.openConversation(System.currentTimeMillis(), windowMs())

    private suspend fun answerHere(id: String) {
        val turn = diary.turn(id) ?: return
        val started = System.currentTimeMillis()
        val image = turn.image.takeIf { it.isNotEmpty() }?.let { runCatching { File(it).readBytes() }.getOrNull() }
        val audio = turn.audio.takeIf { it.isNotEmpty() }?.let { runCatching { File(it).readBytes() }.getOrNull() }
        val phone = turn.source == TurnSource.PHONE
        try {
            val reply = withTimeout(PHONE_BUDGET_MS) {
                brain.answer(
                    turn.question, if (phone) phoneLocale() else locale, pastOf(id), image,
                    if (turn.source == TurnSource.LIVE_AI) liveAiNote() else "", if (phone) Audience.PHONE else Audience.GLASSES,
                    audio = audio,
                )
            }
            diary.update(id) { it.copy(answer = reply.text, problem = "", remembered = reply.remembered, actions = reply.actions, modelMs = System.currentTimeMillis() - started) }
        } catch (error: Exception) {
            val why = if (error is TimeoutCancellationException) "no answer in ${PHONE_BUDGET_MS / 1000} s" else error.why() + lanHint(error)
            say("The model did not answer in the app: $why")
            diary.update(id) { it.copy(problem = why, modelMs = System.currentTimeMillis() - started) }
        }
    }

    /** [date]'s lines, written again if the day has exchanges they do not cover yet and its last conversation has closed. */
    fun writeLines(date: LocalDate) {
        if (!DAY_SUMMARY_ENABLED) return
        val turns = diary.turns.value.filter { it.date == date && it.answer.isNotBlank() && (it.problem.isEmpty() || it.problem == ANSWER_TOO_LATE) }
        if (turns.isEmpty()) return
        val lastAt = turns.maxOf { it.at }
        val written = diary.lines.value[date]
        if (written != null && written.writtenAt > lastAt) return
        if (System.currentTimeMillis() - lastAt < windowMs() || linesFailed[date] == lastAt || !store.config.value.hasModel) return
        if (!writing.add(date)) return
        scope.launch {
            try {
                val text = turns.joinToString("\n\n") { t ->
                    val how = when (t.source) {
                        TurnSource.PHONE -> " (written in the app)"
                        TurnSource.LIVE_AI -> " (during Live AI, showing the camera)"
                        TurnSource.GLASSES -> if (t.image.isNotEmpty()) " (with a photo of what they were looking at)" else ""
                    }
                    "Q$how: ${t.question.ifBlank { "(spoken audio)" }}\nA: ${t.answer}"
                }
                diary.setLines(date, brain.dayLines(text, phoneLocale()))
                linesFailed.remove(date)
            } catch (error: Exception) {
                linesFailed[date] = lastAt
                say("The day's lines for $date were not written: ${error.message}")
            } finally {
                writing.remove(date)
            }
        }
    }

    private fun windowMs(): Long = store.config.value.memoryMinutes * 60_000L

    /** The app's language: what the phone's own words are in. */
    private fun phoneLocale(): Locale = context.resources.configuration.locales[0]

    /** What the model has heard of [id]'s conversation before it. */
    private fun pastOf(id: String): List<Exchange> {
        val conversation = diary.turn(id)?.conversation ?: return emptyList()
        return diary.past(conversation, before = id).map {
            // A silent camera turn keeps the actions' names as its diary answer; the model gets only Visor's note of them.
            Exchange(it.question, if (it.onlyActed) "" else it.answer, it.actions)
        }
    }

    /** Into the diary, in the open conversation unless it names its own. */
    private fun record(turn: TurnRecord) {
        if (turn.conversation.isNotEmpty()) return diary.record(turn)
        // A follow-up continues the open conversation; a new "Hey Meta" only if it comes right after the last turn.
        val isFreshWake = link?.fresh?.contains(turn.interactionId) == true
        val conv = if (isFreshWake) UUID.randomUUID().toString() else diary.conversationAt(turn.at, windowMs())
        diary.record(turn.copy(conversation = conv))
    }

    private fun update(interaction: String, change: (TurnRecord) -> TurnRecord) = diary.update(interaction, change)

    private companion object {
        private const val DAY_SUMMARY_ENABLED = false
        // What the glasses say when there is no model, and when the model fails, in each language the wearer can speak.
        val FALLBACKS = mapOf(
            "en" to ("Visor is connected, but no AI model is set up yet. Add an API key in the app." to "Sorry, I couldn't get an answer."),
            "it" to ("Visor è collegato, ma non c'è ancora un modello. Aggiungi una chiave API nell'app." to "Scusa, non sono riuscito a ottenere una risposta."),
            "es" to ("Visor está conectado, pero aún no hay ningún modelo configurado. Añade una clave de API en la app." to "Lo siento, no he podido obtener una respuesta."),
            "fr" to ("Visor est connecté, mais aucun modèle n'est encore configuré. Ajoutez une clé API dans l'application." to "Désolé, je n'ai pas pu obtenir de réponse."),
            "de" to ("Visor ist verbunden, aber es ist noch kein Modell eingerichtet. Füge in der App einen API-Schlüssel hinzu." to "Entschuldigung, ich konnte keine Antwort bekommen."),
            "pt" to ("O Visor está conectado, mas ainda não há um modelo configurado. Adicione uma chave de API no app." to "Desculpe, não consegui obter uma resposta."),
            "nl" to ("Visor is verbonden, maar er is nog geen model ingesteld. Voeg een API-sleutel toe in de app." to "Sorry, ik kon geen antwoord krijgen."),
            "tr" to ("Visor bağlı, ancak henüz bir model ayarlanmadı. Uygulamada bir API anahtarı ekleyin." to "Üzgünüm, bir yanıt alamadım."),
            "hi" to ("Visor कनेक्ट है, लेकिन अभी कोई मॉडल सेट नहीं है। ऐप में एक API कुंजी जोड़ें।" to "माफ़ कीजिए, मुझे जवाब नहीं मिल सका।"),
            "ja" to ("Visorは接続されていますが、まだモデルが設定されていません。アプリでAPIキーを追加してください。" to "すみません、回答を取得できませんでした。"),
            "ko" to ("모델 설정을 확인해 주세요." to "응답이 지연됐어요. 다시 말씀해 주세요."),
            "zh" to ("Visor 已连接，但还没有设置模型。请在应用中添加 API 密钥。" to "抱歉，我没能获得回答。"),
            "vi" to ("Visor đã kết nối, nhưng chưa có model AI. Hãy thêm API key trong ứng dụng." to "Xin lỗi, tôi không lấy được câu trả lời."),
            "ru" to ("Visor подключён, но модель ИИ ещё не настроена. Добавьте ключ API в приложении." to "Извините, не удалось получить ответ."),
            "uk" to ("Visor підключено, але модель ШІ ще не налаштовано. Додайте ключ API в застосунку." to "Вибачте, не вдалося отримати відповідь."),
            "pl" to ("Visor jest połączony, ale nie ma jeszcze skonfigurowanego modelu AI. Dodaj klucz API w aplikacji." to "Przepraszam, nie udało mi się uzyskać odpowiedzi."),
            "cs" to ("Visor je připojený, ale zatím není nastavený žádný model AI. Přidejte klíč API v aplikaci." to "Promiňte, nepodařilo se mi získat odpověď."),
            "ro" to ("Visor este conectat, dar încă nu este configurat niciun model AI. Adaugă o cheie API în aplicație." to "Îmi pare rău, nu am putut obține un răspuns."),
            "hu" to ("A Visor csatlakoztatva van, de még nincs beállítva AI-modell. Adj hozzá egy API-kulcsot az alkalmazásban." to "Sajnálom, nem sikerült választ kapnom."),
            "el" to ("Το Visor είναι συνδεδεμένο, αλλά δεν έχει ρυθμιστεί ακόμα μοντέλο AI. Προσθέστε ένα κλειδί API στην εφαρμογή." to "Συγγνώμη, δεν μπόρεσα να λάβω απάντηση."),
            "sv" to ("Visor är anslutet, men ingen AI-modell är inställd ännu. Lägg till en API-nyckel i appen." to "Tyvärr, jag kunde inte få något svar."),
            "da" to ("Visor er forbundet, men der er endnu ikke sat nogen AI-model op. Tilføj en API-nøgle i appen." to "Beklager, jeg kunne ikke få et svar."),
            "nb" to ("Visor er tilkoblet, men ingen AI-modell er satt opp ennå. Legg til en API-nøkkel i appen." to "Beklager, jeg fikk ikke noe svar."),
            "fi" to ("Visor on yhdistetty, mutta tekoälymallia ei ole vielä määritetty. Lisää API-avain sovelluksessa." to "Valitettavasti en saanut vastausta."),
            "he" to ("Visor מחובר, אבל עדיין לא הוגדר מודל AI. יש להוסיף מפתח API באפליקציה." to "סליחה, לא הצלחתי לקבל תשובה."),
            "ar" to ("Visor متصل، لكن لم يتم إعداد نموذج ذكاء اصطناعي بعد. أضف مفتاح API في التطبيق." to "عذرًا، لم أتمكن من الحصول على إجابة."),
            "id" to ("Visor sudah terhubung, tetapi belum ada model AI yang disiapkan. Tambahkan kunci API di aplikasi." to "Maaf, saya tidak bisa mendapatkan jawaban."),
            "th" to ("Visor เชื่อมต่อแล้ว แต่ยังไม่ได้ตั้งค่าโมเดล AI โปรดเพิ่มคีย์ API ในแอป" to "ขออภัย ไม่สามารถรับคำตอบได้"),
        )
        const val FACTORY_PROCESSING_S = 20L
        const val DELIVERY_MS = 3_500L
        const val HOLD_ON_MS = 3_000L
        // 5005 counts the PCM played at 96 bytes per millisecond.
        const val PCM_BYTES_PER_MS = 96L
        // Played this much short of the whole still counts as played.
        const val PLAYED_SLACK_MS = 10L
        // How long a question waits for the phone's own words in a speech language the glasses lack.
        const val OWN_WORDS_MS = 4_000L
        /** How long the glasses' own recognition gets to send its ev57 before the server's answer goes instead. */
        const val OWN_RECOGNITION_GRACE_MS = 500L
        // From the glasses' question to the phone's own words for it, in a language the glasses do not hear.
        const val HEARD_WAIT_MS = 8_000L
        // Glasses that never close their microphone time out on a longer wait (#170).
        const val MIC_END_WAIT_MS = 2_000L
        const val SESSION_USE_CASE = 7L
        const val LIVE_AI_USE_CASE = 3L
        const val REMOTE_SUCCESS = 12L
        const val WAKE_VERIFICATION_WAIT_MS = 5_000L
        const val SESSION_COMPLETED = 5L
        const val SESSION_STOPPED = 6L
        const val SESSION_STOPPING = 10L
        val PARTNER_END_STATES = setOf(SESSION_COMPLETED, SESSION_STOPPED, SESSION_STOPPING)
        const val REGISTER_AGAIN_MS = 2_500L
        // svc15's statuses for a channel its restarted assistant closed.
        val CHANNEL_GONE = setOf(0xc002, 0xc010)
        const val QUESTION_GRACE_MS = 1_000L
        const val AUDIO_TAIL_MS = 400L
        const val UNCLAIMED_AUDIO_MS = 900L
        // How long a 3p turn waits for the rest of its question before it is answered.
        const val PARTNER_JOIN_MS = 200L
        const val LONE_WORD_WAIT_MS = 1_500L
        const val LONE_WORD_POLL_MS = 200L
        const val JOIN_POLL_MS = 120L
        const val MISHEARD_WAKE_WAIT_MS = 2_800L
        const val BARE_NOUN_EXTRA_MS = 450L
        const val POST_SEGMENT_SETTLE_MS = 360L
        // ev57 field 11, invocationMethod: 1 for the wake word, 3 for the reply to an answer that asked something, 5 for
        // a question after any other answer.
        val FOLLOW_UP_INVOCATIONS = setOf(3L, 5L)
        const val FRESH_WINDOW_MS = 2 * 60_000L
        val WAKE_WORD_ONLY = Regex(
            """^((hey|hej|hi|ehi|ei|ok|okay)?[ ,]*(meta|mata|metta|matta|meda)|(헤이|하이|헬로|오케이|이봐|야)?[ ,]*(메타|매타|메따|메다)|헤이메타|하이메타|메타야|메타아|(хей|хэй|хай|эй)([ ,]+(мета|мэта|метта|мэтта|это|вета))?|мета|мэта|метта|мэтта|вета|всем[ ,]+это)[.!?]*$""",
            RegexOption.IGNORE_CASE,
        )
        // A wake phrase at the start of a question, with the punctuation after it.
        val WAKE_WORD_START = Regex(
            """^((hey|hej|hi|ehi|ei|ok|okay)?[ ,]*(meta|mata|metta|matta|meda)|(헤이|하이|헬로|오케이|이봐|야)[ ,]*(메타|매타|메따|메다)|헤이메타|하이메타|메타야|메타아|(хей|хэй|хай|эй)([ ,]+(мета|мэта|метта|мэтта|это|вета))?|мета|мэта|метта|мэтта|вета|всем[ ,]+это)[ ,.!?]+""",
            RegexOption.IGNORE_CASE,
        )
        // Stage 2 control constants
        const val DUPLICATE_TURN_WINDOW_MS = 2_500L
        const val ECHO_COOLDOWN_MS = 1_200L
        const val LIVE_TRIGGER_DEBOUNCE_MS = 2_500L
        private val ELEVATOR_ONLY_RX = Regex("^엘리베이터[.?!,~]*$")
        private val ELEVATOR_CONT_RX = Regex("(?:어디|몇\\s*층|위치|고장|버튼|타야|있어|있나|보여)")
        val MISHEARD_WAKE_WORD = Regex("^(?:(?:헤이|하이|에이|오케이|이|일|해이)?\\s*(?:메타|매타|메따|메다|베타|네타)|(?:hey|hi|ok|okay)\\s+meta|hey|meta|[1-9][0-9]*\\s*m|헬멧\\s*타|헬메\\s*타|해임\\s*했다|혜미\\s*타|에메\\s*타|에미터|헤이\\s*미터|매매\\s*타(?:\\s*베타)?|해\\s*미\\s*타|헤\\s*미\\s*타|해\\s*메\\s*타|헤\\s*메\\s*타|해\\s*미\\s*따|헤\\s*미\\s*따|해\\s*이\\s*타|헤\\s*이\\s*타|애\\s*미\\s*타|에\\s*미\\s*타|헤\\s*비\\s*타|해\\s*비\\s*타|헤비\\s*메탈)[.?!,~]*$", RegexOption.IGNORE_CASE)
        const val FOLLOW_UP_STOP_WINDOW_MS = 25_000L
        const val MIN_UTTERANCE_CHARS = 2
        val SENTENCE_SPLIT_REGEX = Regex("(?<=[.!?。？！])\\s+|\\n+")
        val FIRST_CLAUSE_PUNCT_REGEX = Regex("[,;，、:]\\s+")
        val FIRST_CLAUSE_KO_REGEX = Regex("(?<=(?:는데|지만|하며|하고|이라서|라서|여서|아서|어서|니까|거든))\\s+")
        val KO_PREDICATE_END = Regex("(?:요|다|까|니|야|어|아|지|네|래|봐|줘|해|돼|와|가|고|나|죠)$")
        const val INCOMPLETE_PAUSE_EXTRA_MS = 1_000L
        const val TURN_STOP_TIMEOUT_MS = 2_000L
        const val TURN_MAX_WAIT_MS = 55_000L
        const val STOPPED_LOCALLY = "stopped locally"
        const val PREEMPTED_NOTE = "interrupted by new turn"
        const val UNIFIED_SPEECH_RMS = 3200.0
        const val PARTIAL_STOP_DEBOUNCE_MS = 220L
        const val TOOL_FALLBACK_WINDOW_MS = 18_000L
        val STOP_WORDS_ONLY = Regex(
            """^(?:(?:어|음|아|자|이제|그럼|응|네|예|바이저|보이저|오케이|메타|헤이\s*메타)[,\s]+)*(그만|그만해(?:\s*줘|\s*주세요)?|그만할게|그만하자|그만둘게|종료|종료좀|종료해(?:\s*줘|\s*주세요|\s*요)?|종료합니다|종료할게|종료할래|종료하자|종료하라고|종료시켜(?:\s*줘)?|종료요|종요|중료|대화\s*종료(?:\s*좀|\s*요|\s*해(?:\s*줘|\s*주세요|\s*요)?)?|대화\s*끝(?:내(?:\s*줘|\s*주세요)?)?|끝|끝내(?:\s*줘|\s*주세요)?|멈춰(?:\s*줘|\s*주세요)?|중지|중지해(?:\s*줘|\s*주세요)?|취소|취소해(?:\s*줘|\s*주세요)?|바이저\s*꺼(?:\s*줘)?|보이저\s*꺼(?:\s*줘)?|조용히|조용|됐어|됐어요|stop|cancel|quiet|never\s*mind|bye|goodbye)[.!?,~\s]*$""",
            RegexOption.IGNORE_CASE,
        )
        val STOP_WORDS_IMMEDIATE = Regex(
            """^(?:(?:어|음|아|자|이제|그럼|응|네|예|바이저|보이저|오케이|메타|헤이\s*메타)[,\s]+)*(그만|그만해(?:\s*줘|\s*주세요)?|그만할게|그만하자|그만둘게|종료|종료좀|종료해(?:\s*줘|\s*주세요|\s*요)?|종료합니다|종료할게|종료할래|종료하자|종료하라고|종료시켜(?:\s*줘)?|종료요|종요|중료|대화\s*종료(?:\s*좀|\s*요|\s*해(?:\s*줘|\s*주세요|\s*요)?)?|대화\s*끝(?:내(?:\s*줘|\s*주세요)?)?|끝내(?:\s*줘|\s*주세요)?|멈춰(?:\s*줘|\s*주세요)?|중지|중지해(?:\s*줘|\s*주세요)?|취소해(?:\s*줘|\s*주세요)?|바이저\s*꺼(?:\s*줘)?|보이저\s*꺼(?:\s*줘)?|stop|never\s*mind|goodbye)[.!?,~\s]*$""",
            RegexOption.IGNORE_CASE,
        )
        val TOOL_FALLBACK_YES = Regex(
            """^(?:응|어|어어|네|예|그래|좋아|좋아요|해|해\s*줘|해\s*주세요|찾아|찾아\s*줘|찾아\s*봐|검색|검색해|검색해\s*줘|검색해\s*주세요|웹\s*검색|다시|다시\s*해\s*줘|한\s*번\s*더|확인해|확인해\s*줘|부탁해|부탁해요|오케이|ok|okay|yes|yeah|sure|please|go\s+ahead)[.!?,~\s]*$""",
            RegexOption.IGNORE_CASE,
        )
        val TOOL_FALLBACK_NO = Regex(
            """^(?:아니|아니야|아니요|아뇨|싫어|괜찮아|괜찮아요|필요\s*없어|필요\s*없어요|안\s*해|안\s*해도\s*돼|됐어|됐어요|말고|취소|취소해|그만|종료|no|nope|cancel|never\s*mind)[.!?,~\s]*$""",
            RegexOption.IGNORE_CASE,
        )
        val TRANSLATE_START_TRIGGER = Regex(
            """^(?:지금부터\s*)?(?:(?:일본어|중국어|영어|스페인어|프랑스어|독일어|베트남어|태국어)(?:로|으로)?\s*)?""" +
                """(?:실시간(?:으로)?\s*)?통역(?:\s*(?:모드(?:로)?(?:\s*(?:시작|해\s*줘|해줘|켜\s*줘|켜줘|켜\s*주세요|켜\s*달라(?:고)?|틀어\s*줘|전환(?:해\s*줘)?))?""" +
                """|시작|해\s*줘|해줘|켜\s*줘|켜줘|켜\s*주세요|켜\s*달라(?:고)?|부탁해|부탁해요))?[.!?,~\s]*$""" +
                """|^(?:[0-9]+\s*m\s*)?(?:지금부터\s*)?(?:(?:일본어|중국어|영어|스페인어|프랑스어|독일어|베트남어|태국어)(?:로|으로)?\s*)?""" +
                """(?:실시간(?:으로)?\s*)?(?:통영|분용|동역)\s*모드(?:로)?\s*(?:시작|해\s*줘|해줘|켜\s*줘|켜줘|켜\s*주세요|켜\s*달라(?:고)?|틀어\s*줘|부탁해|부탁해요)[.!?,~\s]*$""" +
                """|^(?:(?:start|open|turn\s+on)\s+)?""" +
                """(?:(?:live|real[- ]?time)\s+(?:translate|translation|interpreter)(?:\s+mode)?""" +
                """|(?:translate|translation|interpreter)\s+mode)""" +
                """(?:\s+(?:in|to|for)\s+(?:english|japanese|chinese|spanish|french|german|vietnamese|thai))?[.!?,~\s]*$""",
            RegexOption.IGNORE_CASE,
        )
        val KO_BACKCHANNEL_ONLY = Regex(
            """^(응|어|음|으음|네|예|아|오|흠|허|그래|알았어|알겠어|맞아|오케이|근데\s*음|근데\s*어|그러면\s*아|그럼\s*아|어\s*음|음\s*어|uh|um|mm|hmm|yeah|yes|ok|okay)[.!?,~\s]*$""",
            RegexOption.IGNORE_CASE,
        )
        val INCOMPLETE_PAUSE_END = Regex(
            """((그리고|근데|그런데|그래서|그러면|그러니까|저기|잠깐|잠시만|대해|대해서|관해|관해서|중\s*하나|중에|에서|에게|한테|으로|부터|까지|[,…]+)$|(?:^|\s)(어|음|그)$)""",
        )
        val OCI_PREFIX_START = Regex("""^(오씨아이|oci|에이전트)[ ,.!?]+""", RegexOption.IGNORE_CASE)
        val LIVE_AI_START_TRIGGER = Regex(
            """^(?:제미나이\s*라이브\s*(?:온|켜|켜줘|시작|실행|연결)|라이브\s*(?:에이아이|ai)\s*(?:온|켜|켜줘|시작|실행|연결)|라이브\s*(?:모드(?:로|를|을)?\s*)?(?:좀\s*|바로\s*|다시\s*)?(?:시작|켜|켜\s*줘|온|전환|바꿔|바꿔\s*줘)|라이브\s*모드|start\s+live\s+ai|live\s+ai\s+(?:on|mode))[.!?,~\s]*$""",
            RegexOption.IGNORE_CASE,
        )
        val LIVE_EXIT_TRIGGER = Regex(
            """^(?:제미나이\s*라이브\s*(?:오프|꺼|꺼줘|종료|끝내|끝내줘|끝|중지|중지해|끄기)|라이브\s*(?:에이아이|ai|모드)?\s*(?:오프|꺼|꺼줘|종료|끝내|끝내줘|끝|중지|중지해|끄기)|(?:실시간\s*)?(?:통역|번역)\s*(?:모드)?\s*(?:오프|꺼|꺼줘|종료|끝내|끝내줘|끝|중지|중지해|끄기)|대화\s*모드(?:로\s*(?:전환|돌아가|돌아가줘|복귀|복귀해|변경|바꿔|바꿔줘)|로|\s*(?:켜|켜줘|시작))?|(?:그만해줘|그만해|그만하자|그만|종료해줘|종료해|종료|끝내줘|끝내|중지해|중지)|(?:stop|end|exit|turn\s+off)\s+(?:live\s+ai|live\s+mode|translate|translation|interpreter)(?:\s+mode)?|(?:live\s+ai|translate|translation)\s+off|(?:back\s+to\s+)?conversation\s+mode)[.!?,~\s]*$""",
            RegexOption.IGNORE_CASE,
        )
        const val MIN_MODEL_MS = 6_000L
        const val PHOTO_WAIT_MS = 8_000L
        // Keep above CloudTts readTimeout (30 s); phone TTS fallback is blocked when Cloud TTS is active.
        const val CLOUD_SPEECH_WAIT_MS = 35_000L
        const val PHOTO_MAX_BYTES = 20_000_000L
        const val MCP_WAIT_MS = 8_000L
        // A turn waits this long at most for the glasses to describe tools it has not seen.
        const val DESCRIBE_WAIT_MS = 1_500L
        const val DESCRIBE_RETRY_MS = 60_000L
        const val INTENT_WAIT_MS = 5_000L
        // How long a question typed in the app waits for the Display to start it, then to ask it.
        const val TYPED_WAIT_MS = 5_000L
        // Some pairs send the question's photo on "Sharing" just before it; a low-res one is about 13 KB.
        const val EARLY_IMAGE_MS = 10_000L
        const val EARLY_MAX_BYTES = 2_000_000L
        // The glasses' OCR (ev65) follows the question within about 1.2 s.
        const val OCR_WAIT_MS = 2_500L
        const val MAX_OCR = 4_000

        // How long a reply asked for waits for its words.
        const val REPLY_WAIT_MS = 30_000L
        const val PHONE_BUDGET_MS = 60_000L
        // After a conversation closes, a moment before its day's lines are written.
        const val LINES_GRACE_MS = 2_000L
    }
}

/** What the glasses understand as giving up a reply. */
private val CANCEL_INTENTS = setOf("IN:CANCEL", "IN:NEVER_MIND", "IN:STOP", "IN:NEGATE_INTENT", "IN:CANCEL_MESSAGE")

/** The glasses' own device intents Visor hands back to them (ev380) on a Display: volume and brightness only. */
private val DEVICE_INTENTS = setOf(
    "IN:SET_VOLUME", "IN:INCREASE_VOLUME", "IN:DECREASE_VOLUME", "IN:MUTE_VOLUME", "IN:UNMUTE_VOLUME",
    "IN:SET_BRIGHTNESS", "IN:INCREASE_BRIGHTNESS", "IN:DECREASE_BRIGHTNESS", "IN:MAXIMIZE_BRIGHTNESS",
)

/** The text of [name] in the glasses' slot map (field 26): each slot is a list of {1 name, 4 text, 5 start, 6 end}. */
internal fun slot(slots: Any?, name: String): String =
    ((slots as? Map<*, *>)?.get(name) as? List<*>)?.firstOrNull().asStruct()[4].asText().trim()

/** 1026 is either the bare locale string or `{1: locale}`. */
private fun parseLocale(payload: ByteArray): Locale {
    val text = if (payload.size > 2 && payload[0] == 0x0a.toByte() && payload[1].toInt() == payload.size - 2) {
        payload.copyOfRange(2, payload.size).decodeToString()
    } else {
        payload.decodeToString()
    }
    return Locale.forLanguageTag(text.trim().replace('_', '-')).takeIf { it.language.isNotEmpty() } ?: Locale.US
}

private fun isUuid(s: String) = s.length == 36 && s.count { it == '-' } == 4

/** Letters and digits only, lower case: typed text and the glasses' words for it compare equal. */
private fun plain(s: String) = s.filter(Char::isLetterOrDigit).lowercase()

private fun hex(b: ByteArray): String = b.toHexString(0, minOf(24, b.size))

private fun present(s: String) = if (s.isEmpty()) "empty" else "present"

private fun Throwable.why() = message ?: this::class.simpleName.orEmpty()

// The private IPv4 address a connect error names as the server ("to host/192.168.1.2"). Not the phone's own address
// after "from", which is private on any home Wi-Fi.
private val HOME_ADDRESS = Regex("to \\S*/(10|192\\.168|172\\.(1[6-9]|2\\d|3[01])|169\\.254)\\.\\d+\\.\\d+")
private const val LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"

/** A Thrift struct in one line: scalars and short strings shown, structs by their field ids. */
internal fun describe(body: ByteArray): String {
    val f = runCatching { Thrift.loads(body) }.getOrNull() ?: return hex(body)
    return describeRead(f)
}

/** Every value, nested, for reading what the glasses' understanding carries. */
internal fun deep(value: Any?, depth: Int = 0): String = when {
    depth > 6 -> "…"
    value is Map<*, *> -> value.entries.joinToString(", ", "{", "}") { (k, v) -> "$k=${deep(v, depth + 1)}" }
    value is List<*> -> value.joinToString(", ", "[", "]") { deep(it, depth + 1) }
    value is String -> "\"" + value.take(120) + "\""
    value is ByteArray -> runCatching { deep(Thrift.loads(value), depth + 1) }.getOrElse { "${value.size}B" }
    else -> value.toString()
}

private fun describeRead(value: Any?): String {
    val f = value.asStruct()
    return f.entries.joinToString(" ", "{", "}") { (k, v) ->
        k.toString() + "=" + when (v) {
            is String -> if (isUuid(v)) "uuid" else "\"" + v.take(40) + "\""
            is Map<*, *> -> "{" + v.keys.joinToString(",") + "}"
            is List<*> -> "[${v.size}]"
            is ByteArray -> "${v.size}B"
            else -> v.toString()
        }
    }
}

/**
 * The named MMAI_ONFRAME_KILLSWITCH from a StartInteraction's server ASR context (18.41), not the bare top-level
 * 41: the two can disagree, and only the named one says whether the glasses mean to stop sending frames.
 */
internal fun namedKillswitch(fields: Map<Int, Any?>): Boolean? =
    ((fields[18].asStruct()[41] as? Map<*, *>)?.get("MMAI_ONFRAME_KILLSWITCH")) as? Boolean

/** The problem of an answer that came after the glasses had closed its turn: kept, never spoken. */
const val ANSWER_TOO_LATE = "too late for the glasses"

/** The problem of a turn the glasses did themselves, with no answer from Visor. */
const val ON_GLASSES = "done on the glasses"

/** An answer that ends on a question. */
private val ASKS = Regex("""[?？؟][\s"'”’»)]*$""")

/** The diary's answer for a turn that only acted: its actions' names. */
private fun List<ToolAction>.asAnswer() = joinToString { it.what }

/** A turn whose diary answer is only its actions' names. */
val TurnRecord.onlyActed: Boolean get() = actions.isNotEmpty() && answer == actions.asAnswer()

/** What the glasses understand as pausing, resuming or skipping what plays. */
private val MEDIA_CONTROLS = mapOf(
    "IN:PAUSE_MUSIC" to MediaControl.PAUSE, "IN:PAUSE_MEDIA" to MediaControl.PAUSE,
    "IN:PAUSE_PODCAST" to MediaControl.PAUSE, "IN:PAUSE_AUDIOBOOK" to MediaControl.PAUSE,
    "IN:RESUME_MUSIC" to MediaControl.RESUME, "IN:RESUME_MEDIA" to MediaControl.RESUME, "IN:RESUME_PODCAST" to MediaControl.RESUME,
    "IN:STOP_MUSIC" to MediaControl.STOP, "IN:STOP_MEDIA" to MediaControl.STOP,
    "IN:STOP_PODCAST" to MediaControl.STOP, "IN:STOP_AUDIOBOOK" to MediaControl.STOP,
    "IN:SKIP_TRACK_MUSIC" to MediaControl.NEXT, "IN:PLAY_NEXT_SONG" to MediaControl.NEXT,
    "IN:PREVIOUS_TRACK_MUSIC" to MediaControl.PREVIOUS, "IN:PLAY_PREVIOUS_SONG" to MediaControl.PREVIOUS,
    "IN:REPLAY_MUSIC" to MediaControl.RESTART, "IN:START_OVER_MEDIA" to MediaControl.RESTART,
)

private const val APP_GROUP_CONVERSATIONS = 47L

/** ev289's mode for a Live AI session. */
private const val MODE_LIVE_AI = 2L

/** The most a NetEvent goes as in one piece, and the size of each piece of a bigger one, as the Meta app sends them. */
private const val SEGMENT_BYTES = 1_024

private const val LIVE_AI_NOTE =
    "This is Live AI: a continuous spoken conversation. NEVER guess, invent, or describe any visual scene unless you have actually received a camera image frame in this session. If no camera frame has arrived yet, say clearly that you cannot see anything right now."

private const val LIVE_AI_BRIEF = " Answer briefly and naturally; speak only about what matters to the question."

private const val LIVE_AI_DETAILED = " The wearer asked for detailed answers: explain fully, with the details you can see, still in speech."
