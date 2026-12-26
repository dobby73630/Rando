package fr.cedric.rando.wear

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.wear.ongoing.OngoingActivity
import androidx.wear.ongoing.Status
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.math.cos
import kotlin.math.sqrt

/** Position actuelle + avancement sur le tracé. */
data class NavFix(
    val lat: Double,
    val lon: Double,
    val accuracy: Float,
    val bearing: Float?,      // cap GPS si on avance, sinon null
    val altitude: Double?,
    val time: Long,
)

data class Progress(
    val done: Double,         // mètres parcourus le long du tracé actif
    val legRemaining: Double, // reste jusqu'à la fin de l'étape en cours (aller OU retour)
    val legUp: Double,        // D+ restant sur l'étape
    val legDown: Double,      // D- restant sur l'étape
    val totalRemaining: Double,
    val leg: Int,
    val offRoute: Double,     // distance au tracé (m)
    val index: Int,           // tronçon le plus proche
    val t: Double,            // position dans ce tronçon (0..1)
    val isOff: Boolean,
    val arrived: Boolean,
    val nextTurn: Turn? = null,
    val nextTurnDist: Double = 0.0,
)

/** Changement de direction sur le tracé (angle > 0 : à droite). Lacets regroupés. */
class Turn(val idx: Int, val angle: Double, val zigzag: Boolean = false, val span: Double = 0.0) {
    val arrow: String get() = when {
        zigzag -> "〰"
        angle > 150 -> "↷"; angle < -150 -> "↶"
        angle > 0 -> "↱"; else -> "↰"
    }

    fun words(): String {
        val side = if (angle > 0) "à droite" else "à gauche"
        return when {
            zigzag -> "lacets sur ${((span + 5) / 10).toInt() * 10} mètres"
            kotlin.math.abs(angle) > 150 -> "faites demi-tour $side"
            kotlin.math.abs(angle) > 100 -> "virage serré $side"
            kotlin.math.abs(angle) < 65 -> "légèrement $side"
            else -> "tournez $side"
        }
    }
}

/** Profil pour l'estimation des calories (réglé dans l'appli téléphone). */
data class Profile(val weight: Double = 75.0, val height: Double = 175.0, val age: Int = 40, val male: Boolean = true, val pack: Double = 5.0) {
    /** Métabolisme de base (Mifflin-St Jeor), kcal/jour. */
    fun bmr() = 10 * weight + 6.25 * height - 5 * age + if (male) 5 else -161
    /** Dépense brute d'après le pouls (Keytel 2005), kcal/min. */
    fun keytel(hr: Int) = if (male) (-55.0969 + 0.6309 * hr + 0.1988 * weight + 0.2017 * age) / 4.184
        else (-20.4022 + 0.4472 * hr - 0.1263 * weight + 0.074 * age) / 4.184

    companion object {
        fun load(ctx: android.content.Context): Profile {
            val p = ctx.getSharedPreferences("profile", android.content.Context.MODE_PRIVATE)
            return Profile(
                p.getFloat("w", 75f).toDouble(), p.getFloat("h", 175f).toDouble(), p.getInt("a", 40),
                p.getBoolean("m", true), p.getFloat("pack", 5f).toDouble(),
            )
        }

        fun save(ctx: android.content.Context, json: String) {
            val o = org.json.JSONObject(json)
            ctx.getSharedPreferences("profile", android.content.Context.MODE_PRIVATE).edit()
                .putFloat("w", o.optDouble("w", 75.0).toFloat()).putFloat("h", o.optDouble("h", 175.0).toFloat())
                .putInt("a", o.optInt("a", 40)).putBoolean("m", o.optBoolean("m", true))
                .putFloat("pack", o.optDouble("pack", 5.0).toFloat()).apply()
        }
    }
}

data class Stats(
    val start: Long = System.currentTimeMillis(),
    val movingMs: Long = 0,
    val walked: Double = 0.0,
    val ascent: Double = 0.0,
    val descent: Double = 0.0,
    val altitude: Double? = null,
    val speed: Double = 0.0,       // m/s
    val bpm: Int = 0,
    val avgBpm: Int = 0,
    val maxBpm: Int = 0,
    val bpmTime: Long = 0,
    val kcal: Double = 0.0,        // calories actives
) {
    val elapsedMs get() = System.currentTimeMillis() - start
    /** Vitesse moyenne en mouvement (m/s). */
    val avgSpeed get() = if (movingMs > 60_000) walked / (movingMs / 1000.0) else 0.0
    val bpmFresh get() = bpm > 0 && System.currentTimeMillis() - bpmTime < 15_000
}

/** Tracé suivi, avec tout ce qu'il faut pré-calculé (distances, D+/D-, pentes, étapes). */
class ActiveRoute(val pts: List<TP>, val isReturn: Boolean = false) {
    val n = pts.size
    val lat = DoubleArray(n) { pts[it].lat }
    val lon = DoubleArray(n) { pts[it].lon }
    val cum = DoubleArray(n)
    val cumUp = DoubleArray(n)
    val cumDown = DoubleArray(n)
    val up: BooleanArray = Geo.slopeUp(pts)
    /** Index de fin de chaque étape. Aller-retour détecté → 2 étapes, sinon 1. */
    val legEnds: IntArray

    init {
        var ref = Double.NaN
        for (i in 1 until n) {
            cum[i] = cum[i - 1] + Geo.dist(pts[i - 1], pts[i])
            cumUp[i] = cumUp[i - 1]; cumDown[i] = cumDown[i - 1]
            val e = pts[i].ele
            if (!e.isNaN()) {
                if (ref.isNaN()) ref = e
                else if (e - ref >= 4) { cumUp[i] += e - ref; ref = e }
                else if (ref - e >= 4) { cumDown[i] += ref - e; ref = e }
            }
        }
        legEnds = detectOutAndBack()?.let { intArrayOf(it, n - 1) } ?: intArrayOf(maxOf(n - 1, 0))
    }

