package com.macedonga.visor.outside

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.macedonga.visor.connection.GlassesService
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.launch

@AndroidEntryPoint
class MetaSwitchActivity : ComponentActivity() {

    @Inject
    lateinit var modeController: AssistantModeController

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val colors = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
            val state by modeController.state.collectAsStateWithLifecycle()
            val uiScope = rememberCoroutineScope()

            MaterialTheme(colorScheme = colors) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    MetaSwitchScreen(
                        state = state,
                        onToggleMode = {
                            if (state.mode == AssistantMode.VISOR) {
                                GlassesService.switchToMeta(this)
                            } else {
                                GlassesService.switchToVisor(this)
                                if (state.shizuku != ShizukuStatus.READY && state.metaInstalled) {
                                    modeController.openMetaAppInfo()
                                }
                            }
                        },
                        onToggleStrict = { modeController.setStrictDisable(it) },
                        onRequestShizuku = { modeController.requestShizukuPermission() },
                        onOpenShizuku = { modeController.openShizukuApp() },
                        onForceStopNow = { uiScope.launch { modeController.forceStopMetaNow() } },
                        onOpenMetaApp = { modeController.openMetaApp() },
                        onOpenMetaInfo = { modeController.openMetaAppInfo() },
                        onClose = { finish() },
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        modeController.refreshShizukuStatus()
    }
}

@Composable
private fun MetaSwitchScreen(
    state: AssistantModeState,
    onToggleMode: () -> Unit,
    onToggleStrict: (Boolean) -> Unit,
    onRequestShizuku: () -> Unit,
    onOpenShizuku: () -> Unit,
    onForceStopNow: () -> Unit,
    onOpenMetaApp: () -> Unit,
    onOpenMetaInfo: () -> Unit,
    onClose: () -> Unit,
) {
    val isVisor = state.mode == AssistantMode.VISOR
    val shizukuText = when (state.shizuku) {
        ShizukuStatus.READY -> "연결됨 (자동 제어 가능)"
        ShizukuStatus.PERMISSION_REQUIRED -> "실행 중 · 권한 허용 필요"
        ShizukuStatus.NOT_RUNNING -> "설치됨 · Shizuku 실행 필요"
        ShizukuStatus.NOT_INSTALLED -> "Shizuku 미설치 (수동 폴백)"
        ShizukuStatus.UNSUPPORTED -> "Shizuku 구버전 (미지원)"
    }
    val shizukuColor = when (state.shizuku) {
        ShizukuStatus.READY -> Color(0xFF2E7D32)
        ShizukuStatus.PERMISSION_REQUIRED, ShizukuStatus.NOT_RUNNING -> Color(0xFFEF6C00)
        else -> MaterialTheme.colorScheme.error
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .systemBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(
            text = "Visor ↔ Meta AI 스위칭",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
        )

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = if (isVisor) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
            ),
        ) {
            Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = if (isVisor) "현재: VISOR 모드" else "현재: META AI 모드",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = if (isVisor) {
                        "안경 Hey Meta 신호를 Visor가 처리합니다. Meta 전환 시 Live AI 종료 및 안경 연결을 양보합니다."
                    } else {
                        "Visor는 대기 상태(토큰 소모 0)이며, 안경 연결과 Hey Meta를 순정 Meta AI 앱에 양보했습니다."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
                Button(
                    onClick = onToggleMode,
                    enabled = !state.busy,
                    modifier = Modifier.fillMaxWidth(),
                    colors = if (isVisor) ButtonDefaults.buttonColors() else ButtonDefaults.buttonColors(containerColor = Color(0xFF1565C0)),
                ) {
                    Text(
                        when {
                            state.busy -> "전환 중..."
                            isVisor -> "Meta AI 모드로 전환"
                            else -> "Visor 모드로 복귀"
                        },
                    )
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Shizuku 자동 제어", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text("상태: $shizukuText", color = shizukuColor, style = MaterialTheme.typography.bodyMedium)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    when (state.shizuku) {
                        ShizukuStatus.READY -> {
                            Button(onClick = onForceStopNow, modifier = Modifier.weight(1f)) {
                                Text("지금 Meta 강제중지")
                            }
                        }
                        ShizukuStatus.PERMISSION_REQUIRED -> {
                            Button(onClick = onRequestShizuku, modifier = Modifier.weight(1f)) {
                                Text("Shizuku 권한 허용")
                            }
                        }
                        ShizukuStatus.NOT_RUNNING -> {
                            Button(onClick = onOpenShizuku, modifier = Modifier.weight(1f)) {
                                Text("Shizuku 실행")
                            }
                        }
                        else -> Unit
                    }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("완전 차단 (disable-user)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "켜면 Visor 모드 동안 Meta AI 앱을 비활성화해 블루투스 자동 재실행을 막습니다. Meta 모드 전환 시 자동으로 다시 활성화됩니다.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Switch(checked = state.strictDisable, onCheckedChange = onToggleStrict)
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("수동 제어", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onOpenMetaApp, modifier = Modifier.weight(1f)) {
                        Text("Meta AI 열기")
                    }
                    OutlinedButton(onClick = onOpenMetaInfo, modifier = Modifier.weight(1f)) {
                        Text("Meta 앱 정보")
                    }
                }
            }
        }

        if (state.lastMessage.isNotBlank()) {
            Text(
                text = "최근 상태: ${state.lastMessage}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Spacer(Modifier.height(4.dp))
        OutlinedButton(onClick = onClose, modifier = Modifier.fillMaxWidth()) {
            Text("닫기")
        }
    }
}
