package com.macedonga.visor.core.assistant

import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

const val DEFAULT_EDGE_KOREAN_VOICE = "ko-KR-SunHiNeural"

data class EdgeVoicePreset(
    val id: String,
    val label: String,
    val tone: String,
)

val EDGE_KOREAN_VOICES: List<EdgeVoicePreset> = listOf(
    EdgeVoicePreset("ko-KR-SunHiNeural", "선희 · 자연스러운 여성 (기본)", "Read Aloud 지원 · 가장 자연스럽고 안정적인 표준 여성 톤"),
    EdgeVoicePreset("ko-KR-InJoonNeural", "인준 · 자연스러운 남성", "Read Aloud 지원 · 또렷하고 친근한 표준 남성 톤"),
    EdgeVoicePreset("ko-KR-HyunsuMultilingualNeural", "현수 · 다국어 남성", "Read Aloud 지원 · 한·영 혼용 발음이 자연스러운 남성 톤"),
)

fun edgeKoreanVoicePreset(id: String): EdgeVoicePreset? =
    EDGE_KOREAN_VOICES.firstOrNull { it.id.equals(id.trim(), ignoreCase = true) }

fun edgeKoreanVoiceLabel(id: String): String {
    val clean = id.trim()
    if (clean.isEmpty()) return EDGE_KOREAN_VOICES.first().label
    return edgeKoreanVoicePreset(clean)?.label ?: clean
}

/**
 * Port of rany2/edge-tts drm.py (Sec-MS-GEC v2) with RFC-2616 clock skew adjustment.
 */
object EdgeTtsDrm {
    internal const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
    internal const val CHROMIUM_FULL_VERSION = "143.0.3650.75"
    internal const val CHROMIUM_MAJOR_VERSION = "143"
    internal const val SEC_MS_GEC_VERSION = "2-$CHROMIUM_FULL_VERSION"
    private const val WIN_EPOCH = 11_644_473_600L

    private val random = SecureRandom()
    @Volatile
    private var clockSkewSeconds: Long = 0L

    private val SHA256_INITIAL = intArrayOf(
        0x6A09E667, 0xBB67AE85.toInt(), 0x3C6EF372, 0xA54FF53A.toInt(),
        0x510E527F, 0x9B05688C.toInt(), 0x1F83D9AB, 0x5BE0CD19,
    )
    private val SHA256_STATE = intArrayOf(
        0xFD9FBEA2.toInt(), 0x91243CE7.toInt(), 0xBE499094.toInt(), 0xCD2E1E0A.toInt(),
        0x6C006F49, 0x04BD35AB, 0xFEB0A7E4.toInt(), 0x03EFFBD2,
    )
    private val SHA256_SCHEDULE = intArrayOf(
        0xEB24BF9E.toInt(), 0x1558691F, 0xA0C09EE2.toInt(), 0x0CFA32BA,
        0xA622EE8C.toInt(), 0xD1DD9491.toInt(), 0xC0DD25A0.toInt(), 0xF9E70AB6.toInt(),
        0xF0C31573.toInt(), 0x7058CE4E, 0x7188E606, 0x00E5AB33,
        0xD258B060.toInt(), 0x72766564,
    )
    private val SHA256_ROUND_CONSTANTS = intArrayOf(
        0x428A2F98, 0x71374491, 0xB5C0FBCF.toInt(), 0xE9B5DBA5.toInt(),
        0x3956C25B, 0x59F111F1, 0x923F82A4.toInt(), 0xAB1C5ED5.toInt(),
        0xD807AA98.toInt(), 0x12835B01, 0x243185BE, 0x550C7DC3,
        0x72BE5D74, 0x80DEB1FE.toInt(), 0x9BDC06A7.toInt(), 0xC19BF174.toInt(),
        0xE49B69C1.toInt(), 0xEFBE4786.toInt(), 0x0FC19DC6, 0x240CA1CC,
        0x2DE92C6F, 0x4A7484AA, 0x5CB0A9DC, 0x76F988DA,
        0x983E5152.toInt(), 0xA831C66D.toInt(), 0xB00327C8.toInt(), 0xBF597FC7.toInt(),
        0xC6E00BF3.toInt(), 0xD5A79147.toInt(), 0x06CA6351, 0x14292967,
        0x27B70A85, 0x2E1B2138, 0x4D2C6DFC, 0x53380D13,
        0x650A7354, 0x766A0ABB, 0x81C2C92E.toInt(), 0x92722C85.toInt(),
        0xA2BFE8A1.toInt(), 0xA81A664B.toInt(), 0xC24B8B70.toInt(), 0xC76C51A3.toInt(),
        0xD192E819.toInt(), 0xD6990624.toInt(), 0xF40E3585.toInt(), 0x106AA070,
        0x19A4C116, 0x1E376C08, 0x2748774C, 0x34B0BCB5,
        0x391C0CB3, 0x4ED8AA4A, 0x5B9CCA4F, 0x682E6FF3,
        0x748F82EE, 0x78A5636F, 0x84C87814.toInt(), 0x8CC70208.toInt(),
        0x90BEFFFA.toInt(), 0xA4506CEB.toInt(), 0xBEF9A3F7.toInt(), 0xC67178F2.toInt(),
    )
    private const val SHA256_ADJUSTMENT = 0xC9DC06A7.toInt()
    private val SHA256_BLOCK_CONSTANTS = SHA256_ROUND_CONSTANTS.copyOf().also { it[14] = SHA256_ADJUSTMENT }
    private const val SHA256_SIGMA0_ADJUSTMENT = 0x059C0B80
    private const val SHA256_SIGMA1_ADJUSTMENT = 0x000B92C0

