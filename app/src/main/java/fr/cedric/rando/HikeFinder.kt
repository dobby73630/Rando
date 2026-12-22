package fr.cedric.rando

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.tan

/**
 * Moteur de recherche de randonnées, national, gratuit et sans compte.
 *  - OFFICIAL : portails Geotrek des parcs / départements (API publique), randos sélectionnées et décrites ;
 *  - OSM      : itinéraires balisés nommés d'OpenStreetMap (Waymarked Trails), partout en France ;
 *  - IDEA     : buts de balade (sommets, lacs, cascades, châteaux…) via Wikidata, tracé calculé ensuite.
 * Aucune dépendance Android : testé contre les vrais services à chaque compilation.
 */
enum class HikeSource { OFFICIAL, OSM, C2C, OPEN, IDEA }

data class Trek(
    val key: String,
    val source: HikeSource,
    val name: String,
    /** Point de départ (pour une boucle OSM : point du tracé le plus proche). */
    val lat: Double, val lon: Double,
    /** Distance à vol d'oiseau entre le point de recherche et le départ (m). */
    val fromOrigin: Double,
    val length: Double? = null,
    val ascent: Double? = null,
    val hours: Double? = null,
    val difficulty: String? = null,
    /** 1 facile … 4 difficile, 0 inconnu */
    val level: Int = 0,
    val loop: Boolean? = null,
    val multiDay: Boolean = false,
    val stage: Boolean = false,
    val departure: String = "",
    val teaser: String = "",
    val photo: String? = null,
    val provider: String = "",
    val webUrl: String? = null,
    /** Pour un idée : type (sommet, lac…) et altitude */
    val category: String = "",
    val elevation: Double? = null,
    val fame: Int = 0,
    /** Tracé déjà connu (OSM), sinon chargé à la demande. */
    val track: List<TP>? = null,
    /** Référence technique pour charger le tracé (API Geotrek + id). */
    val ref: String = "",
    /** Camptocamp : but de la rando (sommet, lac…) quand le tracé n'est pas dessiné. */
    val goalLat: Double? = null, val goalLon: Double? = null,
    /** Passe par un lac (titre, but ou étape). */
    val lake: Boolean = false,
    var score: Double = 0.0,
) {
    /** Durée affichable : celle de la source, sinon estimation DIN 33466. */
    val estHours: Double? get() = hours ?: length?.let { Effort.hours(it, ascent ?: 0.0, ascent ?: 0.0) }
}

object HikeFinder {
    const val UA = "CarteRando/1.8 (Android; github.com/dobby73630/rando)"
    private const val WMT = "https://hiking.waymarkedtrails.org/api/v1"

    /** Portails Geotrek dont l'API v2 est publique (vérifiés par tools/build_geotrek_registry.py). */
    data class Portal(val api: String, val name: String, val west: Double, val south: Double, val east: Double, val north: Double)

    val PORTALS = listOf(   // 22 portails, ~9 900 randos (tools/discover_geotrek.py, 22/12/2026)
        Portal("https://admin-pnrgca.openig.org/api/v2", "Grands Causses · Aubrac · Aveyron", 1.924, 43.67, 3.924, 45.033),
        Portal("https://geotrek-cd05-aggregator.makina-corpus.net/api/v2", "Hautes-Alpes (Alpes Rando)", 5.275, 43.926, 7.049, 45.12),
        Portal("https://geotrek-cd39-aggregator.makina-corpus.net/api/v2", "Jura (Jura Outdoor)", 5.335, 46.261, 6.94, 47.51),
        Portal("https://geotrek-admin.ecrins-parcnational.fr/api/v2", "Parc national des Écrins", 5.857, 44.432, 6.816, 45.1),
        Portal("https://admin-rando.loire-atlantique.fr/api/v2", "Loire-Atlantique", -2.549, 46.928, -0.931, 47.795),
        Portal("https://geotrek65admin.openig.org/api/v2", "Hautes-Pyrénées", -0.283, 42.713, 0.634, 43.267),
        Portal("https://geotrek-agg.parc-livradois-forez.org/api/v2", "Livradois-Forez et Auvergne", 3.231, 44.648, 4.156, 46.121),
        Portal("https://admin.cheminsdesparcs.fr/api/v2", "Parcs naturels de Provence-Alpes-Côte d'Azur", 4.427, 43.195, 7.163, 44.855),
        Portal("https://geotrek-admin.cevennes-parcnational.net/api/v2", "Parc national des Cévennes", 3.208, 43.954, 4.2, 44.727),
        Portal("https://geotrek-aggr.gard.fr/api/v2", "Gard", 3.297, 43.484, 4.793, 44.583),
        Portal("https://geo.pnr-vercors.fr/api/v2", "Parc naturel régional du Vercors", 4.774, 44.602, 5.768, 45.264),
        Portal("https://geotrek-perche.makina-corpus.net/api/v2", "Parc naturel régional du Perche", 0.425, 48.138, 1.244, 48.741),
        Portal("https://admin-cd11.openig.org/api/v2", "Aude", 1.855, 42.739, 3.196, 43.474),
        Portal("https://admin.escapade62.fr/api/v2", "Pas-de-Calais", 1.579, 49.895, 3.138, 51.004),
        Portal("https://adminrando.vanoise.com/api/v2", "Vanoise (Tarentaise · Maurienne)", 6.203, 45.09, 7.143, 45.697),
        Portal("https://admin48.openig.org/api/v2", "Lozère", 3.215, 44.179, 3.888, 44.979),
        Portal("https://geotrek.parcdesbauges.com/api/v2", "Parc naturel régional du Massif des Bauges", 5.91, 45.495, 6.421, 45.902),
        Portal("https://geotrek-admin.haute-vienne.fr/api/v2", "Haute-Vienne", 1.286, 45.404, 1.946, 45.922),
        Portal("https://geotrek.guadeloupe-parcnational.fr/api/v2", "Parc national de la Guadeloupe", -61.794, 15.873, -61.017, 16.486),
        Portal("https://geotrek.parc-vosges-nord.fr/api/v2", "Parc naturel régional des Vosges du Nord", 7.028, 48.741, 7.95, 49.145),
        Portal("https://admin-ccphg.openig.org/api/v2", "Haute-Garonne (Comminges)", 0.46, 42.721, 0.908, 43.07),
        Portal("https://geotrek-admin.reunion-parcnational.fr/api/v2", "Parc national de La Réunion", 55.346, -21.367, 55.83, -20.898),
    )

    // ------------------------------------------------------------------ HTTP
    @Volatile var lastError: String? = null

