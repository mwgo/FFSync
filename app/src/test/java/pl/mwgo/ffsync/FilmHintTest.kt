package pl.mwgo.ffsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.mwgo.ffsync.FilmHint.Film
import pl.mwgo.ffsync.FilmHint.Light
import pl.mwgo.ffsync.FilmHint.Place
import pl.mwgo.ffsync.FilmHint.Sky
import pl.mwgo.ffsync.FilmHint.Subject
import java.time.Instant

class FilmHintTest {

    private val krakow = 50.06 to 19.94

    private fun elevationAt(utc: String) =
        Sun.elevation(Instant.parse(utc).toEpochMilli(), krakow.first, krakow.second)

    @Test
    fun sunHighestAtMidsummerNoon() {
        assertEquals(90 - 50.06 + 23.44, elevationAt("2026-06-21T10:42:00Z"), 0.3)
    }

    @Test
    fun sunLowestAtMidsummerMidnight() {
        assertEquals(50.06 + 23.44 - 90, elevationAt("2026-06-21T22:42:00Z"), 0.3)
    }

    @Test
    fun sunRisesOnTheEquinoxAroundSixSolarTime() {
        // Sunrise in Kraków on 20 March 2026 is at 04:41 UTC.
        assertEquals(-0.8, elevationAt("2026-03-20T04:41:00Z"), 0.5)
    }

    @Test
    fun lightFollowsTheSun() {
        assertEquals(Light.NIGHT, FilmHint.light(-10.0))
        assertEquals(Light.BLUE, FilmHint.light(-3.0))
        assertEquals(Light.GOLDEN, FilmHint.light(2.0))
        assertEquals(Light.DAY, FilmHint.light(25.0))
        assertEquals(Light.HARSH, FilmHint.light(55.0))
    }

    @Test
    fun skyFromCloudCover() {
        assertEquals(null, FilmHint.sky(null))
        assertEquals(Sky.CLEAR, FilmHint.sky(10))
        assertEquals(Sky.CLOUDY, FilmHint.sky(50))
        assertEquals(Sky.OVERCAST, FilmHint.sky(90))
    }

    @Test
    fun suggestions() {
        assertEquals(Film.VELVIA, FilmHint.suggest(Subject.LANDSCAPE, Place.MOUNTAINS, Light.GOLDEN, Sky.CLEAR).film)
        assertEquals(Film.NOSTALGIC_NEG, FilmHint.suggest(Subject.PORTRAIT, Place.OPEN, Light.GOLDEN, Sky.CLEAR).film)
        assertEquals(Film.PRO_NEG_HI, FilmHint.suggest(Subject.PORTRAIT, Place.FOREST, Light.DAY, Sky.OVERCAST).film)
        assertEquals(Film.ACROS_R, FilmHint.suggest(Subject.STREET, Place.CITY, Light.HARSH, Sky.CLEAR).film)
        assertEquals(Film.CLASSIC_NEG, FilmHint.suggest(Subject.STREET, Place.CITY, Light.NIGHT, null).film)
        assertEquals(Film.REALA_ACE, FilmHint.suggest(Subject.INDOOR, Place.CITY, Light.NIGHT, Sky.CLEAR).film)
        // Clouds do not flatten the night.
        assertEquals(Film.ETERNA, FilmHint.suggest(Subject.LANDSCAPE, null, Light.NIGHT, Sky.OVERCAST).film)
    }

    @Test
    fun everyCaseHasTwoDifferentFilms() {
        for (subject in Subject.entries) for (light in Light.entries) for (sky in Sky.entries + null)
            for (place in Place.entries + null) {
                val choice = FilmHint.suggest(subject, place, light, sky)
                assertTrue("$subject $place $light $sky", choice.film != choice.alternative)
            }
    }

    @Test
    fun surroundings() {
        val flat = listOf(300.0, 305.0, 298.0, 302.0, 310.0)
        assertEquals(Place.CITY, Surroundings.classify(emptySet(), 173, 3, flat))
        assertEquals(Place.CITY, Surroundings.classify(setOf("landuse=residential"), 8, 0, flat))
        assertEquals(Place.FOREST, Surroundings.classify(setOf("landuse=forest"), 0, 1, flat))
        assertEquals(Place.WATER, Surroundings.classify(emptySet(), 2, 1, flat))
        assertEquals(Place.MOUNTAINS, Surroundings.classify(emptySet(), 0, 0, listOf(1009.0, 953.0, 1195.0, 1092.0, 1191.0)))
        assertEquals(Place.MOUNTAINS, Surroundings.classify(emptySet(), 0, 0, listOf(500.0, 420.0, 680.0, 510.0, 490.0)))
        assertEquals(Place.OPEN, Surroundings.classify(setOf("landuse=farmland"), 3, 0, flat))
    }

    @Test
    fun cellsAreRounded() {
        assertEquals("50.062,19.938", Surroundings.cell(50.0617, 19.9373))
    }
}
