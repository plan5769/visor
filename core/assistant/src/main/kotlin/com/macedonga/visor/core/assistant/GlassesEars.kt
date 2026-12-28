package com.macedonga.visor.core.assistant

import android.content.Context
import android.content.Intent
import android.icu.util.ULocale
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

/**
 * The server's ears. When the glasses leave recognition to the server (a follow-up after an answer, or a whole
 * Live AI session) they stream their microphone as Opus on s0; here it is decoded and fed to the phone's speech
 * recogniser as its audio source. One recogniser session runs across utterances until [finish] or [stop]. Each
 * utterance goes to [onUtterance] with when it began and ended on the glasses' audio clock.
 */
class GlassesEars(
    private val context: Context,
    private val locale: Locale,
    private val onUtterance: (text: String, startMs: Long, endMs: Long) -> Unit,
    private val onProblem: (String) -> Unit,
    private val onDone: () -> Unit = {},
    /** The text so far of the utterance being spoken; asked of the recogniser only when given. */
    private val onPartial: ((String) -> Unit)? = null,
    /** The recogniser's confidence in the utterance [onUtterance] gets next, from 0 to 1, when it says. */
    private val onConfidence: (Float) -> Unit = {},
    /** Keep the decoded 16 kHz audio for [wav], even if the phone cannot run speech recognition. */
    private val keepAudio: Boolean = false,
    /** Prefer on-device speech recognition whenever available (e.g. offline fixed-language translate). */
    private val preferOnDevice: Boolean = false,
) {
    private val main = Handler(Looper.getMainLooper())

    // On-device models go by language and region: the glasses say "en", the phone may hold "en-GB" only.
    private var tag = speechTag(locale)
    private var recognizer: SpeechRecognizer? = null
    private var pipe: Array<ParcelFileDescriptor>? = null
    private var readEnd: ParcelFileDescriptor? = null
    private var writer: Thread? = null
    private val queue = LinkedBlockingQueue<ShortArray>(800)
    private var decoder: MicOpusDecoder? = null

    private class Piece(val atMs: Long, val samples: ShortArray)
    private val recorded = ArrayDeque<Piece>()
    private var recordedSamples = 0
    private var takenUntilMs = Long.MIN_VALUE

    @Volatile
    private var accepting = false
    @Volatile
    private var recognizing = false
    private var usingOnDevice = false
    private var reconnected = false
    @Volatile
    private var closed = false

    // The glasses' audio clock: the newest packet's time, and where the current utterance began. An ears hears s0 or
    // the headset, never both, so one of the two clocks stays 0.
    @Volatile
    private var headsetMs = 0L
    private val clockMs: Long get() = (decoder?.clockMs ?: 0L) + headsetMs
    @Volatile
    private var speechFrom = 0L
    @Volatile
    private var micChunks = 0
    @Volatile
    private var decodedFrames = 0
    @Volatile
    private var utterances = 0
    @Volatile
    private var noMatchCount = 0
    @Volatile
    private var startedNoted = false
    @Volatile private var lastSpeechActivityMs = 0L
    @Volatile private var pendingPartialText = ""
    @Volatile private var lastRescuedAtMs = 0L
    @Volatile private var noMatchFallbackUsed = false
    @Volatile private var utteranceStarted = false

    @Volatile private var lastVoiceFrameMs = 0L
    @Volatile private var lastSegmentAtMs = 0L
    @Volatile private var noiseFloorAbs = 120
    private val vadGate = VoiceActivityGate()

    fun hasRecentSpeechActivity(windowMs: Long = 900L): Boolean =
        accepting && !closed && lastSpeechActivityMs > 0L && (System.currentTimeMillis() - lastSpeechActivityMs) in 0..windowMs

    fun isActivelyHearingSpeech(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!accepting || closed) return false
        if (pendingPartialText.isNotBlank() && nowMs - lastSpeechActivityMs in 0..1_600L) return true
        if (utteranceStarted && nowMs - lastSpeechActivityMs in 0..1_200L) return true
        if (vadGate.isSpeechActive(nowMs, afterMs = lastSegmentAtMs + 120L)) return true
        if (lastVoiceFrameMs > lastSegmentAtMs + 120L && nowMs - lastVoiceFrameMs in 0..1_100L) return true
        return false
    }
    @Volatile
    private var writerErrors = 0
    @Volatile
    private var readyCount = 0
    @Volatile
    private var lastErrorCode = -1
    @Volatile
    private var peakAbs = 0
    @Volatile
    private var queueDrops = 0
    @Volatile
    private var writtenChunks = 0
    @Volatile
    private var writtenBytes = 0L
    @Volatile
    private var writerDone = 0
    @Volatile
    private var eofSent = false
    @Volatile
    private var beginCount = 0
    @Volatile
    private var endCount = 0
    @Volatile
    private var rmsCount = 0
    @Volatile
    private var partialCount = 0
    @Volatile
    private var segEndCount = 0
    @Volatile
    private var listenStarted = false

    /** From now on audio is taken; the recogniser starts on the main thread and reads what was queued meanwhile. */
    fun start() {
        if (accepting || closed) return
        val canRecognize = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            SpeechRecognizer.isRecognitionAvailable(context) &&
            context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!canRecognize) {
            val why = when {
                Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU -> "hearing the glasses needs Android 13 or newer"
                !SpeechRecognizer.isRecognitionAvailable(context) -> "this phone has no speech recognition"
                else -> "speech recognition needs the microphone permission; allow it under Meta AI"
            }
            onProblem(if (keepAudio) "ears skipped (keepAudio=true): $why" else why)
            if (!keepAudio) return
        }
        decoder = runCatching { MicOpusDecoder(onProblem) }.getOrElse {
            onProblem("no Opus decoder: ${it.message}")
            return
        }
        accepting = true
        recognizing = canRecognize
        listenStarted = false
    }

    private fun ensureListeningStarted() {
        if (recognizing && !listenStarted && !closed) {
            listenStarted = true
            main.post { listen() }
        }
    }

    /** One chunk from the glasses' s0 microphone stream. */
    private val droppedNotAccepting = java.util.concurrent.atomic.AtomicInteger(0)

    fun hear(chunk: ByteArray) {
        if (!accepting) {
            droppedNotAccepting.incrementAndGet()
            return
        }
        micChunks++
        ensureListeningStarted()
        decoder?.decode(chunk, ::take)
    }

    private fun take(samples: ShortArray, ms: Long) {
        if (samples.isNotEmpty()) {
            decodedFrames++
            var p = peakAbs
            var sumAbs = 0L
            for (s in samples) {
                val a = kotlin.math.abs(s.toInt())
                sumAbs += a
                if (a > p) p = a
            }
            if (p > peakAbs) peakAbs = p
            val avgAbs = (sumAbs / samples.size).toInt()
            vadGate.onPcmFrame(samples)
            val voiceThreshold = maxOf(450, (noiseFloorAbs * 7) / 2)
            if (avgAbs >= voiceThreshold) {
                lastVoiceFrameMs = System.currentTimeMillis()
            } else {
                noiseFloorAbs = ((noiseFloorAbs * 15 + avgAbs) / 16).coerceIn(40, 1_200)
            }
        }
        if (keepAudio) keep(samples, ms)
        if (recognizing && !queue.offer(samples)) queueDrops++
    }

    /** 16 kHz 16-bit mono PCM, from the glasses' microphone as a headset rather than from s0. */
    fun hearPcm(samples: ShortArray) {
        if (!accepting) return
        ensureListeningStarted()
        take(samples, headsetMs)
        headsetMs += samples.size * 1000L / RATE
    }

    /** The stream ended: what is queued still goes to the recogniser, then it hears the end and gives its result. */
    fun finish() {
        if (!accepting) return
        accepting = false
        decoder?.drain(::take)
        decoder?.reportOdd()
        if (recognizing && listenStarted) {
            if (!queue.offer(END)) onProblem("ears finish END dropped (queue full, drops=$queueDrops)")
        } else {
            main.post { close() }
        }
    }

    /** Everything stops now, results or not. */
    fun stop() {
        accepting = false
        main.post { close() }
    }

    /**
     * The recorded audio as 16 kHz 16-bit mono WAV: from [fromMs] to [toMs] when an utterance's span is given, else
     * everything heard since the last take. Null when shorter than [minMs] or silent.
     */
    fun wav(fromMs: Long? = null, toMs: Long? = null, minMs: Long = MIN_AUDIO_MS): ByteArray? {
        val samples = synchronized(recorded) {
            if (recorded.isEmpty()) return null
            val last = recorded.last()
            val end = toMs ?: (last.atMs + last.samples.size * 1000L / RATE)
            val hasValidSpan = fromMs != null && fromMs > 0L && fromMs < end
            val start = when {
                fromMs != null && fromMs > 0L && fromMs < end -> maxOf(takenUntilMs, fromMs - PRE_ROLL_MS)
                fromMs != null -> maxOf(takenUntilMs, end - minOf(MAX_UTTERANCE_MS, 5_000L))
                else -> takenUntilMs
            }
            val safeEnd = maxOf(end, start)
            val pieces = recorded.filter { it.atMs + it.samples.size * 1000L / RATE > start && it.atMs <= safeEnd }
            val total = pieces.sumOf { it.samples.size }
            if (total < minMs * RATE / 1000) return null
            val all = ShortArray(total).also { out ->
                var at = 0
                for (p in pieces) {
                    p.samples.copyInto(out, at)
                    at += p.samples.size
                }
            }
            val firstLoud = all.indexOfFirst { kotlin.math.abs(it.toInt()) >= SILENCE_FLOOR }
            if (firstLoud < 0) return null
            val trimFrom = if (!hasValidSpan) (firstLoud - (PRE_ROLL_MS * RATE / 1000).toInt()).coerceAtLeast(0) else 0
            val trimmed = if (trimFrom > 0) all.copyOfRange(trimFrom, all.size) else all
            if (trimmed.size < minMs * RATE / 1000) return null
            takenUntilMs = maxOf(takenUntilMs, safeEnd)
            trimmed
        }
        return wav16k(samples)
    }

    private fun keep(samples: ShortArray, ms: Long) {
        if (samples.isEmpty()) return
        synchronized(recorded) {
            recorded.addLast(Piece(ms, samples))
            recordedSamples += samples.size
            while (recordedSamples > MAX_RECORDED_SAMPLES && recorded.size > 1) {
                recordedSamples -= recorded.removeFirst().samples.size
            }
        }
    }

    private fun listen() {
        if (closed) return
        // The glasses' language, or a held model of the same language while its own downloads (SpeechModels, at launch).
        tag = SpeechModels.pick(locale)
        val (read, write) = ParcelFileDescriptor.createPipe().also { pipe = it; readEnd = it[0] }
        // On the phone if it holds the language, else the phone's usual recogniser.
        // Prefer standard network/hybrid recognizer for higher Korean accuracy; fall back to on-device only if needed.
        val onDevice = preferOnDevice && !noMatchFallbackUsed && tag !in notOnDevice && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        val r = recognizer ?: (
            if (onDevice) SpeechRecognizer.createOnDeviceSpeechRecognizer(context) else SpeechRecognizer.createSpeechRecognizer(context)
            ).also {
            recognizer = it
            usingOnDevice = onDevice
            it.setRecognitionListener(Listener())
        }
        val intent = recognizeIntent(tag).apply {
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, read)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, RATE)
            // One session for as long as the pipe is open; each utterance comes back as a segment.
            putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        }
        if (!startedNoted) {
            startedNoted = true
            onProblem("ears started: tag=$tag onDevice=$onDevice keepAudio=$keepAudio partial=true(cb=${onPartial != null})")
        }
        r.startListening(intent)
        val out = FileOutputStream(write.fileDescriptor)
        // The writer of the last pipe would race this one for the queue.
        writer?.interrupt()
        writer = thread(name = "glasses-ears") {
            try {
                while (true) {
                    val chunk = queue.take()
                    if (chunk === END) {
                        eofSent = true
                        break
                    }
                    val bytes = ByteArray(chunk.size * 2)
                    for (i in chunk.indices) {
                        bytes[i * 2] = chunk[i].toByte()
                        bytes[i * 2 + 1] = (chunk[i].toInt() shr 8).toByte()
                    }
                    out.write(bytes)
                    writtenChunks++
                    writtenBytes += bytes.size.toLong()
                }
            } catch (e: IOException) {
                writerErrors++
                if (writerErrors <= 2) onProblem("ears pipe write IOException: ${e.message}")
            } catch (_: InterruptedException) {
            } finally {
                writerDone++
                // The end of the pipe is the end of the session to the recogniser.
                runCatching { write.close() }
            }
        }
    }

    /** The recogniser goes and the audio stays, as on a phone without recognition: [finish] closes the rest. */
    private fun stopRecognizing() {
        if (closed || !recognizing) return
        cancelSilenceWatchdog()
        recognizing = false
        queue.clear()
        queue.offer(END)
        writer?.interrupt()
        pipe?.forEach { runCatching { it.close() } }
        pipe = null
        readEnd = null
        recognizer?.let { r ->
            runCatching { r.stopListening() }
            r.destroy()
        }
        recognizer = null
        if (!accepting) close()
    }

    private fun close() {
        if (closed) return
        cancelSilenceWatchdog()
        closed = true
        accepting = false
        queue.clear()
        queue.offer(END)
        writer?.interrupt()
        pipe?.forEach { runCatching { it.close() } }
        pipe = null
        readEnd = null
        recognizer?.let { r ->
            runCatching { r.stopListening() }
            r.destroy()
        }
        recognizer = null
        if (utterances == 0) {
            onProblem("ears summary: tag=$tag onDev=$usingOnDevice chunks=$micChunks dropAcc=${droppedNotAccepting.get()} decoded=$decodedFrames peak=$peakAbs qDrop=$queueDrops wrChunks=$writtenChunks wrBytes=$writtenBytes wrDone=$writerDone eof=$eofSent noMatch=$noMatchCount ready=$readyCount begin=$beginCount end=$endCount rms=$rmsCount partial=$partialCount segEnd=$segEndCount lastErr=$lastErrorCode writeErr=$writerErrors")
        }
        decoder?.close()
        decoder = null
        onDone()
    }

    // When the last few sessions began: a recogniser that ends at once every time is not listening.
    private val starts = ArrayDeque<Long>()

    /** A session that ended starts again on a fresh pipe while audio is taken. */
    private fun ended() {
        main.post {
            if (!accepting) return@post close()
            val now = System.currentTimeMillis()
            starts.addLast(now)
            while (starts.size > RESTARTS) starts.removeFirst()
            if (starts.size == RESTARTS && now - starts.first() < RESTART_WINDOW_MS) {
                onProblem("speech recognition keeps ending at once; stopped listening")
                return@post close()
            }
            relisten(fresh = false)
        }
    }

    /** Listening again on a fresh pipe; [fresh] on a new recogniser too. */
    private fun relisten(fresh: Boolean) {
        cancelSilenceWatchdog()
        if (fresh) {
            pendingPartialText = ""
            lastSpeechActivityMs = 0L
            utteranceStarted = false
            speechFrom = 0L
            recognizer?.destroy()
            recognizer = null
        }
        if (!closed) {
            pipe?.forEach { runCatching { it.close() } }
            readEnd = null
            listen()
        }
    }

    private val watchdogRunnable = Runnable {
        if (closed || !accepting) return@Runnable
        val rescued = pendingPartialText.trim()
        if (!utteranceStarted || rescued.filter(Char::isLetterOrDigit).length < MIN_RESCUED_CHARS) return@Runnable
        val nowMs = System.currentTimeMillis()
        val lastAct = maxOf(lastSpeechActivityMs, lastVoiceFrameMs)
        val idleMs = if (lastAct > 0L) nowMs - lastAct else SPEECH_END_WATCHDOG_MS
        if (idleMs < SPEECH_END_WATCHDOG_MS) {
            scheduleSilenceWatchdog((SPEECH_END_WATCHDOG_MS - idleMs).coerceAtLeast(150L))
            return@Runnable
        }
        if ((nowMs - lastRescuedAtMs) <= 1_200L) return@Runnable
        lastRescuedAtMs = nowMs
        pendingPartialText = ""
        lastSpeechActivityMs = 0L
        utteranceStarted = false
        lastSegmentAtMs = nowMs
        noMatchCount = 0
        utterances++
        val from = speechFrom.takeIf { it > 0 } ?: clockMs
        val to = clockMs.coerceAtLeast(from)
        onProblem("ears watchdog: rescued after ${idleMs}ms silence (len=${rescued.length})")
        onUtterance(rescued, from, to)
        if (accepting && !closed) relisten(fresh = true) else close()
    }

    private fun scheduleSilenceWatchdog(delayMs: Long = SPEECH_END_WATCHDOG_MS) {
        if (closed || !accepting) return
        main.removeCallbacks(watchdogRunnable)
        main.postDelayed(watchdogRunnable, delayMs)
    }

    private fun cancelSilenceWatchdog() {
        main.removeCallbacks(watchdogRunnable)
    }

    private inner class Listener : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            readyCount++
            readEnd?.let {
                runCatching { it.close() }
                readEnd = null
            }
        }
        override fun onBeginningOfSpeech() {
            cancelSilenceWatchdog()
            beginCount++
            speechFrom = clockMs
            lastSpeechActivityMs = System.currentTimeMillis()
            utteranceStarted = true
            pendingPartialText = ""
        }
        override fun onRmsChanged(rmsdB: Float) {
            rmsCount++
        }
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() {
            endCount++
        }
        override fun onPartialResults(partialResults: Bundle?) {
            val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()
            if (!text.isNullOrEmpty()) {
                partialCount++
                utteranceStarted = true
                if (speechFrom == 0L) speechFrom = (clockMs - 300L).coerceAtLeast(0L)
                if (text != pendingPartialText) {
                    lastSpeechActivityMs = System.currentTimeMillis()
                    pendingPartialText = text
                    scheduleSilenceWatchdog()
                }
                onPartial?.invoke(text)
            }
        }
        override fun onEvent(eventType: Int, params: Bundle?) = Unit

        override fun onError(error: Int) {
            cancelSilenceWatchdog()
            lastErrorCode = error
            // The phone has no model for this language yet: ask it to fetch one, and hear on its usual recogniser.
            if (usingOnDevice && (error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED || error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)) {
                notOnDevice += tag
                onProblem("no on-device speech model for ${tag}; asking the phone to download it, using its usual recogniser meanwhile")
                main.post {
                    SpeechModels.prepare(context, locale, onProblem)
                    relisten(fresh = true)
                }
                return
            }
            // Refused for want of the microphone, as with Visor in the background: with direct audio on, the model still
            // gets the recording, so only the recogniser stops.
            if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS && keepAudio) {
                onProblem("speech recognition for $tag was refused (no microphone in the background); the audio goes to the model")
                main.post { stopRecognizing() }
                return
            }
            // Silence ends a session and the next one listens on; anything else stops listening for good.
            if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                val wasRecent = hasRecentSpeechActivity(350L)
                val hadSpeechStart = utteranceStarted
                val rescued = pendingPartialText.trim()
                pendingPartialText = ""
                lastSpeechActivityMs = 0L
                utteranceStarted = false
                val nowMs = System.currentTimeMillis()
                if (hadSpeechStart && rescued.filter(Char::isLetterOrDigit).length >= MIN_RESCUED_CHARS && !wasRecent && (nowMs - lastRescuedAtMs) > 1_200L) {
                    lastRescuedAtMs = nowMs
                    noMatchCount = 0
                    utterances++
                    val from = speechFrom.takeIf { it > 0 } ?: clockMs
                    val to = clockMs.coerceAtLeast(from)
                    onUtterance(rescued, from, to)
                    ended()
                    return
                }
                noMatchCount++
                val limit = defaultMaxNoMatchRestarts
                if (noMatchCount > limit) {
                    if (usingOnDevice && !noMatchFallbackUsed) {
                        noMatchFallbackUsed = true
                        noMatchCount = 0
                        onProblem("ears switching $tag from on-device to standard recogniser for this session after no-match")
                        main.post { relisten(fresh = true) }
                        return
                    }
                    onProblem("ears stopped after $noMatchCount no-match/timeout for $tag (beep guard)")
                    main.post { close() }
                    return
                }
                return ended()
            }
            // The recognition service dropped its connection: once, a fresh recogniser picks up where it was.
            if (error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED && !reconnected) {
                reconnected = true
                main.post { relisten(fresh = true) }
                return
            }
            onProblem(when (error) {
                SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "the phone has no speech recognition for $tag; stopped listening"
                SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "speech recognition for $tag is unavailable; download its speech model or check the network"
                else -> "speech recognition error $error for $tag; stopped listening"
            })
            main.post { close() }
        }

        override fun onResults(results: Bundle?) {
            cancelSilenceWatchdog()
            pendingPartialText = ""
            lastSpeechActivityMs = 0L
            utteranceStarted = false
            lastSegmentAtMs = System.currentTimeMillis()
            heard(results)
            ended()
        }

        override fun onSegmentResults(segmentResults: Bundle) {
            cancelSilenceWatchdog()
            pendingPartialText = ""
            lastSpeechActivityMs = 0L
            utteranceStarted = false
            lastSegmentAtMs = System.currentTimeMillis()
            heard(segmentResults)
            speechFrom = 0L
        }

        override fun onEndOfSegmentedSession() {
            segEndCount++
            ended()
        }
    }

    private fun heard(bundle: Bundle?) {
        val text = bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()
        if (!text.isNullOrEmpty()) {
            // Recognisers that do not score send no array, or 0 for every result.
            bundle.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)?.firstOrNull()?.takeIf { it > 0f }?.let(onConfidence)
            utterances++
            onUtterance(text, speechFrom.takeIf { it > 0 } ?: clockMs, clockMs)
        }
        speechFrom = 0
    }

    companion object {
        @Volatile
        var defaultMaxNoMatchRestarts = 2
        const val RATE = 16_000
        const val SPEECH_END_WATCHDOG_MS = 2_600L
        const val MIN_RESCUED_CHARS = 4
        const val RESTARTS = 5
        const val RESTART_WINDOW_MS = 5_000L
        const val MIN_AUDIO_MS = 200L
        const val PRE_ROLL_MS = 500L
        const val MAX_UTTERANCE_MS = 15_000L
        const val MAX_RECORDED_SAMPLES = 30 * RATE
        const val SILENCE_FLOOR = 150
        val END = ShortArray(0)
        /** Languages the on-device recogniser turned out not to hold, for the life of the process. */
        private val notOnDevice: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    }
}

