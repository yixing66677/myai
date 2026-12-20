package com.example.myai.data

import android.content.Context
import java.io.File

/**
 * 删除消息/会话时的私有附件清理。
 *
 * 只清理 App 自己写入的 attachments、videos、generated、scramble 目录；
 * 仍被其他会话、当前上下文、待发附件或排队消息引用的文件保留。
 */
object OwnedFileCleaner {

    private val ownedDirs = listOf("attachments", "videos", "generated", "scramble", "mcp", "audio")

    fun release(
        context: Context,
        removedMessages: List<SessionMessage>,
        excludeSessionId: String?,
        keepMessages: List<SessionMessage> = emptyList(),
        keepAttachments: List<Attachment> = emptyList()
    ) {
        val keep = mutableSetOf<String>()
        Store.sessions.forEach { session ->
            if (session.id != excludeSessionId) {
                session.messages.forEach { keep += messagePaths(it) }
            }
        }
        keepMessages.forEach { keep += messagePaths(it) }
        keepAttachments.forEach { keep += attachmentPaths(it) }

        removedMessages.forEach { message ->
            messagePaths(message).forEach { path ->
                val file = ownedFile(context, path) ?: return@forEach
                if (path !in keep) runCatching { file.delete() }
            }
        }
    }

    private fun messagePaths(message: SessionMessage): List<String> {
        val out = mutableListOf<String>()
        message.attachments.forEach { out += attachmentPaths(it) }
        message.blocks.forEach { block ->
            block.media?.let { out += attachmentPaths(it) }
            block.mediaExtras.forEach { out += attachmentPaths(it) }
        }
        return out
    }

    private fun attachmentPaths(attachment: Attachment): List<String> {
        val out = mutableListOf<String>()
        attachment.sourcePath?.let(out::add)
        attachment.pageImages.forEach { it.sourcePath?.let(out::add) }
        attachment.inlineImages.forEach { it.sourcePath?.let(out::add) }
        return out
    }

    private fun ownedFile(context: Context, path: String?): File? {
        if (path.isNullOrBlank()) return null
        val candidate = File(path)
        if (!candidate.isFile) return null
        val candidatePath = runCatching { candidate.canonicalPath }.getOrNull() ?: return null
        ownedDirs.forEach { dirName ->
            val root = File(context.filesDir, dirName)
            val rootPath = runCatching { root.canonicalPath }.getOrNull() ?: return@forEach
            if (candidatePath == rootPath || candidatePath.startsWith(rootPath + File.separator)) return candidate
        }
        return null
    }
}
