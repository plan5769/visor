package com.macedonga.visor.connection

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.view.View
import android.widget.RemoteViews
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import com.macedonga.visor.MainActivity
import com.macedonga.visor.R
import com.macedonga.visor.dat.ManifestSync
import com.macedonga.visor.core.assistant.Assistant
import com.macedonga.visor.core.assistant.AssistantConfigStore
import com.macedonga.visor.core.assistant.Hearing
import com.macedonga.visor.core.connection.GlassesConnection
import com.macedonga.visor.core.connection.GlassesLink
import com.macedonga.visor.core.connection.GlassesState
import com.macedonga.visor.core.connection.GlassesTarget
import com.macedonga.visor.outside.AssistantModeController
import com.macedonga.visor.setup.Provisioner
import com.macedonga.visor.outside.MetaSwitchActivity
import kotlinx.coroutines.delay
import com.macedonga.visor.core.identity.Diagnosis
import com.macedonga.visor.core.media.BroadcastPhase
import com.macedonga.visor.core.media.GlassesConfig
import com.macedonga.visor.core.media.LivePhase
import com.macedonga.visor.core.media.LiveStream
import com.macedonga.visor.core.media.MediaImport
import com.macedonga.visor.core.session.LinkState
import com.macedonga.visor.core.settings.GlassesSettings
import com.macedonga.visor.core.transport.LeKeeper
import com.macedonga.visor.gallery.ImportChoice
import com.macedonga.visor.gallery.importOnItsOwn
import com.macedonga.visor.gallery.notePlaces
import com.macedonga.visor.home.moodWords
import com.macedonga.visor.features.Features
import com.macedonga.visor.features.keepFocusOnWear
import com.macedonga.visor.language.keepAssistantConfig
import com.macedonga.visor.log.EventLog
import com.macedonga.visor.notify.PhoneContacts
import com.macedonga.visor.outside.DeveloperMode
import com.macedonga.visor.outside.Glimpse
import com.macedonga.visor.outside.Outside
import com.macedonga.visor.settings.KeepOnGlasses
import com.macedonga.visor.settings.PhoneSteady
import com.macedonga.visor.settings.keepCustomWakePhrase
import com.macedonga.visor.settings.keepMuseWithWakeWord
import com.macedonga.visor.ui.allows
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/** The foreground service holding the one session with the glasses. */
@AndroidEntryPoint
class GlassesService : Service() {

    @Inject
    lateinit var connection: GlassesConnection

    // Injected so it exists from the first link: it registers as the glasses' assistant on READY.
    @Inject
    lateinit var assistant: Assistant

    @Inject
    lateinit var contacts: PhoneContacts

    @Inject
    lateinit var kind: LinkKind

    @Inject
    lateinit var keeper: LeKeeper

    @Inject
    lateinit var media: MediaImport

    @Inject
    lateinit var importChoice: ImportChoice

    @Inject
    lateinit var live: LiveStream

    @Inject
    lateinit var glassesConfig: GlassesConfig

    @Inject
    lateinit var assistantConfig: AssistantConfigStore

    @Inject
    lateinit var modeController: AssistantModeController

    @Inject
    lateinit var log: EventLog

    @Inject
    lateinit var developer: DeveloperMode

    @Inject
    lateinit var provisioner: Provisioner

    @Inject
    lateinit var glassesSettings: GlassesSettings

    @Inject
    lateinit var steady: PhoneSteady

    @Inject
    lateinit var keepOnGlasses: KeepOnGlasses

    // Injected so the widget and the Quick Settings tile follow the glasses while no screen is open.
    @Inject
    lateinit var outside: Outside

    @Inject
    lateinit var manifests: ManifestSync


    @Inject
    lateinit var features: Features

    @Inject
    lateinit var hearing: Hearing

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var started = false

    /** The notification collector, held so it can be stopped before anything else is. */
    private var notifications: Job? = null

    /** What the collector last posted, for a later start intent to post again. */
    @Volatile
    private var posted: Notification? = null

    @Volatile
    private var linkStarted: Boolean = false