/** 16-bit mono PCM at 16 kHz in a RIFF WAVE container, for providers that take WAV audio input. */
internal fun wav16k(samples: ShortArray): ByteArray {
    val dataBytes = samples.size * 2
    val b = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
    b.put("RIFF".toByteArray()).putInt(36 + dataBytes).put("WAVE".toByteArray())
    b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(16_000).putInt(32_000).putShort(2).putShort(16)
    b.put("data".toByteArray()).putInt(dataBytes)
    for (s in samples) b.putShort(s)
    return b.array()
}

/** One unpacked Opus packet from the glasses' s0 microphone stream; [clockMs] is null when the framing carries no clock. */
internal data class MicOpusPacket(val data: ByteArray, val clockMs: Long? = null, val rawFallback: Boolean = false)

/**
 * Pure JVM parser for Meta glasses s0 microphone chunks. Handles all known container shapes without corrupting
 * packet boundaries, including 66/67-byte Live AI / follow-up chunks:
 * 1. Repeated `[u32 BE n][opus]` (exact fit)
 * 2. Repeated `[u32 BE n][u32 BE range][opus]` (`opus_demo` bare framing, exact fit)
 * 3. Repeated `[u32 LE len][u32 LE ms][u32 BE|LE opusLen][u32 range][opus]` (standard Live AI / follow-up)
 * 4. Repeated grouped `[u32 LE len][u32 LE ms][meta(k)][sub-packets...]` (#80 meta=5, 12B meta=0, or meta=1..8)
 * 5. Repeated `[u32 LE len][u32 LE ms][opus]` (8-byte header where len is payload after ms)
 * 6. Repeated `[u32 LE n][opus]` (TTS-style 4-byte LE length prefix)
 * 7. Repeated `[u16 BE|LE n][opus]` (2-byte length prefix)
 * 8. Raw single mono Opus frame fallback (valid TOC byte)
 */
