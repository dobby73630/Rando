package fr.cedric.rando

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Point
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas as ComposeCanvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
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

/** Dessine le tracé (magenta façon GPS de rando) et les points de passage. */
class RouteOverlay : Overlay() {
    var points: List<TP> = emptyList()
    var waypoints: List<TP> = emptyList()

    private val casing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 14f; color = 0xFFFFFFFF.toInt()
        strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 8f; color = 0xFFE0218A.toInt()
        strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private val downLine = Paint(line).apply { color = 0xFF1C7ED6.toInt() }
    private var slope = BooleanArray(0)
    private var slopeFor: List<TP>? = null
    private val dotFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }
    private val dotRing = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 5f; color = 0xFF2F5D3A.toInt() }
    private val startFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2F9E44.toInt() }
    private val endFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFD9480F.toInt() }

    override fun draw(c: Canvas, mapView: MapView, shadow: Boolean) {
        if (shadow) return
        val pj = mapView.projection
        val pt = Point()
        if (points.size >= 2) {
            if (slopeFor !== points) { slope = Geo.slopeUp(points); slopeFor = points }
            val xs = FloatArray(points.size); val ys = FloatArray(points.size)
            points.forEachIndexed { i, p -> pj.toPixels(GeoPoint(p.lat, p.lon), pt); xs[i] = pt.x.toFloat(); ys[i] = pt.y.toFloat() }
            val all = Path().apply { moveTo(xs[0], ys[0]); for (i in 1 until xs.size) lineTo(xs[i], ys[i]) }
            c.drawPath(all, casing)
            // tronçons qui montent en magenta, qui descendent en bleu
            var i = 0
            while (i < slope.size) {
                val u = slope[i]
                val path = Path().apply { moveTo(xs[i], ys[i]) }
                while (i < slope.size && slope[i] == u) { path.lineTo(xs[i + 1], ys[i + 1]); i++ }
                c.drawPath(path, if (u) line else downLine)
            }
        }
        waypoints.forEachIndexed { i, p ->
            pj.toPixels(GeoPoint(p.lat, p.lon), pt)
            val fill = when (i) { 0 -> startFill; waypoints.lastIndex -> endFill; else -> dotFill }
            c.drawCircle(pt.x.toFloat(), pt.y.toFloat(), 14f, fill)
            c.drawCircle(pt.x.toFloat(), pt.y.toFloat(), 14f, dotRing)
        }
        if (waypoints.isEmpty() && points.size >= 2) {
            pj.toPixels(GeoPoint(points.first().lat, points.first().lon), pt)
            c.drawCircle(pt.x.toFloat(), pt.y.toFloat(), 12f, startFill)
            pj.toPixels(GeoPoint(points.last().lat, points.last().lon), pt)
            c.drawCircle(pt.x.toFloat(), pt.y.toFloat(), 12f, endFill)
        }
    }
}

