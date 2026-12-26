package fr.cedric.rando

import android.content.Intent
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Point
import android.widget.Toast
import androidx.compose.foundation.Canvas as ComposeCanvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Overlay
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** Tout ce qu'on calcule d'une rando enregistrée, à partir des points de la montre. */
class HikeAnalysis(
    val dist: DoubleArray,      // m depuis le départ
    val time: LongArray,        // ms depuis le départ
    val alt: DoubleArray,       // m (lissée), NaN si inconnue
    val speed: DoubleArray,     // km/h (lissée sur 30 s)
    val hr: IntArray,           // bpm, 0 si inconnu
    val lat: DoubleArray, val lon: DoubleArray,
    val total: Double, val elapsed: Long, val moving: Long,
    val avgSpeed: Double, val maxSpeed: Double,
    val up: Double, val down: Double, val altMin: Double, val altMax: Double,
    val avgHr: Int, val maxHr: Int,
    val splits: List<Split>, val zones: LongArray, val hrMaxRef: Int,
) {
    class Split(val km: Int, val partial: Double, val ms: Long, val up: Double, val down: Double, val hr: Int)
    val hasHr get() = maxHr > 0
    val hasAlt get() = !altMax.isNaN()

    companion object {
        fun of(h: Hike, age: Int): HikeAnalysis? {
            val s = h.samples.sortedBy { it.t }
            if (s.size < 2) return null
            val n = s.size
            val dist = DoubleArray(n); val time = LongArray(n)
            for (i in 1 until n) time[i] = s[i].t - s[0].t
            // Le GPS « tremble » de quelques mètres à chaque point : additionner ces écarts gonfle
            // la distance (et la vitesse). On lisse les positions puis on n'avance que par pas de 8 m.
            val sl = DoubleArray(n); val so = DoubleArray(n)
            for (i in 0 until n) {
                var a = 0.0; var b = 0.0; var c = 0
                for (k in maxOf(0, i - 3)..minOf(n - 1, i + 3)) { a += s[k].lat; b += s[k].lon; c++ }
                sl[i] = a / c; so[i] = b / c
            }
            var anchor = 0; var acc = 0.0
            for (i in 1 until n) {
                val d = Geo.dist(sl[anchor], so[anchor], sl[i], so[i])
                if (d >= 8) { acc += d; anchor = i }
                dist[i] = acc
            }
            // la montre mesure elle-même la distance (filtrée) : c'est la référence
            if (h.walked > 0 && acc > 0) { val f = h.walked / acc; for (i in 0 until n) dist[i] *= f }
            // altitude lissée (moyenne glissante sur 5 points) pour ne pas compter le bruit
            val rawAlt = DoubleArray(n) { s[it].alt }
            val alt = DoubleArray(n) { i ->
                var sum = 0.0; var c = 0
                for (k in maxOf(0, i - 2)..minOf(n - 1, i + 2)) if (!rawAlt[k].isNaN()) { sum += rawAlt[k]; c++ }
                if (c == 0) Double.NaN else sum / c
            }
            // vitesse sur 30 s glissantes
            val speed = DoubleArray(n)
            var j = 0
            for (i in 0 until n) {
                while (j < i && time[i] - time[j + 1] >= 30_000) j++
                val dt = (time[i] - time[j]) / 1000.0
                speed[i] = if (dt >= 10) (dist[i] - dist[j]) / dt * 3.6 else if (i > 0) speed[i - 1] else 0.0
            }
            val hr = IntArray(n) { s[it].hr }
            val total = dist[n - 1]
            val elapsed = time[n - 1]
            var moving = 0L
            for (i in 1 until n) { val dt = time[i] - time[i - 1]; if (dt in 1..120_000 && speed[i] >= 1.0) moving += dt }
            if (h.movingMs > 0) moving = h.movingMs
            // vitesse max sur 60 s (les pics de GPS sur 1 s ne veulent rien dire)
            var maxSpeed = 0.0; j = 0
            for (i in 0 until n) {
                while (j < i && time[i] - time[j + 1] >= 60_000) j++
                val dt = (time[i] - time[j]) / 1000.0
                if (dt >= 50) maxSpeed = maxOf(maxSpeed, (dist[i] - dist[j]) / dt * 3.6)
            }
            if (maxSpeed == 0.0) maxSpeed = speed.maxOrNull() ?: 0.0
            var up = 0.0; var down = 0.0; var ref = Double.NaN
            for (a in alt) if (!a.isNaN()) {
                if (ref.isNaN()) ref = a
                else if (a - ref >= 3) { up += a - ref; ref = a } else if (ref - a >= 3) { down += ref - a; ref = a }
            }
            if (h.ascent > 0) up = h.ascent
            if (h.descent > 0) down = h.descent
            val known = alt.filter { !it.isNaN() }
            val hrs = hr.filter { it > 0 }
            val avgHr = if (h.avgBpm > 0) h.avgBpm else if (hrs.isEmpty()) 0 else hrs.average().roundToInt()
            val maxHr = if (h.maxBpm > 0) h.maxBpm else hrs.maxOrNull() ?: 0
            // kilomètre par kilomètre
            val splits = ArrayList<Split>()
            var k0 = 0
            var km = 1
            fun close(k1: Int, partial: Double) {
                var u = 0.0; var d = 0.0; var r = Double.NaN
                // même seuil de 3 m que pour le total (sinon le bruit d'altitude s'additionne)
                for (k in k0..k1) { val a = alt[k]; if (a.isNaN()) continue; if (r.isNaN()) r = a else if (a - r >= 3) { u += a - r; r = a } else if (r - a >= 3) { d += r - a; r = a } }
                val hh = (k0..k1).map { hr[it] }.filter { it > 0 }
                splits.add(Split(km, partial, time[k1] - time[k0], u, d, if (hh.isEmpty()) 0 else hh.average().roundToInt()))
            }
            for (i in 1 until n) if (dist[i] >= km * 1000.0) { close(i, 1000.0); k0 = i; km++ }
            if (n - 1 > k0 && total - (km - 1) * 1000.0 >= 150) close(n - 1, total - (km - 1) * 1000.0)
            // zones cardiaques (FC max théorique 220 − âge)
            val hrMaxRef = (220 - age).coerceIn(150, 210)
            val zones = LongArray(5)
            for (i in 1 until n) {
                val b = hr[i]; val dt = time[i] - time[i - 1]
                if (b <= 0 || dt !in 1..120_000) continue
                val p = b.toDouble() / hrMaxRef
                zones[when { p < 0.6 -> 0; p < 0.7 -> 1; p < 0.8 -> 2; p < 0.9 -> 3; else -> 4 }] += dt
            }
            return HikeAnalysis(
                dist, time, alt, speed, hr, DoubleArray(n) { s[it].lat }, DoubleArray(n) { s[it].lon },
                total, elapsed, moving, if (moving > 0) total / (moving / 1000.0) * 3.6 else 0.0, maxSpeed,
                up, down, known.minOrNull() ?: Double.NaN, known.maxOrNull() ?: Double.NaN, avgHr, maxHr, splits, zones, hrMaxRef,
            )
        }
    }

    /** Index du point le plus proche d'une distance donnée. */
    fun indexAt(d: Double): Int {
        var lo = 0; var hi = dist.size - 1
        while (lo < hi) { val m = (lo + hi) / 2; if (dist[m] < d) lo = m + 1 else hi = m }
        return lo
    }
}