internal fun unpackMicChunk(chunk: ByteArray): List<MicOpusPacket>? {
    if (chunk.isEmpty()) return emptyList()
    parseRepeatedLenPrefixed(chunk, 0, chunk.size, bigEndian = true, skipRange = false)?.let { return it }
    parseRepeatedLenPrefixed(chunk, 0, chunk.size, bigEndian = true, skipRange = true)?.let { return it }
    parseTimedRecords(chunk)?.let { return it }
    parseTimedRawRecords(chunk)?.let { return it }
    parseRepeatedLenPrefixed(chunk, 0, chunk.size, bigEndian = false, skipRange = false)?.let { return it }
    parseRepeatedU16Prefixed(chunk, bigEndian = true)?.let { return it }
    parseRepeatedU16Prefixed(chunk, bigEndian = false)?.let { return it }
    // Last resort: raw mono single-frame Opus payload (e.g. 66/67-byte unframed SILK/CELT packet).
    if (chunk.size in 10..1275 && (chunk[0].toInt() and 0x07) == 0) {
        return listOf(MicOpusPacket(chunk.copyOf(), clockMs = null, rawFallback = true))
    }
    return null
}

private fun parseRepeatedLenPrefixed(
    chunk: ByteArray,
    from: Int,
    to: Int,
    bigEndian: Boolean,
    skipRange: Boolean,
    baseClockMs: Long? = null,
): List<MicOpusPacket>? {
    val headerBytes = if (skipRange) 8 else 4
    if (to - from < headerBytes + 1) return null
    val b = ByteBuffer.wrap(chunk, from, to - from).order(if (bigEndian) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN)
    val out = ArrayList<MicOpusPacket>()
    while (b.hasRemaining()) {
        if (b.remaining() < headerBytes + 1) return null
        val n = b.int
        if (skipRange) b.int
        if (n <= 0 || n > b.remaining()) return null
        val packet = ByteArray(n).also { b.get(it) }
        out += MicOpusPacket(packet, clockMs = if (out.isEmpty()) baseClockMs else null)
    }
    return out.takeIf { it.isNotEmpty() }
}

