package com.macedonga.visor.core.assistant

import android.util.Base64
import com.macedonga.visor.core.assistant.mcp.ExposedTool
import com.macedonga.visor.core.assistant.mcp.McpHub
import com.macedonga.visor.core.assistant.mcp.PHOTO_BASE64
import com.macedonga.visor.core.assistant.mcp.PHOTO_DATA_URL
import com.macedonga.visor.core.assistant.mcp.ToolAction
import com.macedonga.visor.core.assistant.mcp.ToolResult
import com.macedonga.visor.core.assistant.mcp.Toolbox
import com.macedonga.visor.core.connection.objects
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.text.Normalizer
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/** One question, its answer and what the tools did for it: the conversation behind the next question. */
data class Exchange(val question: String, val answer: String, val actions: List<ToolAction> = emptyList())

/** The question as the model reads it later: a turn sent as audio has no transcript. */
private fun Exchange.asked(): String = question.ifBlank { "(spoken question)" }

/** The answer as the model reads it later: with Visor's note of what the tools did, so words alone never pass for an action. */
private val VISOR_NOTE_CLEANUP = Regex(
    """\s*(?:\[Visor:[^\]]*\]|\[[^\[\]\n]{1,80}\s*[·•:]\s*[^\[\]\n]{1,120},\s*(?:done|failed)(?:\s*;\s*[^\[\]\n]{1,120},\s*(?:done|failed))*\])""",
    RegexOption.IGNORE_CASE,
)

private fun Exchange.told(): String {
    val raw = answer.replace(VISOR_NOTE_CLEANUP, "").trim()
    val clean = if (raw.length > 320) raw.take(320) + "…" else raw
    return if (actions.isEmpty()) clean else
        clean + " [Visor: " + actions.joinToString("; ") { "${it.server.ifEmpty { "Phone" }} · ${it.what}, " + if (it.ok) "done" else "failed" } + "]"
}

/** [past] as the conversation so far: each question and its answer. */
private fun JSONArray.putPast(past: List<Exchange>): JSONArray = apply {
    for (e in past) {
        put(JSONObject().put("role", "user").put("content", e.asked().take(200)))
        put(JSONObject().put("role", "assistant").put("content", e.told().take(240)))
    }
}

/**
 * An answer, what the model chose to remember while giving it, and what it did with the person's tools. [ends]: the
 * model ended the conversation, so the glasses should stop listening after the answer. [heardAudio]: the model answered
 * from the recorded question rather than a transcript.
 */
data class ToolFallback(
    val originalQuery: String,
    val failedTool: String,
    val fallbackTool: String,
)

data class Reply(
    val text: String, val remembered: List<String> = emptyList(), val actions: List<ToolAction> = emptyList(), val ends: Boolean = false,
    val heardAudio: Boolean = false,
    val fallback: ToolFallback? = null,
)

internal class LiveToolOutcome(
    val result: ToolResult, val photo: ByteArray?, val remembered: List<String>, val actions: List<ToolAction>,
)

internal class LiveToolset(
    val instructions: String,
    val openAiTools: JSONArray,
    val geminiDeclarations: JSONArray,
    val shouldWaitForTranscript: (name: String, userText: String) -> Boolean = { _, _ -> false },
    val call: suspend (name: String, input: JSONObject, latestFrame: ByteArray?, userText: String) -> LiveToolOutcome,
)

/**
 * What one answer may use and what it did with it; [photo] is the glasses' JPEG that came with the question, [canEnd]
 * whether the model may end the conversation.
 */
private class Turn(
    val box: Toolbox, var photo: ByteArray? = null, val glasses: GlassesToolbox? = null, val canEnd: Boolean = false,
    val capturePhoto: (suspend () -> ByteArray?)? = null,
    val cameraAction: (suspend (CameraAction) -> Boolean)? = null,
    val apps: List<AppTool> = emptyList(),
    val synthesis: Boolean = false,
    val skipFunctions: Boolean = false,
) {
    val remembered = ArrayList<String>()
    var pendingFallback: ToolFallback? = null
    val actions = ArrayList<ToolAction>()
    // Apps' tools by the name the model sees, which [Brain.specs] gives them.
    val appNames = HashMap<String, AppTool>()
    var ends = false
    var cameraRequested = false
    // A tool ran: asking again would run it twice.
    var toolsRan = false
    var webSearchCount = 0
    var userText: String = ""
    var requireTranscriptForGuardedTools: Boolean = false
}

/**
 * What an OpenAI-compatible server and model take: reasoning_effort none, max_completion_tokens for max_tokens. [thinks]:
 * the model thinks anyway, and its answer needs room for that.
 */
data class Fields(val reasoningOff: Boolean, val completionTokens: Boolean, val thinks: Boolean = false)

/** Who the answer is for: spoken by the glasses, or read on the phone. */
enum class Audience { GLASSES, PHONE }

/** Why a photo was refused before the glasses were asked: the wearer has not turned on Voice photos. */
const val VOICE_PHOTOS_OFF = "turn on Voice photos in Meta AI settings before taking photos"

enum class CameraAction(val tool: String, val title: String, val help: String, val confirmed: String) {
    TAKE_PHOTO(
        "take_photo", "Take photo",
        "Take a normal photo to keep on the glasses, without analyzing the scene. No image is returned. " +
            "Report failure rather than substituting look_at_view. At most one camera request per question.",
        "photo capture started",
    ),
    RECORD_VIDEO(
        "record_video", "Record video",
        "Start recording a normal video on the glasses. Use for requests to record or film a video. " +
            "The video stays on the glasses, not in image analysis. At most one camera request per question.",
        "video recording started",
    ),
    RECORD_HYPERLAPSE(
        "record_hyperlapse", "Record hyperlapse",
        "Start recording a hyperlapse on the glasses, only when the wearer asks for hyperlapse. " +
            "The video stays on the glasses. At most one camera request per question.",
        "hyperlapse recording started",
    ),
    STOP_RECORDING(
        "stop_recording", "Stop recording",
        "Stop recording video or hyperlapse on the glasses. This does not stop music or end the conversation. " +
            "It is available even when camera use is off. At most one camera request per question.",
        "video recording is stopped",
    ),
}

