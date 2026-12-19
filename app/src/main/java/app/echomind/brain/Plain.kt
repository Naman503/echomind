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
            "\\bhard\\s+to\\s+make\\s+out|took\\s+place\\s+between\\s+\\d|\\(S\\d+\\s+to\\s+S\\d+\\)|\\bnot\\s+much\\s+(else\\s+)?(was|is)\\s+(said|clear)|\\bdifficult\\s+to\\s+(tell|follow|understand)|" +
            "\\b(the\\s+)?(transcript|recording|audio)\\b)",
    )

    /** "The conversation covered X" / "A brief exchange took place where X": the frame, not the content. */
    private val frame = Regex(
        "(?i)^(the\\s+(conversation|discussion|chat|exchange)\\s+(was\\s+about|centr?e?red\\s+on|focused\\s+on)\\s+|" +
            "(a|an)\\s+[\\w ,'-]{0,40}?(exchange|chat|conversation|discussion)\\s+(happened|took\\s+place|occurred)(\\s+(where|in\\s+which))?,?\\s*)",
    )
    private val frameVerb = Regex("(?i)^the\\s+(conversation|discussion|chat)\\s+(covered|covers|involved|involves|included|revolved\\s+around|revolves\\s+around)\\s+")
    private val frameStart = Regex("(?i)^the\\s+(conversation|discussion|chat)\\s+(started|began|opened|ended)\\s+")

    /** "the owner" is the model's word for the person reading: "you". */
    private fun owner(s: String) = s.replace(Regex("\\bThe owner's\\b"), "Your").replace(Regex("\\bthe owner's\\b"), "your")
        .replace(Regex("\\bThe owner\\b"), "You").replace(Regex("\\bthe owner\\b"), "you")
        .replace(Regex("\\b([Yy])ou (was|has|is)\\b")) { m -> m.groupValues[1] + "ou " + mapOf("was" to "were", "has" to "have", "is" to "are")[m.groupValues[2]] }

    private val sentence = Regex("[^.!?]+[.!?]+[\"”’)]*\\s*|[^.!?]+$")

    fun summary(text: String?): String {
        val t = text?.trim().orEmpty()
        if (t.isEmpty()) return t
        val parts = sentence.findAll(t).map { it.value.trim() }.filter { it.isNotEmpty() }.toList()
        val kept = parts.filterNot { empty.containsMatchIn(it) }.map { s ->
            var cut = opener.replace(s, "")
            cut = frameVerb.replace(cut) { "Talk of " }
            cut = frameStart.replace(cut) { m -> m.groupValues[2].replaceFirstChar { it.uppercase() } + " " }
            cut = frame.replace(cut, "")
            owner(if (cut.isEmpty()) s else cut.replaceFirstChar { it.uppercase() })
        }
        // Everything was hedging: keep the first sentence without its hedge rather than nothing.
        if (kept.isEmpty()) return opener.replace(parts.first(), "").replaceFirstChar { it.uppercase() }
        return kept.joinToString(" ")
    }
}
