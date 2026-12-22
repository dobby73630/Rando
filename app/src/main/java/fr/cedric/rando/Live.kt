package fr.cedric.rando

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Point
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.draw.clipToBounds
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Overlay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

const val PATH_LIVE = "/rando-live"
const val PATH_LIVE_END = "/rando-live-end"
const val PATH_LIVE_REQ = "/rando-live-req"
const val PATH_NEW_ROUTE = "/rando-newroute"

/** Rando en cours sur la montre, répliquée sur le téléphone. */
class LiveState(
    val name: String, val time: Long, val lat: Double, val lon: Double, val alt: Double?,
    val elapsed: Long, val walked: Double, val ascent: Double, val descent: Double, val kcal: Double,
    val bpm: Int?, val remaining: Double?, val eta: Long?, val route: List<TP>, val crumb: List<TP>,
) {
    val fresh get() = System.currentTimeMillis() - time < 3 * 60_000
}

object LiveHike {
    val state = MutableStateFlow<LiveState?>(null)
    private var route: List<TP> = emptyList()
    private var crumb: List<TP> = emptyList()

    private fun pts(a: JSONArray?): List<TP>? = a?.let {
        (0 until it.length()).map { i ->
            val p = it.getJSONArray(i)
            TP(p.getDouble(0), p.getDouble(1), if (p.length() > 2) p.getDouble(2) else Double.NaN)
        }
    }

    fun onMessage(data: ByteArray) {
        val o = runCatching { JSONObject(String(data)) }.getOrNull() ?: return
        pts(o.optJSONArray("route"))?.let { route = it }
        pts(o.optJSONArray("crumb"))?.let { crumb = it }
        state.value = LiveState(
            o.optString("name", "Rando"), System.currentTimeMillis(), o.getDouble("lat"), o.getDouble("lon"),
            if (o.has("alt")) o.getDouble("alt") else null, o.optLong("elapsed"), o.optDouble("walked"),
            o.optDouble("ascent"), o.optDouble("descent"), o.optDouble("kcal"),
            if (o.has("bpm")) o.getInt("bpm") else null, if (o.has("remaining")) o.getDouble("remaining") else null,
            if (o.has("eta")) o.getLong("eta") else null, route, crumb,
        )
    }

    fun onEnd() { state.value = null; route = emptyList(); crumb = emptyList() }

    /** Demande à la montre un état complet tout de suite (à l'ouverture de l'appli). */
    fun request(ctx: Context) {
        Wearable.getNodeClient(ctx).connectedNodes.addOnSuccessListener { nodes ->
            nodes.forEach { Wearable.getMessageClient(ctx).sendMessage(it.id, PATH_LIVE_REQ, ByteArray(0)) }
        }
    }

    /** Envoie un nouveau trajet à la montre, sans recharger la carte (la montre garde ses tuiles). */
    fun sendRoute(ctx: Context, r: Route, onDone: (Boolean) -> Unit) {
        val src = r.points
        val step = maxOf(1, src.size / 2500)
        val a = JSONArray()
        src.forEachIndexed { i, p ->
            if (i % step == 0 || i == src.lastIndex) a.put(JSONArray().apply {
                put(Math.round(p.lat * 1e5) / 1e5); put(Math.round(p.lon * 1e5) / 1e5)
                if (!p.ele.isNaN()) put(Math.round(p.ele))
            })
        }
        // horodaté : la montre ne l'applique qu'une fois, qu'il arrive par message ou par donnée synchronisée
        val json = JSONObject().put("name", r.name).put("pts", a).put("t", System.currentTimeMillis()).toString()
        val data = json.toByteArray()
        // donnée synchronisée : livrée même si la montre est momentanément hors de portée
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch { WatchSync.putLiveRoute(ctx, json) }
        Wearable.getNodeClient(ctx).connectedNodes.addOnSuccessListener { nodes ->
            if (nodes.isEmpty()) { onDone(false); return@addOnSuccessListener }
            nodes.forEach { Wearable.getMessageClient(ctx).sendMessage(it.id, PATH_NEW_ROUTE, data) }
            onDone(true)
        }.addOnFailureListener { onDone(false) }
    }
}

