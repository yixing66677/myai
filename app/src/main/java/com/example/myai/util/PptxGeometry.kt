package com.example.myai.util

import android.graphics.Path
import android.graphics.RectF
import org.w3c.dom.Element
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

object PptxGeometry {

    data class CustomPaths(val fill: Path, val stroke: Path)

    fun custom(geometry: Element, r: RectF): CustomPaths? {
        val xmlPaths = geometry.child("pathLst")?.children("path").orEmpty()
        if (xmlPaths.isEmpty()) return null
        val fillPath = Path()
        val strokePath = Path()
        var parsed = false
        for (xmlPath in xmlPaths) {
            val width = xmlPath.attr("w").toFloatOrNull()?.takeIf { it > 0f } ?: return null
            val height = xmlPath.attr("h").toFloatOrNull()?.takeIf { it > 0f } ?: return null
            val sx = r.width() / width
            val sy = r.height() / height
            val path = Path()
            for (command in xmlPath.childElements()) {
                when (command.localName) {
                    "moveTo" -> {
                        val pt = command.child("pt") ?: return null
                        path.moveTo(r.left + pt.x(sx), r.top + pt.y(sy))
                        parsed = true
                    }
                    "lnTo" -> {
                        val pt = command.child("pt") ?: return null
                        path.lineTo(r.left + pt.x(sx), r.top + pt.y(sy))
                    }
                    "cubicBezTo" -> {
                        val pts = command.children("pt")
                        if (pts.size != 3) return null
                        path.cubicTo(
                            r.left + pts[0].x(sx), r.top + pts[0].y(sy),
                            r.left + pts[1].x(sx), r.top + pts[1].y(sy),
                            r.left + pts[2].x(sx), r.top + pts[2].y(sy)
                        )
                    }
                    "quadBezTo" -> {
                        val pts = command.children("pt")
                        if (pts.size != 2) return null
                        path.quadTo(
                            r.left + pts[0].x(sx), r.top + pts[0].y(sy),
                            r.left + pts[1].x(sx), r.top + pts[1].y(sy)
                        )
                    }
                    "close" -> path.close()
                    "arcTo" -> return null
                }
            }
            if (path.isEmpty) continue
            strokePath.addPath(path)
            if (!xmlPath.attr("fill").equals("none", ignoreCase = true)) fillPath.addPath(path)
        }
        return if (parsed && !fillPath.isEmpty) CustomPaths(fillPath, strokePath) else null
    }

    private fun Element.x(scale: Float): Float = (attr("x").toFloatOrNull() ?: Float.NaN) * scale
    private fun Element.y(scale: Float): Float = (attr("y").toFloatOrNull() ?: Float.NaN) * scale

