package fr.cedric.rando.wear

import android.Manifest
import android.content.Intent
import com.google.android.gms.wearable.Wearable
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.first
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.material.Button
import androidx.wear.compose.material.ButtonDefaults
import androidx.wear.compose.material.Chip
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material.CompactChip
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.TimeText

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        UiTest.course(this, intent)
        resume(intent)
        setContent { MaterialTheme { WearApp() } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        UiTest.course(this, intent)
        resume(intent)
    }

    /** Depuis la tuile : rando en cours → retour direct sur la carte. */
    private fun resume(i: Intent?) {
        if (i?.getBooleanExtra("resume", false) == true && Nav.packId != null) {
            i.removeExtra("resume")
            startActivity(Intent(this, MapActivity::class.java))
        }
    }
}

@Composable
fun WearApp() {
    val ctx = LocalContext.current
    val version by PackStore.version.collectAsState()
    var packs by remember { mutableStateOf(PackStore.all(ctx)) }
    var deleteMode by remember { mutableStateOf(false) }
    var renameMode by remember { mutableStateOf(false) }
    var screen by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("home") }
    var renaming by remember { mutableStateOf<Pack?>(null) }
    fun askName(p: Pack) { renaming = p }
    var confirm by remember { mutableStateOf<Pack?>(null) }
    val hikesVersion by HikeStore.version.collectAsState()
    var hikes by remember { mutableStateOf(emptyList<HikeMeta>()) }
    var hikesLoaded by remember { mutableStateOf(false) }
    LaunchedEffect(hikesVersion) { hikes = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { HikeStore.list(ctx) }; hikesLoaded = true }
    var confirmHike by remember { mutableStateOf<HikeMeta?>(null) }
    // en changeant d'écran, on sort des modes « Renommer… » / « Supprimer… »
    LaunchedEffect(screen) { deleteMode = false; renameMode = false }

    LaunchedEffect(version) { packs = PackStore.all(ctx) }
    // position pour trier les itinéraires : prise une fois (pas de liste qui bouge pendant qu'on fait défiler)
    var here by remember { mutableStateOf(Nav.fix.value?.let { TP(it.lat, it.lon) }) }
    var gpsMode by remember { mutableStateOf(GpsMode.get(ctx)) }
    var safety by remember { mutableStateOf(SafetyMonitor.enabled(ctx)) }
    LaunchedEffect(Unit) {
        if (here != null) return@LaunchedEffect
        // dernière position connue de la montre (sans allumer le GPS)
        if (androidx.core.content.ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED)
            runCatching {
                com.google.android.gms.location.LocationServices.getFusedLocationProviderClient(ctx).lastLocation
                    .addOnSuccessListener { l -> if (l != null && here == null) here = TP(l.latitude, l.longitude) }
            }
        Nav.fix.first { it != null }?.let { if (here == null) here = TP(it.lat, it.lon) }
    }

    // rafraîchit au retour sur l'écran
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_RESUME) {
                packs = PackStore.all(ctx)
                // transfert Wi-Fi en attente (Android n'a pas laissé démarrer en arrière-plan)
                if (WifiOffer.pending(ctx)) ctx.startActivity(Intent(ctx, TransferActivity::class.java))
                GpsWarmup.start(ctx)
                HikeStore.push(ctx)
            } else if (e == Lifecycle.Event.ON_PAUSE) {
                GpsWarmup.stop(ctx)
            }
        }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }

    val perms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }
    LaunchedEffect(Unit) {
        val list = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.BODY_SENSORS)
        if (Build.VERSION.SDK_INT >= 33) list.add(Manifest.permission.POST_NOTIFICATIONS)
        perms.launch(list.toTypedArray())
    }

    val rn = renaming
    if (rn != null) {
        BackHandler { renaming = null }
        TextEntry("Renommer", rn.name, "Nouveau nom", onDone = { t ->
            PackStore.rename(ctx, rn.id, t); renaming = null; renameMode = false
        }, onCancel = { renaming = null })
        return
    }

    val c = confirm
    if (c != null) {
        Column(
            Modifier.fillMaxSize().padding(20.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("Supprimer « ${c.name} » ?", textAlign = TextAlign.Center)
            Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Button(onClick = { confirm = null }, colors = ButtonDefaults.secondaryButtonColors()) { Text("Non") }
                Button(onClick = {
                    PackStore.delete(ctx, c.id); confirm = null
                    // itinéraire synchronisé : le téléphone le saura (plus de « ✓ sur la montre »)
                    if (c.id.startsWith("c_")) Wearable.getNodeClient(ctx).connectedNodes.addOnSuccessListener { ns ->
                        ns.forEach { Wearable.getMessageClient(ctx).sendMessage(it.id, PATH_COURSE_DEL + c.id.removePrefix("c_"), ByteArray(0)) }
                    }
                }, colors = ButtonDefaults.buttonColors(backgroundColor = Color(0xFFD62828))) { Text("Oui") }
            }
        }
        return
    }

    // ---- navigation entre les écrans (balayer vers la droite = retour) ----
    BackHandler(enabled = screen != "home") { screen = if (screen.startsWith("hike:")) "hikes" else "home" }
    val here0 = here
    val mapZones = packs.filter { it.layers.isNotEmpty() && it.bbox != null }
    // itinéraires à faire (les recalculs faits pendant une rando ne sont pas des itinéraires)
    val routes = packs.filter { it.route.isNotEmpty() && !it.id.startsWith("c_live-") }.let { l ->
        if (here0 == null) l else l.sortedBy { Geo.dist(here0.lat, here0.lon, it.route[0].lat, it.route[0].lon) }
    }
    val maps = packs.filter { it.route.isEmpty() }

    val ch = confirmHike
    if (ch != null) {
        BackHandler { confirmHike = null }
        Column(Modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Text("Retirer « ${ch.name} » de la montre ?", textAlign = TextAlign.Center)
            Text(if (ch.sent) "Elle reste sur le téléphone." else "⚠ Pas encore reçue par le téléphone !", style = MaterialTheme.typography.caption2,
                textAlign = TextAlign.Center, color = if (ch.sent) Color.LightGray else Color(0xFFFFB347), modifier = Modifier.padding(top = 4.dp))
            Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Button(onClick = { confirmHike = null }, colors = ButtonDefaults.secondaryButtonColors()) { Text("Non") }
                Button(onClick = { HikeStore.delete(ctx, ch.id); confirmHike = null; screen = "hikes" },
                    colors = ButtonDefaults.buttonColors(backgroundColor = Color(0xFFD62828))) { Text("Oui") }
            }
        }
        return
    }

    val green = Color(0xFF8BD17C)
    Scaffold(timeText = { TimeText() }) {
        when {
            // ---------------- accueil : 3 grandes tuiles ----------------
            // centré sur la tuile du milieu : les 3 tuiles tiennent à l'écran sans faire défiler
            screen == "home" -> ScalingLazyColumn(Modifier.fillMaxSize(), state = androidx.wear.compose.foundation.lazy.rememberScalingLazyListState(initialCenterItemIndex = 2)) {
                item { Text("⛰️ Carte Rando", style = MaterialTheme.typography.title3, color = green) }
                item {
                    HomeTile("▶", "Rando libre", "découverte, sans itinéraire", Color(0xFF2F5D3A)) {
                        if (packs.isEmpty()) ctx.startActivity(Intent(ctx, MapActivity::class.java).putExtra("free", true)) else screen = "free"
                    }
                }
                item {
                    HomeTile("🗺️", "Itinéraires",
                        when {
                            routes.isEmpty() && maps.isEmpty() -> "aucun pour l'instant"
                            else -> listOfNotNull(
                                if (routes.isNotEmpty()) "${routes.size} à faire" else null,
                                if (maps.isNotEmpty()) "${maps.size} carte" + (if (maps.size > 1) "s" else "") else null,
                            ).joinToString(" · ")
                        }, Color(0xFF2B4A5E)) { screen = "routes" }
                }
                item {
                    val pending = hikes.count { !it.sent }
                    HomeTile("📂", "Mes randos",
                        when {
                            hikes.isEmpty() -> "les randos terminées viendront ici"
                            pending > 0 -> "${hikes.size} · ⏳ $pending à envoyer"
                            else -> "${hikes.size} · dernière : ${hikes.first().name}"
                        }, Color(0xFF5A4630)) { screen = "hikes" }
                }
                item {
                    CompactChip(onClick = { screen = "settings" }, label = { Text("⚙ Réglages") }, colors = ChipDefaults.secondaryChipColors())
                }
            }

            // ---------------- rando libre : sur quelle carte ? ----------------
            screen == "free" -> ScalingLazyColumn(Modifier.fillMaxSize()) {
                item { Text("Rando libre", style = MaterialTheme.typography.title3, color = green) }
                item { Text("Sur quelle carte ?", style = MaterialTheme.typography.caption2, textAlign = TextAlign.Center) }
                items(maps + routes.filter { it.layers.isNotEmpty() }, key = { "f" + it.id }) { p ->
                    Chip(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { screen = "home"; ctx.startActivity(Intent(ctx, MapActivity::class.java).putExtra("pack", p.id).putExtra("free", true)) },
                        label = { Text(p.name, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) },
                        icon = { Text("🗺️") },
                        colors = ChipDefaults.secondaryChipColors(),
                    )
                }
                item {
                    Chip(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { screen = "home"; ctx.startActivity(Intent(ctx, MapActivity::class.java).putExtra("free", true)) },
                        label = { Text("Sans carte") },
                        secondaryLabel = { Text("trace + stats seulement") },
                        icon = { Text("🧭") },
                        colors = ChipDefaults.secondaryChipColors(),
                    )
                }
            }

            // ---------------- itinéraires à faire + cartes ----------------
            screen == "routes" -> ScalingLazyColumn(Modifier.fillMaxSize()) {
                item { Text("Itinéraires", style = MaterialTheme.typography.title3, color = green) }
                if (routes.isEmpty()) item {
                    Text("Aucun itinéraire.\nSur le téléphone : un itinéraire → ⌚ Envoyer.", textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.body2, modifier = Modifier.padding(horizontal = 12.dp))
                }
                items(routes, key = { it.id }) { p ->
                    val start = p.route[0]
                    val noMap = p.layers.isEmpty() && mapZones.none { it.bbox!!.contains(start.lat, start.lon) }
                    val info = buildString {
                        append(Geo.fmtKm(p.distance)).append(" · ↗").append(p.ascent.toInt()).append(" m")
                        if (here0 != null) append(" · à ").append(Geo.fmtKm(Geo.dist(here0.lat, here0.lon, start.lat, start.lon)))
                        if (noMap) append(" · sans carte")
                    }
                    PackChip(p, info, "🥾", deleteMode, renameMode, onClick = {
                        if (deleteMode) confirm = p
                        else if (renameMode) askName(p)
                        else ctx.startActivity(Intent(ctx, MapActivity::class.java).putExtra("pack", p.id))
                    })
                }
                if (maps.isNotEmpty()) item { Text("Cartes", style = MaterialTheme.typography.caption1, color = green) }
                items(maps, key = { it.id }) { p ->
                    val info = "Zone · " + p.layers.joinToString("+") { it.key.uppercase() } + " · " + "%.0f".format(p.sizeMb) + " Mo"
                    PackChip(p, info, "🗺️", deleteMode, renameMode, onClick = {
                        if (deleteMode) confirm = p
                        else if (renameMode) askName(p)
                        else ctx.startActivity(Intent(ctx, MapActivity::class.java).putExtra("pack", p.id))
                    })
                }
                if (packs.isNotEmpty() && !deleteMode) item {
                    CompactChip(onClick = { renameMode = !renameMode }, label = { Text(if (renameMode) "Terminé" else "Renommer…") }, colors = ChipDefaults.secondaryChipColors())
                }
                if (packs.isNotEmpty() && !renameMode) item {
                    CompactChip(onClick = { deleteMode = !deleteMode }, label = { Text(if (deleteMode) "Terminé" else "Supprimer…") }, colors = ChipDefaults.secondaryChipColors())
                }
                if (packs.isNotEmpty()) item {
                    Text("${"%.0f".format(packs.sumOf { it.sizeMb })} Mo utilisés", style = MaterialTheme.typography.caption3)
                }
            }

            // ---------------- randos terminées ----------------
            screen == "hikes" -> ScalingLazyColumn(Modifier.fillMaxSize()) {
                item { Text("Mes randos", style = MaterialTheme.typography.title3, color = green) }
                if (hikes.isEmpty()) item {
                    Text("Aucune rando terminée.\nEn fin de rando, quitte la carte : elle se range ici.", textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.body2, modifier = Modifier.padding(horizontal = 12.dp))
                }
                items(hikes, key = { "h" + it.id }) { h ->
                    Chip(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { screen = "hike:" + h.id },
                        label = { Text(h.name, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) },
                        secondaryLabel = {
                            Text(dayFmt.format(java.util.Date(h.start)) + " · " + Geo.fmtKm(h.walked) + " · ↗" + h.ascent.toInt() + " m" + if (h.sent) "" else " · ⏳",
                                maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        },
                        icon = { Text(if (h.sent) "✓" else "⏳") },
                        colors = ChipDefaults.chipColors(backgroundColor = Color(0xFF3A3F3A)),
                    )
                }
                if (hikes.isNotEmpty()) item {
                    Text("✓ reçue par le téléphone · ⏳ en attente", style = MaterialTheme.typography.caption3, textAlign = TextAlign.Center)
                }
            }

            // ---------------- détail d'une rando terminée ----------------
            screen.startsWith("hike:") -> {
                val h = hikes.firstOrNull { it.id == screen.removePrefix("hike:") }
                if (h == null) { LaunchedEffect(hikesLoaded, hikes) { if (hikesLoaded) screen = "hikes" }; return@Scaffold }
                ScalingLazyColumn(Modifier.fillMaxSize()) {
                    item { Text(h.name, style = MaterialTheme.typography.title3, color = green, textAlign = TextAlign.Center, maxLines = 3) }
                    item { Text(dayFmt.format(java.util.Date(h.start)) + " · " + hourFmt.format(java.util.Date(h.start)), style = MaterialTheme.typography.caption2) }
                    val rows = listOfNotNull(
                        "Distance" to Geo.fmtKm(h.walked),
                        "Durée" to fmtDur(h.end - h.start),
                        if (h.movingMs > 0) "En marche" to fmtDur(h.movingMs) else null,
                        "D+ / D−" to "${h.ascent.toInt()} / ${h.descent.toInt()} m",
                        if (h.avgBpm > 0) "Pouls" to "moy. ${h.avgBpm} · max ${h.maxBpm}" else null,
                        if (h.kcal > 0) "Calories" to "${h.kcal} kcal" else null,
                        if (h.marks > 0) "Points marqués" to "${h.marks}" else null,
                    )
                    items(rows, key = { it.first }) { (k, v) ->
                        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(k, style = MaterialTheme.typography.caption2, color = Color.LightGray)
                            Text(v, style = MaterialTheme.typography.body2)
                        }
                    }
                    item {
                        Text(if (h.sent) "✓ sur le téléphone (détails, courbes, Samsung Health)" else "⏳ sera envoyée au téléphone dès qu'il est à portée",
                            style = MaterialTheme.typography.caption3, textAlign = TextAlign.Center, modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp))
                    }
                    item {
                        CompactChip(onClick = { confirmHike = h }, label = { Text("Retirer de la montre") },
                            colors = ChipDefaults.chipColors(backgroundColor = Color(0xFF6B1F1F)))
                    }
                }
            }

            // ---------------- réglages ----------------
            else -> ScalingLazyColumn(Modifier.fillMaxSize()) {
                item { Text("Réglages", style = MaterialTheme.typography.title3, color = green) }
                item {
                    CompactChip(
                        onClick = { gpsMode = (gpsMode + 1) % 3; GpsMode.set(ctx, gpsMode) },
                        label = { Text("GPS : " + GpsMode.labels[gpsMode], maxLines = 1) },
                        colors = ChipDefaults.secondaryChipColors(),
                    )
                }
                item {
                    Text(
                        when (gpsMode) { GpsMode.ECO -> "point toutes les 5 s · ~2× plus d'autonomie"; GpsMode.ULTRA -> "point toutes les 20 s · tracé moins précis"; else -> "point chaque seconde · le plus précis" },
                        style = MaterialTheme.typography.caption3, textAlign = TextAlign.Center, modifier = Modifier.padding(horizontal = 18.dp),
                    )
                }
                item {
                    CompactChip(
                        onClick = { safety = !safety; SafetyMonitor.setEnabled(ctx, safety) },
                        label = { Text(if (safety) "Alerte chute : activée" else "Alerte chute : coupée", maxLines = 1) },
                        colors = ChipDefaults.secondaryChipColors(),
                    )
                }
                if (safety) item {
                    Text("Chute ou 30 min immobile : « Tout va bien ? », puis SMS aux contacts réglés dans Partage sur le téléphone.",
                        style = MaterialTheme.typography.caption3, textAlign = TextAlign.Center, modifier = Modifier.padding(horizontal = 18.dp))
                }
            }
        }
    }
}

