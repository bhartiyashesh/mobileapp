package life.harness.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.backhandler.BackHandler
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun LifeHarnessScreen(onExit: () -> Unit) = HarnessHome(null, onExit)

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun HarnessHome(
    voiceInbox: (@Composable (close: () -> Unit) -> Unit)?,
    onExit: () -> Unit,
) {
    var voiceOpen by remember { mutableStateOf(false) }
    val session = remember { Session() }
    if (voiceOpen && voiceInbox != null) {
        voiceInbox { voiceOpen = false }
        return
    }
    var confirmExit by remember { mutableStateOf(false) }
    val exit = { if (session.hasWork) confirmExit = true else onExit() }
    val back = { session.back(exit) }
    BackHandler(onBack = back)

    MaterialTheme(colorScheme = lightColorScheme(primary = Action, surface = Paper, onSurface = Ink)) {
        Column(
            Modifier.fillMaxSize().background(Paper).safeDrawingPadding().imePadding(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val page = session.page
            key(page, session.tab) {
                LazyColumn(
                    Modifier.weight(1f).widthIn(max = 640.dp).fillMaxWidth(),
                    state = session.scroll ?: rememberLazyListState(),
                    contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp),
                ) {
                    if (page == Page.Home) {
                        dashboard(session, exit, if (voiceInbox == null) null else ({ voiceOpen = true }))
                    } else {
                        item { Toolbar(page.title, back) }
                        when (page) {
                            Page.Meeting, Page.Plan -> transcript(session, page == Page.Plan)
                            Page.Import -> item { ImportForm(session) }
                            Page.Compose -> item { ComposeRequest(session) }
                            Page.Review -> review(session)
                            Page.Source -> item { Source(session) }
                            Page.Markdown -> item { Markdown(session) }
                            Page.Ask -> item { AskForm(session) }
                            Page.Answer -> item { AnswerView(session, back) }
                            Page.Home -> Unit
                        }
                    }
                }
            }
            if (page != Page.Import && page != Page.Ask) {
                Tabs(session.tab, session::navigate)
            }
        }
        if (confirmExit) {
            ConfirmClear("Leave Life Harness?", { confirmExit = false }, onExit)
        }
    }
}

@Composable
internal fun ConfirmClear(title: String, cancel: () -> Unit, confirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = cancel,
        title = { Section(title) },
        text = { Body("This clears the current transcript, answers and drafts from this session.") },
        confirmButton = { TextButton(onClick = confirm) { Text("Clear and continue") } },
        dismissButton = { TextButton(onClick = cancel) { Text("Cancel") } },
    )
}