    private var modeSwitchJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createNotificationChannel(this)
        running = true
        if (intent?.action == ACTION_STOP_LIVE) {
            if (assistant.liveAiPhase.value.name !in setOf("OFF", "IDLE")) {
                assistant.stopLiveAi("notification stop", returnToConversation = false)
            } else {
                live.stop()
            }
            return START_STICKY
        }
        if (intent?.action == ACTION_STOP_LIVE_AI) {
            assistant.stopLiveAi("notification stop live ai", returnToConversation = false)
            return START_STICKY
        }
        if (intent?.action == ACTION_TOGGLE_LIVE_VISION) {
            if (started) {
                assistant.toggleLiveCamera("notification quick action")
            }
            return START_STICKY
        }

        // Without Bluetooth there is no link to hold.
        if (!bluetoothAllowed(this)) {
            stopSelf()
            return START_NOT_STICKY
        }

        val shown = posted ?: notification(Status(getString(R.string.mood_searching), null, false, null, null))
        // With the microphone type too, Android lets the phone's speech recogniser hear the glasses while Visor is in
        // the background (a phone language such as Russian). That type can only be taken while Visor is in front, so
        // from the background the service starts without it, and Visor's screen adds it on its next resume.
        val withMic = allows(Manifest.permission.RECORD_AUDIO)
        val withLoc = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q &&
            (allows(Manifest.permission.ACCESS_FINE_LOCATION) || allows(Manifest.permission.ACCESS_COARSE_LOCATION))
        val fgTypes = listOfNotNull(
            if (withMic && withLoc) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else null,
            if (withMic) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else null,
            if (withLoc) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else null,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
        ).distinct()
        var fgStarted = false
        var fgError: Exception? = null
        for (t in fgTypes) {
            try {
                startForeground(NOTIFICATION_ID, shown, t)
                fgStarted = true
                break
            } catch (e: Exception) {
                fgError = e
            }
        }
        if (!fgStarted && fgError != null) throw fgError
        if (intent?.action == ACTION_HEAR) return START_STICKY

