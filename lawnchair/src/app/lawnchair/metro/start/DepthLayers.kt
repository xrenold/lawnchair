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
 * 4. Filling in: when the near layers move, a little of what was behind them shows. That's
 *    painted in by an AI fill (LaMa, Apache-2.0, packed at build time as assets/pane_lama.onnx),
 *    behind the subject in the middle layer too; a simple fill stands in without the model.
 */
object DepthLayers {

    private const val TAG = "depth"
    private const val VERSION = 9 // 9: the scene-sized "subject" is ignored when choosing subjects
    private const val INPAINT = "pane_lama.onnx"
    private const val MODEL = "pane_depth.onnx"

    /** A cut-out layer: its picture and where it sits in the photo. */
    class Layer(val bitmap: Bitmap, val x: Int, val y: Int)

    /** The far scene (the photo's full size, filled behind the nearer layers) and the cut-outs. */
    class Result(val far: Bitmap, val mid: Layer?, val near: Layer?)

    private val executor = Executors.newSingleThreadExecutor()

    private fun dir(context: Context) = File(context.filesDir, "depth").apply { mkdirs() }

    /** What the depth step last did, in a few words (shown under the setting). */
    fun status(context: Context): String =
        context.getSharedPreferences("metro_depth", Context.MODE_PRIVATE).getString("status", null) ?: "not run yet"

    private fun setStatus(context: Context, text: String) {
        context.getSharedPreferences("metro_depth", Context.MODE_PRIVATE).edit().putString("status", text).apply()
        CrashLog.event(TAG, "status: $text")
    }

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
    /** Requests waiting on the photo being prepared now (Start rebuilt meanwhile): answered together. */
    private val waiting = HashMap<String, MutableList<(Result?) -> Unit>>()

    fun request(context: Context, photo: File, w: Int, h: Int, done: (Result?) -> Unit) {
        val app = context.applicationContext
        val key = "$VERSION:${photo.length()}:${photo.lastModified()}:${w}x$h"
        // Already being prepared: wait for that instead of queueing the same work again.
        synchronized(waiting) {
            waiting[key]?.let { it += done; return }
            waiting[key] = mutableListOf(done)
        }
        executor.execute {
            val result = runCatching {
                val saved = loadSaved(app, key)
                if (saved != null) {
                    setStatus(app, "ready (saved): ${saved.near?.let { "subject" } ?: "no subject"}${saved.mid?.let { ", middle layer" } ?: ""}")
                    saved
                } else if (gaveUp(app, key)) {
                    null
                } else {
                    // Noted before starting, cleared after: if Pane is closed meanwhile (the models
                    // need a lot of memory), the next start knows, and stops after two tries
                    // instead of being closed the same way every time.
                    begin(app, key)
                    make(app, photo, w, h).also { r ->
                        r?.let { setStatus(app, "saving…"); save(app, key, it) }
                        finish(app)
                    }
                }
            }.onFailure {
                CrashLog.event(TAG, "couldn't make depth layers", it)
                setStatus(app, "failed: ${it.javaClass.simpleName}: ${it.message?.take(80)}")
                finish(app)
            }.getOrNull()
            val callbacks = synchronized(waiting) { waiting.remove(key).orEmpty() }
            callbacks.forEach { it(result) }
        }
    }

    private fun prefs(context: Context) = context.getSharedPreferences("metro_depth", Context.MODE_PRIVATE)

    private fun begin(context: Context, key: String) {
        val p = prefs(context)
        val tries = if (p.getString("running", null) == key) p.getInt("tries", 0) + 1 else 1
        p.edit().putString("running", key).putInt("tries", tries).putLong("startedAt", System.currentTimeMillis()).commit()
        setStatus(context, if (tries > 1) "preparing… (try $tries: Pane was closed during the last one)" else "preparing…")
    }

    private fun finish(context: Context) {
        prefs(context).edit().remove("running").remove("tries").apply()
    }

