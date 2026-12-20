package com.play.tube.download

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import com.play.tube.R
import com.play.tube.data.DownloadRecord
import com.play.tube.data.LocalStore
import com.play.tube.net.OkHttpDownloader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Built-in download engine — no system DownloadManager.
 *
 * Every file is fetched with several parallel HTTP range connections (like
 * classic desktop accelerators), which makes full use of the available
 * bandwidth and finishes downloads several times faster than a single
 * stream, especially on high-latency links.
 *
 * Modes:
 *  - AUDIO  : a single audio stream file (m4a)
 *  - VIDEO  : a single video file (muxed mp4 when available, otherwise a
 *             higher-quality video-only mp4)
 *  - AV     : a video-only file + an audio file downloaded as a pair (both
 *             in parallel); they are played back together inside PlayTube
 */
object DownloadCenter {

    private const val TAG = "DownloadCenter"

    const val TYPE_AUDIO = "AUDIO"
    const val TYPE_VIDEO = "VIDEO"
    const val TYPE_AV = "AV"

    const val STATUS_PENDING = "PENDING"
    const val STATUS_RUNNING = "RUNNING"
    const val STATUS_PAUSED = "PAUSED"
    const val STATUS_DONE = "DONE"
    const val STATUS_FAILED = "FAILED"

    /** Why a download failed (stored in DownloadRecord.failReason). */
    const val REASON_NETWORK = "NETWORK"
    const val REASON_STORAGE = "STORAGE"
    const val REASON_UNAVAILABLE = "UNAVAILABLE"
    const val REASON_UNKNOWN = "UNKNOWN"

    /**
     * Parallel connections per file. Workers pull small blocks from a shared
     * queue (like a download manager), so every request stays short.
     */
    private const val THREADS_PER_FILE = 8

    /**
     * Size of one range request. YouTube's servers throttle a connection that
     * streams one huge range (the old "file / 6" slices ran at ~1 MB/s total),
     * but serve short ranges at full speed.
     */
    private const val BLOCK_SIZE = 3L * 1024L * 1024L

    /** Minimum file size (bytes) below which parallel splitting is pointless. */
    private const val MIN_SIZE_FOR_SPLIT = 2L * 1024L * 1024L

    /** Chunk retry attempts before a download fails. */
    private const val CHUNK_RETRIES = 3

    /** Block size of the slow-but-safe sequential fallback. */
    private const val SEQ_BLOCK = 4L * 1024L * 1024L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Shared engine client: generous dispatcher + connection pool for parallel range requests. */
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        // HTTP/1.1 = one TCP connection per worker instead of every worker
        // multiplexed over a single HTTP/2 connection.
        .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
        .dispatcher(
            okhttp3.Dispatcher().apply {
                maxRequests = 32
                maxRequestsPerHost = 24
            }
        )
        .connectionPool(okhttp3.ConnectionPool(16, 5, TimeUnit.MINUTES))
        .build()

    /** All registry mutations run under this lock so the UI poller (main
     * thread) and job completion callbacks (IO threads) can never observe
     * half-synced state — e.g. flip a record back to FAILED after another
     * thread already marked it DONE. */
    private val syncLock = Any()

    private val mainHandler = Handler(Looper.getMainLooper())

    private val jobIdSeq = AtomicLong(System.currentTimeMillis())

    /** Live jobs by internal job id — the replacement for DownloadManager ids. */
    private val jobs = ConcurrentHashMap<Long, DownloadJob>()

    private var appCtx: Context? = null

    /**
     * Everything needed to start the same download again. Kept in memory only
     * (stream links expire anyway); after a process restart "Retry" falls back
     * to asking the person to open the video again.
     */
    private class RetrySpec(
        val videoUrl: String, val title: String, val uploader: String, val thumbUrl: String,
        val type: String, val quality: String, val streamUrl: String,
        val audioUrl: String?, val fileExt: String
    )

    private val retrySpecs = ConcurrentHashMap<String, RetrySpec>()

    private fun specKey(videoId: String, type: String, quality: String) = "$videoId|$type|$quality"