    /** Montées du tracé (« ClimbPro »). */
    val climbProfile: ClimbProfile by lazy { Climbs.detect(cum, DoubleArray(n) { pts[it].ele }) }
    val climbs: List<Climb> get() = climbProfile.climbs

    /** Changements de direction : cap 20 m avant / 20 m après, > 50° ; les lacets sont regroupés. */
    val turns: List<Turn> by lazy {
        if (n < 3) return@lazy emptyList()
        val cand = ArrayList<Pair<Int, Double>>()
        var a = 0; var b = 1
        for (i in 1 until n - 1) {
            while (a + 1 < i && cum[i] - cum[a + 1] >= 20) a++
            if (b <= i) b = i + 1
            while (b < n - 1 && cum[b] - cum[i] < 20) b++
            if (cum[i] - cum[a] < 15 || cum[b] - cum[i] < 15) continue
            val b1 = Geo.bearing(lat[a], lon[a], lat[i], lon[i])
            val b2 = Geo.bearing(lat[i], lon[i], lat[b], lon[b])
            var d = b2 - b1
            while (d > 180) d -= 360
            while (d < -180) d += 360
            if (kotlin.math.abs(d) >= 50) cand.add(i to d)
        }
        // un seul virage par zone de 25 m (le plus marqué)
        val single = ArrayList<Pair<Int, Double>>()
        for (c in cand) {
            val last = single.lastOrNull()
            if (last != null && cum[c.first] - cum[last.first] < 25) {
                if (kotlin.math.abs(c.second) > kotlin.math.abs(last.second)) single[single.lastIndex] = c
            } else single.add(c)
        }
        // lacets : 3 virages ou plus espacés de moins de 70 m
        val out = ArrayList<Turn>()
        var k = 0
        while (k < single.size) {
            var e = k
            while (e + 1 < single.size && cum[single[e + 1].first] - cum[single[e].first] < 70) e++
            if (e - k >= 2) out.add(Turn(single[k].first, 0.0, zigzag = true, span = cum[single[e].first] - cum[single[k].first]))
            else for (j in k..e) out.add(Turn(single[j].first, single[j].second))
            k = e + 1
        }
        out
    }

    val isOutAndBack get() = legEnds.size == 2

    fun legOf(i: Int): Int = legEnds.indexOfFirst { i < it }.let { if (it < 0) legEnds.size - 1 else it }

    /** Demi-tour = point le plus éloigné du départ, si le retour repasse par l'aller. */
    private fun detectOutAndBack(): Int? {
        if (n < 10) return null
        var far = 0; var fd = 0.0
        for (i in 0 until n) { val d = Geo.dist(lat[0], lon[0], lat[i], lon[i]); if (d > fd) { fd = d; far = i } }
        if (far < n * 0.2 || far > n * 0.8 || fd < 300) return null
        val stepOut = maxOf(1, far / 600)
        val stepBack = maxOf(1, (n - far) / 80)
        var tested = 0; var matched = 0
        var j = far + stepBack
        while (j < n) {
            tested++
            var i = 0
            while (i <= far) { if (Geo.dist(lat[i], lon[i], lat[j], lon[j]) < 40) { matched++; break }; i += stepOut }
            j += stepBack
        }
        return if (tested > 5 && matched >= tested * 0.7) far else null
    }
}

/** État de navigation partagé entre le service GPS et l'écran carte. */
object Nav {
    /** Altitude GPS ramenée au niveau de la mer (null tant qu'elle n'est pas connue). Fournie par le service. */
    @Volatile var mslAltitude: Double? = null

    val fix = MutableStateFlow<NavFix?>(null)
    val progress = MutableStateFlow<Progress?>(null)
    val route = MutableStateFlow<ActiveRoute?>(null)
    val tick = MutableStateFlow(0L)     // change à chaque nouvelle position
    val breadcrumb = ArrayList<TP>()    // trace réellement parcourue

    var packId: String? = null
        private set
    private var original: ActiveRoute? = null
    private var lastIdx = 0
    private var off = false
    private var lastAlert = 0L
    private var arrivedNotified = false
    private var lastLeg = 0

    const val OFF_ON = 50.0   // hors tracé au-delà de 50 m
    const val OFF_BACK = 30.0 // de retour sous 30 m

    fun setRoute(id: String, pts: List<TP>) {
        if (id == packId) return
        packId = id
        original = if (pts.size >= 2) ActiveRoute(pts) else null
        activate(original)
        synchronized(breadcrumb) { breadcrumb.clear() }
    }

    private fun activate(r: ActiveRoute?, startIdx: Int = 0) {
        route.value = r
        lastIdx = startIdx; off = false; arrivedNotified = false; lastLeg = 0; offSince = 0
        inClimb = -1; warnedDark = false
        progress.value = null
        fix.value?.let { f -> if (r != null) progress.value = compute(r, f.lat, f.lon) }
        tick.value = tick.value + 1
    }

    val returning get() = route.value?.isReturn == true

    // ---------- recalcul automatique quand on quitte le tracé ----------
    var autoReroute = true
    @Volatile var rerouting = false
    private var offSince = 0L
    private var lastReroute = 0L
    /** Message court à afficher sur la carte (texte, heure). */
    val message = MutableStateFlow<Pair<String, Long>?>(null)

    fun say(text: String) {
        message.value = text to System.currentTimeMillis()
        speech.add(text.trimEnd('…', '.'))
    }