    /**
     * Pane was closed twice while preparing this photo: don't try again for a few hours (or until
     * depth parallax is switched off and on), so it isn't closed every time it starts.
     */
    private fun gaveUp(context: Context, key: String): Boolean {
        val p = prefs(context)
        if (p.getString("running", null) != key || p.getInt("tries", 0) < 2) return false
        if (System.currentTimeMillis() - p.getLong("startedAt", 0) > 6 * 3_600_000L) return false
        setStatus(context, "paused: Pane was closed twice while preparing this photo (likely low memory). Turn depth parallax off and on to try again.")
        return true
    }

    /** Lets a paused photo be tried again (depth parallax switched on). */
    fun retry(context: Context) {
        prefs(context).edit().remove("running").remove("tries").apply()
    }

    /**
     * The model packed in the app, as a file (copied out once): ONNX Runtime reads it from there
     * itself, instead of Pane loading tens of MB into its own memory first.
     */
    private fun modelFile(context: Context, asset: String): File? = runCatching {
        val dir = File(context.noBackupFilesDir, "models").apply { mkdirs() }
        val out = File(dir, asset)
        val size = runCatching { context.assets.openFd(asset).use { it.length } }.getOrDefault(-1L)
        if (!out.exists() || (size > 0 && out.length() != size)) {
            val tmp = File(dir, "$asset.tmp")
            context.assets.open(asset).use { input -> tmp.outputStream().use { input.copyTo(it) } }
            tmp.renameTo(out)
        }
        out
    }.getOrNull()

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
        if (!available(context)) {
            setStatus(context, "this build has no depth model")
            return null
        }
        val started = System.currentTimeMillis()
        val decoded = BitmapFactory.decodeFile(photoFile.path) ?: return null
        val photo = if (decoded.width == w && decoded.height == h) decoded else Bitmap.createScaledBitmap(decoded, w, h, true)

        // Working size: half the photo, plenty for masks that are softened anyway.
        val ww = (w / 2).coerceAtLeast(16)
        val wh = (h / 2).coerceAtLeast(16)
        val work = Bitmap.createScaledBitmap(photo, ww, wh, true)
        val px = IntArray(ww * wh)
        work.getPixels(px, 0, ww, 0, 0, ww, wh)

        // 1. The subjects' outlines (ML Kit). The main one (the biggest) is the near layer; any
        // others (birds, a second figure) are the middle layer. Each is erased from the layers
        // behind it. Depth alone can't tell a subject from the ground in front of it (it took the
        // nearby sea along with half a whale), so without an outline there are no layers yet.
        // Nothing is saved then, so it's tried again next time.
        setStatus(context, "finding the subject…")
        val outline = segmentSubjects(context, work)
        val subject = outline?.main
        val subjectArea = subject?.count { it > 0.5f }?.toFloat()?.div(ww * wh) ?: 0f
        if (subject == null || subjectArea !in 0.02f..0.7f) {
            setStatus(context, "one layer: " + if (subject == null) "Google's subject outline isn't available (yet)" else "no clear subject (outline covers ${(subjectArea * 100).roundToInt()}%)")
            return null
        }
        // What's erased behind a subject reaches out to its faintest edge (spray, hair, feathers),
        // so no part of it is left behind in the layers below.
        val near = FloatArray(ww * wh) { smooth(0.35f, 0.65f, subject[it]) }
        val subjectAll = FloatArray(ww * wh) { smooth(0.08f, 0.3f, subject[it]) }
        boxBlur(near, ww, wh, 1)
        val nearArea = near.average().toFloat()
        val hasNear = nearArea in 0.01f..0.75f
        if (!hasNear) return null

