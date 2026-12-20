package com.example.myai.util

object PptTableLayout {

    data class Cell(
        val shape: PptBinary.EscherShape,
        val blocks: List<PptBinary.StyledBlock>,
        val left: Double,
        val top: Double,
        val right: Double,
        val bottom: Double,
        val text: String
    )

    data class Table(
        val rows: List<List<Cell>>,
        val xLines: DoubleArray,
        val yLines: DoubleArray,
        val left: Double,
        val top: Double,
        val right: Double,
        val bottom: Double
    ) {
        fun contains(sp: PptBinary.EscherShape): Boolean {
            val b = sp.boundsUnits()
            val x = (b[0] + b[2]) / 16.0
            val y = (b[1] + b[3]) / 16.0
            return x in left - 1.0..right + 1.0 && y in top - 1.0..bottom + 1.0
        }
    }

    fun detect(
        ppt: PptBinary,
        shapes: List<PptBinary.EscherShape>,
        codepage: Int,
        master: PptBinary.Rec?,
        fonts: List<String>
    ): Table? {
        val cells = ArrayList<Cell>()
        for (sp in shapes) {
            if (sp.isDeleted || sp.isGroup || sp.phType >= 0 || sp.fillBlipIndexes().isNotEmpty()) continue
            val blocks = runCatching { ppt.styledShape(sp.rec, codepage, master, fonts) }.getOrDefault(emptyList())
            val text = blocks.joinToString("\n") { it.text }.trim()
            if (text.isEmpty()) continue
            val b = sp.boundsUnits()
            val left = PptBinary.toPoints(b[0])
            val top = PptBinary.toPoints(b[1])
            val right = PptBinary.toPoints(b[2])
            val bottom = PptBinary.toPoints(b[3])
            if (right - left > 4 && bottom - top > 2) cells.add(Cell(sp, blocks, left, top, right, bottom, text))
        }
        if (cells.size < 6) return null
        for (i in cells.indices) for (j in i + 1 until cells.size) {
            val a = cells[i]; val b = cells[j]
            val ox = minOf(a.right, b.right) - maxOf(a.left, b.left)
            val oy = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
            if (ox > 1 && oy > 1 && ox * oy > 0.15 * minOf(
                    (a.right - a.left) * (a.bottom - a.top),
                    (b.right - b.left) * (b.bottom - b.top)
                )) return null
        }
        val heights = cells.map { it.bottom - it.top }.sorted()
        val tol = (heights[heights.size / 2] * 0.6).coerceAtLeast(4.0)
        val rows = ArrayList<MutableList<Cell>>()
        for (c in cells.sortedWith(compareBy({ it.top }, { it.left }))) {
            val row = rows.lastOrNull()
            if (row != null && kotlin.math.abs(c.top - row.first().top) <= tol) row.add(c)
            else rows.add(mutableListOf(c))
        }
        if (rows.size < 2) return null
        val cols = rows.maxOf { it.size }
        if (cols < 2 || rows.count { it.size == cols } < rows.size * 0.6) return null
        val ordered = rows.map { it.sortedBy { c -> c.left } }

        val cellLeft = cells.minOf { it.left }
        val cellTop = cells.minOf { it.top }
        val cellRight = cells.maxOf { it.right }
        val cellBottom = cells.maxOf { it.bottom }
        val vLines = ArrayList<Double>()
        val hLines = ArrayList<Double>()
        for (sp in shapes) {
            if (sp.isDeleted || sp.isGroup || sp.phType >= 0 || sp.fillBlipIndexes().isNotEmpty()) continue
            val blocks = runCatching { ppt.styledShape(sp.rec, codepage, master, fonts) }.getOrDefault(emptyList())
            if (blocks.any { it.text.isNotBlank() }) continue
            val b = sp.boundsUnits()
            val left = PptBinary.toPoints(b[0])
            val top = PptBinary.toPoints(b[1])
            val right = PptBinary.toPoints(b[2])
            val bottom = PptBinary.toPoints(b[3])
            val w = right - left
            val h = bottom - top
            if (w <= 8 && h >= 20 && bottom >= cellTop - 20 && top <= cellBottom + 20 &&
                (left + right) / 2 in cellLeft - 20..cellRight + 20
            ) vLines.add((left + right) / 2)
            if (h <= 8 && w >= 20 && right >= cellLeft - 20 && left <= cellRight + 20 &&
                (top + bottom) / 2 in cellTop - 20..cellBottom + 20
            ) hLines.add((top + bottom) / 2)
        }
        val xs = cluster(vLines, 2.0)
        val ys = cluster(hLines, 2.0)
        val xBounds = if (xs.size == cols + 1) xs else fallbackLines(ordered, cols, horizontal = true)
        val yBounds = if (ys.size == rows.size + 1) ys else fallbackLines(ordered, rows.size, horizontal = false)
        return Table(ordered, xBounds, yBounds, xBounds.first(), yBounds.first(), xBounds.last(), yBounds.last())
    }

    private fun fallbackLines(rows: List<List<Cell>>, count: Int, horizontal: Boolean): DoubleArray {
        if (horizontal) {
            val start = (rows.mapNotNull { it.firstOrNull()?.left }.minOrNull() ?: 0.0) - 6
            val end = (rows.mapNotNull { it.lastOrNull()?.right }.maxOrNull() ?: start + 1) + 6
            val out = DoubleArray(count + 1)
            out[0] = start
            out[count] = end
            for (i in 1 until count) {
                val lefts = rows.mapNotNull { it.getOrNull(i - 1)?.right }
                val rights = rows.mapNotNull { it.getOrNull(i)?.left }
                out[i] = if (lefts.isNotEmpty() && rights.isNotEmpty()) {
                    (lefts.average() + rights.average()) / 2
                } else {
                    start + (end - start) * i / count
                }
            }
            return out
        }
        val start = (rows.firstOrNull()?.firstOrNull()?.top ?: 0.0) - 6
        val end = (rows.lastOrNull()?.lastOrNull()?.bottom ?: start + 1) + 6
        val out = DoubleArray(count + 1)
        out[0] = start
        out[count] = end
        for (i in 1 until count) {
            val bottoms = rows.getOrNull(i - 1).orEmpty().map { it.bottom }
            val tops = rows.getOrNull(i).orEmpty().map { it.top }
            out[i] = if (bottoms.isNotEmpty() && tops.isNotEmpty()) {
                (bottoms.average() + tops.average()) / 2
            } else {
                start + (end - start) * i / count
            }
        }
        return out
    }

    private fun cluster(values: List<Double>, tolerance: Double): DoubleArray {
        if (values.isEmpty()) return DoubleArray(0)
        val sorted = values.sorted()
        val groups = ArrayList<MutableList<Double>>()
        for (v in sorted) {
            val g = groups.lastOrNull()
            if (g != null && kotlin.math.abs(v - g.average()) <= tolerance) g.add(v) else groups.add(mutableListOf(v))
        }
        return groups.map { it.average() }.toDoubleArray()
    }
}
