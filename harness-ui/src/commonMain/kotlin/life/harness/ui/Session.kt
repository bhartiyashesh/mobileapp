package life.harness.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import life.harness.core.*

internal enum class Page(val title: String) {
    Home(""), Meeting("Meeting"), Plan("Document"), Import("New transcript"),
    Compose("New draft"), Review("Private draft"), Source("Source"), Markdown("Markdown"),
    Ask("Ask Life Harness"), Answer("Answer"),
}

internal enum class Format(val title: String, val icon: Mark) {
    Slides("Make a presentation", Mark.Slides),
    Outline("Make an outline", Mark.Text),
}

// Deliberately session-only. No saved state bundle, provider, database or background task.
// Replacing the active meeting also removes all results and references to its revision.
internal class Session {
    var meeting: Meeting by mutableStateOf(HarnessCore.sample())
        private set
    val sample: Boolean get() = meeting.workspace == "studio"
    val plan: Meeting = HarnessCore.samplePlan()
    var includePlan by mutableStateOf(false)
        private set
    var question by mutableStateOf("")
    var answer by mutableStateOf<Answer?>(null)
        private set
    var reference by mutableStateOf<Reference?>(null)
        private set
    var draft by mutableStateOf<Draft?>(null)
        private set
    var formats by mutableStateOf(setOf<Format>())
        private set
    var format by mutableStateOf(Format.Slides)
        private set
    var slide by mutableIntStateOf(0)
    var tab by mutableStateOf(Tab.Today)
        private set
    private class Visit(val page: Page) {
        val scroll by lazy { LazyListState() }
    }
    private val history = mutableStateListOf<Visit>()
    val page get() = history.lastOrNull()?.page ?: Page.Home
    val scroll get() = history.lastOrNull()?.scroll
    val hasWork get() = !sample || draft != null
    private var importedRevision = 0

    fun show(page: Page) { history.add(Visit(page)) }

    fun selectPlan(enabled: Boolean) {
        includePlan = sample && enabled
        answer = null
        reference = null
    }

    fun inspect(ref: Reference) {
        reference = ref
        show(Page.Source)
    }

    fun navigate(destination: Tab) {
        history.clear()
        tab = destination
    }

    fun back(exit: () -> Unit) {
        when {
            history.isNotEmpty() -> history.removeAt(history.lastIndex)
            tab != Tab.Today -> navigate(Tab.Today)
            else -> exit()
        }
    }

    fun request(type: Format) {
        format = type
        if (type in formats) {
            navigate(Tab.Doing)
            show(Page.Review)
        } else {
            show(Page.Compose)
        }
    }

    fun create() {
        draft = draft ?: HarnessCore.draft(meeting)
        formats = formats + format
        navigate(Tab.Doing)
        show(Page.Review)
    }

    fun submit(query: String) {
        question = query.trim()
        val documents = if (sample && includePlan) listOf(plan) else emptyList()
        answer = HarnessCore.ask(meeting, question, documents)
        show(Page.Answer)
    }

    fun resolve(ref: Reference): Pair<Meeting, Segment>? {
        val source = when {
            ref.sourceId == meeting.id -> meeting
            sample && includePlan && ref.sourceId == plan.id -> plan
            else -> return null
        }
        return source to (HarnessCore.resolve(source, ref) ?: return null)
    }

    fun importText(text: String, title: String) {
        val next = HarnessCore.importTranscript(
            text = text, title = title.trim().ifEmpty { "Imported meeting" },
            id = "pasted", revision = importedRevision + 1,
        )
        importedRevision++
        replace(next)
        show(Page.Meeting)
    }

    fun reset() = replace(HarnessCore.sample())

    private fun replace(next: Meeting) {
        navigate(Tab.Today)
        meeting = next
        selectPlan(false)
        question = ""
        draft = null
        formats = emptySet()
        slide = 0
    }
}
