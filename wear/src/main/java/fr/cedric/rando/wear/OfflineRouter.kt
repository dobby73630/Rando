package fr.cedric.rando.wear

import org.json.JSONObject
import java.io.File
import java.util.PriorityQueue
import kotlin.math.cos
import kotlin.math.sqrt

/**
 * Calcul d'itinéraire SANS réseau, sur le réseau de chemins envoyé avec la carte
 * (A* sur le graphe OpenStreetMap de la zone téléchargée).
 */
object OfflineRouter {
    /** Graphe de la carte ouverte (fixé par l'écran carte). */
    @Volatile var file: File? = null

    private var loadedFrom: File? = null
    private var lat = DoubleArray(0)
    private var lon = DoubleArray(0)
    private var adjStart = IntArray(0)   // CSR : voisins de i dans adj[adjStart[i] until adjStart[i+1]]
    private var adj = IntArray(0)
    private var adjCost = FloatArray(0)

    // coût relatif par type de voie (même ordre que côté téléphone) : on préfère les sentiers aux routes
    private val factor = floatArrayOf(1.0f, 1.0f, 1.05f, 1.05f, 1.3f, 1.1f, 1.2f, 1.2f, 1.25f, 1.3f, 1.35f, 1.6f, 2.0f, 3.0f)

    val available get() = file != null

    @Synchronized
    private fun load(f: File): Boolean {
        if (f == loadedFrom) return true
        val o = runCatching { JSONObject(f.readText()) }.getOrNull() ?: return false
        val n = o.getJSONArray("n"); val w = o.getJSONArray("w")
        val count = n.length() / 2
        val la = DoubleArray(count) { n.getInt(it * 2) / 1e5 }
        val lo = DoubleArray(count) { n.getInt(it * 2 + 1) / 1e5 }
        // arêtes non orientées
        val from = ArrayList<Int>(); val to = ArrayList<Int>(); val cost = ArrayList<Float>()
        val kx = 111320.0 * cos(Math.toRadians(la.average()))
        for (i in 0 until w.length()) {
            val way = w.getJSONArray(i)
            val fct = factor.getOrElse(way.getInt(0)) { 1.5f }
            for (k in 2 until way.length()) {
                val a = way.getInt(k - 1); val b = way.getInt(k)
                val dx = (lo[b] - lo[a]) * kx; val dy = (la[b] - la[a]) * 110540.0
                val c = (sqrt(dx * dx + dy * dy) * fct).toFloat()
                from.add(a); to.add(b); cost.add(c)
                from.add(b); to.add(a); cost.add(c)
            }
        }
        val start = IntArray(count + 1)
        from.forEach { start[it + 1]++ }
        for (i in 0 until count) start[i + 1] += start[i]
        val fill = start.copyOf()
        val ad = IntArray(from.size); val ac = FloatArray(from.size)
        for (e in from.indices) { val p = fill[from[e]]++; ad[p] = to[e]; ac[p] = cost[e] }
        lat = la; lon = lo; adjStart = start; adj = ad; adjCost = ac; loadedFrom = f
        return true
    }

    private fun nearest(p: TP): Pair<Int, Double> {
        val kx = 111320.0 * cos(Math.toRadians(p.lat))
        var best = -1; var bd = Double.MAX_VALUE
        for (i in lat.indices) {
            val dx = (lon[i] - p.lon) * kx; val dy = (lat[i] - p.lat) * 110540.0
            val d = dx * dx + dy * dy
            if (d < bd) { bd = d; best = i }
        }
        return best to sqrt(bd)
    }

    /** Chemin de a vers b, ou null si pas de graphe / trop loin du réseau / pas de chemin. */
    fun route(a: TP, b: TP): List<TP>? {
        val f = file ?: return null
        if (!load(f) || lat.isEmpty()) return null
        val (s, ds) = nearest(a); val (t, dt) = nearest(b)
        if (s < 0 || t < 0 || ds > 600 || dt > 600) return null
        val n = lat.size
        val g = FloatArray(n) { Float.MAX_VALUE }
        val prev = IntArray(n) { -1 }
        val closed = BooleanArray(n)
        val kx = 111320.0 * cos(Math.toRadians(lat[t]))
        fun h(i: Int): Float { val dx = (lon[i] - lon[t]) * kx; val dy = (lat[i] - lat[t]) * 110540.0; return sqrt(dx * dx + dy * dy).toFloat() }
        val open = PriorityQueue<Long>(compareBy<Long> { java.lang.Float.intBitsToFloat((it ushr 32).toInt()) })
        fun push(i: Int, f: Float) = open.add((java.lang.Float.floatToIntBits(f).toLong() shl 32) or i.toLong())
        g[s] = 0f; push(s, h(s))
        var steps = 0
        while (open.isNotEmpty()) {
            val i = (open.poll()!! and 0xFFFFFFFFL).toInt()
            if (closed[i]) continue
            if (i == t) break
            closed[i] = true
            if (++steps > 400_000) return null
            for (e in adjStart[i] until adjStart[i + 1]) {
                val j = adj[e]
                val ng = g[i] + adjCost[e]
                if (ng < g[j]) { g[j] = ng; prev[j] = i; push(j, ng + h(j)) }
            }
        }
        if (prev[t] == -1 && s != t) return null
        val path = ArrayList<TP>()
        var c = t
        while (c != -1) { path.add(TP(lat[c], lon[c])); c = if (c == s) -1 else prev[c] }
        path.reverse()
        return listOf(a) + path + listOf(b)
    }
}
