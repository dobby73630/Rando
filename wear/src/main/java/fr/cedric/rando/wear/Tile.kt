package fr.cedric.rando.wear

import android.content.Context
import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.ColorBuilders.argb
import androidx.wear.protolayout.DimensionBuilders.dp
import androidx.wear.protolayout.DimensionBuilders.expand
import androidx.wear.protolayout.DimensionBuilders.sp
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.ModifiersBuilders
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.TimelineBuilders
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileBuilders
import androidx.wear.tiles.TileService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/**
 * Tuile « Carte Rando » : démarrer en un geste depuis le cadran, ou suivre la rando en cours
 * (distance, temps, D+), comme le widget d'activité des montres Garmin.
 */
class RandoTile : TileService() {
    override fun onTileRequest(req: RequestBuilders.TileRequest): ListenableFuture<TileBuilders.Tile> {
        val hiking = Nav.packId != null
        val st = Nav.stats.value
        val title = if (hiking) "Rando en cours" else "Carte Rando"
        val line = if (hiking) "${Geo.fmtKm(st.walked)} · ${fmt(st.elapsedMs)} · ↗ ${st.ascent.toInt()} m"
        else nextRoute(this)?.let { "Itinéraire : $it" } ?: "Rando libre ou itinéraire"
        // le système n'ouvre que les écrans « exportés » : on passe par l'accueil, qui rouvre la carte
        val target = MainActivity::class.java.name
        val root = LayoutElementBuilders.Box.Builder()
            .setWidth(expand()).setHeight(expand())
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .addContent(
                LayoutElementBuilders.Column.Builder()
                    .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
                    .addContent(text("⛰️ $title", 16f, 0xFF8BD17C.toInt(), bold = true))
                    .addContent(LayoutElementBuilders.Spacer.Builder().setHeight(dp(6f)).build())
                    .addContent(text(line, 13f, 0xFFFFFFFF.toInt(), maxLines = 2))
                    .addContent(LayoutElementBuilders.Spacer.Builder().setHeight(dp(12f)).build())
                    .addContent(button(if (hiking) "Ouvrir la carte" else "▶ Démarrer", target))
                    .build(),
            ).build()
        val tile = TileBuilders.Tile.Builder()
            .setResourcesVersion("1")
            .setFreshnessIntervalMillis(if (hiking) 60_000 else 15 * 60_000)
            .setTileTimeline(TimelineBuilders.Timeline.fromLayoutElement(root))
            .build()
        return Futures.immediateFuture(tile)
    }

    override fun onTileResourcesRequest(req: RequestBuilders.ResourcesRequest): ListenableFuture<ResourceBuilders.Resources> =
        Futures.immediateFuture(ResourceBuilders.Resources.Builder().setVersion("1").build())

    private fun text(s: String, size: Float, color: Int, bold: Boolean = false, maxLines: Int = 1) =
        LayoutElementBuilders.Text.Builder()
            .setText(s)
            .setMaxLines(maxLines)
            .setMultilineAlignment(LayoutElementBuilders.TEXT_ALIGN_CENTER)
            .setOverflow(LayoutElementBuilders.TEXT_OVERFLOW_ELLIPSIZE_END)
            .setFontStyle(
                LayoutElementBuilders.FontStyle.Builder().setSize(sp(size)).setColor(argb(color))
                    .setWeight(if (bold) LayoutElementBuilders.FONT_WEIGHT_BOLD else LayoutElementBuilders.FONT_WEIGHT_NORMAL).build(),
            ).build()

    private fun button(label: String, activity: String): LayoutElementBuilders.LayoutElement {
        val click = ModifiersBuilders.Clickable.Builder().setId("open").setOnClick(
            ActionBuilders.LaunchAction.Builder().setAndroidActivity(
                ActionBuilders.AndroidActivity.Builder().setPackageName(packageName).setClassName(activity)
                    .addKeyToExtraMapping("resume", ActionBuilders.AndroidBooleanExtra.Builder().setValue(true).build()).build(),
            ).build(),
        ).build()
        return LayoutElementBuilders.Box.Builder()
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setClickable(click)
                    .setBackground(ModifiersBuilders.Background.Builder().setColor(argb(0xFF2F5D3A.toInt()))
                        .setCorner(ModifiersBuilders.Corner.Builder().setRadius(dp(22f)).build()).build())
                    .setPadding(ModifiersBuilders.Padding.Builder().setStart(dp(18f)).setEnd(dp(18f)).setTop(dp(10f)).setBottom(dp(10f)).build())
                    .build(),
            )
            .addContent(text(label, 15f, 0xFFFFFFFF.toInt(), bold = true))
            .build()
    }

    private fun fmt(ms: Long): String { val m = ms / 60_000; return if (m >= 60) "${m / 60} h ${"%02d".format(m % 60)}" else "$m min" }

    companion object {
        /** Itinéraire le plus récent reçu sur la montre. */
        fun nextRoute(ctx: Context): String? = runCatching {
            PackStore.all(ctx).filter { it.route.isNotEmpty() }.maxByOrNull { it.created }?.name
        }.getOrNull()

        /** Demande au système de redessiner la tuile (début / fin de rando). */
        fun refresh(ctx: Context) { runCatching { getUpdater(ctx).requestUpdate(RandoTile::class.java) } }
    }
}
