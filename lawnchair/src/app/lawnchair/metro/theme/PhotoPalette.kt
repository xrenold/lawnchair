package app.lawnchair.metro.theme

import android.content.Context
import android.graphics.BitmapFactory
import android.os.SystemClock
import androidx.core.graphics.ColorUtils
import androidx.palette.graphics.Palette
import app.lawnchair.metro.start.ParallaxBackgroundView

/**
 * Colours taken from Pane's own background photo, for tiles and icon squares (instead of the
 * system's wallpaper palette, which can be quite different from the photo Pane shows). Each
 * colour is kept deep enough for white glyphs and text on it.
 */
object PhotoPalette {

    private var stamp = Long.MIN_VALUE
    private var checkedAt = 0L
    private var colors: IntArray = IntArray(0)

    /** The photo's colours, main one first; empty when there's no photo. */
    @Synchronized
    fun colors(context: Context): IntArray {
        val now = SystemClock.uptimeMillis()
        if (now - checkedAt < 1000 && stamp != Long.MIN_VALUE) return colors
        checkedAt = now
        val file = ParallaxBackgroundView.file(context)
        val modified = if (file.exists()) file.lastModified() else 0L
        if (modified == stamp) return colors
        stamp = modified
        colors = if (modified == 0L) IntArray(0) else runCatching { extract(file.path) }.getOrDefault(IntArray(0))
        return colors
    }

    private fun extract(path: String): IntArray {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 160) sample *= 2
        val bmp = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return IntArray(0)
        val palette = Palette.from(bmp).maximumColorCount(16).generate()
        bmp.recycle()
        // Coloured swatches, most of the photo first; greys only if there's nothing else.
        val swatches = listOfNotNull(
            palette.darkVibrantSwatch, palette.vibrantSwatch, palette.mutedSwatch,
            palette.darkMutedSwatch, palette.lightVibrantSwatch, palette.lightMutedSwatch,
        ).distinctBy { it.rgb }
        val hsl = FloatArray(3)
        val colourful = swatches.filter { ColorUtils.colorToHSL(it.rgb, hsl); hsl[1] >= 0.2f }
        val picked = (colourful.ifEmpty { swatches }).sortedByDescending { it.population }
        return picked.map { deep(it.rgb) }.distinct().toIntArray()
    }

    /** The same hue, deep enough for white on top. */
    private fun deep(color: Int): Int {
        val hsl = FloatArray(3)
        ColorUtils.colorToHSL(color, hsl)
        hsl[2] = hsl[2].coerceIn(0.26f, 0.42f)
        hsl[1] = hsl[1].coerceAtMost(0.75f)
        return ColorUtils.HSLToColor(hsl)
    }
}
