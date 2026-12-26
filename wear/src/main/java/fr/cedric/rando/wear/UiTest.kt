package fr.cedric.rando.wear

import android.content.Context
import android.content.Intent
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.cos
import kotlin.math.sin

/**
 * Données de démonstration pour les captures d'écran automatiques.
 * Ne fait rien sur une vraie montre : uniquement dans l'émulateur.
 */
object UiTest {
    val emulator: Boolean get() = Build.FINGERPRINT.contains("generic") || Build.HARDWARE.contains("ranchu") || Build.PRODUCT.contains("sdk")

    fun course(ctx: Context, i: Intent?) {
        if (!emulator) return
        when (val t = i?.getStringExtra("uitest")) {
            "prompt", "prompt-sent", "map" -> { ctx.startActivity(Intent(ctx, MapActivity::class.java).putExtra("pack", "c_demo").putExtra("uitest", t)); return }
            "summary" -> {
                ctx.startActivity(Intent(ctx, SummaryActivity::class.java).putExtra("name", "Boucle du Revard").putExtra("walked", 9120.0)
                    .putExtra("elapsed", 11_400_000L).putExtra("moving", 9_900_000L).putExtra("up", 612.0).putExtra("down", 605.0)
                    .putExtra("kcal", 820).putExtra("avgBpm", 118).putExtra("maxBpm", 162).putExtra("marks", 2))
                return
            }
            "course" -> {}
            else -> return
        }
        // boucle de 9 km autour du Mont Revard, avec une montée et un repère
        val pts = JSONArray()
        val n = 300
        for (k in 0..n) {
            val a = 2 * Math.PI * k / n
            val lat = 45.66 + 0.012 * sin(a); val lon = 6.03 + 0.018 * cos(a)
            val ele = 1200 + 350 * sin(a / 2).let { it * it }
            pts.put(JSONArray().apply { put(lat); put(lon); put(ele) })
        }
        val markers = JSONArray().apply {
            put(JSONArray().apply { put(45.672); put(6.03); put("source"); put("Source du Revard") })
            put(JSONArray().apply { put(45.66); put(6.012); put("refuge"); put("Refuge") })
        }
        CourseStore.save(ctx, "demo", JSONObject().apply { put("name", "Boucle du Revard"); put("pts", pts); put("markers", markers) }.toString())
        // deux randos terminées : une reçue par le téléphone, une en attente
        val now = System.currentTimeMillis()
        listOf(Triple("h1", "Boucle depuis Chez Garins", true), Triple("h2", "Découverte · Bauges", false)).forEachIndexed { k, (id, name, sent) ->
            HikeStore.store(ctx, JSONObject().apply {
                put("id", id); put("name", name); put("start", now - (k + 1) * 86_400_000L); put("end", now - (k + 1) * 86_400_000L + 5_400_000L)
                put("walked", 6200.0 + k * 2500); put("movingMs", 4_800_000L); put("ascent", 412.0); put("descent", 405.0)
                put("avgBpm", 108); put("maxBpm", 141); put("kcal", 560); put("marks", JSONArray())
                put("samples", JSONArray().apply { for (j in 0..20) put(JSONArray().apply { put(now - j * 1000L); put(45.66 + j * 0.0005); put(6.03); put(1200); put(100) }) })
            }, sent)
        }
        CourseStore.save(ctx, "demo2", JSONObject().apply {
            put("name", "Tour du lac d'Annecy par le Semnoz et la Tournette, très longue")
            put("pts", JSONArray().apply { for (k in 0..50) put(JSONArray().apply { put(45.85 + k * 0.002); put(6.15); put(500 + k * 20) }) })
        }.toString())
    }

    /** Fait apparaître la demande « Tout va bien ? » (MapActivity). */
    fun prompt(i: Intent?) {
        if (!emulator) return
        val t = i?.getStringExtra("uitest") ?: return
        // après le démarrage du suivi (qui remet la surveillance à zéro)
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            when (t) {
                "prompt" -> SafetyMonitor.prompt.value = SafetyMonitor.Prompt("Chute détectée", System.currentTimeMillis())
                "prompt-sent" -> SafetyMonitor.prompt.value = SafetyMonitor.Prompt("Immobile depuis 30 min", System.currentTimeMillis() - 70_000, sent = true)
            }
        }, 4000)
    }
}
