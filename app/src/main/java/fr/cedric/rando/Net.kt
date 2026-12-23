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

    /** Dernière erreur HTTP (pour l'afficher). */
    @Volatile var lastError: String? = null

    /** GET binaire ; null si 404 / erreur. */
    fun getBytes(url: String, timeoutMs: Int = 15000): ByteArray? {
        val c = URL(url).openConnection() as HttpURLConnection
        return try {
            c.connectTimeout = timeoutMs; c.readTimeout = timeoutMs
            c.setRequestProperty("User-Agent", USER_AGENT)
            if (c.responseCode != 200) {
                // on vide la réponse d'erreur pour que la connexion reste réutilisable
                val err = runCatching { c.errorStream?.use { String(it.readBytes()) } }.getOrNull()
                lastError = "HTTP ${c.responseCode} " + (err?.take(120) ?: "")
                return null
            }
            c.inputStream.use { ins ->
                val bos = ByteArrayOutputStream(32 * 1024)
                ins.copyTo(bos)
                bos.toByteArray()
            }
        } catch (e: Exception) {
            lastError = e.javaClass.simpleName + " " + (e.message ?: "")
            c.disconnect()
            null
        }
    }
}

class RouteResult(val points: List<TP>, val info: SegInfo)

/** Calcul d'itinéraire sur les sentiers via le serveur public BRouter (gratuit, sans clé). */
object Router {
    suspend fun route(a: TP, b: TP, profile: String = "hiking-mountain"): RouteResult = withContext(Dispatchers.IO) {
        for (p in listOf(profile, "shortest")) {
            val lonlats = URLEncoder.encode("${a.lon},${a.lat}|${b.lon},${b.lat}", "UTF-8")
            val url = "https://brouter.de/brouter?lonlats=$lonlats&profile=$p&alternativeidx=0&format=geojson"
            val bytes = Http.getBytes(url, 25000) ?: continue
            val res = runCatching {
                val feat = JSONObject(String(bytes)).getJSONArray("features").getJSONObject(0)
                val coords = feat.getJSONObject("geometry").getJSONArray("coordinates")
                val pts = (0 until coords.length()).map {
                    val c = coords.getJSONArray(it)
                    TP(c.getDouble(1), c.getDouble(0), if (c.length() > 2) c.getDouble(2) else Double.NaN)
                }
                RouteResult(pts, parseInfo(feat.optJSONObject("properties")?.optJSONArray("messages")))
            }.getOrNull()
            if (res != null && res.points.size >= 2) return@withContext res
        }
        throw IllegalStateException("Pas de chemin trouvé (ou pas de réseau)")
    }

    /** Lit les « messages » BRouter : distance + étiquettes OSM de chaque portion. */
    private fun parseInfo(msgs: org.json.JSONArray?): SegInfo {
        if (msgs == null || msgs.length() < 2) return SegInfo()
        val head = msgs.getJSONArray(0)
        val iDist = (0 until head.length()).firstOrNull { head.getString(it) == "Distance" } ?: return SegInfo()
        val iTags = (0 until head.length()).firstOrNull { head.getString(it) == "WayTags" } ?: return SegInfo()
        val ways = HashMap<String, Double>(); val surf = HashMap<String, Double>(); var sac = 0
        for (r in 1 until msgs.length()) {
            val row = msgs.getJSONArray(r)
            val d = row.optString(iDist).toDoubleOrNull() ?: continue
            val tags = row.optString(iTags).split(" ").associate { it.substringBefore("=") to it.substringAfter("=", "") }
            val s = sacOf(tags["sac_scale"])
            if (s > sac) sac = s
            val w = wayOf(tags["highway"], s)
            ways[w] = (ways[w] ?: 0.0) + d
            val su = surfaceOf(tags["surface"], tags["highway"], tags["tracktype"])
            surf[su] = (surf[su] ?: 0.0) + d
        }
        return SegInfo(ways, surf, sac)
    }

    private fun sacOf(v: String?) = when (v) {
        "hiking" -> 1; "mountain_hiking" -> 2; "demanding_mountain_hiking" -> 3
        "alpine_hiking" -> 4; "demanding_alpine_hiking" -> 5; "difficult_alpine_hiking" -> 6; else -> 0
    }