/** The model behind the assistant. The conversation comes with each question, from the diary; tools from [hub], [phone] and [handset]. */
class Brain(
    private val store: AssistantConfigStore, private val diary: Diary, private val hub: McpHub, phone: Phone, private val appTools: AppTools,
    private val chatGpt: ChatGptPlan, handset: Handset,
) {
    private val phoneTools = PhoneTools(phone)
    private val handsetTools = HandsetTools(handset) { messaging }

    /** The phone's notifications, for the message tools; the assistant sets it. */
    @Volatile
    var messaging: Messaging? = null

    /** Optional event-log callback for token usage diagnostics across free and paid keys. */
    @Volatile
    var onUsage: ((String) -> Unit)? = null

    @Volatile
    private var lastAttemptedModel: String = ""

    private fun config() = store.config.value

    /** The wearer's own wake phrase, when one is enrolled on the glasses. */
    @Volatile
    var wakePhrase: String? = null

    private fun audioPrompt(): String =
        wakePhrase?.let { AUDIO_PROMPT.replace("\"Hey Meta\"", "\"Hey Meta\" or \"$it\"") } ?: AUDIO_PROMPT

    /**
     * The answer to [question] (or [audio], a WAV recording of it) after [past], with [image] (a JPEG) when the glasses
     * sent one; [canEnd] offers the end_conversation tool. Should a model refuse [audio], [fallbackQuestion] answers
     * instead and the model is marked as unable to take audio. Throws on any failure.
     */
    suspend fun answer(
        question: String,
        locale: Locale,
        past: List<Exchange> = emptyList(),
        image: ByteArray? = null,
        note: String = "",
        audience: Audience = Audience.GLASSES,
        glasses: GlassesToolbox? = null,
        canEnd: Boolean = false,
        capturePhoto: (suspend () -> ByteArray?)? = null,
        cameraAction: (suspend (CameraAction) -> Boolean)? = null,
        audio: ByteArray? = null,
        fallbackQuestion: String = "",
        byPhrase: Boolean = false,
        budgetMs: Long = 0L,
        onTextDelta: ((String) -> Unit)? = null,
        onStreamReset: (() -> Unit)? = null,
        forcedTool: String? = null,
    ): Reply = withContext(Dispatchers.IO) {
        // With the camera off only a stop goes without the model; the model answers the rest, its camera tools withheld.
        val localQuestion = question.ifBlank { fallbackQuestion }
        val keyword = if (cameraAction != null && audience == Audience.GLASSES) {
            matchCameraKeyword(localQuestion, locale)?.takeIf { it in cameraTools(config()) }
        } else null
        if (keyword != null) {
            val turn = Turn(Toolbox(emptyList(), ""), cameraAction = cameraAction)
            val result = runTool(keyword.tool, JSONObject(), turn)
            val isKo = locale.language == "ko" || localQuestion.any { it in '가'..'힣' }
            val text = when {
                !result.isError -> ""
                result.text == VOICE_PHOTOS_OFF && isKo -> "사진을 찍으려면 Meta AI 설정에서 음성 사진을 켜주세요."
                result.text == VOICE_PHOTOS_OFF && locale.language == "vi" -> "Hãy bật Voice photos trong cài đặt Meta AI để chụp ảnh."
                result.text == VOICE_PHOTOS_OFF -> "Turn on Voice photos in Meta AI settings to take photos."
                isKo && "voice photos yet" in result.text -> "안경의 음성 사진 준비가 아직 안 됐습니다. 잠시 후 다시 시도해 주세요."
                isKo && "already recording" in result.text -> "이미 녹화 중입니다."
                isKo -> "안경에서 카메라 명령을 확인하지 못했습니다."
                locale.language == "vi" -> "Kính chưa xác nhận lệnh camera."
                else -> "The glasses did not confirm the camera command."
            }
            return@withContext Reply(text, turn.remembered, turn.actions, !result.isError)
        }
        val baseCfg = config()
        if (NavigationEngine.currentState().active && NavigationEngine.isStopNavigationCommand(localQuestion)) {
            val (msg, _) = NavigationEngine.stopGuidance("voice")
            return@withContext Reply(msg, actions = listOf(ToolAction("Nav", "길안내 종료", true, kind = "stop_navigation")), ends = true)
        }
        if (isActiveModelQuery(localQuestion)) {
            val summary = describeActiveModel(baseCfg, includeRemoteOci = true, spoken = audience == Audience.GLASSES)
            return@withContext Reply(summary, actions = listOf(ToolAction("Visor", "현재 모델 확인", true)))
        }
        val isKoLang = locale.language == "ko" || localQuestion.any { it in '가'..'힣' }
        val defaultBudgetMs = if (image != null) 22_000L else if (capturePhoto != null) 32_000L else 15_500L
        val effectiveBudgetMs = if (budgetMs > 0L) minOf(budgetMs, defaultBudgetMs) else defaultBudgetMs
        val turnDeadlineMs = System.currentTimeMillis() + effectiveBudgetMs
        val nowStamp = " It is ${ZonedDateTime.now().format(DateTimeFormatter.ofPattern("EEEE d MMMM yyyy, HH:mm", Locale.ENGLISH))}."
        val fastTokens = if (audience == Audience.PHONE) PHONE_TOKENS else GLASSES_TOKENS
        val hasDirectText = localQuestion.isNotBlank() && !KoreanTurnPolicy.isKoreanVisualRequest(localQuestion) && image == null

        suspend fun runSearchOnlyFast(qText: String, failedOrig: String? = null): Reply {
            val cFast = (if (byPhrase || baseCfg.routingMode == RoutingMode.OCI_EXTERNAL) baseCfg.ociConfig else null) ?: ready()
            val canSearchFast = cFast.provider.search != null && !store.cannotSearch(cFast)
            if (!canSearchFast) {
                val msg = if (isKoLang) "웹 검색을 사용할 수 없는 설정입니다." else "Web search is unavailable with the current model."
                return Reply(msg, ends = true)
            }
            val fastSys = (if (audience == Audience.PHONE) PHONE_PROMPT else SYSTEM_PROMPT) +
                (if (audience == Audience.GLASSES) " The glasses are set to ${locale.getDisplayLanguage(Locale.ENGLISH)}." else "") +
                (if (note.isNotBlank()) " $note" else "") +
                (if (cFast.instructions.isNotBlank()) " " + cFast.instructions.take(300) else "") +
                nowStamp + " Answer directly using web search in 1 short spoken sentence (under 40 Korean characters, polite 존댓말, core headline/fact only)."
            val fastTurn = Turn(Toolbox(emptyList(), ""), skipFunctions = true)
            onUsage?.invoke("Brain fast: search-only ${cFast.provider.name}/${cFast.answerModel} forced=${forcedTool != null}")
            val ans = try {
                ask(cFast, fastSys, past.takeLast(MAX_EXCHANGES), qText, null, null, fastTokens, true, fastTurn, turnDeadlineMs, onTextDelta = onTextDelta, onStreamReset = onStreamReset)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                onUsage?.invoke("Brain fast search-only failed: ${e.message}")
                val fb = ToolFallback(qText, failedOrig ?: "google_search", "google_search")
                val msg = if (isKoLang) "검색 응답이 없어요. 한 번 더 검색해 볼까요?" else "Web search didn't respond. Try again?"
                return Reply(msg, ends = false, fallback = fb)
            }
            val cleaned = spoken(ans).replace(VISOR_NOTE, "").trim()
            if (cleaned.isEmpty()) {
                val fb = ToolFallback(qText, failedOrig ?: "google_search", "google_search")
                val msg = if (isKoLang) "검색 결과가 비어 있어요. 한 번 더 검색해 볼까요?" else "Web search returned nothing. Try again?"
                return Reply(msg, ends = false, fallback = fb)
            }
            return Reply(cleaned, ends = false)
        }

        suspend fun runLocationFast(): Reply {
            val fastTurn = Turn(Toolbox(emptyList(), ""), skipFunctions = true)
            val t0 = System.currentTimeMillis()
            val out = kotlinx.coroutines.withTimeoutOrNull(3_500L) {
                runTool("location", JSONObject(), fastTurn)
            }
            onUsage?.invoke("Brain fast: location (${System.currentTimeMillis() - t0}ms err=${out == null || out.isError})")
            if (out == null || out.isError) {
                val msg = if (isKoLang) "위치 응답이 없어요. 한 번 더 확인해 볼까요?" else "Location didn't respond. Try again?"
                return Reply(msg, ends = false, fallback = ToolFallback(localQuestion, "location", "location"))
            }
            val formatted = if (isKoLang) formatFastLocationKo(out.text) else null
            if (formatted != null) return Reply(formatted, ends = false)
            val cFast = (if (byPhrase || baseCfg.routingMode == RoutingMode.OCI_EXTERNAL) baseCfg.ociConfig else null) ?: ready()
            val sys = (if (audience == Audience.PHONE) PHONE_PROMPT else SYSTEM_PROMPT) + nowStamp +
                " Summarize the user's current location briefly in one spoken sentence."
            val ans = (try {
                ask(cFast, sys, emptyList(), "$localQuestion\nLocation data: ${out.text}", null, null, fastTokens, false, Turn(Toolbox(emptyList(), ""), skipFunctions = true), turnDeadlineMs)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                ""
            }).replace(VISOR_NOTE, "").trim()
            return Reply(ans.ifEmpty { out.text.substringBefore(" (").trim() }, ends = false)
        }

        if (forcedTool == "google_search" && localQuestion.isNotBlank()) {
            return@withContext runSearchOnlyFast(localQuestion, failedOrig = "google_search")
        }
        if (forcedTool == "location" || (hasDirectText && isDirectLocationQuery(localQuestion))) {
            return@withContext runLocationFast()
        }

        val useOci = byPhrase || baseCfg.routingMode == RoutingMode.OCI_EXTERNAL
        val c = (if (useOci) baseCfg.ociConfig else null) ?: ready()
        val isSynthesis = false
        // The tools never stand in the way of an answer: without them the model still answers.
        val box = try {
            hub.toolbox { _, t -> t.name != "web_search" }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Toolbox(emptyList(), "")
        }
        val turn = Turn(box, image, glasses?.described(), canEnd, capturePhoto, cameraAction, appTools.tools(), synthesis = isSynthesis)
        turn.userText = localQuestion
        val baseSystem = (if (audience == Audience.PHONE) PHONE_PROMPT else SYSTEM_PROMPT) +
            (if (audience == Audience.GLASSES) " The glasses are set to ${locale.getDisplayLanguage(Locale.ENGLISH)}." else "") +
            (if (isSynthesis) SYNTHESIS_PROMPT else "") +
            memoryPrompt() +
            (if (canEnd) END_PROMPT else "") +
            turn.box.prompt +
            (if ((image != null || capturePhoto != null) && turn.box.tools.isNotEmpty()) PHOTO_PROMPT else "")
        fun systemFor(withAudio: Boolean) = baseSystem +
            (if (withAudio) audioPrompt() else "") +
            (if (note.isNotBlank()) " $note" else "") +
            (if (c.instructions.isNotBlank()) " " + c.instructions.take(300) else "") +
            nowStamp
        val recent = past.takeLast(MAX_EXCHANGES)
        val tokens = if (audience == Audience.PHONE) PHONE_TOKENS else GLASSES_TOKENS
        val search = c.webSearch && c.provider.search != null && !store.cannotSearch(c)
        val hasTranscript = question.isNotBlank() || fallbackQuestion.isNotBlank()
        val sentAudio = audio?.takeIf { !hasTranscript && c.provider.audio && !store.cannotHear(c) }
        var usedAudio = sentAudio != null
        val prompt = if (usedAudio) question.ifBlank { AUDIO_TURN_TEXT } else question.ifBlank { fallbackQuestion }
        check(usedAudio || prompt.isNotBlank()) { "no question was heard" }
        fun attemptedConfigForCapability(): AssistantConfig {
            val attempted = lastAttemptedModel.trim()
            return if (attempted.isNotEmpty()) c.copy(keySwitchMode = KeySwitchMode.MANUAL_PAID, model = attempted) else c
        }
        onUsage?.invoke("Brain start: ${c.provider.name}/${c.answerModel} img=${image != null} cap=${capturePhoto != null} srch=$search tools=${turn.box.tools.size} free=${c.isManualFree} budget=${effectiveBudgetMs}ms")
        suspend fun tryAsk(sys: String, q: String, wav: ByteArray?, withSearch: Boolean): String = try {
            ask(c, sys, recent, q, image, wav, tokens, withSearch, turn, turnDeadlineMs, onTextDelta = onTextDelta, onStreamReset = onStreamReset)
        } catch (error: IllegalStateException) {
            // A model that refuses the search still answers without it, and the settings say so. Not after a tool ran:
            // asking again would run it twice.
            val refused = error as? ModelRefused
            if (!withSearch || turn.toolsRan || refused?.why != null || !SEARCH_REFUSED.containsMatchIn(error.message.orEmpty())) throw error
            val failedCfg = attemptedConfigForCapability()
            onStreamReset?.invoke()
            ask(c, sys, recent, q, image, wav, tokens, false, turn, turnDeadlineMs, onTextDelta = onTextDelta, onStreamReset = onStreamReset).also { store.markCannotSearch(failedCfg) }
        }
        val said = try {
            tryAsk(systemFor(usedAudio), prompt, sentAudio, search)
        } catch (error: IllegalStateException) {
            val refused = error as? ModelRefused
            if (!usedAudio || turn.toolsRan || refused?.why != null || !SEARCH_REFUSED.containsMatchIn(error.message.orEmpty())) throw error
            store.markCannotHear(attemptedConfigForCapability())
            usedAudio = false
            val fallback = question.ifBlank { fallbackQuestion }.trim()
            if (fallback.isEmpty()) throw error
            tryAsk(systemFor(false), fallback, null, search && !store.cannotSearch(c))
        }
        turn.pendingFallback?.let { fb ->
            val msg = fallbackPromptFor(fb.failedTool, isKoLang)
            return@withContext Reply(msg, actions = turn.actions, ends = false, fallback = fb, heardAudio = usedAudio)
        }
        val searched = search && !store.cannotSearch(c)
        var text = (if (searched) spoken(said) else said).replace(VISOR_NOTE, "").trim()
        if (text.isEmpty() && turn.toolsRan && turnDeadlineMs - System.currentTimeMillis() >= 2_000L) {
            val retryQ = question.ifBlank { fallbackQuestion }.trim()
            if (retryQ.isNotEmpty()) {
                val emptyTurn = Turn(Toolbox(emptyList(), ""), photo = null, glasses = null, capturePhoto = null, cameraAction = null, apps = emptyList())
                val retrySaid = runCatching { ask(c, systemFor(false), recent, retryQ, (turn.photo ?: image), null, tokens, false, emptyTurn, turnDeadlineMs) }.getOrDefault("")
                text = retrySaid.replace(VISOR_NOTE, "").trim()
            }
        }
        if (text.isEmpty() && turn.actions.isEmpty()) {
            val msg = if (locale.language == "ko") "잘 이해하지 못했어요. 다시 말씀해 주세요." else "I didn't catch that. Please say it again."
            onUsage?.invoke("Brain empty answer -> reprompt")
            Reply(msg, turn.remembered, turn.actions, false, heardAudio = usedAudio)
        } else {
            Reply(text, turn.remembered, turn.actions, turn.ends, heardAudio = usedAudio)
        }
    }

    /** One sentence for the wearer, in [locale]'s language, written from [what]; outside the conversation. */
    suspend fun phrase(what: String, locale: Locale): String = withContext(Dispatchers.IO) {
        val c = ready()
        val system = "You write one short sentence that smart glasses speak to their wearer, in " +
            "${locale.getDisplayLanguage(Locale.ENGLISH)}. Answer with that sentence only."
        write(c, c.answerModel, system, what, 200)
    }

    /** A day's lines for the diary, in [locale]'s language, from [exchanges] in order; with the lines' own model if one is set. */
    private val daySummaryEnabled = false

    suspend fun dayLines(exchanges: String, locale: Locale): String = withContext(Dispatchers.IO) {
        if (!daySummaryEnabled) return@withContext ""
        val c = ready()
        val system = "You keep the diary of a person who wears smart glasses with a voice assistant. From the day's " +
            "exchanges with the assistant, write the day's entry: one to three short sentences in " +
            "${locale.getDisplayLanguage(Locale.ENGLISH)}, in the second person (\"You asked about...\"), dry and precise, " +
            "naming the actual subjects, places and things looked at, in the order they came. No times, no greeting, no " +
            "judgement, no markdown. Answer with the entry only."
        write(c, c.linesModel.ifBlank { c.answerModel }, system, compactDayLinesInput(exchanges), 300)
    }

    private fun compactDayLinesInput(raw: String, maxChars: Int = 4_000): String {
        val trimmed = raw.trim()
        if (trimmed.length <= maxChars) return trimmed
        val lines = trimmed.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { if (it.length > 160) it.take(157) + "..." else it }
            .joinToString("\n")
        if (lines.length <= maxChars) return lines
        val headBudget = (maxChars * 0.4).toInt()
        val tailBudget = maxChars - headBudget - 5
        val headRaw = lines.take(headBudget)
        val tailRaw = lines.takeLast(tailBudget)
        val head = headRaw.substringBeforeLast('\n', headRaw)
        val tail = tailRaw.substringAfter('\n', tailRaw)
        return "$head\n...\n$tail"
    }

    /** Lightweight text-only translation for fixed-language offline-STT translate mode (zero audio tokens). */
    @Volatile private var lastTranslateInputNorm: String = ""
    @Volatile private var lastTranslateAtMs: Long = 0L

    internal suspend fun translateFast(text: String, sourceLang: String, targetLang: String): String = withContext(Dispatchers.IO) {
        val clean = text.trim()
        val norm = clean.lowercase().replace(Regex("""[^\p{L}\p{N}]+"""), "")
        if (norm.length < 2) return@withContext ""
        if (norm in setOf("음음", "어어", "아아", "흠흠", "あの", "あのう", "うーん", "えっと", "えーと", "uh", "um", "hmm")) return@withContext ""
        val now = System.currentTimeMillis()
        if (norm == lastTranslateInputNorm && (now - lastTranslateAtMs) < 3_500L) return@withContext ""
        lastTranslateInputNorm = norm
        lastTranslateAtMs = now
        val c = ready()
        val fastModel = when {
            c.provider == Provider.GEMINI -> c.linesModel.ifBlank { "gemini-3.5-flash-lite" }
            else -> c.linesModel.ifBlank { c.answerModel }
        }
        val sys = "Translate from $sourceLang into natural spoken $targetLang only. " +
            "Output only the short, direct translation with no commentary, quotes, or markdown. " +
            "Omit standalone fillers/interjections (such as 음, 아, 오, 에, 응, あの, うん). " +
            "If the ASR input has minor typos or misheard words, infer the likely meaning and translate it naturally. " +
            "Output [SKIP] ONLY if the input is already in $targetLang or is purely a standalone filler."
        val callT0 = System.currentTimeMillis()
        val raw = try {
            write(c, fastModel, sys, clean, 120).also {
                val ms = System.currentTimeMillis() - callT0
                if (ms >= 1_200L) onUsage?.invoke("translateFast slow: $fastModel ${ms}ms")
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            onUsage?.invoke("translateFast err: $fastModel ${e.javaClass.simpleName}: ${e.message?.take(80)}")
            if (c.answerModel.isBlank() || c.answerModel.equals(fastModel, ignoreCase = true)) throw e
            write(c, c.answerModel, sys, clean, 120).also {
                onUsage?.invoke("translateFast fallback: ${c.answerModel} ${System.currentTimeMillis() - callT0}ms")
            }
        }.trim()
        if (raw.equals("[SKIP]", ignoreCase = true) || raw.isBlank()) "" else raw
    }

    /** The instructions, tool declarations and runner a live audio-to-audio session shares with text answers. */
    internal suspend fun liveTools(
        locale: Locale,
        note: String,
        glasses: GlassesToolbox? = null,
        hasCamera: Boolean = false,
        capturePhoto: (suspend () -> ByteArray?)? = null,
        cameraAction: (suspend (CameraAction) -> Boolean)? = null,
        includeTools: Boolean = true,
        setCameraResolution: (suspend (action: String, confirmed: Boolean) -> LiveToolOutcome)? = null,
        readOriginalPhoto: (suspend (confirmed: Boolean) -> LiveToolOutcome)? = null,
        identifyPlace: (suspend (signText: String, radiusMeters: Int) -> LiveToolOutcome)? = null,
        checkPrice: (suspend (query: String, kind: String) -> LiveToolOutcome)? = null,
        clockAction: (suspend (action: String, seconds: Int, hour: Int, minute: Int, label: String) -> LiveToolOutcome)? = null,
        webLookup: (suspend (query: String) -> LiveToolOutcome)? = null,
    ): LiveToolset = withContext(Dispatchers.IO) {
        if (!includeTools) {
            val emptyBox = Toolbox(emptyList(), "")
            return@withContext LiveToolset(note, JSONArray(), JSONArray()) { rawName, input, latestFrame, userText ->
                withContext(Dispatchers.IO) {
                    val name = rawName.removePrefix("$NAMESPACE.").removePrefix("${NAMESPACE}__")
                    val turn = Turn(emptyBox, photo = latestFrame, glasses = null, capturePhoto = null, cameraAction = null, apps = emptyList())
                    turn.userText = userText
                    turn.requireTranscriptForGuardedTools = true
                    val out = runTool(name, input, turn)
                    LiveToolOutcome(out, null, emptyList(), emptyList())
                }
            }
        }
        val c = config()
        val effWebLookup = if (c.liveWebSearch) webLookup else null
        val liveMemoNames = setOf("save_memo", "list_memos", "search_memos", "delete_memo")
        val liveOciNames = liveMemoNames + "manage_schedule"
        val box = kotlinx.coroutines.withTimeoutOrNull(1_500L) {
            try {
                hub.toolbox { _, t -> t.name in liveOciNames }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Toolbox(emptyList(), "")
            }
        } ?: Toolbox(emptyList(), "")
        val apps = emptyList<AppTool>()
        val described = null
        val seed = Turn(box, glasses = described, capturePhoto = capturePhoto, cameraAction = cameraAction, apps = apps)
        val allowedLiveTools = setOf(PHOTO_TOOL, "take_photo", "record_video", "record_hyperlapse", "stop_recording", "weather", "location", "get_route", "start_navigation", "navigation_status", "stop_navigation", "media_control")
        val allSpecs = specs(c, seed).filter { (name, _, _) -> name in allowedLiveTools || box.find(name)?.tool?.name in liveOciNames }
        val hasSaveMemo = allSpecs.any { box.find(it.first)?.tool?.name == "save_memo" }
        val manageScheduleTool = allSpecs.firstOrNull { box.find(it.first)?.tool?.name == "manage_schedule" }?.first
        val replyLang = if (locale.language == "ko") "Korean" else locale.getDisplayLanguage(Locale.ENGLISH).ifBlank { "Korean" }
        val system = "You are Visor on smart glasses. Reply in $replyLang in 1 short spoken sentence under 40 Korean characters unless asked for detail (always polite 존댓말 '-요'/'-습니다', never 반말). For completed actions (save/delete/timer/alarm/schedule/media), confirm in 1-3 words only (e.g. '저장했습니다.', '타이머를 맞췄습니다.'). " +
            "Now: ${ZonedDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ENGLISH))}. " +
            "Distinguish '주소' by context: for a website, app, store, or online service just discussed (e.g. '거기 주소', '주소 링크', 'URL'), use web_lookup or the URL in context and NEVER call location (GPS). Call location ONLY for physical street addresses or current GPS location. Call location for current address/coordinates, get_route for travel time or distance from here to any destination worldwide (leave origin empty for current GPS), start_navigation ONLY when the wearer explicitly asks to start turn-by-turn guidance in this turn (never for distance/time questions—use get_route—or unclear speech), navigation_status for remaining time/next turn, and stop_navigation to end guidance. Invoke navigation/location tools silently without speaking a filler sentence first, then answer once after the result arrives. NEVER call location unprompted, and never say you lack location without calling the tool first. " +
            "When a tool call (such as location or weather) is needed, emit the tool call immediately without speaking an apology or filler first, wait for the tool result, and answer once clearly. Reuse any location or address already obtained in this session for follow-up questions about directions or nearby places. " +
            (if (capturePhoto != null) "When live video frames are already streaming from the glasses, answer visual questions directly from those frames and do NOT call look_at_view. NEVER guess, invent, or fabricate text, titles, numbers, or document content that are too small or blurry to read clearly—if you cannot read every word clearly from the live stream, do NOT capture a photo automatically; ask briefly '잘 안 보여요. 720p로 화질을 올려서 확인해 볼까요?' and call read_original_photo(confirmed=true) ONLY after the wearer agrees. Call look_at_view ONLY when no live video frames are streaming and the wearer asks to see, read, translate, or analyze what is in front of them; call it at most once per question. Call take_photo, record_video, or record_hyperlapse ONLY when the wearer explicitly asks to shoot/record media to save without analysis (never on unclear speech or visual questions). " else "") +
            (if (setCameraResolution != null) "At default 360p, tiny or blurry text/numbers cannot be read reliably. NEVER guess unreadable text. If the wearer asks about something whose text is too small or blurry to read clearly, do NOT call read_original_photo(confirmed=true) without asking first—ask briefly '잘 안 보여요. 720p로 화질을 올려서 확인해 볼까요?' and call read_original_photo(confirmed=true) ONLY after the wearer confirms or explicitly asks to raise resolution / read small text (when live camera is on, this boosts to 720p with 30s idle auto-restore and runs OCR; when off, it uses fast Bluetooth capture; never use take_photo to read text). Call read_original_photo at most once per question. Call set_camera_resolution(action='boost'|'normal', confirmed=true) only when the wearer explicitly asks to raise, keep, or lower live stream resolution directly. " else "") +
            (if (identifyPlace != null) "When the wearer asks what building, shop, or place they are looking at (e.g. '저 건물 뭐야', '여기 어디야'), read any visible signboard/building text in the current frame and call identify_place(sign_text=...) silently first, then cross-check the GPS address and nearby POI candidates against the visible facade/signage. Do NOT guess if GPS is coarse or candidates do not match. If signs look blurry or tiny, ask '잘 안 보여요. 720p로 화질을 올려서 확인해 볼까요?' first and call read_original_photo(confirmed=true) only after confirmation. " else "") +
            (if (hasSaveMemo) "ONLY when the wearer explicitly commands in this turn to save a memo (e.g. '저장해 줘', '메모해 줘', '남겨 줘')—NEVER from questions, complaints, unclear speech, ambient noise, or mere mentions of '사진'/'메모'/'저장'. If the wearer asks for a text or URL memo without asking for a photo, save the requested text/URL directly with save_memo (do NOT call read_original_photo or location). Only for an explicit photo/view memo: (0) If read_original_photo is available with no recent 720p OCR frame captured yet, call read_original_photo(confirmed=true) first before save_memo. (1) If readable text exists, write ONLY the organized readable text (verbatim OCR, numbers, dates, prices, key items) in content without scenery descriptions. (2) If NO readable text exists, call location first and save ONLY location plus current date and time. After save_memo succeeds (and ONLY if it did not return an error/guard block), reply ONLY '저장했습니다.'. NEVER claim a memo was saved or deleted when a tool returns an error. Call delete_memo ONLY when the wearer explicitly asks to delete a memo in this turn. Use list_memos, search_memos, and delete_memo to manage memos. " else "") +
            "Use calendar for today's or upcoming schedule, play_media to start a specific song/artist/podcast (media_control only pauses/resumes/skips), now_playing for the current track, and phone_status for phone battery, charging, network, or ringer/DND state. " +
            (if (checkPrice != null) "When asked for a product's price, lowest price, price comparison, or used/market rate (e.g. '이거 얼마야', '최저가 얼마', '중고 시세'), FIRST confirm the exact product name, model number, and capacity/option (ask '잘 안 보여요. 720p로 화질을 올려서 확인해 볼까요?' first if blurry, then call read_original_photo(confirmed=true) after confirmation), then call check_price(query=..., kind='retail'|'used'|'market') silently before answering. State ONLY the price range in 1 short sentence under 35 Korean characters without extra disclaimers, and never invent numbers. " else "") +
            (if (effWebLookup != null) "When asked for current web facts, store hours, news, or prices that location/get_route/weather cannot answer, call web_lookup(query=...) silently and answer briefly; NEVER call web_lookup for routes, distances, navigation, location, weather, or unclear speech. " else "") +
            (if (clockAction != null) "When asked to set a timer (e.g. '3분 타이머'), set an alarm (e.g. '내일 7시 알람'), or open timers/alarms, call clock(action='set_timer'|'set_alarm'|'show_timers'|'show_alarms', ...) immediately and never claim it is set without calling the tool. " else "") +
            (if (manageScheduleTool != null) "For persistent OCI alarms and schedules with Telegram reminders (list, add, toggle ON/OFF or done, delete — e.g. '내 일정 목록', '알람 삭제', '스케줄 등록'), call $manageScheduleTool(action='list'|'add_alarm'|'toggle_alarm'|'delete_alarm'|'add_schedule'|'toggle_schedule'|'delete_schedule', ...). For toggle/delete, call action='list' first to confirm the exact id if unknown. Use clock for immediate phone timers/ringing alarms, calendar for reading phone calendars, and $manageScheduleTool for OCI alarms/schedules with reminders. " else "") +
            "Never repeat generic greetings, speak unprompted fillers when no clear question was asked, or invent unrelated topics. If a question is unclear, briefly ask the wearer to repeat. " +
            (if (note.isNotBlank()) note.take(260) else "")
        val openAi = JSONArray()
        val gemini = JSONArray()
        for ((name, help, schema) in allSpecs) {
            openAi.put(
                JSONObject().put("type", "function").put("name", name).put("description", help)
                    .put("parameters", JSONObject(schema.toString()).apply { remove("\$schema") }),
            )
            gemini.put(JSONObject().put("name", name).put("description", help.take(MAX_TOOL_HELP)).apply { geminiSchema(schema)?.let { put("parameters", it) } })
        }
        if (setCameraResolution != null) {
            val resSchema = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put("action", JSONObject().put("type", "string").put("description", "boost to raise to 720p (fallback 504p) temporarily, or normal to restore 360p."))
                        .put("confirmed", JSONObject().put("type", "boolean").put("description", "true ONLY after the wearer confirmed or explicitly requested raising/resetting resolution.")),
                )
                .put("required", JSONArray().put("action").put("confirmed"))
            val resHelp = "Temporarily raise Live AI camera from 360p to 720p (fallback 504p) for small text after wearer confirmation, or restore to 360p. Auto-restores after 30s idle."
            openAi.put(
                JSONObject().put("type", "function").put("name", "set_camera_resolution").put("description", resHelp)
                    .put("parameters", JSONObject(resSchema.toString())),
            )
            gemini.put(
                JSONObject().put("name", "set_camera_resolution").put("description", resHelp.take(MAX_TOOL_HELP))
                    .apply { geminiSchema(JSONObject(resSchema.toString()))?.let { put("parameters", it) } },
            )
        }
        if (readOriginalPhoto != null) {
            val ocrSchema = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put("confirmed", JSONObject().put("type", "boolean").put("description", "true ONLY after the wearer confirmed raising to 720p / checking closely or explicitly asked in this turn to read small text / save a photo memo; otherwise false.")),
                )
                .put("required", JSONArray().put("confirmed"))
            val ocrHelp = "Boost live camera to 720p (fallback 504p, 30s idle auto-restore) for OCR readout or a requested photo memo; if live camera is off, uses fast Bluetooth capture. Use confirmed=true ONLY after wearer confirms or explicitly asks; otherwise false. Not save-only take_photo."
            openAi.put(
                JSONObject().put("type", "function").put("name", "read_original_photo").put("description", ocrHelp)
                    .put("parameters", JSONObject(ocrSchema.toString())),
            )
            gemini.put(
                JSONObject().put("name", "read_original_photo").put("description", ocrHelp.take(MAX_TOOL_HELP))
                    .apply { geminiSchema(JSONObject(ocrSchema.toString()))?.let { put("parameters", it) } },
            )
        }
        if (identifyPlace != null) {
            val idSchema = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put("sign_text", JSONObject().put("type", "string").put("description", "Visible signboard, store, building, or street-sign text read from the camera view. Leave empty if none is readable."))
                        .put("radius_meters", JSONObject().put("type", "integer").put("description", "Search radius in meters (default 120, range 30-250).")),
                )
            val idHelp = "Identify the building, shop, or place in front of the wearer using current GPS address and nearby map POIs, optionally matching visible sign_text."
            openAi.put(
                JSONObject().put("type", "function").put("name", "identify_place").put("description", idHelp)
                    .put("parameters", JSONObject(idSchema.toString())),
            )
            gemini.put(
                JSONObject().put("name", "identify_place").put("description", idHelp.take(MAX_TOOL_HELP))
                    .apply { geminiSchema(JSONObject(idSchema.toString()))?.let { put("parameters", it) } },
            )
        }
        if (checkPrice != null) {
            val priceSchema = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put("query", JSONObject().put("type", "string").put("description", "Exact product name, model number, and capacity/option (prefer Korean for KR market)."))
                        .put("kind", JSONObject().put("type", "string").put("description", "retail (new online lowest price), used (secondhand market rate), or market (general price range).")),
                )
                .put("required", JSONArray().put("query").put("kind"))
            val priceHelp = "Look up grounded current product prices: retail (new online lowest price), used (secondhand rate), or market (general price range)."
            openAi.put(
                JSONObject().put("type", "function").put("name", "check_price").put("description", priceHelp)
                    .put("parameters", JSONObject(priceSchema.toString())),
            )
            gemini.put(
                JSONObject().put("name", "check_price").put("description", priceHelp.take(MAX_TOOL_HELP))
                    .apply { geminiSchema(JSONObject(priceSchema.toString()))?.let { put("parameters", it) } },
            )
        }
        if (clockAction != null) {
            val clockSchema = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put("action", JSONObject().put("type", "string").put("description", "set_timer, set_alarm, show_timers, or show_alarms."))
                        .put("seconds", JSONObject().put("type", "integer").put("description", "Duration in seconds for set_timer (1-86400, e.g. 180 for 3 minutes)."))
                        .put("hour", JSONObject().put("type", "integer").put("description", "Hour in 24h format (0-23) for set_alarm."))
                        .put("minute", JSONObject().put("type", "integer").put("description", "Minute (0-59) for set_alarm."))
                        .put("label", JSONObject().put("type", "string").put("description", "Optional short label for the timer or alarm.")),
                )
                .put("required", JSONArray().put("action"))
            val clockHelp = "Set a countdown timer or alarm in the phone Clock app (set_timer, set_alarm), or open timers/alarms screen (show_timers, show_alarms)."
            openAi.put(
                JSONObject().put("type", "function").put("name", "clock").put("description", clockHelp)
                    .put("parameters", JSONObject(clockSchema.toString())),
            )
            gemini.put(
                JSONObject().put("name", "clock").put("description", clockHelp.take(MAX_TOOL_HELP))
                    .apply { geminiSchema(JSONObject(clockSchema.toString()))?.let { put("parameters", it) } },
            )
        }
        if (effWebLookup != null) {
            val webSchema = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put("query", JSONObject().put("type", "string").put("description", "Concise search query (prefer Korean for KR places/facts).")),
                )
                .put("required", JSONArray().put("query"))
            val webHelp = "Web search for current facts, hours, news, or prices. Not for routes, distances, location, or weather."
            openAi.put(
                JSONObject().put("type", "function").put("name", "web_lookup").put("description", webHelp)
                    .put("parameters", JSONObject(webSchema.toString())),
            )
            gemini.put(
                JSONObject().put("name", "web_lookup").put("description", webHelp.take(MAX_TOOL_HELP))
                    .apply { geminiSchema(JSONObject(webSchema.toString()))?.let { put("parameters", it) } },
            )
        }
        LiveToolset(
            system,
            openAi,
            gemini,
            shouldWaitForTranscript = { rawName, text ->
                val normName = rawName.removePrefix("$NAMESPACE.").removePrefix("${NAMESPACE}__")
                needsTranscriptWait(normName, box.find(normName)?.tool?.name, text)
            },
        ) { rawName, input, latestFrame, userText ->
            withContext(Dispatchers.IO) {
                val name = rawName.removePrefix("$NAMESPACE.").removePrefix("${NAMESPACE}__")
                if (name == "set_camera_resolution" && setCameraResolution != null) {
                    return@withContext setCameraResolution(
                        input.optString("action", "boost").trim().lowercase(Locale.ROOT),
                        input.optBoolean("confirmed", false),
                    )
                }
                if (name == "read_original_photo" && readOriginalPhoto != null) {
                    val requestedConfirmed = input.optBoolean("confirmed", false)
                    val effectiveConfirmed = requestedConfirmed && isStillCaptureConfirmed(userText)
                    if (requestedConfirmed && !effectiveConfirmed) {
                        onUsage?.invoke("Live AI guard: requiring confirmation before read_original_photo userText=\"${userText.take(60)}\"")
                    }
                    return@withContext readOriginalPhoto(effectiveConfirmed)
                }
                if (name == "identify_place" && identifyPlace != null) {
                    return@withContext identifyPlace(
                        input.optString("sign_text", "").trim(),
                        input.optInt("radius_meters", 120),
                    )
                }
                if (name == "check_price" && checkPrice != null) {
                    return@withContext checkPrice(
                        input.optString("query", "").trim(),
                        input.optString("kind", "retail").trim().lowercase(Locale.ROOT),
                    )
                }
                if (name == "clock" && clockAction != null) {
                    return@withContext clockAction(
                        input.optString("action", "set_timer").trim().lowercase(Locale.ROOT),
                        input.optInt("seconds", 0),
                        input.optInt("hour", -1),
                        input.optInt("minute", 0),
                        input.optString("label", "").trim(),
                    )
                }
                if (name == "web_lookup" && effWebLookup != null) {
                    return@withContext effWebLookup(input.optString("query", "").trim())
                }
                var effectivePhoto = latestFrame
                var capturedForTool: ByteArray? = null
                val mcpName = box.find(name)?.tool?.name
                if (isSaveMemoTool(name, mcpName) && capturePhoto != null &&
                    toolIntentBlockReason(name, mcpName, "", userText, requireTranscript = true) == null
                ) {
                    val wantsVisualMemo = effectivePhoto != null ||
                        Regex("""사진|찍|화면|보이는|보고|앞에|눈앞|이거|저거|영수증|카드|간판|문서|글씨|라벨""").containsMatchIn(userText)
                    val curLong = effectivePhoto?.let { bytes ->
                        val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        runCatching { android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) }
                        maxOf(opts.outWidth, opts.outHeight)
                    } ?: 0
                    if (wantsVisualMemo && curLong < 1000) {
                        runCatching { capturePhoto() }.getOrNull()?.let { hi ->
                            effectivePhoto = hi
                            capturedForTool = hi
                        }
                    }
                }
                val turn = Turn(box, photo = effectivePhoto, glasses = described, capturePhoto = capturePhoto, cameraAction = cameraAction, apps = apps)
                turn.userText = userText
                turn.requireTranscriptForGuardedTools = true
                turn.appNames.putAll(seed.appNames)
                val out = runTool(name, input, turn)
                val outPhoto = when {
                    out.isError -> null
                    name == PHOTO_TOOL -> turn.photo
                    capturedForTool != null -> capturedForTool
                    else -> null
                }
                LiveToolOutcome(out, outPhoto, turn.remembered, turn.actions)
            }
        }
    }

    internal suspend fun analyzeStillForLive(
        image: ByteArray,
        locale: Locale = Locale.KOREAN,
    ): String = withContext(Dispatchers.IO) {
        val baseCfg = config()
        val c = (if (baseCfg.routingMode == RoutingMode.OCI_EXTERNAL) baseCfg.ociConfig else null)
            ?: runCatching { ready() }.getOrNull()
            ?: return@withContext ""
        val lang = if (locale.language == "ko") "Korean" else locale.getDisplayLanguage(Locale.ENGLISH).ifBlank { "Korean" }
        val sys = "You are a high-resolution OCR and visual reader for smart glasses. " +
            "Transcribe ALL clearly legible text, numbers, dates, prices, names, and labels in the image verbatim without guessing blurry characters. " +
            "Add a 1-line factual summary in $lang of what document/card/object is shown."
        val q = "Read all legible text verbatim and briefly identify what is shown."
        val deadline = System.currentTimeMillis() + 12_000L
        val emptyTurn = Turn(Toolbox(emptyList(), ""), photo = image, skipFunctions = true)
        runCatching {
            ask(c, sys, emptyList(), q, image, null, PHONE_TOKENS, false, emptyTurn, deadline)
                .replace(VISOR_NOTE, "")
                .trim()
        }.getOrElse { err ->
            onUsage?.invoke("Live high-res OCR helper failed: ${err.message}")
            ""
        }
    }

    internal suspend fun checkPrice(
        query: String,
        kind: String = "retail",
        locale: Locale = Locale.KOREAN,
    ): ToolResult = withContext(Dispatchers.IO) {
        val cleanQuery = query.trim().take(100)
        if (cleanQuery.isEmpty()) {
            return@withContext ToolResult("Missing product query. Read or confirm the exact product name, model number, and capacity/option first.", true)
        }
        val normKind = when (kind.trim().lowercase(Locale.ROOT)) {
            "used", "secondhand", "중고" -> "used"
            "market", "average", "시세" -> "market"
            else -> "retail"
        }
        val raw = config()
        val chatCfg = if (isFreeFirstConfig(raw)) raw else raw.activeChatConfig
        if (chatCfg.provider.search != WebSearch.GEMINI || store.cannotSearch(chatCfg) || !chatCfg.hasModel) {
            return@withContext ToolResult(
                "Dedicated Gemini search is unavailable for the current chat config (${chatCfg.provider.name}). Fall back to built-in googleSearch right now for '$cleanQuery' instead of guessing.",
                true,
            )
        }
        val paidMain = chatCfg.answerModel.trim().removePrefix("models/")
        val paidLines = chatCfg.linesModel.trim().removePrefix("models/")
        val freeMain = chatCfg.freeModel.trim().removePrefix("models/")
        val baseModel = paidMain.ifBlank { paidLines }.ifBlank { freeMain }
        if (baseModel.isBlank()) {
            return@withContext ToolResult(
                "No Gemini search model is configured. Fall back to built-in googleSearch right now for '$cleanQuery' instead of guessing.",
                true,
            )
        }
        val today = ZonedDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ENGLISH))
        val isKo = locale.language == "ko" || cleanQuery.any { it in '가'..'힣' }
        val replyLang = if (locale.language == "ko") "Korean" else locale.getDisplayLanguage(Locale.ENGLISH).ifBlank { "Korean" }
        val kindGuide = when (normKind) {
            "used" -> if (isKo) {
                "Search current used market prices in South Korea (e.g. '$cleanQuery 중고 시세', 당근/번개장터/중고나라). Exclude broken/parts-only/empty-box listings unless requested. Report typical price range by condition or storage capacity."
            } else {
                "Search current used/secondhand market prices for '$cleanQuery used price'. Exclude parts-only/broken listings. Report typical price range by condition."
            }
            "market" -> if (isKo) {
                "Search current market price and launch/retail price for '$cleanQuery 가격 시세'. Briefly separate new retail range from used range if both appear clearly."
            } else {
                "Search current market price and typical retail/MSRP for '$cleanQuery price'. Separate new and used ranges clearly if both appear."
            }
            else -> if (isKo) {
                "Search current Korean new online retail lowest prices (e.g. '$cleanQuery 다나와 최저가', 에누리/네이버/오픈마켓/공식몰). Exclude mismatched capacities, cases, films, cables, rentals, used/refurbished items, and carrier-contract traps unless requested. State the lowest price range and 2-4 notable sellers/malls if found."
            } else {
                "Search current online retail lowest prices for '$cleanQuery lowest price'. Exclude mismatched capacities, accessories, refurbished/used listings unless requested. State the lowest price range and 2-4 notable retailers if found."
            }
        }
        val sys = "You are a price research helper. Today is $today. Always use Google Search before answering. Reply in $replyLang in 1 short plain-text sentence (under 45 Korean characters, no markdown, no URLs) with only the verified price range. Never invent prices; if missing, say so briefly."
        val prompt = "Product: $cleanQuery\nType: $normKind\n$kindGuide"
        val baseBody = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sys))))
            .put("contents", JSONArray().put(geminiTurn("user", JSONArray().put(JSONObject().put("text", prompt)))))
            .put("tools", JSONArray().put(JSONObject().put("googleSearch", JSONObject())))
            .put("generationConfig", JSONObject().put("temperature", 0.1).put("maxOutputTokens", 1024))
        val panelBase = FreeUsageReporter.resolvePanelBase(chatCfg.baseUrl, chatCfg.phraseBaseUrl)
        val freeFirst = isFreeFirstConfig(chatCfg)
        val (res, meta) = try {
            ApiKeyFailover.execute(chatCfg) { k ->
                val kt = k.trim()
                val freeKey = (!freeFirst && chatCfg.isManualFree) ||
                    (chatCfg.freeApiKey.isNotBlank() && kt == chatCfg.freeApiKey.trim()) ||
                    (chatCfg.backupApiKey.isNotBlank() && kt == chatCfg.backupApiKey.trim())
                val effectiveModel = if (freeKey && (freeFirst || !chatCfg.isManualFree) && freeMain.isNotEmpty()) {
                    freeMain
                } else {
                    baseModel
                }
                val reqBody = withThinkingFor(baseBody, effectiveModel, preferLowOnly = true)
                val targetUrl = "$GEMINI_API/models/$effectiveModel:generateContent"
                val t0 = System.currentTimeMillis()
                try {
                    val out = post(targetUrl, mapOf("x-goog-api-key" to kt), reqBody, readTimeoutMs = 9_500)
                    Pair(out, Triple(System.currentTimeMillis() - t0, freeKey, effectiveModel))
                } catch (e: ModelRefused) {
                    val fullErr = e.detail.ifBlank { e.message.orEmpty() }
                    val failTier = if (freeKey) "free" else "paid"
                    onUsage?.invoke("Live AI check_price err ($failTier/$effectiveModel ${System.currentTimeMillis() - t0}ms): HTTP ${e.code} ${fullErr.take(180)}")
                    if (freeKey && panelBase.isNotEmpty() && (e.code == 429 || e.why == Refusal.LIMIT)) {
                        val qScope = FreeUsageReporter.inferExhaustedScope(fullErr)
                        FreeUsageReporter.report(
                            panelBase,
                            tokens = 0,
                            requests = if (qScope == "turn") 1 else 0,
                            exhausted = true,
                            authToken = chatCfg.phraseApiKey,
                            exhaustedScope = qScope,
                            detail = "src=check_price ex kind=$normKind",
                        )
                    }
                    throw e
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            onUsage?.invoke("Live AI check_price failed (kind=$normKind q='$cleanQuery'): ${e.message?.take(160)}")
            return@withContext ToolResult(
                "Dedicated price search failed (${e.message?.take(80) ?: e.javaClass.simpleName}). Do NOT invent a price; retry once with built-in googleSearch if available, or state honestly that current pricing could not be checked.",
                true,
            )
        }
        val (callMs, isFreeKey, effectiveModel) = meta
        val tier = if (isFreeKey) "free" else "paid"
        val u = res.optJSONObject("usageMetadata")
        val pTok = u?.optInt("promptTokenCount", 0) ?: 0
        val cTok = u?.optInt("candidatesTokenCount", 0) ?: 0
        val thTok = u?.optInt("thoughtsTokenCount", 0) ?: 0
        val tok = u?.optInt("totalTokenCount", 0) ?: 0
        if (isFreeKey && panelBase.isNotEmpty()) {
            FreeUsageReporter.report(
                panelBase,
                tokens = tok,
                requests = 1,
                exhausted = false,
                authToken = chatCfg.phraseApiKey,
                detail = "src=check_price kind=$normKind in=$pTok out=$cTok th=$thTok tot=$tok ms=$callMs",
            )
        }
        val cand = res.optJSONArray("candidates")?.optJSONObject(0)
        val parts = cand?.optJSONObject("content")?.optJSONArray("parts")
        val ansBuf = StringBuilder()
        if (parts != null) {
            for (i in 0 until parts.length()) {
                val p = parts.optJSONObject(i) ?: continue
                if (p.optBoolean("thought", false)) continue
                val t = p.optString("text")
                if (t.isNotEmpty()) ansBuf.append(t)
            }
        }
        val answer = ansBuf.toString().replace(Regex("\\s+"), " ").trim()
        val gm = cand?.optJSONObject("groundingMetadata")
        val queries = ArrayList<String>()
        gm?.optJSONArray("webSearchQueries")?.let { arr ->
            for (i in 0 until arr.length()) {
                val sq = arr.optString(i).trim()
                if (sq.isNotEmpty()) queries += sq
            }
        }
        val sources = ArrayList<String>()
        val seenSrc = LinkedHashSet<String>()
        gm?.optJSONArray("groundingChunks")?.let { arr ->
            for (i in 0 until arr.length()) {
                val web = arr.optJSONObject(i)?.optJSONObject("web") ?: continue
                val title = web.optString("title").trim()
                val uri = web.optString("uri").trim()
                val host = runCatching { java.net.URI(uri).host?.removePrefix("www.").orEmpty() }.getOrDefault("")
                val label = title.ifBlank { host }.take(36)
                if (label.isNotEmpty() && seenSrc.add(label.lowercase(Locale.ROOT))) {
                    sources += label
                }
                if (sources.size >= 5) break
            }
        }
        onUsage?.invoke(
            "Live AI check_price ($tier/$effectiveModel kind=$normKind ${callMs}ms tok=$tok): " +
                "q='$cleanQuery' queries=[${queries.joinToString(", ").take(120)}] " +
                "sources=[${sources.joinToString(", ").take(120)}] ansLen=${answer.length}",
        )
        if (answer.isEmpty()) {
            return@withContext ToolResult("Price search returned an empty answer for '$cleanQuery'. Do NOT guess a price; say current pricing could not be verified.", true)
        }
        if (queries.isEmpty() && sources.isEmpty()) {
            return@withContext ToolResult("UNGROUNDED: Web search returned no search queries or sources for '$cleanQuery'. Do NOT state unverified numbers; say current pricing could not be verified right now.", true)
        }
        val sb = StringBuilder()
        sb.appendLine("Kind: $normKind")
        sb.appendLine("Query: $cleanQuery")
        sb.appendLine("Result: $answer")
        if (sources.isNotEmpty()) sb.appendLine("Sources: ${sources.joinToString(", ")}")
        if (queries.isNotEmpty()) sb.appendLine("Search queries: ${queries.joinToString(", ").take(140)}")
        sb.append("Guidance: State ONLY the core price range in 1 short spoken sentence (under 35 Korean characters). Omit shipping/coupon disclaimers unless asked.")
        ToolResult(sb.toString().take(1500), false)
    }

    internal suspend fun webLookup(
        query: String,
        locale: Locale = Locale.KOREAN,
    ): ToolResult = withContext(Dispatchers.IO) {
        val cleanQuery = query.trim().take(120)
        if (cleanQuery.isEmpty()) {
            return@withContext ToolResult("Missing search query.", true)
        }
        val raw = config()
        val chatCfg = if (isFreeFirstConfig(raw)) raw else raw.activeChatConfig
        if (chatCfg.provider.search != WebSearch.GEMINI || store.cannotSearch(chatCfg) || !chatCfg.hasModel) {
            return@withContext ToolResult(
                "Web search is unavailable for the current chat config (${chatCfg.provider.name}). Do NOT invent facts; say so briefly.",
                true,
            )
        }
        val paidMain = chatCfg.answerModel.trim().removePrefix("models/")
        val paidLines = chatCfg.linesModel.trim().removePrefix("models/")
        val freeMain = chatCfg.freeModel.trim().removePrefix("models/")
        val baseModel = paidMain.ifBlank { paidLines }.ifBlank { freeMain }
        if (baseModel.isBlank()) {
            return@withContext ToolResult(
                "No Gemini search model is configured. Do NOT invent facts; say web search is unavailable.",
                true,
            )
        }
        val today = ZonedDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ENGLISH))
        val replyLang = if (locale.language == "ko") "Korean" else locale.getDisplayLanguage(Locale.ENGLISH).ifBlank { "Korean" }
        val sys = "You are a concise web search helper for smart glasses. Today is $today. " +
            "Always use Google Search before answering. Reply in $replyLang in 1 short plain-text spoken sentence " +
            "(under 50 Korean characters, no markdown, no URLs). Never invent facts or prices; if unverified, say so briefly."
        val baseBody = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sys))))
            .put("contents", JSONArray().put(geminiTurn("user", JSONArray().put(JSONObject().put("text", cleanQuery)))))
            .put("tools", JSONArray().put(JSONObject().put("googleSearch", JSONObject())))
            .put("generationConfig", JSONObject().put("temperature", 0.1).put("maxOutputTokens", 1024))
        val panelBase = FreeUsageReporter.resolvePanelBase(chatCfg.baseUrl, chatCfg.phraseBaseUrl)
        val freeFirst = isFreeFirstConfig(chatCfg)
        val (res, meta) = try {
            ApiKeyFailover.execute(chatCfg) { k ->
                val kt = k.trim()
                val freeKey = (!freeFirst && chatCfg.isManualFree) ||
                    (chatCfg.freeApiKey.isNotBlank() && kt == chatCfg.freeApiKey.trim()) ||
                    (chatCfg.backupApiKey.isNotBlank() && kt == chatCfg.backupApiKey.trim())
                val effectiveModel = if (freeKey && (freeFirst || !chatCfg.isManualFree) && freeMain.isNotEmpty()) {
                    freeMain
                } else {
                    baseModel
                }
                val reqBody = withThinkingFor(baseBody, effectiveModel, preferLowOnly = true)
                val targetUrl = "$GEMINI_API/models/$effectiveModel:generateContent"
                val t0 = System.currentTimeMillis()
                try {
                    val out = post(targetUrl, mapOf("x-goog-api-key" to kt), reqBody, readTimeoutMs = 9_500)
                    Pair(out, Triple(System.currentTimeMillis() - t0, freeKey, effectiveModel))
                } catch (e: ModelRefused) {
                    val fullErr = e.detail.ifBlank { e.message.orEmpty() }
                    val failTier = if (freeKey) "free" else "paid"
                    onUsage?.invoke("Live AI web_lookup err ($failTier/$effectiveModel ${System.currentTimeMillis() - t0}ms): HTTP ${e.code} ${fullErr.take(180)}")
                    if (freeKey && panelBase.isNotEmpty() && (e.code == 429 || e.why == Refusal.LIMIT)) {
                        val qScope = FreeUsageReporter.inferExhaustedScope(fullErr)
                        FreeUsageReporter.report(
                            panelBase,
                            tokens = 0,
                            requests = if (qScope == "turn") 1 else 0,
                            exhausted = true,
                            authToken = chatCfg.phraseApiKey,
                            exhaustedScope = qScope,
                            detail = "src=web_lookup ex",
                        )
                    }
                    throw e
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            onUsage?.invoke("Live AI web_lookup failed (q='$cleanQuery'): ${e.message?.take(160)}")
            return@withContext ToolResult(
                "Web search failed (${e.message?.take(80) ?: e.javaClass.simpleName}). Do NOT invent facts; say so briefly.",
                true,
            )
        }
        val (callMs, isFreeKey, effectiveModel) = meta
        val tier = if (isFreeKey) "free" else "paid"
        val u = res.optJSONObject("usageMetadata")
        val pTok = u?.optInt("promptTokenCount", 0) ?: 0
        val cTok = u?.optInt("candidatesTokenCount", 0) ?: 0
        val thTok = u?.optInt("thoughtsTokenCount", 0) ?: 0
        val tok = u?.optInt("totalTokenCount", 0) ?: 0
        if (isFreeKey && panelBase.isNotEmpty()) {
            FreeUsageReporter.report(
                panelBase,
                tokens = tok,
                requests = 1,
                exhausted = false,
                authToken = chatCfg.phraseApiKey,
                detail = "src=web_lookup in=$pTok out=$cTok th=$thTok tot=$tok ms=$callMs",
            )
        }
        val cand = res.optJSONArray("candidates")?.optJSONObject(0)
        val parts = cand?.optJSONObject("content")?.optJSONArray("parts")
        val ansBuf = StringBuilder()
        if (parts != null) {
            for (i in 0 until parts.length()) {
                val p = parts.optJSONObject(i) ?: continue
                if (p.optBoolean("thought", false)) continue
                val t = p.optString("text")
                if (t.isNotEmpty()) ansBuf.append(t)
            }
        }
        val answer = ansBuf.toString().replace(Regex("\\s+"), " ").trim()
        val gm = cand?.optJSONObject("groundingMetadata")
        val queries = ArrayList<String>()
        gm?.optJSONArray("webSearchQueries")?.let { arr ->
            for (i in 0 until arr.length()) {
                val sq = arr.optString(i).trim()
                if (sq.isNotEmpty()) queries += sq
            }
        }
        val sources = ArrayList<String>()
        val seenSrc = LinkedHashSet<String>()
        gm?.optJSONArray("groundingChunks")?.let { arr ->
            for (i in 0 until arr.length()) {
                val web = arr.optJSONObject(i)?.optJSONObject("web") ?: continue
                val title = web.optString("title").trim()
                val uri = web.optString("uri").trim()
                val host = runCatching { java.net.URI(uri).host?.removePrefix("www.").orEmpty() }.getOrDefault("")
                val label = title.ifBlank { host }.take(36)
                if (label.isNotEmpty() && seenSrc.add(label.lowercase(Locale.ROOT))) {
                    sources += label
                }
                if (sources.size >= 5) break
            }
        }
        onUsage?.invoke(
            "Live AI web_lookup ($tier/$effectiveModel ${callMs}ms in=$pTok out=$cTok th=$thTok tot=$tok): " +
                "q='$cleanQuery' queries=[${queries.joinToString(", ").take(120)}] " +
                "sources=[${sources.joinToString(", ").take(120)}] ansLen=${answer.length}",
        )
        if (answer.isEmpty()) {
            return@withContext ToolResult("Web search returned no answer for '$cleanQuery'. Do NOT guess; say it could not be verified.", true)
        }
        if (queries.isEmpty() && sources.isEmpty()) {
            return@withContext ToolResult("UNGROUNDED: Web search returned no sources for '$cleanQuery'. Do NOT invent current facts; say it could not be verified.", true)
        }
        ToolResult("Result: ${answer.take(500)}", false)
    }

    private fun ready(): AssistantConfig {
        val raw = config()
        val effective = if (isFreeFirstConfig(raw)) raw else raw.activeChatConfig
        check(effective.hasModel) {
            if (effective.isManualFree && !isFreeFirstConfig(raw)) "no free API key is set" else "no API key is set"
        }
        return effective
    }

    /** One answer from the provider, through the API that can [search] and take [audio] when asked to. */
    private suspend fun ask(
        c: AssistantConfig, system: String, past: List<Exchange>, question: String, image: ByteArray?, audio: ByteArray?,
        tokens: Int, search: Boolean, turn: Turn, deadlineMs: Long = 0L,
        onTextDelta: ((String) -> Unit)? = null,
        onStreamReset: (() -> Unit)? = null,
    ): String {
        val model = c.answerModel
        lastAttemptedModel = model
        val recent = past.takeLast(5)
        return when {
            c.provider == Provider.CLAUDE -> claude(c, model, system, recent, question, image, tokens, search, turn, readTimeoutMs = if (image != null) 13_000 else 7_000, deadlineOverrideMs = deadlineMs)
            c.provider == Provider.CHATGPT -> responses(c, model, system, recent, question, image, audio, tokens, search, turn, readTimeoutMs = if (image != null) 13_000 else 7_000, deadlineOverrideMs = deadlineMs)
            c.provider.search == WebSearch.GEMINI -> gemini(c, model, system, recent, question, image, audio, tokens, search, turn, deadlineOverrideMs = deadlineMs, onTextDelta = onTextDelta, onStreamReset = onStreamReset)
            search && c.provider.search == WebSearch.RESPONSES -> responses(c, model, system, recent, question, image, audio, tokens, true, turn, readTimeoutMs = if (image != null) 13_000 else 7_000, deadlineOverrideMs = deadlineMs)
            else -> openAi(c, model, system, recent, question, image, audio, tokens, turn, if (search) chatSearch(c.provider) else null, readTimeoutMs = if (image != null) 13_000 else 7_000, deadlineOverrideMs = deadlineMs)
        }
    }

    private suspend fun write(c: AssistantConfig, model: String, system: String, text: String, tokens: Int): String = when {
        c.provider == Provider.CLAUDE -> claude(c, model.ifBlank { DEFAULT_CLAUDE_MODEL }, system, emptyList(), text, null, tokens, false, null)
        c.provider == Provider.CHATGPT -> responses(c, model.ifBlank { c.answerModel }, system, emptyList(), text, null, null, tokens, false, null)
        c.provider.search == WebSearch.GEMINI -> gemini(c, model.ifBlank { c.answerModel }, system, emptyList(), text, null, null, tokens, false, null)
        else -> openAi(c, model, system, emptyList(), text, null, null, tokens, null)
    }.trim().also { check(it.isNotEmpty()) { "the model gave an empty answer" } }

    /** What the model knows of the wearer, and how to keep it. */
    private fun memoryPrompt(): String {
        val known = diary.memories.value.takeLast(5)
        return " Use remember/forget only when asked or confirmed for lasting facts." +
            if (known.isEmpty()) "" else
                " Memory: " + known.joinToString(" ") { "[${it.id}] ${it.text.take(70)}" }.take(350)
    }

    private fun isSaveMemoTool(name: String, mcpToolName: String?): Boolean =
        name == "save_memo" || name.endsWith("__save_memo") || mcpToolName == "save_memo"

    private fun isDeleteMemoTool(name: String, mcpToolName: String?): Boolean =
        name == "delete_memo" || name.endsWith("__delete_memo") || mcpToolName == "delete_memo"

    private fun isNavStartTool(name: String, glassesToolShort: String): Boolean =
        name == "start_navigation" || name == "navigateTo" ||
            glassesToolShort == "navigateTo" || name.endsWith("navigateTo")

    private fun isPhotoCaptureTool(name: String, glassesToolShort: String): Boolean =
        name == "take_photo" || name == "camera_capture" ||
            glassesToolShort == "camera_capture" || name.endsWith("camera_capture")

    private fun isCallTool(name: String): Boolean =
        name == "call" || name.endsWith("__call")

    private fun isSwitchModelTool(name: String, mcpToolName: String?): Boolean =
        name == "switch_assistant_model" || name.endsWith("__switch_assistant_model") || mcpToolName == "switch_assistant_model"

    private fun needsTranscriptWait(name: String, mcpToolName: String?, rawUserText: String): Boolean {
        val isSaveMemo = isSaveMemoTool(name, mcpToolName)
        val isDeleteMemo = isDeleteMemoTool(name, mcpToolName)
        val isNavStart = isNavStartTool(name, name)
        val isPhotoCapture = isPhotoCaptureTool(name, name)
        val isCall = isCallTool(name)
        val isSwitchModel = isSwitchModelTool(name, mcpToolName)
        val isReadOriginal = name == "read_original_photo"
        if (!isSaveMemo && !isDeleteMemo && !isNavStart && !isPhotoCapture && !isCall && !isSwitchModel && !isReadOriginal) return false
        val q = rawUserText.trim()
        if (q.isEmpty()) return true
        return (isSaveMemo && !isSaveMemoIntent(q)) ||
            (isDeleteMemo && !isDeleteMemoIntent(q)) ||
            (isNavStart && !isNavStartIntent(q)) ||
            (isPhotoCapture && !PHOTO_CAPTURE_INTENT_RX.containsMatchIn(q)) ||
            (isCall && (CALL_DEFER_RX.containsMatchIn(q) || !CALL_INTENT_RX.containsMatchIn(q))) ||
            (isSwitchModel && !SWITCH_MODEL_INTENT_RX.containsMatchIn(q)) ||
            (isReadOriginal && !isStillCaptureConfirmed(q))
    }

    private fun toolIntentBlockReason(
        name: String,
        mcpToolName: String?,
        glassesToolShort: String,
        rawUserText: String,
        requireTranscript: Boolean = false,
    ): String? {
        val isSaveMemo = isSaveMemoTool(name, mcpToolName)
        val isDeleteMemo = isDeleteMemoTool(name, mcpToolName)
        val isNavStart = isNavStartTool(name, glassesToolShort)
        val isPhotoCapture = isPhotoCaptureTool(name, glassesToolShort)
        if (!isSaveMemo && !isDeleteMemo && !isNavStart && !isPhotoCapture) return null
        val q = rawUserText.trim()
        if (q.isEmpty() || q == AUDIO_TURN_TEXT) {
            if (!requireTranscript) return null
            return "no clear request for $name was transcribed in this turn. Do NOT execute it and do NOT claim '저장했습니다.' or '삭제했습니다.'; briefly ask the wearer to confirm or repeat clearly."
        }
        if (isSaveMemo && !isSaveMemoIntent(q)) {
            return "the wearer did not ask to save a memo in this turn. Do NOT save anything and do NOT reply '저장했습니다.'. Answer the wearer's question normally."
        }
        if (isDeleteMemo && !isDeleteMemoIntent(q)) {
            return "the wearer did not explicitly ask to delete a memo in this turn. Do NOT delete anything and do NOT reply '삭제했습니다.'. Answer normally or ask for confirmation."
        }
        if (isNavStart && !isNavStartIntent(q)) {
            return "the wearer did not explicitly ask to start navigation in this turn. Do NOT start navigation and do NOT say '안내를 시작하겠습니다.' or pretend guidance started. Only ask briefly whether to start navigation to the exact confirmed place name from earlier results (do not invent a different store)."
        }
        if (isPhotoCapture && !PHOTO_CAPTURE_INTENT_RX.containsMatchIn(q)) {
            return "the wearer did not ask to take or save a photo in this turn. Do NOT capture a photo. Answer the wearer's question normally."
        }
        if (isCallTool(name) && q.isNotEmpty() && (CALL_DEFER_RX.containsMatchIn(q) || !CALL_INTENT_RX.containsMatchIn(q))) {
            return "the wearer did not ask to place a phone call in this turn. Do NOT place a call and do NOT claim you searched contacts."
        }
        if (isSwitchModelTool(name, mcpToolName) && q.isNotEmpty() && !SWITCH_MODEL_INTENT_RX.containsMatchIn(q)) {
            return "the wearer did not ask to switch the AI model in this turn. Do NOT switch models; answer the wearer's question normally."
        }
        return null
    }

    /** A tool run for the model: remember or forget, or one of the person's servers'. What it is told back. */
    private suspend fun runTool(name: String, input: JSONObject, turn: Turn): ToolResult {
        val mcpToolName = turn.box.find(name)?.tool?.name
        val glassesToolShort = turn.glasses?.tools?.find { it.short == name }?.short ?: name
        toolIntentBlockReason(name, mcpToolName, glassesToolShort, turn.userText, turn.requireTranscriptForGuardedTools)?.let { reason ->
            onUsage?.invoke("Brain guard: blocked $name ($reason)")
            return ToolResult("$GUARD_BLOCK_PREFIX $reason", true)
        }
        turn.toolsRan = true
        if (name == "web_search" || mcpToolName == "web_search") {
            if (turn.webSearchCount >= 2) {
                return ToolResult("web_search limit reached for this turn (max 2). Answer concisely now using the results already gathered.", false)
            }
            turn.webSearchCount++
        }
        val cameraAction = CameraAction.entries.firstOrNull { it.tool == name }
        if (name == PHOTO_TOOL || cameraAction != null) {
            val result = if (turn.cameraRequested) ToolResult("a camera request was already made for this question; use that result", true) else {
                turn.cameraRequested = true
                try {
                    if (cameraAction != null) {
                        val perform = checkNotNull(turn.cameraAction) { "camera commands are not available for this question" }
                        if (perform(cameraAction)) ToolResult("the glasses confirmed ${cameraAction.confirmed}; do not describe the scene", false)
                        else ToolResult("the glasses did not confirm ${cameraAction.title}; do not report success", true)
                    } else {
                        val capture = checkNotNull(turn.capturePhoto) { "the glasses camera is not available for this question" }
                        turn.photo = capture()
                        if (turn.photo == null) ToolResult("no photo arrived from the glasses; do not guess what the wearer sees", true)
                        else ToolResult("the glasses photo is attached", false)
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    ToolResult(error.message ?: "the glasses could not complete the camera request", true)
                }
            }
            if (cameraAction != null) turn.actions += ToolAction("Glasses", cameraAction.title, !result.isError, kind = cameraAction.tool)
            return result
        }
        if (turn.canEnd && name == END_TOOL) {
            turn.ends = true
            return ToolResult("the glasses stop listening after your answer", false)
        }
        if (name == "remember") {
            val fact = input.optString("fact").trim()
            if (fact.isEmpty()) return ToolResult("nothing to remember", true)
            diary.remember(fact)
            turn.remembered += fact
            return ToolResult("kept", false)
        }
        if (name == "forget") {
            return if (diary.forget(input.optString("id")) != null) ToolResult("forgotten", false) else ToolResult("no such fact", true)
        }
        if (name == ACTIVE_MODEL_TOOL) {
            val summary = describeActiveModel(config(), includeRemoteOci = true, spoken = false)
            turn.actions += ToolAction("Visor", "현재 모델 확인", true)
            return ToolResult(summary, false)
        }
        if (name == SEARCH_MODELS_TOOL) {
            val query = input.optString("query").trim()
            val source = input.optString("source").trim().ifBlank { "auto" }
            val found = runCatching { searchAvailableModels(config(), query, source) }.getOrElse { e ->
                turn.actions += ToolAction("Visor", "모델 검색", false)
                return ToolResult("모델 목록을 조회하지 못했습니다: ${e.message}", true)
            }
            turn.actions += ToolAction("Visor", "모델 검색", true)
            if (found.isEmpty()) {
                return ToolResult(
                    if (query.isBlank()) "조회된 사용 가능 모델이 없습니다. API 키나 서버 주소를 확인해 주세요."
                    else "\"$query\" 조건에 맞는 모델을 찾지 못했습니다.",
                    false,
                )
            }
            val shown = found.take(20).joinToString(", ") { m ->
                if (m.source.isNotBlank()) "${m.id} (${m.source})" else m.id
            }
            val suffix = if (found.size > 20) " 외 ${found.size - 20}개" else ""
            return ToolResult("총 ${found.size}개 모델 조회됨: $shown$suffix", false)
        }
        if (name == EXTERNAL_AI_TOOL) {
            val prompt = input.optString("prompt").trim()
            if (prompt.isEmpty()) return ToolResult("질문 내용이 비어 있습니다.", true)
            val base = config()
            val oci = base.ociConfig ?: return ToolResult("OCI 외부 서버 주소가 설정되지 않았습니다.", true)
            val requestedSlot = input.optString("slot").trim()
            val slotOverride = ExternalAiSlot.entries.firstOrNull {
                it.name.equals(requestedSlot, ignoreCase = true) ||
                    it.modelId.equals(requestedSlot, ignoreCase = true) ||
                    it.label.equals(requestedSlot, ignoreCase = true)
            }
            val targetModel = when {
                slotOverride != null && slotOverride != ExternalAiSlot.SERVER_DEFAULT -> slotOverride.modelId
                requestedSlot.isNotBlank() && slotOverride == null -> requestedSlot
                else -> oci.model
            }
            val target = oci.copy(model = targetModel)
            return try {
                val out = kotlinx.coroutines.withTimeoutOrNull(13_000L) {
                    openAi(target, target.answerModel, EXTERNAL_SYNTHESIS_SYSTEM, emptyList(), prompt, null, null, GLASSES_TOKENS, null, readTimeoutMs = 11_500)
                } ?: throw java.net.SocketTimeoutException("OCI 외부 AI 응답 시간 초과 (13s)")
                turn.actions += ToolAction("OCI", targetModel.ifBlank { "외부 AI" }, true)
                ToolResult(out.trim().ifEmpty { "외부 AI가 빈 응답을 반환했습니다." }, false)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                turn.actions += ToolAction("OCI", targetModel.ifBlank { "외부 AI" }, false)
                ToolResult("OCI 외부 AI 호출 실패: ${e.message}", true)
            }
        }
        (phoneTools.run(name, input) ?: handsetTools.run(name, input))?.let { (result, action) ->
            action?.let(turn.actions::add)
            return result
        }
        val glasses = turn.glasses
        if (glasses != null) glasses.tools.find { it.short == name }?.let { return glasses.call(it.full, input) }
        turn.box.find(name)?.let { tool ->
            val isSaveMemo = tool.tool.name == "save_memo"
            val attachPhoto = !isSaveMemo || shouldAttachPhotoToMemo(turn.userText)
            val photo = if (attachPhoto) turn.photo else null
            val callInput = if (isSaveMemo) {
                if (
                    photo != null &&
                    photo.size in 1..2_000_000 &&
                    listOf("photo_base64", "image_base64", "image").none { k ->
                        input.optString(k).let { it.isNotBlank() && it != "null" }
                    }
                ) {
                    JSONObject(input.toString()).put("photo_base64", PHOTO_BASE64)
                } else if (!attachPhoto) {
                    JSONObject(input.toString()).apply {
                        remove("photo_base64")
                        remove("image_base64")
                        remove("image")
                    }
                } else {
                    input
                }
            } else {
                input
            }
            val (result, action) = hub.call(tool, callInput, photo)
            action?.let(turn.actions::add)
            return result
        }
        val app = turn.appNames[name] ?: return ToolResult("unknown tool", true)
        val result = app.run(input)
        turn.actions += ToolAction(app.app, app.name, !result.isError)
        return result
    }

    /** A server's tool, described for the model with where it comes from. */
    private fun ExposedTool.help(): String =
        ("[${server.name}] " + (if (tool.title.isNotEmpty()) "${tool.title}. " else "") + tool.description).take(MAX_TOOL_HELP)

    /** The camera actions the model may take: with the camera off, only a stop. */
    private fun cameraTools(c: AssistantConfig) = CameraAction.entries.filter { c.vision || it == CameraAction.STOP_RECORDING }

    /** Every tool [turn] offers the model, as name, help and input schema, in the order it sees them. */
    private fun specs(c: AssistantConfig, turn: Turn): List<Triple<String, String, JSONObject>> {
        if (turn.skipFunctions) return emptyList()
        return buildList {
        add(Triple("remember", REMEMBER_HELP, schema("fact", FACT_HELP)))
        if (diary.memories.value.isNotEmpty()) add(Triple("forget", FORGET_HELP, schema("id", "The fact's id.")))
        if (turn.synthesis && config().hasOciServer) {
            add(Triple(EXTERNAL_AI_TOOL, EXTERNAL_AI_HELP, EXTERNAL_AI_SCHEMA))
        }
        if (turn.canEnd) add(Triple(END_TOOL, END_HELP, NO_INPUT))
        if (turn.capturePhoto != null) add(Triple(PHOTO_TOOL, PHOTO_HELP, NO_INPUT))
        if (turn.cameraAction != null) cameraTools(c).forEach { add(Triple(it.tool, it.help, NO_INPUT)) }
        val hasBuiltInNav = handsetTools.tools.any { it.first == "get_route" || it.first == "start_navigation" }
        val disabledTools = buildSet {
            add("recent_calls")
            add("find_phone")
            if (hasBuiltInNav) add("directions")
        }
        addAll(phoneTools.tools.filterNot { it.first in disabledTools })
        addAll(handsetTools.tools.filterNot { it.first in disabledTools })
        turn.box.tools.forEach { add(Triple(it.name, it.help(), it.tool.schema)) }
        turn.glasses?.tools?.forEach { add(Triple(it.short, it.help, it.schema)) }
        // Apps' tools come last; one named like a tool above gets a "_" more, as two apps' tools do.
        val taken = mapTo(HashSet()) { it.first }
        turn.apps.forEach { app ->
            val name = generateSequence(app.name) { it + "_" }.first(taken::add)
            turn.appNames[name] = app
            add(Triple(name, app.help, app.schema))
        }
        }.map { (n, h, s) -> Triple(n, h.take(MAX_TOOL_HELP), s) }
    }

    private suspend fun claude(
        c: AssistantConfig, model: String, system: String, past: List<Exchange>, question: String, image: ByteArray?,
        tokens: Int, webSearch: Boolean, turn: Turn?, readTimeoutMs: Int = 45_000, deadlineOverrideMs: Long = 0L,
    ): String {
        val messages = JSONArray().putPast(past)
        val content = JSONArray()
        if (image != null) content.put(claudeImage(image))
        content.put(JSONObject().put("type", "text").put("text", question))
        messages.put(JSONObject().put("role", "user").put("content", content))
        val tools = JSONArray()
        if (webSearch) tools.put(JSONObject().put("type", "web_search_20250305").put("name", "web_search").put("max_uses", 1))
        turn?.let { specs(c, it) }.orEmpty().forEach { (name, help, input) ->
            tools.put(JSONObject().put("name", name).put("description", help).put("input_schema", input))
        }
        val budgetMs = if (readTimeoutMs <= 15_000) (if (image != null) 20_000L else 15_500L) else readTimeoutMs.toLong()
        val turnDeadlineMs = if (deadlineOverrideMs > 0L) deadlineOverrideMs else (System.currentTimeMillis() + budgetMs)
        fun roundTimeoutMs(): Int {
            val rem = turnDeadlineMs - System.currentTimeMillis()
            if (rem < 1_000L) throw java.net.SocketTimeoutException("turn budget exhausted")
            val cap = if (image != null || turn?.photo != null) maxOf(readTimeoutMs, 13_000) else readTimeoutMs
            return rem.coerceIn(1_000L, cap.toLong()).toInt()
        }
        var said = ""
        repeat(MAX_TOOL_ROUNDS) { roundIdx ->
            // Current models think before they answer, and the thinking counts toward max_tokens.
            val body = JSONObject().put("model", model).put("max_tokens", tokens + THINKING_TOKENS).put("system", system).put("messages", messages)
            if (tools.length() > 0) body.put("tools", tools)
            val callT0 = System.currentTimeMillis()
            val answer = try {
                ApiKeyFailover.execute(c) { k -> post("$ANTHROPIC_API/messages", anthropicHeaders(k), body, readTimeoutMs = roundTimeoutMs()) }
            } catch (io: java.io.IOException) {
                onUsage?.invoke("Brain err: CLAUDE/$model r=$roundIdx ${io.javaClass.simpleName}: ${io.message?.take(100)}")
                throw io
            } catch (err: IllegalStateException) {
                if (err is kotlin.coroutines.cancellation.CancellationException) throw err
                onUsage?.invoke("Brain err: CLAUDE/$model r=$roundIdx ${err.javaClass.simpleName}: ${err.message?.take(100)}")
                throw err
            }
            val callMs = System.currentTimeMillis() - callT0
            val u = answer.optJSONObject("usage")
            val pTok = u?.optInt("input_tokens", 0) ?: 0
            val cTok = u?.optInt("output_tokens", 0) ?: 0
            onUsage?.invoke("Brain tokens (CLAUDE/$model): src=claude in=$pTok out=$cTok ms=$callMs r=$roundIdx img=${image != null || turn?.photo != null} srch=$webSearch")
            val blocks = answer.getJSONArray("content")
            val list = blocks.objects()
            // With web search the answer is split into several text blocks around the citations.
            val text = list.filter { it.optString("type") == "text" }.joinToString("") { it.getString("text") }
            if (text.isNotBlank()) said = text
            val uses = list.filter { it.optString("type") == "tool_use" }
            check(said.isNotBlank() || answer.optString("stop_reason") != "max_tokens") { "the model used its whole answer thinking" }
            if (answer.optString("stop_reason") != "tool_use" || uses.isEmpty() || turn == null) return said
            messages.put(JSONObject().put("role", "assistant").put("content", blocks))
            val results = JSONArray()
            for (use in uses) {
                val name = use.getString("name")
                val out = runTool(name, use.optJSONObject("input") ?: JSONObject(), turn)
                val result: Any = if (name == PHOTO_TOOL && !out.isError) JSONArray()
                    .put(JSONObject().put("type", "text").put("text", out.text))
                    .put(claudeImage(checkNotNull(turn.photo))) else out.text.take(MAX_TOOL_OUTPUT)
                results.put(
                    JSONObject().put("type", "tool_result").put("tool_use_id", use.getString("id")).put("content", result)
                        .apply { if (out.isError) put("is_error", true) },
                )
            }
            messages.put(JSONObject().put("role", "user").put("content", results))
        }
        return said
    }

    private suspend fun openAi(
        c: AssistantConfig, model: String, system: String, past: List<Exchange>, question: String, image: ByteArray?,
        audio: ByteArray?, tokens: Int, turn: Turn?, searchTool: JSONObject? = null, readTimeoutMs: Int = 45_000, deadlineOverrideMs: Long = 0L,
    ): String {
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", system)).putPast(past)
        val user: Any = if (image == null && audio == null) question else JSONArray()
            .put(JSONObject().put("type", "text").put("text", question))
            .apply {
                if (audio != null) put(openAiAudio(audio))
                if (image != null) put(openAiImage(image))
            }
        messages.put(JSONObject().put("role", "user").put("content", user))
        val authHeaders: (String) -> Map<String, String> = { k -> if (k.isBlank()) emptyMap() else mapOf("Authorization" to "Bearer $k") }
        val url = c.api.trimEnd('/') + "/chat/completions"
        var tools: JSONArray? = JSONArray().apply {
            searchTool?.let(::put)
            // Some servers behind this API refuse a schema that names its own dialect.
            turn?.let { specs(c, it) }.orEmpty().forEach { (name, help, input) ->
                put(function(name, help, JSONObject(input.toString()).apply { remove("\$schema") }))
            }
        }.takeIf { it.length() > 0 }
        val budgetMs = if (readTimeoutMs <= 15_000) (if (image != null) 20_000L else 15_500L) else readTimeoutMs.toLong()
        val turnDeadlineMs = if (deadlineOverrideMs > 0L) deadlineOverrideMs else (System.currentTimeMillis() + budgetMs)
        fun roundTimeoutMs(): Int {
            val rem = turnDeadlineMs - System.currentTimeMillis()
            if (rem < 1_000L) throw java.net.SocketTimeoutException("turn budget exhausted")
            val cap = if (image != null || turn?.photo != null) maxOf(readTimeoutMs, 13_000) else readTimeoutMs
            return rem.coerceIn(1_000L, cap.toLong()).toInt()
        }
        var said = ""
        repeat(MAX_TOOL_ROUNDS) { roundIdx ->
            val body = JSONObject().put("model", model).put("messages", messages).put("max_tokens", tokens)
            tools?.let { body.put("tools", it) }
            val callT0 = System.currentTimeMillis()
            val answer = try {
                ApiKeyFailover.execute(c) { k -> send(url, authHeaders(k), body, roundTimeoutMs()) }
            } catch (io: java.io.IOException) {
                onUsage?.invoke("Brain err: ${c.provider.name}/$model r=$roundIdx ${io.javaClass.simpleName}: ${io.message?.take(100)}")
                throw io
            } catch (error: IllegalStateException) {
                if (error is kotlin.coroutines.cancellation.CancellationException) throw error
                // A server without tools refuses the field; then the conversation goes on without memory. The person's
                // own tools are never dropped unseen: their refusal is the answer's error.
                // With search on, a refusal may be the search's own: answer() asks again without it.
                if (searchTool != null || tools == null || turn?.box?.tools.orEmpty().isNotEmpty() || !TOOLS_REFUSED.containsMatchIn(error.message.orEmpty())) {
                    onUsage?.invoke("Brain err: ${c.provider.name}/$model r=$roundIdx ${error.javaClass.simpleName}: ${error.message?.take(100)}")
                    throw error
                }
                tools = null
                if (turn?.capturePhoto != null) messages.put(JSONObject().put("role", "system").put("content", NO_PHOTO))
                if (turn?.cameraAction != null) messages.put(JSONObject().put("role", "system").put("content",
                    "Camera commands are unavailable for this answer. If the wearer asked for a camera action, explain " +
                        "that this model cannot use camera tools. Otherwise answer normally. Do not claim a camera action succeeded."))
                ApiKeyFailover.execute(c) { k -> send(url, authHeaders(k), body.apply { remove("tools") }, roundTimeoutMs()) }
            }
            val callMs = System.currentTimeMillis() - callT0
            val u = answer.optJSONObject("usage")
            val pTok = u?.optInt("prompt_tokens", 0) ?: 0
            val cTok = u?.optInt("completion_tokens", 0) ?: 0
            val tTok = u?.optInt("total_tokens", 0) ?: 0
            onUsage?.invoke("Brain tokens (${c.provider.name}/$model): src=oai in=$pTok out=$cTok tot=$tTok ms=$callMs r=$roundIdx img=${image != null || turn?.photo != null} srch=${searchTool != null}")
            val choice = answer.getJSONArray("choices").getJSONObject(0)
            val message = choice.getJSONObject("message")
            val text = (message.optString("content").takeUnless { message.isNull("content") }.orEmpty()
                .ifBlank { message.optJSONObject("audio")?.optString("transcript").orEmpty() }).replace(THINKING, "")
            check(text.isNotBlank() || choice.optString("finish_reason") != "length") { "the model used its whole answer thinking" }
            if (text.isNotBlank()) said = text
            val calls = message.optJSONArray("tool_calls")
            if (calls == null || calls.length() == 0 || turn == null) return said
            check(tools != null) { "the model requested a tool after tools were disabled" }
            messages.put(message)
            var photo: ByteArray? = null
            for (call in calls.objects()) {
                val fn = call.getJSONObject("function")
                val input = runCatching { JSONObject(fn.optString("arguments")) }.getOrDefault(JSONObject())
                val out = runTool(fn.getString("name"), input, turn)
                messages.put(JSONObject().put("role", "tool").put("tool_call_id", call.getString("id")).put("content", out.text.take(MAX_TOOL_OUTPUT)))
                if (fn.getString("name") == PHOTO_TOOL && !out.isError) photo = turn.photo
            }
            photo?.let {
                messages.put(JSONObject().put("role", "user").put("content", JSONArray()
                    .put(JSONObject().put("type", "text").put("text", "The current view from the glasses."))
                    .put(openAiImage(it))))
            }
        }
        return said
    }

    /**
     * The Responses API: OpenAI's and Grok's way to search the web, and the only way to the ChatGPT plan. Nothing is
     * stored on the server, so each round carries the whole exchange, the model's own output items included.
     */
    private suspend fun responses(
        c: AssistantConfig, model: String, system: String, past: List<Exchange>, question: String, image: ByteArray?,
        audio: ByteArray?, tokens: Int, search: Boolean, turn: Turn?, readTimeoutMs: Int = 45_000, deadlineOverrideMs: Long = 0L,
    ): String {
        val input = JSONArray()
        for (e in past) {
            input.put(JSONObject().put("role", "user").put("content", e.asked().take(300)))
            input.put(JSONObject().put("role", "assistant").put("content", e.told().take(400)))
        }
        input.put(JSONObject().put("role", "user").put("content", inputContent(question, image, audio)))
        val functions = turn?.let { specs(c, it) }.orEmpty().map { (name, help, schema) ->
            JSONObject().put("type", "function").put("name", name).put("description", help)
                .put("parameters", JSONObject(schema.toString()).apply { remove("\$schema") })
        }
        // The plan takes functions grouped in a namespace; should it refuse that, they go as a plain list.
        val plan = c.provider == Provider.CHATGPT
        fun tools() = JSONArray().apply {
            if (search) put(JSONObject().put("type", "web_search"))
            if (functions.isEmpty()) return@apply
            if (plan && PLAN_FLAT !in refused) {
                put(JSONObject().put("type", "namespace").put("name", NAMESPACE).put("description", "Visor's tools on the glasses and the phone.")
                    .put("tools", JSONArray(functions)))
            } else functions.forEach(::put)
        }
        fun body() = JSONObject().put("model", model).put("instructions", system).put("input", input).put("store", false)
            .apply { tools().takeIf { it.length() > 0 }?.let { put("tools", it) } }
        val budgetMs = if (readTimeoutMs <= 15_000) (if (image != null) 20_000L else 15_500L) else readTimeoutMs.toLong()
        val turnDeadlineMs = if (deadlineOverrideMs > 0L) deadlineOverrideMs else (System.currentTimeMillis() + budgetMs)
        fun roundTimeoutMs(): Int {
            val rem = turnDeadlineMs - System.currentTimeMillis()
            if (rem < 1_000L) throw java.net.SocketTimeoutException("turn budget exhausted")
            val cap = if (image != null || turn?.photo != null) maxOf(readTimeoutMs, 13_000) else readTimeoutMs
            return rem.coerceIn(1_000L, cap.toLong()).toInt()
        }
        var said = ""
        repeat(MAX_TOOL_ROUNDS) { roundIdx ->
            val callT0 = System.currentTimeMillis()
            val answer = try {
                respond(c, body(), tokens, timeoutMs = ::roundTimeoutMs)
            } catch (io: java.io.IOException) {
                onUsage?.invoke("Brain err: ${c.provider.name}/$model r=$roundIdx ${io.javaClass.simpleName}: ${io.message?.take(100)}")
                throw io
            } catch (error: IllegalStateException) {
                if (error is kotlin.coroutines.cancellation.CancellationException) throw error
                if (!plan || PLAN_FLAT in refused || functions.isEmpty() || !NAMESPACE_REFUSED.containsMatchIn(error.message.orEmpty())) {
                    onUsage?.invoke("Brain err: ${c.provider.name}/$model r=$roundIdx ${error.javaClass.simpleName}: ${error.message?.take(100)}")
                    throw error
                }
                refused += PLAN_FLAT
                respond(c, body(), tokens, timeoutMs = ::roundTimeoutMs)
            }
            val callMs = System.currentTimeMillis() - callT0
            val u = answer.optJSONObject("usage")
            val pTok = u?.optInt("input_tokens", 0) ?: 0
            val cTok = u?.optInt("output_tokens", 0) ?: 0
            val tTok = u?.optInt("total_tokens", 0) ?: (pTok + cTok)
            onUsage?.invoke("Brain tokens (${c.provider.name}/$model): src=resp in=$pTok out=$cTok tot=$tTok ms=$callMs r=$roundIdx img=${image != null || turn?.photo != null} srch=$search")
            val items = answer.optJSONArray("output")?.objects().orEmpty()
            val text = items.filter { it.optString("type") == "message" }
                .flatMap { it.optJSONArray("content")?.objects().orEmpty() }
                .filter { it.optString("type") == "output_text" }
                .joinToString("") { it.optString("text") }.replace(THINKING, "")
            if (text.isNotBlank()) said = text
            val calls = items.filter { it.optString("type") == "function_call" }
            check(said.isNotBlank() || calls.isNotEmpty() || answer.optString("status") != "incomplete") { "the model used its whole answer thinking" }
            if (calls.isEmpty() || turn == null) return said
            items.forEach(input::put)
            var photo: ByteArray? = null
            for (call in calls) {
                // A function from the namespace may come back named with it.
                val name = call.getString("name").removePrefix("$NAMESPACE.").removePrefix("${NAMESPACE}__")
                val args = runCatching { JSONObject(call.optString("arguments")) }.getOrDefault(JSONObject())
                val out = runTool(name, args, turn)
                input.put(JSONObject().put("type", "function_call_output").put("call_id", call.getString("call_id")).put("output", out.text.take(MAX_TOOL_OUTPUT)))
                if (name == PHOTO_TOOL && !out.isError) photo = turn.photo
            }
            photo?.let { input.put(JSONObject().put("role", "user").put("content", inputContent("The current view from the glasses.", it))) }
        }
        return said
    }

    /**
     * One Responses API call, with a key or paid by the ChatGPT plan. A short think keeps a spoken answer quick, and
     * its encrypted reasoning comes back for the next round; a model that does not reason refuses both, and is then
     * asked without them.
     */
    private suspend fun respond(c: AssistantConfig, body: JSONObject, tokens: Int, readTimeoutMs: Int = 45_000, timeoutMs: () -> Int = { readTimeoutMs }): JSONObject {
        val plan = c.provider == Provider.CHATGPT
        val url = c.api.trimEnd('/') + "/responses"
        val key = (if (plan) "plan " else "$url ") + body.optString("model")
        // The plan takes no length limit; it sets its own.
        if (!plan) body.put("max_output_tokens", tokens + THINKING_TOKENS)
        val call: suspend (JSONObject) -> JSONObject = if (plan) chatGpt::respond else { b -> ApiKeyFailover.execute(c) { k -> post(url, bearerHeaders(k), b, readTimeoutMs = timeoutMs()) } }
        if (key in refused) return call(body)
        return try {
            call(reasoned(JSONObject(body.toString())))
        } catch (error: IllegalStateException) {
            if (!REASONING_REFUSED.containsMatchIn(error.message.orEmpty())) throw error
            refused += key
            call(body)
        }
    }

    private fun reasoned(body: JSONObject) = body
        .put("reasoning", JSONObject().put("effort", "low"))
        .put("include", JSONArray().put("reasoning.encrypted_content"))

    /** Responses API content: the text, and the glasses' audio and photo when there are any. */
    private fun inputContent(text: String, image: ByteArray?, audio: ByteArray? = null): JSONArray = JSONArray()
        .put(JSONObject().put("type", "input_text").put("text", text))
        .apply {
            if (audio != null) put(openAiAudio(audio))
            if (image != null) put(JSONObject().put("type", "input_image").put("image_url", "data:image/jpeg;base64," + Base64.encodeToString(image, Base64.NO_WRAP)))
        }

    /**
     * Gemini's own API, the one with Google Search and native audio. Search and Visor's tools go together from Gemini 3,
     * the model's turns going back exactly as they came, with their thought signatures; an older model refuses the pair,
     * and answer() then asks without search.
     */
    private fun fastToolAckKo(toolName: String, args: JSONObject, outText: String): String? {
        val base = toolName.substringAfterLast("__")
        return when (base) {
            "save_memo" -> "저장했습니다."
            "delete_memo" -> if (outText.contains("찾지 못")) null else "삭제했습니다."
            "add_alarm" -> "알람을 등록했습니다."
            "add_schedule" -> "일정을 등록했습니다."
            "switch_assistant_model" -> "모델을 변경했습니다."
            "manage_schedule" -> {
                if (outText.startsWith("오류")) null
                else when (args.optString("action", "list").trim().lowercase(Locale.ROOT)) {
                    "add_alarm" -> "알람을 등록했습니다."
                    "add_schedule" -> "일정을 등록했습니다."
                    "delete_alarm", "delete_schedule" -> "삭제했습니다."
                    "toggle_alarm", "toggle_schedule" -> "변경했습니다."
                    else -> null
                }
            }
            "clock" -> when (args.optString("action", "").trim().lowercase(Locale.ROOT)) {
                "set_timer" -> "타이머를 맞췄습니다."
                "set_alarm" -> "알람을 맞췄습니다."
                "show_timers", "show_alarms" -> "시계 화면을 열었습니다."
                else -> "설정했습니다."
            }
            "remember" -> "기억했습니다."
            "forget" -> "삭제했습니다."
            "take_photo" -> "촬영했습니다."
            "record_video", "record_hyperlapse" -> "녹화를 시작했습니다."
            "stop_recording" -> "녹화를 종료했습니다."
            "stop_navigation" -> "안내를 종료했습니다."
            "media_control" -> "처리했습니다."
            else -> null
        }
    }

    private val slowModelCooldownUntilMs = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun fastThinkingConfigFor(targetId: String, preferLowOnly: Boolean = false): JSONObject? {
        val low = targetId.lowercase(Locale.US)
        if ("gemini $targetId" in refused) return null
        val lowOnly = preferLowOnly || ("gemini-minimal $low" in refused)
        return when {
            low.startsWith("gemini-2.5-flash") -> JSONObject().put("thinkingBudget", 0)
            low.startsWith("gemini-2.5-pro") -> JSONObject().put("thinkingBudget", 128)
            low.startsWith("gemini-4") -> JSONObject().put(
                "thinkingLevel",
                if (!lowOnly && (
                    "helium" in low || "hydrogen" in low || "flash" in low ||
                    "lite" in low)) "MINIMAL" else "LOW",
            )
            !low.startsWith("gemini-2") && !lowOnly && ("lite" in low || "helium" in low || "hydrogen" in low) -> JSONObject().put("thinkingLevel", "MINIMAL")
            !low.startsWith("gemini-2") -> JSONObject().put("thinkingLevel", "LOW")
            else -> null
        }
    }
    private fun shallowCopyWithThinking(base: JSONObject, targetId: String?, preferLowOnly: Boolean = false): JSONObject {
        val copy = JSONObject()
        val keys = base.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k != "generationConfig") copy.put(k, base.get(k))
        }
        val origGen = base.optJSONObject("generationConfig")
        val gen = if (origGen != null) JSONObject(origGen.toString()) else JSONObject()
        gen.remove("thinkingConfig")
        if (targetId != null) fastThinkingConfigFor(targetId, preferLowOnly)?.let { gen.put("thinkingConfig", it) }
        copy.put("generationConfig", gen)
        return copy
    }
    private fun withThinkingFor(base: JSONObject, targetId: String, preferLowOnly: Boolean = false): JSONObject =
        shallowCopyWithThinking(base, targetId, preferLowOnly)
    private fun withoutThinking(base: JSONObject): JSONObject = shallowCopyWithThinking(base, null)

    private suspend fun gemini(
        c: AssistantConfig, model: String, system: String, past: List<Exchange>, question: String, image: ByteArray?,
        audio: ByteArray?, tokens: Int, search: Boolean, turn: Turn?, deadlineOverrideMs: Long = 0L,
        onTextDelta: ((String) -> Unit)? = null,
        onStreamReset: (() -> Unit)? = null,
    ): String {
        val id = model.removePrefix("models/")
        val hasInitialImg = image != null
        val turnDeadlineMs = if (deadlineOverrideMs > 0L) deadlineOverrideMs else (System.currentTimeMillis() + (if (hasInitialImg) 20_000L else 15_500L))
        fun currentImgPresent(): Boolean = image != null || turn?.photo != null
        val hasModelFallbacks = listOf("gemini-3.5-flash-lite", "gemini-3.1-flash-lite").any { !it.equals(id, ignoreCase = true) }
        var lastEffectiveModel = id
        var lastUsedThinkingLevel = ""
        var reqMeta = ""
        suspend fun postGeminiOnce(
            targetId: String,
            baseBody: JSONObject,
            deadlineMs: Long,
            isFallbackModel: Boolean,
            thinkingMode: String = "DEFAULT",
        ): JSONObject {
            val cleanTarget = targetId.removePrefix("models/")
            val paidOnlyFreeSet = setOf(
                "gemini-4-carbon",
                "gemini-4-neon",
                "gemini-4-argon",
                "gemini-3.1-pro-preview",
                "gemini-3.1-pro-preview-customtools",
                "gemini-pro-latest",
            )
            return ApiKeyFailover.execute(c) { k ->
                val rem = deadlineMs - System.currentTimeMillis()
                if (rem < 1_000L) throw java.net.SocketTimeoutException("turn budget exhausted")
                val kt = k.trim()
                val freeFirst = isFreeFirstConfig(c)
                val isFreeKey = (!freeFirst && c.isManualFree) ||
                    (c.freeApiKey.isNotBlank() && kt == c.freeApiKey.trim()) ||
                    (c.backupApiKey.isNotBlank() && kt == c.backupApiKey.trim())
                val effectiveModel = if (isFreeKey && (freeFirst || !c.isManualFree)) {
                    val paidMain = c.answerModel.trim().removePrefix("models/")
                    val paidLines = c.linesModel.trim().removePrefix("models/")
                    val freeMain = c.freeModel.trim().removePrefix("models/")
                    val freeLines = c.freeLinesModel.trim().removePrefix("models/")
                    when {
                        paidLines.isNotEmpty() && cleanTarget.equals(paidLines, ignoreCase = true) && freeLines.isNotEmpty() -> freeLines
                        cleanTarget.equals(paidMain, ignoreCase = true) && freeMain.isNotEmpty() -> freeMain
                        cleanTarget.lowercase(Locale.US) in paidOnlyFreeSet -> freeMain.ifEmpty { "gemini-3.5-flash-lite" }
                        else -> cleanTarget
                    }
                } else {
                    cleanTarget
                }
                val reqBody = when (thinkingMode) {
                    "NONE" -> withoutThinking(baseBody)
                    "LOW" -> withThinkingFor(baseBody, effectiveModel, preferLowOnly = true)
                    else -> withThinkingFor(baseBody, effectiveModel, preferLowOnly = false)
                }
                lastUsedThinkingLevel = reqBody.optJSONObject("generationConfig")
                    ?.optJSONObject("thinkingConfig")
                    ?.optString("thinkingLevel")
                    .orEmpty()
                val reserveMs = if (!isFallbackModel && hasModelFallbacks && rem > 6_500L) 3_800L else 0L
                val tierCapMs = when {
                    isFallbackModel -> if (currentImgPresent()) 6_500L else 5_500L
                    currentImgPresent() -> 7_000L
                    baseBody.optJSONArray("tools")?.toString()?.contains("googleSearch") == true -> if (isFreeKey && freeFirst) 4_500L else 5_500L
                    isFreeKey && freeFirst -> 3_500L
                    else -> 4_500L
                }
                val attemptTimeoutMs = (rem - reserveMs).coerceIn(1_000L, minOf(rem, tierCapMs)).toInt()
                val useSse = onTextDelta != null
                val targetUrl = if (useSse) {
                    "$GEMINI_API/models/$effectiveModel:streamGenerateContent?alt=sse"
                } else {
                    "$GEMINI_API/models/$effectiveModel:generateContent"
                }
                val panelBase = FreeUsageReporter.resolvePanelBase(c.baseUrl, c.phraseBaseUrl)
                lastEffectiveModel = effectiveModel
                lastAttemptedModel = effectiveModel
                val callT0 = System.currentTimeMillis()
                val tier = if (isFreeKey) "free" else "paid"
                var emittedAny = false
                var ttftMs = -1L
                try {
                    val res = if (useSse) {
                        postGeminiStream(
                            url = targetUrl,
                            headers = mapOf("x-goog-api-key" to kt),
                            body = reqBody,
                            readTimeoutMs = attemptTimeoutMs,
                            onTextDelta = { d ->
                                if (!emittedAny) {
                                    emittedAny = true
                                    ttftMs = System.currentTimeMillis() - callT0
                                }
                                onTextDelta?.invoke(d)
                            },
                        )
                    } else {
                        post(targetUrl, mapOf("x-goog-api-key" to kt), reqBody, readTimeoutMs = attemptTimeoutMs)
                    }
                    val callMs = System.currentTimeMillis() - callT0
                    val u = res.optJSONObject("usageMetadata")
                    val pTok = u?.optInt("promptTokenCount", 0) ?: 0
                    val cTok = u?.optInt("candidatesTokenCount", 0) ?: 0
                    val thTok = u?.optInt("thoughtsTokenCount", 0) ?: 0
                    val caTok = u?.optInt("cachedContentTokenCount", 0) ?: 0
                    val tok = u?.optInt("totalTokenCount", 0) ?: 0
                    val srcTag = if (useSse) "sse ttft=${ttftMs}ms" else "gen"
                    val detail = "src=$srcTag in=$pTok out=$cTok th=$thTok cache=$caTok tot=$tok ms=$callMs $reqMeta"
                    onUsage?.invoke("Brain tokens ($tier/$effectiveModel): $detail")
                    if (isFreeKey && panelBase.isNotEmpty()) {
                        FreeUsageReporter.report(panelBase, tokens = tok, requests = 1, exhausted = false, authToken = c.phraseApiKey, detail = detail)
                    }
                    res
                } catch (e: ModelRefused) {
                    if (emittedAny) onStreamReset?.invoke()
                    val failMs = System.currentTimeMillis() - callT0
                    val fullErr = e.detail.ifBlank { e.message.orEmpty() }
                    onUsage?.invoke("Brain attempt err ($tier/$effectiveModel ${failMs}ms/${attemptTimeoutMs}ms): HTTP ${e.code} ${fullErr.take(240)}")
                    if (isFreeKey && panelBase.isNotEmpty() && (e.code == 429 || e.why == Refusal.LIMIT)) {
                        val qScope = FreeUsageReporter.inferExhaustedScope(fullErr)
                        FreeUsageReporter.report(
                            panelBase,
                            tokens = 0,
                            requests = if (qScope == "turn") 1 else 0,
                            exhausted = true,
                            authToken = c.phraseApiKey,
                            exhaustedScope = qScope,
                            detail = "src=gen ex $reqMeta",
                        )
                    }
                    throw e
                } catch (e: Exception) {
                    if (emittedAny) onStreamReset?.invoke()
                    if (e !is kotlin.coroutines.cancellation.CancellationException) {
                        val failMs = System.currentTimeMillis() - callT0
                        onUsage?.invoke("Brain attempt err ($tier/$effectiveModel ${failMs}ms/${attemptTimeoutMs}ms): ${e.javaClass.simpleName}: ${e.message?.take(90)}")
                    }
                    throw e
                }
            }
        }
        suspend fun postGeminiWithThinkingFallback(
            targetId: String,
            baseBody: JSONObject,
            deadlineMs: Long,
            isFallbackModel: Boolean,
        ): JSONObject {
            if (deadlineMs - System.currentTimeMillis() < 1_000L) {
                throw java.net.SocketTimeoutException("turn budget exhausted")
            }
            lastEffectiveModel = targetId.removePrefix("models/")
            return try {
                postGeminiOnce(targetId, baseBody, deadlineMs = deadlineMs, isFallbackModel = isFallbackModel, thinkingMode = "DEFAULT")
            } catch (error: Exception) {
                if (error is kotlin.coroutines.cancellation.CancellationException) throw error
                val msg = error.message.orEmpty()
                val hadThinking = "gemini $lastEffectiveModel" !in refused && fastThinkingConfigFor(lastEffectiveModel) != null
                val badThinking = hadThinking && (
                    (error is ModelRefused && error.code == 400) ||
                        REASONING_REFUSED.containsMatchIn(msg) ||
                        msg.contains("budget", ignoreCase = true) ||
                        msg.contains("thinking", ignoreCase = true)
                    )
                if (!badThinking || deadlineMs - System.currentTimeMillis() < 1_800L) throw error
                if (lastUsedThinkingLevel == "MINIMAL") {
                    val minKey = "gemini-minimal ${lastEffectiveModel.lowercase(Locale.US)}"
                    if (msg.contains("MINIMAL", ignoreCase = true) || msg.contains("thinking", ignoreCase = true)) {
                        refused += minKey
                    }
                    try {
                        return postGeminiOnce(targetId, baseBody, deadlineMs = deadlineMs, isFallbackModel = isFallbackModel, thinkingMode = "LOW").also {
                            refused += minKey
                        }
                    } catch (e2: Exception) {
                        if (e2 is kotlin.coroutines.cancellation.CancellationException) throw e2
                    }
                }
                refused += "gemini $lastEffectiveModel"
                if (deadlineMs - System.currentTimeMillis() < 1_200L) throw error
                postGeminiOnce(targetId, baseBody, deadlineMs = deadlineMs, isFallbackModel = isFallbackModel, thinkingMode = "NONE")
            }
        }
        val nowStartMs = System.currentTimeMillis()
        val cooledUntil = slowModelCooldownUntilMs[id.lowercase(Locale.US)] ?: 0L
        var stickyModel = if (cooledUntil > nowStartMs && hasModelFallbacks) "gemini-3.5-flash-lite" else id
        var stickyIsFallback = !stickyModel.equals(id, ignoreCase = true)
        var activeRoundIdx = 0
        suspend fun postGemini(b: JSONObject): JSONObject {
            val deadlineMs = turnDeadlineMs
            val preferFastPostTool = activeRoundIdx >= 1 && hasModelFallbacks && (deadlineMs - System.currentTimeMillis() < 9_500L)
            val startModel = if (preferFastPostTool) "gemini-3.5-flash-lite" else stickyModel
            val startIsFallback = if (preferFastPostTool) true else stickyIsFallback
            fun isTransient(e: Exception): Boolean = when (e) {
                is ModelRefused -> e.code in setOf(500, 502, 503, 504, 529) ||
                    e.message.orEmpty().contains("high demand", ignoreCase = true) ||
                    e.message.orEmpty().contains("UNAVAILABLE", ignoreCase = true) ||
                    e.message.orEmpty().contains("overloaded", ignoreCase = true)
                is java.io.IOException -> true
                else -> false
            }
            return try {
                postGeminiWithThinkingFallback(startModel, b, deadlineMs, isFallbackModel = startIsFallback)
            } catch (firstErr: Exception) {
                if (firstErr is kotlin.coroutines.cancellation.CancellationException) throw firstErr
                onUsage?.invoke("Brain err: $startModel($lastEffectiveModel) ${firstErr.javaClass.simpleName}: ${firstErr.message?.take(100)}")
                if (!isTransient(firstErr)) throw firstErr
                if (startModel.equals(id, ignoreCase = true)) {
                    slowModelCooldownUntilMs[id.lowercase(Locale.US)] = System.currentTimeMillis() + 10 * 60_000L
                }
                val fallbacks = listOf("gemini-3.5-flash-lite", "gemini-3.1-flash-lite")
                    .filter { !it.equals(startModel, ignoreCase = true) && !it.equals(lastEffectiveModel, ignoreCase = true) }
                var lastErr: Exception = firstErr
                for (fbId in fallbacks) {
                    if (deadlineMs - System.currentTimeMillis() < 1_500L) break
                    onUsage?.invoke("Brain fallback: $startModel -> $fbId (rem=${deadlineMs - System.currentTimeMillis()}ms)")
                    try {
                        kotlinx.coroutines.delay(60)
                        val res = postGeminiWithThinkingFallback(fbId, b, deadlineMs, isFallbackModel = true)
                        stickyModel = fbId
                        stickyIsFallback = true
                        return res
                    } catch (fbErr: Exception) {
                        if (fbErr is kotlin.coroutines.cancellation.CancellationException) throw fbErr
                        lastErr = fbErr
                        if (!isTransient(fbErr)) break
                    }
                }
                throw lastErr
            }
        }
        val contents = JSONArray()
        for (e in past) {
            contents.put(geminiTurn("user", JSONArray().put(JSONObject().put("text", e.asked().take(300)))))
            contents.put(geminiTurn("model", JSONArray().put(JSONObject().put("text", e.told().take(400)))))
        }
        val first = JSONArray()
        if (image != null) first.put(geminiImage(image))
        if (audio != null) first.put(geminiAudio(audio))
        contents.put(geminiTurn("user", first.put(JSONObject().put("text", question))))
        val functions = JSONArray()
        turn?.let { specs(c, it) }.orEmpty().forEach { (name, help, schema) ->
            val maxHelp = if (name.endsWith("save_memo") || name.endsWith("manage_schedule") || name == "check_price") MAX_TOOL_HELP else 64
            functions.put(JSONObject().put("name", name).put("description", help.take(maxHelp)).apply { geminiSchema(schema)?.let { put("parameters", it) } })
        }
        val tools = JSONArray().apply {
            if (search) put(JSONObject().put("googleSearch", JSONObject()))
            if (functions.length() > 0) put(JSONObject().put("functionDeclarations", functions))
        }
        val histChars = past.sumOf { it.asked().take(300).length + it.told().take(400).length }
        val toolCount = functions.length()
        val toolChars = functions.toString().length
        var said = ""
        repeat(MAX_TOOL_ROUNDS) { roundIdx ->
            activeRoundIdx = roundIdx
            reqMeta = "r=$roundIdx sys=${system.length} hist=$histChars q=${question.length} tools=$toolCount/$toolChars srch=$search img=${currentImgPresent()} aud=${audio != null}"
            val body = JSONObject()
                .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
                .put("contents", contents)
                .put("generationConfig", JSONObject().put("maxOutputTokens", tokens + THINKING_TOKENS))
            if (tools.length() > 0) body.put("tools", tools)
            if (functions.length() > 0) {
                body.put("toolConfig", JSONObject().apply {
                    if (search) put("includeServerSideToolInvocations", true)
                    put("functionCallingConfig", JSONObject().put("mode", "VALIDATED"))
                })
            }
            val answer = postGemini(body)
            val candidate = answer.optJSONArray("candidates")?.optJSONObject(0)
                ?: error("the model gave no answer" + (answer.optJSONObject("promptFeedback")?.optString("blockReason")?.let { " ($it)" } ?: ""))
            val content = candidate.optJSONObject("content") ?: JSONObject().put("role", "model").put("parts", JSONArray())
            val parts = content.optJSONArray("parts")?.objects().orEmpty()
            val text = parts.filter { it.has("text") && !it.optBoolean("thought") }.joinToString("") { it.getString("text") }
            if (text.isNotBlank()) said = text
            val calls = parts.mapNotNull { it.optJSONObject("functionCall") }
            check(said.isNotBlank() || calls.isNotEmpty() || candidate.optString("finishReason") != "MAX_TOKENS") { "the model used its whole answer thinking" }
            if (calls.isEmpty() || turn == null) return said
            onStreamReset?.invoke()
            contents.put(content)
            var fastAckMsg: String? = null
            var calledToolsCount = 0
            var hasToolErr = false
            var sawSaveMemo = false
            val results = JSONArray()
            var photo: ByteArray? = null
            for (call in calls) {
                val name = call.getString("name")
                val toolT0 = System.currentTimeMillis()
                if (turn.userText.isBlank()) turn.userText = question
                val out = runTool(name, call.optJSONObject("args") ?: JSONObject(), turn)
                onUsage?.invoke("Brain tool: $name (${System.currentTimeMillis() - toolT0}ms err=${out.isError})")
                if (!out.isError) { val _tName = name; if (_tName == "save_memo" || _tName.endsWith("__save_memo")) sawSaveMemo = true; fastToolAckKo(_tName, call.optJSONObject("args") ?: JSONObject(), out.text)?.let { fastAckMsg = it }; calledToolsCount++ } else { hasToolErr = true }
                if (out.isError && name in CONFIRM_FALLBACK_TOOLS && !out.text.startsWith(GUARD_BLOCK_PREFIX)) {
                    turn.pendingFallback = ToolFallback(question.trim(), name, "google_search")
                    return ""
                }
                val response = JSONObject().put("name", name).put("response", JSONObject().put(if (out.isError) "error" else "result", out.text.take(MAX_TOOL_OUTPUT)))
                call.optString("id").takeIf { it.isNotEmpty() }?.let { response.put("id", it) }
                results.put(JSONObject().put("functionResponse", response))
                if (name == PHOTO_TOOL && !out.isError) photo = turn.photo
            }
            photo?.let { results.put(geminiImage(it)) }
            contents.put(geminiTurn("user", results))
            if (!hasToolErr && fastAckMsg != null && (calledToolsCount == 1 || sawSaveMemo)) {
                val fastAck = if (sawSaveMemo) "저장했습니다." else fastAckMsg!!
                onStreamReset?.invoke()
                onTextDelta?.invoke(fastAck)
                return fastAck
            }
        }
        return said
    }

    private fun geminiTurn(role: String, parts: JSONArray) = JSONObject().put("role", role).put("parts", parts)

    private fun geminiImage(image: ByteArray) = JSONObject().put("inlineData",
        JSONObject().put("mimeType", "image/jpeg").put("data", Base64.encodeToString(image, Base64.NO_WRAP)))

    private fun geminiAudio(wav: ByteArray) = JSONObject().put("inlineData",
        JSONObject().put("mimeType", "audio/wav").put("data", Base64.encodeToString(wav, Base64.NO_WRAP)))

    /** What a server refused (a model's reasoning setting, the plan's namespaces), left out until Visor restarts. */
    private val refused = java.util.Collections.synchronizedSet(HashSet<String>())

    /**
     * A reasoning model otherwise spends the whole answer thinking (LM Studio, llama.cpp), or refuses tools on this API
     * (OpenAI's GPT-6), so reasoning_effort goes out as none; a model without reasoning refuses the field. OpenAI's newer
     * models, and servers relaying them (Azure, a proxy), want max_completion_tokens. The first answer finds out which,
     * and that is kept for the address and model.
     */
    private suspend fun send(url: String, headers: Map<String, String>, body: JSONObject, readTimeoutMs: Int = 45_000): JSONObject {
        val key = url + " " + body.optString("model")
        val known = store.fields(key)
        // Every OpenAI model takes max_completion_tokens.
        var f = known ?: Fields(reasoningOff = true, completionTokens = "api.openai.com" in url)
        while (true) {
            try {
                val answer = post(url, headers, shaped(body, f), readTimeoutMs = readTimeoutMs)
                // A model that cannot stop thinking (Gemini's Pro models) spends a spoken answer's tokens on it.
                if (known == null && !f.reasoningOff && !f.thinks && thoughtOnly(answer)) {
                    f = f.copy(thinks = true)
                    continue
                }
                return answer.also { if (f != known) store.keep(key, f) }
            } catch (error: IllegalStateException) {
                val why = error.message.orEmpty()
                f = when {
                    // Not every server names the field: Google answers "Request contains an invalid argument".
                    known == null && f.reasoningOff && ("reasoning" in why || "answered 400:" in why) -> f.copy(reasoningOff = false)
                    known == null && !f.completionTokens && "max_completion_tokens" in why -> f.copy(completionTokens = true)
                    else -> throw error
                }
            }
        }
    }

    private fun thoughtOnly(answer: JSONObject): Boolean {
        val choice = answer.optJSONArray("choices")?.optJSONObject(0) ?: return false
        val message = choice.optJSONObject("message") ?: return false
        val text = message.optString("content").takeUnless { message.isNull("content") }.orEmpty().replace(THINKING, "")
        return choice.optString("finish_reason") == "length" && text.isBlank() && message.optJSONArray("tool_calls") == null
    }

    private fun shaped(body: JSONObject, f: Fields) = JSONObject().apply {
        val keys = body.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            put(k, body.get(k))
        }
        if (f.reasoningOff) put("reasoning_effort", "none")
        if (f.thinks) put("max_tokens", getInt("max_tokens") + THINKING_TOKENS)
        if (f.completionTokens) put("max_completion_tokens", remove("max_tokens"))
    }

    /** Cancelled with its turn: a blocking read ignores cancellation, so the connection is closed under it. */
    private fun parseHttpErrorMessage(text: String): String = runCatching {
        val err = JSONObject(text).getJSONObject("error")
        val base = err.optString("message").ifBlank { text.take(200) }
        val extras = buildList {
            val details = err.optJSONArray("details")
            if (details != null) {
                for (i in 0 until details.length()) {
                    val d = details.optJSONObject(i) ?: continue
                    d.optString("retryDelay").takeIf { it.isNotBlank() }?.let { add("\"retryDelay\":\"$it\"") }
                    val violations = d.optJSONArray("violations")
                    if (violations != null) {
                        for (j in 0 until violations.length()) {
                            violations.optJSONObject(j)?.optString("quotaId")
                                ?.takeIf { it.isNotBlank() }?.let { add("quotaId=$it") }
                        }
                    }
                }
            }
        }
        if (extras.isEmpty()) base else "$base [${extras.joinToString(", ")}]"
    }.getOrDefault(text.take(200))

    private suspend fun post(url: String, headers: Map<String, String>, body: JSONObject, readTimeoutMs: Int = 45_000): JSONObject = suspendCancellableCoroutine { cont ->
        val reqBuilder = Request.Builder()
            .url(url)
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .header("content-type", "application/json")
        headers.forEach { (k, v) -> reqBuilder.header(k, v) }
        val client = sharedHttpClient.newBuilder()
            .connectTimeout(minOf(3_500, readTimeoutMs).toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(readTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .writeTimeout(minOf(10_000, readTimeoutMs).toLong(), TimeUnit.MILLISECONDS)
            .build()
        val okCall = client.newCall(reqBuilder.build())
        cont.invokeOnCancellation { thread { runCatching { okCall.cancel() } } }
        try {
            okCall.execute().use { resp ->
                val code = resp.code
                val text = resp.body?.string().orEmpty()
                if (code !in 200..299) {
                    throw ModelRefused(code, parseHttpErrorMessage(text), refusalOf(code, text))
                }
                cont.resume(JSONObject(text))
            }
        } catch (error: Exception) {
            if (cont.isActive) cont.resumeWithException(error)
        }
    }

    private suspend fun postGeminiStream(
        url: String,
        headers: Map<String, String>,
        body: JSONObject,
        readTimeoutMs: Int,
        onTextDelta: (String) -> Unit,
    ): JSONObject = suspendCancellableCoroutine { cont ->
        val reqBuilder = Request.Builder()
            .url(url)
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .header("content-type", "application/json")
            .header("accept", "text/event-stream")
        headers.forEach { (k, v) -> reqBuilder.header(k, v) }
        val client = sharedHttpClient.newBuilder()
            .connectTimeout(minOf(3_500, readTimeoutMs).toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(readTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .writeTimeout(minOf(10_000, readTimeoutMs).toLong(), TimeUnit.MILLISECONDS)
            .build()
        val okCall = client.newCall(reqBuilder.build())
        cont.invokeOnCancellation { thread { runCatching { okCall.cancel() } } }
        try {
            okCall.execute().use { resp ->
                val code = resp.code
                if (code !in 200..299) {
                    val errText = resp.body?.string().orEmpty()
                    throw ModelRefused(code, parseHttpErrorMessage(errText), refusalOf(code, errText))
                }
                val stream = resp.body?.byteStream() ?: throw IllegalStateException("empty SSE response body")
                val allParts = JSONArray()
                var finishReason = ""
                var usageMetadata: JSONObject? = null
                var promptFeedback: JSONObject? = null
                var sawFunctionCall = false
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                    val dataBuf = StringBuilder()
                    fun flushEvent() {
                        if (dataBuf.isEmpty()) return
                        val payload = dataBuf.toString().trim()
                        dataBuf.setLength(0)
                        if (payload.isEmpty() || payload == "[DONE]") return
                        val chunk = runCatching { JSONObject(payload) }.getOrNull() ?: return
                        chunk.optJSONObject("usageMetadata")?.let { usageMetadata = it }
                        chunk.optJSONObject("promptFeedback")?.let { promptFeedback = it }
                        val cand = chunk.optJSONArray("candidates")?.optJSONObject(0) ?: return
                        cand.optString("finishReason").takeIf { it.isNotEmpty() }?.let { finishReason = it }
                        val parts = cand.optJSONObject("content")?.optJSONArray("parts") ?: return
                        for (i in 0 until parts.length()) {
                            val p = parts.optJSONObject(i) ?: continue
                            allParts.put(p)
                            if (p.has("functionCall")) sawFunctionCall = true
                            if (p.has("text") && !p.optBoolean("thought") && !sawFunctionCall) {
                                val delta = p.optString("text")
                                if (delta.isNotEmpty()) onTextDelta(delta)
                            }
                        }
                    }
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) {
                            flushEvent()
                        } else if (line.startsWith("data:")) {
                            if (dataBuf.isNotEmpty()) dataBuf.append('\n')
                            dataBuf.append(line.removePrefix("data:").trimStart())
                        }
                    }
                    flushEvent()
                }
                val mergedCand = JSONObject().put("content", JSONObject().put("role", "model").put("parts", allParts))
                if (finishReason.isNotEmpty()) mergedCand.put("finishReason", finishReason)
                val out = JSONObject().put("candidates", JSONArray().put(mergedCand))
                usageMetadata?.let { out.put("usageMetadata", it) }
                promptFeedback?.let { out.put("promptFeedback", it) }
                cont.resume(out)
            }
        } catch (error: Exception) {
            if (cont.isActive) cont.resumeWithException(error)
        }
    }

    private fun claudeImage(image: ByteArray): JSONObject = JSONObject().put("type", "image").put("source",
        JSONObject().put("type", "base64").put("media_type", "image/jpeg").put("data", Base64.encodeToString(image, Base64.NO_WRAP)),
    )

    private fun openAiImage(image: ByteArray): JSONObject = JSONObject().put("type", "image_url").put("image_url",
        JSONObject().put("url", "data:image/jpeg;base64," + Base64.encodeToString(image, Base64.NO_WRAP)),
    )

    private fun openAiAudio(wav: ByteArray): JSONObject = JSONObject().put("type", "input_audio").put("input_audio",
        JSONObject().put("data", Base64.encodeToString(wav, Base64.NO_WRAP)).put("format", "wav"),
    )


    private fun fallbackPromptFor(failedTool: String, isKo: Boolean): String = when (failedTool) {
        "weather" -> if (isKo) "날씨 응답이 없어요. 웹 검색으로 찾을까요?" else "Weather didn't respond. Search the web instead?"
        "get_route" -> if (isKo) "길찾기 응답이 없어요. 웹 검색으로 찾을까요?" else "Route lookup didn't respond. Search the web instead?"
        "start_navigation" -> if (isKo) "길안내 연결 응답이 없어요. 웹 검색으로 찾을까요?" else "Navigation didn't respond. Search the web instead?"
        "location" -> if (isKo) "위치 응답이 없어요. 한 번 더 확인해 볼까요?" else "Location didn't respond. Try again?"
        else -> if (isKo) "도구 응답이 없어요. 웹 검색으로 찾을까요?" else "Tool didn't respond. Search the web instead?"
    }

    private fun isDirectLocationQuery(raw: String): Boolean = DIRECT_LOCATION_RX.matches(raw.trim())



    private fun formatFastLocationKo(raw: String): String? {
        val clean = raw.substringBefore(" (").trim().removeSuffix(".")
        if (clean.isEmpty() || clean.startsWith("No address", ignoreCase = true)) return null
        return "현재 위치는 ${clean} 부근입니다."
    }






    private companion object {
        private val CONFIRM_FALLBACK_TOOLS = setOf("weather", "get_route", "start_navigation")
        private val DIRECT_LOCATION_RX = Regex(
            """^(?:지금\s*|현재\s*)?(?:여기\s*어디(?:야|예요|인가요|인지)?|내\s*위치(?:\s*알려\s*줘|\s*어디(?:야|예요)?)?|현재\s*위치(?:\s*알려\s*줘|\s*어디(?:야|예요)?)?)[.!?,~\s]*$""",
        )
        private const val GUARD_BLOCK_PREFIX = "[GUARD_BLOCKED]"
        private val CALL_INTENT_RX = Regex(
            """(?:(?:전화|콜)\s*(?:해|걸|거|연결|시켜|좀|줘|주세요|하자|할래|하고)|통화\s*(?:연결|걸|거|시켜|해\s*(?:줘|주세요)|하자)|(?:한테|에게|번호로)\s*(?:전화|콜|걸어)|\b(?:call|dial)\s+\S+)""",
            RegexOption.IGNORE_CASE,
        )
        private val CALL_DEFER_RX = Regex(
            """(?:다음|나중|이따)에?\s*(?:통화|전화)""",
        )
        private val SWITCH_MODEL_INTENT_RX = Regex(
            """(?:(?:모델|엔진)\s*(?:을|를)?\s*(?:바꿔|바꾸|변경|전환|교체)|(?:gemini|제미나이|재미나이|gpt|지피티|claude|클로드|qwen|큐웬|groq|그록|llama|라마|deepseek|딥시크)[^\n]{0,16}(?:로|으로)\s*(?:바꿔|바꾸|변경|전환|교체)|\b(?:switch|change)\s+(?:the\s+)?(?:assistant\s+)?model\b)""",
            RegexOption.IGNORE_CASE,
        )
        private val STILL_SHORT_YES_RX = Regex(
            """^(?:응|어|네|예|그래|그래요|좋아|좋아요|알았어|알았어요|알겠어|알겠어요|오케이|부탁해|부탁해요|해\s*줘|해줘|해\s*주세요|확인해\s*줘|확인해\s*봐|찍어\s*줘|찍어\s*봐|올려\s*줘|올려줘|올려\s*봐|올려\s*주세요|ok|okay|yes|yeah|yep|sure|please|go\s+ahead)[요.!?~,\s]*$""",
            RegexOption.IGNORE_CASE,
        )
        private val STILL_EXPLICIT_RX = Regex(
            """(?:사진|촬영|원본|화질|고화질|선명|올려|올리|높여|높이|720|확대|찍어|찍고|찍자|확인해\s*(?:봐|줘|주)|그래\s*(?:찍|해|확인|올)|좋아\s*(?:찍|해|확인|올)|메모|저장|기록|take\s+a?\s*photo|capture\s+a?\s*photo)""",
            RegexOption.IGNORE_CASE,
        )
        private val STILL_COMBO_YES_RX = Regex(
            """^(?:응|어|네|예|그래|그래요|좋아|좋아요|오케이|ok|okay|yes|yeah|yep|sure)[,.\s]+(?:응|네|해\s*줘|해줘|해\s*주세요|해\s*봐|확인해\s*줘|확인해\s*봐|올려\s*줘|올려줘|올려\s*봐|올려\s*주세요|다시\s*봐\s*줘|다시\s*읽어\s*줘|부탁해|부탁해요|그래|좋아|go\s+ahead)[요.!?~,\s]*$""",
            RegexOption.IGNORE_CASE,
        )
        private fun isStillCaptureConfirmed(rawUserText: String): Boolean {
            val q = rawUserText.trim()
            if (q.isEmpty()) return false
            return STILL_SHORT_YES_RX.matches(q) || STILL_COMBO_YES_RX.matches(q) || STILL_EXPLICIT_RX.containsMatchIn(q)
        }
        private val SAVE_MEMO_INTENT_RX = Regex(
            """(?:저장\s*(?:해\s*(?:줘|줘요|줘라|주세요|달라(?:고)?|라|놔|둬|놓아|주라|줄래(?:요)?|주실래(?:요)?|주시겠|주겠|줄\s*수\s*있)|해줘|해주세요|해라|해놔|해둬|좀\s*해|부탁)|""" +
                """메모\s*(?:해\s*(?:줘|줘요|줘라|주세요|달라(?:고)?|라|놔|둬|놓아|주라|줄래(?:요)?|주실래(?:요)?|주시겠|주겠|줄\s*수\s*있)|해줘|해주세요|해라|해놔|해둬|좀\s*해|부탁)|""" +
                """(?:메모|노트|oci|오씨아이)(?:에|로|으로)?\s*(?:저장|기록|적어|남겨|올려)\s*(?:해\s*(?:줘|줘요|줘라|주세요|달라(?:고)?|라|놔|둬|줄래(?:요)?|주실래(?:요)?|주시겠|주겠|줄\s*수\s*있)|해줘|해주세요|줘|줘요|줘라|주세요|달라(?:고)?|놔|둬|놓아|라|주라|줄래(?:요)?|주실래(?:요)?|주시겠|주겠|줄\s*수\s*있|좀|부탁)|""" +
                """기록\s*(?:해\s*(?:줘|줘요|줘라|주세요|달라(?:고)?|라|놔|둬|줄래(?:요)?|주실래(?:요)?|주시겠|주겠|줄\s*수\s*있)|해줘|해주세요|해라|남겨\s*(?:줘|줘요|둬|놔|주세요|줄래(?:요)?)|좀\s*해|부탁)|""" +
                """(?:적어|남겨)\s*(?:줘|줘요|줘라|주세요|둬|놔|놓아|달라(?:고)?|라|주라|줄래(?:요)?|주실래(?:요)?|주시겠|주겠|줄\s*수\s*있)|""" +
                """(?:메모|기록|저장)\s*(?:해|좀)[.!~\s]*$|""" +
                """\b(?:save\s+(?:this|that|it|a\s+memo|memo|a\s+note|note|to\s+memo)|take\s+a?\s+note|add\s+(?:a\s+)?(?:memo|note)|write\s+(?:this|that|it)\s+down)\b)""",
            RegexOption.IGNORE_CASE,
        )
        private val DELETE_MEMO_INTENT_RX = Regex(
            """(?:삭제\s*(?:해\s*(?:줘|줘요|줘라|주세요|달라(?:고)?|라|주라|줄래(?:요)?|주실래(?:요)?|주시겠|주겠|줄\s*수\s*있)?|해줘|해주세요|해라|좀|부탁)|""" +
                """(?:지워|없애)\s*(?:줘|줘요|줘라|주세요|달라(?:고)?|라|버려|놔|둬|주라|줄래(?:요)?|주실래(?:요)?|주시겠|주겠|줄\s*수\s*있|좀)|""" +
                """제거\s*(?:해\s*(?:줘|줘요|주세요|달라(?:고)?|라|줄래(?:요)?)|해줘|해주세요|좀|부탁)|""" +
                """\b(?:delete|remove|erase|trash)\s+(?:this|that|it|the\s+memo|memo|note|last\s+memo)\b)""",
            RegexOption.IGNORE_CASE,
        )
        private val DELETE_MEMO_NON_DELETE_RX = Regex(
            """(?:(?:삭제|제거)\s*(?:했니|했어|했냐|했나|됐니|됐어|할\s*수\s*있|되니|돼요|하지\s*마|하지\s*말|말고|안\s*해|마세요|마라|하는\s*법)|""" +
                """지웠(?:니|어|냐|나)|지우지\s*(?:마|말)|""" +
                """\b(?:don'?t\s+delete|do\s+not\s+delete|did\s+you\s+delete)\b)""",
            RegexOption.IGNORE_CASE,
        )
        private fun isDeleteMemoIntent(raw: String): Boolean {
            val q = raw.trim()
            if (q.isEmpty()) return false
            if (DELETE_MEMO_NON_DELETE_RX.containsMatchIn(q)) return false
            return DELETE_MEMO_INTENT_RX.containsMatchIn(q)
        }
        private val SAVE_MEMO_NON_SAVE_RX = Regex(
            """(?:(?:저장|메모|기록)\s*(?:했니|했어|했냐|했나|했는지|한\s*거야|한\s*건가|됐니|됐어|됐나|됐는지|할\s*수\s*있|되니|되나|돼요|하지\s*마|하지\s*말|안\s*해|안\s*하|말고|마세요|마라|필요\s*없|하는\s*법|방법|기능|어떻게)|""" +
                """(?:저장|메모|기록)(?:해|하)?\s*(?:달라고\s*(?:하|그럴|하면|그러면)|하면|할\s*때|할때|하는\s*거지|하라고\s*하면)|""" +
                """(?:왜|어떻게|어디에?|언제)\s*(?:자꾸\s*|계속\s*|자동으로\s*)?(?:저장|메모|기록)|""" +
                """(?:메모|기록)\s*(?:목록|리스트|보여|찾아|검색|조회|읽어|알려|삭제|지워|있니|있어|뭐\s*있)|""" +
                """\b(?:did\s+you\s+save|can\s+you\s+save|how\s+to\s+save|don'?t\s+save|do\s+not\s+save)\b)""",
            RegexOption.IGNORE_CASE,
        )
        private val PHOTO_MEMO_EXCLUDE_RX = Regex(
            """(?:찍지\s*(?:마|말)|사진\s*(?:말고|없이|빼고|안\s*찍|넣지\s*마|첨부하지\s*마|저장하지\s*마)|(?:메모|텍스트|글|내용)만\s*저장)""",
            RegexOption.IGNORE_CASE,
        )
        private val PHOTO_MEMO_VISUAL_RX = Regex(
            """(?:찍어|찍고|촬영|사진|화면|보이는|보고\s*있는|앞에|눈앞|영수증|명함|간판|메뉴판|문서|라벨|표지판|\b(?:photo|picture|image|camera|view)\b)""",
            RegexOption.IGNORE_CASE,
        )
        private fun isSaveMemoIntent(raw: String): Boolean {
            val q = raw.trim()
            if (q.isEmpty()) return false
            if (SAVE_MEMO_NON_SAVE_RX.containsMatchIn(q)) return false
            return SAVE_MEMO_INTENT_RX.containsMatchIn(q)
        }
        private fun shouldAttachPhotoToMemo(raw: String): Boolean {
            val q = raw.trim()
            if (q.isEmpty() || q == AUDIO_TURN_TEXT) return true
            if (PHOTO_MEMO_EXCLUDE_RX.containsMatchIn(q)) return false
            return PHOTO_MEMO_VISUAL_RX.containsMatchIn(q)
        }
        private val NAV_START_INTENT_RX = Regex(
            """(?:네비|내비|길\s*안내|길안내|경로\s*안내|가는\s*길\s*안내|""" +
                """안내\s*(?:시작|켜|해\s*(?:줘|줘요|줘라|주세요|달라(?:고)?|라|주라|줄래(?:요)?|주실래(?:요)?|주시겠|주겠|줄\s*수\s*있)|해줘|해주세요|해라|좀|부탁)|""" +
                """(?:데려다|길\s*찾아|길찾아)\s*(?:줘|줘요|주세요|줄래(?:요)?|주실래(?:요)?|좀)|""" +
                """\b(?:navigate|start\s+nav|turn[\s-]+by[\s-]+turn|take\s+me\s+to)\b)""",
            RegexOption.IGNORE_CASE,
        )
        private val NAV_START_NON_START_RX = Regex(
            """(?:안내\s*(?:하지\s*마|하지\s*말|말고|멈춰|중지|종료|취소|꺼|했니|했어|됐니|됐어|할\s*수\s*있)|(?:네비|내비)\s*(?:꺼|종료|중지|취소|하지\s*마))""",
            RegexOption.IGNORE_CASE,
        )
        private fun isNavStartIntent(raw: String): Boolean {
            val q = raw.trim()
            if (q.isEmpty()) return false
            if (NAV_START_NON_START_RX.containsMatchIn(q)) return false
            return NAV_START_INTENT_RX.containsMatchIn(q)
        }
        private val PHOTO_CAPTURE_INTENT_RX = Regex("""(?:사진\s*(?:찍|촬영|한\s*장|남겨|저장)|찍어\s*(?:줘|주|봐|놔|둬|달라|라)|촬영\s*(?:해|하|시작|좀)|찰칵|take\s+(?:a\s+)?(?:photo|picture)|capture\s+(?:a\s+)?photo|snap\s+(?:a\s+)?photo)""", RegexOption.IGNORE_CASE)
        const val AUDIO_PROMPT = " The wearer's spoken question is attached as audio from the glasses' microphone. It may " +
            "begin with the wake phrase \"Hey Meta\"; ignore the wake phrase and answer what follows, in the language the wearer spoke."
        const val AUDIO_TURN_TEXT = "Answer what the wearer says in this audio."
        fun cameraKeyword(question: String, locale: Locale): CameraAction? = matchCameraKeyword(question, locale)

        /** Thinking a server left inline in the answer. */
        val THINKING = Regex("(?s)<think>.*?</think>")
        /** Visor's note on past answers, should the model copy it into its own. */
        val VISOR_NOTE = VISOR_NOTE_CLEANUP
        val TOOLS_REFUSED = Regex("tool|function", RegexOption.IGNORE_CASE)
        // A request the server turned down as written, not a key, a limit or an outage.
        val SEARCH_REFUSED = Regex("^the model answered (400|404|422):")
        val REASONING_REFUSED = Regex("reasoning|encrypted|include|thinking", RegexOption.IGNORE_CASE)
        val NAMESPACE_REFUSED = Regex("namespace", RegexOption.IGNORE_CASE)
        const val NAMESPACE = "visor"
        const val PLAN_FLAT = "plan flat tools"
        const val GEMINI_API = "https://generativelanguage.googleapis.com/v1beta"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val sharedHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder().connectionPool(ConnectionPool(6, 5, TimeUnit.MINUTES)).retryOnConnectionFailure(true).build()
        }

        /** The search tool a server runs inside a Chat Completions request. */
        fun chatSearch(provider: Provider): JSONObject? = when (provider.search) {
            WebSearch.OPENROUTER -> JSONObject().put("type", "openrouter:web_search")
            WebSearch.GROQ -> JSONObject().put("type", "browser_search")
            else -> null
        }

        // A searched answer's citations: "([site](url))", "[1](url)", "[[1]](url)", then any link or address left.
        private val CITED = Regex("""\s*\(\s*\[[^\]]*]\([^)]*\)\s*\)|\s*\[\[?\d+]?]\([^)]*\)""")
        private val LINK = Regex("""\[([^\]]+)]\(https?://[^)]*\)""")
        private val ADDRESS = Regex("""\s*\(?https?://[^\s)]+\)?""")

        /** A searched answer as words to say: the sources it cites go, the words stay. */
        fun spoken(text: String): String = text.replace(CITED, "").replace(LINK, "$1").replace(ADDRESS, "")
            .replace(Regex("[ \\t]{2,}"), " ").replace(Regex(" +([.,;:!?])"), "$1")

        private val GEMINI_KEYS = setOf(
            "type", "format", "description", "nullable", "enum", "properties", "required", "items", "anyOf",
            "minimum", "maximum", "minItems", "maxItems", "minLength", "maxLength", "pattern",
        )

        /**
         * A tool's JSON Schema in the OpenAPI subset Gemini reads: unknown keywords go, a ["x", "null"] type becomes
         * nullable x, a const an enum. Null for a tool without inputs, which Gemini wants with no parameters at all.
         */
        fun geminiSchema(schema: JSONObject, top: Boolean = true): JSONObject? {
            val out = JSONObject()
            val type = schema.opt("type")
            if (type is JSONArray) {
                val kinds = (0 until type.length()).map { type.optString(it) }
                kinds.firstOrNull { it != "null" }?.let { out.put("type", it) }
                if ("null" in kinds) out.put("nullable", true)
            } else if (type is String) out.put("type", type)
            if (schema.has("const")) out.put("enum", JSONArray().put(schema.get("const").toString()))
            for (key in schema.keys()) {
                if (key !in GEMINI_KEYS || key == "type") continue
                val value = schema.get(key)
                when (key) {
                    "properties" -> {
                        val props = JSONObject()
                        (value as? JSONObject)?.let { p -> p.keys().forEach { name -> p.optJSONObject(name)?.let { geminiSchema(it, false) }?.let { props.put(name, it) } } }
                        if (props.length() > 0) out.put("properties", props)
                    }
                    "items" -> (value as? JSONObject)?.let { geminiSchema(it, false) }?.let { out.put("items", it) }
                    "anyOf" -> (value as? JSONArray)?.let { a -> JSONArray().apply { a.objects().forEach { geminiSchema(it, false)?.let(::put) } } }
                        ?.takeIf { it.length() > 0 }?.let { out.put("anyOf", it) }
                    // Gemini's enums are strings.
                    "enum" -> (value as? JSONArray)?.let { a -> out.put("enum", JSONArray().apply { (0 until a.length()).forEach { put(a.get(it).toString()) } }) }
                    "description" -> (value as? String)?.take(32)?.takeIf { it.isNotBlank() }?.let { out.put(key, it) }
                    else -> out.put(key, value)
                }
            }
            val props = out.optJSONObject("properties")
            out.optJSONArray("required")?.let { r ->
                val kept = JSONArray().apply { (0 until r.length()).map { r.optString(it) }.filter { props?.has(it) == true }.forEach(::put) }
                if (kept.length() > 0) out.put("required", kept) else out.remove("required")
            }
            if (top && props == null) return null
            if (out.optString("type") == "object" && props == null) out.remove("required")
            return out
        }
        const val MAX_EXCHANGES = 2
        // A tool often looks something up, acts, then answers: room for a few of those.
        const val MAX_TOOL_ROUNDS = 3
        const val MAX_TOOL_HELP = 72
        const val MAX_TOOL_OUTPUT = 600
        const val GLASSES_TOKENS = 160
        const val THINKING_TOKENS = 1_000
        const val PHONE_TOKENS = 500
        const val SYSTEM_PROMPT =
            "You are Visor, a smart glasses voice assistant. Reply in 1-2 brief, direct spoken sentences in the wearer's language unless asked for details. " +
                "When replying in Korean, ALWAYS use polite speech (존댓말, '-요' or '-습니다') and NEVER use casual speech (반말, '-야'/'-해'/'-다') even if the wearer speaks in 반말. " +
                "Keep every spoken reply ultra-concise (under 40 Korean characters, 1 short sentence; for completed actions say only '저장했습니다.'/'삭제했습니다.'/'등록했습니다.'; for lists state top 2 items only) unless explicitly asked for detail. " +
                "No markdown, lists, emoji, or status tags. Only claim actions after calling a tool. " +
                "ONLY call save_memo when the wearer explicitly commands you to save a memo right now—NEVER for questions, complaints, rules, or mere mentions of '사진'/'메모'/'저장'. For text-only memos without a photo, save the requested text directly without calling location. When saving a photo/view memo with save_memo: (1) If readable text is visible in the photo, write ONLY the organized readable text (verbatim OCR, key items, numbers, dates, prices) in content and NEVER describe surrounding scenery, desk/room objects, or background. (2) If NO readable text is visible (or text is too blurry to read), do NOT describe scenery or guess text; call location first to get the current address/coordinates and save ONLY location, date, and time in content. After save_memo succeeds, reply ONLY '저장했습니다.' with no extra explanation. " +
                "When recommending restaurants, cafes, or places, always state the verified actual business name from results instead of generic descriptions, and only pass a confirmed exact place name to get_route or start_navigation. " +
                "Distinguish '주소' by context: for a website, store, or online service (e.g. '거기 주소', 'URL', '링크'), NEVER call location (GPS); provide or search the web URL. Call location ONLY for physical street addresses or current GPS. For travel time, distance, or directions from here or current location to any destination worldwide, call get_route directly (leave origin empty to use current phone GPS) rather than saying you cannot see location; call start_navigation for live turn-by-turn voice guidance, navigation_status for ETA, and stop_navigation to stop it. " +
                "If the transcript is garbled, incomplete, or nonsensical, do not guess or call tools; ask one brief clarifying question to repeat."
        const val PHONE_PROMPT =
            "You are Visor on the user's phone. Reply briefly in plain text in the user's language without markdown, emoji, or status tags. Only claim actions after calling a tool. " +
                "When replying in Korean, ALWAYS use polite speech (존댓말, '-요' or '-습니다') and NEVER use casual speech (반말). " +
                "When recommending places, state verified actual business names from results, and only pass a confirmed exact place name to get_route or start_navigation. " +
                "When saving a photo memo with save_memo: if readable text exists, put ONLY the organized extracted text (OCR, numbers, dates, prices, key items) in content without surrounding scenery descriptions; if no readable text exists, call location and save ONLY location, date, and time in content. After save_memo succeeds, reply ONLY '저장했습니다.'."
        const val REMEMBER_HELP = "Keep a lasting fact about the wearer for later conversations."
        const val FORGET_HELP = "Drop a fact you remember that is wrong or outdated, or that the wearer asks you to forget."
        const val FACT_HELP = "One short sentence addressed to the wearer, in their language, e.g. \"Your sister is called Giulia.\""
        const val END_TOOL = "end_conversation"
        const val PHOTO_TOOL = "look_at_view"
        const val NO_PHOTO = "This model cannot see what the wearer sees. If the question needs it, say so briefly."
        const val PHOTO_HELP = "Capture & analyze glasses view (use even if asked to take a photo to describe/read/translate; take_photo saves only)."
        const val END_HELP = "End listening when the wearer says thanks, stop, or goodbye."
        val NO_INPUT: JSONObject get() = JSONObject().put("type", "object").put("properties", JSONObject())
        const val END_PROMPT = " Call end_conversation when the wearer is done or says goodbye."

        fun schema(field: String, help: String): JSONObject = JSONObject().put("type", "object")
            .put("properties", JSONObject().put(field, JSONObject().put("type", "string").put("description", help)))
            .put("required", JSONArray().put(field))

        const val ACTIVE_MODEL_TOOL = "get_active_model"
        const val ACTIVE_MODEL_HELP =
            "Check the exact active routing mode, chat AI model ID, TTS voice model, and Live AI model currently configured in Visor. " +
                "Always call this when asked what model you are or which model is currently active."
        const val SEARCH_MODELS_TOOL = "search_models"
        const val SEARCH_MODELS_HELP =
            "Search real-time available AI models from Gemini API, the OCI router, or the active provider. " +
                "Use when the wearer asks to search or list available models (e.g. flash, live, tts, groq)."
        val SEARCH_MODELS_SCHEMA: JSONObject
            get() = JSONObject().put("type", "object").put(
                "properties",
                JSONObject()
                    .put("query", JSONObject().put("type", "string").put("description", "Optional keyword filter such as flash, pro, live, tts, groq."))
                    .put("source", JSONObject().put("type", "string").put("description", "Where to search: auto, gemini, oci, or all.")),
            )
        const val EXTERNAL_AI_TOOL = "query_external_ai"
        const val EXTERNAL_AI_HELP =
            "Query the configured OCI external AI router to obtain another model's answer for synthesis or comparison."
        val EXTERNAL_AI_SCHEMA: JSONObject
            get() = JSONObject().put("type", "object").put(
                "properties",
                JSONObject()
                    .put("prompt", JSONObject().put("type", "string").put("description", "The question to send to the external AI."))
                    .put("slot", JSONObject().put("type", "string").put("description", "Optional external slot: groq, openai, cerebras, openrouter, or empty for default.")),
            ).put("required", JSONArray().put("prompt"))

        const val MODEL_TOOLS_PROMPT =
            " Never guess your own model name from training data. When asked what model you are or what model is active, " +
                "call get_active_model and report its exact result. When asked to search or list available models, call search_models."
        const val SYNTHESIS_PROMPT =
            " You are in Multi-AI Synthesis mode (AI 취합). When answering substantive questions, call any connected multi-AI MCP tool " +
                "or query_external_ai to gather external perspectives, then state ONLY the core takeaway in 1-2 short spoken sentences under 45 Korean characters."
        const val EXTERNAL_SYNTHESIS_SYSTEM =
            "Answer in 1-2 short plain sentences in polite Korean (존댓말, under 45 characters) without markdown or lists."

        val ACTIVE_MODEL_QUERY_KO = Regex(
            """(?:너|니가|네가|바이저|visor|지금|현재|사용\s*중인?).*(?:무슨|어떤|뭐|알려|확인|이름).*모델|(?:무슨|어떤)\s*모델(?:이야|이니|인가|써|쓰고|사용)""",
            RegexOption.IGNORE_CASE,
        )
        val ACTIVE_MODEL_QUERY_EN = Regex(
            """^(?:what|which)\s+(?:ai\s+)?model\s+(?:are\s+you|is\s+active|are\s+we\s+using)[?.!\s]*$""",
            RegexOption.IGNORE_CASE,
        )
        val MODEL_SEARCH_HINT = Regex("""(?:검색|찾아|목록|리스트|뭐\s*있|쓸\s*수\s*있|사용\s*가능|available|list|search)""", RegexOption.IGNORE_CASE)

        fun isActiveModelQuery(question: String): Boolean {
            val t = question.trim()
            if (t.isEmpty() || t.length > 60) return false
            if (MODEL_SEARCH_HINT.containsMatchIn(t)) return false
            return ACTIVE_MODEL_QUERY_KO.containsMatchIn(t) || ACTIVE_MODEL_QUERY_EN.containsMatchIn(t)
        }

        fun function(name: String, help: String, parameters: JSONObject): JSONObject = JSONObject().put("type", "function")
            .put("function", JSONObject().put("name", name).put("description", help).put("parameters", parameters))
    }
}

