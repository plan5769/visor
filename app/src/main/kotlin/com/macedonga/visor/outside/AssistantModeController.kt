package com.macedonga.visor.outside

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.IBinder
import android.provider.Settings
import com.macedonga.visor.BuildConfig
import com.macedonga.visor.core.assistant.AssistantConfigStore
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku

enum class AssistantMode { VISOR, META }

enum class ShizukuStatus { NOT_INSTALLED, NOT_RUNNING, PERMISSION_REQUIRED, READY, UNSUPPORTED }

data class AssistantModeState(
    val mode: AssistantMode = AssistantMode.VISOR,
    val strictDisable: Boolean = false,
    val shizuku: ShizukuStatus = ShizukuStatus.NOT_RUNNING,
    val busy: Boolean = false,
    val metaInstalled: Boolean = false,
    val lastMessage: String = "",
)

@Singleton
class AssistantModeController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val assistantConfig: AssistantConfigStore,
) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val initialMode = if (prefs.getString(KEY_MODE, "VISOR") == "META") AssistantMode.META else AssistantMode.VISOR
    private val initialStrict = false

    private val _state = MutableStateFlow(
        AssistantModeState(
            mode = initialMode,
            strictDisable = initialStrict,
            metaInstalled = isPackageInstalled(META_PACKAGE),
        ),
    )
    val state: StateFlow<AssistantModeState> = _state.asStateFlow()

    private val _isMetaMode = MutableStateFlow(initialMode == AssistantMode.META)
    val isMetaMode: StateFlow<Boolean> = _isMetaMode.asStateFlow()

    private val bindMutex = Mutex()
    @Volatile
    private var boundService: IMetaControlService? = null
    @Volatile
    private var pendingConn: ServiceConnection? = null

    private val binderReceived = Shizuku.OnBinderReceivedListener { refreshShizukuStatus() }
    private val binderDead = Shizuku.OnBinderDeadListener {
        boundService = null
        pendingConn = null
        refreshShizukuStatus()
    }
    private val permissionResult = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == SHIZUKU_REQ_CODE) {
            refreshShizukuStatus()
            val msg = if (grantResult == PackageManager.PERMISSION_GRANTED) {
                "Shizuku 권한 허용됨"
            } else {
                "Shizuku 권한이 거부됨"
            }
            updateMessage(msg)
        }
    }

    init {
        runCatching { Shizuku.addBinderReceivedListenerSticky(binderReceived) }
        runCatching { Shizuku.addBinderDeadListener(binderDead) }
        runCatching { Shizuku.addRequestPermissionResultListener(permissionResult) }
        refreshShizukuStatus()
    }

    fun refreshShizukuStatus(): ShizukuStatus {
        val status = runCatching {
            when {
                !isPackageInstalled(SHIZUKU_PACKAGE) && !Shizuku.pingBinder() -> ShizukuStatus.NOT_INSTALLED
                !Shizuku.pingBinder() -> ShizukuStatus.NOT_RUNNING
                Shizuku.isPreV11() -> ShizukuStatus.UNSUPPORTED
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED -> ShizukuStatus.READY
                else -> ShizukuStatus.PERMISSION_REQUIRED
            }
        }.getOrDefault(ShizukuStatus.NOT_RUNNING)
        val metaInstalled = isPackageInstalled(META_PACKAGE)
        _state.update { it.copy(shizuku = status, metaInstalled = metaInstalled) }
        return status
    }

    fun requestShizukuPermission() {
        val st = refreshShizukuStatus()
        if (st == ShizukuStatus.PERMISSION_REQUIRED) {
            runCatching { Shizuku.requestPermission(SHIZUKU_REQ_CODE) }
                .onFailure { updateMessage("Shizuku 권한 요청 실패: ${it.message}") }
        } else if (st == ShizukuStatus.NOT_RUNNING) {
            openShizukuApp()
        }
    }

    fun setStrictDisable(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_STRICT_DISABLE, false).apply()
        _state.update {
            it.copy(
                strictDisable = false,
                lastMessage = "잠김 방지를 위해 disable-user 비활성화됨 (force-stop만 사용)",
            )
        }
        AssistantModeTile.ask(context)
    }

    fun markMetaMode() {
        prefs.edit().putString(KEY_MODE, "META").apply()
        _isMetaMode.value = true
        _state.update { it.copy(mode = AssistantMode.META, busy = true, lastMessage = "Meta AI 모드로 전환 중...") }
        AssistantModeTile.ask(context)
    }

    suspend fun finishEnterMetaMode(launchMetaApp: Boolean) {
        val shizukuStatus = refreshShizukuStatus()
        var msg = "Meta AI 모드 (Visor 대기 중)"
        if (isPackageInstalled(META_PACKAGE)) {
            if (shizukuStatus == ShizukuStatus.READY) {
                val enableCode = runCatching {
                    withUserService { svc -> svc.setPackageEnabled(META_PACKAGE, true) }
                }.getOrNull()
                if (enableCode == 0) {
                    delay(400L)
                    msg = "Meta AI 모드 활성화 완료"
                } else {
                    msg = "Shizuku로 Meta AI 활성화 실패(${enableCode ?: "null"}) — 앱 설정에서 사용 설정 필요"
                }
            } else {
                msg = "Meta AI 모드 (Shizuku 미연결 — 비활성화 상태면 앱 설정에서 사용 설정)"
            }
            if (launchMetaApp) {
                val launched = openMetaApp() || run {
                    delay(300L)
                    openMetaApp()
                }
                if (!launched) {
                    msg = "Meta AI 실행 불가 — 설정에서 사용 설정 필요"
                    openMetaAppInfo()
                }
            }
        } else {
            msg = "Meta AI 앱이 설치되어 있지 않습니다 (Visor 대기 중)"
        }
        _state.update { it.copy(mode = AssistantMode.META, busy = false, lastMessage = msg) }
        AssistantModeTile.ask(context)
    }

    suspend fun enterVisorMode() {
        prefs.edit().putString(KEY_MODE, "VISOR").apply()
        _isMetaMode.value = false
        _state.update { it.copy(mode = AssistantMode.VISOR, busy = true, lastMessage = "Visor 모드로 전환 중...") }
        AssistantModeTile.ask(context)

        prefs.edit().putBoolean(KEY_STRICT_DISABLE, false).apply()
        val shizukuStatus = refreshShizukuStatus()
        val msg = when {
            !isPackageInstalled(META_PACKAGE) -> "Visor 모드 활성화 (Meta AI 미설치)"
            shizukuStatus == ShizukuStatus.READY -> suppressMetaWithShizuku(false)
            else -> "Visor 모드 활성화 (Shizuku 미연결 — 수동 강제중지 필요)"
        }
        assistantConfig.update { it.copy(enabled = true) }
        _state.update { it.copy(mode = AssistantMode.VISOR, busy = false, lastMessage = msg) }
        AssistantModeTile.ask(context)
    }

    suspend fun forceStopMetaNow(): String {
        val st = refreshShizukuStatus()
        if (st != ShizukuStatus.READY) {
            val m = "Shizuku 준비 안 됨 (${st.name})"
            updateMessage(m)
            return m
        }
        val m = suppressMetaWithShizuku(false)
        updateMessage(m)
        return m
    }

    private suspend fun suppressMetaWithShizuku(strictDisable: Boolean): String = withContext(Dispatchers.IO) {
        val res = withUserService { svc ->
            val stopCode = svc.forceStopPackage(META_PACKAGE)
            val disCode = 0
            stopCode to disCode
        } ?: return@withContext "Shizuku UserService 연결 시간 초과"
        val (stopCode, disCode) = res
        when {
            stopCode == 0 && strictDisable && disCode == 0 -> "Shizuku: Meta AI 강제 중지 + 완전 차단 완료"
            stopCode == 0 && strictDisable -> "Shizuku: 강제 중지 완료 / 완전 차단 실패($disCode)"
            stopCode == 0 -> "Shizuku: Meta AI 강제 중지 완료"
            else -> "Shizuku: 강제 중지 실패($stopCode)"
        }
    }

    private fun userServiceArgs(): Shizuku.UserServiceArgs =
        Shizuku.UserServiceArgs(ComponentName(context.packageName, MetaControlUserService::class.java.name))
            .daemon(false)
            .processNameSuffix("meta_ctl")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)

    private suspend fun <T> withUserService(block: (IMetaControlService) -> T): T? {
        val svc = ensureUserService() ?: return null
        return runCatching { block(svc) }.getOrElse {
            boundService = null
            val retrySvc = ensureUserService() ?: return null
            runCatching { block(retrySvc) }.getOrNull()
        }
    }

    private suspend fun ensureUserService(): IMetaControlService? = bindMutex.withLock {
        val existing = boundService
        if (existing != null && runCatching { existing.asBinder().isBinderAlive }.getOrDefault(false)) {
            return existing
        }
        if (refreshShizukuStatus() != ShizukuStatus.READY) return null

        val deferred = CompletableDeferred<IMetaControlService?>()
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val iface = service?.let { IMetaControlService.Stub.asInterface(it) }
                boundService = iface
                if (!deferred.isCompleted) deferred.complete(iface)
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                boundService = null
                if (!deferred.isCompleted) deferred.complete(null)
            }
        }
        pendingConn = conn
        val started = runCatching {
            Shizuku.bindUserService(userServiceArgs(), conn)
        }.isSuccess
        if (!started) return null
        return withTimeoutOrNull(5_000L) { deferred.await() }
    }

    fun openMetaApp(): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(META_PACKAGE) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    fun openMetaAppInfo() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", META_PACKAGE, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }

    fun openShizukuApp() {
        val intent = context.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE) ?: return
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    private fun updateMessage(msg: String) {
        _state.update { it.copy(lastMessage = msg) }
    }

    private fun isPackageInstalled(pkg: String): Boolean = runCatching {
        context.packageManager.getPackageInfo(pkg, 0)
        true
    }.getOrDefault(false)

    companion object {
        const val META_PACKAGE = "com.facebook.stella"
        const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        private const val PREFS_NAME = "assistant_mode"
        private const val KEY_MODE = "mode"
        private const val KEY_STRICT_DISABLE = "strict_disable"
        private const val SHIZUKU_REQ_CODE = 5769
    }
}