    /** Starts a failed download again. Returns false when it can't be restarted from here. */
    fun retry(context: Context, record: DownloadRecord): Boolean {
        val spec = retrySpecs[specKey(record.videoId, record.type, record.quality)] ?: return false
        synchronized(syncLock) { delete(context, record) }
        if (spec.audioUrl != null) {
            startPair(context, spec.videoUrl, spec.title, spec.uploader, spec.thumbUrl,
                spec.quality, spec.streamUrl, spec.audioUrl)
        } else {
            startSingle(context, spec.videoUrl, spec.title, spec.uploader, spec.thumbUrl,
                spec.type, spec.quality, spec.streamUrl, spec.fileExt)
        }
        return true
    }

    // ----- Auto retry when the internet comes back -----

    private val autoRetries = ConcurrentHashMap<String, Int>()
    private var netWatching = false

    /** Starts failed-by-network downloads again (up to 3 times each) once a connection returns. */
    fun watchNetwork(context: Context) {
        if (netWatching) return
        val app = context.applicationContext
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager ?: return
        netWatching = true
        runCatching {
            cm.registerDefaultNetworkCallback(object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) {
                    scope.launch {
                        kotlinx.coroutines.delay(2000)
                        autoRetryNetworkFailures(app)
                    }
                }
            })
        }.onFailure { netWatching = false }
    }

    private fun autoRetryNetworkFailures(ctx: Context) {
        if (com.play.tube.util.AppPrefs.wifiOnlyDownloads && !com.play.tube.util.Net.isOnWifi(ctx)) return
        val failed = synchronized(syncLock) {
            LocalStore.downloads(ctx).filter { it.status == STATUS_FAILED && it.failReason == REASON_NETWORK }
        }
        var started = 0
        failed.forEach { r ->
            val key = specKey(r.videoId, r.type, r.quality)
            val tries = autoRetries[key] ?: 0
            if (tries >= 3) return@forEach
            autoRetries[key] = tries + 1
            if (retry(ctx, r)) started++
        }
        if (started > 0) mainHandler.post {
            Toast.makeText(ctx, R.string.dl_retry_auto, Toast.LENGTH_SHORT).show()
        }
    }

    /** Free bytes on the volume that holds downloads. */
    fun freeBytes(context: Context): Long = try {
        android.os.StatFs((context.getExternalFilesDir(null) ?: context.filesDir).absolutePath).availableBytes
    } catch (e: Exception) { Long.MAX_VALUE }

    /** Local copy of the cover image saved next to a download (works offline), or the web URL. */
    fun coverFor(record: DownloadRecord): String {
        val local = record.filePaths.firstOrNull()?.let { coverFile(it) }
        return if (local != null && local.isFile && local.length() > 0L) "file://" + local.absolutePath
        else record.thumbnailUrl
    }

    /** Covers live in the app's private folder, so nothing extra lands in Download/PlayTube. */
    private fun coverFile(path: String): File {
        val ctx = appCtx
        val base = ctx?.filesDir ?: return File("$path.jpg")
        return File(File(base, "covers"), Integer.toHexString(path.hashCode()) + ".jpg")
    }

    private fun deleteCover(path: String) {
        runCatching { coverFile(path).delete() }
    }

    private val coverJobs = java.util.Collections.synchronizedSet(HashSet<String>())

    private fun saveCover(record: DownloadRecord) = ensureCover(record)

    /**
     * Makes sure a permanent copy of the cover is in the app's private folder.
     * Unlike the image cache it is only removed together with the download, so
     * the picture of a downloaded video or song never goes blank (offline, after
     * a cache clean). Cheap to call repeatedly: returns at once when the copy
     * exists. Also used to fill in covers of downloads made by older versions.
     */
    fun ensureCover(record: DownloadRecord) {
        val target = record.filePaths.firstOrNull()?.let { coverFile(it) } ?: return
        if (record.thumbnailUrl.isBlank() || (target.isFile && target.length() > 0L)) return
        if (!coverJobs.add(target.absolutePath)) return
        scope.launch {
            try {
                target.parentFile?.mkdirs()
                // Prefer the true 16:9 picture (YouTube's 4:3 hqdefault has black bars).
                val original = record.thumbnailUrl
                val candidates = listOf(original.replace("/hqdefault.", "/hq720."), original).distinct()
                for (url in candidates) {
                    val ok = runCatching {
                        val req = Request.Builder().url(url).build()
                        client.newCall(req).execute().use { resp ->
                            val bytes = if (resp.isSuccessful) resp.body?.bytes() else null
                            if (bytes != null && bytes.isNotEmpty()) {
                                val tmp = File(target.parentFile, target.name + ".tmp")
                                tmp.writeBytes(bytes)
                                tmp.renameTo(target)
                            } else false
                        }
                    }.getOrDefault(false)
                    if (ok == true || (target.isFile && target.length() > 0L)) break
                }
            } finally {
                coverJobs.remove(target.absolutePath)
            }
        }
    }

    /** Maps the exception behind a failed job to a reason shown to the person. */
    private fun classify(error: Throwable?, httpCode: Int): String {
        if (httpCode in listOf(401, 403, 404, 410)) return REASON_UNAVAILABLE
        var t: Throwable? = error
        while (t != null) {
            val msg = t.message.orEmpty()
            if (msg.contains("ENOSPC", true) || msg.contains("No space left", true)) return REASON_STORAGE
            if (t is java.net.UnknownHostException || t is java.net.SocketTimeoutException ||
                t is java.net.ConnectException || t is java.net.SocketException ||
                t is javax.net.ssl.SSLException) return REASON_NETWORK
            t = t.cause
        }
        if (error is IOException) return REASON_NETWORK
        return if (httpCode >= 500) REASON_NETWORK else REASON_UNKNOWN
    }

    /** All registry records belonging to one video page. */
    fun recordsFor(context: Context, videoUrl: String): List<DownloadRecord> {
        val id = videoIdOf(videoUrl)
        return LocalStore.downloads(context).filter { it.videoId == id }
    }

    /** Whether the video page should show "Downloaded" instead of the option. */
    fun isDownloaded(context: Context, videoUrl: String): Boolean =
        recordsFor(context, videoUrl).any { it.status == STATUS_DONE }

    fun hasActiveDownload(context: Context, videoUrl: String): Boolean =
        recordsFor(context, videoUrl).any {
            it.status == STATUS_PENDING || it.status == STATUS_RUNNING || it.status == STATUS_PAUSED
        }

    /**
     * Aggregate progress (0..100) across all active records of one video.
     * Returns -1 when nothing is downloading.
     */
    fun downloadProgress(context: Context, videoUrl: String): Int {
        val active = recordsFor(context, videoUrl)
            .filter { it.status == STATUS_PENDING || it.status == STATUS_RUNNING || it.status == STATUS_PAUSED }
        if (active.isEmpty()) return -1
        val snapshots = active.map(::metrics)
        return calculateDownloadMetrics(
            snapshots.sumOf { it.downloadedBytes }, snapshots.map { it.totalBytes }, 0.0
        ).progressPercent
    }

    /** Progress for the live jobs belonging to one record, or zero if unknown. */
    fun progressPercent(record: DownloadRecord): Int {
        return metrics(record).progressPercent
    }

    /** Aggregate byte/rate/ETA metrics for a record, including paired AV jobs. */
    fun metrics(record: DownloadRecord): DownloadMetrics {
        val live = record.downloadIds.mapNotNull { jobs[it] }
        if (live.isEmpty()) {
            val lengths = record.filePaths.map { path -> File(path).takeIf { it.isFile }?.length() }
            val downloaded = lengths.filterNotNull().sum()
            val total = if (lengths.isNotEmpty() && lengths.all { it != null }) lengths.filterNotNull().sum() else null
            return calculateDownloadMetrics(downloaded, listOf(total), 0.0)
        }
        val downloaded = live.sumOf { it.progress.get() }
        val totals = record.downloadIds.map { id -> jobs[id]?.size?.takeIf { size -> size > 0L } }
        val rate = live.filterNot { it.finished.get() || it.paused.get() }.sumOf { it.bytesPerSecond() }
        return calculateDownloadMetrics(downloaded, totals, rate)
    }

    /** Deletes every download (files + registry). */
    fun clearAll(context: Context) = synchronized(syncLock) {
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        LocalStore.downloads(context).forEach { record ->
            record.filePaths.forEach { path ->
                runCatching { File(path).delete() }
                deleteCover(path)
            }
        }
        LocalStore.clearDownloads(context)
    }

    /** Extracts a safe file-system friendly video id from a video URL. */
    fun videoIdOf(url: String): String {
        val fallback = url.replace(Regex("[^A-Za-z0-9_-]"), "").takeLast(20)
        val vParam = Regex("[?&]v=([A-Za-z0-9_-]{6,})").find(url)?.groupValues?.get(1)
        val shortLink = Regex("youtu\\.be/([A-Za-z0-9_-]{6,})").find(url)?.groupValues?.get(1)
        return (vParam ?: shortLink ?: fallback).take(20)
    }

    private fun dirOf(type: String): String = when (type) {
        TYPE_AUDIO -> android.os.Environment.DIRECTORY_MUSIC
        else -> android.os.Environment.DIRECTORY_MOVIES
    }

    /** @return the local file path of the destination. */
    private fun destinationPath(context: Context, fileName: String, type: String): String {
        val base = context.getExternalFilesDir(dirOf(type)) ?: context.filesDir
        return File(File(base, "PlayTube"), fileName).absolutePath
    }

    /** Starts a single-file download (AUDIO or VIDEO). */
    fun startSingle(
        context: Context,
        videoUrl: String,
        title: String,
        uploader: String,
        thumbUrl: String,
        type: String,
        quality: String,
        streamUrl: String,
        fileExt: String
    ) {
        appCtx = context.applicationContext
        val videoId = videoIdOf(videoUrl)
        val fileName = "${videoId}_${type}_${quality.replace(" ", "")}.$fileExt"
        // Straight into Download/PlayTube (Android 10+); the app folder is the fallback.
        val path = PhoneExport.createDirectTarget(context, title, quality, fileExt, type == TYPE_AUDIO)
            ?: destinationPath(context, fileName, type)
        retrySpecs[specKey(videoId, type, quality)] =
            RetrySpec(videoUrl, title, uploader, thumbUrl, type, quality, streamUrl, null, fileExt)
        val job = DownloadJob(streamUrl, File(path))
        jobs[job.id] = job
        // Registry entry first, THEN the engine: a job that dies within
        // milliseconds is guaranteed to find its record when it reports back.
        LocalStore.addDownload(
            context,
            DownloadRecord(
                videoId = videoId,
                title = title,
                uploader = uploader,
                thumbnailUrl = thumbUrl,
                type = type,
                quality = quality,
                status = STATUS_PENDING,
                filePaths = listOf(path),
                downloadIds = listOf(job.id)
            )
        )
        job.start()
        DownloadService.ensureRunning(context)
    }

    /** Starts a video+audio pair download (AV) — both files download in parallel. */
    fun startPair(
        context: Context,
        videoUrl: String,
        title: String,
        uploader: String,
        thumbUrl: String,
        quality: String,
        videoStreamUrl: String,
        audioStreamUrl: String
    ) {
        appCtx = context.applicationContext
        val videoId = videoIdOf(videoUrl)
        retrySpecs[specKey(videoId, TYPE_AV, quality)] =
            RetrySpec(videoUrl, title, uploader, thumbUrl, TYPE_AV, quality, videoStreamUrl, audioStreamUrl, "mp4")
        val videoJob = DownloadJob(videoStreamUrl, File(destinationPath(context, "${videoId}_AV_${quality.replace(" ", "")}_v.mp4", TYPE_AV)))
        val audioJob = DownloadJob(audioStreamUrl, File(destinationPath(context, "${videoId}_AV_${quality.replace(" ", "")}_a.m4a", TYPE_AV)))
        jobs[videoJob.id] = videoJob
        jobs[audioJob.id] = audioJob
        LocalStore.addDownload(
            context,
            DownloadRecord(
                videoId = videoId,
                title = title,
                uploader = uploader,
                thumbnailUrl = thumbUrl,
                type = TYPE_AV,
                quality = quality,
                status = STATUS_PENDING,
                filePaths = listOf(videoJob.file.absolutePath, audioJob.file.absolutePath),
                downloadIds = listOf(videoJob.id, audioJob.id)
            )
        )
        videoJob.start()
        audioJob.start()
        DownloadService.ensureRunning(context)
    }

    /** Pause/resume live transfers; partial files and byte counters are kept in memory/on disk. */
    fun togglePause(context: Context, record: DownloadRecord) = synchronized(syncLock) {
        val active = record.downloadIds.mapNotNull { jobs[it] }
        if (active.isEmpty() || active.all { it.finished.get() } || active.any { it.failed.get() }) {
            syncLocked(context)
            return@synchronized
        }
        val pause = !active.filterNot { it.finished.get() }.all { it.paused.get() }
        active.forEach {
            it.resetSpeedSample()
            it.paused.set(pause)
        }
        LocalStore.updateDownloadStatus(context, record.downloadIds.first(), if (pause) STATUS_PAUSED else STATUS_RUNNING)
    }

    /** True when at least one live transfer is currently running (not paused). */
    fun anyRunning(context: Context): Boolean = synchronized(syncLock) {
        LocalStore.downloads(context).any { r ->
            r.status == STATUS_RUNNING || r.status == STATUS_PENDING
        }
    }

    /** True when at least one live transfer is paused. */
    fun anyPaused(context: Context): Boolean = synchronized(syncLock) {
        LocalStore.downloads(context).any { it.status == STATUS_PAUSED }
    }

    /** Pauses or resumes every unfinished live transfer at once. */
    fun setAllPaused(context: Context, pause: Boolean) = synchronized(syncLock) {
        LocalStore.downloads(context)
            .filter { it.status == STATUS_RUNNING || it.status == STATUS_PENDING || it.status == STATUS_PAUSED }
            .forEach { record ->
                val live = record.downloadIds.mapNotNull { jobs[it] }.filterNot { it.finished.get() }
                if (live.isEmpty() || live.any { it.failed.get() }) return@forEach
                live.forEach {
                    it.resetSpeedSample()
                    it.paused.set(pause)
                }
                LocalStore.updateDownloadStatus(
                    context, record.downloadIds.first(), if (pause) STATUS_PAUSED else STATUS_RUNNING
                )
            }
    }

    /** Legacy compatibility: decimal megabits/sec as before. */
    fun speedMbps(record: DownloadRecord): Double = metrics(record).bytesPerSecond * 8.0 / 1_000_000.0

    /** Deletes the files of a record and removes it from the registry. */
    fun delete(context: Context, record: DownloadRecord) = synchronized(syncLock) {
        record.downloadIds.forEach { id ->
            jobs.remove(id)?.cancel()
        }
        record.filePaths.forEach { path ->
            PhoneExport.discard(path)
            runCatching { File(path).delete() }
            deleteCover(path)
        }
        LocalStore.removeDownload(context, record)
    }

    /**
     * Re-syncs statuses of unfinished downloads with the live jobs. A record
     * turns DONE when every job finished and FAILED when any job failed (or
     * when its jobs vanished — e.g. the process was killed mid-download).
     *
     * Live jobs are only dropped from the map once a record reaches a
     * terminal state (DONE / FAILED). A mere PENDING → RUNNING transition
     * must keep them, otherwise the next poll would see an empty job list
     * and wrongly mark a still-running download as failed.
     */
    fun refreshStatuses(context: Context) {
        synchronized(syncLock) { syncLocked(context) }
        // HD downloads whose picture and sound were never joined (merge failed, app closed
        // mid-way, no space): try again. A joined record holds just one file, so it is skipped.
        LocalStore.downloads(context)
            .filter { it.type == TYPE_AV && it.status == STATUS_DONE && it.filePaths.size >= 2 }
            .filter { r -> r.filePaths.all { File(it).isFile } }
            .forEach { PhoneExport.exportAsync(context, it) }
    }

    /**
     * Called from a job's own coroutine when it terminates (success, failure
     * or cancellation) so the registry flips to DONE / FAILED even when no
     * screen is currently polling.
     */
    private fun onJobTerminated(jobId: Long) {
        val ctx = appCtx ?: return
        synchronized(syncLock) {
            // Only records that actually reference this job need a re-sync.
            val affected = LocalStore.downloads(ctx)
                .filter { it.downloadIds.contains(jobId) }
            if (affected.isEmpty()) return
            syncLocked(ctx)
        }
    }

    /** The actual status sync — callers must hold [syncLock]. */
    private fun syncLocked(context: Context) {
        LocalStore.downloads(context).filter { it.status != STATUS_DONE && it.status != STATUS_FAILED }
            .forEach { record ->
                val recordJobs = record.downloadIds.mapNotNull { jobs[it] }
                val newStatus = when {
                    recordJobs.isEmpty() -> STATUS_FAILED
                    recordJobs.any { it.failed.get() } -> STATUS_FAILED
                    recordJobs.all { it.finished.get() } -> STATUS_DONE
                    recordJobs.filterNot { it.finished.get() }.all { it.paused.get() } -> STATUS_PAUSED
                    else -> STATUS_RUNNING
                }
                if (newStatus != record.status) {
                    LocalStore.updateDownloadStatus(context, record.downloadIds.first(), newStatus)
                    if (newStatus == STATUS_DONE || newStatus == STATUS_FAILED) {
                        val reason = recordJobs.firstOrNull { it.failed.get() }?.failReason ?: REASON_UNKNOWN
                        // Terminal state: now the live jobs can go.
                        recordJobs.forEach {
                            jobs.remove(it.id)
                            if (newStatus == STATUS_FAILED) it.cancel()
                        }
                        if (newStatus == STATUS_DONE) {
                            autoRetries.remove(specKey(record.videoId, record.type, record.quality))
                            saveCover(record)
                            PhoneExport.onDone(context, record)
                            announceDone(context)
                            DownloadNotifier.done(context.applicationContext, record)
                        } else {
                            record.filePaths.forEach { PhoneExport.discard(it) }
                            LocalStore.updateDownloadFailReason(context, record.downloadIds.first(), reason)
                            DownloadNotifier.failed(context.applicationContext, record, reason)
                        }
                    }
                }
            }
    }

    private fun announceDone(context: Context) {
        val ctx = appCtx ?: context.applicationContext
        // May be reached from an IO thread: Toast needs a looper, so post it.
        mainHandler.post {
            Toast.makeText(ctx, R.string.download_status_done, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * One parallel-accelerated file download. Small files (or servers without
     * range support) gracefully fall back to a single connection.
     */
    private class DownloadJob(val url: String, val file: File) {
        val id = DownloadCenter.jobIdSeq.incrementAndGet()

        val progress = AtomicLong(0L)
        /** Total size, filled in once the first probe response arrives. */
        @Volatile
        var size: Long = 0L

        val finished = AtomicBoolean(false)
        val failed = AtomicBoolean(false)

        /** Cause of the failure, filled in just before [failed] is set. */
        @Volatile var failReason: String = REASON_UNKNOWN
        @Volatile private var lastError: Throwable? = null
        @Volatile private var lastHttp: Int = 0

        private var job: Job? = null
        private val cancelled = AtomicBoolean(false)
        val paused = AtomicBoolean(false)
        private val speedSampler = DownloadSpeedSampler()
        fun bytesPerSecond(): Double = speedSampler.bytesPerSecond(System.nanoTime())
        fun resetSpeedSample() {
            speedSampler.reset(System.nanoTime(), progress.get())
        }
        private suspend fun awaitActive() {
            while (paused.get() && !cancelled.get()) kotlinx.coroutines.delay(100)
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
        }
        private fun countBytes(n: Int) {
            val cumulative = progress.addAndGet(n.toLong())
            speedSampler.onBytes(cumulative, System.nanoTime())
        }

        fun start() {
            file.parentFile?.mkdirs()
            // Never resume a stale partial file: start clean.
            runCatching { if (file.exists()) file.delete() }
            job = DownloadCenter.scope.launch {
                val ok = runCatching { downloadInternal() }
                    .onFailure {
                        lastError = it
                        Log.w(TAG, "Download job #$id failed for $url", it)
                    }
                    .getOrElse { false }
                if (ok && !cancelled.get()) {
                    // An unknown-length component now has an exact final size;
                    // keep it in a paired record's aggregate while its peer runs.
                    if (size <= 0L) size = progress.get()
                    finished.set(true)
                } else {
                    // A refusal after the probe worked is YouTube throttling, not a missing video.
                    failReason = classify(lastError, if (size > 0L) 0 else lastHttp)
                    failed.set(true)
                    runCatching { file.delete() }
                }
                // Self-report termination so the record flips even without
                // a screen polling refreshStatuses().
                DownloadCenter.onJobTerminated(id)
            }
        }

        fun cancel() {
            cancelled.set(true)
            job?.cancel()
            runCatching { file.delete() }
        }

        /**
         * Fast parallel download first. Some servers (YouTube video streams in particular) reset
         * or refuse many parallel Range requests; then fall back to ONE plain connection, which
         * they accept, instead of giving up with a "no internet" failure.
         */
        private suspend fun downloadInternal(): Boolean {
            if (downloadFast()) return true
            if (cancelled.get()) return false
            val blocked = listOf(401, 403, 404, 410)
            // size > 0 means the first probe worked, so the link is valid. A 403 later on is
            // YouTube refusing the many parallel connections, not a missing video: keep trying
            // with gentler methods instead of reporting "no longer available".
            if (size <= 0L && lastHttp in blocked) return false

            // Attempt 2: ONE connection, small sequential ranges (how a normal player fetches;
            // YouTube accepts this even when it refuses parallel or whole-file requests).
            val total = size
            if (total > 0L) {
                Log.w(TAG, "Parallel download failed (HTTP $lastHttp) for $url, retrying with sequential ranges")
                resetForRetry()
                RandomAccessFile(file, "rw").use { it.setLength(total) }
                var start = 0L
                var ok = true
                while (start < total && !cancelled.get()) {
                    val end = minOf(total, start + SEQ_BLOCK) - 1L
                    if (!downloadRange(start, end)) { ok = false; break }
                    start = end + 1L
                }
                if (ok && !cancelled.get()) return true
                if (cancelled.get()) return false
            }

            // Attempt 3: ONE plain connection (servers without Range support).
            Log.w(TAG, "Retrying as one plain connection for $url")
            resetForRetry()
            return plainDownload()
        }

        private fun resetForRetry() {
            lastError = null
            lastHttp = 0
            progress.set(0L)
            resetSpeedSample()
            runCatching { file.delete() }
        }

        private suspend fun downloadFast(): Boolean = withContext(Dispatchers.IO) {
            // 1. Probe: total size + range support with a 1-byte range request.
            val probe = newRequest()
                .header("Range", "bytes=0-0")
                .build()
            val totalSize: Long
            val rangesSupported: Boolean
            DownloadCenter.client.newCall(probe).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "Probe failed: HTTP ${resp.code} for $url")
                    lastHttp = resp.code
                    return@withContext false
                }
                val contentRange = resp.header("Content-Range")
                val acceptRanges = resp.header("Accept-Ranges")
                totalSize = contentRange
                    ?.substringAfterLast('/')
                    ?.toLongOrNull()
                    ?: if (resp.code == 200) resp.body?.contentLength()?.takeIf { it > 0L } ?: -1L else -1L
                // Accept-Ranges is only an advertisement; a 200 response to
                // our Range probe means ranges were not actually honored.
                rangesSupported = resp.code == 206 && contentRange != null
            }

            if (totalSize <= 0L) {
                // Unknown length: single plain stream copy.
                size = 0L
                return@withContext plainDownload()
            }

            size = totalSize
            if (!rangesSupported) {
                size = totalSize
                return@withContext plainDownload()
            }
            if (totalSize < MIN_SIZE_FOR_SPLIT) {
                return@withContext segmentedDownload(0L, totalSize - 1L)
            }

            // 2. Block queue: N workers each repeatedly claim the next small
            // block and download it with its own short Range request.
            RandomAccessFile(file, "rw").use { raf ->
                raf.setLength(totalSize)
            }
            val blockCount = ((totalSize + BLOCK_SIZE - 1L) / BLOCK_SIZE).toInt()
            val nextBlock = java.util.concurrent.atomic.AtomicInteger(0)
            val failed = AtomicBoolean(false)
            coroutineScope {
                repeat(minOf(THREADS_PER_FILE, blockCount)) {
                    launch(Dispatchers.IO) {
                        while (!failed.get() && !cancelled.get()) {
                            val index = nextBlock.getAndIncrement()
                            if (index >= blockCount) break
                            val start = index * BLOCK_SIZE
                            val end = minOf(totalSize, start + BLOCK_SIZE) - 1L
                            if (!downloadRange(start, end)) {
                                failed.set(true)
                            }
                        }
                    }
                }
            }
            return@withContext !failed.get() && !cancelled.get()
        }

        private fun newRequest(): Request.Builder =
            Request.Builder()
                .url(url)
                .header("User-Agent", OkHttpDownloader.USER_AGENT)

        /** Plain single-connection download (no size known / no ranges). */
        private suspend fun plainDownload(): Boolean = withContext(Dispatchers.IO) {
            try {
                val request = newRequest().build()
                DownloadCenter.client.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        Log.w(TAG, "Plain download failed: HTTP ${resp.code} for $url")
                        lastHttp = resp.code
                        return@withContext false
                    }
                    val body = resp.body ?: return@withContext false
                    // Full GET length can be known even when the probe omitted
                    // Content-Range. Never use a one-byte 206 probe's length.
                    size = body.contentLength().takeIf { it > 0L } ?: 0L
                    file.outputStream().use { out ->
                        body.byteStream().use { input ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                if (cancelled.get()) return@withContext false
                                awaitActive()
                                val read = input.read(buf)
                                if (read < 0) break
                                out.write(buf, 0, read)
                                countBytes(read)
                            }
                            out.flush()
                        }
                    }
                }
                true
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Plain download error for $url", e)
                lastError = e
                false
            }
        }

        /** One contiguous byte range, written at its offset. Retries a few times. */
        private suspend fun downloadRange(start: Long, end: Long): Boolean {
            var attempt = 0
            var written = 0L
            while (attempt <= CHUNK_RETRIES && !cancelled.get()) {
                try {
                    awaitActive()
                    val request = newRequest()
                        .header("Range", "bytes=${start + written}-$end")
                        .build()
                    DownloadCenter.client.newCall(request).execute().use { resp ->
                        val range = resp.header("Content-Range")
                        val match = range?.let { Regex("bytes (\\d+)-(\\d+)/(\\d+|\\*)").matchEntire(it) }
                        if (resp.code in 400..499) lastHttp = resp.code
                        if (resp.code != 206 || match == null ||
                            match.groupValues[1].toLongOrNull() != start + written ||
                            match.groupValues[2].toLongOrNull() != end ||
                            (match.groupValues[3] != "*" && match.groupValues[3].toLongOrNull() != size)) {
                            throw IOException("Invalid range response HTTP ${resp.code}: $range")
                        }
                        val body = resp.body ?: throw IOException("Empty body")
                        RandomAccessFile(file, "rw").use { raf ->
                            raf.seek(start + written)
                            val input = body.byteStream()
                            val buf = ByteArray(128 * 1024)
                            val expected = end - start + 1L
                            while (written < expected) {
                                if (cancelled.get()) throw kotlinx.coroutines.CancellationException("Download cancelled")
                                awaitActive()
                                val read = input.read(buf, 0, minOf(buf.size.toLong(), expected - written).toInt())
                                if (read < 0) throw IOException("Unexpected end of stream")
                                raf.write(buf, 0, read)
                                written += read.toLong()
                                countBytes(read)
                            }
                        }
                    }
                    return true
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastError = e
                    attempt++
                    if (attempt > CHUNK_RETRIES) break
                    kotlinx.coroutines.delay(300L * attempt)
                }
            }
            return false
        }

        /** Single-range convenience wrapper (small files). */
        private suspend fun segmentedDownload(start: Long, end: Long): Boolean {
            RandomAccessFile(file, "rw").use { raf -> raf.setLength(end + 1) }
            return downloadRange(start, end)
        }
    }
}
