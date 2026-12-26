package fr.cedric.rando

import android.content.Context
import android.net.Uri
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ElevationGainedRecord
import androidx.health.connect.client.records.ExerciseRoute
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Length
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.ZoneId

const val PATH_HIKE = "/rando-hike/"
const val PATH_HIKE_ACK = "/rando-hikeack/"

/** Point enregistré par la montre ; [baro] = altitude barométrique brute (versions récentes de la montre). */
class HikeSample(val t: Long, val lat: Double, val lon: Double, val alt: Double, val hr: Int, val baro: Double = Double.NaN)

/** Une rando enregistrée par la montre. */
class Hike(val file: File, o: JSONObject) {
    val id: String = o.getString("id")
    val name: String = o.optString("name", "Rando")
    val start: Long = o.optLong("start")
    val end: Long = o.optLong("end")
    val walked: Double = o.optDouble("walked", 0.0)
    val movingMs: Long = o.optLong("movingMs")
    val ascent: Double = o.optDouble("ascent", 0.0)
    val descent: Double = o.optDouble("descent", 0.0)
    val avgBpm: Int = o.optInt("avgBpm")
    val maxBpm: Int = o.optInt("maxBpm")
    val exported: Boolean = o.optBoolean("exported", false)
    val kcal: Int = o.optInt("kcal", 0)
    val corrected: Boolean = o.optBoolean("corrected", false)
    /** Altitude recalée sur le relief (IGN). */
    val altFixed: Boolean = o.optBoolean("altFixed", false)
    /** Déjà passée par le traitement d'arrivée (nom, altitude, itinéraire reconnu). */
    val processed: Boolean = o.optBoolean("processed", false)
    private fun parse(a: JSONArray) = (0 until a.length()).map {
        val p = a.getJSONArray(it)
        HikeSample(p.getLong(0), p.getDouble(1), p.getDouble(2), if (p.isNull(3)) Double.NaN else p.getDouble(3), p.optInt(4),
            if (p.length() > 5 && !p.isNull(5)) p.getDouble(5) else Double.NaN)
    }
    val samples: List<HikeSample> by lazy { parse(o.optJSONArray("samples") ?: JSONArray()) }
    /** Trace GPS d'origine si la trace a été corrigée. */
    val rawSamples: List<HikeSample>? by lazy { o.optJSONArray("samplesRaw")?.let { parse(it) } }
    val durationMs get() = end - start
    /** Points marqués sur la montre pendant la rando. */
    val marks: List<Marker> by lazy {
        val a = o.optJSONArray("marks") ?: JSONArray()
        (0 until a.length()).mapNotNull { i ->
            runCatching { val m = a.getJSONArray(i); Marker(m.getDouble(1), m.getDouble(2), "rdv", m.optString(4, "Point ${i + 1}")) }.getOrNull()
        }
    }

    fun toRoute(): Route = Route(id = "hike-$id", name = name, importedTrack = samples.map { TP(it.lat, it.lon, it.alt) }, markers = marks)
}

object HikeStore {
    /** Incrémenté quand une rando arrive / change. */
    val version = MutableStateFlow(0)

    fun dir(ctx: Context) = File(ctx.filesDir, "hikes").apply { mkdirs() }

    fun all(ctx: Context): List<Hike> = dir(ctx).listFiles { f -> f.name.endsWith(".json") }
        ?.mapNotNull { f -> runCatching { Hike(f, JSONObject(f.readText())) }.getOrNull() }
        ?.sortedByDescending { it.start } ?: emptyList()

    fun get(ctx: Context, id: String): Hike? = File(dir(ctx), "$id.json").takeIf { it.exists() }
        ?.let { f -> runCatching { Hike(f, JSONObject(f.readText())) }.getOrNull() }
        ?: dir(ctx).listFiles { f -> f.name.endsWith(".json") }
        ?.firstNotNullOfOrNull { f -> runCatching { JSONObject(f.readText()).takeIf { it.optString("id") == id }?.let { Hike(f, it) } }.getOrNull() }

    fun delete(ctx: Context, h: Hike) { h.file.delete(); GraphCache.delete(ctx, h.id); version.value++ }

    fun update(h: Hike, change: (JSONObject) -> Unit) {
        val o = JSONObject(h.file.readText()); change(o); h.file.writeText(o.toString())
        version.value++
    }

