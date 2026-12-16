import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import life.harness.ui.LifeHarnessScreen

fun main() = application {
    Window(
        onCloseRequest = ::exitApplication,
        title = "Life Harness · Local preview",
        state = rememberWindowState(width = 410.dp, height = 852.dp)
    ) {
        LifeHarnessScreen(onExit = ::exitApplication)
    }
}
