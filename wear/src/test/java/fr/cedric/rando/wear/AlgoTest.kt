package fr.cedric.rando.wear

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class AlgoTest {
    private fun utc(y: Int, m: Int, d: Int) = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
        clear(); set(y, m - 1, d, 12, 0, 0)
    }.timeInMillis

    private fun hourUtc(ms: Long) = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = ms }
        .let { it.get(Calendar.HOUR_OF_DAY) + it.get(Calendar.MINUTE) / 60.0 }

    @Test fun sunsetChamberyDecember() {
        // Chambéry, 7 décembre : coucher vers 16 h 50 locales (15 h 50 UTC)
        val s = Sun.set(45.57, 5.92, utc(2026, 12, 7))
        assertNotNull(s)
        val h = hourUtc(s!!)
        println("coucher déc. UTC = $h")
        assertTrue("coucher $h", h in 15.6..16.1)
        val dusk = Sun.set(45.57, 5.92, utc(2026, 12, 7), Sun.CIVIL)!!
        assertTrue("nuit après coucher", dusk > s && dusk - s in 20 * 60_000L..45 * 60_000L)
    }

    @Test fun sunsetChamberyJune() {
        // 21 juin : coucher vers 21 h 25 locales (19 h 25 UTC)
        val h = hourUtc(Sun.set(45.57, 5.92, utc(2026, 6, 21))!!)
        println("coucher juin UTC = $h")
        assertTrue("coucher $h", h in 19.2..19.7)
    }

    /** Profil synthétique : plat 1 km, montée 2 km +300 m (avec un replat de 5 m), plat, descente, petite montée 1 km +60 m, plat. */
    @Test fun climbsDetection() {
        val pts = ArrayList<Pair<Double, Double>>() // distance, altitude
        var d = 0.0; var e = 1000.0
        fun go(len: Double, de: Double) { val steps = (len / 10).toInt(); repeat(steps) { d += 10; e += de / steps; pts.add(d to e) } }
        pts.add(0.0 to e)
        go(1000.0, 0.0)
        go(1000.0, 150.0); go(100.0, -5.0); go(1000.0, 155.0)
        go(500.0, 0.0)
        go(1500.0, -250.0)
        go(1000.0, 60.0)
        go(300.0, 0.0)
        val cum = DoubleArray(pts.size) { pts[it].first }
        val ele = DoubleArray(pts.size) { pts[it].second }
        val c = Climbs.detect(cum, ele).climbs
        c.forEach { println("montée ${it.startDist}-${it.endDist} : +${it.gain} m, ${(it.avgGrade * 100)} %, max ${(it.maxGrade * 100)} %") }
        assertEquals(2, c.size)
        assertEquals(300.0, c[0].gain, 20.0)
        assertEquals(1000.0, c[0].startDist, 120.0)
        assertEquals(60.0, c[1].gain, 12.0)
    }

    @Test fun effortHours() {
        // 12 km, 800 m D+, 800 m D- : 3 h à plat, 2 h 40 + 1 h 36 en dénivelé → 4,27 + 1,5 = 5,77 h
        assertEquals(5.77, Effort.hours(12000.0, 800.0, 800.0), 0.05)
    }
}
