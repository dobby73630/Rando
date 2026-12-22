package fr.cedric.rando.wear

import android.content.Context
import com.google.android.gms.wearable.Wearable
import org.json.JSONArray
import org.json.JSONObject

const val PATH_LIVE = "/rando-live"
const val PATH_LIVE_END = "/rando-live-end"
const val PATH_LIVE_REQ = "/rando-live-req"
const val PATH_NEW_ROUTE = "/rando-newroute"

/** Réplication de la rando en cours vers le téléphone (position, stats, tracé, trace parcourue). */
object LiveSync {
    private var lastSend = 0L
    private var lastFull = 0L
    private var lastRoute: ActiveRoute? = null
    var hikeName: String = "Rando"
    @Volatile private var lastApplied = 0L

    private fun pts(list: List<TP>, max: Int): JSONArray {
        val step = maxOf(1, list.size / max)
        val a = JSONArray()
        list.forEachIndexed { i, p ->
            if (i % step == 0 || i == list.lastIndex) a.put(JSONArray().apply {
                put(Math.round(p.lat * 1e5) / 1e5); put(Math.round(p.lon * 1e5) / 1e5)
                if (!p.ele.isNaN()) put(Math.round(p.ele))
            })
        }
        return a
    }

    fun force() { lastSend = 0; lastFull = 0 }

    /** Appelé à chaque position : envoie un résumé toutes les 15 s, le tracé complet toutes les minutes. */
    fun maybeSend(ctx: Context) {
        val now = System.currentTimeMillis()
        if (now - lastSend < 15_000) return
        val f = Nav.fix.value ?: return
        lastSend = now
        val st = Nav.stats.value
        val p = Nav.progress.value
        val o = JSONObject().apply {
            put("id", "h" + st.start); put("name", hikeName); put("pack", Nav.packId ?: "")
            put("t", now); put("lat", f.lat); put("lon", f.lon)
            st.altitude?.let { put("alt", it) }
            put("elapsed", st.elapsedMs); put("walked", st.walked); put("ascent", st.ascent); put("descent", st.descent)
            put("kcal", st.kcal); if (st.bpmFresh) put("bpm", st.bpm)
            p?.let { put("remaining", it.totalRemaining) }
            Nav.eta()?.let { put("eta", it) }
            val r = Nav.route.value
            if (r !== lastRoute || now - lastFull > 60_000) {
                lastRoute = r; lastFull = now
                put("route", if (r != null) pts(r.pts, 800) else JSONArray())
                put("crumb", pts(synchronized(Nav.breadcrumb) { Nav.breadcrumb.toList() }, 400))
            }
        }
        send(ctx, PATH_LIVE, o.toString().toByteArray())
    }

    fun sendEnd(ctx: Context) = send(ctx, PATH_LIVE_END, ByteArray(0))

    private fun send(ctx: Context, path: String, data: ByteArray) {
        val app = ctx.applicationContext
        Wearable.getNodeClient(app).connectedNodes.addOnSuccessListener { nodes ->
            nodes.forEach { Wearable.getMessageClient(app).sendMessage(it.id, path, data) }
        }
    }

    /** Nouveau trajet envoyé par le téléphone pendant la rando. */
    fun receiveRoute(ctx: Context, data: ByteArray) {
        val o = runCatching { JSONObject(String(data)) }.getOrNull() ?: return
        val a = o.optJSONArray("pts") ?: return
        val list = (0 until a.length()).map {
            val p = a.getJSONArray(it)
            TP(p.getDouble(0), p.getDouble(1), if (p.length() > 2) p.getDouble(2) else Double.NaN)
        }
        if (list.size < 2) return
        val name = o.optString("name", "Trajet du téléphone")
        // un même trajet peut arriver deux fois (message + données synchronisées) : on ne l'applique qu'une fois
        val stamp = o.optLong("t", 0L)
        if (stamp != 0L && stamp <= lastApplied) return
        if (stamp != 0L) lastApplied = stamp
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            // gardé dans la bibliothèque de la montre, affiché avec les cartes installées
            val np = runCatching { CourseStore.save(ctx, "live-" + (if (stamp != 0L) stamp else System.currentTimeMillis()), String(data)) }.getOrNull()
            if (Nav.packId != null) {
                Nav.goTo(list, "Nouveau trajet reçu du téléphone")
                np?.let { CourseStore.enrich(ctx, it).graphFile }?.let { OfflineRouter.file = it }
            }
        }
    }
}
