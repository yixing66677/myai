package com.example.myai.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OfficeArtSvgTest {

    private fun shape(geom: Int, fill: Int? = null): PptBinary.EscherShape {
        val props = HashMap<Int, Int>()
        props[0x380] = geom
        if (fill != null) props[PptBinary.P_FILL_COLOR] = fill
        if (fill != null) props[PptBinary.P_LINE_COLOR] = 0x00365D9E
        return PptBinary.EscherShape(
            rec = PptBinary.Rec(0, 0, 0, 0, 0, emptyList()),
            id = 1, flags = 0, left = 0, top = 0, right = 0, bottom = 0,
            hasRect = false, props = props, blips = emptyMap(), complex = emptyMap(),
            phType = -1, phIdx = 0, exObjRef = 0
        )
    }

    @Test
    fun `圆柱用顶椭圆和侧壁路径 颜色按 Escher 红蓝序还原`() {
        val svg = OfficeArtSvg.svg(shape(12, 0xD59B5B))!!
        assertTrue(svg.contains("<ellipse") || svg.contains("A "))
        assertTrue(svg.contains("#5B9BD5"))
        assertTrue(svg.contains("stroke="))
    }

    @Test
    fun `剪去同侧角矩形用多边形`() {
        val svg = OfficeArtSvg.svg(shape(22, 0xD59B5B))!!
        assertTrue(svg.contains("<polygon"))
    }

    @Test
    fun `图片几何不重复画`() {
        assertNull(OfficeArtSvg.svg(shape(10, 0xD59B5B)))
    }

    @Test
    fun `没有几何不画`() {
        assertNull(OfficeArtSvg.svg(PptBinary.EscherShape(
            PptBinary.Rec(0, 0, 0, 0, 0, emptyList()), 1, 0, 0, 0, 0, 0,
            false, emptyMap(), emptyMap(), emptyMap(), -1, 0, 0
        )))
    }

    @Test
    fun `dataUri 是可直接给 img 的 SVG`() {
        val uri = OfficeArtSvg.dataUri(shape(1, 0xD59B5B))
        assertNotNull(uri)
        assertTrue(uri!!.startsWith("data:image/svg+xml;base64,"))
        val xml = String(java.util.Base64.getDecoder().decode(uri.substringAfter(',')))
        assertEquals(true, xml.contains("<rect"))
    }
}