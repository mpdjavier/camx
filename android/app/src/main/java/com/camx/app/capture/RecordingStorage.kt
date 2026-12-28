package com.camx.app.capture

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class RecordingTarget(
    val displayName: String,
    val displayPath: String,
    val localFile: File? = null,
    val documentUri: Uri? = null,
    val pfd: ParcelFileDescriptor? = null,
)

data class SavedVideo(
    val name: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
    val uri: Uri,
    val isLocalFile: Boolean,
    val isImage: Boolean = false,
)

object RecordingStorage {
    private const val TAG = "CamXStorage"

    fun defaultDirectory(context: Context): File {
        val baseDir = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir
        return File(baseDir, "CamX")
    }

    fun formatFolderLabel(treeUriString: String?): String {
        val raw = treeUriString?.trim().orEmpty()
        if (raw.isEmpty()) return "Predeterminada (Movies/CamX)"
        return try {
            val uri = Uri.parse(raw)
            val docId = DocumentsContract.getTreeDocumentId(uri)
            when {
                docId.startsWith("primary:") -> {
                    val rel = docId.removePrefix("primary:").trim('/')
                    if (rel.isEmpty()) "Almacenamiento interno" else "Almacenamiento interno/$rel"
                }

                docId.contains(':') -> {
                    val vol = docId.substringBefore(':')
                    val rel = docId.substringAfter(':').trim('/')
                    if (rel.isEmpty()) vol else "$vol/$rel"
                }

                else -> docId.ifBlank { "Carpeta personalizada" }
            }
        } catch (_: Throwable) {
            "Carpeta personalizada"
        }
    }

    fun hasValidTreePermission(context: Context, treeUriString: String?): Boolean {
        val raw = treeUriString?.trim().orEmpty()
        if (raw.isEmpty()) return false
        val target = Uri.parse(raw)
        return context.contentResolver.persistedUriPermissions.any { perm ->
            perm.uri == target && perm.isReadPermission && perm.isWritePermission
        }
    }

    fun createRecordingTarget(context: Context, treeUriString: String?): RecordingTarget {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val rawTree = treeUriString?.trim().orEmpty()
        if (rawTree.isNotEmpty()) {
            val treeUri = Uri.parse(rawTree)
            val treeDocId = try {
                DocumentsContract.getTreeDocumentId(treeUri)
            } catch (e: Exception) {
                throw IOException("La carpeta elegida ya no es válida. Seleccioná otra carpeta.", e)
            }
            val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)
            val fileName = "CamX_$stamp.mp4"
            val createdUri = try {
                DocumentsContract.createDocument(
                    context.contentResolver,
                    parentDocUri,
                    "video/mp4",
                    fileName,
                )
            } catch (e: SecurityException) {
                throw IOException("Sin permiso sobre la carpeta elegida. Volvé a seleccionarla.", e)
            } ?: throw IOException("No se pudo crear el archivo en la carpeta elegida.")

            val pfd = try {
                context.contentResolver.openFileDescriptor(createdUri, "rw")
            } catch (e: Exception) {
                runCatching { DocumentsContract.deleteDocument(context.contentResolver, createdUri) }
                throw IOException("No se pudo abrir el archivo MP4 para escribir.", e)
            } ?: run {
                runCatching { DocumentsContract.deleteDocument(context.contentResolver, createdUri) }
                throw IOException("No se pudo abrir el archivo MP4 para escribir.")
            }

            val folder = formatFolderLabel(rawTree)
            return RecordingTarget(
                displayName = fileName,
                displayPath = "$folder/$fileName",
                documentUri = createdUri,
                pfd = pfd,
            )
        }