        // 2. The middle layer: the other subjects if there are any; otherwise, for photos with
        // real depth (a person, then trees, then hills), the middle band of a depth map. A subject
        // against its backdrop with nothing else (a whale, sky and sea) stays two layers.
        var mid = FloatArray(ww * wh)
        var midFromSubjects = false
        val others = outline?.others
        if (others != null) {
            for (i in mid.indices) mid[i] = smooth(0.35f, 0.65f, others[i]) * (1f - subjectAll[i])
            boxBlur(mid, ww, wh, 1)
            midFromSubjects = mid.average() >= 0.002
        }
        var hasMid = midFromSubjects
        if (midFromSubjects) {
            CrashLog.event(TAG, "middle layer: ${(outline?.count ?: 1) - 1} other subject(s), ${"%.1f".format(mid.average() * 100)}%")
        } else {
            mid = FloatArray(ww * wh)
            setStatus(context, "measuring depth…")
            val depth = estimateDepth(context, photo, ww, wh)
            if (depth != null) {
                normalize(depth)
                // Sharpen its edges against the photo itself.
                val luma = FloatArray(ww * wh) { i ->
                    val c = px[i]
                    (0.299f * ((c shr 16) and 0xFF) + 0.587f * ((c shr 8) and 0xFF) + 0.114f * (c and 0xFF)) / 255f
                }
                val d = guidedFilter(luma, depth, ww, wh, radius = 6, eps = 0.0025f)
                val t2 = otsu(d, 0f, 1f)
                val t1 = otsu(d, 0f, t2)
                for (i in mid.indices) mid[i] = smooth(t1 - 0.03f, t1 + 0.03f, d[i]) * (1f - subjectAll[i])
                boxBlur(mid, ww, wh, 1)
                val midArea = mid.average().toFloat()
                val farMean = meanWhere(d) { it < t1 }
                val midMean = meanWhere(d) { it >= t1 && it < t2 }
                val nearMean = meanWhere(d) { it >= t2 }
                val farArea = d.count { it < t1 }.toFloat() / d.size
                hasMid = midArea in 0.10f..0.60f && farArea >= 0.12f &&
                    midMean - farMean >= 0.22f && nearMean - midMean >= 0.18f
                CrashLog.event(TAG, "depth bands: far ${"%.2f".format(farMean)}, mid ${"%.2f".format(midMean)}, near ${"%.2f".format(nearMean)}; middle layer ${if (hasMid) "used" else "skipped"}")
            }
        }
        CrashLog.event(TAG, "layers: subject ${(nearArea * 100).roundToInt()}%, middle ${if (hasMid) "${"%.1f".format(mid.average() * 100)}%" else "none"}")

        // 4. What's behind each layer, painted in by the AI fill (LaMa); the simple directional
        // fill stands in if the model is missing or fails. Holes start a little outside the
        // layers' edges, so none of their own colour (or soft edge) leaks into the fill.
        //
        // The middle layer first: behind the subject it's filled too, and it reaches in behind
        // the subject as far as it plausibly does (its own coverage, spread inwards), so a
        // drifting subject uncovers the middle distance rather than the far scene.
        var simpleFill = false
        var midSource = photo
        var midAlpha = mid
        if (hasMid && !midFromSubjects) {
            val behindNear = subjectAll.copyOf().also { dilate(it, ww, wh, 6); boxBlur(it, ww, wh, 2) }
            val spread = mid.copyOf().also { boxBlur(it, ww, wh, 12); boxBlur(it, ww, wh, 12) }
            midAlpha = FloatArray(ww * wh) { i -> max(mid[i], (behindNear[i] * (spread[i] * 2.5f)).coerceAtMost(1f)) }
            val midFilled = aiFill(context, px, behindNear, ww, wh) ?: directionalFill(px, behindNear, ww, wh).also { simpleFill = true }
            midSource = composeFilled(photo, midFilled, behindNear, ww, wh)
        }
        // Other subjects are erased out to their faint edges too (a feather's blur).
        val othersAll = if (midFromSubjects) FloatArray(ww * wh) { smooth(0.08f, 0.3f, others!![it]) } else null
        val hole = FloatArray(ww * wh) { i -> max(max(subjectAll[i], othersAll?.get(i) ?: 0f), if (hasMid) midAlpha[i] else 0f) }
        dilate(hole, ww, wh, 6)
        boxBlur(hole, ww, wh, 2)
        setStatus(context, "AI fill behind the subject…")
        val filled = aiFill(context, px, hole, ww, wh) ?: directionalFill(px, hole, ww, wh).also { simpleFill = true }
        val far = composeFilled(photo, filled, hole, ww, wh)