    private fun wayOf(h: String?, sac: Int) = when (h) {
        "path", "footway", "bridleway", "steps", "pedestrian", "via_ferrata" -> if (sac >= 3) "Sentier alpin" else "Sentier"
        "track" -> "Chemin / piste"
        "cycleway" -> "Piste cyclable"
        "residential", "living_street", "service", "unclassified" -> "Petite route"
        "primary", "secondary", "tertiary", "trunk", "primary_link", "secondary_link", "tertiary_link" -> "Route"
        null, "" -> "Hors chemin"
        else -> "Autre"
    }

    private fun surfaceOf(s: String?, h: String?, tt: String?) = when (s) {
        "asphalt", "paved", "concrete", "concrete:plates", "paving_stones", "sett", "chipseal" -> "Goudron"
        "gravel", "fine_gravel", "compacted", "pebblestone", "unpaved" -> "Gravier / terre battue"
        "ground", "dirt", "earth", "grass", "mud", "sand", "woodchips", "grass_paver" -> "Terre / herbe"
        "rock", "stone", "bare_rock", "scree" -> "Rocher / pierrier"
        "wood" -> "Bois"
        null, "" -> when {
            h in setOf("primary", "secondary", "tertiary", "residential", "unclassified", "service", "living_street") -> "Goudron"
            tt == "grade1" -> "Goudron"
            tt == "grade2" || tt == "grade3" -> "Gravier / terre battue"
            h == "path" || h == "footway" || h == "track" -> "Terre / herbe"
            else -> "Inconnu"
        }
        else -> "Autre"
    }
}

/** Météo sur le parcours (Open-Meteo, gratuit, sans clé). */
object Weather {
    class Point(
        val km: Double, val time: Long, val temp: Double, val rainProb: Int, val rain: Double,
        val wind: Double, val gust: Double, val code: Int,
    )

    fun icon(code: Int) = when (code) {
        0 -> "☀️"; 1 -> "🌤️"; 2 -> "⛅"; 3 -> "☁️"; 45, 48 -> "🌫️"
        in 51..57 -> "🌦️"; in 61..67, in 80..82 -> "🌧️"; in 71..77, 85, 86 -> "🌨️"; in 95..99 -> "⛈️"; else -> "🌡️"
    }

    /** Prévisions à l'heure de passage en ~6 points du tracé, pour un départ à [start]. */
    suspend fun along(pts: List<TP>, start: Long): List<Point> = withContext(Dispatchers.IO) {
        if (pts.size < 2) return@withContext emptyList()
        // temps cumulé (DIN 33466) pour savoir quand on passe où
        val n = pts.size
        val cumD = DoubleArray(n); val cumH = DoubleArray(n)
        for (i in 1 until n) {
            val d = Geo.dist(pts[i - 1], pts[i])
            val de = if (pts[i].ele.isNaN() || pts[i - 1].ele.isNaN()) 0.0 else pts[i].ele - pts[i - 1].ele
            cumD[i] = cumD[i - 1] + d
            cumH[i] = cumH[i - 1] + Effort.hours(d, maxOf(de, 0.0), maxOf(-de, 0.0))
        }
        val idx = (0..6).map { k -> (k * (n - 1)) / 6 }.distinct()
        val lat = idx.joinToString(",") { String.format(java.util.Locale.US, "%.4f", pts[it].lat) }
        val lon = idx.joinToString(",") { String.format(java.util.Locale.US, "%.4f", pts[it].lon) }
        val url = "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
            "&hourly=temperature_2m,precipitation_probability,precipitation,wind_speed_10m,wind_gusts_10m,weather_code" +
            "&timeformat=unixtime&forecast_days=7"
        var bytes = Http.getBytes(url, 20000)
        val arr: org.json.JSONArray
        if (bytes != null) {
            val txt = String(bytes).trim()
            arr = if (txt.startsWith("[")) org.json.JSONArray(txt) else org.json.JSONArray().put(JSONObject(txt))
        } else {
            // repli : un point à la fois
            arr = org.json.JSONArray()
            for (i in idx) {
                val u = "https://api.open-meteo.com/v1/forecast?latitude=" + String.format(java.util.Locale.US, "%.4f", pts[i].lat) +
                    "&longitude=" + String.format(java.util.Locale.US, "%.4f", pts[i].lon) +
                    "&hourly=temperature_2m,precipitation_probability,precipitation,wind_speed_10m,wind_gusts_10m,weather_code" +
                    "&timeformat=unixtime&forecast_days=7"
                bytes = Http.getBytes(u, 20000) ?: throw IllegalStateException("météo indisponible : ${Http.lastError ?: "réseau ?"}")
                arr.put(JSONObject(String(bytes)))
            }
        }
        idx.mapIndexed { k, i ->
            val h = arr.getJSONObject(k).getJSONObject("hourly")
            val times = h.getJSONArray("time")
            val t = start + (cumH[i] * 3600_000).toLong()
            var best = 0
            for (j in 0 until times.length()) if (times.getLong(j) * 1000 <= t) best = j
            fun d(key: String) = h.getJSONArray(key).optDouble(best, 0.0)
            Point(cumD[i] / 1000, t, d("temperature_2m"), d("precipitation_probability").toInt(), d("precipitation"),
                d("wind_speed_10m"), d("wind_gusts_10m"), d("weather_code").toInt())
        }
    }
}

