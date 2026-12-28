package com.macedonga.visor.core.assistant

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice as AndroidTtsVoice
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** One Opus packet and how long it plays. */
class OpusPacket(val data: ByteArray, val durationUs: Long)

/**
 * Text to what the glasses play: the phone's own TextToSpeech, resampled to 48 kHz mono, encoded
 * to raw Opus packets by the platform encoder.
 */
class Voice @JvmOverloads constructor(
    private val context: Context,
    private val preferredEngine: String? = null,
) {

    private val lock = Mutex()
    private var tts: TextToSpeech? = null
    private var activeEngineName: String? = null
    private var activeEngineTarget: String? = null
    private val pending = ConcurrentHashMap<String, CompletableDeferred<Int>>()

    suspend fun checkLanguage(locale: Locale) = lock.withLock {
        selectLanguage(ready(), locale)
    }

    suspend fun speak(
        text: String,
        locale: Locale,
        enginePackage: String? = null,
        voiceName: String? = null,
        speed: Float = 1.0f,
        pitch: Float = 1.0f,
    ): List<OpusPacket> = lock.withLock {
        val wav = File(context.cacheDir, "assistant-tts.wav")
        synthesize(text, locale, wav, enginePackage, voiceName, speed, pitch)
        withContext(Dispatchers.Default) {
            val pcm = parseWav(wav.readBytes())
            encodeOpus(resample(pcm.samples, pcm.rate, 48_000))
        }
    }

    suspend fun speakPcm(
        text: String,
        locale: Locale,
        enginePackage: String? = null,
        voiceName: String? = null,
        speed: Float = 1.0f,
        pitch: Float = 1.0f,
    ): SpeechPcm = lock.withLock {
        val wav = File(context.cacheDir, "assistant-tts-preview-${UUID.randomUUID()}.wav")
        try {
            synthesize(text, locale, wav, enginePackage, voiceName, speed, pitch)
            withContext(Dispatchers.Default) { parseWav(wav.readBytes()) }
        } finally {
            runCatching { wav.delete() }
        }
    }

    /** Audio synthesised elsewhere, such as by a cloud voice, as the same packets. */
    suspend fun encode(pcm: SpeechPcm): List<OpusPacket> =
        withContext(Dispatchers.Default) { encodeOpus(resample(pcm.samples, pcm.rate, 48_000)) }

    private fun resolveLocale(engine: TextToSpeech, locale: Locale, required: Int): Locale? {
        if (engine.isLanguageAvailable(locale) >= required) return locale
        if (locale.language == "ko" && locale.country.isEmpty()) {
            val korea = Locale.KOREA
            if (engine.isLanguageAvailable(korea) >= required) return korea
        }
        return null
    }

    private suspend fun synthesize(
        text: String,
        locale: Locale,
        out: File,
        enginePackage: String? = null,
        voiceName: String? = null,
        speed: Float = 1.0f,
        pitch: Float = 1.0f,
    ) {
        val engine = ready(enginePackage)
        engine.setSpeechRate(speed.coerceIn(0.75f, 1.35f))
        engine.setPitch(pitch.coerceIn(0.85f, 1.15f))
        val targetVoice = voiceName?.trim()?.takeIf { it.isNotEmpty() }
        var appliedCustom = false
        if (targetVoice != null) {
            val matched = runCatching {
                engine.voices.orEmpty().firstOrNull { it.name == targetVoice }
            }.getOrNull()
            if (matched != null && (matched.locale?.language.equals(locale.language, ignoreCase = true) || locale.language.isBlank())) {
                appliedCustom = runCatching { engine.voice = matched; true }.getOrDefault(false)
            }
        }
        if (!appliedCustom) {
            runCatching {
                engine.defaultVoice?.let { def ->
                    if (def.locale?.language.equals(locale.language, ignoreCase = true)) {
                        engine.voice = def
                    }
                }
            }
            resolveLocale(engine, locale, TextToSpeech.LANG_AVAILABLE)?.let { engine.language = it }
        }
        val id = UUID.randomUUID().toString()
        val done = CompletableDeferred<Int>().also { pending[id] = it }
        out.parentFile?.mkdirs()
        out.delete()
        val params = Bundle().apply {
            putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, id)
        }
        val result = try {
            val queued = engine.synthesizeToFile(text, params, out, id)
            check(queued == TextToSpeech.SUCCESS) {
                "the phone's text to speech refused the sentence (engine=${activeEngineName ?: engine.defaultEngine}, code=$queued)"
            }
            withTimeout(15_000) { done.await() }
        } catch (cancelled: CancellationException) {
            runCatching { engine.stop() }
            throw cancelled
        } finally {
            pending.remove(id)
        }
        check(result == TextToSpeech.SUCCESS && out.length() > 44) {
            "the phone's text to speech failed (engine=${activeEngineName ?: engine.defaultEngine}, code=$result, bytes=${out.length()})"
        }
    }

    private fun selectLanguage(engine: TextToSpeech, locale: Locale) {
        val required = if (locale.language == "zh") TextToSpeech.LANG_COUNTRY_AVAILABLE else TextToSpeech.LANG_AVAILABLE
        val chosen = resolveLocale(engine, locale, required)
        if (chosen == null || engine.setLanguage(chosen) < required) {
            throw PhoneSpeechException(PhoneSpeech.NO_VOICE, "the phone has no text-to-speech voice for ${locale.toLanguageTag()}")
        }
    }

    private suspend fun startEngine(enginePackage: String?): TextToSpeech {
        val initialized = CompletableDeferred<Int>()
        val engine = if (enginePackage.isNullOrBlank()) {
            TextToSpeech(context) { initialized.complete(it) }
        } else {
            TextToSpeech(context, { initialized.complete(it) }, enginePackage)
        }
        try {
            val status = withTimeoutOrNull(10_000) { initialized.await() }
                ?: error("the phone's text to speech did not start (${enginePackage ?: "default"})")
            check(status == TextToSpeech.SUCCESS) {
                "the phone has no working text to speech (${enginePackage ?: "default"})"
            }
        } catch (error: Exception) {
            engine.shutdown()
            throw error
        }
        return engine
    }

    private suspend fun ready(targetEngine: String? = null): TextToSpeech {
        val desired = targetEngine?.trim()?.takeIf { it.isNotEmpty() }
            ?: preferredEngine?.trim()?.takeIf { it.isNotEmpty() }
        tts?.let { existing ->
            if (activeEngineTarget == desired) return existing
            runCatching { existing.shutdown() }
            tts = null
            activeEngineName = null
            activeEngineTarget = null
        }
        val engine = if (desired != null) {
            try {
                startEngine(desired).also { activeEngineName = desired }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                startEngine(null).also { activeEngineName = it.defaultEngine }
            }
        } else {
            startEngine(null).also { activeEngineName = it.defaultEngine }
        }
        activeEngineTarget = desired
        engine.setOnUtteranceProgressListener(
            object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String) = Unit
                override fun onDone(utteranceId: String) {
                    pending[utteranceId]?.complete(TextToSpeech.SUCCESS)
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String) {
                    pending[utteranceId]?.complete(TextToSpeech.ERROR)
                }

                override fun onError(utteranceId: String, errorCode: Int) {
                    pending[utteranceId]?.complete(errorCode)
                }
            },
        )
        tts = engine
        return engine
    }

    fun close() {
        tts?.shutdown()
        tts = null
        activeEngineName = null
        activeEngineTarget = null
    }

    private fun resample(input: ShortArray, from: Int, to: Int): ShortArray {
        if (from == to) return input
        val n = (input.size.toLong() * to / from).toInt()
        val out = ShortArray(n)
        for (i in 0 until n) {
            val pos = i.toDouble() * from / to
            val j = pos.toInt()
            val frac = pos - j
            val a = input[minOf(j, input.size - 1)]
            val c = input[minOf(j + 1, input.size - 1)]
            out[i] = (a + (c - a) * frac).toInt().toShort()
        }
        return out
    }

    /** The platform Opus encoder, codec config left out. It drains every ready packet each pass and waits only once all input is in. */
    private fun encodeOpus(pcm: ShortArray): List<OpusPacket> {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 48_000, 1).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, 32_000)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
        val packets = ArrayList<OpusPacket>()
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val bytes = ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            pcm.forEach { bytes.putShort(it) }
            val raw = bytes.array()
            var fed = 0
            var inputDone = false
            val info = MediaCodec.BufferInfo()
            var finished = false
            while (!finished) {
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(1_000)
                    if (index >= 0) {
                        val buffer = checkNotNull(codec.getInputBuffer(index))
                        val take = minOf(buffer.capacity(), raw.size - fed) and 1.inv()
                        val pts = fed / 2 * 1_000_000L / 48_000
                        if (take <= 0) {
                            codec.queueInputBuffer(index, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            buffer.clear()
                            buffer.put(raw, fed, take)
                            codec.queueInputBuffer(index, 0, take, pts, 0)
                            fed += take
                        }
                    }
                }
                // Waiting up to 10 ms for each 20 ms packet made encoding run at about real time.
                while (true) {
                    val out = codec.dequeueOutputBuffer(info, if (inputDone) 10_000 else 0)
                    if (out < 0) break
                    val buffer = checkNotNull(codec.getOutputBuffer(out))
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                        val data = ByteArray(info.size)
                        buffer.position(info.offset)
                        buffer.get(data)
                        packets += OpusPacket(data, opusDurationUs(data))
                    }
                    codec.releaseOutputBuffer(out, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        finished = true
                        break
                    }
                }
            }
        } finally {
            runCatching { codec.stop() }
            codec.release()
        }
        return packets
    }
}