    private val CS64_COEFF_A = intArrayOf(
        0xE82E91B1.toInt(), 0x44DE24C6, 0x3BEB65BC, 0xC89C5933.toInt(),
        0x8D1EC211.toInt(), 0x314EF5D5, 0xE92491B1.toInt(), 0xF0A5B9D5.toInt(),
        0x06064CF3, 0xDA79FA60.toInt(), 0xBED20560.toInt(), 0x89F9C9F8.toInt(),
        0x35FA38C6, 0xCB49E3C6.toInt(),
    )
    private val CS64_COEFF_B = intArrayOf(
        0xB32700D0.toInt(), 0x88DFF51D.toInt(), 0x29514038, 0xB328CBDF.toInt(),
        0xD405B4D5.toInt(), 0x26E55F3C, 0x607801C6, 0x82B2C1FB.toInt(),
        0xFA51A3DA.toInt(), 0x207CC464, 0x3C3C74F3, 0xD2D14B61.toInt(),
        0xBB04A2C1.toInt(), 0xC5626167.toInt(),
    )
    private const val CS64_FACTOR = 0x82893933.toInt()
    private const val CS64_ADJUSTMENT0 = 0xF2F90B1A.toInt()
    private const val CS64_ADJUSTMENT1 = 0x0B1A0000

    private fun rol16(v: Int): Int = (v shl 16) or (v ushr 16)
    private fun rotr(v: Int, n: Int): Int = (v ushr n) or (v shl (32 - n))
    private fun sigma0(v: Int): Int = (v ushr 7) xor (v shl 25) xor (v ushr 18) xor (v shl 14) xor (v ushr 3)
    private fun sigma1(v: Int): Int = (v ushr 17) xor (v shl 15) xor (v ushr 19) xor (v shl 13) xor (v ushr 10)

    private fun sha256Rounds(state: IntArray, words: IntArray, firstRound: Int): IntArray {
        var a = state[0]
        var b = state[1]
        var c = state[2]
        var d = state[3]
        var e = state[4]
        var f = state[5]
        var g = state[6]
        var h = state[7]
        val constants = if (firstRound == 14) SHA256_BLOCK_CONSTANTS else SHA256_ROUND_CONSTANTS
        for (index in firstRound until 64) {
            val s1 = rotr(e, 6) xor rotr(e, 11) xor rotr(e, 25)
            val ch = g xor (e and (f xor g))
            val t1 = h + s1 + ch + constants[index] + words[index]
            val s0 = rotr(a, 2) xor rotr(a, 13) xor rotr(a, 22)
            val maj = (a and b) or (c and (a or b))
            val t2 = s0 + maj
            h = g
            g = f
            f = e
            e = d + t1
            d = c
            c = b
            b = a
            a = t1 + t2
        }
        return intArrayOf(a, b, c, d, e, f, g, h)
    }

