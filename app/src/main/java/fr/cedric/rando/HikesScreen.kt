package fr.cedric.rando

import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.health.connect.client.PermissionController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

fun fmtDuration(ms: Long): String {
    val m = ms / 60_000
    return if (m >= 60) "${m / 60} h ${String.format(Locale.FRANCE, "%02d", m % 60)}" else "$m min"
}

@Composable
fun HikesList(onOpen: (Route) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val version by HikeStore.version.collectAsState()
    var hikes by remember { mutableStateOf(emptyList<Hike>()) }
    LaunchedEffect(version) { hikes = withContext(Dispatchers.IO) { HikeStore.all(ctx) } }
    var toDelete by remember { mutableStateOf<Hike?>(null) }

    val hcAvailable = remember { HealthExport.available(ctx) }
    var hcOk by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) { if (hcAvailable) hcOk = HealthExport.hasPermissions(ctx) }
    val hcLauncher = rememberLauncherForActivityResult(PermissionController.createRequestPermissionResultContract()) {
        scope.launch {
            hcOk = HealthExport.hasPermissions(ctx)
            if (hcOk) {
                // envoie ce qui ne l'a pas encore été
                HikeStore.all(ctx).filter { !it.exported }.forEach { h -> runCatching { HealthExport.export(ctx, h) } }
            }
        }
    }

    fun export(h: Hike) = scope.launch {
        val msg = runCatching { withContext(Dispatchers.IO) { HealthExport.export(ctx, h) }; "Envoyée vers Samsung Health ✓" }
            .getOrElse { "Samsung Health : ${it.message}" }
        Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
    }

    Column {
        if (!hcAvailable) {
            Text("Health Connect n'est pas installé : nécessaire pour l'envoi vers Samsung Health.", style = MaterialTheme.typography.bodySmall, color = Color(0xFFB00020))
        } else if (!hcOk) {
            Button(onClick = { hcLauncher.launch(HealthExport.PERMISSIONS) }, modifier = Modifier.fillMaxWidth()) { Text("Autoriser Samsung Health") }
            Text("Les randos seront ensuite envoyées automatiquement.", style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(8.dp))
        }
        if (hikes.isEmpty()) {
            Text(
                "Aucune rando enregistrée.\n\nSur la montre, quitte la carte en fin de rando : la sortie est enregistrée puis envoyée ici (téléphone à proximité).",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        val df = remember { SimpleDateFormat("EEE d MMM yyyy · HH:mm", Locale.FRANCE) }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(hikes, key = { it.id }) { h ->
                Card(
                    Modifier.fillMaxWidth(),
                    colors = androidx.compose.material3.CardDefaults.cardColors(containerColor = Color.White),
                ) {
                    Column(Modifier.padding(12.dp)) {
                      Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        val track = remember(h.id) { h.samples.map { TP(it.lat, it.lon, it.alt) } }
                        RouteThumbnail(track, Modifier.size(64.dp))
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                        Text(h.name, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                        Text(df.format(Date(h.start)), style = MaterialTheme.typography.bodySmall)
                        Text(
                            "${Geo.fmtKm(h.walked)} · ${fmtDuration(h.durationMs)} (en mouvement ${fmtDuration(h.movingMs)})",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            "D+ ${h.ascent.toInt()} m · D- ${h.descent.toInt()} m" +
                                if (h.avgBpm > 0) " · ♥ moy ${h.avgBpm} / max ${h.maxBpm}" else "",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        }
                      }
                        Row {
                            TextButton(onClick = { onOpen(h.toRoute()) }) { Text("Carte") }
                            TextButton(onClick = { export(h) }) { Text(if (h.exported) "✓ S. Health" else "→ S. Health") }
                            TextButton(onClick = {
                                val safe = h.name.replace(Regex("[^A-Za-z0-9À-ÿ _-]"), "_").take(40)
                                val f = File(ctx.cacheDir, "$safe ${SimpleDateFormat("yyyy-MM-dd", Locale.FRANCE).format(Date(h.start))}.gpx")
                                f.writeText(HikeStore.gpx(h))
                                val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
                                ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                                    type = "application/gpx+xml"; putExtra(Intent.EXTRA_STREAM, uri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }, "Exporter le GPX"))
                            }) { Text("GPX") }
                            TextButton(onClick = { toDelete = h }) { Text("Suppr.", color = Color(0xFFB00020)) }
                        }
                    }
                }
            }
        }
    }

    toDelete?.let { h ->
        AlertDialog(
            onDismissRequest = { toDelete = null },
            title = { Text("Supprimer cette rando ?") },
            text = { Text("${h.name}\n(Elle reste dans Samsung Health si elle y a été envoyée.)") },
            confirmButton = { TextButton(onClick = { HikeStore.delete(ctx, h); toDelete = null }) { Text("Supprimer") } },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text("Annuler") } },
        )
    }
}
