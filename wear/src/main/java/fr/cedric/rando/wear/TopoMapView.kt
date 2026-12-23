package fr.cedric.rando.wear

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.GestureDetector
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin

/**
 * Carte topo hors ligne dessinée à la main : tuiles MBTiles, tracé magenta,
 * position + cap, infos d'avancement. Zoom à la lunette, au pincement ou double-tap.
 */
class TopoMapView(context: Context) : View(context) {

    // ---- données ----
    private var pack: Pack? = null
    private var layers: List<Pair<PackLayer, TileSet>> = emptyList()
    private var layerIdx = 0
    // coordonnées « monde » 0..1 (Web Mercator) du tracé actif, recalculées s'il change
    private var routeFor: ActiveRoute? = null
    private var routeX = DoubleArray(0)
    private var routeY = DoubleArray(0)
    private var homeArmedUntil = 0L
    /** Écran « Terminer la rando ? » */
    private var confirmStop = false
    /** Destination choisie par la recherche (nom, lat, lon). */
    var target: Triple<String, Double, Double>? = null
        set(v) { field = v; invalidate() }
    var onSearch: (() -> Unit)? = null
    private val redBtn = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFC92A2A.toInt() }
    private val greenBtn = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2F9E44.toInt() }
    private var pois: List<WMark> = emptyList()
    private var lastMsg = 0L
    private val poiText = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 26f; textAlign = Paint.Align.CENTER }
    private val poiBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xEEFFFFFF.toInt() }
    /** Page de données plein écran (temps, cardio, altitude…). */
    private var dataPage = false
    /** Page « Montées » (ClimbPro). */
    private var climbPage = false
    /** Page « À venir » (Up Ahead). */
    private var aheadPage = false
    private var basePois: List<WMark> = emptyList()
    private fun gradeColor(g: Double) = when {
        g < 0.05 -> 0xFF51CF66.toInt(); g < 0.08 -> 0xFFFCC419.toInt(); g < 0.12 -> 0xFFFF922B.toInt(); else -> 0xFFF03E3E.toInt()
    }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF9E9E9E.toInt(); textSize = 20f; textAlign = Paint.Align.CENTER }
    private val value = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt(); textSize = 40f; textAlign = Paint.Align.CENTER; typeface = Typeface.DEFAULT_BOLD }
    private val heartPaint = Paint(value).apply { color = 0xFFFF4D5E.toInt() }
    private val sepPaint = Paint().apply { color = 0xFF333333.toInt(); strokeWidth = 2f }
    private var flash: String? = null
    private var flashUntil = 0L

    // ---- vue ----
    private var cx = 0.5      // centre en coordonnées monde
    private var cy = 0.5
    var zoom = 15.0
        private set
    private var minZoom = 8.0
    private var maxZoom = 18.5
    var follow = true
    var headingUp = false
    var ambient = false
        set(v) { field = v; invalidate() }
    private var compassHeading: Float? = null
    private var mapBearing = 0f
    private val ratio = 1.5   // agrandit les tuiles 256 px pour les rendre lisibles sur la montre

    var onQuit: (() -> Unit)? = null
    /** Itinéraire planifié sur la montre validé. */
    var onPlanned: ((List<TP>) -> Unit)? = null

    // ---- planification sur la montre ----
    private var planning = false
    private val planWps = ArrayList<TP>()
    private val planSegs = ArrayList<List<TP>>()
    private var planBusy = false
    private var planTrails = true
    private val planExec = Executors.newSingleThreadExecutor()
    private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF111111.toInt(); strokeWidth = 3f }
    private val wpPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }
    private val wpRing = stroke(0xFF2F5D3A.toInt(), 4f)

    // ---- tuiles ----
    private val cache = object : LruCache<Long, Bitmap>(28 * 1024 * 1024) {
        override fun sizeOf(key: Long, value: Bitmap) = value.byteCount
    }
    private val missing = HashSet<Long>()
    private val pending = HashSet<Long>()
    private val loader = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())

    // ---- peintures ----
    private val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dimPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
        colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setScale(0.35f, 0.35f, 0.35f, 1f) })
    }
    private val bg = 0xFFEDE9DC.toInt()
    private val casing = stroke(0xFFFFFFFF.toInt(), 11f)
    private val routePaint = stroke(0xFFE0218A.toInt(), 7f)
    private val downPaint = stroke(0xFF1C7ED6.toInt(), 7f)
    private val crumbPaint = stroke(0xFF343A40.toInt(), 5f)
    private val crumbCasing = stroke(0xDDFFFFFF.toInt(), 9f)
    private val arrowFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF111111.toInt() }
    private val arrowEdge = stroke(0xFFFFFFFF.toInt(), 4f)
    private val accPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x33111111 }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt(); textSize = 30f; textAlign = Paint.Align.CENTER; typeface = Typeface.DEFAULT_BOLD
    }
    private val smallText = Paint(text).apply { textSize = 22f; typeface = Typeface.DEFAULT }
    private val pill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCC1E1E1E.toInt() }
    private val redPill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xEED62828.toInt() }
    private val greenPill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xEE2F9E44.toInt() }
    private val btnPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE6262626.toInt() }
    private val northPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFD62828.toInt() }
    private val startPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2F9E44.toInt() }
    private val endPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF111111.toInt() }
    private val timeFmt = SimpleDateFormat("HH:mm", Locale.FRANCE)

    private fun stroke(c: Int, w: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = c; style = Paint.Style.STROKE; strokeWidth = w; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }

    // ---- commandes à l'écran ----
    private var controlsUntil = 0L
    private val controlsVisible get() = planning || System.currentTimeMillis() < controlsUntil
    private data class Btn(val id: String, val x: Float, val y: Float, val r: Float)

    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    fun setPack(p: Pack) {
        layers.forEach { it.second.close() }
        pack = p
        basePois = p.pois
        pois = basePois + Marks.asPois()
        // toutes les cartes installées sont assemblées par couche (IGN, OTM…) : la carte de ce paquet
        // d'abord, puis les autres (cartes par région). Un itinéraire synchronisé sans carte s'affiche ainsi.
        val others = runCatching { PackStore.all(context) }.getOrDefault(emptyList()).filter { it.id != p.id && it.layers.isNotEmpty() }
        val keys = (p.layers.map { it.key } + others.flatMap { o -> o.layers.map { it.key } }).distinct()
        layers = keys.mapNotNull { key ->
            val srcs = ArrayList<Triple<PackLayer, BBox?, java.io.File>>()
            p.layers.filter { it.key == key }.forEach { srcs.add(Triple(it, p.bbox, java.io.File(p.dir, it.file))) }
            others.forEach { o -> o.layers.filter { it.key == key }.forEach { srcs.add(Triple(it, o.bbox, java.io.File(o.dir, it.file))) } }
            val opened = srcs.filter { it.third.exists() }.distinctBy { runCatching { it.third.canonicalPath }.getOrDefault(it.third.path) }
                .mapNotNull { s -> runCatching { Triple(s.first, s.second, MbTiles(s.third)) }.getOrNull() }
            if (opened.isEmpty()) null else {
                val f = opened.first().first
                PackLayer(key, f.label, f.file, opened.minOf { it.first.minZ }, opened.maxOf { it.first.maxZ }) to
                    TileSet(opened.map { it.second to it.third })
            }
        }
        layerIdx = 0
        updateZoomLimits()
        val b = p.bbox ?: Geo.bbox(p.route)
        if (p.route.isNotEmpty()) { cx = wx(p.route[0].lon); cy = wy(p.route[0].lat) }
        else if (b != null) { cx = wx((b.west + b.east) / 2); cy = wy((b.north + b.south) / 2) }
        zoom = 15.0.coerceIn(minZoom, maxZoom)
        clearTiles()
        invalidate()
    }

    fun release() {
        loader.shutdownNow()
        planExec.shutdownNow()
        layers.forEach { it.second.close() }
    }

    val layerLabel: String get() = layers.getOrNull(layerIdx)?.first?.label ?: "-"

    private fun updateZoomLimits() {
        val l = layers.getOrNull(layerIdx)?.first ?: return
        minZoom = l.minZ.toDouble()
        maxZoom = l.maxZ + 1.5   // un peu de sur-zoom
    }

    private fun clearTiles() { cache.evictAll(); synchronized(missing) { missing.clear() } }

    // ---- projection ----
    private fun wx(lon: Double) = (lon + 180.0) / 360.0
    private fun wy(lat: Double): Double {
        val l = Math.toRadians(lat.coerceIn(-85.05, 85.05))
        return (1.0 - ln(kotlin.math.tan(l) + 1.0 / cos(l)) / PI) / 2.0
    }
    private val scale get() = 256.0 * ratio * 2.0.pow(zoom)

    // ---- interactions publiques ----
    fun zoomBy(d: Double) {
        zoom = (zoom + d).coerceIn(minZoom, maxZoom)
        invalidate()
    }

    fun recenter() { follow = true; Nav.fix.value?.let { cx = wx(it.lon); cy = wy(it.lat) }; invalidate() }

    fun setCompass(deg: Float?) {
        compassHeading = deg
        if (headingUp || Nav.fix.value != null) invalidate()
    }

    /** Appelé à chaque nouvelle position. */
    fun onFix() {
        Nav.message.value?.let { (t, at) -> if (at > lastMsg) { lastMsg = at; say(t) } }
        val f = Nav.fix.value ?: return
        if (follow) { cx = wx(f.lon); cy = wy(f.lat) }
        invalidate()
    }

    private fun heading(): Float? = Nav.fix.value?.bearing ?: compassHeading

    // ---- dessin ----
    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        SafetyMonitor.prompt.value?.let { drawPrompt(c, w, h, it); return }
        if (confirmStop) { drawConfirmStop(c, w, h); return }
        if (aheadPage && !planning) { drawAheadPage(c, w, h); return }
        if (climbPage && !planning) { drawClimbPage(c, w, h); return }
        if (dataPage && !planning) { drawDataPage(c, w, h); return }
        c.drawColor(if (ambient) 0xFF000000.toInt() else bg)
        mapBearing = if (headingUp) (heading() ?: mapBearing) else 0f
        val s = scale

        c.save()
        c.translate(w / 2, h / 2)
        c.rotate(-mapBearing)
        drawTiles(c, s, hypot(w, h) / 2)
        if (planning) drawPlan(c, s) else drawRoute(c, s)
        drawPosition(c, s)
        c.restore()
        if (planning) {
            val mx = w / 2; val my = h / 2
            c.drawLine(mx - 22, my, mx + 22, my, crossPaint); c.drawLine(mx, my - 22, mx, my + 22, crossPaint)
        }

        drawHud(c, w, h)
        // aucune carte installée pour cette zone : on le dit (sinon le fond vide intrigue)
        if (layers.isEmpty() && !ambient && !controlsVisible) c.drawText("Pas de carte ici", w / 2, h * 0.81f, noMapPaint)
    }

    private val noMapPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF8A8270.toInt(); textAlign = Paint.Align.CENTER; textSize = 13f * resources.displayMetrics.density
    }

    private fun drawTiles(c: Canvas, s: Double, radius: Float) {
        val layer = layers.getOrNull(layerIdx) ?: return
        val maxZ = layer.first.maxZ; val minZ = layer.first.minZ
        val lvl = floor(zoom + 0.3).toInt().coerceIn(minZ, maxZ)
        val n = 1 shl lvl
        val t = s / n                      // taille d'une tuile à l'écran
        val r = radius / s
        val x0 = floor((cx - r) * n).toInt().coerceAtLeast(0)
        val x1 = floor((cx + r) * n).toInt().coerceAtMost(n - 1)
        val y0 = floor((cy - r) * n).toInt().coerceAtLeast(0)
        val y1 = floor((cy + r) * n).toInt().coerceAtMost(n - 1)
        val dst = RectF(); val src = Rect()
        val paint = if (ambient) dimPaint else tilePaint
        for (x in x0..x1) for (y in y0..y1) {
            val left = ((x.toDouble() / n - cx) * s).toFloat()
            val top = ((y.toDouble() / n - cy) * s).toFloat()
            dst.set(left, top, left + t.toFloat() + 0.6f, top + t.toFloat() + 0.6f)
            val bmp = tile(layer.second, lvl, x, y)
            if (bmp != null) { c.drawBitmap(bmp, null, dst, paint); continue }
            // tuile absente : on agrandit une tuile parente déjà chargée
            for (k in 1..5) {
                val pz = lvl - k
                if (pz < minZ) break
                val pb = cache.get(Geo.tileKey(pz, x shr k, y shr k)) ?: continue
                val sub = 256 shr k
                val ox = (x and ((1 shl k) - 1)) * sub
                val oy = (y and ((1 shl k) - 1)) * sub
                src.set(ox, oy, ox + sub, oy + sub)
                c.drawBitmap(pb, src, dst, paint)
                break
            }
        }
    }

    private fun tile(db: TileSet, z: Int, x: Int, y: Int): Bitmap? {
        val key = Geo.tileKey(z, x, y) // une seule couche en cache à la fois (vidé au changement)
        cache.get(key)?.let { return it }
        synchronized(missing) { if (key in missing || key in pending) return null; pending.add(key) }
        val myLayer = layerIdx
        loader.execute {
            val bmp = runCatching { db.tile(z, x, y) }.getOrNull()
            main.post {
                synchronized(missing) { pending.remove(key); if (bmp == null) missing.add(key) }
                if (bmp != null && myLayer == layerIdx) { cache.put(key, bmp); invalidate() }
            }
        }
        return null
    }

    private fun drawRoute(c: Canvas, s: Double) {
        // trace réellement parcourue
        val crumb = synchronized(Nav.breadcrumb) { Nav.breadcrumb.toList() }
        if (crumb.size >= 2) {
            val p = Path()
            crumb.forEachIndexed { i, tp ->
                val x = ((wx(tp.lon) - cx) * s).toFloat(); val y = ((wy(tp.lat) - cy) * s).toFloat()
                if (i == 0) p.moveTo(x, y) else p.lineTo(x, y)
            }
            c.drawPath(p, crumbCasing)
            c.drawPath(p, crumbPaint)
        }
        // points d'intérêt et repères (icône toujours à l'endroit, même carte tournée)
        if (zoom >= 13 && !ambient) pois.forEach { m ->
            val x = ((wx(m.lon) - cx) * s).toFloat(); val y = ((wy(m.lat) - cy) * s).toFloat()
            c.save(); c.translate(x, y); c.rotate(mapBearing)
            c.drawCircle(0f, 0f, 18f, poiBg)
            c.drawText(m.icon, 0f, 9f, poiText)
            c.restore()
        }
        target?.let { (_, la, lo) ->
            val x = ((wx(lo) - cx) * s).toFloat(); val y = ((wy(la) - cy) * s).toFloat()
            c.save(); c.translate(x, y); c.rotate(mapBearing)
            c.drawCircle(0f, -22f, 20f, poiBg); c.drawText("🏁", 0f, -13f, poiText)
            c.restore()
        }
        val r = Nav.route.value ?: return
        if (r !== routeFor) {
            routeFor = r
            routeX = DoubleArray(r.n) { wx(r.lon[it]) }
            routeY = DoubleArray(r.n) { wy(r.lat[it]) }
        }
        val n = r.n
        if (n < 2) return
        // on ne dessine que ce qui reste à faire sur l'étape en cours (aller OU retour)
        val pr = Nav.progress.value
        val from = pr?.index ?: 0
        val leg = pr?.leg ?: 0
        val to = r.legEnds[leg]
        if (to <= from) return
        fun sx(i: Int) = ((routeX[i] - cx) * s).toFloat()
        fun sy(i: Int) = ((routeY[i] - cy) * s).toFloat()
        // point de départ = position projetée sur le tracé
        val t = pr?.t ?: 0.0
        val x0 = ((routeX[from] + (routeX[from + 1] - routeX[from]) * t - cx) * s).toFloat()
        val y0 = ((routeY[from] + (routeY[from + 1] - routeY[from]) * t - cy) * s).toFloat()

        val all = Path().apply { moveTo(x0, y0); for (i in from + 1..to) lineTo(sx(i), sy(i)) }
        c.drawPath(all, casing)
        // tronçons par couleur (montée magenta / descente bleu), du plus loin au plus proche
        // pour que le prochain passage soit dessiné par-dessus en cas de chevauchement
        val runs = ArrayList<Triple<Int, Int, Boolean>>()
        var i = from
        while (i < to) {
            val u = r.up[i]
            val a = i
            while (i < to && r.up[i] == u) i++
            runs.add(Triple(a, i, u))
        }
        for (k in runs.indices.reversed()) {
            val (a, b, u) = runs[k]
            val p = Path()
            if (a == from) p.moveTo(x0, y0) else p.moveTo(sx(a), sy(a))
            for (j in a + 1..b) p.lineTo(sx(j), sy(j))
            c.drawPath(p, if (u) routePaint else downPaint)
        }
        // départ (tant qu'on n'est pas parti) / fin de l'étape
        if (pr == null) { c.drawCircle(sx(0), sy(0), 9f, casing); c.drawCircle(sx(0), sy(0), 8f, startPaint) }
        c.drawCircle(sx(to), sy(to), 10f, casing); c.drawCircle(sx(to), sy(to), 9f, if (r.isReturn) startPaint else endPaint)
    }

    private fun planPoints(): List<TP> = planSegs.flatMapIndexed { i, sg -> if (i == 0) sg else sg.drop(1) }

    private fun drawPlan(c: Canvas, s: Double) {
        val pts = planPoints()
        fun px(p: TP) = ((wx(p.lon) - cx) * s).toFloat()
        fun py(p: TP) = ((wy(p.lat) - cy) * s).toFloat()
        if (pts.size >= 2) {
            val all = Path().apply { moveTo(px(pts[0]), py(pts[0])); for (i in 1 until pts.size) lineTo(px(pts[i]), py(pts[i])) }
            c.drawPath(all, casing)
            val up = Geo.slopeUp(pts)
            var i = 0
            while (i < up.size) {
                val u = up[i]
                val p = Path().apply { moveTo(px(pts[i]), py(pts[i])) }
                while (i < up.size && up[i] == u) { p.lineTo(px(pts[i + 1]), py(pts[i + 1])); i++ }
                c.drawPath(p, if (u) routePaint else downPaint)
            }
        }
        planWps.forEachIndexed { i, p ->
            val fill = when (i) { 0 -> startPaint; planWps.lastIndex -> endPaint; else -> wpPaint }
            c.drawCircle(px(p), py(p), 10f, fill); c.drawCircle(px(p), py(p), 10f, wpRing)
        }
    }

    fun startPlanning() {
        planning = true; follow = false; headingUp = false
        planWps.clear(); planSegs.clear(); planBusy = false
        val f = Nav.fix.value
        if (f != null) { planWps.add(TP(f.lat, f.lon, f.altitude ?: Double.NaN)); say("Départ = ta position") }
        else say("Place la croix, touche +")
        invalidate()
    }

    private fun centerPoint() = TP(Geo.tileYToLat(cy, 0), cx * 360.0 - 180.0)

    private fun planAdd(p: TP) {
        if (planBusy) return
        val prev = planWps.lastOrNull()
        planWps.add(p)
        if (prev == null) { invalidate(); return }
        if (!planTrails) { planSegs.add(listOf(prev, p)); invalidate(); return }
        planBusy = true; invalidate()
        planExec.execute {
            val seg = WearRouter.route(prev, p)
            main.post {
                planBusy = false
                if (!planning) return@post
                if (seg == null) say("Pas de chemin → ligne droite")
                planSegs.add(seg ?: listOf(prev, p))
                invalidate()
            }
        }
    }

    private fun planUndo() {
        if (planBusy || planWps.isEmpty()) return
        if (planSegs.size == planWps.size - 1 && planSegs.isNotEmpty()) planSegs.removeAt(planSegs.lastIndex)
        planWps.removeAt(planWps.lastIndex)
    }

    private fun drawPosition(c: Canvas, s: Double) {
        val f = Nav.fix.value ?: return
        val x = ((wx(f.lon) - cx) * s).toFloat(); val y = ((wy(f.lat) - cy) * s).toFloat()
        // cercle de précision
        val metersPerPx = 40075016.0 * cos(Math.toRadians(f.lat)) / s
        val accR = (f.accuracy / metersPerPx).toFloat()
        if (!ambient && accR > 14) c.drawCircle(x, y, accR.coerceAtMost(400f), accPaint)
        val hd = heading()
        c.save()
        c.translate(x, y)
        if (hd != null) {
            c.rotate(hd)
            val a = Path().apply { moveTo(0f, -24f); lineTo(16f, 16f); lineTo(0f, 7f); lineTo(-16f, 16f); close() }
            c.drawPath(a, arrowEdge); c.drawPath(a, arrowFill)
        } else {
            c.drawCircle(0f, 0f, 13f, arrowEdge); c.drawCircle(0f, 0f, 11f, arrowFill)
        }
        c.restore()
    }

    // un seul rafraîchissement par seconde pour le chrono, quel que soit le nombre de dessins
    private val ticker = Runnable { invalidate() }
    private fun scheduleTick() { main.removeCallbacks(ticker); main.postDelayed(ticker, 1000) }

    private fun fmtDuration(ms: Long): String {
        val t = ms / 1000
        return if (t >= 3600) String.format(Locale.FRANCE, "%d:%02d:%02d", t / 3600, (t % 3600) / 60, t % 60)
        else String.format(Locale.FRANCE, "%d:%02d", t / 60, t % 60)
    }

    private fun stopButtons(w: Float, h: Float) = listOf(
        Btn("go", w * 0.30f, h * 0.68f, w * 0.13f),
        Btn("end", w * 0.70f, h * 0.68f, w * 0.13f),
    )

    private fun drawConfirmStop(c: Canvas, w: Float, h: Float) {
        c.drawColor(0xFF000000.toInt())
        val st = Nav.stats.value
        c.drawText("Terminer la rando ?", w / 2, h * 0.27f, text)
        c.drawText("${Geo.fmtKm(st.walked)} · ${fmtDuration(st.elapsedMs)} · ↗ ${st.ascent.toInt()} m", w / 2, h * 0.38f, smallText)
        c.drawText("🔥 ${st.kcal.toInt()} kcal", w / 2, h * 0.45f + 8f, smallText)
        c.drawText("Elle sera enregistrée.", w / 2, h * 0.51f, label)
        val (go, end) = stopButtons(w, h)
        c.drawCircle(go.x, go.y, go.r, greenBtn); c.drawText("▶", go.x, go.y + 12f, text)
        c.drawCircle(end.x, end.y, end.r, redBtn); c.drawText("■", end.x, end.y + 12f, text)
        c.drawText("Continuer", go.x, go.y + go.r + 30f, label)
        c.drawText("Terminer", end.x, end.y + end.r + 30f, label)
    }

    private fun drawClimbPage(c: Canvas, w: Float, h: Float) {
        c.drawColor(0xFF000000.toInt())
        val r = Nav.route.value
        val cp = r?.climbProfile
        val climbs = r?.climbs ?: emptyList()
        c.drawText("⛰ Montées", w / 2, 50f, smallText)
        if (r == null || climbs.isEmpty()) {
            c.drawText(if (r == null) "Pas d'itinéraire" else "Aucune montée notable", w / 2, h / 2, text)
            c.drawText("(ou tracé sans altitude)", w / 2, h / 2 + 34f, label)
            return
        }
        val d = Nav.progress.value?.done ?: 0.0
        val (cur, next) = Nav.climbState()
        val show = if (cur >= 0) cur else next
        if (show < 0) {
            c.drawText("Plus de montée 🎉", w / 2, h / 2, text)
            return
        }
        val cl = climbs[show]
        val sm = cp!!.smooth
        if (cur >= 0) {
            val left = Climbs.remainingGain(r.cum, sm, cl, d)
            c.drawText("Montée ${cur + 1}/${climbs.size} en cours", w / 2, 84f, label)
            c.drawText("↗ ${left.toInt()} m", w / 2, 132f, Paint(value).apply { textSize = 50f })
            c.drawText("reste ${Geo.fmtKm(cl.endDist - d)} · moy. ${(cl.avgGrade * 100).toInt()} %", w / 2, 166f, smallText)
        } else {
            c.drawText("Prochaine : montée ${show + 1}/${climbs.size}", w / 2, 84f, label)
            c.drawText("dans ${Geo.fmtKm(cl.startDist - d)}", w / 2, 128f, value)
            c.drawText("↗ ${cl.gain.toInt()} m · ${Geo.fmtKm(cl.length)} · ${(cl.avgGrade * 100).toInt()} %", w / 2, 164f, smallText)
        }
        // mini-profil de la montée, coloré selon la pente
        val left = w * 0.14f; val right = w * 0.86f; val top = h * 0.42f; val bot = h * 0.70f
        val minE = cl.startEle - 5; val maxE = cl.endEle.coerceAtLeast(minE + 20) + 5
        fun px(dd: Double) = (left + (dd - cl.startDist) / cl.length.coerceAtLeast(1.0) * (right - left)).toFloat()
        fun py(e: Double) = (bot - (e - minE) / (maxE - minE) * (bot - top)).toFloat()
        val fillP = Paint(Paint.ANTI_ALIAS_FLAG)
        var k = cl.startIdx
        while (k < cl.endIdx) {
            var j = k + 1
            while (j < cl.endIdx && r.cum[j] - r.cum[k] < 50) j++
            val g = (sm[j] - sm[k]) / (r.cum[j] - r.cum[k]).coerceAtLeast(1.0)
            fillP.color = gradeColor(g)
            val pth = Path().apply {
                moveTo(px(r.cum[k]), bot); lineTo(px(r.cum[k]), py(sm[k])); lineTo(px(r.cum[j]), py(sm[j])); lineTo(px(r.cum[j]), bot); close()
            }
            c.drawPath(pth, fillP)
            k = j
        }
        if (cur >= 0) {
            // position actuelle sur le profil
            var i = cl.startIdx
            while (i < cl.endIdx && r.cum[i] < d) i++
            val x = px(d.coerceIn(cl.startDist, cl.endDist)); val y = py(sm[i])
            c.drawCircle(x, y, 9f, arrowEdge); c.drawCircle(x, y, 7f, arrowFill)
        }
        c.drawText("${cl.startEle.toInt()} m", left + 30f, bot + 24f, label)
        c.drawText("${cl.endEle.toInt()} m", right - 30f, top - 6f, label)
        c.drawText("max ${(cl.maxGrade * 100).toInt()} %", w / 2, bot + 24f, label)
        // montées suivantes
        val after = climbs.drop(show + 1).take(2)
        after.forEachIndexed { i, a ->
            c.drawText("${show + i + 2}. ↗ ${a.gain.toInt()} m · ${(a.avgGrade * 100).toInt()} % · à ${Geo.fmtKm(a.startDist - d)}", w / 2, h * 0.80f + i * 28f, label)
        }
        if (!ambient) scheduleTick()
    }

    /** « Tout va bien ? » : gros bouton vert, compte à rebours avant l'alerte aux proches. */
    private fun drawPrompt(c: Canvas, w: Float, h: Float, p: SafetyMonitor.Prompt) {
        c.drawColor(0xFF2B0A0A.toInt())
        val left = ((SafetyMonitor.COUNTDOWN_MS - (System.currentTimeMillis() - p.since)) / 1000).coerceAtLeast(0)
        c.drawText(p.reason, w / 2, h * 0.20f, label)
        c.drawText("Tout va bien ?", w / 2, h * 0.32f, Paint(value).apply { textSize = 38f })
        c.drawCircle(w / 2, h * 0.56f, w * 0.17f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2F9E44.toInt() })
        c.drawText("Oui ✓", w / 2, h * 0.56f + 13f, Paint(value).apply { textSize = 36f })
        val line = when {
            !p.sent -> "Alerte aux proches dans $left s"
            p.noPhone -> "⚠ Téléphone injoignable"
            else -> "Alerte envoyée par SMS"
        }
        c.drawText(line, w / 2, h * 0.80f, Paint(label).apply { color = 0xFFFF8787.toInt() })
        if (p.sent) c.drawText("Touche « Oui » pour l'annuler", w / 2, h * 0.87f, label)
        main.postDelayed({ invalidate() }, 1000)
    }

    /** « À venir » : prochains points du tracé avec distance et heure de passage, autonomie. */
    private fun drawAheadPage(c: Canvas, w: Float, h: Float) {
        c.drawColor(0xFF000000.toInt())
        c.drawText("À venir", w / 2, 50f, smallText)
        val list = if (Nav.route.value == null) emptyList() else Ahead.list(basePois, 4)
        if (list.isEmpty()) c.drawText(if (Nav.route.value == null) "Pas d'itinéraire" else "Rien de notable", w / 2, h * 0.40f, text)
        val name = Paint(text).apply { textSize = 25f; textAlign = Paint.Align.LEFT; isFakeBoldText = true }
        val info = Paint(label).apply { textAlign = Paint.Align.LEFT }
        val r = w / 2
        list.forEachIndexed { i, it ->
            // deux lignes par repère : le nom en entier, puis distance · heure
            val y = h * 0.20f + i * h * 0.145f
            // largeur réellement visible à cette hauteur sur le cadran rond
            fun inset(yy: Float) = (r - kotlin.math.sqrt((r * r - (yy - h / 2) * (yy - h / 2)).coerceAtLeast(0f))) + 14f
            val left = maxOf(inset(y), inset(y + 50f))
            val right = w - left
            val eta = it.eta?.let { e -> timeFmt.format(Date(e)) }
            var n = it.name
            val maxName = right - left - 36f
            while (n.length > 3 && name.measureText(n) > maxName) n = n.dropLast(2) + "…"
            c.drawText(it.icon, left + 14f, y + 24f, smallText)
            c.drawText(n, left + 36f, y + 24f, name)
            c.drawText("dans " + Geo.fmtKm(it.dist) + (eta?.let { e -> " · vers $e" } ?: ""), left + 36f, y + 50f, info)
        }
        // autonomie et météo
        val bat = Battery.percent.takeIf { it >= 0 }?.let { p -> "🔋 $p %" + (Battery.hoursLeft?.let { h -> " · ≈ ${h.toInt()} h" } ?: "") } ?: ""
        val gps = "GPS " + GpsMode.labels[GpsMode.get(context)].lowercase(Locale.FRANCE)
        c.drawText(listOf(bat, gps).filter { it.isNotEmpty() }.joinToString(" · "), w / 2, h * 0.82f, label)
        if (Storm.drop3h >= 2) c.drawText("Pression −${"%.0f".format(Storm.drop3h)} hPa / 3 h", w / 2, h * 0.89f,
            Paint(label).apply { color = if (Storm.drop3h >= 4) 0xFFFF6B6B.toInt() else 0xFFFFC078.toInt() })
        if (!ambient) scheduleTick()
    }

    private fun drawDataPage(c: Canvas, w: Float, h: Float) {
        c.drawColor(0xFF000000.toInt())
        val st = Nav.stats.value
        val p = Nav.progress.value
        val avg = st.avgSpeed
        // ligne du haut courte : l'écran rond coupe les bords
        val top0 = timeFmt.format(Date()) + if (avg > 0) String.format(Locale.FRANCE, " · %.1f km/h", avg * 3.6) else ""
        c.drawText(top0, w / 2, 40f, label)
        val etaMs = Nav.eta()
        val sun = Nav.sun()
        val late = etaMs != null && sun != null && etaMs > sun.first - 10 * 60_000
        val eta = etaMs?.let { timeFmt.format(Date(it)) } ?: "--:--"
        val fields = listOf(
            "Temps" to fmtDuration(st.elapsedMs),
            (if (st.avgBpm > 0) "♥ moy ${st.avgBpm}" else "♥ bpm") to (if (st.bpmFresh) st.bpm.toString() else "--"),
            "Distance" to Geo.fmtKm(st.walked),
            "Altitude" to (st.altitude?.let { "${it.toInt()} m" } ?: "--"),
            "D+ fait" to "${st.ascent.toInt()} m",
            "D- fait" to "${st.descent.toInt()} m",
            "kcal" to "${st.kcal.toInt()}",
            (if (p != null) "Arrivée" else "Coucher ☀") to (if (p != null) eta else sun?.let { timeFmt.format(Date(it.first)) } ?: "--:--"),
        )
        val top = h * 0.10f; val rowH = h * 0.165f
        val v = Paint(value).apply { textSize = 34f }
        val vr = Paint(heartPaint).apply { textSize = 34f }
        for (i in fields.indices) {
            val row = i / 2; val col = i % 2
            val x = if (col == 0) w * 0.31f else w * 0.69f
            val y = top + row * rowH
            c.drawText(fields[i].first, x, y + 22f, label)
            c.drawText(fields[i].second, x, y + 58f, if ((i == 1 && st.bpmFresh) || (i == 7 && late)) vr else v)
        }
        c.drawLine(w / 2, top + 10f, w / 2, top + rowH * 4 - 6f, sepPaint)
        // lumière du jour
        val bottom = when {
            sun == null -> ""
            late -> Nav.turnBackBy()?.takeIf { !Nav.returning && it > System.currentTimeMillis() }
                ?.let { "⚠ Demi-tour avant ${timeFmt.format(Date(it))}" } ?: "⚠ Nuit à ${timeFmt.format(Date(sun.second))}"
            else -> "☀ ${timeFmt.format(Date(sun.first))} · nuit ${timeFmt.format(Date(sun.second))}"
        }
        if (bottom.isNotEmpty()) c.drawText(bottom, w / 2, h * 0.815f, if (late) Paint(label).apply { color = 0xFFFF6B6B.toInt() } else label)
        val tw = smallText.measureText("■ Terminer") + 30f
        c.drawRoundRect(RectF(w / 2 - tw / 2, h * 0.87f, w / 2 + tw / 2, h * 0.87f + 38f), 19f, 19f, redBtn)
        c.drawText("■ Terminer", w / 2, h * 0.87f + 27f, smallText)
        if (!ambient) scheduleTick()
    }

    private fun drawHud(c: Canvas, w: Float, h: Float) {
        val p = Nav.progress.value
        val f = Nav.fix.value
        val cxs = w / 2

        // heure
        c.drawText(timeFmt.format(Date()), cxs, 40f, smallText.apply { color = if (ambient) 0xFFAAAAAA.toInt() else 0xFF222222.toInt() })
        smallText.color = 0xFFFFFFFF.toInt()

        // bandeau d'infos en haut
        val line1: String; val line2: String?
        var bgPaint = pill
        when {
            f == null -> { line1 = "Recherche GPS…"; line2 = null }
            p == null -> { line1 = if (Nav.route.value == null) "Carte seule" else "…"; line2 = layerLabel }
            p.arrived -> { line1 = if (Nav.returning) "De retour !" else "Arrivée !"; line2 = null; bgPaint = greenPill }
            p.isOff -> { line1 = "Hors tracé"; line2 = "${p.offRoute.toInt()} m du tracé"; bgPaint = redPill }
            else -> {
                val r = Nav.route.value
                val prefix = when {
                    Nav.returning -> "⌂ "
                    r != null && r.isOutAndBack -> if (p.leg == 0) "Aller · " else "Retour · "
                    else -> "Reste "
                }
                val t = p.nextTurn
                if (t != null && p.nextTurnDist < 200) {
                    // prochain changement de direction
                    line1 = "${t.arrow}  ${((p.nextTurnDist + 5) / 10).toInt() * 10} m"
                    line2 = if (t.zigzag) "lacets · reste ${Geo.fmtKm(p.legRemaining)}" else "${prefix.trim()} ${Geo.fmtKm(p.legRemaining)}".replace("Reste Reste", "Reste")
                } else {
                    line1 = prefix + Geo.fmtKm(p.legRemaining)
                    line2 = "↗ ${p.legUp.toInt()} m   ↘ ${p.legDown.toInt()} m"
                }
            }
        }
        val fl = flash
        if (fl != null && System.currentTimeMillis() < flashUntil) {
            val tw = smallText.measureText(fl) + 30f
            c.drawRoundRect(RectF(cxs - tw / 2, h * 0.36f, cxs + tw / 2, h * 0.36f + 40f), 20f, 20f, pill)
            c.drawText(fl, cxs, h * 0.36f + 28f, smallText)
            main.postDelayed({ invalidate() }, flashUntil - System.currentTimeMillis() + 50)
        }
        if (!controlsVisible) {
            val tw = maxOf(text.measureText(line1), line2?.let { smallText.measureText(it) } ?: 0f) + 36f
            val top = 52f; val bottom = if (line2 != null) 122f else 96f
            c.drawRoundRect(RectF(cxs - tw / 2, top, cxs + tw / 2, bottom), 26f, 26f, bgPaint)
            c.drawText(line1, cxs, top + 34f, text)
            if (line2 != null) c.drawText(line2, cxs, top + 62f, smallText)
        }

        if (planning) {
            val pts = planPoints()
            val (u, d) = Geo.climb(pts)
            val t1 = if (planBusy) "Calcul…" else Geo.fmtKm(Geo.length(pts))
            val t2 = "↗ ${u.toInt()} m  ↘ ${d.toInt()} m"
            val tw = maxOf(text.measureText(t1), smallText.measureText(t2)) + 36f
            val top = h * 0.22f
            c.drawRoundRect(RectF(cxs - tw / 2, top, cxs + tw / 2, top + 68f), 24f, 24f, pill)
            c.drawText(t1, cxs, top + 30f, text); c.drawText(t2, cxs, top + 58f, smallText)
        }

        // flèche du nord quand la carte tourne
        if (headingUp && !ambient) {
            c.save(); c.translate(w - 70f, 120f); c.rotate(-mapBearing)
            val n = Path().apply { moveTo(0f, -18f); lineTo(9f, 8f); lineTo(-9f, 8f); close() }
            c.drawPath(n, northPaint); c.restore()
        }

        // altitude GPS en bas
        val st = Nav.stats.value
        val alt = st.altitude ?: f?.altitude
        if (!controlsVisible && !ambient) {
            val t = buildString {
                if (st.bpmFresh) append("♥ ").append(st.bpm).append("   ")
                append(fmtDuration(st.elapsedMs))
                if (alt != null) append("   ").append(alt.toInt()).append(" m")
            }
            val tw = smallText.measureText(t) + 24f
            c.drawRoundRect(RectF(cxs - tw / 2, h - 70f, cxs + tw / 2, h - 38f), 16f, 16f, pill)
            c.drawText(t, cxs, h - 46f, smallText)
            scheduleTick()
        }

        if (controlsVisible && !ambient) {
            buttons(w, h).forEach { b ->
                c.drawCircle(b.x, b.y, b.r, btnPaint)
                val label = when (b.id) {
                    "center" -> if (follow) "◉" else "◎"
                    "orient" -> if (headingUp) "▲" else "N"
                    "layer" -> layers.getOrNull(layerIdx)?.first?.key?.uppercase() ?: "-"
                    "quit" -> "✕"
                    "stop" -> "■"
                    "search" -> "🔍"
                    "climb" -> "⛰"
                    "voice" -> if (Nav.voiceOn) "🔊" else "🔇"
                    "home" -> if (Nav.returning) "⌂✕" else "⌂"
                    "zin" -> "+"
                    "zout" -> "−"
                    "plan" -> "✎"
                    "data" -> "♥"
                    "mark" -> "📍"
                    "pquit" -> "✕"
                    "undo" -> "↶"
                    "pmode" -> if (planTrails) "S" else "—"
                    "add" -> "+"
                    "ok" -> "✓"
                    else -> ""
                }
                val tp = if (label.length > 1) smallText else text
                c.drawText(label, b.x, b.y + tp.textSize / 3, tp)
            }
            main.postDelayed({ invalidate() }, controlsUntil - System.currentTimeMillis() + 50)
        }
    }

    /** Bouton retour : affiche (ou ferme) l'écran « Terminer la rando ? ». */
    fun toggleStop() { confirmStop = !confirmStop; invalidate() }

    fun say(msg: String) { flash = msg; flashUntil = System.currentTimeMillis() + 3000; invalidate() }

    private fun buttons(w: Float, h: Float): List<Btn> {
        val r = w * 0.085f
        if (planning) return listOf(
            Btn("pquit", w / 2, h * 0.12f, r),
            Btn("undo", w * 0.13f, h * 0.5f, r),
            Btn("pmode", w * 0.87f, h * 0.5f, r),
            Btn("center", w * 0.27f, h * 0.79f, r),
            Btn("add", w * 0.5f, h * 0.87f, r * 1.15f),
            Btn("ok", w * 0.73f, h * 0.79f, r),
        )
        val list = mutableListOf(
            Btn("stop", w / 2, h * 0.12f, r),
            Btn("data", w / 2, h * 0.31f, r),
            Btn("home", w * 0.28f, h * 0.24f, r),
            Btn("plan", w * 0.72f, h * 0.24f, r),
            Btn("climb", w * 0.14f, h * 0.5f, r),
            Btn("voice", w * 0.86f, h * 0.5f, r),
            Btn("center", w * 0.30f, h * 0.80f, r),
            Btn("orient", w * 0.5f, h * 0.88f, r),
            Btn("mark", w * 0.5f, h * 0.67f, r),
        )
        if (layers.size > 1) list.add(Btn("layer", w * 0.70f, h * 0.80f, r))
        return list
    }

    private fun onButton(id: String) {
        when (id) {
            "center" -> if (planning) { Nav.fix.value?.let { cx = wx(it.lon); cy = wy(it.lat) } } else recenter()
            "orient" -> { headingUp = !headingUp; if (!headingUp) mapBearing = 0f }
            "layer" -> { layerIdx = (layerIdx + 1) % layers.size; updateZoomLimits(); zoom = zoom.coerceIn(minZoom, maxZoom); clearTiles() }
            "zin" -> zoomBy(1.0)
            "zout" -> zoomBy(-1.0)
            "quit" -> onQuit?.invoke()
            "stop" -> { confirmStop = true; controlsUntil = 0; invalidate(); return }
            "search" -> { controlsUntil = 0; onSearch?.invoke(); return }
            "voice" -> {
                Nav.voiceOn = !Nav.voiceOn
                context.getSharedPreferences("nav", Context.MODE_PRIVATE).edit().putBoolean("voice", Nav.voiceOn).apply()
                say(if (Nav.voiceOn) "Guidage vocal activé" else "Guidage vocal coupé")
            }
            "plan" -> startPlanning()
            "data" -> { dataPage = true; controlsUntil = 0; invalidate(); return }
            "climb" -> { climbPage = true; controlsUntil = 0; invalidate(); return }
            "mark" -> {
                val f = Nav.fix.value
                if (f == null) say("Pas encore de position GPS")
                else {
                    val m = Marks.add(f, Nav.stats.value.altitude)
                    pois = basePois + Marks.asPois()
                    say("📍 ${m.name} marqué")
                    performHapticFeedback(android.view.HapticFeedbackConstants.CONFIRM)
                }
            }
            "pquit" -> { planning = false; planWps.clear(); planSegs.clear(); controlsUntil = 0; say("Planification annulée"); return }
            "undo" -> planUndo()
            "pmode" -> { planTrails = !planTrails; say(if (planTrails) "Suivre les sentiers" else "Ligne droite") }
            "add" -> planAdd(centerPoint())
            "ok" -> {
                val pts = planPoints()
                if (planBusy) return
                if (pts.size < 2) { say("Ajoute au moins 2 points"); return }
                planning = false; controlsUntil = 0
                onPlanned?.invoke(pts)
                recenter()
                return
            }
            "home" -> {
                val now = System.currentTimeMillis()
                if (Nav.returning) { Nav.toggleReturn(); say("Retour annulé") }
                else if (now < homeArmedUntil) {
                    homeArmedUntil = 0
                    if (Nav.toggleReturn()) { recenter(); say("Retour au départ") } else say("Pas encore de position GPS")
                } else { homeArmedUntil = now + 3000; say("Retour au départ ? Touche ⌂") }
            }
        }
        controlsUntil = System.currentTimeMillis() + 5000
        invalidate()
    }

    // ---- gestes ----
    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (dataPage || climbPage || aheadPage || SafetyMonitor.prompt.value != null) return true
            follow = false
            // le déplacement à l'écran est tourné de l'angle de la carte
            val a = Math.toRadians(mapBearing.toDouble())
            val rx = dx * cos(a) - dy * sin(a)
            val ry = dx * sin(a) + dy * cos(a)
            cx += rx / scale; cy += ry / scale
            invalidate()
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            // glisser vers le haut depuis le bas de l'écran : page de données
            if (planning || kotlin.math.abs(vy) < 1200 || kotlin.math.abs(vy) < kotlin.math.abs(vx)) return false
            // pages : carte ↑ données ↑ montées (glisser vers le haut), retour en glissant vers le bas
            if (SafetyMonitor.prompt.value != null) return true
            when {
                aheadPage -> if (vy > 0) { aheadPage = false; climbPage = true }
                climbPage -> if (vy > 0) { climbPage = false; dataPage = true } else { climbPage = false; aheadPage = true }
                dataPage -> if (vy < 0) { dataPage = false; climbPage = true } else dataPage = false
                e1 != null && e1.y > height * 0.75f && vy < 0 -> dataPage = true
                else -> return false
            }
            invalidate(); return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            SafetyMonitor.prompt.value?.let {
                // seul le gros bouton « Oui » répond : pas d'annulation par un effleurement accidentel
                if (hypot(e.x - width / 2f, e.y - height * 0.56f) <= width * 0.20f) {
                    SafetyMonitor.dismiss(context)
                    (context.getSystemService(android.app.NotificationManager::class.java))?.cancel(77)
                    say("Content que tout aille bien")
                }
                invalidate(); return true
            }
            if (aheadPage) { aheadPage = false; invalidate(); return true }
            if (confirmStop) {
                val hit = stopButtons(width.toFloat(), height.toFloat()).firstOrNull { hypot(e.x - it.x, e.y - it.y) <= it.r * 1.2f }
                when (hit?.id) {
                    "go" -> { confirmStop = false; invalidate() }
                    "end" -> { confirmStop = false; onQuit?.invoke() }
                }
                return true
            }
            if (climbPage) { climbPage = false; invalidate(); return true }
            if (dataPage) {
                // bouton « Terminer » en bas de la page de données
                if (e.y > height * 0.86f) { dataPage = false; confirmStop = true; invalidate(); return true }
                dataPage = false; invalidate(); return true
            }
            if (controlsVisible) {
                val hit = buttons(width.toFloat(), height.toFloat())
                    .firstOrNull { hypot(e.x - it.x, e.y - it.y) <= it.r * 1.25f }
                if (hit != null) { onButton(hit.id); return true }
                controlsUntil = 0
            } else controlsUntil = System.currentTimeMillis() + 5000
            invalidate()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean { zoomBy(1.0); return true }
    })

    private val scaler = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            zoomBy(ln(d.scaleFactor.toDouble()) / ln(2.0)); return true
        }
    })

    override fun onTouchEvent(e: MotionEvent): Boolean {
        scaler.onTouchEvent(e)
        if (!scaler.isInProgress) gestures.onTouchEvent(e)
        return true
    }

    /** Lunette tournante / couronne : zoom. */
    override fun onGenericMotionEvent(e: MotionEvent): Boolean {
        if (e.action == MotionEvent.ACTION_SCROLL && e.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER)) {
            val v = e.getAxisValue(MotionEvent.AXIS_SCROLL)
            zoomBy(if (v < 0) 0.5 else -0.5)
            return true
        }
        return super.onGenericMotionEvent(e)
    }

    // empêche le « glisser pour fermer » de Wear OS de voler les déplacements de carte
    override fun canScrollHorizontally(direction: Int) = true
}
