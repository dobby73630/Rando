package fr.cedric.rando.wear

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Looper
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority

/**
 * Préchauffage du GPS dès l'ouverture de l'appli (liste des cartes) : le temps de choisir
 * sa carte, la position est souvent déjà trouvée. Utilise la 4G de la montre si elle en a.
 */
object GpsWarmup {
    private var cb: LocationCallback? = null

    @SuppressLint("MissingPermission")
    fun start(ctx: Context) {
        if (cb != null) return
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        val client = LocationServices.getFusedLocationProviderClient(ctx)
        val c = object : LocationCallback() {
            override fun onLocationResult(r: LocationResult) {
                val l = r.lastLocation ?: return
                // seulement si aucun suivi n'est en cours (sinon c'est le service qui gère)
                if (Nav.packId == null) Nav.fix.value = NavFix(
                    l.latitude, l.longitude, l.accuracy, null, if (l.hasAltitude()) l.altitude else null, l.time,
                )
            }
        }
        cb = c
        runCatching {
            client.requestLocationUpdates(
                LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 2000L).build(), c, Looper.getMainLooper(),
            )
        }
    }

    fun stop(ctx: Context) {
        val c = cb ?: return
        runCatching { LocationServices.getFusedLocationProviderClient(ctx).removeLocationUpdates(c) }
        cb = null
    }
}