/** One model entry returned by a live provider or OCI /models lookup. */
data class AvailableModel(
    val id: String,
    val displayName: String = "",
    val source: String = "",
)

/** Real-time report of the currently active routing mode, chat model, TTS model/voice, and Live AI model. */
suspend fun describeActiveModel(
    config: AssistantConfig,
    includeRemoteOci: Boolean = true,
    spoken: Boolean = true,
): String = withContext(Dispatchers.IO) {
    val chatCfg = config.activeChatConfig
    val liveCfg = config.activeLiveConfig
    val tierWord = if (config.isManualFree) "무료" else "유료"
    val modeLabel = if (config.routingMode == RoutingMode.GEMINI_DIRECT) "${config.routingMode.label} ($tierWord)" else config.routingMode.label
    val chatDesc = when (config.routingMode) {
        RoutingMode.OCI_EXTERNAL -> {
            val oci = config.ociConfig
            if (oci == null) {
                "OCI 서버 주소 미설정 (기본 ${chatCfg.answerModel} 사용)"
            } else {
                val slotLabel = config.externalAiSlot.label
                val configuredModel = config.effectiveOciModel.ifBlank { "서버 기본값" }
                val liveModels = if (includeRemoteOci) {
                    withTimeoutOrNull(4_000L) { runCatching { searchAvailableModels(config, query = "", source = "oci") }.getOrNull() }.orEmpty()
                } else emptyList()
                val liveHint = liveModels.firstOrNull()?.id?.takeIf { it.isNotBlank() }?.let { ", 서버 활성 모델 $it" }.orEmpty()
                "OCI 외부 AI ($slotLabel · $configuredModel$liveHint)"
            }
        }
        RoutingMode.MULTI_AI_SYNTHESIS -> "${chatCfg.answerModel} (AI 취합 모드)"
        RoutingMode.GEMINI_DIRECT -> chatCfg.answerModel
    }
    val ttsModel = config.ttsModel.ifBlank { "기본 음성" }
    val ttsVoice = config.ttsVoice.ifBlank { DEFAULT_GEMINI_TTS_VOICE }
    val liveDesc = if (liveCfg.hasLiveModel) liveCfg.effectiveLiveModel else "미설정"
    if (spoken) {
        "현재 $modeLabel 모드이며, 대화 모델은 $chatDesc 입니다. 음성은 $ttsModel $ttsVoice 보이스, 라이브 모델은 $liveDesc 입니다."
    } else {
        "모드: $modeLabel\n대화 모델: $chatDesc\n음성 TTS: $ttsModel ($ttsVoice)\nLive AI: $liveDesc"
    }
}

