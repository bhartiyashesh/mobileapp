package life.harness.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal fun LazyListScope.dashboard(s: Session, exit: () -> Unit, voice: (() -> Unit)?) {
    item {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Label(if (s.sample) "Life Harness · Sample" else "Life Harness · On device")
                Headline(s.tab.name)
            }
            if (s.tab != Tab.Watch) {
                Box(
                    Modifier.size(48.dp).clip(CircleShape).background(Soft)
                        .semantics { contentDescription = "Watch preview" }
                        .clickable(role = Role.Button) { s.navigate(Tab.Watch) },
                    Alignment.Center,
                ) { Glyph(Mark.Watch) }
            }
        }
    }
    if (voice != null) {
        item {
            Entry(Mark.Audio, "Voice notes and tasks", when (s.tab) {
                Tab.Today -> "Record a note or open a transcript"
                Tab.Doing -> "Saved jobs, drafts and retries"
                Tab.Library -> "Encrypted on this phone"
                Tab.Watch -> "Microphone and connection settings"
            }, Mint, voice)
        }
    }
    when (s.tab) {
        Tab.Today -> {
            item { MeetingCard(s) }
            item {
                Column {
                    Section("Up next")
                    if (s.draft != null) {
                        Entry(Mark.Check, "Review your work", s.meeting.title, Mint) { s.navigate(Tab.Doing) }
                    } else if (s.sample) {
                        Entry(Mark.Ask, "Who owns the battery test?", "From Product review", Sun) {
                            s.submit("Who owns the battery test?")
                        }
                    } else {
                        Entry(Mark.Audio, "Read the transcript", s.meeting.title, Sun) { s.show(Page.Meeting) }
                    }
                    Entry(Mark.Plus, "Paste a transcript", "Use your own meeting for this session", Mint) {
                        s.show(Page.Import)
                    }
                }
            }
            item {
                Row(
                    Modifier.fillMaxWidth().clip(CircleShape).border(1.dp, Color(0xFFD0D1D8), CircleShape)
                        .clickable(role = Role.Button) { s.show(Page.Ask) }.padding(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
                ) {
                    Glyph(Mark.Ask, Action)
                    Box(Modifier.weight(1f)) { Body("Ask Life Harness") }
                    Glyph(Mark.Arrow)
                }
            }
        }
        Tab.Doing -> {
            item {
                val ready = s.draft != null
                Panel(if (ready) Mint else Soft) {
                    Section(if (ready) "Ready for review" else "No drafts yet")
                    Body(if (ready) "Your work stays in this session. Nothing has been shared."
                         else "Start with a presentation or an outline from your meeting.")
                }
            }
            item {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Section("From " + s.meeting.title)
                    s.formats.forEach { format ->
                        Entry(format.icon, s.draft?.title.orEmpty(), format.name + " · Private draft") {
                            s.request(format)
                        }
                    }
                    Tools(s)
                }
            }
        }
        Tab.Library -> {
            item {
                Column {
                    Section("Sources")
                    Entry(Mark.Audio, s.meeting.title, "Transcript · Revision " + s.meeting.revision) {
                        s.show(Page.Meeting)
                    }
                    if (s.sample) {
                        Entry(Mark.Text, s.plan.title, "Sample document · Revision " + s.plan.revision, Sun) {
                            s.show(Page.Plan)
                        }
                    }
                    Entry(Mark.Plus, "Paste a transcript", "Plain text, SRT or WebVTT", Mint) { s.show(Page.Import) }
                }
            }
            item {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Section("Privacy")
                    Body("Pasted meetings and sample drafts clear when you leave. No accounts are connected.")
                    if (voice != null) Note("Voice notes and their tasks stay encrypted on this phone until you delete them.")
                    if (s.hasWork) {
                        var clear by remember { mutableStateOf(false) }
                        Command("Reset to sample", secondary = true) { clear = true }
                        if (clear) ConfirmClear("Reset to sample?", { clear = false }) { s.reset() }
                    }
                }
            }
        }
        Tab.Watch -> {
            item { WatchFace() }
            item { Command("Leave Life Harness", run = exit) }
            item {
                Column {
                    Section("Button preview")
                    Note("These controls belong to the foreground watch app. Recording requires the paired debug build.")
                    Entry(Mark.Audio, "Hold Back", "Song identification · unavailable", Sun)
                    Entry(Mark.Text, "Hold Up", "Record a voice note", Mint)
                    Entry(Mark.Ask, "Hold Down", "Ask Life Harness")
                    Entry(Mark.Watch, "Press Middle", "Open the menu", Soft)
                }
            }
        }
    }
}

@Composable
internal fun Tools(s: Session) {
    ToolRow({ s.request(Format.Slides) }, { s.request(Format.Outline) }, { s.show(Page.Ask) })
}

@Composable
private fun MeetingCard(s: Session) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(Lilac)) {
        Column(Modifier.clickable(role = Role.Button) { s.show(Page.Meeting) }) {
            Column(Modifier.padding(18.dp, 16.dp, 18.dp, 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Box(Modifier.weight(1f)) { Label(if (s.sample) "Meeting · 2:00 PM" else "Pasted meeting", Navy) }
                    Glyph(Mark.Open)
                }
                Text(s.meeting.title, color = Ink, fontWeight = FontWeight.Bold, fontSize = 27.sp, letterSpacing = (-0.8).sp)
                Note(if (s.sample) "24 min   ·   3 decisions   ·   Sample excerpts"
                     else s.meeting.segments.size.toString() + " passages   ·   Session only", Ink)
            }
            Skyline()
        }
        Row(
            Modifier.fillMaxWidth().background(Navy).clickable(role = Role.Button) { s.request(Format.Slides) }
                .heightIn(min = 56.dp).padding(horizontal = 18.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                if (Format.Slides in s.formats) "Review presentation" else Format.Slides.title,
                Modifier.weight(1f), color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 16.sp,
            )
            Glyph(Mark.Arrow, Color.White)
        }
    }
}

@Composable
private fun WatchFace() {
    var exact by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Panel(Ink) {
            Label("Watch face preview", Lilac)
            if (exact) {
                Text("3:42 PM", color = Paper, fontSize = 38.sp, fontWeight = FontWeight.SemiBold)
            } else {
                Text("twenty to", color = Paper, fontSize = 34.sp, fontWeight = FontWeight.Light)
                Text("four", color = Paper, fontSize = 38.sp, fontWeight = FontWeight.Bold)
            }
        }
        Command(if (exact) "Show fuzzy time" else "Show exact time", secondary = true) { exact = !exact }
    }
}