/** Points d'intérêt OpenStreetMap (Overpass, gratuit) : eau, refuges, sommets, parkings… */
object Pois {
    suspend fun fetch(b: BBox): List<Marker> = withContext(Dispatchers.IO) {
        val bb = String.format(java.util.Locale.US, "%.5f,%.5f,%.5f,%.5f", b.south, b.west, b.north, b.east)
        val q = "[out:json][timeout:25];(" +
            "node[\"amenity\"=\"drinking_water\"]($bb);node[\"natural\"=\"spring\"]($bb);" +
            "node[\"tourism\"~\"alpine_hut|wilderness_hut\"]($bb);node[\"amenity\"=\"shelter\"]($bb);" +
            "node[\"natural\"=\"peak\"][\"name\"]($bb);node[\"amenity\"=\"parking\"]($bb);" +
            "node[\"tourism\"=\"viewpoint\"]($bb););out body 400;"
        val bytes = Overpass.query(q, 30000)
            ?: throw IllegalStateException("points d'intérêt indisponibles (réseau ?)")
        val els = JSONObject(String(bytes)).getJSONArray("elements")
        (0 until els.length()).mapNotNull {
            val e = els.getJSONObject(it)
            val t = e.optJSONObject("tags") ?: return@mapNotNull null
            val type = when {
                t.optString("amenity") == "drinking_water" -> "eau"
                t.optString("natural") == "spring" -> "source"
                t.optString("tourism") in setOf("alpine_hut", "wilderness_hut") -> "refuge"
                t.optString("amenity") == "shelter" -> "abri"
                t.optString("natural") == "peak" -> "sommet"
                t.optString("amenity") == "parking" -> "parking"
                t.optString("tourism") == "viewpoint" -> "vue"
                else -> return@mapNotNull null
            }
            var name = t.optString("name", "")
            if (type == "sommet" && t.has("ele")) name = "$name (${t.optString("ele").substringBefore(".")} m)"
            Marker(e.getDouble("lat"), e.getDouble("lon"), type, name)
        }
    }
}

/** Index de recherche hors ligne (rues, chemins, lieux, commerces…) envoyé avec la carte. */
object SearchIndex {
    private val amenity = mapOf(
        "restaurant" to "Restaurant", "cafe" to "Café", "bar" to "Bar", "pub" to "Bar", "fast_food" to "Restauration rapide",
        "toilets" to "Toilettes", "pharmacy" to "Pharmacie", "hospital" to "Hôpital", "doctors" to "Médecin",
        "townhall" to "Mairie", "post_office" to "Poste", "bank" to "Banque", "atm" to "Distributeur", "fuel" to "Station-service",
        "parking" to "Parking", "place_of_worship" to "Église / culte", "school" to "École", "library" to "Bibliothèque",
        "drinking_water" to "Point d'eau", "shelter" to "Abri", "bus_station" to "Gare routière", "museum" to "Musée",
    )