private fun parseRepeatedU16Prefixed(chunk: ByteArray, bigEndian: Boolean): List<MicOpusPacket>? {
    if (chunk.size < 3) return null
    val b = ByteBuffer.wrap(chunk).order(if (bigEndian) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN)
    val out = ArrayList<MicOpusPacket>()
    while (b.hasRemaining()) {
        if (b.remaining() < 3) return null
        val n = b.short.toInt() and 0xFFFF
        if (n <= 0 || n > b.remaining()) return null
        out += MicOpusPacket(ByteArray(n).also { b.get(it) }, clockMs = null)
    }
    return out.takeIf { it.isNotEmpty() }
}

/** Parses repeated `[u32 LE len][u32 LE ms]...` records (16B Live AI / follow-up, 12B no-range, or grouped #80). */
private fun parseTimedRecords(chunk: ByteArray): List<MicOpusPacket>? {
    if (chunk.size < 13) return null
    val b = ByteBuffer.wrap(chunk)
    val out = ArrayList<MicOpusPacket>()
    while (b.remaining() >= 13) {
        val at = b.position()
        b.order(ByteOrder.LITTLE_ENDIAN)
        val len = b.int
        val ms = b.int.toLong() and 0xFFFFFFFFL
        if (len <= 0) return null

        // Candidate record end offsets: len excludes itself (at + 4 + len), or includes itself (at + len).
        val ends = ArrayList<Int>(2).apply {
            val excl = at.toLong() + 4L + len.toLong()
            if (excl in (at + 13).toLong()..chunk.size.toLong()) add(excl.toInt())
            val incl = at.toLong() + len.toLong()
            if (incl in (at + 13).toLong()..chunk.size.toLong() && incl.toInt() != excl.toInt()) add(incl.toInt())
        }

        var matched = false
        // 1) Try standard 16-byte timed record: [len][ms][u32 BE|LE opusLen][u32 range][opus]
        if (b.remaining() >= 9) {
            val opusLenBe = ByteBuffer.wrap(chunk, at + 8, 4).order(ByteOrder.BIG_ENDIAN).int
            val opusLenLe = ByteBuffer.wrap(chunk, at + 8, 4).order(ByteOrder.LITTLE_ENDIAN).int
            val afterHead = at + 16
            val avail = chunk.size - afterHead
            val chosenLen = when {
                ends.any { it == afterHead + opusLenBe } && opusLenBe in 1..avail -> opusLenBe
                ends.any { it == afterHead + opusLenLe } && opusLenLe in 1..avail -> opusLenLe
                // Backward-compatible fallback: len may be an arbitrary count while opusLenBe fits exact remaining.
                opusLenBe in 1..avail && (afterHead + opusLenBe == chunk.size || chunk.size - (afterHead + opusLenBe) >= 16) -> opusLenBe
                else -> -1
            }
            if (chosenLen > 0) {
                val packet = chunk.copyOfRange(afterHead, afterHead + chosenLen)
                out += MicOpusPacket(packet, clockMs = ms)
                val nextPos = ends.firstOrNull { it >= afterHead + chosenLen } ?: (afterHead + chosenLen)
                b.position(nextPos)
                matched = true
            }
        }

        // 2) Try grouped record (#80 meta=5, 12B meta=0, then meta=1..4, 6..8) against exact record end.
        if (!matched) {
            outer@ for (end in ends) {
                for (meta in GROUP_META_SIZES) {
                    val subStart = at + 8 + meta
                    if (subStart + 5 > end) continue
                    val sub = parseRepeatedLenPrefixed(chunk, subStart, end, bigEndian = false, skipRange = false, baseClockMs = ms)
                        ?: parseRepeatedLenPrefixed(chunk, subStart, end, bigEndian = true, skipRange = false, baseClockMs = ms)
                        ?: parseRepeatedLenPrefixed(chunk, subStart, end, bigEndian = true, skipRange = true, baseClockMs = ms)
                    if (sub != null) {
                        out += sub
                        b.position(end)
                        matched = true
                        break@outer
                    }
                }
            }
        }

        if (!matched) return null
    }
    return if (out.isNotEmpty() && !b.hasRemaining()) out else null
}

