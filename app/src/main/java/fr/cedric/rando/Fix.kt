package fr.cedric.rando

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.draw.clipToBounds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.osmdroid.util.BoundingBox
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import java.util.PriorityQueue
import kotlin.math.cos
import kotlin.math.sqrt

/**
 * Recalage de la trace GPS sur les chemins (OpenStreetMap) :
 * chaque point proche d'un chemin (< tolérance) y est projeté, et deux points recalés
 * sont reliés en suivant le chemin. Loin de tout chemin : le point GPS est gardé tel quel.
 */
class PathGraph(json: String) {
    val lat: DoubleArray
    val lon: DoubleArray
    private val ea: IntArray   // arêtes (a, b)
    private val eb: IntArray
    private val adjStart: IntArray
    private val adj: IntArray
    private val adjLen: FloatArray
    private val kx: Double
    private val grid = HashMap<Long, MutableList<Int>>()
    private val cell = 0.001 // ~100 m

    init {
        val o = JSONObject(json)
        val n = o.getJSONArray("n"); val w = o.getJSONArray("w")
        val count = n.length() / 2
        lat = DoubleArray(count) { n.getInt(it * 2) / 1e5 }
        lon = DoubleArray(count) { n.getInt(it * 2 + 1) / 1e5 }
        kx = 111320.0 * cos(Math.toRadians(if (count > 0) lat.average() else 45.0))
        val a = ArrayList<Int>(); val b = ArrayList<Int>()
        for (i in 0 until w.length()) {
            val way = w.getJSONArray(i)
            for (k in 2 until way.length()) { a.add(way.getInt(k - 1)); b.add(way.getInt(k)) }
        }
        ea = a.toIntArray(); eb = b.toIntArray()
        val start = IntArray(count + 1)
        for (e in ea.indices) { start[ea[e] + 1]++; start[eb[e] + 1]++ }
        for (i in 0 until count) start[i + 1] += start[i]
        val fill = start.copyOf()
        val ad = IntArray(ea.size * 2); val al = FloatArray(ea.size * 2)
        for (e in ea.indices) {
            val len = dist(ea[e], eb[e]).toFloat()
            ad[fill[ea[e]]] = eb[e]; al[fill[ea[e]]++] = len
            ad[fill[eb[e]]] = ea[e]; al[fill[eb[e]]++] = len
        }
        adjStart = start; adj = ad; adjLen = al
        // index spatial des arêtes
        for (e in ea.indices) {
            val la0 = minOf(lat[ea[e]], lat[eb[e]]); val la1 = maxOf(lat[ea[e]], lat[eb[e]])
            val lo0 = minOf(lon[ea[e]], lon[eb[e]]); val lo1 = maxOf(lon[ea[e]], lon[eb[e]])
            var y = Math.floor(la0 / cell).toLong()
            while (y <= Math.floor(la1 / cell).toLong()) {
                var x = Math.floor(lo0 / cell).toLong()
                while (x <= Math.floor(lo1 / cell).toLong()) { grid.getOrPut((y shl 32) xor x) { ArrayList() }.add(e); x++ }
                y++
            }
        }
    }

    private fun dist(i: Int, j: Int): Double {
        val dx = (lon[j] - lon[i]) * kx; val dy = (lat[j] - lat[i]) * 110540.0
        return sqrt(dx * dx + dy * dy)
    }

    class Snap(val edge: Int, val t: Double, val lat: Double, val lon: Double, val d: Double)

    /** Projection sur l'arête la plus proche, si elle est à moins de [r] mètres. */
    fun snap(la: Double, lo: Double, r: Double): Snap? {
        var best: Snap? = null
        val cy = Math.floor(la / cell).toLong(); val cx = Math.floor(lo / cell).toLong()
        val span = (r / 80).toInt() + 1
        for (y in cy - span..cy + span) for (x in cx - span..cx + span) {
            grid[(y shl 32) xor x]?.forEach { e ->
                val ax = (lon[ea[e]] - lo) * kx; val ay = (lat[ea[e]] - la) * 110540.0
                val bx = (lon[eb[e]] - lo) * kx; val by = (lat[eb[e]] - la) * 110540.0
                val dx = bx - ax; val dy = by - ay
                val l2 = dx * dx + dy * dy
                val t = if (l2 > 0) (-(ax * dx + ay * dy) / l2).coerceIn(0.0, 1.0) else 0.0
                val px = ax + t * dx; val py = ay + t * dy
                val d = sqrt(px * px + py * py)
                if (d <= r && (best == null || d < best!!.d)) {
                    best = Snap(e, t, lat[ea[e]] + (lat[eb[e]] - lat[ea[e]]) * t, lon[ea[e]] + (lon[eb[e]] - lon[ea[e]]) * t, d)
                }
            }
        }
        return best
    }

