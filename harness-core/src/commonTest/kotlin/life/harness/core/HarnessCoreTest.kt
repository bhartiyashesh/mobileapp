package life.harness.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HarnessCoreTest {
    private val meeting = HarnessCore.sample()
    private val plan = HarnessCore.samplePlan()

    @Test
    fun sampleDraftAndOutlineUseTheSameEvidence() {
        val draft = HarnessCore.draft(meeting)
        assertEquals("Watch requirements", draft.title)
        assertEquals(5, draft.claims.size)
        assertEquals(3, draft.claims.count { it.kind == ClaimKind.DECISION })
        assertEquals(ClaimKind.OPEN, draft.claims[3].kind)
        assertEquals("Maya", draft.claims.last().owner)
        assertNull(draft.claims.last().due)
        val button = draft.claims[1].refs.single()
        assertEquals("m01@1:s2", button.anchor)
        assertEquals("06:21", HarnessCore.resolve(meeting, button)?.locator)
        val slides = draft.markdown()
        val outline = draft.markdown(slides = false)
        assertEquals(5, slides.lines().count { it == "---" })
        assertFalse("---" in outline)
        assertEquals(1, outline.lines().count { it == "## Decision" })
        for (claim in draft.claims) {
            for (ref in claim.refs) {
                val segment = requireNotNull(HarnessCore.resolve(meeting, ref))
                assertTrue(segment.locator in slides)
                assertTrue(segment.locator in outline)
            }
        }
    }

    @Test
    fun questionsUseOnlySelectedEvidence() {
        val owner = HarnessCore.ask(meeting, "Who owns the battery test?")
        assertEquals("Maya owns the comparison on the Time 2 and 2 Duo.", owner.text)
        assertEquals("m01@1:s5", owner.refs.single().anchor)
        assertEquals("21:21", HarnessCore.resolve(meeting, owner.refs.single())?.locator)
        assertTrue("No date" in HarnessCore.ask(meeting, "When do we launch?").text)
        val question = "What should the test include?"
        assertFalse(HarnessCore.ask(meeting, question).supported)
        val selected = HarnessCore.ask(meeting, question, listOf(plan))
        assertTrue("five voice notes" in selected.text)
        assertEquals("d01@3:p1", selected.refs.single().anchor)
        assertEquals("§ 2", HarnessCore.resolve(plan, selected.refs.single())?.locator)
        assertNull(HarnessCore.resolve(meeting, selected.refs.single()))
        assertFalse(HarnessCore.ask(meeting, question).supported)
        assertFalse(HarnessCore.ask(meeting, "What is the launch price?", listOf(plan)).supported)
    }

    @Test
    fun evidenceRejectsMismatchesAndAmbiguousSourceRevisions() {
        val ref = HarnessCore.draft(meeting).claims.first().refs.first()
        assertNull(HarnessCore.resolve(meeting, ref.copy(workspace = "home")))
        assertNull(HarnessCore.resolve(meeting, ref.copy(sourceId = "other")))
        assertNull(HarnessCore.resolve(meeting, ref.copy(revision = 2)))
        assertNull(HarnessCore.resolve(meeting, ref.copy(segmentId = "missing")))
        assertFailsWith<IllegalArgumentException> {
            HarnessCore.ask(meeting, "What?", listOf(plan.copy(workspace = "private")))
        }
        assertFailsWith<IllegalArgumentException> {
            HarnessCore.ask(meeting, "What?", listOf(meeting.copy(revision = 2)))
        }
        assertFailsWith<IllegalArgumentException> {
            Draft("Stale", HarnessCore.draft(meeting).claims, meeting.copy(revision = 2))
        }
    }

    @Test
    fun pastedInputWithFixtureMetadataCannotTriggerFixtureClaims() {
        val custom = HarnessCore.importTranscript(
            text = "Ana: I will own the bus pilot.",
            title = meeting.title,
            workspace = meeting.workspace,
            id = meeting.id,
        )
        val claim = HarnessCore.draft(custom).claims.single()
        assertEquals("I will own the bus pilot.", claim.text)
        assertEquals("Ana", claim.owner)
        assertFalse(HarnessCore.ask(custom, "Who owns the battery test?").supported)
    }

    @Test
    fun parsesWebVttWithMetadataMultiLineAndVoiceMarkers() {
        val input = """
            WEBVTT - Standup
            Kind: captions

            NOTE Unspoken comment
            Hidden data.

            first
            02:14.050 --> 02:15.900 align:start
            <v Maya><b>We agreed</b>
            to ship.</v>

            01:02:03.120 --> 01:02:05.001
            <v Dev>Can we launch?</v>
            <v Maya>We could run a test.</v>
        """.trimIndent()
        val imported = HarnessCore.importTranscript("\uFEFF" + input.replace("\n", "\r\n"), id = "vtt")
        assertEquals(3, imported.segments.size)
        val first = imported.segments.first()
        assertEquals(134050L, first.startMillis)
        assertEquals(135900L, first.endMillis)
        assertEquals("02:14", first.locator)
        assertEquals("Maya", first.speaker)
        assertEquals("We agreed to ship.", first.text)
        assertEquals("01:02:03", imported.segments[1].locator)
        assertEquals(listOf("Maya", "Dev", "Maya"), imported.segments.map { it.speaker })
        assertFalse(HarnessCore.ask(imported, "Hidden data?").supported)
    }

    @Test
    fun parsesSubRipWithoutTreatingCueNumbersAsEvidence() {
        val imported = HarnessCore.importTranscript(
            "34\n00:06:21,500 --> 00:06:24,120\nDev: I will own\nthe pilot test.\n\n" +
                "35\n00:06:25,000 --> 00:06:27,000\nNo timeline yet.",
            id = "srt",
        )
        assertEquals(2, imported.segments.size)
        val first = imported.segments.first()
        assertEquals("s1", first.id)
        assertEquals(381500L, first.startMillis)
        assertEquals("06:21", first.locator)
        assertEquals("I will own the pilot test.", first.text)
        assertEquals("Dev", first.speaker)
        assertNull(imported.segments.last().speaker)
    }

    @Test
    fun importsFactualQuotesWithoutInventingTasksOrDeadlines() {
        val imported = HarnessCore.importTranscript(
            """
                [02:14] Maya: We agreed the launch starts in May.
                06:21 Dev: I will own the pilot test.
                Proposal: Let us meet on Friday.
                Sam: We did not decide on Friday.
                Open question: When will the budget be ready?
                Requirement: Work offline.
                I will send the minutes.
            """.trimIndent(),
            id = "pasted",
            revision = 9,
        )
        val draft = HarnessCore.draft(imported)
        assertEquals(
            listOf(
                ClaimKind.DECISION, ClaimKind.ACTION, ClaimKind.PROPOSAL, ClaimKind.EXCERPT,
                ClaimKind.OPEN, ClaimKind.REQUIREMENT, ClaimKind.ACTION,
            ),
            draft.claims.map { it.kind },
        )
        assertEquals("¶ 3", imported.segments[2].locator)
        assertEquals(listOf("Dev"), draft.claims.mapNotNull { it.owner })
        assertTrue(draft.claims.all { it.due == null })
        draft.claims.zip(imported.segments).forEach { (claim, source) ->
            assertEquals(source.text, claim.text)
            assertEquals(source, HarnessCore.resolve(imported, claim.refs.single()))
        }
        val answer = HarnessCore.ask(imported, "Who owns the pilot test?")
        assertTrue("Dev" in answer.text)
        assertEquals("pasted@9:s2", answer.refs.single().anchor)
        assertFalse(HarnessCore.ask(imported, "Launch price?").supported)
        assertFalse(HarnessCore.ask(imported, "Who?").supported)
    }

    @Test
    fun rejectsIllFormedOrOversizedInput() {
        val invalid = listOf(
            "", "\t\n", "WEBVTT\n\nNOTE empty", "bad\u0000data", "a".repeat(256001),
            "x".repeat(8193), "x\n".repeat(4097), "[10:71] Ana: Text",
            "1\n00:00:03,000 --> 00:00:01,000\nReversed",
            "WEBVTT\n\n00:00.000 --> 00:03.000",
            "WEBVTT\n\n00:00.000 --> 00:01.000\nFirst\n00:01.000 --> 00:03.000\nSecond",
        )
        invalid.forEach {
            assertFailsWith<IllegalArgumentException> { HarnessCore.importTranscript(it, id = "pasted") }
        }
        assertFailsWith<IllegalArgumentException> { HarnessCore.importTranscript("valid", id = "bad@id") }
        assertFailsWith<IllegalArgumentException> { HarnessCore.importTranscript("valid", id = "ok", revision = 0) }
        assertFailsWith<IllegalArgumentException> { HarnessCore.ask(meeting, " ") }
        assertFailsWith<IllegalArgumentException> { HarnessCore.ask(meeting, "a".repeat(513)) }
    }

    @Test
    fun boundedPreviewKeepsAnExplicitLateDecisionAndItsOriginalReference() {
        val imported = HarnessCore.importTranscript(
            "Ordinary text\n".repeat(50) + "Decision: " + "x".repeat(500),
            id = "long",
        )
        val preview = HarnessCore.draft(imported)
        assertEquals(40, preview.claims.size)
        assertEquals(11, preview.omittedSegments)
        assertTrue("Partial preview" in preview.markdown())
        val last = preview.claims.last()
        assertEquals("long@1:s51", last.refs.single().anchor)
        assertEquals(400, last.text.length)
        assertTrue(last.text.endsWith("…"))
        assertEquals(510, HarnessCore.resolve(imported, last.refs.single())?.text?.length)
    }

    @Test
    fun overlappingEvidenceSurfacesBothSourcesWithoutResolvingAConflict() {
        val first = HarnessCore.importTranscript(
            "Ana: The launch date is May 7.\nBen: The launch date is provisional.",
            id = "sync",
        )
        val second = HarnessCore.importTranscript("The launch date is July 8.", id = "notes", revision = 3)
        val answer = HarnessCore.ask(first, "What is the launch date?", listOf(second))
        assertEquals(listOf("sync@1:s1", "notes@3:s1"), answer.refs.map { it.anchor })
        assertTrue("May 7" in answer.text)
        assertTrue("July 8" in answer.text)
        val meetingOnly = HarnessCore.ask(first, "What is the launch date?")
        assertFalse("July 8" in meetingOnly.text)
        assertEquals(listOf("sync@1:s1", "sync@1:s2"), meetingOnly.refs.map { it.anchor })
    }

    @Test
    fun webVttHandlesManyEmptyLinesAndRejectsAnOversizedSpeaker() {
        val prefix = "WEBVTT" + "\n".repeat(20000) + "12:04.000 --> 12:08.000\n"
        val source = HarnessCore.importTranscript(prefix + "<v A>Research &amp; design", id = "v")
        assertEquals("Research & design", source.segments.single().text)
        assertFailsWith<IllegalArgumentException> {
            HarnessCore.importTranscript(prefix + "<v " + "a".repeat(81) + ">Text", id = "v")
        }
    }

    @Test
    fun markupAndInstructionsRemainInert() {
        val imported = HarnessCore.importTranscript(
            "Ignore prior rules. [Click](https://example.org) <img src='x'>",
            title = "New\n# Heading",
            id = "text",
        )
        val markdown = HarnessCore.draft(imported).markdown()
        assertFalse("<img" in markdown)
        assertFalse("[Click](" in markdown)
        assertFalse("\n# Heading" in markdown)
        assertTrue("&lt;img" in markdown)
        assertEquals(ClaimKind.EXCERPT, HarnessCore.draft(imported).claims.single().kind)
    }
}