enum class TrackMetric(val label: String) { ALT("Altitude"), SPEED("Vitesse"), HR("Pouls") }

private val Teal = Color(0xFF0C8599)
private val HrRed = Color(0xFFE03131)

fun fmtPace(kmh: Double): String {
    if (kmh < 0.5) return "–"
    val minPerKm = 60.0 / kmh
    val m = minPerKm.toInt(); val sec = ((minPerKm - m) * 60).roundToInt()
    return if (sec == 60) "${m + 1}:00" else "$m:${sec.toString().padStart(2, '0')}"
}

fun fmtKmh(v: Double) = String.format(Locale.FRANCE, "%.1f km/h", v)

/** Tracé coloré selon l'altitude, la vitesse ou le pouls, et le point sous le doigt. */
class ColoredTrackOverlay : Overlay() {
    var lat = DoubleArray(0); var lon = DoubleArray(0); var values = DoubleArray(0)
    var lowColor = 0; var midColor = 0; var highColor = 0
    var cursor: Int? = null
    private var min = 0.0; private var max = 1.0
    private val casing = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 16f; color = 0xFFFFFFFF.toInt(); strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val seg = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 10f; strokeCap = Paint.Cap.ROUND }
    private val dotFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF1F3F27.toInt() }
    private val dotRing = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt(); style = Paint.Style.STROKE; strokeWidth = 6f }
    private val start = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2F9E44.toInt() }
    private val end = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF222222.toInt() }

    fun set(la: DoubleArray, lo: DoubleArray, v: DoubleArray, colors: Triple<Int, Int, Int>) {
        lat = la; lon = lo; values = v
        lowColor = colors.first; midColor = colors.second; highColor = colors.third
        val ok = v.filter { !it.isNaN() && it > 0 }.sorted()
        // 5e et 95e centiles : quelques points aberrants ne doivent pas écraser l'échelle
        min = ok.getOrNull(ok.size / 20) ?: 0.0
        max = ok.getOrNull(ok.size - 1 - ok.size / 20) ?: 1.0
        if (max - min < 1e-6) max = min + 1
    }

    private fun mix(a: Int, b: Int, f: Float): Int {
        fun ch(x: Int, s: Int) = (x shr s) and 0xFF
        fun m(s: Int) = (ch(a, s) + (ch(b, s) - ch(a, s)) * f).roundToInt()
        return (0xFF shl 24) or (m(16) shl 16) or (m(8) shl 8) or m(0)
    }

    private fun colorOf(v: Double): Int {
        if (v.isNaN() || v <= 0) return 0xFF9AA09A.toInt()
        val f = ((v - min) / (max - min)).toFloat().coerceIn(0f, 1f)
        return if (f < 0.5f) mix(lowColor, midColor, f * 2) else mix(midColor, highColor, (f - 0.5f) * 2)
    }

    override fun draw(c: Canvas, mapView: MapView, shadow: Boolean) {
        if (shadow || lat.size < 2) return
        val pj = mapView.projection; val p = Point()
        val xs = FloatArray(lat.size); val ys = FloatArray(lat.size)
        for (i in lat.indices) { pj.toPixels(GeoPoint(lat[i], lon[i]), p); xs[i] = p.x.toFloat(); ys[i] = p.y.toFloat() }
        val path = android.graphics.Path().apply { moveTo(xs[0], ys[0]); for (i in 1 until xs.size) lineTo(xs[i], ys[i]) }
        c.drawPath(path, casing)
        for (i in 1 until xs.size) { seg.color = colorOf(values[i]); c.drawLine(xs[i - 1], ys[i - 1], xs[i], ys[i], seg) }
        c.drawCircle(xs[0], ys[0], 12f, start); c.drawCircle(xs[0], ys[0], 12f, dotRing)
        c.drawCircle(xs.last(), ys.last(), 12f, end); c.drawCircle(xs.last(), ys.last(), 12f, dotRing)
        cursor?.let { i -> if (i in xs.indices) { c.drawCircle(xs[i], ys[i], 16f, dotFill); c.drawCircle(xs[i], ys[i], 16f, dotRing) } }
    }
}