/** How long an Opus packet plays, from its TOC byte (RFC 6716, 3.1). */
internal fun opusDurationUs(packet: ByteArray): Long {
    if (packet.isEmpty()) return 0
    val toc = packet[0].toInt() and 0xFF
    val config = toc shr 3
    val frameUs = when {
        config < 12 -> longArrayOf(10_000, 20_000, 40_000, 60_000)[config and 3]
        config < 16 -> longArrayOf(10_000, 20_000)[config and 1]
        else -> longArrayOf(2_500, 5_000, 10_000, 20_000)[config and 3]
    }
    val frames = when (toc and 3) {
        0 -> 1
        1, 2 -> 2
        else -> if (packet.size > 1) packet[1].toInt() and 0x3F else 1
    }
    return frameUs * frames
}

/** 16-bit mono PCM and its sample rate. */
class SpeechPcm(val samples: ShortArray, val rate: Int, val gainStats: String = "", val synthStats: String = "")

/** 16-bit PCM or 32-bit float WAV, mixed down to mono. Some engines and services leave the data size unset, so it runs to the end. */
internal fun parseWav(bytes: ByteArray): SpeechPcm {
    val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    check(bytes.size > 12 && String(bytes, 0, 4) == "RIFF" && String(bytes, 8, 4) == "WAVE") { "not a WAV file" }
    var at = 12
    var rate = 0
    var channels = 1
    var bits = 16
    var audioFormat = 1
    while (at + 8 <= bytes.size) {
        val id = String(bytes, at, 4)
        val size = b.getInt(at + 4)
        val body = at + 8
        if (id == "fmt " && body + 16 <= bytes.size) {
            audioFormat = b.getShort(body).toInt() and 0xFFFF
            channels = (b.getShort(body + 2).toInt() and 0xFFFF).coerceAtLeast(1)
            rate = b.getInt(body + 4)
            bits = b.getShort(body + 14).toInt() and 0xFFFF
        } else if (id == "data") {
            val end = if (size <= 0 || size.toLong() + body > bytes.size) bytes.size else body + size
            check(rate > 0) { "the speech has invalid sample rate $rate Hz" }
            return when {
                bits == 16 && (audioFormat == 1 || audioFormat == 0xFFFE) -> {
                    val frames = (end - body) / (2 * channels)
                    val out = ShortArray(frames)
                    for (i in 0 until frames) {
                        var sum = 0
                        for (c in 0 until channels) sum += b.getShort(body + (i * channels + c) * 2)
                        out[i] = (sum / channels).toShort()
                    }
                    SpeechPcm(out, rate)
                }
                bits == 32 && audioFormat == 3 -> {
                    val frames = (end - body) / (4 * channels)
                    val out = ShortArray(frames)
                    for (i in 0 until frames) {
                        var sum = 0f
                        for (c in 0 until channels) sum += b.getFloat(body + (i * channels + c) * 4)
                        out[i] = ((sum / channels).coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                    }
                    SpeechPcm(out, rate)
                }
                else -> error("the speech is $bits-bit format=$audioFormat at $rate Hz")
            }
        }
        if (size < 0 || size.toLong() + body > bytes.size) break
        val next = body.toLong() + size.toLong() + (size and 1).toLong()
        if (next > bytes.size || next <= at) break
        at = next.toInt()
    }
    error("the WAV has no data")
}

/** [pcm] on this phone's own speaker, until it has played. */
suspend fun playAloud(pcm: SpeechPcm) {
    check(pcm.samples.isNotEmpty()) { "the speech is empty" }
    val rate = pcm.rate.takeIf { it > 0 } ?: 44_100
    val tailFrames = rate * 600 / 1000
    val padded = pcm.samples.copyOf(pcm.samples.size + tailFrames)
    val track = AudioTrack.Builder()
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setAudioFormat(
            AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
        )
        .setTransferMode(AudioTrack.MODE_STATIC)
        .setBufferSizeInBytes(padded.size * 2)
        .build()
    try {
        val written = track.write(padded, 0, padded.size)
        val totalFrames = if (written > 0) written else padded.size
        track.play()
        val deadlineMs = System.currentTimeMillis() + (totalFrames * 1000L / rate) + 1_200L
        while (System.currentTimeMillis() < deadlineMs) {
            val played = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            if (played >= totalFrames.toLong()) break
            delay(40L)
        }
        delay(250L)
    } finally {
        runCatching { track.stop() }
        track.release()
    }
}

internal fun pcmToBytes(samples: ShortArray): ByteArray {
    val out = ByteArray(samples.size * 2)
    ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(samples)
    return out
}

internal fun bytesToPcm(bytes: ByteArray, length: Int = bytes.size): ShortArray {
    val out = ShortArray(length / 2)
    ByteBuffer.wrap(bytes, 0, out.size * 2).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(out)
    return out
}

/**
 * Stateful linear resampler for streaming 16-bit mono PCM across chunk boundaries without clicks or drift.
 */
internal class PcmResampler(private val from: Int, private val to: Int) {
    private val fromL = from.toLong()
    private val toL = to.toLong()
    private var hasPrev = false
    private var prev: Short = 0
    // Phase in 1/to units of an input sample; always >= -toL after a non-empty chunk.
    private var num = 0L

    fun push(input: ShortArray): ShortArray {
        if (input.isEmpty() || from == to) return input
        if (!hasPrev) {
            prev = input[0]
            hasPrev = true
            num = 0L
        }
        val limit = (input.size - 1).toLong() * toL
        val count = if (num < limit) ((limit - num + fromL - 1) / fromL).toInt() else 0
        val out = ShortArray(count)
        var n = 0
        while (num < limit) {
            val j = Math.floorDiv(num, toL).toInt()
            val rem = Math.floorMod(num, toL)
            val a = if (j < 0) prev.toLong() else input[j].toLong()
            val b = input[j + 1].toLong()
            out[n++] = (a + (b - a) * rem / toL).toInt().toShort()
            num += fromL
        }
        prev = input[input.size - 1]
        num -= input.size.toLong() * toL
        return out
    }

    fun flush(): ShortArray {
        if (!hasPrev || from == to) return ShortArray(0)
        val out = if (num <= 0L) shortArrayOf(prev) else ShortArray(0)
        hasPrev = false
        num = 0L
        return out
    }
}

/**
 * Incremental Opus encoder for streaming model audio onto s0 as 20 ms 48 kHz mono packets while chunks still arrive.
 */
internal class StreamingOpusEncoder(fromRate: Int) {
    private val resampler = PcmResampler(fromRate, RATE)
    private val info = MediaCodec.BufferInfo()
    private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS).apply {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, RATE, 1).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, 32_000)
        }
        configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        start()
    }
    private var pending = ByteArray(0)
    private var fedBytes = 0L
    private var closed = false

    @Synchronized
    fun encode(samples: ShortArray): List<OpusPacket> {
        if (closed || samples.isEmpty()) return emptyList()
        val resampled = resampler.push(samples)
        if (resampled.isEmpty()) return emptyList()
        pending += pcmToBytes(resampled)
        val packets = ArrayList<OpusPacket>()
        var offset = 0
        while (pending.size - offset >= FRAME_BYTES) {
            feed(pending, offset, FRAME_BYTES, eos = false, packets)
            offset += FRAME_BYTES
        }
        if (offset > 0) pending = pending.copyOfRange(offset, pending.size)
        drain(packets, 0)
        return packets
    }

    @Synchronized
    fun finish(): List<OpusPacket> {
        if (closed) return emptyList()
        val tail = resampler.flush()
        if (tail.isNotEmpty()) pending += pcmToBytes(tail)
        val packets = ArrayList<OpusPacket>()
        var offset = 0
        while (offset < pending.size) {
            val rem = pending.size - offset
            if (rem >= FRAME_BYTES) {
                feed(pending, offset, FRAME_BYTES, eos = false, packets)
                offset += FRAME_BYTES
            } else {
                val padded = ByteArray(FRAME_BYTES)
                System.arraycopy(pending, offset, padded, 0, rem and 1.inv())
                feed(padded, 0, FRAME_BYTES, eos = false, packets)
                offset = pending.size
            }
        }
        pending = ByteArray(0)
        feed(ByteArray(0), 0, 0, eos = true, packets)
        var spins = 0
        while (spins++ < 40) {
            if (drain(packets, 5_000)) break
        }
        return packets
    }

    private fun feed(bytes: ByteArray, offset: Int, length: Int, eos: Boolean, packets: MutableList<OpusPacket>) {
        var tries = 0
        while (tries++ < 40) {
            val index = codec.dequeueInputBuffer(5_000)
            if (index >= 0) {
                val buffer = checkNotNull(codec.getInputBuffer(index))
                buffer.clear()
                val take = minOf(buffer.capacity(), length) and 1.inv()
                if (take > 0) buffer.put(bytes, offset, take)
                val pts = fedBytes / 2 * 1_000_000L / RATE
                fedBytes += take
                codec.queueInputBuffer(index, 0, take, pts, if (eos) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                drain(packets, 0)
                return
            }
            drain(packets, 5_000)
        }
    }

    /** True once the encoder signals end of stream. */
    private fun drain(packets: MutableList<OpusPacket>, timeoutUs: Long): Boolean {
        while (true) {
            val out = codec.dequeueOutputBuffer(info, timeoutUs)
            if (out < 0) return false
            val buffer = codec.getOutputBuffer(out)
            if (buffer != null && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                val data = ByteArray(info.size)
                buffer.position(info.offset)
                buffer.get(data)
                packets += OpusPacket(data, opusDurationUs(data))
            }
            val done = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            codec.releaseOutputBuffer(out, false)
            if (done) return true
        }
    }

    @Synchronized
    fun close() {
        if (closed) return
        closed = true
        runCatching { codec.stop() }
        codec.release()
    }

    private companion object {
        const val RATE = 48_000
        // 20 ms of 16-bit mono PCM at 48 kHz.
        const val FRAME_BYTES = 960 * 2
    }
}


