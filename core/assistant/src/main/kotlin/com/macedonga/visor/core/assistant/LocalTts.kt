package com.macedonga.visor.core.assistant

import android.content.Context
import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsSupertonicModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream

enum class LocalTtsArch { SUPERTONIC, VITS_MIMIC3 }

data class LocalTtsPack(
    val id: String,
    val name: String,
    val description: String,
    val url: String,
    val approxSizeLabel: String,
    val arch: LocalTtsArch,
    val licenseNote: String,
    val requiredFiles: List<String>,
    val defaultSpeakerCount: Int,
    val defaultLang: String = "ko",
    val defaultSpeed: Float = 1.0f,
    val defaultNumSteps: Int = 5,
)

sealed interface LocalTtsPackState {
    data object NotInstalled : LocalTtsPackState
    data class Downloading(
        val downloadedBytes: Long,
        val totalBytes: Long,
        val extracting: Boolean = false,
    ) : LocalTtsPackState
    data class Installed(val sizeBytes: Long) : LocalTtsPackState
    data class Failed(val message: String) : LocalTtsPackState
}

object LocalTtsCatalog {
    val packs: List<LocalTtsPack> = listOf(
        LocalTtsPack(
            id = "supertonic-3-int8",
            name = "Supertonic 3 (int8)",
            description = "한국어 포함 31개 언어 · 가장 자연스러운 다국어 오프라인 음성",
            url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/sherpa-onnx-supertonic-3-tts-int8-2026-05-11.tar.bz2",
            approxSizeLabel = "122.8 MB",
            arch = LocalTtsArch.SUPERTONIC,
            licenseNote = "OpenRAIL-M · 코드 MIT (아카이브됨)",
            requiredFiles = listOf(
                "duration_predictor.int8.onnx",
                "text_encoder.int8.onnx",
                "vector_estimator.int8.onnx",
                "vocoder.int8.onnx",
                "tts.json",
                "unicode_indexer.bin",
                "voice.bin",
            ),
            defaultSpeakerCount = 10,
            defaultLang = "ko",
            defaultSpeed = 1.05f,
            defaultNumSteps = 5,
        ),
        LocalTtsPack(
            id = "supertonic-2-int8",
            name = "Supertonic 2 (int8)",
            description = "한국어·영어 등 5개 언어 · 더 가볍고 빠른 추론",
            url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/sherpa-onnx-supertonic-tts-int8-2026-03-06.tar.bz2",
            approxSizeLabel = "80.8 MB",
            arch = LocalTtsArch.SUPERTONIC,
            licenseNote = "OpenRAIL-M · 코드 MIT",
            requiredFiles = listOf(
                "duration_predictor.int8.onnx",
                "text_encoder.int8.onnx",
                "vector_estimator.int8.onnx",
                "vocoder.int8.onnx",
                "tts.json",
                "unicode_indexer.bin",
                "voice.bin",
            ),
            defaultSpeakerCount = 10,
            defaultLang = "ko",
            defaultSpeed = 1.05f,
            defaultNumSteps = 5,
        ),
        LocalTtsPack(
            id = "vits-mimic3-ko-kss",
            name = "VITS Mimic3 한국어 (KSS)",
            description = "한국어 전용 단일 여성 화자 · 최소 용량",
            url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-mimic3-ko_KO-kss_low.tar.bz2",
            approxSizeLabel = "63.7 MB",
            arch = LocalTtsArch.VITS_MIMIC3,
            licenseNote = "Mimic3 / sherpa-onnx KSS 모델",
            requiredFiles = listOf(
                "ko_KO-kss_low.onnx",
                "tokens.txt",
                "espeak-ng-data",
            ),
            defaultSpeakerCount = 1,
            defaultLang = "ko",
            defaultSpeed = 1.0f,
            defaultNumSteps = 0,
        ),
    )

    fun find(id: String): LocalTtsPack? = packs.firstOrNull { it.id == id.trim() }

    fun voiceLabel(pack: LocalTtsPack, voiceId: String): String {
        val sid = parseLocalSpeakerId(voiceId, pack.defaultSpeakerCount)
        return when (pack.arch) {
            LocalTtsArch.VITS_MIMIC3 -> "KSS 한국어 여성 (SID 0)"
            LocalTtsArch.SUPERTONIC -> "화자 ${sid + 1} (SID $sid)"
        }
    }
}

internal fun parseLocalSpeakerId(voiceId: String, speakerCount: Int): Int {
    val maxSid = (speakerCount - 1).coerceAtLeast(0)
    return voiceId.trim().toIntOrNull()?.coerceIn(0, maxSid) ?: 0
}

