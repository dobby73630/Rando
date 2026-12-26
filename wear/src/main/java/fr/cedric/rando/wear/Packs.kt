package fr.cedric.rando.wear

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import java.io.File

/** Repère / point d'intérêt (eau, refuge, sommet…) envoyé avec la carte. */
data class WMark(val lat: Double, val lon: Double, val type: String, val name: String) {
    val icon get() = when (type) {
        "eau", "source" -> "💧"; "bivouac" -> "⛺"; "rdv" -> "📍"; "photo" -> "📷"; "repas" -> "🥪"
        "danger" -> "⚠️"; "refuge" -> "🏠"; "sommet" -> "⛰️"; "parking" -> "🅿️"; "vue" -> "👀"; "abri" -> "⛱️"
        else -> "⭐"
    }
}

data class PackLayer(val key: String, val label: String, val file: String, val minZ: Int, val maxZ: Int)

/** Un paquet reçu du téléphone : carte(s) hors ligne + tracé éventuel. */
data class Pack(
    val id: String,
    val name: String,
    val created: Long,
    val layers: List<PackLayer>,
    val bbox: BBox?,
    val route: List<TP>,
    val distance: Double,
    val ascent: Double,
    val dir: File,
    val pois: List<WMark> = emptyList(),
    val searchFile: File? = null,
    val graphFile: File? = null,
) {
    val sizeMb: Double get() = (dir.listFiles()?.sumOf { it.length() } ?: 0L) / 1_048_576.0
}

object PackStore {
    /** Incrémenté à chaque réception / suppression, pour rafraîchir l'écran. */
    val version = MutableStateFlow(0)

    fun root(ctx: Context) = File(ctx.filesDir, "packs").apply { mkdirs() }

    fun all(ctx: Context): List<Pack> = root(ctx).listFiles()
        ?.mapNotNull { if (isComplete(it)) runCatching { load(it) }.getOrNull() else null }
        ?.sortedByDescending { it.created } ?: emptyList()

    fun get(ctx: Context, id: String): Pack? {
        val d = File(root(ctx), id)
        return if (isComplete(d)) runCatching { load(d) }.getOrNull() else null
    }

    fun delete(ctx: Context, id: String) {
        File(root(ctx), id).deleteRecursively()
        // les itinéraires planifiés sur la montre qui utilisaient cette carte deviennent inutiles
        root(ctx).listFiles()?.forEach { d ->
            if (File(d, "meta.json").exists() && d.listFiles()?.none { it.name.endsWith(".part") } != false && !isComplete(d)) d.deleteRecursively()
        }
        version.value++
    }

    fun rename(ctx: Context, id: String, name: String) {
        val f = File(File(root(ctx), id), "meta.json")
        if (!f.exists()) return
        val o = JSONObject(f.readText()); o.put("name", name)
        f.writeText(o.toString())
        version.value++
    }

