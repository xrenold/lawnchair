package app.lawnchair.metro.theme

import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import app.lawnchair.metro.data.TileSize

/**
 * The glass tile style (see-through tiles only): the background seen through the tiles is
 * frosted (ParallaxBackgroundView blurs its photo), tiles get a thin highlight along their
 * edges, brightest at the top-left like light catching a bevel, and small tiles are a little
 * darker than big ones, so icons stay legible while big tiles let the photo breathe.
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

    private val unit = LinearGradient(0f, 0f, 1f, 1f, 0x40FFFFFF, 0x08FFFFFF, Shader.TileMode.CLAMP)
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        shader = unit
    }
    private val m = Matrix()

    /** The highlight along the edges of the box (l, t, r, b), [stroke] wide. */
    fun drawEdge(canvas: Canvas, l: Float, t: Float, r: Float, b: Float, stroke: Float) {
        val w = r - l
        val h = b - t
        if (w <= 0f || h <= 0f) return
        m.setScale(w, h)
        m.postTranslate(l, t)
        unit.setLocalMatrix(m)
        edge.strokeWidth = stroke
        val half = stroke / 2f
        canvas.drawRect(l + half, t + half, r - half, b - half, edge)
    }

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
