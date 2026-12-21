package com.macedonga.visor.core.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MicChunkParserTest {
    @Test
    fun unpacksRaw66And67ByteOpusFrames() {
        val raw66 = ByteArray(66) { idx -> if (idx == 0) 0x78 else (idx and 0xFF).toByte() }
        val raw67 = ByteArray(67) { idx -> if (idx == 0) 0x78 else (idx and 0xFF).toByte() }

        val p66 = unpackMicChunk(raw66)
        val p67 = unpackMicChunk(raw67)

        assertNotNull(p66)
        assertNotNull(p67)
        assertEquals(1, p66!!.size)
        assertEquals(1, p67!!.size)
        assertTrue(p66.first().rawFallback)
        assertTrue(p67.first().rawFallback)
        assertEquals(66, p66.first().data.size)
        assertEquals(67, p67.first().data.size)
    }
}
