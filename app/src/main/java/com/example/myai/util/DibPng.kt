package com.example.myai.util

import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater

/**
 * WMF/EMF 记录里内嵌的**设备无关位图**（BITMAPINFOHEADER + 调色板 + 像素）→ PNG data URI。
 *
 * 样本 37625 的图表全用矢量记录画，一条位图记录都没有；但别的片子（照片、扫描件贴进图表）
 * 经常整块贴在 `STRETCHDIB` 里，不解码就是白框。这里只收 `BI_RGB`/`BI_BITFIELDS`，
 * RLE 压缩（BI_RLE4/8）明说跳过，由调用方计数，不静默当空白。
 */
object DibPng {

    class Out(val width: Int, val height: Int, val uri: String)

    /**
     * @param off DIB 起始（指向 biSize）；@param len 头+调色板可用字节数。
     * @param bitsAt 像素数据另存时给绝对偏移（EMF 的 offBitsSrc 和头不连续）；-1 = 紧跟在调色板后。
     * @param bitsLen 像素数据可用字节数；-1 = 到文件尾。
     * 认不出返回 null。
     */
    fun png(b: ByteArray, off: Int, len: Int, bitsAt: Int = -1, bitsLen: Int = -1): Out? {
        if (len < 40 || off < 0 || off + 40 > b.size) return null
        val head = i32(b, off)
        if (head < 40 || head > 1024) return null
        val w = i32(b, off + 4)
        val hRaw = i32(b, off + 8)
        val planes = i16(b, off + 12)
        val bits = i16(b, off + 14)
        val comp = i32(b, off + 16)
        var colors = i32(b, off + 32)
        if (w <= 0 || w > 20000 || hRaw == 0 || Math.abs(hRaw.toLong()) > 20000) return null
        if (planes != 1) return null
        val topDown = hRaw < 0
        val h = Math.abs(hRaw)
        if (bits !in intArrayOf(1, 4, 8, 16, 24, 32)) return null
        if (comp != 0 && comp != 3) return null      // RLE/none 之外的压缩不解
        if (bits <= 8 && colors <= 0) colors = 1 shl bits
        val palBytes = if (bits <= 8) colors * 4 else if (comp == 3 && bits == 16) 12 else 0
        val dataAt = if (bitsAt >= 0) bitsAt else off + head + palBytes
        val avail = if (bitsLen > 0) bitsLen else if (bitsAt >= 0) b.size - dataAt else len - (dataAt - off)
        val stride = ((w.toLong() * bits + 31) / 32 * 4).toInt()
        if (stride <= 0) return null
        val need = stride.toLong() * h
        if (need > (1 shl 28).toLong()) return null
        if (off + head + palBytes > b.size) return null
        if (dataAt < 0 || dataAt + need > b.size || need > avail) return null

        val pal = IntArray(if (bits <= 8) colors.coerceAtMost(256) else 0)
        if (bits <= 8) {
            for (i in pal.indices) {
                val p = off + head + i * 4
                if (p + 4 > b.size) return null
                pal[i] = rgb(u8(b[p + 2]), u8(b[p + 1]), u8(b[p]))
            }
        }
        // BI_BITFIELDS 的 16 位：跟头后三/四个 DWORD 掩码，缺省按 555。
        var rm = 0x7C00; var gm = 0x03E0; var bm = 0x001F; var am = 0
        if (comp == 3 && bits == 16) {
            rm = i32(b, off + head); gm = i32(b, off + head + 4); bm = i32(b, off + head + 8)
            if (head >= 52) am = i32(b, off + head + 12)
        }

        val rgba = ByteArray(w * h * 4)
        var rowAt = dataAt
        for (row in 0 until h) {
            val y = if (topDown) row else h - 1 - row
            var o = rowAt
            var col = 0
            var out = y * w * 4
            when (bits) {
                1, 4, 8 -> {
                    val per = 8 / bits
                    val mask = (1 shl bits) - 1
                    var byteInRow = 0
                    while (col < w) {
                        val by = b[o + byteInRow].toInt() and 0xFF
                        var k = 0
                        while (k < per && col < w) {
                            val shift = 8 - bits * (k + 1)
                            val idx = (by ushr shift) and mask
                            val c = if (idx < pal.size) pal[idx] else 0
                            put(rgba, out, c)
                            out += 4; col++; k++
                        }
                        byteInRow++
                    }
                }
                16 -> {
                    while (col < w) {
                        val v = i16(b, o + col * 2) and 0xFFFF
                        putMasked(rgba, out, v, rm, gm, bm, am)
                        out += 4; col++
                    }
                }
                24 -> {
                    while (col < w) {
                        val p = o + col * 3
                        put(rgba, out, rgb(u8(b[p + 2]), u8(b[p + 1]), u8(b[p])))
                        out += 4; col++
                    }
                }
                else -> {
                    while (col < w) {
                        val p = o + col * 4
                        val c = rgb(u8(b[p + 2]), u8(b[p + 1]), u8(b[p]))
                        val a = b[p + 3].toInt() and 0xFF
                        put(rgba, out, c, a)
                        out += 4; col++
                    }
                }
            }
            rowAt += stride
        }
        return Out(w, h, "data:image/png;base64," + java.util.Base64.getEncoder().encodeToString(
            encodePng(w, h, rgba)))
    }

