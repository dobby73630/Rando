package fr.cedric.rando.wear

import android.content.Context
import android.os.BatteryManager
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import kotlin.math.pow
import kotlin.math.sqrt

const val PATH_ALERT = "/rando-alert"
const val PATH_ALERT_CANCEL = "/rando-alert-cancel"

/** Modes GPS (comme Garmin : précision ou autonomie). */
object GpsMode {
    const val NORMAL = 0; const val ECO = 1; const val ULTRA = 2
    val labels = listOf("Normal", "Économie", "Ultra")
    /** intervalle entre deux positions (ms) */
    fun interval(m: Int) = when (m) { ECO -> 5_000L; ULTRA -> 20_000L; else -> 1_000L }
    fun get(ctx: Context) = ctx.getSharedPreferences("nav", Context.MODE_PRIVATE).getInt("gpsMode", NORMAL).coerceIn(0, 2)
    fun set(ctx: Context, m: Int) = ctx.getSharedPreferences("nav", Context.MODE_PRIVATE).edit().putInt("gpsMode", m).apply()
}

/** Autonomie restante estimée d'après la baisse réelle de la batterie depuis le départ. */
object Battery {
    private var t0 = 0L; private var p0 = -1
    @Volatile var percent = -1; private set
    @Volatile var hoursLeft: Double? = null; private set

    fun reset() { t0 = 0L; p0 = -1; hoursLeft = null }

    fun sample(ctx: Context) {
        val bm = ctx.getSystemService(BatteryManager::class.java) ?: return
        val p = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        if (p !in 0..100) return
        percent = p
        val now = System.currentTimeMillis()
        if (p0 < 0 || p > p0) { t0 = now; p0 = p; return }   // départ, ou montre rechargée
        val h = (now - t0) / 3600_000.0
        val drop = p0 - p
        if (h >= 0.25 && drop >= 2) hoursLeft = p / (drop / h)
    }
}

/**
 * Alerte orage : chute rapide de la pression ramenée au niveau de la mer (le baromètre seul varie
 * aussi avec l'altitude : on corrige avec l'altitude GPS, moyennée pour gommer son bruit).
 * Seuil : −4 hPa en 3 h, comme les montres de rando.
 */
object Storm {
    private val hist = ArrayDeque<Pair<Long, Double>>()   // (t, pression mer) toutes les 5 min
    private var accP = 0.0; private var accN = 0; private var accT = 0L
    private val gpsAlt = ArrayDeque<Double>()
    @Volatile var alertAt = 0L; private set
    @Volatile var drop3h = 0.0; private set

    fun reset() { hist.clear(); accP = 0.0; accN = 0; accT = 0L; gpsAlt.clear(); alertAt = 0L; drop3h = 0.0 }

    fun onGpsAltitude(alt: Double, accuracy: Float) {
        if (accuracy > 25) return
        gpsAlt.addLast(alt); while (gpsAlt.size > 120) gpsAlt.removeFirst()
    }

    /** Renvoie true quand il faut alerter. */
    fun onPressure(hPa: Float, now: Long = System.currentTimeMillis()): Boolean {
        if (gpsAlt.size < 20) return false
        val h = gpsAlt.sorted()[gpsAlt.size / 2]        // médiane : robuste aux sauts GPS
        val slp = hPa * (1 - h / 44330.0).pow(-5.255)
        if (accT == 0L) accT = now
        accP += slp; accN++
        if (now - accT < 5 * 60_000) return false
        hist.addLast(now to accP / accN); accP = 0.0; accN = 0; accT = now
        while (hist.isNotEmpty() && now - hist.first().first > 3 * 3600_000L + 60_000) hist.removeFirst()
        if (hist.size < 6) return false                  // au moins 30 min d'historique
        val maxP = hist.maxOf { it.second }
        drop3h = maxP - hist.last().second
        if (drop3h >= 4.0 && now - alertAt > 2 * 3600_000L) { alertAt = now; return true }
        return false
    }
}

