package pl.mwgo.ffsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.mwgo.ffsync.FujiPtp.ObjectInfo

class CameraListingTest {

    private fun info(handle: Int, name: String = "DSCF%04d.JPG".format(handle)) =
        ObjectInfo(handle, 0x3801, 1_000L + handle, 7728, 5152, name, "20261120T1000%02d".format(handle % 60))

    private val known = (1..10).associateWith { info(it) }

    @Test
    fun probesTheFirstMiddleAndLastStillListed() {
        assertEquals(listOf(1, 6, 10), CameraListing.probes((1..12).toList(), known))
        assertEquals(listOf(3, 7, 10), CameraListing.probes(listOf(3, 5, 7, 9, 10, 11), known))
    }

    @Test
    fun nothingToProbeWithoutAnEarlierLook() {
        assertEquals(emptyList<Int>(), CameraListing.probes((1..5).toList(), emptyMap()))
        assertEquals(emptyList<Int>(), CameraListing.probes(listOf(20, 21), known))
    }

    @Test
    fun oneProbeForASinglePicture() {
        assertEquals(listOf(4), CameraListing.probes(listOf(4), known))
    }

    @Test
    fun trustedOnlyWhenEveryProbeAnswersTheSame() {
        assertTrue(CameraListing.trusted(mapOf(1 to info(1), 10 to info(10)), known))
        // Numbers shifted by a picture deleted in the camera.
        assertFalse(CameraListing.trusted(mapOf(1 to info(1), 10 to info(10, "DSCF0011.JPG")), known))
        assertFalse(CameraListing.trusted(mapOf(1 to info(1), 10 to null), known))
        assertFalse(CameraListing.trusted(emptyMap(), known))
    }

    @Test
    fun keptForTheSameCameraOnly() {
        val text = CameraListing.encode("AA:BB", known.values)
        assertEquals(known, CameraListing.decode(text, "AA:BB"))
        assertEquals(emptyMap<Int, ObjectInfo>(), CameraListing.decode(text, "CC:DD"))
    }
}