    private fun put(dst: ByteArray, at: Int, c: Int, a: Int = 255) {
        dst[at] = ((c shr 16) and 0xFF).toByte()
        dst[at + 1] = ((c shr 8) and 0xFF).toByte()
        dst[at + 2] = (c and 0xFF).toByte()
        dst[at + 3] = if (a == 0) 0xFF.toByte() else a.toByte()   // BI_RGB 的第四字节常为 0，不能当全透明
    }

    private fun putMasked(dst: ByteArray, at: Int, v: Int, rm: Int, gm: Int, bm: Int, am: Int) {
        val r = scale(v, rm); val g = scale(v, gm); val bl = scale(v, bm)
        val a = if (am != 0) scale(v, am) else 255
        put(dst, at, rgb(r, g, bl), a)
    }

    private fun scale(v: Int, mask: Int): Int {
        if (mask == 0) return 0
        var shift = 0
        while (shift < 32 && (mask ushr shift) and 1 == 0) shift++
        val raw = (v and mask) ushr shift
        val max = mask ushr shift
        return (raw * 255 / max).coerceIn(0, 255)
    }

    private fun u8(v: Byte): Int = v.toInt() and 0xFF

    private fun rgb(r: Int, g: Int, b: Int): Int = (r shl 16) or (g shl 8) or b

    private fun encodePng(w: Int, h: Int, rgba: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(rgba.size / 2 + 512)
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        val ihdr = ByteArray(13)
        be32(ihdr, 0, w); be32(ihdr, 4, h)
        ihdr[8] = 8; ihdr[9] = 6; ihdr[10] = 0; ihdr[11] = 0; ihdr[12] = 0
        chunk(out, "IHDR", ihdr)
        val raw = ByteArray((w * 4 + 1) * h)
        var s = 0
        for (y in 0 until h) {
            raw[s++] = 0
            System.arraycopy(rgba, y * w * 4, raw, s, w * 4)
            s += w * 4
        }
        val def = Deflater(6)
        def.setInput(raw); def.finish()
        val buf = ByteArray(64 * 1024)
        val comp = ByteArrayOutputStream(raw.size / 2 + 64)
        while (!def.finished()) {
            val n = def.deflate(buf)
            if (n > 0) comp.write(buf, 0, n)
        }
        def.end()
        chunk(out, "IDAT", comp.toByteArray())
        chunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun chunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
        val len = ByteArray(4); be32(len, 0, data.size)
        out.write(len)
        val t = type.toByteArray(Charsets.US_ASCII)
        out.write(t); out.write(data)
        val crc = CRC32()
        crc.update(t); crc.update(data)
        val c = ByteArray(4); be32(c, 0, crc.value.toInt())
        out.write(c)
    }

    private fun be32(dst: ByteArray, at: Int, v: Int) {
        dst[at] = (v ushr 24).toByte(); dst[at + 1] = (v ushr 16).toByte()
        dst[at + 2] = (v ushr 8).toByte(); dst[at + 3] = v.toByte()
    }

    private fun i32(b: ByteArray, at: Int): Int =
        if (at < 0 || at + 4 > b.size) 0
        else (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or
            ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)

    private fun i16(b: ByteArray, at: Int): Int =
        if (at < 0 || at + 2 > b.size) 0
        else (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)
}