package fr.cedric.rando

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.util.Locale

const val PATH_ALERT = "/rando-alert"
const val PATH_ALERT_CANCEL = "/rando-alert-cancel"

/**
 * Alerte de la montre (chute ou immobilité sans réponse) : SMS avec la position aux contacts réglés
 * dans Partage, et notification sur le téléphone. « Je vais bien » sur la montre envoie l'annulation.
 */
object SafetyAlert {
    private fun notify(ctx: Context, title: String, text: String) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(NotificationChannel("safety", "Alertes sécurité", NotificationManager.IMPORTANCE_HIGH))
        nm.notify(31, NotificationCompat.Builder(ctx, "safety")
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(title).setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .build())
    }

    fun onAlert(ctx: Context, data: ByteArray) {
        val o = runCatching { JSONObject(String(data)) }.getOrNull() ?: JSONObject()
        val who = LiveShare.who(ctx).ifBlank { "Je" }
        val reason = o.optString("reason", "Alerte")
        val pos = if (o.has("lat")) String.format(Locale.US, "https://maps.google.com/?q=%.5f,%.5f", o.getDouble("lat"), o.getDouble("lon")) else "position inconnue"
        val body = "⚠️ Alerte Carte Rando : $who ne répond pas ($reason, rando « ${o.optString("name", "Rando")} »). Dernière position : $pos"
        val nums = LiveShare.parseNumbers(LiveShare.numbers(ctx))
        if (nums.isEmpty()) {
            notify(ctx, "⚠️ Alerte de la montre", "$reason — aucun contact réglé dans Partage : personne n'a été prévenu.")
            return
        }
        val r = LiveShare.deliver(ctx, nums, body)
        notify(ctx, "⚠️ Alerte envoyée", if (r.sent) "SMS envoyé à ${nums.joinToString(", ")} : $reason." else (r.message ?: "SMS proposé en notification."))
        ctx.getSharedPreferences("safety", Context.MODE_PRIVATE).edit().putLong("sent", System.currentTimeMillis()).apply()
    }

    fun onCancel(ctx: Context) {
        val sent = ctx.getSharedPreferences("safety", Context.MODE_PRIVATE).getLong("sent", 0L)
        if (System.currentTimeMillis() - sent > 6 * 3600_000L) return
        val who = LiveShare.who(ctx).ifBlank { "Je" }
        val nums = LiveShare.parseNumbers(LiveShare.numbers(ctx))
        if (nums.isNotEmpty()) LiveShare.deliver(ctx, nums, "✅ Fausse alerte : $who va bien.")
        notify(ctx, "✅ Alerte annulée", "La montre indique que tout va bien.")
        ctx.getSharedPreferences("safety", Context.MODE_PRIVATE).edit().remove("sent").apply()
    }
}