    /** Enregistre un itinéraire planifié sur la montre, en réutilisant les cartes d'un paquet existant. */
    fun savePlanned(ctx: Context, base: Pack, pts: List<TP>, title: String? = null): Pack {
        val id = "w" + java.util.UUID.randomUUID().toString().take(7)
        val dir = File(root(ctx), id).apply { mkdirs() }
        val name = title ?: ("Montre " + java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale.FRANCE).format(java.util.Date()))
        val layers = org.json.JSONArray()
        base.layers.forEach { l ->
            val rel = File(base.dir, l.file).normalize().relativeTo(dir).path
            layers.put(JSONObject().apply {
                put("key", l.key); put("label", l.label); put("file", rel); put("minZ", l.minZ); put("maxZ", l.maxZ)
            })
        }
        val route = org.json.JSONArray()
        pts.forEach { p -> route.put(org.json.JSONArray().apply { put(p.lat); put(p.lon); if (!p.ele.isNaN()) put(p.ele) }) }
        val meta = JSONObject().apply {
            put("id", id); put("name", name); put("created", System.currentTimeMillis())
            put("layers", layers)
            base.bbox?.let { put("bbox", org.json.JSONArray(listOf(it.south, it.west, it.north, it.east))) }
            put("route", route)
            put("distance", Geo.length(pts)); put("ascent", Geo.climb(pts).first)
            base.searchFile?.let { put("search", it.normalize().relativeTo(dir).path) }
            base.graphFile?.let { put("graph", it.normalize().relativeTo(dir).path) }
            put("pois", org.json.JSONArray().apply {
                base.pois.forEach { m -> put(org.json.JSONArray().apply { put(m.lat); put(m.lon); put(m.type); put(m.name) }) }
            })
        }
        File(dir, "meta.json").writeText(meta.toString())
        version.value++
        return get(ctx, id)!!
    }

    /** Complet = meta.json présent et toutes ses cartes reçues, sans transfert en cours. */
    fun isComplete(dir: File): Boolean {
        val meta = File(dir, "meta.json")
        if (!meta.exists()) return false
        if (dir.listFiles()?.any { it.name.endsWith(".part") } == true) return false
        return runCatching {
            val layers = JSONObject(meta.readText()).getJSONArray("layers")
            (0 until layers.length()).all { File(dir, layers.getJSONObject(it).getString("file")).exists() }
        }.getOrDefault(false)
    }

    private fun load(dir: File): Pack {
        val o = JSONObject(File(dir, "meta.json").readText())
        val la = o.getJSONArray("layers")
        val layers = (0 until la.length()).map {
            val l = la.getJSONObject(it)
            PackLayer(l.getString("key"), l.optString("label", l.getString("key")), l.getString("file"), l.optInt("minZ", 8), l.optInt("maxZ", 16))
        }
        val bb = o.optJSONArray("bbox")?.let { BBox(it.getDouble(0), it.getDouble(1), it.getDouble(2), it.getDouble(3)) }
        val r = o.optJSONArray("route")
        val route = if (r == null) emptyList() else (0 until r.length()).map {
            val p = r.getJSONArray(it)
            TP(p.getDouble(0), p.getDouble(1), if (p.length() > 2) p.getDouble(2) else Double.NaN)
        }
        return Pack(
            id = o.getString("id"), name = o.optString("name", "Carte"), created = o.optLong("created"),
            layers = layers, bbox = bb, route = route,
            distance = o.optDouble("distance", Geo.length(route)), ascent = o.optDouble("ascent", 0.0), dir = dir,
            graphFile = o.optString("graph", "").takeIf { it.isNotEmpty() }?.let { File(dir, it) }?.takeIf { it.exists() },
            searchFile = o.optString("search", "").takeIf { it.isNotEmpty() }?.let { File(dir, it) }?.takeIf { it.exists() },
            pois = o.optJSONArray("pois")?.let { a ->
                (0 until a.length()).mapNotNull { i ->
                    runCatching { val m = a.getJSONArray(i); WMark(m.getDouble(0), m.getDouble(1), m.optString(2), m.optString(3)) }.getOrNull()
                }
            } ?: emptyList(),
        )
    }
}

/** Lecture d'un fichier MBTiles (convention TMS). */
class MbTiles(file: File) {
    private val db: SQLiteDatabase = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY)

    fun tile(z: Int, x: Int, y: Int): Bitmap? {
        val row = (1 shl z) - 1 - y
        db.rawQuery(
            "SELECT tile_data FROM tiles WHERE zoom_level=? AND tile_column=? AND tile_row=?",
            arrayOf(z.toString(), x.toString(), row.toString())
        ).use { c ->
            if (!c.moveToFirst()) return null
            val b = c.getBlob(0)
            return BitmapFactory.decodeByteArray(b, 0, b.size)
        }
    }

    fun close() = runCatching { db.close() }
}

const val PATH_PREFIX = "/rando/"
const val PATH_ACK = "/rando-ack/"
const val PATH_RESET = "/rando-reset/"
const val PATH_HAVE = "/rando-have/"
const val PATH_HAS = "/rando-has/"

