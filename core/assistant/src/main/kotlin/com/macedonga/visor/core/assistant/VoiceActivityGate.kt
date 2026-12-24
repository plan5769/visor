package com.macedonga.visor.core.assistant

import kotlin.math.abs

/**
 * Lightweight 16kHz PCM voice activity gate using adaptive noise floor + peak + ZCR + hangover.
 * Tuned for low-amplitude smart-glasses microphones (speech peaks as low as ~180..470) with optional AGC boost.
 */
internal class VoiceActivityGate(
    private val sampleRate: Int = 16_000,
    private val hangoverMs: Long = 550L,
) {
    @Volatile private var noiseFloorAbs: Int = 45
    @Volatile private var noiseFloorPeak: Int = 120
    @Volatile private var lastSpeechMs: Long = 0L
    @Volatile private var speechStreakFrames: Int = 0
    @Volatile private var smoothedGain: Float = 1.0f
    @Volatile var lastPeakAbs: Int = 0
        private set

    fun reset() {
        noiseFloorAbs = 45
        noiseFloorPeak = 120
        lastSpeechMs = 0L
        speechStreakFrames = 0
        smoothedGain = 1.0f
        lastPeakAbs = 0
    }

    fun onPcmFrame(samples: ShortArray, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (samples.isEmpty()) return false
        var sumAbs = 0L
        var peakAbs = 0
        var zeroCrossings = 0
        var prev = samples[0].toInt()
        for (i in samples.indices) {
            val cur = samples[i].toInt()
            val av = abs(cur)
            sumAbs += av
            if (av > peakAbs) peakAbs = av
            if ((prev >= 0 && cur < 0) || (prev < 0 && cur >= 0)) zeroCrossings++
            prev = cur
        }
        lastPeakAbs = peakAbs
        val avgAbs = (sumAbs / samples.size).toInt()
        val zcr = zeroCrossings.toFloat() / samples.size.toFloat()
        val avgThreshold = maxOf(62, (noiseFloorAbs * 5) / 2)
        val peakThreshold = maxOf(170, (noiseFloorPeak * 9) / 4)
        // Human speech typically sits in ZCR 0.008..0.44; quiet glasses mics often trigger peak before avg.
        val energyHit = avgAbs >= avgThreshold || (peakAbs >= peakThreshold && avgAbs >= maxOf(38, (noiseFloorAbs * 3) / 2))
        val speechLike = energyHit && zcr in 0.008f..0.45f
        if (speechLike) {
            speechStreakFrames++
            if (speechStreakFrames >= 2 || avgAbs >= avgThreshold * 2 || peakAbs >= peakThreshold * 2) {
                lastSpeechMs = nowMs
            }
        } else {
            speechStreakFrames = 0
            noiseFloorAbs = ((noiseFloorAbs * 15 + avgAbs) / 16).coerceIn(18, 600)
            noiseFloorPeak = ((noiseFloorPeak * 15 + peakAbs) / 16).coerceIn(60, 1_800)
        }
        return speechLike
    }

    fun isSpeechActive(nowMs: Long = System.currentTimeMillis(), afterMs: Long = 0L): Boolean =
        lastSpeechMs > afterMs && (nowMs - lastSpeechMs) in 0..hangoverMs

    /** Gentle software AGC for very quiet glasses mics (peak 170..1800) without amplifying pure silence. */
    fun boostIfQuiet(samples: ShortArray, activeSpeech: Boolean): ShortArray {
        if (samples.isEmpty()) return samples
        val peak = lastPeakAbs
        val targetGain = when {
            !activeSpeech || peak < 140 -> 1.0f
            peak >= 4_500 -> 1.0f
            else -> (5_500f / peak.toFloat()).coerceIn(1.0f, 5.5f)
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
