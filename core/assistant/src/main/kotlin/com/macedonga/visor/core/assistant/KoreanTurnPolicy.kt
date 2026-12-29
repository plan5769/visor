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
        "^(?:(?:헤이|하이|에이|오케이|이|일|해이)?\\s*(?:메타|매타|메따|메다|베타|네타)|(?:hey|hi|ok|okay)\\s+meta|hey|meta|[1-9][0-9]*\\s*m|헬멧\\s*타|헬메\\s*타|해임\\s*했다|혜미\\s*타|에메\\s*타|에미터|헤이\\s*미터|매매\\s*타(?:\\s*베타)?|해\\s*미\\s*타|헤\\s*미\\s*타|해\\s*메\\s*타|헤\\s*메\\s*타|해\\s*미\\s*따|헤\\s*미\\s*따|해\\s*이\\s*타|헤\\s*이\\s*타|애\\s*미\\s*타|에\\s*미\\s*타|헤\\s*비\\s*타|해\\s*비\\s*타|헤비\\s*메탈)[.?!,~]*$",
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
    private val PHOTO_WORD = Regex("""(찍어|찍고|촬영\s*(?:해|해서|하고)|사진\s*(?:찍|촬영|으로)|눈앞|앞에|보이는\s*(?:거|것|화면)|화면\s*(?:속|에\s*(?:보이|나오|있)))""")
    private val NON_VISUAL_META = Regex(
        """(?:찍지\s*(?:마|말)|사진\s*(?:말고|없이|빼고|안\s*찍|해상도|화질|용량|크기|설정|기능|모드|비율|저장\s*(?:했|됐|되|돼|법|방법))|(?:저장|메모)\s*(?:했니|했어|했냐|한\s*거야|됐니|됐어|할\s*수\s*있|하지\s*마|하지\s*말|하는\s*법))""",
        RegexOption.IGNORE_CASE,
    )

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
        if (t.isEmpty() || NON_VISUAL_META.containsMatchIn(t)) return false
        return PHOTO_WORD.containsMatchIn(t) && VISUAL_LOOK_INTENT.containsMatchIn(t)
    }

    private val FIRST_CLAUSE_CONNECTIVE = Regex(
        """(?:지만|는데|니까|이라서|라서|이라|아서|어서|해서|면서|며|거든|거나|므로|고),?\s+"""
    )
    private val FIRST_CLAUSE_PARTICLE = Regex(
        """(?:에서는|에는|에서|으로|은|는),?\s+"""
    )

    fun splitFirstClause(sentence: String, minFirst: Int = 14, maxFirst: Int = 48): List<String> {
        if (sentence.length <= 26) return listOf(sentence)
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

    private val LOCAL_CONJUNCTIVE_SPLIT = Regex(
        """(?:지만|는데|니까|이라서|라서|아서|어서|해서|면서|며|으며|했고|됐고|밝혔고|전했고|말했고|나타났고|있고|없고|이고|고),?\s+"""
    )
    private val LOCAL_PHRASE_SPLIT = Regex(
        """(?:에서는|에는|에서|으로|에\s*따르면|와\s*관련해|과\s*관련해|위해|통해|고려해),?\s+"""
    )
    private val LIST_ITEM_START = Regex(
        """^(?:[-*•]\s+|\(?\d{1,2}[.)]\s+|(?:첫째|둘째|셋째|넷째|다섯째|첫\s*번째|두\s*번째|세\s*번째|네\s*번째)[,\s])"""
    )

    fun isSentenceDot(s: CharSequence, i: Int, segmentStart: Int = 0): Boolean {
        if (i <= segmentStart || i >= s.length || s[i] != '.') return false
        val prev = s[i - 1]
        val next = if (i + 1 < s.length) s[i + 1] else '\u0000'
        if (prev == '.' || next == '.') return next != '.' && (next == '\u0000' || next.isWhitespace())
        if (prev.isDigit() && next.isDigit()) return false
        if ((prev in 'a'..'z' || prev in 'A'..'Z') && (next in 'a'..'z' || next in 'A'..'Z')) return false
        if (prev in 'A'..'Z' && (i - 1 == segmentStart || !s[i - 2].isLetter())) return false
        if (prev.isDigit()) {
            var dStart = i - 1
            while (dStart > segmentStart && s[dStart - 1].isDigit()) dStart--
            val digitLen = i - dStart
            var lineStart = dStart
            while (lineStart > segmentStart && s[lineStart - 1] != '\n') lineStart--
            val prefixOnly = (lineStart until dStart).all { s[it] in " \t-*•([" }
            if (prefixOnly && digitLen <= 3) return false
            if (digitLen in 1..2 && dStart > segmentStart && s[dStart - 1] in " \t([-" && (next == '\u0000' || next.isWhitespace())) {
                return false
            }
            var nxIdx = i + 1
            while (nxIdx < s.length && (s[nxIdx] == ' ' || s[nxIdx] == '\t')) nxIdx++
            if (digitLen <= 4 && nxIdx < s.length && s[nxIdx].isDigit()) return false
        }
        return i - segmentStart >= 2
    }

    fun findSentenceEnd(s: String, startFrom: Int = 0, streaming: Boolean = false): Int {
        var segStart = startFrom.coerceAtLeast(0)
        while (segStart < s.length && s[segStart].isWhitespace()) segStart++
        if (segStart >= s.length) return -1
        var seenContent = 0
        for (i in segStart until s.length) {
            val ch = s[i]
            if (!ch.isWhitespace()) seenContent++
            val hit = when {
                ch == '\n' -> seenContent >= 2
                ch == '。' || ch == '？' || ch == '！' || ch == '?' || ch == '!' -> seenContent >= 3
                ch == '.' -> seenContent >= 3 && isSentenceDot(s, i, segStart)
                else -> false
            }
            if (hit) {
                if (streaming && ch == '.' && i + 1 == s.length) {
                    val p = s[i - 1]
                    if (p.isDigit() || p in 'a'..'z' || p in 'A'..'Z') return -1
                }
                var end = i + 1
                while (end < s.length && s[end] in "\"')]}”’") end++
                while (end < s.length && s[end].isWhitespace()) end++
                return end
            }
        }
        return -1
    }

    fun splitSentencesPreservingNumbering(text: String): List<String> {
        val out = ArrayList<String>()
        var pos = 0
        while (pos < text.length) {
            val end = findSentenceEnd(text, pos, streaming = false)
            if (end <= pos) {
                val rem = text.substring(pos).trim()
                if (rem.isNotEmpty()) out += rem
                break
            }
            val seg = text.substring(pos, end).trim()
            if (seg.isNotEmpty()) out += seg
            pos = end
        }
        return out
    }

    fun findLocalClauseCut(s: String, minCut: Int = 20, maxCut: Int = 50, minRest: Int = 10): Int {
        if (s.length < minCut + minRest) return -1
        val upper = minOf(maxCut, s.length - minRest)
        if (upper < minCut) return -1
        val target = ((minCut + upper) / 2).coerceIn(minCut, upper)
        var bestCut = -1
        var bestDist = Int.MAX_VALUE
        for (m in CLAUSE_PUNCT.findAll(s)) {
            val cut = m.range.last + 1
            if (cut in minCut..upper && s.length - cut >= minRest) {
                val d = kotlin.math.abs(cut - target)
                if (d < bestDist) { bestDist = d; bestCut = cut }
            }
        }
        if (bestCut > 0) return bestCut
        for (rx in listOf(LOCAL_CONJUNCTIVE_SPLIT, LOCAL_PHRASE_SPLIT)) {
            for (m in rx.findAll(s)) {
                val cut = m.range.last + 1
                if (cut in minCut..upper && s.length - cut >= minRest) {
                    val d = kotlin.math.abs(cut - target)
                    if (d < bestDist) { bestDist = d; bestCut = cut }
                }
            }
            if (bestCut > 0) return bestCut
        }
        if (s.length >= maxCut + 14) {
            val wsUpper = minOf(maxCut, s.length - 14)
            if (wsUpper >= minCut) {
                val sp = s.lastIndexOf(' ', startIndex = wsUpper)
                if (sp >= minCut) return sp + 1
            }
        }
        return -1
    }

    fun splitLocalLongSentence(sentence: String, maxLen: Int = 48): List<String> {
        val out = ArrayList<String>()
        var rem = sentence.trim()
        val hardTrigger = maxOf(maxLen + 4, 52)
        while (rem.length > hardTrigger) {
            val cut = findLocalClauseCut(rem, minCut = 20, maxCut = maxLen.coerceAtLeast(42), minRest = 10)
            if (cut <= 0 || cut >= rem.length) break
            val head = rem.substring(0, cut).trim()
            if (head.isNotEmpty()) out += head
            rem = rem.substring(cut).trim()
        }
        if (rem.isNotEmpty()) out += rem
        return out
    }

    fun splitSpeechChunks(text: String, maxLen: Int = 90, splitFirst: Boolean = true): List<String> {
        val clean = text.trim()
        if (clean.isEmpty()) return emptyList()
        if (!splitFirst && clean.length <= maxOf(maxLen + 4, 52)) return listOf(clean)
        val rawParts = splitSentencesPreservingNumbering(clean)
        if (!splitFirst) {
            val expanded = ArrayList<String>()
            for (p in rawParts) expanded.addAll(splitLocalLongSentence(p, maxLen))
            if (expanded.size <= 1) return expanded
            val out = ArrayList<String>()
            val buf = StringBuilder()
            for (part in expanded) {
                val startsNewItem = LIST_ITEM_START.containsMatchIn(part)
                if (buf.isEmpty()) {
                    buf.append(part)
                } else if (out.isEmpty() && buf.length < 20 && buf.length + 1 + part.length <= maxOf(maxLen + 6, 54)) {
                    // Cushion a short opening intro ("오늘의 주요 뉴스입니다.") with the first headline/clause.
                    buf.append(' ').append(part)
                } else if (!startsNewItem && buf.length + 1 + part.length <= maxLen) {
                    buf.append(' ').append(part)
                } else {
                    out += buf.toString()
                    buf.clear()
                    buf.append(part)
                }
            }
            if (buf.isNotEmpty()) out += buf.toString()
            return out
        }
        val parts = if (rawParts.isNotEmpty() && rawParts[0].length > 26) {
            splitFirstClause(rawParts[0], minFirst = 12, maxFirst = 36) + rawParts.drop(1)
        } else {
            rawParts
        }
        if (parts.size <= 1) return listOf(clean)
        val out = ArrayList<String>()
        val buf = StringBuilder()
        var firstFlushed = false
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
