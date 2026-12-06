package pl.mwgo.ffsync

import androidx.annotation.StringRes

/**
 * Which of the camera's film simulations suits what is being photographed,
 * where and in what light: only a hint, the camera is not changed.
 */
object FilmHint {

    enum class Subject(@StringRes val label: Int) {
        LANDSCAPE(R.string.subject_landscape),
        PORTRAIT(R.string.subject_portrait),
        STREET(R.string.subject_street),
        DETAIL(R.string.subject_detail),
        INDOOR(R.string.subject_indoor),
    }

    enum class Place(@StringRes val label: Int) {
        CITY(R.string.place_city),
        FOREST(R.string.place_forest),
        MOUNTAINS(R.string.place_mountains),
        WATER(R.string.place_water),
        OPEN(R.string.place_open),
    }

    /** In the order the sun climbs. */
    enum class Light(@StringRes val label: Int) {
        NIGHT(R.string.light_night),
        BLUE(R.string.light_blue),
        GOLDEN(R.string.light_golden),
        DAY(R.string.light_day),
        HARSH(R.string.light_harsh),
    }

    enum class Sky(@StringRes val label: Int) {
        CLEAR(R.string.sky_clear),
        CLOUDY(R.string.sky_cloudy),
        OVERCAST(R.string.sky_overcast),
    }

    enum class Film(val title: String, @StringRes val look: Int) {
        PROVIA("Provia", R.string.film_provia),
        VELVIA("Velvia", R.string.film_velvia),
        ASTIA("Astia", R.string.film_astia),
        CLASSIC_CHROME("Classic Chrome", R.string.film_classic_chrome),
        REALA_ACE("Reala Ace", R.string.film_reala_ace),
        PRO_NEG_HI("Pro Neg. Hi", R.string.film_pro_neg_hi),
        PRO_NEG_STD("Pro Neg. Std", R.string.film_pro_neg_std),
        CLASSIC_NEG("Classic Neg.", R.string.film_classic_neg),
        NOSTALGIC_NEG("Nostalgic Neg.", R.string.film_nostalgic_neg),
        ETERNA("Eterna", R.string.film_eterna),
        ACROS("Acros", R.string.film_acros),
        ACROS_YE("Acros+Ye", R.string.film_acros_ye),
        ACROS_R("Acros+R", R.string.film_acros_r),
    }

    data class Choice(val film: Film, val alternative: Film)

    /** What the light asks of a film, overcast daylight being flat whatever the sun's height. */
    @StringRes
    fun tip(subject: Subject, light: Light, sky: Sky?): Int = when {
        subject == Subject.INDOOR -> if (light <= Light.BLUE) R.string.tip_indoor_lamps else R.string.tip_indoor_window
        sky == Sky.OVERCAST && light >= Light.GOLDEN -> R.string.tip_flat
        light == Light.NIGHT -> R.string.tip_night
        light == Light.BLUE -> R.string.tip_blue
        light == Light.GOLDEN -> R.string.tip_golden
        light == Light.HARSH -> R.string.tip_harsh
        else -> R.string.tip_day
    }

    fun light(sunElevation: Double): Light = when {
        sunElevation < -6 -> Light.NIGHT
        sunElevation < -1 -> Light.BLUE
        sunElevation < 6 -> Light.GOLDEN
        sunElevation < 40 -> Light.DAY
        else -> Light.HARSH
    }

    fun sky(cloudCover: Int?): Sky? = when {
        cloudCover == null -> null
        cloudCover < 30 -> Sky.CLEAR
        cloudCover < 75 -> Sky.CLOUDY
        else -> Sky.OVERCAST
    }

    /** An unknown sky counts as clear, an unknown place as open country. */
    fun suggest(subject: Subject, place: Place?, light: Light, sky: Sky?): Choice {
        val flat = sky == Sky.OVERCAST && light >= Light.GOLDEN
        val city = place == Place.CITY
        val forest = place == Place.FOREST
        val pair = when (subject) {
            Subject.LANDSCAPE -> when {
                light == Light.NIGHT -> Film.ETERNA to Film.ACROS
                light == Light.BLUE -> Film.PROVIA to Film.ETERNA
                flat && city -> Film.CLASSIC_NEG to Film.ACROS
                flat -> Film.VELVIA to Film.CLASSIC_CHROME
                light == Light.GOLDEN && city -> Film.REALA_ACE to Film.NOSTALGIC_NEG
                light == Light.GOLDEN -> Film.VELVIA to Film.NOSTALGIC_NEG
                forest -> Film.ASTIA to Film.PROVIA
                city -> Film.CLASSIC_CHROME to Film.REALA_ACE
                light == Light.HARSH -> Film.PROVIA to Film.CLASSIC_CHROME
                else -> Film.VELVIA to Film.PROVIA
            }
            Subject.PORTRAIT -> when {
                light == Light.NIGHT -> Film.CLASSIC_NEG to Film.PRO_NEG_STD
                light == Light.BLUE -> Film.PRO_NEG_STD to Film.ASTIA
                flat -> Film.PRO_NEG_HI to Film.ASTIA
                light == Light.GOLDEN -> Film.NOSTALGIC_NEG to Film.ASTIA
                light == Light.HARSH -> Film.PRO_NEG_STD to Film.ASTIA
                else -> Film.ASTIA to Film.PRO_NEG_HI
            }
            Subject.STREET -> when {
                light == Light.NIGHT && city -> Film.CLASSIC_NEG to Film.ACROS
                light == Light.NIGHT -> Film.ETERNA to Film.ACROS
                light == Light.BLUE -> Film.CLASSIC_NEG to Film.ETERNA
                flat -> Film.CLASSIC_NEG to Film.ACROS_YE
                light == Light.GOLDEN -> Film.NOSTALGIC_NEG to Film.CLASSIC_NEG
                light == Light.HARSH -> Film.ACROS_R to Film.CLASSIC_CHROME
                else -> Film.CLASSIC_CHROME to Film.ACROS_R
            }
            Subject.DETAIL -> when {
                light == Light.NIGHT -> Film.ETERNA to Film.CLASSIC_CHROME
                light == Light.BLUE -> Film.ETERNA to Film.PROVIA
                flat -> Film.VELVIA to Film.PROVIA
                light == Light.GOLDEN -> Film.NOSTALGIC_NEG to Film.VELVIA
                city -> Film.CLASSIC_CHROME to Film.ACROS
                forest -> Film.VELVIA to Film.ASTIA
                else -> Film.PROVIA to Film.VELVIA
            }
            // Indoors the lamps or the window light the picture, whatever the place and sky outside.
            Subject.INDOOR -> when {
                light == Light.NIGHT -> Film.REALA_ACE to Film.CLASSIC_NEG
                light <= Light.GOLDEN -> Film.NOSTALGIC_NEG to Film.REALA_ACE
                else -> Film.REALA_ACE to Film.PRO_NEG_STD
            }
        }
        return Choice(pair.first, pair.second)
    }
}