/** Reçoit les fichiers envoyés par le téléphone, même quand l'appli est fermée. */
class ReceiverService : WearableListenerService() {

    /** Chemin « /rando/<id>/<fichier>?off=N&size=S » → dossier, fichier, décalage, taille. */
    private data class Target(val dir: File, val name: String, val off: Long, val size: Long)

    private fun target(channel: ChannelClient.Channel): Target? {
        val p = channel.path
        if (!p.startsWith(PATH_PREFIX)) return null
        val parts = p.removePrefix(PATH_PREFIX).substringBefore("?").split("/")
        if (parts.size != 2) return null
        val (id, name) = parts
        if (id.contains("..") || name.contains("..") || id.isEmpty() || name.isEmpty()) return null
        val q = p.substringAfter("?", "").split("&").associate { it.substringBefore("=") to it.substringAfter("=", "") }
        return Target(
            File(PackStore.root(this), id).apply { mkdirs() }, name,
            q["off"]?.toLongOrNull() ?: 0L, q["size"]?.toLongOrNull() ?: -1L,
        )
    }

    private fun safeDir(id: String): File? =
        if (id.isEmpty() || id.contains("/") || id.contains("..")) null else File(PackStore.root(this), id)

    override fun onMessageReceived(ev: com.google.android.gms.wearable.MessageEvent) {
        when {
            ev.path.startsWith(PATH_WIFI) -> {
                WifiOffer.save(this, ev.sourceNodeId, String(ev.data))
                val direct = runCatching { JSONObject(String(ev.data)).optString("ssid").isNotEmpty() }.getOrDefault(false)
                if (direct) {
                    // il faut l'appli à l'écran pour que la montre accepte de rejoindre le point d'accès
                    WifiOffer.prompt(this)
                    Wearable.getMessageClient(this).sendMessage(ev.sourceNodeId, PATH_WIFI_OPEN + ev.path.removePrefix(PATH_WIFI), ByteArray(0))
                } else if (!WifiOffer.tryStart(this)) {
                    // Android refuse de démarrer en arrière-plan : on demande d'ouvrir l'appli
                    Wearable.getMessageClient(this).sendMessage(ev.sourceNodeId, PATH_WIFI_OPEN + ev.path.removePrefix(PATH_WIFI), ByteArray(0))
                }
            }
            ev.path == PATH_NEW_ROUTE -> LiveSync.receiveRoute(this, ev.data)
            ev.path == PATH_LIVE_REQ -> if (Nav.packId != null) android.os.Handler(android.os.Looper.getMainLooper()).post {
                LiveSync.force(); LiveSync.maybeSend(this)
            }
            ev.path == "/rando-profile" -> { Profile.save(this, String(ev.data)); Nav.profile = Profile.load(this) }
            // le téléphone veut savoir quelles cartes sont sur la montre (pour proposer l'envoi léger)
            ev.path == PATH_MAPS_REQ -> Wearable.getMessageClient(this).sendMessage(ev.sourceNodeId, PATH_MAPS, CourseStore.mapsJson(this).toByteArray())
            ev.path.startsWith(PATH_HIKE_ACK) -> HikeStore.markSent(this, ev.path.removePrefix(PATH_HIKE_ACK))
            ev.path.startsWith(PATH_HIKE_NAME) -> HikeStore.rename(this, ev.path.removePrefix(PATH_HIKE_NAME), String(ev.data, Charsets.UTF_8))
            // nouvel envoi d'un paquet : on repart de zéro
            ev.path.startsWith(PATH_RESET) -> safeDir(ev.path.removePrefix(PATH_RESET))?.let {
                it.deleteRecursively(); PackStore.version.value++
            }
            // le téléphone demande où on en est, pour reprendre l'envoi
            ev.path.startsWith(PATH_HAVE) -> {
                val id = ev.path.removePrefix(PATH_HAVE)
                val dir = safeDir(id) ?: return
                val names = runCatching { org.json.JSONArray(String(ev.data)) }.getOrNull() ?: return
                val o = JSONObject()
                for (i in 0 until names.length()) {
                    val n = names.getString(i)
                    val fin = File(dir, n); val part = File(dir, "$n.part")
                    o.put(n, when { fin.exists() && !part.exists() -> fin.length(); part.exists() -> part.length(); else -> 0L })
                }
                o.put("complete", if (PackStore.isComplete(dir)) 1L else 0L)
                Wearable.getMessageClient(this).sendMessage(ev.sourceNodeId, PATH_HAS + id, o.toString().toByteArray())
            }
        }
    }

