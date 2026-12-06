package pl.mwgo.ffsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProportionsTest {

    private fun standard(name: String) = Proportions.STANDARD.first { it.name == name }

    @Test
    fun everyLandscapeProportionHasItsPortraitTwin() {
        for (p in Proportions.STANDARD) {
            assertTrue(p.name, Proportions.STANDARD.any { kotlin.math.abs(it.ratio - 1 / p.ratio) < 1e-4f })
        }
        assertEquals(1, Proportions.STANDARD.count { it.ratio == 1f })
    }

    @Test
    fun namesTheProportionsAFrameHas() {
        assertEquals("3:2", Proportions.named(6000f / 4000f)?.name)
        assertEquals("9:16", Proportions.named(1080f / 1920f)?.name)
        assertNull(Proportions.named(1.6f))
    }

    @Test
    fun catchesTheNearestWithinReach() {
        // 900 by 600 widened to 905: 3:2 is 5 px away.
        assertEquals("3:2", Proportions.snap(905f, 600f, widthFree = true, heightFree = false, held = null, catch = 30f, release = 90f)?.name)
        assertNull(Proportions.snap(960f, 600f, widthFree = true, heightFree = false, held = null, catch = 30f, release = 90f))
    }

    @Test
    fun holdsUntilPulledWellPast() {
        val held = standard("3:2")
        assertEquals(held, Proportions.snap(960f, 600f, widthFree = true, heightFree = false, held = held, catch = 30f, release = 90f))
        assertNull(Proportions.snap(1000f, 600f, widthFree = true, heightFree = false, held = held, catch = 30f, release = 90f))
    }

    @Test
    fun onlyTheDraggedSideCounts() {
        // Width held still: 1000 by 760 reaches 4:3 only by its height, 10 px.
        assertEquals(10f, Proportions.distance(1000f, 760f, 4f / 3, widthFree = false, heightFree = true), 0.5f)
        assertFalse(Proportions.byWidth(1000f, 760f, 4f / 3, widthFree = false, heightFree = true))
        assertTrue(Proportions.byWidth(1000f, 760f, 4f / 3, widthFree = true, heightFree = false))
    }

    @Test
    fun aCornerMovesTheSideThatMovesLeast() {
        // 1010 by 1000: square by 10 px of width or of height; 1010 by 1000 to 1:1 either way.
        assertEquals("1:1", Proportions.snap(1010f, 1000f, widthFree = true, heightFree = true, held = null, catch = 30f, release = 90f)?.name)
        assertTrue(Proportions.byWidth(1010f, 1000f, 1f, widthFree = true, heightFree = true))
    }
}
