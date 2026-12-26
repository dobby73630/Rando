package fr.cedric.rando

import android.content.Context
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.Wearable
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/** Le téléphone a (re)nommé une rando : /rando-hikename/<id>, nom en UTF-8 (même chemin côté montre). */
const val PATH_HIKE_NAME = "/rando-hikename/"

/** Altitude du terrain : RGE ALTI de l'IGN (précision métrique en France), Copernicus 90 m ailleurs. */
object Dem {
    /** Altitudes des points (NaN si inconnue), ou null si aucun service ne répond. */
    fun elevations(pts: List<TP>): DoubleArray? {
        if (pts.isEmpty()) return DoubleArray(0)
        val out = DoubleArray(pts.size) { Double.NaN }
        var anyAnswer = false
        // 1. IGN, par paquets de 150 points
        pts.indices.chunked(150).forEach { chunk ->
            val lon = chunk.joinToString("|") { String.format(Locale.US, "%.6f", pts[it].lon) }
            val lat = chunk.joinToString("|") { String.format(Locale.US, "%.6f", pts[it].lat) }
            val url = "https://data.geopf.fr/altimetrie/1.0/calcul/alti/rest/elevation.json?resource=ign_rge_alti_wld" +
                "&delimiter=" + URLEncoder.encode("|", "UTF-8") + "&indent=false&measures=false&zonly=true" +
                "&lon=" + URLEncoder.encode(lon, "UTF-8") + "&lat=" + URLEncoder.encode(lat, "UTF-8")
            val a = Http.getBytes(url, 20000)?.let { b -> runCatching { JSONObject(String(b)).getJSONArray("elevations") }.getOrNull() }
            if (a != null && a.length() == chunk.size) {
                anyAnswer = true
                chunk.forEachIndexed { i, k -> val v = a.optDouble(i, Double.NaN); if (!v.isNaN() && v > -1000) out[k] = v }
            }
        }
        // 2. points restés sans altitude (hors de France, coupure) : Open-Meteo
        val missing = out.indices.filter { out[it].isNaN() }
        missing.chunked(100).forEach { chunk ->
            val lat = chunk.joinToString(",") { String.format(Locale.US, "%.5f", pts[it].lat) }
            val lon = chunk.joinToString(",") { String.format(Locale.US, "%.5f", pts[it].lon) }
            val a = Http.getBytes("https://api.open-meteo.com/v1/elevation?latitude=$lat&longitude=$lon", 20000)
                ?.let { b -> runCatching { JSONObject(String(b)).getJSONArray("elevation") }.getOrNull() }
            if (a != null && a.length() == chunk.size) { anyAnswer = true; chunk.forEachIndexed { i, k -> out[k] = a.optDouble(i, Double.NaN) } }
        }
        return if (anyAnswer) out else null
    }
}

/**
 * Recale la courbe d'altitude d'une rando sur le relief réel, comme la « correction d'altitude » de
 * Garmin/Strava : le baromètre de la montre donne la FORME (précise au mètre), le relief IGN donne le
 * NIVEAU (le calage de départ de la montre peut être faux de plusieurs dizaines de mètres).
 */
object AltFix {
    private fun median(v: List<Double>): Double { val s = v.sorted(); return if (s.isEmpty()) 0.0 else s[s.size / 2] }

