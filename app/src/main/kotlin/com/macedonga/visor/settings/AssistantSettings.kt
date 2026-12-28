package com.macedonga.visor.settings
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.TextButton

import com.macedonga.visor.core.assistant.LocalTtsCatalog
import com.macedonga.visor.core.assistant.ApiKeyFailover
import com.macedonga.visor.core.assistant.FailoverReason
import com.macedonga.visor.core.assistant.formatRetryTime
import com.macedonga.visor.core.assistant.isActiveBackupFor
import com.macedonga.visor.core.assistant.LocalTtsManager
import com.macedonga.visor.core.assistant.edgeKoreanVoicePreset
import com.macedonga.visor.core.assistant.edgeKoreanVoiceLabel
import com.macedonga.visor.core.assistant.EdgeTtsClient
import com.macedonga.visor.core.assistant.DEFAULT_EDGE_KOREAN_VOICE
import com.macedonga.visor.core.assistant.previewPhoneVoice
import com.macedonga.visor.core.assistant.phoneVoiceDisplayLabel
import com.macedonga.visor.core.assistant.LocalTtsPackState

import android.Manifest
import android.net.Uri
import android.os.Build
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.runtime.NavKey
import com.macedonga.visor.IntegrationsKey
import com.macedonga.visor.MemoriesKey
import com.macedonga.visor.R
import com.macedonga.visor.WakeWordKey
import com.macedonga.visor.features.featureSection
import com.macedonga.visor.core.assistant.ANSWER_WAITS
import com.macedonga.visor.core.assistant.Assistant
import com.macedonga.visor.core.assistant.AssistantConfig
import com.macedonga.visor.core.assistant.KeySwitchMode
import com.macedonga.visor.core.assistant.AssistantConfigStore
import com.macedonga.visor.core.assistant.AssistantPhase
import com.macedonga.visor.core.assistant.CHATGPT_USAGE
import com.macedonga.visor.core.assistant.ChatGptPlan
import com.macedonga.visor.core.assistant.ModelInfo
import com.macedonga.visor.core.assistant.ModelRefused
import com.macedonga.visor.core.assistant.ModelsError
import com.macedonga.visor.core.assistant.Provider
import com.macedonga.visor.core.assistant.Refusal
import com.macedonga.visor.core.assistant.SPEECH_LANGUAGES
import com.macedonga.visor.core.assistant.TtsPath
import com.macedonga.visor.core.assistant.isLiveModelId
import com.macedonga.visor.core.assistant.listModels
import com.macedonga.visor.core.assistant.AvailableModel
import com.macedonga.visor.core.assistant.KOREAN_PREVIEW_SAMPLE
import com.macedonga.visor.core.assistant.KOREAN_TTS_PRESETS
import com.macedonga.visor.core.assistant.KoreanVoicePreset
import com.macedonga.visor.core.assistant.RoutingMode
import com.macedonga.visor.core.assistant.describeActiveModel
import com.macedonga.visor.core.assistant.effectiveGeminiTtsKey
import com.macedonga.visor.core.assistant.isCustomVoiceId
import com.macedonga.visor.core.assistant.geminiLiveVoiceIds
import com.macedonga.visor.core.assistant.koreanVoicePreset
import com.macedonga.visor.core.assistant.LIVE_VOICE_LOCAL
import com.macedonga.visor.core.assistant.isLocalLiveVoice
import com.macedonga.visor.core.assistant.isLocalLiveVoiceUnsupported
import com.macedonga.visor.core.assistant.normalizeGeminiVoiceId
import com.macedonga.visor.core.assistant.previewVoice
import com.macedonga.visor.core.assistant.searchAvailableModels
import com.macedonga.visor.core.assistant.speechVoices
import com.macedonga.visor.core.assistant.mcp.McpHub
import com.macedonga.visor.core.design.Visor
import com.macedonga.visor.core.media.localNetworkAllowed
import com.macedonga.visor.core.settings.GlassesSettings
import com.macedonga.visor.language.VOICE_KEY
import com.macedonga.visor.language.isPhoneVoice
import com.macedonga.visor.language.ownName
import com.macedonga.visor.ui.VisorIcons
import com.macedonga.visor.ui.paste
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@HiltViewModel
class AssistantViewModel @Inject constructor(
    val assistant: Assistant,
    val store: AssistantConfigStore,
    val toggles: VisorToggles,
    val settings: GlassesSettings,
    val hub: McpHub,
    val chatGpt: ChatGptPlan,
) : ViewModel()

/** What came of asking the provider for its models, which is also the test of the key. */
private sealed interface KeyCheck {
    data object None : KeyCheck
    data object Checking : KeyCheck
    data class Works(val models: List<ModelInfo>) : KeyCheck
    data class Refused(val words: String, val why: Refusal? = null) : KeyCheck
    data class Failed(val words: String, val why: Refusal? = null) : KeyCheck
}

/** What a refusal means, in the app's words, and the button that fixes it, when there is one. */
private class Fix(val words: String, val action: String?, val run: () -> Unit)

/**
 * Meta AI: whether Visor answers "Hey Meta", with which provider, key and model (listed live from the provider,
 * which also proves the key), how it answers, and the glasses' own assistant settings under them.
 */
