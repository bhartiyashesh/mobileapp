package life.harness.core

/** Plain paragraphs, bracketed times, WebVTT and SubRip. No file or network access. */
internal object Transcript {
    private const val TIME = """(?:[0-9]{1,3}:)?[0-9]{1,2}:[0-9]{2}(?:[.,][0-9]{1,3})?"""
    private val range = Regex("""($TIME)\s+-->\s+($TIME)(?:\s+.*)?""")
    private val timedLine = Regex("""^(?:\[($TIME)\]|($TIME))\s+(.+)$""")
    private val vttVoice = Regex("""^<v(?:\.[^>\s]+)?\s+([^>]+)>\s*""")
    private val vttMarkup = Regex("""</?(?:v|b|u|i|ruby|rt|c)(?:\.[^>\s]+)?>|<$TIME>""")
    private val spaces = Regex("""\s+""")
    private val nonSpeakers = setOf(
        "decision", "requirement", "proposal", "action", "action item",
        "question", "open question", "owner", "note", "todo", "deadline",
    )

    fun read(source: String): List<Segment> {
        require(source.length in 1..256_000) { "Paste up to 256,000 characters." }
        require(source.none { it < ' ' && it !in "\r\n\t" }) { "Use a text transcript." }
        val text = source.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n').trim()
        require(text.isNotEmpty()) { "Paste at least one passage." }
        val output = mutableListOf<Segment>()

        fun emit(content: String, start: Long?, end: Long? = null) {
            val index = output.size + 1
            require(index <= 4096) { "Import at most 4,096 passages at a time." }
            val voice = if (end == null) null else vttVoice.find(content)
            var words = content.drop(voice?.value?.length ?: 0).trim()
            if (end != null) {
                words = words.replace(vttMarkup, "").trim()
                    .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
            }
            var speaker = voice?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
            require(speaker == null || speaker.length <= 80) { "Use a speaker name of at most 80 characters." }
            if (speaker == null) {
                val prefix = words.substringBefore(':', "").trim()
                if (prefix.length in 1..80 && prefix.lowercase() !in nonSpeakers &&
                    prefix.first().isLetter() && prefix.all { it.isLetterOrDigit() || it in " .'-’" } &&
                    words.substringAfter(':', "").firstOrNull()?.isWhitespace() == true
                ) {
                    speaker = prefix
                    words = words.substringAfter(':').trim()
                }
            }
            require(words.isNotEmpty()) { "Passage $index is empty." }
            require(words.length <= 8192) { "Split passage $index into shorter lines." }
            output.add(
                Segment(
                    id = "s$index",
                    at = start?.div(1000L)?.toInt(),
                    speaker = speaker,
                    text = words.replace(spaces, " "),
                    startMillis = start,
                    endMillis = end,
                    paragraph = if (start == null) index else null,
                )
            )
        }

        val header = text.lineSequence().first()
        val webVtt = header == "WEBVTT" || header.startsWith("WEBVTT ") || header.startsWith("WEBVTT\t")
        val captions = webVtt || text.lineSequence().any { "-->" in it && it.trimStart().firstOrNull()?.isDigit() == true }
        if (captions) {
            val blocks = text.split(Regex("""\n[ \t]*\n+"""))
            for ((i, block) in blocks.withIndex()) {
                if (block.isBlank()) continue
                val lines = block.trim().lines()
                val first = lines.first()
                if (webVtt && i == 0 && lines.none { "-->" in it }) continue
                if (webVtt && (first == "NOTE" || first.startsWith("NOTE ") ||
                        first.startsWith("NOTE\t") || first == "STYLE" || first == "REGION")
                ) continue
                val pos = if ("-->" in first) 0 else 1
                val timing = lines.getOrNull(pos)?.let { range.matchEntire(it.trim()) }
                require(timing != null) { "Check the time range for cue " + (i + 1) + "." }
                val start = millis(timing.groupValues[1])
                val end = millis(timing.groupValues[2])
                require(end > start) { "Each cue must end after it starts." }
                val body = lines.drop(pos + 1)
                require(body.none { "-->" in it }) { "Leave a blank line between cues." }
                // Speaker changes on separate lines retain the same cue time.
                if (body.count { vttVoice.containsMatchIn(it.trim()) } > 1) {
                    body.forEach { emit(it.trim(), start, end) }
                } else {
                    emit(body.joinToString(" ").trim(), start, end)
                }
            }
        } else {
            for (raw in text.lineSequence()) {
                val line = raw.trim()
                if (line.isEmpty()) continue
                val timing = timedLine.matchEntire(line)?.groupValues
                if (timing == null) emit(line, null)
                else emit(timing[3], millis(timing[1].ifEmpty { timing[2] }))
            }
        }
        require(output.isNotEmpty()) { "The transcript contains no spoken passages." }
        return output.toList()
    }

    private fun millis(value: String): Long {
        val token = value.replace(',', '.')
        val parts = token.substringBefore('.').split(':').map { it.toInt() }
        val seconds = parts.last()
        val minutes = parts[parts.lastIndex - 1]
        val hours = if (parts.size == 3) parts.first() else 0
        require(minutes < 60 && seconds < 60) { "Minutes and seconds must be between 00 and 59." }
        val fraction = token.substringAfter('.', "").padEnd(3, '0').toInt()
        return ((hours * 60L + minutes) * 60L + seconds) * 1000L + fraction
    }
}
