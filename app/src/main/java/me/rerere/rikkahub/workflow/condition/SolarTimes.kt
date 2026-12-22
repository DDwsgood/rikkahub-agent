package me.rerere.rikkahub.workflow.condition

import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.tan

/**
 * Phase 12 — sunrise / sunset computation, NOAA solar position formula inline (no
 * network calls, no extra deps). Accuracy is ±2 minutes for the latitude band where
 * Earth's atmosphere matters; the formula degenerates at high latitudes when the sun
 * doesn't rise/set on the given day, which is signalled by the helpers returning null.
 *
 * References:
 *   - NOAA Solar Calculator (Spencer-Fourier eqs)
 *   - https://gml.noaa.gov/grad/solcalc/calcdetails.html
 *
 * The formula is purely arithmetic — no JVM-only Math edge cases. Pure-JVM tests in
 * SolarTimesTest pin two known locations to ±2 min.
 */
object SolarTimes {

    /** Solar zenith angle for "civil" sunrise/sunset; standard refraction-corrected value. */
    private const val ZENITH_DEG = 90.833

    /**
     * Sunrise time on [date] at [(lat, lng)] in [zone]. Null if the sun doesn't rise
     * on this date (high-latitude polar day/night). Returns the local clock time.
     */
    fun sunriseAt(date: LocalDate, lat: Double, lng: Double, zone: ZoneId): LocalTime? =
        compute(date, lat, lng, zone, sunrise = true)

    /** Sunset time on [date] at [(lat, lng)] in [zone]. Null if no sunset on this date. */
    fun sunsetAt(date: LocalDate, lat: Double, lng: Double, zone: ZoneId): LocalTime? =
        compute(date, lat, lng, zone, sunrise = false)

    /** Distinguishes ordinary days from high-latitude polar day (never sunset) / polar night. */
    private enum class SolarState { NORMAL, POLAR_DAY, POLAR_NIGHT }

    /** True if [now] is after sunset (with [offsetMinutes] applied) for [date]. */
    fun isAfterSunset(now: ZonedDateTime, lat: Double, lng: Double, offsetMinutes: Int): Boolean {
        // A night spans midnight. Before today's sunrise, "after sunset" still refers to
        // LAST night's sunset (yesterday's date) — today's own sunset is still hours away
        // this same calendar date, so comparing against it wrongly reports "not after
        // sunset" for the entire post-midnight half of the night.
        val today = now.toLocalDate()
        val stateToday = solarState(today, lat, lng)
        if (stateToday == SolarState.POLAR_DAY) return false
        if (stateToday == SolarState.POLAR_NIGHT) return true
        val sunriseToday = sunriseAt(today, lat, lng, now.zone)
        val referenceDate = if (sunriseToday != null && now.toLocalTime().isBefore(sunriseToday)) {
            today.minusDays(1)
        } else {
            today
        }
        if (referenceDate != today) {
            when (solarState(referenceDate, lat, lng)) {
                SolarState.POLAR_DAY -> return false
                SolarState.POLAR_NIGHT -> return true
                SolarState.NORMAL -> Unit
            }
        }
        val sunset = sunsetAt(referenceDate, lat, lng, now.zone) ?: return false
        val cutoff = referenceDate.atTime(sunset).plusMinutes(offsetMinutes.toLong()).atZone(now.zone)
        return !now.isBefore(cutoff)
    }

    /** True if [now] is before sunrise (with [offsetMinutes] applied) for [date]. */
    fun isBeforeSunrise(now: ZonedDateTime, lat: Double, lng: Double, offsetMinutes: Int): Boolean {
        val today = now.toLocalDate()
        when (solarState(today, lat, lng)) {
            SolarState.POLAR_DAY -> return false
            SolarState.POLAR_NIGHT -> return true
            SolarState.NORMAL -> Unit
        }
        val sunrise = sunriseAt(today, lat, lng, now.zone) ?: return false
        val cutoff = today.atTime(sunrise).plusMinutes(offsetMinutes.toLong()).atZone(now.zone)
        return now.isBefore(cutoff)
    }

