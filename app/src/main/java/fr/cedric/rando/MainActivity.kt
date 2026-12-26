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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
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
import kotlinx.coroutines.launch
import androidx.lifecycle.lifecycleScope
import androidx.compose.runtime.rememberCoroutineScope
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
    data class Planner(val route: Route?, val live: LiveState? = null) : Screen()
    data object Live : Screen()
    data object Discover : Screen()
    data class Fix(val hikeId: String) : Screen()
    data class HikeDetail(val hikeId: String) : Screen()
}

/** Écran gardé si Android ferme l'appli en arrière-plan : on revient exactement au même endroit. */
val ScreenSaver = androidx.compose.runtime.saveable.Saver<androidx.compose.runtime.MutableState<Screen>, String>(
    save = { st -> when (val s = st.value) { is Screen.Fix -> "fix:" + s.hikeId; is Screen.HikeDetail -> "hike:" + s.hikeId; is Screen.Live -> "live"; else -> "home" } },
    restore = { v ->
        mutableStateOf(when {
            v.startsWith("fix:") -> Screen.Fix(v.removePrefix("fix:"))
            v.startsWith("hike:") -> Screen.HikeDetail(v.removePrefix("hike:"))
            v == "live" -> Screen.Live
            else -> Screen.Home
        })
    },
)

/** Ce qu'on veut envoyer à la montre : un itinéraire, ou une zone sans tracé. */
data class SendTarget(val name: String, val route: Route?, val zone: BBox?)

val Green = Forest

class MainActivity : ComponentActivity() {
    private val importUri = mutableStateOf<Uri?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Configuration.getInstance().load(this, getSharedPreferences("osmdroid", MODE_PRIVATE))
        Configuration.getInstance().userAgentValue = USER_AGENT
        handleIntent(intent)
        UiTest.handle(this, intent)
        WatchSync.load(this)
        // randos reçues avant cette version : on leur donne aussi un nom lisible, l'altitude IGN et
        // on range les itinéraires déjà faits (une fois, en arrière-plan)
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            HikeStore.all(this@MainActivity).filter { !it.processed }.take(40).forEach { h ->
                runCatching { HikeImport.process(this@MainActivity, h.file, null) }
            }
        }
        setContent {
            RandoTheme { App(RouteStore(this), importUri) }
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
        // lien direct vers la recherche de randos (utilisé aussi par les tests automatiques)
        if (i?.getStringExtra("open") == "discover") {
            if (i.hasExtra("lat")) presetDiscoverCenter(i.getDoubleExtra("lat", 0.0), i.getDoubleExtra("lon", 0.0), i.getStringExtra("label") ?: "ce point")
            OpenDiscover.value = true
        }
    }
}

/** Demande d'ouverture directe de l'écran de recherche. */
val OpenDiscover = mutableStateOf(false)

