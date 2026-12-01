package fr.cedric.rando

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/** Paramètres d'un paquet « carte hors ligne » envoyé à la montre. */
data class PackRequest(
    val id: String,
    val name: String,
    val route: Route?,          // null = zone sans tracé
    val zone: BBox?,            // rectangle (si pas de tracé)
    val layers: List<Layer>,
    val corridorM: Double,
    val minZ: Int = 8,
    val maxZ: Int,
)

sealed class PackProgress {
    data class Download(val layer: Layer, val done: Int, val total: Int) : PackProgress()
    data class Send(val file: String, val pct: Int) : PackProgress()
    data object WaitAck : PackProgress()
}

const val PATH_PREFIX = "/rando/"
const val PATH_ACK = "/rando-ack/"

object PackBuilder {

    fun tiles(req: PackRequest, layer: Layer): Set<Long> {
        val maxZ = minOf(req.maxZ, layer.maxZoom)
        val pts = req.route?.points
        return if (pts != null && pts.size >= 2) Geo.corridorTiles(pts, req.corridorM, req.minZ, maxZ)
        else Geo.bboxTiles(req.zone ?: return emptySet(), req.minZ, maxZ)
    }

    fun estimate(req: PackRequest): Pair<Int, Double> {
        var n = 0
        req.layers.forEach { n += tiles(req, it).size }
        return n to n * 0.028 // ~28 Ko par tuile en moyenne
    }

    /** Télécharge les tuiles et construit un fichier MBTiles par fond de carte. */
    suspend fun build(ctx: Context, req: PackRequest, onProgress: (PackProgress) -> Unit): File = withContext(Dispatchers.IO) {
        val dir = File(ctx.cacheDir, "packs/${req.id}").apply { deleteRecursively(); mkdirs() }
        val layersJson = JSONArray()
        for (layer in req.layers) {
            val keys = tiles(req, layer).toList()
            val file = File(dir, "${layer.key}.mbtiles")
            val db = SQLiteDatabase.openOrCreateDatabase(file, null)
            db.execSQL("CREATE TABLE metadata (name TEXT, value TEXT)")
            db.execSQL("CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB)")
            db.execSQL("CREATE UNIQUE INDEX tile_index ON tiles (zoom_level, tile_column, tile_row)")
            val ins = db.compileStatement("INSERT OR REPLACE INTO tiles VALUES (?,?,?,?)")
            val done = AtomicInteger(0)
            val sem = Semaphore(6)
            val lock = Any()
            coroutineScope {
                keys.map { k ->
                    async {
                        sem.withPermit {
                            val z = Geo.keyZ(k); val x = Geo.keyX(k); val y = Geo.keyY(k)
                            var data: ByteArray? = null
                            for (attempt in 0..2) {
                                data = Http.getBytes(layer.url(z, x, y))
                                if (data != null) break
                            }
                            if (data != null) synchronized(lock) {
                                ins.clearBindings()
                                ins.bindLong(1, z.toLong()); ins.bindLong(2, x.toLong())
                                ins.bindLong(3, ((1 shl z) - 1 - y).toLong()) // convention TMS
                                ins.bindBlob(4, data)
                                ins.executeInsert()
                            }
                            val d = done.incrementAndGet()
                            if (d % 10 == 0 || d == keys.size) onProgress(PackProgress.Download(layer, d, keys.size))
                        }
                    }
                }.awaitAll()
            }
            db.execSQL("INSERT INTO metadata VALUES ('name', ?)", arrayOf(layer.label))
            db.execSQL("INSERT INTO metadata VALUES ('format', 'png')")
            db.close()
            layersJson.put(JSONObject().apply {
                put("key", layer.key); put("label", layer.label); put("file", file.name)
                put("minZ", req.minZ); put("maxZ", minOf(req.maxZ, layer.maxZoom))
            })
        }
        val pts = req.route?.points ?: emptyList()
        val box = Geo.bbox(pts)?.let { Geo.expand(it, req.corridorM) } ?: req.zone
        val meta = JSONObject().apply {
            put("id", req.id); put("name", req.name); put("created", System.currentTimeMillis())
            put("layers", layersJson)
            box?.let { put("bbox", JSONArray(listOf(it.south, it.west, it.north, it.east))) }
            if (pts.isNotEmpty()) {
                put("route", ptsToJson(pts))
                put("distance", req.route!!.distance)
                put("ascent", req.route.climb.first)
            }
        }
        File(dir, "meta.json").writeText(meta.toString())
        dir
    }

    /** Envoie le dossier à la montre (tuiles d'abord, meta.json en dernier) puis attend l'accusé. */
    suspend fun send(ctx: Context, packId: String, dir: File, onProgress: (PackProgress) -> Unit): Boolean = withContext(Dispatchers.IO) {
        val nodes = Wearable.getNodeClient(ctx).connectedNodes.await()
        if (nodes.isEmpty()) throw IllegalStateException("Aucune montre connectée")
        val channels = Wearable.getChannelClient(ctx)
        val files = dir.listFiles()!!.sortedBy { if (it.name == "meta.json") 1 else 0 }
        for (node in nodes) {
            for (f in files) {
                val ch = channels.openChannel(node.id, "$PATH_PREFIX$packId/${f.name}").await()
                val out = channels.getOutputStream(ch).await()
                val total = f.length().coerceAtLeast(1)
                var sent = 0L
                var lastPct = -1
                f.inputStream().use { ins ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        sent += n
                        val pct = (sent * 100 / total).toInt()
                        if (pct != lastPct) { lastPct = pct; onProgress(PackProgress.Send(f.name, pct)) }
                    }
                }
                out.flush()
                out.close()
            }
        }
        onProgress(PackProgress.WaitAck)
        val ok = withTimeoutOrNull(90_000) { waitAck(ctx, packId) } ?: false
        if (ok) dir.deleteRecursively()
        ok
    }

    private suspend fun waitAck(ctx: Context, packId: String): Boolean = suspendCancellableCoroutine { cont ->
        val client = Wearable.getMessageClient(ctx)
        lateinit var listener: MessageClient.OnMessageReceivedListener
        listener = MessageClient.OnMessageReceivedListener { ev ->
            if (ev.path == "$PATH_ACK$packId") {
                client.removeListener(listener)
                if (cont.isActive) cont.resume(true)
            }
        }
        client.addListener(listener)
        cont.invokeOnCancellation { client.removeListener(listener) }
    }
}