    /** Hors tracé depuis 20 s ? Retourne (position, index cible ~300 m plus loin sur le tracé). */
    fun rerouteTarget(): Pair<TP, Int>? {
        if (!autoReroute || rerouting) return null
        val r = route.value ?: return null
        val p = progress.value ?: return null
        val f = fix.value ?: return null
        val now = System.currentTimeMillis()
        if (!p.isOff) { offSince = 0; return null }
        if (offSince == 0L) offSince = now
        if (now - offSince < 20_000 || now - lastReroute < 90_000) return null
        lastReroute = now
        val want = r.cum[p.index] + 300
        var j = p.index + 1
        while (j < r.n - 1 && r.cum[j] < want) j++
        return TP(f.lat, f.lon, f.altitude ?: Double.NaN) to j.coerceAtMost(r.n - 1)
    }

    /** Nouvel itinéraire vers une destination (recherche d'adresse). */
    fun goTo(pts: List<TP>, label: String) {
        val nr = ActiveRoute(pts)
        original = nr
        activate(nr)
        say(label)
    }

    /** Remplace la portion devant nous par le chemin recalculé (on garde ce qui est derrière). */
    fun applyReroute(path: List<TP>, targetIdx: Int) {
        val r = route.value ?: return
        val p = progress.value ?: return
        val prefix = r.pts.subList(0, (p.index + 1).coerceAtMost(r.n))
        val rest = if (targetIdx + 1 < r.n) r.pts.subList(targetIdx + 1, r.n) else emptyList()
        val nr = ActiveRoute(prefix + path + rest, r.isReturn)
        if (!r.isReturn) original = nr
        activate(nr, prefix.size)
        say("Itinéraire recalculé")
    }

    /**
     * Retour au départ : on reprend le tracé à l'envers depuis l'endroit où l'on est
     * (ou la trace réellement parcourue si on n'a pas de tracé). Rappeler pour annuler.
     */
    fun toggleReturn(): Boolean {
        if (returning) { activate(original); return true }
        val f = fix.value ?: return false
        val here = TP(f.lat, f.lon, f.altitude ?: Double.NaN)
        val o = original
        val p = progress.value
        val back: List<TP> = if (o != null && p != null && !p.isOff) {
            listOf(here) + o.pts.subList(0, p.index + 1).reversed()
        } else {
            val crumb = synchronized(breadcrumb) { breadcrumb.toList() }
            if (crumb.size >= 2) listOf(here) + crumb.reversed()
            else if (o != null) listOf(here, o.pts.first())
            else return false
        }
        activate(ActiveRoute(back, isReturn = true))
        return true
    }

    // ---------- statistiques de la sortie ----------
    val stats = MutableStateFlow(Stats())
    private var lastStatFix: NavFix? = null
    private var altRef = Double.NaN
    private var baroAlt = Double.NaN     // altitude barométrique brute (atmosphère standard)
    private var baroOffset = Double.NaN  // correction calée sur le tracé ou le GPS
    private var hrSum = 0L
    private var hrCount = 0

    /** Points enregistrés pour l'historique (Samsung Health). */
    val samples = ArrayList<HikeSample>()

    private fun record(f: NavFix) {
        val alt = stats.value.altitude ?: f.altitude ?: Double.NaN
        val hr = stats.value.let { if (it.bpmFresh) it.bpm else 0 }
        synchronized(samples) {
            val last = samples.lastOrNull()
            if (last == null || f.time - last.t > 15_000 || Geo.dist(last.lat, last.lon, f.lat, f.lon) > 5) {
                samples.add(HikeSample(f.time, f.lat, f.lon, alt, hr, baroAlt))
            }
        }
    }

    // ---------- guidage vocal ----------
    var voiceOn = true
    val speech = ArrayList<String>()
    private var announcedFar = -1
    private var announcedNear = -1
    var turnAlert: Int = 0  // 1 = à droite, -1 = à gauche, 2 = annonce lointaine (vibration)
        private set

    private fun announceTurns(p: Progress) {
        turnAlert = 0
        val t = p.nextTurn ?: return
        if (p.isOff) return
        val d = p.nextTurnDist
        if (d in 30.0..110.0 && announcedFar != t.idx) {
            announcedFar = t.idx
            speech.add("Dans ${((d + 5) / 10).toInt() * 10} mètres, ${t.words()}")
            turnAlert = 2
        } else if (d < 22 && announcedNear != t.idx) {
            announcedNear = t.idx
            speech.add(t.words().replaceFirstChar { it.uppercase() })
            turnAlert = if (t.angle >= 0) 1 else -1
        }
    }

    // ---------- montées (ClimbPro) ----------
    private var inClimb = -1
    var climbAlert = false
        private set

    /** Montée en cours (index) ou -1, et la prochaine montée devant soi. */
    fun climbState(): Pair<Int, Int> {
        val r = route.value ?: return -1 to -1
        val d = progress.value?.done ?: return -1 to (if (r.climbs.isEmpty()) -1 else 0)
        val cur = r.climbs.indexOfFirst { d >= it.startDist - 5 && d < it.endDist }
        val next = r.climbs.indexOfFirst { it.startDist > d }
        return cur to next
    }

    private fun announceClimbs(p: Progress) {
        climbAlert = false
        if (p.isOff) return
        val (cur, _) = climbState()
        val r = route.value ?: return
        if (cur >= 0 && cur != inClimb) {
            val c = r.climbs[cur]
            speech.add(
                "Début de montée ${cur + 1} sur ${r.climbs.size} : ${c.gain.toInt()} mètres de dénivelé sur " +
                    String.format(java.util.Locale.FRANCE, "%.1f", c.length / 1000) + " kilomètre, ${(c.avgGrade * 100).toInt()} pour cent",
            )
            climbAlert = true
        } else if (cur < 0 && inClimb >= 0) {
            speech.add("Fin de la montée")
        }
        inClimb = cur
    }

    // ---------- heure d'arrivée et lumière du jour ----------
    private var warnedDark = false