    /** Données synchronisées (livrées même si la montre était hors de portée au moment de l'envoi). */
    override fun onDataChanged(events: com.google.android.gms.wearable.DataEventBuffer) {
        for (e in events) {
            val item = e.dataItem
            val path = item.uri.path ?: continue
            val node = item.uri.host ?: continue
            when {
                path.startsWith(PATH_COURSE) -> {
                    val id = path.removePrefix(PATH_COURSE)
                    if (id.isEmpty() || id.contains("/") || id.contains("..")) continue
                    if (e.type == com.google.android.gms.wearable.DataEvent.TYPE_DELETED) { CourseStore.delete(this, id); continue }
                    val json = readAsset(item, "json") ?: continue
                    val p = CourseStore.save(this, id, json) ?: continue
                    val (cov, map) = CourseStore.coverage(this, p.route)
                    val ack = JSONObject().apply { put("coverage", cov); put("map", map ?: "") }.toString()
                    Wearable.getMessageClient(this).sendMessage(node, PATH_COURSE_ACK + id, ack.toByteArray())
                }
                path == PATH_LIVEROUTE && e.type == com.google.android.gms.wearable.DataEvent.TYPE_CHANGED -> {
                    val json = readAsset(item, "json") ?: continue
                    LiveSync.receiveRoute(this, json.toByteArray())
                }
            }
        }
    }

    private fun readAsset(item: com.google.android.gms.wearable.DataItem, key: String): String? = runCatching {
        val map = com.google.android.gms.wearable.DataMapItem.fromDataItem(item).dataMap
        val asset = map.getAsset(key) ?: return null
        val fd = com.google.android.gms.tasks.Tasks.await(Wearable.getDataClient(this).getFdForAsset(asset), 30, java.util.concurrent.TimeUnit.SECONDS)
        fd.inputStream.use { String(it.readBytes()) }
    }.getOrNull()

    override fun onChannelOpened(channel: ChannelClient.Channel) {
        val t = target(channel) ?: return
        val part = File(t.dir, "${t.name}.part")
        // nouvelle version du paquet en cours de réception : il redevient incomplet
        if (t.name != "meta.json") File(t.dir, "meta.json").delete()
        val client = Wearable.getChannelClient(this)
        if (t.off == 0L) {
            part.delete()
            client.receiveFile(channel, Uri.fromFile(part), false)
        } else if (part.exists() && part.length() == t.off) {
            // reprise : on complète le fichier là où il s'était arrêté
            client.receiveFile(channel, Uri.fromFile(part), true)
        } else {
            // décalage incohérent : le téléphone redemandera où on en est
            client.close(channel, 1)
        }
    }

    override fun onInputClosed(channel: ChannelClient.Channel, closeReason: Int, appSpecificErrorCode: Int) {
        val t = target(channel) ?: return
        val part = File(t.dir, "${t.name}.part")
        // fichier complet → on le valide ; sinon on GARDE le morceau reçu pour reprendre plus tard
        val complete = part.exists() && if (t.size >= 0) part.length() >= t.size
            else closeReason == ChannelClient.ChannelCallback.CLOSE_REASON_NORMAL
        if (complete) {
            val dest = File(t.dir, t.name)
            dest.delete()
            part.renameTo(dest)
        }
        if (PackStore.isComplete(t.dir)) {
            PackStore.version.value++
            Wearable.getMessageClient(this).sendMessage(channel.nodeId, PATH_ACK + t.dir.name, ByteArray(0))
        }
    }
}
