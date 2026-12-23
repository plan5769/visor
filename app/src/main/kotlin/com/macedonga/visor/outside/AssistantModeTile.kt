package com.macedonga.visor.outside

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.macedonga.visor.R
import com.macedonga.visor.connection.GlassesService
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

@AndroidEntryPoint
class AssistantModeTile : TileService() {

    @Inject
    lateinit var modeController: AssistantModeController

    private val tileScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watching: Job? = null

    override fun onStartListening() {
        watching?.cancel()
        watching = tileScope.launch {
            modeController.state.collect(::show)
        }
    }

    override fun onStopListening() {
        watching?.cancel()
        watching = null
    }

    override fun onDestroy() {
        tileScope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        val nextMeta = !modeController.isMetaMode.value
        runCatching {
            if (nextMeta) GlassesService.switchToMeta(this) else GlassesService.switchToVisor(this)
        }.onFailure {
            val intent = Intent(this, MetaSwitchActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            runCatching { startActivity(intent) }
        }
    }

    private fun show(state: AssistantModeState) {
        val tile = qsTile ?: return
        tile.icon = Icon.createWithResource(this, R.drawable.ic_stat_visor)
        if (state.mode == AssistantMode.VISOR) {
            tile.state = Tile.STATE_ACTIVE
            tile.label = "Visor 모드"
            tile.subtitle = when {
                state.busy -> "전환 중..."
                state.shizuku == ShizukuStatus.READY && state.strictDisable -> "Meta 차단됨"
                state.shizuku == ShizukuStatus.READY -> "Meta 자동중지"
                else -> "탭: Meta 전환"
            }
        } else {
            tile.state = Tile.STATE_INACTIVE
            tile.label = "Meta AI 모드"
            tile.subtitle = if (state.busy) "전환 중..." else "Visor 대기 중"
        }
        tile.updateTile()
    }

    companion object {
        fun ask(context: Context) {
            runCatching {
                requestListeningState(context, ComponentName(context, AssistantModeTile::class.java))
            }
        }
    }
}