    fun gpx(h: Hike): String = buildString {
        val iso = java.time.format.DateTimeFormatter.ISO_INSTANT
        append("""<?xml version="1.0" encoding="UTF-8"?>""").append('\n')
        append("""<gpx version="1.1" creator="Carte Rando" xmlns="http://www.topografix.com/GPX/1/1" xmlns:gpxtpx="http://www.garmin.com/xmlschemas/TrackPointExtension/v1">""").append('\n')
        append("<trk><name>").append(h.name.replace("&", "&amp;").replace("<", "&lt;")).append("</name><type>hiking</type><trkseg>\n")
        h.samples.forEach { s ->
            append("""<trkpt lat="${s.lat}" lon="${s.lon}">""")
            if (!s.alt.isNaN()) append("<ele>").append(s.alt).append("</ele>")
            append("<time>").append(iso.format(Instant.ofEpochMilli(s.t))).append("</time>")
            if (s.hr > 0) append("<extensions><gpxtpx:TrackPointExtension><gpxtpx:hr>${s.hr}</gpxtpx:hr></gpxtpx:TrackPointExtension></extensions>")
            append("</trkpt>\n")
        }
        append("</trkseg></trk></gpx>\n")
    }
}

/**
 * Envoi vers Health Connect, que Samsung Health synchronise :
 * séance « Randonnée » avec le parcours GPS, la distance, le D+ et le cardio.
 */
object HealthExport {
    const val ROUTE_PERMISSION = "android.permission.health.WRITE_EXERCISE_ROUTE"

    private val REQUIRED: Set<String> = setOf(
        HealthPermission.getWritePermission(ExerciseSessionRecord::class),
        HealthPermission.getWritePermission(DistanceRecord::class),
        HealthPermission.getWritePermission(ElevationGainedRecord::class),
        HealthPermission.getWritePermission(HeartRateRecord::class),
    )
    private val CALORIES = HealthPermission.getWritePermission(androidx.health.connect.client.records.ActiveCaloriesBurnedRecord::class)
    /** Samsung Health ne relit que les « calories totales brûlées » pour une séance. */
    private val TOTAL_CALORIES = HealthPermission.getWritePermission(androidx.health.connect.client.records.TotalCaloriesBurnedRecord::class)
    val PERMISSIONS: Set<String> = REQUIRED + ROUTE_PERMISSION + CALORIES + TOTAL_CALORIES

    fun available(ctx: Context) = HealthConnectClient.getSdkStatus(ctx) == HealthConnectClient.SDK_AVAILABLE

    suspend fun granted(ctx: Context): Set<String> = runCatching {
        HealthConnectClient.getOrCreate(ctx).permissionController.getGrantedPermissions()
    }.getOrDefault(emptySet())

    suspend fun hasPermissions(ctx: Context) = granted(ctx).containsAll(REQUIRED)
    suspend fun hasAll(ctx: Context) = granted(ctx).containsAll(PERMISSIONS)

