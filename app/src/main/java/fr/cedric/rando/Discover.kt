package fr.cedric.rando

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.osmdroid.util.BoundingBox
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import java.net.URLEncoder
import java.util.Locale
import kotlin.math.cos

/** Une randonnée balisée trouvée dans OpenStreetMap. */
data class Trail(
    val id: Long, val name: String, val ref: String, val network: String,
    val distanceTag: Double?, val lat: Double, val lon: Double, val from: String, val to: String,
    val roundtrip: Boolean, val operator: String,
) {
    val kind get() = when (network) {
        "iwn", "nwn", "INT", "NAT" -> "GR"; "rwn", "REG" -> "GR de Pays"; "lwn", "LOC" -> "PR / local"; else -> "Balisé"
    }
    val title get() = when {
        name.isNotBlank() -> name
        ref.isNotBlank() -> ref
        from.isNotBlank() && to.isNotBlank() -> "$from → $to"
        else -> "Randonnée #$id"
    }
}

/**
 * Recherche de randonnées gratuite et sans inscription :
 * itinéraires balisés d'OpenStreetMap (GR, GRP, PR, boucles locales) via Overpass,
 * lieux via Nominatim, altitudes via Open-Meteo.
 */
object Trails {
    /** Waymarked Trails : service gratuit dédié aux itinéraires balisés OSM (plus fiable qu'Overpass). */
    private const val WMT = "https://hiking.waymarkedtrails.org/api/v1"

    private fun merc(lon: Double, lat: Double): Pair<Double, Double> =
        lon * 20037508.34 / 180 to Math.log(Math.tan(Math.PI / 4 + Math.toRadians(lat) / 2)) * 6378137

    private fun parseWmt(a: JSONArray): List<Trail> = (0 until a.length()).mapNotNull { i ->
        val o = a.getJSONObject(i)
        if (o.optString("type") != "relation") return@mapNotNull null
        val name = o.optString("name"); val ref = o.optString("ref")
        if (name.isBlank() && ref.isBlank()) return@mapNotNull null   // tronçons sans nom : inutiles
        val it = o.optJSONArray("itinerary")
        val from = it?.optString(0) ?: ""; val to = if (it != null && it.length() > 1) it.optString(it.length() - 1) else ""
        Trail(o.getLong("id"), name, ref, o.optString("group"), null, Double.NaN, Double.NaN, from, to, from.isNotBlank() && from == to, "")
    }

    /** Randonnées dans un rayon autour d'un point (classées par importance : GR, GRP, puis local). */
    suspend fun wmtAround(lat: Double, lon: Double, radiusM: Int): List<Trail>? = withContext(Dispatchers.IO) {
        val dLat = radiusM / 111320.0; val dLon = radiusM / (111320.0 * cos(Math.toRadians(lat)))
        val a = merc(lon - dLon, lat - dLat); val b = merc(lon + dLon, lat + dLat)
        val url = String.format(Locale.US, "%s/list/by_area?bbox=%.0f,%.0f,%.0f,%.0f&limit=100", WMT, a.first, a.second, b.first, b.second)
        val bytes = Http.getBytes(url, 25000) ?: return@withContext null
        runCatching { parseWmt(JSONObject(String(bytes)).getJSONArray("results")) }.getOrNull()
    }

    /** Recherche par nom (dans le monde entier). */
    suspend fun wmtSearch(q: String): List<Trail>? = withContext(Dispatchers.IO) {
        val bytes = Http.getBytes("$WMT/list/search?limit=60&query=" + URLEncoder.encode(q, "UTF-8"), 25000) ?: return@withContext null
        runCatching { parseWmt(JSONObject(String(bytes)).getJSONArray("results")) }.getOrNull()
    }

    class Details(val length: Double?, val ascent: Double?, val descent: Double?, val roundtrip: Boolean, val description: String, val website: String)

    suspend fun wmtDetails(id: Long): Details? = withContext(Dispatchers.IO) {
        val b = Http.getBytes("$WMT/details/relation/$id", 25000) ?: return@withContext null
        runCatching {
            val o = JSONObject(String(b))
            val tags = o.optJSONObject("tags") ?: JSONObject()
            Details(
                o.optDouble("official_length").takeIf { !it.isNaN() } ?: o.optJSONObject("route")?.optDouble("length")?.takeIf { !it.isNaN() },
                o.optDouble("ascent").takeIf { !it.isNaN() }, o.optDouble("descent").takeIf { !it.isNaN() },
                tags.optString("roundtrip") == "yes", o.optString("description"), o.optString("official_website", tags.optString("website")),
            )
        }.getOrNull()
    }

