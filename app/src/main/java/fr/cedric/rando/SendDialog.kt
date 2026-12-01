package fr.cedric.rando

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

@Composable
fun SendDialog(target: SendTarget, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var ign by remember { mutableStateOf(true) }
    var otm by remember { mutableStateOf(false) }
    var corridor by remember { mutableStateOf(1000.0) }
    var maxZ by remember { mutableStateOf(16) }
    var estimate by remember { mutableStateOf<Pair<Int, Double>?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    var progress by remember { mutableStateOf<Float?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    var finished by remember { mutableStateOf(false) }
    val packId = remember { UUID.randomUUID().toString().take(8) }

    fun request(): PackRequest = PackRequest(
        id = target.route?.id ?: packId,
        name = target.name,
        route = target.route,
        zone = target.zone,
        layers = buildList { if (ign) add(Layer.IGN); if (otm) add(Layer.OTM) },
        corridorM = corridor,
        maxZ = maxZ,
    )

    LaunchedEffect(ign, otm, corridor, maxZ) {
        estimate = null
        val req = request()
        estimate = withContext(Dispatchers.Default) { PackBuilder.estimate(req) }
    }

    val running = job?.isActive == true

    AlertDialog(
        onDismissRequest = { if (!running) onClose() },
        title = { Text("Envoyer à la montre") },
        text = {
            Column {
                Text(target.name, fontWeight = FontWeight.Bold)
                target.route?.let { Text("${Geo.fmtKm(it.distance)} · D+ ${it.climb.first.toInt()} m", fontSize = 13.sp) }
                Spacer(Modifier.height(8.dp))
                if (status == null) {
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
                    Spacer(Modifier.height(6.dp))
                    val e = estimate
                    Text(
                        if (e == null) "Calcul…" else "≈ ${e.first} tuiles · ~${e.second.toInt().coerceAtLeast(1)} Mo",
                        color = if ((e?.first ?: 0) > 15000) Color(0xFFB00020) else Color.Unspecified,
                    )
                    if ((e?.first ?: 0) > 15000) Text("Beaucoup de tuiles : réduis la zone ou le détail.", fontSize = 12.sp, color = Color(0xFFB00020))
                } else {
                    Text(status!!)
                    Spacer(Modifier.height(8.dp))
                    if (!finished) {
                        val p = progress
                        if (p == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                        else LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        },
        confirmButton = {
            if (status == null) {
                TextButton(
                    enabled = (ign || otm) && estimate != null,
                    onClick = {
                        val req = request()
                        status = "Préparation…"
                        job = scope.launch {
                            try {
                                val dir = PackBuilder.build(ctx, req) { p ->
                                    if (p is PackProgress.Download) {
                                        status = "Téléchargement ${p.layer.label} : ${p.done}/${p.total}"
                                        progress = p.done.toFloat() / p.total
                                    }
                                }
                                status = "Envoi à la montre…"; progress = 0f
                                val ok = PackBuilder.send(ctx, req.id, dir) { p ->
                                    when (p) {
                                        is PackProgress.Send -> { status = "Envoi à la montre : ${p.file}"; progress = p.pct / 100f }
                                        is PackProgress.WaitAck -> { status = "Attente de la montre…"; progress = null }
                                        else -> {}
                                    }
                                }
                                status = if (ok) "✓ Reçu par la montre. Ouvre Carte Rando sur la montre."
                                else "Envoyé, mais la montre n'a pas confirmé. Ouvre Carte Rando sur la montre puis réessaie si besoin."
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                status = "Annulé"
                            } catch (e: Exception) {
                                status = "Erreur : ${e.message}"
                            }
                            finished = true
                        }
                    },
                ) { Text("Envoyer") }
            } else {
                TextButton(enabled = finished, onClick = onClose) { Text("Fermer") }
            }
        },
        dismissButton = {
            if (running) TextButton(onClick = { job?.cancel() }) { Text("Annuler") }
            else if (status == null) TextButton(onClick = onClose) { Text("Annuler") }
        },
    )
}