@Composable
fun App(store: RouteStore, importUri: MutableState<Uri?>) {
    val ctx = LocalContext.current
    val appScope = rememberCoroutineScope()
    var screen by androidx.compose.runtime.saveable.rememberSaveable(saver = ScreenSaver) { mutableStateOf<Screen>(Screen.Home) }
    // onglet de l'accueil, gardé quand on revient du planificateur ; la Carte au démarrage
    var homeTab by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(0) }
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

    LaunchedEffect(OpenDiscover.value) {
        if (OpenDiscover.value) { OpenDiscover.value = false; homeTab = 0; screen = Screen.Home }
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
            onDelete = { store.delete(it.id); WatchSync.removeCourse(ctx, it.id); routes = store.all() },
            onShowJob = { sendTarget = SendTarget("", null, null) },
            onRename = { r, n ->
                val nr = r.copy(name = n); store.save(nr); routes = store.all()
                if (r.id in WatchSync.acks.value || r.id in WatchSync.pending.value) appScope.launch { WatchSync.putCourse(ctx, nr) }
            },
            onLive = { screen = Screen.Live },
            onDiscover = { homeTab = 0 },
            onOpenHike = { screen = Screen.HikeDetail(it) },
            tab = homeTab, onTab = { homeTab = it },
            onImportedTrek = { r -> routes = store.all(); screen = Screen.Planner(r) },
        )
        is Screen.Discover -> {
            BackHandler { screen = Screen.Home }
            DiscoverScreen(onBack = { screen = Screen.Home }, onImported = { r -> routes = store.all(); screen = Screen.Planner(r) })
        }
        is Screen.Live -> {
            BackHandler { screen = Screen.Home }
            LiveScreen(onBack = { screen = Screen.Home }, onEdit = { st -> screen = Screen.Planner(null, st) })
        }
        is Screen.Fix -> {
            val back = { screen = Screen.HikeDetail(s.hikeId) }
            BackHandler { back() }
            FixScreen(s.hikeId, onDone = back)
        }
        is Screen.HikeDetail -> {
            BackHandler { screen = Screen.Home }
            HikeDetailScreen(s.hikeId, onBack = { screen = Screen.Home }, onOpenRoute = { screen = Screen.Planner(it) }, onFix = { screen = Screen.Fix(it) })
        }
        is Screen.Planner -> {
            BackHandler { screen = Screen.Home }
            PlannerScreen(
                initial = s.route,
                onBack = { screen = Screen.Home },
                onSave = { r ->
                    store.save(r); routes = store.all()
                    // déjà sur la montre : la version modifiée la remplace automatiquement
                    val synced = r.id in WatchSync.acks.value || r.id in WatchSync.pending.value
                    if (synced) appScope.launch { WatchSync.putCourse(ctx, r) }
                    Toast.makeText(ctx, if (synced) "Enregistré · mis à jour sur la montre" else "Enregistré", Toast.LENGTH_SHORT).show()
                },
                onSendRoute = { r -> store.save(r); routes = store.all(); sendTarget = SendTarget(r.name, r, null) },
                onSendZone = { box -> sendTarget = SendTarget("Zone ${java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale.FRANCE).format(java.util.Date())}", null, box) },
                reference = s.live?.route ?: emptyList(),
                startAt = s.live?.let { TP(it.lat, it.lon) },
                onSendRouteOnly = if (s.live == null) null else { r ->
                    store.save(r); routes = store.all()
                    LiveHike.sendRoute(ctx, r) { ok ->
                        Toast.makeText(ctx, if (ok) "Trajet envoyé à la montre ✓" else "Montre injoignable", Toast.LENGTH_LONG).show()
                    }
                    screen = Screen.Live
                },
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
    onLive: () -> Unit,
    onOpenHike: (String) -> Unit,
    onDiscover: () -> Unit,
    tab: Int,
    onTab: (Int) -> Unit,
    onImportedTrek: (Route) -> Unit,
) {
    val live by LiveHike.state.collectAsState()
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    val appCtx = LocalContext.current
    androidx.compose.runtime.DisposableEffect(owner) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e -> if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) LiveHike.request(appCtx) }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }
    val job by PackJob.state.collectAsState()
    val sharing by LiveShare.active.collectAsState()
    var toRename by remember { mutableStateOf<Route?>(null) }
    val ctx = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(onImport) }
    var toDelete by remember { mutableStateOf<Route?>(null) }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            if (tab != 0) TopAppBar(
                title = {
                    Column {
                        Text("Carte Rando", fontWeight = FontWeight.Bold)
                        Text(
                            when (tab) { 1 -> when (routes.size) { 0 -> "Aucun itinéraire"; 1 -> "1 itinéraire"; else -> "${routes.size} itinéraires" }; 2 -> "Historique des sorties"; else -> "Sécurité" },
                            fontSize = 12.sp, color = Color.White.copy(alpha = 0.8f),
                        )
                    }
                },
                actions = {
                    if (tab == 1) {
                        TextButton(onClick = onDiscover) { Text("🔍 Chercher", color = Color.White) }
                        TextButton(onClick = { picker.launch(arrayOf("*/*")) }) { Text("GPX", color = Color.White) }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Forest, titleContentColor = Color.White),
            )
        },
        bottomBar = {
            NavigationBar(containerColor = Color.White) {
                NavigationBarItem(selected = tab == 0, onClick = { onTab(0) }, icon = { Text("🧭", fontSize = 20.sp) }, label = { Text("Carte", maxLines = 1) })
                NavigationBarItem(selected = tab == 1, onClick = { onTab(1) }, icon = { Text("🗺️", fontSize = 20.sp) }, label = { Text("Itinéraires", maxLines = 1, softWrap = false) })
                NavigationBarItem(selected = tab == 2, onClick = { onTab(2) }, icon = { Text("🥾", fontSize = 20.sp) }, label = { Text("Randos", maxLines = 1) })
                NavigationBarItem(
                    selected = tab == 3, onClick = { onTab(3) },
                    icon = { Text(if (sharing) "📡" else "📍", fontSize = 20.sp) }, label = { Text(if (sharing) "Actif" else "Partage", maxLines = 1) },
                )
            }
        },
        floatingActionButton = {
            if (tab == 1) ExtendedFloatingActionButton(
                onClick = onNew, containerColor = Forest, contentColor = Color.White,
                icon = { Icon(Icons.Default.Add, contentDescription = null) }, text = { Text("Nouvel itinéraire") },
            )
        },
    ) { pad ->
        if (tab == 0) {
            Column(Modifier.padding(pad).fillMaxSize()) {
                live?.takeIf { it.fresh }?.let { l -> Box(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) { LiveCard(l, onOpen = onLive) } }
                Box(Modifier.weight(1f)) { DiscoverScreen(onBack = null, onImported = onImportedTrek, embedded = true) }
            }
            return@Scaffold
        }
        Column(Modifier.padding(pad).fillMaxSize().padding(horizontal = 12.dp)) {
            live?.takeIf { it.fresh }?.let { l ->
                Spacer(Modifier.height(10.dp))
                LiveCard(l, onOpen = onLive)
            }
            job?.let { j ->
                Spacer(Modifier.height(10.dp))
                Card(
                    onClick = onShowJob, modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                ) {
                    Column(Modifier.padding(14.dp)) {
                        Text("⌚ ${j.name}", fontWeight = FontWeight.Bold)
                        Text(j.status, style = MaterialTheme.typography.bodySmall)
                        if (j.finished && j.resumable) TextButton(onClick = { PackJob.resume(ctx) }) { Text("Reprendre l'envoi") }
                        if (!j.finished) {
                            Spacer(Modifier.height(6.dp))
                            val p = j.progress
                            if (p == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                            else LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            when (tab) {
                2 -> HikesList(onOpenHike = onOpenHike)
                3 -> ShareScreen()
                else -> {
                    if (routes.isEmpty()) EmptyRoutes()
                    // « À faire » d'abord ; ceux déjà parcourus sont rangés à part (repliés)
                    val doneVersion by RouteDone.version.collectAsState()
                    val doneAt = remember(routes, doneVersion) { routes.associate { it.id to RouteDone.get(ctx, it.id) } }
                    val todo = routes.filter { (doneAt[it.id] ?: 0L) == 0L }
                    val done = routes.filter { (doneAt[it.id] ?: 0L) > 0L }.sortedByDescending { doneAt[it.id] }
                    var showDone by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        contentPadding = PaddingValues(bottom = 90.dp),
                    ) {
                        if (done.isNotEmpty() && todo.isNotEmpty()) item(key = "h-todo") {
                            Text("À FAIRE · ${todo.size}", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Stone, letterSpacing = 0.5.sp)
                        }
                        if (done.isNotEmpty() && todo.isEmpty()) item(key = "h-none") {
                            Text("Tout est fait ! Prépare une nouvelle rando avec « Nouvel itinéraire » ou « 🔍 Chercher ».", fontSize = 14.sp, color = Stone)
                        }
                        items(todo, key = { it.id }) { r ->
                            RouteCard(
                                r, onOpen = { onOpen(r) }, onSend = { onSend(r) }, onRename = { toRename = r },
                                onGpx = { shareGpx(ctx, r) }, onDelete = { toDelete = r },
                                doneAt = 0L, onToggleDone = { RouteDone.mark(ctx, r.id, System.currentTimeMillis()) },
                            )
                        }
                        if (done.isNotEmpty()) item(key = "h-done") {
                            Row(Modifier.fillMaxWidth().clickable { showDone = !showDone }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text("DÉJÀ FAITS · ${done.size}", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Stone, letterSpacing = 0.5.sp, modifier = Modifier.weight(1f))
                                    Text(if (showDone) "Masquer ▴" else "Afficher ▾", fontSize = 13.sp, color = MaterialTheme.colorScheme.primary)
                            }
                        }
                        if (showDone) items(done, key = { "d" + it.id }) { r ->
                            RouteCard(
                                r, onOpen = { onOpen(r) }, onSend = { onSend(r) }, onRename = { toRename = r },
                                onGpx = { shareGpx(ctx, r) }, onDelete = { toDelete = r },
                                doneAt = doneAt[r.id] ?: 0L, onToggleDone = { RouteDone.unmark(ctx, r.id) },
                            )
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
            text = { OutlinedTextField(value = tmp, onValueChange = { tmp = it }, singleLine = true) },
            confirmButton = { TextButton(onClick = { if (tmp.isNotBlank()) onRename(r, tmp.trim()); toRename = null }) { Text("OK") } },
            dismissButton = { TextButton(onClick = { toRename = null }) { Text("Annuler") } },
        )
    }

    toDelete?.let { r ->
        AlertDialog(
            onDismissRequest = { toDelete = null },
            title = { Text("Supprimer cet itinéraire ?") },
            text = { Text(r.name) },
            confirmButton = { TextButton(onClick = { onDelete(r); toDelete = null }) { Text("Supprimer", color = Color(0xFFC92A2A)) } },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text("Annuler") } },
        )
    }
}

@Composable
fun EmptyRoutes() {
    Card(colors = CardDefaults.cardColors(containerColor = Color.White), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp)) {
            Text("Prépare ta première rando", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(8.dp))
            Text("1. « Nouvel itinéraire » : touche la carte pour poser des points, le tracé suit les sentiers.", fontSize = 14.sp)
            Text("2. Ou « 🔍 Chercher » : randonnées balisées autour de toi ou d'un lieu, importées en un geste.", fontSize = 14.sp)
            Text("   Ou « GPX » pour un fichier (Visorando, IGNrando, Komoot…).", fontSize = 14.sp)
            Text("3. « ⌚ Montre » : le tracé et la carte topo partent sur la montre, hors ligne.", fontSize = 14.sp)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun RouteCard(
    r: Route, onOpen: () -> Unit, onSend: () -> Unit, onRename: () -> Unit, onGpx: () -> Unit, onDelete: () -> Unit,
    doneAt: Long = 0L, onToggleDone: () -> Unit = {},
) {
    var menu by remember { mutableStateOf(false) }
    Card(
        onClick = onOpen, modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            RouteThumbnail(r.points, Modifier.size(64.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(r.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(4.dp))
                Text(
                    androidx.compose.ui.text.buildAnnotatedString {
                        val b = androidx.compose.ui.text.SpanStyle(fontWeight = FontWeight.SemiBold)
                        val nb = "\u00a0"
                        pushStyle(b); append(Geo.fmtKm(r.distance).replace(" ", nb)); pop(); append(" · ")
                        pushStyle(b.copy(color = UpColor)); append("↗${nb}${r.climb.first.toInt()}${nb}m"); pop()
                    },
                    fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(6.dp))
                // passe à la ligne plutôt que de couper (grands caractères)
                androidx.compose.foundation.layout.FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    DifficultyBadge(r.difficulty, r.sac)
                    StatChip("⏱", Effort.fmt(r.hours))
                    if (!r.editable) StatChip("📄", "GPX")
                    if (r.markers.isNotEmpty()) StatChip("📍", "${r.markers.size}")
                }
                if (doneAt > 0) Text(
                    "✓ fait le " + java.text.SimpleDateFormat("d MMM yyyy", java.util.Locale.FRANCE).format(java.util.Date(doneAt)),
                    fontSize = 12.sp, color = Forest, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 4.dp),
                )
                // état sur la montre : reçu (✓), en attente de connexion (⏳)
                val acks by WatchSync.acks.collectAsState()
                val waiting by WatchSync.pending.collectAsState()
                val ack = acks[r.id]
                if (ack != null) Text(
                    "⌚ ✓ sur la montre" + if (ack.coverage < 0.9) " · ⚠ carte manquante" else "",
                    fontSize = 12.sp, color = if (ack.coverage < 0.9) Color(0xFFE8590C) else Forest, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp),
                ) else if (r.id in waiting) Text("⌚ ⏳ envoi dès que la montre est connectée", fontSize = 12.sp, color = Stone, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                FilledTonalButton(onClick = onSend, contentPadding = PaddingValues(horizontal = 12.dp)) { Text("⌚") }
                Box {
                    TextButton(onClick = { menu = true }) { Text("⋯", fontSize = 20.sp) }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text(if (r.editable) "Modifier" else "Voir") }, onClick = { menu = false; onOpen() })
                        DropdownMenuItem(text = { Text("Renommer") }, onClick = { menu = false; onRename() })
                        DropdownMenuItem(text = { Text("Exporter le GPX") }, onClick = { menu = false; onGpx() })
                        DropdownMenuItem(text = { Text(if (doneAt > 0) "Remettre dans « À faire »" else "Marquer comme fait") }, onClick = { menu = false; onToggleDone() })
                        DropdownMenuItem(text = { Text("Supprimer", color = Color(0xFFC92A2A)) }, onClick = { menu = false; onDelete() })
                    }
                }
            }
        }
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
