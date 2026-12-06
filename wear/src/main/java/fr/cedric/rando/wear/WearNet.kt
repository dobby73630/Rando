package fr.cedric.rando.wear

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Calcul d'itinéraire sur les sentiers (BRouter). Passe par la connexion du téléphone. */
object WearRouter {
    private fun get(url: String): ByteArray? {
        val c = URL(url).openConnection() as HttpURLConnection
        return try {
            c.connectTimeout = 15000; c.readTimeout = 25000
            c.setRequestProperty("User-Agent", "CarteRando/0.4 (montre; fr.cedric.rando)")
            if (c.responseCode != 200) null
            else c.inputStream.use { ins -> ByteArrayOutputStream().also { ins.copyTo(it) }.toByteArray() }
        } catch (e: Exception) { null } finally { c.disconnect() }
    }

    /** Contexte de l'appli, pour savoir s'il y a du réseau. */
    var ctx: android.content.Context? = null

    private fun online(): Boolean {
        val c = ctx ?: return true
        val cm = c.getSystemService(android.net.ConnectivityManager::class.java) ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /** Chemin sur les sentiers : en ligne (BRouter) si réseau, sinon hors ligne sur le réseau de la carte. */
    fun route(a: TP, b: TP): List<TP>? {
        if (online()) routeOnline(a, b)?.let { return it }
        return OfflineRouter.route(a, b)
    }

    private fun routeOnline(a: TP, b: TP): List<TP>? {
        for (p in listOf("hiking-mountain", "shortest")) {
            val lonlats = URLEncoder.encode("${a.lon},${a.lat}|${b.lon},${b.lat}", "UTF-8")
            val bytes = get("https://brouter.de/brouter?lonlats=$lonlats&profile=$p&alternativeidx=0&format=geojson") ?: continue
            val pts = runCatching {
                val coords = JSONObject(String(bytes)).getJSONArray("features")
                    .getJSONObject(0).getJSONObject("geometry").getJSONArray("coordinates")
                (0 until coords.length()).map {
                    val c = coords.getJSONArray(it)
                    TP(c.getDouble(1), c.getDouble(0), if (c.length() > 2) c.getDouble(2) else Double.NaN)
                }
            }.getOrNull()
            if (pts != null && pts.size >= 2) return pts
        }
        return null
    }
}