        // One session only: later intents switch pair or retry.
        val justStarted = !started
        if (!started) {
            started = true
            provisioner.status
            assistant.onSwitchToMetaVoice = { GlassesService.switchToMeta(this) }
            scope.launch {
                var lastAutoReissueAtMs = 0L
                connection.state.collect { state ->
                    if (modeController.isMetaMode.value) return@collect
                    if (state.diagnosis != Diagnosis.EVICTED || state.link == LinkState.READY) return@collect
                    if (provisioner.status.value is Provisioner.Status.Running) return@collect
                    val address = (state.target?.link as? GlassesLink.Bluetooth)?.address ?: return@collect
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - lastAutoReissueAtMs < 60_000L) return@collect
                    lastAutoReissueAtMs = now
                    log.add("Service: EVICTED detected in Visor mode, requesting fresh key for $address")
                    provisioner.startWithFreshKey(address)
                }
            }
            if (!modeController.isMetaMode.value && intent?.action != ACTION_MODE_VISOR) {
                linkStarted = true
                connection.start(scope, targetFrom(intent))
            }
            contacts.start(scope)
            moveToLe()
            holdLe()
            notePlaces(this, scope, connection, media.places)
            importOnItsOwn(this, scope, connection, media, importChoice)
            keepAssistantConfig(scope, connection, glassesConfig, glassesSettings, assistantConfig, log)
            developer.keep(scope)
            keepCameraInLine(scope, glassesSettings, assistantConfig, log)
            keepMuseWithWakeWord(scope, glassesSettings, log)
            keepCustomWakePhrase(scope, this, connection, assistant)
            keepFocusOnWear(scope, connection, features, hearing, log)
            keepLandscape(scope, connection, glassesSettings, glassesConfig, log)
            media.steadiedOnGlasses = steadiedOnGlasses(glassesSettings)
            media.steadyOnPhone = { steady.on.value }
            media.keepOnGlasses = { keepOnGlasses.on.value }
            notifications = scope.launch {
                var shown: Shown? = null
                combine(connection.state, liveAiNow(), liveNow(), outside.glimpse, modeController.isMetaMode) { state, aiNow, now, glimpse, meta ->
                    val shows: Shown = if (meta) {
                        Status(
                            title = "Meta AI 모드",
                            glasses = glimpse.glasses,
                            charging = glimpse.charging,
                            case = glimpse.case,
                            text = "Visor 대기 중 · Hey Meta는 순정 앱",
                            metaMode = true,
                        )
                    } else {
                        aiNow ?: now ?: status(state, glimpse)
                    }
                    shows to (!meta && state.noGlasses)
                }.collect { (shows, shouldStop) ->
                    if (shows != shown) {
                        shown = shows
                        val n = when (shows) {
                            is Status -> notification(shows)
                            is LiveAiNow -> liveAiNotification(shows)
                            is LiveNow -> liveNotification(shows)
                        }
                        posted = n
                        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, n)
                    }
                    if (shouldStop) stopSelf()
                }
            }
        }
        when (intent?.action) {
            ACTION_MODE_META -> handleSwitchToMeta()
            ACTION_MODE_VISOR -> handleSwitchToVisor(targetFrom(intent))
            ACTION_RECONNECT -> if (!justStarted) retry()
            ACTION_RELOAD -> if (modeController.isMetaMode.value) {
                handleSwitchToVisor(targetFrom(intent))
            } else if (!justStarted) {
                reload(targetFrom(intent))
            }
            else -> if (!justStarted) targetFrom(intent)?.let(::switchTo)
        }
        return START_STICKY
    }

    /** Another pair asked for: the session with this one ends first, as the glasses hold one each. */
    private fun switchTo(target: GlassesTarget) {
        if (target.serial == connection.state.value.target?.serial) return
        if (live.usingWifi || media.importing.value) return
        // Asked twice in a row, the second finds this pair already chosen.
        scope.launch { connection.restart(scope, target) { it.target?.serial == target.serial } }
    }

    /** Restarts the session from the store after a backup restores or replaces keys. */
    private fun resolveTarget(target: GlassesTarget?): GlassesTarget? {
        val bt = target?.link as? GlassesLink.Bluetooth ?: return target
        val resolved = BondedAddressResolver.resolve(this, bt.address) { keeper.note(it) } ?: return target
        if (resolved.equals(bt.address, ignoreCase = true)) return target
        keeper.note("auto-healing target address ${bt.address} -> $resolved (${target.serial})")
        return GlassesTarget(GlassesLink.Bluetooth(resolved), target.serial)
    }

    private fun reload(target: GlassesTarget?) {
        if (live.usingWifi || media.importing.value) return
        scope.launch {
            val resolved = resolveTarget(target)
            (resolved?.link as? GlassesLink.Bluetooth)?.address?.let(keeper::hold)
            connection.restart(scope, resolved)
        }
    }

    /** [reconnect]: a waiting pair is tried now, unless a new session would end the Live's or an import's on Wi-Fi. */
    private fun handleSwitchToMeta() {
        modeSwitchJob?.cancel()
        modeSwitchJob = scope.launch {
            assistant.stopLiveAi("switched to Meta AI", returnToConversation = false)
            assistantConfig.update { it.copy(enabled = false) }
            modeController.markMetaMode()
            if (!live.usingWifi && !media.importing.value) {
                connection.pause("Switched to Meta AI")
                keeper.release()
            }
            delay(200L)
            modeController.finishEnterMetaMode(launchMetaApp = true)
        }
    }

    private fun handleSwitchToVisor(target: GlassesTarget?) {
        modeSwitchJob?.cancel()
        modeSwitchJob = scope.launch {
            modeController.enterVisorMode()
            delay(300L)
            val raw = target ?: connection.state.value.target?.takeIf { it.link is GlassesLink.Bluetooth }
            val btTarget = resolveTarget(raw)
            (btTarget?.link as? GlassesLink.Bluetooth)?.address?.let { addr ->
                keeper.release()
                keeper.hold(addr)
            }
            if (!linkStarted) {
                linkStarted = true
                connection.start(scope, btTarget)
            } else {
                connection.restart(scope, btTarget)
            }
        }
    }

    private fun retry() {
        if (modeController.isMetaMode.value) return
        val state = connection.state.value
        if (state.link != LinkState.DISCONNECTED && state.link != LinkState.LOST) return
        if (live.usingWifi || media.importing.value) return
        scope.launch {
            // Tried again on Bluetooth: a Wi-Fi link that dropped is not one to wait for.
            val btTarget = resolveTarget(state.target?.takeIf { it.link is GlassesLink.Bluetooth })
            (btTarget?.link as? GlassesLink.Bluetooth)?.address?.let(keeper::hold)
            connection.restart(scope, btTarget) {
                it.link != LinkState.DISCONNECTED && it.link != LinkState.LOST
            }
        }
    }

    override fun onDestroy() {
        running = false
        // Blocking: a new session must not open while the glasses still hold this one.
        runBlocking {
            // The collector stops first, so nothing is posted once the connection ends.
            notifications?.cancelAndJoin()
            connection.stop()
        }
        if (watchingBluetooth) runCatching { unregisterReceiver(bluetoothBack) }
        keeper.release()
        scope.cancel()
        super.onDestroy()
    }

    /** Moves an RFCOMM session onto LE once LE is up, as their sleep cuts RFCOMM; never mid-stream, at most once a minute. */
    private fun moveToLe() {
        scope.launch {
            var last = 0L
            combine(connection.state, kind.overLe, keeper.connected) { state, le, held ->
                // A session moved to Wi-Fi for a lease is not on LE either, and stays where it is.
                held && !le && state.link == LinkState.READY && state.device?.streamingActive != true && state.target?.link !is GlassesLink.Wifi
            }
                .distinctUntilChanged()
                .collect { move ->
                    val now = System.currentTimeMillis()
                    if (!move || now - last < MOVE_EVERY_MS) return@collect
                    last = now
                    connection.restart(scope, connection.state.value.target)
                }
        }
    }

    // Bluetooth turned off and on kills the GATT client the keeper holds, and hold() keeps a dead one (#114).
    private val bluetoothBack = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1) != BluetoothAdapter.STATE_ON) return
            if (modeController.isMetaMode.value) return
            val target = connection.state.value.target ?: return
            val address = (target.link as? GlassesLink.Bluetooth)?.address ?: return
            val resolved = BondedAddressResolver.resolve(this@GlassesService, address) { keeper.note(it) } ?: address
            keeper.note("Bluetooth is back on, holding $resolved")
            keeper.release()
            keeper.hold(resolved)
            if (!resolved.equals(address, ignoreCase = true)) {
                scope.launch { connection.restart(scope, GlassesTarget(GlassesLink.Bluetooth(resolved), target.serial)) }
            }
        }
    }
    private var watchingBluetooth = false

    /** Hold an LE link to the paired glasses for as long as the service runs, as the Meta app does. */
    private fun holdLe() {
        ContextCompat.registerReceiver(this, bluetoothBack, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        watchingBluetooth = true
        scope.launch {
            connection.state.map { (it.target?.link as? GlassesLink.Bluetooth)?.address }.distinctUntilChanged().collect { address ->
                if (address != null && !modeController.isMetaMode.value) {
                    val resolved = BondedAddressResolver.resolve(this@GlassesService, address) { keeper.note(it) }
                    if (resolved != null && !resolved.equals(address, ignoreCase = true)) {
                        val serial = connection.state.value.target?.serial ?: connection.pair.value
                        if (serial != null) {
                            keeper.note("auto-healing stale address $address -> $resolved for $serial")
                            keeper.hold(resolved)
                            connection.restart(scope, GlassesTarget(GlassesLink.Bluetooth(resolved), serial)) {
                                (it.target?.link as? GlassesLink.Bluetooth)?.address?.equals(resolved, ignoreCase = true) == true
                            }
                            return@collect
                        }
                    }
                    keeper.hold(resolved ?: address)
                }
            }
        }
        // Fast while they are open and talking, relaxed while folded.
        scope.launch {
            connection.state.map { it.link == LinkState.READY && it.device?.hinge == "OPEN" }.distinctUntilChanged().collect(keeper::fast)
        }
    }

    /** What the ongoing notification shows: the connection, or the Live while it runs. */
    private sealed interface Shown

    /** Headless Live AI / Vision session state for the shade quick controls. */
    private data class CamFlags(
        val active: Boolean,
        val starting: Boolean,
        val throttled: Boolean,
        val notice: String?,
    )

    private data class LiveAiNow(
        val cameraOn: Boolean,
        val cameraStarting: Boolean,
        val throttled: Boolean,
        val translate: Boolean,
        val starting: Boolean,
        val notice: String?,
    ) : Shown

    private fun liveAiNow() = combine(
        assistant.liveAiPhase,
        combine(
            assistant.liveCameraActive,
            assistant.liveCameraStarting,
            assistant.liveCameraThrottled,
            assistant.liveCameraNotice,
            ::CamFlags,
        ),
        assistant.translateMode,
    ) { phase, cam, tr ->
        if (phase.name in setOf("OFF", "IDLE")) {
            null
        } else {
            LiveAiNow(
                cameraOn = cam.active,
                cameraStarting = cam.starting,
                throttled = cam.throttled,
                translate = tr,
                starting = phase.name == "STARTING",
                notice = cam.notice,
            )
        }
    }.distinctUntilChanged()

    private fun liveAiNotification(now: LiveAiNow): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopAi = PendingIntent.getService(
            this,
            14,
            Intent(this, GlassesService::class.java).setAction(ACTION_STOP_LIVE_AI),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val toggleCam = PendingIntent.getService(
            this,
            15,
            Intent(this, GlassesService::class.java).setAction(ACTION_TOGGLE_LIVE_VISION),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val title = when {
            now.translate -> "실시간 통역 실행 중"
            now.cameraOn -> "Live AI · 시야 공유 중"
            now.cameraStarting -> "Live AI · 시야 연결 중"
            else -> "Live AI · 음성 대화 중"
        }
        val text = when {
            now.starting -> "연결 준비 중…"
            now.translate -> "안경 마이크로 실시간 통역 중"
            now.cameraOn && now.throttled -> "0.5fps 발열 감속 중 · 액션 버튼으로 토글"
            now.cameraOn -> "1fps 스마트 시야 공유 ON · 액션 버튼으로 토글"
            now.cameraStarting -> now.notice ?: "HFP 양보 후 Wi-Fi 스트림 여는 중…"
            !now.notice.isNullOrBlank() -> now.notice
            else -> "카메라 OFF · 필요할 때 시야 켜기"
        }
        val builder = Notification.Builder(this, LIVE_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat_visor)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_STATUS)
            .setContentIntent(open)
        if (!now.translate) {
            val camLabel = when {
                now.cameraOn -> "시야 끄기"
                now.cameraStarting -> "연결 취소"
                else -> "시야 켜기"
            }
            builder.addAction(Notification.Action.Builder(null, camLabel, toggleCam).build())
        }
        builder.addAction(Notification.Action.Builder(null, "라이브 종료", stopAi).build())
        return builder.build()
    }

    /** What the Live is doing, for the notification. */
    private data class LiveNow(@StringRes val label: Int, val since: Long, val badge: String) : Shown

    private fun liveNow() = combine(live.status, live.since, live.outputs.recording, live.outputs.broadcast.state) { status, since, recording, broadcast ->
        when {
            status.phase == LivePhase.IDLE || status.phase == LivePhase.FAILED -> null
            recording != null && status.phase == LivePhase.RUNNING -> LiveNow(R.string.live_notification_recording, recording.since, getString(R.string.live_rec))
            broadcast.phase == BroadcastPhase.LIVE -> LiveNow(R.string.live_notification_on_air, broadcast.since, getString(R.string.live_on_air))
            else -> LiveNow(R.string.live_notification_watching, since, getString(R.string.live_badge))
        }
    }.distinctUntilChanged()

    /** While the Live runs: what it is doing, how long for, a way back to it and one to stop it. On Android 16 a Live Update. */
    private fun liveNotification(now: LiveNow): Notification {
        val open = Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN, MainActivity.OPEN_LIVE)
        val stop = PendingIntent.getService(this, 1, Intent(this, GlassesService::class.java).setAction(ACTION_STOP_LIVE), PendingIntent.FLAG_IMMUTABLE)
        val builder = Notification.Builder(this, LIVE_CHANNEL_ID)
            .setContentTitle(getString(R.string.live_notification_title))
            .setContentText(getString(now.label))
            .setSmallIcon(R.drawable.ic_stat_visor)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_STATUS)
            .setContentIntent(PendingIntent.getActivity(this, 4, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .addAction(Notification.Action.Builder(null, getString(R.string.live_stop), stop).build())
        if (now.since > 0) builder.setWhen(now.since).setShowWhen(true).setUsesChronometer(true)
        if (Build.VERSION.SDK_INT >= 36) {
            builder.setShortCriticalText(now.badge)
            // setRequestPromotedOngoing exists from Android 16.1.
            if (Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1) builder.setRequestPromotedOngoing(true)
        }
        return builder.build()
    }

    /** The target from the intent, or null to let the store decide. */
    private fun targetFrom(intent: Intent?): GlassesTarget? {
        if (intent == null) return null
        val serial = intent.getStringExtra(EXTRA_SERIAL) ?: return null
        val address = intent.getStringExtra(EXTRA_ADDRESS) ?: return null
        return GlassesTarget(GlassesLink.Bluetooth(address), serial)
    }

    /** The connection notification: the home's word for the pair and the batteries, which [text] spells out for TalkBack. */
    private data class Status(val title: String, val glasses: Int?, val charging: Boolean, val case: Int?, val text: String?, val metaMode: Boolean = false) : Shown

    private fun status(state: GlassesState, glimpse: Glimpse): Status {
        val title = getString(if (state.diagnosis == Diagnosis.EVICTED) R.string.connection_key_refused else moodWords(glimpse.mood))
        val text = listOfNotNull(
            glimpse.glasses?.let { getString(if (glimpse.charging) R.string.notify_glasses_charging else R.string.notify_glasses, it) },
            glimpse.case?.let { getString(R.string.widget_case, it) },
        ).joinToString(" · ").ifEmpty { null }
        return Status(title, glimpse.glasses, glimpse.charging, glimpse.case, text)
    }

    private fun notification(status: Status): Notification {
        val switchAction = if (status.metaMode) ACTION_MODE_VISOR else ACTION_MODE_META
        val switchLabel = if (status.metaMode) "Visor 복귀" else "Meta 전환"
        val switchIntent = PendingIntent.getService(
            this,
            if (status.metaMode) 11 else 10,
            Intent(this, GlassesService::class.java).setAction(switchAction),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val settingsIntent = PendingIntent.getActivity(
            this,
            12,
            Intent(this, MetaSwitchActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(status.title)
            .setContentText(status.text)
            .setShowWhen(false)
            .setStyle(Notification.DecoratedCustomViewStyle())
            .setCustomContentView(statusViews(status))
            .setSmallIcon(R.drawable.ic_stat_visor)
            .setOngoing(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    0,
                    Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .apply {
                if (!status.metaMode) {
                    val startVision = PendingIntent.getService(
                        this@GlassesService,
                        15,
                        Intent(this@GlassesService, GlassesService::class.java).setAction(ACTION_TOGGLE_LIVE_VISION),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    )
                    addAction(Notification.Action.Builder(null, "시야 Live", startVision).build())
                }
            }
            .addAction(Notification.Action.Builder(null, switchLabel, switchIntent).build())
            .addAction(Notification.Action.Builder(null, "모드 설정", settingsIntent).build())
            .build()
    }

    /** The widget's look in the shade: icons and numbers, tinted with the shade's own text colour. */
    private fun statusViews(status: Status): RemoteViews {
        val v = RemoteViews(packageName, R.layout.notification_glasses)
        v.setTextViewText(R.id.title, status.title)
        val numbers = status.glasses != null || status.case != null
        v.setViewVisibility(R.id.readouts, if (numbers) View.VISIBLE else View.GONE)
        if (numbers) {
            v.setContentDescription(R.id.readouts, status.text)
            for (icon in listOf(R.id.glasses_icon, R.id.bolt, R.id.case_icon)) {
                v.setColorStateListAttr(icon, "setImageTintList", android.R.attr.textColorSecondary)
            }
            val glasses = if (status.glasses != null) View.VISIBLE else View.GONE
            v.setViewVisibility(R.id.glasses_icon, glasses)
            v.setViewVisibility(R.id.glasses, glasses)
            status.glasses?.let { v.setTextViewText(R.id.glasses, "$it%") }
            v.setViewVisibility(R.id.bolt, if (status.charging && status.glasses != null) View.VISIBLE else View.GONE)
            val case = if (status.case != null) View.VISIBLE else View.GONE
            v.setViewVisibility(R.id.case_icon, case)
            v.setViewVisibility(R.id.case_level, case)
            status.case?.let { v.setTextViewText(R.id.case_level, "$it%") }
        }
        return v
    }

    companion object {
        private const val MOVE_EVERY_MS = 60_000L
        const val CHANNEL_ID = "connection"
        const val LIVE_CHANNEL_ID = "live"
        const val NOTIFICATION_ID = 1
        const val ACTION_STOP_LIVE = "com.macedonga.visor.action.STOP_LIVE"
        const val ACTION_STOP_LIVE_AI = "com.macedonga.visor.action.STOP_LIVE_AI"
        const val ACTION_TOGGLE_LIVE_VISION = "com.macedonga.visor.action.TOGGLE_LIVE_VISION"
        const val ACTION_RECONNECT = "com.macedonga.visor.action.RECONNECT"
        const val ACTION_RELOAD = "com.macedonga.visor.action.RELOAD"
        /** Only takes the foreground service's microphone type, now that Visor is in front. */
        const val ACTION_HEAR = "com.macedonga.visor.action.HEAR"
        const val ACTION_MODE_META = "com.macedonga.visor.action.MODE_META"
        const val ACTION_MODE_VISOR = "com.macedonga.visor.action.MODE_VISOR"

        fun switchToMeta(context: Context) {
            context.startForegroundService(Intent(context, GlassesService::class.java).setAction(ACTION_MODE_META))
        }

        fun switchToVisor(context: Context) {
            context.startForegroundService(Intent(context, GlassesService::class.java).setAction(ACTION_MODE_VISOR))
        }

        @Volatile
        private var running = false

        /** With Visor in front: let the running service hear in the background too. */
        fun hearInBackground(context: Context) {
            if (!running || stoppedByUser || !bluetoothAllowed(context) || !context.allows(Manifest.permission.RECORD_AUDIO)) return
            runCatching { context.startForegroundService(Intent(context, GlassesService::class.java).setAction(ACTION_HEAR)) }
        }

        const val EXTRA_ADDRESS = "com.macedonga.visor.extra.ADDRESS"
        const val EXTRA_SERIAL = "com.macedonga.visor.extra.SERIAL"

        /** The silent connection and Live channels. */
        fun createNotificationChannel(context: Context) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.connection_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                setShowBadge(false)
                enableVibration(false)
                enableLights(false)
            }
            context.getSystemService(NotificationManager::class.java)
                .createNotificationChannel(channel)
            // A Live Update needs more than low importance; it stays silent all the same.
            val live = NotificationChannel(LIVE_CHANNEL_ID, context.getString(R.string.live_notification_title), NotificationManager.IMPORTANCE_DEFAULT).apply {
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
            }
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(live)
        }

        /** The person disconnected: Home does not start the service again until a start or reconnect. */
        @Volatile
        var stoppedByUser = false
            private set

        fun start(context: Context, target: GlassesTarget? = null) {
            stoppedByUser = false
            if (!bluetoothAllowed(context)) return
            val intent = Intent(context, GlassesService::class.java)
            if (target != null) (target.link as? GlassesLink.Bluetooth)?.let { intent.putExtra(EXTRA_SERIAL, target.serial).putExtra(EXTRA_ADDRESS, it.address) }
            context.startForegroundService(intent)
        }

        /** Start the service, or have the running one try the glasses again now. */
        fun reconnect(context: Context) {
            stoppedByUser = false
            if (!bluetoothAllowed(context)) return
            context.startForegroundService(Intent(context, GlassesService::class.java).setAction(ACTION_RECONNECT))
        }

        /** Start the service, or restart its session so newly restored keys take effect. */
        fun reload(context: Context, target: GlassesTarget? = null) {
            stoppedByUser = false
            if (!bluetoothAllowed(context)) return
            val intent = Intent(context, GlassesService::class.java).setAction(ACTION_RELOAD)
            if (target != null) (target.link as? GlassesLink.Bluetooth)?.let { intent.putExtra(EXTRA_SERIAL, target.serial).putExtra(EXTRA_ADDRESS, it.address) }
            context.startForegroundService(intent)
        }

        // Checked before a foreground start: a service that stops before startForeground crashes the app.
        private fun bluetoothAllowed(context: Context) = context.allows(Manifest.permission.BLUETOOTH_CONNECT)

        fun stop(context: Context) {
            context.stopService(Intent(context, GlassesService::class.java))
        }

        fun disconnect(context: Context) {
            stoppedByUser = true
            stop(context)
        }
    }
}