@Composable
fun AssistantSettingsScreen(open: (NavKey) -> Unit, model: AssistantViewModel = hiltViewModel()) {
    val context = LocalContext.current
    val config by model.store.config.collectAsStateWithLifecycle()
    val isFreeProfile = config.keySwitchMode == KeySwitchMode.MANUAL_FREE
    val catalogCtx = LocalContext.current
    var remoteCatalog by remember { mutableStateOf(loadCachedModelCatalog(catalogCtx)) }
    val catalogPanelBase = listOf(config.ociConfig?.baseUrl.orEmpty(), config.baseUrl, config.freeBaseUrl, config.liveBaseUrl, config.translateBaseUrl, config.ttsBaseUrl).firstNotNullOfOrNull { u -> com.macedonga.visor.core.assistant.FreeUsageReporter.resolvePanelBase(u).takeIf { it.isNotEmpty() } }.orEmpty()
    LaunchedEffect(catalogPanelBase) {
        fetchModelCatalogIfNeeded(catalogCtx, catalogPanelBase)?.let { remoteCatalog = it }
    }
    val tierLabel = if (isFreeProfile) "무료" else "유료"
    val activeChatKey = if (isFreeProfile) config.freeApiKey.ifBlank { config.backupApiKey } else config.apiKey
    val activeChatBaseUrl = if (isFreeProfile) config.freeBaseUrl.ifBlank { config.baseUrl } else config.baseUrl
    val activeChatModel = if (isFreeProfile) config.freeModel else config.model
    val activeChatLinesModel = if (isFreeProfile) config.freeLinesModel else config.linesModel
    val activeLiveProvider = if (isFreeProfile) config.freeLiveProvider else config.liveProvider
    val activeLiveSameProvider = activeLiveProvider == null || activeLiveProvider == config.provider
    val activeLiveApiKey = if (isFreeProfile) config.freeLiveApiKey else config.liveApiKey
    val activeLiveBaseUrl = if (isFreeProfile) config.freeLiveBaseUrl else config.liveBaseUrl
    val activeLiveModel = if (isFreeProfile) config.freeLiveModel else config.liveModel
    val activeLiveVoice = if (isFreeProfile) config.freeLiveVoice else config.liveVoice
    val activeTranslateProvider = if (isFreeProfile) config.freeTranslateProvider else config.translateProvider
    val activeTranslateSameProvider = activeTranslateProvider == null || activeTranslateProvider == config.provider
    val activeTranslateApiKey = if (isFreeProfile) config.freeTranslateApiKey else config.translateApiKey
    val activeTranslateBaseUrl = if (isFreeProfile) config.freeTranslateBaseUrl else config.translateBaseUrl
    val activeTranslateModel = if (isFreeProfile) config.freeTranslateModel else config.translateModel
    val activeTranslateVoice = if (isFreeProfile) config.freeTranslateVoice else config.translateVoice
    val settingsState by model.settings.state.collectAsStateWithLifecycle()
    val voice = settingsState.stored[VOICE_KEY] ?: model.settings.value(VOICE_KEY)
    val partner = isPhoneVoice(voice)
    val sessionVoices by model.store.sessionVoices.collectAsStateWithLifecycle()
    val phase by model.assistant.phase.collectAsStateWithLifecycle()
    val activity = LocalActivity.current
    var hearing by rememberOnResume { Need.MIC.granted(context) }
    val askHearing = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hearing = granted
        if (!granted && activity?.shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO) == false) openAppPage(context)
    }
    // Android 17 blocks home-network addresses without the local network permission (#184).
    var lanAllowed by rememberOnResume { localNetworkAllowed(context) }
    val askLan = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        lanAllowed = granted
        if (!granted && Build.VERSION.SDK_INT >= 37 && activity?.shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_LOCAL_NETWORK) == false) openAppPage(context)
    }
    val lanUrls = listOfNotNull(
        config.baseUrl.takeIf { config.provider == Provider.OPENAI_COMPATIBLE },
        config.freeBaseUrl.takeIf { config.provider == Provider.OPENAI_COMPATIBLE && it.isNotBlank() },
        config.liveBaseUrl.takeIf { config.liveProvider == Provider.OPENAI_COMPATIBLE && !config.liveSameProvider },
        config.freeLiveBaseUrl.takeIf { config.freeLiveProvider == Provider.OPENAI_COMPATIBLE && it.isNotBlank() },
        config.translateBaseUrl.takeIf { config.translateProvider == Provider.OPENAI_COMPATIBLE && it.isNotBlank() },
        config.freeTranslateBaseUrl.takeIf { config.freeTranslateProvider == Provider.OPENAI_COMPATIBLE && it.isNotBlank() },
        config.phraseBaseUrl.takeIf { it.isNotBlank() },
        config.ttsBaseUrl.takeIf { config.tts == TtsPath.CLOUD },
    )
    val needsLan by produceState(false, lanAllowed, lanUrls) { value = !lanAllowed && lanUrls.any { reachesLocalNetwork(it) } }

    var check by remember { mutableStateOf<KeyCheck>(KeyCheck.None) }
    LaunchedEffect(
        config.provider, isFreeProfile, config.apiKey, config.freeApiKey,
        config.backupApiKey, config.baseUrl, config.freeBaseUrl, config.chatGpt, lanAllowed,
    ) {
        val chatProbe = config.activeChatConfig
        if (!chatProbe.hasModel) {
            check = KeyCheck.None
            return@LaunchedEffect
        }
        check = KeyCheck.Checking
        delay(350)
        check = try {
            val models = listModels(chatProbe, model.chatGpt)
            // The plan lists only models it answers with, in its own order: the first is the one to start from.
            if (config.provider == Provider.CHATGPT && config.model.isBlank()) {
                models.firstOrNull()?.let { m -> model.store.update { it.copy(model = m.id) } }
            }
            KeyCheck.Works(models)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Gemini refuses a wrong key with 400, not 401.
            val why = (e as? ModelsError)?.why
            if ((e as? ModelsError)?.refused == true || why == Refusal.KEY) KeyCheck.Refused(e.message.orEmpty(), why)
            else KeyCheck.Failed(e.message ?: e.javaClass.simpleName, why)
        }
    }

    // Listing the speech service's models checks its key and fills the model list.
    var ttsCheck by remember { mutableStateOf<KeyCheck>(KeyCheck.None) }
    LaunchedEffect(config.tts, config.ttsBaseUrl, config.ttsApiKey, config.provider, config.apiKey, lanAllowed) {
        val key = effectiveGeminiTtsKey(config)
        if (config.tts != TtsPath.CLOUD || key.isBlank()) {
            ttsCheck = KeyCheck.None
            return@LaunchedEffect
        }
        ttsCheck = KeyCheck.Checking
        delay(350)
        val probe = if (config.ttsBaseUrl.contains("generativelanguage.googleapis.com", ignoreCase = true) ||
            (config.ttsBaseUrl.isBlank() && config.provider == Provider.GEMINI)
        ) {
            config.copy(provider = Provider.GEMINI, baseUrl = Provider.GEMINI.api, apiKey = key)
        } else {
            config.copy(provider = Provider.OPENAI_COMPATIBLE, baseUrl = config.ttsBaseUrl, apiKey = key)
        }
        ttsCheck = try {
            KeyCheck.Works(listModels(probe))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if ((e as? ModelsError)?.refused == true) KeyCheck.Refused(e.message.orEmpty()) else KeyCheck.Failed(e.message ?: e.javaClass.simpleName)
        }
    }

    // Listing the wake phrase server's models checks its address and key and fills its model list.
    var phraseCheck by remember { mutableStateOf<KeyCheck>(KeyCheck.None) }
    LaunchedEffect(config.phraseBaseUrl, config.phraseApiKey, lanAllowed) {
        val probe = config.phraseConfig
        if (probe == null) {
            phraseCheck = KeyCheck.None
            return@LaunchedEffect
        }
        phraseCheck = KeyCheck.Checking
        delay(350)
        phraseCheck = try {
            KeyCheck.Works(listModels(probe))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if ((e as? ModelsError)?.refused == true) KeyCheck.Refused(e.message.orEmpty()) else KeyCheck.Failed(e.message ?: e.javaClass.simpleName)
        }
    }

    var translateCheck by remember { mutableStateOf<KeyCheck>(KeyCheck.None) }
    LaunchedEffect(
        isFreeProfile, activeTranslateProvider, activeTranslateApiKey, activeTranslateBaseUrl,
        activeLiveProvider, activeLiveSameProvider, activeLiveApiKey, activeLiveBaseUrl,
        config.provider, activeChatKey, activeChatBaseUrl, config.ttsApiKey, lanAllowed,
    ) {
        val p = activeTranslateProvider
        val hasDedicatedKey = activeTranslateApiKey.isNotBlank()
        val hasDedicatedUrl = p == Provider.OPENAI_COMPATIBLE && activeTranslateBaseUrl.isNotBlank()
        val shareLive = p != null && !hasDedicatedKey && !hasDedicatedUrl &&
            p == activeLiveProvider && !(activeLiveSameProvider && activeLiveApiKey.isBlank())
        val shareChat = p != null && !hasDedicatedKey && !hasDedicatedUrl && p == config.provider
        val probeKey = activeTranslateApiKey.ifBlank {
            if (p == Provider.GEMINI && !isFreeProfile) effectiveGeminiTtsKey(config.activeChatConfig) else ""
        }
        val probeUrl = if (p == Provider.OPENAI_COMPATIBLE) {
            activeTranslateBaseUrl.ifBlank { activeLiveBaseUrl }
        } else p?.api.orEmpty()
        if (p == null || shareLive || shareChat ||
            (p != Provider.OPENAI_COMPATIBLE && probeKey.isBlank()) ||
            (p == Provider.OPENAI_COMPATIBLE && probeUrl.isBlank())
        ) {
            translateCheck = KeyCheck.None
            return@LaunchedEffect
        }
        translateCheck = KeyCheck.Checking
        delay(350)
        val probe = config.copy(provider = p, apiKey = probeKey, baseUrl = probeUrl)
        translateCheck = try {
            KeyCheck.Works(listModels(probe))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val why = (e as? ModelsError)?.why
            if ((e as? ModelsError)?.refused == true || why == Refusal.KEY) KeyCheck.Refused(e.message.orEmpty(), why)
            else KeyCheck.Failed(e.message ?: e.javaClass.simpleName, why)
        }
    }

    var liveCheck by remember { mutableStateOf<KeyCheck>(KeyCheck.None) }
    LaunchedEffect(
        isFreeProfile, activeLiveProvider, activeLiveSameProvider,
        activeLiveApiKey, activeLiveBaseUrl, lanAllowed,
    ) {
        val p = activeLiveProvider
        val shareChatCheck = activeLiveSameProvider && activeLiveApiKey.isBlank()
        if (p == null || shareChatCheck || (p != Provider.OPENAI_COMPATIBLE && activeLiveApiKey.isBlank()) ||
            (p == Provider.OPENAI_COMPATIBLE && activeLiveBaseUrl.isBlank())
        ) {
            liveCheck = KeyCheck.None
            return@LaunchedEffect
        }
        liveCheck = KeyCheck.Checking
        delay(350)
        val probe = config.copy(provider = p, apiKey = activeLiveApiKey, baseUrl = activeLiveBaseUrl)
        liveCheck = try {
            KeyCheck.Works(listModels(probe))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val why = (e as? ModelsError)?.why
            if ((e as? ModelsError)?.refused == true || why == Refusal.KEY) KeyCheck.Refused(e.message.orEmpty(), why)
            else KeyCheck.Failed(e.message ?: e.javaClass.simpleName, why)
        }
    }

    var sheet by remember { mutableStateOf<String?>(null) }

    // Sign in with ChatGPT: the page opens once; back in Visor the plan's first use is said once.
    val signIn by model.chatGpt.signIn.collectAsStateWithLifecycle()
    val limited by model.chatGpt.limited.collectAsStateWithLifecycle()
    val notShared by model.chatGpt.notShared.collectAsStateWithLifecycle()
    val noteShown by model.chatGpt.noteShown.collectAsStateWithLifecycle()
    var opened by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(signIn) {
        val s = signIn
        if (s is ChatGptPlan.SignIn.Waiting && s.url != opened) {
            opened = s.url
            model.chatGpt.pageOpened(s.url)
            openInBrowser(context, s.url)
        }
    }
    // Back from the browser without signing in: the row stops waiting.
    LifecycleResumeEffect(Unit) {
        model.chatGpt.leftBrowser()
        onPauseOrDispose { }
    }
    val plan = config.provider == Provider.CHATGPT
    LaunchedEffect(plan, config.chatGpt, noteShown) {
        if (plan && config.chatGpt.isNotEmpty() && !noteShown) sheet = "plan_note"
    }
    val noSearch by model.store.noSearch.collectAsStateWithLifecycle()
    val noAudio by model.store.noAudio.collectAsStateWithLifecycle()

    var trial by remember { mutableStateOf("") }
    var trialError by remember { mutableStateOf<Throwable?>(null) }
    var trying by remember { mutableStateOf(false) }
    var ttsTrying by remember { mutableStateOf(false) }
    var ttsProblem by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val phoneSpeaks = phoneSpeaksVoice(voice, sessionVoices) || config.speechLanguage.isNotEmpty()
    val known = model.settings.specs.keys

    SettingsPage(stringResource(R.string.topic_meta_ai)) {
        item(key = "main") {
            Rows(
                { VisorToggleRow(model.toggles.byId("assistant")!!, sub = phase.words()) },
                if (!hearing) row {
                    RowFrame(stringResource(R.string.access_mic), onClick = null) {
                        ActionPill(stringResource(R.string.allow), { askHearing.launch(Manifest.permission.RECORD_AUDIO) }, modifier = Modifier.padding(start = 12.dp))
                    }
                } else null,
                if (needsLan) row {
                    RowFrame(stringResource(R.string.mcp_local_network), onClick = null) {
                        ActionPill(stringResource(R.string.allow), { if (Build.VERSION.SDK_INT >= 37) askLan.launch(Manifest.permission.ACCESS_LOCAL_NETWORK) }, modifier = Modifier.padding(start = 12.dp))
                    }
                } else null,
            )
        }
        item(key = "tier_segment") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Visor.colors.raised)
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                listOf(false to "Gemini 유료", true to "Gemini 무료").forEach { (freeMode, label) ->
                    val selected = isFreeProfile == freeMode
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (selected) Visor.colors.textPrimary else Visor.colors.control)
                            .clickable {
                                val target = if (freeMode) {
                                    KeySwitchMode.MANUAL_FREE
                                } else if (config.autoKeySwitch) {
                                    KeySwitchMode.AUTO_PAID_FIRST
                                } else {
                                    KeySwitchMode.MANUAL_PAID
                                }
                                model.store.applyKeySwitchMode(target)
                            }
                            .padding(vertical = 10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            label,
                            style = Visor.type.label,
                            color = if (selected) Visor.colors.canvas else Visor.colors.textSecondary,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
        item(key = "model") {
            Column {
                SectionLabel("모델 ($tierLabel)")
                Rows(
                    { ValueRow(stringResource(R.string.ai_provider), providerName(config.provider), onClick = { sheet = "provider" }) },
                    if (config.provider == Provider.OPENAI_COMPATIBLE) row {
                        ValueRow(stringResource(R.string.ai_base_url), activeChatBaseUrl, onClick = { sheet = if (isFreeProfile) "free_url" else "url" })
                    } else null,
                    if (plan) row {
                        ChatGptRow(config.chatGpt, signIn, limited, notShared, check, onStart = model.chatGpt::start, onOpen = { sheet = "chatgpt" })
                    } else row {
                        val (sub, problem) = keyWords(check)
                        val why = (check as? KeyCheck.Refused)?.why ?: (check as? KeyCheck.Failed)?.why
                        val fix = why?.let { fixFor(it, config.provider) { sheet = "model" } }
                        val keySub = if (isFreeProfile && activeChatKey.isBlank()) "무료 전용 API 키를 입력하세요" else sub
                        RowFrame(
                            stringResource(R.string.ai_key),
                            onClick = { sheet = "key" },
                            value = masked(activeChatKey) ?: stringResource(R.string.settings_not_set),
                            sub = keySub,
                            problem = fix?.words ?: problem,
                            busy = check == KeyCheck.Checking,
                            below = fix?.action?.let { label -> { ActionPill(label, fix.run, Modifier.padding(top = 8.dp), quiet = true) } },
                        ) {
                            Icon(VisorIcons.Chevron, null, Modifier.padding(start = 8.dp).size(16.dp), tint = Visor.colors.textTertiary)
                        }
                    },
                    if (!plan && !isFreeProfile) row {
                        val failoverState by ApiKeyFailover.status.collectAsStateWithLifecycle()
                        val liveFailoverState by ApiKeyFailover.liveStatus.collectAsStateWithLifecycle()
                        val trFailoverState by ApiKeyFailover.translateStatus.collectAsStateWithLifecycle()
                        val freeKey = config.freeApiKey.ifBlank { config.backupApiKey }
                        LaunchedEffect(config.provider, config.apiKey, config.backupApiKey, config.freeApiKey, config.autoKeySwitch, config.keySwitchMode) {
                            ApiKeyFailover.syncConfig(config)
                        }
                        val activeFail = listOfNotNull(
                            failoverState.takeIf { it.isActiveBackupFor(config) }?.let { "채팅" to it },
                            liveFailoverState.takeIf { it.usingBackup }?.let { "Live" to it },
                            trFailoverState.takeIf { it.usingBackup }?.let { "통역" to it },
                        )
                        val subText = when {
                            !config.autoKeySwitch || freeKey.isBlank() ->
                                "켜면 전체 모델 무료 우선 → 소진 시 유료 전환 · 끄면 유료 고정"
                            activeFail.isNotEmpty() -> {
                                val scopes = activeFail.joinToString("/") { it.first }
                                val st = activeFail.first().second
                                val reasonText = if (st.dailyExhausted) "일일 한도 소진" else "분당 한도 초과"
                                val retryAt = formatRetryTime(st.nextRetryAtMs)
                                "유료 자동 전환 중 ($scopes $reasonText) · 무료 복귀 $retryAt"
                            }
                            else -> "전체 모델 무료 우선 사용 중 (소진 시 유료 자동 전환)"
                        }
                        RowFrame(
                            "보조(무료) API 키",
                            onClick = { sheet = "backup_key" },
                            value = masked(freeKey) ?: stringResource(R.string.settings_not_set),
                            sub = subText,
                            below = if (activeFail.isNotEmpty() && config.autoKeySwitch) {
                                {
                                    ActionPill(
                                        "지금 무료 키 재시도",
                                        { ApiKeyFailover.retryPrimaryNow(config) },
                                        Modifier.padding(top = 8.dp),
                                        quiet = true,
                                    )
                                }
                            } else null,
                        ) {
                            Icon(VisorIcons.Chevron, null, Modifier.padding(start = 8.dp).size(16.dp), tint = Visor.colors.textTertiary)
                        }
                    } else null,
                    if (!plan) row {
                        ToggleRow(
                            "무료 우선 → 소진 시 유료 전환 (전체 모델)",
                            config.autoKeySwitch,
                            { on ->
                                val nextMode = if (on) {
                                    config.keySwitchMode
                                } else if (isFreeProfile) {
                                    KeySwitchMode.MANUAL_FREE
                                } else {
                                    KeySwitchMode.MANUAL_PAID
                                }
                                model.store.update { it.copy(autoKeySwitch = on, keySwitchMode = nextMode) }
                                ApiKeyFailover.syncConfig(config.copy(autoKeySwitch = on, keySwitchMode = nextMode))
                            },
                            sub = if (config.autoKeySwitch) {
                                "ON · 채팅·요약·Live·통역 모두 무료 우선 사용, 한도 소진 시 유료 자동 전환"
                            } else {
                                "OFF · 선택한 ${if (isFreeProfile) "무료" else "유료"} 프로필로 전체 모델 고정"
                            },
                        )
                    } else null,
                    {
                        ValueRow(
                            stringResource(R.string.ai_model),
                            modelWords(if (isFreeProfile) config.freeModel.ifBlank { config.answerModel } else config.answerModel).ifEmpty { stringResource(R.string.settings_not_set) },
                            onClick = { sheet = "model" },
                        )
                    },
                    {
                        if (config.tts == TtsPath.LOCAL) {
                            val localStates by LocalTtsManager.states.collectAsStateWithLifecycle()
                            LaunchedEffect(context) { LocalTtsManager.refresh(context) }
                            val pack = LocalTtsCatalog.find(config.localTtsModel)
                                ?.takeIf { localStates[it.id] is LocalTtsPackState.Installed }
                                ?: LocalTtsCatalog.packs.firstOrNull { localStates[it.id] is LocalTtsPackState.Installed }
                            val voiceValue = pack?.let { LocalTtsCatalog.voiceLabel(it, config.localTtsVoice) }
                                ?: "설치된 모델 없음"
                            val voiceSub = if (pack != null) {
                                "오프라인(내장) · ${pack.name} · 미리듣기 가능"
                            } else {
                                "오프라인(내장) · 모델을 먼저 다운로드하세요"
                            }
                            ValueRow(
                                stringResource(R.string.ai_tts_voice),
                                voiceValue,
                                sub = voiceSub,
                                onClick = { sheet = if (pack != null) "local_tts_voice" else "local_tts_models" },
                            )
                        } else if (config.tts == TtsPath.PHONE) {
                            val engLabel = when (config.phoneTtsEngine) {
                                "com.samsung.SMT" -> "삼성 TTS"
                                "com.google.android.tts" -> "Google 음성"
                                "" -> "시스템 기본"
                                else -> config.phoneTtsEngine
                            }
                            ValueRow(
                                stringResource(R.string.ai_tts_voice),
                                phoneVoiceDisplayLabel(config.phoneTtsVoice),
                                sub = "휴대폰 무료 보이스 · $engLabel · 미리듣기 가능",
                                onClick = { sheet = "phone_tts_voice" },
                            )
                        } else if (config.tts == TtsPath.EDGE) {
                            val edgePreset = edgeKoreanVoicePreset(config.edgeTtsVoice)
                            ValueRow(
                                stringResource(R.string.ai_tts_voice),
                                edgeKoreanVoiceLabel(config.edgeTtsVoice),
                                sub = edgePreset?.tone ?: "Edge 무료 신경망 한국어 3종 · 미리듣기 가능",
                                onClick = { sheet = "edge_tts_voice" },
                            )
                        } else {
                            val preset = koreanVoicePreset(config.ttsVoice)
                            val voiceValue = when {
                                preset != null -> preset.label
                                isCustomVoiceId(config.ttsVoice) -> "커스텀 (${config.ttsVoice})"
                                config.ttsVoice.isNotBlank() -> config.ttsVoice
                                else -> stringResource(R.string.ai_tts_voice_default)
                            }
                            val ttsLabel = when (config.tts) {
                                TtsPath.CLOUD -> "클라우드 TTS"
                                TtsPath.PHONE -> "휴대폰 TTS"
                                TtsPath.GLASSES -> "안경 음성"
                                TtsPath.LOCAL -> "오프라인(내장)"
                                TtsPath.EDGE -> "Edge(무료)"
                            }
                            val voiceSub = if (config.tts == TtsPath.CLOUD) {
                                "한국어 추천 10종 · 미리듣기 (Live AI '일반 모델 따라가기'와 공유)"
                            } else {
                                "현재 출력: $ttsLabel · 클라우드 TTS 및 Live AI 따라가기용 선택"
                            }
                            ValueRow(
                                stringResource(R.string.ai_tts_voice),
                                voiceValue,
                                sub = voiceSub,
                                onClick = { sheet = "tts_voice" },
                            )
                        }
                    },
                    {
                        ValueRow(
                            stringResource(R.string.ai_lines_model),
                            if (activeChatLinesModel.isBlank()) stringResource(R.string.ai_same_model) else modelWords(activeChatLinesModel),
                            onClick = { sheet = "lines" },
                        )
                    },
                    {
                        // Tests the key and the model: the answer, or why there is none, comes under the row.
                        LaunchedEffect(isFreeProfile, config.provider, activeChatKey, config.model, config.freeModel, activeChatBaseUrl, config.routingMode) {
                            trial = ""
                            trialError = null
                        }
                        val ready = check !is KeyCheck.Refused && config.hasModel
                        val prompt = stringResource(R.string.ai_try_prompt)
                        val refused = trialError as? ModelRefused
                        val fix = refused?.why?.let { fixFor(it, config.provider) { sheet = "model" } }
                        val rawDetail = refused?.let { e -> "[${e.code}] ${e.detail.replace("\n", " ").take(260)}" }
                        val problemText = when {
                            fix != null && rawDetail != null -> "${fix.words}\n$rawDetail"
                            fix != null -> fix.words
                            else -> trialError?.let { stringResource(R.string.ai_try_failed, it.message.orEmpty()) }
                        }
                        RowFrame(
                            stringResource(R.string.ai_try),
                            dim = !ready,
                            onClick = if (ready && !trying) ({
                                trial = ""
                                trialError = null
                                trying = true
                                scope.launch {
                                    runCatching { model.assistant.ask(prompt) }
                                        .onSuccess { trial = it }
                                        .onFailure { trialError = it }
                                    trying = false
                                }
                            }) else null,
                            sub = trial.ifEmpty { null },
                            problem = problemText,
                            below = fix?.action?.let { label -> { ActionPill(label, fix.run, Modifier.padding(top = 8.dp), quiet = true) } },
                            busy = trying,
                        )
                    },
                )
            }
        }
        item(key = "live_ai") {
            val liveProvider = activeLiveProvider
            Column {
                SectionLabel("Live ($tierLabel)")
                Rows(
                    {
                        ValueRow(
                            stringResource(R.string.ai_provider),
                            liveProvider?.let { providerName(it) } ?: stringResource(R.string.ai_same_model),
                            sub = if (liveProvider == null) stringResource(R.string.ai_live_same_sub) else null,
                            onClick = { sheet = "live_provider" },
                        )
                    },
                    if (liveProvider == Provider.OPENAI_COMPATIBLE && !activeLiveSameProvider) row {
                        ValueRow(stringResource(R.string.ai_base_url), activeLiveBaseUrl, onClick = { sheet = "live_url" })
                    } else null,
                    if (liveProvider != null) row {
                        val (sub, problem) = keyWords(liveCheck)
                        val why = (liveCheck as? KeyCheck.Refused)?.why ?: (liveCheck as? KeyCheck.Failed)?.why
                        val fix = why?.let { fixFor(it, liveProvider) { sheet = "live_model" } }
                        val liveKeySub = when {
                            isFreeProfile && activeLiveApiKey.isNotBlank() -> "무료 Live 전용 키 저장됨"
                            isFreeProfile -> "비우면 무료 일반 키 사용"
                            activeLiveApiKey.isBlank() && activeLiveSameProvider -> "비우면 일반 모델 키 공유"
                            activeLiveSameProvider -> "유료 Live 전용 키 저장됨"
                            else -> sub
                        }
                        val showLiveCheck = !isFreeProfile && !activeLiveSameProvider
                        RowFrame(
                            stringResource(R.string.ai_key),
                            onClick = { sheet = "live_key" },
                            value = masked(activeLiveApiKey) ?: stringResource(R.string.settings_not_set),
                            sub = liveKeySub,
                            problem = if (showLiveCheck) fix?.words ?: problem else null,
                            busy = showLiveCheck && liveCheck == KeyCheck.Checking,
                            below = if (showLiveCheck) fix?.action?.let { label -> { ActionPill(label, fix.run, Modifier.padding(top = 8.dp), quiet = true) } } else null,
                        ) {
                            Icon(VisorIcons.Chevron, null, Modifier.padding(start = 8.dp).size(16.dp), tint = Visor.colors.textTertiary)
                        }
                    } else null,
                    if (liveProvider != null) row {
                        val liveModelShown = activeLiveModel.ifBlank { liveProvider.liveDefaultModel }.removePrefix("models/")
                        ValueRow(
                            stringResource(R.string.ai_model),
                            modelWords(liveModelShown).ifEmpty { stringResource(R.string.settings_not_set) },
                            onClick = { sheet = "live_model" },
                        )
                    } else null,
                    if (liveProvider != null) row {
                        val liveRowCtx = androidx.compose.ui.platform.LocalContext.current
                        val liveAudioOnly = remember(liveRowCtx, sheet) { readAudioOnlyLiveModels(liveRowCtx) }
                        val liveLocalUnsupported = isLocalLiveVoiceUnsupported(
                            provider = liveProvider,
                            model = activeLiveModel,
                            isTranslate = false,
                            extraAudioOnly = liveAudioOnly,
                        )
                        val liveVoiceValue = when {
                            isLocalLiveVoice(activeLiveVoice) && liveLocalUnsupported -> "로컬보이스 미지원"
                            liveProvider == Provider.GEMINI -> {
                                val normalized = normalizeGeminiVoiceId(activeLiveVoice)
                                if (normalized.isEmpty()) {
                                    val followId = normalizeGeminiVoiceId(config.ttsVoice).ifBlank { "Kore" }
                                    if (isLocalLiveVoice(activeLiveVoice)) "로컬 오프라인 TTS" else "일반 모델 따라가기 ($followId)"
                                } else {
                                    koreanVoicePreset(normalized)?.label ?: normalized
                                }
                            }
                            isLocalLiveVoice(activeLiveVoice) -> "모델 기본 음성 (자동)"
                            else -> {
                                activeLiveVoice.trim().ifEmpty {
                                    liveProvider.liveDefaultVoice.takeIf { it.isNotEmpty() }?.let { stringResource(R.string.ai_default_model, it) }
                                        ?: stringResource(R.string.ai_tts_voice_default)
                                }
                            }
                        }
                        val liveVoiceSub = when {
                            isLocalLiveVoice(activeLiveVoice) && liveLocalUnsupported -> ""
                            liveProvider == Provider.GEMINI -> {
                                val normalized = normalizeGeminiVoiceId(activeLiveVoice)
                                val rawTrim = activeLiveVoice.trim()
                                when {
                                    isLocalLiveVoice(activeLiveVoice) ->
                                        "로컬 오프라인 TTS 사용 (문장 단위 즉시 합성) · 탭해서 변경"
                                    rawTrim.isNotEmpty() && normalized.isEmpty() ->
                                        "기존 값($rawTrim) 대신 일반 모델 음성 자동 적용 · 선택형 · 미리듣기"
                                    rawTrim.isNotEmpty() && rawTrim != normalized ->
                                        "자동 보정: $rawTrim → $normalized · 선택형 · 미리듣기"
                                    else ->
                                        "일반 모델 따라가기 · 한국어 추천 10종 · 미리듣기"
                                }
                            }
                            isLocalLiveVoice(activeLiveVoice) ->
                                "라이브는 모델 네이티브 음성 사용 · 탭해서 변경"
                            else -> "선택형 보이스 목록 · 모델 네이티브 음성"
                        }
                        ValueRow(
                            stringResource(R.string.ai_tts_voice),
                            liveVoiceValue,
                            sub = liveVoiceSub,
                            onClick = { sheet = "live_voice" },
                        )
                    } else null,
                )
            }
        }
        item(key = "translate_ai") {
            val trProvider = activeTranslateProvider
            Column {
                SectionLabel("번역 모델 ($tierLabel)")
                Rows(
                    {
                        ValueRow(
                            stringResource(R.string.ai_provider),
                            trProvider?.let { providerName(it) } ?: stringResource(R.string.ai_same_model),
                            sub = if (trProvider == null) "탭해서 전용 번역 제공업체·API 키·모델·음성 설정" else null,
                            onClick = { sheet = "translate_provider" },
                        )
                    },
                    if (trProvider == Provider.OPENAI_COMPATIBLE) row {
                        ValueRow(stringResource(R.string.ai_base_url), activeTranslateBaseUrl, onClick = { sheet = "translate_url" })
                    } else null,
                    if (trProvider != null) row {
                        val (sub, problem) = keyWords(translateCheck)
                        val why = (translateCheck as? KeyCheck.Refused)?.why ?: (translateCheck as? KeyCheck.Failed)?.why
                        val fix = why?.let { fixFor(it, trProvider) { sheet = "translate_model" } }
                        val showTrCheck = activeTranslateApiKey.isNotBlank() ||
                            (trProvider == Provider.OPENAI_COMPATIBLE && activeTranslateBaseUrl.isNotBlank()) ||
                            (trProvider == Provider.GEMINI && !isFreeProfile && trProvider != config.provider && trProvider != activeLiveProvider && config.ttsApiKey.isNotBlank())
                        val trKeySub = when {
                            showTrCheck && translateCheck != KeyCheck.None -> sub
                            activeTranslateApiKey.isNotBlank() -> "번역($tierLabel) 전용 키 저장됨"
                            else -> "비우면 Live/일반($tierLabel) 키 공유"
                        }
                        RowFrame(
                            stringResource(R.string.ai_key),
                            onClick = { sheet = "translate_key" },
                            value = masked(activeTranslateApiKey) ?: stringResource(R.string.settings_not_set),
                            sub = trKeySub,
                            problem = if (showTrCheck) fix?.words ?: problem else null,
                            busy = showTrCheck && translateCheck == KeyCheck.Checking,
                            below = if (showTrCheck) fix?.action?.let { label -> { ActionPill(label, fix.run, Modifier.padding(top = 8.dp), quiet = true) } } else null,
                        ) {
                            Icon(VisorIcons.Chevron, null, Modifier.padding(start = 8.dp).size(16.dp), tint = Visor.colors.textTertiary)
                        }
                    } else null,
                    if (trProvider != null) row {
                        val trModelShown = activeTranslateModel.ifBlank { trProvider.liveDefaultModel }.removePrefix("models/")
                        ValueRow(
                            stringResource(R.string.ai_model),
                            modelWords(trModelShown).ifEmpty { stringResource(R.string.settings_not_set) },
                            onClick = { sheet = "translate_model" },
                        )
                    } else null,
                    if (trProvider != null) row {
                        val trRowCtx = androidx.compose.ui.platform.LocalContext.current
                        val trAudioOnly = remember(trRowCtx, sheet) { readAudioOnlyLiveModels(trRowCtx) }
                        val trLocalUnsupported = isLocalLiveVoiceUnsupported(
                            provider = trProvider,
                            model = activeTranslateModel,
                            isTranslate = true,
                            offlineStt = config.translateOfflineStt,
                            extraAudioOnly = trAudioOnly,
                        )
                        val trVoiceValue = when {
                            isLocalLiveVoice(activeTranslateVoice) && trLocalUnsupported -> "로컬보이스 미지원"
                            isLocalLiveVoice(activeTranslateVoice) -> "로컬 오프라인 TTS (1.25x)"
                            trProvider == Provider.GEMINI -> {
                                val normalized = normalizeGeminiVoiceId(activeTranslateVoice)
                                if (normalized.isEmpty()) {
                                    val followId = normalizeGeminiVoiceId(config.ttsVoice).ifBlank { "Kore" }
                                    "일반 모델 따라가기 ($followId)"
                                } else {
                                    koreanVoicePreset(normalized)?.label ?: normalized
                                }
                            }
                            else -> {
                                activeTranslateVoice.trim().ifEmpty {
                                    trProvider.liveDefaultVoice.takeIf { it.isNotEmpty() }?.let { stringResource(R.string.ai_default_model, it) }
                                        ?: stringResource(R.string.ai_tts_voice_default)
                                }
                            }
                        }
                        val trVoiceSub = when {
                            isLocalLiveVoice(activeTranslateVoice) && trLocalUnsupported -> ""
                            isLocalLiveVoice(activeTranslateVoice) ->
                                "로컬 오프라인 TTS 사용 (1.25x 빠른 통역) · 탭해서 변경"
                            activeTranslateVoice.trim().isEmpty() ->
                                "화자 미러링/일반 모델 따라가기 · 미리듣기"
                            else ->
                                "직접 지정됨 · 모델 네이티브 음성 · 미리듣기"
                        }
                        ValueRow(
                            stringResource(R.string.ai_tts_voice),
                            trVoiceValue,
                            sub = trVoiceSub,
                            onClick = { sheet = "translate_voice" },
                        )
                    } else null,
                    row {
                        ValueRow(
                            "통역 출발 언어",
                            translateLangLabel(config.translateSourceLang),
                            sub = if (config.translateSourceLang == "auto") "자동 감지 (Live 스트림 + 무음 VAD 차단)" else "고정 언어 (오프라인 STT + 텍스트 번역 절약 가능)",
                            onClick = { sheet = "translate_source_lang" },
                        )
                    },
                    row {
                        ValueRow(
                            "통역 도착 언어",
                            translateLangLabel(config.translateTargetLang),
                            sub = "통역 결과를 들려줄 언어",
                            onClick = { sheet = "translate_target_lang" },
                        )
                    },
                    row {
                        ToggleRow(
                            "고정 언어 오프라인 STT 절약 모드 (오디오 토큰 0)",
                            config.translateOfflineStt,
                            { on -> model.store.update { it.copy(translateOfflineStt = on) } },
                        )
                    },
                )
            }
        }
        item(key = "wake_phrase") {
            Column {
                SectionLabel(stringResource(R.string.ai_section_phrase))
                Rows(
                    row {
                        ValueRow(
                            stringResource(R.string.ai_phrase_url),
                            config.phraseBaseUrl.ifEmpty { stringResource(R.string.ai_same_model) },
                            sub = stringResource(R.string.ai_phrase_url_sub),
                            onClick = { sheet = "phrase_url" },
                        )
                    },
                    if (config.phraseBaseUrl.isNotBlank()) row {
                        val (sub, problem) = when (val c = phraseCheck) {
                            KeyCheck.None -> null to null
                            KeyCheck.Checking -> stringResource(R.string.ai_key_checking) to null
                            is KeyCheck.Works -> pluralStringResource(R.plurals.ai_key_works, c.models.size, c.models.size) to null
                            is KeyCheck.Refused -> null to stringResource(R.string.ai_key_refused, c.words)
                            is KeyCheck.Failed -> null to stringResource(R.string.ai_key_failed, c.words)
                        }
                        ValueRow(
                            stringResource(R.string.ai_phrase_key),
                            masked(config.phraseApiKey) ?: stringResource(R.string.settings_not_set),
                            onClick = { sheet = "phrase_key" }, sub = sub, problem = problem, busy = phraseCheck == KeyCheck.Checking,
                        )
                    } else null,
                    if (config.phraseBaseUrl.isNotBlank()) row {
                        ValueRow(
                            stringResource(R.string.ai_model),
                            modelWords(config.phraseModel).ifEmpty { stringResource(R.string.settings_not_set) },
                            onClick = { sheet = "phrase_model" },
                        )
                    } else null,
                    row {
                        ValueRow(
                            "국내 네비 카카오 REST 키 (선택)",
                            masked(config.kakaoRestApiKey) ?: stringResource(R.string.settings_not_set),
                            onClick = { sheet = "kakao_nav_key" },
                            sub = "입력 시 국내 자동차 실시간 교통 반영",
                        )
                    },
                    row {
                        ValueRow(
                            "해외 네비 Google Maps 키 (선택)",
                            masked(config.googleMapsApiKey) ?: stringResource(R.string.settings_not_set),
                            onClick = { sheet = "google_maps_key" },
                            sub = "비워두면 국내외 무료 오픈맵(OSRM) 사용",
                        )
                    },
                )
            }
        }
        item(key = "behaviour") {
            Column {
                SectionLabel(stringResource(R.string.ai_section_answers))
                Rows(
                    if (!partner) row {
                        ValueRow(
                            stringResource(R.string.ai_speech_language),
                            config.speechLanguage.takeIf { it.isNotEmpty() }?.let(::languageName) ?: stringResource(R.string.ai_speech_language_glasses),
                            onClick = { sheet = "speech" },
                        )
                    } else null,
                    {
                        // When the glasses can't speak a turn, their own voice is no choice; the cloud still is.
                        PillsRow(
                            stringResource(R.string.ai_voice),
                            listOf(
                                TtsPath.GLASSES to stringResource(R.string.ai_voice_glasses),
                                TtsPath.PHONE to stringResource(R.string.ai_voice_phone),
                                TtsPath.CLOUD to stringResource(R.string.ai_tts_cloud),
                                TtsPath.LOCAL to "오프라인",
                                TtsPath.EDGE to "Edge무료",
                            ).filter { (path, _) -> !phoneSpeaks || path != TtsPath.GLASSES },
                            if (phoneSpeaks && config.tts == TtsPath.GLASSES) TtsPath.PHONE else config.tts,
                            onPick = { path -> model.store.update { it.copy(tts = path) } },
                        )
                    },
                    if (config.tts == TtsPath.LOCAL) row {
                        val localStates by LocalTtsManager.states.collectAsStateWithLifecycle()
                        LaunchedEffect(context) { LocalTtsManager.refresh(context) }
                        val installedCount = LocalTtsCatalog.packs.count { localStates[it.id] is LocalTtsPackState.Installed }
                        val activePack = LocalTtsCatalog.find(config.localTtsModel)
                            ?.takeIf { localStates[it.id] is LocalTtsPackState.Installed }
                            ?: LocalTtsCatalog.packs.firstOrNull { localStates[it.id] is LocalTtsPackState.Installed }
                        ValueRow(
                            "오프라인 TTS 모델 관리",
                            activePack?.name ?: "다운로드 필요",
                            sub = "설치됨 ${installedCount}/${LocalTtsCatalog.packs.size}종 · Supertonic 3 / 2 한국어",
                            onClick = { sheet = "local_tts_models" },
                        )
                    } else null,
                    if (config.tts == TtsPath.LOCAL) row {
                        val localStates by LocalTtsManager.states.collectAsStateWithLifecycle()
                        val activePack = LocalTtsCatalog.find(config.localTtsModel)
                            ?.takeIf { localStates[it.id] is LocalTtsPackState.Installed }
                            ?: LocalTtsCatalog.packs.firstOrNull { localStates[it.id] is LocalTtsPackState.Installed }
                        ValueRow(
                            stringResource(R.string.ai_tts_voice),
                            activePack?.let { LocalTtsCatalog.voiceLabel(it, config.localTtsVoice) } ?: "모델 설치 필요",
                            sub = if (activePack != null) "보이스 선택 및 개별 미리듣기" else "먼저 모델을 다운로드하세요",
                            onClick = { sheet = if (activePack != null) "local_tts_voice" else "local_tts_models" },
                        )
                    } else null,
                    if (config.tts == TtsPath.LOCAL) row {
                        var speedDraft by remember(config.localTtsSpeed) { mutableStateOf(config.localTtsSpeed) }
                        var pitchDraft by remember(config.localTtsPitch) { mutableStateOf(config.localTtsPitch) }
                        var stepsDraft by remember(config.localTtsNumSteps) { mutableStateOf(config.localTtsNumSteps.coerceIn(5, 12).toFloat()) }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    "오프라인 보이스 세부 설정",
                                    modifier = Modifier.weight(1f),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                TextButton(
                                    onClick = {
                                        speedDraft = 1.0f
                                        pitchDraft = 1.0f
                                        stepsDraft = 5f
                                        model.store.update {
                                            it.copy(
                                                localTtsSpeed = 1.0f,
                                                localTtsPitch = 1.0f,
                                                localTtsNumSteps = 5,
                                            )
                                        }
                                    },
                                ) { Text("초기화") }
                            }
                            Text(
                                String.format(java.util.Locale.US, "말하기 속도: %.2fx", speedDraft),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Slider(
                                value = speedDraft,
                                onValueChange = {
                                    speedDraft = (Math.round(it * 20f) / 20f).coerceIn(0.75f, 1.35f)
                                },
                                onValueChangeFinished = {
                                    model.store.update { it.copy(localTtsSpeed = speedDraft) }
                                },
                                valueRange = 0.75f..1.35f,
                                steps = 11,
                            )
                            Text(
                                String.format(java.util.Locale.US, "음역대 (피치): %.2fx", pitchDraft),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Slider(
                                value = pitchDraft,
                                onValueChange = {
                                    pitchDraft = (Math.round(it * 50f) / 50f).coerceIn(0.88f, 1.12f)
                                },
                                onValueChangeFinished = {
                                    model.store.update { it.copy(localTtsPitch = pitchDraft) }
                                },
                                valueRange = 0.88f..1.12f,
                                steps = 11,
                            )
                            Text(
                                "품질 스텝: ${Math.round(stepsDraft)} (최소 5 고정 · 높을수록 또렷·느림)",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Slider(
                                value = stepsDraft,
                                onValueChange = {
                                    stepsDraft = Math.round(it).coerceIn(5, 12).toFloat()
                                },
                                onValueChangeFinished = {
                                    val st = Math.round(stepsDraft).coerceIn(5, 12)
                                    model.store.update { it.copy(localTtsNumSteps = st) }
                                },
                                valueRange = 5f..12f,
                                steps = 6,
                            )
                            Text(
                                "음색 자체 변경은 위 보이스 선택(화자 SID 0~9)을 사용하세요.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    } else null,
                    if (config.tts == TtsPath.LOCAL) row {
                        var localTrying by remember { mutableStateOf(false) }
                        var localProblem by remember { mutableStateOf<String?>(null) }
                        RowFrame(
                            stringResource(R.string.ai_tts_try),
                            onClick = if (!localTrying) ({
                                localProblem = null
                                localTrying = true
                                scope.launch {
                                    try {
                                        LocalTtsManager.preview(
                                            context,
                                            config.localTtsModel,
                                            config.localTtsVoice,
                                            KOREAN_PREVIEW_SAMPLE,
                                            speedMultiplier = config.localTtsSpeed,
                                            numStepsOverride = config.localTtsNumSteps,
                                            pitchMultiplier = config.localTtsPitch,
                                        )
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        localProblem = e.message ?: e.javaClass.simpleName
                                    } finally {
                                        localTrying = false
                                    }
                                }
                            }) else null,
                            sub = if (localTrying) stringResource(R.string.ai_tts_trying) else "기기 내장 모델로 한국어 샘플 재생 (무료·오프라인)",
                            problem = localProblem,
                            busy = localTrying,
                        )
                    } else null,
                    if (config.tts == TtsPath.PHONE) row {
                        val engLabel = when (config.phoneTtsEngine) {
                            "com.samsung.SMT" -> "삼성 TTS"
                            "com.google.android.tts" -> "Google 음성 서비스"
                            "" -> "시스템 기본 엔진"
                            else -> config.phoneTtsEngine
                        }
                        ValueRow(
                            "휴대폰 무료 보이스",
                            phoneVoiceDisplayLabel(config.phoneTtsVoice),
                            sub = "$engLabel · 삼성/Google 설치 보이스 선택 및 미리듣기",
                            onClick = { sheet = "phone_tts_voice" },
                        )
                    } else null,
                    if (config.tts == TtsPath.PHONE) row {
                        var phoneSpeed by remember(config.phoneTtsSpeed) { mutableStateOf(config.phoneTtsSpeed) }
                        var phonePitch by remember(config.phoneTtsPitch) { mutableStateOf(config.phoneTtsPitch) }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    "휴대폰 보이스 세부 설정",
                                    modifier = Modifier.weight(1f),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                TextButton(
                                    onClick = {
                                        phoneSpeed = 1.0f
                                        phonePitch = 1.0f
                                        model.store.update {
                                            it.copy(phoneTtsSpeed = 1.0f, phoneTtsPitch = 1.0f)
                                        }
                                    },
                                ) { Text("초기화") }
                            }
                            Text(
                                String.format(java.util.Locale.US, "말하기 속도: %.2fx", phoneSpeed),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Slider(
                                value = phoneSpeed,
                                onValueChange = {
                                    phoneSpeed = (Math.round(it * 20f) / 20f).coerceIn(0.75f, 1.35f)
                                },
                                onValueChangeFinished = {
                                    model.store.update { it.copy(phoneTtsSpeed = phoneSpeed) }
                                },
                                valueRange = 0.75f..1.35f,
                                steps = 11,
                            )
                            Text(
                                String.format(java.util.Locale.US, "음역대 (피치): %.2fx", phonePitch),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Slider(
                                value = phonePitch,
                                onValueChange = {
                                    phonePitch = (Math.round(it * 20f) / 20f).coerceIn(0.85f, 1.15f)
                                },
                                onValueChangeFinished = {
                                    model.store.update { it.copy(phoneTtsPitch = phonePitch) }
                                },
                                valueRange = 0.85f..1.15f,
                                steps = 5,
                            )
                        }
                    } else null,
                    if (config.tts == TtsPath.PHONE) row {
                        var phoneTrying by remember { mutableStateOf(false) }
                        var phoneProblem by remember { mutableStateOf<String?>(null) }
                        RowFrame(
                            stringResource(R.string.ai_tts_try),
                            onClick = if (!phoneTrying) ({
                                phoneProblem = null
                                phoneTrying = true
                                scope.launch {
                                    try {
                                        previewPhoneVoice(
                                            context = context,
                                            enginePackage = config.phoneTtsEngine,
                                            voiceName = config.phoneTtsVoice,
                                            text = KOREAN_PREVIEW_SAMPLE,
                                            speed = config.phoneTtsSpeed,
                                            pitch = config.phoneTtsPitch,
                                        )
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        phoneProblem = e.message ?: e.javaClass.simpleName
                                    } finally {
                                        phoneTrying = false
                                    }
                                }
                            }) else null,
                            sub = if (phoneTrying) stringResource(R.string.ai_tts_trying) else "선택한 휴대폰 무료 보이스로 한국어 샘플 재생",
                            problem = phoneProblem,
                            busy = phoneTrying,
                        )
                    } else null,
                    if (config.tts == TtsPath.EDGE) row {
                        val edgePreset = edgeKoreanVoicePreset(config.edgeTtsVoice)
                        ValueRow(
                            "Edge 무료 신경망 보이스",
                            edgeKoreanVoiceLabel(config.edgeTtsVoice),
                            sub = edgePreset?.tone ?: "한국어 3종 · API 키 불필요 · 오프라인 시 내장 TTS 자동 전환",
                            onClick = { sheet = "edge_tts_voice" },
                        )
                    } else null,
                    if (config.tts == TtsPath.EDGE) row {
                        var edgeSpeed by remember(config.edgeTtsSpeed) { mutableStateOf(config.edgeTtsSpeed) }
                        var edgePitch by remember(config.edgeTtsPitch) { mutableStateOf(config.edgeTtsPitch) }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    "Edge 보이스 세부 설정",
                                    modifier = Modifier.weight(1f),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                TextButton(
                                    onClick = {
                                        edgeSpeed = 1.0f
                                        edgePitch = 1.0f
                                        model.store.update {
                                            it.copy(edgeTtsSpeed = 1.0f, edgeTtsPitch = 1.0f)
                                        }
                                    },
                                ) { Text("초기화") }
                            }
                            Text(
                                String.format(java.util.Locale.US, "말하기 속도: %.2fx", edgeSpeed),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Slider(
                                value = edgeSpeed,
                                onValueChange = {
                                    edgeSpeed = (Math.round(it * 20f) / 20f).coerceIn(0.75f, 1.35f)
                                },
                                onValueChangeFinished = {
                                    model.store.update { it.copy(edgeTtsSpeed = edgeSpeed) }
                                },
                                valueRange = 0.75f..1.35f,
                                steps = 11,
                            )
                            Text(
                                String.format(java.util.Locale.US, "음역대 (피치): %.2fx", edgePitch),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Slider(
                                value = edgePitch,
                                onValueChange = {
                                    edgePitch = (Math.round(it * 20f) / 20f).coerceIn(0.85f, 1.15f)
                                },
                                onValueChangeFinished = {
                                    model.store.update { it.copy(edgeTtsPitch = edgePitch) }
                                },
                                valueRange = 0.85f..1.15f,
                                steps = 5,
                            )
                        }
                    } else null,
                    if (config.tts == TtsPath.EDGE) row {
                        var edgeTrying by remember { mutableStateOf(false) }
                        var edgeProblem by remember { mutableStateOf<String?>(null) }
                        RowFrame(
                            stringResource(R.string.ai_tts_try),
                            onClick = if (!edgeTrying) ({
                                edgeProblem = null
                                edgeTrying = true
                                scope.launch {
                                    try {
                                        EdgeTtsClient.preview(
                                            voice = config.edgeTtsVoice.ifBlank { DEFAULT_EDGE_KOREAN_VOICE },
                                            text = KOREAN_PREVIEW_SAMPLE,
                                            speed = config.edgeTtsSpeed,
                                            pitch = config.edgeTtsPitch,
                                        )
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        edgeProblem = e.message ?: e.javaClass.simpleName
                                    } finally {
                                        edgeTrying = false
                                    }
                                }
                            }) else null,
                            sub = if (edgeTrying) stringResource(R.string.ai_tts_trying) else "앱 내장 Edge 신경망 보이스로 한국어 샘플 재생 (무료)",
                            problem = edgeProblem,
                            busy = edgeTrying,
                        )
                    } else null,
                    if (config.tts == TtsPath.CLOUD) row {
                        ValueRow(stringResource(R.string.ai_tts_url), config.ttsBaseUrl, onClick = { sheet = "tts_url" })
                    } else null,
                    if (config.tts == TtsPath.CLOUD) row {
                        val (sub, problem) = when (val c = ttsCheck) {
                            KeyCheck.None -> null to null
                            KeyCheck.Checking -> stringResource(R.string.ai_key_checking) to null
                            is KeyCheck.Works -> pluralStringResource(R.plurals.ai_key_works, c.models.size, c.models.size) to null
                            is KeyCheck.Refused -> null to stringResource(R.string.ai_key_refused, c.words)
                            is KeyCheck.Failed -> null to stringResource(R.string.ai_key_failed, c.words)
                        }
                        ValueRow(
                            stringResource(R.string.ai_tts_key),
                            masked(config.ttsApiKey) ?: stringResource(R.string.settings_not_set),
                            onClick = { sheet = "tts_key" }, sub = sub, problem = problem, busy = ttsCheck == KeyCheck.Checking,
                        )
                    } else null,
                    if (config.tts == TtsPath.CLOUD) row {
                        ValueRow(
                            stringResource(R.string.ai_tts_model),
                            modelWords(config.ttsModel).ifEmpty { stringResource(R.string.settings_not_set) },
                            onClick = { sheet = "tts_model" },
                        )
                    } else null,
                    if (config.tts == TtsPath.CLOUD) row {
                        val preset = koreanVoicePreset(config.ttsVoice)
                        val voiceValue = when {
                            preset != null -> preset.label
                            isCustomVoiceId(config.ttsVoice) -> "커스텀 (${config.ttsVoice})"
                            config.ttsVoice.isNotBlank() -> config.ttsVoice
                            else -> stringResource(R.string.ai_tts_voice_default)
                        }
                        ValueRow(
                            stringResource(R.string.ai_tts_voice),
                            voiceValue,
                            sub = preset?.tone ?: "한국어 프리셋 10종 · 항목별 미리듣기 · 선택형",
                            onClick = { sheet = "tts_voice" },
                        )
                    } else null,
                    if (config.tts == TtsPath.CLOUD) row {
                        // Korean sample sentence on the phone's speaker: no model and no glasses.
                        RowFrame(
                            stringResource(R.string.ai_tts_try),
                            onClick = if (!ttsTrying) ({
                                ttsProblem = null
                                ttsTrying = true
                                scope.launch {
                                    try {
                                        previewVoice(config, config.ttsVoice, KOREAN_PREVIEW_SAMPLE)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        ttsProblem = e.message ?: e.javaClass.simpleName
                                    } finally {
                                        ttsTrying = false
                                    }
                                }
                            }) else null,
                            sub = if (ttsTrying) stringResource(R.string.ai_tts_trying) else "현재 선택한 보이스로 한국어 샘플 재생",
                            problem = ttsProblem,
                            busy = ttsTrying,
                        )
                    } else null,
                    if (config.provider.audio) row {
                        val refused = config.audioInput && "${config.provider.name} ${config.answerModel}" in noAudio
                        VisorToggleRow(model.toggles.byId("audio_input")!!, problem = if (refused) stringResource(R.string.ai_audio_unavailable) else null)
                    } else null,
                    { VisorToggleRow(model.toggles.byId("vision")!!) },
                    if (config.vision) row { VisorToggleRow(model.toggles.byId("always_photo")!!) } else null,
                    if (config.vision) row { VisorToggleRow(model.toggles.byId("smart_frame_gating")!!) } else null,
                    if (config.vision && config.smartFrameGating) row {
                        val selectedDiff = listOf(5.0f, 8.5f, 14.0f).minByOrNull { kotlin.math.abs(it - config.smartFrameDiff) } ?: 8.5f
                        PillsRow(
                            stringResource(R.string.ai_smart_gating_sensitivity),
                            listOf(
                                5.0f to stringResource(R.string.ai_gating_sensitive),
                                8.5f to stringResource(R.string.ai_gating_balanced),
                                14.0f to stringResource(R.string.ai_gating_saving),
                            ),
                            selectedDiff,
                            onPick = { thr -> model.store.update { it.copy(smartFrameDiff = thr) } },
                        )
                    } else null,
                    if (partner || config.voicePhotos) row { VisorToggleRow(model.toggles.byId("voice_photos")!!) } else null,
                    if (config.provider.search != null) row {
                        val refused = config.webSearch && "${config.provider.name} ${config.answerModel}" in noSearch
                        VisorToggleRow(model.toggles.byId("web")!!, problem = if (refused) stringResource(R.string.ai_web_unavailable) else null)
                    } else null,
                    if (config.liveProvider?.name in setOf("GEMINI", "OPENAI", "GROK")) row {
                        VisorToggleRow(model.toggles.byId("live_web")!!)
                    } else null,
                    { VisorToggleRow(model.toggles.byId("quiet_actions")!!) },
                    {
                        PillsRow(
                            stringResource(R.string.ai_memory_window),
                            listOf(5, 10, 20, 30).map { it to stringResource(R.string.ai_minutes, it) },
                            config.memoryMinutes,
                            onPick = { m -> model.store.update { it.copy(memoryMinutes = m) } },
                        )
                    },
                    {
                        PillsRow(
                            stringResource(R.string.ai_answer_wait),
                            ANSWER_WAITS.map { it to stringResource(R.string.ai_seconds, it) },
                            config.answerWaitSeconds,
                            onPick = { s -> model.store.update { it.copy(answerWaitSeconds = s) } },
                        )
                    },
                    {
                        ValueRow(
                            stringResource(R.string.ai_instructions),
                            config.instructions.lineSequence().firstOrNull()?.takeIf { it.isNotBlank() } ?: stringResource(R.string.ai_instructions_none),
                            onClick = { sheet = "instructions" },
                        )
                    },
                    {
                        ToggleRow(
                            "진단 WAV 녹음 저장 (디버그 전용)",
                            config.diagWavEnabled,
                            { on -> model.store.update { it.copy(diagWavEnabled = on) } },
                        )
                    },
                )
            }
        }
        item(key = "places") {
            Column(Modifier.padding(top = 28.dp)) {
                Rows(
                    { NavRow(VisorIcons.Plug, stringResource(R.string.mcp_title), integrationsSummary(model.hub), onClick = { open(IntegrationsKey) }, onCard = true) },
                    { NavRow(VisorIcons.Memory, stringResource(R.string.meta_ai_memories), null, onClick = { open(MemoriesKey) }, onCard = true) },
                    { WakeWordRow(onClick = { open(WakeWordKey) }) },
                )
            }
        }
        item(key = "glasses") {
            Column {
                SectionLabel(stringResource(R.string.section_on_glasses))
                Rows(*Topic.META_AI.keys.filter { it in known }.map { key -> @Composable { GlassesRow(key) } }.toTypedArray())
            }
        }
        featureSection(Topic.META_AI, open)
    }

    when (sheet) {
        "provider" -> ChoiceSheet(
            stringResource(R.string.ai_provider),
            Provider.entries.map { Triple(it, providerName(it), providerDetail(it)) },
            config.provider,
            onPick = model.store::switchProvider,
            onDismiss = { sheet = null },
        )
        "key" -> TextSheet(
            providerName(config.provider) + " · " + stringResource(R.string.ai_key) + " ($tierLabel)",
            activeChatKey,
            onSave = { key ->
                val cleaned = key.trim()
                if (isFreeProfile) {
                    model.store.update { it.copy(freeApiKey = cleaned, backupApiKey = cleaned) }
                    ApiKeyFailover.syncConfig(config.copy(freeApiKey = cleaned, backupApiKey = cleaned))
                } else {
                    model.store.update { it.copy(apiKey = cleaned) }
                    ApiKeyFailover.retryPrimaryNow(config.copy(apiKey = cleaned))
                }
            },
            onDismiss = { sheet = null }, secret = true, keyboard = KeyboardType.Password,
            sub = config.provider.keys.takeIf { it.isNotEmpty() }?.let { stringResource(R.string.ai_key_where, Uri.parse(it).host.orEmpty()) },
            extra = { set ->
                ActionPill(stringResource(R.string.ai_paste), { paste(context)?.let { set(it.trim()) } }, quiet = true)
                if (config.provider.keys.isNotEmpty()) {
                    ActionPill(stringResource(R.string.ai_get_key), { openInBrowser(context, config.provider.keys) }, quiet = true)
                }
            },
        )
        "backup_key" -> TextSheet(
            providerName(config.provider) + " · 보조(무료) API 키", config.backupApiKey,
            onSave = { key ->
                val cleaned = key.trim()
                model.store.update { it.copy(backupApiKey = cleaned, freeApiKey = cleaned) }
                ApiKeyFailover.syncConfig(config.copy(backupApiKey = cleaned, freeApiKey = cleaned))
            },
            onDismiss = { sheet = null }, secret = true, keyboard = KeyboardType.Password,
            sub = "기본(유료) 키의 크레딧 소진(402)·한도 초과(429) 시 전환되며, 크레딧 복구 후 자동으로 유료 키를 우선 사용합니다.",
            extra = { set ->
                ActionPill(stringResource(R.string.ai_paste), { paste(context)?.let { set(it.trim()) } }, quiet = true)
                if (config.provider.keys.isNotEmpty()) {
                    ActionPill(stringResource(R.string.ai_get_key), { openInBrowser(context, config.provider.keys) }, quiet = true)
                }
            },
        )
        "key_retry_minutes" -> ChoiceSheet<Int>(
            "유료 키 재확인 주기",
            listOf(
                Triple<Int, String, String?>(5, "5분", "크레딧 복구를 빠르게 감지"),
                Triple<Int, String, String?>(15, "15분", "기본값 · 균형 잡힌 재확인"),
                Triple<Int, String, String?>(30, "30분", "불필요한 재시도 줄이기"),
                Triple<Int, String, String?>(60, "60분", "장기간 보조 키 유지"),
            ),
            config.keyRetryMinutes,
            onPick = { minutes ->
                model.store.update { it.copy(keyRetryMinutes = minutes) }
                sheet = null
            },
            onDismiss = { sheet = null },
            sub = "402(크레딧 소진) 이후 지정한 시간이 지나면 다음 요청 1건으로 유료 키 복구 여부를 확인합니다. 429(요청 한도)는 1분→2분→5분 간격으로 자동 재시도합니다.",
        )
        "chatgpt" -> VisorSheet({ sheet = null }) {
            SheetBody {
                SheetTitle(
                    when {
                        limited -> stringResource(R.string.ai_chatgpt_limit)
                        notShared -> stringResource(R.string.ai_chatgpt_not_shared)
                        else -> config.chatGpt
                    },
                    stringResource(
                        when {
                            limited -> R.string.ai_chatgpt_limit_text
                            notShared -> R.string.ai_chatgpt_not_eligible
                            else -> R.string.ai_chatgpt_using
                        },
                    ),
                )
            }
            SheetAnswers(
                stringResource(R.string.ai_chatgpt_manage), { openInBrowser(context, CHATGPT_USAGE) },
                stringResource(R.string.mcp_sign_out), {
                    sheet = null
                    model.chatGpt.signOut()
                },
            )
        }
        "plan_note" -> VisorSheet({ model.chatGpt.noteSeen(); sheet = null }) {
            SheetBody { SheetTitle(stringResource(R.string.ai_chatgpt_plan_title), stringResource(R.string.ai_chatgpt_plan_text)) }
            SheetAnswers(
                stringResource(R.string.ai_chatgpt_got_it), { model.chatGpt.noteSeen(); sheet = null },
                stringResource(R.string.ai_chatgpt_manage), { openInBrowser(context, CHATGPT_USAGE) },
            )
        }
        "url" -> TextSheet(
            stringResource(R.string.ai_base_url), config.baseUrl, onSave = { url -> model.store.update { it.copy(baseUrl = url.trim()) } },
            onDismiss = { sheet = null }, keyboard = KeyboardType.Uri, valid = ::isWebAddress,
        )
        "instructions" -> TextSheet(
            stringResource(R.string.ai_instructions), config.instructions, onSave = { text -> model.store.update { it.copy(instructions = text) } },
            onDismiss = { sheet = null }, singleLine = false,
        )
        "speech" -> ChoiceSheet(
            stringResource(R.string.ai_speech_language),
            listOf(Triple("", stringResource(R.string.ai_speech_language_glasses), null)) + SPEECH_LANGUAGES.map { Triple(it, languageName(it), null) },
            config.speechLanguage,
            onPick = { tag -> model.store.update { it.copy(speechLanguage = tag) } },
            onDismiss = { sheet = null },
        )
        "tts_url" -> TextSheet(
            stringResource(R.string.ai_tts_url), config.ttsBaseUrl, onSave = { url -> model.store.update { it.copy(ttsBaseUrl = url.trim()) } },
            onDismiss = { sheet = null }, keyboard = KeyboardType.Uri, valid = ::isWebAddress,
        )
        "tts_key" -> TextSheet(
            stringResource(R.string.ai_tts_key), config.ttsApiKey, onSave = { key -> model.store.update { it.copy(ttsApiKey = key.trim()) } },
            onDismiss = { sheet = null }, secret = true, keyboard = KeyboardType.Password,
            extra = { set -> ActionPill(stringResource(R.string.ai_paste), { paste(context)?.let { set(it.trim()) } }, quiet = true) },
        )
        "phrase_url" -> TextSheet(
            stringResource(R.string.ai_phrase_url), config.phraseBaseUrl,
            onSave = { url -> model.store.update { it.copy(phraseBaseUrl = url.trim()) } },
            onDismiss = { sheet = null }, keyboard = KeyboardType.Uri, valid = { it.isBlank() || isWebAddress(it) },
        )
        "phrase_key" -> TextSheet(
            stringResource(R.string.ai_phrase_key), config.phraseApiKey, onSave = { key -> model.store.update { it.copy(phraseApiKey = key.trim()) } },
            onDismiss = { sheet = null }, secret = true, keyboard = KeyboardType.Password,
            extra = { set -> ActionPill(stringResource(R.string.ai_paste), { paste(context)?.let { set(it.trim()) } }, quiet = true) },
        )
        "kakao_nav_key" -> TextSheet(
            "국내 네비 카카오 REST API 키", config.kakaoRestApiKey,
            onSave = { key -> model.store.update { it.copy(kakaoRestApiKey = key.trim()) } },
            onDismiss = { sheet = null }, secret = true, keyboard = KeyboardType.Password,
            extra = { set -> ActionPill(stringResource(R.string.ai_paste), { paste(context)?.let { set(it.trim()) } }, quiet = true) },
        )
        "google_maps_key" -> TextSheet(
            "해외 네비 Google Maps API 키", config.googleMapsApiKey,
            onSave = { key -> model.store.update { it.copy(googleMapsApiKey = key.trim()) } },
            onDismiss = { sheet = null }, secret = true, keyboard = KeyboardType.Password,
            extra = { set -> ActionPill(stringResource(R.string.ai_paste), { paste(context)?.let { set(it.trim()) } }, quiet = true) },
        )
        "phrase_model" -> ModelSheet(
            title = stringResource(R.string.ai_model),
            check = phraseCheck,
            current = config.phraseModel,
            emptyLabel = null,
            onPick = { id -> model.store.update { it.copy(phraseModel = id) } },
            onDismiss = { sheet = null },
        )
        "tts_model" -> ModelSheet(
            title = stringResource(R.string.ai_tts_model),
            check = geminiTtsModelCheck(ttsCheck, config.ttsBaseUrl, config.provider, remoteCatalog),
            current = config.ttsModel,
            emptyLabel = null,
            onPick = { id -> model.store.update { it.copy(ttsModel = id) } },
            onDismiss = { sheet = null },
            footer = geminiTtsNotice(ttsCheck, config.ttsBaseUrl, config.provider, remoteCatalog),
        )
        "tts_voice" -> VoiceSheet(
            config = config,
            onPick = { name -> model.store.update { it.copy(ttsVoice = name) } },
            onDismiss = { sheet = null },
        )
        "local_tts_models" -> LocalTtsModelsSheet(
            context = context,
            selectedModelId = config.localTtsModel,
            onSelectModel = { id ->
                model.store.update { it.copy(tts = TtsPath.LOCAL, localTtsModel = id, localTtsVoice = "0") }
            },
            onDeletedActive = { fallbackId ->
                model.store.update { it.copy(localTtsModel = fallbackId, localTtsVoice = "0") }
            },
            onDismiss = { sheet = null },
        )
        "local_tts_voice" -> LocalTtsVoiceSheet(
            context = context,
            config = config,
            onPick = { packId, voiceId ->
                model.store.update { it.copy(localTtsModel = packId, localTtsVoice = voiceId) }
            },
            onOpenModels = { sheet = "local_tts_models" },
            onDismiss = { sheet = null },
        )
        "phone_tts_voice" -> PhoneTtsVoiceSheet(
            context = context,
            config = config,
            onPick = { enginePkg, voiceName ->
                model.store.update { it.copy(phoneTtsEngine = enginePkg, phoneTtsVoice = voiceName) }
            },
            onDismiss = { sheet = null },
        )
        "edge_tts_voice" -> EdgeTtsVoiceSheet(
            config = config,
            onPick = { voiceId ->
                model.store.update { it.copy(edgeTtsVoice = voiceId) }
            },
            onDismiss = { sheet = null },
        )
        "model", "lines" -> {
            val lines = sheet == "lines"
            ModelSheet(
                title = stringResource(if (lines) R.string.ai_lines_model else R.string.ai_model) + " ($tierLabel)",
                check = geminiChatModelCheck(check, config.provider, isFreeProfile, linesOnly = lines, catalog = remoteCatalog),
                current = (if (lines) activeChatLinesModel else activeChatModel).removePrefix("models/"),
                emptyLabel = if (lines) stringResource(R.string.ai_same_model)
                    else config.provider.defaultModel.takeIf { it.isNotEmpty() }?.let { stringResource(R.string.ai_default_model, modelWords(it)) },
                onPick = { id ->
                    model.store.update {
                        if (isFreeProfile) {
                            if (lines) it.copy(freeLinesModel = id) else it.copy(freeModel = id)
                        } else {
                            if (lines) it.copy(linesModel = id) else it.copy(model = id)
                        }
                    }
                },
                onDismiss = { sheet = null },
                footer = if (config.provider == Provider.GEMINI) geminiChatNotice(isFreeProfile, linesOnly = lines, catalog = remoteCatalog) else null,
            )
        }
        "free_url" -> TextSheet(
            "모델 (무료) · " + stringResource(R.string.ai_base_url),
            activeChatBaseUrl,
            onSave = { url -> model.store.update { it.copy(freeBaseUrl = url.trim()) } },
            onDismiss = { sheet = null }, keyboard = KeyboardType.Uri, valid = ::isWebAddress,
        )
        "live_provider" -> ChoiceSheet<Provider?>(
            "Live ($tierLabel) · " + stringResource(R.string.ai_provider),
            listOf(Triple<Provider?, String, String?>(null, stringResource(R.string.ai_same_model), stringResource(R.string.ai_live_same_sub))) +
                Provider.liveProviders.map { p ->
                    val detail = if (p == Provider.OPENAI_COMPATIBLE) stringResource(R.string.ai_openai_compatible) else stringResource(R.string.ai_live_audio_sub)
                    Triple(p as Provider?, providerName(p), detail)
                },
            activeLiveProvider,
            onPick = { p ->
                if (isFreeProfile) model.store.switchFreeLiveProvider(p)
                else model.store.switchLiveProvider(p)
            },
            onDismiss = { sheet = null },
        )
        "live_url" -> TextSheet(
            "Live ($tierLabel) · " + stringResource(R.string.ai_base_url),
            activeLiveBaseUrl,
            onSave = { url ->
                val u = url.trim()
                model.store.update { if (isFreeProfile) it.copy(freeLiveBaseUrl = u) else it.copy(liveBaseUrl = u) }
            },
            onDismiss = { sheet = null }, keyboard = KeyboardType.Uri, valid = ::isWebAddress,
        )
        "live_key" -> {
            val liveProvider = activeLiveProvider
            if (liveProvider != null) {
                TextSheet(
                    "Live ($tierLabel) · " + providerName(liveProvider) + " · " + stringResource(R.string.ai_key),
                    activeLiveApiKey,
                    onSave = { key ->
                        val k = key.trim()
                        model.store.update { if (isFreeProfile) it.copy(freeLiveApiKey = k) else it.copy(liveApiKey = k) }
                    },
                    onDismiss = { sheet = null }, secret = true, keyboard = KeyboardType.Password,
                    sub = liveProvider.keys.takeIf { it.isNotEmpty() }?.let { stringResource(R.string.ai_key_where, Uri.parse(it).host.orEmpty()) },
                    extra = { set ->
                        ActionPill(stringResource(R.string.ai_paste), { paste(context)?.let { set(it.trim()) } }, quiet = true)
                        if (liveProvider.keys.isNotEmpty()) {
                            ActionPill(stringResource(R.string.ai_get_key), { openInBrowser(context, liveProvider.keys) }, quiet = true)
                        }
                    },
                )
            }
        }
        "live_model" -> {
            val liveProvider = activeLiveProvider
            if (liveProvider != null) {
                val livePickerCtx = LocalContext.current
                val livePickerAudioOnly = remember(livePickerCtx, sheet) { readAudioOnlyLiveModels(livePickerCtx) }
                ModelSheet(
                    title = "Live ($tierLabel) · " + stringResource(R.string.ai_model),
                    check = liveModelCheck(
                        if (activeLiveSameProvider && activeLiveApiKey.isBlank()) check else liveCheck,
                        liveProvider,
                        isFreeProfile,
                        false,
                        extraAudioOnly = livePickerAudioOnly,
                        catalog = remoteCatalog,
                    ),
                    current = activeLiveModel.removePrefix("models/"),
                    emptyLabel = liveProvider.liveDefaultModel.takeIf { it.isNotEmpty() }?.let { stringResource(R.string.ai_default_model, it) },
                    onPick = { id ->
                        val m = id.removePrefix("models/")
                        model.store.update { if (isFreeProfile) it.copy(freeLiveModel = m) else it.copy(liveModel = m) }
                    },
                    onDismiss = { sheet = null },
                    footer = if (liveProvider == Provider.GEMINI) geminiLiveNotice(isFreeProfile, translateOnly = false, catalog = remoteCatalog) else null,
                )
            }
        }
        "live_voice" -> {
            val liveProvider = activeLiveProvider
            if (liveProvider != null) {
                val sheetCfg = if (isFreeProfile) {
                    config.copy(
                        liveProvider = liveProvider,
                        liveApiKey = activeLiveApiKey,
                        liveBaseUrl = activeLiveBaseUrl,
                        liveModel = activeLiveModel,
                        liveVoice = activeLiveVoice,
                    )
                } else config
                val liveSheetCtx = androidx.compose.ui.platform.LocalContext.current
                val liveSheetAudioOnly = remember(liveSheetCtx, sheet) { readAudioOnlyLiveModels(liveSheetCtx) }
                LiveVoiceSheet(
                    config = sheetCfg,
                    provider = liveProvider,
                    extraAudioOnly = liveSheetAudioOnly,
                    onPick = { name ->
                        model.store.update { if (isFreeProfile) it.copy(freeLiveVoice = name) else it.copy(liveVoice = name) }
                    },
                    onDismiss = { sheet = null },
                )
            }
        }
        "translate_provider" -> ChoiceSheet<Provider?>(
            "번역 모델 ($tierLabel) · " + stringResource(R.string.ai_provider),
            listOf(Triple<Provider?, String, String?>(null, stringResource(R.string.ai_same_model), "Live/일반 설정을 그대로 따라갑니다")) +
                Provider.liveProviders.map { p ->
                    val detail = if (p == Provider.OPENAI_COMPATIBLE) stringResource(R.string.ai_openai_compatible) else stringResource(R.string.ai_live_audio_sub)
                    Triple(p as Provider?, providerName(p), detail)
                },
            activeTranslateProvider,
            onPick = { p ->
                model.store.update {
                    if (isFreeProfile) it.copy(freeTranslateProvider = p) else it.copy(translateProvider = p)
                }
            },
            onDismiss = { sheet = null },
        )
        "translate_url" -> TextSheet(
            "번역 모델 ($tierLabel) · " + stringResource(R.string.ai_base_url),
            activeTranslateBaseUrl,
            onSave = { url ->
                val u = url.trim()
                model.store.update { if (isFreeProfile) it.copy(freeTranslateBaseUrl = u) else it.copy(translateBaseUrl = u) }
            },
            onDismiss = { sheet = null }, keyboard = KeyboardType.Uri, valid = ::isWebAddress,
        )
        "translate_key" -> {
            val trProvider = activeTranslateProvider
            if (trProvider != null) {
                TextSheet(
                    "번역 모델 ($tierLabel) · " + providerName(trProvider) + " · " + stringResource(R.string.ai_key),
                    activeTranslateApiKey,
                    onSave = { key ->
                        val k = key.trim()
                        model.store.update { if (isFreeProfile) it.copy(freeTranslateApiKey = k) else it.copy(translateApiKey = k) }
                    },
                    onDismiss = { sheet = null }, secret = true, keyboard = KeyboardType.Password,
                    sub = trProvider.keys.takeIf { it.isNotEmpty() }?.let { stringResource(R.string.ai_key_where, Uri.parse(it).host.orEmpty()) },
                    extra = { set ->
                        ActionPill(stringResource(R.string.ai_paste), { paste(context)?.let { set(it.trim()) } }, quiet = true)
                        if (trProvider.keys.isNotEmpty()) {
                            ActionPill(stringResource(R.string.ai_get_key), { openInBrowser(context, trProvider.keys) }, quiet = true)
                        }
                    },
                )
            }
        }
        "translate_model" -> {
            val trProvider = activeTranslateProvider
            if (trProvider != null) {
                val trCheck = when {
                    activeTranslateApiKey.isNotBlank() ||
                        (trProvider == Provider.OPENAI_COMPATIBLE && activeTranslateBaseUrl.isNotBlank()) -> translateCheck
                    trProvider == activeLiveProvider && !(activeLiveSameProvider && activeLiveApiKey.isBlank()) -> liveCheck
                    trProvider == config.provider -> check
                    else -> translateCheck
                }
                ModelSheet(
                    title = "번역 모델 ($tierLabel) · " + stringResource(R.string.ai_model),
                    check = liveModelCheck(
                        trCheck,
                        trProvider,
                        isFreeProfile,
                        true,
                        catalog = remoteCatalog,
                    ),
                    current = activeTranslateModel.removePrefix("models/"),
                    emptyLabel = (if (trProvider == Provider.GEMINI) "gemini-4-live-translate" else trProvider.liveDefaultModel).takeIf { it.isNotEmpty() }?.let { stringResource(R.string.ai_default_model, it) },
                    onPick = { id ->
                        val m = id.removePrefix("models/")
                        model.store.update { if (isFreeProfile) it.copy(freeTranslateModel = m) else it.copy(translateModel = m) }
                    },
                    onDismiss = { sheet = null },
                    footer = if (trProvider == Provider.GEMINI) geminiLiveNotice(isFreeProfile, translateOnly = true, catalog = remoteCatalog) else null,
                )
            }
        }
        "translate_voice" -> {
            val trProvider = activeTranslateProvider
            if (trProvider != null) {
                val trCfg = config.copy(
                    liveProvider = trProvider,
                    liveApiKey = activeTranslateApiKey.ifBlank { activeLiveApiKey.ifBlank { activeChatKey } },
                    liveBaseUrl = activeTranslateBaseUrl,
                    liveModel = activeTranslateModel,
                    liveVoice = activeTranslateVoice,
                )
                val trSheetCtx = androidx.compose.ui.platform.LocalContext.current
                val trSheetAudioOnly = remember(trSheetCtx, sheet) { readAudioOnlyLiveModels(trSheetCtx) }
                LiveVoiceSheet(
                    config = trCfg,
                    provider = trProvider,
                    isTranslate = true,
                    extraAudioOnly = trSheetAudioOnly,
                    onPick = { name ->
                        model.store.update { if (isFreeProfile) it.copy(freeTranslateVoice = name) else it.copy(translateVoice = name) }
                    },
                    onDismiss = { sheet = null },
                )
            }
        }
        "translate_source_lang" -> {
            TranslateLangSheet(
                title = "통역 출발 언어",
                options = TRANSLATE_SOURCE_OPTIONS,
                current = config.translateSourceLang,
                onPick = { code ->
                    model.store.update { it.copy(translateSourceLang = code) }
                    if (code != "auto") {
                        com.macedonga.visor.core.assistant.SpeechModels.prepare(context, java.util.Locale.forLanguageTag(code)) {}
                    }
                },
                onDismiss = { sheet = null },
            )
        }
        "translate_target_lang" -> {
            TranslateLangSheet(
                title = "통역 도착 언어",
                options = TRANSLATE_TARGET_OPTIONS,
                current = config.translateTargetLang,
                onPick = { code -> model.store.update { it.copy(translateTargetLang = code) } },
                onDismiss = { sheet = null },
            )
        }
    }
}

private val TRANSLATE_SOURCE_OPTIONS = listOf(
    "auto" to "자동 감지",
    "ja-JP" to "일본어 (ja-JP)",
    "en-US" to "영어 (en-US)",
    "zh-CN" to "중국어 (zh-CN)",
    "es-ES" to "스페인어 (es-ES)",
    "fr-FR" to "프랑스어 (fr-FR)",
    "de-DE" to "독일어 (de-DE)",
    "vi-VN" to "베트남어 (vi-VN)",
    "th-TH" to "태국어 (th-TH)",
)

private val TRANSLATE_TARGET_OPTIONS = listOf(
    "ko-KR" to "한국어 (ko-KR)",
    "en-US" to "영어 (en-US)",
    "ja-JP" to "일본어 (ja-JP)",
    "zh-CN" to "중국어 (zh-CN)",
)

private fun translateLangLabel(code: String): String =
    TRANSLATE_SOURCE_OPTIONS.firstOrNull { it.first.equals(code, ignoreCase = true) }?.second
        ?: TRANSLATE_TARGET_OPTIONS.firstOrNull { it.first.equals(code, ignoreCase = true) }?.second
        ?: code.ifBlank { "자동 감지" }

@Composable
private fun TranslateLangSheet(
    title: String,
    options: List<Pair<String, String>>,
    current: String,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    VisorSheet(onDismiss) {
        SheetTitle(title)
        LazyColumn(Modifier.heightIn(max = 520.dp)) {
            items(options.size) { i ->
                val (code, label) = options[i]
                ModelRow(label, code.takeIf { it != "auto" }, current.equals(code, ignoreCase = true)) {
                    onPick(code)
                    onDismiss()
                }
            }
        }
    }
}

private data class CatalogEntry(
    val id: String,
    val label: String,
    val labelAfter2027: String = "",
)

private fun CatalogEntry.displayName(): String =
    if (isGeminiPromoEnded() && labelAfter2027.isNotBlank()) labelAfter2027 else label

private data class ModelCatalogData(
    val excludedAll: Set<String>,
    val excludedFree: Set<String>,
    val commonExclude: List<String>,
    val chatExclude: List<String>,
    val liveInclude: List<String>,
    val liveExclude: List<String>,
    val translateInclude: List<String>,
    val translateExclude: List<String>,
    val ttsInclude: List<String>,
    val chatFree: List<CatalogEntry>,
    val chatPaid: List<CatalogEntry>,
    val chatNoticeFree: String,
    val chatNoticePaid: String,
    val linesFree: List<CatalogEntry>,
    val linesPaid: List<CatalogEntry>,
    val linesNoticeFree: String,
    val linesNoticePaid: String,
    val liveFree: List<CatalogEntry>,
    val livePaid: List<CatalogEntry>,
    val liveNoticeFree: String,
    val liveNoticePaid: String,
    val liveAudioOnlyIds: Set<String>,
    val liveAudioOnlyKeywords: List<String>,
    val audioOnlyTag: String,
    val translateItems: List<CatalogEntry>,
    val translateNotice: String,
    val ttsItems: List<CatalogEntry>,
    val ttsNotice: String,
)

private fun parseCatalogEntries(arr: org.json.JSONArray?): List<CatalogEntry> {
    if (arr == null) return emptyList()
    val out = ArrayList<CatalogEntry>()
    for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        val id = obj.optString("id").trim().removePrefix("models/")
        if (id.isEmpty()) continue
        val label = obj.optString("label").trim().ifBlank { id }
        val after = obj.optString("label_after_2027").trim()
        out += CatalogEntry(id, label, after)
    }
    return out
}

private fun parseJsonStringList(arr: org.json.JSONArray?): List<String> {
    if (arr == null) return emptyList()
    val out = ArrayList<String>()
    for (i in 0 until arr.length()) {
        val v = arr.optString(i).trim().lowercase(java.util.Locale.US)
        if (v.isNotEmpty()) out += v
    }
    return out
}

private fun parseModelCatalogJson(raw: String): ModelCatalogData? = runCatching {
    val root = org.json.JSONObject(raw)
    val obj = root.optJSONObject("catalog") ?: root
    if (obj.length() == 0) return@runCatching null
    val filters = obj.optJSONObject("filters")
    val chat = obj.optJSONObject("chat")
    val lines = obj.optJSONObject("lines")
    val live = obj.optJSONObject("live")
    val tr = obj.optJSONObject("translate")
    val ttsObj = obj.optJSONObject("tts")
    val ttsItems = parseCatalogEntries(ttsObj?.optJSONArray("items") ?: obj.optJSONArray("tts"))
    val translateItems = parseCatalogEntries(tr?.optJSONArray("items") ?: live?.optJSONArray("translate"))
    val translateNotice = tr?.optString("notice").orEmpty().ifBlank { live?.optString("notice_translate").orEmpty() }
    ModelCatalogData(
        excludedAll = parseJsonStringList(obj.optJSONArray("excluded_all")).toSet(),
        excludedFree = parseJsonStringList(obj.optJSONArray("excluded_free")).toSet(),
        commonExclude = parseJsonStringList(filters?.optJSONArray("common_exclude")),
        chatExclude = parseJsonStringList(filters?.optJSONArray("chat_exclude")),
        liveInclude = parseJsonStringList(filters?.optJSONArray("live_include")),
        liveExclude = parseJsonStringList(filters?.optJSONArray("live_exclude")),
        translateInclude = parseJsonStringList(filters?.optJSONArray("translate_include")),
        translateExclude = parseJsonStringList(filters?.optJSONArray("translate_exclude")),
        ttsInclude = parseJsonStringList(filters?.optJSONArray("tts_include")),
        chatFree = parseCatalogEntries(chat?.optJSONArray("free")),
        chatPaid = parseCatalogEntries(chat?.optJSONArray("paid")),
        chatNoticeFree = chat?.optString("notice_free").orEmpty(),
        chatNoticePaid = chat?.optString("notice_paid").orEmpty(),
        linesFree = parseCatalogEntries(lines?.optJSONArray("free")),
        linesPaid = parseCatalogEntries(lines?.optJSONArray("paid")),
        linesNoticeFree = lines?.optString("notice_free").orEmpty(),
        linesNoticePaid = lines?.optString("notice_paid").orEmpty(),
        liveFree = parseCatalogEntries(live?.optJSONArray("free")),
        livePaid = parseCatalogEntries(live?.optJSONArray("paid")),
        liveNoticeFree = live?.optString("notice_free").orEmpty(),
        liveNoticePaid = live?.optString("notice_paid").orEmpty(),
        liveAudioOnlyIds = parseJsonStringList(live?.optJSONArray("audio_only_ids")).toSet(),
        liveAudioOnlyKeywords = parseJsonStringList(live?.optJSONArray("audio_only_keywords")),
        audioOnlyTag = live?.optString("audio_only_tag").orEmpty(),
        translateItems = translateItems,
        translateNotice = translateNotice,
        ttsItems = ttsItems,
        ttsNotice = ttsObj?.optString("notice").orEmpty(),
    )
}.getOrNull()

private fun loadCachedModelCatalog(context: android.content.Context): ModelCatalogData? {
    val raw = context.getSharedPreferences("visor_model_catalog_cache", android.content.Context.MODE_PRIVATE)
        .getString("json", "").orEmpty()
    return if (raw.isBlank()) null else parseModelCatalogJson(raw)
}

private suspend fun fetchModelCatalogIfNeeded(
    context: android.content.Context,
    panelBase: String,
): ModelCatalogData? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
    val base = panelBase.trim().trimEnd('/')
    if (base.isEmpty()) return@withContext null
    val prefs = context.getSharedPreferences("visor_model_catalog_cache", android.content.Context.MODE_PRIVATE)
    val now = System.currentTimeMillis()
    val lastAt = prefs.getLong("fetched_at", 0L)
    if (now - lastAt in 0..60_000L && !prefs.getString("json", "").isNullOrBlank()) {
        return@withContext null
    }
    runCatching {
        val conn = (java.net.URL("$base/api/client/model_catalog").openConnection() as java.net.HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 2500
            readTimeout = 2500
            setRequestProperty("Accept", "application/json")
        }
        try {
            if (conn.responseCode !in 200..299) return@runCatching null
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val parsed = parseModelCatalogJson(body) ?: return@runCatching null
            prefs.edit().putString("json", body).putLong("fetched_at", now).apply()
            parsed
        } finally {
            conn.disconnect()
        }
    }.getOrNull()
}

private val GEMINI_SHUTDOWN_CHAT_IDS = setOf(
    "gemini-2.0-flash",
    "gemini-2.0-flash-lite",
    "gemini-2.5-flash-lite-preview-09-2025",
    "gemini-2.5-computer-use-preview-10-2025",
    "gemini-3.1-flash-lite-preview",
    "gemini-3-pro-preview",
    "deep-research-pro-preview-12-2025",
    "gemini-4-argon",
    "gemini-flash-latest",
    "gemini-flash-lite-latest",
    "gemini-pro-latest",
    "gemini-3.1-pro-preview-customtools",
)

private val GEMINI_PAID_ONLY_CHAT_IDS = setOf(
    "gemini-3.1-pro-preview",
    "gemini-3.1-pro-preview-customtools",
    "gemini-4-neon",
    "gemini-4-carbon",
    "gemini-4-argon",
    "gemini-pro-latest",
    "gemini-helium",
)

private val GEMINI_COMMON_NON_MODEL_KEYS = listOf(
    "image", "banana", "imagen", "veo", "genie", "lyria", "omni",
    "transcribe", "embedding", "whisper", "aqa", "computer-use",
    "deep-research", "antigravity", "robotics",
)

private val GEMINI_NON_CHAT_KEYS = listOf(
    "tts", "live", "realtime", "native-audio", "audio-preview", "translate", "duplex",
)

private const val DEFAULT_AUDIO_ONLY_TAG = "오디오 전용"

private fun isGeminiPromoEnded(): Boolean =
    java.time.LocalDate.now(java.time.ZoneOffset.UTC) >= java.time.LocalDate.of(2027, 1, 1)

private fun isExcludedGeminiChat(
    rawId: String,
    isFreeProfile: Boolean,
    catalog: ModelCatalogData? = null,
): Boolean {
    val id = rawId.removePrefix("models/").trim().lowercase(java.util.Locale.US)
    if (id in GEMINI_SHUTDOWN_CHAT_IDS) return true
    if (catalog != null && id in catalog.excludedAll) return true
    if (id.startsWith("gemini-1.") || id.startsWith("gemini-2.0")) return true
    val commonEx = catalog?.commonExclude?.takeIf { it.isNotEmpty() } ?: GEMINI_COMMON_NON_MODEL_KEYS
    val chatEx = catalog?.chatExclude?.takeIf { it.isNotEmpty() } ?: GEMINI_NON_CHAT_KEYS
    if (commonEx.any { it in id } || chatEx.any { it in id }) return true
    if (isFreeProfile) {
        if (id in GEMINI_PAID_ONLY_CHAT_IDS) return true
        if (catalog != null && id in catalog.excludedFree) return true
    }
    return false
}

private fun isExcludedGeminiLive(
    rawId: String,
    isFreeProfile: Boolean = false,
    catalog: ModelCatalogData? = null,
): Boolean {
    val id = rawId.removePrefix("models/").trim().lowercase(java.util.Locale.US)
    val liveInc = catalog?.liveInclude?.takeIf { it.isNotEmpty() } ?: listOf("live", "realtime", "native-audio", "duplex")
    val liveEx = catalog?.liveExclude?.takeIf { it.isNotEmpty() } ?: listOf("translate", "tts")
    val commonEx = catalog?.commonExclude?.takeIf { it.isNotEmpty() } ?: GEMINI_COMMON_NON_MODEL_KEYS
    if (liveInc.none { it in id }) return true
    if (commonEx.any { it in id } || liveEx.any { it in id }) return true
    if (id == "gemini-2.5-flash-native-audio-latest") return true
    if (catalog != null && id in catalog.excludedAll) return true
    if (isFreeProfile && catalog != null && id in catalog.excludedFree) return true
    return false
}

private fun isExcludedGeminiTranslate(
    rawId: String,
    catalog: ModelCatalogData? = null,
): Boolean {
    val id = rawId.removePrefix("models/").trim().lowercase(java.util.Locale.US)
    val trInc = catalog?.translateInclude?.takeIf { it.isNotEmpty() } ?: listOf("translate")
    val trEx = catalog?.translateExclude?.takeIf { it.isNotEmpty() } ?: listOf("tts")
    val commonEx = catalog?.commonExclude?.takeIf { it.isNotEmpty() } ?: GEMINI_COMMON_NON_MODEL_KEYS
    if (trInc.none { it in id }) return true
    if (commonEx.any { it in id } || trEx.any { it in id }) return true
    if (catalog != null && id in catalog.excludedAll) return true
    return false
}

private fun isGeminiTtsId(
    rawId: String,
    catalog: ModelCatalogData? = null,
): Boolean {
    val id = rawId.removePrefix("models/").trim().lowercase(java.util.Locale.US)
    val ttsInc = catalog?.ttsInclude?.takeIf { it.isNotEmpty() } ?: listOf("tts")
    return "gemini" in id && ttsInc.any { it in id } && (catalog == null || id !in catalog.excludedAll)
}

private fun isAudioOnlyLiveByRule(
    rawId: String,
    extraAudioOnly: Set<String>,
    catalog: ModelCatalogData?,
): Boolean {
    val norm = rawId.removePrefix("models/").trim().lowercase(java.util.Locale.US)
    if (com.macedonga.visor.core.assistant.isAudioOnlyGeminiLiveModel(norm, extraAudioOnly)) return true
    if (catalog != null) {
        if (norm in catalog.liveAudioOnlyIds) return true
        if (catalog.liveAudioOnlyKeywords.any { it.isNotEmpty() && it in norm }) return true
    }
    return false
}

private fun formatLiveModelName(
    id: String,
    baseName: String,
    extraAudioOnly: Set<String>,
    catalog: ModelCatalogData?,
): String {
    if (!isAudioOnlyLiveByRule(id, extraAudioOnly, catalog)) return baseName
    val tag = catalog?.audioOnlyTag?.takeIf { it.isNotBlank() } ?: DEFAULT_AUDIO_ONLY_TAG
    return if (tag in baseName) baseName else "$baseName · $tag"
}

private fun geminiChatModels(
    isFreeProfile: Boolean,
    linesOnly: Boolean = false,
    catalog: ModelCatalogData? = null,
): List<ModelInfo> {
    val fromCat = when {
        linesOnly && isFreeProfile -> catalog?.linesFree
        linesOnly -> catalog?.linesPaid
        isFreeProfile -> catalog?.chatFree
        else -> catalog?.chatPaid
    }
    if (!fromCat.isNullOrEmpty()) {
        return fromCat.map { ModelInfo(it.id, it.displayName(), 0L) }
    }
    val fp = if (isGeminiPromoEnded()) "\$1.50/\$7.50" else "\$0.75/\$3.75"
    return when {
        linesOnly && isFreeProfile -> listOf(
            ModelInfo("gemini-3.5-flash-lite", "3.5 Flash-Lite (\$0/\$0)", 0L),
            ModelInfo("gemini-3.1-flash-lite", "3.1 Flash-Lite (\$0/\$0)", 0L),
            ModelInfo("gemini-3.8-flash", "3.8 Flash (\$0/\$0)", 0L),
            ModelInfo("gemini-3.6-flash", "3.6 Flash (\$0/\$0)", 0L),
        )
        linesOnly -> listOf(
            ModelInfo("gemini-3.5-flash-lite", "3.5 Flash-Lite (\$0.30/\$2.50)", 0L),
            ModelInfo("gemini-3.1-flash-lite", "3.1 Flash-Lite (\$0.25/\$1.50)", 0L),
            ModelInfo("gemini-3.8-flash", "3.8 Flash ($fp)", 0L),
            ModelInfo("gemini-3.6-flash", "3.6 Flash ($fp)", 0L),
        )
        isFreeProfile -> listOf(
            ModelInfo("gemini-3.5-flash-lite", "3.5 Flash-Lite (\$0/\$0)", 0L),
            ModelInfo("gemini-3.1-flash-lite", "3.1 Flash-Lite (\$0/\$0)", 0L),
            ModelInfo("gemini-3.8-flash", "3.8 Flash (\$0/\$0)", 0L),
            ModelInfo("gemini-3.6-flash", "3.6 Flash (\$0/\$0)", 0L),
            ModelInfo("gemini-4-hydrogen", "4 Hydrogen (\$0/\$0)", 0L),
        )
        else -> listOf(
            ModelInfo("gemini-3.5-flash-lite", "3.5 Flash-Lite (\$0.30/\$2.50)", 0L),
            ModelInfo("gemini-3.1-flash-lite", "3.1 Flash-Lite (\$0.25/\$1.50)", 0L),
            ModelInfo("gemini-3.8-flash", "3.8 Flash ($fp)", 0L),
            ModelInfo("gemini-3.6-flash", "3.6 Flash ($fp)", 0L),
            ModelInfo("gemini-4-hydrogen", "4 Hydrogen (\$1.50/\$7.50)", 0L),
            ModelInfo("gemini-helium", "Helium (\$1.50/\$7.50)", 0L),
            ModelInfo("gemini-4-neon", "4 Neon (\$3.00/\$15.00)", 0L),
            ModelInfo("gemini-4-carbon", "4 Carbon (\$4.00/\$20.00)", 0L),
            ModelInfo("gemini-3.1-pro-preview", "3.1 Pro (\$2.00/\$12.00)", 0L),
        )
    }
}

private fun geminiLiveModels(
    isFreeProfile: Boolean,
    translateOnly: Boolean,
    extraAudioOnly: Set<String> = emptySet(),
    catalog: ModelCatalogData? = null,
): List<ModelInfo> {
    if (translateOnly) {
        val trCat = catalog?.translateItems
        if (!trCat.isNullOrEmpty()) {
            return trCat.map { ModelInfo(it.id, it.displayName(), 0L) }
        }
        return listOf(
            ModelInfo("gemini-4-live-translate", "4 Live Translate (\$3.50/\$21.00)", 0L),
        )
    }
    val rawList = (if (isFreeProfile) catalog?.liveFree else catalog?.livePaid)
        ?.takeIf { it.isNotEmpty() }
        ?.map { ModelInfo(it.id, it.displayName(), 0L) }
        ?: if (isFreeProfile) {
            listOf(
                ModelInfo("gemini-live-1", "Live 1 (\$0/\$0)", 0L),
                ModelInfo("gemini-4-live", "4 Live (\$0/\$0)", 0L),
                ModelInfo("gemini-3.1-flash-live-preview", "3.1 Flash Live (\$0/\$0)", 0L),
            )
        } else {
            listOf(
                ModelInfo("gemini-live-1", "Live 1 (\$0.75/\$3.00)", 0L),
                ModelInfo("gemini-4-live", "4 Live (\$0.75/\$3.00)", 0L),
                ModelInfo("gemini-3.8-live", "3.8 Live (\$0.75/\$3.00)", 0L),
                ModelInfo("gemini-live-duplex-1", "Live Duplex 1 (\$0.09/분)", 0L),
                ModelInfo("gemini-3.1-flash-live-preview", "3.1 Flash Live (\$0.75/\$4.50)", 0L),
            )
        }
    return rawList.map { it.copy(name = formatLiveModelName(it.id, it.name, extraAudioOnly, catalog)) }
}

private fun geminiChatNotice(
    isFreeProfile: Boolean,
    linesOnly: Boolean,
    catalog: ModelCatalogData?,
): String {
    val fromCat = when {
        linesOnly && isFreeProfile -> catalog?.linesNoticeFree
        linesOnly -> catalog?.linesNoticePaid
        isFreeProfile -> catalog?.chatNoticeFree
        else -> catalog?.chatNoticePaid
    }
    if (!fromCat.isNullOrBlank()) return fromCat
    return when {
        linesOnly && isFreeProfile -> "※ 자막/빠른 번역용 경량 모델만 표시"
        linesOnly -> "※ 자막/빠른 번역용 경량 모델만 표시 · 3.8/3.6 Flash 27.01.01 요금 변동"
        isFreeProfile -> "※ 3.1 Flash-Lite 27.05 종료 · 429/유료 전용 제외"
        else -> "※ 3.8/3.6 Flash 27.01.01부터 \$1.50/\$7.50 · 200K 초과 별도"
    }
}

private fun geminiLiveNotice(
    isFreeProfile: Boolean,
    translateOnly: Boolean,
    catalog: ModelCatalogData?,
): String {
    val fromCat = when {
        translateOnly -> catalog?.translateNotice
        isFreeProfile -> catalog?.liveNoticeFree
        else -> catalog?.liveNoticePaid
    }
    if (!fromCat.isNullOrBlank()) return fromCat
    return when {
        translateOnly -> "※ 통역 전용 모델"
        isFreeProfile -> "※ 2.5 Native Audio 제외 · 표기된 모델은 기존 오디오 전용 규칙 적용"
        else -> "※ Live 1·4·3.8 추후 \$4.50/\$12.00 변동 · Duplex 분당 과금 · 표기된 모델은 기존 오디오 전용 규칙 적용"
    }
}

private fun looksLikeGeminiTtsCheck(
    base: KeyCheck,
    ttsBaseUrl: String,
    provider: Provider,
): Boolean {
    val lowerUrl = ttsBaseUrl.lowercase(java.util.Locale.US)
    if ("googleapis.com" in lowerUrl) return true
    if (lowerUrl.isBlank() && provider == Provider.GEMINI) return true
    return (base as? KeyCheck.Works)?.models?.any {
        val low = it.id.lowercase(java.util.Locale.US)
        "gemini" in low && "tts" in low
    } == true
}

private fun geminiTtsNotice(
    base: KeyCheck,
    ttsBaseUrl: String,
    provider: Provider,
    catalog: ModelCatalogData?,
): String? {
    if (!looksLikeGeminiTtsCheck(base, ttsBaseUrl, provider)) return null
    return catalog?.ttsNotice?.takeIf { it.isNotBlank() } ?: "※ 신규 Gemini TTS 모델은 API 목록에서 자동 표시"
}

private fun geminiTtsModelCheck(
    base: KeyCheck,
    ttsBaseUrl: String,
    provider: Provider,
    catalog: ModelCatalogData?,
): KeyCheck {
    if (!looksLikeGeminiTtsCheck(base, ttsBaseUrl, provider)) return base
    val curated = catalog?.ttsItems?.takeIf { it.isNotEmpty() }
        ?.map { ModelInfo(it.id, it.displayName(), 0L) }
        ?: run {
            val ended = isGeminiPromoEnded()
            listOf(
                ModelInfo(
                    com.macedonga.visor.core.assistant.DEFAULT_GEMINI_TTS_MODEL,
                    if (ended) "3.8 Flash-Lite TTS (\$1.00/\$12.00)" else "3.8 Flash-Lite TTS (\$0.50/\$6.00)",
                    0L,
                ),
                ModelInfo(
                    "gemini-3.8-flash-tts",
                    if (ended) "3.8 Flash TTS (\$1.00/\$18.00)" else "3.8 Flash TTS (\$0.50/\$9.00)",
                    0L,
                ),
            )
        }
    return when (base) {
        is KeyCheck.Works -> {
            val seen = HashSet<String>()
            val merged = ArrayList<ModelInfo>()
            for (m in curated) {
                seen += m.id.lowercase(java.util.Locale.US)
                merged += m
            }
            for (m in base.models) {
                val clean = m.id.removePrefix("models/").trim()
                val key = clean.lowercase(java.util.Locale.US)
                if (isGeminiTtsId(clean, catalog) && seen.add(key)) {
                    merged += ModelInfo(clean, m.name.removePrefix("models/").ifBlank { clean }, m.created)
                }
            }
            KeyCheck.Works(merged)
        }
        KeyCheck.None -> KeyCheck.Works(curated)
        else -> base
    }
}

private fun geminiChatModelCheck(
    base: KeyCheck,
    provider: Provider,
    isFreeProfile: Boolean,
    linesOnly: Boolean = false,
    catalog: ModelCatalogData? = null,
): KeyCheck {
    if (provider != Provider.GEMINI) return base
    val curated = geminiChatModels(isFreeProfile, linesOnly = linesOnly, catalog = catalog)
    return when (base) {
        is KeyCheck.Works -> {
            val seen = HashSet<String>()
            val merged = ArrayList<ModelInfo>()
            for (m in curated) {
                seen += m.id.lowercase(java.util.Locale.US)
                merged += m
            }
            for (m in base.models) {
                val clean = m.id.removePrefix("models/").trim()
                val key = clean.lowercase(java.util.Locale.US)
                val fastOk = !linesOnly || ("flash" in key || "lite" in key)
                if (fastOk && !isExcludedGeminiChat(clean, isFreeProfile, catalog) && seen.add(key)) {
                    merged += ModelInfo(clean, m.name.removePrefix("models/").ifBlank { clean }, m.created)
                }
            }
            KeyCheck.Works(merged)
        }
        KeyCheck.None -> KeyCheck.Works(curated)
        else -> base
    }
}

private fun liveModelCheck(
    base: KeyCheck,
    provider: Provider,
    isFreeProfile: Boolean = false,
    translateOnly: Boolean = false,
    extraAudioOnly: Set<String> = emptySet(),
    catalog: ModelCatalogData? = null,
): KeyCheck {
    val known = provider.knownLiveModels.map { ModelInfo(it, it, 0L) }
    if (provider == Provider.GEMINI) {
        val curated = geminiLiveModels(isFreeProfile, translateOnly, extraAudioOnly = extraAudioOnly, catalog = catalog)
        return when (base) {
            is KeyCheck.Works -> {
                val seen = HashSet<String>()
                val merged = ArrayList<ModelInfo>()
                for (m in curated) {
                    seen += m.id.lowercase(java.util.Locale.US)
                    merged += m
                }
                for (m in base.models) {
                    val clean = m.id.removePrefix("models/").trim()
                    val key = clean.lowercase(java.util.Locale.US)
                    val allowed = if (translateOnly) {
                        !isExcludedGeminiTranslate(clean, catalog)
                    } else {
                        isLiveModelId(clean) && !isExcludedGeminiLive(clean, isFreeProfile, catalog)
                    }
                    if (allowed && seen.add(key)) {
                        val label = if (translateOnly) clean else formatLiveModelName(clean, clean, extraAudioOnly, catalog)
                        merged += ModelInfo(clean, label, m.created)
                    }
                }
                KeyCheck.Works(merged)
            }
            KeyCheck.None -> KeyCheck.Works(curated)
            else -> base
        }
    }
    return when (base) {
        is KeyCheck.Works -> {
            val seen = HashSet<String>()
            val merged = ArrayList<ModelInfo>()
            for (m in known) {
                seen += m.id.removePrefix("models/")
                merged += m
            }
            for (m in base.models.filter { isLiveModelId(it.id) }) {
                val clean = m.id.removePrefix("models/")
                if (seen.add(clean)) merged += ModelInfo(clean, clean, m.created)
            }
            if (merged.isEmpty()) KeyCheck.Works(base.models) else KeyCheck.Works(merged)
        }
        KeyCheck.None -> if (known.isNotEmpty()) KeyCheck.Works(known) else KeyCheck.None
        else -> base
    }
}

@Composable
private fun keyWords(check: KeyCheck): Pair<String?, String?> = when (check) {
    KeyCheck.None -> null to null
    KeyCheck.Checking -> stringResource(R.string.ai_key_checking) to null
    is KeyCheck.Works -> pluralStringResource(R.plurals.ai_key_works, check.models.size, check.models.size) to null
    is KeyCheck.Refused -> null to stringResource(R.string.ai_key_refused, check.words)
    is KeyCheck.Failed -> null to stringResource(R.string.ai_key_failed, check.words)
}

/** The words for [why] and the page or sheet that fixes it, with [provider]'s pages; [pickModel] opens the model list. */
@Composable
private fun fixFor(why: Refusal, provider: Provider, pickModel: () -> Unit): Fix {
    val context = LocalContext.current
    fun page(url: String): () -> Unit = { openInBrowser(context, url) }

    @Composable
    fun link(words: Int, action: Int, url: String) =
        Fix(stringResource(words), stringResource(action).takeIf { url.isNotEmpty() }, page(url))
    return when (why) {
        Refusal.KEY -> link(R.string.ai_refused_key, R.string.ai_get_key, provider.keys)
        Refusal.CREDIT -> link(R.string.ai_refused_credit, R.string.ai_add_credit, provider.billing)
        Refusal.LIMIT -> if (provider == Provider.CHATGPT) {
            link(R.string.ai_chatgpt_limit_text, R.string.ai_chatgpt_manage, CHATGPT_USAGE)
        } else {
            link(R.string.ai_refused_limit, R.string.ai_see_limits, provider.limits)
        }
        Refusal.MODEL -> Fix(stringResource(R.string.ai_refused_model), stringResource(R.string.ai_pick_model), pickModel)
        Refusal.PLAN -> link(R.string.ai_chatgpt_not_eligible, R.string.ai_chatgpt_manage, CHATGPT_USAGE)
    }
}

@Composable
private fun providerName(p: Provider): String = if (p == Provider.OPENAI_COMPATIBLE) stringResource(R.string.ai_provider_other) else p.title

/** A line under a provider only where its name does not say how it is paid or reached. */
@Composable
private fun providerDetail(p: Provider): String? = when (p) {
    Provider.CHATGPT -> stringResource(R.string.ai_provider_chatgpt_sub)
    Provider.OPENAI -> stringResource(R.string.ai_provider_openai_sub)
    Provider.OPENAI_COMPATIBLE -> stringResource(R.string.ai_openai_compatible)
    else -> null
}

/**
 * The ChatGPT account: Continue with ChatGPT while signed out, with how the sign-in goes; signed in, the account,
 * that answers use its plan, and a reached limit.
 */
@Composable
private fun ChatGptRow(
    account: String, signIn: ChatGptPlan.SignIn, limited: Boolean, notShared: Boolean, check: KeyCheck, onStart: () -> Unit, onOpen: () -> Unit,
) {
    val title = stringResource(R.string.ai_chatgpt_account)
    if (account.isNotEmpty()) {
        val problem = keyWords(check).second
        ValueRow(
            title, account, onClick = onOpen,
            sub = stringResource(R.string.ai_chatgpt_using).takeIf { !limited && !notShared && problem == null },
            problem = when {
                limited -> stringResource(R.string.ai_chatgpt_limit)
                notShared -> stringResource(R.string.ai_chatgpt_not_shared)
                else -> problem
            },
            busy = check == KeyCheck.Checking,
        )
        return
    }
    val failed = signIn as? ChatGptPlan.SignIn.Failed
    RowFrame(
        title, onClick = null, busy = signIn is ChatGptPlan.SignIn.Finishing,
        sub = if (signIn is ChatGptPlan.SignIn.Waiting) stringResource(R.string.mcp_finish_in_browser) else null,
        problem = failed?.let {
            when (it.why) {
                ChatGptPlan.Why.DECLINED -> stringResource(R.string.ai_chatgpt_declined)
                ChatGptPlan.Why.NOT_ELIGIBLE -> stringResource(R.string.ai_chatgpt_not_eligible)
                ChatGptPlan.Why.EXPIRED -> stringResource(R.string.ai_chatgpt_expired)
                ChatGptPlan.Why.OTHER -> stringResource(R.string.ai_chatgpt_failed, it.words)
            }
        },
    ) {
        // Tapped again while the browser is out, it starts over: a closed tab is not a dead end.
        ActionPill(stringResource(R.string.ai_chatgpt_continue), onStart, Modifier.padding(start = 12.dp), enabled = signIn !is ChatGptPlan.SignIn.Finishing)
    }
}

/** The phone speaks a partner-language voice, and a glasses voice that runs session turns (sessionVoices). */
fun phoneSpeaksVoice(voice: String?, sessionVoices: Set<String>): Boolean =
    isPhoneVoice(voice) || (voice != null && voice in sessionVoices)

/** The provider's models, newest first, with the empty choice on top and a way to type an id it does not list. */
@Composable
private fun ModelSheet(title: String, check: KeyCheck, current: String, emptyLabel: String?, onPick: (String) -> Unit, onDismiss: () -> Unit, footer: String? = null) {
    var typing by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    if (typing) {
        TextSheet(title, current, onSave = { onPick(it.trim()) }, onDismiss = onDismiss, hint = "model-id")
        return
    }
    VisorSheet(onDismiss) {
        SheetTitle(title)
        val models = (check as? KeyCheck.Works)?.models.orEmpty()
        if (models.size > 10) SearchField(query, { query = it }, stringResource(R.string.settings_filter), Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp))
        when (check) {
            KeyCheck.Checking -> Row(Modifier.padding(horizontal = SIDE, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Spinner()
                Text(stringResource(R.string.ai_key_checking), style = Visor.type.body, color = Visor.colors.textSecondary, modifier = Modifier.padding(start = 12.dp))
            }
            is KeyCheck.Refused -> Text(stringResource(R.string.ai_key_refused, check.words), style = Visor.type.body, color = Visor.colors.signal, modifier = Modifier.padding(horizontal = SIDE, vertical = 8.dp))
            is KeyCheck.Failed -> Text(stringResource(R.string.ai_key_failed, check.words), style = Visor.type.body, color = Visor.colors.signal, modifier = Modifier.padding(horizontal = SIDE, vertical = 8.dp))
            else -> Unit
        }
        val needle = query.trim().lowercase()
        val shown = models.filter { needle.isEmpty() || needle in it.id.lowercase() || needle in it.name.lowercase() }
        LazyColumn(Modifier.heightIn(max = if (footer.isNullOrBlank()) 560.dp else 520.dp)) {
            if (emptyLabel != null && needle.isEmpty()) item { ModelRow(emptyLabel, null, current.isBlank()) { onPick(""); onDismiss() } }
            items(shown.size) { i ->
                val m = shown[i]
                ModelRow(m.name, m.id.takeIf { it != m.name }, m.id == current) { onPick(m.id); onDismiss() }
            }
            item { ModelRow(stringResource(R.string.ai_other_model), null, false) { typing = true } }
        }
        if (!footer.isNullOrBlank()) {
            Text(
                footer,
                style = Visor.type.label,
                color = Visor.colors.textTertiary,
                modifier = Modifier.padding(horizontal = SIDE, vertical = 8.dp),
            )
        }
    }
}

/** Cloud voice picker with curated Korean presets, per-item live preview, and custom voice_... input. */
@Composable
private fun VoiceSheet(config: AssistantConfig, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    val title = stringResource(R.string.ai_tts_voice)
    val current = config.ttsVoice
    val scope = rememberCoroutineScope()
    var voices by remember { mutableStateOf<List<String>?>(null) }
    var query by remember { mutableStateOf("") }
    var previewing by remember { mutableStateOf<String?>(null) }
    var previewError by remember { mutableStateOf<String?>(null) }
    var previewJob by remember { mutableStateOf<Job?>(null) }

    DisposableEffect(Unit) {
        onDispose { previewJob?.cancel() }
    }

    LaunchedEffect(config.ttsBaseUrl, config.ttsApiKey, config.ttsModel, config.provider, config.apiKey) {
        voices = speechVoices(config)
    }

    fun playItem(voiceId: String) {
        previewJob?.cancel()
        if (previewing == voiceId) {
            previewing = null
            return
        }
        previewError = null
        previewing = voiceId
        previewJob = scope.launch {
            try {
                previewVoice(config, voiceId, KOREAN_PREVIEW_SAMPLE)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                previewError = e.message ?: e.javaClass.simpleName
            } finally {
                if (previewing == voiceId) previewing = null
            }
        }
    }

    val lowerUrl = config.ttsBaseUrl.lowercase()
    val lowerModel = config.ttsModel.lowercase()
    val looksLikeGemini = "googleapis.com" in lowerUrl ||
        ("gemini" in lowerModel && "tts" in lowerModel) ||
        voices.orEmpty().any { it.equals("Kore", ignoreCase = true) }

    VisorSheet(onDismiss) {
        SheetTitle(title, "항목 오른쪽 ▶ 미리듣기로 한국어 음성을 바로 비교할 수 있습니다.")
        val list = voices
        if (list == null) {
            Row(Modifier.padding(horizontal = SIDE, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Spinner()
                Text(stringResource(R.string.ai_key_checking), style = Visor.type.body, color = Visor.colors.textSecondary, modifier = Modifier.padding(start = 12.dp))
            }
            return@VisorSheet
        }
        if (previewError != null) {
            Text(
                "미리듣기 실패: $previewError",
                style = Visor.type.label,
                color = Visor.colors.signal,
                modifier = Modifier.padding(horizontal = SIDE).padding(bottom = 8.dp),
            )
        }
        SearchField(query, { query = it }, stringResource(R.string.settings_filter), Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp))
        val needle = query.trim().lowercase()
        val presetList: List<KoreanVoicePreset> = if (looksLikeGemini) {
            KOREAN_TTS_PRESETS.filter {
                needle.isEmpty() || needle in it.id.lowercase() || needle in it.label.lowercase() || needle in it.tone.lowercase()
            }
        } else {
            emptyList()
        }
        val allPresetIds = KOREAN_TTS_PRESETS.mapTo(HashSet()) { it.id.lowercase() }
        val otherVoices = list.filter { v ->
            (!looksLikeGemini || v.lowercase() !in allPresetIds) &&
                (needle.isEmpty() || needle in v.lowercase())
        }

        LazyColumn(Modifier.heightIn(max = 560.dp)) {
            if (needle.isEmpty()) {
                item(key = "default") {
                    ModelRow(stringResource(R.string.ai_tts_voice_default), null, current.isBlank()) {
                        previewJob?.cancel()
                        onPick("")
                        onDismiss()
                    }
                }
            }
            if (presetList.isNotEmpty()) {
                item(key = "ko_header") {
                    Text(
                        "한국어 추천 보이스",
                        style = Visor.type.label,
                        color = Visor.colors.textSecondary,
                        modifier = Modifier.padding(horizontal = SIDE, vertical = 6.dp),
                    )
                }
                items(presetList.size, key = { "ko_${presetList[it].id}" }) { i ->
                    val p = presetList[i]
                    VoicePreviewRow(
                        name = p.label,
                        detail = p.tone,
                        selected = current.equals(p.id, ignoreCase = true),
                        playing = previewing == p.id,
                        onPreview = { playItem(p.id) },
                        onPick = {
                            previewJob?.cancel()
                            onPick(p.id)
                            onDismiss()
                        },
                    )
                }
            }
            if (otherVoices.isNotEmpty()) {
                if (presetList.isNotEmpty()) {
                    item(key = "other_header") {
                        Text(
                            "기타 보이스",
                            style = Visor.type.label,
                            color = Visor.colors.textSecondary,
                            modifier = Modifier.padding(horizontal = SIDE, vertical = 6.dp),
                        )
                    }
                }
                items(otherVoices.size, key = { "v_${otherVoices[it]}" }) { i ->
                    val v = otherVoices[i]
                    VoicePreviewRow(
                        name = v,
                        detail = null,
                        selected = current.equals(v, ignoreCase = true),
                        playing = previewing == v,
                        onPreview = { playItem(v) },
                        onPick = {
                            previewJob?.cancel()
                            onPick(v)
                            onDismiss()
                        },
                    )
                }
            }
            if (presetList.isEmpty() && otherVoices.isEmpty()) {
                item(key = "empty_voices") {
                    Text(
                        if (needle.isNotEmpty()) "검색 조건에 맞는 보이스가 없습니다."
                        else "목록에서 불러온 보이스가 없습니다. 기본 보이스가 적용됩니다.",
                        style = Visor.type.label,
                        color = Visor.colors.textSecondary,
                        modifier = Modifier.padding(horizontal = SIDE, vertical = 12.dp),
                    )
                }
            }
        }
    }
}

private fun readAudioOnlyLiveModels(context: android.content.Context): Set<String> =
    context.getSharedPreferences("live_ai", android.content.Context.MODE_PRIVATE)
        .getStringSet("audio_only_models", null).orEmpty().toSet()

@Composable
private fun LiveVoiceSheet(
    config: AssistantConfig,
    provider: Provider,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
    isTranslate: Boolean = false,
    extraAudioOnly: Set<String> = emptySet(),
) {
    val title = stringResource(R.string.meta_ai_live_ai) + " · " + stringResource(R.string.ai_tts_voice)
    val isGemini = provider == Provider.GEMINI
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var previewing by remember { mutableStateOf<String?>(null) }
    var previewError by remember { mutableStateOf<String?>(null) }
    var previewJob by remember { mutableStateOf<Job?>(null) }

    val localContext = androidx.compose.ui.platform.LocalContext.current
    val localStates by LocalTtsManager.states.collectAsStateWithLifecycle()
    LaunchedEffect(localContext) { LocalTtsManager.refresh(localContext) }
    val localPack = LocalTtsCatalog.find(config.localTtsModel)
        ?.takeIf { localStates[it.id] is LocalTtsPackState.Installed }
        ?: LocalTtsCatalog.packs.firstOrNull { localStates[it.id] is LocalTtsPackState.Installed }
    val localVoiceDetail = localPack?.let {
        "현재 설정: ${it.name} · ${LocalTtsCatalog.voiceLabel(it, config.localTtsVoice)}"
    } ?: "설치된 오프라인 모델 없음 (음성 설정에서 다운로드)"
    val isLocalSelected = isLocalLiveVoice(config.liveVoice)
    val isLocalUnsupported = isLocalLiveVoiceUnsupported(
        provider = provider,
        model = config.liveModel,
        isTranslate = isTranslate,
        offlineStt = config.translateOfflineStt,
        extraAudioOnly = extraAudioOnly,
    )

    DisposableEffect(Unit) {
        onDispose { previewJob?.cancel() }
    }

    fun playLocalItem() {
        previewJob?.cancel()
        if (previewing == LIVE_VOICE_LOCAL) {
            previewing = null
            return
        }
        previewError = null
        previewing = LIVE_VOICE_LOCAL
        previewJob = scope.launch {
            try {
                LocalTtsManager.preview(
                    localContext,
                    config.localTtsModel,
                    config.localTtsVoice,
                    KOREAN_PREVIEW_SAMPLE,
                    speedMultiplier = config.localTtsSpeed,
                    numStepsOverride = config.localTtsNumSteps,
                    pitchMultiplier = config.localTtsPitch,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                previewError = e.message ?: e.javaClass.simpleName
            } finally {
                if (previewing == LIVE_VOICE_LOCAL) previewing = null
            }
        }
    }

    fun playGeminiItem(key: String, voiceId: String) {
        previewJob?.cancel()
        if (previewing == key) {
            previewing = null
            return
        }
        previewError = null
        previewing = key
        val geminiModel = config.ttsModel.trim().takeIf {
            "gemini" in it.lowercase() && "tts" in it.lowercase()
        } ?: com.macedonga.visor.core.assistant.DEFAULT_GEMINI_TTS_MODEL
        val geminiKey = config.effectiveLiveKey.trim().ifBlank { effectiveGeminiTtsKey(config) }
        val previewCfg = config.copy(
            tts = TtsPath.CLOUD,
            ttsBaseUrl = "https://generativelanguage.googleapis.com",
            ttsModel = geminiModel,
            ttsApiKey = geminiKey,
            ttsVoice = voiceId,
        )
        previewJob = scope.launch {
            try {
                previewVoice(previewCfg, voiceId, KOREAN_PREVIEW_SAMPLE)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                previewError = e.message ?: e.javaClass.simpleName
            } finally {
                if (previewing == key) previewing = null
            }
        }
    }

    val normalizedCurrent = if (isGemini) normalizeGeminiVoiceId(config.liveVoice) else config.liveVoice.trim()
    val followVoiceId = normalizeGeminiVoiceId(config.ttsVoice).ifBlank { "Kore" }
    val followLabel = koreanVoicePreset(followVoiceId)?.label ?: followVoiceId
    val needle = query.trim().lowercase()

    VisorSheet(onDismiss) {
        SheetTitle(
            title,
            if (isGemini) {
                "일반 모델 따라가기 또는 원하는 네이티브 보이스를 선택하세요. 오른쪽 ▶ 미리듣기로 비교할 수 있습니다."
            } else {
                "제공업체 기본값 또는 지원되는 네이티브 보이스를 선택하세요."
            },
        )
        if (previewError != null) {
            Text(
                "미리듣기 실패: $previewError",
                style = Visor.type.label,
                color = Visor.colors.signal,
                modifier = Modifier.padding(horizontal = SIDE).padding(bottom = 8.dp),
            )
        }
        if (isGemini) {
            SearchField(query, { query = it }, stringResource(R.string.settings_filter), Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp))
            val presetList = KOREAN_TTS_PRESETS.filter {
                needle.isEmpty() || needle in it.id.lowercase() || needle in it.label.lowercase() || needle in it.tone.lowercase()
            }
            val presetIds = KOREAN_TTS_PRESETS.mapTo(HashSet()) { it.id.lowercase() }
            val otherIds = geminiLiveVoiceIds().filter { v ->
                v.lowercase() !in presetIds && (needle.isEmpty() || needle in v.lowercase())
            }
            LazyColumn(Modifier.heightIn(max = 560.dp)) {

                if (needle.isEmpty()) {
                    item(key = "live_local") {
                        VoicePreviewRow(
                            name = if (isLocalUnsupported) "로컬보이스 미지원" else "로컬 오프라인 TTS (빠른 응답)",
                            detail = if (isLocalUnsupported) null else localVoiceDetail,
                            selected = isLocalSelected,
                            playing = previewing == LIVE_VOICE_LOCAL,
                            onPreview = {
                                if (localPack != null) playLocalItem()
                                else previewError = "설치된 오프라인 TTS 모델이 없습니다."
                            },
                            onPick = {
                                previewJob?.cancel()
                                onPick(LIVE_VOICE_LOCAL)
                                onDismiss()
                            },
                        )
                    }
                    val modelDefaultId = normalizeGeminiVoiceId(provider.liveDefaultVoice).ifBlank { "Puck" }
                    val modelDefaultLabel = koreanVoicePreset(modelDefaultId)?.label ?: modelDefaultId
                    item(key = "live_model_default") {
                        VoicePreviewRow(
                            name = "모델 기본값 ($modelDefaultLabel)",
                            detail = "모델 자체 기본 음성 · 디폴트",
                            selected = !isLocalSelected && normalizedCurrent.equals(modelDefaultId, ignoreCase = true),
                            playing = previewing == "model_default",
                            onPreview = { playGeminiItem("model_default", modelDefaultId) },
                            onPick = {
                                previewJob?.cancel()
                                onPick(modelDefaultId)
                                onDismiss()
                            },
                        )
                    }
                    item(key = "live_follow") {
                        VoicePreviewRow(
                            name = "일반 모델(TTS) 따라가기",
                            detail = "현재 적용: $followLabel",
                            selected = !isLocalSelected && normalizedCurrent.isEmpty(),
                            playing = previewing == "follow",
                            onPreview = { playGeminiItem("follow", followVoiceId) },
                            onPick = {
                                previewJob?.cancel()
                                onPick("")
                                onDismiss()
                            },
                        )
                    }
                }
                if (presetList.isNotEmpty()) {
                    item(key = "live_ko_header") {
                        Text(
                            "한국어 추천 보이스",
                            style = Visor.type.label,
                            color = Visor.colors.textSecondary,
                            modifier = Modifier.padding(horizontal = SIDE, vertical = 6.dp),
                        )
                    }
                    items(presetList.size, key = { "live_ko_${presetList[it].id}" }) { i ->
                        val p = presetList[i]
                        VoicePreviewRow(
                            name = p.label,
                            detail = p.tone,
                            selected = !isLocalSelected && normalizedCurrent.equals(p.id, ignoreCase = true),
                            playing = previewing == p.id,
                            onPreview = { playGeminiItem(p.id, p.id) },
                            onPick = {
                                previewJob?.cancel()
                                onPick(p.id)
                                onDismiss()
                            },
                        )
                    }
                }
                if (otherIds.isNotEmpty()) {
                    item(key = "live_other_header") {
                        Text(
                            "기타 Gemini 보이스",
                            style = Visor.type.label,
                            color = Visor.colors.textSecondary,
                            modifier = Modifier.padding(horizontal = SIDE, vertical = 6.dp),
                        )
                    }
                    items(otherIds.size, key = { "live_v_${otherIds[it]}" }) { i ->
                        val v = otherIds[i]
                        VoicePreviewRow(
                            name = v,
                            detail = null,
                            selected = !isLocalSelected && normalizedCurrent.equals(v, ignoreCase = true),
                            playing = previewing == v,
                            onPreview = { playGeminiItem(v, v) },
                            onPick = {
                                previewJob?.cancel()
                                onPick(v)
                                onDismiss()
                            },
                        )
                    }
                }
                if (needle.isNotEmpty() && presetList.isEmpty() && otherIds.isEmpty()) {
                    item(key = "live_empty") {
                        Text(
                            "검색 조건에 맞는 보이스가 없습니다.",
                            style = Visor.type.label,
                            color = Visor.colors.textSecondary,
                            modifier = Modifier.padding(horizontal = SIDE, vertical = 12.dp),
                        )
                    }
                }
            }
        } else {
            val defaultVoice = provider.liveDefaultVoice
            val options = selectableLiveVoicesFor(provider, normalizedCurrent)
            LazyColumn(Modifier.heightIn(max = 560.dp)) {

                item(key = "live_default") {
                    ModelRow(
                        name = defaultVoice.takeIf { it.isNotEmpty() }?.let { stringResource(R.string.ai_default_model, it) }
                            ?: stringResource(R.string.ai_tts_voice_default),
                        id = null,
                        on = normalizedCurrent.isEmpty(),
                    ) {
                        previewJob?.cancel()
                        onPick("")
                        onDismiss()
                    }
                }
                items(options.size, key = { "live_opt_${options[it]}" }) { i ->
                    val v = options[i]
                    ModelRow(
                        name = v,
                        id = if (v == defaultVoice) "기본" else null,
                        on = normalizedCurrent.equals(v, ignoreCase = true),
                    ) {
                        previewJob?.cancel()
                        onPick(v)
                        onDismiss()
                    }
                }
            }
        }
    }
}

private fun selectableLiveVoicesFor(provider: Provider, current: String): List<String> {
    val base = when (provider) {
        Provider.GEMINI -> geminiLiveVoiceIds()
        Provider.OPENAI, Provider.OPENAI_COMPATIBLE -> listOf(
            provider.liveDefaultVoice.ifBlank { "marin" },
            "alloy", "ash", "ballad", "coral", "echo", "sage", "shimmer", "verse",
        )
        Provider.GROK -> listOf(provider.liveDefaultVoice.ifBlank { "eve" })
        else -> listOfNotNull(provider.liveDefaultVoice.takeIf { it.isNotBlank() })
    }
    return if (current.isNotBlank()) (base + current).distinct() else base.distinct()
}

@Composable
private fun VoicePreviewRow(
    name: String,
    detail: String?,
    selected: Boolean,
    playing: Boolean,
    onPreview: () -> Unit,
    onPick: () -> Unit,
) {
    val colors = Visor.colors
    Row(
        Modifier
            .fillMaxWidth()
            .semantics { this.selected = selected }
            .clickable(onClick = onPick)
            .padding(horizontal = SIDE, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(name, style = Visor.type.body, color = colors.textPrimary)
            if (detail != null) {
                Text(detail, style = Visor.type.label, color = colors.textSecondary)
            }
        }
        Box(
            Modifier
                .clip(RoundedCornerShape(50))
                .background(if (playing) colors.textPrimary else colors.control)
                .clickable(onClick = onPreview)
                .padding(horizontal = 11.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                if (playing) "재생 중…" else "▶ 미리듣기",
                style = Visor.type.label,
                color = if (playing) colors.canvas else colors.textPrimary,
                maxLines = 1,
            )
        }
        if (selected) {
            Icon(VisorIcons.Check, null, Modifier.size(20.dp), tint = Color.White)
        }
    }
}

/** Real-time active model inspector and live model search across Gemini and OCI endpoints. */
@Composable
private fun ModelSearchSheet(
    config: AssistantConfig,
    onPickChatModel: (String) -> Unit,
    onPickOciModel: (String) -> Unit,
    onPickTtsModel: (String) -> Unit,
    onPickLiveModel: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = Visor.colors
    var activeReport by remember { mutableStateOf("현재 설정 조회 중…") }
    var source by remember { mutableStateOf("all") }
    var query by remember { mutableStateOf("") }
    var models by remember { mutableStateOf<List<AvailableModel>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var appliedNote by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(config) {
        activeReport = runCatching {
            describeActiveModel(config, includeRemoteOci = true, spoken = false)
        }.getOrElse { "현재 모델 조회 실패: ${it.message}" }
    }

    LaunchedEffect(config, source) {
        models = null
        error = null
        try {
            models = searchAvailableModels(config, query = "", source = source)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: e.javaClass.simpleName
            models = emptyList()
        }
    }

    VisorSheet(onDismiss) {
        SheetTitle("현재 모델 · 실시간 검색", "검색 결과를 누르면 용도(대화 · TTS · Live · OCI)에 맞게 바로 적용됩니다.")
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = SIDE)
                .padding(bottom = 10.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(colors.control)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(activeReport, style = Visor.type.label, color = colors.textPrimary)
            if (appliedNote != null) {
                Text(appliedNote.orEmpty(), style = Visor.type.label, color = colors.textSecondary)
            }
        }

        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = SIDE)
                .padding(bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val sources = listOf("all" to "전체", "gemini" to "Gemini", "oci" to "OCI")
            for ((code, label) in sources) {
                val chosen = source == code
                Box(
                    Modifier
                        .clip(RoundedCornerShape(50))
                        .background(if (chosen) colors.textPrimary else colors.control)
                        .clickable { source = code }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(label, style = Visor.type.label, color = if (chosen) colors.canvas else colors.textSecondary)
                }
            }
        }

        SearchField(
            query,
            { query = it },
            "모델명 검색 (예: flash, live, tts, groq)",
            Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp),
        )

        val list = models
        if (list == null) {
            Row(Modifier.padding(horizontal = SIDE, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Spinner()
                Text("실시간 모델 목록 불러오는 중…", style = Visor.type.body, color = colors.textSecondary, modifier = Modifier.padding(start = 12.dp))
            }
            return@VisorSheet
        }
        if (error != null) {
            Text("조회 오류: $error", style = Visor.type.label, color = colors.signal, modifier = Modifier.padding(horizontal = SIDE, vertical = 6.dp))
        }
        val tokens = query.trim().lowercase().split(Regex("""\s+""")).filter { it.isNotEmpty() }
        val shown = if (tokens.isEmpty()) list else list.filter { m ->
            val hay = "${m.id} ${m.displayName} ${m.source}".lowercase()
            tokens.all { it in hay }
        }
        if (shown.isEmpty()) {
            Text(
                if (list.isEmpty()) "조회된 모델이 없습니다. API 키나 OCI 서버 주소를 확인해 주세요."
                else "검색 조건에 맞는 모델이 없습니다.",
                style = Visor.type.body,
                color = colors.textSecondary,
                modifier = Modifier.padding(horizontal = SIDE, vertical = 12.dp),
            )
            return@VisorSheet
        }
        LazyColumn(Modifier.heightIn(max = 460.dp)) {
            items(shown.size, key = { "${shown[it].source}:${shown[it].id}" }) { i ->
                val m = shown[i]
                val lowerId = m.id.lowercase()
                val (badge, applyAction) = when {
                    m.source.equals("OCI", ignoreCase = true) -> "OCI 적용" to {
                        onPickOciModel(m.id)
                        appliedNote = "OCI 모델로 적용됨: ${m.id}"
                    }
                    "tts" in lowerId -> "TTS 적용" to {
                        onPickTtsModel(m.id)
                        appliedNote = "음성 TTS 모델로 적용됨: ${m.id}"
                    }
                    isLiveModelId(m.id) -> "Live 적용" to {
                        onPickLiveModel(m.id)
                        appliedNote = "Live AI 모델로 적용됨: ${m.id}"
                    }
                    else -> "대화 적용" to {
                        onPickChatModel(m.id)
                        appliedNote = "기본 대화 모델로 적용됨: ${m.id}"
                    }
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable(onClick = applyAction)
                        .padding(horizontal = SIDE, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(m.id, style = Visor.type.body, color = colors.textPrimary)
                        val meta = listOfNotNull(
                            m.source.takeIf { it.isNotBlank() },
                            m.displayName.takeIf { it.isNotBlank() && !it.equals(m.id, ignoreCase = true) },
                        ).joinToString(" · ")
                        if (meta.isNotEmpty()) KeyLine(meta)
                    }
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(50))
                            .background(colors.control)
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                    ) {
                        Text(badge, style = Visor.type.label, color = colors.textPrimary, maxLines = 1)
                    }
                }
            }
        }
    }
}

@Composable
private fun ModelRow(name: String, id: String?, on: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().semantics { selected = on }.clickable(onClick = onClick).padding(horizontal = SIDE, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(name, style = Visor.type.body, color = Visor.colors.textPrimary)
            if (id != null) KeyLine(id)
        }
        if (on) Icon(VisorIcons.Check, null, Modifier.padding(start = 12.dp).size(22.dp), tint = Color.White)
    }
}

/** A language's own name: "Русский (Россия)". */
private fun languageName(tag: String): String = Locale.forLanguageTag(tag).ownName()

@Composable
private fun AssistantPhase.words(): String? = when (this) {
    AssistantPhase.OFF -> null
    AssistantPhase.WAITING -> stringResource(R.string.ai_phase_waiting)
    AssistantPhase.REGISTERING -> stringResource(R.string.ai_phase_registering)
    AssistantPhase.LISTENING -> stringResource(R.string.ai_phase_listening)
    AssistantPhase.THINKING -> stringResource(R.string.ai_phase_thinking)
    AssistantPhase.SPEAKING -> stringResource(R.string.ai_phase_speaking)
}