    private fun kind(t: JSONObject): String? = kindOrNull(t)

    private fun kindOrNull(t: JSONObject): String? = when {
        t.has("highway") -> when (t.optString("highway")) {
            "path", "footway", "track", "bridleway", "steps", "cycleway", "pedestrian" -> "Chemin"
            "bus_stop" -> "Arrêt de bus"
            else -> "Rue"
        }
        t.has("place") -> "Lieu-dit / village"
        t.optString("natural") == "peak" -> "Sommet"
        t.has("amenity") -> amenity[t.optString("amenity")]
        t.has("tourism") -> when (t.optString("tourism")) {
            "hotel", "guest_house", "hostel", "chalet" -> "Hébergement"; "camp_site" -> "Camping"
            "alpine_hut", "wilderness_hut" -> "Refuge"; "viewpoint" -> "Point de vue"; "museum" -> "Musée"
            "attraction", "artwork" -> "À voir"; "information" -> "Information"; else -> "Tourisme"
        }
        t.has("shop") -> when (t.optString("shop")) {
            "bakery" -> "Boulangerie"; "supermarket", "convenience" -> "Alimentation"; "butcher" -> "Boucherie"
            else -> "Commerce"
        }
        t.has("historic") -> "Patrimoine"
        else -> null
    }

    /** Retourne un tableau JSON [[nom, lat, lon, type], …] ou null si indisponible. */
    suspend fun build(b: BBox): org.json.JSONArray? = withContext(Dispatchers.IO) {
        val bb = String.format(java.util.Locale.US, "%.5f,%.5f,%.5f,%.5f", b.south, b.west, b.north, b.east)
        val q = "[out:json][timeout:90][maxsize:67108864];(" +
            "way[\"highway\"][\"name\"]($bb);node[\"place\"][\"name\"]($bb);node[\"natural\"=\"peak\"][\"name\"]($bb);" +
            "node[\"amenity\"][\"name\"]($bb);node[\"tourism\"][\"name\"]($bb);node[\"shop\"][\"name\"]($bb);" +
            "node[\"historic\"][\"name\"]($bb););out center tags qt;"
        val bytes = Overpass.query(q, 120_000)
            ?: return@withContext null
        val els = runCatching { JSONObject(String(bytes)).getJSONArray("elements") }.getOrNull() ?: return@withContext null
        // une même rue est découpée en plusieurs tronçons : on n'en garde qu'un tous les 400 m
        val kept = HashMap<String, MutableList<Pair<Double, Double>>>()
        val out = org.json.JSONArray()
        for (i in 0 until els.length()) {
            val e = els.getJSONObject(i)
            val t = e.optJSONObject("tags") ?: continue
            val name = t.optString("name").trim()
            if (name.isEmpty()) continue
            val k = kind(t) ?: continue
            val c = e.optJSONObject("center")
            val lat = c?.optDouble("lat") ?: e.optDouble("lat", Double.NaN)
            val lon = c?.optDouble("lon") ?: e.optDouble("lon", Double.NaN)
            if (lat.isNaN() || lon.isNaN()) continue
            val key = name.lowercase() + "|" + k
            val list = kept.getOrPut(key) { mutableListOf() }
            if (list.any { Geo.dist(it.first, it.second, lat, lon) < 400 }) continue
            list.add(lat to lon)
            out.put(org.json.JSONArray().apply {
                put(name); put(Math.round(lat * 1e5) / 1e5); put(Math.round(lon * 1e5) / 1e5); put(k)
            })
        }
        out
    }
}

/**
 * Réseau de chemins de la zone (OpenStreetMap) envoyé avec la carte :
 * la montre peut ainsi calculer un itinéraire sur les sentiers SANS réseau.
 * Format compact : n = [lat·1e5, lon·1e5, …], w = [[type, i1, i2, …], …].
 */
