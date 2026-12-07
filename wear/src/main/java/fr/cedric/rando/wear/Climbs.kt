package fr.cedric.rando.wear

/** Une montée du tracé (façon « ClimbPro »). Distances en mètres le long du tracé. */
data class Climb(
    val startIdx: Int, val endIdx: Int,
    val startDist: Double, val endDist: Double,
    val startEle: Double, val endEle: Double,
    val gain: Double, val maxGrade: Double,
) {
    val length get() = endDist - startDist
    val avgGrade get() = if (length > 0) gain / length else 0.0
}

/** Profil lissé + montées détectées. */
class ClimbProfile(val smooth: DoubleArray, val climbs: List<Climb>)

object Climbs {
    /**
     * Détection des montées : altitude lissée sur ±50 m, sommets/creux avec une tolérance de 12 m,
     * puis on garde les montées d'au moins 40 m de D+, 250 m de long et 3 % de moyenne.
     * Deux montées séparées par une petite descente (< 25 m, < 500 m) n'en font qu'une.
     */
    fun detect(cum: DoubleArray, eleIn: DoubleArray): ClimbProfile {
        val n = cum.size
        if (n < 3 || eleIn.all { it.isNaN() }) return ClimbProfile(DoubleArray(n) { Double.NaN }, emptyList())
        // altitudes manquantes : on prolonge la dernière connue
        val ele = eleIn.copyOf()
        var last = ele.first { !it.isNaN() }
        for (i in 0 until n) { if (ele[i].isNaN()) ele[i] = last else last = ele[i] }
        // lissage par fenêtre de distance (±50 m)
        val sm = DoubleArray(n)
        var a = 0; var b = 0; var sum = 0.0
        for (i in 0 until n) {
            while (b < n && cum[b] - cum[i] <= 50) { sum += ele[b]; b++ }
            while (cum[i] - cum[a] > 50) { sum -= ele[a]; a++ }
            sm[i] = sum / (b - a)
        }
        // creux / sommets avec hystérésis
        val h = 12.0
        val turns = ArrayList<Int>() // alternance creux, sommet, creux…
        var dir = 0; var ext = 0
        for (i in 1 until n) {
            val v = sm[i]
            when (dir) {
                0 -> if (v >= sm[0] + h) { turns.add(argMin(sm, 0, i)); dir = 1; ext = i } else if (v <= sm[0] - h) { turns.add(argMax(sm, 0, i)); dir = -1; ext = i }
                1 -> if (v > sm[ext]) ext = i else if (v <= sm[ext] - h) { turns.add(ext); dir = -1; ext = i }
                else -> if (v <= sm[ext] + 0.01) { if (v < sm[ext] + 0.01) ext = i } else if (v >= sm[ext] + h) { turns.add(ext); dir = 1; ext = i }
            }
        }
        if (dir != 0) turns.add(ext)
        // paires (creux → sommet)
        val ups = ArrayList<IntArray>()
        for (k in 0 until turns.size - 1) {
            val i = turns[k]; val j = turns[k + 1]
            if (sm[j] > sm[i]) ups.add(intArrayOf(i, j))
        }
        // fusion des montées séparées par un petit replat
        val merged = ArrayList<IntArray>()
        for (u in ups) {
            val p = merged.lastOrNull()
            if (p != null && sm[p[1]] - sm[u[0]] < 25 && cum[u[0]] - cum[p[1]] < 500) p[1] = u[1]
            else merged.add(u.copyOf())
        }
        val climbs = merged.mapNotNull { (i, j) ->
            // D+ réel (montées cumulées sur le profil lissé)
            var gain = 0.0
            for (k in i + 1..j) if (sm[k] > sm[k - 1]) gain += sm[k] - sm[k - 1]
            val len = cum[j] - cum[i]
            if (gain < 40 || len < 250 || gain / len < 0.03) return@mapNotNull null
            Climb(i, j, cum[i], cum[j], sm[i], sm[j], gain, maxGrade(cum, sm, i, j))
        }
        return ClimbProfile(sm, climbs)
    }

    /** Pente maxi sur des tronçons de 100 m. */
    private fun maxGrade(cum: DoubleArray, sm: DoubleArray, i: Int, j: Int): Double {
        var best = 0.0; var b = i
        for (a in i..j) {
            while (b < j && cum[b] - cum[a] < 100) b++
            val d = cum[b] - cum[a]
            if (d >= 80) best = maxOf(best, (sm[b] - sm[a]) / d)
        }
        return best
    }

    // dernier point le plus bas (le pied de la montée, pas le début du replat)
    private fun argMin(v: DoubleArray, from: Int, to: Int): Int {
        var mn = Double.MAX_VALUE
        for (k in from..to) if (v[k] < mn) mn = v[k]
        var m = from
        for (k in from..to) if (v[k] <= mn + 0.5) m = k
        return m
    }
    private fun argMax(v: DoubleArray, from: Int, to: Int): Int { var m = from; for (k in from..to) if (v[k] > v[m]) m = k; return m }

    /** D+ restant dans la montée à partir de la distance [d]. */
    fun remainingGain(cum: DoubleArray, sm: DoubleArray, c: Climb, d: Double): Double {
        var g = 0.0
        for (k in c.startIdx + 1..c.endIdx) {
            if (cum[k] <= d) continue
            if (sm[k] > sm[k - 1]) g += sm[k] - sm[k - 1]
        }
        return g
    }
}
