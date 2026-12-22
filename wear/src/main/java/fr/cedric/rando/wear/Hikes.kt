package fr.cedric.rando.wear

import android.content.Context
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

const val PATH_HIKE = "/rando-hike/"
const val PATH_HIKE_ACK = "/rando-hikeack/"

/** Un point enregistré pendant la rando. */
class HikeSample(val t: Long, val lat: Double, val lon: Double, val alt: Double, val hr: Int)

/** Randos enregistrées sur la montre, envoyées au téléphone (puis Samsung Health). */
object HikeStore {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun dir(ctx: Context) = File(ctx.filesDir, "hikes").apply { mkdirs() }

    /** Enregistre la sortie en cours ; null si trop courte pour être gardée. */
    fun saveCurrent(ctx: Context, name: String): File? {
        val st = Nav.stats.value
        val samples = synchronized(Nav.samples) { Nav.samples.toList() }
        if (samples.size < 10 || st.walked < 150) return null
        val id = "h" + st.start
        val o = JSONObject().apply {
            put("id", id); put("name", name)
            put("start", st.start); put("end", maxOf(samples.last().t, System.currentTimeMillis()))
            put("walked", st.walked); put("movingMs", st.movingMs)
            put("ascent", st.ascent); put("descent", st.descent)
            put("avgBpm", st.avgBpm); put("maxBpm", st.maxBpm)
            put("kcal", st.kcal.toInt())
            // points marqués pendant la rando
            put("marks", JSONArray().apply {
                synchronized(Marks.list) { Marks.list.toList() }.forEach { m ->
                    put(JSONArray().apply { put(m.t); put(m.lat); put(m.lon); if (m.ele == null) put(JSONObject.NULL) else put(Math.round(m.ele)); put(m.name) })
                }
            })
            put("samples", JSONArray().apply {
                samples.forEach { s ->
                    put(JSONArray().apply {
                        put(s.t); put(s.lat); put(s.lon)
                        if (s.alt.isNaN()) put(JSONObject.NULL) else put(Math.round(s.alt * 10) / 10.0)
                        put(s.hr)
                    })
                }
            })
        }
        val f = File(dir(ctx), "$id.json")
        f.writeText(o.toString())
        return f
    }

    fun pendingCount(ctx: Context) = dir(ctx).listFiles { f -> f.name.endsWith(".json") }?.size ?: 0

    fun markSent(ctx: Context, id: String) {
        if (id.contains("/") || id.contains("..")) return
        File(dir(ctx), "$id.json").delete()
        // le téléphone l'a : on retire aussi la donnée synchronisée
        runCatching {
            Wearable.getDataClient(ctx.applicationContext)
                .deleteDataItems(android.net.Uri.Builder().scheme("wear").path(PATH_HIKE + id).build())
        }
    }

    /**
     * Envoie au téléphone les randos pas encore confirmées, en données synchronisées : Android les
     * livre tout seul dès que le téléphone est de nouveau à portée (même si l'appli est fermée).
     */
    fun push(ctx: Context) {
        val app = ctx.applicationContext
        scope.launch {
            val files = dir(app).listFiles { f -> f.name.endsWith(".json") } ?: return@launch
            for (f in files) runCatching {
                val req = com.google.android.gms.wearable.PutDataMapRequest.create(PATH_HIKE + f.name.removeSuffix(".json")).apply {
                    dataMap.putAsset("json", com.google.android.gms.wearable.Asset.createFromBytes(f.readBytes()))
                    dataMap.putLong("size", f.length())
                }.asPutDataRequest().setUrgent()
                Wearable.getDataClient(app).putDataItem(req).await()
            }
        }
    }
}