    /** Tracé GPX fourni par Waymarked Trails (morceaux déjà ordonnés). */
    private suspend fun wmtTrack(id: Long): List<TP>? = withContext(Dispatchers.IO) {
        val b = Http.getBytes("$WMT/details/relation/$id/geometry/gpx", 30000) ?: return@withContext null
        val pts = runCatching { Gpx.parse(java.io.ByteArrayInputStream(b)).second }.getOrNull() ?: return@withContext null
        if (pts.size < 2) null else pts
    }

    /** Géocodage d'un lieu (ville, massif, sommet…). */
    suspend fun geocode(q: String): Triple<Double, Double, String>? = withContext(Dispatchers.IO) {
        val url = "https://nominatim.openstreetmap.org/search?format=json&limit=1&accept-language=fr&q=" + URLEncoder.encode(q, "UTF-8")
        val b = Http.getBytes(url, 15000) ?: return@withContext null
        val a = runCatching { JSONArray(String(b)) }.getOrNull() ?: return@withContext null
        if (a.length() == 0) return@withContext null
        val o = a.getJSONObject(0)
        Triple(o.getString("lat").toDouble(), o.getString("lon").toDouble(), o.optString("display_name").substringBefore(","))
    }

    private fun parse(els: JSONArray): List<Trail> = (0 until els.length()).mapNotNull { i ->
        val e = els.getJSONObject(i)
        val t = e.optJSONObject("tags") ?: return@mapNotNull null
        val c = e.optJSONObject("center") ?: return@mapNotNull null
        // super-itinéraires (GR complets découpés en étapes) : trop longs pour la montre
        if (t.optString("type") == "superroute") return@mapNotNull null
        Trail(
            e.getLong("id"), t.optString("name"), t.optString("ref"), t.optString("network"),
            t.optString("distance").replace(",", ".").filter { it.isDigit() || it == '.' }.toDoubleOrNull()?.let { it * 1000 },
            c.getDouble("lat"), c.getDouble("lon"), t.optString("from"), t.optString("to"),
            t.optString("roundtrip") == "yes", t.optString("operator"),
        )
    }

