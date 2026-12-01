package fr.cedric.rando

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.osmdroid.tileprovider.tilesource.OnlineTileSourceBase
import org.osmdroid.tileprovider.tilesource.XYTileSource
import org.osmdroid.util.MapTileIndex
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

const val USER_AGENT = "CarteRando/0.1 (appli perso Android; fr.cedric.rando)"

/** Fonds de carte disponibles. */
enum class Layer(val key: String, val label: String, val maxZoom: Int) {
    IGN("ign", "Plan IGN", 18),
    OTM("otm", "OpenTopoMap", 17);

    fun url(z: Int, x: Int, y: Int): String = when (this) {
        IGN -> "https://data.geopf.fr/wmts?SERVICE=WMTS&REQUEST=GetTile&VERSION=1.0.0" +
            "&LAYER=GEOGRAPHICALGRIDSYSTEMS.PLANIGNV2&STYLE=normal&TILEMATRIXSET=PM" +
            "&FORMAT=image/png&TILEMATRIX=$z&TILEROW=$y&TILECOL=$x"
        OTM -> "https://${"abc"[(x + y) % 3]}.tile.opentopomap.org/$z/$x/$y.png"
    }

    /** Source de tuiles pour la carte osmdroid du téléphone. */
    fun osmdroidSource(): OnlineTileSourceBase = when (this) {
        IGN -> object : OnlineTileSourceBase("PlanIGNv2", 0, 18, 256, ".png", arrayOf("https://data.geopf.fr/"), "© IGN") {
            override fun getTileURLString(pMapTileIndex: Long): String = url(
                MapTileIndex.getZoom(pMapTileIndex), MapTileIndex.getX(pMapTileIndex), MapTileIndex.getY(pMapTileIndex)
            )
        }
        OTM -> XYTileSource(
            "OpenTopoMap", 0, 17, 256, ".png",
            arrayOf("https://a.tile.opentopomap.org/", "https://b.tile.opentopomap.org/", "https://c.tile.opentopomap.org/"),
            "© OpenTopoMap (CC-BY-SA) © OpenStreetMap"
        )
    }

    companion object {
        fun of(key: String) = entries.firstOrNull { it.key == key } ?: IGN
    }
}

object Http {
    init {
        // connexions réutilisées (keep-alive) : évite une poignée de main TLS par tuile
        System.setProperty("http.keepAlive", "true")
        System.setProperty("http.maxConnections", "16")
    }

    /** Tuile : octets, tableau vide si elle n'existe pas (404, hors couverture), null si erreur réseau. */
    fun getTile(url: String): ByteArray? {
        val c = URL(url).openConnection() as HttpURLConnection
        return try {
            c.connectTimeout = 15000; c.readTimeout = 20000
            c.setRequestProperty("User-Agent", USER_AGENT)
            val code = c.responseCode
            if (code != 200) {
                runCatching { c.errorStream?.use { it.readBytes() } }
                return if (code == 404 || code == 400 || code == 204) ByteArray(0) else null
            }
            c.inputStream.use { it.readBytes() }
        } catch (e: Exception) {
            c.disconnect()
            null
        }
    }

    /** GET binaire ; null si 404 / erreur. */
    fun getBytes(url: String, timeoutMs: Int = 15000): ByteArray? {
        val c = URL(url).openConnection() as HttpURLConnection
        return try {
            c.connectTimeout = timeoutMs; c.readTimeout = timeoutMs
            c.setRequestProperty("User-Agent", USER_AGENT)
            if (c.responseCode != 200) {
                // on vide la réponse d'erreur pour que la connexion reste réutilisable
                runCatching { c.errorStream?.use { it.readBytes() } }
                return null
            }
            c.inputStream.use { ins ->
                val bos = ByteArrayOutputStream(32 * 1024)
                ins.copyTo(bos)
                bos.toByteArray()
            }
        } catch (e: Exception) {
            c.disconnect()
            null
        }
    }
}

/** Calcul d'itinéraire sur les sentiers via le serveur public BRouter (gratuit, sans clé). */
object Router {
    suspend fun route(a: TP, b: TP, profile: String = "hiking-mountain"): List<TP> = withContext(Dispatchers.IO) {
        for (p in listOf(profile, "shortest")) {
            val lonlats = URLEncoder.encode("${a.lon},${a.lat}|${b.lon},${b.lat}", "UTF-8")
            val url = "https://brouter.de/brouter?lonlats=$lonlats&profile=$p&alternativeidx=0&format=geojson"
            val bytes = Http.getBytes(url, 25000) ?: continue
            val pts = runCatching {
                val coords = JSONObject(String(bytes)).getJSONArray("features")
                    .getJSONObject(0).getJSONObject("geometry").getJSONArray("coordinates")
                (0 until coords.length()).map {
                    val c = coords.getJSONArray(it)
                    TP(c.getDouble(1), c.getDouble(0), if (c.length() > 2) c.getDouble(2) else Double.NaN)
                }
            }.getOrNull()
            if (pts != null && pts.size >= 2) return@withContext pts
        }
        throw IllegalStateException("Pas de chemin trouvé (ou pas de réseau)")
    }
}
