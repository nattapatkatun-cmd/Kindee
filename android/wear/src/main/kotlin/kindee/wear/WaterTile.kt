package kindee.wear

import android.content.ComponentName
import android.content.Context
import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.DimensionBuilders.expand
import androidx.wear.protolayout.LayoutElementBuilders.LayoutElement
import androidx.wear.protolayout.TimelineBuilders.Timeline
import androidx.wear.protolayout.material3.ButtonColors
import androidx.wear.protolayout.material3.ColorScheme
import androidx.wear.protolayout.material3.MaterialScope
import androidx.wear.protolayout.material3.Typography
import androidx.wear.protolayout.material3.buttonGroup
import androidx.wear.protolayout.material3.primaryLayout
import androidx.wear.protolayout.material3.text
import androidx.wear.protolayout.material3.textButton
import androidx.wear.protolayout.material3.textEdgeButton
import androidx.wear.protolayout.modifiers.clickable
import androidx.wear.protolayout.ActionBuilders.launchAction
import androidx.wear.protolayout.modifiers.loadAction
import androidx.wear.protolayout.types.argb
import androidx.wear.protolayout.types.layoutString
import androidx.wear.tiles.Material3TileService
import androidx.wear.tiles.RequestBuilders.TileRequest
import androidx.wear.tiles.TileBuilders.Tile
import androidx.wear.tiles.TileService
import androidx.wear.tiles.tile
import kindee.core.formatThousands
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

val TileColors = ColorScheme(
    primary = 0xFFB794FF.toInt().argb,
    onPrimary = 0xFF1C1033.toInt().argb,
    onSurface = 0xFFFFFFFF.toInt().argb,
)
private val WaterButton = ButtonColors(containerColor = 0xFF1B3A55.toInt().argb, labelColor = 0xFFBFE1FF.toInt().argb)

/** Today's water with buttons that add a drink without opening the app, and a way in to the workout. */
class WaterTile : Material3TileService(allowDynamicTheme = false, defaultColorScheme = TileColors) {
    override suspend fun MaterialScope.tileResponse(requestParams: TileRequest): Tile {
        val context: Context = this@WaterTile
        val repo = (application as KindeeApp).repo
        val cloud = withContext(Dispatchers.Main.immediate) {
            repo.listen()
            val ml = TileTaps(context).take(requestParams.currentState.lastClickableId)
            if (ml != null && repo.state.value.signedIn) repo.addWaterAndWait(ml)
            // Offline with nothing cached this can take long. The total then arrives as an update.
            withTimeoutOrNull(2_500) { repo.state.first { !it.signedIn || it.waterLoaded } } ?: repo.state.value
        }
        return tile(
            timeline = Timeline.fromLayoutElement(
                waterTileLayout(context, cloud, WorkoutStore(context).load() != null, System.currentTimeMillis()),
            ),
            // For drinks logged on the phone, and for the new day at 04:00.
            freshness = 15.minutes,
        )
    }

    companion object {
        fun refresh(context: Context) = TileService.getUpdater(context).requestUpdate(WaterTile::class.java)
    }
}

/** A tile may be asked for again with the same tap, so every drawing of a button gets its own id. */
class TileTaps(context: Context) {
    private val prefs = context.getSharedPreferences("tile", Context.MODE_PRIVATE)

    /** The amount to add, once per id; null when nothing new was pressed. */
    fun take(id: String): Int? {
        val ml = id.takeIf { it.startsWith("water:") }?.split(":")?.getOrNull(1)?.toIntOrNull() ?: return null
        if (prefs.getString("last", null) == id) return null
        prefs.edit().putString("last", id).apply()
        return ml
    }

    companion object {
        fun id(ml: Int, drawnAt: Long) = "water:$ml:$drawnAt"
    }
}

fun MaterialScope.waterTileLayout(context: Context, cloud: CloudState, lifting: Boolean, now: Long): LayoutElement {
    fun open(page: String) = clickable(
        id = "open-$page",
        action = launchAction(
            ComponentName(context, MainActivity::class.java),
            mapOf(MainActivity.EXTRA_OPEN to ActionBuilders.stringExtra(page)),
        ),
    )
    if (!cloud.signedIn) {
        return primaryLayout(
            mainSlot = { text("เข้าสู่ระบบในแอปก่อน".layoutString, typography = Typography.BODY_LARGE, maxLines = 2) },
            bottomSlot = { textEdgeButton(onClick = open(MainActivity.OPEN_WATER)) { text("เปิดแอป".layoutString) } },
        )
    }
    val total = if (cloud.waterLoaded) formatThousands(cloud.waterMl) else "–"
    val goal = cloud.plan?.waterGoalMl?.let { " / ${formatThousands(it)}" }.orEmpty()
    return primaryLayout(
        titleSlot = { text("น้ำ $total$goal ml".layoutString) },
        mainSlot = {
            buttonGroup {
                listOf(250, 500).forEach { ml ->
                    buttonGroupItem {
                        textButton(
                            onClick = clickable(id = TileTaps.id(ml, now), action = loadAction()),
                            width = expand(), height = expand(), colors = WaterButton,
                            labelContent = { text("+$ml".layoutString, typography = Typography.TITLE_LARGE) },
                        )
                    }
                }
            }
        },
        bottomSlot = {
            textEdgeButton(onClick = open(MainActivity.OPEN_PROGRAM)) {
                text((if (lifting) "ยกต่อ" else "ยกเวท").layoutString)
            }
        },
    )
}
