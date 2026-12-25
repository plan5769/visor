package com.macedonga.visor.core.assistant

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
