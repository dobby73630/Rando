package fr.cedric.rando

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.net.Uri
import android.util.LruCache
import android.view.MotionEvent
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Overlay
import java.net.URLEncoder
import java.util.Locale

/** Outils réseau Android de la recherche (géocodage, position, altitudes). */
object Trails {
    /** Géocodage d'un lieu (ville, massif, sommet…). */
    suspend fun geocode(q: String): Triple<Double, Double, String>? = withContext(Dispatchers.IO) {
        val url = "https://nominatim.openstreetmap.org/search?format=json&limit=1&countrycodes=fr&accept-language=fr&q=" + URLEncoder.encode(q, "UTF-8")
        val b = Http.getBytes(url, 15000) ?: return@withContext null
        val a = runCatching { JSONArray(String(b)) }.getOrNull() ?: return@withContext null
        if (a.length() == 0) return@withContext null
        val o = a.getJSONObject(0)
        Triple(o.getString("lat").toDouble(), o.getString("lon").toDouble(), o.optString("display_name").substringBefore(","))
    }

    /** Un lieu proposé quand plusieurs communes portent le même nom. */
    data class Place(val lat: Double, val lon: Double, val name: String, val detail: String)

    private fun deptOf(addr: JSONObject): String {
        val pc = addr.optString("postcode")
        val code = when {
            pc.length >= 3 && (pc.startsWith("97") || pc.startsWith("98")) -> pc.take(3)
            pc.startsWith("20") && pc.length == 5 -> if (pc.take(3).toInt() < 202) "2A" else "2B"
            pc.length >= 2 -> pc.take(2)
            else -> ""
        }
        val name = addr.optString("county").ifBlank { addr.optString("state_district") }.ifBlank { addr.optString("state") }
        return listOf(name, code.takeIf { it.isNotBlank() }?.let { "($it)" }).filterNotNull().filter { it.isNotBlank() }.joinToString(" ")
    }

