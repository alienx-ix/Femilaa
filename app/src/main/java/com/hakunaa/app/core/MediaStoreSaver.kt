package com.hakunaa.app.core

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File

/**
 * Publishes a finished file into shared storage the Android way.
 *
 * Android 10+ (scoped storage): apps cannot write a plain File into
 * Movies/Pictures/Documents. The file must go through MediaStore,
 * which also makes it visible in the Gallery/Files apps at once.
 * Android 7–9: direct File writes into the public Femilaa folders,
 * which need WRITE_EXTERNAL_STORAGE (declared maxSdkVersion=28, so
 * Android 10+ never sees it). If it is not granted yet, [save]
 * requests it at save time and returns null — the user grants it
 * and taps Save again; the finished result stays in the cache.
 * The returned URI is a FileProvider content:// URI, never
 * file:// (sharing/viewing a file:// URI throws
 * FileUriExposedException on Android 7+).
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
        // Plain text in Downloads. (Crash reports no longer use
        // this — they stay in app-private storage, see FemilaaApp.
        // The kind is kept so existing callers keep compiling.)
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
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                saveViaMediaStore(context, file, kind, displayName, mime)
            } else if (context.checkSelfPermission(
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                // Android 7-9 without the storage permission the
                // public-folder write silently failed before.
                // Ask now (save time only) and fail this attempt;
                // after granting, tapping Save again succeeds.
                requestLegacyWritePermission(context)
                null
            } else {
                saveViaFile(context, file, kind, displayName, mime)
            }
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
            if (copied != file.length()) {
                // Short copy (e.g. storage filled mid-save): a
                // truncated file must not be reported as saved.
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

    /** Last legacy-permission request, so a multi-save loop asks
     *  (and toasts) once, not once per file. */
    @Volatile
    private var lastLegacyPermissionRequestAt = 0L

    private fun requestLegacyWritePermission(context: Context) {
        val now = System.currentTimeMillis()
        if (now - lastLegacyPermissionRequestAt < 30_000L) return
        lastLegacyPermissionRequestAt = now
        // save() runs on background threads; permission dialogs and
        // toasts belong on the main thread.
        Handler(Looper.getMainLooper()).post {
            try {
                Toast.makeText(
                    context,
                    "Allow storage permission to save, then tap Save again",
                    Toast.LENGTH_LONG
                ).show()
            } catch (_: Throwable) {
            }
            try {
                (context as? Activity)?.requestPermissions(
                    arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                    7101
                )
            } catch (_: Throwable) {
                // Activity finishing etc. — the toast already told
                // the user; the next Save tap asks again.
            }
        }
    }

    private fun saveViaFile(
        context: Context, file: File, kind: Kind,
        displayName: String, mime: String
    ): Uri? {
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
            // Same rule as the MediaStore path: a short/0-byte copy
            // of a non-empty source is a failure, not a save, and
            // the partial file is removed so it cannot be mistaken
            // for the real result.
            if (dest.length() != file.length()) {
                runCatching { dest.delete() }
                null
            } else {
                // Make it visible in Gallery/Files at once, like
                // the MediaStore path does on Android 10+.
                try {
                    MediaScannerConnection.scanFile(
                        context, arrayOf(dest.absolutePath),
                        arrayOf(mime), null
                    )
                } catch (_: Throwable) {
                }
                // content:// via FileProvider (file_paths.xml lists
                // the Femilaa public folders) — a file:// URI here
                // threw FileUriExposedException when the saved file
                // was shared or viewed. The fromFile fallback only
                // runs if the provider cannot map the path, so a
                // successful save is never reported as failed.
                try {
                    FileProvider.getUriForFile(
                        context, "${context.packageName}.fileprovider", dest
                    )
                } catch (_: Throwable) {
                    Uri.fromFile(dest)
                }
            }
        } catch (_: Throwable) {
            // Remove a partial copy, but never a previous complete
            // save of the same name that this attempt could not
            // even open (its length still matches the source).
            runCatching {
                if (dest.exists() && dest.length() != file.length()) {
                    dest.delete()
                }
            }
            null
        }
    }
}