    private fun sha256Init(data: ByteArray): IntArray {
        val words = IntArray(64)
        words[14] = ((data[0].toInt() and 0xFF) shl 16) or
            ((data[1].toInt() and 0xFF) shl 8) or
            (data[2].toInt() and 0xFF)
        words[15] = ((data[3].toInt() and 0xFF) shl 24) or
            ((data[4].toInt() and 0xFF) shl 16) or
            ((data[5].toInt() and 0xFF) shl 8) or
            (data[6].toInt() and 0xFF)
        for (index in 16 until 30) {
            var value = SHA256_SCHEDULE[index - 16]
            if (index - 2 >= 14) {
                value += if (index == 16) sigma1(words[index - 2]) xor SHA256_SIGMA1_ADJUSTMENT else sigma1(words[index - 2])
            }
            if (index - 7 >= 14) {
                value += words[index - 7]
            }
            if (index - 15 >= 14) {
                value += if (index == 29) sigma0(words[index - 15]) xor SHA256_SIGMA0_ADJUSTMENT else sigma0(words[index - 15])
            }
            words[index] = value
        }
        words[30] = sigma1(words[28]) + words[23] + sigma0(words[15]) + words[14] +
            SHA256_ADJUSTMENT - SHA256_ROUND_CONSTANTS[14]
        for (index in 31 until 64) {
            words[index] = sigma1(words[index - 2]) + words[index - 7] + sigma0(words[index - 15]) + words[index - 16]
        }
        val working = sha256Rounds(SHA256_STATE, words, 14)
        return IntArray(8) { i -> SHA256_INITIAL[i] + working[i] }
    }

    private fun sha256Digest(data: ByteArray): ByteArray {
        require(data.size >= 7) { "Token salt must contain at least seven bytes" }
        val length = 57L + data.size
        val zeroPad = (((55L - length) % 64L + 64L) % 64L).toInt()
        val remLen = data.size - 7
        val padded = ByteArray(remLen + 1 + zeroPad + 8)
        System.arraycopy(data, 7, padded, 0, remLen)
        padded[remLen] = 0x80.toByte()
        ByteBuffer.wrap(padded, padded.size - 8, 8).order(ByteOrder.BIG_ENDIAN).putLong(length * 8L)

        var state = sha256Init(data)
        val words = IntArray(64)
        var offset = 0
        while (offset < padded.size) {
            val bb = ByteBuffer.wrap(padded, offset, 64).order(ByteOrder.BIG_ENDIAN)
            for (i in 0 until 16) words[i] = bb.getInt()
            for (i in 16 until 64) {
                words[i] = sigma1(words[i - 2]) + words[i - 7] + sigma0(words[i - 15]) + words[i - 16]
            }
            val working = sha256Rounds(state, words, 0)
            for (i in 0 until 8) state[i] = state[i] + working[i]
            offset += 64
        }
        val out = ByteArray(32)
        val outBuf = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN)
        for (i in 0 until 8) outBuf.putInt(state[i])
        return out
    }

    private fun wordsLe4Even(data: ByteArray): IntArray {
        val padLen = (4 - (data.size % 4)) % 4
        val padded = ByteArray(data.size + padLen)
        System.arraycopy(data, 0, padded, 0, data.size)
        val rawCount = padded.size / 4
        val finalCount = if (rawCount % 2 != 0) rawCount + 1 else rawCount
        val out = IntArray(finalCount)
        val bb = ByteBuffer.wrap(padded).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until rawCount) out[i] = bb.getInt()
        return out
    }

    private fun cs64Digest(data: ByteArray, digest: ByteArray): Pair<Int, Int> {
        val bb = ByteBuffer.wrap(digest).order(ByteOrder.LITTLE_ENDIAN)
        val keyA = bb.getInt(0) or 1
        val keyB = bb.getInt(4) or 1
        val factorA = keyA * CS64_FACTOR
        val factorB = keyB * CS64_FACTOR

        val prefixed = ByteArray(data.size + 1)
        System.arraycopy(data, 0, prefixed, 1, data.size)
        val dataWords = wordsLe4Even(prefixed)

        val total = CS64_COEFF_A.size + dataWords.size
        val terms = IntArray(total)
        val offsets = IntArray(total)
        for (i in CS64_COEFF_A.indices) {
            terms[i] = CS64_COEFF_A[i] * if (i % 2 == 0) factorA else factorB
            offsets[i] = CS64_COEFF_B[i]
        }
        for (i in dataWords.indices) {
            val w = dataWords[i]
            var term = w * if (i % 2 == 0) keyA else keyB
            var off = rol16(w) * if (i % 2 == 0) 0xEF0569FB.toInt() else 0xC31713DB.toInt()
            if (i == 0) {
                term += CS64_ADJUSTMENT0 * factorA
                off += CS64_ADJUSTMENT1
            }
            terms[CS64_COEFF_A.size + i] = term
            offsets[CS64_COEFF_A.size + i] = off
        }

        var swapAcc = 0
        var swapLast = 0
        var state = 0
        var acc = 0
        var i = 0
        while (i < total) {
            val x = terms[i]
            val y = terms[i + 1]
            var t = rol16(offsets[i] + x)
            var q = t * 0x76F50F34
            swapAcc += rol16(q) * 0xC3EFEA97.toInt() + q
            t = rol16(offsets[i + 1] + y)
            q = t * 0x1881CE3C
            swapLast = rol16(q) * 0x35BD1EC9 + q
            swapAcc += swapLast

            state = state * keyA + x
            state = rol16(state) * 0xCF98B111.toInt()
            state = rol16(state) * 0x87085B9F.toInt()
            state = rol16(state) * 0x12CEB96D
            state = rol16(state) * 0x257E1D83
            acc += state
            t = state * keyB + y
            t = rol16(t) * 0xA27416F5.toInt()
            t = rol16(t) * 0xD38396FF.toInt()
            state = rol16(rol16(t) * 0x7C932B89) * 0xBFA49F69.toInt()
            acc += state
            i += 2
        }
        return Pair(swapLast xor state, swapAcc xor acc)
    }

    private fun bytesToHexUpper(bytes: ByteArray): String {
        val hex = "0123456789ABCDEF"
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = hex[v ushr 4]
            out[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(out)
    }

    fun generateSecMsGecV2(unixTimestampSeconds: Long? = null): String {
        val sec = unixTimestampSeconds ?: ((System.currentTimeMillis() / 1000L) + clockSkewSeconds)
        var ticks = sec + WIN_EPOCH
        ticks -= ticks % 300L
        ticks *= 10_000_000L
        val data = "${ticks}${TRUSTED_CLIENT_TOKEN}".toByteArray(Charsets.US_ASCII)
        val digest = sha256Digest(data)
        val (lo, hi) = cs64Digest(data, digest)
        val csBytes = ByteArray(8)
        ByteBuffer.wrap(csBytes).order(ByteOrder.LITTLE_ENDIAN).putInt(lo).putInt(hi)
        return "${bytesToHexUpper(csBytes)}-${bytesToHexUpper(digest)}"
    }

    fun generateMuid(): String {
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        return bytesToHexUpper(bytes)
    }

    fun adjustClockSkewFromDateHeader(dateHeader: String?): Boolean {
        val raw = dateHeader?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val serverSec = runCatching {
            ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().epochSecond
        }.getOrNull() ?: return false
        val clientSec = (System.currentTimeMillis() / 1000L) + clockSkewSeconds
        clockSkewSeconds += (serverSec - clientSec)
        return true
    }
}

