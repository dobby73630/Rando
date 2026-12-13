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
import androidx.compose.foundation.horizontalScroll
import kotlinx.coroutines.withContext
import androidx.compose.runtime.rememberCoroutineScope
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

    /** Autorisation « Téléphone » : exigée par Samsung pour envoyer un SMS depuis une appli. */
    fun hasPhoneState(ctx: Context) =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED

    /** Autorisations à demander avant de partager. */
    fun missingPermissions(ctx: Context) = listOf(Manifest.permission.SEND_SMS, Manifest.permission.READ_PHONE_STATE, Manifest.permission.ACCESS_FINE_LOCATION)
        .filter { ContextCompat.checkSelfPermission(ctx, it) != PackageManager.PERMISSION_GRANTED }

    fun parseNumbers(raw: String) = raw.split(",", ";", "\n").map { it.filter { c -> c.isDigit() || c == '+' } }.filter { it.length >= 6 }

    /** Message compréhensible à partir d'une erreur technique d'envoi. */
    fun friendly(e: Throwable): String {
        val m = (e.message ?: "").lowercase(Locale.ROOT)
        return when {
            "getgroupidlevel1" in m || "read_phone_state" in m || "phone" in m && e is SecurityException ->
                "SMS refusé par le téléphone : autorisation « Téléphone » manquante."
            e is SecurityException -> "SMS refusé par le téléphone : autorisation SMS manquante ou restreinte."
            "radio" in m || "service" in m -> "Pas de réseau mobile pour envoyer le SMS."
            else -> "Envoi du SMS impossible (${e.javaClass.simpleName})."
        }
    }

    /** Notification qui ouvre Messages avec le SMS prêt : il suffit d'appuyer sur Envoyer. */
    fun notifyManual(ctx: Context, nums: List<String>, body: String) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("share_manual", "Position à envoyer", NotificationManager.IMPORTANCE_HIGH))
        val pi = PendingIntent.getActivity(ctx, 4, smsIntent(nums, body), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        nm.notify(10, NotificationCompat.Builder(ctx, "share_manual")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("📍 Envoyer ma position")
            .setContentText("Touche pour ouvrir le SMS prêt à envoyer")
            .setContentIntent(pi).setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build())
    }

    /**
     * Envoie le SMS ; si l'envoi automatique est impossible, bascule sur la notification avec le SMS prêt
     * (aucune position perdue).
     */
    class Outcome(val sent: Boolean, val message: String?)

    @SuppressLint("MissingPermission")
    fun deliver(ctx: Context, nums: List<String>, body: String): Outcome {
        if (nums.isEmpty()) return Outcome(false, "Aucun numéro valide : vérifie le numéro saisi.")
        if (!canSendAuto(ctx)) {
            notifyManual(ctx, nums, body)
            return Outcome(false, "Envoi automatique non autorisé : le SMS t'a été proposé en notification.")
        }
        return try {
            val sms: SmsManager = if (Build.VERSION.SDK_INT >= 31) ctx.getSystemService(SmsManager::class.java)
            else @Suppress("DEPRECATION") SmsManager.getDefault()
            nums.forEach { n -> sms.sendMultipartTextMessage(n, null, sms.divideMessage(body), null, null) }
            Outcome(true, null)
        } catch (e: Exception) {
            notifyManual(ctx, nums, body)
            Outcome(false, friendly(e) + " Le SMS t'a été proposé en notification.")
        }
    }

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
            val nums = LiveShare.parseNumbers(LiveShare.numbers(this))
            val r = LiveShare.deliver(this, nums, body)
            if (r.sent) LiveShare.lastSent.value = System.currentTimeMillis()
            LiveShare.lastError.value = r.message
        } catch (e: Exception) {
            LiveShare.lastError.value = LiveShare.friendly(e)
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
    val scope = rememberCoroutineScope()
    val active by LiveShare.active.collectAsState()
    val last by LiveShare.lastSent.collectAsState()
    val err by LiveShare.lastError.collectAsState()
    var numbers by remember { mutableStateOf(LiveShare.numbers(ctx)) }
    var who by remember { mutableStateOf(LiveShare.who(ctx)) }
    var interval by remember { mutableStateOf(LiveShare.interval(ctx)) }
    var missing by remember { mutableStateOf(LiveShare.missingPermissions(ctx)) }
    var testResult by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<String?>(null) }   // action à lancer après les autorisations
    // enregistrement immédiat de chaque réglage
    fun persist() = LiveShare.save(ctx, numbers, who, interval)

    fun sendTest() {
        scope.launch {
            val nums = LiveShare.parseNumbers(numbers)
            val body = "✅ Test Carte Rando : ${who.ifBlank { "je" }} pourra t'envoyer sa position par SMS pendant ses randos."
            val r = withContext(Dispatchers.IO) { LiveShare.deliver(ctx, nums, body) }
            testResult = if (r.sent) "SMS de test envoyé à ${nums.joinToString(", ")}. Vérifie qu'il est bien arrivé." else r.message
        }
    }
    fun startShare() { LiveShare.lastError.value = null; LiveShare.start(ctx) }

    val perms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
        missing = LiveShare.missingPermissions(ctx)
        when (pending) { "test" -> sendTest(); "start" -> startShare() }
        pending = null
    }
    fun withPermissions(action: String) {
        persist()
        missing = LiveShare.missingPermissions(ctx)
        if (missing.isEmpty()) { if (action == "test") sendTest() else startShare() }
        else { pending = action; perms.launch(missing.toTypedArray()) }
    }
    androidx.compose.runtime.LaunchedEffect(active) { missing = LiveShare.missingPermissions(ctx) }
    val validNums = LiveShare.parseNumbers(numbers)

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
        OutlinedTextField(value = who, onValueChange = { who = it; persist() }, label = { Text("Ton prénom") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = numbers, onValueChange = { numbers = it; persist() }, label = { Text("Numéro(s), séparés par des virgules") },
            singleLine = true, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
            supportingText = { Text(if (numbers.isBlank()) "Enregistré automatiquement" else if (validNums.isEmpty()) "Numéro non reconnu" else "${validNums.size} numéro(s) · enregistré automatiquement") },
            isError = numbers.isNotBlank() && validNums.isEmpty(),
        )
        Spacer(Modifier.height(4.dp))
        Text("Fréquence", fontWeight = FontWeight.SemiBold)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(10, 15, 30, 60).forEach { m ->
                FilterChip(selected = interval == m, onClick = { interval = m; persist() }, label = { Text(if (m < 60) "$m min" else "1 h") })
            }
        }
        if (Manifest.permission.SEND_SMS in missing || Manifest.permission.READ_PHONE_STATE in missing) {
            Spacer(Modifier.height(10.dp))
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFFFFF3E0))) {
                Column(Modifier.padding(14.dp)) {
                    Text("Autorisations à donner", fontWeight = FontWeight.SemiBold)
                    Text(
                        "Pour l'envoi automatique, l'appli a besoin de « SMS » et de « Téléphone » (Samsung vérifie la carte SIM avant chaque SMS).\n" +
                            "Si Android refuse « SMS » (appli hors Play Store) : page de l'appli → menu ⋮ → « Autoriser les paramètres restreints », puis Autorisations.\n" +
                            "Sans elles, le partage marche quand même : une notification ouvre le SMS prêt, il suffit d'appuyer sur Envoyer.",
                        fontSize = 13.sp,
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { perms.launch(missing.toTypedArray()) }) { Text("Autoriser") }
                        OutlinedButton(onClick = {
                            ctx.startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:" + ctx.packageName)))
                        }) { Text("Paramètres") }
                    }
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        OutlinedButton(
            onClick = { testResult = null; withPermissions("test") }, enabled = validNums.isNotEmpty(),
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Envoyer un SMS de test") }
        testResult?.let { Text(it, fontSize = 13.sp, color = if (it.startsWith("SMS de test envoyé")) Forest else Color(0xFFC92A2A), modifier = Modifier.padding(top = 4.dp)) }
        Spacer(Modifier.height(10.dp))
        if (!active) {
            Button(
                onClick = { withPermissions("start") }, enabled = validNums.isNotEmpty(),
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) { Text("Démarrer le partage", fontWeight = FontWeight.Bold) }
        } else {
            Button(
                onClick = { LiveShare.stop(ctx) },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC92A2A)),
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) { Text("Arrêter (envoie « arrivé »)", fontWeight = FontWeight.Bold) }
            Text("Les changements de réglages s'appliquent au prochain envoi.", fontSize = 12.sp, color = Stone)
        }
        Spacer(Modifier.height(8.dp))
        if (active) last?.let { Text("Dernier SMS envoyé à ${SimpleDateFormat("HH:mm", Locale.FRANCE).format(Date(it))}", color = Stone) }
        err?.let { Text(it, color = Color(0xFFC92A2A), fontSize = 13.sp) }
        Text("Les SMS sont facturés selon ton forfait (en général illimités).", fontSize = 12.sp, color = Stone)
    }
}