    fun get(url: String, timeoutMs: Int = 20000, post: String? = null, accept: String? = null): ByteArray? {
        repeat(2) { attempt ->
            val c = URL(url).openConnection() as HttpURLConnection
            try {
                c.connectTimeout = timeoutMs; c.readTimeout = timeoutMs
                c.setRequestProperty("User-Agent", UA)
                accept?.let { c.setRequestProperty("Accept", it) }
                if (post != null) {
                    c.requestMethod = "POST"; c.doOutput = true
                    c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                    c.outputStream.use { it.write(post.toByteArray()) }
                }
                val code = c.responseCode
                if (code == 200) return c.inputStream.use { it.readBytes() }
                runCatching { c.errorStream?.use { it.readBytes() } }
                lastError = "HTTP $code (${URL(url).host})"
                if (code in 400..499 && code != 429) return null
            } catch (e: Exception) {
                lastError = "${e.javaClass.simpleName} (${URL(url).host})"
                c.disconnect()
            }
            if (attempt == 0) Thread.sleep(600)
        }
        return null
    }

    private fun json(url: String, timeoutMs: Int = 20000): JSONObject? =
        get(url, timeoutMs)?.let { runCatching { JSONObject(String(it)) }.getOrNull() }

    private val pool = Executors.newFixedThreadPool(12)

    /** Exécute en parallèle ; null à la place d'une tâche en échec ou trop lente (ordre conservé). */
    private fun <T> parallel(tasks: List<() -> T>, timeoutS: Long = 40): List<T?> {
        val fs = tasks.map { t -> pool.submit(Callable { t() }) }
        val end = System.currentTimeMillis() + timeoutS * 1000
        return fs.map { f ->
            runCatching { f.get((end - System.currentTimeMillis()).coerceAtLeast(1), TimeUnit.MILLISECONDS) }
                .onFailure { f.cancel(true) }.getOrNull()
        }
    }

    // ------------------------------------------------------------------ outils
    private fun merc(lon: Double, lat: Double) = lon * 20037508.34 / 180 to ln(tan(PI / 4 + Math.toRadians(lat) / 2)) * 6378137
    private fun unmerc(x: Double, y: Double) = TP(Math.toDegrees(2 * atan(exp(y / 6378137)) - PI / 2), x * 180 / 20037508.34)

    private fun box(lat: Double, lon: Double, r: Double): DoubleArray {
        val dLat = r / 111320.0; val dLon = r / (111320.0 * cos(Math.toRadians(lat)))
        return doubleArrayOf(lon - dLon, lat - dLat, lon + dLon, lat + dLat)
    }

