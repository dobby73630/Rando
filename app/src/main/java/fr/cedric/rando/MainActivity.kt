package fr.cedric.rando

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import org.osmdroid.config.Configuration
import java.io.File

sealed class Screen {
    data object Home : Screen()
    data class Planner(val route: Route?) : Screen()
}

/** Ce qu'on veut envoyer à la montre : un itinéraire, ou une zone sans tracé. */
data class SendTarget(val name: String, val route: Route?, val zone: BBox?)

val Green = Color(0xFF2F5D3A)
val Magenta = Color(0xFFE0218A)

class MainActivity : ComponentActivity() {
    private val importUri = mutableStateOf<Uri?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Configuration.getInstance().load(this, getSharedPreferences("osmdroid", MODE_PRIVATE))
        Configuration.getInstance().userAgentValue = USER_AGENT
        handleIntent(intent)
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = Green, secondary = Magenta)) {
                App(RouteStore(this), importUri)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(i: Intent?) {
        val uri = when (i?.action) {
            Intent.ACTION_VIEW -> i.data
            Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(i, Intent.EXTRA_STREAM, Uri::class.java)
            else -> null
        }
        if (uri != null) importUri.value = uri
    }
}

@Composable
fun App(store: RouteStore, importUri: MutableState<Uri?>) {
    val ctx = LocalContext.current
    var screen by remember { mutableStateOf<Screen>(Screen.Home) }
    var routes by remember { mutableStateOf(store.all()) }
    var sendTarget by remember { mutableStateOf<SendTarget?>(null) }

    // notifications (progression) + appareils à proximité (Wi-Fi direct vers la montre)
    val perms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }
    LaunchedEffect(Unit) {
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            val need = listOf(android.Manifest.permission.POST_NOTIFICATIONS, android.Manifest.permission.NEARBY_WIFI_DEVICES).filter {
                androidx.core.content.ContextCompat.checkSelfPermission(ctx, it) != android.content.pm.PackageManager.PERMISSION_GRANTED
            }
            if (need.isNotEmpty()) perms.launch(need.toTypedArray())
        }
    }

    fun importGpx(uri: Uri) {
        try {
            val (name, pts) = ctx.contentResolver.openInputStream(uri)!!.use { Gpx.parse(it) }
            if (pts.size < 2) throw IllegalArgumentException("aucun tracé dans ce fichier")
            val fileName = uri.lastPathSegment?.substringAfterLast('/')?.substringBeforeLast('.')
            val r = Route(name = name ?: fileName ?: "Tracé importé", importedTrack = pts)
            store.save(r)
            routes = store.all()
            screen = Screen.Planner(r)
            Toast.makeText(ctx, "Importé : ${r.name} (${Geo.fmtKm(r.distance)})", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(ctx, "Import impossible : ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    LaunchedEffect(importUri.value) {
        importUri.value?.let { importGpx(it); importUri.value = null }
    }

    when (val s = screen) {
        is Screen.Home -> HomeScreen(
            routes = routes,
            onNew = { screen = Screen.Planner(null) },
            onImport = { importGpx(it) },
            onOpen = { screen = Screen.Planner(it) },
            onSend = { sendTarget = SendTarget(it.name, it, null) },
            onDelete = { store.delete(it.id); routes = store.all() },
            onShowJob = { sendTarget = SendTarget("", null, null) },
            onRename = { r, n -> store.save(r.copy(name = n)); routes = store.all() },
        )
        is Screen.Planner -> {
            BackHandler { screen = Screen.Home }
            PlannerScreen(
                initial = s.route,
                onBack = { screen = Screen.Home },
                onSave = { r ->
                    store.save(r); routes = store.all()
                    Toast.makeText(ctx, "Enregistré", Toast.LENGTH_SHORT).show()
                },
                onSendRoute = { r -> store.save(r); routes = store.all(); sendTarget = SendTarget(r.name, r, null) },
                onSendZone = { box -> sendTarget = SendTarget("Zone ${java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale.FRANCE).format(java.util.Date())}", null, box) },
            )
        }
    }

    sendTarget?.let { t -> SendDialog(t, onClose = { sendTarget = null }) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    routes: List<Route>,
    onNew: () -> Unit,
    onImport: (Uri) -> Unit,
    onOpen: (Route) -> Unit,
    onSend: (Route) -> Unit,
    onDelete: (Route) -> Unit,
    onShowJob: () -> Unit,
    onRename: (Route, String) -> Unit,
) {
    val job by PackJob.state.collectAsState()
    var tab by remember { mutableStateOf(0) }
    var toRename by remember { mutableStateOf<Route?>(null) }
    val ctx = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(onImport) }
    var toDelete by remember { mutableStateOf<Route?>(null) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Carte Rando") },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Green, titleContentColor = Color.White),
            )
        }
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().padding(12.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Button(onClick = onNew, modifier = Modifier.weight(1f)) { Text("Nouvel itinéraire") }
                OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }, modifier = Modifier.weight(1f)) { Text("Importer GPX") }
            }
            Spacer(Modifier.height(12.dp))
            job?.let { j ->
                Card(onClick = onShowJob, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text("⌚ ${j.name}", fontWeight = FontWeight.Bold)
                        Text(j.status, style = MaterialTheme.typography.bodySmall)
                        if (j.finished && j.resumable) TextButton(onClick = { PackJob.resume(ctx) }) { Text("Reprendre l'envoi") }
                        if (!j.finished) {
                            val p = j.progress
                            if (p == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                            else LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
            TabRow(selectedTabIndex = tab) {
                Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Itinéraires") })
                Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("Mes randos") })
            }
            Spacer(Modifier.height(8.dp))
            if (tab == 1) HikesList(onOpen = onOpen)
            if (tab == 0 && routes.isEmpty()) {
                Text(
                    "Aucun itinéraire.\n\n• « Nouvel itinéraire » : touche la carte pour poser des points, le tracé suit les sentiers.\n" +
                        "• « Importer GPX » : ou partage un GPX depuis Visorando, IGNrando, Komoot… vers Carte Rando.\n" +
                        "• Puis « Montre » pour envoyer le tracé et la carte topo hors ligne.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            if (tab == 0) LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(routes, key = { it.id }) { r ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp)) {
                            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                Text(r.name, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                                TextButton(onClick = { toRename = r }) { Text("✎ Renommer") }
                            }
                            Text(
                                "${Geo.fmtKm(r.distance)} · D+ ${r.climb.first.toInt()} m · D- ${r.climb.second.toInt()} m" +
                                    if (r.editable) "" else " · importé",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Row {
                                TextButton(onClick = { onSend(r) }) { Text("⌚ Montre") }
                                TextButton(onClick = { onOpen(r) }) { Text(if (r.editable) "Modifier" else "Voir") }
                                TextButton(onClick = { shareGpx(ctx, r) }) { Text("GPX") }
                                TextButton(onClick = { toDelete = r }) { Text("Suppr.", color = Color(0xFFB00020)) }
                            }
                        }
                    }
                }
            }
        }
    }

    toRename?.let { r ->
        var tmp by remember(r.id) { mutableStateOf(r.name) }
        AlertDialog(
            onDismissRequest = { toRename = null },
            title = { Text("Renommer") },
            text = { androidx.compose.material3.OutlinedTextField(value = tmp, onValueChange = { tmp = it }, singleLine = true) },
            confirmButton = { TextButton(onClick = { if (tmp.isNotBlank()) onRename(r, tmp.trim()); toRename = null }) { Text("OK") } },
            dismissButton = { TextButton(onClick = { toRename = null }) { Text("Annuler") } },
        )
    }

    toDelete?.let { r ->
        AlertDialog(
            onDismissRequest = { toDelete = null },
            title = { Text("Supprimer ?") },
            text = { Text(r.name) },
            confirmButton = { TextButton(onClick = { onDelete(r); toDelete = null }) { Text("Supprimer") } },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text("Annuler") } },
        )
    }
}

fun shareGpx(ctx: android.content.Context, r: Route) {
    val safe = r.name.replace(Regex("[^A-Za-z0-9À-ÿ _-]"), "_").take(40).ifBlank { "trace" }
    val f = File(ctx.cacheDir, "$safe.gpx")
    f.writeText(Gpx.write(r))
    val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
    val i = Intent(Intent.ACTION_SEND).apply {
        type = "application/gpx+xml"
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    ctx.startActivity(Intent.createChooser(i, "Exporter le GPX"))
}
