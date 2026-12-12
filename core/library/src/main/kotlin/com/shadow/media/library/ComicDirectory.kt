package com.shadow.media.library

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract.Document
import java.io.File
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal val comicImageExtensions = setOf("jpg", "jpeg", "png", "webp", "avif")

/** Only the selected comic chapter is copied. */
internal suspend fun ContentResolver.comicFiles(directory: Uri): List<TreeDocument> {
    val files = mutableListOf<TreeDocument>()
    forEachChild(directory) { child ->
        if (child.mimeType == Document.MIME_TYPE_DIR) return@forEachChild
        if (child.name == "ComicInfo.xml" || child.name.substringAfterLast('.', "").lowercase() in comicImageExtensions) {
            require(files.size < SafeArchives.MAX_ENTRIES) { "单章页面过多，请分章导入" }
            files += child
        }
    }
    require(files.any { it.name != "ComicInfo.xml" }) { "此目录没有图片，请直接选择图片所在的章节目录" }
    return files
}

internal suspend fun writeComicArchive(files: List<TreeDocument>, target: File, open: (Uri) -> InputStream?) {
    val buffer = ByteArray(64 * 1024)
    val space = DownloadSpaceGuard(requireNotNull(target.parentFile))
    var total = 0L
    ZipOutputStream(target.outputStream().buffered()).use { zip ->
        zip.setLevel(0)
        // Both directory enumeration order and entry timestamps affect the saved revision hash.
        for ((uri, name) in files.sortedBy { it.name }) {
            currentCoroutineContext().ensureActive()
            SafeArchives.requireSafeName(name)
            require('/' !in name && name != ".") { "漫画文件名无效" }
            zip.putNextEntry(ZipEntry(name).apply { time = 0L })
            requireNotNull(open(uri)) { "无法读取漫画文件" }.use { input ->
                var size = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    size += n
                    total += n
                    require(size <= SafeArchives.MAX_ENTRY_BYTES && total <= 1024L * 1024 * 1024) { "漫画超过单页 64 MiB 或单章 1 GiB 限制" }
                    require(space.allowsWrite(n)) { "存储空间不足" }
                    zip.write(buffer, 0, n)
                }
            }
            zip.closeEntry()
        }
    }
}
