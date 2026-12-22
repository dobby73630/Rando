package fr.cedric.rando.wear

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.material.Chip
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.TimeText

/** Résumé de fin de rando (comme l'écran de fin d'activité des montres de sport). */
class SummaryActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val e = intent
        val rows = buildList {
            add("Distance" to Geo.fmtKm(e.getDoubleExtra("walked", 0.0)))
            add("Durée" to dur(e.getLongExtra("elapsed", 0)))
            val mv = e.getLongExtra("moving", 0)
            if (mv > 0) add("En mouvement" to dur(mv))
            add("Dénivelé" to "↗ ${e.getDoubleExtra("up", 0.0).toInt()} m  ↘ ${e.getDoubleExtra("down", 0.0).toInt()} m")
            val kcal = e.getIntExtra("kcal", 0); if (kcal > 0) add("Calories" to "$kcal kcal")
            val avg = e.getIntExtra("avgBpm", 0); val max = e.getIntExtra("maxBpm", 0)
            if (avg > 0) add("Cardio" to "moy $avg · max $max")
            val marks = e.getIntExtra("marks", 0); if (marks > 0) add("Points marqués" to "$marks")
        }
        val name = e.getStringExtra("name") ?: "Rando"
        setContent { MaterialTheme { SummaryScreen(name, rows) { finish() } } }
    }

    private fun dur(ms: Long): String {
        val m = ms / 60_000
        return if (m >= 60) "${m / 60} h ${"%02d".format(m % 60)}" else "$m min"
    }
}

@Composable
private fun SummaryScreen(name: String, rows: List<Pair<String, String>>, onOk: () -> Unit) {
    Scaffold(timeText = { TimeText() }) {
        ScalingLazyColumn(Modifier.fillMaxSize()) {
            item { Text("🏁 Rando terminée", style = MaterialTheme.typography.title3, color = Color(0xFF8BD17C)) }
            item { Text(name, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 16.dp)) }
            rows.forEach { (k, v) ->
                item {
                    androidx.compose.foundation.layout.Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp)) {
                        Text(k, fontSize = 12.sp, color = Color(0xFF9E9E9E), textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                        Text(v, fontSize = 18.sp, textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth())
                    }
                }
            }
            item { Text("Envoyée au téléphone dès qu'il est à portée (puis Samsung Health).", fontSize = 11.sp, color = Color(0xFF9E9E9E), textAlign = TextAlign.Center, modifier = Modifier.padding(horizontal = 18.dp)) }
            item {
                Chip(onClick = onOk, label = { Text("OK") }, modifier = Modifier.fillMaxWidth(),
                    colors = ChipDefaults.chipColors(backgroundColor = Color(0xFF2F5D3A)))
            }
        }
    }
}
