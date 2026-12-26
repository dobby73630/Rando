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
/** Le téléphone a (re)nommé une rando : /rando-hikename/<id>, nom en UTF-8. */
const val PATH_HIKE_NAME = "/rando-hikename/"

/** Ce qu'on affiche d'une rando terminée (petit fichier à côté de la trace complète). */
data class HikeMeta(
    val id: String, val name: String, val start: Long, val end: Long, val walked: Double, val movingMs: Long,
    val ascent: Double, val descent: Double, val avgBpm: Int, val maxBpm: Int, val kcal: Int, val marks: Int, val sent: Boolean,
)

/** Un point enregistré pendant la rando. */
class HikeSample(val t: Long, val lat: Double, val lon: Double, val alt: Double, val hr: Int, val baro: Double = Double.NaN)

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
            // itinéraire suivi (le téléphone le classe alors dans « Déjà faits »)
            Nav.packId?.let { put("pack", it) }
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
                        // altitude barométrique brute : le téléphone s'en sert pour recaler la courbe sur le relief
                        if (s.baro.isNaN()) put(JSONObject.NULL) else put(Math.round(s.baro * 10) / 10.0)
                    })
                }
            })
        }
        val f = File(dir(ctx), "$id.json")
        f.writeText(o.toString())
        writeMeta(ctx, metaOf(o, sent = false))
        version.value++
        return f
    }

    /** Range une rando déjà construite (démonstration pour les captures). */
    fun store(ctx: Context, o: JSONObject, sent: Boolean) {
        val id = o.getString("id"); if (!safe(id)) return
        File(dir(ctx), "$id.json").writeText(o.toString())
        writeMeta(ctx, metaOf(o, sent))
        version.value++
    }

    /** Change à chaque ajout, envoi, renommage ou suppression : l'écran « Mes randos » se met à jour. */
    val version = kotlinx.coroutines.flow.MutableStateFlow(0)

    private fun safe(id: String) = !id.contains("/") && !id.contains("..") && id.isNotBlank()
    private fun traceFiles(ctx: Context) = dir(ctx).listFiles { f -> f.name.endsWith(".json") && !f.name.endsWith(".meta.json") } ?: emptyArray()
    private fun metaFile(ctx: Context, id: String) = File(dir(ctx), "$id.meta.json")

    private fun metaOf(o: JSONObject, sent: Boolean) = HikeMeta(
        o.optString("id"), o.optString("name", "Rando"), o.optLong("start"), o.optLong("end"), o.optDouble("walked", 0.0),
        o.optLong("movingMs"), o.optDouble("ascent", 0.0), o.optDouble("descent", 0.0), o.optInt("avgBpm"), o.optInt("maxBpm"),
        o.optInt("kcal"), o.optJSONArray("marks")?.length() ?: 0, sent,
    )

    private fun writeMeta(ctx: Context, m: HikeMeta) {
        val o = JSONObject().apply {
            put("id", m.id); put("name", m.name); put("start", m.start); put("end", m.end); put("walked", m.walked)
            put("movingMs", m.movingMs); put("ascent", m.ascent); put("descent", m.descent); put("avgBpm", m.avgBpm)
            put("maxBpm", m.maxBpm); put("kcal", m.kcal); put("marks", m.marks); put("sent", m.sent)
        }
        val tmp = File(dir(ctx), "${m.id}.meta.tmp"); tmp.writeText(o.toString()); tmp.renameTo(metaFile(ctx, m.id))
    }

    private fun readMeta(ctx: Context, id: String): HikeMeta? = runCatching {
        val o = JSONObject(metaFile(ctx, id).readText())
        metaOf(o, o.optBoolean("sent"))
    }.getOrNull()

    /** Randos terminées gardées sur la montre, la plus récente d'abord. */
    fun list(ctx: Context): List<HikeMeta> = traceFiles(ctx).mapNotNull { f ->
        val id = f.name.removeSuffix(".json")
        readMeta(ctx, id) ?: runCatching { metaOf(JSONObject(f.readText()), sent = false).also { writeMeta(ctx, it) } }.getOrNull()
    }.sortedByDescending { it.start }

    fun pendingCount(ctx: Context) = list(ctx).count { !it.sent }

    fun rename(ctx: Context, id: String, name: String) {
        if (!safe(id) || name.isBlank()) return
        val m = readMeta(ctx, id) ?: return
        writeMeta(ctx, m.copy(name = name.trim().take(80)))
        version.value++
    }

    /** Supprime de la montre seulement (le téléphone garde sa copie). */
    fun delete(ctx: Context, id: String) {
        if (!safe(id)) return
        File(dir(ctx), "$id.json").delete(); metaFile(ctx, id).delete()
        version.value++
    }

    fun markSent(ctx: Context, id: String) {
        if (!safe(id)) return
        // on garde la rando sur la montre (« Mes randos ») : elle est juste marquée comme reçue
        readMeta(ctx, id)?.let { writeMeta(ctx, it.copy(sent = true)) }
        version.value++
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
            val sent = list(app).filter { it.sent }.map { it.id }.toSet()
            val files = traceFiles(app).filter { it.name.removeSuffix(".json") !in sent }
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
