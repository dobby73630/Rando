package fr.cedric.rando.wear

import android.app.Activity
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.material.Chip
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.TimeText
import androidx.wear.input.RemoteInputIntentHelper
import org.json.JSONArray
import java.io.File
import java.text.Normalizer

class Place(val name: String, val lat: Double, val lon: Double, val kind: String, val dist: Double)

/** Recherche hors ligne dans l'index de la carte (rues, lieux, commerces…). */
object PlaceSearch {
    private var cacheFile: File? = null
    private var cache: List<Triple<String, String, DoubleArray>> = emptyList() // (nom, nom normalisé, [lat, lon]) + type dans le nom
    private var kinds: List<String> = emptyList()

    fun norm(s: String): String = Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "").replace(Regex("[^a-z0-9 ]"), " ").replace(Regex(" +"), " ").trim()

    private fun load(f: File) {
        if (f == cacheFile) return
        val a = JSONArray(f.readText())
        val names = ArrayList<Triple<String, String, DoubleArray>>(a.length())
        val ks = ArrayList<String>(a.length())
        for (i in 0 until a.length()) {
            val e = a.getJSONArray(i)
            names.add(Triple(e.getString(0), norm(e.getString(0)), doubleArrayOf(e.getDouble(1), e.getDouble(2))))
            ks.add(e.optString(3))
        }
        cache = names; kinds = ks; cacheFile = f
    }

    fun search(f: File, query: String, lat: Double?, lon: Double?): List<Place> {
        load(f)
        val words = norm(query).split(" ").filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        val res = ArrayList<Pair<Int, Place>>()
        cache.forEachIndexed { i, (name, n, ll) ->
            if (words.all { n.contains(it) }) {
                val score = when {
                    n == words.joinToString(" ") -> 0
                    n.split(" ").any { w -> w.startsWith(words.first()) } -> 1
                    else -> 2
                }
                val d = if (lat != null && lon != null) Geo.dist(lat, lon, ll[0], ll[1]) else 0.0
                res.add(score to Place(name, ll[0], ll[1], kinds[i], d))
            }
        }
        return res.sortedWith(compareBy({ it.first }, { it.second.dist })).take(40).map { it.second }
    }
}

/** Écran de recherche : clavier/dictée puis liste des résultats. */
class SearchActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val file = intent.getStringExtra("file")?.let { File(it) }
        setContent { MaterialTheme { SearchScreen(file) { p -> pick(p) } } }
    }

    private fun pick(p: Place) {
        setResult(Activity.RESULT_OK, Intent().putExtra("name", p.name).putExtra("lat", p.lat).putExtra("lon", p.lon))
        finish()
    }
}

@Composable
fun SearchScreen(file: File?, onPick: (Place) -> Unit) {
    var query by remember { mutableStateOf<String?>(null) }
    var results by remember { mutableStateOf<List<Place>>(emptyList()) }
    val keyboard = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val txt = res.data?.let { RemoteInput.getResultsFromIntent(it)?.getCharSequence("q") }?.toString()?.trim()
        if (!txt.isNullOrEmpty()) query = txt
    }
    fun ask() {
        val i = RemoteInputIntentHelper.createActionRemoteInputIntent()
        RemoteInputIntentHelper.putRemoteInputsExtra(i, listOf(RemoteInput.Builder("q").setLabel("Rue, lieu, commerce…").build()))
        RemoteInputIntentHelper.putTitleExtra(i, "Rechercher")
        keyboard.launch(i)
    }
    LaunchedEffect(Unit) { if (file != null) ask() }
    LaunchedEffect(query) {
        val q = query ?: return@LaunchedEffect
        if (file == null) return@LaunchedEffect
        val f = Nav.fix.value
        results = runCatching { PlaceSearch.search(file, q, f?.lat, f?.lon) }.getOrDefault(emptyList())
    }
    Scaffold(timeText = { TimeText() }) {
        ScalingLazyColumn(Modifier.fillMaxSize()) {
            item { Text("🔍 Rechercher", style = MaterialTheme.typography.title3, color = Color(0xFF8BD17C)) }
            if (file == null) item {
                Text(
                    "Pas d'index pour cette carte.\nRenvoie-la depuis le téléphone (v1.1+).",
                    textAlign = TextAlign.Center, style = MaterialTheme.typography.body2, modifier = Modifier.padding(horizontal = 12.dp),
                )
            } else {
                item {
                    Chip(
                        modifier = Modifier.fillMaxWidth(), onClick = { ask() },
                        label = { Text(query ?: "Saisir…") }, icon = { Text("⌨️") },
                        colors = ChipDefaults.secondaryChipColors(),
                    )
                }
                if (query != null && results.isEmpty()) item { Text("Aucun résultat", style = MaterialTheme.typography.caption2) }
                items(results) { p ->
                    Chip(
                        modifier = Modifier.fillMaxWidth(), onClick = { onPick(p) },
                        label = { Text(p.name, maxLines = 2) },
                        secondaryLabel = { Text(p.kind + if (p.dist > 0) " · " + Geo.fmtKm(p.dist) else "", maxLines = 1) },
                        colors = ChipDefaults.chipColors(backgroundColor = Color(0xFF3A3F3A)),
                    )
                }
            }
        }
    }
}
