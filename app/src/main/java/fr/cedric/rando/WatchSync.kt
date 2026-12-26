package fr.cedric.rando

import android.content.Context
import com.google.android.gms.wearable.Asset
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * Synchronisation des itinéraires avec la montre, façon Garmin : un itinéraire est une petite donnée
 * (quelques Ko) livrée par Android dès que la montre est connectée ; la montre l'affiche avec les
 * cartes par région déjà installées. Plus besoin de renvoyer une carte à chaque itinéraire.
 */
object WatchSync {
    const val PATH_COURSE = "/rando-course/"
    const val PATH_COURSE_ACK = "/rando-course-ack/"
    const val PATH_COURSE_DEL = "/rando-course-del/"
    const val PATH_LIVEROUTE = "/rando-liveroute"
    const val PATH_MAPS_REQ = "/rando-maps-req"
    const val PATH_MAPS = "/rando-maps"

    /** Accusé de la montre : reçu, avec la part du tracé couverte par ses cartes. */
    data class Ack(val t: Long, val coverage: Double, val map: String)
    /** Une carte installée sur la montre. */
    data class WatchMap(val id: String, val name: String, val mb: Double, val bbox: BBox?)

    val acks = MutableStateFlow<Map<String, Ack>>(emptyMap())
    /** Itinéraires envoyés mais pas encore confirmés par la montre. */
    val pending = MutableStateFlow<Set<String>>(emptySet())

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("watchsync", Context.MODE_PRIVATE)

    @Volatile private var loaded = false

    /** État chargé une fois avant toute modification (sinon un service lancé seul effacerait l'état enregistré). */
    private fun ensure(ctx: Context) { if (!loaded) load(ctx) }

    fun load(ctx: Context) {
        loaded = true
        val p = prefs(ctx)
        acks.value = (p.getStringSet("acks", emptySet()) ?: emptySet()).mapNotNull { s ->
            runCatching { val o = JSONObject(s); o.getString("id") to Ack(o.getLong("t"), o.getDouble("c"), o.optString("m")) }.getOrNull()
        }.toMap()
        pending.value = p.getStringSet("pending", emptySet())?.toSet() ?: emptySet()
    }

    private fun persist(ctx: Context) {
        prefs(ctx).edit()
            .putStringSet("acks", acks.value.map { (id, a) -> JSONObject().apply { put("id", id); put("t", a.t); put("c", a.coverage); put("m", a.map) }.toString() }.toSet())
            .putStringSet("pending", pending.value)
            .apply()
    }

    /** Contenu envoyé : tracé (≤ 3 000 points), repères, nom. */
    fun courseJson(r: Route): String {
        val pts = r.points
        val step = maxOf(1, pts.size / 3000)
        return JSONObject().apply {
            put("id", r.id); put("name", r.name); put("updated", System.currentTimeMillis()); put("t", System.currentTimeMillis())
            put("pts", JSONArray().apply {
                pts.forEachIndexed { i, p ->
                    if (i % step == 0 || i == pts.lastIndex) put(JSONArray().apply {
                        put(Math.round(p.lat * 1e6) / 1e6); put(Math.round(p.lon * 1e6) / 1e6)
                        if (!p.ele.isNaN()) put(Math.round(p.ele * 10) / 10.0)
                    })
                }
            })
            put("markers", JSONArray().apply { r.markers.forEach { put(it.toJson()) } })
        }.toString()
    }