        val dir = defaultDirectory(context)
        if (!dir.exists() && !dir.mkdirs()) {
            throw IOException("No se pudo crear la carpeta de grabaciones.")
        }
        var file = File(dir, "CamX_$stamp.mp4")
        var suffix = 1
        while (file.exists()) {
            file = File(dir, "CamX_${stamp}_${suffix++}.mp4")
        }
        return RecordingTarget(
            displayName = file.name,
            displayPath = file.absolutePath,
            localFile = file,
        )
    }

    fun createPhotoTarget(context: Context, treeUriString: String?): RecordingTarget {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val rawTree = treeUriString?.trim().orEmpty()
        if (rawTree.isNotEmpty()) {
            val treeUri = Uri.parse(rawTree)
            val treeDocId = try {
                DocumentsContract.getTreeDocumentId(treeUri)
            } catch (e: Exception) {
                throw IOException("La carpeta elegida ya no es válida. Seleccioná otra carpeta.", e)
            }
            val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)
            val fileName = "CamX_$stamp.jpg"
            val createdUri = try {
                DocumentsContract.createDocument(
                    context.contentResolver,
                    parentDocUri,
                    "image/jpeg",
                    fileName,
                )
            } catch (e: SecurityException) {
                throw IOException("Sin permiso sobre la carpeta elegida. Volvé a seleccionarla.", e)
            } ?: throw IOException("No se pudo crear la foto en la carpeta elegida.")

            val folder = formatFolderLabel(rawTree)
            return RecordingTarget(
                displayName = fileName,
                displayPath = "$folder/$fileName",
                documentUri = createdUri,
            )
        }

        val dir = defaultDirectory(context)
        if (!dir.exists() && !dir.mkdirs()) {
            throw IOException("No se pudo crear la carpeta de fotos.")
        }
        var file = File(dir, "CamX_$stamp.jpg")
        var suffix = 1
        while (file.exists()) {
            file = File(dir, "CamX_${stamp}_${suffix++}.jpg")
        }
        return RecordingTarget(
            displayName = file.name,
            displayPath = file.absolutePath,
            localFile = file,
        )
    }

    fun listVideos(context: Context, treeUriString: String?): List<SavedVideo> {
        val rawTree = treeUriString?.trim().orEmpty()
        if (rawTree.isNotEmpty()) {
            return listTreeVideos(context, Uri.parse(rawTree))
        }
        val dir = defaultDirectory(context)
        val files = dir.listFiles { f ->
            f.isFile && isMediaFileName(f.name)
        } ?: return emptyList()

        val authority = "${context.packageName}.fileprovider"
        return files
            .sortedByDescending { it.lastModified() }
            .mapNotNull { file ->
                try {
                    val uri = FileProvider.getUriForFile(context, authority, file)
                    SavedVideo(
                        name = file.name,
                        sizeBytes = file.length(),
                        lastModifiedMs = file.lastModified(),
                        uri = uri,
                        isLocalFile = true,
                        isImage = isImageName(file.name),
                    )
                } catch (t: Throwable) {
                    Log.w(TAG, "No se pudo exponer ${file.name}", t)
                    null
                }
            }
    }

    private fun listTreeVideos(context: Context, treeUri: Uri): List<SavedVideo> {
        val result = mutableListOf<SavedVideo>()
        val treeDocId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (_: Throwable) {
            return emptyList()
        }
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        try {
            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                val modIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)

                while (cursor.moveToNext()) {
                    val docId = if (idIdx >= 0) cursor.getString(idIdx) else continue
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx).orEmpty() else ""
                    val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx).orEmpty() else ""
                    val isVideo = name.endsWith(".mp4", ignoreCase = true) || mime.startsWith("video/")
                    val isPhoto = isImageName(name) || mime.startsWith("image/")
                    if (!isVideo && !isPhoto) {
                        continue
                    }
                    val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else 0L
                    val modified = if (modIdx >= 0 && !cursor.isNull(modIdx)) cursor.getLong(modIdx) else 0L
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                    result.add(
                        SavedVideo(
                            name = name.ifBlank { docId },
                            sizeBytes = size,
                            lastModifiedMs = modified,
                            uri = docUri,
                            isLocalFile = false,
                            isImage = isPhoto && !isVideo,
                        ),
                    )
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "No se pudieron listar medios de la carpeta elegida", t)
        }
        return result.sortedByDescending { it.lastModifiedMs }
    }

    /** Intenta abrir la carpeta personalizada directamente en el gestor de archivos del sistema. */
    fun openFolderInFileManager(context: Context, treeUriString: String?): Boolean {
        val rawTree = treeUriString?.trim().orEmpty()
        if (rawTree.isEmpty()) return false
        return try {
            val treeUri = Uri.parse(rawTree)
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(docUri, DocumentsContract.Document.MIME_TYPE_DIR)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "El gestor de archivos no pudo abrir el directorio directamente", t)
            false
        }
    }

    fun openMedia(context: Context, media: SavedVideo): Boolean = try {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(media.uri, mimeTypeFor(media))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        true
    } catch (t: Throwable) {
        Log.w(TAG, "No se pudo abrir ${media.name}", t)
        false
    }

    fun shareMedia(context: Context, media: SavedVideo): Boolean = try {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = mimeTypeFor(media)
            putExtra(Intent.EXTRA_STREAM, media.uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(send, "Compartir ${media.name}").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
        true
    } catch (t: Throwable) {
        Log.w(TAG, "No se pudo compartir ${media.name}", t)
        false
    }

    fun openVideo(context: Context, video: SavedVideo): Boolean = openMedia(context, video)

    fun shareVideo(context: Context, video: SavedVideo): Boolean = shareMedia(context, video)

    private fun mimeTypeFor(media: SavedVideo): String = if (media.isImage) "image/jpeg" else "video/mp4"

    private fun isImageName(name: String): Boolean =
        name.endsWith(".jpg", ignoreCase = true) ||
            name.endsWith(".jpeg", ignoreCase = true) ||
            name.endsWith(".png", ignoreCase = true)

    private fun isMediaFileName(name: String): Boolean =
        name.endsWith(".mp4", ignoreCase = true) || isImageName(name)
}
