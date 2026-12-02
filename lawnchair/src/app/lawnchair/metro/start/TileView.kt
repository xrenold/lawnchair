package app.lawnchair.metro.start

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.LauncherActivityInfo
import android.content.pm.LauncherApps
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Shader
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import androidx.core.graphics.ColorUtils
import app.lawnchair.metro.data.MetroTile
import app.lawnchair.metro.data.TileSize
import app.lawnchair.metro.info.CalEvent
import app.lawnchair.metro.info.InfoKind
import app.lawnchair.metro.info.InfoPainter
import app.lawnchair.metro.info.InfoTiles
import app.lawnchair.metro.info.PhotoSlideshow
import app.lawnchair.metro.live.LiveInfo
import app.lawnchair.metro.live.LiveItem
import app.lawnchair.metro.theme.MetroIcons
import app.lawnchair.metro.theme.MetroTheme
import app.lawnchair.preferences.PreferenceManager
import java.util.concurrent.Executors

/**
 * A single Start screen tile: coloured square, centred icon and bottom-left label.
 *
 * Icons prefer the app's monochrome (themed) layer drawn in white, which matches the flat
 * Windows Phone look; apps without one fall back to their normal full-colour icon.
 */
@SuppressLint("ViewConstructor")
class TileView(context: Context, override var tile: MetroTile) : android.widget.FrameLayout(context), TileHolder {

    // ---- The app's widget as one of the tile's faces -------------------------------------------