private class EdgeHttp403Exception(val dateHeader: String?) : Exception("Edge TTS HTTP 403 Forbidden")

object EdgeTtsClient {
    private const val OUTPUT_FORMAT = "audio-24khz-48kbitrate-mono-mp3"
    private const val WS_IDLE_MAX_MS = 30_000L
    private const val SILENCE_THRESHOLD = 240

    @Volatile
    var lastStats: String = ""
        private set

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }

    private class PendingRequest(
        val reqId: String,
        val cont: CancellableContinuation<ByteArray>,
        val reused: Boolean,
        val audioOut: ByteArrayOutputStream = ByteArrayOutputStream(),
        val settled: AtomicBoolean = AtomicBoolean(false),
        val startedAtMs: Long = System.currentTimeMillis(),
        @Volatile var firstAudioAtMs: Long = 0L,
    ) {
        fun completeOk(bytes: ByteArray) {
            if (!settled.compareAndSet(false, true)) return
            if (bytes.isEmpty()) {
                cont.resumeWithException(SpeechError("Edge TTS returned empty audio"))
            } else {
                cont.resume(bytes)
            }
        }

        fun completeErr(err: Throwable) {
            if (!settled.compareAndSet(false, true)) return
            cont.resumeWithException(err)
        }
    }

    private val synthMutex = Mutex()
    private val wsLock = Any()
    private var sharedWs: WebSocket? = null
    private var sharedWsReady = false
    private var sharedWsLastUsedAt = 0L
    private var activeReq: PendingRequest? = null

    private fun clearSocketAndFail(ws: WebSocket, req: PendingRequest?, err: Throwable) {
        val target = synchronized(wsLock) {
            val cur = if (req != null && activeReq === req) {
                activeReq = null
                req
            } else if (sharedWs === ws) {
                activeReq.also { activeReq = null }
            } else {
                null
            }
            if (sharedWs === ws) {
                sharedWs = null
                sharedWsReady = false
            }
            cur
        }
        runCatching { ws.cancel() }
        target?.completeErr(err)
    }

    internal fun escapeXml(input: String): String = buildString(input.length) {
        for (c in input) {
            val code = c.code
            if (code in 0x00..0x08 || code == 0x0B || code == 0x0C || code in 0x0E..0x1F) continue
            when (c) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(c)
            }
        }
    }

    internal fun formatRate(speed: Float): String {
        val pct = ((speed.coerceIn(0.75f, 1.35f) - 1.0f) * 100f).roundToInt()
        return if (pct >= 0) "+${pct}%" else "${pct}%"
    }

    internal fun formatPitch(pitch: Float): String {
        val hz = ((pitch.coerceIn(0.85f, 1.15f) - 1.0f) * 100f).roundToInt()
        return if (hz >= 0) "+${hz}Hz" else "${hz}Hz"
    }

    private fun jsDateString(): String {
        val fmt = SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date())
    }

    private fun randomHexId(): String = UUID.randomUUID().toString().replace("-", "")

    suspend fun synthesizeMp3(
        text: String,
        voice: String = DEFAULT_EDGE_KOREAN_VOICE,
        speed: Float = 1.0f,
        pitch: Float = 1.0f,
    ): ByteArray = withContext(Dispatchers.IO) {
        val cleaned = escapeXml(text.trim())
        if (cleaned.isBlank()) throw SpeechError("Edge TTS text is empty")
        val targetVoice = voice.trim().ifBlank { DEFAULT_EDGE_KOREAN_VOICE }
        val rateStr = formatRate(speed)
        val pitchStr = formatPitch(pitch)
        synthMutex.withLock {
            suspend fun runForVoice(v: String): ByteArray = try {
                requestMp3WithReuse(cleaned, v, rateStr, pitchStr)
            } catch (e: EdgeHttp403Exception) {
                if (EdgeTtsDrm.adjustClockSkewFromDateHeader(e.dateHeader)) {
                    requestMp3Once(cleaned, v, rateStr, pitchStr, forceFresh = true)
                } else {
                    throw SpeechError("Edge TTS rejected request (403)")
                }
            }
            try {
                runForVoice(targetVoice)
            } catch (e: SpeechError) {
                val isUnsupportedVoice = e.message?.contains("1007", ignoreCase = true) == true &&
                    !targetVoice.equals(DEFAULT_EDGE_KOREAN_VOICE, ignoreCase = true)
                if (isUnsupportedVoice) {
                    runForVoice(DEFAULT_EDGE_KOREAN_VOICE)
                } else {
                    throw e
                }
            }
        }
    }

    private suspend fun requestMp3WithReuse(
        escapedText: String,
        voice: String,
        rateStr: String,
        pitchStr: String,
    ): ByteArray {
        val (ws, _) = requestMp3OncePair(escapedText, voice, rateStr, pitchStr, forceFresh = false)
        return ws
    }

    private suspend fun requestMp3Once(
        escapedText: String,
        voice: String,
        rateStr: String,
        pitchStr: String,
        forceFresh: Boolean,
    ): ByteArray = requestMp3OncePair(escapedText, voice, rateStr, pitchStr, forceFresh).first

    private suspend fun requestMp3OncePair(
        escapedText: String,
        voice: String,
        rateStr: String,
        pitchStr: String,
        forceFresh: Boolean,
    ): Pair<ByteArray, Boolean> {
        val canTryReuse = !forceFresh && synchronized(wsLock) {
            sharedWs != null && sharedWsReady && (System.currentTimeMillis() - sharedWsLastUsedAt) < WS_IDLE_MAX_MS
        }
        if (canTryReuse) {
            try {
                val out = withTimeoutOrNull(8_000L) {
                    sendRequest(escapedText, voice, rateStr, pitchStr, forceFresh = false)
                }
                if (out != null) return out to true
            } catch (e: SpeechError) {
                // Reused socket died mid-turn; retry once on a fresh connection.
            }
        }
        val out = sendRequest(escapedText, voice, rateStr, pitchStr, forceFresh = true)
        return out to false
    }

    private suspend fun sendRequest(
        escapedText: String,
        voice: String,
        rateStr: String,
        pitchStr: String,
        forceFresh: Boolean,
    ): ByteArray = suspendCancellableCoroutine { cont ->
        val reqId = randomHexId()
        val pending = PendingRequest(reqId, cont, reused = !forceFresh)
        val dateStr = jsDateString()
        val ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='ko-KR'>" +
            "<voice name='$voice'>" +
            "<prosody pitch='$pitchStr' rate='$rateStr' volume='+0%'>$escapedText</prosody>" +
            "</voice></speak>"
        val ssmlMsg = "X-RequestId:$reqId\r\n" +
            "Content-Type:application/ssml+xml\r\n" +
            "X-Timestamp:${dateStr}Z\r\n" +
            "Path:ssml\r\n\r\n" +
            ssml

        var reusedWs: WebSocket? = null
        var staleToClose: WebSocket? = null
        val now = System.currentTimeMillis()
        synchronized(wsLock) {
            val cur = sharedWs
            if (!forceFresh && cur != null && sharedWsReady && (now - sharedWsLastUsedAt) < WS_IDLE_MAX_MS) {
                activeReq = pending
                val sent = cur.send(ssmlMsg)
                if (sent) {
                    reusedWs = cur
                } else {
                    activeReq = null
                    sharedWs = null
                    sharedWsReady = false
                    staleToClose = cur
                }
            } else if (cur != null) {
                sharedWs = null
                sharedWsReady = false
                staleToClose = cur
            }
        }
        staleToClose?.let { runCatching { it.close(1000, "refresh") } }

        val existing = reusedWs
        if (existing != null) {
            cont.invokeOnCancellation {
                synchronized(wsLock) {
                    if (activeReq === pending) activeReq = null
                    if (sharedWs === existing) {
                        sharedWs = null
                        sharedWsReady = false
                    }
                }
                existing.cancel()
            }
            return@suspendCancellableCoroutine
        }
        if (!forceFresh) {
            pending.completeErr(SpeechError("Edge TTS reused socket unavailable"))
            return@suspendCancellableCoroutine
        }

        val connId = randomHexId()
        val gec = EdgeTtsDrm.generateSecMsGecV2()
        val url = "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1" +
            "?TrustedClientToken=${EdgeTtsDrm.TRUSTED_CLIENT_TOKEN}" +
            "&ConnectionId=$connId" +
            "&Sec-MS-GEC=$gec" +
            "&Sec-MS-GEC-Version=${EdgeTtsDrm.SEC_MS_GEC_VERSION}"

        val req = Request.Builder()
            .url(url)
            .header("Pragma", "no-cache")
            .header("Cache-Control", "no-cache")
            .header("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
            .header(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/${EdgeTtsDrm.CHROMIUM_MAJOR_VERSION}.0.0.0 " +
                    "Safari/537.36 Edg/${EdgeTtsDrm.CHROMIUM_MAJOR_VERSION}.0.0.0",
            )
            .header("Accept-Encoding", "gzip, deflate, br, zstd")
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Cookie", "muid=${EdgeTtsDrm.generateMuid()};")
            .build()

        val ws = synchronized(wsLock) {
            activeReq = pending
            val created = client.newWebSocket(
                req,
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        val openDate = jsDateString()
                        val cfgMsg = "X-Timestamp:$openDate\r\n" +
                            "Content-Type:application/json; charset=utf-8\r\n" +
                            "Path:speech.config\r\n\r\n" +
                            "{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":{" +
                            "\"sentenceBoundaryEnabled\":\"false\",\"wordBoundaryEnabled\":\"false\"}," +
                            "\"outputFormat\":\"$OUTPUT_FORMAT\"}}}}\r\n"
                        val toSend = synchronized(wsLock) {
                            if (sharedWs === webSocket) {
                                sharedWsReady = true
                                sharedWsLastUsedAt = System.currentTimeMillis()
                            }
                            activeReq?.takeIf { !it.settled.get() && it.reqId == pending.reqId }
                        }
                        if (!webSocket.send(cfgMsg)) {
                            clearSocketAndFail(webSocket, pending, SpeechError("Edge TTS failed to send config"))
                            return
                        }
                        if (toSend != null && !webSocket.send(ssmlMsg)) {
                            clearSocketAndFail(webSocket, toSend, SpeechError("Edge TTS failed to send SSML"))
                        }
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (text.contains("Path:turn.end", ignoreCase = true)) {
                            val finished = synchronized(wsLock) {
                                val cur = activeReq ?: return@synchronized null
                                if (text.contains("X-RequestId:", ignoreCase = true) &&
                                    !text.contains(cur.reqId, ignoreCase = true)
                                ) {
                                    return@synchronized null
                                }
                                activeReq = null
                                if (sharedWs === webSocket) sharedWsLastUsedAt = System.currentTimeMillis()
                                cur
                            } ?: return
                            val out = synchronized(finished.audioOut) { finished.audioOut.toByteArray() }
                            val doneMs = System.currentTimeMillis() - finished.startedAtMs
                            val firstMs = if (finished.firstAudioAtMs > 0L) {
                                finished.firstAudioAtMs - finished.startedAtMs
                            } else -1L
                            lastStats = "reused=${if (finished.reused) 1 else 0} first=${firstMs}ms net=${doneMs}ms"
                            finished.completeOk(out)
                        }
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        val arr = bytes.toByteArray()
                        if (arr.size < 2) return
                        val headerLen = ((arr[0].toInt() and 0xFF) shl 8) or (arr[1].toInt() and 0xFF)
                        val bodyStart = 2 + headerLen
                        if (bodyStart > arr.size) return
                        val header = String(arr, 2, headerLen, Charsets.UTF_8)
                        if (!header.contains("Path:audio", ignoreCase = true) || bodyStart >= arr.size) return
                        val target = synchronized(wsLock) {
                            val cur = activeReq ?: return@synchronized null
                            if (header.contains("X-RequestId:", ignoreCase = true) &&
                                !header.contains(cur.reqId, ignoreCase = true)
                            ) {
                                return@synchronized null
                            }
                            cur
                        } ?: return
                        if (target.firstAudioAtMs == 0L) target.firstAudioAtMs = System.currentTimeMillis()
                        synchronized(target.audioOut) {
                            target.audioOut.write(arr, bodyStart, arr.size - bodyStart)
                        }
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        val cur = synchronized(wsLock) {
                            val pendingNow = if (sharedWs === webSocket) activeReq.also { activeReq = null } else null
                            if (sharedWs === webSocket) {
                                sharedWs = null
                                sharedWsReady = false
                            }
                            pendingNow
                        }
                        webSocket.close(1000, null)
                        if (cur != null) {
                            val out = synchronized(cur.audioOut) { cur.audioOut.toByteArray() }
                            if (out.isNotEmpty()) cur.completeOk(out)
                            else cur.completeErr(SpeechError("Edge TTS closed ($code $reason)"))
                        }
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        val cur = synchronized(wsLock) {
                            val pendingNow = if (sharedWs === webSocket) activeReq.also { activeReq = null } else null
                            if (sharedWs === webSocket) {
                                sharedWs = null
                                sharedWsReady = false
                            }
                            pendingNow
                        }
                        if (cur != null) {
                            val out = synchronized(cur.audioOut) { cur.audioOut.toByteArray() }
                            if (out.isNotEmpty()) cur.completeOk(out)
                            else cur.completeErr(SpeechError("Edge TTS closed ($code $reason)"))
                        }
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        val cur = synchronized(wsLock) {
                            val pendingNow = if (sharedWs === webSocket) activeReq.also { activeReq = null } else null
                            if (sharedWs === webSocket) {
                                sharedWs = null
                                sharedWsReady = false
                            }
                            pendingNow
                        }
                        if (cur == null) return
                        val out = synchronized(cur.audioOut) { cur.audioOut.toByteArray() }
                        if (out.isNotEmpty() && response == null) {
                            cur.completeOk(out)
                            return
                        }
                        if (response?.code == 403) {
                            cur.completeErr(EdgeHttp403Exception(response.header("Date")))
                        } else {
                            val detail = response?.let { "HTTP ${it.code}" } ?: (t.message ?: t.javaClass.simpleName)
                            cur.completeErr(SpeechError("Edge TTS failed: $detail"))
                        }
                    }
                },
            )
            sharedWs = created
            sharedWsReady = false
            created
        }
        cont.invokeOnCancellation {
            synchronized(wsLock) {
                if (activeReq === pending) activeReq = null
                if (sharedWs === ws) {
                    sharedWs = null
                    sharedWsReady = false
                }
            }
            ws.cancel()
        }
    }

    suspend fun synthesize(
        text: String,
        voice: String = DEFAULT_EDGE_KOREAN_VOICE,
        speed: Float = 1.0f,
        pitch: Float = 1.0f,
    ): SpeechPcm {
        val mp3 = synthesizeMp3(text, voice, speed, pitch)
        val netPart = lastStats
        val decT0 = System.currentTimeMillis()
        val (pcm, rawMs, trimMs) = withContext(Dispatchers.Default) { decodeMp3ToPcmWithStats(mp3) }
        val decMs = System.currentTimeMillis() - decT0
        lastStats = "$netPart dec=${decMs}ms raw=${rawMs}ms trim=${trimMs}ms"
        return pcm
    }

    suspend fun preview(
        voice: String = DEFAULT_EDGE_KOREAN_VOICE,
        text: String = KOREAN_PREVIEW_SAMPLE,
        speed: Float = 1.0f,
        pitch: Float = 1.0f,
    ) {
        playAloud(synthesize(text, voice, speed, pitch))
    }

    private fun trimSilence(samples: ShortArray, rate: Int): ShortArray {
        if (samples.size < rate / 10) return samples
        var first = -1
        var last = -1
        for (i in samples.indices) {
            if (kotlin.math.abs(samples[i].toInt()) >= SILENCE_THRESHOLD) {
                if (first < 0) first = i
                last = i
            }
        }
        if (first < 0 || last < first) return samples
        val padHead = (rate * 30) / 1000
        val padTail = (rate * 80) / 1000
        val start = (first - padHead).coerceAtLeast(0)
        val end = (last + padTail + 1).coerceAtMost(samples.size)
        return if (start == 0 && end == samples.size) samples else samples.copyOfRange(start, end)
    }

    private fun decodeMp3ToPcmWithStats(mp3Bytes: ByteArray): Triple<SpeechPcm, Long, Long> {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            val source = object : MediaDataSource() {
                override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                    if (position >= mp3Bytes.size) return -1
                    val avail = (mp3Bytes.size - position).toInt()
                    val n = minOf(size, avail)
                    System.arraycopy(mp3Bytes, position.toInt(), buffer, offset, n)
                    return n
                }
                override fun getSize(): Long = mp3Bytes.size.toLong()
                override fun close() = Unit
            }
            extractor.setDataSource(source)
            var trackIdx = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    trackIdx = i
                    trackFormat = fmt
                    break
                }
            }
            val format = trackFormat ?: throw SpeechError("Edge TTS MP3 has no audio track")
            val mime = format.getString(MediaFormat.KEY_MIME) ?: throw SpeechError("Edge TTS MP3 missing mime")
            extractor.selectTrack(trackIdx)

            var sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 24_000
            var channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1) else 1

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val chunks = ArrayList<ShortArray>()
            var totalSamples = 0
            var inputDone = false
            var outputDone = false
            val info = MediaCodec.BufferInfo()
            var emptyLoops = 0

            while (!outputDone && emptyLoops < 500) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(5_000)
                    if (inIdx >= 0) {
                        val inBuf = checkNotNull(codec.getInputBuffer(inIdx))
                        inBuf.clear()
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime.coerceAtLeast(0L), 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    outIdx >= 0 -> {
                        emptyLoops = 0
                        val outBuf = checkNotNull(codec.getOutputBuffer(outIdx))
                        if (info.size > 0) {
                            val raw = ByteArray(info.size)
                            outBuf.position(info.offset)
                            outBuf.get(raw)
                            val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
                            val frames = raw.size / (2 * channels)
                            if (frames > 0) {
                                val mono = ShortArray(frames)
                                if (channels == 1) {
                                    bb.asShortBuffer().get(mono)
                                } else {
                                    for (f in 0 until frames) {
                                        var sum = 0
                                        for (ch in 0 until channels) sum += bb.getShort((f * channels + ch) * 2)
                                        mono[f] = (sum / channels).toShort()
                                    }
                                }
                                chunks.add(mono)
                                totalSamples += frames
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            outputDone = true
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = codec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                        }
                    }
                    else -> {
                        emptyLoops++
                    }
                }
            }

            if (totalSamples <= 0) throw SpeechError("Edge TTS decoded empty PCM")
            val merged = ShortArray(totalSamples)
            var pos = 0
            for (c in chunks) {
                c.copyInto(merged, pos)
                pos += c.size
            }
            val rawMs = merged.size * 1000L / sampleRate.coerceAtLeast(1)
            val trimmed = trimSilence(merged, sampleRate)
            val trimMs = trimmed.size * 1000L / sampleRate.coerceAtLeast(1)
            return Triple(SpeechPcm(trimmed, sampleRate), rawMs, trimMs)
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }
}
