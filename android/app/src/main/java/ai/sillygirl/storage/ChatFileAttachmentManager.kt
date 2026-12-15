package ai.sillygirl.storage

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Copies user-picked files from Android SAF `content://` URIs into the shared
 * Linux sandbox directory (`filesDir/sillygirl-global/shared/uploads`), which is
 * bind-mounted at `/var/sillygirl/shared/uploads` in every agent shell session.
 */
object ChatFileAttachmentManager {

    const val HOST_SUBDIR = "sillygirl-global/shared/uploads"
    const val SANDBOX_DIR = "/var/sillygirl/shared/uploads"
    const val MAX_FILE_BYTES: Long = 100L * 1024 * 1024 // 100 MiB
    private const val MAX_NAME_LENGTH = 120
    private const val COPY_BUFFER_BYTES = 16 * 1024

    class FileTooLargeException(val maxBytes: Long) :
        IOException("File exceeds maximum allowed size (${formatSize(maxBytes)})")

    data class AttachedFile(
        val displayName: String,
        val sandboxPath: String,
        val hostPath: String,
        val sizeBytes: Long,
        val mimeType: String? = null,
    )

    fun uploadsDir(context: Context): File =
        File(context.applicationContext.filesDir, HOST_SUBDIR)

    /**
     * Streams the document at [uri] into [uploadsDir] and returns its sandbox path.
     * Safe for arbitrary binary or text files without loading them into memory.
     */
    fun importFromUri(context: Context, uri: Uri): Result<AttachedFile> = runCatching {
        val appContext = context.applicationContext
        val resolver = appContext.contentResolver
        val mimeType = runCatching { resolver.getType(uri) }.getOrNull()

        var queriedName: String? = null
        var queriedSize: Long = -1L
        runCatching {
            resolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                        queriedName = cursor.getString(nameIdx)
                    }
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        queriedSize = cursor.getLong(sizeIdx)
                    }
                }
            }
        }

        if (queriedSize > MAX_FILE_BYTES) {
            throw FileTooLargeException(MAX_FILE_BYTES)
        }

        val rawName = queriedName?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':')?.takeIf { it.isNotBlank() }
            ?: "file_${timestampSuffix()}"
        val safeName = ensureExtension(sanitizeFileName(rawName), mimeType)

        val dir = uploadsDir(appContext)
        if (!dir.isDirectory && !dir.mkdirs()) {
            throw IOException("Cannot create uploads directory: ${dir.absolutePath}")
        }
        val targetFile = resolveUniqueFile(dir, safeName)

        var totalCopied = 0L
        val input = resolver.openInputStream(uri)
            ?: throw IOException("Cannot open selected file")
        try {
            input.use { ins ->
                FileOutputStream(targetFile).use { out ->
                    val buffer = ByteArray(COPY_BUFFER_BYTES)
                    while (true) {
                        val read = ins.read(buffer)
                        if (read < 0) break
                        totalCopied += read
                        if (totalCopied > MAX_FILE_BYTES) {
                            throw FileTooLargeException(MAX_FILE_BYTES)
                        }
                        out.write(buffer, 0, read)
                    }
                    out.flush()
                }
            }
        } catch (t: Throwable) {
            runCatching { targetFile.delete() }
            throw t
        }

        AttachedFile(
            displayName = targetFile.name,
            sandboxPath = "$SANDBOX_DIR/${targetFile.name}",
            hostPath = targetFile.absolutePath,
            sizeBytes = totalCopied,
            mimeType = mimeType,
        )
    }

    /**
     * Deletes a previously copied attachment if the user removes it before sending.
     */
    fun deleteStagedFile(attached: AttachedFile) {
        runCatching { File(attached.hostPath).delete() }
    }

    /**
     * Appends attached file paths to the user message so the AI can read them directly
     * inside the Linux sandbox via `shell`.
     */
    fun buildMessageWithAttachments(
        userText: String,
        files: List<AttachedFile>,
        headerLabel: String,
        filesOnlyInstruction: String,
    ): String {
        val trimmed = userText.trim()
        if (files.isEmpty()) return trimmed

        val lines = buildString {
            append(headerLabel)
            for (file in files) {
                append('\n')
                append("- ")
                append(file.displayName)
                append(" (")
                append(formatSize(file.sizeBytes))
                append("): ")
                append(file.sandboxPath)
            }
        }
        return if (trimmed.isNotEmpty()) {
            "$trimmed\n\n$lines"
        } else {
            "$filesOnlyInstruction\n\n$lines"
        }
    }

    internal fun sanitizeFileName(raw: String): String {
        val cleaned = raw
            .replace(Regex("[/\\\\\\u0000-\\u001F\\u007F]"), "_")
            .trim()
            .trimStart('.')
            .replace("..", "_")
            .replace(Regex("_+"), "_")
            .trimStart('.')
        if (cleaned.isEmpty()) return "attachment"
        if (cleaned.length <= MAX_NAME_LENGTH) return cleaned

        val dot = cleaned.lastIndexOf('.')
        if (dot in 1 until cleaned.length - 1) {
            val ext = cleaned.substring(dot).take(16)
            val stem = cleaned.substring(0, (MAX_NAME_LENGTH - ext.length).coerceAtLeast(1))
            return stem + ext
        }
        return cleaned.take(MAX_NAME_LENGTH)
    }

    internal fun resolveUniqueFile(dir: File, safeName: String): File {
        val direct = File(dir, safeName)
        if (!direct.exists()) return direct

        val dot = safeName.lastIndexOf('.')
        val hasExt = dot in 1 until safeName.length - 1
        val stem = if (hasExt) safeName.substring(0, dot) else safeName
        val ext = if (hasExt) safeName.substring(dot) else ""
        val stamp = timestampSuffix()

        val stamped = File(dir, "${stem}_$stamp$ext")
        if (!stamped.exists()) return stamped

        var index = 1
        while (true) {
            val candidate = File(dir, "${stem}_${stamp}_$index$ext")
            if (!candidate.exists()) return candidate
            index++
        }
    }

    internal fun formatSize(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        return String.format(Locale.US, "%.1f MB", mb)
    }

    private fun ensureExtension(name: String, mimeType: String?): String {
        if (name.contains('.') && !name.endsWith('.')) return name
        if (mimeType.isNullOrBlank()) return name
        val ext = runCatching {
            MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType)
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: return name
        return "$name.$ext"
    }

    private fun timestampSuffix(): String =
        SimpleDateFormat("HHmmss", Locale.US).format(Date())
}
