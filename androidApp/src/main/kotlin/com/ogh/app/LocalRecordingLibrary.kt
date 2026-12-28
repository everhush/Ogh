package com.ogh.app

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import com.ogh.shared.domain.LocalRecordingItem
import java.io.File

internal interface RecordingLibraryBridge {
    fun listSafRecordings(folderUri: String): List<LocalRecordingItem>
    fun listMediaStoreRecordings(): List<LocalRecordingItem>
    fun listLegacyRecordings(): List<LocalRecordingItem>
    fun deleteSafRecording(contentUri: String): Boolean
    fun deleteMediaStoreRecording(contentUri: String): Boolean
    fun deleteLegacyRecording(contentUri: String): Boolean
}

private class AndroidRecordingLibraryBridge(context: Context) : RecordingLibraryBridge {
    private val appContext = context.applicationContext

    override fun listSafRecordings(folderUri: String): List<LocalRecordingItem> {
        val treeUri = folderUri.toUri()
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            treeUri,
            DocumentsContract.getTreeDocumentId(treeUri),
        )
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        val items = mutableListOf<LocalRecordingItem>()
        val pendingStagedUris = LocalRecordingCoordinator.pendingStagedSafUris(appContext)
        appContext.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            val modCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            while (cursor.moveToNext()) {
                val docId = if (idCol >= 0) cursor.getString(idCol) else continue
                val name = if (nameCol >= 0) cursor.getString(nameCol).orEmpty() else ""
                val mime = if (mimeCol >= 0) cursor.getString(mimeCol).orEmpty() else ""
                if (!LocalRecordingLibrary.isSafMp4Document(mime, name)) continue
                val size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else 0L
                val modified = if (modCol >= 0 && !cursor.isNull(modCol)) cursor.getLong(modCol) else 0L
                val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId).toString()
                if (docUri in pendingStagedUris) continue
                items += LocalRecordingItem(
                    id = docUri,
                    displayName = name.ifBlank { "recording.mp4" },
                    sizeBytes = size,
                    modifiedAtMs = modified,
                    contentUri = docUri,
                )
            }
        }
        return items.sortedByDescending(LocalRecordingItem::modifiedAtMs)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    override fun listMediaStoreRecordings(): List<LocalRecordingItem> {
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DATE_MODIFIED,
        )
        val selection = "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ? AND ${MediaStore.Video.Media.IS_PENDING} = 0"
        val args = arrayOf("${Environment.DIRECTORY_MOVIES}/${LocalRecordingStorage.OGH_DIRECTORY}/%")
        val sort = "${MediaStore.Video.Media.DATE_MODIFIED} DESC"
        val items = mutableListOf<LocalRecordingItem>()
        appContext.contentResolver.query(collection, projection, selection, args, sort)?.use { cursor ->
            val idCol = cursor.getColumnIndex(MediaStore.Video.Media._ID)
            val nameCol = cursor.getColumnIndex(MediaStore.Video.Media.DISPLAY_NAME)
            val sizeCol = cursor.getColumnIndex(MediaStore.Video.Media.SIZE)
            val modCol = cursor.getColumnIndex(MediaStore.Video.Media.DATE_MODIFIED)
            while (cursor.moveToNext()) {
                val id = if (idCol >= 0) cursor.getLong(idCol) else continue
                val name = if (nameCol >= 0) cursor.getString(nameCol).orEmpty() else "recording.mp4"
                val size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else 0L
                val modifiedMs = if (modCol >= 0 && !cursor.isNull(modCol)) cursor.getLong(modCol) * 1000L else 0L
                val uri = Uri.withAppendedPath(collection, id.toString()).toString()
                items += LocalRecordingItem(
                    id = uri,
                    displayName = name,
                    sizeBytes = size,
                    modifiedAtMs = modifiedMs,
                    contentUri = uri,
                )
            }
        }
        return items
    }

    @Suppress("DEPRECATION")
    override fun listLegacyRecordings(): List<LocalRecordingItem> {
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
            LocalRecordingStorage.OGH_DIRECTORY,
        )
        val files = dir.listFiles { file ->
            file.isFile && file.name.endsWith(".mp4", ignoreCase = true)
        } ?: return emptyList()
        val authority = "${appContext.packageName}.fileprovider"
        return files.sortedByDescending(File::lastModified).map { file ->
            val contentUri = FileProvider.getUriForFile(appContext, authority, file).toString()
            LocalRecordingItem(
                id = file.absolutePath,
                displayName = file.name,
                sizeBytes = file.length(),
                modifiedAtMs = file.lastModified(),
                contentUri = contentUri,
            )
        }
    }

    override fun deleteSafRecording(contentUri: String): Boolean =
        runCatching { DocumentsContract.deleteDocument(appContext.contentResolver, contentUri.toUri()) }
            .getOrDefault(false)

    override fun deleteMediaStoreRecording(contentUri: String): Boolean =
        runCatching { appContext.contentResolver.delete(contentUri.toUri(), null, null) > 0 }
            .getOrDefault(false)

    override fun deleteLegacyRecording(contentUri: String): Boolean {
        val file = File(contentUri)
        if (!file.exists()) return false
        return runCatching { file.delete() }.getOrDefault(false)
    }
}

/** Local-only archive browser backed by the user-selected SAF folder or Movies/Ogh. */
internal object LocalRecordingLibrary {

    internal fun isSafMp4Document(mimeType: String?, displayName: String?): Boolean {
        if (mimeType == DocumentsContract.Document.MIME_TYPE_DIR) return false
        return mimeType == "video/mp4" || displayName.orEmpty().endsWith(".mp4", ignoreCase = true)
    }

    fun listRecordings(
        context: Context,
        folderUri: String?,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): List<LocalRecordingItem> = listRecordings(
        bridge = AndroidRecordingLibraryBridge(context),
        folderUri = folderUri,
        sdkInt = sdkInt,
    )

    internal fun listRecordings(
        bridge: RecordingLibraryBridge,
        folderUri: String?,
        sdkInt: Int,
    ): List<LocalRecordingItem> = when {
        !folderUri.isNullOrBlank() -> bridge.listSafRecordings(folderUri)
        sdkInt >= Build.VERSION_CODES.Q -> bridge.listMediaStoreRecordings()
        else -> bridge.listLegacyRecordings()
    }

    fun deleteRecording(
        context: Context,
        item: LocalRecordingItem,
        folderUri: String?,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): Boolean = deleteRecording(
        bridge = AndroidRecordingLibraryBridge(context),
        item = item,
        folderUri = folderUri,
        sdkInt = sdkInt,
    )

    internal fun deleteRecording(
        bridge: RecordingLibraryBridge,
        item: LocalRecordingItem,
        folderUri: String?,
        sdkInt: Int,
    ): Boolean = when {
        !folderUri.isNullOrBlank() -> bridge.deleteSafRecording(item.contentUri)
        sdkInt >= Build.VERSION_CODES.Q -> bridge.deleteMediaStoreRecording(item.contentUri)
        else -> bridge.deleteLegacyRecording(item.id)
    }
}
