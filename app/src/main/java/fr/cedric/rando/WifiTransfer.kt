package fr.cedric.rando

import android.content.Context
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

const val PATH_WIFI = "/rando-wifi/"        // tél → montre : offre de transfert Wi-Fi
const val PATH_WIFI_FAIL = "/rando-wfail/"  // montre → tél : Wi-Fi impossible
const val PATH_WIFI_OPEN = "/rando-wopen/"  // montre → tél : il faut ouvrir l'appli montre

/** Mini serveur HTTP qui sert les fichiers d'un dossier à la montre, sur le réseau Wi-Fi local. */
class FileServer(private val dir: File, private val token: String) {
    private val socket = ServerSocket(0)
    val port: Int get() = socket.localPort
    val served = AtomicLong(0)
    @Volatile var lastActivity = 0L
    @Volatile private var running = true

    init {
        thread(name = "rando-http", isDaemon = true) {
            while (running) {
                val s = runCatching { socket.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { handle(s) }
            }
        }
    }

    private fun handle(s: Socket) = s.use { sock ->
        runCatching {
            val ins = BufferedInputStream(sock.getInputStream())
            val line = readLine(ins) ?: return@runCatching
            var from = 0L
            while (true) {
                val h = readLine(ins) ?: break
                if (h.isEmpty()) break
                // reprise : « Range: bytes=N- »
                if (h.lowercase().startsWith("range:")) from = h.substringAfter("=").substringBefore("-").trim().toLongOrNull() ?: 0L
            }
            val path = line.split(" ").getOrNull(1) ?: ""
            val parts = path.trim('/').split("/")
            val out = sock.getOutputStream()
            val f = if (parts.size == 2 && parts[0] == token && !parts[1].contains("..")) File(dir, parts[1]) else null
            if (f == null || !f.isFile) {
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                return@runCatching
            }
            if (from >= f.length()) from = 0
            val head = if (from > 0) "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $from-${f.length() - 1}/${f.length()}\r\n" else "HTTP/1.1 200 OK\r\n"
            out.write("${head}Content-Type: application/octet-stream\r\nContent-Length: ${f.length() - from}\r\nConnection: close\r\n\r\n".toByteArray())
            served.addAndGet(from)
            java.io.FileInputStream(f).use { fi ->
                fi.channel.position(from)
                val buf = ByteArray(128 * 1024)
                while (true) {
                    val n = fi.read(buf); if (n < 0) break
                    out.write(buf, 0, n)
                    served.addAndGet(n.toLong()); lastActivity = System.currentTimeMillis()
                }
            }
            out.flush()
        }
    }

    private fun readLine(ins: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = ins.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
            if (sb.length > 4096) return null
        }
    }

    fun stop() { running = false; runCatching { socket.close() } }
}

