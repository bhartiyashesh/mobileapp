package life.harness.core

private val identifier = Regex("[a-zA-Z0-9_-]{1,64}")

/**
 * A reference is meaningful only inside the workspace that supplied the selected source.
 * The wire form omits workspace and must never be used as a global lookup key.
 */
data class Reference(
    val workspace: String,
    val sourceId: String,
    val revision: Int,
    val segmentId: String,
) {
    init {
        require(identifier.matches(workspace) && identifier.matches(sourceId) && identifier.matches(segmentId))
        require(revision > 0)
    }

    val anchor: String get() = "$sourceId@$revision:$segmentId"
}

data class Segment(
    val id: String,
    val at: Int?,
    val speaker: String?,
    val text: String,
    val startMillis: Long? = at?.toLong()?.times(1000),
    val endMillis: Long? = null,
    val paragraph: Int? = null,
    val section: String? = null,
) {
    init {
        require(identifier.matches(id))
        require(at == null || at >= 0)
        require((startMillis == null) == (at == null))
        if (startMillis != null) {
            require(startMillis >= 0L && startMillis / 1000 == at?.toLong())
        }
        require(endMillis == null || (startMillis != null && endMillis > startMillis))
        require(paragraph == null || paragraph > 0)
        require(section == null || (section.isNotBlank() && section.length <= 80 && at == null))
        require(speaker == null || (speaker.isNotBlank() && speaker.length <= 80))
        require(text.isNotBlank() && text.length <= 8192)
    }

    val locator: String
        get() {
            val seconds = at ?: return section ?: ("¶ " + (paragraph?.toString() ?: id))
            fun pad(n: Int) = n.toString().padStart(2, '0')
            val hours = if (seconds >= 3600) pad(seconds / 3600) + ":" else ""
            return hours + pad(seconds / 60 % 60) + ":" + pad(seconds % 60)
        }
}

data class Meeting(
    val workspace: String,
    val id: String,
    val revision: Int,
    val title: String,
    val segments: List<Segment>,
) {
    init {
        require(identifier.matches(workspace) && identifier.matches(id) && revision > 0)
        require(title.isNotBlank() && title.length <= 90)
        require(segments.size in 1..4096)
        require(segments.map { it.id }.toSet().size == segments.size)
    }

    internal fun reference(segment: Segment) = Reference(workspace, id, revision, segment.id)
}

// EXCERPT is a local-only, unclassified note. Never serialize it as a provider claim.
enum class ClaimKind { DECISION, OPEN, ACTION, REQUIREMENT, PROPOSAL, EXCERPT }

data class Claim(
    val id: String,
    val kind: ClaimKind,
    val title: String,
    val text: String,
    val refs: List<Reference>,
    val owner: String? = null,
    val due: String? = null,
) {
    init {
        require(identifier.matches(id))
        require(title.isNotBlank() && title.length <= 80)
        require(text.isNotBlank() && text.length <= 400)
        require(refs.size in 1..8 && refs.distinct().size == refs.size)
        require(owner == null || (owner.isNotBlank() && owner.length <= 80))
        require(due == null || Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}").matches(due))
    }
}

data class Answer(val text: String, val refs: List<Reference>) {
    init {
        require(text.isNotBlank() && text.length <= 800)
        require(refs.size <= 8 && refs.distinct().size == refs.size)
    }
    val supported: Boolean get() = refs.isNotEmpty()
}

/**
 * A private, review-only document. Every item must resolve to this exact input revision.
 * A source edit or revocation must discard this object before rendering or exporting.
 */
class Draft internal constructor(
    val title: String,
    val claims: List<Claim>,
    private val meeting: Meeting,
    val omittedSegments: Int = 0,
) {
    init {
        require(title.isNotBlank() && title.length <= 90)
        require(claims.size in 1..40 && claims.distinctBy { it.id }.size == claims.size)
        require(claims.all { claim -> claim.refs.all { HarnessCore.resolve(meeting, it) != null } })
        require(omittedSegments >= 0)
    }

    fun markdown(slides: Boolean = true): String = buildString {
        appendLine("# " + plain(title))
        appendLine()
        appendLine("Private draft · " + plain(meeting.title) + " · Revision " + meeting.revision)
        if (omittedSegments > 0) appendLine("Partial preview · $omittedSegments more source passages")
        val groups = if (slides) claims.map { listOf(it) } else claims.groupBy { it.kind }.values
        for (group in groups) {
            appendLine()
            if (slides) appendLine("---") else appendLine("## " + group.first().kind.label())
            for (claim in group) {
                appendLine()
                appendLine((if (slides) "## " else "### ") + plain(claim.title))
                appendLine()
                appendLine(plain(claim.text))
                appendLine()
                val sources = claim.refs.joinToString(", ") { ref ->
                    val segment = requireNotNull(HarnessCore.resolve(meeting, ref))
                    listOfNotNull(segment.locator, segment.speaker).joinToString(" · ") { plain(it) }
                }
                appendLine("Source · $sources")
            }
        }
    }
}

internal fun ClaimKind.label(): String = when (this) {
    ClaimKind.DECISION -> "Decision"
    ClaimKind.ACTION -> "Action"
    ClaimKind.OPEN -> "Open question"
    ClaimKind.PROPOSAL -> "Proposal"
    ClaimKind.REQUIREMENT -> "Requirement"
    ClaimKind.EXCERPT -> "Excerpt"
}

// Render transcript material as inert text even in Markdown readers supporting HTML.
private fun plain(value: String): String = buildString {
    for (ch in value) when (ch) {
        '<' -> append("&lt;")
        '>' -> append("&gt;")
        '&' -> append("&amp;")
        '\n', '\r', '\t' -> append(' ')
        else -> {
            if (ch in "\\`*_{}[]()#+-!.|~") append('\\')
            append(ch)
        }
    }
}
