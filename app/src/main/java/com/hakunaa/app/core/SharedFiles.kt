package com.hakunaa.app.core

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.system.Os
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors

/**
 * The ONLY route from a plain [File] to another app.
 *
 * v0.1.360 (FileProvider scope): file_paths.xml used to expose
 * the WHOLE cache directory (`<cache-path path="." />`), so any
 * URI this app granted could in principle be resolved against
 * every cached file — tool results, scanner drafts, temp files.
 * The provider now exposes only `cache/shared/`, and every
 * Share/View call site goes through [uriFor], which places the
 * one file being shared into its own folder under `shared/`
 * first. Nothing else in the cache is reachable through the
 * provider, and a granted URI names exactly that one file.
 *
 * The shared entry is a hard link when the filesystem allows it
 * (same filesystem — the normal case for cache results), so
 * sharing a large video is instant and uses no extra space;
 * deleting the original cache file does not break the shared
 * entry. When a hard link is impossible (different filesystem,
 * e.g. a legacy Android 7-9 save in a public folder), the file
 * is copied and the copy length is verified before the URI is
 * handed out — a short copy fails instead of sharing a
 * truncated file.
 *
 * Shared entries are kept for 24 hours (see CacheManager, which
 * never expires `shared/` sooner) so a receiving app that reads
 * slowly — a large WhatsApp upload, a PDF viewer left open —
 * cannot lose the file mid-read just because the user's cache
 * duration is 5 minutes. Older entries are pruned here.
 */
object SharedFiles {

    const val SHARED_DIR_NAME = "shared"
    const val RETENTION_MS = 24L * 60 * 60 * 1000

    // v0.1.363: share preparation (hard link, or the copy
    // fallback for a large file on another filesystem) and
    // old-entry pruning run on this background thread, never
    // on the UI thread — a large share can no longer freeze
    // the screen. Callbacks are delivered on the main thread.
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "femilaa-share-prep").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * Async [uriFor]: prepares the shared entry in the
     * background, then calls [onResult] on the main thread
     * with the URI, or null when preparation failed (callers
     * show their existing honest toast). Use from every UI
     * click handler; [uriFor] itself stays for callers that
     * are already off the UI thread.
     */
    // v0.1.364: in-flight async preparations, by canonical
    // path. A double-tap on Share/View used to queue two
    // preparations and open two choosers back to back; a
    // second request for the SAME file while one is already
    // preparing is dropped (returns false) so exactly one
    // chooser opens. The flag clears before the callback, so
    // a later tap after returning works normally.
    private val inFlight = mutableSetOf<String>()

    fun uriForAsync(
        context: Context,
        file: File,
        onResult: (Uri?) -> Unit
    ): Boolean {
        val key = try { file.canonicalPath } catch (_: Throwable) { file.absolutePath }
        synchronized(inFlight) {
            if (!inFlight.add(key)) return false
        }
        val appContext = context.applicationContext
        executor.execute {
            val uri = try {
                uriFor(appContext, file)
            } catch (_: Throwable) {
                null
            }
            mainHandler.post {
                synchronized(inFlight) { inFlight.remove(key) }
                onResult(uri)
            }
        }
        return true
    }

    fun sharedRoot(context: Context): File =
        File(context.cacheDir, SHARED_DIR_NAME)

    /** True when [file] already lives under `cache/shared/`. */
    fun isShared(context: Context, file: File): Boolean {
        return try {
            val root = sharedRoot(context).canonicalPath
            val path = file.canonicalPath
            path == root || path.startsWith(root + File.separator)
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * A content:// URI for [file] that another app may read.
     * Throws [IOException] when the file is missing or cannot be
     * placed under `cache/shared/` — callers already wrap their
     * Share/View taps in try/catch with an honest toast, exactly
     * as they did for FileProvider failures before.
     */
    fun uriFor(context: Context, file: File): Uri {
        if (!file.isFile) throw IOException("File does not exist: ${file.name}")
        val root = sharedRoot(context)
        if (!root.isDirectory && !root.mkdirs() && !root.isDirectory) {
            throw IOException("Could not create shared folder")
        }
        // Already under shared/ (e.g. re-sharing a shared entry):
        // hand it out as-is, no second copy/link.
        if (isShared(context, file)) {
            return FileProvider.getUriForFile(
                context, "${context.packageName}.fileprovider", file
            )
        }
        // Pruning can delete large old copies — background only.
        executor.execute { pruneOldEntries(root) }
        // One folder per share: the receiver sees the original
        // file name, and two shares of same-named files can
        // never overwrite each other.
        val dir = File(
            root,
            "share_${System.currentTimeMillis()}_${UUID.randomUUID()}"
        )
        if (!dir.mkdirs() && !dir.isDirectory) {
            throw IOException("Could not create shared folder")
        }
        val safeName = file.name
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .ifBlank { "Femilaa file" }
        val dest = File(dir, safeName)
        try {
            try {
                // Instant, no extra space. The shared entry keeps
                // the content alive even if the cache original is
                // cleaned while the receiver is still reading.
                Os.link(file.absolutePath, dest.absolutePath)
            } catch (_: Throwable) {
                // Different filesystem / link not permitted: copy,
                // and verify the copy is complete before sharing.
                file.inputStream().use { input ->
                    dest.outputStream().use { output -> input.copyTo(output) }
                }
                if (dest.length() != file.length()) {
                    throw IOException("Shared copy was incomplete")
                }
            }
            if (!dest.isFile || dest.length() != file.length()) {
                throw IOException("Shared copy was incomplete")
            }
        } catch (t: Throwable) {
            runCatching { dest.delete() }
            runCatching { dir.delete() }
            throw if (t is IOException) t else IOException("Could not share file", t)
        }
        return FileProvider.getUriForFile(
            context, "${context.packageName}.fileprovider", dest
        )
    }

    /** Remove shared entries older than the retention window.
     *  Best-effort: a failed prune never blocks a share. */
    private fun pruneOldEntries(root: File) {
        try {
            val cutoff = System.currentTimeMillis() - RETENTION_MS
            val children = root.listFiles() ?: return
            for (child in children) {
                try {
                    if (child.lastModified() < cutoff) child.deleteRecursively()
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
    }
}
