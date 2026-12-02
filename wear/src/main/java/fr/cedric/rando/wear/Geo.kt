package fr.cedric.rando.wear

import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/** Point de trace : latitude, longitude, altitude (NaN si inconnue). */
data class TP(val lat: Double, val lon: Double, val ele: Double = Double.NaN)

data class BBox(val south: Double, val west: Double, val north: Double, val east: Double)

object Geo {
    private const val R = 6371000.0

    fun dist(a: TP, b: TP): Double = dist(a.lat, a.lon, b.lat, b.lon)

    fun dist(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val h = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2) * sin(dLon / 2)
        return 2 * R * asin(sqrt(h.coerceIn(0.0, 1.0)))
    }

    /** Cap de a vers b, en degrés (0 = nord, 90 = est). */
    fun bearing(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1); val p2 = Math.toRadians(lat2); val dl = Math.toRadians(lon2 - lon1)
        val y = sin(dl) * cos(p2)
        val x = cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dl)
        return (Math.toDegrees(kotlin.math.atan2(y, x)) + 360) % 360
    }

    fun length(pts: List<TP>): Double {
        var d = 0.0
        for (i in 1 until pts.size) d += dist(pts[i - 1], pts[i])
        return d
    }

    /** Dénivelés positif / négatif avec un seuil pour lisser le bruit. */
    fun climb(pts: List<TP>, threshold: Double = 4.0): Pair<Double, Double> {
        var up = 0.0
        var down = 0.0
        var ref = Double.NaN
        for (p in pts) {
            if (p.ele.isNaN()) continue
            if (ref.isNaN()) { ref = p.ele; continue }
            val d = p.ele - ref
            if (d >= threshold) { up += d; ref = p.ele } else if (d <= -threshold) { down -= d; ref = p.ele }
        }
        return up to down
    }

    fun bbox(pts: List<TP>): BBox? {
        if (pts.isEmpty()) return null
        var s = 90.0; var w = 180.0; var n = -90.0; var e = -180.0
        for (p in pts) {
            if (p.lat < s) s = p.lat; if (p.lat > n) n = p.lat
            if (p.lon < w) w = p.lon; if (p.lon > e) e = p.lon
        }
        return BBox(s, w, n, e)
    }

    // ---- Tuiles Web Mercator (XYZ) ----
    fun lonToTileX(lon: Double, z: Int): Double = (lon + 180.0) / 360.0 * (1 shl z)

    fun latToTileY(lat: Double, z: Int): Double {
        val l = Math.toRadians(lat.coerceIn(-85.05, 85.05))
        return (1.0 - ln(tan(l) + 1.0 / cos(l)) / PI) / 2.0 * (1 shl z)
    }

    fun tileYToLat(y: Double, z: Int): Double {
        val n = PI - 2.0 * PI * y / (1 shl z)
        return Math.toDegrees(atan(0.5 * (exp(n) - exp(-n))))
    }

    fun tileKey(z: Int, x: Int, y: Int): Long = (z.toLong() shl 50) or (x.toLong() shl 25) or y.toLong()
    fun keyZ(k: Long) = (k shr 50).toInt()
    fun keyX(k: Long) = ((k shr 25) and 0x1FFFFFF).toInt()
    fun keyY(k: Long) = (k and 0x1FFFFFF).toInt()

    /** Ajoute toutes les tuiles du rectangle à l'ensemble. */
    fun addBBoxTiles(set: MutableSet<Long>, b: BBox, z: Int) {
        val max = (1 shl z) - 1
        val x0 = floor(lonToTileX(b.west, z)).toInt().coerceIn(0, max)
        val x1 = floor(lonToTileX(b.east, z)).toInt().coerceIn(0, max)
        val y0 = floor(latToTileY(b.north, z)).toInt().coerceIn(0, max)
        val y1 = floor(latToTileY(b.south, z)).toInt().coerceIn(0, max)
        for (x in x0..x1) for (y in y0..y1) set.add(tileKey(z, x, y))
    }

    fun expand(b: BBox, meters: Double): BBox {
        val dLat = meters / 111320.0
        val midLat = (b.north + b.south) / 2
        val dLon = meters / (111320.0 * cos(Math.toRadians(midLat)).coerceAtLeast(0.1))
        return BBox(b.south - dLat, b.west - dLon, b.north + dLat, b.east + dLon)
    }

    /**
     * Tuiles couvrant un couloir de [radius] mètres autour du tracé, de [minZ] à [maxZ].
     * Aux petits zooms (≤ 12) on prend tout le rectangle du tracé (peu de tuiles).
     */
    fun corridorTiles(pts: List<TP>, radius: Double, minZ: Int, maxZ: Int): Set<Long> {
        val set = HashSet<Long>()
        val box = bbox(pts) ?: return set
        val big = expand(box, radius)
        for (z in minZ..maxZ) {
            if (z <= 12) { addBBoxTiles(set, big, z); continue }
            // échantillonne le tracé tous les ~quart de rayon
            val step = (radius / 3).coerceAtLeast(50.0)
            var prev: TP? = null
            for (p in pts) {
                if (prev == null) {
                    addBBoxTiles(set, expand(BBox(p.lat, p.lon, p.lat, p.lon), radius), z)
                    prev = p; continue
                }
                val d = dist(prev, p)
                if (d >= step) {
                    val n = (d / step).toInt()
                    for (i in 1..n) {
                        val t = i.toDouble() / (n + 1)
                        val lat = prev.lat + (p.lat - prev.lat) * t
                        val lon = prev.lon + (p.lon - prev.lon) * t
                        addBBoxTiles(set, expand(BBox(lat, lon, lat, lon), radius), z)
                    }
                    addBBoxTiles(set, expand(BBox(p.lat, p.lon, p.lat, p.lon), radius), z)
                    prev = p
                }
            }
            prev?.let { addBBoxTiles(set, expand(BBox(it.lat, it.lon, it.lat, it.lon), radius), z) }
            pts.lastOrNull()?.let { addBBoxTiles(set, expand(BBox(it.lat, it.lon, it.lat, it.lon), radius), z) }
        }
        return set
    }

    fun bboxTiles(b: BBox, minZ: Int, maxZ: Int): Set<Long> {
        val set = HashSet<Long>()
        for (z in minZ..maxZ) addBBoxTiles(set, b, z)
        return set
    }

    /**
     * Sens de la pente de chaque tronçon i→i+1 (true = ça monte), avec une hystérésis
     * de [h] mètres pour ignorer les petites bosses : on repère les vrais sommets et creux.
     */
    fun slopeUp(pts: List<TP>, h: Double = 8.0): BooleanArray {
        val n = pts.size
        val up = BooleanArray(maxOf(n - 1, 0)) { true }
        if (n < 2) return up
        val e = DoubleArray(n)
        var last = pts.firstOrNull { !it.ele.isNaN() }?.ele ?: return up
        for (i in 0 until n) { if (!pts[i].ele.isNaN()) last = pts[i].ele; e[i] = last }
        fun mark(a: Int, b: Int, u: Boolean) { for (k in a until b) up[k] = u }
        var dir = 0; var ext = 0; var lastTurn = 0
        for (i in 1 until n) {
            val v = e[i]
            when (dir) {
                0 -> if (v >= e[0] + h) { dir = 1; ext = i } else if (v <= e[0] - h) { dir = -1; ext = i }
                1 -> if (v >= e[ext]) ext = i else if (v <= e[ext] - h) { mark(lastTurn, ext, true); lastTurn = ext; dir = -1; ext = i }
                else -> if (v <= e[ext]) ext = i else if (v >= e[ext] + h) { mark(lastTurn, ext, false); lastTurn = ext; dir = 1; ext = i }
            }
        }
        mark(lastTurn, n - 1, dir != -1)
        return up
    }

    fun fmtKm(m: Double): String =
        if (m < 1000) "${m.toInt()} m" else String.format(java.util.Locale.FRANCE, "%.1f km", m / 1000)
}

