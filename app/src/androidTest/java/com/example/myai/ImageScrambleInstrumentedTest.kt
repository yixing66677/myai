package com.example.myai

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.myai.net.ImageScramble
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/** 临时自检：确认混淆/还原在真机上逐像素可逆（验证完即删除本文件）。 */
@RunWith(AndroidJUnit4::class)
class ImageScrambleInstrumentedTest {

    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun source(w: Int, h: Int): Pair<File, IntArray> {
        val px = IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            (255 shl 24) or (((x * 7 + y * 3) and 0xFF) shl 16) or (((x * 13 + 40) and 0xFF) shl 8) or ((y * 11 + 90) and 0xFF)
        }
        val bmp = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
        val f = File(ctx.cacheDir, "scramble_src_${w}x$h.png")
        FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
        return f to px
    }

    private fun read(f: File, w: Int, h: Int): IntArray {
        val bmp = BitmapFactory.decodeFile(f.absolutePath)!!
        val out = IntArray(w * h)
        bmp.getPixels(out, 0, w, 0, 0, w, h)
        bmp.recycle()
        return out
    }

    private fun subRect(px: IntArray, w: Int, cw: Int, ch: Int): IntArray {
        val out = IntArray(cw * ch)
        for (y in 0 until ch) for (x in 0 until cw) out[y * cw + x] = px[y * w + x]
        return out
    }

    @Test
    fun roundTripIsPixelExact() {
        val w = 53
        val h = 37
        for (block in intArrayOf(1, 3, 5, 8, 16)) {
            val (src, px) = source(w, h)
            val cut = ImageScramble.run(ctx, src, "cut", block, 12345L)
            assertEquals("裁剪后宽", (w / block) * block, cut.width)
            assertEquals("裁剪后高", (h / block) * block, cut.height)
            assertFalse("block=$block 混淆后不应与原图相同", subRect(px, w, cut.width, cut.height).contentEquals(read(cut.file, cut.width, cut.height)))
            val back = ImageScramble.run(ctx, cut.file, "restore", block, 12345L)
            assertArrayEquals(
                "block=$block 还原必须逐像素一致",
                subRect(px, w, cut.width, cut.height),
                read(back.file, back.width, back.height)
            )
            cut.file.delete()
            back.file.delete()
            src.delete()
        }
    }

    @Test
    fun wrongSeedOrBlockBreaks() {
        val w = 64
        val h = 48
        val (src, px) = source(w, h)
        val cut = ImageScramble.run(ctx, src, "cut", 8, 12345L)
        val badSeed = ImageScramble.run(ctx, cut.file, "restore", 8, 12346L)
        assertFalse("种子不对不应还原成功", px.contentEquals(read(badSeed.file, badSeed.width, badSeed.height)))
        val badBlock = ImageScramble.run(ctx, cut.file, "restore", 5, 12345L)
        assertFalse("格数不对不应还原成功", px.contentEquals(read(badBlock.file, badBlock.width, badBlock.height)))
        listOf(cut, badSeed, badBlock).forEach { it.file.delete() }
        src.delete()
    }

    @Test
    fun sameSeedIsReproducible() {
        val (src, _) = source(40, 40)
        val a = ImageScramble.run(ctx, src, "cut", 8, 777L)
        val b = ImageScramble.run(ctx, src, "cut", 8, 777L)
        assertArrayEquals(read(a.file, 40, 40), read(b.file, 40, 40))
        listOf(a, b).forEach { it.file.delete() }
        src.delete()
    }
}