private val dayFmt = java.text.SimpleDateFormat("EEE d MMM", java.util.Locale.FRANCE)
private val hourFmt = java.text.SimpleDateFormat("HH:mm", java.util.Locale.FRANCE)

private fun fmtDur(ms: Long): String {
    val m = (ms / 60_000).coerceAtLeast(0)
    return if (m < 60) "$m min" else "${m / 60} h ${(m % 60).toString().padStart(2, '0')}"
}

/** Grande tuile de l'accueil. */
@Composable
private fun HomeTile(icon: String, title: String, info: String, bg: Color, onClick: () -> Unit) {
    Chip(
        modifier = Modifier.fillMaxWidth().height(58.dp),
        onClick = onClick,
        label = { Text(title, style = MaterialTheme.typography.title3, maxLines = 1) },
        secondaryLabel = { Text(info, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) },
        icon = { Text(icon, style = MaterialTheme.typography.title2) },
        colors = ChipDefaults.chipColors(backgroundColor = bg),
    )
}

@Composable
private fun PackChip(p: Pack, info: String, icon: String, deleteMode: Boolean, renameMode: Boolean, onClick: () -> Unit) {
    Chip(
        modifier = Modifier.fillMaxWidth(),
        onClick = onClick,
        label = { Text(p.name, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) },
        secondaryLabel = { Text(info, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) },
        icon = { Text(icon) },
        colors = when {
            deleteMode -> ChipDefaults.chipColors(backgroundColor = Color(0xFF6B1F1F))
            renameMode -> ChipDefaults.chipColors(backgroundColor = Color(0xFF1F4B6B))
            else -> ChipDefaults.chipColors(backgroundColor = Color(0xFF3A3F3A))
        },
    )
}