/** Parses repeated `[u32 LE len][u32 LE ms][raw opus(len)]` where `len` is the payload size after the 8-byte header. */
private fun parseTimedRawRecords(chunk: ByteArray): List<MicOpusPacket>? {
    if (chunk.size < 10) return null
    val b = ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN)
    val out = ArrayList<MicOpusPacket>()
    while (b.hasRemaining()) {
        if (b.remaining() < 9) return null
        val len = b.int
        val ms = b.int.toLong() and 0xFFFFFFFFL
        if (len <= 0 || len > b.remaining()) return null
        val packet = ByteArray(len).also { b.get(it) }
        out += MicOpusPacket(packet, clockMs = ms)
    }
    return out.takeIf { it.isNotEmpty() }
}

private val GROUP_META_SIZES = intArrayOf(5, 0, 1, 2, 3, 4, 6, 7, 8)

/**
 * Unpacks and decodes the glasses' s0 Opus microphone stream to 16 kHz 16-bit mono PCM.
 */
internal class MicOpusDecoder(private val onProblem: (String) -> Unit) {
    private val codec = opusDecoder()
    private val info = MediaCodec.BufferInfo()
    private var odd: ByteArray? = null
    private var rawFallbackNoted = false
    private var formatSaid = false
    private var dropped = 0
    @Volatile
    private var closed = false