/** Trace réellement parcourue + position, sur la carte du téléphone. */
class CrumbOverlay : Overlay() {
    var crumb: List<TP> = emptyList()
    var here: TP? = null
    private val casing = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 12f; color = 0xDDFFFFFF.toInt(); strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val line = Paint(casing).apply { strokeWidth = 7f; color = 0xFF343A40.toInt() }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF1C7ED6.toInt() }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }

    override fun draw(c: Canvas, mapView: MapView, shadow: Boolean) {
        if (shadow) return
        val pj = mapView.projection; val pt = Point()
        if (crumb.size >= 2) {
            val p = Path()
            crumb.forEachIndexed { i, t -> pj.toPixels(GeoPoint(t.lat, t.lon), pt); if (i == 0) p.moveTo(pt.x.toFloat(), pt.y.toFloat()) else p.lineTo(pt.x.toFloat(), pt.y.toFloat()) }
            c.drawPath(p, casing); c.drawPath(p, line)
        }
        here?.let { h ->
            pj.toPixels(GeoPoint(h.lat, h.lon), pt)
            c.drawCircle(pt.x.toFloat(), pt.y.toFloat(), 20f, ring); c.drawCircle(pt.x.toFloat(), pt.y.toFloat(), 14f, dot)
        }
    }
}

@Composable
fun LiveCard(s: LiveState, onOpen: () -> Unit) {
    Surface(onClick = onOpen, shape = RoundedCornerShape(16.dp), color = Forest, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("⌚", fontSize = 26.sp)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text("Rando en cours · ${s.name}", color = Color.White, fontWeight = FontWeight.Bold)
                Text(
                    "${Geo.fmtKm(s.walked)} · ${fmtDuration(s.elapsed)} · ↗ ${s.ascent.toInt()} m" + (s.bpm?.let { " · ♥ $it" } ?: ""),
                    color = Color.White.copy(alpha = 0.9f), fontSize = 13.sp,
                )
            }
            Text("Suivre ›", color = Color.White, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
fun LiveScreen(onBack: () -> Unit, onEdit: (LiveState) -> Unit) {
    val st by LiveHike.state.collectAsState()
    val s = st
    var mapRef by remember { mutableStateOf<MapView?>(null) }
    val routeOv = remember { RouteOverlay() }
    val crumbOv = remember { CrumbOverlay() }
    var centered by remember { mutableStateOf(false) }
    DisposableEffect(Unit) { onDispose { mapRef?.onDetach() } }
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
                        controller.setZoom(15.0)
                        overlays.add(routeOv); overlays.add(crumbOv)
                        mapRef = this
                    }
                },
                update = { mv ->
                    if (s != null) {
                        routeOv.points = s.route
                        crumbOv.crumb = s.crumb
                        crumbOv.here = TP(s.lat, s.lon)
                        if (!centered) {
                            centered = true
                            val b = Geo.bbox(s.route + s.crumb + listOf(TP(s.lat, s.lon)))
                            if (b != null && s.route.size > 1) mv.post { mv.zoomToBoundingBox(BoundingBox(b.north, b.east, b.south, b.west), false, 100) }
                            else mv.controller.setCenter(GeoPoint(s.lat, s.lon))
                        }
                    }
                    mv.invalidate()
                },
            )
            Row(Modifier.statusBarsPadding().padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                RoundButton("←") { onBack() }
                Spacer(Modifier.width(8.dp))
                RoundButton("◎") { s?.let { mapRef?.controller?.animateTo(GeoPoint(it.lat, it.lon)) } }
            }
        }
        Surface(shadowElevation = 12.dp, shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)) {
            Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp)) {
                if (s == null) {
                    Text("Pas de rando en cours sur la montre.", style = MaterialTheme.typography.titleMedium)
                } else {
                Text("⌚ ${s.name}", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Mis à jour à ${SimpleDateFormat("HH:mm:ss", Locale.FRANCE).format(Date(s.time))}" + if (!s.fresh) " (montre injoignable ?)" else "",
                    fontSize = 12.sp, color = Stone,
                )
                Spacer(Modifier.height(8.dp))
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    StatChip("⏱", fmtDuration(s.elapsed))
                    StatChip("↔", Geo.fmtKm(s.walked))
                    StatChip("↗", "${s.ascent.toInt()} m", tint = UpColor.copy(alpha = 0.12f))
                    StatChip("↘", "${s.descent.toInt()} m", tint = DownColor.copy(alpha = 0.12f))
                    StatChip("🔥", "${s.kcal.toInt()}")
                    s.bpm?.let { StatChip("♥", "$it") }
                }
                Spacer(Modifier.height(6.dp))
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    s.alt?.let { StatChip("⛰", "${it.toInt()} m") }
                    s.remaining?.let { StatChip("🏁", "reste ${Geo.fmtKm(it)}") }
                    s.eta?.let { StatChip("🕓", "arrivée ${SimpleDateFormat("HH:mm", Locale.FRANCE).format(Date(it))}") }
                }
                Spacer(Modifier.height(10.dp))
                Button(onClick = { onEdit(s) }, modifier = Modifier.fillMaxWidth().height(50.dp)) {
                    Text("Modifier le trajet depuis ma position", fontWeight = FontWeight.Bold)
                }
                }
            }
        }
    }
}
