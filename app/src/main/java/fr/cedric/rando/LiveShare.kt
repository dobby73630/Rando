package fr.cedric.rando

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.telephony.SmsManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Partage de position par SMS à intervalles réguliers (sans compte ni serveur). */
object LiveShare {
    val active = MutableStateFlow(false)
    val lastSent = MutableStateFlow<Long?>(null)
    val lastError = MutableStateFlow<String?>(null)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("share", Context.MODE_PRIVATE)
    fun numbers(ctx: Context) = prefs(ctx).getString("numbers", "") ?: ""
    fun who(ctx: Context) = prefs(ctx).getString("who", "") ?: ""
    fun interval(ctx: Context) = prefs(ctx).getInt("interval", 30)
    fun save(ctx: Context, numbers: String, who: String, interval: Int) =
        prefs(ctx).edit().putString("numbers", numbers).putString("who", who).putInt("interval", interval).apply()

    fun smsIntent(nums: List<String>, body: String): Intent =
        Intent(Intent.ACTION_SENDTO, android.net.Uri.parse("smsto:" + nums.joinToString(";")))
            .putExtra("sms_body", body).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun canSendAuto(ctx: Context) =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED

    fun start(ctx: Context) = ContextCompat.startForegroundService(ctx, Intent(ctx, LiveShareService::class.java))
    fun stop(ctx: Context) = ctx.startService(Intent(ctx, LiveShareService::class.java).setAction("stop"))
}

