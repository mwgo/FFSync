package pl.mwgo.ffsync

import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan

/** The sun's height over the horizon, from NOAA's solar calculator, to about a tenth of a degree. */
object Sun {

    /** Degrees above the horizon at [time] (epoch ms) seen from [latitude], [longitude]; negative below it. */
    fun elevation(time: Long, latitude: Double, longitude: Double): Double {
        val julianDay = time / 86_400_000.0 + 2440587.5
        val t = (julianDay - 2451545.0) / 36525.0
        val meanLongitude = ((280.46646 + t * (36000.76983 + t * 0.0003032)) % 360.0 + 360.0) % 360.0
        val anomaly = 357.52911 + t * (35999.05029 - 0.0001537 * t)
        val eccentricity = 0.016708634 - t * (0.000042037 + 0.0000001267 * t)
        val m = rad(anomaly)
        val centre = sin(m) * (1.914602 - t * (0.004817 + 0.000014 * t)) +
            sin(2 * m) * (0.019993 - 0.000101 * t) + sin(3 * m) * 0.000289
        val omega = rad(125.04 - 1934.136 * t)
        val apparent = rad(meanLongitude + centre - 0.00569 - 0.00478 * sin(omega))
        val meanObliquity = 23.0 + (26.0 + (21.448 - t * (46.815 + t * (0.00059 - t * 0.001813))) / 60.0) / 60.0
        val obliquity = rad(meanObliquity + 0.00256 * cos(omega))
        val declination = asin(sin(obliquity) * sin(apparent))

        val y = tan(obliquity / 2).let { it * it }
        val l0 = rad(meanLongitude)
        val equationOfTime = 4 * Math.toDegrees(
            y * sin(2 * l0) - 2 * eccentricity * sin(m) + 4 * eccentricity * y * sin(m) * cos(2 * l0) -
                0.5 * y * y * sin(4 * l0) - 1.25 * eccentricity * eccentricity * sin(2 * m)
        )
        val utcMinutes = Math.floorMod(time, 86_400_000L) / 60_000.0
        val solarMinutes = ((utcMinutes + equationOfTime + 4 * longitude) % 1440.0 + 1440.0) % 1440.0
        val hourAngle = rad(solarMinutes / 4.0 - 180.0)
        val lat = rad(latitude)
        val cosZenith = (sin(lat) * sin(declination) + cos(lat) * cos(declination) * cos(hourAngle)).coerceIn(-1.0, 1.0)
        return 90.0 - Math.toDegrees(acos(cosZenith))
    }

    private fun rad(degrees: Double) = Math.toRadians(degrees)
}
