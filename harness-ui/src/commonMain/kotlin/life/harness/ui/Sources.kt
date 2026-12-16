package life.harness.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import life.harness.core.*

internal fun LazyListScope.transcript(s: Session, plan: Boolean) {
    val source = if (plan) s.plan else s.meeting
    item {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Headline(source.title)
            Note(when {
                plan -> "Sample document · Revision " + source.revision
                s.sample -> "Sample excerpts · 2:00–2:24 PM · Maya and Dev"
                else -> "Pasted transcript · Revision " + source.revision
            })
        }
    }
    if (plan) {
        item { IncludePlan(s) }
    } else {
        item {
            Panel(Periwinkle) {
                Glyph(Mark.Audio, Action)
                Section("Transcript")
                Note(if (s.sample) "3 decisions   ·   1 question   ·   1 action"
                     else source.segments.size.toString() + " passages · Session only")
            }
        }
        item { Tools(s) }
        item { Section(if (s.sample) "Key moments" else "Full transcript") }
    }
    items(source.segments, key = { it.id }) { passage ->
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Note(passage.caption(), Action)
            SelectionContainer { Body(passage.text) }
            HorizontalDivider(color = Soft)
        }
    }
}

private fun Segment.caption() = listOfNotNull(speaker, locator).joinToString("   ·   ")

@Composable
internal fun Evidence(s: Session, references: List<Reference>) {
    Column {
        Section("Source" + if (references.size == 1) "" else "s")
        references.forEach { ref ->
            val resolved = s.resolve(ref)
            if (resolved == null) {
                Note("This source is no longer available.")
            } else {
                val (source, segment) = resolved
                val icon = if (source.id == s.meeting.id) Mark.Audio else Mark.Text
                Entry(icon, source.title + " · " + segment.locator, segment.speaker ?: "Revision " + source.revision) {
                    s.inspect(ref)
                }
            }
        }
    }
}

@Composable
internal fun Source(s: Session) {
    val resolved = s.reference?.let(s::resolve)
    if (resolved == null) {
        Body("This source is no longer available.")
        return
    }
    val (source, segment) = resolved
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Headline(source.title)
        Note((if (s.sample) "Sample" else "Pasted transcript") + " · Revision " + source.revision)
        Panel(Periwinkle) {
            Label(segment.caption(), Navy)
            SelectionContainer { Body(segment.text) }
        }
    }
}

@Composable
internal fun ImportForm(s: Session) {
    var title by remember { mutableStateOf("") }
    var text by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var replace by remember { mutableStateOf(false) }
    fun submit() {
        replace = false
        try {
            s.importText(text, title)
        } catch (e: IllegalArgumentException) {
            error = e.message ?: "Check your transcript and try again."
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Headline("Paste a transcript")
        Note("Only use content you have permission to process. This session runs on your device and clears when you exit.")
        OutlinedTextField(
            title, { title = it }, Modifier.fillMaxWidth(), label = { Text("Meeting title (optional)") },
            singleLine = true, isError = title.length > 90,
        )
        OutlinedTextField(
            text, { text = it; error = null }, Modifier.fillMaxWidth(),
            label = { Text("Transcript") }, minLines = 5, maxLines = 9,
            placeholder = { Text("[02:14] Maya: We agreed to run the pilot.\n[06:21] Dev: I will own the test.") },
            isError = error != null || text.length > 256_000,
        )
        Note("One passage per line, or paste SRT or WebVTT captions. Timestamps are optional.")
        val warning = when {
            title.length > 90 -> "Use 90 characters or fewer for the title."
            text.length > 256_000 -> "Use 256,000 characters or fewer for the transcript."
            else -> error
        }
        if (warning != null) Note(warning, Color(0xFFA52820))
        Command("Use this transcript") {
            when {
                title.length > 90 || text.length > 256_000 -> Unit
                text.isBlank() -> error = "Paste at least one passage."
                s.hasWork -> replace = true
                else -> submit()
            }
        }
        if (replace) ConfirmClear("Replace this meeting?", { replace = false }, ::submit)
    }
}

@Composable
private fun IncludePlan(s: Session) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .toggleable(s.includePlan, role = Role.Checkbox) {
                s.selectPlan(it)
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(s.includePlan, onCheckedChange = null)
        Spacer(Modifier.width(12.dp))
        Box(Modifier.weight(1f)) { Body("Include " + s.plan.title + " in Ask") }
    }
}

@Composable
internal fun AskForm(s: Session) {
    var error by remember { mutableStateOf<String?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Headline("Ask your sources")
        Panel(Periwinkle) {
            Label(if (s.sample) "Sample meeting" else "Pasted meeting", Navy)
            Section(s.meeting.title)
            if (s.sample) IncludePlan(s)
        }
        OutlinedTextField(
            s.question, { s.question = it; error = null }, Modifier.fillMaxWidth(),
            label = { Text("Your question") }, minLines = 2, maxLines = 5,
            isError = error != null || s.question.length > 512,
        )
        error?.let { Note(it, Color(0xFFA52820)) }
        Command("Find an answer") {
            when {
                s.question.isBlank() -> error = "Type a question first."
                s.question.length > 512 -> error = "Use 512 characters or fewer."
                else -> s.submit(s.question)
            }
        }
        Note("Local keyword search" + if (s.sample) " with prepared answers for the sample." else " shows matching excerpts. Try words from the transcript.")
        if (s.sample) {
            Section("Try asking")
            listOf("Who owns the battery test?", "When do we launch?", "What should the test include?").forEach { query ->
                Command(query, secondary = true) { s.submit(query) }
            }
        }
    }
}

@Composable
internal fun AnswerView(s: Session, back: () -> Unit) {
    val answer = s.answer ?: return
    Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
        Headline(s.question)
        Panel(Periwinkle) { Body(answer.text) }
        if (answer.supported) {
            Evidence(s, answer.refs)
        } else {
            Note("Searched " + s.meeting.title + if (s.includePlan) " and " + s.plan.title else " only")
            if (s.sample && !s.includePlan) Note("To search the Battery test plan, select it in Ask.")
        }
        Command("Ask again", secondary = true) {
            back()
            if (s.page != Page.Ask) s.show(Page.Ask)
        }
    }
}
