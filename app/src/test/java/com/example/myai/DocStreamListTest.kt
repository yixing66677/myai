package com.example.myai

import com.example.myai.util.CompoundFile
import org.junit.Test
import java.io.File

/** 一次性探针：列出 .doc 的复合文档流名，确认 WordDocument/0Table/1Table 的真实路径写法。 */
class DocStreamListTest {
    @Test
    fun ls() {
        val cf = CompoundFile.open(File("E:\\AndroidProject\\myai\\.scratch\\fix1203\\user-doc.doc").readBytes())!!
        val sb = StringBuilder()
        cf.listing().forEach { sb.append(it).append("\n") }
        File("E:\\AndroidProject\\myai\\.scratch\\fix1203\\streams.txt").writeText(sb.toString())
    }
}
