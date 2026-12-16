package life.harness.core

// Synthetic examples from the Life Harness 0.9 fixtures. Never applied by title or source ID alone.
internal object ProductReview {
    fun meeting(): Meeting = Meeting(
        "studio", "m01", 1, "Product review",
        listOf(
            Segment("s1", 134, "Maya",
                "Keep the face quiet. We agreed the time stays in words and a tap on Up reveals the next thing."),
            Segment("s2", 381, "Dev",
                "The button map is settled. Hold Back for song ID, hold Up for a voice note, hold Down to ask. The middle button opens the menu."),
            Segment("s3", 728, "Maya",
                "The third decision is to draft privately. Cite the meeting for each requirement and let me review the result on the phone before anything is shared."),
            Segment("s4", 1060, "Dev",
                "We have not measured battery impact. Can we keep the watch running as long with the assistant enabled?"),
            Segment("s5", 1281, "Maya",
                "I will own the side-by-side battery test on the Time 2 and the 2 Duo. We can decide on a launch date after we have the results."),
        ),
    )

    fun plan(): Meeting = Meeting(
        "studio", "d01", 3, "Battery test plan",
        listOf(
            Segment("p1", null, null,
                "Compare identical 24-hour traces on stock and Harness builds on each watch. Include five voice notes and two reconnects. Publish current draw and time spent disconnected.", section = "§ 2"),
            Segment("p2", null, null,
                "The production release date is pending the power review.", section = "§ 3"),
        ),
    )

    fun draft(meeting: Meeting): Draft {
        fun ref(id: String) = Reference(meeting.workspace, meeting.id, meeting.revision, id)
        val claims = listOf(
            Claim("r1", ClaimKind.DECISION, "Keep the clock quiet",
                "Show time in words. One tap on Up reveals what comes next.",
                listOf(ref("s1"))),
            Claim("r2", ClaimKind.DECISION, "Give each button a job",
                "Hold Back to identify music, Up to record a note and Down to ask. Press Middle for the menu.",
                listOf(ref("s2"))),
            Claim("r3", ClaimKind.DECISION, "Review before sharing",
                "Create a private draft with a source for every requirement. Review it on the phone before sharing.",
                listOf(ref("s3"))),
            Claim("q1", ClaimKind.OPEN, "Battery impact is unknown",
                "Does enabling the assistant change battery life? Keep the launch date open until the test is complete.",
                listOf(ref("s4"), ref("s5"))),
            Claim("a1", ClaimKind.ACTION, "Compare both watches",
                "Maya owns the battery comparison on Pebble Time 2 and 2 Duo. No due date was agreed.",
                listOf(ref("s5")), owner = "Maya"),
        )
        return Draft("Watch requirements", claims, meeting)
    }

    fun answer(question: String, withPlan: Boolean): Answer? {
        val owner = Reference("studio", "m01", 1, "s5")
        return when (question.trim().lowercase().removeSuffix("?")) {
            "who owns the battery test" ->
                Answer("Maya owns the comparison on the Time 2 and 2 Duo.", listOf(owner))
            "when do we launch" ->
                Answer("No date was agreed. The team wants battery results first.", listOf(owner))
            "what should the test include" ->
                if (withPlan) Answer(
                    "Replay matching 24-hour traces with five voice notes and two reconnects. Report current draw and time disconnected.",
                    listOf(Reference("studio", "d01", 3, "p1")),
                ) else null
            "what is the launch price" ->
                Answer("I couldn’t find a price in the selected sources.", emptyList())
            else -> null
        }
    }
}
