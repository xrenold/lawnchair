package app.lawnchair.metro.start

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import java.io.File
import kotlin.math.abs

/**
 * The Start screen's own background photo, for Windows Phone 8.1's parallax: the photo is
 * a little taller than the screen and drifts upwards at a fraction of the scroll speed, so the
 * tiles look like windows sliding over a scene further away.
 *
 * Android doesn't let launchers read the system wallpaper image any more, so true parallax
 * needs a photo chosen in Metro's settings; it's stored privately in the app.
 */
class ParallaxBackgroundView(context: Context) : View(context) {

    private var bitmap: Bitmap? = null
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dst = RectF()
    private var progress = 0f

    /** How much taller than the screen the photo is drawn, as a fraction of the height. */
    private val travel = TRAVEL_Y

    /** How much wider than the screen, for the sideways drift when the app list slides in. */
    private val travelX = TRAVEL_X
    private var blurRadius = 0f

    fun load() {
        val file = file(context)
        if (!file.exists()) {
            bitmap = null
            return
        }
        val dm = resources.displayMetrics
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, opts)
        var sample = 1
        val targetH = (dm.heightPixels * (1 + travel)).toInt()
        while (opts.outWidth / (sample * 2) >= dm.widthPixels && opts.outHeight / (sample * 2) >= targetH) sample *= 2
        val decoded = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample; inMutable = true })
        // Halving steps often leave the photo up to twice as big as the screen needs: bring it
        // down to just what the (larger than screen) background shows.
        bitmap = decoded?.let { b ->
            val needW = dm.widthPixels * (1 + travelX)
            val needH = dm.heightPixels * (1 + travel)
            val scale = maxOf(needW / b.width, needH / b.height)
            if (scale >= 0.87f) {
                b
            } else {
                runCatching {
                    Bitmap.createScaledBitmap(b, (b.width * scale).toInt().coerceAtLeast(1), (b.height * scale).toInt().coerceAtLeast(1), true)
                        .let { if (it.isMutable) it else it.copy(Bitmap.Config.ARGB_8888, true) }
                        .also { if (it !== b) b.recycle() }
                }.getOrDefault(b)
            }
        }
        dimBaked = false
        frosted = null
        layers = null
        frostedLayers.clear()
        invalidate()
    }

    /**
     * Glass style: the photo is drawn frosted. Only the tiles (windows onto it) show it; the
     * black between them covers the rest. The frosted copy is made once, small (it's blurred,
     * so a sixth of the size loses nothing), and scaled up smoothly when drawn.
     */
    var glass = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }
    private var frosted: Bitmap? = null
    private val frostedLayers = java.util.IdentityHashMap<Bitmap, Bitmap?>()

    private fun frostedOf(src: Bitmap): Bitmap? {
        if (src !== bitmap) return frostedLayers.getOrPut(src) { makeFrosted(src) }
        frosted?.let { return it }
        return makeFrosted(src).also { frosted = it }
    }

    private fun makeFrosted(src: Bitmap): Bitmap? {
        return runCatching {
            val w = (src.width / 6).coerceAtLeast(8)
            val h = (src.height / 6).coerceAtLeast(8)
            val small = Bitmap.createScaledBitmap(src, w, h, true)
            val px = IntArray(w * h)
            small.getPixels(px, 0, w, 0, 0, w, h)
            // Three box blurs come close to a soft (gaussian) blur.
            repeat(3) { boxBlur(px, w, h, 4) }
            val out = if (small.isMutable && small !== src) small else Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            out.setPixels(px, 0, w, 0, 0, w, h)
            out
        }.getOrNull()
    }

    /** Box blur of radius [r], horizontal then vertical, in place. */
    private fun boxBlur(px: IntArray, w: Int, h: Int, r: Int) {
        val tmp = IntArray(px.size)
        pass(px, tmp, w, h, r, horizontal = true)
        pass(tmp, px, w, h, r, horizontal = false)
    }

    private fun pass(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int, horizontal: Boolean) {
        val lines = if (horizontal) h else w
        val len = if (horizontal) w else h
        val div = 2 * r + 1
        for (line in 0 until lines) {
            var ra = 0; var rr = 0; var rg = 0; var rb = 0
            fun at(i: Int): Int {
                val c = i.coerceIn(0, len - 1)
                return if (horizontal) src[line * w + c] else src[c * w + line]
            }
            for (i in -r..r) {
                val c = at(i)
                ra += c ushr 24; rr += (c shr 16) and 0xFF; rg += (c shr 8) and 0xFF; rb += c and 0xFF
            }
            for (i in 0 until len) {
                val idx = if (horizontal) line * w + i else i * w + line
                dst[idx] = ((ra / div) shl 24) or ((rr / div) shl 16) or ((rg / div) shl 8) or (rb / div)
                val add = at(i + r + 1)
                val sub = at(i - r)
                ra += (add ushr 24) - (sub ushr 24)
                rr += ((add shr 16) and 0xFF) - ((sub shr 16) and 0xFF)
                rg += ((add shr 8) and 0xFF) - ((sub shr 8) and 0xFF)
                rb += (add and 0xFF) - (sub and 0xFF)
            }
        }
    }

    val hasImage get() = bitmap != null

    /** The loaded photo, for measuring its brightness. */
    val image: Bitmap? get() = bitmap

    /** True once the legibility dim has been painted into the photo itself. */
    var dimBaked = false
        private set

    /**
     * Paints the dim straight into the photo, once, instead of blending a separate full-screen
     * layer on every frame while Start scrolls.
     */
    fun bakeDim(alpha: Float) {
        val bmp = bitmap ?: return
        if (dimBaked) return
        dimBaked = true
        dimAlpha = alpha
        if (alpha <= 0f) return
        layers?.let { dimLayers(it, alpha) }
        val target = if (bmp.isMutable) bmp else bmp.copy(Bitmap.Config.ARGB_8888, true).also { bitmap = it }
        Canvas(target).drawColor(android.graphics.Color.argb((alpha * 255).toInt(), 0, 0, 0))
        frosted = null // made again from the dimmed photo
        invalidate()
    }

    /** 0 at the top of Start, 1 at the bottom. Only moves the view (and the depth layers). */
    fun setScrollFraction(fraction: Float) {
        progress = fraction
        translationY = -fraction * (height - height / (1 + travel))
        if (layers != null) invalidate()
    }

    /** 0 on Start, 1 with the app list open: the photo drifts left as the list slides in. */
    fun setPanFraction(fraction: Float) {
        pan = fraction
        translationX = -fraction * (width - width / (1 + travelX))
        if (layers != null) invalidate()
    }

    // ---- Depth layers (see DepthLayers) ----

    private var pan = 0f
    private var dimAlpha = 0f
    private var layers: DepthLayers.Result? = null
    private val layerDst = RectF()

    /** How much further than the far scene the middle and near layers drift. */
    private val midDepth = 0.25f
    private val nearDepth = 0.55f

    /** Asks for the photo's depth layers; once ready, the photo drifts in three layers. */
    fun loadDepth() {
        val bmp = bitmap ?: return
        val w = bmp.width
        val h = bmp.height
        DepthLayers.request(context, file(context), w, h) { result ->
            post {
                val current = bitmap ?: return@post
                if (result == null || result.far.width != current.width || result.far.height != current.height) return@post
                if (dimBaked && dimAlpha > 0f) dimLayers(result, dimAlpha)
                layers = result
                // The far scene replaces the photo (it is the photo, filled in behind the cut-outs).
                bitmap = result.far
                frosted = null
                frostedLayers.clear()
                invalidate()
            }
        }
    }

    private fun dimLayers(r: DepthLayers.Result, alpha: Float) {
        val a = (alpha * 255).toInt()
        if (r.far !== bitmap) Canvas(r.far).drawColor(android.graphics.Color.argb(a, 0, 0, 0))
        val atop = Paint().apply {
            color = android.graphics.Color.argb(a, 0, 0, 0)
            xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.SRC_ATOP)
        }
        listOfNotNull(r.mid, r.near).forEach { l ->
            if (l.bitmap.isMutable) Canvas(l.bitmap).drawRect(0f, 0f, l.bitmap.width.toFloat(), l.bitmap.height.toFloat(), atop)
        }
    }

    /** Draws a cut-out [layer] over the far scene, shifted by its extra drift. */
    private fun drawLayer(canvas: Canvas, layer: DepthLayers.Layer, scale: Float, extra: Float) {
        val rangeY = height - height / (1 + travel)
        val rangeX = width - width / (1 + travelX)
        // Nearer things move further: around the middle of the scroll, so the edges of the far
        // scene never have to show more than they hold.
        val dy = -(progress - 0.5f) * rangeY * extra
        val dx = -(pan - 0.5f) * rangeX * extra
        val bmp = if (glass) frostedOf(layer.bitmap) ?: layer.bitmap else layer.bitmap
        val left = dst.left + layer.x * scale + dx
        val top = dst.top + layer.y * scale + dy
        layerDst.set(left, top, left + layer.bitmap.width * scale, top + layer.bitmap.height * scale)
        canvas.drawBitmap(bmp, null, layerDst, paint)
    }

    /** Frosted-glass blur behind the app list (Android 12+). */
    fun setBlur(radius: Float) {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S) return
        if (abs(radius - blurRadius) < 0.5f) return
        blurRadius = radius
        setRenderEffect(
            if (radius < 1f) null else android.graphics.RenderEffect.createBlurEffect(radius, radius, android.graphics.Shader.TileMode.CLAMP),
        )
    }

    /** Larger than the screen by [travel] and [travelX], so there is photo left to reveal. */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension((w * (1 + travelX)).toInt(), (h * (1 + travel)).toInt())
    }

    // ---- Album gradient (gradient backgrounds while music plays) ----

    private var overlay: Bitmap? = null
    private var overlayAlpha = 0f
    private var overlayAnim: android.animation.ValueAnimator? = null
    private val overlayPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    /**
     * Crossfades (1s) to [bmp] drawn over the saved background, or back to the saved background
     * when [bmp] is null. The bitmap should already carry its dim.
     */
    fun showOverlay(bmp: Bitmap?) {
        overlayAnim?.cancel()
        if (bmp != null) {
            // From whatever shows now: draw the old overlay into the base of the fade.
            val from = if (overlay != null && overlayAlpha > 0f) overlayAlpha else 0f
            if (overlay != null && from > 0f) {
                // Fade the new one in over the current overlay by swapping once it's covered.
                previousOverlay = overlay
                previousAlpha = from
            }
            overlay = bmp
            overlayAlpha = 0f
            animateOverlay(1f) { previousOverlay = null }
        } else {
            if (overlay == null) return
            animateOverlay(0f) {
                overlay = null
                previousOverlay = null
            }
        }
    }

    private var previousOverlay: Bitmap? = null
    private var previousAlpha = 0f

    private fun animateOverlay(to: Float, end: () -> Unit) {
        overlayAnim = android.animation.ValueAnimator.ofFloat(overlayAlpha, to).apply {
            duration = 1000
            addUpdateListener {
                overlayAlpha = it.animatedValue as Float
                invalidate()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) = end()
            })
            start()
        }
    }

    private fun drawFill(canvas: Canvas, bmp: Bitmap, paint: Paint) {
        val boxW = width.toFloat()
        val boxH = height.toFloat()
        val scale = maxOf(boxW / bmp.width, boxH / bmp.height)
        val w = bmp.width * scale
        val h = bmp.height * scale
        dst.set((boxW - w) / 2f, (boxH - h) / 2f, (boxW - w) / 2f + w, (boxH - h) / 2f + h)
        canvas.drawBitmap(bmp, null, dst, paint)
    }

    override fun onDraw(canvas: Canvas) {
        val ov = overlay
        if (ov != null && overlayAlpha >= 1f && previousOverlay == null) {
            // Fully covered: draw only the album gradient (one full-screen bitmap per frame).
            overlayPaint.alpha = 255
            drawFill(canvas, ov, overlayPaint)
            return
        }
        drawBase(canvas)
        previousOverlay?.let {
            overlayPaint.alpha = (previousAlpha * 255).toInt()
            drawFill(canvas, it, overlayPaint)
        }
        overlay?.let {
            if (overlayAlpha > 0f) {
                overlayPaint.alpha = (overlayAlpha * 255).toInt()
                drawFill(canvas, it, overlayPaint)
            }
        }
    }

    private fun drawBase(canvas: Canvas) {
        val sharp = bitmap ?: return
        val bmp = if (glass) frostedOf(sharp) ?: sharp else sharp
        // Centre-crop into the whole (taller-than-screen) view.
        val boxW = width.toFloat()
        val boxH = height.toFloat()
        val scale = maxOf(boxW / bmp.width, boxH / bmp.height)
        val w = bmp.width * scale
        val h = bmp.height * scale
        dst.set((boxW - w) / 2f, (boxH - h) / 2f, (boxW - w) / 2f + w, (boxH - h) / 2f + h)
        canvas.drawBitmap(bmp, null, dst, paint)
        val l = layers ?: return
        val photoScale = maxOf(boxW / sharp.width, boxH / sharp.height)
        l.mid?.let { drawLayer(canvas, it, photoScale, midDepth) }
        l.near?.let { drawLayer(canvas, it, photoScale, nearDepth) }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        setScrollFraction(progress)
    }

    companion object {
        /** Extra photo height and width beyond the screen, for the vertical and sideways drift. */
        const val TRAVEL_Y = 0.12f
        const val TRAVEL_X = 0.10f

        @JvmStatic
        fun file(context: Context) = File(context.filesDir, "metro_start_background.jpg")
    }
}
