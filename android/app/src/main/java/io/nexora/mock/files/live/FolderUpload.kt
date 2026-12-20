package io.nexora.mock.files.live

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal val FOLDER_INODE_KEY = Regex("[0-9]+:[0-9]+")
internal fun folderInodeKey(identity: String?): String = identity?.split(':')?.take(2)?.joinToString(":")
    ?.takeIf(FOLDER_INODE_KEY::matches) ?: transferChanged()

internal data class FolderUploadFile(val parts: List<String>, val uri: Uri, val bytes: Long)
internal data class FolderUploadPlan(val name: String, val directories: List<List<String>>, val files: List<FolderUploadFile>)

/** Enumerate a user-selected document tree before creating anything on the server. */
internal suspend fun scanUploadFolder(resolver: ContentResolver, tree: Uri): FolderUploadPlan =
    withContext(Dispatchers.IO) {
        if (tree.scheme != ContentResolver.SCHEME_CONTENT || !DocumentsContract.isTreeUri(tree)) {
            throw LiveFilesFailure("invalid_path", "Choose a folder through Android's file picker.")
        }
        val root = DocumentsContract.getTreeDocumentId(tree)
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, root)
        val label = resolver.query(uri, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }?.takeIf(::validLiveFileName) ?: throw invalidFolderName()
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE)
        val directories = mutableListOf<List<String>>()
        val files = mutableListOf<FolderUploadFile>()
        val seen = mutableSetOf(root)
        val pending = ArrayDeque<Pair<String, List<String>>>()
        pending.add(root to emptyList())
        var total = 0L
        while (pending.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val (parent, prefix) = pending.removeFirst()
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent)
            val names = mutableSetOf<String>()
            val rows = resolver.query(children, columns, null, null, null)
                ?: throw LiveFilesFailure("permission_denied", "The selected Android folder could not be read.")
            rows.use {
                while (it.moveToNext()) {
                    currentCoroutineContext().ensureActive()
                    val id = it.getString(0)
                    val name = it.getString(1)?.takeIf(::validLiveFileName) ?: throw invalidFolderName()
                    if (id.isNullOrEmpty() || !seen.add(id) || !names.add(name)) throw invalidFolderName()
                    val parts = prefix + name
                    if (seen.size > 201 || parts.size > 16) {
                        throw LiveFilesFailure("size_limit", "Select a folder with at most 200 items and 16 levels.")
                    }
                    if (it.getString(2) == Document.MIME_TYPE_DIR) {
                        directories.add(parts)
                        pending.add(id to parts)
                    } else {
                        val bytes = if (it.isNull(3)) -1 else it.getLong(3)
                        if (files.size >= 50 || bytes !in 0..(MAX_TRANSFER_SIZE - total)) {
                            throw LiveFilesFailure("size_limit", "Select a folder with at most 50 files of known sizes, totaling up to 64 GiB.")
                        }
                        total += bytes
                        files.add(FolderUploadFile(parts, DocumentsContract.buildDocumentUriUsingTree(tree, id), bytes))
                    }
                }
            }
        }
        FolderUploadPlan(label, directories, files)
    }

private fun invalidFolderName() = LiveFilesFailure("invalid_name", "The folder contains an unsupported name or repeated item.")
