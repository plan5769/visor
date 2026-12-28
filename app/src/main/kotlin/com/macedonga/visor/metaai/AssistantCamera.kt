package com.macedonga.visor.metaai

import com.macedonga.visor.core.assistant.AssistantConfigStore
import com.macedonga.visor.core.assistant.CameraAction
import com.macedonga.visor.core.assistant.LiveAiCamera
import com.macedonga.visor.core.assistant.VOICE_PHOTOS_OFF
import com.macedonga.visor.core.connection.GlassesConnection
import com.macedonga.visor.core.connection.Shutter
import com.macedonga.visor.core.connection.VideoKind
import com.macedonga.visor.core.media.GlassesConfig
import com.macedonga.visor.core.media.LivePhase
import com.macedonga.visor.core.media.LiveStream
import com.macedonga.visor.core.session.LinkState
import com.macedonga.visor.outside.ROBUSTA
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/** The glasses' camera for the assistant: the Live AI stream, and the photos and videos asked by voice. */
@Singleton
class AssistantCamera @Inject constructor(
    private val live: LiveStream,
    private val shutter: Shutter,
    private val config: AssistantConfigStore,
    private val glassesConfig: GlassesConfig,
    private val connection: GlassesConnection,
) : LiveAiCamera {

    // A Live view already running is the camera; only a stream Live AI opened is Live AI's to close.
    override fun on() = live.startLiveAi()
    override fun setLowLightBoost(enabled: Boolean) = live.setLiveAiLowLight(enabled)
    override suspend fun setHighResBoost(enabled: Boolean, allowRetryHigh: Boolean): String =
        live.setLiveAiHighRes(enabled, allowRetryHigh).name
    override fun resetQualityBoost() = live.resetLiveAiQualityState()

    override fun off() {
        if (live.forLiveAi) live.stop() else if (live.hasWarmWifi) live.releaseWarmWifi()
    }

    override fun off(keepWarm: Boolean) {
        if (!keepWarm) {
            off()
        } else if (live.forLiveAi) {
            live.stopKeepingWifiWarm()
        }
    }

    override val frames: Flow<Boolean> = live.status.map { it.phase == LivePhase.RUNNING }.distinctUntilChanged()

    override val failure: Flow<String?> = live.status
        .map { if (it.phase == LivePhase.FAILED) it.problem?.name ?: "FAILED" else null }
        .distinctUntilChanged()

    override val thermal: Flow<String?> = kotlinx.coroutines.flow.combine(live.device, live.health) { d, h ->
        d?.thermal?.health ?: h.thermal
    }.distinctUntilChanged()

    override val isBusy: Boolean get() = live.isBusy

    override val stopped: Flow<Long> = live.stopped

    suspend fun act(action: CameraAction): Boolean = when (action) {
        CameraAction.TAKE_PHOTO -> {
            check(config.config.value.voicePhotos) { VOICE_PHOTOS_OFF }
            val s0 = glassesConfig.state.value
            if (ROBUSTA in s0.params && s0.values[ROBUSTA] != true && s0.busy == null) {
                val preWhy = glassesConfig.send(mapOf(ROBUSTA to true))
                shutter.note("photo: pre-sent ROBUSTA=true (${preWhy ?: "ok"})")
                kotlinx.coroutines.delay(250)
            }
            var ok = shutter.photo(3_500L)
            if (!ok && connection.state.value.link == LinkState.READY) {
                val s1 = glassesConfig.state.value
                shutter.note(
                    "photo: retry diag params=${s1.params.size} hasRobusta=${ROBUSTA in s1.params} " +
                        "val=${s1.values[ROBUSTA]} rep=${s1.reported[ROBUSTA]} busy=${s1.busy} unserved=${s1.unserved}"
                )
                if (ROBUSTA in s1.params) {
                    val sendWhy = glassesConfig.send(mapOf(ROBUSTA to true))
                    shutter.note("photo: re-sent ROBUSTA=true (${sendWhy ?: "ok"})")
                    if (sendWhy == null) {
                        kotlinx.coroutines.delay(350)
                        ok = shutter.photo(3_500L)
                    }
                }
                if (!ok && s1.busy == null && !s1.unserved) {
                    shutter.note("photo: requesting fresh glasses config report")
                    glassesConfig.read()
                }
            }
            if (!ok && glassesConfig.state.value.values[ROBUSTA] != true) {
                error("the glasses are not set up for voice photos yet; try again in a minute")
            }
            ok
        }
        CameraAction.RECORD_VIDEO, CameraAction.RECORD_HYPERLAPSE -> {
            check(!shutter.recording.first()) { "a video is already recording; stop it before starting another" }
            shutter.video(if (action == CameraAction.RECORD_HYPERLAPSE) VideoKind.HYPERLAPSE else VideoKind.VIDEO)
        }
        CameraAction.STOP_RECORDING -> {
            // Away, or before the glasses said what the camera does, stop() would answer "stopped" unasked.
            val state = connection.state.value
            check(state.link == LinkState.READY) { "the glasses are not connected" }
            check(state.device?.camera != null) { "the glasses have not said whether they are recording" }
            shutter.stop()
        }
    }
}
