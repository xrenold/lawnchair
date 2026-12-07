package app.lawnchair.metro.theme

import android.content.Context
import android.graphics.Paint
import android.util.TypedValue
import app.lawnchair.preferences.PreferenceManager

/**
 * A soft dark glow just under white text and icons drawn over the wallpaper: it lifts them off
 * a busy photo without a visible box. Stronger with "Auto + stronger" legibility.
 */
object Glow {

    enum class Kind(val radiusDp: Float, val alpha: Int) {
        /** Labels, counts and small text. */
        TEXT(4f, 0x73),
        /** Large light text (live tile numbers, group names). */
        BIG(6f, 0x66),
        /** App icons. */
        ICON(5f, 0x66),
    }

    fun strong(context: Context): Boolean = PreferenceManager.getInstance(context).metroLegibility.get() >= 2

    /** Puts the glow on [paint] (or takes it off when [on] is false). */
    fun apply(context: Context, paint: Paint, kind: Kind, on: Boolean, strong: Boolean = strong(context)) {
        if (!on) {
            paint.clearShadowLayer()
            return
        }
        val dm = context.resources.displayMetrics
        val r = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, kind.radiusDp * if (strong) 1.4f else 1f, dm)
        val dy = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 0.75f, dm)
        val a = (kind.alpha * if (strong) 1.35f else 1f).toInt().coerceAtMost(0xCC)
        paint.setShadowLayer(r, 0f, dy, a shl 24)
    }
}
