package com.hakunaa.app.core

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.widget.Toast
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Publishes a finished file into shared storage the Android way.
 *
 * Android 10+ (scoped storage): apps cannot write a plain File into
 * Movies/Pictures/Documents. The file must go through MediaStore,
 * which also makes it visible in the Gallery/Files apps at once.
 * Android 7–9: direct File writes into the public Femilaa folders,
 * which need WRITE_EXTERNAL_STORAGE (declared maxSdkVersion=28, so
 * Android 10+ never sees it). If it is not granted yet, [save]
 * queues the exact pending save, asks via
 * [LegacySavePermissionActivity], and resumes it automatically
 * once granted — no second Save tap. A legacy save NEVER
 * overwrites an existing file: a taken name becomes
 * "Document (1).pdf", "Document (2).pdf", … (v0.1.350).
 * The returned URI is a content:// URI (MediaStore on
 * Android 10+, cache/shared/ via SharedFiles on Android 7-9).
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

    internal const val EXTRA_LEGACY_GENERATION = "femilaa_legacy_generation"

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
                // Android 7-9 without the storage permission:
                // queue THIS save and ask now (save time only).
                // Granting resumes it automatically; denying
                // fails it with a clear message. Exactly once —
                // the pending entry is taken atomically.
                saveAfterLegacyPermission(context, file, kind, displayName, mime)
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

    /** One queued Android 7-9 save waiting on the storage
     *  permission. [latch] lets a background caller wait for the
     *  real result, so its UI updates exactly as a normal save;
     *  a main-thread caller cannot wait (the permission activity
     *  needs the main thread), so it completes async with a toast. */
    internal class PendingLegacySave(
        val file: File,
        val kind: Kind,
        val displayName: String,
        val mime: String,
        val waitForResult: Boolean
    ) {
        val latch = CountDownLatch(1)
        @Volatile var result: Uri? = null
    }

    private val pendingLegacySaves = mutableListOf<PendingLegacySave>()

    // v0.1.359: ONE central permission request. Guarded by
    // synchronized(pendingLegacySaves) together with the queue:
    // the first queued save launches the permission activity,
    // simultaneous saves only queue and wait — they never launch
    // a second activity. [legacyPermissionGeneration] identifies
    // the in-flight request so a stale activity (e.g. returning
    // after every waiter timed out and a NEW request started)
    // cannot complete/clear the newer request. Android 10+
    // never touches any of this.
    private var legacyPermissionInFlight = false
    private var legacyPermissionGeneration = 0L

    /** Last denial, so a multi-save loop does not re-ask (and
     *  re-toast) once per file right after the user said no. */
    @Volatile
    private var lastLegacyDenialAt = 0L

    private fun saveAfterLegacyPermission(
        context: Context, file: File, kind: Kind,
        displayName: String, mime: String
    ): Uri? {
        if (System.currentTimeMillis() - lastLegacyDenialAt < 10_000L) {
            return null
        }
        val onMainThread = Looper.myLooper() == Looper.getMainLooper()
        val pending = PendingLegacySave(
            file, kind, displayName, mime, waitForResult = !onMainThread
        )
        // Queue + launch decision atomically: only the save that
        // finds no request in flight launches the activity.
        val launchGeneration: Long?
        synchronized(pendingLegacySaves) {
            pendingLegacySaves.add(pending)
            if (legacyPermissionInFlight) {
                launchGeneration = null
            } else {
                legacyPermissionInFlight = true
                launchGeneration = ++legacyPermissionGeneration
            }
        }
        if (launchGeneration != null) {
            // Permission dialogs belong on the main thread; save()
            // usually runs on a background thread.
            Handler(Looper.getMainLooper()).post {
                try {
                    val intent = Intent(context, LegacySavePermissionActivity::class.java)
                    intent.putExtra(EXTRA_LEGACY_GENERATION, launchGeneration)
                    if (context !is Activity) {
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                } catch (_: Throwable) {
                    // Could not even ask — fail the queued saves
                    // instead of leaving callers waiting forever.
                    completePendingLegacySaves(
                        context, granted = false, generation = launchGeneration
                    )
                }
            }
        }
        if (onMainThread) return null
        // Background caller: wait for the user's answer, then
        // return the REAL save result. The timeout only guards a
        // permission flow that never comes back (process death
        // drops the queue anyway; the result stays in cache and
        // Save can be tapped again).
        val answered = try {
            pending.latch.await(120, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            false
        }
        if (!answered) {
            synchronized(pendingLegacySaves) {
                pendingLegacySaves.remove(pending)
                // Last waiter gone: release the in-flight slot so
                // a later save can ask again. Bumping the
                // generation makes the abandoned activity's late
                // answer a no-op for any newer request.
                if (pendingLegacySaves.isEmpty() && legacyPermissionInFlight) {
                    legacyPermissionInFlight = false
                    legacyPermissionGeneration++
                }
            }
            return null
        }
        return pending.result
    }

    /** Called once by [LegacySavePermissionActivity] with the
     *  user's answer. Takes the whole queue atomically, so a
     *  save can never run twice, then performs each queued save
     *  exactly once (granted) or fails it (denied). */
    internal fun completePendingLegacySaves(
        context: Context, granted: Boolean, generation: Long
    ) {
        val queue: List<PendingLegacySave>
        synchronized(pendingLegacySaves) {
            // Stale activity (its waiters all timed out and a
            // newer request may be in flight): never drain or
            // clear the newer request's queue/flag.
            if (!legacyPermissionInFlight ||
                generation != legacyPermissionGeneration
            ) return
            queue = pendingLegacySaves.toList()
            pendingLegacySaves.clear()
            legacyPermissionInFlight = false
        }
        if (queue.isEmpty()) return
        if (!granted) {
            lastLegacyDenialAt = System.currentTimeMillis()
            Handler(Looper.getMainLooper()).post {
                try {
                    Toast.makeText(
                        context,
                        "Storage permission denied — file not saved. Tap Save to try again.",
                        Toast.LENGTH_LONG
                    ).show()
                } catch (_: Throwable) {
                }
            }
            for (pending in queue) {
                pending.result = null
                pending.latch.countDown()
            }
            return
        }
        // Granted: resume every queued save off the main thread
        // (file copies), then release each waiting caller with
        // its real URI. Async (main-thread) saves get a toast,
        // because their caller already returned.
        Thread {
            var asyncSaved = 0
            var asyncFailed = 0
            for (pending in queue) {
                val uri = try {
                    if (pending.file.exists() && pending.file.length() > 0) {
                        saveViaFile(
                            context, pending.file, pending.kind,
                            pending.displayName, pending.mime
                        )
                    } else null
                } catch (_: Throwable) {
                    null
                }
                pending.result = uri
                if (!pending.waitForResult) {
                    if (uri != null) asyncSaved++ else asyncFailed++
                }
                pending.latch.countDown()
            }
            if (asyncSaved > 0 || asyncFailed > 0) {
                Handler(Looper.getMainLooper()).post {
                    try {
                        Toast.makeText(
                            context,
                            when {
                                asyncFailed == 0 ->
                                    if (asyncSaved == 1) "Saved" else "Saved $asyncSaved files"
                                asyncSaved == 0 -> "Save failed — try again"
                                else -> "Saved $asyncSaved, $asyncFailed failed"
                            },
                            Toast.LENGTH_LONG
                        ).show()
                    } catch (_: Throwable) {
                    }
                }
            }
        }.start()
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
        // v0.1.350: NEVER overwrite on Android 7-9. Reserve a
        // unique destination atomically (createNewFile fails if
        // the name is taken, even by another app): "Document.pdf"
        // taken -> "Document (1).pdf", then (2), (3), … The
        // reserved empty file is then filled by the copy below;
        // a failed/short copy deletes only that reservation.
        // Android 10+ MediaStore already auto-uniques names and
        // is unchanged. A display name is a NAME, never a path.
        val safeName = displayName.substringAfterLast('/')
            .substringAfterLast('\\').ifBlank { "Femilaa file" }
        val dest = reserveUniqueFile(dir, safeName) ?: return null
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
                // content:// via SharedFiles — v0.1.360: the
                // provider exposes ONLY cache/shared/, so the
                // saved file is linked/copied there for Open/Share
                // instead of exposing the public Femilaa folders.
                // The fromFile fallback only runs if that shared
                // entry cannot be made, so a successful save is
                // never reported as failed (unchanged fallback).
                try {
                    SharedFiles.uriFor(context, dest)
                } catch (_: Throwable) {
                    Uri.fromFile(dest)
                }
            }
        } catch (_: Throwable) {
            // Remove only THIS attempt's reserved destination —
            // it was created by reserveUniqueFile above, so no
            // previous save can be touched here.
            runCatching { dest.delete() }
            null
        }
    }

    /** Atomically reserve [displayName] in [dir], or the first
     *  free "name (n).ext" variant. Null when no name could be
     *  reserved (folder not writable / 10000 collisions).
     *  v0.1.364: a very long name made createNewFile throw
     *  ENAMETOOLONG and the whole legacy save failed — the base
     *  name is now truncated (UTF-8 byte-safe, extension kept)
     *  so every candidate, " (n)" suffix included, fits the
     *  255-byte filename limit. */
    private fun reserveUniqueFile(dir: File, displayName: String): File? {
        val dot = displayName.lastIndexOf('.')
        val rawBase = if (dot > 0) displayName.substring(0, dot) else displayName
        val rawExtension = if (dot > 0) displayName.substring(dot) else ""
        // An absurd "extension" (hundreds of chars) cannot be
        // kept whole inside 255 bytes; cap it so a usable base
        // always remains. Real extensions are far below this.
        val extension = truncateUtf8(rawExtension, 64)
        for (n in 0..9999) {
            val suffix = if (n == 0) "" else " ($n)"
            val maxBaseBytes = 255 -
                extension.toByteArray(Charsets.UTF_8).size -
                suffix.toByteArray(Charsets.UTF_8).size
            val baseName = truncateUtf8(rawBase, maxBaseBytes)
                .trimEnd('.', ' ')
                .ifBlank { "Femilaa file" }
            val candidate = File(dir, "$baseName$suffix$extension")
            try {
                if (candidate.createNewFile()) return candidate
            } catch (_: Throwable) {
                return null
            }
        }
        return null
    }

    /** [text] cut to at most [maxBytes] UTF-8 bytes, never
     *  splitting a multi-byte character (whole code points are
     *  dropped from the end). */
    private fun truncateUtf8(text: String, maxBytes: Int): String {
        if (maxBytes <= 0) return ""
        var out = text
        while (out.isNotEmpty() &&
            out.toByteArray(Charsets.UTF_8).size > maxBytes
        ) {
            val drop = Character.charCount(
                Character.codePointBefore(out, out.length)
            )
            out = out.dropLast(drop)
        }
        return out
    }
}

/**
 * Transparent helper that asks for WRITE_EXTERNAL_STORAGE on
 * Android 7-9 at save time and hands the answer back to
 * [MediaStoreSaver], which resumes the queued save(s)
 * automatically (v0.1.350). It has no UI of its own: it asks,
 * reports, and finishes. Declared exported=false in the
 * manifest; never launched by anything else.
 */
class LegacySavePermissionActivity : Activity() {
    private var generation = -1L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        generation = intent?.getLongExtra(
            MediaStoreSaver.EXTRA_LEGACY_GENERATION, -1L
        ) ?: -1L
        if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            MediaStoreSaver.completePendingLegacySaves(
                this, granted = true, generation = generation
            )
            finish()
            return
        }
        try {
            requestPermissions(
                arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 7101
            )
        } catch (_: Throwable) {
            MediaStoreSaver.completePendingLegacySaves(
                this, granted = false, generation = generation
            )
            finish()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != 7101) return
        val granted = grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED
        MediaStoreSaver.completePendingLegacySaves(
            this, granted, generation = generation
        )
        finish()
    }
}
