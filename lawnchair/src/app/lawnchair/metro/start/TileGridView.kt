package app.lawnchair.metro.start

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import app.lawnchair.metro.data.TileSize

/**
 * Lays out [TileView]s on the Windows Phone grid.
 *
 * The grid is [columns] small-tile cells wide and runs edge to edge. Tiles are placed in list
 * order, each at the first free spot scanning top-to-bottom, left-to-right, so the Start screen
 * never has gaps the user didn't create. As on Windows Phone, tiles two or more cells wide only
 * start on even columns and rows, keeping medium tiles lined up in 2×2 blocks.
 *
 * Gaps: Start is broken into loose groups by slightly wider spaces between some rows, purely
 * for rhythm. They're placed automatically wherever no tile crosses the row line: one between
 * the live tiles at the top of the first screen and the easy-reach apps below them, then at
 * uneven intervals further down. Because they follow the tiles, they re-settle on their own
 * after tiles are moved.
 *
 * Groups you made ([GroupHeaderView]) start on a fresh row below everything before them, under
 * their header; the automatic gaps still break up the tiles inside each group.
 *
 * An optional [footer] (the app-list arrow) sits below the last tile, so it only comes into
 * view at the end of the list, as on Windows Phone.
 */
class TileGridView(context: Context) : ViewGroup(context) {

    /**
     * Windows Phone 8.1 window mode: everything except the tiles is painted black, so the
     * fixed wallpaper only shows through the tiles. The mask is drawn here, in the same view
     * as the tiles, so it scrolls with them in lockstep. Each hole takes the tile's current
     * transform, so when a tile flips or is pressed, the window itself flips and shrinks.
     */
    var windowMode = false
        set(value) {
            field = value
            setWillNotDraw(!value)
            invalidate()
        }

    var columns = 4
        set(value) {
            field = value
            requestLayout()
        }

    /** Shown under the last tile, right-aligned. */
    var footer: View? = null
        set(value) {
            field?.let { removeView(it) }
            field = value
            value?.let { addView(it) }
        }
    var footerSize = dp(44f).toInt()
    private val footerMargin = dp(20f).toInt()

    private val gutter = Math.round(dp(5.625f))
    var topPadding = dp(36f).toInt()
    /** Bottom system inset (gesture bar), kept clear below the footer. */
    var bottomInset = 0

    /** Cell positions from the last layout pass, parallel to [tiles]: [col, row]. */
    private var positions = IntArray(0)
    private var cellSize = 0
    private var contentBottom = 0

    private val holePath = Path()
    private val tileRectPath = Path()

    /**
     * Display order of the tiles. Kept separately from child order so a tile can be moved
     * while it is being dragged (re-adding the dragged view would cancel the touch).
     */
    private var order: List<View>? = null

    /** App and widget tiles, in display order (excludes the footer arrow). */
    val tiles: List<View>
        get() {
            val children = (0 until childCount).map { getChildAt(it) }.filter { it is TileHolder }
            val o = order ?: return children
            return o.filter { it.parent === this } + children.filter { it !in o }
        }

    private fun View.holder() = this as TileHolder

    fun setOrder(views: List<View>) {
        order = views
        staticValid = false
    }

    /** The tile being dragged: it follows the finger, so reflow animation skips it. */
    var draggedView: View? = null

    private var pendingReflow: Map<View, Pair<Int, Int>>? = null

    /** Lays out again and slides tiles from their old spots to their new ones. */
    fun animateReflow() {
        pendingReflow = tiles.associateWith { it.left to it.top }
        requestLayout()
    }

    /** Height of one row of small tiles, including the gap. */
    val rowPitch: Int get() = cellSize + gutter

    /** Extra space of a group gap, about half a small tile. */
    val groupGap: Int get() = (cellSize * 0.42f).toInt()

