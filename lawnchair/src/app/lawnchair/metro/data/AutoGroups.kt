package app.lawnchair.metro.data

/**
 * Splits a run of tiles into Start's automatic groups: where the automatic gaps fall (between
 * the glance area and the easy-reach area of the first screen, then at uneven intervals below
 * it). Auto layout and older layouts without groups use this; after that the groups are real
 * groups on Start and stay put.
 */
object AutoGroups {

    /** Rows above which a new group starts, for [tiles] packed on [columns] with [screenRows] rows on screen. */
    fun gapRows(tiles: List<MetroTile>, columns: Int, screenRows: Int): Pair<IntArray, IntArray> {
        val packer = TilePacker(columns)
        val rowOf = IntArray(tiles.size)
        tiles.forEachIndexed { i, t -> rowOf[i] = packer.place(t.size).second }
        val usedRows = packer.usedRows
        if (usedRows < 4 || screenRows <= 0) return IntArray(0) to rowOf
        val crossing = BooleanArray(usedRows + 1)
        tiles.forEachIndexed { i, t ->
            for (r in rowOf[i] + 1 until rowOf[i] + t.size.rowSpan) if (r <= usedRows) crossing[r] = true
        }
        fun clean(r: Int) = r in 2 until usedRows && !crossing[r]
        val out = ArrayList<Int>()
        val screenBlocks = maxOf(2, screenRows / 2)
        val thumbBlocks = maxOf(1, Math.round(screenBlocks * 0.4f))
        val split = (screenBlocks - thumbBlocks) * 2
        intArrayOf(0, 1, -1, 2, -2).map { split + it }.firstOrNull(::clean)?.let { out += it }
        val intervals = intArrayOf(2, 3, 2, 1, 3)
        var next = screenBlocks * 2
        var k = 0
        while (next < usedRows) {
            val r = (next until usedRows).firstOrNull { clean(it) && out.none { g -> kotlin.math.abs(g - it) < 2 } } ?: break
            out += r
            next = r + intervals[k++ % intervals.size] * 2
        }
        return out.sorted().toIntArray() to rowOf
    }

    /** [tiles] in their automatic groups, in order (never empty groups). */
    fun split(tiles: List<MetroTile>, columns: Int, screenRows: Int): List<List<MetroTile>> {
        if (tiles.isEmpty()) return emptyList()
        val (gaps, rowOf) = gapRows(tiles, columns, screenRows)
        val groups = ArrayList<MutableList<MetroTile>>()
        groups += ArrayList<MetroTile>()
        var g = 0
        tiles.forEachIndexed { i, t ->
            // A tile packed into an earlier hole stays with the group it's listed in.
            while (g < gaps.size && rowOf[i] >= gaps[g]) {
                g++
                if (groups.last().isNotEmpty()) groups += ArrayList<MetroTile>()
            }
            groups.last() += t
        }
        return groups.filter { it.isNotEmpty() }
    }

    /** [tiles] as automatic groups, each with its (invisible) header. */
    fun grouped(tiles: List<MetroTile>, columns: Int, screenRows: Int, firstId: Long): List<MetroTile> {
        var id = firstId
        return split(tiles, columns, screenRows).flatMap { listOf(MetroTile.autoGroup(id++)) + it }
    }
}
