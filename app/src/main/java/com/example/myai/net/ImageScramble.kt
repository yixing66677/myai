package com.example.myai.net

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import java.io.File
import java.io.FileOutputStream

/**
 * 图片混淆 / 还原。
 *
 * 算法移植自工具箱里的三个「图片分块打乱器」HTML（1×1 / 5×5 / 8×8，三份代码除 BLOCK 常量外完全一致），
 * 这里是纯像素运算的原生实现，不加载任何网页：
 *
 *  1. 按 block×block 切块，块数 = ceil(w/block) × ceil(h/block)；边缘不足一格的部分块照样参与打乱，
 *     超出画布的部分按透明（0）补齐，输出尺寸始终等于原图，一个像素都不裁；
 *  2. 用 LCG 伪随机（s = (s*9301 + 49297) % 233280）对块序号做 Fisher-Yates 洗牌，得到「新位置 → 旧块号」映射；
 *  3. 搬运块时先用 36 色盘取色（索引 = (序号 + 种子) * 7 % 36），新序号的块若为奇数位先把 RGB 取反，
 *     再与取到的颜色逐通道异或；alpha 原样保留。
 *
 * 还原是严格逆过程：先异或、再反色、最后按 revert 映射搬回原位。所以「格数 + 种子 + 图片尺寸」三者任一不同都还原不回来。
 */
object ImageScramble {

    /** 与 HTML 完全一致的 36 色标准色盘。 */
    private val COLOR_36 = arrayOf(
        intArrayOf(255, 0, 0), intArrayOf(255, 128, 0), intArrayOf(255, 255, 0), intArrayOf(128, 255, 0),
        intArrayOf(0, 255, 0), intArrayOf(0, 255, 128), intArrayOf(0, 255, 255), intArrayOf(0, 128, 255),
        intArrayOf(0, 0, 255), intArrayOf(128, 0, 255), intArrayOf(255, 0, 255), intArrayOf(255, 0, 128),
        intArrayOf(192, 0, 0), intArrayOf(192, 96, 0), intArrayOf(192, 192, 0), intArrayOf(96, 192, 0),
        intArrayOf(0, 192, 0), intArrayOf(0, 192, 96), intArrayOf(0, 192, 192), intArrayOf(0, 96, 192),
        intArrayOf(0, 0, 192), intArrayOf(96, 0, 192), intArrayOf(192, 0, 192), intArrayOf(192, 0, 96),
        intArrayOf(128, 128, 128), intArrayOf(160, 160, 160), intArrayOf(192, 192, 192), intArrayOf(224, 224, 224),
        intArrayOf(128, 64, 0), intArrayOf(64, 128, 0), intArrayOf(0, 128, 64), intArrayOf(0, 64, 128),
        intArrayOf(64, 0, 128), intArrayOf(128, 0, 64), intArrayOf(255, 255, 255), intArrayOf(0, 0, 0)
    )

    /** 分块边长上限：再大就没意义了（图都碎不了几块）。 */
    const val MAX_BLOCK = 64

    /** 一次运算的估算内存上限（解出的像素 + 输出 + 块映射）。 */
    private const val MEM_BUDGET = 200L * 1024 * 1024

    data class Result(
        val file: File,
        val width: Int,
        val height: Int,
        val block: Int,
        val seed: Long,
        val totalBlocks: Int,
        val sourceWidth: Int = width,
        val sourceHeight: Int = height,
        /** true=保留边缘（输出尺寸=原图）；false=裁边（输出是整数倍，可能比原图小一圈）。 */
        val keepEdge: Boolean = true
    ) {
        /** 宽或高不是格数整数倍：保留边缘模式下边缘有部分块，还原后可能出现透明小点。 */
        val hasPartialEdge: Boolean get() = keepEdge && (width % block != 0 || height % block != 0)

        /** 裁边模式下被切掉的像素（右侧 + 底部）。 */
        val croppedPixels: Int get() = {
            val dx = sourceWidth - width
            val dy = sourceHeight - height
            dx * sourceHeight + dy * width
        }()
    }