/** Points marqués pendant la rando (source, vue, bivouac…), enregistrés avec la sortie. */
data class MarkPoint(val t: Long, val lat: Double, val lon: Double, val ele: Double?, val name: String)

object Marks {
    val list = ArrayList<MarkPoint>()
    fun clear() = synchronized(list) { list.clear() }
    fun add(f: NavFix, alt: Double?): MarkPoint = synchronized(list) {
        val m = MarkPoint(System.currentTimeMillis(), f.lat, f.lon, alt, "Point ${list.size + 1}")
        list.add(m); m
    }
    fun asPois(): List<WMark> = synchronized(list) { list.map { WMark(it.lat, it.lon, "rdv", it.name) } }
}

/** Ce qui arrive sur le tracé (« Up Ahead » de Garmin) : sommets, cols, lacs, refuges, points d'eau… */
data class AheadItem(val icon: String, val name: String, val dist: Double, val eta: Long?, val ele: Double?)

object Ahead {
    private var forRoute: ActiveRoute? = null
    private var forPois: List<WMark> = emptyList()
    private var items: List<Pair<Double, WMark>> = emptyList()   // (distance le long du tracé, point)

    /** Projette une fois les points d'intérêt proches (≤ 150 m) sur le tracé. */
    private fun index(r: ActiveRoute, pois: List<WMark>) {
        if (r === forRoute && pois == forPois) return   // même contenu : rien à recalculer (appelé à chaque image)
        forRoute = r; forPois = pois
        val out = ArrayList<Pair<Double, WMark>>()
        for (m in pois) {
            var best = Double.MAX_VALUE; var bi = -1
            var i = 0
            while (i < r.n) {
                val d = Geo.dist(m.lat, m.lon, r.lat[i], r.lon[i])
                if (d < best) { best = d; bi = i }
                i += if (d > 2000) 20 else 1                 // saute vite les zones lointaines
            }
            if (bi >= 0 && best <= 150) out.add(r.cum[bi] to m)
        }
        items = out.sortedBy { it.first }
    }

    fun list(pois: List<WMark>, max: Int = 6): List<AheadItem> {
        val r = Nav.route.value ?: return emptyList()
        val p = Nav.progress.value ?: return emptyList()
        index(r, pois)
        val done = p.done
        val out = ArrayList<AheadItem>()
        items.filter { it.first > done + 20 }.forEach { (d, m) ->
            out.add(AheadItem(m.icon, m.name.ifBlank { m.type.replaceFirstChar { it.uppercase() } }, d - done, Nav.etaAt(d), null))
        }
        // hauts de montées (ClimbPro) : souvent un col ou un sommet
        r.climbs.forEachIndexed { i, c ->
            if (c.endDist > done + 20 && out.none { kotlin.math.abs(it.dist - (c.endDist - done)) < 150 })
                out.add(AheadItem("⛰", "Haut de la montée ${i + 1}", c.endDist - done, Nav.etaAt(c.endDist), c.endEle))
        }
        out.add(AheadItem(if (r.isOutAndBack) "↩" else "🏁", if (Nav.returning) "Départ" else "Arrivée", r.cum[r.n - 1] - done, Nav.eta(), r.pts.last().ele.takeIf { !it.isNaN() }))
        return out.sortedBy { it.dist }.take(max)
    }
}

/**
 * Détection de chute (choc puis immobilité) ou d'immobilité prolongée : la montre demande
 * « Tout va bien ? » pendant 60 s ; sans réponse, le téléphone prévient tes proches par SMS.
 */
object SafetyMonitor {
    data class Prompt(val reason: String, val since: Long, val sent: Boolean = false, val noPhone: Boolean = false)
    val prompt = MutableStateFlow<Prompt?>(null)

    const val COUNTDOWN_MS = 60_000L
    private const val IMMOBILE_MS = 30 * 60_000L
    private var impactAt = 0L
    private var stillSince = 0L
    private var lastMove: Pair<Double, Double>? = null
    private var lastMoveAt = 0L
    private var lastPromptEnd = 0L

