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
import androidx.compose.material3.Surface
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.sp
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
fun HikesList(onOpenHike: (String) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val version by HikeStore.version.collectAsState()
    // randos + vignette pré-calculée (hors du fil d'affichage : la liste reste fluide)
    var hikes by remember { mutableStateOf<List<Pair<Hike, List<TP>>>?>(null) }
    LaunchedEffect(version) {
        hikes = withContext(Dispatchers.IO) { HikeStore.all(ctx).map { h -> h to thin(h.samples.map { TP(it.lat, it.lon, it.alt) }, 120) } }
    }

    val hcAvailable = remember { HealthExport.available(ctx) }
    var hcOk by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) { if (hcAvailable) hcOk = HealthExport.hasAll(ctx) }
    val hcLauncher = rememberLauncherForActivityResult(PermissionController.createRequestPermissionResultContract()) {
        scope.launch {
            hcOk = HealthExport.hasAll(ctx)
            if (HealthExport.hasPermissions(ctx)) {
                // envoie ce qui ne l'a pas encore été
                withContext(Dispatchers.IO) { HikeStore.all(ctx).filter { !it.exported }.forEach { h -> runCatching { HealthExport.export(ctx, h) } } }
            }
        }
    }

    val list = hikes
    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item { ProfileCard() }
        if (hcAvailable && !hcOk) item {
            Surface(color = Color.White, shape = RoundedCornerShape(16.dp), onClick = { hcLauncher.launch(HealthExport.PERMISSIONS) }) {
                Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Text("❤", fontSize = 20.sp, color = Color(0xFFE03131))
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Relier à Samsung Health", fontWeight = FontWeight.SemiBold)
                        Text("Tes randos y seront envoyées automatiquement.", style = MaterialTheme.typography.bodySmall, color = Stone)
                    }
                    Text("Autoriser", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        if (!hcAvailable) item {
            Text("Health Connect n'est pas installé : il sert à l'envoi vers Samsung Health.", style = MaterialTheme.typography.bodySmall, color = Stone)
        }
        if (list != null && list.isEmpty()) item {
            Column(Modifier.fillMaxWidth().padding(top = 32.dp, start = 24.dp, end = 24.dp), horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
                Text("🥾", fontSize = 40.sp)
                Spacer(Modifier.height(8.dp))
                Text("Aucune rando enregistrée", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(4.dp))
                Text(
                    "En fin de rando, quitte la carte sur la montre : la sortie arrive ici dès que le téléphone est à proximité.",
                    style = MaterialTheme.typography.bodyMedium, color = Stone, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
            }
        }
        if (list != null) items(list, key = { it.first.id }) { (h, thumb) -> HikeRow(h, thumb) { onOpenHike(h.id) } }
    }
}

@Composable
private fun HikeRow(h: Hike, thumb: List<TP>, onClick: () -> Unit) {
    val df = remember { SimpleDateFormat("EEE d MMM yyyy", Locale.FRANCE) }
    Surface(color = Color.White, shape = RoundedCornerShape(16.dp), onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            RouteThumbnail(thumb, Modifier.size(56.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(h.name, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                Spacer(Modifier.height(2.dp))
                Text(
                    "${Geo.fmtKm(h.walked)} · ${fmtDuration(h.durationMs)} · ↗ ${h.ascent.toInt()} m".replace("↗ ", "↗\u00a0").replace(" m", "\u00a0m"),
                    fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 2,
                )
                Text(
                    df.format(Date(h.start)).replaceFirstChar { it.uppercase() } + (if (h.avgBpm > 0) " · ♥\u00a0${h.avgBpm}" else "") + (if (h.exported) " · S.\u00a0Health\u00a0✓" else ""),
                    fontSize = 12.sp, color = Stone, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
            }
            Text("›", fontSize = 22.sp, color = Stone, modifier = Modifier.padding(start = 6.dp))
        }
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