    private val g = FloatArray(lat.size) { Float.MAX_VALUE }
    private val prev = IntArray(lat.size) { -1 }
    private val touched = ArrayList<Int>()

    /** Chemin le plus court sur le réseau entre deux projections, ou null si trop long (> [limit] m). */
    fun between(s: Snap, t: Snap, limit: Double): List<Int>? {
        if (s.edge == t.edge) return emptyList()
        touched.forEach { g[it] = Float.MAX_VALUE; prev[it] = -1 }; touched.clear()
        val pq = PriorityQueue<Pair<Float, Int>>(compareBy<Pair<Float, Int>> { it.first })
        fun relax(i: Int, c: Float, from: Int) { if (c < g[i]) { if (g[i] == Float.MAX_VALUE) touched.add(i); g[i] = c; prev[i] = from; pq.add(c to i) } }
        val lenS = dist(ea[s.edge], eb[s.edge])
        relax(ea[s.edge], (lenS * s.t).toFloat(), -1); relax(eb[s.edge], (lenS * (1 - s.t)).toFloat(), -1)
        val lenT = dist(ea[t.edge], eb[t.edge])
        val ta = ea[t.edge]; val tb = eb[t.edge]
        while (pq.isNotEmpty()) {
            val (c, i) = pq.poll()!!
            if (c > g[i]) continue
            if (c > limit) return null
            if (i == ta || i == tb) {
                // a-t-on atteint les deux bouts ? on prend le meilleur total
                val ca = if (g[ta] < Float.MAX_VALUE) g[ta] + lenT * t.t else Double.MAX_VALUE
                val cb = if (g[tb] < Float.MAX_VALUE) g[tb] + lenT * (1 - t.t) else Double.MAX_VALUE
                val end = if (ca <= cb) ta else tb
                if (minOf(ca, cb) > limit) return null
                val path = ArrayList<Int>()
                var k = end
                while (k != -1) { path.add(k); k = prev[k] }
                return path.reversed()
            }
            for (e in adjStart[i] until adjStart[i + 1]) relax(adj[e], c + adjLen[e], i)
        }
        return null
    }
}

class MatchResult(val samples: List<HikeSample>, val matchedPct: Int, val before: Double, val after: Double)

object MapMatch {
    fun length(s: List<HikeSample>): Double { var d = 0.0; for (i in 1 until s.size) d += Geo.dist(s[i - 1].lat, s[i - 1].lon, s[i].lat, s[i].lon); return d }

    fun run(graph: PathGraph, raw: List<HikeSample>, tolerance: Double): MatchResult {
        val out = ArrayList<HikeSample>()
        var matched = 0
        var prevSnap: PathGraph.Snap? = null
        var prevS: HikeSample? = null
        for (s in raw) {
            val sn = graph.snap(s.lat, s.lon, tolerance)
            if (sn == null) {
                out.add(s); prevSnap = null; prevS = s; continue
            }
            matched++
            val ps = prevSnap; val pr = prevS
            if (ps != null && pr != null) {
                val straight = Geo.dist(ps.lat, ps.lon, sn.lat, sn.lon)
                val path = graph.between(ps, sn, straight * 2.5 + 60)
                if (path != null && path.isNotEmpty()) {
                    // points du chemin entre les deux, heure/altitude interpolées
                    var acc = 0.0; var lastLa = ps.lat; var lastLo = ps.lon
                    val total = path.fold(0.0 to (ps.lat to ps.lon)) { (d, p), k ->
                        (d + Geo.dist(p.first, p.second, graph.lat[k], graph.lon[k])) to (graph.lat[k] to graph.lon[k])
                    }.let { it.first + Geo.dist(it.second.first, it.second.second, sn.lat, sn.lon) }.coerceAtLeast(1.0)
                    for (k in path) {
                        acc += Geo.dist(lastLa, lastLo, graph.lat[k], graph.lon[k])
                        lastLa = graph.lat[k]; lastLo = graph.lon[k]
                        val f = (acc / total).coerceIn(0.0, 1.0)
                        val alt = if (pr.alt.isNaN() || s.alt.isNaN()) s.alt else pr.alt + (s.alt - pr.alt) * f
                        out.add(HikeSample(pr.t + ((s.t - pr.t) * f).toLong(), lastLa, lastLo, alt, pr.hr))
                    }
                }
            }
            out.add(HikeSample(s.t, sn.lat, sn.lon, s.alt, s.hr))
            prevSnap = sn; prevS = s
        }
        return MatchResult(out, if (raw.isEmpty()) 0 else matched * 100 / raw.size, length(raw), length(out))
    }

    fun toJson(list: List<HikeSample>) = JSONArray().apply {
        list.forEach { s ->
            put(JSONArray().apply {
                put(s.t); put(Math.round(s.lat * 1e6) / 1e6); put(Math.round(s.lon * 1e6) / 1e6)
                if (s.alt.isNaN()) put(JSONObject.NULL) else put(Math.round(s.alt * 10) / 10.0)
                put(s.hr)
            })
        }
    }
}

