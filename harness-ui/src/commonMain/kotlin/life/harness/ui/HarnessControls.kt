package life.harness.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal val Paper = Color(0xFFFCFCFA)
internal val Ink = Color(0xFF121316)
internal val Muted = Color(0xFF555660)
internal val Action = Color(0xFF253CEE)
internal val Navy = Color(0xFF182883)
internal val Lilac = Color(0xFFD6D8FF)
internal val Sun = Color(0xFFFFF0BA)
internal val Mint = Color(0xFFCBF1DD)
internal val Soft = Color(0xFFEDEEF0)
internal val Periwinkle = Color(0xFFE6E8FF)
internal val Round = RoundedCornerShape(16.dp)

@Composable
internal fun Headline(title: String) {
    Text(
        title, Modifier.semantics { heading() }, color = Ink, fontSize = 34.sp,
        letterSpacing = (-1.4).sp, fontWeight = FontWeight.Bold, lineHeight = 39.sp,
    )
}

@Composable
internal fun Section(text: String) {
    Text(
        text, Modifier.semantics { heading() }, color = Ink, fontSize = 20.sp,
        letterSpacing = (-0.6).sp, fontWeight = FontWeight.Bold, lineHeight = 25.sp,
    )
}

@Composable
internal fun Label(text: String, color: Color = Muted) {
    Text(
        text.uppercase(), color = color, fontSize = 12.sp, letterSpacing = 1.sp,
        fontWeight = FontWeight.Bold, lineHeight = 17.sp,
    )
}

@Composable
internal fun Note(text: String, color: Color = Muted) {
    Text(text, color = color, fontSize = 14.sp, lineHeight = 20.sp)
}

@Composable
internal fun Body(text: String) {
    Text(text, color = Ink, fontSize = 16.sp, lineHeight = 23.sp)
}

@Composable
internal fun Panel(tint: Color, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().background(tint, Round).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp), content = content,
    )
}

@Composable
internal fun Command(text: String, secondary: Boolean = false, run: () -> Unit) {
    val ink = if (secondary) Action else Color.White
    Row(
        Modifier.fillMaxWidth().clip(Round).background(if (secondary) Periwinkle else Action)
            .clickable(role = Role.Button, onClick = run).heightIn(min = 54.dp)
            .padding(horizontal = 18.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, Modifier.weight(1f), color = ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        Glyph(Mark.Arrow, ink)
    }
}

@Composable
internal fun Entry(
    icon: Mark,
    title: String,
    detail: String,
    tint: Color = Periwinkle,
    action: (() -> Unit)? = null,
) {
    val link = if (action == null) Modifier else Modifier.clickable(role = Role.Button, onClick = action)
    Row(
        Modifier.fillMaxWidth().then(link).heightIn(min = 56.dp).padding(vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(42.dp).background(tint, RoundedCornerShape(13.dp)), Alignment.Center) {
            Glyph(icon, if (tint == Periwinkle) Navy else Ink)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, color = Ink, fontSize = 16.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold)
            Note(detail)
        }
        if (action != null) Glyph(Mark.Next, Muted)
    }
    HorizontalDivider(color = Color(0xFFE2E2E2))
}

@Composable
internal fun ToolRow(slides: () -> Unit, outline: () -> Unit, ask: () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val tools = listOf(Triple(Mark.Slides, "Slides", slides), Triple(Mark.Text, "Outline", outline), Triple(Mark.Ask, "Ask", ask))
        for ((icon, text, action) in tools) {
            val primary = icon == Mark.Slides
            val ink = if (primary) Color.White else Ink
            Column(
                Modifier.weight(1f).clip(Round).background(if (primary) Action else Soft)
                    .clickable(role = Role.Button, onClick = action).padding(vertical = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Glyph(icon, ink)
                Text(text, color = ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
internal fun Toolbar(title: String, back: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(48.dp).clip(CircleShape).background(Soft)
                .semantics { contentDescription = "Back" }.clickable(role = Role.Button, onClick = back),
            Alignment.Center,
        ) { Glyph(Mark.Back) }
        Box(Modifier.weight(1f).padding(horizontal = 8.dp), Alignment.Center) { Label(title) }
        Spacer(Modifier.width(48.dp))
    }
}

internal enum class Tab(val icon: Mark) { Today(Mark.Today), Doing(Mark.Doing), Library(Mark.Library), Watch(Mark.Watch) }

@Composable
internal fun Tabs(active: Tab, navigate: (Tab) -> Unit) {
    HorizontalDivider(color = Color(0xFFE2E2E2))
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // Keep every label readable at 200% text on compact handsets.
        val largeText = maxWidth.value < 230 * LocalDensity.current.fontScale
        Column(Modifier.fillMaxWidth().selectableGroup()) {
            Tab.entries.chunked(if (largeText) 2 else 4).forEach { group ->
                Row(Modifier.fillMaxWidth()) {
                    group.forEach { tab ->
                        val selected = active == tab
                        val color = if (selected) Action else Muted
                        val button = Modifier.weight(1f)
                            .selectable(selected, role = Role.Tab) { navigate(tab) }
                            .heightIn(min = 48.dp)
                        val label: @Composable () -> Unit = {
                            Glyph(tab.icon, color)
                            Text(tab.name, color = color, fontWeight = FontWeight.SemiBold, fontSize = 12.sp, lineHeight = 16.sp)
                        }
                        if (largeText) {
                            Row(
                                button,
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                            ) { label() }
                        } else {
                            Column(
                                button.padding(vertical = 12.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) { label() }
                        }
                    }
                }
            }
        }
    }
}
