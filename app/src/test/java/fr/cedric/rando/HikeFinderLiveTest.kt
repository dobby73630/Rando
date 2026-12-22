package fr.cedric.rando

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Test sur les VRAIS services, depuis 12 lieux témoins en France.
 * Bloque la version si la recherche ne tient pas ses promesses.
 */
class HikeFinderLiveTest {
    private val places = linkedMapOf(
        "Sainte-Reine (73)" to (45.600 to 6.140), "Gérardmer (88)" to (48.073 to 6.878),
        "Fontainebleau (77)" to (48.404 to 2.700), "Rambouillet (78)" to (48.644 to 1.830),
        "Crozon (29)" to (48.246 to -4.489), "Annecy (74)" to (45.899 to 6.129),
        "Millau (12)" to (44.098 to 3.078), "Cassis (13)" to (43.215 to 5.538),
        "Lyon Ouest (69)" to (45.770 to 4.700), "Vercors (38)" to (45.072 to 5.553),
        "Dijon (21)" to (47.322 to 5.041), "Beauce (28)" to (48.446 to 1.489),
    )
    private val radius = 10_000.0
    private val mustHave = mapOf("Sainte-Reine (73)" to 25, "Gérardmer (88)" to 25)

    private fun line(h: Trek) = String.format(java.util.Locale.FRANCE, "  %-8s %5.1f km | %-55.55s | %s | %s | D+ %s | %s",
        h.source, h.fromOrigin / 1000, h.name, h.length?.let { Geo.fmtKm(it) } ?: "?",
        if (h.loop == true) "boucle" else "      ", h.ascent?.toInt() ?: "?", h.estHours?.let { Effort.fmt(it) } ?: "?")

    @Test fun nationalSearch() {
        val failures = ArrayList<String>()
        println("\n=========== RECHERCHE DE RANDOS : 12 LIEUX TÉMOINS (rayon 10 km) ===========")
        for ((name, ll) in places) {
            val t0 = System.currentTimeMillis()
            var (hikes, ideas) = HikeFinder.search(ll.first, ll.second, radius)
            if (hikes.isEmpty() && ideas.isEmpty()) { Thread.sleep(3000); HikeFinder.search(ll.first, ll.second, radius).let { hikes = it.first; ideas = it.second } }
            val dt = (System.currentTimeMillis() - t0) / 1000.0
            val off = hikes.count { it.source == HikeSource.OFFICIAL }
            val c2cN = hikes.count { it.source == HikeSource.C2C }
            val day = hikes.count { !it.multiDay }
            println(String.format("\n### %-20s : %3d randos (%d officielles, %d Camptocamp, %d OSM, %d à la journée, %d lacs) · %d idées · %.1f s",
                name, hikes.size, off, c2cN, hikes.size - off - c2cN, day, hikes.count { it.lake }, ideas.size, dt))
            hikes.take(if (name.startsWith("Sainte")) 40 else 8).forEach { println(line(it)) }
            println("  Idées : " + ideas.take(12).joinToString(" · ") { "${it.name} (${it.category}, ${Geo.fmtKm(it.fromOrigin)})" })

            hikes.filter { it.fromOrigin > radius + 1 }.forEach { failures.add("$name : départ hors rayon ${it.name} ${it.fromOrigin}") }
            hikes.filter { it.source == HikeSource.OSM && (it.track?.size ?: 0) < 2 }.forEach { failures.add("$name : tracé OSM absent ${it.name}") }
            if (ideas.size < 10) failures.add("$name : seulement ${ideas.size} idées")
            mustHave[name]?.let { min -> if (hikes.size < min) failures.add("$name : ${hikes.size} randos < $min") }
            hikes.filter { it.source == HikeSource.OFFICIAL }.take(3).forEach { h ->
                val tr = HikeFinder.officialTrack(h.ref)
                if (tr == null || tr.size < 2) failures.add("$name : tracé officiel introuvable ${h.name}")
                else if (Geo.dist(tr.first().lat, tr.first().lon, h.lat, h.lon) > 2000 && Geo.dist(tr.last().lat, tr.last().lon, h.lat, h.lon) > 2000)
                    failures.add("$name : tracé officiel loin du départ ${h.name}")
            }
        }
        // Lieu témoin ajouté : les lacs de Forclaz (Tarentaise), rayon 5 km
        run {
            val (hk, _) = HikeFinder.search(45.6578, 6.7039, 5000.0)
            println("\n### Lacs de Forclaz (73), 5 km : ${hk.size} randos, ${hk.count { it.lake }} avec lac")
            hk.take(15).forEach { println(line(it)) }
            val fz = hk.firstOrNull { it.name.contains("Lacs de Forclaz", true) }
            if (fz == null) failures.add("Forclaz : la rando des lacs de Forclaz est introuvable")
            else {
                // le but doit être les lacs (45.659, 6.697), à moins de 300 m
                val g = if (fz.goalLat != null) Geo.dist(fz.goalLat!!, fz.goalLon!!, 45.6589, 6.6969) else 9e9
                println("  but de « ${fz.name} » à ${g.toInt()} m des lacs ; départ ${fz.departure}")
                if (g > 300) failures.add("Forclaz : le but calculé n'est pas aux lacs (${g.toInt()} m)")
            }
            hk.filter { it.name.contains("N202") || it.name.contains("projet", true) }.forEach { failures.add("Forclaz : itinéraire parasite ${it.name}") }
            hk.filter { it.fromOrigin > 5001 }.forEach { failures.add("Forclaz : départ hors rayon ${it.name}") }
            hk.filter { it.source == HikeSource.C2C }.forEach { h ->
                if (h.track == null && h.goalLat == null) failures.add("Forclaz : ni tracé ni but pour ${h.name}")
            }
        }
        // Nouveaux portails : Vanoise (Pralognan), Vercors, Jura — au moins 10 randos officielles chacun
        for ((nm, ll) in listOf("Pralognan (73)" to (45.381 to 6.721), "Vercors (38)" to (45.072 to 5.553), "Jura · Les Rousses (39)" to (46.485 to 6.063))) {
            val off = HikeFinder.official(ll.first, ll.second, 10_000.0)
            println("### $nm : ${off.size} randos officielles (" + off.map { it.provider }.distinct().joinToString() + ")")
            if (off.size < 10) failures.add("$nm : seulement ${off.size} randos officielles")
        }
        println("\n=========== BILAN : " + if (failures.isEmpty()) "TOUT EST OK" else "${failures.size} ÉCHEC(S)")
        failures.forEach { println("  ✗ $it") }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }
}