@Composable
fun FixScreen(hikeId: String, onDone: () -> Unit) {
    val ctx = LocalContext.current
    val hike = remember { HikeStore.all(ctx).firstOrNull { it.id == hikeId } }
    var graph by remember { mutableStateOf<PathGraph?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var tol by remember { mutableStateOf(20f) }
    var result by remember { mutableStateOf<MatchResult?>(null) }
    var mapRef by remember { mutableStateOf<MapView?>(null) }
    val ov = remember { RouteOverlay() }
    DisposableEffect(Unit) { onDispose { mapRef?.onDetach() } }
    if (hike == null) { onDone(); return }
    val raw = remember { hike.rawSamples ?: hike.samples }

    LaunchedEffect(Unit) {
        val b = Geo.bbox(raw.map { TP(it.lat, it.lon) }) ?: return@LaunchedEffect
        val json = RoutingGraph.build(Geo.expand(b, 300.0))
        if (json == null) error = "Impossible de charger les chemins (réseau ?)"
        else graph = withContext(Dispatchers.Default) { PathGraph(json) }
    }
    LaunchedEffect(graph, tol) {
        val g = graph ?: return@LaunchedEffect
        result = withContext(Dispatchers.Default) { MapMatch.run(g, raw, tol.toDouble()) }
    }

    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            AndroidView(
                modifier = Modifier.fillMaxSize().clipToBounds(),
                factory = { c ->
                    MapView(c).apply {
                        setTileSource(Layer.IGN.osmdroidSource())
                        setMultiTouchControls(true)
                        zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
                        isTilesScaledToDpi = true
                        overlays.add(ov)
                        val b = Geo.bbox(raw.map { TP(it.lat, it.lon) })
                        if (b != null) post { zoomToBoundingBox(BoundingBox(b.north, b.east, b.south, b.west), false, 80) }
                        mapRef = this
                    }
                },
                update = { mv ->
                    ov.reference = raw.map { TP(it.lat, it.lon) }
                    ov.points = result?.samples?.map { TP(it.lat, it.lon, it.alt) } ?: emptyList()
                    mv.invalidate()
                },
            )
            Row(Modifier.statusBarsPadding().padding(10.dp)) { RoundButton("←") { onDone() } }
            if (graph == null && error == null) {
                Surface(Modifier.align(Alignment.Center), shape = RoundedCornerShape(16.dp), color = Color.White, shadowElevation = 4.dp) {
                    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.width(24.dp).height(24.dp), strokeWidth = 3.dp)
                        Spacer(Modifier.width(10.dp)); Text("Chargement des chemins…")
                    }
                }
            }
        }
        Surface(shadowElevation = 12.dp, shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)) {
            Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp)) {
                Text("✨ Corriger la trace", style = MaterialTheme.typography.titleMedium)
                Text("Gris pointillé : trace GPS d'origine · couleur : trace recalée sur les chemins.", fontSize = 12.sp, color = Stone)
                error?.let { Text(it, color = Color(0xFFC92A2A)) }
                result?.let { r ->
                    Spacer(Modifier.height(6.dp))
                    Text("${r.matchedPct} % des points recalés · ${Geo.fmtKm(r.before)} → ${Geo.fmtKm(r.after)}", fontWeight = FontWeight.SemiBold)
                    if (r.matchedPct < 30) Text("Peu de chemins connus ici : correction limitée.", fontSize = 12.sp, color = Stone)
                }
                Spacer(Modifier.height(6.dp))
                Text("Distance de recalage max : ${tol.toInt()} m", fontSize = 13.sp)
                Slider(value = tol, onValueChange = { tol = it }, valueRange = 8f..45f)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onDone, modifier = Modifier.weight(1f)) { Text("Refuser") }
                    Button(
                        enabled = result != null,
                        onClick = {
                            val r = result ?: return@Button
                            HikeStore.update(hike) { o ->
                                if (!o.has("samplesRaw")) o.put("samplesRaw", o.getJSONArray("samples"))
                                o.put("samples", MapMatch.toJson(r.samples))
                                o.put("walked", r.after)
                                o.put("corrected", true)
                            }
                            android.widget.Toast.makeText(ctx, "Trace corrigée enregistrée", android.widget.Toast.LENGTH_SHORT).show()
                            onDone()
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text("Enregistrer") }
                }
                if (hike.corrected) TextButton(onClick = {
                    HikeStore.update(hike) { o ->
                        o.optJSONArray("samplesRaw")?.let { o.put("samples", it) }
                        o.remove("samplesRaw"); o.put("corrected", false)
                        o.put("walked", MapMatch.length(raw))
                    }
                    onDone()
                }) { Text("Revenir à la trace d'origine") }
            }
        }
    }
}