/** Effort : durée de marche (méthode DIN 33466, celle des panneaux) et niveau de difficulté. */
object Effort {
    /** 4 km/h à plat, 300 m/h en montée, 500 m/h en descente. */
    fun hours(dist: Double, up: Double, down: Double): Double {
        val h = dist / 4000.0
        val v = up / 300.0 + down / 500.0
        return maxOf(h, v) + minOf(h, v) / 2
    }

    fun fmt(h: Double): String {
        val m = (h * 60).toInt()
        return if (m < 60) "$m min" else "${m / 60} h ${String.format(java.util.Locale.FRANCE, "%02d", m % 60)}"
    }

    enum class Level(val label: String, val color: Long) {
        EASY("Facile", 0xFF2F9E44), MEDIUM("Moyenne", 0xFF1C7ED6), HARD("Difficile", 0xFFE8590C), EXPERT("Très difficile", 0xFFC92A2A)
    }

    /** Effort en « km-effort » (km + D+/100) combiné à la cotation SAC des sentiers. */
    fun level(dist: Double, up: Double, sac: Int): Level {
        val ke = dist / 1000 + up / 100
        val byEffort = when { ke < 12 -> 0; ke < 22 -> 1; ke < 32 -> 2; else -> 3 }
        val bySac = when { sac <= 1 -> 0; sac == 2 -> 1; sac == 3 -> 2; else -> 3 }
        return Level.entries[maxOf(byEffort, bySac)]
    }

    fun sacLabel(sac: Int) = if (sac <= 0) "" else "T$sac"
}
