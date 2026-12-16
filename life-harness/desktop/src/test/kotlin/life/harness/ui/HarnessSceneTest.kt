package life.harness.ui

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/** Runs the real companion with CPU rendering. Only synthetic examples enter this scene. */
@OptIn(ExperimentalComposeUiApi::class)
class HarnessSceneTest {
    private class Screen(width: Int = 390, fontScale: Float = 1f) : AutoCloseable {
        private val scene = ImageComposeScene(width, 844, density = Density(1f, fontScale)) {
            LifeHarnessScreen {}
        }
        private var time = System.nanoTime()
        private val captures = System.getenv("HARNESS_SCREENSHOT_DIR")?.takeIf { it.isNotBlank() }?.let(::File)

        fun draw(name: String) {
            // Advance Compose's virtual clock without waiting on the host or requiring a live display.
            repeat(5) { frame ->
                time += 100_000_000L
                scene.render(time).use { image ->
                    if (frame == 4 && captures != null) {
                        captures.mkdirs()
                        File(captures, name + ".png").writeBytes(checkNotNull(image.encodeToData()).bytes)
                    }
                }
            }
        }

        private fun collect(node: SemanticsNode): List<SemanticsNode> =
            listOf(node) + node.children.flatMap(::collect)

        private fun nodes() = scene.semanticsOwners.flatMap { collect(it.rootSemanticsNode) }

        private fun SemanticsNode.label() = listOfNotNull(
            config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text },
            config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString(),
        ).joinToString(" ")

        fun expect(text: String) {
            assertTrue(nodes().any { text in it.label() }, "Missing visible text " + text)
        }

        fun click(label: String, next: String) {
            val node = nodes().firstOrNull {
                label in it.label() && it.config.getOrNull(SemanticsActions.OnClick) != null
            } ?: fail("No accessible control for " + label)
            assertTrue(node.config[SemanticsActions.OnClick].action!!.invoke())
            draw(next)
        }

        fun type(field: Int, value: String) {
            val editors = nodes().mapNotNull { it.config.getOrNull(SemanticsActions.SetText)?.action }
            assertTrue(editors[field](AnnotatedString(value)))
            draw("typed")
        }

        override fun close() = scene.close()
    }

    @Test
    fun reviewAndAskThroughAccessibleControls() = Screen().use { screen ->
        with(screen) {
            draw("today")
            click("Make a presentation", "prepare")
            click("Create private draft", "review")
            click("Slide 3", "slide3")
            expect("Give each button a job")
            click("06:21", "source")
            expect("Hold Back for song ID")
            click("Back", "return")
            expect("Give each button a job")
            click("Doing", "doing")
            expect("Ready for review")
            click("Library", "library")
            click("Product review", "meeting")
            click("Ask", "ask")
            click("Who owns", "answer")
            expect("Maya owns")
            click("21:21", "owner")
            expect("I will own the side-by-side battery test")
            click("Watch", "watch")
            click("Show exact time", "exact")
            expect("3:42 PM")
        }
    }

    @Test
    fun pastedMeetingAndTypedQuestionStayTogether() = Screen().use { screen ->
        with(screen) {
            draw("start")
            click("Paste a transcript", "import")
            type(0, "Pilot review")
            type(1, "[02:14] Sam: We agreed to run the pilot.\n[06:21] Kim: I will own the pilot test.")
            click("Use this transcript", "pasted")
            expect("Pilot review")
            click("Ask", "pasted-ask")
            type(0, "Who owns the pilot test?")
            click("Find an answer", "pasted-answer")
            expect("Kim")
            click("06:21", "pasted-source")
            expect("I will own the pilot test.")
        }
    }

    @Test
    fun compactTabsRemainReachableAtDoubleTextSize() = Screen(width = 320, fontScale = 2f).use { screen ->
        with(screen) {
            draw("today-compact")
            click("Library", "library-compact")
            expect("Sources")
            click("Doing", "doing-compact")
            expect("No drafts yet")
        }
    }
}