    /** Met l'itinéraire à disposition de la montre (livré dès qu'elle est connectée). */
    suspend fun putCourse(ctx: Context, r: Route): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val req = PutDataMapRequest.create(PATH_COURSE + r.id).apply {
                dataMap.putAsset("json", Asset.createFromBytes(courseJson(r).toByteArray()))
                dataMap.putLong("t", System.currentTimeMillis())
            }.asPutDataRequest().setUrgent()
            Wearable.getDataClient(ctx).putDataItem(req).await()
            pending.value = pending.value + r.id
            acks.value = acks.value - r.id
            persist(ctx)
            true
        }.getOrDefault(false)
    }

    /** Retire l'itinéraire de la montre (supprimé sur le téléphone). */
    fun removeCourse(ctx: Context, id: String) {
        ensure(ctx)
        runCatching {
            Wearable.getDataClient(ctx).deleteDataItems(android.net.Uri.Builder().scheme("wear").path(PATH_COURSE + id).build())
        }
        acks.value = acks.value - id; pending.value = pending.value - id
        persist(ctx)
    }

    /** Nouveau trajet pendant la rando : message immédiat + donnée synchronisée (si la montre est hors de portée). */
    suspend fun putLiveRoute(ctx: Context, json: String): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val req = PutDataMapRequest.create(PATH_LIVEROUTE).apply {
                dataMap.putAsset("json", Asset.createFromBytes(json.toByteArray()))
                dataMap.putLong("t", System.currentTimeMillis())
            }.asPutDataRequest().setUrgent()
            Wearable.getDataClient(ctx).putDataItem(req).await()
            true
        }.getOrDefault(false)
    }

    fun onAck(ctx: Context, id: String, data: ByteArray) {
        ensure(ctx)
        val o = runCatching { JSONObject(String(data)) }.getOrNull() ?: JSONObject()
        acks.value = acks.value + (id to Ack(System.currentTimeMillis(), o.optDouble("coverage", 0.0), o.optString("map")))
        pending.value = pending.value - id
        persist(ctx)
    }

    fun onDeletedOnWatch(ctx: Context, id: String) {
        ensure(ctx)
        acks.value = acks.value - id; pending.value = pending.value - id
        runCatching { Wearable.getDataClient(ctx).deleteDataItems(android.net.Uri.Builder().scheme("wear").path(PATH_COURSE + id).build()) }
        persist(ctx)
    }

    /** Demande à la montre ses cartes installées ; null si la montre ne répond pas (hors de portée). */
    suspend fun watchMaps(ctx: Context, timeoutMs: Long = 4000): List<WatchMap>? = withContext(Dispatchers.IO) {
        val nodes = runCatching { Wearable.getNodeClient(ctx).connectedNodes.await() }.getOrNull().orEmpty()
        if (nodes.isEmpty()) return@withContext null
        val answer = CompletableDeferred<String>()
        val client = Wearable.getMessageClient(ctx)
        val l = MessageClient.OnMessageReceivedListener { ev -> if (ev.path == PATH_MAPS) answer.complete(String(ev.data)) }
        client.addListener(l).await()
        try {
            nodes.forEach { runCatching { client.sendMessage(it.id, PATH_MAPS_REQ, ByteArray(0)).await() } }
            val s = withTimeoutOrNull(timeoutMs) { answer.await() } ?: return@withContext null
            val a = runCatching { JSONArray(s) }.getOrNull() ?: return@withContext emptyList()
            (0 until a.length()).map { a.getJSONObject(it) }.map { o ->
                val b = o.optJSONArray("bbox")
                WatchMap(o.optString("id"), o.optString("name"), o.optDouble("mb"),
                    b?.let { BBox(it.getDouble(0), it.getDouble(1), it.getDouble(2), it.getDouble(3)) })
            }
        } finally {
            runCatching { client.removeListener(l) }
        }
    }

    /** Part du tracé couverte par les cartes de la montre, et la carte principale. */
    fun coverage(pts: List<TP>, maps: List<WatchMap>): Pair<Double, String?> {
        if (pts.isEmpty() || maps.isEmpty()) return 0.0 to null
        val step = maxOf(1, pts.size / 200)
        val sample = pts.filterIndexed { i, _ -> i % step == 0 }
        val counts = HashMap<String, Int>()
        var n = 0
        for (p in sample) {
            val m = maps.firstOrNull { it.bbox != null && p.lat in it.bbox.south..it.bbox.north && p.lon in it.bbox.west..it.bbox.east } ?: continue
            n++; counts[m.name] = (counts[m.name] ?: 0) + 1
        }
        return n.toDouble() / sample.size to counts.maxByOrNull { it.value }?.key
    }
}
