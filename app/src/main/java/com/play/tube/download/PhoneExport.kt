package com.play.tube.download

import com.play.tube.R
import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.play.tube.data.DownloadRecord
import com.play.tube.data.LocalStore
import java.io.File
import java.nio.ByteBuffer

/**
 * Optional second copy of a finished download in the phone's public storage
 * (Music/PlayTube or Movies/PlayTube), so it shows up in the gallery / music
 * apps and survives uninstalling PlayTube. Android 10+ only (uses MediaStore,
 * no storage permission needed). Video+audio downloads, which are kept as two
 * files inside the app, are joined into one MP4 first.
 */
object PhoneExport {

    private const val TAG = "PhoneExport"

    val isSupported: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    private val pendingUris = java.util.concurrent.ConcurrentHashMap<String, android.net.Uri>()

    private val plainFiles = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun isDirect(path: String) = pendingUris.containsKey(path) || plainFiles.contains(path)

    /** True when the person granted "All files access" (Android 11+). */
    fun hasAllFiles(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()

    /**
     * Whether plain File access to public folders works: "All files access" on Android 11+,
     * the storage permission on older versions (Android 10 additionally needs legacy storage).
     */
    fun canWritePlain(context: Context): Boolean = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> Environment.isExternalStorageManager()
        else -> androidx.core.content.ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.WRITE_EXTERNAL_STORAGE
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || Environment.isExternalStorageLegacy())
    }

    @Suppress("DEPRECATION")
    private fun publicDir(type: String): File = Environment.getExternalStoragePublicDirectory(type)

    private fun plainDir(@Suppress("UNUSED_PARAMETER") audio: Boolean): File = targetDir()

    /** MediaStore collection + folder: Download/PlayTube (Android 10+). */
    private fun storeFor(@Suppress("UNUSED_PARAMETER") audio: Boolean): Pair<android.net.Uri, String> =
        MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to
            (Environment.DIRECTORY_DOWNLOADS + "/Play-Tube")

    /** The folder downloads go to: the person's choice, or Download/PlayTube. */
    fun targetDir(): File {
        com.play.tube.util.AppPrefs.downloadDir?.let { return File(it) }
        @Suppress("DEPRECATION")
        return File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Play-Tube")
    }

    /** Turns a folder picked with the system picker into a real path (internal storage / SD card). */
    fun pathFromTree(uri: android.net.Uri): String? = runCatching {
        val id = android.provider.DocumentsContract.getTreeDocumentId(uri)
        val vol = id.substringBefore(':')
        val rel = id.substringAfter(':', "")
        val root = if (vol.equals("primary", true)) "/storage/emulated/0" else "/storage/$vol"
        if (rel.isEmpty()) root else "$root/$rel"
    }.getOrNull()

    private fun plainTarget(title: String, quality: String, ext: String, audio: Boolean): String? = runCatching {
        val dir = plainDir(audio)
        if (!dir.exists() && !dir.mkdirs()) return null
        val safe = title.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(80).ifBlank { "PlayTube" }
        val base = if (quality.isBlank()) safe else "$safe (${quality.replace(" ", "")})"
        var f = File(dir, "$base.$ext")
        var n = 1
        while (f.exists()) { f = File(dir, "$base ($n).$ext"); n++ }
        if (!f.createNewFile()) return null
        plainFiles.add(f.absolutePath)
        f.absolutePath
    }.getOrNull()

    /**
     * Creates the final file in Download/PlayTube up front (hidden until finished) so the
     * download writes straight into it. Returns its path, or null when not possible
     * (older Android, setting off, or the path can't be opened) -- the caller then uses
     * the app folder.
     */
    fun createDirectTarget(context: Context, title: String, quality: String, ext: String, audio: Boolean): String? {
        if (!com.play.tube.util.AppPrefs.saveCopyToPhone) return null
        appContext = context.applicationContext
        if (canWritePlain(context)) plainTarget(title, quality, ext, audio)?.let { return it }
        if (!isSupported) return null
        return runCatching {
            val resolver = context.contentResolver
            val safe = title.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(80).ifBlank { "PlayTube" }
            val mime = when (ext) {
                "m4a" -> "audio/mp4"
                "webm" -> if (audio) "audio/webm" else "video/webm"
                else -> if (audio) "audio/mp4" else "video/mp4"
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "$safe (${quality.replace(" ", "")}).$ext")
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, storeFor(audio).second)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(storeFor(audio).first, values)
                ?: return null
            @Suppress("DEPRECATION")
            val path = resolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
            // The download engine writes with plain file access: make sure that works here.
            val writable = path != null && runCatching {
                java.io.RandomAccessFile(File(path), "rw").use { }
                true
            }.getOrDefault(false)
            if (!writable) {
                resolver.delete(uri, null, null)
                return null
            }
            pendingUris[path!!] = uri
            path
        }.getOrNull()
    }

    /** Called when a download finishes: reveal a direct file, or move/copy as set up. */
    fun onDone(context: Context, record: DownloadRecord) {
        val direct = record.filePaths.filter { isDirect(it) }
        direct.forEach { path ->
            if (plainFiles.remove(path)) {
                // Make the finished file show up in Gallery / file managers.
                runCatching { android.media.MediaScannerConnection.scanFile(context, arrayOf(path), null, null) }
                return@forEach
            }
            val uri = pendingUris.remove(path) ?: return@forEach
            runCatching {
                context.contentResolver.update(
                    uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null
                )
            }
        }
        if (direct.isEmpty() && com.play.tube.util.AppPrefs.saveCopyToPhone) exportAsync(context, record)
    }

    /** A failed / cancelled download: remove the hidden placeholder file. */
    fun discard(path: String) {
        plainFiles.remove(path)
        val uri = pendingUris.remove(path)
        val app = appContext
        if (uri != null && app != null) runCatching { app.contentResolver.delete(uri, null, null) }
        else runCatching { File(path).takeIf { it.path.contains("/Play-Tube/") }?.delete() }
    }

    private var appContext: Context? = null
    private val running = java.util.Collections.synchronizedSet(HashSet<Long>())

    /** True while the picture and sound of this HD download are being joined. */
    fun isMerging(record: DownloadRecord): Boolean {
        val key = record.downloadIds.firstOrNull() ?: return false
        return running.contains(key)
    }

    /** Runs in the background; failures are logged and never affect the download. */
    fun exportAsync(context: Context, record: DownloadRecord) {
        if (!isSupported && !canWritePlain(context)) return
        val app = context.applicationContext
        appContext = app
        val key = record.downloadIds.firstOrNull() ?: return
        // One merge per download at a time (refreshStatuses can ask again while it is running).
        if (!running.add(key)) return
        Thread {
            try {
                runCatching { export(app, record) }
                    .onFailure {
                    Log.w(TAG, "Export failed for ${record.title}", it)
                }
            } finally {
                running.remove(key)
            }
        }.start()
    }

    private fun export(context: Context, record: DownloadRecord) {
        val files = record.filePaths.map { File(it) }.filter { it.isFile }
        if (files.isEmpty()) return
        val safeTitle = record.title.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(80).ifBlank { record.videoId }
        val isAudio = record.type == DownloadCenter.TYPE_AUDIO
        var ext = if (isAudio) "m4a" else "mp4"
        var mime = if (isAudio) "audio/mp4" else "video/mp4"
        var temp: File? = null
        try {
            val source: File = if (record.type == DownloadCenter.TYPE_AV) {
                if (files.size < 2) return
                // Joining needs room for the new file next to the two parts.
                val need = files.sumOf { it.length() } + 50L * 1024 * 1024
                if (context.cacheDir.usableSpace < need) {
                    notifyFailure(context, R.string.dl_merge_no_space)
                    return
                }
                // FFmpeg joins any codec pair without re-encoding; MediaMuxer is the fallback (H.264 + AAC).
                var joined: File? =
                    AvMerger.mergeBlocking(files[0], files[1], File(context.cacheDir, "export_${record.videoId}.mp4"))
                if (joined == null) {
                    val fallback = File(context.cacheDir, "export_${record.videoId}_mm.mp4")
                    if (mux(files[0], files[1], fallback)) joined = fallback
                }
                if (joined == null) {
                    notifyFailure(context, R.string.dl_merge_failed)
                    return
                }
                temp = joined
                ext = joined.extension
                mime = when (ext) { "webm" -> "video/webm"; "mkv" -> "video/x-matroska"; else -> "video/mp4" }
                joined
            } else files.first()

            val newPath = copyToDownloads(context, source, "$safeTitle.$ext", mime) ?: return
            // Only switch over (and free the app copy) when the new file is really readable.
            val copy = File(newPath)
            if (copy.canRead() && copy.length() == source.length()) {
                LocalStore.updateDownloadPaths(context, record.downloadIds.first(), listOf(newPath))
                files.forEach { runCatching { it.delete() } }
            }
        } finally {
            temp?.delete()
        }
    }

    /** Writes [src] into Download/PlayTube through MediaStore; returns the new file's path. */
    private fun copyToDownloads(context: Context, src: File, name: String, mime: String): String? {
        val audio = mime.startsWith("audio")
        if (canWritePlain(context)) {
            val ext = name.substringAfterLast('.', "")
            val base = name.removeSuffix(".$ext")
            val path = plainTarget(base, "", ext, audio)
            if (path != null) {
                plainFiles.remove(path)
                File(path).outputStream().use { out -> src.inputStream().use { it.copyTo(out) } }
                runCatching { android.media.MediaScannerConnection.scanFile(context, arrayOf(path), null, null) }
                return path
            }
        }
        if (!isSupported) return null
        val resolver = context.contentResolver
        val (collection, relPath) = storeFor(audio)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values) ?: return null
        try {
            resolver.openOutputStream(uri)?.use { out -> src.inputStream().use { it.copyTo(out) } }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (t: Throwable) {
            resolver.delete(uri, null, null)
            throw t
        }
        @Suppress("DEPRECATION")
        return resolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }

    /** Joins a video-only and an audio-only file into one MP4. False if formats don't fit (e.g. WebM). */
    private fun notifyFailure(context: Context, res: Int) {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            android.widget.Toast.makeText(context, res, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private fun mux(video: File, audio: File, out: File): Boolean {
        val vEx = MediaExtractor()
        val aEx = MediaExtractor()
        var muxer: MediaMuxer? = null
        return try {
            vEx.setDataSource(video.absolutePath)
            aEx.setDataSource(audio.absolutePath)
            val vTrack = (0 until vEx.trackCount).firstOrNull {
                vEx.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: return false
            val aTrack = (0 until aEx.trackCount).firstOrNull {
                aEx.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return false
            val vFormat = vEx.getTrackFormat(vTrack)
            val aFormat = aEx.getTrackFormat(aTrack)
            val vMime = vFormat.getString(MediaFormat.KEY_MIME).orEmpty()
            val aMime = aFormat.getString(MediaFormat.KEY_MIME).orEmpty()
            // MP4 can carry H.264 / H.265 / AV1 video and AAC audio, not VP9 / Opus.
            if (vMime == "video/x-vnd.on2.vp9" || aMime == "audio/opus") return false
            vEx.selectTrack(vTrack)
            aEx.selectTrack(aTrack)
            muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val vOut = muxer.addTrack(vFormat)
            val aOut = muxer.addTrack(aFormat)
            muxer.start()
            val buf = ByteBuffer.allocate(2 * 1024 * 1024)
            val info = MediaCodec.BufferInfo()
            fun pump(ex: MediaExtractor, track: Int) {
                while (true) {
                    buf.clear()
                    val size = ex.readSampleData(buf, 0)
                    if (size < 0) break
                    info.set(0, size, ex.sampleTime, if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                    muxer!!.writeSampleData(track, buf, info)
                    ex.advance()
                }
            }
            pump(vEx, vOut)
            pump(aEx, aOut)
            muxer.stop()
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Mux failed", t)
            false
        } finally {
            runCatching { muxer?.release() }
            vEx.release()
            aEx.release()
        }
    }
}
