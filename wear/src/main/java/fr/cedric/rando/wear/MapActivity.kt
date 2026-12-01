package fr.cedric.rando.wear

import android.Manifest
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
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

    private val ambient = AmbientLifecycleObserver(this, object : AmbientLifecycleObserver.AmbientLifecycleCallback {
        override fun onEnterAmbient(ambientDetails: AmbientLifecycleObserver.AmbientDetails) { map.ambient = true }
        override fun onExitAmbient() { map.ambient = false }
        override fun onUpdateAmbient() { map.invalidate() }
    })

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra("pack") ?: Nav.packId
        val pack = id?.let { PackStore.get(this, it) }
        if (pack == null) {
            Toast.makeText(this, "Carte introuvable", Toast.LENGTH_SHORT).show()
            finish(); return
        }
        lifecycle.addObserver(ambient)
        Nav.setRoute(pack.id, pack.route)

        map = TopoMapView(this)
        map.setPack(pack)
        map.onQuit = { finish() }
        map.onPlanned = { pts ->
            val np = PackStore.savePlanned(this, pack, pts)
            intent.putExtra("pack", np.id)
            Nav.setRoute(np.id, np.route)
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
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val now = System.currentTimeMillis()
                if (now - lastBack < 2000) finish()
                else { lastBack = now; Toast.makeText(this@MapActivity, "Encore une fois pour quitter", Toast.LENGTH_SHORT).show() }
            }
        })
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
                val name = Nav.packId?.let { PackStore.get(this, it)?.name } ?: "Rando"
                val saved = runCatching { HikeStore.saveCurrent(this, name) }.getOrNull()
                if (saved != null) {
                    Toast.makeText(this, "Rando enregistrée (${Geo.fmtKm(Nav.stats.value.walked)})", Toast.LENGTH_SHORT).show()
                    HikeStore.push(this)
                }
                NavService.stop(this); Nav.clear()
            }
        }
        super.onDestroy()
    }
}