object RoutingGraph {
    private val types = listOf(
        "path", "footway", "track", "bridleway", "steps", "pedestrian", "cycleway",
        "living_street", "residential", "service", "unclassified", "tertiary", "secondary", "primary",
    )

    suspend fun build(b: BBox): String? = withContext(Dispatchers.IO) {
        // au-delà de ~1500 km² la réponse devient trop lourde : on s'abstient
        val area = Geo.dist(b.south, b.west, b.north, b.west) * Geo.dist(b.south, b.west, b.south, b.east) / 1e6
        if (area > 1500) return@withContext null
        val bb = String.format(java.util.Locale.US, "%.5f,%.5f,%.5f,%.5f", b.south, b.west, b.north, b.east)
        val q = "[out:json][timeout:120][maxsize:268435456];way[\"highway\"~\"^(${types.joinToString("|")})$\"]($bb);" +
            "out body qt;>;out skel qt;"
        val bytes = Overpass.query(q, 180_000)
            ?: return@withContext null
        parse(bytes)
    }

    /**
     * Seulement les chemins à moins de [radius] m de la trace : 10 à 50 fois moins de données
     * que tout le rectangle (et donc pas de « serveur saturé » ni de mémoire pleine).
     */
    suspend fun corridor(trace: List<TP>, radius: Int = 80): String? = withContext(Dispatchers.IO) {
        if (trace.size < 2) return@withContext null
        // trace simplifiée (≤ 180 points) : le couloir l'englobe largement
        var tol = 15.0; var line = simplify(trace, tol)
        while (line.size > 180) { tol *= 1.6; line = simplify(trace, tol) }
        val r = radius + tol.toInt().coerceAtMost(120)
        val coords = line.joinToString(",") { String.format(java.util.Locale.US, "%.5f,%.5f", it.lat, it.lon) }
        val q = "[out:json][timeout:90];way[\"highway\"~\"^(${types.joinToString("|")})$\"](around:$r,$coords);out body qt;>;out skel qt;"
        val bytes = Overpass.post(q, 120_000) ?: return@withContext null
        parse(bytes)
    }

    /** Douglas-Peucker (mètres). */
    fun simplify(pts: List<TP>, tol: Double): List<TP> {
        if (pts.size < 3) return pts
        val keep = BooleanArray(pts.size); keep[0] = true; keep[pts.size - 1] = true
        val stack = ArrayDeque<Pair<Int, Int>>().apply { add(0 to pts.size - 1) }
        val kx = 111320.0 * kotlin.math.cos(Math.toRadians(pts[0].lat))
        while (stack.isNotEmpty()) {
            val (a, b) = stack.removeLast()
            if (b - a < 2) continue
            val ax = pts[a].lon * kx; val ay = pts[a].lat * 110540.0
            val dx = pts[b].lon * kx - ax; val dy = pts[b].lat * 110540.0 - ay
            val l2 = dx * dx + dy * dy
            var best = -1.0; var bi = -1
            for (i in a + 1 until b) {
                val px = pts[i].lon * kx - ax; val py = pts[i].lat * 110540.0 - ay
                val d = if (l2 == 0.0) kotlin.math.sqrt(px * px + py * py) else kotlin.math.abs(px * dy - py * dx) / kotlin.math.sqrt(l2)
                if (d > best) { best = d; bi = i }
            }
            if (best > tol) { keep[bi] = true; stack.add(a to bi); stack.add(bi to b) }
        }
        return pts.filterIndexed { i, _ -> keep[i] }
    }

