package life.harness.ui

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.*
import kotlinx.coroutines.*
import life.harness.runtime.VoiceRuntime
import life.harness.voice.PhoneRecorder

class PreviewActivity : ComponentActivity() {
    private val recorder by lazy { PhoneRecorder(this) }
    private var recording by mutableStateOf(false)
    private var interrupted by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        enableEdgeToEdge()
        val runtime = VoiceRuntime.get(this)
        setContent {
            LaunchedEffect(runtime) {
                withContext(Dispatchers.IO) {
                    try { runtime.resume() } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { /* VoiceInbox reports storage errors without logging contents. */ }
                }
            }
            HarnessHome(
                voiceInbox = { close ->
                    VoiceInbox(
                        runtime, recorder, recording, interrupted,
                        onRecording = { recording = it; interrupted = false },
                        close = close,
                    )
                },
                onExit = ::finish,
            )
        }
    }

    private fun interruptCapture() {
        if (recording) {
            recorder.discard()
            recording = false
            interrupted = true
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        if (!hasFocus) interruptCapture()
        super.onWindowFocusChanged(hasFocus)
    }

    override fun onPause() {
        interruptCapture()
        super.onPause()
    }
}
