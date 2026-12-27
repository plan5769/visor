package com.macedonga.visor.core.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KoreanTurnPolicyTest {
    @Test
    fun classifiesKoreanEndpointingTiers() {
        assertEquals(TurnCompleteness.MISHEARD_WAKE, KoreanTurnPolicy.classify("1m", true))
        assertEquals(TurnCompleteness.COMPLETE, KoreanTurnPolicy.classify("오늘 서울 날씨 알려줘"))
        assertEquals(TurnCompleteness.INCOMPLETE, KoreanTurnPolicy.classify("그러면 그래픽카드 특성 중 하나"))
        assertEquals(TurnCompleteness.AMBIGUOUS, KoreanTurnPolicy.classify("ai 분석툴"))
    }

    @Test
    fun mergesContinuationAndDropsMisheardWake() {
        assertEquals("애슐리퀸즈 점심 가격이 어떻게 돼", KoreanTurnPolicy.mergeContinuation("1m", "애슐리퀸즈 점심 가격이 어떻게 돼"))
        assertEquals("ai 분석툴 내용 정리해서 넣어줘", KoreanTurnPolicy.mergeContinuation("ai 분석툴", "내용 정리해서 넣어줘"))
    }

    @Test
    fun detectsVisualPhotoDescriptionRequests() {
        assertTrue(KoreanTurnPolicy.isKoreanVisualRequest("사진 찍어서 보이는 거 표현해 줘"))
        assertFalse(KoreanTurnPolicy.isKoreanVisualRequest("사진 찍어 줘"))
    }

    @Test
    fun splitsLongFirstClauseAsymmetrically() {
        val chunks = KoreanTurnPolicy.splitSpeechChunks(
            "그래픽카드는 화면을 출력하는 핵심 부품이라 펀스크립트 자동 생성 작업에는 영향이 크지 않지만, 대용량 영상 처리나 AI 분석 툴을 돌릴 때는 성능이 좋을수록 작업 속도가 빨라져요."
        )
        assertTrue(chunks.size >= 2)
        assertTrue(chunks[0].length <= 50)
    }

    @Test
    fun splitsThirtyCharSingleClauseForFasterTtfa() {
        val chunks = KoreanTurnPolicy.splitSpeechChunks(
            "신촌 오모리찌개는 오래전에 없어졌고 지금은 운영하지 않아요.",
            maxLen = 40,
            splitFirst = true,
        )
        assertEquals(2, chunks.size)
        assertEquals("신촌 오모리찌개는 오래전에 없어졌고", chunks[0])
        assertEquals("지금은 운영하지 않아요.", chunks[1])
    }
}