    /**
     * @param action cut=混淆（切割） / restore=还原
     * @param block 分块边长（像素），1~64
     * @param seed 种子（非负）
     * @param keepEdge 边缘不足一格时怎么处理：
     *   true（默认）＝保留，边缘部分块也参与打乱，输出尺寸与原图完全一致，还原后可能有少量透明小点（等同网页版）；
     *   false＝裁掉，只按整数倍切，输出少一圈，但还原逐像素一致。切割与还原必须用同一个值。
     */
    fun run(
        context: Context,
        source: File,
        action: String,
        block: Int,
        seed: Long,
        keepEdge: Boolean = true,
        onProgress: (String) -> Unit = {}
    ): Result {
        require(source.isFile && source.canRead()) { "图片文件不存在或不可读" }
        val b = block.coerceIn(1, MAX_BLOCK)

        onProgress("正在解码图片")
        val bmp = decodeOriented(source)
        val srcW = bmp.width
        val srcH = bmp.height
        require(srcW > 0 && srcH > 0) { "图片尺寸无效" }

        // 两种边缘策略的块数公式不同，所以切割和还原必须传同一个模式：
        //  - keepEdge=true ：格数向上取整，边缘不满一格的部分块也切，输出尺寸 = 原图尺寸，越界部分按透明补齐（网页版行为）；
        //  - keepEdge=false：格数向下取整，只切整数倍区域，输出会少掉右侧/底部最多 block-1 像素，但严格可逆。
        val cols = if (keepEdge) (srcW + b - 1) / b else srcW / b
        val rows = if (keepEdge) (srcH + b - 1) / b else srcH / b
        require(cols >= 1 && rows >= 1) { "图片太小：按 ${b}×$b 切至少要有 ${b}×$b 像素" }
        val w: Int
        val h: Int
        if (keepEdge) {
            w = srcW
            h = srcH
        } else {
            w = cols * b
            h = rows * b
        }
        val total = cols * rows

        // 1×1 这类超大块数会吃掉大量内存，先按预算拦一道，避免直接 OOM 崩溃。
        val need = w.toLong() * h * 8L + total.toLong() * 4L
        require(need <= MEM_BUDGET) {
            "这张图用 ${b}×$b 处理预计需要 ${need / 1024 / 1024}MB 内存，超出安全上限。" +
                "请换更大的分块（如 8×8）或先用较小的图片。"
        }

        onProgress(if (action == "restore") "正在还原图片" else "正在混淆图片")
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        bmp.recycle()

        val perm = buildPermutation(seed, total)
        val out = if (action == "restore") restore(px, w, h, b, seed, perm, cols, total)
        else cut(px, w, h, b, seed, perm, cols, total)

        onProgress("正在保存结果")
        val dir = File(context.filesDir, "scramble").apply { mkdirs() }
        val file = uniqueFile(dir, mediaFileName())
        val outBmp = Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
        try {
            FileOutputStream(file).use { fos ->
                require(outBmp.compress(Bitmap.CompressFormat.PNG, 100, fos)) { "结果图片写入失败" }
            }
        } finally {
            outBmp.recycle()
        }
        return Result(file = file, width = w, height = h, block = b, seed = seed,
            totalBlocks = total, sourceWidth = srcW, sourceHeight = srcH, keepEdge = keepEdge)
    }

    /** 按文件名找一张之前处理过/生成过的图（供 image 参数引用）。 */
    fun findFile(context: Context, name: String): File? {
        val safe = name.substringAfterLast('/').substringAfterLast('\\')
        if (safe.isBlank()) return null
        val dirs = listOf(
            File(context.filesDir, "scramble"),
            File(context.filesDir, "generated"),
            File(context.filesDir, "attachments")
        )
        for (d in dirs) {
            val f = File(d, safe)
            if (f.isFile) return f
        }
        return null
    }

    // ---- 算法本体 ----

    private fun colorIndex(idx: Int, seed: Long): Int = (((idx.toLong() + seed) * 7L) % COLOR_36.size).toInt()

    private fun buildPermutation(seed: Long, total: Int): IntArray {
        val arr = IntArray(total) { it }
        var s = seed
        for (i in total - 1 downTo 1) {
            s = (s * 9301L + 49297L) % 233280L
            val j = ((s.toDouble() / 233280.0) * (i + 1)).toInt().coerceIn(0, i)
            val t = arr[i]; arr[i] = arr[j]; arr[j] = t
        }
        return arr
    }

