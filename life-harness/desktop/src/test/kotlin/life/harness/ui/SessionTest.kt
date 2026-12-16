package life.harness.ui

import kotlin.test.*

class SessionTest {
    @Test
    fun slideThreeReturnsFromItsSourceAndReopensFromDoing() {
        val s = Session()
        s.show(Page.Meeting)
        s.request(Format.Slides)
        assertEquals(Page.Compose, s.page)
        assertNull(s.draft)
        s.create()
        assertEquals(Tab.Doing, s.tab)
        val original = assertNotNull(s.draft)
        assertEquals("Watch requirements", original.title)
        assertEquals(5, original.claims.size)
        s.slide = 2
        val ref = original.claims[s.slide - 1].refs.single()
        s.inspect(ref)
        assertEquals(Page.Source, s.page)
        val (_, segment) = assertNotNull(s.resolve(ref))
        assertEquals("06:21", segment.locator)
        assertEquals("Dev", segment.speaker)
        s.back { fail("Source must return to review") }
        assertEquals(Page.Review, s.page)
        assertEquals(2, s.slide)
        s.navigate(Tab.Today)
        s.navigate(Tab.Doing)
        s.request(Format.Slides)
        assertEquals(Page.Review, s.page)
        assertSame(original, s.draft)
        assertEquals(2, s.slide)
        s.request(Format.Outline)
        s.create()
        assertEquals(setOf(Format.Slides, Format.Outline), s.formats)
        assertSame(original, s.draft)
    }

    @Test
    fun planQuotesRequireSelectionAndExpireWhenDeselected() {
        val s = Session()
        s.submit("Who owns the battery test?")
        val owner = assertNotNull(s.answer).refs.single()
        assertEquals("21:21", s.resolve(owner)?.second?.locator)
        s.navigate(Tab.Library)
        s.selectPlan(true)
        s.submit("What should the test include?")
        val planRef = assertNotNull(s.answer).refs.single()
        assertEquals("§ 2", s.resolve(planRef)?.second?.locator)
        s.navigate(Tab.Library)
        s.selectPlan(false)
        assertNull(s.answer)
        assertNull(s.resolve(planRef))
        assertNotNull(s.resolve(owner))
    }

    @Test
    fun failedImportPreservesDraftAndReplacementInvalidatesOldRevision() {
        val s = Session()
        s.importText("[02:14] A: We agreed to start in May.", "Review")
        s.request(Format.Outline)
        s.create()
        val original = assertNotNull(s.draft)
        val ref = original.claims.single().refs.single()
        assertFailsWith<IllegalArgumentException> { s.importText("", "Review") }
        assertSame(original, s.draft)
        assertNotNull(s.resolve(ref))
        s.importText("[02:14] B: We agreed to start in June.", "Review")
        assertNull(s.resolve(ref))
        assertNull(s.draft)
        assertTrue(s.formats.isEmpty())
        assertEquals(2, s.meeting.revision)
        assertEquals(Page.Meeting, s.page)
        s.selectPlan(true)
        assertFalse(s.includePlan)
        s.reset()
        assertTrue(s.sample)
        assertFalse(s.hasWork)
        assertEquals(Tab.Today, s.tab)
        assertEquals(Page.Home, s.page)
    }

    @Test
    fun backDiscardsUnsentRequestBeforeLeavingTheCompanion() {
        val s = Session()
        var exits = 0
        s.navigate(Tab.Library)
        s.request(Format.Outline)
        s.back { exits++ }
        assertNull(s.draft)
        assertEquals(Page.Home, s.page)
        assertEquals(Tab.Library, s.tab)
        s.back { exits++ }
        assertEquals(Tab.Today, s.tab)
        assertEquals(0, exits)
        s.back { exits++ }
        assertEquals(1, exits)
    }
}