    private fun solarState(date: LocalDate, lat: Double, lng: Double): SolarState {
        val n = date.dayOfYear
        val lngHour = lng / 15.0
        val tApprox = n + ((6 - lngHour) / 24.0)
        val m = (0.9856 * tApprox) - 3.289
        var l = m + (1.916 * sin(m.deg())) + (0.020 * sin(2 * m.deg())) + 282.634
        l = l.normalize(360.0)
        val sinDec = 0.39782 * sin(l.deg())
        val cosDec = cos(asin(sinDec))
        val cosH = (cos(ZENITH_DEG.deg()) - (sinDec * sin(lat.deg()))) /
                (cosDec * cos(lat.deg()))
        return when {
            cosH > 1.0 -> SolarState.POLAR_NIGHT // sun never rises
            cosH < -1.0 -> SolarState.POLAR_DAY // sun never sets
            else -> SolarState.NORMAL
        }
    }

    private fun compute(date: LocalDate, lat: Double, lng: Double, zone: ZoneId, sunrise: Boolean): LocalTime? {
        // Day of the year, 1..366.
        val n = date.dayOfYear

        // 1. Convert longitude to hour value, approximate time.
        val lngHour = lng / 15.0
        val tApprox = if (sunrise) n + ((6 - lngHour) / 24.0) else n + ((18 - lngHour) / 24.0)

        // 2. Sun's mean anomaly.
        val m = (0.9856 * tApprox) - 3.289

        // 3. Sun's true longitude.
        var l = m + (1.916 * sin(m.deg())) + (0.020 * sin(2 * m.deg())) + 282.634
        l = l.normalize(360.0)

        // 4. Right ascension.
        var ra = atanDeg(0.91764 * tan(l.deg()))
        ra = ra.normalize(360.0)
        // Adjust RA into the same quadrant as L.
        val lQuadrant = (l / 90.0).toInt() * 90.0
        val raQuadrant = (ra / 90.0).toInt() * 90.0
        ra += (lQuadrant - raQuadrant)
        ra /= 15.0  // hours

        // 5. Sun's declination.
        val sinDec = 0.39782 * sin(l.deg())
        val cosDec = cos(asin(sinDec))

        // 6. Local hour angle.
        val cosH = (cos(ZENITH_DEG.deg()) - (sinDec * sin(lat.deg()))) /
                (cosDec * cos(lat.deg()))
        if (cosH > 1.0) return null   // sun never rises (polar night)
        if (cosH < -1.0) return null  // sun never sets (polar day)
        val h = if (sunrise) {
            (360.0 - acos(cosH).rad()) / 15.0
        } else {
            acos(cosH).rad() / 15.0
        }

        // 7. Local mean time.
        var t = h + ra - (0.06571 * tApprox) - 6.622

        // 8. Adjust to UTC then to local zone. Keep the raw (possibly negative or >24)
        // hour offset so a UTC day rollover isn't dropped before the zone conversion —
        // discarding it shifts the local date (and breaks DST-transition days by an hour).
        val utcSeconds = ((t - lngHour) * 3600.0).roundToLong()
        val utc = date.atStartOfDay(ZoneId.of("UTC")).plusSeconds(utcSeconds)
        val local = utc.withZoneSameInstant(zone)
        return local.toLocalTime().withSecond(0).withNano(0)
    }

    private fun Double.deg(): Double = this * (PI / 180.0)
    private fun Double.rad(): Double = this * (180.0 / PI)
    private fun atanDeg(x: Double): Double = (kotlin.math.atan(x) * 180.0 / PI)
    private fun Double.normalize(modulus: Double): Double {
        var v = this
        while (v < 0) v += modulus
        while (v >= modulus) v -= modulus
        return v
    }
}
