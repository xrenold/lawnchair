package app.lawnchair.metro.start

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import app.lawnchair.metro.CrashLog
import java.io.File
import java.nio.FloatBuffer
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Splits the background photo into three layers by depth, for a deeper parallax: the far
 * scene, the middle and the nearest subject, each drifting at its own speed.
 *
 * Done once per photo, in the background, and saved:
 * 1. Depth: Depth Anything V2 Small (Apache-2.0), run on the phone with ONNX Runtime. The
 *    model is packed into the app at build time (assets/pane_depth.onnx); without it, there's
 *    no depth effect and the photo drifts as one layer, as before.
 * 2. The subject's outline: Google's ML Kit subject segmentation, which draws far cleaner
 *    edges than a depth map. Optional: if it isn't available, depth alone decides.
 * 3. Three layers: the nearest subject, the middle distance, and the far scene. Edges are
 *    softened over a few pixels; each layer is cropped to what it holds.
 * 4. Filling in: when the near layers move, a little of what was behind them shows. The far
 *    scene is filled there from its surroundings (a smooth fill, enough for the small shifts
 *    of the parallax).
 */
object DepthLayers {

    private const val TAG = "depth"
    private const val VERSION = 3 // 3: AI fill behind the nearer layers
    private const val INPAINT = "pane_inpaint.onnx"
    private const val MODEL = "pane_depth.onnx"

    /** A cut-out layer: its picture and where it sits in the photo. */
    class Layer(val bitmap: Bitmap, val x: Int, val y: Int)

    /** The far scene (the photo's full size, filled behind the nearer layers) and the cut-outs. */
    class Result(val far: Bitmap, val mid: Layer?, val near: Layer?)

    private val executor = Executors.newSingleThreadExecutor()

    private fun dir(context: Context) = File(context.filesDir, "depth").apply { mkdirs() }

    /** Whether the depth model was packed into this build. */
    fun available(context: Context): Boolean =
        runCatching { context.assets.openFd(MODEL).close(); true }.getOrElse {
            runCatching { context.assets.open(MODEL).close(); true }.getOrDefault(false)
        }

    /** Drops the saved layers (a new photo was chosen). */
    fun clear(context: Context) {
        dir(context).listFiles()?.forEach { it.delete() }
    }

    /**
     * Layers for [photo] at [w]×[h] (the size the background draws it at): from the saved copy,
     * or made now. [done] is called on a background thread, with null if there are none.
     */
    fun request(context: Context, photo: File, w: Int, h: Int, done: (Result?) -> Unit) {
        val app = context.applicationContext
        executor.execute {
            val result = runCatching {
                val key = "$VERSION:${photo.length()}:${photo.lastModified()}:${w}x$h"
                loadSaved(app, key) ?: make(app, photo, w, h)?.also { save(app, key, it) }
            }.onFailure { CrashLog.event(TAG, "couldn't make depth layers", it) }.getOrNull()
            done(result)
        }
    }

    // ---- Saved layers ----

    private fun loadSaved(context: Context, key: String): Result? {
        val d = dir(context)
        val meta = File(d, "meta.txt").takeIf { it.exists() }?.readLines() ?: return null
        if (meta.firstOrNull() != key) return null
        val opts = BitmapFactory.Options().apply { inMutable = true }
        val far = BitmapFactory.decodeFile(File(d, "far.jpg").path, opts) ?: return null
        fun layer(name: String, line: String?): Layer? {
            val parts = line?.split(' ') ?: return null
            if (parts.size != 2) return null
            val bmp = BitmapFactory.decodeFile(File(d, "$name.png").path, opts) ?: return null
            return Layer(bmp, parts[0].toInt(), parts[1].toInt())
        }
        return Result(far, layer("mid", meta.getOrNull(1)), layer("near", meta.getOrNull(2)))
    }

