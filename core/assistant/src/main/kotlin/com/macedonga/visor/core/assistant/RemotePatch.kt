package com.macedonga.visor.core.assistant

import android.content.Context
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class RemoteFlags(
    val stopEarsOnLocalStop: Boolean = true,
    val protect3pDuringPlayback: Boolean = true,
    val debounceSettingsAck: Boolean = true,
    val resetExpiredLiveHandle: Boolean = true,
)

data class RemoteTiming(
    val settingsAckDebounceMs: Long = 1_200L,
    val liveAiSwitchDelayMs: Long = 150L,
    val followUpStopWindowMs: Long = 25_000L,
    val cloudSpeechWaitMs: Long = 35_000L,
    val maxNoMatchRestarts: Int = 2,
)

data class RemoteApkInfo(
    val latestVersionCode: Int = 0,
    val latestVersionName: String = "",
    val downloadUrl: String = "",
)

data class RemotePatch(
    val version: Int = 0,
    val updatedAt: String = "",
    val flags: RemoteFlags = RemoteFlags(),
    val timing: RemoteTiming = RemoteTiming(),
    val apk: RemoteApkInfo = RemoteApkInfo(),
)

class RemotePatchStore(context: Context) {
    private val prefs = context.getSharedPreferences("remote_patch", Context.MODE_PRIVATE)
    private val appVersion: String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
    }.getOrDefault("")
    private val _patch = MutableStateFlow(loadCached())
    val patch: StateFlow<RemotePatch> = _patch.asStateFlow()

    private fun loadCached(): RemotePatch = parse(prefs.getString("json", null).orEmpty())

    suspend fun sync(endpointUrl: String, bearerToken: String = ""): RemotePatch = withContext(Dispatchers.IO) {
        if (endpointUrl.isBlank()) return@withContext _patch.value
        val conn = (URL(endpointUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5_000
            readTimeout = 8_000
            requestMethod = "GET"
            if (bearerToken.isNotBlank()) setRequestProperty("Authorization", "Bearer $bearerToken")
            if (appVersion.isNotBlank()) setRequestProperty("X-Visor-App-Version", appVersion)
            setRequestProperty("X-Visor-Patch-Version", "v${_patch.value.version}")
        }
        try {
            if (conn.responseCode !in 200..299) return@withContext _patch.value
            val raw = conn.inputStream.use { it.readBytes().decodeToString() }
            val parsed = parse(raw)
            prefs.edit().putString("json", raw).putLong("synced_at", System.currentTimeMillis()).apply()
            _patch.value = parsed
            parsed
        } catch (_: Throwable) {
            _patch.value
        } finally {
            conn.disconnect()
        }
    }

    private fun parse(raw: String): RemotePatch {
        if (raw.isBlank()) return RemotePatch()
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return RemotePatch()
        val f = root.optJSONObject("flags") ?: JSONObject()
        val t = root.optJSONObject("timing") ?: JSONObject()
        val a = root.optJSONObject("apk") ?: JSONObject()
        return RemotePatch(
            version = root.optInt("version", 0).coerceAtLeast(0),
            updatedAt = root.optString("updated_at", ""),
            flags = RemoteFlags(
                stopEarsOnLocalStop = f.optBoolean("stop_ears_on_local_stop", true),
                protect3pDuringPlayback = f.optBoolean("protect_3p_during_playback", true),
                debounceSettingsAck = f.optBoolean("debounce_settings_ack", true),
                resetExpiredLiveHandle = f.optBoolean("reset_expired_live_handle", true),
            ),
            timing = RemoteTiming(
                settingsAckDebounceMs = t.optLong("settings_ack_debounce_ms", 1_200L).coerceIn(250L, 10_000L),
                liveAiSwitchDelayMs = t.optLong("live_ai_switch_delay_ms", 150L).coerceIn(0L, 2_000L),
                followUpStopWindowMs = t.optLong("follow_up_stop_window_ms", 25_000L).coerceIn(5_000L, 120_000L),
                cloudSpeechWaitMs = t.optLong("cloud_speech_wait_ms", 35_000L).coerceIn(10_000L, 90_000L),
                maxNoMatchRestarts = t.optInt("max_no_match_restarts", 2).coerceIn(0, 10),
            ),
            apk = RemoteApkInfo(
                latestVersionCode = a.optInt("latest_version_code", 0).coerceAtLeast(0),
                latestVersionName = a.optString("latest_version_name", ""),
                downloadUrl = a.optString("download_url", ""),
            ),
        )
    }
}