data class PhoneTtsEngineInfo(
    val packageName: String,
    val label: String,
    val isDefault: Boolean,
)

data class PhoneTtsVoiceInfo(
    val name: String,
    val label: String,
    val localeTag: String,
    val quality: Int,
    val requiresNetwork: Boolean,
)

fun phoneVoiceDisplayLabel(voiceName: String): String {
    val raw = voiceName.trim()
    if (raw.isEmpty()) return "엔진 기본 보이스"
    val lower = raw.lowercase(Locale.US)
    val short = raw.substringAfter("ko-kr-x-", raw).substringAfter("ko-KR-", raw)
    return when {
        lower.contains("ism-local") -> "Google 한국어 여성 1 ($short)"
        lower.contains("koc-local") -> "Google 한국어 남성 1 ($short)"
        lower.contains("kod-local") -> "Google 한국어 남성 2 ($short)"
        lower.contains("kob-local") -> "Google 한국어 여성 2 ($short)"
        lower.contains("ism-network") -> "Google 한국어 여성 1 온라인 ($short)"
        lower.contains("koc-network") -> "Google 한국어 남성 1 온라인 ($short)"
        lower.contains("kod-network") -> "Google 한국어 남성 2 온라인 ($short)"
        lower.contains("kob-network") -> "Google 한국어 여성 2 온라인 ($short)"
        lower.contains("samsung") || lower.contains("smt") -> "삼성 한국어 ($short)"
        else -> short.take(32)
    }
}