    @Volatile
    var clockMs = 0L
        private set

    @Synchronized
    fun decode(chunk: ByteArray, onSamples: (samples: ShortArray, clockMs: Long) -> Unit) {
        if (closed || chunk.isEmpty()) return
        val packets = unpackMicChunk(chunk)
        if (packets == null) {
            if (odd == null) odd = chunk
            return
        }
        for (item in packets) {
            if (item.rawFallback && !rawFallbackNoted) {
                rawFallbackNoted = true
                onProblem("decoded raw ${chunk.size}-byte microphone Opus chunk")
            }
            val t = item.clockMs ?: clockMs
            clockMs = t
            decodePacket(item.data, t, onSamples)
            if (item.clockMs == null) {
                clockMs += opusDurationUs(item.data) / 1000
            }
        }
    }

    private fun decodePacket(packet: ByteArray, ms: Long, onSamples: (samples: ShortArray, clockMs: Long) -> Unit) {
        var t = ms
        runCatching {
            codec.decode16k(packet, ms * 1000, info, onDropped = { dropped++ }).forEach {
                onSamples(it, t)
                t += it.size * 1000L / 16_000
            }
        }
        // The real output format is known only once the codec has given audio.
        if (!formatSaid && t > ms) {
            formatSaid = true
            runCatching { pcmWords(codec.outputFormat) }.getOrNull()?.let { words ->
                if (words != "48000 Hz, 1 ch, 16-bit") onProblem("the phone's Opus decoder gives $words; converting it to 16 kHz")
            }
        }
    }

