package life.harness.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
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
import life.harness.core.*

@Composable
internal fun ComposeRequest(s: Session) {
    Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
        Headline(s.format.title)
        Panel(Periwinkle) {
            Label("Using one source", Navy)
            Section(s.meeting.title)
            Note("Transcript · Revision " + s.meeting.revision)
        }
        Section("What you’ll get")
        Body(when {
            !s.sample -> "A local template groups up to 40 original excerpts by their wording. Check the labels and quoted passages against your transcript."
            s.format == Format.Slides -> "Six sample slides with timestamps. Check each decision, question and action against the meeting."
            else -> "A sample outline with three decisions, one open question and one action. Each item links to the meeting."
        })
        Entry(Mark.Check, "Private on this device", "Session only. Nothing is sent or saved to Google.", Mint)
        Command("Create private draft", run = s::create)
    }
}

internal fun LazyListScope.review(s: Session) {
    val draft = s.draft ?: return
    item {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Section(draft.title)
            Note(s.format.name + " · " + s.meeting.title)
            if (draft.omittedSegments > 0) {
                Note("Partial preview · " + draft.omittedSegments + " passages omitted", Color(0xFF903B14))
            }
        }
    }
    if (s.format == Format.Slides) {
        item { Slides(s, draft) }
    } else {
        draft.claims.groupBy { it.kind }.forEach { (kind, claims) ->
            item { Label(kind.displayName(), Navy) }
            items(claims, key = { it.id }) { claim ->
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Panel(claim.kind.tint()) {
                        Section(claim.title)
                        Body(claim.text)
                    }
                    Evidence(s, claim.refs)
                }
            }
        }
    }
    item {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Command("View Markdown") { s.show(Page.Markdown) }
            Command("Back to Doing", secondary = true) { s.navigate(Tab.Doing) }
        }
    }
}

private fun ClaimKind.displayName(): String = when (this) {
    ClaimKind.OPEN -> "Open question"
    else -> name.lowercase().replaceFirstChar { it.uppercaseChar() }
}

private fun ClaimKind.tint() = when (this) {
    ClaimKind.OPEN -> Color(0xFFF1E3FA)
    ClaimKind.ACTION -> Mint
    ClaimKind.DECISION -> Sun
    else -> Periwinkle
}

private fun slideColor(index: Int, claims: List<Claim>) = when (index) {
    0 -> Paper
    1 -> Sun
    2 -> Color(0xFF2929A4)
    3 -> Mint
    4 -> Color(0xFFF1E3FA)
    else -> claims[index - 1].kind.tint()
}

@Composable
private fun Slides(s: Session, draft: Draft) {
    val index = s.slide
    val claim = draft.claims.getOrNull(index - 1)
    val ink = if (index == 2) Color.White else Ink
    val count = draft.claims.size + 1
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Column(
            Modifier.fillMaxWidth().heightIn(min = 210.dp)
                .background(if (index == 0) Lilac else slideColor(index, draft.claims), Round)
                .padding(18.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Label((claim?.kind?.displayName() ?: "Cover") + "   /   " + (index + 1) + " of " + count, ink)
            Text(
                claim?.title ?: draft.title, Modifier.padding(vertical = 20.dp), color = ink,
                fontSize = 26.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.8).sp, lineHeight = 31.sp,
            )
            Text(claim?.text ?: s.meeting.title, color = ink, fontSize = 16.sp, lineHeight = 22.sp)
        }
        LazyRow(
            Modifier.fillMaxWidth().selectableGroup(),
            state = rememberLazyListState(initialFirstVisibleItemIndex = index),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            items(count) { n ->
                val shape = RoundedCornerShape(10.dp)
                val selected = index == n
                val border = if (selected) Modifier.border(2.dp, Ink, shape) else Modifier
                Box(
                    Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).clip(shape)
                        .background(slideColor(n, draft.claims)).then(border)
                        .semantics { contentDescription = "Slide " + (n + 1) }
                        .selectable(selected, role = Role.Tab) { s.slide = n }.padding(6.dp),
                    Alignment.Center,
                ) {
                    Text((n + 1).toString(), fontWeight = FontWeight.Bold, color = if (n == 2) Paper else Ink)
                }
            }
        }
        if (claim != null) {
            Evidence(s, claim.refs)
        } else {
            Entry(Mark.Audio, s.meeting.title, "Read transcript · Revision " + s.meeting.revision) {
                s.show(Page.Meeting)
            }
        }
    }
}

@Composable
internal fun Markdown(s: Session) {
    val draft = s.draft ?: return
    val text = remember(draft, s.format) { draft.markdown(slides = s.format == Format.Slides) }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Section(draft.title)
        Note("Select the text to copy it. This preview does not create an external file.")
        OutlinedTextField(
            value = text, onValueChange = {}, readOnly = true,
            modifier = Modifier.fillMaxWidth(), minLines = 8, maxLines = 16,
        )
    }
}