    /** Coucher du soleil et nuit (ms), à la position actuelle, pour aujourd'hui. */
    fun sun(): Pair<Long, Long>? {
        val f = fix.value ?: return null
        val now = System.currentTimeMillis()
        val set = Sun.set(f.lat, f.lon, now) ?: return null
        val dusk = Sun.set(f.lat, f.lon, now, Sun.CIVIL) ?: return null
        return set to dusk
    }

    /** Ton rythme comparé aux temps « panneaux » (1.0 = pile le temps des panneaux, pauses comprises). */
    fun paceRatio(r: ActiveRoute, p: Progress): Double {
        val doneH = Effort.hours(p.done, r.cumUp[p.index], r.cumDown[p.index])
        val elapsedH = stats.value.elapsedMs / 3600_000.0
        return if (p.done > 800 && elapsedH > 0.25 && doneH > 0.05) (elapsedH / doneH).coerceIn(0.5, 2.5) else 1.0
    }

    /** Heure d'arrivée estimée (fin du tracé), d'après ton rythme réel. */
    fun eta(): Long? {
        val r = route.value ?: return null
        val p = progress.value ?: return null
        val n = r.n
        val h = Effort.hours(p.totalRemaining, r.cumUp[n - 1] - r.cumUp[p.index], r.cumDown[n - 1] - r.cumDown[p.index])
        return System.currentTimeMillis() + (h * paceRatio(r, p) * 3600_000).toLong()
    }

    /** Heure de passage estimée à une distance donnée le long du tracé (page « À venir »). */
    fun etaAt(dist: Double): Long? {
        val r = route.value ?: return null
        val p = progress.value ?: return null
        var j = p.index
        while (j < r.n - 1 && r.cum[j] < dist) j++
        val h = Effort.hours((dist - p.done).coerceAtLeast(0.0), (r.cumUp[j] - r.cumUp[p.index]).coerceAtLeast(0.0), (r.cumDown[j] - r.cumDown[p.index]).coerceAtLeast(0.0))
        return System.currentTimeMillis() + (h * paceRatio(r, p) * 3600_000).toLong()
    }

    /** Dernière heure pour faire demi-tour ici et rentrer au départ avant la nuit. */
    fun turnBackBy(): Long? {
        val r = route.value ?: return null
        val p = progress.value ?: return null
        val (_, dusk) = sun() ?: return null
        if (p.done < 500) return null
        val backH = Effort.hours(p.done, r.cumDown[p.index], r.cumUp[p.index]) * paceRatio(r, p)
        return dusk - (backH * 3600_000).toLong()
    }

    private fun checkDaylight() {
        if (warnedDark) return
        val e = eta() ?: return
        val (set, dusk) = sun() ?: return
        if (stats.value.elapsedMs < 10 * 60_000 || e < set - 10 * 60_000) return
        warnedDark = true
        val tf = java.text.SimpleDateFormat("H 'heures' mm", java.util.Locale.FRANCE)
        val back = turnBackBy()
        speech.add(
            "Attention, arrivée prévue vers ${tf.format(java.util.Date(e))}, la nuit tombe à ${tf.format(java.util.Date(dusk))}" +
                (if (back != null && back > System.currentTimeMillis() && !returning) ". Pour rentrer de jour, fais demi-tour avant ${tf.format(java.util.Date(back))}" else ""),
        )
        message.value = "⚠ Arrivée après la nuit" to System.currentTimeMillis()
        climbAlert = true
    }

    // ---------- calories ----------
    var profile = Profile()
    private var lastCalT = 0L
    private var lastGrade = 0.0
    private var gradeAlt = Double.NaN

    /** Calories actives : d'après le pouls (Keytel) si dispo, sinon vitesse + pente (ACSM). */
    private fun burn(now: Long) {
        if (lastCalT == 0L) { lastCalT = now; return }
        val dtMin = (now - lastCalT).coerceIn(0, 60_000) / 60_000.0
        lastCalT = now
        val st = stats.value
        val pr = profile
        val rest = pr.bmr() / 1440.0
        val gross = if (st.bpmFresh && st.bpm >= 70) pr.keytel(st.bpm)
        else if (st.speed < 0.3) rest
        else {
            val sp = st.speed * 60 // m/min
            val g = lastGrade.coerceIn(-0.25, 0.45)
            val vo2 = (3.5 + 0.1 * sp + 1.8 * sp * maxOf(g, 0.0) - 0.4 * sp * maxOf(-g, 0.0)).coerceAtLeast(3.5)
            vo2 * (pr.weight + pr.pack) / 1000 * 5
        }
        stats.value = st.copy(kcal = st.kcal + (gross - rest).coerceAtLeast(0.0) * dtMin)
    }

    fun resetStats() {
        climbSmooth = Double.NaN; baroAlt = Double.NaN
        lastCalT = 0L; gradeAlt = Double.NaN; lastGrade = 0.0
        announcedFar = -1; announcedNear = -1
        synchronized(samples) { samples.clear() }
        stats.value = Stats(start = System.currentTimeMillis())
        lastStatFix = null; altRef = Double.NaN; baroOffset = Double.NaN; hrSum = 0; hrCount = 0
        calibVals.clear(); calibStart = 0L; calibDone = false
    }

    fun onHeartRate(bpm: Int) {
        hrSum += bpm; hrCount++
        val s = stats.value
        stats.value = s.copy(bpm = bpm, avgBpm = (hrSum / hrCount).toInt(), maxBpm = maxOf(s.maxBpm, bpm), bpmTime = System.currentTimeMillis())
    }

    private var climbSmooth = Double.NaN

    fun onPressure(hPa: Float) {
        val raw = android.hardware.SensorManager.getAltitude(android.hardware.SensorManager.PRESSURE_STANDARD_ATMOSPHERE, hPa).toDouble()
        // lissage du baromètre (bruit de ±1 m à chaque mesure)
        baroAlt = if (baroAlt.isNaN()) raw else baroAlt + (raw - baroAlt) * 0.15
        // D+ / D- comptés sur le baromètre SEUL : les recalages d'altitude ne doivent pas compter
        countClimb(baroAlt, 4.0)
        val off = baroOffset
        if (!off.isNaN()) updateAltitude(baroAlt + off)
    }