    /** Tous les lieux de ce nom en France (communes homonymes, sommets…), avec leur département. */
    suspend fun geocodeAll(q: String): List<Place> = withContext(Dispatchers.IO) {
        val url = "https://nominatim.openstreetmap.org/search?format=jsonv2&addressdetails=1&limit=10&countrycodes=fr&accept-language=fr&q=" + URLEncoder.encode(q, "UTF-8")
        val b = Http.getBytes(url, 15000) ?: return@withContext emptyList()
        val a = runCatching { JSONArray(String(b)) }.getOrNull() ?: return@withContext emptyList()
        val out = ArrayList<Place>()
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            val addr = o.optJSONObject("address") ?: JSONObject()
            val lat = o.getString("lat").toDouble(); val lon = o.getString("lon").toDouble()
            val name = o.optString("name").ifBlank { o.optString("display_name").substringBefore(",") }
            val kind = when (o.optString("addresstype").ifBlank { o.optString("type") }) {
                "village", "town", "city", "municipality", "hamlet", "suburb" -> ""
                "peak" -> "sommet · "; "lake", "water" -> "lac · "; "county" -> "département · "; "region", "state" -> "région · "
                else -> ""
            }
            val detail = kind + deptOf(addr)
            // la même commune revient souvent deux fois (limite + centre) : on garde la première
            if (out.any { it.name.equals(name, true) && it.detail == detail && Geo.dist(it.lat, it.lon, lat, lon) < 8000 }) continue
            out.add(Place(lat, lon, name, detail))
        }
        out
    }

    /** Nom du lieu sous un point (pour « Chercher ici »). */
    suspend fun reverse(lat: Double, lon: Double): String? = withContext(Dispatchers.IO) {
        val url = String.format(Locale.US, "https://nominatim.openstreetmap.org/reverse?format=jsonv2&zoom=14&accept-language=fr&lat=%.5f&lon=%.5f", lat, lon)
        val b = Http.getBytes(url, 10000) ?: return@withContext null
        val o = runCatching { JSONObject(String(b)) }.getOrNull() ?: return@withContext null
        val a = o.optJSONObject("address") ?: return@withContext null
        listOf("village", "town", "city", "municipality", "hamlet", "suburb").firstNotNullOfOrNull { k -> a.optString(k).takeIf { it.isNotBlank() } }
    }

    /** Altitudes Open-Meteo (gratuit, sans clé) sur ~300 points, interpolées entre eux. */
    fun addElevation(pts: List<TP>): List<TP> {
        if (pts.size < 2 || pts.count { !it.ele.isNaN() } > pts.size / 2) return pts
        val step = maxOf(1, pts.size / 300)
        val idx = (pts.indices step step).toMutableList().apply { if (last() != pts.lastIndex) add(pts.lastIndex) }
        val ele = HashMap<Int, Double>()
        idx.chunked(100).forEach { chunk ->
            val lat = chunk.joinToString(",") { String.format(Locale.US, "%.5f", pts[it].lat) }
            val lon = chunk.joinToString(",") { String.format(Locale.US, "%.5f", pts[it].lon) }
            val b = Http.getBytes("https://api.open-meteo.com/v1/elevation?latitude=$lat&longitude=$lon", 20000) ?: return pts
            val a = runCatching { JSONObject(String(b)).getJSONArray("elevation") }.getOrNull() ?: return pts
            chunk.forEachIndexed { i, k -> ele[k] = a.optDouble(i) }
        }
        return pts.mapIndexed { i, p ->
            val lo = idx.lastOrNull { it <= i } ?: 0
            val hi = idx.firstOrNull { it >= i } ?: pts.lastIndex
            val e0 = ele[lo] ?: Double.NaN; val e1 = ele[hi] ?: e0
            val f = if (hi == lo) 0.0 else (i - lo).toDouble() / (hi - lo)
            TP(p.lat, p.lon, e0 + (e1 - e0) * f)
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun myPosition(ctx: Context): Pair<Double, Double>? {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return null
        val c = LocationServices.getFusedLocationProviderClient(ctx)
        // dernière position connue si elle est récente (instantané), sinon une nouvelle mesure (10 s maxi)
        val last = runCatching { c.lastLocation.await() }.getOrNull()
        if (last != null && System.currentTimeMillis() - last.time < 15 * 60_000L) return last.latitude to last.longitude
        val l = kotlinx.coroutines.withTimeoutOrNull(10_000) {
            runCatching { c.getCurrentLocation(Priority.PRIORITY_BALANCED_POWER_ACCURACY, null).await() }.getOrNull()
        } ?: last
        return l?.let { it.latitude to it.longitude }
    }
}

/** Tracés déjà chargés (préchargés pendant que tu lis la liste). */
object TrackCache {
    private val map = java.util.concurrent.ConcurrentHashMap<String, List<TP>>()
    fun get(key: String) = map[key]
    fun prefetch(h: Trek) {
        if (map.containsKey(h.key) || h.source != HikeSource.OFFICIAL) return
        HikeFinder.officialTrack(h.ref)?.let { map[h.key] = it }
    }
    fun put(key: String, t: List<TP>) { if (map.size > 60) map.clear(); map[key] = t }
}

/** Ouvre la recherche sur un point donné (lien direct, tests automatiques). */
fun presetDiscoverCenter(lat: Double, lon: Double, label: String) {
    DiscoverMemory.center = Triple(lat, lon, label); DiscoverMemory.preset.value++
}

/** Cadre la carte sur une zone, une fois qu'elle a sa taille réelle (sinon osmdroid cadre sur toute la France). */
fun MapView.fitTo(b: BoundingBox, border: Int = 24, topInset: Int = 0, bottomInset: Int = 0) {
    fitTargets[this] = FitSpec(b, border, topInset, bottomInset)
    applyFit()
}

/** Zone à garder cadrée (partie visible entre les panneaux) : recadrée si la carte change de taille. */
private class FitSpec(val box: BoundingBox, val border: Int, val top: Int, val bottom: Int)
private val fitTargets = java.util.WeakHashMap<MapView, FitSpec>()

/** Calcule le zoom nous-mêmes ; ne fait rien tant que la partie visible de la carte n'a pas une taille utile. */
private fun MapView.applyFit() {
    val f = fitTargets[this] ?: return
    if (getTag(R.id.fit_listener) == null) {
        setTag(R.id.fit_listener, true)
        addOnLayoutChangeListener { v, l, t, r, bo, ol, ot, or, ob ->
            if (bo - t != ob - ot || r - l != or - ol) (v as MapView).post { v.applyFit() }
        }
    }
    val w = width - 2 * f.border; val h = height - 2 * f.border - f.top - f.bottom
    if (w < 80 || h < 80) return
    val z = MapView.getTileSystem().getBoundingBoxZoom(f.box, w, h)
    if (z.isNaN() || z.isInfinite()) return
    controller.setZoom(z.coerceIn(3.0, 17.0))
    controller.setCenter(f.box.centerWithDateLine)
    // la zone doit apparaître au milieu de la partie visible, pas derrière les panneaux
    val shift = (f.bottom - f.top) / 2
    if (shift != 0) scrollBy(0, shift)
}

/** Centre de la partie visible de la carte. */
fun MapView.visibleCenter(topInset: Int, bottomInset: Int): GeoPoint {
    val gp = projection.fromPixels(width / 2, (topInset + height - bottomInset) / 2)
    return GeoPoint(gp.latitude, gp.longitude)
}

/** Mémoire de la dernière recherche (24 h) : on retrouve la liste en revenant sur l'écran. */
private object DiscoverMemory {
    class Entry(val t: Long, val hikes: List<Trek>, val ideas: List<Trek>)
    val cache = HashMap<String, Entry>()
    var center: Triple<Double, Double, String>? = null
    var radiusKm = 10f
    var sheetLevel = 1
    /** Dernière vue de la carte (pour la retrouver en revenant d'une fiche). */
    var lastView: Pair<GeoPoint, Double>? = null
    /** Incrémenté quand un lien direct impose un nouveau lieu. */
    val preset = mutableStateOf(0)
    fun key(lat: Double, lon: Double, r: Float) = String.format(Locale.US, "%.3f,%.3f,%.0f", lat, lon, r)
    /** Résultat récent pour ce rayon à moins de 1 km de là (on n'a pas bougé) : affichage instantané. */
    fun fresh(k: String): Entry? {
        cache[k]?.takeIf { System.currentTimeMillis() - it.t < 24 * 3600_000L }?.let { return it }
        val p = k.split(","); val lat = p[0].toDouble(); val lon = p[1].toDouble(); val r = p[2]
        return cache.entries.firstOrNull { (kk, e) ->
            val q = kk.split(",")
            q[2] == r && System.currentTimeMillis() - e.t < 24 * 3600_000L && Geo.dist(lat, lon, q[0].toDouble(), q[1].toDouble()) < 1000
        }?.value
    }
    private var loaded = false
    /** Les 6 dernières recherches sont gardées sur le téléphone (ouverture instantanée de l'appli). */
    fun load(ctx: Context) {
        if (loaded) return; loaded = true
        runCatching {
            val o = JSONObject(java.io.File(ctx.filesDir, "discover-cache.json").readText())
            val a = o.getJSONArray("entries")
            for (i in 0 until a.length()) {
                val e = a.getJSONObject(i)
                fun list(k: String) = e.getJSONArray(k).let { l -> (0 until l.length()).mapNotNull { HikeFinder.fromJson(l.getJSONObject(it)) } }
                cache[e.getString("k")] = Entry(e.getLong("t"), list("h"), list("i"))
            }
            if (center == null && o.has("lat")) center = Triple(o.getDouble("lat"), o.getDouble("lon"), o.optString("label", "ta position"))
            radiusKm = o.optDouble("r", 10.0).toFloat()
        }
    }
    fun save(ctx: Context) {
        val keep = cache.entries.sortedByDescending { it.value.t }.take(6)
        val o = JSONObject().apply {
            put("entries", JSONArray().apply {
                keep.forEach { (k, e) -> put(JSONObject().apply {
                    put("k", k); put("t", e.t)
                    put("h", JSONArray().apply { e.hikes.forEach { put(HikeFinder.toJson(it)) } })
                    put("i", JSONArray().apply { e.ideas.forEach { put(HikeFinder.toJson(it)) } })
                }) }
            })
            center?.let { put("lat", it.first); put("lon", it.second); put("label", it.third) }
            put("r", radiusKm.toDouble())
        }
        runCatching { val f = java.io.File(ctx.filesDir, "discover-cache.json.tmp"); f.writeText(o.toString()); f.renameTo(java.io.File(ctx.filesDir, "discover-cache.json")) }
    }
}

/** Photos : petite mémoire pour ne pas les retélécharger. */
private object Photos {
    val cache = LruCache<String, Bitmap>(60)
    suspend fun load(url: String): Bitmap? = cache.get(url) ?: withContext(Dispatchers.IO) {
        val b = HikeFinder.get(url, 15000) ?: return@withContext null
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(b, 0, b.size, o)
        var s = 1; while (o.outWidth / s > 800) s *= 2
        BitmapFactory.decodeByteArray(b, 0, b.size, BitmapFactory.Options().apply { inSampleSize = s })?.also { cache.put(url, it) }
    }
}

@Composable
private fun NetImage(url: String, modifier: Modifier) {
    val bmp by produceState<Bitmap?>(Photos.cache.get(url), url) { value = Photos.load(url) }
    Box(modifier.background(Moss)) {
        bmp?.let { Image(it.asImageBitmap(), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
    }
}

/** Points de départ sur la carte ; toucher un point ouvre la fiche. */
private class DeparturesOverlay(val onTap: (Trek) -> Unit) : Overlay() {
    var items: List<Trek> = emptyList()
    var origin: GeoPoint? = null
    var radiusM = 10_000.0
    private val fills = mapOf(
        HikeSource.OFFICIAL to Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2F5D3A.toInt() },
        HikeSource.OSM to Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF1C7ED6.toInt() },
        HikeSource.C2C to Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF7048E8.toInt() },
        HikeSource.OPEN to Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF0CA678.toInt() },
        HikeSource.IDEA to Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE8590C.toInt() },
    )
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 4f; color = 0xFFFFFFFF.toInt() }
    private val me = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE0218A.toInt() }
    private val zone = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3f; color = 0x88E0218A.toInt()
        pathEffect = android.graphics.DashPathEffect(floatArrayOf(14f, 10f), 0f) }
    private val pt = android.graphics.Point()

    override fun draw(c: Canvas, mv: MapView, shadow: Boolean) {
        if (shadow) return
        val pj = mv.projection
        origin?.let { o ->
            pj.toPixels(o, pt)
            val px = pj.metersToPixels(radiusM.toFloat(), o.latitude, mv.zoomLevelDouble)
            c.drawCircle(pt.x.toFloat(), pt.y.toFloat(), px, zone)
        }
        for (h in items) {
            pj.toPixels(GeoPoint(h.lat, h.lon), pt)
            c.drawCircle(pt.x.toFloat(), pt.y.toFloat(), 13f, fills[h.source]!!)
            c.drawCircle(pt.x.toFloat(), pt.y.toFloat(), 13f, ring)
        }
        origin?.let { o ->
            pj.toPixels(o, pt)
            c.drawCircle(pt.x.toFloat(), pt.y.toFloat(), 12f, me); c.drawCircle(pt.x.toFloat(), pt.y.toFloat(), 12f, ring)
        }
    }

    override fun onSingleTapConfirmed(e: MotionEvent, mv: MapView): Boolean {
        val pj = mv.projection
        val hit = items.minByOrNull { h ->
            pj.toPixels(GeoPoint(h.lat, h.lon), pt)
            val dx = pt.x - e.x; val dy = pt.y - e.y; dx * dx + dy * dy
        } ?: return false
        pj.toPixels(GeoPoint(hit.lat, hit.lon), pt)
        val dx = pt.x - e.x; val dy = pt.y - e.y
        if (dx * dx + dy * dy > 48 * 48) return false
        onTap(hit); return true
    }
}

