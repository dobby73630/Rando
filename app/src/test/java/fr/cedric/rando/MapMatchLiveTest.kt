package fr.cedric.rando

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * Recalage réel : on bruite un tracé connu (comme un GPS de montre), on télécharge les chemins
 * du couloir (OpenStreetMap) et on vérifie que la trace recalée retrouve la bonne longueur.
 */
class MapMatchLiveTest {
    private fun noisy(track: List<TP>, sigma: Double, seed: Long): List<HikeSample> {
        val rnd = Random(seed)
        val out = ArrayList<HikeSample>()
        var t = 0L
        for (i in 1 until track.size) {
            val a = track[i - 1]; val b = track[i]
            val d = Geo.dist(a, b); val steps = maxOf(1, (d / 3.0).toInt())
            for (k in 0 until steps) {
                val f = k.toDouble() / steps
                val la = a.lat + (b.lat - a.lat) * f + rnd.nextGaussian() * sigma / 111000
                val lo = a.lon + (b.lon - a.lon) * f + rnd.nextGaussian() * sigma / 78000
                out.add(HikeSample(t, la, lo, 500.0, 110)); t += 2500
            }
        }
        return out
    }

    private fun case(name: String, track: List<TP>, failures: MutableList<String>) {
        val truth = Geo.length(track)
        val raw = noisy(track, 7.0, 3)
        val json = runBlocking { RoutingGraph.corridor(raw.map { TP(it.lat, it.lon) }) }
        if (json == null) { failures.add("$name : chemins non téléchargés (${Http.lastError})"); return }
        val g = PathGraph(json)
        val t0 = System.currentTimeMillis()
        val r = MapMatch.run(g, raw, 20.0)
        val ms = System.currentTimeMillis() - t0
        val ratio = r.after / truth
        println("### Recalage $name : vrai ${"%.2f".format(truth / 1000)} km · GPS ${"%.2f".format(r.before / 1000)} km → recalé ${"%.2f".format(r.after / 1000)} km (${r.matchedPct} %, ${raw.size} points, $ms ms, ${json.length / 1024} Ko de chemins)")
        if (ratio !in 0.88..1.12) failures.add("$name : longueur recalée ${"%.2f".format(ratio)} × la vraie")
        if (r.matchedPct < 80) failures.add("$name : seulement ${r.matchedPct} % recalés")
        if (ms > 15000) failures.add("$name : calcul trop lent ($ms ms)")
    }

    @Test
    fun recalage() {
        val failures = ArrayList<String>()
        // ville : avenue large avec contre-allées et trottoirs parallèles
        case("Champs-Élysées A/R", listOf(TP(48.87380, 2.29500), TP(48.86560, 2.32120), TP(48.87380, 2.29500)), failures)
        // montagne : vraie boucle officielle des Bauges
        val off = HikeFinder.official(45.60, 6.14, 10_000.0).firstOrNull { it.source == HikeSource.OFFICIAL }
        val tr = off?.let { HikeFinder.officialTrack(it.ref) }
        if (tr == null || tr.size < 10) failures.add("Bauges : tracé officiel indisponible") else case("Bauges · ${off.name}", tr, failures)
        println("=========== RECALAGE : " + if (failures.isEmpty()) "OK" else failures.joinToString(" | "))
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }
}
