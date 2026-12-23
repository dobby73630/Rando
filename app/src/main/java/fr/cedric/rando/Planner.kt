@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package fr.cedric.rando

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Point
import android.graphics.Typeface
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.draw.clipToBounds
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch
import org.osmdroid.events.MapEventsReceiver
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.MapEventsOverlay
import org.osmdroid.views.overlay.Overlay
import org.osmdroid.views.overlay.mylocation.GpsMyLocationProvider
import org.osmdroid.views.overlay.mylocation.MyLocationNewOverlay
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.hypot
import androidx.compose.foundation.Canvas as ComposeCanvas

/** Dessine le tracé (magenta en montée, bleu en descente), les points, repères et points d'intérêt. */
class RouteOverlay : Overlay() {
    var points: List<TP> = emptyList()
    var waypoints: List<TP> = emptyList()
    var markers: List<Marker> = emptyList()
    var pois: List<Marker> = emptyList()
    var selected: Int? = null
    /** Tracé de référence (ancien trajet de la montre), en gris pointillé. */
    var reference: List<TP> = emptyList()
    private val refPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 8f; color = 0xAA6B6F68.toInt(); strokeCap = Paint.Cap.ROUND
        pathEffect = android.graphics.DashPathEffect(floatArrayOf(18f, 14f), 0f)
    }

    private fun stroke(c: Int, w: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = w; color = c; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private val casing = stroke(0xFFFFFFFF.toInt(), 15f)
    private val line = stroke(0xFFE0218A.toInt(), 9f)
    private val downLine = stroke(0xFF1C7ED6.toInt(), 9f)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }
    private val ring = stroke(0xFF2F5D3A.toInt(), 5f)
    private val selRing = stroke(0xFFFFB300.toInt(), 8f)
    private val startFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2F9E44.toInt() }
    private val endFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF222222.toInt() }
    private val num = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF2F5D3A.toInt(); textSize = 22f; textAlign = Paint.Align.CENTER; typeface = Typeface.DEFAULT_BOLD
    }
    private val emoji = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 34f; textAlign = Paint.Align.CENTER }
    private val poiEmoji = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 26f; textAlign = Paint.Align.CENTER }
    private val bubble = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xF2FFFFFF.toInt(); setShadowLayer(4f, 0f, 1f, 0x55000000) }
    private var slope = BooleanArray(0)
    private var slopeFor: List<TP>? = null

    override fun draw(c: Canvas, mapView: MapView, shadow: Boolean) {
        if (shadow) return
        val pj = mapView.projection
        val pt = Point()
        if (reference.size >= 2) {
            val rp = Path()
            reference.forEachIndexed { i, p -> pj.toPixels(GeoPoint(p.lat, p.lon), pt); if (i == 0) rp.moveTo(pt.x.toFloat(), pt.y.toFloat()) else rp.lineTo(pt.x.toFloat(), pt.y.toFloat()) }
            c.drawPath(rp, refPaint)
        }
        // points d'intérêt (sous le tracé)
        if (mapView.zoomLevelDouble >= 12) pois.forEach { m ->
            pj.toPixels(GeoPoint(m.lat, m.lon), pt)
            c.drawCircle(pt.x.toFloat(), pt.y.toFloat(), 20f, bubble)
            c.drawText(Marker.icon(m.type), pt.x.toFloat(), pt.y + 9f, poiEmoji)
        }
        if (points.size >= 2) {
            if (slopeFor !== points) { slope = Geo.slopeUp(points); slopeFor = points }
            val xs = FloatArray(points.size); val ys = FloatArray(points.size)
            points.forEachIndexed { i, p -> pj.toPixels(GeoPoint(p.lat, p.lon), pt); xs[i] = pt.x.toFloat(); ys[i] = pt.y.toFloat() }
            val all = Path().apply { moveTo(xs[0], ys[0]); for (i in 1 until xs.size) lineTo(xs[i], ys[i]) }
            c.drawPath(all, casing)
            var i = 0
            while (i < slope.size) {
                val u = slope[i]
                val path = Path().apply { moveTo(xs[i], ys[i]) }
                while (i < slope.size && slope[i] == u) { path.lineTo(xs[i + 1], ys[i + 1]); i++ }
                c.drawPath(path, if (u) line else downLine)
            }
            if (waypoints.isEmpty()) {
                c.drawCircle(xs.first(), ys.first(), 13f, startFill)
                c.drawCircle(xs.last(), ys.last(), 13f, endFill)
            }
        }
        waypoints.forEachIndexed { i, p ->
            pj.toPixels(GeoPoint(p.lat, p.lon), pt)
            val x = pt.x.toFloat(); val y = pt.y.toFloat()
            when (i) {
                0 -> { c.drawCircle(x, y, 17f, fill); c.drawCircle(x, y, 13f, startFill) }
                waypoints.lastIndex -> { c.drawCircle(x, y, 17f, fill); c.drawCircle(x, y, 13f, endFill) }
                else -> { c.drawCircle(x, y, 17f, fill); c.drawCircle(x, y, 17f, ring); c.drawText("$i", x, y + 8f, num) }
            }
            if (selected == i) c.drawCircle(x, y, 26f, selRing)
        }
        markers.forEach { m ->
            pj.toPixels(GeoPoint(m.lat, m.lon), pt)
            c.drawCircle(pt.x.toFloat(), pt.y - 30f, 26f, bubble)
            c.drawText(Marker.icon(m.type), pt.x.toFloat(), pt.y - 18f, emoji)
            c.drawCircle(pt.x.toFloat(), pt.y.toFloat(), 5f, endFill)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlannerScreen(
    initial: Route?,
    onBack: () -> Unit,
    onSave: (Route) -> Unit,
    onSendRoute: (Route) -> Unit,
    onSendZone: (BBox) -> Unit,
    /** Modification en direct d'une rando en cours : trajet de référence + départ à la position actuelle. */
    reference: List<TP> = emptyList(),
    startAt: TP? = null,
    onSendRouteOnly: ((Route) -> Unit)? = null,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val editable = initial?.editable ?: true
    val waypoints = remember { mutableStateListOf<TP>().apply { initial?.waypoints?.let { addAll(it) }; if (isEmpty()) startAt?.let { add(it) } } }
    val segments = remember { mutableStateListOf<List<TP>>().apply { initial?.segments?.let { addAll(it) } } }
    val infos = remember {
        mutableStateListOf<SegInfo>().apply {
            val si = initial?.segInfo ?: emptyList()
            addAll(if (si.size == segments.size) si else List(segments.size) { SegInfo() })
        }
    }
    val markers = remember { mutableStateListOf<Marker>().apply { initial?.markers?.let { addAll(it) } } }
    val pois = remember { mutableStateListOf<Marker>() }
    var showPois by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var follow by remember { mutableStateOf(true) }
    var layer by remember { mutableStateOf(Layer.IGN) }
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var selected by remember { mutableStateOf<Int?>(null) }
    var askName by remember { mutableStateOf<((String) -> Unit)?>(null) }
    var markerEdit by remember { mutableStateOf<Pair<Int?, Marker>?>(null) } // (index existant, repère)
    var tab by remember { mutableStateOf(0) }
    var panelOpen by remember { mutableStateOf(true) }
    var mapRef by remember { mutableStateOf<MapView?>(null) }
    val overlay = remember { RouteOverlay() }
    val myLoc = remember { mutableStateOf<MyLocationNewOverlay?>(null) }
    val routeId = remember { initial?.id ?: Route(name = "").id }

    fun build(): Route = Route(
        id = routeId,
        name = name.ifBlank { "Itinéraire" },
        created = initial?.created ?: System.currentTimeMillis(),
        waypoints = if (editable) waypoints.toList() else emptyList(),
        segments = if (editable) segments.toList() else emptyList(),
        importedTrack = if (editable) emptyList() else initial!!.importedTrack,
        segInfo = if (editable) infos.toList() else emptyList(),
        markers = markers.toList(),
    )

    // ---------- calcul des tronçons ----------
    suspend fun leg(a: TP, b: TP): RouteResult =
        if (!follow) RouteResult(listOf(a, b), SegInfo())
        else try { Router.route(a, b) } catch (e: Exception) {
            Toast.makeText(ctx, "${e.message} → ligne droite", Toast.LENGTH_SHORT).show()
            RouteResult(listOf(a, b), SegInfo())
        }

    fun launchEdit(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch { try { block() } finally { busy = false } }
    }

    fun addPoint(p: TP) = launchEdit {
        val prev = waypoints.lastOrNull()
        if (prev == null) { waypoints.add(p); return@launchEdit }
        val r = leg(prev, p)
        waypoints.add(p); segments.add(r.points); infos.add(r.info)
    }

    fun moveWaypoint(i: Int, p: TP) = launchEdit {
        val before = if (i > 0) leg(waypoints[i - 1], p) else null
        val after = if (i < waypoints.lastIndex) leg(p, waypoints[i + 1]) else null
        waypoints[i] = p
        before?.let { segments[i - 1] = it.points; infos[i - 1] = it.info }
        after?.let { segments[i] = it.points; infos[i] = it.info }
    }

    fun deleteWaypoint(i: Int) = launchEdit {
        when {
            waypoints.size <= 1 -> { waypoints.clear(); segments.clear(); infos.clear() }
            i == 0 -> { waypoints.removeAt(0); segments.removeAt(0); infos.removeAt(0) }
            i == waypoints.lastIndex -> { waypoints.removeAt(i); segments.removeAt(i - 1); infos.removeAt(i - 1) }
            else -> {
                val r = leg(waypoints[i - 1], waypoints[i + 1])
                waypoints.removeAt(i)
                segments.removeAt(i); infos.removeAt(i)
                segments[i - 1] = r.points; infos[i - 1] = r.info
            }
        }
    }

    /** Appui long sur le tracé : ajoute un point de passage à cet endroit (pour le « tirer » ailleurs ensuite). */
    fun insertOnRoute(p: TP, k: Int) = launchEdit {
        val a = leg(waypoints[k], p)
        val b = leg(p, waypoints[k + 1])
        waypoints.add(k + 1, p)
        segments[k] = a.points; infos[k] = a.info
        segments.add(k + 1, b.points); infos.add(k + 1, b.info)
        selected = k + 1
    }

    fun undo() {
        if (busy || waypoints.isEmpty()) return
        if (segments.size == waypoints.size - 1 && segments.isNotEmpty()) { segments.removeAt(segments.lastIndex); infos.removeAt(infos.lastIndex) }
        waypoints.removeAt(waypoints.lastIndex)
    }

    // ---------- tests de toucher sur la carte ----------
    fun px(mv: MapView, lat: Double, lon: Double): Point = Point().also { mv.projection.toPixels(GeoPoint(lat, lon), it) }
    fun near(mv: MapView, gp: GeoPoint, lat: Double, lon: Double, r: Float, dy: Int = 0): Boolean {
        val a = px(mv, gp.latitude, gp.longitude); val b = px(mv, lat, lon)
        return hypot((a.x - b.x).toFloat(), (a.y - b.y + dy).toFloat()) < r
    }

    fun onTap(gp: GeoPoint) {
        val mv = mapRef ?: return
        // la bulle d'un repère est dessinée 30 px au-dessus du point
        val hitMarker = markers.indexOfFirst { near(mv, gp, it.lat, it.lon, 34f, dy = 30) || near(mv, gp, it.lat, it.lon, 20f) }
        if (!editable) {
            if (hitMarker >= 0) markerEdit = hitMarker to markers[hitMarker]
            return
        }
        val hitWp = waypoints.indexOfFirst { near(mv, gp, it.lat, it.lon, 38f) }
        val sel = selected
        if (sel != null) {
            if (hitWp == sel) { selected = null; return }
            selected = null
            moveWaypoint(sel, TP(gp.latitude, gp.longitude)); return
        }
        if (hitWp >= 0) { selected = hitWp; return }
        if (hitMarker >= 0) { markerEdit = hitMarker to markers[hitMarker]; return }
        // un point d'intérêt tout près ? on s'y accroche
        val poi = if (showPois) pois.firstOrNull { near(mv, gp, it.lat, it.lon, 34f) } else null
        addPoint(if (poi != null) TP(poi.lat, poi.lon) else TP(gp.latitude, gp.longitude))
    }

    fun onLongPress(gp: GeoPoint) {
        val mv = mapRef ?: return
        if (editable && segments.isNotEmpty() && segments.size == waypoints.size - 1) {
            // tronçon le plus proche du doigt
            var best = Float.MAX_VALUE; var bk = -1
            val tap = px(mv, gp.latitude, gp.longitude)
            segments.forEachIndexed { k, seg ->
                seg.forEach { p ->
                    val q = px(mv, p.lat, p.lon)
                    val d = hypot((q.x - tap.x).toFloat(), (q.y - tap.y).toFloat())
                    if (d < best) { best = d; bk = k }
                }
            }
            if (bk >= 0 && best < 36f) { insertOnRoute(TP(gp.latitude, gp.longitude), bk); return }
        }
        markerEdit = null to Marker(gp.latitude, gp.longitude, "eau")
    }

    fun loadPois() {
        val mv = mapRef ?: return
        if (mv.zoomLevelDouble < 11) { Toast.makeText(ctx, "Zoome davantage pour afficher les points d'intérêt", Toast.LENGTH_SHORT).show(); return }
        val bb = mv.boundingBox
        scope.launch {
            try {
                val list = Pois.fetch(BBox(bb.latSouth, bb.lonWest, bb.latNorth, bb.lonEast))
                pois.clear(); pois.addAll(list)
                Toast.makeText(ctx, "${list.size} points d'intérêt (eau, refuges, sommets…)", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) { Toast.makeText(ctx, e.message, Toast.LENGTH_SHORT).show() }
        }
    }

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) myLoc.value?.enableMyLocation()
    }
    LaunchedEffect(Unit) {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            permLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }
    DisposableEffect(Unit) { onDispose { mapRef?.onDetach() } }

    val points: List<TP> = if (editable) segments.flatMapIndexed { i, s -> if (i == 0) s else s.drop(1) } else initial!!.importedTrack
    val dist = Geo.length(points)
    val (up, down) = Geo.climb(points)
    val hours = Effort.hours(dist, up, down)
    val sac = if (editable) infos.maxOfOrNull { it.sac } ?: 0 else 0
    val level = if (points.size >= 2) Effort.level(dist, up, sac) else null
    val sel = selected

    Column(Modifier.fillMaxSize()) {
        // ---------- carte ----------
        Box(Modifier.weight(1f).fillMaxWidth()) {
            AndroidView(
                modifier = Modifier.fillMaxSize().clipToBounds(),
                factory = { c ->
                    MapView(c).apply {
                        setTileSource(layer.osmdroidSource())
                        setMultiTouchControls(true)
                        zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
                        isTilesScaledToDpi = true
                        controller.setZoom(12.0)
                        controller.setCenter(GeoPoint(45.57, 5.93))
                        overlays.add(MapEventsOverlay(object : MapEventsReceiver {
                            override fun singleTapConfirmedHelper(p: GeoPoint): Boolean { onTap(p); return true }
                            override fun longPressHelper(p: GeoPoint): Boolean { onLongPress(p); return true }
                        }))
                        overlays.add(overlay)
                        val ml = MyLocationNewOverlay(GpsMyLocationProvider(c), this)
                        overlays.add(ml)
                        myLoc.value = ml
                        if (ContextCompat.checkSelfPermission(c, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                            ml.enableMyLocation()
                        }
                        val b = Geo.bbox(initial?.points?.takeIf { it.isNotEmpty() } ?: (reference + listOfNotNull(startAt)))
                        if (b != null) post { zoomToBoundingBox(BoundingBox(b.north, b.east, b.south, b.west), false, 120) }
                        else ml.runOnFirstFix { post { ml.myLocation?.let { controller.animateTo(it) } } }
                        mapRef = this
                    }
                },
                update = { mv ->
                    overlay.points = points
                    overlay.waypoints = waypoints.toList()
                    overlay.markers = markers.toList()
                    overlay.pois = if (showPois) pois.toList() else emptyList()
                    overlay.selected = selected
                    overlay.reference = reference
                    mv.invalidate()
                },
            )
            if (busy) {
                Surface(Modifier.align(Alignment.Center), shape = CircleShape, color = Color.White, shadowElevation = 4.dp) {
                    CircularProgressIndicator(Modifier.padding(10.dp).size(32.dp), strokeWidth = 3.dp)
                }
            }
            // ---------- barre flottante du haut ----------
            Row(
                Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RoundButton("←") { onBack() }
                Spacer(Modifier.width(8.dp))
                Surface(shape = RoundedCornerShape(50), color = Color.White.copy(alpha = 0.95f), shadowElevation = 3.dp, modifier = Modifier.weight(1f)) {
                    Text(
                        name.ifBlank { if (initial == null) "Nouvel itinéraire" else "Itinéraire" },
                        Modifier.padding(horizontal = 14.dp, vertical = 12.dp), fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Column(
                Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(top = 64.dp, end = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.End,
            ) {
                RoundButton(if (layer == Layer.IGN) "IGN" else "OTM") {
                    layer = if (layer == Layer.IGN) Layer.OTM else Layer.IGN
                    mapRef?.setTileSource(layer.osmdroidSource())
                }
                RoundButton("💧", active = showPois) {
                    showPois = !showPois
                    if (showPois) loadPois()
                }
                RoundButton("◎") {
                    val loc = myLoc.value?.myLocation
                    if (loc != null) mapRef?.controller?.animateTo(loc)
                    else Toast.makeText(ctx, "Position pas encore trouvée", Toast.LENGTH_SHORT).show()
                }
            }
            // ---------- aide contextuelle ----------
            val hint = when {
                sel != null -> "Point ${sel + 1} sélectionné : touche la carte pour le déplacer"
                editable && waypoints.isEmpty() -> "Touche la carte pour poser le départ"
                editable && waypoints.size <= 2 -> "Appui long sur le tracé : nouveau point · ailleurs : repère"
                else -> null
            }
            if (hint != null) {
                Surface(
                    Modifier.align(Alignment.BottomCenter).padding(10.dp),
                    shape = RoundedCornerShape(50), color = ForestDark.copy(alpha = 0.88f),
                ) { Text(hint, Modifier.padding(horizontal = 14.dp, vertical = 8.dp), color = Color.White, fontSize = 13.sp) }
            }
        }

        // ---------- panneau du bas ----------
        Surface(shadowElevation = 12.dp, shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 14.dp)) {
                Box(Modifier.fillMaxWidth().clickable { panelOpen = !panelOpen }.padding(top = 8.dp, bottom = 4.dp), contentAlignment = Alignment.Center) {
                    Box(Modifier.width(40.dp).height(5.dp).clip(RoundedCornerShape(3.dp)).background(Color(0xFFD0CCC2)))
                }
                Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    androidx.compose.foundation.layout.FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        StatChip("↔", Geo.fmtKm(dist))
                        StatChip("↗", "${up.toInt()} m", tint = UpColor.copy(alpha = 0.12f))
                        StatChip("↘", "${down.toInt()} m", tint = DownColor.copy(alpha = 0.12f))
                        StatChip("⏱", Effort.fmt(hours))
                        if (level != null) DifficultyBadge(level, sac)
                    }

                }

                if (sel != null && editable) {
                    Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { selected = null }, modifier = Modifier.weight(1f)) { Text("Garder") }
                        Button(
                            onClick = { selected = null; deleteWaypoint(sel) },
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC92A2A)),
                        ) { Text("Supprimer le point") }
                    }
                }

                if (panelOpen && points.size >= 2) {
                    TabRow(selectedTabIndex = tab, containerColor = Color.Transparent, modifier = Modifier.padding(top = 4.dp)) {
                        Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Profil") })
                        Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("Terrain") })
                        Tab(selected = tab == 2, onClick = { tab = 2 }, text = { Text("Météo") })
                    }
                    Box(Modifier.fillMaxWidth().heightIn(max = 230.dp).verticalScroll(rememberScrollState())) {
                        when (tab) {
                            0 -> ElevationProfile(points)
                            1 -> Column {
                                val ways = SegInfo.merge(infos.map { it.ways })
                                val surf = SegInfo.merge(infos.map { it.surfaces })
                                if (!editable || ways.isEmpty()) Text(
                                    "Détail disponible pour les tracés calculés sur les sentiers.",
                                    fontSize = 13.sp, color = Stone, modifier = Modifier.padding(8.dp),
                                ) else {
                                    TerrainBar("Types de chemin", ways)
                                    TerrainBar("Revêtement", surf)
                                    if (sac > 0) Text(
                                        "Passage le plus difficile : T$sac (${sacName(sac)})",
                                        fontSize = 13.sp, modifier = Modifier.padding(vertical = 4.dp),
                                    )
                                }
                            }
                            else -> WeatherPanel(points)
                        }
                    }
                }

                Row(
                    Modifier.fillMaxWidth().padding(top = 6.dp).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (editable) {
                        FilterChip(selected = follow, onClick = { follow = !follow }, label = { Text(if (follow) "✓ Sentiers" else "Ligne droite") })
                        FilterChip(selected = false, onClick = { undo() }, label = { Text("↶ Annuler") })
                        FilterChip(selected = false, onClick = { if (waypoints.size >= 2) addPoint(waypoints.first()) }, label = { Text("⟲ Boucler") })
                        FilterChip(selected = false, onClick = { if (!busy) { waypoints.clear(); segments.clear(); infos.clear(); selected = null } }, label = { Text("Effacer") })
                    }
                    if (onSendRouteOnly == null) FilterChip(selected = false, onClick = {
                        val bb = mapRef?.boundingBox ?: return@FilterChip
                        onSendZone(BBox(bb.latSouth, bb.lonWest, bb.latNorth, bb.lonEast))
                    }, label = { Text("🗺 Carte affichée → montre") })
                }
                val pad = androidx.compose.foundation.layout.PaddingValues(horizontal = 6.dp, vertical = 10.dp)
                if (onSendRouteOnly != null) {
                    // rando en cours : on renvoie juste le trajet, la montre garde sa carte
                    Button(onClick = {
                        if (points.size < 2) { Toast.makeText(ctx, "Trace d'abord le nouveau trajet", Toast.LENGTH_SHORT).show(); return@Button }
                        onSendRouteOnly(build().copy(name = name.ifBlank { "Nouveau trajet" }))
                    }, modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp).height(52.dp)) {
                        Text("Envoyer ce trajet à la montre ⌚", fontWeight = FontWeight.Bold)
                    }
                } else Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        if (points.size < 2 && markers.isEmpty()) { Toast.makeText(ctx, "Trace d'abord un itinéraire", Toast.LENGTH_SHORT).show(); return@OutlinedButton }
                        if (name.isBlank()) askName = { n -> name = n; onSave(build()) } else onSave(build())
                    }, modifier = Modifier.weight(1f).height(48.dp), contentPadding = pad) { Text("Enregistrer", maxLines = 1, fontSize = 15.sp) }
                    Button(onClick = {
                        if (points.size < 2) { Toast.makeText(ctx, "Trace d'abord un itinéraire", Toast.LENGTH_SHORT).show(); return@Button }
                        if (name.isBlank()) askName = { n -> name = n; onSendRoute(build()) } else onSendRoute(build())
                    }, modifier = Modifier.weight(1.3f).height(48.dp), contentPadding = pad) { Text("⌚ Envoyer", maxLines = 1, fontSize = 15.sp, fontWeight = FontWeight.Bold) }
                }
            }
        }
    }

    askName?.let { cb ->
        var tmp by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { askName = null },
            title = { Text("Nom de l'itinéraire") },
            text = { OutlinedTextField(value = tmp, onValueChange = { tmp = it }, singleLine = true, placeholder = { Text("ex. Tour du Revard") }) },
            confirmButton = { TextButton(onClick = { askName = null; cb(tmp.ifBlank { "Itinéraire" }) }) { Text("OK") } },
            dismissButton = { TextButton(onClick = { askName = null }) { Text("Annuler") } },
        )
    }

    markerEdit?.let { (idx, m) ->
        var type by remember(m) { mutableStateOf(m.type) }
        var label by remember(m) { mutableStateOf(m.name) }
        AlertDialog(
            onDismissRequest = { markerEdit = null },
            title = { Text(if (idx == null) "Nouveau repère" else "Repère") },
            text = {
                Column {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("eau", "bivouac", "rdv", "photo", "repas", "danger", "refuge", "vue", "autre").forEach { t ->
                            FilterChip(selected = type == t, onClick = { type = t }, label = { Text("${Marker.icon(t)} ${Marker.label(t)}") })
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(value = label, onValueChange = { label = it }, singleLine = true, label = { Text("Nom (facultatif)") })
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val nm = m.copy(type = type, name = label.trim())
                    if (idx == null) markers.add(nm) else markers[idx] = nm
                    markerEdit = null
                }) { Text("OK") }
            },
            dismissButton = {
                if (idx != null) TextButton(onClick = { markers.removeAt(idx); markerEdit = null }) { Text("Supprimer", color = Color(0xFFC92A2A)) }
                else TextButton(onClick = { markerEdit = null }) { Text("Annuler") }
            },
        )
    }
}