    /**
     * The app's widget, when this app tile shows one (StartView sets it). With "widget" the
     * widget is the tile's front face and notifications turn it over as usual. With "widget and
     * icon" ([MetroTile.widgetLoop]) the widget and the icon take turns; while there are unread
     * notifications the tile turns between the icon and them, and the widget sits out.
     */
    var widgetView: app.lawnchair.metro.widgets.PaneWidgetHostView? = null
        set(value) {
            if (field === value) return
            field?.let { removeView(it) }
            field = value
            if (value != null) {
                addView(value, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
                value.onContentChanged = { updateWidgetFace() }
                if (width > 0) layoutWidget(width, height)
                applyWidgetColors()
            }
            loopShowsIcon = false
            updateWidgetFace()
            scheduleLoop()
        }

    /** Loop mode: true while the icon side is up (the widget is the other side). */
    private var loopShowsIcon = false

    /** Whether the widget is the face showing now. */
    val showsWidget: Boolean
        get() {
            val v = widgetView ?: return false
            // Until the widget has drawn something, the tile shows its icon (not "Loading…").
            if (!v.hasContent) return false
            if (tile.size == TileSize.SMALL || showingBack) return false
            if (tile.widgetLoop) return !loopShowsIcon && !hasBackFace
            return true
        }

    /** Widget zoom: 1 = the widget gets the tile's real size; less lays it out bigger and shrinks it. */
    private val widgetZoom: Float
        get() = when (tile.widgetScale) {
            0 -> if (MetroTheme.columns(context) >= 6) 0.7f else 0.85f
            else -> tile.widgetScale / 100f
        }

    /**
     * Sizes the widget for the tile: told it has the tile's size divided by the zoom, then scaled
     * to fit. The widget is measured and placed at that size here (see [onMeasure] / [onLayout])
     * rather than through its layout params, which can't change mid-layout.
     */
    private fun layoutWidget(w: Int, h: Int) {
        val v = widgetView ?: return
        val z = widgetZoom
        v.pivotX = 0f
        v.pivotY = 0f
        v.scaleX = z
        v.scaleY = z
        app.lawnchair.metro.widgets.MetroWidgets.updateSize(v, (w / z).toInt(), (h / z).toInt())
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val v = widgetView ?: return
        val z = widgetZoom
        v.measure(
            MeasureSpec.makeMeasureSpec((measuredWidth / z).toInt(), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec((measuredHeight / z).toInt(), MeasureSpec.EXACTLY),
        )
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        widgetView?.let { it.layout(0, 0, it.measuredWidth, it.measuredHeight) }
    }

    /** The app's name over the widget: bottom left, with a soft shade under it so it reads. */
    private val labelShade = Paint()
    private var labelShadeH = -1

    private fun drawWidgetLabel(canvas: Canvas) {
        if (!showsWidget || tile.size == TileSize.SMALL || label.isEmpty()) return
        val w = width.toFloat()
        val h = height.toFloat()
        val shadeH = dp(44f) * k
        if (labelShadeH != shadeH.toInt()) {
            labelShadeH = shadeH.toInt()
            labelShade.shader = android.graphics.LinearGradient(
                0f, 0f, 0f, shadeH, 0, 0x8C000000.toInt(), android.graphics.Shader.TileMode.CLAMP,
            )
        }
        val save = canvas.save()
        canvas.translate(0f, h - shadeH)
        canvas.drawRect(0f, 0f, w, shadeH, labelShade)
        canvas.restoreToCount(save)
        // The same footer as the notification side: the app's icon and name, the count on the right.
        val pad = dp(8f) * k
        labelPaint.textSize = spK(13f, 11f)
        labelPaint.color = Color.WHITE
        val footerIcon = dp(16f) * k
        val baseline = h - pad - labelPaint.descent()
        drawAppIcon(canvas, pad, h - pad - footerIcon, footerIcon, Color.WHITE)
        val labelX = pad + footerIcon + dp(6f) * k
        var countW = 0f
        val count = live?.count ?: 0
        if (count > 0 && live?.isMusic != true) {
            countPaint.textSize = spK(13f, 11f)
            countPaint.color = Color.WHITE
            val t = countLabel(count)
            countW = countPaint.measureText(t) + dp(6f)
            canvas.drawText(t, w - pad - countPaint.measureText(t), baseline, countPaint)
        }
        val text = TextUtils.ellipsize(label, labelPaint, w - labelX - pad - countW, TextUtils.TruncateAt.END)
        canvas.drawText(text, 0, text.length, labelX, baseline, labelPaint)
    }

    private fun updateWidgetFace() {
        val v = widgetView ?: return
        val show = showsWidget
        val vis = if (show) VISIBLE else INVISIBLE
        if (v.visibility != vis) v.visibility = vis
        invalidate()
    }

    /** The widget takes the tile's colour, like a widget tile. */
    fun applyWidgetColors() {
        val v = widgetView ?: return
        v.ownBackground = false
        val seed = if (windowMode && brandColor == 0) MetroTheme.accent(context) else drawColor()
        app.lawnchair.metro.widgets.MetroWidgets.paletteFor(context, seed)?.let {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) v.setColorResources(it)
        }
    }

    private fun drawColor(): Int = if (brandColor != 0) brandColor else MetroTheme.tileColor(context, tile.key, tileColorChoice)

    /** When the widget was last touched: the tile holds still for a while after. */
    private var widgetTouchedAt = 0L
    /** True while a finger is on the widget. */
    private var widgetTouching = false
    private var deferredTurn = Runnable {}

    /**
     * How much longer the widget face must stay put (0 = free to turn): while it's being touched
     * and for 10 seconds after.
     */
    private fun widgetHeldFor(): Long {
        if (!showsWidget) return 0L
        if (lifted) return 1000L
        if (widgetTouching) return 1000L
        return (widgetTouchedAt + 10_000L - System.currentTimeMillis()).coerceAtLeast(0L)
    }
    private val loopRandom = java.util.Random()
    private val loopRunnable = Runnable { loopTurn() }

    private fun scheduleLoop() {
        removeCallbacks(loopRunnable)
        if (widgetView == null || !tile.widgetLoop || !isAttachedToWindow) return
        postDelayed(loopRunnable, 8000L + loopRandom.nextInt(4000))
    }

    /** Loop mode: the widget and the icon take turns (not while notifications are up, or just after a touch). */
    private fun loopTurn() {
        scheduleLoop()
        if (widgetView == null || !tile.widgetLoop || flipping || showingBack || hasBackFace) return
        if (windowVisibility != VISIBLE || !isShown) return
        if (System.currentTimeMillis() - widgetTouchedAt < 10_000L) return
        turn(swap = false) {
            loopShowsIcon = !loopShowsIcon
            updateWidgetFace()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        scheduleLoop()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(loopRunnable)
        removeCallbacks(deferredTurn)
        super.onDetachedFromWindow()
    }

    // Touches on the widget go to the widget; a long press still picks the tile up.
    private var widgetStolen = false
    private val widgetLongPress = Runnable {
        widgetStolen = true
        val now = android.os.SystemClock.uptimeMillis()
        val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
        widgetView?.dispatchTouchEvent(cancel)
        cancel.recycle()
        performLongClick()
    }

    /**
     * Touches on the widget. Tracked here rather than in onInterceptTouchEvent, which stops being
     * called once a list inside the widget starts scrolling (it asks its parents to keep out):
     * the long-press timer must still be cancelled by that scroll. Once a long press has picked
     * the tile up, the rest of the gesture goes to the tile itself (the drag), not the widget.
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (widgetView != null) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    widgetStolen = false
                    removeCallbacks(widgetLongPress)
                    if (showsWidget) {
                        widgetTouching = true
                        widgetTouchedAt = System.currentTimeMillis()
                        downX = ev.x
                        downY = ev.y
                        downRawX = ev.rawX
                        downRawY = ev.rawY
                        postDelayed(widgetLongPress, android.view.ViewConfiguration.getLongPressTimeout().toLong())
                        if (scrollableAt(this, ev.x, ev.y)) parent?.requestDisallowInterceptTouchEvent(true)
                    }
                }
                MotionEvent.ACTION_MOVE -> if (kotlin.math.hypot(ev.rawX - downRawX, ev.rawY - downRawY) >
                    android.view.ViewConfiguration.get(context).scaledTouchSlop
                ) {
                    removeCallbacks(widgetLongPress)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    removeCallbacks(widgetLongPress)
                    if (widgetTouching) {
                        widgetTouching = false
                        widgetTouchedAt = System.currentTimeMillis()
                    }
                }
            }
            if (widgetStolen && ev.actionMasked != MotionEvent.ACTION_DOWN) {
                val r = onTouchEvent(ev)
                if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) widgetStolen = false
                return r
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (!showsWidget) return true // the tile itself takes every touch
        return widgetStolen
    }

    private fun scrollableAt(group: android.view.ViewGroup, x: Float, y: Float): Boolean {
        for (i in group.childCount - 1 downTo 0) {
            val c = group.getChildAt(i)
            if (c.visibility != VISIBLE) continue
            val cx = x + group.scrollX - c.left
            val cy = y + group.scrollY - c.top
            if (cx < 0 || cy < 0 || cx >= c.width || cy >= c.height) continue
            if (c.canScrollVertically(1) || c.canScrollVertically(-1)) return true
            if (c is android.view.ViewGroup && scrollableAt(c, cx, cy)) return true
        }
        return false
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = app.lawnchair.metro.theme.PaneFonts.regular
        textSize = sp(13f)
    }

    /** Icon cropped to its visible artwork, so every app's glyph can be drawn at the same size. */
    private var icon: Bitmap? = null
    private var iconIsMonochrome = false
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val iconRect = RectF()
    var label: CharSequence = ""
        private set

    /** Set by StartView in window mode: the tile is only a light tint over the wallpaper. */
    var windowMode = false

    // ---- Live tile state -------------------------------------------------------------------

    /** Live content for this app (notifications or music), or null. */
    var live: LiveInfo? = null
        set(value) {
            if (field == value) return
            field = value
            backLayouts = null
            if (showingBack && !hasBackFace) {
                // Content went away while showing it: return to the front without animating.
                showingBack = false
                rotationX = 0f
            }
            updateWidgetFace()
            invalidate()
        }

    /** Whether the back (content) face is showing. */
    var showingBack = false
        private set

    /** When this tile last flipped, for the Start screen's flip scheduler. */
    var lastFlipAt = 0L
        private set

    /** How long the back face should stay before flipping home again. */
    var backDwellMs = 7000L

    /** How long the icon side stays before the tile may turn over again. */
    var frontDwellMs = 3500L

    private var flipping = false
    private var flipSpring: SpringAnimation? = null

    /** A back face exists for music always, and for messages when message peeks are allowed. */
    val hasBackFace: Boolean
        get() {
            // Info tiles: only the medium calendar tile turns over, to the next event.
            infoKind?.let { kind ->
                return kind == InfoKind.CALENDAR && tile.size == TileSize.MEDIUM && infoPainter.nextEvent() != null
            }
            val info = live ?: return false
            // Navigation: the next turn, at every size.
            if (info.nav) return info.image != null || info.title != null
            // Album art works at every size, even on small tiles.
            if (info.isMusic) return info.title != null && (tile.size != TileSize.SMALL || info.image != null)
            if (tile.size == TileSize.SMALL) return false
            if (info.ongoing) return info.title != null
            if (!PreferenceManager.getInstance(context).metroMessagePeek.get()) return false
            return info.title != null || info.text != null
        }

    /**
     * Ongoing content (music, a download, navigation…) stays on the tile for as long as it
     * runs instead of flipping back and forth.
     */
    val isPinned: Boolean get() = infoKind == null && live?.ongoing == true && hasBackFace

    /** When a small tile last turned for a rising count (StartView limits how often). */
    var lastCountFlip = 0L
        private set

    /** Count shown during a count turn, until the edge-on moment (-1 = the live count). */
    private var countHold = -1

    /** One turn of a small tile that lands showing the new count. */
    fun flipCount(oldCount: Int) {
        if (flipping) {
            releaseCount()
            return
        }
        lastCountFlip = System.currentTimeMillis()
        countHold = oldCount
        invalidate()
        turn(swap = false) { countHold = -1 }
    }

    /** The content side was put up while you were away: its dwell starts when you look. */
    fun markShownNow(delayMs: Long) {
        lastFlipAt = System.currentTimeMillis() + delayMs
        unseen = false
    }

    /** Showing news that arrived while you weren't looking (dwell restarts when you look). */
    var unseen = false

    /** Turned to news while you weren't looking (or refreshed while already showing it). */
    fun showUnseen() {
        if (!showingBack) showBackNow()
        unseen = true
        invalidate()
    }

    /** Keeps showing [old] as the count until a count turn (or [releaseCount]). */
    fun holdCount(old: Int) {
        countHold = old
        invalidate()
    }

    fun releaseCount() {
        if (countHold < 0) return
        countHold = -1
        invalidate()
    }

    /** Shows the back face at once, without animating (for off-screen tiles). */
    fun showBackNow() {
        if (showingBack || !hasBackFace) return
        if (widgetHeldFor() > 0L) {
            // Being used: turn over properly once it's left alone instead of switching under the finger.
            turn(swap = true)
            return
        }
        showingBack = true
        lastFlipAt = System.currentTimeMillis()
        invalidate()
    }

    // ---- Media controls (wide and large music tiles) ----
    private val controlRects = Array(3) { RectF() }
    private val controlPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val controlPath = android.graphics.Path()
    private var controlGesture = -1

    private val controlsShown: Boolean
        get() = showingBack && live?.isMusic == true && live?.controller != null &&
            (tile.size == TileSize.WIDE || tile.size == TileSize.LARGE || tile.size == TileSize.MEDIUM)

    /** Medium music tiles have room for one control: next. */
    private val onlyNext: Boolean get() = tile.size == TileSize.MEDIUM

    private val countPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = app.lawnchair.metro.theme.PaneFonts.light
    }
    private val headPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = app.lawnchair.metro.theme.PaneFonts.light
    }
    private val bodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = app.lawnchair.metro.theme.PaneFonts.regular
    }
    private val artPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val scrimPaint = Paint()
    private val avatarPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val shaderMatrix = Matrix()
    /** Laid-out text for the back face; rebuilt when content or size changes. */
    private var backLayouts: List<BackRow>? = null
    private var backLayoutsWidth = 0

    private class BackRow(val title: StaticLayout?, val body: StaticLayout?, val image: Bitmap?)

    /**
     * Type and spacing scale for this tile, from its cell size: 1.0 on the 4-column grid,
     * about 0.7 on the 6-column grid, so live content keeps its proportions on both.
     */
    private val k: Float
        get() {
            val cellDp = height.toFloat() / tile.size.rowSpan / resources.displayMetrics.density
            return (cellDp / 99f).coerceIn(0.68f, 1.1f)
        }

    private fun spK(v: Float, min: Float) = maxOf(sp(v) * k, sp(min))


    fun setTileData(newTile: MetroTile) {
        val componentChanged = newTile.component != tile.component
        tile = newTile
        backLayouts = null
        if (showingBack && !hasBackFace) resetFace()
        if (!tile.widgetLoop) loopShowsIcon = false
        if (widgetView != null && width > 0) layoutWidget(width, height)
        applyWidgetColors()
        updateWidgetFace()
        scheduleLoop()
        if (componentChanged) loadIconAsync()
        invalidate()
    }

    fun refreshColors() {
        applyWidgetColors()
        backLayouts = null // text colours are baked into the cached layouts
        invalidate()
    }

    private fun loadIconAsync() {
        val target = tile.component
        val apply = { loaded: MetroIcons.Icon ->
            if (tile.component == target) {
                iconIsMonochrome = loaded.monochrome
                icon = loaded.bitmap
                iconInfo = loaded
                label = loaded.label
                // Weather apps not known by package are recognised by their name.
                if (infoKind == null && tile.isApp) {
                    InfoTiles.kindOf(tile.component.packageName, loaded.label)?.let { infoKind = it }
                }
                contentDescription = loaded.label
                backLayouts = null
                invalidate()
                onIconLoaded?.invoke()
            }
        }
        if (tile.kind == MetroTile.Kind.SHORTCUT) {
            val id = tile.shortcutId ?: return
            MetroIcons.getShortcut(context, target.packageName, id, tile.title) { apply(it) }?.let { apply(it) }
        } else {
            MetroIcons.get(context, target) { apply(it) }?.let { apply(it) }
        }
    }

    /** True while picked up for dragging: a black frame sets it apart from the tiles below. */
    override var lifted = false
        set(value) {
            field = value
            // Picked up (or its menu opened): the press is over, whatever happens to the touch.
            if (value && pressShade > 0f) animatePressShade(0f, 120)
            invalidate()
        }
    private val liftPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.BLACK
    }

    /** Width of the black frame around a lifted tile. */
    override val liftBorder: Float get() = dp(4f)

    /**
     * Landing in 8.1 window mode: 1 = the tile is darkened (lights off), 0 = normal. Fading the
     * tile's opacity shows nothing there (the photo shows through the window either way), so
     * the landing dims the window instead.
     */
    var landingShade = 0f
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }
    private val shadePaint = Paint()

    override fun onDraw(canvas: Canvas) {
        when {
            showingBack && hasBackFace -> drawBack(canvas)
            // The widget draws itself (a child view) on the tile's colour.
            showsWidget -> drawFill(canvas)
            else -> drawFront(canvas)
        }
    }

    /** Press feedback on see-through tiles: 0..1 of a light darkening. */
    private var pressShade = 0f
    private var pressAnim: android.animation.ValueAnimator? = null

    private fun animatePressShade(to: Float, ms: Long) {
        pressAnim?.cancel()
        pressAnim = android.animation.ValueAnimator.ofFloat(pressShade, to).apply {
            duration = ms
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                pressShade = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    /** Back to rest at once (e.g. as the turnstile takes the tapped tile away). */
    fun releasePress() {
        pressAnim?.cancel()
        pressShade = 0f
        animate().cancel()
        scaleX = 1f
        scaleY = 1f
        invalidate()
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        drawWidgetLabel(canvas)
        if (isWindow && app.lawnchair.metro.theme.Glass.on && !lifted) {
            // Glass: light catching the tile's edge, brightest at the top-left.
            app.lawnchair.metro.theme.Glass.drawEdge(canvas, 0f, 0f, width.toFloat(), height.toFloat(), resources.displayMetrics.density)
        }
        if (pressShade > 0f) {
            shadePaint.color = Color.argb((pressShade * 0.28f * 255).toInt(), 0, 0, 0)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), shadePaint)
        }
        if (landingShade > 0f) {
            shadePaint.color = Color.argb((landingShade * 0.4f * 255).toInt(), 0, 0, 0)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), shadePaint)
        }
        if (lifted) {
            val b = liftBorder
            liftPaint.strokeWidth = b
            canvas.drawRect(b / 2f, b / 2f, width - b / 2f, height - b / 2f, liftPaint)
        }
    }

    /**
     * Legibility is handled by dimming the background behind Start (see BackgroundDim). Only
     * "Auto + stronger" adds a barely-there shadow, for the brightest photos, and only where
     * the wallpaper shows through the tile.
     */
    private fun applyShadows(onPhoto: Boolean) {
        if (!onPhoto || PreferenceManager.getInstance(context).metroLegibility.get() < 2) {
            iconPaint.clearShadowLayer()
            labelPaint.clearShadowLayer()
            countPaint.clearShadowLayer()
            return
        }
        val c = 0x40000000
        iconPaint.setShadowLayer(dp(2f), 0f, dp(0.5f), c)
        labelPaint.setShadowLayer(dp(1.5f), 0f, dp(0.5f), c)
        countPaint.setShadowLayer(dp(1.5f), 0f, dp(0.5f), c)
    }

    /**
     * Brand colour for this tile, chosen by Start (0 = use the theme colour). Brand tiles stay
     * solid even in window mode, as third-party tiles with their own colour did on 8.1.
     */
    var brandColor = 0
        set(value) {
            if (field == value) return
            field = value
            backLayouts = null
            invalidate()
        }

    /** Called when the icon (and so the brand colour) has loaded. */
    var onIconLoaded: (() -> Unit)? = null

    /** The app's icon colour info, for brand tiles and the notification panel. */
    var iconInfo: MetroIcons.Icon? = null
        private set

    /** True when this tile is drawn as a window onto the wallpaper (no fill). */
    private val isWindow: Boolean
        get() = windowMode && brandColor == 0 &&
            tileColorChoice.let { it == 0 || it == MetroTile.COLOR_BRAND || it == MetroTile.COLOR_WINDOW }

    /**
     * This tile's colour choice for the current mode. 8.1 window mode keeps its own, so a colour
     * picked there draws the tile solid, while picks from the other modes don't carry over.
     */
    private val tileColorChoice: Int get() = tile.colorFor(windowMode)

    private fun drawFill(canvas: Canvas): Int {
        val base = if (brandColor != 0) brandColor else MetroTheme.tileColor(context, tile.key, tileColorChoice)
        if (!isWindow) {
            fillPaint.color = base
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fillPaint)
        } else if (app.lawnchair.metro.theme.Glass.on) {
            // Glass: small tiles a touch darker for their icons, big ones clearer.
            app.lawnchair.metro.theme.Glass.drawTint(canvas, tile.size, width.toFloat(), height.toFloat())
        }
        applyShadows(isWindow)
        return if (isWindow) Color.WHITE else MetroTheme.onTileColor(base)
    }

    private fun drawFront(canvas: Canvas) {
        if (infoKind != null && drawInfoFront(canvas)) return
        val w = width.toFloat()
        val h = height.toFloat()
        val count = if (countHold >= 0) countHold else live?.count ?: 0
        val onColor = drawFill(canvas)

        labelPaint.textSize = spK(13f, 11.5f)

        // Icon: every glyph gets the same box for a given tile size, measured from its visible
        // artwork, so apps with padded or oversized icons line up with the rest.
        icon?.let { bmp ->
            val showsLabel = tile.size != TileSize.SMALL
            val cell = h / tile.size.rowSpan
            val userScale = PreferenceManager.getInstance(context).metroIconSize.get() / 100f
            val box = when (tile.size) {
                TileSize.SMALL -> cell * 0.42f
                TileSize.LARGE -> cell * 0.62f
                else -> cell * 0.46f
            }.let { b ->
                // Line icons (icon packs like Arcticons) read lighter than filled glyphs: a
                // touch bigger, and never spindly on the small 6-column tiles.
                val pack = iconInfo?.fromPack == true
                val scaled = b * userScale * when {
                    pack -> 1.08f
                    iconIsMonochrome -> 1f
                    else -> 0.9f // full-colour shapes read heavier than glyphs
                }
                if (pack) scaled.coerceAtLeast(dp(20f)) else scaled
            }
            val scale = box / maxOf(bmp.width, bmp.height)
            val iw = bmp.width * scale
            val ih = bmp.height * scale
            // Windows Phone puts the unread count beside the icon, both centred as a pair.
            val countText = if (count > 0 && tile.size != TileSize.SMALL) countLabel(count) else null
            countPaint.textSize = box * 0.62f
            val countW = countText?.let { countPaint.measureText(it) + dp(6f) } ?: 0f
            val cx = w / 2f - countW / 2f
            val cy = h / 2f - if (showsLabel) h * 0.05f else 0f
            iconRect.set(cx - iw / 2f, cy - ih / 2f, cx + iw / 2f, cy + ih / 2f)
            iconPaint.colorFilter = iconFilter(onColor)
            canvas.drawBitmap(bmp, null, iconRect, iconPaint)
            if (countText != null) {
                countPaint.color = onColor
                val fm = countPaint.fontMetrics
                canvas.drawText(countText, iconRect.right + dp(6f), cy - (fm.ascent + fm.descent) / 2f, countPaint)
            }
        }

        // Small tiles: count in the bottom-right corner.
        if (count > 0 && tile.size == TileSize.SMALL) {
            countPaint.textSize = sp(12f)
            countPaint.color = onColor
            val t = countLabel(count)
            canvas.drawText(t, w - dp(5f) - countPaint.measureText(t), h - dp(5f) - countPaint.descent(), countPaint)
        }

        drawLabel(canvas, onColor)
    }

    /** The app's name, bottom-left, hidden on small tiles (as on Windows Phone). */
    private fun drawLabel(canvas: Canvas, onColor: Int) {
        if (tile.size == TileSize.SMALL || label.isEmpty()) return
        labelPaint.textSize = spK(13f, 11.5f)
        val pad = dp(8f)
        labelPaint.color = onColor
        val text = TextUtils.ellipsize(label, labelPaint, width - pad * 2, TextUtils.TruncateAt.END)
        canvas.drawText(text, 0, text.length, pad, height - pad - labelPaint.descent(), labelPaint)
    }

    // ---- Info tiles: calendar, weather, next alarm, photos -------------------------------------

    /** Set by Start for the calendar, weather, clock and photos apps. */
    var infoKind: InfoKind? = null
        set(value) {
            field = value
            invalidate()
        }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (widgetView != null) layoutWidget(w, h)
        updateWidgetFace()
        slideshow?.onSizeChanged()
    }

    private val infoPainter by lazy { InfoPainter(context) }
    private var slideshow: PhotoSlideshow? = null
    private val photoShade = Paint()

    /** Info data changed (or a minute passed): redraw, and keep the slideshow's photos current. */
    fun infoChanged() {
        if (infoKind == InfoKind.PHOTOS) {
            val on = PreferenceManager.getInstance(context).metroPhotoSlideshow.get()
            // Wide tiles show landscape photos first, so less gets cropped.
            val list = if (tile.size == TileSize.WIDE) {
                InfoTiles.photos.sortedByDescending { it in InfoTiles.landscapePhotos }
            } else {
                InfoTiles.photos
            }
            if (on) {
                (slideshow ?: PhotoSlideshow(this).also { slideshow = it }).update(list)
            } else {
                slideshow?.release()
                slideshow = null
            }
        }
        if (showingBack && !hasBackFace) resetFace()
        invalidate()
    }

    /** Draws the info face; returns false to fall back to the normal icon face. */
    private fun drawInfoFront(canvas: Canvas): Boolean {
        val w = width.toFloat()
        val h = height.toFloat()
        when (infoKind) {
            InfoKind.CALENDAR -> {
                val on = drawFill(canvas)
                infoPainter.drawCalendarFront(canvas, w, h, tile.size, k, on)
                drawLabel(canvas, on)
            }
            InfoKind.WEATHER -> {
                if (InfoTiles.weather == null) return false
                val on = drawFill(canvas)
                if (!infoPainter.drawWeather(canvas, w, h, tile.size, k, on)) return false
                drawLabel(canvas, on)
            }
            InfoKind.CLOCK -> {
                val a = InfoTiles.alarm ?: return false
                if (a.time < System.currentTimeMillis()) return false
                val on = drawFill(canvas)
                infoPainter.drawAlarm(canvas, w, h, tile.size, k, on) { c, l, t, size -> drawAppIcon(c, l, t, size, on) }
                drawLabel(canvas, on)
            }
            InfoKind.PHOTOS -> {
                val show = slideshow ?: return false
                if (show.restingOnIcon || !show.draw(canvas, w, h)) return false
                if (tile.size != TileSize.SMALL) {
                    // A soft shade at the bottom so the name reads on any photo.
                    if (photoShadeH != h) {
                        photoShadeH = h
                        photoShade.shader = LinearGradient(0f, h * 0.6f, 0f, h, 0, 0x73000000, Shader.TileMode.CLAMP)
                    }
                    canvas.drawRect(0f, h * 0.6f, w, h, photoShade)
                    drawLabel(canvas, Color.WHITE)
                }
            }
            null -> return false
        }
        return true
    }

    /** The calendar event drawn under (x, y) on a wide or large calendar tile, if any. */
    fun calendarEventAt(x: Float, y: Float): CalEvent? {
        if (infoKind != InfoKind.CALENDAR || showingBack) return null
        if (tile.size != TileSize.WIDE && tile.size != TileSize.LARGE) return null
        return infoPainter.eventHits.firstOrNull { it.first.contains(x, y) }?.second
    }

    /**
     * Back face.
     *  - Music: album art fills the tile, track and artist over a dark fade.
     *  - Messages: newest first. Medium tiles show one message with the sender in light type;
     *    wide and large tiles list several, each with the sender's picture.
     * The bottom row always shows the app's icon and name (and the count), so the tile stays
     * identifiable while flipped.
     */
    private fun drawBack(canvas: Canvas) {
        if (infoKind == InfoKind.CALENDAR) {
            // Medium calendar, content side: the next event, the app's name and today's date.
            val on = drawFill(canvas)
            val h = height.toFloat()
            labelPaint.textSize = spK(13f, 11.5f)
            val footerTop = h - dp(8f) - labelPaint.textSize - dp(6f)
            infoPainter.drawCalendarBack(canvas, width.toFloat(), h, k, on, footerTop)
            drawLabel(canvas, on)
            val day = java.util.Calendar.getInstance().get(java.util.Calendar.DAY_OF_MONTH).toString()
            countPaint.textSize = spK(13f, 11f)
            countPaint.color = on
            canvas.drawText(day, width - dp(8f) - countPaint.measureText(day), h - dp(8f) - labelPaint.descent(), countPaint)
            return
        }
        val info = live ?: return
        if (info.nav) {
            drawNav(canvas, info)
            return
        }
        val w = width.toFloat()
        val h = height.toFloat()
        val pad = dp(10f) * k

        val art = info.image
        if (tile.size == TileSize.SMALL) {
            // Small tile: just the album cover.
            if (art != null) drawCover(canvas, art, 0f, 0f, w, h)
            return
        }
        val onColor: Int
        if (info.isMusic && art != null) {
            drawCover(canvas, art, 0f, 0f, w, h)
            if (musicScrimH != h || musicScrim == null) {
                musicScrimH = h
                musicScrim = LinearGradient(0f, h * 0.4f, 0f, h, 0x00000000, 0xD0000000.toInt(), Shader.TileMode.CLAMP)
            }
            scrimPaint.shader = musicScrim
            canvas.drawRect(0f, h * 0.4f, w, h, scrimPaint)
            onColor = Color.WHITE
        } else {
            onColor = drawFill(canvas)
        }
        headPaint.color = onColor
        bodyPaint.color = onColor
        labelPaint.textSize = spK(13f, 11f)

        // Footer: app icon + name, count on the right.
        val footerIcon = dp(16f) * k
        val footerBaseline = h - pad - labelPaint.descent()
        val footerTop = h - pad - maxOf(footerIcon, labelPaint.textSize)
        drawAppIcon(canvas, pad, h - pad - footerIcon, footerIcon, onColor)
        val labelX = pad + footerIcon + dp(6f) * k
        var countW = 0f
        if (controlsShown) {
            countW = drawControls(canvas, info, w - pad, h - pad - maxOf(footerIcon, labelPaint.textSize) / 2f) + dp(8f)
        } else if (info.count > 0 && !info.isMusic) {
            countPaint.textSize = spK(13f, 11f)
            countPaint.color = onColor
            val t = countLabel(info.count)
            countW = countPaint.measureText(t) + dp(6f)
            canvas.drawText(t, w - pad - countPaint.measureText(t), footerBaseline, countPaint)
        }
        labelPaint.color = onColor
        val labelText = TextUtils.ellipsize(label, labelPaint, w - labelX - pad - countW, TextUtils.TruncateAt.END)
        canvas.drawText(labelText, 0, labelText.length, labelX, footerBaseline, labelPaint)

        // Content area above the footer.
        val contentTop = pad
        val contentBottom = footerTop - dp(8f) * k
        val rows = ensureBackLayouts(info, (w - pad * 2).toInt())
        if (rows.isEmpty()) return

        if (info.ongoing && !info.isMusic) {
            // Download, navigation, call…: what it is, its status, and a progress bar.
            val row = rows.first()
            canvas.save()
            canvas.translate(pad, contentTop)
            row.title?.draw(canvas)
            canvas.translate(0f, (row.title?.height ?: 0).toFloat() + dp(2f) * k)
            row.body?.draw(canvas)
            canvas.restore()
            if (info.progress >= 0f) {
                val barH = dp(4f) * k
                val top = contentBottom - barH
                fillPaint.color = ColorUtils.setAlphaComponent(onColor, 0x40)
                canvas.drawRect(pad, top, w - pad, top + barH, fillPaint)
                fillPaint.color = onColor
                val frac = if (info.progress > 1f) 0.35f else info.progress // indeterminate: a short bar
                canvas.drawRect(pad, top, pad + (w - pad * 2) * frac, top + barH, fillPaint)
            }
            return
        }

        if (info.isMusic) {
            // Bottom-aligned above the footer: track title, then artist.
            val row = rows.first()
            val total = (row.title?.height ?: 0) + (row.body?.height ?: 0)
            canvas.save()
            canvas.translate(pad, contentBottom - total)
            row.title?.draw(canvas)
            canvas.translate(0f, (row.title?.height ?: 0).toFloat())
            row.body?.draw(canvas)
            canvas.restore()
            return
        }

        if (!tile.size.isList) {
            // Medium: one notification at a time; several take turns, sliding up.
            val idx = itemIndex.coerceAtMost(rows.size - 1)
            val travel = contentBottom - contentTop + dp(8f) * k
            canvas.save()
            canvas.clipRect(0f, contentTop - dp(2f), w, contentBottom)
            if (slide < 1f && idx > 0) {
                drawMediumRow(canvas, rows[idx - 1], pad, contentTop - travel * slide, contentBottom - travel * slide, w)
            }
            drawMediumRow(canvas, rows[idx], pad, contentTop + travel * (1f - slide), contentBottom + travel * (1f - slide), w)
            canvas.restore()
            return
        }

        // Wide, extra wide and large: a list of messages with breathing room between them.
        val avatar = rowAvatarSize()
        val gap = dp(12f) * k
        var y = contentTop
        var shown = 0
        for (row in rows) {
            if (shown >= maxListRows()) break
            val textH = (row.title?.height ?: 0) + (row.body?.height ?: 0)
            val rowH = maxOf(if (row.image != null) avatar else 0f, textH.toFloat())
            if (y + rowH > contentBottom) break
            var x = pad
            if (row.image != null) {
                drawCover(canvas, row.image, pad, y + (rowH - avatar) / 2f, pad + avatar, y + (rowH + avatar) / 2f, paint = avatarPaint)
                x += avatar + dp(10f) * k
            }
            canvas.save()
            canvas.translate(x, y + (rowH - textH) / 2f)
            row.title?.draw(canvas)
            canvas.translate(0f, (row.title?.height ?: 0).toFloat())
            row.body?.draw(canvas)
            canvas.restore()
            y += rowH + gap
            shown++
        }
    }

    // ---- Navigation (Google Maps and other turn-by-turn apps) ---------------------------------

    private val navArrowPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private var navKey: String? = null
    private var navStreet: StaticLayout? = null

    /**
     * While navigating: the next turn's arrow (from the app's notification) and the distance to
     * it. Small tiles show just those two; larger tiles add the street and, on wide and large
     * tiles, the time left and arrival.
     */
    private fun drawNav(canvas: Canvas, info: LiveInfo) {
        val on = drawFill(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val arrow = info.image
        // A plain arrow shape takes the tile's text colour; a picture with its own background
        // is drawn as it is.
        val shape = arrow != null && runCatching { Color.alpha(arrow.getPixel(1, 1)) < 40 }.getOrDefault(false)
        if (!shape) {
            navArrowPaint.colorFilter = null
        } else if (navArrowPaint.colorFilter == null || navArrowColor != on) {
            navArrowColor = on
            navArrowPaint.colorFilter = PorterDuffColorFilter(on, PorterDuff.Mode.SRC_IN)
        }
        val distance = info.title?.toString().orEmpty()
        if (tile.size == TileSize.SMALL) {
            val box = minOf(w, h) * 0.46f
            val top = h * 0.14f
            arrow?.let { iconRect.set(w / 2f - box / 2f, top, w / 2f + box / 2f, top + box); canvas.drawBitmap(it, null, iconRect, navArrowPaint) }
            countPaint.textSize = sp(11.5f)
            countPaint.color = on
            val t = TextUtils.ellipsize(distance, countPaint, w - dp(6f), TextUtils.TruncateAt.END)
            canvas.drawText(t, 0, t.length, (w - countPaint.measureText(t, 0, t.length)) / 2f, h - dp(7f) - countPaint.descent(), countPaint)
            return
        }
        val pad = dp(10f) * k
        val cell = h / tile.size.rowSpan
        val box = cell * 0.42f
        arrow?.let { iconRect.set(pad, pad, pad + box, pad + box); canvas.drawBitmap(it, null, iconRect, navArrowPaint) }
        // Distance beside the arrow, large and light.
        headPaint.typeface = app.lawnchair.metro.theme.PaneFonts.light
        headPaint.textSize = spK(24f, 17f)
        headPaint.color = on
        val dx = if (arrow != null) pad + box + dp(8f) * k else pad
        val d = TextUtils.ellipsize(distance, headPaint, w - dx - pad, TextUtils.TruncateAt.END)
        val fm = headPaint.fontMetrics
        canvas.drawText(d, 0, d.length, dx, pad + box / 2f - (fm.ascent + fm.descent) / 2f, headPaint)
        // Street (and, with room, time left / arrival) below, above the name.
        labelPaint.textSize = spK(13f, 11.5f)
        val footerTop = h - pad - labelPaint.textSize
        var y = pad + box + dp(6f) * k
        val street = info.text?.toString()
        if (!street.isNullOrEmpty()) {
            val lines = when (tile.size) { TileSize.LARGE -> 3; TileSize.MEDIUM -> 2; else -> 1 }
            val key = "$street|${(w - pad * 2).toInt()}|$lines|$on"
            if (navKey != key) {
                navKey = key
                bodyPaint.typeface = app.lawnchair.metro.theme.PaneFonts.regular
                bodyPaint.textSize = spK(14f, 11.5f)
                bodyPaint.color = on
                navStreet = layout(street, bodyPaint, (w - pad * 2).toInt().coerceAtLeast(1), lines)
            }
            navStreet?.let { l ->
                if (y + l.height <= footerTop - dp(2f)) {
                    canvas.save()
                    canvas.translate(pad, y)
                    l.draw(canvas)
                    canvas.restore()
                    y += l.height + dp(4f) * k
                }
            }
        }
        val eta = info.subText?.toString()
        if (!eta.isNullOrEmpty() && tile.size != TileSize.MEDIUM) {
            bodyPaint.textSize = spK(12.5f, 11f)
            bodyPaint.color = ColorUtils.setAlphaComponent(on, 0xC8)
            val e = TextUtils.ellipsize(eta, bodyPaint, w - pad * 2, TextUtils.TruncateAt.END)
            val base = y - bodyPaint.ascent()
            if (base + bodyPaint.descent() <= footerTop - dp(2f)) canvas.drawText(e, 0, e.length, pad, base, bodyPaint)
        }
        drawLabel(canvas, on)
    }

    private var navArrowColor = 0

    /** Medium back face content: picture and sender on one line, the message below. */
    private fun drawMediumRow(canvas: Canvas, row: BackRow, pad: Float, top: Float, bottom: Float, w: Float) {
        var y = top
        val avatar = mediumAvatarSize()
        if (row.image != null) {
            drawCover(canvas, row.image, pad, y, pad + avatar, y + avatar, paint = avatarPaint)
            canvas.save()
            canvas.translate(pad + avatar + dp(8f) * k, y + (avatar - (row.title?.height ?: 0)) / 2f)
            row.title?.draw(canvas)
            canvas.restore()
            y += avatar + dp(6f) * k
        } else {
            canvas.save()
            canvas.translate(pad, y)
            row.title?.draw(canvas)
            canvas.restore()
            y += (row.title?.height ?: 0) + dp(3f) * k
        }
        row.body?.let { body ->
            // Whole lines only: never show a line cut in half.
            val room = bottom - y
            var lines = 0
            while (lines < body.lineCount && body.getLineBottom(lines) <= room) lines++
            if (lines > 0) {
                canvas.save()
                canvas.translate(pad, y)
                canvas.clipRect(0f, 0f, w - pad * 2, body.getLineBottom(lines - 1).toFloat())
                body.draw(canvas)
                canvas.restore()
            }
        }
    }

    private fun drawAppIcon(canvas: Canvas, left: Float, top: Float, size: Float, onColor: Int) {
        val bmp = icon ?: return
        val s = size / maxOf(bmp.width, bmp.height)
        val iw = bmp.width * s
        val ih = bmp.height * s
        iconRect.set(left + (size - iw) / 2f, top + (size - ih) / 2f, left + (size + iw) / 2f, top + (size + ih) / 2f)
        iconPaint.colorFilter = iconFilter(onColor)
        canvas.drawBitmap(bmp, null, iconRect, iconPaint)
    }

    /** Glyphs take [onColor]; icon pack icons keep their colours unless they'd vanish on the tile. */
    private fun iconFilter(onColor: Int): android.graphics.ColorFilter? {
        val info = iconInfo
        val bg = if (isWindow) null else if (brandColor != 0) brandColor else MetroTheme.tileColor(context, tile.key, tileColorChoice)
        // Reused while nothing changes, instead of a new filter on every frame.
        if (filterValid && filterOn == onColor && filterBg == bg && filterIcon === info) return filterCached
        filterCached = if (info == null) {
            if (iconIsMonochrome) PorterDuffColorFilter(onColor, PorterDuff.Mode.SRC_IN) else null
        } else {
            info.filterFor(bg, onColor)
        }
        filterOn = onColor
        filterBg = bg
        filterIcon = info
        filterValid = true
        return filterCached
    }

    private var filterValid = false
    private var filterOn = 0
    private var filterBg: Int? = null
    private var filterIcon: MetroIcons.Icon? = null
    private var filterCached: android.graphics.ColorFilter? = null
    private var photoShadeH = -1f
    private var musicScrimH = -1f
    private var musicScrim: LinearGradient? = null
    /** A few recent shaders (album art, avatars), bounded so old pictures can be freed. */
    private val shaders = object : java.util.LinkedHashMap<Bitmap, BitmapShader>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Bitmap, BitmapShader>?) = size > 6
    }

    /** Reloads the icon (icon pack or Material You colours changed). */
    fun reloadIcon() = loadIconAsync()

    private fun mediumAvatarSize() = dp(34f) * k

    /** At most this many messages, so rows never crowd each other. */
    private fun maxListRows() = when (tile.size) {
        TileSize.LARGE -> if (k < 0.9f) 3 else 4
        else -> if (k < 0.9f) 1 else 2
    }

    private fun rowAvatarSize() = (if (tile.size == TileSize.LARGE) dp(40f) else dp(36f)) * k

    private fun ensureBackLayouts(info: LiveInfo, width: Int): List<BackRow> {
        val wInt = width.coerceAtLeast(1)
        backLayouts?.let { if (backLayoutsWidth == wInt) return it }
        backLayoutsWidth = wInt

        // Secondary text (the message under a sender) is slightly dimmer, for hierarchy.
        val dim = ColorUtils.setAlphaComponent(bodyPaint.color, 0xC8)
        val rows: List<BackRow> = if (info.isMusic) {
            headPaint.typeface = app.lawnchair.metro.theme.PaneFonts.semibold
            headPaint.textSize = spK(if (tile.size == TileSize.MEDIUM) 15f else 17f, 12.5f)
            bodyPaint.typeface = app.lawnchair.metro.theme.PaneFonts.regular
            bodyPaint.textSize = spK(13f, 11f)
            bodyPaint.color = dim
            listOf(
                BackRow(
                    info.title?.let { layout(it, headPaint, wInt, 2) },
                    info.text?.let { layout(it, bodyPaint, wInt, 1) },
                    null,
                ),
            )
        } else if (info.ongoing) {
            headPaint.typeface = app.lawnchair.metro.theme.PaneFonts.light
            headPaint.textSize = spK(17f, 13f)
            bodyPaint.typeface = app.lawnchair.metro.theme.PaneFonts.regular
            bodyPaint.textSize = spK(13f, 11f)
            bodyPaint.color = dim
            listOf(
                BackRow(
                    info.title?.let { layout(it, headPaint, wInt, 2) },
                    info.text?.let { layout(it, bodyPaint, wInt, if (tile.size == TileSize.LARGE) 4 else 2) },
                    null,
                ),
            )
        } else if (!tile.size.isList) {
            // A person (picture beside the name) keeps the big light name. A plain headline
            // (an app's own notification, like a bill reminder) is Semilight, so it outweighs
            // the message under it; the message is a touch dimmer, as on the other faces.
            bodyPaint.typeface = app.lawnchair.metro.theme.PaneFonts.regular
            bodyPaint.textSize = spK(13f, 11f)
            bodyPaint.color = dim
            val items = info.items.take(3).ifEmpty { listOf(LiveItem(info.title, info.text, info.image, 0L)) }
            items.map { item ->
                val pic = item.image ?: info.image
                val titleWidth = if (pic != null) (wInt - mediumAvatarSize() - dp(8f) * k).toInt() else wInt
                // Each row gets its own paint copy: StaticLayout keeps the paint it was made with.
                val titlePaint = TextPaint(headPaint).apply {
                    if (pic != null) {
                        typeface = app.lawnchair.metro.theme.PaneFonts.light
                        textSize = spK(17f, 13f)
                    } else {
                        typeface = app.lawnchair.metro.theme.PaneFonts.semilight
                        textSize = spK(16f, 12.5f)
                    }
                }
                BackRow(
                    item.title?.let { layout(it, titlePaint, titleWidth.coerceAtLeast(1), if (pic != null) 1 else 3) },
                    item.text?.let { layout(it, bodyPaint, wInt, 6) },
                    pic,
                )
            }
        } else {
            // List rows: sender in regular weight, message dimmer below it.
            headPaint.typeface = app.lawnchair.metro.theme.PaneFonts.regular
            headPaint.textSize = spK(14.5f, 12f)
            bodyPaint.typeface = app.lawnchair.metro.theme.PaneFonts.regular
            bodyPaint.textSize = spK(13f, 11f)
            bodyPaint.color = dim
            val bodyLines = if (tile.size == TileSize.LARGE) 2 else 1
            val items = info.items.ifEmpty { listOf(LiveItem(info.title, info.text, info.image, 0L)) }
            items.map { item ->
                val textW = if (item.image != null) (wInt - rowAvatarSize() - dp(10f) * k).toInt() else wInt
                BackRow(
                    item.title?.let { layout(it, headPaint, textW.coerceAtLeast(1), 1) },
                    item.text?.let { layout(it, bodyPaint, textW.coerceAtLeast(1), bodyLines) },
                    item.image,
                )
            }
        }
        backLayouts = rows
        return rows
    }

    private fun layout(text: CharSequence, paint: TextPaint, width: Int, maxLines: Int): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, TextPaint(paint), width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setEllipsize(TextUtils.TruncateAt.END)
            .setMaxLines(maxLines)
            .setIncludePad(false)
            .setLineSpacing(0f, 1.06f)
            .build()

    /** Draws [bmp] scaled to fill the rectangle, cropping the overflow (centre-crop). */
    private fun drawCover(canvas: Canvas, bmp: Bitmap, l: Float, t: Float, r: Float, b: Float, paint: Paint = artPaint) {
        val shader = shaders.getOrPut(bmp) { BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
        val scale = maxOf((r - l) / bmp.width, (b - t) / bmp.height)
        shaderMatrix.setScale(scale, scale)
        shaderMatrix.postTranslate(l + ((r - l) - bmp.width * scale) / 2f, t + ((b - t) - bmp.height * scale) / 2f)
        shader.setLocalMatrix(shaderMatrix)
        paint.shader = shader
        canvas.drawRect(l, t, r, b, paint)
        paint.shader = null
    }

    /**
     * Previous / play-pause / next, right-aligned on the footer row. Returns the width used so
     * the app name can stop short of it.
     */
    private fun drawControls(canvas: Canvas, info: LiveInfo, right: Float, cy: Float): Float {
        val b = maxOf(dp(34f) * k, dp(28f)) // touch target
        val g = dp(16f) * k // glyph
        for (i in 0 until 3) {
            if (onlyNext && i < 2) {
                controlRects[i].setEmpty()
                continue
            }
            val cx = if (onlyNext) right - b / 2f else right - b * (2 - i) - b / 2f
            controlRects[i].set(cx - b / 2f, cy - b / 2f, cx + b / 2f, cy + b / 2f)
            val l = cx - g / 2f
            val t = cy - g / 2f
            controlPath.rewind()
            when (i) {
                0 -> { // previous: bar + left triangle
                    canvas.drawRect(l, t, l + g * 0.16f, t + g, controlPaint)
                    controlPath.moveTo(l + g, t)
                    controlPath.lineTo(l + g * 0.2f, cy)
                    controlPath.lineTo(l + g, t + g)
                }
                1 -> if (info.isPlaying) { // pause: two bars
                    canvas.drawRect(l + g * 0.12f, t, l + g * 0.4f, t + g, controlPaint)
                    canvas.drawRect(l + g * 0.6f, t, l + g * 0.88f, t + g, controlPaint)
                } else { // play: right triangle
                    controlPath.moveTo(l + g * 0.12f, t)
                    controlPath.lineTo(l + g, cy)
                    controlPath.lineTo(l + g * 0.12f, t + g)
                }
                2 -> { // next: right triangle + bar
                    controlPath.moveTo(l, t)
                    controlPath.lineTo(l + g * 0.8f, cy)
                    controlPath.lineTo(l, t + g)
                    canvas.drawRect(l + g * 0.84f, t, l + g, t + g, controlPaint)
                }
            }
            controlPath.close()
            canvas.drawPath(controlPath, controlPaint)
        }
        return if (onlyNext) b else b * 3
    }

    private fun countLabel(count: Int) = if (count > 99) "99+" else count.toString()

    /**
     * Windows Phone live-tile flip: the tile swings away around its horizontal axis, swaps face
     * at the edge-on point, then a stiff, critically damped spring brings the new face down with
     * no overshoot, so it lands like a solid card. Turning to new content is quick (~300ms);
     * turning back to the icon is calmer (~450ms). Runs on the render thread's view properties,
     * so it stays smooth at 120 Hz.
     */
    fun flip() = turn(swap = true)

    /** New content arrived while showing the back: flip through to reveal it. */
    fun flipRefresh() = turn(swap = false)

    /** True while a flip is running, so Start can keep neighbours from flipping together. */
    val isFlipping: Boolean get() = flipping

    /** The Photos tile wants to turn (to the next photo, its icon, or back). */
    fun photoWantsTurn(): Boolean = infoKind == InfoKind.PHOTOS && slideshow?.wantsTurn() == true && !flipping

    /**
     * Turned over by hand (double tap, or "turn over" in its menu): the photo tile goes to
     * its next photo, a tile with content flips between its icon and the content, and any
     * other tile gives a single turn.
     */
    fun turnOver() {
        if (flipping) return
        when {
            infoKind == InfoKind.PHOTOS && slideshow != null -> turnPhoto()
            // "Widget and icon": a turn by hand swaps them.
            widgetView != null && tile.widgetLoop && !hasBackFace && !showingBack -> turn(swap = false) {
                loopShowsIcon = !loopShowsIcon
                updateWidgetFace()
            }
            hasBackFace || showingBack -> flip()
            else -> turn(swap = false)
        }
    }

    /**
     * Double tap turns the tile over, but only while it shows its icon and has something on the
     * other side (notifications, music, an event, a photo, or its widget in "widget and icon").
     * Other tiles open on a single tap without waiting.
     */
    val turnsOnDoubleTap: Boolean
        get() {
            if (showingBack || showsWidget || flipping) return false
            if (infoKind == InfoKind.PHOTOS && slideshow != null) return true
            if (widgetView != null && tile.widgetLoop) return true
            return hasBackFace
        }

    /** Turns the Photos tile over; what the other side shows is decided by its slideshow. */
    fun turnPhoto() {
        val show = slideshow ?: return
        turn(swap = false) { show.onTurnMidway() }
    }

    /** A turn asked for while turns were held (see [holdTurns]); it runs on [releaseTurns]. */
    private var heldTurn: (() -> Unit)? = null

    private fun turn(swap: Boolean, midway: (() -> Unit)? = null) {
        if (flipping) return
        if (turnsHeld) {
            // Start is swinging away or away: a turn now would spin around the turnstile's hinge
            // (off-screen) and squash the tile into a line. It waits until Start is back.
            heldTurn = { turn(swap, midway) }
            return
        }
        // Never turn the widget away under a finger, or just after: wait until it's left alone.
        val held = widgetHeldFor()
        if (held > 0L) {
            removeCallbacks(deferredTurn)
            deferredTurn = Runnable { turn(swap, midway) }
            postDelayed(deferredTurn, held + 200L)
            return
        }
        slideshow?.release() // a flip runs at full smoothness; the slideshow asks again once still
        if (swap && !showingBack && !hasBackFace) return
        val toContent = !swap || !showingBack
        flipping = true
        lastFlipAt = System.currentTimeMillis()
        cameraDistance = 9000f * resources.displayMetrics.density
        pivotX = width / 2f
        pivotY = height / 2f
        animate().rotationX(90f).setDuration(if (toContent) 130 else 190).setInterpolator(AccelerateInterpolator(1.6f))
            .setUpdateListener { syncWindow() }
            .withEndAction {
                if (swap) showingBack = !showingBack
                midway?.invoke()
                updateWidgetFace()
                itemIndex = 0
                slide = 1f
                invalidate()
                rotationX = -90f
                syncWindow()
                flipSpring = SpringAnimation(this, DynamicAnimation.ROTATION_X, 0f).apply {
                    spring.stiffness = if (toContent) 1400f else 650f
                    spring.dampingRatio = 1f
                    setMinimumVisibleChange(DynamicAnimation.MIN_VISIBLE_CHANGE_ROTATION_DEGREES)
                    addUpdateListener { _, _, _ -> syncWindow() }
                    addEndListener { _, _, _, _ ->
                        flipping = false
                        syncWindow()
                        if (showingBack) scheduleCycle()
                    }
                    start()
                }
            }.start()
    }

    // ---- Several notifications on a medium tile: they take turns with a short vertical slide.

    /** Which notification the medium back face shows. */
    private var itemIndex = 0
    /** 0..1 while sliding from the previous notification to [itemIndex]. */
    private var slide = 1f
    private var slideAnim: android.animation.ValueAnimator? = null
    private val cycleRunnable = Runnable { advanceItem() }

    /** Notifications a medium tile cycles through (up to 3). */
    private val cycleCount: Int
        get() {
            val info = live ?: return 1
            if (info.isMusic || info.ongoing || tile.size != TileSize.MEDIUM) return 1
            return info.items.size.coerceIn(1, 3)
        }

    /** How long the content face stays: 6–7s, plus about 2.5s for each extra notification. */
    fun pickBackDwell(random: java.util.Random) {
        backDwellMs = 6000L + random.nextInt(1000) + 2500L * (cycleCount - 1)
    }

    private fun scheduleCycle() {
        removeCallbacks(cycleRunnable)
        val n = cycleCount
        if (n <= 1 || itemIndex >= n - 1) return
        postDelayed(cycleRunnable, (backDwellMs - 400) / n)
    }

    private fun advanceItem() {
        if (!showingBack || flipping || itemIndex >= cycleCount - 1) return
        itemIndex++
        slideAnim?.cancel()
        slideAnim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 280
            interpolator = DecelerateInterpolator(1.8f)
            addUpdateListener {
                slide = it.animatedValue as Float
                invalidate()
            }
            start()
        }
        scheduleCycle()
    }

    /**
     * In window mode the hole in the black mask must follow this tile's rotation and scale,
     * so the "window" itself flips or sinks rather than just its content.
     */
    private fun syncWindow() {
        if (windowMode) (parent as? View)?.invalidate()
    }

    /**
     * A turn cut short (another animation took the tile over, e.g. the turnstile when an app was
     * opened mid-turn) leaves the tile edge-on and unable to turn again. This puts it back flat.
     */
    fun settleTurn() {
        if (flipping || rotationX != 0f) resetFace()
    }

    /** Runs a turn that was held while Start was away, if any. */
    fun runHeldTurn() {
        val t = heldTurn ?: return
        heldTurn = null
        t()
    }

    /** Snaps back to the front face immediately (e.g. when Start is left). */
    fun resetFace() {
        removeCallbacks(cycleRunnable)
        slideAnim?.cancel()
        itemIndex = 0
        slide = 1f
        animate().cancel()
        flipSpring?.cancel()
        flipping = false
        rotationX = 0f
        if (showingBack) {
            showingBack = false
            updateWidgetFace()
            invalidate()
        }
    }

    // Press feedback: the tile sinks slightly, like the WP tilt effect (full 3D tilt comes later).
    @SuppressLint("ClickableViewAccessibility")
    /** Where the last touch went down, for picking the tile up under the finger. */
    override var downX = 0f
        private set
    override var downY = 0f
        private set
    override var downRawX = 0f
        private set
    override var downRawY = 0f
        private set

    /** Set by Start while this tile is being dragged; it receives every touch event. */
    override var dragHandler: ((MotionEvent) -> Boolean)? = null

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // The touch came to the tile itself (not the widget's buttons): its own long press
        // applies, so the widget's timer must not fire after the finger has lifted.
        if (!widgetStolen) removeCallbacks(widgetLongPress)
        // The widget's long press already acted (picked the tile up, or opened its menu on a
        // locked layout): the rest of this touch must not also tap the tile and open the app.
        val afterWidgetLongPress = widgetStolen
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            widgetStolen = false
            if (widgetTouching) {
                widgetTouching = false
                widgetTouchedAt = System.currentTimeMillis()
            }
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            downX = event.x
            downY = event.y
            downRawX = event.rawX
            downRawY = event.rawY
        }
        // The press always ends with the touch, even when a drag or the menu took it over.
        if ((event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) && pressShade > 0f) {
            animatePressShade(0f, 160)
        }
        dragHandler?.let { if (it(event)) return true }
        if (afterWidgetLongPress) return true
        // Media buttons on the back of a music tile take the touch instead of opening the app.
        if (event.actionMasked == MotionEvent.ACTION_DOWN && controlsShown) {
            controlGesture = controlRects.indexOfFirst { it.contains(event.x, event.y) }
        }
        if (controlGesture >= 0) {
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                if (controlRects[controlGesture].contains(event.x, event.y)) {
                    performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                    val info = live
                    val controls = info?.controller?.transportControls
                    when (controlGesture) {
                        0 -> controls?.skipToPrevious()
                        1 -> if (info?.isPlaying == true) controls?.pause() else controls?.play()
                        2 -> controls?.skipToNext()
                    }
                }
                controlGesture = -1
            } else if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
                controlGesture = -1
            }
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> if (isWindow) {
                // A see-through tile can't sink: the photo in it doesn't shrink, so its edge would
                // just cut into the picture beside it. It darkens a little instead.
                animatePressShade(1f, 90)
            } else {
                animate().scaleX(0.96f).scaleY(0.96f).setDuration(90)
                    .setInterpolator(DecelerateInterpolator()).setUpdateListener { syncWindow() }.start()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (isWindow) {
                animatePressShade(0f, 160)
            } else {
                animate().scaleX(1f).scaleY(1f).setDuration(120)
                    .setInterpolator(DecelerateInterpolator()).setUpdateListener { syncWindow() }.start()
            }
        }
        return super.onTouchEvent(event)
    }

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
    private fun sp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)

    // Last in the class: every property above is initialised before the icon loads, so a
    // cached icon (delivered synchronously) isn't wiped by a later property initialiser.
    init {
        setWillNotDraw(false)
        clipChildren = true
        isClickable = true
        isLongClickable = true
        isHapticFeedbackEnabled = true
        loadIconAsync()
    }

    companion object {
        /** Until when (uptime) tile turns wait: set while Start swings away for an app. */
        private var turnsHeldUntil = 0L

        val turnsHeld: Boolean get() = android.os.SystemClock.uptimeMillis() < turnsHeldUntil

        /** Holds every tile's turns (at most 30s, in case Start never hears it's back). */
        fun holdTurns() {
            turnsHeldUntil = android.os.SystemClock.uptimeMillis() + 30_000L
        }

        fun releaseTurns() {
            turnsHeldUntil = 0L
        }
    }
}
