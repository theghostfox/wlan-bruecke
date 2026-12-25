package de.wlanbruecke.app

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document

/** Liest einen vom Nutzer freigegebenen Ordner samt Unterordnern. */
object FolderReader {
    private val COLUMNS = arrayOf(
        Document.COLUMN_DOCUMENT_ID,
        Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_MIME_TYPE,
        Document.COLUMN_SIZE,
        Document.COLUMN_LAST_MODIFIED
    )

    fun list(context: Context, tree: Uri): List<LocalFile> {
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val rootName = nameOf(context, DocumentsContract.buildDocumentUriUsingTree(tree, rootId))
        val files = mutableListOf<LocalFile>()
        val open = ArrayDeque(listOf(rootId to rootName))

        while (open.isNotEmpty()) {
            val (folderId, folderPath) = open.removeFirst()
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, folderId)
            context.contentResolver.query(children, COLUMNS, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0)
                    val name = cursor.getString(1) ?: continue
                    if (name.startsWith(".")) continue // Vorschaubilder und andere Interna
                    if (cursor.getString(2) == Document.MIME_TYPE_DIR) {
                        open += id to "$folderPath/$name"
                    } else {
                        files += LocalFile(
                            uri = DocumentsContract.buildDocumentUriUsingTree(tree, id),
                            name = name,
                            size = cursor.getLong(3).takeIf { it > 0 } ?: -1L,
                            folder = folderPath,
                            takenAtMs = cursor.getLong(4)
                        )
                    }
                }
            }
        }
        return files
    }

    private fun nameOf(context: Context, document: Uri): String =
        context.contentResolver.query(
            document, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null
        )?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "Ordner"
}
