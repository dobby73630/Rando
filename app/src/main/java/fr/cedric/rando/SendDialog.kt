package fr.cedric.rando

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import androidx.compose.foundation.clickable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

@Composable
fun SendDialog(target: SendTarget, onClose: () -> Unit) {
    val ctx = LocalContext.current
    var ign by remember { mutableStateOf(true) }
    var otm by remember { mutableStateOf(false) }
    var corridor by remember { mutableStateOf(1000.0) }
    var maxZ by remember { mutableStateOf(16) }
    var packName by remember { mutableStateOf(target.name) }
    var wifi by remember { mutableStateOf(true) }
    var estimate by remember { mutableStateOf<Pair<Int, Double>?>(null) }
    val js by PackJob.state.collectAsState()
    val status = js?.status
    val progress = js?.progress
    val finished = js?.finished ?: false
    val packId = remember { UUID.randomUUID().toString().take(8) }
    val scope = rememberCoroutineScope()
    // itinéraire : envoi léger (quelques Ko, cartes déjà sur la montre) ou avec la carte de la zone
    var mode by remember { mutableStateOf(if (target.route != null) 0 else 1) }
    var watchMaps by remember { mutableStateOf<List<WatchSync.WatchMap>?>(null) }
    var mapsChecked by remember { mutableStateOf(false) }
    var courseStatus by remember { mutableStateOf<String?>(null) }
    var courseDone by remember { mutableStateOf(false) }
    val cover = target.route?.let { r -> watchMaps?.let { WatchSync.coverage(r.points, it) } }
    LaunchedEffect(Unit) {
        if (target.route != null && js == null) {
            watchMaps = WatchSync.watchMaps(ctx)
            mapsChecked = true
            // pas de carte de la montre sur ce tracé : on propose d'emblée l'envoi avec la carte
            val c = target.route.let { r -> watchMaps?.let { WatchSync.coverage(r.points, it) } }
            if (c != null && c.first < 0.9) mode = 1
        }
    }
    fun sendCourse() {
        val r = target.route ?: return
        courseStatus = "Envoi…"
        scope.launch {
            val t0 = System.currentTimeMillis()
            val ok = WatchSync.putCourse(ctx, r.copy(name = packName.ifBlank { r.name }))
            if (!ok) { courseStatus = "Envoi impossible : la montre n'est pas jumelée à ce téléphone (appli Galaxy Wearable). Réessaie une fois jumelée."; courseDone = true; return@launch }
            courseStatus = "Envoyé. La montre le reçoit dès qu'elle est connectée…"
            val ack = withTimeoutOrNull(20_000) { WatchSync.acks.first { (it[r.id]?.t ?: 0L) >= t0 } }
            courseStatus = if (ack != null) "✓ Reçu par la montre" + (ack[r.id]?.let { a ->
                if (a.coverage >= 0.9) " · carte : ${a.map}" else " · ⚠ pas de carte pour toute la zone"
            } ?: "") else "Envoyé ✓ — la montre le recevra dès qu'elle sera connectée (⏳ visible dans la liste)."
            courseDone = true
        }
    }

    fun request(): PackRequest = PackRequest(
        id = target.route?.id ?: packId,
        name = packName.ifBlank { target.name },
        route = target.route,
        zone = target.zone,
        layers = buildList { if (ign) add(Layer.IGN); if (otm) add(Layer.OTM) },
        corridorM = corridor,
        maxZ = maxZ,
        wifi = wifi,
    )

    LaunchedEffect(ign, otm, corridor, maxZ) {
        estimate = null
        val req = request()
        estimate = withContext(Dispatchers.Default) { PackBuilder.estimate(req) }
    }

    val running = js != null && !finished

    AlertDialog(
        onDismissRequest = { if (finished) PackJob.dismiss(); onClose() },
        title = { Text("Envoyer à la montre") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(js?.name ?: target.name, fontWeight = FontWeight.Bold)
                target.route?.let { Text("${Geo.fmtKm(it.distance)} · D+ ${it.climb.first.toInt()} m", fontSize = 13.sp) }
                Spacer(Modifier.height(8.dp))
                if (courseStatus != null) {
                    Text(courseStatus!!)
                    if (!courseDone) { Spacer(Modifier.height(8.dp)); LinearProgressIndicator(Modifier.fillMaxWidth()) }
                } else if (status == null) {
                    if (target.route != null) {
                        val okMap = cover != null && cover.first >= 0.9
                        SendOption(
                            selected = mode == 0, onClick = { mode = 0 },
                            title = "Itinéraire seul", hint = "quelques secondes",
                            detail = when {
                                !mapsChecked -> "Vérification des cartes de la montre…"
                                watchMaps == null -> "Montre injoignable : il partira dès qu'elle sera connectée."
                                cover == null || cover.first <= 0.0 -> "⚠ Aucune carte de la montre ne couvre ce tracé."
                                cover.first < 0.9 -> "⚠ Les cartes de la montre couvrent ${(cover.first * 100).toInt()} % du tracé."
                                else -> "✓ Carte déjà sur la montre (${cover.second})."
                            },
                            detailColor = if (okMap) Color(0xFF2F5D3A) else if (cover != null) Color(0xFFE8590C) else Color.Gray,
                        )
                        Spacer(Modifier.height(8.dp))
                        SendOption(
                            selected = mode == 1, onClick = { mode = 1 },
                            title = "Itinéraire + carte de la zone", hint = "quelques minutes",
                            detail = "La carte reste sur la montre pour les autres itinéraires du coin.", detailColor = Color.Gray,
                        )
                        Spacer(Modifier.height(12.dp))
                    }
                    OutlinedTextField(
                        value = packName, onValueChange = { packName = it }, singleLine = true,
                        label = { Text("Nom sur la montre") }, modifier = Modifier.fillMaxWidth(),
                    )
                    if (mode == 1) {
                    Text("Fond de carte", fontWeight = FontWeight.Bold)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = ign, onCheckedChange = { ign = it }); Text("Plan IGN")
                        Checkbox(checked = otm, onCheckedChange = { otm = it }); Text("OpenTopoMap")
                    }
                    if (target.route != null) {
                        Text("Largeur autour du tracé", fontWeight = FontWeight.Bold)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            listOf(500.0 to "500 m", 1000.0 to "1 km", 2000.0 to "2 km", 5000.0 to "5 km").forEach { (v, l) ->
                                RadioButton(selected = corridor == v, onClick = { corridor = v }); Text(l, fontSize = 13.sp)
                            }
                        }
                    }
                    Text("Détail max", fontWeight = FontWeight.Bold)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        listOf(15 to "Normal", 16 to "Fin", 17 to "Très fin").forEach { (v, l) ->
                            RadioButton(selected = maxZ == v, onClick = { maxZ = v }); Text(l, fontSize = 13.sp)
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = wifi, onCheckedChange = { wifi = it })
                        Column {
                            Text("Transfert Wi-Fi (rapide)")
                            Text("Montre et téléphone sur le même Wi-Fi, ou montre sur le partage de connexion. Sinon Bluetooth.", fontSize = 11.sp, color = Color.Gray)
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    val e = estimate
                    Text(
                        if (e == null) "Calcul…" else "≈ ${e.first} tuiles · ~${e.second.toInt().coerceAtLeast(1)} Mo",
                        color = if ((e?.first ?: 0) > 15000) Color(0xFFB00020) else Color.Unspecified,
                    )
                    if ((e?.first ?: 0) > 15000) Text("Beaucoup de tuiles : réduis la zone ou le détail.", fontSize = 12.sp, color = Color(0xFFB00020))
                    }
                } else {
                    Text(status)
                    Spacer(Modifier.height(8.dp))
                    if (!finished) Text("Tu peux réduire l'appli : ça continue en arrière-plan.", fontSize = 12.sp, color = Color.Gray)
                    Spacer(Modifier.height(4.dp))
                    if (!finished) {
                        val p = progress
                        if (p == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                        else LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        },
        confirmButton = {
            if (courseStatus != null) {
                TextButton(enabled = courseDone, onClick = onClose) { Text("Fermer") }
            } else if (status == null && mode == 0) {
                TextButton(onClick = { sendCourse() }) { Text("Envoyer") }
            } else if (status == null) {
                TextButton(
                    enabled = (ign || otm) && estimate != null,
                    onClick = { PackJob.start(ctx, request()) },
                ) { Text("Envoyer") }
            } else if (finished && js?.resumable == true) {
                TextButton(onClick = { PackJob.resume(ctx) }) { Text("Reprendre") }
            } else if (finished) {
                TextButton(onClick = { PackJob.dismiss(); onClose() }) { Text("Fermer") }
            } else {
                TextButton(onClick = onClose) { Text("Masquer") }
            }
        },
        dismissButton = {
            if (courseStatus != null) {}
            else if (running) TextButton(onClick = { PackJob.cancel(ctx) }) { Text("Annuler") }
            else if (status == null) TextButton(onClick = onClose) { Text("Annuler") }
            else if (finished && js?.resumable == true) TextButton(onClick = { PackJob.dismiss(); onClose() }) { Text("Abandonner") }
        },
    )
}


/** Choix sous forme de carte : toute la zone est cliquable, le choix actif est encadré. */
@Composable
private fun SendOption(selected: Boolean, onClick: () -> Unit, title: String, hint: String, detail: String, detailColor: Color) {
    androidx.compose.material3.Surface(
        onClick = onClick, shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
        color = if (selected) Color(0xFFDCE8D5) else Color.White,
        border = androidx.compose.foundation.BorderStroke(if (selected) 2.dp else 1.dp, if (selected) Color(0xFF2F5D3A) else Color(0xFFD5D1C6)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            RadioButton(selected = selected, onClick = null)
            androidx.compose.foundation.layout.Spacer(Modifier.width(10.dp))
            Column {
                Text(title, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                Text(hint, fontSize = 12.sp, color = Color.Gray)
                Text(detail, fontSize = 12.sp, color = detailColor, modifier = Modifier.padding(top = 2.dp))
            }
        }
    }
}