private fun levelOf(h: Trek): Int = when {
    h.level > 0 -> minOf(h.level, 3)
    h.length != null -> Effort.level(h.length, h.ascent ?: 0.0, 0).ordinal.coerceAtMost(2) + 1
    else -> 0
}

private fun levelLabel(h: Trek): String? = h.difficulty?.takeIf { it.isNotBlank() } ?: when (levelOf(h)) {
    1 -> "Facile (estimé)"; 2 -> "Moyenne (estimé)"; 3 -> "Difficile (estimé)"; else -> null
}

private fun ideaIcon(cat: String) = when (cat) {
    "Sommet", "Colline" -> "⛰️"; "Lac" -> "🏞️"; "Cascade" -> "💦"; "Col" -> "🛤️"; "Château", "Ruines" -> "🏰"
    "Phare", "Cap" -> "🗼"; "Dolmen", "Menhir" -> "🪨"; "Grotte" -> "🕳️"; "Chapelle" -> "⛪"; "Plage" -> "🏖️"
    "Gorges", "Canyon", "Vallée" -> "🏜️"; "Forêt" -> "🌲"; "Point de vue" -> "👀"; else -> "📍"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiscoverScreen(onBack: (() -> Unit)?, onImported: (Route) -> Unit, embedded: Boolean = false) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    remember { DiscoverMemory.load(ctx); 0 }
    var query by remember { mutableStateOf("") }
    var radiusKm by remember { mutableStateOf(DiscoverMemory.radiusKm) }
    var center by remember { mutableStateOf(DiscoverMemory.center) }
    var loadingOff by remember { mutableStateOf(false) }
    var loadingOsm by remember { mutableStateOf(false) }
    var loadingIdeas by remember { mutableStateOf(false) }
    var loadingC2c by remember { mutableStateOf(false) }
    var lakeOnly by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var hikes by remember { mutableStateOf<List<Trek>>(emptyList()) }
    var ideas by remember { mutableStateOf<List<Trek>>(emptyList()) }
    var tab by remember { mutableStateOf(0) }
    var sort by remember { mutableStateOf(0) }
    var dur by remember { mutableStateOf(-1) }
    var dplus by remember { mutableStateOf(-1) }
    var level by remember { mutableStateOf(0) }
    var loopOnly by remember { mutableStateOf(false) }
    var showFilters by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Trek?>(null) }
    var mapRef by remember { mutableStateOf<MapView?>(null) }
    val overlay = remember { DeparturesOverlay { selected = it } }
    var sheetLevel by remember { mutableStateOf(DiscoverMemory.sheetLevel) }   // 0 réduit, 1 moitié, 2 grand
    var topPx by remember { mutableStateOf(0) }
    var bottomPx by remember { mutableStateOf(0) }
    var choices by remember { mutableStateOf<List<Trails.Place>?>(null) }
    var moved by remember { mutableStateOf<GeoPoint?>(null) }       // centre de la carte après un glissement
    var touched by remember { mutableStateOf(false) }

    fun run(c: Triple<Double, Double, String>, force: Boolean = false) {
        moved = null; touched = false; choices = null; query = ""
        center = c; DiscoverMemory.center = c; DiscoverMemory.radiusKm = radiusKm
        val r = radiusKm * 1000.0
        val k = DiscoverMemory.key(c.first, c.second, radiusKm)
        val cached = if (force) null else DiscoverMemory.fresh(k)
        if (cached != null) { hikes = cached.hikes; ideas = cached.ideas; status = null; return }
        hikes = emptyList(); ideas = emptyList(); status = null
        loadingOff = true; loadingOsm = true; loadingIdeas = true; loadingC2c = true
        scope.launch {
            // chaque source s'affiche dès qu'elle répond ; la fusion est refaite à chaque arrivée
            var off: List<Trek> = emptyList(); var osm: List<Trek> = emptyList(); var cc: List<Trek> = emptyList()
            var open: List<Trek> = emptyList(); var lakes: List<TP> = emptyList()
            fun remerge() { hikes = HikeFinder.markLakes(HikeFinder.merge(off, osm, r, cc, open), lakes).sortedByDescending { it.score } }
            listOf(
                launch { off = withContext(Dispatchers.IO) { runCatching { HikeFinder.official(c.first, c.second, r) }.getOrDefault(emptyList()) }; remerge(); loadingOff = false },
                launch { cc = withContext(Dispatchers.IO) { runCatching { HikeFinder.c2c(c.first, c.second, r) }.getOrDefault(emptyList()) }; remerge(); loadingC2c = false },
                launch { osm = withContext(Dispatchers.IO) { runCatching { HikeFinder.osm(c.first, c.second, r) }.getOrDefault(emptyList()) }; remerge(); loadingOsm = false },
                launch { ideas = withContext(Dispatchers.IO) { runCatching { HikeFinder.ideas(c.first, c.second, r) }.getOrDefault(emptyList()) }; loadingIdeas = false },
                launch { open = withContext(Dispatchers.IO) { runCatching { HikeFinder.openData(c.first, c.second, r) }.getOrDefault(emptyList()) }; remerge() },
                launch { lakes = withContext(Dispatchers.IO) { runCatching { HikeFinder.lakesAround(c.first, c.second, r) }.getOrDefault(emptyList()) }; remerge() },
            ).forEach { it.join() }
            // préchargement des tracés des 6 premières randos officielles : la fiche s'ouvre sans attendre
            launch(Dispatchers.IO) { hikes.filter { it.source == HikeSource.OFFICIAL }.take(6).forEach { h -> TrackCache.prefetch(h) } }
            if (hikes.isEmpty() && ideas.isEmpty()) status = "Aucun résultat : réseau ? (${HikeFinder.lastError ?: "?"})"
            else { DiscoverMemory.cache[k] = DiscoverMemory.Entry(System.currentTimeMillis(), hikes, ideas); DiscoverMemory.save(ctx) }
        }
    }

    fun searchHere() {
        scope.launch {
            status = "Localisation…"
            val p = Trails.myPosition(ctx)
            if (p == null) { status = "Position introuvable : active la localisation"; return@launch }
            run(Triple(p.first, p.second, "ta position"))
        }
    }

    fun searchAt(lat: Double, lon: Double) {
        scope.launch {
            moved = null
            status = "Recherche à cet endroit…"
            val name = Trails.reverse(lat, lon)
            status = null
            run(Triple(lat, lon, name ?: "la zone choisie"))
        }
    }

    fun searchQuery() {
        val q = query.trim(); if (q.isEmpty()) { searchHere(); return }
        scope.launch {
            status = "Recherche de « $q »…"
            choices = null
            val places = Trails.geocodeAll(q)
            if (places.size == 1) { status = null; val p = places[0]; run(Triple(p.lat, p.lon, p.name + if (p.detail.endsWith(")")) " " + p.detail.substringAfterLast(" ") else "")); return@launch }
            if (places.size > 1) {
                // homonymes : la personne choisit ; les plus proches d'abord
                val ref = center ?: Trails.myPosition(ctx)?.let { Triple(it.first, it.second, "") }
                choices = if (ref == null) places else places.sortedBy { Geo.dist(ref.first, ref.second, it.lat, it.lon) }
                status = "Plusieurs lieux « $q » : lequel ?"
                return@launch
            }
            // pas un lieu : c'est peut-être le nom d'un itinéraire (GR 96, Tour du lac…)
            val c = center ?: Trails.myPosition(ctx)?.let { Triple(it.first, it.second, "ta position") }
            loadingOsm = true
            val list = withContext(Dispatchers.IO) { HikeFinder.osmByName(q, c?.first ?: 46.6, c?.second ?: 2.4) }
            loadingOsm = false
            hikes = list.sortedBy { it.fromOrigin }; ideas = emptyList(); tab = 0
            status = if (list.isEmpty()) "Ni lieu ni itinéraire nommé « $q »" else "Itinéraires nommés « $q »"
        }
    }

    val perm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) searchHere() else status = "Sans localisation, tape un lieu dans la recherche"
    }
    LaunchedEffect(Unit) {
        val c = center
        if (c != null) run(c)
        else if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) searchHere()
        else perm.launch(Manifest.permission.ACCESS_FINE_LOCATION)
    }

    val presetV = DiscoverMemory.preset.value
    LaunchedEffect(presetV) { if (presetV > 0) DiscoverMemory.center?.let { if (it != center) { selected = null; run(it) } } }

    val sel = selected
    if (sel != null) {
        HikeDetail(sel, center, onBack = { selected = null }, onImported = onImported, insets = !embedded)
        return
    }

    // ------------------------------------------------ filtres et tri
    val filtered = hikes.filter { h ->
        val hh = h.estHours
        (dur < 0 || hh != null && when (dur) { 0 -> hh < 2; 1 -> hh in 2.0..4.0; 2 -> hh in 4.0..6.0; else -> hh > 6 }) &&
            (dplus < 0 || h.ascent != null && when (dplus) { 0 -> h.ascent < 500; 1 -> h.ascent in 500.0..1000.0; else -> h.ascent > 1000 }) &&
            (level == 0 || levelOf(h) == level) &&
            (!loopOnly || h.loop == true) &&
            (!lakeOnly || h.lake)
    }.let { l ->
        when (sort) {
            1 -> l.sortedBy { it.fromOrigin }
            2 -> l.sortedBy { it.estHours ?: 99.0 }
            else -> l
        }
    }
    val dayHikes = filtered.filter { !it.multiDay }
    val multi = filtered.filter { it.multiDay }
    val c = center
    overlay.items = if (tab == 0) dayHikes else ideas
    overlay.origin = c?.let { GeoPoint(it.first, it.second) }
    overlay.radiusM = radiusKm * 1000.0
    val loading = loadingOff || loadingOsm || loadingIdeas || loadingC2c
    LaunchedEffect(dayHikes.size, ideas.size, tab, c) { mapRef?.invalidate() }

    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxSize().then(if (embedded) Modifier else Modifier.statusBarsPadding().navigationBarsPadding())) {
        val peekH = 150.dp
        val halfH = (maxHeight * 0.5f).coerceAtLeast(peekH + 40.dp)
        val fullH = (maxHeight - 140.dp).coerceAtLeast(halfH)
        val targetH = when (sheetLevel) { 0 -> peekH; 2 -> fullH; else -> halfH }
        var dragPx by remember { mutableStateOf<Float?>(null) }
        val animH by androidx.compose.animation.core.animateDpAsState(targetH, label = "sheet")
        val sheetH = dragPx?.let { with(density) { it.toDp() } } ?: animH
        val targetPx = with(density) { targetH.roundToPx() }
        LaunchedEffect(targetPx) { bottomPx = targetPx }

        // ---------------------------------------------------------------- carte plein écran
        AndroidView(
            modifier = Modifier.fillMaxSize().clipToBounds(),
            factory = { cx ->
                MapView(cx).apply {
                    setTileSource(Layer.IGN.osmdroidSource())
                    setMultiTouchControls(true)
                    zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
                    isTilesScaledToDpi = true
                    isHorizontalMapRepetitionEnabled = false; isVerticalMapRepetitionEnabled = false
                    val lv = DiscoverMemory.lastView
                    if (moved != null && lv != null) { controller.setZoom(lv.second); controller.setCenter(lv.first) }
                    else { controller.setZoom(if (c != null) 11.0 else 5.5); controller.setCenter(GeoPoint(c?.first ?: 46.6, c?.second ?: 2.4)) }
                    overlays.add(overlay)
                    // appui long : nouvelle recherche centrée sur ce point
                    overlays.add(0, org.osmdroid.views.overlay.MapEventsOverlay(object : org.osmdroid.events.MapEventsReceiver {
                        override fun singleTapConfirmedHelper(p: GeoPoint?) = false
                        override fun longPressHelper(p: GeoPoint?): Boolean { p?.let { searchAt(it.latitude, it.longitude) }; return p != null }
                    }))
                    // glisser la carte fait apparaître « Chercher ici »
                    setOnTouchListener { _, e -> if (e.action == MotionEvent.ACTION_MOVE) touched = true; false }
                    addMapListener(object : org.osmdroid.events.MapListener {
                        override fun onScroll(event: org.osmdroid.events.ScrollEvent?): Boolean {
                            val cc = center
                            if (touched && cc != null) {
                                val m = visibleCenter(topPx, bottomPx)
                                val d = Geo.dist(cc.first, cc.second, m.latitude, m.longitude)
                                moved = if (d > maxOf(800.0, radiusKm * 150.0)) m else null
                            }
                            DiscoverMemory.lastView = GeoPoint(mapCenter.latitude, mapCenter.longitude) to zoomLevelDouble
                            return false
                        }
                        override fun onZoom(event: org.osmdroid.events.ZoomEvent?): Boolean {
                            DiscoverMemory.lastView = GeoPoint(mapCenter.latitude, mapCenter.longitude) to zoomLevelDouble
                            return false
                        }
                    })
                    mapRef = this
                }
            },
            onRelease = { it.onDetach(); if (mapRef === it) mapRef = null },
            update = { mv -> mv.invalidate() },
        )
        LaunchedEffect(c, radiusKm, mapRef, topPx, bottomPx) {
            val mv = mapRef ?: return@LaunchedEffect
            val cc = c ?: return@LaunchedEffect
            if (topPx == 0 || moved != null) return@LaunchedEffect
            val dLat = radiusKm * 1000 / 111320.0; val dLon = dLat / Math.cos(Math.toRadians(cc.first))
            mv.fitTo(BoundingBox(cc.first + dLat, cc.second + dLon, cc.first - dLat, cc.second - dLon), 16, topPx, bottomPx)
        }

        // ---------------------------------------------------------------- boutons posés au-dessus du panneau
        // masqués quand la liste est agrandie (sinon ils passeraient sur la recherche) ou pendant un choix de lieu
        if (sheetLevel != 2 && dragPx == null && choices == null) Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(bottom = sheetH + 8.dp, start = 10.dp, end = 10.dp)) {
            moved?.let { m ->
                Button(
                    onClick = { searchAt(m.latitude, m.longitude) },
                    modifier = Modifier.align(Alignment.Center),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                ) { Text("🔎 Chercher ici", fontWeight = FontWeight.Bold, maxLines = 1) }
            }
            if (loading) Surface(Modifier.align(Alignment.CenterEnd), shape = RoundedCornerShape(50), color = Color.White, shadowElevation = 3.dp) {
                Row(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp); Spacer(Modifier.width(6.dp))
                    Text(when { loadingOff -> "Parcs…"; loadingC2c -> "Camptocamp…"; loadingOsm -> "Sentiers…"; else -> "Idées…" }, fontSize = 12.sp, maxLines = 1)
                }
            }
            if (moved == null && !loading && c != null) Text(
                "Glisse la carte ou appui long pour chercher ailleurs", fontSize = 10.sp, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.align(Alignment.CenterStart).background(Color(0x99000000), RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }

        // ---------------------------------------------------------------- recherche (en haut)
        Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp)) {
            Card(
                Modifier.fillMaxWidth().onSizeChanged { topPx = it.height + with(density) { 8.dp.roundToPx() } },
                colors = CardDefaults.cardColors(containerColor = Color.White), elevation = CardDefaults.cardElevation(4.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 6.dp, end = 6.dp, top = 6.dp)) {
                    if (onBack != null) { TextButton(onClick = onBack) { Text("←", fontSize = 20.sp) } }
                    OutlinedTextField(
                        value = query, onValueChange = { query = it }, singleLine = true, modifier = Modifier.weight(1f),
                        placeholder = { Text(c?.let { "Autour de ${it.third}" } ?: "Lieu ou itinéraire", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { searchQuery() }),
                    )
                    TextButton(onClick = { query = ""; searchHere() }) { Text("📍", fontSize = 20.sp) }
                }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 12.dp)) {
                    Text("Rayon ${radiusKm.toInt()} km", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    Spacer(Modifier.width(8.dp))
                    Slider(
                        value = radiusKm, onValueChange = { radiusKm = it.toInt().toFloat() }, valueRange = 5f..50f, steps = 8,
                        onValueChangeFinished = { center?.let { run(it) } }, modifier = Modifier.weight(1f),
                    )
                }
            }
            status?.let {
                Surface(Modifier.padding(top = 6.dp), shape = RoundedCornerShape(12.dp), color = Color.White, shadowElevation = 3.dp) {
                    Text(it, fontSize = 13.sp, color = Stone, modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
                }
            }
            choices?.let { list ->
                val ref = center
                Card(Modifier.fillMaxWidth().padding(top = 6.dp).heightIn(max = 320.dp), colors = CardDefaults.cardColors(containerColor = Color.White), elevation = CardDefaults.cardElevation(6.dp)) {
                    LazyColumn {
                        items(list) { p ->
                            Row(Modifier.fillMaxWidth().clickable { status = null; run(Triple(p.lat, p.lon, p.name + if (p.detail.endsWith(")")) " " + p.detail.substringAfterLast(" ") else "")) }
                                .padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(p.name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (p.detail.isNotBlank()) Text(p.detail, fontSize = 12.sp, color = Stone, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                ref?.let { r -> Text("à " + Geo.fmtKm(Geo.dist(r.first, r.second, p.lat, p.lon)), fontSize = 12.sp, color = Stone, maxLines = 1) }
                            }
                        }
                        item { TextButton(onClick = { choices = null; status = null }, modifier = Modifier.fillMaxWidth()) { Text("Annuler") } }
                    }
                }
            }
        }

        // ---------------------------------------------------------------- panneau des résultats (3 hauteurs)
        Surface(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(sheetH),
            shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp), color = MaterialTheme.colorScheme.background, shadowElevation = 12.dp,
        ) {
            Column {
                val peekPx = with(density) { peekH.toPx() }; val fullPx = with(density) { fullH.toPx() }
                val halfPx = with(density) { halfH.toPx() }
                val drag = Modifier.draggable(
                    orientation = androidx.compose.foundation.gestures.Orientation.Vertical,
                    state = androidx.compose.foundation.gestures.rememberDraggableState { delta ->
                        dragPx = ((dragPx ?: with(density) { sheetH.toPx() }) - delta).coerceIn(peekPx, fullPx)
                    },
                    onDragStopped = {
                        val h = dragPx ?: halfPx
                        sheetLevel = listOf(peekPx, halfPx, fullPx).withIndex().minBy { kotlin.math.abs(it.value - h) }.index
                        DiscoverMemory.sheetLevel = sheetLevel; dragPx = null
                    },
                )
                Box(
                    Modifier.fillMaxWidth().height(26.dp).then(drag)
                        .clickable { sheetLevel = if (sheetLevel == 2) 0 else sheetLevel + 1; DiscoverMemory.sheetLevel = sheetLevel }
                        .semantics { contentDescription = "Poignée du panneau" },
                    contentAlignment = Alignment.Center,
                ) { Box(Modifier.width(44.dp).height(5.dp).background(Color(0xFFBDB8AA), RoundedCornerShape(3.dp))) }
                TabRow(selectedTabIndex = tab, modifier = drag) {
                    Tab(selected = tab == 0, onClick = { tab = 0; if (sheetLevel == 0) { sheetLevel = 1; DiscoverMemory.sheetLevel = 1 } }, text = { Text("Randos (${dayHikes.size})", maxLines = 1) })
                    Tab(selected = tab == 1, onClick = { tab = 1; if (sheetLevel == 0) { sheetLevel = 1; DiscoverMemory.sheetLevel = 1 } }, text = { Text("Idées (${ideas.size})", maxLines = 1) })
                }
                Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(selected = false, onClick = { sheetLevel = if (sheetLevel == 2) 1 else 2; DiscoverMemory.sheetLevel = sheetLevel },
                        label = { Text(if (sheetLevel == 2) "🗺 Voir la carte" else "☰ Agrandir la liste") })
                    if (tab == 0) {
                        listOf("Pertinence", "Proximité", "Durée").forEachIndexed { i, s -> FilterChip(selected = sort == i, onClick = { sort = i }, label = { Text(s) }) }
                        FilterChip(selected = lakeOnly, onClick = { lakeOnly = !lakeOnly }, label = { Text("💧 Lacs") })
                        FilterChip(selected = loopOnly, onClick = { loopOnly = !loopOnly }, label = { Text("⟲ Boucles") })
                        FilterChip(selected = showFilters || dur >= 0 || dplus >= 0 || level > 0, onClick = { showFilters = !showFilters; if (showFilters && sheetLevel == 0) sheetLevel = 1 }, label = { Text("Filtres") })
                    }
                }
                if (tab == 0 && showFilters) Column(Modifier.padding(horizontal = 14.dp)) {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("⏱", fontSize = 13.sp)
                        listOf("< 2 h", "2–4 h", "4–6 h", "> 6 h").forEachIndexed { i, s -> FilterChip(selected = dur == i, onClick = { dur = if (dur == i) -1 else i }, label = { Text(s) }) }
                    }
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("↗", fontSize = 13.sp)
                        listOf("< 500 m", "500–1000 m", "> 1000 m").forEachIndexed { i, s -> FilterChip(selected = dplus == i, onClick = { dplus = if (dplus == i) -1 else i }, label = { Text(s) }) }
                    }
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("💪", fontSize = 13.sp)
                        listOf("Facile", "Moyenne", "Difficile").forEachIndexed { i, s -> FilterChip(selected = level == i + 1, onClick = { level = if (level == i + 1) 0 else i + 1 }, label = { Text(s) }) }
                    }
                    if (dplus >= 0) Text("Le D+ n'est connu que pour une partie des sentiers OSM.", fontSize = 11.sp, color = Stone)
                }
                LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(14.dp, 6.dp, 14.dp, 24.dp)) {
                    if (tab == 0) {
                        items(dayHikes, key = { it.key }) { h -> HikeCard(h) { selected = h } }
                        if (multi.isNotEmpty()) {
                            item { Text("Itinérance sur plusieurs jours", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 10.dp)) }
                            items(multi, key = { it.key }) { h -> HikeCard(h) { selected = h } }
                        }
                        if (!loading && hikes.isNotEmpty() && filtered.isEmpty()) item { Text("Aucune rando ne correspond aux filtres.", color = Stone) }
                        if (!loading && c != null && hikes.isEmpty() && status == null)
                            item { Text("Aucune rando balisée trouvée ici : élargis le rayon ou regarde les Idées.", color = Stone) }
                        item { Text("Sources : portails Geotrek des parcs et départements · Camptocamp (CC BY-SA) · données ouvertes des collectivités · © contributeurs OpenStreetMap (Waymarked Trails)", fontSize = 10.sp, color = Stone) }
                    } else {
                        items(ideas, key = { it.key }) { h -> IdeaCard(h) { selected = h } }
                        item { Text("Buts de balade issus de Wikidata. Le tracé est calculé sur les sentiers depuis ta position, puis modifiable.", fontSize = 11.sp, color = Stone) }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HikeCard(h: Trek, onClick: () -> Unit) {
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Color.White)) {
        Row(Modifier.padding(12.dp)) {
            h.photo?.let { NetImage(it, Modifier.size(64.dp).clip(RoundedCornerShape(12.dp))); Spacer(Modifier.width(12.dp)) }
            Column(Modifier.weight(1f)) {
                Text(h.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    (when (h.source) { HikeSource.OFFICIAL -> "★ "; HikeSource.C2C -> "▲ "; HikeSource.OPEN -> "◆ "; else -> "" }) + h.provider +
                        (h.departure.takeIf { it.isNotBlank() && it != "Boucle" }?.let { " · $it" } ?: ""),
                    fontSize = 12.sp, color = if (h.source == HikeSource.OFFICIAL) Forest else Stone, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(6.dp))
                // chiffres en une ligne lisible, unités discrètes
                Text(
                    androidx.compose.ui.text.buildAnnotatedString {
                        val bold = androidx.compose.ui.text.SpanStyle(fontWeight = FontWeight.SemiBold)
                        var first = true
                        fun part(v: String, color: Color? = null) {
                            if (!first) append("  ·  "); first = false
                            pushStyle(if (color != null) bold.copy(color = color) else bold); append(v); pop()
                        }
                        h.length?.let { part(Geo.fmtKm(it)) }
                        h.ascent?.let { part("↗ ${it.toInt()} m", UpColor) }
                        h.estHours?.let { part(Effort.fmt(it)) }
                    },
                    fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val lv = levelOf(h)
                    if (lv in 1..4) {
                        val c = Color(Effort.Level.entries[lv - 1].color)
                        Box(Modifier.size(8.dp).clip(androidx.compose.foundation.shape.CircleShape).background(c)); Spacer(Modifier.width(5.dp))
                    }
                    Text(
                        listOfNotNull("à ${Geo.fmtKm(h.fromOrigin)}", levelLabel(h), if (h.loop == true) "boucle" else null, if (h.lake) "💧 lac" else null).joinToString(" · "),
                        fontSize = 12.sp, color = Stone, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun IdeaCard(h: Trek, onClick: () -> Unit) {
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Color.White)) {
        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            if (h.photo != null) NetImage(h.photo, Modifier.size(56.dp).clip(RoundedCornerShape(12.dp)))
            else Box(Modifier.size(56.dp).clip(RoundedCornerShape(12.dp)).background(Moss), contentAlignment = Alignment.Center) { Text(ideaIcon(h.category), fontSize = 24.sp) }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(h.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(listOfNotNull(ideaIcon(h.category) + " " + h.category, h.elevation?.let { "${it.toInt()} m" }, "à " + Geo.fmtKm(h.fromOrigin),
                    if (h.fame >= 5) "★★" else if (h.fame >= 2) "★" else null).joinToString(" · "), fontSize = 12.sp, color = Stone, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
fun HikeDetail(h: Trek, origin: Triple<Double, Double, String>?, onBack: () -> Unit, onImported: (Route) -> Unit, insets: Boolean = true) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var pts by remember { mutableStateOf<List<TP>?>(null) }
    var plan by remember { mutableStateOf<Route?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var mapRef by remember { mutableStateOf<MapView?>(null) }
    val ov = remember { RouteOverlay() }
    var computed by remember { mutableStateOf(false) }
    BackHandler { onBack() }   // Retour : revient à la liste, pas à l'accueil
    LaunchedEffect(h.key) {
        try {
            pts = withContext(Dispatchers.IO) {
                when (h.source) {
                    HikeSource.OSM -> Trails.addElevation(h.track ?: HikeFinder.osmDetails(h.ref.toLong(), h.lat, h.lon)?.track
                        ?: throw IllegalStateException("tracé indisponible (${HikeFinder.lastError ?: "réseau ?"})"))
                    HikeSource.OFFICIAL -> (TrackCache.get(h.key) ?: HikeFinder.officialTrack(h.ref)?.also { TrackCache.put(h.key, it) })?.let { Trails.addElevation(it) }
                        ?: throw IllegalStateException("tracé indisponible (${HikeFinder.lastError ?: "réseau ?"})")
                    HikeSource.OPEN -> Trails.addElevation(h.track ?: throw IllegalStateException("tracé indisponible"))
                    HikeSource.C2C -> {
                        val d = if (h.track == null && h.goalLat == null) HikeFinder.c2cDetails(h.ref.toLong(), h.lat, h.lon) else h
                        val tr = d?.track
                        if (tr != null) Trails.addElevation(tr)
                        else {
                            // tracé non dessiné sur Camptocamp : chemin calculé sur les sentiers, du parking au but et retour
                            val start = TP(h.lat, h.lon)
                            val goal = TP(d?.goalLat ?: throw IllegalStateException("but inconnu"), d.goalLon!!)
                            val go = Router.route(start, goal)
                            val back = go.points.reversed()
                            plan = Route(name = h.name, waypoints = listOf(start, goal, start), segments = listOf(go.points, back), segInfo = listOf(go.info, go.info))
                            computed = true
                            go.points + back.drop(1)
                        }
                    }
                    HikeSource.IDEA -> {
                        val start = origin?.let { TP(it.first, it.second) } ?: throw IllegalStateException("position inconnue")
                        val goal = TP(h.lat, h.lon)
                        val go = Router.route(start, goal)
                        val back = go.points.reversed()
                        plan = Route(
                            name = h.name, waypoints = listOf(start, goal, start),
                            segments = listOf(go.points, back), segInfo = listOf(go.info, go.info),
                        )
                        go.points + back.drop(1)
                    }
                }
            }
        } catch (e: Exception) { error = e.message }
    }
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
            AndroidView(
                modifier = Modifier.fillMaxSize().clipToBounds(),
                onRelease = { it.onDetach() },
                factory = { c ->
                    MapView(c).apply {
                        setTileSource(Layer.IGN.osmdroidSource())
                        setMultiTouchControls(true)
                        zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
                        isTilesScaledToDpi = true
                        isHorizontalMapRepetitionEnabled = false; isVerticalMapRepetitionEnabled = false
                        controller.setZoom(14.0)
                        controller.setCenter(GeoPoint(h.lat, h.lon))
                        overlays.add(ov)
                        mapRef = this
                    }
                },
                update = { mv ->
                    val p = pts
                    if (p != null && ov.points !== p) {
                        ov.points = p
                        Geo.bbox(p)?.let { b -> mv.fitTo(BoundingBox(b.north, b.east, b.south, b.west), 90) }
                    }
                    mv.invalidate()
                },
            )
            Row(Modifier.then(if (insets) Modifier.statusBarsPadding() else Modifier).padding(10.dp)) { RoundButton("←") { onBack() } }
            if (pts == null && error == null) Surface(Modifier.align(Alignment.Center), shape = RoundedCornerShape(16.dp), color = Color.White, shadowElevation = 4.dp) {
                Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 3.dp); Spacer(Modifier.width(10.dp))
                    Text(if (h.source == HikeSource.IDEA || h.source == HikeSource.C2C && h.track == null) "Calcul du chemin…" else "Chargement du tracé…")
                }
            }
        }
        Surface(shadowElevation = 12.dp, shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)) {
            Column(Modifier.fillMaxWidth().then(if (insets) Modifier.navigationBarsPadding() else Modifier).padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 10.dp)) {
                // partie qui défile : infos ; les boutons restent toujours visibles en dessous
                Column(Modifier.fillMaxWidth().heightIn(max = 300.dp).verticalScroll(rememberScrollState())) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (h.photo != null) { NetImage(h.photo, Modifier.size(56.dp).clip(RoundedCornerShape(12.dp))); Spacer(Modifier.width(10.dp)) }
                        Column(Modifier.weight(1f)) {
                            Text(h.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(listOfNotNull(
                                if (h.source == HikeSource.IDEA) "${ideaIcon(h.category)} ${h.category}" + (h.elevation?.let { " · ${it.toInt()} m" } ?: "") else null,
                                h.provider, levelLabel(h).takeIf { h.source != HikeSource.IDEA },
                            ).joinToString(" · "), fontSize = 12.sp, color = Stone, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    error?.let { Text(it, color = Color(0xFFC92A2A), modifier = Modifier.padding(top = 6.dp)) }
                    val p = pts
                    if (p != null) {
                        val d = Geo.length(p); val (up, down) = Geo.climb(p)
                        Spacer(Modifier.height(8.dp))
                        // pour Camptocamp, la cotation T1-T4 fait foi : pas de niveau estimé qui la contredirait
                        // la cotation du gestionnaire (déjà affichée) prime : pas de deuxième niveau contradictoire
                        StatsRow(d, up, down, h.hours ?: Effort.hours(d, up, down), if (h.source == HikeSource.C2C || !h.difficulty.isNullOrBlank()) null else Effort.level(d, up, 0), 0)
                        val ref = h.ascent
                        if (computed && ref != null && kotlin.math.abs(up - ref) > 0.35 * ref) Text(
                            "⚠️ Le chemin calculé (D+ ${up.toInt()} m) ne correspond pas à la fiche Camptocamp (D+ ${ref.toInt()} m) : " +
                                "la fin de l'itinéraire est sans doute hors sentier. Fie-toi à la fiche Camptocamp et complète le tracé dans le planificateur.",
                            fontSize = 12.sp, color = Color(0xFFC92A2A), modifier = Modifier.padding(top = 4.dp),
                        )
                        ElevationProfile(p)
                        origin?.let { o ->
                            val st = Geo.dist(o.first, o.second, p.first().lat, p.first().lon)
                            Text(if (h.source == HikeSource.IDEA) "Aller-retour depuis ${o.third} : tu pourras déplacer le départ dans le planificateur."
                                else "Départ à ${Geo.fmtKm(minOf(st, h.fromOrigin))} de ${o.third}", fontSize = 12.sp, color = Stone)
                        }
                        if (computed) Text("Tracé calculé sur les sentiers (parking → but → retour) : Camptocamp ne fournit pas le tracé exact. Vérifie-le et ajuste-le dans le planificateur.", fontSize = 12.sp, color = Color(0xFFE8590C))
                        if (d > 45_000) Text("Itinéraire de plusieurs jours : pense à n'importer qu'une étape.", fontSize = 12.sp, color = Color(0xFFE8590C))
                    }
                    if (h.departure.isNotBlank() && h.departure != "Boucle") Text("🅿️ Départ : ${h.departure}", fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
                    if (h.teaser.isNotBlank()) Text(h.teaser, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
                    h.webUrl?.let { u ->
                        TextButton(onClick = { runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u))) } }) {
                            Text(if (u.endsWith(".pdf")) "📄 Fiche officielle (PDF)" else "🔗 Plus d'infos")
                        }
                    }
                    Text(when (h.source) {
                        HikeSource.OFFICIAL -> "Données : ${h.provider} (Geotrek)"
                        HikeSource.OSM -> "Données © contributeurs OpenStreetMap · Waymarked Trails"
                        HikeSource.C2C -> "Données : Camptocamp (CC BY-SA)" + if (computed) " · chemin : BRouter / OpenStreetMap" else ""
                        HikeSource.OPEN -> "Données ouvertes : ${h.provider} (Licence Ouverte / ODbL)"
                        HikeSource.IDEA -> "But : Wikidata · chemin : BRouter / OpenStreetMap"
                    }, fontSize = 10.sp, color = Stone, modifier = Modifier.padding(top = 4.dp))
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onBack, modifier = Modifier.weight(1f)) { Text("Retour", maxLines = 1) }
                    val p = pts
                    Button(enabled = p != null, onClick = {
                        if (p == null) return@Button
                        val r = plan ?: Route(name = h.name, importedTrack = p)
                        RouteStore(ctx).save(r)
                        Toast.makeText(ctx, "Ajouté à tes itinéraires", Toast.LENGTH_SHORT).show()
                        onImported(r)
                    }, modifier = Modifier.weight(1f)) { Text(if (plan != null) "Planifier" else "Importer", fontWeight = FontWeight.Bold, maxLines = 1) }
                }
            }
        }
    }
}
