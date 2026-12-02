package fr.cedric.rando.wear

import android.app.Activity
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
import androidx.compose.foundation.background
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.material.Chip
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.TimeText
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

/**
 * Champ de saisie dans l'appli (clavier Samsung) + dictée.
 * Remplace l'écran de saisie générique de Wear OS qui restait noir sur la Galaxy Watch.
 */
@Composable
fun TextEntry(
    title: String, initial: String, placeholder: String,
    onDone: (String) -> Unit, onCancel: (() -> Unit)? = null,
) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var text by remember { mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(initial)) }
    val focus = remember { androidx.compose.ui.focus.FocusRequester() }
    val voice = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val said = res.data?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (!said.isNullOrBlank()) { text = androidx.compose.ui.text.input.TextFieldValue(said); onDone(said) }
    }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    androidx.compose.foundation.layout.Column(
        Modifier.fillMaxSize().padding(horizontal = 22.dp, vertical = 30.dp),
        horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally,
        verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
    ) {
        Text(title, style = MaterialTheme.typography.title3, color = Color(0xFF8BD17C))
        androidx.compose.foundation.layout.Spacer(Modifier.padding(4.dp))
        androidx.compose.foundation.text.BasicTextField(
            value = text, onValueChange = { text = it }, singleLine = true,
            textStyle = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 16.sp),
            cursorBrush = androidx.compose.ui.graphics.SolidColor(Color(0xFF8BD17C)),
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Done),
            keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { if (text.text.isNotBlank()) onDone(text.text.trim()) }),
            modifier = Modifier.fillMaxWidth().focusRequester(focus),
            decorationBox = { inner ->
                androidx.compose.foundation.layout.Box(
                    Modifier.fillMaxWidth()
                        .background(Color(0xFF2B2F2B), androidx.compose.foundation.shape.RoundedCornerShape(18.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    if (text.text.isEmpty()) Text(placeholder, color = Color.Gray)
                    inner()
                }
            },
        )
        androidx.compose.foundation.layout.Row(
            Modifier.padding(top = 10.dp),
            horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp),
        ) {
            androidx.wear.compose.material.Button(
                onClick = {
                    val i = Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                        .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "fr-FR")
                    try { voice.launch(i) } catch (e: Exception) {
                        android.widget.Toast.makeText(ctx, "Dictée indisponible", android.widget.Toast.LENGTH_SHORT).show()
                    }
                },
                colors = androidx.wear.compose.material.ButtonDefaults.secondaryButtonColors(),
            ) { Text("🎤") }
            androidx.wear.compose.material.Button(onClick = { if (text.text.isNotBlank()) onDone(text.text.trim()) }) { Text("OK") }
            if (onCancel != null) androidx.wear.compose.material.Button(
                onClick = onCancel, colors = androidx.wear.compose.material.ButtonDefaults.secondaryButtonColors(),
            ) { Text("✕") }
        }
    }
}

@Composable
fun SearchScreen(file: File?, onPick: (Place) -> Unit) {
    var query by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf(file != null) }
    var results by remember { mutableStateOf<List<Place>>(emptyList()) }
    LaunchedEffect(query) {
        val q = query ?: return@LaunchedEffect
        if (file == null) return@LaunchedEffect
        val f = Nav.fix.value
        results = runCatching { PlaceSearch.search(file, q, f?.lat, f?.lon) }.getOrDefault(emptyList())
    }
    if (editing) {
        TextEntry("🔍 Rechercher", query ?: "", "Rue, lieu, commerce…", onDone = { query = it; editing = false })
        return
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
                        modifier = Modifier.fillMaxWidth(), onClick = { editing = true },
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