    fun preset(prst: String, r: RectF, adj: List<Float> = emptyList()): Path {
        val x = r.left; val y = r.top; val w = r.width(); val h = r.height()
        val cx = r.centerX(); val cy = r.centerY()
        fun a(i: Int, def: Float) = adj.getOrNull(i)?.takeIf { it.isFinite() } ?: def
        return Path().apply {
            when (prst) {
                "rect", "rectCenter" -> addRect(r, Path.Direction.CW)
                "roundRect", "round1Rect", "round2SameRect", "round2DiagRect" -> {
                    val rr = minOf(w, h) * a(0, 0.16667f) * 0.5f
                    addRoundRect(r, rr, rr, Path.Direction.CW)
                }
                "ellipse" -> addOval(r, Path.Direction.CW)
                "line", "straightConnector1" -> { moveTo(x, cy); lineTo(x + w, cy) }
                "triangle", "isoscelesTriangle" -> { moveTo(cx, y); lineTo(x + w, y + h); lineTo(x, y + h); close() }
                "rtTriangle", "rightTriangle" -> { moveTo(x, y); lineTo(x + w, y + h); lineTo(x, y + h); close() }
                "diamond" -> { moveTo(cx, y); lineTo(x + w, cy); lineTo(cx, y + h); lineTo(x, cy); close() }
                "pentagon", "homePlate" -> {
                    if (prst == "homePlate") {
                        moveTo(x, y); lineTo(x + w, y); lineTo(x + w, y + h * 0.75f); lineTo(cx, y + h); lineTo(x, y + h * 0.75f)
                    } else {
                        for (i in 0 until 5) {
                            val ang = -PI / 2 + i * 2 * PI / 5
                            val px = cx + cos(ang) * w / 2; val py = cy + sin(ang) * h / 2
                            if (i == 0) moveTo(px.toFloat(), py.toFloat()) else lineTo(px.toFloat(), py.toFloat())
                        }
                    }
                    close()
                }
                "hexagon" -> {
                    val cut = w * 0.25f
                    moveTo(x + cut, y); lineTo(x + w - cut, y); lineTo(x + w, cy); lineTo(x + w - cut, y + h); lineTo(x + cut, y + h); lineTo(x, cy); close()
                }
                "octagon" -> {
                    val cut = minOf(w, h) * 0.2929f
                    moveTo(x + cut, y); lineTo(x + w - cut, y); lineTo(x + w, y + cut); lineTo(x + w, y + h - cut); lineTo(x + w - cut, y + h); lineTo(x + cut, y + h); lineTo(x, y + h - cut); lineTo(x, y + cut); close()
                }
                "parallelogram" -> {
                    val off = w * a(0, 0.25f)
                    moveTo(x + off, y); lineTo(x + w, y); lineTo(x + w - off, y + h); lineTo(x, y + h); close()
                }
                "trapezoid" -> {
                    val off = w * a(0, 0.25f)
                    moveTo(x + off, y); lineTo(x + w - off, y); lineTo(x + w, y + h); lineTo(x, y + h); close()
                }
                "star4", "star5", "star6", "star7", "star8", "star10", "star12", "star16", "star24", "star32" -> {
                    val points = prst.removePrefix("star").toIntOrNull() ?: 5
                    val inner = a(0, 0.375f)
                    for (i in 0 until points * 2) {
                        val rad = if (i % 2 == 0) 0.5f else 0.5f * inner
                        val ang = -PI / 2 + i * PI / points
                        val px = cx + cos(ang) * w * rad; val py = cy + sin(ang) * h * rad
                        if (i == 0) moveTo(px.toFloat(), py.toFloat()) else lineTo(px.toFloat(), py.toFloat())
                    }
                    close()
                }
                "rightArrow" -> arrow(this, r, a(0, 0.5f), 1f, false)
                "leftArrow" -> arrow(this, r, a(0, 0.5f), 1f, true)
                "upArrow", "downArrow" -> {
                    val down = prst == "downArrow"
                    val shaft = a(0, 0.5f); val head = a(1, 0.5f)
                    moveTo(cx - w * shaft / 2, if (down) y else y + h)
                    lineTo(cx + w * shaft / 2, if (down) y else y + h)
                    lineTo(cx + w * shaft / 2, if (down) y + h * (1 - head) else y + h * head)
                    lineTo(x + w, if (down) y + h * (1 - head) else y + h * head)
                    lineTo(cx, if (down) y else y + h)
                    lineTo(x, if (down) y + h * (1 - head) else y + h * head)
                    lineTo(cx - w * shaft / 2, if (down) y + h * (1 - head) else y + h * head)
                    close()
                }
                "leftRightArrow" -> {
                    val shaft = a(0, 0.5f); val head = a(1, 0.25f)
                    moveTo(x, cy); lineTo(x + w * head, cy - h * shaft / 2); lineTo(x + w * head, y + h * (0.5f - head)); lineTo(x + w, y + h * (0.5f - head)); lineTo(x + w, y + h * (0.5f + head)); lineTo(x + w * head, y + h * (0.5f + head)); lineTo(x + w * head, cy + h * shaft / 2); close()
                }
                "chevron", "flowChartDecision" -> {
                    val off = w * a(0, 0.5f)
                    if (prst == "flowChartDecision") { moveTo(cx, y); lineTo(x + w, cy); lineTo(cx, y + h); lineTo(x, cy) }
                    else { moveTo(x, y); lineTo(x + w, cy); lineTo(x, y + h); lineTo(x + w - off, y + h); lineTo(x + w - off, y) }
                    close()
                }
                "homePlate" -> { moveTo(x, y); lineTo(x + w * 0.75f, y); lineTo(x + w, cy); lineTo(x + w * 0.75f, y + h); lineTo(x, y + h); close() }
                "can" -> {
                    val ry = minOf(w, h) * 0.16f
                    addOval(RectF(x, y, x + w, y + ry * 2), Path.Direction.CW)
                    addRect(RectF(x, y + ry, x + w, y + h - ry), Path.Direction.CW)
                    addOval(RectF(x, y + h - ry * 2, x + w, y + h), Path.Direction.CW)
                }
                "cube" -> {
                    val d = minOf(w, h) * 0.25f
                    moveTo(x, y + d); lineTo(x + d, y); lineTo(x + w, y); lineTo(x + w, y + h - d); lineTo(x + w - d, y + h); lineTo(x, y + h); close()
                    moveTo(x, y + d); lineTo(x + w - d, y + d); lineTo(x + w - d, y + h); moveTo(x + w - d, y + d); lineTo(x + w, y)
                }
                "donut" -> addOval(r, Path.Direction.CW)
                "pie" -> {
                    val start = (-90 + a(0, 0f) * 360).toFloat(); val end = (-90 + a(1, 270f) * 360).toFloat()
                    moveTo(cx, cy); arcTo(r, start, end - start, true); close()
                }
                "teardrop" -> { moveTo(cx, y); cubicTo(x + w, y + h * 0.35f, x + w, y + h, cx, y + h); cubicTo(x, y + h, x, y + h * 0.35f, cx, y); close() }
                "flowChartProcess" -> addRect(r, Path.Direction.CW)
                "flowChartTerminator" -> addRoundRect(r, minOf(w, h) * 0.5f, minOf(w, h) * 0.5f, Path.Direction.CW)
                "flowChartData" -> { moveTo(cx, y); lineTo(x + w, cy); lineTo(cx, y + h); lineTo(x, cy); close() }
                "flowChartDocument" -> { moveTo(x, y); lineTo(x + w, y); lineTo(x + w, y + h * 0.85f); cubicTo(x + w * 0.7f, y + h * 1.05f, x + w * 0.3f, y + h * 0.65f, x, y + h * 0.85f); close() }
                "bracketPair" -> {
                    val d = w * 0.2f
                    moveTo(x + d, y); lineTo(x, y); lineTo(x, y + h); lineTo(x + d, y + h)
                    moveTo(x + w - d, y); lineTo(x + w, y); lineTo(x + w, y + h); lineTo(x + w - d, y + h)
                }
                "bracePair" -> {
                    val d = w * 0.2f
                    moveTo(x + d, y); cubicTo(x, y, x, cy - h * 0.1f, x + d, cy); cubicTo(x, cy + h * 0.1f, x, y + h, x + d, y + h)
                    moveTo(x + w - d, y); cubicTo(x + w, y, x + w, cy - h * 0.1f, x + w - d, cy); cubicTo(x + w, cy + h * 0.1f, x + w, y + h, x + w - d, y + h)
                }
                else -> addRect(r, Path.Direction.CW)
            }
        }
    }

    private fun arrow(p: Path, r: RectF, shaft: Float, head: Float, left: Boolean) {
        val x = r.left; val y = r.top; val w = r.width(); val h = r.height(); val cy = r.centerY()
        val sh = h * shaft; val hd = h * head
        if (!left) {
            p.moveTo(x, cy - sh / 2); p.lineTo(x + w * 0.55f, cy - sh / 2); p.lineTo(x + w * 0.55f, cy - hd / 2); p.lineTo(x + w, cy); p.lineTo(x + w * 0.55f, cy + hd / 2); p.lineTo(x + w * 0.55f, cy + sh / 2); p.lineTo(x, cy + sh / 2)
        } else {
            p.moveTo(x + w, cy - sh / 2); p.lineTo(x + w * 0.45f, cy - sh / 2); p.lineTo(x + w * 0.45f, cy - hd / 2); p.lineTo(x, cy); p.lineTo(x + w * 0.45f, cy + hd / 2); p.lineTo(x + w * 0.45f, cy + sh / 2); p.lineTo(x + w, cy + sh / 2)
        }
        p.close()
    }
}