fun sacName(sac: Int) = when (sac) {
    1 -> "randonnée"; 2 -> "randonnée en montagne"; 3 -> "randonnée exigeante"
    4 -> "randonnée alpine"; 5 -> "alpine exigeante"; else -> "alpine difficile"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RoundButton(label: String, active: Boolean = false, onClick: () -> Unit) {
    Surface(
        onClick = onClick, shape = CircleShape, shadowElevation = 3.dp,
        color = if (active) Forest else Color.White.copy(alpha = 0.95f),
        modifier = Modifier.size(46.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(label, fontWeight = FontWeight.Bold, fontSize = if (label.length > 2) 12.sp else 17.sp, color = if (active) Color.White else ForestDark)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WeatherPanel(points: List<TP>) {
    // départ : aujourd'hui / demain / après-demain, à l'heure choisie
    var day by remember { mutableStateOf(0) }
    var hour by remember { mutableStateOf(Calendar.getInstance().get(Calendar.HOUR_OF_DAY).let { if (it >= 20) 8 else it + 1 }) }
    var data by remember { mutableStateOf<List<Weather.Point>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    fun startMs(): Long = Calendar.getInstance().apply {
        add(Calendar.DAY_OF_YEAR, day); set(Calendar.HOUR_OF_DAY, hour); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0)
    }.timeInMillis
    LaunchedEffect(day, hour, points.size) {
        loading = true; error = null
        try { data = Weather.along(points, startMs()) } catch (e: Exception) { error = e.message; data = null }
        loading = false
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            listOf("Aujourd'hui", "Demain", "Après-dem.").forEachIndexed { i, l ->
                FilterChip(selected = day == i, onClick = { day = i }, label = { Text(l, fontSize = 12.sp) })
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Départ", fontSize = 13.sp, color = Stone)
            TextButton(onClick = { if (hour > 4) hour-- }) { Text("−", fontSize = 18.sp) }
            Text("$hour h 00", fontWeight = FontWeight.Bold)
            TextButton(onClick = { if (hour < 21) hour++ }) { Text("+", fontSize = 18.sp) }
            if (loading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        }
        error?.let { Text(it, fontSize = 13.sp, color = Color(0xFFC92A2A)) }
        val tf = remember { SimpleDateFormat("HH:mm", Locale.FRANCE) }
        data?.forEach { w ->
            Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(tf.format(Date(w.time)), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.width(46.dp))
                Text(String.format(Locale.FRANCE, "km %.1f", w.km), fontSize = 12.sp, color = Stone, modifier = Modifier.width(56.dp))
                Text(Weather.icon(w.code), fontSize = 18.sp, modifier = Modifier.width(30.dp))
                Text("${w.temp.toInt()}°", fontWeight = FontWeight.Bold, modifier = Modifier.width(36.dp))
                Text("💧${w.rainProb}%", fontSize = 12.sp, color = if (w.rainProb >= 50) DownColor else Stone, modifier = Modifier.width(54.dp))
                Text(
                    "💨${w.wind.toInt()}${if (w.gust > w.wind + 15) "/${w.gust.toInt()}" else ""} km/h", fontSize = 12.sp,
                    color = if (w.gust >= 60) Color(0xFFC92A2A) else Stone,
                )
            }
        }
        Text("Prévisions Open-Meteo à l'heure de passage estimée.", fontSize = 11.sp, color = Stone)
    }
}

@Composable
fun ElevationProfile(points: List<TP>) {
    val data = remember(points) {
        val out = ArrayList<Pair<Double, Double>>()
        var d = 0.0
        points.forEachIndexed { i, p ->
            if (i > 0) d += Geo.dist(points[i - 1], p)
            if (!p.ele.isNaN()) out.add(d to p.ele)
        }
        out
    }
    if (data.size < 2) {
        Text("Pas d'altitude pour ce tracé.", fontSize = 13.sp, color = Stone, modifier = Modifier.padding(8.dp))
        return
    }
    val up = remember(points) { Geo.slopeUp(points.filter { !it.ele.isNaN() }) }
    val minE = data.minOf { it.second }; val maxE = data.maxOf { it.second }
    val total = data.last().first.coerceAtLeast(1.0)
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
    Box(Modifier.fillMaxWidth().height(120.dp)) {
        ComposeCanvas(Modifier.fillMaxSize().padding(start = 48.dp, end = 4.dp, top = 8.dp, bottom = 4.dp)) {
            val range = (maxE - minE).coerceAtLeast(20.0)
            fun x(dd: Double) = (dd / total * size.width).toFloat()
            fun y(e: Double) = (size.height - (e - minE) / range * size.height).toFloat()
            val fill = androidx.compose.ui.graphics.Path().apply {
                moveTo(0f, size.height)
                data.forEach { (dd, e) -> lineTo(x(dd), y(e)) }
                lineTo(size.width, size.height); close()
            }
            drawPath(fill, Moss)
            for (i in 1 until data.size) {
                val u = up.getOrElse(i - 1) { true }
                drawLine(
                    if (u) UpColor else DownColor, Offset(x(data[i - 1].first), y(data[i - 1].second)),
                    Offset(x(data[i].first), y(data[i].second)), strokeWidth = 4f,
                )
            }
            drawLine(Color.LightGray, Offset(0f, size.height), Offset(size.width, size.height))
        }
        Text("${maxE.toInt()} m", fontSize = 11.sp, color = Stone, modifier = Modifier.align(Alignment.TopStart))
        Text("${minE.toInt()} m", fontSize = 11.sp, color = Stone, modifier = Modifier.align(Alignment.BottomStart))
    }
    // échelle des distances sous la courbe (plus jamais par-dessus)
    Row(Modifier.fillMaxWidth().padding(start = 48.dp, end = 4.dp, top = 2.dp)) {
        Text("0", fontSize = 11.sp, color = Stone)
        Spacer(Modifier.weight(1f))
        Text(Geo.fmtKm(total / 2), fontSize = 11.sp, color = Stone)
        Spacer(Modifier.weight(1f))
        Text(Geo.fmtKm(total), fontSize = 11.sp, color = Stone)
    }
    }
}