    fun enabled(ctx: Context) = ctx.getSharedPreferences("nav", Context.MODE_PRIVATE).getBoolean("safety", true)
    fun setEnabled(ctx: Context, on: Boolean) = ctx.getSharedPreferences("nav", Context.MODE_PRIVATE).edit().putBoolean("safety", on).apply()

    fun reset() { impactAt = 0L; stillSince = 0L; lastMove = null; lastMoveAt = 0L; prompt.value = null }

    /** Accéléromètre (m/s²) : choc > 3,5 g puis 20 s sans mouvement = chute probable. */
    fun onAccel(x: Float, y: Float, z: Float, now: Long = System.currentTimeMillis()): Boolean {
        val g = sqrt((x * x + y * y + z * z).toDouble()) / 9.81
        if (g > 3.5) { impactAt = now; stillSince = 0L; return false }
        if (impactAt == 0L || prompt.value != null) return false
        if (kotlin.math.abs(g - 1.0) < 0.25) { if (stillSince == 0L) stillSince = now }
        else stillSince = 0L
        if (now - impactAt > 60_000) { impactAt = 0L; return false }   // il s'est relevé
        if (stillSince != 0L && now - stillSince > 20_000) { impactAt = 0L; return start("Chute détectée", now) }
        return false
    }

    /** Position : 30 min sans bouger de plus de 40 m pendant une rando = demande. */
    fun onLocation(lat: Double, lon: Double, now: Long = System.currentTimeMillis()): Boolean {
        val lm = lastMove
        if (lm == null || Geo.dist(lm.first, lm.second, lat, lon) > 40) { lastMove = lat to lon; lastMoveAt = now; return false }
        if (prompt.value == null && now - lastMoveAt > IMMOBILE_MS && now - lastPromptEnd > IMMOBILE_MS) {
            lastMoveAt = now
            return start("Immobile depuis 30 min", now)
        }
        return false
    }

    private fun start(reason: String, now: Long): Boolean {
        if (prompt.value != null) return false
        prompt.value = Prompt(reason, now)
        return true
    }

    /** « Je vais bien » : annule (et prévient les proches si l'alerte était partie). */
    fun dismiss(ctx: Context) {
        val p = prompt.value ?: return
        prompt.value = null; lastPromptEnd = System.currentTimeMillis()
        lastMove = null
        if (p.sent) send(ctx, PATH_ALERT_CANCEL, JSONObject().toString())
    }

    /** Appelé régulièrement : à la fin du compte à rebours, envoie l'alerte au téléphone. */
    fun tick(ctx: Context, now: Long = System.currentTimeMillis()) {
        val p = prompt.value ?: return
        if (p.sent || now - p.since < COUNTDOWN_MS) return
        val f = Nav.fix.value
        val o = JSONObject().apply {
            put("reason", p.reason); put("t", now); put("name", LiveSync.hikeName)
            f?.let { put("lat", it.lat); put("lon", it.lon); put("acc", it.accuracy) }
        }
        prompt.value = p.copy(sent = true)
        Wearable.getNodeClient(ctx.applicationContext).connectedNodes.addOnSuccessListener { nodes ->
            if (nodes.isEmpty()) prompt.value = prompt.value?.copy(noPhone = true)
            nodes.forEach { Wearable.getMessageClient(ctx.applicationContext).sendMessage(it.id, PATH_ALERT, o.toString().toByteArray()) }
        }.addOnFailureListener { prompt.value = prompt.value?.copy(noPhone = true) }
    }

    private fun send(ctx: Context, path: String, body: String) {
        Wearable.getNodeClient(ctx.applicationContext).connectedNodes.addOnSuccessListener { nodes ->
            nodes.forEach { Wearable.getMessageClient(ctx.applicationContext).sendMessage(it.id, path, body.toByteArray()) }
        }
    }
}
