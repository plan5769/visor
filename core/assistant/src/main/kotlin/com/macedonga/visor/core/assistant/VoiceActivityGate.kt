package com.macedonga.visor.core.assistant

import kotlin.math.PI
import kotlin.math.abs

/**
 * Lightweight 16kHz PCM voice activity gate using 2-pole ~100Hz HPF measurement + adaptive noise floor + ZCR + hangover.
 * Strips sub-100Hz road/engine rumble during VAD measurement so vehicle noise neither suppresses speech ZCR nor locks out quiet glasses mics.
 */
internal class VoiceActivityGate(
    private val sampleRate: Int = 16_000,
    private val hangoverMs: Long = 550L,
) {
    private val hpAlpha: Float = run {
        val rc = (1.0 / (2.0 * PI * 100.0)).toFloat()
        val dt = 1f / sampleRate.coerceAtLeast(8_000).toFloat()
        rc / (rc + dt)
    }
    @Volatile private var noiseFloorAbs: Int = 40
    @Volatile private var noiseFloorPeak: Int = 115
    @Volatile private var lastSpeechMs: Long = 0L
    @Volatile private var speechStreakFrames: Int = 0
    @Volatile private var smoothedGain: Float = 1.0f
    @Volatile private var hasHpState: Boolean = false
    @Volatile private var prevRaw: Int = 0
    @Volatile private var hpY1: Float = 0f
    @Volatile private var hpY2: Float = 0f
    @Volatile private var prevHpY1: Float = 0f
    @Volatile private var lastRawPeakAbs: Int = 0
    @Volatile var lastPeakAbs: Int = 0
        private set

    fun reset() {
        noiseFloorAbs = 40
        noiseFloorPeak = 115
        lastSpeechMs = 0L
        speechStreakFrames = 0
        smoothedGain = 1.0f
        hasHpState = false
        prevRaw = 0
        hpY1 = 0f
        hpY2 = 0f
        prevHpY1 = 0f
        lastRawPeakAbs = 0
        lastPeakAbs = 0
    }

    fun onPcmFrame(samples: ShortArray, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (samples.isEmpty()) return false
        if (!hasHpState) {
            prevRaw = samples[0].toInt()
            hpY1 = 0f
            hpY2 = 0f
            prevHpY1 = 0f
            hasHpState = true
        }
        val a = hpAlpha
        var x1 = prevRaw
        var y1 = hpY1
        var y2 = hpY2
        var py1 = prevHpY1
        var sumAbs = 0L
        var peakAbs = 0
        var rawPeak = 0
        var zeroCrossings = 0
        var prevFiltered = 0
        for (i in samples.indices) {
            val cur = samples[i].toInt()
            val rawAv = abs(cur)
            if (rawAv > rawPeak) rawPeak = rawAv
            y1 = a * (y1 + (cur - x1).toFloat())
            y2 = a * (y2 + y1 - py1)
            x1 = cur
            py1 = y1
            val fv = y2.toInt()
            val av = abs(fv)
            sumAbs += av
            if (av > peakAbs) peakAbs = av
            if (i > 0 && ((prevFiltered >= 0 && fv < 0) || (prevFiltered < 0 && fv >= 0))) zeroCrossings++
            prevFiltered = fv
        }
        prevRaw = x1
        hpY1 = y1
        hpY2 = y2
        prevHpY1 = py1
        lastRawPeakAbs = rawPeak
        lastPeakAbs = peakAbs
        val avgAbs = (sumAbs / samples.size).toInt()
        val zcr = zeroCrossings.toFloat() / samples.size.toFloat()
        val avgThreshold = maxOf(56, (noiseFloorAbs * 21) / 10)
        val peakThreshold = maxOf(160, noiseFloorPeak * 2)
        val energyHit = avgAbs >= avgThreshold || (peakAbs >= peakThreshold && avgAbs >= maxOf(34, (noiseFloorAbs * 14) / 10))
        val speechLike = energyHit && zcr in 0.006f..0.48f
        if (speechLike) {
            speechStreakFrames++
            val alreadyActive = lastSpeechMs > 0L && (nowMs - lastSpeechMs) in 0..hangoverMs
            if (alreadyActive || speechStreakFrames >= 2 || avgAbs >= (avgThreshold * 3) / 2 || peakAbs >= (peakThreshold * 3) / 2) {
                lastSpeechMs = nowMs
            }
        } else {
            speechStreakFrames = 0
            noiseFloorAbs = if (avgAbs > noiseFloorAbs) {
                val capped = minOf(avgAbs, noiseFloorAbs * 2 + 30)
                ((noiseFloorAbs * 31 + capped) / 32).coerceIn(18, 220)
            } else {
                ((noiseFloorAbs * 7 + avgAbs) / 8).coerceIn(18, 220)
            }
            noiseFloorPeak = if (peakAbs > noiseFloorPeak) {
                val capped = minOf(peakAbs, noiseFloorPeak * 2 + 80)
                ((noiseFloorPeak * 31 + capped) / 32).coerceIn(60, 680)
            } else {
                ((noiseFloorPeak * 7 + peakAbs) / 8).coerceIn(60, 680)
            }
        }
        return speechLike
    }

    fun isSpeechActive(nowMs: Long = System.currentTimeMillis(), afterMs: Long = 0L): Boolean =
        lastSpeechMs > afterMs && (nowMs - lastSpeechMs) in 0..hangoverMs

    /** Gentle software AGC for very quiet glasses mics (peak 140..1800) without clipping background rumble. */
    fun boostIfQuiet(samples: ShortArray, activeSpeech: Boolean): ShortArray {
        if (samples.isEmpty()) return samples
        val peak = lastPeakAbs
        val rawPeak = lastRawPeakAbs.coerceAtLeast(peak)
        val maxSafeGain = if (rawPeak > 0) (24_000f / rawPeak.toFloat()).coerceIn(1.0f, 5.5f) else 5.5f
        val targetGain = when {
            !activeSpeech || peak < 130 -> 1.0f
            peak >= 4_500 -> 1.0f
            else -> (5_500f / peak.toFloat()).coerceIn(1.0f, minOf(5.5f, maxSafeGain))
        }
        val alpha = if (targetGain > smoothedGain) 0.35f else 0.15f
        smoothedGain += (targetGain - smoothedGain) * alpha
        if (smoothedGain <= 1.08f) return samples
        val out = ShortArray(samples.size)
        val g = smoothedGain
        for (i in samples.indices) {
            out[i] = (samples[i] * g).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return out
    }
}
