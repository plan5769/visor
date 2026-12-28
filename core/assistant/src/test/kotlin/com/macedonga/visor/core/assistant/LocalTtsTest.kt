package com.macedonga.visor.core.assistant

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalTtsTest {
    @Test
    fun catalogContainsVerifiedKoreanPacks() {
        val ids = LocalTtsCatalog.packs.map { it.id }
        assertEquals(
            listOf("supertonic-3-int8", "supertonic-2-int8", "vits-mimic3-ko-kss"),
            ids,
        )
    }

    @Test
    fun safeExtractRelativePathStripsRootAndRejectsTraversal() {
        assertEquals(
            "tts.json",
            safeExtractRelativePath("sherpa-onnx-supertonic-3-tts-int8-2026-05-11/tts.json"),
        )
        assertEquals(
            "espeak-ng-data/phondata",
            safeExtractRelativePath("./vits-mimic3-ko_KO-kss_low/espeak-ng-data/phondata"),
        )
        assertNull(safeExtractRelativePath("root/"))
        assertNull(safeExtractRelativePath("root/../escape.onnx"))
        assertNull(safeExtractRelativePath("../escape.onnx"))
    }

    @Test
    fun floatToPcm16ClampsRange() {
        val pcm = floatToPcm16(floatArrayOf(-1.5f, -1.0f, 0.0f, 1.0f, 2.0f))
        assertArrayEquals(shortArrayOf(-32767, -32767, 0, 32767, 32767), pcm)
    }

    @Test
    fun parseLocalSpeakerIdBoundsValues() {
        assertEquals(0, parseLocalSpeakerId("", 10))
        assertEquals(0, parseLocalSpeakerId("abc", 10))
        assertEquals(0, parseLocalSpeakerId("-3", 10))
        assertEquals(9, parseLocalSpeakerId("99", 10))
        assertEquals(4, parseLocalSpeakerId("4", 10))
        assertEquals(0, parseLocalSpeakerId("5", 1))
    }

    @Test
    fun voiceLabelsMatchArchitecture() {
        val supertonic = LocalTtsCatalog.find("supertonic-3-int8")!!
        val mimic3 = LocalTtsCatalog.find("vits-mimic3-ko-kss")!!
        assertEquals("화자 1 (SID 0)", LocalTtsCatalog.voiceLabel(supertonic, "0"))
        assertEquals("화자 3 (SID 2)", LocalTtsCatalog.voiceLabel(supertonic, "2"))
        assertEquals("KSS 한국어 여성 (SID 0)", LocalTtsCatalog.voiceLabel(mimic3, "5"))
    }

    @Test
    fun supertonicDefaultStepsAtLeastFive() {
        for (id in listOf("supertonic-3-int8", "supertonic-2-int8")) {
            val pack = LocalTtsCatalog.find(id)!!
            assertTrue("$id defaultNumSteps must stay >= 5, got ${pack.defaultNumSteps}", pack.defaultNumSteps >= 5)
        }
    }

    @Test
    fun supertonicSentenceSplitPreservesPreviewAndNumberedHeadlines() {
        assertEquals(
            listOf(
                "안녕하세요.",
                "바이저 스마트 안경 한국어 음성 미리듣기입니다.",
                "지금 목소리가 자연스럽게 들리시나요?",
            ),
            splitSupertonicSentences("안녕하세요. 바이저 스마트 안경 한국어 음성 미리듣기입니다. 지금 목소리가 자연스럽게 들리시나요?"),
        )
        assertEquals(
            listOf("1. 첫 번째 안내입니다.", "2. 두 번째 안내입니다."),
            splitSupertonicSentences("1. 첫 번째 안내입니다. 2. 두 번째 안내입니다."),
        )
    }

    @Test
    fun joinSentenceFloatsAddsSilenceGapAndFadesBoundaries() {
        val a = FloatArray(1000) { 0.5f }
        val b = FloatArray(1000) { 0.5f }
        val joined = joinSentenceFloats(listOf(a, b), rate = 1000, gapMs = 100)
        assertEquals(2100, joined.size)
        assertEquals(0f, joined[0], 0.0001f)
        assertEquals(0.5f, joined[500], 0.0001f)
        assertEquals(0f, joined[999], 0.0001f)
        for (i in 1000 until 1100) assertEquals(0f, joined[i], 0.0001f)
        assertEquals(0f, joined[1100], 0.0001f)
        assertEquals(0.5f, joined[1600], 0.0001f)
        assertEquals(0f, joined[2099], 0.0001f)
    }
}
