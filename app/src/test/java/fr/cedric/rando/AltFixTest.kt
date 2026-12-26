package fr.cedric.rando

import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.sin

/** Recalage de l'altitude sur le relief, sur une boucle simulée comme celle de Chez Garins. */
class AltFixTest {
    private val rnd = Random(5)
    private val n = 1500
    private fun terrain(i: Int) = 1080 + 140 * sin(Math.PI * i / n)        // monte puis redescend : une boucle
    private fun pos(i: Int) = TP(45.66 + 0.006 * sin(2 * Math.PI * i / n), 6.03 + 0.008 * kotlin.math.cos(2 * Math.PI * i / n))

    /** Ce qu'enregistre la montre : baromètre (forme juste + dérive météo), calage faux et « marche » à mi-parcours. */
    private fun samples(withBaro: Boolean) = (0 until n).map { i ->
        val p = pos(i)
        val baro = terrain(i) - 300 + 4.0 * i / n                            // atmosphère standard : décalé de 300 m, dérive 4 m
        val offset = if (i < n / 2) 330.0 else 260.0                         // calage GPS (+30 m), puis recalage sur l'itinéraire (−40 m)
        HikeSample(i * 2500L, p.lat, p.lon, baro + offset, 100, if (withBaro) baro else Double.NaN)
    }

    private fun check(name: String, s: List<HikeSample>, tol: Double, skipAroundStep: Boolean, failures: MutableList<String>) {
        val idx = AltFix.pickIndices(s)
        val dem = DoubleArray(idx.size) { terrain(idx[it]) + rnd.nextGaussian() * 3 }   // relief IGN : ± 3 m
        val d = AltFix.corrections(s, idx, dem)
        if (d == null) { failures.add("$name : pas de correction"); return }
        var worst = 0.0
        for (i in s.indices) {
            if (skipAroundStep && abs(i - n / 2) < 40) continue
            worst = maxOf(worst, abs(s[i].alt + d[i] - terrain(i)))
        }
        val gapLoop = abs((s.first().alt + d.first()) - (s.last().alt + d.last()))
        println("### Altitude $name : écart max au relief ${"%.1f".format(worst)} m · départ/arrivée de la boucle ${"%.1f".format(gapLoop)} m")
        if (worst > tol) failures.add("$name : écart au relief ${"%.1f".format(worst)} m > $tol m")
        if (gapLoop > 5) failures.add("$name : la boucle ne se referme pas (${"%.1f".format(gapLoop)} m)")
    }

    @Test
    fun recalage() {
        val failures = ArrayList<String>()
        check("avec baromètre brut", samples(true), 4.0, false, failures)
        check("anciennes randos", samples(false), 6.0, true, failures)

        // itinéraire parcouru : la boucle entière est reconnue, un autre tracé à côté non
        val track = samples(true)
        val route = (0 until 300).map { pos(it * n / 300) }
        val other = (0 until 300).map { TP(45.70 + it * 0.0001, 6.10) }
        val c1 = RouteDone.coverage(route, track); val c2 = RouteDone.coverage(other, track)
        println("### Itinéraire reconnu : ${"%.0f".format(c1 * 100)} % (autre tracé : ${"%.0f".format(c2 * 100)} %)")
        if (c1 < 0.95) failures.add("itinéraire parcouru couvert à ${c1} seulement")
        if (c2 > 0.05) failures.add("tracé étranger reconnu à ${c2}")
        println("=========== ALTITUDE : " + if (failures.isEmpty()) "OK" else failures.joinToString(" | "))
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }
}
