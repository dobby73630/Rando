package fr.cedric.rando

import android.content.Context
import android.util.Xml
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.InputStream
import java.util.UUID

/**
 * Un itinéraire. S'il a été planifié dans l'appli, [waypoints] et [segments]
 * permettent de continuer à le modifier ; un GPX importé n'a que [importedTrack].
 */
data class Route(
    val id: String = UUID.randomUUID().toString().take(8),
    val name: String,
    val created: Long = System.currentTimeMillis(),
    val waypoints: List<TP> = emptyList(),
    val segments: List<List<TP>> = emptyList(),
    val importedTrack: List<TP> = emptyList(),
) {
    val points: List<TP> by lazy {
        if (importedTrack.isNotEmpty()) importedTrack
        else segments.flatMapIndexed { i, s -> if (i == 0) s else s.drop(1) }
    }
    val distance: Double by lazy { Geo.length(points) }
    val climb: Pair<Double, Double> by lazy { Geo.climb(points) }
    val editable get() = importedTrack.isEmpty()

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("name", name); put("created", created)
        put("waypoints", ptsToJson(waypoints))
        put("segments", JSONArray().apply { segments.forEach { put(ptsToJson(it)) } })
        put("imported", ptsToJson(importedTrack))
    }

    companion object {
        fun fromJson(o: JSONObject): Route {
            val segs = o.optJSONArray("segments") ?: JSONArray()
            return Route(
                id = o.getString("id"),
                name = o.optString("name", "Itinéraire"),
                created = o.optLong("created"),
                waypoints = ptsFromJson(o.optJSONArray("waypoints")),
                segments = (0 until segs.length()).map { ptsFromJson(segs.getJSONArray(it)) },
                importedTrack = ptsFromJson(o.optJSONArray("imported")),
            )
        }
    }
}

fun ptsToJson(pts: List<TP>): JSONArray = JSONArray().apply {
    pts.forEach { p ->
        put(JSONArray().apply {
            put(round6(p.lat)); put(round6(p.lon))
            if (!p.ele.isNaN()) put(Math.round(p.ele * 10) / 10.0)
        })
    }
}

fun ptsFromJson(a: JSONArray?): List<TP> {
    if (a == null) return emptyList()
    return (0 until a.length()).map {
        val p = a.getJSONArray(it)
        TP(p.getDouble(0), p.getDouble(1), if (p.length() > 2) p.getDouble(2) else Double.NaN)
    }
}

private fun round6(v: Double) = Math.round(v * 1e6) / 1e6

class RouteStore(private val ctx: Context) {
    private val dir get() = File(ctx.filesDir, "routes").apply { mkdirs() }

    fun all(): List<Route> = dir.listFiles { f -> f.name.endsWith(".json") }
        ?.mapNotNull { runCatching { Route.fromJson(JSONObject(it.readText())) }.getOrNull() }
        ?.sortedByDescending { it.created } ?: emptyList()

    fun get(id: String): Route? = all().firstOrNull { it.id == id }

    fun save(r: Route) = File(dir, "${r.id}.json").writeText(r.toJson().toString())

    fun delete(id: String) { File(dir, "$id.json").delete() }
}

object Gpx {
    /** Lit les points d'un GPX (trkpt, sinon rtept, sinon wpt). Retourne nom + points. */
    fun parse(input: InputStream): Pair<String?, List<TP>> {
        val trk = ArrayList<TP>(); val rte = ArrayList<TP>(); val wpt = ArrayList<TP>()
        var name: String? = null
        val p = Xml.newPullParser()
        p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        p.setInput(input, null)
        var curList: ArrayList<TP>? = null
        var lat = 0.0; var lon = 0.0; var ele = Double.NaN
        var text = StringBuilder()
        var depthName = false
        var ev = p.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            when (ev) {
                XmlPullParser.START_TAG -> {
                    val tag = p.name.substringAfter(':')
                    text = StringBuilder()
                    when (tag) {
                        "trkpt", "rtept", "wpt" -> {
                            curList = when (tag) { "trkpt" -> trk; "rtept" -> rte; else -> wpt }
                            lat = p.getAttributeValue(null, "lat")?.toDoubleOrNull() ?: 0.0
                            lon = p.getAttributeValue(null, "lon")?.toDoubleOrNull() ?: 0.0
                            ele = Double.NaN
                        }
                        "name" -> depthName = curList == null && name == null
                    }
                }
                XmlPullParser.TEXT -> text.append(p.text)
                XmlPullParser.END_TAG -> {
                    when (p.name.substringAfter(':')) {
                        "ele" -> if (curList != null) ele = text.toString().trim().toDoubleOrNull() ?: Double.NaN
                        "name" -> if (depthName) { name = text.toString().trim().ifEmpty { null }; depthName = false }
                        "trkpt", "rtept", "wpt" -> { curList?.add(TP(lat, lon, ele)); curList = null }
                    }
                }
            }
            ev = p.next()
        }
        val pts = when { trk.size >= 2 -> trk; rte.size >= 2 -> rte; else -> wpt }
        return name to pts
    }

    fun write(r: Route): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8"?>""").append('\n')
        append("""<gpx version="1.1" creator="Carte Rando" xmlns="http://www.topografix.com/GPX/1/1">""").append('\n')
        append("<trk><name>").append(esc(r.name)).append("</name><trkseg>\n")
        r.points.forEach { p ->
            append("""<trkpt lat="${p.lat}" lon="${p.lon}">""")
            if (!p.ele.isNaN()) append("<ele>").append(p.ele).append("</ele>")
            append("</trkpt>\n")
        }
        append("</trkseg></trk></gpx>\n")
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}
