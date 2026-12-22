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
    var chooseFree by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<Pack?>(null) }
    fun askName(p: Pack) { renaming = p }
    var confirm by remember { mutableStateOf<Pack?>(null) }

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

    // choix du fond de carte pour une rando libre (découverte, sans itinéraire)
    if (chooseFree) {
        BackHandler { chooseFree = false }
        Scaffold(timeText = { TimeText() }) {
            ScalingLazyColumn(Modifier.fillMaxSize()) {
                item { Text("Rando libre", style = MaterialTheme.typography.title3, color = Color(0xFF8BD17C)) }
                item { Text("Sur quelle carte ?", style = MaterialTheme.typography.caption2, textAlign = TextAlign.Center) }
                items(packs, key = { "f" + it.id }) { p ->
                    Chip(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            chooseFree = false
                            ctx.startActivity(Intent(ctx, MapActivity::class.java).putExtra("pack", p.id).putExtra("free", true))
                        },
                        label = { Text(p.name, maxLines = 2) },
                        icon = { Text("🗺️") },
                        colors = ChipDefaults.secondaryChipColors(),
                    )
                }
                item {
                    Chip(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            chooseFree = false
                            ctx.startActivity(Intent(ctx, MapActivity::class.java).putExtra("free", true))
                        },
                        label = { Text("Sans carte") },
                        secondaryLabel = { Text("trace + stats seulement") },
                        icon = { Text("🧭") },
                        colors = ChipDefaults.secondaryChipColors(),
                    )
                }
            }
        }
        return
    }

    Scaffold(timeText = { TimeText() }) {
        ScalingLazyColumn(Modifier.fillMaxSize()) {
            item { Text("⛰️ Carte Rando", style = MaterialTheme.typography.title3, color = Color(0xFF8BD17C)) }
            item {
                Chip(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { if (packs.isEmpty()) ctx.startActivity(Intent(ctx, MapActivity::class.java).putExtra("free", true)) else chooseFree = true },
                    label = { Text("Rando libre") },
                    secondaryLabel = { Text("découverte, sans itinéraire") },
                    icon = { Text("▶") },
                    colors = ChipDefaults.chipColors(backgroundColor = Color(0xFF2F5D3A)),
                )
            }
            if (packs.isEmpty()) {
                item {
                    Text(
                        "Rien sur la montre pour l'instant.\nSur le téléphone : un itinéraire → « Montre ».",
                        textAlign = TextAlign.Center, style = MaterialTheme.typography.body2,
                        modifier = Modifier.padding(horizontal = 12.dp),
                    )
                }
            }
            // bibliothèque : itinéraires (les plus proches d'abord) puis cartes
            val here0 = here
            val mapZones = packs.filter { it.layers.isNotEmpty() && it.bbox != null }
            val routes = packs.filter { it.route.isNotEmpty() }.let { l ->
                if (here0 == null) l else l.sortedBy { Geo.dist(here0.lat, here0.lon, it.route[0].lat, it.route[0].lon) }
            }
            val maps = packs.filter { it.route.isEmpty() }
            if (routes.isNotEmpty()) item { Text("Itinéraires", style = MaterialTheme.typography.caption1, color = Color(0xFF8BD17C)) }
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
            if (maps.isNotEmpty()) item { Text("Cartes", style = MaterialTheme.typography.caption1, color = Color(0xFF8BD17C)) }
            items(maps, key = { it.id }) { p ->
                val info = "Zone · " + p.layers.joinToString("+") { it.key.uppercase() } + " · " + "%.0f".format(p.sizeMb) + " Mo"
                PackChip(p, info, "🗺️", deleteMode, renameMode, onClick = {
                    if (deleteMode) confirm = p
                    else if (renameMode) askName(p)
                    else ctx.startActivity(Intent(ctx, MapActivity::class.java).putExtra("pack", p.id))
                })
            }
            if (packs.isNotEmpty() && !deleteMode) item {
                CompactChip(
                    onClick = { renameMode = !renameMode },
                    label = { Text(if (renameMode) "Terminé" else "Renommer…") },
                    colors = ChipDefaults.secondaryChipColors(),
                )
            }
            if (packs.isNotEmpty() && !renameMode) item {
                CompactChip(
                    onClick = { deleteMode = !deleteMode },
                    label = { Text(if (deleteMode) "Terminé" else "Supprimer…") },
                    colors = ChipDefaults.secondaryChipColors(),
                )
            }
            // réglages de rando (comme les paramètres d'activité Garmin)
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
            val pendingHikes = HikeStore.pendingCount(ctx)
            if (pendingHikes > 0) item {
                Text("$pendingHikes rando(s) à envoyer au téléphone", style = MaterialTheme.typography.caption3, textAlign = TextAlign.Center)
            }
            if (packs.isNotEmpty()) item {
                Text(
                    "${"%.0f".format(packs.sumOf { it.sizeMb })} Mo utilisés",
                    style = MaterialTheme.typography.caption3,
                )
            }
        }
    }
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
