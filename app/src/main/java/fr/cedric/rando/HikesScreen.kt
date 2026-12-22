package fr.cedric.rando

import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.horizontalScroll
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
fun HikesList(onOpen: (Route) -> Unit, onFix: (String) -> Unit = {}) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val version by HikeStore.version.collectAsState()
    var hikes by remember { mutableStateOf(emptyList<Hike>()) }
    LaunchedEffect(version) { hikes = withContext(Dispatchers.IO) { HikeStore.all(ctx) } }
    var toDelete by remember { mutableStateOf<Hike?>(null) }

    val hcAvailable = remember { HealthExport.available(ctx) }
    var hcOk by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) { if (hcAvailable) hcOk = HealthExport.hasAll(ctx) }
    val hcLauncher = rememberLauncherForActivityResult(PermissionController.createRequestPermissionResultContract()) {
        scope.launch {
            hcOk = HealthExport.hasAll(ctx)
            if (HealthExport.hasPermissions(ctx)) {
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
        ProfileCard()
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
                                (if (h.kcal > 0) " · 🔥 ${h.kcal} kcal" else "") +
                                (if (h.avgBpm > 0) " · ♥ ${h.avgBpm}/${h.maxBpm}" else "") +
                                if (h.marks.isNotEmpty()) " · 📍 ${h.marks.size} point(s)" else "",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        }
                      }
                        Row(Modifier.horizontalScroll(androidx.compose.foundation.rememberScrollState())) {
                            TextButton(onClick = { onOpen(h.toRoute()) }) { Text("Carte") }
                            TextButton(onClick = { onFix(h.id) }) { Text(if (h.corrected) "✓ Corrigée" else "✨ Corriger") }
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


/** Profil utilisé pour estimer les calories (envoyé à la montre). */
object UserProfile {
    private fun p(ctx: android.content.Context) = ctx.getSharedPreferences("profile", android.content.Context.MODE_PRIVATE)
    fun json(ctx: android.content.Context): org.json.JSONObject = p(ctx).let {
        org.json.JSONObject().put("w", it.getFloat("w", 75f).toDouble()).put("h", it.getFloat("h", 175f).toDouble())
            .put("a", it.getInt("a", 40)).put("m", it.getBoolean("m", true)).put("pack", it.getFloat("pack", 5f).toDouble())
    }
    fun save(ctx: android.content.Context, w: Float, h: Float, a: Int, m: Boolean, pack: Float) {
        p(ctx).edit().putFloat("w", w).putFloat("h", h).putInt("a", a).putBoolean("m", m).putFloat("pack", pack).apply()
        sendToWatch(ctx)
    }
    fun sendToWatch(ctx: android.content.Context) {
        val data = json(ctx).toString().toByteArray()
        com.google.android.gms.wearable.Wearable.getNodeClient(ctx).connectedNodes.addOnSuccessListener { nodes ->
            nodes.forEach { com.google.android.gms.wearable.Wearable.getMessageClient(ctx).sendMessage(it.id, "/rando-profile", data) }
        }
    }
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun ProfileCard() {
    val ctx = LocalContext.current
    var edit by remember { mutableStateOf(false) }
    var j by remember { mutableStateOf(UserProfile.json(ctx)) }
    LaunchedEffect(Unit) { runCatching { UserProfile.sendToWatch(ctx) } }
    Card(
        onClick = { edit = true }, modifier = Modifier.fillMaxWidth(),
        colors = androidx.compose.material3.CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text("🔥", fontSize = androidx.compose.ui.unit.TextUnit.Unspecified)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text("Profil pour les calories", fontWeight = FontWeight.SemiBold)
                Text(
                    "${j.getDouble("w").toInt()} kg · ${j.getDouble("h").toInt()} cm · ${j.getInt("a")} ans · " +
                        (if (j.getBoolean("m")) "homme" else "femme") + " · sac ${j.getDouble("pack").toInt()} kg",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Text("Modifier", color = MaterialTheme.colorScheme.primary)
        }
    }
    Spacer(Modifier.height(8.dp))
    if (edit) {
        var w by remember { mutableStateOf(j.getDouble("w").toInt().toString()) }
        var h by remember { mutableStateOf(j.getDouble("h").toInt().toString()) }
        var a by remember { mutableStateOf(j.getInt("a").toString()) }
        var m by remember { mutableStateOf(j.getBoolean("m")) }
        var pk by remember { mutableStateOf(j.getDouble("pack").toInt().toString()) }
        val num = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number)
        AlertDialog(
            onDismissRequest = { edit = false },
            title = { Text("Profil") },
            text = {
                Column {
                    androidx.compose.material3.OutlinedTextField(w, { w = it }, label = { Text("Poids (kg)") }, singleLine = true, keyboardOptions = num)
                    androidx.compose.material3.OutlinedTextField(h, { h = it }, label = { Text("Taille (cm)") }, singleLine = true, keyboardOptions = num)
                    androidx.compose.material3.OutlinedTextField(a, { a = it }, label = { Text("Âge") }, singleLine = true, keyboardOptions = num)
                    androidx.compose.material3.OutlinedTextField(pk, { pk = it }, label = { Text("Poids du sac (kg)") }, singleLine = true, keyboardOptions = num)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        androidx.compose.material3.FilterChip(selected = m, onClick = { m = true }, label = { Text("Homme") })
                        androidx.compose.material3.FilterChip(selected = !m, onClick = { m = false }, label = { Text("Femme") })
                    }
                    Text("Avec le pouls de la montre, l'estimation est bien plus juste.", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    UserProfile.save(
                        ctx, w.toFloatOrNull() ?: 75f, h.toFloatOrNull() ?: 175f, a.toIntOrNull() ?: 40, m, pk.toFloatOrNull() ?: 5f,
                    )
                    j = UserProfile.json(ctx); edit = false
                }) { Text("Enregistrer") }
            },
            dismissButton = { TextButton(onClick = { edit = false }) { Text("Annuler") } },
        )
    }
}
