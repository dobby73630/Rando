package fr.cedric.rando

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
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
    val wifi: Boolean = true,
)

sealed class PackProgress {
    data class Download(val layer: Layer, val done: Int, val total: Int) : PackProgress()
    data class Send(val file: String, val pct: Int) : PackProgress()
    data object WaitAck : PackProgress()
    data class Status(val text: String, val pct: Float?) : PackProgress()
}

const val PATH_PREFIX = "/rando/"
const val PATH_ACK = "/rando-ack/"

/** Écritures SQLite sans fsync à chaque tuile (beaucoup plus rapide). */
fun fast(db: SQLiteDatabase) {
    db.rawQuery("PRAGMA journal_mode=OFF", null).use { it.moveToFirst() }
    db.execSQL("PRAGMA synchronous=OFF")
}

/** Cache de tuiles sur le téléphone : renvoyer la même zone est instantané. */
class TileCache private constructor(private val db: SQLiteDatabase) {
    fun get(z: Int, x: Int, y: Int): ByteArray? = synchronized(db) {
        db.rawQuery("SELECT d FROM t WHERE k=?", arrayOf(Geo.tileKey(z, x, y).toString())).use { c ->
            if (c.moveToFirst()) c.getBlob(0) else null
        }
    }

    fun put(z: Int, x: Int, y: Int, data: ByteArray) = synchronized(db) {
        db.execSQL("INSERT OR REPLACE INTO t VALUES (?,?,?)", arrayOf<Any>(Geo.tileKey(z, x, y), data, System.currentTimeMillis()))
    }

    companion object {
        private val open = HashMap<Layer, TileCache>()
        private const val MAX_BYTES = 800L * 1024 * 1024

        fun open(ctx: Context, layer: Layer): TileCache = synchronized(open) {
            open.getOrPut(layer) {
                val f = java.io.File(ctx.filesDir, "tilecache-${layer.key}.db")
                // au-delà de 800 Mo on repart de zéro (simple et suffisant)
                if (f.length() > MAX_BYTES) f.delete()
                val db = SQLiteDatabase.openOrCreateDatabase(f, null)
                db.execSQL("PRAGMA synchronous=OFF")
                db.execSQL("CREATE TABLE IF NOT EXISTS t (k INTEGER PRIMARY KEY, d BLOB, ts INTEGER)")
                TileCache(db)
            }
        }
    }
}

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
            fast(db)
            db.execSQL("CREATE TABLE metadata (name TEXT, value TEXT)")
            db.execSQL("CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB)")
            db.execSQL("CREATE UNIQUE INDEX tile_index ON tiles (zoom_level, tile_column, tile_row)")
            val ins = db.compileStatement("INSERT OR REPLACE INTO tiles VALUES (?,?,?,?)")
            val cache = TileCache.open(ctx, layer)
            val done = AtomicInteger(0)
            // IGN encaisse bien la charge ; OpenTopoMap est un petit serveur bénévole
            val sem = Semaphore(if (layer == Layer.IGN) 12 else 4)
            val lock = Any()
            coroutineScope {
                keys.map { k ->
                    async {
                        val z = Geo.keyZ(k); val x = Geo.keyX(k); val y = Geo.keyY(k)
                        var data: ByteArray? = cache.get(z, x, y)
                        if (data == null) sem.withPermit {
                            for (attempt in 0..2) {
                                data = Http.getTile(layer.url(z, x, y))
                                if (data != null) break
                            }
                            data?.let { if (it.isNotEmpty()) cache.put(z, x, y, it) }
                        }
                        val bytes = data
                        if (bytes != null && bytes.isNotEmpty()) synchronized(lock) {
                            ins.clearBindings()
                            ins.bindLong(1, z.toLong()); ins.bindLong(2, x.toLong())
                            ins.bindLong(3, ((1 shl z) - 1 - y).toLong()) // convention TMS
                            ins.bindBlob(4, bytes)
                            ins.executeInsert()
                        }
                        val d = done.incrementAndGet()
                        if (d % 10 == 0 || d == keys.size) onProgress(PackProgress.Download(layer, d, keys.size))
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
    /** Wi-Fi d'abord (rapide), Bluetooth en secours. */
    suspend fun send(ctx: Context, packId: String, dir: File, useWifi: Boolean, onProgress: (PackProgress) -> Unit): Boolean = withContext(Dispatchers.IO) {
        val nodes = Wearable.getNodeClient(ctx).connectedNodes.await()
        if (nodes.isEmpty()) throw IllegalStateException("Aucune montre connectée")
        if (useWifi) {
            // 1) Wi-Fi direct (point d'accès privé du téléphone) 2) même réseau Wi-Fi 3) Bluetooth
            for (direct in listOf(true, false)) {
                if (!direct && WifiTransfer.localIps().isEmpty()) continue
                val r = WifiTransfer.send(ctx, nodes.first().id, packId, dir, direct) { s, p -> onProgress(PackProgress.Status(s, p)) }
                when (r) {
                    is WifiTransfer.Result.Done -> { dir.deleteRecursively(); return@withContext true }
                    is WifiTransfer.Result.Failed -> {
                        onProgress(PackProgress.Status((if (direct) "Wi-Fi direct" else "Wi-Fi") + " impossible : ${r.reason}", null))
                        delay(2500)
                    }
                }
            }
            onProgress(PackProgress.Status("Envoi en Bluetooth (plus lent)…", null))
        }
        sendBluetooth(ctx, packId, dir, onProgress)
    }

    private suspend fun sendBluetooth(ctx: Context, packId: String, dir: File, onProgress: (PackProgress) -> Unit): Boolean = withContext(Dispatchers.IO) {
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
