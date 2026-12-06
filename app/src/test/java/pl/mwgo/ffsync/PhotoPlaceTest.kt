package pl.mwgo.ffsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PhotoPlaceTest {

    // DSCF0366: taken 2026-11-08 10:10:02 +01:00, its place fixed at 09:03:27 UTC.
    private val taken = 1_794_129_002_000L

    @Test
    fun `capture time is read with its offset`() {
        assertEquals(taken, PhotoPlace.parse("2026:11:08 10:10:02", "+01:00"))
    }

    @Test
    fun `gps time is read as utc rationals`() {
        assertEquals(taken - 395_000L, PhotoPlace.gpsTime("2026:11:08", "9/1,3/1,27/1"))
        assertEquals(taken - 395_000L, PhotoPlace.gpsTime("2026:11:08", "09:03:27"))
    }

    @Test
    fun `place between two fixes is interpolated`() {
        val before = LocationTrack.Fix(taken - 20_000, 50.0, 19.0, 400.0, 5f)
        val after = LocationTrack.Fix(taken + 20_000, 50.002, 19.002, 410.0, 10f)
        val place = LocationTrack.placeAt(listOf(before, after), taken)!!
        assertEquals(50.001, place.latitude, 1e-9)
        assertEquals(19.001, place.longitude, 1e-9)
        assertEquals(405.0, place.altitude, 1e-9)
        assertEquals(taken, place.time)
    }

    @Test
    fun `a single fix counts only when close`() {
        val near = LocationTrack.Fix(taken + 30_000, 50.0, 19.0, 400.0, 5f)
        assertEquals(near, LocationTrack.placeAt(listOf(near), taken))
        val far = LocationTrack.Fix(taken + 90_000, 50.0, 19.0, 400.0, 5f)
        assertNull(LocationTrack.placeAt(listOf(far), taken))
    }
}