suspend fun listPhoneTtsEngines(context: Context): List<PhoneTtsEngineInfo> = withContext(Dispatchers.IO) {
    val appCtx = context.applicationContext
    val initialized = CompletableDeferred<Int>()
    val engine = TextToSpeech(appCtx) { initialized.complete(it) }
    try {
        val status = withTimeoutOrNull(8_000) { initialized.await() }
        if (status != TextToSpeech.SUCCESS) return@withContext emptyList()
        val defPkg = runCatching { engine.defaultEngine }.getOrNull().orEmpty()
        runCatching { engine.engines.orEmpty() }
            .getOrDefault(emptyList())
            .map { info ->
                val pretty = when (info.name) {
                    "com.samsung.SMT" -> "삼성 TTS"
                    "com.google.android.tts" -> "Google 음성 서비스"
                    else -> info.label?.takeIf { it.isNotBlank() } ?: info.name
                }
                PhoneTtsEngineInfo(
                    packageName = info.name,
                    label = pretty,
                    isDefault = info.name == defPkg,
                )
            }
            .distinctBy { it.packageName }
            .sortedByDescending { it.isDefault }
    } finally {
        runCatching { engine.shutdown() }
    }
}

suspend fun listPhoneTtsVoices(
    context: Context,
    enginePackage: String? = null,
    koreanOnly: Boolean = true,
): List<PhoneTtsVoiceInfo> = withContext(Dispatchers.IO) {
    val appCtx = context.applicationContext
    val initialized = CompletableDeferred<Int>()
    val pkg = enginePackage?.trim()?.takeIf { it.isNotEmpty() }
    val engine = if (pkg == null) {
        TextToSpeech(appCtx) { initialized.complete(it) }
    } else {
        TextToSpeech(appCtx, { initialized.complete(it) }, pkg)
    }
    try {
        val status = withTimeoutOrNull(8_000) { initialized.await() }
        if (status != TextToSpeech.SUCCESS) return@withContext emptyList()
        val rawVoices: Set<AndroidTtsVoice> = runCatching { engine.voices.orEmpty() }.getOrDefault(emptySet())
        rawVoices
            .asSequence()
            .filter { v ->
                val notInstalled = v.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) == true
                !notInstalled
            }
            .filter { v ->
                !koreanOnly || v.locale?.language.equals("ko", ignoreCase = true)
            }
            .map { v ->
                val tag = v.locale?.toLanguageTag().orEmpty()
                val qualityText = when {
                    v.quality >= AndroidTtsVoice.QUALITY_VERY_HIGH -> "초고음질"
                    v.quality >= AndroidTtsVoice.QUALITY_HIGH -> "고음질"
                    v.quality >= AndroidTtsVoice.QUALITY_NORMAL -> "표준"
                    else -> "기본"
                }
                val netText = if (v.isNetworkConnectionRequired) "온라인" else "오프라인"
                PhoneTtsVoiceInfo(
                    name = v.name,
                    label = "${phoneVoiceDisplayLabel(v.name)} · $qualityText · $netText",
                    localeTag = tag,
                    quality = v.quality,
                    requiresNetwork = v.isNetworkConnectionRequired,
                )
            }
            .sortedWith(
                compareByDescending<PhoneTtsVoiceInfo> { it.localeTag.startsWith("ko", ignoreCase = true) }
                    .thenBy { it.requiresNetwork }
                    .thenByDescending { it.quality }
                    .thenBy { it.name },
            )
            .toList()
    } finally {
        runCatching { engine.shutdown() }
    }
}

suspend fun previewPhoneVoice(
    context: Context,
    enginePackage: String,
    voiceName: String,
    text: String = KOREAN_PREVIEW_SAMPLE,
    speed: Float = 1.0f,
    pitch: Float = 1.0f,
) {
    val helper = Voice(context.applicationContext, enginePackage.trim().ifBlank { null })
    try {
        val pcm = helper.speakPcm(
            text = text,
            locale = Locale.KOREA,
            enginePackage = enginePackage,
            voiceName = voiceName,
            speed = speed,
            pitch = pitch,
        )
        playAloud(pcm)
    } finally {
        helper.close()
    }
}
