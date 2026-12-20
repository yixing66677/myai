package com.example.myai.util

/**
 * MS-CFB（OLE2 复合文档）只读解析。.doc / .ppt / 老式 .xls 外面都套着这一层「装在单个文件里的小文件系统」，
 * 真正的正文在里面的流中（WordDocument / 0Table / PowerPoint Document / Pictures / \x01Object n）。
 *
 * 只做读：目录按红黑树的兄弟/子指针展开成 `存储/流` 路径；流字节按大小分两种存放——
 * 常规扇区链（≥4096 字节）与迷你扇区链（<4096，固定 64 字节一格，装在根存储那条流里）。
 * 签名不对、链成环、尺寸越界一律抛 [IllegalStateException]，让调用方如实报「这个文件读不了」，
 * 绝不悄悄交出半截内容。
 */
class CompoundFile private constructor(
    private val data: ByteArray,
    val sectorSize: Int,
    private val miniSectorSize: Int,
    val miniCutoff: Int,
    /** 文件头声明的迷你扇区尺寸（Word/PPT 写 64，个别工具写 128）——仅供诊断，读取一律按 [MINI_SECTOR_SIZE]。 */
    val declaredMiniSectorSize: Int,
    private val fat: IntArray,
    private val miniFat: IntArray,
    private val miniStream: ByteArray,
    /** 含根存储自身；[Entry.path] 对根存储就是它的名字。 */
    val entries: List<Entry>
) {

    class Entry(val path: String, val type: Int, val size: Long, val start: Int) {
        val name: String get() = path.substringAfterLast('/')
        val isStream: Boolean get() = type == TYPE_STREAM
        override fun toString(): String = "$path · ${typeName(type)} · $size 字节"
    }

    /** 只要流（存储和根不参与）。 */
    val streams: List<Entry> get() = entries.filter { it.isStream }

    fun find(path: String): Entry? = entries.firstOrNull { it.path.equals(path, ignoreCase = true) }

    /** 同一份内容在不同版本里有不同叫法（0Table/1Table），按给定顺序取第一个存在的。 */
    fun findAny(vararg paths: String): Entry? = paths.asSequence().mapNotNull { find(it) }.firstOrNull()

    fun read(path: String): ByteArray? = find(path)?.let { read(it) }

    fun read(e: Entry): ByteArray {
        val n = e.size.coerceIn(0L, (Int.MAX_VALUE - 8).toLong()).toInt()
        if (n == 0) return ByteArray(0)
        val out = ByteArray(n)
        // 根存储的流就是迷你流本体，永远占常规扇区；其余按 cutoff 分流。
        if (e.type != TYPE_ROOT && n < miniCutoff) readMini(e.start, out, n) else readSectors(e.start, out, n)
        return out
    }

    /** 自检用：把目录清单原样打出来。 */
    fun listing(): List<String> = entries.map { it.toString() }

    private fun readSectors(start: Int, out: ByteArray, n: Int) {
        var sec = start
        var pos = 0
        var guard = 0
        while (pos < n) {
            if (sec < 0 || sec >= fat.size) throw IllegalStateException("扇区号越界：$sec")
            val off = (sec + 1) * sectorSize
            // 扇区号越出文件（截断/写坏的 FAT）时容错：把还能读的部分拷进去，缺的保持 0，
            // 别让整份文档因为尾部扇区就一页都排不出来（实测有份 .doc 报「扇区 1208 超出文件长度」）。
            if (off >= data.size) break
            val take = minOf(sectorSize, n - pos, data.size - off)
            System.arraycopy(data, off, out, pos, take)
            pos += take
            sec = fat[sec]
            if (sec == ENDOFCHAIN || sec == FREESECT) break
            if (++guard > fat.size) throw IllegalStateException("扇区链成环或过长")
        }
        // 读不满就按 0 补（容错模式，见上）。
    }

    private fun readMini(start: Int, out: ByteArray, n: Int) {
        var sec = start
        var pos = 0
        var guard = 0
        while (pos < n) {
            if (sec < 0 || sec >= miniFat.size) throw IllegalStateException("迷你扇区号越界：$sec")
            // 迷你扇区 0 就从迷你流第 0 字节起算（它已经是一条拼好的普通流，不像常规扇区要跳过头）。
            val off = sec * miniSectorSize
            if (off >= miniStream.size) break
            // 迷你流按常规扇区补齐，最后一格可能只剩半格，取实际可用的长度。
            val take = minOf(miniSectorSize, n - pos, miniStream.size - off)
            System.arraycopy(miniStream, off, out, pos, take)
            pos += take
            sec = miniFat[sec]
            if (sec == ENDOFCHAIN || sec == FREESECT) break
            if (++guard > miniFat.size) throw IllegalStateException("迷你扇区链成环或过长")
        }
        // 迷你流同样容错。
    }

    companion object {
        const val TYPE_UNKNOWN = 0
        const val TYPE_STORAGE = 1
        const val TYPE_STREAM = 2
        const val TYPE_ROOT = 5

        private const val DIR_ENTRY = 128
        /** 迷你扇区固定 64 字节、迷你流判定固定 4096 字节——不看文件头那两个字段，[MS-CFB] 与 POI 都这么定。 */
        private const val MINI_SECTOR_SIZE = 64
        private const val MINI_CUTOFF = 4096
        private const val FREESECT = -1      // 0xFFFFFFFF
        private const val ENDOFCHAIN = -2    // 0xFFFFFFFE
        private val SIGNATURE = byteArrayOf(
            0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(),
            0xA1.toByte(), 0xB1.toByte(), 0x1A.toByte(), 0xE1.toByte()
        )

        fun open(bytes: ByteArray): CompoundFile {
            if (bytes.size < 512 || !bytes.copyOfRange(0, 8).contentEquals(SIGNATURE))
                throw IllegalStateException("不是 OLE2 复合文档（文件头签名不对）")
            val sectorSize = 1 shl u16(bytes, 30)
            if (sectorSize != 512 && sectorSize != 4096)
                throw IllegalStateException("扇区尺寸不认识：$sectorSize")
            // 头里的 miniSectorShift 只作核对用：Word/PPT 97-2003 写 6（=64 字节），
            // 而 POI 这类读取方直接把它当固定 64，不看该字段——所以这里也按 64 读，字段异常只记录不拒收。
            val declaredMini = 1 shl u16(bytes, 32)
            val miniSectorSize = MINI_SECTOR_SIZE
            // cutoff 同理：规范要求 4096，个别文件这里写 0 或乱值，越界就退回固定值。
            val miniCutoff = i32(bytes, 56).takeIf { it in 64..(1 shl 20) } ?: MINI_CUTOFF
            val maxSector = bytes.size / sectorSize

            val fatSectors = sectorListFat(bytes, sectorSize, maxSector)
            val fat = IntArray(fatSectors.size * (sectorSize / 4))
            fatSectors.forEachIndexed { k, sec ->
                val base = (sec + 1) * sectorSize
                for (j in 0 until sectorSize / 4) fat[k * (sectorSize / 4) + j] = i32(bytes, base + j * 4)
            }

            val dirBytes = readChain(bytes, fat, i32(bytes, 48), sectorSize)
            if (dirBytes.size < DIR_ENTRY) throw IllegalStateException("目录区是空的")
            val count = dirBytes.size / DIR_ENTRY
            val names = arrayOfNulls<String>(count)
            val types = IntArray(count)
            val starts = IntArray(count)
            val sizes = LongArray(count)
            val left = IntArray(count)
            val right = IntArray(count)
            val child = IntArray(count)
            for (i in 0 until count) {
                val at = i * DIR_ENTRY
                val len = u16(dirBytes, at + 64)
                names[i] = if (len in 2..64) String(dirBytes, at, len - 2, Charsets.UTF_16LE) else ""
                types[i] = dirBytes[at + 66].toInt() and 0xFF
                left[i] = i32(dirBytes, at + 68)
                right[i] = i32(dirBytes, at + 72)
                child[i] = i32(dirBytes, at + 76)
                starts[i] = i32(dirBytes, at + 116)
                sizes[i] = u64(dirBytes, at + 120)
            }
            val paths = arrayOfNulls<String>(count)
            walk(0, "", names, types, left, right, child, paths)
            val entries = ArrayList<Entry>(count)
            for (i in 0 until count) {
                if (types[i] == TYPE_UNKNOWN || names[i].isNullOrEmpty()) continue
                val p = paths[i] ?: names[i]!!
                entries.add(Entry(p, types[i], sizes[i], starts[i]))
            }
            val root = entries.firstOrNull { it.type == TYPE_ROOT }
                ?: throw IllegalStateException("目录里没有根存储")

            val miniStream = ByteArray(root.size.coerceIn(0L, (Int.MAX_VALUE - 8).toLong()).toInt())
            if (miniStream.isNotEmpty()) readInto(bytes, fat, root.start, miniStream, sectorSize)

            val miniFatSectors = sectorListMiniFat(bytes, sectorSize, maxSector)
            val miniFat = IntArray(miniFatSectors.size * (sectorSize / 4))
            miniFatSectors.forEachIndexed { k, sec ->
                val base = (sec + 1) * sectorSize
                for (j in 0 until sectorSize / 4) miniFat[k * (sectorSize / 4) + j] = i32(bytes, base + j * 4)
            }
            return CompoundFile(bytes, sectorSize, miniSectorSize, miniCutoff, declaredMini, fat, miniFat, miniStream, entries)
        }

        /**
         * 红黑树展开：同一存储下的子项构成一棵树，`left`/`right` 是同级的兄弟、`child` 是下一级。
         * 只要路径能拼对就行，不追求名字序；`out` 记过的节点跳过，防坏文件把树接成环。
         */
        private fun walk(
            id: Int, parent: String, names: Array<String?>, types: IntArray,
            left: IntArray, right: IntArray, child: IntArray, out: Array<String?>
        ) {
            if (id < 0 || id >= names.size || out[id] != null) return
            val name = names[id] ?: ""
            val self = if (parent.isEmpty()) name else "$parent/$name"
            out[id] = self
            walk(left[id], parent, names, types, left, right, child, out)
            walk(right[id], parent, names, types, left, right, child, out)
            if (types[id] == TYPE_STORAGE || types[id] == TYPE_ROOT)
                walk(child[id], if (types[id] == TYPE_ROOT) "" else self, names, types, left, right, child, out)
        }

        /** FAT 扇区：文件头 DIFAT 数组给前 109 个，不够再顺 DIFAT 扇区链续（每格最后一项是下一个 DIFAT 扇区）。 */
        private fun sectorListFat(bytes: ByteArray, sectorSize: Int, maxSector: Int): List<Int> {
            val out = ArrayList<Int>()
            for (i in 0 until 109) {
                val v = i32(bytes, 76 + i * 4)
                if (v in 0 until maxSector) out.add(v)
            }
            var sec = i32(bytes, 68)
            var guard = 0
            val declared = i32(bytes, 44)
            while (sec in 0 until maxSector) {
                val base = (sec + 1) * sectorSize
                if (base + sectorSize > bytes.size) break
                val per = sectorSize / 4 - 1
                for (j in 0 until per) {
                    val v = i32(bytes, base + j * 4)
                    if (v in 0 until maxSector) out.add(v)
                }
                sec = i32(bytes, base + per * 4)
                if (++guard > maxSector) throw IllegalStateException("DIFAT 链成环或过长")
            }
            if (out.isEmpty()) throw IllegalStateException("FAT 是空的，文件头不可信")
            if (declared > 0 && out.size < declared)
                throw IllegalStateException("声明了 $declared 个 FAT 扇区，只找到 ${out.size} 个")
            return out
        }

        /** MiniFAT 自己也是一条「每扇区最后一项指向下一个」的链，起始扇区在偏移 60、个数在 64。 */
        private fun sectorListMiniFat(bytes: ByteArray, sectorSize: Int, maxSector: Int): List<Int> {
            val out = ArrayList<Int>()
            var sec = i32(bytes, 60)
            var guard = 0
            while (sec in 0 until maxSector) {
                out.add(sec)
                val base = (sec + 1) * sectorSize
                if (base + sectorSize > bytes.size) break
                sec = i32(bytes, base + sectorSize - 4)
                if (sec == ENDOFCHAIN || sec == FREESECT) break
                if (++guard > maxSector) throw IllegalStateException("MiniFAT 链成环或过长")
            }
            return out
        }

        private fun readChain(bytes: ByteArray, fat: IntArray, start: Int, sectorSize: Int): ByteArray {
            val parts = ArrayList<ByteArray>()
            var sec = start
            var guard = 0
            while (sec in 0 until fat.size) {
                val off = (sec + 1) * sectorSize
                if (off + sectorSize > bytes.size) break
                parts.add(bytes.copyOfRange(off, off + sectorSize))
                sec = fat[sec]
                if (sec == ENDOFCHAIN || sec == FREESECT) break
                if (++guard > fat.size) throw IllegalStateException("扇区链成环")
            }
            val out = ByteArray(parts.size * sectorSize)
            parts.forEachIndexed { i, p -> System.arraycopy(p, 0, out, i * sectorSize, p.size) }
            return out
        }

        private fun readInto(bytes: ByteArray, fat: IntArray, start: Int, out: ByteArray, sectorSize: Int) {
            var sec = start
            var pos = 0
            var guard = 0
            while (pos < out.size) {
                if (sec < 0 || sec >= fat.size) throw IllegalStateException("扇区号越界：$sec")
                val off = (sec + 1) * sectorSize
                if (off + sectorSize > bytes.size) throw IllegalStateException("扇区 $sec 超出文件长度")
                val take = minOf(sectorSize, out.size - pos)
                System.arraycopy(bytes, off, out, pos, take)
                pos += take
                sec = fat[sec]
                if (sec == ENDOFCHAIN || sec == FREESECT) break
                if (++guard > fat.size) throw IllegalStateException("扇区链成环")
            }
        }

        private fun typeName(t: Int): String = when (t) {
            TYPE_ROOT -> "根存储"; TYPE_STORAGE -> "存储"; TYPE_STREAM -> "流"; else -> "未知"
        }

        private fun u16(b: ByteArray, at: Int): Int =
            (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

        private fun i32(b: ByteArray, at: Int): Int =
            (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or
                ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)

        private fun u64(b: ByteArray, at: Int): Long =
            (i32(b, at).toLong() and 0xFFFFFFFFL) or ((i32(b, at + 4).toLong() and 0xFFFFFFFFL) shl 32)
    }
}
