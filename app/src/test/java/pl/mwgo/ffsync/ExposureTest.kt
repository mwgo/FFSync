package pl.mwgo.ffsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

class ExposureTest {

    private fun linear(level: Int): Double {
        val v = level / 255.0
        return if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
    }

    @Test
    fun noCompensationLeavesEveryLevel() {
        assertEquals((0 until 256).toList(), Exposure.table(0).toList())
    }

    @Test
    fun oneStopUpDoublesTheLight() {
        val table = Exposure.table(3)
        for (level in listOf(20, 60, 100, 150)) {
            assertEquals(2 * linear(level), linear(table[level]), 2 * linear(level) * 0.04)
        }
    }

    @Test
    fun oneStopDownHalvesTheLight() {
        val table = Exposure.table(-3)
        for (level in listOf(60, 120, 200, 255)) {
            assertEquals(linear(level) / 2, linear(table[level]), linear(level) * 0.02)
        }
    }

    @Test
    fun brighteningClipsAtWhiteAndKeepsBlack() {
        val table = Exposure.table(Exposure.MAX_STEPS)
        assertEquals(0, table[0])
        assertEquals(255, table[255])
        assertEquals(255, table[128])
    }

    @Test
    fun levelsKeepTheirOrderAtEveryStep() {
        for (thirds in -Exposure.MAX_STEPS..Exposure.MAX_STEPS) {
            val table = Exposure.table(thirds)
            for (level in 1 until 256) assertTrue("$thirds at $level", table[level] >= table[level - 1])
        }
    }

    @Test
    fun labelsReadAsOnTheDial() {
        assertEquals("0", Exposure.label(0))
        assertEquals("+⅓", Exposure.label(1))
        assertEquals("+⅔", Exposure.label(2))
        assertEquals("+1", Exposure.label(3))
        assertEquals("+1⅓", Exposure.label(4))
        assertEquals("−1⅔", Exposure.label(-5))
        assertEquals("−⅓", Exposure.label(-1))
        assertEquals("+3", Exposure.label(9))
    }

    @Test
    fun lumaWeighsGreenMost() {
        assertEquals(255, Exposure.luma(255, 255, 255))
        assertTrue(Exposure.luma(0, 255, 0) > Exposure.luma(255, 0, 0))
        assertTrue(Exposure.luma(255, 0, 0) > Exposure.luma(0, 0, 255))
    }
}
