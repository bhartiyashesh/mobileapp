package life.harness.core

/**
 * Stateless, local preview. Callers allocate source IDs and advance revisions on every edit.
 * Only the bundled example has editorial summaries. Other inputs yield attributed excerpts.
 */
object HarnessCore {
    fun sample(): Meeting = ProductReview.meeting()

    fun samplePlan(): Meeting = ProductReview.plan()

    fun importTranscript(
        text: String,
        title: String = "Imported meeting",
        workspace: String = "local",
        id: String,
        revision: Int = 1,
    ): Meeting = Meeting(workspace, id, revision, title.trim().ifBlank { "Imported meeting" }, Transcript.read(text))

    fun resolve(meeting: Meeting, ref: Reference): Segment? {
        if (ref.workspace != meeting.workspace || ref.sourceId != meeting.id || ref.revision != meeting.revision) {
            return null
        }
        return meeting.segments.firstOrNull { it.id == ref.segmentId }
    }

    fun draft(meeting: Meeting): Draft {
        if (meeting == sample()) return ProductReview.draft(meeting)

        // When the preview is full, prefer explicitly marked statements over unlabeled passages.
        val kinds = meeting.segments.map { classify(it.text) }
        val selected = meeting.segments.withIndex()
            .sortedBy { kinds[it.index] == ClaimKind.EXCERPT }
            .take(40)
            .sortedBy { it.index }
        val claims = selected.map { (index, segment) ->
            val kind = kinds[index]
            val owner = if (kind == ClaimKind.ACTION && commitment.containsMatchIn(segment.text)) {
                segment.speaker
            } else null
            Claim(
                id = "c" + (index + 1),
                kind = kind,
                title = listOfNotNull(kind.label(), segment.locator, segment.speaker)
                    .joinToString(" · ").clipped(80),
                text = segment.text.clipped(400),
                refs = listOf(meeting.reference(segment)),
                owner = owner,
            )
        }
        return Draft(meeting.title, claims, meeting, omittedSegments = meeting.segments.size - claims.size)
    }

    fun ask(meeting: Meeting, question: String): Answer = ask(meeting, question, emptyList())

    /** Supply only documents the user explicitly selected. No ambient search or external actions. */
    fun ask(meeting: Meeting, question: String, documents: List<Meeting>): Answer {
        require(question.isNotBlank() && question.length <= 512) { "Use a question of 1–512 characters." }
        require(documents.size <= 7)
        val sources = listOf(meeting) + documents
        require(sources.all { it.workspace == meeting.workspace }) { "Sources must share a workspace." }
        require(sources.distinctBy { it.id }.size == sources.size) { "Select one revision per source." }

        if (meeting == sample() && (documents.isEmpty() || documents == listOf(samplePlan()))) {
            ProductReview.answer(question, withPlan = documents.isNotEmpty())?.let { return it }
        }

        // Require all content words together. A partial topic match cannot support an answer.
        val terms = tokens(question)
        val missing = Answer("I couldn’t find support in the selected sources.", emptyList())
        if (terms.isEmpty()) return missing
        // Prefer quotations from two different sources to expose possible disagreement.
        var first: Answer? = null
        var second: Answer? = null
        for (source in sources) {
            for (segment in source.segments) {
                val prefix = segment.speaker?.let { "$it · " }.orEmpty()
                val passage = prefix + segment.text
                if (!tokens(passage).containsAll(terms)) continue
                val excerpt = passage.clipped(800)
                // Never return a quote whose supporting terms are outside the visible portion.
                if (excerpt != passage && !tokens(excerpt).containsAll(terms)) continue
                val match = Answer(excerpt, listOf(source.reference(segment)))
                if (first == null) {
                    first = match
                } else if (excerpt != first.text) {
                    if (first.refs.single().sourceId != source.id) return pair(first, match)
                    second = match
                    break
                }
            }
        }
        return if (first != null && second != null) pair(first, second) else first ?: missing
    }

    private fun pair(first: Answer, second: Answer): Answer {
        val quotes = first.text + "\n\n" + second.text
        val text = if (quotes.length <= 800) quotes else "Two passages match. Review both excerpts."
        return Answer(text, first.refs + second.refs)
    }

    private val commitment = Regex("""^I (?:will|shall) (?:own|handle|run|prepare|send|lead|write|check|test|review)\b""", RegexOption.IGNORE_CASE)

    private fun classify(text: String): ClaimKind {
        val line = text.lowercase()
        return when {
            line.startsWith("open question:") || line.startsWith("question:") || line.endsWith('?') ->
                ClaimKind.OPEN
            line.startsWith("proposal:") || line.startsWith("i propose ") || line.startsWith("we could ") ->
                ClaimKind.PROPOSAL
            line.startsWith("decision:") || line.startsWith("we decided ") || line.startsWith("we agreed ") ->
                ClaimKind.DECISION
            line.startsWith("action:") || line.startsWith("action item:") || line.startsWith("todo:") ||
                commitment.containsMatchIn(text) -> ClaimKind.ACTION
            line.startsWith("requirement:") -> ClaimKind.REQUIREMENT
            else -> ClaimKind.EXCERPT
        }
    }

    private val stopWords = setOf(
        "a", "an", "the", "what", "who", "how", "when", "which", "where", "why", "do", "did", "does",
        "we", "i", "you", "they", "is", "was", "are", "were", "in", "at", "of", "on", "and", "to",
        "for", "our", "by", "can", "should", "will", "would", "about", "this", "that",
    )

    private fun tokens(value: String): Set<String> {
        val normalized = buildString {
            for (ch in value.lowercase()) append(if (ch.isLetterOrDigit()) ch else ' ')
        }
        return normalized.splitToSequence(' ')
            .filter { it.isNotEmpty() && it !in stopWords }
            .map { if (it == "owns" || it == "owner" || it == "owned") "own" else it }
            .toSet()
    }

    private fun String.clipped(limit: Int): String {
        if (length <= limit) return this
        val end = if (this[limit - 2].isHighSurrogate()) limit - 2 else limit - 1
        return take(end).trimEnd() + "…"
    }
}