        val result = Result(
            far = far,
            mid = if (hasMid) cutOut(midSource, midAlpha, ww, wh) else null,
            near = if (hasNear) cutOut(photo, near, ww, wh) else null,
        )
        if (midSource !== photo) midSource.recycle()
        CrashLog.event(TAG, "depth layers made in ${System.currentTimeMillis() - started} ms")
        setStatus(
            context,
            "ready: subject ${(nearArea * 100).roundToInt()}%" + (if (hasMid) ", middle layer" else "") +
                (if (simpleFill) ", simple fill (AI fill unavailable)" else ", AI fill") +
                " · ${(System.currentTimeMillis() - started) / 1000}s",
        )
        return result
    }

    /**
     * The photo at full size with its [hole] (working size) replaced by [filled] (working size,
     * scaled up): the real photo stays sharp wherever it isn't covered.
     */
    private fun composeFilled(photo: Bitmap, filled: IntArray, hole: FloatArray, ww: Int, wh: Int): Bitmap {
        val out = Bitmap.createScaledBitmap(Bitmap.createBitmap(filled, ww, wh, Bitmap.Config.ARGB_8888), photo.width, photo.height, true)
            .let { if (it.isMutable) it else it.copy(Bitmap.Config.ARGB_8888, true) }
        val keep = maskBitmap(FloatArray(ww * wh) { 1f - hole[it] }, ww, wh)
        // A photo from a JPEG is marked opaque, and so is its copy: masking it then leaves solid
        // black instead of see-through, hiding the fill (a black subject-shaped hole that showed
        // the phone's own wallpaper). Mark it as able to hold transparency first.
        val sharp = photo.copy(Bitmap.Config.ARGB_8888, true).apply { setHasAlpha(true) }
        applyMask(sharp, keep, Rect(0, 0, ww, wh))
        Canvas(out).drawBitmap(sharp, 0f, 0f, null)
        sharp.recycle()
        return out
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
        val model = modelFile(context, MODEL)?.path ?: return null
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

    /** Subject outlines at the working size: the main (biggest) one, and all the others together. */
    private class Outline(val main: FloatArray, val others: FloatArray?, val count: Int)

    /**
     * The subjects' outlines from ML Kit, each separately. Its model comes through Play
     * services; the manifest asks for it at install, but that may not happen for an APK
     * installed outside the Play Store, so it's asked for here too and waited for (a minute at
     * most).
     */
    private fun segmentSubjects(context: Context, bmp: Bitmap): Outline? = runCatching {
        val subjectOptions = com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions.SubjectResultOptions.Builder()
            .enableConfidenceMask()
            .build()
        val options = com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions.Builder()
            .enableForegroundConfidenceMask()
            .enableMultipleSubjects(subjectOptions)
            .build()
        val client = com.google.mlkit.vision.segmentation.subject.SubjectSegmentation.getClient(options)
        try {
            val sec = java.util.concurrent.TimeUnit.SECONDS
            runCatching {
                val installer = com.google.android.gms.common.moduleinstall.ModuleInstall.getClient(context)
                val request = com.google.android.gms.common.moduleinstall.ModuleInstallRequest.newBuilder().addApi(client).build()
                val response = com.google.android.gms.tasks.Tasks.await(installer.installModules(request), 30, sec)
                if (!response.areModulesAlreadyInstalled()) CrashLog.event(TAG, "subject outline model downloading")
            }.onFailure { CrashLog.event(TAG, "couldn't ask for the subject outline model", it) }
            val image = com.google.mlkit.vision.common.InputImage.fromBitmap(bmp, 0)
            var result: com.google.mlkit.vision.segmentation.subject.SubjectSegmentationResult? = null
            var lastError: Throwable? = null
            // While the model downloads, processing fails ("waiting for the module"): try again.
            for (attempt in 0 until 6) {
                try {
                    result = com.google.android.gms.tasks.Tasks.await(client.process(image), 20, sec)
                    break
                } catch (e: Exception) {
                    lastError = e
                    setStatus(context, "waiting for Google's subject outline model…")
                    Thread.sleep(5000)
                }
            }
            if (result == null) throw lastError ?: IllegalStateException("no outline")
            val w = bmp.width
            val h = bmp.height
            // Each subject's mask covers its own box; placed into a full-size array.
            val masks = result.subjects.mapNotNull { s ->
                val m = s.confidenceMask ?: return@mapNotNull null
                m.rewind()
                val full = FloatArray(w * h)
                for (y in 0 until s.height) {
                    val fy = s.startY + y
                    if (fy !in 0 until h) { for (x in 0 until s.width) m.get(); continue }
                    for (x in 0 until s.width) {
                        val v = m.get()
                        val fx = s.startX + x
                        if (fx in 0 until w) full[fy * w + fx] = v
                    }
                }
                full
            }
            val n = (w * h).toFloat()
            val areas = masks.map { m -> m.count { it > 0.5f } / n }
            CrashLog.event(TAG, "outline: ${masks.size} subject(s): " + areas.joinToString { "${"%.1f".format(it * 100)}%" })
            // A "subject" covering most of the picture is the scene itself (a big sun, the sky),
            // not something standing in it; tiny specks are noise.
            val usable = masks.indices.filter { areas[it] in 0.001f..0.6f }
            val main = usable.filter { areas[it] >= 0.02f }.maxByOrNull { areas[it] }
            if (main == null) {
                // No separate subject to go by: the whole foreground, if it's a sensible size.
                val fg = result.foregroundConfidenceMask ?: return@runCatching null
                fg.rewind()
                val all = FloatArray(w * h).also { fg.get(it) }
                CrashLog.event(TAG, "outline: using the whole foreground (${"%.1f".format(all.count { it > 0.5f } / n * 100)}%)")
                return@runCatching Outline(all, null, 1)
            }
            val rest = usable.filter { it != main }
            val others = if (rest.isNotEmpty()) {
                FloatArray(w * h).also { o -> for (k in rest) { val m = masks[k]; for (i in o.indices) if (m[i] > o[i]) o[i] = m[i] } }
            } else {
                null
            }
            Outline(masks[main], others, 1 + rest.size)
        } finally {
            client.close()
        }
    }.onFailure { CrashLog.event(TAG, "subject outline unavailable", it) }.getOrNull()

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
     * LaMa (Apache-2.0; trained on the Places2 photos), the int4/int8 export: a 512×512 picture
     * (RGB 0..1) and mask (1 = fill), giving RGB 0..255. The area around the hole is cut out,
     * scaled to 512, filled, scaled back and blended in by the soft hole. Null if the model isn't
     * packed or can't run (the caller then uses the simple fill).
     */
    private fun aiFill(context: Context, px: IntArray, hole: FloatArray, w: Int, h: Int): IntArray? = runCatching {
        val bytes = modelFile(context, INPAINT)?.path ?: return@runCatching null
        val started = System.currentTimeMillis()
        // The hole's box, with room around it for the model to see what surrounds it.
        var l = w; var t = h; var r = -1; var b = -1
        for (y in 0 until h) for (x in 0 until w) {
            if (hole[y * w + x] > 0.05f) {
                if (x < l) l = x
                if (x > r) r = x
                if (y < t) t = y
                if (y > b) b = y
            }
        }
        if (r < l) return@runCatching px.copyOf()
        val margin = max(32, (max(r - l, b - t) * 0.3f).toInt())
        val cl = max(0, l - margin); val ct = max(0, t - margin)
        val cr = min(w, r + 1 + margin); val cb = min(h, b + 1 + margin)
        val cw = cr - cl; val chh = cb - ct
        val size = 512
        val plane = size * size
        val img = FloatArray(3 * plane)
        val mask = FloatArray(plane)
        // Crop → 512 (bilinear) for the picture and mask.
        for (y in 0 until size) {
            val fy = ((y + 0.5f) * chh / size - 0.5f).coerceIn(0f, (chh - 1).toFloat())
            val y0 = fy.toInt(); val y1 = min(y0 + 1, chh - 1); val ty = fy - y0
            for (x in 0 until size) {
                val fx = ((x + 0.5f) * cw / size - 0.5f).coerceIn(0f, (cw - 1).toFloat())
                val x0 = fx.toInt(); val x1 = min(x0 + 1, cw - 1); val tx = fx - x0
                val i00 = (ct + y0) * w + cl + x0; val i01 = (ct + y0) * w + cl + x1
                val i10 = (ct + y1) * w + cl + x0; val i11 = (ct + y1) * w + cl + x1
                val o = y * size + x
                for (c in 0..2) {
                    val sh = 16 - 8 * c
                    fun ch(i: Int) = ((px[i] shr sh) and 0xFF).toFloat()
                    val top = ch(i00) * (1 - tx) + ch(i01) * tx
                    val bot = ch(i10) * (1 - tx) + ch(i11) * tx
                    img[c * plane + o] = (top * (1 - ty) + bot * ty) / 255f
                }
                val hm = max(max(hole[i00], hole[i01]), max(hole[i10], hole[i11]))
                // Any part of a hole counts as a hole (the model wants a hard mask).
                mask[o] = if (hm > 0.05f) 1f else 0f
                // Blank what's to be erased: this export doesn't do it itself, and a model that
                // can still see the subject paints it back in (a faded copy behind the real one).
                if (mask[o] > 0f) for (c in 0..2) img[c * plane + o] = 0f
            }
        }
        val env = ai.onnxruntime.OrtEnvironment.getEnvironment()
        val options = ai.onnxruntime.OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(4)
            // Needed by this export (int4/int8 weights).
            addConfigEntry("session.disable_quant_qdq", "1")
        }
        val out = FloatArray(3 * plane)
        env.createSession(bytes, options).use { session ->
            val names = session.inputNames.toList()
            val maskName = names.firstOrNull { it.contains("mask", ignoreCase = true) } ?: names.getOrNull(1) ?: return@runCatching null
            val imageName = names.firstOrNull { it != maskName } ?: return@runCatching null
            ai.onnxruntime.OnnxTensor.createTensor(env, FloatBuffer.wrap(img), longArrayOf(1, 3, size.toLong(), size.toLong())).use { imgT ->
                ai.onnxruntime.OnnxTensor.createTensor(env, FloatBuffer.wrap(mask), longArrayOf(1, 1, size.toLong(), size.toLong())).use { maskT ->
                    session.run(mapOf(imageName to imgT, maskName to maskT)).use { res ->
                        val fb = (res.get(0) as ai.onnxruntime.OnnxTensor).floatBuffer
                        if (fb.remaining() < 3 * plane) return@runCatching null
                        fb.get(out, 0, 3 * plane)
                    }
                }
            }
        }
        // Back to the crop's size (bilinear), blended in by the soft hole.
        val result = px.copyOf()
        for (y in 0 until chh) {
            val fy = ((y + 0.5f) * size / chh - 0.5f).coerceIn(0f, (size - 1).toFloat())
            val y0 = fy.toInt(); val y1 = min(y0 + 1, size - 1); val ty = fy - y0
            for (x in 0 until cw) {
                val i = (ct + y) * w + cl + x
                val k = hole[i].coerceIn(0f, 1f)
                if (k <= 0f) continue
                val fx = ((x + 0.5f) * size / cw - 0.5f).coerceIn(0f, (size - 1).toFloat())
                val x0 = fx.toInt(); val x1 = min(x0 + 1, size - 1); val tx = fx - x0
                var rgb = 0
                for (c in 0..2) {
                    val base = c * plane
                    val top = out[base + y0 * size + x0] * (1 - tx) + out[base + y0 * size + x1] * tx
                    val bot = out[base + y1 * size + x0] * (1 - tx) + out[base + y1 * size + x1] * tx
                    val v = (top * (1 - ty) + bot * ty).coerceIn(0f, 255f)
                    val orig = ((px[i] shr (16 - 8 * c)) and 0xFF).toFloat()
                    rgb = (rgb shl 8) or (orig * (1 - k) + v * k).roundToInt().coerceIn(0, 255)
                }
                result[i] = (0xFF shl 24) or rgb
            }
        }
        CrashLog.event(TAG, "AI fill of ${cw}x$chh in ${System.currentTimeMillis() - started} ms")
        result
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
