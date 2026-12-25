package com.macedonga.visor.core.assistant

import org.junit.Assert.assertEquals
import org.junit.Test

class EdgeTtsTest {
    @Test
    fun secMsGecV2_matchesReferenceDrm() {
        assertEquals(
            "3EEFF77E97144F6D-38E8CADE588EF0368725CA950598F87AD81F31CA63E7FB612E1CF15FE7D72E62",
            EdgeTtsDrm.generateSecMsGecV2(1798215000L),
        )
        assertEquals(
            "0919602B5750900A-EC9DD394F23CB5635CF62A0E8E24136DCD32B26D10C543B10082E482D7516397",
            EdgeTtsDrm.generateSecMsGecV2(1700000123L),
        )
    }

    @Test
    fun ssmlFormatting_escapesAndFormatsProsody() {
        assertEquals("A &amp; &lt;B&gt;", EdgeTtsClient.escapeXml("A & <B>"))
        assertEquals("+0%", EdgeTtsClient.formatRate(1.0f))
        assertEquals("+20%", EdgeTtsClient.formatRate(1.2f))
        assertEquals("-15%", EdgeTtsClient.formatRate(0.85f))
        assertEquals("+0Hz", EdgeTtsClient.formatPitch(1.0f))
        assertEquals("-10Hz", EdgeTtsClient.formatPitch(0.90f))
    }
}
