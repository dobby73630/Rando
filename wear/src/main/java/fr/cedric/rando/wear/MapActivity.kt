package fr.cedric.rando.wear

import android.Manifest
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.content.Intent
import android.os.Bundle
import android.view.MotionEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.wear.ambient.AmbientLifecycleObserver
import kotlinx.coroutines.launch

/** Écran carte : affichage + suivi. Le GPS tourne dans NavService tant que l'écran est ouvert. */
class MapActivity : ComponentActivity(), SensorEventListener {
    private lateinit var map: TopoMapView
    private var sensors: SensorManager? = null
    private var smoothed: Float? = null
    private var lastBack = 0L
    private var hikeName = "Rando"

    /** Résultat de la recherche : on y va (chemin calculé si réseau, sinon ligne droite). */
    private val searchLauncher = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { res ->
        val d = res.data ?: return@registerForActivityResult
        if (res.resultCode != RESULT_OK) return@registerForActivityResult
        val name = d.getStringExtra("name") ?: "Destination"
        val dest = TP(d.getDoubleExtra("lat", 0.0), d.getDoubleExtra("lon", 0.0))
        map.target = Triple(name, dest.lat, dest.lon)
        val f = Nav.fix.value
        if (f == null) { map.say("Position GPS en attente"); return@registerForActivityResult }
        val here = TP(f.lat, f.lon)
        map.say("Calcul vers $name…")
        Thread {
            val path = runCatching { WearRouter.route(here, dest) }.getOrNull()
            runOnUiThread {
                if (path != null) Nav.goTo(path, "Itinéraire vers $name")
                else Nav.goTo(listOf(here, dest), "Pas de chemin connu : direction à vol d'oiseau")
                map.recenter()
            }
        }.start()
    }

    private val ambient = AmbientLifecycleObserver(this, object : AmbientLifecycleObserver.AmbientLifecycleCallback {
        override fun onEnterAmbient(ambientDetails: AmbientLifecycleObserver.AmbientDetails) { map.ambient = true }
        override fun onExitAmbient() { map.ambient = false }
        override fun onUpdateAmbient() { map.invalidate() }
    })

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra("pack") ?: Nav.packId
        // rando libre (découverte) : pas d'itinéraire, avec ou sans fond de carte
        val free = intent.getBooleanExtra("free", false) || id?.startsWith("free-") == true
        val base = id?.let { PackStore.get(this, it) }
        val pack0 = base ?: if (free) Pack(
            id = "free", name = "Rando libre", created = System.currentTimeMillis(), layers = emptyList(),
            bbox = null, route = emptyList(), distance = 0.0, ascent = 0.0, dir = filesDir,
        ) else null
        if (pack0 == null) {
            Toast.makeText(this, "Itinéraire introuvable", Toast.LENGTH_SHORT).show()
            finish(); return
        }
        // itinéraire synchronisé ou rando libre : points d'intérêt et chemins hors ligne des cartes de la zone
        val pack = runCatching { CourseStore.enrich(this, pack0) }.getOrDefault(pack0)
        lifecycle.addObserver(ambient)
        hikeName = if (free) "Découverte" + (base?.let { " · ${it.name}" } ?: "") else pack.name
        LiveSync.hikeName = hikeName
        if (free) { if (Nav.packId?.startsWith("free-") != true) Nav.setRoute("free-" + System.currentTimeMillis(), emptyList()) }
        else Nav.setRoute(pack.id, pack.route)

        UiTest.prompt(intent)
        WearRouter.ctx = applicationContext
        OfflineRouter.file = pack.graphFile
        map = TopoMapView(this)
        map.setPack(pack)
        map.onQuit = {
            // résumé de la sortie (les stats sont encore là : elles sont remises à zéro à la fermeture)
            val st = Nav.stats.value
            if (st.walked >= 150) startActivity(Intent(this, SummaryActivity::class.java)
                .putExtra("name", hikeName).putExtra("walked", st.walked).putExtra("elapsed", st.elapsedMs).putExtra("moving", st.movingMs)
                .putExtra("up", st.ascent).putExtra("down", st.descent).putExtra("kcal", st.kcal.toInt())
                .putExtra("avgBpm", st.avgBpm).putExtra("maxBpm", st.maxBpm).putExtra("marks", synchronized(Marks.list) { Marks.list.size }))
            finish()
        }
        map.onPlanned = { pts ->
            val np = PackStore.savePlanned(this, pack, pts)
            if (np.graphFile != null) OfflineRouter.file = np.graphFile
            intent.putExtra("pack", np.id)
            Nav.setRoute(np.id, np.route)
            hikeName = np.name
            Toast.makeText(this, "Itinéraire enregistré : ${np.name}", Toast.LENGTH_SHORT).show()
        }
        setContentView(map)
        map.requestFocus()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            NavService.start(this)
        } else {
            Toast.makeText(this, "Autorise la position dans l'appli", Toast.LENGTH_LONG).show()
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                Nav.tick.collect { map.onFix() }
            }
        }

        // Bouton retour : double appui pour quitter (évite d'arrêter le suivi par erreur)
        // Bouton retour : écran « Terminer la rando ? » (évite d'arrêter le suivi par erreur)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { map.toggleStop() }
        })
        map.onSearch = {
            searchLauncher.launch(Intent(this, SearchActivity::class.java).putExtra("file", pack.searchFile?.path))
        }
        sensors = getSystemService(SensorManager::class.java)
    }

    override fun onResume() {
        super.onResume()
        sensors?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)?.let {
            sensors?.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
    }

    override fun onPause() {
        sensors?.unregisterListener(this)
        super.onPause()
    }

    private val rot = FloatArray(9)
    private val ori = FloatArray(3)
    private var lastCompassDraw = 0L

    override fun onSensorChanged(e: SensorEvent) {
        SensorManager.getRotationMatrixFromVector(rot, e.values)
        SensorManager.getOrientation(rot, ori)
        var az = Math.toDegrees(ori[0].toDouble()).toFloat()
        if (az < 0) az += 360f
        val prev = smoothed
        smoothed = if (prev == null) az else {
            var d = az - prev
            if (d > 180) d -= 360f; if (d < -180) d += 360f
            (prev + d * 0.2f + 360f) % 360f
        }
        val now = System.currentTimeMillis()
        if (now - lastCompassDraw > 150) { lastCompassDraw = now; map.setCompass(smoothed) }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onGenericMotionEvent(event: MotionEvent): Boolean =
        map.onGenericMotionEvent(event) || super.onGenericMotionEvent(event)

    override fun onDestroy() {
        if (::map.isInitialized) {
            map.release()
            if (isFinishing) {
                val saved = runCatching { HikeStore.saveCurrent(this, hikeName) }.getOrNull()
                if (saved != null) {
                    Toast.makeText(this, "Rando enregistrée (${Geo.fmtKm(Nav.stats.value.walked)})", Toast.LENGTH_SHORT).show()
                    HikeStore.push(this)
                }
                LiveSync.sendEnd(this)
                NavService.stop(this); Nav.clear()
                // les itinéraires recalculés pendant la rando ne servent plus : ils n'encombrent pas la liste
                runCatching { PackStore.all(this).filter { it.id.startsWith("c_live-") }.forEach { PackStore.delete(this, it.id) } }
            }
        }
        super.onDestroy()
    }
}