    private fun countClimb(alt: Double, h: Double) {
        val s = stats.value
        var up = s.ascent; var down = s.descent
        if (altRef.isNaN()) altRef = alt
        else if (alt - altRef >= h) { up += alt - altRef; altRef = alt }
        else if (altRef - alt >= h) { down += altRef - alt; altRef = alt }
        if (up != s.ascent || down != s.descent) stats.value = s.copy(ascent = up, descent = down)
    }

    /** Altitude du tracé (relief de la carte, fiable) au point où l'on est, si on est dessus. */
    private fun routeAltitude(p: Progress?): Double? {
        val r = route.value
        if (r != null && p != null && p.offRoute < 30) {
            val a = r.pts[p.index].ele; val b = r.pts[p.index + 1].ele
            if (!a.isNaN() && !b.isNaN()) return a + (b - a) * p.t
        }
        return null
    }

    /** Altitude de référence (sans baromètre) : celle du tracé si on est dessus, sinon le GPS. */
    private fun referenceAltitude(f: NavFix, p: Progress?): Double? =
        routeAltitude(p) ?: if (f.altitude != null && f.accuracy < 15) f.altitude else null

    // Calage du baromètre : UNE seule fois en début de rando, puis plus jamais (sinon la courbe fait des
    // « marches » quand on change de référence, par exemple en rejoignant un itinéraire).
    private val calibVals = ArrayList<Double>()
    private var calibStart = 0L
    private var calibDone = false

    private fun calibrate(f: NavFix, p: Progress?) {
        if (calibDone || baroAlt.isNaN()) return
        val onRoute = routeAltitude(p)
        if (onRoute != null) {
            // départ sur l'itinéraire : son altitude vient du relief de la carte, on la prend telle quelle
            baroOffset = onRoute - baroAlt; calibDone = true; return
        }
        val g = f.altitude ?: return
        if (f.accuracy >= 15) return
        if (calibStart == 0L) calibStart = f.time
        calibVals.add(g - baroAlt)
        // médiane : quelques mesures GPS aberrantes ne comptent pas
        baroOffset = calibVals.sorted()[calibVals.size / 2]
        if (calibVals.size >= 15 || (f.time - calibStart > 120_000 && calibVals.size >= 3)) calibDone = true
    }

    /** Altitude affichée (le D+/D- est compté à part). */
    private fun updateAltitude(alt: Double) {
        stats.value = stats.value.copy(altitude = alt)
    }

    private fun updateStats(f: NavFix, p: Progress?) {
        // altitude : baromètre recalé en douceur, sinon GPS
        if (!baroAlt.isNaN()) {
            calibrate(f, p)
            if (!baroOffset.isNaN()) updateAltitude(baroAlt + baroOffset)
        } else if (f.altitude != null) {
            // pas de baromètre : altitude GPS lissée, seuil plus large (le GPS est imprécis en altitude)
            val a = referenceAltitude(f, p) ?: f.altitude
            updateAltitude(a)
            if (f.accuracy < 20) {
                climbSmooth = if (climbSmooth.isNaN()) a else climbSmooth + (a - climbSmooth) * 0.2
                countClimb(climbSmooth, 10.0)
            }
        }

        if (f.accuracy > 30) return
        record(f)
        val last = lastStatFix
        lastStatFix = f
        if (last == null) return
        val d = Geo.dist(last.lat, last.lon, f.lat, f.lon)
        val dt = (f.time - last.time).coerceIn(0, 60_000)
        val s = stats.value
        val v = if (dt > 0) d / (dt / 1000.0) else 0.0
        val moving = v > 0.4 && v < 15
        if (d < 3 && !moving) { lastStatFix = last; return } // immobile : on garde le point de référence
        val altNow = s.altitude
        if (moving && altNow != null) {
            if (!gradeAlt.isNaN()) lastGrade = lastGrade * 0.7 + ((altNow - gradeAlt) / d.coerceAtLeast(1.0)) * 0.3
            gradeAlt = altNow
        }
        stats.value = s.copy(
            walked = s.walked + if (moving) d else 0.0,
            movingMs = s.movingMs + if (moving) dt else 0L,
            speed = if (moving) v else 0.0,
        )
    }

    fun clear() {
        packId = null; original = null
        route.value = null; fix.value = null; progress.value = null
        synchronized(breadcrumb) { breadcrumb.clear() }
    }

    /** Appelé par le service à chaque position. Retourne l'alerte éventuelle à vibrer. */
    fun onLocation(l: Location): Alert? {
        val f = NavFix(
            l.latitude, l.longitude, l.accuracy,
            if (l.hasBearing() && l.hasSpeed() && l.speed > 0.6f) l.bearing else null,
            mslAltitude, l.time,
        )
        fix.value = f
        if (l.accuracy < 40) synchronized(breadcrumb) {
            val last = breadcrumb.lastOrNull()
            if (last == null || Geo.dist(last.lat, last.lon, f.lat, f.lon) > 8) breadcrumb.add(TP(f.lat, f.lon))
        }
        var alert: Alert? = null
        val r = route.value
        if (r != null) {
            val p = compute(r, f.lat, f.lon)
            progress.value = p
            val now = System.currentTimeMillis()
            if (p.arrived && !arrivedNotified) { arrivedNotified = true; alert = Alert.ARRIVED }
            else if (p.isOff && (!off || now - lastAlert > 60_000)) { lastAlert = now; alert = Alert.OFF_ROUTE }
            else if (!p.isOff && off) alert = Alert.BACK_ON
            else if (p.leg != lastLeg) alert = Alert.LEG
            lastLeg = p.leg
            off = p.isOff
            announceTurns(p)
            announceClimbs(p)
            checkDaylight()
            when (alert) {
                Alert.OFF_ROUTE -> speech.add("Attention, vous quittez le tracé")
                Alert.BACK_ON -> speech.add("De retour sur le tracé")
                Alert.ARRIVED -> speech.add(if (returning) "Vous êtes revenu au départ" else "Vous êtes arrivé")
                Alert.LEG -> speech.add("Début du retour")
                null -> {}
            }
        }
        updateStats(f, progress.value)
        burn(System.currentTimeMillis())
        tick.value = tick.value + 1
        return alert
    }