    private fun save(context: Context, key: String, r: Result) {
        val d = dir(context)
        File(d, "far.jpg").outputStream().use { r.far.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        r.mid?.let { m -> File(d, "mid.png").outputStream().use { m.bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        r.near?.let { n -> File(d, "near.png").outputStream().use { n.bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        File(d, "meta.txt").writeText(
            listOf(key, r.mid?.let { "${it.x} ${it.y}" } ?: "-", r.near?.let { "${it.x} ${it.y}" } ?: "-").joinToString("\n"),
        )
    }

    // ---- Making them ----

    private fun make(context: Context, photoFile: File, w: Int, h: Int): Result? {
        if (!available(context)) return null
        val started = System.currentTimeMillis()
        val decoded = BitmapFactory.decodeFile(photoFile.path) ?: return null
        val photo = if (decoded.width == w && decoded.height == h) decoded else Bitmap.createScaledBitmap(decoded, w, h, true)

        // Working size: half the photo, plenty for masks that are softened anyway.
        val ww = (w / 2).coerceAtLeast(16)
        val wh = (h / 2).coerceAtLeast(16)
        val work = Bitmap.createScaledBitmap(photo, ww, wh, true)
        val px = IntArray(ww * wh)
        work.getPixels(px, 0, ww, 0, 0, ww, wh)

        // 1. Depth (bigger = nearer), at the working size.
        val depth = estimateDepth(context, photo, ww, wh) ?: return null
        normalize(depth)
        // Sharpen its edges against the photo itself.
        val luma = FloatArray(ww * wh) { i ->
            val c = px[i]
            (0.299f * ((c shr 16) and 0xFF) + 0.587f * ((c shr 8) and 0xFF) + 0.114f * (c and 0xFF)) / 255f
        }
        val d = guidedFilter(luma, depth, ww, wh, radius = 6, eps = 0.0025f)

        // 2. The subject's outline, if ML Kit can give one.
        val subject = segmentSubject(work)

        // 3. Three layers.
        val t2 = otsu(d, 0f, 1f)
        val t1 = otsu(d, 0f, t2)
        val near = FloatArray(ww * wh)
        val mid = FloatArray(ww * wh)
        val subjectArea = subject?.count { it > 0.5f }?.toFloat()?.div(ww * wh) ?: 0f
        val useSubject = subject != null && subjectArea in 0.02f..0.7f
        for (i in near.indices) {
            near[i] = if (useSubject) smooth(0.35f, 0.65f, subject!![i]) else smooth(t2 - 0.03f, t2 + 0.03f, d[i])
            mid[i] = smooth(t1 - 0.03f, t1 + 0.03f, d[i]) * (1f - near[i])
        }
        boxBlur(near, ww, wh, 1)
        boxBlur(mid, ww, wh, 1)
        val nearArea = near.average().toFloat()
        val midArea = mid.average().toFloat()
        CrashLog.event(TAG, "layers: near ${(nearArea * 100).roundToInt()}% (subject ${if (useSubject) "outline" else "depth"}), mid ${(midArea * 100).roundToInt()}%")
        // A flat photo (or one where nothing stands out) gets no layers.
        val hasNear = nearArea in 0.01f..0.75f
        // The middle layer only when the photo really has three distinct depths: a fair share of
        // the picture in each, clearly apart from each other. A subject against its backdrop
        // (a whale, sky and sea) is two layers; a middle layer there only adds seams.
        val farMean = meanWhere(d) { it < t1 }
        val midMean = meanWhere(d) { it >= t1 && it < t2 }
        val nearMean = meanWhere(d) { it >= t2 }
        val farArea = d.count { it < t1 }.toFloat() / d.size
        val hasMid = hasNear && midArea in 0.10f..0.60f && farArea >= 0.12f &&
            midMean - farMean >= 0.22f && nearMean - midMean >= 0.18f
        CrashLog.event(TAG, "depth bands: far ${"%.2f".format(farMean)}, mid ${"%.2f".format(midMean)}, near ${"%.2f".format(nearMean)}; middle layer ${if (hasMid) "used" else "skipped"}")
        if (!hasNear) return null

        // 4. The far scene, filled in where nearer layers cover it. Started a little outside the
        // layers' edges, so none of their own colour (or soft edge) leaks into the fill.
        val hole = FloatArray(ww * wh) { i -> max(near[i], if (hasMid) mid[i] else 0f) }
        dilate(hole, ww, wh, 6)
        boxBlur(hole, ww, wh, 2)
        // An AI fill (MI-GAN) paints what was likely behind them; the simple directional fill
        // stands in if the model is missing or fails.
        val filled = aiFill(context, px, hole, ww, wh) ?: directionalFill(px, hole, ww, wh)
        val far = Bitmap.createScaledBitmap(Bitmap.createBitmap(filled, ww, wh, Bitmap.Config.ARGB_8888), w, h, true)
            .let { if (it.isMutable) it else it.copy(Bitmap.Config.ARGB_8888, true) }
        // The real photo wherever it isn't covered: only the covered parts are filled.
        val keep = maskBitmap(FloatArray(ww * wh) { 1f - hole[it] }, ww, wh)
        val sharp = photo.copy(Bitmap.Config.ARGB_8888, true)
        applyMask(sharp, keep, Rect(0, 0, ww, wh))
        Canvas(far).drawBitmap(sharp, 0f, 0f, null)
        sharp.recycle()

        val result = Result(
            far = far,
            mid = if (hasMid) cutOut(photo, mid, ww, wh) else null,
            near = if (hasNear) cutOut(photo, near, ww, wh) else null,
        )
        CrashLog.event(TAG, "depth layers made in ${System.currentTimeMillis() - started} ms")
        return result
    }

    /** The photo where [alpha] (working size) is set, cropped to what it holds, at full size. */
    private fun cutOut(photo: Bitmap, alpha: FloatArray, ww: Int, wh: Int): Layer? {
        var l = ww; var t = wh; var r = -1; var b = -1
        for (y in 0 until wh) for (x in 0 until ww) {
            if (alpha[y * ww + x] > 0.02f) {
                if (x < l) l = x
                if (x > r) r = x
                if (y < t) t = y
                if (y > b) b = y
            }
        }
        if (r < l || b < t) return null
        val sx = photo.width / ww.toFloat()
        val sy = photo.height / wh.toFloat()
        val crop = Rect((l * sx).toInt(), (t * sy).toInt(), min(photo.width, ((r + 1) * sx).toInt()), min(photo.height, ((b + 1) * sy).toInt()))
        val out = Bitmap.createBitmap(crop.width(), crop.height(), Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(photo, crop, Rect(0, 0, crop.width(), crop.height()), null)
        applyMask(out, maskBitmap(alpha, ww, wh), Rect(l, t, r + 1, b + 1))
        return Layer(out, crop.left, crop.top)
    }

    /** An alpha-only picture of [a] (0..1). */
    private fun maskBitmap(a: FloatArray, w: Int, h: Int): Bitmap {
        val px = IntArray(w * h) { i -> ((a[i].coerceIn(0f, 1f) * 255f).toInt() shl 24) }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    private val maskPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) }

    /** Keeps [target] only where [mask]'s [src] part (stretched over all of it) is set. */
    private fun applyMask(target: Bitmap, mask: Bitmap, src: Rect) {
        Canvas(target).drawBitmap(mask, src, Rect(0, 0, target.width, target.height), maskPaint)
    }

    // ---- Depth ----

    /** Relative depth at [ww]×[wh], nearer = bigger. Null if the model can't run. */
    private fun estimateDepth(context: Context, photo: Bitmap, ww: Int, wh: Int): FloatArray? {
        // The model works on sides that are multiples of 14; the short side at 392 is a good
        // balance of detail and time (a second or two).
        val shortSide = 392f
        val s = shortSide / min(photo.width, photo.height)
        val iw = max(14, ((photo.width * s) / 14f).roundToInt() * 14)
        val ih = max(14, ((photo.height * s) / 14f).roundToInt() * 14)
        val input = Bitmap.createScaledBitmap(photo, iw, ih, true)
        val px = IntArray(iw * ih)
        input.getPixels(px, 0, iw, 0, 0, iw, ih)
        val mean = floatArrayOf(0.485f, 0.456f, 0.406f)
        val std = floatArrayOf(0.229f, 0.224f, 0.225f)
        val chw = FloatArray(3 * iw * ih)
        val plane = iw * ih
        for (i in 0 until plane) {
            val c = px[i]
            chw[i] = (((c shr 16) and 0xFF) / 255f - mean[0]) / std[0]
            chw[plane + i] = (((c shr 8) and 0xFF) / 255f - mean[1]) / std[1]
            chw[2 * plane + i] = ((c and 0xFF) / 255f - mean[2]) / std[2]
        }
        val model = context.assets.open(MODEL).use { it.readBytes() }
        val env = ai.onnxruntime.OrtEnvironment.getEnvironment()
        val options = ai.onnxruntime.OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(4)
        }
        val raw: FloatArray
        var ow = iw
        var oh = ih
        env.createSession(model, options).use { session ->
            ai.onnxruntime.OnnxTensor.createTensor(env, FloatBuffer.wrap(chw), longArrayOf(1, 3, ih.toLong(), iw.toLong())).use { tensor ->
                session.run(mapOf(session.inputNames.first() to tensor)).use { out ->
                    val t = out.get(0) as ai.onnxruntime.OnnxTensor
                    val shape = t.info.shape
                    oh = shape[shape.size - 2].toInt()
                    ow = shape[shape.size - 1].toInt()
                    val fb = t.floatBuffer
                    raw = FloatArray(fb.remaining())
                    fb.get(raw)
                }
            }
        }
        if (raw.size < ow * oh) return null
        // To the working size (bilinear).
        val out = FloatArray(ww * wh)
        for (y in 0 until wh) {
            val fy = ((y + 0.5f) * oh / wh - 0.5f).coerceIn(0f, (oh - 1).toFloat())
            val y0 = fy.toInt(); val y1 = min(y0 + 1, oh - 1); val ty = fy - y0
            for (x in 0 until ww) {
                val fx = ((x + 0.5f) * ow / ww - 0.5f).coerceIn(0f, (ow - 1).toFloat())
                val x0 = fx.toInt(); val x1 = min(x0 + 1, ow - 1); val tx = fx - x0
                val a = raw[y0 * ow + x0] * (1 - tx) + raw[y0 * ow + x1] * tx
                val b = raw[y1 * ow + x0] * (1 - tx) + raw[y1 * ow + x1] * tx
                out[y * ww + x] = a * (1 - ty) + b * ty
            }
        }
        return out
    }

    /** To 0..1, ignoring the most extreme 2% at each end. */
    private fun normalize(a: FloatArray) {
        val sorted = a.copyOf().also { it.sort() }
        val lo = sorted[(sorted.size * 0.02f).toInt()]
        val hi = sorted[((sorted.size - 1) * 0.98f).toInt()]
        val range = (hi - lo).takeIf { it > 1e-6f } ?: 1f
        for (i in a.indices) a[i] = ((a[i] - lo) / range).coerceIn(0f, 1f)
    }

    // ---- Subject outline (ML Kit) ----

    private fun segmentSubject(bmp: Bitmap): FloatArray? = runCatching {
        val options = com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions.Builder()
            .enableForegroundConfidenceMask()
            .build()
        val client = com.google.mlkit.vision.segmentation.subject.SubjectSegmentation.getClient(options)
        try {
            val image = com.google.mlkit.vision.common.InputImage.fromBitmap(bmp, 0)
            val result = com.google.android.gms.tasks.Tasks.await(client.process(image), 20, java.util.concurrent.TimeUnit.SECONDS)
            val mask = result.foregroundConfidenceMask ?: return@runCatching null
            mask.rewind()
            FloatArray(bmp.width * bmp.height).also { mask.get(it) }
        } finally {
            client.close()
        }
    }.onFailure { CrashLog.event(TAG, "subject outline unavailable; using depth only", it) }.getOrNull()

    // ---- Image helpers ----

    private fun smooth(e0: Float, e1: Float, x: Float): Float {
        val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3 - 2 * t)
    }

    /** Otsu's threshold over the values of [a] within [lo]..[hi]. */
    private fun otsu(a: FloatArray, lo: Float, hi: Float): Float {
        val bins = 128
        val hist = IntArray(bins)
        var n = 0
        for (v in a) {
            if (v < lo || v > hi) continue
            hist[(((v - lo) / (hi - lo + 1e-6f)) * (bins - 1)).toInt().coerceIn(0, bins - 1)]++
            n++
        }
        if (n == 0) return (lo + hi) / 2f
        var sum = 0.0
        for (i in 0 until bins) sum += i * hist[i].toDouble()
        var sumB = 0.0; var wB = 0; var best = 0.0; var bestI = bins / 2
        for (i in 0 until bins) {
            wB += hist[i]
            if (wB == 0) continue
            val wF = n - wB
            if (wF == 0) break
            sumB += i * hist[i].toDouble()
            val mB = sumB / wB
            val mF = (sum - sumB) / wF
            val between = wB.toDouble() * wF * (mB - mF) * (mB - mF)
            if (between > best) { best = between; bestI = i }
        }
        return lo + (bestI + 0.5f) / bins * (hi - lo)
    }

    /** Mean over a (2r+1)² box, in place. */
    private fun boxBlur(a: FloatArray, w: Int, h: Int, r: Int) {
        if (r <= 0) return
        val tmp = FloatArray(a.size)
        val div = (2 * r + 1).toFloat()
        for (y in 0 until h) {
            var s = 0f
            for (i in -r..r) s += a[y * w + i.coerceIn(0, w - 1)]
            for (x in 0 until w) {
                tmp[y * w + x] = s / div
                s += a[y * w + (x + r + 1).coerceAtMost(w - 1)] - a[y * w + (x - r).coerceAtLeast(0)]
            }
        }
        for (x in 0 until w) {
            var s = 0f
            for (i in -r..r) s += tmp[i.coerceIn(0, h - 1) * w + x]
            for (y in 0 until h) {
                a[y * w + x] = s / div
                s += tmp[(y + r + 1).coerceAtMost(h - 1) * w + x] - tmp[(y - r).coerceAtLeast(0) * w + x]
            }
        }
    }

    /** Max over a (2r+1)² box, in place (rows then columns). */
    private fun dilate(a: FloatArray, w: Int, h: Int, r: Int) {
        val tmp = FloatArray(a.size)
        for (y in 0 until h) for (x in 0 until w) {
            var m = 0f
            for (i in max(0, x - r)..min(w - 1, x + r)) m = max(m, a[y * w + i])
            tmp[y * w + x] = m
        }
        for (y in 0 until h) for (x in 0 until w) {
            var m = 0f
            for (i in max(0, y - r)..min(h - 1, y + r)) m = max(m, tmp[i * w + x])
            a[y * w + x] = m
        }
    }

    /** Edge-aware smoothing of [p] guided by [g] (He et al.), so depth edges follow the photo's. */
    private fun guidedFilter(g: FloatArray, p: FloatArray, w: Int, h: Int, radius: Int, eps: Float): FloatArray {
        val n = g.size
        val meanI = g.copyOf().also { boxBlur(it, w, h, radius) }
        val meanP = p.copyOf().also { boxBlur(it, w, h, radius) }
        val corrI = FloatArray(n) { g[it] * g[it] }.also { boxBlur(it, w, h, radius) }
        val corrIp = FloatArray(n) { g[it] * p[it] }.also { boxBlur(it, w, h, radius) }
        val a = FloatArray(n)
        val b = FloatArray(n)
        for (i in 0 until n) {
            val varI = corrI[i] - meanI[i] * meanI[i]
            val covIp = corrIp[i] - meanI[i] * meanP[i]
            a[i] = covIp / (varI + eps)
            b[i] = meanP[i] - a[i] * meanI[i]
        }
        boxBlur(a, w, h, radius)
        boxBlur(b, w, h, radius)
        return FloatArray(n) { (a[it] * g[it] + b[it]).coerceIn(0f, 1f) }
    }

    /**
     * MI-GAN (Picsart, MIT), the "pipeline" export: it takes the whole picture and a mask,
     * crops around what's masked, fills it at 512 px and blends it back. Inputs are 8-bit RGB
     * and an 8-bit mask (255 = keep, 0 = fill); the layout (channels first or last) is read
     * from the model so either export works. Null if the model isn't packed or can't run.
     */
    private fun aiFill(context: Context, px: IntArray, hole: FloatArray, w: Int, h: Int): IntArray? = runCatching {
        val bytes = runCatching { context.assets.open(INPAINT).use { it.readBytes() } }.getOrNull() ?: return@runCatching null
        val started = System.currentTimeMillis()
        val env = ai.onnxruntime.OrtEnvironment.getEnvironment()
        val options = ai.onnxruntime.OrtSession.SessionOptions().apply { setIntraOpNumThreads(4) }
        env.createSession(bytes, options).use { session ->
            val names = session.inputNames.toList()
            val infos = session.inputInfo
            fun shapeOf(name: String) = (infos[name]?.info as? ai.onnxruntime.TensorInfo)?.shape ?: longArrayOf()
            val maskName = names.firstOrNull { it.contains("mask", ignoreCase = true) } ?: names.getOrNull(1) ?: return@runCatching null
            val imageName = names.firstOrNull { it != maskName } ?: return@runCatching null
            // Channels first ([1,3,H,W]) unless the model says channels last ([1,H,W,3] / [H,W,3]).
            fun channelsLast(shape: LongArray, ch: Long) = shape.isNotEmpty() && shape.last() == ch && (shape.size < 4 || shape[1] != ch)
            val imgShape = shapeOf(imageName)
            val maskShape = shapeOf(maskName)
            val imgLast = channelsLast(imgShape, 3)
            val maskLast = channelsLast(maskShape, 1)
            val n = w * h
            val img = java.nio.ByteBuffer.allocateDirect(3 * n)
            if (imgLast) {
                for (i in 0 until n) {
                    val c = px[i]
                    img.put(((c shr 16) and 0xFF).toByte()); img.put(((c shr 8) and 0xFF).toByte()); img.put((c and 0xFF).toByte())
                }
            } else {
                for (ch in 0..2) for (i in 0 until n) img.put(((px[i] shr (16 - 8 * ch)) and 0xFF).toByte())
            }
            img.rewind()
            val mask = java.nio.ByteBuffer.allocateDirect(n)
            for (i in 0 until n) mask.put(if (hole[i] > 0.3f) 0 else 255.toByte())
            mask.rewind()
            fun dims(shape: LongArray, ch: Long, last: Boolean): LongArray = when {
                shape.size == 3 -> if (last) longArrayOf(h.toLong(), w.toLong(), ch) else longArrayOf(ch, h.toLong(), w.toLong())
                last -> longArrayOf(1, h.toLong(), w.toLong(), ch)
                else -> longArrayOf(1, ch, h.toLong(), w.toLong())
            }
            val u8 = ai.onnxruntime.OnnxJavaType.UINT8
            ai.onnxruntime.OnnxTensor.createTensor(env, img, dims(imgShape, 3, imgLast), u8).use { imgT ->
                ai.onnxruntime.OnnxTensor.createTensor(env, mask, dims(maskShape, 1, maskLast), u8).use { maskT ->
                    session.run(mapOf(imageName to imgT, maskName to maskT)).use { out ->
                        val t = out.get(0) as ai.onnxruntime.OnnxTensor
                        val shape = t.info.shape
                        val outLast = channelsLast(shape, 3)
                        val values: IntArray = when (t.info.type) {
                            ai.onnxruntime.OnnxJavaType.UINT8, ai.onnxruntime.OnnxJavaType.INT8 -> {
                                val bb = t.byteBuffer
                                IntArray(bb.remaining()) { bb.get().toInt() and 0xFF }
                            }
                            else -> {
                                val fb = t.floatBuffer
                                IntArray(fb.remaining()) { fb.get().roundToInt().coerceIn(0, 255) }
                            }
                        }
                        if (values.size < 3 * n) return@runCatching null
                        val result = IntArray(n) { i ->
                            val r: Int; val g: Int; val b: Int
                            if (outLast) {
                                r = values[3 * i]; g = values[3 * i + 1]; b = values[3 * i + 2]
                            } else {
                                r = values[i]; g = values[n + i]; b = values[2 * n + i]
                            }
                            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                        }
                        CrashLog.event(TAG, "AI fill (${if (imgLast) "HWC" else "CHW"}) in ${System.currentTimeMillis() - started} ms")
                        result
                    }
                }
            }
        }
    }.onFailure { CrashLog.event(TAG, "AI fill failed; using the simple fill", it) }.getOrNull()

    private inline fun meanWhere(a: FloatArray, test: (Float) -> Boolean): Float {
        var s = 0.0
        var n = 0
        for (v in a) if (test(v)) { s += v; n++ }
        return if (n == 0) 0f else (s / n).toFloat()
    }

    /**
     * Fills the [hole] (0..1, 1 = unknown) of [px] from the nearest known pixel in each of the
     * four directions, nearer ones counting far more (1/d²). Behind a subject against the sky
     * that's sky, and near the water it's water, instead of a blend of everything around it
     * (which came out as a dark smudge: a "shadow" when the subject moved). Then softened
     * inside the hole so the fill has no streaks.
     */
    private fun directionalFill(px: IntArray, hole: FloatArray, w: Int, h: Int): IntArray {
        val n = w * h
        val known = BooleanArray(n) { hole[it] < 0.5f }
        val sr = FloatArray(n); val sg = FloatArray(n); val sb = FloatArray(n); val sw = FloatArray(n)
        fun add(i: Int, c: Int, dist: Int) {
            val wgt = 1f / (dist * dist)
            sr[i] += ((c shr 16) and 0xFF) * wgt
            sg[i] += ((c shr 8) and 0xFF) * wgt
            sb[i] += (c and 0xFF) * wgt
            sw[i] += wgt
        }
        // Rows, both ways.
        for (y in 0 until h) {
            var last = -1
            for (x in 0 until w) {
                val i = y * w + x
                if (known[i]) last = x else if (last >= 0) add(i, px[y * w + last], x - last)
            }
            last = -1
            for (x in w - 1 downTo 0) {
                val i = y * w + x
                if (known[i]) last = x else if (last >= 0) add(i, px[y * w + last], last - x)
            }
        }
        // Columns, both ways.
        for (x in 0 until w) {
            var last = -1
            for (y in 0 until h) {
                val i = y * w + x
                if (known[i]) last = y else if (last >= 0) add(i, px[last * w + x], y - last)
            }
            last = -1
            for (y in h - 1 downTo 0) {
                val i = y * w + x
                if (known[i]) last = y else if (last >= 0) add(i, px[last * w + x], last - y)
            }
        }
        val r = FloatArray(n); val g = FloatArray(n); val b = FloatArray(n)
        for (i in 0 until n) {
            val c = px[i]
            if (known[i] || sw[i] == 0f) {
                r[i] = ((c shr 16) and 0xFF).toFloat(); g[i] = ((c shr 8) and 0xFF).toFloat(); b[i] = (c and 0xFF).toFloat()
            } else {
                r[i] = sr[i] / sw[i]; g[i] = sg[i] / sw[i]; b[i] = sb[i] / sw[i]
            }
        }
        // Soften the fill (only inside the hole: the real photo stays sharp).
        val br = r.copyOf().also { boxBlur(it, w, h, 3) }
        val bg = g.copyOf().also { boxBlur(it, w, h, 3) }
        val bb = b.copyOf().also { boxBlur(it, w, h, 3) }
        return IntArray(n) { i ->
            val k = hole[i].coerceIn(0f, 1f)
            val rr = (r[i] * (1 - k) + br[i] * k).roundToInt().coerceIn(0, 255)
            val gg = (g[i] * (1 - k) + bg[i] * k).roundToInt().coerceIn(0, 255)
            val bbb = (b[i] * (1 - k) + bb[i] * k).roundToInt().coerceIn(0, 255)
            (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bbb
        }
    }

    /**
     * Fills the [hole] (0..1, 1 = unknown) of [px] from its surroundings: averages of the known
     * pixels down a pyramid, then back up, so every gap gets a smooth blend of what's around it.
     */
    private fun pushPullFill(px: IntArray, hole: FloatArray, w: Int, h: Int): IntArray {
        val levels = ArrayList<Triple<Array<FloatArray>, Int, Int>>() // (r,g,b,weight), w, h
        var cw = w; var ch = h
        var cur = arrayOf(FloatArray(w * h), FloatArray(w * h), FloatArray(w * h), FloatArray(w * h))
        for (i in 0 until w * h) {
            val k = 1f - hole[i].coerceIn(0f, 1f)
            val c = px[i]
            cur[0][i] = ((c shr 16) and 0xFF) * k
            cur[1][i] = ((c shr 8) and 0xFF) * k
            cur[2][i] = (c and 0xFF) * k
            cur[3][i] = k
        }
        levels += Triple(cur, cw, ch)
        while (cw > 2 || ch > 2) {
            val nw = max(1, (cw + 1) / 2); val nh = max(1, (ch + 1) / 2)
            val next = Array(4) { FloatArray(nw * nh) }
            for (y in 0 until nh) for (x in 0 until nw) {
                for (dy in 0..1) for (dx in 0..1) {
                    val sx = min(cw - 1, x * 2 + dx); val sy = min(ch - 1, y * 2 + dy)
                    for (c in 0..3) next[c][y * nw + x] += cur[c][sy * cw + sx]
                }
            }
            cur = next; cw = nw; ch = nh
            levels += Triple(cur, cw, ch)
        }
        // Pull: from the coarsest level up, fill where weights are low.
        for (li in levels.size - 2 downTo 0) {
            val (fine, fw, fh) = levels[li]
            val (coarse, cw2, _) = levels[li + 1]
            for (y in 0 until fh) for (x in 0 until fw) {
                val i = y * fw + x
                val j = (y / 2) * cw2 + (x / 2)
                val wf = fine[3][i]
                val wc = coarse[3][j]
                val k = min(1f, wf)
                for (c in 0..2) {
                    val fineV = if (wf > 0f) fine[c][i] / wf else 0f
                    val coarseV = if (wc > 0f) coarse[c][j] / wc else 0f
                    fine[c][i] = fineV * k + coarseV * (1 - k)
                }
                fine[3][i] = 1f
            }
        }
        val top = levels[0].first
        return IntArray(w * h) { i ->
            val r = top[0][i].roundToInt().coerceIn(0, 255)
            val g = top[1][i].roundToInt().coerceIn(0, 255)
            val b = top[2][i].roundToInt().coerceIn(0, 255)
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }
}
