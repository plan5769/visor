package com.macedonga.visor.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.macedonga.visor.core.assistant.AssistantConfig
import com.macedonga.visor.core.assistant.DEFAULT_EDGE_KOREAN_VOICE
import com.macedonga.visor.core.assistant.EDGE_KOREAN_VOICES
import com.macedonga.visor.core.assistant.EdgeTtsClient
import com.macedonga.visor.core.assistant.KOREAN_PREVIEW_SAMPLE
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EdgeTtsVoiceSheet(
    config: AssistantConfig,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val currentVoice = config.edgeTtsVoice.ifBlank { DEFAULT_EDGE_KOREAN_VOICE }
    var previewingId by remember { mutableStateOf<String?>(null) }
    var previewError by remember { mutableStateOf<String?>(null) }
    var previewJob by remember { mutableStateOf<Job?>(null) }

    DisposableEffect(Unit) {
        onDispose { previewJob?.cancel() }
    }

    fun togglePreview(voiceId: String) {
        if (previewingId == voiceId) {
            previewJob?.cancel()
            previewJob = null
            previewingId = null
            return
        }
        previewJob?.cancel()
        previewError = null
        previewingId = voiceId
        previewJob = scope.launch {
            try {
                EdgeTtsClient.preview(
                    voice = voiceId,
                    text = KOREAN_PREVIEW_SAMPLE,
                    speed = config.edgeTtsSpeed,
                    pitch = config.edgeTtsPitch,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                previewError = e.message ?: e.javaClass.simpleName
            } finally {
                if (previewingId == voiceId) previewingId = null
            }
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Edge 무료 신경망 보이스 (9종)", style = MaterialTheme.typography.titleLarge)
            Text(
                "API 키나 별도 서버 없이 앱에서 직접 Microsoft Edge 한국어 신경망 음성을 합성합니다. 오프라인일 때는 내장 Supertonic으로 자동 전환됩니다.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            previewError?.let { err ->
                Text(
                    "미리듣기 오류: $err",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            HorizontalDivider()

            EDGE_KOREAN_VOICES.forEachIndexed { idx, preset ->
                val selected = currentVoice.equals(preset.id, ignoreCase = true)
                val previewing = previewingId == preset.id
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onPick(preset.id) }
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = selected, onClick = { onPick(preset.id) })
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 6.dp),
                    ) {
                        Text(preset.label, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            preset.tone,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    OutlinedButton(onClick = { togglePreview(preset.id) }) {
                        if (previewing) {
                            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(6.dp))
                            Text("중지")
                        } else {
                            Text("미리듣기")
                        }
                    }
                }
                if (idx < EDGE_KOREAN_VOICES.lastIndex) HorizontalDivider()
            }
            Spacer(Modifier.height(4.dp))
        }
    }
}