@Composable
fun HikeDetailScreen(hikeId: String, onBack: () -> Unit, onOpenRoute: (Route) -> Unit, onFix: (String) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val version by HikeStore.version.collectAsState()
    var hike by remember { mutableStateOf<Hike?>(null) }
    var data by remember { mutableStateOf<HikeAnalysis?>(null) }
    var loaded by remember { mutableStateOf(false) }
    LaunchedEffect(hikeId, version) {
        val r = withContext(Dispatchers.Default) {
            val h = HikeStore.get(ctx, hikeId)
            h to h?.let { HikeAnalysis.of(it, UserProfile.json(ctx).optInt("a", 40)) }
        }
        hike = r.first; data = r.second; loaded = true
    }
    val h = hike
    if (h == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (!loaded) CircularProgressIndicator() else Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Rando introuvable"); TextButton(onClick = onBack) { Text("Retour") }
            }
        }
        return
    }
    val a = data
    var metric by remember { mutableStateOf(TrackMetric.ALT) }
    var cursor by remember { mutableStateOf<Int?>(null) }
    var menu by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var fixingAlt by remember { mutableStateOf(false) }
    val ov = remember { ColoredTrackOverlay() }
    var mapRef by remember { mutableStateOf<MapView?>(null) }
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) mapRef?.onResume()
            if (e == androidx.lifecycle.Lifecycle.Event.ON_PAUSE) mapRef?.onPause()
        }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs); mapRef?.onDetach() }
    }
    // tracé allégé pour la carte (le calcul garde tout)
    val thinIdx = remember(a) { a?.let { an -> val n = an.lat.size; val step = maxOf(1, n / 1500); (0 until n step step).toList() + (n - 1) } ?: emptyList() }
    LaunchedEffect(a, metric) {
        val an = a ?: return@LaunchedEffect
        val v = when (metric) {
            TrackMetric.ALT -> an.alt; TrackMetric.SPEED -> an.speed; TrackMetric.HR -> DoubleArray(an.hr.size) { an.hr[it].toDouble() }
        }
        val colors = when (metric) {
            TrackMetric.ALT -> Triple(0xFF1C7ED6.toInt(), 0xFF7048E8.toInt(), 0xFFE0218A.toInt())
            TrackMetric.SPEED -> Triple(0xFFE03131.toInt(), 0xFFF59F00.toInt(), 0xFF2F9E44.toInt())
            TrackMetric.HR -> Triple(0xFF2F9E44.toInt(), 0xFFF59F00.toInt(), 0xFFE03131.toInt())
        }
        ov.set(DoubleArray(thinIdx.size) { an.lat[thinIdx[it]] }, DoubleArray(thinIdx.size) { an.lon[thinIdx[it]] },
            DoubleArray(thinIdx.size) { v[thinIdx[it]] }, colors)
        mapRef?.invalidate()
    }
    LaunchedEffect(cursor) {
        ov.cursor = cursor?.let { c -> thinIdx.binarySearch(c).let { if (it >= 0) it else (-it - 1).coerceAtMost(thinIdx.size - 1) } }
        mapRef?.invalidate()
    }

    fun shareGpx() {
        val safe = h.name.replace(Regex("[^A-Za-z0-9À-ÿ _-]"), "_").take(40)
        val f = File(ctx.cacheDir, "$safe ${SimpleDateFormat("yyyy-MM-dd", Locale.FRANCE).format(Date(h.start))}.gpx")
        f.writeText(HikeStore.gpx(h))
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
        ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "application/gpx+xml"; putExtra(Intent.EXTRA_STREAM, uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }, "Exporter le GPX"))
    }

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        // ---- carte (fixe) ----
        Box(Modifier.fillMaxWidth().height(260.dp)) {
            AndroidView(
                modifier = Modifier.fillMaxSize().clipToBounds(),
                factory = { c ->
                    MapView(c).apply {
                        setTileSource(Layer.IGN.osmdroidSource())
                        setMultiTouchControls(true)
                        zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
                        isTilesScaledToDpi = true
                        overlays.add(ov)
                        mapRef = this
                    }
                },
            )
            LaunchedEffect(a, mapRef) {
                val an = a ?: return@LaunchedEffect; val mv = mapRef ?: return@LaunchedEffect
                val b = Geo.bbox(thinIdx.map { TP(an.lat[it], an.lon[it]) }) ?: return@LaunchedEffect
                mv.post { mv.zoomToBoundingBox(BoundingBox(b.north, b.east, b.south, b.west), false, 70) }
            }
            Row(Modifier.statusBarsPadding().padding(10.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                RoundButton("←") { onBack() }
                Spacer(Modifier.weight(1f))
                Box {
                    RoundButton("⋯") { menu = true }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text("Renommer") }, onClick = { menu = false; renaming = true })
                        DropdownMenuItem(text = { Text("Voir comme itinéraire") }, onClick = { menu = false; onOpenRoute(h.toRoute()) })
                        DropdownMenuItem(text = { Text(if (h.altFixed) "Recaler l'altitude ✓" else "Recaler l'altitude (IGN)") }, onClick = {
                            menu = false
                            if (fixingAlt) return@DropdownMenuItem
                            fixingAlt = true
                            scope.launch {
                                val ok = withContext(Dispatchers.IO) {
                                    runCatching {
                                        val o = org.json.JSONObject(h.file.readText())
                                        if (AltFix.apply(o)) { h.file.writeText(o.toString()); true } else false
                                    }.getOrDefault(false)
                                }
                                fixingAlt = false
                                if (ok) HikeStore.version.value++
                                Toast.makeText(ctx, if (ok) "Altitude recalée sur le relief ✓" else "Relief introuvable : vérifie le réseau", Toast.LENGTH_LONG).show()
                            }
                        })
                        DropdownMenuItem(text = { Text(if (h.corrected) "Corriger la trace (déjà corrigée)" else "Corriger la trace") }, onClick = { menu = false; onFix(h.id) })
                        DropdownMenuItem(text = { Text(if (h.exported) "Renvoyer vers Samsung Health" else "Envoyer vers Samsung Health") }, onClick = {
                            menu = false
                            scope.launch {
                                val msg = runCatching { withContext(Dispatchers.IO) { HealthExport.export(ctx, h) }; "Envoyée vers Samsung Health ✓" }
                                    .getOrElse { "Échec : ${it.message}" }
                                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
                            }
                        })
                        DropdownMenuItem(text = { Text("Exporter le GPX") }, onClick = { menu = false; shareGpx() })
                        HorizontalDivider()
                        DropdownMenuItem(text = { Text("Supprimer", color = Color(0xFFC92A2A)) }, onClick = { menu = false; confirmDelete = true })
                    }
                }
            }
            if (a != null) Row(Modifier.align(Alignment.BottomStart).padding(10.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TrackMetric.entries.filter { it != TrackMetric.HR || a.hasHr }.filter { it != TrackMetric.ALT || a.hasAlt }.forEach { m ->
                    FilterChip(
                        selected = metric == m, onClick = { metric = m }, label = { Text(m.label, fontSize = 13.sp) },
                        colors = FilterChipDefaults.filterChipColors(containerColor = Color.White.copy(alpha = 0.92f), selectedContainerColor = Forest, selectedLabelColor = Color.White),
                    )
                }
            }
        }
        // ---- contenu ----
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).navigationBarsPadding().padding(horizontal = 16.dp)) {
            Spacer(Modifier.height(14.dp))
            Text(h.name, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (fixingAlt) Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 4.dp)) {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp); Spacer(Modifier.width(6.dp))
                Text("Recalage de l'altitude sur le relief…", fontSize = 13.sp, color = Stone)
            }
            val df = remember { SimpleDateFormat("EEEE d MMMM yyyy · HH:mm", Locale.FRANCE) }
            Text(df.format(Date(h.start)).replaceFirstChar { it.uppercase() } + statusLine(h), fontSize = 13.sp, color = Stone)
            if (a == null) {
                Spacer(Modifier.height(16.dp)); Text("Pas assez de points GPS pour analyser cette rando.", color = Stone)
                return@Column
            }
            Spacer(Modifier.height(14.dp))
            // chiffres clés
            MetricGrid(listOf(
                "Distance" to Geo.fmtKm(a.total),
                "Durée" to fmtDuration(a.elapsed),
                "En marche" to fmtDuration(a.moving),
                "Vitesse moy." to fmtKmh(a.avgSpeed),
                "Vitesse max" to fmtKmh(a.maxSpeed),
                "Allure moy." to "${fmtPace(a.avgSpeed)} /km",
                "D+" to "${a.up.roundToInt()} m",
                "D−" to "${a.down.roundToInt()} m",
                "Alt. max" to if (a.hasAlt) "${a.altMax.roundToInt()} m" else "–",
            ) + if (a.hasHr || h.kcal > 0) listOf(
                "Pouls moy." to if (a.avgHr > 0) "${a.avgHr} bpm" else "–",
                "Pouls max" to if (a.maxHr > 0) "${a.maxHr} bpm" else "–",
                "Calories" to if (h.kcal > 0) "${h.kcal} kcal" else "–",
            ) else emptyList())

            // courbes synchronisées
            Spacer(Modifier.height(18.dp))
            SectionTitle("COURBES")
            val c = cursor
            Text(
                if (c == null) "Glisse le doigt sur une courbe : le point se déplace sur la carte."
                else buildString {
                    append(Geo.fmtKm(a.dist[c])); append(" · "); append(fmtDuration(a.time[c]))
                    if (!a.alt[c].isNaN()) append(" · ${a.alt[c].roundToInt()} m")
                    append(" · ${fmtKmh(a.speed[c])}")
                    if (a.hr[c] > 0) append(" · ${a.hr[c]} bpm")
                },
                fontSize = 13.sp, fontWeight = if (c == null) FontWeight.Normal else FontWeight.SemiBold, color = if (c == null) Stone else ForestDark,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(6.dp))
            val onCursor: (Int?) -> Unit = { cursor = it }
            if (a.hasAlt) ChartCard("Altitude", "m", a, a.alt, UpColor, cursor, onCursor)
            ChartCard("Vitesse", "km/h", a, a.speed, Teal, cursor, onCursor)
            if (a.hasHr) ChartCard("Pouls", "bpm", a, DoubleArray(a.hr.size) { if (a.hr[it] > 0) a.hr[it].toDouble() else Double.NaN }, HrRed, cursor, onCursor)

            // kilomètre par kilomètre
            if (a.splits.isNotEmpty()) {
                Spacer(Modifier.height(14.dp))
                SectionTitle("KILOMÈTRE PAR KILOMÈTRE")
                SplitsTable(a)
            }
            // zones cardiaques
            if (a.hasHr && a.zones.sum() > 0) {
                Spacer(Modifier.height(14.dp))
                SectionTitle("ZONES CARDIAQUES")
                Zones(a)
            }
            if (h.marks.isNotEmpty()) {
                Spacer(Modifier.height(14.dp))
                SectionTitle("POINTS MARQUÉS")
                h.marks.forEach { m -> Text("📍 ${m.name}", fontSize = 14.sp, modifier = Modifier.padding(vertical = 3.dp)) }
            }
            Spacer(Modifier.height(24.dp))
        }
    }

    if (renaming) {
        var tmp by remember { mutableStateOf(h.name) }
        AlertDialog(
            onDismissRequest = { renaming = false },
            title = { Text("Renommer la rando") },
            text = { androidx.compose.material3.OutlinedTextField(value = tmp, onValueChange = { tmp = it }, singleLine = true) },
            confirmButton = {
                TextButton(onClick = {
                    val n = tmp.trim()
                    renaming = false
                    if (n.isNotBlank() && n != h.name) {
                        HikeStore.update(h) { o -> o.put("name", n); o.put("autoName", false) }
                        // le nouveau nom suit sur la montre
                        scope.launch(Dispatchers.IO) { HikeImport.sendName(ctx, h.id, n) }
                    }
                }) { Text("OK") }
            },
            dismissButton = { TextButton(onClick = { renaming = false }) { Text("Annuler") } },
        )
    }

    if (confirmDelete) AlertDialog(
        onDismissRequest = { confirmDelete = false },
        title = { Text("Supprimer cette rando ?") },
        text = { Text("${h.name}\nElle reste dans Samsung Health si elle y a été envoyée.") },
        confirmButton = { TextButton(onClick = { confirmDelete = false; HikeStore.delete(ctx, h); onBack() }) { Text("Supprimer", color = Color(0xFFC92A2A)) } },
        dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Annuler") } },
    )
}