    /**
     * Correction (en mètres) à ajouter à chaque point, ou null si le relief est introuvable.
     * Fonction pure, testable sans téléphone : [dem] donne l'altitude du terrain aux points [idx].
     */
    fun corrections(s: List<HikeSample>, idx: List<Int>, dem: DoubleArray): DoubleArray? {
        val n = s.size
        val okIdx = idx.indices.filter { !dem[it].isNaN() }
        if (okIdx.size < 5) return null
        val useBaro = s.count { !it.baro.isNaN() } >= n * 0.8
        val delta = DoubleArray(n)
        if (useBaro) {
            // altitude = baromètre + a + b × heures (b : dérive météo de la pression pendant la rando)
            val t0 = s[0].t
            var pts = okIdx.mapNotNull { k -> val i = idx[k]; if (s[i].baro.isNaN()) null else Triple((s[i].t - t0) / 3.6e6, dem[k] - s[i].baro, i) }
            var a = 0.0; var b = 0.0
            repeat(3) {
                if (pts.size < 5) return null
                val mx = pts.sumOf { it.first } / pts.size; val my = pts.sumOf { it.second } / pts.size
                val sxx = pts.sumOf { (it.first - mx) * (it.first - mx) }
                b = if (sxx > 1e-6) pts.sumOf { (it.first - mx) * (it.second - my) } / sxx else 0.0
                b = b.coerceIn(-30.0, 30.0)   // au-delà de 30 m/h, ce n'est plus de la météo
                a = my - b * mx
                // on écarte les points où le GPS était loin du vrai chemin (relief d'à côté)
                val res = pts.map { abs(it.second - (a + b * it.first)) }
                val lim = maxOf(8.0, 3 * median(res))
                pts = pts.filterIndexed { j, _ -> res[j] <= lim }
            }
            val fallback = median(okIdx.map { k -> dem[k] - s[idx[k]].alt }.filter { !it.isNaN() })
            for (i in 0 until n) {
                delta[i] = if (s[i].baro.isNaN() || s[i].alt.isNaN()) fallback
                else s[i].baro + a + b * (s[i].t - t0) / 3.6e6 - s[i].alt
            }
        } else {
            // randos enregistrées avant : écart au relief, lissé par médiane glissante (garde les « marches »
            // de recalage de la montre, qu'on veut justement effacer)
            val r = okIdx.map { k -> idx[k] to (dem[k] - s[idx[k]].alt) }.filter { !it.second.isNaN() }
            if (r.size < 5) return null
            val sm = r.indices.map { j -> median(r.subList(maxOf(0, j - 8), minOf(r.size, j + 9)).map { it.second }) }
            val keys = IntArray(r.size) { r[it].first }
            for (i in 0 until n) {
                var hi = java.util.Arrays.binarySearch(keys, i); if (hi < 0) hi = -hi - 1
                delta[i] = when {
                    hi >= r.size -> sm.last()
                    keys[hi] == i || hi == 0 -> sm[hi]
                    else -> { val i0 = keys[hi - 1]; val i1 = keys[hi]; val f = (i - i0).toDouble() / (i1 - i0); sm[hi - 1] + (sm[hi] - sm[hi - 1]) * f }
                }
            }
        }
        return delta
    }

    /** Points où l'on demande l'altitude du terrain : un tous les ~15 m, 1500 au plus. */
    fun pickIndices(s: List<HikeSample>): List<Int> {
        if (s.isEmpty()) return emptyList()
        val out = arrayListOf(0); var acc = 0.0
        for (i in 1 until s.size) {
            acc += Geo.dist(s[i - 1].lat, s[i - 1].lon, s[i].lat, s[i].lon)
            if (acc >= 15) { out.add(i); acc = 0.0 }
        }
        if (out.last() != s.size - 1) out.add(s.size - 1)
        return if (out.size <= 1500) out else List(1500) { out[it * out.size / 1500] }
    }