    private fun compute(r: ActiveRoute, pLat: Double, pLon: Double): Progress {
        val n = r.n
        val lat = r.lat; val lon = r.lon; val cum = r.cum
        val kx = 111320.0 * cos(Math.toRadians(pLat)); val ky = 110540.0
        val here = cum[lastIdx.coerceIn(0, n - 1)]
        // score = distance au tracé + pénalité si on « recule » le long du tracé :
        // dans un aller-retour, au demi-tour on bascule bien sur le retour.
        fun search(from: Int, to: Int, penalize: Boolean): DoubleArray {
            var best = Double.MAX_VALUE; var bd = 0.0; var bi = from; var bt = 0.0
            for (i in from until to) {
                val ax = (lon[i] - pLon) * kx; val ay = (lat[i] - pLat) * ky
                val bx = (lon[i + 1] - pLon) * kx; val by = (lat[i + 1] - pLat) * ky
                val dx = bx - ax; val dy = by - ay
                val len2 = dx * dx + dy * dy
                val t = (if (len2 > 0) -(ax * dx + ay * dy) / len2 else 0.0).coerceIn(0.0, 1.0)
                val cx = ax + t * dx; val cy = ay + t * dy
                val d = sqrt(cx * cx + cy * cy)
                val along = cum[i] + t * (cum[i + 1] - cum[i])
                val score = d + if (!penalize) 0.0
                    else if (along < here) (here - along) * 0.5          // reculer
                    else if (along > here + 150) (along - here - 150) * 0.5 // sauter loin devant
                    else 0.0
                if (score < best) { best = score; bd = d; bi = i; bt = t }
            }
            return doubleArrayOf(bi.toDouble(), bd, bt)
        }
        var res = search((lastIdx - 30).coerceAtLeast(0), (lastIdx + 400).coerceAtMost(n - 1), true)
        if (res[1] > 80) {
            val g = search(0, n - 1, false)
            if (g[1] < res[1] - 20) res = g
        }
        val i = res[0].toInt(); val d = res[1]; val t = res[2]
        lastIdx = i
        val done = cum[i] + t * (cum[i + 1] - cum[i])
        val leg = r.legOf(i)
        val end = r.legEnds[leg]
        val isOff = if (off) d > OFF_BACK else d > OFF_ON
        val total = (cum[n - 1] - done).coerceAtLeast(0.0)
        return Progress(
            done = done,
            legRemaining = (cum[end] - done).coerceAtLeast(0.0),
            legUp = (r.cumUp[end] - r.cumUp[i]).coerceAtLeast(0.0),
            legDown = (r.cumDown[end] - r.cumDown[i]).coerceAtLeast(0.0),
            totalRemaining = total,
            leg = leg, offRoute = d, index = i, t = t, isOff = isOff,
            arrived = total < 40 && !isOff && cum[n - 1] > 200,
            nextTurn = r.turns.firstOrNull { cum[it.idx] > done + 3 && it.idx <= end },
            nextTurnDist = r.turns.firstOrNull { cum[it.idx] > done + 3 && it.idx <= end }?.let { cum[it.idx] - done } ?: 0.0,
        )
    }

    enum class Alert { OFF_ROUTE, BACK_ON, ARRIVED, LEG }
}

/** Service GPS au premier plan : continue de suivre (et de vibrer) écran éteint. */
class NavService : Service(), LocationListener, android.hardware.SensorEventListener {
    private var sensors: android.hardware.SensorManager? = null

    override fun onCreate() {
        super.onCreate()
        Nav.profile = Profile.load(this)
        Nav.voiceOn = getSharedPreferences("nav", MODE_PRIVATE).getBoolean("voice", true)
        Nav.resetStats()
        Battery.reset(); Storm.reset(); SafetyMonitor.reset(); Marks.clear()
        tts = android.speech.tts.TextToSpeech(this) { st ->
            if (st == android.speech.tts.TextToSpeech.SUCCESS) {
                tts?.language = java.util.Locale.FRANCE
                ttsReady = true
            }
        }
    }