    /** The end of the stream: the frames the codec still holds. */
    @Synchronized
    fun drain(onSamples: (samples: ShortArray, clockMs: Long) -> Unit) {
        if (closed) return
        var t = clockMs
        runCatching {
            val i = codec.dequeueInputBuffer(2_000)
            if (i >= 0) codec.queueInputBuffer(i, 0, 0, clockMs * 1000, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            while (true) {
                val o = codec.dequeueOutputBuffer(info, 1_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
                if (o < 0) break
                codec.pcm16k(o, info)?.let { pcm ->
                    onSamples(pcm, t)
                    t += pcm.size * 1000L / 16_000
                }
                codec.releaseOutputBuffer(o, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
        }
    }

    fun reportOdd() {
        if (dropped > 0) onProblem("$dropped microphone packets were dropped: the Opus decoder took no input")
        dropped = 0
        odd?.let { c ->
            odd = null
            onProblem("a microphone chunk of ${c.size} bytes did not parse: " + c.toHexString(0, minOf(64, c.size)))
        }
    }

    @Synchronized
    fun close() {
        if (closed) return
        closed = true
        runCatching { codec.stop() }
        codec.release()
    }


}

/** A recogniser language tag with a region, which the on-device models need. */
fun speechTag(locale: Locale): String = when {
    locale.country.isNotEmpty() -> locale.toLanguageTag()
    locale.language.isEmpty() -> "en-US"
    else -> ULocale.addLikelySubtags(ULocale.forLocale(locale)).country.let { if (it.isEmpty()) locale.language else "${locale.language}-$it" }
}

internal fun recognizeIntent(tag: String): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, tag)
    .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
    .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1800L)
    .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1300L)

/** One Opus packet through [opusDecoder], out as 16 kHz mono. A packet with no free input buffer is dropped: [onDropped]. */
internal fun MediaCodec.decode16k(packet: ByteArray, ptsUs: Long, info: MediaCodec.BufferInfo, onDropped: () -> Unit = {}): List<ShortArray> {
    var i = dequeueInputBuffer(5_000)
    if (i < 0) i = dequeueInputBuffer(15_000)
    if (i >= 0) {
        getInputBuffer(i)!!.apply { clear(); put(packet) }
        queueInputBuffer(i, 0, packet.size, ptsUs, 0)
    } else {
        onDropped()
    }
    val decoded = ArrayList<ShortArray>()
    while (true) {
        val o = dequeueOutputBuffer(info, 0)
        // A format change comes before the first buffer in the new format: read on.
        if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
        if (o < 0) break
        pcm16k(o, info)?.let { decoded += it }
        releaseOutputBuffer(o, false)
    }
    return decoded
}

/**
 * Output buffer [o] as 16 kHz mono 16-bit, from whatever rate, channel count and sample format the codec reports:
 * decoders differ, and one read as the wrong format is noise to the model (#177).
 */
internal fun MediaCodec.pcm16k(o: Int, info: MediaCodec.BufferInfo): ShortArray? {
    val out = getOutputBuffer(o) ?: return null
    if (info.size <= 0) return null
    val format = getOutputFormat(o)
    val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE, 48_000)
    val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT, 1).coerceAtLeast(1)
    val float = format.getInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT) == AudioFormat.ENCODING_PCM_FLOAT
    val b = out.duplicate().order(ByteOrder.nativeOrder())
    val width = if (float) 4 else 2
    val frames = info.size / width / channels
    fun sample(frame: Int, ch: Int): Float {
        val at = info.offset + (frame * channels + ch) * width
        return if (float) b.getFloat(at) * 32767f else b.getShort(at).toFloat()
    }
    // Each 16 kHz sample is the mean of the input frames it covers, all channels mixed.
    val step = rate / 16_000.0
    val n = (frames / step).toInt()
    return ShortArray(n) { k ->
        val from = (k * step).toInt()
        val to = ((k + 1) * step).toInt().coerceIn(from + 1, frames)
        var sum = 0f
        for (f in from until to) for (c in 0 until channels) sum += sample(f, c)
        (sum / ((to - from) * channels)).coerceIn(-32768f, 32767f).toInt().toShort()
    }
}

