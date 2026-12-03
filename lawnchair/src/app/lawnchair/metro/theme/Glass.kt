package app.lawnchair.metro.theme

import android.graphics.Canvas
import android.graphics.Paint
import app.lawnchair.metro.data.TileSize

/**
 * The glass tile style (see-through tiles only): the background seen through the tiles is
 * frosted (ParallaxBackgroundView blurs its photo), and small tiles are a little darker than
 * big ones, so icons stay legible while big tiles let the photo breathe. (No edge highlight:
 * tried and removed.)
 */
object Glass {

    const val CLEAR = "clear"
    const val GLASS = "glass"

    /** Set when Start is built (the setting recreates Pane when changed). */
    @JvmStatic
    var on = false

    fun enabled(context: android.content.Context): Boolean =
        MetroTheme.background(context) == MetroTheme.BG_WINDOW &&
            app.lawnchair.preferences.PreferenceManager.getInstance(context).metroTileStyle.get() == GLASS

    private val tintPaint = Paint()

    /** Small tiles a touch darker, big ones clearer. */
    fun tintFor(size: TileSize): Int = when (size) {
        TileSize.SMALL -> 0x38
        TileSize.MEDIUM -> 0x1E
        TileSize.WIDE -> 0x0C
        else -> 0
    }

    fun drawTint(canvas: Canvas, size: TileSize, w: Float, h: Float) {
        val a = tintFor(size)
        if (a == 0) return
        tintPaint.color = a shl 24
        canvas.drawRect(0f, 0f, w, h, tintPaint)
    }
}