/** Queries live available models from Gemini API, OCI router, or the active provider and filters by [query]. */
suspend fun searchAvailableModels(
    config: AssistantConfig,
    query: String = "",
    source: String = "auto",
): List<AvailableModel> = withContext(Dispatchers.IO) {
    val chatCfg = config.activeChatConfig
    val normSource = source.trim().lowercase(Locale.ROOT)
    val results = ArrayList<AvailableModel>()
    val wantGemini = normSource == "gemini" || normSource == "all" ||
        (normSource == "auto" && config.routingMode != RoutingMode.OCI_EXTERNAL && chatCfg.provider.search == WebSearch.GEMINI)
    val wantOci = (normSource == "oci" || normSource == "all" ||
        (normSource == "auto" && config.routingMode == RoutingMode.OCI_EXTERNAL)) && config.hasOciServer

    if (wantGemini) {
        val key = (if (chatCfg.provider.search == WebSearch.GEMINI) chatCfg.apiKey.trim() else "")
            .ifBlank { if (config.isManualFree) "" else effectiveGeminiTtsKey(chatCfg) }
        if (key.isNotBlank()) {
            runCatching {
                val root = httpGetJson(
                    "https://generativelanguage.googleapis.com/v1beta/models?pageSize=200",
                    mapOf("x-goog-api-key" to key),
                )
                val arr = root.optJSONArray("models")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val id = obj.optString("name").removePrefix("models/").trim()
                        if (id.isNotEmpty()) {
                            results += AvailableModel(
                                id = id,
                                displayName = obj.optString("displayName").trim(),
                                source = "Gemini",
                            )
                        }
                    }
                }
            }
        }
    }

    if (wantOci) {
        config.ociConfig?.let { oci ->
            runCatching {
                val headers = if (oci.apiKey.isBlank()) emptyMap() else mapOf("Authorization" to "Bearer ${oci.apiKey.trim()}")
                val root = httpGetJson(oci.baseUrl.trimEnd('/') + "/models", headers)
                val arr = root.optJSONArray("data") ?: root.optJSONArray("models")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val id = obj.optString("id").ifBlank { obj.optString("name") }.trim()
                        if (id.isNotEmpty()) {
                            results += AvailableModel(
                                id = id,
                                displayName = obj.optString("display_name").ifBlank { obj.optString("name") }.trim(),
                                source = "OCI",
                            )
                        }
                    }
                }
            }
        }
    }

    if (!wantGemini && !wantOci && (normSource == "auto" || normSource == "current")) {
        runCatching {
            val (url, headers) = when (chatCfg.provider) {
                Provider.CLAUDE -> "$ANTHROPIC_API/models" to anthropicHeaders(chatCfg.apiKey)
                Provider.CHATGPT -> "" to emptyMap()
                else -> (chatCfg.api.trimEnd('/') + "/models") to
                    (if (chatCfg.apiKey.isBlank()) emptyMap() else mapOf("Authorization" to "Bearer ${chatCfg.apiKey.trim()}"))
            }
            if (url.isNotBlank()) {
                val root = httpGetJson(url, headers)
                val arr = root.optJSONArray("data") ?: root.optJSONArray("models")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val id = obj.optString("id").ifBlank { obj.optString("name") }.trim()
                        if (id.isNotEmpty()) {
                            results += AvailableModel(
                                id = id,
                                displayName = obj.optString("display_name").trim(),
                                source = config.provider.name,
                            )
                        }
                    }
                }
            }
        }
    }

    val tokens = query.trim().lowercase(Locale.ROOT).split(Regex("""\s+""")).filter { it.isNotEmpty() }
    val filtered = if (tokens.isEmpty()) results else results.filter { m ->
        val hay = "${m.id} ${m.displayName} ${m.source}".lowercase(Locale.ROOT)
        tokens.all { it in hay }
    }
    filtered.distinctBy { "${it.source}:${it.id}" }
}

