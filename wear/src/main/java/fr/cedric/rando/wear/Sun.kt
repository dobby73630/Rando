package fr.cedric.rando.wear

import java.util.Calendar
import java.util.TimeZone
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.tan

/** Coucher du soleil et fin du crépuscule, calculés sur la montre (sans réseau). */
object Sun {
    const val SUNSET = 90.833   // coucher officiel
    const val CIVIL = 96.0      // fin du crépuscule civil : il fait nuit

    /**
     * Heure (ms UTC) du coucher (zénith [zenith]) le jour UTC contenant [dayMs], à la position donnée.
     * Algorithme « Almanac for Computers » (US Naval Observatory). null : pas de coucher (été polaire…).
     */
    fun set(lat: Double, lon: Double, dayMs: Long, zenith: Double = SUNSET): Long? {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            timeInMillis = dayMs
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        val n = cal.get(Calendar.DAY_OF_YEAR)
        val lngHour = lon / 15.0
        val t = n + ((18 - lngHour) / 24)
        val m = 0.9856 * t - 3.289
        var l = m + 1.916 * sinD(m) + 0.020 * sinD(2 * m) + 282.634
        l = norm(l, 360.0)
        var ra = Math.toDegrees(atan(0.91764 * tanD(l)))
        ra = norm(ra, 360.0)
        ra += floor(l / 90) * 90 - floor(ra / 90) * 90
        ra /= 15
        val sinDec = 0.39782 * sinD(l)
        val cosDec = cos(asin(sinDec))
        val cosH = (cosD(zenith) - sinDec * sinD(lat)) / (cosDec * cosD(lat))
        if (cosH > 1 || cosH < -1) return null
        val hh = Math.toDegrees(acos(cosH)) / 15
        val localT = hh + ra - 0.06571 * t - 6.622
        val ut = norm(localT - lngHour, 24.0)
        return cal.timeInMillis + (ut * 3600_000).toLong()
    }

    private fun sinD(d: Double) = sin(Math.toRadians(d))
    private fun cosD(d: Double) = cos(Math.toRadians(d))
    private fun tanD(d: Double) = tan(Math.toRadians(d))
    private fun norm(v: Double, m: Double): Double { var x = v % m; if (x < 0) x += m; return x }
}