class LiveShareService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("share", "Partage de position", NotificationManager.IMPORTANCE_LOW))
        val stopPi = PendingIntent.getService(this, 3, Intent(this, LiveShareService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        val notif = NotificationCompat.Builder(this, "share")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("Partage de position actif")
            .setContentText("SMS toutes les ${LiveShare.interval(this)} min")
            .setOngoing(true)
            .addAction(0, "Arrêter", stopPi)
            .build()
        ServiceCompat.startForeground(this, 9, notif, if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0)

        if (intent?.action == "stop") {
            job?.cancel()
            scope.launch {
                sendPosition(final = true)
                LiveShare.active.value = false
                ServiceCompat.stopForeground(this@LiveShareService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return START_NOT_STICKY
        }
        if (job?.isActive == true) return START_STICKY
        LiveShare.active.value = true
        wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CarteRando:share")
            .apply { acquire(14 * 60 * 60 * 1000L) }
        job = scope.launch {
            var first = true
            while (isActive) {
                sendPosition(start = first)
                first = false
                delay(LiveShare.interval(this@LiveShareService) * 60_000L)
            }
        }
        return START_STICKY
    }

    @SuppressLint("MissingPermission")
    private suspend fun sendPosition(start: Boolean = false, final: Boolean = false) {
        try {
            val loc: Location? = runCatching {
                LocationServices.getFusedLocationProviderClient(this).getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null).await()
            }.getOrNull()
            val who = LiveShare.who(this).ifBlank { "Je" }
            val time = SimpleDateFormat("HH:mm", Locale.FRANCE).format(Date())
            val head = when {
                start -> "🥾 $who part en rando. Position partagée toutes les ${LiveShare.interval(this)} min."
                final -> "✅ $who a terminé sa rando ($time)."
                else -> "📍 $who en rando à $time"
            }
            val body = if (loc != null) String.format(
                Locale.US, "%s https://maps.google.com/?q=%.5f,%.5f%s", head, loc.latitude, loc.longitude,
                if (loc.hasAltitude()) " (alt. ${loc.altitude.toInt()} m)" else "",
            ) else "$head (position GPS indisponible)"
            val nums = LiveShare.numbers(this).split(",", ";", " ").map { it.trim() }.filter { it.length >= 6 }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED) {
                val sms: SmsManager = if (Build.VERSION.SDK_INT >= 31) getSystemService(SmsManager::class.java)
                else @Suppress("DEPRECATION") SmsManager.getDefault()
                nums.forEach { n -> sms.sendMultipartTextMessage(n, null, sms.divideMessage(body), null, null) }
            } else {
                // envoi automatique bloqué (appli non vérifiée) : notification qui ouvre Messages, SMS prêt
                val nm = getSystemService(NotificationManager::class.java)
                nm.createNotificationChannel(NotificationChannel("share_manual", "Position à envoyer", NotificationManager.IMPORTANCE_HIGH))
                val pi = PendingIntent.getActivity(this, 4, LiveShare.smsIntent(nums, body), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                nm.notify(10, NotificationCompat.Builder(this, "share_manual")
                    .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                    .setContentTitle("📍 Envoyer ma position")
                    .setContentText("Touche pour ouvrir le SMS prêt à envoyer")
                    .setContentIntent(pi).setAutoCancel(true)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .build())
            }
            LiveShare.lastSent.value = System.currentTimeMillis()
            LiveShare.lastError.value = null
        } catch (e: Exception) {
            LiveShare.lastError.value = e.message
        }
    }

    override fun onDestroy() {
        runCatching { wake?.release() }
        job?.cancel()
        LiveShare.active.value = false
        super.onDestroy()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShareScreen() {
    val ctx = LocalContext.current
    val active by LiveShare.active.collectAsState()
    val last by LiveShare.lastSent.collectAsState()
    val err by LiveShare.lastError.collectAsState()
    var numbers by remember { mutableStateOf(LiveShare.numbers(ctx)) }
    var who by remember { mutableStateOf(LiveShare.who(ctx)) }
    var interval by remember { mutableStateOf(LiveShare.interval(ctx)) }

    var smsOk by remember { mutableStateOf(LiveShare.canSendAuto(ctx)) }
    val perms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
        smsOk = LiveShare.canSendAuto(ctx)
        LiveShare.save(ctx, numbers, who, interval); LiveShare.start(ctx)
    }

    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
            Column(Modifier.padding(16.dp)) {
                Text("Partage de position par SMS", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(4.dp))
                Text(
                    "Pendant la rando, le téléphone envoie ta position (lien Google Maps) par SMS à tes proches, " +
                        "au départ, à intervalle régulier puis à l'arrivée. Aucun compte, aucun serveur : juste des SMS.",
                    fontSize = 14.sp,
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(value = who, onValueChange = { who = it }, label = { Text("Ton prénom") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = numbers, onValueChange = { numbers = it }, label = { Text("Numéro(s), séparés par des virgules") },
            singleLine = true, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
        )
        Spacer(Modifier.height(8.dp))
        Text("Fréquence", fontWeight = FontWeight.SemiBold)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(10, 15, 30, 60).forEach { m ->
                FilterChip(selected = interval == m, onClick = { interval = m }, label = { Text(if (m < 60) "$m min" else "1 h") })
            }
        }
        if (!smsOk) {
            Spacer(Modifier.height(10.dp))
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFFFFF3E0))) {
                Column(Modifier.padding(14.dp)) {
                    Text("Envoi automatique bloqué par Samsung", fontWeight = FontWeight.SemiBold)
                    Text(
                        "Pour une appli installée hors Play Store, Android bloque l'envoi de SMS. Pour l'autoriser :\n" +
                            "1. Bouton ci-dessous → page de l'appli\n2. Menu ⋮ en haut à droite → « Autoriser les paramètres restreints »\n" +
                            "3. Autorisations → SMS → Autoriser.\n\nSinon, le partage marche quand même : à chaque envoi, une notification ouvre le SMS prêt, il suffit d'appuyer sur Envoyer.",
                        fontSize = 13.sp,
                    )
                    Spacer(Modifier.height(6.dp))
                    OutlinedButton(onClick = {
                        ctx.startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:" + ctx.packageName)))
                    }) { Text("Ouvrir les paramètres de l'appli") }
                }
            }
        }
        androidx.compose.runtime.LaunchedEffect(active) { smsOk = LiveShare.canSendAuto(ctx) }
        Spacer(Modifier.height(16.dp))
        if (!active) {
            Button(
                onClick = {
                    if (numbers.isBlank()) return@Button
                    LiveShare.save(ctx, numbers, who, interval)
                    val need = listOf(Manifest.permission.SEND_SMS, Manifest.permission.ACCESS_FINE_LOCATION).filter {
                        ContextCompat.checkSelfPermission(ctx, it) != PackageManager.PERMISSION_GRANTED
                    }
                    if (need.isEmpty()) LiveShare.start(ctx) else perms.launch(need.toTypedArray())
                },
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) { Text("Démarrer le partage", fontWeight = FontWeight.Bold) }
        } else {
            Button(
                onClick = { LiveShare.stop(ctx) },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC92A2A)),
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) { Text("Arrêter (envoie « arrivé »)", fontWeight = FontWeight.Bold) }
            Spacer(Modifier.height(8.dp))
            OutlinedButton(onClick = { LiveShare.save(ctx, numbers, who, interval) }, modifier = Modifier.fillMaxWidth()) { Text("Enregistrer les réglages") }
        }
        Spacer(Modifier.height(8.dp))
        last?.let { Text("Dernier SMS envoyé à ${SimpleDateFormat("HH:mm", Locale.FRANCE).format(Date(it))}", color = Stone) }
        err?.let { Text("Erreur : $it", color = Color(0xFFC92A2A)) }
        Text("Les SMS sont facturés selon ton forfait (en général illimités).", fontSize = 12.sp, color = Stone)
    }
}
