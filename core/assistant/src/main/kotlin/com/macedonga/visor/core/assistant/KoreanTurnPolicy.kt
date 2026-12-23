package com.macedonga.visor.core.assistant

/** Korean turn-taking completeness tier for adaptive endpointing. */
internal enum class TurnCompleteness(val silenceMs: Long) {
    MISHEARD_WAKE(2_600L),
    COMPLETE(220L),
    AMBIGUOUS(750L),
    INCOMPLETE(1_600L),
}

/**
 * Centralized Korean VUI policy:
 * 1) 3-tier morphological endpointing (fast commit on complete endings, extended wait on incomplete fragments)
 * 2) Speculative continuation merge
 * 3) Asymmetric prosodic TTS chunking (short first clause for low TTFA, full sentences after)
 * 4) Visual-intent detection ("사진 찍어 보이는 거 표현해줘" -> look_at_view)
 */
internal object KoreanTurnPolicy {
    private val MISHEARD_WAKE = Regex(
        "^(?:(?:헤이|하이|에이|오케이|이|일|해이)?\\s*(?:메타|매타|메따|메다|베타|네타)|(?:hey|hi|ok|okay)\\s+meta|hey|meta|[12]\\s*m)[.?!,~]*$",
        RegexOption.IGNORE_CASE,
    )

    private val INCOMPLETE_END = Regex(
        """((?:그리고|근데|그런데|그래서|그러면|그러니까|저기|잠깐|잠시만|대해|대해서|관해|관해서|중\s*하나|중에|에서|에게|한테|으로|부터|까지|[,…]+)$|(?:^|\s)(?:어|음|그|저)$|(?:은|는|이|가|을|를|와|과|고|며|지만|아서|어서|니까|면)$)"""
    )

    private val AMBIGUOUS_END = Regex(
        """(?:는데|는데요|거든|거든요|잖아|잖아요|긴|랑|이랑)$"""
    )

    private val COMPLETE_END = Regex(
        """(?:[.!?。？！]|습니다|습니까|세요|까요|군요|네요|어요|아요|해요|예요|이에요|돼요|줘요|봐요|죠|요|다|까|니|야|어|아|지|네|래|봐|줘|해|돼|와|가|나)$"""
    )

    private val SENTENCE_SPLIT = Regex("(?<=[.!?。？！])\\s+|\\n+")
    private val CLAUSE_PUNCT = Regex("[,;，、:]\\s+")
    private val CLAUSE_KO = Regex("(?<=(?:는데|지만|하며|하고|이라서|라서|여서|아서|어서|니까|거든))\\s+")

    private val VISUAL_LOOK_INTENT = Regex(
        """(보이는\s*거|보이는\s*것|앞에\s*뭐|이게\s*뭐|이거\s*뭐|표현해|설명해|묘사해|읽어\s*줘|읽어줘|알려\s*줘|알려줘|봐\s*줘|봐줘|확인해)""",
        RegexOption.IGNORE_CASE,
    )
    private val PHOTO_WORD = Regex("""(사진|카메라|찍어|촬영|화면|눈앞|앞에)""")

    fun isMisheardWake(text: String): Boolean = MISHEARD_WAKE.matches(text.trim())

    fun classify(text: String, isInitialSingleWord: Boolean = false): TurnCompleteness {
        val t = text.trim()
        if (t.isEmpty()) return TurnCompleteness.INCOMPLETE
        if (isMisheardWake(t)) return TurnCompleteness.MISHEARD_WAKE
        if (t.last().isDigit() || INCOMPLETE_END.containsMatchIn(t)) return TurnCompleteness.INCOMPLETE
        if (AMBIGUOUS_END.containsMatchIn(t)) return TurnCompleteness.AMBIGUOUS
        if (COMPLETE_END.containsMatchIn(t)) return TurnCompleteness.COMPLETE
        if (isInitialSingleWord || (t.length <= 10 && t.split(Regex("\\s+")).size <= 2)) {
            return TurnCompleteness.AMBIGUOUS
        }
        return TurnCompleteness.COMPLETE
    }

