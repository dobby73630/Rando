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
    val done: Double,         // mètres parcourus le long du tracé
    val remaining: Double,
    val remainingAscent: Double,
    val offRoute: Double,     // distance au tracé (m)
    val index: Int,           // segment le plus proche
    val isOff: Boolean,
    val arrived: Boolean,
)

/** État de navigation partagé entre le service GPS et l'écran carte. */
object Nav {
    val fix = MutableStateFlow<NavFix?>(null)
    val progress = MutableStateFlow<Progress?>(null)
    val tick = MutableStateFlow(0L)     // change à chaque nouvelle position
    val breadcrumb = ArrayList<TP>()    // trace réellement parcourue

    var packId: String? = null
        private set
    private var lat = DoubleArray(0)
    private var lon = DoubleArray(0)
    private var cum = DoubleArray(0)    // distance cumulée
    private var cumUp = DoubleArray(0)  // D+ cumulé
    private var lastIdx = 0
    private var off = false
    private var lastAlert = 0L
    private var arrivedNotified = false

    const val OFF_ON = 50.0   // hors tracé au-delà de 50 m
    const val OFF_BACK = 30.0 // de retour sous 30 m

    fun setRoute(id: String, pts: List<TP>) {
        if (id == packId) return
        packId = id
        val n = pts.size
        lat = DoubleArray(n) { pts[it].lat }
        lon = DoubleArray(n) { pts[it].lon }
        cum = DoubleArray(n); cumUp = DoubleArray(n)
        var ref = Double.NaN
        for (i in 1 until n) {
            cum[i] = cum[i - 1] + Geo.dist(pts[i - 1], pts[i])
            cumUp[i] = cumUp[i - 1]
            val e = pts[i].ele
            if (!e.isNaN()) {
                if (ref.isNaN()) ref = e
                else if (e - ref >= 4) { cumUp[i] += e - ref; ref = e } else if (ref - e >= 4) ref = e
            }
        }
        lastIdx = 0; off = false; arrivedNotified = false
        progress.value = null
        synchronized(breadcrumb) { breadcrumb.clear() }
    }

    fun clear() {
        packId = null
        lat = DoubleArray(0); lon = DoubleArray(0); cum = DoubleArray(0); cumUp = DoubleArray(0)
        fix.value = null; progress.value = null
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
        if (l.accuracy < 40) synchronized(breadcrumb) {
            val last = breadcrumb.lastOrNull()
            if (last == null || Geo.dist(last.lat, last.lon, f.lat, f.lon) > 8) breadcrumb.add(TP(f.lat, f.lon))
        }
        var alert: Alert? = null
        if (lat.size >= 2) {
            val p = compute(f.lat, f.lon)
            progress.value = p
            val now = System.currentTimeMillis()
            if (p.arrived && !arrivedNotified) { arrivedNotified = true; alert = Alert.ARRIVED }
            else if (p.isOff && (!off || now - lastAlert > 60_000)) { lastAlert = now; alert = Alert.OFF_ROUTE }
            else if (!p.isOff && off) alert = Alert.BACK_ON
            off = p.isOff
        }
        tick.value = tick.value + 1
        return alert
    }

    private fun compute(pLat: Double, pLon: Double): Progress {
        val n = lat.size
        fun search(from: Int, to: Int): Triple<Int, Double, Double> {
            var best = Double.MAX_VALUE; var bi = from; var bt = 0.0
            val kx = 111320.0 * cos(Math.toRadians(pLat)); val ky = 110540.0
            for (i in from until to) {
                val ax = (lon[i] - pLon) * kx; val ay = (lat[i] - pLat) * ky
                val bx = (lon[i + 1] - pLon) * kx; val by = (lat[i + 1] - pLat) * ky
                val dx = bx - ax; val dy = by - ay
                val len2 = dx * dx + dy * dy
                var t = if (len2 > 0) -(ax * dx + ay * dy) / len2 else 0.0
                t = t.coerceIn(0.0, 1.0)
                val cx = ax + t * dx; val cy = ay + t * dy
                val d = sqrt(cx * cx + cy * cy)
                if (d < best) { best = d; bi = i; bt = t }
            }
            return Triple(bi, best, bt)
        }
        // d'abord autour de la dernière position connue (évite de sauter sur un autre passage d'une boucle)
        var r = search((lastIdx - 30).coerceAtLeast(0), (lastIdx + 400).coerceAtMost(n - 1))
        if (r.second > 80) {
            val g = search(0, n - 1)
            if (g.second < r.second - 20) r = g
        }
        val (i, d, t) = r
        lastIdx = i
        val segLen = cum[i + 1] - cum[i]
        val done = cum[i] + t * segLen
        val remaining = (cum[n - 1] - done).coerceAtLeast(0.0)
        val isOff = if (off) d > OFF_BACK else d > OFF_ON
        return Progress(
            done = done, remaining = remaining,
            remainingAscent = (cumUp[n - 1] - cumUp[i]).coerceAtLeast(0.0),
            offRoute = d, index = i, isOff = isOff,
            arrived = remaining < 40 && !isOff && cum[n - 1] > 200,
        )
    }

    enum class Alert { OFF_ROUTE, BACK_ON, ARRIVED }
}

/** Service GPS au premier plan : continue de suivre (et de vibrer) écran éteint. */
class NavService : Service(), LocationListener {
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
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0,
        )

        lm = getSystemService(LocationManager::class.java)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            lm.removeUpdates(this)
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper())
            lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)?.let {
                if (System.currentTimeMillis() - it.time < 120_000) onLocationChanged(it)
            }
        }
        return START_STICKY
    }

    override fun onLocationChanged(location: Location) {
        when (Nav.onLocation(location)) {
            Nav.Alert.OFF_ROUTE -> vibrate(longArrayOf(0, 400, 150, 400, 150, 400))
            Nav.Alert.BACK_ON -> vibrate(longArrayOf(0, 120, 100, 120))
            Nav.Alert.ARRIVED -> vibrate(longArrayOf(0, 600, 200, 600))
            null -> {}
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}

    private fun vibrate(pattern: LongArray) {
        val v: Vibrator = if (Build.VERSION.SDK_INT >= 31) getSystemService(VibratorManager::class.java).defaultVibrator
        else @Suppress("DEPRECATION") getSystemService(Vibrator::class.java)
        v.vibrate(VibrationEffect.createWaveform(pattern, -1))
    }

    override fun onDestroy() {
        if (::lm.isInitialized) lm.removeUpdates(this)
        super.onDestroy()
    }

    companion object {
        const val CH = "nav"
        const val NOTIF_ID = 42

        fun start(ctx: Context) = ContextCompat.startForegroundService(ctx, Intent(ctx, NavService::class.java))
        fun stop(ctx: Context) = ctx.stopService(Intent(ctx, NavService::class.java))
    }
}
