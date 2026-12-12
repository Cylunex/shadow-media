package com.shadow.media.library

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.documentfile.provider.DocumentFile
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class TreeDocument(val uri: Uri, val name: String, val mimeType: String?)

/** A provider may publish partial results while a remote directory is still loading. */
internal suspend fun ContentResolver.forEachChild(directory: Uri, visit: (TreeDocument) -> Unit) {
    val children = DocumentsContract.buildChildDocumentsUriUsingTree(directory, DocumentsContract.getDocumentId(directory))
    val projection = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
    val cursor = query(children, projection, null, null, null) ?: throw IOException("无法读取目录")
    cursor.use {
        val extras = it.extras
        if (extras.getBoolean(DocumentsContract.EXTRA_LOADING) || extras.containsKey(DocumentsContract.EXTRA_ERROR)) {
            throw IOException("目录暂未完整加载，请稍后重试")
        }
        val id = it.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID)
        val title = it.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME)
        val type = it.getColumnIndexOrThrow(Document.COLUMN_MIME_TYPE)
        while (it.moveToNext()) {
            currentCoroutineContext().ensureActive()
            val uri = DocumentsContract.buildDocumentUriUsingTree(directory, it.getString(id))
            visit(TreeDocument(uri, it.getString(title).orEmpty(), it.getString(type)))
        }
    }
}

/** Keep the tree grant when descending. Reuse each child's name and MIME type from the listing. */
internal suspend fun ContentResolver.walkFiles(
    root: DocumentFile,
    visit: suspend (TreeDocument, List<TreeDocument>) -> Unit,
) {
    val pending = ArrayDeque<Pair<TreeDocument, Int>>()
    val seen = hashSetOf(root.uri)
    pending.add(TreeDocument(root.uri, root.name.orEmpty(), Document.MIME_TYPE_DIR) to 0)
    while (pending.isNotEmpty()) {
        currentCoroutineContext().ensureActive()
        val (directory, depth) = pending.removeFirst()
        val files = mutableListOf<TreeDocument>()
        forEachChild(directory.uri) { child ->
            if (child.mimeType != Document.MIME_TYPE_DIR) files += child
            else if (seen.add(child.uri)) {
                require(depth < 32 && seen.size <= 10_000) { "目录层级或数量过多，请选择较小的目录" }
                pending.add(child to depth + 1)
            }
        }
        visit(directory, files)
    }
}
