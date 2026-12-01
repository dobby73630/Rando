package fr.cedric.rando

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** État du téléchargement / envoi en cours, observé par l'écran. */
data class JobState(
    val name: String,
    val status: String,
    val progress: Float?,     // null = indéterminé
    val finished: Boolean = false,
    val ok: Boolean = false,
    val resumable: Boolean = false,
)

object PackJob {
    val state = MutableStateFlow<JobState?>(null)
    internal var pending: PackRequest? = null
    /** Dernier envoi, pour pouvoir le reprendre là où il s'est arrêté. */
    internal var last: PackRequest? = null
    val running get() = state.value?.finished == false

    fun start(ctx: Context, req: PackRequest) {
        if (running) return
        pending = req
        state.value = JobState(req.name, "Préparation…", null)
        ContextCompat.startForegroundService(ctx, Intent(ctx, PackService::class.java))
    }

    fun resume(ctx: Context) {
        val r = last ?: return
        start(ctx, r.copy(resume = true))
    }

    fun cancel(ctx: Context) {
        ctx.startService(Intent(ctx, PackService::class.java).setAction(PackService.ACTION_CANCEL))
    }

    fun dismiss() { if (!running) state.value = null }
}

/**
 * Téléchargement des cartes + envoi à la montre dans un service au premier plan :
 * continue quand l'appli est réduite ou l'écran éteint.
 */
class PackService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    private var wake: PowerManager.WakeLock? = null
    private var lastNotif = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH, "Cartes hors ligne", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_DONE, "Cartes prêtes", NotificationManager.IMPORTANCE_DEFAULT))

        if (intent?.action == ACTION_CANCEL) {
            job?.cancel()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_RESUME && job?.isActive != true) {
            nm.cancel(NOTIF_DONE)
            PackJob.last?.let { PackJob.pending = it.copy(resume = true); PackJob.state.value = JobState(it.name, "Reprise…", null) }
        }
        val req = PackJob.pending
        if (req == null || job?.isActive == true) {
            if (job?.isActive != true) stopSelf()
            return START_NOT_STICKY
        }
        PackJob.pending = null
        PackJob.last = req

        ServiceCompat.startForeground(
            this, NOTIF_ID, notif(req.name, "Préparation…", null),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
        )
        wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CarteRando:pack").apply { acquire(2 * 60 * 60 * 1000L) }

        job = scope.launch {
            fun update(status: String, p: Float?) {
                PackJob.state.value = JobState(req.name, status, p)
                val now = System.currentTimeMillis()
                if (now - lastNotif > 700) { lastNotif = now; nm.notify(NOTIF_ID, notif(req.name, status, p)) }
            }
            var final: JobState
            try {
                if (req.resume) update("Reprise…", null)
                val dir = PackBuilder.build(this@PackService, req) { p ->
                    if (p is PackProgress.Download) update("Téléchargement ${p.layer.label} : ${p.done}/${p.total}", p.done.toFloat() / p.total)
                    if (p is PackProgress.Status) update(p.text, p.pct)
                }
                update("Envoi à la montre…", 0f)
                val ok = PackBuilder.send(this@PackService, req.id, dir, req.wifi, req.resume) { p ->
                    when (p) {
                        is PackProgress.Status -> update(p.text, p.pct)
                        is PackProgress.Send -> update("Envoi Bluetooth : ${p.file}", p.pct / 100f)
                        is PackProgress.WaitAck -> update("Attente de la montre…", null)
                        else -> {}
                    }
                }
                final = JobState(
                    req.name,
                    if (ok) "✓ Reçu par la montre." else "Envoyé, mais la montre n'a pas confirmé. Ouvre Carte Rando sur la montre puis réessaie si besoin.",
                    1f, finished = true, ok = ok,
                )
            } catch (e: CancellationException) {
                final = JobState(req.name, "Arrêté. Tu peux reprendre là où ça s'est arrêté.", null, finished = true, resumable = true)
            } catch (e: Exception) {
                final = JobState(req.name, "Interrompu : ${e.message}", null, finished = true, resumable = true)
            }
            PackJob.state.value = final
            finish(final)
        }
        return START_NOT_STICKY
    }

    private fun finish(s: JobState) {
        runCatching { wake?.release() }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(
            NOTIF_DONE,
            NotificationCompat.Builder(this, CH_DONE)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(s.name)
                .setContentText(s.status)
                .setStyle(NotificationCompat.BigTextStyle().bigText(s.status))
                .setContentIntent(openApp())
                .setAutoCancel(true)
                .apply {
                    if (s.resumable) addAction(0, "Reprendre", PendingIntent.getService(
                        this@PackService, 2, Intent(this@PackService, PackService::class.java).setAction(ACTION_RESUME),
                        PendingIntent.FLAG_IMMUTABLE,
                    ))
                }
                .build()
        )
        stopSelf()
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun notif(title: String, text: String, p: Float?): Notification {
        val cancel = PendingIntent.getService(
            this, 1, Intent(this, PackService::class.java).setAction(ACTION_CANCEL), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CH)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(1000, ((p ?: 0f) * 1000).toInt(), p == null)
            .setContentIntent(openApp())
            .addAction(0, "Annuler", cancel)
            .build()
    }

    override fun onDestroy() {
        runCatching { wake?.release() }
        scope.coroutineContext[Job]?.cancel()
        super.onDestroy()
    }

    companion object {
        const val CH = "pack"
        const val CH_DONE = "pack_done"
        const val NOTIF_ID = 7
        const val NOTIF_DONE = 8
        const val ACTION_CANCEL = "cancel"
        const val ACTION_RESUME = "resume"
    }
}
