package com.macedonga.visor.core.assistant

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CloudTtsTest {

    private fun samplesToBase64(samples: ShortArray): String {
        val b = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        samples.forEach { b.putShort(it) }
        return Base64.getEncoder().encodeToString(b.array())
    }

    private fun buildWav(samples: ShortArray, rate: Int, dataSizeOverride: Int? = null): ByteArray {
        val dataBytes = samples.size * 2
        val b = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray(Charsets.US_ASCII))
        b.putInt(36 + dataBytes)
        b.put("WAVE".toByteArray(Charsets.US_ASCII))
        b.put("fmt ".toByteArray(Charsets.US_ASCII))
        b.putInt(16)
        b.putShort(1)
        b.putShort(1)
        b.putInt(rate)
        b.putInt(rate * 2)
        b.putShort(2)
        b.putShort(16)
        b.put("data".toByteArray(Charsets.US_ASCII))
        b.putInt(dataSizeOverride ?: dataBytes)
        samples.forEach { b.putShort(it) }
        return b.array()
    }

    @Test
    fun isGeminiTts_detectsHostAndAvoidsCustomProxy() {
        assertTrue(isGeminiTts("https://generativelanguage.googleapis.com", "gemini-3.8-flash-lite-tts"))
        assertTrue(isGeminiTts("https://generativelanguage.googleapis.com/v1beta/openai/", "any"))
        assertTrue(isGeminiTts("", "gemini-3.8-flash-lite-tts"))
        assertFalse(isGeminiTts("https://my-oci.example.com/v1", "gemini-3.8-flash-lite-tts"))
        assertFalse(isGeminiTts("https://api.openai.com/v1", "tts-1"))
    }

    @Test
    fun geminiTtsUrl_normalizesSupportedBases() {
        val expected = "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.8-flash-lite-tts:generateContent"
        assertEquals(expected, geminiTtsUrl("", "gemini-3.8-flash-lite-tts"))
        assertEquals(expected, geminiTtsUrl("https://generativelanguage.googleapis.com", "gemini-3.8-flash-lite-tts"))
        assertEquals(expected, geminiTtsUrl("https://generativelanguage.googleapis.com/v1beta/", "models/gemini-3.8-flash-lite-tts"))
        assertEquals(expected, geminiTtsUrl("https://generativelanguage.googleapis.com/v1beta/openai", "gemini-3.8-flash-lite-tts"))
        assertEquals(expected, geminiTtsUrl("https://generativelanguage.googleapis.com/v1", "gemini-3.8-flash-lite-tts"))
    }

    @Test
    fun geminiTtsBody_buildsAudioRequestWithDefaultAndCustomVoice() {
        val def = geminiTtsBody("안녕하세요", "")
        assertEquals("Read the following text aloud:\n안녕하세요", def.getJSONArray("contents").getJSONObject(0).getJSONArray("parts").getJSONObject(0).getString("text"))
        val gen = def.getJSONObject("generationConfig")
        assertEquals("AUDIO", gen.getJSONArray("responseModalities").getString(0))
        assertEquals("Kore", gen.getJSONObject("speechConfig").getJSONObject("voiceConfig").getJSONObject("prebuiltVoiceConfig").getString("voiceName"))

        val custom = geminiTtsBody("테스트", "Puck")
        assertEquals(
            "Puck",
            custom.getJSONObject("generationConfig").getJSONObject("speechConfig").getJSONObject("voiceConfig").getJSONObject("prebuiltVoiceConfig").getString("voiceName"),
        )
    }

    @Test
    fun parseGeminiTtsAudio_decodesRawPcmAndExtractsRate() {
        val expected = shortArrayOf(0, 1000, -1000, 32767)
        val json = """
            {"candidates":[{"content":{"parts":[{"inlineData":{"mimeType":"audio/L16;codec=pcm;rate=24000","data":"${samplesToBase64(expected)}"}}]}}]}
        """.trimIndent()
        val pcm = parseGeminiTtsAudio(json)
        assertEquals(24_000, pcm.rate)
        assertArrayEquals(expected, pcm.samples)
    }

    @Test
    fun parseGeminiTtsAudio_concatenatesMultipleChunksAndSnakeCase() {
        val a = shortArrayOf(10, -20)
        val b = shortArrayOf(30, -40)
        val json = """
            {"candidates":[{"content":{"parts":[
              {"inline_data":{"mime_type":"audio/pcm;rate=16000","data":"${samplesToBase64(a)}"}},
              {"inline_data":{"mime_type":"audio/pcm;rate=16000","data":"${samplesToBase64(b)}"}}
            ]}}]}
        """.trimIndent()
        val pcm = parseGeminiTtsAudio(json)
        assertEquals(16_000, pcm.rate)
        assertArrayEquals(shortArrayOf(10, -20, 30, -40), pcm.samples)
    }

    @Test
    fun parseGeminiTtsAudio_decodesWavPayload() {
        val expected = shortArrayOf(500, -500, 1200)
        val wavB64 = Base64.getEncoder().encodeToString(buildWav(expected, 22_050))
        val json = """
            {"candidates":[{"content":{"parts":[{"inlineData":{"mimeType":"audio/wav","data":"$wavB64"}}]}}]}
        """.trimIndent()
        val pcm = parseGeminiTtsAudio(json)
        assertEquals(22_050, pcm.rate)
        assertArrayEquals(expected, pcm.samples)
    }

    @Test
    fun parseGeminiTtsAudio_throwsSpeechErrorOnApiErrorOrMissingAudio() {
        try {
            parseGeminiTtsAudio("""{"error":{"message":"API key not valid."}}""")
            fail("Expected SpeechError")
        } catch (e: SpeechError) {
            assertEquals("API key not valid.", e.message)
        }

        try {
            parseGeminiTtsAudio("""{"candidates":[{"content":{"parts":[{"text":"hi"}]},"finishReason":"STOP"}]}""")
            fail("Expected SpeechError")
        } catch (e: SpeechError) {
            assertTrue(e.message.orEmpty().contains("STOP"))
        }
    }

    @Test
    fun parseWav_handlesUnsetDataSizeForPlatformTts() {
        val expected = shortArrayOf(123, -456)
        val zeroSize = parseWav(buildWav(expected, 16_000, dataSizeOverride = 0))
        assertEquals(16_000, zeroSize.rate)
        assertArrayEquals(expected, zeroSize.samples)

        val unknownSize = parseWav(buildWav(expected, 16_000, dataSizeOverride = -1))
        assertEquals(16_000, unknownSize.rate)
        assertArrayEquals(expected, unknownSize.samples)
    }
}
