package com.macedonga.visor.settings

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.macedonga.visor.core.assistant.AssistantConfig
import com.macedonga.visor.core.assistant.KOREAN_PREVIEW_SAMPLE
import com.macedonga.visor.core.assistant.LocalTtsArch
import com.macedonga.visor.core.assistant.LocalTtsCatalog
import com.macedonga.visor.core.assistant.LocalTtsManager
import com.macedonga.visor.core.assistant.LocalTtsPack
import com.macedonga.visor.core.assistant.LocalTtsPackState
import com.macedonga.visor.core.assistant.formatLocalBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LocalTtsModelsSheet(
    context: Context,
    selectedModelId: String,
    onSelectModel: (String) -> Unit,
    onDeletedActive: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val states by LocalTtsManager.states.collectAsStateWithLifecycle()
    LaunchedEffect(context) { LocalTtsManager.refresh(context) }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("오프라인 TTS 모델 관리", style = MaterialTheme.typography.titleLarge)
            Text(
                "Google TTS와 외부 서버 없이 기기 안에서 직접 한국어 음성을 합성합니다. 모델은 앱 내부 저장소에 설치되며 언제든 삭제할 수 있습니다.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            HorizontalDivider()
            LocalTtsCatalog.packs.forEachIndexed { idx, pack ->
                val state = states[pack.id] ?: LocalTtsPackState.NotInstalled
                val isActive = selectedModelId == pack.id && state is LocalTtsPackState.Installed
                LocalTtsPackCard(
                    pack = pack,
                    state = state,
                    isActive = isActive,
                    onDownload = { LocalTtsManager.download(context, pack) },
                    onCancel = { LocalTtsManager.cancelDownload(pack.id) },
                    onSelect = { onSelectModel(pack.id) },
                    onDelete = {
                        LocalTtsManager.deletePack(context, pack.id) { fallbackId ->
                            if (selectedModelId == pack.id) onDeletedActive(fallbackId)
                        }
                    },
                )
                if (idx < LocalTtsCatalog.packs.lastIndex) HorizontalDivider()
            }
        }
    }
}

@Composable
private fun LocalTtsPackCard(
    pack: LocalTtsPack,
    state: LocalTtsPackState,
    isActive: Boolean,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onSelect: () -> Unit,
    onDelete: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(pack.name, style = MaterialTheme.typography.titleMedium)
            val badge = when {
                isActive -> "사용 중"
                state is LocalTtsPackState.Installed -> "설치됨 · ${formatLocalBytes(state.sizeBytes)}"
                state is LocalTtsPackState.Downloading -> if (state.extracting) "설치 중" else "다운로드 중"
                state is LocalTtsPackState.Failed -> "실패"
                else -> "약 ${pack.approxSizeLabel}"
            }
            Text(
                badge,
                style = MaterialTheme.typography.labelMedium,
                color = when {
                    isActive -> MaterialTheme.colorScheme.primary
                    state is LocalTtsPackState.Failed -> MaterialTheme.colorScheme.error
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
        Text(
            pack.description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            pack.licenseNote,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        when (state) {
            LocalTtsPackState.NotInstalled -> {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onDownload) { Text("다운로드 (${pack.approxSizeLabel})") }
                }
            }
            is LocalTtsPackState.Downloading -> {
                if (state.extracting || state.totalBytes <= 0L) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text(
                        if (state.extracting) "압축 해제 및 파일 검증 중…" else "다운로드 중 (${formatLocalBytes(state.downloadedBytes)})",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    val progress = (state.downloadedBytes.toFloat() / state.totalBytes.toFloat()).coerceIn(0f, 1f)
                    LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                    Text(
                        "다운로드 중 ${(progress * 100).toInt()}% (${formatLocalBytes(state.downloadedBytes)} / ${formatLocalBytes(state.totalBytes)})",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedButton(onClick = onCancel) { Text("취소") }
            }
            is LocalTtsPackState.Installed -> {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (isActive) {
                        OutlinedButton(onClick = {}, enabled = false) { Text("선택됨") }
                    } else {
                        Button(onClick = onSelect) { Text("이 모델 사용") }
                    }
                    TextButton(onClick = onDelete) { Text("삭제") }
                }
            }
            is LocalTtsPackState.Failed -> {
                Text(
                    state.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                Button(onClick = onDownload) { Text("다시 다운로드") }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LocalTtsVoiceSheet(
    context: Context,
    config: AssistantConfig,
    onPick: (packId: String, voiceId: String) -> Unit,
    onOpenModels: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val states by LocalTtsManager.states.collectAsStateWithLifecycle()
    LaunchedEffect(context) { LocalTtsManager.refresh(context) }

    val installedPacks = LocalTtsCatalog.packs.filter { states[it.id] is LocalTtsPackState.Installed }
    var activePackId by remember(config.localTtsModel, installedPacks.map { it.id }) {
        mutableStateOf(
            installedPacks.firstOrNull { it.id == config.localTtsModel }?.id
                ?: installedPacks.firstOrNull()?.id.orEmpty(),
        )
    }
    var previewJob by remember { mutableStateOf<Job?>(null) }
    var previewingKey by remember { mutableStateOf<String?>(null) }
    var previewError by remember { mutableStateOf<String?>(null) }

    DisposableEffect(Unit) {
        onDispose { previewJob?.cancel() }
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("오프라인 보이스 선택", style = MaterialTheme.typography.titleLarge)
                TextButton(onClick = onOpenModels) { Text("모델 관리") }
            }

            if (installedPacks.isEmpty()) {
                Text(
                    "설치된 오프라인 TTS 모델이 없습니다. 먼저 모델 관리 화면에서 한국어 모델을 다운로드하세요.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
                Button(onClick = onOpenModels) { Text("모델 다운로드 관리 열기") }
                return@Column
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                installedPacks.forEach { pack ->
                    FilterChip(
                        selected = activePackId == pack.id,
                        onClick = { activePackId = pack.id },
                        label = { Text(pack.name) },
                    )
                }
            }

            val pack = installedPacks.firstOrNull { it.id == activePackId } ?: installedPacks.first()
            if (pack.arch == LocalTtsArch.SUPERTONIC) {
                Text(
                    "Supertonic 보이스(SID)는 미리듣기로 음색을 직접 확인한 뒤 선택하세요.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            previewError?.let { msg ->
                Text(msg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            HorizontalDivider()

            val count = LocalTtsManager.speakerCount(context, pack)
            for (sid in 0 until count) {
                val voiceId = sid.toString()
                val key = "${pack.id}:$voiceId"
                val selected = config.localTtsModel == pack.id && config.localTtsVoice.ifBlank { "0" } == voiceId
                val busy = previewingKey == key
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onPick(pack.id, voiceId) }
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = selected, onClick = { onPick(pack.id, voiceId) })
                    Spacer(Modifier.width(4.dp))
                    Text(
                        LocalTtsCatalog.voiceLabel(pack, voiceId),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    TextButton(
                        onClick = {
                            previewError = null
                            previewJob?.cancel()
                            previewingKey = key
                            previewJob = scope.launch {
                                try {
                                    LocalTtsManager.preview(context, pack.id, voiceId, KOREAN_PREVIEW_SAMPLE)
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (e: Exception) {
                                    previewError = e.message ?: e.javaClass.simpleName
                                } finally {
                                    if (previewingKey == key) previewingKey = null
                                }
                            }
                        },
                    ) {
                        if (busy) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(6.dp))
                            Text("재생 중")
                        } else {
                            Text("미리듣기")
                        }
                    }
                }
            }
        }
    }
}