internal fun sanitizeLocalTtsText(raw: String): String {
    var t = java.text.Normalizer.normalize(raw, java.text.Normalizer.Form.NFC)
    val sb = StringBuilder(t.length)
    var i = 0
    while (i < t.length) {
        val cp = t.codePointAt(i)
        i += Character.charCount(cp)
        val drop = cp == 0x200B || cp == 0x200C || cp == 0x200D || cp == 0xFEFF || cp == 0x00AD ||
            cp == 0xFE0E || cp == 0xFE0F ||
            (cp in 0x1F000..0x1FAFF) || (cp in 0x2600..0x27BF) ||
            (Character.isISOControl(cp) && cp != '\n'.code && cp != '\r'.code && cp != '\t'.code)
        if (!drop) sb.appendCodePoint(cp)
    }
    t = sb.toString()
    t = t.replace(Regex("[`*_~]+"), "")
    t = t.replace(Regex("(?m)^\\s*(?:#{1,6}|[-•>])\\s+"), "")
    t = t.replace(Regex("[“”„‟]"), "\"")
    t = t.replace(Regex("[‘’‚‛]"), "'")
    t = t.replace(Regex("[–—―]"), ", ")
    t = t.replace(Regex("[|<>→←↔]"), " ")
    t = t.replace(Regex("(?:\\.{2,}|…+|·+|•+)"), ", ")
    t = t.replace(Regex("(\\d)\\s*%"), "$1 퍼센트")
    t = t.replace(Regex("(\\d)\\s*℃"), "$1도")
    t = t.replace(Regex("\\s*[\\r\\n\\t]+\\s*"), " ")
    t = t.replace(Regex("\\s+"), " ").trim()
    t = t.replace(Regex("\\s+([,.?!])"), "$1")
    t = t.replace(Regex(",\\s*,+"), ",")
    t = t.replace(Regex("^[,;:…\\s\\-]+"), "").trim()
    t = t.replace(Regex("[,;:\\s]+$"), "").trim()
    if (t.isNotEmpty() && t.last() !in ".!?。？！") {
        t += "."
    }
    return t
}

internal fun toSupertonicInput(text: String): String =
    java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKD)

internal fun splitSupertonicSentences(text: String): List<String> {
    val out = ArrayList<String>()
    val sb = StringBuilder()
    var i = 0
    while (i < text.length) {
        val ch = text[i]
        sb.append(ch)
        val isTerm = ch == '!' || ch == '?' || ch == '。' || ch == '？' || ch == '！' ||
            (ch == '.' && !(i > 0 && text[i - 1].isDigit()))
        if (isTerm && i + 1 < text.length && text[i + 1].isWhitespace()) {
            val part = sb.toString().trim()
            if (part.length >= 2) {
                out += part
                sb.setLength(0)
                while (i + 1 < text.length && text[i + 1].isWhitespace()) i++
            }
        }
        i++
    }
    val tail = sb.toString().trim()
    if (tail.isNotEmpty()) out += tail
    return if (out.isEmpty() && text.isNotBlank()) listOf(text.trim()) else out
}

internal fun joinSentenceFloats(pieces: List<FloatArray>, rate: Int, gapMs: Int = 180): FloatArray {
    if (pieces.isEmpty()) return FloatArray(0)
    if (pieces.size == 1) return pieces[0]
    val gapSamples = (rate * gapMs / 1000).coerceAtLeast(0)
    val fadeSamples = (rate * 10 / 1000).coerceAtLeast(1)
    var total = 0
    for ((idx, p) in pieces.withIndex()) {
        total += p.size
        if (idx < pieces.lastIndex) total += gapSamples
    }
    val out = FloatArray(total)
    var pos = 0
    for ((idx, p) in pieces.withIndex()) {
        val n = p.size
        val f = minOf(fadeSamples, n / 4).coerceAtLeast(0)
        for (j in 0 until n) {
            val env = when {
                f > 0 && j < f -> j.toFloat() / f.toFloat()
                f > 0 && j >= n - f -> (n - 1 - j).toFloat() / f.toFloat()
                else -> 1f
            }
            out[pos + j] = p[j] * env
        }
        pos += n
        if (idx < pieces.lastIndex) pos += gapSamples
    }
    return out
}