    /** Applique la correction à l'objet JSON de la rando (points et trace d'origine). Réseau : hors du fil principal. */
    fun apply(o: JSONObject): Boolean {
        val h = Hike(File("x"), o)
        val s = h.samples
        if (s.size < 10) return false
        val idx = pickIndices(s)
        val dem = Dem.elevations(idx.map { TP(s[it].lat, s[it].lon) }) ?: return false
        val d = corrections(s, idx, dem) ?: return false
        fun fix(a: JSONArray, ts: LongArray, dl: DoubleArray) {
            for (i in 0 until a.length()) {
                val p = a.getJSONArray(i)
                if (p.isNull(3)) continue
                val t = p.getLong(0)
                // correction au même instant (interpolée) : marche aussi pour la trace d'origine
                var k = java.util.Arrays.binarySearch(ts, t); if (k < 0) k = (-k - 1).coerceIn(0, ts.size - 1)
                p.put(3, Math.round((p.getDouble(3) + dl[k]) * 10) / 10.0)
            }
        }
        val ts = LongArray(s.size) { s[it].t }
        // les points de « samples » sont dans l'ordre du temps (la montre les ajoute au fil de l'eau)
        o.optJSONArray("samples")?.let { fix(it, ts, d) }
        o.optJSONArray("samplesRaw")?.let { fix(it, ts, d) }
        o.put("altFixed", true)
        return true
    }
}

/** Nom lisible tiré des lieux traversés : « Boucle depuis Chez Garins par le Petit Mont ». */
object HikeNaming {
    private val keys = listOf("hamlet", "isolated_dwelling", "locality", "village", "neighbourhood", "suburb", "town", "city", "municipality")

    private fun place(lat: Double, lon: Double): String? {
        val url = String.format(Locale.US, "https://nominatim.openstreetmap.org/reverse?format=jsonv2&zoom=16&addressdetails=1&accept-language=fr&lat=%.5f&lon=%.5f", lat, lon)
        val o = Http.getBytes(url, 15000)?.let { runCatching { JSONObject(String(it)) }.getOrNull() } ?: return null
        val a = o.optJSONObject("address") ?: return null
        return keys.firstNotNullOfOrNull { k -> a.optString(k).takeIf { it.isNotBlank() } }
    }

    /** Est-ce un nom donné par défaut (à remplacer) ? */
    fun isDefault(name: String) = name.isBlank() || name == "Rando" || name.startsWith("Découverte") || name == "Rando libre"

    fun auto(s: List<HikeSample>): String? {
        if (s.size < 2) return null
        val a = s.first(); val z = s.last()
        val far = s.maxBy { Geo.dist(a.lat, a.lon, it.lat, it.lon) }
        val loop = Geo.dist(a.lat, a.lon, z.lat, z.lon) < 400
        val p0 = place(a.lat, a.lon) ?: return null
        Thread.sleep(1100)   // règle d'usage de Nominatim : une requête par seconde
        return if (loop) {
            val pf = if (Geo.dist(a.lat, a.lon, far.lat, far.lon) > 800) place(far.lat, far.lon) else null
            if (pf != null && pf != p0) "Boucle depuis $p0 par $pf" else "Boucle depuis $p0"
        } else {
            val p1 = place(z.lat, z.lon)
            if (p1 != null && p1 != p0) "$p0 → $p1" else "Depuis $p0"
        }
    }

    fun fallback(start: Long) = "Rando du " + SimpleDateFormat("d MMMM", Locale.FRANCE).format(Date(start))
}

/** Itinéraires déjà parcourus : id de l'itinéraire → date et rando. Gardé à part (une modification de l'itinéraire ne l'efface pas). */
object RouteDone {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("routedone", Context.MODE_PRIVATE)
    val version = kotlinx.coroutines.flow.MutableStateFlow(0)

    fun get(ctx: Context, routeId: String): Long = prefs(ctx).getLong(routeId, 0L)
    fun mark(ctx: Context, routeId: String, at: Long) {
        prefs(ctx).edit().putLong(routeId, at).apply(); version.value++
        // sur la montre, « Itinéraires » ne garde que ceux à faire (la rando elle-même est dans « Mes randos »)
        WatchSync.removeCourse(ctx, routeId)
    }
    fun unmark(ctx: Context, routeId: String) { prefs(ctx).edit().remove(routeId).apply(); version.value++ }

