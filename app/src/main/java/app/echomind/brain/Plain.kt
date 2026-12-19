package app.echomind.brain

/**
 * Conversation summaries said plainly. A small model hedges about everything it read
 * ("It sounds like you were…", "It's unclear what…") and narrates the frame ("The conversation
 * covered…"); the summary should just say what happened.
 *
 * Everything here only ever touches the start of a sentence or a sentence that is nothing but
 * hedging, so real content ("the podcast recording on Sunday", "the flat's owner") is never lost.
 */
object Plain {
    /** Openers that only hedge: "It sounds like you met Rahul" → "You met Rahul". */
    private val opener = Regex(
        "(?i)^(it\\s+(sounds|seems|looks|appears)\\s+(like|as\\s+(if|though)|that)\\s+|" +
            "this\\s+(seems|appears|sounds)\\s+(to\\s+be|like)\\s+|from\\s+what\\s+(was\\s+said|i\\s+can\\s+tell),?\\s+)",
    )

    /** Whole sentences that say nothing about what happened. Matched from the sentence's start only. */
    private val empty = Regex(
        "(?i)^((it'?s|it\\s+is|it\\s+was)\\s+(unclear|hard\\s+to\\s+(tell|say)|not\\s+clear|difficult\\s+to\\s+(tell|say|follow))\\b|" +
            "the\\s+details\\s+(are|were)\\s+(unclear|fuzzy|hard\\s+to)|" +
            "the\\s+(transcript|recording|audio)\\s+(is|was)\\s+(hard|difficult|unclear|fragmented|garbled|patchy|noisy)|" +
            "the\\s+(conversation|exchange)\\s+took\\s+place\\s+between\\s+\\d|" +
            "not\\s+much\\s+(else\\s+)?(was|is)\\s+(said|clear))",
    )

    /** "The conversation was about X" / "A brief exchange took place where X": the frame, not the content. */
    private val frame = Regex(
        "(?i)^(the\\s+(conversation|discussion|chat|exchange)\\s+(was\\s+about|centr?e?red\\s+on|focused\\s+on)\\s+|" +
            "(a|an)\\s+[\\w ,'-]{0,40}?(exchange|chat|conversation|discussion)\\s+(happened|took\\s+place|occurred)\\s+(where|in\\s+which),?\\s*)",
    )
    private val frameVerb = Regex("(?i)^the\\s+(conversation|discussion|chat)\\s+(covered|covers|involved|involves|included|revolved\\s+around|revolves\\s+around)\\s+")
    private val frameStart = Regex("(?i)^the\\s+(conversation|discussion|chat)\\s+(started|began|opened|ended)\\s+")

    /** Speaker-label ranges the model copies ("(S1 to S22)"): noise inside an otherwise real sentence. */
    private val labels = Regex("\\s*\\(S\\d+\\s*(to|-|–)\\s*S\\d+\\)")

    /** "The owner …" opening a sentence is the model's word for the reader. Elsewhere it may be a landlord. */
    private fun owner(s: String): String {
        // Not "The owner of the flat…" or "The owner's dog…": that's someone else.
        val m = Regex("^The owner\\s+(?!of\\b)").find(s) ?: return s
        val rest = s.substring(m.range.last + 1)
        val verb = Regex("^(was|has|is)\\b").find(rest)?.value
        return "You " + if (verb != null) mapOf("was" to "were", "has" to "have", "is" to "are")[verb] + rest.substring(verb.length) else rest
    }

    /** Abbreviations whose full stop doesn't end a sentence. */
    private val abbrev = Regex("(?i)\\b(dr|mr|mrs|ms|rs|st|no|vs|etc|sr|jr|approx|govt|dept)\\.$")

    /**
     * Sentences with their original separators, so joining them back changes nothing.
     * A break is . ! ? or । followed by space; "2.5", "10.30" and "Dr. Sharma" stay whole.
     */
    fun sentences(t: String): List<String> {
        val out = ArrayList<String>()
        var start = 0
        for (m in Regex("[.!?।]+[\"”’)]*(\\s+)").findAll(t)) {
            val end = m.range.last + 1
            val piece = t.substring(start, m.range.first + m.value.trimEnd().length)
            if (abbrev.containsMatchIn(piece)) continue
            out.add(t.substring(start, end)); start = end
        }
        if (start < t.length) out.add(t.substring(start))
        return out
    }

    fun summary(text: String?): String {
        val t = text?.trim().orEmpty()
        if (t.isEmpty()) return t
        val parts = sentences(t)
        val kept = parts.filterNot { empty.containsMatchIn(it.trim()) }.map { raw ->
            val lead = raw.takeWhile { it.isWhitespace() }
            val s = raw.trimStart()
            var cut = opener.replace(s, "")
            cut = frameVerb.replace(cut) { "Talk of " }
            cut = frameStart.replace(cut) { m -> m.groupValues[2].replaceFirstChar { it.uppercase() } + " " }
            cut = frame.replace(cut, "")
            cut = if (cut.isBlank()) s else cut.replaceFirstChar { it.uppercase() }
            lead + owner(labels.replace(cut, ""))
        }
        // Everything was hedging: keep the first sentence without its hedge rather than nothing.
        if (kept.isEmpty()) return opener.replace(parts.first().trim(), "").replaceFirstChar { it.uppercase() }
        return kept.joinToString("").trim()
    }
}