object WifiTransfer {
    /** Adresses IPv4 locales utilisables par la montre (Wi-Fi ou partage de connexion), pas les données mobiles. */
    fun localIps(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && !it.isVirtual }
            .filterNot { n -> listOf("rmnet", "ccmni", "v4-", "dummy", "tun", "p2p").any { n.name.startsWith(it) } }
            .sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
            .flatMap { n -> n.inetAddresses.toList().filterIsInstance<Inet4Address>().map { it.hostAddress!! } }
    }.getOrDefault(emptyList())

    sealed class Result {
        data object Done : Result()
        data class Failed(val reason: String) : Result()
    }

    /**
     * Propose le transfert Wi-Fi à la montre et sert les fichiers.
     * Retourne Done quand la montre a tout reçu, Failed pour basculer en Bluetooth.
     */
    suspend fun send(
        ctx: Context, nodeId: String, packId: String, dir: File, direct: Boolean,
        onStatus: (String, Float?) -> Unit,
    ): Result {
        var hotspot: Hotspot.Info? = null
        val ips: List<String>
        if (direct) {
            // Wi-Fi direct façon Quick Share : le téléphone ouvre un mini point d'accès privé
            onStatus("Ouverture du Wi-Fi direct…", null)
            val before = localIps().toSet()
            hotspot = try { Hotspot.start(ctx) } catch (e: Exception) { return Result.Failed(e.message ?: "point d'accès impossible") }
            delay(1500)
            val after = localIps()
            ips = after.filter { it !in before } + after.filter { it in before }
            if (ips.isEmpty()) { hotspot.close(); return Result.Failed("pas d'adresse sur le point d'accès") }
        } else {
            ips = localIps()
            if (ips.isEmpty()) return Result.Failed("le téléphone n'est pas en Wi-Fi")
        }
        try {
            return serve(ctx, nodeId, packId, dir, ips, hotspot, onStatus)
        } finally {
            hotspot?.close()
        }
    }

    private suspend fun serve(
        ctx: Context, nodeId: String, packId: String, dir: File, ips: List<String>, hotspot: Hotspot.Info?,
        onStatus: (String, Float?) -> Unit,
    ): Result {
        val files = dir.listFiles()!!.sortedBy { if (it.name == "meta.json") 1 else 0 }
        val total = files.sumOf { it.length() }.coerceAtLeast(1)
        val token = UUID.randomUUID().toString().replace("-", "")
        val server = FileServer(dir, token)
        val events = Channel<Pair<String, ByteArray>>(Channel.UNLIMITED)
        val client = Wearable.getMessageClient(ctx)
        val listener = MessageClient.OnMessageReceivedListener { ev ->
            if (ev.path.endsWith("/$packId")) events.trySend(ev.path to ev.data)
        }
        client.addListener(listener)
        try {
            val offer = JSONObject().apply {
                put("id", packId); put("port", server.port); put("token", token)
                put("ips", JSONArray(ips))
                hotspot?.let { put("ssid", it.ssid); put("pass", it.pass); put("wpa3", it.wpa3) }
                put("files", JSONArray().apply { files.forEach { f -> put(JSONObject().put("name", f.name).put("size", f.length())) } })
            }
            client.sendMessage(nodeId, PATH_WIFI + packId, offer.toString().toByteArray()).await()
            onStatus(if (hotspot != null) "Connexion de la montre… (accepte sur la montre si elle demande)" else "Connexion Wi-Fi de la montre…", null)
            var waitLimit = System.currentTimeMillis() + 90_000
            while (true) {
                val ev = withTimeoutOrNull(1000) { events.receive() }
                if (ev != null) {
                    val (path, data) = ev
                    when {
                        path.startsWith(PATH_ACK) -> return Result.Done
                        path.startsWith(PATH_WIFI_FAIL) -> return Result.Failed(String(data))
                        path.startsWith(PATH_WIFI_OPEN) -> {
                            onStatus(
                                if (hotspot != null) "Sur la montre : touche « Carte prête », puis accepte la connexion si elle la demande"
                                else "Ouvre Carte Rando sur la montre pour lancer le transfert Wi-Fi", null,
                            )
                            waitLimit = System.currentTimeMillis() + 180_000
                        }
                    }
                }
                val now = System.currentTimeMillis()
                val sent = server.served.get()
                if (sent > 0) {
                    onStatus("Envoi Wi-Fi : ${sent / 1_048_576} / ${total / 1_048_576} Mo", (sent.toFloat() / total).coerceAtMost(1f))
                    if (sent >= total) {
                        onStatus("Attente de la montre…", null)
                        // tout est parti : on attend l'accusé un moment
                        val ok = withTimeoutOrNull(60_000) {
                            var got = false
                            while (!got) got = events.receive().first.startsWith(PATH_ACK)
                            true
                        } ?: false
                        return if (ok) Result.Done else Result.Failed("pas de confirmation de la montre")
                    }
                    if (now - server.lastActivity > 60_000) return Result.Failed("transfert Wi-Fi interrompu")
                } else if (now > waitLimit) {
                    return Result.Failed("la montre ne s'est pas connectée en Wi-Fi")
                }
                delay(200)
            }
        } finally {
            client.removeListener(listener)
            server.stop()
        }
    }
}

/** Point d'accès local (privé, sans Internet) ouvert par l'appli le temps du transfert. */
object Hotspot {
    class Info(val ssid: String, val pass: String, val wpa3: Boolean, private val res: android.net.wifi.WifiManager.LocalOnlyHotspotReservation) {
        fun close() = runCatching { res.close() }
    }

    suspend fun start(ctx: Context): Info = kotlinx.coroutines.suspendCancellableCoroutine { cont ->
        val wm = ctx.applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)
        val cb = object : android.net.wifi.WifiManager.LocalOnlyHotspotCallback() {
            override fun onStarted(res: android.net.wifi.WifiManager.LocalOnlyHotspotReservation) {
                val info = runCatching {
                    if (android.os.Build.VERSION.SDK_INT >= 30) {
                        val c = res.softApConfiguration
                        val ssid = if (android.os.Build.VERSION.SDK_INT >= 33) c.wifiSsid?.toString()?.trim('"')
                        else @Suppress("DEPRECATION") c.ssid
                        Info(ssid ?: error("nom du réseau inconnu"), c.passphrase ?: "", c.securityType == android.net.wifi.SoftApConfiguration.SECURITY_TYPE_WPA3_SAE, res)
                    } else {
                        @Suppress("DEPRECATION") val w = res.wifiConfiguration ?: error("configuration inconnue")
                        @Suppress("DEPRECATION") Info(w.SSID.trim('"'), w.preSharedKey?.trim('"') ?: "", false, res)
                    }
                }
                info.onSuccess { if (cont.isActive) cont.resumeWith(kotlin.Result.success(it)) else it.close() }
                    .onFailure { res.close(); if (cont.isActive) cont.resumeWith(kotlin.Result.failure(it)) }
            }

            override fun onFailed(reason: Int) {
                if (cont.isActive) cont.resumeWith(kotlin.Result.failure(IllegalStateException(
                    if (reason == ERROR_INCOMPATIBLE_MODE) "le partage de connexion est déjà actif" else "point d'accès refusé (code $reason)"
                )))
            }
        }
        try {
            wm.startLocalOnlyHotspot(cb, android.os.Handler(android.os.Looper.getMainLooper()))
        } catch (e: Exception) {
            if (cont.isActive) cont.resumeWith(kotlin.Result.failure(IllegalStateException("autorisation « Appareils à proximité » manquante")))
        }
    }
}