    suspend fun export(ctx: Context, h: Hike) {
        if (!available(ctx)) error("Health Connect n'est pas disponible sur ce téléphone")
        val perms = granted(ctx)
        if (!perms.containsAll(REQUIRED)) error("autorise d'abord Carte Rando (bouton « Autoriser Samsung Health »)")
        val client = HealthConnectClient.getOrCreate(ctx)
        val zone = ZoneId.systemDefault()
        val start = Instant.ofEpochMilli(h.start)
        val end = Instant.ofEpochMilli(maxOf(h.end, h.start + 60_000))
        val o1 = zone.rules.getOffset(start); val o2 = zone.rules.getOffset(end)
        val pts = h.samples.filter { it.t in h.start..end.toEpochMilli() }.sortedBy { it.t }

        val route = if (ROUTE_PERMISSION in perms && pts.size >= 2) runCatching {
            ExerciseRoute(pts.map { s ->
                ExerciseRoute.Location(
                    time = Instant.ofEpochMilli(s.t), latitude = s.lat, longitude = s.lon,
                    altitude = if (s.alt.isNaN()) null else Length.meters(s.alt),
                )
            })
        }.getOrNull() else null

        fun session(r: ExerciseRoute?) = ExerciseSessionRecord(
            startTime = start, startZoneOffset = o1, endTime = end, endZoneOffset = o2,
            metadata = Metadata.manualEntry(clientRecordId = "rando-session-${h.id}"),
            exerciseType = ExerciseSessionRecord.EXERCISE_TYPE_HIKING,
            title = h.name,
            notes = "Carte Rando · ${Geo.fmtKm(h.walked)} · D+ ${h.ascent.toInt()} m" + if (h.kcal > 0) " · ${h.kcal} kcal" else "",
            exerciseRoute = r,
        )

        val records = mutableListOf<Record>(session(route))
        if (h.walked > 0) records += DistanceRecord(
            startTime = start, startZoneOffset = o1, endTime = end, endZoneOffset = o2,
            distance = Length.meters(h.walked),
            metadata = Metadata.manualEntry(clientRecordId = "rando-dist-${h.id}"),
        )
        if (h.ascent > 0) records += ElevationGainedRecord(
            startTime = start, startZoneOffset = o1, endTime = end, endZoneOffset = o2,
            elevation = Length.meters(h.ascent),
            metadata = Metadata.manualEntry(clientRecordId = "rando-elev-${h.id}"),
        )
        if (h.kcal > 0 && CALORIES in perms) records += androidx.health.connect.client.records.ActiveCaloriesBurnedRecord(
            startTime = start, startZoneOffset = o1, endTime = end, endZoneOffset = o2,
            energy = androidx.health.connect.client.units.Energy.kilocalories(h.kcal.toDouble()),
            metadata = Metadata.manualEntry(clientRecordId = "rando-kcal-${h.id}"),
        )
        // calories totales = calories actives + métabolisme de base pendant la rando (profil Mifflin-St Jeor)
        if (h.kcal > 0 && TOTAL_CALORIES in perms) {
            val prof = UserProfile.json(ctx)
            val bmrPerDay = 10 * prof.optDouble("w", 75.0) + 6.25 * prof.optDouble("h", 175.0) - 5 * prof.optInt("a", 40) +
                if (prof.optBoolean("m", true)) 5 else -161
            val minutes = java.time.Duration.between(start, end).toMinutes().toDouble()
            records += androidx.health.connect.client.records.TotalCaloriesBurnedRecord(
                startTime = start, startZoneOffset = o1, endTime = end, endZoneOffset = o2,
                energy = androidx.health.connect.client.units.Energy.kilocalories(h.kcal + bmrPerDay / 1440.0 * minutes),
                metadata = Metadata.manualEntry(clientRecordId = "rando-total-kcal-${h.id}"),
            )
        }
        val hr = pts.filter { it.hr in 30..230 }.map { HeartRateRecord.Sample(Instant.ofEpochMilli(it.t), it.hr.toLong()) }
        if (hr.isNotEmpty()) records += HeartRateRecord(
            startTime = start, startZoneOffset = o1, endTime = end, endZoneOffset = o2,
            samples = hr,
            metadata = Metadata.manualEntry(clientRecordId = "rando-hr-${h.id}"),
        )
        try {
            client.insertRecords(records)
        } catch (e: Exception) {
            if (route == null) throw e
            // parcours refusé : on renvoie sans le tracé GPS
            records[0] = session(null)
            client.insertRecords(records)
        }
        HikeStore.update(h) { it.put("exported", true) }
    }
}