    fun mergeContinuation(previous: String, next: String): String {
        val prev = previous.trim()
        val cur = next.trim()
        if (prev.isEmpty()) return cur
        if (cur.isEmpty()) return prev
        if (isMisheardWake(prev)) return cur
        if (cur.startsWith(prev, ignoreCase = true)) return cur
        return "$prev $cur"
    }

    fun isKoreanVisualRequest(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        return PHOTO_WORD.containsMatchIn(t) && VISUAL_LOOK_INTENT.containsMatchIn(t)
    }

    private val FIRST_CLAUSE_CONNECTIVE = Regex(
        """(?:지만|는데|니까|이라서|라서|이라|아서|어서|해서|면서|며|거든|거나|므로|고),?\s+"""
    )
    private val FIRST_CLAUSE_PARTICLE = Regex(
        """(?:에서는|에는|에서|으로|은|는),?\s+"""
    )

    private val FIRST_CLAUSE_CONNECTIVE = Regex(
        """(?:지만|는데|니까|이라서|라서|이라|아서|어서|해서|면서|며|거든|거나|므로|고),?\s+"""
    )
    private val FIRST_CLAUSE_PARTICLE = Regex(
        """(?:에서는|에는|에서|으로|은|는),?\s+"""
    )

    fun splitFirstClause(sentence: String, minFirst: Int = 14, maxFirst: Int = 48): List<String> {
        if (sentence.length <= 36) return listOf(sentence)
        for (m in CLAUSE_PUNCT.findAll(sentence)) {
            val cut = m.range.first + 1
            val restStart = m.range.last + 1
            if (cut in minFirst..maxFirst && sentence.length - restStart >= 10) {
                return listOf(sentence.substring(0, cut).trim(), sentence.substring(restStart).trim())
            }
        }
        for (rx in listOf(FIRST_CLAUSE_CONNECTIVE, FIRST_CLAUSE_PARTICLE)) {
            for (m in rx.findAll(sentence)) {
                val first = sentence.substring(0, m.range.last + 1).trim()
                val rest = sentence.substring(m.range.last + 1).trim()
                if (first.length in minFirst..maxFirst && rest.length >= 12) {
                    return listOf(first, rest)
                }
            }
        }
        if (sentence.length > 50) {
            val spaceIdx = sentence.lastIndexOf(' ', startIndex = maxFirst.coerceAtMost(sentence.lastIndex))
            if (spaceIdx >= minFirst && sentence.length - (spaceIdx + 1) >= 12) {
                return listOf(sentence.substring(0, spaceIdx).trim(), sentence.substring(spaceIdx + 1).trim())
            }
        }
        return listOf(sentence)
    }

    fun splitSpeechChunks(text: String, maxLen: Int = 90, splitFirst: Boolean = true): List<String> {
        val clean = text.trim()
        if (clean.isEmpty()) return emptyList()
        if (!splitFirst && clean.length <= maxLen) return listOf(clean)
        val rawParts = clean.split(SENTENCE_SPLIT).map { it.trim() }.filter { it.isNotEmpty() }
        val parts = if (splitFirst && rawParts.isNotEmpty() && rawParts[0].length > 36) {
            splitFirstClause(rawParts[0]) + rawParts.drop(1)
        } else {
            rawParts
        }
        if (parts.size <= 1) return listOf(clean)
        val out = ArrayList<String>()
        val buf = StringBuilder()
        var firstFlushed = !splitFirst
        for (part in parts) {
            if (buf.isEmpty()) {
                buf.append(part)
            } else if (!firstFlushed && buf.length < 12) {
                buf.append(' ').append(part)
            } else if (firstFlushed && buf.length + 1 + part.length <= maxLen) {
                buf.append(' ').append(part)
            } else {
                out += buf.toString()
                firstFlushed = true
                buf.clear()
                buf.append(part)
            }
        }
        if (buf.isNotEmpty()) out += buf.toString()
        return out
    }
}