@Composable
fun PlannerScreen(
    initial: Route?,
    onBack: () -> Unit,
    onSave: (Route) -> Unit,
    onSendRoute: (Route) -> Unit,
    onSendZone: (BBox) -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val editable = initial?.editable ?: true
    val waypoints = remember { mutableStateListOf<TP>().apply { initial?.waypoints?.let { addAll(it) } } }
    val segments = remember { mutableStateListOf<List<TP>>().apply { initial?.segments?.let { addAll(it) } } }
    val busy = remember { mutableStateOf(false) }
    val follow = remember { mutableStateOf(true) }
    var layer by remember { mutableStateOf(Layer.IGN) }
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var askName by remember { mutableStateOf<((String) -> Unit)?>(null) }
    var mapRef by remember { mutableStateOf<MapView?>(null) }
    val overlay = remember { RouteOverlay() }
    val myLoc = remember { mutableStateOf<MyLocationNewOverlay?>(null) }

    fun current(): Route = Route(
        id = initial?.id ?: Route(name = "").id,
        name = name.ifBlank { "Itinéraire" },
        created = initial?.created ?: System.currentTimeMillis(),
        waypoints = if (editable) waypoints.toList() else emptyList(),
        segments = if (editable) segments.toList() else emptyList(),
        importedTrack = if (editable) emptyList() else initial!!.importedTrack,
    )
    val routeId = remember { initial?.id ?: Route(name = "").id }
    fun build(): Route = current().copy(id = routeId)

    fun addPoint(p: TP) {
        if (!editable || busy.value) return
        val prev = waypoints.lastOrNull()
        waypoints.add(p)
        if (prev == null) return
        if (!follow.value) { segments.add(listOf(prev, p)); return }
        busy.value = true
        scope.launch {
            val seg = try {
                Router.route(prev, p)
            } catch (e: Exception) {
                Toast.makeText(ctx, "${e.message} → ligne droite", Toast.LENGTH_SHORT).show()
                listOf(prev, p)
            }
            segments.add(seg)
            busy.value = false
        }
    }

    fun undo() {
        if (busy.value || waypoints.isEmpty()) return
        if (segments.size == waypoints.size - 1 && segments.isNotEmpty()) segments.removeAt(segments.lastIndex)
        waypoints.removeAt(waypoints.lastIndex)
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

    Column(Modifier.fillMaxSize()) {
        // ---- barre du haut ----
        Surface(color = Green) {
            Row(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onBack) { Text("←", color = Color.White, fontSize = 22.sp) }
                Column(Modifier.weight(1f)) {
                    Text(name.ifBlank { if (initial == null) "Nouvel itinéraire" else "Itinéraire" }, color = Color.White, fontWeight = FontWeight.Bold)
                    Text("${Geo.fmtKm(dist)} · D+ ${up.toInt()} m · D- ${down.toInt()} m", color = Color.White, fontSize = 13.sp)
                }
                TextButton(onClick = {
                    layer = if (layer == Layer.IGN) Layer.OTM else Layer.IGN
                    mapRef?.setTileSource(layer.osmdroidSource())
                }) { Text(if (layer == Layer.IGN) "IGN" else "OTM", color = Color.White) }
            }
        }

        // ---- carte ----
        Box(Modifier.weight(1f).fillMaxWidth()) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { c ->
                    MapView(c).apply {
                        setTileSource(layer.osmdroidSource())
                        setMultiTouchControls(true)
                        zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
                        isTilesScaledToDpi = true
                        controller.setZoom(12.0)
                        controller.setCenter(GeoPoint(45.57, 5.93))
                        overlays.add(MapEventsOverlay(object : MapEventsReceiver {
                            override fun singleTapConfirmedHelper(p: GeoPoint): Boolean { addPoint(TP(p.latitude, p.longitude)); return true }
                            override fun longPressHelper(p: GeoPoint): Boolean = false
                        }))
                        overlays.add(overlay)
                        val ml = MyLocationNewOverlay(GpsMyLocationProvider(c), this)
                        overlays.add(ml)
                        myLoc.value = ml
                        if (ContextCompat.checkSelfPermission(c, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                            ml.enableMyLocation()
                        }
                        val init = initial?.points ?: emptyList()
                        Geo.bbox(init)?.let { b ->
                            post { zoomToBoundingBox(BoundingBox(b.north, b.east, b.south, b.west), false, 80) }
                        }
                        mapRef = this
                    }
                },
                update = { mv ->
                    overlay.points = points
                    overlay.waypoints = waypoints.toList()
                    mv.invalidate()
                },
            )
            if (busy.value) {
                CircularProgressIndicator(Modifier.align(Alignment.Center).size(40.dp))
            }
            Surface(
                modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
                shape = MaterialTheme.shapes.medium, color = Color.White.copy(alpha = 0.9f), shadowElevation = 3.dp,
            ) {
                TextButton(onClick = {
                    val loc = myLoc.value?.myLocation
                    if (loc != null) mapRef?.controller?.animateTo(loc)
                    else Toast.makeText(ctx, "Position pas encore trouvée", Toast.LENGTH_SHORT).show()
                }) { Text("◎ Moi") }
            }
            if (editable && waypoints.isEmpty()) {
                Surface(
                    modifier = Modifier.align(Alignment.TopStart).padding(8.dp),
                    shape = MaterialTheme.shapes.medium, color = Color.White.copy(alpha = 0.9f),
                ) { Text("Touche la carte pour poser le départ", Modifier.padding(8.dp), fontSize = 13.sp) }
            }
        }

        // ---- profil altimétrique ----
        if (points.size >= 2 && points.any { !it.ele.isNaN() }) ElevationProfile(points)

        // ---- outils ----
        Surface(shadowElevation = 6.dp) {
            Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 4.dp)) {
                if (editable) {
                    Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                        TextButton(onClick = { undo() }) { Text("↶ Annuler") }
                        TextButton(onClick = { waypoints.firstOrNull()?.let { addPoint(it) } }, enabled = waypoints.size >= 2) { Text("⟲ Boucle") }
                        TextButton(onClick = { follow.value = !follow.value }) {
                            Text(if (follow.value) "✓ Sentiers" else "✗ Ligne droite")
                        }
                        TextButton(onClick = { if (!busy.value) { waypoints.clear(); segments.clear() } }) { Text("Effacer") }
                    }
                }
                Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                    TextButton(onClick = {
                        val bb = mapRef?.boundingBox ?: return@TextButton
                        onSendZone(BBox(bb.latSouth, bb.lonWest, bb.latNorth, bb.lonEast))
                    }) { Text("Zone visible → ⌚") }
                    if (editable) {
                        TextButton(onClick = {
                            if (points.size < 2) return@TextButton
                            if (name.isBlank()) askName = { n -> name = n; onSave(build()) } else onSave(build())
                        }) { Text("Enregistrer") }
                    }
                    TextButton(onClick = {
                        if (points.size < 2) {
                            Toast.makeText(ctx, "Trace d'abord un itinéraire", Toast.LENGTH_SHORT).show(); return@TextButton
                        }
                        if (name.isBlank()) askName = { n -> name = n; onSendRoute(build()) } else onSendRoute(build())
                    }) { Text("Tracé → ⌚", fontWeight = FontWeight.Bold) }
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
    if (data.size < 2) return
    val minE = data.minOf { it.second }; val maxE = data.maxOf { it.second }
    val total = data.last().first.coerceAtLeast(1.0)
    Box(Modifier.fillMaxWidth().height(80.dp).background(Color(0xFFF4F1E8))) {
        ComposeCanvas(Modifier.fillMaxSize().padding(start = 40.dp, end = 8.dp, top = 6.dp, bottom = 6.dp)) {
            val range = (maxE - minE).coerceAtLeast(20.0)
            val path = androidx.compose.ui.graphics.Path()
            data.forEachIndexed { i, (dd, e) ->
                val x = (dd / total * size.width).toFloat()
                val y = (size.height - (e - minE) / range * size.height).toFloat()
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            val fill = androidx.compose.ui.graphics.Path().apply {
                addPath(path); lineTo(size.width, size.height); lineTo(0f, size.height); close()
            }
            drawPath(fill, Color(0x552F5D3A))
            drawPath(path, Green, style = Stroke(width = 3f))
            drawLine(Color.Gray, Offset(0f, size.height), Offset(size.width, size.height))
        }
        Text("${maxE.toInt()} m", fontSize = 10.sp, modifier = Modifier.align(Alignment.TopStart).padding(2.dp))
        Text("${minE.toInt()} m", fontSize = 10.sp, modifier = Modifier.align(Alignment.BottomStart).padding(2.dp))
    }
}