    /** Randonnées dont le tracé passe à moins de [radiusM] du point. */
    suspend fun around(lat: Double, lon: Double, radiusM: Int, nameFilter: String? = null): List<Trail> = withContext(Dispatchers.IO) {
        val nf = nameFilter?.takeIf { it.isNotBlank() }?.let { "[\"name\"~\"${it.replace("\"", "")}\",i]" } ?: ""
        val q = String.format(
            Locale.US, "[out:json][timeout:25];relation[\"route\"~\"^(hiking|foot)$\"]%s(around:%d,%.5f,%.5f);out tags center;",
            nf, radiusM, lat, lon,
        )
        val b = Overpass.query(q, 60000)
            ?: throw IllegalStateException("recherche impossible : ${Http.lastError ?: "réseau ?"}")
        val list = parse(JSONObject(String(b)).getJSONArray("elements"))
        list.sortedBy { Geo.dist(lat, lon, it.lat, it.lon) }
    }

    /** Tracé complet d'une randonnée : morceaux mis bout à bout, puis altitudes ajoutées. */
    suspend fun track(id: Long): List<TP> = withContext(Dispatchers.IO) {
        wmtTrack(id)?.let { p -> return@withContext if (p.any { !it.ele.isNaN() }) p else addElevation(p) }
        val q = "[out:json][timeout:25];relation($id);out geom;"
        val b = Overpass.query(q, 60000)
            ?: throw IllegalStateException("tracé indisponible : ${Http.lastError ?: "réseau ?"}")
        val rel = JSONObject(String(b)).getJSONArray("elements").getJSONObject(0)
        val members = rel.optJSONArray("members") ?: JSONArray()
        val pieces = ArrayList<List<TP>>()
        for (i in 0 until members.length()) {
            val m = members.getJSONObject(i)
            if (m.optString("type") != "way") continue
            val role = m.optString("role")
            if (role.isNotEmpty() && role !in setOf("main", "forward", "backward", "route")) continue
            val g = m.optJSONArray("geometry") ?: continue
            pieces.add((0 until g.length()).map { k -> g.getJSONObject(k).let { TP(it.getDouble("lat"), it.getDouble("lon")) } })
        }
        if (pieces.isEmpty()) throw IllegalStateException("ce tracé est découpé en étapes : cherche une étape précise")
        // on enchaîne les morceaux en retournant ceux qui sont à l'envers
        val out = ArrayList<TP>(pieces[0])
        if (pieces.size > 1) {
            val p0 = pieces[0]; val p1 = pieces[1]
            val dEnd = minOf(Geo.dist(p0.last(), p1.first()), Geo.dist(p0.last(), p1.last()))
            val dStart = minOf(Geo.dist(p0.first(), p1.first()), Geo.dist(p0.first(), p1.last()))
            if (dStart < dEnd) out.reverse()
        }
        for (k in 1 until pieces.size) {
            val p = pieces[k]
            val last = out.last()
            val seg = if (Geo.dist(last, p.last()) < Geo.dist(last, p.first())) p.reversed() else p
            out.addAll(if (Geo.dist(last, seg.first()) < 1) seg.drop(1) else seg)
        }
        addElevation(out)
    }

    /** Altitudes Open-Meteo (gratuit, sans clé) sur ~300 points, interpolées entre eux. */
    private fun addElevation(pts: List<TP>): List<TP> {
        if (pts.size < 2) return pts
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
        val l = runCatching { c.getCurrentLocation(Priority.PRIORITY_BALANCED_POWER_ACCURACY, null).await() }.getOrNull()
            ?: runCatching { c.lastLocation.await() }.getOrNull()
        return l?.let { it.latitude to it.longitude }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiscoverScreen(onBack: () -> Unit, onImported: (Route) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var radius by remember { mutableStateOf(10) }
    var kind by remember { mutableStateOf("Tous") }
    var loading by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var results by remember { mutableStateOf<List<Trail>>(emptyList()) }
    var origin by remember { mutableStateOf<Pair<Double, Double>?>(null) }
    var selected by remember { mutableStateOf<Trail?>(null) }

    fun search(near: Boolean) {
        loading = true; status = null
        scope.launch {
            try {
                val here = Trails.myPosition(ctx)
                var center: Pair<Double, Double>? = null
                var nameFilter: String? = null
                var where = ""
                if (near || query.isBlank()) {
                    center = here ?: throw IllegalStateException("position introuvable : active la localisation")
                    where = "autour de toi"
                } else {
                    val place = Trails.geocode(query)
                    if (place != null) { center = place.first to place.second; where = "autour de ${place.third}" }
                    else {
                        // pas un lieu : on cherche ce nom de randonnée autour de toi
                        center = here ?: throw IllegalStateException("lieu inconnu, et position introuvable")
                        nameFilter = query; where = "« $query » près de toi"
                    }
                }
                val c = center!!
                origin = c
                var list: List<Trail>? = if (nameFilter != null) Trails.wmtSearch(nameFilter) else Trails.wmtAround(c.first, c.second, radius * 1000)
                if (list == null) {
                    // Waymarked Trails injoignable : on passe par Overpass (sans les tronçons sans nom)
                    list = Trails.around(c.first, c.second, if (nameFilter != null) 60_000 else radius * 1000, nameFilter)
                        .filter { it.name.isNotBlank() || it.ref.isNotBlank() }
                }
                results = list
                status = "${list.size} randonnée(s) $where"
            } catch (e: Exception) {
                status = e.message
            }
            loading = false
        }
    }

    val perm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> if (ok) search(true) }

    val sel = selected
    if (sel != null) {
        TrailDetail(sel, origin, onBack = { selected = null }, onImported = onImported)
        return
    }

    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(horizontal = 14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 8.dp)) {
            RoundButton("←") { onBack() }
            Spacer(Modifier.width(10.dp))
            Column {
                Text("Trouver une randonnée", style = MaterialTheme.typography.titleLarge)
                Text("Itinéraires balisés OpenStreetMap · gratuit, sans compte", fontSize = 12.sp, color = Stone)
            }
        }
        OutlinedTextField(
            value = query, onValueChange = { query = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("Lieu ou nom : Aillons, Chartreuse, GR 96…") },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { search(false) }),
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { search(false) }, modifier = Modifier.weight(1f)) { Text("🔍 Chercher") }
            FilledTonalButton(onClick = {
                if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) search(true)
                else perm.launch(Manifest.permission.ACCESS_FINE_LOCATION)
            }, modifier = Modifier.weight(1f)) { Text("📍 Autour de moi") }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(5, 10, 20, 40).forEach { r -> FilterChip(selected = radius == r, onClick = { radius = r }, label = { Text("$r km") }) }
            Spacer(Modifier.width(6.dp))
            listOf("Tous", "Boucles", "GR", "PR / local").forEach { k -> FilterChip(selected = kind == k, onClick = { kind = k }, label = { Text(k) }) }
        }
        if (loading) Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp); Spacer(Modifier.width(8.dp)); Text("Recherche…")
        }
        status?.let { Text(it, fontSize = 13.sp, color = Stone, modifier = Modifier.padding(vertical = 4.dp)) }
        val shown = results.filter {
            when (kind) {
                "Boucles" -> it.roundtrip || (it.from.isNotBlank() && it.from == it.to)
                "GR" -> it.kind.startsWith("GR")
                "PR / local" -> it.kind == "PR / local" || it.kind == "Balisé"
                else -> true
            }
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(bottom = 20.dp)) {
            items(shown, key = { it.id }) { t ->
                Card(
                    onClick = { selected = t }, modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = Color.White),
                ) {
                    Column(Modifier.padding(12.dp)) {
                        Text(t.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.height(4.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            StatChip("🥾", t.kind + if (t.ref.isNotBlank() && t.ref != t.title) " ${t.ref}" else "")
                            t.distanceTag?.let { StatChip("↔", Geo.fmtKm(it)) }
                            if (t.roundtrip) StatChip("⟲", "boucle")
                            if (!t.lat.isNaN()) origin?.let { o -> StatChip("📍", "à " + Geo.fmtKm(Geo.dist(o.first, o.second, t.lat, t.lon))) }
                        }
                        if (t.from.isNotBlank() && t.to.isNotBlank() && t.name.isNotBlank())
                            Text(if (t.from == t.to) "Boucle depuis ${t.from}" else "${t.from} → ${t.to}", fontSize = 12.sp, color = Stone)
                    }
                }
            }
        }
    }
}