    private fun startSensors() {
        val sm = getSystemService(android.hardware.SensorManager::class.java) ?: return
        sensors = sm
        sm.unregisterListener(this)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.BODY_SENSORS) == PackageManager.PERMISSION_GRANTED) {
            sm.getDefaultSensor(android.hardware.Sensor.TYPE_HEART_RATE)?.let {
                sm.registerListener(this, it, android.hardware.SensorManager.SENSOR_DELAY_NORMAL)
            }
        }
        sm.getDefaultSensor(android.hardware.Sensor.TYPE_PRESSURE)?.let {
            sm.registerListener(this, it, 1_000_000)
        }
        // détection de chute : 50 Hz, livré par paquets toutes les 2 s (économise la batterie)
        if (SafetyMonitor.enabled(this)) sm.getDefaultSensor(android.hardware.Sensor.TYPE_ACCELEROMETER)?.let {
            sm.registerListener(this, it, 20_000, 2_000_000)
        }
    }

    override fun onSensorChanged(e: android.hardware.SensorEvent) {
        when (e.sensor.type) {
            android.hardware.Sensor.TYPE_HEART_RATE -> {
                val v = e.values.firstOrNull()?.toInt() ?: return
                if (v in 30..230 && e.accuracy != android.hardware.SensorManager.SENSOR_STATUS_UNRELIABLE &&
                    e.accuracy != android.hardware.SensorManager.SENSOR_STATUS_NO_CONTACT) Nav.onHeartRate(v)
            }
            android.hardware.Sensor.TYPE_PRESSURE -> e.values.firstOrNull()?.let {
                Nav.onPressure(it)
                if (Storm.onPressure(it)) {
                    vibrate(longArrayOf(0, 700, 300, 700, 300, 700))
                    val msg = "⛈ Alerte orage : −${Storm.drop3h.toInt()} hPa en 3 h"
                    Nav.message.value = msg to System.currentTimeMillis()
                    Nav.speech.add("Attention, la pression chute rapidement, risque d'orage")
                    flushSpeech()
                }
            }
            android.hardware.Sensor.TYPE_ACCELEROMETER -> if (SafetyMonitor.onAccel(e.values[0], e.values[1], e.values[2])) onPrompt()
        }
    }

    // ---------- alerte chute / immobilité ----------
    private val promptHandler = android.os.Handler(Looper.getMainLooper())
    private val promptLoop = object : Runnable {
        override fun run() {
            val p = SafetyMonitor.prompt.value ?: run { getSystemService(NotificationManager::class.java).cancel(ALERT_ID); return }
            SafetyMonitor.tick(this@NavService)
            if (!p.sent) vibrate(longArrayOf(0, 500, 200, 500))
            promptHandler.postDelayed(this, if (p.sent) 15_000 else 5_000)
        }
    }

    private fun onPrompt() {
        Nav.say("Tout va bien ? Touchez l'écran pour répondre.")
        flushSpeech()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_ALERT, "Alerte chute", NotificationManager.IMPORTANCE_HIGH))
        val open = PendingIntent.getActivity(this, 7,
            Intent(this, MapActivity::class.java).putExtra("pack", Nav.packId).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val ok = PendingIntent.getService(this, 8, Intent(this, NavService::class.java).setAction(ACTION_OK), PendingIntent.FLAG_IMMUTABLE)
        nm.notify(ALERT_ID, NotificationCompat.Builder(this, CH_ALERT)
            .setSmallIcon(R.drawable.ic_nav)
            .setContentTitle("Tout va bien ?")
            .setContentText(SafetyMonitor.prompt.value?.reason ?: "")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setFullScreenIntent(open, true)
            .addAction(0, "Je vais bien", ok)
            .setAutoCancel(true)
            .build())
        promptHandler.removeCallbacks(promptLoop)
        promptHandler.post(promptLoop)
    }

    override fun onAccuracyChanged(sensor: android.hardware.Sensor?, accuracy: Int) {}

    private lateinit var lm: LocationManager

    override fun onBind(intent: Intent?): IBinder? = null

    @SuppressLint("MissingPermission")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_OK) {
            SafetyMonitor.dismiss(this)
            getSystemService(NotificationManager::class.java).cancel(ALERT_ID)
            if (Nav.packId == null) { stopSelf(); return START_NOT_STICKY }
            return START_STICKY
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH, "Navigation", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MapActivity::class.java).putExtra("pack", Nav.packId).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val nb = NotificationCompat.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_nav)
            .setContentTitle("Carte Rando")
            .setContentText("Suivi GPS en cours")
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
            .setContentIntent(open)
        OngoingActivity.Builder(applicationContext, NOTIF_ID, nb)
            .setStaticIcon(R.drawable.ic_nav)
            .setTouchIntent(open)
            .setStatus(Status.Builder().addTemplate("Rando en cours").build())
            .build()
            .apply(applicationContext)
        val notif: Notification = nb.build()
        ServiceCompat.startForeground(
            this, NOTIF_ID, notif,
            fgsTypes(),
        )
        startSensors()
        RandoTile.refresh(this)

        lm = getSystemService(LocationManager::class.java)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            startUpdates()
        }
        return START_STICKY
    }

    private var fused: FusedLocationProviderClient? = null
    private val fusedCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            result.lastLocation?.let { onLocationChanged(it) }
        }
    }

    /**
     * Position « fusionnée » de Google : quand la montre est reliée au téléphone,
     * Wear OS utilise directement la position du téléphone (instantanée) ; sinon
     * le GPS de la montre, aidé par l'AGPS. Repli sur le GPS brut si indisponible.
     */
    @SuppressLint("MissingPermission")
    private fun startUpdates() {
        lm.removeUpdates(this)
        fused?.removeLocationUpdates(fusedCallback)
        try {
            val client = LocationServices.getFusedLocationProviderClient(this)
            fused = client
            // mode GPS choisi sur la montre : précision (1 s) ou autonomie (5 s / 20 s)
            val every = GpsMode.interval(GpsMode.get(this))
            val req = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, every)
                .setMinUpdateIntervalMillis(every)
                .setWaitForAccurateLocation(false)
                .build()
            client.requestLocationUpdates(req, fusedCallback, Looper.getMainLooper())
            // position immédiate si une récente existe (téléphone ou montre)
            client.lastLocation.addOnSuccessListener { l ->
                if (l != null && System.currentTimeMillis() - l.time < 120_000 && Nav.fix.value == null) onLocationChanged(l)
            }
            client.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null).addOnSuccessListener { l ->
                if (l != null && Nav.fix.value == null) onLocationChanged(l)
            }
        } catch (e: Exception) {
            fused = null
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, GpsMode.interval(GpsMode.get(this)), 0f, this, Looper.getMainLooper())
            lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)?.let {
                if (System.currentTimeMillis() - it.time < 120_000) onLocationChanged(it)
            }
        }
    }

    private val rerouteExec = java.util.concurrent.Executors.newSingleThreadExecutor()

    /**
     * Écart entre l'altitude GPS brute (mesurée au-dessus de l'ellipsoïde WGS84) et l'altitude réelle
     * au-dessus du niveau de la mer : environ +50 m en Savoie. Calculé à part (lecture de fichiers),
     * puis réutilisé tant qu'on reste dans le même coin.
     */
    @Volatile private var geoidN = Double.NaN
    @Volatile private var geoidAt: TP? = null
    @Volatile private var geoidBusy = false
    private val geoidExec = java.util.concurrent.Executors.newSingleThreadExecutor()

    private fun seaLevel(l: Location): Double? {
        if (!l.hasAltitude()) return null
        if (Build.VERSION.SDK_INT >= 34 && l.hasMslAltitude()) return l.mslAltitudeMeters
        if (Build.VERSION.SDK_INT < 34) return null   // pas de conversion possible : on n'utilise pas l'altitude GPS
        val at = geoidAt
        if ((at == null || Geo.dist(at.lat, at.lon, l.latitude, l.longitude) > 2000) && !geoidBusy) {
            geoidBusy = true
            val copy = Location(l)
            geoidExec.execute {
                if (Build.VERSION.SDK_INT >= 34) runCatching {
                    android.location.altitude.AltitudeConverter().addMslAltitudeToLocation(applicationContext, copy)
                    if (copy.hasMslAltitude()) { geoidN = copy.altitude - copy.mslAltitudeMeters; geoidAt = TP(copy.latitude, copy.longitude) }
                }
                geoidBusy = false
            }
        }
        val n = geoidN
        return if (n.isNaN()) null else l.altitude - n
    }

    override fun onLocationChanged(location: Location) {
        Nav.mslAltitude = seaLevel(location)
        Nav.rerouteTarget()?.let { (here, j) ->
            val target = Nav.route.value?.pts?.getOrNull(j)
            if (target != null) {
                Nav.rerouting = true
                Nav.say("Recalcul de l'itinéraire…")
                rerouteExec.execute {
                    val path = runCatching { WearRouter.route(here, target) }.getOrNull()
                    android.os.Handler(Looper.getMainLooper()).post {
                        Nav.rerouting = false
                        if (path != null) { Nav.applyReroute(path, j); vibrate(longArrayOf(0, 150, 100, 150)) }
                        else Nav.say("Pas de chemin trouvé : rejoins le tracé")
                        flushSpeech()
                    }
                }
            }
        }
        when (Nav.onLocation(location)) {
            Nav.Alert.OFF_ROUTE -> vibrate(longArrayOf(0, 400, 150, 400, 150, 400))
            Nav.Alert.BACK_ON -> vibrate(longArrayOf(0, 120, 100, 120))
            Nav.Alert.ARRIVED -> vibrate(longArrayOf(0, 600, 200, 600))
            Nav.Alert.LEG -> vibrate(longArrayOf(0, 250, 120, 250, 120, 250))
            null -> if (Nav.climbAlert) vibrate(longArrayOf(0, 200, 100, 200, 100, 500)) else when (Nav.turnAlert) {
                // virage : droite = 3 vibrations courtes, gauche = 2 longues ; annonce lointaine = 1 brève
                1 -> vibrate(longArrayOf(0, 90, 90, 90, 90, 90))
                -1 -> vibrate(longArrayOf(0, 300, 150, 300))
                2 -> vibrate(longArrayOf(0, 60))
                else -> {}
            }
        }
        flushSpeech()
        LiveSync.maybeSend(this)
        // sécurité et autonomie
        Nav.mslAltitude?.let { Storm.onGpsAltitude(it, location.accuracy) }
        val now = System.currentTimeMillis()
        if (now - lastBattery > 60_000) { lastBattery = now; Battery.sample(this) }
        if (SafetyMonitor.enabled(this) && SafetyMonitor.onLocation(location.latitude, location.longitude)) onPrompt()
    }
    private var lastBattery = 0L

    // ---------- voix ----------
    private var tts: android.speech.tts.TextToSpeech? = null
    private var ttsReady = false

    private fun flushSpeech() {
        if (Nav.speech.isEmpty()) return
        val list = Nav.speech.toList(); Nav.speech.clear()
        if (!Nav.voiceOn || !ttsReady) return
        list.forEach { tts?.speak(it, android.speech.tts.TextToSpeech.QUEUE_ADD, null, "rando-" + System.nanoTime()) }
    }

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}

    private fun fgsTypes(): Int {
        if (Build.VERSION.SDK_INT < 29) return 0
        var t = ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        if (Build.VERSION.SDK_INT >= 34 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BODY_SENSORS) == PackageManager.PERMISSION_GRANTED
        ) t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH
        return t
    }

    private fun vibrate(pattern: LongArray) {
        val v: Vibrator = if (Build.VERSION.SDK_INT >= 31) getSystemService(VibratorManager::class.java).defaultVibrator
        else @Suppress("DEPRECATION") getSystemService(Vibrator::class.java)
        v.vibrate(VibrationEffect.createWaveform(pattern, -1))
    }

    override fun onDestroy() {
        if (::lm.isInitialized) lm.removeUpdates(this)
        fused?.removeLocationUpdates(fusedCallback)
        sensors?.unregisterListener(this)
        promptHandler.removeCallbacks(promptLoop)
        getSystemService(NotificationManager::class.java)?.cancel(ALERT_ID)
        SafetyMonitor.reset()
        RandoTile.refresh(this)
        runCatching { tts?.shutdown() }
        super.onDestroy()
    }

    companion object {
        const val CH = "nav"
        const val NOTIF_ID = 42

        const val ACTION_OK = "fr.cedric.rando.SAFETY_OK"
        private const val CH_ALERT = "alert"
        private const val ALERT_ID = 77
        fun start(ctx: Context) = ContextCompat.startForegroundService(ctx, Intent(ctx, NavService::class.java))
        fun stop(ctx: Context) = ctx.stopService(Intent(ctx, NavService::class.java))
    }
}
