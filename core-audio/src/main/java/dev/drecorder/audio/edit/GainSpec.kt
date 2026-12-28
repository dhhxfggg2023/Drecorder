package dev.drecorder.audio.edit

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Volume gain expressed in permille of amplitude: [UNITY_PERMILLE] (1000) is 1.00x
 * (0 dB), 500 is 0.50x (-6.02 dB), 2000 is 2.00x (+6.02 dB).
 *
 * One stored unit backs both ways of showing gain — decibels and amplitude
 * ratio. Switching the display unit in settings only changes how this integer is
 * formatted and how a slider reads, never the integer itself, so a value chosen
 * in either unit never drifts from round-trip conversion.
 */
object GainSpec {
    const val MIN_PERMILLE = 250
    const val UNITY_PERMILLE = 1000
    const val MAX_PERMILLE = 4000

    const val MIN_DB = -12f
    const val MAX_DB = 12f
    const val MULT_MIN = MIN_PERMILLE / 1000f
    const val MULT_MAX = MAX_PERMILLE / 1000f

    /** Slider and minus/plus button step in decibels: 0.1 dB -> 241 stops. */
    const val DB_STEP = 0.1f

    /** Slider and minus/plus button step as an amplitude ratio: 0.01x -> 376 stops. */
    const val MULT_STEP_PERMILLE = 10

    fun clamp(permille: Int): Int = permille.coerceIn(MIN_PERMILLE, MAX_PERMILLE)

    /** Exact linear multiplier for PCM math: 1000 maps to 1f without float pow error. */
    fun linear(permille: Int): Float = clamp(permille) / 1000f

    fun permilleForDb(db: Float): Int {
        val safeDb = if (db.isNaN()) 0f else db.coerceIn(MIN_DB, MAX_DB)
        return clamp((1000.0 * 10.0.pow(safeDb / 20.0)).roundToInt())
    }

    /** Snaps to the nearest 0.1 dB stop before converting, for sliders and buttons. */
    fun permilleForDbStepped(db: Float): Int {
        val safeDb = if (db.isNaN()) 0f else db.coerceIn(MIN_DB, MAX_DB)
        return permilleForDb((safeDb / DB_STEP).roundToInt() * DB_STEP)
    }

    fun permilleForMultiplier(multiplier: Float): Int {
        val safe = if (multiplier.isNaN()) 1f else multiplier
        return clamp((safe * 1000f).roundToInt())
    }

    /** Snaps to the nearest 0.01x stop before converting, for sliders and buttons. */
    fun permilleForMultiplierStepped(multiplier: Float): Int {
        val safe = if (multiplier.isNaN()) 1f else multiplier
        val index = ((safe - MULT_MIN) * 1000f / MULT_STEP_PERMILLE).roundToInt()
        return clamp(MIN_PERMILLE + index * MULT_STEP_PERMILLE)
    }

    fun dbForPermille(permille: Int): Float =
        (20.0 * log10(clamp(permille) / 1000.0)).toFloat()

    fun multiplierForPermille(permille: Int): Float = clamp(permille) / 1000f

    /** One minus/plus click in dB mode, moving on the exact 0.5 dB grid. */
    fun stepDb(permille: Int, up: Boolean): Int {
        val currentDb = (dbForPermille(permille) / DB_STEP).roundToInt() * DB_STEP
        val nextDb = (if (up) currentDb + DB_STEP else currentDb - DB_STEP).coerceIn(MIN_DB, MAX_DB)
        return permilleForDb(nextDb)
    }

    /** One minus/plus click in ratio mode, moving on the exact 0.05x grid. */
    fun stepMultiplier(permille: Int, up: Boolean): Int {
        val currentIndex = ((clamp(permille) - MIN_PERMILLE).toFloat() / MULT_STEP_PERMILLE).roundToInt()
        val maxIndex = (MAX_PERMILLE - MIN_PERMILLE) / MULT_STEP_PERMILLE
        val nextIndex = (currentIndex + if (up) 1 else -1).coerceIn(0, maxIndex)
        return MIN_PERMILLE + nextIndex * MULT_STEP_PERMILLE
    }

    fun canStepDb(permille: Int, up: Boolean): Boolean =
        stepDb(permille, up) != clamp(permille)

    fun canStepMultiplier(permille: Int, up: Boolean): Boolean =
        stepMultiplier(permille, up) != clamp(permille)

    /** Formats like "+6 dB", "-3.5 dB", or "0 dB" (no trailing .0, no locale drift). */
    fun formatDb(permille: Int, signed: Boolean = true): String {
        val tenths = (dbForPermille(permille) * 10f).roundToInt()
        val absTenths = abs(tenths)
        val whole = absTenths / 10
        val rem = absTenths % 10
        val number = if (rem == 0) "$whole" else "$whole.$rem"
        val sign = when {
            tenths > 0 && signed -> "+"
            tenths < 0 -> "-"
            else -> ""
        }
        return "$sign$number dB"
    }

    /** Compact button caption form: "+6dB", "-3.5dB". */
    fun formatDbCompact(permille: Int): String = formatDb(permille, signed = true).replace(" ", "")

    /** Formats as a two-decimal ratio rounded from permille: "2.00x", "1.41x", "0.25x". */
    fun formatMultiplier(permille: Int): String {
        val hundredths = (clamp(permille) / 10.0).roundToInt()
        val whole = hundredths / 100
        val frac = hundredths % 100
        val fracText = if (frac < 10) "0$frac" else "$frac"
        return "$whole.$fracText"
    }
}
