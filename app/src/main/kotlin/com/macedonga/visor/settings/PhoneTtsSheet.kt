package com.macedonga.visor.settings

import android.content.Context
import android.content.Intent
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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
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
import com.macedonga.visor.core.assistant.AssistantConfig
import com.macedonga.visor.core.assistant.KOREAN_PREVIEW_SAMPLE
import com.macedonga.visor.core.assistant.PhoneTtsEngineInfo
import com.macedonga.visor.core.assistant.PhoneTtsVoiceInfo
import com.macedonga.visor.core.assistant.listPhoneTtsEngines
import com.macedonga.visor.core.assistant.listPhoneTtsVoices
import com.macedonga.visor.core.assistant.previewPhoneVoice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PhoneTtsVoiceSheet(
    context: Context,
    config: AssistantConfig,
    onPick: (enginePkg: String, voiceName: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    var engines by remember { mutableStateOf<List<PhoneTtsEngineInfo>>(emptyList()) }
    var selectedEngine by remember(config.phoneTtsEngine) { mutableStateOf(config.phoneTtsEngine) }
    var koreanOnly by remember { mutableStateOf(true) }
    var voices by remember { mutableStateOf<List<PhoneTtsVoiceInfo>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var previewingId by remember { mutableStateOf<String?>(null) }
    var previewError by remember { mutableStateOf<String?>(null) }
    var previewJob by remember { mutableStateOf<Job?>(null) }

    DisposableEffect(Unit) {
        onDispose { previewJob?.cancel() }
    }

    LaunchedEffect(context) {
        engines = listPhoneTtsEngines(context)
    }

    LaunchedEffect(context, selectedEngine, koreanOnly) {
        loading = true
        previewError = null
        voices = listPhoneTtsVoices(context, selectedEngine.ifBlank { null }, koreanOnly)
        loading = false
    }

    fun startPreview(voiceName: String) {
        val key = voiceName.ifBlank { "__default__" }
        if (previewingId == key) {
            previewJob?.cancel()
            previewJob = null
            previewingId = null
            return
        }
        previewJob?.cancel()
        previewError = null
        previewingId = key
        previewJob = scope.launch {
            try {
                previewPhoneVoice(
                    context = context,
                    enginePackage = selectedEngine,
                    voiceName = voiceName,
                    text = KOREAN_PREVIEW_SAMPLE,
                    speed = config.phoneTtsSpeed,
                    pitch = config.phoneTtsPitch,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                previewError = e.message ?: e.javaClass.simpleName
            } finally {
                if (previewingId == key) previewingId = null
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
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("휴대폰 무료 보이스 선택", style = MaterialTheme.typography.titleLarge)
            Text(
                "기기에 설치된 삼성 TTS · Google 음성 서비스 등 모든 무료 보이스를 선택하고 미리들을 수 있습니다.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    selected = selectedEngine.isBlank(),
                    onClick = {
                        selectedEngine = ""
                        onPick("", "")
                    },
                    label = { Text("시스템 기본") },
                )
                engines.forEach { eng ->
                    FilterChip(
                        selected = selectedEngine == eng.packageName,
                        onClick = {
                            selectedEngine = eng.packageName
                            onPick(eng.packageName, "")
                        },
                        label = { Text(if (eng.isDefault) "${eng.label} (기본)" else eng.label) },
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = koreanOnly,
                        onClick = { koreanOnly = true },
                        label = { Text("한국어만") },
                    )
                    FilterChip(
                        selected = !koreanOnly,
                        onClick = { koreanOnly = false },
                        label = { Text("전체 언어") },
                    )
                }
                TextButton(
                    onClick = {
                        runCatching {
                            context.startActivity(
                                Intent("com.android.settings.TTS_SETTINGS")
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                            )
                        }
                    },
                ) {
                    Text("음성 추가 설치")
                }
            }

            previewError?.let { err ->
                Text(
                    "미리듣기 오류: $err",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            HorizontalDivider()

            val isDefaultSelected = config.phoneTtsEngine == selectedEngine && config.phoneTtsVoice.isBlank()
            PhoneVoiceRow(
                title = "엔진 기본 보이스",
                subtitle = "선택한 TTS 엔진의 기본 한국어 음성 사용",
                selected = isDefaultSelected,
                previewing = previewingId == "__default__",
                onSelect = { onPick(selectedEngine, "") },
                onPreview = { startPreview("") },
            )

            if (loading) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 16.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Text("설치된 보이스 불러오는 중...", style = MaterialTheme.typography.bodyMedium)
                }
            } else if (voices.isEmpty()) {
                Text(
                    "표시할 보이스가 없습니다. 오른쪽 위 [음성 추가 설치]에서 삼성/Google 한국어 무료 음성을 내려받거나 다른 엔진을 선택하세요.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            } else {
                voices.forEach { v ->
                    HorizontalDivider()
                    val selected = config.phoneTtsEngine == selectedEngine && config.phoneTtsVoice == v.name
                    PhoneVoiceRow(
                        title = v.label,
                        subtitle = "${v.localeTag.ifBlank { "ko-KR" }} · ${v.name}",
                        selected = selected,
                        previewing = previewingId == v.name,
                        onSelect = { onPick(selectedEngine, v.name) },
                        onPreview = { startPreview(v.name) },
                    )
                }
            }

            Spacer(Modifier.height(4.dp))
            Text(
                "팁: 휴대폰 [음성 추가 설치]에서 삼성 고음질 한국어 또는 Google 한국어 음성을 받으면 무료로 오프라인 보이스가 늘어납니다.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun PhoneVoiceRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    previewing: Boolean,
    onSelect: () -> Unit,
    onPreview: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onSelect)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onSelect)
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 6.dp),
        ) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        OutlinedButton(onClick = onPreview) {
            if (previewing) {
                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(6.dp))
                Text("중지")
            } else {
                Text("미리듣기")
            }
        }
    }
}