@Composable
fun TrailDetail(t: Trail, origin: Pair<Double, Double>?, onBack: () -> Unit, onImported: (Route) -> Unit) {
    val ctx = LocalContext.current
    var pts by remember { mutableStateOf<List<TP>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var mapRef by remember { mutableStateOf<MapView?>(null) }
    val ov = remember { RouteOverlay() }
    DisposableEffect(Unit) { onDispose { mapRef?.onDetach() } }
    var details by remember { mutableStateOf<Trails.Details?>(null) }
    LaunchedEffect(t.id) {
        details = Trails.wmtDetails(t.id)
        try { pts = Trails.track(t.id) } catch (e: Exception) { error = e.message }
    }
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { c ->
                    MapView(c).apply {
                        setTileSource(Layer.IGN.osmdroidSource())
                        setMultiTouchControls(true)
                        zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
                        isTilesScaledToDpi = true
                        controller.setZoom(13.0)
                        controller.setCenter(org.osmdroid.util.GeoPoint(t.lat, t.lon))
                        overlays.add(ov)
                        mapRef = this
                    }
                },
                update = { mv ->
                    val p = pts
                    if (p != null && ov.points !== p) {
                        ov.points = p
                        Geo.bbox(p)?.let { b -> mv.post { mv.zoomToBoundingBox(BoundingBox(b.north, b.east, b.south, b.west), false, 90) } }
                    }
                    mv.invalidate()
                },
            )
            Row(Modifier.statusBarsPadding().padding(10.dp)) { RoundButton("←") { onBack() } }
            if (pts == null && error == null) Surface(Modifier.align(Alignment.Center), shape = RoundedCornerShape(16.dp), color = Color.White, shadowElevation = 4.dp) {
                Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 3.dp); Spacer(Modifier.width(10.dp)); Text("Chargement du tracé…")
                }
            }
        }
        Surface(shadowElevation = 12.dp, shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)) {
            Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp)) {
                Text(t.title, style = MaterialTheme.typography.titleMedium)
                Text(listOf(t.kind, t.ref, t.operator).filter { it.isNotBlank() }.distinct().joinToString(" · "), fontSize = 12.sp, color = Stone)
                error?.let { Text(it, color = Color(0xFFC92A2A)) }
                details?.description?.takeIf { it.isNotBlank() }?.let {
                    Text(it, fontSize = 13.sp, maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
                }
                val p = pts
                if (p != null) {
                    val d = Geo.length(p); val (up, down) = Geo.climb(p)
                    Spacer(Modifier.height(8.dp))
                    StatsRow(d, up, down, Effort.hours(d, up, down), Effort.level(d, up, 0), 0)
                    ElevationProfile(p)
                    origin?.let { o ->
                        val start = Geo.dist(o.first, o.second, p.first().lat, p.first().lon)
                        Text("Départ à ${Geo.fmtKm(start)} du point de recherche", fontSize = 12.sp, color = Stone)
                    }
                    if (d > 80_000) Text("Itinéraire très long : pense à n'importer qu'une étape.", fontSize = 12.sp, color = Color(0xFFE8590C))
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = onBack, modifier = Modifier.weight(1f)) { Text("Retour") }
                        Button(onClick = {
                            val r = Route(name = t.title, importedTrack = p)
                            RouteStore(ctx).save(r)
                            Toast.makeText(ctx, "Importé dans tes itinéraires", Toast.LENGTH_SHORT).show()
                            onImported(r)
                        }, modifier = Modifier.weight(1f)) { Text("Importer", fontWeight = FontWeight.Bold) }
                    }
                    Text("Données © contributeurs OpenStreetMap", fontSize = 10.sp, color = Stone, modifier = Modifier.padding(top = 6.dp))
                }
            }
        }
    }
}