    fun parse(bytes: ByteArray): String? {
        val els = runCatching { JSONObject(String(bytes)).getJSONArray("elements") }.getOrNull() ?: return null
        val pos = HashMap<Long, Pair<Int, Int>>()
        for (i in 0 until els.length()) {
            val e = els.getJSONObject(i)
            if (e.optString("type") == "node") pos[e.getLong("id")] = (Math.round(e.getDouble("lat") * 1e5).toInt()) to (Math.round(e.getDouble("lon") * 1e5).toInt())
        }
        val index = HashMap<Long, Int>()
        val nodes = org.json.JSONArray()
        val ways = org.json.JSONArray()
        for (i in 0 until els.length()) {
            val e = els.getJSONObject(i)
            if (e.optString("type") != "way") continue
            val hw = e.optJSONObject("tags")?.optString("highway") ?: continue
            val t = types.indexOf(hw).coerceAtLeast(0)
            val refs = e.optJSONArray("nodes") ?: continue
            val w = org.json.JSONArray().put(t)
            for (k in 0 until refs.length()) {
                val id = refs.getLong(k)
                val p = pos[id] ?: continue
                val idx = index.getOrPut(id) { nodes.put(p.first); nodes.put(p.second); index.size }
                w.put(idx)
            }
            if (w.length() >= 3) ways.put(w)
        }
        if (ways.length() == 0) return null
        return JSONObject().put("n", nodes).put("w", ways).toString()
    }
}


/**
 * Overpass (données OpenStreetMap) : le serveur principal est souvent saturé (« 502 / at capacity »).
 * On essaie plusieurs serveurs publics gratuits, en commençant par le dernier qui a répondu.
 */
object Overpass {
    private val servers = listOf(
        "https://overpass-api.de/api/interpreter",
        "https://overpass.private.coffee/api/interpreter",
        "https://overpass.kumi.systems/api/interpreter",
        "https://maps.mail.ru/osm/tools/overpass/api/interpreter",
    )
    @Volatile private var preferred = 0

    /**
     * Vraie réponse JSON ? Certains serveurs renvoient une page HTML d'erreur avec le code 200 :
     * il ne faut surtout pas la prendre pour un succès (ni retenir ce serveur comme « le bon »).
     */
    private fun valid(b: ByteArray?): Boolean {
        if (b == null || b.isEmpty()) return false
        val head = String(b, 0, minOf(b.size, 800)).trimStart()
        return head.startsWith("{") && head.contains("\"elements\"") && !head.contains("runtime error")
    }

    private fun post1(url: String, body: ByteArray, timeoutMs: Int): ByteArray? = runCatching {
        val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        c.connectTimeout = 15000; c.readTimeout = timeoutMs; c.requestMethod = "POST"; c.doOutput = true
        c.setRequestProperty("User-Agent", USER_AGENT)
        c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        c.outputStream.use { it.write(body) }
        if (c.responseCode != 200) null else c.inputStream.use { it.readBytes() }
    }.getOrNull()

    /** Requête longue (liste de coordonnées) : POST, et GET en secours (certains serveurs refusent l'un ou l'autre). */
    fun post(q: String, timeoutMs: Int): ByteArray? {
        val enc = URLEncoder.encode(q, "UTF-8")
        val body = ("data=$enc").toByteArray()
        for (round in 0..1) {
            for (k in servers.indices) {
                val i = (preferred + k) % servers.size
                val b = post1(servers[i], body, timeoutMs)?.takeIf { valid(it) }
                    ?: (if (enc.length < 6000) Http.getBytes(servers[i] + "?data=" + enc, timeoutMs)?.takeIf { valid(it) } else null)
                if (b != null) { preferred = i; return b }
            }
            if (round == 0) Thread.sleep(2500)   // serveurs saturés : on patiente un peu et on refait un tour
        }
        Http.lastError = "serveurs OpenStreetMap saturés, réessaie dans quelques minutes"
        return null
    }

    fun query(q: String, timeoutMs: Int): ByteArray? {
        val enc = URLEncoder.encode(q, "UTF-8")
        for (round in 0..1) {
            for (k in servers.indices) {
                val i = (preferred + k) % servers.size
                val b = Http.getBytes(servers[i] + "?data=" + enc, timeoutMs)?.takeIf { valid(it) }
                    ?: post1(servers[i], ("data=$enc").toByteArray(), timeoutMs)?.takeIf { valid(it) }
                if (b != null) { preferred = i; return b }
            }
            if (round == 0) Thread.sleep(2500)
        }
        Http.lastError = "serveurs OpenStreetMap saturés, réessaie dans quelques minutes"
        return null
    }
}
