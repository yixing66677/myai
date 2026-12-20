package com.example.myai.util

import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory

class OoxmlPackage private constructor(
    private val entries: Map<String, ByteArray>,
    private val xmlCache: MutableMap<String, Document?> = HashMap()
) {

    data class Relationship(
        val id: String,
        val target: String,
        val type: String,
        val external: Boolean
    )

    companion object {
        private const val MAX_TOTAL = 80L * 1024 * 1024
        private const val MAX_ENTRIES = 8192

        fun open(bytes: ByteArray): OoxmlPackage {
            // 优先按中央目录读取：WPS 等工具导出的 docx/pptx 里，图片常以
            // STORED(不压缩) + 数据描述符(flag bit3) 写入，ZipInputStream 对这种
            // 条目会直接抛异常或读到空数据，导致后面的 .rels 整个丢掉（图片静默消失）。
            val map = readViaCentralDirectory(bytes) ?: readViaZipStream(bytes)
            return OoxmlPackage(map)
        }

        private fun readViaCentralDirectory(bytes: ByteArray): LinkedHashMap<String, ByteArray>? {
            var tmp: java.io.File? = null
            return try {
                tmp = java.io.File.createTempFile("ooxml", ".zip")
                java.io.FileOutputStream(tmp).use { it.write(bytes) }
                val map = LinkedHashMap<String, ByteArray>()
                var total = 0L
                java.util.zip.ZipFile(tmp).use { zip ->
                    val it = zip.entries()
                    while (it.hasMoreElements()) {
                        val entry = it.nextElement()
                        if (entry.isDirectory) continue
                        if (map.size >= MAX_ENTRIES) error("OOXML 压缩包条目过多")
                        val data = zip.getInputStream(entry).use { it.readBytes() }
                        total += data.size
                        if (total > MAX_TOTAL) error("OOXML 解压后超过 80MB")
                        map[normalizeOoxmlPath(entry.name)] = data
                    }
                }
                if (map.isEmpty()) null else map
            } catch (t: Throwable) {
                null
            } finally {
                runCatching { tmp?.delete() }
            }
        }

        private fun readViaZipStream(bytes: ByteArray): LinkedHashMap<String, ByteArray> {
            val map = LinkedHashMap<String, ByteArray>()
            var total = 0L
            ZipInputStream(ByteArrayInputStream(bytes)).use { z ->
                while (true) {
                    val entry = z.nextEntry ?: break
                    if (entry.isDirectory) continue
                    if (map.size >= MAX_ENTRIES) error("OOXML 压缩包条目过多")
                    val data = z.readBytes()
                    total += data.size
                    if (total > MAX_TOTAL) error("OOXML 解压后超过 80MB")
                    map[normalizeOoxmlPath(entry.name)] = data
                    z.closeEntry()
                }
            }
            return map
        }
    }

    fun bytes(path: String): ByteArray? = entries[normalizeOoxmlPath(path)]
    fun has(path: String): Boolean = entries.containsKey(normalizeOoxmlPath(path))

    fun xml(path: String): Document? {
        val key = normalizeOoxmlPath(path)
        if (xmlCache.containsKey(key)) return xmlCache[key]
        val data = bytes(key)
        if (data == null) {
            xmlCache[key] = null
            return null
        }
        return parse(data).also { xmlCache[key] = it }
    }

    fun relationships(sourcePath: String): Map<String, String> =
        relationshipEntries(sourcePath)
            .filterNot { it.external }
            .associate { it.id to it.target }

    fun relationshipEntries(sourcePath: String): List<Relationship> {
        val source = normalizeOoxmlPath(sourcePath)
        val dir = source.substringBeforeLast('/', "")
        val base = source.substringAfterLast('/')
        val relPath = if (dir.isEmpty()) "_rels/$base.rels" else "$dir/_rels/$base.rels"
        val doc = xml(relPath) ?: return emptyList()
        val out = ArrayList<Relationship>()
        val roots = doc.getElementsByTagName("Relationship")
        for (i in 0 until roots.length) {
            val e = roots.item(i) as Element
            val id = e.attr("Id")
            val target = e.attr("Target")
            if (id.isEmpty() || target.isEmpty()) continue
            val external = e.attr("TargetMode").equals("External", ignoreCase = true)
            out.add(Relationship(id, if (external) target else resolve(dir, target), e.attr("Type"), external))
        }
        return out
    }

    fun relationship(sourcePath: String, id: String): Relationship? =
        relationshipEntries(sourcePath).firstOrNull { it.id == id }

    private fun resolve(baseDir: String, target: String): String {
        val decoded = runCatching {
            java.net.URLDecoder.decode(target.replace("+", "%2B"), "UTF-8")
        }.getOrDefault(target)
        if (decoded.startsWith("/")) return normalizeOoxmlPath(decoded.removePrefix("/"))
        val combined = if (baseDir.isEmpty()) decoded else "$baseDir/$decoded"
        return normalizeOoxmlPath(combined)
    }

    private fun parse(data: ByteArray): Document = parseOoxmlXml(data)
}

private fun normalizeOoxmlPath(path: String): String {
    val parts = ArrayList<String>()
    for (part in path.replace('\\', '/').split('/')) {
        when (part) {
            "", "." -> Unit
            ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
            else -> parts.add(part)
        }
    }
    return parts.joinToString("/")
}

internal fun parseOoxmlXml(data: ByteArray): Document {
    val factory = DocumentBuilderFactory.newInstance()
    factory.isNamespaceAware = true
    factory.isExpandEntityReferences = false
    runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
    runCatching { factory.setFeature("http://apache.org/xml/features/external-general-entities", false) }
    runCatching { factory.setFeature("http://apache.org/xml/features/external-parameter-entities", false) }
    return factory.newDocumentBuilder().parse(ByteArrayInputStream(data))
}

fun Element.childElements(): List<Element> {
    val out = ArrayList<Element>()
    val nodes = childNodes
    for (i in 0 until nodes.length) {
        val n = nodes.item(i)
        if (n.nodeType == Node.ELEMENT_NODE) out.add(n as Element)
    }
    return out
}

fun Element.children(localName: String): List<Element> {
    val out = ArrayList<Element>()
    val nodes = childNodes
    for (i in 0 until nodes.length) {
        val n = nodes.item(i)
        if (n.nodeType == Node.ELEMENT_NODE && n.localName == localName) out.add(n as Element)
    }
    return out
}

fun Element.child(localName: String): Element? = children(localName).firstOrNull()

fun Element.descendants(localName: String): List<Element> {
    val out = ArrayList<Element>()
    fun walk(e: Element) {
        if (e.localName == localName) out.add(e)
        val nodes = e.childNodes
        for (i in 0 until nodes.length) {
            val n = nodes.item(i)
            if (n.nodeType == Node.ELEMENT_NODE) walk(n as Element)
        }
    }
    walk(this)
    return out
}

fun Element.attr(name: String): String {
    if (hasAttribute(name)) return getAttribute(name)
    val attrs = attributes
    for (i in 0 until attrs.length) {
        val a = attrs.item(i)
        if (a.localName == name || a.nodeName == name) return a.nodeValue
    }
    return ""
}

fun Element.attr(name: String, default: String): String = attr(name).ifBlank { default }

fun Element.attrInt(name: String, default: Int = 0): Int = attr(name).toIntOrNull() ?: default

fun Element.attrLong(name: String, default: Long = 0L): Long = attr(name).toLongOrNull() ?: default