    /** Part de l'itinéraire passée à moins de 60 m de la trace (0 à 1). */
    fun coverage(route: List<TP>, track: List<HikeSample>): Double {
        if (route.size < 2 || track.isEmpty()) return 0.0
        // grille de ~100 m pour chercher vite les points de la trace proches
        val cell = 0.001
        val grid = HashMap<Long, MutableList<HikeSample>>()
        fun key(la: Double, lo: Double) = (Math.floor(la / cell).toLong() shl 32) xor (Math.floor(lo / cell).toLong() and 0xffffffffL)
        track.forEach { grid.getOrPut(key(it.lat, it.lon)) { ArrayList() }.add(it) }
        val step = maxOf(1, route.size / 300)
        var near = 0; var total = 0
        for (i in route.indices step step) {
            val p = route[i]; total++
            var hit = false
            loop@ for (dy in -1..1) for (dx in -1..1) {
                val l = grid[key(p.lat + dy * cell, p.lon + dx * cell)] ?: continue
                if (l.any { Geo.dist(p.lat, p.lon, it.lat, it.lon) < 60 }) { hit = true; break@loop }
            }
            if (hit) near++
        }
        return near.toDouble() / total
    }

    /** Itinéraires parcourus (au moins 80 %) par cette rando, le mieux couvert d'abord. */
    fun detect(ctx: Context, s: List<HikeSample>): List<Route> {
        if (s.size < 10) return emptyList()
        val la0 = s.minOf { it.lat } - 0.01; val la1 = s.maxOf { it.lat } + 0.01
        val lo0 = s.minOf { it.lon } - 0.015; val lo1 = s.maxOf { it.lon } + 0.015
        return RouteStore(ctx).all()
            .filter { r -> r.points.isNotEmpty() && r.points.all { it.lat in la0..la1 && it.lon in lo0..lo1 } }
            .map { it to coverage(it.points, s) }
            .filter { it.second >= 0.8 }
            .sortedByDescending { it.second }
            .map { it.first }
    }
}

/**
 * Traitement d'une rando reçue de la montre (en arrière-plan) : altitude recalée sur le relief,
 * itinéraire reconnu, nom lisible. Ne refait rien si c'est déjà fait.
 */
object HikeImport {
    fun process(ctx: Context, f: File, nodeId: String?) {
        val o = runCatching { JSONObject(f.readText()) }.getOrNull() ?: return
        if (o.optBoolean("processed")) return
        var changed = false
        if (!o.optBoolean("altFixed")) changed = runCatching { AltFix.apply(o) }.getOrDefault(false) or changed
        val h = Hike(f, o)
        val done = runCatching { RouteDone.detect(ctx, h.samples) }.getOrDefault(emptyList())
        done.forEach { RouteDone.mark(ctx, it.id, h.start) }
        val oldName = o.optString("name", "Rando")
        var name = oldName
        if (HikeNaming.isDefault(oldName)) {
            name = done.firstOrNull()?.name ?: runCatching { HikeNaming.auto(h.samples) }.getOrNull() ?: HikeNaming.fallback(h.start)
            o.put("name", name); o.put("autoName", true); changed = true
        }
        o.put("processed", true)
        val tmp = File(f.parentFile, f.name + ".tmp"); tmp.writeText(o.toString())
        if (tmp.renameTo(f)) HikeStore.version.value++
        if (name != oldName) sendName(ctx, h.id, name, nodeId)
    }

    /** Le nom suit sur la montre (« Mes randos »). */
    fun sendName(ctx: Context, id: String, name: String, nodeId: String? = null) {
        runCatching {
            val mc = Wearable.getMessageClient(ctx)
            val nodes = if (nodeId != null) listOf(nodeId) else Tasks.await(Wearable.getNodeClient(ctx).connectedNodes).map { it.id }
            nodes.forEach { mc.sendMessage(it, PATH_HIKE_NAME + id, name.toByteArray(Charsets.UTF_8)) }
        }
    }
}
