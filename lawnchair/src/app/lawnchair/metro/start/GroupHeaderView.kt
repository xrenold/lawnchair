package app.lawnchair.metro.start

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.text.TextUtils
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import app.lawnchair.metro.data.MetroTile
import app.lawnchair.metro.theme.PaneFonts

/**
 * The top of a group you made on Start: its name in large light letters (Windows 8 style), or,
 * unnamed, a short line. An empty group also shows a dashed space below its header, where tiles
 * can be dropped. Hold it to drag the whole group (its tiles come along); tap it for its menu.
 */
@SuppressLint("ViewConstructor")
class GroupHeaderView(context: Context, override var tile: MetroTile) : View(context), TileHolder {

    override var lifted = false
        set(value) {
            field = value
            alpha = if (value) 0.85f else 1f
            invalidate()
        }
    override val liftBorder: Float get() = 0f
    override var downX = 0f
        private set
    override var downY = 0f
        private set
    override var downRawX = 0f
        private set
    override var downRawY = 0f
        private set
    override var dragHandler: ((MotionEvent) -> Boolean)? = null

    val name: String? get() = if (isAuto) null else tile.title

    /** The invisible mark where a group you made ends and automatic tiles carry on. */
    val isAuto: Boolean get() = tile.isAutoMark

    /** Space an automatic mark leaves (set by the grid: the same as an automatic gap). */
    var autoBand = 0

    /** No tiles yet: the header also shows a drop space of [emptyHeight] below it. */
    var empty = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }
    var emptyHeight = 0

    /** Height of the header itself (above any drop space). */
    val bandHeight: Int get() = when {
        isAuto -> autoBand
        name != null -> dp(56f)
        else -> dp(30f)
    }

    private val namePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = PaneFonts.light
        color = 0xF2FFFFFF.toInt()
        app.lawnchair.metro.theme.Glow.apply(context, this, app.lawnchair.metro.theme.Glow.Kind.BIG, true)
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99FFFFFF.toInt() }
    private val dashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x66FFFFFF
        strokeWidth = dp(1.5f).toFloat()
        pathEffect = DashPathEffect(floatArrayOf(dp(6f).toFloat(), dp(5f).toFloat()), 0f)
    }
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = PaneFonts.regular
        app.lawnchair.metro.theme.Glow.apply(context, this, app.lawnchair.metro.theme.Glow.Kind.TEXT, true)
        color = 0x99FFFFFF.toInt()
        textAlign = Paint.Align.CENTER
    }

    init {
        isClickable = !isAuto
        isLongClickable = !isAuto
        if (isAuto) importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        contentDescription = name?.let { "Group $it" } ?: "Group"
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            downX = event.x
            downY = event.y
            downRawX = event.rawX
            downRawY = event.rawY
        }
        return super.dispatchTouchEvent(event)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        dragHandler?.let { return it(event) }
        if (isAuto) return false // empty Start space, as far as touches go
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        if (isAuto) return
        val band = bandHeight.toFloat()
        val text = name
        if (text != null) {
            namePaint.textSize = sp(26f)
            val shown = TextUtils.ellipsize(text.lowercase(), android.text.TextPaint(namePaint), width - dp(16f).toFloat(), TextUtils.TruncateAt.END)
            canvas.drawText(shown, 0, shown.length, dp(2f).toFloat(), band - dp(14f), namePaint)
        } else {
            // Unnamed: a short line, enough to see the group starts here and to grab it.
            val y = band / 2f
            canvas.drawRect(dp(2f).toFloat(), y - dp(1f), dp(40f).toFloat(), y + dp(1f), linePaint)
        }
        if (empty && emptyHeight > 0) {
            val inset = dashPaint.strokeWidth
            canvas.drawRect(inset, band + inset, width - inset, band + emptyHeight - inset, dashPaint)
            hintPaint.textSize = sp(14f)
            canvas.drawText(
                "empty group · drag tiles here",
                width / 2f,
                band + emptyHeight / 2f - (hintPaint.ascent() + hintPaint.descent()) / 2f,
                hintPaint,
            )
        }
    }

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()
    private fun sp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)
}