internal fun applyPitchShift(samples: FloatArray, pitch: Float): FloatArray {
    if (samples.size < 4 || pitch in 0.99f..1.01f) return samples
    val p = pitch.coerceIn(0.88f, 1.12f).toDouble()
    val outLen = (samples.size / p).toInt().coerceAtLeast(1)
    val maxIdx = samples.size - 1
    return FloatArray(outLen) { i ->
        val pos = i * p
        val idx = pos.toInt().coerceIn(0, maxIdx)
        val t = (pos - idx).toFloat()
        val s0 = samples[(idx - 1).coerceAtLeast(0)]
        val s1 = samples[idx]
        val s2 = samples[(idx + 1).coerceAtMost(maxIdx)]
        val s3 = samples[(idx + 2).coerceAtMost(maxIdx)]
        val a0 = -0.5f * s0 + 1.5f * s1 - 1.5f * s2 + 0.5f * s3
        val a1 = s0 - 2.5f * s1 + 2.0f * s2 - 0.5f * s3
        val a2 = -0.5f * s0 + 0.5f * s2
        (((a0 * t + a1) * t + a2) * t + s1).coerceIn(-1f, 1f)
    }
}

internal fun removeBoomAndNormalize(samples: FloatArray, rate: Int): Pair<FloatArray, String> {
    if (samples.size < 4 || rate <= 0) return normalizeForGlasses(samples) to LocalTtsManager.lastGainStats
    var sum = 0.0
    for (s in samples) sum += s
    val mean = (sum / samples.size).toFloat()
    // Two cascaded 1st-order high-pass filters (~110 Hz) to cut DC offset and sub-bass boom.
    val rc = (1.0 / (2.0 * kotlin.math.PI * 110.0)).toFloat()
    val dt = 1f / rate.toFloat()
    val alpha = rc / (rc + dt)
    val filtered = FloatArray(samples.size)
    var x1 = samples[0] - mean
    var y1 = 0f
    var y2 = 0f
    var prevY1 = 0f
    for (i in samples.indices) {
        val x = samples[i] - mean
        y1 = alpha * (y1 + x - x1)
        y2 = alpha * (y2 + y1 - prevY1)
        x1 = x
        prevY1 = y1
        filtered[i] = y2
    }
    var peak = 0f
    var sq = 0.0
    for (s in filtered) {
        val a = kotlin.math.abs(s)
        if (a > peak) peak = a
        sq += s.toDouble() * s.toDouble()
    }
    val rms = kotlin.math.sqrt(sq / filtered.size).toFloat()
    if (peak < 0.01f || rms < 1e-4f) {
        val st = String.format(Locale.US, "rate=%d dc=%.3f pk=%.2f rms=%.3f g=1.00(quiet)", rate, mean, peak, rms)
        LocalTtsManager.lastGainStats = st
        return filtered to st
    }
    val rmsGain = 0.10f / rms
    val gain = rmsGain.coerceIn(0.55f, 1.40f)
    val st = String.format(Locale.US, "rate=%d dc=%.3f pk=%.2f rms=%.3f g=%.2f(hpf+soft)", rate, mean, peak, rms, gain)
    LocalTtsManager.lastGainStats = st
    val out = FloatArray(filtered.size) { i ->
        val scaled = filtered[i] * gain
        val absScaled = kotlin.math.abs(scaled)
        if (absScaled <= 0.70f) scaled
        else {
            val limited = 0.70f + 0.20f * kotlin.math.tanh(((absScaled - 0.70f) / 0.20f).toDouble()).toFloat()
            if (scaled < 0f) -limited else limited
        }
    }
    val fadeIn = (rate * 8 / 1000).coerceIn(1, out.size)
    for (i in 0 until fadeIn) {
        out[i] = out[i] * (i.toFloat() / fadeIn.toFloat())
    }
    return out to st
}

internal fun normalizeForGlasses(samples: FloatArray): FloatArray {
    if (samples.isEmpty()) return samples
    var peak = 0f
    for (s in samples) {
        val a = kotlin.math.abs(s)
        if (a > peak) peak = a
    }
    if (peak < 0.01f) {
        LocalTtsManager.lastGainStats = String.format(Locale.US, "pk=%.2f g=1.00(quiet)", peak)
        return samples
    }
    val gain = (0.88f / peak).coerceIn(0.5f, 2.5f)
    LocalTtsManager.lastGainStats = String.format(Locale.US, "pk=%.2f g=%.2f(peak)", peak, gain)
    if (gain in 0.98f..1.02f) return samples
    return FloatArray(samples.size) { i -> (samples[i] * gain).coerceIn(-0.95f, 0.95f) }
}

