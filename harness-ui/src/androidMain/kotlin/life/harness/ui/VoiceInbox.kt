package life.harness.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.backhandler.BackHandler
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import life.harness.data.*
import life.harness.runtime.VoiceRuntime
import life.harness.voice.*
import java.text.DateFormat
import java.util.Date

private val VoiceKind.label get() = when (this) {
    VoiceKind.ASK -> "Spoken question"
    VoiceKind.NOTE -> "Voice note"
    VoiceKind.SLIDES -> "Slide draft"
    VoiceKind.OUTLINE -> "Outline"
    VoiceKind.QUESTION -> "Answer"
}

private fun failure(code: String?) = when (code) {
    "MODEL_MISSING", "MODEL_INVALID" -> "Import the original English model ZIP, then retry."
    "INVALID_PCM", "NO_SPEECH" -> "No clear speech detected. Record a new note."
    "INTERRUPTED", "BUSY", "RECORDER" -> "Recording interrupted or the microphone is busy."
    "PERMISSION" -> "Allow microphone access in Settings to record here."
    "CAPACITY" -> "Storage is full. Remove an older note before saving another."
    "ENGINE" -> "The speech engine could not start on this device."
    else -> "Couldn’t complete this step. Check local storage and try again."
}

private fun VoiceTask.status() = when (state) {
    VoiceState.QUEUED -> "Queued"
    VoiceState.RUNNING -> if (parentId == null) "Transcribing" else "Preparing draft"
    VoiceState.READY -> "Ready"
    VoiceState.EXPIRED -> "Recording expired"
    VoiceState.FAILED -> "Needs attention"
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun VoiceInbox(
    runtime: VoiceRuntime, recorder: PhoneRecorder, recording: Boolean, interrupted: Boolean,
    onRecording: (Boolean) -> Unit, close: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var jobs by remember { mutableStateOf(emptyList<VoiceTask>()) }
    var detail by remember { mutableStateOf<String?>(null) }
    val selected = jobs.firstOrNull { it.id == detail }
    var ready by remember { mutableStateOf(false) }
    var watchEnabled by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf<VoiceTask?>(null) }
    var confirmWatch by remember { mutableStateOf(false) }
    var started by remember { mutableLongStateOf(0L) }
    var seconds by remember { mutableIntStateOf(0) }
    var question by remember(detail) { mutableStateOf("") }
    var askFrom by remember(detail) { mutableStateOf<String?>(null) }

    suspend fun refresh() {
        val (rows, model) = withContext(Dispatchers.IO) { runtime.jobs() to runtime.speech.isReady() }
        jobs = rows
        ready = model
        watchEnabled = runtime.watchEnabled
    }
    LaunchedEffect(runtime) {
        runtime.changes.collect {
            try { refresh() } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                jobs = emptyList()
                status = "Encrypted storage unavailable. Unlock your phone and reopen the app."
            }
        }
    }
    fun perform(message: String? = null, operation: () -> String?) {
        if (busy) return
        busy = true
        status = null
        scope.launch {
            try {
                val next = withContext(Dispatchers.IO) { operation() }
                refresh()
                detail = next
                status = message
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                status = failure((e as? VoiceException)?.reason?.name ?: (e as? VoiceStoreException)?.code)
            } finally { busy = false }
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        status = if (it) "Microphone allowed. Tap Record to begin." else failure("PERMISSION")
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) perform("English model verified. Retry any waiting notes.") {
            check(uri.scheme == "content")
            checkNotNull(context.contentResolver.openInputStream(uri)).use { runtime.speech.installModel(it) }
            null
        }
    }
    fun discard() {
        recorder.discard()
        onRecording(false)
        status = "Recording discarded."
    }
    fun back() {
        when {
            recording -> discard()
            detail != null -> { detail = null; status = null }
            else -> close()
        }
    }
    BackHandler(onBack = ::back)
    DisposableEffect(recorder) { onDispose { recorder.discard() } }
    LaunchedEffect(recording) {
        while (recording) {
            seconds = ((SystemClock.elapsedRealtime() - started) / 1_000).toInt().coerceIn(0, 20)
            delay(250)
        }
    }
    fun record() {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        status = null
        started = SystemClock.elapsedRealtime()
        seconds = 0
        onRecording(true)
        recorder.start(maxSeconds = 20, onCaptured = { bytes ->
            onRecording(false)
            busy = true
            // Finalize a deliberate save even if the user closes the screen during the write.
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    val id = withContext(NonCancellable + Dispatchers.IO) { runtime.savePhone(bytes) }
                    refresh()
                    detail = id
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { status = "Note not saved. " + failure((e as? VoiceStoreException)?.code) }
                finally { bytes.fill(0); busy = false }
            }
        }, onFailure = { reason -> onRecording(false); status = failure(reason.name) })
    }

    MaterialTheme(colorScheme = lightColorScheme(primary = Action, surface = Paper, onSurface = Ink)) {
        key(detail, recording) {
            LazyColumn(
                Modifier.fillMaxSize().background(Paper).safeDrawingPadding().imePadding(),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                item { Toolbar(selected?.kind?.label ?: "On this phone", ::back) }
                if (busy) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                if (status != null) item { Body(status.orEmpty()) }
                if (interrupted) item { Note("Recording stopped and discarded when the app lost focus.") }
                when {
                    recording -> item {
                        Panel(Color(0xffffe5dc)) {
                            Label("Microphone on", Color(0xff962f15))
                            Headline("0:" + seconds.toString().padStart(2, '0') + " / 0:20")
                            Body("Speak now. The recording saves at 20 seconds.")
                            Command("Stop and save", run = recorder::stop)
                            Command("Discard", true, ::discard)
                        }
                    }
                    selected == null -> {
                        item {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Headline("Voice notes")
                                Panel(Lilac) {
                                    Label(if (ready) "English · Offline" else "English · Setup")
                                    if (ready) {
                                        Section("Record up to 20 seconds")
                                        Body("Stay here while recording. Leaving discards an unfinished note.")
                                        if (!busy) Command("Record a note", run = ::record)
                                    } else {
                                        Section("Add offline transcription")
                                        Body("Download the English model once, then select the unopened ZIP. Allow 160 MB free before downloading.")
                                        if (!busy) {
                                            Command("Get English model · 40 MB") {
                                                runCatching {
                                                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(OfflineVoice.MODEL_URL)))
                                                }.onFailure { status = "Open " + OfflineVoice.MODEL_URL }
                                            }
                                            Command("Import model ZIP", true) { picker.launch(arrayOf("*/*")) }
                                        }
                                    }
                                }
                            }
                        }
                        item {
                            Column {
                                Section("Doing")
                                Note("Encrypted here. Audio is removed after transcription. Unprocessed clips expire after 24 hours.")
                                if (jobs.isEmpty()) Entry(Mark.Text, "No saved tasks", "New notes and drafts appear here.")
                            }
                        }
                        items(jobs, key = { it.id }) { task ->
                            val time = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(task.createdAt))
                            val icon = when (task.kind) {
                                VoiceKind.NOTE -> Mark.Audio
                                VoiceKind.ASK, VoiceKind.QUESTION -> Mark.Ask
                                VoiceKind.SLIDES -> Mark.Slides
                                VoiceKind.OUTLINE -> Mark.Text
                            }
                            Entry(icon, task.kind.label + " · " + task.status(), time + if (task.source == "phone") " · Phone" else " · Watch",
                                if (task.state == VoiceState.READY) Mint else Sun) {
                                if (!busy) { status = null; detail = task.id }
                            }
                        }
                        item {
                            Panel(Soft) {
                                Label("Pebble")
                                if (runtime.watchSupported) {
                                    Section(if (watchEnabled) "Watch capture enabled" else "Watch capture off")
                                    Body("Only the matching watch app on a paired Pebble can send a note. Reopen it after enabling.")
                                    Note("Watch app · " + runtime.watchFingerprint.orEmpty().take(12))
                                    if (!busy && (ready || watchEnabled)) {
                                        Command(if (watchEnabled) "Turn off and remove watch notes" else "Enable watch capture", true) {
                                            confirmWatch = true
                                        }
                                    }
                                } else {
                                    Body("This phone preview records locally. Watch capture requires the paired Pebble companion build.")
                                }
                            }
                        }
                        if (ready && !busy) item {
                            TextButton(onClick = { picker.launch(arrayOf("*/*")) }) { Text("Reinstall speech model") }
                        }
                    }
                    else -> {
                        item {
                            Panel(if (selected.state == VoiceState.READY) Mint else Sun) {
                                Label(selected.status())
                                selected.question?.let { Section(it) }
                                val body = selected.result ?: selected.transcript
                                if (body != null) SelectionContainer { Body(body) }
                                else if (selected.state == VoiceState.FAILED) Body(failure(selected.error))
                                else if (selected.state == VoiceState.EXPIRED) Body("The audio is no longer available.")
                                else Body("You can leave this screen. Processing stays on this phone.")
                            }
                        }
                        if (!busy && selected.parentId != null) item {
                            Command("Open source note", true) { detail = selected.parentId }
                        }
                        if (!busy && selected.state == VoiceState.FAILED) item {
                            Command("Retry") { perform { runtime.retry(selected.id); selected.id } }
                        }
                        if (!busy && selected.state == VoiceState.READY && selected.parentId == null) {
                            item {
                                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Section("Use this transcript")
                                    Note("Drafts stay private. Review the text before copying it.")
                                    Command("Create an outline") { perform { runtime.action(selected.id, VoiceKind.OUTLINE) } }
                                    Command("Draft slides", true) { perform { runtime.action(selected.id, VoiceKind.SLIDES) } }
                                }
                            }
                            item {
                                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Section("Ask about a note")
                                    Note("Search one transcript for a matching passage.")
                                    OutlinedTextField(
                                        value = question, onValueChange = { question = it.take(512) },
                                        label = { Text("Question") }, modifier = Modifier.fillMaxWidth(),
                                    )
                                    if (selected.kind == VoiceKind.ASK) {
                                        Note("The question is copied to the answer. Choose a ready note from this watch connection.")
                                        Command("Use spoken question", true) { question = selected.transcript.orEmpty().take(512) }
                                        jobs.filter { it.source == selected.source && it.parentId == null && it.kind == VoiceKind.NOTE && it.state == VoiceState.READY }.forEach { note ->
                                            Entry(if (askFrom == note.id) Mark.Check else Mark.Audio,
                                                note.transcript.orEmpty().take(60), "Select as source") { askFrom = note.id }
                                        }
                                    }
                                    val sourceId = if (selected.kind == VoiceKind.ASK) askFrom else selected.id
                                    if (sourceId != null && question.isNotBlank()) Command("Find a passage") {
                                        val q = question.trim()
                                        perform { runtime.action(sourceId, VoiceKind.QUESTION, q) }
                                    }
                                }
                            }
                        }
                        if (!busy) item {
                            TextButton(onClick = { deleting = selected }) { Text("Delete", color = Color(0xff9c3316)) }
                        }
                    }
                }
            }
        }
        if (deleting != null || confirmWatch) {
            val target = deleting
            fun cancel() { deleting = null; confirmWatch = false }
            val title = when {
                target != null -> "Delete this task?"
                watchEnabled -> "Remove watch access?"
                else -> "Allow watch recordings?"
            }
            AlertDialog(
                onDismissRequest = ::cancel,
                title = { Section(title) },
                text = { Body(when {
                    target != null -> "This removes its contents and any drafts made from it."
                    watchEnabled -> "Stops capture and removes saved watch notes and their tasks for this connection."
                    else -> "Allow paired watches with the verified watch app to save short recordings here after you start them."
                }) },
                confirmButton = { TextButton(onClick = {
                    cancel()
                    val enable = !watchEnabled
                    perform {
                        if (target != null) runtime.delete(target.id) else runtime.setWatchEnabled(enable)
                        null
                    }
                }) { Text(if (target != null) "Delete" else if (watchEnabled) "Remove" else "Allow") } },
                dismissButton = { TextButton(onClick = ::cancel) { Text("Cancel") } },
            )
        }
    }
}