    /**
     * Height of the visible area (the scroller), set by the owner. Gaps depend on how many rows
     * make up the first screen.
     */
    var viewportHeight = 0
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
        }

    /** The cell row a tile sits in (from the last layout), or -1. */
    fun cellRowOf(view: View): Int {
        val i = tiles.indexOf(view)
        return if (i < 0 || i * 2 + 1 >= positions.size) -1 else positions[i * 2 + 1]
    }

    /** Space above the first row: half a group gap. */
    val topSpace: Int get() = groupGap / 4

    /** Rows before which a group gap sits. */
    private var gapRows = IntArray(0)

    /** Rows an automatic gap sits above (where one of Start's own groups starts). */
    val automaticGapRows: IntArray get() = gapRows

    /** Groups you made: the row each starts at, and the height of its header above that row. */
    private var headerRows = IntArray(0)
    /** Which of [headerRows] are automatic marks (automatic tiles carry on there) rather than your groups. */
    private var headerAuto = BooleanArray(0)

    /** Whether [row] is among Start's own tiles (not in a group you made). */
    private fun isAutoRow(row: Int): Boolean {
        var k = -1
        for (j in headerRows.indices) if (headerRows[j] <= row) k = j
        return k < 0 || headerAuto[k]
    }

    /** Rows from [row] back to where its stretch of automatic tiles starts, and on to where it ends. */
    private fun autoRoom(row: Int, usedRows: Int): Pair<Int, Int> {
        val start = headerRows.filter { it <= row }.maxOrNull() ?: 0
        val end = headerRows.filter { it > row }.minOrNull() ?: usedRows
        return (row - start) to (end - row)
    }
    private var headerBands = IntArray(0)

    /** Extra space above [row] from the headers of groups starting at or before it. */
    private fun headerSpace(row: Int): Int {
        var s = 0
        for (k in headerRows.indices) if (headerRows[k] <= row) s += headerBands[k]
        return s
    }

    /** Rows of small tiles that fit in [viewportHeight] below the top inset (top space and one gap allowed). */
    fun rowsInViewport(viewportHeight: Int): Int =
        ((viewportHeight - topPadding - bottomInset - topSpace - groupGap + gutter) / rowPitch.coerceAtLeast(1)).coerceAtLeast(2)

    /** Top of cell row [row], counting the group gaps above it. */
    private fun rowTop(row: Int): Int =
        topPadding + topSpace + row * (cellSize + gutter) + groupGap * gapRows.count { it <= row } + headerSpace(row)

    /** Picks group-gap rows from where the tiles sit (see the class comment). */
    private fun computeGaps(tileViews: List<View>, usedRows: Int) {
        val viewport = viewportHeight
        if (viewport <= 0 || usedRows < 4) {
            gapRows = IntArray(0)
            return
        }
        val crossing = BooleanArray(usedRows + 1)
        tileViews.forEachIndexed { i, v ->
            if (v is GroupHeaderView) return@forEachIndexed
            val top = positions[i * 2 + 1]
            for (r in top + 1 until top + v.holder().tile.size.rowSpan) if (r <= usedRows) crossing[r] = true
        }
        // Automatic gaps only among Start's own tiles (a group you made stays together), and not
        // right next to one of your groups, which is already set apart.
        fun clean(r: Int): Boolean {
            if (r !in 2 until usedRows || crossing[r] || !isAutoRow(r)) return false
            val (before, after) = autoRoom(r, usedRows)
            return before >= 2 && after >= 2
        }
        val out = ArrayList<Int>()
        val screenRows = rowsInViewport(viewport)
        val screenBlocks = maxOf(2, screenRows / 2)
        val thumbBlocks = maxOf(1, Math.round(screenBlocks * 0.4f))
        // Between the glance area and the easy-reach area of the first screen.
        val split = (screenBlocks - thumbBlocks) * 2
        intArrayOf(0, 1, -1, 2, -2).map { split + it }.firstOrNull(::clean)?.let { out += it }
        // Below the first screen, at uneven intervals so the groups don't become a pattern.
        val intervals = intArrayOf(2, 3, 2, 1, 3)
        var next = screenBlocks * 2
        var k = 0
        while (next < usedRows) {
            val r = (next until usedRows).firstOrNull { clean(it) && out.none { g -> kotlin.math.abs(g - it) < 2 } } ?: break
            out += r
            next = r + intervals[k++ % intervals.size] * 2
        }
        gapRows = out.sorted().toIntArray()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        cellSize = ((width - gutter * (columns - 1)) / columns).coerceAtLeast(1)

        val tileViews = tiles
        val rows = pack(tileViews)
        for (child in tileViews) {
            if (child is GroupHeaderView) {
                child.emptyHeight = cellSize
                val h = child.bandHeight + if (child.empty) cellSize else 0
                child.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
                continue
            }
            val size = child.holder().tile.size
            val span = size.span.coerceAtMost(columns)
            val w = span * cellSize + (span - 1) * gutter
            val h = size.rowSpan * cellSize + (size.rowSpan - 1) * gutter
            child.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
        }
        footer?.measure(
            MeasureSpec.makeMeasureSpec(footerSize, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(footerSize, MeasureSpec.EXACTLY),
        )
        computeGaps(tileViews, rows)
        val contentHeight = (if (rows == 0) 0 else rows * cellSize + (rows - 1) * gutter + groupGap * gapRows.size) + headerBands.sum()
        // Start opens with the same pause that separates its groups.
        contentBottom = topPadding + topSpace + contentHeight
        val footerSpace = if (footer != null) footerMargin * 2 + footerSize else dp(24f).toInt()
        var height = contentBottom + footerSpace + bottomInset
        // ScrollView's fillViewport passes the screen height; never be shorter than that, so the
        // window-mode mask always covers the whole screen.
        if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) {
            height = maxOf(height, MeasureSpec.getSize(heightMeasureSpec))
        }
        setMeasuredDimension(width, height)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        tiles.forEachIndexed { i, child ->
            if (child is GroupHeaderView) {
                // The header sits in the space just above its group's first row.
                val top = rowTop(positions[i * 2 + 1]) - child.bandHeight
                child.layout(0, top, child.measuredWidth, top + child.measuredHeight)
                return@forEachIndexed
            }
            val left = positions[i * 2] * (cellSize + gutter)
            val top = rowTop(positions[i * 2 + 1])
            child.layout(left, top, left + child.measuredWidth, top + child.measuredHeight)
        }
        footer?.let {
            val right = width - footerMargin
            val top = contentBottom + footerMargin
            it.layout(right - footerSize, top, right, top + footerSize)
        }
        pendingReflow?.let { before ->
            pendingReflow = null
            for ((view, pos) in before) {
                if (view === draggedView || view.parent !== this) continue
                val dx = (pos.first - view.left).toFloat()
                val dy = (pos.second - view.top).toFloat()
                if (dx == 0f && dy == 0f) continue
                view.translationX = dx
                view.translationY = dy
                view.animate().translationX(0f).translationY(0f).setDuration(200)
                    .setInterpolator(android.view.animation.DecelerateInterpolator(1.6f))
                    .setUpdateListener { invalidate() }.start()
            }
        }
        staticValid = false
        if (windowMode) invalidate() // tile holes moved
    }

    /**
     * The black around tiles at rest is one shape, [staticHoles]: the whole grid with a hole per
     * tile (even-odd fill; resting tiles never overlap). It's drawn as is, frame after frame, so
     * the GPU can reuse it rather than cutting every tile out of the screen each frame. Only
     * tiles that are moving (flipping, pressed, wiggling, dragged) are cut out per frame, and
     * only while something moves. The shape is rebuilt when the layout changes or a different
     * set of tiles is moving.
     */
    private val staticHoles = Path().apply { fillType = Path.FillType.EVEN_ODD }
    private val maskPaint = Paint().apply { color = Color.BLACK }
    private var staticW = 0
    private var staticH = 0
    private var staticValid = false
    private val staticMovers = HashSet<View>()
    private val movers = HashSet<View>()

    private fun isMoving(c: View) = c !is GroupHeaderView && (c.holder().lifted || !c.matrix.isIdentity)

    override fun onDraw(canvas: Canvas) {
        if (!windowMode) return
        val all = tiles
        movers.clear()
        for (c in all) if (c.visibility == View.VISIBLE && isMoving(c)) movers += c
        if (!staticValid || movers != staticMovers || staticW != width || staticH != height) {
            staticHoles.rewind()
            staticHoles.fillType = Path.FillType.EVEN_ODD
            // Reaches a screen beyond each end: pulled past the top or bottom (the bounce), the
            // space uncovered must stay black too.
            val beyond = resources.displayMetrics.heightPixels.toFloat()
            staticHoles.addRect(0f, -beyond, width.toFloat(), height + beyond, Path.Direction.CW)
            staticW = width
            staticH = height
            for (c in all) {
                // Group headers sit on the black, not windows onto the background.
                if (c.visibility != View.VISIBLE || c in movers || c is GroupHeaderView) continue
                staticHoles.addRect(c.left.toFloat(), c.top.toFloat(), c.right.toFloat(), c.bottom.toFloat(), Path.Direction.CW)
            }
            staticMovers.clear()
            staticMovers += movers
            staticValid = true
        }
        holePath.rewind()
        for (c in movers) {
            val h = c.holder()
            tileRectPath.rewind()
            if (h.lifted) {
                // Dragged tile: its window sits inside its black frame, on top of the others.
                val b = h.liftBorder
                tileRectPath.addRect(b, b, c.width - b, c.height - b, Path.Direction.CW)
            } else {
                // Flipping, pressed or wiggling: the hole takes the tile's projected shape.
                tileRectPath.addRect(0f, 0f, c.width.toFloat(), c.height.toFloat(), Path.Direction.CW)
            }
            tileRectPath.transform(c.matrix)
            tileRectPath.offset(c.left.toFloat(), c.top.toFloat())
            holePath.addPath(tileRectPath)
        }
        if (holePath.isEmpty) {
            canvas.drawPath(staticHoles, maskPaint)
        } else {
            val save = canvas.save()
            canvas.clipOutPath(holePath)
            canvas.drawPath(staticHoles, maskPaint)
            canvas.restoreToCount(save)
        }
    }

    /** Places every tile; returns the number of rows used. */
    private fun pack(tileViews: List<View>): Int {
        positions = IntArray(tileViews.size * 2)
        val packer = app.lawnchair.metro.data.TilePacker(columns)
        val hRows = ArrayList<Int>()
        val hBands = ArrayList<Int>()
        val hAuto = ArrayList<Boolean>()
        tileViews.forEachIndexed { i, view ->
            if (view is GroupHeaderView) {
                val start = packer.startGroup()
                positions[i * 2] = 0
                positions[i * 2 + 1] = start
                view.autoBand = groupGap
                // Nothing in it yet: a row is kept free, where tiles can be dropped.
                view.empty = !view.isAuto && tileViews.getOrNull(i + 1).let { it == null || it is GroupHeaderView }
                if (view.empty) packer.reserve(1)
                hRows += start
                hBands += view.bandHeight
                hAuto += view.isAuto
                return@forEachIndexed
            }
            val (col, row) = packer.place(view.holder().tile.size)
            positions[i * 2] = col
            positions[i * 2 + 1] = row
        }
        headerRows = hRows.toIntArray()
        headerBands = hBands.toIntArray()
        headerAuto = hAuto.toBooleanArray()
        return packer.usedRows
    }

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
}
