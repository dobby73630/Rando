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
)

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

    fun say(text: String) { message.value = text to System.currentTimeMillis() }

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
                samples.add(HikeSample(f.time, f.lat, f.lon, alt, hr))
            }
        }
    }

    fun resetStats() {
        synchronized(samples) { samples.clear() }
        stats.value = Stats(start = System.currentTimeMillis())
        lastStatFix = null; altRef = Double.NaN; baroOffset = Double.NaN; hrSum = 0; hrCount = 0
    }

    fun onHeartRate(bpm: Int) {
        hrSum += bpm; hrCount++
        val s = stats.value
        stats.value = s.copy(bpm = bpm, avgBpm = (hrSum / hrCount).toInt(), maxBpm = maxOf(s.maxBpm, bpm), bpmTime = System.currentTimeMillis())
    }

    fun onPressure(hPa: Float) {
        baroAlt = android.hardware.SensorManager.getAltitude(android.hardware.SensorManager.PRESSURE_STANDARD_ATMOSPHERE, hPa).toDouble()
        val off = baroOffset
        if (!off.isNaN()) updateAltitude(baroAlt + off)
    }

    /** Altitude de référence au point où l'on est : celle du tracé (fiable) si on est dessus. */
    private fun referenceAltitude(f: NavFix, p: Progress?): Double? {
        val r = route.value
        if (r != null && p != null && p.offRoute < 30) {
            val a = r.pts[p.index].ele; val b = r.pts[p.index + 1].ele
            if (!a.isNaN() && !b.isNaN()) return a + (b - a) * p.t
        }
        return if (f.altitude != null && f.accuracy < 15) f.altitude else null
    }

    private fun updateAltitude(alt: Double) {
        val s = stats.value
        var up = s.ascent; var down = s.descent
        if (altRef.isNaN()) altRef = alt
        else if (alt - altRef >= 3) { up += alt - altRef; altRef = alt }
        else if (altRef - alt >= 3) { down += altRef - alt; altRef = alt }
        stats.value = s.copy(altitude = alt, ascent = up, descent = down)
    }

    private fun updateStats(f: NavFix, p: Progress?) {
        // altitude : baromètre recalé en douceur, sinon GPS
        val ref = referenceAltitude(f, p)
        if (!baroAlt.isNaN()) {
            if (ref != null) baroOffset = if (baroOffset.isNaN()) ref - baroAlt else baroOffset + (ref - baroAlt - baroOffset) * 0.05
            if (!baroOffset.isNaN()) updateAltitude(baroAlt + baroOffset)
        } else if (f.altitude != null) updateAltitude(ref ?: f.altitude)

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
            if (l.hasAltitude()) l.altitude else null, l.time,
        )
        fix.value = f
        if (l.accuracy < 40 && !returning) synchronized(breadcrumb) {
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
        }
        updateStats(f, progress.value)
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
        )
    }

    enum class Alert { OFF_ROUTE, BACK_ON, ARRIVED, LEG }
}

/** Service GPS au premier plan : continue de suivre (et de vibrer) écran éteint. */
class NavService : Service(), LocationListener, android.hardware.SensorEventListener {
    private var sensors: android.hardware.SensorManager? = null

    override fun onCreate() {
        super.onCreate()
        Nav.resetStats()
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
    }

    override fun onSensorChanged(e: android.hardware.SensorEvent) {
        when (e.sensor.type) {
            android.hardware.Sensor.TYPE_HEART_RATE -> {
                val v = e.values.firstOrNull()?.toInt() ?: return
                if (v in 30..230 && e.accuracy != android.hardware.SensorManager.SENSOR_STATUS_UNRELIABLE &&
                    e.accuracy != android.hardware.SensorManager.SENSOR_STATUS_NO_CONTACT) Nav.onHeartRate(v)
            }
            android.hardware.Sensor.TYPE_PRESSURE -> e.values.firstOrNull()?.let { Nav.onPressure(it) }
        }
    }

    override fun onAccuracyChanged(sensor: android.hardware.Sensor?, accuracy: Int) {}

    private lateinit var lm: LocationManager

    override fun onBind(intent: Intent?): IBinder? = null

    @SuppressLint("MissingPermission")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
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
            val req = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1000L)
                .setMinUpdateIntervalMillis(1000L)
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
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper())
            lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)?.let {
                if (System.currentTimeMillis() - it.time < 120_000) onLocationChanged(it)
            }
        }
    }

    private val rerouteExec = java.util.concurrent.Executors.newSingleThreadExecutor()

    override fun onLocationChanged(location: Location) {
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
                        else Nav.say("Pas de réseau : rejoins le tracé")
                    }
                }
            }
        }
        when (Nav.onLocation(location)) {
            Nav.Alert.OFF_ROUTE -> vibrate(longArrayOf(0, 400, 150, 400, 150, 400))
            Nav.Alert.BACK_ON -> vibrate(longArrayOf(0, 120, 100, 120))
            Nav.Alert.ARRIVED -> vibrate(longArrayOf(0, 600, 200, 600))
            Nav.Alert.LEG -> vibrate(longArrayOf(0, 250, 120, 250, 120, 250))
            null -> {}
        }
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
        super.onDestroy()
    }

    companion object {
        const val CH = "nav"
        const val NOTIF_ID = 42

        fun start(ctx: Context) = ContextCompat.startForegroundService(ctx, Intent(ctx, NavService::class.java))
        fun stop(ctx: Context) = ctx.stopService(Intent(ctx, NavService::class.java))
    }
}
