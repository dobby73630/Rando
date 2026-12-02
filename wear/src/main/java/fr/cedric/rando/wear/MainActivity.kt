package fr.cedric.rando.wear

import android.Manifest
import android.content.Intent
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
import android.app.RemoteInput
import androidx.wear.input.RemoteInputIntentHelper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
        setContent { MaterialTheme { WearApp() } }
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
    val keyboard = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val txt = res.data?.let { RemoteInput.getResultsFromIntent(it)?.getCharSequence("name") }?.toString()?.trim()
        val p = renaming
        if (p != null && !txt.isNullOrEmpty()) PackStore.rename(ctx, p.id, txt)
        renaming = null; renameMode = false
    }
    fun askName(p: Pack) {
        renaming = p
        val i = RemoteInputIntentHelper.createActionRemoteInputIntent()
        RemoteInputIntentHelper.putRemoteInputsExtra(i, listOf(RemoteInput.Builder("name").setLabel(p.name).build()))
        RemoteInputIntentHelper.putTitleExtra(i, "Nouveau nom")
        keyboard.launch(i)
    }
    var confirm by remember { mutableStateOf<Pack?>(null) }

    LaunchedEffect(version) { packs = PackStore.all(ctx) }

    // rafraîchit au retour sur l'écran
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_RESUME) {
                packs = PackStore.all(ctx)
                // transfert Wi-Fi en attente (Android n'a pas laissé démarrer en arrière-plan)
                if (WifiOffer.pending(ctx)) ctx.startActivity(Intent(ctx, TransferActivity::class.java))
                HikeStore.push(ctx)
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
                Button(onClick = { PackStore.delete(ctx, c.id); confirm = null }, colors = ButtonDefaults.buttonColors(backgroundColor = Color(0xFFD62828))) { Text("Oui") }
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
                        "Aucune carte.\nSur le téléphone : Carte Rando → itinéraire → « Montre ».",
                        textAlign = TextAlign.Center, style = MaterialTheme.typography.body2,
                        modifier = Modifier.padding(horizontal = 12.dp),
                    )
                }
            }
            items(packs, key = { it.id }) { p ->
                val info = buildString {
                    if (p.route.isNotEmpty()) append(Geo.fmtKm(p.distance)).append(" · D+ ").append(p.ascent.toInt()).append(" m")
                    else append("Zone")
                    append(" · ").append(p.layers.joinToString("+") { it.key.uppercase() })
                }
                Chip(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        if (deleteMode) confirm = p
                        else if (renameMode) askName(p)
                        else ctx.startActivity(Intent(ctx, MapActivity::class.java).putExtra("pack", p.id))
                    },
                    label = { Text(p.name, maxLines = 2) },
                    secondaryLabel = { Text(info, maxLines = 1) },
                    icon = { Text(if (p.route.isNotEmpty()) "🥾" else "🗺️") },
                    colors = when {
                        deleteMode -> ChipDefaults.chipColors(backgroundColor = Color(0xFF6B1F1F))
                        renameMode -> ChipDefaults.chipColors(backgroundColor = Color(0xFF1F4B6B))
                        else -> ChipDefaults.chipColors(backgroundColor = Color(0xFF3A3F3A))
                    },
                )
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