private suspend fun httpGetJson(url: String, headers: Map<String, String>): JSONObject =
    suspendCancellableCoroutine { call ->
        val http = URL(url).openConnection() as HttpURLConnection
        call.invokeOnCancellation { thread { http.disconnect() } }
        try {
            http.requestMethod = "GET"
            http.instanceFollowRedirects = false
            http.connectTimeout = 5_000
            http.readTimeout = 10_000
            headers.forEach(http::setRequestProperty)
            val code = http.responseCode
            val text = (if (code in 200..299) http.inputStream else http.errorStream)
                ?.use { it.readBytes().decodeToString() }.orEmpty()
            if (code !in 200..299) {
                val msg = runCatching { JSONObject(text).getJSONObject("error").getString("message") }.getOrDefault(text.take(200))
                throw IllegalStateException("HTTP $code: $msg")
            }
            if (call.isActive) call.resume(JSONObject(text))
        } catch (error: Exception) {
            if (call.isActive) call.resumeWithException(error)
        } finally {
            http.disconnect()
        }
    }

// A tool takes the glasses' photo by a placeholder; McpHub puts the photo in its place.
private val PHOTO_PROMPT = " When a glasses photo is available, hand it to a tool by writing \"$PHOTO_BASE64\" as " +
    "that argument's value for the JPEG as base64, or \"$PHOTO_DATA_URL\" for it as a data URL; Visor puts the photo there."

