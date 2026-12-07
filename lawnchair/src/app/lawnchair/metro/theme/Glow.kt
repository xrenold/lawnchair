package app.lawnchair.metro.theme

import android.content.Context
import android.graphics.Paint
import android.util.TypedValue

/**
 * A soft dark glow just under white text and icons drawn over the wallpaper: it lifts them off
 * a busy photo without a visible box. The same whatever the legibility setting.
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

    /** Puts the glow on [paint] (or takes it off when [on] is false). */
    fun apply(context: Context, paint: Paint, kind: Kind, on: Boolean) {
        if (!on) {
            paint.clearShadowLayer()
            return
        }
        val dm = context.resources.displayMetrics
        val r = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, kind.radiusDp, dm)
        val dy = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 0.75f, dm)
        paint.setShadowLayer(r, 0f, dy, kind.alpha shl 24)
    }
}