internal fun floatToPcm16(samples: FloatArray): ShortArray {
    val out = ShortArray(samples.size)
    for (i in samples.indices) {
        out[i] = (samples[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
    }
    return out
}

internal fun safeExtractRelativePath(entryName: String): String? {
    val normalized = entryName.replace('\\', '/').removePrefix("./").trimStart('/')
    if (normalized.isEmpty() || normalized == ".") return null
    if (normalized.split('/').any { it == ".." }) return null
    if (normalized.split('/').any { it == ".." }) return null
    val slash = normalized.indexOf('/')
    val rel = if (slash >= 0) normalized.substring(slash + 1) else normalized
    if (rel.isEmpty() || rel == ".") return null
    val parts = rel.split('/')
    if (parts.any { it.isEmpty() || it == "." || it == ".." }) return null
    return parts.joinToString("/")
}

fun formatLocalBytes(bytes: Long): String {
    if (bytes <= 0L) return "0.0 MB"
    val mb = bytes.toDouble() / (1024.0 * 1024.0)
    return String.format(Locale.US, "%.1f MB", mb)
}

typealias LocalTtsStateMap = Map<String, LocalTtsPackState>

object LocalTtsManager {
    @Volatile internal var lastGainStats: String = ""
    private const val DIR_NAME = "local_tts"
    private const val INSTALLED_MARKER = ".installed"
    private const val SPEAKERS_MARKER = ".speakers"

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val engineMutex = Mutex()
    private val downloadJobs = ConcurrentHashMap<String, Job>()

    private var loadedPackId: String? = null
    private var loadedEngine: OfflineTts? = null

    private val _states = MutableStateFlow<LocalTtsStateMap>(
        LocalTtsCatalog.packs.associate { it.id to LocalTtsPackState.NotInstalled }
    )
    val states: StateFlow<LocalTtsStateMap> = _states.asStateFlow()

    private fun rootDir(context: Context): File = File(context.applicationContext.filesDir, DIR_NAME)

    private fun packDir(context: Context, packId: String): File = File(rootDir(context), packId)

    fun isInstalled(context: Context, pack: LocalTtsPack): Boolean {
        val dir = packDir(context, pack.id)
        if (!File(dir, INSTALLED_MARKER).isFile) return false
        return pack.requiredFiles.all { File(dir, it).exists() }
    }

    fun firstInstalledPack(context: Context): LocalTtsPack? =
        LocalTtsCatalog.packs.firstOrNull { isInstalled(context, it) }

    fun speakerCount(context: Context, pack: LocalTtsPack): Int {
        val saved = runCatching { File(packDir(context, pack.id), SPEAKERS_MARKER).readText().trim().toIntOrNull() }
            .getOrNull()
        return saved?.takeIf { it > 0 } ?: pack.defaultSpeakerCount
    }

    fun refresh(context: Context) {
        val app = context.applicationContext
        _states.update { current ->
            val next = LinkedHashMap<String, LocalTtsPackState>(LocalTtsCatalog.packs.size)
            for (pack in LocalTtsCatalog.packs) {
                val existing = current[pack.id]
                next[pack.id] = when {
                    existing is LocalTtsPackState.Downloading -> existing
                    isInstalled(app, pack) -> LocalTtsPackState.Installed(directorySize(packDir(app, pack.id)))
                    existing is LocalTtsPackState.Failed -> existing
                    else -> LocalTtsPackState.NotInstalled
                }
            }
            next
        }
    }

    fun download(context: Context, pack: LocalTtsPack) {
        val app = context.applicationContext
        if (downloadJobs[pack.id]?.isActive == true) return
        setPackState(pack.id, LocalTtsPackState.Downloading(0L, 0L, extracting = false))
        val job = ioScope.launch {
            val base = rootDir(app).apply { mkdirs() }
            val archiveFile = File(base, "${pack.id}.tar.bz2.tmp")
            val extractDir = File(base, "${pack.id}.extract.tmp")
            val targetDir = File(base, pack.id)
            val backupDir = File(base, "${pack.id}.bak")
            try {
                downloadFileWithRedirects(pack.url, archiveFile) { downloaded, total ->
                    setPackState(pack.id, LocalTtsPackState.Downloading(downloaded, total, extracting = false))
                }
                coroutineContext.ensureActive()
                setPackState(pack.id, LocalTtsPackState.Downloading(archiveFile.length(), archiveFile.length(), extracting = true))
                extractDir.deleteRecursively()
                extractDir.mkdirs()
                extractTarBz2(archiveFile, extractDir)
                coroutineContext.ensureActive()
                val missing = pack.requiredFiles.filter { !File(extractDir, it).exists() }
                if (missing.isNotEmpty()) {
                    throw IOException("모델 압축 파일에 필수 항목이 없습니다: ${missing.joinToString()}")
                }
                engineMutex.withLock {
                    if (loadedPackId == pack.id) releaseLocked()
                }
                backupDir.deleteRecursively()
                val hadExisting = targetDir.exists()
                if (hadExisting && !targetDir.renameTo(backupDir)) {
                    throw IOException("기존 모델 디렉터리 교체 준비 실패")
                }
                if (!extractDir.renameTo(targetDir)) {
                    if (hadExisting) backupDir.renameTo(targetDir)
                    throw IOException("모델 설치 디렉터리 이동 실패")
                }
                File(targetDir, INSTALLED_MARKER).writeText("ok\n")
                backupDir.deleteRecursively()
                archiveFile.delete()
                setPackState(pack.id, LocalTtsPackState.Installed(directorySize(targetDir)))
            } catch (cancel: CancellationException) {
                archiveFile.delete()
                extractDir.deleteRecursively()
                setPackState(
                    pack.id,
                    if (isInstalled(app, pack)) LocalTtsPackState.Installed(directorySize(targetDir))
                    else LocalTtsPackState.NotInstalled,
                )
                throw cancel
            } catch (error: Exception) {
                archiveFile.delete()
                extractDir.deleteRecursively()
                setPackState(pack.id, LocalTtsPackState.Failed(error.message ?: error.javaClass.simpleName))
            } finally {
                if (downloadJobs[pack.id] === coroutineContext[Job]) {
                    downloadJobs.remove(pack.id)
                }
            }
        }
        downloadJobs[pack.id] = job
    }

    fun cancelDownload(packId: String) {
        downloadJobs[packId]?.cancel()
    }

    fun deletePack(context: Context, packId: String, onDone: (String) -> Unit = {}) {
        val app = context.applicationContext
        downloadJobs.remove(packId)?.cancel()
        ioScope.launch {
            engineMutex.withLock {
                if (loadedPackId == packId) releaseLocked()
            }
            val base = rootDir(app)
            File(base, packId).deleteRecursively()
            File(base, "$packId.tar.bz2.tmp").delete()
            File(base, "$packId.extract.tmp").deleteRecursively()
            File(base, "$packId.bak").deleteRecursively()
            setPackState(packId, LocalTtsPackState.NotInstalled)
            val fallback = firstInstalledPack(app)?.id.orEmpty()
            withContext(Dispatchers.Main) { onDone(fallback) }
        }
    }

    @Volatile var lastObservedRtf: Float = 0f
        internal set
    @Volatile var lastObservedRtfAtMs: Long = 0L
        internal set

    internal fun isCpuThrottled(nowMs: Long = System.currentTimeMillis()): Boolean =
        lastObservedRtf >= 1.15f && (nowMs - lastObservedRtfAtMs) in 0..120_000L

    private val pcmCache = object : java.util.LinkedHashMap<String, SpeechPcm>(48, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SpeechPcm>?): Boolean = size > 36
    }

    fun prewarmAsync(context: Context, modelId: String, voiceId: String, phrases: List<String>) {
        val app = context.applicationContext
        ioScope.launch {
            for (p in phrases) runCatching { synthesize(app, modelId, voiceId, p, allowFallback = true) }
        }
    }

    fun preloadAsync(context: Context, modelId: String) {
        val app = context.applicationContext
        ioScope.launch {
            val requested = LocalTtsCatalog.find(modelId)
            val pack = when {
                requested != null && isInstalled(app, requested) -> requested
                else -> firstInstalledPack(app)
            } ?: return@launch
            runCatching {
                engineMutex.withLock {
                    ensureLoadedLocked(app, pack)
                }
            }
        }
    }

    @Volatile var lastSynthStats: String = ""

    suspend fun synthesize(
        context: Context,
        modelId: String,
        voiceId: String,
        text: String,
        allowFallback: Boolean = true,
        speedMultiplier: Float = 1.0f,
        numStepsOverride: Int = 0,
        pitchMultiplier: Float = 1.0f, isContinuation: Boolean = false,
    ): SpeechPcm {
        val cleanText = sanitizeLocalTtsText(text)
        if (cleanText.isEmpty()) throw SpeechError("읽을 텍스트가 비어 있습니다")
        val app = context.applicationContext
        val requested = LocalTtsCatalog.find(modelId)
        val pack = when {
            requested != null && isInstalled(app, requested) -> requested
            allowFallback -> firstInstalledPack(app)
                ?: throw SpeechError("설치된 오프라인 TTS 모델이 없습니다. 설정에서 먼저 다운로드하세요.")
            else -> throw SpeechError("선택한 오프라인 TTS 모델이 설치되어 있지 않습니다.")
        }
        val safePitch = pitchMultiplier.coerceIn(0.88f, 1.12f)
        val baseSpeed = (pack.defaultSpeed * speedMultiplier).coerceIn(0.75f, 1.65f)
        val effectiveSpeed = (baseSpeed / safePitch).coerceIn(0.68f, 1.75f)
        val requestedSteps = if (numStepsOverride in 3..12) numStepsOverride else pack.defaultNumSteps
        val pm = runCatching { context.applicationContext.getSystemService(android.os.PowerManager::class.java) }.getOrNull()
        val screenOff = pm != null && !pm.isInteractive
        val minSteps = if (pack.arch == LocalTtsArch.SUPERTONIC) 5 else 3
        val effectiveSteps = requestedSteps.coerceAtLeast(minSteps)
        val cacheKey = "${pack.id}:${pack.defaultLang}:$baseSpeed:$safePitch:$effectiveSteps:${voiceId.trim().ifEmpty { "0" }}:$cleanText"
        if (cleanText.length <= 96) synchronized(pcmCache) { pcmCache[cacheKey] }?.let {
            val hitStats = "cache=hit pack=${pack.id} steps=$effectiveSteps len=${cleanText.length}"
            lastSynthStats = hitStats
            return SpeechPcm(it.samples, it.rate, gainStats = it.gainStats, synthStats = hitStats)
        }
        val synthEnterMs = System.currentTimeMillis()
        return withContext(Dispatchers.Default) {
            engineMutex.withLock {
                coroutineContext.ensureActive()
                val wakeLock = runCatching {
                    pm?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "visor:localtts")?.apply {
                        setReferenceCounted(false)
                        acquire(25_000L)
                    }
                }.getOrNull()
                val synthTid = android.os.Process.myTid()
                val prevPrio = runCatching { android.os.Process.getThreadPriority(synthTid) }.getOrNull()
                val boostedPrio = prevPrio != null && prevPrio > android.os.Process.THREAD_PRIORITY_FOREGROUND &&
                    runCatching {
                        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_FOREGROUND)
                        true
                    }.getOrDefault(false)
                try {
                val waitDoneMs = System.currentTimeMillis()
                val wasLoadedId = loadedPackId
                val loadStartMs = System.currentTimeMillis()
                val engine = ensureLoadedLocked(app, pack)
                val loadMs = System.currentTimeMillis() - loadStartMs
                val reloaded = wasLoadedId != pack.id
                val count = engine.numSpeakers().coerceAtLeast(1)
                if (reloaded) {
                    runCatching {
                        val marker = File(packDir(app, pack.id), SPEAKERS_MARKER)
                        val countText = count.toString()
                        if (!marker.exists() || marker.readText().trim() != countText) marker.writeText(countText)
                    }
                }
                val sid = parseLocalSpeakerId(voiceId, count)
                val genStartMs = System.currentTimeMillis()
                val synthResult: Pair<FloatArray, Int> = try {
                    when (pack.arch) {
                        LocalTtsArch.SUPERTONIC -> {
                            val genConfig = GenerationConfig().apply {
                                this.sid = sid
                                this.speed = effectiveSpeed
                                this.numSteps = effectiveSteps
                                this.extra = mapOf(
                                    "lang" to pack.defaultLang,
                                    "num_steps" to effectiveSteps.toString(),
                                    "silence_duration" to "0.20",
                                )
                            }
                            val parts = splitSupertonicSentences(cleanText)
                            if (parts.size <= 1) {
                                val a = engine.generateWithConfig(toSupertonicInput(cleanText), genConfig)
                                a.samples to a.sampleRate
                            } else {
                                val pieces = ArrayList<FloatArray>(parts.size)
                                var outRate = 0
                                for (part in parts) {
                                    coroutineContext.ensureActive()
                                    val a = engine.generateWithConfig(toSupertonicInput(part), genConfig)
                                    if (a.samples.isNotEmpty()) {
                                        if (outRate <= 0 && a.sampleRate > 0) outRate = a.sampleRate
                                        pieces += a.samples
                                    }
                                }
                                val rateFinal = outRate.takeIf { it > 0 } ?: 44_100
                                joinSentenceFloats(pieces, rateFinal) to rateFinal
                            }
                        }
                        LocalTtsArch.VITS_MIMIC3 -> {
                            val a = engine.generate(cleanText, sid, effectiveSpeed)
                            a.samples to a.sampleRate
                        }
                    }
                } catch (c: kotlinx.coroutines.CancellationException) {
                    throw c
                } catch (e: UnsatisfiedLinkError) {
                    releaseLocked()
                    throw SpeechError("오프라인 TTS 네이티브 오류: ${e.message}")
                } catch (e: Exception) {
                    throw SpeechError("오프라인 TTS 합성 실패: ${e.message ?: e.javaClass.simpleName}")
                }
                coroutineContext.ensureActive()
                val genMs = System.currentTimeMillis() - genStartMs
                lastSynthStats = "cache=miss pack=${pack.id} sid=$sid norm=NFKD spd=${String.format(Locale.US, "%.2f", effectiveSpeed)} pitch=${String.format(Locale.US, "%.2f", safePitch)} reloaded=$reloaded lockMs=${waitDoneMs - synthEnterMs} loadMs=$loadMs genMs=$genMs steps=$effectiveSteps len=${cleanText.length}"
                val samples = synthResult.first
                if (samples.isEmpty()) {
                    val dir = packDir(app, pack.id)
                    val mFile = File(dir, "ko_KO-kss_low.onnx")
                    val tFile = File(dir, "tokens.txt")
                    val dDir = File(dir, "espeak-ng-data")
                    val koLang = File(dDir, "lang/ko").exists()
                    val koDict = File(dDir, "ko_dict").exists()
                    val pData = File(dDir, "phondata").exists()
                    val dCount = dDir.list()?.size ?: -1
                    throw SpeechError(
                        "오프라인 TTS가 빈 오디오를 반환했습니다 " +
                            "(pack=${pack.id}, sid=$sid, nSpk=$count, " +
                            "m=${mFile.length()}, t=${tFile.length()}, " +
                            "d=$dCount, koLang=$koLang, koDict=$koDict, phondata=$pData)"
                    )
                }
                val rate = synthResult.second.takeIf { it > 0 } ?: 44_100
                val durMs = (samples.size * 1000L) / rate
                val rtf = if (durMs > 0L) genMs.toFloat() / durMs.toFloat() else 0f
                if (durMs >= 700L) {
                    lastObservedRtf = rtf
                    lastObservedRtfAtMs = System.currentTimeMillis()
                }
                val statsWithRtf = "$lastSynthStats cont=$isContinuation prio=$boostedPrio scrOff=$screenOff durMs=$durMs rtf=${String.format(Locale.US, "%.2f", rtf)}"
                lastSynthStats = statsWithRtf
                val (cleaned, gainStats) = removeBoomAndNormalize(applyPitchShift(samples, safePitch), rate)
                SpeechPcm(applySoftTail(floatToPcm16(cleaned), rate), rate, gainStats = gainStats, synthStats = statsWithRtf).also { pcm ->
                    if (cleanText.length <= 96) synchronized(pcmCache) { pcmCache[cacheKey] = pcm }
                }
                } finally {
                    if (boostedPrio && prevPrio != null && android.os.Process.myTid() == synthTid) {
                        runCatching { android.os.Process.setThreadPriority(prevPrio) }
                    }
                    runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
                }
            }
        }
    }

    suspend fun preview(
        context: Context,
        modelId: String,
        voiceId: String,
        sample: String = KOREAN_PREVIEW_SAMPLE,speedMultiplier: Float = 1.0f, numStepsOverride: Int = 0, pitchMultiplier: Float = 1.0f) {
        val pcm = synthesize(context, modelId, voiceId, sample, allowFallback = false, speedMultiplier = speedMultiplier, numStepsOverride = numStepsOverride, pitchMultiplier = pitchMultiplier)
        playAloud(pcm)
    }

    private fun applySoftTail(pcm: ShortArray, rate: Int): ShortArray {
        if (pcm.isEmpty()) return pcm
        val fadeSamples = (rate * 25 / 1000).coerceIn(1, pcm.size)
        val start = pcm.size - fadeSamples
        for (i in 0 until fadeSamples) {
            val phase = i.toDouble() / fadeSamples.toDouble()
            val gain = (0.5 * (1.0 + kotlin.math.cos(kotlin.math.PI * phase))).toFloat()
            pcm[start + i] = (pcm[start + i] * gain).toInt().toShort()
        }
        val padSamples = (rate * 80 / 1000).coerceAtLeast(0)
        return pcm.copyOf(pcm.size + padSamples)
    }

    private fun ensureLoadedLocked(context: Context, pack: LocalTtsPack): OfflineTts {
        if (loadedPackId == pack.id && loadedEngine != null) return checkNotNull(loadedEngine)
        releaseLocked()
        val dir = packDir(context, pack.id)
        val modelCfg = OfflineTtsModelConfig().apply {
            when (pack.arch) {
                LocalTtsArch.SUPERTONIC -> {
                    supertonic = OfflineTtsSupertonicModelConfig().apply {
                        durationPredictor = File(dir, "duration_predictor.int8.onnx").absolutePath
                        textEncoder = File(dir, "text_encoder.int8.onnx").absolutePath
                        vectorEstimator = File(dir, "vector_estimator.int8.onnx").absolutePath
                        vocoder = File(dir, "vocoder.int8.onnx").absolutePath
                        ttsJson = File(dir, "tts.json").absolutePath
                        unicodeIndexer = File(dir, "unicode_indexer.bin").absolutePath
                        voiceStyle = File(dir, "voice.bin").absolutePath
                    }
                }
                LocalTtsArch.VITS_MIMIC3 -> {
                    vits = OfflineTtsVitsModelConfig().apply {
                        model = File(dir, "ko_KO-kss_low.onnx").absolutePath
                        tokens = File(dir, "tokens.txt").absolutePath
                        dataDir = File(dir, "espeak-ng-data").absolutePath
                        noiseScale = 0.667f
                        noiseScaleW = 0.8f
                        lengthScale = 1.0f
                    }
                }
            }
            numThreads = 4
            debug = false
            provider = "cpu"
        }
        val ttsConfig = OfflineTtsConfig().apply {
            model = modelCfg
            maxNumSentences = 1
        }
        val created = try {
            OfflineTts(null, ttsConfig)
        } catch (e: UnsatisfiedLinkError) {
            throw SpeechError("오프라인 TTS 네이티브 라이브러리 로드 실패: ${e.message}")
        } catch (e: Exception) {
            throw SpeechError("오프라인 TTS 모델 로드 실패: ${e.message ?: e.javaClass.simpleName}")
        }
        loadedPackId = pack.id
        loadedEngine = created
        return created
    }

    private fun releaseLocked() {
        runCatching { loadedEngine?.release() }
        loadedEngine = null
        loadedPackId = null
    }

    private fun setPackState(packId: String, state: LocalTtsPackState) {
        _states.update { cur -> cur + (packId to state) }
    }

    private suspend fun downloadFileWithRedirects(
        startUrl: String,
        target: File,
        onProgress: (Long, Long) -> Unit,
    ) {
        var currentUrl = startUrl
        repeat(6) {
            val http = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 30_000
                setRequestProperty("User-Agent", "visor-android")
            }
            try {
                val code = http.responseCode
                if (code in 300..399) {
                    val location = http.getHeaderField("Location")?.trim()
                        ?: throw IOException("다운로드 리다이렉트 주소가 비어 있습니다 (HTTP $code)")
                    currentUrl = URL(URL(currentUrl), location).toString()
                } else if (code in 200..299) {
                    val total = http.contentLengthLong.coerceAtLeast(0L)
                    var downloaded = 0L
                    var lastReportMs = 0L
                    http.inputStream.use { input ->
                        FileOutputStream(target).use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                coroutineContext.ensureActive()
                                val read = input.read(buffer)
                                if (read < 0) break
                                output.write(buffer, 0, read)
                                downloaded += read
                                val now = System.currentTimeMillis()
                                if (now - lastReportMs >= 150L || (total > 0L && downloaded >= total)) {
                                    lastReportMs = now
                                    onProgress(downloaded, total)
                                }
                            }
                        }
                    }
                    return
                } else {
                    throw IOException("다운로드 실패 (HTTP $code)")
                }
            } finally {
                http.disconnect()
            }
        }
        throw IOException("리다이렉트 횟수 초과")
    }

    private suspend fun extractTarBz2(archiveFile: File, extractDir: File) {
        val rootCanon = extractDir.canonicalFile
        BufferedInputStream(FileInputStream(archiveFile), 64 * 1024).use { bis ->
            BZip2CompressorInputStream(bis, true).use { bzis ->
                TarArchiveInputStream(bzis).use { tis ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val entry = tis.nextEntry ?: break
                        val rel = safeExtractRelativePath(entry.name) ?: continue
                        val outFile = File(extractDir, rel).canonicalFile
                        if (!outFile.path.startsWith(rootCanon.path + File.separator)) {
                            throw IOException("허용되지 않은 압축 경로: ${entry.name}")
                        }
                        if (entry.isDirectory) {
                            outFile.mkdirs()
                        } else if (entry.isFile) {
                            outFile.parentFile?.mkdirs()
                            FileOutputStream(outFile).use { fos ->
                                while (true) {
                                    coroutineContext.ensureActive()
                                    val read = tis.read(buffer)
                                    if (read < 0) break
                                    fos.write(buffer, 0, read)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun directorySize(file: File): Long {
        if (!file.exists()) return 0L
        if (file.isFile) return file.length()
        return file.listFiles()?.sumOf(::directorySize) ?: 0L
    }
}
