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
import kotlinx.coroutines.ensureActive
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

    /** Les [max] arêtes les plus proches (une par arête), à moins de [r] mètres. */
    fun candidates(la: Double, lo: Double, r: Double, max: Int = 4): List<Snap> {
        val out = ArrayList<Snap>()
        val cy = Math.floor(la / cell).toLong(); val cx = Math.floor(lo / cell).toLong()
        val span = (r / 80).toInt() + 1
        val seen = HashSet<Int>()
        for (y in cy - span..cy + span) for (x in cx - span..cx + span) {
            grid[(y shl 32) xor x]?.forEach { e ->
                if (!seen.add(e)) return@forEach
                val ax = (lon[ea[e]] - lo) * kx; val ay = (lat[ea[e]] - la) * 110540.0
                val bx = (lon[eb[e]] - lo) * kx; val by = (lat[eb[e]] - la) * 110540.0
                val dx = bx - ax; val dy = by - ay
                val l2 = dx * dx + dy * dy
                val t = if (l2 > 0) (-(ax * dx + ay * dy) / l2).coerceIn(0.0, 1.0) else 0.0
                val px = ax + t * dx; val py = ay + t * dy
                val d = sqrt(px * px + py * py)
                if (d <= r) out.add(Snap(e, t, lat[ea[e]] + (lat[eb[e]] - lat[ea[e]]) * t, lon[ea[e]] + (lon[eb[e]] - lon[ea[e]]) * t, d))
            }
        }
        out.sortBy { it.d }
        return if (out.size > max) out.subList(0, max) else out
    }

    /** Longueur sur le réseau d'un chemin rendu par [between] (de s à t). */
    fun pathLength(s: Snap, path: List<Int>, t: Snap): Double {
        if (path.isEmpty()) return kotlin.math.abs(geoDist(s.lat, s.lon, t.lat, t.lon))
        var d = geoDist(s.lat, s.lon, lat[path[0]], lon[path[0]])
        for (k in 1 until path.size) d += dist(path[k - 1], path[k])
        return d + geoDist(lat[path.last()], lon[path.last()], t.lat, t.lon)
    }

    private fun geoDist(la1: Double, lo1: Double, la2: Double, lo2: Double): Double {
        val dx = (lo2 - lo1) * kx; val dy = (la2 - la1) * 110540.0
        return sqrt(dx * dx + dy * dy)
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
    /** Longueur réaliste : positions lissées et pas de 8 m (le tremblement du GPS n'est pas compté). */
    fun length(s: List<HikeSample>): Double {
        val n = s.size; if (n < 2) return 0.0
        val la = DoubleArray(n); val lo = DoubleArray(n)
        for (i in 0 until n) {
            var a = 0.0; var b = 0.0; var c = 0
            for (k in maxOf(0, i - 3)..minOf(n - 1, i + 3)) { a += s[k].lat; b += s[k].lon; c++ }
            la[i] = a / c; lo[i] = b / c
        }
        var anchor = 0; var d = 0.0
        for (i in 1 until n) { val x = Geo.dist(la[anchor], lo[anchor], la[i], lo[i]); if (x >= 8) { d += x; anchor = i } }
        return d + Geo.dist(la[anchor], lo[anchor], la[n - 1], lo[n - 1])
    }

    /**
     * Recalage façon « carte » : on ne garde qu'un point tous les ~12 m (positions lissées, le tremblement
     * du GPS disparaît), et pour chacun on choisit, parmi les chemins proches, celui qui prolonge le mieux
     * le précédent (proche ET sans détour) — sinon la trace sauterait d'un trottoir à l'autre.
     * [check] est appelé régulièrement : il lève une exception si le calcul est annulé.
     */
    fun run(graph: PathGraph, raw: List<HikeSample>, tolerance: Double, check: () -> Unit = {}): MatchResult {
        val n = raw.size
        if (n < 2) return MatchResult(raw, 0, length(raw), length(raw))
        // positions lissées
        val la = DoubleArray(n); val lo = DoubleArray(n)
        for (i in 0 until n) {
            var a = 0.0; var b = 0.0; var c = 0
            for (k in maxOf(0, i - 2)..minOf(n - 1, i + 2)) { a += raw[k].lat; b += raw[k].lon; c++ }
            la[i] = a / c; lo[i] = b / c
        }
        // points retenus : départ, puis tous les 12 m environ, et l'arrivée
        val keep = ArrayList<Int>().apply { add(0) }
        for (i in 1 until n - 1) if (Geo.dist(la[keep.last()], lo[keep.last()], la[i], lo[i]) >= 12) keep.add(i)
        keep.add(n - 1)

        val out = ArrayList<HikeSample>()
        var matched = 0
        var prevSnap: PathGraph.Snap? = null
        var prevS: HikeSample? = null
        for ((idx, i) in keep.withIndex()) {
            if (idx % 32 == 0) check()
            val s = raw[i]
            val cands = graph.candidates(la[i], lo[i], tolerance)
            if (cands.isEmpty()) {
                out.add(HikeSample(s.t, la[i], lo[i], s.alt, s.hr)); prevSnap = null; prevS = s; continue
            }
            val ps = prevSnap; val pr = prevS
            var best = cands[0]; var bestPath: List<Int>? = null
            if (ps != null) {
                var bestCost = Double.MAX_VALUE
                for (cd in cands) {
                    val straight = Geo.dist(ps.lat, ps.lon, cd.lat, cd.lon)
                    val path = graph.between(ps, cd, straight * 2.5 + 60) ?: continue
                    val along = graph.pathLength(ps, path, cd)
                    // distance au point GPS + pénalité de détour
                    val cost = cd.d + 1.5 * (along - straight).coerceAtLeast(0.0)
                    if (cost < bestCost) { bestCost = cost; best = cd; bestPath = path }
                }
            }
            matched++
            val path = bestPath
            if (ps != null && pr != null && path != null && path.isNotEmpty()) {
                val total = graph.pathLength(ps, path, best).coerceAtLeast(1.0)
                var acc = 0.0; var lastLa = ps.lat; var lastLo = ps.lon
                for (k in path) {
                    acc += Geo.dist(lastLa, lastLo, graph.lat[k], graph.lon[k])
                    lastLa = graph.lat[k]; lastLo = graph.lon[k]
                    val f = (acc / total).coerceIn(0.0, 1.0)
                    val alt = if (pr.alt.isNaN() || s.alt.isNaN()) s.alt else pr.alt + (s.alt - pr.alt) * f
                    out.add(HikeSample(pr.t + ((s.t - pr.t) * f).toLong(), lastLa, lastLo, alt, pr.hr))
                }
            }
            out.add(HikeSample(s.t, best.lat, best.lon, s.alt, s.hr))
            prevSnap = best; prevS = s
        }
        // le pouls et l'altitude de tous les points d'origine restent dans la trace d'origine (samplesRaw)
        return MatchResult(out, matched * 100 / keep.size, length(raw), length(out))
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

/** Chemins déjà téléchargés pour une rando : ouverture instantanée, même sans réseau. */
object GraphCache {
    private fun file(ctx: android.content.Context, id: String) = java.io.File(ctx.filesDir, "graphs").apply { mkdirs() }.resolve("${id.replace(Regex("[^A-Za-z0-9_-]"), "_")}.json")
    fun get(ctx: android.content.Context, id: String): String? = runCatching { file(ctx, id).takeIf { it.exists() }?.readText() }.getOrNull()
    fun put(ctx: android.content.Context, id: String, json: String) { runCatching { file(ctx, id).writeText(json) } }
    fun delete(ctx: android.content.Context, id: String) { file(ctx, id).delete() }
}

/** Au plus [max] points, pour l'affichage (le calcul garde tous les points). */
fun <T> thin(list: List<T>, max: Int): List<T> {
    if (list.size <= max) return list
    val step = list.size.toDouble() / max
    return List(max) { list[(it * step).toInt()] } + list.last()
}

@Composable
fun FixScreen(hikeId: String, onDone: () -> Unit) {
    val ctx = LocalContext.current
    var hike by remember { mutableStateOf<Hike?>(null) }
    var missing by remember { mutableStateOf(false) }
    LaunchedEffect(hikeId) {
        hike = withContext(Dispatchers.IO) { HikeStore.get(ctx, hikeId)?.also { it.samples; it.rawSamples } }
        if (hike == null) missing = true
    }
    LaunchedEffect(missing) { if (missing) onDone() }
    val h = hike
    if (h == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }
    FixContent(h, onDone)
}

@Composable
private fun FixContent(hike: Hike, onDone: () -> Unit) {
    val ctx = LocalContext.current
    val raw = remember { hike.rawSamples ?: hike.samples }
    val rawPts = remember { thin(raw.map { TP(it.lat, it.lon) }, 2500) }
    var graph by remember { mutableStateOf<PathGraph?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableStateOf(0) }
    var tolShown by remember { mutableStateOf(20f) }
    var tol by remember { mutableStateOf(20f) }
    var result by remember { mutableStateOf<MatchResult?>(null) }
    var resultPts by remember { mutableStateOf<List<TP>>(emptyList()) }
    var computing by remember { mutableStateOf(false) }
    var mapRef by remember { mutableStateOf<MapView?>(null) }
    val ov = remember { RouteOverlay() }
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            when (e) {
                androidx.lifecycle.Lifecycle.Event.ON_RESUME -> mapRef?.onResume()
                androidx.lifecycle.Lifecycle.Event.ON_PAUSE -> mapRef?.onPause()
                else -> {}
            }
        }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs); mapRef?.onDetach() }
    }

    LaunchedEffect(attempt) {
        error = null
        val json = GraphCache.get(ctx, hike.id) ?: RoutingGraph.corridor(raw.map { TP(it.lat, it.lon) })?.also { GraphCache.put(ctx, hike.id, it) }
        if (json == null) { error = "Impossible de charger les chemins : ${Http.lastError ?: "pas de réseau"}."; return@LaunchedEffect }
        graph = withContext(Dispatchers.Default) { runCatching { PathGraph(json) }.getOrNull() }
        if (graph == null) { GraphCache.delete(ctx, hike.id); error = "Chemins illisibles : réessaie." }
    }
    // un seul calcul à la fois : le précédent est annulé si tu bouges le curseur
    LaunchedEffect(graph, tol) {
        val g = graph ?: return@LaunchedEffect
        computing = true
        val job = coroutineContext[kotlinx.coroutines.Job]
        val r = withContext(Dispatchers.Default) {
            val m = MapMatch.run(g, raw, tol.toDouble()) { job?.ensureActive() }
            m to thin(m.samples.map { TP(it.lat, it.lon, it.alt) }, 2500)
        }
        result = r.first; resultPts = r.second; computing = false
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
                        val b = Geo.bbox(rawPts)
                        if (b != null) post { zoomToBoundingBox(BoundingBox(b.north, b.east, b.south, b.west), false, 80) }
                        mapRef = this
                    }
                },
                update = { mv ->
                    if (ov.reference !== rawPts || ov.points !== resultPts) {
                        ov.reference = rawPts; ov.points = resultPts; mv.invalidate()
                    }
                },
            )
            Row(Modifier.statusBarsPadding().padding(10.dp)) { RoundButton("←") { onDone() } }
            if ((graph == null && error == null) || computing) {
                Surface(Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 12.dp), shape = RoundedCornerShape(50), color = Color.White, shadowElevation = 4.dp) {
                    Row(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.width(18.dp).height(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp)); Text(if (graph == null) "Chargement des chemins…" else "Recalage…", fontSize = 14.sp)
                    }
                }
            }
        }
        Surface(shadowElevation = 12.dp, shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)) {
            Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp)) {
                Text("Corriger la trace", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text("Pointillé gris : trace GPS · couleur : trace recalée sur les chemins", fontSize = 12.sp, color = Stone)
                error?.let { e ->
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(e, color = Color(0xFFC92A2A), fontSize = 14.sp, modifier = Modifier.weight(1f))
                        TextButton(onClick = { attempt++ }) { Text("Réessayer") }
                    }
                }
                result?.let { r ->
                    Spacer(Modifier.height(8.dp))
                    Text("${r.matchedPct} % des points recalés · ${Geo.fmtKm(r.before)} → ${Geo.fmtKm(r.after)}", fontWeight = FontWeight.SemiBold)
                    if (r.matchedPct < 30) Text("Peu de chemins connus ici : correction limitée.", fontSize = 12.sp, color = Stone)
                }
                Spacer(Modifier.height(8.dp))
                Text("Écart maximal corrigé : ${tolShown.toInt()} m", fontSize = 13.sp)
                Slider(
                    value = tolShown, onValueChange = { tolShown = it }, onValueChangeFinished = { tol = tolShown },
                    valueRange = 8f..45f, enabled = graph != null,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onDone, modifier = Modifier.weight(1f)) { Text("Annuler") }
                    Button(
                        enabled = result != null && !computing,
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
                }, modifier = Modifier.align(Alignment.CenterHorizontally)) { Text("Revenir à la trace d'origine") }
            }
        }
    }
}
