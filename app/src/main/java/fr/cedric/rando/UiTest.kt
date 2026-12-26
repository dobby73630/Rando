package fr.cedric.rando

import android.content.Context
import android.content.Intent
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Rando de démonstration pour les captures automatiques — uniquement dans l'émulateur. */
object UiTest {
    private val emulator get() = Build.FINGERPRINT.contains("generic") || Build.HARDWARE.contains("ranchu") || Build.PRODUCT.contains("sdk")

    fun handle(ctx: Context, i: Intent?) {
        if (!emulator) return
        if (i?.getStringExtra("uitest") == "done") {
            // deux itinéraires de démonstration (sans réseau) : l'un à faire, l'autre déjà fait
            val st = RouteStore(ctx)
            fun track(lat: Double, lon: Double) = (0..60).map { k -> TP(lat + 0.012 * sin(2 * PI * k / 60), lon + 0.016 * cos(2 * PI * k / 60), 900.0 + 200 * sin(PI * k / 60)) }
            val todo = Route(id = "demotodo", name = "Tour du Revard par la Croix", importedTrack = track(45.66, 6.03))
            val done = Route(id = "demodone", name = "Boucle de Chez Garins", importedTrack = track(45.62, 6.05))
            st.save(todo); st.save(done)
            RouteDone.mark(ctx, done.id, System.currentTimeMillis() - 86_400_000L)
            return
        }
        if (i?.getStringExtra("uitest") != "hike") return
        // aller-retour sur les Champs-Élysées (avenue rectiligne : le recalage doit coller)
        val a = 48.87380 to 2.29500; val b = 48.86560 to 2.32120
        val rnd = java.util.Random(7)
        val pts = JSONArray()
        val t0 = System.currentTimeMillis() - 3 * 3600_000L
        val n = 1700
        for (k in 0..n) {
            val f = if (k <= n / 2) k / (n / 2.0) else (n - k) / (n / 2.0)
            val lat = a.first + (b.first - a.first) * f + rnd.nextGaussian() * 0.00007
            val lon = a.second + (b.second - a.second) * f + rnd.nextGaussian() * 0.0001
            val ele = 34 + 26 * (1 - f) + rnd.nextGaussian() * 0.8
            val pause = k in 820..880   // pause au bout
            val t = t0 + k * 2000L + (if (k > 880) 120_000L else 0L)
            val hr = (if (pause) 92 else 112 + 22 * sin(k / 140.0 * PI) + rnd.nextGaussian() * 3).toInt()
            pts.put(JSONArray().apply { put(t); put(lat); put(lon); put(Math.round(ele * 10) / 10.0); put(hr) })
        }
        val o = JSONObject().apply {
            put("id", "demo"); put("name", "Champs-Élysées aller-retour"); put("start", t0); put("end", t0 + n * 2000L + 120_000L)
            put("walked", 4300.0); put("movingMs", (n - 60) * 2000L); put("ascent", 27.0); put("descent", 27.0)
            put("avgBpm", 118); put("maxBpm", 139); put("kcal", 310); put("samples", pts)
            put("marks", JSONArray().put(JSONArray().apply { put(t0 + 850 * 2000L); put(48.8656); put(2.3212); put(JSONObject.NULL); put("Concorde") }))
        }
        File(HikeStore.dir(ctx), "demo.json").writeText(o.toString())
        HikeStore.version.value++
    }
}
