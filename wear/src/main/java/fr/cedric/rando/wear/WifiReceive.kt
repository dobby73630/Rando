package fr.cedric.rando.wear

import android.app.NotificationChannel
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material.CircularProgressIndicator
import androidx.wear.compose.material.Text
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

const val PATH_WIFI = "/rando-wifi/"
const val PATH_WIFI_FAIL = "/rando-wfail/"
const val PATH_WIFI_OPEN = "/rando-wopen/"

/** Offre de transfert Wi-Fi reçue du téléphone, en attente si l'appli n'a pas pu démarrer le service. */
object WifiOffer {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("wifi", Context.MODE_PRIVATE)

    fun save(ctx: Context, nodeId: String, json: String) =
        prefs(ctx).edit().putString("offer", json).putString("node", nodeId).putLong("t", System.currentTimeMillis()).apply()

    fun take(ctx: Context): Pair<String, JSONObject>? {
        val p = prefs(ctx)
        val json = p.getString("offer", null) ?: return null
        val node = p.getString("node", null) ?: return null
        val fresh = System.currentTimeMillis() - p.getLong("t", 0) < 5 * 60_000
        p.edit().clear().apply()
        return if (fresh) node to JSONObject(json) else null
    }

    fun pending(ctx: Context) = prefs(ctx).contains("offer")

    /** État affiché par l'écran de réception : (texte, pourcentage ; -1 = indéterminé), fini, réussi. */
    val state = kotlinx.coroutines.flow.MutableStateFlow<Triple<String, Int, Boolean?>?>(null)

    const val TAP_NOTIF = 78