private val CAMERA_WORD_SPACES = Regex("""[\s\p{Z}]+""")
private val CAMERA_WAKE_PREFIX = Regex("""^(?:hey meta|헤이\s*메타|하이\s*메타|에미터|메타야|메타|아니면\s*타)(?:[,\s]+)""")
private val KO_STOP_RECORD_RX = Regex(
    """^(?:지금\s*|바로\s*)?(?:(?:동영상|영상|비디오|하이퍼랩스|타임랩스)\s*)?(?:녹화|촬영)\s*(?:멈춰(?:\s*줘|\s*주세요)?|중지(?:해(?:\s*줘|\s*주세요)?)?|종료(?:해(?:\s*줘|\s*주세요)?)?|꺼(?:\s*줘|\s*주세요)?|끝(?:내(?:\s*줘|\s*주세요)?)?|그만(?:해)?|스톱|스탑)(?:\s*라)?$"""
)
private val KO_HYPERLAPSE_RX = Regex(
    """^(?:지금\s*|바로\s*)?(?:하이퍼랩스|타임랩스)(?:\s*(?:좀|녹화|촬영|찍어|시작))*(?:\s*(?:해(?:\s*줘|\s*주세요|라)?|줘|주세요|켜(?:\s*줘|\s*주세요)?|하기))?$"""
)
private val KO_RECORD_VIDEO_RX = Regex(
    """^(?:지금\s*|바로\s*)?(?:(?:동영상|영상|비디오)\s*(?:좀\s*)?(?:녹화|촬영|찍어)(?:\s*시작)?|녹화(?:\s*좀)?(?:\s*시작)?|촬영\s*시작)(?:\s*(?:해(?:\s*줘|\s*주세요|라)?|줘|주세요|켜(?:\s*줘|\s*주세요)?|하기))?$"""
)
private val KO_TAKE_PHOTO_RX = Regex(
    """^(?:지금\s*|바로\s*)?(?:(?:타|더)\s*)?(?:사진(?:\s*한\s*장)?(?:\s*좀)?\s*(?:찍어(?:\s*줘|\s*주세요|라)?|찍기|촬영(?:해(?:\s*줘|\s*주세요)?)?)|(?:사진\s*)?촬영(?:해(?:\s*줘|\s*주세요)?)|찍어(?:\s*줘|\s*주세요)|사진|찰칵)$"""
)

