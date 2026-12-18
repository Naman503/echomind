package app.echomind.brain

/**
 * Conversation summaries said plainly. A small model hedges about everything it read
 * ("It sounds like you were…", "It's unclear what…"); the summary should just say what happened.
 */
object Plain {
    /** Openers that only hedge: "It sounds like you met Rahul" → "You met Rahul". */
    private val opener = Regex(
        "(?i)^(it\\s+(sounds|seems|looks|appears)\\s+(like|as\\s+(if|though)|that)\\s+|" +
            "(it\\s+)?(seems|appears)\\s+(that\\s+)?|this\\s+(seems|appears|sounds)\\s+(to\\s+be|like)\\s+|" +
            "(from\\s+what\\s+(was\\s+said|i\\s+can\\s+tell),?\\s+)|(apparently|presumably|perhaps|possibly),?\\s+)",
    )

    /** Sentences that say nothing about the conversation itself. */
    private val empty = Regex(
        "(?i)(\\b(it'?s|it\\s+is|it\\s+was)\\s+(unclear|hard\\s+to\\s+(tell|say)|not\\s+clear)|the\\s+details\\s+(are|were)\\s+(unclear|fuzzy|hard)|" +
            "\\bhard\\s+to\\s+make\\s+out|\\bnot\\s+much\\s+(else\\s+)?(was|is)\\s+(said|clear)|\\bdifficult\\s+to\\s+(tell|follow|understand)|" +
            "\\b(the\\s+)?(transcript|recording|audio)\\b)",
    )

    private val sentence = Regex("[^.!?]+[.!?]+[\"”’)]*\\s*|[^.!?]+$")

    fun summary(text: String?): String {
        val t = text?.trim().orEmpty()
        if (t.isEmpty()) return t
        val parts = sentence.findAll(t).map { it.value.trim() }.filter { it.isNotEmpty() }.toList()
        val kept = parts.filterNot { empty.containsMatchIn(it) }.map { s ->
            val cut = opener.replace(s, "")
            if (cut === s || cut.isEmpty()) s else cut.replaceFirstChar { it.uppercase() }
        }
        // Everything was hedging: keep the first sentence without its hedge rather than nothing.
        if (kept.isEmpty()) return opener.replace(parts.first(), "").replaceFirstChar { it.uppercase() }
        return kept.joinToString(" ")
    }
}
