package com.hakunaa.app.core

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File

/**
 * Publishes a finished file into shared storage the Android way.
 *
 * Android 10+ (scoped storage): apps cannot write a plain File into
 * Movies/Pictures/Documents. The file must go through MediaStore,
 * which also makes it visible in the Gallery/Files apps at once.
 * Android 7–9: direct File writes still work, so fall back to them.
 *
 * Every tool writes its result to a temp file in the app cache first,
 * then calls [save] — the work itself never touches shared storage.
 */
object MediaStoreSaver {
    enum class Kind(val folder: String, val mime: String) {
        VIDEO("Movies/Femilaa", "video/mp4"),
        IMAGE("Pictures/Femilaa", "image/jpeg"),
        DOCUMENT("Documents/Femilaa", "application/pdf"),
        // Extracted audio (MP3): Music folder, audio/mpeg mime.
        // Never use the PDF mime for an .mp3 — MediaStore can reject
        // the mismatch and the file silently never appears.
        AUDIO("Music/Femilaa", "audio/mpeg"),
        // Crash reports: plain text in Downloads, the most visible
        // place in the Files app. Never use the PDF mime for a .txt
        // file — MediaStore can reject the mismatch and the file
        // silently never appears.
        LOG("Download/Femilaa", "text/plain")
    }

    /** Save [file] as [displayName] in the shared [Kind] folder. Null on failure.
     *  [mimeOverride] replaces the Kind's default MIME when the file's real
     *  type differs (e.g. a WebM video saved through the VIDEO kind). */
    fun save(context: Context, file: File, kind: Kind, displayName: String, mimeOverride: String? = null): Uri? {
        return try {
            // 2026-12-06: a missing or 0-byte source is a failure,
            // not a save — the old code stored a genuine 0-byte file
            // as a success (a "Saved" toast for an empty file).
            if (!file.exists() || file.length() == 0L) return null
            // v0.1.260 (audit H21): the file's REAL mime type wins — the
            // Kind's default was stored even when the file was a different
            // type (a WebM video saved as video/mp4, a WebP photo saved as
            // image/jpeg), so the file opened in the wrong app. Derive it
            // from the extension; the Kind default is only the fallback.
            // An explicit mimeOverride still wins over the derivation.
            val mime = mimeOverride
                ?: mimeForExtension(file.name.substringAfterLast(".", "").lowercase())
                ?: kind.mime
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) saveViaMediaStore(context, file, kind, displayName, mime)
            else saveViaFile(file, kind, displayName)
        } catch (_: Throwable) {
            null
        }
    }

    /** MIME type for a file extension (e.g. "webm" → "video/webm"),
     *  or null when unknown (caller falls back to the Kind default). */
    private fun mimeForExtension(ext: String): String? {
        if (ext.isBlank()) return null
        return try {
            android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
        } catch (_: Throwable) {
            null
        }
    }

    private fun saveViaMediaStore(context: Context, file: File, kind: Kind, displayName: String, mimeOverride: String? = null): Uri? {
        val resolver = context.contentResolver
        val collection = when (kind) {
            Kind.VIDEO -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            Kind.IMAGE -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            Kind.AUDIO -> MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            Kind.LOG -> MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            Kind.DOCUMENT -> MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeOverride ?: kind.mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, kind.folder)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values) ?: return null
        try {
            // v0.1.260 (audit M-W4): openOutputStream() can return
            // null — the old code skipped the copy with ?.use,
            // cleared IS_PENDING anyway and returned the URI as a
            // success, leaving a 0-byte "saved" file. A null stream
            // now deletes the entry and fails, and a copy that wrote
            // 0 bytes from a non-empty source fails the same way.
            val outStream = resolver.openOutputStream(uri) ?: run {
                runCatching { resolver.delete(uri, null, null) }
                return null
            }
            var copied = 0L
            outStream.use { out ->
                file.inputStream().use { copied = it.copyTo(out) }
            }
            if (file.length() > 0 && copied == 0L) {
                runCatching { resolver.delete(uri, null, null) }
                return null
            }
            // 2026-12-06: the IS_PENDING clear used to be unchecked —
            // a failed update left the file pending/invisible while
            // callers toasted "Saved". A failed clear deletes the
            // entry and fails instead.
            val cleared = try {
                ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                    .let { resolver.update(uri, it, null, null) }
            } catch (_: Throwable) {
                0
            }
            if (cleared <= 0) {
                runCatching { resolver.delete(uri, null, null) }
                return null
            }
        } catch (_: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            return null
        }
        return uri
    }

    private fun saveViaFile(file: File, kind: Kind, displayName: String): Uri? {
        val base = when (kind) {
            Kind.VIDEO -> Environment.DIRECTORY_MOVIES
            Kind.IMAGE -> Environment.DIRECTORY_PICTURES
            Kind.AUDIO -> Environment.DIRECTORY_MUSIC
            Kind.LOG -> Environment.DIRECTORY_DOWNLOADS
            Kind.DOCUMENT -> Environment.DIRECTORY_DOCUMENTS
        }
        val dir = File(
            Environment.getExternalStoragePublicDirectory(base), "Femilaa"
        ).apply { mkdirs() }
        val dest = File(dir, displayName)
        return try {
            file.copyTo(dest, overwrite = true)
            // v0.1.260 (audit M-W4, same rule as the MediaStore
            // path): a 0-byte copy of a non-empty source is a
            // failure, not a save.
            if (file.length() > 0 && dest.length() == 0L) {
                runCatching { dest.delete() }
                null
            } else {
                Uri.fromFile(dest)
            }
        } catch (_: Throwable) {
            null
        }
    }
}
