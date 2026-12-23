package com.macedonga.visor.core.assistant

import kotlin.math.abs

/**
 * Lightweight 16kHz PCM voice activity gate using adaptive noise floor + zero-crossing rate (ZCR) + hangover.
 * Distinguishes human speech from steady background noise without blocking startup.
 */
internal class VoiceActivityGate(
    private val sampleRate: Int = 16_000,
    private val hangoverMs: Long = 550L,
) {
    @Volatile private var noiseFloorAbs: Int = 120
    @Volatile private var lastSpeechMs: Long = 0L
    @Volatile private var speechStreakFrames: Int = 0

    fun reset() {
        noiseFloorAbs = 120
        lastSpeechMs = 0L
        speechStreakFrames = 0
    }

    fun onPcmFrame(samples: ShortArray, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (samples.isEmpty()) return false
        var sumAbs = 0L
        var zeroCrossings = 0
        var prev = samples[0].toInt()
        for (i in samples.indices) {
            val cur = samples[i].toInt()
            sumAbs += abs(cur)
            if ((prev >= 0 && cur < 0) || (prev < 0 && cur >= 0)) zeroCrossings++
            prev = cur
        }
        val avgAbs = (sumAbs / samples.size).toInt()
        val zcr = zeroCrossings.toFloat() / samples.size.toFloat()
        val threshold = maxOf(420, (noiseFloorAbs * 7) / 2)
        // Human speech typically has ZCR in 0.015..0.38; pure hiss/clicks sit outside this band.
        val speechLike = avgAbs >= threshold && zcr in 0.01f..0.42f
        if (speechLike) {
            speechStreakFrames++
            if (speechStreakFrames >= 2 || avgAbs >= threshold * 2) {
                lastSpeechMs = nowMs
            }
        } else {
            speechStreakFrames = 0
            noiseFloorAbs = ((noiseFloorAbs * 15 + avgAbs) / 16).coerceIn(40, 1_100)
        }
        return speechLike
    }

    fun isSpeechActive(nowMs: Long = System.currentTimeMillis(), afterMs: Long = 0L): Boolean =
        lastSpeechMs > afterMs && (nowMs - lastSpeechMs) in 0..hangoverMs
}