/** Reçoit les randos envoyées par la montre. */
class PhoneListenerService : WearableListenerService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onMessageReceived(ev: com.google.android.gms.wearable.MessageEvent) {
        when {
            ev.path == PATH_LIVE -> LiveHike.onMessage(ev.data)
            ev.path == PATH_LIVE_END -> LiveHike.onEnd()
            ev.path.startsWith(WatchSync.PATH_COURSE_ACK) -> {
                if (WatchSync.acks.value.isEmpty() && WatchSync.pending.value.isEmpty()) WatchSync.load(this)
                WatchSync.onAck(this, ev.path.removePrefix(WatchSync.PATH_COURSE_ACK), ev.data)
            }
            ev.path.startsWith(WatchSync.PATH_COURSE_DEL) -> {
                if (WatchSync.acks.value.isEmpty() && WatchSync.pending.value.isEmpty()) WatchSync.load(this)
                WatchSync.onDeletedOnWatch(this, ev.path.removePrefix(WatchSync.PATH_COURSE_DEL))
            }
            ev.path == PATH_ALERT -> SafetyAlert.onAlert(this, ev.data)
            ev.path == PATH_ALERT_CANCEL -> SafetyAlert.onCancel(this)
        }
    }

    /** Randos envoyées par la montre en données synchronisées (livrées dès que le téléphone est à portée). */
    override fun onDataChanged(events: com.google.android.gms.wearable.DataEventBuffer) {
        for (e in events) {
            if (e.type != com.google.android.gms.wearable.DataEvent.TYPE_CHANGED) continue
            val item = e.dataItem
            val path = item.uri.path ?: continue
            if (!path.startsWith(PATH_HIKE)) continue
            val id = path.removePrefix(PATH_HIKE)
            if (id.isEmpty() || id.contains("/") || id.contains("..")) continue
            val bytes = runCatching {
                val asset = com.google.android.gms.wearable.DataMapItem.fromDataItem(item).dataMap.getAsset("json") ?: return@runCatching null
                val fd = com.google.android.gms.tasks.Tasks.await(Wearable.getDataClient(this).getFdForAsset(asset), 60, java.util.concurrent.TimeUnit.SECONDS)
                fd.inputStream.use { it.readBytes() }
            }.getOrNull() ?: continue
            val f = File(HikeStore.dir(this), "$id.json")
            val part = File(f.path + ".part")
            part.writeBytes(bytes)
            importHike(f, part, item.uri.host ?: continue)
        }
    }

    private fun target(channel: ChannelClient.Channel): File? {
        if (!channel.path.startsWith(PATH_HIKE)) return null
        val name = channel.path.removePrefix(PATH_HIKE)
        if (name.contains("/") || name.contains("..") || !name.endsWith(".json")) return null
        return File(HikeStore.dir(this), name)
    }

    override fun onChannelOpened(channel: ChannelClient.Channel) {
        val f = target(channel) ?: return
        Wearable.getChannelClient(this).receiveFile(channel, Uri.fromFile(File(f.path + ".part")), false)
    }

    override fun onInputClosed(channel: ChannelClient.Channel, closeReason: Int, appSpecificErrorCode: Int) {
        val f = target(channel) ?: return
        val part = File(f.path + ".part")
        if (closeReason != ChannelClient.ChannelCallback.CLOSE_REASON_NORMAL || !part.exists()) { part.delete(); return }
        importHike(f, part, channel.nodeId)
    }

    /** Range la rando reçue, l'accuse à la montre, puis l'exporte vers Samsung Health si autorisé. */
    private fun importHike(f: File, part: File, nodeId: String) {
        val ok = runCatching { JSONObject(part.readText()) }.isSuccess
        if (!ok) { part.delete(); return }
        // déjà reçue et traitée (accusé perdu, la montre renvoie) : on garde notre version (nom, altitude, export)
        val already = runCatching { JSONObject(f.readText()).optBoolean("processed") }.getOrDefault(false)
        if (already) {
            part.delete()
            Wearable.getMessageClient(this).sendMessage(nodeId, PATH_HIKE_ACK + f.name.removeSuffix(".json"), ByteArray(0))
            return
        }
        // déjà reçue ? on garde l'état « exporté »
        val wasExported = runCatching { JSONObject(f.readText()).optBoolean("exported") }.getOrDefault(false)
        f.delete(); part.renameTo(f)
        if (wasExported) runCatching { val o = JSONObject(f.readText()); o.put("exported", true); f.writeText(o.toString()) }
        HikeStore.version.value++
        val id = f.name.removeSuffix(".json")
        Wearable.getMessageClient(this).sendMessage(nodeId, PATH_HIKE_ACK + id, ByteArray(0))
        scope.launch {
            // altitude recalée sur le relief, itinéraire reconnu, nom lisible (avant Samsung Health : il reçoit la bonne version)
            runCatching { HikeImport.process(this@PhoneListenerService, f, nodeId) }
            // envoi automatique vers Samsung Health si autorisé
            if (!wasExported) runCatching {
                val h = Hike(f, JSONObject(f.readText()))
                if (HealthExport.hasPermissions(this@PhoneListenerService)) HealthExport.export(this@PhoneListenerService, h)
            }
        }
    }
}