    fun norm(s: String): String {
        val n = java.text.Normalizer.normalize(s.lowercase(Locale.FRENCH), java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{M}"), "").replace(Regex("[^a-z0-9 ]"), " ")
        return n.split(" ").filter { it.length > 2 && it !in STOP }.joinToString(" ")
    }
    private val STOP = setOf("les", "des", "par", "sur", "aux", "boucle", "circuit", "sentier", "tour", "randonnee", "depuis", "une", "the", "via")

    private fun similar(a: String, b: String): Boolean {
        val x = norm(a).split(" ").toSet(); val y = norm(b).split(" ").toSet()
        if (x.isEmpty() || y.isEmpty()) return false
        return x.intersect(y).size.toDouble() / minOf(x.size, y.size) >= 0.6
    }

    fun stripHtml(s: String): String = (if (s == "null") "" else s).replace('\u00A0', ' ').replace('\u202F', ' ').replace(Regex("<[^>]*>"), " ")
        .replace("&nbsp;", " ").replace("&amp;", "&").replace("&#39;", "'").replace("&quot;", "\"")
        .replace("&agrave;", "à").replace("&eacute;", "é").replace("&egrave;", "è").replace("&ecirc;", "ê")
        .replace("&ccedil;", "ç").replace("&ocirc;", "ô").replace("&acirc;", "â").replace("&icirc;", "î")
        .replace("&ucirc;", "û").replace("&rsquo;", "’").replace("&laquo;", "«").replace("&raquo;", "»")
        .replace(Regex("\\s+"), " ").trim()

    // ------------------------------------------------------------------ Geotrek
    private class Labels(val practice: Map<Int, String>, val difficulty: Map<Int, String>, val route: Map<Int, String>)
    private val labels = ConcurrentHashMap<String, Labels>()

    private fun labelsOf(api: String): Labels = labels.getOrPut(api) {
        fun m(ep: String): Map<Int, String> {
            val o = json("$api/$ep/?language=fr&page_size=200") ?: return emptyMap()
            val a = o.optJSONArray("results") ?: return emptyMap()
            return (0 until a.length()).associate { i ->
                val x = a.getJSONObject(i)
                x.optInt("id") to (x.optString("name").ifBlank { x.optString("label") }.ifBlank { x.optString("route") })
            }
        }
        Labels(m("trek_practice"), m("trek_difficulty"), m("trek_route"))
    }

    private val LAKE = Regex("\\blacs?\\b|\\bétangs?\\b", RegexOption.IGNORE_CASE)

    private val NOT_HIKING = Regex("v[ée]lo|vtt|cyclo|[ée]questre|cheval|canyon|escalade|vertical|ferrata|sp[ée]l[ée]o|kayak|cano[ëe]|ski|gravel|moto|4x4|auto|voiture|\\btrail\\b|running|course", RegexOption.IGNORE_CASE)

    private fun levelOf(label: String?): Int {
        val l = label?.lowercase(Locale.FRENCH) ?: return 0
        return when {
            "très facile" in l || "tres facile" in l -> 1
            "facile" in l -> 1
            "moyen" in l || "intermédiaire" in l || "intermediaire" in l -> 2
            "très difficile" in l || "expert" in l -> 4
            "difficile" in l || "sportif" in l -> 3
            else -> 0
        }
    }

    fun official(lat: Double, lon: Double, radius: Double): List<Trek> {
        val b = box(lat, lon, radius)
        val portals = PORTALS.filter { p -> p.west <= b[2] && p.east >= b[0] && p.south <= b[3] && p.north >= b[1] }
        if (portals.isEmpty()) return emptyList()
        val fields = "id,name,departure,departure_geom,length_2d,ascent,duration,difficulty,practice,route,description_teaser,attachments,children,parents,pdf"
        return parallel(portals.map { p ->
            {
                val lab = labelsOf(p.api)
                val out = ArrayList<Trek>()
                var url: String? = String.format(Locale.US, "%s/trek/?in_bbox=%.5f,%.5f,%.5f,%.5f&page_size=200&language=fr&fields=%s",
                    p.api, b[0], b[1], b[2], b[3], fields)
                var pages = 0
                while (url != null && pages++ < 5) {
                    val o = json(url, 25000) ?: break
                    val a = o.optJSONArray("results") ?: break
                    for (i in 0 until a.length()) {
                        val t = a.getJSONObject(i)
                        val g = t.optJSONArray("departure_geom") ?: continue
                        val dLon = g.getDouble(0); val dLat = g.getDouble(1)
                        val d = Geo.dist(lat, lon, dLat, dLon)
                        if (d > radius) continue
                        val practice = lab.practice[t.optInt("practice")] ?: ""
                        val route = lab.route[t.optInt("route")] ?: ""
                        if (NOT_HIKING.containsMatchIn(practice) || NOT_HIKING.containsMatchIn(route)) continue
                        val name = t.optString("name").trim()
                        if (name.isBlank()) continue
                        val len = t.optDouble("length_2d").takeIf { !it.isNaN() && it > 0 }
                        val dur = t.optDouble("duration").takeIf { !it.isNaN() && it > 0 }
                        val children = t.optJSONArray("children")?.length() ?: 0
                        val parents = t.optJSONArray("parents")?.length() ?: 0
                        val multi = children > 0 || (dur ?: 0.0) > 14 || (len ?: 0.0) > 45_000
                        val diff = lab.difficulty[t.optInt("difficulty")]
                        val photo = t.optJSONArray("attachments")?.let { at ->
                            (0 until at.length()).map { at.getJSONObject(it) }
                                .firstOrNull { it.optString("type") == "image" }?.let { it.optString("thumbnail").ifBlank { it.optString("url") } }
                        }
                        out.add(Trek(
                            key = "geo:${p.api.hashCode()}:${t.optInt("id")}", source = HikeSource.OFFICIAL, name = name,
                            lat = dLat, lon = dLon, fromOrigin = d, length = len,
                            ascent = t.optDouble("ascent").takeIf { !it.isNaN() && it >= 0 },
                            hours = dur?.takeIf { it < 48 && !multi }, difficulty = diff, level = levelOf(diff),
                            loop = when { route.contains("boucle", true) -> true; route.isNotBlank() -> false; else -> null },
                            multiDay = multi, stage = parents > 0 || name.contains("étape", true),
                            departure = t.optString("departure"), teaser = stripHtml(t.optString("description_teaser")),
                            photo = photo?.takeIf { it.startsWith("http") }, provider = p.name,
                            webUrl = t.optString("pdf").takeIf { it.startsWith("http") },
                            ref = "${p.api}|${t.optInt("id")}",
                            lake = LAKE.containsMatchIn(name) || LAKE.containsMatchIn(t.optString("description_teaser")),
                        ))
                    }
                    url = o.optString("next").takeIf { it.startsWith("http") }
                }
                out
            }
        }).filterNotNull().flatten()
    }

    /** Tracé d'une rando officielle (géométrie 3D de l'API). */
    fun officialTrack(ref: String): List<TP>? {
        val api = ref.substringBefore("|"); val id = ref.substringAfter("|")
        val o = json("$api/trek/$id/?fields=geometry&format=json", 30000) ?: return null
        val g = o.optJSONObject("geometry") ?: return null
        val lines = when (g.optString("type")) {
            "LineString" -> listOf(g.getJSONArray("coordinates"))
            "MultiLineString" -> g.getJSONArray("coordinates").let { a -> (0 until a.length()).map { a.getJSONArray(it) } }
            else -> return null
        }
        val pieces = lines.map { l ->
            (0 until l.length()).map { i ->
                val c = l.getJSONArray(i)
                TP(c.getDouble(1), c.getDouble(0), if (c.length() > 2) c.getDouble(2) else Double.NaN)
            }
        }
        return chain(pieces).takeIf { it.size >= 2 }
    }

    // ------------------------------------------------------------------ OpenStreetMap (Waymarked Trails)
    private fun chain(pieces: List<List<TP>>): List<TP> {
        val ps = pieces.filter { it.size >= 2 }
        if (ps.isEmpty()) return emptyList()
        val out = ArrayList<TP>(ps[0])
        if (ps.size > 1) {
            val p0 = ps[0]; val p1 = ps[1]
            val dEnd = minOf(Geo.dist(p0.last(), p1.first()), Geo.dist(p0.last(), p1.last()))
            val dStart = minOf(Geo.dist(p0.first(), p1.first()), Geo.dist(p0.first(), p1.last()))
            if (dStart < dEnd) out.reverse()
        }
        for (k in 1 until ps.size) {
            val p = ps[k]; val last = out.last()
            val seg = if (Geo.dist(last, p.last()) < Geo.dist(last, p.first())) p.reversed() else p
            out.addAll(if (Geo.dist(last, seg.first()) < 1) seg.drop(1) else seg)
        }
        return out
    }

    private class Stub(val id: Long, val name: String, val group: String, val ref: String)

    private fun wmtList(url: String): List<Stub> {
        val o = json(url, 20000) ?: return emptyList()
        val a = o.optJSONArray("results") ?: return emptyList()
        return (0 until a.length()).mapNotNull { i ->
            val x = a.getJSONObject(i)
            if (x.optString("type", "relation") != "relation") return@mapNotNull null
            Stub(x.getLong("id"), x.optString("name"), x.optString("group"), x.optString("ref"))
        }
    }

    /** Détail + tracé d'un itinéraire OSM. */
    fun osmDetails(id: Long, lat: Double, lon: Double): Trek? {
        val o = json("$WMT/details/relation/$id", 25000) ?: return null
        val pieces = ArrayList<List<TP>>()
        fun walk(v: Any?) {
            when (v) {
                is JSONObject -> {
                    if (v.optString("type") == "LineString") {
                        val c = v.getJSONArray("coordinates")
                        pieces.add((0 until c.length()).map { c.getJSONArray(it).let { p -> unmerc(p.getDouble(0), p.getDouble(1)) } })
                        return
                    }
                    for (k in v.keys()) if (k != "backward" && k != "tags") walk(v.get(k))
                }
                is JSONArray -> for (i in 0 until v.length()) walk(v.get(i))
            }
        }
        walk(o.optJSONObject("route"))
        val track = chain(pieces)
        if (track.size < 2) return null
        val tags = o.optJSONObject("tags") ?: JSONObject()
        // un itinéraire sans balisage ni réseau déclaré n'est pas une rando (ex. « Ancien projet de tracé de la N202 »)
        if (tags.optString("network").isBlank() && tags.optString("osmc:symbol").isBlank() && tags.optString("ref").isBlank()) return null
        if (Regex("projet|ancien trac|route nationale|\\bN ?\\d{2,3}\\b", RegexOption.IGNORE_CASE).containsMatchIn(o.optString("name"))) return null
        val len = Geo.length(track)
        val loop = tags.optString("roundtrip") == "yes" || Geo.dist(track.first(), track.last()) < 300
        val start = if (loop) track.minBy { Geo.dist(lat, lon, it.lat, it.lon) }
        else listOf(track.first(), track.last()).minBy { Geo.dist(lat, lon, it.lat, it.lon) }
        val name = o.optString("name").ifBlank { tags.optString("name") }
        val asc = tags.optString("ascent").filter { it.isDigit() || it == '.' }.toDoubleOrNull()
        return Trek(
            key = "osm:$id", source = HikeSource.OSM, name = name,
            lat = start.lat, lon = start.lon, fromOrigin = Geo.dist(lat, lon, start.lat, start.lon),
            length = len, ascent = asc, loop = loop,
            multiDay = len > 45_000, stage = name.contains("étape", true),
            teaser = stripHtml(o.optString("description").ifBlank { tags.optString("description") }),
            provider = "OpenStreetMap" + (tags.optString("operator").takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""),
            webUrl = o.optString("official_website").ifBlank { tags.optString("website") }.takeIf { it.startsWith("http") },
            difficulty = null, track = track, ref = id.toString(),
            departure = if (loop) "Boucle" else "",
            lake = Regex("\\blacs?\\b", RegexOption.IGNORE_CASE).containsMatchIn(name),
        )
    }

    fun osm(lat: Double, lon: Double, radius: Double, maxDetails: Int = 140): List<Trek> {
        val n = ceil(radius / 7000.0).toInt().coerceIn(1, 5)
        val b = box(lat, lon, radius)
        val tiles = ArrayList<DoubleArray>()
        for (i in 0 until n) for (j in 0 until n) {
            val w = b[0] + (b[2] - b[0]) * i / n; val s = b[1] + (b[3] - b[1]) * j / n
            tiles.add(doubleArrayOf(w, s, w + (b[2] - b[0]) / n, s + (b[3] - b[1]) / n))
        }
        val stubs = LinkedHashMap<Long, Stub>()
        parallel(tiles.map { t ->
            {
                val a = merc(t[0], t[1]); val c = merc(t[2], t[3])
                wmtList(String.format(Locale.US, "%s/list/by_area?bbox=%.0f,%.0f,%.0f,%.0f&limit=100", WMT, a.first, a.second, c.first, c.second))
            }
        }).filterNotNull().flatten().forEach { stubs.putIfAbsent(it.id, it) }
        val named = stubs.values.filter { it.name.isNotBlank() && it.group in setOf("LOC", "REG", "NAT") }.take(maxDetails)
        return parallel(named.map { s -> { osmDetails(s.id, lat, lon) } }, 60).filterNotNull()
            .filter { it.fromOrigin <= radius && (it.length ?: 0.0) in 500.0..45_000.0 }
    }

    /** Recherche d'itinéraires OSM par nom (GR 96, Tour du Lac…). */
    fun osmByName(q: String, lat: Double, lon: Double): List<Trek> {
        val stubs = wmtList("$WMT/list/search?limit=40&query=" + URLEncoder.encode(q, "UTF-8"))
        return parallel(stubs.take(30).map { s -> { osmDetails(s.id, lat, lon) } }, 60).filterNotNull()
    }


    // ------------------------------------------------------------------ Camptocamp (montagne)
    private const val C2C = "https://api.camptocamp.org"

    private fun pointOf(geom: String?): TP? {
        val g = geom?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return null
        val c = g.optJSONArray("coordinates") ?: return null
        return unmerc(c.getDouble(0), c.getDouble(1))
    }

    private fun linesOf(geom: String?): List<TP>? {
        val g = geom?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return null
        val pieces = when (g.optString("type")) {
            "LineString" -> listOf(g.getJSONArray("coordinates"))
            "MultiLineString" -> g.getJSONArray("coordinates").let { a -> (0 until a.length()).map { a.getJSONArray(it) } }
            else -> return null
        }.map { l -> (0 until l.length()).map { i -> l.getJSONArray(i).let { p -> unmerc(p.getDouble(0), p.getDouble(1)) } } }
        return chain(pieces).takeIf { it.size >= 2 }
    }

    private fun c2cTitle(o: JSONObject): String {
        val locs = o.optJSONArray("locales") ?: return ""
        val l = (0 until locs.length()).map { locs.getJSONObject(it) }.let { all -> all.firstOrNull { it.optString("lang") == "fr" } ?: all.firstOrNull() } ?: return ""
        val pre = l.optString("title_prefix").trim(); val t = l.optString("title").trim()
        return if (pre.isNotBlank() && t.isNotBlank()) "$pre : $t" else pre.ifBlank { t }
    }

    private fun c2cLevel(r: String?) = when (r) { "T1" -> 1; "T2" -> 2; null, "" -> 0; else -> 3 }
    private fun c2cLabel(r: String?) = when (r) {
        "T1" -> "T1 · randonnée facile"; "T2" -> "T2 · randonnée en montagne"; "T3" -> "T3 · montagne exigeante"
        "T4" -> "T4 · randonnée alpine"; else -> null
    }

    /** Fiche complète d'un itinéraire Camptocamp : départ (parking), but, tracé s'il est dessiné. */
    fun c2cDetails(id: Long, lat: Double, lon: Double): Trek? {
        val o = json("$C2C/routes/$id?cook=fr", 20000) ?: return null
        val c = o.optJSONObject("cooked") ?: JSONObject()
        val title = stripHtml(c.optString("title_prefix")).let { pre -> val t = stripHtml(c.optString("title")); if (pre.isNotBlank() && t.isNotBlank()) "$pre : $t" else pre.ifBlank { t } }
        val goal = pointOf(o.optJSONObject("geometry")?.optString("geom"))
        val track = linesOf(o.optJSONObject("geometry")?.optString("geom_detail").takeIf { it != "null" })
        val wps = o.optJSONObject("associations")?.optJSONArray("waypoints") ?: JSONArray()
        class Wp(val type: String, val ele: Double?, val p: TP?, val name: String)
        val list = (0 until wps.length()).map { wps.getJSONObject(it) }.map { w ->
            val nm = w.optJSONArray("locales")?.let { l -> if (l.length() > 0) l.getJSONObject(0).optString("title") else "" } ?: ""
            Wp(w.optString("waypoint_type"), w.optDouble("elevation").takeIf { !it.isNaN() }, pointOf(w.optJSONObject("geometry")?.optString("geom")), nm)
        }
        // le but = le point d'arrivée déclaré (main_waypoint_id), pas le point « moyen » de l'itinéraire
        val mainId = o.optLong("main_waypoint_id")
        val mainWp = (0 until wps.length()).map { wps.getJSONObject(it) }.firstOrNull { it.optLong("document_id") == mainId }
            ?.let { pointOf(it.optJSONObject("geometry")?.optString("geom")) }
        val target = mainWp ?: list.filter { it.type != "access" && it.p != null }.maxByOrNull { it.ele ?: 0.0 }?.p ?: goal
        // départ : le parking dont l'altitude colle le mieux au point bas de l'itinéraire, sinon le plus proche du but
        val eMin = o.optDouble("elevation_min").takeIf { !it.isNaN() }
        val access = list.filter { it.type == "access" && it.p != null }.minByOrNull { a ->
            if (eMin != null && a.ele != null) kotlin.math.abs(a.ele - eMin) else Geo.dist(a.p!!, target ?: a.p)
        }
        val start = track?.let { t -> listOf(t.first(), t.last()).minBy { Geo.dist(lat, lon, it.lat, it.lon) } } ?: access?.p ?: return null
        val types = o.optJSONArray("route_types")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()
        val rating = o.optString("hiking_rating").takeIf { it.isNotBlank() && it != "null" }
        val img = o.optJSONObject("associations")?.optJSONArray("images")?.let { a ->
            if (a.length() > 0) a.getJSONObject(0).optString("filename").takeIf { it.isNotBlank() }?.let { f ->
                "https://media.camptocamp.org/c2corg-active/" + f.substringBeforeLast(".") + "MI.jpg"
            } else null
        }
        val asc = o.optDouble("height_diff_up").takeIf { !it.isNaN() && it > 0 }
        val len = o.optDouble("route_length").takeIf { !it.isNaN() && it > 0 } ?: track?.let { Geo.length(it) }
        val loop = "loop" in types || "loop_hut" in types
        return Trek(
            key = "c2c:$id", source = HikeSource.C2C, name = title.ifBlank { c2cTitle(o) },
            lat = start.lat, lon = start.lon, fromOrigin = Geo.dist(lat, lon, start.lat, start.lon),
            length = len, ascent = asc, difficulty = c2cLabel(rating), level = c2cLevel(rating),
            loop = if (types.isEmpty()) null else loop, multiDay = (o.optJSONArray("durations")?.optString(0)?.toIntOrNull() ?: 1) > 1 || (len ?: 0.0) > 45_000,
            departure = access?.name ?: "", teaser = stripHtml(c.optString("summary").takeIf { it != "null" } ?: "").take(400),
            photo = img, provider = "Camptocamp", webUrl = "https://www.camptocamp.org/routes/$id/fr",
            elevation = o.optDouble("elevation_max").takeIf { !it.isNaN() },
            track = track, ref = id.toString(),
            goalLat = target?.lat, goalLon = target?.lon,
            lake = LAKE.containsMatchIn(title) || list.any { it.type == "lake" },
        )
    }

    /** Itinéraires de randonnée Camptocamp dont le DÉPART est dans le rayon. */
    fun c2c(lat: Double, lon: Double, radius: Double, maxDetails: Int = 120): List<Trek> {
        // le point fourni par la liste est le but : on élargit la zone de 6 km pour ne pas rater un départ proche
        val b = box(lat, lon, radius + 6000)
        val a = merc(b[0], b[1]); val c = merc(b[2], b[3])
        class Row(val id: Long, val d: Double)
        val rows = ArrayList<Row>()
        var off = 0; var total = Int.MAX_VALUE
        while (off < minOf(total, 400)) {
            val o = json(String.format(Locale.US, "%s/routes?bbox=%.0f,%.0f,%.0f,%.0f&act=hiking&pl=fr&limit=100&offset=%d", C2C, a.first, a.second, c.first, c.second, off), 20000) ?: break
            total = o.optInt("total", 0)
            val docs = o.optJSONArray("documents") ?: break
            for (i in 0 until docs.length()) {
                val r = docs.getJSONObject(i)
                val q = r.optString("quality")
                if (q == "draft" || q == "empty") continue
                val rt = r.optString("hiking_rating")
                if (rt == "T5" || rt == "T6") continue                         // alpinisme : hors sujet
                val p = pointOf(r.optJSONObject("geometry")?.optString("geom")) ?: continue
                rows.add(Row(r.getLong("document_id"), Geo.dist(lat, lon, p.lat, p.lon)))
            }
            if (docs.length() < 100) break
            off += 100
        }
        val near = rows.sortedBy { it.d }.take(maxDetails)
        return parallel(near.map { r -> { c2cDetails(r.id, lat, lon) } }, 60).filterNotNull()
            .filter { it.fromOrigin <= radius && !it.name.contains("accès pédestre", true) }
    }


    // ------------------------------------------------------------------ données ouvertes des collectivités (Opendatasoft)
    /**
     * Circuits publiés en open data par des départements et agglomérations, surtout en plaine où les
     * parcs n'ont pas de portail. Chaque jeu a ses propres noms de champs : on les décrit ici.
     */
    data class OpenSet(
        val base: String, val id: String, val provider: String,
        val south: Double, val west: Double, val north: Double, val east: Double,
        val name: List<String>, val length: String? = null, val duration: String? = null,
        val ascent: String? = null, val difficulty: String? = null, val departure: String? = null,
        val link: String? = null, val group: Boolean = false,
    )

    val OPEN_SETS = listOf(
        OpenSet("https://data.tours-metropole.fr", "circuit-de-randonnee-pedestre", "Tours Métropole", 47.2, 0.4, 47.6, 1.0,
            listOf("libelle", "nom"), "longueur", "duree", "denivele_positif", "niveau", "parking_depart", "pdf"),
        OpenSet("https://opendata.clermontmetropole.eu", "21-circuits-de-randonnee-la-metro-en-balade", "Clermont Auvergne Métropole", 45.6, 2.85, 45.95, 3.3,
            listOf("nom_itineraire"), "longueur", "duree", "denivele_positif", "difficulte", "depart", "url"),
        OpenSet("https://opendata.clermontmetropole.eu", "les_circuits_des_itineraires_de_promenade_conseil-dep-63-kml-vcf", "Puy-de-Dôme (PDIPR)", 45.28, 2.38, 46.26, 3.98,
            listOf("nom_itin"), "nb_km_iti", "duree_iti", "deniv_posi", null, null, null),
        OpenSet("https://data.mulhouse-alsace.fr", "m2a_les-circuits-de-randonnees-pedestres_m2a", "Mulhouse Alsace Agglomération", 47.6, 7.1, 47.95, 7.6,
            listOf("designatio"), "longueur", "duree", null, null, "depart_arr", "fiche"),
        OpenSet("https://data.capatlantique.fr", "244400610_circuits-rando", "Cap Atlantique", 47.2, -2.65, 47.55, -2.1,
            listOf("nom"), "kilometre", "temps", null, null, null, "fiche"),
        OpenSet("https://data.saintnazaireagglo.fr", "244400644_circuits_rando_carene", "Saint-Nazaire Agglo", 47.15, -2.45, 47.45, -1.95,
            listOf("nom"), "kilometre", "temps", null, null, null, "fiche"),
        // tronçons regroupés par nom d'itinéraire
        OpenSet("https://data.haute-garonne.fr", "itineraires-promenades-randonnees-haute-garonne", "Haute-Garonne (PDIPR)", 42.68, 0.44, 43.93, 2.05,
            listOf("nom_itineraire"), null, null, null, null, null, null, group = true),
    )

    /** « 3h30 », « 01:00 », « env. 1h45 », « 2.92 » (heures), « 90 min » → heures. */
    fun parseHours(raw: String?): Double? {
        val s = raw?.lowercase(Locale.FRENCH)?.trim()?.takeIf { it.isNotBlank() && it != "none" && it != "null" } ?: return null
        Regex("(\\d+)\\s*h\\s*(\\d{0,2})").find(s)?.let { m -> return m.groupValues[1].toDouble() + (m.groupValues[2].toDoubleOrNull() ?: 0.0) / 60 }
        Regex("^(\\d{1,2}):(\\d{2})").find(s)?.let { m -> return m.groupValues[1].toDouble() + m.groupValues[2].toDouble() / 60 }
        Regex("(\\d+)\\s*min").find(s)?.let { m -> return m.groupValues[1].toDouble() / 60 }
        return s.replace(',', '.').toDoubleOrNull()?.takeIf { it in 0.2..24.0 }
    }

    private fun num(o: JSONObject, k: String?): Double? = k?.let { o.opt(it) }?.toString()?.replace(',', '.')?.toDoubleOrNull()?.takeIf { !it.isNaN() }

    fun openData(lat: Double, lon: Double, radius: Double): List<Trek> {
        val b = box(lat, lon, radius)
        val sets = OPEN_SETS.filter { it.west <= b[2] && it.east >= b[0] && it.south <= b[3] && it.north >= b[1] }
        if (sets.isEmpty()) return emptyList()
        return parallel(sets.map { set ->
            {
                // les circuits dont le centre est à moins de rayon + 10 km ; le départ est vérifié ensuite
                val w = URLEncoder.encode(String.format(Locale.US, "within_distance(geo_point_2d, geom'POINT(%.5f %.5f)', %.0fkm)", lon, lat, radius / 1000 + 10), "UTF-8")
                val o = json("${set.base}/api/explore/v2.1/catalog/datasets/${set.id}/exports/geojson?where=$w&limit=2000", 30000)
                val feats = o?.optJSONArray("features")
                val raw = ArrayList<Pair<JSONObject, List<List<TP>>>>()
                if (feats != null) for (i in 0 until feats.length()) {
                    val f = feats.getJSONObject(i)
                    val g = f.optJSONObject("geometry") ?: continue
                    val lines = when (g.optString("type")) {
                        "LineString" -> listOf(g.getJSONArray("coordinates"))
                        "MultiLineString" -> g.getJSONArray("coordinates").let { a -> (0 until a.length()).map { a.getJSONArray(it) } }
                        else -> continue
                    }.map { l -> (0 until l.length()).map { k -> l.getJSONArray(k).let { p -> TP(p.getDouble(1), p.getDouble(0)) } } }
                    raw.add((f.optJSONObject("properties") ?: JSONObject()) to lines)
                }
                // tronçons d'un même itinéraire (même nom) assemblés en un seul tracé
                val items: List<Pair<JSONObject, List<TP>>> = if (set.group) raw.groupBy { r -> set.name.firstNotNullOfOrNull { r.first.optString(it).takeIf { s -> s.isNotBlank() } } ?: "" }
                    .filterKeys { it.isNotBlank() }
                    .map { (_, rs) -> rs.first().first to chain(rs.flatMap { it.second }) }
                else raw.map { it.first to chain(it.second) }
                items.mapNotNull { (pr, track) ->
                    if (track.size < 2) return@mapNotNull null
                    val name = set.name.firstNotNullOfOrNull { pr.optString(it).takeIf { s -> s.isNotBlank() && s != "null" } }?.trim()
                        ?.let { n -> if (n == n.uppercase(Locale.FRENCH)) n.lowercase(Locale.FRENCH).replaceFirstChar { it.titlecase(Locale.FRENCH) } else n }
                        ?: return@mapNotNull null
                    val len = Geo.length(track)
                    if (len < 1000 || len > 45_000) return@mapNotNull null
                    val loop = Geo.dist(track.first(), track.last()) < 300
                    val start = if (loop) track.minBy { Geo.dist(lat, lon, it.lat, it.lon) }
                    else listOf(track.first(), track.last()).minBy { Geo.dist(lat, lon, it.lat, it.lon) }
                    val d = Geo.dist(lat, lon, start.lat, start.lon)
                    if (d > radius) return@mapNotNull null
                    val diff = set.difficulty?.let { pr.optString(it) }?.takeIf { it.isNotBlank() && it != "null" && it != "None" }
                    Trek(
                        key = "ods:${set.id.hashCode()}:${norm(name).hashCode()}:${(len / 100).toInt()}", source = HikeSource.OPEN, name = name,
                        lat = start.lat, lon = start.lon, fromOrigin = d, length = len,
                        ascent = num(pr, set.ascent)?.takeIf { it >= 0 }, hours = parseHours(set.duration?.let { pr.optString(it) }),
                        difficulty = diff, level = levelOf(diff), loop = loop,
                        departure = set.departure?.let { pr.optString(it) }?.takeIf { it.isNotBlank() && it != "null" && it != "None" }?.take(80) ?: "",
                        provider = set.provider, webUrl = set.link?.let { pr.optString(it) }?.takeIf { it.startsWith("http") },
                        track = track, ref = set.id, lake = LAKE.containsMatchIn(name),
                    )
                }
            }
        }, 40).filterNotNull().flatten()
    }

    // ------------------------------------------------------------------ lacs le long du tracé
    /** Lacs et étangs nommés autour (Wikidata), pour repérer les randos qui y passent. */
    fun lakesAround(lat: Double, lon: Double, radius: Double): List<TP> {
        val q = """
            SELECT ?coord WHERE {
              SERVICE wikibase:around { ?item wdt:P625 ?coord . bd:serviceParam wikibase:center "Point(${String.format(Locale.US, "%.5f %.5f", lon, lat)})"^^geo:wktLiteral .
                bd:serviceParam wikibase:radius "${String.format(Locale.US, "%.1f", radius / 1000 + 3)}" . }
              ?item wdt:P31 ?t . VALUES ?t { wd:Q23397 wd:Q131681 wd:Q211302 wd:Q3215290 }
            } LIMIT 800""".trimIndent()
        val b = get("https://query.wikidata.org/sparql?format=json&query=" + URLEncoder.encode(q, "UTF-8"), 20000,
            accept = "application/sparql-results+json") ?: return emptyList()
        val rows = runCatching { JSONObject(String(b)).getJSONObject("results").getJSONArray("bindings") }.getOrNull() ?: return emptyList()
        return (0 until rows.length()).mapNotNull { i ->
            val m = Regex("Point\\(([-0-9.]+) ([-0-9.]+)\\)").find(rows.getJSONObject(i).getJSONObject("coord").getString("value")) ?: return@mapNotNull null
            TP(m.groupValues[2].toDouble(), m.groupValues[1].toDouble())
        }
    }

    /** Marque « lac » les randos dont le tracé (ou le but) passe à moins de 250 m d'un lac. */
    fun markLakes(treks: List<Trek>, lakes: List<TP>): List<Trek> {
        if (lakes.isEmpty()) return treks
        return treks.map { t ->
            if (t.lake) return@map t
            val pts = t.track ?: listOfNotNull(t.goalLat?.let { TP(it, t.goalLon!!) })
            if (pts.isEmpty()) return@map t
            val step = maxOf(1, pts.size / 300)
            val near = lakes.any { l -> pts.indices.step(step).any { i -> Geo.dist(l, pts[i]) < 250 } || Geo.dist(l, pts.last()) < 250 }
            if (near) t.copy(lake = true).also { it.score = t.score + 0.4 } else t
        }
    }

    // ------------------------------------------------------------------ cache (affichage instantané)
    fun toJson(t: Trek): JSONObject = JSONObject().apply {
        put("key", t.key); put("src", t.source.name); put("name", t.name); put("lat", t.lat); put("lon", t.lon); put("d", t.fromOrigin)
        t.length?.let { put("len", it) }; t.ascent?.let { put("asc", it) }; t.hours?.let { put("h", it) }
        t.difficulty?.let { put("diff", it) }; put("lvl", t.level); t.loop?.let { put("loop", it) }
        put("multi", t.multiDay); put("stage", t.stage); put("dep", t.departure); put("teaser", t.teaser)
        t.photo?.let { put("photo", it) }; put("prov", t.provider); t.webUrl?.let { put("web", it) }
        put("cat", t.category); t.elevation?.let { put("ele", it) }; put("fame", t.fame); put("ref", t.ref)
        t.goalLat?.let { put("glat", it); put("glon", t.goalLon) }; put("lake", t.lake); put("score", t.score)
        t.track?.let { tr ->
            val step = maxOf(1, tr.size / 600)
            put("trk", JSONArray().apply { tr.indices.step(step).forEach { i -> put(Math.round(tr[i].lat * 1e5)); put(Math.round(tr[i].lon * 1e5)) }
                if ((tr.size - 1) % step != 0) { put(Math.round(tr.last().lat * 1e5)); put(Math.round(tr.last().lon * 1e5)) } })
        }
    }

    fun fromJson(o: JSONObject): Trek? = runCatching {
        fun d(k: String) = if (o.has(k)) o.getDouble(k) else null
        Trek(
            key = o.getString("key"), source = HikeSource.valueOf(o.getString("src")), name = o.getString("name"),
            lat = o.getDouble("lat"), lon = o.getDouble("lon"), fromOrigin = o.getDouble("d"),
            length = d("len"), ascent = d("asc"), hours = d("h"), difficulty = o.optString("diff").takeIf { o.has("diff") },
            level = o.optInt("lvl"), loop = if (o.has("loop")) o.getBoolean("loop") else null,
            multiDay = o.optBoolean("multi"), stage = o.optBoolean("stage"), departure = o.optString("dep"), teaser = o.optString("teaser"),
            photo = o.optString("photo").takeIf { o.has("photo") }, provider = o.optString("prov"), webUrl = o.optString("web").takeIf { o.has("web") },
            category = o.optString("cat"), elevation = d("ele"), fame = o.optInt("fame"), ref = o.optString("ref"),
            goalLat = d("glat"), goalLon = d("glon"), lake = o.optBoolean("lake"), score = o.optDouble("score", 0.0),
            track = o.optJSONArray("trk")?.let { a -> (0 until a.length() / 2).map { i -> TP(a.getLong(2 * i) / 1e5, a.getLong(2 * i + 1) / 1e5) } },
        )
    }.getOrNull()

    // ------------------------------------------------------------------ Idées (Wikidata)
    private val IDEA_TYPES = mapOf(
        "Q8502" to ("Sommet" to 2.0), "Q207326" to ("Sommet" to 2.0), "Q23397" to ("Lac" to 2.0),
        "Q34038" to ("Cascade" to 2.0), "Q133056" to ("Col" to 1.2), "Q23413" to ("Château" to 1.5),
        "Q109607" to ("Ruines" to 1.2), "Q39715" to ("Phare" to 1.5), "Q193475" to ("Dolmen" to 1.2),
        "Q170980" to ("Menhir" to 1.0), "Q35509" to ("Grotte" to 1.2), "Q108325" to ("Chapelle" to 0.6),
        "Q1107656" to ("Jardin" to 0.6), "Q54050" to ("Colline" to 1.5), "Q39816" to ("Vallée" to 0.8),
        "Q185113" to ("Cap" to 1.6), "Q40080" to ("Plage" to 1.0),
        "Q2143825" to ("Sentier" to 1.0), "Q1361048" to ("Gorges" to 1.8), "Q150784" to ("Canyon" to 1.8),
        "Q1144661" to ("Point de vue" to 1.8), "Q47521" to ("Gorges" to 1.8), "Q4421" to ("Forêt" to 0.8),
    )

    fun ideasAround(lat: Double, lon: Double, radius: Double): List<Trek> {
        val values = IDEA_TYPES.keys.joinToString(" ") { "wd:$it" }
        val q = """
            SELECT ?item ?itemLabel ?type ?coord ?sl ?ele ?img WHERE {
              SERVICE wikibase:around { ?item wdt:P625 ?coord . bd:serviceParam wikibase:center "Point(${String.format(Locale.US, "%.5f %.5f", lon, lat)})"^^geo:wktLiteral .
                bd:serviceParam wikibase:radius "${String.format(Locale.US, "%.1f", radius / 1000)}" . }
              ?item wdt:P31 ?type . VALUES ?type { $values }
              ?item wikibase:sitelinks ?sl .
              OPTIONAL { ?item wdt:P2044 ?ele . }
              OPTIONAL { ?item wdt:P18 ?img . }
              SERVICE wikibase:label { bd:serviceParam wikibase:language "fr,en". }
            } LIMIT 600""".trimIndent()
        val b = get("https://query.wikidata.org/sparql?format=json&query=" + URLEncoder.encode(q, "UTF-8"), 30000,
            accept = "application/sparql-results+json") ?: return emptyList()
        val rows = runCatching { JSONObject(String(b)).getJSONObject("results").getJSONArray("bindings") }.getOrNull() ?: return emptyList()
        val byItem = LinkedHashMap<String, Trek>()
        for (i in 0 until rows.length()) {
            val r = rows.getJSONObject(i)
            val item = r.getJSONObject("item").getString("value").substringAfterLast("/")
            val label = r.optJSONObject("itemLabel")?.optString("value") ?: continue
            if (label.matches(Regex("Q\\d+"))) continue
            val type = r.getJSONObject("type").getString("value").substringAfterLast("/")
            val (cat, w) = IDEA_TYPES[type] ?: continue
            val m = Regex("Point\\(([-0-9.]+) ([-0-9.]+)\\)").find(r.getJSONObject("coord").getString("value")) ?: continue
            val plon = m.groupValues[1].toDouble(); val plat = m.groupValues[2].toDouble()
            val sl = r.optJSONObject("sl")?.optString("value")?.toIntOrNull() ?: 0
            val d = Geo.dist(lat, lon, plat, plon)
            val prev = byItem[item]
            val img = r.optJSONObject("img")?.optString("value")?.let {
                "https://commons.wikimedia.org/wiki/Special:FilePath/" + it.substringAfterLast("/") + "?width=480"
            }
            val h = Trek(
                key = "wd:$item", source = HikeSource.IDEA, name = label.replaceFirstChar { it.titlecase(Locale.FRENCH) },
                lat = plat, lon = plon, fromOrigin = d, category = cat,
                elevation = r.optJSONObject("ele")?.optString("value")?.toDoubleOrNull(), fame = sl,
                photo = img, provider = "Wikidata", webUrl = "https://www.wikidata.org/wiki/$item",
                score = w * 2 + ln(1.0 + sl) * 1.5 - d / radius,
            )
            if (prev == null || h.score > prev.score) byItem[item] = h
        }
        // un même sommet peut exister sous deux fiches proches : on garde la plus connue
        val out = ArrayList<Trek>()
        for (h in byItem.values.sortedByDescending { it.score }) {
            if (out.none { Geo.dist(it.lat, it.lon, h.lat, h.lon) < 250 || norm(it.name) == norm(h.name) && Geo.dist(it.lat, it.lon, h.lat, h.lon) < 3000 }) out.add(h)
        }
        return out
    }

    /** Idées : au moins [min] buts, quitte à élargir la zone (jusqu'à 30 km). */
    fun ideas(lat: Double, lon: Double, radius: Double, min: Int = 10, max: Int = 40): List<Trek> {
        var r = radius
        var list = ideasAround(lat, lon, r)
        while (list.size < min && r < 30_000) { r = minOf(30_000.0, r * 2); list = ideasAround(lat, lon, r) }
        return list.take(max)
    }

    // ------------------------------------------------------------------ fusion et classement
    /** Même rando ? (noms proches au sens strict, départs voisins) */
    private fun sameTrek(a: Trek, b: Trek): Boolean {
        val x = norm(a.name).split(" ").toSet(); val y = norm(b.name).split(" ").toSet()
        if (x.isEmpty() || y.isEmpty()) return false
        val j = x.intersect(y).size.toDouble() / maxOf(x.size, y.size)
        return j >= 0.5 && Geo.dist(a.lat, a.lon, b.lat, b.lon) < 3000
    }

    /** Supprime les doublons (officiel > Camptocamp > OSM), puis note tout le monde. */
    fun merge(official: List<Trek>, osm: List<Trek>, radius: Double, c2c: List<Trek> = emptyList(), open: List<Trek> = emptyList()): List<Trek> {
        val keptOsm = osm.filter { o ->
            official.none { f ->
                similar(f.name, o.name) && Geo.dist(f.lat, f.lon, o.lat, o.lon) < 6000 ||
                    Geo.dist(f.lat, f.lon, o.lat, o.lon) < 400 && f.length != null && o.length != null &&
                    kotlin.math.abs(f.length - o.length) < 0.2 * f.length
            }
        }.distinctBy { norm(it.name) + "|" + (it.length?.div(500)?.toInt() ?: 0) }
        val officialUnique = official.distinctBy { norm(it.name) + "|" + (it.length?.div(300)?.toInt() ?: 0) }
        val keptC2c = c2c.filter { k -> officialUnique.none { sameTrek(it, k) } }.distinctBy { it.key }
        val keptOpen = open.filter { k -> officialUnique.none { sameTrek(it, k) } && keptC2c.none { sameTrek(it, k) } }.distinctBy { it.key }
        val keptOsm2 = keptOsm.filter { o -> keptC2c.none { sameTrek(it, o) } && keptOpen.none { sameTrek(it, o) } }
        val all = officialUnique + keptC2c + keptOpen + keptOsm2
        all.forEach { h ->
            h.score = (when (h.source) { HikeSource.OFFICIAL -> 3.0; HikeSource.C2C, HikeSource.OPEN -> 2.5; else -> 2.0 }) +
                (if (h.lake) 0.4 else 0.0) +
                (if (h.loop == true) 1.0 else 0.0) +
                (if (h.teaser.isNotBlank()) 0.3 else 0.0) + (if (h.photo != null) 0.3 else 0.0) -
                1.5 * h.fromOrigin / radius -
                (if (h.multiDay) 4.0 else 0.0) - (if (h.stage) 0.8 else 0.0) -
                (if ((h.length ?: 5000.0) < 1500) 1.0 else 0.0)
        }
        return all.sortedByDescending { it.score }
    }

    /** Recherche complète (bloquante). */
    fun search(lat: Double, lon: Double, radius: Double): Pair<List<Trek>, List<Trek>> {
        val f = parallel(listOf({ official(lat, lon, radius) }, { osm(lat, lon, radius) }, { c2c(lat, lon, radius) }, { openData(lat, lon, radius) }, { lakesAround(lat, lon, radius) }), 90)
        @Suppress("UNCHECKED_CAST") fun l(i: Int) = (f.getOrNull(i) as? List<Trek>) ?: emptyList()
        val lakes = (f.getOrNull(4) as? List<*>)?.filterIsInstance<TP>() ?: emptyList()
        val merged = markLakes(merge(l(0), l(1), radius, l(2), l(3)), lakes).sortedByDescending { it.score }
        return merged to ideas(lat, lon, radius)
    }
}
