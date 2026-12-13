package fr.cedric.rando

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.cos

// ---------- Palette « montagne » ----------
val Forest = Color(0xFF2F5D3A)
val ForestDark = Color(0xFF1F3F27)
val Moss = Color(0xFFDCE8D5)
val Sand = Color(0xFFF7F5EF)
val Stone = Color(0xFF6B6F68)
val UpColor = Color(0xFFE0218A)   // montée : magenta
val DownColor = Color(0xFF1C7ED6) // descente : bleu

private val AppColors = lightColorScheme(
    primary = Forest,
    onPrimary = Color.White,
    primaryContainer = Moss,
    onPrimaryContainer = ForestDark,
    secondary = UpColor,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFFBD9EA),
    tertiary = DownColor,
    background = Sand,
    surface = Color.White,
    surfaceVariant = Color(0xFFEEEBE2),
    surfaceContainer = Color(0xFFF2EFE7),
    surfaceContainerLow = Color(0xFFF7F5EF),
    surfaceContainerHigh = Color(0xFFECE8DE),
    outline = Color(0xFFB9B5AA),
)

@Composable
fun RandoTheme(content: @Composable () -> Unit) {
    val base = Typography()
    MaterialTheme(
        colorScheme = AppColors,
        typography = base.copy(
            titleLarge = base.titleLarge.copy(fontWeight = FontWeight.Bold),
            titleMedium = base.titleMedium.copy(fontWeight = FontWeight.SemiBold),
        ),
        shapes = Shapes(
            small = RoundedCornerShape(10.dp),
            medium = RoundedCornerShape(16.dp),
            large = RoundedCornerShape(24.dp),
        ),
        content = content,
    )
}

/** Petite pastille « icône + valeur ». */
@Composable
fun StatChip(icon: String, value: String, modifier: Modifier = Modifier, tint: Color = MaterialTheme.colorScheme.surfaceVariant) {
    Surface(color = tint, shape = RoundedCornerShape(50), modifier = modifier) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(icon, fontSize = 13.sp, maxLines = 1, softWrap = false)
            Spacer(Modifier.width(4.dp))
            Text(value, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
        }
    }
}

@Composable
fun DifficultyBadge(level: Effort.Level, sac: Int = 0) {
    val c = Color(level.color)
    Surface(color = c.copy(alpha = 0.14f), shape = RoundedCornerShape(50)) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(c))
            Spacer(Modifier.width(6.dp))
            Text(level.label + if (sac > 0) " · T$sac" else "", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = c)
        }
    }
}

/** Vignette du tracé (forme + couleurs montée/descente), sans fond de carte. */
@Composable
fun RouteThumbnail(points: List<TP>, modifier: Modifier = Modifier) {
    val prepared = remember(points) {
        val step = maxOf(1, points.size / 300)
        val pts = points.filterIndexed { i, _ -> i % step == 0 || i == points.lastIndex }
        pts to Geo.slopeUp(pts)
    }
    Box(modifier.clip(RoundedCornerShape(14.dp)).background(Moss)) {
        Canvas(Modifier.fillMaxSize().padding(8.dp)) {
            val (pts, up) = prepared
            if (pts.size < 2) return@Canvas
            val b = Geo.bbox(pts) ?: return@Canvas
            val k = cos(Math.toRadians((b.north + b.south) / 2))
            val w = ((b.east - b.west) * k).coerceAtLeast(1e-6)
            val h = (b.north - b.south).coerceAtLeast(1e-6)
            val sc = minOf(size.width / w, size.height / h)
            val ox = (size.width - w * sc) / 2; val oy = (size.height - h * sc) / 2
            fun x(p: TP) = (ox + (p.lon - b.west) * k * sc).toFloat()
            fun y(p: TP) = (oy + (b.north - p.lat) * sc).toFloat()
            val all = Path().apply { moveTo(x(pts[0]), y(pts[0])); for (i in 1 until pts.size) lineTo(x(pts[i]), y(pts[i])) }
            drawPath(all, Color.White, style = Stroke(width = 7f, cap = StrokeCap.Round, join = StrokeJoin.Round))
            var i = 0
            while (i < up.size) {
                val u = up[i]
                val p = Path().apply { moveTo(x(pts[i]), y(pts[i])) }
                while (i < up.size && up[i] == u) { p.lineTo(x(pts[i + 1]), y(pts[i + 1])); i++ }
                drawPath(p, if (u) UpColor else DownColor, style = Stroke(width = 4f, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
            drawCircle(Color(0xFF2F9E44), 6f, Offset(x(pts.first()), y(pts.first())))
            drawCircle(Color(0xFF222222), 6f, Offset(x(pts.last()), y(pts.last())))
        }
    }
}

private val terrainColors = listOf(
    Color(0xFF2F5D3A), Color(0xFF8C6D3F), Color(0xFF6B8E23), Color(0xFF9E9E9E),
    Color(0xFF495057), Color(0xFFB08968), Color(0xFF74C0FC), Color(0xFFADB5BD),
)

/** Barre empilée + légende (types de chemin ou revêtements). */
@Composable
fun TerrainBar(title: String, data: Map<String, Double>) {
    val total = data.values.sum()
    if (total <= 0) return
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(title, style = MaterialTheme.typography.labelLarge, color = Stone)
        Spacer(Modifier.height(4.dp))
        Row(Modifier.fillMaxWidth().height(12.dp).clip(RoundedCornerShape(6.dp))) {
            data.entries.forEachIndexed { i, (_, v) ->
                Box(Modifier.weight((v / total).toFloat().coerceAtLeast(0.001f)).fillMaxSize().background(terrainColors[i % terrainColors.size]))
            }
        }
        Spacer(Modifier.height(4.dp))
        data.entries.forEachIndexed { i, (k, v) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(10.dp).clip(CircleShape).background(terrainColors[i % terrainColors.size]))
                Spacer(Modifier.width(6.dp))
                Text(k, fontSize = 13.sp, modifier = Modifier.weight(1f))
                Text("${Geo.fmtKm(v)} · ${(v * 100 / total).toInt()} %", fontSize = 13.sp, color = Stone)
            }
        }
    }
}

/** Ligne de section discrète. */
@Composable
fun SectionTitle(text: String) {
    Text(text, style = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Stone, letterSpacing = 0.6.sp),
        modifier = Modifier.padding(top = 8.dp, bottom = 4.dp))
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun StatsRow(dist: Double, up: Double, down: Double, hours: Double, level: Effort.Level?, sac: Int) {
    // passe à la ligne si la place manque (grands caractères) au lieu d'écraser les pastilles
    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        StatChip("↔", Geo.fmtKm(dist))
        StatChip("↗", "${up.toInt()} m", tint = UpColor.copy(alpha = 0.12f))
        StatChip("↘", "${down.toInt()} m", tint = DownColor.copy(alpha = 0.12f))
        StatChip("⏱", Effort.fmt(hours))
    }
    if (level != null) {
        Spacer(Modifier.height(6.dp))
        DifficultyBadge(level, sac)
    }
}