/** A decoder output format in words, for the log. */
internal fun pcmWords(f: MediaFormat): String {
    val encoding = when (f.getInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)) {
        AudioFormat.ENCODING_PCM_FLOAT -> "float"
        AudioFormat.ENCODING_PCM_16BIT -> "16-bit"
        else -> "encoding ${f.getInteger(MediaFormat.KEY_PCM_ENCODING)}"
    }
    return "${f.getInteger(MediaFormat.KEY_SAMPLE_RATE, 0)} Hz, ${f.getInteger(MediaFormat.KEY_CHANNEL_COUNT, 0)} ch, $encoding"
}

/** SILK wideband in an Opus decoder: an OpusHead for one channel at 16 kHz, no pre-skip, the usual pre-roll. */
internal fun opusDecoder(): MediaCodec {
    val head = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
        .put("OpusHead".toByteArray()).put(1).put(1).putShort(0).putInt(16_000).putShort(0).put(0)
    head.flip()
    val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 48_000, 1).apply {
        setByteBuffer("csd-0", head)
        setByteBuffer("csd-1", ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(0).apply { flip() })
        setByteBuffer("csd-2", ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(80_000_000).apply { flip() })
        setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
    }
    return MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS).apply {
        configure(format, null, null, 0)
        start()
    }
}