    /**
     * Wi-Fi direct : Android n'accepte de rejoindre le point d'accès du téléphone que si
     * l'appli est à l'écran (il affiche « Se connecter ? »). On ouvre donc l'écran de réception,
     * ou à défaut une notification à toucher.
     */
    fun prompt(ctx: Context) {
        state.value = null
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("wifi_tap", "Carte à recevoir", NotificationManager.IMPORTANCE_HIGH))
        val pi = android.app.PendingIntent.getActivity(
            ctx, 5, Intent(ctx, TransferActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = NotificationCompat.Builder(ctx, "wifi_tap")
            .setSmallIcon(R.drawable.ic_nav)
            .setContentTitle("Carte prête")
            .setContentText("Touche pour la recevoir en Wi-Fi")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setContentIntent(pi)
            .setFullScreenIntent(pi, true)
            .setAutoCancel(true)
            .setVibrate(longArrayOf(0, 200, 100, 200))
            .build()
        runCatching { nm.notify(TAP_NOTIF, n) }
        runCatching { ctx.startActivity(Intent(ctx, TransferActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    /** Démarre la réception ; retourne false si Android refuse (appli en arrière-plan). */
    fun tryStart(ctx: Context): Boolean = try {
        ContextCompat.startForegroundService(ctx, Intent(ctx, WifiReceiveService::class.java)); true
    } catch (e: Exception) { false }
}

/** Télécharge les cartes depuis le téléphone par le Wi-Fi (beaucoup plus rapide que le Bluetooth). */
class WifiReceiveService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var busy = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH, "Réception des cartes", NotificationManager.IMPORTANCE_LOW))
        ServiceCompat.startForeground(this, NOTIF, notif("Réception Wi-Fi…", 0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        if (busy) return START_NOT_STICKY
        val offer = WifiOffer.take(this)
        if (offer == null) { stopSelf(); return START_NOT_STICKY }
        busy = true
        nm.cancel(WifiOffer.TAP_NOTIF)
        WifiOffer.state.value = Triple("Connexion au téléphone…", -1, null)
        scope.launch {
            val (node, o) = offer
            val id = o.getString("id")
            val msg = Wearable.getMessageClient(this@WifiReceiveService)
            val err = runCatching { receive(o) }.exceptionOrNull()
            WifiOffer.state.value = if (err == null) Triple("Carte reçue ✓", 100, true)
                else Triple("Échec : ${err.message}\nLe téléphone passe au Bluetooth.", -1, false)
            if (err == null) {
                PackStore.version.value++
                runCatching { msg.sendMessage(node, PATH_ACK + id, ByteArray(0)).await() }
            } else {
                runCatching { msg.sendMessage(node, PATH_WIFI_FAIL + id, (err.message ?: "erreur").toByteArray()).await() }
            }
            busy = false
            ServiceCompat.stopForeground(this@WifiReceiveService, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun notif(text: String, pct: Int) = NotificationCompat.Builder(this, CH)
        .setSmallIcon(R.drawable.ic_nav)
        .setContentTitle("Carte Rando")
        .setContentText(text)
        .setProgress(100, pct, pct == 0)
        .setOngoing(true)
        .build()

    private suspend fun receive(o: JSONObject) {
        val cm = getSystemService(ConnectivityManager::class.java)
        val got = CompletableDeferred<Network>()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { got.complete(network) }
        }
        val ssid = o.optString("ssid", "")
        val request = if (ssid.isNotEmpty()) {
            // Wi-Fi direct : on rejoint le point d'accès privé ouvert par le téléphone
            val spec = android.net.wifi.WifiNetworkSpecifier.Builder().setSsid(ssid).apply {
                val pass = o.optString("pass", "")
                if (pass.isNotEmpty()) { if (o.optBoolean("wpa3")) setWpa3Passphrase(pass) else setWpa2Passphrase(pass) }
            }.build()
            NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(spec)
                .build()
        } else {
            // même réseau : on demande explicitement le Wi-Fi (Wear OS le coupe quand le Bluetooth suffit)
            NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        }
        cm.requestNetwork(request, cb)
        val wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CarteRando:wifi")
        wake.acquire(60 * 60 * 1000L)
        try {
            WifiOffer.state.value = Triple(if (ssid.isNotEmpty()) "Connexion Wi-Fi direct…\nAccepte si la montre le demande" else "Connexion Wi-Fi…", -1, null)
            val net = withTimeoutOrNull(if (ssid.isNotEmpty()) 90_000 else 30_000) { got.await() }
                ?: throw IllegalStateException(if (ssid.isNotEmpty()) "la montre n'a pas rejoint le Wi-Fi direct" else "la montre ne trouve pas de Wi-Fi connu")
            val id = o.getString("id")
            val dir = File(PackStore.root(this), id).apply { mkdirs() }
            val ips = o.getJSONArray("ips").let { a -> (0 until a.length()).map { a.getString(it) } }
            val port = o.getInt("port"); val token = o.getString("token")
            val files = o.getJSONArray("files").let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
            val total = files.sumOf { it.getLong("size") }.coerceAtLeast(1)
            var doneBytes = 0L
            // déjà reçus (envoi repris) : on ne les retélécharge pas
            fun have(f: JSONObject): Boolean {
                val fin = File(dir, f.getString("name"))
                return fin.exists() && !File(dir, fin.name + ".part").exists() && fin.length() == f.getLong("size")
            }
            if (files.any { !have(it) && it.getString("name") != "meta.json" }) File(dir, "meta.json").delete()
            var host: String? = null
            val nm = getSystemService(NotificationManager::class.java)
            var lastPct = -1
            for (f in files) {
                val name = f.getString("name")
                if (name.contains("..") || name.contains("/")) continue
                val part = File(dir, "$name.part")
                if (have(f)) { doneBytes += f.getLong("size"); continue }
                val candidates = host?.let { listOf(it) } ?: ips
                var ok = false
                for (ip in candidates) {
                    val c = net.openConnection(URL("http://$ip:$port/$token/$name")) as HttpURLConnection
                    try {
                        c.connectTimeout = 5000; c.readTimeout = 30000
                        // reprise : on demande la suite de ce qu'on a déjà
                        val from = if (part.exists()) part.length() else 0L
                        if (from > 0) c.setRequestProperty("Range", "bytes=$from-")
                        val code = c.responseCode
                        if (code != 200 && code != 206) continue
                        val append = code == 206
                        if (append) doneBytes += from
                        c.inputStream.use { ins ->
                            java.io.FileOutputStream(part, append).use { out ->
                                val buf = ByteArray(128 * 1024)
                                while (true) {
                                    val n = ins.read(buf); if (n < 0) break
                                    out.write(buf, 0, n)
                                    doneBytes += n
                                    val pct = (doneBytes * 100 / total).toInt()
                                    if (pct != lastPct) {
                                        lastPct = pct
                                        nm.notify(NOTIF, notif("Réception Wi-Fi $pct %", pct.coerceAtLeast(1)))
                                        WifiOffer.state.value = Triple("Réception Wi-Fi", pct, null)
                                    }
                                }
                            }
                        }
                        host = ip; ok = true
                        break
                    } catch (e: Exception) {
                        // on garde le morceau reçu : la suite viendra (Wi-Fi ou Bluetooth)
                        if (host != null) throw IllegalStateException("transfert Wi-Fi coupé")
                    } finally { c.disconnect() }
                }
                if (!ok) throw IllegalStateException("téléphone injoignable en Wi-Fi (même réseau ?)")
                val dest = File(dir, name); dest.delete(); part.renameTo(dest)
            }
            if (!PackStore.isComplete(dir)) throw IllegalStateException("fichiers incomplets")
        } finally {
            runCatching { cm.unregisterNetworkCallback(cb) }
            runCatching { wake.release() }
        }
    }

    companion object {
        const val CH = "wifi"
        const val NOTIF = 77
    }
}

/** Écran de réception : garde l'appli au premier plan (nécessaire au Wi-Fi direct) et montre la progression. */
class TransferActivity : androidx.activity.ComponentActivity() {
    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        getSystemService(NotificationManager::class.java).cancel(WifiOffer.TAP_NOTIF)
        if (WifiOffer.pending(this)) WifiOffer.tryStart(this)
        setContent { androidx.wear.compose.material.MaterialTheme { TransferScreen { finish() } } }
    }
}

@androidx.compose.runtime.Composable
fun TransferScreen(onDone: () -> Unit) {
    val st by WifiOffer.state.collectAsState()
    val s = st
    androidx.compose.runtime.LaunchedEffect(s?.third) { if (s?.third != null) { kotlinx.coroutines.delay(2500); onDone() } }
    androidx.compose.foundation.layout.Box(
        androidx.compose.ui.Modifier.fillMaxSize().padding(18.dp),
        contentAlignment = androidx.compose.ui.Alignment.Center,
    ) {
        androidx.compose.foundation.layout.Column(horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
            Text("📡", fontSize = 30.sp)
            Text(s?.first ?: "En attente du téléphone…", textAlign = TextAlign.Center)
            val pct = s?.second ?: -1
            if (s?.third == null) {
                if (pct >= 0) CircularProgressIndicator(progress = pct / 100f, modifier = androidx.compose.ui.Modifier.padding(top = 10.dp).size(48.dp))
                else CircularProgressIndicator(modifier = androidx.compose.ui.Modifier.padding(top = 10.dp).size(48.dp))
                if (pct >= 0) Text("$pct %")
            }
        }
    }
}