    private fun cut(px: IntArray, w: Int, h: Int, block: Int, seed: Long, perm: IntArray, cols: Int, total: Int): IntArray {
        val out = IntArray(w * h)
        for (newIdx in 0 until total) {
            val oldIdx = perm[newIdx]
            val sx = (oldIdx % cols) * block
            val sy = (oldIdx / cols) * block
            val dx = (newIdx % cols) * block
            val dy = (newIdx / cols) * block
            val c = COLOR_36[colorIndex(newIdx, seed)]
            val cr = c[0]; val cg = c[1]; val cb = c[2]
            val invert = (newIdx + 1) % 2 == 1
            for (y in 0 until block) {
                val syy = sy + y
                val dyy = dy + y
                if (dyy >= h) break
                for (x in 0 until block) {
                    val sxx = sx + x
                    val dxx = dx + x
                    if (dxx >= w) break
                    // 边缘块超出画布的部分按透明黑 0 参与运算，和 HTML 的 getImageData 行为一致
                    val v = if (sxx < w && syy < h) px[syy * w + sxx] else 0
                    val a = (v ushr 24) and 0xFF
                    var r = (v shr 16) and 0xFF
                    var g = (v shr 8) and 0xFF
                    var bl = v and 0xFF
                    if (invert) { r = 255 - r; g = 255 - g; bl = 255 - bl }
                    out[dyy * w + dxx] = (a shl 24) or ((r xor cr) shl 16) or ((g xor cg) shl 8) or (bl xor cb)
                }
            }
        }
        return out
    }

    private fun restore(px: IntArray, w: Int, h: Int, block: Int, seed: Long, perm: IntArray, cols: Int, total: Int): IntArray {
        val revert = IntArray(total)
        for (i in 0 until total) revert[perm[i]] = i
        val out = IntArray(w * h)
        for (orgIdx in 0 until total) {
            val mixIdx = revert[orgIdx]
            val mx = (mixIdx % cols) * block
            val my = (mixIdx / cols) * block
            val ox = (orgIdx % cols) * block
            val oy = (orgIdx / cols) * block
            val c = COLOR_36[colorIndex(mixIdx, seed)]
            val cr = c[0]; val cg = c[1]; val cb = c[2]
            val invert = (mixIdx + 1) % 2 == 1
            for (y in 0 until block) {
                val myy = my + y
                val oyy = oy + y
                if (oyy >= h) break
                for (x in 0 until block) {
                    val mxx = mx + x
                    val oxx = ox + x
                    if (oxx >= w) break
                    // 原文里被裁掉的像素在这里读到 0，逆运算后 alpha 为 0，于是成为还原后边缘的透明小点
                    val v = if (mxx < w && myy < h) px[myy * w + mxx] else 0
                    val a = (v ushr 24) and 0xFF
                    var r = ((v shr 16) and 0xFF) xor cr
                    var g = ((v shr 8) and 0xFF) xor cg
                    var bl = (v and 0xFF) xor cb
                    if (invert) { r = 255 - r; g = 255 - g; bl = 255 - bl }
                    out[oyy * w + oxx] = (a shl 24) or (r shl 16) or (g shl 8) or bl
                }
            }
        }
        return out
    }

    // ---- 图片读取与命名 ----

    /** 解码成 ARGB_8888，并按 EXIF 方向摆正（相机照片否则会是横的；我们自己输出的 PNG 没有 EXIF，不受影响）。 */
    private fun decodeOriented(file: File): Bitmap {
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inScaled = false
        }
        val raw = BitmapFactory.decodeFile(file.absolutePath, opts)
            ?: throw IllegalStateException("图片解码失败，可能是不支持或已损坏的格式")
        val degrees = runCatching {
            when (ExifInterface(file.absolutePath).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        }.getOrDefault(0f)
        if (degrees == 0f) return raw
        val rotated = runCatching {
            Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, Matrix().apply { postRotate(degrees) }, false)
        }.getOrNull() ?: return raw
        if (rotated !== raw) raw.recycle()
        return rotated
    }

    /** media_id 用纯 ASCII 的随机唯一编号，避免中文和可读标题被模型误当成可改写内容。 */
    private fun mediaFileName(): String {
        val id = java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 12)
        return "scramble_$id.png"
    }

    private fun uniqueFile(dir: File, name: String): File {
        var f = File(dir, name)
        if (!f.exists()) return f
        val base = name.substringBeforeLast('.')
        val ext = name.substringAfterLast('.')
        var i = 2
        while (f.exists()) { f = File(dir, "${base}_$i.$ext"); i++ }
        return f
    }
}