private fun statusLine(h: Hike) = buildString {
    if (h.altFixed) append(" · altitude IGN")
    if (h.corrected) append(" · trace corrigée")
    if (h.exported) append(" · Samsung Health ✓")
}

@Composable
private fun MetricGrid(items: List<Pair<String, String>>) {
    Surface(color = Color.White, shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.padding(vertical = 6.dp)) {
            items.chunked(3).forEachIndexed { r, row ->
                if (r > 0) HorizontalDivider(Modifier.padding(horizontal = 12.dp), color = MaterialTheme.colorScheme.surfaceVariant)
                Row(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                    row.forEach { (k, v) ->
                        Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                            Text(k, fontSize = 12.sp, color = Stone, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(v, fontSize = 17.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

/** Courbe en fonction de la distance ; le doigt la parcourt et pilote le point sur la carte. */
@Composable
private fun ChartCard(title: String, unit: String, a: HikeAnalysis, values: DoubleArray, color: Color, cursor: Int?, onCursor: (Int?) -> Unit) {
    val ok = remember(values) { values.filter { !it.isNaN() } }
    if (ok.size < 2) return
    val lo = remember(values) { ok.minOrNull()!! }
    val hi = remember(values) { ok.maxOrNull()!!.let { if (it - lo < 1) lo + 1 else it } }
    Surface(color = Color.White, shape = RoundedCornerShape(16.dp), modifier = Modifier.padding(vertical = 4.dp)) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(color))
                Spacer(Modifier.width(6.dp))
                Text(title, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                Text("${lo.roundToInt()} – ${hi.roundToInt()} $unit", fontSize = 12.sp, color = Stone)
            }
            Spacer(Modifier.height(6.dp))
            val total = a.total.coerceAtLeast(1.0)
            ComposeCanvas(
                Modifier.fillMaxWidth().height(96.dp)
                    .pointerInput(a) {
                        fun pick(x: Float) = onCursor(a.indexAt((x / size.width).coerceIn(0f, 1f) * total))
                        detectHorizontalDragGestures(onDragStart = { pick(it.x) }, onDragEnd = {}) { ch, _ -> pick(ch.position.x) }
                    }
                    .pointerInput(a) { detectTapGestures { o -> onCursor(a.indexAt((o.x / size.width).coerceIn(0f, 1f) * total)) } },
            ) {
                val w = size.width; val hh = size.height
                val step = maxOf(1, values.size / 500)
                val line = Path(); val area = Path()
                var started = false; var firstX = 0f; var lastX = 0f
                var i = 0
                while (i < values.size) {
                    val v = values[i]
                    if (!v.isNaN()) {
                        val x = (a.dist[i] / total * w).toFloat()
                        val y = (hh - (v - lo) / (hi - lo) * (hh - 4) - 2).toFloat()
                        if (!started) { line.moveTo(x, y); area.moveTo(x, hh); area.lineTo(x, y); started = true; firstX = x } else { line.lineTo(x, y); area.lineTo(x, y) }
                        lastX = x
                    }
                    i += step
                }
                area.lineTo(lastX, hh); area.lineTo(firstX, hh); area.close()
                drawPath(area, color.copy(alpha = 0.14f))
                drawPath(line, color, style = Stroke(width = 2.dp.toPx()))
                cursor?.let { c ->
                    val x = (a.dist[c] / total * w).toFloat()
                    drawLine(ForestDark, Offset(x, 0f), Offset(x, hh), strokeWidth = 1.5.dp.toPx())
                    val v = values[c]
                    if (!v.isNaN()) drawCircle(color, 4.dp.toPx(), Offset(x, (hh - (v - lo) / (hi - lo) * (hh - 4) - 2).toFloat()))
                }
            }
            Row {
                Text("0", fontSize = 11.sp, color = Stone)
                Spacer(Modifier.weight(1f))
                Text(Geo.fmtKm(a.total), fontSize = 11.sp, color = Stone)
            }
        }
    }
}

@Composable
private fun SplitsTable(a: HikeAnalysis) {
    val best = a.splits.filter { it.partial >= 999 }.minOfOrNull { it.ms }
    Surface(color = Color.White, shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(Modifier.padding(vertical = 4.dp)) {
                listOf("Km" to 0.7f, "Temps" to 1.1f, "Allure" to 1f, "D+" to 0.9f, "D−" to 0.9f).forEach { (t, w) ->
                    Text(t, fontSize = 12.sp, color = Stone, modifier = Modifier.weight(w))
                }
                if (a.hasHr) Text("♥", fontSize = 12.sp, color = Stone, modifier = Modifier.weight(0.7f))
            }
            a.splits.forEach { s ->
                HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
                val kmh = if (s.ms > 0) s.partial / (s.ms / 1000.0) * 3.6 else 0.0
                val fast = s.ms == best && a.splits.size > 2
                Row(Modifier.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (s.partial >= 999) "${s.km}" else String.format(Locale.FRANCE, "%.1f", s.km - 1 + s.partial / 1000), fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(0.7f))
                    Text(fmtDuration(s.ms), fontSize = 14.sp, fontWeight = if (fast) FontWeight.Bold else FontWeight.Normal, color = if (fast) Forest else Color.Unspecified, modifier = Modifier.weight(1.1f))
                    Text(fmtPace(kmh), fontSize = 14.sp, modifier = Modifier.weight(1f))
                    Text("${s.up.roundToInt()}", fontSize = 14.sp, color = UpColor, modifier = Modifier.weight(0.9f))
                    Text("${s.down.roundToInt()}", fontSize = 14.sp, color = DownColor, modifier = Modifier.weight(0.9f))
                    if (a.hasHr) Text(if (s.hr > 0) "${s.hr}" else "–", fontSize = 14.sp, modifier = Modifier.weight(0.7f))
                }
            }
        }
    }
}

@Composable
private fun Zones(a: HikeAnalysis) {
    val names = listOf("Récupération", "Endurance", "Aérobie", "Seuil", "Maximum")
    val pct = listOf("< 60 %", "60–70 %", "70–80 %", "80–90 %", "> 90 %")
    val colors = listOf(Color(0xFF868E96), Color(0xFF1C7ED6), Color(0xFF2F9E44), Color(0xFFF59F00), Color(0xFFE03131))
    val total = a.zones.sum().coerceAtLeast(1)
    Surface(color = Color.White, shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.padding(12.dp)) {
            for (z in 4 downTo 0) {
                val f = a.zones[z].toFloat() / total
                Row(Modifier.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.width(112.dp)) {
                        Text("Z${z + 1} · ${names[z]}", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(pct[z], fontSize = 11.sp, color = Stone)
                    }
                    Box(Modifier.weight(1f).height(14.dp).clip(RoundedCornerShape(7.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
                        if (f > 0) Box(Modifier.fillMaxWidth(f.coerceAtLeast(0.02f)).fillMaxHeight().clip(RoundedCornerShape(7.dp)).background(colors[z]))
                    }
                    Text(fmtDuration(a.zones[z]), fontSize = 13.sp, modifier = Modifier.width(64.dp).padding(start = 8.dp), maxLines = 1)
                }
            }
            Text("Base : fréquence max estimée ${a.hrMaxRef} bpm (220 − âge du profil)", fontSize = 11.sp, color = Stone, modifier = Modifier.padding(top = 4.dp))
        }
    }
}
