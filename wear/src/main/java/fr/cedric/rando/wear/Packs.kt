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
    fun savePlanned(ctx: Context, base: Pack, pts: List<TP>): Pack {
        val id = "w" + java.util.UUID.randomUUID().toString().take(7)
        val dir = File(root(ctx), id).apply { mkdirs() }
        val name = "Montre " + java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale.FRANCE).format(java.util.Date())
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

/** Reçoit les fichiers envoyés par le téléphone, même quand l'appli est fermée. */
class ReceiverService : WearableListenerService() {

    private fun target(channel: ChannelClient.Channel): Pair<File, String>? {
        val p = channel.path
        if (!p.startsWith(PATH_PREFIX)) return null
        val parts = p.removePrefix(PATH_PREFIX).split("/")
        if (parts.size != 2) return null
        val (id, name) = parts
        if (id.contains("..") || name.contains("..")) return null
        return File(PackStore.root(this), id).apply { mkdirs() } to name
    }

    override fun onMessageReceived(ev: com.google.android.gms.wearable.MessageEvent) {
        when {
            ev.path.startsWith(PATH_WIFI) -> {
                WifiOffer.save(this, ev.sourceNodeId, String(ev.data))
                if (!WifiOffer.tryStart(this)) {
                    // Android refuse de démarrer en arrière-plan : on demande d'ouvrir l'appli
                    Wearable.getMessageClient(this).sendMessage(ev.sourceNodeId, PATH_WIFI_OPEN + ev.path.removePrefix(PATH_WIFI), ByteArray(0))
                }
            }
            ev.path.startsWith(PATH_HIKE_ACK) -> HikeStore.markSent(this, ev.path.removePrefix(PATH_HIKE_ACK))
        }
    }

    override fun onChannelOpened(channel: ChannelClient.Channel) {
        val (dir, name) = target(channel) ?: return
        val part = File(dir, "$name.part")
        part.delete()
        // nouvelle version du paquet en cours de réception : il redevient incomplet
        if (name != "meta.json") File(dir, "meta.json").delete()
        Wearable.getChannelClient(this).receiveFile(channel, Uri.fromFile(part), false)
    }

    override fun onInputClosed(channel: ChannelClient.Channel, closeReason: Int, appSpecificErrorCode: Int) {
        val (dir, name) = target(channel) ?: return
        val part = File(dir, "$name.part")
        if (closeReason == ChannelClient.ChannelCallback.CLOSE_REASON_NORMAL && part.exists()) {
            val dest = File(dir, name)
            dest.delete()
            part.renameTo(dest)
        } else {
            part.delete()
        }
        if (PackStore.isComplete(dir)) {
            PackStore.version.value++
            Wearable.getMessageClient(this).sendMessage(channel.nodeId, PATH_ACK + dir.name, ByteArray(0))
        }
    }
}