internal fun matchCameraKeyword(question: String, locale: Locale = Locale.getDefault()): CameraAction? {
    val raw = Normalizer.normalize(question, Normalizer.Form.NFC).trim()
    if (raw.isEmpty()) return null
    val baseWords = raw.lowercase(Locale.ROOT)
        .trimEnd('.', '!', '?', '~', '。', '！', '？')
        .trim()
        .replace(CAMERA_WORD_SPACES, " ")
        .replace(CAMERA_WAKE_PREFIX, "").replace(Regex("""^(?:\d+\s*m|헤이|하이|메타|에미터)(?:[,\s]+)"""), "")
        .trim()
    if (baseWords.isEmpty()) return null
    val words = if (
        (locale.language == "ko" || baseWords.any { it in '가'..'힣' }) &&
        !KO_STOP_RECORD_RX.matches(baseWords) &&
        !KO_HYPERLAPSE_RX.matches(baseWords) &&
        !KO_RECORD_VIDEO_RX.matches(baseWords) &&
        !KO_TAKE_PHOTO_RX.matches(baseWords)
    ) {
        val tokens = baseWords.split(" ")
        val maxDrop = minOf(3, tokens.size - 1)
        var found = baseWords
        for (drop in 1..maxDrop) {
            val dropped = tokens.take(drop).joinToString(" ")
            if (dropped.length > 14) break
            val tail = tokens.drop(drop).joinToString(" ")
            val isCmd = KO_STOP_RECORD_RX.matches(tail) ||
                KO_HYPERLAPSE_RX.matches(tail) ||
                KO_RECORD_VIDEO_RX.matches(tail) ||
                KO_TAKE_PHOTO_RX.matches(tail)
            val hasVerb = tail.contains("찍어") || tail.contains("찍기") || tail.contains("촬영") ||
                tail.contains("녹화") || tail.contains("찰칵") || tail.contains("멈춰") ||
                tail.contains("중지") || tail.contains("종료") || tail.contains("스톱") || tail.contains("스탑")
            if (isCmd && hasVerb) {
                found = tail
                break
            }
        }
        found
    } else baseWords
    when (words) {
        "chụp", "chụp ảnh", "chụp hình", "take photo", "take a photo", "take picture", "take a picture" -> return CameraAction.TAKE_PHOTO
        "quay video", "quay phim", "bắt đầu quay video", "bắt đầu quay phim", "record video", "record a video",
        "start recording", "start recording video" -> return CameraAction.RECORD_VIDEO
        "quay hyperlapse", "bắt đầu quay hyperlapse", "record hyperlapse", "start hyperlapse",
        "start recording hyperlapse" -> return CameraAction.RECORD_HYPERLAPSE
        "dừng quay", "dừng quay video", "dừng quay phim", "dừng quay hyperlapse", "stop recording",
        "stop recording video", "stop recording hyperlapse", "stop hyperlapse" -> return CameraAction.STOP_RECORDING
    }
    if (locale.language == "ko" || words.any { it in '가'..'힣' }) {
        val action = when {
            KO_STOP_RECORD_RX.matches(words) -> CameraAction.STOP_RECORDING
            KO_HYPERLAPSE_RX.matches(words) -> CameraAction.RECORD_HYPERLAPSE
            KO_RECORD_VIDEO_RX.matches(words) -> CameraAction.RECORD_VIDEO
            KO_TAKE_PHOTO_RX.matches(words) -> CameraAction.TAKE_PHOTO
            else -> null
        }
        if (action != null && (KoreanTurnPolicy.isKoreanVisualRequest(raw) || isVisualAnalysisRequest(raw))) {
            val hasExplicitCommandVerb = words.contains("찍어") || words.contains("촬영") || words.contains("녹화") || words.contains("멈춰") || words.contains("중지") || words.contains("종료")
            if (!hasExplicitCommandVerb) return null
        }
        return action
    }
    return null
}
