package fr.cedric.rando.wear

import android.content.Context
import android.graphics.Bitmap
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Itinéraire synchronisé par le téléphone (DataClient : livré dès que la montre est connectée). */
const val PATH_COURSE = "/rando-course/"
const val PATH_COURSE_ACK = "/rando-course-ack/"
const val PATH_COURSE_DEL = "/rando-course-del/"   // montre → tél : supprimé sur la montre
const val PATH_LIVEROUTE = "/rando-liveroute"       // nouveau trajet pendant la rando
const val PATH_MAPS_REQ = "/rando-maps-req"
const val PATH_MAPS = "/rando-maps"

/**
 * Les itinéraires venant du téléphone sont des « paquets » légers sans carte : la montre affiche
 * toutes les cartes déjà installées qui couvrent la zone (cartes par région, façon Garmin).
 */
object CourseStore {
    fun dirFor(ctx: Context, id: String) = File(PackStore.root(ctx), "c_" + id.filter { it.isLetterOrDigit() || it == '-' || it == '_' })

    /** Enregistre (ou remplace) l'itinéraire reçu ; renvoie le paquet. */
    fun save(ctx: Context, id: String, json: String): Pack? {
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
        val pts = o.optJSONArray("pts") ?: return null
        if (pts.length() < 2) return null
        val dir = dirFor(ctx, id).apply { mkdirs() }
        val route = JSONArray()
        val list = ArrayList<TP>()
        for (i in 0 until pts.length()) {
            val p = pts.getJSONArray(i)
            val tp = TP(p.getDouble(0), p.getDouble(1), if (p.length() > 2 && !p.isNull(2)) p.getDouble(2) else Double.NaN)
            list.add(tp)
            route.put(JSONArray().apply { put(tp.lat); put(tp.lon); if (!tp.ele.isNaN()) put(tp.ele) })
        }
        val meta = JSONObject().apply {
            put("id", dir.name); put("name", o.optString("name", "Itinéraire")); put("created", o.optLong("updated", System.currentTimeMillis()))
            put("course", true); put("phoneId", id)
            put("layers", JSONArray())
            Geo.bbox(list)?.let { put("bbox", JSONArray(listOf(it.south, it.west, it.north, it.east))) }
            put("route", route)
            put("distance", Geo.length(list)); put("ascent", Geo.climb(list).first)
            put("pois", o.optJSONArray("markers") ?: JSONArray())
        }
        // écriture atomique : jamais de meta.json à moitié écrit
        val tmp = File(dir, "meta.json.tmp"); tmp.writeText(meta.toString()); tmp.renameTo(File(dir, "meta.json"))
        PackStore.version.value++
        return PackStore.get(ctx, dir.name)
    }

    fun delete(ctx: Context, id: String) {
        dirFor(ctx, id).deleteRecursively()
        PackStore.version.value++
    }

    /** Les paquets qui contiennent des cartes (zones ou itinéraires envoyés avec leur carte). */
    fun maps(ctx: Context): List<Pack> = PackStore.all(ctx).filter { p -> p.layers.isNotEmpty() && p.layers.any { File(p.dir, it.file).exists() } }

    /** Part des points du tracé couverts par au moins une carte de la montre, et nom de la carte principale. */
    fun coverage(ctx: Context, pts: List<TP>): Pair<Double, String?> {
        if (pts.isEmpty()) return 0.0 to null
        val maps = maps(ctx).filter { it.bbox != null }
        if (maps.isEmpty()) return 0.0 to null
        val step = maxOf(1, pts.size / 200)
        val sample = pts.filterIndexed { i, _ -> i % step == 0 }
        val counts = HashMap<String, Int>()
        var covered = 0
        for (p in sample) {
            val m = maps.firstOrNull { it.bbox!!.contains(p.lat, p.lon) }
            if (m != null) { covered++; counts[m.name] = (counts[m.name] ?: 0) + 1 }
        }
        return covered.toDouble() / sample.size to counts.maxByOrNull { it.value }?.key
    }

    /**
     * Complète un paquet sans carte (itinéraire synchronisé, rando libre) avec ce que les cartes
     * installées savent de la zone : points d'intérêt, graphe de chemins hors ligne, recherche.
     */
    fun enrich(ctx: Context, p: Pack): Pack {
        val start = p.route.firstOrNull()
        val zone = p.bbox ?: Geo.bbox(p.route)
        val maps = maps(ctx).filter { it.id != p.id && it.bbox != null }
        val home = start?.let { s -> maps.firstOrNull { it.bbox!!.contains(s.lat, s.lon) } }
            ?: zone?.let { z -> maps.firstOrNull { it.bbox!!.intersects(z) } }
        val extraPois = if (zone == null) emptyList() else maps.filter { it.bbox!!.intersects(zone) }.flatMap { it.pois }
            .filter { zone.expand(0.02).contains(it.lat, it.lon) }
        val pois = (p.pois + extraPois).distinctBy { "%.4f,%.4f,%s".format(it.lat, it.lon, it.type) }
        return p.copy(
            pois = pois,
            graphFile = p.graphFile ?: home?.graphFile,
            searchFile = p.searchFile ?: home?.searchFile,
        )
    }

    /** Liste des cartes de la montre, pour le téléphone (taille, emprise). */
    fun mapsJson(ctx: Context): String = JSONArray().apply {
        maps(ctx).forEach { m ->
            put(JSONObject().apply {
                put("id", m.id); put("name", m.name); put("mb", Math.round(m.sizeMb * 10) / 10.0)
                m.bbox?.let { put("bbox", JSONArray(listOf(it.south, it.west, it.north, it.east))) }
            })
        }
    }.toString()
}

/** Plusieurs fichiers MBTiles d'une même couche (IGN, OTM…) assemblés : la tuile vient du premier qui l'a. */
class TileSet(private val sources: List<Pair<BBox?, MbTiles>>) {
    fun tile(z: Int, x: Int, y: Int): Bitmap? {
        val n = (1 shl z).toDouble()
        val lon = (x + 0.5) / n * 360.0 - 180.0
        val lat = Math.toDegrees(kotlin.math.atan(kotlin.math.sinh(Math.PI * (1 - 2 * (y + 0.5) / n))))
        // seulement les cartes dont l'emprise (élargie) contient la tuile : pas de requête inutile
        for ((b, db) in sources) if (b == null || b.expand(0.05).contains(lat, lon)) db.tile(z, x, y)?.let { return it }
        return null
    }

    fun close() = sources.forEach { it.second.close() }
}

fun BBox.contains(lat: Double, lon: Double) = lat in south..north && lon in west..east
fun BBox.intersects(o: BBox) = !(o.west > east || o.east < west || o.south > north || o.north < south)
fun BBox.expand(deg: Double) = BBox(south - deg, west - deg, north + deg, east + deg)
